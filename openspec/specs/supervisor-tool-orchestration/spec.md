# supervisor-tool-orchestration Specification

## Purpose

为 Supervisor 提供基于真实统一能力目录的模型工具调用，使普通请求和显式技能请求都由模型理解需求、选择调用，并以相同的调用级边界处理权限、审批、结果回写、恢复和失败。
## Requirements
### Requirement: 两种请求共享模型理解与能力选择

未显式指定 skill 的新请求 SHALL 进入 AUTO，指定有效 skill 的新请求 SHALL 进入 EXPLICIT_SKILL；两者 MUST 使用相同的模型决策与工具执行语义。模型 SHALL 持续获得原始请求、相关上下文和实际工具结果，决定回答、补充信息、能力调用或结束。系统 MUST NOT 先通过关键词、默认领域、默认 Agent、默认 intent 或固定业务链决定调用目标；显式技能 MUST NOT 绕过模型对本次需求的理解。

#### Scenario: 含否定词的请求不被入口关键词分流
- **WHEN** 无 skill 的请求为“不要发送通知，只分析这份合同”
- **THEN** 平台不预先调用 notification Agent，实际调用来自模型有效输出，并受权限和审批约束

#### Scenario: 可以直接回答
- **WHEN** 模型认为问候请求无需外部能力并返回最终答案
- **THEN** A2A 与 MCP 调用记录均为空，任务正常完成

#### Scenario: 显式技能仍理解自然语言输入
- **WHEN** 用户指定找房和营销指引技能，并以自然语言提供预算、交通偏好和目标人群
- **THEN** 模型获得技能正文和原始需求，能够提取本次参数、处理缺失或冲突，再决定调用，不接收平台预选的业务计划

### Requirement: 模型获得可实际执行的统一能力目录

系统 SHALL 向模型提供当前已发现、有效且授权可见的 A2A/MCP/本地能力，每项包含稳定身份、无冲突模型名称、description 和输入 schema，并对应真实执行入口。可信部署配置 SHALL 按稳定CapabilityId将能力明确分类为普遍基础能力或受限能力；A2A身份使用agentId，MCP身份包含server和tool，本地身份包含tool。受限能力 MUST 映射到Auth已登记的精确权限码并只在当前签名集合获准时可见；基础能力不要求权限码，但仍要求有效用户上下文、逐请求proof及目标域的owner/状态检查。不得从首domain、Agent Card声明、模型参数、任意权限名前后缀、chat.use或generic server fallback推断分类或映射。缺失分类的能力不可见且执行时拒绝；管理员不获得通配动作。A2A描述保留发布的描述、技能和能力事实，MCP保留实际schema；目录 SHALL 在单轮一致并在后续规划按当前签名身份和受限权限集合刷新。同版不重复下载或远程逐工具查权限，新增且分类/映射有效的动态能力不得因初始名单冻结而丢失。endpoint更新保留已接受任务关联。

#### Scenario: 动态新增领域不需要关键词配置或业务节点
- **WHEN** 新Agent已发现、真实能力分类/映射有效，当前用户上下文满足其基础身份要求或受限能力码已获授
- **THEN** 后续目录本地交集显示该能力，不新增关键词/领域执行节点，也不逐能力发Auth请求

#### Scenario: First-party business capabilities require current grants
- **WHEN** 旧配置将房源读取、访谈发起或业务对话标作基础能力，但当前角色未获得对应操作
- **THEN** 一方业务能力不可对模型暴露或执行；服务发现、会话绑定和目标资源范围均不能替代授权。非业务的独立外部公开工具仍依原审批契约处理。

#### Scenario: Restricted MCP capability requires its own operation grant
- **WHEN** 可信配置将search标记为受限能力，但当前用户未获对应精确权限码
- **THEN** 工具不可见且直接调用拒绝，不从同名server或其他工具的权限推导放行

#### Scenario: 两个 MCP 服务拥有同名工具
- **WHEN** 两个连接声明search且各自具有独立稳定身份和基础/受限分类
- **THEN** 两项按各自分类分别判断是否需精确权限码，不将server级可读视为其任意私有资源授权

