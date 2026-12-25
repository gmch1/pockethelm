# 历史消息去图、首屏快载与大输出按需加载（2026-12-25）

状态：已发布 2.0.14（61），配套开发机服务已部署。

## 需求与验收

- 用户目标：解决包含大体积 AI 生成图片的历史会话（如 图片密集型 87.7 MiB 会话经腾讯云跳板加载耗时 28.78 秒）首次打开过慢的问题，完整落地**方案 A**：
  1. 服务端（`pockethelmd`）剥离客户端不会使用的内嵌图片 Base64 数据与不透明密文，保留图片路径按需加载；
  2. 客户端冷打开首屏优先拉取最近 20 条消息，随后由后台补齐历史窗口；
  3. 经能力协商对超长工具输出、文件 diff 与超长文本做预览截断，点击时按需通过 `thread/items/read` 加载全文。
- 必要约束与依赖：
  - 基于 `main`（`79233a1b`）创建分支 `feat/2026-12-25-compact-history`。
  - 严格向后兼容 2.0.13 及更早版本客户端：旧客户端自动享受无损剥图，不接收需新客户端解析的截断文本/diff。
  - 直连 Codex 模式不发送 `pockethelmCompact` 字段，避免上游 schema 拒绝。
  - 保留未跟踪文件 `docs/tasks/2026-12-25-reader-history-timing.md` 不改动不提交。

## 实现与验证

- **Subagent 方案评审（实施前）**：由 `Plan A Architecture Reviewer` 审查发现并提前修正 8 项边界问题（F1–F8），全部纳入实现：
  - **F1**：仅在空缓冲区冷打开（`buffer.items.isEmpty() && !buffer.hasOlderPages`）使用 `limit = 20`，刷新与补齐维持 `limit = 100`，且 `latest()` 重置窗口时重装 `prefetched` 避免刷新清空历史。
  - **F2**：`ReviewSheet` 选中状态改按 `(turn, itemId, fileIndex)` 身份键控、`applyHistorySnapshot` 保留已水合的完整 `fileChange` 不被后续精简刷新降级、截断态禁止引用行号、服务端按与 Android `digestParts` 一致的算法生成 `pockethelmVersion`。
  - **F3**：服务端严格按 UTF-16 码元计量并控制 `head + marker + tail <= limit`；`dynamicToolCall.contentItems` 保持 JSON 数组；`mcpToolCall` 同时检查 `result` 与 `error`；`userMessage` 处理 `content[].text`；JSON 序列化字段采用保守下界避免 Go `\u003c` 与 `org.json` 转义差异导致 `fullItem()` 误判。
  - **F4**：`CodexWorkspace.flushDeltas` / `flushDelta` 保留服务端标记的 `originalLength > 0`，服务端不对非终态（`inProgress`/`streaming`/`running`/`pending`）条目做精简截断。
  - **F5**：`engine.go` 本地 Codex WebSocket `SetReadLimit` 提升至 `128 MiB`（手机侧 `MaxFrame` 维持 `32 MiB`）；`thread/items/read` 同步无损剥离内嵌 Base64 图像块（永不做文本/diff 截断）。
  - **F6**：审批页 `ApprovalBody` 对截断的 `fileChange` 增加明确警告与「读取完整改动」按需加载按钮，服务端同时跳过未结束 `fileChange` 截断。
  - **F7**：在 `forwarded` 检查前拦截 `thread/items/list` 与 `thread/items/read` 并写时复制（不原地污染共享结构）；`Notify()` 在 `encode` 前对非请求 `item/*` 剥图；`poll()` 在 `observeHead` 前剥图；`findUserMessages()` 同步携带 `pockethelmCompact`。
  - **F8**：移除 `ProcessRow` 上方多余的 `LongMessage` 按钮，改为点击截断行直接拉起提升到 `ChatTimeline` 的等宽 `TextReader` 按需加载全文；`plan` 保持 `120_000` 阈值不被提前截断。
