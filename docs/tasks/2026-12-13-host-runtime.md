# 开发机常驻服务与手机会话

状态：Codex 首批实现与验证完成，未发布

## 需求与验收

- 按[服务设计](../design/pockethelm-server/README.md)和[手机交互](../design/pockethelm-server/mobile.md)开始正式实现。先完成 Codex 的可用链路，保留现有配对。界面说明操作、结果和下一步，避免协议术语。
- 开发机连接生命周期与手机分开。通过 Unix socket 和现有 SSH 连接，不增加公网端口。核对队列、补充、单击与长按、同一回合内容变化、掉线恢复、审批和处理中的异常。
- 用户授权 129 独立预览包调试。只运行隔离样例，不调用付费模型，不修改正式配对或发布商店。

## 实现与验证

- 基于 `79e5ff55`。新增 [Go 服务及安装说明](../../server/README.md)，通过 Unix socket、SSH 固定路由与 Codex 官方 WebSocket 代理收发消息。一个开发账号一个服务。SQLite 保存待发送消息、版本、提交记录与最近消息摘要。Android 按开发机保存是否使用服务的偏好，不替现有用户自动切换。
- Android 列表新增全部、运行中和待处理筛选，保留项目与搜索范围。缩短列表摘要，去掉重复的完成标签。正文保留单发送箭头。待发面板区分可编辑、已交给 Codex、正在发送、暂停与结果不明确的消息。服务仍持有的待发项可立即补充当前任务，另一个输入草稿不受影响。
- 复查连接、断线、模型和权限设置、草稿、待发消息、审批和 DeepSeek 页面。改为说明用户能采取的操作，例如「还没确认是否发出，请先别重发」。原生引擎返回的部分错误详情保留原文。
- 运行 `go mod tidy -diff`、`go vet ./...`、`go test -race -count=1 ./...`。13 个顶层测试通过，0 失败，1 个真机用的模拟引擎服务按条件跳过，在 129 联合测试中单独运行通过。覆盖同时编辑和改发、重复提交、暂停恢复、原生队列优先、请求确认、进程退出后恢复和正文更新。
- `python3 scripts/host/check_codex.py` 用独立 HOME 与 CODEX_HOME 启动本机 Codex CLI 0.177.1，模型端仅用回环模拟应答。手机连接发起首条、排队、改发，断开后服务继续派发，重连读取三条原生用户消息，各出现一次。确认任务空闲后归档专用测试会话并清除临时目录。未调用付费模型。另在实际开发机对默认 Codex 服务只读验证列表与历史返回。
- `python3 scripts/host/install.py --check` 验证 Go 构建、分发脚本语法及 systemd 用户单元。未运行正式安装，未改动正式路由。重启恢复后当前环境查询 systemd 用户服务管理器时连接被拒绝，未验证常驻开机自启。Python 分发脚本测试 3 项通过。源码导出验证通过，185 个文件。
- Android 构建使用 `./gradlew --offline --max-workers=2 -PpockethelmPreview=true -PpockethelmTestBuildType=release :app:assembleRelease :app:assembleReleaseAndroidTest :app:testReleaseUnitTest :app:lintRelease`。216 项 JVM 测试，215 通过、0 失败，SshIntegrationTest 缺少独立配置跳过。Lint 0 错误，13 警告。android、scripts、server 共 181 个文件，路径按字节排序后按路径、NUL、内容、NUL 拼接，SHA-256 为 `b9b29191f1c37a9d39031138af153e549420158cbb4a647287c1aeb4287c4e22`。
- 预览包 2.0.6-preview.1（53）为 com.gmch.codexremote.preview，非调试，SHA-256 为 `4dd16fc1e095313d78fbde5a0eef6156fe2697cde779cfa02baebadf352e99a5`，androidTest 包为 `a24c295d6e25b774f22fb343f7080f599cefd21316f2baa05eb5f8a79b67f40f`。签名均通过校验，与已有签名一致。
- 在 129 小米 Android 13 上通过 `scripts/android/host_test.py` 使用临时 ADB 反向映射连接真实 Go 处理逻辑和独立 SQLite，Codex 接口使用可检查调用次数的模拟引擎。界面打开会话、改发队列消息、保留另一份草稿、没有原生增量通知时补齐同回合正文均通过。服务确认只发出一次 turn/steer。手机至开发机正式 SSH 全链路尚未验证。

## Review

### R1 · 消息已发出但待发弹层仍遮挡更新

- 首次真机联调定位到无待发消息时返回了 null，导致 Android 读取失败并保留旧列表。改为固定返回空数组。新增 TestEmptyQueueRemainsJsonArray 并在 129 复测通过，关闭。

### R2 · 断线和重复派发

- 服务先保存派发状态再写网络。只有明确拒绝才可由用户选择继续排队。丢失确认时只按消息 ID 检查原生队列与最近历史，不自动重发。同一个消息 ID 不能从排队切换为另一次普通提交。重启与重试测试通过，关闭。

### R3 · 原生队列与服务队列并存

- 外部队列只读，禁止先删除再改发。编辑、排序和改发检查版本，无法确认的记录会暂停自动派发。队列未处理完时拒绝归档。跨外部客户端的严格全局顺序仍无法保证。隔离 Codex 集成验证通过，当前范围关闭。

### R4 · 真机测试环境

- 首次使用本地抽象 socket 未得到有效请求，改为动态端口的回环 TCP 映射，端口仅通过测试参数传入。测试期间遇到 ADB 服务重启，最终用独立 ADB 进程完成验证。测试服务只在测试二进制中，生产服务只监听 Unix socket。

### R5 · 切换项目后待处理数仍按全部项目统计

- 将待处理数和可见列表统一从项目及搜索范围内计算，清空筛选时同时重置状态。真机验证「待处理 → 运行中 → 全部」及搜索、排序、选择项目通过。

## 发布或完成

- 2026-12-13 在 129 上最终运行 host_test.py 的联合用例 1 项，device_test.py 的交互用例 10 项，全部通过。后者覆盖输入框、立即补充、长按排队、停止保留草稿、附件与回复预览、队列图片重试、筛选与搜索、流式表格、宽表格滚动。每次安装均校验相机、后台启动和双向测试启动规则。已删除独立预览与测试包，复核正式应用版本仍为 49，保留原数据及授权基线。私有证据在 `~/.local/state/pockethelm/host-service/`，包括 verified-build.log、phone-verified.txt、fixture-verified.log、ui-verified.txt、device-verified.log、go-final.jsonl、real-final.log、baseline.log 和 screenshots/。
- 工具和模型调用仍由原生引擎执行。首版通过开发机比对最近消息并通知手机重读，完整事件回放及会话私有附件协议未接入。DeepSeek 目前仍由手机直连 ACP，沿用本机排队。未改正式部署、安装到用户手机或更新商店。
