# DeepSeek 内嵌网页与 SSH 代理

状态：已完成，客户端预览，未上架

## 需求与验收

默认在 App 内打开开发机的 dsh 网页，复用 SSH 配对，支持网页登录和 WebSocket。保留旧客户端和手机原生草稿的访问路径，不主动提交草稿或修改现有网页任务。

## 实现与验证

基于 27fcb9ec 的 feat/dsh-shared-host 工作区，含上轮未提交改动及新增文件，排除 docs 的 SHA-256 文件清单摘要 75fd598b903d5309beda94ea3b9db343a2c4f6de46ba20ed42e2e5273ae21602。私有记录 ~/.local/state/pockethelm/web-shell/ 下 source.sha256、build.log、device.txt 和测试转发入口 test.py。

- DshWebShell 通过 WebView 加载回环地址，DshWebProxy 将浏览器 TCP 连接分别交给同一个 SSH 会话上的固定 exec 路由。开发机 install_web.py 配置 ncat 连接本机指定 IPv4 与端口。仅放行手机 127.0.0.1 的 HTTP。未开启外部监听，未引入 JS 原生接口。切换开发机清除网页登录。原生模式作为「旧版」入口保留。普通浏览器的登录状态不会迁移。
- python3 -m unittest discover 分别运行 scripts/pairing 和 scripts/dsh，13 和 17 项通过。Android 离线预览 assembleRelease、assembleReleaseAndroidTest、testReleaseUnitTest 成功。JVM 226 通过、1 个独立 SSH 测试跳过。git diff --check 通过。
- 核对现有路由后部署 pockethelm-dsh-web-v1。实际跳板 SSH 请求返回 401 登录页。129 Android 13 通过 device_test.py 重装隔离预览 com.gmch.codexremote.preview 和测试包，使用临时 adb reverse 转发到跳板 SSH 验证原版登录页 DOM，另用合成 Cookie 验证同环境保留、换环境清除。26 项中 25 通过，1 项需要正式配对的只读测试跳过。已清理临时转发、测试包和预览 App，保留正式应用和权限。没有在生产账户登录或发送，未验证手机 JSch 直连、登录后 WebSocket、附件及后台恢复。

## Review

### R1 登录隔离

Cookie 不按端口区分。环境变化时在加载网页前等待清除完成；同环境使用已保存的端口。真机验证通过。关闭。

### R2 构建与真机验证

补全网络配置 includeSubdomains=false 后重新打包，丢弃旧 APK 与新测试包混用的结果。网页标题会本地化，改为验证登录表单 DOM。无线 ADB 中断后重新连接并完整重跑。关闭。

## 发布或完成

2026-12-16 开发机固定路由已部署。预览 2.0.7-preview.1 位于 artifacts/PocketHelm-DSH-Web-preview.apk，SHA-256 为 1cb7f8cf6ed0d9b48d91263542d30bfa9dcbc227d7c7afec39a501cc832d3e69。独立包需单独配对，尚未提交或上架。
