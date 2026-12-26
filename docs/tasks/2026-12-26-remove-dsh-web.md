# 移除内嵌 DSH 网页

状态：已完成，未发布

## 需求与验收

仅保留 Codex 内置入口，移除 WebView、专用 SSH 通道、自动注册与网页桥接脚本。旧用户选择 DSH 时能回到 Codex，保留连接、草稿与媒体功能。独立 DSH 与腾讯云转发不变。

## 实现与验证

- 从 main 创建 refactor/remove-dsh-web 并快进到已发布的 2.0.15（7b1db7fb），保留最新媒体功能。未提交工作区 android、scripts 和 server 仍在使用的文件清单 SHA-256 为 3b2e58c3bda402f32a51f535f07686c5bfcb2ea399d31084ab2a73cc7d300718。私有证据在 ~/.local/state/pockethelm/remove-dsh/ 的 snapshot、build.log、device.txt 和 ui.log。
- Android 仅注册 Codex。保留通用引擎接口，单一引擎时列表使用静态标题。移除 WebView 页面、兼容脚本、代理、SSH 网页端点、AndroidX WebKit 和 127.0.0.1 明文网络例外。旧选择由注册表回退，未删除旧本地数据或迁移网页草稿。移除专用网页安装脚本，重新部署或配对时不再根据残留 web-entry 自动注册该路由，保留显式配置的其他端点。历史 ACP 工具与线上部署不变。
- 离线预览 assembleRelease、assembleReleaseAndroidTest、testReleaseUnitTest、lintRelease 通过。JVM 199 通过，1 项独立 SSH 用例跳过。Lint 0 错误、21 警告、1 提示。安装器 4、分发器 3、配对 13 项测试通过。python3 scripts/host/install.py --check、源码归档与 git diff --check 通过。
- 预览 com.gmch.codexremote.preview APK SHA-256 596ef19904b9bde0f081a322cfe070251f223d50085ae463d9c41aaf97a88569，测试 APK b3bcfbbf982b5b4647469f65e56776d48c0740603f266ff2514cf8f07a4e5205。检查 DEX 确认不存在旧 DSH 类、专用命令和 WebViewCompat，保留 MediaLink 和 Codex 常驻入口。

## Review

### R1 共用 SSH 连接

首轮编译发现移除 DSH 网页字段时误删了通用 channel 引用，已恢复。复核最终 SshTransport 仅去掉网页会话、存活检查和对应连接分支，构建通过。关闭。

### R2 旧用户入口和主机路由

模拟上次选择 dsh 的安装，验证启动直接显示 Codex，没有 DeepSeek 与旧版切换。两个部署入口均增加残留脚本不自动注册的回归测试。下一次重生成转发配置后，依赖自动注册的旧 App 无法再通过该入口打开网页。关闭。


## 发布或完成

129 Android 13 隔离重装后真机 19/19 通过，覆盖旧选择回退、引擎注册边界、配对、会话列表、图片预览、缓存及后台恢复。已卸载预览和测试包，复查正式包权限。代码随本记录提交至 `refactor/remove-dsh-web` 分支。未上架，未改动运行中的服务。
