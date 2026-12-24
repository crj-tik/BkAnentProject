## Context

`CustomerManagementServiceImpl.createProfile` 已从可信用户写入 `owner_user_id`，同时保存经纪人映射 `broker_id`。搜索按归属过滤，`customer.read.all` 可扩大读取范围。当前详情还会组装已有跟进、委托和收藏，接口中存在这些资料的访问要求。

`matchListings` 在访问客户后读取偏好，用区域或户型作为检索词，对区域、户型和预算评分，返回最多十套房源及理由。区域和户型都为空时直接返回空列表，其他无候选情况也返回空列表。旧 Customer RPC 匹配入口目前要求认证而拒绝调用。实现接入须盘点实际可执行入口和签名权限。

当前 `customer_profile.mobile` 为普通索引，客户实体及登记请求没有身份证字段。`user_account` 当前也没有手机号字段，仅账号名有唯一索引。身份证身份与经纪人手机号唯一性需要新增相应字段和约束。

当前 `profile_type` 为单值 `CUSTOMER` 或 `OWNER`，普通更新会覆盖该字段。房源业主验证要求 `OWNER` 类型，且引用现有档案依赖负责人归属或全量读取权限。多角色和跨经纪人房源引用需要同步调整数据表示及授权投影。

## Goals / Non-Goals

**Goals**

- 客户归属与查看边界在登记、列表、详情和匹配中一致。
- 单次匹配读取获准需求和当前在售来源，输出候选及理由即完成。
- 统一表达成功有候选、成功零候选、等待补充及依赖失败。

**当前业务范围**

本提案中的单次匹配任务以候选及理由交付为完成条件。2026-11-27 用户将系统整体范围延伸至对比后的多轮带看、带看情况登记和成交；后续办理由 `align-sales-followup-and-business-review` 继续设计，不改变匹配动作自身的完成条件。当前代码中的咨询状态和客户跟进入口需在功能盘点中注明用途。

**后续业务问题**

角色停用和身份证错误更正的流程，随后续功能逐项确认。

## Decisions

### 客源负责人和查看权限

首次以买方用途登记人员档案时，买方角色负责人取当前经纪人的可信 Auth 用户。`broker_id` 保存已验证的经纪人映射。人员身份以同一个档案编号维持唯一，业务角色允许同时包含 `CUSTOMER` 和 `OWNER`，每套房源保存自己的负责经纪人。已核实归属的旧记录沿用现有证据和兼容路径。

普通经纪人按买方角色的 `owner_user_id` 查看自己负责的需求及匹配资料。用户于 2026-12-24 明确确认：客户档案列表、搜索、详情的全量查看取当前角色显式授予的有效 `customer.read.all`，在现行同公司业务范围内同样适用于普通用户及管理员，不依赖特定角色名称、不自动给管理员授予权限。同步匹配 1.2 按用户进一步确认的纯角色及业务范围执行，真实买方角色本人用 `customer.match.own`（或已具备本项跨负责人权限），跨负责人须显式有效 `customer.match.all` 和可信同公司范围。客户真实原公司取原建档起点或原店证据；两者矛盾拒绝；不把原店缺失当作原公司缺失，不从未知历史猜公司，跨负责人缺范围拒绝。已核实原本人关系且没有原公司事实保留既有本人路径；已知原公司仍须校验主体公司。管理员无精确码或无可信公司范围均不能跨负责人匹配。档案读取和匹配相互独立，房源仍按既有签名来源校验。用户明确本轮仅同步匹配，持久产物及历史来源 4.3/4.4，Agent 对话/A2A 入口 2.1，独立子资料及其他动作各循其自身权限边界。搜索请求参数只用于收窄范围，同部门关系本身不构成查看许可。

经纪人负责的房源引用某份档案时，可查看该业主的姓名、联系方式以及自己负责的关联房源。该经纪人和当前授权管理员可校正共同业主姓名、联系电话等基础信息，记录前后值、操作人和时间。买方预算、区域、偏好和匹配结果由买方角色权限单独控制。完整身份证不放入业主联系信息投影。

