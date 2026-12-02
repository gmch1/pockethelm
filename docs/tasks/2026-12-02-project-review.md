# PocketHelm 整体代码审查

状态：R1–R6 及收尾发现的 R7 已修复并发布 0.4.35/45；已本地提交，未 push。原审查记录保留如下。

## 范围与方法

- 审查基线：`7702bc54b6bb404ae5af02c7f96ed0f554f40333`（已发布 0.4.33/43），分支 fix/composer-context-action。
- 检查 Codex/DeepSeek ViewModel、引擎适配器、发送与排队、回执持久化、连接/恢复、环境切换、共享 UI/存储、SSH/RPC、配对与安装器，以及 ZCode 下线残留。
- 以实际代码和受控复现为依据；历史文档“已修复”不替代当前验证。没有调用真实模型、没有使用点数、没有委派其他 agent。
- 临时 Android 探针使用真实 DshViewModel、隔离 Vault、内存假 RpcEndpoint，直接构造合法状态和服务端事件，不连接真实会话。测试断言的是缺陷表现：`OK (5 tests)` 表示 **5 个缺陷均成功复现**，并非业务验收通过。临时测试源已移出仓库，保留在私有证据目录。
- 常规检查：JVM 148 项，147 通过、1 专用 SSH 用例跳过；Python 顶层 9、dsh 安装器 10、配对 13 项全部通过。现有测试全绿仍未覆盖下列场景。
- 证据：`~/.local/state/pockethelm/project-review-20261202/`，包含 ProjectReviewProbeTest.kt、probes.txt、build.log、python-*.log、custom-home-probe.json、review-evidence.json。探针 SHA-256 为 `55ff591463476dad68dd786ebb277452957dd3b9e248d5872f763bea04860d2c`。测试 APK 已卸载，正常 App 数据和权限基线保留。

## 确认问题

### R1 / P1：DeepSeek 冷启动不恢复已有待确认消息

- 位置：`DshViewModel.kt:323–327`。
- 条件：Vault 存在 pending，但重建 ViewModel 后 outgoingBySession 没有此会话键。
- 原因：`outgoingBySession[ledgerKey]?.none { ... } == true` 在键不存在时得到 null，不进入恢复分支。注释承诺“恢复待确认气泡”，实际最关键的冷启动路径恰好跳过。
- 影响：持久回执还在，UI 却没有待确认气泡/提示，用户容易把未知结果当成未发送，再次提交。
- 复现：`reproduceColdPendingNotRestored`，隔离 Vault 有 old 回执，select 后 outgoing 为空。
- 修复：不存在内存记录应允许恢复；只禁止覆盖已有同 commandId 记录。
- 验收：进程重建后原文本、commandId、原提交时间和 UNCERTAIN 提示恢复；已有 SENDING/ACCEPTED 不降级，不自动重发。

### R2 / P1：DeepSeek 新发送会覆盖未核对的旧回执

- 位置：`DshViewModel.kt:398–406,432–436,479`；`DshScreen.kt:84–86`。
- 条件：同会话上一条结果未知，用户未确认解除，又提交新内容。
- 原因：发送入口与底层 dispatch 没有 pending 保护；Vault 每会话只有一个 pending 槽位，新命令直接写入同一键。后续确定结果又会无条件清除此键。
- 影响：旧 commandId 的持久证据被覆盖/删除，之后重启无法再核对。即使只修 R1，仍会发生；UI 目前“核对后解除”的提示并不限制新发送。
- 复现：`reproduceNewSendOverwritesUnconfirmedReceipt`，保留旧 pending 和 UNCERTAIN 展示，调用新发送，假 RPC 实际收到一次 prompt，Vault commandId 被换成新值。
- 修复：在所有派发入口统一保护未核对回执，并按 commandId 归属清除；若产品允许未知结果期间新发消息，必须改成多回执存储，不能覆盖旧记录。
- 验收：新发送、暂停队列续发、提升队列均不能覆盖旧 pending；异步失败不能清掉其他 commandId 的回执；用户显式核对后才释放保护。

### R3 / P1：后台会话结束会清掉前台会话的执行状态

