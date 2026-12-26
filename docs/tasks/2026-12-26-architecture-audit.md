# PocketHelm 2.0.18 架构与可靠性评审

2026-12-26，基线 ef3c7d1b。评审和后续修复分阶段记录。

## 需求与验收

从 Android UI、会话状态、SSH/RPC、Go 主机和 SQLite 到文件生命周期检查实际行为。区分复现与静态判断，记录触发条件及验收要求。首阶段只评审。后续按用户确认修复，当前仅启用 Codex，未来可能接入 Gemini。

## 实现与验证

在本机 /var/tmp/ph-review-R1Cu 的临时副本注入模拟引擎、内存连接、临时数据库和文件缓存。Go 运行 go test -race -count=5 -run TestAudit -v ./internal/host，4 个用例各 5 次均复现，日志 repeat.log。Android 运行 :app:testDebugUnitTest --tests '*ArchitectureReviewTest'，2 个用例均复现，日志 android.log。通过表示观测到问题。未模拟真实网络分布，不据此推断生产发生率。未运行真实模型、生产队列或真机。本次无 APK。

## Review

### R1 高 · 流式增量与历史快照没有统一顺序

server/internal/host/server.go 98–177 将事件与响应分开发送，优先响应。Android Protocol.kt 257–298 仅保证收到后的先后顺序。application/CodexWorkspace.kt 233–264 直接写入条目或追加增量。Go 夹具先放增量再放快照，读到的顺序相反。JVM 分别验证快照 hello 加上旧增量 lo 变成 hellolo，空的旧 started 也可以覆盖 completed 内容。两侧分别验证，未跑端到端弱网。应给每会话事件与快照建立统一顺序或版本边界，丢增量时安排一次补读。验收覆盖慢读、重连、重复片段、终态倒退和正常重复文本。

### R2 高 · 派发成功但写库失败后队列不再前进

server.go 799–830、916–918 与 store.go 41、170–172。A 已交给模拟引擎，在最终写库时触发 SQLite 错误，撤掉故障再轮询五次，A 仍为 dispatching，B 仍为 waiting，只有 A 被派发。启动时有恢复逻辑，运行中没有等效路径。应在确认没有在途调用后重试保存同一结果，无法确认则转待核对。不可重新提交 A。验收覆盖明确成功、拒绝、结果未知以及服务重启。

### R3 高 · 已取消的停止请求仍改变队列

server.go 441–446、713–742，engine.go 165–176。64 个分桶锁跨远程调用，等待锁期间超时后仍可先暂停再调用引擎。模拟进入路由前已取消且引擎未写出的请求，队列实际变为 paused。验收要求在获得锁后复查取消，明确未写出时恢复本次暂停，写出后结果未知仍保护性暂停。覆盖同会话和同锁不同会话。

### R4 中 · 正常排队的文档引用会被定时清理

RemoteViewModel.kt 989–1007 将路径拼入草稿，server/internal/host/documents.go 61–77 仅按时间清理。将文档时间调至 25 小时前，排队后执行清理，模拟引擎收到缺失路径。保留期已有说明，但持久队列没有关联引用。建议以文件 ID 记录关联，未决消息保留文件或明确停止并提示重新上传。验收覆盖多消息共用、暂停与过期。

### R5 中 · 订阅恢复与手动刷新脱节（源码判断）

RemoteViewModel.kt 464–476、581–597、1662–1675、1824–1832。订阅失败提示刷新，但刷新不重新确认 session.follow，待办摘要读取失败后也未纳入手动刷新。活动流 8 秒内的 host/changed 会被忽略，server.go 208–217 对相同内容不再通知。应区分已请求与已确认订阅，维护待补读标记。验收在切换会话时丢一次订阅、摘要失败一次、最后增量丢失后无新事件。

## 架构调整顺序

保留 SSH、Codex 原生协议、主机持久队列与本地加密草稿。优先解决 R1–R3，随后将订阅和刷新归一个会话同步组件，派发与回执归一个提交组件，文档管理绑定提交生命周期。RemoteViewModel 只协调页面意图和状态投影。收敛手工维护的 UiState、CodexConversation、OutgoingLedger 与磁盘回执之间的重复判定。连接、会话和回合标识继续隔离。先补故障测试，再逐项迁移。

## 初审交付

仅新增本评审记录。原有未跟踪文档未改动，未提交、推送或发布。

## 后续实现与复核