共享联系资料修改拟增加 `profile_version` 及变更历史，按预期版本原子保存，避免 A、B 同时修改而静默覆盖。历史保存允许的字段前后值及实际操作人。角色添加、身份证身份及角色负责人采用各自的明确操作，联系资料更新只修改对应字段。

### 身份与联系电话

买方暂未提供身份证时，由有权经纪人核实姓名和联系电话；仅在无证阶段按规范化姓名与电话组合唯一定位临时买方。可用其稳定引用预约和登记正式带看；临时条件或仅有电话号码不是买方身份。买方及业主联系电话可重复，经纪人自身手机号唯一规则不变。用户确认新经纪身份绑定必须登记手机号，既有缺号不猜、可由原授权入口补登；当前号码归本人 UCID，以 Auth 受管 `auth_broker_mobile` 规范化全表唯一，`auth_broker_mobile_history` 记录实际变更及原操作者，原业务身份事件、权限版本和审计同事务。真实解除经纪身份自动释放当前号码、保留历史；同人经纪编号变化、同公司调店及账号状态变化不自动释放。仅现行具名业务身份管理权限可写及按对象读取，不加入普通账号档案或登录；不验证外部号码归属，不以手机号替代正式证件核验。

用户明确允许普通档案无证先建，未核证档案不等同于正式身份；已核验证件的正式身份仍以身份证唯一。当前 `customer_identity_attestation` 记录唯一带密钥证件查重值、档案证明、核实人和核实时间，仅记录有权经办人已核对的凭据，不保存明文证件号码或证件原件；正式登记统一请求/结果 Schema 归 1.5。若后续有明确取回证件的业务必要和授权，另行设计原文保管。后续可补证，但建立签约草稿前即须取得证件并核实正式身份；未补证不能先取得草稿或候补位。经纪人 B 核实证件与姓名后，若命中 A 已负责的同一档案，必须再核其本人原临时引用、专属当前有效窄归档权限、正式买方当前角色与主档一致以及主体/目标的实际同公司证据，才复用原档并追加关联。正式买方原公司取真实建档起点或原店；未知、矛盾、不符统一拒绝，不从当前归属猜历史，姓名不一致亦返回不泄露目标资料的待核对冲突，不自动合并。命中仅表示同一身份，不改变角色负责人或读取权，也不授予新的签约操作权限。

拟议承接记录为 `temporary_buyer_ref, profile_id, verified_by_user_id, linked_at, source_version`。身份证、姓名归一；需求、电话、带看等原信息不以最新值覆盖旧值，按各源记录的登记时间展示，保留原记录编号、来源、实际发生时间及操作者。追加关联不改写历史业务引用或统计身份，内容按原资源权限投影，保留只对其获准人可见的条目。临时登记、补证关联同一请求重放复用结果；原证件核验证据重放按当前真实事实复用。数据库唯一约束与事务处理正式证件并发，允许已有无证主档保留而仅一份取得同一证件的正式核验证据，不生成第二份已核验证据或重复关联。正式登记统一契约仍归 1.5。原电话资料可能随时间变化；历史缺证件数据按原事实保留，受管迁移不得猜造身份。

### 同一档案的买方与业主角色

复用 `customer_profile.id` 作为人员档案编号，房源的 `owner_customer_id` 继续指向这个编号。拟新增 `customer_profile_role` 保存 `profile_id, role_code, owner_user_id, created_at, created_by_user_id`，以 `profile_id + role_code` 唯一表示角色。`CUSTOMER` 行的 `owner_user_id` 表示买方需求负责人。`OWNER` 角色的使用范围由各套房源关联和当前操作授权决定。