- 位置：`DshViewModel.kt:480–483`，与 `DshScreen.kt:87–88` 停止控件门控联动。
- 条件：A、B 同时有在途任务，当前查看 B，A 返回结束结果。
- 原因：onTurnOutcome 无条件写 `promptInFlight = state.selected?.id == sessionId && ...`；A 不等于 B 时直接写 false，而没有保留/计算 B 的实际状态。
- 影响：B 仍在运行，界面却显示空闲，停止入口随之消失。队列状态有目标判断，但执行标志没有正确隔离。
- 复现：`reproduceBackgroundOutcomeClearsForegroundRunningState`，outbox 中 B 仍 in-flight，A 结束后 B 的 promptInFlight 变成 false。
- 修复：后台结果只更新其所属会话；前台执行状态从当前选中会话的 outbox 派生，并保留连接代次检查。
- 验收：A/B 并发，任一后台任务成功/失败/取消均不能改掉当前任务的停止入口或队列，真正结束当前任务才清除执行状态。

### R4 / P1：并发权限请求覆盖，第一条失去应答入口

- 位置：`DshViewModel.kt:600–604`；`DshState.permission` 是单槽位。
- 条件：两个并发会话先后发出 session/request_permission，第一个尚未处理。
- 原因：收到后一请求时直接 copy(permission = permission)，没有按 requestId/会话保存多条请求，也没有对被替换请求回复取消。
- 影响：UI 只剩最后一个请求，前一个服务器请求仍等待，当前连接里没有对应应答入口，任务可能持续卡住。
- 复现：`reproduceConcurrentPermissionOverwritesFirstRequest`，ra(A) 被 rb(B) 替换；结合代码确认不存在保存 ra 的队列/映射。
- 修复：按连接代次、raw requestId 和会话管理多个待应答请求，UI 展示当前会话对应项并提示其他会话的待处理数；禁止静默覆盖。
- 验收：A/B 请求同时存在，可分别处理；回复一个不丢另一个；断线清理旧请求且不在新连接上应答旧 ID。

### R5 / P2：返回运行中的 DeepSeek 会话后模型设置消失

- 位置：`DshViewModel.kt:290–301,337,342–364`。
- 条件：A 正在执行，返回列表，再打开仍附着的 A。
- 原因：back 清空 config；select 非同一当前会话也清空 config；activeIds 仍包含 A，所以 open 不 resume，无法重新取回 options。没有按会话缓存的模型配置。
- 影响：模型/力度菜单消失，直到重新连接或收到额外配置推送；运行状态还在，配置展示却丢失。
- 复现：`reproduceReopeningRunningSessionLosesConfig`，A 有配置和在途任务，back/open 后仍 attached 且 in-flight，但 config 为空。
- 修复：按环境和会话保存配置投影，返回时恢复正确会话的配置；不可用时给明确状态，不能借其他会话的值替代。
- 验收：运行中往返列表及 A/B 切换后，各自模型/力度保持正确；迟到的 setConfig 回复不能污染另一个会话。

### R6 / P2：安装器的自定义 dshHome 没有传给启动器

- 位置：`scripts/dsh/install.py:36–41,121–128`。
- 条件：部署配置指定非默认 dshHome，SSH 启动环境没有同值 DSH_HOME。
- 原因：初始化和配置文件写入使用自定义目录，但 launcher_script 只导出 PATH，最终 `dsh --profile acp` 没有得到该目录。
- 影响：运行时改用默认或继承环境的数据目录，安装好的 provider/model 配置不生效，可能连接到另一个配置/会话库。默认目录部署不受此项影响。
- 复现：临时目录内执行真实 install()，使用假 dsh 可执行文件和临时 dispatcher；确认自定义 profile 已写入，执行生成的 launcher 时 DSH_HOME 仍是 UNSET。没有修改线上部署。
- 修复：启动器显式、安全引用并导出安装时选定的 DSH_HOME；初始化、配置、启动三者使用同一目录。
- 验收：临时非默认目录部署，实际启动器读到该目录；默认目录及带空格路径均正常，不能继承不一致的旧环境值。

