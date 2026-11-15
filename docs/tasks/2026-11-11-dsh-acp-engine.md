# DeepSeek dsh 引擎接入（ACP 入口）

状态：P0 已完成并通过 review（R1–R4）；P1 已完成并通过 G1；P2 已完成并通过 review（设计 R1–R12 + 代码 R13–R21 + 回看 D10–D18）；P0–P4 全部完成；0.4.30/40 已发布 129 商店并验证。

## 需求与验收

- 用户目标：把 DeepSeek 官方 CLI agent `dsh`（DeepSeek Harness，本机 npm 全局 `@deepseek-ai/dsh`）作为第三引擎接入 PocketHelm，手机上可列会话、建会话、发消息、看实时输出、打断、切模型/推理档位、应答权限请求。
- 入口决策：走 `dsh --profile acp`（官方 ACP v1 stdio 服务，基于 `@agentclientprotocol/sdk`，换行分帧 JSON-RPC 2.0）。不走 `sdk` profile（一次性任务流、初始化即锁路由、无会话目录），不走 `web` profile（自带 HTTP 服务，违反“不新增公网 HTTP”边界）。
- 架构决策：**不建桥接器**，手机直接经 SSH exec 通道对 ACP 服务端说话。理由：ACP 是公开标准协议，initialize 自带能力协商；App 已有 `RpcFraming.JsonLines`；ZCode 需要桥接是因为其 wire 协议私有。代价：目录浏览器（ZCode 桥接器功能）一期不提供，新建会话的 workspace 用手输路径 + 最近使用记录。
- 一期明确砍掉：历史回放（dsh ACP `session/resume` 恢复日志但不回放旧更新）、会话删除（dsh 未实现 ACP `session/delete`，`session/close` 只卸载不删磁盘，无法精确清理）、重命名、额度展示、图片发送（能力协商探测后仅控制入口显隐，实发属二期）。
- 版本锁定：dsh `0.2.2-rc.1`，ACP v1。pre-1.0 协议漂移风险按既有纪律处理：文档记录确切版本，升级后重跑 P0 探针与 P3 冒烟。
- 验收条件：
  - 真机上已配对设备无需重新扫码，dsh 引擎可连接、列会话（分页）、在指定目录新建 `[测试]` 会话、发送文本并实时看到输出、打断运行、切换 model / reasoning_effort 并在下一轮生效、应答一次权限请求（若可触发）。
  - 列表显示与引擎能力一致：标题由客户端从 `cwd` 合成、线上摘要无任何时间字段，列表保持服务端返回顺序；UI 不暗示引擎提供了标题、时间或“最后活动时间”。
  - 打开历史会话显示明确“历史不回放，仅显示新活动”提示，不伪造空历史。
  - 断连后发送中的消息进入“结果待确认”，绝不自动重发；重连后状态对账。
  - 同一会话同时只允许一个在途 prompt 的限制在 UI 上表现为本地排队，不出现并发提交。
  - 现有 Codex / ZCode 引擎全量回归通过，行为不变。
- 发布要求与已有授权：版本号与 versionCode 在发布步按当时 main 递增确定；发布沿用既有商店流程与授权，时机由用户确认。

## 与 EngineClient 契约的映射

| 契约端口 | dsh ACP 映射 | 备注 |
| --- | --- | --- |
| `capabilities` | sessions=`Paged`，historyPaging=`false` | session/list 游标分页（`sessionListPageSize` 默认 100，可配置） |
| `sessions()` | `session/list` | 线上摘要**只有** `sessionId` / `cwd`；无 `title`、无任何时间字段（`createdAt` 仅服务端内部用于排序与游标，见下） |
| `sessions()` 排序 | 服务端按 `createdAt` 倒序（响应不含该值） | 游标是 `[createdAt, sessionId]` 的 base64url keyset，游标非法即 invalid params；客户端只保持返回顺序，不解码游标取时间 |
| `projects()` | 无对应面；由 `session/list` 的 `cwd` 去重合成虚拟目录，或直接平铺列表 | P0 后按现有 UI 契约定，不伪造引擎级项目 |
| `create()` | `session/new(cwd, mcpServers=[])` | cwd 手输 + 最近记录；服务端发布前校验绝对路径（`additionalDirectories` 必须空），错误原样透出 |
| `send()` | `session/prompt(contentList)` | 每会话一次一个 prompt：客户端本地串行排队；commandId 用 JSON-RPC 请求 id；完成由 prompt 响应（stopReason）判定 |
| `interrupt()` | `$/cancel_request` 通知（P3 F1 更正；原记 `session/cancel` 实测 -32601 不存在） | JSON-RPC 标准取消，requestId=在途 prompt 的请求 id；无在途 prompt 时无操作面 |
| `rename()` | 抛 `UnsupportedEngineQuery` | dsh 未实现 |
| `history()` | 返回空页 + UI 明示不回放 | 断连重连后同规则，不因重连假装有历史 |
| `close()` | `session/close` | 仅从本进程卸载会话，**不删磁盘**；close 后同一连接内 `session/list` 会再次列出该会话（见风险） |
| `choices()` / 设置 | `session/new` 返回的配置选项全量状态；修改走 `session/set_config_option`（`configId`=`model` / `reasoning_effort`），返回 `{configOptions: [...]}`（与 session/new 同包装） | 每会话粒度，改完以服务端返回状态刷新显示；model 选项 value 是 `["provider","model"]` 的 JSON 数组字符串，客户端按不透明字符串处理 |
| 审批 | `session/request_permission` → `allowed-once` / `rejected` | 线上 `optionId` 为 `allow-once` / `reject-once`；仅一次性，无“总是允许”。`outcome.outcome=="cancelled"` 时不是拒绝 |
| 时间线 | `session/update` 通知：agent_message_chunk、agent_thought_chunk、tool_call、tool_call_update、config_option_update、usage_update | 投影在 Kotlin 侧做（`EngineTimelineItem`），tool_call 映射现有单行折叠 UI；usage_update 一期忽略 |

以下字段名与行为已于核对 `dsh 0.2.2-rc.1` 包内实现时确认（`dsh-acp` / `dsh-acp-app` / `dsh-official-bundles`），G0 探针只需复核、不需重新发现：