迁移按原 `profile_type` 生成已有角色。原为 `CUSTOMER` 的记录按已核实主表归属初始化买方角色负责人，原为 `OWNER` 的记录只生成业主角色。原字段及原登记归属保留兼容，新增买方角色后，读取权以角色负责人为准。

搜索、匹配和业主验证按角色集合判断。买方匹配要求存在 `CUSTOMER` 角色，房源关联要求存在 `OWNER` 角色，同一编号可以同时满足两者。给原档案添加角色时追加对应角色记录，日常编辑只修改明确提交的资料，不通过覆盖旧类型删除另一个角色。旧接口的单值字段按其兼容用途映射，真实的角色集合由版本化 DTO 提供。

若 A 原先以业主身份建档，此人之后找 B 买房，B 可以在原档案添加 `CUSTOMER` 角色，其买方需求归 B。原有房源及其负责人继续按各房源记录管理。若该档案已经有买方角色，重复新建或再次添加角色不会转移既有买方负责人。角色添加使用唯一约束及稳定请求身份处理并发和重试。

买方角色的负责人转交由有相应操作及客户范围权限的管理员办理，目标须为当前有效的经纪人。记录原负责人、新负责人、管理员、时间及请求标识。角色版本随转交递增，后续读写按当前负责人校验。原经纪人不能用未结束的旧会话继续提交该客户需求。当前负责人的该客户业务历程可随转交读取，原操作者和原会话归属保留其历史事实。

同一位业主的多套房源可以分别由 A、B 负责，人员档案不随各套房源的经纪人复制。业主引用验证按房源关联用途及当前资源范围返回必要引用，完整买方资料读取另行鉴权。首次房源创建使用已认证的登记动作及拟关联的档案验证引用，后续联系信息读取根据已保存的房源负责人关系校验，避免初次关联依赖尚未建立的房源关系。

### 匹配条件与顺序

区域和预算上限是必要硬条件。Agent 可从客户档案及对话提取已有证据，缺失或含义不确定时通过 Supervisor 补问。区域需映射为可核实的区域范围，预算统一为元。匹配前及候选输出前都检查实际房源属于指定区域，且价格不高于上限。

用户明确指定“几房几厅”时，将已指定的房数与厅数分别保存为精确约束。仅明确房数时只强制房数。旧 `preferred_layout` 可保留原文，并新增结构化的 `layout_constraint_json` 记录严格项与可放宽偏好。只有当前来源能证明满足硬条件的房源才能参与排序。

普通户型偏好与面积属于软条件。结果限额内优先列出满足全部软偏好的候选，剩余额度再列满足硬条件但偏离部分软偏好的候选。每套结果标记 `EXACT_PREFERENCES` 或 `RELAXED_PREFERENCES`，放宽候选附偏好值、实际值和差异说明。组内排序沿用可解释评分，两个组的先后优先于评分。若全部候选不满足硬条件，返回真实的零候选，等待用户明确变更需求后再进行新的匹配。

### 一次匹配的输入和结果

管理端入口复用现有 `CustomerController.matchedListings` 的调用路径。受监督入口通过共用 A2A 信封传递稳定的客户引用，Customer 域核对客户访问权并提供当前需求。依赖其他领域的检索或复核，由 Supervisor 关联领域委托及返回，再恢复原匹配。领域 Agent 名称及能力登记以运行目录和真实可执行入口为准。

每次匹配使用当前经纪人有权使用、且经本轮明确确认的需求。领域在运行态基线/已确认条件与可用的较新需求之间检查版本及差异，包括补证归档后同一买方时间线中的获准记录。发现新需求先提示并给出获准差异和原登记时间；不凭登记时间自动替换本轮条件，不向无权主体透露私有需求的存在或内容。明确表达沿用原版、选新版或本轮调整即为确认；尚未选择时，经 Supervisor 共用 `WAITING_HUMAN → RESUME_HUMAN` 续接，不新造信封。续接复查可见性与精确提议版本，选择失效时重新提示，不代选。