## 原审查未计入六项的风险与产品观察

以下为基线观察；线程归属已在后续修复中收口，其余两项仍为独立后续事项。

- **并发线程边界待专项复现**：DshViewModel 214–227 使用 IO scope 的 adapter 回调直接调用 onTurnOutcome，RpcClient 的事件读循环也在 IO；它们会访问 OutgoingLedger、projections/activeIds 等普通可变集合，而 UI 操作在主线程。代码未建立统一线程所有权，存在竞态/集合并发访问风险。本轮没有用压力测试复现具体崩溃，不能把它写成“已实测崩溃”；修复多会话状态时应一起收口到明确的线程/串行执行边界。
- **后台会话的可见性待补验**：back 对在途会话不 close，后台结束后没有对应卸载/重列路径；服务端 list 隐藏 attached 会话。需要独立验证完成后返回目录是否长期缺项，尤其有暂停队列的会话。
- **消息时间属于产品取舍待确认**：后续 Codex 风格改版已去掉 UserBubble、AgentParagraph 的行内时间，时间主要保留在“你的消息”定位入口；MessageTimeDeviceTest 也改为不要求行内时间。与 0.4.29 的时间展示需求有差异，但改版明确采用无行内时间样式，本轮不直接判成未授权功能缺陷。

## 其余检查与限制

- Android 生产源没有 ZCode 引擎注册/调用；scripts 中剩余名字是 dispatcher 显式拒绝旧路由和对应测试，不是残留可用入口。
- Codex 发送/排队与连接恢复、共享按钮互斥、Vault、主机信任、RPC 写入及部署导出路径也已检查。本轮未找到与上述问题同样明确且已复现的新缺陷，不等于证明这些区域不存在其他问题。
- 没有验证真实模型额度耗尽、付费降级、第三方服务端协议变化，也没有完整重跑所有 UI 用例；不作“全项目无问题”的结论。
- 常规测试全绿与缺陷探针复现并存，主要测试缺口是 DeepSeek ViewModel 的冷启动、多会话、并发审批；现有 DshEngineClient/DshOutbox 单测和单会话现场用例不足以覆盖它们。

## 结论与后续

**原审查结论：4 项 P1、2 项 P2 待修复（现已修复，见下文）。** 优先处理 R1/R2 的回执恢复和防覆盖，再处理 R3/R4 的会话状态与权限请求归属，随后处理配置恢复和自定义目录。修复应转为“期望正确行为”的回归测试，不能把本轮缺陷探针直接当成验收用例。

本轮只新增该审查文档，未修改产品代码、未提交、未 push、未发布。临时 Android 探针源已从仓库删除，私有证据保留；测试包清理完成，无真实模型调用及点数消费。


## 2026-12-02 逐项修复与复查

用户授权修复 R1–R6、验证、发布新版本及提交，明确 **不 push**。基于已发布 0.4.33 的 7702bc54 建立 fix/dsh-review-findings；原审查未纳入六项的问题不自动声明全部解决。

