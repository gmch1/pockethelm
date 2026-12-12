# PocketHelm 0.4.36 会话与发送流程审查

状态：审查已完成。后续 dsh 适配和 2.0 实现已处理 R1–R9，已随 [2.0.0/47](2026-12-13-pockethelm-v2.md) 发布。

## 需求与验收

用户希望查清当前项目有哪些影响使用的问题，并确定修复顺序。重点检查两个引擎在发送、排队、切换会话、断线和恢复时的表现。每项给出可复现的条件、代码位置、影响及修复验收标准。本次只做审查，不修改产品、提交、推送或发布。

审查基线选用当前分支 `fix/receipt-and-markdown` 的 `a687b217`（最近一次 Android 代码提交 `4b51134c`，0.4.36/46）。本地 `main` 为 `21697c91`，README 也还写着 0.4.31。后续修复分支应先核对是否已包含这次审查的发行代码，避免遗漏中间五个版本的改动。

## Review

以下 Kotlin 文件位于 `android/app/src/main/java/com/gmch/codexremote/`。优先级按能否控制任务、消息是否可能误发、用户能否自行恢复划分。各项在 0.4.36 上通过合成事件或受控状态复现。后续复查结果附在对应编号下。

### R1 / P1　Codex 收到发送回执后，慢历史读取挡住停止操作

- 位置见 `RemoteViewModel.kt:143–154,810,925–936,1040–1045` 和 `MainActivity.kt:166–174`。
- `readAfterAckBlocksStop` 让服务端成功接收消息，暂缓随后的 `thread/read` 回复，再推送执行开始。此时发送已结束、轮次 ID 已知，界面仍因 busy 禁用停止。直接调用 interrupt 也在等同一把 actions 锁。另一条独立 RPC 正常返回，放行历史后才收到一次中断命令。
- 发送后的历史同步仍在写操作的临界区中。现有 `SessionRecoveryDeviceTest` 覆盖了打开会话时的慢读，未覆盖这条路径。
- 修复验收：回执落地后释放写锁，带原会话和连接标识启动可取消的历史同步。挂住历史时仍可停止已确认的轮次，服务端只收到一次正确目标的中断。切换会话后旧读不得覆盖新状态。同步失败不得重发原消息。
- 后续复查已关闭。停止独立于读任务。从列表进对话提交，阻塞 ACK 后的历史读取并输入新草稿，点击停止和重复请求仅收到一次指定轮次的中断，新草稿保留。详见 [2.0 原生实现](2026-12-13-pockethelm-v2.md)。

### R2 / P1　DeepSeek 运行中返回列表后，可能找不到会话

- 位置见 `DshViewModel.kt:262–274,354–392,497–523` 和 `DshScreen.kt:95–108`。
- `noRouteBack` 依照 [dsh 协议实测记录](2026-11-11-dsh-acp-engine.md) 模拟服务端隐藏当前连接已加载的会话。新建 A，发送第一条并排队第二条，返回列表。第一次刷新只有 B，A 在后台完成后再次刷新仍只有 B，未发生 close，排队标记仍指向 A。
- 新建时没有把 A 加到本地列表。运行时返回会保留连接，后台结束也没有补列。用户缺少入口查看结果、应答交互或继续队列。旧回归用例直接调用 open(A)，绕过了列表找不到 A 的问题。未发现服务端删除会话的证据。
- 修复验收：按会话 ID 合并服务端分页和本地仍需访问的会话。新建、执行中、等待应答、队列暂停、后台结束时均能从实际列表重新进入 A。刷新和翻页不重复，正常关闭后与服务端条目合并。
- 后续复查已关闭。本机已加载会话与服务端分页合并。后台结束后再次刷新仍能从目录打开；真机 Compose 也验证从列表点入、返回、重进和草稿保留。见 [dsh 0.3 适配记录](2026-12-13-pockethelm-v2.md)。

### R3 / P1　DeepSeek 断线后把未发出的消息继续显示为已排队

