# P0 已有业务主链清单
清单表示待接通和验收的边界，不是已通过声明。每行均要求：同一用户的两种入口交替，原领域的权限/业务身份/资源范围/版本/幂等/回执保持一致；拒绝、歧义及过期版本不写。更细的管理、配置和异常维护入口不对模型普遍开放。
| 业务目标 | 基线中定位的实际源/入口 | 双向验收及边界 |
|---|---|---|
| 客户建档、读取及需求修订 | CustomerPersonRegistrationController、CustomerPersonRoleController、CustomerDemandRuntimeController | 读取指定买/卖方视图并补需求；无权字段不传，不猜楼盘关系 |
| 房源登记、提交上架与审核结果 | ListingController、ListingApplicationController→ListingApplicationService.submit/get/review | 手工草稿→对话提交申请→原真实性审核→双入口同回执；复用既有审核员权限、不以 ON_SALE 查询找草稿 |
| 匹配、推荐和对比 | StudioCustomerDemandClosureService、StudioRecommendationPairService、ListingComparisonController、ListingMcpTools | 同一工作引用已选房源、报告版本；未选择的候选不作已确认对象；当前资料变化重新核权 |
| 预约、实看与反馈 | ListingViewingAppointmentController 及现行带看服务 | 两个入口取得同一预约/实看事实；不把待确认当完成 |
| 签约与过户 | ListingSigningRegistrationController、ListingSigningApprovalController、ListingTransferCompletionController | 使用同一交易及办理事实；原审批和双边确认不变 |
| 营销正文和部门发布 | IndependentTextDepartmentApplicationController、IndependentTextDepartmentEnqueueController | 真实正文、批准的部门入队回执，不管理外部渠道 |
| 访谈 | InterviewController、InterviewTools、InterviewMcpTools | 多场访谈属单目标时逐对象返回；发起成功不等于访谈完成 |
| 经营复盘 | StudioReviewDelegationController、StudioReviewDelegationService 与平台经营域 | 复盘工作台与对话授权一致，不恢复旧 RPC 或扩张跨域源 |
真实领域方法缺失的 Agent 写入口不得通过拼 token/伪造工作来源绕过；仅“列在清单”不能成为权限授予依据。工作台通用管理员配置、RAG、外部支付、真实外部渠道、五层组织均排除。

**已验分界：** 原工作台登记产生的待审核房源可以在与原会话无关的管理态读取链中按 ID、行版本复核。登记原 HTTP（Spring MVC/MyBatis/H2）与返回的已签入领域事实有同数据行证据。核对当前状态有逐对象读回执；这一结果不是“已提交上架”。原 Listing→Customer 写链仍拒绝持 Run/session 的直接核业主请求；2026-12-30 已确认本 Work/Run 对指定单套、指定版本一次申请的独立受限委托；本次房源试点采用同一原申请和原审核，详见 [房源提审契约](listing-submission.md)；旧接口限制不变。


## 其他七行的真实可复用边界（不是完成声明）