每次匹配保存实际使用的结构化条件、需求摘要、确认依据和来源观察时间，关联对话证据或档案版本。参考字段为 `baseline_demand_ref, newer_visible_demand_refs, selected_demand_ref, confirmation_ref`：前两项用于提示；后两项用于保存本轮选择与受权证据，本轮口述条件可记录运行态引用。该选择不触发档案更新，仍按会话结束落档。[匹配 Schema](contracts/matching-actions.schema.json)的 `DemandSelectionView` 与 `DemandSelectionAnswers` 是共用人工等待与续接的类型化载荷草案，不是新动作或成功结果；既有匹配载荷的结构兼容不代表可跳过服务端确认。生成结果前复核房源在售状态及访问范围，候选返回稳定房源引用、当前资料版本、可展示事实和理由。可以使用模型理解需求、解释候选，理由中的事实与版本对应。

本次[动作 Schema](contracts/matching-actions.schema.json)使用 `customer.listings.match` 和客户编号，允许携带从本次对话提取的结构化条件。服务端验证客户权限与条件，未携带时读取档案并按需要补问。本次条件随任务记录保存，对话运行态采用下面的沟通结束规则落档。正常结果区分 `MATCHED` 与 `NO_MATCH`，两者均带实际采用的条件快照和业务记录引用。通过既有[共用 A2A 信封](../archive/2026-12-23-align-listing-marketing-workflows/contracts/README.md)按动作和契约版本校验。输入不足与依赖失败使用信封的等待或失败分支。候选数量暂沿用当前最多十套，评分字段可选，房源价格需明确且不超过上限。

已成功获取全部所需来源并返回候选后，任务完成。检索成功且候选为零，以空候选及原因完成。输入不足进入 Supervisor 补充信息节点，来源失败保留失败或待重试状态。当前 `List<CustomerMatchResponse>` 在兼容期继续提供既有字段，新受监督结果使用明确的结果分支。上层判断任务完成时同时检查信封状态和业务结果。

### 对话运行态与需求时间链

会话开始时记录客户当前需求版本，作为本轮基线。对话中的预算、区域及偏好修正保存在工作上下文，供当次匹配使用，并由已接入的 Agent 与 Memory 生命周期可靠归档。中间表达及其顺序保留在对话中。买方业务需求版本由 Customer 域维护，登录经纪人的个人偏好 Memory 按其原本主体和作用域使用。

未提及的字段继承本轮基线，明确取消某项要求才将该字段清空。最终快照由基线与已明确的需求变化合并，探索性比较继续保留其对话语义。相同人员在多段会话中的运行态分别关联基线版本，按提交时的当前业务状态复核。

用户明确表示结束本轮沟通，或点击结束会话后，Supervisor 记录经过认证的结束事件和最终运行态。一次普通 Agent 轮次收尾和匹配结果交付各保留自己的状态。本次结束事件使用稳定 `closure_id`，绑定接受到的消息序号、当前客户、最终需求快照及其来源依据。确认最终仍有需求变化时直接提交，提交处复查实际操作者当前对该买方角色的写权限；曾经负责或创建会话不构成授权。

拟新增 `customer_demand_revision` 追加完整需求快照、相对上版的变化、实际操作人、发生时间、来源会话及结束事件，并以独立 `demand_version` 串联。已有偏好列保留为当前版本的兼容投影，与新版本记录及当前版本指针在同一事务提交。运行态曾多次变化但最终恢复已落档状态时，不新增业务版本；对话过程仍可回看。

同一 `customer_id + closure_id` 的重复提交返回原回执。`customer_demand_commit_receipt` 同时保存有变化与无变化的提交结果，无变化回执无需制造一份业务需求版本。重新打开同一会话后再次结束，生成新的结束事件。提交先核验当前角色及最终状态，需要实际变更时按基线需求版本校验，较旧运行态不能直接覆盖新档案。版本不符时恢复上下文并展示差异，再依用户明确的当前表达继续处理。

