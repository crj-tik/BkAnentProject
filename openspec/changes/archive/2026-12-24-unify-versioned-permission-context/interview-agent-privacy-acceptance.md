# 版本化权限 8.4：访谈对话与凭据隔离验收（2026-12-24）

## 用户确认的首版范围

后端基线 `30c774ac70b28029939fb4a7bb5bd78fc4dbc4eb`。本轮只接通现行授权的对话访谈入口，复用工作台同一领域操作；用户明确访谈中间阶段仅展示可信固定提示，终态交付完整经现有输出策略处理的文本及非凭据业务引用，其他 Agent 的流行为不变。不得以账号标记、管理员例外或退役权限码授予能力。

`a2a:interview-agent` 仅允许显式配置到已有普遍基础操作 `interview.initiate`，不是新角色权限；默认不新增该能力的启用配置，不自动授予任何账号。现有签名 actor/run/session、规划准入、本人审批、有效 lease、具体场次关系、状态、受限工具的实际角色授权和共享 sanitizer 均保留。访谈工具不会为模型签发短票，现行受鉴权浏览器另行领取；不新增身份、委托或通用工具权限。

## 实际问题及精确修复

- R1：fresh 297 项和本人题单确认已真实完成，旧基线拒绝访谈基础能力的显式注册，未进入实际 Agent 链；在用户确认准入后，仅登记上述已有操作映射。
- R2：真实 Supervisor 本人审批、ReactAgent 工具、工具后的第二轮模型及终态已通过；无标签的物理检查失败（exit1），未当作完成。R3 将原物理断言命名，确认票记录数不变、原场次状态/owner、两个 Memory 域、原工具结果及无合成私有标记，固定阶段证据未通过。
- 经用户确认的访谈专属输出策略：官方 A2A executor 在有效 lease 下发出固定处理阶段，累积原模型输出而不发布访谈模型逐片正文，终态沿用完整输出归一化及脱敏。官方 client 对已核验访谈 RUNNING 的 Task 快照、TaskStatusUpdateEvent 两种实际事件形态统一投影为固定阶段，不透传任意上游处理正文；其他 Agent 和其他状态语义保持原样。定向回归同时覆盖实际事件形态、终态和失效拒绝。
- R4：真实业务链再次通过，但原子任务事件实际均未被物理审计收录。来源核查发现确定性子调用 ID 为 69 字符，原事件审计 task_id 和 artifact_id 容量不满足现行实际 ID。受管增量 3060 仅将这两个必要列分别扩容到至少 128、255 字符（已更宽的列保持），不截断、不重写原 ID 或历史，不重做旧迁移，保留原索引、列属性及原持久根。实际先新建原 297 项数据库，保存清楚标注的旧结构合成记录，受管升级到 298 项再重复迁移，核旧记录摘要、索引及账本一致。R5 此项已通过；工作流请求先于 Agent 真正完成启动发生 503，未重试已发请求。R6 前置等待现有真实 readiness 后，真实本人 SSE 原子阶段、终态次序与既有业务/审计均通过；末尾物理观察误查非主存储的历史本地表，仍 exit1。
- R7 仅修验收观察器：按当前 `RemoteTaskArtifactStore` 主实现读取真实 Memory 原成果表和本人 API，不新建或回填写历史本地成果表。所有 R1–R6 非零退出保留，不将部分通过替代完整验收。

## 最终实际 R7（exit 0）

真实独占回环 Auth、Gateway、Agent、Interview、Memory、MySQL、Redis；真实认证、本人确认题单、正式 Supervisor 待审批节点由本人确认，官方 A2A、实际 Interview ReactAgent 执行原启动工具，子模型与父模型均收到真实工具后的正常业务返回（包含同一场次、IN_PROGRESS 与实际导航引用），完整终态通过。模型为本次确定性回环替身，不是外部模型供应商；不声明生成质量，不保存或记录真实短票。工具前后模型消息按正常业务契约验证，无被排除的凭据字段，合成无凭据私有占位标记不进入用户交付及物理结果。真实用户认证 SSE 在原工作流内观测同一子任务，固定阶段先于唯一完整终态文本，再完成；无原始模型 progress artifact。事件物理计数 1 started / 2 progress / 1 delta / 1 completed，对应 3 status / 1 artifact。实际本人 API 与 Memory 唯一持久成果对账：同一父 task/session、领域、原远端 artifact ID、原场次导航路径、状态及版本。票记录数量不变，原场次 owner/state、两域 Memory 与原工具结果完整，审计和成果内容未含合成私有标记；历史未使用本地成果表仍为空，不造旧记录。