- **`session/list` 无标题、无任何时间**：线上条目只有 `sessionId`、`cwd`（源码 `dsh-acp/lib/index.js` 的响应映射显式剥掉 `createdAt`，该值只用于服务端排序与游标）。`EngineSession.title` 需客户端合成（一期取 `cwd` 末段，空则以短 ID 兜底）；`updatedAtMillis` **无来源**：置 0 并在 UI 隐藏时间列，或仅对手机本机创建的会话用本地记录时间补充；不得解码游标内部结构伪造时间。列表保持服务端返回顺序（即创建时间倒序）；UI 不得暗示这是最后活动时间。
- **`session/list` 会隐藏已激活会话**：服务端过滤掉本进程内 active / activating / 已注册的会话，因此本连接刚 `session/new` 出来的会话不会出现在列表里；同一原因下 `session/close` 后的会话会重新出现（见风险）。
- **`resume` 不回放**：`session/resume` 只返回 `configOptions`，不推送任何历史 `session/update`；且要求 `cwd` 与持久化 header 一致，不一致直接 invalid params。这与“历史不回放”的验收一致。
- **`prompt` 单在途**：服务端对同会话第二个在途 prompt 直接报错 `a prompt is already in flight for this session`，客户端本地串行队列因此是必要条件而非优化。
- **图片能力**：`initialize` 时按配置的 provider/model 探测 `promptCapabilities.image`，仅在模型声明 image 输入且附件存储可用时为 `true`；为 `false` 时收到 image block 报错。实测：无凭据 test home 为 `false`，qwen 路由 + 视觉模型下为 `true`。一期据此仅控制入口显隐。
- **配置 patch 替换语义**：profile 用户层 `cordis.patch.yml` 中同 `id` 条目的 `config` **整体替换** bundle 层配置，不是合并。dsh-acp bundle 自带 `provider: deepseek-official, model: deepseek-v4-flash` 默认值；用户层只写 `sessionListPageSize` 会把 provider/model 抹掉，新会话将没有任何模型选择（探针实测）。部署时用户层必须写完整的 acp config。
- **凭据与 provider 路由**：`deepseek-official` 路由需要 DEEPSEEK_API_KEY（本机未配置，prompt 报错原文：`llm-deepseek: no API key for provider route "deepseek-official"; store DEEPSEEK_API_KEY through the credentials service (the web Models page …)`）。本机可用路由为 `qwen-token-plan-cn`（凭据在 `$DSH_HOME/.credentials.yaml` 凭据服务中，模型目录 21 项，含 deepseek-v3.2/v4-flash/v4.1-flash-1017/v4-pro/glm-5.x 等）。**P1 部署时 acp profile 必须显式配置本机实际可用的 provider/model**，不能依赖 bundle 默认值。
- **reasoning_effort 按 route 解析**：选项为 `["", "low", "high", "max"]`，`""` 表示 provider default；deepseek-official 默认 `high`，qwen 路由默认 `""`。选项集依赖所选模型，客户端只渲染服务端返回的选项。
- **切换模型失败要可恢复**：探针曾因 crash 把会话留在不可用模型（v3.2 → API 403 `Access to model denied`）导致后续 prompt 全部失败。App 端 set_config_option 成功后立即以服务端返回状态为准；失败时下次 prompt 用回原模型即可（每会话选择独立持久）。

### P0 实测记录（2026-11-11，dsh 0.2.2-rc.1）

探针 `scripts/dsh/probe.py`，证据目录 `~/.local/state/pockethelm/dsh/probe-2026111*/`（不入库）。三轮：

1. **无凭据协议遍**（probe-20261111-013502，14 步全绿）：initialize protocolVersion 1，`sessionCapabilities` 仅 `close/list/resume`（无 delete/fork），`authMethods: []`；`session/new` 无凭据可创建；列表隐藏本进程活跃会话；`itemKeys` 线上仅 `["cwd","sessionId"]`；非法 cursor `-32602 Invalid params: session/list cursor is invalid`；resume 仅返回 configOptions、4s 窗口 0 回放；cwd 不匹配 `-32602 session cwd does not match: <path>`；close 后会话重现（卸载非删除）；close-all 后三者按 createdAt 倒序可见；stdin EOF 退出码 0。
2. **分页遍**（probe-20261111-014530，15 步全绿）：profile patch `sessionListPageSize: 2` 后 12 个持久会话分 6 页走完 keyset 闭环，无重复、无遗漏、顺序 createdAt 倒序；同时确认 patch 替换语义（见上）。
3. **真实回合遍**（probe-20261111-015114，14 步全绿）：qwen-token-plan-cn 路由 + `deepseek-v4.1-flash-1017`（用户既有 plan 凭据，最便宜 flash 档，单轮"回复 ok"成本 < $0.001，费用依据见风险节）；`stopReason: "end_turn"`，updates 序列 `agent_message_chunk → usage_update`；set_config_option 切换/恢复闭环（21 模型目录）；`promptCapabilities.image: true`。

未在 E2E 触发、按计划转移的项目：`session/request_permission`（默认预设未触发，P3 真机再验，ACP 客户端需实现该 server→client 请求的应答通道）。单在途 prompt 拒绝原计划移交 P2 假服务，但 review 复测轮（probe-20261111-063014）中"数数"任务在途窗口足够长，第二个 prompt 实测收到 `-32602 Invalid params: a prompt is already in flight for this session`，E2E 断言已通过，P2 假服务测试仍保留作为确定性覆盖。

### P0 review（2026-11-11）

#### R1 expected-error 状态掩盖断言失败

- 状态：已关闭。
- 位置：`scripts/dsh/probe.py` `Probe.step`。触发条件：三个反向断言步骤（invalid-cursor / resume-cwd-mismatch / prompt-no-provider）中服务端错误地**接受**非法输入时，步骤内 `require` 抛 ProbeFailure 被标为 `expected-error`，不计入 failed，探针退出 0。影响：反向断言失效被静默掩盖（本轮三跑未实际触发，掩盖路径存在）。
- 修复验收要求：删除 expected 机制，失败口径只认 `error`；重跑全绿。
- 修复与验证：`step` 去掉 expected 参数，负面步骤的预期内化在函数内（拒绝→返回 payload=ok；接受→require 抛错=error）；`grep -c expected-error` = 0；协议遍复测（probe-20261111-062955）14 步全绿。
- Codex 复查结论：掩盖路径消除，语义正确。

#### R2 set_config 切换生效只记录不断言

- 状态：已关闭。
- 位置：`_set_config`。触发条件：`set_config_option` 成功返回但 `currentValue` 未变化。影响：切换失效静默通过——与 v3.2 事故教训（切换后必须核对）直接冲突。
- 修复验收要求：改为 `require` 并在真实路由下复测。
- 修复与验证：已改 `require`；真实回合遍复测（probe-20261111-063014）set-config-option 步骤通过（qwen 路由 21 模型目录，切换/恢复闭环）。
- Codex 复查结论：断言恢复，路径实测。

#### R3 wire.jsonl 与 stdin 跨线程写入无锁

- 状态：已关闭。
- 位置：`AcpClient._record` / `_send_raw`（reader 线程回 server 请求与主线程 request 并发）。影响：极端时证据文件行交错或 stdin 帧交错。本轮未观察到（46/46 行可解析），属证据完整性预防修复。
- 修复验收要求：加 `_io_lock`，且不得引入重入死锁；复测 wire 逐行可解析。
- 修复与验证：`_io_lock` 保护日志帧与 stdin 写；首次修复曾引入 `_send_raw` 持锁调 `_record` 的重入死锁，review 时当场发现并改为内联帧构造；复测 wire.jsonl 72/72 行可解析。
- Codex 复查结论：锁正确（单一临界区，不自嵌套）。

#### R4 boot 固定 10s 等待代替完成判断

- 状态：已关闭。
- 位置：`_boot`。违反全局约定"不用固定 sleep 替代完成判断"；真正就绪门是 initialize 响应。
- 修复验收要求：改为有界早期退出检测 + initialize 作为就绪门；boot 步骤时间显著下降且全绿。
- 修复与验证：早期退出检测窗口 2s（诊断用），就绪由 initialize 响应把关；复测 boot 10.0s → 2.0s，全绿。
- Codex 复查结论：符合约定。

#### R5 记录性限制（不修）

- `--provider` 派生的 `apiKeyEnv` 名仅对 `qwen-token-plan-cn` 验证过；真实密钥来自凭据服务（`.credentials.yaml`），`apiKeyEnv` 是惰性回退。P1 部署配置直接写明实际 provider 名。
- 探针对所有 server→client 请求回 `-32601`：真实回合若触发 `request_permission` 等于自动拒绝；属 P0 边界，P3 真机验证应答通道。
- P0 记录中的三轮证据目录为修复前运行；review 复测证据为 `probe-20261111-062955`（协议遍）与 `probe-20261111-063014`（真实回合遍，含 E2E 并发拒绝实测）。

## 分阶段实施与验证

