# 会话刷新反馈与图片消息预览

状态：已发布

## 需求与验收

- 修复截图所示的下拉刷新图标残留。Codex、DeepSeek 的下拉和菜单刷新均跟踪真实列表请求。成功有短暂反馈，失败、取消、断线后指示器复位，不影响自动同步及原有列表位置。
- Codex 输入区、发送中、排队与历史使用可点击的图片缩略图。支持多图、纯图、图文、移除、预览、缺图降级。保留原有发送和回执语义。禁止把路径、编码图像或原图写入展示缓存。
- 以已发布 2.0.0 后的 ea3312b3 为基线，从 main 创建分支 fix/list-refresh-and-image-preview 后快进到该版本。真机验证使用独立预览包，另提供正式包名的本地升级 APK。未要求提交或商店发布。

- 补充验收要求。直接点按已发送缩略图，确认打开的图片内容正确。历史重新加载或发送回执替换行时，已打开的大图不能意外消失。

## 实现与验证

### 首轮实现

- `WorkspaceUi.kt` 的下拉、菜单和空列表重试共用手动刷新状态。Codex 等待当前列表恢复任务，DeepSeek 等待列表读取任务并核对连接代次和成功次数。请求中显示“刷新中…”，完成后收起指示器，显示“已刷新”或“刷新未完成”约 1.8 秒。切换引擎或断线清空手势状态。
- `TaskEditor.kt` 与 `MessagePhotos.kt` 复用缩略图和大图预览，草稿有独立移除按钮。单图按比例显示，多图按两列排列。全屏可切图、双击放大、双指缩放和拖动。定位栏用图片张数与正文摘要。
- `Protocol.kt`、`CodexDispatch.kt`、引擎投影和阅读缓存保留有序图片标识与正文。沿用原生消息 ID 和已有回执核对。内存缓存上限 24 MiB，按环境隔离，读取和解码各限制两路。仅支持符合本应用命名规则的临时 JPEG，文件元数据、实际长度与解码尺寸均有限制。外部路径和 URL 不发起读取。临时文件已清理时无法恢复原图。DeepSeek 本次只改列表。
- 分支基线 `ea3312b3d09915c9fc68a152c492648db325a7c3`。未提交变更在 Android 客户端、测试、预览版本标识、README 和本任务文档。按 `git ls-files --cached --others --exclude-standard -z -- android scripts` 的路径字节排序，逐项拼接路径、NUL、文件内容、NUL。共 141 项，含新增源码和测试，SHA-256 为 `c1bcb5130a8546d276f975039603cc150e3e496be4ce28753bed7b967d8cb031`。

### 首轮验证

- 在 `android/` 使用本地签名配置运行 `./gradlew --offline --max-workers=2 -PpockethelmPreview=true -PpockethelmTestBuildType=release :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease :app:assembleReleaseAndroidTest`。JVM 通过 171 项，失败 0，未提供 SSH fixture 跳过 `SshIntegrationTest` 1 项。Lint 0 错误、13 警告。构建证据在仓库外 `~/.local/state/pockethelm/refresh-images/`。
- Android 13 测试机 129，独立预览包 `com.gmch.codexremote.preview`，版本 2.0.1-preview.1（47）。使用管理员统一入口安装应用和测试包，验证相机、后台启动及包间启动规则，复用 `scripts/android/device_test.py` 的 Device.setup 和 Device.test 分组执行。
- 用合成图片与隔离的模拟服务验证发送，真实 Codex App Server 用自建临时文件单独验证元数据和读取接口，核对字节后删除。没有调用付费模型，未验证真实模型回复。缩放手势未做像素级自动断言。
- 真机最终 47 项通过，0 失败、0 跳过。按报告和逐项成功码核对。首轮 `final-2.txt` 至 `final-7.txt` 覆盖附件处理与输入控制 7、Codex 刷新与发送 13、回执与 Markdown 14、阅读与列表 6、DeepSeek 刷新与会话切换 3、系统选图及移除 1。补测 `verify-0.txt` 和 `verify-1.txt` 覆盖下拉、菜单、断线 1 和图片预览及重试 2。首轮新加的定位栏断言在单条短对话中超时，见 R3。补测只改测试源码，应用 APK 字节一致。
- 私有证据包括 `before-refresh.png` 和 `verify-{after-refresh,draft-images,sent-images,queued-images}.png`。合成列表在旧版本下拉后箭头停在首行。改动后加载时阻止重复触发，快速返回和失败均收起，成功显示绿色反馈再恢复计数，菜单刷新中断线清空状态。选两张图、切换预览、发送、历史替换后再次预览、移除、纯图排队与缺图重试均通过。
- 独立 APK 位于已忽略的 `artifacts/PocketHelm-2.0.1-preview.1.apk`，SHA-256 为 `dccbd97d1e00a717275597305541e31bcddfc09e8fdd8521d8e61fa88420594c`。首轮和补测的 instrumentation APK SHA-256 分别为 `e9db2a04a955219975ac4f3455062fe6300e2a00d61e9db9178811fb16064249`、`96437a8e4675ac3d50b195468f4056e71cc272823e99ee20d8026641c6e7af3a`。apksigner 验证签名通过，证书 SHA-256 为 `54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5`，aapt 核对无 debuggable。
- 已卸载本次预览和测试包，确认正式包仍在，保留正式版数据和授权。已清理测试媒体、基线构建副本和临时文件，没有新建模型会话。

