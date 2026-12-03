# 长会话回执残留与 Markdown 回复展示

状态：已提交并发布 0.4.36/46；代码提交 4b51134c，分支 fix/receipt-and-markdown，未 push。

## 需求与验收

- 用户截图中任务已完成，原用户消息仍以“已接收”气泡挂在回答之后；回复的加粗、行内代码、列表标记也直接显示为源码。
- 修复回执对账和展示位置，同时支持常用 Markdown。不能凭相同文本、回合完成或单纯 ACK 推断未知发送已落地，不能自动重发模型请求。
- 本次基于已发布 0.4.35 源码 4a8cd3d2 建立 fix/receipt-and-markdown；main 尚未合并该发行基线。用户现已授权提交并发布商店，沿用不 push 的约束。

## 排查证据与实现

- 只读查询了用户截图对应的原生会话，目标用户消息有 clientId，查询时距最新条目 196 条（80 条分页的第 3 页）。未保存会话正文、未调用模型。证据位于 `~/.local/state/pockethelm/receipt-markdown/native-window.json`、native-shapes.json。
- 当前 App 只用可见 history/queue 的 clientId 对账，且只有 FAILED 记录固定在发送位置，其余本地气泡追加在时间线末尾。正式消息在窗口之外或事件缺少关联字段时，存在残留/错位路径。未取得原手机的完整事件日志，不声称已证明现场唯一时序，也不据截图认定发生重复发送。
- 非排队本地记录保留提交时的前置条目 ID，后续回答不会把它挤到最底部。DeepSeek 的本地发送也记录该锚点，仍按其原生回执语义处理。
- Codex 完成/历史恢复时异步查找精确 clientId：有回合提示时先查该回合开头，再最多回查 4 页全局历史（每页 100 条），总预算 20 秒。提示回合 ID 本身不是证据，仍必须匹配 userMessage 的 clientId；不匹配文本、不写入、不发送、不无限扫描。
- 查得原生用户消息后，本地回执转换为经过确认的原生消息展示，保留用户问题且去掉“已接收”回执样式；按服务端相邻 ID 与本地锚点安排位置。正式历史页到达后去重移除临时展示副本。未查到/读取失败时保留原状态和待确认保护。
- 导航/环境/连接切换取消或丢弃旧查找结果；后台暂停，回前台可继续核对。迟到的正式用户消息按已知锚点合并；缺失 clientId 的完成事件/历史快照不会覆盖同一原生 ID 已知的关联字段。
- 回复/计划使用原生 Compose Markdown 渲染：标题、粗斜体、列表、引用、行内代码、代码块、链接、表格和删除线。图片仅显示替代文本与地址，不自动联网；HTML 按文字显示，不使用 WebView/执行脚本；链接仅允许用户点击 http/https。保留原有 24,000 字符正文上限及展开完整原文入口。
- 采用 commonmark-java 0.32.0 的语法树解析，后台解析避免阻塞输入；超大表格/大量块退回可读原文，避免丢内容。[官方版本说明](https://github.com/commonmark/commonmark-java/blob/main/CHANGELOG.md)记录了该版本 Android 最低 API 24，与本项目 minSdk 26 相容。

## 验证

- 已新增精确 ID 查找、跨窗口/上限/同文不同 ID、元数据保留、锚点顺序、正式页去重及 Markdown 样式/代码/链接安全测试。
- 真机补充：回合结束后查到窗口外原消息、未知结果只凭精确 ID 解除、读取失败保留保护、切换会话丢弃迟到结果、完成事件缺字段、截图风格回复排版与顺序。
- 初轮新真机类因一个 runBlocking 测试推断出非 void 返回类型而未加载，已改为显式 Unit；该次只证明既有 22 项回归通过，不计入新增功能验收。最终 JVM **157 项，156 通过、1 专用 SSH 夹具跳过、0 失败/错误**；新增 6 项首轮通过后补充后台暂停、代码块/表格和本地保存失败重试，最终相关真机回归 **44/44 通过**，无失败/跳过（含新增 9 项、既有发送/阅读/恢复及 DeepSeek 回归）。不相加重复计数。
- 原生只读核验确认按目标 turnId 升序取前 100 条就能找到精确的用户 clientId，证据 native-turn-lookup.json；没有创建会话或调用模型。
- 源码快照：`f719f54e39447e2c347bc2a32cf6f7eb0727fd9a26a0acf6b481152df72827ef`（android/、scripts/ 跟踪及未忽略新增文件，按 path + NUL + bytes + NUL 排序，清单见 verified.json）。
- 最终 APK：`9b553dd96041c173a5fba6e177bf4615a012ba9c293301aadad8c9921a768b72`，与 129 安装包一致，仍为未发布测试基线 0.4.35/45，不是商店现有包。
- 证据：build-last.log、build-package.log、device-final.txt、ui.png、blocks-ui.png、ui-evidence.tar、verified.json。已目检气泡顺序及粗体/列表/行内代码/代码块/表格截图。测试包、设备截图缓存已清理，正常 App 数据、权限基线保留。

## Review

自查通过：
- 回执核对只信任服务端 userMessage 的精确 clientId，工具/助手 ID 及相同文本都不算证据。优先按回合查找，最多另回查 4 页，合计预算 20 秒；读取失败保留原状态，不重发。
- 查得消息保留原生 ID 和内容作为当前窗口的展示副本，已有正式页会去重；按服务端相邻 ID 优先确定位置，未知记录继续保留明确状态。确认后的展示缓存可被上限淘汰，不丢未确认请求。
- 本地持久化对账必须先成功，才标记展示副本为已确认；保存失败仍可重试。缺 clientId 的事件/快照仅继承同类型用户消息已知身份，不能继承工具身份。
- 导航、连接、后台暂停保护有效；后台到来的完成事件不会启动新读取。Markdown 不自动加载图片，不执行 HTML/脚本，链接限制为 http/https，超大结构降级原文。
- 此次未改模型发送/队列协议、服务端消息内容或用户业务项目文件。

## 发布或完成

实现阶段未提交和发布，最终发行情况见下文。模型调用为 0；原生诊断只读。


## 0.4.36/46 发行复验

- 与上轮已通过 JVM 157 项（156 通过、1 专用 SSH 夹具跳过）及真机 44/44 的功能源码一致，仅顺延发行版本。
- 实际发行包重跑 ReceiptMarkdownDeviceTest、RemoteSendRealtimeTest、ReadingUiDeviceTest，**25/25 通过**，无失败或跳过；无真实模型请求。
- 版本 0.4.36 / versionCode 46，包名 com.gmch.codexremote，不可调试，签名沿用 54c2508d…；APK SHA-256：`3e10790fa20b919081cfda9757358c1c84fb3d0eaecc604c90c6a6eed7f51507`，与 129 安装包一致。
- 完整 android/、scripts/ 源文件快照：`85b189538dbb8f05d762aeef415af541d8a8c898e01e7f390087c84cd92a1129`，按跟踪及未忽略新增文件的 path + NUL + bytes + NUL 排序，清单见 verified-local.json。
- 发行证据：`~/.local/state/pockethelm/release-0.4.36/`。测试包及本次截图缓存已清理，正常 App 数据和权限基线保留。复审通过，可发布；仅本地提交，不 push、不合并 main。


## 商店发布记录

- 代码提交 `4b51134c`，提交前已核对暂存源码与已测发行构建一致。
- **0.4.36 / versionCode 46 已发布商店**。上传 API 返回 published，公开 HTTPS 索引版本、包名、签名校验通过；完整下载 `com.gmch.codexremote_46.apk` 与本地实测包及 129 安装包一致。
- APK SHA-256：`3e10790fa20b919081cfda9757358c1c84fb3d0eaecc604c90c6a6eed7f51507`。
- 证据：`~/.local/state/pockethelm/release-0.4.36/`（build.log、device.txt、verified-local.json、source-commit.json、upload.json、index-v1.jar、download.apk、store-verified.json、ui-evidence.tar）。
- 沿用用户不 push 要求，仅本地提交，未推送、未合并 main。测试包和本次截图缓存已清理，正常数据和权限基线保留。