每阶段验证门（G0–G3）通过才进入下一阶段。证据统一存 `.local/state/pockethelm/dsh/`（不入库），含命令、原始 stdout/stderr、dsh 与 ACP SDK 版本、时间戳。

### P0 协议探查与锁定（无产品代码）

- 新增 `scripts/dsh/probe.py`：以子进程启动 `dsh --profile acp`，`DSH_HOME` 指向专用测试目录（如 `~/.local/state/pockethelm/dsh/test-home`），执行 initialize → session/new → 短 prompt（“回复 ok”）→ 收集 session/update → cancel → session/list（验证分页与摘要字段）→ set_config_option → resume（验证不回放）→ close → 再次 session/list（确认 close 后会话重新出现、仅卸载未删除），全程按行记录 wire transcript。
- 探针同时记录：initialize 返回的方法能力面（确认 dsh 未实现 delete/fork）、图片 prompt 是否公布、`session/list` 摘要的实际字段（确认线上只有 `sessionId`/`cwd`，`createdAt` 不在响应中）、request_permission 的实际触发条件（默认权限预设是否自动放行 bash）。
- 探针需额外覆盖以下几项已从源码确认、但仍需在真实链路复核的行为：
  - `session/list` 是否隐藏本连接已激活的会话；`session/close` 后在同一连接内该会话是否重新出现（决定 P3 清理的如实描述与残留会话清单）。
  - `session/resume` 的 `cwd` 一致性校验对客户端的要求：目录不存在或已移动时的错误原文，供 UI 原样透出。
  - 同会话并发第二个 prompt 的报错原文，用于断言客户端本地队列确实避免了该错误。
  - `config_option_update` 通知的实际推送时机，以及 `set_config_option` 返回的全量状态结构（`model` 与 `reasoning_effort` 的选项形状）。
  - `initialize` 在未登录或 provider 不可用时的失败表现（凭据缺失可比“权限无法触发”更早暴露问题）。
- G0 通过标准：探针对 dsh `0.2.2-rc.1` 全绿；上表“映射”栏按实测修订并冻结为本文档基线；不确定项列入“风险”。

### P1 服务端路由与部署（开发机）

- `scripts/dsh/install.py`：生成固定 argv 启动器 `~/.local/share/pockethelm/dsh/acp-entry`（bash，`exec <配置的绝对 dsh 路径> --profile acp`，可固定 `DSH_HOME`），写入私有部署配置 `engineEndpoints` 的 `pockethelm-dsh-v1`（`scripts/zcode/install.py` 的 dispatcher 已支持 extra routes，名称匹配现有校验 `pockethelm-[a-z0-9-]+-v[0-9]+`）。dsh 绝对路径来自 deployment.json，不猜 nvm 路径；node 升级后需更新配置并重装。
- 开发机侧配置 acp profile 的 provider/model。**`acp` 是内置 profile 模板**（`dsh-base` + `dsh-acp-app`，见 `@deepseek-ai/dsh-official-bundles` 的 `PROFILE_TEMPLATES`），首次以可写 `DSH_HOME` 运行 `dsh --profile acp` 时自动生成 `~/.dsh/profiles/acp/`（`package.json`、空的用户层 `cordis.patch.yml`、`pnpm-workspace.yaml`），**不需要手工创建目录或文件**；正确做法是先跑一次裸 `dsh --profile acp` 完成初始化，再在生成的用户层 `cordis.patch.yml` 里写 provider/model 覆盖。凭据留在开发机既有 dsh 登录态，不下发手机。
  - 注意 `DSH_HOME` 不可写时初始化直接失败；探针用专用测试 home 时同样会生成一套独立 profile，测试 home 与开发机登录态互不影响（各自独立的凭据与 session 目录，这是有意的隔离）。
- G1 通过标准：以跳板设备账号经 SSH 原路径执行 `pockethelm-dsh-v1` 完成 initialize 握手（复用 P0 探针加 `--via-jump`）；未知命令仍退出 64；`python3 scripts/probe.py`（Codex）与 `python3 -m unittest discover -s scripts/zcode` 回归全绿，证明既有入口未受影响。

#### P1 实施与 G1 实测记录（2026-11-15，dsh 0.2.2-rc.1）

- 实现：`scripts/dsh/install.py`（launcher 生成带 node PATH 注入；acp profile 首跑初始化；managed 标记保护的用户层 patch，手工编辑需 `--force`；engineEndpoints 精确校验并打印待加片段，不改私有配置；经 importlib 复用 `scripts/zcode/install.py` 的 dispatcher 重写，Codex/ZCode 路由保留）。探针新增 `--forced-command`：模拟 sshd forced-command 执行（`SSH_ORIGINAL_COMMAND=pockethelm-dsh-v1` + exec 已部署 dispatcher），跑最小只读握手（version/boot/initialize/list-first-page/eof），不在真实 home 创建会话。
- **G1 链路口径说明**：手机设备路径的认证密钥在手机上，开发机侧无法完整发起；本阶段以 forced-command 环境等价模拟覆盖 dispatcher→launcher→dsh acp 全链路，SSH 传输层由 P3 真机验证覆盖。文档 G1 原文的“经 SSH 原路径”按此口径落实。
- 部署事实：私有 deployment.json 增加 `dsh` 节（binary=本机 nvm 绝对路径、provider=qwen-token-plan-cn、model=deepseek-v4.1-flash-1017）与 `engineEndpoints`（`pockethelm-dsh-v1` → `~/.local/share/pockethelm/dsh/acp-entry`），保持 0600；`~/.dsh/profiles/acp/` 由安装器首跑初始化，用户层 patch 为 managed 完整配置；dispatcher 三路由并存（zcode / dsh / codex-legacy）。
- G1 实测（证据 `~/.local/state/pockethelm/dsh/g1-forced-command/`）：forced-command 探针 5 步全绿（initialize 1.67s；真实 home 列表第一页 7 个会话，线上 itemKeys 仅 `cwd`/`sessionId`；stdin EOF 退出码 0）；`SSH_ORIGINAL_COMMAND=pockethelm-bogus-v1` → stderr 提示 + 退出 64；`python3 -m unittest discover -s scripts/dsh` 10/10 通过；`python3 -m unittest discover -s scripts/zcode` 78/78 通过；`python3 scripts/probe.py` 本地 PASS；`--via-jump` 经 admin→跳板→开发机真实 SSH 链路 PASS（dispatcher 重写后 legacy Codex 路由不受影响）。

### P2 Android 引擎客户端

- 新增 `engines/dsh/`：ACP 换行分帧 JSON-RPC 编解码 + `DshEngineClient`（按上文映射实现，含本地 prompt 串行队列与“结果待确认”接线）+ `DshViewModel` / `DshScreen`（按 ZcodeScreen 模式裁剪：无额度区、无重命名、无目录浏览器；保留实验标记「DeepSeek · 实验」）。
- 注册：`BuiltinEndpoints` 增 `Dsh`（framing=`JsonLines`，command=`pockethelm-dsh-v1`）；`BuiltinEngines` 增 `DshHost` 与 UI 槽位。不改 Codex/ZCode 内部。
- G2 通过标准（自动化）：
  - 新增 JVM 测试用假 ACP 服务覆盖：分帧与通知解码、列表分页、创建、发送回执/去重/断连不重发、本地队列串行、打断、配置选项读写、权限请求应答、时间线投影顺序、历史空页语义。
  - 既有全部 JVM 测试与 Python 套件通过；记录通过/失败/跳过数与日志位置。

#### P2 设计方案（已评审，2026-11-15；评审记录见 Review 节 R1–R12）

**代码布局**（新增 `engines/dsh/` + 应用层文件，均不改 Codex/ZCode 内部）：