[结束落档与负责人转交 Schema](contracts/demand-actions.schema.json)登记 `customer.demand.finalize` 与 `customer.buyer-role.transfer`。结束事件和来源引用由服务端按原会话核实，实际管理员或经纪人身份取签名上下文。需求快照允许保留尚未明确的字段，执行匹配时再按区域和预算上限的必要条件检查。已有偏好只知道当前值时，迁移记录为当时观察到的基线，不反推不存在的历史修改。

### 会话历史、Memory 与转交

匹配以 `customer_match_record` 保存客户编号、实际条件、候选和理由的业务快照，关联 `conversation_id`、调用及观察时间。会话产物和 Memory 保存该业务真源的版本化引用，并在会话历史中还原当时的匹配结果。重开旧会话时恢复旧对话，同时取当前档案并展示需求差异。继续发起新的匹配时按当次条件重新取得在售事实。

所有官方领域 Agent 和 Supervisor 继续采用现有必须接入的 Memory 生命周期。业务记录按当前客户角色授权，领域私有工作集和登录人个人偏好保留原有的 owner/domain/agent 作用域。基础记忆接入、checkpoint 真源、交付重试与索引投影语义沿用 LR-64、LR-76、LR-77、LR-96、LR-97。

已核实 `SupervisorMemoryLifecycle.beforeTools` 在存在历史摘要或前序运行消息时阻止外部能力调用，LR-65 将原因记录为跨域持久导出授权尚未接通。旧会话继续匹配需补齐绑定精确来源、目标 Agent/context、用途与版本的 export/grant 交接，并在发送前复核当前权限。依赖撤回和权限失效仍按现有约束处理。仅让页面恢复旧文本不足以达到可续接业务的验收目标。

需求版本与匹配记录以 Customer 业务真源提供 `DOMAIN_RECORD` 引用。Memory 采用现有的 `MemorySourceRef` 版本、来源事件和上下文定位机制，Customer 来源适配器验证当前角色权限。Supervisor 的记忆交付继续引用不可变 checkpoint，记忆重试按原事件和来源引用交付，已经保存的匹配或需求变更可以复用其回执。

管理员转交单个买方角色后，B 在自己的账号和会话中按当前角色读取该客户获准的需求版本、匹配记录和必要来源引用。这不是接管 A 的账号或私有会话；其他客户资料、个人 Memory、访谈逐字稿及材料原件仍按各自权限读取，不能凭交接取得全量原文。

### HR 发起的单人业务交接

收到已认证 HR 服务提交的离职或同公司调店交接请求后，仅在本系统核实指定 B 为原门店在岗、有权的经纪人；不跟踪、等待或修改人员流程。素材库按 A 的个人库清点全部素材，各业务域另行盘点 A 仍负有办理责任的全部未结事项；逐项核实权限，库的管理责任和未结业务的办理责任均交给 B。一期不按客户、项目或业务域拆给多人；管理员只按既有权限办理所授权事项，不是无人接手时的默认经办人；正式办理须由独立审核员复核。上述单个买方角色的授权转交只可作为客户项的回执，不能代替整批验收。

单人交接验收清单以各权威域为准，不以通知列表为准。每行记录域、素材或业务引用及版本、A、B、原期限（如有）、实际交接操作者和时间、域核验结果及回执；失败行保留原因。相关域确认无未结项也应留有核对结果，不能将未返回当作零项。