## Review

### R1 下拉图标等待无关状态

已关闭。`WorkspaceUi.kt` 先前绑定全局 busy，正常刷新不切换该值，快速完成也会残留箭头。手动刷新改为等待实际读取任务，并在结束时收起。通过双引擎列表测试、独立 ViewModel 成败测试、断线与重复下拉验证。

### R2 消息确认后丢失图片信息

已关闭。`Protocol.kt` 和队列投影曾将附件压成占位文本，导致本地消息换成历史后无法预览。结构化保留图片标识与正文，回填与缓存往返均验证。任意路径、外链、符号链接、超限和长度不符的测试未读取或未展示相应图片。缺图重试与预览复用内存测试通过。

### R3 定位栏测试条件不符

已关闭。`MessagePhotosDeviceTest.kt` 首轮在单条短对话中等待默认隐藏的定位栏。改在两条队列消息上断言张数，单条图文直接核对正文和大图。补测通过。

### R4 已发送图片的触摸入口与回执替换

- 2.0.0 只有图片文字标签。首轮独立预览包可打开缩略图，但预览状态附在列表项上，原生回执替换排队消息或列表回收气泡时可能关掉预览。首轮测试使用无障碍点击，没有核对真实触摸命中和大图内容。
- `MessagePhotos.kt` 给聊天缩略图加放大标识，整张图都可点。`WorkspaceUi.kt` 让时间线持有当前预览，保留打开时的图片组和选中位置，加载器随会话和环境切换。编辑区独立管理草稿预览。
- 只读核对本会话中用户提供的截图对应历史条目。服务端保留了 localImage 引用，文件仍在。测试使用合成 JPEG，不复制真实图片到测试机。2.0.0 已缓存的纯文本需联网同步一次。已被清理且内存未命中的文件无法查看。
- `MessagePhotosDeviceTest.kt` 从缩略图边界计算触点，注入触摸按下和抬起，核对大图指定区域颜色。点第二张、切回第一张、排队消息确认时保持大图、关闭后从历史重新打开都通过。发送测试使用模拟服务，未调用真实模型。
- Android 13 设备 129 分组复测通过 43 项，0 失败、0 跳过。报告在同一私有目录 `click-{1,2,3,4,5,7}.txt`。预览包和测试包的 SHA-256 分别为 `92ba0597b57668338d9a9aebd419e8581b6e7e29f0b4ae12743bceafed36bba3` 和 `b25a7a7a858b5e117a74198fe926a864540fd41edfd10b1d41928d7ab0afcf48`，对应 141 项源码快照 `1db00c8ccd42dd6edd9d29726b27db783efbd66c389c4439e89f8034fb70e59f`。
- 此后只调整预览对话框 Composable 命名和测试注释。最终同口径 141 项源码快照为 `85147fafd0edaf2221f64a9f4af86bcd1d9428409d1d3e3ed781291696db3198`。

- 已关闭。最终预览包重复执行两项图片测试，2 项通过，见 `tap-1.txt`、`tap-sent-images.png`、`tap-sent-fullscreen.png`、`tap-sent-first.png`、`tap-confirmed-fullscreen.png`。卸载本轮预览和测试包，确认正式版仍在。保留授权基线。

整体结论为 review 通过。

## 发布或完成

2026-12-13 首轮完成。独立预览 APK 与签名测试目标经 cmp 核对一致，首次使用需单独配对。首轮未修改正式版版本号，未发布、提交或推送。

### 2026-12-13 补充交付

- 预览包沿用首轮 Gradle 命令。正式包将 `-PpockethelmPreview` 设为 false，执行相同 JVM、Lint 和 assembleRelease 任务。JVM 171 通过，0 失败，缺 SSH fixture 跳过 1。预览与正式包 Lint 均 0 错误，分别有 13 和 12 项警告。日志为 `tap-build.log`、`upgrade-build.log`。
- `artifacts/PocketHelm-2.0.1-preview.2.apk`（48）SHA-256 为 `c0155f044d8c46cf2e175baaa856f44a783512f95e804825b5ad7c2ab3ddb8c3`。测试包 SHA-256 为 `6ead90fb7d4c132af3241d326e9b0acad183120dc5496df88e9a8968c50d1906`。
- `artifacts/PocketHelm-2.0.1.apk`（48）SHA-256 为 `fc3615b943fa79f8f50dc4faf3ba4226375d5bc657af466f238ef59d7628bdc9`。apksigner 验证签名，aapt 检查无 debuggable。与已发布 2.0.0（47）包名 `com.gmch.codexremote`、证书 SHA-256 均相同。真机只使用独立预览包，没有覆盖已配对设备的正式版。未上传商店、提交或推送。

### 随 2.0.2 发布

2026-12-13 刷新反馈与图片预览随 2.0.2（49）更新到原商店条目，未单独发布 2.0.1。正式包验证、图片测试取色时机修正及公开下载校验见[发布记录](2026-12-13-steer-followups.md)。