- `engines/dsh/DshModels.kt`：`DshSession`（EngineSession 实现；title=cwd 末段合成、空则短 ID 兜底，updatedAtMillis=0）、`DshConfigOptions`（session/new / resume / set_config_option 返回的选项全量解析；model 的 value 是 `["provider","model"]` JSON 数组字符串，按不透明字符串处理）、`DshInitializeResult`（agentInfo.version、promptCapabilities.image、sessionCapabilities）、`DshPermissionRequest`（rawId 原样保存供回显应答）。
- `engines/dsh/AcpUpdates.kt`：`session/update` 通知解码 + 时间线投影（纯 Kotlin，可 JVM 测试）；`session/request_permission` 请求解码与应答编码。
- `engines/dsh/DshEngineClient.kt`：EngineClient 实现 + dsh 原生扩展（握手/resume/setConfigOption/closeSession）。**每连接一个实例**（构造注入连接级 CoroutineScope 与 onTurnOutcome 回调），不像 Zcode 每次调用新建。
- `engines/dsh/DshOutbox.kt`：发送事务与本地串行队列**唯一**状态机（纯 Kotlin，可 JVM 测试；不引入 EngineSessionController——理由见 Review R2）。
- `DshViewModel.kt` / `DshScreen.kt`：按 ZcodeViewModel/ZcodeScreen 模式裁剪（无额度区、无重命名、无目录浏览器、无轮询——dsh 全推送）。
- `Protocol.kt`：`RpcClient.call` 增加可选 `onDispatched: (() -> Unit)?`（默认 null；在写临界区 `flush` 成功、`written.set(true)` 之后、`synchronized(writeState)` 块内同步调用，非阻塞）。加性改动，现有调用方不受影响（R1）。
- 注册：`BuiltinEndpoints.Dsh`（id=`dsh`、framing=`JsonLines`、command=`pockethelm-dsh-v1`）、`BuiltinEngines` 增 `DshHost` 与第三 UI 槽位、`MainActivity` 增 `DshViewModel`。引擎标签 `DeepSeek · 实验`。

**连接与握手**：`SshTransport` + endpoint Dsh → `RpcClient(input, output, onEvent, onClosed)`（复用现有 JSONL 分帧与写入保护）。握手不走 `RpcClient.initialize()`（Codex 专有形状），直接 `call("initialize", {protocolVersion:1, clientCapabilities:{}})`，校验返回 `protocolVersion==1`；`agentInfo.version` 存入连接状态；ACP 无 `initialized` 通知，不发。

**EngineClient 契约映射（实现口径）**：

- `capabilities = EngineReadCapabilities(Paged, false)`；`operations = {Create, Send, Interrupt}`。
- `sessions(query)`：`session/list`（有 cursor 传 cursor；ACP 无 limit 参数，limit 语义为“服务端决定”，客户端忽略）；条目只有 `sessionId`/`cwd` → `DshSession`；保持服务端返回顺序（updatedAt 全 0 时稳定排序即原序）；`nextCursor` 透传为 `SessionCursor`。非法游标的服务端错误原样透出。
- `projects()`：返回空目录（不伪造引擎级项目）；列表平铺，空列表显示明确空态文案。
- `create()`：`session/new {cwd, mcpServers:[]}`；title 必须为空；路径校验错误原样透出；返回 sessionId + configOptions。
- `send()`（**两段式**，R1/R12）：`beforeDispatch()`（VM 持久化 pending send 记录）**先于**写帧 await 完成 → 连接级协程 `rpc.call("session/prompt", …, timeout=30min, onDispatched=…)` → `send()` 仅等待“写完成”信号，返回 `EngineReceipt(Accepted)`（runId 恒空，dsh 无 run 概念）。回合结果由后台协程异步结算并经 onTurnOutcome 回调 VM。写完成前失败（`written.await()` 抛出）→ send() 上抛 → FAILED（明确未送达）；写完成后 IOException/超时/断连 → UNCERTAIN（R12）。
- `interrupt()`：`session/cancel {sessionId}`（runId/commandId 仅占位）；独立请求不被在途 prompt 阻塞；取消后 prompt 以 stopReason=cancelled 结算。
- `rename()` / `choices()`：`UnsupportedEngineQuery`（模型目录是会话级，非全局面）。
- `history()`：恒空页（items=[], next=null）；“历史不回放”提示由 UI 层展示。

**stopReason 结算映射**（R4 定稿；dsh 0.2.2-rc.1 实测取值域仅 `end_turn`/`max_tokens`/`cancelled`，无 `refusal`；harness 的 blocked/error 被压平为 `end_turn`，需客户端防御）：

| stopReason | 气泡终态 | 文案 | 自动出队下一条 |
| --- | --- | --- | --- |
| `end_turn` 且本轮有输出（message/tool 任一） | ACCEPTED | 已完成 | 是 |
| `end_turn` 且本轮零输出 | ACCEPTED | 已结束，无输出 | 否（error/blocked 压平防御） |
| `cancelled` | ACCEPTED | 已中断 | 否（用户要求停止） |
| `max_tokens` | ACCEPTED | 输出达到长度上限 | 否（截断，由用户决定续发） |
| 未知值 | UNCERTAIN | 结果待确认（原文标注） | 否 |
| JSON-RPC error（-32602 等） | FAILED | 服务端原文 | 否 |

“本轮有无输出”由通知路由在派发→结算窗口内按会话标记。`cancelled`/`max_tokens` 真实报文 P3 真机补证；零输出判定为纯客户端防御分支。

**dsh 原生扩展**（不经引擎中立契约）：`resume(ref)`（session/resume，cwd 取自 ref；cwd 不匹配错误原样透出）、`setConfigOption(ref, configId, value)`（返回的 configOptions 全量刷新显示，并断言 currentValue 已变化——R2 教训内化）、`closeSession(ref)`。

**会话生命周期**：ViewModel 维护本连接 `activeIds`（new/resume 成功加入，close 成功移除）与打开去重（同一会话 resume 在途时不重复发起，R8）。打开列表会话：不在 activeIds → resume（首入显示“历史不回放，仅显示新活动”横幅）；在 activeIds → 本地重选。返回列表（back）：无在途 prompt → 后台 close（fire-and-forget，call timeout 30s，失败仅记录；R9）；有在途 prompt → 不 close，保持挂载继续接收更新。断开连接：不做显式 close（stdin EOF → dsh 进程退出，会话自然卸载）；重连后 activeIds 清空，全部按列表 resume 语义处理。

**发送事务与本地串行队列（DshOutbox，唯一状态机）**：每会话状态 IDLE / IN_FLIGHT(commandId) + FIFO 本地队列；**同会话必串行、跨会话可并发**（dsh 服务端仅限制同会话单在途）。IN_FLIGHT 时新消息入队（UI 显示“本地排队”行，复用现有折叠行样式，只读）；IDLE 时立即派发。派发流程：vault 持久化 pending → 写帧 → ACCEPTED-回执（发送中气泡）→ 异步结算（上表）→ 按表自动/暂停出队（仍连接且会话仍打开时）。断连：已派发未结算 → UNCERTAIN 保持；未派发队列项 → FAILED（receipt“连接断开，未发送”），不回填草稿。UNCERTAIN 以顶部常驻横幅 + 会话内气泡呈现，仅用户“我已核对”手动解除（dsh 无 command/query，无法自动对账；重连不自动清除）。Outbox 记录以 commandId 为主键，重复完成回调只结算一次；气泡复用 `OutgoingLedger` + `OutgoingMessage`。

