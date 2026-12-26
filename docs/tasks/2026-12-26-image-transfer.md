# 会话退出后的图片传输与缩略图成本

状态：已发布 2.0.15（62），开发机服务已更新

## 需求与验收

核查 2.0.14 返回列表时的图片取消行为、预览下行体积和对其他请求的影响。只读测试，不修改用户数据。

## 实现与验证

基线 98a260b8。MessagePhotos 的 PhotoTile 随 Compose 离开组合取消加载，RemoteViewModel.back 更新选择版本。Protocol.kt 取消本地等待，不撤销已发请求。服务端 session.follow 只改变订阅。读图与普通响应共享通道。

- 经腾讯云跳板连接现有服务，模拟同时发出两个 512 KiB 图片分块请求，然后取消订阅并执行 thread/read。两次读会话耗时 4.368 和 4.414 秒，每块返回 699170 字节。无在途图片时同一请求三次为 19、18、22 毫秒。测试为协议级模拟，非手机点击抓包。
- 四张生成图片共 10073852 B，内存中等比缩放并转 WebP 质量 80，最长边 512 时共 75358 B、1024 时共 241246 B。均为编码文件大小，不含 JSON 与 Base64。未改写原图或测评画质。证据 ~/.local/state/pockethelm/image-cost/。

## Review

R1 已发响应仍占用共享通道，不代表退出后还会请求原图剩余全部分块。R2 列表与全屏都获取原图，手机收到后才降采样。建议优先由开发机按需生成缩略图，按文件版本和尺寸缓存，仅放大或保存时取原图，按会话取消未发送的读取。

## 发布或完成

仅诊断，未改产品或部署。

## DSH Go 源码对照与拆分实验

