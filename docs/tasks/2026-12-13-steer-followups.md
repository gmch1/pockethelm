# Codex 执行中直接补充与排队

状态：已发布

## 需求与验收

- Codex 执行中，右侧发送箭头把文字、图片或图文送入当前轮次。保留独立的排队和停止入口。空闲时仍发送新任务，DeepSeek 的本地排队不变。
- 立即发送必须绑定点击时所见的会话和轮次。尚未取得轮次、正在停止、断线和结果待确认时防误发。旧轮次结束或服务器拒绝时保留草稿，不能自动改投其他轮次、排队或中断。
- 沿用已有消息 ID、附件上传、回执及重连处理。本次在上一任务的未提交工作区继续。用户后续授权将 2.0.2 更新至原商店条目。

## 实现与验证

- [官方跟进说明](https://learn.chatgpt.com/docs/prompting#steering-and-queuing)区分 Steer 与 Queue，未说明移动版各版本按钮位置。
- 本机 codex-cli 0.177.1 通过 `codex app-server generate-json-schema --experimental` 核对请求。独立临时 HOME、CODEX_HOME 和仅监听回环地址的模拟 Responses 服务中，真实 App Server 确认活动轮次接受图文 turn/steer，返回相同 turnId，过期轮次遭拒。thread/queue/start 在活跃回合被拒绝。复用相同 clientUserMessageId 调用 turn/steer 后原队列条目仍在，不能用这种方式模拟原子转换。

- 使用分支 `fix/list-refresh-and-image-preview`，基线 `ea3312b3d09915c9fc68a152c492648db325a7c3`。包含上两次未提交的列表刷新与图片预览、发送接线、版本标识、测试、README 和任务文档。对 `git ls-files --cached --others --exclude-standard -z -- android scripts` 结果按字节排序，逐项计算路径、NUL、文件内容、NUL 的 SHA-256。含新增文件共 141 项，快照 `229d1c7e0800512e13b92adc2df25cc8c826daf73f3d28c33ffc76bca9331e83`。
- `CodexChat.kt` 和 `TaskEditor.kt` 在运行且输入非空时把发送分为“排队”和右侧的“↑ 立即发送”。无内容时保留独立停止，DeepSeek 沿用原路径。已排队内容不自动重发。服务端无原子提升接口，删除后重发在断线时可能丢消息，先重发又可能重复执行。
- `RemoteViewModel.kt` 和 `CodexDispatch.kt` 在准备、上传和发出前核对会话、轮次与停止状态。`CodexEngineClient.kt` 校验 expectedTurnId 与返回 turnId，支持文字、纯图和图文。只在成功时给出“已插入”，拒绝保留输入，回执不一致进入待确认流程。
- 在 android 目录使用仓库外签名配置执行 `./gradlew --offline --max-workers=2 -PpockethelmPreview=true -PpockethelmTestBuildType=release :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease :app:assembleReleaseAndroidTest`。正式包名使用 `-PpockethelmPreview=false`，省略 instrumentation 构建。首次编译发现局部变量声明顺序问题，修正后重跑。
- 证据在仓库外 `~/.local/state/pockethelm/steer-followups/`。真实 App Server 验证使用隔离的临时配置、模拟响应，结束时中断本次回合、关闭独立进程并删除临时目录，没有连接付费模型。没有验证模型何时采纳补充内容。

- 最终 JVM 通过 173 项，失败 0，跳过 1 项缺真实 SSH fixture 的 SshIntegrationTest。预览包和正式包 Lint 均 0 错误，分别有 13 和 12 项警告。首次正式包构建进程在 assembleRelease 后收到终止信号，重跑全命令通过。报告见 `s2-build.log` 和 `upgrade-build.log`。
- 小米 129，Android 13，独立预览包 `com.gmch.codexremote.preview` 2.0.2-preview.1（49）。管理员统一入口重装、验证相机及后台与包间启动权限。用 `scripts/android/device_test.py` 的 Device.setup 和 Device.test 分组执行。核对 `s2-{1,2,3,4,5,6,8}.txt` 的成功码与报告，53 通过、0 失败、0 跳过。含图片预览 2、附件与输入控制 7、发送链路 16、回执与阅读 14、界面 6、DeepSeek 3、会话恢复 5。测试结束卸载预览和测试 APK，保留原应用、数据和授权。
- 预览包 SHA-256 为 `13c27afa8f20547d4f79e796c6323fccf085ea5b1e00589df12ce5b46dc2c1d1`，测试 APK SHA-256 为 `c6f1723f89b130c06fd14b2073a113e287bbc49bd67d06f681585297cb434e71`。

## Review

### R1 发送入口一直选择排队

已关闭。原来 `CodexChat.kt` 只调用无参 send，运行中恒走队列。新界面对两个按钮分别绑定发送意图。真机用受控 RPC 验证右侧按钮仅发一次 turn/steer，携带原轮次和消息 ID，队列与停止独立。见 `s2-steer.png`、`s2-3.txt`。

### R2 上传或恢复期间发生换轮

已关闭。点击与最终写入之间可能切换任务，现有的会话检查不足以识别同一会话换轮。增加活动轮次和停止状态复核，服务端接收时再按 expectedTurnId 检查。受控测试覆盖恢复期间换轮、图文被服务端拒绝后保留内容、回执不匹配和禁用自动回退。

### R3 正式包首次预览像素断言失败

已关闭。`MessagePhotosDeviceTest.shot` 在无障碍节点出现后立刻截图，无法保证窗口动画已结束。首轮 4 项 UI 测试中 3 项通过，第二张图片的蓝色通道实测 148，预期 135，超出容差 10。测试改为最多等待两秒，在同一坐标连续两帧像素一致后再核对全部 RGB 分量，容差不变。仅重建测试 APK。正式包 UI 复验 4/4 通过，产品 APK 哈希不变。

### R4 合并运行时恢复测试超时

已复验。首次把发送和阻塞历史读取的恢复用例放在同一 instrumentation 进程执行，16 项通过，1 项等待 UI 超时。没有改动断言或产品。按预览版分组策略分别执行完整恢复类和完整发送类，恢复 5/5、发送 16/16 通过。未定位首次超时的确切原因。

## 发布或完成

整体 review 通过。2026-12-13 生成本地升级包 `artifacts/PocketHelm-2.0.2.apk`（49），SHA-256 为 `a7292591e75777b8898d6b9eee418e43dd83f1922b278cd29abdf67503c3eb40`。apksigner 和 aapt 核对为非 debuggable，包名 `com.gmch.codexremote`，签名证书 SHA-256 与已发布 2.0.0 一致，为 `54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5`。初次交付为本地 APK，未提交或推送。

### 正式版验证

- 2026-12-13 在 129 小米 Android 13 测试机上，从与商店哈希一致的 2.0.0（47）原地升级到 2.0.2（49）。保留原应用数据，升级与测试前后加密配置文件哈希一致，正式安装包 SHA-256 与待上传文件相同。安装后自动配置并核对相机、后台启动和应用间启动权限，最后移除测试包及测试截图，保留正式应用和授权基线。
- 正式包使用首次交付的原件。`./gradlew --offline --max-workers=2 -PpockethelmPreview=false -PpockethelmTestBuildType=release :app:assembleReleaseAndroidTest` 仅构建配套测试 APK。首轮测试 APK SHA-256 为 `f9a5d362f6c94b04be57a25f770d9512bbe6f1d68fe98c6bf86584f325390d0b`。R3 只修改 MessagePhotosDeviceTest.kt，复验快照同口径 141 份文件，SHA-256 为 `9b6a67a3944a1840b63a168e7cd0195e4f849d36fab8675cb3a61a15fbddffa4`，测试 APK 为 `1dff9997eb632561c30a1ed203f7682db20faf79d705a5a49dcb3e74e0a60179`。
- 经管理员统一入口和项目 Device.test 分组执行。最终 36 项通过，0 失败，0 跳过。实际配对只读验证 Codex 重连和 DeepSeek 会话列表 2 项，刷新、图片与输入区 4 项，恢复 5 项，发送 16 项，回执与队列等 9 项。没有向付费模型发消息。私有证据目录 `~/.local/state/pockethelm/release-2.0.2/`，含 verified-local.json、paired-read.txt、release-ui.txt、release-send.txt、release-recovery.txt、release-data.txt 及两份初次失败报告。

### 商店发布

2026-12-13 04:15（北京时间）原条目发布 PocketHelm 2.0.2（49）。回执状态为 published，版本说明一致。商店推荐版本、公开 v1 和 v2 索引均确认版本 49。按上一次仓库证书验证 v1 旧格式签名和清单摘要、v2 签名入口及索引 SHA-256。完整下载的 [正式 APK](https://store.901200.xyz/fdroid/repo/com.gmch.codexremote_49.apk) 与已测文件逐字节一致，再次通过签名校验。证据见同目录 upload.json、store-verified.json、index-v1.jar、entry.jar、index-v2.json 和 download.apk。此次未提交或推送源码。