**通知路由与时间线投影**：`onEvent` 按 method 分派。`session/update` 按 `params.sessionId` 路由到对应会话的投影缓冲（未打开的活跃会话也缓冲，上限 500 条，切回可见；投影顺序=到达顺序）：

- `agent_message_chunk{messageId, content.text}` → 按 messageId 累积，kind=`agentMessage`；
- `agent_thought_chunk` → 同上累积，kind=`reasoning`；
- `tool_call{toolCallId, title, kind, status, rawInput}` → 新建单行折叠卡（复用 kind=`mcpToolCall` 的“工具调用”行），text=title+rawInput 紧凑 JSON，status 原样（in_progress 显示进行中）；kind 仅影响展示，不进持久化 key；
- `tool_call_update{toolCallId, status, content[]}` → 原位更新同一 toolCallId 行：status 替换、content 各块 text 追加；
- `config_option_update` → 刷新该会话配置显示；`usage_update` → 忽略（一期）；
- 未知 `sessionUpdate` 种类 → 保留原始 JSON 单行卡片（向前兼容 pre-1.0 漂移）。

`session/request_permission`（server→client 请求）：解码 options（线上 optionId 为 `allow-once`/`reject-once`）；卡片按钮 允许一次/拒绝（其他 optionId 原样显示）；应答 `respond(rawId, {outcome:{outcome:"selected", optionId}})`；关闭卡片 → `respond(rawId, {outcome:{outcome:"cancelled"}})`，cancelled 不记为拒绝；应答只发一次（sent 后按钮禁用）。

**重连恢复**：无轮询。重连后刷新列表第一页；已打开会话 → resume 重挂（失败显示错误并保留已显示内容）。resume 后时间线不重置：保留本次 App 内已见条目继续追加（横幅说明“历史不回放”）。草稿按会话存 vault；最近使用路径存 vault（≤8 条，来自列表 cwd 与本机创建记录），供新建对话框快速选择。不接 ResumeCache（无可回放历史，时间线仅本次连接可见内容）。

**UI（DshScreen）**：列表页 `WorkspaceListPage` 平铺（title=cwd 末段、updatedAt=0 → 不显示时间与相对时间，符合“UI 不暗示时间”验收；status 仅本地已知：在途=执行中）。新建对话框：手输绝对路径 + 最近路径，无标题输入。聊天页：`ChatRunHeader`（运行状态=本地在途判断）、`ChatTimeline`（hasMore 恒 false，无“加载更早”）、`ChatComposer`（无 steer 开关；无图片入口——一期固定 canAttach=false，`promptCapabilities.image` 仅记录待二期）。设置 sheet：model 分组下拉 + reasoning_effort 下拉；切换即 set_config_option 并以返回状态刷新；文案“切换后下次发送生效”。权限：横幅 + sheet。UNCERTAIN 顶部常驻横幅。

**测试（JVM）**：

- `DshEngineClientTest`（fake RpcEndpoint，仿 EngineClientContractTest.Wire）：initialize 校验、列表分页与游标透传、非法游标错误透出、创建参数与错误透出、send 参数形状与两段式时序（**持久化回调先于 wire 写入**的顺序断言，R3；**写完成前失败 → FAILED**，R12）、stopReason 五分支+未知值（R4 定稿表）、cancel/close/resume/set_config_option 参数与返回解析（含 set 后 currentValue 断言）、history 空页、choices/rename 抛 Unsupported、跨引擎 ref 校验先于任何 RPC。
- `AcpUpdatesTest`：各 update 种类解码与投影顺序、chunk 累积、tool_call_update 原位更新、未知种类兜底、permission 解码与应答编码（selected/cancelled）、cancelled 不映射为拒绝。
- `DshOutboxTest`：同会话串行（第二条入队不并发）+ **跨会话并发**断言（防后人误加全局单锁，R2）、end_turn 自动出队、cancelled/max_tokens/未知不自动出队、error→FAILED、写前失败→FAILED、写后 IOException→UNCERTAIN、断连未派发→FAILED、UNCERTAIN 不自动重发、commandId 去重。
- `ProtocolTest` 增补：onDispatched 在 flush 成功后触发、abandon 后不触发（R1 实现位要求）。
- RpcClient 分帧已由 ProtocolTest 覆盖，ACP 层不重复造分帧测试。全量 JVM 回归 + Python 套件（scripts/dsh、scripts/zcode、scripts/probe.py）。

**明确不做（一期）**：图片入口（即使 image=true 也不显示，能力值仅记录）、全局模型目录、目录浏览器、重命名、额度、服务端队列操作、usage 展示、ResumeCache。

#### P2 实施与 G2 实测记录（2026-11-15）

- 实现（分支 `feat-dsh-acp-engine`）：新增 `engines/dsh/`（`DshModels.kt` / `AcpUpdates.kt`（AcpProjection）/ `DshOutbox.kt`（唯一串行状态机 + settleDshTurn）/ `DshEngineClient.kt`（两段式 send））、`DshViewModel.kt`、`DshScreen.kt`；共享文件加性改动：`RpcEndpoint.call`/`RpcClient.call` 增 `onDispatched`（写临界区 flush 后同步调用）、`ChatComposer` 增 `insertAvailable`（dsh 隐藏插入开关）；注册 `BuiltinEndpoints.Dsh`（JsonLines / `pockethelm-dsh-v1`）与 `BuiltinEngines` 第三槽位（标签 DeepSeek · 实验）。测试新增 `DshEngineClientTest` / `AcpUpdatesTest` / `DshOutboxTest`，`ProtocolTest` 增 2 个 onDispatched 用例，3 个既有 RpcEndpoint fake 同步签名。
- G2 自动化（2026-11-15）：JVM 全量 `./gradlew :app:testDebugUnitTest` **186 通过 / 0 失败 / 1 跳过**（跳过项 SshIntegrationTest，无 SSH 环境时既有基线即跳过）；`python3 -m unittest discover -s scripts/dsh` 10/10；`-s scripts/zcode` 78/78；`python3 scripts/probe.py` PASS；`:app:assembleDebug` 构建通过。结果文件 `android/app/build/test-results/testDebugUnitTest/`。
- 与设计的偏差记录：a) 权限 sheet 的关闭仅收起视图（横幅保留），应答 cancelled 走显式按钮，避免误触取消在途回合；b) R17 维持“断连时在途一律 UNCERTAIN”（与验收原文一致，方向保守），未给 outbox 增加写帧完成回传；c) R20 已知缺口：DshViewModel 无 JVM 直接测试（与 ZcodeViewModel 同口径），VM 路径由 P3 真机覆盖。
- 真机（P3）：按用户指示本轮不做，待后续执行。


### P3 SSH 链路冒烟与真机验证

- `scripts/dsh/probe.py --via-jump --run-turn`：经真实跳板路径完整跑一轮新建 `[测试]` 会话 → 发送 → 中断 → close。
- 新增 `DshDeviceIntegrationTest`（仅测试 APK），经统一入口 `scripts/android/device_test.py` 执行：复用既有配对连接 dsh 引擎，列会话、在固定测试目录新建 `[测试]` 会话、以已核实费用的最便宜可用模型发送最少短消息、实时输出与打断、切模型档位、应答权限（若 P0 确认可触发）、close 清理。
- 清理边界如实记录：dsh ACP 无删除能力，`session/close` 只把会话从当前进程卸载、**不删磁盘**，测试会话在重连后的列表中仍会出现，标注 `[测试]` 供人工识别；不静默报“已删除”，也不因同一连接内暂时看不到该会话就报“已清理”。
- G3 通过标准：instrumentation 报告 `OK (N tests)`、预期数量与退出状态核对；截图/日志入 `.local/`；Codex/ZCode 各做一次最小真机回归（连接 + 列表刷新）。

