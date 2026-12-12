# PocketHelm 开发机常驻服务

设计提案 · 2026-12-13 · 基于 Android 2.0.6（53）和本机引擎版本 · [任务与验证](../../tasks/2026-12-13-pockethelm-server.md)

[移动端原型与整体架构](mobile.md) · [界面预览](preview.png) · [单文件交互原型](mobile.html)

手机点「排队」，开发机先可靠保存消息，确认后手机可以关掉。另一台已配对设备打开同一会话，能看到、编辑或提前发送这条消息。再次打开会话时，先显示最近的正文和待办，接着从上次读到的位置补齐变化。手机掉线、引擎掉线、开发机重启是三种不同的故障。

**推荐在每个开发机用户下运行一个 Go 服务，使用 SQLite 保存状态，沿用 SSH 配对。** Android 只连接这一项服务。Codex 与 dsh 保留各自的原生会话和执行环境。先完成 Codex 闭环，再接入 dsh。

最重要的取舍是待发送消息的归属。新版本从 PocketHelm 排队的消息在派发前只出现在该开发机的 PocketHelm 客户端里。官方客户端要等引擎收到消息才看得到。外部客户端已提交的 Codex 队列单独展示，避免让两个调度器都认为自己应当发送同一条消息。

## 1. 从 dsh 源码得到的设计依据

