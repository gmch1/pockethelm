# PocketHelm 开发机服务

第一版支持 Codex。服务替手机保存待发消息。手机断网或退出后，只要电脑和服务仍在运行，前一项任务结束后就能继续发送。原 Codex 和 DeepSeek 直连入口仍可用。此版本没有接管 DeepSeek 的队列。

## 在已配对的开发机上启用

适用于 Linux、systemd 用户服务和已经完成 PocketHelm 配对部署的开发账号。沿用现有的 SSH 配对和 Codex 登录。安装会构建程序、更新当前用户的服务、启动它，再把新入口加入已有的 SSH 命令分发脚本。重新安装会重启 PocketHelm 服务，请先处理正在发送或等待确认的消息。无需停止 Codex。

从仓库根目录检查本机配置和构建。

```sh
python3 scripts/host/install.py --check
```

安装并查看状态。

```sh
python3 scripts/host/install.py
systemctl --user status pockethelmd.service
~/.local/share/pockethelm/host/pockethelmd status
```

若当前终端连不上用户服务管理器，安装器会尝试通过 systemd 的本机入口访问同一个用户。手动检查可以使用 `systemctl --user --machine="$(id -un)@.host" status pockethelmd.service`。

手机打开 **Codex → 连接**，先断开连接，再打开「使用开发机上的 PocketHelm 服务」，重新连接。开关按开发机保存。只有安装了新客户端和开发机服务，这项功能才可用。连接失败不会自动切换到直连重发请求。

- 开发分支中，点箭头默认排队。空闲时第一条自动执行。运行时长按箭头可选择立即发送。主动修改过的默认方式会保留。
- 长按待发消息，选择「插入当前任务」。只发送选中的那一条，保留正在编辑的草稿。其他设备已经修改这条消息时，刷新列表后重新选择。
- 在官方客户端排队的消息显示「已交给 Codex」。这些消息由 Codex 管理，手机不能直接改发。PocketHelm 新排队的消息只在使用这项服务的设备上可见，交给 Codex 后才进入原生队列或历史。
- 停止任务会暂停仍在本服务排队的消息。选择「继续排队」可恢复。若无法确认有没有发出，先查看聊天记录和待发消息。移除待确认记录不会再次发送。
- 切回直连不会取消已提交给服务的工作。电脑休眠、用户服务停止或系统关机时不会继续派发。用户退出系统后的运行情况取决于本机 systemd 用户服务设置。

## 实现与边界

手机通过已配对的 SSH 入口 `pockethelm-server-v1` 调用 `pockethelmd connect`。它只转发逐行 JSON，连接当前用户私有目录下的 Unix socket。后台 `pockethelmd serve` 通过 WebSocket 连接官方 Codex App Server，复用一个代理连接，向手机分发事件。服务不监听公网端口。

- 一套开发机账号对应一个服务和一个 Codex 环境，已配对的设备共享同一信任范围。SQLite 数据库在 `~/.local/state/pockethelm/host/`，包含未发送内容、发送记录和会话最新消息的摘要。数据库没有额外加密。发送完成或移除时清空待发正文，保留去重信息。更换 Codex 账号前须处理旧任务并分开数据目录。
- 消息用客户端生成的唯一编号区分。排队、编辑、移除和排序写入 SQLite。每次操作先检查消息版本，改发时从数据库取得原内容和附件，按指定任务调用 `turn/steer`。外部客户端仍可能同时操作 Codex，无法保证两套队列的全局顺序。
- 任务运行期间由 Codex 推送增量。服务定期核对正在查看的会话最近 8 条消息，内容变化时通知手机重新加载。完整历史仍由 Codex 提供。首版沿用已有的 Codex 请求格式，增加了会话关注、待发消息版本、改发、继续和移除待确认记录等接口。尚未提供完整的事件重放协议。
- 如果进程在派发时退出，重启后将这条消息标记为待确认，只按原消息编号查找，不自动重发。补查范围外的旧记录需要手动检查。原生队列已收到的消息可能在手机刷新时就已开始执行。
- 图片继续用现有的受控导出和预览方式。参见[图片交付方案](../docs/design/pockethelm-server/README.md#7-图片交付必须验证内容)。新服务没有接管全部历史附件的保存。

## 验证

```sh
(cd server && go vet ./... && go test -race ./...)
python3 -m unittest discover -s scripts -p test_dispatcher.py
python3 scripts/host/check_codex.py
```

最后一条命令需要本地 Codex CLI。测试使用临时 HOME、独立 Unix socket 和本机模拟模型，涵盖立即补充、排队、断开手机连接和重新读取历史。成功后归档测试会话并清理临时目录。Android 和 Go 的联合测试见[任务记录](../docs/tasks/2026-12-13-host-runtime.md)。