#### P3 实施记录（2026-11-15，进行中）

- **F1 重大发现：`session/cancel` 不存在（已修复）**。via-jump 真实链路实测 `session/cancel` 返回 `-32601 Method not found`——P0 从源码推断的映射错误。核实 `@agentclientprotocol/sdk` 与 dsh-acp：取消是 JSON-RPC `$/cancel_request` 通知（params.requestId=在途 prompt 的请求 id，dsh-acp requestSignal 触发 cancelPrompt，interrupted→cancelled）。App 修复：`onDispatched` 改为携带请求 id，`RpcEndpoint` 增 `writeNotification`，`DshEngineClient.interrupt` 改发 `$/cancel_request`（无在途时 no-op）；probe 与 JVM 测试同步（189/0/1）。映射表 interrupt 行按此修正（上文表格已更正为原始 P0 表述的反面——以本节为准）。
- **via-jump 全链冒烟（G3 前半）**：`scripts/dsh/probe.py --via-jump` 9 步全绿（证据 `~/.local/state/pockethelm/dsh/p3-viajump-20261115-214424/`）：真实 admin→跳板→dispatcher→launcher→dsh 链路；initialize v1；真实 home 列表 15 会话；`[测试]` 新建；模型守卫确认 flash 最便宜档；真实回合 end_turn（agent_message_chunk 流式）；**`$/cancel_request` → `stopReason: "cancelled"` 首次真实报文补证（P0 转移项落地）**；close 后列表重现；EOF 退出 0。上一轮失败运行残留一个 `[测试]` 会话（d38c5ff6，dsh 无删除，已知）。
- **真机测试已就绪**：`DshDeviceIntegrationTest`（配对连接→平铺列表→固定目录 `/tmp/pockethelm-dsh-p3` 新建 `[测试]` 会话→模型守卫→真实回合 `POCKETHELM_DSH_OK`→长任务+本地排队→`$/cancel_request` 打断→暂停队列显式续发→reasoning_effort 切换→close-on-back 重现→重开且投影保留（D10 回归））+ `EngineSmokeDeviceTest`（Codex/ZCode 连接+列表最小回归）。签名 release + androidTest APK 已构建并核验（同签名 54c2508d…、非 debuggable、39/0.4.29）。
- **阻塞解除与固定端口**：2026-11-16 手机回网；按新约定改用固定无线 ADB `192.168.31.129:5555`（直连即通，root/权限基线由入口重放核验）。
- **F2 真机发现（blocker，已修复）：请求帧缺 `jsonrpc` 成员**。首轮真机运行 dsh 连接中断（Codex/ZCode 同批通过，证明通道无恙）。对 launcher 做临时双旁路诊断（stdin/stdout/stderr 落盘 `/tmp/dsh-p3-diag/`，事后 `scripts/dsh/install.py` 已恢复正式 launcher）：手机发出的 initialize 帧为 `{"id":"1","method":...}`——`RpcClient.call` 从未写 `"jsonrpc":"2.0"` 成员；Codex 服务端宽容、ZCode 桥接自行解析，唯独 ACP SDK 严格按 JSON-RPC 2.0 校验 → `-32600 Invalid request` 且响应 `id:null` 无法关联 → App 挂起至连接失败。修复：`RpcClient` 全部出站帧（call/respond/initialized/writeNotification）补 `"jsonrpc":"2.0"`；新增 `ProtocolTest.requestFramesCarryTheMandatoryJsonRpcMember` 防回归；JVM 全量 190/0/1。
- **G3 真机验证通过（2026-11-16，`OK (3 tests)`，25.15s，逐项 STATUS_CODE 全 0）**：`DshDeviceIntegrationTest.pairedDshFullFlow`——真实配对连接（agentVersion 非空）、平铺列表、固定目录 `/tmp/pockethelm-dsh-p3` 新建 `[测试]` 会话、flash 最便宜档守卫、真实回合流式输出 `POCKETHELM_DSH_OK`、长任务在途本地排队、**`$/cancel_request` 真机打断（receipt 已中断）**、暂停队列显式续发（receipt 已完成）、reasoning_effort 高/默认往返切换（服务端 currentValue 断言）、close-on-back 后列表重现、重开 resume 且投影保留（D10 真机回归）。`EngineSmokeDeviceTest`——Codex、ZCode 连接+列表刷新最小回归各 1 项通过（验证 jsonrpc 帧改动对既有引擎零回归）。证据：`~/.local/state/pockethelm/dsh/p3-device/instrument-final.txt`（及两轮失败复跑 instrument*.txt、`/tmp/dsh-p3-diag/` 诊断、`p3-device/list-after/`）。
- **残留如实记录**：dsh 无会话删除，真实 home 列表从 15 增至 18，均为 cwd=`/tmp/pockethelm-dsh-p3` 的 `[测试]` 会话（含两轮失败复跑各创建的会话），供人工识别；`/tmp/pockethelm-dsh-p3` 与 `/tmp/dsh-p3-diag` 为本机临时产物。测试包已由入口自动卸载，权限基线与正式 App 数据保留。

### P4 文档与发布

- README 增「DeepSeek dsh 集成」章节（部署步骤、能力边界、版本锁定）；SECURITY.md 增边界说明（ACP 面等同开发账号全权，与 Codex/ZCode YOLO 同级）。
- 版本递增、release 构建、`apkanalyzer manifest debuggable` 与签名核验、上传商店并验证索引与下载包（沿用既有授权与流程，发布时机经用户确认）。
- G4 通过标准：商店版本、索引与实际下载包哈希一致，发布记录回写本文档。

#### P4 实施记录（2026-11-16）

- **发行复验期间发现并修复 F3（close/刷新竞态）**：back() 原 fire-and-forget close 后立即同步 loadSessions()，列表读取在服务端与 close 竞态——active 会话被隐藏，退出的会话不进列表（上一轮通过属时序运气；本轮 instrument-0.4.30.txt `relisted` 超时复现，靠测试新加的步骤标签+状态快照定位）。修复：loadSessions() 移入 close 协程成功路径之后。**R27（已知取舍）**：loadSessions 的在途守卫（listJob 活跃时直接 return）在并发刷新时可能丢弃 close 后的补偿刷新，风险低（在途结果多已含该会话），下轮可改 pending 标志补偿。
- **dsh 发行复核（R26/R27）**：R26（blocker）README/SECURITY 版本口径陈旧（首行 0.4.18、ZCode 段 0.4.1/11、SECURITY 标题 0.2.x）——按本次交付一并修正为 0.4.30 / 去版本化 / 改"自 0.4.1 起"；R27 记录如上；竞态修复与文档事实性复核全部通过，评审明确"修正后直接提交上传，无需回复核"。
- 发行产物：`app-release.apk` SHA-256 **aff2bf2484b30f9cb5bbe252c8f7f24dd97edefbdcbf96829fa62abfa4501126**，versionCode 40 / versionName 0.4.30，签名 54c2508d… 不变，badging 正常（icon 无 422 风险）、非 debuggable。JVM 190/0/1；129 以该包安装（哈希一致）复跑三类真机 **OK (3 tests)**（证据 `~/.local/state/pockethelm/dsh/p3-device/instrument-0.4.30-final.txt`）。

### 二期候选（本次不做）

历史回放（评估 dsh `session-persistence`/`session-projection` 公开包做只读导出助手，或等待上游 ACP 回放能力）、额度展示、重命名（2026-11-15 设计回看 D15：可提前做客户端本地别名，存 vault）、图片实发、目录浏览器、跨引擎统一队列语义。

## 风险与既定取舍