| 行 | 原办理、真实事实和权限 | V3 适配以及不得误用的入口 |
| --- | --- | --- |
| 1 客户 | `CustomerPersonRegistrationService.register`、`CustomerPersonRoleProjectionService.detail(personId, role)`；客户域原 `customer.read`/`customer.read.all`，再按角色、负责人与公司范围。现有固定需求工作由 `CustomerMatchingWorkflowHandler` / `StudioCustomerDemandClosureService.execute` 处理。 | 优先接到本人显式选中的角色和档案/楼盘关系，不拿 personId 猜旧 profileId，不把整个客户画像送给模型。工作台人工核验及原件已见声明不由 Agent 自动代填。 |
| 3 匹配/对比 | `SupervisorRecommendationService.temporary/formal/readReport`、`ListingSnapshotWorkflowHandler`、`StudioRecommendationPairService`。复用 Customer 的正式匹配收据、双方当前读权限、原推荐版本及两套明确选择。 | V3 将工作目标关联到已存在的具名动作，正式推荐需精确 relationshipId 和当前需求。管理行版本不等于上架快照 revision/contentHash；原同 Work 报表不能改成跨用户、跨 Work 任意读取。 |
| 4 预约/实看 | `ListingViewingAppointmentService.schedule`，`listing.viewing.appointment.write.own` + `customer.viewing.appointment.source.own`；实际看房及反馈由 Customer 的原 HTTP、`customer.viewing.write.own/read.own`及原当前事实处理。 | 原跨域预约核验明确限 Listing 指定直接用户请求；本次上架授权无权用于预约/实看/反馈。若要 Agent 直接写，这一用途需另行授权。否则可转原组件的用户办理，不能报 Agent 已办理。 |
| 5 签约/过户 | `ListingSigningRegistrationService`（`listing.signing.write.own`）、独立 `ListingSigningApprovalService`（`listing.signing.review.approve`），`ListingTransferCompletionService` 读取/补正/确认分别按原证据及操作权限。 | 原用户直连身份核验不接收通用 Supervisor 运行票。新增直接代填/提请是新的委托范围；业务双方和独立审核人不被 Agent 代替。 |
| 6 营销 | `MarketingDraftWorkflowHandler` 已有正式结构化保存及发布动作；独立正文、部门申请和入队由 `IndependentTextDraftController`、`IndependentTextDepartmentApplicationController`、`IndependentTextDepartmentEnqueueController.confirm` 处理；正式发布使用 `marketing.campaign.publish` 及当前部门核验。 | 先按当前文本和版本精确复用已有写法；旧类型的稿件/渠道回执不等于独立正文、批准部门申请或 MQ 入队。若相关新契约只允许原 HTTP，再集中决定是否开放专用委托；不连真实渠道。 |
| 7 访谈 | `InterviewOfficialA2aAgent` 的 `openInterviewCase/generateQuestionSet/confirmQuestions/startInterviewSession` 与既有 `InterviewController` 共享 `InterviewPrepService` 等；`interview.initiate`、原场次及目标。 | 普通访谈可实施已授权原工具复用；逐对象回原 case/session、明确问题阶段，不能重复开场。“已发起”≠“访谈完毕”。正式成交的业主邀请另有限定直连交易源和原角色，不能拿普通访谈绕过。 |
| 8 经营复盘 | `StudioReviewDelegationController.prepare/confirm` → `StudioReviewDelegationService` → `ScopedReviewDelegationExecutor`，已有 `business.review.plan.write.store`/`business.review.plan.confirm.store`。 | 原真实 Work/Run、门店、月报、复盘号、计划版本和参数摘要可以复用；维持原明确确认，原开关默认关，前端使用原 `ReviewWorkspace`。草拟结果不是治理计划生效。 |

无新业务授权即可推进的顺序：精确客户身份/需求引用和原匹配 → 两套推荐/对比 → 原复盘 prepare/confirm → 普通访谈。需要改变用户直连限制的不同用途集中列出再决策，不逐条开新规范，不把首条房源委托推广到任何其他写动作。

已接通适配的精确阶段与回执见 [业务来源与边界](business-sources.md)；不以受控测试代表目标环境部署。


## 2026-12-30 已确认的最小机办范围（取代上表中仍待决的表述）

| 原目标 | 唯一受限动作 | 绑定原事实 | 必须保持的原人工边界 |
| --- | --- | --- | --- |
| 正式/临客预约 | VIEWING_FORMAL_BOOK、VIEWING_TEMPORARY_BOOK | 原房源、原询问或临客、指定时间与版本，正式预约按原北京日归属 | 不登记实际到访、不代客户/经纪人确认 |
| 签约预检/草稿 | SIGNING_PRECHECK、SIGNING_DRAFT | 原房源、正式买方/业主身份、实际行版本和草稿回执，按原北京日归属 | 草稿不是主位，不生成正式签约；双边确认、签约审核、过户核验保留 |
| 独立原文与部门申请 | MARKETING_INDEPENDENT_TEXT_SUBMIT、MARKETING_DEPARTMENT_APPLICATION | 原文 ID、原 SHA、版本、当前实际部门与授权 | 原文人工审核保留；部门申请不是已发布，MQ确认和实际 ACK 保留 |
| 已成交卖方访谈 | SELLER_INTERVIEW_ELIGIBILITY、SELLER_INTERVIEW_START | 原房源/签约/办结/卖方和成交 sourceRef 的完整关联 | 仅资格核验与原 DRAFT 场次，不能发送邀请、给参与者颁发凭证或代答 |

用户另确认：V3 已冻结目标不再默认增设通用工具审批，但原显式风险配置和原业务人工节点保持。权限仍来自实际当前角色/业务身份/资源和原版本，不因登录、创建 Work 或发送模型指令授予。四类闭集列于实际 Auth action enum；不允许泛代理、拿房源提审凭证代办这些能力。纯文案生成另由已确认的显式角色能力授权，不隐式保存业务稿。

显式风险批准沿用原 ApprovalGate。Auth 在真实原 /messages 冻结 Work/Run、原命令目的摘要、原批准 ID/批次摘要/版本、原请求体摘要及时间，登记时不发执行票。原回调必须实际完成原图批次和主体校验，再于当前目录锁中检验角色、精确命令与原批准批次、原请求及当前回调签名、业务日归属，签发一份有限办理凭证。拒绝、撤权、原批次不符或过原日界不下发业务请求；不会形成新审批业务或让重复原回调重新派发。既有单套房源提审的显式风险批准同样复用原批次账，仍使用专用房源签发、原 Customer 核验与独立真实性审核原接口，不扩张八个其他受限动作。