- 位置见 `DshViewModel.kt:170–193,534–546`、`PendingMessage.kt:98–111` 和 `WorkspaceUi.kt:663–667`。
- `disconnectKeepsGhostQueue` 在第一条执行、第二条本地排队时断线。第二条在发送记录中已标失败，底层队列也已清空，但界面状态 queue 保留旧条目。聊天合并逻辑按 ID 隐藏失败气泡，只剩“已排队”。再调用移出队列也无效。
- 用户会误以为第二条仍将执行。测试只证明本机没有派发第二条。
- 修复验收：断线同步清空界面队列，明确区分在途的“待确认”和未派发的“发送失败”。两条内容均可核对，重连不自动重发，界面不再显示失效的队列操作。
- 后续复查已关闭。断线时清除已失效的队列展示，模拟断连验证在途为待核对、未派发为失败，未产生第二次发送。见 [dsh 0.3 适配记录](2026-12-13-pockethelm-v2.md)。

### R4 / P1　Codex 迟到的正式消息已确认，旧图片仍留在输入区

- 位置见 `RemoteViewModel.kt:863–875,887–895,1019–1031` 和 `MainActivity.kt:166–174`。
- `lateReceiptLeavesSubmittedImage` 从带图片路径的待确认状态开始，保留原图片，注入同 clientId 的正式用户消息。待确认和原文字草稿被清掉，原图片仍在附件列表。正常 ACK 分支会移除这批图片，迟到对账分支只处理文字。
- 在连接未断、图片仍在内存时，再点发送可能带上旧图。未触发第二次真实发送。
- 修复验收：按这次提交的附件 ID 或已记录的路径精确移除已发送的图。覆盖正式事件、历史、队列及窗口外回查。等待期间新选的图片、新输入的文字均保留，手动解除保护仍由用户决定是否再发。
- 后续复查已关闭。精确回执按附件 ID 和编辑版本清理，真机模拟迟到事件保留后来新选的图和同文新草稿。详见 [2.0 原生实现](2026-12-13-pockethelm-v2.md)。

### R5 / P2　Codex 历史已命中精确消息，队列读取失败仍阻止继续发送

- 位置见 `RemoteViewModel.kt:644–670,697–700,1019–1031`。
- `queueFailureBlocksExactHistory` 令历史成功返回匹配 clientId 的 userMessage，随后令 `thread/queue/list` 报错。正式消息已在时间线中，内存和本地存储却仍保留待确认，发送按钮受限。
- 修复验收：历史证据到达时独立完成对账，队列读取失败单独提示。仅队列命中时也要生效。同文不同 ID、非用户消息和保存失败均不能错误解除保护。
- 后续复查已关闭。历史、队列及窗口外回查独立核对。真机分别验证队列失败且历史命中，以及历史失败且队列命中。详见 [2.0 原生实现](2026-12-13-pockethelm-v2.md)。

### R6 / P2　DeepSeek 恢复会话完成前就能发送

- 位置见 `DshViewModel.kt:297–325,415–445` 和 `DshScreen.kt:84–91`。
- `sendDuringResume` 暂缓 `session/resume` 回复，打开已有会话并输入文字。连接状态为已连接且空闲，模拟端在 resume 完成前已经收到一次 prompt。真实服务端会拒绝还是等待取决于实际时序，本次未验证。
- 修复验收：区分引擎连接成功和目标会话可用，恢复期间允许编辑，禁止直接发送和继续队列。失败保留草稿并提供重试，切换后旧回复不得解锁另一个会话。
- 后续复查已关闭。恢复状态按会话管理，关闭期间重进和恢复未完成时均零派发。恢复成功后同一草稿仅发送一次。见 [dsh 0.3 适配记录](2026-12-13-pockethelm-v2.md)。

### R7 / P2　DeepSeek 排队消息开始执行时跳到上一条回答前面

- 位置见 `DshViewModel.kt:425–430,455–461,519–529` 和 `PendingMessage.kt:111–121`。
- `queuedMessagePrecedesEarlierAnswer` 让 Q2 在 Q1 尚未输出时入队。收到 A1 后 Q2 自动派发，最终显示为 Q1、Q2、A1。Q2 仍沿用入队时记录的位置。该结果只涉及展示顺序。
- 修复验收：排队转实际派发时按该会话最新内容重新定位。自动继续、手动继续和调整顺序之后都应显示 Q1、A1、Q2，并且 Q2 只出现一次。
- 后续复查已关闭。实际派发时重新定位。真机模拟自动和手动继续均显示 Q1、A1、Q2。见 [dsh 0.3 适配记录](2026-12-13-pockethelm-v2.md)。

### R8 / P2　Codex 新一轮“查看本轮修改”展示上一轮内容

