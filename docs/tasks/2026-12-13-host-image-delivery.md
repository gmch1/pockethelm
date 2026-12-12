# 开发机图片交付与 129 真机回归

状态：本轮实现和验证完成，未发布

## 需求与验收

- 处理「该图片不在当前可预览的目录」。区分工具内部观察和明确交付的内容，避免依赖易被清理的临时路径。既有项目、受控导出目录与原生生成图保持可预览。
- 新架构只有在图片已保存且可读后才可发出就绪引用，临时源删除、同名覆盖及重启不能改变交付内容。明确失败，不能放开任意目录读取。
- 用户已授权 129 真机调试。使用独立预览包与隔离会话，验证缩略图、实际触摸全屏、关闭和重开。保留正式版与配对状态。本轮不发布商店。

## 实现与验证

- 在 `e4e1f33e` 上实现 Go 图片存储和本机导出器。使用标准输入显式接收图片，验证后按 SHA-256 命名发布并读回。接入源码导出和 CI。已有客户端可从共享截图目录读取。常驻服务私有会话绑定和 RPC 仍在设计阶段，见[图片交付边界](../design/pockethelm-server/README.md#7-图片交付必须验证内容)。
- Android 将工具观察与交付区分开，原生路径与 Markdown 网址分别解析。未能导出的生成图提供操作提示。只有已验证的共享导出内容才使用按会话和摘要复用的缓存。原项目文件仍按文件版本取图。
- 在 server 目录执行 `go vet ./...`、`go test -race ./...` 和 `go mod tidy -diff` 通过。验证源文件清理和同名替换、关闭重开、独立目录、校验失败、重复及并发导出。执行 `python3 scripts/export_source.py` 生成 176 文件的源码包，包含服务模块。
- 开发机实际执行 `go -C server run ./cmd/pockethelm-image` 导出原型图，用编译出的 WebSocketTunnel 连接实际 Codex App Server 的 proxy，逐级检查元数据，读取图片及离线原型压缩包，对比字节通过。无真实提示词请求。
- 预览包构建前将 `docs/design/pockethelm-server/preview.png` 临时复制为 `android/app/src/androidTest/assets/pockethelm-preview-fixture.png`。核对测试 APK 内文件与 App Server 读回的导出图一致，SHA-256 为 `0fae2f7d7599b1149567525c9869118588ab951021e26a77c93e73c3ab2d192b`。测试后移除临时副本。未提供该文件时用例自行生成测试图。
- 运行 `./gradlew --offline --max-workers=2 -PpockethelmPreview=true -PpockethelmTestBuildType=release :app:assembleRelease :app:assembleReleaseAndroidTest`，相同参数运行 `:app:testReleaseUnitTest :app:lintRelease`。216 项 JVM 用例，215 通过、0 失败，独立 SSH 集成测试缺夹具跳过。Lint 0 错误、13 警告。
- 129 小米 Android 13，独立预览包 com.gmch.codexremote.preview。先读取无人值守手册，通过管理员入口发现设备，用 scripts/android/device_test.py --preview --install 运行 MessagePhotosDeviceTest 与[单发送按钮相关用例](2026-12-13-single-send.md)。最终 7 项通过，0 失败，0 跳过。相机、后台启动、包间启动权限均执行预配置和复核。清理独立预览包、测试包和临时文件。正式应用版本号仍为 49，未卸载或清除正式应用，复核授权基线。
- 真机用隔离偏好和模拟 RPC 验证正式 Compose 页面、缩略图、点按、全屏和关闭后重开。核对图片读入后模拟原件移除仍能打开已验证缓存，以及队列图片失败重试、消息确认时保留大图。私有证据目录 `~/.local/state/pockethelm/preview-delivery/`，包括 last-build.log、recheck.log、instrument-last.txt、single-socket.log 和 screenshots/。未将真机截图写入仓库。未跑手机直连正式引擎的全链路测试。
- 本次两项任务合并验证。android、scripts、server 共 171 个文件，按相对路径字节排序，逐个拼接路径、NUL、内容、NUL，源码 SHA-256 为 `bf1bbfeb244aaebec761109a12729a2e8819e6a30169a792b2675e8a9391ad3f`，另加前述测试图片。release 预览 APK 为 2.0.6-preview.1（53），非调试，SHA-256 为 `36f0941f313489164f6e05cffcf92e9b81dbe4a89af80d7633c46df237341bdc`，配套测试 APK 为 `aacfe2946ea175ee1c837b7e7cff79a56446702d41f4d36bec82689885899693`。两包签名验证通过。

## Review

### R1 · 工具查看临时文件时出现交付失败

- WorkspaceUi 与处理分组过去将所有 imageView 当作输出。无法解析的内部观察现在进入工具过程，不发文件 RPC。保留明确交付项的失败提示。真实来源未知时无法找回已删除的原图。JVM 和 129 隔离用例通过，关闭。

### R2 · 回看时内容不一致

- 原生路径包含特殊字符时曾按 URI 解码。改为区分原生路径和链接。共享导出使用摘要校验，失败不缓存。源文件清理不影响已生成的副本，若副本和缓存同时丢失则仍需重新导出。Go、JVM 和真机复核通过，关闭。

### R3 · 待发图片被折叠面板挡住

- 首次旧队列用例超时。现场核实半高面板只显示第一张，调整为按内容展开。随后退出面板时用例可能抓到即将消失的同名缩略图，增加等待正文窗口重新可用的条件。最终队列用例通过，关闭。

## 发布或完成

2026-12-13 本轮完成。仅开发分支，未部署常驻服务或更新商店。继续使用旧服务时需在清理临时文件前主动导出交付图。