核对 [DeepSeek Harness dsh-v0.3.0-rc.1](https://github.com/deepseek-ai/deepseek-harness/tree/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87) 的实现。下表链接固定到该提交。只参考行为及职责划分。

| 入口 | 实际行为 | PocketHelm 的选择 |
|---|---|---|
| [Web 输入框](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/client/ui-conversation/src/client/input/hub.ts#L379-L396) 与 [Host 命令](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/api/session-controller/src/commands.ts#L474-L546) | 客户端按 itemId 请求 steer。Host 在当前收件箱找原件，校验目标及运行状态，在同一进程移出并交给 agent。 | 客户端只发目标 ID 和预期版本。禁止把屏幕上缓存的旧文字重新提交。dsh 这里的两个本地调用不能证明跨进程操作具有事务性。 |
| [Agent](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/core/agent-loop/src/agent.ts#L168-L183) 与 [Inbox](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/core/agent-loop/src/inbox.ts#L158-L207) | 分开下一轮与下一步。新一轮取一条普通排队消息，下一步可接收补充。尚未开始的步骤有领取恢复逻辑。中断后的输入可能改投下一轮。 | 明确区分排队和补充。用户指定的 Codex 回合结束时，拒绝改投下一轮。无法确认远端结果时冻结该项。 |
| [提交回执](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/api/session-controller/src/commands.ts#L340-L440) | Host 通过 requestId 与已有事件核对提交，接收与执行完成分开。 | 分开消息 ID、操作 ID 和实际引擎回执。相同文字可能代表两次独立提交。 |
| [打开会话并订阅](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/api/session-controller/src/web/controller.ts#L32-L77) | 先订阅再读取快照。历史使用 cursor，正在生成的内容另设边界，快照之后交付未覆盖的变化。 | 手机只维护一个已应用位置。服务负责补齐源数据，给同一会话的持久变化排序。 |
| [ACP](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/acp/acp/src/session.ts#L217-L240) 与 [SDK](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/sdk/protocol/src/types.ts#L214-L226) | ACP 同会话仅允许一个在途 prompt。SDK 有独立的请求集，未列出 Web 的 updateQueue 和 follow。 | 先由常驻服务持有 ACP 进程。Web Host 接入需另测接口稳定性、会话归属、权限和取消语义。不能仅凭 Web 有按钮就向 ACP 发同名方法。 |

## 2. 部署和职责

```text
Android · Compose
    │ 现有配对、SSH 直连或跳板
    ▼
pockethelm-server-v1 → pockethelmd connect     每条 SSH 连接一个转发进程
                            │ Unix socket
                            ▼
                     pockethelmd serve         每个开发机用户一个常驻进程
                      ├─ 会话调度、待办、事件、文件和 SQLite
                      ├─ Codex 适配器 → app-server proxy → 官方 daemon
                      └─ dsh 适配器   → dsh --profile acp
```

- **进程**。Go 单二进制提供 serve、connect 和本机 status。服务由 systemd 用户单元管理，单实例锁覆盖数据库与引擎连接。开机且用户未登录时运行需部署时验证用户服务生命周期。SSH 断开只释放对应订阅。适配器随服务运行，两个引擎独立退避重连。退出时先停止接单并保存未决状态，不停止共享 Codex daemon。
- **连接**。沿用 [dispatcher](../../../scripts/pairing/dispatcher.py) 的固定路由注册和 [SSH 传输](../../../android/app/src/main/java/com/gmch/codexremote/SshTransport.kt) 的 JsonLines 分帧。转发进程连接用户私有运行目录下的 socket，标准输出只写协议。无需新增公网端口。复用已有设备身份、SSH 主机信任和开发机登录。每个开发机账号是一个信任范围，已配对设备共享这个账号的会话。客户端传来的标识只用于相关性，不决定访问范围。
- **实现**。Go 负责进程、RPC、调度与存储，Python 继续安装和配对。单机 SQLite 使用 WAL、外键和持久提交，无额外数据库服务。选择 Go 是为了简化单文件部署和并发流管理，代价是需要重写 Kotlin 协议适配，按现有适配器测试构造相同输入输出样本。首版不引入 Web 后台或 dsh 插件运行时。
- **所有权**。原生引擎判定回合、历史、权限与执行结果。服务保存已提交意图、派发记录、审批路由、事件、文件引用和可重建视图。手机保留未提交草稿、附件选择、最近阅读缓存、滚动位置、表格和图片渲染。手机发送前持久化操作 ID 与对应草稿版本，拿到服务持久接收回执才清除该版本。离线输入仍是草稿。
- **存储边界**。数据放在用户私有状态目录，独立于各引擎数据库。服务日志仅含耗时、错误类别和匿名计数。新服务会在开发机额外保存消息内容，默认限制目录和文件权限，首版不承诺数据库静态加密。提供按会话清除缓存，待发项、未决记录和被引用附件不能被缓存清理连带删除。

## 3. 一条消息从排队到立即发送

以正在运行的回合 T 和队列 A、B 为例。点击 B 右侧的「立即发送」只改变 B。A 保持原顺序。立即发送表示向指定回合提交补充，模型实际何时读取由引擎决定。

1. 手机提交 `queue.promote`，只带 B 的 ID、操作 ID、队列版本和 T。每个会话按序处理命令、引擎回调与定时核对。独立会话可并行，网络等待期间保持事件读取。
2. 服务核对环境、会话、能力、运行状态和 T。SQLite 写事务内核对队列版本与 B 的待发状态，冻结 B 的原文和有序附件，同步写操作记录、派发意图与事件。版本冲突返回最新视图。编辑、删除、排序与自动派发走同一检查，只有一次操作能领取 B。
3. 派发前再核对回合。先持久化「派发中」再调用 `turn/steer`，带 `expectedTurnId=T` 及唯一 `clientUserMessageId`。整个改发过程不调用原生队列删除接口。收到匹配 T 的有效回执后，B 移出待发区，显示「已提交」。历史出现精确消息 ID 后合并到正文。
4. T 已结束或明确拒绝时 B 留在原位置并暂停，用户决定继续排队或移出。超时、回执不匹配或进程崩溃时显示「结果待核对」，暂停该会话后续自动派发。只读查询原生队列与历史，未查到不代表未执行。禁止按文本猜测或自动重发。

| 操作 | Codex | dsh ACP |
|---|---|---|
| 空闲发送 | 重读状态，确认无前项，提交 `turn/start` | 同会话只允许一个 `session/prompt` 在途 |
| 运行时排队 | 先保存到服务。确认空闲且原生队列已清空后，仅将队首通过 `thread/queue/add` 交给引擎，核对原生 ID，再等待其执行结果 | 同一队列规则，收到上一 prompt 的明确终态后派发下一项 |
| 新输入立即发送 | 绑定当前回合，调用 `turn/steer` | 不提供。可将待发项移至队首，文案为「下一条发送」 |
| 已排队转立即发送 | 仅限尚在服务内等待的消息，执行上述四步 | 同上，不伪装成当前回合补充 |
| 停止 | 暂停自动派发，按回合调用 `turn/interrupt`，等明确终态 | 绑定进程代次和请求 ID，精确取消本服务发出的请求 |
| 人工审批 | 引擎请求 ID 与连接代次绑定，多端答复只有首次有效 | 仅展示适配器可回答的选项，离线不代答 |

**外部队列**。Codex 0.177.1 允许其他客户端直接写入。服务检测到外部待发项时展示来源并暂停自身的普通派发，原生队列清空且重新核对后继续。外部队列首版只读。跨客户端同时写入时无法保证两套队列的全局顺序。原生队列交接后即使还未开始，也不再显示本地改发按钮。若未来有带条件的原生转换，再评估共用原生队列。

**重启**。未领取的消息在核对引擎状态后恢复。已领取且确定尚未进入「派发中」的操作可以重做状态检查。派发中断统一转待核对，哪怕崩溃发生在写网络之前。Codex 按 ID 对账。ACP 缺少确证时由用户确认，不能自动补发。手机掉线不会停止服务里的 dsh 子进程，服务进程退出则可能丢失 ACP 执行结果。SQLite 事务只保证本机操作唯一，不能保证外部引擎恰好执行一次。

## 4. 手机如何拿到最新消息

要分别处理两段连接。手机可以从服务重放已保存的事件，但服务本身如果漏掉引擎消息，仅重放数据库无法补齐。

**引擎到服务**

- Codex 先监听可订阅的会话，再读取最新回合与消息尾页。按原生消息 ID、顺序、状态和内容摘要核对，包含同一条消息继续增字的情况。仅查看未加载的会话时不主动唤醒引擎。打开、重新连接、回合切换和终态都触发核对。对有订阅者或未完成工作的会话限频复核，列表其他条目按需读取。
- 原生快照和增量没有共同序号时，不把读取期间缓存的文字直接追加到快照。按消息 ID 用权威内容替换，有变化的读窗口标记需再核对。持续输出时提供临时预览，终态再核对最终消息。核对失败显示上次同步时间和重试入口。
- dsh 服务持续消费 `session/update`，记录收到的内容与完成结果。ACP 重连或首次接手外部会话时标出无法回放的区间。重启后先恢复会话归属，不能同时让 Web、SDK 和 ACP 三个进程接管同一原生会话。

**服务到手机**

1. 会话流使用 `(streamId, seq)`。每个会话有独立的连续序号，目录和跨会话待办有单独的流。每次变更在一个事务内更新视图、追加事件及推进对应序号。提交成功后通知订阅者。合并短时间内的文字变化，同一消息带单调版本，按版本替换。大文本按版本分页取回。
2. `session.follow` 先登记订阅，再在同一个读事务中取最近窗口、任务状态、队列、审批和序号 H。首次返回快照。若已有有效游标，只补该游标之后的事件。捕获快照期间发生的提交由数据库从 H+1 补读，通知仅用于唤醒，定期核对最新序号防止丢唤醒。
3. 客户端一起保存视图和最后连续应用的序号。重复事件忽略，发现跳号先停用受影响操作并请求缺口。游标超过保留期、流重建或缓存缺失时换完整快照。首次打开若原生核对尚未完成，显示「同步中」，服务核对完成后推送新版本。翻旧历史不推进实时游标。
4. 每个订阅有独立的有界输出缓冲，慢客户端断开后从已应用位置恢复。首轮试验以 50 ms 合并文字、每会话保留最近一万条增量为起点。压缩前写入覆盖该位置的快照。dsh 已记录的正文单独存放并标注可读范围。原始临时流可以淘汰，已接受的任务和核对依据不能一起淘汰。

## 5. 协议与持久化

SSH 内使用逐行 JSON-RPC 2.0，协商主版本、引擎版本、能力与帧大小。方法名属于 PocketHelm，原生协议只在适配器出现。连接重建后重新获取能力。下例省略握手，展示同一项 B 的提交与结果。

```jsonl
{"jsonrpc":"2.0","id":9,"method":"queue.promote","params":{"session":"s7","operationId":"op42","itemId":"B","expectedQueueRevision":12,"expectedTurnId":"T"}}
{"jsonrpc":"2.0","id":9,"result":{"operationId":"op42","state":"reserved","queueRevision":13}}
{"jsonrpc":"2.0","method":"session.event","params":{"session":"s7","streamId":"e2","seq":306,"kind":"operation.changed","operationId":"op42","itemId":"B","state":"accepted","queueRevision":14}}
```

| 方法组 | 关键约定 |
|---|---|
| `hello`、`directory.follow`、`session.follow`、`session.page` | 目录、状态、权限、队列、同步时间与缺口。会话引用由服务生成，绑定环境、引擎和原生会话。 |
| `message.submit`、`queue.edit/reorder/remove/promote`、`turn.stop`、`request.answer` | 明确 start、queue、steer 三种意图。每次修改带 operationId 与相关预期版本。服务以固定操作集合校验，客户端不能传任意引擎方法。 |
| `operation.get`、`queue.resume` | 连接丢失先查询旧操作。版本冲突返回当前状态，操作已执行返回已有结果，不确定时返回待核对。恢复队列不能略过未决项。 |
| `attachment.begin/append/finish`、`artifact.read` | 分块上传、核对偏移、总大小及摘要，完成后返回附件 ID。回复图片、文件卡片使用会话绑定的引用、类型、版本和大小。保留既有目录及大小限制，不接受任意路径下载。 |

**回执乱序**。JSON-RPC 的 id 只标识一次请求，operationId 跨重连有效。客户端按序号应用事件。若事件先到、较早的 reserved 回执后到，只解除发送等待，不能把 accepted 改回 reserved。队列版本仅在可见内容、顺序或可用操作变化时递增。相同操作的重试返回原受理凭据，最新状态由 operation.get 或事件给出。服务在派发前为每次尝试独立生成引擎消息 ID，消息本身在排队、编辑和改发期间保持同一 itemId。

SQLite 在每个开发机用户下独立建库。以下为逻辑表，实际迁移随实现提交。

| 表 | 约束与用途 |
|---|---|
| sessions、items | 环境、引擎、原生会话 ID 联合唯一。保存活动回合、同步状态、最新窗口及正文版本。 |
| queue_items、operations | 队列项有稳定 ID、位置、版本、状态、附件引用。操作 ID 在该环境内唯一，绑定规范化请求摘要，同 ID 不同内容返回冲突。重复检查优先于版本检查。 |
| dispatches、requests | 一项同时最多一个未决派发。冻结内容、目标和引擎消息 ID，派发结果和任务终态分开。审批记录绑定适配器代次，重启后须重新确认有效性。 |
| streams、events | 每条流独立分配 seq，主键为流 ID 与 seq。事件压缩不删除操作去重记录。重建数据库更换流身份，旧客户端不得自动补发。 |
| artifacts | 文件引用按环境、会话和版本隔离。上传临时文件有过期时间，待发和待核对中的附件保留引用。 |

## 6. 实施顺序与验收

| 阶段 | 可验收结果 |
|---|---|
| 1 · 服务骨架与 Codex 只读 | 在独立用户状态目录运行服务，模拟两条 SSH 连接。核对版本协商、快照与增量、同回合丢增量、列表与详情一致、慢读者、重启、休眠唤醒。先用录制的合成事件和隔离 App Server。 |
| 2 · Codex 写入 | 打通文字与图片、排队、编辑、改发、停止、审批。并发编辑与领取只能一个成功。换轮不能误发。分别在保存前后、写网络前后、收到回执前后终止进程，检查无静默重发。加入原生队列外部变化测试。 |
| 3 · Android 接管 | 用一个连接替代两套直连和轮询，保留阅读与编辑组件。逐项核对 [2.0.6 清单](../../tasks/2026-12-13-codex-session-reliability.md)，包括搜索、归档、权限、模型、计划、目标和文件。两部客户端应收敛到相同状态，旧响应不能覆盖新草稿。 |
| 4 · dsh | 常驻服务持有 ACP，手机断开期间仍能跑完合成任务并派发下一条。模拟 ACP 进程崩溃、审批离线和历史缺口，不能自动重发。独立评估 Host 接口，验证通过再开放原生补充和历史。 |
| 5 · 切换 | 先部署服务并验证原配对能连新路由，再切 Android。切换前处理旧待发项，旧版本未提交草稿和未决记录不导入。单一会话只有一个 PocketHelm 写入路径。新端握手失败提示升级开发机，不自动回退直连。旧路由在切换完成后退役，保留原配对记录。 |

### 验证边界

[SQLite 验证模型](test_model.py) 仅验证关键事务顺序。执行 `python3 docs/design/pockethelm-server/test_model.py -v`。它不启动实际服务，也不代表已经验证引擎、移动网络或覆盖升级。常驻服务无法解决 Compose 的表格对齐、缩放手势或滚动问题，手机离线通知同样需要单独的投递渠道。