- 位置见 `RemoteViewModel.kt:1116–1134,1159` 和 `WorkspaceUi.kt:680`。
- `previousDiffInNewTurn` 依次注入 A 开始、A 的差异、A 完成、B 开始。当前执行 ID 已是 B，diff 仍为 A 的内容。B 不产生差异时旧内容会持续显示。
- 修复验收：将差异与轮次关联，同一轮完成后可查看，下一轮开始时移除旧入口。迟到的 A 更新不得覆盖 B，恢复历史时也要核对轮次。
- 后续复查已关闭。按轮次记录修改，使用 JVM 与真机模拟 A 迟到完成及差异更新，B 的运行状态与修改入口保持正确。详见 [2.0 原生实现](2026-12-13-pockethelm-v2.md)。

### R9 / P2　Codex 纯图片消息排队后气泡为空

- 位置见 `Protocol.kt:26–41,90–94`、`PendingMessage.kt:102–110` 和 `WorkspaceUi.kt:663–667`。
- `imageQueueRowIsBlank` 用产品的 messageInput 构造纯 localImage 队列记录。解析只读取 text，正式队列条目又按 ID 替换本地“[图片]”气泡，合并后正文为空。混合消息也会丢失图片提示。
- 修复验收：按输入类型显示文字和图片占位，保留原顺序及数量，不显示路径和编码数据。排队转正式历史后只保留一份。
- 后续复查已关闭。按输入类型渲染占位。JVM 验证图文混排、分页和路径隐藏，真机模拟确认纯图片行不为空。详见 [2.0 原生实现](2026-12-13-pockethelm-v2.md)。

## 原版本维护顺序（如需单独修补 0.4.36）

1. 优先修 R1、R2、R3、R4。按引擎拆分变更，分别验证任务可控、会话可找回、未发送和已发送的状态可靠。不要引入自动重发。
2. 在对应引擎同一轮回归中补 R5、R6，分开验证历史、队列、连接和会话恢复各自失败的情况。
3. 用固定事件序列锁定 R7–R9 的时间线呈现，再补真实列表导航和弱网下停止操作的界面测试。将本轮复现断言改成期望行为后纳入回归，避免把缺陷本身固化为正确结果。

若目标仅为修复当前发行版，可以沿用原结构做定点修补。两个引擎有不同的队列和历史语义，应各自负责会话状态和回执，公共聊天界面接收已经核对过的结果。实际入口在 `engines/BuiltinEngines.kt`，修复需要覆盖两个生产 ViewModel，单测通用 EngineSessionController 无法覆盖上述路径。

## 实现与验证

- 在仓库外用 `git archive a687b217 android` 建立副本，Android Git 树为 `01de1ad8e72f83df7ee7419752fbfdc4356380ef`。仅在副本添加 3 个临时 instrumentation 类，产品源码未改。证据目录为 `~/.local/state/pockethelm/review-20261213/`，含 `probes.tar.gz` 和 `probes.sha256`，清单 SHA-256 为 `c3047e8a34fe0a0077df0daa3c32e0955d0e3de289e61901dfec019495e1420b`。
- `./gradlew --offline :app:testDebugUnitTest` 共 157 项，156 通过，0 失败，1 项 SshIntegrationTest 因未提供专用夹具跳过。日志见 `unit.log`。
- `./gradlew --offline -PpockethelmTestBuildType=release :app:assembleReleaseAndroidTest` 构建测试 APK，日志见 `build2.log`。测试 APK SHA-256 为 `ba9df208fbeebec378c166a12354778118a3fd0e2f4563226184f8f8ad37248d`。
- 129 小米 Android 13，复用已安装的 `com.gmch.codexremote` 0.4.36/46。测试前后 APK SHA-256 均为 `3e10790fa20b919081cfda9757358c1c84fb3d0eaecc604c90c6a6eed7f51507`，与 [0.4.36 发行记录](2026-12-03-receipt-markdown.md) 一致。
- 通过管理员入口安装测试包、预配置权限，用 `scripts/android/device_test.py` 运行 ReviewControlProbe、ReviewCodexProbe、ReviewDshProbe 和 ComposerActionDeviceTest。首轮 9 个探针结束后，UI 用例在锁屏状态未结束，主动停止该轮，见 `probe1.txt`。解锁后完整重跑，`probe2.txt` 为 10/10，0 失败、0 跳过。这包括 **9 项断言缺陷存在的复现** 和 1 项输入框按钮切换 UI 回归。后者检查文字、图片及空草稿切换按钮，未点击真实发送。
- 9 项均为发行包上的隔离状态、模拟 RPC 或投影检查，没有逐个录制完整界面流程。未发起真实模型请求、未创建远程会话，未做全量 UI、真实弱网或部署脚本审查。已核对测试包卸载，保留正式包、数据和权限基线。

