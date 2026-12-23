# 随心控「文件互传」页施工与验证证据

- 任务 ID：`suixinkong-localsend-page-20261223`
- 时间：2026-12-23（Asia/Shanghai）
- 分支：`feat/localsend-page-20261223`（基于 `main@70ed36b`，未合并 `main`）
- 版本：`v1.4.28`（prerelease，`versionCode=10428`，`versionName=1.4.28`）

## 功能对照

| 需求项 | 实现文件 | 说明 |
|---|---|---|
| 1. 附近设备列表 | `LocalSendTransport.kt`、`LocalSendService.kt`、`FileTransferPage.kt` | UDP 组播 `224.0.0.167:53317`（全 IPv4 网卡 + Android `MulticastLock`）+ `/24` HTTP `/register` 兜底探测 + 已连接随心控设备优先探测 + 手动输入 `IP[:端口]`；显示设备名、类型、IP:端口、协议、在线/离线状态（90s 超时判定），支持刷新。 |
| 2. 发送 | `FileTransferPage.kt`、`DesktopTransferPlatform.kt`、`AndroidTransferPlatform.kt` | 多选文件、选择文件夹（保留相对路径）、发送文本消息（`text/plain` + `preview`）；统一多选队列，展示数量/总大小，支持单项移除/清空；点击设备立即发送队列。 |
| 3. 接收 | `LocalSendTransport.kt`、`LocalSendService.kt`、`FileTransferPage.kt`、`DesktopUi.kt`、`MainActivity.kt` | 全局接收确认弹窗（来源设备/类型/IP、文件列表与总大小、文本预览，可接收/拒绝，拒绝返回 `403`）；提供「自动接收」开关并持久化。 |
| 4. 传输进度 | `LocalSendService.kt`、`FileTransferPage.kt` | 每文件独立进度条、百分比、已传/总大小、EMA 实时速度、预计剩余时间；发送端与接收端均支持取消，取消/失败自动清理 `.part` 临时文件。 |
| 5. 接收保存路径 | `DesktopTransferPlatform.kt`、`AndroidTransferPlatform.kt`、`AppSettings.kt` | 电脑端默认系统下载目录，通过 `JFileChooser` 修改并持久化到 `Preferences`（同时同步给旧附件隧道 `receiveAttachment`）；手机端默认 `Download/FreeControl`（API 29+ 走 MediaStore 免存储权限，API 26–28 走应用外部下载目录），通过 SAF `OpenDocumentTree` 自定义并持久化。 |
| 6. 历史记录 | `LocalSendHistoryCodec.kt`、`LocalSendService.kt`、`FileTransferPage.kt` | 持久化收发记录（最多 200 条，原子临时文件写入）：方向、文件名/摘要、大小、时间、对端、状态与错误原因；文本支持复制，电脑端接收文件支持打开所在位置，支持二次确认清空。 |
| 7. 复用 LocalSend v2 协议 | `transfer/LocalSend.kt`、`LocalSendReceiver.kt` | 保留既有 `API`、`PREPARE`、`ATTACHMENT`、`PATH_HEADER`、`httpHead`、`metadata`、`uploadRoute`、`sendAttachment` 契约不动，在同文件扩展 `REGISTER`/`UPLOAD`/`CANCEL`/`INFO`、分块传输解析、安全相对路径校验与共享 DTO；`LocalSendReceiver.kt` 改为复用共享 `validFileName` 与 `writeHttpReply`。 |
| 8. 界面风格与语言 | `FileTransferPage.kt`、`PmIcons.kt`、`DesktopUi.kt`、`Shell.kt`、`ConnectScreen.kt`、`strings.xml` | 电脑端与手机端共用 Halo 深色主题 `FileTransferPage`，全简体中文。电脑端顶部切换「控制台 / 文件互传」；手机端未连接时可从 `ConnectScreen` 顶栏进入，已连接时为底部/侧边栏第 6 项「互传」。 |

## 已验项

