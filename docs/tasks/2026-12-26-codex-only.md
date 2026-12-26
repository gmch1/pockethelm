# 仅保留远程 Codex

基线 cf6de2a4，状态为已完成。

## 需求与验收

移除其他后端入口、通用引擎注册与旧部署工具。参照 DSH-Go 9a2c6fe 的 SSH 侧栏和项目分组改进会话筛选与连接导航。保留 Codex 直连、开发机服务、SSH 信任校验和现有数据。旧选择应自动忽略。不改动独立部署或线上服务。

## 实现与验证

- MainActivity 和 AppViewModel 直接持有 Codex 的 RemoteViewModel 引用。移除引擎注册、选择器、通用会话 UI、通用会话控制器及其独立存储。保留 Codex 协议使用的请求和回执类型、会话来源与分页校验、连接身份和本地加密数据。
- 删除 scripts/dsh 与相应 CI 任务。SSH 分发脚本仅生成 Codex 与启用的 PocketHelm 后台服务入口，旧的额外注册不再读取。仓库外运行的服务、已有脚本和数据未变。README 与 SECURITY 更新说明，新分发规则需下次部署脚本才在线生效。
- SessionSections 统一首页和侧栏的状态筛选、未读计数以及按项目折叠。相同项目名显示完整路径。待处理筛选包含队列阻塞。侧栏显示主机与连接状态，可进入连接页。连接页集中展示 SSH 方式、后台服务、根目录和重连操作。移除不再生效的状态小伙伴开关。
- 基线 cf6de2a4，含增删的当前源码清单见 ~/.local/state/pockethelm/ux-review/codex-only-files，SHA-256 为 75cf7144513ff589e2a98c6aca7079f69cbc3a492f5150c7e57c1d83a7573c51。预览包 com.gmch.codexremote.preview，2.0.17-preview.1（64），artifacts/PocketHelm-codex-preview.apk，SHA-256 为 f3d247dbcccb610d88fe7ce513d9f0de9e39af5d8173c75d5af9cbd7d581e305，证书摘要 54c2508d89048ef721e3d67d0a192397f103886a9f40e65ba31d696c2e2fbab5。
- Gradle 运行 testReleaseUnitTest、assembleRelease、assembleReleaseAndroidTest、lintRelease。194 通过，1 项真实 SSH 跳过，Lint 0 错误、20 警告。移除了专门针对第三方引擎和废弃通用框架的测试。Python unittest 在 scripts、scripts/host、scripts/pairing 分别通过 10、4、13 项。scripts/host/install.py --check 与 scripts/export_source.py 导出通过，检查归档不含 DSH 安装工具。
- Android 13 的 129 测试机使用 scripts/android/device_test.py 预配置。single-ui 9/9、single-chat 26/26。增强侧栏测试后在同一产品 APK 上重跑 single-group 1/1，验证同名目录独立折叠、筛选和草稿保留。未使用真实模型或生产配对。

## Review

R1 旧选择可能阻止进入 Codex。启动不再读旧引擎偏好，真机验证通过。R2 移除多引擎时需保留信任校验，过期版本、失效挑战及指纹变化均不能写入，真机验证通过。R3 项目同名时按完整路径区分，真机验证通过。

## 完成

git diff --check、清单和截图复核通过。移除预览与测试包，保留正式包。未提交、推送、部署或上架。

## 2.0.18（65）正式发布

用户随后要求提交、推送并更新商店。正式包 com.gmch.codexremote，沿用 2.0.17 的签名，未开启调试。artifacts/PocketHelm-2.0.18.apk 的 SHA-256 为 ec1810f4f0dde6f1390cca2641c22fd37ed958f88a1eaf7263b439006e0f5b47。证据目录 ~/.local/state/pockethelm/release-2.0.18，verified-local.json 中 android、scripts、server 的 175 份源码清单摘要为 c0c6626339b27bb30431b43f57965231ac132952304f9465b79953c214045c1d。

正式构建执行 testReleaseUnitTest、assembleRelease、assembleReleaseAndroidTest 和 lintRelease，194 项单测通过，外部 SSH 条件跳过 1 项，Lint 0 错误、19 警告、1 提示。Python 27 项通过，源码导出通过。129 Android 13 上从 2.0.17 覆盖升级，隔离配对与主机信任验证 2/2 通过。未更改现有开发机服务与线上 SSH 分发脚本。

正式包真机回归 76/76，同版专项测试 9/9 通过，测试包已清理并重新核对权限。商店原条目于 2026-12-26 更新至推荐版本 2.0.18（65）。回执、更新文案、v1 和 v2 索引签名及仓库身份验证通过，公开下载的 APK 与实测文件逐字节一致。记录见 device.txt、only-ui.txt 和 publish-result.log。
