# 下线 PocketHelm 的 ZCode 引擎

状态：已发布 0.4.32/42（2026-12-02）

## 需求与验收

- 移除 Android 端 ZCode 引擎、专有 UI 和协议、开发机桥接器、安装脚本及其测试入口。Codex 和 DeepSeek 仍可通过现有配对连接。
- 升级前选中 ZCode 的用户回到 Codex。此变更不清理旧引擎的磁盘记录或远程会话。
- Codex 排队问题在本次下线提交后单独排查。此任务仅提交代码，沿用不推送 GitHub 的约定。

## 实现与验证

- Android 只注册 Codex 和 DeepSeek，移除 ZCode 专用的列表、模型和额度、交互应答、附件分片、会话快照及消息处理。
- 配对部署和 DeepSeek 安装共用 forced-command 生成器。新生成的路由拒绝旧 ZCode 命令，保留 Codex 和 DeepSeek。
- 旧设置回退复用现有引擎注册表。保留历史任务记录。

- 验证基线为 `21697c91`，Android、脚本和 CI 的暂存 diff SHA-256 为 `4d4f6625782107992d8852586c81f91c62479111ef1144886b75a2a6e044d272`。
- Release 单元测试 148 项，147 通过、1 项环境依赖跳过；`lintRelease` 0 错误，签名 Release 和 instrumentation APK 均已构建。正式 APK 保持测试基线 0.4.31 / 41，SHA-256 为 `d7e5d7ffa1f1f00515a3f4cb4fa93ccef1f1f05c8e61b3effa55765edc6e3148`。
- Python 顶层、DeepSeek 安装器、配对测试分别通过 9、10、13 项；源码导出通过。用实际配置生成临时 dispatcher，通过 DeepSeek ACP 初始化、会话列表和正常退出 5 项探针检查，无模型调用。
- 129 小米 Android 13 真机覆盖安装后通过 11 项测试，包含旧引擎设置回退、Codex 与 DeepSeek 的界面切换、会话读取、时间线、刷新和 Codex 实际配对列表。系统确认页 0 次，测试包已卸载，权限基线复验通过。
- 证据保存在已忽略的 `.local/remove-zcode/`。

## Review

- 自查通过。Android 生产代码已移除 ZCode 引擎注册和调用路径。部署脚本继续校验固定执行参数并拒绝旧路由，保留配对文件和其余引擎的存储格式。

## 发布或完成

- 2026-11-28 完成本地提交。商店版本和开发机线上 dispatcher 尚未更新。


## 2026-12-02 发布授权与验证

用户现已授权发布商店及 push 当前分支。随 0.4.32/42 与 Codex 排队修复一并发行，最终 23 项发行包真机复验全部通过，包含旧 ZCode 设置自动回退及 Codex/DeepSeek 切换。详见 `2026-11-28-codex-queue-composer.md` 的发行复验和发布记录。本次更新 Android 商店包，未清理远程会话、未卸载开发机原生 CLI，现网 dispatcher 未重部署。


## 商店发布记录

2026-12-02 已随 0.4.32/42 发布商店，公开索引及完整下载包校验通过。APK SHA-256 为 `94818dc5d343c99028116847c32a1c99882dd00971513f466c3a90773234c584`；详细验证与发布证据见排队修复任务文档。按用户授权推送 chore/remove-zcode-engine，不合并 main；此次发布没有移除原生 CLI 或用户历史数据。