- **R1：已关闭。** 内存无记录时正常恢复 Vault 中的回执；只有已有同 commandId 气泡才跳过。回归验证恢复原 ID、UNCERTAIN 和原提交时间，旧格式缺时间保持 0，已有 ACCEPTED 不降级。
- **R2：已关闭。** 新发送（无在途任务）、真正派发前、队列续发均检查持久 pending；未知结果未核对前不覆盖。所有确定结果和手动核对均按 commandId 归属清理；新命令的拒绝/失败不能删除旧回执。回归覆盖新发阻断、正常在途排队、丢回执后暂停续发、核对后续发、错误回执不清除、损坏记录 fail-closed、断线点击不创建假在途记录。UI 也保留待确认发送门控。
- **R3：已关闭。** 前台执行标志按当前选中会话的 outbox 派生；发送 finally 也校验连接代次和选中会话，导航时清除页面级 sending，避免离开在途写入后把发送中状态带到 B；不再由后台 A 覆写 B。A/B 并发结束回归通过。
- **R4：已关闭。** 按连接内有类型的 raw requestId 保存待应答映射，优先展示选中会话并显示待处理数量。应答绑定捕获的请求对象、会话、连接代次和 RPC 对象；相同请求在途应答去重，已过期弹窗不能回答新复用 ID，断线清空全部旧请求。回归用真实 RpcClient 的假桥接验证 A/B 各自回复、第二条保留、过期请求拒绝与断线清理。仅允许原有 once-only 选项。
- **R5：已关闭。** 配置按会话缓存，在切换/返回时恢复；后台配置推送更新自己的缓存，resume/setConfig 的迟到结果校验连接代次且只刷新所属前台会话。回归验证运行中 back/open 配置保留，A 的迟到配置回复不修改 B，并可切回 A 看到正确结果。
- **R6：已关闭。** 安装器将归一化 dshHome 显式传入启动器并安全引用为 DSH_HOME。增加可执行 launcher 测试及完整临时 install 测试，覆盖默认/自定义/带空格目录及错误继承环境变量。已同步现有托管 launcher；修改前检查其与旧安装器产物一致并备份，仅新增数据目录导出，不改账号/模型 profile、不重启服务。

### 状态串行化与验证边界

为保证上述会话映射和回执检查之间不被 IO 回调并发修改，DeepSeek outcome scope 改为 Main.immediate，RPC 事件进入 Main 后先检查连接代次。实际阻塞读写仍在 RpcClient/SshTransport 的 IO worker。原审查提到的集合跨线程风险随此收口；未宣称经过无限压力测试。

本轮未改变“后台已结束会话是否需要自动卸载”的原生可见性策略，也未重新加入改版中隐藏的行内时间；它们属于原审查的额外待确认项。

### 验证结果

- JVM：148 项，147 通过、1 专用 SSH 夹具跳过、0 失败/错误。
- Python：顶层 9、dsh 安装器 12、配对 13，全部通过。临时安装使用假 dsh 可执行文件，不修改真实账号或项目。
- 新回归及发送专项首轮 22/22；增加 DeepSeek 真实只读连接检查并扩展阅读、时间、恢复、图片回归后，实际 0.4.34/44 APK **34/34 通过**，无失败/跳过。两轮重叠不相加。真实检查只 initialize/list/close，不创建会话、不发送 prompt，不消耗模型额度或点数。
- 最终补强 R1 原时间/旧格式断言的专项复验结果和发行产物哈希见下文。证据保存在 `~/.local/state/pockethelm/dsh-review-fixes/`，含 DshReviewRegressionTest、device-final.txt、build-candidate.log、python-*.log、launcher-deployed.json。
- 复查结论：R1–R6 已按正确行为补回归并修复，允许在最终产物核验后发布；不 push、不合并 main。


### 最终发行验证

- 在最后复查中补强了 R3 的“写入期间返回列表再打开另一个会话”回归，防止页面级 sending 被继承而永久禁用另一会话的发送；R1 另补原提交时间及无时间旧格式的断言。
- 最终 0.4.34/44 发行包 **35/35 真机通过**，无失败/跳过：DshReviewRegressionTest（12 项）、ComposerActionDeviceTest、RemoteSendRealtimeTest、ReadingUiDeviceTest、MessageTimeDeviceTest、SessionRecoveryDeviceTest、ImagePickerUiTest。该轮覆盖上述中间候选验证，不累计相加。
- APK SHA-256：`80d221438a8279030f37db0924aba4a866b72e049e41f2a01b549f92b341ffd1`，与 129 安装包一致；沿用签名 54c2508d…，不可调试，包名 com.gmch.codexremote。
- 最终 android/、scripts/ 源码快照：`82961e2fc6ea3505bd6f7ee3a612b47ebe0ae554955bead75c34e7178420f20e`；按所有跟踪/未忽略新增源文件的 path + NUL + bytes + NUL 排序计算，清单见 verified-local.json。
- 发行证据：`~/.local/state/pockethelm/release-0.4.34/`；开发验证日志另在 dsh-review-fixes/。测试包与本次截图缓存已清理；正常数据、配对与权限基线保留；没有创建远程测试会话，没有模型调用或点数消费。
- 最终复审：R1–R6 关闭，通过，可发布。仅本地提交，不 push、不合并 main。


