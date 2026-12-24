# 全仓审计高危缺陷与性能综合加固（2026-12-25）

状态：已发布（2.0.12 / 59，开发机 `pockethelmd` 已更新并在线）

## 需求与验收

- 用户目标：修复 2026-12-25 全仓审计（经双 subagent 复核与 DSH `session-03c097db-abd9-4fed-8df5-ed6fd69d2288` 独立对抗性 review 确认）中暴露的全部 P0/P1、7 项新增盲点及高收益 P2 问题，并由并行 review subagent 对完整改动逐项审查、修复全部问题后提交推送。
- 必要约束与依赖：
  - 基于 `main`（`e62fbd1a`）创建分支 `fix/2026-12-25-audit-hardening`。
  - 严格忽略且不提交仓库内既有未跟踪文档 `docs/tasks/2026-12-24-dsh-go-forward.md` 与 `docs/tasks/2026-12-24-dsh-go-remote-review.md`。
  - 保留项目内符号链接逃逸拦截、`..` 穿越拦截、`editors.protect` 同步耐久语义及旧客户端协议兼容。

## 实现与验证

- 改动摘要与关键文件（35 个文件）：
  - **Go 服务端（`server/`）**：
    - `server/internal/host/server.go`：新增 `host/fileInfo` / `host/readFileChunk`（`os.OpenRoot` + `O_NOFOLLOW|O_NONBLOCK` + `f.Stat()` 防 TOCTOU/FIFO，拒绝空或 `/` 根目录，512 KiB 分块流式下载）；`fs/readFile` 以 `os.Lstat` 拒绝符号链接/设备/FIFO/>20 MiB；`fs/writeFile` / `fs/remove` 限制于 `/tmp/pockethelm-img-*` 并拒绝软链/目录/递归参数；拆离 `peer.resp` / `peer.out` 通道与自适应写超时（15s–90s）；只读 RPC 超时返回 JSON-RPC error 不踢连接；`Notify` 锁外编码、锁内非阻塞入队保证审批与 `resolved` 因果顺序并按 `session.follow` 过滤且识别 `*Delta`/`/progress` 丢弃策略；`poll` 读探测移出 `s.lock(t)` 并以 `threadEpoch` + `firstId` 防 TOCTOU、跨最多 4 页确认 `unknown` 行；`heads` 迁至内存（避开活跃会话淘汰）消除 3s SQLite 写放大；`pending` 上限 64 且覆盖 `thread/closed`/`archived`、`answer` 走 `slots` 限流且成功后删并支持 `result: null` / `error`。
    - `server/internal/host/engine.go`：移除 `decode` 双重 JSON 解析、`OpenCodex` `daemon start` 加 30s 超时、畸形 JSON 记录 stderr 且连续 5 次即退出。
    - `server/internal/host/store.go`：保持 `PRAGMA synchronous=FULL` 保证非重试 claim/receipt 崩溃耐久，新增 `done_at` 列，仅裁剪超过 7 天且超出最新 500 条的已完成记录；移除已废弃的 `Store.observe()`。
    - `server/internal/artifact/image.go`：`Publish` 以 `.publish.lock` 串行化、重复发布刷新 mtime、`prune` 维持 200 张 / 200 MiB 配额并清理超过 1 小时的残留 `.staging-*`。
  - **Android 客户端（`android/`）**：
    - 文件与图片链路（`ReplyImagePaths.kt`、`MarkdownText.kt`、`CodexEngineClient.kt`、`RemoteContent.kt`、`MessagePhotos.kt`、`WebSocketTunnel.kt`）：放行 `#L` 行锚点与字面 `%`/`[]`/空格；修复 `root="/"`（仍拦截隐藏目录 `cwd`）与 `rootOf()` 最长前缀匹配（含任务导出截图目录）；放行 `.github`/`.worktrees`、扩展文件白名单与无后缀文件名、深度提至 48；修复行内 `Code` 抹文件名及图文混排纯文本 `file://` 识别；`fileInfo` / `readChunkedBytes` / `downloadToFile` 传精确 `rootOf` 且逐块校验 `sizeBytes`/`modifiedAtMs` 防传输中被修改；支持 0 字节文件与私有临时文件分块流式落盘再写入 SAF URI；大图预览新增保存（使用具体 MIME `application/octet-stream` + 防连点 + 幻灯片一致性校验）；`WebSocketTunnel` 块写入、32 KiB 复写掩码缓冲、非分片零拷贝与上限受控缓冲。
    - 存储与 ANR / 写放大（`Storage.kt`、`CodexEditorStore.kt`、`ConversationCache.kt`、`EnvironmentStore.kt`、`EnvironmentController.kt`）：`Vault` 拆分 `prefsLock` 与无锁加解密，缓存 `(encodedCiphertext, plaintext)`（上限 256）彻底避免跨实例陈旧；`EnvironmentStore` 加 `@Synchronized` 消除跨线程竞态、`trust()` 保持同步；`ConversationCache` 尊重 `Application` 隔离目录、应用级 Room 单例并按 32 窗口去重；`RemoteViewModel` 草稿 400ms 防抖且在 `openThread`/`createThread`/`back`/`leave`/`background`/`onCleared`/`send`/`resolveSubmission` 中正确 flush，流式快照降频至 4s，偏好写入串行化于 `prefsDisk`。
    - 协议、状态与连接（`Protocol.kt`、`CodexWorkspace.kt`、`CodexChat.kt`、`RemoteViewModel.kt`、`SshTransport.kt`）：`RpcClient` 单 FIFO `dispatchQueue` 解耦读循环与主线程、隔离单事件异常、EOF 排空队列后再 `fail + onClosed`；`CodexConversation` 以 `StringBuilder` 聚合 delta 并在新 `item()` 前保序 flush；移除 `CodexChat` `replyLoad` 对 `state.lastSync` 依赖并按 `lastLiveEventThreadId` 抑制流式期 `host/changed` 风暴；`inFlightAttachments` 保护发图期间不被 `back()` 误删且按 `generation == epoch` 释放；修复 `addAttachment` 越界崩溃、30s 相册回跳丢图、`connectInternal` 失败清理 `rpc`；`SshTransport.awaitRetired()` 端到端生效 30s 退出逃生阀。
    - DSH 与图片处理（`DshWebProxy.kt`、`DshViewModel.kt`、`DshWebShell.kt`、`AndroidManifest.xml`、`ImageProcessor.kt`、`ChatAttachment.kt`）：`DshWebProxy` 使用 `runInterruptible` + `Semaphore(12).tryAcquire`；`DshViewModel` 支持端口 `BindException` 回退 `0`、SSH 断线即时感知与 `retiringTransport` 防覆盖；`DshWebShell` 切设置/旋屏（含 `smallestScreenSize`）保留 WebView 并在覆盖时隐藏/清焦点/禁用底层 BackHandler/消费指针事件，补齐禁重定向且防并发的 `DownloadListener` 与 `onShowFileChooser` 异常防护；`ImageProcessor` 提前释放源字节并异常 `recycle()`；`ChatAttachment` 覆写 `equals`/`hashCode`。
  - **脚本（`scripts/`）**：`install.py` 保留 `pockethelm-dsh-web-v1` 并在 `fsync` 前 `fchmod(0o700)`；`server.py` 批量清理过期票据、失败回滚与输入校验；`shared_host.py` `LIMIT` 对齐 32 MiB。
  - **界面文案优化（`aa94abc8`）**：整理 Android 端 11 个界面的提示语、状态语与错误文案，去除开发术语和赘余表达，保持简洁自然中文。
