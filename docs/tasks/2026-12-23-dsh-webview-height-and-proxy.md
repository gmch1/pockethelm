# 修复 DeepSeek 内嵌网页登录后白屏与代理连接死锁（2.0.11）

状态：已发布（2.0.11 / 58）

## 需求与验收

- 用户目标：修复 DeepSeek（dsh）内嵌网页完成登录后白屏无法使用的问题，并更新发布新版本到商店。
- 本次范围：
  1. Android 端修复 Compose `AndroidView` 包裹 `WebView` 时根容器百分比高度塌缩为 `0px` 导致的登录后白屏，完善 `DshBrowser` / `DshWebShell` 的 `Column` 布局约束，并在 12 秒空白页检测中核对根元素渲染高度。
  2. 修复 `DshWebProxy` 并发满 8 条连接直接丢弃新连接的问题（改为 `kotlinx.coroutines.sync.Semaphore(8)` 限流排队，仅对获取许可设 15 秒超时，不影响已建立的 WebSocket 长连接）。
  3. 修复开发机 `web-entry` 使用 `ncat -w 8` 时对端关闭 keep-alive 导致 `CLOSE-WAIT` 死锁的问题（改为标准库 Python 双向桥接 `scripts/dsh/web_bridge.py`，上游 EOF 时立即刷出并退出，不再依赖外部 `ncat`）。
  4. 补充单元测试、真机高度回归测试，部署本机 `web-entry`，构建并验证正式签名 `2.0.11 (58)` APK 后发布到商店并核验 v1/v2 签名与完整下载包。
- 必要约束与依赖：保持 `com.gmch.codexremote` 包名与既有正式签名不变、不可调试；保留用户配对与历史数据；不在公开文档中写入凭据、私钥或用户会话内容。
- 发布要求与已有授权：用户已明确要求修复后直接更新到商店发布新版本，沿用已有本地签名与商店上传配置。

## 实现与验证

- 改动摘要与关键文件：
  - `android/app/src/main/java/com/gmch/codexremote/DshWebShell.kt`：为 `WebView` 显式设置 `ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)`；`DshBrowser` 自持 `Column(Modifier.fillMaxSize())` 并为 `AndroidView` 使用 `Modifier.weight(1f).fillMaxWidth()`；`DshWebShell` 以 `Box(Modifier.weight(1f).fillMaxWidth())` 承载 `DshBrowser`；12 秒空白检测同步核对 `document.documentElement` 与 `document.body` 的 `getBoundingClientRect().height > 0`。
  - `android/app/src/main/java/com/gmch/codexremote/DshWebProxy.kt`：将非阻塞 `tryAcquire()` 丢连接改为 `kotlinx.coroutines.sync.Semaphore(8)` 限流排队（仅对 `slots.acquire()` 设 15 秒超时），并在转发结束后 `shutdownOutput()`。
  - `scripts/dsh/web_bridge.py`、`scripts/dsh/install_web.py`：以纯 Python 双向桥接替换 `ncat -w 8`，上游关闭 TCP 时立即关闭 stdout 并退出，客户端半关闭时仍刷完响应。
  - 测试与文档：新增 `android/app/src/test/java/com/gmch/codexremote/DshWebProxyTest.kt`、`scripts/dsh/test_install_web.py`；在 `android/app/src/androidTest/java/com/gmch/codexremote/DshBrowserDeviceTest.kt` 新增 `fullHeightRootRendersNonZeroHeight`；版本号升至 `2.0.11 (58)` 并更新 `README.md`。
- 代码版本与源码快照标识：
  - 工作区基线 `27fcb9ec`（分支 `feat/dsh-shared-host`，含本轮及此前未提交改动）。
  - `android`、`scripts`、`server` 已跟踪与新增文件共 188 项，按路径排序的 SHA-256 映射 JSON 摘要为 `8a4b1bff9d66c5485fe4ccd7d181e2df91308f6885789db2f118d199cd7f9714`（见 `~/.local/state/pockethelm/release-2.0.11/verified-local.json`）。
- 现场根因复现与验证（用户无线调试真机，Android 17，Android System WebView `157.0.8103.50`）：
  - 现场抓取正式版 `2.0.10 (57)` 白屏状态：渲染进程（约 272 MB RSS）与 WebSocket 心跳均活跃，同时开发机上 7 个 `ncat` 进程中有 6 个卡死在 `CLOSE-WAIT`。
  - 使用独立隔离 `com.gmch.codexremote.preview` debug 包复现并通过 Chrome DevTools（CDP）抓取 DOM：`window.innerHeight = 834`，但 `html` / `body` / `#root` 的 `getBoundingClientRect().height` 均为 `0px`（Compose `AndroidView` 默认 `WRAP_CONTENT` 测量触发 WebView 百分比高度塌缩）。
  - 加上 `MATCH_PARENT` 后同机复测，`html` / `body` / `#root` 高度均恢复为 `834.46px`，登录后界面完整渲染。调试结束后已卸载该机临时 `preview` 与 `preview.test` 包并清理反向转发，保留用户正式版与数据。