关键实际标记：
- `UVPC84_NATIVE_MANAGED_3060_ORIGINAL_LEGACY_AUDIT_AND_INDEXES_REPEAT_OK`
- `UVPC84_NATIVE_REAL_CONFIRMED_OWN_INTERVIEW_BEFORE_AGENT_OK`
- `UVPC84_NATIVE_REAL_AGENT_APPROVAL_REACTAGENT_TOOL_POST_MODEL_AND_TERMINAL_OK`
- `UVPC84_NATIVE_REAL_OWNER_SSE_FIXED_STAGE_EXACT_CHILD_AND_TERMINAL_OK`
- `UVPC84_NATIVE_REAL_OWNER_MEMORY_ARTIFACT_EXACT_ORIGINAL_REMOTE_SOURCE_OK`
- `UVPC84_NATIVE_REAL_INTERVIEW_FIXED_STAGE_AND_TERMINAL_NO_MODEL_PROGRESS_OK`
- `UVPC84_NATIVE_REAL_TOOL_MODEL_MEMORY_AND_ARTIFACT_PHYSICAL_SAFE_NORMAL_PATH_OK`

定向 Maven 最终 **164/164**（零失败、错误、跳过），五服务实际打包；包括已准入/默认关闭、现行角色边界、两种官方事件和 lease 失效等受控防御回归；这些测试不是全组合真实异常矩阵。实际原生 R7 共34个验收标记，退出0。日志 SHA-256（不保存认证材料）：
- R7 `e00d7c1b58589d8a10db2027cc50e874e5fbfebff085a5e280ba05e9cdd3bbea`；实际合法流程观察 `b6750435346c0ebe516d16ab1bd072db887665d096300ebd32718ef8535a57f4`。
- fresh 297 `f4e8b7b3363d7c91c99e8eb23d0236402245e114eb7e0aefafd0969e8ac5a11b`；3060 upgrade `cd21c6a7c9754952f6a529564951ab155311fc06a0f78d367d5de6fdbac652f4`；repeat `e4a4d4e3971a4be4a17f3a4e659fe89ce961e441ebb809fa86348461b7a4c0c2`。
- 已留存失败 R2 `b911496deeb3a64fb5cf723a3e44af066fb967e22b14158c8fc5b4f7c0ea8b2e`、R5 `66f908a188d5a86b1d6e1fdec1fffc54efc3209457712faeaaab3a6e20b576e2`。

复验入口：[隔离 runner](../../../../scripts/verification/run-store-review73-native.sh) 的 `--interview-agent-privacy` 模式，显式 `BK_REVIEW73_ISOLATED_NATIVE=1` 及 `BK_UVPC84_INTERVIEW_AGENT_NATIVE=1`，使用当前五服务制品、既有独占本地依赖与新建合成数据库。无正式部署、真实第三方用户、真实外部模型调用或其他域启用。

## 完成边界

与已完成的 [8.3 真实浏览器领票及回执链](interview-browser-authorization-acceptance.md) 合并形成完整现行隔离交付证据；8.3 是真实页面浏览器，R7 是实际认证对话后端 SSE/API 及持久源，不伪称新增对话前端真浏览器回归。8.4 按用户确认的首版口径通过，63/65。当前新链无凭据流入工具交付、模型消息、Memory、阶段或成果；不以本轮合法流程宣称历史日志、备份及全部候选记录都无历史凭据，KI-202 仍独立保留。11.4 五种真实 A2A 操作、报告及撤权故障和 11.6 安全制品成组回滚仍单独验收；目标正式配置、迁移、部署未实施。