- 自动化检查（最终全量重跑，全部通过）：
  - Go：`cd server && go vet ./... && go build ./cmd/pockethelmd && go build ./cmd/pockethelm-image && go test -race -count=1 ./...` — **全部通过**。
  - Python：`scripts`（10）+ `scripts/pairing`（13）+ `scripts/dsh`（20）+ `scripts/host`（4）— **47/47 全部通过**。
  - Android：`cd android && ./gradlew testDebugUnitTest compileDebugAndroidTestKotlin assembleDebug compileReleaseKotlin lintVitalRelease` — **197 通过 / 0 失败 / 1 跳过，BUILD SUCCESSFUL**。
- 真机验证（管理员已配置 ADB 测试机 `M2104K10AC` / Android 13，使用隔离包 `com.gmch.codexremote.preview`）：
  - 第一批 12 套仪表测试（`RemoteSendRealtimeTest`、`SessionRecoveryDeviceTest`、`EngineBoundaryTest`、`ImageAttachmentDeviceTest`、`MessagePhotosDeviceTest`、`DshBrowserDeviceTest`、`ReadingUiDeviceTest`、`ReceiptMarkdownDeviceTest`、`ApprovalInteractionTest`、`ComposerActionDeviceTest`、`RecoveryLifecycleTest`、`ResumeLifecycleTest`）：**92/92 PASS**，OEM 弹窗 0 次（日志：`~/.local/state/pockethelm/device-test/audit-hardening-instrument.txt`）。
  - 第二批 7 套仪表测试 + `RemoteSendRealtimeTest` 回归（`ListPullRefreshTest`、`RemoteNewThreadTest`、`RemoteRefreshCancelTest`、`MessageTimeDeviceTest`、`EngineSessionStoreDeviceTest`、`EngineClientDeviceTest`、`ImagePickerUiTest`、`RemoteSendRealtimeTest`）：初跑命中 `RemoteViewModel.send()` `flushDraftNow()` 时序竞态（见 R10）；修复后重跑 **42/42 PASS**（`RemoteNewThreadTest#realAppServerCreateAndFirstSendUi` 因无独立实机 app-server fixture 按预期 `assumeTrue` 跳过），OEM 弹窗 0 次（日志：`~/.local/state/pockethelm/device-test/audit-hardening-instrument-batch2-fixed.txt`）。
  - 端到端宿主服务联调（`HostServiceDeviceTest` + 本地 Go `TestPhoneFixture` 经 `adb reverse`）：**1/1 PASS**（Go `TestPhoneFixture` 16.06s 确认送达，OEM 弹窗 0 次，日志：`~/.local/state/pockethelm/device-test/audit-hardening-host-service.txt`）。
  - 合计覆盖 20 套真机仪表测试、113 个独立用例全部通过；测试结束后已卸载 `com.gmch.codexremote.preview` 与 `.preview.test`，清理 `/data/local/tmp/pockethelm-*` 与 `adb reverse` 规则，确认正式包 `com.gmch.codexremote`（2.0.11 / 58）及用户数据未受影响。

