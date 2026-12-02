# 输入区根据草稿切换发送与停止

状态：实现、自查及 129 真机验证通过；未提交、未发布。

## 需求与验收

- 用户要求发送和停止不同时显示：任务运行且没有待发内容时显示停止；输入内容后切换为发送；发送后清空草稿，恢复停止。
- 纯空白不作为消息；仅图片也属于待发内容。附件处理中和正在提交时不切换成停止，保持发送门控/进度状态。
- 停止条件尚未满足（如连接、回合 ID 未核实）时，空输入显示禁用的停止按钮；不能借切换绕过原有权限与忙碌门控。
- 空闲时保留原有发送按钮及禁用规则。Codex 与 DeepSeek 复用同一组件；不改变服务端排队或本地队列语义。
- 基于已发布 0.4.32 源码 b0fbf40d 建立 fix/composer-context-action（main 尚未合并该发行基线）。用户已授权提交及更新商店；按项目约定推送本任务分支，不合并 main。

## 实现与验证

- ChatComposer 将两个独立按钮改为互斥分支：运行中且无文字/附件/处理中提交才显示停止，其余显示发送或发送进度。
- 原有真实 Compose 连续发送测试新增三个状态断言：首条发送后仅停止、输入第二条后仅发送、入队清空后仅停止；保留首条发送/入队/停止各一次 RPC 的断言。
- 新增 ComposerActionDeviceTest，验证文字、纯空白、仅图片、停止不可用、空闲状态及发送门控下的互斥展示。测试使用本地模拟数据，无真实模型调用，不使用点数。
- 证据目录：`~/.local/state/pockethelm/composer-context-action/`，签名 release 与 instrumentation 构建通过；JVM **148 项，147 通过、1 专用 SSH 夹具跳过，0 失败/错误**；129 上 ComposerActionDeviceTest、RemoteSendRealtimeTest、ImagePickerUiTest **13/13 通过**，无跳过。系统确认页 0 次，测试包已清理。
- 未提交源码快照（本次变更/新增 Kotlin 文件按 path + NUL + bytes + NUL 排序）：`6cf73d3ab68a7d63253da9649771fe354175ca06548c685cd83d90c315a5c497`；清单见 verified.json。
- 最终测试 APK：`0f04e804058a629e2bb84477b6337ba3785766e931a42a5dd0cfb50ff2d34c0c`，与 129 安装包一致，仍为未发布测试基线 0.4.32/42，不是商店现有 APK。
- 证据：build.log、device.txt、device-run.log、verified.json、app-release.apk。

## Review

自查通过。共享输入区只有一个主操作分支，发送可用性仍由原 canSend 决定；停止缺少回调时保持禁用，不绕过连接/回合门控。Codex 实际 Compose 测试断言“空输入仅停止→文字仅发送→入队清空后仅停止”，且首条发送、入队、停止原生 RPC 各恰好一次；同时覆盖纯空白、仅附件和空闲情况。没有重现此前无法排队的错误。

## 发布或完成

未提交、未 push、未发布；保留 129 正常数据和权限基线。


## 0.4.33/43 发行复验

- 与上轮已验证功能源码一致，仅顺延版本；沿用 JVM 148 项（147 通过、1 专用 SSH 夹具跳过）的记录。
- 实际发行 APK 在 129 重跑 ComposerActionDeviceTest、RemoteSendRealtimeTest、ImagePickerUiTest，**13/13 通过**，无跳过。验证互斥主按钮、文字/图片/空白切换和运行中排队；首条发送、入队、停止 RPC 各一次。无真实模型调用，不使用点数。
- 包名 com.gmch.codexremote，版本 0.4.33 / 43，不可调试，签名沿用 54c2508d…；APK SHA-256：`f20da39bacd437b0204010801952fade7444f68f9277d6faddc3bd042b7e6185`，与 129 安装包一致。
- 完整 android/、scripts/ 源文件快照（跟踪及未忽略新增，排序 path + NUL + bytes + NUL）：`52f69389b3206d1a2a27f5050c56d4cf40e1ebcc937a7cc9fa138e2281146ed3`，清单见 verified-local.json。
- 证据目录 `~/.local/state/pockethelm/release-0.4.33/`；测试包已清理，正常数据及权限基线保留。发行复审通过。