## 发布或完成

2026-12-13 审查完成。整体结论为待修复。本次仅新增审查文档，无待发布 APK。

## 后续决策建议 · 按长期维护目标重评

用户明确允许从头设计，不以短期交付成本为优先。建议另建可并行验证的原生 Android 新版，重写会话、消息、队列、同步和界面。复用已经验证的配对和部署方式，保持正式用户升级路径。这里记录设计建议，尚未切换分支、替换旧实现或部署新服务。

### 为什么值得重写这一层

- R1、R5、R6 都与“能否执行某个动作”有关。当前连接状态、目标会话恢复状态、历史读取状态和写操作互相牵制。只改按钮条件无法消除底层等待。
- R2、R3、R7 表明同一会话在服务端目录、已打开会话集合、发送记录和界面队列中有多份可变状态。R3 已复现底层判失败而用户仍看到已排队的矛盾。
- R4、R8、R9 分别要求图片归属到提交、差异归属到轮次、正文保留输入类型。仅凭文本和当前页面无法还原这些关系。
- 现有通用 EngineSessionController 没有接管两个生产入口。新版要让真机界面和自动化测试走同一条业务路径，避免再维护一套只在测试中使用的实现。

### 参考项目与具体取舍

本次只读查看以下源码、文档和测试，未运行第三方 APK 或对其稳定性做实测。链接固定到本次审阅版本，便于复核。参考设计与用例，未引入外部代码。

