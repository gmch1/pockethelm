# 恢复 Codex 回合运行时的消息排队

状态：已发布 0.4.32/42（2026-12-02）

## 需求与验收

- 在 Codex 执行首条消息时，输入第二条并从聊天输入区发送，服务端应将其加入当前会话队列。原执行轮次仍可在输入区停止。
- 保留发送状态、待确认保护及附件处理门控。共享输入区保留 DeepSeek 本地排队入口。
- 变更在 ZCode 下线的独立提交 `e68e3c38` 之后进行。

## 实现与验证

- 0.4.31 的共享输入区在有活动回合和停止回调时，会用停止控件替换发送控件。Codex 原来的 `thread/queue/add` 路径仍存在，但输入区无法触发。
- 将发送与停止做成同一输入区内各自独立的按钮。输入区继续根据原有发送门控启用发送，投递方式仍由引擎确定。
- 用真实 Compose 输入区和脚本化 Codex RPC 验证连续两次点击发送，检查第二条进入原会话队列、当前轮次未被提前停止，并可独立点击停止。

- 使用同一回归用例测试修复前的 APK，实机上复现发送按钮不可用。修复后用同版本签名 APK 覆盖安装，129 小米 Android 13 共 14 项真机测试通过，包括连续两次 UI 发送、停止、消息时间和系统图片选择。测试用脚本化 RPC，无模型调用、无远程测试会话。
- Release 单元测试 147 通过、1 项环境依赖跳过、0 失败。`lintRelease` 0 错误。签名 Release 和 instrumentation APK 构建通过。版本 0.4.31 / 41 的测试 APK SHA-256 为 `b6bce0ccf883e9d172298213ef61010fbb378f35921a7f9a9cf36ac3352ac320`（正式应用包）。
- 验证时源码以 `e68e3c38` 为基线，Android diff SHA-256 为 `d679ba7a16b673c78f01f9823a270f622f7ff458aeeda3695a296de891d33d16`。证据保存在 `.local/codex-queue/`。系统确认页 0 次，测试包已卸载，权限基线复验通过。

## Review

- 自查通过。执行中仍调用现有发送方法，由 Codex 根据服务端回合状态选择投递方式。停止在回合 ID 可用时可独立点击。

## 发布或完成

- 2026-11-28 完成验证及本地提交。未推送、未发布。


## 2026-12-02 发行复验（0.4.32/42）

- 用户授权将 ZCode 下线和 Codex 排队修复一起提交、push 当前分支并更新商店；不合并 main。实现提交 e68e3c38、68294d11；发行元数据提交 99db5331。
- 发行包在 129 覆盖安装后最终复验 **23/23 通过**，无跳过：RemoteSendRealtimeTest、MessageTimeDeviceTest、ImagePickerUiTest、ReadingUiDeviceTest、SessionRecoveryDeviceTest、ListPullRefreshTest。包含 Compose 连续发送入队、独立停止、旧 ZCode 设置回退及 DeepSeek 切换；没有真实模型调用，不使用点数。
- 初轮 23 项中失败 1 项：删除气泡后的等待只检查旧文本消失，菜单关闭/界面重排尚未完成就断言回复可见。改为同时等待删除回调、保留消息与菜单关闭。第二轮 23 项中失败 1 项：停止控件 ACTION_CLICK 返回 false；测试驱动改为等待主线程空闲并刷新节点，仅对未接受的点击有界重新取控件，同时新增首条发送、入队、停止 RPC 各恰好一次断言。最终同套 23 项全部通过；没有修改产品运行代码或放宽业务断言。
- 版本 0.4.32 / versionCode 42，不可调试；签名沿用 54c2508d…；APK SHA-256：`94818dc5d343c99028116847c32a1c99882dd00971513f466c3a90773234c584`，已与 129 安装包校验一致。
- 最终源码快照：`e13e87c7f13e6d4ce12bc24742f63c3ec4685e9bed94d0e8efbdf2aa5640458a`，口径为 android/、scripts/ 跟踪及未忽略新增文件，按 path + NUL + bytes + NUL 排序。文件清单及证据位于 `~/.local/state/pockethelm/release-0.4.32/`，含三轮原始设备日志、build-tests-final.log、verified-local.json、UI 截图归档。
- 已有 JVM、lint 和 Python 结论沿用；本轮产品运行代码未变，仅发行元数据与上述两处测试等待修订。测试包及本次截图缓存已清理，权限基线与正常 App 数据保留。发行复审通过。


## 商店发布记录

- 发布版本 **0.4.32 / versionCode 42**，包含 ZCode 下线与 Codex 排队发送修复。发行提交 99db5331，最终测试与验证记录提交 e7bf8aee。
- 商店上传 API 返回 published，公开 HTTPS 索引版本、包名及签名校验通过；完整下载 `com.gmch.codexremote_42.apk` 与本地实测 APK、129 安装包 SHA-256 一致：`94818dc5d343c99028116847c32a1c99882dd00971513f466c3a90773234c584`。
- 证据位于 `~/.local/state/pockethelm/release-0.4.32/`：build.log、build-tests-final.log、device-verified.txt、verified-local.json、source-commit.json、upload.json、index-v1.jar、download.apk、store-verified.json；前两轮失败日志保留，不计作通过。
- 用户授权推送 chore/remove-zcode-engine，包含其已有依赖提交；不推送其他分支，不合并 main。