- R1 已修复。stream.go 按设备维护单一有界发送队列。engine.go 在上游收到历史结果时预留位置，投影完成后填充。积压超限断开对应设备，由它重连补读。CodexConversation 拦截同回合迟到的开始事件，保留合法重复文本。TestWebSocketHistoryBoundary 用本地 WebSocket 模拟上游，强制快照投影晚于下一条增量。另覆盖慢读、两台模拟客户端、终态和重复文本。依赖上游顺序，未实现跨连接事件重放。
- R2 已修复。queue_worker.go 负责派发和轮询，queue_recovery.go 保存待写入的结果。SQLite 写入失败只补写状态。重启丢失内存结果时继续按未知处理。TestFinishRetriesOnlyPersistence 注入 SQLite 触发器错误，覆盖接收、拒绝和结果丢失，确认后续消息按状态推进且原消息只派发一次。
- R3 已修复。按会话获取可取消的锁，获得锁后及写出前复查。明确未发出时按修订号恢复，写出结果未知时保持暂停。TestExpiredStopAndIndependentThreads 覆盖取消与 128 个独立会话，沿用停止拒绝和结果未知测试。
- R4 已修复。documents.go 从已有持久正文提取受管文件引用。入队和编辑与清理互斥，先检查幂等记录，再校验新增引用。未完成队列保留文件，交接前续期，缺失时拒绝或暂停。TestDocumentRetentionThroughHandoff 覆盖共用、删除、过期、重复回执和文件丢失。手机草稿和原生队列不受主机长期保留保护。路径仍须保留应用生成的 @ 引用格式。
- R5 已修复。HostSync 区分请求和确认，订阅失败退避，摘要有限重试，手动刷新重新确认。合并增量期间的变化通知并在安静后补读。HostSyncTest 覆盖订阅回执不匹配、摘要读取失败、后台恢复、切换会话、重复序号和末次补读。
- Android 的 SubmissionReceipts 统一处理回执、持久化草稿与精确消息编号核对。CodexDispatch 通过 PreparedDelivery 使用已绑定会话，原生元数据和发送条件留在 CodexEngineClient。保留现有 SSH 和 Codex 协议。没有新增引擎选择或 Gemini 实现。RemoteViewModel 仍协调连接、页面和队列操作，未做通用多引擎框架。

## 修复验证与发布记录

证据目录为仓库外的 ~/.local/state/pockethelm/ux-review/。archgo2 记录 Go 全量竞态测试，57 项含子用例通过，真机夹具单独运行。go vet ./... 通过。archstress2 记录 6 组故障测试各 10 轮通过。archfinal2 记录 Android release 预览构建、JVM 198 项通过，1 项因未配置生产 SSH 夹具跳过。Lint 0 错误、20 警告、1 提示。签名校验通过，2.0.18-preview.1（65），APK SHA-256 为 d290261c14400fbe52b07a67ad85c04a973886f9234b6be62a8bc849d08bf78a。arch-files 清单摘要为 90a5596919f0ee6a93ad253f3c450c7a10166690280458323f80cebe490aa8bc。

129 真机使用预览包重装并核验权限。arch-ui 的 RemoteSendRealtimeTest、RecoveryLifecycleTest 和 ReceiptMarkdownDeviceTest 共 48 项通过。首次联调因 ADB 中断作废，重连后 arch-joint2 的 HostServiceDeviceTest.listOpenAndPromote 和 Go TestPhoneFixture 通过。已清理预览包和测试包，保留正式包。未调用真实模型，未验证生产 SSH 链路。git diff --check 通过。未提交、推送、部署或上架。

## 2.0.19（66）发布复核

本次合并发布架构修复和[系统语音入口移除](2026-12-26-remove-system-speech.md)。正式包 com.gmch.codexremote 沿用商店签名，未开启调试。artifacts/PocketHelm-2.0.19.apk 的 SHA-256 为 99a1ab3b3651bf8446139d1ce179d673c5f26d46e2dfca715fa49b0ca0222661。证据位于 ~/.local/state/pockethelm/release-2.0.19/，verified-local.json 中 182 项源码清单的摘要为 e71e21b5f3da31aba729c0c30fe35f5936bac0d675ec71af0c2076a0d03e2883。

正式版构建、签名、源码导出、go vet 和 diff 检查通过。Go 竞态测试通过 57 项含子用例，真机夹具在预览阶段单独验证。Python 23 项通过，JVM 198 项通过，缺少生产 SSH 夹具跳过 1 项。Lint 0 错误、19 警告、1 提示。129 Android 13 从商店 2.0.18 覆盖升级，隔离配对与主机信任测试 2/2 通过。

R6 首轮正式版真机回归 51/52。ApprovalInteractionTest 的队列冲突场景在补读时发起 session.follow，模拟主机缺少该响应。补充会话 ID 校验和订阅回执，重建测试包。核对正式 APK 字节未变。初轮记录见 first-device.txt。

复测 device.txt 中 52/52 通过，R6 已关闭。测试包已清理并复核权限。2026-12-26 商店原条目已更新，推荐版本为 2.0.19（66）。更新说明、回执、v1/v2 索引签名及仓库身份核验通过，公开下载包与真机测试的正式 APK 逐字节一致，见 publish-result.log。本次仅上架 Android，主机代码随分支提交，未部署线上服务。服务端排序、派发恢复和文档保护需更新主机服务后生效。

## 后续部署

2026-12-26 用户追加部署要求后，已将 57c6ec7c 的主机端部署到已配对开发机。部署前确认无未完成队列或待确认直发回执，备份旧程序。仅重启 PocketHelm 服务，保留 Codex 服务和守护进程，恢复 systemd 原重启范围。自启已开启，运行中程序与构建文件逐字节一致，SHA-256 为 505e84517f14bb76b1ca7ac7a2d468b6a12af5d78b09f89c73e8d8e46ecdf548。经 SSH 跳板验证初始化、队列摘要、会话列表、精简历史、订阅与取消订阅均通过。未向生产会话发送测试消息。再次核验商店推荐的 2.0.19、两版签名索引及完整下载包，确认与实测包一致，未重复上传。证据见同一发布目录的 deployment-result.log 和 recheck-path 指向的 result.log。
