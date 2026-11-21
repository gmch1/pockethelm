# Codex 官方 App 聊天界面样式复刻

状态：已发布（0.4.31，未提交分支——按用户指令）

## 需求与验收

- 用户目标：按 OpenAI Codex 官方 App（iOS）的聊天界面样式重做 PocketHelm 的聊天体验，参考截图保存在已忽略目录 `.local/reference/codex-ui/`（01 主界面、02 用户消息长按菜单、03 输入区展开、04 力度/模型菜单、05 权限模式菜单、06 状态菜单）。
- 本次范围（聊天体验，三个引擎共用组件一并生效）：
  1. 聊天主题中性化：白底、近黑正文、灰色辅助文字；绿色只保留在品牌交互（列表页/导航）与 diff 增删数字、在线点；红色用于删除/减行。
  2. 时间线改为 Codex 式内联：思考摘要渲染为加粗黑色标题（进行中为灰色），工具调用渲染为灰色单行（行首图标 + 状态前缀 + 摘要 + 行尾 chevron），替换原"工作过程"折叠卡；点击行打开既有 detail sheet。
  3. 用户消息（历史/本地发送/排队）渲染为右对齐白色胶囊气泡，行内 `…` 溢出按钮 + 长按弹出菜单：排队项（编辑/立即发送/移出队列）、失败项（移除失败记录）、待确认项（解除待确认）。
  4. 回合 diff 徽章改为居中白色胶囊，`+N` 绿、`−N` 红。
  5. 输入区改为 Codex 胶囊样式：`+` 附件按钮、占位文案"在 <host> 上工作"、黑色圆形发送/停止按钮（回合进行中变停止）；dsh 引擎在输入区内提供 模型·力度 chip，点击弹出 Codex 式菜单（分组标题、当前项打勾）。
  6. 聊天页顶栏改为浮动样式：白色圆形返回钮 + 白色胶囊标题（含 cwd 小字）+ 圆形刷新/溢出按钮；dsh 的"引擎信息"与 codex 的"重命名"收进 ⋮ 菜单；停止按钮从 ChatRunHeader 移入输入区，ChatRunHeader 只保留状态行。
- 必要约束与依赖：不改变任何 ViewModel 状态机、发送/排队/审批逻辑与既有协议；纯展示层改动 + 展示层纯函数。ZCode 引擎共用组件一并获得新样式；其计划/模型设置底部弹窗与 quota 入口保留。审批弹窗、离线/错误横幅等功能性组件只做配色跟随主题，不重排版。
- 验收条件：
  - 单元测试通过，包括新增的行构建/行标签纯函数测试；`readingRows` 折叠行为按新设计更新。
  - 真机安装后：dsh 会话聊天页各元素与截图样式对应（顶栏、工具行、思考标题、用户胶囊、输入区、模型·力度菜单），发送/停止/排队菜单可用。
  - codex 与 zcode 引擎聊天页可正常打开、发送、停止，样式一致。
- 发布要求与已有授权：本次未提交、未发布；等待用户 review 后指令。

## 实现与验证

- 改动摘要与关键文件：
  - `AppStyle.kt`：PocketHelmTheme 中性白配色（surface 白、onSurface #161618、onSurfaceVariant #8a8a8e、中性 outline；品牌绿保留为 primary）。
  - `ChatStatus.kt`：新增 `processRowLabel` / `processRowSummary` / `processRowTitle` / `processStatusRunning|Failed` / `reasoningInProgress` 纯函数（状态集合按小写比较）。
  - `PendingMessage.kt`：`readingRows` 不再折叠"工作过程"，仅剔除空思考；`ChatRow` 移除 activity 字段，删除 `activityLabel/activityHasFailure`。
  - `WorkspaceUi.kt`：新增 `ChatTopBar`（浮动顶栏 + ⋮ 菜单）、`CircleIconButton`、`UserBubble`（右对齐胶囊 + `…` 菜单 + receipt）、`ReasoningHeader`、`AgentParagraph`、`ProcessRow`、`ComposerSetting(sChip)`；`ChatComposer` 重写（`+`/主机名占位/黑色发送·停止钮/设置 chip）；`ChatRunHeader` 去停止钮；`TurnDiffBadge` 居中彩色化；`ChatTimeline` 行渲染分支重写（新增 `acknowledge` 参数，`sessionId` 更名 `sessionKey`）。
  - `MainActivity.kt`：删除 `TimelineCard/OutgoingCard/ActivitySummary`（被共享组件替代）；codex 屏接线（stop 入输入区、重命名入 ⋮、host 占位）；`UserMessageBar` 中性配色。
  - `DshScreen.kt`：移除 ChatSettingsBar 与设置底部弹窗，新增 `dshComposerSettings` 映射 config → ComposerSetting（推理强度 + 模型分组）；⋮ 菜单承接"引擎信息"；stop/host/chip 接线。
  - `ZcodeScreen.kt` / `ZcodeViewModel.kt` / `DshViewModel.kt`：`hostLabel` 访问器；stop 移入输入区；dsh 增加 per-message `acknowledgeUncertain` 接线。
  - 测试：`ReadingRowsTest` 按内联行为重写；新增 `ProcessRowTest`（5 用例）；`MessageTimeDeviceTest` 改为验证 receipt 不发明时间；`ReadingUiDeviceTest` 三个用例按新交互更新（内联行、溢出菜单、逐行详情）；`LegacyEngineUiHarness` 修复 lint RememberReturnType。
