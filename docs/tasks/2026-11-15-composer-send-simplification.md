# 输入框移除排队/插入切换

状态：实现完成；dsh review R22（androidTest 编译失败）已修复，R23–R25 处置完毕，复看通过。

## 需求与验收

- 用户提议（2026-11-15）：输入框里的 排队/插入 切换按钮没必要；砍掉后统一用消息排队行下方的「立即发送」处理"想现在发"的场景，UI 更简洁。
- 范围：共享 `ChatComposer` 移除切换按钮与 `insert`/`changeInsert` 参数（含 P2 引入的 `insertAvailable`）；Codex 屏移除 steer 状态（`vm.send(false)`，底层 `turn/steer` 路径保留在 `RemoteViewModel`/契约中，仅入口下线）；ZCode 屏移除切换接线，`ZcodeViewModel` 发送恒为 `MessageDelivery.Queue`，`ZcodeState.delivery` 字段与 `vm.delivery()` 移除；dsh 屏去掉占位参数（P2 本就无此开关，本地排队受服务端单在途限制本就不能"立即发送"）。
- 已知取舍：「插入/steer 当前任务」入口随按钮下线（协议与客户端能力保留，恢复入口即可用）；ZCode 队列行的 立即发送/编辑/移出队列 仍需桥接器 queueOps 能力，Codex 队列行仍只有 移出队列（服务端无 promote）。
- 验收：三引擎输入框不再渲染切换控件；发送走各引擎默认投递（空闲即立即开始，忙时排队）；编译与全部既有自动化通过。

## 实现与验证

- 改动文件：`WorkspaceUi.kt`（ChatComposer）、`MainActivity.kt`（Codex ChatScreen）、`ZcodeScreen.kt`、`ZcodeViewModel.kt`、`DshScreen.kt`。无新增文件。
- 验证（2026-11-15，分支 `feat-dsh-acp-engine` 未推送栈上）：`:app:compileDebugKotlin` 与 `:app:compileDebugAndroidTestKotlin`/`:app:assembleDebugAndroidTest` 通过；`:app:testDebugUnitTest` 全量 **187 通过 / 0 失败 / 1 跳过**（SshIntegrationTest 无环境，既有基线）。androidTest 编译自本轮起纳入验证门（R22 教训）。UI 层无 JVM 测试先例（Compose UI 由真机验证覆盖）。
- 说明：本任务按约定独立成文档；实现落在 `feat-dsh-acp-engine` 分支（该分支含 P2 未推送提交，且本改动回退了 P2 引入的 `insertAvailable` 参数，拆到 main 会造成同文件交叉，故同栈提交）。

## Review

dsh review（2026-11-15，R22–R25）：

- **R22（blocker，已修复）**：androidTest 源集仍引用 ChatComposer 旧签名与 `ZcodeState.delivery`——`ImagePickerUiTest:78`、`ReadingUiDeviceTest:130/283`，且 `deliveryToggleKeepsKeyboardFocusSelectionAndDraftWhileTyping` 整例与 toolbar 用例中的切换断言已测已删功能；`LegacyEngineUiHarness` 的 3 参 `builtinEngines` 重载随 P2 注册变更失效（编译器实测，评审未列出、一并修复）。修复：删过时用例与 helper、toolbar 用例保留引擎切换/草稿保留断言、harness 补建 DshViewModel；验证门纳入 androidTest 编译与组装。
- **R23（建议，已修复）**：`send(steer)` 无生产 true 调用方；两处“请关闭插入模式”错误文案已不可操作——改为“带图片的消息暂不支持介入执行”，`send(steer)` 加注释注明入口已下线、仅契约/测试通道保留。
- **R24（建议，已修复）**：Codex 屏改用 `vm::send`（新增无参 `send()` 重载），与其他引擎一致。
- **R25（记录，无缺陷）**：ZCode `delivery` 删除路径干净；`recoverPending` 读的是 ack JSON 字段，服务端仍可能回 guide 属如实回显。

## 发布或完成

（随下次版本发布。）