- **改动摘要与关键文件**：
  - Go 服务端：`server/internal/host/compact.go`（新增）、`server/internal/host/engine.go`、`server/internal/host/server.go`、`server/internal/host/server_test.go`。
  - Android 客户端：`TranscriptContent.kt`、`Protocol.kt`、`application/CodexWorkspace.kt`、`application/HistoryWindow.kt`、`application/CodexThreadSync.kt`、`engines/codex/CodexEngineClient.kt`、`RemoteViewModel.kt`、`ReviewUi.kt`、`WorkspaceUi.kt`、`CodexChat.kt`、`RemoteContent.kt`、`MainActivity.kt`、`HistoryWindowTest.kt`、`TranscriptContentTest.kt`、`RemoteSendRealtimeTest.kt`。
- **本地隔离实测（目标 87.7 MiB 图片密集型 会话）**：
  - 改前 `limit=100`：`13,661,945 B`（13.03 MiB），本机 `279.2 ms`。
  - 改后 `limit=100`（旧客户端无损剥图）：`230,089 B`（224.7 KiB，**减少 98.3%**），本机 `222.4 ms`。
  - 改后 `limit=100 + compact=true`：`229,921 B`（224.5 KiB），本机 `210.9 ms`。
  - 改后 `limit=20 + compact=true`（新客户端首屏冷打开）：`27,268 B`（26.6 KiB，**减少 99.8% / 501 倍**），本机 `131.9 ms`。
- **自动化与真机检查**：
  - Go：`cd server && go vet ./... && go test -race -count=1 -v ./...` — 全部通过（含新增 `TestStripMediaAndCompactHistory`）。
  - Android JVM + Release：`./gradlew testDebugUnitTest compileDebugAndroidTestKotlin compileReleaseKotlin lintVitalRelease` — 全部通过（含新增 `serverCompactMetadataPreservesVersionAndHydrationAcrossRefreshes`）。
  - 真机验证（`M2104K10AC` / Android 13，隔离包 `com.gmch.codexremote.preview`）：
    - 6 套核心仪表测试（`RemoteSendRealtimeTest`、`ReadingUiDeviceTest`、`ApprovalInteractionTest`、`RemoteNewThreadTest`、`MessagePhotosDeviceTest`、`ReceiptMarkdownDeviceTest`）：**71/71 PASS**，OEM 弹窗 0 次（日志：`~/.local/state/pockethelm/device-test/compact-history-device.txt`）。
    - `HostServiceDeviceTest`（连接本地 Go `TestPhoneFixture`）：**1/1 PASS**，OEM 弹窗 0 次（日志：`~/.local/state/pockethelm/device-test/compact-history-host-service.txt`）。
    - 已卸载 `com.gmch.codexremote.preview` 与 `.preview.test`，确认正式包 `com.gmch.codexremote`未受影响。

## Review

- 实施前经 `Plan A Architecture Reviewer` subagent 完成全仓对抗性方案评审（F1–F8 全部在编码阶段一次性解决）；实现完成后复核全部 diff、Go `-race`、Android JVM/Release 与真机 72 项用例全部通过。

## 发布或完成

- 已完成部署与商店发布，详见文末正式包验收记录。

## 工作区复查（2026-12-25）

复查基线为 79233a1b（2.0.13 / 60），当时改动未提交。使用仓库外单独编译的 pockethelmd、独立状态目录和现有腾讯云跳板 SSH 访问同一台开发机。未替换线上服务，未发送模型消息。SSH 初始化 819 ms，20 项精简响应 27,268 B / 182 ms，100 项兼容响应 230,089 B / 318 ms，100 项精简响应 229,921 B / 323 ms。均为单次 RPC，不含手机渲染。首屏与后续页拼接前 100 项的轮次和条目标识与兼容页一致。4 张图片路径均存在，按需各读取 16 B 成功，另验证一条截断命令的全文读取返回对应条目。

隔离副本 Go 现有测试（-race）与 vet 通过。JVM 201 项中 198 通过、1 跳过、2 个额外审查用例失败，另有 1 个隔离 Go 审查用例失败。未重复跑真机，核对已有 71+1 项通过记录。证据 ~/.local/state/pockethelm/reader-timing/review.1f91Tv/。初次复查结论为待修复。

### R1 审批页无法读取完整改动

CodexChat.kt:162–183 的 LocalCodexContent 仅包住时间线，审批弹层在其外。MainActivity.kt:211、230 取到 null 时不显示读取按钮，仍能确认。静态检查。显式传入全文加载回调，并通过实际聊天入口验证超长审批内容能读到尾部。