| 核对范围 | 证明同一 B 已接办的域证据 |
| --- | --- |
| 个人素材库 | 按库清册逐项核对素材引用、版本及 B 的承接回执，包括既未共享也未用于任何未结业务的素材。保留原作者、创建及处理记录、授权依赖；私有仍为接任人私有，门店/公司共享范围不变。 |
| 客源与房源 | 未结束买方角色的转交记录、角色版本及获准需求/匹配记录引用；A 仍负责的房源或委托对应的负责人变更回执。共享业主身份不使其他经纪人的房源一并转交。 |
| 带看、签约与审批补件 | 逐套预约或待补反馈的当前经办人；业务草稿、主签约、候补或递补、办理中交易及待补件的原记录、版本、当前经办人和适用期限。审批决定仍绑定原审核人和所审版本。 |
| 营销及其他未结跟踪事项 | 业务草稿、待发布确认、重发核实、素材撤回或其他待办的原业务与承接回执；撤回行列明受影响的方案/素材版本、渠道位置及原截止时间。接办回执不等于已发布、已撤下或外部已核实。 |

业务交接办结前复核清单完整、接任人仍在原门店在岗、各域逐项已核 B 有相应权限，并核其本人对该完整版本的一次显式确认；独立审核通过后才更新当前经办。未指定、B 对任一项无权、漏项、域不可用或缺少回执，都只能保留“交接未完成”，不得把部分或缺证的业务交接提前标为办结。交接中遇临时调用失败或回执丢失，按原项查询或重试，只补缺失的证据，不重复已成功的转交。日常办理中的通知投递或服务调用暂时失败，仍按原业务恢复，不触发换人；重试成功也不代替业务交接验收。独立安全停权可立即执行，不必等待交接，停权本身也不是业务交接办结的证据。

B 在自己的账号续办原业务，新操作记在 B 名下。创建人、实际发布人、历次处理人、签约发起时冻结的人员与门店归属均不改写；业务状态、主位、候补顺位、原期限、审批职责和决定、资源引用及冻结版本均不重置。B 不能沿用 A 的个人确认；客户资料、材料原件、访谈逐字稿及渠道操作仍按各自源授权核验。接管全部个人素材库不等于接管 A 的账号；业务草稿只交办理责任，不复制受限草稿、私人会话、个人 Memory 或其他无关数据，也不重开已结束记录。

### 数据流

临时买方按核实的姓名和电话查重；正式人员按证件唯一，业务角色和房源引用复用同一档案。

```mermaid
flowchart LR
    Document[身份证查重键] --> Person[唯一人员档案 customer_profile.id]
    Person --> Buyer[CUSTOMER 买方角色，独立负责经纪人]
    Person --> Owner[OWNER 业主角色]
    Buyer --> Demand[有权读取的买方需求与匹配结果]
    Owner --> ListingA[房源甲，负责经纪人 A]
    Owner --> ListingB[房源乙，负责经纪人 B]
    ListingA --> Ref[owner_customer_id 指向同一档案]
    ListingB --> Ref
```

```mermaid
flowchart LR
    Form[经纪人核实姓名及电话] -->|未提供身份证| Temp[复用或创建临时买方，可办理正式带看]
    Form -->|已有身份证| Validate[校验证件及姓名]
    Temp -->|后续补证| Validate
    Validate --> Lookup[以证件查重键查找既有身份]
    Lookup -->|身份已存在且姓名一致| Existing[复用原正式档案，不改变归属]
    Lookup -->|身份未存在| Create[在唯一约束保护下建正式档]
    Lookup -->|姓名不一致| Conflict[待核对，不自动归档]
    Existing --> Timeline[关联原记录，按登记时间展示获准信息]
    Create --> Timeline
```

```mermaid
sequenceDiagram
    actor B as 负责经纪人或授权管理员
    participant S as Supervisor
    participant C as 客源匹配能力
    participant A as Auth 与客户归属
    participant L as Listing 领域
    B->>S: 为有权访问的买方客户匹配房源
    S->>C: A2A 传递客户引用及本次调用关联
    C->>A: 验证当前身份、操作、客户归属或管理范围
    A-->>C: 已验证权限及当前客户需求
    C->>C: 从档案和对话提取区域、预算上限及房厅约束
    alt 必要信息缺失或含义不明确
        C-->>S: WAITING_HUMAN 与待补充项
        S-->>B: 显示本次缺失信息
    else 可以匹配
        C-->>S: WAITING_DOMAIN 受约束的在售查询
        S->>L: A2A 传递区域和预算上限等硬条件
        L-->>S: 受权的在售事实及版本，或明确失败
        S->>C: RESUME_DOMAIN 关联回原任务
        C->>C: 复核硬条件，完整符合优先，放宽随后标差异
        C-->>S: 候选及理由、零候选原因，或执行失败
        S-->>B: 展示匹配结果和一致的任务状态
    end
```

