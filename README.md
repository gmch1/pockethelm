# PocketHelm · 掌舵

原生 Android 客户端，通过 SSH 管理开发机上的 Codex 和 DeepSeek dsh 会话和任务。Kotlin / Jetpack Compose，Android 8.0+。商店版本 2.0.15（62）。当前版本按 Codex CLI 0.177.1 的 App Server 定义接入。

源码仓库：[gmch1/pockethelm](https://github.com/gmch1/pockethelm) · [CI](https://github.com/gmch1/pockethelm/actions/workflows/ci.yml)

新建默认完全访问，可改为只读或工作区写入。已有会话沿用开发机权限。切到后台后只在连接仍存续时提供可选本机提醒，连接释放后任务继续在开发机执行。

## 2.0.15 · 独立媒体连接

启用更新后的开发机服务，Codex 图片和文件自动使用独立 SSH 连接。聊天与全屏采用分档 WebP 预览，点「查看原图」或保存时取原始文件。切换会话会取消未完成的预览读取。旧服务与直连仍可使用原协议。[配置说明](server/README.md) · [验证记录](docs/tasks/2026-12-26-image-transfer.md)

## 2.0.14 · 长会话加载提速

Codex 冷打开会话时优先读取最近 20 项，再后台补齐历史。更新开发机服务后，历史中的生成图片按需读取，长工具输出和代码改动可以点开查看全文。直连模式不享受服务端精简。[验证记录](docs/tasks/2026-12-25-compact-history.md)

## 2.0.13 · 会话和消息可靠性

修复返回列表后新建 Codex 会话缺少实时回复、快速切换时草稿保存和近期历史缓存问题。配套开发机服务保留未完成审批，队列回执冲突时保留消息待核对。[验证记录](docs/tasks/2026-12-25-audit-hardening.md)

## 2.0.12 · 文件传输、性能与稳定性综合加固

- 修复服务端文件与图片回传多处解析和传输限制：新增开发机 512 KiB 分块流式下载（`host/fileInfo` / `host/readFileChunk`），支持符号链接祖先目录、行锚点与常见无后缀/深层文件，支持大图预览直接保存到手机并修复流式保存内存峰值。
- 显著降低闪存与 SSD 写放大及主线程卡顿：服务端轮询摘要迁至内存并定期裁剪旧已完成记录；Android 端引入草稿防抖刷盘、流式快照降频与去重、`Vault` 密文校验缓存及 `RpcClient` 单 FIFO 异步解耦。
- 加固连接、审批与 DSH 网页体验：只读超时不再踢断连接、修复休眠会话离线队列恢复及高并发流式事件过滤；DSH 切设置与旋屏保留页面、补齐文件下载支持；统一精简全端界面文案。[验证记录](docs/tasks/2026-12-25-audit-hardening.md)

## 2.0.11 · 修复 DeepSeek 登录后白屏与代理连接死锁

- 修复 Compose `AndroidView` 未为 `WebView` 设置 `MATCH_PARENT` 导致 `dsh` 登录后 `html/body/#root { height: 100% }` 塌缩为 `0px` 白屏的问题；空白页检测同步核对根元素渲染高度。
- 修复 `DshWebProxy` 并发满 8 连接直接丢弃新连接的问题（改为限流排队），并将开发机 `web-entry` 从 `ncat` 改为可正确传递对端关闭 EOF 的 Python 桥接脚本，避免 `CLOSE-WAIT` 连接死锁。[验证记录](docs/tasks/2026-12-23-dsh-webview-height-and-proxy.md)

## 2.0.10 · DeepSeek

仅保留网页入口。[配置和升级注意事项](#deepseek-dsh-集成)。下列旧版本说明仅适用于对应商店版本。

## 2.0.9 · DeepSeek 网页兼容性

修复部分旧版 WebView 登录后白屏和反复重连的问题。网页空白持续 12 秒后可手动重新加载。若系统不支持启动脚本，请更新 Android System WebView 或点「旧版」。[验证记录](docs/tasks/2026-12-17-dsh-blank.md)

## 2.0.8 · 历史消息与 DeepSeek 网页版

- 打开 Codex 会话时先显示最新消息，再尽量补齐最近 12 条提问。往上翻或浏览「你的消息」时自动加载更早的内容。日志很长时会分批读取。[实现与验证](docs/tasks/2026-12-13-history-window.md)
- DeepSeek 默认在 App 内打开 dsh 网页。开发机需安装 ncat，并在完成 SSH 配对部署后执行 `python3 scripts/dsh/install_web.py <本机的网页监听 IPv4 地址> <端口>`。仅支持本机 HTTP 上游。网页 HTTP 和 WebSocket 通过 SSH 转发。首次使用要按网页提示登录，切换开发机会清除上一个网页登录。网页没有自动导入手机草稿。点「旧版」可使用原来的原生列表与草稿，返回列表点「切换到内嵌网页」可切回。下文手机队列和 ACP 功能说明适用于旧版。

## 2.0.8 · 发送后直接看到队列

轻点发送箭头默认排队。空闲时第一条自动开始，忙时新消息排到队尾。输入框上方会展示待发数量、顺序、消息内容和状态。最近两条直接可见，键盘弹起时显示最新一条。点标题查看完整队列。

- 长按消息或点右侧「⋯」可编辑、调整顺序或移出。启用开发机服务后，服务仍持有的待发消息可选择「插入当前任务」，输入框里的另一份草稿会保留。已交给 Codex 的消息不能改发。
- 对新输入，长按箭头仍能选择立即发送。以前手动选择过默认发送方式的用户保留自己的设置。
- DeepSeek 旧版的待发消息暂存在手机上。可以修改内容，或选「下一条发送」让它排到最前面，当前任务不会被打断。

[交互原型](docs/design/pockethelm-server/mobile.md) · [验证记录](docs/tasks/2026-12-13-visible-queue.md)

## 2.0.7 · Codex 常驻服务

开发机可以接管待发消息。手机离线后，电脑仍会继续发送排队的内容。展开待发列表，点某条消息旁的「立即发送」即可补充到当前任务。已交给 Codex 的消息不能改发。需要在已配对的电脑上安装服务，并在手机连接页开启。[安装说明与使用限制](server/README.md)

## 2.0.7 · 输入框

Codex 运行中输入文字或选图后，右侧只有一个发送箭头。轻点默认补充当前回合，长按再点「排队发送」可排队。会话更多菜单可以修改默认方式。正在同步且无法确定回合时，点箭头只提供排队选择。DeepSeek 运行中继续按队列发送。空输入时右侧可停止任务，有草稿时可在更多菜单停止。[查看交互原型](docs/design/pockethelm-server/mobile.md)。

## PocketHelm 2.0

正式版沿用原包名和签名。2.0.6 升级保留配对，旧版草稿、待核对记录和本地阅读窗口不迁移。另有独立预览应用 PocketHelm 2，包名为 `com.gmch.codexremote.preview`。可以与正式版同时安装，首次使用需单独配对。原应用的设备身份、草稿和历史不会复制给预览包。

- Codex 运行时可以继续输入或排队，停止按钮独立保留。历史、队列、审批分别同步，队列读取失败时可单独重试。
- 只用原生消息标识核对发送结果。确认后只移除对应草稿版本和该次提交的图片。旧轮次的差异可从对话菜单查看。
- 两个引擎的阅读窗口分别加密缓存，每个引擎最多 32 个会话，每个窗口最多 80 条，超过七天不读取。缓存只供阅读，不恢复旧回合的控制权限。未确认请求和草稿单独保存。
- [设计、回归用例与验证边界](docs/tasks/2026-12-13-pockethelm-v2.md)。

### 2.0.6 商店更新

- **升级前**请先处理旧版未发送的草稿和待核对消息。升级后可继续使用原配对。目录、会话及草稿按环境隔离，处理后的未发送图片加密存放，读取或写入时清理超过 24 小时或总容量超过 96 MiB 的草稿图片。
- **会话列表**支持接收其他客户端的目录变更、跨会话待办、已读管理和本地置顶。归档后可在列表菜单恢复。归档不会用删除代替。
- **输入区**上方展开待发送消息，可修改文字、移动和移出。跨端同时编辑仍有竞争窗口，操作前后会核对服务端队列。可在菜单切换主要发送按钮。已排队项暂不自动改发。新输入始终保留独立的立即补充入口。
- **更多 → 会话工具**可以管理会话权限、计划模式、目标、分叉、已有 Git 工作树、技能和系统语音输入。计划先准备到草稿，用户手动发送。常规权限请求支持本轮授权或拒绝。常见 MCP 表单支持填写与拒绝，特殊验证仍需电脑处理。
- **按文件审阅修改**展示已加载历史中的文件记录。点击一行将引用追加到草稿。引用包含版本和补丁行号。额度面板同时显示上下文和账号额度。
- **助手回复**里的受控图片、文件引用和长文本可按需查看。新任务建议将输出放在当前项目的 `artifacts/` 或 `~/.local/state/pockethelm/screenshots/` 下，也可用 `~/.local/state/pockethelm/<任务>/screenshots/` 存放截图。文本预览上限 1 MiB，手动保存上限 20 MiB。下载 APK 不会自动安装。超限表格单独展开。
- **连接页**可切换多个已扫码配对的开发机，任一时刻只有一套活动配置。可开启本地提醒与状态小伙伴。前台意外断开会限次重连，手动断开不重连。

### 2.0.5 本地候选版

- 待发送消息独立显示在输入区上方。点开可以查看原文、预览图片、复制或确认移出队列。新输入仍支持排队、立即补充和独立停止。
- 2.0.4 的“已排队转立即发送”在多端同时编辑时可能错发旧内容。当前服务端不支持条件删除，已移除该转换路径。旧版留下的转换记录可核对并保留副本，不会自动重发。
- 保留消息的首行缩进和末尾换行。旧回执沿用生成时的正文比较规则。
- 显示正在等待输入或审批的会话。普通选择题和文字提问可在会话中作答。权限申请、敏感输入和 MCP 表单仍需在电脑端处理。停止后自动核对原回合，模型设置按目标值确认。
- 在选中的项目中新建会话，刷新时保留已加载分页。支持开发机标题和正文搜索，不支持正文接口时提示搜索范围。置顶待处理和运行中的任务可单独开启。

[功能评审](docs/tasks/2026-12-13-codex-android-parity.md) · [分批实施方案与当前进度](docs/tasks/2026-12-13-codex-session-reliability.md)

### 2.0.4 本地升级包（历史版本）

- Codex 运行时点已排队消息右侧的“⋯”再选“立即发送”，把原消息插入当前回合，不改输入框中的另一份草稿。仅支持文本及 PocketHelm 已上传的图片。服务端明确拒绝插入时尝试放回队尾，结果不明时保留待核对记录。
- Codex 回复中的本地图片可以直接预览，点按放大。支持当前项目目录、开发机的 `/mnt/data/`、PocketHelm 上传图片和 `~/.local/state/pockethelm/screenshots/`，兼容 2.0.1–2.0.3 关联的旧截图目录。PNG、JPEG、WebP 和 GIF 文件最大 8 MiB。每条回复最多自动预览 8 张。不会自动请求外部图片网址。

### 2.0.3 商店更新

- 重进会话时定位最新消息，图片与 Markdown 排版完成后继续跟随底部。在本次阅读中主动上翻或定位旧消息时保留位置，点“回到最新”恢复跟随。
- Codex 联网同步时区分本地缓存和实时消息。执行中从后台返回会核对最新内容。如果同步失败，可在会话内重新同步。
- 表格按表头和屏幕宽度分配列宽，整行共用边框，支持左、中、右对齐，宽表整体横向滚动。流式更新时保留已排版内容。

### 2.0.2 商店更新

- Codex 执行时，在输入框输入文字或选图，点右侧 **↑ 立即发送** 补充当前回合，点 **排队** 等本轮结束再执行。停止按钮独立保留。没有运行中的回合时，箭头照常发送新任务。
- 直接补充只发给点按时的回合。若回合已经结束，草稿会保留。已排队的消息维持原顺序。DeepSeek 仍使用本机队列。

### 2.0.2 同时包含的 2.0.1 改动

- Codex 和 DeepSeek 会话列表支持下拉或菜单刷新。手动刷新后，列表顶部短暂显示结果，再恢复会话数。
- Codex 选图后可以预览和逐张移除。点击已发送或排队中的缩略图可全屏查看对应图片，支持切图、双击放大与双指缩放。排队消息确认时会保留已打开的预览。手机只在内存中缓存处理后的图片。重开历史时，客户端按需读取开发机上的 PocketHelm 临时图片，文件已清理时显示不可用。不会自动加载聊天中的外部图片链接。

## 功能

- 会话搜索、项目筛选、新建和重命名；查看历史、实时回复、命令输出和文件差异。
- 执行中排队发送、介入和中断，使用服务端原生队列。
- 打开会话显示最新内容；上翻历史时保留位置，返回底部后恢复跟随。
- 命令、工具调用和文件修改默认显示一行摘要与状态，超长省略，点击整行查看完整内容；顶部固定展示最近一条你的消息，可选择其他消息跳转，并通过“回到最新”恢复跟随。
- 输入区切换当前会话的模型、思考深度和速度，选项由开发机提供；显示账号剩余额度和重置时间。
- 扫码或选择二维码图片配对，手机本地生成设备密钥，之后自动连接。
- 手动 SSH 连接保留为高级设置。新安装不预填任何个人服务器地址或账号。

## 配置在哪里

App 只包含通用界面和协议，不包含部署地址、管理员密钥或 OpenAI 凭据。配对服务通过已固定主机公钥的 SSH 通道下发环境名称、路由、无特权账号、项目默认目录和目标主机公钥。

手机长期私钥在本机生成，使用 Android Keystore AES-GCM 加密保存，不上传服务器。管理员私钥仅由管理电脑的 SSH 使用；开发机上的 Codex 登录凭据不下发。

```text
手机 → 专用 SSH 跳板账号 → 已有反向隧道 → 开发机 SSH → Codex app-server proxy
```

不新增公网 HTTP 服务，不读取终端画面。App 在 SSH exec 通道内使用 WebSocket + JSON-RPC。配对入口的临时凭据仅能执行配对命令，禁止转发和 shell；正式设备账号只允许转发到管理员配置的目标。

## 模型与额度

模型、思考档位和加速档位通过 `model/list` 动态读取，不在客户端维护模型白名单。当前设置来自 `thread/resume`、`thread/start` 以及 `thread/settings/updated`。修改使用 `thread/settings/update`，等待服务端回传后更新显示；正在执行的轮次不重启，后续轮次及排队任务使用新设置。切回标准速度显式提交 `serviceTier: "default"`。不修改开发机全局配置，不自动开启 Fast，也不自动替换不可用模型。断连或超时后的修改结果待刷新确认，不自动重试写入。

额度通过现有连接读取 `account/rateLimits/read`，按服务端实际返回的周期和多额度桶展示，不固定假设存在五小时窗口。剩余百分比不换算成消息数，点数不换算成货币。进入前台、手动刷新和额度变更事件触发读取；稀疏事件合并为限频的完整快照查询。离线或读取失败保留带更新时间的缓存；账号变更清空缓存。没有额度数据不代表额度用尽，重置时间到达也不会自行把剩余额度改为 100%。模型和额度接口不可用不会中断已有会话连接。

## 交付开发机图片

需要给手机查看临时截图时，先在开发机项目根目录运行以下命令，再把成功返回的 Markdown 图片链接放进回复。原文件可以在导出成功后清理。命令不会发送消息或启动网络服务。

```sh
go -C server run ./cmd/pockethelm-image < artifacts/preview.png
```

导出器接收 PNG、JPEG、GIF、WebP，最大 8 MiB、1600 万像素。使用 Go 模块指定的工具链。导出的副本保存在开发机用户的 `~/.local/state/pockethelm/screenshots/`，按内容摘要命名，重复导出复用同一文件。此目录供已配对客户端查看，只导出有意分享的内容。当前副本需要手动管理，删除后历史链接可能失效。详见[图片交付与验收](docs/design/pockethelm-server/README.md#7-图片交付必须验证内容)。

## 部署与配对

当前部署脚本面向 Linux + OpenSSH + systemd。在运行 Codex 的开发机执行，需要已有的管理员 SSH 访问跳板，以及跳板访问开发机的 SSH alias。已有主机指纹应事先核对并保存，脚本不自动接受未知 SSH 主机。

1. 复制示例到仓库外并替换占位值：

```sh
mkdir -p ~/.config/pockethelm
chmod 700 ~/.config/pockethelm
cp config/deployment.example.json ~/.config/pockethelm/deployment.json
chmod 600 ~/.config/pockethelm/deployment.json
# 编辑 deployment.json：地址、SSH alias、用户名、实际路径和反向隧道端口。
```

2. 部署受限设备账号及配对脚本：

```sh
python3 -m venv .pairing-venv
.pairing-venv/bin/pip install -r scripts/pairing/requirements.txt
.pairing-venv/bin/python scripts/pair.py --deploy
```

部署创建专用跳板账号、root 持有的公钥授权文件、仅针对该账号的 SSH 配置和配对脚本。SSH 配置通过语法和有效策略检查后 reload，不 restart。开发机 proxy 使用共享路由配置，复用已有 Codex daemon，不执行 stop/restart。已有管理员账号和反向隧道账号不受设备策略影响。

3. 生成 5 分钟有效、仅绑定一台设备的连接码：

```sh
.pairing-venv/bin/python scripts/pair.py --terminal
```

默认在 `~/.local/state/pockethelm/connect/` 保存 HTML 和 PNG；终端较窄时可打开图片。App 点击“扫码连接”或“从二维码图片连接”。同一输出目录再次生成时会先作废旧票据。二维码含临时授权能力，请勿上传公开仓库或发行包。

使用 `--config /absolute/path/deployment.json` 选择另一份私有配置。脚本必须在目标开发账号下运行；目标 SSH helper 和 proxy 路径应属于该账号。

## 设备撤销

```sh
python3 scripts/pair.py --list-devices
python3 scripts/pair.py --revoke-device DEVICE_ID
python3 scripts/pair.py --revoke-ticket TICKET_ID
```

设备状态包含 `granting`、`active`、`revoking`、`revoked`、`orphaned`。设备记录先于永久授权写入；重试会修复中间状态。重新配对到其他开发机时保留此前的授权目标。撤销先持久化撤销意图并移除跳板入口，再逐一清理所有目标；某台离线不会阻止其他目标清理，但整体状态仍为 `revoking`，命令报错，可再次执行完成清理。全部成功才标记为 `revoked`。撤销不终止已建立的连接或正在运行的任务。

目标记录保存 SSH alias 和 helper 路径。迁移开发机时应使用新 alias，并保留旧路由直至授权清理完成；不要把旧 alias 直接改指向另一台机器。升级会保留旧格式记录中现存的目标，升级前已经被覆盖丢失的历史路由需要管理员另行核查、清理。

被撤销的设备密钥不能通过旧票据或新票据重新授权。重新注册设备需生成新密钥；当前可清除该 App 的数据后重新扫码。清除数据也会删除本地草稿与配置，请先保存所需内容。

0.2.0 停用旧版自动生成的 v1 设备密钥和 v1 连接码，需要重新扫码；升级时保留手动导入的管理员密钥，不自动使用它们进行新设备配对。

## 构建

独立预览版使用同一实现和独立应用 ID。按下面的签名说明配置环境后执行：

```sh
cd android
./gradlew -PpockethelmPreview=true -PpockethelmTestBuildType=release \
  :app:testReleaseUnitTest :app:assembleRelease :app:assembleReleaseAndroidTest
cd ..
python3 scripts/android/device_test.py --preview --install \
  --class com.gmch.codexremote.SessionRecoveryDeviceTest
```

正式包与预览包共用 Gradle 输出目录，安装前核对 applicationId。测试脚本在复制 APK 前检查两个包名。

需要 JDK 21 和 Android SDK 36。通过 `ANDROID_HOME` 或不入库的 `android/local.properties` 配置 SDK。

```sh
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

正式发行使用不可调试的 release 构建。将签名属性文件和 keystore 放在仓库外，参考 `config/signing.example.properties`；属性文件应为 0600，签名密码不写入源码或命令行参数。

```sh
export POCKETHELM_SIGNING_PROPERTIES="$HOME/.config/pockethelm/signing.properties"
cd android
./gradlew :app:assembleRelease :app:lintRelease
```

产物：`android/app/build/outputs/apk/release/app-release.apk`。正式发布前使用 `apkanalyzer manifest debuggable` 确认返回 `false`，并用 `apksigner verify --print-certs` 检查签名和升级兼容。不得发布 debug/instrumentation 包。

当前私有发行保留了早期安装的签名证书，证书显示名称仍包含 Android Debug，但 APK 的 `debuggable` 属性为 false；签名材料在仓库外保管。独立部署者应使用自己的发行密钥。更换签名可能影响覆盖升级，不能通过卸载绕过后声称配对会保留。

## 验证

```sh
python3 -m unittest discover -s scripts/pairing -p 'test_*.py' -v
cd android
./gradlew :app:testDebugUnitTest :app:lintRelease
```

服务端测试覆盖：输入校验、私有配置权限、授权文件原内容保留、落盘失败恢复、多目标撤销、旧目标离线、重新配对中途失败、孤立授权清理、撤销后拒绝重新绑定、配对/撤销并发。JVM 测试覆盖 RPC、WebSocket、SSH 密钥生成、二维码版本、空环境配置，以及历史快照与增量消息的有序应用、重复文本、命令输出和断连处理。

协议冒烟：`python3 scripts/probe.py` 默认访问本机；`--via-jump --config ...` 使用私有部署配置。加 `--run-turn` 会新建独立测试会话，验证 YOLO、队列、断连继续执行和中断，只归档自己的测试会话。

Android instrumentation 可在 debug 测试安装中使用应用私有目录的 `pairing-qr.png` 验证真实配对和任务；该入口仅存在于测试 APK。正式 release 安装后应验证 `run-as` 被拒绝、已有 v2 配对正常连接。

### GitHub Actions

推送到 `main`、向 `main` 提交 Pull Request 或手动运行都会触发 CI。工作流在 GitHub 托管的 Linux runner 上执行配对与桥接 Python 测试、源码导出检查、Android JVM 测试、release Lint、debug App 和 instrumentation 测试包编译，并保留测试报告七天。

CI 不需要部署配置、SSH 凭据、生产签名或商店上传密钥。需要真实 SSH fixture 的可选测试在 CI 中跳过；instrumentation 在 CI 中只编译，真机验证仍按[开发与交接流程](docs/development-workflow.md)执行。CI 不自动发布商店更新。

## 边界与发布准备

YOLO 意味着有效设备凭据拥有执行账号的广泛能力。项目根目录是默认位置，不是访问控制。面向其他人部署时，应使用专用执行账号或隔离环境，并在操作系统层授予所需文件权限。

未提供离线推送、常驻后台服务或多租户隔离。服务端接口为实验接口，CLI 升级后需重跑验证。开发机重启恢复、所有 Android 版本、移动网络切换不属于已经全面验证的范围。

源码只保留占位配置；真实环境配置、实测截图、部署记录、APK 和签名材料不入库。此前的个人调研及原型资料已移到仓库外保存。公开仓库从审查后的源码快照建立初始提交，不包含此前的本地提交历史。许可证选择及完整依赖许可审计仍待完成。

可以用 `python3 scripts/export_source.py --out /仓库外路径/pockethelm-source.tar.gz` 生成明确白名单的源码审阅包，不包含部署文件、签名或实测资料。

安全实现及验证边界见 [SECURITY.md](SECURITY.md)。

## Codex 图片与审批

- 聊天输入区支持相册图片（PNG/JPEG/WebP/GIF，动画取首帧）。客户端纠正 EXIF 方向，剥离元数据，并转为最大边 2048、大小不超过 8 MiB 的 JPEG。每条消息最多 4 张。图片随消息以 `localImage` 发送，已发送的文件在开发机上保留供历史还原。
- 移动端可以查看并应答其他客户端触发的命令执行和文件改动审批。按钮取决于服务端声明的决策，服务端确认后收起审批卡片。可用 `python3 scripts/probe.py --run-approval` 验证。
- 真实图片测试用 `python3 scripts/image_e2e.py codex --model MODEL --cost-evidence /absolute/path/cost.json`。先核实视觉能力及最低适用费用。脚本确认回合停止后归档专用测试会话并删除本次图片。

## DeepSeek dsh 集成

自 2.0.10 起，DeepSeek 只在 App 内显示 dsh 网页，会话、草稿、消息队列和审批由网页处理。升级前请先处理原生界面里未发送的草稿和待核对的消息。新界面不会删除、迁移或发送原生数据，也不再提供查看这些数据的入口。

1. 在开发机启动 dsh Web 服务。用现有 SSH 配对配置运行 `python3 scripts/dsh/install_web.py <本机的网页监听 IPv4 地址> <端口>`。仅支持开发机本机的 HTTP 上游，SSH 入口固定为 `pockethelm-dsh-web-v1`。
2. 在 App 中选择 DeepSeek，首次使用按网页提示登录。网页登录和 SSH 配对独立，切换开发机会清除 WebView 中上一个环境的登录。无须在手机填写服务器地址。
3. 如果出现空白提示，可以继续等待或点「重新加载」。若系统无法注入启动脚本，请更新 Android System WebView。普通浏览器不会加载 App 内的兼容脚本。

开发机上的 ACP 安装脚本供历史客户端使用。当前 Android 端不再连接 ACP，也不会在网页断线后切换通道重发。