## Review

由 2 个并行 review subagent（Android Diff Reviewer + Server & Scripts Diff Reviewer）完成对抗性审查，全部问题编号记录并关闭如下：

### R1 服务端文件读取安全边界与 TOCTOU/FIFO 阻塞
- 状态：已关闭。
- 位置、触发条件及影响：`server/internal/host/server.go` 中 `host/fileInfo`/`host/readFileChunk` 接受空或 `/` 的 `allowedRoots` 且 `os.Open` 存在 TOCTOU/FIFO 阻塞；`fs/readFile` `os.Stat` 对 `/dev/zero`/FIFO/软链返回 size=0 绕过拦截；`fs/writeFile`/`fs/remove` 未校验 `/tmp` 软链/目录与 `recursive` 参数。
- 修复与验证：改为 `openHostFile` 拒绝空/`/` 根并经 `os.OpenRoot` + `O_NOFOLLOW|O_NONBLOCK` + `f.Stat()` 打开；`fs/readFile` 改 `os.Lstat` 校验普通文件；`fs/writeFile`/`fs/remove` 收紧正则、校验 `Lstat` 并剥离多余参数。已补充 Go 单测验证通过。

### R2 SQLite `synchronous=NORMAL` 耐久降级与按 `rowid` 裁剪破坏幂等
- 状态：已关闭。
- 位置、触发条件及影响：`server/internal/host/store.go` 在 WAL 下 `NORMAL` 可能在掉电后回滚 `claim`/`once`；按 `rowid` 裁剪会误删早插入但刚完成的队列记录。
- 修复与验证：恢复 `PRAGMA synchronous=FULL`（`heads` 已迁至内存无 3s 写盘），新增 `done_at` 列仅裁剪 7 天前且超出最新 500 条的完成记录；清理 `Store.observe()` 死代码与 `observeHead` 避开活跃线程淘汰。Go `-race` 单测通过。