#### Scenario: 模型伪造身份或未登记能力操作码
- **WHEN** 模型在工具参数中提交其他userId、管理员标志、domain权限或未登记CapabilityId
- **THEN** 用户身份仍来自签名执行上下文；未映射能力不可见且拒绝执行，管理员状态不创建通配权限

#### Scenario: Agent 地址发生变化
- **WHEN** 同一Agent发布了有效新endpoint
- **THEN** 新调用使用新地址，已接受任务仍用原关联续查，授权集合不授予任意地址选择权

### Requirement: 模型提出调用而不隐式执行

Supervisor 的模型决策 MUST 只产生回答、技能加载、补充输入请求或业务工具调用，所有业务调用 MUST 经过统一治理后才执行，同一调用不得被模型适配与外层执行各执行一次。控制调用 MUST NOT 扩大业务能力范围，每轮最多一个且必须单独调用。技能加载成功后 SHALL 返回模型继续决策，不建立技能专属执行器或业务分流。模型同轮提出多个控制调用，或混合技能加载/补充输入与业务调用时，系统 MUST 拒绝整批调用，各 toolCallId 返回关联错误；不激活技能、不进入等待输入、不触发审批、不执行业务，下一轮由模型分轮重提。

#### Scenario: 模型提出需要审批的工具调用
- **WHEN** 模型输出一个需要审批的业务调用
- **THEN** 模型决策期间业务执行次数为零，只有完成有效审批后调用执行入口才能执行

#### Scenario: 同轮混合技能加载和业务调用
- **WHEN** 同一模型响应同时提出 skill 加载与 A2A 或 MCP 调用
- **THEN** 每项调用收到可关联的分轮错误结果，技能状态不变且业务副作用为零，后续轮次由模型重新提出调用

#### Scenario: 同轮混合补充输入和业务调用
- **WHEN** 同一模型响应同时请求补充输入并提出业务调用
- **THEN** 整批返回分轮错误，不执行该业务或进入等待输入，后续轮次由模型明确提出单独控制动作

#### Scenario: 同轮提出多个控制调用
- **WHEN** 模型同轮提出两个 skill 调用，或同时提出 skill 和补充输入控制调用
- **THEN** 每个 toolCallId 均返回未执行错误，原技能、等待和审批状态不变，模型在后续轮次逐个请求控制动作

### Requirement: 工具结果驱动后续模型决策

系统 SHALL 将实际执行结果按 toolCallId 返回模型，由模型决定下一步或结束。nextHints 和风险输出 SHALL 作为结果数据提供，MUST NOT 自动触发下游业务调用。并行调用 SHALL 来自模型同轮提出的独立调用，并受容量和预算约束；使用先前结果的后续调用 SHALL 由模型在获得结果后提出，系统 MUST NOT 从技能正文构建步骤依赖、业务顺序或完成条件检查。

#### Scenario: 建议不自动触发通知
- **WHEN** Subagent 返回 nextHints=[notification.send]
- **THEN** 平台将建议交给模型，未出现后续有效工具调用时不执行通知

#### Scenario: 模型获得找房结果后继续决策
- **WHEN** 找房调用完成并返回候选数据
- **THEN** 模型下一轮获得该实际结果，并决定是否调用对比能力；平台不自行生成对比调用

#### Scenario: 模型提出并行调用
- **WHEN** 模型同轮提出两项独立且有效的调用，容量和预算均允许
- **THEN** 两项调用可并行执行，各自保存调用身份和结果，不要求为对应领域增加分支节点

### Requirement: 补充输入具有明确等待与续接语义

模型 SHALL 通过结构化补充输入提出问题，系统持久化WAITING_USER_INPUT与原上下文，不以关键词决定等待。续接 SHALL 重新在外部入口认证原owner并取得当前授权版本，核对原session、请求去重和等待状态，串行处理。原模式、技能正文快照、MCP选项、请求政策上限及预算 MUST 保留；当前权限与动态目录取交集，不因初始名单冻结获准新能力，也不因角色增加或缺省值扩大原政策。未明确续接的请求作为新任务处理；审批回调不得兼作输入续接。

#### Scenario: 缺失参数后继续原任务
- **WHEN** 原owner经新入口认证补充输入并提供原关联
- **THEN** 沿原消息和技能继续，重复输入不重复推进，不从checkpoint取回凭据