审查 [DSH Go 9a2c6fe](https://github.com/ccch1mneyyy/dsh-go/tree/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2) 的远程 SSH 模式。区分两个入口。

- [外部 Agent](https://github.com/ccch1mneyyy/dsh-go/blob/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/runtime/agent-host/lib/agents/hub.js#L2605-L2625) 在事件中传图片描述，每个活动会话最多记 200 个图片引用。[客户端](https://github.com/ccch1mneyyy/dsh-go/blob/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/packages/dsh_client/lib/src/agent_backends_api.dart#L1449-L1466) 通过 WS 接收聊天，通过 HTTP GET 获取图片。[路由](https://github.com/ccch1mneyyy/dsh-go/blob/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/runtime/agent-host/lib/agents/routes.js#L79-L86) 直接返回图片字节。未见此路径有统一 WebP 缩略图处理，也未见客户端 agentImage 在离开页面时显式中断 HTTP。
- [Markdown 工作区图片](https://github.com/ccch1mneyyy/dsh-go/blob/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/app/lib/ui/chat/render/markdown_image.dart#L237-L290) 复用同一会话路径的在途请求和近期结果。[文件缓存](https://github.com/ccch1mneyyy/dsh-go/blob/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/app/lib/state/artifact_files.dart#L248-L301) 校验版本、临时写入后再发布。可选二进制传输取决于连接能力，另有 RPC 窗口读取。缩小解码尺寸不代表缩小了网络传输。
- [SSH 适配](https://github.com/ccch1mneyyy/dsh-go/blob/9a2c6fe1f1323c2e1cf013cd44e453a0ef8190f2/app/lib/remote/ssh/local_forward.dart#L37-L59) 将不同的 TCP 连接映射至隧道通道。不能据此推断其拥有独立带宽。

### 自有服务验证

实测对象为 PocketHelm 2.0.14，不是 DSH Go 客户端。控制请求发送前在同一会话请求两张图片的首块，间隔 80 ms 后取消订阅并读取会话元数据。SSH 已预热，使用同一腾讯云跳板、同一家庭反向隧道，两次采样。证据在上文私有目录的 split.log、sizes.log 和 total.log。

| 连接安排 | 每个图片请求大小 | thread/read 耗时 |
| --- | ---: | ---: |
| 同一 RPC 通道 | 512 KiB | 3643 / 3342 ms |
| 两个 RPC 通道，复用 SSH 连接 | 512 KiB | 3779 / 3399 ms |
| 两个 RPC 通道，单独建立 SSH 连接 | 512 KiB | 244 / 283 ms |
| 同一 RPC 通道 | 64 KiB | 709 / 376 ms |
| 同一 RPC 通道 | 32 KiB | 246 / 240 ms |
| 同一 RPC 通道 | 16 KiB | 47 / 28 ms |

同一 SSH 多通道不能保证低延迟。独立 SSH 仍共享反向隧道，样本不能归因到某个单一网络队列。小分块减少前方排队的字节数，不能推断全图下载也变快。

同一张 2,732,252 字节 PNG 完整读取，512 KiB 分块 6 次、9.507 秒，32 KiB 分块 84 次、8.956 秒。两次 SHA-256 均与源文件一致。一次样本只说明缩小分块后本次吞吐未明显下降，高延迟移动网仍需验证。

### 建议

先让开发机提供按需缩略图，保留原件。将图片与大文件的排队、去重、缓存、取消独立管理，复用现有配对，避免大帧与控制请求争用。优先验证小分块、限制在途字节数与按需独立连接的组合。退出会话取消无订阅读取，明确发起的保存任务另管。生产部署前用真机验证快速切换、弱网下停止与审批的 p95、首图耗时、原件一致性和取消后多传的字节数。仅完成分析与临时对照实验，无产品变更。

## 追加实现

目标为通过现有配对按需单独建立媒体 SSH，缩略图分档、二进制原件读写、会话取消与受控缓存。保持旧服务和直连可用，不改线上正在运行的服务。

### 实现与验证结果

- 分支 feat/media-transfer，基线 98a260b8。Android、server、scripts 逐文件 SHA-256 清单含新增源码和临时 SSH 测试探针，摘要 04007f3049bac4e39ad6cb8bfbd8a9e0e3e1a903ba72713d363b54e7dd56afc6。证据 ~/.local/state/pockethelm/media/ 的 source.sha256、go.json、build.log、device.txt、ssh.log、results 和 MediaSshProbe.kt。测试探针及其临时 SSH 夹具留在仓库外。
- MediaLink 按能力协商建立独立的两跳 SSH 连接，90 秒空闲释放。复用已配对的固定入口，媒体流与控制 RPC 分开，单次最多读取 32 KiB，上传走二进制，读原件的 I/O 异常最多续读一次。握手、缓存及上限见 [服务端说明](../../server/README.md)。手机按环境、文件版本和尺寸缓存加密预览，离开会话取消读取，最后一名订阅者退出时取消共享任务。
- Go vet、go test -race -count=1 -json ./... 通过，38 通过、1 个外部手机联合夹具跳过。Android 离线预览 assembleRelease、assembleReleaseAndroidTest、testReleaseUnitTest、lintRelease 成功，JVM 200 通过、1 个独立 SSH 用例跳过；lint 0 错误、21 警告、1 提示。git diff --check 通过。
- 129 Android 13，com.gmch.codexremote.preview，现有入口重装后预配置并验证权限。最终 8/8 通过，包括模拟 SSH 服务配合真机 JSch 的上传、分块取消、连接断开后从 32768 偏移续读，缓存并发和加密，图集与预览、显式原图和拒绝后草稿保留。已卸载测试和预览包、移除转发、停止测试服务并复查正式包权限。无模型请求。
- 未替换生产服务。独立 Go 服务经腾讯云 SSH 读取同组 4 张图片，384、768、1600 各档 WebP 共 60802、170850、473230 B。媒体初次建连 735 ms，768 档 4 张合计 1.005 秒，命中服务端缓存后 0.18 秒；2,732,252 B 原图读取逐字节一致。每次请求一个 32 KiB 原件分块后 10 ms 发出取消订阅及 thread/read，20 次合计延迟中位数 35 ms、p95 257 ms、最大 260 ms。与此前 2×512 KiB 的负载不同，不能当作同负载倍数。未实测真实蜂窝网、审批或停止的 p95。

### 复查

R1 在途响应不能从网络撤回。每个媒体连接串行传输一个块，取消后不请求下一个块。已在夹具确认只读到慢请求的第一个块。R2 缩略图与原件分开，保存不复用预览。文件版本加入设备、inode、修改与变更时间；同大小、保留 mtime 替换文件时拒绝继续旧传输。R3 旧服务及直连不声明媒体能力时走原接口，直连没有独立二进制连接。未加入主动离屏预取或自动带宽调参，避免为不可见图片消耗流量。

### 交付

预览 artifacts/PocketHelm-media-preview.apk SHA-256 a8a5316ed125fda2eda8da9fddc4a6a37a77dbcd95c122a8e0090e43d58f78da，测试 APK 7e239c9a6fe9284917a3e4e961046263a8c6963e470f420e3d9cc40e84634af6。该预览包未上架。

## 2.0.15（62）正式发布

- 以 98a260b8 为基线，产品代码与上一轮验证的预览版一致。正式构建 android、scripts、server 195 项文件清单摘要 f45a0965f97b8c5de850f4dfb6001156fc9f0abab6c3ec714b368da8e1fb953a。证据 ~/.local/state/pockethelm/release-2.0.15/ 中 verified-local.json、build.log、go.json、device.txt、deployment-result.log 和 measure.log。
- 正式包离线构建、JVM 200 项通过，独立 SSH 单测 1 项未配置跳过；lint 0 错误、20 警告、1 提示。Go vet 及竞态检查通过，38 项通过、1 项外部夹具跳过。正式包 com.gmch.codexremote 不可调试，签名与 2.0.14 一致，APK SHA-256 a9ea6e44af3e5636a7eef334410cda1e9ffbc6b6585a6a0cfb345c0c1c10154a，测试包 2b3ad4509fc791e7280fb005fd1cc3f3f05588e08c545f6603388e38cf2ca9dd。
- 部署前确认无未完成队列项，临时限制重启范围为服务主进程，保留原 Codex 守护进程，完成后复原系统配置。服务已启用并在线，运行二进制与隔离验证版本逐字节一致。实测公网跳板的列表、订阅、二进制传输正常。四图 768 档合计 170850 B，1.044 秒，命中服务端缓存后 0.216 秒，首次媒体建连另计 0.671 秒。单张 2732252 B 原件与源文件逐字节一致。同协议 20 次退出和读取会话合计延迟中位数 32 ms、p95 248 ms，非手机 UI 计时。未调用真实模型。
- 129 Android 13 正式 2.0.14 原包写入合成配对后覆盖升级，身份、主机信任保留检查 2/2。重装后真机 UI、模拟 RPC 和缓存等 46/46 通过。已清理测试包并核对权限基线。
- 代码 879cb08a。2026-12-26 09:10（北京时间）原商店条目已更新为 2.0.15（62），回执、更新说明、推荐版本、v1 与 v2 索引签名核验通过，完整公开下载与正式测试产物 artifacts/PocketHelm-2.0.15.apk 逐字节相同。