- dsh pre-1.0 协议漂移：锁定 `0.2.2-rc.1`，升级必须重跑 G0/G3；映射表即回归基线。
- 每会话单在途 prompt：与 Codex/ZCode 服务端原生队列不同，一期用客户端串行队列模拟，断连时队列中未提交项保留为草稿语义。
- 权限请求可能无法稳定触发（默认预设或自动放行）：E2E 触发不了则以假服务单测 + 受控 profile 配置强制触发一次，证据中如实区分。
- 无会话删除：真机测试残留 `[测试]` 会话，已知且接受；后续若 dsh 实现 ACP delete 再补清理。注意 `session/list` 会过滤掉本进程内已激活的会话（含刚 `session/new` 的），因此“列表里没看到”不等于“已清理”——清理结论一律以重连后的列表为准。
- 无任何时间字段：`session/list` 线上摘要不含时间（`createdAt` 仅服务端内部使用），本引擎列表只能保持服务端顺序、无法显示或本地重排会话时间，与 Codex/ZCode 的“最近活动”排序及现有会话时间戳展示不齐平。这是引擎能力缺口，不在客户端伪造，UI 文案与降级形态需与排序口径一致。
- 会话标题为客户端合成：无服务端 title，一期取 `cwd` 末段；同一目录下多个会话标题会重复，需在 UI 上以时间或其他字段区分，不伪装成引擎级标题。
- 待确认：`session/request_permission` 的 `cancelled` 结局与“用户拒绝”语义不同（前者是请求被取消），客户端应答映射需分别处理，避免把取消记为拒绝。
- nvm 路径漂移：部署配置持有绝对路径，文档注明 node 升级影响。
- 测试费用依据（2026-11-11 WebSearch）：deepseek-v4-flash 档 off-peak 约 $0.15/M input、$0.60/M output（高峰约 2 倍），为 DeepSeek 各档中最低价档位；探针/真机每轮提示词仅"回复 ok"级别（几百 token），单轮成本 < $0.001。qwen-token-plan-cn 路由走用户既有 token plan 额度。

## 实现与验证

- 改动摘要与关键文件：P0 新增 `scripts/dsh/probe.py`（ACP 换行分帧 JSON-RPC 客户端 + 14 步探针：initialize/创建/列表分页/配置切换/resume/close/prompt/EOF 退出，支持 `--run-turn`、`--provider/--model`、`--page-size`、`--keep-home`，证据落盘 `~/.local/state/pockethelm/dsh/`）；任务文档映射表按实测修订。P1 新增 `scripts/dsh/install.py` 与 `scripts/dsh/test_install.py`，探针加 `--forced-command` 模式。P2 新增 `engines/dsh/`（DshModels / AcpUpdates / DshOutbox / DshEngineClient 两段式 send）+ `DshViewModel` / `DshScreen` + 注册（BuiltinEndpoints.Dsh / BuiltinEngines 第三槽位），共享文件加性改动 `RpcEndpoint.call`/`RpcClient.call` onDispatched、`ChatComposer` insertAvailable；测试新增 DshEngineClientTest / AcpUpdatesTest / DshOutboxTest，ProtocolTest 增 onDispatched 用例。
- 代码版本或源码快照标识：分支 `feat-dsh-acp-engine`（基于 5150a6d / 0.4.29）；P0 提交 784632d，review 修复为随后提交（见 git log）；dsh 版本 0.2.2-rc.1（`dsh --version` 已存证）。
- 自动化检查：`python3 scripts/dsh/probe.py` 三轮（无凭据协议遍 / `--page-size 2` 分页遍 / `--provider qwen-token-plan-cn --model deepseek-v4.1-flash-1017 --run-turn` 真实回合遍）全部 `failed steps: 0`；证据目录 `probe-20261111-013502 / -014530 / -015114`（wire.jsonl、summary.json、dsh-stderr.log、initialize/session-new 结果 JSON）。既有 Codex/ZCode 套件未受影响（P0 无产品代码改动），P1 完成后按 G1 重跑。P2（G2，2026-11-15）：JVM `./gradlew :app:testDebugUnitTest` 186/0/1（跳过 SshIntegrationTest，既有基线）；`scripts/dsh` 10/10、`scripts/zcode` 78/78、`scripts/probe.py` PASS；`:app:assembleDebug` 通过；结果在 `android/app/build/test-results/testDebugUnitTest/`。
- 真机环境：M2104K10AC（chopin）/ Android 13 / 0.4.29（39，分支构建覆盖安装，同签名 54c2508d…、非 debuggable）/ com.gmch.codexremote；无线 ADB 192.168.31.129:5555。
- 真机验证：G3 见「P3 实施记录」节——`OK (3 tests)`（dsh 全流程 + Codex/ZCode 回归），证据 `~/.local/state/pockethelm/dsh/p3-device/`。
- 待发布 APK：本地位置、SHA-256、版本号、签名摘要、debuggable 检查。（待填）
- 测试清理结果：（待填）
- 已知限制与未验证项：（待填）

## Review

P0 集中 review 见「P0 review」节（R1–R5）。整体结论：R1–R4 修复并复测通过，R5 记录在案，P0 review 通过。后续阶段 review 问题在下方按编号追加。

### P2 设计 review（dsh 会话，2026-11-15）

评审人：dsh（DeepSeek Harness，复用 2026-11-10 任务文档评审会话）。对象：P2 设计方案评审稿。结论：**设计可通过**，R1–R4 blocker 全部按修订方案关闭，R12 为评审新增要求。定稿设计见「P2 设计方案（已评审）」小节。

- **R1 send() 30 分钟长阻塞（blocker，关闭）**：评审指出回合级长请求会与写互斥语义冲突（通用控制器路径全程持锁；自定义 ViewModel 的 action{} 同样长持锁堵死打断），interrupt 会被自己在途请求阻塞，违反“打断运行”验收。修复方向采纳：send() 改两段式——prompt 在连接级协程长驻，send() 在写帧完成后即返回 Accepted，回合结果异步结算；`RpcClient.call` 增可选 `onDispatched`（写临界区 flush 后同步调用）。同时关闭 D4（原设计把同步语义错误当参数问题）。
- **R2 双串行状态机风险（blocker，关闭）**：评审最初建议复用 EngineSessionController；经澄清 P2 走自定义 DshViewModel（任务文档既定路径，Zcode 同样不用控制器），评审撤回该建议并确认反提案：DshOutbox 为唯一串行状态机；跨会话并发、同会话串行（控制器全局单锁会错误地串行化跨会话发送）；采纳三条实质要求——未派发断连→FAILED 不回填草稿、先持久化后写、UNCERTAIN 仅手动解除。追加要求：测试显式断言跨会话并发+同会话串行。
- **R3 beforeDispatch 持久化顺序（blocker，关闭）**：持久化必须先于 wire 写入，否则进程被杀时静默丢记录（服务端可能已执行并计费）。修复：beforeDispatch()（vault 持久化）在发起写帧前 await 完成；补顺序断言测试。
- **R4 cancelled→Accepted 语义（blocker，关闭）**：评审指出 cancelled 走成功路径会掩盖中断、无法区分“没跑”与“跑完没内容”；并纠正事实：dsh 0.2.2-rc.1 的 stopReason 取值域仅 `end_turn`/`max_tokens`/`cancelled`（无 `refusal`），且 harness 的 `blocked`/`error` 被压平为 `end_turn`。定稿映射见设计稿 stopReason 表（cancelled→ACCEPTED+已中断+不自动出队；max_tokens→ACCEPTED+长度上限+不自动出队；end_turn 零输出→“已结束，无输出”防御；未知→UNCERTAIN）。cancelled/max_tokens 真实报文 P3 补证。
- **R5–R11（建议，全部采纳）**：R5 history 恒空页（无“加载更多”，无回放横幅）；R6 updatedAt=0 列表渲染已核实安全；R7 limit 语义注明“服务端决定”；R8 resume 在途去重；R9 close 火忘即返 + 30s 超时；R10 projects 空目录 + 空态文案；R11 工具行 kind 仅展示用。
- **R12（新增，采纳）**：两段式下写完成（onDispatched）之前的失败必须判 FAILED（明确未送达），不得进 UNCERTAIN；结算分支必须使用写完成状态位。