#### Scenario: 新请求与显式续接分离
- **WHEN** 同会话输入未携带续接关联
- **THEN** 新建任务并独立绑定request/session/actor，不把重复requestId视为另一session旧结果

#### Scenario: 续接试图切换技能
- **WHEN** 显式运行续接要求换另一个技能
- **THEN** 拒绝策略变更，不覆盖原正文版本或授权范围

#### Scenario: 续接不能扩权或重置预算
- **WHEN** 原请求禁用MCP或已消耗预算，续接省略选项或用户角色新增权限
- **THEN** 禁用政策和累计预算不变，新增权限不绕过原审批

#### Scenario: AUTO 续接后发现新 Agent
- **WHEN** 新Agent获准且符合原政策和最新权限版本
- **THEN** 后续规划可见，不因初始Agent列表冻结排除

### Requirement: 调用治理与失败语义保持硬边界

每次A2A/MCP/本地实际调用 MUST 本地核对目标、schema、稳定操作许可、有效技能范围、预算、审批和服务端actor；新跨服务执行边界独立验证受限委托。新请求一次取得完整权限，重新进入业务Model只核版本，同版继续，不逐节点/工具/SSE远程复验。账号/角色失效遵循版本通知和最多30秒窗口；已知撤回及硬到期必须停止新动作。资源关系、状态、Memory来源/grant、参数hash、租约、取消及副作用事实仍受当前权威约束。模型不可改actor或审批；需要审批的动作在执行前保存调用、冻结参数和业务主体版本并暂停，批准后仅恢复该原动作，参数变化须重新审批。权限拒绝可返回未执行结构化结果再规划，不提权换用户或盲重发。模型或能力不可用须返回明确错误或等待状态，允许同模式有界重试，不静默切换关键词路由、默认Listing或另一个业务目标。

#### Scenario: 审批批准后恢复
- **WHEN** 新认证的原owner批准原调用及参数
- **THEN** 验证当前权限并只恢复原动作，批准不升级角色、不跳业务状态

#### Scenario: 执行前能力失效
- **WHEN** 目标下线、参数版本变化或本地已获知相关权限撤回
- **THEN** 实际执行前拒绝，不用旧目录跨越已知失效

#### Scenario: 模型不可用
- **WHEN** 同模式有界模型重试耗尽
- **THEN** 明确记录模型不可用，不切关键词路由或默认业务

#### Scenario: Accepted original execution stops after authorization is withdrawn
- **WHEN** 原用户在实际批准并执行后授权失效，原已接受下游调用没有可证实的终态而被持久记录为 OUTCOME_UNKNOWN，当前仍经真实认证的原本人查询同原工作
- **THEN** 展示可证实的已完成上游审批和当前工作 FAILED，安全描述由原已授权范围与当前有效版本证实的撤回权限；无法确证具体项时明确未知，不推断权限或显示认证材料。保留原已接受调用 OUTCOME_UNKNOWN、原历史检查点及原业务记录，不制造下游成功/失败/取消，不重发；真实的其它待审批不受旧诊断影响，非本人不取得该诊断。

#### Scenario: One model return only verifies the authorization version
- **WHEN** 工具完成后回Model且授权未变
- **THEN** 只做一次版本核对；同批工具、节点前后和逐delta新增Auth用户RPC为零

### Requirement: 调用事实与技能快照可恢复

系统 SHALL 持久化执行模式与版本、模型消息及 toolCallId、有效技能快照、调用目标与参数关联、状态、远端 Task、审批和产物，并支持查询及 SSE 关联。恢复 MUST 复用已完成结果，已接受远端任务 MUST 续查；副作用提交结果未知时 MUST 先对账或等待核对，不盲目重发。恢复 MUST NOT 根据技能正文推导步骤进度或自动补齐业务步骤，且不得对无远端幂等支持的调用承诺 exactly-once。

#### Scenario: 进程在结果持久化后重启
- **WHEN** 调用已完成并记录结果，但模型尚未处理该结果时进程重启
- **THEN** 恢复时复用原 toolCallId 和结果，模型继续决策而不重复该调用

#### Scenario: 已接受远端任务
- **WHEN** A2A 远端已经接受任务，而本地执行暂停或重启
- **THEN** 根据原调用关联继续查询远端 Task，不生成一个新的委托替代原调用

