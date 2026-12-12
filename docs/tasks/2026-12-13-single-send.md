# 会话输入框只留一个发送按钮

状态：本轮实现和验证完成，未发布

## 需求与验收

- 用户反馈排队与发送并排太挤。输入文字或纯图时只显示一个发送箭头，Codex 可长按选择另一种发送方式，保留偏好和回合检查。
- 空输入运行时可停止。有草稿时仍可从更多菜单停止，不清除输入。dsh 遵照已有排队语义。
- 同步修改交互原型。用 129 独立包检查单击、长按、停止、切换输入和图片。正式应用和配对数据保持不变，不发布商店。

## 实现与验证

- TaskEditor 根据空输入、待发内容和当前能力显示单个动作。Codex 有内容时轻点按偏好发送，默认立即补充。长按只打开另一种方式，需点选后才发送。回合尚未同步时不自动改投。dsh 按单请求约束提示发送后排队。
- 空输入且运行时保留停止。Codex 和 dsh 的更多菜单提供停止入口，保留正在编辑的内容。修改了[离线交互原型](../design/pockethelm-server/mobile.md)和三屏示意图。原型内的待发项改发仍属新服务提案，当前 Android 仅支持新草稿选择发送方式。
- 原型用 Node 和 playwright-core 运行 test_mobile.cjs，320、390、430、1280 像素宽 4 组交互通过。验证长按不自动提交、切换偏好、dsh 只有排队语义和主要容器宽度。
- 构建、源码、签名、清理与证据见[图片交付任务](2026-12-13-host-image-delivery.md)。129 独立预览包的最终 7 项中，3 项为图片测试，4 项为 ComposerActionDeviceTest、RemoteSendRealtimeTest 的 composerQueuesSecondMessageWhileTheFirstTurnKeepsRunning 和 rightArrowSteersCurrentTurnWithoutStoppingOrQueueing，以及 SessionRecoveryDeviceTest 的 openFromListSendThenStopWhilePostAckHistoryIsBlocked。未调用真实模型。

## Review

### R1 · 长按可能意外发送

- 实际注入按下、持续长按和抬起触摸事件。确认在点选排队前请求数为零且草稿不变，选中后只派发一次。单击箭头另验绑定原回合的立即补充，不调用排队与停止。通过，关闭。

### R2 · 有草稿时无法停止

- 通过更多菜单停止原回合，核对草稿仍在、重复点击不再次打断。无引导能力分支验证空白、文字与纯图切换，操作按钮每次只有一个。通过，关闭。

## 发布或完成

2026-12-13 完成，未发布商店。真实 dsh 后端未连接。