- 代码版本或源码快照标识：分支 `feat-codex-ui-restyle`（基于 main 389718d3），改动未提交；最终校验以本快照 diff 为准（13 个文件，+533/−348）。
- 自动化检查：
  - `POCKETHELM_SIGNING_PROPERTIES=... ./gradlew -PpockethelmTestBuildType=release :app:testReleaseUnitTest :app:assembleRelease :app:assembleReleaseAndroidTest :app:lintRelease` — 全部通过；JVM 195 项：194 通过、1 跳过（既有 SshIntegrationTest 条件跳过）、0 失败；Lint 0 错误。
  - 真机 instrumentation：`scripts/android/device_test.py --class com.gmch.codexremote.ReadingUiDeviceTest,com.gmch.codexremote.MessageTimeDeviceTest` — 首跑 2 失败（测试自身布局问题与节点序取值，已修测试），修复后 **PASS: 10 device tests**（`instrument-2.txt`）；R28–R35 修复后复跑 **PASS: 10 device tests**（`instrument-3.txt`，对应最终 APK）。
  - 修复后 JVM：197 项（新增 renderKinds 8 断言与 key 稳定性用例）：196 通过、1 跳过、0 失败；lintRelease 0 错误。
- 真机环境：129（Xiaomi，Android 13 / MIUI），自建签名 release `com.gmch.codexremote` versionName 0.4.30（versionCode 40，本分支构建，未发布）。
- 真机验证：截图证据在 `.local/reference/pockethelm-restyle/`（10–26），对照 `.local/reference/codex-ui/`：
  - 13-chat-empty：浮动顶栏（返回圆钮 + 标题胶囊含 cwd + 刷新/⋮）、"空闲"状态行、输入区胶囊（+、占位"在 127.0.0.1 上工作"、黑色 ↑ 发送钮、模型 chip）。
  - 14-settings-menu：composer chip 弹出模型分组菜单（分组标题 qwen-token-plan-cn，当前项 "DeepSeek V4.1 Flash 1017" 打勾）。
  - 17-done：完成回合——工具行"已完成：bash · other >"、正文黑字、右对齐用户胶囊（行首清单图标 + "…" 按钮）+ receipt"已完成"、顶部消息定位条中性化。
  - 25-inflight：执行中——状态行"执行中"转圈、工具行"处理中：bash · other"、气泡 receipt"发送中"、composer 黑色圆形停止钮（白方块）。
  - 18-overflow-menu：⋮ 菜单含"引擎信息"；19-tool-detail：点工具行打开完整内容弹层（含 rawInput 与输出）。
  - 21-codex-chat / 23-relaunch：codex 引擎真实历史会话——内联工具行（`已运行 /bin/bash …`、红色 `失败：/bin/bash …`、`已修改 …`）、正文段落、顶栏胶囊；zcode 由共享组件与 ReadingUiDeviceTest 覆盖。**R28 修复后替换证据：28-codex-chat-fixed.png（历史用户消息"提交吧"为右对齐白胶囊）、29-dsh-turn-fixed.png（dsh 回合复拍）。**