#### Scenario: 提交结果未知
- **WHEN** 有副作用的请求已发出但连接超时，远端是否执行无法确认
- **THEN** 记录结果未知状态并对账，不因 checkpoint 恢复自动再次执行

### Requirement: 各入口保持一致语义和版本兼容

Supervisor 同步与异步入口 SHALL 使用相同模式及能力选择语义，普通聊天兼容入口 SHALL 逐步接入同一核心并保留现有字段与 MCP 禁用选项。新任务 MUST 使用新模型循环。历史 checkpoint MAY 用于只读结果查询；系统 MUST NOT 将旧格式 checkpoint 交给新 runner 执行，也不再提供旧 graph runner 的恢复入口。

#### Scenario: 异步执行不改变选择权
- **WHEN** 相同无 skill 请求通过同步和异步入口提交
- **THEN** 两者均由模型选择能力，异步入口不会恢复旧关键词分流

#### Scenario: MCP 被请求禁用
- **WHEN** 请求的 MCP 禁用选项生效
- **THEN** MCP 不作为有效可调用能力，模型和 skill 均不能越过该限制

#### Scenario: 历史 checkpoint 不恢复执行
- **WHEN** 新部署加载升级前的旧格式 checkpoint
- **THEN** 新 runner 忽略该执行快照，不运行旧计划或旧 Graph；历史状态仍可由只读查询适配器查看

### Requirement: 受监督领域委托的版本化 A2A 业务契约

受监督业务的 A2A 委托 MUST 使用官方消息、任务和产物承载统一版本的结构化信封。平台 SHALL 按已登记的目标、动作与契约版本校验入参和返回，关联任务、消息、调用与因果关系，并验证服务身份、现行权限及有效技能范围。目标领域需要其他域的能力时 MUST 通过 Supervisor 提交结构化依赖。Supervisor SHALL 对后续委托单独治理并把结果关联回原领域。模型可继续根据结果做业务决策，领域依赖本身不得授权或绕过治理。

#### Scenario: 营销依赖当前房源

- **WHEN** 营销 Agent 在草稿环节返回已登记的 Listing 快照依赖
- **THEN** Supervisor 按同一信封校验并治理该依赖，关联请求、房源子任务、结果和原营销任务，再恢复原营销任务

#### Scenario: 跨域契约或权限校验失败

- **WHEN** 消息的信封版本、动作、数据或调用范围校验失败
- **THEN** 系统保存可关联的结构化错误；目标业务操作不执行，原流程不会把无效输入或输出当作已通过的领域事实

### Requirement: 领域任务以 Supervisor 作为人工处理入口

受监督领域 Agent 请求人工处理时 MUST 返回待办类型、目标资源及版本、允许决策与显示所需的结构化数据。Supervisor MUST 保存待办、原领域 Task 与关联版本，提供按动作授权的页面、决策和恢复。仅符合当前业务动作及资源范围的人员可见和处理对应待办，部门代办权限不得转移原任务所有权。恢复 MUST 拒绝过期版本、未授权或不在允许列表中的选项，去重重复决策，并以签名身份恢复原领域等待。领域 MUST 验证业务版本和动作授权。

#### Scenario: 原任务等待领域人工审批

- **WHEN** 领域 Agent 请求草稿审核或发布确认
- **THEN** 原任务持久化为等待人工，页面显示对应内容和版本，异步状态与 SSE 都不会将等待报告为已办结

#### Scenario: 原有权部门人员办理确切站内动作

- **WHEN** 原任务绑定的具名营销部门人员对指定站内动作、原稿版本和原目标的权限当前有效
- **THEN** Supervisor 仅按原有精确权限允许该人查看和处理指定事项，记录其实际身份且原任务归属不变；交接经纪人只能读其本人本案范围的 MQ 状态、不继承部门权限

#### Scenario: 整库交接前后办理衍生申请

- **WHEN** 用户申请基于直接源作品 B 衍生创作（即使 B 来自 A），申请尚未决定时 B 随整库完成交接
- **THEN** 待办只展示申请及用途，交接前由仍管理 B 的作者审批，交接后仅由 B 的接任人审批；提交时复核当前管理关系，A 的管理人、原作者的旧页面或管理员身份均不构成代批权。不因超时授予许可；待办、通知和 SSE 不向审批人透露下游草稿是否存在、数量、名称、进度或预览

