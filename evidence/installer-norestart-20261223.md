# 随心控 Windows 安装器无重启施工与验证证据

- 任务 ID：`suixinkong-installer-norestart-20261223`
- 时间：2026-12-23（Asia/Shanghai）
- 分支：`feat/localsend-page-20261223`（基于 `ab32607`，未合并 `main`）
- 版本：`v1.4.29`（prerelease，`versionCode=10429`，`versionName=1.4.29`）

## 根因说明

1. 原 `composeApp/build.gradle.kts` 直接套用 JDK `jpackage` 默认 `main.wxs`，缺少 `REBOOT=ReallySuppress` 与 `MSIRESTARTMANAGERCONTROL=Disable`，且未在 `RemoveExistingProducts`（sequence `798`）前检测并关闭运行中的 `FreeControl.exe`。在旧版运行中执行 `/quiet` 覆盖安装时，文件被占用会触发 Restart Manager / 系统重启。
2. 原 `FreeControl-*.exe` 是 `jpackage` 的 `msiwrapper.exe`，没有运行中进程确认退出提示、默认 `/norestart` 参数覆盖或装完启动勾选。
3. 原 `DesktopInstaller.kt` 的 `install-update.cmd` 仅用 `ping -n 3` 延时约 2 秒便启动 `msiexec`，未等待旧进程 PID 退出，未传入 `REBOOT=ReallySuppress` / `MSIRESTARTMANAGERCONTROL=Disable`，也未处理 `1618` 重试和 `3010` 重启抑制。
4. 顺带查明：`release-assets-1.4.28/FreeControl-1.4.28.msi` 与本地 `composeApp/build/compose/binaries/main/msi/FreeControl-1.4.24.msi` SHA-256 完全相同（`f67bda0855f6dab3e4b7308edb782b17c2c808aded6ba251d16bf02e5c34a737`），为上一单拷贝 `*.msi` 误选旧版所致；本次已改为按精确文件名 `FreeControl-<version>.{msi,exe}` 选取并同步修正 `.github/workflows/build.yml`。

## 改动对照

| 需求项 | 文件 | 实现要点 |
|---|---|---|
| 1. 安装前检测并确认退出 | `FreeControlInstallerCommon.cs`、`FreeControlInstallerCA.cs`、`FreeControlInstallerBootstrap.cs` | 精确匹配 `FreeControl` 进程（避免误匹配 `FreeControl-1.4.29.exe`）及安装目录下进程。双击 EXE 或 MSI 时弹出简体中文确认对话框，点击「退出并安装」/「退出并继续安装」后先发关闭信号再结束驻留托盘的进程并等待退出；点击取消返回 `1602` 中止安装。 |
| 2. 彻底禁止重启与占用重试 | `FreeControlInstallerCommon.cs`、`composeApp/build.gradle.kts`、`FreeControlLaunch.wxl` | MSI 写入 `REBOOT=ReallySuppress`、`MSIRESTARTMANAGERCONTROL=Disable`、`FC_SILENT_AUTO_CLOSE=1`（均列入 `SecureCustomProperties`），在 `RemoveExistingProducts`（`798`）前运行 `FcEnsureAppClosed`（`797`）；EXE 引导器强制 `/norestart` 并剥离 `/forcerestart`、`/promptrestart`、`REBOOT=Force`、`MSIRESTARTMANAGERCONTROL=UseRM`；以 `FileShare.None` 校验文件释放（最多 30 秒重试，区分 `ERROR_SHARING_VIOLATION`/`ERROR_LOCK_VIOLATION` 与非提权 `ACCESS_DENIED`），超时返回 `1603` 不走重启替换；若 `msiexec` 仍返回 `3010` 仅记录并抑制重启。 |
| 3. 装完自动拉起新版（默认开） | `FreeControlInstallerBootstrap.cs`、`FreeControlInstallerCA.cs`、`composeApp/build.gradle.kts` | EXE 引导对话框提供默认勾选的「安装完成后启动随心控 (FreeControl)」；MSI 使用简体中文（`ProductLanguage=2052`、`Codepage=936`）并在 `ExitDialog` 启用默认勾选的 `OptionalCheckBox`，点击「完成」通过 `FcLaunchInstalledApp` 拉起新版（`REMOVE <> "ALL"` 排除卸载场景）。 |
| 4. 应用内更新走同一路径 | `Release.kt`、`Updater.kt`、`DesktopInstaller.kt` | 新增 `Release.windowsExe()`，桌面端 `pickAsset` 优先下载无重启引导 EXE（旧版仅含 MSI 时回退至同样禁重启的 MSI）；更新命令传入 `/passive /norestart --wait-pid <pid> --launch-after --relaunch-path <app>`；MSI 回退脚本增加 `tasklist /FO CSV` PID 等待、`REBOOT=ReallySuppress`、`MSIRESTARTMANAGERCONTROL=Disable`、`FC_WAIT_PID`、`1618` 重试与 `3010` 抑制日志，完成后自动重启随心控本身。 |
| 5. 版本与 CI 修正 | `composeApp/build.gradle.kts`、`.github/workflows/build.yml`、`.github/release-notes.md` | 升至 `1.4.29` prerelease，不合并 `main`；保留原有 `RemovePhoneInputStartup` 卸载清理自定义操作；CI 按精确版本号拷贝 MSI/EXE。 |