- 待发布 APK：`android/app/build/outputs/apk/release/app-release.apk`（含 R28–R35 修复），SHA-256 `1a5e3d6bdbe8038f18a229beffc80572c8b481ff3db9fa38750f83a6c9dff84b`，versionName 0.4.30 / versionCode 40（本分支构建，发布需按项目流程递增版本）；签名配置 distribution（本地 signing.properties）。该包已装回 129 完成复拍与设备测试复跑（首构建 `de86cc4c…`/中间 `79f96eea…` 仅用于过程证据）。
- 测试清理结果：测试包 `com.gmch.codexremote.test` 已由入口脚本卸载（`pm path` 确认不存在），权限基线重新核验通过（MIUI 10021/10032 allow、CAMERA 允许、wakepath 规则保留）；正式 App 数据与配对保留。dsh 测试会话 `/tmp/pockethelm-dsh-p3`（引擎无删除能力，沿用 P3 固定测试目录）追加 3 个 [测试] 回合（flash 档、最短消息）。
- 已知限制与未验证项：
  - 停止按钮的"点按 → 已中断"未在手动截图流程中命中（sleep 3 回合完成快于点按）；中断链路由 DshDeviceIntegrationTest 真机覆盖（vm.stop → $/cancel_request → 已中断 receipt），按钮渲染已截图验证。
  - 排队气泡菜单（编辑/立即发送/移出队列）的实机长按路径未手动走查；菜单机制由 failedBubble 用例（同一 UserBubble 组件）真机覆盖。
  - 占位 host 取自 profile.host：dsh/codex 当前配对显示 `127.0.0.1`（本机转发地址），非开发机可读主机名；如需更友好可后续改用 profile.name 或解析 hostname。
  - 权限模式菜单（参考截图 05）未做——dsh 无会话级权限模式配置（权限是逐次请求应答）；如需对应入口需另立任务。
  - 状态菜单（参考截图 06：上下文余量/限额）未做——dsh 不回传上下文用量数据；现有"引擎信息"承接版本/能力展示。
  - R30：旧 UI"可停止但禁用"的窗口（codex runtime=active 且 activeTurnId 空、zcode executionId 非空且 commandInFlight）现显示发送钮（canSend 门控），不再出现禁用停止钮。
  - R31：逐条"解除待确认"仅 dsh 提供（acknowledge 仅 DshScreen 传入）；codex 沿用会话级横幅、zcode 无对应能力。
  - R33：排队菜单顺序为 编辑 → 立即发送 → 移出队列（红色），内容操作在前、破坏性在后（有意改进，旧顺序为 移出队列 → 立即发送 → 编辑）。

## Review

review 方式：用户指定委派 dsh（复用既有 dsh review 会话 session-8e534130…，同项目同角色）。2026-11-18 首轮结论"待修复 — R28 blocker + R29–R35 建议"；修复后回传同会话复验，复验结论"**全部关闭，代码 review 通过**"（run hrun-mwkztvwz-d1c5e5）：R28 修法确认更稳健（纯函数契约 + buildChatRows 单载荷不变式使顺序 bug 结构性不可能），R29–R35 逐项核实关闭；复验独立核对 JVM 197/0/1、lint Error 0、真机 OK (10 tests)、APK sha256 与文档一致、28/29 截图目视确认。复验附非缺陷观察一条（chatRowRenderKind internal 与 buildChatRows public 可见性不对称，无跨模块调用方，无需处理）。

### R28 历史 userMessage 渲染成灰色进程行（Blocker）

- 状态：已关闭。
- 位置：WorkspaceUi.kt ChatTimeline 行分发；触发条件：任何回放历史的会话（codex/zcode/dsh 重连投影）含 `kind=="userMessage"`；影响：历史用户消息丢失胶囊形态（21-codex-chat 截图中"提交吧"行即此缺陷），旧 TimelineCard 本有该分支，重写时丢失。
- 修复验收要求：userMessage 与本地消息共用 UserBubble（无菜单动作）；补 JVM 分发测试；重拍证据截图。
- 修复与验证：新增纯函数 `chatRowRenderKind`（PendingMessage.kt）锁定分发顺序（outgoing/queued/userMessage → userBubble，reasoning → 标题，agentMessage/plan → 段落，其余 → 进程行），ChatTimeline 改为按其分发；新增 `ReadingRowsTest.renderKindsRouteServerUserMessagesToTheBubble` 8 断言。JVM 197/0/1；重装后重拍 21-codex-chat（"提交吧"已是右对齐白胶囊）与 17-done 复拍。
- dsh 复验结论：见下方"复验记录"。证据更新：`.local/reference/pockethelm-restyle/28-codex-chat-fixed.png`（"提交吧"已是右对齐白胶囊）、`29-dsh-turn-fixed.png`（dsh 回合复拍，渲染不变）。

### R29 dsh stop 条件少 promptInFlight，可能触发用户可见报错