#### Scenario: 拒绝后申请人调整用途重提

- **WHEN** B 的当前管理人以「上游只同意门店海报」拒绝申请 R1 的全公司宣传用途，申请人据此缩小用途并重新申请
- **THEN** 理由空白时不能提交拒绝；有效拒绝连同理由返回申请人。重提创建新申请 R2 和新待办，引用 R1 的拒绝决定；即使 R2 后来获准，R1 的用途、理由和拒绝结果也不改写，重放 R1 的决定不办结 R2

#### Scenario: 原确认已失效或重复提交

- **WHEN** 浏览器重复提交同一决定，或针对已经替换的版本提交确认
- **THEN** 重复提交返回现有处理结果，过期版本要求再次打开当前待办，两种情况都不会新增未批准的执行

#### Scenario: 图片更新通知不是发布待办的确认

- **WHEN** 某原内部目标已有可信入队回执，或已有真实站内展示，Supervisor 收到其用图已有新版本的通知或重放
- **THEN** 通知仅供查看；Supervisor 不恢复旧决定、不创建新投递，站内展示沿用已有独立的现行用权校验和明确确认

### Requirement: All Supervisor entries bind session owner and request identity

chat、同步/异步提交、续接、审批、查询、取消、SSE及审计 SHALL 使用同一持久actor/session/run归属规则。requestId幂等 MUST 绑定actor、session及归一化输入/政策；同ID换session或正文必须报冲突，不返回旧结果或发布到他人session。持有效业务诊断管理许可的用户只通过明确管理入口、当前真实角色授权和审计获得相应业务范围，不因管理员身份扩展普通用户范围或Memory私有读取。

#### Scenario: A chat request reuses another user's session
- **WHEN** 用户提交属于其他actor的sessionId
- **THEN** 在运行和事件发布前拒绝，Memory复合键不替代事件通道owner核验

#### Scenario: One user reuses a request ID across sessions
- **WHEN** 同actor把已用requestId用于不同session或输入
- **THEN** 返回409冲突，不返回旧会话结果或新副作用

#### Scenario: Ordinary user reads event audit
- **WHEN** 普通用户不带筛选参数查询事件审计
- **THEN** 只返回其持久session/run拥有范围，其他事件正文/metadata不出现

#### Scenario: Async status SSE restores only the verified request context
- **WHEN** 已认证的session owner订阅异步任务状态SSE，状态查询转到工作线程执行
- **THEN** 工作线程仅在本次查询期间恢复已验证的请求授权上下文，结束后清理；凭据和授权证明不得写入异步任务记录、事件或checkpoint

#### Scenario: Current owner explicitly controls the original accepted run
- **WHEN** 当前已认证原owner通过现有原运行取消或对账恢复入口操作本人已持久绑定的run/session及原已接受子任务
- **THEN** 先核当前授权与持久原身份/原执行、原调用和下游owner，再使用原官方任务控制；活动运行恢复只观察原远端连接，不抢原worker或重发业务。取消已按权威回执确定的原任务不撤销历史业务，未确认的原调用只能保留未知或取消待确认。已办结原运行只读回显；本地SSE重连不等于远端resubscribe，不能据裸taskId重建身份、另建替代run或放开旧异步retry。

#### Scenario: Unavailable async result does not make status unreadable
- **WHEN** owner查询的持久结果JSON畸形、任务标识不匹配，或当前Memory来源检查已拒绝结果
- **THEN** 状态查询仍返回owner可见的任务状态，省略结果并使用稳定的不可用错误，不回显原始JSON，也不绕过来源拒绝回退到持久结果

### Requirement: Platform governance requires explicit management authority

平台限流、灰度及全局治理配置读写 SHALL 使用独立已登记管理操作许可并审计actor、范围、版本和变化。普通聊天、工作流读、Agent调用许可不得授权全局修改，模型工具不得自行创建该权限。

#### Scenario: Ordinary user attempts a global governance override
- **WHEN** 普通用户持有效登录但无治理管理权限修改或清空限流/灰度配置
- **THEN** 在任何持久写入前拒绝，平台配置不变化