- 自动化检查：
  - `python3 -m unittest discover -s scripts/dsh -p 'test_*.py' -v`：20 项通过，0 失败。
  - `python3 -m unittest discover -s scripts/pairing -p 'test_*.py' -v`：13 项通过，0 失败。
  - `python3 scripts/dsh/install_web.py <本机 IPv4> <端口>`：已更新本机 `web-entry` 与 `web_bridge.py`；本机直连与真实跳板 SSH（`pockethelm-dsh-web-v1`）均返回 `HTTP/1.1 401 Unauthorized`（14077 字节登录页），并在上游关闭后 29ms 内干净退出（无 `CLOSE-WAIT`）。
  - `python3 scripts/export_source.py`：192 个白名单源码文件校验通过。
  - `./gradlew --offline --max-workers=2 -PpockethelmTestBuildType=release :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease :app:assembleReleaseAndroidTest`：构建成功；JVM 单测 193 通过、1 跳过（独立 SSH 用例）、0 失败；`lintRelease` 0 错误、12 警告。
  - `git diff --check`：通过。
- 真机验证（专用测试机 `129`，Android 13，WebView `104.0.5112.97`，包名 `com.gmch.codexremote`）：
  - 覆盖升级验证：从商店原包 `2.0.10 (57)` 写入隔离配对并覆盖升级到 `2.0.11 (58)`，`StoreUpgradeDeviceTest#seedPairing` 与 `verifyPairing` 2/2 通过，验证配对、设备身份与主机信任保留。
  - 正式包界面验证（基于最终待发布 APK `1f13ebc2...`）：6/6 全部通过，0 跳过，覆盖真实跳板 SSH 登录页（经新部署 `web_bridge.py`）、内联脚本前兼容注入、百分比满高根容器非零高度（`fullHeightRootRendersNonZeroHeight`）、空白页 12 秒提示与手动重载、Codex 长按补充、引擎切换无旧入口。
  - 私有证据：`~/.local/state/pockethelm/release-2.0.11/` 下的 `build.log`、`verified-local.json`、`seedPairing.txt`、`verifyPairing.txt`、`device.txt`。
- 待发布 APK 核对：
  - 位置：`artifacts/PocketHelm-2.0.11.apk`（与 `android/app/build/outputs/apk/release/app-release.apk` 及真机测试包逐字节一致）。
  - 版本：`2.0.11`（`versionCode=58`），包名 `com.gmch.codexremote`，不可调试（无 `application-debuggable`）。
  - 正式包 SHA-256：`1f13ebc2742dacbf19f303063fca01d6f6ca17ec3dd343bd5ca8bc1a0220d7eb`。
  - 测试包 SHA-256：`0d9cf501871633e853ce2ef6d5bb2f71679a9279d7047dcfe0ac6dd309586fa5`。
  - 签名摘要：`54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5`（与原商店条目一致）。
- 测试清理结果：`129` 已自动卸载 `com.gmch.codexremote.test`、清理临时转发并复查持久权限基线；用户无线调试手机已卸载临时 `preview` / `preview.test`；开发机无残留 `ncat` / `web_bridge` 进程。
- 已知限制与未验证项：正式包真机测试未登录生产账号（登录后真实渲染由同机隔离 `dsh` 实例 + CDP 实测覆盖）。

## Review

### R1 `DshWebProxy` 超时作用域不得覆盖长连接

- 状态：已关闭。
- 位置、触发条件及影响：`DshWebProxy.kt` 改造限流排队时若将 `withTimeoutOrNull(15_000)` 包在 `socket.use(forward)` 外层，会导致已建立的 WebSocket 连接在 15 秒后被强行取消。
- 修复验收要求：超时仅包裹 `slots.acquire()`，`socket.use(forward)` 在超时作用域外执行。
- 修复与验证：已调整为仅对 `slots.acquire()` 设 15 秒超时，`DshWebProxyTest` 验证 16 并发突发连接全部排队完成。
- Codex 复查结论：已验证关闭。

### R2 高度回归用例异步读取竞态

- 状态：已关闭。
- 位置、触发条件及影响：初版 `DshBrowserDeviceTest#fullHeightRootRendersNonZeroHeight` 在循环内声明局部变量接收异步 `evaluateJavascript` 回调，导致 `129` 首轮误报失败。
- 修复验收要求：使用 `AtomicBoolean` 跨轮次同步状态并在失败信息中输出实际三项高度，重跑正式包全部真机用例通过。
- 修复与验证：已修正并同步收敛 `DshBrowser` / `DshWebShell` 的 `Column` `weight(1f)` 布局，重建正式包后在 `129` 上 6/6 全部通过。
- Codex 复查结论：已验证关闭。

整体结论：review 通过。

## 发布或完成

- 最终代码与测试产物一致性：上传文件与本地构建产物、`129` 真机最终测试产物、公开商店完整下载包四者 SHA-256 均为 `1f13ebc2742dacbf19f303063fca01d6f6ca17ec3dd343bd5ca8bc1a0220d7eb`（16,296,042 字节）。
- 商店验证：2026-12-23 23:33（北京时间，`2026-12-23T15:33:30+00:00`）原商店条目已更新至 **2.0.11（58）**；上传回执、更新说明、推荐版本、v1 与 v2 索引证书签名及完整下载核验全部通过（证据位于 `~/.local/state/pockethelm/release-2.0.11/` 下的 `upload.json`、`store-verified.json`、`modern-index-signature.log`、`download.apk`）。
- 完成时间及说明：2026-12-23 23:35 完成并发布。