- 状态：已关闭。
- 位置：DshScreen.kt composer stop 参数；影响：promptInFlight 残留时 vm.stop() 的 check 抛错，旧版此时为禁用按钮。
- 修复与验证：补回 `&& state.promptInFlight`，与旧 canStop 逐字一致；JVM 复跑通过。

### R30 旧"禁用停止"态现为"发送"钮（设计变化）

- 状态：已关闭（按建议记录，不收窄）。
- 说明：stoppable 但不可停止的窗口（codex runtime=active 且 activeTurnId 空、zcode executionId 非空且 commandInFlight）现显示发送钮（canSend 门控、通常禁用），视觉可接受；已记入"已知限制"。

### R31 仅 dsh 支持逐条"解除待确认"

- 状态：已关闭（文档澄清）。
- 说明：`acknowledge` 仅 DshScreen 传入；codex 沿用会话级横幅、zcode 无对应能力。任务文档与"已知限制"已明确"仅 dsh 提供逐条解除"。

### R32 codex ChatTimeline 位置参数传 vm::deleteQueued

- 状态：已关闭。
- 修复与验证：MainActivity 调用点 history/retry/detail/diff/removeQueued 全部改具名参数；编译复跑通过。

### R33 排队菜单动作顺序/配色变更未记录

- 状态：已关闭（文档记录）：新顺序 编辑 → 立即发送 → 移出队列（红色），内容操作在前、破坏性在后，为有意改进。

### R34 状态大小写分歧未测

- 状态：已关闭。
- 修复与验证：processRunningStatuses 增加 `in_progress` 防御形态；ProcessRowTest 补 `in_progress`/`InProgress` 两断言锁定预期。

### R35 行 key 稳定性失去守护测试

- 状态：已关闭。
- 修复与验证：ReadingRowsTest 新增 `inPlaceItemUpdatesKeepTheirRenderKey`（原地更新前后 key 不变）。

整体结论：review 通过（2026-11-18，dsh 同会话两轮：首轮 R28–R35，复验全部关闭）。

## 复验记录

- 复验 run：hrun-mwkztvwz-d1c5e5（session-8e534130-b331-4b4b-800c-40a4f777d2f5）。
- 结论：全部关闭，代码 review 通过；可提交，发布等用户指令。
- 复验独立核对：JVM release/debug 均 197/0/1、lint severity=Error 计数 0、instrument-3.txt OK (10 tests)、APK sha256sum 实测 1a5e3d6b… 与文档一致、28/29 截图在场且目视确认。
- 遗留观察（非缺陷）：`chatRowRenderKind` internal 与同文件 `buildChatRows` public 可见性不对称，无跨模块调用方，暂不处理。

## 发布或完成

- 发布指令：用户 2026-11-18 明确"不提交分支，更新到商店（129）"，发布时无 commit/push；2026-11-21 补充授权提交（见文末入库记录）。
- 版本递增：versionCode 40→41、versionName 0.4.30→0.4.31（`android/app/build.gradle.kts`，未提交改动）；签名沿用 distribution 配置（与 0.4.30 同一签名 `54c2508d…`）。
- 最终包验证（版本变更后重验）：`testReleaseUnitTest + assembleRelease + assembleReleaseAndroidTest + lintRelease` 全绿；JVM 197 项 196 通过/1 跳过/0 失败；129 安装 0.4.31 后 `ReadingUiDeviceTest,MessageTimeDeviceTest` **OK (10 tests)**（`~/.local/state/pockethelm/restyle-20261118/instrument-4.txt`）；`dumpsys package` 确认 versionName=0.4.31。
- 上传：`python3 /home/ming/projects/store/scripts/upload.py …app-release.apk --url http://192.168.31.129:8767 --key-file … --notes-file …/release-0.4.31/notes.txt` → published 2026-11-18T04:40:53Z。
- 商店校验：index-v1.json 仅保留 versionCode 41（旧 40 已按"每包名只保留最新版"替换）；下载 `com.gmch.codexremote_41.apk` SHA-256 `36c2c5b8fce5c3605338a026a3811c1a0a2bd27b7fe49d10fc8fe58562a56388` 与本地构建、索引条目三方一致。记录：`~/.local/state/pockethelm/release-0.4.31/`（notes/badging-manifest/index-v1.json/download.apk/store-verified.json）。
- 完成时间：2026-11-18。发布当时按用户指令未提交。
- 入库（2026-11-21）：用户授权提交但不推 GitHub。已在本分支提交两个 commit：7b340777（feat: 全部界面与测试改动）+ 63d3d6a9（release: 版本号与本任务文档）；远程推送仍未执行。