### R3 `Notify`/`Serve` 锁外入队因果倒置、`*Delta` 漏匹配与 `answer` 限流/`result: null`
- 状态：已关闭。
- 位置、触发条件及影响：`Notify` 和 `Serve` replay 在释放 `s.mu` 后 `pushRawEvent` 可能导致 `serverRequest/resolved` 超过原审批请求；`droppable` 漏掉 `outputDelta`/`summaryTextDelta`/`/progress`；`go s.answer` 未受 `slots` 限制且漏判 `result: null`。
- 修复与验证：锁外编码、锁内非阻塞入队；补全 `droppable` 后缀；`Serve` 检查键存在性并经 `slots` 限流 `answer`。Go `-race` 单测通过。

### R4 `poll()` 释放锁 TOCTOU、`main.go` 半关闭悬挂、畸形帧静默与 `artifact.prune` 并发
- 状态：已关闭。
- 位置、触发条件及影响：`poll()` 探测与加锁之间可能被 `turn/start` 改变状态；`main.go` `CloseWrite()` 无法排空且可能卡 50s；`engine.go` 静默丢弃畸形帧；`artifact.prune` 并发竞争且未刷新重复发布 mtime / 清理 `.staging-*`。
- 修复与验证：`poll()` 新增 `threadEpoch` + `firstId` 复核并将 `thread/resume` 移入锁内；`main.go` 恢复 `c.Close()`；`engine.go` 记录 stderr 且连续 5 次失败退出；`artifact` 加 `.publish.lock`、`Chtimes` 与 `.staging-*` 清理。Go `-race` 单测通过。

### R5 脚本原子性与错误回滚
- 状态：已关闭。
- 位置、触发条件及影响：`scripts/pairing/server.py` 清理过期票据失败会令已写入 `authorized_keys` 的发码报错；`scripts/host/install.py` `chmod` 在 `fsync` 之后。
- 修复与验证：`server.py` 过期清理 `try/except OSError` 且 `update_authorized` 失败回滚新票据文件；`install.py` 在 `fsync` 前 `os.fchmod(0o700)`。Python 47/47 单测通过。

### R6 Android 草稿防抖丢失与 `resolve()` 竞态
- 状态：已关闭。
- 位置、触发条件及影响：`RemoteViewModel` `back()` 先清 `draftRevision` 使 `isCurrent()` 为 false、`openThread`/`createThread`/`leave` 未 flush、`onCleared` 在即将取消的 `viewModelScope` 落盘、`resolveSubmission` 未等新草稿落盘。
- 修复与验证：改为 `flushDraft(detached)` 与 `suspend fun flushDraftNow()`，覆盖全部导航、生命周期与 `send()`/`resolveSubmission()` 路径。Android 单测通过。

### R7 `Vault` 跨实例陈旧缓存、`ConversationCache` 测试目录旁路与 `EnvironmentStore`/`trust()` 竞态
- 状态：已关闭。
- 位置、触发条件及影响：`Vault` 内存缓存未核对底层密文导致多实例陈旧；`ConversationCache` 用 `context.applicationContext` 绕过 `TestPrefsApp`；`EnvironmentStore` 跨线程读写无同步；异步 `trust()` 破坏同步契约与测试。
- 修复与验证：`Vault` 缓存 `(encodedCiphertext, plaintext)` 并按 `prefs` 密文校验；`ConversationCache` 保留 `Application` 实例并按 32 窗口去重；`EnvironmentStore` 加 `@Synchronized`、`trust()` 保持同步。Android 单测通过。

### R8 `Protocol` EOF 排空与 `CancellationException`、`CodexWorkspace` 顺序倒置、`ReplyImagePaths` / `CodexEngineClient` / `MarkdownText` 边缘缺陷
- 状态：已关闭。
- 位置、触发条件及影响：`Protocol` EOF 未等待 `dispatchQueue` 排空且 `onEvent` 抛取消会杀死消费协程；`CodexWorkspace.item()` 未刷新既有 `pendingDeltas` 致顺序倒置；`ReplyImagePaths` `root="/"` 放行点目录 `cwd`、`rootOf` 未选最长前缀、`allowedRoots` 漏任务截图目录；`readChunkedBytes`/`downloadToFile` 未校验每块 `sizeBytes`/`modifiedAtMs`；`MarkdownText` 命中 `imageToken` 后提早返回漏 `uriFileToken`。
- 修复与验证：逐一修复并补充 `ReplyImageTest` 与 `WebSocketTunnelTest`（含 70KB 掩码逐字节校验）。Android 197/197 单测通过。