## 已验项

1. **孤立 C# 安装器公共逻辑自测（不触碰本机已装 FreeControl）**
   - 工具：.NET Framework 4.x `csc.exe`（`v4.0.30319`）编译临时测试程序 `CommonSelfTest.exe` 与孤立 `DummyFcTarget.exe`。
   - 结果：**27/27 通过，0 失败**。覆盖：`/quiet`、`/passive`、交互默认值、剥离 `/forcerestart`/`/promptrestart`/`REBOOT=Force`/`MSIRESTARTMANAGERCONTROL=UseRM`、强制 `/norestart` 与 `REBOOT=ReallySuppress`、`FC_WAIT_PID`、`FC_SILENT_AUTO_CLOSE=0`、真实 `FileShare.None` 独占锁检测、精确进程匹配、忽略带版本号安装包名、`allowForceKill=false` 安全中止并提示「未重启电脑」、`allowForceKill=true` 结束占位进程并确认文件释放。
2. **全量桌面单元测试**
   - 命令：`.\gradlew.bat :composeApp:desktopTest --stacktrace`
   - 统计（`composeApp/build/test-results/desktopTest/*.xml`）：**33 个测试套、149 条用例、0 失败、0 错误、0 跳过**（含新增 `DesktopInstallerTest` 3 条与扩展的 `ReleaseTest.windowsExe()`）。
3. **发行包构建（`v1.4.29`）**
   - 命令：`.\gradlew.bat :composeApp:packageMsi :composeApp:packageExe :composeApp:assembleGithubRelease --stacktrace` → **BUILD SUCCESSFUL**（2m 30s）。
   - 产物（位于未跟踪目录 `release-assets-1.4.29/`）：
     - `FreeControl-1.4.29.apk`（3,385,260 字节，SHA-256：`dfc9ef19a48b25fa4fe3985f166cf9ae7eec302ad4537882bc95e3e85f8a19d3`）
     - `FreeControl-1.4.29.exe`（99,112,960 字节，SHA-256：`6659fa9cde3dfdc8b78e0298d42b3477adb3a6feb025b8b3a2f670c20b0b331d`）
     - `FreeControl-1.4.29.msi`（99,020,263 字节，SHA-256：`8855cb42b30e70a657ad7802cbb68881b8d6cee1571b6216d4377f8cbd8cbc26`）
     - `SHA256SUMS.txt`（267 字节）
