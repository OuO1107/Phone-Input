<!-- prerelease -->
# 随心控（FreeControl）v1.4.29-prerelease

修复 Windows 安装器在旧版运行中覆盖安装时可能触发系统重启的问题，并统一应用内更新路径，不合并 `main`，供真机验收使用。

## 本次修复

- **安装前检测运行中进程**：双击 EXE 或 MSI 时，若检测到 `FreeControl` 正在运行，弹出简体中文确认对话框；点击「退出并安装」/「退出并继续安装」会自动退出旧进程并等待文件释放后再安装，点击「取消」直接中止安装。
- **彻底禁止安装器重启电脑**：MSI 内置 `REBOOT=ReallySuppress` 与 `MSIRESTARTMANAGERCONTROL=Disable`；EXE 引导器与静默/被动参数默认强制 `/norestart` 并丢弃 `/forcerestart`、`/promptrestart`、`REBOOT=Force` 等参数；文件被占用时等待进程退出重试（最长 30 秒），不走重启替换。若 `msiexec` 仍返回 `3010`，仅记录并抑制重启。
- **装完自动拉起新版**：EXE 与 MSI 安装完成后均提供「安装完成后启动随心控 (FreeControl)」勾选项（默认勾选），卸载时不拉起。
- **应用内更新走同一路径**：电脑端应用内更新优先下载无重启引导器 EXE（旧版仅含 MSI 时自动回退至同样禁重启的 MSI），等待旧 PID 退出后再安装，绝不重启电脑，完成后自动重启随心控本身。
- **顺带修正打包选文件漏洞**：CI 与构建脚本改为按精确版本号选取 `FreeControl-<version>.{msi,exe}`（修正 `v1.4.28` 上传资产曾误拷旧版 `1.4.24` 安装包的问题）。

## 下载

| 平台 | 文件 |
|---|---|
| Android 8.0+ | `FreeControl-1.4.29.apk` |
| Windows 10/11 | `FreeControl-1.4.29.exe` 或 `FreeControl-1.4.29.msi` |

校验文件：`SHA256SUMS.txt`。

## 待真机验收与已知缺口

- 需主人真机验收：旧版随心控运行中覆盖安装 `v1.4.29`（EXE / MSI），确认电脑不重启、新版正常启动、「文件互传」页存在且可用。
- 本次同步包含 `v1.4.28` 新增的「文件互传」页（LocalSend v2 局域网双向互传），仍待真机验收电脑/手机双向传输及与官方 LocalSend 互通。
- 本环境未安装官方 LocalSend App，尚未实机验证互通；Android 端仅在前台/进程存活时监听 `53317`。