复查关闭。审批页显式接收 readFull 回调。正式包真机从聊天入口打开审批单，点击读取并确认尾部标记出现，未提交审批。

### R2 超长补丁被当作完整内容

CodexEngineClient.kt:158–165 只保留前 120000 个 UTF-16 单元，仍设置 truncated=false。RemoteViewModel.kt:978 同时清除 originalLength。隔离 JVM 用例 largePatchTailMustRemainAccessible 失败。应能访问完整尾部或明确保留截断状态与全文入口，未读全时不能按完整补丁引用。

复查关闭。按需读取保留完整单文件 diff，时间线摘要仍设长度上限并保留原始长度。超限回归用例通过。

### R3 刷新时同路径的新版本被旧补丁覆盖

Protocol.kt:211–216 的 keepHydrated 不验证版本。相同 ID、轮次、状态、路径但补丁版本变更时仍接受先前引用。隔离 JVM 用例 changedPatchMustInvalidateCitation 失败。按逐文件版本核对后才允许复用，文件补丁不走通用文本长度判断。

复查关闭。复用已加载的文件改动需逐项匹配路径和内容版本。版本摘要覆盖完整 diff，拒绝已变化的旧引用。JVM 新增用例通过。

### R4 图片开头的工具输出丢尾部文字

compact.go:145–147 以 data:image 开头就替换整串，连同换行后的错误信息一起丢弃，全文读取也使用相同逻辑。隔离 Go 用例 TestReviewToolOutputTail 失败。仅替换匹配的图片片段，验证历史、全文、实时事件均保留前后文字。

复查关闭。只替换匹配的图片数据段。Go 用例验证图片前后文字在兼容历史、精简历史与实时事件中保留。

### R5 正式包回归测试等待条件

首次真机 39/40，RemoteNewThreadTest 在历史消息出现后、对应的发送气泡移除前就断言队列为空。调整测试等待条件以同时核对同一 clientId 的正式消息与发送记录，保留原断言。仅重建测试包，正式 APK 完全一致，重跑 40/40 通过，关闭。

## 2.0.14（61）正式包验收

- 代码版本基线 79233a1b。android、scripts、server 含新增文件共 190 项 SHA-256 路径映射摘要 13fcfd8fac41280464c405652d64514fa07e0bac82ea0ea13cc22ae619080a7a。证据 ~/.local/state/pockethelm/release-2.0.14/ 中 verified-local.json、build.log、go.json、first.txt、device.txt、deploy.log、measure.log。
- 正式包 assembleRelease、assembleReleaseAndroidTest、testReleaseUnitTest、lintRelease 成功。JVM 200 通过、1 个独立 SSH 用例跳过。Lint 0 错误、20 警告、1 提示。Go test -race 35 通过，1 个外置手机联合夹具跳过，go vet 通过。
- 129 Android 13，com.gmch.codexremote 正式包不可调试，签名与商店 2.0.13 一致。隔离配对覆盖升级检查 2/2，正式包 UI 与脚本 RPC 测试 40/40。重装后权限复查通过，已卸载测试包。最终测试包 SHA-256 2c986756db7ebe41cde9469db0e2d6d7eebefbaafef9387b4c2e8a550ac46d58。
- 部署前确认无待发项，临时限制重启范围为服务主进程，完成后移除临时配置。Codex 守护进程保留，开发机服务自启、运行状态和实际二进制通过核验，二进制 SHA-256 aea91221f6a0b2b3064f994f20ab4ca2ed42ddf8fc9ec240fc3e1474dee9375c。线上跳板实测首屏历史 RPC 27,268 B / 234 ms，兼容页 230,089 B / 500 ms；前 100 项顺序核对一致，4 张图片均能按需读取文件头。该时间不包含 SSH 建连及手机端渲染，直连路径不会自动剥图。没有发送付费消息。
- 2026-12-25 23:04（北京时间）在原条目发布 2.0.14（61）。上传回执、说明、推荐版本、v1/v2 索引与签名验证通过。公开下载与真机正式包 artifacts/PocketHelm-2.0.14.apk 逐字节一致，SHA-256 为 8adaac0df0335692e37e677782a2ed33baaf0908364b8d0c5c1dbec950ae1174。