1. **桌面与安卓编译 + 全量自测**
   - 命令：`.\gradlew.bat :composeApp:desktopTest :composeApp:compileGithubDebugKotlinAndroid --stacktrace`（首次修复 `FileTransferPage.kt` 中 `RoundIconButton` 参数名 `tint` → `content` 及 `LocalSendLanTest.kt` 局部 `@Volatile` → `AtomicReference` 后通过）。
   - 命令：`.\gradlew.bat :composeApp:desktopTest --stacktrace` → **BUILD SUCCESSFUL**（40s）。
   - 测试统计（来源 `composeApp/build/test-results/desktopTest/*.xml`）：**32 个测试类、146 条用例、0 失败、0 错误、0 跳过**。
     - 其中新增 `LocalSendLanTest`：**8/8 通过**（1.604s），覆盖：双向多文件/空文件/嵌套文件夹/同名防覆盖、文本消息确认弹窗与内联保存、拒绝接收返回 403 且不落盘、传输中途取消删除 `.part`、路径穿越/Windows 保留名返回 400 与 SHA-256 不匹配返回 422、`GET /info` + `POST /register` + 自指纹过滤 + `chunked` 上传与工具函数、设置与历史持久化与清空、组播 JSON schema 校验。
     - 原有 `LocalSendTest`：**3/3 通过**（0.155s），原有加密隧道静默收件未被破坏。
     - 原有 `OfficeAccessTest`：**2/2 通过**（0.001s）。
2. **发行包构建与校验**
   - 命令：使用 `C:\Users\Administrator\.android\debug.keystore`（与已发 `v1.4.27` APK 同签名指纹 `ae97961ffa48fb7a9aa5f44fb5fefeca15ca5271de5e3de4c10a25d8174ebe6f`）执行 `.\gradlew.bat :composeApp:assembleGithubRelease :composeApp:packageMsi :composeApp:packageExe --stacktrace` → **BUILD SUCCESSFUL**（3m 40s）。
   - 产物（位于未跟踪目录 `release-assets-1.4.28/`）：
     - `FreeControl-1.4.28.apk`（3,385,260 字节，SHA-256：`f93f6491f15f71a939888a5ea949c5e54563976d2384c399040917bdc4830d3d`）
     - `FreeControl-1.4.28.exe`（98,993,664 字节，SHA-256：`f46aeabdd3ac013e001461504fe2e5790d19277ad0aa3afcd6deb373a42b7100`）
     - `FreeControl-1.4.28.msi`（98,438,180 字节，SHA-256：`f67bda0855f6dab3e4b7308edb782b17c2c808aded6ba251d16bf02e5c34a737`）
     - `SHA256SUMS.txt`（267 字节）
   - `apksigner verify --print-certs` 确认签名指纹与 `1.4.27` 完全一致（可覆盖安装）。
   - `aapt dump badging` 确认 `package: app.phoneinput`, `versionCode='10428'`, `versionName='1.4.28'`, 含 `android.permission.CHANGE_WIFI_MULTICAST_STATE`。

## 未验项与已知缺口

1. **主人真机验收（未做）**：需在真实电脑与手机同局域网下验证：互相发现、电脑→手机与手机→电脑双向各传一个文件、接收确认弹窗与拒绝、自动接收开关、传输进度/速度/剩余时间/取消、修改保存路径并重启保留、历史记录查看与清空。
2. **UI 自动化（按要求未做）**：未做 UI 截图与自动化点击测试；建议真机顺带确认手机竖屏底部 6 项导航栏宽度与平板横屏侧栏显示。
3. **与官方 LocalSend App 实机互通（未验）**：当前环境未安装官方 LocalSend App，未进行实机发现/互传验证；代码按 LocalSend v2 规范实现（`224.0.0.167:53317`、`/api/localsend/v2/{info,register,prepare-upload,upload,cancel}`）。
4. **协议缺口**：
   - 本机服务端监听 HTTP（广播 `protocol: "http"`），未内置自签 TLS 证书 HTTPS 服务端（客户端已支持连接 HTTPS 对端并校验证书 SHA-256 指纹）；若某版本官方 LocalSend 强制只发 HTTPS，需补自签 TLS 服务端。
   - 暂未实现 `download: true` 反向链接下载与 PIN 校验（`401` 场景客户端已做中文提示）。
5. **Android 后台收件**：仅在应用打开/进程存活时监听 `53317` 并持有 `MulticastLock`，系统回收进程后停止收件。
6. **Windows 防火墙**：首次运行监听 `53317`（TCP/UDP）可能触发 Windows 防火墙放行提示，需选择允许专用网络。
7. **Linux 安装包**：本机为 Windows，未构建 `.deb` / `.rpm`。