### R9 DSH WebView 覆盖层焦点/返回泄漏、下载安全、`MessagePhotos` MIME 与 `SshTransport.retiring` 逃生阀
- 状态：已关闭。
- 位置、触发条件及影响：`DshWebShell` 覆盖设置页时底层 `WebView` 截获 Back/触摸/焦点，`DownloadListener` 允许重定向且无并发保护；`DshWebProxy` `Semaphore.tryAcquire` 在 `close()` 时阻塞线程；`MessagePhotos` 使用非法通配符 `"image/*"` 且无防连点；`RemoteViewModel`/`DshViewModel` 未调用 30s 超时逃生。
- 修复与验证：`DshBrowser` 增加 `visible` 控制可见性/焦点/BackHandler，覆盖层消费指针事件，下载禁重定向并防并发与正确传播取消；`DshWebProxy` 加 `runInterruptible`；`MessagePhotos` 改用 `"application/octet-stream"` + `saving` 守卫 + `targetIndex` 校验；`SshTransport` 新增 `awaitRetired()` 并在双 ViewModel 接入；`Manifest` 增 `smallestScreenSize`。全量构建与单测通过。

### R10 真机验证发现 `RemoteViewModel.send()` `flushDraftNow()` 占位竞态
- 状态：已关闭。
- 位置、触发条件及影响：`android/app/src/main/java/com/gmch/codexremote/RemoteViewModel.kt` 中 `send()` 在设置 `submitting[key] = clientId` 与 `sending = true` 之前调用 `flushDraftNow()` 挂起落盘；在真实设备磁盘 I/O 较慢时，点击发送后瞬间存在重复发送窗口，且 `RemoteNewThreadTest` 的 8 个首条发送用例因 `sending` 尚未置 `true` 提前退出等待而失败。
- 修复与验证：将 `flushDraftNow()` 移至 `submitting[key] = clientId`、`inFlightAttachments`、`addOutgoing` 与 `sending = true` 之后的 `try` 块首行，确保同步占位防连点且先刷盘再调用 `request.send()`。重跑 Android 单元测、`compileReleaseKotlin`/`lintVitalRelease` 及真机 `RemoteNewThreadTest` + `RemoteSendRealtimeTest`（42/42 PASS）与 `HostServiceDeviceTest`（1/1 PASS）全部通过。

### R11 二次整体 review：`Server.poll()` 对 `notLoaded` 会话先调 `thread/queue/list` 阻塞离线续发
- 状态：已关闭。
- 位置、触发条件及影响：`server/internal/host/server.go` 中 `poll()` 在 R4 调整锁顺序后，对 `status == "notLoaded"` 会话也在 `thread/resume` 之前调用了 `thread/queue/list`；真实 Codex daemon 会拒绝未加载会话的队列查询，导致被回收或重启后的会话排队消息永远无法自动续发。
- 修复与验证：仅在 `status == "idle"` 时在锁外查询 `thread/queue/list`；`status == "notLoaded"` 时加锁校验 `threadEpoch`/`firstId` 并 `thread/resume` 确认 `idle`/`!archived` 后再查 `thread/queue/list` 并派发。新增 `TestPollResumesNotLoadedBeforeQueueList` 并通过 `go test -race -count=1 ./...`；同步清理 `server_test.go` 冗余读文件行。

### R12 二次整体 review：直连模式文件保存漏预校验与分块响应缺失字段默认放行
- 状态：已关闭。
- 位置、触发条件及影响：`RemoteViewModel.downloadFileToLocal()` 在非宿主直连模式下未在下载前执行 `check(file == fileInfo(file.path))`，丢失了弹窗打开到点击保存期间的变更/软链替换校验；`CodexEngineClient.readChunkedBytes()` / `downloadToFile()` 在响应缺省 `sizeBytes`/`modifiedAtMs` 时以 `file.size`/`file.modified` 作为默认值导致静默放行。
- 修复与验证：在 `downloadFileToLocal()` 非分块分支补齐 `fileInfo` 预校验；分块校验改为 `chunk.has(...)` 显式存在性检查。

### R13 二次整体 review：`CodexConversation.delta()` 单条超限 flush 破坏消息顺序
- 状态：已关闭。
- 位置、触发条件及影响：`CodexWorkspace.kt` 中 `delta()` 在单个 `pendingDeltas` 条目超过 `MAX_ITEM_TEXT * 2` 时仅调用 `flushDelta(id)`，若此前已有其他尚未写入 `backingItems` 的 `pendingDeltas` 条目，会导致后续刷新顺序倒置。
- 修复与验证：改为调用 `flushDeltas()` 按原有插入顺序统一刷盘。

