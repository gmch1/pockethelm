# 输入框移除排队/插入切换

状态：实现完成，自动化通过，待 review。

## 需求与验收

- 用户提议（2026-11-15）：输入框里的 排队/插入 切换按钮没必要；砍掉后统一用消息排队行下方的「立即发送」处理"想现在发"的场景，UI 更简洁。
- 范围：共享 `ChatComposer` 移除切换按钮与 `insert`/`changeInsert` 参数（含 P2 引入的 `insertAvailable`）；Codex 屏移除 steer 状态（`vm.send(false)`，底层 `turn/steer` 路径保留在 `RemoteViewModel`/契约中，仅入口下线）；ZCode 屏移除切换接线，`ZcodeViewModel` 发送恒为 `MessageDelivery.Queue`，`ZcodeState.delivery` 字段与 `vm.delivery()` 移除；dsh 屏去掉占位参数（P2 本就无此开关，本地排队受服务端单在途限制本就不能"立即发送"）。
- 已知取舍：「插入/steer 当前任务」入口随按钮下线（协议与客户端能力保留，恢复入口即可用）；ZCode 队列行的 立即发送/编辑/移出队列 仍需桥接器 queueOps 能力，Codex 队列行仍只有 移出队列（服务端无 promote）。
- 验收：三引擎输入框不再渲染切换控件；发送走各引擎默认投递（空闲即立即开始，忙时排队）；编译与全部既有自动化通过。

## 实现与验证

- 改动文件：`WorkspaceUi.kt`（ChatComposer）、`MainActivity.kt`（Codex ChatScreen）、`ZcodeScreen.kt`、`ZcodeViewModel.kt`、`DshScreen.kt`。无新增文件。
- 验证（2026-11-15，分支 `feat-dsh-acp-engine` 未推送栈上）：`:app:compileDebugKotlin` 通过；`:app:testDebugUnitTest` 全量 **186 通过 / 0 失败 / 1 跳过**（SshIntegrationTest 无环境，既有基线）。UI 层无 JVM 测试先例（Compose UI 由真机验证覆盖）。
- 说明：本任务按约定独立成文档；实现落在 `feat-dsh-acp-engine` 分支（该分支含 P2 未推送提交，且本改动回退了 P2 引入的 `insertAvailable` 参数，拆到 main 会造成同文件交叉，故同栈提交）。

## Review

（UI 层小改动；如需集中 review 再记录。）

## 发布或完成

（随下次版本发布。）
