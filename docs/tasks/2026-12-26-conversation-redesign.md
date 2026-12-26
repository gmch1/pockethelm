# 远程 Codex 对话页重构

状态为已完成。承接 followup-actions，基线 69fc7154 和本工作区已有的排队交互改动。

## 需求与验收

按 DSH-Go 9a2c6fe 的 conversation、conversation_full、empty、message_menu、send_options 参考图和 Agent 聊天代码重做界面与操作。保留远端 Codex 功能，操作不得越过原有写入保护。覆盖会话切换、空态、消息阅读和操作、发送、队列、进度与审批。仅在隔离包中测试，无发布请求。

## 实现与验证

- ConversationScene 用浅蓝到淡紫渐变、圆角浮层及侧栏组织远程会话。左上角切换已加载的会话和项目，系统返回键回到项目列表。标题菜单提供对话目录，支持搜索已加载的问题和回复并定位，模型选择及额度合并。新建默认沿用当前目录，仍由用户确认权限。
- 空会话提供四种草稿起点。输入区单行起步，附件、引用、长稿按需展开。引用保留原有文字，独立显示两行预览，可移除或进入全文编辑。引用作为 Markdown 随草稿保存，重新进入会话后可按普通文字编辑。保留上轮排队、插话、停止后发送与队列操作。
- 消息长按菜单支持复制、选择文字、引用、分享和将用户消息填入草稿。长消息先读完整内容，失败时只可选择节选。思考摘要可展开，代码支持横向滚动、换行与复制。审批卡片直接嵌入时间线，底部提示可重开详情，复用审批版本与连接校验。
- 参考界面来自本地 DSH-Go 仓库 app/test/chat/goldens，未引入第三方图标、角色或 Flutter 运行时。保留 Codex 支持的操作；语音按钮使用系统听写，未接入音频通话、同一回复多版本或从任意消息回退并分叉。

## Review

R1 初次构建中新增消息操作参数破坏尾随 lambda，恢复原调用约定后构建通过。R2 Lint 发现消息操作在组合中读取未订阅的状态，已显式传入编辑状态。R3 核对真机截图后，运行中模型设置收进标题菜单，给会话名和状态留空间，空会话快捷卡片改为短说明。首轮真机测试 70 项通过，调整后一次合并运行被中断，不计通过，后续按组重跑。

## 验证

源码以 69fc7154 为基线，包含上一轮未提交改动。源码变更清单为 ~/.local/state/pockethelm/ux-review/scene-files，SHA-256 为 b7ecb41c3066941e81faff11d500b483961964e5dab14538c875072c282eb611。执行 testReleaseUnitTest、assembleRelease、assembleReleaseAndroidTest、lintRelease，206 项单测通过，外部 SSH 条件跳过 1 项，Lint 0 错误、21 警告、1 提示。测试机 129，Android 13。隔离包 com.gmch.codexremote.preview，版本 2.0.16-preview.1（63），非调试构建。artifacts/PocketHelm-conversation-preview.apk SHA-256 为 bcb2a032bc4c45050430b4593564b6a1cea822734d8b70ffd948d9cab2fbc7b2，签名摘要 54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5。

R4 内嵌审批和审批详情同时具有相同按钮文案。首次分组复测 55/56，失败用例点到了过渡中的节点。调整测试以等待详情窗口出现后再操作，保持产品 APK 哈希不变。审批、阅读和时间展示组复测的 Android 测试报告为 OK (31 tests)，系统 TestRunner 确认 0 失败，外层脚本在收尾阶段中断。phonesC3、phonesC4 的成功用例按类和方法去重共 70 项。真机截图使用合成会话。仅验证系统语音入口和分享入口，未对外分享内容或调用真实模型。

## 完成

scripts/android/host_test.py 首轮无线 ADB 中断，重连并清理旧映射后，临时 Go 服务和真机测试均通过，日志 scene-joint2、scene-jointlog2。已移除测试及预览包，保留正式包与日常数据。源码清单和 git diff --check 复核通过。尚未提交、推送或上架。

## 2.0.17（64）正式发布

用户随后要求提交并上架，范围包含此前的排队和插话改动。服务端协议未变，不需要重新部署。正式包 com.gmch.codexremote 与上版证书一致，非调试构建。artifacts/PocketHelm-2.0.17.apk 的 SHA-256 为 dc5b077f42ef1ab5e1348201ea88e13b94a7aaa7a590c73468fdecb74c3cab12。证据目录 ~/.local/state/pockethelm/release-2.0.17，verified-local.json 中 191 个文件的清单摘要为 1a27e3bb764f81a0f78669ce0a289a07cd2a78dbaf6710f8f31bf6122a8a98e1。

执行 testReleaseUnitTest、assembleRelease、assembleReleaseAndroidTest、lintRelease。单元测试 206 通过，真实 SSH 条件跳过 1 项，Lint 0 错误、20 警告、1 提示。129 Android 13 从商店原版 2.0.16 覆盖升级，隔离配对、设备身份和主机信任验证 2/2 通过，记录见 seedPairing.txt 和 verifyPairing.txt。

重装并预配置权限后，正式包真机回归 76/76 通过，测试包清理与权限复查完成。2026-12-26 商店原条目更新为推荐版本 2.0.17。核对回执、更新说明、v1 和 v2 签名及仓库身份，公开完整下载与实测 APK 逐字节一致。见 device.txt、publish-result.log。