| 项目 | 建议借鉴 | PocketHelm 的取舍 |
|---|---|---|
| GHub [恢复设计](https://github.com/iawnix/GHub/blob/eae987bc901e92b6cc8da3c1c1014f401af0193d/docs/connection-recovery.md) · [SessionSync](https://github.com/iawnix/GHub/blob/eae987bc901e92b6cc8da3c1c1014f401af0193d/codex-client/src/main/kotlin/dev/remotegpt/client/SessionSync.kt) · [时间线测试](https://github.com/iawnix/GHub/blob/eae987bc901e92b6cc8da3c1c1014f401af0193d/codex-client/src/test/kotlin/dev/remotegpt/client/TimelineSyncTest.kt) | 与本项目同为 Kotlin、Compose、SSH 和共享 Codex daemon。每个连接单独管理订阅，每个会话区分订阅和历史读取。同步中出现新事件时保留再次同步的需求。 | 作为首选对照，复用其测试思路。主 WorkbenchViewModel 仍有约 2400 行，避免照搬职责分配。无需为聊天引入终端、文件管理和后台常驻。 |
| Element X Android [发送事件](https://github.com/element-hq/element-x-android/blob/ecec98d33b7786b41c9bba420da893f431036f67/libraries/matrix/api/src/main/kotlin/io/element/android/libraries/matrix/api/room/SendQueueUpdate.kt) · [时间线控制](https://github.com/element-hq/element-x-android/blob/ecec98d33b7786b41c9bba420da893f431036f67/features/messages/impl/src/main/kotlin/io/element/android/features/messages/impl/timeline/TimelineController.kt) · [Matrix 发送队列](https://github.com/matrix-org/matrix-rust-sdk/blob/main/crates/matrix-sdk/src/send_queue/mod.rs) | 用本地事务 ID 关联发送、撤销、附件上传和最终事件。按会话管理队列，阅读历史和实时跟随可独立切换。 | 模型调用有实际成本和执行副作用。结果未知时只允许对账，不能照搬自动重试。 |
| CodexMonitor [会话状态](https://github.com/Dimillian/CodexMonitor/blob/dd61b9abd37de5ded86e82b9fe8a83fd49d46fa5/src/features/threads/hooks/useThreadsReducer.ts) · [发送测试](https://github.com/Dimillian/CodexMonitor/blob/dd61b9abd37de5ded86e82b9fe8a83fd49d46fa5/src/features/threads/hooks/useQueuedSend.test.tsx) | 按会话管理运行、加载、交互和队列状态。测试覆盖切换会话、上一轮结束及轮次 ID 暂缺。 | 借鉴状态分解和测试序列。差异进一步按轮次隔离，Codex 已有原生队列时不再维护第二套派发逻辑。 |
| Remodex Android [历史合并测试](https://github.com/takahiro1994/remodex-android/blob/88e2d483bff3c15578f66fe9ac800a448354f6fe/CodexMobileAndroid/app/src/test/java/com/emanueledipietro/remodex/data/threads/ThreadHistoryReconcilerTest.kt) | 重点看短快照覆盖长输出、同文不同附件、同文多条待确认、同轮多段回复。 | 展示合并与确认发送分开。相似文本不能成为已送达凭证。 |
| Happy [协议](https://github.com/slopus/happy/blob/4e82f4f37c8e5649a19076f800af6a101988cec1/docs/protocol.md) · [消息读取](https://github.com/slopus/happy/blob/4e82f4f37c8e5649a19076f800af6a101988cec1/packages/happy-cli/src/api/apiSession.ts#L604-L666) | 区分可恢复事件和临时信号，使用序号按游标读取后续消息。 | 仅在需要补回离线期间的 dsh 输出时考虑开发机侧支持。补读事件不能再次派发任务。 |

### 新版设计边界

1. **会话与页面分开。** 环境、引擎、原生会话 ID 共同确定归属。目录合并服务端分页和本机仍在运行、等待应答、排队或待确认的会话。返回列表只改变选中项。页面不负责决定任务是否结束。
2. **每次提交只有一份记录。** 保存提交 ID、文字、附件 ID、草稿版本、派发状态和原生关联 ID。聊天行和队列由记录生成。确认时仅清理本次提交拥有的草稿内容。断线后区分确定没发和可能已发。运行完成、消息接收、历史可见分别记录。
3. **按会话处理事件。** 状态更新按顺序完成，网络读取放到外部执行，响应携带连接代次、会话和所需的轮次标识。停止和应答有独立入口，发出前复核目标。真实传输堵塞按连接故障处理。订阅恢复、历史、队列和额度各自报告进度和错误。
4. **两种引擎保留原生语义。** Codex 继续使用共享 App Server、原生队列和精确 ID 对账。DeepSeek 使用独立的本地串行队列，恢复成功后允许发送，未知结果不得自动继续。项目 [dsh 版本记录](2026-11-11-dsh-acp-engine.md) 只证明已测版本能力，新版开发前重新确认当前部署的历史、取消和会话列表行为。
5. **界面可以重做。** 会话列表优先暴露待应答、执行中、待核对，聊天以提问、回答、可展开执行过程和本轮修改为主。明确区分“本机等待”和“服务端已排队”。参考 [GHub 离线示例](https://github.com/iawnix/GHub/blob/eae987bc901e92b6cc8da3c1c1014f401af0193d/docs/images/chat.png)，沿用 PocketHelm 自己的视觉与交互。
6. **离线边界。** 已测 dsh 入口为 SSH 启动的 ACP stdio 进程，恢复时不回放历史。本机缓存只能恢复收到过的内容。若当前部署仍有此限制，且要求手机断网后任务继续并能补齐输出，应单独验证开发机常驻进程持有 dsh、记录带序号事件、重连补读的方案。先测试进程退出、缺失事件和重复投递，再决定是否承担运维成本。Codex 保持现有连接方式。

### 先验证再替换

- 保留 0.4.36 可用。新版用独立预览包和隔离数据，先将 R1–R9 改为断言正确行为的测试，补上旧轮次迟到、重复点击、进程重启、同文不同附件及两个会话并发的案例。
- 第一个可用版本打通 Codex 列表、打开、发送、流式回答、排队、停止、切走和重连。同步用模拟 dsh 测试隐藏活动会话、不能回放及恢复未完成场景，防止设计只适合 Codex。
- 接入真实 dsh，补齐审批、图片、模型设置、额度、Markdown、差异与历史翻页。用真实界面验证 R1、R2、R3、R4，尤其禁止直接调用 open(A) 代替从列表进入。
- 发布前另做同包名同签名升级演练，核对旧设备配对、草稿、待确认消息和引擎设置。预览包通过不等于覆盖升级通过。新旧实现不得同时对同一提交派发写请求。按后续用户决定只做单向迁移，验证迁移中断后没有重复发送。

本轮仅补充调研与设计，R1–R9 仍待修复。外部项目为候选参考，尚未选定任何项目作为产品底座。