```mermaid
sequenceDiagram
    actor U as 经纪人
    participant S as Supervisor
    participant C as Customer 需求真源
    participant M as Memory 与会话归档
    S->>C: 读取当前需求版本和角色权限
    C-->>S: 基线需求版本及当前负责人
    loop 本轮对话
        U->>S: 表达或修正需求
        S->>M: 归档对话、运行态和匹配产物引用
    end
    U->>S: 明确结束本轮沟通或点击结束
    S->>C: 最终需求、基线版本、角色版本及结束事件
    C->>C: 当前权限和版本校验
    alt 最终需求确有变化
        C->>C: 原子追加需求版本、更新当前指针并写回执
    else 最终需求与档案相同
        C->>C: 只写无变化回执
    end
    C-->>S: 本次结果及需求版本
    S->>M: 归档结果引用，保留对话时间顺序
```

### 主要表字段与边界

| 数据用途 | 现有字段或接口 | 设计约束 |
| --- | --- | --- |
| 客源档案与责任人 | `customer_profile.id, profile_type, name, mobile, broker_id, owner_user_id, source_channel, remark, deleted, created_at, updated_at` | 保留历史字段，买方需求的新授权以对应角色负责人为准，业主联系信息按房源关联范围返回 |
| 身份与业主档案引用 | 现有档案无证件身份字段，房源的业主引用使用 `listing_info.owner_customer_id` | 拟在 `customer_profile_identity(profile_id, document_lookup_key, document_ciphertext)` 查重并保护证件，同一 `profile_id` 兼具买方与业主角色。买方资料按角色权限读取 |
| 人员业务角色 | 历史 `customer_profile.profile_type` 单值记录保留 | 拟新增 `customer_profile_role(profile_id, role_code, owner_user_id, created_at, created_by_user_id)`，买方需求负责人独立记录，房源引用仍使用同一档案 ID |
| 买方需求时间链 | 当前偏好直接位于 `customer_profile.preferred_area, preferred_layout, budget_min, budget_max, preferred_area_min, preferred_area_max` | 拟新增 `customer_demand_revision(revision_id, profile_id, demand_version, previous_version, closure_id, conversation_id, run_id, demand_json, changed_fields_json, source_refs_json, operator_user_id, occurred_at, recorded_at)`，以 `profile_id + demand_version` 唯一。当前版本指针及旧列投影同事务更新 |
| 结束落档回执 | 当前没有对应的需求结束回执表 | 拟新增 `customer_demand_commit_receipt(profile_id, closure_id, request_hash, outcome, demand_version, revision_id, created_at)`，以 `profile_id + closure_id` 唯一，支持无变化及重试 |
| 会话匹配业务记录 | 当前响应为 `CustomerMatchResponse`，Agent 侧有任务和产物存储 | 拟新增 `customer_match_record(match_id, profile_id, conversation_id, run_id, request_id, criteria_hash, criteria_json, result_json, observed_at, created_by_user_id)`。会话中的 `matchRecordId` 引用该快照，便于重开与客户业务交接 |
| 负责人转交 | 买方角色使用规划中的 `customer_profile_role.owner_user_id` | 增加 `role_version`，拟新增 `customer_role_transfer_record(transfer_id, profile_id, from_owner_user_id, to_owner_user_id, operator_user_id, request_id, from_role_version, to_role_version, created_at)`，与当前负责人原子变更 |
| 会话与记忆真源引用 | `agent_workflow_checkpoint.task_id, session_id, snapshot_json, checkpoint_version`；`agent_task_artifact.artifact_id, task_id, session_id, version_no, content_json, metadata_json`；`agent_memory_delivery.context_id, event_id, run_id, checkpoint_version, message_ordinal, sequence_no, content_hash, permit_id, state` | 在产物和来源引用中关联客户业务记录的 ID、版本与用途，沿用 checkpoint 定位及交付重试，客户权限与私有会话权限分别检查 |
| 共享联系信息校正 | 当前 `customer_profile.name, mobile, wechat_no, updated_at` | 拟增加 `profile_version` 和 `customer_profile_change_record(profile_id, from_version, to_version, changed_fields_json, operator_user_id, request_id, created_at)`，按当前作用域返回可见字段 |
| 客户需求 | `preferred_area, preferred_layout, budget_min, budget_max, preferred_area_min, preferred_area_max, intention` | 服务端读取当前需求，按本次需求生成内容摘要。旧字段金额单位在适配时明确，防止万元与元混用 |
| 结构化匹配条件 | 当前区域与户型主要为文本字段 | 新增或投影 `region_refs_json, budget_upper_yuan, layout_constraint_json, criteria_hash, criteria_source_refs`。保留原字段及对话证据，明确必要条件和软偏好 |
| 身份与联系资料 | 客户联系电话沿用 `customer_profile.mobile` | 无证时经纪人核实姓名与电话组合，正式身份按受保护证件唯一；补证关联正式档案后原资料按登记时间并存。客户电话可重复，经纪人手机号唯一 |
| 房源候选 | `listing_info.id, owner_user_id, title, address, layout, area, asking_price_yuan, status, version, deleted` | 仅当次可读、在售、未删除的房源，跨域金额用元及十进制字符串 |
| 当前匹配响应 | `CustomerMatchResponse.customerId, listing, matchReason, matchScore` | 保留既有字段及兼容读取，评分仅用于组内排序，补齐稳定引用、观察时间、版本与有结果/零候选分支 |
| 任务关联 | `agent_orchestration_run`、`agent_tool_invocation`、`agent_workflow_checkpoint` | 复用运行、调用、等待和结果记录，区分空结果与未执行成功 |

