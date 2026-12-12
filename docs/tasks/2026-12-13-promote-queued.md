# Codex 已排队消息改为立即发送

状态：已完成

## 需求与验收

- 参考用户指定的 projects/analysic 静态分析流程，核对 Android ChatGPT 已排队消息的实际入口，补上单条消息的操作，保留单独的排队与立即发送。
- 限定到原环境、会话和活动回合。队列只认领一次，不占用或清空输入框草稿，原始图文可用，回执不明时保留待核对记录，禁止盲目重发。跳过真机测试，不发布商店。

## 实现与验证

- 相邻 analysic 仓库的 `apps/chatgpt-android/REPORT.md` 记录 Android 1.2026.202 的静态调用链。使用已安装的四个 APK 取样，未运行 App。该版本在待处理消息的横向三点菜单里提供“改为引导”，由客户端按 ID 认领排队项后调用 turn/steer。结论仅适用于该样本。
- PocketHelm 仍使用服务端队列。CodexChat 对当前有活动回合且可提交的消息接入“⋯ → 立即发送”。RemoteViewModel 重新读取原生队列输入和活动回合，提交前持久化独立待核对记录，不读取或清空编辑器草稿。QueuedSteer 先按队列 ID 请求删除，确认 deleted 为 true 才提交带 expectedTurnId 的 turn/steer。使用新消息 ID 以免原队列快照误确认新操作。
- 用 codex-cli 0.177.1 的真实 App Server 和临时目录中的本地模拟 Responses 服务运行 `promote.py`。首次删除成功，重复删除返回 false，插入后队列为空。模拟过期回合拒绝，重新入队后只有一条。结束时中断测试回合、关闭独立进程并删除临时目录。没有使用真实付费模型。

## Review

### R1 重复发送与未确认结果

已关闭。普通排队和立即发送之间存在竞态。只有服务器确认取出对应条目后才操作，明确拒绝或回合变化时尝试恢复至队尾。响应丢失则保留待核对记录，不盲目重发。测试覆盖重复认领、内容变更、回合切换、丢失删除回执、丢失插入回执以及同内容草稿保留。

### R2 适用范围

仅接管纯文字以及 PocketHelm 上传的图文、纯图，保留原始输入数组。其他附件在移除前拒绝。服务端没有原子转换接口，取出后断线或应用退出时可能需要手工核对。明确拒绝后的原队列位置无法保证。未做 Android 动态验证。

## 发布或完成

复查通过。分支 `fix/list-refresh-and-image-preview` 基线 ea3312b3，含此前未提交的 2.0.3 内容，以及本轮队列、回复图片、版本、测试和文档。按 `git ls-files --cached --others --exclude-standard -z -- android scripts` 路径字节排序，拼接路径、NUL、内容、NUL，145 个文件 SHA-256 为 `652f6a5f038581661b49b7596ac2f2d978c39a4838163135e182292d3382f965`。

在 android 目录运行 `./gradlew --offline --max-workers=2 -PpockethelmPreview=false -PpockethelmTestBuildType=release :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease :app:assembleReleaseAndroidTest`。首次编译因可空函数引用的返回类型不匹配失败，改为显式回调后通过。最终 JVM 188 项通过、0 失败、1 项 SSH fixture 跳过，包含 9 项队列转换和 3 项图片解析与读取测试。Lint 0 错误、12 警告。日志在仓库外 `~/.local/state/pockethelm/reply-images/final-build.log`。按用户要求没有运行真机测试。

2026-12-13 本地交付 `artifacts/PocketHelm-2.0.4.apk`（51），SHA-256 为 `d8a0b05d9e3336eca30405c320335f7e0a75db61b956d42c7636b3f0e474f3b5`。正式包名 com.gmch.codexremote，非 debuggable，证书 SHA-256 为 `54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5`。未发布商店、提交或推送。
