# Codex 和 dsh 的手机对话页布局

状态为已完成。本次只做布局调研和交互原型，未改客户端和服务端。

## 需求与验收

对比手机上如何找会话、读回复、看执行进度、写消息及处理队列。重点检查连续发送两条后能否确认刚才发了什么、如何选中一条编辑或插入，以及键盘挤压可用空间时还能看见多少对话。区分公开截图、安卓样本的静态分析、网页实测和设计建议。

## 实现与验证

### 观察依据

- [OpenAI 手机操作指南](https://developers.openai.com/blog/mastering-codex-remote-for-engineering) 展示了 [项目与会话](https://developers.openai.com/images/blog/mastering-codex-remote-for-engineering.jpg)、[执行摘要](https://developers.openai.com/images/blog/mastering-codex-remote-side-chat.jpg) 和 [输入框](https://developers.openai.com/images/blog/mastering-codex-remote-skills-plugins.jpg)。这些是 iOS 截图。指南区分等当前任务结束后发送和向当前任务补充指令，用户可选择偏好。
- [已有安卓样本记录](2026-12-13-codex-android-parity.md) 对应 ChatGPT Android 1.2026.202（2620225）。复查 CodexRemotePendingReplyOverlay 和 CodexRemotePendingReplyPill（ms7、pk3）及操作菜单（bha、io0）。对照图中 Codex 队列依据组件绘制，输入框参考官方截图。没有在登录的安卓客户端上实测其尺寸、默认偏好或长按行为。
- dsh 0.3.0-rc.1，提交 bb6cdc38265d7e445b9ae6e18ff025cc918a9b87。复查 [QueueDock](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/client/ui-conversation/src/client/queue/QueueDock.tsx#L185-L230)、[队列样式](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/client/ui-conversation/src/client/queue/QueueDock.module.css) 和 [InputBar](https://github.com/deepseek-ai/deepseek-harness/blob/bb6cdc38265d7e445b9ae6e18ff025cc918a9b87/packages/client/ui-conversation/src/client/skeleton/InputBar.tsx)。在隔离环境启动实际网页，使用本地模拟模型和样例对话。通过 Chromium 触屏模式实测中文界面，窗口为 390 × 844。

### 布局对照

| 区域 | ChatGPT 的 Codex | dsh 手机网页 |
| --- | --- | --- |
| 查找会话 | 项目与最近任务是主要入口 | 工作区和会话在宽 280 像素的左侧抽屉。会话顶部是标题和「对话 / 轨迹」 |
| 阅读 | 用一行摘要概括文件修改和执行命令，点开看过程 | 用户消息靠右，回复直接排在左侧，回复下方放操作和时间。过程信息有时也占多行 |
| 输入 | 同一圆角区域内，上方写字，下方是添加、设置、模型与推理强度、语音和发送 | 输入卡片约 351 × 100 像素，左下放添加和权限，右下放模型及主按钮。执行中空输入显示停止，填字后可排队 |
| 待发 | 每条独立靠右排列，图标、正文摘要、更多菜单放在同一行。操作随消息状态变化 | 待发区接在输入框上沿。一条直接显示正文，多条默认只显示总数。展开后可逐条编辑、移出或插话 |
| 修改 | 从该条的菜单选操作。样本中能看到编辑、取消、移动和插入相关逻辑 | 在选中行直接编辑，其余行保留。输入区还有桌面快捷键提示 |

### dsh 实测

高度取页面元素的 CSS 像素，不等同于 Android 的 dp。以下均为短文本样例。

| 状态 | 队列高度 | 屏幕实际显示 |
| --- | ---: | --- |
| 1 条 | 40 | 消息摘要和操作图标 |
| 2 条，默认折叠 | 40 | 只见「2 条排队消息」 |
| 2 条，展开 | 112 | 标题和两条正文 |
| 3 条，展开 / 编辑 | 148 / 168 | 第三行切换成编辑框 |
| 6 条，展开 | 220 | 列表最多占 180 像素，第六条需要在列表中滚动才能看到 |

把窗口缩至 390 × 530 后，展开六条时从顶部栏下沿到队列上沿只剩约 107 像素。这项检查模拟可用高度减少，未调用安卓软键盘。

### 对 PocketHelm 的建议

基线 9df511ef。[QueueDock.kt](../../android/app/src/main/java/com/gmch/codexremote/QueueDock.kt) 已经显示最近两条，键盘打开时显示一条，支持长按和更多菜单。现在还有独立标题、操作提示、每条的序号和状态。优先减少重复文字，保留刚刚发出的内容。

1. 待发区紧贴输入框上沿。收起时同一行显示「待发 2」、最新一条摘要和「⋯」。新消息进来时立即替换摘要。只有图片时保留缩略图和张数。正常排队省掉逐条的状态行，失败、结果未知等状态需明确提醒，即使对应消息已折叠。
2. 点数量看全部，按发送顺序排列，打开时让最新消息可见。矮屏限制高度并允许内部滚动。正文建议 14–15 sp，触控区域至少 48 dp。长按某一条或点「⋯」可编辑、移出。只有能准确插入当前任务时才显示此操作。沿用[现有投递能力](2026-12-13-visible-queue.md)，dsh 本机队列的「下一条发送」和插入当前任务含义不同。
3. 输入框只保留一个发送箭头，沿用默认排队，空闲自动执行。附件、模型等放在框内底行。编辑待发内容保留当前草稿。执行细节和统计按需展开，优先给回复留空间。

### 交互原型与检查

- 仓库外的 layout-review 证据目录含实测截图、原型生成脚本、report.cjs 和 touch.cjs。离线 HTML 和含网页截图的 ZIP 放在忽略的 artifacts 目录。原型只更新页面内的样例数据，不操作真实队列。
- 运行 node report.cjs，320、390、1280 三种宽度均通过。逐项切换单条、多条、展开、编辑，检查无横向溢出，验证编辑后插入的正文。运行 node touch.cjs，390 像素触控长按及移出检查通过。共 4 组通过，0 失败，0 跳过。unzip -t 校验通过。
- 已停止隔离网页和模拟服务，临时会话目录和服务日志已移至回收站。没有接入用户账号或调用付费模型，没有安装测试包。未做 Android 真机验证。

## Review

### R1 · 原型长按松手时误触移出

- 首次触控检查发现，菜单出现时布局上移，松手生成的点击落在「移出」上。验收要求是长按仅显示菜单，单独点击后才能执行操作。
- 已在原型拦截本次触摸带来的后续点击。复测确认松手后菜单保留，再点击移出才删除选中项，其余消息保留。问题已关闭。未在 Android 产品中复现此问题。

## 发布或完成

2026-12-13 完成调研与原型复查。仓库仅新增本文档，未构建 APK，未发布商店。