## 收尾补充：R7 暂停队列旧队首的派发接线

- R1–R6 修复版已作为 0.4.34/44 上传并通过公开索引和完整下载校验，源码提交 fdff5132，APK SHA-256 为 `80d221438a8279030f37db0924aba4a866b72e049e41f2a01b549f92b341ffd1`。
- 收尾进一步复核暂停队列时发现另一处已有问题：DshOutbox.offer 返回旧队首，但 ViewModel.send 仍用新输入的 commandId/text 调 dispatchPrompt。会造成新消息越过旧队首，且回调 ID 与 outbox 在途槽位不匹配，无法正确结算。
- **R7 已修复，最终版本顺延 0.4.35/45。** 派发严格使用 dispatch.item 的 ID 与文本；新输入留在队列、标为 QUEUED 并清除其草稿。新增 newInputResumesPausedHeadWithItsOwnCommandIdAndText，验证先发旧队首、pending 归属正确、新消息保留，旧队首完成后按 FIFO 自动发送新消息并正确切换 pending。
- 此边界使用假 RPC 验证，不调用模型。0.4.35 将包含已发布的 R1–R6 修复和 R7；不 push。


### R7 最终复验与 0.4.35/45 发行包

- R7 的整组候选包 36/36 通过；再补上“旧队首/自动续发不清除新草稿”的保护后，最终 APK 运行 DshReviewRegressionTest（13 项）、ComposerActionDeviceTest、RemoteSendRealtimeTest，**25/25 通过**，无失败/跳过。各轮重叠，不累加。JVM 148 项仍为 147 通过、1 专用 SSH 夹具跳过。
- 新输入加入暂停队列时，先派发旧队首，新输入保持 QUEUED；持久 pending 与 outbox 在途 ID 一致，旧队首正常结束后按 FIFO 发出新输入。新草稿即使文本恰好与旧队首相同，也不会被清除。
- 最终 APK SHA-256：`a5288b6f30c2d136759bdaa84c05d76bad43920ec1376e81a3c2f6ac017f0292`，与 129 安装包一致；签名沿用 54c2508d…，不可调试。
- 最终源文件快照：`22026d2e35ac7237280cfb5448725911e12cc72c1e6871103a948293ed94ddc1`（android/、scripts/ 全部跟踪及未忽略新增文件，排序 path + NUL + bytes + NUL）。
- 最终证据：`~/.local/state/pockethelm/release-0.4.35/`；R1–R6 的 Python 9/12/13 项验证及 launcher 部署记录沿用 dsh-review-fixes/。测试包和本次截图缓存已清理，正常 App 数据、配对、权限基线保留。无真实模型回合，无点数消费。
- 复查结论：R1–R7 已修复，通过，可发布 0.4.35/45；不 push。


## 最终商店发布记录

- **最终版本 0.4.35 / versionCode 45 已发布**，包括 R1–R6 修复及 R7 暂停队列派发/草稿归属保护；取代中间的 0.4.34/44。
- 本地代码提交：`fdff5132`（R1–R6）、`83733794`（R7 与 0.4.35）。提交源码已与实测构建的源文件快照核对一致。
- 上传 API 返回 published；公开 HTTPS 索引的版本、包名及签名匹配，完整下载 `com.gmch.codexremote_45.apk` 与本地实测包、129 安装包一致，SHA-256 为 `a5288b6f30c2d136759bdaa84c05d76bad43920ec1376e81a3c2f6ac017f0292`。
- 最终证据：`~/.local/state/pockethelm/release-0.4.35/`（build-final.log、device-final.txt、verified-local.json、source-commit.json、upload.json、index-v1.jar、download.apk、store-verified.json）；中间版本和开发记录分别保存在 release-0.4.34/、dsh-review-fixes/。
- 按用户要求只做本地提交：**未 push，未合并 main**。原审查文档和修复记录一并入库；测试包与本次截图缓存已清理，正常数据与权限基线保留。