P2 代码 review（dsh 会话，2026-11-15，实现完成后）：

- **R13 零输出防御时序缺陷（blocker，已修复）**：`resetOutputMarker()` 原在 `send()` 返回后调用——写帧与重置之间存在窗口，本回合先到的 chunk 会被抹掉，有真实输出的回合概率性被结算为“已结束，无输出”；fast-fail（blocked/error 压平）恰是最易命中场景。修复：重置移入 `beforeDispatch`（与持久化同点，严格先于写帧，与本回合 chunk 构成 happens-before）；`DshEngineClientTest` order 断言扩为 [persist, reset-marker, wire]，`AcpUpdatesTest` 增 `outputMarkerIsPerTurnAndResetSurvivesInterleavedChunks`。
- **R14 onTurnOutcome 代际守卫恒真（已修复）**：原 `epoch != generation` 同段两读恒 false，属“看似有防护”；实际靠 disconnect 清空 outbox 兜底。修复：connect() 内 adapter 构造捕获 epoch，回调入口校验，过期连接的迟到结算不再触碰新状态。
- **R15 权限应答未绑定连接（已修复）**：应答捕获 generation + rpc 引用双校验，rawId 绝不写给新连接。
- **R16 权限选项白名单（已修复）**：仅 `allow-once`/`reject-once` 可点；未来新增选项只读展示。
- **R17 断连在途项 UNCERTAIN 口径（维持现状，记录）**：与验收原文“发送中的消息进入‘结果待确认’”一致且方向保守；未给 outbox 加写帧完成回传。
- **R18 Lost 分支可达性（注释澄清）**：仅活连接传输故障（prompt 超时等）可达；断连路径由 VM 标 UNCERTAIN。
- **R19 双路上报（注释澄清）**：dispatchPrompt catch 与 adapter catch 可能各报同一 commandId，依赖 `DshOutbox.settle` 按 commandId 幂等为有意设计。
- **R20 无 DshViewModelTest（已知缺口）**：与 ZcodeViewModel 同口径（本项目 ViewModel 层无 JVM 测试先例），VM 路径由 P3 真机覆盖。
- **R21 跨会话排队不自动续发无提示（已修复）**：DshState.queuedSessions + 列表行“有本地排队”状态。
- 注册点补 `endpointRegistrationMatchesTheDeployedDispatcher` 断言（id/framing/command）。
### P2 设计回看（dsh 会话，2026-11-15，实现落地后）

- **D10 close-on-back 丢弃会话内容（严重产品缺陷，已修复）**：原实现返回列表时 `projections.remove` 清掉内存投影——dsh 不回放，这是该对话唯一副本，重进即“聊天记录丢失”。修复：back() 只卸载服务端会话与 activeIds，投影保留（仅 resetForEnvironment 清理），重进经 `projections[id].snapshot()` 回填。
- **D11 dsh 排队行只读（建议-高，已修复）**：本地排队完全在客户端，移除/提前不需要服务端能力——补 `DshOutbox.removeQueued/promoteQueued` + VM/Screen 接线，排队行获得 移出队列/立即发送（=提前到队首，当前任务结束后发出）。
- **D12 横幅堆叠（建议，已缓解）**：historyHint 改为可点击关闭的一次性认知提示；UNCERTAIN 横幅文案压到一行（动作入口保留）；横幅优先级 UNCERTAIN > 权限 > notice > historyHint。
- **D13 适配器生命周期双模式（建议，已注释）**：dsh 每连接一例（正确，因持连接级状态）、ZCode 每次新建（侥幸无状态）——`ZcodeViewModel.sessionClient()` 加注释：引入实例状态前必须改每连接单例。记为已知不一致。
- **D14 prompt 30 分钟超时缺依据（建议，已修复）**：长 agent 任务超 30 分钟不罕见，超时会“时间线仍在更新、气泡却待确认”。PROMPT_TIMEOUT 提到 4 小时仅作兜底；真正断连判定靠传输层 onClosed。
- **D15 一期砍掉项复核（记录）**：图片发送/usage/目录浏览器维持推迟；**重命名可提前**——仅能做客户端本地别名（存 vault），列为下一个小需求候选（缓解同目录标题重复）。
- **D16 暂停队列的 FIFO 不变量（收尾复看新增，已修复）**：原 offer 在空闲时直接派发新消息，会插队悬挂暂停队列的旧项；promote 只重排不派发，“立即发送”在暂停态点击无效。修复：offer 改为“入队后派发最旧项”（严格 FIFO，wire 槽位永远给队首）；DshOutbox 增 dispatchHead（显式续发），VM.promoteQueued 在空闲时自动续发队首。新增 DshOutboxTest.pausedQueueKeepsFifoAndExplicitContinueDispatchesHead。
- **D17 超时注释与事实不符（收尾复看新增，已修复）**：超时只结算客户端为 UNCERTAIN，不断连接、不打断服务端回合（写已完成时 abandonWrite 不判死连接）——注释按此改写。
- **D18 在途行挂载队列按钮（收尾复看新增，核实不适用）**：QueuedItemActions 仅在 row.queued 分支渲染，在途行（outgoing 分支）无按钮；无需改动。

- 评审最终结论（2026-11-15 复看后）：**代码 review 通过**。R13 修复被确认建立真实 happens-before（beforeDispatch 同步 await 先于 scope.launch 写帧），两条新增测试为真实回归守卫；R14–R16/R18/R19/R21 复核到位；R17/R20 处置获认可。评审方独立复跑 JVM 186/0/1（含新增两条用例实际执行核对）与 Python 套件 10/10、78/78。评审沙箱产生的临时 Gradle 缓存 `android/.local-gradle/`（约 2GB）已删除，未入库。

## 发布或完成

（0.4.30 发布记录见下方「0.4.30 商店发布记录」。）

## 0.4.30 商店发布记录（2026-11-16）

- 代码提交 `803567c`（分支 feat-dsh-acp-engine，沿用 0.4.29 惯例本地提交、不 push、不合并 main）。
- **已发布 PocketHelm 0.4.30 / versionCode 40**：上传 129 商店返回 published（upload.json）；公开 HTTPS 索引 `https://store.901200.xyz/fdroid/repo` 的版本、包名、签名（54c2508d…）与哈希一致，完整下载 `com.gmch.codexremote_40.apk` SHA-256 `aff2bf2484b30f9cb5bbe252c8f7f24dd97edefbdcbf96829fa62abfa4501126` 与本地发行包、129 安装包三方一致。
- 发布前 dsh 发行复核：R26（文档版本口径陈旧）已修正；R27（并发刷新丢弃补偿）记为已知取舍；竞态修复 F3 与文档事实性复核通过。
- 证据：`~/.local/state/pockethelm/release-0.4.30/`（badging.txt、upload.json、index-v1.jar、download.apk、store-verified.json）与 `~/.local/state/pockethelm/dsh/p3-device/`。
- 129 手机当前安装即为该发行包（复验覆盖安装，哈希一致），后续商店同步无需再升级。G4 达成：商店版本、索引与实际下载包哈希一致。
