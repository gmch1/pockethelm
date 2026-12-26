# 运行中发送和队列插话

状态为已完成。基线 69fc7154，参照 DSH-Go 9a2c6fe 的 agent_chat_screen、agent_docks 和 agent_backend_state。

## 需求与验收

用户要求简化运行中排队和插入。选中动作直接发送本条，常用操作不需长按，不改变后续消息偏好。保留原有队列编辑、排序、撤回和异常核对。停止并发送等到原回合确实结束，切换会话、草稿变化、已有队列或状态未确认时不自动发送。验证真机可达性、回执、并发边界和草稿隔离。

## 实现与验证

使用隔离预览包与模拟 RPC，不触发真实模型。此轮未要求发布。

- TaskEditor 和 CodexChat 现在直接提供「插话」「排队」两个动作。带箭头的主按钮沿用原偏好，默认排队，修改偏好移到更多菜单。无有效回合时只显示排队。空草稿在输入区停止，有草稿时停止移到标题栏。长按主按钮打开单次发送面板，切换回合、修改内容或附件使旧面板失效。
- QueueDock 使用右对齐气泡和生效提示。开发机仍持有且可以插入的消息提供「插入」按钮，绑定消息版本与回合。原生队列、待核对消息、没有活动回合等情况保留原有操作限制。点击或长按正文仍可管理消息。
- RemoteViewModel 停止并发送先读取队列，等待原回合终态，再走已有持久化发送流程。最长等待 10 秒。未收到可识别的新回合回执时按未确认处理，禁止自动重试。
- 129 测试机 Android 13，com.gmch.codexremote.preview 2.0.16-preview.1（63）。预览 release 签名摘要 54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5，无调试标志。预览 APK SHA-256 为 5e8f2a00dd24250356fa20589e1ab489386acce76eb7432395641b096eca0439。android 与 server/README.md 的改动文件路径排序后逐文件 sha256sum 清单摘要 27c06257f36fc11eb05044f0b94ac29c2bc1d576fa5e21856fe50fedcf75e136，证据 ~/.local/state/pockethelm/ux-review/follow-manifest。
- testReleaseUnitTest、assembleRelease、assembleReleaseAndroidTest 和 lintRelease 通过。206 单测通过，真实 SSH 条件跳过 1，Lint 0 错误。scripts/android/device_test.py 重装并核验权限，54 项通过，覆盖单击排队和插话、真实长按、旧回合变化、停止后发送及编辑取消。日志 buildfollow2、releasefollow2、phonefollow2。

## Review

- R1 首轮长按测试选中子节点，未找到真实手势目标。改为沿无障碍树定位可长按的按钮，保留真实触摸及松手不发送断言。复测通过。
- R2 回合探测期间仅收到空闲状态时仍需等待原回合终态。已区分其他有效回合和暂时空白 ID，保留超时及不重发限制。覆盖队列刚发生变化、编辑草稿和新回合缺少回执。

## 完成

首次联测无线 ADB 中断，重新连接并清理中断用的专用转发。scripts/android/host_test.py 重跑后手机与 Go 夹具均通过，涵盖编辑后从队列气泡一键插入、草稿保留、输出追平。证据 follow-joint2 和 follow-jointlog2。测试包和预览包已清理，保留正式包。未改服务端协议、未提交或发布。