现有表依据 [Customer 初始化定义](../../../sql/migrations/20261013_mysql_init_bootstrap.sql#L107)及[用户负责人迁移](../../../sql/migrations/20261111_customer_user_owner.sql)。来源与任务字段沿用[已有数据流定义](../archive/2026-12-23-align-listing-marketing-workflows/dataflow.md)。

经纪人账号字段依据[账号实体](../../../auth-service/src/main/java/com/bkanent/auth/entity/UserAccountEntity.java#L9)及[账号表](../../../sql/migrations/20261013_mysql_init_bootstrap.sql#L17)。手机号唯一与身份证查重均为本期新增设计。

记忆交付字段依据[持久交付迁移](../../../sql/migrations/20261019_supervisor_memory_delivery.sql#L9)，会话产物依据[初始化定义](../../../sql/migrations/20261013_mysql_init_bootstrap.sql#L800)。私有偏好主体与跨域历史使用边界见 [LR-65](../../../docs/logic-rationale.md#L649) 和 [LR-97](../../../docs/logic-rationale.md#L945)。

## Risks / Trade-offs

- 客户资料和匹配结果都具有客源查看边界，房源本身可见不代表可查看其对应客户。
- 当前详情响应组装多个旧业务对象，应使单纯查看客户资料只依赖该次需要的授权；关联资料各按对应权限返回。
- JSON Schema 验证字段、必填项及结果分支，实际区域归属、金额比较、明确房厅相等、组间排序由领域运行逻辑验证。模型分数不能替代这些检查。
- 旧文本户型或地区资料若不能可靠解析，保留来源值和未知项；针对本次硬条件无法证实的候选，先返回可核实的其他候选。