### R14 二次整体 review：`selectHost` / `togglePin` 失败回滚可能覆盖更新后的状态
- 状态：已关闭。
- 位置、触发条件及影响：`RemoteViewModel.kt` 中 `selectHost()` 与 `togglePin()` 异步持久化失败回滚时仅判断 `identity` 未比对当前值，连续切换时旧请求失败会覆盖新状态。
- 修复与验证：补齐 `it.useHost == enabled` 与 `it.pins == pins` 守卫，与 `toggleFollowUp()` 一致。

整体结论：二次全分支 review 与全量自动化/真机验证全部通过，所有问题均已修复并关闭。

## 发布或完成

- **开发机服务更新（2026-12-25 05:38 北京时间）**：
  - 执行 `python3 scripts/host/install.py --check` 与 `python3 scripts/host/install.py`，原子替换 `~/.local/share/pockethelm/host/pockethelmd`（SHA-256：`7b926c0ea36d6dac7409a1eb1f6c909e4da90fbd4c826d6fcc1d06df03c89b9d`）并同步更新 `~/.local/share/pockethelm/dsh/shared_host.py`。
  - 核验 `pockethelmd.service` 为 `ActiveState=active`、`SubState=running`、`UnitFileState=enabled`、`NRestarts=0`；`pockethelmd status` 返回“PocketHelm 服务已连接 Codex”；分发入口同时保留 `pockethelm-server-v1` 与 `pockethelm-dsh-web-v1` 路由。
- **正式签名包构建与真机验收（2.0.12 / 59）**：
  - 版本升至 `2.0.12`（`versionCode=59`），更新 [README.md](../../README.md)。源码快照覆盖 `android`、`scripts`、`server` 共 188 项文件，路径-内容哈希摘要 `563679f739ff75e5b7778f7ef7ba4ff8207afa1c9406506b1de9ce336e0b5eb8`。
  - `./gradlew --max-workers=2 -PpockethelmPreview=false -PpockethelmTestBuildType=release :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease :app:assembleReleaseAndroidTest` 通过。
  - 包名 `com.gmch.codexremote`，不可调试（无 `application-debuggable`），签名摘要 `54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5`（与 2.0.11 一致）。
  - 正式包 SHA-256：`44171d387f4da32ad3add47067632afc37bf4dcb4aac305866de7b0fd5c64b49`（16,345,226 字节，副本位于 `artifacts/PocketHelm-2.0.12.apk`）；release 测试包 SHA-256：`c2135e65893f93a89a225552246859e5f9d2ebf96c10fe2c954cd457f28722c6`。
  - 专用测试机（`M2104K10AC` / Android 13）完成 `2.0.11 (58) → 2.0.12 (59)` 覆盖升级测试（`StoreUpgradeDeviceTest#seedPairing` + `verifyPairing` **2/2 PASS**，配对/身份/信任完整保留）以及正式签名包 10 项界面与功能测试（含真实跳板 SSH `pockethelm-dsh-web-v1` 登录页、满高渲染、空白重载、长按补充、引擎切换、新建会话首条发送及全部 `MessagePhotosDeviceTest`，**10/10 PASS**，OEM 弹窗 0 次；测试包已自动卸载）。
- **商店发布与核验（2026-12-25 05:42 北京时间，`2026-12-24T21:42:58Z`）**：
  - 原商店条目已更新至 **2.0.12（59）**；上传回执、发布说明、推荐版本、v1 与 v2 索引证书签名及公开完整下载包核验全部通过，本地构建产物、真机测试包与公开下载包 SHA-256 逐字节一致（`44171d387f4da32ad3add47067632afc37bf4dcb4aac305866de7b0fd5c64b49`）。
  - 私有证据保存在 `~/.local/state/pockethelm/release-2.0.12/`（含 `build.log`、`verified-local.json`、`seedPairing.txt`、`verifyPairing.txt`、`device.txt`、`upload.json`、`store-verified.json`、`modern-index-signature.log`、`download.apk`）。
- 完成时间：2026-12-25 05:44，已提交并合入 `main` 推送远程。