4. **只读产物审计**
   - **MSI 数据库审计**（`WindowsInstaller.Installer` 只读打开）：
     - `Codepage=936`、`ProductLanguage=2052`、`ProductVersion=1.4.29`、`ProductCode={5B04A3E5-D4EB-3893-97B5-23530195AFA0}`、`UpgradeCode={2CCCE26B-1393-384B-94A2-49ED8BCB690A}`
     - `REBOOT=ReallySuppress`、`MSIRESTARTMANAGERCONTROL=Disable`、`FC_SILENT_AUTO_CLOSE=1`、`WIXUI_EXITDIALOGOPTIONALCHECKBOX=1`、`WIXUI_EXITDIALOGOPTIONALCHECKBOXTEXT=安装完成后启动随心控 (FreeControl)`
     - `SecureCustomProperties=FC_SILENT_AUTO_CLOSE;FC_WAIT_PID;JP_DOWNGRADABLE_FOUND;JP_UPGRADABLE_FOUND;MSIRESTARTMANAGERCONTROL;REBOOT;WIXUI_EXITDIALOGOPTIONALCHECKBOX`
     - `Binary` 含 `FreeControlInstallerCADll`；`InstallUISequence` 含 `FcCheckAndCloseAppUI`（seq `26`）；`InstallExecuteSequence` 含 `FcEnsureAppClosed`（seq `797`，先于 `RemoveExistingProducts` seq `798`）及原有 `RemovePhoneInputStartup`（seq `3499`）
     - `ExitDialog` 含 `OptionalCheckBox` 与 `Finish`（`完成(&F)`），`Finish` 事件按顺序触发 `DoAction FcLaunchInstalledApp`（`WIXUI_EXITDIALOGOPTIONALCHECKBOX = 1 AND REMOVE <> "ALL"`）后 `EndDialog Return`
   - **EXE 审计**：`FileVersion=1.4.29.0`、`ProductVersion=1.4.29`，内嵌清单资源 `FreeControl.Setup.msi` 长度与 SHA-256 同外部 `FreeControl-1.4.29.msi` 字节级完全一致。
   - **应用镜像审计**：`FreeControl.cfg` 含 `-Djpackage.app-version=1.4.29`；应用 `composeApp-desktop-*.jar` 含 `LocalSendService` 与新 `DesktopInstaller`。
   - **APK 审计**：`aapt` 确认 `app.phoneinput`、`versionCode='10429'`、`versionName='1.4.29'`、含 `CHANGE_WIFI_MULTICAST_STATE`；`apksigner` 确认签名指纹 `ae97961ffa48fb7a9aa5f44fb5fefeca15ca5271de5e3de4c10a25d8174ebe6f`（与 `v1.4.27` / `v1.4.28` 一致，可覆盖安装）。

## 未验项与主人真机验收清单

1. **真机覆盖安装（未做，按要求不在主人电脑真装测试）**：
   - 在旧版随心控运行中分别双击运行 `FreeControl-1.4.29.exe`（点「退出并安装」）与 `FreeControl-1.4.29.msi`（确认弹出退出提示、勾选默认启动）。
   - 验证 `/quiet` 静默覆盖安装（旧版运行中）：电脑不重启、进程被退出后完成更新。
   - 验证安装完成后新版能正常启动，顶部「文件互传」页存在且可用。
2. **应用内更新实机跳转（未验）**：当前 `v1.4.29` 为 prerelease，正式版应用内更新默认忽略 prerelease；待合并发布正式版时可实机验证下载 EXE 引导器、无重启安装并自动拉起新版。
3. **UI 自动化（按要求未做）**：未做安装包对话框截图及自动化点击测试。
4. **互传页遗留项**：与 `v1.4.28` 相同，仍待真机验收局域网双向互传及与官方 LocalSend 互通。
5. **Linux 安装包**：本机为 Windows，未构建 `.deb` / `.rpm`。
