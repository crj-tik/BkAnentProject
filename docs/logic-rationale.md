# 逻辑释义清单（设计根因索引）

> **目的**：记录本项目中「结论不显而易见、容易被误改」的设计逻辑。每条 = 一个结论 + 根因分析。
> **读者**：所有 AI 助手与开发者。**修改相关模块前先查这里；做出新的非显然设计决策后必须追加条目。**
> **格式**：`LR-N 标题` → 结论 → 根因 → 代码位置 → 关联。编号稳定不复用，引用时写 `LR-N`。
> **维护规则**：与代码同仓同提交（见 AGENTS.md「项目认知清单」）。修正某条逻辑时更新条目而非删除，注明变更原因。

> **2026-12-12 问答结论，2026-12-14 整合（规划，尚未实施）**：带看以 LR-451 为准，佣金/可刷新报告以 LR-452 为准，业主身份链接以 LR-453 为准，营销授权受理及失权处置以 LR-454 为准，新老房源上架以 LR-455 为准。旧设计/验收保留其历史语义；本批使用空闲编号，未覆盖期间新增的 LR-398–408。对应 KI-403–405。

> **四会话并行编号保留（2026-10-25）**：房源 LR-106–113，知识 LR-114–121，经营 LR-122–129，营销 LR-130–137。其它会话在本批期间从 LR-138 起选择未用编号；保留号不复用，禁止四会话各取同一 max+1。各域优先维护已有 LR-99/100/101/102，完整规则见 [并行总览](business-domain-change-roadmap.md)。

---

## LR-1 访谈票据只绑定用户/场次/用途，登录身份来自签名上下文

**2026-12-14 规划补充**：现有平台用户认证链继续适用；卖方业主的新链接参与路径按 LR-453，不要求手机号认证，不把链接持有人称为已独立验证本人；新入口未实施，旧票据和原文读权不因此开放。

**结论**：登录用户身份由 Gateway 校验并签署在请求上下文中，Interview 入口本地验签；A2A/MCP 调用使用已绑定的 Auth context 和逐请求 proof，本地校验实际请求，不因 Graph 每次调用 subAgent 而请求 Auth。访谈 ticket 不再证明登录身份，只是在已认证用户与访谈场次/用途间的短期绑定：由认证后的 `POST /interviews/{sessionId}/credentials` 领取，存 256 位随机值的 SHA-256 摘要，最多 15 分钟有效，仅经 `X-Ticket` 头提交。每个领域动作仍校验当前 actor、关系、操作和状态。

**根因**：让模型生成的 userId/角色/管理员声明替换登录身份是不可信的；把每次内部工具调用都变成 Auth RPC 又会扩大依赖失败面。签名上下文固定可信身份，逐请求 proof 固定真实方法/正文，规划刷新边界更新授权；域内关系和状态继续由 Interview 真源判定。短期场次票据只解决浏览器场次用途，不得进入 URL、模型、普通 metadata 或恢复材料。

**代码位置**：`gateway` ingress签名过滤器；`common/authz/AuthzWireCodec`、`common-a2a/A2aAuthorizationVerifier`、`common/mcp/authz/McpAuthorizationFilter`；`interview-service/security/InterviewAuthorizationFilter`、`InterviewAuthorizationScope`、`InterviewParticipantTicketService` 和 `InterviewController.issueParticipantCredential`。

**关联**：LR-3/5/6/89/140/143/145；KI-157/170/174/202/203；change `unify-versioned-permission-context`任务6.1/6.5/7–9。运行模式保持默认关闭，源码回归不代表已部署启用。

**业务设计补充（2026-11-27）**：业主将从已有人员档案选择为受访者用户，仅参与获准访谈，不能操作业务系统，见 LR-208。现有可信认证与场次用途票据边界仍适用；档案主体接线尚未实施，不能把档案编号直接当平台用户编号。

## LR-2 卡片是导航，按钮是状态动作

**结论**：对话式入口点击「进入访谈」卡片 = 纯前端路由（状态已在对话内由 `startInterviewSession` 推进，点击不触发任何状态变化）；表单式「开始访谈」按钮 = `POST /{id}/start` 状态动作（QUESTIONS_CONFIRMED → IN_PROGRESS）。不变式：**前端进入访谈页时，手里必有 ticket，会话必在 IN_PROGRESS**。

**根因**：对话式的启动动作由发起人那句「开始吧」承载（口头指令即显式动作），模型调工具完成推进；表单式没有对话通道承载这个动作，按钮就是「我准备好了」的声明。对齐原产品四步节奏：开台 → 出题 → 确认 → 显式选择启动方式（AI 主导/辅助），点击开台不是一步到访谈。

**代码位置**：`InterviewTools.startInterviewSession`（A2A 面）；`InterviewController`（表单 start 端点，见 KI-1 待补）

**关联**：LR-1；不建议把对话式点击也做成状态触发（ticket 需跨轮转手或增设取回端点，链路更长更脆）。

## LR-3 三面一体：一个服务三个协议面

**结论**：interview-service 同时暴露治理面（A2A/ReAct，Supervisor 低频委托）、运行面（REST/SSE，前端经 gateway `/interviews/**` 直连，不走 ReAct）、能力面（MCP 公开只读）。三面共享同一批领域服务（一库三读法），会话状态唯一属 interview-service，Supervisor 不持有访谈状态副本。

**根因**：A2A 语义是低频委托，受访者话轮是高频流（15–60 分钟、几百次调用、6 秒 SLO）。若话轮走 ReactAgent：① 决策权落入模型自由意志（硬约束失效）；② 线性消息历史做不了每轮三段记忆重装；③ ReAct 输出直回调用方，播出前质量门无插入点。

**代码位置**：`interview-service` 的 `a2a/`、`runtime/`、`mcp/` 三包；分包刻意让 runtime 不依赖 ReactAgent。

## LR-4 代码定决策、模型只造句

**结论**：话轮管线中追问/换角度/转题/收尾的决策全部由 `engine/` 包的纯函数作出（零 Spring 依赖、可全量穷举单测）；模型每轮恰好一次调用，只按给定决策生成一句话。访中只还原故事，方法论全部留访后（策略提炼类问句被出模闸正则族全局禁止）。

**根因**：凡决策经过模型自由意志必有漏网。原产品「收尾锁」事故的教训：prompt 软约束治不住「受访者说完谢谢，AI 又追问十几次」，改为纯函数硬决策才根治。

**代码位置**：`engine/ProbeDecisionEngine`、`AngleLadder`、`ClosingDetector`、`ProhibitedQuestionFilter`；`runtime/InterviewRuntimeService.synthesize`

## LR-5 状态机三方写入的权限表

**结论**：`interview_session` 状态推进唯一入口是 `InterviewSessionStateMachine.transition`，任何入口不得直接 UPDATE 状态列。推进权限表：→QUESTIONS_CONFIRMED / →IN_PROGRESS 仅治理面（GOVERNANCE）；→CLOSING_LOCKED 仅运行面（RUNTIME，含导演指令触发的收束）；→COLLECT_PENDING / →ARCHIVED 仅补偿器（COMPENSATOR）。乐观锁 `version` 防并发覆盖。

**根因**：治理面（开台/导演指令）、运行面（话轮收尾）、补偿器（归集）三方写同一实体，各自直改状态列必然互相踩踏。曾因权限表按「目标状态→源状态」错位映射导致 6 个调用点中 5 个抛异常、开台后访谈永远无法启动（KI-2）——权限表与调用方分居多文件各自编写、无人对账是根因，防回归靠「每个真实调用点一个单测」。

**代码位置**：`runtime/InterviewSessionStateMachine`；防回归单测 `InterviewSessionStateMachineTest`

## LR-6 脱敏域自洽

**结论**：姓名/手机/价格/地址在**入模前**脱敏，映射表仅存服务端不进任何模型上下文；证据核验、报告原声引用、逐字稿落库、报告任务的全部文本处理**统一在脱敏域内**进行。

**根因**：脱敏发生在入模前，意味着落库文本就是脱敏文本；核验若用原文比对，「李女士」永远对不上「13812345678」。脱敏域与核验域必须同域，代码路径唯一。

**代码位置**：`engine/Sanitizer`（入模闸）、`engine/EvidenceVerifier`（核验）、`InterviewCollectionService`（落库）

## LR-7 导演指令：人工干预的边界

**结论**：导演指令（WRAP_UP / NEXT_QUESTION / PINNED_QUESTION）FIFO 落库消费（原子置 CONSUMED 防双消费）。两条硬边界：① **收尾信号优先于指令**——受访者道别时未消费的指令不得阻止收尾；② 收尾锁定后指令不再消费。PINNED_QUESTION 逐字播出，走质量门（违禁拦截/截断）但**不做换皮比对**（人工指定语义优先）；被违禁拦截则回退引擎决策。

**根因**：人工干预是「决策的另一个来源」，覆盖引擎决策但不污染引擎纯函数（指令消费插在决策之后、造句之前）；但收尾是受访者的权利，优先于发起人的操作。

**代码位置**：`runtime/InterviewRuntimeService.consumeDirectorCommand` 及决策点 ⑤'；`tool/InterviewTools.sendDirectorCommand`

## LR-8 MCP 公共投影只读，受限委托写操作单独授权

**结论**：Interview MCP 的四个公共工具只读已显式发布且来源有效的 L2/L3 逐字稿和派生报告；`submit_transcript` 与 `generate_case_report` 是另外两个受 Auth 签名操作限制的委托入口，分别要求 `interview.asset.submit` 和 `interview.report.generate`，仍核验可信 actor、case/asset 关联及域内规则。提交只新建 PRIVATE 资产；生成报告不会自动公开。未授权的删除、修改、重评级、题目确认和会话控制仍不暴露。Provider 仅在服务端 MCP proof guard 开启时注册。

**根因**：公开可见范围与已委托的私有业务操作不是同一种能力。把受限写操作说成“公开写”会扩大机器可见面；把它们误记为不存在又会漏掉签名操作和资源关系检查。公开投影始终只读，受限写工具必须由逐请求本地 proof 和稳定操作映射保护。

**代码位置**：`interview-service/mcp/InterviewMcpTools`、`config/InterviewMcpConfiguration`、`security/InterviewAuthorizationScope`；`application.yml` 与 `nacos/interview-service.yaml` 的 `tool-operations`/`public-tools`。

**关联**：LR-3/6/143/145；KI-174；change `unify-versioned-permission-context`任务6.5/9.1/9.6。新开关默认关闭，MCP生产接线未据此声明已启用。

## LR-9 skill_hint 只影响首轮

**结论**：Supervisor 的 `skillHint`（supervisor 命名空间）命中本域技能时以激活态开局（注入技能正文 + 收窄工具面）；后续轮次仍以消息历史中最近一次 `skill` 伪工具调用为准，hint 不产生持久隐藏状态。缺席或跨域时回退技能目录注入，行为与升级前完全一致（向后兼容）。

**根因**：幂等且可覆盖；无状态拦截器靠扫消息历史判定激活态，hint 只作首轮捷径。

**代码位置**：`common-skill/runtime/SkillRoutingModelInterceptor`；发送侧 `agent-service` 的 `OfficialA2aMetadataMapper`

## LR-10 报告任务幂等与租约

**结论**：报告任务以「输入快照哈希」幂等（相同 taskType+caseId+assetId 复用同一任务）；已成功且有报告直接返回不再调模型。租约 10 分钟、`lease_epoch` 乐观递增防旧执行复活、retryable/blocked 错误分级、maxRetries 3；**RUNNING 且租约过期纳入重扫**（进程崩溃恢复）。可复制性三轴：全场逐字命中 + L3 资产最高也只到 L2（成功案例不得直接判 validated）；存在转述引用封顶 79 分。

**根因**：AI 只做抽取归纳，等级与分数由服务端确定性规则给出，防模型自证成功。

**代码位置**：`service/InterviewReportService`

## LR-11 收尾双通道与持久锁

**结论**：硬道别（约 30 词表）无条件收尾；软完结（「我说完了/就这些」）仅全部确认题问完才收尾，否则推进下一题；一旦收尾，持久锁生效——后续任何输入只获得极短对等道别，不再产生新问题。

**根因**：治「说完谢谢又追问十几次」；软硬双通道防止受访者阶段性收口被误判为终局。

**代码位置**：`engine/ClosingDetector`、`engine/SignalDetector`；`InterviewRuntimeService` 入口的 closingLocked 分支

## LR-12 禁成功预设

**结论**：`lost/churned` 案例自动启用禁成功预设问法约束与必采清单（真实卡点、竞品胜出原因、决策停滞点）。

**根因**：未成交/流失案例的受访者没有「成功复盘」可做，问成功经验等于诱导虚构。

**代码位置**：`engine/OutlineRouter.noSuccessPreset`；`interview_case.no_success_preset`

## LR-13 live-probe 技能的双消费路径

**结论**：访中造句话术（`skills/interview/interview-live-probe.md`）有两条消费路径：治理面经 SkillTool 换装拦截器（ReAct 内模型自主切换）；运行面经 `SkillRegistry.getByName` 直接取 systemPrompt（library call，不走 ReAct）。话术单一源头，SkillFileWatcher 热更新对两个面同时生效。

**根因**：把话术放技能文件而非硬编码 prompt 的最大红利——调话术不用重启服务，且两条通道不会漂移出两个版本。

**代码位置**：`runtime/InterviewRuntimeService.liveProbeSystemPrompt`；`common-skill` 的 SkillTool / SkillRoutingModelInterceptor

## LR-14 双入口一库三读

**结论**：开台双入口（对话式 A2A / 表单式 REST）调用同一 `InterviewPrepService.openCase`，落同一组表与同一组元数据字段（创建人、组织三级、场景、案例状态、`entry_source` 标记来源）。进度查询（`getInterviewMonitor`、`GET /{id}`）对两个入口无差别——Supervisor 按创建人检索不漏直开场次。

**根因**：不存在「注册回 Supervisor」机制，因为 Supervisor 从不持有访谈状态；两个入口在状态所有者眼里完全等价。

**代码位置**：`service/InterviewPrepService.openCase`；`runtime/InterviewSessionStateMachine.listByCreator`

## LR-15 审批待办以「任务最新 checkpoint」判定

**结论**：审批待办列表（`GET /agent/supervisor/approvals/pending`）的判定依据是**每个 task 最新一条 checkpoint 的 workflow_status 是否仍为 WAITING_USER_APPROVAL**，不是「存在 WAITING 行」。查询路径：先取曾经 WAITING 的 task 集合（只选 task_id 列）→ 按 task 分组取 MAX(id) 定位最新行 → 批量取行二次过滤状态 → 解析快照还原审批卡与 state.userId。

**根因**：`agent_workflow_checkpoint` 按 (task_id, checkpoint_version) 追加写且历史行不删除——任务恢复执行后会写入新状态的行，旧的 WAITING 行还在。若直接 `WHERE workflow_status='WAITING'` 分页，已恢复/已完成的任务会从历史 WAITING 行里被重新捞成待办，前端出现「点了批准还在待办里」的灵异现象。owner 过滤从快照 JSON 的 state.userId 解析（与单任务工作流查询 `assertCanReadWorkflow` 的 owner 制同口径）；解析失败的行在 owner 过滤模式下保守隐藏、在无过滤（治理诊断）模式下保留可见。

**代码位置**：`agent-service/service/SupervisorApprovalTodoService`；权限断言 `AgentPermissionService.assertCanReadApprovalTodos`（复用 `agent.workflow.read`）

**关联**：KI-16；LR-5（同为「状态唯一权威 + 权限分层」思想在 agent-service 的投影）

## LR-16 refresh token 一次性轮换与「出生即吊销」护栏

**结论**：`POST /auth/refresh` 换发新 token 对时，旧 refresh token 用后即废（revoke）；**仅当新签的 refresh token 与旧串不同才执行 revoke**。前端必须以响应的新 refreshToken 替换本地存储。

**根因**：本服务 token 载荷是 `userId|expiresAt|type`、HMAC 签名、**无 nonce 且秒级时间戳**——同一秒内对同一账号重签会得到完全相同的字符串。若无条件先 revoke 旧串再签新串（或反过来），同一秒内的刷新会让新 token「出生即被吊销」，用户会话当场死亡。护栏写法：先签新串、比较、不同才 revoke 旧的。将来 token 格式引入 nonce/jti 后此护栏自然失效可删。

**代码位置**：`auth-service/controller/AuthController.refresh`

**关联**：KI-16

## LR-17 正常请求与显式技能都由模型理解并选择调用（已实施）

**结论**：正常 Supervisor 请求的 Agent/MCP 调用由配有真实能力 description/schema 的 LLM 决定；本次显式指定 skill 时，平台在首轮模型调用前校验、固定版本并加载正文和有效能力范围，LLM 仍结合原始请求理解意图、提取参数、处理缺失与冲突，再逐轮选择调用。技能正文中的调用顺序、条件和结果使用方式由模型遵循，不由平台保证业务步骤顺序。入口关键词、默认 listing、默认 intent、trade 条件和 nextHint 自动交接不属于新默认路径，知识技能与旧 skillHint 只提供提示。

**根因**：用户原始设计中的“按规则调用”指技能正文内已经说明的 Agent/工具协作流程；此前将规则前移到工作流入口，导致模型无法依据任务语义选择，含否定、多意图或新增领域的请求也会被固定分流。仅打开旧 JSON 规划器仍不能实现完整的 A2A/MCP 模型工具循环。2026-10-04 用户最终选择由模型遵循正文的方案，指定 skill 不能成为绕过意图理解的开关。

**实现边界**：AUTO 与 EXPLICIT_SKILL 使用同一通用模型工具循环，不增加 workflow/DAG、技能步骤调度器或业务顺序/完成条件检查。explicit selection 与 LR-9 的建议性 hint 分开；平台硬约束能力范围、参数、身份、权限与审批，正文流程属于模型指引（LR-18、KI-19）。Subagent 同步共享技能契约并复用已有领域 ReAct；访谈运行面的 LR-3/4/5/8/13 边界继续有效。checkpoint、租约和调用账本记录执行事实，不能被模型或技能越过。

**方案位置**：`openspec/changes/archive/2026-10-05-realign-supervisor-tool-and-skill-orchestration/`（proposal/design/specs/tasks）。2026-10-04 修订最终方案，替代 2026-10-03 的 instruction/workflow 双执行器方案。2026-10-05 新请求路径和九 Subagent 契约已实施；本机独立验收 MySQL 仅发现 7 条已终态旧流程记录（3 COMPLETED、4 FAILED），无待恢复旧任务。按 7.4 完成旧 Graph 执行链清理；历史 checkpoint 保留只读查询，不能再恢复执行。该本机结果不代表生产数据库排空。

**关联**：KI-17、KI-19；LR-9、LR-15、LR-18；`docs/supervisor-routing-roadmap.md` 的旧“LLM 失败后关键词兜底”方向由本方案替代。

## LR-18 技能正文为模型指引，调用治理由通用 Graph 执行（已实施）

**结论**：skill 正文中的业务过程是模型遵循的软约束；有效能力范围、参数 schema、认证身份、权限、预算及审批是平台的硬边界。Supervisor 单轮模型节点只提出调用，通用 Graph 的工具执行节点持有业务调用的唯一执行权，避免模型客户端内隐式执行后外层再次执行。Graph 不检查正文步骤顺序、前置业务步骤是否完成或全部文字步骤是否完成。

**根因**：2026-10-04 用户最终选择“模型遵循技能正文”的第一种方案，希望新增技能、Agent 和 MCP 时无需增加业务节点或维护步骤 DSL，降低业务流程与 Graph 的耦合。正文不转换成 DAG，也不增加隐藏的下一合法步骤或流程完成检查器；选择该方案意味着模型可能偏离正文顺序，这一限制已明确接受。

**代码位置**：`agent-service/orchestration/SupervisorModelTurn` 禁止内部执行，`SupervisorToolLoopGraph` 提供固定通用节点、调用级审批和执行边界；`SupervisorToolLoopRunner` 及 `OrchestrationStore` 保存恢复事实。`common-skill/runtime/SkillExecutionContext`、`SkillTool` 与模型/工具拦截器由九 Subagent 复用。基础实现见 `c2f5a4c` 之前的本变更提交，网络与事件修复见 `993cb7e`、`b18ab33`。

**验证边界**：契约测试验证模型节点无工具副作用、执行节点范围/参数/权限/审批守卫以及恢复不重复调用；真实模型场景评估检查正文遵循质量，但通过评估不能证明步骤顺序强保证。新增审批或状态转换调用点仍须遵守 KI-2 防回归要求。

**关联**：LR-17、LR-9、LR-15；KI-17、KI-19；`openspec/changes/archive/2026-10-05-realign-supervisor-tool-and-skill-orchestration/`。

## LR-19 能力身份按协议与连接隔离并转义分段

**结论**：能力身份使用 a2a:agentId、mcp:connection:tool、local:tool；分段先转义百分号，再转义冒号，避免分隔符及字面转义串产生碰撞。它与模型工具别名、实例地址分离，调用选择不得由别名猜测业务身份。

**根因**：不同 MCP 连接可发布相同工具名，协议间也可重名；直接拼接任意分段还会把连接名中的冒号误作边界。稳定身份必须在目录、技能范围与执行端保持同一映射（LR-17/18）。

**代码位置**：`common/agent/CapabilityId`；兼容与序列化测试 `OrchestrationContractTest`。2026-10-04 已完成共享契约，Supervisor 循环仍按任务清单实施。

**关联**：LR-17、LR-18；KI-18。

## LR-20 新调用刷新地址，已接受任务保留原远端关联

**结论**：A2A 客户端按逻辑 Agent 的 endpoint/版本/协议能力变化重建；已经接受的远端 Task 独立保存原请求、描述和客户端，查询/取消使用原关联。进程恢复必须从调用记录重建关联，缺失时明确报错，不猜测当前实例承载旧 Task。

**根因**：Agent 注册地址变化不意味着旧实例上的任务已迁移；反过来，按 agentId 永久缓存又会让新任务继续访问旧地址。两类调用的生命周期必须分离。

**代码位置**：`agent-service/client/OfficialA2aAgentClient`；回归 `OfficialA2aAgentClientTest`，持久化恢复接入按本变更第 6 组继续实施。

**关联**：KI-18；LR-17、LR-18。

## LR-21 技能激活以成功加载为准，执行范围独立于模型工具可见性

**结论**：官方 A2A 执行使用请求专属 SkillExecutionContext；显式技能在模型前校验并固定正文、内容身份及范围。失败的加载不改变激活态，模型与工具拦截器共用该快照，实际越界调用直接拒绝；注册表热更新不替换正在执行的正文。旧 hint 仍是建议，不能覆盖显式选择。

**根因**：仅扫描 AssistantMessage 中尝试过的 skill 调用会把失败调用误作成功，并在下轮读取热更新后的不同正文；仅过滤模型工具列表不能阻止模型提出注册但不可用的回调。

**代码位置**：`common-skill/runtime/SkillExecutionContext`、`SkillRoutingToolInterceptor`；九服务 OfficialA2aAgent 接入共享拦截器和 executor。真实 ReAct 越界调用及显式不兼容无模型调用回归已验证。

**关联**：LR-9、LR-17、LR-18；KI-19。持久化与 Supervisor 已接入；部署验证见验收记录。

## LR-22 通用工具循环保存调用事实，不把不确定结果当作可重试任务

远端 Task 被接受时由官方客户端观察器立即持久化原 descriptor、Task ID 和请求；调用方超时后的迟到接受仍可补入 OUTCOME_UNKNOWN 账本。恢复服务只还原原关联后续查/取消，不创建替代任务；没有远端关联时保留未知状态。完成结果复用不再访问远端。

**结论**：新请求使用 llm-tools-v1 固定拓扑，成功加载的技能和模型消息按 run 保存。skill/request_input 须单独调用，混批返回全部未执行结果。业务执行前账本固定 runId+callId、目标及规范参数哈希；已完成结果复用。执行结果未知时停止继续调用并保留 OUTCOME_UNKNOWN，而不是让模型换一个 callId 重发。

**根因**：模型节点内部执行工具会绕过外部审批；旧消息推断技能或按 nextHints 自动交接会制造隐藏业务决策；网络失败不能证明远端没有产生副作用。新的 Graph 只检查调用级治理，提前完成文字技能流程仍允许（KI-19）。

**代码位置**：`agent-service/orchestration/SupervisorToolLoopGraph`、`SupervisorToolLoopRunner`、`OrchestrationStore`；数据库 migration `20261004_supervisor_orchestration.sql`。2026-10-04 已实现基础循环和控制/审批/待输入回归，远端任务对账及完整发布验收继续按清单实施。

**关联**：LR-17、LR-18、LR-20、LR-21；KI-20。

## LR-23 续接与审批恢复使用原执行身份和累计事实

**结论**：补充输入同时记录 requestId 内容哈希与 checkpoint 的 lastInputId，重复请求先核对输入身份；崩溃后由取得租约的 owner 恢复相同输入而不重复追加。审批决策写入 checkpoint 后可以恢复账本 claim；遇到下一次审批时重放上次回调只返回原调用后的状态。审批绑定每次实际调用及参数哈希。

**根因**：数据库 claim 和 graph checkpoint 跨边界，单独依靠 PROCESSING 或 session 会把崩溃后的内部续接永远锁住，或把旧审批错误地用于下一次调用。新 run 与续接不能混用；普通 chat 与同步/异步入口都必须进入同一个执行 owner。

**代码位置**：`SupervisorToolLoopRunner`、`ApprovalResumeClaimStore.completeRecovered`、`AgentOrchestratorService`、`SupervisorToolLoopGraph.await/executeCall`。执行前检查原 run 租约与取消事实，队列/期限有界；工具完成事实先落库，SSE 故障不会改判 OUTCOME_UNKNOWN。

**异步外层补记**：已授权的状态查询可将仍待审批的任务或工作流行补到原运行的耐久终态。回调重放可能返回下一次审批之前的状态，实例缓存也可能过时，因此不能用二者更新外层账本。读取最新检查点并通过既有输出来源复核后，写入时再次限定原归属、版本和执行租约；只有写成功的一方尝试发送终态事件。事件和账本非原子，未送达不撤销账本结果，也不触发重新审批。实现见 `SupervisorDurableRunProjection` 与两个异步服务。

**关联**：LR-15、LR-18、LR-22；KI-2、KI-283。

## LR-24 技能目录更新与执行快照分离

**结论**：注册表热加载一次发布完整不可变目录；已激活执行继续使用自己的正文、内容身份与有效范围快照，新请求才读取新目录。

**根因**：逐项更新共享索引会让模型看见半个目录，而将目录热更新直接带入执行会改变本次已选技能。目录发布原子性与执行身份固定分别解决两种问题。

**代码位置**：`common-skill/core/SkillRegistry`、`runtime/SkillExecutionContext`；对应并发目录及热更新执行回归。

**关联**：LR-21、KI-23。

## LR-25 Nacos 发布与发现必须保留同一份技能扩展

**结论**：技能 Card 的扩展是显式选择的网络契约，注册与发现两端都必须保留；不能根据 skill 名称补猜 owner/version/hash，也不能因为丢失契约降级为 hint。

**根因**：Starter 1.1.2.3 在 Nacos 双向转换中丢弃扩展。只修 HTTP Card 或只修 Supervisor 一端，会让真实注册链仍拒绝所有显式下游技能。共享适配复用官方 SDK 注册与 endpoint，保持原 latest 发布策略；默认注册未启用时适配不主动开启。

**代码位置**：`common-a2a/NacosSkillCardMapper`、`SkillNacosCompatibilityAutoConfiguration`、`agent-service/registry/OfficialAgentCardDiscoveryClient`；真实混合协议验收 `SupervisorDistributedAcceptanceTest`。

**关联**：LR-17、LR-19、LR-21；KI-22、KI-25、KI-26。

## LR-26 新旧 runner 恢复按持久化身份分离（旧执行器已退役）

**历史结论**：实施早期曾保留新旧 timeline 分别恢复，旧 checkpoint 已选 Agent 时仅允许原目标，目标下线不按 domain 改选，查询和审批均验证原 owner。2026-10-05 本机验收库只读核对发现的旧流程均为终态后，按 7.4 删除旧 graph 执行器；该旧目标绑定规则不再构成可恢复路径。

**根因**：当恢复兼容仍启用时，用新图解释旧审批会改变已批准行为；灰度或注册表变化也不能把旧调用替换为另一个业务目标。此次只检查了本机验收库，不能据此声称生产旧任务已排空。

**代码位置**：历史实现已删除；当前新 runner checkpoint 由 `DatabaseCheckpointSaver` 按 graphName 精确过滤，历史状态由 `DbGraphCheckpointStore` 只读查询。

**关联**：LR-15、LR-22；KI-27（历史问题）。旧远端提交结果未知仍需人工对账，不能由恢复自动重发。

## LR-27 下游显式身份校验属于调用治理，不是业务步骤规则

**结论**：模型只提出发布目录中的本地 skill name/version；平台在审批和 claim 前验证该身份，不从能力 ID 或父技能猜测。确定的无效身份返回模型纠正，已发送调用才进入未知结果对账语义。

**根因**：JSON schema 只能校验形状，不能确认目标实例的发布映射；把无效身份当作未知副作用会无谓停止执行。此校验只约束目标身份，不判断正文步骤顺序或强制调用某个 Agent。

**代码位置**：`SupervisorCapabilityCatalog.validateArguments`、`SupervisorToolLoopGraph.validateCall/prompt`；目录与 Graph 回归、真实模型评估。

**关联**：LR-17、LR-18、LR-22；KI-28、KI-19。

## LR-28 技能热加载需要同步更新发布面，执行快照仍固定

**结论**：注册表完整替换后通知共享 Card 发布器，HTTP 读取最新不可变 Card，Nacos 通过已经启用的官方注册适配异步重发布；失败每 5 秒重试最新待发布版本。生成的本地技能条目按 owner 重建，新增、正文修改与删除均反映在技能描述及 version/contentHash 扩展中。九个服务的 YAML 不再重复声明本地技能。

**根因**：只刷新本地注册表会使远端长期携带旧 hash；直接在文件监听线程注册则让网络故障阻塞目录加载。SDK Card 是不可变对象，必须更新 HTTP 提供者读取的引用，而不是仅重新创建一个未被引用的 Bean。连续更新只保留最新待发布版本，旧发布完成不能清除较新的待发布项。

**代码位置**：`SkillRegistry.onReload`、`SkillAgentCardPublisher`、`LiveSkillAgentCards`、`LiveSkillAgentCardAutoConfiguration`；`LiveSkillAgentCardsTest` 覆盖启动接线、HTTP 路由、增改删和 Nacos 重试。

**边界**：发布与发现为最终一致，Nacos 故障及 Supervisor 的成功缓存刷新间隔内仍可能观察到旧 Card；此时继续拒绝不匹配的显式身份，不猜测或降级。现有执行快照不随发布变化，注册关闭时不会主动开启 Nacos。

**同版本更新**：真实 Nacos 3.1.0 证明 `releaseAgentCard` 对已存在版本不覆盖内容。启动时核对及热加载重发布先使用原 SDK 注册 Card/endpoint，再比对目标版本技能与能力；仅内容不同时调用官方 Maintainer `updateAgentCard`，维持原 version、namespace、SERVICE 寻址及 registerAsLatest 策略。更新客户端按需创建，复用 A2A Nacos 地址与凭据，需配置具有该命名空间 Card 更新权限的 `NACOS_USERNAME/NACOS_PASSWORD`；服务端关闭客户端鉴权也不能免去 Admin API 鉴权。Maintainer 依赖排除额外的非 shaded common/client-basic，使用现有匹配版本 SDK 中的类，避免运行时缺失 gRPC。

**接口依据**：[Nacos 3.1 官方同版本更新 API](https://nacos.io/docs/v3.1/manual/admin/maintainer-sdk/#73-%E6%9B%B4%E6%96%B0agentcard)、[Nacos 3.1 鉴权说明](https://nacos.io/docs/v3.1/manual/admin/auth/)。

**关联**：LR-21、LR-24、LR-25；KI-30、KI-31。

## LR-30 自定义 AgentCard 必须自带属性装配，Starter 条件装配不可依赖

**结论**：子 Agent 以自定义 AgentCard bean（`SkillAgentCardPublisher.publish`）发布技能 Card 时，该 bean 自身的参数所依赖的 `A2aServerProperties`/`A2aServerAgentCardProperties` 不能指望 Starter 的 `A2aServerAgentCardAutoConfiguration` 提供——后者类级 `@ConditionalOnMissingBean(AgentCard)` 会因自定义 Card bean 存在而整体跳过。共享层（common-a2a）统一注册这两个属性 bean（幂等），九服务 Card bean 才能在真实容器装配下启动。

**根因**：Starter 的"有自定义 Card 就不干预"语义与"自定义 Card 构造仍要消费 Starter 属性"并存，条件装配的短路会连带吞掉其 `@EnableConfigurationProperties`。既有接线测试用反射直接 new 参数对象，绕过了容器装配，掩盖了这一点；只有真实进程启动才暴露（KI-47）。

**代码位置**：`common-a2a/src/main/java/com/bkanent/common/a2a/LiveSkillAgentCardAutoConfiguration.java`（属性注册）；九服务 `*OfficialA2aAgent.contractPublishedAgentCard`（消费方）。

**关联**：KI-47、LR-28。

## LR-29 未发送拒绝与已提交结果未知必须区别记录

**结论**：新增调用账本终态 `REJECTED`，只允许从 `PENDING` 原子转入；与执行 claim 竞争时，只有取得 `EXECUTING` 的调用能进入实际工具。明确拒绝的记录不能再次 claim 或被对账覆盖为未知。并行批次使用提交时统一期限，队列中超时且未 claim 的调用记录未执行；已 claim 的调用无法证明取消时保留结果未知。

**根因**：仅返回 EXECUTOR_BUSY 会让账本停在 PENDING；把所有本地超时都当作副作用未知又掩盖真实的未发送事实。目录、审批、执行器容量的治理只限制身份与执行安全，不决定业务步骤，不增加 Graph 节点或规则路由。

**代码位置**：`OrchestrationStore.reject/claim/unknown`、`SupervisorToolLoopGraph.execute/executeCall/awaitUntil`、`OfficialA2aAgentExecutor.executeStream`。下游流式执行受 `agent.a2a.execution.stream-timeout-ms` 限制，默认 300000 毫秒（2026-10-10 由 120000 放宽，适配 gpt-5.6-terra 多轮工具链的单请求时长），超时/中断释放订阅。

**关联**：LR-18、LR-22、LR-23、LR-27；KI-32、KI-33、KI-35、KI-36。

## LR-31 RAG 执行集中与领域权责分离（实施中，未切流）

**结论**：`extract-isolated-rag-service` 选定独立 RAG 服务唯一执行本次 ES 关键词召回、Spring AI Milvus/embedding、融合及通用语义重排，默认双路加重排。领域保留真源、语料、资源授权、生命周期及最终业务排序；通过受控契约影响候选/策略开关，不自己执行某一路。不同知识空间使用独立 ES 索引和 Milvus 集合，集合名称仍不等于访问授权。

**根因**：旧 `split-rag-by-domain` 的共享 common-milvus、域内执行路线会让检索执行继续分散；用户后续明确改为独立服务并迁出清理旧逻辑，且不能将 ES 留在房源域。已有 Spring AI 封装与 embedding 接入应直接复用，不为集中化重写裸 SDK/HTTP 或引入双实现适配器。通用语义排序不能替代领域时间衰减/重要性；足量候选、评分尺度、真源最终检查和可靠事件须分别定义。

**方案位置**：`openspec/changes/extract-isolated-rag-service/`（proposal/design/specs/tasks）。apply 已启动独立 `rag-service`、公共契约、授权及领域迁移实现；任务勾选以实际完成与验证为准。真实配置生效、旧数据映射、回填、在途核对、有界开发切流及水位回滚仍须单独验收；真实 REST 包装继续兼容，无消费者旧 RPC 不要求兼容周期；新增源码不代表运行环境已迁移。旧 change 原样保留仅供历史参考，不再作为本方向实施依据。营销未接入本次 RAG 的独立业务 ES 搜索不被声明已迁移。

**关联**：LR-17、LR-18、LR-19、LR-22；KI-55、KI-56、KI-57。最新个人开发授权明确公司模型为预定目的地，受管内网按 LR-34 的精确 host/CIDR 模式准入，不再要求公开 ES/重排或更换提供方；凭据保护、逐连接校验及真实运行验收仍不可省略。

## LR-32 RAG 逻辑身份、物理键与可见版本分别管理

**结论**：领域持久 revision/tombstone 不因源记录删除重建而归零；新 Milvus 空间使用稳定 UUID 物理键，逻辑 documentId 保存在 metadata。Spring AI delete/add 不被称为原子 upsert；融合与重排前每路命中必须匹配最新账本 revision/hash/schema 且两路已应用。允许暂时漏检，不允许迟到旧正文可见。

**根因**：Spring AI 1.1.2 的默认主键上限为 36 字符，add 执行 insert，取消超时不能撤销已在网络中的旧写。数据库锁只能串行本进程正常执行，不能为多后端制造事务；持久身份及核对补偿才覆盖删除复活和迟到覆盖。旧集合映射不明时不能猜测或删除。

**代码位置**：`common/rag/RagDocumentIds`、`rag-service/storage/SpringAiMilvusDocumentStore`、`rag-service/index/RagIndexService` / `RagIndexWorker`、`listing-master-service/rag/ListingRagOutbox`、`memory-service/service/MemoryRagProjectionService`。

**关联**：LR-31；KI-56、KI-58；真实旧数据及回填/切流仍未验收。

## LR-33 RAG 读取凭据是进程内租约，不是持久化工作流数据

**结论**：真实用户凭据只经专用上下文/RPC 参数传播；异步 run 的有界进程内租约到期或进程重启后需重新认证，不从 userId 或 checkpoint 换发凭据。A2A 使用 auth 所有的短期不透明信标和实际 SDK transport，请求、工具执行及输出前均重新核对当前账号/角色/token，不将 token 或信标塞入模型参数、metadata、RunnableConfig 或 checkpoint。

**根因**：身份定位信息不具持有凭据的证明能力；长期 token 入快照会扩大暴露面，并把已撤销用户的读取权固化到任务恢复。原 SDK 的 Card 自定义客户端未被任务 transport 保留，最小构造器修补已获用户授权，由仓库模块可复核生成而非修改缓存或反射。源码接线不代替当前构建及真实 send/stream/query/cancel/recovery 验收；具体 transport 和任务绑定见 LR-41。

**代码位置**：`agent-service/security/AgentRagCredentialLeaseStore`、`AgentRagCredentialFilter`、`common/rag/RagCredentialContext`；auth/领域/RAG 的 signed principal 与 scope 消费链。

**关联**：LR-18、LR-22、LR-23、LR-31；KI-55、KI-59。

## LR-34 HTTP 校验必须覆盖原始 DNS 答案和实际连接

**结论**：HTTP 仅使用 `rag.http.mode/allowed-hosts/internal-networks`。PUBLIC_ONLY 默认只允许精确获准 host 的公开地址；MANAGED_INTERNAL 显式额外允许该 host 对应的规范 RFC1918/IPv6 ULA CIDR，不能借其他 host 的范围。受管单标签和 host.docker.internal 还须有自己的非空 CIDR map。localhost、环回、链接本地、mapped、组播和其他保留/特殊地址始终禁止；通配、0/0、任意 URL、代理及自动重定向不支持。每次新连接使用不可变策略快照检查全部原始 A/AAAA，绑定已校验地址，保留原 host 的 TLS/SNI/证书校验。

**根因**：预解析后再次按 hostname 连接会产生换址窗口；JDK `getAllByName` 可将 mapped AAAA 折叠为 Inet4Address，之后只按字节长度检查无法证明拒绝全部映射地址。使用 JDK DNS provider 读取记录不等于新增业务 HTTP 客户端，部署须核验 `java.naming` / `jdk.naming.dns` 模块。生产 configured 路径在两种模式都要求非空精确 host 集合；旧公开地址测试入口的空集合兼容语义不能成为缺配置的生产授权。

**代码位置**：`rag-service/security/http/RagEndpointPolicy`、`RagPublicDnsResolver`、`RagDnsRecords`、两代受保护 transport；`storage/ElasticsearchDeadlineReader` 使用同一 ES RestClient 的可取消异步读取。

**关联**：LR-31；KI-57、KI-83；固定Java17 JRE实际命令已核对java.naming／jdk.naming.dns，应用目标与默认检索仍单独验收。私有probe编译需另用真实JDK，不能据JRE版本推断含jdk.compiler。

## LR-35 两路硬过滤必须保留数值边界与时间顺序

**结论**：新 schema 的 NUMBER 使用 double，但仅接受有限、非零不下溢且 `BigDecimal.valueOf(double)` 数值 round-trip 相等的输入；不支持的精度明确拒绝。INSTANT 编码为固定 UTC 九位小数，ES 使用 date_nanos，限制 epoch nanos 在 [0, Long.MAX_VALUE]；不得将此新编码声明为兼容未知旧数据。

**根因**：类型化 AST 仍可能在后端数值转换中移动硬过滤边界；ISO 时间字符串若小数位数或时区不固定，Milvus 字符串比较不等价于时间顺序。SQL DATETIME/DECIMAL 又可能规范化请求值，记忆领域必须在同一事务锁内重新读取持久化表示，再生成完整投影与 hash，否则合法候选会在最终真源核对中被误剔除。

**代码位置**：`rag-service/storage/ProjectionFilters`、`ElasticsearchProjectionStore`；`memory-service/service/UserPreferenceMemoryService`、`SystemConstraintMemoryService`、`MemoryRagProjectionService` / `MemoryRagSearchFacade`。

**关联**：LR-31、LR-32；KI-62、KI-63；旧数据时间编码与真实 MySQL 仍需独立验收。

## LR-36 RAG 管理与依赖权限错误不能借服务写权限或降级放行

**结论**：INSPECT/PROVISION/REPLAY 同时要求 key/空间允许操作、USER 身份、已验签真实 principal 与 adminRoles；SERVICE writer 即使获 operation grant 也不能管理。真实 HTTP 401/403 与 gRPC 认证/权限错误不可重试或降级。Spring AI 1.1.2 丢失 HTTP cause 时，只对其两种 typed retry exception 的完整固定前缀 `HTTP 401 - ` / `HTTP 403 - ` 分类，不扫描任意正文。

**根因**：operation grant 仅验证调用服务，不替代用户角色授权；空 adminRoles 无法阻断原 SERVICE 管理分支。真实依赖权限拒绝若归入普通不可用，会被 ALLOW_DEGRADED 绕过，管理 probe 和实际搜索必须一致保留硬拒绝。

**代码位置**：`rag-service/security/RagAccessControl.admin`、`config/RagRuntimeConfiguration.capabilityFailure`、`config/ManagedRagSpaceRegistry`、`retrieval/RagRetrievalService.classify`、ES/Milvus/BGE 边界及对应反例测试。

**关联**：LR-31、LR-33；KI-64、KI-65；应用默认角色仍为空以失败关闭，选定开发 Nacos 模板明确 ADMIN/BROKER；模板发布不证明运行实例已读取或授权已生效。

## LR-37 确定只读知识调用以首个终态结果为准

**结论**：仅 `local:milvusKnowledgeSearch` 使用 `completeKnowledgeRead` 条件更新；超时、已 claim 的遗留只读调用及迟到结果不能覆写首个完成事实或重发。原一般工具 `complete`、副作用 OUTCOME_UNKNOWN 和 Graph 拓扑保持不变。

**根因**：远程知识读取已无业务副作用，确定失败应作为已完成失败事实供模型观察；迟到成功覆盖超时审计会使 checkpoint 与调用事实不一致。不能据只读工具安全性顺带放宽所有业务工具重试或改变审批恢复。

**代码位置**：`agent-service/orchestration/OrchestrationStore.completeKnowledgeRead`、`SupervisorToolLoopGraph`；生产 Graph 回归覆盖 timeout/late/reuse/legacy claim 与异步专用凭据租约。

**关联**：LR-18、LR-22、LR-23、LR-33；KI-67；本次没有新增状态机 transition 调用点。

## LR-38 记忆扩池累计预算与最终评分快照分开管理

**结论**：一次领域 search 的所有候选和最多两次远程池共用一个评分 asOf；首池与扩池按 documentId 合并、重复身份采用后次候选，合并后重新核对当前 SQL。最终 topK 不提前裁剪候选池，公共候选 metadata 只包含领域声明的返回字段。召回总预算为 max(500, 首次选中路数量之和)；合法显式首池数量不改写，耗尽则不扩池，首池未填满也不盲目追加。

**根因**：逐候选采样时间可把相同输入评分变成遍历时序差异；只用第二池会丢首池幸存者，逐次有界不等于总成本有界。保留候选不能跳过第二次真源变化核对，也不能为补足 topK 重新执行域内召回。owner/user 字段存在于授权索引不等于允许全部公开为候选 metadata。

**代码位置**：`memory-service/service/MemoryRagSearchFacade` 及确定时钟/合池/预算/公共 metadata 回归。

**关联**：LR-31、LR-35；KI-70、KI-71、KI-72；实际评分 profile 注册和真实双路验收仍未完成。

## LR-39 回填页与遗留重建证明均不等于迁移完成

**结论**：memory 回填按源身份和持久投影身份分阶段 keyset 游标做至多500项的单页，包含持久删除身份，在同一领域锁事务重新读取快照并发布同一 outbox；返回游标与 QUEUED receipts，不宣称双后端已应用。个人偏好源、持久身份、游标、scanned 和 receipts 都严格限定当前 owner，ADMIN 亦不例外。最新用户已确认旧索引 RPC 无真实调用方，直接清理 ID-only RPC 与无消费者的 signed listing legacy reconcile/证明链，不再建设旧事务证明或兼容周期。

**根因**：全表扫描持有全局 writer 锁会把迁移成本转成无界在线阻塞；只过滤最终正文仍可能通过游标、扫描计数或回执泄漏他人偏好。历史 ID-only 入口无法证明旧事务，增加无调用方的证明适配只会制造无效迁移负担。正常 index/backfill/outbox 的完整真源装配及 RAG worker 对实际 revision/hash 的核对补偿仍是必要职责，不能因 reconcile 同名而删除。

**代码位置**：`memory-service/service/MemoryRagBackfillService` / `controller/MemoryController`；`listing-master-service/rag/ListingRagBackfillService` / `ListingRagOutbox`。

**完成边界复核**：任务8.1验收受权回填实现、同锁完整快照/outbox及更新/删除交错测试；未知通用知识按规格保持隔离，不要求建设新语料，也不宣称该空间迁移完成。真实回填、两路APPLIED/实际投影水位与切流由1.2/8.2/8.3等运行任务单独验收。同理7.2验收首次消费者切流版本源码/配置清理，不以未部署重复阻塞已完成实现；1.3的当前有效 ADMIN/BROKER、MANAGER 拒绝和个人 owner-only 基线仍需核对，不建设资源 grant 规范，也不能据测试 ADMIN 替代真实身份。

**关联**：LR-32、LR-35、LR-40；KI-73、KI-74、KI-75；逐空间清单见 `docs/acceptance/isolated-rag-migration-inventory.md`。旧 RPC 成功路径要求由最新无消费者直接删除决策替代，真实应用水位、开发切流及回滚仍需验收。已授权执行范围与尚缺真实证据见 `docs/acceptance/isolated-rag-unblocking-steps.md`。

## LR-40 最小业务全读与个人记忆 owner-only 是两种不同权限

**结论**：本期只有 ADMIN 和 BROKER；MANAGER/未知角色不因配置列入允许集就自动准入。ADMIN 全读未删除房源（包括非 ON_SALE），BROKER 仅 ON_SALE。listing-v2 的显式 businessWideRead/activeOnly 与 rag.scope.v2 签名表达业务范围，空资源列表不是通配；RAG 和领域分别按当前 signed principal 复核。个人记忆的所有读写、会话/产物内部访问、回填游标/计数/回执均只属于真实 owner，ADMIN 也不得跨用户；后台维护不能获得用户访问权。

**根因**：用户明确暂不建设业务资源 grant 规范，但对个人记忆要求强隔离。broker_id 是业务归属不是认证 userId；将管理员业务全读推广到偏好会破坏该边界。仅验证入站 owner/body 还不够，更新既存 session 必须检查当前持久 owner；输出前重新认证并核对授权条件，避免执行期间离职、停用、删除、角色失效或 token 撤销后仍获得内容。

**代码位置**：`common/rag/RagAuthorizationScope` / `RagScopeSigner`；`rag-service/security/RagAccessControl` / `rpc/RagRetrievalRpcServiceImpl`；`listing-master-service/rag/ListingRagIdentity` / `ListingRagFacade`；`memory-service/controller/MemoryRequestAuthenticationFilter` / `MemoryController`、`service/MemoryRagSecurity` / `MemoryRagBackfillService`。

**输出复验位置**：最后一次 SQL 或锁内真源评分完成后再认证原凭据并保持 actor 不变，不能将召回后、等待 writer 锁之前的认证当作最终输出认证。房源单 ID 同样依据 SQL 后的当前角色检查，ADMIN 降为 BROKER 后不得输出非 ON_SALE 项；HTTP controller 的响应保护不能替代直接 Dubbo 路径。

**关联**：LR-31、LR-33、LR-39；KI-55、KI-78、KI-79、KI-89；当前源码及运行验收分别记录，不据授权声明测试通过。

## LR-41 A2A 请求信标、任务归属和模型上下文分别保存

**结论**：auth 先验证真实 access token/current account/role，再签发绑定 method/task/requestId/bodyHash/caller/audience/actor 的不透明短期信标。每个 send/stream/get/cancel/resubscribe 都重新签发精确请求绑定，官方 handler 在 TaskStore/队列访问前验证并核对原任务 owner/caller/context；线程、工具与输出使用专用有界租约且前后重新认证。请求签名最长60秒，身份租约最多300秒且不得超过原 token/agent 租约；二者不能混作长期授权。任何 task lease 不得被另一 owner 或在途 lease 覆盖，容量与注册须原子化。

**根因**：A2A 不经过网关，SDK ServerCallContext 也没有自动承载可信凭据。只保护 AgentExecutor 会漏掉查询/取消；ThreadLocal 不会自动跨 SDK/Graph executor 或 SSE callback，metadata 则会进模型和快照。原 SDK 的 URL/Card 构造器及默认重定向 transport 需最小受管修补；仓库生成官方 A2AClient/JdkA2AHttpClient 两个选定源文件的补丁制品并复用 JSON-RPC，不改 .m2、final 字段或重写业务客户端。专用信标不发给 Card discovery，也不得随 redirect 转发。

**发送生命周期边界**：按 SDK 实际序列化的 `configuration.pushNotification` 在官方 handler 前拒绝未支持推送，不能只检查相似字段名。在途 send/stream 必须在 TaskStore／队列副作用之前原子预留；同 owner 也不能替换租约。预留仅在原 guard forwarding 和整个 SDK executor command 均结束后条件释放，不能在模型 executor 返回时释放，否则旧队列关闭或 runningAgents 清理可能干扰新任务。未成功转交的请求可释放其自身预留，但原 owner/caller/context 仍不可更换。

**代码位置**：`a2a-sdk-transport-patch`；`common-a2a/BeaconA2aHttpClient` / `A2aAuthenticatedRequestGuard` / `A2aCredentialContext` / `A2aContextExecutorProvider` / `A2aAuthenticationToolInterceptor`；`auth-service/service/A2aBeaconStore` / `rpc/A2aBeaconRpcServiceImpl`；`agent-service/client/OfficialA2aAgentClient`及专用 executor/Graph lease 接线。

**关联**：LR-18、LR-20、LR-22、LR-23、LR-33；KI-59、KI-80、KI-81、KI-88。当前SDK制品已精确重建／逐字节核验，并经完整本地回归；真实五操作和跨服务当前身份联调仍单独验收，不以 fail-closed stub 宣称正向能力完成。

## LR-42 同一版本清单驱动首启和升级，但不重放历史种子

**结论**：`docker/mysql/init-manifest.tsv` 以固定顺序、目标数据库、不可变版本、SQL 和 schema check 的规范 LF SHA-256 定义初始化；首启执行九步，既有库升级执行六步。共用 runner 先验证全清单、再执行 DDL/检查并记 checksum history，已应用版本不能静默改 SQL/check。fresh-only 种子不对现存库重新播放；本次只补 RAG 与 agent 当前编排结构，不把全仓历史迁移当升级链。

**根因**：MySQL CLI 的 USE 不跨独立连接，MySQL8.4 不支持历史 ADD COLUMN IF NOT EXISTS 写法；Windows CRLF 又能使正确 SQL 的字节 hash 不一致。版本/checksum/schema 三者必须一起验证，容器 healthy 不是结构完成。现有开发库虽房源/偏好为空，仍有17约束、3共享记忆、2用户、3workflow及46checkpoint，不能删库重建。RAG runtime 仅两个控制表 SELECT/INSERT/UPDATE，DDL/备份由单独管理身份完成。

**代码位置**：`scripts/deploy/run-init-manifest.sh` / `apply-migrations.sh`；`docker/mysql/001-manifest.sh` / `init-manifest.tsv` / `checks`；六份受管 SQL；`docker-compose.yml` 首启挂载。

**关联**：KI-37、KI-38、KI-39、KI-82；实际 MySQL 首启、升级、重复执行及保种子已验，隔离恢复副本原计数一致；Nacos paused快照已在独立internal网络恢复，12原config/hash一致且无有效host端口/mount；这不是graceful cold备份。当前应用/config/索引事件水位回滚另验，不把历史全仓初始化债务一并标已修。

## LR-44 共享Dubbo运行依赖与私有直连序列化不属于SDK补丁

**结论**：common-a2a为所有实际共享消费者声明OkHttp运行依赖，官方A2A SDK patch仅保留原依赖和两个transport构造器修补。私有无registry探针固定使用提供方标准支持的fastjson2 wire参数，原URL仍拒绝userinfo/query/fragment；不使用add-opens、不降低Auth签名或provider检查。

**根因**：真实Listing日志的Nacos discovery事件刷新invoker，经Protocol.Adaptive.refer进入RestProtocol及默认OkHttpClientFactory时缺okhttp3.Callback；编译和部分Agent测试依赖不能证明下游Boot运行classpath完整。裸Dubbo直连缺注册协商prefer metadata会回落Hessian2，Java17实际Auth反射失败；官方3.2.15默认支持fastjson2,hessian2，使用可用标准序列化不等于身份绕过。准确区分依赖所有者与真实协议协商，避免把无关库加入官方SDK补丁或为测试放开Java模块。

**代码位置**：`common-a2a/pom.xml` / `OfficialRuntimeDependenciesTest`；`scripts/verification/RagRuntimeProbe.java`。Agent排除未使用的DashScopeAgent自动配置而保留业务DeepSeek，营销两个必要RPC配置采用独立Bean名，不复制模型凭据或删除有效桥。

**关联**：LR-33、LR-41；KI-94～97。真实调用栈仅证明REST扩展加载链，不推断具体provider metadata；无网络链接/round-trip/扫描测试、当前完整制品与实际签名调用分别取证。

## LR-45 DNS记录类型与RPC消费者协议须显式，不靠可达性推定

**结论**：受保护HTTP以同一平台JNDI上下文分别请求A／AAAA，在一个整体deadline内两次成功并校验完整原始答案后连接；不使用混合属性生成ANY、不忽略AAAA错误。纯Dubbo消费者显式consumer.protocol=dubbo，provider协议与HTTP发现保留，不给纯RPC补REST注解或删除官方REST扩展。

**根因**：OpenJDK17多属性查询会转成ANY，Docker内部地址服务处理A／AAAA而当前ANY超时；getent结果不能代替实际守卫。Dubbo3.2.15可把同名HTTP-only通知合成REST通配服务，未限定消费者协议会匹配并触发先HTTP工厂、后REST注解解析。端口或provider name=dubbo正确仍不足以限定消费者。两处修复均用官方受支持机制，不扩大地址／身份权限。

**代码位置**：rag-service/security/http/RagDnsRecords及RagDnsRecordsTest；已有纯Dubbo消费者application.yml及common-a2a官方适配器／配置绑定回归。

**关联**：LR-34、LR-44；KI-98～100。实际旧制品失败与新源码测试分别保存，默认检索与发现调用必须经新制品验证后才完成。

## LR-46 Dubbo字段引用与显式桥共存时，消费方绑定权威桥名

**结论**：Listing身份、检索与索引的ObjectProvider精确限定既有ragPrincipalRpcService／ragRetrievalRpcService／ragIndexRpcService显式桥；保留Dubbo字段ReferenceBean及旧AuthPermission独立用途，不加任意Primary、不回退缺失桥。

**根因**：官方Dubbo3.2.15把@DubboReference字段名注册为接口产品，而Distributed的@Bean又返回同一代理。两个产品对象相同仍有两个Spring候选名字，按类型getIfAvailable会抛NoUniqueBeanDefinitionException。直接new(provider)单测绕过构造器解析，只有真实双候选上下文可覆盖；消除正常引用或扩大旧Auth用途会破坏接线／签名边界。

**代码位置**：listing-master-service/rag/ListingRagIdentity、ListingRagFacade、ListingRagDispatcher及ListingRagIdentityTest；ListingRpcReferenceConfiguration保留原桥。

**关联**：LR-40、LR-45；KI-101。Memory的ReferenceConfig非FactoryBean与RAG直接Dubbo字段并非此模式，不作无证据同类改动；真实领域调用单独验收。

## LR-47 空间诊断共享绝对期限，取消不提前释放实际执行租约

**结论**：INSPECT固定按KEYWORD／VECTOR／EMBEDDING／RERANK执行，排队、惰性构造、阶段等待及后端读取共用一个overall绝对截止时间，阶段仅取剩余预算。线程与队列有界；inspect／provision按空间互斥，Future取消后仍执行的worker必须真实退出才释放租约，worker不发布能力证据。未执行、整体过期、缺probe和容量拒绝不能成为显式降级依据；已调用probe的TIMEOUT保留已知失败，由既有选择阶段与失败策略判断，默认能力仍不就绪。

**根因**：消费者等待超时不等于远端结束。旧全registry synchronized可使其他空间排队，四阶段独立预算和SDK重试又能超过调用期限；仅在线程绑定deadline不能取消同步ES读取。取消Future的完成状态也不能证明schema副作用结束，因此不能据此允许同空间PROVISION。没有执行证据和已知瞬时失败必须区分，否则会错误降级或破坏既有显式降级契约。

**代码位置**：rag-service/config/ManagedRagSpaceRegistry及其并发回归；storage/ElasticsearchProjectionStore与ElasticsearchDeadlineReader以现有受保护异步客户端执行HEAD／mapping；SpringAiMilvusDocumentStore只读schema核对先配置独立单次RetryParam再配置remaining gRPC deadline；RagRuntimeConfiguration为实际Spring AI模型提供单次无退避RetryTemplate，检索执行器继续拥有有界重试。

**关联**：LR-31、LR-34、LR-46；KI-102、KI-110。实际Spring AI自动配置及离线503单次调用、原lazy/base启动分别验证；不新建embedding客户端或裸Milvus CRUD，不承诺取消能撤回远端副作用。私有probe只输出安全计时与操作后重新认证的stage/code，运行能力必须用新制品实测。2026-10-15确认能力证据60秒无自动续验是未修限制（KI-110）。同日实施有界续验：`requireReady`遇到缺失／incomplete／过期证据时按空间单飞续验——恰一个真实四阶段re-inspect（永不PROVISION），并发调用者对在飞Operation有界等待完成闩锁而不竞速，续验占用该空间overall预算（嵌套检索路径经`RagHttpDeadline.capture`取较小期限），失败续验照常发布失败证据使后续读者继续失败关闭；所有既有阶段期限、真实执行租约、失败关闭及协调器唯一发布约束保留。RAG索引调度改为逐tick读取`rag.index.worker.enabled`（`@ConfigurationProperties`可Nacos热重绑），与Memory dispatcher入口检查对齐，实现真实暂停／排空；不引入永久ready、忽略SPACE_NOT_READY或无限重试。

## LR-48 公共RPC安全异常须显式声明，沿官方接口初始化精确注册

**结论**：四个RAG纯RPC接口的七个已有失败方法显式声明unchecked `throws RagException`，消费者与提供方采用同一契约制品。保留异常final字段、构造器、STRICT和Serializable检查，不新增包级allowlist或Java模块开放。

**根因**：Dubbo3.2.15官方SerializeSecurityConfigurator.registerInterface遍历方法声明的异常并递归注册字段类型；未声明的RuntimeException不会因此受信。实际fastjson2 readThrowable拒绝公共RagException，使正确的SPACE_NOT_READY被序列化错误遮蔽。声明异常不改变二进制方法descriptor；官方wire可重建final code／安全field，问题不是无参构造器缺失。

**代码位置**：common/rpc/RagPrincipalRpcService、RagRetrievalRpcService、RagIndexRpcService、RagSpaceAdminRpcService；common-a2a/OfficialRuntimeDependenciesTest逐接口隔离官方初始化及writeThrowable／readThrowable回归。

**关联**：LR-44、LR-46；KI-103。未声明接口先拒绝、实际声明契约后156种code／field组合恢复，未知Throwable与非Serializable对象仍拒绝；离线固定wire ID不是实际协商ID。收到业务错误不等于空间就绪，也不承诺领域HTTP已具该错误映射。

## LR-49 受保护ES连接池由唯一官方RestClient执行reactor生命周期

**结论**：HC4连接管理器设shared=false，由Boot唯一单例ES RestClient启动和关闭原reactor；保留Spring manager.shutdown作为官方幂等后备，覆盖client未构造的INACTIVE资源。原逐连接完整DNS校验、地址pinning、TLS、proxy／redirect拒绝均不变。

**根因**：HC4 shared=true不仅影响关闭，还抑制client的reactor线程；client.start可显示ACTIVE而原reactor仍INACTIVE，连接请求入队直到读取期限。仅构造client或mock响应测试无法证明实际reactor执行。官方pool shutdown以CAS保护资源清理，因此Spring后备不需要自造第二所有者或执行器。

**代码位置**：rag-service/security/http/RagElasticsearchTransportConfiguration及RagHttpTransportTest；package-private manager仅保留原reactor状态枚举供生命周期回归观察。

**关联**：LR-34、LR-47；KI-104。真实Boot单例、ACTIVE到SHUT_DOWN、重复client.close及无client后备均验证；真实HEAD仍在原policy拒绝环回且不连接。源码缺口与当前运行HTTP／schema结果分开取证，不再把该故障归为已修的JNDI ANY。

## LR-50 Milvus集合缺失只按schema操作的兼容枚举分类

**结论**：describeCollection的官方ServerException兼容枚举CollectionNotExists，或同一异常的精确组合getStatus=100且compatibleCode=UnexpectedError，映射SPACE_NOT_READY／vectorSchema；原revision query仍按依赖错误处理。裸R.status=100、DataCoordNA、null兼容枚举及异常文本均不是分类依据。先遍历cause链保留认证、权限、期限和原RagException，再分类缺schema。诊断仅固定操作、nullable数字和枚举，不打印reason／message／目标或异常。

**根因**：SDK2.5.8把现代Status.code和旧error_code合并为ServerException.getStatus，两个命名空间数字不能混同；兼容enum的100是DataCoordNA。v2.4.17官方merr.ErrCollectionNotFound的现代code为100，原merr.Status映射兼容CollectionNotExists，但DescribeCollection proxy为PyMilvus兼容明确把旧enum改UnexpectedError而保留现代100。UnexpectedError旧值为1，同一异常merged100／compatibleUnexpectedError不可能来自legacy fallback，因此该组合确证现代collection-not-found。它仍可能表示notAvailable，不自动证明物理集合缺失或允许覆盖；显式初始化前须结合当前只读catalog。revision查询失败不能自动初始化或变成成功空记录。固定来源：milvus-io/milvus v2.4.17 pkg/util/merr/errors.go:64-66、utils.go:72-91／148-149、internal/proxy/task.go:632-649、internal/rootcoord/meta_table.go:597-633；milvus-proto v2.4.17 common.proto旧enum与独立code字段。

**代码位置**：rag-service/storage/SpringAiMilvusDocumentStore的schema-only检查及既有SpringAiMilvusDocumentStoreTest；ElasticsearchProjectionStore沿原受保护reader输出固定SCHEMA_HEAD／SCHEMA_MAPPING状态、错误码和单调耗时。

**关联**：LR-36、LR-47、LR-49；KI-104。真实运行typed值仍须新制品取证，历史collection_count=0不代替当前错误；HTTP200但mapping不兼容也不是missing-only。安全日志只作为原生产路径证据，不引入旁路客户端或放行PROVISION。

## LR-51 A2A拒绝响应ID须转换为官方支持的Java标量

**结论**：认证／任务访问拒绝沿现有JSONRPCErrorResponse返回固定-32001和安全枚举；请求String／32位Integer id转换为Java String／Integer，null／missing／其他类型使用Java null，不把Jackson节点对象传入官方响应构造器。不扩张SDK支持类型或绕过原鉴权。

**根因**：官方SDK的响应父类Assert仅接受null／String／Integer；JsonNode即使表示合法String仍不属于这些类型，会在处理原RagException时二次抛异常，Starter返回HTTP500空正文。只用malformed body测试使解析失败、id保持null，会错过正常JSON拒绝路径。

**代码位置**：common-a2a/LiveSkillAgentCardAutoConfiguration及LiveSkillAgentCardsTest的官方序列化／Starter Router MockMvc参数化回归。官方Utils ObjectMapper省略Java null id，回归断言缺失而非强行序列化id:null；String和Integer仍核对原值。14组参数化及两个既有Card测试16项、实际guard8项，共24定向通过，不含不存在的A2aInflightRequestGuardTest。

**关联**：LR-41、KI-106；实际正确Listing端点的修复前500证据保留，零delegate交互由本地回归验证，不能据HTTP500补造真实队列或模型零执行。7e7ef1a新四服务发布后，正确Listing9004/a2a单次无专用凭据message/send实测609ms返回HTTP200／JSONRPC2／匹配String ID／-32001／AUTHENTICATION_FAILED，拒绝响应缺陷已运行闭合；队列／模型实际计数仍UNKNOWN，不替代五操作与身份租约验收。

## LR-52 ES对象schema验证兼容官方隐式object表示但不弱化字段约束

**结论**：创建mapping仍显式type=object；读回递归比较仅在expected type为object、actual确实没有type键且具有非空properties Map时接受省略。显式null、nested或其他type不等价；所有properties子字段、两个dynamic strict、date_nanos及格式继续严格校验。已有索引不PUT／覆盖，初始化只复用兼容schema。

**根因**：ES v8.15.3官方ObjectMapper序列化在存在子字段时省略type=object，由properties隐式识别对象；空对象才显式输出type。parser同样只对properties对象推断object。创建的正确mapping与读回JSON并非逐叶相同，原递归subset比较在metadata.type上误拒绝。当前实际单次读回唯一差异正是该省略，25受管字段与双strict均匹配，不能推广为任意missing字段可忽略或放宽数值／日期等价。

**代码位置**：rag-service/storage/ElasticsearchProjectionStore.containsMapping及ElasticsearchProjectionStoreTest的创建读回／已有兼容／冲突回归。官方来源：https://github.com/elastic/elasticsearch/blob/v8.15.3/server/src/main/java/org/elasticsearch/index/mapper/ObjectMapper.java#L701-L744（序列化）、L260-L308（解析）；Spring Data5.5.0 IndicesTemplate／RequestConverter将Document作为TypeMapping传入，不额外嵌套mapping。

**关联**：KI-107、LR-36、LR-47、LR-49；首次PROVISION失败与partial原样保留。7e7ef1a新RAG生产signed ADMIN INSPECT已在原受保护HEAD200／NONE55ms及MAPPING200／NONE28ms验证保留partial，Listing仅VECTOR缺失；mapping误判运行闭合。官方归一化兼容不证明三空间ready，不借此开启worker或直接写后端。

## LR-53 Studio 草稿与回执同事务，生成来源和执行政策保持原身份

**结论**：Studio 的 work/context/UI/run/command 和人工草稿不可变修订归属 agent 库，Memory 只保存未改写的生成成果，sourceArtifactId 用于溯源；不双写正文。seriesId 是稳定成果身份，revisionId/version 是不可变版本。AI 建议另建系列，明确引用基准，不按标题合并。上下文、UI及工作修订号分开。

**根因**：原 Memory artifact 是不可变生成输出，没有事务编辑/OCC及回执接口。跨服务双写无法原子绑定用户修改和幂等结果；把旧 versionNo 当人工版本也会冲突。Studio 修订与回执同事务可在响应丢失时找回原结果，expectedVersion防止覆盖。NEW复用既有异步执行，CONTINUE仅 WAITING_USER_INPUT并冻结原context/skill/allowMcp和有效contextRevision；新增引用需装配授权的不可变内容快照，不能把Studio系列ID误当Memory产物ID。

**代码位置**：agent-service/studio；sql/migrations/20261015_studio_workspace.sql；docker/mysql/init-manifest.tsv。事件水位先于状态读取，接受重放重叠；客户端定时及断线读取权威状态，以覆盖持久事件不可用的回退。工作与原事件保持owner-only，公开能力发现不代表健康、allowedActions不授予权限；能力目录以 `availability` 表达 Agent Card 发现，以 `authorization.status=NOT_EVALUATED` 表达尚未评估具体用户权限，实际操作仍逐请求核验。平台经营的 analytics/reviews/knowledge 分项与 interview 分离；新模型执行使用原审批门，完整领域写策略仍待对接。

**关联**：LR-40、LR-41、LR-42；KI-114。仅完成源码/编译与契约，未应用迁移或声明运行闭合。

## LR-54 比较读取先授权真源，万元只在量纲边界转换一次

**结论**：用户已确认旧 ListingDTO.totalPrice/数据库总价为万元。Studio CNY金额乘10000成为元，单价共享公式为 totalPrice×10000/area 元/㎡；缺面积/总价不假造单价。来源指纹与 compare-yuan-v2 一起隔离旧缓存，先重新读取当前授权来源，再查缓存。

**根因**：旧比较缓存只含ID/AI flag，旧公式直接除面积却标元，既会过时也相差一万倍。旧 compare RPC 仍调用已停用的无凭据 Listing.getListingById，不能为接通前端重新放行旧读取。Studio 只读比较走现有签名READ并复用 common 纯计算，限定候选及来源版本，结果和回执在同一事务登记，不依赖旧缓存/分享入口。

**代码位置**：common/model/ListingComparisonFacts、ListingDTO；agent-service/studio/StudioListingReader、StudioCommandService；compare-engine-service/CompareAnalysisServiceImpl。Listing READ公开接口声明RagException沿LR-48受管序列化；Studio按LR-46精确使用现有桥，不增加重复Dubbo引用。

**关联**：LR-40、LR-46、LR-48、LR-149；KI-115已修复。Compare请求级读取、报告owner/来源版本和显式公开分享已源码验证；真实服务密钥和入口仍待部署验收。

## LR-43 治理重排按响应钉扎模型身份，同 alias 漂移失败关闭

**结论**：`rag-service` 对外部 Reranker-BGE-V2-M3 治理接口（`/api/v1/rerank`，`RAG_RERANK_PROTOCOL=governed`）的重排调用在每次响应上核对 `model.alias/revision/scoring_version/artifact_digest` 与 `score_semantics` 必须精确等于受管配置（`RAG_RERANK_EXPECTED_REVISION`/`EXPECTED_ARTIFACT_DIGEST` 与空间 rerank-profile 的 provider/modelVersion/scoringVersion/scale）。任何一项不匹配抛 SCORING_PROFILE_MISMATCH，不尝试重新归一化或继续用旧分数。请求固定 `truncate=false`，响应声明截断发生即 RERANK_PROTOCOL_ERROR；400/413 映射为不可重试的 INVALID_ARGUMENT，401/403 仍为身份错误。

**根因**：外部服务的模型 alias 是部署级标识，不是推理身份；同一 alias 下 revision、评分实现或 artifact 变化会改变分数尺度（logit vs sigmoid、数值分布）。若客户端只按 URL/alias 信任，模型热替换后旧 profile 的 sigmoid/范围校验会在错误尺度上运行，产生静默的排序偏差而非显式失败。`truncate=false` 若被服务端静默截断，重排分数对应的文本与候选实际内容不一致，无法通过事后校验发现。400/413 是请求参数/预算漂移（配置与预算不匹配），重试只会重复失败并白耗阶段预算。

**代码位置**：`rag-service/src/main/java/com/bkanent/rag/rerank/BgeRerankService.java`（governed 分支与身份核对）、`RerankEndpoint.java`（钉扎字段）、`config/RagRuntimeConfiguration.java`（端点装配）；`nacos/rag-service.yaml`（expected-revision/artifact-digest 与三空间 measured-governed-profile 锚点）、`docker-compose.yml`/`.env.example`（env 接线；2026-11-10 起 reranker 以别名 `bkanent-reranker-dev` 由其自身项目 compose 挂入 bk 网络，本仓不再声明 rerank 专用网络，见 KI-258 根治记录）。

**关联**：LR-31、LR-34；KI-57（目标合规部分已接线，真实联调未做）。分数归一化仍由 `RerankProfile.normalize` 单点执行（LR-31）；身份钉扎值来自外部项目 `docs/capability-results-dev.json` 实测记录，外部升级模型时必须同步更新三处（endpoint env、nacos rerank 段、空间 rerank-profile 的 scoring-version），漏改即失败关闭而非漂移。

## LR-55 记忆逻辑身份、完整事实形状与授权证明分别定义

**结论**：common memory DTO 使用 `(ownerId,domainId,agentId,conversationId)` 复合身份，事项/run/A2A task/domainSession 独立关联；私有偏好 scope 同时包含 domain 与 agent，用长度分帧避免分隔符碰撞。封闭 JSON record 树保留工具 responseData，完整工具信封与执行结果状态分开；摘要和派生内容显式记录来源 revision/hash/grant 依赖，偏好详情页固定 block/content revision/authorization revision。构造器只校验形状，不授予读取、共享、加工或压缩权限。

**根因**：Graph threadId 在现有执行器分别绑定 run 或 A2A task，不能自动当跨 run conversation；同 owner/domain 的不同 Agent 仍私有。任意 Object/框架 Message 会把框架依赖和不可控 wire 传入公共契约；只保留摘要文本则无法证明工具全部响应及原结构事实。分页不固定授权/内容版本会混页；可信来源真实性和当前 grant 必须由服务端核验，而不是 DTO 自证。

**代码位置**：common/src/main/java/com/bkanent/common/memory 的 ContextKey/Association/Scope/JsonValue/ToolGroup/Summary/PreferenceHistoryPage/MemoryException 及两个 focused 测试。MemoryException 只携枚举，无 provider 文本/cause/suppressed/stack；后续 RPC 须遵 LR-48 显式 throws 并验证实际选定 wire。本批不修改既有 v1，不创建闲置 ChatClient 适配或新框架依赖。

**关联**：LR-33/40/41/48/53、KI-117/118；integrate-domain-agent-memory 2.1。官方 fastjson2 异常测试与 ctor-SPI 普通 DTO 测试是分离证据，不能据此声称后续 v2 RPC 同一 wire 已支持两者；当前 ctor-SPI 仅有 RagException envelope。官方接受名单虽按精确类型注册，第三方 handler 仍有类名前缀匹配语义，测试明确保留该限制，不以“精确条目”等同“精确匹配”。

## LR-56 原生压缩只提供候选生成能力，实际窗口采纳候选需要更新边界保护

**结论**：Alibaba 1.1.2.3 的 SummarizationHook 不独立直接注册到生产窗口。公开 MessagesModelHook.beforeModelAction 返回候选，不立即更新 state；外围 ModelHook 可拒绝候选，公开 Hook.getKeyStrategys 可在实际 update 边界校验版本。可复用原生 token trigger/候选能力，但不能把 gate 返回前检查加普通 REPLACE 当 run/checkpoint CAS。

**根因**：原生会把模型异常文本当 SystemMessage 并继续 REPLACE，getText 总结丢全部 responseData，邻域切点不能保证完整工具组。实际测试还证明候选返回后新输入会被普通 REPLACE 丢弃。依赖公开更新策略保护无需反射或框架补丁，但本地策略不提供分布式租约、数据库覆盖或跨库事务。

**代码位置**：common-a2a/src/test/java/com/bkanent/a2a/memory/SummarizationHookContractTest.java；真实 ReactAgent BEFORE_MODEL 顺序、25 次制品测试与四制品 hash 见基础验收记录。fixture 的覆盖/提交/revision 只是可控性证明；生产仍须安全结构投影、来源/grant核验、摘要与 covered 同事务、独立 run CAS、未覆盖尾部恢复及硬预算失败关闭。

**关联**：LR-22/23/55、KI-116/117；change 1.3、5.5、6.1–6.5。未修改默认框架版本或原生产窗口，未以反例通过宣称压缩启用。

## LR-57 memory v2 RPC 用封闭操作集与构造期版本拒绝，信封只做身份不做凭据

**结论**：v2 契约为单一接口（group `bkanent-memory`、dubbo version `2.0.0`、CONTRACT_VERSION=2）加九个封闭 operation 常量；每个请求绑定 `MemoryRequestEnvelope(operation, caller, audience, requestId, bodyHash, contractVersion)`，requestId+bodyHash 构成请求 hash 身份用于幂等/重放关联。版本不匹配在构造期即抛 `UNSUPPORTED_VERSION`，operation 与请求类型在构造期互绑——错误请求无法存在，而不是到服务端才被拒绝。九个方法全部显式 `throws MemoryException`，沿官方 fastjson2 按接口 throws 精确注册异常信封。

**根因**：DTO 层（LR-55）只定数据形状；RPC 层必须额外钉住"哪个请求属于哪个操作"和"哪个版本能上 wire"。放开 operation 字符串或推迟版本校验会让服务器拒绝成为唯一防线，错配请求可穿过序列化层。信封不含凭据、不是 bearer token——当前用户认证与签名核验是服务端 3.x 职责，形状检查在客户端构造期即可完成。permit/交付拆成两段（先许可后交付）对应 D2 可靠交付，许可不能兑换读取权，因此是独立响应类型而非一个授权对象。

**代码位置**：common/src/main/java/com/bkanent/common/memory 的 MemoryV2Contract、MemoryRequestEnvelope、MemoryV2RpcService 及 18 个请求/响应 record；测试 MemoryV2RpcContractTest（6 项：信封 wire 轮转/版本拒绝/形状拒绝/九请求 operation 互绑/分页与 hash/sequence 约束）与 MemoryV2RpcExceptionEnvelopeTest（1 项：真实接口注册后全 15 错误码 wire 轮转）。

**关联**：LR-48/55、KI-118（v2 接口 throws 注册即 2.2 承诺的 ctor-SPI 异常联合边界验证）、KI-126；change 2.2/2.4。Memory v2 当前用户签名与防重放基础见 LR-58；provider/client 尚未接入，不等同于 RPC 运行链路已受保护。

## LR-58 Memory v2 以可信域调用者签名承载当前用户断言

**结论**：域服务先沿自己的入口认证当前用户，再用该服务专属 Memory key 签署专用短时证明；客户端 signer 要求 `AuthenticatedPrincipal` 与请求 ownerId 完全相等。证明绑定固定 caller、memory audience、RPC operation、requestId、canonical body hash、完整 contextKey、keyId、有效期和单次 nonce。Memory 只接受部署配置中明确登记的 caller，并按精确 domain→agent 映射授权，向 Auth 复核 owner 账号仍启用且具备 Agent 使用权限，再以 SQL 唯一键跨实例消费 nonce。A2A beacon 不是 Memory 凭据，用户 token 不进入 Memory proof 或 Memory 持久化。

**根因**：memory envelope 和 ownerId 只是请求数据，不能自证当前用户；共享 A2A request beacon 也只能证明原 A2A 请求，不能授权另一个 memory operation。域服务已经持有入口认证上下文，因此用其专属 key 对精确用户断言签名，同时由 Memory 限定服务可代表的域/Agent，并独立确认用户资格。持久 nonce 处理进程重启和多实例重放；清理保留有效期后 5 分钟缓冲，降低小时钟偏差重开窗口的风险。Caller key 缺失时关闭失败。

**代码位置**：common 的 `MemoryCanonicalHash`、`MemoryRequestSigner`、`MemoryRequestProof`；memory-service 的 `MemoryV2SecurityProperties`、`MemoryV2RequestSecurity`、`MemoryV2ReplayGuard`；迁移 `20261019_memory_v2_request_nonce.sql`。测试覆盖签名绑定、授权范围、用户资格、认证依赖失败、持久 nonce 唯一性。

**关联**：LR-33/41/55/57；integrate-domain-agent-memory 3.1。当前 v2 provider 与真实消费者尚未注册/接入，调用点接线与 A2A 租约续期仍待后续任务，未配置 caller 的运行环境保持拒绝。
**确认日期**：2026-10-19。

## LR-59 共享读取分别核验接收身份、来源引用和当前持久 grant

**结论**：共享请求的 contextKey 表示接收方，sourceContext 保留在 exportRef；两者 owner 必须等于真实当前用户。grant 的接收者绑定 domain/agent/conversation，且 scope、matter、purpose、grant revision、有效期和 DURABLE_EXPORT 投影都必须匹配。域私有工作集要求完整四重 context 相等，ADMIN 无跨 owner 分支。SQL 先查不含正文的 export 元数据及当前 grant，核对不可变 grant 历史快照后才读取一个指定版本；不按 grant 批量返回历史。

**根因**：把来源 context 当调用者身份会误拒合法接收域，放开来源域映射又会扩大调用者权限。只限制 domain/agent 而不绑定接收会话，会让同 Agent 的其他任务复用一次共享许可。exportId/sharedScopeId 都是定位数据；当前 SQL grant 才是授权真源。短事务按 grant→export 顺序加锁，Auth RPC 在事务外执行，正文读取后再次认证并核对当前 grant/export 版本，阻止在 Auth 等待窗口发生的撤回。grant 日期字段按 UTC 微秒截断写入；授权使用原快照时间，不依赖数据库时区。

**代码位置**：`MemoryGrantRequest`、`MemoryShareGrant.Participant`；memory-service 的 `MemoryAccessPolicy`、`MemorySharingStore`、`MemorySharingAccessService`；迁移 `20261019_memory_share_authorization.sql`。共享读取只接受服务端 SQL 记录，不接受请求携带的 grant 对象；索引未追平不影响已获准详情读取。

**关联**：LR-33/40/41/55/58、KI-129/130；change 3.2，4.2 的 grant/export 子集。当前 provider 已有签名 grant 创建/撤回及两阶段 export 接口，10.2 的不可变导出和运行态决策见 LR-85。来源当前删除/撤回及派生依赖复核仍按 3.5/4.7 执行，带上游 grant 的链式导出失败关闭。

## LR-60 精确归档接收与迟到结果只授予受限 SERVICE 交付权

**结论**：Memory 先以当前用户断言准入，再持久保存 caller/context/event/hash/purpose 许可，7 天内允许同一可信 caller 用 SERVICE 身份补交付。SERVICE 交付使用 Memory v2 Ed25519 proof 并受精确 ACL 限制；SERVICE 不能读取、申请新许可、提交摘要或撤回。已知结果事件必须精确 hash 相同；尚未完成调用仅能从已入库 TOOL/ACCEPTED 事实预约一个 callId 的结果身份，首次交付冻结 hash，后续不同内容冲突。ASSISTANT 工具调用提案不等于受理证明。

**根因**：用户租约结束不能让已授权入站事件丢失；让 owner 自动换发用户 token 则会把补交付升级为读取权限。服务签名与持久接收事实的交集限定补交付，且不保存 proof、token 或秘密。源事件、消息 ID 和 sequence 均有唯一约束；会话行锁、严格连续 sequence、真源/回执/待加工 job 同事务，丢回执或跨实例重试不增加消息与观察。乱序显式冲突后重投，绝不静默重排调用事实。

**代码位置**：common 的 MemoryRequestProof/Signer、MemoryResultAdmission、MemoryCanonicalHash；memory-service 的 MemoryArchiveService/Store、MemoryV2RequestSecurity；迁移 130。Native provider 固定原 interface/group/version/protocol，增加 withdrawSource，总计十操作。基础接收与归档由所有官方 Agent 必须使用，不设可旁路的 archive 开关。

**关联**：LR-33/41/55/58/59、KI-131/132；change 3.3/3.4/4.1/4.4。真实执行器可靠事实构造、journal 选择与 Agent 接线另验收；进程内重建/SQL 并发测试不冒充真实 A2A token 续期或目标 Agent 全链验收。

## LR-61 归档摘要覆盖与来源撤回受 SQL 真源约束

**结论**：摘要保存完整结构，采用累计前缀覆盖、当前 conversation revision 和精确来源依赖；全部覆盖消息必须已归档，完整工具组及非等待/非未知结果才可压缩。摘要与 covered cursor 同事务。run/checkpoint revision 属执行器，当前归档 provider 拒绝自称已核对 runVersion 的提交，后续运行面须独立完成 CAS。冷恢复只读有效摘要与全部未覆盖尾部，超过 500 消息或 1MiB 响应返回 CONTEXT_BUDGET_EXCEEDED，保留原文，不裁剪冒充完整。

**根因**：保存摘要不能证明执行 checkpoint 已采用它；失效摘要也不能继续遮住原文尾部。消息/共享来源的版本、删除、grant 和传递依赖必须再查当前 SQL。工作集、实体/事项和共享详情输出前再次检查用户及来源，Auth RPC 不占 SQL 锁。私有来源撤回时保守失效整个会话派生集合和来源导出，读取排除不可用内容；删除立即清正文并保留事件/hash tombstone 和 PRIVACY_CLEANUP job，外部副本未确认时始终 DELETION_PENDING。领域执行账本与业务成功状态不改写。

**代码位置**：MemoryArchiveService、MemorySourceAuthorizer、MemorySharingAccessService、memory_source_dependency 和 memory_processing_job。传递核验限 8 层/500 次，未知领域真源和未支持的链式 export 失败关闭；分页游标含 conversation revision 和末项身份 hash，元数据解析有界，255 字符实体 ID 仍可分页。

**关联**：LR-22/23/55/56/59/60；3.5/4.5/4.7/6.x 的服务端基础，未据此完成 Agent checkpoint 入模/输出接线、异步处理/外部删除 worker 或 RAG 投影任务。用户读取失败不触发工具重执行；档案未确认禁止移除窗口，后续客户端沿相同错误语义接线。

## LR-62 无时区 DATETIME 以 UTC 字面量跨 JDBC 驱动读写

**结论**：Memory v2 许可和 job 的 DATETIME 使用 LocalDateTime.ofInstant(..., UTC) 写入；读取同时接受 MySQL 的 LocalDateTime 与 H2 的 Timestamp，后者以 toLocalDateTime 再按 UTC 解释。

**根因**：MySQL Connector/J 对 DATETIME 的 getObject 返回 LocalDateTime，直接转 Timestamp 会抛类型异常；直接混用 Timestamp/系统时区还会使有效期偏移。真实开发 MySQL 测试首次暴露该差异，固定字面量同时回归两种返回类型。

**代码位置**：MemoryArchiveStore.utcInstant/enqueue、MemoryArchiveService.requestReceivePermit/deliverMessages；MemoryArchiveServiceTest、MemoryArchiveMySqlTest。

**关联**：KI-132、LR-59/60；只调整 Java 读写，不更改已经应用的迁移字节。

## LR-63 Supervisor 工作集缓存只复用数据，SQL fence 与边界复核才控制写入和授权

**结论**：本地缓存按完整 contextKey 分区并受容量、字节数、TTL 限制；它不是身份、授权或写入权缓存。每次工作集检查、许可、交付和摘要提交仍使用当前 actor 证明与来源边界。conversation 一旦登记 writer 行，permit/summary 就必须匹配当前 caller、run、fence 与有效期；释放或过期后不回退到无 fence 写入。SERVICE 只能凭原始精确 permit 补交付。

**根因**：内存快照可减少模型轮次间重复整窗读取，但不能延长授权有效期。仅以 runId/owner 作为分布式锁会允许旧实例在接管后覆盖 cursor 或摘要；仅在模型调用前检查一次也无法覆盖摘要提交、工具调用和输出前的撤回。

**代码位置**：`common-memory` 的 `MemoryWorkingSetCache`/`MemoryWorkingSession`；`memory-service` 的 `MemoryArchiveService` writer fence 和 `checkBoundary`；迁移 140。租约 120 秒，只在受管节点边界续期；模型或工具耗时超过租约时采取失败关闭。

**关联**：LR-58/60/61、KI-133/134；integrate-domain-agent-memory 5.1/5.2/6.4。摘要库提交与 agent checkpoint adoption 是两个事务，提交后 run adoption 失败由 checkpoint/journal 冷恢复，不宣称跨库原子提交。

## LR-64 Supervisor 记忆交付引用不可变 checkpoint，绝不复制业务工具正文到 journal

**结论**：`agent_memory_delivery` 只保存 context/event/run/checkpointVersion/messageOrdinal/sequence/hash/permit/state；原始 user/assistant/tool 事实仍以现有 `agent_workflow_checkpoint` 为恢复真源。permit 在 SERVICE 交付前写入 journal；服务端回执确认后才标记 RECEIVED。writer acquire 和 receive-permit 使用当前 run/fence/事件集合生成稳定 requestId，签名 nonce 每次新建；响应丢失时重试命中同一服务端记录。交付丢回执后按同一 event、hash 和 permit 重建，依赖 Memory 幂等追加，不重新执行工具。

**根因**：无事实源的入口需要 outbox；Supervisor 已有不可变 checkpoint，另存一份完整 JSON 会制造双真源、增加撤回清理面并复制大型工具结果。引用的 checkpoint 版本、消息序号和内容 hash 能检测缺行、变更和错误 run。

**代码位置**：`SupervisorMemoryJournal`、`agent_memory_cursor`、`agent_memory_delivery`，迁移 150；真实 Graph + 数据库 checkpoint saver 集成用例覆盖正常归档与丢回执重建。checkpoint graphName、runnerVersion、owner、session 或 ordinal 不匹配时拒绝重放。

**关联**：LR-60/61、KI-133/134；integrate-domain-agent-memory 4.3/5.4。工具调用响应文本中的 `ACCEPTED`/`RUNNING` 只是回调返回数据，投影态为 `RETURNED`，不能满足服务端“已受理调用”结果许可。

## LR-65 V2 请求、审批、工具观察和最终答复都从当前授权来源通过边界

**结论**：V2 的模型输入只由已授权摘要、历史资料和本次完整消息投影组成；不会再把原始 request context 或 checkpoint 窗口拼入另一条 prompt。模型之后的审批展示、技能与补充问题、工具结果观察和终态答复均需当前来源核验；失效时保存执行 checkpoint 和已完成调用，返回安全错误，并允许同 run 续接原节点。禁用 V2 后，带 V2 checkpoint 的 run 不回退读取原始正文。

**根因**：只保护 `beforeModel`/普通 answer 会留下旁路：历史引用可能在模型之后撤回，等待审批或技能文本仍对外展示；旧 system prompt / request context 会将原始正文重新拼入压缩窗口；对已完成工具再执行一次来补交付会破坏至少一次副作用约束。

**代码位置**：`SupervisorToolLoopGraph` 的 PrepareContext/Model/ApprovalGate/WaitInput/ExecuteTool/Observe/Complete；`SupervisorToolLoopRunner` 的当前输出核验和 memory phase 恢复；`SupervisorMemoryLifecycle`。每 delta/progress 无新增 Memory RPC。

**关联**：LR-22/23/60/61/63/64、KI-133/134；integrate-domain-agent-memory 3.5/5.4/5.10/6.4/10.6。外部 A2A 的 durable export/grant 链仍未实现；当前有历史摘要或前序 run 时，外域能力在调用前失败关闭。

## LR-66 大结果引用只缩小模型视图，补忆必须先核准精确来源再读 checkpoint

**结论**：Supervisor 的原始结构化工具结果仍完整保存在不可变执行 checkpoint 与 Memory 档案。超过内联阈值时只改变入模视图，给出 event/call/版本/hash/执行状态和确定性引用；摘要持久保留这些锚点。`memory_read_result` 是独立只读 Graph 控制节点，单独调用并计入既有工具预算，以 JSON pointer 和有界 JSON 文本分页读取。先从 journal 查元数据，当前 Memory 精确来源授权成功后才打开 checkpoint，返回前再次核验；引用本身不授予权限。

**根因**：直接截断会把不完整结果冒充完整，把已压缩窗口里的来源正文全部回填又会破坏预算。journal 只保存引用，冷恢复仍须通过当前身份和精确来源检查。补忆输出已受独立字符数上限约束，必须内联该页，不能再次转成引用导致递归回取。JSON 文本页含完整度、下一偏移和编码，避免把局部字段或半页当成完整业务结果；分页边界不拆 UTF-16 代理对。

**代码位置**：`SupervisorMemoryResultView`、`SupervisorMemoryLifecycle.readResult`、`SupervisorMemoryJournal.receivedSource/readReceived`、Graph/Runner 的 `MemoryRecall`；common 的 `MemoryToolResultAnchor`、摘要 `toolResults`；Memory provider 校验引用确实对应已归档完整结果的原 call/name/state。

**关联**：LR-61/64/65、KI-138；change 6.2。当前只支持本 Supervisor conversation 中已经 RECEIVED 的执行来源，不扩大到跨域共享或任意 checkpoint。

## LR-67 实体摘要身份来自冻结来源，名称相似不构成实体合并

**结论**：压缩模型只生成严格结构的候选；条目与实体均引用冻结 evidence 下标。新实体 ID 由 context、conversation revision 和候选序号确定，新别名必须逐字出现在所引 USER 文本或工具标量值中；不能用 assistant 自述、元数据键或相似名称建立身份。更新旧实体只引用明确的旧下标、保留既有别名并递增 revision。未更新的实体原样携带到累计摘要，provider 只允许相同内容原 revision 复用，禁止同 revision 改写。

**根因**：让模型指定 ID 或按别名自动去重，会把重名实体错误合并；每次压缩重建所有实体则会丢失旧指代。实体 hash 覆盖自身结构、版本与来源依赖，提交和详情均核验；摘要 hash 覆盖实体和结果锚点。条目支持目标、事实、决定、否定、修正、例外与未决，模型失败字符串、空结果、凭据形状与非法 evidence 均拒绝采用，保留旧窗口。

**代码位置**：`SupervisorMemorySummaryGenerator`、`MemoryCompactionCoordinator.compactStructured`、`MemoryCanonicalHash.entityHash/summaryHash`、`MemoryArchiveService.submitSummary/queryEntities`。

**关联**：LR-55/61/66、KI-139；change 6.3。实体锚点不等于完整事项状态机或自动指代解析，事项关闭/重开与 task 6.6 仍需后续接线。

## LR-68 偏好逻辑块跨本 Agent 会话归并，来源顺序与显式修正决定当前值

**结论**：本阶段偏好归并只接受可信调用者与当前用户签名下的已评估 USER 来源，owner/subject 默认为该用户，scope 固定为 domain+agent 私有，维度取部署注册表。blockId 由完整逻辑键确定；同一来源事件在同一块只产生一个 transition，候选 hash 不同则冲突。原生 RPC 不授予 SERVICE 加工权，也不把来源许可兑换为用户读取权。其他主体、共享偏好、异步评估及 Agent 装配尚未接入。

**根因**：按每句话创建键会丢失历程，按 owner 或 domain 归并又会混入未共享 Agent。处理结束顺序不能决定当前偏好：同 conversation 只比较真实 sourceSequence；跨 conversation 不比较局部 sequence，只有明确 corrects 关系才跨源建立优先级，否则不同值/极性保留未决。更早来源迟到时补入历史，不覆盖新修正。问题/事项约束/其他评估不计为长期偏好；assistant 复述不构成新观察。

**代码位置**：`MemoryPreferenceAssessment`、写入/详情 DTO、`PreferenceHistoryService`、`PreferenceStateReducer`；迁移 160。每块以 revision/OCC 和行锁保护，原回执幂等不受后来 revision 影响。写入者必须也是原消息的可信 source_caller，来源与正文 hash、USER 角色和当前状态均核验。

**关联**：LR-55/61、KI-140/141；change 7.3 及 7.1 的自身私有子集。显式确认只可确认同值/同极性，临时例外不覆盖长期默认。来源撤回使依赖块立即不可读；删除清除可还原的快照/历程正文，保留定位与 hash，外部清理仍由既有 DELETION_PENDING 语义表达。

## LR-69 偏好不可变版本、来源时间轴与 asOf 有效视图分别表达

**结论**：每次成功归并追加不可变 transition 和块 revision 快照；`block.currentState` 是该 revision 归并时的快照，实时消费必须使用详情响应独立的 `effectiveState` 与 `asOf`。临时例外按事项和有效期选择，过期后恢复仍有效的长期值，读取不写 revision、confidence 或 lastObservedAt。极性使用显式字段，否定不伪装成肯定值。

**根因**：把时钟变化写成新观察会污染证据；让旧版本页面读取最新值会混页。分页固定 blockId/content revision/authorization revision，按可信接收时间、来源 context、sequence 和 transition ID 排列。游标 ordinal 是该固定版本的展示位置；入库 ordinal 是归并账本位置。迟到旧源可在新版本时间轴中归位，旧版本排除后来引入的事件，继续页不移位。分页用来源元数据连接上的复合 keyset，不使用 offset。

**时间边界**：`memory_message_observation.accepted_at` 与首次归档同事务保存，重投不刷新；它记录 Memory 源事件首次被接受的时间，不冒充用户原始发言的客户端时间。transition.occurredAt 使用该受信源事件时间，observedAt 记录首次归并观察时间，lastObservedAt 基于来源时间；缺少可信时间的旧源拒绝自动回填。

**代码位置**：`PreferenceHistoryService.read/detail/transitions`、`PreferenceHistoryCursor/Page`、`MemoryArchiveService.deliverMessages/withdrawSource`；迁移 160。来源元数据先授权，才读快照/历程正文，Auth RPC 不占 SQL 锁，输出前再次复核。单块容量为 10000 条、总正文/来源元数据各 8MiB，单响应 1MiB；超过上限显式失败，原历史不截断。来源时间排序包含有界排序，不宣称无 filesort 或已建立性能基线。

**关联**：LR-62/68、KI-140；change 7.4。物理检索片段应携稳定 blockId 转详情；本批不实现 V2 RAG 派发。共享授权与其他主体尚不支持，不能从引用扩大范围。

## LR-70 偏好后台以精确入站事件授权，评估回执与归并分别可靠提交

**结论**：Memory 内部 SERVICE 消费已经与消息同事务入库的 ASSESS_MESSAGE；启用必须同时打开 archive 与 processing，并显式注册 domain→agent 加工范围。来源仍须属于当前可信 caller 的对应映射且密钥配置有效。worker 只读取该 job 的精确、当前有效 USER 证据，不签发 USER proof、不调用通用搜索、不保存用户凭据。来源元数据与传递依赖在读正文前、模型返回后及归并发布前核验；普通用户租约过期不冒充用户续签，也不阻断获准的后台加工。原生 USER 偏好写 RPC 的权限不变。

**根因**：模型和数据库不能共享原子事务，用户在线请求也不能等待模型评估。评估任务使用每次唯一 lease_owner、attempt fence、到期接管、有限重试和安全错误码；模型在事务外、无工具、单次 30 秒超时且 SDK 不自行重试。严格 JSON/字段/结束状态、稳定注册维度、原文值与证据片段核验后，结果和 ASSESSED 状态同事务保存。重启从回执归并，不再调用模型；规则版本、模型标识及规则内容 hash 写入 extractionVersion。归并按稳定逻辑块及同源 sequence 微批排序，历程、revision、索引待办和 job 终态同事务提交；批次失败后逐事件隔离，不让坏候选耗尽其他块的重试。

**修正边界**：模型只判断语义，不选择主体 ID、scope、来源 ID 或 corrects ID。服务端仅链接该维度在同 conversation 的最近较早挂点；跨会话缺少受信关联时不推断被修正对象。无可链接对象的长期修正保留未决，撤销无目标则拒绝。临时例外只采用源消息已有 matter，或逐字出现的 ISO instant 有效期；没有任何可靠适用挂点时不写长期默认。assistant/工具消息跳过模型，问题、事项约束和其他主体不增加偏好证据。分类语义质量不等同于授权证明，参见 KI-142。

**代码位置**：PreferenceProcessingWorker、PreferenceModelEvaluator、MemoryPreferenceProcessingConfiguration、PreferenceHistoryService 的包内追加/同会话关联；迁移 170 的 memory_preference_evaluation 只保存派生结果和来源定位。来源删除在原撤回事务中清除本会话评估正文，保留 tombstone/hash；外部隐私清理状态仍不冒称完成。

**启用与容量**：默认关闭、默认 SHADOW，空加工映射不扫描正文。SHADOW 只保存评估并标记 SHADOWED，不创建生产偏好/索引；切换 PUBLISH 不自动重放旧影子结果。默认微批 4（1–16），最多 4 次（2–10），lease 90 秒（60–300），重试 30 秒（1–3600）；单条输入 16000 字符、最多 32 个注册维度、最多 8 个候选、输出 24000 字符，原档案不截断。各实例使用受管 UTC 时钟且需正常校时；attempt fence 防止过期旧 worker 提交。任务到期按轮询处理，测试使用固定时钟而非假设刚写入的时间立即满足查询条件。

**关联**：LR-61/68/69；change 7.2、4.5 的偏好加工子集。INDEX_SUMMARY/INDEX_PREFERENCE/PRIVACY_CLEANUP 消费者、其他主体/共享偏好及 Agent 装配另行实现，不据本 worker 完成 4.5 或其他任务。

## LR-71 事项状态由显式用户操作推进，关闭证据与压缩覆盖分别校验

**结论**：Supervisor 用户请求的可选 `matterIntent` 单独表达 START/CONTINUE/CLOSE/REOPEN，保留原始 userMessage。模型工具与 A2A/Studio 代建请求不开放此字段；模型说 done、callback 返回和子任务终态均不构成关闭确认。typed intent 与原 USER 消息同档案签名/hash 保存，Memory 只接受当前 USER、原可信 source_caller、同 context 精确已接收来源、有效 writer fence 和 OCC。START 的稳定身份来自 context+源事件；CONTINUE 只选择已打开事项，不增加事项内容版本；关闭/重开追加不可变版本，旧回执幂等且不回退当前视图。

**根因**：事项用于上下文组织，不能决定工具调用、审批或业务完成。用户关闭上下文也不能让待审批/未知结果消失。关闭触发与 token 触发共用冻结覆盖、完整工具组、摘要提交和 run 采用流程；关闭触发另要求当前持久 CLOSED 的 USER_CONFIRMATION，并把 cut 限制为该事项的连续前缀。未归属的精确 START 证据可纳入，其他事项的进行中资料保持原窗口。无安全 cut 或摘要失败不虚报压缩。token 压缩仍保留未决条目，不更改事项状态。

**持久边界**：每条 StoredModelMessage 在创建时冻结 matterId，切换事项不回标旧消息；新增空字段不进入旧 journal JSON，避免恢复时制造新 event。旧 MemoryMessage 的空 intent 不改变内容 hash，新请求签名形状要求尚未启用的 caller/provider 同步升级。关闭待压缩标记进入原 Graph checkpoint；RPC 成功而 checkpoint 未保存时按源事件回执恢复，并重新读取当前真源，禁止采用旧回执版本。

**代码位置**：MemoryMatterIntent、MemoryMatterService、SupervisorMemoryLifecycle、StoredModelMessage、MemoryCompactionCoordinator；迁移 180 的版本表与源事件回执。关联 LR-61/64/65/67、KI-144；change 6.1/6.6。自动事项候选与偏好/经验装配仍属 5.3/7.5。

## LR-72 历史指代先用本地精确锚点，补查不能把不完整扫描解释为唯一匹配

**结论**：只读 `memory_resolve_reference` 复用既有 MemoryRecall Graph 节点与全局工具额度。先匹配当前获准摘要中的稳定实体 ID/精确别名；没有匹配才查同 context 的实体页，最多两页、每页 20。同名不同 ID 必须澄清，不按相似文本合并。末页仍 hasMore 时返回 INCOMPLETE_NEEDS_CLARIFICATION，即使已见一个候选也不声称唯一；无证据返回澄清，brief 和证据随候选返回。

**根因**：引用只是定位信息，不能授权其他 owner/domain/Agent/conversation。接口不接受扩大范围字段，matterId 只在已授权 context 中缩小匹配。Memory 先读派生定位与依赖元数据、检查当前来源后再开正文；Agent 补查后及输出前再次检查，并将消费来源存入 tool/assistant 的派生依赖，撤回后不能通过旧 checkpoint 继续输出。输出和依赖超预算明确失败，不静默删减证据。其他 context 的显式共享入口仍由后续共享任务接入。

**代码位置**：SupervisorMemoryReferentResolver、SupervisorMemoryLifecycle.resolveReference/beforeOutput、MemoryArchiveService.queryEntities/readMatters；关联 LR-55/61/67、KI-144；change 6.6。

## LR-73 事项偏好装配固定身份、评估时点与来源版本

**结论**：偏好装配由已签名的 Memory RPC 按当前 owner、domain、agent 和事项读取；主体固定为 owner，scope 固定为该 domain+agent 的私有 scope。目标匹配只使用部署注册的稳定维度与别名，不调用模型或通用 RAG。服务端为一次装配冻结同一 `asOf`，分别返回 relevance、confidence、activation 和 time weight，并在 token 预算内选择当前有效值/事项例外。既有 `PreferenceBlockKey` 的完整逻辑键及 blockId 不变。

**根因**：事项标签只能缩小上下文适用范围，不能扩大主体权限或变成业务路由。只按维度相关匹配可能混入不相干偏好；使用模型检索会额外增加未授权语义和调用边界。把选择结果当永久缓存又可能让修正、撤回或事项版本变化后的旧值继续进入 prompt。因此每个选择附 block revision/content hash、authorization revision、matter revision 与有效状态 hash；Memory 先核来源元数据再读正文，Agent 在入模、工具调用和输出前重新核验。复用键覆盖 context、事项 revision、当前输入事件；新输入重新装配，同事项同一输入的工具/模型轮次复用。

**运行边界**：注入内容标记为数据而非指令，当前明确请求、政策和授权优先。无匹配、预算受限、偏好附加数据未应用分别表达；认证/授权错误不降级。删除/撤回使旧选择失效；当前错误或变更后的偏好只能在下一次可核验装配中替换，不能把后台尚未归并的修正说成已持久更新。当前仅支持 owner-self 的 domain+agent 私有偏好，不支持其他主体、共享组、经验装配或向量语义检索。

**代码位置**：`MemoryPreferenceAssemblyRequest/Response/Match/SelectionRef`、`MemoryV2Contract`、`PreferenceSelectionPolicy`、`MemoryPreferenceProperties`、`PreferenceHistoryService.assemble/selectionsCurrent`、`MemoryArchiveService.checkBoundary`、`SupervisorMemoryLifecycle.assemblePreferences/modelMessages/beforeTools/beforeOutput`；关联 LR-68/69/70/71/72、KI-140/141/142/144；change 7.5/7.6。

## LR-74 隐私撤回先封锁来源，再按受管投影确认清理

**结论**：撤回/删除在单个数据库事务中先让来源、摘要、锚点、事项、偏好与共享导出失效，并写入只含 context、event、source hash、动作和状态的清理清单；状态查询只返回生命周期元数据。bounded worker 以租约和 attempt fence 领取任务，逐个调用精确投影 cleaner，并记录每个 projection 的回执；仅全部已注册投影完成后才把清理标为 `COMPLETE`。删除立即擦除本地正文与回执正文，撤回保留受限的本地历史但不再允许读取/装配。最终 `DELETED` 来源的迟到事件继续以删除终态拒绝。

**根因**：本地事务无法与外部检索/共享投影原子提交。先撤权可立即关闭旧 checkpoint、工作集和边界读取；无正文 manifest 让异步执行可恢复而不把副本正文保留在任务里；精确 source hash、租约和幂等 cleaner 允许崩溃后至少一次重试，同时避免迟到回执复活来源或虚报删除完成。

**运行边界**：Supervisor 与官方 A2A Agent 的基础 Memory v2 读取、许可归档为必需接入；RAG 投影/搜索及外部投影 cleaner 独立登记和启停。因此清理完成只覆盖本地派生与当前注册 cleaner，不能声称清理未接入的外部索引。任何新 V2 投影启用前必须提供受管 cleaner，并在写入投影前对账 tombstone。用户明确删除会清除本地正文；撤回只冻结并阻断内容访问，保持其可恢复语义。

**代码位置**：`MemoryPrivacyCleanupStatusRequest/Response`、`MemoryArchiveService.withdrawSource/privacyCleanupStatus`、`MemoryPrivacyCleanupWorker`、`MemoryPrivacyProjectionCleaner`、迁移 190；关联 LR-61/65/68/69/73、KI-145/146；change 3.5/4.7。

## LR-75 经验以 owner/domain/agent 为私域身份并以版本化证据定位保存

**结论**：经验逻辑身份绑定 owner/domain/agent，不绑定单个 conversation；每个经验 revision 保存独立快照，证据分开保留 outcome/feedback、occurredAt/observedAt 和精确来源版本定位。`retention_until=NULL` 表示不自动清理；撤回立即停用但保留受限历史，删除清空正文和证据细节，只保留 revision/source hash 等反复投递防复活所需的无正文墓碑。经验读取仍关闭，表结构不代表已有消费者已启用。

**根因**：将经验按 conversation 建键会让跨会话的私有经验重复或无法选择；按 owner 单独建键会跨域/Agent 混入。不可变revision分离修改历史，来源倒排索引让撤回/删除能定位精确派生记录，retention截止值支持治理侧有界保留而不擅自定时抹除事实。硬规则不写入经验表，评分和衰减不能改写政策。

**代码位置**：迁移 `20261021_memory_experience_records.sql`、`MemoryExperienceSchemaMySqlTest`；与 `memory_preference_block/transition`、`memory_share_grant/export` 和 `memory_processing_job` 的现有真实查询计划核验；change 4.2。后续经验写入、评估和检索仍受 8.x 任务门控。

## LR-76 记忆可靠交付只持久引用真源，索引回执由租约围栏

**结论**：Supervisor 的 `agent_memory_delivery` 持久化 checkpoint 版本、消息序号、内容 hash、permit 与交付状态，消息正文仍从不可变 `agent_workflow_checkpoint` 重建；丢失回执时重放同一 event/hash，不重新执行已完成业务工具。Memory 将入站真源、消息回执和加工 job 在数据库事务内提交，受管 SERVICE worker 只处理精确已授权来源，模型/RAG RPC 在事务外执行。RAG outbox 以短 READ_COMMITTED 事务和 `FOR UPDATE SKIP LOCKED` 领取 PENDING/WAITING 事件，使用有界 owner/expiry lease；外部 RPC 仍携带稳定 eventId，终态回写必须匹配尚有效的 owner lease。有限重试、安全错误码及 EXHAUSTED 状态不伪装成索引已应用。可靠归档未确认时保留 checkpoint/journal 和未覆盖消息，不能压缩移除；索引失败不更改领域业务完成事实。

**根因**：给已有不可变业务账本再复制完整正文会制造双真源并扩大隐私清理面；仅有稳定索引事件 ID 虽能支持下游幂等，却不能阻止多个 dispatcher 同时投递，也不能阻止慢 worker 的旧回执覆盖新状态。短领取事务与事务外远程调用避免持锁等待，lease owner 与有效期共同围栏迟到结果。归档交付和领域副作用分离，补记忆只能重放原事实，不能重跑业务工具。

**代码位置**：`SupervisorMemoryJournal`、`SupervisorMemoryLifecycle.flush`、`MemoryArchiveService.deliverMessages`、`PreferenceProcessingWorker`、`MemoryRagOutboxDispatcher`；迁移 `20261021_memory_rag_outbox_lease.sql`。回归包括 `SupervisorMemoryIntegrationTest.completedBusinessToolIsNotRerunWhenLostMemoryReceiptIsRecovered`、偏好 worker 跨实例 lease/revocation 用例、`MemoryRagOutboxDispatcherTest.expiredLeaseCanBeTakenOverAndLateWorkerCannotOverwriteNewerState` 和真实 MySQL `MemoryRagOutboxMySqlTest`。RAG RPC 接口未改变，fixture 验证的是租约/回执边界，不代表本轮真实 RAG 服务联机验收。

**关联**：LR-60/61/64/70、KI-147；integrate-domain-agent-memory 4.3/4.5/4.6。基础 Memory 读取与归档必须接入所有官方 Agent；RAG 索引/投影由独立 dispatcher 管理，未确认接收、认证或授权失败仍按既有错误语义失败关闭。

## LR-77 A2A 记忆仅接入受信任 ReactAgent 完整轮次并按域隔离

**结论**：marketing 与 interview 的实际 ReactAgent 显式注册同一个 common-a2a `AgentHook`：在 `BEFORE_AGENT` 必须读取当前 owner/domain/agent 的获准工作集，在 `AFTER_AGENT` 许可归档完整轮次；进度回调不访问记忆。owner 来自当前 A2A task lease 的已认证 actor，caller/domain/agent 固定在各服务装配代码中；A2A `contextId` 先哈希，只用于会话映射，不作为授权。历史摘要及近期消息按记忆版本/来源依赖复核，summary 只接受有证据的结构候选；token 压缩由可靠提交协调器执行，未决、待审批及结果未知的工具调用组留在未覆盖尾部。基础 Memory 无开关；压缩仍是可选附加能力。

**根因**：A2A beacon 是 task 身份证明，不是 memory 的调用凭据；必须从有效 lease 派生当前用户身份，并用各服务独立配置的 Memory RPC 签名调用。单独使用 contextId 会让同一用户跨 domain/agent 读到不相关私有上下文。把记忆请求放在工具或 progress interceptor 中会重复执行业务或拖慢 SSE；只有 AgentHook 的完整轮次边界能同时读入授权历史、取得实际工具结果并在单次模型执行后提交消息。压缩前沿不得穿过待审批或结果未知的工具组。

**运行边界**：interview 仅接入治理面原生 A2A ReactAgent；REST/SSE、三段上下文、访谈状态机和领域事实源未迁移，task 完成不会闭合访谈事项。Memory 身份、工作集或授权预检不可用时在模型/工具前失败关闭，无降级旁路；当前运行态切流仍须按 change 11.5 验收，前端性能对比不属于本变更范围。

**代码位置**：`A2aMemoryAgentHook`、`A2aMemoryInvocation`、`A2aMemorySummaryGenerator`、`A2aMemoryHookFactory`、`OfficialA2aAgentExecutor`、`MarketingOfficialA2aAgent`、`InterviewOfficialA2aAgent`、`A2aMemoryAutoConfiguration`、`SupervisorMemoryLifecycle`；回归 `A2aMemoryAgentHookTest`、`SupervisorMemoryWiringTest`、`InterviewControllerTest`、`InterviewSessionStateMachineTest`。关联 LR-33/41/61/76、KI-148/149；change 5.5/5.6。

## LR-78 listing/trade/contract 记忆只保存有身份边界的会话证据

**结论**：listing、trade、contract 的实际 ReactAgent 复用 common-a2a 必需完整轮次 Hook，caller、domain、agent 分别固定为 `listing-master-service/listing/listing-agent`、`business-service/trade/trade-agent`、`contract-service/contract/contract-agent`。Hook 只归档经当前租约认证的用户、Agent 和只读业务工具消息；这些消息及其来源哈希说明“本轮看到了什么”，不替代 listing/analytics/contract 的数据库或 RPC 真源，也不产生业务事实。各服务使用自己的 Ed25519 身份私钥；核心 Memory 读取、授权核验与归档没有开关，压缩和索引独立治理。

**根因**：三个 Agent 的读取工具已有领域事实边界，长期会话可帮助解释用户目标和既往结果，但将工具返回的历史快照当作当前业务状态会绕过原有权限与新鲜度校验。复用相同 Hook 可保留冷/热工作集、来源可追溯和完整工具调用组，同时把记忆权限收窄到固定 Agent；身份、存储或授权未就绪时请求必须失败关闭，不能以关闭核心 Memory 开关来绕过预检。

**代码位置**：`ListingOfficialA2aAgent`、`TradeOfficialA2aAgent`、`ContractOfficialA2aAgent`；对应 `a2a.memory` 配置、Compose 环境变量和 `memory-service` trusted caller 白名单；回归 `ExplicitSkillAgentWiringTest` 与 `A2aMemoryAgentHookTest`。关联 LR-77；change 5.7。

## LR-79 compare/media/notification/settlement 的 A2A 记忆按真源与主体边界分别授权

**结论**：四个实际 ReactAgent 都接入 common-a2a 必需完整轮次 Hook，caller/domain/agent 固定为 `compare-engine-service/compare/compare-agent`、`media-worker-service/media/media-agent`、`notification-service/notification/notification-agent`、`settlement-service/settlement/settlement-agent`。Compare 与 settlement 在 memory-service 取得精确域授权；所有服务以本服务 Ed25519 身份签署 Memory 请求，核心读取、核验与归档没有开关。压缩仍为可选。Media 和 notification 目前未登记 memory-service caller，故在可信来源问题解决前其官方 A2A 请求会于模型/工具前失败关闭；media 任务结果只存于进程内 map，notification 工具的查询 `userId` 尚未绑定当前 A2A 租约主体（KI-117、KI-151）。没有新增业务库。

**根因**：完整轮次 Hook 只能持久化本轮获准的对话和工具证据，不能替代领域任务结果真源，也不能把模型提供的用户标识当作调用者身份。读写前必须同时满足来源可恢复、caller/domain/agent 精确匹配和消息主体授权；授权缺口作为入口故障处理，不通过关闭 Memory 或回退旧业务路径规避。

**代码位置**：四个 `*OfficialA2aAgent`、各服务 `a2a.memory` 配置、Compose/.env 示例、`memory-service` trusted caller 白名单及四项 `ExplicitSkillAgentWiringTest`。关联 LR-78、KI-117、KI-151；change 5.8。

## LR-80 无会话标识的一次性 ChatClient 不创建本地对话记忆窗口

**结论**：agent-service 的实际 `AgentChatService.call(systemPrompt,userPrompt,allowMcp)` 调用，以及领域服务的 ChatClient fallback，都是单次任务请求且没有稳定的 `conversationId`；正式 `/chat` 对话沿 Supervisor Graph 与 `SupervisorMemoryLifecycle` 管理累计消息和授权历史。无需给一次性调用套用 ChatMemory/Repository/Advisor，也不能从当前任务或临时请求文本猜造 conversationId。

**根因**：短任务没有跨轮对话边界，给它绑定隐式窗口会把不相关任务串到同一历史；而 Supervisor Graph 已自行读取、核验并装配历史，再由 ChatClient Advisor 注入会重复提供累计消息并绕过现有来源版本检查。

**代码位置**：`AgentChatService.call`、`AgentCapabilityServiceImpl`、领域服务 `*AgentServiceImpl` 的 ChatClient fallback、`SupervisorToolLoopGraph` 与 `SupervisorMemoryLifecycle`；change 5.9。只有未来出现稳定业务会话 ID、明确调用路径且不与 Graph 重叠的 ChatClient 对话入口时，才重新评估本地窗口适配。

## LR-81 历史无匹配与依赖不可用分别提示且当前请求优先

**结论**：A2A 工作集成功返回空历史时标记 `NO_MATCH`，向 Agent 插入不会归档的系统提示；Memory 身份、依赖、授权或版本预检故障标记为失败并在模型/工具执行前拒绝，不插入可降级执行提示。Supervisor 基础工作集始终必需；事项偏好这类附加装配无匹配与其专用 RPC 不可用分别写入当轮 SystemMessage。请求可独立完成时可以不使用缺失的附加偏好；若依赖缺失的历史对象、约定或偏好则向用户澄清且不猜测。新 user event 进入偏好装配复用键，触发局部刷新；当前轮明确修正优先于召回的旧偏好数据。认证/授权失败继续失败关闭。

**根因**：将空结果和依赖故障合并会误报服务状态，或让模型把未知历史当成已确认事实；基础 Memory 依赖故障必须停止执行，而空工作集仍是合法结果。A2A 的内部提示需要从后续归档切片中排除，避免实现指令进入用户档案。偏好读取属于附加能力，可单独没有匹配或未应用；按 user event 刷新可令明确修正即时成为当前输入，但不伪称后台偏好转换已持久化。

**代码位置**：`A2aMemoryAgentHook.noMatchUpdate/failRequiredMemory`、`A2aMemoryInvocation.currentInputStart`、`SupervisorMemoryLifecycle.prepare/assemblePreferences/modelMessages`、`SupervisorToolLoopGraph.prepare/model`；回归 `A2aMemoryAgentHookTest.noMatchIsReportedSeparatelyAndMissingHistoricalReferentsAreNotGuessed`、`SupervisorMemoryIntegrationTest.memoryUnavailableBlocksModelAndTools`、`explicitCurrentCorrectionOverridesAnOlderRetrievedPreference` 与 `missingAndUnavailableHistoricalPreferencesHaveDistinctPromptStates`；关联 KI-152、LR-73/96；change 5.10/11.5。

## LR-82 硬规则只由受管配置与授权入口维护，经验不能改变规则

**结论**：记忆约束种子来自 `system-constraints.yml`，启动 bootstrap 仅对数据库中不存在的 key 执行插入；已有内容、手工修改或停用状态均保持原样。后续修改和停用只能通过现有受权约束维护入口，经验评估、反馈和时间权重不能写入或重启硬规则。历史 skill/workflow 文字继续作为模型提示，由通用 Graph 按当前能力、权限、预算和审批执行调用，不转换成业务 DAG。

**根因**：软经验的正面结果、重复使用和近期读取都不能授予政策修改权；将初始化脚本当作持续覆盖同步会重新启用人工停用的规则，解析历史流程文字也会绕开已确立的模型选择与审批边界。Bootstrap 的“只补缺”及维护入口的授权分离同时保留初始化可恢复性与运行期治理。

**代码位置**：`memory-service/src/main/resources/system-constraints.yml`、`SystemConstraintBootstrapRunner`、`SystemConstraintMemoryService.bootstrapMissing/upsert`、`MemoryController`、`MemoryRagSecurity`；回归 `SystemConstraintBootstrapRunnerTest.disabledDoesNotReadOrWriteAndEnabledOnlyAddsMissing`、`MemoryRagLifecycleTest.bootstrapOnlyAddsMissingAndConstraintUpsertHandlesDisableRevive`；业务流程边界见 LR-17/LR-18；change 8.1。

## LR-83 经验只由可信结果或同一私域的用户反馈形成，检索不产生新证据

**结论**：本 change 采用用户确认的两类经验来源：受信域的真实结果事件，以及绑定同一 owner/domain/agent/conversation 已归档 USER 消息的用户反馈。业务结果只接受 operation-bound SERVICE 签名且在部署 allowlist 中启用经验发布的 caller；caller/domain/agent 必须精确匹配，配置默认关闭。反馈还必须绑定当前经验 revision。事件收件回执、幂等身份和 `ASSESS_EXPERIENCE` job 与结果一起持久化；worker 只验证精确来源并以 lease 和 expected revision 提交一份新快照，过期评估失败关闭。经验身份及来源查询统一按 owner/domain/agent 隔离；检索仅在当前范围内核验来源 revision，以版本化相关性、置信度、启用度、半衰期时间权重和 token budget 选取，读取不刷新观察时间或确认时间。硬规则仍由 LR-82 的受权入口单独维护。跨用户分享只能通过 LR-90 定义的独立受治理归纳对象，不能从私有经验行或 grant 推导。

**根因**：模型自评、请求已受理、检索命中和经验复用都不能证明真实业务结果；userId 或来源引用也不能单独证明反馈者拥有被引用消息。异步评估必须防止重试重复计分，并在多个旧 revision 竞争时阻止迟到 worker 覆盖新反馈。经验 ID 是调用方提供的稳定本地身份，查询若遗漏 owner/domain/agent 会把同号经验的证据混合；缓存命中也必须重新核对当前经验版本和来源授权。共享经验还需要独立治理批准和不可还原的脱敏契约，因此不得借现有私有行或 grant 推断共享权限。

**代码位置**：`MemoryExperienceOutcomeRequest`、`MemoryExperienceFeedbackRequest`、`MemoryExperienceService`、`MemoryExperienceProcessingWorker`、`ExperienceSelectionPolicy`、`MemoryV2RequestSecurity`、`MemorySourceAuthorizer`、`MemoryExperienceProperties`；迁移 `20261021_memory_experience_records.sql` 与 `20261021_memory_experience_processing.sql`；回归 `MemoryExperienceServiceTest` 的幂等重试、过期 feedback、跨 owner 同 ID 隔离、负反馈停用/重新确认、删除墓碑、评分与 token 预算用例。关联 LR-75/LR-82/LR-90；change 8.2/8.4。当前 publisher 与处理开关默认关闭，代码验收不代表真实业务域已开始发布经验事件。

## LR-84 私有记忆候选须在重排前取得当前真源许可

**结论**：memory v2 私有检索使用单独的 `MEMORY_SEARCH` 签名 RPC 和短期 owner/domain/agent scope；RAG 将不可覆盖的 owner、domain、agent、active 条件加到两路召回。融合后、把候选正文发送给通用重排前，RAG 只把候选稳定 ID、source type、revision、schema 和内容哈希交给 Memory 的专用许可 RPC；Memory 按当前投影事件、来源版本/哈希、删除状态和派生来源复验后只返回允许的 ID。许可失败关闭，Memory 最终仍以当前 SQL 真源装配正文并复验身份。协作候选 scope 还绑定接收方 domain/agent/conversation、matter、purpose 和明确 grant；Memory 对照当前导出 revision/hash、接收方投影回执、grant 历史快照及全部来源依赖，仅授予仍有效候选的 ID。

**根因**：如果在重排后才检查当前权限，已撤回、过期或跨域的旧索引正文已经进入重排模型。索引字段和 namespace 只能缩小召回，不能证明派生来源及共享 grant 此刻仍有效；RAG 需要在取用正文前调用唯一真源许可点，Memory 还需要在结果输出前复核当前事实。

**代码位置**：`common/src/main/java/com/bkanent/common/rag/MemoryRagAuthorizationScope.java`、`RagCandidateReference.java` 与 `RagCandidateAuthorizationRequest.java`；`rag-service/security/RagAccessControl`、`retrieval/RagRetrievalService`、`retrieval/RagMemoryCandidateAuthorizer`；`memory-service/service/MemoryRagCandidateAuthorizationService`、`MemoryRagSecurity`、`MemoryRagSearchFacade` 及偏好/经验服务。候选只授权 ID 的回归在 `RagRetrievalServiceTest`、`MemoryRagSecurityTest` 与 `MemoryRagSearchFacadeTest`；协作候选的当前来源删除、grant 撤回和旧索引回执回归在 `MemorySharingWriteServiceTest`。

**关联**：LR-31、LR-32、LR-33、LR-83；change 9.1–9.5。

## LR-85 共享导出先持久确认，再独立跟踪每个接收方的索引状态

**结论**：只有来源 owner 的受签名写请求可创建/撤回不可变 grant。导出提交记录来源调用 ID、请求 hash、精确来源依赖和内容 hash，状态先为 `PENDING` 且不返回可读引用；第二个绑定版本和 hash 的提交请求在重新核验 grant 与来源后才转为 `COMMITTED` 并返回稳定引用。协作投影按明确 recipient domain/agent/conversation 分开写入 RAG，持久索引状态由各 outbox event 的围栏回执汇总；撤回立即改变 SQL 授权状态并为当前投影排入删除事件，墓碑确认后报告 `INDEX_REMOVED`。旧提交记录没有新运行态回执时仍按已提交来源读取，索引状态视为 `NOT_REQUESTED`。共享写事务使用独立锁行，不与消息/RAG 写路径形成反向锁序。

**根因**：引用和 namespace 都只是定位符，不能授权读取；索引就绪也不能决定导出是否已持久提交。分开记录 sourceInvocationId/request hash、durable state 和每个 recipient 的索引回执后，重试可以复用同一版本、索引延迟不会隐藏 SQL 真源，撤回可以立即拒绝正文并让异步删除保持可观测。

**代码位置**：common 的 `MemoryShareGrantManagementRequest`、`MemorySharedExportSubmitRequest`、`MemorySharedExportCommitRequest`、`MemorySharedExportStatusResponse` 和 `MemoryCanonicalHash.sharedExportHash`；memory-service 的 `MemorySharingWriteService`、`MemorySharingStore`、`MemoryV2RagProjectionService`、`MemoryRagOutboxDispatcher`；迁移 `20261021_memory_shared_export_runtime.sql` 及部署 manifest。`MemorySharingWriteServiceTest` 覆盖签名创建、重试冲突、两阶段提交、每接收者索引确认和撤回墓碑；`MemorySharingAccessServiceTest.committedExportsWithoutNewRuntimeReceiptRemainReadable` 覆盖迁移兼容。

**关联**：LR-59、LR-84；KI-154；change 9.2、10.2。不以持有 export reference 或 RAG document ID 授权。

## LR-91 协作候选许可只核验当前投影、grant 与来源并返回ID

**结论**：COLLABORATION 空间在RAG双路召回前固定owner及recipient domain/agent、active、grant过滤。可达入口为受签名保护的 `MemoryV2RpcService.searchCollaborations`：Memory从当前SQL生成精确purpose/matter/接收方下有效grant集合签入短期scope，无授权grant不调用RAG。重排前，RAG以候选ID、source type、projection revision、schema和hash调用独立Memory许可RPC；Memory锁定候选核验事务，检查投影事件身份与规范hash、共享导出当前COMMITTED版本/hash、对应接收方投影回执、可信scope中的owner/recipient/matter/purpose和grant revision/状态/时间窗，再按导出版本逐项复核其来源依赖。共享导出写入与候选许可都先按grant ID稳定排序取grant锁；写入再更新export和投影账本，授权回调在grant锁后核验投影，避免两条路径反向取锁。删除、过期、撤回、冲突或无匹配只排除该候选；真源或授权依赖不可用则整个许可请求失败关闭。许可响应只返回稳定document ID，不读取或传递正文；RAG不得在获准前把候选内容交给重排。RAG正文只作为短暂候选，Memory用SQL当前COMMITTED导出和安全payload策略重建结果，并在用户proof复核后再次核验；COLLABORATION只许可受限搜索投影，详情读取仍需DURABLE_EXPORT。合法派发后发生的撤回不能收回已发送正文，但Memory最终查询仍复核当前版本与授权。

**根因**：索引中的grant字段及旧event回执都只是召回线索，不能代表此刻授权；候选正文若先到通用重排模型，之后的SQL拒绝无法撤回已经发生的数据派发。把协作候选权限放在Memory真源内核验且只回传ID，保留Memory为唯一授权点，RAG继续唯一执行搜索与重排，并让真源依赖故障与普通过期候选得到不同的失败语义。

**代码位置**：`MemoryRagSecurity.verifyCandidateCaller`、`MemoryRagCandidateAuthorizationRpcServiceImpl`、`MemoryRagCandidateAuthorizationService.collaboration`、`MemorySharingStore.findCurrentGrantForUpdate`、`MemoryV2RagProjectionService.sharedExport`、`MemoryCollaborationSearchService`、`MemoryRagSearchFacade.searchDomainCandidates` 和 `MemoryV2RpcServiceImpl.searchCollaborations`；测试为 `MemorySharingWriteServiceTest.collaborationCandidatesRequireCurrentGrantAndSourceBeforeAnyBodyCanBeReranked`、`MemorySharingWriteServiceTest.collaborationSearchReturnsCurrentSqlProjectionAndWithholdsRevokedCandidates`、`MemoryRagSearchFacadeTest.collaborationSearchSignsExactRecipientGrantPurposeAndMatterScope`、`RagRetrievalServiceTest` 的拒绝许可零重排用例，以及共享详情拒绝COLLABORATION-only grant的既有回归。

**关联**：LR-84、LR-85；KI-56；change 9.2、9.5。

## LR-86 A2A终态内容直传，跨域记忆导出只接收受限owner授权

**结论**：A2A display 继续在响应正文/结构结果直接返回，默认终态正文上限为64,000字符；Supervisor消费同一终态artifact并直接保留现有content/result，不因存在记忆引用而重复调用 Memory。显式 durable export 只能从 Supervisor 可信运行上下文的 `durableMemoryExport` 指令进入 `supervisor.memoryExport`，模型输出和工具参数不能生成指令或 `memoryRefs`。agent只在当前turn归档确认后创建以当前认证用户签名的grant，且来源限定为最终ASSISTANT消息；根字段只允许 `MemorySharedExportFields` 的安全集合，选中的payload与brief合计UTF-8字节不超过24,576，最多32个字段、64个接收方和30天有效期。协作索引只从已提交不可变export投影；只有 `DURABLE_EXPORT` grant 才允许详情读。terminal `memoryRefs/exportState/memoryVersion/memoryIndexState` 由服务端放在终态artifact metadata与结构part metadata，客户端仅接受 `terminal=true` 的回执并继续把原正文、结构字段和终态状态传入Supervisor执行事件。

**根因**：A2A内容是当前获准调用的工作结果，引用是后续共享对象的定位信息；若以引用代替正文会破坏现有Supervisor和SSE消费契约，若从普通metadata或模型JSON接受引用则可伪造权限状态。分开保留直传内容、受限owner签名grant、不可变payload投影和终态服务端回执，能让索引延迟不阻塞业务完成，也避免跨域只凭引用继承权限。

**代码位置**：`common/src/main/java/com/bkanent/common/agent/DurableMemoryExportDirective` 与 `common/memory/MemorySharedExportFields`；`common-a2a` 的 `A2aMemoryAgentHook`、`A2aOutputNormalizer`、`OfficialA2aAgentExecutor`；`agent-service` 的 `OfficialA2aMetadataMapper`、`OfficialA2aResponseNormalizer`、`OfficialA2aAgentClient`、`A2aExecutionService`；`memory-service/MemorySharePayloadPolicy`。回归覆盖指令allowlist/大小边界、可信metadata入口、final-assistant单源与USER签名grant、服务端终态metadata、传输client、伪造字段剔除和Supervisor事件结果。

**关联**：LR-59、LR-85；change 10.1/10.3。A2A/Memory代码回归不等于真实前端浏览器与部署拓扑验收；10.4–10.7仍分别验收。

## LR-87 SSE 父任务订阅只接受直接关联子任务并按会话核验回放游标

**结论**：实时及持久回放共享 `SessionStreamVisibility.isVisibleToTask` 的可见性和直接父任务关系：无 task 过滤时保留兼容行为；指定 parent task 时只接收 `taskId == parentTaskId` 的父事件及 `metadata.parentTaskId == subscribedTaskId` 的直接子事件，不递归收取孙任务。回放 SQL 用参数化的 JSON 父任务条件缩小候选，结果返回前再执行同一 Java 关系校验。`Last-Event-ID` 查找同时绑定 sessionId/eventId，回放与实时重叠按 session sequence 去重。子服务提交的 parent、visibility、terminal 和 memory receipt 元数据先剔除/脱敏，再由可信 Supervisor 请求和服务端终态结果写入。

**根因**：taskId 是单个执行者的身份，不能表达父调用所订阅的完整结果；仅对实时流加父子过滤会让断线重放静默丢掉子成果，仅信任客户端 metadata 又允许子任务伪造父链或终态回执。跨会话复用 event ID 还会把另一会话的序号当作游标。持久和实时出口必须共用关系规则，绑定会话后才能保持回放一致且不越权。

**代码位置**：`common/agent/SessionStreamEvent`、`SessionStreamVisibility`；`agent-service/stream/InMemorySessionStreamService`、`SessionEventAuditService`、`service/A2aExecutionService`。回归 `SessionEventAuditServiceTest`、`InMemorySessionStreamServiceTest`、`A2aExecutionServiceTest`；关联 KI-156，change 10.5。

## LR-88 Agent 输出统一脱敏，持久共享导出对敏感材料失败关闭

**结论**：跨服务展示/协作结果经 common `AgentOutputSanitizer` 递归移除敏感字段、对包含凭据或私有执行材料的自由文本整体替换；共享导出的 payload 字段由固定 allowlist 限制，brief 与递归字符串值经相同检测器核验，命中时拒绝写入而不截断保存。SSE 事件、terminal metadata 与输出 normalizer 复用统一策略，服务端可信生成的 terminal memory receipt 在远端值过滤之后单独映射。

**根因**：字段名过滤挡不住普通 `note`/`summary` 字段里的 bearer、凭据或脱敏映射；反过来，对已授权面向用户的结果可安全隐藏敏感段，但对不可变共享载荷做静默替换会令 owner 签认内容与实际导出内容不一致，因此共享写必须拒绝并由来源域修正。把 terminal receipt 和子端普通 metadata 混为一体会允许远端伪造权限状态。

**代码位置**：`common/agent/AgentOutputSanitizer`、`common/a2a/A2aOutputNormalizer`、`common-a2a/A2aMemoryAgentHook`、`agent-service/client/OfficialA2aResponseNormalizer` 与 `service/A2aExecutionService`、`common/memory/MemorySharedExportPolicy`。回归 `AgentOutputSanitizerTest`、`A2aOutputNormalizerTest`、`MemorySharedExportPolicyTest`、`A2aExecutionServiceTest`；关联 KI-155/KI-156，change 10.3/10.5/10.7。

## LR-89 [SUPERSEDED] 旧 HMAC 会话票据密钥已由数据库摘要票据替代

**结论**：旧 `INTERVIEW_TICKET_SECRET` HMAC 方案不再是当前票据机制。访谈票据改为 256 位密码学随机值，服务仅持久化 SHA-256 摘要，并通过已登录用户的受鉴权领取接口发放；无需在 Interview 使用共享签名密钥。Gateway 登录签名与 A2A/MCP Auth context 是独立身份凭证，仍按受管密钥配置和本地验签执行。

**根因**：ticket 已不再承担登录身份或长期会话签名。随机高熵值的摘要比保留第二套长期 HMAC secret 更简单，也避免不同服务共享会话签发密钥；认证用户、场次关系、用途和票据撤销状态分别由签名上下文与域数据库校验。历史 `INTERVIEW_TICKET_SECRET` 配置只属于已关闭的旧机制，不可据此恢复 HMAC fallback。

**代码位置**：`interview-service/service/InterviewParticipantTicketService`、`security/InterviewAuthorizationFilter`、`runtime/InterviewController.issueParticipantCredential`；旧行为见 KI-157。

**关联**：LR-1/145；KI-157/202；change `unify-versioned-permission-context`任务8.1/8.2。旧签名票据不应再被新入口接受；历史存量凭据扫描仍待 KI-202。

## LR-90 域共享经验是无个人来源链接的独立治理归纳

**结论**：私有 `MemoryExperience` 永远按 owner/domain/agent 授权。跨用户共享另用 `MemoryDomainExperience` 与独立 SQL 表，发布要求签名用户同时具备受管治理权限、调用方治理发布 allowlist、精确 domain/agent 范围，并显式确认独立非个人归纳及保留授权；发布必须携带有效期限、用途、政策版本和不透明治理审查引用。共享读模型不包含 owner、私有经验 ID、来源 ID、grant 或审查引用，查询只按认证 domain/agent 限域。来源删除不会级联删除该独立归纳；只有保留授权仍有效且该共享对象未被治理撤回时才可读取。撤回以新版本更新状态并清空当前可读载荷；调用方在装配和输出前用 `checkDomainExperienceUse` 核验原 revision/hash 仍是有效当前版本。

**根因**：复用私有经验行或现有共享 grant 会把个人证据读取权限误当成域知识权限；把来源引用嵌入共享文本又会令共享读者重建个人来源。单纯过滤新查询还不能约束调用方已装配的旧内容，因此共享身份、审批审计、当前载荷和版本复核必须独立，且旧版本失效时不能返回其正文。

**代码位置**：common 的 `MemoryDomainExperience*` RPC DTO 与 `MemoryV2RpcService`；`MemoryV2RequestSecurity`、`MemoryExperienceService`、`MemoryV2RpcServiceImpl`；迁移 `20261021_memory_domain_experience.sql`。回归 `MemoryDomainExperienceServiceTest`、`MemoryV2RpcContractTest` 覆盖治理权限、domain/agent 隔离、不可还原引用、来源删除保留、撤回和使用前版本检查；change 8.3。

**关联**：LR-59、LR-83、LR-84；change 8.3、9.2–9.5。

## LR-92 Nacos开发配置发布遵循服务端显式认证模式

**结论**：`NACOS_AUTH_ENABLE` 同时决定开发Nacos服务端与一次性配置发布任务的认证方式。关闭认证时，发布任务不尝试登录，只允许写入固定的 `BK-AGENT` / `DEFAULT_GROUP` 与 `publish-nacos.py` 中的 Data ID allowlist，并逐项回读校验；开启认证时必须使用显式用户名/密码登录，拿到的短期token只附于受限配置读写请求。发布目标仍限定为本地Compose Nacos，拒绝代理与重定向，日志不写凭据或配置正文。

**根因**：开发Compose默认关闭Nacos API认证，而旧发布任务无条件调用登录接口；Nacos 3.1 在该模式下返回403，使初始化任务永远无法发布配置。为部署强行开启认证会改变开发环境安全模式并引入账号初始化依赖；按服务端模式分支并保留固定namespace/group/Data ID白名单及回读校验，能让配置初始化与实际Nacos模式一致。

**代码位置**：根 `docker-compose.yml` 的 `nacos` / `config-init` 环境绑定，`scripts/deploy/publish-nacos.py`；回归 `scripts/deploy/test_publish_nacos.py` 覆盖认证关闭不登录、开启后携带登录token且不打印凭据，以及认证模式必填。关联 KI-158 与 change 11.2。

## LR-93 事项经验正文仅在执行进程内暂存，检查点只保存版本引用

**结论**：Supervisor 按当前事项、可信 context、事项版本及最新用户事件检索有界经验；执行进程用 runId 暂存本轮安全经验投影，供同事项的模型/工具轮次复用，结束或销毁时清除。Graph 检查点忽略经验正文，只保存经验 ID/revision、评分版本、事项 ID/revision/goal hash 等无正文引用。每次入模、工具调用和输出前由 Memory 对当前经验状态及事项目标版本复核；安全读取/解析也复用相同检查。进程恢复时若无短暂投影缓存，按当前事项重新检索，不能从检查点重建旧正文。

**根因**：持久化经验正文会在输出授权撤回或经验停用后残留于旧 checkpoint，并扩大跨轮持久化的私有材料范围；每个模型轮次都重新检索又会造成多余跨服务读取。将正文留在 run 生命周期内的进程缓存、将检查点降为可复核版本引用，可以复用同事项装配，同时使持久恢复必须重新取得当前授权内容。

**代码位置**：`agent-service/orchestration/ToolLoopState`、`agent-service/memory/SupervisorMemoryLifecycle`；`common/memory/MemoryExperienceSelectionRef`、`MemoryBoundaryRequest`；`memory-service/MemoryExperienceService.selectionsCurrent`、`MemoryArchiveService.checkBoundary`。回归 `SupervisorMemoryIntegrationTest.matterExperiencesAreInjectedAndReusedAcrossModelToolRounds` 与 `deactivatedExperienceCannotAuthorizeModelOutput`；关联 LR-73/75/83，change 5.3/8.4/10.7。

## LR-94 经验只接收受信域结果事件与有来源的用户反馈

**结论**：业务结果证据只接受经过签名的受信领域服务请求，并要求该 caller 对应的逐域 `experience-outcome-publisher` 开关显式开启；Supervisor/模型自身没有结果发布权限。用户反馈走当前 owner 的用户认证通道，必须引用该 owner 当前归档的 USER 消息和准确的经验 revision。两类事件均异步、幂等评估；调用受理、模型自评和工具完成信号本身不构成业务结果。

**根因**：模型生成的总结或工具终态不能自行证明业务结果达成；把反馈当成业务事实也会混淆意见与可核验结果。分别约束发布主体、来源消息和经验版本，才能保留两种证据的含义，同时阻止 Supervisor 把自己的输出自我验证。

**代码位置**：`common/memory/MemoryExperienceOutcomeRequest`、`MemoryExperienceFeedbackRequest`、`MemoryV2RpcService`；`memory-service/MemoryV2RequestSecurity`、`MemoryExperienceService`、`MemoryV2SecurityProperties`；`nacos/memory-service.yaml`、根 `docker-compose.yml` 的逐域开关映射；`MemoryV2DeploymentConfigurationTest`。关联 LR-75/LR-82，change 8.2/11.1。

## LR-95 管理探针只允许登记的 Memory v2 逻辑空间

**结论**：RAG 运维探针将 Memory v2 空间 ID 限定为 `MemoryRagRecordType` 的五类记录与七个明确登记的 domain/agent 组合，全部以 `memory-service` 作为 owner caller。操作只收逻辑 space ID；ES index、Milvus database/collection、schema 和维度仍由 RAG 受管配置决定。`INSPECT`/`PROVISION` 还必须使用当前 ADMIN 身份，provision 参数须与受管 schema 完全一致。

**根因**：运维工具需要为 Memory v2 空间提供可重复的 provision/status/replay 入口，但不能因此开放任意索引、集合、domain/agent 或维度选择。固定逻辑 allowlist 与服务端 managed registry 双重限制，使新增物理资源只能随审查过的 RAG 配置发布。

**代码位置**：`scripts/verification/RagRuntimeProbe.MEMORY_V2_DOMAIN_AGENTS`、`MEMORY_V2_SPACE_IDS`；`common/rag/MemoryRagSpaceIds`、`MemoryRagRecordType`；`nacos/rag-service.yaml`；`scripts/verification/README.md` 和 `docs/memory-v2-operations.md`。关联 LR-43/LR-92，change 9.1/11.2。

## LR-96 Memory 核心生命周期不可选，停用从 Agent 入口执行

**结论**：Supervisor 与所有官方 A2A Agent 必须在模型/业务工具执行前读取当前 Memory 工作集并复核身份、授权和版本；成功回合通过许可归档。基础接入、读取、复核和归档没有开关或无记忆旁路。Memory 预检失败时在副作用前拒绝本轮；查询成功但无匹配是合法空工作集。压缩、偏好/经验加工及 RAG 投影/搜索可以作为独立附加能力启停，不得控制或替代基础生命周期。停用/回滚先停止新 Agent 入口并处理已受理事实，不能让仍接收请求的 Agent 绕过 Memory。

**根因**：把基础 Memory 接入做成可选，会让同一业务请求在有历史和无历史的两个路径中静默执行，造成提示上下文、归档事实和授权复核不一致。Memory 是 Agent 的必需依赖；无历史是有效数据状态，服务不可用、缺少接线或授权无法验证则是执行故障，两者必须区分。附加加工可以未就绪，但不能因此关闭基础记忆。

**代码位置**：`common-a2a/A2aMemoryAgentHook`、`A2aMemoryHookFactory`、`OfficialA2aAgentExecutor`；`agent-service/SupervisorMemoryLifecycle`、`SupervisorToolLoopGraph`；Agent application/Nacos 配置、`MemoryPreferenceProcessingConfiguration`/`PreferenceProcessingWorker`、`MemoryPrivacyCleanupWorker`/`MemoryExperienceProcessingWorker` 与 `docs/memory-v2-operations.md`。回归覆盖 A2A 实际 ReactAgent 读取/归档和 Memory 不可用前置失败、Supervisor 每次运行读取/归档及 Memory 不可用前置失败、附加偏好评估配置缺失不阻断核心服务、后台 worker 使用生产注入构造器；关联旧策略 KI-161、KI-164/165、change 11.3/11.5/11.6。

## LR-97 偏好块固定本人私有，跨域交接使用独立共享导出

**结论**：本变更中的 preference block 固定以 `(ownerId, subjectRef=ownerId, DOMAIN_PRIVATE(domainId, agentId), registeredDimension)` 为唯一键。用户自身拥有该块的读取和管理权限；domain 或 agent 变化产生不同逻辑块。其他 subject 与 TASK_SHARED/SESSION_SHARED 偏好块不属于本变更。需要跨域交接的内容继续经独立 `MemorySharedExport` 与当前 grant 显式授权；导出授权只覆盖导出内容，不改变 preference block 身份，也不授予接收方偏好历程读取权。

**根因**：共享导出有独立的不可变来源、内容白名单、接收方授权及撤回状态；把它与偏好块身份合并会让一次内容交接扩大为长期偏好历程读取，并引入目前没有落地和验收的共享偏好归并。固定私有块身份可沿用已实现的服务端 owner/domain/agent 校验，同时保留显式导出作为受限跨域交接机制。

**代码位置**：`PreferenceHistoryService.append/searchAt/assemble` 从签名上下文派生 owner-self 与 domain+agent 私有键，校验维度注册，并在检索时复算 blockId；偏好搜索先拒绝非 owner subject；`PreferenceBlockKey` 和 `MemoryScope.privateScope` 提供稳定逻辑身份；跨域内容仍走 `MemorySharingWriteService`、`MemorySharedExport` 与 grant。回归为 `MemoryContractTest.privatePreferenceScopeCannotCollideAcrossDomainsAgentsOrEscapedSegments` 与 `PreferenceHistoryServiceTest.agentsCannotMergeOrReadEachOthersBlocksAndForgedSubjectOrDimensionsAreRejected`。

**关联**：LR-59、LR-70、LR-73；KI-142；change 7.1、10.1/10.2。

## LR-98 服务身份密钥跨协议复用私钥，但按协议域隔离签名

**结论**：每个调用服务只持有一组 Ed25519 身份私钥，可分别签署 A2A/Auth 信标与 Memory v2 请求；签名输入包含显式版本、算法、key ID 和不同的协议域标签（`BK-ANENT:A2A-AUTH:v1`、`BK-ANENT:MEMORY-V2:v1`）。Memory v2 与当前 Auth/A2A verifier 均只接受 Ed25519。Auth 与 Memory 各自只登记需要验证的公钥，并继续执行各自精确的 caller、operation、domain、agent 和用户授权；Auth 仅授予 `agent-service` `ISSUE_BEACON`，其他已登记 A2A 调用方只授予 `RESOLVE_BEACON`。信标签发由 binding 的来源 Agent 签名，信标解析由 binding audience 目标服务签名。

**根因**：每服务每协议配置共享签名 secret 会让调用方与验证方都能伪造请求，且密钥项随服务和协议数增长。每服务一组非对称密钥把签名能力留在调用服务；协议域分离允许复用身份而阻止跨协议重放；verifier 独立公钥登记与原 ACL 保证新增身份不自动扩大权限。Auth 曾在 A2A/Auth 迁移观察窗内保留旧 verifier；本机开发栈覆盖最长 300 秒信标租约及 300 秒回滚窗后，旧算法计数保持为零，现已删除旧 verifier 与密钥配置。RAG RPC 仍遵循自己的独立协议。

**代码位置**：`common/security/ServiceIdentityCrypto`、`common/rag/A2aAuthSignature`、`common/memory/MemoryRequestSigner`、`common-a2a/A2aBeaconAuthentication`、`auth-service/AuthA2aIdentityProperties` 与 `A2aBeaconRpcServiceImpl`、`memory-service/MemoryV2SecurityProperties` 与 `MemoryV2RequestSecurity`；验签计数器 `service.identity.signature.verified`、`docker-compose.yml`、`scripts/security/`、`docs/service-identity-operations.md`。Auth 只预注册 Ed25519 A2A/Auth 计数器。回归覆盖来源/目标身份边界、operation ACL、协议域、签名、key ID/公钥匹配、错误算法/降级拒绝、轮换撤销与 verifier ACL；旧 HMAC 运行观察和退役记录见 2026-10-23 11.9 验收。关联 KI-162、change 11.8/11.9。

## LR-103 版本权限集合、运行委托和新鲜证明分别管理

**结论**：新 `common/authz` 基础契约将用户稳定权限集合、签名运行委托和30秒权威新鲜证明分离。权限内容hash不含滑动签发时间、缓存TTL或签名，集合不可变；运行actor、session、run、原权限上限和hard deadline固定，子委托不得扩大范围或期限。通知只能使本地状态失效，不直接授予权限；新鲜证明只能在同版本、epoch、hash下更新。MySQL写入的授权版本和outbox同事务，角色多对多并集与独立business_admin只授予登记操作，个人Memory归属和业务状态仍独立检查。

**根因**：按run复制权限副本会产生发布竞争，按版本签含滑动TTL内容会使同版本重建hash变化；用用户ID或旧checkpoint重建授权则绕过持有凭据。新协议采用 `bkanent-authz-v1` 的类型分域Ed25519，并独立验证来源和接收方证明、nonce、正文和目标，不影响已有RAG签名协议。

**代码位置**：`common/authz/AuthorizationSnapshot`、`AuthzFreshness`、`AuthorizationContext`、`AuthzSignature`、`AuthzDeadlines`、`AuthorizationCache`、`AuthorizationSession`；`auth-service/authorization/AuthorizationRepository`、`EffectivePermissionService`、`RoleAuthorizationManagementService`；新MySQL迁移、Redis `authz/publish.lua`、`scripts/security/configure-authorization-redis-acl.sh`、`scripts/security/verify-authorization-redis-acl.sh` 与 `docs/authorization-redis-acl.md`。

**实施边界**：基础批次413项定向回归、隔离MySQL/Redis规则通过。续批按用户确认新增独立同run受限刷新，KI-169已修；新授权RPC/管理API仍默认关闭，实际Gateway run绑定与Graph/业务consumer迁移见KI-170，不能声称全链通知或零重复Auth已上线。续批276项定向及全23模块1519项回归通过（跳过14外部门控），新增发布/本地监控基础。关联LR-33/40/41/63/98/106；change `unify-versioned-permission-context`。

**Redis ACL实施补充（2026-10-26）**：授权Redis用独立 `authz-writer` 与 `agent-authz-reader`；writer 只访问 head/snapshot/fence/active 索引和指定通知channel，reader 只读 head 并订阅该channel。ACL脚本只改这两个专用用户，不改共享 `default` 或其他业务账号；Auth/Agent启动还要求各自明确的ACL配置标志、固定身份名与受保护传输。该次代码补齐策略和复核脚本，授权Redis真实实例上的执行记录仍需后续运维/开发栈验收；新授权开关继续关闭，不据脚本存在宣称已部署。关联OpenSpec任务3.3/11.1。

## LR-104 Supervisor请求幂等必须绑定持久会话与归一化输入

**结论**：重复run的actor、session和归一化输入/政策必须一致，变更正文或明确跨session返回409；省略session的同requestId合法重投则从可信持久原请求恢复session，不每次生成UUID后误报冲突。chat先claim持久session归属，audit普通查询先核Memory真实owner再按session+run筛SQL；业务诊断及全局治理需要独立管理许可和可靠访问审计。

**根因**：只核owner会串同用户不同会话结果，只有Memory复合key不能保护按session分发的SSE；在principal已随机补session后才核幂等又会误拒合法重投。审计全表查询与治理只检查登录会把普通用户身份当全局数据/写权限。

**代码位置**：`AgentPrincipalContext.bind`、`AgentController.chat`及各Supervisor入口、`OrchestrationStore.assertRequestIdentity/ownedRunScopes`、`SupervisorToolLoopRunner`、`SupervisorEventAuditQueryService`、`SessionEventAuditService.queryOwned`、`SupervisorGovernanceService`。当前管理许可仍走旧Auth接口，审计明确记录 `legacy-rpc-unversioned`，未伪造新版本接线；新目录consumer迁移和异步入队并发门禁仍待实施。关联KI-168、LR-15/22/23、KI-80；新增真实request-scope/MockMvc重投及H2审计反例。
## LR-99 房源与比较共享领域事实，合并保留历史身份

**结论**：`consolidate-listing-comparison-domain` 将当前 Listing 来源查询、快照校验、比较、报告与 PDF 入口收敛到 `listing-master-service`。业务 API 使用 `domain-parallel-v1` 稳定来源引用、来源修订号、内容 hash、单位和 `REAL/SIMULATED/UNKNOWN` 模式；客户端不能把未知来源声明为真实。比较创建前批量读取获准快照，报告缓存、历史与 PDF 读取时再次核对当前来源和当前操作。`legacy-local` 仅作为当前显式开发来源，不导入旧服务报告或历史身份。Auth 继续以 `compare.report.create` / `compare.report.read.own` 作为签名上下文中的基线动作标识，并把目录元数据归入 `listing`；它们不是角色权限。基线退役迁移会停用目录行并清除对应角色关联，Listing 目录迁移只更新元数据、修订号和 outbox，不重新启用或授予权限。`compare.report.share.public` 不迁入 Listing；在确认项目未上线且没有历史资产后，迁移 540 停用该旧目录码并清理角色关联。

**根因**：拆分的比较服务依赖 Listing 事实，却缺少可跨来源稳定验证的身份与版本；ID-only 缓存不能发现来源更新，也会把服务重构误作授权变化。稳定引用和当前签名 Auth 上下文共同限定每次读取，来源模式作为服务端事实保留。确认没有在途任务或可保留的历史资产后，独立 Compare 服务、RPC/A2A/MCP 信任和 Memory `compare/compare-agent` 空间一并退役；当前 Listing 只使用自身已登记的 Memory 身份。

**代码位置**：`common/listing` 中的来源与版本契约、`common/model/ListingComparisonFacts` 和 `common/rag/RagCanonicalHash`；`listing-master-service/source` 的 legacy-local、fixture、HTTP provider 与业务来源授权服务；`listing-master-service/comparison` 的比较、版本指纹、报告存储与 PDF；Auth 目录迁移 `20261028_listing_comparison_authorization_domain.sql` 与退役迁移 `20261029_legacy_compare_promotion_retirement.sql`；Listing Agent 的既有 Memory Hook 与 `listing-comparison` skill。旧 `/compare/**` 兼容入口已按最新决定移除，保留内部 `legacy-local` 来源及其版本契约；最终服务和权限边界见 `docs/listing-comparison-cutover.md`。

**关联**：LR-22/23/54/79/96/97/149；KI-115。此前定向契约、来源、授权、报告、Agent 装配、Studio 授权与配置矩阵测试通过；2026-11-10 旧入口移除后的新增或调整测试尚未运行，真实上游联机、共享 Nacos 发布、容器部署和线上切流仍待部署验收。

## LR-100 知识运营拥有派生资产，逐字稿继续归访谈域（规划）

**结论**：2026-10-25 独立 change `extract-knowledge-operations-domain` 规划新增知识运营域，管理案例/打法的修订、审核、发布、范围与撤回。访谈继续独占会话、运行状态和脱敏逐字稿，知识只通过受权来源接口消费精确快照并记录依赖。知识发布不自动创建 Memory 共享许可或个人偏好。

**根因**：逐字稿事实、运营归纳与个人记忆具有不同的编辑/使用权。复制原稿建第二个真源会破坏来源撤回和证据一致性，把审核发布交给 Memory 又会把知识可见范围误换成私有历史访问权。独立派生资产及来源检查使运营可修订知识，同时保留原访谈事实和共享边界。

**代码位置（当前与规划）**：当前 `interview-service/InterviewCollectionService`、`InterviewReportService`、逐字稿及占位打法/共性实体；拟新增 `knowledge-service` 和窄逐字稿读取契约。方案见 `openspec/changes/archive/2026-11-09-extract-knowledge-operations-domain/`；尚未实施，不据此宣称 KI-15 已修或知识服务已上线。

**关联**：LR-3/6/8/59/90/94/96/97；KI-15。

## LR-101 经营复盘分别保存建议、动作与效果，模拟输入贯穿来源（规划）

**结论**：2026-10-25 独立 change `implement-store-business-review` 规划在 business-service 管理经营事项、证据、计划/动作和观察，保留现有 `trade/trade-agent` 技术身份。当前模拟输入通过有版本的数据端口接入，房源和知识按公开来源契约引用；动作完成、人工反馈和上游确认分别表达，模拟结果不发布为生产 Memory 的经营有效性证据。

**根因**：模型建议、人工勾选和真实成交是不同事实；将它们折成一个完成状态会让模拟增长、建议受理或待办完成冒充业绩结果。保留数据模式、分母口径、来源版本和独立回执，才能先验收模拟业务流程，再以实际证据观察效率与业绩变化。产品职责调整也不需要顺带改写历史私域身份。

**代码位置（当前与规划）**：当前 `business-service/BusinessAnalyticsServiceImpl`、`TradeOfficialA2aAgent` 与 trade 技能；拟新增 review 业务包及经营数据端口。方案见 `openspec/changes/implement-store-business-review/`；尚未实施，不表示 KI-128 或 Studio 浏览器链路已通过。

**关联**：LR-22/23/53/73/75/82/83/94/96/97；KI-114、KI-128、KI-166。

**演进**：本条记录 2026-10-25 初版对服务归属的规划。2026-10-27 确认的独立拆分方案由 LR-122 取代“在 business-service 增加复盘、沿用 trade-agent 身份”这一实现边界；有来源事实、动作/结果分离和模拟结果不作为真实效果证据等业务原则继续适用。

## LR-122 门店复盘新增独立服务并隔离现有业务与 Memory 身份

**结论**：change `implement-store-business-review` 在独立 worktree 中新增 `business-review-service`、`bk_business_review`、独立端口 9016 和 Gateway/Nacos/Compose/密钥配置；端口 9015 由并行 knowledge-service 使用。现有 `business-service`、`business-service.yaml`、`bk_business`、`trade-agent` 及 `business-service/trade/trade-agent` Memory 私域保持不变。新 Agent 使用 `business-review-service/business-review/business-review-agent` 的必需 Memory Hook、独立服务公钥和精确 domain allowlist。Memory 只承载该 Agent 获准的上下文读取/归档，不能成为复盘事实真源；模拟或人工回报不发布为生产经营经验结果。配置同步覆盖环境模板、Nacos、Compose、Gateway、Maven、数据库 manifest、Nacos 发布/启动白名单和服务 keygen；Auth 的 STORE 身份与六项操作以及跨会话 Memory 注册由协调会话合并后才可进行生产接入。

**根因**：复盘事项、交易分析和 Agent 私域有不同数据所有权。把新业务继续塞入 business-service 会与并行服务拆分共享源码、数据库和配置写入范围，并使“更名”误触历史 Memory 归属。独立服务、数据库、路由、端口、Nacos Data ID、Agent/domain 和 key ID 构成完整隔离身份；共享注册只做各域唯一条目的合并，避免覆盖其它拆分会话的服务配置。

**代码位置**：`business-review-service/`、`nacos/business-review-service.yaml`、`nacos/memory-service.yaml`、Gateway/Agent 配置、`sql/migrations/20261027_business_review_schema.sql` 和 `docker/mysql/init-manifest.tsv`。`docs/business-review-auth-memory-handoff.md` 记录 Auth/Memory/来源生产者登记要求；代码与本地 fixture 不代表生产 STORE 映射、公钥生成或跨服务部署已完成。

**关联**：LR-96/97/101/105/139/140/142/145/151/152；KI-114、KI-128、KI-166。

## LR-123 经营复盘来源读取使用当前委托证明绑定 HTTP 路由和正文

**结论**：business-review 调用 `domain-parallel-v1` 来源接口时复用当前 Auth context/freshness，并由 `business-review-service-current` 对 `DelegatedAuthorizationRequest` 的 CallerProof 签名。每次来源 POST 绑定目标 audience、精确 `business.review.*.store` 操作、实际正文 hash、短期限和 nonce；`requestId=dp1|POST|<path>|<uuid>` 同时绑定实际 HTTP method/path。来源请求不转发用户 Bearer、不逐来源调用 Auth。Listing/Knowledge 入口需验证 Auth 签名、consumer service proof、方法/路径、store scope、操作及 body，并消费 nonce；任一条件不满足即拒绝，不以空集或 fixture 代替。

**根因**：将进入 business-review 的 Gateway 请求头原样转发，会把绑定错误的受众、方法和正文交给另一个服务；单独的 service key 又不能证明代表哪个用户、门店和授权操作。委托上下文保留 Auth 已确认的身份上限，consumer proof 标识受信服务，路由/body 绑定阻止跨 endpoint 重放；生产者仍需在其真实资源域验证 STORE 和来源授权。

**代码位置**：`business-review-service/domain/DomainParallelAuthorizationSigner`、`DomainParallelHttpReadAdapter`；协议交接见 `docs/business-review-auth-memory-handoff.md`。验证仅覆盖本地 HTTP consumer fixture。房源/知识生产者的验签、持久 nonce 消费和跨服务真实互通仍需其独立 change 合并与部署。

**关联**：LR-1/122/140/145；KI-204；change `implement-store-business-review` 任务 0.3/4.2/6.2。

## LR-102 内容推广同域保存发布事实，效果必须标明来源（规划）

**结论**：2026-10-25 独立 change `consolidate-marketing-promotion-domain` 规划将推广迁入营销域，统一内容修订、发布计划和平台尝试。外部发布保留原 attempt 与 UNKNOWN 对账，本地事务只确认本地受理；效果区分真实、模拟和未知来源，真实 ROI 要求可归属收入/成本，不能按线索数乘固定金额生成收入。

**根因**：当前跨服务状态回写无法随本地事务回滚外部发布；样例统计若缺来源标记，又会被经营诊断或效果看板解释成真实增长。让发布状态由同一领域管理并保留外部回执，能避免双写与重复发布；把来源和指标口径保存为事实，可限制模拟样例的使用含义。

**代码位置（当前与规划）**：当前 `MarketingAssetServiceImpl`、`PromotionManagementServiceImpl` 和 provider dispatcher；拟迁入营销 campaign 包，保留媒体 Worker 和原数据库迁移映射。方案见 `openspec/changes/consolidate-marketing-promotion-domain/`；尚未实施，KI-167 仍为 OPEN。

**关联**：LR-22/23/53/94/96；KI-114、KI-167。

## LR-106 同run刷新只收缩许可，发布新鲜度与业务执行身份分开

**结论**：独立refreshAuthorization使用真实access、原签名context和本次服务proof更新permissionRevision，保持actor/run/session/audience/policy以及原hard deadline；credentialEpoch变更必须新认证续接。同运行许可只收缩，已接受窄scope后旧宽context再授权限也不能恢复该运行许可。签名freshness每30秒以内按真实MySQL读取开始时刻重核，Auth发布outbox/current-version与Redis原子fence，消息只失效不授予；有效本地context检查不逐工具请求Auth。

**根因**：重新入口授权会重置截止，旧context回放会扩大已经收缩的范围，单纯修改Redis副本又无法更新消费者本地状态。分离稳定snapshot、当前运行scope和签名新鲜证明，并保持单调版本/epoch及不可延长时限，能在容许传播窗内复用且拒绝陈旧放行。MySQL注销PENDING摘要先阻重入，Redis外部revoke失败可按同摘要重试，不加第二次epoch；canonical token编码防原串别名绕撤销。账号写入不能只带actorId，密码计算后的锁内仍需实际凭据复验。

**单飞边界**：不同run可以共享同一actor/revision的稳定snapshot与head读取；签名refresh绑定原context、run/session和本次requestId/nonce/body，只有同一个已绑定执行的并发刷新可以合并，不能把一个run的Auth响应复用于同用户其他session。

**代码位置**：AuthAuthorizationRpcServiceImpl.refreshAuthorization、AuthzCanonicalHash.refreshRequestHash、AuthzSignature.verifyRefreshBinding、AuthorizationSession.refresh、AuthTokenService、AuthAccountMutationService、AuthorizationOutboxPublisher、RedisActiveAuthorizationActors和AuthorizationVersionMonitor。pub/sub/对账实现是基础，Gateway/Agent已验字节原型的signed run/session仍null，实际执行标签接入必须补KI-170而不能consumer填入签名或省资源owner检查；header最大256KiB也不等于部署预算已配置。

**关联**：LR-103/104、KI-169/170/171；本轮276项定向、1519项全回归（14跳过）、真实隔离MySQL22+Redis62项检查；签名/故障fixture与真实存储规则证据分开，不代表新协议已部署。

**多角色响应补齐**：AuthTokenDTO保留旧7参，UserItem/CurrentUser保留旧8/6参；新businessAdmin、roles、revision/epoch来自同一次SQL授权事实读取，legacy默认不从roleCode推新权限。新版用户role筛选在SQL分页前按有效关系EXISTS，count与page使用相同谓词/时刻，次角色可见不重复行。login/refresh/me的授权信息是客户端展示数据，不是可用于委托的签名凭据，token payload仍只有原三字段。新增5项真实H2/MyBatis/序列化回归，全23模块1524项失败/错误0、14跳过；actual run关联仍受KI-170阻塞。
## LR-105 四个 Change 以固定契约独立验收，合并后再核验真实互通（规划）

**结论**：房源、知识、经营和营销四个 change 从共同基线使用独立 worktree/分支、Maven仓库及测试资源。生产者和消费者遵循 `domain-parallel-v1`；经营/营销持有自己的wire DTO和实际HTTP适配，用自有fixture验证，不依赖其它change新增Java制品。所有本期任务可分别完成，真实服务互通、Auth/Memory在线登记、初始化allowlist和共享环境切换由协调会话在合并后核验。

**根因**：把计划放进四个目录仍可能在完成条件、Java依赖、SNAPSHOT缓存、同一checkout和在线配置上相互等待或覆盖。固定线协议、分配修改范围和独立资源，才能让四会话各自构建验收；真实模式未接线时仍失败关闭，不能通过模拟夹具伪称生产已接通。共享文件允许各分支提交最小语义差异，最终合并由协调核对其并集，而非声称永远无文本冲突。

**代码位置（当前与规划）**：四个change既有proposal/design/specs/tasks及 `docs/business-domain-change-roadmap.md`；规划要求未来实现各自来源/消费适配及隔离测试。本次只修订规划，没有创建四个会话或worktree、实施代码、修改运行配置或执行真实联调。

**关联**：LR-22/23/53/59/94/96/97/99/100/101/102；现有KI状态不因并行规划而改变。

## LR-130 发布计划必须绑定不可变内容和目标快照

**结论**：prepare 将内容 revision/hash、房源快照、素材 hash、目标账号 revision、平台参数 hash 和规则版本固化到计划快照；confirm 要求 expectedPlanVersion/hash 匹配，并重新检查内容审核、素材、房源和账号当前版本。计划过期后必须重新 prepare。

**根因**：用户确认的是某一具体内容、素材和发布范围。确认后任一输入变化都不能沿用旧批准，否则回执与用户看到的计划不一致。

## LR-131 发布身份和渠道账号授权由受信服务与登记记录决定

**结论**：当前 campaign 兼容路径从 Auth 解析 actor 并逐动作调用 `AuthPermissionRpcService`；计划只能引用营销库内已登记且 active、平台匹配、模式匹配的账号 grant。调用方不能凭请求里的账号名称授予自己发布权。Auth RPC 缺失或失败时拒绝 campaign 操作。该兼容调用不是 Auth 版本化签名上下文或受限委托的证明；营销内容 CRUD、MCP 和旧 Dubbo 资源授权尚未完成，必须由 `unify-versioned-permission-context` task 10.3 准入后方可声称全域授权完成。

**根因**：账号名和客户端请求字段不构成授权证据；营销域也不能在 Auth 未登记新权限时自行放行。

## LR-132 外部发布走持久 outbox，未知结果只按原 attempt 核对

**结论**：本地事务只生成 ACCEPTED 回执、稳定每目标 attempt 和 outbox；dispatcher 在事务外调 provider，并以 attemptVersion 和 leaseToken 条件回写。租约过期将原 attempt 置为 OUTCOME_UNKNOWN，进入同 attempt 核对，不自动创建第二个发布。

**根因**：数据库事务不能撤销平台已接受的发布；超时或进程中断后重新发送可能造成重复发布，迟到响应也不能覆盖较新的核对结果。

## LR-133 效果观察按来源事件与版本幂等保存

**结论**：每条效果记录包含来源系统、来源事件 ID/version、窗口、采集时刻、来源模式和 payload hash；同版本重放不重复计数，更高版本修订当前观察并追加 revision，较低版本不能回滚新值。缺来源的结果保持 UNKNOWN。

**根因**：渠道可能重复投递或迟到修正；仅按发布记录或日期累计会重复计算，缺字段也不能用样例补齐为真实值。

## LR-134 真实 ROI 需要同币种归属收入、成本和定义版本

**结论**：真实效果报告只有在记录具备可归属收入、成本、相同币种和相同 ROI 定义版本时才计算 ROI；缺收入时可报告已知线索成本，ROI 保持 null。模拟 fixture 不生成收入。

**根因**：线索数不是收入，跨币种或跨口径相加也不是可解释的投资回报；估算值如果进入 REAL 字段会误导经营结论。

## LR-135 内容创建默认草稿，审核和发布状态拥有明确写入口

**结论**：内容创建/变体写入强制 DRAFT；所有文案生成入口只能生成/保存草稿并准备计划，不能确认发布或发送通知。审核状态仅可由同域审核入口写入；该入口必须通过兼容审核授权，并在 Auth v2 准入后核验 `marketing.content.review.own/all` 精确操作和内容 owner；Supervisor 的营销发布技能可调用 campaign confirm，但该 capability 必须经过 `approval-capabilities` 审批；发布状态由 campaign provider 回执维护。旧内容 publish-status HTTP/RPC 写入返回 `LEGACY_WRITE_DISABLED`。

**根因**：内容正文的作者提交不等于审核通过，旧跨域回写也不能继续成为第二个发布状态真源。

## LR-136 旧业务 ID 必须带来源和实体命名空间

**结论**：旧 ID 通过 `(source_system, entity_type, legacy_id)` 映射到新营销目标身份；目标唯一性按实体类型和目标表约束。新 schema 可重复升级，但不直接合并两个库的自增值，也不在本 change 改写已应用初始化清单。

**根因**：不同旧库和实体类型可能有相同数字 ID；未核对旧数据就删除旧表或复用 ID 会破坏历史回执、素材和效果关联。

## LR-137 房源依赖使用固定公开契约，测试 fixture 不作为真实回退

**结论**：营销自有 `CampaignListingSnapshotClient` 按 `domain-parallel-v1` 调用公开 batch-read 路径，并校验来源身份、revision、hash、时间、数据集和 REAL 模式。SIMULATED 时使用显式本地房源 fixture；REAL 来源故障时失败关闭。

**根因**：独立 change 不能依赖房源分支尚未合入的 Java 类型，也不能让真实流量在来源不可用时静默读取测试房源。

## LR-138 入口授权与持久执行身份分两步绑定

**结论**：Gateway不能预猜Supervisor最终持久化的run/session。Agent消费Gateway签发的未绑定入口后，先用持久owner、request幂等和session事实确定实际执行tuple，再调用独立`BIND_EXECUTION`；Auth将完整入口hash唯一绑定到actor/run/session/operations/policy/executionHash。新nonce重试仅对同tuple幂等，不能换身份、扩大scope或延长入口硬截止。refresh不承担身份绑定，Agent也不重签或覆盖原入口证明。直接Agent HTTP缺少完整入口证明时，以Agent服务身份对token与实际method/path/query/body发起独立Auth resolve；不得从固定marker恢复身份。

**根因**：Gateway位于JSON解析及持久run创建之前，`requestId`、`continueRunId`和`sessionId`尚不能代表最终执行资源。把这些字段提前写进Gateway签名会产生错误关联；由consumer填字段或重签会破坏原始请求证明。每个Graph节点或子Agent重复调用执行绑定又会把控制流复杂度和失败面放大。独立绑定把“谁能做什么”与“本次落在哪个已核验执行资源”分开，只在Supervisor执行入口增加一次`BIND_EXECUTION`；业务权限RPC和资源守卫迁移至本地版本上下文仍由任务5.x/6.x验收。

**代码位置**：`common/authz/ExecutionBinding`、`AuthzSignature.verifyExecutionBinding`、`AuthAuthorizationRpcServiceImpl.bindExecution`、`AuthorizationRepository.bindIngressExecution`、`agent-service/AgentExecutionBindingCoordinator`、`AgentRagCredentialFilter`、`OrchestrationStore.executionHash`。入口原始三签保留在请求scope，绑定context不写入模型输入或checkpoint。

**关联**：LR-104/106；KI-170；change `unify-versioned-permission-context`任务4.4。功能开关默认关闭；Gateway启用环境路由/预算、Graph真实模型与工具执行、A2A及异步跨实例重启恢复仍需独立验收。

## LR-139 Agent能力用稳定映射本地授权，Graph只在重规划刷新

**结论**：Supervisor目录的权限码必须来自可信配置的稳定CapabilityId映射：A2A按agentId、MCP按server+tool、本地工具按tool；不得由Agent Card的domain首项、LLM参数、server级可读权限或统一chat权限推断。缺映射时能力隐藏且执行入口拒绝。映射值仍必须精确存在于当前Auth签名权限集合中，管理员也不获得通配动作。每个业务Model重规划只检查一次签名head；同版复用本run会话，版本变化后才按同run/session签名refresh并刷新能力目录。Graph节点和工具回调仅使用已验证的本地会话，不逐次请求Auth。

**根因**：Agent Card和工具参数表达目标能力，不是授权事实；首domain不能代表多域Agent的唯一操作，server可读也不证明对其中每个MCP工具具有调用权。若改成每个节点或工具都访问Auth，会扩大依赖失败面并把模型规划轮次变成远程身份校验次数。稳定映射加Auth签名操作交集使身份/授权来源确定，head/refresh仅发生在规划边界，同时保留权限变更后的当前授权。

**代码位置**：`AgentAuthorizationProperties.capabilityPermissions`、`AgentPermissionService`、`SupervisorCapabilityCatalog`、`SupervisorToolLoopGraph.checkReplanningAuthorization`、`AgentAuthorizationConsumer.checkPlanning`、`AuthorizationVersionMonitor.checkPlanning`、`AuthorizationSession.refreshSingleFlight`、`SupervisorGovernanceService.auditAccess`。版本化模式下治理审计也从当前签名context记录actor、permissionRevision和credentialEpoch；未登记映射隐藏，不从管理员身份或模型生成内容补齐。

**关联**：LR-103/106/138；KI-170；change `unify-versioned-permission-context`任务5.1–5.7。Agent本地consumer、owner边界和治理审计已有源码及定向回归；生产启用和跨实例恢复不由此推定。

## LR-140 A2A 复用 Auth 绑定上下文并由 Agent 逐请求证明

**结论**：Supervisor 的已绑定 Auth 签名 context/freshness 是同一 run 内 Agent 调度的身份和操作上限。Agent 通过稳定 `CapabilityId` 取精确操作码，为每个 A2A JSON-RPC 请求重新生成 `DelegationBinding`，绑定实际序列化 body、caller、audience、actor、run/task、requestId、nonce 与短截止，再以 Agent 服务 key 签署请求 proof。接收端在官方 TaskStore/Queue 前本地验 Auth context/freshness、Agent proof、请求方法/ID/task/body/目标/操作/期限及已有 owner；A2A send/stream/control 与 SSE 不因每个边界向 Auth 远程验证。Graph 规划发现版本 DIRTY 或 freshness 需更新时，才由 Supervisor/Auth 刷新；刷新失败不得签发新请求。用户身份只来自已验证 context，模型生成的 `userId`、role 或 admin 声明不作 actor。

**根因**：Supervisor 已在入口持有经 Auth 签发且绑定真实 run/session 的有限上下文。重新为每次 A2A 派发向 Auth resolve/issue 会把 Graph 调度次数变成认证依赖次数；从 tool 参数或 structuredContext 读取 actor 又允许模型内容覆盖登录身份。逐请求 body proof 保留完整性和调用服务认证，本地验签减少远程依赖；权限刷新仍沿已绑定运行边界进行，不把本地 proof 解释为可扩权 bearer。跨实例/重启任务 owner 与 nonce 持久化独立由 KI-170/任务6.2验收，Memory/RAG 仍需其各自权限与资源迁移。

**代码位置**：`common/authz/AuthzWireCodec`、`common-a2a/A2aAuthorizationVerifier`、`A2aAuthenticatedRequestGuard`、`BeaconA2aHttpClient`、`A2aCredentialContext`、`agent-service/OfficialA2aAgentClient`、`AgentPermissionService`。新协议开关默认关闭；测试证明本地传输/验签不代表生产密钥登记、跨实例恢复或未迁移 RAG/Memory 已可启用。

**关联**：LR-41/106/138/139；KI-59/170；change `unify-versioned-permission-context`任务6.1–6.3。

## LR-141 A2A任务owner耐久保存，执行lease不耐久恢复

**结论**：版本化A2A的request nonce、task owner tuple和在途预留必须写共享数据库；owner tuple至少绑定taskId、actor、caller、A2A context、Auth run与session。get/cancel/resubscribe只对已存在且完整匹配的owner记录通过，不能凭taskId创建owner或恢复身份。跨实例在途预留按request nonce更新/释放，只有原请求转发和执行命令都结束才释放；崩溃遗留预留不超过签名context/freshness的硬截止。执行lease仍留在进程内存，重启后必须用新鲜可信上下文重新认证；没有SDK任务/队列记录时返回not-found，不合成task。

**根因**：单机Map无法阻止另一实例重放同nonce、抢占同taskId或并发发送。若把整个执行lease序列化到task记录，又会使taskId变成重新取得身份/授权的恢复凭据。只持久化最小owner/replay/预留事实可以跨实例守住归属和互斥，同时让线程scope、Graph lease与SDK队列仍有明确进程边界。当前SDK的TaskStore/QueueManager仍是InMemory实现，因此耐久owner只保证安全拒绝与重认证，不承诺重启恢复任务内容或流队列。

**代码位置**：`common-a2a/A2aTaskAuthorizationStore`、`JdbcA2aTaskAuthorizationStore`、`A2aAuthorizationVerifier`、`A2aAuthenticatedRequestGuard`、`A2aCredentialContext`；schema `sql/migrations/20261026_a2a_task_authorization.sql`。版本化模式启动时要求耐久store及schema，运行开关默认关闭。

**关联**：LR-41/140；KI-170/172；change `unify-versioned-permission-context`任务6.2。

## LR-142 Memory复用签名身份，但每个执行边界核当前来源

**结论**：Memory v3请求proof携带Auth签发且已绑定run/session的`AuthorizationContext`与`AuthzFreshness`，调用服务对每个Memory RPC的实际body、owner/context、nonce和期限签名；Memory本地验证调用服务proof及Auth签名上下文、actor、版本/credential epoch/hash、ACTIVE状态、`agent.chat.use`和硬截止，启用后不为每个内部请求调用Auth。权限上下文只证明身份和粗操作许可，不能替代owner/domain/agent/context、共享grant、purpose/recipient、来源revision/hash/撤回/删除、writer fence、permit及最终结果真源检查。A2A Agent在prompt载入时冻结来源依赖集；后续模型、工具和最终输出边界重核该集合，不能把刷新后的工作集用于认可已注入旧prompt。

**根因**：为每个Memory操作或子Agent边界重新远程验证Auth会把Graph调度次数变成身份服务依赖次数；只缓存来源授权又会在来源被撤回、而账号权限版本未变时继续使用旧正文。把已绑定的Auth证据放进逐请求body证明，允许服务本地验证而不信LLM提供的userId；把Memory资源依赖和账号权限分开，来源变化仍由领域真源及时否决。旧`session.check()`可刷新当前工作集，但不能改变已注入prompt，因此活跃轮次必须检查原冻结依赖，而不是采用新快照。

**代码位置**：`common/memory/MemoryRequestProof`、`MemoryRequestSigner`、`AuthzCanonicalHash`；`common-memory/MemoryRpcClient`；`memory-service/MemoryV2RequestSecurity`与`MemoryV2SecurityProperties`；`common-a2a/A2aMemoryAgentHook`、`A2aMemoryInvocation`；`common-memory/MemoryWorkingSession.sourcesCurrent`。

**关联**：LR-40/63/89/98/140/141；KI-133/173；change `unify-versioned-permission-context`任务6.3/6.4。Memory签名上下文模式默认关闭；开启前需配置Auth公钥并完成部署验收。

## LR-143 MCP逐请求proof本地验签，actor来自已绑定run

**结论**：版本化Supervisor只从当前有效的已绑定Auth run/session取得context与freshness；Agent专用MCP transport为每个`tools/call`签发新的短期body绑定和服务proof，覆盖JSON-RPC request id、实际正文、服务audience和已登记tool操作。MCP服务在分发前本地验证Auth签名、Agent签名、caller、actor、run/session、期限与nonce，不逐工具调用Auth/Redis。普通tool参数中的`userId`或admin声明不定义actor；MCP业务adapter仍须使用`McpAuthorizationScope`中的可信actor执行资源/owner检查。外部MCP只有被可信清单明确列为无私有数据的能力才可在无用户委托下调用。进程内nonce防重放仅覆盖单个服务实例，跨实例/重启的重复副作用受KI-174跟踪。

**根因**：Graph一次运行内会多次调度subAgent和MCP tool，重复远程鉴权会把正常编排耦合到Auth/Redis每次可用性；直接复用context而不重新绑定真实JSON-RPC正文又会允许请求重放或改参数。Auth签名父上下文、Agent逐请求proof、接收端本地验签把身份来源和请求完整性固定，同时保留规划刷新边界。权限码只说明允许的操作，不能代替业务资源归属核查。

**代码位置**：`common/mcp/authz/McpAuthorizationContract`、`McpAuthorizationFilter`、`McpAuthorizationScope`、`McpAuthorizationReplayGuard`；`agent-service/AgentMcpAuthorizationTransportCustomizer`、`AgentMcpAuthorizationSupport`、`SupervisorCapabilityCatalog`；`notification-service/NotificationMcpTools`的本人消息查询从可信actor解析，不采纳模型传入的其他userId；Interview MCP provider仅在本地验证guard启用时注册。新开关和操作映射默认关闭，未声明生产MCP部署已启用。

**关联**：LR-106/139/140；KI-174；change `unify-versioned-permission-context`任务6.5。

## LR-144 RAG保留域HMAC并本地消费Auth签名权限上下文

**结论**：版本化RAG scope保留既有独立owner-domain HMAC，并在HMAC覆盖范围内嵌入且只能嵌入一种可信Auth证据：Auth签名的`AuthRagPrincipal`，或当前Supervisor run/session绑定的Authz snapshot/context/freshness。Agent对实际RAG请求签scope/body hash，版本化消费时不传用户bearer；RAG本地核验两层签名、actor、授权版本/credential epoch、ACTIVE与freshness/硬截止、精确操作和空间许可，不对每次召回请求Auth。权限版本或新鲜度需要更新时沿原Supervisor规划刷新边界联系Auth并为后续请求签发新scope。房源scope的`businessWideRead`与`activeOnly`须和可信businessAdmin及显式权限一致；普通用户房源范围仅ON_SALE；个人Memory总是self-only，管理员不扩展owner。RAG操作许可不代替领域资源、owner、删除、grant或来源真源校验。未知范围、过期/缺失证明、签名不匹配和旧弱scope在版本化模式拒绝。

**根因**：Auth证明账号身份和操作集合，不能替代RAG域对owner、空间和资源状态的约束；RAG HMAC证明scope由登记的领域消费者签发，也不能替代Auth的用户授权。嵌套证据并由外层HMAC一起绑定，避免序列化/传输时将两类事实拆开或替换。Graph一次run可能多次检索，逐次远程调用Auth会把编排频次转成身份服务可用性依赖；逐请求正文/范围签名和本地Auth验签保留请求完整性，同时在授权刷新边界更新权限，不信任模型生成的用户身份。出站网络目标仍由已有受保护transport检查，不因鉴权迁移增加任意URL回调。

**代码位置**：`common/rag/AuthRagPrincipal`、`RagAuthorizationScope`、`RagCanonicalHash`、`RagScopeSigner`、`RagRequestSigner`；`agent-service/AgentRagRequestAuthentication`、`AgentMemoryMilvusService`；`auth-service/RagPrincipalRpcServiceImpl`；`listing-master-service/ListingRagIdentity`、`ListingRagGrantService`；`memory-service/MemoryRagSecurity`、`MemoryRagSearchFacade`；`rag-service/RagAccessControl`、`RagSecurityProperties`。

**关联**：LR-98/139/140/142；KI-57；change `unify-versioned-permission-context`任务6.6/6.7。版本化RAG开关默认关闭；本地回归不代表Auth公钥、部署密钥和生产调用链已验收。

## LR-145 请求级签名上下文防止模型替换 actor，业务资源仍由接收域校验

**结论**：外部入口由 Gateway 对登录身份与实际 method/path/query/body 签署 Auth 上下文；Supervisor 解析并校验持久 run/session 后，只在执行入口向 Auth 绑定一次真实运行关联，绑定保留原 actor、权限范围和硬截止。首次使用的 session 尚无 Memory 记录时，经过身份校验的 owner 查询返回空结果，让 Supervisor 可创建自己的会话；已存在会话仍按持久 owner 校验，缺失与他人会话对外保持相同拒绝语义。已绑定 run 内部的 A2A/MCP 请求携带上下文/freshness，并由调用服务对每个真实 JSON-RPC 正文和 nonce 生成逐请求 proof。接收端本地验签 actor、caller、audience、操作、请求内容和截止，不为每个 subAgent/tool/流项远程请求 Auth；只有规划边界发现授权版本变化时才刷新该 run 的上下文。模型参数中生成的 userId、role、admin、permissions 均不是身份来源。签名许可仍不能替代接收域对 owner、参与关系、资源来源、业务状态和撤回版本的核查。

**根因**：在 Graph 内逐工具访问 Auth 会把模型编排次数放大成身份服务依赖次数，并让普通下游故障扩大为整条请求失败；若在持久 run/session 确定前伪造绑定字段，也会使重试或续接关联到错误执行。Supervisor 在入口校验 run owner、session 与幂等事实后一次性绑定真实关联；仅传递父上下文而不绑定实际请求又允许篡改 body 或重放。父上下文提供不可替换身份上限，逐请求 proof 提供实际请求完整性，本地验签减少同步 RPC；领域资源检查继续维护各业务的真实授权边界。

**代码位置**：`gateway/GatewayAuthorizationFilter`；`agent-service/AgentPrincipalContext`、`AgentExecutionBindingCoordinator`、`AgentAuthorizationConsumer`、`OfficialA2aAgentClient`、`SupervisorToolLoopGraph`、`SupervisorSessionOwnershipService`；`memory-service/MemoryController.getSessionMemory`；`common/authz/AuthzWireCodec`、`common-a2a/A2aAuthorizationVerifier`、`common/mcp/authz/McpAuthorizationFilter`；`InterviewAuthorizationFilter` 与 `InterviewAuthorizationScope`。

**关联**：LR-1/139/140/142/143/144；KI-170/174/202/203/265/266/267；change `unify-versioned-permission-context`任务5–9；change `unify-user-organization-and-role-authorization`任务5.4。2026-11-12 WSL 开发栈已用真实 MySQL/Redis 和 Gateway API 验证登录 actor 不被 prompt/context 中的 `userId`/`brokerId` 替换、首次 Memory session 初始化，以及一次 Graph 中两次 Listing subAgent 调用；role-only 切换后复验仍通过。浏览器专项仍待前端工程，生产部署不由此记录推断。

## LR-146 Auth维护显式broker映射，公开房源范围与私有归属分开

**结论**：Auth维护类型化且唯一的`userId→brokerId`映射，并将其纳入授权快照、请求上下文签名与版本失效；不从相同数字、登录角色、请求体或模型参数推断业务身份。Customer档案及其跟进、委托、收藏等子记录按映射brokerId限于本人；房源创建、变更、删除和含业主/证件/合同字段的详情按映射brokerId限于本人。`ListingDTO`与RAG公开摘要继续保持既有范围：经纪人只看未删除且ON_SALE的房源，可跨broker浏览；业务管理员使用显式`listing.read.all`业务范围查看全部状态。管理员没有broker映射时不生成虚构brokerId，因此不能以管理员身份新建个人归属数据。Customer调用Listing时转发原Auth签名响应与绑定该响应摘要及精确房源查询的服务请求证明；Listing本地验签、核对`listing.read`和房源状态，不逐次回Auth，也不转发用户Bearer。

**根因**：brokerId是业务库主体键，不等于平台userId，模型或请求中的同名字段不能证明归属。房源摘要是既有在售业务检索面，不能因为新增身份映射而改变LR-31的状态范围；详情响应含证件及合同资料，写操作也会改变主体资源，必须再验证资源归属。请求级Auth上下文让Listing/Customer在入口本地验签并复用主体映射，RAG继续独立检查签名范围和房源状态。

**代码位置**：`common/authz/AuthzContract`、`AuthorizationSnapshot`、`AuthorizationContext`、`AuthzRequestScope`、`AuthzCanonicalHash`；`common/rag/RagAuthorizedListingReadRequest`；`auth-service/AuthorizationRepository`、`RoleAuthorizationManagementService`、`AuthAuthorizationRpcServiceImpl`；`listing-master-service/ListingAuthorizationIngressFilter`、`ListingManagementServiceImpl`、`ListingRagIdentity`、`ListingMasterRpcServiceImpl`；`customer-service/CustomerAuthorizationIngressFilter`、`CustomerManagementServiceImpl`、`ListingReadClient`；`rag-service/RagAccessControl`。

**关联**：LR-31/145；KI-55；change `unify-versioned-permission-context`任务4.6、10.1。2026-11-12 实际 Graph API 已通过两次 Listing A2A 只读调用。2026-11-13 项目负责人对开发库 `broker_id=1` 数据作出逐行适用的负责人确认；结合 Auth 审计中的唯一 `BROKER:1→userId=1` 映射，通过 Customer/Listing 证据账本将3条客户档案、1条咨询和3条房源回填为 `owner_user_id=1`，Customer账本4条、Listing账本3条均为 `APPLIED`。其他主体/数据没有该确认时仍不回填；本地数据验收不代表生产开关/密钥配置。

## LR-147 Business与Settlement使用精确域操作，未映射财务主体保持关闭

**结论**：Business分析方法在REST、Dubbo、A2A与MCP共享服务入口检查各自的精确`business.*.all`操作；宽域分析只有当前签名授权显式包含对应操作时才执行。Settlement读取、规则维护、结算计算、分账、汇总读取/重建、批次和状态动作分别登记操作码。Auth上下文在REST、MCP与A2A请求线程本地复用，不逐工具访问Auth；不具备可信上下文的Dubbo/RPC及后台任务不切为SERVICE全权。尚无userId→employee/store/payee映射或签名Contract调用时，结算计算、合同自动生成、批次、状态确认及未经签名的银行回调均在读写数据或跨服务调用前拒绝；旧“已付款”模拟不会继续写PAID。

**根因**：Auth目前仅维护显式userId→brokerId映射；Business数据使用员工/门店标识，Settlement还依赖合同和收款员工标识，不能把brokerId、userId或LLM字段互相转换。即使权限码允许某项业务动作，它仍不能证明目标员工和合同的关系；SERVICE也不能因定时任务/内网RPC身份获得任意用户数据。将已实现操作独立授权、未知关联和真实支付硬拒绝，可以在不增加逐节点远程Auth调用的前提下保留入口级授权，并明确剩余数据关系。

**代码位置**：`common-a2a/VerifiedDomainAuthorization`、`A2aCredentialContext`、`common/mcp/authz/McpAuthorizationScope`；`business-service/BusinessAuthorizationIngressFilter`、`BusinessAnalyticsServiceImpl`；`settlement-service/SettlementAuthorizationIngressFilter`、`SettlementManagementServiceImpl`、`SettlementRpcServiceImpl`、`SettlementController`、`SettlementAutoGenerateJob`；迁移`20261026_business_settlement_authorization.sql`。

**关联**：LR-138/139/140/145/146；KI-204；change `unify-versioned-permission-context`任务10.2。REST ingress、A2A版本化委托及MCP工具映射保持默认关闭/空配置；定向fixture回归不代表员工关系、跨域RPC proof、真实支付或部署启用已验收。

## LR-148 Marketing的A2A房源摘要读取复用run context并逐请求证明

**结论**：Marketing在版本化A2A lease中读取房源时，转发Auth签名的`AuthorizationContext`与`AuthzFreshness`，并为实际单房源摘要RPC生成服务HMAC proof；proof绑定完整序列化请求及两项签名证据。Listing按原Auth context受众`agent-service`本地验证context与freshness签名，再验证Marketing caller HMAC、actor/revision/epoch/hash、run/session及硬截止；随后检查精确`listing.read`或显式`listing.read.all`，只按`ListingDTO`公开摘要返回未删除的在售房源，显式全读操作可读取全部状态。此路径不转发用户Bearer、不把LLM字段当actor、不逐次调用Auth，且由Listing授权开关控制并默认关闭。

**根因**：A2A版本化lease没有legacy `RagCredentialContext`，因此Marketing旧的Listing RPC在同一Graph运行内会因为缺少Bearer/beacon而失败关闭。把父context/freshness直接交给Listing验签并用调用方HMAC绑定真实子请求，可以继承不可替换的run身份与原授权上限，同时保留Listing的房源状态真源。不得伪造完整`AuthzResponse`/管理员快照来填补DTO，也不能用模型生成的用户字段或重新查询Auth绕过请求级协议。

**代码位置**：`RagContextAuthorizedListingReadRequest`、`RagCanonicalHash.requestHash`、`ListingMasterRpcService.readAuthorizedContext`、`ListingRagIdentity.verifyAuthorizedReadContext`、`MarketingListingReadClient.getWithVersionedContext`。

**关联**：LR-140/145/146；KI-205；change `unify-versioned-permission-context`任务6.1/10.3。该A2A读取路径仅源码/定向回归验证；Listing/Marketing密钥、生产调用链与数据库迁移尚未部署或启用。

## LR-149 Compare报告与Media后台生成继承签名身份并继续校验资源owner

**结论**：原独立 Compare 在每次生成时以已验签 Auth actor 读取当前 Listing 快照，再按 actor+比较指纹复用缓存；来源版本 hash 对应报告内的不可变 Listing DTO 快照。此处的 Compare 分享规则是迁域前背景，当前 Listing 行为见 LR-99：`compare.report.create` / `compare.report.read.own` 是签名基线动作标识，不是角色权限；`compare.report.share.public` 不迁入 Listing。Media 任务在提交前要求 `media.task.submit.own/all`、`media.generate.background` 及 Listing `listing.assets.bind.own/all`，Listing 本地验 Auth context 或 response、调用方 HMAC 和 broker 映射后核实目标行归属。签名后台 permit 再绑定 taskId、精确请求 hash、actor/broker/listing、Auth context/freshness、服务 key 与截止；worker 本地验签、原子领取，过期排队任务终结，不逐节点查询 Auth。未建立可验证的 Marketing 素材关联，因此拒绝 `contentId` 任务。

**根因**：Compare shareCode和Media taskId都是定位符，本身不证明用户；缓存若只按输入ID命中会把其他用户报告或过期来源混给当前请求。后台任务跨越原请求线程后也不能把MQ正文、callerService或任务编号当身份。将用户签名上下文限制到精确资源读取/后台操作，并保留Listing/缓存owner真源，可避免模型字段替换身份且不把每次Graph内部动作变成Auth RPC。公开分享是发布人主动改变范围，必须使用独立许可。

**代码位置**：`compare-engine-service/CompareListingReadClient`、`CompareAnalysisServiceImpl`、`CompareReportCacheServiceImpl`、`CompareAuthorizationIngressFilter`；`common/rag/RagAuthorizedListingAssetWriteRequest`、`RagContextAuthorizedListingAssetWriteRequest`；`listing-master-service/ListingMasterRpcServiceImpl.authorizeAssetWrite*`；`media-worker-service/MediaListingAuthorizationClient`、`MediaBackgroundPermitSigner`、`MediaGenerationTaskServiceImpl`、`MediaTaskStoreServiceImpl`。

**关联**：LR-145/146/148；KI-115/117；change `unify-versioned-permission-context`任务10.4。新操作只登记、无推断角色授予，REST/Listing授权默认关闭；Media任务状态仍为进程内存，重启恢复未验且未实现。

## LR-150 Notification actor与recipient分离并按操作边界授权

**结论**：Notification中当前登录/委托用户只从本地已验证Auth context读取。REST兼容字段`userId`仅能作为可选一致性断言，查询始终使用actor；Agent/MCP本人消息查询不暴露该参数。标读先查消息recipient必须等于actor。站内本人发送和向他人发送分别要求`notification.message.send.own`与`.send.all`；邮件、机器人、事件消费审计查询使用独立显式操作，角色或Memory caller登记都不替代recipient范围。Supervisor工作流事件由服务端从已绑定run写入actor和run metadata，Notification仅消费事件白名单并检查recipient与执行关联。旧Dubbo通知签名没有请求证明，不能安全推断actor或目标，因此关闭；Contract/Customer定时任务不能把brokerId当userId，保持停用，见KI-206。

**根因**：用户是消息动作的主体，recipient是消息目标。共用`userId`字段名会把目标错当主体；而同号broker/user数据也不形成映射。把本人读取、本人发送、跨用户发送和外部通道分成精确操作，才能避免模型改写主体或在工具之间继承过宽权限。一次run内部继续验证本地已签名请求上下文，权限刷新留在Supervisor/Auth边界，不为每条消息调用Auth。

**代码位置**：`notification-service/NotificationController`、`NotificationManagementServiceImpl`、`NotificationTools`、`NotificationMcpTools`、`NotificationWorkflowEventService`、`NotificationRpcServiceImpl`；`contract-service/ContractReminderServiceImpl`、`customer-service/CustomerReminderServiceImpl`；权限迁移`20261026_notification_authorization.sql`；契约`docs/notification-api-auth-contract.md`。回归覆盖actor查询/目标篡改、消息owner、精确发送操作、服务端事件recipient、旧RPC拒绝与提醒关闭。

**关联**：LR-103/106/143；KI-151/206；change `unify-versioned-permission-context`任务10.5/10.6。HTTP和MCP验证开关默认关闭；SQL权限码登记不授予普通角色，也不证明生产密钥或调用链已启用。

## LR-151 A2A耐久授权状态随provider数据库发布，Auth执行绑定留在Auth库

**结论**：Auth 的 `auth_authorization_execution_binding` 属于 `bk_auth`；A2A nonce、持久 task owner 和在途 reservation 属于实际处理该 A2A 请求的 provider 数据库。相同的 A2A 状态迁移分别登记到有持久 DataSource 的 Interview、Listing、Marketing、Notification、Business、Contract 与 Settlement 数据库。Compare 与 Media 当前没有受管关系型 DataSource，因此版本化 A2A 模式必须保持关闭，直到耐久状态存储被接入和验收。所有授权 schema 迁移只前向应用，应用制品回滚不删除授权事实。

**根因**：`JdbcA2aTaskAuthorizationStore` 使用 provider 自己的 DataSource 来实现 nonce 防重放、task owner 约束与请求 reservation；把这些表集中到 Auth 或 Agent 数据库会新增跨服务存储依赖，并不能证明 provider 本地队列副作用前已经完成同一事务边界。Auth 执行绑定则由 Auth repository 在 `bk_auth` 持久化。按服务数据库重复应用同一幂等 SQL，使同一 provider 的多实例共享授权事实；没有耐久数据库的服务不允许退回进程内 Map。

**代码位置**：`sql/migrations/20261026_authorization_execution_binding.sql`、`sql/migrations/20261026_a2a_task_authorization.sql`；`docker/mysql/init-manifest.tsv`与对应 schema checks；`scripts/deploy/run-init-manifest.sh`；`common-a2a/JdbcA2aTaskAuthorizationStore`；`auth-service/AuthorizationRepository`；`docs/authz-versioned-rollout-rollback.md`。

**关联**：LR-41/141/145；KI-170/172/208；change `unify-versioned-permission-context`任务6.2/11.6/11.7。manifest 静态验证不表示真实数据库迁移、应用回滚或多实例验收已完成。

## LR-152 版本化鉴权秘密只经 Compose 注入，Nacos仅保存占位符

**结论**：Auth/Agent 新授权开关分别使用 `AUTH_AUTHORIZATION_ENABLED` 与 `AGENT_AUTHORIZATION_ENABLED`，默认均为false。Compose仅把Auth Redis writer密码传给Auth、reader密码传给Agent，并把TLS设置传给两者；Nacos只保留环境变量占位符，绝不保存密码明文。开发栈普通业务Redis继续使用6379；版本化授权读写使用独立TLS端口6380、独立JVM信任库与Git忽略的持久ACL文件，Auth/Agent各自只持有自己的ACL凭据。Auth Redis启用和writer/reader就绪声明仍是独立开关，只有服务端ACL持久化、TLS hostname验证和正反权限验收后才能设为true。Nacos发布成功与容器配置更新是两个不同动作；运行中容器需按部署流程重新创建才会接收新的Compose环境值。

**根因**：Nacos模板是可共享配置，不是容器秘密存储；Compose若不显式透传，`.env`值不会进入应用进程，而把值写进Nacos会扩大凭据读取面。主授权开关、Redis ACL就绪声明和密码各表达独立事实，合并或自动推导会导致不完整部署被误判为安全就绪。专用TLS端口将新增授权传输保护与现有业务Redis客户端隔离，避免让没有TLS配置的既有客户端被隐式切换。

**代码位置**：`docker-compose.yml`的Redis ACL/TLS服务及Auth/Agent environment；两服务 `application.yml` 与 `nacos/auth-service.yaml`、`nacos/agent-service.yaml`；`scripts/security/configure-authorization-redis-acl.sh`、`verify-authorization-redis-acl.sh`；`docs/authorization-redis-acl.md` 与 `docs/authz-versioned-rollout-rollback.md`。

**关联**：KI-209/210；change `unify-versioned-permission-context`任务11.1/11.5/11.7。Redis专用通道与ACL已在本地开发栈验收；Nacos中的 `trusted-callers` 仍为空，服务健康及Redis链路通过不代表浏览器/Gateway到Agent的用户授权调用已完成端到端验收。

## LR-153 Auth授权RPC选择构造器序列化并规范查询集合的wire类型

**结论**：Auth授权provider仅对 `AuthAuthorizationRpcService` 声明Dubbo `fastjson2ctor`序列化及优先协议，不全局切换RPC序列化。`RequestBinding.query` 在签名规范化后存为普通 `ArrayList`，访问器每次返回防御性 `ArrayList` 副本；调用方可修改副本但不能改变原上下文，query仍保留排序、重复项和哈希语义。

**根因**：Auth授权DTO是record且含参数化查询列表，Dubbo默认Fastjson2 JSONB在真实provider调用上不能稳定重建查询集合；改成Hessian会触发Java 17模块反射限制，全局改协议则会影响其他Dubbo服务。使用仓库已有的构造器序列化SPI并固定wire集合类型，把兼容范围限制在Auth授权provider；返回防御性副本则同时维持逻辑不可变性与可序列化类型。

**代码位置**：`auth-service/AuthAuthorizationRpcServiceImpl`；`common/authz/RequestBinding`；`common/serialize/Fastjson2ConstructorSerialization`；`common/authz/AuthzSerializationTest`。

**关联**：KI-211；change `unify-versioned-permission-context`任务4.2/11.5。Dubbo序列化协商取决于provider/export协议声明，见[Apache Dubbo Serialization Protocol Upgrade](https://dubbo.apache.org/en/overview/mannual/java-sdk/reference-manual/serialization/serialization-upgrade/)；全局序列化配置未变。

## LR-114 知识派生通过访谈域独立用途授权跨域

**状态**：这是本 change 的历史设计，已由 LR-116 取代；当前方案以 LR-116 为准。

**结论**：本 change 新增的经营案例、打法、revision、审核/发布事实与任务回执归 `knowledge-service`/`bk_knowledge`；Interview 继续独占 session、turn、transcript/raw+sanitized body、来源版本、报告及报告任务。知识读取逐字稿必须先获得 Interview 独立签发且可撤回的用途授权，绑定精确 `assetId`、snapshot/content hash、内容/脱敏修订、`knowledge_derivation`、唯一 consumer `knowledge-service` 与目标知识 scope。`visibility=PRIVATE|PUBLISHED`、L0–L3 和报告 ID 不替代该 grant；grant 不改变访谈公开状态。知识只保存授权/来源引用和经验证的必要派生材料，不复制 raw transcript 或重用 Interview/报告 ID。知识来源访问继承当前 Auth 签名 context/freshness，由 `knowledge-service` 对完整请求生成服务 proof，Interview 本地验证 proof、来源关系与 grant，不转发用户 Bearer、不逐次调用旧 Auth permission RPC。来源 grant 撤回或精确绑定失效后，知识正文停止读取和输出。

**根因**：Interview 报告、归档等级和公开可见性各自服务于访谈域内用途，不能表达“这个主体允许哪个服务把哪份冻结逐字稿用于哪个知识范围”。把知识事实继续写入 Interview 或复制原稿会造成双重权威；只靠发布状态会将公开读取权扩大成知识派生权；只缓存 grant 则会让撤回后的已发布知识继续输出。独立 grant 把用途授权放回来源真源域，并用精确版本及目标范围限制派生。

**代码位置**：现有来源字段为 `interview-service/InterviewAssetEntity` 与 `InterviewAssetService`；现有用户/案例授权入口为 `InterviewAuthorizationService`、`InterviewAuthorizationScope`；新 grant/provider 规划在 `interview-service`，wire 类型在 `common/interview/transcript/**`，知识依赖和校验在 `knowledge-service`。跨服务签名请求沿用 `A2aCredentialContext.Lease` 的 Auth context/freshness 及 Marketing→Listing `readAuthorizedContext` 模式。

**关联**：LR-3/6/8/59/90/148；KI-15/204；change `extract-knowledge-operations-domain`。本条记录该 change 的目标边界，不表示 Interview grant、knowledge-service 或真实 Auth/Memory 登记已经实现/上线。

## LR-115 来源数据模式必须来自可信 provenance

**结论**：Knowledge 来源 `dataMode` 必须由服务端可信 provenance 提供；当前 `InterviewAssetEntity.source` 仅为 `AUTO|UPLOAD` 且没有 `dataMode` 字段，因此无独立可信来源信息的存量逐字稿返回 `UNKNOWN`。L0–L3、公开状态、自动采集/人工上传都不推断 REAL 或 SIMULATED；仅受控来源元数据或测试夹具能标记 SIMULATED。新增模式描述不改写既有脱敏正文、contentHash 或 snapshotHash；派生 knowledge revision 保留每个来源的模式。

**根因**：`source` 记录资产进入方式，archive grade 记录质量门槛，都不是现实/模拟的证据。把它们当数据模式会把未知样本错误包装成真实经营效果，并污染后续搜索与运营决策；对内容快照哈希混入模式字段也会在没有正文变化时重写来源版本。

**代码位置**：interview-service/InterviewAssetEntity.source/archiveGrade/contentHash/snapshotHash、InterviewCollectionService、InterviewAssetService；当前 Knowledge 来源映射与校验规划在 knowledge-service/InterviewTranscriptSource 和 bk_knowledge 只读视图。

**关联**：LR-3/6/59/114；KI-15；change `extract-knowledge-operations-domain`。当前源码没有持久 provenance，该 change 对存量模式按 UNKNOWN；测试标记不证明生产数据模式。

## LR-116 Knowledge 通过只读视图消费 Interview 当前已发布快照

**结论**：Interview 目前没有返回逐字稿正文的 REST/RPC/MCP API。为满足新增 Knowledge 域且不与并行拆分会话冲突，本 change 不修改 Interview Java、应用配置、源表或迁移，而在 bk_knowledge 建 SQL SECURITY DEFINER 的版本化只读来源视图。该视图仅投影当前 PUBLISHED、L2/L3、脱敏版本达标、未删除且案例/会话关系有效的来源及脱敏 content，不投影 rawContent 或敏感映射；Knowledge 主账号仅获 bk_knowledge 业务表读写权，独立来源账号仅获此视图 SELECT；Compose 应用容器不持有 root 权限。PUBLISHED 是本期唯一现有来源准入信号，用户执行 Knowledge 动作仍需独立通过 Auth 签名上下文、freshness、精确操作和 Knowledge 资源范围。每次使用复核来源状态和 publication/content/sanitization 修订，发布撤回或检查失败时停止输出。

**根因**：Interview 公开来源工具只有元数据，不能满足知识提炼对正文和精确证据的需要；向 Interview 加 grant/provider 会改动同时拆分的旧服务并产生迁移冲突。只读视图把最小数据面放在 Knowledge 自己的 schema 内，使 Knowledge 主账号没有 Interview 表权限，来源账号也不能读取源表或写入；来源访问仅依赖现有显式发布状态。相比直接授予源表列权限，受限视图能在数据库边界排除未发布正文；代价是 Knowledge 需镜像 Interview 当前表结构与公开资格规则，必须通过版本锁定、SQL/check 和资格对照测试发现漂移。

**代码位置**：Interview 权威条件仍在 `interview-service/InterviewAssetMapper.selectPublicAssets`、`InterviewAssetService.publish/revokePublication/isPubliclyEligible/requireUsableSource`、`InterviewAssetEntity` 和 `Sanitizer.VERSION`；本 change 镜像在 `knowledge-service/.../InterviewTranscriptSource`、`sql/migrations/20261027_knowledge_domain.sql` 与 `docker/mysql/checks/knowledge-domain.sql`。SQL view 不投影原文敏感列，Java 双阶段读取绑定精确快照并复核标题/正文凭据形态与正文 hash。该实现通过本地源码与 H2 适配测试，不代表迁移已应用或源库联机验收完成。

**关联**：LR-3/6/8/59/90/115；KI-15；change extract-knowledge-operations-domain。旧 LR-114 所述 Interview 用途 grant 方案已由本条替代，本 change 不增加 Interview grant API 或表。

## LR-117 Knowledge Agent 的 Memory 对话流不得承载 Interview 正文

**结论**：knowledge-agent 使用 A2aMemoryHookFactory 固定为 caller knowledge-service、domain knowledge、agent knowledge-agent，并在 ReactAgent 与 OfficialA2aAgentExecutor 共用同一 hook。现有 hook 在模型/工具执行前加载工作集，完整轮次结束后复核和归档；Memory 配置只允许 Knowledge 公钥与 knowledge: [knowledge-agent] caller/domain/agent 组合，并通过 Dubbo Nacos registry 连接；不授予经验发布或共享 grant。该 hook 会归档用户/助手文本以及工具调用参数和工具响应，因此逐字稿正文、原声 quote、rawContent、敏感映射和完整 Knowledge revision 不得进入 Agent 消息流。正文提炼与证据定位在 Knowledge 服务内部完成，Agent 工具只传 assetId、revision、状态、任务 ID 和受限摘要；以 Memory 哨兵测试验证归档中不含来源正文。

**根因**：Memory 的工作集读取和 A2A 请求归档是 Agent 生命周期的必需部分；只确认 hook 已接入，不能保证来源正文不会沿着通用 tool-call/tool-response 投影写入 Memory。按 agent/domain 隔离并限制消息形状，才能同时复用既有工作集能力与保持逐字稿来源的存储边界。公钥、caller 白名单、Nacos data ID、Compose 环境、.env.example 和 Knowledge 配置模板必须同步；Nacos 仅含密钥占位符，私钥保留在服务独立秘密挂载中。

**代码位置**：`common-a2a/A2aMemoryHookFactory`、`A2aMemoryAgentHook.beforeAgent/afterAgent/project`；本 change 的 `KnowledgeOfficialA2aAgent`、`KnowledgeInputGuardHook`、`KnowledgeAgentTools`、`nacos/memory-service.yaml` trusted callers、Knowledge `application.yml`/Nacos、Compose 与 `.env.example`。本地输入哨兵测试验证正文/原声不能进入 Agent 用户消息；完整 Memory 实际归档哨兵、密钥登记和 Nacos 运行态仍待协调验收。

**关联**：LR-90/94/97/116/152；change extract-knowledge-operations-domain。Memory service Java 和已有 caller 权限不变；本条记录新增 Knowledge 接入约束，不表示 Knowledge caller/key/config 已部署。

## LR-118 v1 案例与对应打法共用一个 Knowledge 聚合身份

**结论**：domain-parallel-v1 将一个经营案例及其对应结构化打法建模为一个 Knowledge 聚合：稳定 `knowledge_id` 同时标识案例元数据与打法，不额外创建可变 `playbook` 表或第二个 `playbook_id`；结构化打法、证据级别和未核实项保存在不可变 `knowledge_revision.body_json`，每次编辑/生成创建新 revision。编辑 revision 继承前版的 SourceRef 和 dataMode，来源仍须在提交、审核、发布和读取前实时复核；人工编辑内容保持 `UNVERIFIED`，不因已有来源引用而升级为已核验。旧 Interview `playbook_card.id` 不复用。若将来要求一个案例关联多个独立审核/发布的打法，应单独扩展版本化领域契约。

**根因**：当前冻结消费者契约只引用 `knowledgeId + revision`；将案例与其打法拆成两个身份会让搜索引用、审核、发布和撤回到底针对哪个 revision 变得不明确，也会产生重复权限与双重生命周期。将事实元数据与不可变打法正文分层存储，可以维持一个授权/回执/来源边界，同时让每次内容变化可审计。

**代码位置**：`knowledge-service/.../KnowledgeCaseRecord`、`KnowledgeRevisionRecord`、`KnowledgeLifecycleService`；`sql/migrations/20261027_knowledge_domain.sql` 的 `knowledge_case`、`knowledge_revision.body_json`；`docs/contracts/knowledge-domain-parallel-v1.openapi.yaml`。

**关联**：LR-115/116/117；change `extract-knowledge-operations-domain`。该模型为本 change v1 实现范围，不迁移 Interview 旧打法表或其存量 ID。

## LR-119 OWN案例审核权限只开放待审候选并由owner完成发布

**结论**：`knowledge.case.review.decide.own` 代表非 STORE 范围内的审核员权限，不代表案例 owner 权限。审核员可查看并审核 `REVIEW_PENDING` 的当前候选 revision；该权限不能读取草稿、已发布、已撤回内容，也不能用于搜索。审核人必须不同于 owner；APPROVE 只写入审核决定并保持 `REVIEW_PENDING`，owner 再凭 `knowledge.case.publish.own` 和当前 revision 的 APPROVE 执行发布。Auth 角色分配仅作为协调建议：作者使用 own 生命周期操作，审核员只持有 review.decide.own；当前 Auth `businessAdmin=true` 可获得所有 active catalog 权限，但不能由 `roleCode=ADMIN` 推断，且 Knowledge 仍执行资源 owner 检查。

**根因**：若审核操作复用 owner 校验，独立审核员不可能审核；若仅去掉 owner 校验而沿用详情读取，又会把审核许可扩大为全状态读取。将待审候选读取限定在同一精确 review 操作和单一生命周期状态，既满足分离职责也不改变 owner 对草稿、发布和撤回的边界。

**代码位置**：`knowledge-service/KnowledgeAuthorization.requirePendingOwnReviewRead`、`KnowledgeLifecycleService.read/review/publish`；`docs/knowledge-service-operations.md` Auth 操作与角色矩阵；OpenSpec knowledge-operations 权限要求。回归覆盖非 owner 审核、owner 自审拒绝、review 权限仅读待审版本。

**关联**：LR-90/116/117/118；KI-216；change `extract-knowledge-operations-domain`。

## LR-120 Compose Knowledge数据库URL缺省使用服务网络DNS

**结论**：Knowledge 的主库与来源库在 Compose 内默认连接 `mysql:3306/bk_knowledge`；部署者提供非空 `KNOWLEDGE_PRIMARY_DB_URL` 或 `KNOWLEDGE_SOURCE_DB_URL` 时使用显式值。`.env.example` 保留空 URL 以便 Compose 默认与宿主机/外部数据库配置分开；宿主机直接运行服务必须填写完整 JDBC URL。数据库用户名/密码仍必须非空，空凭据不得回退 root 或 H2。

**根因**：Compose 会显式向服务传递 `.env` 中的空字符串，Spring 的 `${KEY:default}` 不会把已定义的空值当成缺省值。仅在 `application.yml` 写默认 JDBC URL 会因此失效并阻断服务启动。把容器 DNS fallback 放在 Compose 插值层能与 Compose MySQL 服务一致，同时保留显式外部数据库覆盖。

**代码位置**：`docker-compose.yml` 的 Knowledge datasource environment；`knowledge-service/src/main/resources/application.yml` 与 `KnowledgeDataSourceConfiguration`；`scripts/deploy/test_knowledge_config.py`。

**关联**：LR-116/119；KI-217；change `extract-knowledge-operations-domain`。静态配置验证不代表远端数据库可达或账号已解锁。
## LR-154 权限码只保护受限拦截点，基础操作保留身份与资源校验

**结论**：权限码只用于默认不向所有有效登录用户开放、必须显式授予的受限能力；普遍开放的基础功能不要求逐 endpoint、CRUD、Graph 节点或 subAgent 配码。无权限码不表示匿名或无边界访问：所有操作仍验证有效 actor/签名上下文；涉及资源或状态转换时，业务域按可信身份检查 owner/参与关系和业务状态。`.own`/`.all` 是作用范围，不自动决定是否要码；本人范围签章、发布等高风险能力仍可设为受限拦截点。现有目录码和角色授予须逐项核对消费者后再经受控迁移精简，不能直接批量删码或移除守卫。

**根因**：把每个接口操作都登记为权限码会造成目录和角色授予膨胀，并将普通 Graph/subAgent 调用耦合到多余的授权判断；反过来，把“免权限码”理解为免认证会让用户身份与业务数据隔离失守。将精确权限码限定为受限能力，同时保留始终执行的 actor、owner/关系和状态检查，能减小目录且不放松数据和状态边界。

**代码位置**：`docs/auth-authorization-permission-system.md`；OpenSpec delta specs `openspec/changes/unify-versioned-permission-context/specs/versioned-authorization-context/spec.md`、`specs/authentication-baseline/spec.md`、`specs/domain-authorization-adoption/spec.md`；本次已完成精确分类与目录退役，见LR-155。

**关联**：LR-139/140/145/146/155；KI-170；change `unify-versioned-permission-context`。权限码边界原则与本轮已确认清单分开记录，防止把“普遍基础”误解为免认证。

## LR-155 基础动作签入请求上下文，但不进入权限快照

**结论**：经逐项复核，将现有目录中的26个普遍基础动作标识作为签名 `AuthorizationContext.allowedOperations` 的可路由动作集合；Auth授权 `snapshot.permissions`、角色授予和有效权限并集只保留受限拦截点。共享 `AuthzOperationPolicy` 是唯一精确分类源；消费者必须同时验证签名身份/请求关联，按业务检查owner、参与关系和状态。Agent本地能力只有被明确登记在 `AGENT_AUTHORIZATION_BASELINE_CAPABILITIES` 的精确 `local:<tool>` 才免权限码，并仍要求有效actor和持久run/session；默认空集。目录迁移停用这26条权限、清除精确角色授予并发布所有用户的新revision/outbox，保留目录行供审计。

**根因**：基础动作仍需绑定到签名请求，防止LLM或请求正文替换用户/动作；但把这些动作放在权限快照中会继续把“有效登录即可使用”的功能误建模为角色授予。区分签名动作集合与受限权限集合，既保留业务域身份及数据/状态边界，也使常规Graph/subAgent动作无需逐项授予或对Auth远程查询。受限权限仍须在入口请求、服务ACL、用户角色/管理员快照中全部满足，基础动作不能借此提升为未分类的新操作。

**代码位置**：`common/authz/AuthzOperationPolicy`、`AuthzResponse`、`AuthzRequestScope`、`AuthorizationSession`、`common-a2a/VerifiedDomainAuthorization`、`common/rag/AuthRagPrincipal`；`auth-service/EffectivePermissionService`、`AuthAuthorizationRpcServiceImpl`、`AuthPermissionRpcServiceImpl`；`agent-service/AgentAuthorizationProperties`、`AgentPermissionService`；`sql/migrations/20261028_baseline_permission_retirement.sql`及`docker/mysql/init-manifest.tsv`；`docker-compose.yml`、`nacos/agent-service.yaml`、`docs/auth-authorization-permission-system.md`与OpenSpec delta。

**关联**：LR-154；KI-170/208；change `unify-versioned-permission-context`任务1.4/2.6/11.6。Nacos配置发布与开发MySQL实际应用需分别留存验收证据；不能仅凭源码/清单校验称为数据库已更新。

## LR-156 已应用迁移按账本校验哈希后跳过历史状态复验

**结论**：受管MySQL runner先比较 `bk_schema_migration` 中记录的migration文件及schema check哈希；记录存在且哈希完全匹配时，将该项作为已应用迁移跳过，不重放SQL，也不重复验证其当时的状态断言。只有账本中没有该项时才执行SQL、运行schema check，并在成功后写入哈希账本；哈希变化继续硬拒绝。

**根因**：schema check描述迁移刚执行时的后置条件，不一定是永久不变量。之后的合规迁移可能有意停用权限或改变状态；重放所有旧SQL会引入副作用，复验旧check则会把正确的新状态误判为损坏。最终现状应由最新的领域检查验证，而历史账本负责证明具体迁移制品未变、且该迁移已经完成。

**代码位置**：`scripts/deploy/run-init-manifest.sh` 的manifest哈希与已应用分支；`scripts/deploy/test_init_manifest.py`；`docker/mysql/init-manifest.tsv`及当前迁移的独立schema check。

**关联**：KI-213；change `unify-versioned-permission-context`任务2.6/11.6。此规则不替代fresh数据库验收、末端状态检查或安全制品回滚演练。

## LR-157 旧 promotion 库保留作迁移回退，不默认开放运行期读取

**结论**：营销生命周期的活动读写只落 `bk_marketing`。旧 `bk_promotion` 库、数据库地址和旧 Nacos 配置在迁移及回退窗口内保留，但不作为有效发布 writer，也不默认授予 MySQL MCP 只读访问；确有迁移审计需要时由运维通过显式、受审配置开放。

**根因**：保留历史数据和可回退制品并不要求把旧服务重新加入日常运行面。默认仍开放旧库会让合并后排查和工具查询继续依赖两套数据口径，且增加误读旧数据的机会；直接删除旧库又会破坏迁移核对和回退能力。

**关联**：LR-90/116/117/118；KI-212；change `consolidate-marketing-promotion-domain`。

## LR-158 Knowledge内容摘要不等于修订身份，幂等回执绑定目标

**结论**：Knowledge revision 的身份由 `(knowledge_id, revision_no)` 决定；`content_hash` 仅指正文内容，因此标题/标签变化或正文回滚可在不同 revision 中复用同一摘要。已有 request id 的操作回执，除请求摘要和 actor 外，还必须匹配原 `target_id`；复用 request id 对另一个 Knowledge 目标操作时返回 `IDEMPOTENCY_CONFLICT`。create 尚无调用方目标 ID，重放时按原请求和 actor 返回第一次创建的目标。完成操作回执需要将预留响应从 `{}` 更新为最终 JSON，应用账号因此需要对该表拥有 UPDATE。

**根因**：幂等键 `(request_id, operation)` 并不天然约束请求体之外的目标对象；正文内容哈希也不代表整个聚合修订。把二者混为唯一身份会拒绝合法的元数据修订，忽略回执目标则可能把 A 案例的成功结果错误返回给 B。

**代码位置**：`knowledge_revision` 迁移与 `knowledge_operation_receipt` 最小授权；`KnowledgeLifecycleService.replay/reserve`；Knowledge migration manifest 与静态配置检查。

**关联**：KI-220；change `extract-knowledge-operations-domain`。

## LR-159 营销草稿在素材生成前完成授权预检

**结论**：MCP 草稿创建入口在调用素材生成 RPC 前，先校验 `marketing.content.create.own` 与可信 broker identity；底层 `MarketingAssetService.saveContents` 继续保留同一授权校验，作为持久化边界的独立守卫。入口预检不取代服务层授权，也不允许无可信身份的请求触发外部素材生成。

**根因**：MCP 工具会先调用可选的 Media Worker，再进入资产服务。只依赖服务层的写入校验虽然能拒绝未授权持久化，却会让未授权调用先触发外部副作用。将授权检查提前到工具入口可阻止这一副作用，同时保留服务层防绕过保护。

**代码位置**：`marketing-content-service/MarketingMcpTools.createMarketingContentDraft`、`MarketingAssetServiceImpl.saveContents`、`MarketingAuthorizationBoundaryTest`。

**关联**：KI-221；本记录来自修复 CI 暴露的过期授权边界测试，不改变 Knowledge 服务拆分范围或 Interview 源服务边界。

## LR-160 四域新操作登记不推断角色与门店身份

**结论**：知识运营与门店复盘的显式操作及 Agent 调用能力登记到 Auth 操作目录，但不自动新增角色授权；STORE 请求仍须 Auth 签发可信用户—门店映射。

**根因**：操作目录是可分配能力，角色授予和业务资源归属是不同事实；根据已有角色名或请求中的 storeId 猜测权限会越过当前授权边界。Auth 对 businessAdmin 使用既有的全有效目录规则，业务资源与审核人分离规则继续生效。

**代码位置**：`sql/migrations/20261028_four_domain_authorization_catalog.sql`、`docker/mysql/checks/four-domain-authorization-catalog.sql`；关联 KI-223、LR-119/122。

## LR-161 未上线环境移除旧比较服务的默认部署

**结论**：用户于 2026-10-29 确认项目没有正式上线或需保留的历史资产，独立 Compare 模块的源码、维护测试、RPC 契约、Compose 服务、独立 Nacos data ID、Auth/Memory 信任和 Compare Memory 空间均退役；房源比较继续由 Listing 提供。当时旧 `/compare/**` 响应字段由 Listing 兼容 DTO 承接；2026-11-10 按最新决定移除该旧控制器和专属 DTO，仅保留 `/listings/comparisons/**` 新入口与内部 `legacy-local` 来源。

**根因**：项目未正式上线且没有需要迁移的旧报告或在途任务，不再需要保留不可调用的独立服务或身份。旧 HTTP 兼容不再需要，但来源标识及来源版本不是旧 HTTP 入口，不应随之删除；数据库迁移只在确认旧 Promotion schema 为空后删除，并停用未迁移的公开分享权限。

**代码位置**：根 `pom.xml`、`docker-compose.yml`、Listing 比较控制器/测试、Auth/Memory/RAG 配置、受管迁移 540；关联 LR-99、KI-115、KI-224、KI-227。网关配置及部署状态须独立核对，源码修改不代表已部署。

## LR-168 退役数据库的迁移账本必须先集中保存

**结论**：旧库退役前须将每条已执行迁移及校验摘要保存到 Auth 的集中退役账本；准备阶段允许旧库仍存在并核验其原账本，旧库已删除时使用集中账本继续重跑；退役完成后旧库重新出现或摘要不符则失败关闭。

**根因**：现有迁移账本存放在各业务库中，直接删除数据库会同时删除执行记录，使升级重跑无法识别历史迁移，甚至在空库初始化时重建已退役业务。数据库 DDL 会隐式提交，因此准备与完成之间中断时也必须能继续执行。

**代码位置**：`scripts/deploy/run-init-manifest.sh`、`scripts/deploy/test_retired_migration_runner.py`、`sql/migrations/20261030_retire_contract_settlement_databases.sql`。合同与结算的退役迁移已在临时 MySQL 和开发库验证，其他旧库与完整空库初始化仍待验收。

**关联**：change `consolidate-platform-operations` 任务 3.1–3.2、4.1。

## LR-167 复盘域内读取知识保留双重授权

**结论**：复盘读取已发布知识时，在同一验证上下文内分别检查复盘操作和知识读取权限，并由知识服务继续检查可信门店、来源版本、摘要和撤回状态。

**根因**：服务合并消除了知识 HTTP 调用，却不应让拥有复盘权限的用户自动取得知识读取权，也不能把被撤回的来源当作当前事实；知识引用的 revision 和 contentHash 实际位于 knowledgeRef 内。

**代码位置**：`platform-operations-service/.../DomainParallelHttpReadAdapter.java`、`LocalKnowledgeSourceTest.java`；真实数据库和跨服务路径仍待验收。

**关联**：LR-156、LR-163；KI-229；change `consolidate-platform-operations` 任务 2.4、4.2。

## LR-166 统一 Agent Card 同时维护多个内部技能域

**结论**：一张平台经营 Agent Card 可以发布多个内部技能域，并在技能热更新时一起重建；技能仍保留各自 owner、版本和内容摘要。同名技能或重复 owner 直接拒绝发布。

**根因**：对外只有一个 Agent，但现有技能选择与执行校验依赖内部域和精确快照。单 owner 的卡片刷新会丢失其他分支，按名称选择时的同名技能也会产生歧义。

**代码位置**：`common-a2a/.../SkillAgentCardPublisher.java`、`LiveSkillAgentCards.java` 和对应测试；平台经营运行接线仍待完成。

**关联**：LR-28、LR-165；change `consolidate-platform-operations` 任务 2.5。

## LR-165 平台经营单入口先验能力再分支

**结论**：平台经营 Agent 的路由器根据 A2A 请求 metadata 中的精确 `platformCapability` 选择 analytics、review 或 knowledge，先校验对应签名操作，再调用该分支；Supervisor 显式选择能力，调用客户端在签名前再次校验对应权限。取消请求委托给持有任务的执行器核验任务凭据。

**根因**：合并成一个外部入口后，模型或请求不能仅凭自报能力取得其他分支的工具和记忆；知识输入防护与各分支的 Memory 生命周期也不能被绕开。请求体完整性由现有 A2A 授权绑定校验，能力路由仍须自行检查具体操作。

**代码位置**：`platform-operations-service/.../PlatformAgentRouter.java`、`PlatformAgentConfiguration.java` 及其测试；三个内部 Agent 以平台经营服务调用 Memory，分别使用 analytics、review、knowledge 的独立记忆标识，Auth 和 Memory 配置模板登记精确身份；`sql/migrations/20261029_platform_operations_authorization.sql` 登记能力操作但不授予角色。统一配置已接入启动类，并经模拟模型和 H2 装配测试；本机身份密钥已生成，运行配置、跨分支隔离及完整链路仍待验收。

**关联**：LR-117、LR-160、LR-163；change `consolidate-platform-operations` 任务 2.5、4.2。

## LR-164 平台经营知识来源使用独立锁定的视图所有者

**结论**：平台经营知识来源视图由 `platform_operations_view_owner` 持有，该账号保持锁定且只拥有访谈源的必要列读取权；平台经营应用账号和只读来源账号不能直接读取访谈表。

**根因**：合并服务不能把逐字稿源表权限扩展给经营分析或复盘，也不能在退役旧知识服务后依赖其视图所有者。已应用的 570 迁移不可改，通过 580 前向切换视图所有者；重跑按账本跳过历史状态检查，当前状态使用独立检查验证。

**代码位置**：`sql/migrations/20261029_platform_operations_schema.sql`、`sql/migrations/20261029_platform_operations_view_owner.sql`、`docker/mysql/checks/platform-operations-current.sql`。

**关联**：LR-116、LR-156、LR-163；change `consolidate-platform-operations` 任务 3.1–3.3。账号凭据配置与服务运行态访问仍须单独验收。

## LR-163 平台经营门店身份由 Auth 维护且允许多人共享门店

**结论**：一个用户最多关联一个可信 STORE 身份，同一门店可关联多个用户。门店关系由有业务身份管理权限的业务管理员在 Auth 中维护，并进入签名授权快照；请求中的门店 ID 不能自行建立授权范围。

**根因**：原业务身份表为 BROKER 设置了 `(identity_type, identity_id)` 唯一约束，直接复用会错误地限制每个门店只能关联一个用户。独立门店关系表保留原 BROKER 唯一性，门店关系变更通过 writer lock、用户授权版本和 outbox 撤销旧上下文。

**代码位置**：`AuthzContract`、`AuthorizationRepository`、`RoleAuthorizationManagementService` 和 `sql/migrations/20261029_auth_store_identity.sql`。

**关联**：LR-160；KI-223；change `consolidate-platform-operations` 任务 2.5。登记门店身份不自动赋予业务操作权限。

## LR-162 新领域服务身份在 Auth 与 Memory 分别登记（合并前阶段）

**结论**：Knowledge 与 Business Review 在 Auth A2A 中只登记 `RESOLVE_BEACON`，Memory 只登记各自独立的 caller、domain 和 agent；Compare caller 与五类旧 Compare Memory 空间均从 Auth、Memory、RAG 默认配置完整移除。

**根因**：服务公钥、信标操作权限与 Memory 私域分别校验，单独配置某一服务不等于其他验证方已接入；旧服务退出运行后不需要保留默认访问许可。

**代码位置**：`nacos/auth-service.yaml`、`nacos/memory-service.yaml` 及对应服务的 `application.yml`；关联 KI-225、KI-226。

**演进状态（2026-10-30）**：Knowledge 与 Business Review 独立服务身份已由平台经营统一服务身份取代；Memory 仍按 analytics、review、knowledge 三组精确 caller/domain/agent 隔离。Compare caller 和五类旧 Compare Memory 空间已从活动配置移除；物理索引与集合的清理规则见 LR-170。

## LR-169 平台经营 A2A 使用基线入口与分支权限分层

**结论**：Agent 到平台经营 A2A 的通用调用标识使用基线 `agent.chat.use`；分析、复盘、知识仍由请求选择的精确 `platformCapability` 映射为三个独立的非基线操作，并在 Agent 发起前与平台经营路由器内分别校验。Auth 的 Agent `BIND_EXECUTION` ACL 显式登记当前活动权限目录，入口权限仍由 Auth 的原始签名上下文确定。

**根因**：单一 Agent 的 transport capability 只有一个静态映射；若将其映射到某个业务分支权限，其他分支会被错误要求同时拥有该权限。用基线操作表达“允许进入统一 Agent”后，分支检查仍必须绑定到 Auth 签发的用户 scope，不能把 metadata 当授权来源。Auth 执行绑定 caller ACL 又需覆盖入口中实际存在的操作集合，因此使用可审阅的逐项权限目录而不是通配符。

**代码位置**：`agent-service/src/main/resources/application.yml`、`nacos/agent-service.yaml`、`nacos/auth-service.yaml`、`OfficialA2aAgentClient`、`PlatformAgentRouter`；迁移 `20261030_retire_platform_legacy_authorization.sql` 退役旧入口权限。

**关联**：LR-160、LR-165；KI-233；change `consolidate-platform-operations` 任务 2.5、3.3、4.1。

## LR-170 平台经营 Memory 标识与物理 RAG 空间统一收敛

**结论**：合并后的三个 Agent 分支继续各自使用 `analytics/platform-operations-analytics`、`review/platform-operations-review`、`knowledge/platform-operations-knowledge` Memory 身份；RAG 配置中的复盘物理索引和集合以 `review_...` 为唯一前缀。Compare、合同、结算和旧 trade 的五类 RAG 空间只在确认精确清单、ES 文档数为 0、无别名且 Milvus rowCount 为 0 后删除；已验证当前活动模板不再声明这些空间。

**根因**：服务合并只改变服务边界，不应合并不同能力的记忆授权；逻辑身份变更后若遗留物理集合和旧配置，运行探针、运维工具与真实集合会产生不一致。删除前逐项检查空数据，避免将旧业务资产误当无用配置。

**代码位置**：`nacos/memory-service.yaml`、`nacos/rag-service.yaml`、`scripts/verification/RagRuntimeProbe.java`、`rag-service/.../NacosRagTemplateTest.java`；旧模块源码和维护测试已从活动 Maven 聚合退役。Compare、合同、结算及旧经营空间各 5 个索引和 5 个集合已按受控清单完成开发环境清理。

**关联**：LR-162、LR-165、LR-169；KI-227；change `consolidate-platform-operations` 任务 3.3、4.1。

## LR-171 Nacos 管理、配置客户端与 A2A 身份分权

**结论**：Nacos Client API 鉴权、Admin API/控制台鉴权和应用配置/服务发现客户端身份分别配置。配置发布/退役只由一次性 `config-init` 使用 Admin 凭据；A2A AgentCard 提供方与 Agent 发现客户端使用独立 `bkagent` 账号，权限只授予 `BK-AGENT:DEFAULT_GROUP:ai/*` 的读和写。普通应用不接收该 A2A 凭据，RAG 使用 `NACOS_CLIENT_USERNAME/PASSWORD`。开发 Nacos 嵌入式数据挂载 `nacos-data`，容器重建不丢配置、账号和 AgentCard。

**根因**：`NACOS_AUTH_ENABLE=false` 只关闭 Nacos 普通客户端鉴权，不会关闭默认启用的 Admin API/控制台鉴权；Card 读与写也分别需要 namespace 权限。把 A2A 账号塞进共享应用环境会扩大凭据可见范围，而把它用于配置导入又缺少配置资源授权。嵌入式 Derby 位于容器数据目录，未挂卷时重建容器会丢失配置与注册状态。

**代码位置**：`docker-compose.yml` 的 `config-init`、`x-a2a-agent-environment` 与 `nacos-data`；`scripts/deploy/init-nacos-a2a-auth.py`、`publish-nacos.py`、`retire-nacos-configs.py`；RAG Nacos 客户端绑定。回归见部署脚本测试与 `NacosRagTemplateTest`。

**关联**：LR-28、LR-170；KI-234；change `consolidate-platform-operations` 任务 3.3、4.3。

## LR-172 复盘诊断修订读取复用来源与门店校验

**结论**：诊断版本入口先执行复盘详情的可信门店、读取权限及来源时效校验，待复核或缺失修订时失败关闭；返回的事项版本与诊断修订仅用于后续乐观并发校验，不保证来源之后不变。

**根因**：诊断修订是计划写入前置条件，但仅查询数据库最大修订会绕过来源撤回约束，且客户端获取版本后仍可能发生并发变更。

**代码位置**：`ReviewApplicationService.diagnosisVersion`、`ReviewController.diagnosisVersion`、`ReviewApplicationService.writePlan`。

**关联**：LR-160、LR-163、LR-167；KI-237。

## LR-173 Compose 应用镜像以源码提交 SHA 标识并从宿主机打包

**结论**：Java 业务容器统一使用 `bk-anent-services:${APP_VERSION}`，`APP_VERSION` 是应用源码提交 SHA；镜像以 `SERVICE_ARTIFACT` 选择要运行的服务 JAR。Compose 只从宿主 Maven `target/` 复制已打包工件，不在 Docker Desktop/WSL 内启动 Maven。MySQL MCP 代码使用独立镜像仓库，但共用同一源码版本号。

**根因**：`dev`、`minimal` 等可变标签不能证明运行容器所含源码；重复在容器内 Maven 构建会增加 Docker Desktop/WSL 资源压力。统一 SHA 标签可直接对照构建源码，宿主机 package 再制作运行镜像则避免该多 JVM 构建路径。

**代码位置**：`docker-compose.yml`、`Dockerfile.prebuilt`、`mysql-mcp/Dockerfile`、`.env.example`、`scripts/deploy/start.sh`。

**关联**：KI-124、KI-238。

## LR-174 媒体图片提供方由显式集成模式互斥选择

**结论**：`media.integration.mode=local` 只注册模拟图片提供方，`real` 只注册硅基流动 Kolors 提供方；消费任务时必须恰有一个 `MediaImageGenerationClient`。

**根因**：两个实现服务同一接口，单靠实现内部拒绝错误模式仍会让 Spring 注入点看到两个候选 Bean；将模式判定放在 Bean 注册阶段，同时保留本地模式不调用真实模型 API 的边界。

**代码位置**：`media-worker-service/client/MockStableDiffusionClient`、`SiliconFlowImageGenerationClient`；`nacos/media-worker-service.yaml`。

**关联**：KI-240。

## LR-175 Campaign 房源快照通过签名 RPC 传递用户授权上下文

**结论**：Marketing 获取真实房源快照时调用 Listing 的内部批量读取 RPC；请求同时绑定短时 Auth 签名的授权上下文与 freshness，以及 Marketing 服务身份对完整请求体的签名。Listing 验证调用方 ACL、请求摘要、上下文受众/时效、房源读取操作和经纪人范围，并在读取前后复核范围；Marketing 不向 Listing 转发用户 Bearer。

**根因**：Campaign 准备依赖房源事实，但普通 HTTP 转发 Bearer 会让跨域验证依赖用户令牌复用，旧服务签名只证明调用方而不能证明用户仍有当前房源权限。双重签名把用户授权事实和服务调用身份分别绑定到同一 RPC 请求，同时保留 Listing 作为房源范围的最终判定者。

**代码位置**：`CampaignListingSnapshotClient`、`RagContextAuthorizedListingBusinessBatchReadRequest`、`RagCanonicalHash`、`ListingRagIdentity.verifyAuthorizedBusinessSourceContext`、`ListingBusinessSourceService.batchRead`；迁移 `20261103_marketing_campaign_authorization.sql`。

**关联**：LR-131、LR-160；KI-196；change `unify-versioned-permission-context` task 7.6、10.3。

## LR-176 内部房源真源的三种版本不可互换，元价格唯一写入口维护万元投影

**结论**：房源业务真源为内部 `listing_info`。业务快照 contentHash（v1 兼容，含 sourceSystem/dataMode/datasetId/facts 的规范化 SHA-256）、RAG 索引 revision（按房源递增整数 + 墓碑）与行级乐观锁 `version`（并发控制）三者语义不同，任何一处不得改名、复用或互相替代。`asking_price_yuan`（CNY 元）是唯一业务写入主值；旧 `total_price`（万元）仅作兼容投影，由统一领域命令在同一事务换算维护，无法无损表达（除不尽万元精度）时兼容期明确拒绝，不静默四舍五入。

**根因**：v1 快照 hash 输入包含来源名与数据模式，直接因"内部化"改名会把所有既有报告、Studio 工件与营销计划的版本引用静默作废；RAG revision 承担索引对账与墓碑恢复，与业务 hash 混用会破坏 KI-56 的补偿语义；双价格字段若无唯一写入口，任一入口直写都会产生万倍漂移（LR-54 已确认旧单位为万元）。黄金样本测试固定 hash 值防止重构静默改变版本算法。

**代码位置**：`ListingSnapshotFactory`、`ListingRagOutbox`、`LegacyLocalListingSourceAdapter`、`ListingManagementServiceImpl`、`ListingV1CompatibilityGoldenSampleTest`；迁移 `20261105_listing_internal_business.sql`、`20261105_listing_internal_backfill.sql`。

**关联**：LR-54、LR-149、LR-175；KI-56、KI-247、KI-248；change `implement-internal-listing-business` 决策 2/3/5。

## LR-177 买方咨询跨服务验证的本地规范哈希与受众双收

**结论**：Listing→Customer 卖方档案验证与 Customer→Listing 咨询房源验证两条 RPC 链路的请求摘要由 `CustomerVerifyContractHash` 在 customer 侧按固定编码（域分隔 + 长度前缀 + 类型标记，覆盖契约版本、内层请求、签名上下文哈希、签名新鲜度哈希）计算，不改动 common 的 `RagCanonicalHash`；Customer 侧验签接受的 Auth 上下文受众为可信调用方服务名（listing-master-service）或 agent-service 二者之一；非业务管理员缺少 BROKER 映射时档案验证返回 NOT_ACCESSIBLE 而非在验签阶段抛 PERMISSION_DENIED。咨询创建在事务内同步验证并落 CONFIRMED，事务提交后由 `recheckAfterCreate` 复查，版本变化或不可访问置 NEEDS_RECHECK，补偿任务 `recheckInquiries` 对 NEEDS_RECHECK 逐条重验：仍 ACCESSIBLE 且版本一致 → CONFIRMED，版本变化 → 更新版本并保持 NEEDS_RECHECK，NOT_ACCESSIBLE → REJECTED。

**根因**：common 尚未登记两个新验证请求类型，`RagCanonicalHash.requestHash` 对其直接拒绝，而本变更禁止修改 common，因此摘要编码必须在两侧独立实现且保持一致（见 KI-249）；跨服务转发的上下文既可能来自网关入口绑定（受众为调用方服务）也可能来自 A2A 运行（受众为 agent-service），只收其一会切断另一条合法链路，与 listing 侧 `verifyAuthorizedBusinessSourceContext` 的双收模式保持一致；BROKER 映射缺失属于"档案与当前操作人范围不匹配"，按决策 7 端到端仍是拒绝登记，但任务 4.2 契约把边界结果定义为 NOT_ACCESSIBLE，避免把可正常返回的业务不可达当成验签失败。NEEDS_RECHECK 是补偿状态而非业务跟进状态：创建路径失败关闭不产生该状态，只有提交后复查发现漂移才标记，防止跨服务校验与本地提交之间的状态变化窗口被谎报为已确认。

**代码位置**：`customer-service/rpc/CustomerVerifyContractHash`、`CustomerRpcIdentity`、`CustomerProfileVerifyRpcServiceImpl`；`customer-service/service/ListingInquiryVerifyClient`、`CustomerInquiryCommandReceiptStore`、`impl/CustomerListingInquiryServiceImpl`；迁移 `20261105_customer_listing_inquiry.sql`、`20261105_customer_inquiry_authorization.sql`。

**关联**：LR-175、LR-176；KI-249；change `implement-internal-listing-business` 决策 2/4/7、任务 4.2–4.4。

## LR-178 房源登记业主验证失败关闭、幂等回执与手动版本条件写

**结论**：新登记必须先经 `CustomerProfileVerifyRpcService` 受权验证业主档案（仅 VERIFIED 继续），验证顺序在幂等回执检查之前，同键重试也会重新验证当前授权；登记命令按 `(actor_user_id, operation, request_id)` 写 `listing_command_receipt` 回执，requestHash 为请求确定性 JSON 的 SHA-256，同键同内容重试按回执返回原房源、不同内容拒绝，并发插入主键冲突整体回滚后重放。所有影响可见事实的写入（调价、状态、业主关联）用手动版本条件写（`UPDATE ... SET version=version+1 WHERE id=? AND version=?`，影响 0 行即冲突回滚），不使用未确认拦截器配置的 MyBatis Plus `@Version`；价格/状态历史为追加型（无 update/delete），与主表更新、RAG outbox 同事务；`asking_price_yuan`（元）为唯一写入口，`total_price`（万元）仅作兼容投影同事务换算，除不尽时兼容期拒绝。listing 侧咨询验证提供方与卖方档案验证调用方的请求摘要使用 `ListingVerifyContractHash`，与 customer 侧 `CustomerVerifyContractHash` 编码逐字节一致，入站上下文受众双收（可信调用方服务名或 agent-service）。

**根因**：跨服务校验与本地提交不构成分布式事务，校验后可能撤权，因此重试也重新验证且失败关闭不创建可用房源；回执唯一键串行化并发重试，业务插入与回执同事务保证异常回滚不留下成功回执；`@Version` 依赖 `OptimisticLockerInnerInterceptor` 而仓库未确认该配置，手动条件写不引入新配置面；MyBatis Plus 实体更新跳过 null 字段，解除业主关联（置 NULL）必须用 UpdateWrapper 显式 SET；common 的 `RagCanonicalHash` 未登记新契约类型（KI-249），两侧独立实现编码漂移会使跨服务验签必然失败，故 listing 侧以独立复刻编码加防漂移回归测试守住。

**代码位置**：`listing-master-service/service/impl/ListingManagementServiceImpl`、`service/ListingCommandReceiptService`、`customer/CustomerProfileVerifyClient`、`rpc/ListingInquiryVerifyRpcServiceImpl`、`rag/ListingVerifyContractHash`、`rag/ListingRagIdentity.verifyAuthorizedInquiryVerifyContext`、`mapper/ListingPriceRecordMapper`、`mapper/ListingStatusRecordMapper`；迁移 `20261105_listing_internal_business.sql`。

**关联**：LR-176、LR-177；KI-249；change `implement-internal-listing-business` 决策 1/3/4/7、任务 3.1–3.5。

## LR-179 平台经营数据库账号由受管迁移从运行密钥解锁

**结论**：平台经营应用与只读来源账号的密码只从 `.env` 注入 MySQL 服务容器；受管 runner 在对应 MySQL 会话开头把密码字节编码为十六进制 SQL 字面量，并设置为会话变量。迁移通过 MySQL `QUOTE()` 和 prepared `ALTER USER` 设置密码并解锁账号；迁移文件、清单、日志与版本库均不保存密码。空凭据时 runner 必须在任何迁移 SQL 执行前拒绝。

**根因**：平台经营 schema 迁移为最小权限预建了锁定账号和表级 grants，避免未配置密钥时出现可登录的空密码账号；当服务授权与 A2A 默认启用时，Spring 初始化需要该持久化账号，未在运行密钥配置后执行账号解锁会使服务启动失败关闭。动态 SQL 只能在同一 MySQL 会话持有受保护的密码变量，十六进制传递避免 shell 或 SQL 字符转义改变密码。

**代码位置**：`docker-compose.yml` MySQL `environment`、`scripts/deploy/run-init-manifest.sh::mysql_sql`、迁移 `20261105_platform_operations_runtime_credentials.sql`。

**关联**：LR-164、LR-169；KI-250。

## LR-179 咨询对比卡片为同源投影，关联单向引用且归属探测不泄露存在性

**结论**：对比卡片（cards/metricWinners/highlights）是报告来源快照的确定性投影——在服务读取边界（create/getOwned 返回）计算、从不写入存储，存量旧报告自动获得卡片视图；徽标与指标归属仅由既有确定性指标（含结论的面积最大）反查得出。咨询-报告关联由客户域存 reportId（消费方存引用，同收藏存 listingId 惯例），attach 时经签名 RPC 核验报告 owner=当前经纪人；报告缺失/非本人/格式非法统一返回 NOT_ACCESSIBLE（`findOwnedOrNull` 不抛），不泄露报告存在性。关联实体不继承 BaseEntity——表无 updated_at/deleted 列，@TableLogic 会生成非法 SQL。

**根因**：卡片若独立计算或生成时存储，会与 rows/metrics 漂移且旧报告需迁移；引用方向反向（报告存咨询 ID）会让房源域感知客户域并破坏归档边界；`findOwned` 的抛异常语义无法在 RPC 层统一 NOT_ACCESSIBLE（会区分不存在与无权）；MyBatis Plus 逻辑删除插件对无 deleted 列的表生成非法 SQL。跨服务验证的规范哈希两侧（Listing/Customer ContractHash 的 comparisonReportVerifyRequestHash）逐字节一致并以互验测试防漂移（KI-249 教训）。

**代码位置**：`ListingComparisonCardProjection`、`ListingComparisonService`（边界填充）、`ListingComparisonReportStore.findOwnedOrNull`、`CustomerInquiryComparisonEntity`、`ListingComparisonReportVerifyRpcServiceImpl`、`ListingComparisonReportVerifyClient`、两侧 `ContractHash.comparisonReportVerifyRequestHash`；迁移 `20261106_customer_inquiry_comparison.sql`（order 710）。

**关联**：LR-176、LR-177、LR-178；KI-249；change `add-consultation-comparison-cards` 决策 1/2/3。

## LR-180 Studio 能力发现与逐操作授权使用独立状态

**结论**：Studio `/capabilities` 的 `availability=AVAILABLE` 只表示 Agent Card 中发现了对应领域，不表示依赖健康或当前用户获准操作。普通业务项返回 `authorization.status=NOT_EVALUATED` 和 `checkMode=PER_OPERATION`，权限与资源范围由目标 API 在每次请求中校验；只有已检查 `auth.users.manage` 的管理员项可标记 `AUTHORIZED`。平台经营 Agent 的统一 `platform-operations` 域在 Studio 目录中拆成经营分析、门店复盘和知识运营三项；访谈是独立 `interviews` 项。`directOperations` 只列 Studio 已实现的直执业务动作，未接入时保持空，不从 Agent Card 推导。

**根因**：Agent Card 是服务能力声明，不能承载用户/门店的动态权限结论；平台经营各分支拥有独立操作码和资源范围，即使共享一个 Agent 服务也必须分项发现。把目录可发现等同于操作授权会让前端绕过目标接口的请求级权限检查。

**代码位置**：`agent-service/studio/StudioCapabilityService`、`StudioIdentity`、`nacos/agent-service.yaml`、`nacos/auth-service.yaml`；接口语义见 `docs/studio-v2-api.md`。

**关联**：LR-53；KI-114。

## LR-180 跨服务验证链 RPC 必须使用 fastjson2ctor 序列化

**结论**：携带 `AuthorizationContext`/`AuthzFreshness` 的跨服务验证 RPC（业主档案验证、咨询房源验证、对比报告归属验证、业务来源批量读取）的提供方与消费方必须显式配置 `serialization = "fastjson2ctor"`（`@DubboService` 注解 + `@DubboReference(parameters = {"serialization=fastjson2ctor"})`）。Dubbo 3.2 默认 fastjson2 在 STRICT 序列化安全模式下拒绝反序列化未列入白名单的类，提供方解码直接失败（`Fail to decode request, parameterTypes=null`），消费方只能看到 DEPENDENCY_UNAVAILABLE，且异常被吞无日志。

**根因**：默认 fastjson2 序列化写入类名标签，提供方反序列化时触发 Dubbo 序列化安全检查（STRICT 模式），新契约类不在允许清单即被拒绝；项目为此在 common 注册了自定义 `fastjson2ctor`（id 27，无类名标签、构造器/属性 JSON，见 KI-113 后续），Auth RPC 已用此模式，但新验证链遗漏了该配置。hessian2 同样受白名单约束，不能作为替代。

**代码位置**：`CustomerProfileVerifyRpcServiceImpl`、`ListingInquiryVerifyRpcServiceImpl`、`ListingComparisonReportVerifyRpcServiceImpl`、`ListingBusinessSourceRpcServiceImpl`（提供方注解）；`CustomerProfileVerifyClient`、`ListingInquiryVerifyClient`、`ListingComparisonReportVerifyClient`、`CampaignListingSnapshotClient`（消费方参数）；先例 `AuthAuthorizationRpcServiceImpl`、`Fastjson2ConstructorSerialization`。

**关联**：LR-177、LR-179；change `implement-internal-listing-business` 6.5 端到端验收、`add-consultation-comparison-cards`；提交 `0af714bc`。

## LR-181 房源域 MCP 通道只读且与 A2A/REST 共用服务层

**结论**：listing-master-service 的 MCP 端点（`/mcp`，STREAMABLE）只暴露 6 个只读/计算工具（摘要搜索、按 ID 摘要、详情、版本化来源搜索、对比创建、报告读取），与 A2A（listing-agent）和 REST 调用同一服务层；房源写操作（登记、维护、状态、素材、业主、OCR、核验）不得进入 MCP——MCP 调用方是 agent-service 代理用户，写操作必须走经纪人身份的 REST + 网关签名上下文。公开工具（两个摘要工具）不做方法内操作码校验，由服务器 `public-tools` 白名单门控（interview 先例）；受限工具在方法内 `VerifiedDomainAuthorization.requireOperation` 作为纵深防御（该方法在 MCP 上下文自动走 `McpAuthorizationScope`）。工具 Bean 以 `@ConditionalOnProperty(mcp.authorization.server.enabled)` 门控，开关默认关闭。

**根因**：MCP 的调用方是 agent-service（代理用户），没有经纪人归属；若暴露写操作会绕过"经纪人身份 + 资源归属"模型（LR-176/177 系列）。公开工具若在方法内强制操作码，则与过滤器 public-tools 白名单语义冲突（白名单的意义就是免操作码放行）。工具与 A2A 的 ListingTools 分离但共用服务层，避免两通道行为漂移（marketing/media 先例）。

**代码位置**：`ListingMcpTools`、`ListingMcpConfiguration`、`listing-master-service/src/main/resources/application.yml`（mcp.authorization.server 段）、`nacos/listing-master-service.yaml`（spring.ai.mcp.server + mcp.authorization）、`nacos/agent-service.yaml`（listing-mcp-server 连接）；先例 `InterviewMcpConfiguration`、`MarketingMcpTools`、`McpAuthorizationScope`。

**关联**：LR-176、LR-177、LR-180；change `add-listing-mcp-endpoint`；提交见该变更。

## LR-182 组织成员初始记录不推导门店授权范围

**结论**：组织成员写入或结束必须持有用户管理权限，在授权写锁内记录主归属、递增该用户权限版本并写 outbox 和审计。只有有效的主归属指向 ACTIVE STORE 且该组织节点有显式唯一 `store_business_id` 时，Auth 才把 STORE 放入签名身份；部门、次要成员和未映射门店不产生 STORE。与目标门店一致的旧 STORE 身份在未来成员生效前继续有效，在 START/END 边界与成员版本/outbox 同事务移除；提前结束未来成员不得提前撤销旧 STORE。冲突映射拒绝变更。

**根因**：组织节点 ID 和业务 storeId 分属不同事实，不能凭数字、部门或角色推导。未来有效期也不能提前改变现行授权；在边界时才用一次用户版本更新、outbox 与显式组织映射切换签名 STORE。旧映射仅在用户、门店和映射三者相符时作为过渡来源。

**代码位置**：`auth-service/authorization/OrganizationManagementService`、`OrganizationManagementController`、`AuthorizationRepository.processUserMembershipBoundaries`、`AuthorizationGrantBoundaryScheduler`；迁移 `20261110_auth_organization.sql`、`20261111_auth_membership_boundaries.sql`。

**关联**：LR-145/146；KI-204；change `unify-user-organization-and-role-authorization` 任务 3.2/3.6。开发栈成员边界与失效通知仍待本变更集中验收。

## LR-183 退役旧入口后保留营销房源效果能力

**结论**：房源比较只由 Listing 的版本化入口提供。按房源查询推广效果使用 `/marketing/campaigns/listings/{listingId}/effects`，在数据库中同时限定当前可信 actor 的计划 owner 和房源 ID，并检查效果读取操作。Studio 客户端迁移前保留 `/promotions/**`；旧效果读入口复用相同查询。该查询读取已保存的历史 Campaign 效果，不代表受控发布投递账本已接入效果归因。

**根因**：旧路径属于已退役服务的 wire 契约，但房源效果查询仍是现行营销能力。不能因删除入口而删掉业务能力，也不能按房源先读取所有用户的数据再逐条过滤；历史发布 ID 与 campaign attempt ID 是不同身份，保留映射数据不表示可直接互换。

**代码位置**：`CampaignController`、`CampaignLifecycleService.effectsForListing`、`CampaignJdbcRepository.findEffectsByOwnerAndListingId`、`nacos/gateway.yaml`；旧迁移和账本保留。

**关联**：LR-161；KI-196、KI-236、KI-254。旧接口消费者及目标环境 Nacos 发布仍需另行核验。

## LR-184 管理员权限迁移先准备角色但不绑定用户

**结论**：旧 `businessAdmin` 仍独立生效期间，迁移只准备不可一般分配且不绑定用户的 `PLATFORM_ADMIN` 角色及当前受限权限，并做影子对账；完成管理员角色/旧标记授予撤销联动、最后管理员保护及下游消费改造后，才能绑定用户并切换角色授权。

**根因**：若提前把全权限角色赋给旧管理员，旧接口随后撤销 `businessAdmin` 时，现有角色授权计算仍会从该角色取得全部权限，撤销操作表面成功但权限残留。仅准备无用户关联的角色不会改变任何用户权限；影子比较避免在保护未完成前扩大实际授权。

**代码位置**：`sql/migrations/20261111_prepare_management_role.sql`、`docker/mysql/checks/auth-prepared-management-role.sql`、`EffectivePermissionService.roleProjection`、`scripts/acceptance/audit-auth-admin-roles.py`。

**关联**：LR-145/182；change `unify-user-organization-and-role-authorization` 任务 2.3/3.4/3.5。新权限目录项仍须显式授予；角色分类只作元数据，旧特权尚未退役。

## LR-185 平台用户负责人优先于兼容经纪人身份

**结论**：Customer、Listing、Marketing 私有记录的新负责人只从已验签 actor 写入 `owner_user_id`。有非空负责人时，只比较 actor userId；仅历史负责人为空的记录才允许受信 BROKER 映射兼容。本人列表采用 `(owner_user_id=actor) OR (owner_user_id IS NULL AND broker_id=trustedBroker)`；全量能力仍检查精确 `.all` 操作。委托/收藏和 employee/payee 等字段按其独立业务关系处理，不批量替换成用户 ID。

**根因**：brokerId 是经纪人业务主体，不能保证与 Auth userId 永久一一对应；如果明确负责人行仍因 broker 数值相同而命中旧范围，会让旧映射越过用户归属。历史数据没有唯一证据时，保持 NULL、隔离并进入人工账本，不从近期编辑者或模型参数猜测。

**代码位置**：`common/authz/AuthzRequestScope.requireUserOrLegacyBrokerOwnership`、`common-a2a/VerifiedDomainAuthorization`；Customer、Listing、Marketing 的实体、查询和写入服务；`20261111_customer_user_owner.sql`、`20261111_listing_user_owner.sql`、`20261111_marketing_user_owner.sql`；`scripts/migrations/apply-user-owner-ledger.sql`。

**关联**：LR-145/146/147；KI-243；change `unify-user-organization-and-role-authorization` 任务 4.1–4.5。2026-11-13 开发库按项目负责人对 `broker_id=1` 这批数据的确认，将3条客户档案、1条咨询及3条房源经账本回填给 Auth userId=1；证据同时引用 Auth 的唯一 BROKER 映射审计。该批次已完成运行库对账，不能推广到 Marketing、其他 brokerId 或没有负责人确认的数据。

## LR-186 定时通知使用窄范围服务证明并幂等投递

**结论**：Customer 委托提醒以客户档案持久化的 `owner_user_id` 作为收件人；负责人为空的历史行跳过。发送经 Dubbo 携带由 Customer 服务身份签署的短期 permit，覆盖精确 `customer-service`、`notification.message.send.entrust-reminder` 操作、收件 userId、固定场景、标题/正文 hash、幂等键和硬过期。Notification 本地验签，只允许登记的 Customer 公钥，并按唯一幂等键保存站内消息。该内部服务能力不使用 LLM 参数或用户 bearer，也不对每条提醒访问 Auth。

**根因**：brokerId 与 recipientUserId 是不同主体，后台定时任务没有交互式 Auth 请求上下文。直接开放旧无证明 RPC 会让任何 Dubbo 调用方任意指定收件人；重复定时发送还需要稳定幂等标识。服务签名只授权这一种固定提醒，不扩大用户操作或 Notification 的其他写入口。

**代码位置**：`common/rpc/AuthorizedNotificationPermit*`、`CustomerNotificationPermitClient`、`CustomerReminderServiceImpl`、`AuthorizedNotificationPermitVerifier`、`NotificationRpcServiceImpl`、`NotificationManagementServiceImpl`；配置 `nacos/customer-service.yaml`、`nacos/notification-service.yaml` 和 Compose reminder 开关；迁移 `20261111_notification_reminder_idempotency.sql`。

**关联**：LR-150；KI-206；change `unify-user-organization-and-role-authorization` 任务 4.4。默认关闭，密钥、Nacos、迁移和重复投递仍需运行验收；Contract reminder 的权威收件映射尚未实现。

## LR-187 全量业务读取不等于平台管理员身份

**结论**：`listing.read.all` 只代表房源域全量读取范围，不能投影为 `businessAdmin=true` 或 `BUSINESS_ADMIN` 角色。Authz/MCP签名操作列表桥接到 RAG principal 时，兼容管理员标记只能依据 Auth 签名的 `auth.users.manage` 管理权限；本地不合成角色名。可选 HTTP 房源源在 own 范围除传入 actor/owner/broker 外，还必须回传负责人证据，Listing 本地再次校验；仅 owner 为空且 broker 与可信 Auth 映射相符时允许兼容读取。

**根因**：域内 all 权限可独立授给非平台管理员；把它映射成全局管理员字段会污染 RAG principal 的兼容语义，并可能被其他消费方误作管理身份。远程 provider 忽略过滤头也不能因此跨用户返回私有数据。

**代码位置**：`ListingManagementServiceImpl.mcpReader`、`ListingRagIdentity.verifyAuthorizedOperationContext`、`HttpListingSourceAdapter`、`ListingSourceAdapterTest`、`docs/internal-listing-business-api.md`。

**关联**：LR-145/185；change `unify-user-organization-and-role-authorization` 任务 3.4/4.3。尚未运行本轮测试。

## LR-188 门店映射变更必须保留未迁移旧身份的授权边界

**结论**：已映射门店若仍有 `auth_user_store_identity` 用户引用，不得直接更换或清除 `store_business_id`。先完成旧身份与 Auth primary 成员关系的逐用户核验/迁移，再修改映射；primary 成员变化仍按锁内更新用户授权版本和 outbox。Future membership 开始前保留其旧映射，只有实际生效后才切换为组织派生范围。

**根因**：签名 snapshot 在过渡期仍可能从旧 store identity 读取范围。若只更新组织映射而不处理旧行，旧 scope 会在组织来源删除后继续有效，导致维护人员误以为已撤权。

**代码位置**：`OrganizationManagementService.setStoreBusinessId`、`AuthorizationRepository.readFacts`、`OrganizationManagementControllerTest`、`20261110_auth_organization.sql`。

**关联**：LR-182；KI-252；change `unify-user-organization-and-role-authorization` 任务 2.4/3.6。

## LR-189 Auth 管理入口要求管理员身份与精确权限双重成立

**结论**：版本化授权下，Auth 账号管理、组织维护、角色目录与授予、业务身份维护等管理入口同时要求 Auth 快照派生的管理员身份和该入口对应的精确权限码。管理权限码本身不等价于管理员身份；普通角色即使因错误配置获得 `auth.users.manage` 或 `auth.roles.manage`，也不能读取管理数据或自授管理员角色。旧授权模式继续按既有 `ADMIN` 角色门控。

**根因**：若只检查权限码，任何能修改角色目录或用户角色授予的普通调用者都可能给自己加上管理员权限，形成闭环提权。管理员身份是独立、受控的角色链投影，精确权限码进一步限制入口能力，两者必须来自 Auth 权威快照。

**代码位置**：`AuthController.requireAdmin`、`AuthAccountMutationService.requireAdmin`、`RoleAuthorizationManagementService.authenticate`、`OrganizationManagementService.authenticate` 及其权限回归测试。

**关联**：LR-145/184；KI-264；change `unify-user-organization-and-role-authorization` 任务 3.4/3.5。

## LR-190 A2A 基础能力使用显式能力登记与签名操作

**结论**：Agent 的 A2A capability 只有列入 `AGENT_AUTHORIZATION_BASELINE_CAPABILITIES` 才能使用基础能力；已知 `a2a:listing-agent` 与 `a2a:platform-operations-agent` 分别绑定签名操作 `listing.read` 与 `agent.chat.use`。这些操作只存在于 Auth 签名上下文，不进入角色权限授予；平台经营 Agent 的具体受限动作仍要求精确权限。Agent 和下游以请求签名本地校验 actor、audience、run/session、body、nonce 与 owner，不因 Graph 内多次子 Agent 调用逐次访问 Auth。

**根因**：能力入口需要稳定的签名操作来绑定请求，但通用只读操作不应因此变成角色权限码。将退役的 `listing.read` 当作角色授权会被 Auth 正确拒绝；将所有 A2A 入口默认放行又会扩大工具能力。精确能力登记与固定操作映射同时保留基础操作与受限拦截点边界。

**代码位置**：`AgentAuthorizationProperties.operationForCapability`、`OfficialA2aAgentClient.authenticate`、`AuthzOperationPolicy`、`BeaconA2aHttpClient`、`A2aAuthorizationVerifier`、`nacos/agent-service.yaml`。

**关联**：LR-145/187；KI-266；change `unify-user-organization-and-role-authorization` 任务 5.4。

## LR-191 Memory V2 授权上下文统一使用 constructor 序列化

**结论**：Agent 到 Memory V2 的 Dubbo 引用显式固定 `fastjson2ctor`，Memory V2 provider 也显式发布该 serialization 与 `preferSerialization`。Dubbo 客户端按 provider 公布的优先序选择 wire codec；只设 provider 的协议 serializer 不会覆盖默认 preferred serializer。Memory V2 proof 携带 Authz context，其权限集合是嵌套列表；内建 `fastjson2` 的 JSONB `TYPED_ANY` 反序列化会在真实 RPC 中失败。constructor 序列化信封保留 `MemoryException` 的已知 code/field，不携带异常类名或 provider 文本。

**代码位置**：`MemoryV2RpcServiceImpl`、`MemoryArchiveProviderTest`、`Fastjson2ConstructorSerialization`、`Fastjson2ConstructorSerializationTest`、`agent-service/memory/SupervisorMemoryConfiguration`、`common/memory/MemoryV2ConsumerConfiguration`、`agent-service/src/main/resources/application.yml`、`nacos/agent-service.yaml`。

**关联**：LR-145/180；KI-267；change `unify-user-organization-and-role-authorization` 任务 5.4。2026-11-12 已在开发容器确认 Memory provider 发布 `prefer.serialization=fastjson2ctor`，并通过首次 Graph session 初始化及两次 Listing 子 Agent 的实际调用。

## LR-192 Memory ArchiveStore 不使用字段未初始化的 Repository 代理

**结论**：`MemoryArchiveStore` 以 Spring `@Component` 注册。Memory 服务中的领域服务共享并直接使用其 `JdbcTemplate`；`@Repository` 会触发异常翻译代理，领域服务调用的方法会委托到目标对象，但直接读取代理自身的 `jdbc` 字段为空。`JdbcTemplate` 已自行翻译 JDBC 异常，因此不需要 `@Repository` 的代理语义。

**根因**：Spring 的类代理分别保存代理实例和目标实例的字段；直接字段访问不会经过代理拦截。测试中手工构造 Store 没有代理，因而不能发现只在运行容器出现的 NPE。

**代码位置**：`MemoryArchiveStore`、`MemoryArchiveProviderTest`、`MemoryArchiveService` 与其他共享 Store 的 Memory 服务。

**关联**：KI-267；change `unify-user-organization-and-role-authorization` 任务 5.4。2026-11-12 修复后 Memory 定向测试和真实 Graph API 均通过。后续新增 Store 注入测试需同时验证代理形态和共享 JDBC 可用性。

## LR-193 营销平台版本的经纪人身份来自新版本负责人

**结论**：营销平台版本创建时，`owner_user_id` 保存已认证的创建用户；若其授权上下文含 BROKER 映射，`owner_broker_id` 保存该映射，否则为空。全量操作权限不构成原内容经纪人身份。

**根因**：全量权限允许操作他人内容，原内容的 broker 可能属于另一个用户；将其复制给新版本的当前用户会让负责人和经纪人字段指向不同的人。

**代码位置**：`MarketingAssetServiceImpl.createPlatformVariant`、`VerifiedDomainAuthorization.brokerIdentityOrNull`。

**关联**：KI-269；change `unify-business-ucid-ownership` 任务 2.4。5 项归属回归通过；开发镜像已更新，营销内容查询通过；该环境暂无历史内容可回填。

## LR-194 跟进继承客户 UCID 归属，作者记录当前业务身份

**结论**：新增跟进先按客户非空 owner UCID 验证本人范围（历史无 owner 才按受信 broker 兼容），然后记录实际操作人的 UCID 和当前签名 BROKER。客户旧 broker 不再作为已通过 UCID 校验后的第二个本人条件。

**根因**：经纪人业务映射可变化；稳定用户 UCID 已证明归属时，重复比较历史业务编号会把同一用户拒绝。客户和跟进作者是不同语义的记录，不能为匹配当前编号而修改客户历史字段。

**代码位置**：`CustomerManagementServiceImpl.addFollowRecord`、`CustomerVersionedAuthorizationTest`。

**关联**：LR-185；KI-270；change `unify-business-ucid-ownership` 任务 2.2。

## LR-195 业务归属回退必须保留可信 UCID

**结论**：业务切换回退使用已验证仍以非空 owner UCID 优先的服务版本或兼容模式，并保留负责人数据和账本；不能通过清空负责人来恢复以 BROKER 为权威的旧行为。经纪人和门店的独立业务编号以及仍需使用的可信映射继续保留。

**根因**：用户与业务经纪人映射会随时间变化，即使回填账本和业务记录未变，清空已确认 owner 后的兼容读取也可能把资源交给新映射用户。映射此刻一致也不足以保证后续或已有签名上下文的一致性。

**代码位置**：`scripts/migrations/rollback-user-owner-ledger.sql`、`AuthzRequestScope.requireUserOrLegacyBrokerOwnership`、`VerifiedDomainAuthorization.requireUserOrLegacyBrokerOwnership`。

**关联**：LR-185；KI-272；change `unify-user-organization-and-role-authorization` 任务 4.5。当前对账脚本只读，服务版本切换及回退演练仍待逐域验证。

## LR-196 房源管理查看与下游选用各有状态条件

**结论**：未删除的非在售房源可在房源管理入口由记录负责人、受信旧经纪人归属或持有 `listing.read.all` 的 Auth 平台管理员查看。普通账号的 `listing.read.all` 扩大在售房源范围，对其他负责人的非在售房源仍不放行。内部房源摘要、检索、业务来源及新营销草稿只允许选用 `ON_SALE` 房源。

**根因**：录入人需要查看待上架记录并补齐资料。管理端的查看权限也不应让待上架、下架或已成交记录进入匹配、对比和新营销草稿。检索兼容原有签名范围编码，在召回时过滤 `active`，并以房源当前状态复核输出。

**代码位置**：`ListingController`、`ListingManagementServiceImpl`、`ListingDomainServiceImpl`、`LegacyLocalListingSourceAdapter`、`ListingRagIdentity`、`RagAccessControl`、`MarketingAssetServiceImpl`、`MarketingListingReadClient`。

**关联**：LR-176、LR-185、LR-187；KI-290。

## LR-197 上架申请审核、草稿自审与发布确认各自绑定业务版本

**2026-12-14 后续口径**：申请时素材授权检查和失权处置改按 LR-454；缺历史下架快照时的重新上架改按 LR-455。下述实现及其他版本绑定约束仍保留历史边界。

**结论**：首次上架与每次重新上架都由授权管理员审核本次申请的资料真实性，审核决定绑定申请编号及送审资料版本。负责经纪人按现有权限直接校正在售房源中业主关联以外的业务资料，保存变更历史并继续在售。业主变更独立办理。营销发起人审核已存的草稿版本，确认前按房源域的现时状态与价格复查，确认后发布使用冻结的内容和素材。对外发布有独立的计划确认，Supervisor 处理受监督任务的统一暂停、授权与续接。

**根因**：房源资料真实性、营销表述和渠道发布分别是三种业务决定。将它们绑定到具体版本，能保留调价后的知情选择，避免重启、串域或登录恢复导致未经确认的发布。

**设计位置**：[房源与营销工作流设计](../openspec/changes/align-listing-marketing-workflows/design.md)。已确认规则，代码变更待实施。

**上架申请受理（2026-11-30）**：[ListingApplicationService](../listing-master-service/src/main/java/com/bkanent/listing/service/ListingApplicationService.java)在负责人鉴权后读取准备事实，锁外以专用 v2 请求向 Customer 验证实际草稿业主，普通 HTTP 不伪造 run/session，也不放开 v1。精确重放只在当前仍有房源提交权限时返回原受理回执；新操作取得房源锁后重读版本、周期、归属和事实，确认核验凭证未到期，才写不可变待审申请。数据库唯一约束同步保护提交人/请求与每房待审占用。受理不等于批准，不写上架状态流水或索引；Customer 核验是该时点的事实，不是跨库锁或永久授权。

**管理员审核（2026-12-01）**：审核要求可信签名管理员、`listing.application.review` 和服务端逐房配置的当前负责人绑定。Auth 签名的 STORE 是人员身份，房源没有可核实的对应门店，故本切片默认空范围，不能由同店或 `.all` 推导权限。锁内复比提交版本、归属、六项事实与下架周期。批准决定、上架流水及索引 outbox 同事务，退回保留理由并释放待审申请占用。历史待审记录缺冻结归属时，须退回后重提。审核 GET 返回不可变决定，原受理重放仍为 `PENDING`。实现见 [ListingApplicationService](../listing-master-service/src/main/java/com/bkanent/listing/service/ListingApplicationService.java) 与 [审核契约](contracts/listing-customer-frontend-draft.md#管理员审核与执行上架)。

**Supervisor 发布确认切片（2026-12-04）**：[显式发布命令](../agent-service/src/main/java/com/bkanent/agent/controller/SupervisedPublicationController.java)绑定操作者、其签名的部门、发布会话、精确操作及原请求；草稿人与部门发布人可以不同，获审修订和账号由 Marketing 按领域权限核验。Supervisor 持久化 Marketing 冻结的同一图文计划与每个等待，扫码检查只返回核对页而不执行。新点击必须匹配新待办、原确认人的当前权限和计划期限；断连仅按原命令键恢复，不生成新点击。旧预览及通用工具不作为发布入口。营销计划摘要另绑定账号版本与实际用权 ID；权利撤回或换版不静默替换冻结计划。实际渠道和部署联验仍待完成。

**职能部门渠道身份**：发布人归属来自 Auth 的有效、直属主 `DEPARTMENT`，独立于 STORE、房源和草稿所有人。账号由平台管理员登记，指定人员的精确账号权限与职能部门须同时满足；更换绑定版本使此前授权失效。图文用权必须绑定已审稿件、不可变图版、用途、账号及渠道，撤权留时点，不由图库共享推出。Auth 940 注册专项权限但不默认授予并提升签名修订；发布者和读者须在启用前全部支持新组织身份，不能混用旧版签发。真实渠道仍需可证的登录账号和已审图版来源；缺任一项拒绝。

**发布尝试与撤权反查（2026-12-04）**：[投递账本](../marketing-content-service/src/main/java/com/bkanent/marketing/campaign/DepartmentPublicationDeliveryLedger.java)先提交与原人点击相连的一次性领取、版本和逐图许可，再进入执行。执行路径受账号和确切用权锁保护；调用超时、进程在回写前中断或领取到期，均不能用该次请求重新发送。回执可在确认过期后按原命令及当前权限取回。测试替身可产生确定或未知结果，不作为生产发帖事实。[撤权反查](../marketing-content-service/src/main/java/com/bkanent/marketing/campaign/PublicationRightsReviewLedger.java)按发布记录中的实际发布人和逐图事实追踪；后续独立许可若失效同样可以定位原使用，但单次撤回事件及当前覆盖查询不等于完整连续失权时钟。不触发真实通知或自动下架。

**最小发布与核对（2026-12-04）**：部门账号和固定 MCP 端点须分别匹配绑定键与稳定账号 ID。生产适配显式配置才启用：营销从已审修订读取逐图冻结的带标字节及摘要，并从素材库的当前发布指针复核仍为原版本；暂存校验过的字节，不接受业务请求提供 URL 或路径。二维码只在同一营销服务实例短期保留，读取还要匹配原发布人、当前账号授权和当前等待。人工结论单独追加，不修改原渠道结果；在原计划仍有效且用权、素材、账号全通过时，另一条明确人工命令才追加单目标重发。签名 A2A 联验使用替身，不冒充已配置可信素材源或实际发帖。

**关联**：LR-196、KI-276、KI-283、KI-289、KI-290 至 KI-293、KI-329 至 KI-331。

**5.2 切换与冷读（隔离证据，非目标验收）**：[切换验收清单](acceptance/listing-marketing-cutover.md)要求升级可恢复的历史库、冷重启、回退和重新启用后读回同一记录；不降级 SQL、不重发原回执。[真实旧库升级 CI](https://github.com/crj-tik/BkAnentProject/actions/runs/48263235236)在合成旧库上验证 24 项增量、115 条历史迁移台账和重启后原草稿读回；[隔离应用包回退 CI](https://github.com/crj-tik/BkAnentProject/actions/runs/48288266804/job/148248627935)另核对 28 项增量及真实 Marketing 应用包切换。首版同案演习使用原生 MySQL 8.4.11、实际 Gateway/Auth 和隔离 RocketMQ；以原稿版本、回执、消息键、位点和字节摘要核对冷读与回切，已确认入队、结果待核对和旧渠道已发是不同事实，不将旧页面的“成功”当成实际发帖。见 LR-355 及[同房源回切后恢复首版 MQ 投递](acceptance/listing-marketing-cutover.md#同房源回切后恢复首版-mq-投递)。

**局部只读兼容（KI-376、LR-364）**：历史 `decd957` Agent 即使关闭异步，任务与工作流的两个 `@PostConstruct` 仍分别尝试更新 `agent_async_task` 与 `agent_async_workflow`；旧启动在隔离 MySQL 的 SELECT-only 账号上被拒，不能把历史原二进制列为可用回退制品。隔离已验证的局部路径是：有双启动守卫的**候选** Agent 关闭异步，和旧 Marketing 分别以各自单库 SELECT 起服，关闭发布、调度和通知，配套 Gateway 读同一原运行、在售稿、成交稿，跨账号拒绝；回执与 Broker 仍按原账本核对。不为旧版补写权限，不将该组合等同整栈回退。

**仍待目标验证（5.2 保持未完成）**：尚无获批的目标试点入口、匹配 Auth/Gateway 签发与合成角色读权限、可恢复的旧库克隆、独占 MQ 主题、封签候选与明确可用的回退制品，以及停写、回退和恢复窗口。需在真实目标按[试点就绪判据](acceptance/listing-marketing-cutover.md#冷启动接流量前检查签名链)验证两合成账号经 Gateway 能完成授权读取，再测原记录和旧前端／Supervisor/Studio、完整停机回退和重新启用。不将隔离结果冒充目标部署；旧制品不能安全启动时停写并保留原数据。


## LR-198 下架时保留原房源，按当次下架资料核对再次上架申请

**结论**：在售房源下架后，经纪人在「已登记」继续维护同一房源。设计以最近一次下架时保存的业主档案关联和基础资料为比较依据。仅基础资料变化时提示前后值，业主关联变化时须先调整，本次不能发起申请。

**根因**：重新申请要能说明同一套房源下架后哪些资料被修改。可编辑草稿会变化，因此下架时的原值需要独立保存。业主身份由 `owner_customer_id` 表示；同名、经纪人 ID 或房源版本号本身都不足以证明业主关联一致。

**换绑规则**：实际更换业主时，由负责经纪人在原房源绑定新业主档案。房源编号和已有基础资料随原草稿保留。再次申请可以引用本次已办理的变更记录，下架快照继续保留下架时的业主。

**在售业主变更**：先下架，在原房源完成换绑后，由经纪人重新申请上架，经管理员审核通过后才恢复在售。直接关联操作同样校验下架状态，避免在售期间绕过该流程。

**下架权限**：负责经纪人和对该房源持有下架权限的授权管理员均可直接下架。保存实际操作人，房源仍归原负责经纪人。

**重新申请审核**：资料一致、仅基础资料变化、完成业主换绑的房源均按本次申请重新送管理员审核。比对与换绑完成后具备提交申请的条件，管理员通过该申请并执行上架后才恢复在售。

**设计位置**：[下架与重新申请流程](../openspec/changes/align-listing-marketing-workflows/dataflow.md)。该规则待实施。

**关联**：LR-196、LR-197、KI-294、KI-295。

**已实现的负责人下架切片（2026-11-30）**：[ListingDelistService](../listing-master-service/src/main/java/com/bkanent/listing/service/ListingDelistService.java) 将真实在售下架和仍可编辑的主档分开。精确重试先按当前归属重新授权，再返回同一流水 ID 及提交后的版本，不返回新周期的详情；旧的无版本状态请求不能旁路。没有可验证房源管理范围的非负责人拒绝下架。后续换绑及管理员正向范围另验。

**再次上架的只读预检（2026-11-30）**：`/listings/{id}/relist/precheck` 先验证签名操作及当前归属，再在一条查询中读取并重验归属、本版草稿和最近下架周期。历史缺失或矛盾不放行；只有基础资料变化仍展示前后值，业主变化/解绑不隐去其余差异。`UNCHANGED` 仅代表本地事实一致，不证明业主现时获准或审核完成；旧状态入口不能用这一结果或直接请求恢复在售。参见[HTTP 字段契约](contracts/listing-relist-precheck.schema.json)。

## LR-199 客源私有归属与匹配交付的业务边界

**结论**：新买方客户归录入经纪人，负责人及有相应权限和资源范围的授权管理员可查看。匹配以区域、预算上限和明确指定的房厅数量为硬条件，其他户型偏好及面积可放宽。完全符合软偏好的候选优先，放宽候选随后标注差异。返回候选及理由后本次任务完成。

**根因**：客户归属决定谁能使用该客户需求，候选房源本身可见不意味着客户资料对其他经纪人可见。以结构化匹配结果作为完成条件，可以准确区分零候选、需求未补齐和依赖执行失败。

**需求获取**：Agent 从客户档案及对话提取有依据的区域和预算，缺失或含义不清时经 Supervisor 补问。每次结果关联实际使用的结构化条件和证据。评分不能抵消任一硬条件。

**设计位置**：[客源归属与匹配设计](../openspec/changes/align-customer-matching-boundaries/design.md)。已确认的规则待实施。买方需求按角色负责人读取，业主姓名联系方式按房源关联读取与维护。

**关联**：LR-196、LR-197、LR-200、KI-296、KI-297、KI-298。

## LR-200 身份唯一性与联系手机号按用途建模

**结论**：正式人员以身份证确定唯一身份，重复命中定位原档、不重复建档。首次登记必须先补证的旧范围由 LR-214 修订：无证买方可临时核实登记及办理正式带看，签约核实证件。买方与业主联系电话均可重复，经纪人自身手机号必须唯一。

**根因**：共享联系电话可以对应不同自然人，因此客户联系号码无法单独承担身份标识职责。经纪人账号手机号的约束应落实在经纪人资料与账号入口，客户身份的去重使用受保护的证件标识。

**设计位置**：[客源身份与联系方式](../openspec/changes/align-customer-matching-boundaries/design.md)。同一档案支持买方、业主双角色，各经纪人的房源可以复用业主引用。重复登记不改变已有负责人和读取权限。

**关联**：LR-199、KI-299、KI-300。

## LR-201 同一人员档案承载多业务角色，房源分别归负责经纪人

**结论**：同一身份证对应一份人员档案，可同时拥有 `CUSTOMER` 和 `OWNER` 角色。不同经纪人的房源引用同一档案的业主角色，每套房源继续保存自己的负责人。原业主档案可由 B 新增买方角色，买方需求归 B。新增角色在原档案办理，重复新建受身份证唯一约束，已有买方角色不会因新增请求而转交。

**根因**：同一人可以同时买房与卖房，单值类型会使一类业务覆盖另一类。按经纪人复制业主档案也会破坏身份唯一性。角色成员关系、房源归属和角色资料访问分别校验，才能支持复用同一档案及买方资料的既定查看边界。

**共享资料权限**：关联房源的负责经纪人及授权管理员可查看、校正业主姓名和联系方式，保存变更历史。经纪人只取得自己负责的房源投影，买方需求、偏好及匹配结果另按买方角色负责人和管理员范围验证。

**设计位置**：[多角色与档案引用](../openspec/changes/align-customer-matching-boundaries/design.md)。拟复用 `customer_profile.id`，增加证件私有记录和带买方负责人的角色集合，保留旧类型字段的兼容读取。

**关联**：LR-199、LR-200、KI-300、KI-301、KI-302。

## LR-202 会话运行态在明确结束后合并为买方需求版本

**结论**：对话中的需求修正先保留为可恢复运行态。用户明确结束本轮沟通或点击结束会话后，最终需求确有变化时直接追加一份 Customer 业务需求版本，保存前后状态、来源、时间及实际操作者。最终恢复原状态时保留对话过程而不制造需求新版本。

**根因**：一次沟通可以比较多套预算和区域方案，逐轮修改主档会把探索过程变成多次业务变更。追加的完整需求版本及当前指针能保留已落档时间链，并使同一结束事件的重试、重开会话、并发更改有明确版本依据。

**设计位置**：[运行态与需求时间链](../openspec/changes/align-customer-matching-boundaries/design.md)。复用 Supervisor 结束事件及 Memory 归档，在 Customer 域保存需求版本与去重回执。需求版本与共享联系资料使用各自的版本。

**关联**：LR-64、LR-69、LR-76、LR-199、LR-203、KI-303。

## LR-203 客户业务历程可随负责人转交，个人会话与偏好按原范围读取

**结论**：买方负责人仅由授权管理员转交。新负责人可读取该客户的需求历程与匹配业务记录，完整私人会话和其他客户资料仍按原权限处理。匹配快照在会话历史展示，各 Agent 沿既有 Memory 路径恢复上下文，重开旧会话时同时展示当前档案与旧需求的差异。

**根因**：Memory 的个人偏好和私有工作集已有 owner、domain、agent 边界，客户业务负责人变更不能替代这些权限。需求版本和匹配记录以 Customer 真源表达，可按当前买方角色受权引用，并保留来源会话和原操作者。

**设计位置**：[会话历史与业务转交](../openspec/changes/align-customer-matching-boundaries/design.md)。旧会话的跨域工具续接还需实现 LR-65 已记录的持久 export/grant 交接。

**关联**：LR-40、LR-64、LR-65、LR-76、LR-77、LR-96、LR-97、LR-201、LR-202、KI-304。

## LR-204 推荐后选择两套，旧对比报告以原快照及简短提醒回看

**结论**：经纪人代客户按临时或建档需求筛选在售房源，先取得推荐顺序及理由，再选择两套不同且有权使用的房源生成对比。旧版保留原事实，打开时附一条必要变化提醒。明确重新生成使用当前合格来源；原房源已下架时保留旧版，提示无法重新生成，由用户另起对比。

**根因**：推荐表达的是当次需求下的选择依据，对比卡片表达已保存的房源事实。来源变更会影响新对比资格，但获准的历史报告仍应能按当时快照回看。报告归属及历史内容使用权与新生成时的在售资格需按用途检查。

**设计位置**：[推荐、选择与历史对比设计](../openspec/changes/align-recommendation-comparison-flow/design.md)。原通用 2–6 套入口兼容，新互动入口固定两套。报告实例按明确生成操作形成，并保留前版关联及去重回执，计算可复用现有缓存。

**关联**：LR-54、LR-99、LR-179、LR-196、LR-199、KI-289、KI-305、KI-306。

## LR-205 匹配与对比的完成不截断多轮带看及成交业务

**结论**：单次匹配交付候选与理由、单次对比交付报告后，该动作可以完成。2026-11-27 用户将系统整体范围延伸为后续带看登记、多轮带看情况记录以及成交衔接，不能再将匹配完成解释为整个系统的业务终点。

**根因**：任务操作结果与客户持续办理过程有不同的生命周期。用同一条结果覆盖后续每轮带看会丢失过程，用一直不完成的匹配任务承载全部成交过程也会混淆执行状态与业务事实。

**设计位置**：[带看、成交与经营复盘设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。正式带看绑定获准的正式买方或 LR-214 的经纪人核实临时买方，一次行程可看多套，逐套反馈，同一客户可多轮。实际签署合同、审核通过及交易完成是三个独立节点，保留各自事实和时间。按 LR-221，签约即计签约月套数和总价，审核通过才关闭新推荐/带看，交易成功完成才开放业主访谈。当前 `customer_follow_record` 的 `SHOWING` 类型可记录通用跟进，但不能用房源 `SOLD` 状态或 KPI 行代替成交办理记录，最终承载领域及边界仍在澄清。

**关联**：LR-199、LR-202、LR-204、KI-307。

## LR-206 经营排行榜可见性与明细范围独立，复盘结合多角色访谈

**结论**：经营明细由经纪人看本人、门店负责人看本门店、授权管理员看获授权范围。普通经纪人可以看同门店其他人的排行，但不能看他们的业务明细。经营诊断需结合业主、经纪人、门店负责人访谈，识别经纪人、门店及房客不匹配问题并总结好方法。业主本人参与，由经纪人发起并关联业主人员档案。复盘产出具体改进计划，门店负责人确认，每项有独立负责人和期限。

**根因**：排名投影只公布有限的比较结果，不能成为访问他人客户、带看、成交或访谈的授权凭据。访谈说明各方的体验、判断和情况，业务登记提供经营事实，两类来源需保留身份、版本和性质才能解释诊断与计划依据。

**设计位置**：[经营权限与访谈复盘设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。可信用户和门店映射沿用 Auth，排行榜查询及缓存执行同一范围。访谈已具备相关场景，当前缺少用于按业务对象和门店关联分析的稳定引用。计划复用现有修订、确认和反馈记录，新增逐项负责人及期限时保留原操作者语义。既有访谈源限制继续适用，业主参与入口及直接诊断来源契约待定。

**关联**：LR-116、LR-160、LR-163、LR-167、KI-273、KI-281、KI-282、KI-308、KI-309、KI-311。

## LR-207 签约登记互斥与房源在售资格分别控制

**结论**：同一房源仅允许一份有效签约登记占用。待管理员审核期间仍允许按原在售条件推荐、安排带看和生成营销草稿，只排斥其他买方的新签约登记。资料退回补正保留原买方占用，不记为买方放弃或直接归责买方；待审签约取消和释放只能由授权管理员处理。审核通过后关闭新推荐及新带看，对能判定尚未进行的预约按逐套取消并通知；正在进行的带看可继续，样板宣传草稿例外，见 LR-221。已确认成交作废保留记录、修正统计，房源回已登记，再次出售仍需新申请及审核。

**根因**：签约占用避免多买方登记竞争，在售资格控制下游选用，二者是不同业务维度。资料补正不是买方放弃，不能释放其占用或据此判断责任；经纪人自行取消会绕开管理员监督。用下架代替签约占用会提前阻断允许的业务，用临时锁又会在重启后放行重复签约。生效后的预约取消要按逐套安排处理，避免误取消同一行程的其他房源。成交作废不能删除原事实或直接在售。

**设计位置**：[签约占用及成交设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。唯一占用持久保存，补正追加修订，管理员取消按登记和占用版本释放。成交生效、逐套预约取消及通知分别保存耐久回执，收件人依据受影响记录的负责经纪人及可信用户映射；失败重试不复活预约或重复通知。资料归因与取消原因分别表达。草稿已确认后的冻结发布规则保持适用。

**关联**：LR-150、LR-197、LR-204、LR-205、LR-212、KI-277、KI-307。

## LR-208 业主受访者身份来自原人员档案，系统操作能力独立授权

**2026-12-14 后续口径**：卖方通过正式档案、交易、场次绑定的专属链接参加；手机号仅投递，转发局限及参与权限按 LR-453，不将独立手机号认证列为新入口前提。

**结论**：发起业主访谈时选择既有业主档案，业主本人以受访者用户身份参与，只有获准被访谈能力，不能因此操作房源、客户、经营或访谈治理。发起经纪人、业主人员身份及场次参与关系分别保存。

**根因**：业务中存在一个人不等于该人已经取得系统操作权限。当前 Interview 的参与关系、认证和用途票据均绑定平台用户编号，直接填入业主档案编号会混淆主体，同号或同手机号也不证明身份。另建重复人员档案或借用经纪人凭据会使访谈证据归属失真。

**设计位置**：[受访者身份设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。拟使用带类型的受访主体引用关联原 `customer_profile`，保留可信主体、精确场次、参与状态和 `RESPOND` 用途验证，认证与签名接线尚待实施。现有 LR-1/3/5/6 的票据、运行面、状态机及脱敏约束继续适用。

**关联**：LR-1、LR-3、LR-5、LR-6、LR-200、LR-201、LR-206、LR-213、KI-309、KI-312。

## LR-209 带看反馈由经纪人确认，成交总价与实收佣金分别形成指标

**2026-12-14 后续口径**：星级/意向/顾虑非必填、分别一次补充和封存按 LR-451；佣金改为完成后生成、经纪人确认，按 LR-452。下述逐笔实收属于旧方案。

**结论**：逐套带看反馈由负责经纪人确认保存即可，不增加管理员审批。记录实际带看时间、客户意向、满意点、顾虑和下一步，未提供项保留未知。经营分析同时需要房屋成交总价及实际收到的佣金，以不同字段和来源记录，并分别保留签约、到账、登记及确认时间。

**根因**：带看反馈记录一次实际业务情况，与交易确认具有不同责任边界。对某套房源的意向不等同整体购房需求，不能在保存反馈时直接覆盖需求档案。房屋成交金额也不等于中介实际收款，以成交价或固定比例推算实收会使排行失去真实来源；旧通用业绩值不能无依据地重命名。

**设计位置**：[反馈及经营指标设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。反馈按逐套记录追加修订并保存经纪人确认，未知与明确无分别表达。按 LR-221，个人成交总价来自实际签署且当前未取消的合同，归入签约月；实收来自有效到账业务记录，存量字段保留兼容语义。逐笔登记、管理员确认及买卖侧归属已进一步明确为 LR-210，不恢复退役结算入口。

**关联**：LR-199、LR-202、LR-205、LR-206、KI-204、KI-307、KI-310、KI-313。

## LR-210 佣金按买卖侧实际到账归属，人工和财务确认不重复入账

**2026-12-14 替代决定**：本期按 LR-452 的完成生成/经纪人确认统计佣金；原到账登记及财务确认仅保留历史方案，不能以计算佣金声称银行到账已验证。

**结论**：当前经纪人逐笔登记到账、退款和更正，管理员确认后形成有效实收，原笔历史保留。预留外部财务确认接口但不默认启用。项目按用户提供图片采用广州参考默认买方 1.5%、卖方 1.5%、合计 3%；买方侧实收归买方负责经纪人，卖方侧归房源负责经纪人，分别按实际到账累计。

**根因**：收费规则描述参考应收，逐笔到账描述实际收款，两侧默认参考金额相等不代表每笔实收都要再五五分配。把收费、收款侧别、登记人和业绩归属混用会将未到账金额记成实收或分给错误人员。未来财务确认是对同笔事实的另一核实来源，不能与人工确认各生成一笔收入。

**设计位置**：[佣金事实与确认设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。交易绑定费率快照，实际收款保留侧别、经纪人/门店归属、版本及来源。人工复用共用待办与续接，财务适配器绑定同笔版本及来源事件，不伪造人工决定。退款/更正保留原笔并形成明确调整关系，统计按生效及去重投影计算。当前仍是规划，未接通财务接口或修改金额数据。

**关联**：LR-150、LR-201、LR-205、LR-209、KI-204、KI-310、KI-313。

## LR-211 单侧费率特批、成交作废和实际退款分别生效

**2026-12-14 后续口径**：费率仅正式发起签约前可调整，每次上下调由对应侧所属门店经理审批；签约后冻结，退款及跨期报告按 LR-452，下述未决项已由新规则补齐。

**结论**：经纪人对单宗成交的一侧填写拟用费率及原因，管理员确认后才生效，不改全局默认或已经确认的到账。成交作废只直接修正成交套数和总价，原则上不退佣金。确需退回时先申请并说明情况，实际退回且经确认的部分才不计实收业绩。同店排行支持当前实收业绩、成交总价及成交套数，不指定默认排序。

**根因**：费率是收费约定，成交作废是业务状态变化，退款是独立资金事实；申请或作废不证明钱已退。混用会重算已确认到账或错误冲减经纪人业绩。三项经营指标来源不同，不能由同一个未说明来源的业绩金额替代。

**设计位置**：[带看、成交与经营复盘设计](../openspec/changes/align-sales-followup-and-business-review/design.md)、[佣金事实契约](../openspec/changes/align-sales-followup-and-business-review/contracts/commission-facts.schema.json)。费用采用带版本的单侧提报和确认，异常退款申请关联原笔，实退另行确认后修正投影；退款申请权限、审批细节和跨期规则仍待确定。

**关联**：LR-206、LR-207、LR-209、LR-210、KI-307、KI-308、KI-310、KI-313。

## LR-212 实际带看按完整登记计数，签约竞争在签约入口拦截

**2026-12-14 后续口径**：反馈可选、历史补录审批和签约批准自然日计数以 LR-451 为准；当月普通实看仍不增加现场打卡或管理员审批。

**结论**：经纪人登记实际带看，不加逐套开始打卡、实时跟踪或管理员审核。预约只记录安排，实际发生且必要信息齐备的确认记录才计入。另一买方取得同一房源的签约占用后，提示已有相关带看安排的负责经纪人；不论通知是否收到或已读，后续签约发起仍按权威占用即时拒绝并提示。

**根因**：预约和通知记录都不是现场事实。若拿预约或是否签到判断是否已经带看，会制造错误计数或擦除真实历史；以通知送达代替签约互斥会留下并发窗口。待审占用提示不同于成交生效后的预约取消通知。

**设计位置**：[带看和签约范围](../openspec/changes/align-sales-followup-and-business-review/design.md)。按稳定逐套记录及版本校验完整性，保留预约与实际带看各自结果；签约占用成功后向可从已有记录定位的负责经纪人发提示，正在看但尚无相关记录也由签约入口兜底，不为通知强制增加打卡。

**关联**：LR-150、LR-205、LR-207、LR-209、KI-277、KI-278、KI-307。

## LR-213 客户访谈区分卖方正式档案与买方临时身份

**后续修订**：客户侧访谈范围以 LR-214 为准，仅限已成功交易的卖方业主；本条原无证买方受访方案不纳入现阶段。客户不读逐字稿和经纪人核实不加管理员复核的结论继续有效。

**结论**：卖方已有提交的身份证，复用正式人员档案，无档可按证建档。无身份证的买方在访谈场景由经纪人核实姓名和电话，按两者组合唯一定位临时身份，不经管理员复核。客户本人按获准场次参加，不取得业务操作权或逐字稿；逐字稿供受权的内部经营情况及售房技巧分析。

**根因**：临时联系方式能帮助去重，但不是正式自然人身份、登录凭证或客户档案访问权，尤其不能把共享电话合并成一人。客户能作答不意味着能读取内部材料；现有场次 `RESPOND` 与 `READ` 检查要精确区分，而不是直接复用原读取范围。

**设计位置**：[访谈身份及证据边界](../openspec/changes/align-sales-followup-and-business-review/design.md)。分开保存人员/临时身份、可信核实人及认证后的场次关系；Interview 仅使用必要引用。无证例外是否延伸至正式买方建档等业务待定，LR-1/3/5/6 的约束继续适用。

**关联**：LR-1、LR-3、LR-5、LR-6、LR-200、LR-201、LR-208、KI-300、KI-309、KI-312。

## LR-214 临时买方可办理带看，补证归档保留原登记时间线

**结论**：经纪人核实姓名和电话后可登记临时买方，允许预约及登记正式带看；可后补身份证，正式签约登记以核实的正式买方为准。经纪人 B 核实证件及姓名，命中 A 负责的同一正式档案时复用原档；身份证及姓名统一，其他记录按各自登记时间并存，不覆盖、不换负责人、不扩大读权。客户侧访谈当前只面向成功交易的卖方业主，使用已提交身份证对应的档案；取代 LR-213 中无证买方可访谈的范围，客户不读逐字稿、经纪人核实无需管理员复核保持不变。

**根因**：看房所需核实不等于签约身份校验；补证把业务记录归到同一自然人，不意味着新联系方式或新需求能覆盖之前的真实记录，也不改变权限。访谈以已成功交易经验为来源，不把预约或待审签约当资格。

**设计位置**：[客源身份与联系方式](../openspec/changes/align-customer-matching-boundaries/design.md)、[带看成交及访谈设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。保留临时记录编号、归档关系、登记时间、来源与权限；访谈绑定正式档案和受权生效成交，不传递身份证原文。

**关联**：LR-200、LR-201、LR-203、LR-205、LR-208、LR-212、LR-213、LR-215、KI-300、KI-307、KI-312。

## LR-215 新需求提示不代选，成交作废保留交易复盘资格

**后续修订**：LR-221 将业主访谈的前提明确为曾成功完成交易。以下“已确认成交”不等于仅已签约或签约审核通过；未曾成功即终止与成功后作废分别处理。

**结论**：匹配只采用经纪人有权使用且本轮明确确认的条件；存在较新且受权的需求要提示，不按登记时间强行替换。客户侧受访者须为曾有已确认成交的卖方，按已提交证件复用或补齐正式档案；后来作废仍可绑定原交易访谈并用于失败经验，不重新计入成交，也不自动取消访谈。就访谈资格和用途分类，本条替代 LR-214 中仅按成功成交理解的口径。

**根因**：归档时间只说明记录顺序，不能决定本轮经纪人选择；提醒也必须守需求读取范围。作废改变成交有效性，不抹去已经发生的办理经验，访谈资格应核验原成交确认及卖方关系，而不是当前统计标记。

**设计位置**：[匹配及需求时间链](../openspec/changes/align-customer-matching-boundaries/design.md)、[业主访谈及经营复盘](../openspec/changes/align-sales-followup-and-business-review/design.md)。分别绑定本轮确认及需求引用、原成交及最新获准结局；旧资料保留，授权撤回、来源脱敏及知识域审核继续适用。

**关联**：LR-199、LR-202、LR-207、LR-208、LR-214、KI-303、KI-309、KI-312。

## LR-216 全量获准访谈交经营 Agent，脱密经验与逐字稿分权

**结论**：完成且获准分析的访谈全部由经营分析域 LLM Agent 提炼，不由门店逐条挑选。通过脱密的分析成果对全体内部员工跨店可见。原始逐字稿不脱密、不被提炼覆盖，仅本场负责访谈的经纪人和当前有权管理员可读；其他人包括仅有门店管理、经营或参与权限的主体不得看原文。

**根因**：业务经验用于组织提效，不应受原案例所属门店限制；逐字稿包含已知当事人及敏感背景，不能随经验开放。全源纳入不等于所有原始输入可读，也不等于每场分析后必产出共享成果。知识域正式发布、访谈源资格及撤回，与分析成果的跨店读取是独立边界。

**设计位置**：[访谈诊断及经验总结](../openspec/changes/align-sales-followup-and-business-review/design.md)。经共用 A2A 转交授权分析证据，保留版本及受限来源链；跨店视图只投影经过脱密的成果，内部调取原文、正式知识派生另循各自权限。

**关联**：LR-3、LR-6、LR-116、LR-117、LR-160、LR-167、LR-206、LR-215、KI-309、KI-312。

## LR-217 经验按主题累积，Agent 按场景引用不替代业务事实

**结论**：合格访谈完成后自动提炼，相似经验归入同一主题以修订形式积累，保留反例、适用条件及证据边界。员工可主动检索，推荐、带看或签约 Agent 可经 Supervisor 按情境引用当前有效的脱密经验，但不能据此替代事实、硬条件、权限或审批。

**根因**：一场访谈生成一条独立经验会让同一做法重复且缺乏反证；简单覆盖又会把局部经验误当通用规则。经验是提供参考的分析成果，原始业务记录与其许可、版本仍各有真源。

**设计位置**：[访谈诊断和主题复用](../openspec/changes/align-sales-followup-and-business-review/design.md)。经营分析域保留主题修订及受限来源，员工和 Agent 使用同一脱密投影；源变化后复核当前引用，Memory/RAG 不扩大可见范围。

**关联**：LR-167、LR-206、LR-215、LR-216、KI-309。

## LR-218 通知分级展示，签约冲突由入口独立拦截

**结论**：一期只做内部通知。待处理、退回补正、取消预约、同房源签约进入待审及系统大版本更新弹窗并留消息；普通完成、常规审批通过、经验更新及小版本更新只留消息。签约进入待审时覆盖同一套房源其他有效带看安排的负责经纪人，继续允许带看。发起签约时按权威占用即时拦截，不以通知的投递、展示、已读或关闭作为前提或责任依据。

**根因**：高影响事件需要及时提示，但弹窗是信息交付，不是业务授权、成交确认或收件人过错证明。按房源与逐套安排定位能覆盖受影响人员而不打扰同楼盘其他房源；站内去重避免事件重试制造重复弹窗。

**设计位置**：[站内通知契约](notification-api-auth-contract.md#站内通知分级目标契约未实现)、[签约及带看设计](../openspec/changes/align-sales-followup-and-business-review/design.md)。按可信事件与收件人区分展示、投递和业务状态，版本级别只取发布来源明确标记。

**关联**：LR-150、LR-207、LR-212、LR-219、KI-277、KI-278、KI-307、KI-314。

## LR-219 签约候补在业务入口入队，递补不靠通知抢位

**结论**：签约发起时若同一房源已有有效签约占用，权威入口阻止第二份主登记，按候补规则办理入队并持久锁定队列。管理员取消原签约后由系统递补，成功提交新占用后才提示获选方；通知送达、查看或点击不决定候补权益。每套最多三位，满员拒绝、不留后备队；有空位须重新发起。递补成功后三天等待经纪人确认；草稿、签约及交易完成的分段规则见 LR-220，最新计时口径以 LR-221 为准，已提交待审不按此期限释放。全平台更新面向全部内部员工，定向更新只面向受影响人员，每人每版本提醒一次。

**根因**：候补是可审计的业务顺位，不能把一次弹窗或谁先看到消息变成竞争条件。主锁与候补须共同防并发，但候补不是第二个有效登记；递补提示不是成交确认。

**设计位置**：[签约占用与候补](../openspec/changes/align-sales-followup-and-business-review/design.md)、[站内通知契约](notification-api-auth-contract.md)。绑定稳定房源、周期、待审占用版本、候补及管理员取消决定；通知使用实际递补回执和可信受众。

**关联**：LR-150、LR-207、LR-212、LR-218、KI-307、KI-314。

## LR-220 签约草稿、正式发起、审核通过与交易完成分开

**结论**：签约草稿前核实正式身份，临时档案不能发起；草稿不占位，正式发起时按是否有主锁、是否满员分流为主签约、候补或拒绝。按本轮成功入队时间排列，经纪人可退出自己经办的候补，重入排尾，查询只见本人顺位/截止时间及队列是否已满。三天起点及动作已由 LR-221 更正：第一候补直接递补成功，连续三天等负责经纪人确认进入签约，不另设发起递补申请的步骤。审核通过不是交易完成，不封存或通知候补；交易完成才封存并通知。原待审签约仍仅由管理员取消。

**根因**：准备草稿、提交申请、审核和履约完成是不同事实。让草稿占位会堵住主位，用未读提醒控制资格会让队列不可靠，把审核通过当交易结束会过早停止候补。

**设计位置**：[签约与交易完成设计](../openspec/changes/align-sales-followup-and-business-review/design.md)、[带看成交验收](../openspec/changes/align-sales-followup-and-business-review/specs/sales-followup-lifecycle/spec.md)。后续明确的三天确认、审核后选用、签约月业绩及交易成功访谈按 LR-221 办理。

**关联**：LR-205、LR-207、LR-214、LR-218、LR-219、LR-221、KI-307、KI-314。

## LR-221 递补直接落位；签约、停选与交易完成使用不同节点

**2026-12-14 局部修订**：候补顺位及连续三天确认不变；预约取消/带看计数按 LR-451 的自然日口径，佣金按 LR-452。旧“已进行可继续”不再是批准后继续组织带看的许可。

**结论**：草稿不占位，发起候补即已正式入队。管理员确认主位取消或未完成交易终止后，系统在同一房源锁中把第一合格候补直接递为唯一主位，不另找管理员审核。落位后给经纪人连续三天确认进入正常签约流程；未确认视为放弃并递下一位。审核通过后不新建推荐或带看，已进行的带看可继续；营销草稿可按样板宣传处理，不能宣称仍可购买。实际签署合同即按签约月计个人签约业绩中的套数和总价；取消保留原事实及取消状态，按最新有效状态回算签约月。逐笔实收佣金另计。交易完成由经纪人登记完成依据、管理员确认；完成才封存及通知候补并开放业主访谈。

**根因**：候补提交、递补成功、经纪人确认和正式签合同不是同一事件。下游选用看审核节点，签约业绩看合同及当前有效性，访谈看交易是否曾成功完成。例：9 月签三套，10 月取消其中一套，10 月查询 9 月显示两套，总价剔除原合同金额；不物理删除、不在 10 月重复冲减、不据此认定佣金退款。曾成功交易后作废仍可沿原交易分析失败经验，不把从未成功的交易当成同一情形。

**设计位置**：[签约、递补与交易完成](../openspec/changes/align-sales-followup-and-business-review/design.md)、[经营指标规范](../openspec/changes/align-sales-followup-and-business-review/specs/business-analysis-scoped-access/spec.md)。对 LR-205/207/209/214/215/219/220 中不同的旧起算点、营销限制、业绩和访谈口径，以本条为准。过户办结材料、个人/门店/公司三层成交指标及成功后的营销用途已由 LR-222 明确。

**在售候选 HTTP（2026-12-09）**：当前入口只从 Listing 的可信本地来源取在售候选。权限、删除标记、挂牌状态及价格有效性在 SQL 分页前核实，客户端状态筛选不能扩大可售集合。继续分页时签名游标绑定请求人的当前数据访问范围、用途、条件、页大小；用途缺交易事实返回不可用，不按挂牌值推断交易。签名游标不是读取许可，权限每一页都重新校验。 营销侧转发使用版本化的用户签名上下文与请求摘要，Listing 不接受自报范围、不复用发布账号；读取候选不等于审核或发布授权。

**关联**：LR-197、LR-207、LR-210、LR-211、LR-215、LR-219、LR-220、KI-290、KI-307、KI-312、KI-313。

## LR-222 过户材料人工办结、参与业绩逐层去重，成交案例与在售用途分离

**结论**：一期过户完成即可办结，由负责经纪人提交文字说明或 Word、PDF、图片等证明资料，当前获准管理员审核该交易的材料版本；不要求外部过户系统回执，不另增结清或交房门槛。签约套数与总价分别按“人员＋交易”“门店＋交易”“公司＋交易”去重，每个参与主体记合同全额，不将两侧实收混入其中。报表仅示最新有效数字，不列变动说明；流程状态留存，可由负责经纪人、门店负责人及管理员按范围查看，普通同事不能看他人明细。成功交易仍可用于已成交案例营销：可在选材中包含/排除所选状态，但只使用具有有效使用授权且能去除个人隐私、具体识别线索的照片和内容；不恢复可售或预约。

**根因**：材料上传与完成审核是两件事；证明过户的资料也不因此获准对外宣传。一套房由两店合作，两店均有参与，公司仍只完成一笔合同，因此不能用下级总数累加为上级业绩。状态筛选是缩小候选范围，不是取得房源、照片或客户资料的授权。

**设计位置**：[过户材料及经营业绩](../openspec/changes/align-sales-followup-and-business-review/design.md)、[已成交案例营销](../openspec/changes/align-listing-marketing-workflows/design.md)。上次 LR-221 中的完成依据和跨店参与归属以本条为准。后续管理员职责拆分按具体操作及资源范围登记，不以角色名称推断。

**关联**：LR-160、LR-197、LR-206、LR-210、LR-211、LR-221、KI-292、KI-307、KI-308、KI-313。

## LR-223 补件不变更交易节点，签约发起定门店，案例撤权按渠道处置

**2026-12-14 局部替代**：按 LR-454，素材失权站内立即撤回、站外通知即完成处置，不等三天或外部下架证明；受理后发布独立继续。以下72小时实现仍是历史迁移基线。

**结论**：过户材料退回由有权管理员说明原因；补交只更新原交易信息和材料版本，仍在交易办理中，不另增节点。负责经纪人和本笔有审核权的管理员可看原件；门店负责人默认看清单、审核结论及状态，另有专项授权才可看原件。两侧参与人的归属门店取正式发起签约时的可信快照，实际签约日定统计月份。个人业绩按查询时本人当前店区分当前店及其他门店，调店和取消不改写原归属。案例素材撤权即锁住新发和重发、通知实际发布人；三天未完成处置则自动下架平台可控版本，外部渠道只通知人工处理及核实，不伪称已下架。案例可引导另起同区在售推荐，不得预约原房。

**根因**：材料修订不是交易中止；交易状态可见不代表证件原件可读。若拿调店后的组织关系计算历史业绩，门店数字会随查询人事关系漂移。使用权已撤回与已从渠道下架又是两个事实，通知及本地处置都不能证明外部帖子消失。

**设计位置**：[交易材料与经营归属](../openspec/changes/align-sales-followup-and-business-review/design.md)、[发布撤权与推荐回流](../openspec/changes/align-listing-marketing-workflows/design.md)、[通知说明](notification-api-auth-contract.md)。材料审批、交易完成、案例用权和渠道处置分别保存版本回执。

**失权处置实现（2026-12-04）**：撤权游标只是扫描位置。Marketing 按实际成功尝试、确切图版、用途及账号绑定重建覆盖区间：最后一个有效许可消失才写失权事件及 72 小时期限；重复扫描、换接收人和通知超时不重计。通知按失权事件与平台 UCID 去重，复核现时组织、账号授权与活跃状态，不向门店或稿件作者广播。站内自动处置只接受已登记的确切 `ON_SITE` 展示和当前版本围栏；无证据不改，外部没有自动下架入口。登记的显示不是投递凭据，必须来自独立成功回执。

**站内读取绑定（2026-12-09）**：`readCurrent` 与登记、处置使用同一精确账号语义；旧账号表的排序规则只能缩小 SQL 候选，不作为可信身份相等的证明。返回展示前复核快照中的确切平台、真实模式、账号标识和目标，错绑只拒读、不写历史。仍由可信渲染方核验访问范围，不开放公共读取。关联 KI-349。

**本人失权处置清单（2026-12-09）**：`GET /marketing/publication/losses?accountId=…&after=…&limit=…` 按独立只读授权分支复核真实小红书或 ON_SITE 账号，精确匹配平台及当前绑定。站内账号获处置读权并不使它可用于发布、确认、管理或登记展示。在分页前按确切原发布人、部门、账号、现绑定过滤，响应前复核通道，不借门店管理权看他人的发布历史。失权 UUID 只是排序位置；无授权不能使用游标。已核实未发布不再列为在发处置，原回执和审计不删。已确认接手仍只走既有具体详情；批量范围需要独立可信交接来源。

**关联**：LR-150、LR-197、LR-218、LR-221、LR-222、KI-293、KI-307、KI-308、KI-313、KI-334。

## LR-224 销售宣传图逐项重试，撤权定位到方案版本中的具体图

**2026-12-14 局部修订**：生成重试和确切图文冻结仍适用；发布许可按用户/作品跨版，用途不作执行条件，授权门和失权时点按 LR-454。

**结论**：每张生成图以稳定 UUID 及版本标识，记录生成时是否引用房源，以及后来在哪份方案修订中被选用。从草稿发起时只将成功图送回该草稿候选区；独立生成须明确选图绑定，候选不等于定稿。部分失败时保留所有成功图，仅对失败项在首次失败后额外自动重试最多三次；用尽后由经纪人决定重新生成失败项或用现有合格成果送审，不自动送审。销售宣传可用 AI 效果图，但须标为示意而非实拍或房源事实证明。

**根因**：任务编号和房源编号都不能识别哪张图被哪份已审方案采用；批量重跑会重复生成已成功的图。房源关联与具体授权依赖亦不同：撤权要找出所有实际依赖该授权的方案修订和图 UUID/版本，逐项通知、阻发和处置，不能删除同房所有图或整库。独立素材不因房源相同被连带撤销；若实际使用了被撤回的授权则仍须处理。

**设计位置**：[营销素材与撤权流程](../openspec/changes/align-listing-marketing-workflows/design.md)、[逐图契约说明](../openspec/changes/align-listing-marketing-workflows/contracts/README.md)。原确认版本留档，不能原地替换冻结素材冒充已审。按 LR-223 区分平台可控与外部渠道处置，三天期限不因通知或换人重算。

**实现切片（2026-12-04）**：生成和选图不是同一笔写入。Marketing 先保留服务器产生的原批次和确切草稿修订；Media 独立验房源范围，回执采用独立服务签名，绑定原批次、实际操作者、房源、媒体受理时点、逐项 UUID 和图版摘要；浏览器仅中转不能代签。Marketing 只把回执写入原批次，当前可编辑修订才显示候选。站内私有发布和明确选用分别留账，均不修改已审稿或授权外发。Media 绑定批次的受理、领取、逐图尝试及重做关联走专用 JDBC 账本（迁移 1020）。只在原有效授权内重试明确可重试的项；原任务已领取或结果不明不因 Worker 重启而重跑。旧内存模式不受理绑定批次。耗尽项由本人按原项发起单独新批次，用当前房源范围及新授权，仅生成该视角，保留全部旧尝试。图文送审独立于纯文案 1.0，营销按可信的站内发布版冻结新修订，Supervisor 核对确切选图；最终审核仍重查房源和图版。图文遇调价须重新选图送审，不能沿用旧图权，也不自动外发。

**审核图与投递字节（2026-12-04）**：原素材摘要来自签名生成回执；审核时按原批次解析固定存储坐标、校验原始字节后逐图绘制「AI示意图」。迁移 1030 随确切草稿修订冻结成品摘要和字节，版本快照的 `assetHash` 绑定图顺序及成品摘要。审核预览和投递都使用这份字节，不以站内草稿、渠道字幕或运维目录代替，取不到原图或成品均拒绝。站内审核对明显实拍误称失败关闭，语境判断仍由明确审核完成；真实渠道最终图像待 4.4。

**示意声明不能抵销房况断言（2026-12-09）**：送审及最终决定复查明显证据化文案；渠道准备与投递也校验以保护旧已审版本。继续允许「以现场实际房况为准」，不新增人工步骤。预览及投递使用相同冻结成品；任一图缺失或校验失败，不允许投递其余图凑数。文字规则不是语义审核的替代，也不证明外部平台二次处理后的标识仍可见。

**关联**：LR-197、LR-222、LR-223、LR-226、KI-117、KI-276、KI-279、KI-315、KI-345。

## LR-225 离职交接未结束业务，保留历史角色和期限

**结论**：正常离职办结前，所有未结束关联业务及该经纪人的整个个人素材库必须由同一名指定、在岗且获准的经纪人承接；图库包括从未共享、从未用于任何业务的图片。移交库的管理和使用责任，不扩大其他人的可见范围，不改写作者或实际授权。一期不拆分给多人；任一域未确认完成时，离职交接就未办结，不走“已离职、无人接手”的常规路径。新负责人负责当前跟踪及后续实际操作。分别保留创建人、实际发布人、交接双方及时间、当前负责人和每次实际处理人；不把离职人改写成后续操作者。交接不重启流程或三天期限，不变更签约发起时冻结的业绩归属。材料原件、客户资料、平台发布和管理员审核仍分别鉴权。

**根因**：业务连续性依赖有人能处理未结事项，不依赖创建人一直在岗；承接工作不等于继承原账号、所有权限或私人会话。以实际操作者留痕，才能既找对当下跟踪人，也保留过去是谁做的。

**设计位置**：[客源及业务交接](../openspec/changes/align-customer-matching-boundaries/design.md)、[营销通知](notification-api-auth-contract.md)。交接按受权业务范围及领域回执核对，保留未完成项；不得仅通知管理员即视为已交接。

**关联**：LR-150、LR-203、LR-218、LR-221、LR-223、LR-224、LR-227、KI-316。

## LR-226 独立图共享不开放来源，图的版本与重新生成分别追踪

**结论**：不关联房源的独立图仅创建人默认可见；明确分享到门店或公司后，相应范围可使用获准的图，不因此可读创建人的草稿或会话，也不自动取得对外发布权。重新生成不同画面分配新 UUID；裁剪、加字、调色沿用原图 UUID，生成新版本，并保留父图版本和来源授权依赖。

**根因**：同一张图的编辑和生成另一张图具有不同的追溯含义。把编辑当成无来源的新图会漏掉撤权，把重做新画面当作原版本覆盖则会改写已审方案。共享范围约束谁能从素材库选图，来源许可和方案审批仍分别约束具体使用。

**实现边界（2026-12-04）**：迁移 1040 把同 UUID 的编辑版本、当前发布指针、已被替换的发布历史和独立共享范围分开。保存只能追加，显式发布才推进指针；共享范围绑定作品，升版不用重新分享。使用方必须拥有本次操作和 Auth 签名的 `ORG_STORE` 或 `COMPANY`，二者取有效组织节点，不回退到门店业务 ID 或旧 `STORE`。缺组织声明时只保留本人可用；新声明默认不签发。已发布权限快照的环境切换时，先升级读者，暂停旧签发/发布者，并通过 Auth writer 提升受影响的权限修订及 outbox；不要清除 Redis 围栏或复用同修订下的不同快照。

**设计位置**：[素材来源、共享和选用](../openspec/changes/align-listing-marketing-workflows/design.md)、[营销契约](../openspec/changes/align-listing-marketing-workflows/contracts/README.md)。已实际发布的方案保留所发版本；尚未发布的方案按 UUID 跟随已确认发布的新图版，具体边界见 LR-227。授权撤回按真实依赖追踪，不由 UUID 是否变化决定。

**关联**：LR-197、LR-222、LR-223、LR-224、LR-227、KI-276、KI-279、KI-315。

## LR-227 图片发布控制草稿跟版，衍生作品保留来源但归创作者

**结论**：编辑中的图版是草稿，不改变当前可用版本。确认发布图片新版后，本人与既有共享范围内有权者的未发布营销方案按图 UUID 采用新版；已实际对外发布的方案保留原发布快照，只提醒，不强制改帖或重发。没有主动共享不对他人开放。仅撤库共享阻止新方案选用；若已发方案仍有独立有效发布权可继续展示，仅实际发布权失效才进入三天处置。

**根因**：图 UUID 标识作品，图版本标识某次内容；营销方案审核、发布回执不能证明另一图版已审或已发。未发布工作稿跟版与已审快照不可变通过追加方案修订、重审后再确认衔接。平台内申请创作出的衍生作品不是把别人的原图升版：另有作品标识，归实际衍生创作者，保留源作品 ID、当时源版本和授权依赖。源作者可只读查看系统内已发布的关联衍生成品，不能看草稿或修改衍生作品；按用户授权的范围见 LR-228。站外下载、加工后自行上传不做强制识别或溯源；不因此兜底授予公开使用权。

**设计位置**：[营销及素材版本](../openspec/changes/align-listing-marketing-workflows/design.md)、[契约说明](../openspec/changes/align-listing-marketing-workflows/contracts/README.md)、[通知分流](notification-api-auth-contract.md)。离职时整库随未结业务移交唯一接任人，范围含从未使用、未共享的图；不把整库移交改解为公司共享、历史创作者替换或私人会话移交。

**实现边界（2026-12-04）**：原运行内的显式图版核对，只向仍有库访问权的草稿作者提供原 UUID 的有效现版；无变化复用原修订，有变化则追加工作修订，不复制审核、渲染成品或发布权。核对与创建渠道尝试沿同一 UUID 顺序锁素材发布指针；旧审核、素材成品和投递记录保持原样；作者可显式另存工作稿，不由刷新猜测目标是否已发或直接生成新计划。核对不查 Listing；新审核仍按原规范重新复查。逐目标动作和通知不由此次核对发起。

**逐目标投递检查（2026-12-05）**：不同运行各自的消息幂等不能防止重复发同一修订和目标。领取前在账号绑定锁内以 `READ_COMMITTED` 检查确切修订、渠道、账号和绑定版本的全部尝试。只做非锁定读；在投递事务可能持有尝试、等待账号锁时反向锁尝试会死锁。尚未核实的发送或未纠正的成功阻断新投递，既有失败也须从人工核对路径关联重发。持锁检查不代替确切图版复验、人工确认或当前用权，不改历史回执、不引入跨修订推断。

**待审状态读取（2026-12-09）**：Studio 查询绑定现有审核权限、当前负责人及精确待审内容、版本和摘要。普通选图只有全部仍可访问且确切观察到新版才提示可刷新；独立用权的待审路径仍按锁序核查目标和许可，不推断可跟版。读操作只返回状态，不改旧审批、版本或任务，不返回新图信息。确认与投递仍各自按原规则重读事实，不信任页面状态。

**工作稿新版查询（2026-12-09）**：`GET /marketing/draft-images/drafts/{draftId}/selection-update?revision=…&contentHash=…` 使用营销草稿写权限和该稿当前作者身份；只查询确切草稿头，不替换选择。只在整组选图仍可按其库权限使用且至少一图已发布新版时返回 `UPDATE_AVAILABLE` 和本组当前引用。私稿、超范围、撤权、版本冲突不返回部分素材。客户端可显式调用已有跟版命令，命令重新核对，查询结果不作为审批、发布许可或自动续办凭据。

**并发显式跟版复验（2026-12-13）**：两名有权经办人各用两次独立请求同时跟同一共享图的新版，草稿和普通待审都只为各自原稿追加一条工作修订，不继承旧审；每次重放仍复核现行用权，撤共享后不回新版。用真实制品隔离接口和关停后账本读回验证；未改写状态机或扩大权限。

**关联**：LR-197、LR-223、LR-224、LR-225、LR-226、KI-276、KI-315、KI-335。

## LR-228 衍生授权给用户，已选素材续用凭独立发布权

**结论**：由源作品的当前管理人决定某用户能否在站内基于该源作品创作，不另设管理员复核，也不超时默认同意。一次批准在授权仍有效的范围内可支持该用户创作多件，每件仍保留独立 UUID、实际源版本和授权依赖。源作者只读已发布衍生成品，不查看草稿、进度或草稿数量；素材草稿也不能被创作者当作营销可用成品。仅撤库共享后，新方案不能再选；撤共享前已经选图、尚未发布的方案有覆盖此次使用的独立有效发布权时可继续送审和发布，否则须换图。已发帖子和实际发布权失效的处置沿用 LR-223/227。

**根因**：批准的是某人对源作品的衍生权，不是每件衍生作品的内容审核；原作者知道谁获授权，不等于可以观察对方私有创作。库内选图、衍生创作和按渠道对外发布是三项不同的权利。

**设计位置**：[营销素材与衍生规范](../openspec/changes/align-listing-marketing-workflows/specs/marketing-supervised-release/spec.md)、[申请、回执和只读预览契约](../openspec/changes/align-listing-marketing-workflows/contracts/README.md)。续用仍须复核具体图版本、方案、用途及渠道，并完成正常草稿审核与发布确认。

**根素材申请入口（2026-12-09）**：仅有系统生成来源与当前发布所有人一致的已发布作品可受理。对同一来源，在发布指针锁内核对管理人和原申请快照；生成来源只读，避免与升版的来源锁形成反向持锁。拒绝决定、重请和批准分别追加。批准回执仅记录衍生意向的授权，不能用作下一层创作、营销或对外发布的既成凭据。现阶段不支持已经交接的来源及多层依赖；没有权威的用途就要求申请者说明，不默认全用途。

**私有创作入口（2026-12-09）**：创作者在根图当前发布指针锁内核对直接许可、确切用途和撤回事实；与撤回使用相同的锁，后到的创建不能越过已经提交的撤回。许可绑定源作品而非批准时的一版，创建时仍须取实际当前版，新作品记录实际源版本，不按许可推定。基于同一许可可追加多件，不扣次数；私有 PNG 不进入发布图库，只有创作者可读，撤回后可查看历史私稿但不能新增。现阶段未接私稿编辑、站内首次发布或多级链。

**首次站内发布（2026-12-09）**：在与撤回相同的根图指针锁内复核原许可及草稿实际采用版。创建必须取当前图版；已存作品首次发布可证明当时的历史已发布父版，不能按当前版重写来源。单独添加冻结成品后才出现在源管理人列表，未发布稿不进入分页或预览。该投影不开放营销图库，不作已发外部帖凭据。

**已发作品编辑（2026-12-09）**：在同一根图锁内复核真实父版与未撤许可，只从当前编辑头按原请求编号另存私版；冻结成品及其预览不从编辑头读取。同 UUID 后续私稿不可被源管理人发现，撤回只阻止新编辑，不误删创作者历史私版。二次发布另外确立授权与版本。

**关联**：LR-197、LR-223、LR-225、LR-226、LR-227、LR-229、KI-276、KI-315。

## LR-229 无期限的衍生许可可撤回，撤权按依赖树传递

**结论**：站内衍生许可不设期限，可由源作品当前管理人撤回。管理人拒绝申请时写明原因，申请人可调整用途重新申请；新申请关联原决定，原申请、理由与结果均不覆盖。允许多级衍生：每一级向直接源作品的当前管理人申请，保留直接源 UUID、实际源版本和所依赖的许可；下一级不能获得超出上游许可范围的权利。

**根因**：甲图衍生出乙海报，乙再衍生丙物料。只检查乙、丙之间的许可会漏掉甲撤权的影响。撤回沿实际依赖传至全部受影响后代；草稿不删除，但不得继续加工、选用或首次发布，直至重新获准。已发布的衍生作品通知对应办理人，不自动改帖；逐次复核实际营销发布权，独立有效发布权仍覆盖的可继续展示，仅实际发布权失效才按 LR-223/224 执行三天处置。通知、撤库共享、撤衍生权及实际发布失权分别留痕，不把一次用户授权撤回扩大到无依赖的分支。

**设计位置**：[衍生创作与营销规范](../openspec/changes/align-listing-marketing-workflows/specs/marketing-supervised-release/spec.md)、[输入输出与来源契约](../openspec/changes/align-listing-marketing-workflows/contracts/README.md)。依赖遍历供领域内部核验，不能借此向源作者披露下游草稿或其数量。

**根素材撤回入口（2026-12-09）**：在同一个来源指针锁内校验当前管理人，再为指定许可追加唯一撤回记录；不改原决定，不把重放当新撤回，也不将确认撤回当渠道撤帖。当前只处理根素材账本，尚无下游创作/营销影响或通知。

**多级衍生（2026-12-09）**：签名申请可另带直接父成品的精确 `sourcePublicationRef`；该不透明引用只允许提交意向，不提供成品读取或创作用权。迁移 1210 冻结父发布凭据与其确切上游许可；批准只能由直接父作者（未发生交接）作出。规范尚无结构化用途关系，先要求批准的标准化文本与上游完全相等，避免把相似文本误判为授权。批准、创作、另存、首次站内发布和撤回都在同一根图发布指针锁内核实，不改历史。两级首段已演进为最多 16 条衍生边：从每份不可变成品逐级找到根，拒绝重复作品／许可、损坏的父版和缺边；全部写路径仍只锁同一根发布行，并自根至直接父逐级核实真实获准人、现管理人、用途和撤回记录。祖先或中间撤回仅让实际依赖分支失效，不删除稿件或重写成品。深度上限仍可读回，超限不创建申请。未接营销选图、通知、续授权或渠道处置。

**本人撤权成品清单（2026-12-09）**：先按签名本人及确切已发布成品分页，再在只读快照内核实实际父版和原授权链；一份成品匹配多项撤回时保留首次影响证据，其他分支、私稿及不成立的历史证据不计。游标仅表示已扫过的已发布成品；列表为空但仍有游标不能视为结束。不修改历史、不推送通知，也不推断外部渠道用权。

**撤权通知任务（2026-12-09）**：迁移 1220 将通知准备与投递分开。工作器默认关闭；启用准备时每轮仅锁定一个已提交的撤回事件，按 UUID 扫描撤回前的冻结成品。复用历史许可链校验，只在该事件是成品首个实际撤回时为实际创作者写一条待发任务；任务与本页游标同事务，重复扫描校验原证据而不重建。无成品事件同样办结扫描；不为未发布草稿、独立分支或不成立的证据建任务。这里只锁撤回事件，不使用授权写锁；当前没有 Notification 投递或现任交接人解析，也不执行营销渠道操作。

**签名站内投递（2026-12-09）**：迁移 1230 为每件冻结成品加短租约和通知收件箱的真实行 ID。发前复核本人、确切成品及撤回事实；Notification 再验独立场景、签名、当前草稿权限与站内收件箱权限。文案固定且绑定成品发布引用，无自由文本、私稿信息或渠道结论。租约到期按数据库微秒精度比较，旧租约的迟到回执不覆盖后来的领取；丢回包用同一成品及收件人的幂等键重签，收件箱返回原行 ID，本地才确认投递。准备、投递、接收分别默认关闭；实际部署、交接与对外发布另验。

**重新获准后恢复私稿（2026-12-09）**：迁移 1240 将新私稿、旧私稿及实际撤回事件绑定为不可变恢复凭据。在同一根锁内确认原私稿从未发布、原直接许可已撤、替代许可在撤回之后批准且当前整链有效；采用原先精确父版、同一创作者和用途，不接收客户端任意图片内容或替换来源。新 UUID 的用途是隔离工作版本，而非切断来历；恢复请求重放返回同一结果，普通创建不得占用同一请求键。旧稿、旧许可、已发布成品和撤回历史不改。新分支可以继续私下另存版本，未授予营销或自动站内发布；祖先撤权后需要明确换父版的恢复另验。

**交接前本人未发布衍生稿盘点（2026-12-09）**：`GET /marketing/draft-images/derivative-drafts/unpublished-inventory` 使用当前签名本人和营销草稿权限；先按创作者和不存在首次站内发布筛选，再按 UUID 分页。只给出本件最新编辑引用及原创作者，不给出内容、途径或许可，撤权不导致原私稿从本人清单消失。对已发布作品，独立的 `GET /marketing/draft-images/derivative-drafts/published-inventory` 在同一只读查询中返回本人作品的不可变首次发布引用和最新私有编辑引用。只按作者核对，不复用源作者可见的成品目录，不改变冻结版本或授权。不推断接任人，也不把这些列表当作交接完整性证据。

**交接前本人生成原图盘点（2026-12-09）**：`GET /marketing/draft-images/library/owned-originals` 用服务端已接受的原图成功账本核对批次所有者，编辑头与现行发布版分开；不把共享范围当所有权，不要求有发布、选用或分享记录。若原来源与现任发布所有者不一致，先拒绝列出，不能猜测交接。此接口不是对外发布、媒体读取或接任授权。

**关联**：LR-223、LR-224、LR-226、LR-227、LR-228、KI-276、KI-315。

## LR-230 员工反馈与建议后的提问观察分别受理

**结论**：建议反馈只有“有帮助／没用”和原因框；成功只提示已提交，不推送后续结果。建议实际交付后独立在后台收集三轮用户提问，第一次续给建议时保留已收记录并多收一轮，整个窗口最多四轮；收齐后才建分析任务。先判相关性，低则结束，高则产出内部分析。普通“没用”只抑制本次业务重复推荐并作为反例线索；疑似隐私泄露或与现行规则冲突应先暂停该修订的跨店展示和 Agent 引用，再由有权人员核实。

**根因**：点击反馈、继续提问及经营效果是三种不同事实。收集多轮是为了识别建议与后续问题的关系，不是把沉默、换话题或继续提问当作差评。紧急问题也不能等采满样本才处置。跨用户经验改版不等于可公开反馈或对话原文。

**补充口径**：两种评价的原因均可省略，不猜原因；按同业务用户消息的实际请求意图计数，寒暄不计，一条多问只计一轮。观察允许长延时，暂离可在同会话同业务续收；明确结束或切换业务且未满则以样本不足结束，不进入相关性分析。多人遇到相同非违规误导时，优先追加主题修订，补适用条件与反例，不删除整条经验；旧版与修订依据留存。

**批次与治理**：每条实际建议单独评价，同一员工改选或补充原因只更新该条的当前意见，历次修改保留；通常凌晨分析，按任务开始时最新有效意见各取一次，不因封窗提前冻结评价。普通修订仅供后续业务使用，不改写或重新生成已交付内容，不向仍在办理的旧业务补发提醒。隐私或规则冲突允许 Agent 立即暂停对应版本但不得自行解禁；有权经营或知识运营人员复核，误报可恢复原版，属实则旧版继续停用、只开放经核实的修正版。

**设计位置**：[反馈与后台观察](../openspec/changes/align-sales-followup-and-business-review/design.md)、[验收场景](../openspec/changes/align-sales-followup-and-business-review/specs/interview-informed-improvement/spec.md)。反馈和观察均绑定实际交付、原主题版本及业务范围；不以个人 Memory 评分快照冒充经营真源。

**关联**：LR-65、LR-83、LR-94、LR-216、LR-217、KI-304、KI-309、KI-317。

## LR-231 受监督动作绑定输入和输出

**结论**：共享 A2A 登记按受信的目标、动作及版本选择信封方向、输入、结果和允许的人工/领域分支。语义版本仍是 `1.0`，运行时对信封、登记及其可达 Schema 取独立指纹，未登记的设计 `$defs` 不成为运行能力。

**根因**：对方可声明合法形状，不表示消息属于当前任务，也不能自己决定该用哪项授权。共享结构验证不代替签名、审批消费、业务范围或幂等；离线解析仅限随包登记的资源。

**代码位置**：[共同登记](../common-a2a/src/main/java/com/bkanent/common/a2a/workflow/WorkflowContractRegistry.java)、[契约回归](../common-a2a/src/test/java/com/bkanent/common/a2a/workflow/A2aWorkflowContractTest.java)。

**关联**：LR-197；持久等待及续接仍属 `align-listing-marketing-workflows` 任务 1.2/1.3。

**MCP 恢复兼容（KI-286）**：[Supervisor 目录](../agent-service/src/main/java/com/bkanent/agent/orchestration/SupervisorCapabilityCatalog.java)绑定发现时输入和输出 Schema 的有序对，使用独立前缀和确定性 SHA-256；空白和对象字段顺序不影响版本，无输出不等于 `{}`。旧检查点仅有原始输入，不能证明批准过哪个输出；在工具执行前停止，不自行更新旧批准。

## LR-232 业主换绑凭本次下架周期的最后一条关联记录

**结论**：负责人按预期版本和周期在原草稿登记、换绑或解除业主。普通 HTTP 的绑定核验与上架申请核验复用签名和最小回执格式，使用不同的签名域、RPC 类型和精确操作。写入房源关联、追加变更记录和索引事件同事务。

**根因**：原快照保存下架事实，当前主档可以多次换绑或解除。预检、送审及批准均取本周期最后一条记录，且目标必须等于现业主。已被解除、其他周期及其他房源的记录不能证明当前差异。普通资料校正可提高行版本，业主证据只要求其产生在本次下架后且不晚于当前版本。首次草稿不生成下架历史。核验只证明该调用时点的 Customer 档案访问与角色，不跨库加锁。

**代码位置**：[关联命令](../listing-master-service/src/main/java/com/bkanent/listing/service/ListingOwnerBindingService.java)、[周期读与预检](../listing-master-service/src/main/java/com/bkanent/listing/service/ListingDelistService.java)、[Customer 核验](../customer-service/src/main/java/com/bkanent/customer/rpc/CustomerProfileVerifyRpcServiceImpl.java)、[受管迁移 850](../sql/migrations/20261202_listing_owner_binding_change.sql)。

**关联**：LR-196、LR-197、LR-198、KI-291、KI-294、KI-295。

## LR-233 首次登记以命令和事实摘要核实业主，再生成房源编号

**结论**：首次登记的普通 HTTP 使用 `listing.create` 专用签名用途，绑定登记命令键、资料摘要、目标档案和真实 Auth 凭证。核验在本地写事务外完成，保存前检查当前身份和回执期限。带幂等键的已完成请求以原房源的当前负责人归属复核后返回既有登记结果。

**根因**：调用 Customer 前还未创建房源，房源 ID、版本和 Agent 会话不能成为首次登记的核验依据。使用不同的签名域区分登记、换绑和送审。保持现有业务回执和唯一键，可在并发重试时回滚输家事务并读回已提交结果。首次登记的证号经既有私有表加密，同事务保存。

**代码位置**：[登记事务](../listing-master-service/src/main/java/com/bkanent/listing/service/impl/ListingManagementServiceImpl.java)、[专用核验合同](../common/src/main/java/com/bkanent/common/rag/ListingRegistrationOwnerVerifyRequest.java)、[Customer 提供方](../customer-service/src/main/java/com/bkanent/customer/rpc/CustomerProfileVerifyRpcServiceImpl.java)。

**关联**：LR-197、LR-232、KI-288、KI-318。

## LR-234 在售资料按当前版本校正，元价和万元投影精确同步

**结论** 当前负责人提交所见版本及需要修改的字段。省略字段保留，素材数组按类型替换。房源更新与价格流水、字段变更流水和索引事件同事务生效。

**根因** 以加载时数据库的版本比较更新，无法识别页面数据是否过期。元价主列保留两位小数，万元兼容列用六位以保留分精度，避免整万元限制或双写舍入。素材流水引用历史行 ID，证号等受保护值只标记变更。产权证号在独立私有表加密，主表列仅兼容读取历史。

**代码位置** [校正事务](../listing-master-service/src/main/java/com/bkanent/listing/service/impl/ListingManagementServiceImpl.java)、[字段与计量校验](../listing-master-service/src/main/java/com/bkanent/listing/service/impl/ListingCorrection.java)、[受管迁移 860](../sql/migrations/20261202_listing_correction.sql)。

**关联** LR-176、LR-197、LR-233、KI-288、KI-319。

## LR-235 管理员下架单独授权，保留房源原负责人

**结论** 负责人沿用签名 `listing.status.update.own`。管理员代办要求签名平台管理员身份、`listing.delist.admin` 和 Listing 服务配置的当前逐房范围。预检随下架资格只读状态和版本，审核、快照及管理详情各自校验。

**根因** 人员的门店身份无法证明某套房源属于该门店的管理范围。显式范围将管理员和房源绑定到现时 `owner_user_id`，只有该字段为空时才使用配置中明确登记的 legacy broker。事务锁内和提交前重新读取当前有效授权，重放原回执亦须当前有权。下架沿用原房源、业主档案、跟踪负责人、快照及索引协议，流水单独保存实际操作者。

**代码位置** [下架授权](../listing-master-service/src/main/java/com/bkanent/listing/service/ListingDelistAuthorization.java)、[事务与操作预检](../listing-master-service/src/main/java/com/bkanent/listing/service/ListingDelistService.java)、[Auth 目录迁移 870](../sql/migrations/20261203_listing_admin_delist_authorization.sql)。

**关联** LR-196、LR-198、KI-291、KI-294。

## LR-236 房源快照按本次委托读取，不从挂牌状态推断成交

**结论** `listing.snapshot.read@1.0` 以独立的官方 A2A `DataPart` 接收请求，不经过模型。Listing 按当前签名身份和本次委托操作，只读取未删除的真实在售房源。`listing.read` 即使同一凭据包含 `.all` 也不扩大范围；仅显式委托 `.all` 才扩大在售范围。禁止用管理详情、对话、外部来源或检索缓存兜底。

**根因** 签名主体拥有的全部权限不等同于本次委托的权限；审批上架、签约获批、交易完成与素材用权也是不同事实。1.0 的版本来自房源行，哈希只覆盖白名单投影，不覆盖历史来源引用；优先读取分精度元价。缺失、越权或非在售统一不可选，来源失败则给结构化错误。样板和案例只验草案，不从 `SOLD` 或历史材料推定成功、授权或可预约。

**代码位置** [官方处理](../listing-master-service/src/main/java/com/bkanent/listing/a2a/ListingSnapshotWorkflowHandler.java)、[来源权限复核](../listing-master-service/src/main/java/com/bkanent/listing/source/ListingBusinessSourceService.java)、[委托操作](../common-a2a/src/main/java/com/bkanent/common/a2a/A2aCredentialContext.java)。

**关联** LR-196、LR-197、LR-221、LR-222、KI-290、KI-292、KI-307、KI-320。

## LR-237 结构化委托的业务续接不复用物理 A2A Task

**结论** 可执行动作由 Supervisor 固定分派。每次交换使用独立 SDK Task ID 和新签名；原已签名 REQUEST 的 messageId 是领域逻辑任务键，继续使用原工作流与当前鉴权。已验证的结果、下一条确切业务消息及审批关联在受围栏保护的事务中推进，不保存授权凭据。SDK `INPUT_REQUIRED` 映射业务等待，不产生工作流成功事件。

**根因** SDK TaskStore/Queue 并不耐久，复用物理 Task 还可能带回旧产物。固定端点、HTTPS 对端身份、签名委托、信封验证、请求/结果关联分别约束各自边界，不可相互替代。对于写请求，未知结果只允许在当前权限下用原业务消息和耐久领域回执恢复，不能新建等价写或自动换来源。

**代码位置** [共享登记](../common-a2a/src/main/java/com/bkanent/common/a2a/workflow/WorkflowContractRegistry.java)、[官方传输](../agent-service/src/main/java/com/bkanent/agent/client/SupervisedWorkflowTransport.java)、[Supervisor 编排](../agent-service/src/main/java/com/bkanent/agent/workflow/SupervisedDraftCoordinator.java)。

**关联** LR-139、LR-140、LR-141、KI-283、KI-320、KI-321。

**续接投影（2026-12-03）**：当前本人查询运行时，仅在原命令未办结、执行租约已释或过期，且当前签名仍有原操作和 `listing.read` 时返回原请求 ID。视图不是续接授权，写入口仍在锁内校验同一命令；旧送审回执不能恢复已失效的待办。短传输期限包括收完响应体，客户端取消不等于远端回滚。本人知道原请求 ID 时，也能在原操作权限下重取已完成的原回执；后续命令不能替换该回执的内容，当前状态只用来判断其原待办还能否操作。

**本人待恢复命令清单（2026-12-09）**：`GET /agent/studio/v1/marketing-draft-recovery` 仅匹配同一人的当前请求、没有完成回执且执行租约已经释放或到期。房源读取与原命令要求的写入或审核权限均需满足，先过滤再分页，不解析工作流正文来猜状态。结果只含运行 ID、状态和更新时间；列表不是续跑凭据，操作时仍需读取确切详情并按原请求显式恢复。

## LR-238 受监督草稿批准不授予发布资格

**结论** 纯文案保存与送审是独立动作，只有明确送审确切版本才开启待办。草稿、版本、对话步骤、审计及批准留在营销域独立表，使用不映射到旧营销内容 ID 的 `mwd-` 引用；既不写旧内容审批状态，也不产生计划或渠道调用。确认前按当前登录人经 Supervisor 重查原房源；调价保留旧价须另有明确决定及复查，仍关联同一草稿审核；更新文案和价格产生新版本、新待办。

**根因** 旧发布入口按旧内容行的可变 `APPROVED` 查计划，没有证明哪版受审。保持独立引用和受控资料投影可避免未审或已审新草稿被旧入口当发布依据。Listing `UNAVAILABLE` 不暴露缺失、越权和下架的差别，不能生成假挂牌状态；技术失败不能当作普通不可选。

**代码位置** [营销状态机](../marketing-content-service/src/main/java/com/bkanent/marketing/draft/MarketingDraftWorkflowService.java)、[授权及待办接口](../agent-service/src/main/java/com/bkanent/agent/controller/SupervisedDraftController.java)。

**本人草稿发现与办理分离**：近期列表先用签名登录人过滤，再分页，只投影打开草稿所需的运行编号、状态、更新时间和已保存的标题／修订。不带正文、会话、待办或恢复 ID；待办失效按当前时间呈现。否则用审批待办充当工作列表会遗失尚未送审或待恢复的草稿，用执行快照充当列表又会透露多余信息。实现见 [Supervisor 草稿入口](../agent-service/src/main/java/com/bkanent/agent/controller/SupervisedDraftController.java) 和 [草稿查询存储](../agent-service/src/main/java/com/bkanent/agent/workflow/SupervisedDraftStore.java)。

**调价恢复保留已提交修订**：待办过期只使决定失效，不撤销营销域已保存的调价新修订。复核需要锁定草稿与审批记录，租约在取得锁后用当前时间核对，等待锁期间不能延长原决定。用原请求恢复时，只有通过来源、动作、原决定和新修订复核的回执才能推进 Supervisor 当前草稿；过期时不给审批 ID，允许按该修订重新送审。

**复核事实与决定绑定**：Supervisor 从此步已保存的 Listing 回执核对营销投影。元价按数值、版本和内容摘要按原值比对；同版本重新观察的时间可不同，不使原调价决定失效。金额或版本确已变化时，保留旧价或更新草稿都须以当前再次呈现并确认的快照为依据，不能批准未经呈现的价格。签名或 Schema 正确但事实不一致时，保留原命令供核查，不生成新业务命令。

**关联** LR-197、LR-236、LR-237、KI-114、KI-276、KI-292、KI-322、KI-325、KI-326。

## LR-239 新版重发绑定原核对与新冻结计划，不复用原确认

**结论**：作者可在有外发历史的方案上显式另存工作修订；不自动送审，不复制旧批准、审核图和用权。原尝试经核实未刊登后，重发可指定同一方案较高、独立获审的确切修订。目标取原尝试的部门、平台、账号及绑定版本；以新版现行图及用权生成独立计划和确认。未指定新修订仍只可重确有效原计划。原回执和纠正记录不改，纠正只消费一次。

**根因**：草稿审批、旧目标的实际外发情况和新计划许可是三项独立事实。历史保护按方案、平台和账号查所有尝试，不因新修订或换绑而清空；但许可仍按确切绑定和图版校验。所有旧尝试均须有可核实的未刊登结论才能关联重发；历史读不反向锁原尝试。准备、扫码恢复、旧确认和重放都不授予第二次投递。

**代码位置**：`MarketingDraftWorkflowService.refreshImages`、`DepartmentPublicationWorkflow.startResend/resume`、`DepartmentPublicationReviewService`、`PublicationTargetHistory`、`SupervisedPublicationCoordinator`。新增字段只改变 `republish` 契约指纹；切换前先在旧版本核对未结重发，不能为恢复而绕过指纹或自动换请求键。

**关联**：LR-197、LR-227、LR-238、KI-333、KI-335。

## LR-240 已发核实是独立证据，不改写未知回执

**结论**：原发布人或有该账号当前管理授权的同部门发布管理员，可核实确切未知尝试已发，记录核实人、理由、外部帖子标识和录入时间。正负核实锁同一原尝试，仅受理一个结论；精确重放只返回同一核实记录。已发投影保留原发布人，锁住同目标新发及重发，不再当待核实事项交接。

**根因**：渠道当时未回执与后来人工知悉已发可以同时为真。核实人不是发布人，核实时刻也不是实际发布时间。保留两组事实才能正确防重投、核对历史，并避免误计撤权期限或制造站内展示。

**本人结果待核实清单（2026-12-09）**：`GET /marketing/publication/unverified-attempts` 从投递账本按本人、部门和当前确切小红书账号绑定分页。仅考虑结果未知的原始尝试；同次同版本已有正向核实或未发核对即从此清单排除，其他版本证据不覆盖。返回原尝试、回执、方案与内容版本、回执记录时间；不视作发布时间，不改写回执，查询与重发严格分开。

**本人已核实未发且未关联后续尝试（2026-12-09）**：`GET /marketing/publication/unlinked-not-published` 仅从确切尝试的未发纠正和原回执投影；有任何新尝试关联该纠正即不再列出，不能因为新尝试失败而复用旧确认。证据冲突时不显示为未发工作；列表本身不证明有可执行计划，不代替权限、当前图版或新人工确认。

**本人首次发布待确认／待扫码清单（2026-12-09）**：`GET /marketing/publication/waiting-plans` 取 Marketing 自身的持久等待阶段与确切冻结引用，用本人、当前账户绑定、期限和同方案账号下无投递尝试过滤。当前图版或冻结许可发生变化只显示需重新核对；不读二维码、不联系渠道、不延长待办、也不授权执行。旧计划缺确切引用、关联重发等不冒充首次发布待办。

**新重发计划的原核对关联（2026-12-09）**：迁移 1250 把通过原核对验权的重发任务和确切未发纠正记录连接起来，随新版计划、确切图版和待确认回执同一事务提交。不用旧 JSON 回填，记录不是关联的新投递尝试，也没有确认或发稿。旧待办继续按原路径恢复，不因本表尚无记录而绕过或改变原验证。

**本人关联重发待办（2026-12-09）**：`GET /marketing/publication/waiting-resend-plans` 与首次发布分开。原因是未确认的重发有历史尝试，不能沿用首次发布的「无尝试」条件，也不能从任意旧回执推断重发意图。按 `PublicationWaitingQuery` 的持久关联、原办理人与当前账号权限、未过期冻结和同方案账号的投递历史分页；同一原核对已派生尝试、其他未解决尝试或可信正向核实均先排除。历史重发关联不猜补；只返回核对编号和待办元数据，图版／许可失配只提示重新核对，不读取二维码、不确认、不移交。关联 OpenSpec 4.7。

**代码位置**：迁移 1120、`DepartmentPublicationReviewService.markPublished`、`PublicationTargetHistory`、`SupervisedPublicationCoordinator` 的 `PUBLISHED_VERIFIED` 投影。外部 ID 只作为业务证据，不解析网址、不调用渠道验证。

**关联**：LR-223、LR-227、LR-239、KI-336，OpenSpec 4.8。

## LR-241 图片升版按原目标跟版，提醒不是发布或失权动作

**结论**：显式替换已有发布图版时，事务内追加升版事件；发布计划首次冻结时，保存确切图版与原部门、渠道、账号和绑定。只有原办理人仍有当前权且目标没有任何尝试时，才显示跟版待办；准备新计划还须该方案的新批准、事件对应的现行图版及当前用权。已尝试目标沿原核实／关联重发，不能从待办绕开。旧计划及回执保持原样，不自动确认或调用渠道。

**根因**：工作流进入明确拒绝时可能清空待办快照，不应抹掉已指定的目标；重选当前账号可能把原目标发往别处。已发的图片提醒由旧投递尝试确定实际发布人，正向核实迟到也可重扫，但不能取核实人、作者或接任人为收件人。通知独立验签、按新版图／尝试／收件人去重，回复丢失可重复 RPC 但不重复落站内记录；过时中间图版不补提醒。默认关闭，不调用发布工具、外部下架或失权流程。

**代码位置**：迁移 1130、`PublicationImageUpdateSource`、`PublicationImageUpdates`、`PublicationImageNoticeScan/Worker/Sender`、`DepartmentPublicationWorkflow.start`。`followUpTaskId` 由完整命令签名绑定，只改变 `prepare` 契约指纹，切换前须处理旧版待确认及待恢复命令，不能绕开指纹。

**存量与并发**：只读兼容只信旧冻结计划内的绑定和原批准，不使用展示回执或当前绑定补建，也不改变旧计划。通知唯一键保留单行；签名提醒事务以 READ_COMMITTED 重读胜方，避免 REPEATABLE READ 快照把并发幂等结果报失败，保留同键异内容拒绝。

**关联**：LR-197、LR-227、LR-239、LR-240、KI-335、KI-337、KI-338、KI-339，OpenSpec 4.8。

## LR-242 图库撤共享保留独立事件和提醒

**结论**：作品从门店或公司共享改回私有时，锁定作品发布行，在同一事务保存撤回人、原范围和撤回时间并移除共享。新的图库选用仍以实时共享为准。撤库提醒使用独立签名场景和去重键，只关联撤回时已受理且随后能证实已发的确切尝试，投递前复核原实际发布人的现行权限。结果未知时等待人工核实。迟到的成功回执可补发提醒。

**根因**：图库可见性、确切目标的发布用权、发布完成证据分别存储。撤共享事件无法证明任何一次发布权已经失效，也没有实际发布时间。授权处置仍按原成功尝试及其精确用权区间解析，剩余一项独立许可即可继续展示。三天从该使用连续失权的真实起点算，图库和通知时钟均不参与。

**代码位置**：`DraftImageLibraryService.setScope`，迁移 1140，`PublicationImageNoticeScan/Worker/Sender`，`AuthorizedNotificationPermit`。通知的入箱验签与发送端各自默认关闭。

**关联**：LR-223、LR-227、LR-228、LR-241、KI-336、KI-340，OpenSpec 4.9。

## LR-243 撤共享续用的授权绑定原选图、当前版和一个目标

**2026-12-14 后续口径**：图库共享与发布权仍独立，发布权改为用户＋作品＋渠道、覆盖后续版本，具体图版是审核/发布证据，不再逐版重申请许可；见 LR-454。

**结论**：用权审核人凭当前账号授权和独立依据，针对撤共享前已选、当前确切图版及在售用途签发前置凭证。Supervisor 请求、预览与确认均核对同一目标、绑定版本和凭证。旧已审稿以原审核任务和选用记录追溯，能够继续的新图要另开审稿修订。批准与正式授权记录在同一事务落库，共用凭证编号。撤回同时更新两份记录。

**根因**：图库读取、内容审核、市场用权和人工发布确认各有条件。目标随本次审核持久保存，审批结果与原目标一致才可生成计划。原选用记录可追溯，授权需重新核验。无法核实时，可以在原稿中明确更换为有当前选用权的图；同组有权使用的原图可以在带授权送审时保留。换图、升版及重放均不可自动沿用旧审查或投递。

**代码位置**：迁移 1150，`DepartmentPublicationAuthority`、`ApprovedPublicationContent`、`DraftSelectionLineage` 及 `MarketingDraftWorkflowService`。

**关联**：LR-223、LR-227、LR-228、LR-242、KI-340，OpenSpec 4.9。

## LR-244 带图稿改文案需显式退出旧选图

**结论**：原运行可以将未获批准且待审结束的带图稿，在同一方案另存为空素材的新文案修订。命令必须传入精确原修订及 `clearImages: true`，按当前权威房源事实落库，原图文和决定按旧版本保留。继续宣传带图时重新选用并送审，不隐式携带旧图或批准。

**根因**：改稿和图库用权分别成立。旧选图或审稿时间点不能证明新文案、房源和图版组合仍然适用。复用现有保存与送审流程，不新增审批层级和外部动作。

**位置与切换**：`SupervisedDraftHttp`、`SupervisedDraftCoordinator`、`MarketingDraftWorkflowService`。新增字段改变 SAVE 的契约指纹；切换 Agent 和 Marketing 之前应先办结旧 SAVE 在途请求，不放松指纹校验。不增加迁移。关联 KI-341、OpenSpec 3.2。

## LR-245 显示的营销退回意见与确切决定回执绑定

**结论**：Supervisor 收到经关联验证的领域 `DRAFT_RETURNED` 后，从其本次已绑定的人工请求中取 `answers.reason`，写入 `failure.returnReason`。本人运行详情与命令回执可查询，列表和 SSE 只报告状态，不携带意见。

**根因**：一次点击只代表意愿，网络断开或待办失效不能当作已退回；领域错误正文不是可信或适合公开的意见。保留原决定的只读回执，不从后续修订覆盖，不回填早期回执。

**位置**：`SupervisedDraftCoordinator`，沿用状态与命令回执的同事务写入。无需更改 A2A 契约或数据库迁移。关联 KI-342、OpenSpec 3.2。

## LR-246 RAG 阶段结果不得先于探针占用释放而可见

**结论**：探针调用退出后，`StageTask` 先释放操作引用，再向等待方发布成功或异常。未开始即取消可以回收引用；运行中的真实调用不因 Future 被取消而提前释放。所有路径仅释放一次。

**根因**：在普通完成路径，`FutureTask.get()` 被唤醒时 `run()` 的外层清理可能还未结束。协调线程随后结束探活，下一步建置却可能看到尚未移除的占用，把明确认证错误误报为依赖忙碌。对仍在运行的取消探针则不能用相同的提前释放策略，否则会破坏同空间互斥。

**位置与验证**：`ManagedRagSpaceRegistry.StageTask`、`RagStageTaskTest`。显式同步覆盖成功、异常、执行中取消和排队取消；保留实际探针认证失败的原回归。关联 KI-343。

## LR-247 同图复审与旧发布计划恢复分开

**结论**：显式 `reopenForReview` 只让原运行已批准、仍有权使用同一批当前图版的作者保存同选图的未审修订。保留原批准、原图和原回执，不自动送审、不延长计划、不授予用权。若图版已变，走原先的跟版或显式换图流程。

**根因**：计划到期不代表图版变化，普通刷新应保持无变化时的原结果；旧待办不能延长。另存后以新修订重新完成房源复查与审核，再用确切未刊登核对为原目标创建新的独立确认，旧计划和旧确认均不可执行。不放宽未知结果、已发目标或许可门槛。

**位置与切换**：`MarketingDraftWorkflowService`、`SupervisedDraftCoordinator`。续接的 `refresh-images` 契约指纹随可选字段变化，切换前收尾原在途操作，不修改存量库结构。关联 KI-333、LR-239。

## LR-248 素材类型不是实拍来源

**结论**：现行审核冻结与小红书出站只接受既有 AI 图账本中的确切出处；`listing_asset.IMAGE` 即使为 `ACTIVE` 也不能直接作为实拍引入。要放行混排，需要上游证明实拍来源、确切版本和使用权，并能在交付前复核。

**根因**：房源素材行同时接纳历史链接和受管文件键，标为可查看不等于实拍、内容不变或有对外发布权。没有可信逐图来源时，不以文案、位置、固定域名或客户端标注绕过加标与审核。

**位置与验证**：`ListingAssetEntity`、`AiImageClaims`、`MarketingDraftWorkflowTest`。拒绝通过图序指认实际房况，但普通逐图示意说明原文保留、按冻结顺序投递受控替身。关联 KI-348、OpenSpec 3.6。

## LR-249 买方咨询准入与原回执重放

**结论（2026-12-09）**：先验当前咨询操作及客户可见范围，再按原身份和同内容查幂等回执；没有回执的新登记才校验当前 `CUSTOMER` 档案类型并调用 Listing 核验。

**根因**：档案可访问不代表是买方；回执证明已办，不是新准入，档案改型后仍可返回原记录，不重新核验或产生二次登记。不迁移历史档案与咨询；本规则不能证明发生实际带看或完成交易。

**代码位置与关联**：`CustomerListingInquiryServiceImpl.createInquiry`；`buyer-listing-consultation`，KI-261、KI-307。

## LR-250 实际带看以独立登记为准，不借咨询或预约推断

**结论（2026-12-09）**：首段多套实际带看选择本人已核验、同买方的咨询引用，保留其确切房源及已核验版本作为关联；每套实际时间和反馈由负责经纪人明确登记。登记和查回使用独立权限，保持历史，不发起预约或变更房源状态。

**根因**：咨询的核验仅锚定房源关联，普通 HTTP 不能借 Agent 会话造新核验，更不能据此声称当前可售或真实到场。买方、行程、逐套项和重放状态由客户域事务保护，不以列表或文本代替；不完整性和后续补正的统计契约尚未完成，不把首段当可计数快照。

**代码位置与关联**：`CustomerActualViewingService` 和迁移 1260/1270；KI-307，`align-sales-followup-and-business-review` 1.1–1.3。

**多轮分页（2026-12-09）**：按当前买方归属和原登记人过滤行程后，再用 `recorded_ms, trip_id` 分页，并一次取回本页逐套事实。不同轮次即使发生在同一套、同一毫秒录入也独立；不重验当前咨询，不向其他经纪人开放历史。页面的 `buyerId, tripId, listingId` 只定位原查看事实，不能替代签约资格或房源授权。

## LR-251 身份人工核实的回执不能代替签约授权

**结论（2026-12-09）**：客户域只给当前负责、另有明确操作权的人员登记已核对原件的声明；人名须与当前档案一致，证件号码只用带密钥的盲索引查重，不保存或返回号码、明文姓名副本或证件影像。读只返回核对状态与当前档案绑定的回执。相同证件的其他档案只有不泄露身份的冲突，不覆盖或自动合并。旧档案不猜回填。

**根因**：号码结构合法、手机号、客户/业主角色均不能证明当前真实成交方；人工核实只增加一笔可追溯证据，不是官方实名认证，不开放签约占位。缺独立密钥或密钥指纹与存量不同则失败关闭，避免换密钥误绕过唯一性。现有档案更新后比较现行快照，已变更时不提供可用回执；受控更正、快照版本及权威的双边签约核验另行接入。

**代码位置与关联**：`CustomerIdentityAttestationService`、受管迁移 1280/1290、KI-300、KI-301、交易设计 2.1。运行环境仅借现有密钥渠道提供独立的 `customer.identity.lookup-key-base64`（Base64 编码 32 随机字节），不开默认权限、不自带密钥，不在应用日志或异常中打印输入和值。

## LR-252 签约双方准入只消费当前版本的独立身份核实

**结论（2026-12-09）**：客户域内部按当前办理人的专用签约身份检查权限及两个客户档案的归属核验不同的 `CUSTOMER` / `OWNER`。缺证明、换角色、版本变化或同证均不进入下一步，不拿旧回执编号代替证据。服务只产出当前两份档案、核实编号和身份版本，不传姓名、号码或盲索引。

**根因**：秒级更新时间加姓名/角色快照挡不住短时间改回相同字段。MySQL 在每次姓名、角色或删除状态实际变化时单调推进身份版本，普通偏好更新不推进；对同一证件重新人工核实生成新回执，旧回执归档，不因字段改回复活。上一版时间戳核实不能当作版本化准入依据。用户给出的卖方 ID 不能变成房源业主；未接 `Listing` 权威卖方绑定以及可信服务签名链前，内部检查没有公开入口，也不建草稿、主位、候补或成交。

**代码位置与关联**：`CustomerIdentityAttestationService.requireSigningPair`、迁移 1300/1310、KI-300、KI-307、交易 2.1。干净库保留最小表／触发器检查；行为复现仅在流水线的隔离数据库事务内。

## LR-253 签约预检的卖方来自房源绑定，不接受前端声明

**结论（2026-12-09）**：`POST /listings/{id}/signing/precheck` 只收买方档案、期望房源版本及请求号。Listing 先按当前操作者和在售状态读房源，用真实 `owner_customer_id` 构造带版本、双方档案、操作请求及 Auth 证据摘要的短时签名。Customer 独立验受信调用方和用户两项专用权限，双方仍限同一有权经办人，核对实时身份版本。Listing 对齐返回请求摘要、期限及双方引用，再读自身房源；改绑、改版或越权不返回通过。HTTP 只返回是否预检通过，不带回证件、原始核实回执或业主资料。

**根因**：可访问档案不等于房源当前卖方；证件预检也不是签约占位的持久授权。服务身份、用户当前权限、确切资源版本各自验证，不能从历史核实、聊天会话或模拟买方兜底。此入口不建草稿、主位、预约或交易，未来执行业务必须重新按原对象验权，并在房源事务内复核版本和唯一主位。

**代码位置与关联**：`ListingSigningPrecheckService`、`ListingSigningIdentityClient`、`ListingSigningIdentityRpcServiceImpl`、迁移 1320；LR-251/252，KI-307，交易 2.1。现有服务签名密钥渠道可复用，未开放任何默认角色授权。

## LR-254 签约草稿与正式申报分开，一套房只保留一个主位

**结论（2026-12-09）**：创建草稿须核对双方但不占位；经纪人明确声明已签并提交过去的签署时间、金额和证据说明，后端再核对双方身份，然后在 Listing 事务内锁该房源并验当前业主、在售和版本。正式申报、原回执标识和主位同事务写入；主位表按稳定房源 ID 唯一，竞争失败不产生第二个申报。不因待审停止带看、修改房源状态或认定过户。相同请求返回原回执，改内容冲突；回执中的原状态不是未来审批结果。

**根因**：仅靠前端预检或按买方去重不能防两名买方同时抢主位；短时跨服务身份结果并不能替代 Listing 在写锁内复核当前房源。声明和证据说明可供后续审核，不能背书真实合同。先占再补证在失败或进程中断时会留下错误占用。

**代码位置与关联**：`ListingSigningRegistrationService`、迁移 1330/1340、交易 2.1、KI-307。首段受限权限默认不授予；未做主位取消、候补、签约通过或过户，后续取消须绑定原登记、主位及版本；报告、营销不消费此阶段的申报。

## LR-255 取消待审签约只释放原登记的确切主位

**结论**：业务管理员通过独立的 `listing.signing.cancel` 及 `listing.signing-cancellation.grants` 当前房源范围才可取消待审登记。用房源行与申报共用锁，原登记、原主位、预期登记版本全部匹配才提交。保存理由、操作者、时间、前后版本；请求重试只返回原回执。签约申请表保留，房源状态不变，不递补、不发通知。

**根因**：上架审核权限、同店或通用管理员都不是签约取消授权；若旧取消按房源而不是原主位执行，延迟重试会误释放后来的买方主位。锁内校验当前负责人后可查原回执，回执与现行状态分离。

**代码位置与关联**：`ListingSigningCancellationService`、迁移 1350/1360；LR-254、KI-307、交易 2.1。范围默认空，不自动授角色；本轮不支持通过审批后的交易终止。

## LR-256 待审签约退回后原占用仍有效，补正只追加证据版本

**结论**：精确授权管理员只能退回指定当前版本，退回保留原签约、双方和主位。只有原登记经纪人且仍拥有房源、原卖方未变化，才能在原主位补正；重新核验同一双方，锁内检查最新房源版本和原占用，附理由及完整修订证据重新进入待审。原申报不改写，重复请求只返回原回执，取消与补正竞争同一版本时只成功一种。

**根因**：把资料退回当作买方退出会错误释放主位，也会丢失历史合同依据。过去的申报、退回回执及补正回执都不是当前审核通过或过户，不能成为公开样板事实。买方搜索和营销候选仍分别走原入口，不提前联动或变更房源状态。

**代码位置与关联**：`ListingSigningReturnService`、`ListingSigningRegistrationService.resubmit`、迁移 1370/1380、LR-254/255、KI-307。退回权限及范围均独立、默认不授；未开放批准，下一步先覆盖权威的新推荐/新安排入口及陈旧候选验证。

## LR-257 当前签约状态版本与最新提交的证据版本分别读取

**结论**：获取当前签约版本时，在房源锁内先确认原登记经纪人仍拥有房源，或业务管理员具独立的 `listing.signing.review.read` 和当前房源范围。授权后才读取申报时间、金额、证据说明和当前退回理由。返回原占用是否仍为该笔主位、状态与证据各自版本及稳定摘要；不返回身份核验标识、档案号码或其他买方主位。默认不授审核读取权限。

**根因**：退回或取消只改变状态，不生成合同材料版本；继续按原初金额读或把退回事件当最新材料都会让经纪人与审核员看错。老签约状态回查须与后来占用隔离。摘要不是授权或审核结论，未来批准需在同锁内重读核对。

**代码位置与关联**：`ListingSigningCurrentVersionService`、`ListingSigningCurrentVersionController`、迁移 1390；KI-307、LR-255/256。读取不执行批准，其本身不改变房源资格或任何业务事实。

## LR-258 买方浏览与通用在售/营销取材分开

**结论**：买方 HTTP 搜索和详情在同一 SQL 读取中剔除已批准且仍占该房精确主位的签约，分页前过滤，响应禁止缓存。待审和补正保持原在售规则。管理在售查询和样板选材仍可读取该套；业务状态不改成 `SOLD`。签约批准写入口仍未开放。

**根因**：仅在缓存、前端或旧索引中判断，或把全局在售与向新买方推荐合并，都会破坏已批准后的规则：前者会继续返回旧候选，后者会误截营销和内部查询。现有 RAG 候选回读与真实预约建单还不可宣称已覆盖，必须分别接通且保持历史实看。

**代码位置与关联**：`ListingDomainServiceImpl.searchProspectListings/findProspectListing`、`ListingManagementServiceImpl` 买方 HTTP、LR-257、KI-307。受控测试只在 H2 放入合成 APPROVED 状态，不开放或外部执行批准。

## LR-259 Agent 新推荐用房源 SQL 过滤索引与备用读路

**结论**：RAG 只把索引结果当候选 ID，先校验召回版本，再批量按 SQL 回读房源和当前获批主位。被剔除房源不会出现在供模型的正文、匹配项或检索诊断候选中；数据库不可用时报依赖失败而不是旧结果或空成功。Agent 普通摘要、检索和详情改走同一资格，原比较来源及已有报告、管理读取、样板取材不变。

**根因**：签约批准不改在售事实或 RAG 版本，因此旧索引的分数、版本与权限都正确时仍可能不能推荐。资格是实时用途限制，不应依赖重建索引来生效。适用范围是新的工具读取，不推定既有对话文字已被擦除，也不把已通过资格查询当作预约已写入。

**代码位置与关联**：`ListingRagFacade.latest`、`ListingMapper.selectProspectReadback`、`ListingTools`；LR-258、KI-307。开放批准前仍需对真正的新安排入口在写事务内复核；签约审批不表示完成过户。

## LR-260 真实预约写入在房源锁内核验，不把计划当已看

**结论**：新预约只接受已核验的本人买方咨询。客户域经独立操作与原用户签名查正式买方/咨询的当前归属并绑定房源和短期请求；房源域在同一房源行锁内重新核对在售、当前版本和获批主位，再写计划。买方经纪人不等于卖方房源负责人。预约表只保存计划事实，不产生实际带看或通知；同键重试当前仍有权时返回原回执，即使后来不再接受新预约。

**根因**：只查客户端候选、在客户库单独写，或把通用跟进当成预约，会在签约审批并发时产生迟到计划或错误统计。所有改变可预约资格的后续命令必须沿用房源锁；保持先网络核验再数据库锁，不在锁里调用 RPC。客户归属核验是限定有效期的读取，不宣传跨服务原子权属迁移。

**代码位置与关联**：`ListingViewingAppointmentService`、`ListingViewingAppointmentRpcServiceImpl`、迁移 1400/1410、LR-258/259、KI-307。默认无角色授权；只接正式客户与已核验咨询，新版审批、预约撤销/到场联动、历史与目标环境联验仍待实施。

## LR-261 一次签约批准绑定当前材料和原主位，不代表过户

**结论**：批准默认关闭；显式开启后，业务管理员仍须同时具有独立批准操作、审核读取权限和精确当前房源范围。在房源行锁内核对当前在售、卖方和房源版本、原主位、登记版本、材料版本及服务器摘要，再原子保存审核决定和 `APPROVED`。保留理由、时间、审核人和原回执，不改变房源在售事实或既有带看计划。待审或补正期间仍可推荐并预约；批准后，新推荐和预约按数据库拒绝。

**根因**：只看“同一签约 ID”无法避免批准退回前或被补正的版本；只看“同一房源”也可能批准另一买方的占用。审核与预约共用同一锁，原请求重试只返回批准回执，不重复推进。批准不授过户、成交、公开宣传或通知资格。

**代码位置与关联**：`ListingSigningApprovalService`、`ListingSigningCurrentVersionService`、迁移 1420/1430、LR-257/260、KI-307。预约权限迁移 1410 的历史预演回执后缀不一致已修；保留老标记的已生效版本，避免再升授权版本或重复写出站事件。

## LR-262 过户说明是原交易的待核材料，不是完成事实

**结论**：原登记且仍负责该房的经纪人凭独立操作，绑定准确的批准、签约、活动主位和登记版本，提交过户文本说明与报告发生时间。补件在房源行锁内按当前材料版本追加并记理由，原文件记录不覆盖；同键重试返回该次提交回执。本人可重读当前版本。提交或补交不改变 `APPROVED`、在售、占用、候补、访谈或营销资格。

**根因**：上传或说明只是经纪人报告，不能代替有权管理员核查过户。若材料替换直接覆盖，旧审核就可能对错版本生效。独立摘要和不可变材料版本让后续完成决定能绑定确切证据，不需要虚构外部过户系统或附加收费状态。

**代码位置与关联**：`ListingTransferEvidenceService`、`listing_transfer_submission`、迁移 1440/1450；LR-261、KI-307。首段仅文本，默认不授角色；审核员读取、附件、审核退回、一次受权确认和成交事实均待实施。

## LR-263 有权确认准确过户材料才生成唯一成交完成事实

**结论**：独立过户审核读取与完成操作均须业务管理员及本笔交易和当前房源负责人范围。完成入口默认关闭，启用后在同一房源行锁下原子确认当前材料 ID、版本、摘要及原签约批准和主位。只用该材料记录的实际过户时间，另记核验人、理由、时间与原回执。完成后冻结新材料但不改写过去回执。

**根因**：房源 `SOLD`、签约 `APPROVED` 和材料上传都不是成交。独立完成事实不依赖房款结清或交房，也不改写原主位或开放新预约。用同一锁解决补件后旧审核误生效、重试重复办结的问题；批准不直接开放资产、访谈或案例，因为它们有各自权限。

**代码位置与关联**：`ListingTransferCompletionService`、`listing_transfer_completion`、迁移 1460/1470、KI-307、LR-260/262。候补封存和通知、附件权限、退回/终止/作废、营销受权投影、目标环境均未随本补丁启用。

## LR-264 营销候选按用途读交易权威，不能用挂牌状态或材料代替

**结论**：在售宣传仅取未获批、未完成交易的在售房。签约样板取精确获批原主位且无办结事实；已成交案例必须将过户完成记录与原批准、主位及准确提交版本交叉匹配。后两者先按原经纪人和当前房源授权缩小集合，再分页；仅返回内部房源引用、用途、状态、时间和不含原件内容的依据指纹。案例的 `SOLD` 是用途投影，依真实完成事实，不是物理挂牌状态更新；过滤组合排除优先，不能扩大权限。非本地权威来源不可回退。

**根因**：仅用 `ON_SALE` 会误把已签约房推荐给买方；仅用挂牌 `SOLD` 会把状态改动冒充交易办结。材料原文、成交身份证明、精确地址和图片不是已获公开授权内容。即使有候选资格也要独立校验素材、去识别和最新草稿版本，才能进入审核及发布。

**代码位置与关联**：`ListingMarketingCandidateService`、`LegacyLocalListingSourceAdapter`、`ListingMapper.selectTradeMarketingCandidates`、LR-258/263、KI-290/307，主变更 2.4/3.2/3.3。此轮不修改草稿、任何发布权限或通知；历史比较读取不变。

## LR-265 草稿用途资格须按确切候选逐条复核，旧在售协议不承载样板或案例

**结论**：旧 `listing.snapshot.read` 1.0 的创建及审核用途只读真正可作在售宣传的房源，获批主位或过户完成即不返回在售快照。新的用途点复核在营销侧及房源侧核验签名和写草稿操作，参数绑定房源引用、用途、挂牌版本及依据摘要，使用单条 SQL 重新定位并校验，非分页扫描。一致才返回精简候选；过时版本或依据返回 409，不可访问返回 403，不支持来源或不可信回包返回依赖不可用。

**根因**：候选页可被缓存，房源也可能在浏览和使用之间签约、完成过户、撤回或改价。旧 1.0 根语义是“当前可售”，不能强行复用为其他用途。点复核也不等同草稿批准、素材授权或允许发布。

**代码位置与关联**：`LegacyLocalListingSourceAdapter.readWorkflowSnapshot/checkMarketingCandidate`、`ListingBusinessSourceRpcService.checkMarketingCandidate`、`MarketingCandidateReadClient.check`、LR-264、主变更 2.4/3.2/3.3。前端/原任务改稿、素材权及发布流仍未接入。

## LR-266 样板和案例首段单独保存私人草稿，不与旧审核或发布互通

**结论**：营销域独立 v2 草稿实际保存前调用签名候选点复核。只接受可复核的同一房源样板/案例，固定非可售、不可约的内部文字，不接受客户端标题、正文、原件或图。owner 回读原版及当前版本；从样板改为已成交案例建立新版本及材料指纹，不继承旧审核。表、ID 前缀和接口与旧在售草稿审批与外发完全隔离。

**根因**：采用旧 1.0 草稿根或保留旧批准会把仍在售语义、图片许可或渠道权限错误转给样板/案例。先核验再存可恢复草稿，但跨服务核验和本地提交并非原子批准；将来送审或外发前必须独立再次核验来源和逐项素材权。重试只读本人原保存回执，未批准的草稿从不标可发布。

**代码位置与关联**：`TradeMarketingDraftService`、`TradeMarketingDraftController`、迁移 1480、LR-264/265、KI-276/277、主变更 2.4/3.2/3.3。未接 Supervisor/Studio、旧在售原任务改稿、送审、图片或外部渠道。

## LR-267 旧在售稿转样板/案例只绑定准确出处，不改写旧审查

**结论**：本人从在售版本明确转换，须匹配原稿当前修订、原摘要以及旧视图和冻结来源中相同的本地房源。锁外复核 Listing 的新用途，营销事务内再锁原在售根和版本，另存新的私有 v2 草稿和不可变来源。原修订、原待审和原批准不动，原文、图、房价和审批许可不复制。同请求重试只返回首次写入版本。

**根因**：选中旧稿不等同于可继承其材料或公开许可；在核验 Listing 过程中旧稿可能出现改稿或换房。锁内验证可阻止来源错绑，独立出处又允许追溯转写而不冻结历史原稿。

**代码位置与关联**：`TradeMarketingDraftController`、`TradeMarketingDraftService`、迁移 1490、LR-265/266；主变更 2.4/3.2/3.3。送审、确认、资产权限和前端接入仍独立验收。

## LR-268 提交样板或案例只冻结本人当前版本，不等于确认

**结论**：本人显式以稿件 ID、当前修订、正文摘要和请求号发起内审；房源引用、用途、挂牌版本及依据都取已保存的稿件，且正文须仍是服务端生成的固定纯文案。当前来源在锁外复核后，按和改稿相同的根行锁确认仍是原修订，再写不可变的目标和待审核回执。本人按版本重读；一版本一目标，同键同内容返回原回执。新修订不能继承旧目标。

**根因**：若只保存某个草稿的「已提交」标志，改稿或交易状态变化可能把旧确认错误归到新稿。冻结目标只证明提交时读到的事实，不是授权长期有效；将来作决定还要核对当前稿件、权威用途与权限，不能使用冻结回执当作外发凭据。

**代码位置与关联**：`TradeMarketingDraftController`、`TradeMarketingDraftService`、迁移 1500、LR-265～267、KI-276；主变更 2.4/3.1～3.3。无不同审核员读取、决定、素材用权、发布计划或通道调用。

## LR-269 样板与案例一次内部审核决定不可替代发布确认

**结论**：由发起人以现有独立审核权限明确选择「内部批准」或「要求修改」。每个已送审版本只接受一次决定；须是当前稿、准确审核目标及固定纯文案，重新核验房源的当前用途、版本、证据和访问。复核在锁外，根锁内再次检查，保存决定人、结论、来源时点和决定时间。重复请求回原决定，改稿后重走送审，原历史可读。

**根因**：待审核不是批准；审批覆盖原版本而不是可替换草稿指针。只核验文字事实不等于取得图片用权或通过发布批准，因此决定表与旧批准、发布方案分离，回执永不标可发布。

**代码位置与关联**：`TradeMarketingDraftController`、`TradeMarketingDraftService`、迁移 1510、LR-265～268、KI-276，主变更 2.4/3.1～3.3。未接 Studio、逐项媒体授权、去识别与真正发布。

## LR-270 工作台待审按本人当前版本和真实决定读取

**结论**：营销域用签名访问提供独立的 v2 本人待审清单。按本人、当前修订、未产生决定在数据库中过滤后分页；清单行引用精确修订和现有决定入口，不重新写状态。已内部批准、已要求修改、已被新稿替代的修订不再待审，历史仍可查；复核失败没有决定，待办不消失。

**根因**：按缓存、草稿存在或曾经送审来列待办会复活过期项，数据库失败当空列表也会掩盖待处理事项。v2 待审只代表纯文案内审，不可混入旧 A2A 批准续接，也不代表发布资格。

**代码位置与关联**：`TradeMarketingDraftService.pendingReviews`、`TradeMarketingDraftController`、`docs/studio-v2-api.md`；LR-268/269、KI-277、主变更 1.3/3.1。前端仓库接入、SSE、原任务交接均未完成。

## LR-271 从原在售修订找回样板或案例只认持久出处

**结论**：原稿引用必须指向本人的确切修订和摘要。营销后台按实际转换出处列出转换后的独立草稿，不用房源 ID、最后更新时间或客户端填的任务号推断。当前修订的送审和决定决定下一步，较旧审核另列历史。原稿推进到新版仍可从准确旧版恢复已转换的工作，但不能用旧版新建转换。

**根因**：同一房源可有不同原稿、不同版本和多份样板或案例。按房源或最新一份兜底会打开不相干内容，继承旧待审也会绕过新版确认。恢复只读个人工作和继续入口，不授予当前交易用途或发布权；写动作按现有规则重新复核。

**代码位置与关联**：`TradeMarketingDraftRecoveryService`、`TradeMarketingDraftController`、`docs/studio-v2-api.md`；LR-267～270、KI-276、主变更 1.3/3.2/3.3。没有改变 Agent 工作账本、通知或前端。

## LR-272 样板与案例图片候选不能继承草稿内审或公开权

**结论**：仅本人未送审的当前纯文案版本可明确登记内部图片候选。源为本人在同一确切房源下独立生成、未绑定旧草稿的工作，准确匹配已入账生成初版和图库当前发布指针；营销用途与房源再次验真。锁外查房源，营销事务内按草稿、生成来源、图库发布顺序锁定再核对。回执绑定 UUID、版本、摘要和本次用途，标「AI 示意图」及待去识别，只提供私有候选，不含像素、链接或公开权。

**根因**：图库能看、作者主动发布到图库，均不证明可在成交案例中公开。编辑版可来自任意上传，失去原始生成证据；即使为本人独立生成，也可能含识别线索。已有批准的纯文案不能因登记候选自动获得素材批准，逐图许可、脱敏和终版确认必须另行验证。

**代码位置与关联**：`TradeMarketingImageCandidateService`、迁移 1520、LR-268/269、KI-276/315/350、主变更 3.3/3.4/3.6。未接衍生或共享图核验、实际图文送审、去识别与渠道。

## LR-273 内部候选预览在原图取回后再次复核，且只输出带标图

**结论**：本人只能对当前未送审版本里的私有候选读预览。按精确图片指针读固定对象位置，原图摘要核验后服务端重编码并压印「AI示意图」。锁外读取 Listing 和对象；渲染后再次查当前房源用途，在营销事务根锁下再按相同稿件、生成来源和图库版本复核后才返回私有、不可缓存的 PNG。没有只凭 URL、未标图回退、批准或公开入口。

**根因**：选图与存储读取之间可能改稿、送审、换图库发布版本或失去当时的房源资格。取图前和回传前分别核验才不会把进行中的旧读误当成当前素材。标签只说明 AI，不代替逐项许可或人工去识别。

**代码位置与关联**：`TradeMarketingImageCandidateService.preview`、`ReviewedImageArtifacts.render`、`AiImageLabelService`、LR-272、KI-350；主变更 3.6。真正图文送审与渠道输出仍未接。

## LR-274 图文复核先冻结实际带标图和文案版本

**结论**：发起人明确提交当前文案修订、候选及所见带标 PNG 摘要。锁外用当前事实重渲染，摘要一致且最终锁内确认稿件、候选及图库版本未变后，才保存不可变的私有包。包关联同一版文案和生成证据，持久化确切带标 PNG 及摘要，历史读取校验存储字节且不再取原图；同号重取原回执。状态只为「待去识别复核」，与现有纯文字审核不同。

**根因**：只有图片 UUID 或最新预览会让审核随图版或渲染字体变化。显式摘要确认和冻结字节能验证重读是提交时那一版，而不是把作者确认、一次水印或内部文字批复误当作合法对外用权。

**代码位置与关联**：`TradeMarketingImageCandidateService.submitPacket/readPacketPng`、迁移 1530、LR-272/273、KI-276；主变更 3.3/3.6。未实现去识别结果、素材外部用权、图文批准或渠道发布。

## LR-275 私有复核包可记录真实打回发现，不推定对外用权

**结论**：对准确复核包和图版明确展示缺少适用公开权；现有在售渠道授权对应旧审核及渠道绑定，衍生批准也只涵盖衍生创作，不可用于样板/成交案例复核包。本人有独立审核权限时可按准确预览摘要、当前文案、实际图版和签名 Listing 事实记录一次明确的内部打回，固定发现类别及整改建议，不接收潜在私密详情。旧包发现可审计，不能迁移给新包，不开放任何正向批准或外发。

**根因**：只把图片加水印、归在本人图库或拿到旧在售授权，都不能证明本次真正有权公开。应能记录实际发现并让经纪人修订，而不把原因文本变相传播，或把「未证实」当作批准。

**代码位置与关联**：`TradeMarketingImageFindingService`、迁移 1540、LR-272～274、KI-276；主变更 3.3/3.6。未实现可批准的公开授权和去识别通过记录、前端按钮或渠道输出。

## LR-276 打回整改新修订从干净文案开始，不继承旧包

**结论**：本人从真实旧包的准确打回发起整改。服务端从已存修订及摘要确定当前用途中可信房源，锁外复核来源，根锁下核对仍是那版被打回稿件后保存新版本及原打回关联。原包照旧可查，新修订不携带候选图、审核、权利或旧决定；可改选图并重新冻结，或仅提交文本。刷新及同号重试恢复准确新修订。

**根因**：按最新稿找到最近的打回会把别的图文或其他主体的决定错误套用。用新版本做整改并保留出处，比在旧包直接替换图片或重置原因更利于追溯和并发安全。

**代码位置与关联**：`TradeMarketingDraftService.reviseFromFinding`、`TradeMarketingImageFindingService.useStatus`、迁移 1550、LR-273～275、KI-276；主变更 3.2/3.3。真实对外素材权限、去识别通过、Studio 前端未接。

## LR-277 交易到营销的联验不从挂牌状态伪造成交

**结论**：隔离联验用同一房源的实际签约和过户写入，驱动另一 JVM 的真实 Marketing 客户端与 Listing 认证 RPC。测试桥只转发签名 DTO，不构造业务候选。真实交易事实决定用途，Marketing 仅保存本人私有稿及准确版本回执。

**根因**：来源和消费方各用固定响应虽能覆盖单元分支，却不能证明签约后拒绝在售、过户后改用案例、身份范围与原稿回读能在同一链路成立。用独立状态与签名边界可检验这些假设，同时不把回环传输或合成审批冒充生产接线。

**代码位置与关联**：`LocalTradeMarketingAuthority`、`TradeMarketingDraftHttpTest.actualListingApprovalAndTransferDriveTheSameMarketingDraftAcrossProcesses`、`docs/acceptance/listing-marketing-journey.md`；LR-261～266、KI-307、主变更 2.4/5.1。未接目标 Auth/Gateway、Studio 网页及渠道。

## LR-278 联验必须有执行证据，不能因条件跳过静默通过

**结论**：质量门槛以同一个独立 ID 在同一 Maven reactor 导出 Listing 子进程 classpath 和运行 Marketing 场景；成功须有该用例完成后的输出标记。fixture 缺失、失效签名未被拒绝、用例跳过或任何命令失败都会令门槛失败。本地命令与 CI 共用入口，仅使用回环和合成数据。

**根因**：日常单测不启动多进程，如果直接依赖默认跳过，构建是绿的却不能证明实际联验运行过。临时文件按本次 ID 清理，减少旧夹具被错当作当前证据。

**代码位置与关联**：`scripts/verification/run-trade-marketing-rehearsal.sh`、`.github/workflows/ci.yml`、LR-277 与主变更 2.4/5.1；生产通道、网关接线与上线仍独立验收。

## LR-279 补录历史实看按房源权威的签约批准时刻分界

**结论**：房源内部时间规则从同一查询核实活动主位、该房源的确切签约批准回执和审批时刻。待审/补正仍按在售规则；批准后只认可严格早于批准的实际发生时点，已过户也不撤销这种历史资格。无历史依据的手工 SOLD、获批主位缺回执、不可访问和未来时间不通过。不产生预约、成交或实际带看记录。

**根因**：强行要求当前可预约会抹掉真正早前带看；只信历史咨询或本地输入会把批准后新发生的带看误收为历史。客户服务还须在写前证明本人咨询、真实发生资格并保证幂等。房源时间读取只能说明允许该时点，不等于证实到访实际发生。

**代码位置与关联**：`ListingActualViewingEligibility`、`ListingSigningRegistrationTest`、KI-307、LR-260/261。当前切片未接 Customer 写入校验、客户历史读或目标环境；终止后重开周期需单独设计。


## LR-280 客户逐套历史核验不跨本地锁，并保留原已入账回执

**结论**：新的正式买方实际带看写入先读本人已核验的咨询，再依客户入口签名证据逐套校验房源与实际时点。Listing 只接受 Customer 受众、实际带看范围、经办人和签名正文，并和签约批准共用房源行锁；待审时要求发生时点严格早于观测毫秒，避免同毫秒随后批准仍被误算为历史。Customer 等所有核验完成才锁定买方，比较全部咨询房源和已核验版本后原子保存。精确重复按当前所有者回读原回执，不再执行 Listing 校验。

**根因**：跨库无法用一个本地事务安全覆盖 RPC；持客户锁去问房源会放大超时，也可能与房源查客户形成反向等待。重新比对源引用防止 RPC 返回时咨询已换房或失效。早前真实发生资格不同于当前预约资格，咨询原版本不是当前 Listing 版本；不得因后续改价或过户抹掉历史，也不能当成到访证据。同一毫秒内待审核验不允许把当前毫秒当历史，依赖房源服务实例时钟同步，回拨和旧签约周期重开需另验。

**代码位置与关联**：`ListingActualViewingRpcServiceImpl`、`ListingActualViewingClient`、`CustomerActualViewingService`，KI-351、LR-279。沿用现有 Customer→Listing 读取密钥，无生产启用或新授权默认值；目标运行环境仍待验。


## LR-281 客户实看用原生 Dubbo 联验，区分本地业务验证与上线

**结论**：客户签名 HTTP 测试经真实客户端、原生 Dubbo 和 `fastjson2ctor` 到独立 JVM 的 Listing 服务。该进程走真实签约／过户业务控制器推进数据库，再核验客户入口的精确时间边界和服务停止后的原回执。脚本必须真正运行并得到本轮成功标记。

**根因**：应用层两头各用夹具可以漏掉协议序列化和错误码映射；也不能把 Listing 停止后的重试成功误记成一次新写入。当前 Dubbo 版本会把 IPv4 的回环写法重写成本机非回环地址，本验收明确固定 IPv6 回环并禁用注册中心及 QOS，不需要外部网卡或真实凭证。

**代码位置与关联**：`LocalActualViewingDubboAuthority`、`ActualViewingDubboRehearsal`、`scripts/verification/run-actual-viewing-dubbo-rehearsal.sh`、LR-279／280、KI-351。没有验证 Nacos、真实网关、目标数据库或 Studio。


## LR-282 临时姓名电话查重不等于正式身份，也不改变经纪人归属

**结论**：临时买方登记须有签名本人经纪人权限、姓名、联系电话及显式核实。仅把规范化组合经过带用途的 HMAC 存为全局查重键；本人另有独立不可猜的 UUID、初次核实时间和请求回执。相同经纪人同组合并发复用原引用，不同姓名可使用同电话。另一经纪人可独立登记同一组合，但不能凭查重发现或读取前一人的记录；姓名、电话及查重键不返回。凭证缺失或密钥变化不新建，已确权引用仍可读。新权限仅入目录而不默认授予。

**根因**：联系人、正式人员和业务负责人是不同事实。电话单独无权定位身份；不得拿全局匹配命中扩大资格，更不得复制或改写原业务证据。后续补证应由本人重提原姓名和电话以复核同一查重键，再比对核实证件姓名和唯一正式证明，追加不扩大权限的映射；不依赖从该表取回明文。没有自动短信验证或真实渠道外呼。

**代码位置与关联**：`CustomerTemporaryBuyerService`、`CustomerTemporaryBuyerController`、受管迁移 1560/1570、LR-214、KI-352。首段不是预约、实看或签约资格，未接目标环境。


## LR-283 无咨询实看必须先证明房源读取权，再判断发生时点

**结论**：已核验咨询的旧 RPC 只负责签约时点，不能作为从普通房源编号开始的授权入口。无咨询用独立签名合同，要求 Customer 受众、实际带看写权、真实经纪人、在售读取权限与确切房源版本。本人归属优先、仅历史无人绑定才按经纪人，或按显式全量读取权。不同版本、未授权或不可见不产生证明。时间夹在同一房源锁内，批准前允许，批准同毫秒及之后不允许，不回传房源详细资料或临时身份。

**根因**：已有咨询是一次真实来源证据，临时买方不能伪造咨询、正式档案或扩大房源可见范围。先检查所有者再返回版本冲突，不借错误响应暴露他人的房源状态。权威证明只是登记的前置条件，不代表已到访、已预约或已签约。当前只提供能读取的 `ON_SALE` 房源直核，旧挂牌状态 `SOLD` 的非咨询型历史授权需要单独依据，不能默认为可见。

**代码位置与关联**：`ListingDirectActualViewingCheckRequest`、`ListingDirectActualViewingRpcServiceImpl`、`ListingSigningRegistrationTest`、LR-279/280/282、KI-352。Customer 写入与临时身份关联尚未接上。


## LR-284 临时实看保留独立行程，不伪造正式客户或咨询

**结论**：签名 Customer 入口先验证本人临时引用，再由真实 Listing 按逐套可见房源、当前明确版本和实际发生时刻核验。所有 RPC 在本地事务外，锁内重新校验归属并一次写入行程、原反馈和逐套核验时点类型。旧回执和详情只复核当前本人范围，不向 Listing 重发。以经办人和请求标识做原子去重，不因重试刷新时间或记录。

**根因**：临时身份不是客户正式档案，不能用不真实的咨询填充既有正式表。独立可加回退的表用组合外键锁定原所属引用；跨版本升级不改正式带看，后续补证只允许追加引用映射，不能迁走、复制或重计旧行程。办理前未经核验或一套不通过整单都不写；Listing 只证明资格，报送时刻仍是经办人的记录而非系统检测到访。

**代码位置与关联**：`CustomerTemporaryActualViewingService`、`ListingDirectActualViewingClient`、受管迁移 1580、LR-282/283、KI-352；预约及补证关联后续，未部署。


## LR-285 补证先做本人正式档案关联，不改旧行程或扩大查阅权

**结论**：客户补证必须具有单独的本人关联及临时引用读取权限，明确复核原姓名加电话及证件原件。临时侧对本人和原经纪人做锁内核查，对比带密钥原组合；正式档案不由外部指定，按证件 HMAC 仅查经办人现有正式买方，锁后核实姓名、当前身份版本和现有证明。写入只追加临时引用、正式档案及确切证明版本，保留首个时间，同号换引用冲突。不返回联系电话、证件、查重值或正式证明编号。

**根因**：补证证实同一人不等于改客户的负责人或把临时历史转给新人员。找不到、非本人和过期证明对当前经办人不泄露区别。旧关联不随姓名或身份修订自动改写；若正式身份重新核验需后续定义复核路径。业务时间线要同时核实正式身份、当前归属和原记录规则，不能复制临时行程或扩大展示。

**代码位置与关联**：`CustomerTemporaryBuyerLinkService`、`CustomerIdentityAttestationService.requireOwnBuyerForTemporaryLink`、迁移 1590/1600、LR-282/284、KI-352。首段不建正式档案，不自动处理别的经纪人已有档案；正式时间线、跨经纪人复用、预约仍待接。权限登记不默认授予。


## LR-286 正式档案时间线只投影本人原始实际带看

**结论**：新增只读 `GET /customers/{buyerId}/actual-viewing-timeline/v1`，要求正式实看和临时买方两项读权限；当前正式客户必须由本人负责。临时分支同时核对原经纪人及记录人、临时引用、已关联正式档案和仍一致的当前身份证明版本，不从关联操作获得历史授权。一次数据库快照读行程和明细，以登记毫秒、来源和原行程 ID 稳定分页。原正式/临时端点及历史记录不变。

**根因**：补证不是新的带看，不复制、重放或补写记录；不同源即使编号同值也不是同一行程。更名、重核或经办人变化不得静默恢复旧链接的投影。临时行程不虚构原咨询，略去证件、电话、查重值等。合并页不是签约凭据、带看统计或新业务确认。

**代码位置与关联**：`CustomerActualViewingTimelineService`、`CustomerActualViewingTimelineController`、`CustomerTemporaryBuyerLinkTest`、LR-284/285、KI-352。仅本人及现行证据，跨经纪人补证、预约及前端仍未验。


## LR-287 临时买方的预约只写计划，不借用正式咨询

**结论**：`POST /listings/{id}/temporary-viewing-appointments` 提交临时 UUID、房源版本、未来时间及请求号；Customer 用短时签名精确核验原经纪人和本人临时引用。Listing 在 RPC 完成后锁房源，核对本人可见范围、挂牌版本和有效签约/过户边界；待审可新增，已经批准不新增。原同号请求在当前仍获权时回原计划，不重写、也不登记实看。新增权限仅登记目录，不默认授予。

**根因**：临时人不是正式档案，不能伪造咨询满足旧预约合同；也不能把写了计划误当到场。旧预约重试保持原编号，用房源锁内同一个状态才能防止批准后竞速新增。即使历史批准记录与当前主位异常分离，也不能当作可预约；权威重新开放机制另行设计。这里只是系统内计划，不联系客户或发送外部邀请。

**代码位置与关联**：`ListingTemporaryAppointmentService`、`ListingTemporaryAppointmentClient`、`ListingTemporaryAppointmentRpcServiceImpl`、受管迁移 1610/1620、LR-279/282 与 KI-352。尚未接预约取消、真实部署或前端。

## LR-288 预约取消只变更计划，不覆盖原登记回执或签约主位

**结论**：正式和临时两类预约共用取消回执规则，但表与来源键不混用。GET 返回现态，原创建 POST 的同号重放仍返回当时 SCHEDULED。取消 POST 只有原登记人、同一经纪人身份和现时有权读的房源可执行；读写独立授权且不默认发放。房源已批准也可取消已有预约。

**原因与保证**：房源与预约按固定顺序加锁，状态和带主体、原因、时点、请求号的取消回执同事务。跨目标或不同内容重用请求号会冲突，不向其他人泄露预约，不调用外部通知，不改签约、不更改实际带看。

**代码位置与关联**：`ListingAppointmentLifecycleService`、`ListingAppointmentLifecycleController`、迁移 1630/1640、LR-287、KI-352、销售任务 1.2；未验证目标环境。

## LR-289 跨经纪人补证关联同一身份，不转移资料权限

**结论**：限有专用权限且持有临时身份的经纪人，核实本人的姓名电话和证件原件后，可把该引用内部归档到唯一经证件查重已验证的买方。统一回执不透露对方档案编号、负责人、证明内容或历史；原本人关联接口仍只接受本人正式资料。

**原因与保证**：证件查重与资料授权独立。按临时归属、正式档案、当期证明顺序加锁，检查正式姓名及不可回退的证明版本；只追加归档和回执，不建档、不转移角色、不改历史。同请求重放不重写，内容不一致或旧证明失效时不另建。原正式时间线不因关联而放宽，完整跨经纪人回查另验。

**代码位置与关联**：`CustomerIdentityAttestationService`、`CustomerTemporaryBuyerLinkService`、`CustomerTemporaryBuyerLinkController`、受管迁移 1650、LR-285/286、KI-352；买方任务 1.3、销售任务 1.2。

## LR-290 跨经纪人归档的带看回查仍使用本人临时引用

**结论**：`GET /customers/temporary-buyers/{buyerRef}/archived-viewing-timeline/v1` 校验两个现行读取权限、原登记者和原经纪人、归档与正式证明的精确版本。该入口只投影此临时引用的原始实际带看。正式方原入口不变；归档不授权双方互查。

**原因与保证**：正式人员用于证明约束而不是扩展查询范围。一个只读快照内读取当前证明、固定范围的原行程和原逐套详情；按原登记时间与行程编号分页，原发生时间、反馈和原编号保留，不虚构咨询或计数、不复制。无关联、失效证明、他人引用均默认拒绝，原合法历史入口不受归档失效影响。Listing 预约与预约取消没有通过这个查询投影。

**代码位置与关联**：`CustomerActualViewingTimelineService.archivedHistory`、`CustomerActualViewingTimelineController`、LR-286/289、KI-352、买方 1.3 与销售 1.2。

## LR-291 临时买方预约历史从房源权威读取，独立于实际带看

**结论**：`GET /listings/temporary-buyers/{buyerRef}/viewing-appointment-history/v1` 只读匹配原创建用户、经纪人和临时引用的房源预约，须有预约只读权限及当前房源可见性。房源全量读取权不扩展预约归属。

**原因与保证**：SQL 在分页前筛选当前范围，以原登记时间和原预约 ID 稳定续页；左连接原取消回执但不返回原因、散列或内部身份。取消不改变原登记时间和排序，不增加实际带看。只查询 Listing 数据库，不声称已有跨域合并时间线或正式档案证明。

**代码位置与关联**：`ListingAppointmentLifecycleService.temporaryHistory`、`ListingAppointmentLifecycleController`、LR-288/290、KI-352、买方 1.3 与销售 1.2。

## LR-292 补证后回查预约以 Listing 为权威，证明失效拒绝返回

**结论**：`GET /customers/temporary-buyers/{buyerRef}/archived-appointment-history/v1` 从本人临时引用定位当期归档，向 Listing 发送带原经办人 Auth 签名、服务签名、精确分页及证明摘要的独立读取。Listing 按自身原预约和读权限裁决，客户域不跨库、不用缓存或本地实看数字代替预约。

**原因与保证**：远端读取前后核验同一份当前归档证明；远程调用不持客户数据库事务。仅允许 Customer 服务针对明确受众调用，不转发证件、其他经纪人资料或原认证令牌。预约取消仍单独返回，不增加实际带看；对依赖失败不返回伪造空列表。

**代码位置与关联**：`CustomerArchivedAppointmentController`、`ListingAppointmentHistoryClient`、`ListingAppointmentHistoryRpcServiceImpl`、LR-290/291、KI-352。独立列表通过两 JVM 原生 Dubbo 合成联验。签名客户入口、房源真实取消入口、同毫秒分页、访问撤回、远端断开不回空页纳入 CI 门槛；未验证目标环境。

## LR-293 合并时间线按原登记键续页，预约不冒充实际带看

**结论**：`GET /customers/temporary-buyers/{buyerRef}/archived-timeline/v1` 每次使用现行归档证明，读取本人 Customer 实看及 Listing 预约两权威页。保留既有独立入口。事件按原登记时间、来源类型、原编号倒序，内容标明 APPOINTMENT 或 ACTUAL_VIEWING；取消只展示预约现态，绝不生成或计入实际带看。

**原因与保证**：以最后一条真正返回的事件作为全局边界，翻译为每源的独立排他查询；同毫秒优先实看，不跳过尚未返回的同毫秒预约。游标绑定原临时引用；每次重核权限，明示依赖失败，不以部分历史冒充完整。不跨域建立固定快照；新增较新的记录要刷新首页。返回前重核归档证明，不复制、不写业务事实。

**代码位置与关联**：`CustomerArchivedTimelineService`、`CustomerArchivedTimelineController`、原生 Dubbo 演练、LR-290/291/292、KI-352、买方 1.3 与销售 1.2。

## LR-294 逐套实看反馈补正只追加确认版本，不更改发生事实

**结论**：正式买方的已登记行程里，原经纪人（用户和经纪编号都一致，且当前档案归属仍通过）持独立确认权限，可对确切房源明确确认一份完整反馈快照。空白或缺省为未知；客户端若要保留原值，须随快照提交。版本 0 是原登记，版本 1 起为独立、带确认人和确认时间的追加修订。

**根因**：原发生时点曾由 Listing 核验，反馈补正不是带看重登记；原接口、预约、签约状态和需求都不能被反馈改动。锁定当前客户与原记录后校验版本，同一请求回的是原修订回执而不是当前版本。补正不新增带看，不接入统计，也没有额外管理员队列。

**代码位置**：Customer `CustomerActualViewingFeedbackService` 与 `/customers/{buyerId}/actual-viewings/{tripId}/items/{listingId}/feedback/v1`。GET 用原本人实际带看读取权限查当前反馈，POST 用默认不授予的 `customer.viewing.feedback.confirm.own`。

## LR-295 临时实看复用反馈规则，补证关联不迁移反馈所有人

**结论**：临时入口按原临时引用、经纪人用户及经纪编号核权后，复用 LR-294 的确认、版本预期、未知值与原回执规则，并单独绑定临时逐套记录的外键。新确认权限独立且默认不授予，也要求临时买方本人读取权限。

**原因**：补证关联只证明是同一人，不是委托、记录迁移或共享。新的正式档案所属经纪人不能凭关联调用原临时反馈读写；原经纪人通过原临时引用办理，不复制到正式档案，不重写原登记，不增加实看次数。既有归档时间线仍按现行证明读取原历史。

**代码位置**：`CustomerTemporaryActualViewingFeedbackController`、`CustomerActualViewingFeedbackService`。原生 Dubbo 联验先登记临时实看，再验证房源服务停止后仍能补反馈，未改实际发生时点。

## LR-296 逐套反馈历史按版本续页，不把原登记当确认

**结论**：正式和临时入口共享一份反馈历史查询。每页重验买方归属和原办理人，按确认版本倒序，最后一项为版本 0 的原登记；版本 0 没有确认人或确认时间，原登记的经办人和登记时间另外返回。新增补正后，旧的续页不会重复最新记录；刷新首页查看新版本。

**根因**：回看需要区分当时怎么记录和后来由谁确认修改。补证关联不是委托；历史入口不能把临时反馈投影到别人的正式档案，也不能修改原时间线或让预约参与统计。游标限定到原来源、行程和房源，但不能授权读取。

**代码位置**：两个 `.../items/{listingId}/feedback/v1/history` 入口、`CustomerActualViewingFeedbackService`、LR-294/295。仓库只有 Studio 后端，页面未验。

## LR-297 过户退回只处理当前材料版本，不释放签约主位

**结论**：当前有范围的审核员用独立、默认关闭且不默授的过户退回动作，提交确切签约、批准、主位、材料、内容摘要及非空原因。退回追加审计回执，原经纪人和本笔审核员可在当前材料详情回读原因。原单补交使新材料重新待审，原退回回执不变；签约一直处于批准后的办理阶段。

**根因**：退回和批准都先锁同一房源并复核同一材料状态。旧材料即便摘要或回执仍在，也不能再批准；同一退回请求不会给后续材料套用旧决定。未改签约主位、挂牌状态、推荐围栏或通知，只有当前材料合法确认才新增完成事实。

**回退约束**：退回表是增量迁移。启用退回前必须确认目标环境审批服务全部升级；存在当前已退回材料时，回退到不识别退回状态的版本之前，要将过户确认操作双重禁用或撤下其路由，防止旧版批准已退回材料。不能把仅关退回开关当作兼容回退。

**关联**：LR-222/223、KI-307；`ListingTransferEvidenceService`、`ListingTransferCompletionService`，受管迁移 1700/1710。

## LR-298 办理中终止只释放原交易主位，不能重写获批期间

**结论**：仅获当前本笔范围、有独立终止权限且开启试点的审核员，可依据确切原批准、原主位与当前登记修订，明确原因后终止未办结交易。以相同房源锁与过户完成互斥；原登记置取消、仅删除匹配的活动占用，批准、材料、反馈及其他事实保留。终止有独立回执；旧请求即使重放也不查改下一笔主位。

**根因**：办理中终止既不是待审撤回，也不是办结作废，不能制造办结、财务调整、真实通知或候补递补。释放占用不修改挂牌状态或自动恢复预约；当期能否新办仍按现行房源的挂牌与权限校验。只有存在完整终止证据的旧批准才不再冒充活跃批准；该次批准至终止之间仍不能回填为合格实际带看。

**关联**：LR-221/223/297、KI-307、销售 2.3；迁移 1720/1730，无默授。首版不包含实际候补交接或成功后作废，目标环境仍须重启/回退验收。

## LR-299 过户结果按原回执读取，不从材料状态推导

**结论**：审核员可在同一笔签约范围读取过户办结原回执。入口与审批共用当前授权和房源行锁，但不要求确认写权限或启用确认开关；授权已失效即拒绝，获权且未办结才返回 404。

**根因**：材料已提交或签约已批准不能代替真实办结。刷新不应重放确认 POST，也不应回传材料正文、审查理由或证件。回执区分实际过户和确认时点，保留材料版本；此入口不向经营账号赋予审核或读原件权限，不按当前房源状态重算历史。

**关联**：`ListingTransferCompletionController`、`ListingTransferCompletionService`、销售 2.3/3.3、LR-222/297/298；无迁移，目标环境权限及网关仍需验。

## LR-300 待审取消回读原决定，不与办理中终止混用

**结论**：签约详情对仍有读取权的原经办人或房源范围审核员，按房源、签约、原主位及当前修订读取持久取消记录。待审取消返回 `cancellation`，办理中终止返回 `termination`；任一都不会从房源状态或新主位反推。仅有取消写权限不意味着可读取签约详情。

**根因**：刷新需要查看原决定、操作者、理由及时间，而不是重放取消动作。旧登记与新主位可以同时存在，不能以房源 ID 一项决定归属；读取不影响占用、版本摘要、统计或通知。若同一修订同时匹配取消和终止记录，则拒绝给出相互矛盾的结果。

**关联**：`ListingSigningCurrentVersionService`、LR-255/298/299、销售 2.1；无迁移，沿用既有详情权限。

## LR-301 营销候选按实际挂牌筛选，冻结回执保留用途投影

**结论**：签约样板与已成交案例先按现行用途、可信交易事实、当前权限及 `listing_info.status` 缩小结果，再分页。包含和排除重叠时排除优先。在线 v1 候选和点复查以 `actualListingStatus` 表达主表状态；既有 `listingStatus` 仍是用途投影，历史审核和摘要不改。旧提供者未给新字段时保持缺失，不从投影补猜。签约样板和已成交案例旧游标因筛选语义改变须重新查询；在售游标不受影响。

**根因**：过户成功不是挂牌主表写入。在凭证仍有效时，同一已成交案例可有挂牌 `ON_SALE`、用途投影 `SOLD`；不因此恢复搜索、预约或带看资格。若改写冻结审核中的状态口径，老待审材料会和新复查结果冲突。

**位置**：`ListingMarketingCandidateService`、`ListingMapper`、`ListingMarketingCandidatePage.Item`。关联 KI-355、LR-221/222、营销 2.4；不修改交易、营销历史或授权规则。

## LR-302 交易找回按房源和原经办授权，不以签约 ID 当凭证

**结论**：本人经办清单按当前房源归属、签名经纪身份和原经办人先过滤后分页，游标锚点也必须是此人同房源的历史。只返回签约 ID、当前签约状态、修订及受限过户进度。获权查看签约不意味着可获知材料；过户进度另复核本人材料权限、当前挂牌条件、原业主绑定及原审批/主位。确认状态仅取确切当前材料的办结回执。

**根因**：刷新或丢回包后不能要求记住签约 ID；旧取消也不能定位成后来生效的记录。清单不等于原件、管理员审核清单或真实经营统计。

**位置**：`ListingOwnSigningHistoryService`、`ListingTransferEvidenceService`；关联 LR-299/300 与销售 2.1/2.3。无迁移，不改变写入、审核及历史授权。

## LR-303 房源真实性可逐房委派，不授业务管理员标识

**结论**：原管理员路径不变。普通审核员只在 `listing.application-review.grants[].delegated=true` 且精确动作、审核人、房源和当前负责人都匹配时，可读该申请并批准/退回该申请。委派只支持已绑定的当前用户负责人，不能自审、不接受存量经纪 ID。既有范围缺该字段即关闭，省略不扩权。写入与重放在原锁内重新鉴权，不改普通房源读取、签约、过户或用户管理。

**根因**：Auth 的操作权限不能替代资源范围；管理员标识也不应授给只做真实性审核的人。明确逐项委派可以兼容现有范围和事故回退。

**位置**：`ListingApplicationReviewAuthorization`、`ListingApplicationService`；关联 LR-197、KI-354。

## LR-304 真实性审核按专项队列与签名公司分派，不逐房授权

**结论**：新申请冻结 Auth 签名的 `COMPANY`（仅已绑定当前负责人的房源）。真实性审核员有精确 `listing.application.review`、签名同一公司且该公司的队列显式启用时，可从 `GET /listings/application-review/queue` 按受权范围找回待审申请，无需逐房配置；公司直属门店可共享公司审核部。审核员自己申请/经办的房源、归属已变、其他公司和动作不匹配一律不进入队列。读取、决定、重放均复核；决定仍绑定当前房源、确切申请及送审版本。

**根因**：权限分给业务岗位，不应手工跟单；但客户或房源 ID 本身不是组织归属。旧申请没有提交时的可信公司，不用今日组织或默认租户补猜，也不改写已批准记录。逐房范围仅兼容现有历史/试点合同，不是新队列前置条件。公司身份由可信主归属导出，不接受 HTTP 自填。

**位置**：`ListingApplicationStore`、`ListingApplicationService`、`ListingApplicationQueueController`；受管迁移 1740；关联 LR-303、KI-354。此路径只覆盖房源真实性，签约、过户不互授。

## LR-305 签约待审按正式登记的公司进队，批准不改变挂牌或过户

**结论**：只在正式登记、当前负责人绑定成立时冻结 Auth 签名公司，草稿不进队，历史不回填。公司须明确启用签约队列；审核员须持同公司签名身份和准确签约读取权限。队列只给在售房源当前主位的待审登记，不外露敏感材料。批准同时需批准权限和现有写开关，并必须绑定送审修订、有效事实修订、原主位及摘要。禁止自审、跨公司、跨专项，撤权后不可用旧请求重领回执。

**根因**：岗位能处理同公司申请，但不能仅凭一张历史凭据写当前主位。签约批准不是过户完成；既有逐房管理员路径只保留兼容，不扩大其他动作授权。

**位置**：`ListingSigningRegistrationService`、`ListingSigningCurrentVersionService`、`ListingSigningApprovalService`、迁移 1750。关联 LR-255、LR-304、KI-354。退回、取消见 LR-306；过户队列见 LR-307。

## LR-306 签约退回保留本笔主位，取消只释放本笔主位

**结论**：两个动作复用冻结公司、经纪人和房源当前业主绑定，不复用批准动作或逐房范围。队列路径仍须有签约读取权，并分别持 `listing.signing.return` 或 `listing.signing.cancel`。退回只推进当前待审版本，补正沿原主位重新入队；取消只作用于未批准版本，使用房源、签约及主位三者精确删除。重放在锁内先查当前权限，即使有旧回执也不得影响后来签约。

**根因**：专项分派不等于整域管理员；退回是更正，不是让出房源。已批准后的终止属于另一流程，不能由未批准取消入口处理。

**位置**：`ListingSigningCurrentVersionService`、`ListingSigningReturnService`、`ListingSigningCancellationService`；关联 LR-305、KI-354。不新增数据库迁移。

## LR-307 过户待审按独立专项授权发现，不借签约审批权限

**结论**：只有同一启用公司持精确过户读权限的人，可发现已批准签约下仍匹配当前主位、归属和批准版本的最新待审材料。公司沿用正式签约冻结的可信范围；未冻结的历史不猜补。自审、跨公司、跨专项、退回或办结均不进入待审队列。列表只返回定位与版本，正文另经锁内授权点读。队列和点读不授过户决定；确认和回执另见 LR-308。

**根因**：签约正式登记提供原始组织范围，但签约与过户由不同审核业务经办。列表不是授权凭据，旧材料或旧游标不得绕过当前范围；不改原登记、既有权限或交易事实。

**位置**：`ListingTransferReviewQueueService`、`ListingTransferCompletionService#review`，关联 LR-305/306、KI-354。无迁移。

## LR-308 过户确认只写一次，回执不依赖仍在待审队列

**结论**：公司过户确认独立需要读权限、精确确认动作和确认开关。先核原可信公司、当前经办和业主、同笔批准及主位，再判待审材料的提交号、材料版本与摘要。成功只新增一份办结回执，不改挂牌、签约批准或主位。仍在授权范围内的同请求可重领原回执，不依赖已出队材料；GET 办结回执只需过户读权限，未办结 404，撤权 403。

**根因**：初次办理和重试不是同一状态判断。若将回执访问绑在待审状态，成功后丢响应就不能对账；若将重试绑在历史权限，撤权后会泄露结果。退回另见 LR-309，终止独立，见 LR-310。

**位置**：`ListingTransferReviewQueueService`、`ListingTransferCompletionService#confirm/#completion`；关联 LR-307、KI-354。无迁移。

## LR-309 过户退回不放弃签约主位，补件按新版本重回待审

**结论**：过户退回需独立退回动作、独立开关、精确过户读取和同公司批准范围。首次只可退回当前待审且批准号、主位、提交号、修订和摘要均一致的材料。写入退回回执，不改签约批准或主位。原经办人按当前修订补件后，只让新版本进队；旧退回请求仅回读原回执，当前权限未通过时不返回。

**根因**：材料需补正不等于交易取消。重试既不能放开归属，也不能把较新的待审材料退回；终止释放主位是另一个权限和状态流。

**位置**：`ListingTransferCompletionService#returnEvidence`、`ListingTransferReviewQueueService`；关联 LR-307/308、KI-354。无迁移。

## LR-310 过户终止只释放本笔主位，历史回放不依赖新主位

**结论**：过户终止独立要求过户读、精确终止权限、终止开关及同一公司范围。首次终止仅接受原批准、原主位和当前修订完全匹配且未办结的签约；同一事务释放本笔主位、写终止回执，原批准和材料不改。终止后只允许原操作者按当前权限及历史批准、主位、修订和原请求精确回放；不读写之后的主位。旧逐单管理员路径仍按原范围兼容。

**根因**：不能用活动主位判断已终止记录的回执权限，也不能只凭请求号返回历史决定。终止不是材料退回，也不能撤销已完成的过户。

**位置**：`ListingTransferReviewQueueService#canReplayTermination`、`ListingTransferCompletionService#terminate`；关联 LR-307/308/309、KI-354。无迁移。

## LR-311 双经纪协作不是档案授权，也不是签约主位

**结论**：双经纪第一段仅有独立邀请记录。新入口不信任客户端公司和客户 ID，不从管理员位推断权限。Auth 在受控写锁内核对真实签名请求、双方当前组织、版本及精确动作，给 Listing 一个绑定房源、相对方、请求摘要和随机数的短期签名证明。只有指定的两位经纪可点读最小字段；过期、撤权、改绑或老挂牌版本不能用于后续动作。

**根因**：同店、知道记录号、曾经有权限或单方核身，都不等于当前交易两侧身份。邀请不应同时修改房源归属、买卖方档案或独占主位；正式签署需要后续两侧各自确认和原子登记。锁内只复核短期证明及本域绑定，不等待 Auth 网络。

**位置与关联**：`AuthAuthorizationRpcServiceImpl#checkSigningBrokerPair`、`SigningBrokerPair`、`ListingSigningBrokerPairClient`、`ListingSigningCollaborationService`、迁移 1760／1770；销售 2.1、LR-254/305、KI-357。

## LR-312 买方确认冻结一侧事实，回查不复活旧身份证明

**结论**：只有精确受邀经纪以本人接收、确认和核身权确认当前协作；Customer 只读当前平台用户所有的有效正式买方核验。Listing 锁房源和本笔后复核版本、时效和归属，只追加一份买方确认。重复写入和本人无请求号回查都会重新核对同一核验号及身份修订；权限、归属、版本或核验变化，历史不修改且不能回作当前有效确认。

**根因**：同一签约协作不能被看作双方档案开放。仅有回执不证明当前身份，单侧确认也没有完成交易或取得主位的含义。Customer 和 Auth 调用均在 Listing 锁外；正式登记仍须重新核对两侧有效身份。

**位置与关联**：`ListingSigningIdentityRpcServiceImpl#checkOwnBuyer`、`CustomerIdentityAttestationService#requireOwnBuyerForVerifiedCollaboration`、`ListingSigningCollaborationService#confirmBuyer/#readBuyerConfirmation`、迁移 1780／1790；销售 2.1、LR-311、KI-357。

## LR-313 卖方独立确认必须由挂牌绑定取业主

**结论**：卖方独立确认不接收业主档案号；从挂牌当前绑定上取业主，并验证同一原经办、签名公司、挂牌与协作版本。Customer 只核此人经办的有效 `OWNER` 档案；卖方回执不读买方。两侧复用锁顺序和版本规则但操作、证明与确认记录独立，只有原确认人可回查有效的本侧回执。

**根因**：两位经纪分别确认身份不等于开放互读，也不等于签约、占主位，或者在正式提交时双方身份仍未变化。把旧确认当作现时有效会跳过撤权、改绑或更正后的复核。

**位置与关联**：`ListingSigningCollaborationService#confirmSeller/#readSellerConfirmation`、`ListingSigningIdentityRpcServiceImpl#checkOwnSeller`、`CustomerIdentityAttestationService#requireOwnSellerForVerifiedCollaboration`、迁移 1800／1810；销售 2.1、LR-311/312、KI-357。

## LR-314 两份单侧历史不能代替同笔双方现时资格复核

**结论**：原卖方以精确复核权发起，Listing 从本笔存档读取两侧核验和确认的绑定。Auth 现查两人的具体操作、启用状态和组织，为本笔确切元组签短授权。Customer 必须验明这个狭窄用途和 Listing 服务签名，再对照两侧当前归属、角色及核验修订。Customer 回执绑定本次请求和期限，Listing 锁内复核当前状态，外部只得布尔式业务结论。

**根因**：已有单侧回执可能在撤权、换绑、资料更正后留下；服务器既不能将它们当作现时真值，也不能为复查把对方登录凭据、档案或广域浏览权限交给卖方。当前读取不创造跨域原子能力，正式登记仍须重新执行复核，锁内写本笔与唯一主位。

**位置与关联**：`SigningRegistrationQualification`、`AuthAuthorizationRpcServiceImpl#checkSigningRegistrationPair`、`ListingSigningIdentityRpcServiceImpl#checkRegistrationQualification`、`ListingSigningCollaborationService#recheckRegistration`、迁移 1820；销售 2.1、LR-311~313、KI-357。

## LR-315 协作登记和挂牌主位必须同一次原子写入

**结论**：双侧证据在当前写请求内独立复核，签名卖方填报双方已经签署的事实。持挂牌锁后重核协作和同版本证据，依序写入审核兼容技术草稿、登记、主位与协作消费关联，同事务回滚。跨协作复用挂牌主位唯一约束；旧请求仅在精确绑定和内容一致时回原收据，不触碰后来主位。

**根因**：单侧身份确认不能当作双方同意条款、预检不能当作登记票据、创建草稿不能占主位。独立审核与取消须继续对着既有签约号与精确主位工作；老单经办补正不可借权改双经纪登记。

**位置与关联**：`ListingSigningCollaborationService#register`、`ListingSigningRegistrationService#persistPrimary`、迁移 1830／1840；销售 2.1、LR-311~314、KI-357。

## LR-316 专项退回后冻结候选快照，不改变现行登记

**结论**：原卖方只有在本笔、原主位、同挂牌归属及精确专项退回版本仍有效时，才可追加拟补正快照。原两位经纪须各自持精确查阅权，只看当前共同条款；历史快照不复活，取消/批准/改绑后不能继续。旧正式声明、历史版本和主位不被改写。

**根因**：专项退回提供补正机会，不是授权释放主位或接受新条款。冻结的候选内容和已提交的证据是不同事实；后续须两侧分别确认同一版本，再持当前资格正式再提交。

**位置与关联**：`ListingSigningCollaborationCorrectionService`、`ListingSigningRevisionJournal`、迁移 1850／1860；销售 2.1、LR-311~315、KI-357。

## LR-317 双侧补正确认只属于本人及同一冻结内容

**结论**：从已登记双方取本侧档案，用具有确切补正确认权限的人做新核验。Customer 的请求签名绑定签约、退回、候选快照、版本和摘要。挂牌锁内重核仍是当前快照及内容无变化，一侧至多写一份；回查只给本人且核验仍须有效。共同状态只表示两侧有记录，不能作为再次提交时的现行授权。

**根因**：确认金额的候选快照不是临时草稿文本，不能把旧确认搬到新金额、新版本或新经办人。双方自己的证明不应被交给对侧，确认也不能替代变更正式签约登记及主位的原子守卫。

**位置与关联**：`ListingSigningCollaborationCorrectionService#confirm/#readConfirmation`、`ListingSigningIdentityRpcServiceImpl#checkOwnCorrectionParty`、迁移 1870／1880；销售 2.1、LR-312~316、KI-357。

## LR-318 双侧补正正式再提交只推进原主位的当前待审版本

**结论**：当前挂在同一签约和主位上的退回修订、最新快照及两侧独立确认共同构成可补正对象；两侧存在确认记录不代表此刻仍有资格。原卖方在本次写请求经两个服务重新核验双方权限及确切身份后，才可推进并追加不可变的提交历史。

**根因**：首次登记凭据不含本笔退回事件、补正快照及补正权限。复用旧声明或只检查两条确认将绕过权限变化和同版约束；重新登记则会扭曲主位与历史。短时跨服务结论与房源锁内数据校验缺一不可，重复只在原待审版本读回，不能恢复已释放主位。

**位置与关联**：`ListingSigningCollaborationCorrectionService#resubmit`、`SigningRegistrationQualification.CorrectionRequest`、`AuthAuthorizationRpcServiceImpl#checkSigningCorrectionPair`、`ListingSigningIdentityRpcServiceImpl#checkCorrectionQualification`、迁移 1890；销售 2.1、LR-315~317、KI-357。

## LR-319 独立签约审核排除双经纪的两个实际参与人

**结论**：公司专项范围仍按登记落库的公司和当前房源归属核验，但同笔两个经纪均不进入其审核队列，也不能借兼任的专项角色或旧逐房管理员授权，读取审核详情、批准、退回或取消本笔。原卖方经纪以本人经办权读登记不受影响。

**根因**：双经纪登记的操作者只记了卖方；把「非登记操作者」当成独立审核人会漏掉买方。协作消费关联保存了两个稳定平台主体，以它排除利益冲突，不按现时门店、角色名或请求中的经纪人字段猜测。

**位置与关联**：`ListingSigningCurrentVersionService#reviewQueue/#canReviewCompany/#canReview`、`ListingSigningReturnService`、`ListingSigningCancellationService`；销售 2.1、LR-315~318、KI-359。保留旧单经办的专项作用域和既有审批开关。

## LR-320 过户专项分权，且同一笔的双方经纪均不得自审

**结论**：过户审核权限独立于签约审核。过户公司队列、游标、材料详情、确认、退回、终止及历史回执都从同笔正式登记的双侧绑定排除参与人；旧逐笔兼容授权同样不能覆盖此规则。原经纪还可通过本人入口报送材料。

**根因**：正式登记的操作者记的是卖方，不能仅凭登记操作者之外推断审核独立。过户以最新范围内的确切报送版本做决定；签约批准、单方提交或材料退回还不是过户完成。

**位置与关联**：`ListingTransferReviewQueueService`、`ListingTransferCompletionService#authorizeLegacy`、`ListingSigningCurrentVersionService#COLLABORATION_BUYER_EXCLUSION`；销售 2.3、LR-319、KI-360。

## LR-321 营销交易依据独立于旧在售 A2A 快照

**结论**：`listing.marketing.trade-source.check@1.0` 独立校验确切用途、房源版本和签约批准／过户办结依据；旧 `listing.snapshot.read@1.0` 根形状、路由和依赖指纹不变。新动作只认本人平台归属与本次精确委派的 `listing.read`，同时检查同一签名主体的 `marketing.draft.write.own`，不接受全量读当作本人读。

**根因**：在售状态和挂牌快照不能证明交易办结，也不能提供素材授权。独立只读响应只返回最小依据和真实挂牌状态，不透出双方档案和原材料；仍具资格但已换版本时失败并要求重新取证，资格不存在或越权则统一不可用，不能借错误区分他人的房源。

**位置与关联**：`listing-actions.schema.json`、`ListingSnapshotWorkflowHandler`、`ListingBusinessSourceService#checkWorkflowTradeSource`、`WorkflowContractRegistry`；营销 2.4/3.2/3.3、KI-355。只接收单笔复核，不注册样板或成交案例的素材动作，不自动改造现有 Supervisor 工作。

## LR-322 交易草稿来源预检必须双向夹读，不能充当送审凭据

**结论**：Supervisor 的只读资格复核先由 Marketing 从本人当前准确草稿读取冻结来源，再由 Listing 对该依据复核，随后用同一草稿 ID、修订和摘要回读 Marketing。各次请求独立由已绑定的本人会话签名。客户端只提交草稿版本，不自报用途、事实或审核结果。

**根因**：浏览器旧候选、缓存、模型输出以及在核实途中已变更的草稿都不能作为当前记录。只读结果时刻之后仍可能变更，所以不发可复用凭据、不推进送审；正式写入仍须在原域对确切修订和权限作原子检查。

**位置与关联**：`SupervisedTradeSourceController`、`SupervisedWorkflowTransport#checkTradeDraftSource`、`MarketingDraftWorkflowHandler#readTradeSource`、`TradeMarketingDraftService#readWorkflowSource`；营销 2.4/3.2、LR-321。

**写入验收边界**：现有 v2 正式送审从当前草稿取签约或办结依据，重新调用 Listing 点复核，再在同一草稿头锁内校验修订及摘要。用实际隔离 Listing 提供方触发用途失效及挂牌换版后，验证不新增送审、决定或旧在售审批；相同已提交请求仅回读旧回执。只读预检的 HTTPS 证据单独验收，两者还不是同一条 Studio 操作链，也不是跨域数据库原子提交。

## LR-323 草稿续作按原房源精确重取，不复用整页候选或旧审批

**结论**：`TradeMarketingDraftService#continuation` 前后读取本人当前确切草稿，仅在同房原用途不存在时尝试从样板查成交案例。Marketing 签名复用 Listing 候选 RPC 的受限精确分支；提供方核对本人营销草稿权、本人房源读权和平台账号归属，不接受全量范围或旧经纪号回退。

**根因**：版本冲突不能用旧凭据重试；资格不存在、房源不再归本人与外部依赖故障也不应混用。续作只投影准确新依据，不更新原修订、素材或审核。经纪人显式另存且重新送审时，原写端独立复核。

**位置与关联**：`TradeMarketingDraftController#continuation`、`MarketingCandidateReadClient#findOwnTradeListing`、`ListingBusinessSourceRpcServiceImpl#marketingCandidates`、`ListingMarketingCandidateService#findOwnTradeListing`；营销 2.4/3.2/3.3、LR-321/322。

## LR-324 图文去识别是人工内部记录，不是对外用权

**结论**：内部确认只接收本人明确勾选、确切图文包及预览字节摘要。服务端复用拒绝分支的草稿、图库当前版、冻结图和房源闸门，和退回共享本人草稿头锁。原图文包只接受一个当前决定，旧回执重放不推进新版本。

**根因**：人工去识别确认既不能推导逐图公开许可，也不等同已有纯文案批准。独立可追加表让旧版本继续读旧退回格式；混跑旧写入实例不是互斥保证，切换须先统一退回写入版本。历史有退回时，查询始终优先呈现退回，不对外发消息、不写发布计划。

**位置与关联**：`TradeMarketingImageFindingService#confirmInternal/#useStatus`、`TradeMarketingImageCandidateService#checkPacketForInternalReview/#lockCheckedPacket`、受管迁移 1900，营销 3.3、LR-322。

## LR-325 图文待审先扣除已办和旧版，再分页与点查

**结论**：图文待审按本人、现行修订、确切图库版和未决定条件在同一查询内先过滤。列表只返回定位引用，不载原件、图版坐标、素材授权或发布能力。打开一项时对冻结带标字节和 Listing 当前依据逐条点查。

**根因**：先分页再排除旧记录会漏掉排在它们后面的有效待办；每次列清单逐条调用远端既损害分页一致性，也把读操作误作可提交凭据。另设就绪读取仍不写状态，正式决定独立复核，历史点查保持稳定。

**位置与关联**：`TradeMarketingImageFindingService#pending/#readiness`、`TradeMarketingImageCandidateService#checkPacketForInternalReview`；营销 1.3/3.3、LR-324。

## LR-326 图文换图候选只认同房本人当前可核版本

**结论**：旧包换图选项是只读。先以当前稿和确切包查 Listing 权威用途，仅当原图已不再满足现行条件时，按本人、同房、独立生成和图库当前可核初版分页返回候选。已成为历史的包不能为当前草稿发起续作。

**根因**：图库升版不自动证明该版具有原始来源或本次营销用权；仅凭旧图 UUID 直接带入新版本可能绕过预览及复核。另存、选图、冻结与送审复用原正式入口，旧包及其内部决定不改。

**位置与关联**：`TradeMarketingImageCandidateService#replacementOptions/#verifyImage`、`TradeMarketingDraftService#save`，营销 3.3/3.9、LR-324/325。

## LR-327 原退回与新稿来源是两份独立证据

**结论**：本人从准确的图文退回，可显式提交同房当前营销候选另存固定文案；可保留原用途刷新版本，或在权威办结后由样板转案例，不可降回样板。锁内复核原退回、原稿摘要及仍为草稿头；当前用途及事实引用由 Listing 独立点核，正式重审时再次核对。

**根因**：退回决定说明上一版为什么失败，不能证明下一版仍有相同用途，也不能覆盖变化后的挂牌或办结事实。原图、原价和审核不能继承；另存只追加一份关联的新稿，不改历史、不授发布权。

**位置与关联**：`TradeMarketingDraftService#reviseFromFinding/#save`、旧包 `use-status`、LR-323/324、KI-361，营销 3.2/3.3。

## LR-328 纯文案退回理由随确切决定保存，不进入工作台列表

**结论**：新退回只接受非空简短理由，与本版本的决定同事务入账并纳入幂等摘要。只向对应权限主体的确切决定回执投影正文；旧决定可以无理由，按原请求原样重放。批准不接受理由，新修订不继承决定。

**根因**：待办列表和事件用于定位，不应用于传播私人意见。旧决定若回填猜测内容或按新摘要重算会改变历史与重放语义。独立的加表迁移让旧应用继续按原表读取；切换时先迁移，再统一退回写端，混跑时旧实例仍可能生成无理由旧格式。

**位置与关联**：`TradeMarketingDraftService#decideReview/#readDecision`、迁移 1910，营销 3.2、KI-362。

## LR-329 明确用 AI 图证明房况时，与命题语序无关

**结论**：现行审核和发布继续复用同一文案检查；「实际户型以图二为准」和「图二反映本房实际户型」同样拒绝。单纯描绘构想或说明「以现场实际房况为准」不因含有房况词而被拒绝。

**原因及位置**：标识说明图片来源，不允许把它用于证明实际房况。规则只拦明确措辞，不替代确切渠道证据及语境审核。见 `AiImageClaims#misrepresents`、LR-224/248、KI-363。

## LR-330 Supervisor 点查交易待审不创建原工作映射

**结论**：使用独立签名只读动作，按本人当前稿 ID、修订和摘要逐项回读；只指向已主动送审且无决定的准确审核号。现行未送或已办不返待审号，旧稿冲突，无权拒绝，不投影退回理由。查询不声明房源仍然可批，不生成业务运行或审批。

**原因及位置**：两版工作流的任务 ID 和数据源独立，没有可靠映射。把查询时产生的短期签名执行 ID 当成业务任务，会让重试挂到不存在的业务记录。见 `SupervisedTradeSourceController#pendingReview`、`MarketingDraftWorkflowHandler`、`TradeMarketingDraftService#readWorkflowPendingReview`；营销 1.3、3.1。

## LR-331 图文待审点查不是现行批准资格

**结论**：Supervisor 图文点查复用 Marketing 清单的本人、当前稿、图库和未办条件，另要求精确包与冻结预览摘要，按实际字节校验。返回前复核包仍未办且草稿仍是同一版本。仅返回状态及原包标识，不返图片、审核意见或其他动作权限。

**原因及位置**：清单不逐条跨域取证，准确包仍须与正式去识别复核、当前房源资格区分。用旧工作 ID、空图或已答复包替代真实待审会让不同操作混淆。见 `TradeMarketingImageFindingService#readWorkflowPendingImage`、独立签名动作、LR-325/330。

## LR-332 从原在售工作回看转换只认实际保存引用

**结论**：从 Supervisor 本人原工作取当前草稿引用，或者按该工作已落账命令的准确回执取历史引用。Marketing 再核同人原稿、原版本和摘要，分页读转换结果。当前 v2 审核单独标记，历史只记结论。查询返回前复核原引用，避免慢响应挂在已换版的工作上。

**原因及位置**：同房不等于同稿。不能用房源号猜原工作，也不能沿用旧批准或客户端提供的摘要。见 `SupervisedTradeConversionsController`、`SupervisedDraftCoordinator#tradeConversionOrigin`、`TradeMarketingDraftRecoveryService#readForWorkflow`，营销 3.2。

## LR-333 原在售审核显式改作样板与自动批准是两回事

**结论**：原审核因房源不可选返回的动作仅表示可由本人主动申请续作，不断言签约。Supervisor 从原审核回执取准确旧稿；Marketing 从旧稿持久记录取同房，签名查本人样板资格并独立点核，锁内重查旧稿头。成功只存新私稿及原稿关系，普通下架不落稿，依赖失败不降为可换稿或批准。

**原因**：通用「不可选」可能是普通下架、签约获批、已成交或归属变化；只有当前 Listing 权威事实可以分出样板。Marketing RPC 使用原 A2A 委派已签名的本人身份和新鲜度，不伪造 HTTP 身份。成功幂等键绑定原运行与原修订，不随挂牌变化重算，已落账后可重取原回执；不恢复旧审批，不触发送审或外发。未落稿的否定不重试为写操作。

**位置与关联**：`SupervisedDraftCoordinator#tradeShowcaseOrigin`、`SupervisedTradeConversionsController#createShowcase`、`TradeMarketingDraftService#fromSaleShowcaseWorkflow`、`MarketingCandidateReadClient`；营销 3.2、LR-332、KI-365。

## LR-334 成交案例逐图用权独立于去识别确认和在售许可

**结论**：固定部门渠道的独立授权员核对证据引用后，才可为当前成交案例的准确冻结包记一项图权。记录绑定原稿版本、预览字节、准确图版与去识别回执，以及目标账号绑定；图片须是可核的独立生成图，原件和过户材料没有入口。本人作者不能自授。使用独立 `TRADE_COMPLETED_CASE` 用途及冻结包摘要，旧在售、图库共享和衍生权不能代替。

**原因**：有权管理原资料、已去识别、用途或同一间房均不等于对某渠道的公开权。复用部门账号授予和撤回账本，不改既有在售的判定；锁顺序为账号、渠道、专项及稿主授权、草稿头、素材及权利。同号重试只读回原决定；撤回或错账、错图、错绑定拒绝，不能用另一项权利覆盖固定选择。冻结后的逐图权限检查不再向房源取报价或原件。授权记录不自动鉴真外部证据、不生成最终发布批准或执行渠道投递。

**位置与关联**：`TradeCaseImageRightSubject`、`DepartmentPublicationAuthority#approveCaseImage/#requireCaseImageRight`、渠道授权 HTTP、KI-366、营销 3.3。

## LR-335 成交案例终审绑定正文用权、逐图用权与去识别后的确切组合

**结论**：只由当前部门渠道的独立授权员显式批准确切冻结图文。正文许可有独立类型与失效时间，不把图片 ID 当文字凭据；终审保存账号绑定、固定正文摘要、预览摘要、事实凭据摘要和两个用权 ID。不能要求同版旧文案批准，因为纯文案和图文是互斥路径。

**根因**：逐图有权不代表正文有权；单独素材去识别也不代表最终图文放在一起时不会泄露。权限、版本和两份凭据都在同一事务重新锁定，撤回或到期后重放旧请求不能变成批准。终审表示内部批准，不赋予渠道调用权。

**位置与关联**：`DepartmentPublicationAuthority#approveCaseBody/#approveCaseFinal`、迁移 1920、LR-334、KI-366、营销 3.3。逐图旧授权须按新请求补足有效期才可进终审；外部许可主动复查及实际派发仍待接入。

## LR-336 成交案例准备只重验已审组合，不生成可派发计划

**结论**：原经办人以确切终审回执运行准备复查；同账号、同现行绑定、同稿/版本/预览/成交事实及终审携带的两份用权都必须匹配。客户端不能把已撤权的终审改绑到新许可；即使换证也需要新审核。

**根因**：存在审批历史不等于现在仍可发布。准备路径与审批复用用权校验，在同事务锁现行渠道、稿及权利；返回的通过状态不是发送凭证，不写入在售计划、请求或 outbox，也不读取房源当前价格或下架状态。

**位置与关联**：`DepartmentPublicationAuthority#prepareCasePublication/#requireCurrentCaseRights`、渠道准备 HTTP、LR-335、KI-366、营销 3.3。真正派发时须重用该边界并确保外部许可无从核实时不出站。

## LR-337 成交案例首发核验与实际投递严格隔离

**结论**：真实入口要求经办人主动确认，外部核验必须对应确切现行组合并短期有效；外部核验不占稿件和渠道锁，返回后事务内重查同一组事实及两份用权，防止在核验间隙撤回仍出站。

**根因**：准备通过、历史终审与授权人登记的引用均不是实时许可结果。任一许可无法读取、已撤回、过期或指向其他组合都拒绝；已核验的旧组合不能代替新版本。现在仅有记录型隔离探针，独立去重台账不进入真实发布、扫码、重发或经营统计，未注入探针的生产面保持关闭。将来真实接入须增加独立持久化派发认领、结果未知核对和实际渠道适配，不得把模拟记录当真实凭据。

**位置与关联**：`CaseFirstSendWorkflow`、`CaseFirstSendController`、迁移 1930、LR-335/336、KI-366、营销 3.3。

## LR-338 成交案例只恢复确切待登录的原首发

**结论**：只有首发明确等待登录时才创建两分钟有效的独立登录记录。控制端显式恢复要绑定原账号、经办人、命令、确切终审、版本和尝试号；可信探针重新核验登录、两份许可及到期，完成后锁定校验并只消费原等待一次。

**根因**：没有发帖的登录等待与已尝试但结果未知是两件事。未知结果不能回到待登录或被重发，已有登录也不代表用权仍有效。两次操作间从未放弃对当前稿和权限的校验，客户端不能补写成功、凭证或替换发帖内容。

**位置与关联**：`CaseFirstSendWorkflow#resumeAfterLogin`、`CaseFirstSendController`、受管迁移 1940、LR-337、KI-366、营销 3.3。生产没有真实二维码、登录核验或外发适配器。

## LR-339 成交案例重发必须独立核实原尝试未发

**结论**：先校验当前用权和原尝试身份，再由可信查询确认原尝试未发；两份核验均须短时有效。回到发送事务重新锁定同一账号、稿、终审、权利和原尝试，保存独立重发与核验引用。

**根因**：登录等待从未开始发送，超时或结果未知也不能当未发。明确已发、错尝试、状态不明、核验失败及期间撤权均不能投递；后续重发不覆盖原记录。每一原尝试只允许新增一笔显式重发，重复请求最多回读相同历史结果。

**位置与关联**：`CaseFirstSendWorkflow#resendAfterVerifiedNotSent`、重发 REST、受管迁移 1950、LR-337/338、KI-366、营销 3.3。生产核验、真实渠道及扫码仍未启用。

## LR-340 原在售工作显式送审时只消费同源已保存的转换稿

**结论**：另存只保存，用户明确选中一个准确转换稿并确认后，Supervisor 对原工作来源和确切稿签发新提交动作；营销域再核对不可变来源和当前稿，使用签名房源复查，写入既有纯文案审核账本。不继承原稿审核，也不批准、发布或复制素材。

**根因**：持有同一房的另一个稿号或已有原工作页面均不是提交凭据；使用本人且准确的原稿来源和当前版本双约束。原账本命令重放只能返回同一提交回执，待审是否存续仍从现行清单核实。图文包和纯文案都锁同一稿头，有任一已冻结审核就不能另走第二条路径。

**位置与关联**：`SupervisedTradeConversionsController#submitReview`、独立契约 `marketing.trade-draft.sale-conversion.submit@1.0`、`TradeMarketingDraftService#submitWorkflowConversion`；营销 3.1、LR-333/335，无新增迁移。

## LR-341 原在售工作的带图送审复用已有冻结账本

**结论**：只接受原工作中同源已保存的确切转换稿，以及该修订自己的当前图片候选。明确确认后由独立 A2A 调用既有渲染、权威来源回查、稿头/图版核对和去重写入，不另外造一个只读或审批账本。

**根因**：候选号不等于当前图版，预览摘要也不能由客户端代签。外部读取结束后重新对比锁内状态，既避免过时预览入审，也保留先前幂等回执；不能用送审回执猜测当前是否待审。

**位置与关联**：`SupervisedTradeConversionsController#submitImageReview`、`marketing.trade-draft.sale-conversion.submit-image@1.0`、`TradeMarketingImageCandidateService#submitWorkflowConversionPacket`、LR-340、KI-367、营销 3.1；无迁移、无真实发布。

## LR-342 原工作同页待审只投影本次仍开放的账本记录

**结论**：显式打开待审数组时，原工作解析确切已保存来源，再以独立审核委派一次查询营销账本；图文复用现行待审队列的图库版、当前修订和未办结条件，不逐条查房或读取原图。纯文案另列当前开放的审核号，不把纯文案历史审核号当待办。

**根因**：提交回执或旧图包存在并不代表现在仍可办理。区分原列表字段、历史回执与当前待审；原 v1 兼容动作的请求、结果 schema graph 和指纹不变，扩展投影按实质权限要求另签。任何审批动作仍须独立重验。

**位置与关联**：`TradeMarketingDraftRecoveryService`、`marketing.trade-draft.sale-conversions.read-with-pending@1.0`、原工作 `/trade-conversions`、LR-340/341、营销 3.1、1.3。未连接 Studio/交接/统一 SSE。

## LR-343 原营销任务的纯文案办理仍由唯一审核账本落决定

**结论**：原工作只允许显式批准内部纯文案或要求修改；审核权、原任务同源、稿件当前修订、正文摘要和审核号同时成立才可首次落账。批准不授予发布权限，退回意见与决定同事务保存。

**根因**：原工作里的待审只是现态投影，不是可执行的授权凭据。同房其他稿件、已关闭旧审核、退回后的新稿都不能继承决定。首次写入前在锁外核验权威房源，锁内复验原工作来源和准确版本；重复请求只回原决定，不改写意见，也不因房源服务暂时不可用而重新落账。

**位置与关联**：`SupervisedTradeConversionsController#decideReview`、`marketing.trade-draft.sale-conversion.decide@1.0`、`TradeMarketingDraftService#decideWorkflowConversion`、LR-340/342、营销 3.1。图文办理、交接、Studio 均未由此验收。

## LR-344 原营销任务只退回确切现行图文包

**结论**：本人从原任务显式退回时，复用图文退回账本。锁外核验冻结预览及权威房源，锁内校验同源、当前稿、图版和待审状态；新请求不能覆盖已退回或已内部确认的包。

**根因**：待审列表不是批准或退回凭据。即使同房，其他原任务、旧稿或替换图片也不能使用旧包。原请求重放只找回同一退回原因和回执，已关闭记录保留历史，不恢复待审、不授予发布权。

**位置与关联**：`SupervisedTradeConversionsController#returnImageReview`、`marketing.trade-draft.sale-conversion.return-image@1.0`、`TradeMarketingImageFindingService#requestWorkflowChanges`、LR-341/342/343、营销 3.1。原任务图文内部确认、交接及 Studio 尚待验收。

## LR-345 原任务的图文内部确认不授予发布权

**结论**：只在经授权的人明确确认已检查去识别后，才从原任务办理确切冻结图文包的内部确认。锁外核对当前房源和预览，锁内再次核对同源、当前稿和图版、预览字节与是否已退回或确认，使用既有确认账本。

**根因**：读取待审或内部确认不能推导可发布；退回与内部确认共用同一稿头锁，先完成的决定封闭该包。原请求重放只回历史确认，不新增决定、发布计划或权限。

**位置与关联**：`SupervisedTradeConversionsController#confirmImageReview`、`marketing.trade-draft.sale-conversion.confirm-image@1.0`、`TradeMarketingImageFindingService#confirmWorkflowInternal`、LR-344、营销 3.1。合格交接、Studio 和 SSE 尚未由此验收。

## LR-346 交接盘点是本人未结引用，不是接任凭据

**结论**：当前交易营销纯文案和图文待审可一次只读盘点。复用现行待审筛选，在同一查询内按不可变回执号翻页；只返回回执、稿件引用、修订及任务类别和状态。不查询正文、图片或会话，不开放代办。

**根因**：原待恢复命令清单只覆盖中断的旧命令，单个原任务列表也不覆盖本人其他在审。区分当前库内待审与经办资格；打开或决定仍须复核实际房源和权限。分页不是冻结交接快照，不能凭空补猜漏项或已接收。已通过的身份、店内角色和 Auth 的 ACTIVE 只能说明实时账户或权限，不能证明组织指派、生效的在岗经纪关系，或对每个确切版本的已接收回执。仓库未看到能提供该三项事实的业务入口或落账；现有权属查询、Agent 会话交接包和发布历史均不能用来代替。

**位置与关联**：`TradeMarketingDraftRecoveryService#pendingInventory`、`GET /marketing/drafts/v2/trade/handoff-inventory/pending-reviews`、营销 3.1/4.7、LR-342/345。没有迁移；未授权接手、未冻结整库移交、不影响紧急停权和原处置截止时间。

## LR-347 交接办结前校验同一接手人、同一完整清单和逐项收讫

**结论**：素材与未结业务分域证明完整；盘点和当前复盘必须同一引用、版本及确切项目集合，只有明确同一接手人、当前在岗且逐项有权、已逐项接收时，纯校验才返回证据一致。

**根因**：账户启用或管理角色不是指派/在岗证据；未用私图、旧版本和重复回执不能靠待办计数发现。接收必须绑定确切项、接收人、时间、盘点版本与指派版本。若缺权威提供方，即使合成测试通过也不能开交接入口，正式办结仍须在提交边界校验更新和撤权；不改历史、共享范围和原三天期限。

**位置与关联**：`MarketingHandoffIntegrity`、交接验收内部合同、LR-346、营销 3.1/4.7。无生产控制器、迁移或授权。

## LR-348 交接素材盘点从创作台账读取，作者版和已发布版不是两份素材

**结论**：本人统一素材盘点从原图成功生成台账与衍生作者台账读取，不以分享、选图或待办为入口。独立与绑定草稿的原图都保留；从未使用、未共享、未发布的私图不能遗漏。当前作者编辑头和确切站内已发布版分别附在同一素材引用下。

**根因**：把已发布与未发布分两次滚动分页，期间首次发布会移动到另一列表，可能重复或遗漏。单语句以源类别和不可变 UUID 作为游标，发布及改版不移动作品；同店借用人不因此发现私图。数据源失败不是空库。当前只覆盖已接两类创作台账，部门品牌素材和渠道展示记录不是个人创作归属证据，分页结果不铸发全库完整性证明。

**位置与关联**：`DraftImageLibraryService#ownedImageInventory`、`GET /marketing/draft-images/library/handoff-inventory`、营销 4.7、LR-346/347。无迁移、共享或授权写入，正式组织指派及接收未接。

## LR-349 交接未结草稿按当前稿头盘点，不依赖是否创建过待审

**结论**：新版只读视图按本人当前稿头及确切审核记录区分未送审、在审、退回待改和来源待复核。确认或内部审批真正办结的有效当前版不列。新修订只列最新行，旧退回和审批留在账本。

**根因**：待审是未结工作的子集，另存未送审或被退回后未修正的当前稿会漏在单一待审视图之外。换图、稿件/证据不一致、互斥流程冲突也不能当完成；重新打开仍使用当前权限和权威房源复查。盘点本身不推进修订、回执或发布，不把媒体候选、正文或退回理由带出。

**位置与关联**：`TradeMarketingDraftRecoveryService#openDraftInventory`、`GET /marketing/drafts/v2/trade/handoff-inventory/open-drafts`、LR-346/347、营销 4.7。原在审接口不变；两个视图有交集，不能相加。未包括全部发布域和正式接任。

## LR-350 首次与关联重发待确认盘点按同一当前账号分页，但不共用资格

**结论**：一次只读请求以当前本人、部门及授权账号绑定，使用原有两个互斥查询分支合并待确认/待扫码计划，再按各自确切任务号分页；只返回计划、稿件版本、分类与状态。原两种待办入口兼容。

**根因**：首次发布没有既有投递，关联重发必须核对准确未发回执；两者混用会把旧失败、未知回执或已有后续投递误作可继续。两种计划同页不是重新确认，图版或冻结许可变化只标需复核，不返回扫码二维码、会话或授权凭据，也不发帖。范围仅一个已授权当前账号，结果不是全交接凭据或发布准备放行。

**位置与关联**：`PublicationWaitingQuery#inventory`、`GET /marketing/publication/handoff-inventory/waiting-plans`、LR-346/349、营销 4.7。无迁移、权限放宽或外发。

## LR-351 已核实未发回执不是当前可重发凭据

**结论**：本人当前账号的未知回执和已核实未发分别走原有只读接口。确切未发核对还须排除同一稿件、渠道、账号下未被确证未发或已正向核实的其他尝试，即使对方是不同经办人、修订或账号绑定版本。存在关联后续尝试即不回到旧待办。

**根因**：孤立查看旧核对会漏掉同目标历史，和实际投递挡板不一致。仅用精确尝试版本和原状态对证；普通失败不等于未发。别的稿件、渠道或账号不互相影响，也不泄露其他经办人的回执。未投递的待确认计划是独立对象，不能与账本待办相加或把查询当重发确认。

**代码位置与关联**：`PublicationTargetHistory#unlinkedNotPublished`、`PublicationVerificationQuery`、KI-368、LR-240/350、营销 4.7。签名接口从原账本读取，未修改原回执、创建重发或赋权。

## LR-352 失权处置盘点保留原期限，不替代失权复查

**2026-12-14 后续口径**：旧截止保留为历史，失权处置的新规则不等三天；外部已通知与真实已下架分开表达，按 LR-454 另验迁移。

**结论**：本人失权未结盘点按当前部门、账号、绑定和原发布人查账本，只列已记录待处置或需人工核实状态；逾期也保留原始失权时刻与截止。已办结、已核实未发以及旧账号绑定不混入待办。

**根因**：历史列表不能直接当未结清单；按到期过滤会漏掉仍须处理的事项。只读盘点不校验持续失权或当前展示，不调用会推进状态的复核；每项明示需复查，不把外部帖子标识、授权编号或处置证据放入交接盘点。

**位置与关联**：`PublicationLossQuery#openInventory`、`GET /marketing/publication/handoff-inventory/open-losses`、营销 4.7、LR-350/351。原历史与详情照常；未连接组织指派，不办结交接、不发通知、不下架。

## LR-353 旧许可仍有效，衍生作品的站内成品不自动进入营销

**验证**：同一签名入口和持久化测试覆盖提交到期字段被拒、将测试许可存为多年以前仍可另作第二件、同一许可不扣次数、显式撤回后只读历史而不允许新创作。对同一营销稿验证有权原图可以选入，并以确切 UUID 和摘要验证私稿与仅站内发布的衍生成品不可选，不使用不存在草稿或错账号制造假阴性。

**边界**：未验证站外加工再上传或正式交接后的管理人权利。既有成品架只供源作者看确切成品，不提供营销许可，旧审核、来源和授权不改。

**多分支对照（2026-12-13）**：同一合成作者、同一有效营销稿，签名选图入口拒绝 G1 孙稿和 G2 独立枝稿，即使两者初始都有创作许可。撤 G1 后，孙稿仍只有本人可读，不能首次站内发布；G2 可以独立发布成品，但该成品仍不能从营销图库选入，唯一选图仍是原图。站内成品写入 `marketing_root_derivative_publication`，营销选材、确切图版权利复核与队列读取依赖不同的营销图库记录、已审核稿和冻结材料；不以创作记录补写。站内真实展示的已发登记和独立营销权联验仍未接。见 KI-315、KI-389、营销 4.10。

## LR-354 共享图升版令两份待审分别过期，房源事实不随素材改写

**验证**：同一图库与两份营销稿，在签名服务入口用作者及有权共享成员分别验证待审预览。只保存新图不影响旧预览；明确发布后旧待审只能看状态、不能取旧预览。显式跟版各追加独立工作修订，保留旧图选择及房源快照，不直接写新批准。失去共享权的成员不再取得当前版或续作。

**边界**：旧发布计划与登录恢复的阻断由其原独立工作流回归覆盖。这里没有自动跟版、自动重审、双账号完整发布或 Studio 验收；亦不推断撤分享即撤掉独立发布权。

## LR-355 首版发布完成于 RocketMQ 确认，不等于外部渠道已发

**结论**：复用现有显式发布确认和持久尝试，核对冻结已审稿、确切图版和本次权利后才允许入队。MQ 适配器独立显式开启，仅同主题 `SEND_OK` 使状态成为 `ENQUEUED`；本地占用、失败或未知回执不算成功。禁止扫码、为消息生成外部帖 ID，或触发失权处置。历史渠道回执维持原义。

**根因**：签名命令、数据库占用、消息代理接收及真实帖文是四个不同事实。计划冻结时绑定投递模式；同一发布尝试固定消息键并关闭 SDK 自动重发。丢确认保留原键待核对；下游消费与去重未在本改动实现，不承诺严格一次。账本用独立投递类型和状态，任何入队记录都不能成为真实展示的证据。

**隔离持久性验证（2026-12-11）**：业务确认与丢确认两个测试主题使用实际同步刷盘的 Broker；发布链退出后原数据目录冷启动，只读探针比较原键、回执 ID、位点和正文摘要。读取不提交消费位点、不产生新消息，也不把丢确认原状态改成业务成功。此证据独立于 MySQL 和应用制品回退，未验异常崩溃与目标整栈。

**位置与配置**：`DepartmentPublicationWorkflow`、`RocketMqPublicationQueue` 与迁移 1960。部署时显式设置 `marketing.campaign.publication-mq.enabled=true`、已存在的主题 `marketing.campaign.publication-mq.topic` 及 `marketing.campaign.publication-mq.namesrv-address`（可回退 `ROCKETMQ_NAME_SERVER`）。小红书适配不要同时启用；未配置不是成功。关联营销 4.4、5.1；真实渠道、Studio 和目标环境部署另验。

## LR-356 MQ 跟版保存原计划引用，不沿用旧确认或变相重发

**结论**：沿用已有图版跟版索引，MQ 计划的内部类型为 `PUBLICATION_MQ`，公开仍指原部门账号。图版更新后旧确认不放行；新计划须同模式、同账号、同绑定并重新审稿、确认。入队、未知或其他已存在投递尝试都不能借跟版另投。

**根因**：旧图换版发生在尚未投递的方案，不等于处理已入队消息，也不能授权切换投递模式。MQ 记录不进入旧外发盘点或失权提醒，避免把入队误当展示。

**位置**：`DepartmentPublicationWorkflow`、`PublicationImageUpdateSource`、`PublicationImageUpdates`。关联 LR-355、KI-369、营销 3.9/5.1。

## LR-357 营销产物只是可选正文，不是房源和发布授权

**结论**：经纪人在既有 SAVE 中可明确指定本人同会话已完成任务的准确营销产物，和手填正文互斥。先核任务与会话归属，再定点取该产物，核对作者代理、类型、版本和非空正文。生产接口不信任模型给出的稿号、房源、价格、图片、发布或审核状态。

**根因**：模型生成、经纪人保存、业务送审和发布是不同事实。Supervisor 本地执行签名和请求哈希绑定确切产物及正文；对 Marketing 仍发原保存契约，重新取权威挂牌事实，独立处理选图、送审和审批。无新领域表或流程；依赖失败不推进。

**位置**：`SupervisedDraftController`、`SupervisorWorkflowQueryService`、`SupervisedDraftCoordinator`、`HttpMemoryStoreClient`；关联 KI-370、营销 3.1。Studio 浏览器、正式目标环境和交接另验。

## LR-358 成交案例独立终审后才可进入首版队列

**2026-12-14 后续口径**：独立终审和确切包冻结保持，许可改为 LR-454 的申请时全量检查回执；旧逐版本/用途许可和执行中再查不是新要求。

**结论**：案例显式确认仍核对已办结来源、本人准确的去识别图文包、独立终审、部门账号和当前图文用权。复用正式发布账本的持久占用和 RocketMQ 确认，不使用模拟登录或旧在售审批。首版用权核验由站内独立审核员登记的许可提供，MQ 默认关闭；缺核验或权利失效不入队。

**根因**：两种业务稿件的来源和终审不同，但投递时序应相同。固定案例及账号目标键，一次确认只允许一个占用；签入原请求和确切权限摘要。站内用权核验独立出一个短事务，领取投递及发送前再次复核锁下的同一组合；发送截止取现行许可、核验证据及占用期限的最早者。Broker 回执缺失不算成功，保留原消息键，不补投。消息仅含冻结包/图版/终审引用，不含过户事实明细、图文字节或个人资料。

**首版选定来源（2026-12-11）**：独立用权审核员在站内登记正文与逐图许可，不新增外部核验依赖。MQ 启用时，正式核验器从不可变终审重建准确目标，复用部门授权、冻结图文、两份已登记许可及有效期检查；对不上、撤回或到期即拒绝。`evidenceRef` 只是业务凭据引用，不是送入请求即可使用的授权。隔离首发/登录探针不注册为正式核验器。

**位置**：`CasePublicationQueueWorkflow`、`DepartmentPublicationAuthority`、`RocketMqPublicationQueue`、`CaseFirstSendController`。沿用迁移 1960，无新增表或外部渠道。关联 LR-334～339、LR-355、KI-366、营销 3.3。

## LR-359 MQ 引用的带标 PNG 与审核预览是同一版本

**结论**：在售稿不只检查图 UUID、版号和清单，还读取每张冻结 PNG 校验结构、字节摘要和审核顺序。Broker 事件按同序列出审核图的摘要，原图摘要只作图版标识；不同、缺失或臆称实拍都不入队。案例用精确终审批注的带标预览摘要并核实际字节，不能让它等于原图摘要。

**根因**：源图和渲染带标图是不同工件。校验只读冻结记录，防止同清单在审核后指向被替换的原图；不重渲染、不传图片或链接。入队成功仍以 Broker 的真实确认作为终点，不要求消费者或小红书上线。

**位置**：`ReviewedImageArtifacts#verifiedRenderedHashes`、`RocketMqPublicationQueue`、`TradeCaseImageRightSubject`。关联 LR-224/248/355/358、KI-371、营销 3.6。

## LR-360 过期图版决定在启动房源复核前拒绝

**结论**：普通图文沿用“图库发布版是现行事实、待审图版是冻结事实”的边界。受信决定先锁确切待审稿和图版，现行版本或可读范围不匹配则拒绝并终结旧待审。本次拒绝留原命令回执而不是审核决定，也不请求 Listing；仍保留最终回调时的独立复查，以拦截决定之后才发生的变化。

**验证**：同一合成图库经签名接口保存私有新版不改变作者的待审或成员的已审稿选择；显式发布后两份方案各自读取相同新图。作者的迟到决定在发起房源复核前拒绝，成员旧批准保留不可变。重复读、重复发布或重放不能自动写审批，两份方案需分别明确跟版和送审。这里不做前端、外发、目标环境或全量自动跟版声明。

**在途补验**：决定早于升版、有效结果晚于升版时，旧图被最终回调关口拦住，作者和同店成员分别对照；另一稿在升版前完成的审批仍只保留历史。实际签名链在 Listing 返回后、转发原结果前发布 v2，确认旧决定和旧计划都不能入队；原审批不改、重复回调不增，明确重审和重确后的新版才能投递。

**位置**：`MarketingDraftWorkflowService#decide`、`DraftImageSelectionService#lockCurrentPublications`、`MarketingDraftWorkflowTest`。关联 KI-372、LR-354、LR-356、营销 3.9。

## LR-361 营销交接内部证据按种类和版本追加

**结论**：管理员的正式指派和对接手经纪人的在岗核实分别保存独立引用、版本、组织、主体和有效期。撤回追加版本，只影响依赖该记录的核对；旧版不能在撤回或升版后被当成当前凭据。两种引用即使内容相似也不能交换。并发修改同版只接受一笔。

**根因**：账号状态、组织权限、正式指定、在岗和逐项验收仍是不同的事实。内部台账不识别客户端声明、不签发业务授权。只有未来受信入口验证专项操作、组织和主体，并由办理边界复核全部证据后，才能对业务执行。

**位置**：`MarketingHandoffEvidenceLedger`、受管迁移 1970、[验收清单](acceptance/marketing-handoff-evidence.md)。未注册运行入口或配置角色；关联 LR-225、LR-346/347、营销 4.7。

**内部签名准入与唯一现行引用**：`MarketingHandoffStation` 从已验签的 Auth 流程读取专项动作、操作者及 `COMPANY`；不接受客户端传管理员、公司或经纪号。本地接口以可信人员目录核对原人员和目标经纪身份，目录失败不落账；未把 `ACTIVE` 当作在岗结论。用公司及原经办人定位唯一指派、用公司及接手人定位唯一核实记录，换人或重新核实只追加现行版本，已撤销旧版永不复活。没有 Auth 任意用户的窄范围权威查询，实际目录、权限名录、办理 API 和逐项接收尚未接入，不把合成签名等同目标权限。

**Auth 人员事实窄查询**：`MarketingHandoffIdentityQuery` 只在营销受信请求作用域内，按指派两人或核实一人查询。在 Auth 写序列化事务内查现行管理员的授权修订、凭证代和同公司人员的当前经纪映射。已停权原经办人可在身份仍完整时查作原角色，不能成为接手人；旧签名不能恢复撤权，不产生在岗证明。两项操作不进入兼容管理员自动扩权。未开运行入口；下阶段须验证调用服务、把人员查询参数绑定原命令、另行登记权限和保留领域办结复查。

**营销到 Auth 绑定原登记命令**：`MarketingHandoffIdentityAdmission` 与 `MarketingHandoffIdentityCommand` 使用两把独立签发身份，精确动作、原路径、定序原请求和目标字段不能替换；仅携带原凭据摘要，不传原令牌。服务确认最晚不能超过原签名的有效截止；签名和绑定核对后消耗持久 nonce，目录失败不恢复原证明。此切片未注册调用入口或服务 ACL，也不等于授权办理或在岗事实。

**Auth 回执绑定到一次登记**：Auth 的窄查询只对核验过的服务证明签发最多五秒的回执，最晚仍受该证明和原用户授权截止限制。回执签入原命令摘要、确切服务证明摘要、组织和人员映射；Marketing 写台账前验证可信 Auth 公钥、人员、命令、期限和仍在使用的原授权作用域。缺回执、串用或过期均不写；即使重新查询成功，旧台账版本也不能重写。账号启用不产生在岗记录。两 JVM 用各自的 H2 和合成签发者覆盖登记与拒绝；未配置目标 transport/ACL，查询和落账也不是分布式原子事务。完整交接仍须在办结时另行复核。

**MQ 未核实尝试与旧渠道盘点分离**：`PublicationVerificationQuery#unresolvedQueue` 仅供内部读面，按当前签名操作者、部门、确切账号和有效绑定查询持久尝试。已入队不列；明确结果未知或占用过期时返回原消息键（尝试号）、原回执及记录版本。过期占用只做只读投影，不补记终态，不调用 Broker，也不把旧通道人工核对当 MQ 证据。获取后复验当前账号授权，台账出错时不报空。待确认计划是另一类事实：在售已冻结的工作流及图版引用可用，案例预检不创建计划。关联 LR-355/358、KI-373。

**MQ 在售待确认只读盘点**：`PublicationWaitingQuery#queueInventory` 复用冻结图版索引的确切同件约束与现行用权复核，只收首版 MQ 的 `WAITING_CONFIRM`。索引与原计划绑定、版本或摘要不符，以及当前图版或许可变化，标为需复核而不延展原计划。过期、正在投递或同目标已有任何尝试均不退回待确认；已入队不是外部已发布，未知到独立只读投影。案例预检只核终审，不会建立待确认计划。仍不是同一版本的全库快照或正式交接入口。关联 KI-373、LR-355/356。

**成交案例的未确认来源是终审，不是在售计划**：`PublicationVerificationQuery#unconfirmedCases` 按本人、部门账号现行绑定，只读当前案例稿头匹配的终审与冻结包。返回原决议、图文摘要和稿版；补签终审不重复计同一包。图文摘要对不上即显式失败。终审候选仍须确认前复核现行用权；预检不创建或推进它，同账号同稿已有尝试则不再列，未知走独立盘点。此处不造计划、显示发布成功、授签收或代办权限。关联 KI-373、LR-358。

## LR-362 Memory 查询当前会话身份的编解码只与真实 Auth provider 对齐

**结论**：Memory→Auth 的 `RagPrincipalRpcService` 使用项目已有的构造器协议；不改 Session 所属检查，也不切换 Memory 其他读写 RPC。

**根因**：原生 Hessian 会以默认空字段先实例化普通 Record，而 `RagCredentialContext` 必须精确只有一个有效凭据。用空值构造时业务方法尚未运行就失败，不能通过给凭据增加空构造器或跳过校验来修复。关联 KI-374、KI-256、LR-180。

## LR-363 Auth 接收预算应容纳完整签名而仍有边界

**结论**：Auth 应用的默认接收预算为 64 KiB，Gateway 继续签发和转发原授权与请求绑定；控制器仍核对管理员身份及权限。既不按用户角色跳过签名，也不无界放大接收。

**根因**：全局管理员的签名上下文携带有效权限目录，实际头部约 16 KiB，可能在 Auth 的 HTTP 解析阶段被拒绝，普通角色不一定触发。先确认接收上限和业务拒绝各在哪一层，再验证超限仍拒和旧会话不越权。目标环境可能有独立覆盖及代理限值，须另验。关联 KI-375。

## LR-364 关闭 Agent 异步执行时，启动不复位租约

**结论**：任务和工作流的两个启动恢复入口复用 `agent.distributed.async-runtime.enabled`。关闭时不访问写入 mapper；开启时维持原有的过期及无租约 `RUNNING` 记录恢复，并保留活跃租约、已终结记录和子代理任务。默认不变。

**根因**：启动恢复是异步执行的一部分，不是只读查询的前置条件。只关 dispatcher 不能阻止 `@PostConstruct` UPDATE；旧制品因此无法以数据库只读账号起服。不要通过授写权限绕开。开关并不将全部 API 变成读入口，回退仍须使用单库 SELECT 账号、关闭发布和只走已验证的读取路径。

**位置**：`SupervisorAsyncTaskService.reconcilePendingLocalTasks`、`SupervisorAsyncWorkflowService.reconcilePendingWorkflows`；关联 LR-197、KI-376、营销 5.2。

## LR-365 同一成交稿不以新稿号消除原样图文的退回事实

**结论**：公开用权、最终图文批准及入队共用的 `TradeCaseImageRightSubject` 收紧确切标的：同一稿中已经记录内容或去识别发现的历史冻结包，在标题正文和源图字节或冻结预览实际不变时不可作为新公开授权标的。来源、可访问性、当前稿头、内部复核、独立用权及确认均仍照常校验。单纯缺少用权单列，仍按本次确切授权核验。

**根因**：退回保留在原冻结包；新的修订和私有确认只反映重新提交的事实，不证明实际删除了可定位线索、交易材料或邀约。用相同草稿行的既有锁序查历史发现，防止同一工作仅换编号。这个约束不跨稿传播，不等同于语义相似检测或自动脱敏。关联 KI-377，营销 3.3。

## LR-366 普通咨询用原网关授权，买方资格由 Listing 当前事实判定

**结论**：普通咨询调用独立的直接核验方法，只传具体房源编号和原签名授权摘要；Listing 验可信 Customer 调用方、原签名凭据及期限、经纪身份、咨询写入与房源读取权限，再按买方当前资格查房。旧 Agent 运行方式继续使用必须绑定 run/session 的原合约。历史咨询同请求仍回旧记录，不能作为新咨询或预约。

**根因**：普通 HTTP 和 Agent 执行授权都可真实签发，但运行编号不能互造。物理挂牌状态为在售也不足以判定可咨询；已批准主位通过买方现行资格过滤，仍可在自身权限下用于合法成交案例，而不是重新对买方打开。旧房源域二进制与新 Customer 混用时直接核验失败关闭；不能回退到只看挂牌缓存。

**位置**：`ListingInquiryVerifyClient`、`ListingInquiryVerifyRpcServiceImpl`、`ListingRagIdentity`；关联 KI-378、LR-197、LR-264。

## LR-367 成交案例是同区地点锚点，不是新房出售依据

**结论**：Supervisor 为本人内部成交稿建立新的短读签名运行，先从 Marketing 读取精确当前来源，后调用独立的 Listing 行为。Listing 核准办结事实及操作者当前访问范围后才从真实房源行取区；用既有现售资格过滤其它同区在售房，返回候选引用及本时点版本。返回前复查案例锚点及授权；结果只用于随后重新选房，不建立咨询预约，也不复用原成交预算或详情。

**根因**：案例来源、销售候选资格和后续客户操作是三个独立判断。拿旧快照、用户传入区或已售房当备选，会跨越这个边界。同区本身不是按预算或户型排序；空结果与业务不可用均不得回到原房。关联 LR-197、LR-264、营销 2.4/3.3。

## LR-368 营销跟版的当前任务与历史计划分开

**结论**：现行跟版只使用同一稿件、经办人、部门、账号绑定及投递模式中最高的冻结稿版；同稿同版同摘要的多个索引任务取任务号固定排序，只合并入口，不合并图。未建立索引的遗留任务仍可用原规则验证，若有更高稿版索引则不得接续。

**原因**：图库再次升版时，第一份冻结计划不能重新成为当前确认入口。较新冻结计划即使随后因升版失效，仍是最近的审批证据。计划和历史回执只读保留；可用跟版入口不代表发过、可重发或已授权发布。存在入队、结果未知或任何尝试时，原投递检查仍先阻断。

**位置**：`PublicationImageUpdates` 的列表和 `forPreparation`。关联 KI-380、LR-356、营销 3.9。

## LR-369 站内失权提醒先定收件人，签发前再核实同一失权事件

**结论**：首次复核只用于判断是否值得查收件人。查完当前渠道绑定、Auth 资格和已确认的接手关系后，在签发前重新核实同一失权事件，不复用等待期间的旧授权状态。

**原因**：收件资格查询与许可恢复可以并行完成。不在外部 RPC 上持有业务事务；重新复核若发现独立许可已恢复或原发布被更正，则不签、不记已收。通知响应丢失时沿用原事件和收件人的键，只有收到成功应答才确认；保留同一原截止和发布回执。正式逐项接收仍是独立证据，与任命及账号权限不同。

**位置**：`PublicationLossWorker#notifyEligible`、`PublicationRightsDispositionLedger#revalidateActive`；隔离通知替身验证签名与回放。关联 KI-381、营销 4.5/4.7。

## LR-370 成交案例的单图冻结必须看原始请求，候选数不等于审核组数

**结论**：当前成交案例可以分别登记和预览多张候选，也只能明确选一张冻结在同一草稿修订。直接 HTTP 冻结先读原始 JSON 并拒绝重复键；不在已折叠的树上猜哪张最受用户认可。在售多图能力不适用于成交案例。

**原因**：成交包的单候选号、带标预览摘要和每修订唯一记录，被后续逐项用权、终审和 RocketMQ 消息以确切引用消费。若重字段被默默覆盖，会留下用户未明确选择的图文组。成交多图须另建统一顺序、逐件证据及回执语义，不能放宽解析器或拼凑两个旧单图包。

**位置**：`TradeMarketingDraftController#submitImagePacket`、`TradeMarketingImageCandidateService#submitPacket`、`marketing_trade_image_review_packet`、`CasePublicationQueueWorkflow`。关联 KI-382、营销 3.3。

## LR-371 双图成交案例用有序证据，不拼装两份单图包

**结论**：先以独立的内部草案定义双图证据，绑定同一作者、成交稿修订、正文摘要和交易依据，以及顺序明确的两个候选和各自带标预览摘要。

**原因**：两张图分别可读不证明它们属于同一次确认，换序也会改变最终图文组合。带标图读回校验和当前修订校验是两回事：旧记录可以保持可追溯，但不能送审新稿。现有单图用权和 MQ 无法证明整组逐件许可，不接受双图。

**位置**：[成交图组内部草案](contracts/marketing-case-image-group-v1-draft.md)及 `TradeMarketingDraftHttpTest` 的有序证据验收。关联 LR-370、KI-382、营销 3.3。未更改正式接口。

## LR-372 审前双图同一行落账，原请求只回读历史证据

**结论**：双图承诺的顺序存入同一条私有证据，包括两份带标 PNG 与各自摘要；绑定同一作者和稿件修订，不复用单图审核表。同键只重放相同内容，新键也不能为完全相同内容另开一条。

**原因**：两次分别写入可能留下半个图组；新旧预览或字节替换不能靠前端显示决定。先在本地事务外复核交易及带标渲染，再锁定最新稿件和两张图的当前版本。写入按 UUID 固定锁序，但摘要和回读始终按用户选择顺序。原请求、旧稿回读不再访问图片存储，证据仍要通过完整性校验，并且不允许据此绕开后续授权或审核。

**位置**：`TradeMarketingImageCandidateService#freezeImageGroup`、`TradeMarketingImageGroupLedger`、`marketing_trade_image_group_evidence`。关联 LR-371、营销 3.3；未接正式 HTTP 审核、逐图用权或发布。

## LR-373 成交双图的作者入口只产生审前证据，不产生审核包

**结论**：复用 Gateway 和营销服务验签及本人交易稿权，独立路由接收有序两项并返回 `mtg-` 组号。请求从原始 JSON 拒绝重复键、未知字段、类型变换和尾部内容；读回为私有且禁缓存。

**原因**：客户端明确冻结不代表提交审核，也不能替代现有 `mtp-` 单图包或逐图许可；同键调序不能覆写原选择。以原编号及位置读取同批带标字节，权限和完整性由服务复核，而不由调用者提供作者、状态或独立凭据。

**位置**：`TradeMarketingDraftController#freezeImageGroup` 及按组读取入口；关联 LR-372、营销 3.3。

## LR-374 同一稿件修订只能有一种送审形态，双图待分派不是审核通过

**结论**：双图按原组号与摘要由作者明确提交，写独立回执。纯文案、单图、双图共用稿头锁，只允许该修订中的一种送审形态。只冻结双图而未提交不占审核位置。

**原因**：若同一版可以从双图待办悄悄跳到已获许可的单图路径，摘要与审阅范围会不同。必须先复核真实成交依据及两个图版，再在锁内查三种送审记录；同键只返回原回执。作者可查历史提交，但没有审核员分派、用权或投递权限。

**位置**：`TradeMarketingImageCandidateService#submitImageGroup`、`TradeMarketingDraftService#submitReview`、`marketing_trade_image_group_submission`。关联 LR-372、LR-373、营销 3.3。

## LR-375 双图去识别的本人待办与精确就绪检查分开

**结论**：与单图使用同一份 Auth 签名本人复核资格：`marketing.draft.review.own`、本人稿件写权和房源读权。不会把同门店、用权管理员或其他经纪人的权限折算为双图审核；本轮只读，没有分派他人或写决定。

**原因**：列表需低成本排除旧稿或任一图版失效；列表可见不等于能处理。点查需同时匹配确切组、送审号和有序摘要，重新验证权威成交事实、现行稿和两份冻结预览。不得把只读就绪当成审批、逐图授权或 MQ 凭据。

**位置**：`TradeMarketingImageCandidateService#currentImageGroupReviewTasks`、`#imageGroupReviewReadiness`、`TradeMarketingImageFindingService#reviewer`。关联 LR-373、LR-374、营销 3.3。

## LR-376 整组人工去识别必须绑定正文和两张有序预览，不能当发布批准

**结论**：作者使用现行本人复核权限明确确认整个图文组合才写独立 `mgc-` 回执。就绪查询不写决定；组号、原送审号、正文摘要、当前稿版和两份按位置排序的带标摘要必须相符。

**原因**：两张图分开看合规不等于结合正文后合规，换序也会改变人工审阅对象。写前重新核实事实、图版、身份与冻结字节；同键只返原回执，新键不得再次决定。已确认才退出待办，旧版只作历史；不能跨人分派，不能进入单图发布终审、逐图用权或 MQ。

**位置**：`TradeMarketingImageCandidateService#confirmImageGroupInternally`、`marketing_trade_image_group_confirmation`。关联 LR-375、营销 3.3。

## LR-377 双图确认与退回共用唯一决定槽，不覆盖原组或回执

**结论**：确认及退回都在同一已送审号、当前稿头和整组有序证据下写入唯一决定。受管迁移给既有确认补齐决定槽，确认编号、原输入与原回执不变。请求键按作者唯一并跨决定类型；回放必须匹配原决定和原因。

**原因**：若两条入口分别去重，可能同时给同一组留批准及退回，或一个请求键恢复错误结果。先复核来源、授权、正文及两份带标图，再在本地事务内占确切决定槽；已决从待办移除。退回只留结构化事实和更正提示，另存走原草稿入口，旧组和决定历史不可用来发布。

**位置**：`TradeMarketingImageCandidateService#returnImageGroupInternally`、`TradeMarketingImageGroupSubmissionLedger`、`marketing_trade_image_group_decision`；关联 LR-376、营销 3.3。

## LR-378 双图用权逐项核验，不由角色、组确认或单图权利推成整组授权

**结论**：同部门持明确当前账号授予且非作者的有权管理员，在站内对同一期稿件已人工确认的图组逐件核验。正文和图位 1、2 分开登记；同账号绑定、用途、确认号及逐项摘要全部匹配，且有效、未撤回，才报分项齐备。即使齐备也不能发布。未修正的历史退回组合换修订、候选号或顺序仍不能登记。只存确切引用、核验人及到期；不分享原图、正文或权利原件。

**原因**：组确认只证明人工看过特定冻结版本，不证明三项都有使用许可。撤回、过期、新旧稿交错、错位置或账号复用均可能把非当前许可误算进整组，故沿用渠道及稿头的事务锁，独立台账和命名空间，不使用单图准备或发布接口。当前仅内部服务，实时成交事实、独立终审和组入队还没有连接。

**位置**：`DepartmentPublicationAuthority#registerCaseGroupPart`、`TradeCaseGroupRightSubject`、`marketing_trade_image_group_right`；关联 KI-377、LR-377、营销 3.3。


## LR-379 用权管理员按精确确认引用核对双图，不开放原作者的私稿入口

**结论**：部门用权管理 API 沿用现有 Gateway/Auth 权限与当前账号授予。只接受原作者人工确认后交接的精准组引用；有权管理员可查看三个分项摘要、登记和撤回，不因此拥有稿件、PNG、身份或许可原件读取权。三项齐备仍返回不可发布；不新增默认角色或待办搜索。

**原因**：只凭组号或同门店身份做通用回查，会把原作者私有证据暴露给无关人员。以明确站内签名、账号绑定、复核回执和有序摘要收敛读写；严格 JSON 避免缺少位置默认为正文，或字符串 `"true"` 被当成人工确认。不把用权事实等同于终审及队列消息。

**位置**：`DepartmentPublicationAdminController` 的 `/rights/trade-case-group`、`DepartmentPublicationAuthority#inspectCaseGroupForRegistration`。关联 LR-378、营销 3.3。

## LR-380 双图终审候选逐条绑定许可编号，分项齐全不是终审结论

**结论**：内部本地核验要求非经办人的现行账号用权角色、当前确切的图组与人工确认、明确复核意图，以及正文和两张按冻结顺序排列的三条在用许可。结果摘要绑定每个许可编号与标的摘要、当前账号绑定、复核人、稿件和已冻结的过户事实；不选择替代权利，不签发终审、发送或外部发布依据。

**原因**：管理接口的覆盖状态不能回答“这次终审究竟用了哪三条许可”；其中一条撤回之后，就算另有有效申请，也不能让原证据继续生效。另一个边界是 `MarketingCandidateReadClient#check` 与 `ListingRagIdentity#verifyMarketingCandidateCheckContext` 只接受自身签名及适用的房源读权、本人草稿写权；管理端的分项授权不赋予这些权限。保持两者独立，不伪造委托或跳过实时成交事实。

**位置**：`DepartmentPublicationAuthority#verifyLocalGroupFinalEvidence`、`TradeCaseGroupRightSubject`。关联 LR-378/379、营销 3.3；下一步才接独立终审的权威成交核验和正式回执。

## LR-381 双图过户来源由原经办人实时重查，短时回执不转授房源权限

**结论**：据原经办人真实签名核对当前已确认图组。先取本地快照，释放写事务，再从 Listing 查同一房源版及过户办结依据；回复后重锁并验证快照仍一致才留来源回执。回执最久 30 秒，同请求只回原号、不续期，不能替代独立终审和实际入队。过户事件时间与本次查询时间分开。

**原因**：管理员的用权权限不是用户签名的房源读取权限，而且 RPC 等待期间仍可能换图、换稿。不能把旧人工确认、旧回执或请求自报信息当作实时成交依据。后续终审还须让有权者只看本次拟发布的已脱敏正文和两张带标预览（原顺序、精确摘要），并核对该来源证明与三条有效用权，不开放私稿或原始材料。

**位置**：`TradeMarketingImageCandidateService#verifyImageGroupSource`、`TradeMarketingDraftController` 的 `source-proof`，关联 LR-380、营销 3.3。

## LR-382 双图人工终审阅览指定到人，不借用私稿权限或自动决定

**结论**：原经办人只能把现行已去识别的稿版和双图交接给当前账号的具体受托人。阅览端每次核对署名人、现行同部门账号绑定及两侧授予、有效交接、稿版、原决定和两张图版。只返回固定脱敏正文、确切摘要及两份原冻结带标 PNG，不返回私稿、原图、权利原件或原始成交材料。交接可撤回且有时限，不具备批准或入队能力。

**原因**：审核员只读摘要无法做人审；直接复用作者的私稿接口则会泄露额外信息。将这个独立阅读权限限定到一份明确交接；不会因有用权权限而自动可读，也不会反过来把读操作当成审批。原经办人不能自己领取作为终审阅览，现行授权或版本失效后逐次拒绝。

**位置**：`DepartmentPublicationAuthority` 的 `GroupPreviewHandoff`、`TradeCaseGroupRightSubject#lockReviewCopy/lockReviewImage` 和管理 API 的 `preview-handoffs`。关联 LR-379/380/381、营销 3.3。

## LR-383 双图独立终审合并精确依据，回执不是发送凭据

**结论**：同一个明确受托审核人对已阅的确切脱敏正文和两张按原序排列带标预览进行显式确认，站内同时校验同账号绑定、三条准确且现行的许可，以及原经办人从真实 Listing 获取、尚未过期且绑定同组的来源证明。回执保存准确交接、三项权利和来源号，不写发布或队列。换请求键不能为同一账号绑定及确切许可组合产生第二条。

**原因**：只凭阅读、用权登记或来源回执中的任一个都不代表审核通过。终审请求的旧号不应借新权利、新图片或另一个核验续期；将这些条件作为持锁的同一事务核对，合法重试恢复原决定、失效后历史保持不可用。入队是后续独立阶段，不把本回执当作渠道或发送授权。

**位置**：`DepartmentPublicationAuthority#approveGroupReview`、`marketing_trade_image_group_final_approval`。关联 LR-380/381/382、营销 3.3。

## LR-384 双图发布准备只消费原终审，不再查房、不发消息

**结论**：绑定与原经办人必须仍有效；按终审号重查原组、两张冻结字节与原顺序、独立审核交接、原签署时有效的过户证明以及三条原本的现行许可。准备不存发送计划或尝试，不接受替代用权，后续发送仍独立重验。原交接撤回失效；阅览和来源凭据的正常短时到期只限制当初终审签发，不产生新查房或自动发送。任何一条许可已经到期或撤回仍不放行。

**原因**：短时 Listing 核验认证的是终审发生时的成交事实，普通价格变化或下架不应触发新的成交来源查询。但具体验证过的内容、权限仍必须匹配；新的授权并不能恢复一个用了已撤回原许可的决定。双图准备使用单独入口和编号，单图及 MQ 不借用它。

**位置**：`DepartmentPublicationAuthority#prepareGroupPublication`、`/trade-cases/group-preparation`。关联 LR-380–383、营销 3.3。

## LR-385 双图首发共用稿级占用，保留独立有序 MQ 契约

**结论**：原经办人明确确认后重锁终审、签名与绑定、确切当前图文和三条用权，先提交一次性投递占用，再在原事实仍有效的窗口内最多发一次。单图和双图共用账号加逻辑稿的首发键，不允许借换组、换图版、换请求号或未知 ACK 再发。仅配置主题的 `SEND_OK` 返回成功；未知保留原键，历史入队不等于外部发布。

**原因**：将图组伪装成单图会丢失组身份和顺序；给两种模式不同首发键会重复入队。同一持久台账配独立图组摘要和标签，正文用权进入终审事实摘要，两个图权在台账逐项留痕。Broker 只收到两个固定有序的带标成品引用和摘要，不收到私有材料或凭据。

**位置**：`CasePublicationQueueWorkflow#enqueueGroup`、`RocketMqPublicationQueue#enqueueGroup`、`/trade-cases/group-enqueue`。关联 LR-383/384、营销 3.3。


## LR-386 原在售任务按显式模式只读聚合双图待审

**结论**：原在售工作只显示同经办人、同准确来源修订及摘要的转换稿待审。双图扩展沿用本人审核权限，在原查询显式选择开启，底层用独立 A2A 动作保留旧合同指纹。双图投影只回现行提交号、组号和组摘要，复用本人待审对稿头、两图版本、来源事实和未办结状态的筛选。

**原因**：保存、冻结和列表刷新不能产生审核任务。只要任一图版失效、稿头变动或已完成内部审核，就不应再显示成待办。复用原 Marketing 提交账本产生原编号，不写第二份 Supervisor 待审，也不让原工作查询变成授权、代办、发布或查看私稿正文的入口。

**位置**：`SupervisedTradeConversionsController`、`TradeMarketingDraftRecoveryService`、`TradeMarketingImageGroupSubmissionLedger.CURRENT_PENDING`。关联 LR-374/375、KI-370、营销 3.1。

## LR-387 原任务双图显式送审沿用领域账本

**结论**：本人从精确的原工作选择当前转换稿和已冻结双图组，必须明确提交。服务端以原工作实际已保存来源重查同一转换；在真实过户核验返回后持稿头锁再验证来源、原图组、当前图版和签名。送审和重放只写/读原双图提交台账，不复制待办，不授予批准或发布。

**原因**：同房源或同一个经办人不能替代确切的原工作来源。工作入口的请求键按原运行隔离，且不允许直连输入伪装为工作重放；同稿同修订的文案、单图、双图仍互斥。旧稿精确回执保留，但换键不能再提交旧稿。

**位置**：`SupervisedTradeConversionsController#submitImageGroupReview`、`TradeMarketingImageCandidateService#submitWorkflowConversionGroup`。关联 LR-374、LR-386、营销 3.1。

## LR-388 原任务双图办理与直连共用一份内部决定

**结论**：本人从原任务明确确认整组已核实去识别，或按结构化原因退回。对原来源、当前草稿、准确提交、双图定序和本人审核权限一并核对；过户事实从 Listing 在事务外复核，返回后持原稿头锁再次查本地。两种入口读写同一双图决定占位，只有确认或退回之一能成立。

**原因**：可见待办不等于审核，内部审核也不等于终审、使用许可或发布授权。精确重放只回同一组和同一原因的原决定；换序、改理由、同房异工作和旧稿新键不能改写原决定或创建新批准。

**位置**：`SupervisedTradeConversionsController#decideImageGroupReview`、`TradeMarketingImageCandidateService#decideGroup`、`WorkflowContractRegistry` 的组决定关联校验。关联 LR-377、LR-386/387、营销 3.1。

## LR-389 双图入队后逐项查原图失权，不进入外部处置

**结论**：以 Broker 原键、现行本人账号授权及精确原终审、组版和入队依赖，只读反查已撤回或到期的具体图片。未受到影响的另一张不显示；独立现行许可只有完全同组、同位置、同摘要和同用途才作候核证据，不反向改写原队列、原终审或权利。

**原因**：已发图失权扫描按 `SUCCEEDED` 和旧渠道图权追踪，不能直接纳入 `ENQUEUED` 或双图专用权利来触发通知、下架或三天时限。本查询核对原组和历史确切图权，保留消息的真实结果，待外部可信事实再走独立处置；未知回执不当作已入队。

**位置**：`PublicationVerificationQuery#groupQueueImageLosses`、`PublicationTargetHistory#groupQueueImageEvidence`。关联 LR-352、LR-385、营销 4.5，不覆盖 4.6。

## LR-390 本人双图失权清单以原入队消息为分页单元

**结论**：以现行账号和绑定查同部门的原经办人，先限定有确切失效图权的已确认入队，再对原消息键分页；每条仍完整核两张原图，用与原键反查同一套凭据、位置和摘要匹配。单稿双图失权不拆页，同图跨稿各自用权，替代登记只标待复核。

**原因**：先按图分页会把同一回执拆开，也易把同图另一稿的授权算作覆盖。先确认原终审绑定，再检查原证据，可以只列实际受影响项，不写新回执或外部事实；候选原证据缺失须显式报不可用，不应伪装成没有失权。

**位置**：`PublicationTargetHistory#groupQueueImageLossPage`、`PublicationVerificationQuery#groupQueueImageLossPage`，关联 LR-385/389 与营销 4.5。

## LR-391 双图回退逐消息核验，候选回切仍只读

**结论**：隔离回退期间保留同一个 MySQL 与 Broker，不回迁或重放。历史版本不认识新增失权清单，只读原稿且不推断外部发布；候选回切继续持单库只读权限，在原网关恢复本人失权分页和单键查询。

**原因**：只核最后一条单图消息不能证明两个双图保真；必须逐条核原字节摘要、原位点和原回执，并逐阶段以数据库摘要验证历史未改。先确认只读恢复，不把本地只读切换当成恢复写入获准。

**位置**：`packaged-sale-readonly-rollback.sh#run_sale_readonly_rollback`、`MarketingMqRecoveryProbe#verifyGroup`、`PackagedConvertedCaseRightsLedger#printGroupQueueSnapshot`；关联 KI-376、LR-385/390、营销 5.2。


## LR-392 私有再上传不是站内作品及许可

**2026-12-14 后续口径**：不推定站外加工来源仍适用；独立创作不因没有房源/成交来源链而禁发，需按 LR-454 补候选及授权路径；下述仅自有确切业务源可选是旧实现现状。

**结论**：用与私有图编辑相同的受限营销库和 PNG 校验，独立保存经过净化的上传字节；不塞进以生成记录为锚的图编辑表或发布表。记录以经签名的上传者和请求键重放，按确切 UUID、版号和净图摘要读回。每账号的数据库容量槽与请求唯一约束共同防并发超限。

**原因**：相同上传人或相同字节都不能补证站内原作、父版本或授权。保留上传原始请求摘要只用于冲突判断，素材盘点明确列为私有外部上传，无已发布版；不出现在共享库和衍生树，营销候选仍只认自身确切来源。故不写历史授权、不通知疑似源作者、不调度发布。

**位置**：`DraftImageLibraryService#importPrivate`、`DraftImageLibraryController#importPrivate`、2060 受管迁移。关联 LR-228、营销 3.8/4.7，不覆盖正式接手或目标部署。

## LR-393 交接素材完整性用独立冻结切片，不拼客户端分页

**结论**：同一当前指派和在岗版本下，以真实原图、衍生图及外来私图账源一次取得材料集合，按稳定类别和作品 UUID 保存确切编辑头、出版版、当前范围及直接来源、摘要和版本。并发同一份不重写；阅读旧页不引入新图，比较时若新增、换版或范围变动必须复核。只产生素材读面证据，库外、未结业务和接收事实都不自动补齐。

**原因**：用户持有的页面、账号共享可见性和空结果不能证明全库；以固定上限挡住溢出而不是默默截断。捕获先读快照版本再扫账源，同一候选槽用唯一键协调，避免旧读在新版本之后成功写成新版本；捕获和比较均复核当期身份。仅保存素材的不可变引用，不动原作者、私有范围及历史，不替代未来提交时的原子复核。

**位置**：`MarketingOwnedMaterialInventory`、`MarketingHandoffMaterialCut`、2070 受管迁移；关联 LR-347/348/392、营销 4.7。

## LR-394 交接以当前交易稿为一项，待审原回执随项

**结论**：内部受权按当前稿头一次读取，纯文案、单图和双图待审只作为同一确切稿版的证据，保留类别、原回执号、修订和证据摘要。同房源的不同稿不合并；退回稿仍未结，已办结的当前有效稿不计，旧稿的回执不能挂在新稿头。来源或状态冲突仅列为需要复核，不提供待审回执。

**原因**：未结草稿与待审视图有重叠，分页拼接会重复计数，也会把翻页期间变化的稿、图和决定错配。复用现行图版与待审领域账源，使用单条查询、不复制正文和图片。查询前后仍须匹配同一签名公司、当前指派和在岗证据。局部读切片可重读比较，不落正式交接快照，不充当全域完整性或签收凭证。

**位置**：`MarketingHandoffTradeWork`、`MarketingHandoffScope`、`TradeMarketingDraftRecoveryService#readHandoffDrafts`；关联 LR-346/347/349/393、营销 4.7。

## LR-395 交接应区分 MQ 待确认、有效占用与未知回执

**结论**：一次发布占用提交后，同账号同内容目标的其他候选计划不再待确认。确切结果未知后只认原尝试及其回执，不能退回另一个候选计划或通过重试再投。不同账号不能借同一个稿件被一起排除。

**原因**：实际发送遇到超时前仍有有效的占用；当前两个本人视图各为人可办理事项设计，有效占用既不在待确认页也不在未知页。把它们作为正式交接盘点会漏项，跨时刻相加还会重复计数；另有同目标多份待确认计划，必要时应保留各自的确切引用而非随意选一。先用原流程控制占用与未知的过渡，保留现有读写语义，仅增加证据，不开放交接。

**位置**：`DepartmentPublicationWorkflowTest#handoffQueueReadsOriginalAttemptAcrossCommittedClaimAndLostAck`；关联 LR-355/361/394、KI-373 与营销 4.7。

## LR-396 在售 MQ 交接切片以逻辑发布目标为一项

**结论**：同一签名部门内，从同一经办人的冻结候选与原投递账源一次查询，按投递模式、账号及确切内容 ID 归到逻辑目标。候选全部保留各自计划版和原期限，仅作待复核；真实占用出现后，同目标不再列候选，读取绑定计划、原消息键、回执、尝试版和占用期限。有效占用为投递中，过期占用或已落账的未知为待核实；已入队和已知终结不作为未结项。

**原因**：两个本人实时页在投递中都可能为空，跨快照合并还可能把同一目标算两次。沿用第一投递的业务目标键，不按稿件标题、房源或账号显示名去重；不代原经办人复核用权。独立复核同一签名公司、部门及指派、在岗；不改原账，不续期，不重发。单次查询超过安全上限或发现互斥证据时报错，不交付部分结果。这只是有在售工作流账源的 MQ 局部读面，不是正式快照、交接签收或新授权。

**位置**：`PublicationHandoffQueueLedger`、`MarketingHandoffQueueWork`；关联 LR-355/361/395、KI-373、营销 4.7。

## LR-397 成交双图交接保留真实终审和原投递凭据

**结论**：成交案例不制造在售式准备计划。双图未确认从当前稿头和部门账号的真实独立终审出发，仅作待复核；首发占用出现后只读原尝试绑定的终审、稿修订、图组、原消息键及回执。只按同账号同逻辑稿抑制候选，不能通过升版把已有未知的稿再变成待确认。

**原因**：双图发送使用独立终审号作为账源引用，任务编号的结构不是归属证据。占用阶段按原账中的期限区分进行中和未知；已落账未知、占用过期均不重发、不写回。查询候选检查当前稿头，读取已存在的原尝试则不把现在的图或稿换进历史。签名公司、部门、指派与在岗缺其一即不出具范围。仅双图案例读面，不包括单图或全部未结，不产生产权、签收或办理授权。

**位置**：双图读面现已并入 LR-398 的 `PublicationHandoffCaseLedger`；关联 LR-358/394/395/396、KI-373、营销 4.7。

## LR-398 成交单图和双图共享一项交接发布目标

**结论**：在一个账源读取里汇合单图图文包、双图图组以及 MQ 原尝试。单图仍核确切正文摘要、预览和来源；双图仍核图组与确认。以首发的账号、渠道和逻辑稿为一项。当前有效终审只作待复核，若目标已有占用、未知或其他尝试，不再从另一图模式冒出新候选。原尝试仍保留原稿版、原终审、原包或图组、原消息键和回执。

**原因**：发稿环节本就按同账号同逻辑稿共用首发键，交接不能从两个按图模式独立查询的页面拼接，或因更新稿件而释放旧尝试。其他账号和其他稿是不同目标。只读验证，不推导新用权、不续期、不确认或投递；跨来源正式快照及逐项签收仍未接。

**位置**：`PublicationHandoffCaseLedger`、`MarketingHandoffQueueWork#readCases`、成交案例签名首发验收；关联 LR-358/395/397、KI-373、营销 4.7。

## LR-399 三类未结工作共用读版本，指派与在岗须另读最新

**结论**：同一已验范围内，交易稿、在售 MQ 和成交案例 MQ 共用一个只读事务快照，发布有效期按一次数据库时间分类。交易稿与发布目标各保留确切 ID；两种发布账源若同时报告同一目标，视为冲突而非随机取一或重算两项。源失效不返回空清单，内容或状态变更须拒用旧清单。

**原因**：三个各自正确的查询也会混入不同提交版本。MySQL InnoDB 使用可重复读；H2 在同一级别下可能混入读取新表时的已提交变更，隔离验证改用可串行化。指派、部门及在岗不能借旧快照复验，完成读面后必须核对最新证据；复核并不拿锁、提交签收或授权后续写入。

**位置**：`MarketingHandoffOpenWorkCut`、`MarketingHandoffMaterialCutTest#openWorkCutUsesOneSnapshotAndDoesNotHideNewerEvidence`；关联 LR-347/393/394/396/398、KI-384、营销 4.7。

## LR-400 素材与未结工作同读版本，但不借素材旧页证明联合完整

**结论**：沿用 LR-393 的三类本人素材账源、唯一作品检查和 500 项上限，在 LR-399 的事务内读取；原作、衍生、外来私图包括从未用过、从未共享者，保留版、范围及实际衍生来源。核对时仅素材变化也要拒用旧清单。任何一源不可读、素材冲突或超限，不返回部分清单。

**原因**：已有素材冻结编号只证明旧素材截面，与之后读取的稿和投递状态可能不在同一提交版本。复用同一公司指派、签名部门和在岗证据不代表扩张素材共享范围，照旧只读本人素材，不拿他人的私图补齐，不制造新冻结编号或办理凭证。联合清单仍缺未结失权处置等来源及逐项签收。

**位置**：`MarketingHandoffMaterialCut#readSource`、`MarketingHandoffOpenWorkCut`、`MarketingHandoffMaterialCutTest`；关联 LR-347/393/399、营销 4.7。

## LR-401 站内交接复核已落账的连续失权，保留原处置期限

**结论**：联合快照按原实际发布人、签名部门和确切账号绑定读取站内成功回执下已落账的未结失权。用具体图片 UUID、版本及确切用权历史复核；已恢复许可和已办结不加入，到期未结仍保留原期限。同一实际投递的各图逐项保留，不按同稿合并独立目标。新一轮失权未落账或绑定错版时拒绝出具清单，不回用旧期限。

**原因**：原人工盘点页的落账状态只是待复核的线索；重新授权可早于定时写回。复用现有连续失权算法，在同一只读快照中读证据，比照写端的原图及用权范围，不执行写端加锁或终结逻辑。到期标记不是展示核实或下架结论。MQ 入队不证明外部已发，也不借站内规则计算 MQ 的三天，其他留待接入。

**位置**：`PublicationRightsDispositionLedger#readSiteHandoff`、`MarketingHandoffOpenWorkCut`、`MarketingHandoffMaterialCutTest#siteLossCutPreservesOriginalReceiptsAndDeadlinesWithoutClosingOrRenewing`；关联 LR-347/399/400、4.5/4.6/4.7。

## LR-402 双图 MQ 失权按原入队图位复核，不借站内处置截止

**结论**：在联合只读快照中读取原发布人、部门及匹配账号下已入队的成交双图。沿用核对原终审、原图组和逐图摘要的同一投影，保留消息键、原回执、稿版、原许可结束时间以及需复核的同范围替代权。不同账号不混用替代权；同账号的替代权也不恢复原终审，不改变原投递。

**原因**：本人分页只覆盖单账号，且入队证明不是实际渠道发布。盘点优先校验候选所依赖的两幅原图，再排除两项仍有效的记录；不能丢一幅后算作空项。绑定变更、部分证据缺失或超过 500 个原尝试时明确拒绝，不拼页、不从现在的稿推回旧图。不写落账、通知、三天截止、下架或补投，站内失权仍独立处理。

**位置**：`PublicationTargetHistory#groupQueueEvidenceForHandoff`、`PublicationVerificationQuery#readGroupQueueLossHandoff`、`MarketingHandoffOpenWorkCut`；关联 LR-347/399/401、营销 4.5/4.7。

## LR-403 成交单图按原包盘点，单图与双图不能重复计算目标

**结论**：只有确切已入队回执、账号绑定、单图终审、原冻结包及原图许可相符，才能盘点。通过原去识别确认和素材版本重算同一冻结摘要；不读当前稿头、不猜第二幅图。原撤回与原到期取较早时点，原账号同范围替代权只标需复核。联合盘点若单图和双图同时报告同账号同稿，须明确冲突；同稿另一账号独立。

**原因**：换稿、延迟撤回或另一账号补授不会改写原入队事实。只对看出的确切失权给出原回执和失效时间，缺少原图许可到期记录、实际使用版不符、绑定换版或候选超过上限时不交付截断或空清单。入队仍不证明外部已发，不使用站内三天处置，不发出任何新消息。

**位置**：`PublicationHandoffSingleQueueLossLedger`、`TradeCaseImageRightSubject#frozenHash`、`MarketingHandoffOpenWorkCut#assertDistinctQueueLosses`；关联 LR-347/399/402、营销 4.5/4.7。

## LR-404 在售 MQ 失权按原冻结顺序与原用权交叉核对

**结论**：在售已入队的图片失权同时核对原工作流的冻结稿、素材顺序、冻结索引、实际用权和确切账号绑定；只列原许可在数据库中记载的撤回及原回执。原目标按账号和稿归并，在售与成交同时报告同一逻辑目标时拒绝；不同账号分别列，同账号的替代许可只提示复核。

**原因**：在售的原许可账源没有独立到期，计划和发送占用期限均不是许可失效时间。冻结索引没有图序，使用工作流原冻结资产顺序而非 UUID 排序或现行图库；原索引、用权、账源数目或绑定不符均拒绝，不把断链报告为空。只读联合快照，没有外渠已发结论、站内三天期限或后续处置。

**位置**：`PublicationHandoffListingQueueLossLedger`、`MarketingHandoffOpenWorkCut#assertDistinctQueueLosses`；关联 LR-347/396/399/401/402/403、营销 4.5/4.7。

## LR-405 部分联合盘点留档不能替代全量未结和签收

**结论**：联合历史与素材历史独立。每版封存同次读取的确切引用、只留必要字段的载荷、读取时点及绑定指派/在岗版本的摘要。相同头可去重；并发以同一槽位及原头检查拒绝旧读覆新。旧版本回读不看现行源；复用前另做实时对照，拒绝状态、权限或版本漂移。

**根因**：直接拼各来源当前视图会丢掉原回执或篡改历史；旧外渠、恢复和全域失权来源尚未完备，不能把空缺当零。即便已接来源对照相同，也不能签收、办结或续处置期。

**位置**：`MarketingHandoffJointArchive`、`MarketingHandoffOpenWorkCut#observe`、确切管理清单迁移 2080，关联 LR-347/393/399–404、营销 4.7。

## LR-406 本人待恢复索引不能证明原任务的组织归属

**结论**：未结候选以运行、活跃请求、未完成原命令以及执行租约为准。本人当前签名只约束谁在查，不能把其中的部门填作未结记录的原部门；当前两套账源也不能只凭运行号合并成一项。

**根因**：历史 Agent 原命令表不保存可供交接核对的组织及确切稿版引用。部门变化后本人仍可查询同一原记录，既不授权接手，也不说明哪个部门应盘点。跨库的域回执可能先于 Agent 结束记录，缺少同一版证据时不能将两次读取认作同一事实。

**位置**：`SupervisedDraftStore#recoverable`、`SupervisedDraftCoordinator#recoverable`、`SupervisedDraftRecoveryHandoffEvidenceTest`。相关 LR-347/399/405、营销 4.7。

## LR-407 原营销命令的组织证据与新命令一起写入

**结论**：只在新命令的受信准入里取已验签组织和权限版本，以原运行、请求为主键，与原命令及执行占用在同一事务插入。字段不足不猜，重放、恢复、续租、终态不补写。无新读入口。

**根因**：写在外部送达之后会漏掉传输不确定的原请求；恢复凭据只证明此时是否有权，不证明原组织。独立窄表不接触原稿、会话或签名，也便于旧版本不依赖新表。

**位置**：`SupervisedDraftCoordinator#recordNewCommandOrigin`、`SupervisedDraftStore#insertCommandOrigin`、2090 受管迁移及 `SupervisedDraftRecoveryHandoffEvidenceTest`，关联 LR-347/405/406、KI-385、营销 4.7。

## LR-408 部分留档可以逐项复核，不能凭签齐猜成全量

**结论**：从同一当前联合归档生成每个确切项目的窄引用和摘要，稿与同稿待审合一，站内失权保留独立事件及原回执截止。独立读取最新指派、在岗和业务版本后，向复核器交付部分清单而非完整授权。

**根因**：一张私图、一个待审稿和一个失权事件可在隔离边界走通同一人签收，却不能证明现实没有未接来源。若拿测试签足或历史回执直接办结，就会漏权、错接或延长原处置期。

**位置**：`MarketingHandoffJointArchive#reviewEvidence`、`MarketingHandoffReviewItems`、`MarketingHandoffMaterialCutTest#minimalSignedHandoffUsesRealArchiveAndRealDeadlinesButPartialCoverageBlocksClosure`，关联 LR-347/399/405、营销 4.7。

## LR-409 交接登记与接手人的逐项签收是两种授权

**结论**：Auth 的指派、在岗核实只返回同公司经纪身份。Marketing 的联合归档是登记管理员的核验面，接手人持本人素材操作权限，甚至持登记操作，都不能借它领取原经办的私图或事项。正式签收不能用这两项权限或普通素材权限顶替。

**根因**：允许某人承担交接不等于允许其读取原资料或操作每件事项。未来准入须以接手人本人签名绑定确切清单、事项摘要及指派版本，由领域权威逐项核对当前权限；持久回执只留必要引用。资料访问、实质处置、期限和办结仍另行校验。未接该权限源时不写正式回执。

**位置**：`MarketingHandoffIdentityQueryTest#assignmentAndDutyIdentityDoNotGrantReceiverAcceptance`、`MarketingHandoffMaterialCutTest#minimalSignedHandoffUsesRealArchiveAndRealDeadlinesButPartialCoverageBlocksClosure`、LR-347/408、KI-386、营销 4.7。

## LR-410 私图交接签收许可不授予原图访问或实际处置

**结论**：仅针对联合归档里的一项私有导入，专项发起人签名登记一份限时许可。指定在岗经纪人再以独立操作、原请求签名、同公司部门和经纪映射签收。以当前的指派、在岗、归档和原素材票据摘要为准，旧版和撤回不复活。同一许可同键只留一份回执，不接办结。

**根因**：指派只回答谁来接；同公司或旧管理员身份不能发权。签收只回答某人收到了哪一版事项，不应把取图、共享、发布、处置或转移绑定到同一动作。受管记录只留确切引用、摘要及操作事实，不复制图片、账号或私人上下文。隔离验收以独立签名操作与真实许可表联验；没有网关映射、现网角色授予或正式提交入口。

**位置**：`MarketingHandoffItemReceipt`、`MarketingHandoffJointArchive#verifyPrivateReceiptItem`、受管迁移 2100、LR-347/408/409、KI-386、营销 4.7。

## LR-411 待审稿与站内失权签收复用原领域状态，不靠归档状态继续办

**结论**：未结事项按确切类型和引用独立落收讫。稿件与同版的原待审回执是一项；读取现行稿头及原待审状态，与归档不一致就拒绝。站内失权按原投递、原回执、实际用图、失权事件及原截止复算独立许可；已恢复或已完成不继续签收。跨过原截止只改变到期提示，不得重置期限或视为已经办结。

**根因**：封存只证明盘点时看到的事实，不能给迟到签收自动开绿灯。工作类发起、接手操作与原私图权限分开，受管 2110 单独保管待审、失权许可和回执，2100 表与私图入参不变。三项签齐仍不是完整盘点，未加正式入口、资料授权、实质处置、移权、通知或办结状态。

**位置**：`MarketingHandoffItemReceipt`、`MarketingHandoffJointArchive#verifyPendingReceiptItem`、`TradeMarketingDraftRecoveryService#readPendingReceiptDraft`、`PublicationRightsDispositionLedger#readSiteReceiptLoss`、LR-347/405/410、KI-386、营销 4.7。

## LR-412 办结前复核直读受管收讫，部分账源永不转成通过

**结论**：同时有指派和两类签收授权的内部核对者，以原指派和当前部门限定确切归档版。在同一可串行化只读事务对照 2100/2110 许可、回执以及真实领域账源。拒绝其他接手人、重复回执、旧指派或在岗版、事项摘要和有效期不符。未签、已撤或过期、当前无法签收分别计数；当前业务头或许可在二次检查有漂移，拒绝返回旧样本。

**根因**：一次签收成功是历史，不代表下次提交仍有权；调用方转交的签收列表或可见项计数都不是当前权威。原位检查允许指出缺口，不写审计结果、关账票据或业务状态。联合清单未证明全量，三项均有效也返回 `INCOMPLETE_INVENTORY`。诊断不替代未来提交与复核的原子边界。

**位置**：`MarketingHandoffReceiptAudit`、`MarketingHandoffJointArchive#reviewEvidenceForReceiptAudit`、`MarketingHandoffOpenWorkCut#observeForReceiptAudit`、LR-347/405/410/411、KI-385/386、营销 4.7。

## LR-413 原 SAVE 关联按受信原命令和确切回执，不按运行号猜稿

**结论**：Marketing 在版本化 Agent A2A SAVE 准入下，绑定原经办、公司、部门、原请求及根信封；续办出现原部门的真实保存回执时，在同一事务关联确切续办信封、结果 ID 和持久稿版/摘要。Agent 在独立账源按同一原组织和请求，从当前未完成调用或已接受原交换核对相同根与续办信封。确切结果存在但 Agent 未收到，只记「域已保存、Agent 结果未知」，待恢复仍保留，不再发送原命令。

**根因**：一个运行可有多个保存和审核；本次签名部门、运行号相同、客户端报稿版或读取当前稿头都不足以补写原事实。回包丢失不代表保存没发生。缺原组织或与原范围不符的处理不猜补；升版后旧原回执仍可查但只算历史。此对账不是跨库原子快照、复用授权或全量交接。

**位置**：受管迁移 2120、`MarketingDraftJdbcStore#recordSaveLineage/readSaveLineage`、`SupervisedDraftStore#readSaveLineage`、`MarketingSaveLineage`、LR-406/407/412、KI-385、营销 4.7。

## LR-414 待恢复盘点按受信原组织只读分类，不丢原命令

**结论**：Marketing 仅在已验签的专项读取权限、当前指派/在岗和确切归档仍有效时签发短期盘点请求。Agent 校验受信服务签名，按原经办和原公司/部门扫未完成原命令，签回限定范围及观察时点；Marketing 复核原请求随机号、回签、当前授权，再对照自己的受管保存回执。结果区分域已保存但 Agent 待核、尚无可信稿版、历史稿版，以及同范围中无法分类的命令。尚未证实全量的标记始终保留。

**根因**：把无原属旧命令或其他部门的任务凑进本部门会误交接；无可信范围也不能算零。换请求或归档、过期、撤岗、无法验签都不能用来收旧证明。不借用原用户会话，不把两库相继观察伪装成原子快照；每条待核命令仍单独保留，无自动重试或办结。

**位置**：`MarketingRecoveryInventoryProof`、`MarketingRecoveryInventorySource`、`MarketingHandoffRecoveryInventory`、LR-406/407/412/413、KI-385、营销 4.7。

## LR-415 普通在售稿退回按原决定确切对账，不靠共用的提交运行号

**结论**：Agent 从原 DECIDE 的原组织、请求键和未完成调用取决定信封 ID、待审回包、审批 ID、原稿版及规范化摘要；不会将先前 SUBMIT 的请求键当作当前审核请求。Marketing 从实际写入的审核事件和受管回执独立核对相同字段及真实稿版，只有版本化服务验证出的相同公司、部门才可作此证据。回包丢失时可读为「已退回、Agent 待核」；稿件升版后原回执仅是历史。

**根因**：一个运行内可多次提交与审核；共享运行号、猜测旧归属或重放旧客户端回执都不能证明是哪次请求写了什么。只读盘点检查原请求双向服务签名，不触发新决定、不复用审核、不自动回填或恢复，没有对外入口、签收或办结能力。退回不需要房源续办；普通审核通过的确切续办另见 LR-422。调价、其他路径与完整交接未证；兼容无退回扩展的原盘点签名字节。

**位置**：`MarketingReturnLineage`、`SupervisedDraftStore#readPendingReturn`、`MarketingDraftWorkflowService#decide`、`MarketingReturnLineageReader`、LR-407/412/414、KI-385、营销 4.7。

## LR-416 冷启动发布回验先验证签名读就绪，再断言原业务

**结论**：HTTP 活性、TCP 和登录是不同信号，都不能独立证明业务经 Gateway 的 Auth 签名已可用。演习在已启动且拿到两份合成测试账号登录后，先经同一个网关路由签名查询不存在的运行。两账号都收到确切的领域不存在才开始读取原稿、测试隔离与重放原号；只允许在不同的只读就绪对象上等待明确的依赖未就绪，超时或其他拒绝立即失败。

**根因**：Gateway 的 Auth 直连短时失联会返回 503；它既不是该房的越权 404，也不表示结果丢失。就绪探测不读真实业务对象、不重试验收断言、不执行发布或调整权限；测试通过也仅能说明隔离环境在就绪后可恢复，未证明目标接流量策略。

**位置**：`scripts/verification/packaged-listing-source-rehearsal.py#wait_signed_agent_reads`、KI-387、营销 5.1/5.2。

## LR-417 回切恢复写入用独立私稿，不以重放发布证明恢复

**结论**：回切候选允许一次新的业务写，但新稿只引用已核同房及过户依据，不改原已审/入队稿。只在隔离单图演习显式开启，新版恢复写时仍禁 MQ 生产者与外部渠道。原权限拒绝和按人幂等不变；验收必须从实际网关、MySQL 和原 Broker 单独取证。

**根因**：候选起服或原回执读回只证明可读，不能推断写库可用；再点原发布却可能触发不必要的状态变化。采用一个新私稿既能证明写回数据库，也能用原键定位任何非预期投递。历史 Agent 仍不得为通过演习获写权限，目标环境与安全重新启用发布另验。

**位置**：`packaged-sale-readonly-rollback.sh`、`packaged-listing-source-rehearsal.py`、`PackagedConvertedCaseRightsLedger#verifyRestoredDraft`、LR-197/416、KI-376/387、营销 5.2。

## LR-418 在售稿首版入队从空主题观察明确确认，不借成交回执

**结论**：真实 Gateway/Auth 验发在售图文时，同一在售房的挂牌事实、审批稿版、独立用权许可、实际带标示预览和本次确认生成的消息必须绑定。专用主题在计划准备之后仍为空；只有本次原经办明示确认得到 `ENQUEUED`，才在同一主题按原键读回唯一消息和审核预览摘要。合成正例不授生产权限，不触发外部发布。

**根因**：成交案例直接入队与在售计划确认是两个入口。不能把买卖过户链的 ACK 或 HTTP 200 当作在售发布成功，也不能只验消息数量却漏掉错稿版、错计划和替换审核图。独占入队验证支路在过户前结束，不用失败夹具代替当前签发，不混入成交用权。

**位置**：`packaged_onsale_mq_probe.py`、`run-packaged-listing-source-rehearsal.sh`、`MarketingMqRecoveryProbe` 的在售模式、营销 4.4/5.1。

## LR-419 待确认计划在撤权后仍可追溯，但不能生成投递尝试

**结论**：在售计划已冻结的正确稿版与显示过的图片不意味着当前仍有权发布。明确确认时重新检查同一图权；独立审核员撤回后，同计划得到耐久的业务拒绝，原经办只能读原计划和失败结果。留拒绝审计，不占发布尝试；不得自动恢复、换号补投或把原稿改为退回。

**位置**：`packaged_onsale_mq_probe.py` 撤权分支、`run-packaged-listing-source-rehearsal.sh` 隔离 MySQL 和 Broker 独立核对，LR-418，营销 4.4/5.1。

## LR-420 确切未结稿由接任人以本人签名命令收讫

**结论**：Auth 目录的原指派和独立在岗回执只证明谁可以被指定，不自动授予任何办理。管理员的明确事项许可，与接任人的独立账号、专项签收权限及原请求分别验真。内部入口按确切原字节验签，固定路径、交易稿类型和规范化格式，只产受限收讫。原号同回执；换账号、换命令、换版本或借旧授权均不可替代当前签收。

**根因**：同店或已获核身不等于已接手。历史有效回执不应覆盖当前稿件，再次确认不是执行原待审、获取原图或移权。缺正式传输、全量盘点与最终复核时仍不提供办结权限。

**位置**：`MarketingHandoffTradeReceiptAdmission`、`MarketingHandoffStation`、`MarketingHandoffItemReceipt`、LR-407/408/411/412、KI-386、营销 4.7。

## LR-421 交接身份核验演习的 RPC 默认不导出

**结论**：Auth 核验单独使用演习 RPC；授权主开关、`handoff-rehearsal` profile 与 `auth.authorization.handoff-identity-rehearsal=true` 缺一不注册。演习只允许 JVM 内调用且不登记到注册中心；开启后缺显式营销服务操作、用途和至少一个专项动作，或者回执密钥配置错误，则拒绝启动该演习。核对调用服务及对应密钥许可、原命令和人员的当前权限后才签短时身份事实。

**根因**：普遍的 Auth RPC 调用权不是人员盘点权；查询回执不证明在岗，也不等于接手方签收。应用的 JVM 内演习不能代替目标环境验收；另用仅存在于测试源的 IPv6 环回提供方复用同一验签，验证实际跨 JVM 传递及受管写入。测试核验不允许退回标准流夹具，未启用服务发现、生产路由或全量办结。

**位置**：`MarketingHandoffIdentityRpcConfiguration`、`MarketingHandoffIdentityAdmission`、`MarketingHandoffIdentityQueryTest`、`MarketingHandoffIdentityRehearsal`、LR-408/420、KI-386、营销 4.7。

## LR-422 普通审核通过必须用原决定和确切复核回执同时对账

**结论**：普通在售稿的 `APPROVE` 先返回待房源复核，不能据此认定已经通过。Agent 从原请求自身已收的两个环节关联原决定、房源结果和唯一待确认续办；签名盘点新增字段覆盖续办号、等待号、依赖、观察及确切请求摘要。Marketing 只在原审核及复核结束同组织、通过行和原续办成功回执可同时验证时标示「已通过、Agent 待核」。新版不沿用旧审批。老数据证据缺失不补猜。

**根因**：批准意向和正式批准相隔一次房源复核，运行号、待复核回执或相同稿版均可能属于另一笔。兼容已有退回签名原字节，新增部分不能删掉或改成退回；不重发命令，不更改自身确认结果，不允许签收或办结。

**位置**：`MarketingReturnLineage`、`MarketingRecoveryInventoryProof`、`SupervisedDraftStore`、`MarketingReturnLineageReader`、LR-415、KI-385、营销 4.7。

## LR-423 保留原稿价格的审核回执必须同时关联原审批和本次调价决定

**结论**：普通在售稿先批准原稿，房源调价后另有一次独立的「保留原价」决定。盘点用原审批号、实际展示的调价通知摘要、该次决定号和确切房源续办同时核对；通过行仍用原审批号，不用保留决定的编号。只有成功回执、正式通过行和同次留价事件都在，才能标为「已通过，Agent 待核」。

**根因**：原价再次变化可产生多次通知和选择；只命中原审批会把下一次重审、文字改价后的新稿或历史决定误作通过。旧通知无授权范围、无摘要、再次调价尚在等待、改稿重审都不补写或猜测；盘点不改变原命令结果，不重审、补发或办结。

**位置**：`MarketingReturnLineage.PriceChoice`、`SupervisedDraftStore`、`MarketingReturnLineageReader`、LR-422、KI-385、营销 4.7。

## LR-424 未使用私图签收以确切类别和当前作者账本为准

**结论**：未发布、未共享的原作、衍生作、私有导入共用原专项许可和本人签收。原命令格式及已有回执不变，事项摘要绑定归档内唯一 UUID、类别、图版及确切衍生谱系。同 UUID 多账源不能签；已发布、图版变更或撤权不接受旧票据。签收不是读取、共享、再创作或发布许可。

**根因**：只列素材并不等于接任人签收；只凭 UUID 或摘要也不能跨类别借权。签收在串行事务中锁实际作者行，只按本次 UUID 读取三个账源，提交前重新核对现行指派、在岗及稿版。盘点用原归档反解历史 UUID，不将旧导入回执错算为原作。不更改原图、源谱系、授权及来源范围，不提供正式入口和办结。

**位置**：`MarketingOwnedMaterialInventory`、`MarketingHandoffJointArchive#verifyPrivateReceiptItem`、`MarketingHandoffReceiptAudit`、LR-410、KI-386、营销 4.7。

## LR-425 在售 MQ 签收以原投递尝试为准，不把未知当作待发

**结论**：同一渠道、账号、稿件的多个候选仍只盘一项，均待复核而不可签。已经真实占用且未过期，或已在投递账本明确记录结果未知的在售尝试，才可由指定在岗接任人用专项许可和本人签名收讫。以原消息键唯一定位，摘要绑定原回执、目标、计划、各版本和状态；冻结计划逐图核对原尝试记录。租约过期但仍未落账，以及已入队/已知结果的项不签。

**根因**：盘点发现过期并不等于投递账本已记未知，签收也不代表可再发。同目标有竞争记录、缺确切计划或版本不同都不能用一条回执覆盖。签收事务锁原尝试并以数据库时点核对，状态变化要重新盘点、重新授权；历史回执保留而不激活，不改原占用、回执、期限、权限或消息。仅在售真实尝试，不覆盖成交案例、仅有计划的目标或全量办结。

**位置**：`PublicationHandoffQueueLedger#lockReceiptAttempt`、`MarketingHandoffJointArchive`、`MarketingHandoffReceiptAudit`、受管迁移 2130/2140、LR-420/424、KI-386、营销 4.7。

## LR-426 成交单图与双图按原终审和确切尝试统一收讫

**结论**：成交另设签收类别，单图和双图共用其确切原尝试入口。事项摘要绑定原终审稿版、模式、冻结图包、原投递快照和同一消息/回执。双图按原位置核对每张图和它的许可；不按同图集合重新排序。只有实际活动占用或原账已记结果未知可签，等待、超时未落账、明确结果不能签。

**根因**：同一成交目标共用逻辑首发键，不能从键猜单图还是双图；缺终审或原图位不等于没有未结业务。投递用权表是原事实，只核对确切声明，不读取图文、重做审批、更新当前用权或获得发送权。收讫时锁原尝试、复查同目标竞争和当前归档；换稿、换图位或换模式不复用旧许可。旧部分归档缺新增原投递引用时，必须重新盘点，不补写旧快照或旧回执。

**位置**：`PublicationHandoffCaseLedger`、`MarketingHandoffJointArchive`、`MarketingHandoffReceiptAudit`、受管迁移 2150、LR-425、KI-386、营销 4.7。

## LR-427 已入队失权交接按原图位和实际失效事实收讫

**结论**：在售、成交单图、成交双图的失权项按原消息键与图位分别签收。摘要绑定原回执、渠道账号、稿件/计划或终审版、图与原许可、实际撤回或到期时间及已有许可期限。另一图位、另一个失效时刻或已有替代授权待核都不能沿用许可。外渠状态仍是未核实。

**根因**：原入队与外渠发布不是一回事，签收与实际处置也不是一回事。事务锁定原入队尝试，以数据库时点按该消息键从已受信的失权账源复核原图位与覆盖情况；不拿整篇失权、旧快照或“又有新许可”推定已处理。保留原期限，外渠没有处置期限时不造站内三天期限。不重投、续租、通知、下架或办结。

**位置**：`MarketingHandoffQueueLossReceiptEvidence`、`QueueLossHandoffRead`、受管迁移 2160、LR-425/426、KI-386、营销 4.7。

## LR-428 办结诊断保留两侧证据，不将数量相加

**结论**：同一当前交接归档的 Marketing 签收复核和 Agent 恢复盘点可并列看，任一方缺本次权限或有效证据则不返回联合结果；全量和正式办理仍显式阻断。

**原因**：两个服务有不同事务，同一稿和该稿原恢复命令可能同时出现；已签、没有可签事项或已知命令为零都不等于全部待办为零。无法核实旧原组织只能留作覆盖缺口，不能用当前权限反推。

**位置**：`MarketingHandoffRecoveryInventory#inspectClosure`、`MarketingRecoveryBridgeChecks`、LR-415/427、KI-385/386、营销 4.7。

## LR-429 未结交易稿只认当次写入的原组织

**结论**：受管迁移 2170 独立保存初版签名组织及确切稿版，后续只沿同一公司、部门和经办人、已证相邻版续记。旧稿和改店后另存不补猜；同号重放只复用原回执。

**原因**：本人能编辑不等于任何现部门都是原归属。盘点按稿头、原组织、原作者与摘要交叉核对，只补已证未送审与退回，不能给旧版或他人代办；待审回执、发布和正式接任是独立状态和权限。

**位置**：`TradeMarketingDraftService#recordOriginalScope`、`TradeMarketingDraftRecoveryService#readScopedUnsubmittedOrReturned`、`MarketingHandoffRecoveryInventory#inspectClosure`、LR-428、KI-386、营销 4.7。

## LR-430 未送审与退回稿沿用确切签收而非通过待审

**结论**：受管签收复用 `TRADE_DRAFT`，但只有冻结稿的版、状态和摘要等于当前已验证原组织记录才可签未送审或退回。待审仍核原确切待审凭据，不向独立分支借用依据。

**原因**：把所有未结稿视为待审会混淆不同业务事实；仅留原公司门店也不能放行改稿后的旧签收。缺源不签、不把历史当新授权，原受管回执作为历史保留。

**位置**：`MarketingHandoffJointArchive#verifyPendingReceiptItem`、`TradeMarketingDraftRecoveryService#readScopedDraftForReceipt`、LR-429、KI-386、营销 4.7。

## LR-431 交接中先分清发布前候选与已有尝试

**结论**：当前交接归档可独立核对在售待确认和成交单、双图终审；冻结引用、部门账号和有序图位分别核对。已有原尝试不再列作发布前待办。

**原因**：同目标可能有多份冻结计划，三类来源也不能相互借用。只读诊断重读两次授权快照，不能从索引、图数或无结果推定可发、可签或已办结。当前发布权限和用权仍以正式执行校验为准。

**位置**：`MarketingHandoffJointArchive#diagnoseBeforeSend`、`PublicationHandoffBeforeSend`、`PublicationWaitingQuery#frozenQueuePlanMatches`、`PublicationHandoffCaseLedger#hasExactFrozenDecisionImages`、LR-425/426/430、KI-386、营销 4.7。

## LR-432 在售发布前签收按原计划而非投递消息

**结论**：待首次确认在售计划使用独立 `LISTING_WAIT` 收讫类型，标识实际计划 UUID。在原任务锁和可串行化事务中复核原冻结摘要、当前审批稿、原经办人委托、图版、原冻结用权、期限和目标无尝试。

**原因**：冻结引用存在不表示仍可发；新许可不能替换原许可，同一目标已有任一尝试就不能兼记为发布前签收。收讫只保存原事项，不改变投递、归属、权限或期限。

**位置**：`PublicationHandoffBeforeSend#matchesListingWaitingReceipt`、`MarketingHandoffJointArchive#verifyPendingReceiptItem`、受管迁移 2180、LR-425/431、KI-386、营销 4.7。

## LR-433 成交待确认的现行权限和历史过户不能互相替代

**结论**：发布前交接对成交单/双图分别复核原经办人的发布委托、原冻结许可和当前图头，再区分缺少历史过户证据与仅有历史过户证据。没有可信的本次过户核验，两种模式都不得接入签收。

**原因**：双图的短期原证明确认的是终审当时，并不是现在；单图即使原许可仍齐备也不能从标的引用反推过户。只读诊断不借原经办人的签名、不续期、不查询原始交易材料。

**位置**：`PublicationHandoffBeforeSend`、`PublicationHandoffCaseAuthorityRead`、`TradeCaseGroupRightSubject#sourceHash`、LR-431/432、KI-386。

## LR-434 失权通知最后复核原渠道的同一操作

**结论**：在 Auth 和接任查询后、签发通知前，重新确认同一失权事件、原账号绑定和本轮已验的具体 `PUBLISH` 或 `MANAGE`。期间撤权不切换至未经核验的权限，也不确认已发。

**原因**：跨服务验权回包只证明该次 Auth 操作；渠道账号的本地授权可以在等待期间变化。末次读之后不跨服务持数据库锁，网络重试继续由通知服务按事件和收件人去重。不会从签收推出新接任资格。

**位置**：`PublicationLossWorker#notifyEligible`、`PublicationLossWorkerTest`、KI-381/388、营销 4.5。

## LR-435 换版和到期处置以事务中的现行站内展示为准

**结论**：到期任务即使已经读到旧展示，也不能据此撤现行新版；锁定读取发现确切旧版已有换版证据，只记录旧使用已不在展示，不重新置换截止时间或修改发布回执。

**原因**：同一目标可以在旧图失权到期时换入包含相同图片 UUID 的新稿版。账号和图 UUID 相同不代表授权或展示版相同；用当前展示围栏和原尝试锁定核对，避免旧读快照覆盖新版。

**位置**：`PublicationOnSiteDisplay#lockDisplay`、`PublicationRightsDispositionLedger#disposeDue`；并发回归 `PublicationOnSiteDisplayTest#replacementCommitsAfterWorkerReadsOldSnapshotWithoutHidingTheNewDisplay`。关联 KI-389、LR-223、OpenSpec 4.6。

## LR-436 回切后恢复生产者不等于重放待办

**结论**：回退阶段使用只读库和关闭生产者的历史制品。回切候选后，先以原键、原位点与消息字节核对旧回执；原号返回旧回执，另号不能重发。第二份独立稿必须有自己的冻结包、两项用权、终审及经办人显式确认，才产生下一条入队消息。

**原因**：恢复私稿写入只证明数据库可写，既不能证明生产者可用，也不能证明切换时没有补投。旧、新键分别对照真实 Broker、API 回执及冷重启后的 MySQL，避免把其中一路当作另一条的证据。

**位置**：`scripts/verification/packaged-sale-readonly-rollback.sh`、`MarketingMqRecoveryProbe`、`PackagedConvertedCaseRightsLedger`。关联 LR-197/416、KI-376/387/390、OpenSpec 5.2。

## LR-437 本人待办回执恢复仍要有原操作权限

**结论**：已持久化的审核结果可按同一工作、会话和请求编号恢复；恢复动作仍需要原审核权限，不能凭草稿所有权或仍有效的登录凭据取代。撤审核权不撤草稿读写者的本人访问，也不把另一份当前待办改成已办。

**原因**：响应未读不代表事务没发生。恢复读取原结果，不应再次提交决定；管理侧撤的是操作权限，不必吊销整个账号才能立刻收紧待办。用另一份真待办区分「已办为空」和「无权查看」。

**位置**：`SupervisedDraftController#command/pending/approval`、`SupervisedDraftCoordinator#recoveryOperation`、`packaged_marketing_approval_recovery.py`。关联 LR-238、KI-283/323/391、OpenSpec 1.3。

## LR-438 手工稿退回、另存和重提不共用待办

**结论**：退回决定绑定当时稿版和审核号，另存只追加工作稿修订；只有再次明确送审才产生新版待办。原退回同号仍回原理由，原送审重放只保留历史版信息、不能恢复旧按钮，另号旧决定不能作用于新版。

**原因**：草稿、当前审核和历史决定是三个事实。用确切稿版与审核号隔离它们，可以恢复旧操作回执而不回拨新待办。新版审核只批准新版，不给发布资格或生成消息。

**位置**：`SupervisedDraftCoordinator#receiptView`、`MarketingDraftWorkflowService`、`packaged_marketing_draft_resubmit.py`。关联 LR-238/437、KI-392、OpenSpec 3.1。

## LR-439 成交交接证明和日常本人房源读取分离

**结论**：交接使用独立的 Listing 签名域，绑定本次随机查询标识、交接登记及在岗版本、联合归档版本及摘要、公司部门与两人、原稿版和终审、原账号绑定、确切房源版本和过户完成摘要。最长五秒且不能超过本次已验交接范围的更早截止。

**原因**：原作者的可读委托和曾经的终审并不能证明接任人本次有权交接。日常候选沿用相同的已办结摘要字节以保持原稿可核，但不会用该摘要或签名格式发新权限。消费时必须从本次已核范围独立构造预期对象并配置 Listing 专用验签公钥，不能信回执自报的预期对象、期限或信任来源。

**位置**：`ListingHandoffTransferReceipt`、`ListingCompletedTransferBasis`、`LegacyLocalListingSourceAdapter`。仅共享合同和消费验签，不注册签发器、服务调用或新的读取范围。后续接 Listing 权威现况与两侧信任前，成交待确认维持只读。关联 KI-386/393、OpenSpec 4.7。

## LR-440 交接过户事实只查当时和当前都能对上的一条完成链

**结论**：一次查询只核确切房源、版本、原经办人、主占位、签约批准、过户完成和其同一提交版本，重算原完成摘要。换房、换版、提交摘要漂移、更新的材料、同一材料被退回、交易终止或签约撤销时均不能确认。

**原因**：挂牌显示已售、签约通过或历史过户号都不能替代现在仍成立的完成链；为交接把房源按旧经办个人读权重新打开，会把证明变成另一条读取入口。校验只返回布尔值，不投影附件、客户或原始完成号。

**位置**：`ListingHandoffCompletedFacts`、`ListingHandoffCompletedFactsTest`。仅 Listing 本域内部事实校验，不注册服务；签发前仍需验证同一次 Auth/Marketing 的交接与在岗。关联 LR-439、KI-393/394、OpenSpec 4.7。

## LR-441 交接过户核对的预期对象从现行归档生成

**结论**：从已验签的公司/部门管理员范围和同版指派、在岗、归档中选择唯一未发送终审。归档冻住原 Listing 来源、版本和完成摘要；对当前原稿、图包、用权、账号及尝试状态两次只读核对后才生成随机号。期限不超过五秒、原授权或指派在岗时限。双图保留 `mgd-` 原决策标识。

**根因**：管理员给的是事项选择条件，不是房源来源或新的稿件/投递授权。旧归档、历史过户核验、原经办人许可都不能替接任人建立权限。新增原房源来源只用于待确认快照，已投递占用及历史回执的序列化与摘要不变。

**位置**：`MarketingHandoffJointArchive#prepareTransferCheck`、`PublicationHandoffBeforeSend`、`PublicationHandoffCaseLedger`。没有 RPC 或签发器；后续拿到 Listing 回执后须复核相同现行范围，不复用旧权限。关联 LR-439/440、KI-395、OpenSpec 4.7。

## LR-442 成交过户核对的双向签名与回包复核

**结论**：可信 Marketing 服务证明绑定原 Auth 签名请求、当前归档事项和最多五秒的截止；Listing 验公司/部门、管理员操作、专用服务密钥与 ACL，再独立提交一次性随机号并只读复核过户完成事实。签发使用与 Auth、Marketing 均分离的 Listing 密钥。Marketing 收到证明后验签，重新核原稿、在岗、用权和尝试状态，不把证明当作新的办理权限。

**根因**：复用原经办会话会打开非交接房源；只验签不重核就会在等待回包时沿用已经撤回的权利。核对号由 Marketing 生成，防重以该号分域落库，不能靠换外层服务 nonce 或切换 Listing 实例重新核同一次。事实查询可使用 SELECT 账号，随机号只写现有受管防重表。

**位置**：`ListingHandoffTransferRequest`、`ListingHandoffTransferIssuer`、`MarketingHandoffTransferCheck`。只在隔离演习明确装入两个实现，不注册任何默认 RPC/HTTP 端、信任配置、权限、队列或办理。关联 KI-393/394/395/396、OpenSpec 4.7。

## LR-443 成交待确认签收与原投递、当前过户证明分开

**结论**：未起投递的单图终审增加独立 `CASE_WAIT` 收讫，原终审 UUID 不是 MQ 消息键。管理员按原事项签发许可，指定在岗经纪人必须另签同一许可与原请求键。Listing 核对在写事务外完成；签收事务按原投递顺序锁渠道账号、部门绑定、原委托，再锁原稿头和队列目标、重核现行归档、原用权及有效期，仅在本地复核专用签名。重复原键回同一回执，改键不另写。

**根因**：签收不能代替经纪人确认发布，也不能把管理员证明当成接任权限或让客户端提交证据对象。落库的历史签收更不能替代以后办理时的 Listing 现行核验。

**位置**：`MarketingHandoffItemReceipt`、`MarketingHandoffJointArchive#verifyWaitingSingleCaseReceipt`、`PublicationHandoffCaseLedger#lockCurrentWaitingSingleReceipt`、受管迁移 2190。联合办结诊断仍不把这类历史收讫算作已复核；未注册正式入口。关联 LR-442、KI-397、OpenSpec 4.7。

## LR-444 单图交接复核只认可本次重新核对的回执

**结论**：默认诊断不计历史 `CASE_WAIT`。有本次管理员的精确事项签名时，在本地快照事务外向 Listing 重新核对。复核只纳入同一归档、同一终审的既有收讫；读快照及最终返回前重新检查指定在岗人、原稿、渠道用权和无投递尝试，并校验证明时限。结果仍是部分清单。

**根因**：历史收讫证明当时签过，不说明过户、权限或待发送状态现在仍有效。复核不再写回执、不触发 MQ、不授予处理权限，也不把单图证明用于双图或其他事项。

**位置**：`MarketingHandoffReceiptAudit#inspectWithTransfer`、`MarketingHandoffJointArchive#recheckWaitingSingleForAudit`。不注册正式入口。关联 LR-443、KI-397、OpenSpec 4.7。

## LR-445 双图待确认用完整终审键签收并复核

**结论**：同一成交的双图终审保留 `mgd-` 前缀，和单图 UUID 共用 `CASE_WAIT`、与已投递的 `CASE_MQ` 隔离。按原终审、原稿版和指定在岗人绑定；本次过户证明不能在同套房的单图、双图之间互用。双图正文许可和两个有序图位都要有效；任一图失权或版次不符，签收及办结前复核均拒绝。

**根因**：同套房和同一过户事实并不能证明是同一套图或同一份许可。去掉原终审前缀会丢失模式，历史双图核对也不代替当前过户证明。

**位置**：`PublicationHandoffCaseLedger#waitingReceiptSubject/lockCurrentWaitingReceipt`、`MarketingHandoffReceiptAudit#inspectWithTransfer`，受管迁移 2200。仍为内部部分清单，无投递、代办或正式办结。关联 LR-443/444、KI-397、OpenSpec 4.7。

## LR-446 首次站内失权没落账时不能返回零待办

**结论**：交接盘点从同一原经办、同一部门的站内成功发布用图反查。原许可已撤回或找不到、且该图从未记录过失权时，在同一只读快照核对原绑定、原稿版/图版和完整的精确许可历史。仍有精确有效覆盖才可不计；无覆盖或证据不全，拒绝清单和归档，不补写失权或延长原期限。

**根因**：只从待处置行起查，会漏掉首次失权发生后、异步处置任务写账前的窗口。原成功回执和每图的用权历史在同一个域有据可查；这不等于知道其他渠道、旧绑定或全部业务来源。入队、被核实未发布和其他经办的目标不属于这一步。

**位置**：`PublicationRightsDispositionLedger#requireFirstSiteLossRecorded`。盘点仍为部分覆盖；另见 LR-445、KI-397、OpenSpec 4.7。

## LR-447 成交交接的多项签收必须在同一当次复核中成立

**结论**：批签名固定原经办、指定接任人、部门、指派、归档版和一组不同的原终审。Listing 针对每项分别验同一个批签名并签发短期证明；Marketing 在同一个快照比对既有签收，并在返回前复核原事项和每张证明的时限。任一事项不成立就不返回可相加的部分结果。

**根因**：两次单项检查可能分别处在不同的稿件或授权状态，不能把各自通过的计数相加。单项原签名不能换成批签名，同房的单、双图终审也不能共用一张证明。只覆盖部分账源时仍然不允许办结。

**位置**：`ListingHandoffTransferRequest.Batch`、`MarketingHandoffReceiptAudit#inspectWithTransfers`、`MarketingHandoffTransferCheck`；沿用原 Listing 短期签发和防重，不注册正式 HTTP/RPC、权限或通知。关联 LR-444/445、OpenSpec 4.7。

## LR-448 Agent 保存待恢复只挂到同一归档的确切业务稿

**结论**：Marketing 快照保存现稿版的可信 SAVE 原组织及确切域回执，与 Agent 本次签名的原命令核对。合并清单按稿号、版和摘要成组，关联的原命令不再作为独立清单项，仍保留原审计。未找到原域回执、已升版及缺原组织不是零，不写恢复、签收或办结。

**根因**：在售工作流稿和交易转换稿是不同账源；同房、同运行或现任部门不能证明是同稿。回包丢失也不能推定域写入无效。只有当归档现稿与 Marketing 原回执相符且和 Agent 签名一致时才合并。

**位置**：`MarketingSaveLineageReader#readCurrentArchiveFacts`、`MarketingHandoffRecoveryInventory#inspectClosure`、`MarketingHandoffJointArchive`。沿用受管表及部分覆盖，不新建交接入口。关联 LR-413/414/428/447，OpenSpec 4.7。

## LR-449 原退回、通过与保留原稿按确切归档稿版合并

**结论**：原审核命令与 SAVE 不复用请求键。域账核实原决定及回执后，才按同一工作流、原经办和公司部门、确切稿号/版本/摘要，挂到联合归档已证稿版。保留原稿与普通通过分别显示，不增加签收权；同一稿版只形成一个分组，原命令审计保留。

**根因**：同稿上的审核、调价选择、完成回执有各自请求键；只拿稿号、复用 SAVE 请求，或把等待回执当成功，都会漏项或误关联。决定回执在盘点时读营销域核实，不是归档当时的新增权威截面。缺原稿归属或原回执继续待核，原稿变化须重新归档。

**位置**：`MarketingHandoffRecoveryInventory#inspectClosure`、`MarketingReturnLineageReader#read`。关联 LR-448、OpenSpec 4.7。

## LR-450 工作流可编辑现稿以独立类型逐项签收

**结论**：同一归档里的可编辑在售工作流稿走 `WORKFLOW_DRAFT`，不混用交易转换稿或批准回执。独立授权人和指定在岗经纪人分别以明确操作签名；版本、保存回执、原范围、签收许可和期限同时成立才记收讫。该操作不授予原稿读取或办理权。

**根因**：原稿版不变时仍可能重新送审；签收在事务内共锁稿头，已在审或批准拒签。独立复核重新核对可签集合和受管回执，不把未签和失效项计入已签，不让局部清单办结。关联 LR-448/449、OpenSpec 4.7。

## LR-451 带看封存保护原记录，历史补录与报告刷新分开办理

**结论（2026-12-12 问答，2026-12-14 整合，规划）**：登记时间固定，实际带看时间在封存前可留痕更正。获准买方、房源、实际时间和负责经纪人明确确认齐备即可计数；一至五星、意向、顾虑非必填，登记后各有一次补充机会，封存后全部关闭。一行程可含多套房，同客户同房可跨多行程复看，行程数与逐套数分列。

北京时间月底封存该月已生效记录，不能改删；错误只附问题说明，不能据此改事实或其统计贡献。历史月可新增，由所属门店经理审核，待审不计、退回可改重提、通过即封存并刷新原月报告。当月实际时间改入历史月先退出当月统计再进审核，不复制事实或双计。

签约批准后停止带看，保留当天预约，取消次日起本房预约并通知，不影响同行程别房。当天实看不论先后仍计数，批准后发生标违规；次日起原经纪人可登记异常和原因，本人及获准门店经理可查，不计业绩。取消/终止后须恢复在售资格才可新预约。

**根因**：冻结事实防止追溯改写，允许审核迟报与新版报告共存。操作禁止与按日计数是两条规则，同日可计数不能变成继续带看的许可。

**设计/代码位置**：sales change 的 design/specs/tasks；CustomerActualViewingService、CustomerTemporaryActualViewingService、CustomerActualViewingFeedbackService、ListingActualViewingEligibility 为待调整面；旧精确时刻围栏不证明新口径已通过。

**关联**：LR-209/212/221/452，KI-307/351/352/403。

## LR-452 签约前定费率，完成后确认佣金，业绩报告可刷新

**结论（2026-12-12 问答，2026-12-14 整合，规划）**：本期不设逐笔到账登记。默认费率无需额外费率审批；发起签约前每次上下调均由对应侧所属门店经理审批，两侧均调整须全部批准，发起后冻结。完成时按交易额与冻结费率生成两侧佣金，各侧经纪人确认才计本人业绩，归交易完成月，金额到人民币分四舍五入。同人双侧仍分别记佣金；签约后异议只能核查原事实，不能借此调费率。

作废不自动退款；对应侧经纪人说明原因申请、经理批准，实际退回登记并由经理确认后才扣业绩，可多次且累计不超对应已确认佣金。扣回原完成月，不在退款月重复扣。

所有业绩报告注明统计时间、规则及版本，支持刷新并保留旧版。签约套数/总价归实际签约月，完成套数和确认佣金归完成月，取消/作废刷新后从原月剔除对应交易指标；佣金仍按实际退款确认调整。跨月确认、退款及获批历史带看新增刷新原期；带看封存原记录的事实不因此可改。各层交易独立去重及发起时人员/门店快照保持。

**根因**：用户要交易佣金业绩，本期没有财务收款系统；计算与经纪人确认不证明银行到账。报告生成时点与业务归期分开，旧版和新版可同时留存。

**设计/代码位置**：sales change 的 commission-facts.schema.json、business-analysis-scoped-access/spec.md、design/tasks；Listing 交易/过户真源与 Platform Operations 报表为待改造面。旧 KPI/到账结构不得直接改名成新确认事实。

**关联**：LR-209/210/211/221/222/451，KI-308/310/313/404。

## LR-453 业主身份链接绑定场次主体，手机号只负责投递

**结论（2026-12-12 问答，2026-12-14 整合，规划）**：经纪人签约时核身份证补齐正式档案，邀请绑定曾完成交易、卖方和确切场次。专属链接/二维码使用不可猜测的参与引用映射主体，不裸露身份证或旧运行票据。手机号只是投递终端，不作唯一键或身份认证，不处理共用号推断、不另要求短信认证。

链接仅授对应场次参与权，不给业务操作权/原文读权/经纪人权限。系统识别链接绑定主体，不能保证实际操作人本人；经纪人核实及提示、转发代答的局限须明确。平台用户登录与既有短期票据链独立，不因新入口放开旧票据进入 URL。同人同交易可多场访谈，分场保存、关联同笔交易，不重复计成交。

**根因**：联系终端不是自然人，用户选择的是专属邀请参与方式。正式档案、参与凭据与平台用户认证必须区分，不能把档案号冒充登录 userId。

**设计/代码位置**：sales change 的 interview-informed-improvement/spec.md 和 design/contracts；Interview 授权/参与适配仍待实现，既有前端凭据契约不自动代表新入口已可用。

**关联**：LR-1/3/5/6/208/214/215/216，KI-309/312/404。

## LR-454 营销申请受理与事后失权各有独立处理结果

**结论（2026-12-12 问答，2026-12-14 整合，规划）**：房源/成交等业务资料提取保留来源版本，个人独立创作不因没有该来源链而禁发。作者自用无需向自己申请，他人须取得授给明确用户的作品授权，可多次使用并覆盖后续版本；用途只解释不作核验条件，渠道要确认，本期仅小红书伪渠道 MQ，以 Broker ACK 完成本期投递而非真实外部发帖。

申请时检查全部授权，任一不通过回草稿，用户去除相关素材或重获权后再申请。许可可有期限或无固定期限；三天内到期只提醒，申请时有效就通过授权门，固定用户、作品、渠道、确切稿图及当时证据，后续不因同许可到期/撤回阻断该受理发布。换人/稿图/渠道为新申请；身份/账号、内容审核、来源事实、版本及幂等仍独立，不得借许可快照绕过停权。

失权统一阻止新申请，已发站内直接撤回受影响内容，站外通知发布人即办结系统处置，不等实际外部下架、不伪报已下架。处置须覆盖原受理后晚到的发布结果，不因事件先办结就漏撤新出现的站内展示。草稿/历史保留，重授权不自动恢复撤回内容，要本人重新确认申请。这替代旧三天站内宽限、外部核实后才办结方案。

素材跨版授权不覆盖旧审核或静默换已发图文，图库共享/衍生创作权仍与发布权分开。案例去识别且素材有发布权，不额外要求买卖双方同意。交易完成后作废停止新制有效成交案例，已发只通知负责人并保留历史；交易作废不是素材失权，不混用两种处置。

**根因**：申请时判断与发布后失权是用户选定的独立策略；临近到期不能变隐含拒绝，受理后继续投递不能令失权处置漏掉晚到结果。站外没有下架 API，只能准确记录已通知。

**设计/代码位置**：marketing change 的 proposal/design/specs/contracts/tasks；DepartmentPublicationWorkflow、CasePublicationQueueWorkflow、失权扫描/通知及站内展示适配为待改造面。旧许可/在途任务/回执按版本迁移，原动作契约不能直接切换。

**关联**：LR-197/223/224/226/227/228/229/243/352/355/358/392，KI-293/336/405。

## LR-455 新老房源上架均补齐当前资料再完整审核

**结论（2026-12-12 问答，2026-12-14 整合，规划）**：新房首次上架和老房重新上架，都补齐当前要求的房源资料/有效业主档案，再走本次完整审批。缺旧下架快照时标明历史无法比对，不伪造一致、不要求必须找回旧快照、不另加经理预审；当前资料、关联、权限、状态及版本仍校验，旧批准不能复用。

**根因**：旧快照有助差异展示，却不能使资料符合当前要求的老房永久无法申请；重新执行最新完整审批已经包含真实性审核，无须叠一轮人工补核。

**设计/代码位置**：marketing change 的 listing-internal-management/spec.md、listing-actions.schema.json 和 design/tasks；ListingRelistComparison、ListingApplicationService 及申请审核面待调整，旧历史不足拒绝不等于新规则已实现。

**关联**：LR-197/232/235，KI-291/294/405。

## LR-456 新式作品授权独立记账，不从存量许可推断

**结论**：V2 内部账本按公司、受授用户、稳定作品 UUID、确认渠道和指定授权记录核对有效性，可重复验证、不消耗次数。到启用时点才生效，到期边界不再有效；撤回只记第一次，重授权生成新标识，不使旧记录复活。

**根因**：旧版确切图版、用途和申请足迹不能证明跨版授权。新授权说明不参与判定，实际使用的稿版也仍由后续申请证据固定。仅当前权利人可授予或撤回，可信权属和当前身份先由调用方校验。内部账本现只接受原批准人撤回；权利人变更后的撤回仍待可信权属适配，不能开放此旧判定。目前不注册新接口，也不切换既有发布路径。

**位置**：`PublicationWorkGrantLedger`、2220 受管迁移。关联 LR-454、KI-405、OpenSpec 6.2/6.3。

## LR-457 新版申请判定只交付全量证据或退回清单

**结论**：仅从服务端确切已审稿、正文及图片、有权主体和确认目标的同次核验事实生成申请候选。任一素材无权则只列无权作品，没有可执行的部分受理；在连续 72 小时内到期的有效许可仅提醒。候选保留每项确切稿图版本、摘要、来源及当时许可，不覆盖历史。

**根因**：独立作者自身创作不走授予；作品共享、衍生、稿件审核均不足以证明市场授权。首版成交案例由独立审核员登记用权，不据此扩大为通用跨版授予。2026-12-14 用户确认仅作品当前权利人可授予和撤回；可信当前权属仍须接入，不能由申请人、创作者历史、账户/管理员角色或请求字段推断。纯判定不等同事务写入或可信入口，不开放 x-actions，不变更既有发布路径。

**位置**：`PublicationApplicationAuthorization`。关联 LR-454/456、KI-405、OpenSpec 6.2/6.3。

## LR-458 申请证据和终态同事务保存，回放不以今证改写旧结果

**结论**：同一公司、申请人和请求占位一次，绑定已审稿及正文/图片的确切版本、摘要、来源、目标。授权按固定顺序锁定后取服务端时间；全部有效一次落完整证据，任一缺失只存退回项，异常不留下占位。同一请求结果不可重写，换证或改稿须重新发起，已受理证据不因之后失权改变。

**根因**：先读后写会在等锁时跨越到期或撤权；逐项写会产生部分通过。保留当时的完整证据不代替当前身份、审核、目标账号或失权处置。未注册真实入口，调用方仍须可信提供审批与账号事实。

**位置**：`PublicationApplicationLedger`、2230 受管迁移。关联 LR-454/456/457、KI-405、OpenSpec 6.3。

## LR-459 授予与撤回绑定可信当前权属，不继承原批准人

**结论**：只从经过验签的当前主体和公司上下文，以及按公司＋作品 UUID 锁定的可信权属判断授予或撤回。同一操作写入当前权利人、权属来源和版本；已经换人的作品只接受现权利人，原签发人或管理员并不因此有权。许可授予和撤回的确切范围须由同事务适配器保存。

**根因**：作者、导入人、归档人和公司管理员不等于当前权利人；等锁期间会话和权属也可能到期。没有经核实来源、版本或当前权属就拒绝。现有素材档案没有覆盖通用作品的可信权属记录；首版独立审核员登记的案例证据不填补这个缺口。

**位置**：`PublicationGrantOwnershipBoundary`。只有未注册服务边界和隔离验签回归；无权属来源、存储适配器、新路由或生产配置。关联 LR-454/456/457、KI-405、OpenSpec 6.2。

## LR-460 历史不可比的房源仍在原入口提交当前资料并独立重审

**结论**：下架草稿没有可核实的快照时只提示不可比；完成当前资料与有效业主关联即可重新送审。真实当前下架流水存在时仍用于并发匹配，没有则保持空值。新申请冻结 Customer 同次核验的身份修订及确切房源资料版；既有决定及历史回执不回填、不复用。

**根因**：流水和快照是不同的证据。基线缺失不能代替当前资料，也不该阻止经纪人补办关联或新送审；原真实性审核仍独立，不增加经理预审。身份修订是 Customer 已有的身份字段版本，不是用更新时间冒充，也不宣称覆盖所有联系方式编辑。审核绑定冻结身份修订并复核当前房源及关联，尚未重新读取提交后的 Customer 身份修订；不能当作审时档案新鲜度保障。

**位置**：`ListingRelistComparison`、`ListingOwnerBindingService`、`ListingApplicationService`、2240 受管迁移。关联 LR-455、KI-405、OpenSpec 6.7。

## LR-461 上架审核只比对冻结业主身份修订，不授予一般档案读

**结论**：新批准先核本次待审申请、房源版本、当前审核范围及冻结公司，再向 Customer 发送绑定申请、审核命令、档案和身份修订的双签比对。只返回签名匹配结果，变化、删除、缺证或依赖不可用不写批准。旧已办结的同请求回放仍读原决定，不重查档案、不写状态；历史待审无修订只能退回重提。

**根因**：专项审核无需一般 `customer.read`。这不是跨域事务：在 Listing 写锁外取得最多五秒的只读证据，随后在锁内重查本次稿件、房源、权限、公司和证据期限。Customer 不返回档案事实，身份修订只覆盖其定义的身份字段，不宣称所有资料字段或两个存储的绝对同步。

**位置**：`ListingApprovalOwnerCheckRequest`、`CustomerRpcIdentity`、`CustomerProfileVerifyRpcServiceImpl`、`ListingApplicationService`。关联 LR-455/460、KI-405、OpenSpec 6.7。

## LR-462 签约批准在同一房源锁下取消北京时间次日起的预约

**结论**：签约确定获批时，取这笔审批时间的北京时间下一日零点，在同一个 Listing 事务取消本房从该时点起仍为 `SCHEDULED` 的正式及临客预约。审批回执、自动取消原因来源、预约原经纪人及待通知证据一起提交；保留审批当日、已手工处理及其他房源记录，重放原批准不会追加处分。

**根因**：只看签约草稿、待审占用或 UTC 日期会误取消。预约新建、手工取消和审批都先锁同一房源；审批未落或写入失败不留下取消记录，新预约在获批后仍走原有阻断。原预约读取显示真实取消时间，原新建/手工取消的回执不重写。

**位置**：`ListingSigningApprovalService`、`ListingSigningAppointmentDisposition`、`ListingAppointmentLifecycleService`、2250 受管迁移。这里只留通知待办，没有接站外送达、旧审批追补、实看计数或统计。关联 LR-451、OpenSpec 6.8。


## LR-463 签约详情的退回提示只代表本次读取

**结论**：签约详情的 `canReturn` 仅在当前待审修订、原主位仍有效，且当前身份有独立退回权限并符合本对象范围时为真。只读和批准权限不代表退回权。按原业务命令，支持专项签名公司或显式旧逐房授权；双经纪参与人不得通过专项或管理员身份退回本人业务。

**根因及位置**：浏览器不能从角色名或单一待审状态猜权限。由 `ListingSigningCurrentVersionService` 在原房源锁定读取内复用 `ListingSigningReturnService` 的对象权限判断；提示不签发凭据、不进入版本摘要。提交仍重新校验主位、精确修订、权限和退回理由，不放松原命令。关联 LR-305。


## LR-464 按正式退回补正需核对当前过户材料的退回决定

**结论**：原经办人的过户提交可以按当前修订主动追加材料，也可以在明确按退回补正时由独立 `POST .../transfer-submissions/correct-returned` 传必需的 `expectedReturnId`。本人详情只在当前材料被退回时返回 `canCorrectReturnedMaterial=true`；旧实例无法处理独立路径，不会把补正静默降级成主动追加。如传该字段，锁内核对当前材料、原签约/主位/批准及确切退回决定；缺证、换版或引用其他材料均不退化成主动补件。不提供时保留原兼容入口和摘要。

**根因及位置**：`ListingTransferEvidenceService` 区分两种提交意图，明确补正将退回号纳入原键摘要。完全相同原号可取原提交回执，改退回号或删字段不得重放。原材料、退回回执和独立过户审核不变，不增加权限或写成交事实。关联 LR-223、LR-262、LR-309。


## LR-465 本人合档实看时间线展示原分类而不新增计数事实

**结论**：合档时间线排在一起展示的正式和原临客实看，依据原实看事实给出同形 `viewingContext`。北京时间月份只从实际发生毫秒换算；已持久化的计数资格和异常原因直接读取，老临客的空资格保留未知，即使当时已有在售分类。

**根因及位置**：`CustomerActualViewingTimelineService` 仍要求本人权限、原经办账号/经纪号与当前有效关联、核验及身份修订；并排读取不复制或合并事实、不改统计、不新增经理可视权限。临客项目没有正式问询号。关联 LR-451、迁移 2270。


## LR-466 实看异常说明预检复用写入时的签名事实、不赋予写资格

**结论**：本人写权限经已核实的本人正式询盘及实际发生毫秒，使用 Listing 既有签名只读检查，仅投影需说明、不需说明或依赖无法核对。查前及回包重复检查原档与同一询盘，不返回批准时间或其他签约事实。

**根因及位置**：`CustomerActualViewingService` 的预检结果不生成实看、不代替下一次写入判定。正式写入独立复核实际发生时点、本人及当前源，批准或其他来源在两请求间变化仍能阻止错填和漏填，未知不能当作通过。关联 LR-451。 临客预检使用原经办临客、当前房源准确版本和直查签名入口，保留临客读、实看写和房源读三项门槛；返回同形枚举，不接受正式询盘代替临客，也不生成可用于提交的凭证。 Listing 另设临客实看来源版本只读入口，复用直查 RPC 的在售、属人优先／旧经纪兼容／广读权限模型，仅给确切房源及版本字符串；公开买方摘要或临客归属不赋予其他经纪的挂牌访问权。 临客预约另有专用来源版入口，和预约写入共用经办授权及房源行锁，已批准主签、任一历史签约批准或真实过户办结均阻断；不借实看来源继续预约，正常写入仍验真实临客和所选时间。


## LR-467 双经纪卖方按消费关联读本笔签约当前状态

**结论**：正式提交原回执永远是原始受理；同路径 GET 以正式提交所需签名动作、本人卖方经纪号/公司、当前挂牌本人及业主绑定核对原协作消费。只返回确切登记号、状态、修订和原主位是否仍有效。邀请有效期是写入边界，不会抹掉已登记历史；无消费关联不借其他主位。

**根因及位置**：`ListingSigningCollaborationService` 只读原登记并核主位关系，不返回客户、签约金额、原因、审批人或相对方资料。旧单解除后只展示本笔取消，不跟随新登记；不一致状态不当作审批，GET 不重演身份检查或签约写入。关联 LR-311、LR-314。


## LR-468 过户审核详情仅对获准退回的当前材料提示动作

**结论**：同一房源锁下确认仍是已审批原主位的当前待审材料，且有独立退回权限与开启配置，专项详情才有 `canReturn=true`。批准/确认权限、已退回或普通经办人查看不赋予退回。按原规则核公司专项或已核明原经办关系的旧逐笔范围。

**根因及位置**：`ListingTransferCompletionService.review` 的提示不是授权凭据；`returnEvidence` 继续重新验证原主位、审批、版本和材料摘要。原键重放只查原回执，决不会作用于补件后的新版本。关联 LR-309、LR-320。


## LR-469 预约自动取消通知使用独立的站内签名收件边界

**结论**：Notification 仅在预约取消专项开关已启、Listing 服务签名可信且原经办人仍有本人收件箱权限时，按来源类型、原预约号和原经办人键追加一条固定文案。原键重放返回同一持久行 ID；不同场景、通用入口和站外渠道不接受该签名。

**根因及位置**：审批事务的预约事实与跨服务送达分开。该 RPC 仅提供可受控的站内收件及持久回执，不扫描 Listing 或将业务公告称为已送达。默认关闭；接入原事实发送端需另行验收。关联 LR-462、OpenSpec 6.8。


## LR-470 预约取消站内送达由持久事实通知回执确认

**结论**：Listing 默认关闭的任务只扫描本次批准事务留下的待办，对照原预约类型、房源、原经办人与原时刻，再向专项站内收件入口签发固定文案。只在收到确切的持久回执行 ID 后标记该源项送达，回执丢失仍以原键取回；旧资料不猜补。无挂钩给取消公告、不调站外渠道、不把未读称为已读。

**根因及位置**：`ListingAppointmentNoticeDispatcher` 的远端调用不持有房源事务，回放和多实例可能重复尝试但 Notification 原键不重复写；源更新匹配完整原事实且只处理待办。迁移 2280 保存收件回执号。启用 Listing 与 Notification 两个本项开关、独立签名信任后才会运行。关联 LR-462、LR-469。

## LR-471 补正确认引用只从已消费同一协作的当前退回版本发现

**结论**：原经办双方在各自独立补正确认权限、签名参与资格和本人身份核验均有效时，可按原房源及协作读本人侧补正确认引用；不返回双方档案、材料内容或对方确认状态。原邀约有效期不抹掉已登记事实，引用不等于确认或写入资格。

**根因及位置**：`ListingSigningCollaborationCorrectionService` 复用登记、原主位、退回事件、最新方案摘要及本人签名核验，挂牌锁下再核当前状态和消费关联；只有精确引用可交给既有确认接口复查。关联 LR-467、KI-357。

## LR-472 补正重提资格只读原卖方本次可发起的新重提

**结论**：补正快照上的两份确认不代表当前可重提。仅原卖方持有整套重提权限且明确查询本方案和登记修订时，按原重提规则重新核对双方实时权限及确切身份，必须仍在待补正原主位；只返回是否可发起本次重提，不回两侧资料、原因或可转用证明。

**根因及位置**：`ListingSigningCollaborationCorrectionService` 使用原重提的 Auth／Customer 短签名与挂牌锁内重读；不接受已推进至待审的原键恢复状态，不写登记或确认。原 POST 仍重新校验，不得凭查询结果推进。关联 LR-318、KI-357。

## LR-473 首版或换版补正资格由原主位和当前方案共同确定

**结论**：持原准备权限的卖方按同房原协作只读准确的已退回登记修订及当前方案版本。只有源记录有效且锁内没有现有草案才返回 0；拒绝、换绑与上一次读取失败都不能当首版。

**根因及位置**：`ListingSigningCollaborationCorrectionService` 复用准备命令的原卖方、签名关联、当前挂牌/主位及退回事件校验，在同锁下重核原协作和冻结方案摘要。只读结果不发放凭据，不替代原 POST 对精确版本和权限的独立检查。关联 LR-316、KI-357。

## LR-474 成交案例只认原经办提交且时序真实的办结记录

**结论**：列表与精确来源复核共用 Listing 原完成依据；确切材料必须属于原签约经办账号和经纪号，且确认不得早于材料提交或实际过户。条件不全时不得用于新成交案例，不修改原办结或发布回执。

**根因及位置**：`ListingMapper#selectTradeMarketingCandidates` 对齐材料提交命令和交接完成事实的原链约束。不从已售挂牌、终止、退款或用权推定办结后作废，不触发外部撤回或通知。关联 LR-211、OpenSpec 6.6。

## LR-475 成交稿的首投回执可按本人已证组织和确切稿版找回

**结论**：持原发布动作的经办人按确切历史成交稿版查询，只有同本人及原签名公司/业务部门、唯一确切原投递尝试且仍有原渠道绑定读范围时返回原回执。无组织凭据的旧稿不能用当前组织补推；同版多账户原尝试不得任挑一条。

**根因及位置**：`PublicationVerificationQuery#caseQueueReceiptForRevision` 先从原稿组织和版账本定位，再复用原确认回执精确入口的当前授权和绑定，返回前复查定位。稿件或终审不足以生成回执，结果未知不冒充已入队。无发送、权限扩张、历史改写或替代旧入口。关联 LR-197、OpenSpec 5.1。

## LR-476 新挂牌原作业门店只由本次可信挂牌命令决定

**结论**：经纪人同一时间只有一家有效作业门店，挂牌时由系统自动核实，不能自行选店。Auth 对原 Gateway 挂牌命令在实时权限、账号、经纪号和原公司均有效时枚举全部生效门店成员，再核唯一真实组织节点、公司链路及门店映射。主部门、旧门店映射、不动产权资料以及挂牌后的人事关系都不是原作业门店的来源。不能确定时不签票据；门店号不作为业务部门号。

**根因及位置**：`ListingRegistrationStoreAdmission` 在 Auth 目录写锁内核定当前事实，`ListingRegistrationStoreReceipt` 将短时票据绑定原签名请求和本轮专用服务调用。门店开始或结束边界不能被票据跨越。`ListingRegistrationStoreProvenance` 只从已验原入口取绑定和凭据摘要（不转交 bearer）。启用受信来源时，只有同原命令的票据能在 Listing 同一登记事务冻结首次挂牌版本 0、原经办、公司门店和证据摘要；未启用仍兼容旧登记，旧回执重放不补写。短票不是跨库提交锁，正式 RPC 与默认密钥未安装。不作为交接在岗证明、独立审核授权或正式接任生效，关联 KI-397、OpenSpec 3.1/4.7。

## LR-477 当日门店归属需要历史任职，不随当时操作权限或现门店改写

**结论**：挂牌归属按北京时间自然日。当天旧店实际生效过，之后才调店，则当天归旧店；旧店恰在当天零点结束则当天不算在旧店。实时可办理权限仍按操作时刻独立核实，不能从归属恢复原店权限。排到未来的成员关系不表示曾经到岗，取消也不是实际结束。

**证据边界及位置**：独立关闭的 `auth.authorization.work-store-history-enabled` 启用后，`OrganizationManagementService` 在现目录写锁和授权事件同事务调用 `WorkStoreMembershipHistory`，追加有效开始、排程、换店入/出、实际结束和未来取消。台账冻结原成员、公司、组织门店、当时业务门店号和映射版；关闭只复用原开档，不补旧记录。未映射、历史缺开档、将来的生效与当日映射漂移须在日裁决时拒猜。本切片只补 2310 前向来源，未启当日票据或对外交接，关联 LR-476、KI-397、OpenSpec 3.1/4.7。


## LR-478 原作业店的北京时间日归属与实时批准独立验算

**结论**：新挂牌业务日取原 Gateway 已签命令时刻，不接受跨日重新核定。当天原归属是第一段可证明、确实与当天相交且在该命令时已开始的任职；零点退出不算在当天。实时经纪、公司、当前有效作业店及原操作授权另行核实，不能从历史归属恢复旧店范围。

**根因及位置**：`WorkStoreDayAttribution` 在 Auth 目录写锁下先查包括旧未证、异公司、停用的相交成员，再核对真实 2310 起止和授权目录审计。只跳过确切未生效取消；任职重叠、有相交缺证、映射改变不能出日归属。独立签名回执 `ListingRegistrationDayStoreReceipt` 绑定同原命令、北京日期、原经办、两类门店及原映射版，不跨当前授权/成员边界和北京零点，不可用即时门店旧签名代替。这只是未挂传输的权威核验，既有 Listing 记录不改，不对外启用交接。关联 LR-477、OpenSpec 3.1/4.7。


## LR-479 新挂牌同一事务保存北京时间业务日和两类作业店

**结论**：显式启用后，挂牌只消费独立北京日凭据，不回退旧即时门店证明。两类工作门店分别记录，不要求相等：业务归属看当日原门店，实际办理仍看原签名请求时的真实在岗范围。原登记成功键在核验新日之前回原回执，不覆盖或补写历史。

**根因及位置**：`ListingRegistrationDayStoreProvenance` 对 Auth 的专用签名应答、原 Gateway 摘要、原人、日期与当前范围同请求复核，`ListingManagementServiceImpl` 在同一挂牌事务写 2320 原版及两侧具体任职、映射版本和证据摘要。慢写若跨短凭据截止整笔回滚；未启用的旧登记仍不记归属。生产信任、真实角色、旧数据及交接办结不变。关联 LR-477、LR-478、KI-397。


## LR-480 未提交签约草稿的作业店不是原挂牌的归属店

**结论**：单经纪显式保存未提交草稿时，只认这次签名动作、本人经办、当前锁内挂牌版、本人原作业店票据及北京日。归属与当时办理店分别冻结，可不同。原挂牌日、签约提交、双经纪协作与过户都不是该来源；老草稿、老经纪号兼容身份不补写可信历史，原键不重新取票。

**根因及位置**：`ListingSigningDraftDayStoreReceipt` 使用独立用途，绑定原 Gateway 摘要及挂牌精确版；`ListingSigningRegistrationService` 在原档案校验和主房源锁后由 `ListingSigningDraftDayStoreProvenance` 同事务写 2330。短票失败不留部分草稿，不占主位、不新设角色，默认不装 Listing 受信调用、不启 Auth 该许可。部门与门店仍两概念，不作为 4.7 归档办结依据。关联 LR-478/479。

## LR-481 未提交签约草稿盘点只认原归属店

**结论**：内部单域按冻结归属门店读取未提交签约草稿；实际办理店不替代归属店，门店不是部门。旧无证、范围键不一致、本店挂牌版改变或盘点超限只返回未证，不返回局部清单。同人同稿已有正式登记的，不再作为未提交草稿计入；正式登记由其它来源独立核查。

**根因及位置**：`ListingHandoffSigningDraftFacts` 同一 SQL 快照以原账号枚举，再比对 2330 原经办、原请求、同挂牌版本及归属；不先按归属过滤无法归类的草稿。不读客户资料、不授予接手权限，不对外、不连接最终办结。关联 LR-480、4.7。

## LR-482 首次过户材料保留自身作业店，不继承签约或挂牌

**结论**：首次材料独立签名绑定原经办、原命令、主位、登记版、审批、将落库的材料号及精确摘要。当天归属店和实时办理店同材料写入，不恢复旧店权限；已有成功键按原合同回读，不补写来源。主动补件与退回补正不消费这份票。旧材料和原部门继续未证。

**根因及位置**：`ListingTransferEvidenceService` 核原请求与前序后，在写锁外向 Auth 取得独立日票，重新锁定核原状态及确切版本，再同事务追加迁移 2340 证据。不参与跨库提交，未开放额外权限或正式交接；两侧默认关闭。关联 LR-478/480、4.7。

## LR-483 过户正式退回补正只记录本次经办的归属

**结论**：退回材料后，显式补正使用自己的签名日票，不继承首次材料、审核员退回或主动补件的门店。原键按原合同恢复、不追补；新材料必须绑定当前真实退回、更正前确切材料版及两侧摘要、审批和主位。不把办理店、归属店当原部门或交接权限。

**根因及位置**：`ListingTransferEvidenceService` 用同挂牌锁复核现退回原经办、前序版、原退回号及材料摘要，释放锁后取票，重新锁定并比较同事实再写 2350。同材料写失败整笔回滚。两端默认关闭，不开放新权限、不自动确认过户或交接。关联 LR-478/482、4.7。

## LR-484 交接只把当前正式退回的过户材料作为独立事实

**结论**：以原经办枚举真实退回，再分别复核被退首材 2340 或被退补正 2350、当日归属门店、当前原主位/审批/登记版、前后材料链和摘要。旧退回已由同次材料链替代或已正式终止不进入本类；无来源、矛盾或范围漂移只给未证，不能按 0 件验收。

**根因及位置**：`ListingHandoffReturnedTransferFacts` 单次一致性读先枚举同一原经办，避免漏掉旧件或主动补件；验证后只保留当前同店的日期及必要材料引用，不看客户、正文、私人会话或审退理由。店不是部门，不注册 HTTP/RPC 入口，不产生岗位权限或正式接任。关联 LR-481/482/483、4.7。

## LR-485 单经纪正式提交的作业门店不继承草稿

**结论**：只限明确单经纪提交。当前已验双方身份及精准原草稿、挂牌版、声明、登记号和主位组成新用途签名，单独冻结请求北京时间日及归属/办理店，旧成功键不取新票。原始登记、主位和原门店同事务，任何一处失败不留部分数据。

**根因及位置**：`ListingSigningRegistrationService` 在挂牌锁前后复核仍为原经办当前精确稿版；`ListingSingleSigningSubmissionDayStoreProvenance` 只保存 2360 的合同摘要，不传或增存客户材料，未写审批或过户。两侧默认关闭，不将门店当部门或继承给重提与双经纪。关联 LR-480、4.7。

## LR-486 双经纪正式登记只冻结卖方原提交动作

**结论**：买卖双方分别有效确认同版，之后只允许卖方原经办提交。独立日票绑定原邀请、挂牌版、同版两侧确认摘要、实际原命令和即将创建的登记/主位/内部草稿。只留本次卖方业务日及归属/办理店，不继承单经纪或草稿、不写买方门店、不代表业绩或代确认授权。

**根因及位置**：`ListingSigningCollaborationService` 在原房源锁前后照旧复核两侧资格，旧成功键只回原值。2370 的登记、主位及协作绑定同事务；已有 2360 只说明单经纪显式草稿提交，不能复用语义。默认关闭，不触发审批、过户、正式接任或原部门推断。关联 LR-480/485、4.7。

## LR-487 单经纪重提只继承原主位，不继承首次登记的归属

**结论**：原经办明确重提时，独立日票只认可当前原主位、登记和独立退回事件。精确核被退的是原登记还是最近一次重提，同时绑定完整新声明及核验摘要、现版本及新修订。已批准、取消、协作和错退回不作为这一来源；同键回旧回执不重签、不回填。

**根因及位置**：`ListingSigningRegistrationService` 在同房源锁前后复核真实 RETURN 决定 ID 与申请摘要。新修订和迁移 2380 的本次原门店证据同库事务；保留原主位、不创建审批或过户。两侧默认关闭，门店不是原部门、签收或正式接任权限。关联 LR-480/485/486、4.7。

## LR-488 双经纪重提只记录本次卖方办理

**结论**：双方分别确认同一现行补正方案后，只允许原卖方经办主动重提。日票另核原登记、协作、原主位、独立退回、被退材料、同版两份确认及新重提事件。只冻结卖方本次北京时间日的归属与办理店，不为买方推定业绩。原成功键按现有重放条件回原回执，不取新票或补历史。

**根因及位置**：`ListingSigningCollaborationCorrectionService` 在同房源锁前后复核待补正与确认精确事实，用 2390 同事务写入来源，不新增批准、主位或过户；与 2370 初次双经纪、2380 单经纪重提签名领域分离。默认关闭，不推定原部门或正式接任。关联 LR-480/486/487、4.7。

## LR-489 当前退回签约只能读取确切被退材料

**结论**：本人同公司归属店只取得当前主位仍待补正的原退回编号、准确被退修订及摘要。初次单/双和上一重提的日门店各用自身可信来源；来源未知、当前版漂移、重复或矛盾，只报阻断而不报零。审批、取消、不可继续的状态不能被算作待补正；本人、办理店和当日归属店都不是原部门或正式接手授权。

**根因及位置**：`ListingHandoffReturnedSigningFacts` 用本域有界一致读，按原登记/原主位/当前独立退回复核被退材料，不返回证件、当事人或其他门店详情。既不重计未提交草稿或过户材料，也不推进签收和全量交接。关联 LR-485 至 LR-488、4.7。

## LR-490 三类未结 Listing 材料必须在同一只读截点盘点

**结论**：已验本人的公司、经纪人、门店组织号与业务店号共同限界。未提交签约稿、现退签约材料和现退过户材料是三种事实，不可拼跨店截点；任一缺证、错店、超限或不能完成读事务就只给阻断，不给部分详情。已转正式的草稿不重复；不从门店推部门。

**根因及位置**：`ListingHandoffOpenMaterialsInventory` 用同库独立 SERIALIZABLE 只读事务复用 LR-489 与两类已验事实，允许最窄本人范围，不开放端点、不把三类齐当全量或正式办结。独立审核仍需受信业务确认原部门与门店各自的授权，不能互相替代。关联 LR-480、LR-489、4.7。

## LR-491 交接审核专项双范围由两个人确定

**结论**：具有独立 CONFIG 的同公司配置人先给已具 FINALIZE 的审核员创建确切原部门＋工作门店申请；另一名同公司且有独立 REVIEW 的主体只复核同版同摘要和原上一授权版。配置人、复核人、被授权者不能混同；排队、重放或撤回的记录不会自行生效或恢复。原部门不是门店，当前店也不是历史业务事实。

**根因及位置**：Auth `HandoffFinalizeScopeMaintenance` 在同目录写锁下留独立双审计、原申请与唯一有效版；`HandoffFinalizeScopeSelection` 再验确切门店旧台账、实时资格、当前授权版和案卷短票原 nonce。没有公开入口、默认配置或角色种子；也没有连到正式交接或跨域全量。关联 LR-480/LR-490、4.7。

## LR-492 交接双范围案卷须分别验原部门和原工作门店

**结论**：Marketing 从本版真实归档、指派、在岗和独立审核员签原部门寸口；Listing 只从原经办已验范围下能取证的同截点三类摘要及实际冻结门店，签本次原部门信封。不交私稿、会话和具体材料；两个短证用途不同、签发钥独立。Auth 才能择已独立复核的精确授权，核对原案各方、两个原授权域、接任人在岗及版本/时限，再把真实摘要和案卷 nonce 封住。

**根因及位置**：`HandoffFinalizeCaseEvidence`、Marketing `issueDepartmentCase`、Listing `proveSourceCase` 和 Auth `issueForCase` 没有注册生产 RPC；原经办缺自身核验范围时本版证据仍不可取，不借历史门店或原 Agent 票给审核人扩权。没有全量保证、正式办结或代处理。关联 LR-480、LR-490/491、4.7。

## LR-493 离岗原经办的 Listing 摘要不能通过模拟其登录取证

**结论**：真实原案、双人授权及 Auth 已知的原门店历史可先得到独立只读许可，未有 Listing 摘要也能开始，不把许可当最终票。原经办无现行工作门店后，Listing 只从原冻结材料找原经纪号，在同截点获取三类摘要；读的前后分别以新随机挑战验明 Marketing 案卷与 Auth 专项授权仍有效。换案、换版、撤回、缺源或读期过时，不能用旧证明交付。

**根因及位置**：`HandoffFinalizeCaseEvidence.ReadPermit`、Auth `preRead/recheckRead`、Marketing `recheckDepartedListingRead` 和 Listing `proveDepartedCase` 分离短权限、材料只读和正式核验。现只在隔离进程握手；没有原经办代登、跨库强事务、公开 RPC、权限授予、材料移交或办结。关联 LR-490/LR-491/LR-492、4.7。
 
## LR-494 历史外部未知结果和待重发另入原案卷

**结论**：首版在售/成交仍以实际 MQ 入队验收，不接外部发布。交接只按原办理人、部门、计划与尝试版盘点已有历史外部账；真实结果未知待核实，人工确证未发后仍需明确确认。确切已证发布或独立重发终态不当未结，错原版、冲突双决定、缺原工作流、超限或错关联不能当零。

**根因及位置**：`MarketingHandoffExternalResolution` 在同一只读案卷事务读原尝试、人工核实、确证未发及重发关系。只保存内部引用和版本摘要，新版使旧案卷失效；不读取会话或原因，不签收、不调用渠道，也不证明其他旧渠道/通知及全域齐全。关联 LR-490/LR-493、4.7。

## LR-495 本人新房源咨询冻结原经办日门店，不补旧案例

**结论**：Customer 仅把明确仍开单或跟进中的房源咨询视为可续办业务源。新建本人咨询在旧回执判定之后，以原 Gateway 请求、确切获准挂牌版及原请求摘要取专用北京日日票，记录归属与实际办理门店；不使用 legacy STORE、不借挂牌/签约票。管理员代记、客户档案/个人跟进、已完成咨询及旧无门店证据不转为同类可信事项。

**根因及位置**：`CustomerInquiryStoreAdmission` 按现权和真实 Auth 历史门店签；`CustomerInquiryDayStoreProvenance` 二核短票、原客户行及咨询/回执/来源同事务；`CustomerInquiryHandoffFacts` 只给当前确切状态与最后获准挂牌版，未知、原权漂移或待复查只阻断。默认不开新增来源开关，不输出档案、无跨域签收/正式办结。关联 LR-480/LR-493、4.7。

## LR-496 交接补充事项收讫需要分别核验接手人和独立审核员

**结论**：接手人只提交匿名事项引用与补充版摘要，须本人持有既有工作收讫权限并与同案现行指派和在岗经纪一致。另一侧须同案独立审核且持既有工作收讫授权操作，以本次随机挑战和 Customer 的真实短效单项证逐次复核；不能用预览字符串、只读权限、旧许可或模拟原经办互相代替。

**根因及位置**：`MarketingHandoffSupplementalReceipt` 的独立台账只记收讫，在事务中核对原案正本、现行指派与值守及补充版。本次请求键、所接项及版本共同去重；不回写原归档或旧回执、不移交原档案、不授续办或结案权。暂无登记到正式公共入口，清单仍为部分。关联 LR-490、LR-493、LR-495、4.7。

## LR-497 办结前只读复核补充收讫的当前源项

**结论**：独立审核员复核时只承认同案、同版、同接手人已收讫的确切补充事项，仍标记部分。即使旧受理证未过期，也要以新的单项选择签名请求，由原域重新读取同版本和不透明引用；换版、撤权、原指派变化或不同接手人的历史记录不能补成已收讫。

**根因及位置**：`MarketingHandoffRecoveryInventory#reviewCustomerSupplementReceipt` 要求 Customer 回签本次 nonce，并在两次当前案卷和授权复核之间比较两份独立的只读台账快照；只返回该项的收讫状态，不暴露回执编号、旧源数据或全量。没有写入、办结或转经办语义。关联 LR-493、LR-495/LR-496、4.7。

## LR-498 离岗案卷追加待审签约与未来正式预约使用独立只读签名

**结论**：离岗案卷不能借旧三类证明增加读范围。追加的两类分别要求真实原待审签约的当版来源、仍有效的未来正式预约的 2420 来源；老记录缺这些权威事实就阻断，过去预约不算实看，真实取消不算续办。

**根因及位置**：`ListingHandoffOpenMaterialsInventory#proveDepartedAdditionalCase` 只使用精确原门店、映射版和经办证据，在同一个原生只读事务读取两类，在双活挑战后重读并签成不同用途的两个不透明摘要。Auth 仍复核同一专项 Grant，Marketing 只验当前案卷、权限和摘要，不可读原客户信息或取得审批、预约、接任及正式办结权限。旧三类证明不改口径；新增结果也是部分证据。关联 LR-491、LR-493、LR-497、4.7。

## LR-499 同案的部分域证据分列，不能据此认为同一截点已完整

**结论**：独立交接审核只分列 Listing 原三类、追加两类、Customer 咨询及 Agent 阻断扫描。签名缺席就是未证，Agent 窄域无阻断不等于没有未结工作。不同来源或时点的摘要不相加，真实资料覆盖、全量逐项收讫和正式接任仍分别阻断办结。

**根因及位置**：`MarketingHandoffRecoveryInventory#diagnoseCaseDomains` 验同案原版、同权限与冻结门店、每域独立短期签名和活性、当前案中 Agent 窄域事实；只返回域状态与阻断码，不显示原客户信息、会话或业务引用，不形成可签完整清单或任一业务写权限。关联 LR-480、LR-492、LR-497/LR-498、4.7。

## LR-500 Listing 五类同截点是一份独立的局部证据

**结论**：原未提交草稿、退回签约、退回过户、待专项审核签约和仍有效的未来正式预约，在一个原生只读事务检查各自的现状态、版本、原材料来源、冻结店与映射版，再以独立用途封一份不透明摘要。不能取旧三类和追加两类签名拼合，也不能据此断定 Listing 或跨服务未结全集。

**根因及位置**：`ListingHandoffOpenMaterialsInventory#proveDepartedFiveCase` 首次与双活后各读一个完整原生事务，重读不同时拒绝。原店或原经纪锚无证、旧料失源、错店/已撤回均阻断；过期及确切取消预约不计，且从不推断实际带看。Auth 与 Marketing 用原同案受信专项审批范围分别复核，不开放新路由或读原私档、代办、转移与正式办结，不新增迁移。关联 LR-493、LR-498/LR-499、4.7。

## LR-501 五类真同截点仅解除 Listing 局部共同截点阻断

**结论**：办结诊断只在本案当前取得 Listing 独立五类同截点签名且授权依然有效时，移除「Listing 共同截点未证」。旧三类和追加两类即使各有签名也不能移除，错案、换版、重放到另一读票或授权撤回则拒绝。全工作来源、全量逐项收讫、正式接任三项仍独立阻断。

**根因及位置**：`MarketingHandoffRecoveryInventory#diagnoseCaseDomains` 独立核对五类用途、确切门店及同案 Grant，发新的双侧活性挑战，并保持诊断结论 `INCOMPLETE_INVENTORY`。不追加归档、不写台账、不分配权限、不开放正式入口。关联 LR-499/LR-500、4.7。

## LR-502 待专项审核签约的匿名单项证来自当前五类同截点

**结论**：整份摘要不能直接签收。只有当前案卷的独立审核端能从真实五类共同截点选择确切待审签约；Listing 在原生只读事务复核待审状态、原主位、确切登记及材料版，双活后重读原项及共同截点才签匿名引用。错版、其他经办/店、已退回或换截点均不能出证。

**根因及位置**：`proveDepartedPendingSigningItem` 使用独立选择和答证用途，接手人只获得不透明引用和版本摘要，不得获取原签约编号或审批材料。源证不签收、不批准、不授予权限、不开放新入口。关联 LR-496、LR-500/LR-501、4.7。

## LR-503 Listing 补充事项统一分类型，仅对确切待审签约收讫

**结论**：待审签约收讫不属于咨询。Listing 使用独立统一附属账及类型，初始只允许待审签约；接手人仅以本人的原命令和现行指派收讫同一匿名项，审核侧须重新取得原生确切项且对应本次 Auth 活挑战。旧许可、不同类型、改版、更换接手、撤权不得复用；原键原内容仅返回历史同一回执。

**根因及位置**：`MarketingHandoffSupplementalReceipt` 复用双主体、现案指派/值守及事务幂等，客户账/签名用途与 Listing 账保持明确分离。新迁移仅追加类型账，不改旧卷、审批、接任、客户档案或权限，也不登记路由。关联 LR-496、LR-501/LR-502、4.7。

## LR-504 终审只读核验 Listing 确切待审签约的同版收讫

**结论**：原签约仍待审、原主位及材料版不变时，终审只认可现指派接手人的 LISTING_PENDING_SIGNING 收讫。原域必须以新的单项挑战重新取证；旧证、错版、他人、已退回都不能算已收讫，结论仍为局部。

**根因及位置**：MarketingHandoffRecoveryInventory#reviewListingPendingSupplementReceipt 分别复核当前案卷、专项授权和两份独立的确切 2450 快照。不改签约、旧卷、咨询账和权限。关联 LR-502/LR-503、4.7。

## LR-505 同一离岗案的就地来源清单从私有素材和缺签差集出发

**结论**：本人原始、衍生、私有导入三个受信未发布/未共享范围分别列明已证空、确切项或未证。未用过不构成排除；当前范围中任一确切项缺原接手人的同版收讫就保留差集。错人拆签、原卷漂移、证据不确定不能算齐；共享/发布素材及未接全量的营销、Agent、Listing、Customer 来源仍未证。

**根因及位置**：MarketingHandoffReceiptAudit#inspectCaseSources 复用本案既有权威素材快照及逐项原签收条件，两份独立只读快照一致才返回；显示受控匿名引用和版本摘要，不显示原图或原引用。未引入全域证明、移权、账本写入或办结。关联 LR-410、LR-493/LR-499、4.7。

## LR-506 发布准备原准入不从当前组织或发布结果倒推

**结论**：Agent 只在新的显式 PREPARE 原命令第一次进入同一事务时固定真实已验证的公司、部门、操作者、独立操作和出站摘要。相同原键和历史命令保留原回执且不回填，不把原计划当实际投递证据。

**根因及位置**：`SupervisedPublicationCoordinator#admit` 与受管迁移 2500 将准入锚和原命令放同一事务；出站锚包含准确原稿引用/修订/摘要，后续只能用同命令域回执和冻结计划交叉核对。当前不发布交接全量证明，不读旧外部渠道，不会建审批或发送发布。关联 LR-431/LR-494、4.7。

## LR-507 营销发布准备域只固定签入原组织和真实原回执

**结论**：Marketing 收到普通 PREPARE 时，仅有效签入公司部门和操作者可进入来源账，并锁定原稿引用、规范命令摘要、原域回执及真实等待计划；历史回放不补证。准备被否决时仅留下原失败回执，不推断计划或投递。

**根因及位置**：`DepartmentPublicationHandler` 传既有独立授权上下文，`DepartmentPublicationWorkflow#admit` 将原准入与业务回执放在同一事务；2510 引用原回执。旧渠道未知、正式投递或重发不属该来源，不扩大访问或证明全量。关联 LR-431/LR-494/LR-506、4.7。

## LR-508 发布准备盘点只承认双方确切原等待和零投递尝试

**结论**：独立审核的现案以新用途和挑战获取 Agent 原经办人全候选；真实范围不明、未证、超限、原回执与当前稿版漂移、营业计划已有投递，均不能算空。营销同案双快照核对同一原命令、稿版、计划与回执；只输出匿名引用，把其它发布和外链继续视作未证。

**根因及位置**：`MarketingRecoveryInventorySource#observeOriginalPrepare`、`MarketingPrepareInventory`、`MarketingHandoffRecoveryInventory#inspectUnifiedWithOriginalPrepare` 是不同数据库的只读取证，不拼成跨库事务或全域。关联 LR-506/LR-507、4.7。

## LR-509 人工发布点击独立固定原准入而非靠现用账号倒推

**结论**：新的 PUBLISH 只在操作签入、现人工等待挑战和确切计划验证都通过后，按同命令保存原公司、部门、本人、出站摘要、稿版和计划版。重复点击的原键继续读原回执，旧命令不补，登录检查和重发不冒充首次发布。

**根因及位置**：`SupervisedPublicationCoordinator#admit` 的 2520 原证和新指令占用共事务；投递域原结果仍须从确切 Marketing 尝试及原回执对账，未知不算成功，MQ 确认不算外发。关联 LR-506/LR-507/LR-508、4.7。

## LR-510 营销手动发布原准入与投递尝试在同一事务固定

**结论**：新的明确 PUBLISH 已按原等待授权、材料和计划校验后，待登录记录同原域回执但不生成尝试；真正取得投递 claim 时与其一同固定原组织、稿版和原计划。确切尝试的 UNKNOWN 与已入队分开；原键读取原回执不补旧证、不重投。

**根因及位置**：`DepartmentPublicationWorkflow#admit` 在交给发送端之前原事务写 2530；失败回滚原 claim，未授权、登录检查及重发不写此证。原结果从现有 `completeDelivery` 写原域回执，不另造状态或扩大权限。关联 LR-498/LR-509、4.7。

## LR-511 人工发布原回执的待登录和结果未知分别盘点

**结论**：按原经办候选扫描，并用同案新挑战对确切原稿、计划、指令及尝试交叉核验。只有当前待登录且本指令无尝试，或真实尝试仍 UNKNOWN 才显示匿名缺签；已替代等待、异组织不显示，缺源、改版、未接物理 Broker 证明不能算已发或空。未知不重投。

**根因及位置**：`MarketingRecoveryInventorySource#observeOriginalClicks`、`MarketingClickInventory` 和 `inspectUnifiedWithOriginalClicks` 都只读，比较分库快照，不写全量收讫或办结。不涉及新渠道权限。关联 LR-508/509/510、4.7。

## LR-512 Broker 物理原件只给确切原消息的入队证明

**结论**：独立只读签发者仅能按同案新挑战，从受信 Broker 范围/主题的确切物理消息核对原键、计划、稿版及真实原回执；其响应只保留队列/偏移/物理标识/原字节摘要。Marketing 比较两次同案、当前权限和真实 ENQUEUED 原账，缺原件、越权、旧签、错摘要或范围都不算已证。

**根因及位置**：`PublicationBrokerReadProof` 绑定独立签发用途与物理证据，`MarketingBrokerPublicationSource` 只对账已存在的原点击及尝试。当前只在可复跑的隔离真实 Broker 读证明，无生产 Broker provider、consumer、外发、重投或正式办结，不用历史数据倒推。关联 LR-510/LR-511、4.7。

## LR-513 登录检查与手工发布不是同一原处理动作

**结论**：本人明确 CHECK_LOGIN 需现行原待登录挑战，同部门已授权的渠道；只记录第一次可证源自原手动发布的零尝试等待。关联同原稿版和计划，使用确切原回执和命令键，历史刷新、无权威原源、已办或重复不补登。

**根因及位置**：Agent 与 Marketing 各自把原操作/已验公司部门、原等待及原发布外键与 CHECK_LOGIN 命令或回执同事务记在 2540/2550。登录检查只可能回到等待登录或新待确认，不授权投递；没有新的 QUERY_ONLY 指令、外部后台查询、接任或正式办结。关联 LR-509/510、4.7。

## LR-514 外部待核只在可信同案清单里算一次

**结论**：未知结果、站内确证未发待另确认、已关联未结分别列。只有原签入公司部门、原计划稿版及外部尝试原回执可核的事项才匿名出现；旧无来源保持未证。原待核收讫只承认同一指定接手人及同原渠道绑定，确证未发不借回执授权重发。

**根因及位置**：`MarketingExternalScopeSource` 先按原经办有界扫描；`MarketingHandoffReceiptAudit` 由原案及原收讫作差集。Agent 同实存尝试及回执只在外部待核行计算一次，不能据此推断外发、下架或失权齐全。关联 LR-494/LR-511、4.7。

## LR-515 当前待专项审核过户材料不计入退回事项

**结论**：按原经办查到的同批准、原主位最新过户材料，在未发生现版退回、确认办结或终止时可作为独立的待专项审核来源。首次材料和退回后有效补正分别核 2340、2350 的同版原摘要和冻结原工作门店；老材料或主动追加缺可信原范围、台账异常、版本漂移不得形成已证空。

**根因**：原材料收到不等于过户完成，退回后的旧材料不等于补正重提后的当前待审。部门交接权限、同案签名、逐项签收与业务审批权限彼此独立。这里不改变原待审队列，不产生审核、办结、权限或经办关系，不用工作门店代替原部门。

**位置**：`ListingHandoffReturnedTransferFacts.inspectPending`。关联 LR-307/309、OpenSpec 4.7。

## LR-516 同案待审过户独立签名，不并入旧五类签收

**结论**：沿用当前案卷与原工作门店的双重签验，另用独立的待审过户挑战、脱敏引用和来源证明。两个挑战分别签署，但在 Listing 同一只读事务读取旧共同截点与新来源，前后再次核实、各自出证；Marketing 比对读前后的本地案卷、台账和权限，再仅更新这个类型的清单，不在短票内重复跨服整组读取。缺证明保留未证，只有确证空才给空组；非空项全部未签。

**根因**：旧五类截点、退回过户证据或旧回执不证明材料仍待审，不能替第六类放行。该清单不开放业务审核/签收/权限或正式办结，不宣称全 Listing 或跨域证据完整。

**位置**：`ListingDraftItemsEvidence`、`ListingHandoffOpenMaterialsInventory`、`MarketingHandoffRecoveryInventory`；关联 LR-515、OpenSpec 4.7。

## LR-517 待专项审核过户只允许本案指定接手人收讫

**结论**：收讫请求绑定专用来源用途和本次挑战，独立审核人以经核的本案新 Auth 短票复查现材料，客户或早前的清单只提供待核匿名引用和版。冻结本案、原门店、确切材料和实际指派缺一不落账；仍有效时同一接手人同原键只回原回执。

**根因**：现待审、现退回和已办结是不同事实；预览签名与其他类型收讫都不能复用。改派、撤权、材料漂移、一致性失败或授权过期拒绝整笔。收讫不授予任何过户读取、审批或办理权限，也不改变原案或正式办结。

**位置**：`MarketingHandoffSupplementalReceipt` 和 `MarketingHandoffRecoveryInventory.authorizeListingPendingTransferSupplement`，受管 2560。关联 LR-515/516、OpenSpec 4.7。

## LR-518 只读清单只消同案、同人和精确版本的待审过户缺签

**结论**：本次独立审核的活源仍为现待审，且统一账中存在同原案/指派/在岗版本/接手人、同匿名项/来源版和补充版的 2560 回执，才显示已收讫。未证仍未证；受管枚举超限不截断，也不复用现退回或已变版本回执。

**根因**：旧签收仅说明旧材料曾被收过，不能证明近况、正式过户办理权或全案办结。已收讫只消本案这一项；不碰原资料、审批权限、旧账及其他来源的缺签。

**位置**：`MarketingHandoffRecoveryInventory.inspectCaseListingPendingTransfers`。关联 LR-515/516/517、OpenSpec 4.7。

## LR-519 现可收讫营销稿须先枚举原经办的所有当前稿头

**结论**：以原经办的当前稿头有界全扫；只有无在审锁、无同版批准，且原 SAVE 签入组织、当前精确版、事务保存回执及原盘点都吻合的，能进入当前可签收营销稿类。原组织确证不在本案者不见明细；遗留缺源、冲突、错版、超限均保未证，真正无候选才证空。逐项签收仍核本案同一接手人与准确原版。

**根因**：从已有受管保存证据反向正筛，只能证明已看见的样本，不能证明没有遗失的旧稿。已在审、已批准与其他领域不是本类别的完成依据。该只读证据不扩展授权、不共享素材，也不让部分清单通过正式办结。

**位置**：`MarketingSaveLineageReader.readReceivableCoverage`、`MarketingHandoffReceiptAudit`。关联 OpenSpec 4.7。

## LR-520 营销文字稿正在待决定的工作依据原签入挑战

**结论**：真实文本稿送审、进入待决定后，Marketing 与原任务回执同事务记录原签入组织、当前确切稿版和原挑战。按原经办有界扫描，先枚举再验组织；旧项没有真实签入证据为未证。退回、已决定和到期均不转成 “仍待决定”。仅以当前同版匿名项入清单，旧可编辑稿签收不得复用；Agent 的决定恢复不是原送审挑战，不折叠成这一项。

**根因及位置**：`MarketingDraftWorkflowService`、`MarketingPendingReviewReader` 和 `MarketingHandoffReceiptAudit`。原保存和原决定不等同送审，不能反推签入部门。无新审批、收讫、权限或正式接任。关联 4.7、LR-519。

## LR-521 普通带图原送审依据确切渲染派生稿

**结论**：普通带图送审的受签原选择稿和实际待审稿是不同版本。同事务冻结选择稿、请求中的确切图版、派生新稿和渲染清单摘要；交接只读按当前挑战、原组织、两份受管稿版和对应渲染原件核对，不借文字稿同版规则。没有证据的旧稿及独立许可图保持未证，不复用旧可编辑稿签收，不发站外或授予图权。关联 4.7、LR-520。

## LR-522 营销实际待审稿按现案挑战单独收讫

**结论**：只有同原公司部门、非指派人/原经办/接手人的独立终审（同时有原工作签发权限）可以为当前实际待审事项签发短许可。指定在岗经纪以既有工作收讫权限和本人经纪身份签同案的匿名项/确切挑战与版本；许可不得跨原到期，不借旧可编辑稿、已退回或已过期版本。原命令重放只回原回执。

**根因及位置**：`MarketingPendingReviewReceiptSource`、`MarketingHandoffItemReceipt` 与两次原生只读的 `MarketingHandoffReceiptAudit`。新增类别与旧归档签收分开，不授稿或图访问、决定、修改或正式接任；全源和办结仍有独立阻断。关联 4.7、LR-520/521。

## LR-523 待出版确认清单不得继用已撤原账号绑定

**结论**：同案 PREPARE 当前待确认的证明须同时命中该计划冻结的原账号、部门和绑版，及当时原经办在同一绑版仍有效的渠道授权。撤权、禁用或重绑时列未证，不由旧签名或存在原回执推定待处理资格。

**根因及位置**：`MarketingPrepareInventory` 的双快照只读查询。对象是实际原范围，不要求接手者持发布权限，不读取凭据、触发发布或写收讫。接手人的签收另需该动作专门新鲜的两域证明。关联 4.7、LR-515。

## LR-524 待确认计划签收必须使用接手人本次原命令的专项源挑战

**结论**：旧读板证明不是签收许可；Marketing 从本人验签的原接收请求取得摘要，由有专项权限的独立终审另即时签发单项源挑战。Agent 仅凭同案短窗和查得到的未确认原指令、计划与稿版答一项，Marketing 再对原待确认、零尝试、当前绑版及原权限做双快照对账。

**根因及位置**：`MarketingRecoveryInventoryProof`、`MarketingRecoveryInventorySource` 和 `MarketingHandoffRecoveryInventory`。此切片只核真源，不注册路由，不发许可、写收讫或启用正式接任；源漂移、失权、过期或换挑战拒。关联 4.7、LR-523。

## LR-525 待人工发布确认只收讫，不消费发布确认

**结论**：附属账只记录本案现指定人在岗经纪对应精确计划和原版的收讫。审核侧必须用接手人本次原签另发 Agent 专项挑战；营销事务前后重核当前原稿、零尝试、原账户绑版权和案卷。原键原样恢复只返原收讫。已启确认、失权、换版或改派不能以旧签写入。

**根因及位置**：`MarketingHandoffSupplementalReceipt` 的 PREPARE 独立类型、`MarketingHandoffRecoveryInventory` 同案清单差集。跨库短窗证明不是全局事务；未接生产权限时不注册入口、不查询站外、不确认、不入队，不授发布权限或正式接任。

## LR-526 站外结果未知同原尝试只用既有 EXTERNAL_RESULT 收讫

**结论**：仅独立交接审核者签发，仍只允许同案指定且具有原渠道当版管理/核实授权的人收讫。原尝试状态、冻结计划、原组织签入及 2530 原响应回执必须同时成立，使用与统一板一致的正本；旧无证记录及已核/已替换不再签发，已有历史回执不改。Agent 人工原命令与该原尝试／原回执一致时只列一件；队列未知没有这个外站核实入口。

**根因及位置**：`MarketingHandoffJointArchive#verifyExternalResult`、`MarketingExternalScopeSource`、`MarketingHandoffItemReceipt`。收讫不改变未知、不复核外站、不重投或赋予发布/正式接任。关联 4.7，LR-525。

## LR-527 历史实看的原门店只认发生日任职证据，不携带审批权

**结论**：内部只读核实过去北京自然月的精确发生时间时，在 Auth 同一目录锁下枚举该北京日内全部门店候选，复用 2310 不可回填的原任职记录与审计事件。当天归属最早确证的有效店；实际发生时还须有一段确证的在岗任职，按半开区间确定，不能用当日较早任职或当前门店填补空档。原归属和实际在岗门店分别给出，未知、集合超限、无审计、改绑、异公司或重叠拒绝。

**根因**：调店日业绩归旧店不代表有权继续以旧店办理，现店也不代表完备旧史。该片段只证明同一用户的原门店和映射版，不证明实际到访、历史 BROKER 编号、咨询/房源版本或经理资格；不能签历史补录业务票。现行规范要求当前负责经纪人所属门店经理审核，未要求寻找历史曾任经理；如现所属店与发生日原归属店不同，不从本函数推出批准范围。

**位置**：`WorkStoreDayAttribution.readHistorical`；无 RPC、路由、角色或新迁移。真 Auth 目录动作及 MySQL 冷读见 `run-auth-work-store-membership-history-mysql.sh` 的可选隔离探针 `BK_AUTH_HISTORICAL_VIEWING_STORE_PROBE=1`。关联 LR-451、KI-403、OpenSpec 6.8；历史准入、审批、封存、统计及部署仍未完成。

## LR-528 实看登记时来源不替代实际发生时经办证明

**结论**：新正式实看在同一 Customer 事务内冻结本次已验 Gateway 请求的原 actor、公司和业务经纪编号、逐套咨询及该咨询所核验的房源版和时刻、实际登记时刻、用户声明的发生时刻和原摘要。仅当当前客户和全批咨询均明确属本次经办人及经纪编号，且前后快照无漂移时有来源；同原键先回执，既有无来源、兼容兜底或错作用域均不回填。不存客户私档、请求正文、凭据或会话。

**根因**：咨询创建的原凭证只证明创建时，当前客户或咨询相同经办人也不能排除中间改派再转回；房源核验版不是咨询全量修订，登记时间签名也不能证明声明发生时的授权。无可信历史经纪编号和客户/咨询有效版本链时仍未证，不能将本凭证或当前 Auth 组织当历史补录/审核许可。若本次具备来源而来源写入失败，原行程和逐套事实一并回滚，不留下部分新事实。

**位置**：`CustomerActualViewingService`、2590 受管迁移。原生复跑沿用[月界两次冷验](acceptance/viewing-beijing-month-rehearsal.md)，另启 `BK_VIEWING_INQUIRY_ORIGIN_PROBE=1`，核精确 Gateway body SHA、原源同事务、故障回滚和冷后不补旧。关联 LR-451/495/527、KI-403、OpenSpec 6.8。本次不做临客来源、历史补录、经理审核、封存或统计。

## LR-529 经纪业务编号的有效切换只从真实 Auth 变更开始

**结论**：既有经纪编号管理入口在原认证、已有权限和 Auth 写锁下，按每次有效赋号、换号或撤销留目标用户、同次可确证目标公司、原操作者及其权限修订、前后编号、前后目标权限修订、生效时间和原事件。目标公司不明留空，同号不产生变更。目标快照会处理到期的组织边界；先处理边界再取紧邻改号之前的修订，不吞并该边界事件。附属写失败与该笔原编号、权限修订、审计及 outbox 一并回滚。

**根因**：此前原审计目标是编号，现表只有当前映射；两者不能反推某日的合法业务编号。只从 2600 实际记录的动作开始确认映射边界；第一次从旧号换出不证明旧号何时开始。有效期以确切后继变化截止，不能因同号再赋而把已撤销区间续接；不从缺证、时钟逆序、外部旧数据或当前职务签历史授权。该账不证明过去的账号有效/工作资格、当时公司连续归属、原咨询或客户经办权，不能发历史补录票。

**位置**：`RoleAuthorizationManagementService.setBrokerIdentity`、2600 受管迁移。原生复跑 `scripts/verification/run-auth-broker-identity-history-mysql.sh`（仅隔离合成 Auth，使用现权限管理动作和 MySQL 冷读；不接现场账户）。关联 LR-451/527/528、KI-403、OpenSpec 6.8；不授经理或历史写权、不封存、不部署。

## LR-530 本人咨询的状态边界只冻结同次持锁责任及核验版

**结论**：既有本人咨询状态动作，在客户再咨询的原锁序下以目前仍有效的原本人和业务经纪编号核同一资料。对已验 Gateway 同次本人动作保留公司、责任人、`OPEN/FOLLOWING/CLOSED` 合法前后状态、受核房源版和核验时间与签名摘要。此动作只改状态，前后核验版相同；旧代理、缺公司、非本人源或未核实资料不生成证明。同态重复或失败不产生附属事件，具证场景若来源写失败则业务状态同事务回滚。

**根因**：咨询创建和当前页同一个 owner 不证明两个时间点间的经办权连续，状态边界也不能替代真实换人或后台回查。现有客户编辑并不提供正式负责人改派，临客合档仅连引用，复查不在本凭证范围；不从当前库回填或扩大权限。不宣称覆盖所有复查并发，也不锁临时客户、调用外域或补造历史。

**位置**：`CustomerListingInquiryServiceImpl.updateInquiryStatus`、`CustomerInquiryStatusOrigin`、2610 受管迁移。真实角色回环复跑 `BK_LISTING_REGISTRATION_DAY_STORE_PROBE=1 BK_CUSTOMER_INQUIRY_DAY_STORE_PROBE=1 BK_INQUIRY_STATUS_ORIGIN_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only`。关联 LR-451/495/528/529、KI-403、OpenSpec 6.8。本条不实现补录、经理审核、转归、封存或报告。

## LR-531 咨询复查只落本次代次的核验字段

**结论**：创建后复查和既有补偿逻辑先在独立的短事务锁咨询、领取单调代次，然后释放资源走现有签名 Listing RPC。回包在另一个短事务复核同代次、同业务状态、同原客户/房源/负责人、同验证状态及同原核验版/时间；任何漂移、已关闭或更新的领取都拒。结果只写验证状态、核验房源版、核验时间，不重写业务字段。相同结果不再次写。

**根因**：原全实体更新会携带远程调用前的业务状态与负责人，还会用旧响覆盖更近的核验；`afterCommit` 不能借已提交连接当成独立的新写入。真实 `NOT_ACCESSIBLE` 仍按原阶段标待复查/拒绝；空、坏、票失效或依赖异常不当作业务拒绝，不更新核验状态。失败只占一次内部代次、不称已核完；不新增调度器或查询权限。

**位置**：`CustomerInquiryVerificationStore`、`CustomerListingInquiryServiceImpl`、2620 受管增量。真四服原创建 afterCommit 和原生栅栏晚响应、关闭与来源变更，复用 2610 回环验证并明确加 `BK_INQUIRY_VERIFICATION_CAS_PROBE=1`。关联 LR-530、KI-275/403、OpenSpec 6.8。仍无正式历史补录/签字/封存，不改检查项或部署。

## LR-532 本人当月实看进度只按原事实统计，不借旧经营指标或生成封存

**结论**：`GET /customers/actual-viewing-summary/mine/current-month/v1` 以当次北京时间自然月和已验证的本人账号及经纪编号取快照，只允许同时持正式实看和临客本人读权限者。输出统计时间、明确合格的去重行程数和逐套次数、异常与未判定逐套次数；一个行程至少一套合格才入行程数。同客户同房的不同真实行程可分别计数。

**根因**：正式和临客各有唯一的原事实；临客合档只是引用，不能再聚合一份。正式明确时序枚举和临客持久资格位才可计，旧分类缺证单列，不从登记、确认反馈或旧 KPI 补。查询不返回个人资料或待办，不审核补录、不封存、不提供其他人或旧月的统计。

**位置**：`CustomerOwnViewingMonthController`、`CustomerOwnViewingMonthService`；关联 LR-451、KI-403、OpenSpec 6.8。隔离四服务、MySQL 冷验在月界 runner 加 `BK_OWN_VIEWING_MONTH_PROBE=1`（北京时间月首第二天起运行；旧版迁移模式不叠加）。

## LR-533 普通待审图文升版时只提示本人另存，不复用旧决定

**结论**：原 `selection-update` 确切稿版读取仍无业务写入。只有整组选图现可读且确有新版、同本人普通图文审核正等待人的决定且未过期时，返回 `canReplacePendingReview:true`；旧端缺字段及其他情况均不授权待审页操作。

**根因**：显示候选新版不意味着重开审核、继承旧批准或拥有图片营销用权。专项用权稿、已进入决定后的来源复查、过期或失权均不能用该提示。稿头已锁定，读取任务不反转原任务→稿头的锁序。显式另存仍通过现确切替换接口重查稿版和图片，不改旧历史、不送审、不发布。

**位置**：`MarketingDraftWorkflowService.selectionUpdate`、`MarketingDraftJdbcStore.isOrdinaryPendingImageReview`；关联 OpenSpec 3.9、LR-227/357/454。

## LR-534 买方档案只前向冻结建档负责起点

仅真实 Gateway 已签本人建档，才在创建事务内保存原公司、经纪人与原身份修订、服务写入时间及入口摘要。档案当前值和旧创建时间不能反向证明初始负责人；建档时有证也不证明任职或客户责任一直持续到某个历史实看日。不回填、不开放档案原证公用读取，不改变建档的原重复语义，也不开放历史审核或月结。见 CustomerProfileCreationOrigin、受管迁移 2660；关联 KI-403、LR-451。

## LR-535 正式实看原证固定登记时的买方档案身份修订

复用真实正式实看对买方档案加锁后再查咨询的顺序；仅原签登记写入 2590 正本时一并写档案 ID、数据库身份修订，旧两列为空不补。和建档证据比对须两者同档、同修订及同受签原主体与公司；该身份修订不是负责经纪版本，更不能证明当时发生的实看授权或期间连续负责。见 CustomerActualViewingService、2670；关联 LR-534 与 KI-403。

## LR-536 本人独立文字草稿只记录来源声明，不产生发布权

显式纯文字私有入口默认关闭；旧 Studio、业务提取、外部上传和旧图批不获得此来源标签。仅核真实 Gateway 的本人精确 URI、正文与公司绑定；同一主体和命令键只生成一份原稿，重放不改原签与原版。系统证明本站接收了该声明，不证明版权或实质独创性，不触发审核、许可、发布或投递。见 IndependentTextDraftController 和 2680 受管迁移；OpenSpec 6.1 全链仍待验证。

## LR-537 独立文字草稿采用本人单包显式审核，不借旧房源复查

独立文字原稿的送审和审批是两个独立请求。只有具本人审核点的原发起人可在待审核时读同一冻结包；站内读不缓存，收据不含原文。决定写入需再次验证签入权限、同公司同人及确切原版和正文摘要；同案只存一份原决定，现失权不得读或决定。无房源不需要旧房源复查，但站内显式决定不构成版权、合规隐私或渠道授权，不触发 2230 或任何投递。见 IndependentTextReviewController 与 2690。

## LR-538 同案首看只脱敏纳入调店前可证未使用的私有导入图

仅回环隔离登记显式启用。按原经办的真实 Auth 调店生效界线读取私有导入账，以同案当前已冻结版本、确切 UUID 和源图版摘要核对。原作或衍生作当前未共享不推出从未使用；跨账撞号、档案缺项或矛盾不发出新投影。原经办和指定原店接手人经现有实时校验后只见同案同版匿名摘要，不获取原图、链接、账号或额外业务权限。已证私图和问询都是部分清单，不能签收、审批或办结，也不写回旧版本和归属。见 `MarketingHandoffParticipantCut#bindFirstView`；关联 LR-424、营销 4.7。

## LR-539 多因素检索保留原始签名请求，按问题与对象分别计证据（规划）

**结论**　首期仅在房源空间对获准的严格混合重排请求启用内部派生计划。原请求与签名范围保持完整，全部分支共享各路预算和时限。对同一房源的多项要求只能由同一有效版本支持。独立询问可各取相应对象的证据。最终截断后再核覆盖，评分及对外候选仍遵守原契约。

**根因**　签名、私有候选许可和调用者的补取都依赖原请求。修改请求再签、分支各领全额或跨对象拼接会改变原授权、数量含义或事实归属。领域会再次复核及重组正文，RAG 候选覆盖不代表最终回答完整。

**开发和正式对比为何分开**　T06 先验收数据。T05-DEV 以原版 A、真实 ES/Milvus、MySQL 账本和指定双模型跑两轮 dev，业务侧可按契约模拟。它回答的是检索结果能否按 D7 复现，不是领域最终留下了什么；复核通过即可开 T07–T12，不必等待真实业务 JVM。T05-LIVE 回到同条件的真实 Agent、Listing、Memory、Auth 与 RAG 链路，核实领域回查、重排前许可并冻结物理预算。首次正式对比或验收（包括 T13 真实 A/B）前须通过，否则无法区分策略变化与调用方差异。两门均未通过；离线结果、模型探针、模拟阶段不抵实测，也不授权模型调用、写入或开封。

**收尾边界（规划）**　正式验收到试点结束仅共用一次范围内修正和独立复验机会，避免以检索结果反标答案或按失败题反复调参。未达标维持关闭，新增能力另案。T26 通过只说明房源试点达标：试点制品不一定等于最终合并结果，专项回放也不能证明全仓没有回归。阶段证据汇入一份总表，按[唯一交付判据](../openspec/changes/upgrade-isolated-rag-retrieval/specs/rag-retrieval-evaluation/spec.md#requirement-专项只在全验后一次交付)在全仓回归和实际主线复核完成后判定。

**位置与关联**　[独立升级方案](../openspec/changes/upgrade-isolated-rag-retrieval/design.md) D1–D7，拟改 rag-service 的 RagRetrievalService、RagIndexService 与 JdbcRagIndexRepository。现行调用边界见 ListingRagFacade 和 MemoryRagSearchFacade。关联 LR-31、LR-32、LR-38、LR-43、LR-84、LR-144、KI-412。[数据准备与准入](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md)已落地，检索增强尚未实施或切换。

## LR-540 硅基流动 BGE-M3 使用独立的凭据与向量集合

**结论**　全项目的查询、文档写入和能力探测通过 rag-service 的 Spring AI OpenAI 兼容客户端调用硅基流动 `BAAI/bge-m3`。仅向 RAG 注入 `SILICONFLOW_API_KEY`，旧网关和对话模型密钥不作回退。请求省略 dimensions，实际返回仍校验 1024 维。外部 RPC、授权、重排与领域真源不变。

**根因**　模型名称包含斜杠，旧逻辑标识规则无法直接使用。只对向量模型字段接受这个精确名称，并限定 1024 维和新集合后缀 `_sf_bge_m3_v1`。相同维度并不保证两个模型的向量可互相比较。旧账本的已完成记录也无法证明新集合已写入，须独立重建并核对水位。历史 T06 清单保留原始封存信息，实测两方必须使用同一新模型和配置。

**位置与关联**　`ManagedRagSpaceRegistry.validEmbeddingSchema`、`SiliconFlowEmbeddingTest`、`nacos/rag-service.yaml`、`rag-service/src/main/resources/application.yml`、`docker-compose.yml`、[部署与迁移](linux-deployment-init.md#siliconflow-embedding)。关联 LR-31、LR-539。

## LR-541 硅基流动重排按候选序号还原，独立登记评分版本

**结论**　受管空间共用硅基流动 `BAAI/bge-reranker-v2-m3`，仅 RAG 使用与 Embedding 相同的密钥。按全部候选数设置 top_n，不请求正文回显。只按完整、唯一、合法的 index 映射回获准候选。有限且在 0～1 的 relevance_score 原值作为相关性分数，不再做 sigmoid。评分版本 `siliconflow-bge-reranker-v2-m3-relevance-v1` 是本地接口约定，Memory 实测后显式登记。

**根因**　托管 API 没有旧治理协议的 revision、artifact、原始 logit 和截断证明。沿用旧评分标识会让消费者误信此前的阈值验证。发送前核对固定 HTTPS 接口、模型、协议、评分版本与密钥。响应模型若存在必须匹配。保留旧协议适配和校验供独立回退，不自动切换到其他供应商。

**位置与关联**　`BgeRerankService.siliconFlow`、`RerankValidator`、`SiliconFlowRerankTest`、`nacos/rag-service.yaml`、[重排验收](linux-deployment-init.md#siliconflow-rerank)。关联 LR-31、LR-43、LR-84、LR-540。

## LR-542 免费托管检索的协议验证与原版 A 基线独立执行

**结论**　只在测试源集用开发组合成样本验证 Zilliz 和 Aiven。真实访问需单独指定供应商、模式并确认免费条件，临时写入额外授权。只清理本次确认创建的随机资源。

**根因**　单集合、单索引和合成向量无法覆盖现有多空间、评分与检索语义。把协议通过用作 T05 基线会混入后端差异。创建超时或返回冲突也不能证明资源归属，故保留名称供人工复核，不推断删除权。

**位置与关联**　`FreeSearchCloudIT`、`FreeSearchProbe`、`FreeSearchProbeTest`、[独立验证单](rag-free-search-probe.md)。关联 LR-539、LR-540、LR-541。

## LR-543 记忆候选许可回放必须验证重排之前的实际输入

**结论**　旧偏好、旧约束和私有偏好历史分开回放。用跨主体、失效、跨领域和跨助手样本验证原过滤，用同主体的两条合法命中区分部分许可、全部撤回及许可异常。受限正文不得进入重排。

**根因**　旧约束没有候选许可回调。只看最终结果为空，无法排除召回本来为空或敏感正文已经传给重排。私有路径先核实许可回调收到原请求及两条去重后的候选引用，再核实获准正文和实际输出。模拟回调仅用于离线兼容检查。

**位置与关联**　`RagMemoryReplayTest`、`RagReplayAuthorization`、`RagReplayFixture`、`RagRetrievalService.authorizeCandidates`。关联 KI-413、LR-539。

## LR-544 同条件回放按完整有序候选核对，质量得分单独比较

**结论**　T05 同版两轮必须逐题比对请求顺序、失败和判满状态、完整候选池顺序、版本、摘要及实际留存证据。重放存在差异或计分违规时留存差异类别并拒绝通过。A/B 实验仍按原质量指标分析增减。

**根因**　同等级候选对调或 K 之外的证据变化都可能不影响汇总得分。两次都产生相同违规也不能当作合格基线。比对报告只列题号与差异类别，不重复写出候选正文或内容摘要。

**位置与关联**　`RagOfflineScore.repeat`、`RagLocalReplayTest`、`RagOfflineScoreTest`、[同条件回放](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md)。关联 LR-539。

## LR-545 RAG 本机开发复用服务定义，隔离数据卷和建号条件

**结论**　独立编排继承主 Compose 的服务定义，默认只运行检索中间件，按 `rag` 档加入应用。只在专用新卷首启时通过受校验清单创建 `rag_runtime`，权限限于两张控制表的 SELECT、INSERT、UPDATE。配置导入仅选 RAG 模板，模型凭据仅交给 RAG。

**根因**　全量业务 JVM 会挤占开发机内存。更换 Compose 项目名可以隔离旧数据卷，但新桥接网段仍须满足 Elasticsearch 访问策略。自动生成的数据库密码不能证明已有账号归属或授权，普通首启与升级不得改写共享身份。独立栈用实际运行账号查询两表来判定 MySQL 就绪。

**位置与关联**　`docker-compose.rag-dev.yml`、`docker/mysql/init-manifest.tsv`、`scripts/deploy/run-init-manifest.sh`、`scripts/deploy/test_rag_dev_compose.py`。关联 LR-173、LR-540、LR-541、KI-124、KI-415。

## LR-546 受限建空间窗口按模型出站尝试预扣，不按成功空间计数

**结论**　显式限额的开发维护实例只为固定合成诊断样本放行两个指定模型。向量化和重排共用一份持久预算，发送前预扣，失败或超时不退款。账本缺失、损坏、耗尽均不发送；重启不初始化账本。普通实例不启用此模式。

**根因**　`INSPECT` 也会访问模型，`PROVISION` 创建后还会自动复检。远端是否已处理超时请求不可知，按 RPC 成功数、可见空间数或内存计数都不能证明实际请求未超限。已扣份数是出站尝试数的上界，不是供应商成功或计费回执。

**位置与关联**　`RagModelProbeGate`、`RagModelBudget`、`RagHttpTransportConfiguration`、`ManagedRagSpaceRegistry` 和 `scripts/verification/run-rag-runtime-probe.sh`。关联 LR-540、LR-541、LR-545。

## LR-547 开发基础设施按权限复用账号，不以容器启动代替开户

**结论**　普通业务用户可跨获准业务复用；数据库只读工具、对象存储桶级用户及 Redis 授权读写身份按权限分开。r01 只在自己的数据实例建缺失账号，既有账号先验证实际登录与授权，不因凭据不符自动改密。对象存储根凭据只交给存储端及初始化过程，不注入公共 JVM 环境。

**根因**　`.env` 和 Compose 只能给客户端传参，不能证明旧卷上已建同一身份；只验证健康端口会漏掉错密、过权或桶名不匹配。主栈和 Milvus 内部的 MinIO 还是两个不同的权限域。验证时分别做允许和拒绝的真实操作，不能靠全局管理员读写模拟普通用户。

**位置与关联**　`docker/dev-infra/`、`docker-compose.yml`、`mysql-mcp/init_account.py`、`docs/r01-dev-infrastructure.md`。关联 LR-8、LR-545、KI-415。

## LR-548 Nacos 发布占位符，配置归属以服务进程和线上前像分别核对

**结论**　r01 只同步活动服务的明确 Data ID，在 `BK-AGENT / DEFAULT_GROUP` 存储 `${...}` 模板。宿主与容器使用各自可达的端点；凭据按实际消费方向注入。对已存在的配置，只有与目标相同或与可信受管基线一致才能继续；未知在线改动不覆盖。

**根因**　发布时替换密码会让它们进入 Nacos 的历史版本；根 `.env` 的回环地址、宿主 CA 路径也不能直接给容器。单纯回读成功既无法证明覆盖前没有人工修改，也不能证明尚未启动的服务已经取得正确身份。发布证据与运行态证据必须分别记录。

**位置与关联**　`nacos/README.md`、`scripts/deploy/r01-nacos-sync.py`、`docker-compose.yml`、`docs/r01-dev-infrastructure.md`。关联 LR-545、LR-547、KI-416。

## LR-549 宿主 Dubbo 只转换注册中心已经选中的 r01 提供者

**结论**　Windows 开发消费者仍订阅 Nacos。仅在显式启用的宿主进程中，将通知里协议、应用、接口、端口、容器地址和发布标识均匹配的实例换成该实例的回环映射。没有符合条件的通知就清空目录；提供者重建后重新核实映射。Docker 客户端保留原公告地址。

**根因**　Docker Desktop 的容器 IP 不是 Windows 的开发路由；简单发布端口不会改变 Nacos 通知，改 provider 公告为 localhost 又会破坏容器调用。固定接口直连无法证明发现，并可能在服务下线后继续指向旧服务。宿主适配不授业务权限，也不改变 Elasticsearch 对回环的拒绝。

**位置与关联**　`HostLoopbackAddressListener`、`HostLoopbackTransporter`、`scripts/verification/host-dubbo/`、`application-host-r01.yml`。关联 LR-34、LR-548、KI-100。

## LR-550 开发身份以实际可执行操作分配，不以逻辑库编号或共享变量名授权

**结论**　r01 的 `DEV_APP_MYSQL_*` 仅用于 Agent 的明细表权限及受限宿主来源。限流和排行 Redis 用户各自只持固定命令及键模式；Auth 撤销、授权 reader/writer 和 `rag:dev:*` 保持独立。

**根因**　共享密码一旦交给多个业务进程就无法靠默认数据库限制访问。MySQL 逻辑删除需要 UPDATE 而非物理 DELETE；Redis `SELECT 1` 仅选择逻辑 DB，不构成安全隔离。应按真实客户端正向操作和越域拒绝同时验收。

**位置与关联**　`docker/mysql/init-manifest.tsv` 中的 `r01-host-agent` 步骤、`docker/dev-infra/service-env.r01.yml`、`scripts/verification/host-redis/`。关联 LR-545、LR-547、KI-48。

## LR-551 使用本机 WLAN 地址访问 ES 时，监听地址、入站来源和 RAG 出站目标是三道不同的检查

**结论**　开发工作台仍使用 `elasticsearch:9200`。Windows 若需以自己的 WLAN IPv4 访问同一实例，仅在有效防火墙规则明确阻断非本机入站后增加该精确 IP 的端口发布，保留原回环绑定。宿主 RAG 另行验证集群身份、实际监听与进程级 `/32` 目标策略；不改共享 Nacos。未验证置为未开通，不把工具可用当作已发布。

**根因**　Compose 的 `host_ip` 选择本地监听地址，不限制来源。ES 在 r01 无内置认证，物理 WLAN 并非专用交换机；默认入站拒绝可能有例外。另一方面，应用出站白名单只管自身，不能保护 LAN 上其他客户端。规则只约束源地址，并不区分合法本机开发程序和同机其他进程。

**位置与关联**　`docker/dev-infra/r01-es-localhost.yml`、`scripts/local/r01-es-localhost-firewall.ps1`、`scripts/local/r01-es-localhost-publish.py`。关联 LR-34、KI-420。

## LR-552 已开通的 r01 统一容器归属，保留原网和卷的历史归属

**结论**　统一项目继承已验证的定义，以明确的外部资源名接回原网和 12 个卷。服务身份按当前项目、工作树和服务标签核验，数据按实际挂载点及原卷名核验。日常 `config-init` 只比对 Auth、RAG 在线模板。转发器由可选档管理，撤销只移除两个转发服务。

**根因**　更名后自动分配卷会出现空库、空缓存，按新项目前缀推算旧卷会误拒正确实例。原卷已开户，重复初始化可能改变身份或覆盖未经复核的配置。整项目清理还会误停提供者。工作台回放在 H2 读取原迁移，只需单文件只读挂载。真实 MySQL 验收另由一次性进程持受限口令，模型凭据只交给 RAG。

**位置与关联**　`docker-compose.r01.yml`、`scripts/deploy/publish-nacos.py`、`scripts/verification/r01-workbench.py`、`scripts/verification/host-dubbo/bridge.py`。关联 LR-545、LR-547 至 LR-550、KI-421 至 KI-423。

## LR-553 开发基线把原版源码、测试工具和外发窗口分开核实

**结论**　r01 的 T05-DEV 在工作台新目录离线编译 `b2b838bb` 的 POM、common 和 RAG 生产源码，读取同版 Nacos 模板和迁移，只叠加评测测试源与业务契约。实跑工具固定到获准的干净提交。通过原版 RPC 实现验签、执行和复核，使用进程内临时身份及原序列化扩展。显式运行单条 worker，单路滞后仅在五条二版向量删除之前拒绝写入，双路旧版只提交不派发。不开定时补偿。

**根因**　当前分支的宿主适配和运维探针与 A 已有差异，给当前进程填 A 的 SHA 会错标制品。Milvus 写入先删旧向量，若等到模型失败才阻断就无法保留 2/1。预检只读核对结构和水位；调用 `requireReady` 会触发两个外部模型。获准后仅允许已审计 dev 输入和固定诊断样本，重排正文仅限可见房源。模型请求在 Spring HTTP 拦截器发送前登记，失败不退还，按独立窗口限时限次。记录是客户端尝试数，不推断供应商结算。

**位置与关联**　[工作台入口](../scripts/verification/r01-t05.py)、`RagDevBaseline`、`RagDevModels`、`RagDevRun`、`RagDevCapture`、`RagBaselineFlow`。关联 LR-539 至 LR-541、LR-544、LR-546、LR-552、KI-424。

## LR-554 对重复性异常按候选配对复算，不用质量均值或二次排序消除差异

**结论**　按同题、同文档和同修订比较各路原分。先复核阶段与轨迹绑定，再按账本通过后的实际候选复算原版 RRF、重排原分排序及前五截取。只有非空且版本、摘要和顺序相同的输入，才用于判断重排是否仍会换序。保留严格门槛及原始差异，已装载现场可单独只读核对。

**根因**　两轮都命中 79/80 道可答题时仍有 9 题前五不同。按位置比较会把换序当成分值变化。把上游换序的样本都归因给重排，或只改同分排序，都无法解释独立观察到的原分交叉。只读复核不能调用触发模型探针的就绪入口，也不能启动后台修复。

**位置与关联**　[离线复算](../scripts/verification/r01-t05-audit.py)、[工作台只读检查](../scripts/verification/r01-t05.py)、`RagDevBaseline`、[实测报告](rag-t05-dev-r01-report.md)。关联 LR-544、LR-553、KI-425。

## LR-555 按题分别核对实际模型请求、查询向量和路内结果

**结论**　DEV 工具在 HTTP 校验后取请求体摘要，在 Spring AI 原模型返回时按顺序取 1024 维大端 Float32 摘要。查询和重排绑定当前题，对重排再核实候选正文顺序。探针与建索引计入总预算，排除在逐题比较之外。仅保存摘要，不缓存或替换响应。

**根因**　同题同配置无法证明实际输入字节一致，向量路原分也无法反推模型输出。响应 JSON 可能携带变化的元数据，直接比较整个响应容易误报。以原客户端解析的向量为边界，可以区分相同请求下的向量变化和相同向量下的路内变化。历史记录缺少该观察点，必须标为未采集。新增统计只辅助定位，保留 LR-544 的全池有序判据。

**位置与关联**　`RagDevModels`、`RagDevCapture`、`RagDevBaseline`、[离线复算](../scripts/verification/r01-t05-audit.py)、[证据格式](r01-rag-workbench.md#逐题模型证据)。关联 LR-553、LR-554、KI-425。

## LR-556 以实际出站尝试关联数值结果和 Milvus 查询

**结论**　按预算日志中的尝试次序分配调用编号，分开记录发送、HTTP 状态、原版客户端解析结果和 SDK 搜索。每次成功向量响应都留摘要，重排按输入位置恢复原分再取摘要。通过同线程单次消费的调用记录，核对传给 SDK 的实际向量。未完成的调用保留已有阶段，不补写成功。

**根因**　同一 RPC 可能触发探针、向量化、重排和重试。单看总次数或最近一次响应易错配，只按题保存还会遗漏建索引及异常退出。返回 JSON 的追踪号会变，重排输出也会排序。只有分别核对数值、实际检索参数和原始有序结果，才能判断第一次变化发生在哪个可观测位置。SDK 内部重试及推理节点仍不可见。

**位置与关联**　`RagDevCallLog`、`RagDevMilvus`、`RagDevModels`、`RagDevCapture`、[离线复核](../scripts/verification/r01-t05-audit.py)。关联 LR-544、LR-553 至 LR-555、KI-425。

## LR-557 生图网关更换时同时切换协议与凭据

**结论**　媒体服务只从 `SYSTEM_IMAGE_API_KEY` 取得生图凭据。获准共用硅基流动账号时在本机显式配置，代码和公共模板不回退到聊天或检索密钥。每个视角只取一张图，下载临时链接时不附带生成请求的认证头。

**根因**　两个网关使用相同的路径，但硅基流动接收 `image_size`，从 `images[0].url` 返回临时地址。沿用旧网关的聊天密钥会将凭据发给另一家供应商。下载失联也不能推断本次生成未计费。

**位置与关联**　`SiliconFlowImageGenerationClient`、`docker-compose.yml`、`nacos/media-worker-service.yaml`、[硅基流动生图接口](https://api-docs.siliconflow.cn/docs/api/images-generations-post)。关联 LR-174、LR-540、KI-426。

## LR-558 T05 先比完整证据，再解释前五名次变化

**结论**　离线复核按文档出现次序逐个配对，留存因素按集合比较。每道题的全部差异类别必须与 Java 计分器一致。仅在重排全池的文档、修订、正文摘要和留存因素相同时，按两轮原分检查前五名次倒置或出入前五的候选对。

**根因**　用文档和修订组成的键适合比较同版原分，但会把修订变化误计为换人，也无法发现同版证据变化。只看最终五条又会丢掉被挤出候选在另一轮的原分。保留全池比较才能区分严格反超和同分换位，不能由此推断模型内部原因。

**位置与关联**　[复核脚本](../scripts/verification/r01-t05-audit.py)、`RagOfflineScore.compareHits`、[开发基线诊断](rag-t05-dev-r01-report.md)。关联 LR-554、KI-425、KI-427。

## LR-559 房源检索先独立联调，批读只合并账本键

**结论**　T06 通过后可在本地验证两种授权的房源检索调用链。默认逐条检查，显式选择批读时也保留每次命中的路别、版本和摘要。不同请求重新读取，读失败整次拒绝。真实 T05-DEV 的顺序比较、停止点和后续质量验收保持独立。

**根因**　外部双模型同请求仍可能返回不同数值，固定响应可以验证接线与权限，不能说明真实排名可复现。两路同一文档可能分别命中新旧版本，复用文档级放行结论会让旧正文进入重排。批量读取后按位置核实每条候选，保持原有过滤、融合和许可顺序。

**位置与关联**　`JdbcRagIndexRepository.documents`、`RagIndexService.visibleBatch`、`RagHitVisibility`、`RagRetrievalService`、[房源功能联调](rag-listing-functional-flow.md)。关联 LR-539、LR-544、LR-553、KI-425。

## LR-560 固定调度共享授权时间窗，取消后按实际退出释放名额

**结论**　已签名的房源严格双路加重排请求同时启用批读和固定调度时，用鉴权开始时间及最短有效期约束两路原句检索。归并前逐命中复核，返回前独立复查授权。共享池至少保留一个线程的容量给未入选请求。失败时取消其他任务，只有确认排队任务已移除或工作线程退出才释放名额。

**根因**　顺序等待关键词路可能推迟处理向量路的失败。任务被标记为取消时，底层驱动仍可能占用线程，甚至继续返回向量。过早归还名额会使并发统计失真。按完成顺序收取两路结果、按固定路别送入原融合器，既能及时终止，又不以响应快慢决定排序。授权、排队和重试耗时计入同一请求，避免重新计算超时后扩大可用时间。

**位置与关联**　`RagAccessControl.authorizeSearch`、`RagRetrievalRpcServiceImpl`、`RagListingBudget`、`RagListingDispatcher`、`RagRetrievalService.listing`、`RagHttpDeadline`、`DimensionCheckedEmbeddingModel`。参见[固定调度的验证范围](rag-listing-functional-flow.md#固定调度的验证范围)、LR-559、KI-428。

## LR-561 多因素首轮共享原请求额度，逐命中复核后才轮转归并

**结论**　仅为显式启用的房源严格双路重排请求生成原句和至多三个必要因素分支。按路预扣配额，所有分支继承同一个授权时间窗及过滤列表。分支串行、路内并发。逐命中复核后，每路先保留原句名次，再按因素顺序轮转。用原句重排一次，按最终输出重新核对证据。只有实际拆分才报告新策略版本。

**根因**　不同查询的原分不可相加，同一文档在多个分支出现也只能为每路投一票。若按 ID 提前去重，旧版本可能抢占有效命中。若把多个房源的资料拼在一起，同一套房的要求会被误判为完整。独立目标须按自己的对象取证，重排或截断会让初查证据从返回池消失。证据统计只用于定位这些差异，不能改写分数。

**位置与关联**　`RagListingQuery`、`RagListingPlan`、`RagListingBudget`、`RagHitVisibility.checkedBranches`、`RagListingMerge`、`RagListingEvidence`、`RagRetrievalService.listing`。参见[多因素首轮](rag-listing-functional-flow.md#多因素首轮)、LR-559、LR-560、KI-425。

## LR-562 补足候选与定向补检共用一次机会，空补检也要复核合并池

**结论**　仅 `gap-v1` 在首轮批读完成后检查补检条件。合格唯一文档少于输出上限时优先补原句，两路在后端排除首轮合格 ID。数量足够才选择一个必要因素。保留同一对象、原过滤及共享时限，补检结果接在对应的名次流末尾。补检后全部原始命中重新检查账本，重排与截断只执行一轮。

**根因**　用较小配额原样重查可能只得到首轮前几条。补检期间，首轮候选可能撤回、删除或换版，新增结果为空也不能证明原许可仍成立。复用原结论会把失效正文交给重排。按文档及修订统计留存、剔除和新增，可以识别同一文档换版后数量不变的情况。

**位置与关联**　`RagListingGap`、`RagListingBudget.reserveSupplement`、`RagListingRound`、`RagRetrievalService.recallListing`、`ElasticsearchProjectionStore.searchExcluding`、`SpringAiMilvusDocumentStore.searchExcluding`。参见[补检闭环](rag-listing-functional-flow.md#补检闭环)、LR-559、LR-560、LR-561。

## LR-563 旧客户端联调须隔离两版公共契约，并验证反向许可回调

**结论**　从冻结提交单独构建 Agent、Listing、Memory，加载其制品和原版 common。当前 RAG 只用自己的 common。正向调用与反向回调均核对方法签名，用两端各自的 `fastjson2ctor` 编解码。旧端独立登记评分版本。验证撤回时只改 Memory 真源，保持检索侧的已应用投影可召回。

**根因**　共用当前 DTO 或从服务端复制评分版本会掩盖旧客户端解析、验签或版本拒绝的问题。私有检索中 RAG 同时是许可接口的调用方。若在撤回真源的同时删除搜索投影，空结果无法证明 Memory 的复核拦住了正文。须检查回调收到候选、拒绝许可和未再重排三个环节。

**位置与关联**　`rag-service/src/test/resources/t19/` 下的 `run.py`、`LegacyConsumers`、`CurrentProvider`、`Wire`。见[旧客户端联调](rag-listing-functional-flow.md#t19-旧客户端联调)、LR-31、LR-38、LR-84、LR-144、KI-113。

## LR-564 旧客户端接入补检时按签名请求核对调用，按授权协议核对撤回位置

**结论**　对每个房源检索请求分别核对分支过滤、路内配额、补检排除名单、账本复核和重排。旧 Listing 在第一次回查后可以另发一次有独立签名的补取。重排完成后撤回合成账号，旧授权应在 RAG 返回前拒绝，版本化授权在本次证明有效期内由 Listing 重新查询身份，在业务回查前拒绝。

**根因**　同一用户问题可能包含两次检索。领域补取针对真源回查导致的不足，内部补检针对检索池的数量或证据缺口，二者共享预算的范围不同。只统计总调用数无法确认某次请求是否重复重排。版本化请求在 RAG 本地核验短期签名证明，不能据此推断已实时查询账号状态。仅检查最终没有结果也无法区分正常空池、授权拒绝和依赖失败。

**位置与关联**　`rag-service/src/test/resources/t19/ListingTrace.java`、`LegacyMatrix.java`、`LegacyConsumers.java`，`RagRetrievalRpcServiceImpl.search`、`ListingRagFacade.search`。见[兼容与安全联调](rag-listing-functional-flow.md#t20-兼容与安全联调)、LR-84、LR-144、LR-562、LR-563。

## LR-565 并行召回成对申请名额，实际退出后逐个归还

**结论**　房源调度器并行召回前一次取得两个名额，账本和重排各取一个。共享池仍为其他空间保留至少一个线程。协调线程公平等候，等待人数上限等于工作池线程数。每次等待取剩余窗口和 50 毫秒的较小值。到期、取消和仍然满载分别沿用原错误语义。只有两个线程的池仍串行执行两路。

**根因**　8 线程下只有 7 个试点名额。4 个请求同时各取两个，按路立即申请容易只拿到首路，产生部分派发和不必要的拒绝。短暂等待可吸收任务交接时的竞争，50 毫秒取自默认 5 秒召回窗口的 1%，不续期。一次成功取得名额不保证两次提交都成功。未提交部分由协调线程归还，已提交部分必须确认移出队列或实际退出，以免迟到任务使占用超限。

**位置与关联**　`RagListingDispatcher.acquire`、`abort`、`Job.run`，`RagListingDispatcherTest`、`RagLocalLoadTest`。见[T22 本地对照](rag-t22-local-load.md)、LR-560、LR-562、KI-429。

## LR-566 T22 同时核对混合负载与记忆账本单查的预热条件

**结论**　测试中每个 JVM 先固定跑两种授权各十遍，分段记录编译、回收与记忆延迟。测量时每版每轮每种授权单独建库，使用相同的 Hikari 连接池和单条可见性查询预热量，随后仍执行原来的 520 次负载预热。单查、物理建连和计分期 SQL 分开核对。保留启动阶段、直连及不额外预热的诊断方式。端到端按所有实测请求的原始纳秒值判定，串行记忆对照单列。

**根因**　房源批读消除了大量与记忆共用的单条 SQL。第一轮相同的 520 次预热请求在原版执行了 4,556 次单查，增强版仅 104 次。旧 H2 数据源又在每条 SQL 时创建新连接。只对齐请求数无法对齐数据库访问路径的运行历史。两边都预热相同的查询，不改变混合负载中的查账、许可和重排。固定投影的小区名可在装载各自修订时提取，过滤和命中次序仍逐次执行。

**位置与关联**　测试代码 `RagLoadLedger`、`RagLoadSession.warmLedger`、`RagReplayFixture.pointReads`、`RagLocalLoadTest` 和 `t22/run.py`。见[对照记录](rag-t22-local-load.md)、LR-559、LR-565、KI-430。

## LR-567 私有记忆仅在同一次调用内复用信封校验所需的请求摘要

**结论**　私有入口把规范化的不可变请求交给 `withMemoryAccess`，只在方法栈内保留服务端计算的请求摘要。检索回调只接收强制过滤。返回前重新读取空间、验证信封和范围的签名与时间、检查主体与空间并对比强制过滤。范围验签每次仍独立从请求计算摘要。

**根因**　同一调用中的请求内容固定，空间、授权和时钟却可能在检索期间变化。旧入口在返回前再次规范化并为同一个信封重复编码请求。重复计算会增加混合负载下的耗时和分配。外部提供的摘要、前次授权结论和其他请求的结果均不可复用，即便请求编号相同。验证失败时不得返回已经查到的结果。

**位置与关联**　`MemoryRagRetrievalRpcServiceImpl.search`、`RagAccessControl.withMemoryAccess`、`memoryFilters`、`MemoryRagAccessControlTest`。见 LR-543、LR-566、KI-430。

## LR-568 私有记忆可复用自动提交连接，每次命中仍独立查账

**结论**　私有许可空间有多个命中时，按关键词、向量两路的原始次序逐条执行相同的参数化查询。同一次账本复核中，每段至多 100 条命中可共用自动提交连接与预编译语句。每次读完关闭结果集，再执行下一条。非自动提交连接只查第一条就归还，余下命中按原方式逐条借还。失败不回退重查，连接在许可回调和重排之前释放。

**根因**　逐条借连接会放大连接建立和语句准备成本，尤其在本地直连与预热不足时。相同文档的两路命中可能是不同修订，两次读取之间还可能发生撤回。合并同键、复用结果或开启覆盖整组的快照事务会改变可见性。只共享执行资源，保留每次读取和逐条版本、哈希、删除、双路水位校验。T22 用 H2 语句完成事件计数，另核对数据库总数，不能再用借连接次数推算查询量。

**位置与关联**　`RagHitVisibility.check`、`RagIndexService.visibleIndividually`、`JdbcRagIndexRepository.readIndividually`、`RagIndexLifecycleTest`、`RagLoadTrace.LedgerStatements`。关联 LR-559、LR-566、LR-567、KI-430、KI-431。

## LR-569 T22 保留独立计算和同类核心对照，禁止据此修正端到端延迟

**结论**　每千次请求都完成后，在驱动线程上执行固定计算。相邻窗口共享同一次边界计时。进程 CPU、回收、编译、实际耗时与各空间并发 1 的结果按窗口保留。Windows 同类核心对照只约束本次运行器和继承它的测试 JVM，原版与增强版使用同一集合，退出后恢复。原始系统调度结果单列。

**根因**　同一个进程里切换同数量的高性能核与能效核，两空间的中位耗时会一起变化，且查账和许可也会变慢。整组平均值无法指出变化起点。独立计算能反映驱动线程在边界处的执行速度，不能证明请求具体使用了哪个核心，也不能代表整个窗口。任何环境诊断都不得改变原始分位数、移除慢请求或撤销超线判定。

**位置与关联**　`RagLocalLoadTest.WindowRecorder`、`RagLoadSession.run`、`t22/cpu_scope.py`、`t22/run.py`。关联 LR-566、KI-430、[本地负载诊断](rag-t22-local-load.md#joint-delay)。

## LR-570 只在检索可见性判断中裁剪账本读取列

**结论**　检索按键单查、私有逐命中查询和房源批读均使用 `VisibilityRow`。继续解析两路错误枚举并拒绝损坏的记录，继续按原条件核对状态、删除标记、版本、双路水位与摘要。查账次数和查询次序不变。写入、加锁、状态及管理查询沿用完整账本对象。

**根因**　同步减速时两空间的查账耗时都在上升。可见性读取无需传输或转换重试调度时间、载荷摘要和最新事件等列。部分填充的可写对象容易被误用于后续写入，因此检索查询只返回独立的只读记录。单独保留错误枚举校验，避免原本无法解析的记录通过裁剪后变得可见。

**位置与关联**　`JdbcRagIndexRepository.VISIBILITY_MAPPER`、`RagIndexService.matches`、`RagIndexLifecycleTest`，关联 LR-568、KI-430、KI-431。

## LR-571 T23 分开审核已采集的本地记录与合成演练

**结论**　开发回放只核对同一候选的 T20 和 T22。清单摘要从采集端单独取，先核对全部文件，再在临时副本重算 T22。缺失的独立效果报告不能靠补入本地分数替代。合成演练从首验重算复验资格，要求新单关联父单、独立备用组和完整的同版三份回执。两个入口都保持实际部署关闭，正式复验消耗为零。

**根因**　源码相同不保证编译产物一致，只有汇总不能证明慢请求和失败样本仍在分母。即使开发组全部通过，也不能由本地模拟依赖证明真实预算、环境隔离或封存质量。单号和重跑轮次可变化，不能用来重置全期唯一一次修正机会。

**位置与关联**　`rag-service/src/test/resources/t23/` 下的 `collect.py`、`run.py`、`gate.py` 及 [T23 联调记录](rag-t23-local-review.md)。关联 LR-563、LR-564、LR-569、KI-425、KI-430。

## LR-572 关闭态要同时核对制品加载、配置来源与实际调用

**结论**　原版与候选分别从打包制品加载类、库和应用配置。开发组使用同一份受管模板，逐层拒绝非关闭值，再用 Spring 实际构造检索服务，逐请求核对双路、原句、查账、重排和水位。现场配置来源与物理水位另取正式回执。

**根因**　直接构造服务能验证线协议，却可能绕过启动时的配置绑定。只看策略版本也无法区分原句调度和批读。模板读取成功不能证明进程读到了目标命名空间，单一最大修订也看不到个别房源单路落后。

**位置与关联**　`RagClosedDeploymentTest`、`rag-service/src/test/resources/t24/` 及[关闭态验证](rag-t24-local-preflight.md)。关联 LR-548、LR-559、LR-571、KI-425。

## LR-573 回切要分别验证新请求、旧任务退出和两个方向的写入接续

**结论**　关闭增强时先将新请求交给关闭实例，再等待旧实例的慢任务实际退出。回退只替换制品和启动配置。旧包读取前一版本受理的更新，恢复后的关闭候选再读取旧包受理的删除。两个方向共用原账本和两路模拟存储，逐阶段重新签发身份。

**根因**　超时已经返回时，后端仍可能占用工作线程。每次重启都重新装载相同样本也能得到相同的查询结果，却无法证明旧版本能接续未完成的写入，或删除不会在恢复后丢失。只有同时核对在途收敛、历史事件、两路版本及原有文档水位，才能发现这些问题。

**位置与关联**　`rag-service/src/test/resources/t25/` 下的 `SwitchProbe.java`、`LocalInstance.java`、`IndexContinuity.java` 和 `run.py`，见[演练记录](rag-t25-local-rollback.md)。关联 LR-560、LR-563、LR-565、LR-572。

## LR-574 分档联调分开计算会话、签名调用与独立质量样本

**结论**　本地固定批次按会话选择档位，新签名和补取沿用同组。逐次记录实际调用，失败也计入观测分母。虚拟工作日与合成配对计数只验证决策流程。停止后先核实关闭入口，沿用 T25 留存制品复核事件接续，禁止为演练回退重新开启增强。

**根因**　领域补取会换请求编号，按编号分流会拆开一次业务请求。重复请求能暴露路由错误，却不能增加独立效果证据。重跑完整的 T25 开启步骤会在异常刚发生后再次打开增强，掩盖关闭或账本接续失败。

**位置与关联**　`rag-service/src/test/resources/t26/` 下的 `PilotScope.java`、`PilotProbe.java`、`monitor.py` 与 `run.py`，见[分档监测](rag-t26-local-pilot.md)。关联 LR-564、LR-571、LR-573。

## LR-575 自部署双模型按同一清单切换，分开核对向量空间和评分版本

**结论**　房源联调实例单独启动。根据模型、制品、精度、推理配置及数值语义生成两项版本，连同受管地址确认组合。两轮合成探针全量比对后，能力检查仍重新验证向量与原分摘要。使用专用凭据、独立空账本和新物理目标。原实例保留原配置，失败停止，不跨服务转发正文。

**根因**　同名、同维、同排名都可能隐藏数值变化。重排变化不必更改向量空间，旧账本的已完成标记却可能遮蔽新集合缺数。共用的模型客户端会同时改变记忆空间的处理条件。未绑定向量版本的旧账本不能安全认领，后续已绑定的账本按 LR-576 复用。合成探针也无法证明两轮完整候选一致。

**位置与关联**　`rag-service` 的 `model/ListingModelPlan`、`ListingModelCheck`、`ListingModelSwitch`、`SelfHostedModels` 及 `RagRuntimeConfiguration`、`BgeRerankService`、`SpringAiMilvusDocumentStore`。见[接入流程](rag-self-hosted-models.md)。关联 LR-540、LR-541、LR-556、KI-425、KI-433。

## LR-576 自部署账本复用须逐条证明模型归属与双路实际状态

**结论**　默认首次启动要求独占空账本。每个文档首次写入时绑定双模型清单、固定探针数值和空间结构。向量写入后按大端 float32 比较模型输出与强一致读回值，确认后同事务记录摘要和应用版本。显式重启先只读核对最新事件、双路水位和实际投影，再启动仓库与调度，能力证据重新取得。

**根因**　相同版本与内容散列不能证明向量仍属于原模型，也不能发现正文、过滤属性被改动或已删除记录复活。总数相同仍可能发生缺失和多余相抵。逐键核对、前后总数及账本水位须同时通过。为避免将自行修复后的状态误当启动证据，核验期间不运行回放或索引工作线程。部署侧仍需保证停写和独占。

**位置与关联**　`ListingModelSwitch`、`ListingRestartAudit`、`JdbcRagIndexRepository`、`RagIndexWorker`、`ListingProjection` 和两路存储实现，见[重启流程](rag-self-hosted-models.md)。关联 LR-32、LR-575、KI-433、KI-434。

## LR-577 自部署中断补偿与正常重启分开核验

**结论**　同条件的独占实例只能显式进入 `recover`，始终不就绪。签名核验后按最新事件授权，锁内复核账本和物理记录，仅补到期且未确认的后端。保留已确认的向量摘要、已用次数与下次重试时间。处理完毕后执行全量只读复核，再停机按 `resume` 独立验证。

**根因**　外部写入与账本提交不能组成同一事务。中断时可能已有实际记录但缺少回执，也可能只有一路成功。普通重放会重置两路水位与重试预算，直接放开续跑又会让待确认记录参与检索。向量版本匹配无法证明其数值来自本次绑定，缺少已确认摘要必须重新生成并强一致读回。单条完成无法排除其他键丢失、额外投影或迟到写入。

**位置与关联**　`ListingRecovery`、`ListingRestartAudit`、`ManagedRagSpaceRegistry`、`RagIndexService`、`RagIndexWorker` 与 `ListingRecoveryTest`，见[中断恢复与补偿重放](rag-self-hosted-models.md#6中断恢复与补偿重放)。关联 LR-32、LR-36、LR-576、KI-435。

## LR-578 千问双模型使用两条固定兼容接口，按空间隔离数据并统一切换

**结论**　千问模式由 RAG 进程显式选择，北京区两条兼容接口共用专用密钥与原受管 HTTP 客户端。沿用 1024 维和 COSINE，另登记千问向量与评分版本。原封不动保留空间权限、预算和记忆逐候选许可。按空间生成新物理目标，独占新账本，绑定整个空间清单与双轮探针摘要。恢复时分别核验每个空间。

**根因**　向量接口使用 `compatible-mode`，重排接口使用 `compatible-api` 及复数 `reranks`。修改一个 SDK 全局地址无法同时表达两条协议，且可能干扰其他服务的模型调用。同维度不证明可混用，旧分数阈值和原版验收证据无法转移。托管服务不提供自部署制品摘要，按实际响应模型和数值确认，禁止伪造制品版本或漂移后自动换供应商。

**位置与关联**　`ListingModelPlan`、`PairedRagModels`、`ListingModelSwitch`、`RagRuntimeConfiguration`、`ListingRestartAudit`、`QwenModelsTest` 和 `QwenSpaceSwitchTest`。见[切换与回退](rag-qwen-models.md)。关联 LR-540、LR-541、LR-575～577、KI-425、KI-436。

## LR-579 千问的 T05 开发组单独冻结运行映射

**结论**　固定原版 A、开发组清单和回放器版本，只在测试类路径接入千问客户端。两轮逐题核对仍由原计分器执行。用模型请求编号关联响应标识摘要、响应体摘要、向量或原分摘要，并将向量摘要关联到实际 Milvus 查询。探针计入总量。

**根因**　A 的受管客户端和审计工具只识别原供应商。直接切换地址会错用协议、评分版本及旧集合。兼容检查引用的评分常量会被 Java 编译器内联，需用同一份原始测试源重编。跨供应商不能共享两轮结论。

**停止条件**　千问实测另受同请求数值漂移即停的约束。相同向量顺序可能掩盖浮点变化，不能等到候选比较才决定是否继续。按用途和请求体摘要记录首次向量或按输入下标排列的重排原分摘要，后续有变化即停止。响应标识和时间本就会变化，不参与数值判定。

**位置与关联**　`scripts/verification/r01-t05-qwen.py`、`R01T05Qwen.java`、`RagDevOutputGuard`、`r01-t05-audit.py`、`test_r01_t05.py`。关联 LR-578、KI-425、KI-437。

## LR-580 千问回放按原始数字和实际查询向量分层取证

**结论**　单输入向量响应解码后，独立读取原始数字文本，分别登记十进制数值、经 double 转 float、直接转 float 的摘要。与首个同用途同请求的参考向量比较变化维数与最大绝对差。参考结果须和实际客户端向量逐位一致。比较用数组仅存于本次进程内，不能作为查询输入或写入索引。

**根因**　不同响应的调用标识天然不同，整包摘要无法归因。只有客户端向量摘要时，也无法区分服务返回值变化和本地解析变化。保留原始请求、原客户端精度和既有数值停止规则，禁止取整、归一化、缓存替代实调及补跑选优。

**中止复核**　完整审计仍要求每次查询都有 Milvus 调用。独立的 `--stopped-embedding` 仅解释异常向量在派发前被拦下的现场，检查同请求首次漂移恰好发生在最后一次调用、没有下游查询、停止的 RPC 与题目匹配。成功解释也以 2 退出，不能作为准入。

**位置与关联**　`RagDevEmbeddingEvidence`、`RagDevEmbeddingEvidenceTest`、`scripts/verification/R01T05Qwen.java`、`r01-t05-qwen.py` 和 `r01-t05-audit.py`。关联 LR-579、KI-425、KI-437。

## LR-581 单题参数对照和完整回放分开计分

**结论**　固定开发组第 77 题、请求体摘要和北京区千问模型。三组只改向量维度与传输格式，每组按预设顺序交错实调 20 次，串行无重试。核对实际格式、维度、有限单位向量以及每个分量的 float32 位。任何不一致均不能计作稳定配置。服务失败即停。对照消耗计入本轮总预算。

**根因**　只有保留每次实际返回才能识别同输入的多组取值。不同维度不能直接比较向量摘要，Base64 也不能保证推理确定性。单题通过只用于选择后续独立验证条件，不能代替双模型探针、建库或完整回放。完整回放仍在第一次漂移时停止。

**完整回放**　2560 维 Base64 仅在测试工具显式选择后启用。单独绑定双轮确认、物理目标和执行映射，避免复用 1024 维索引或凭据确认值。每条向量必须解码为 10240 字节，逐分量对照小端原始位与客户端 float32，分别记录原始字节和统一大端摘要。拒绝格式回落、向量漂移以及跨配置混用证据。默认服务配置不变。

**位置与关联**　`RagQwenParameterProbe`、`RagQwenParameterProbeTest`、`RagDevBinaryEmbedding`、`r01-t05-qwen.py`、`r01-t05-audit.py`。关联 LR-579、LR-580、KI-425。

## LR-582 房源试点只在首个派发前选择路径

**结论**　按实例固定的房源词典 `listing-zh-v1` 只读原文区间，派生词不再进入解析。多因素调度先复核权限及过滤，再按解析结果、实际并发和扣除重排与返回预留的剩余时间决定是否入选。未入选与未知调度版本均使用原版逐命中检查。单独选择批读和原句固定调度仍是独立实验。派发后发生错误禁止重跑原路径。

**根因**　只保留原句和相同的策略标识仍可能改变账本调用次数与时限。对照须重放两路输入及模型原分，逐题复算版本、权限、完整融合池、重排与返回。T05-DEV 两种授权的 RPC 耗时扣除较慢召回路、账本、融合和重排后的 P95 分别为 4.096、3.813 毫秒，故开发预留 5 毫秒。该差值含测量误差与测试开销，不能作为真实网络上界。正式上限待 T05-LIVE 核验。

**位置与关联**　`RagListingTerms`、`RagListingQuery`、`RagRetrievalService.original`、`RagListingBudget`、`RagDevDefaultPathIT`。关联 LR-559～561、KI-438、[开发验收记录](rag-t07-t12-dev.md)。

## LR-583 首轮配额一致，重排前后按完整候选核对

**结论**　同一请求在 `factors-v1` 与 `gap-v1` 下形成相同首轮计划。三因素预留只在两路均可用且不挤占返回容量时成对保留。调度按分支和路别记录实际尝试，适配器返回时固定命中顺序。账本许可必须逐个对应原始命中，重排输出必须与已复核的融合池一一对应，只有语义分与顺序可以按既定评分规则改变。

**根因**　单路预留无法派发一次双路补检，且会使两种策略在补检前就看到不同候选。只看最终前五会漏掉尾部被删除、替换或重复的文档。分别核对已复核池、重排输入和公开返回的覆盖，才能区分融合容量与重排截断造成的丢失。覆盖不参与评分。

**位置与关联**　`RagListingPlan`、`RagListingBudget`、`RagListingRound`、`RagHitVisibility`、`RerankValidator.verifyRanking`、`RagRetrievalService.listing`。关联 LR-582、KI-439、[T14～T16 验收记录](rag-t14-t16-dev.md)。

## LR-584 正式基线分开核对运行制品、原请求表达能力和真源证据

**结论**　T05-LIVE 先比较运行镜像修订和 JVM 实际启动 JAR 与原版构建产物，再核对旧业务入口能否无损构造全部开发请求。原 Agent 响应中的 `retrieval` 仅用于核对领域回查，RETURN 单独采集自 RAG 出口。预检、进程内验签和受控记录复核均不能发出正式放行。

**根因**　共享镜像包含多个服务文件，健康状态和镜像名都不能证明 JVM 正在运行指定版本。原 Listing 会重新鉴权、查询当前版本、重组正文、按条件补取并裁剪公开候选。用 Agent 的安全响应反推原始召回或 RPC 返回，会隐藏截断、失效和补取差异。T05-DEV 的测试层千问适配也未包含在冻结的原版 A 中。

**位置与关联**　`t05_live_preflight.py`、`RagLiveEntryIT`、`RagLiveBusiness`、`RagLiveReview`、`RagLiveCompatibility`。关联 LR-553、LR-563、LR-579、KI-413、KI-440 及 [LIVE 记录](rag-t05-live-preflight.md)。

## LR-585 正式回放分别核对源记录、评测负例与物理投影

**结论**　从开发组合成源按原顺序导出字段和修订，独立保存评测清单。以房源编号、投影修订、操作和正文及属性的规范摘要核对 Listing 出站事件。删除核对墓碑和物理缺席，单路滞后区分账本确认值与物理旧修订。只有真实业务入口的原始请求可用于取证，严禁从答案补条件、从命中反推答案或用向量识别房源。

**根因**　20 个 access 样本都是排除题。每题有一个被测对象、两个禁入对象、零个正向评分；题面本身另有精确过滤。原 Agent 缺少该过滤与缺少业务真源是两个独立阻塞。数值相等也不保证投影一致，表列小数位和 OCR 默认值会改变 Listing 组装的正文及属性。静默去尾零、去属性或换摘要将破坏历史对照。

**位置与关联**　`RagDataset.devSource`、`RagLiveSourceIT`、`ListingLiveFixtureIT`、`RagLiveProjectionIT`。关联 LR-584、KI-440、KI-441 及[本地核对记录](rag-t05-live-listing.md)。

## LR-586 合成投影只在存取事实一致后恢复源格式

**结论**　仅独立候选读取固定摘要的合成源，锁定下一修订后按编号、修订与操作逐字段核对读回行。数值相等且 OCR 恰为源缺省对应的表默认值时，才在副本恢复源小数位和字段缺席。回查先走现有权限、在售、版本及过滤防线，再用相同规则核对修订表摘要。未知修订、字段变化、缺失源或摘要不符均拒绝，普通环境不绑定清单。

**根因**　表精度与默认值无法区分同一数值的不同文本表示，也无法证明 OCR 是明确填入还是缺省。全局改格式或直接用源对象发布都会掩盖真实写入差异。清单只证明固定合成历史，不能解释任意业务行。

**位置与关联**　`ListingProjectionSource`、`ListingRagOutbox`、`ListingRagFacade`、`ListingLiveFixtureIT`、`RagLiveProjectionIT`。关联 LR-585、KI-441 及[候选复核](rag-t05-live-fidelity.md)。

## LR-587 候选入口只传原始过滤，私有许可故障策略由部署控制

**结论**　旧入口继续处理可表达的请求。独立候选仅接受题面已有的单个字符串编号等值条件和冻结查询参数，Agent 重发流水号并签名，Listing 验签、授权、补检并收窄回查编号。私有偏好策略仅对指定空间、记录类型和用途生效，默认严格。许可失败、阶段失败或降级响应均不作为正常结果返回。

**根因**　排除对象与题面条件恰好同号，不能由答案构造请求。检索提示也不能替代领域真源。放宽所有记忆查询的失败策略会改变原版行为，无法证明私有许可在两种策略下都能拒绝。两条新增路径均需基线复核，不能变更 A 的通过条件。

**位置与关联**　`FilteredListingController`、`RagListingIdFilter`、`RagFilteredListingRpcServiceImpl`、`PrivatePreferencePolicy`、`RagLiveEntryIT`、`t05_live_plan.py`。关联 LR-584、LR-585、KI-440 及[候选复核](rag-t05-live-fidelity.md)。

## LR-588 开发期复用现有服务，旧数据从可核验的真源就地适配

**结论**　全仓个人开发按数据范围、权限、时间窗口和回退点隔离。r01 只用受管迁移补齐确定性合成源能证明的房源和修订。固定两份输入摘要，逐条匹配历史事件和最新账本，整批缺失才首次写入，回读与登记同事务。再次执行仅核对，缺项、混批、旧行冲突或可选字段不同均停止。删除、滞后和重试水位原样保留，旧向量绑定留空。

**根因**　同一房源在业务库、历史事件和两路投影的版本可以不同。重灌会丢失滞后样本，按物理版本更新确认位会掩盖重试，从索引补字段或猜测模型会破坏评测独立性。源中空值与空字符串有别，使用 MySQL 空值安全相等逐字段回读。

**位置与关联**　`AGENTS.md`、`scripts/deploy/run-init-manifest.sh` 的 `r01-t05`、`20261228_r01_t05_listing.sql`、`docker/mysql/checks/r01-t05-listing.sql`。关联 LR-585、LR-586、KI-441、KI-442。

## LR-589 制品内容复核、真实身份核验和正式回放分别取证

**结论**　独立重建 A 与候选，保留每个 JAR 的文件摘要及候选内部条目摘要。真实 Auth 和 RAG 状态调用只证明已执行的接口。进程内验签不计跨服务派发，缺少私有记忆正文许可、DOMAIN 或物理预算时，预检只能返回阻塞。

**根因**　打包时间会改变 JAR 字节。候选内部内容复现仍不能使新增业务入口成为原版，也不能证明实际注册、用户最终可见结果或模型部署一致。复用开发环境时需额外核对运行制品和配置漂移。

**位置与关联**　`scripts/verification/t05_live_reuse.py`、`R01ListingStatus.java`、[R04 回执](RAG-ENV-001-R04.md)。关联 LR-584、LR-587、KI-440、KI-443。

## LR-590 开发期单独取证关键词检索与真实房源回查

**结论**　固定关键词请求与 20 个原始过滤请求分开签名。原题只验签，唯一派发的请求须逐字段等于预定的纯关键词请求，关闭重排且保持严格失败策略。真实 RAG 返回后重新验证用户，使用候选 Listing 原有回查逻辑、MyBatis 和 MySQL。按返回顺序核对身份、修订、可见性与领域排除。

**根因**　公开入口固定双路和重排，直接调用会触发未授权的模型请求。替换题面策略或重写响应会破坏签名和可比性。探针内的跨进程签名、实际 Dubbo 和业务回查各自留证，只能支持开发联调判断。正式业务派发、私有许可与四阶段验收仍须独立取得。

**位置与关联**　`scripts/verification/R01KeywordRead.java`、`t05_live_keyword.py`、`test_t05_live_keyword.py`。关联 LR-589、KI-440、KI-443 及[只读联调回执](rag-t05-live-keyword.md)。

## LR-591 房源只读账号随本机工作台地址核验

**结论**　只在显式受管模式 2810 创建账号，限定已有工作台地址、TLS、两条连接和五张表的 SELECT。先锁定建号，核对授权及地址再解锁，重复执行只复核。遇同名冲突、地址变化、权限增减或中断遗留先停。

**根因**　Listing 的在售回查依赖签约排除子查询。只给房源与修订表权限无法执行实际 Mapper。其它业务身份的权限和来源不同，不能复用管理员凭据或放开整个网段。MySQL 账号 DDL 独立生效，不能承诺事务回滚。

**位置与关联**　`scripts/deploy/run-init-manifest.sh`、`r01-t05-reader.sh`、`20261229_r01_t05_reader.sql`、`docker/mysql/checks/r01-t05-reader.sql`。关联 LR-588、KI-444。

## LR-592 r01 候选联调分开核验服务、提供者与真实调用

**结论**　完整候选包与仅供联调的启动扩展分开验摘要。服务端口和就绪状态通过后，核对每个提供者的实例、方法和序列化首选项，再独立记录 RPC 请求标识。普通关键词空池、直接调用 Memory 许可和在用 RAG 自动回调分别判定。

**根因**　Dubbo 应用层配置和提供者实际公布的优先序可能不同，注册成功的服务仍会在记录的列表字段解码时失败。空池没有候选可触发私有回调，独立签名调用能验证真实领域逻辑，无法证明线上调用方已触发同一路径。

**位置与关联**　`scripts/verification/r01_live_services.py`、`live-services/R01AgentRead.java`、`live-services/R01Private.java`。关联 KI-113、KI-443、KI-445、LR-590。

## LR-593 只读联调保留最终加锁并单独恢复临时授权

**结论**　受管 2820 固定来源、TLS、连接数和表级只读权限。只有显式许可流程才临时开启指定库的 LOCK TABLES。验证前独占保存本轮合成数据以备恢复，清理时核对原始内容与版本。异常时优先撤销临时权限，核对不一致则保留现场。开发档关闭周期任务，不改同步业务校验。

**根因**　最终核验必须与写方使用同一把锁，去掉 FOR UPDATE 会让已撤回的来源出现并发窗口。授权变更独立提交，不能依赖样本事务同时撤权。私有投影进入发件箱可能触发索引和模型外发，因此本轮只接收真实生成器产生的单片段并在本地 Memory 核验。

**位置与关联**　`scripts/deploy/run-init-manifest.sh`、`r01-t05-reader.sh`、`scripts/verification/r01_private.py`、`live-services/R01ReadOnlyScheduling.java`、`sql/migrations/20261229_r01_t05_{services,lock,sample}.sql`。关联 LR-591、KI-446。

## LR-594 业务订阅按 Nacos 客户端关联，复启按单独窗口判定

**结论**　同一客户端在 BK-AGENT、DEFAULT_GROUP 发布的接口与端口确定消费方身份，再核对四组 RAG 订阅。提供者自己的监听不计入消费方。开发档只初始化 Memory 的三个延迟引用。工作台恢复和单服务重启分开采证，单次复启窗口只允许 RAG 的启动时间变化。

**根因**　工作台内多 JVM 同址，订阅端口不能区分业务进程。服务健康和接口导出无法证明订阅已经建立。引擎恢复会同时改变多个容器的启动时间，不能用这段时间证明其他服务未受影响。后续检查绑定已复核的重启回执，拒绝其他未核定的启动时间。

**位置与关联**　`scripts/verification/r01_live_recovery.py`、`r01_live_services.py`、`live-services/R01ReadOnlyScheduling.java`。关联 KI-443、KI-447、LR-592。

## LR-595 私有记忆自动许可须关联真实命中、远程回执和最终返回

**结论**　独立千问候选沿用现有 Memory、ES 和 Milvus，以临时空账本及模型专用目标验证。先按事件核对双路实存，再仅移除本轮 Memory 来源及关联行，保留索引命中以触发第二次许可。按请求号、文档、来源、修订、模式和摘要关联真实回调。检查拒绝后未发起重排，回收前再核对物理身份及数据归属。

**根因**　手工调用许可接口、召回前过滤和空池均无法验证非空检索会自动请求许可。先清空索引会把撤回误判为无命中。常驻账本和旧集合没有千问绑定，独立候选只证明该调用路径。回执中的候选、运行制品和临时账本分别核对，不能代替正式部署、持久化恢复或质量验收。

**位置与关联**　`scripts/verification/r01_qwen_callback.py`、`live-services/R01Candidate.java`、`r01_private.py`、`sql/migrations/20261229_r01_t05_sample.sql`、`r01_live_recovery.py`。关联 LR-593、KI-413、KI-443、KI-446。

## LR-596 联调身份按单一服务地址授权，运行身份连同挂载和外发窗口一起核对

**结论**　同一 r01 复用网络、存储和业务表。独立账户绑定静态服务地址。核验镜像、实际启动命令、应用包、额外挂载、运行配置、注册和订阅。带旧版及单路滞后的千问账本不可按 fresh 重放或被普通部署覆盖。

**根因**　工作台地址会在冷启时被别的容器占用。同一镜像可装载不同入口、桥和配置，注册正常也无法证明参数可解码。网关是身份链的一部分。测试窗口内仅接受指定题面、合成投影和固定探针，逐物理派发计数，结果漂移或到期即关闭。联调窗口的全局计数无法证明单请求上限。

**位置与关联**　docker-compose.r01-live.yml、docker-compose.r01-qwen.yml、r01_compose.py、r01_live_probe.py、R01AgentBridge、R01Live、2850/2860。关联 KI-443、KI-448、KI-449。

## LR-597 私有索引和查询各自验许可，领域故障联调保留输入来源

**结论**　测试建索引前逐条验权。检索时先召回，再经真实 Memory RPC 审批元数据，按请求号和获准正文核验重排。撤回只清理本轮被核实的七行，先撤第二条再撤第一条，保持两路召回池不变。独立记录两种部署策略及异常对应的领域错误。

**根因**　查询许可发生在索引建立之后。只有核对实际模型发送顺序、回调及其前后的候选，才能识别越权和错误降级。SQL 和会话故障复用已核实的有序提示，既能隔离故障，也须明确补检 RPC 的实测边界。

**位置与关联**　r01_pool.py、R01Pool、R01MemoryClient、r01_readback.py、R01Readback、2870 和 test_r01_pool.py。关联 LR-593、LR-595、KI-450、KI-451。

## LR-598 带负例的千问账本只能按封存水位只读恢复

- 结论：独立候选显式选择 `t05-snapshot`、关闭 worker 并提供封存摘要。保留全空间模型绑定，仅暴露已核验的房源空间。拒绝写入、补偿、重放和建目标。
- 根因：五条旧版、五条单路滞后本来就不能收敛。正常续跑要求全量完成，空库模式拒绝非空历史。新事件会覆盖旧向量摘要，必须使用原始写入回执交叉核验物理向量，不能从本次读数自证。
- 位置与关联：ListingModelSwitch、ListingRestartAudit、JdbcRagIndexRepository、r01_restart.py。关联 KI-452、T05-LIVE。常规 fresh、resume、recover 和正式 A 不变。

## LR-599 每个私有投影写入后端都要重新获得来源许可

- 结论：RAG 在每个私有 UPSERT 的实际存储边界向 Memory 发送带签名的事件、目标、版本与摘要。Memory 从投影取得主体，按原有锁顺序复核当前真源，签发限时回执。每次重试使用独立请求号，拒绝跨事件、跨后端复用。删除仍能执行。
- 根因：提交时允许不意味着积压任务执行时仍然允许。检索候选回调保护不了更早的向量化和 ES 写入。该检查只保证签发时有效，不能撤回已经发出的请求。
- 位置与关联：MemoryIndexPermit、RagIndexAuthorizationRpcServiceImpl、MemoryRagCandidateAuthorizationService、ElasticsearchProjectionStore、SpringAiMilvusDocumentStore。关联 KI-451、LR-597。

## LR-600 重启后的试测独立记账，按实际派发和请求窗口归属组件计量

- 结论：常驻候选启动封闭，只允许单次开启房源检索。关闭并核清全部请求后才可串行验证私有样本。两段合计受同一时限和总额限制，先查封存原值，缺回执、超限或漂移都拒绝继续。
- 根因：首次真实请求可能再次触发固定就绪探测，按题数估计会漏计。MySQL 全局读数、进程线程采样、容器收发差值也含其他活动，不能折算成单请求预算。
- 位置与关联：R01Resume、r01_restart.py、r01_restart_audit.py 和 r01_pool.py。见 LR-598、LR-599、T05-LIVE。

## LR-601 物理计量按独占请求窗口归属，每层调用保留独立依据

- 结论　六个进程全部确认后才提交请求。以工作任务和同线程业务跨度归属 SQL、连接获取、内部重试，以端口对和请求号匹配 Dubbo 发送及两端解码。诊断回执锁定原始摘要和缺测项，不生成正式上限。
- 根因　MySQL 命令、SQL、可见性检查、RPC 服务端和客户端是不同层级。ES 内部派发、Milvus 首次元数据调用、系统后台检查都可能放大简单计数。不同进程的 nanoTime 只在本机同一 Linux 单调时钟下用于配对，JFR 墙钟只用于各自窗口。零次重试及串行的工作线程峰值无法证明故障或并发上限。
- 位置与关联　MeterAgent、Probe、r01_physical.py、r01_meter_audit.py、test_r01_meter.py。见 LR-600、KI-454、KI-455 和[实测范围](rag-t05-physical.md)。

## LR-602 关键词诊断也必须经过实际模型发送保护

- 结论　候选扩展显式装入原发送拦截器，启动时核对唯一实例，实际 HTTP 执行前复查发送路径与当前窗口。自动就绪刷新与显式探针、业务调用共享一次性额度，异常中断后不重置。
- 根因　关键词本身不要求向量检索，首次进入仍可能刷新模型能力。仅检查搜索模式或发送日志为空不能证明没有模型流量。缺完整关联时保守扣减并保留证据缺口。
- 位置与关联　R01MeterMain、R01Live、Probe.requireGuard、r01_physical.py 和 r01_meter_audit.py。关联 KI-453、LR-600。

## LR-603 连接归属须同时核对内核身份、应用收发和业务跨度

- 结论　TCP_INFO 在同一进程及 SO_COOKIE 内作差。按 Dubbo 帧核对 RPC，驱动业务线程的收发必须唯一匹配 MySQL 连接组合。双请求时以签名请求号、任务及发送顺序归属模型读写。不能唯一归属的连接只保留窗口汇总，不能均摊。短连接缺内核终值时保留双端记录和缺测标记。
- 根因　相同远端端口和可复用的本机描述符不足以标识连接，JFR 的结束时间也可能跨越采集边界。应用重试、SDK 额外派发、TCP 重传与并发容量各需独立证据。
- 位置与关联　TcpMeter、Probe、r01_transport_audit.py、test_r01_transport.py。见 LR-601、KI-456。

## LR-604 定向应答故障只作用于受管的关键词签名请求

- 结论　仅在诊断包启用期间，受管窗口编号、Listing 生成的请求号和对应任务均匹配，且 ES 已真实返回后，才模拟应答丢失或延迟。原认证、截止时间、取消、错误分类及重试循环继续生效。常驻服务卸载扩展。
- 根因　操作共享 ES 或改变业务重试配置会影响其他请求，无法证明原候选在单题故障时的行为。当前只测客户端应答故障，不能推出 SDK 在网络丢包时的重试能力。
- 位置与关联　R01MeterRead、MeterAgent、Probe.received、r01_transport.py。见 LR-602、KI-456、T05-LIVE。

## LR-605 RAG 只保留版本化授权入口，历史结果不扩展当前验收矩阵

- 结论　RAG 检索、领域访问和私有记忆 RPC 始终要求仓库已有的 v2 授权协议、权限修订及主体证明；本次不新增授权版本。部署配置不再暴露授权模式开关，业务角色回退不再参与 RAG 准入。当前 T05-LIVE 只按该协议执行两轮；历史双模式回执作为历史证据保存。
- 根因　并行保留旧授权会让相同代码接受不同准入规则，正式轮次还会重复覆盖已淘汰路径。移除开关和回退路径后，代码、运行配置、回放与放行口径一致；冻结基线 A 与检索算法不受影响。
- 位置与关联　`RagPrincipalRpcServiceImpl`、`RagScopeSigner`、`RagAccessControl`、Agent/Listing/Memory RAG 身份入口、`t05_live_plan.py`、T19/T23/T25 RAG 回放器。关联 KI-458、T05-LIVE 与 OpenSpec 范围收敛记录。
- 冻结数据与现行执行分开核验。删除 T06 兼容清单的历史键会改变整组摘要，故 `RagDataset` 仍逐字节生成原表，`RagLiveCompatibility` 校验全表后只接收版本化场景。候选从 A 取检索实现，从明确清单取当前授权实现，避免打包时带回旧签发器。关联 KI-459。
