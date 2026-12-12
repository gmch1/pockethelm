# 会话最新消息与 Markdown 表格

状态：已发布

## 需求与验收

- 每次进入会话默认显示最新消息。缓存先显示，不能覆盖网络结果或在末尾重复出现。新回复、图片或 Markdown 异步增高时继续跟随末尾。用户主动上翻、定位或加载较早消息时保留位置。
- 表格各行列边界对齐、换行完整、支持 Markdown 列对齐和宽表横向滚动。流式追加时保留已渲染内容，避免切回原始 Markdown。
- 在 2.0.2 工作区继续，保持已有变更。先交付本地安装包，用户随后授权更新原商店条目并明确本次发布跳过真机测试。

## 实现与验证

- 当前工作区分支 `fix/list-refresh-and-image-preview`，基线 `ea3312b3d09915c9fc68a152c492648db325a7c3`，保留此前已发布但未提交的 2.0.2 变更。此次涉及 CodexWorkspace、RemoteViewModel、CodexChat、WorkspaceUi、MarkdownText、版本、测试与文档。
- 对照使用 2.0.2-preview.1，应用 SHA-256 为 `13c27afa8f20547d4f79e796c6323fccf085ea5b1e00589df12ce5b46dc2c1d1`。在 129 小米 Android 13 真机上执行相同三个合成用例，旧版均失败。首轮修复后三项均通过，见仓库外 `~/.local/state/pockethelm/latest-tables/` 下 baseline-10 至 12、fix-10 至 12。
- 本轮命令在 android 目录执行 `./gradlew --offline --max-workers=2 -PpockethelmPreview=true -PpockethelmTestBuildType=release :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease :app:assembleReleaseAndroidTest`。通过管理员统一入口重装、检查相机及后台和包间启动权限，再用项目 Device.setup 和 Device.test 运行。未调用付费模型。

- 使用 `git ls-files --cached --others --exclude-standard -z -- android scripts`，路径按字节排序，每项拼接路径、NUL、内容和 NUL。最终 141 项含新增源码，SHA-256 为 `67661e5a723cdfbc13c216ad2e413a45fb4136fde8aff70bc4aaa92a97d0e6a6`。
- JVM 176 项通过，0 失败，未提供 SSH fixture，跳过 SshIntegrationTest 1 项。预览包及正式包 Lint 分别为 0 错误 13 警告和 0 错误 12 警告。正式包改用 `-PpockethelmPreview=false`，省略测试 APK 任务。
- 最终测试使用独立包 com.gmch.codexremote.preview 2.0.3-preview.1（50），在 129 测试机核对安装包哈希。分组报告 grid-{1,3,4,5,6,8,9}.txt 中逐项核对 56 通过、0 失败、0 跳过。包括图片 2、发送 16、回执与 Markdown 14、阅读界面 10、DeepSeek 3、会话恢复 5、生命周期 6。grid-table-stream.png 是合成表格的真机截图。预览 APK SHA-256 为 `00594d53849534558fb8c67ea6c47f9117042cdc4e729ab6e676d269f6726165`，测试 APK 为 `c493cdaa96ac27105cb44c2cda7498168857547e9e4883d24679efecf5f07f2a`。
- 测试后卸载预览和测试包，保留原正式应用和授权。使用模拟 RPC、真实 Room 加密窗口和分段追加文本，未在真实用户会话中复现生产网络时序。DeepSeek 离线期间缺失的消息仍受引擎历史能力限制。

## Review

### R1 本地窗口与联网历史乱序

CodexConversation 原来会把读取开始后返回的磁盘消息误认为新到达的事件，拼接到最新消息之后。现在单独记录首屏缓存作为比较基线，保留真正的新事件。服务端返回空页也不再恢复旧缓存。测试覆盖真实加密窗口读取与模拟 RPC 交错、刷新请求合并，以及活跃会话快速返回前台时核对最新页并保留草稿。

### R2 重进会话和排版后停在旧位置

WorkspaceUi 先前保存了上次的停止跟随状态，滚动只随消息内容变化触发。改为每次进入默认跟随，按实际布局是否能继续向下滚动判断。验证定位旧问题、退回再进入、24 行表格异步增高、主动查看旧消息及恢复跟随。

### R3 表格边框与流式闪烁

MarkdownText 旧版按单元格独立画框，忽略列对齐，且解析期间暂时回到原文。旧版追加内容时表格高度在 448、605 像素间多次跳变。现在在后台串行解析最新输入并保留上一版排版，列宽不随逐字追加改变。每行按最高单元格统一画横竖线，解析对齐标记，补齐短行。

三项复查均已关闭。另测宽表滚动到最后一列再追加内容，表头和各行末列仍对齐且保持滚动位置。整体 review 通过。

## 发布或完成

2026-12-13 完成本地升级包 `artifacts/PocketHelm-2.0.3.apk`，版本 50，SHA-256 为 `d9b96614898e129c30ccc8057f686908828895397eee1a10a9e7cc751a7e5aca`。apksigner 和 aapt 校验通过，与 2.0.2 的应用 ID com.gmch.codexremote 和签名证书 SHA-256 `54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5` 一致，无 debuggable。本地交付阶段未覆盖安装用户正式版。

### 商店更新

2026-12-13 04:30（北京时间），原商店条目已从 2.0.2（49）更新到 2.0.3（50）。按用户要求，发布阶段没有运行真机测试。上文真机结果来自开发阶段的独立预览包。直接上传已记录的正式 APK，未重新构建。发布回执为 published，更新说明一致，公开 v1、v2 索引及签名均已核验，推荐版本为 2.0.3。完整下载的 [商店 APK](https://store.901200.xyz/fdroid/repo/com.gmch.codexremote_50.apk) 与上传文件逐字节相同，签名、应用 ID 和版本号均匹配。证据保存在仓库外 `~/.local/state/pockethelm/release-2.0.3/`。未提交或推送源码。
