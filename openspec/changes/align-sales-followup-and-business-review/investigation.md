# 带看、成交、访谈与经营复盘现状调查

源码调查日期：2026-11-27；目标规则更新：2026-11-30。现状依据为活动模块源码和受管迁移；未查询业务库、执行迁移或验证联机业务。历史合同、结算和 trade 服务已退役，不计作当前能力。

## 业务目标（不是已实现能力）

| 权威事实 | 产生的业务结果 | 边界与例外 |
| --- | --- | --- |
| 经纪人登记双方已正式签约、签约时间及合同总价 | 按实际签约月份计入个人套数和总价 | 草稿、单纯占位或排队不计数；不等签约审核或交易完成，不产生实收或业主受访资格 |
| 管理员审核通过签约登记 | 进入交易办理，停止该房源的新推荐和新带看；仅自动取消尚未实际进行的逐套预约并通知负责人 | 已实际开始的可继续并补记，已完成历史及行程内其他房源保留；样板宣传营销草稿不受影响；不封存候补、不算交易成功 |
| 管理员说明原因退回过户材料，经纪人补交 | 同一交易仍在办理中，只追加交易信息/材料修订及审核记录 | 不新增交易流程节点、不释放主位、不触发候补。明细可见不等于可读原件；负责人及本笔审核管理员可看，门店负责人另有专项授权才可看原件 |
| 负责经纪人提交过户完成材料，获准管理员审核通过 | 记为成功交易，封存本周期候补并通知；原交易卖方可由经纪人核验证件和正式档案后发起访谈 | 一期可提交文字说明、Word、PDF、图片等，不依赖外部过户接口；不要求额外证明已结清房款或交房。上传或提交本身不等于办结 |
| 管理员确认主位取消或交易终止 | 保留原交易及取消／终止状态；如原已计数，按最新状态回溯剔除原签约月的套数和原合同总价。当前周期有有效候补时自动递补首位 | 不在取消／终止月另记负成交，不改变实收佣金；未曾成功不能访谈 |
| 曾成功的交易后来由管理员作废 | 保留成功事实与作废状态，按最新状态剔除原签约期贡献；访谈可以保留作失败经验。房源回已登记，重新送审上架 | 不作成功案例，不重开已封存的候补队列，不自动退款 |

正式带看可绑定正式买方或经纪人核实的临时买方；一次行程可看多套，逐套登记反馈，并允许多轮。待审核的主位仅互斥其他买方的主签约，不阻止按原在售资格推荐和安排带看。资料退回保留原买方及占用，在原登记补正后重新送审，不记为买方放弃。

门店取各参与经纪人正式发起签约时的可信归属，签约月份取实际签署时间，展示个人分组取查询时本人当前门店。例：甲店发起、调到乙店后才签署或办结，业绩仍归甲店；本人在乙店查询时归入“其他门店业绩”，取消亦从甲店原签约月剔除。经营汇总分个人、门店、公司，各自按稳定交易去重，不逐层相加。例如两位经纪人分属甲乙两店、共同参与 300 万元合同：两人各记 1 套/300 万元，两店也各记 1 套/300 万元，公司只有 1 套/300 万元；同店协作则该店仍只有 1 套。报表仅显示最新有效值。原交易全流程和取消记录按负责经纪人、门店负责人、管理员的获准范围查看；同店同事仅见获准排行，不见他人明细。复盘须形成具体改进计划，由门店负责人确认，每项行动有独立负责人及期限。业主仅能参加本人获准场次，不取得系统业务操作权。

补充确认：逐套反馈由经纪人确认保存，不经管理员审批，字段为实际带看时间、客户意向、满意点、顾虑和下一步，未提供项保留未知。经营分析同时需要房屋成交总价及实际收到的佣金，分别记录来源和发生时间。

补充确认：经纪人逐笔登记到账、退款及更正，管理员确认生效并保留历史；预留外部财务确认接口。采用用户图片的广州参考作为项目默认买方 1.5%、卖方 1.5%、合计 3%。买方侧实收归买方负责经纪人，卖方侧归房源负责经纪人，按各侧实际到账分别累计。

补充确认：单侧费率由经纪人提报并说明原因，管理员确认后仅更新本宗成交的费用约定。成交作废原则上不退款，确需退回须申请并说明情况；仅实际退回且经确认的部分不算入实收业绩。同店排行支持当前实收业绩、成交总价及成交套数，未指定默认项；这是目标口径，不代表现有排行已接到对应事实。

补充确认：带看由经纪人登记，不要求现场打卡或实时开始状态；预约只留记录，实际带看信息达到完整性要求且经纪人确认后才计入。若其他买方先取得签约占用，提示相关经纪人；其后尝试签约时，入口拒绝重复主登记并返回真实候补结果，不依赖是否读过通知，也不反向否定实际带看。

补充确认：无证买方可由经纪人以姓名和电话核实临时身份，用于带看；补证核实一致时归到唯一正式档案，关联记录按登记时间并存。客户受访限定曾有成功交易的卖方业主（含成功后作废的原交易）；只签约、仅审过或未成功就取消／终止均不具备资格。经纪人核实原交易的卖方和证件档案，不加访谈资格的管理员复核，不向受访者开放逐字稿。现有场次以平台用户认证及关系为前提，缺少与成功成交及业主正式档案的绑定；`interview.respond` 不能直接等同于客户的仅参与权限（KI-312）。

补充确认：完成且获准分析的访谈全部交经营分析域 LLM Agent 提炼；原始逐字稿保留，不因经验共享而改写，仅本场负责访谈的经纪人与有权管理员可读。通过脱密检查的分析成果跨店面向全体内部员工，原文与授权明细不随成果公开。

补充确认（经验修订）：合格访谈完成后自动提炼，按主题追加修订，保留反例和适用条件；员工检索与业务 Agent 引用共用当前脱密投影。普通修订只用于后续业务，不回写、不重生成旧交付，不主动提醒用过旧版的在办事项。严重隐私或规则冲突线索不等批处理：Agent 可立即暂停确切版本的展示和引用，不能自行解禁。有权的经营或知识运营人员复核，误报可恢复原版；属实只开放修正版，旧版继续停用，原资料仅供受限审计，不继续披露。

补充确认（评价与取数）：同一回复的多条实际建议可分别选“有帮助／没用”，原因选填。同一员工改选或补原因均保留修订，按员工和实际交付各取一份最新有效意见；只回执“反馈成功”，不推送处理结果。窗口收满即可排入唯一任务，一般在凌晨批处理，不指定具体钟点。取数截止点是任务实际开始，不是封窗入队；记录截止点及使用的反馈修订，排队期间已生效的改选须纳入，旧意见不累计。

补充确认（观察）：建议交付后收三轮有实际业务意图的提问，窗口内首次续给才延至四轮。一次续给多条、后续再给及重试均不叠加；第四轮即使再给也封窗。简单应答不计，一条多问只计一次。同一员工、会话和业务可长延时续收，未满而明确结束或切换业务则记样本不足，不建任务。后台先判断相关性：低则结束，高则产出内部分析；不能据此证明员工采纳或经营效果。

定向建议反馈复核：[私域经验反馈](../../../memory-service/src/main/java/com/bkanent/memory/service/MemoryExperienceService.java#L96)以私有经验修订和归档 USER 消息为依据；[复盘行动反馈](../../../platform-operations-service/src/main/java/com/bkanent/businessreview/web/ReviewController.java#L65)针对计划行动。[Supervisor 消息台账](../../../agent-service/src/main/java/com/bkanent/agent/memory/SupervisorMemoryJournal.java#L39)能追溯同一 run 的消息次序，不等于已按实际交付关联提问并判定三轮或四轮收满；模型工具循环的轮数也不适用。目标是另建受权建议交付引用与异步观察回执，未验证运行态，见 KI-317。

候补目标：草稿前核实双方正式身份，草稿不占主位或候补位。遇主占用时按本轮入队时间排序，房源内并发互斥，最多三位；满员被拒者没有后备位，有空位时须另行发起。经纪人可退出本人经办的候补，重入排尾。主位取消或交易终止由管理员确认后，系统自动将第一有效候补递补为唯一主位，不再审核递补资格。仅在实际递补成功后通知；从成功时起等经纪人确认，限连续三天，周末不顺延，不依赖送达或已读。期限内确认即进入正常签约，不重复申请；超时未确认视为放弃，自动递下一位，下一位按自己的递补成功时间起算。递补不是签约事实，不免除后续正常签约资料审核。

通知目标：全平台更新面向全部内部员工，定向更新仅通知受影响人员，每人每版本提醒一次。已发布方案只收到图片更新或撤回图库共享的提示，不回写；仍有独立有效发布授权的可继续展示。只有实际发布用权失效才生成三天处置待办，列明方案修订、图 UUID/版本及原截止时间。经认证 HR 发起的业务交接办结前，全部个人素材库（含未共享且无未结业务引用的素材）及所有未结业务须点清，并由同一名指定且获准的在岗经纪人接手；交接不重置期限，也不使历史创建、发布、处理人变成同一身份。

媒体源码复核：[提交入口](../../../media-worker-service/src/main/java/com/bkanent/media/service/impl/MediaGenerationTaskServiceImpl.java#L78)分配任务号，并按房源校验授权；[消费者](../../../media-worker-service/src/main/java/com/bkanent/media/mq/MediaGenerateTaskConsumer.java#L56)生成整批文件后逐个上传，汇总 URL 列表并在异常时标记任务失败。此链不证明已支持独立通用图、逐图 UUID、按失败项三次重试或按方案内图片撤权。详见 KI-279、KI-315。

定向源码复核：自动归档生成脱敏资产，原始话轮另存，[访谈归档](../../../interview-service/src/main/java/com/bkanent/interview/service/InterviewCollectionService.java#L72)未写 `asset.rawContent`；人员侧原文读权不能从通用场次 `READ` 推断。知识域读取的是已发布且合格的脱敏投影，见[受管视图](../../../sql/migrations/20261029_platform_operations_view_owner.sql#L1)。[现有复盘读取](../../../platform-operations-service/src/main/java/com/bkanent/businessreview/domain/DomainParallelHttpReadAdapter.java#L76)是房源与已发布知识，不是本轮的全量获准访谈分析入口。

定向复核材料与筛选入口：[房源素材登记](../../../listing-master-service/src/main/java/com/bkanent/listing/service/impl/ListingAssetServiceImpl.java#L26)保存素材分类、存储引用、可见性等元数据，不等于已经支持多格式过户举证、按交易授权下载或管理员办结审核。[营销内容检索](../../../marketing-content-service/src/main/java/com/bkanent/marketing/controller/MarketingContentController.java#L46)的审核/发布状态用于查询内容，不等于营销选材按房源或交易状态包含与排除。不得把受限举证附件直接挪作成交案例照片。当前[发布提供方](../../../marketing-content-service/src/main/java/com/bkanent/marketing/campaign/CampaignPlatformProvider.java#L3)只声明发布、核对及效果读取；[分发及核对](../../../marketing-content-service/src/main/java/com/bkanent/marketing/campaign/CampaignLifecycleService.java#L191)记录的是发布尝试的结果，并非第三方渠道已撤下帖子的证据。

下方第一张数据流图中，实线表示源码中已有调用或读写实现，**不代表运行验收通过**；虚线表示本次需补建或明确的业务对接。其后的递补流程图全部是目标规则。表间 ID 与跨库来源引用是业务关联，不据此推断数据库外键。

## 现状数据流与待补接口

```mermaid
flowchart TB
    broker[经纪人]
    customer[(customer_profile)]
    inquiry[(customer_listing_inquiry)]
    follow[(customer_follow_record)]
    listing[(listing_info 与 listing_status_record)]
    broker -->|既有跟进 REST；SHOWING 也是跟进类型| follow
    customer -->|customer_id| follow
    customer -->|customer_id| inquiry
    inquiry -->|可选 inquiry_id；间接关联单套 listing_id| follow
    broker -->|既有状态接口可 ON_SALE 转 SOLD| listing
    follow -.->|待建：结构化多轮行程与逐套反馈| visit[拟议带看事实；尚未建表]
    visit -.->|待建：登记实际签约时间与合同总价| deal[拟议签约事实与状态历史]
    deal -.->|正式发起的主位与候补互斥| reservation[拟议唯一主位及候补队列]
    deal -.->|签约登记经管理员审核通过| approved[交易办理中：停止新推荐和新带看]
    approved -.->|只取消该房源尚未实际进行的预约| cancelled[逐套预约取消及原因回执]
    cancelled -.->|按受影响记录的负责经纪人去重通知| notice[通知服务及发送回执]
    approved -.->|经纪人提交过户说明或附件，管理员审核所提交版本| success[交易成功：封存候补并通知]
    success -.->|仅在素材有权使用且已脱敏时| caseMarketing[已成交案例营销，不开放该房预约]
    success -.->|以原交易和正式卖方档案核验访谈资格| session
    deal -.->|待建：交易记录与房源状态的一致性| listing
    stats[(经营 KPI／日工作量／流转／门店快照)]
    visit -.->|按确认的实际带看统计| stats
    deal -.->|个人套数和总价按签约月计，失效按最新状态剔除原期| stats
    broker -.->|待建：逐笔到账／退款／更正| received[拟议佣金事实；尚未接通]
    received -.->|待建：管理员确认精确版本| moneyEffective[生效佣金事实及去重回执]
    finance[预留外部财务确认；当前不默认启用] -.->|可信来源绑定同笔，避免再次入账| moneyEffective
    moneyEffective -.->|按买卖侧实际到账归属并汇总| stats
    stats -->|既有只读查询；范围待分层| analytics[经营分析与排行]
    case[(interview_case)] --> session[(interview_session)]
    session -->|归集与快照；也支持人工上传| asset[(interview_asset)]
    asset -->|已发布且合格的脱敏版本视图| kg[知识提炼／修订／审核／发布]
    kg --> knowledge[(knowledge_case／revision／source_ref)]
    knowledge -->|已发布知识及来源复验| review[真实复盘来源适配器]
    listing -->|已有 HTTP 读取设计；KI-273 尚阻断授权与样本范围| review
    asset -.->|待明确：直接访谈诊断来源及用途权限| review
    visit -.->|待建：真实带看／反馈来源| review
    deal -.->|待建：真实成交来源| review
    review --> matter[(复盘事项／证据／诊断修订)]
    matter -->|已有计划写入、确认、反馈服务| plan[(计划修订／动作／回执)]
```

图中 Interview→Knowledge 是现有版本化来源路径；Review 当前 HTTP 模式仅取房源与已发布知识。不能把已有 SHOWING 枚举或 Fixture 带看样例视为真实带看来源接通。

### 目标：取消或终止后的递补（下图均待实现）

```mermaid
flowchart TD
    release[管理员确认主位取消或交易终止] --> queue{本周期有有效候补？}
    queue -->|无| free[释放主位，按当前房源资格处理新请求]
    queue -->|有| promote[第一有效候补自动取得唯一主位，无需审核递补资格]
    promote --> wait[记下本次递补成功时间和三天截止时间，再通知经办人]
    wait -->|三天内经纪人确认，无需重复申请| normal[进入正常签约流程，不能据此记作已签约]
    wait -->|超时仍未确认| expire[记为放弃，仅释放本次递补位]
    expire --> queue
```

### 验收示例（目标，不是运行结果）

| 给定／操作 | 应观察到的结果 |
| --- | --- |
| 同房源候补依次为甲、乙，另有一份草稿；周五 10:00 管理员确认主位取消或交易终止，甲于 10:01 实际递补成功但未读消息 | 只有甲取得递补位，无需管理员再审；截止为周一 10:01。甲在期限内确认即进入正常签约，无需再申请；旧超时任务不释放其主位。若甲到期仍未确认，则记录放弃、自动递乙，乙从自己的实际递补成功时间起另有三天。草稿始终不参与排位 |
| 签约审批通过时，同套房源有一场正在实际带看、一场尚未开始的预约，并有样板宣传草稿 | 停止新推荐和新带看；正在进行的可继续并补记；只取消未进行的对应预约并通知负责人。样板宣传营销草稿仍可使用，候补此时不封存 |
| 9 月签约三套共 900 万元，10 月管理员确认取消其中 200 万元的一套 | 回看 9 月为两套、700 万元；保留原签约及取消状态，10 月不再扣套数或金额。无独立佣金调整事实时，实收不变 |
| 一笔交易已上传过户材料，管理员尚未审核，另一笔已有对确切材料版本的通过决定 | 仅后一笔进入成功完成；提交人、材料版本、审核人及时间可追溯。证明材料不因办结而取得对外宣传权 |
| 营销选材指定包含交易成功且排除某个状态；读者点击“同区类似在售” | 只返回获准、脱敏的已成交案例；点击后另起受权推荐，不将咨询或预约挂回原房 |
| 方案甲与方案乙的已发布版本仅依赖同一图片发布授权，甲中另有独立图。该发布用权失效后经纪人离职并交接 | 按每份方案及修订列出受影响的图 UUID/版本，独立图不连带撤销。新发和重发立即被阻止；以原撤权时刻为准，三天未处置则平台内对受影响部分下架，外部仅通知核实。由获准接任经纪人处置，保留创建/发布人与实际处理人，不将已读、交接或本地下架当成外部已撤 |
| 同一卖方名下分别有仅签约、仅审过、成功前取消、完成依据待确认及已确认完成的交易 | 只有曾确认完成的那笔可作访谈依据；若该笔后来作废，仍可保留访谈为失败经验。不能用个人套数、审核通过或经纪人单方声明代替完成确认 |

## 主要现有表与字段

| 业务对象／现有表 | 主要真实字段 | 现状含义与证据 |
| --- | --- | --- |
| 人员档案 `customer_profile` | `id, profile_type, name, mobile, broker_id, owner_user_id, intention, preferred_area, preferred_layout, budget_min, budget_max` | 当前单值类型及当前需求；双角色、身份去重、需求时间链已有独立待实施方案。[实体](../../../customer-service/src/main/java/com/bkanent/customer/entity/CustomerEntity.java#L12) |
| 房源咨询 `customer_listing_inquiry` | `id, customer_id, listing_id, broker_id, owner_user_id, status, validation_state, checked_listing_version, checked_at` | 单条咨询关联一套内部房源；业务状态仅 OPEN/FOLLOWING/CLOSED，不等于带看或成交。[实体](../../../customer-service/src/main/java/com/bkanent/customer/entity/CustomerListingInquiryEntity.java#L12) |
| 跟进 `customer_follow_record` | `id, customer_id, broker_id, owner_user_id, follow_type, content, result_tag, next_follow_time, inquiry_id, created_at` | SHOWING/VISIT 可写自由文本，允许多条；无独立实际带看时间、逐套反馈及行程状态。[实体](../../../customer-service/src/main/java/com/bkanent/customer/entity/CustomerFollowRecordEntity.java#L11)、[写入](../../../customer-service/src/main/java/com/bkanent/customer/service/impl/CustomerManagementServiceImpl.java#L133) |
| 房源 `listing_info` | `id, broker_id, owner_user_id, owner_customer_id, status, asking_price_yuan, version` | 业主档案、负责经纪人与房源状态不同；SOLD 仍只是现有状态动作。[实体](../../../listing-master-service/src/main/java/com/bkanent/listing/entity/ListingEntity.java#L11) |
| 状态历史 `listing_status_record` | `id, listing_id, from_status, to_status, action, reason, operator_user_id, request_id, created_at` | 状态转换同事务追加历史和 RAG outbox；当前请求只有 status，未写成交方、金额、实际签约时间，reason 也未写入。[实现](../../../listing-master-service/src/main/java/com/bkanent/listing/service/impl/ListingManagementServiceImpl.java#L425) |
| 员工经营 `employee_kpi_stat` | `employee_id, employee_name, store_name, region_name, stat_month, sale_deals, rental_deals, closed_deals, viewing_count, performance_amount` | 现有汇总行，非成交与带看原始事实；门店按名称表示。[DDL](../../../sql/migrations/20261029_platform_operations_schema.sql#L4) |
| 工作量 `employee_daily_workload` | `employee_id, employee_name, store_name, region_name, stat_date, viewing_count, new_listings, new_customers, follow_up_count` | 日汇总；未检出从已完成带看产生统计的生产写入链。[DDL](../../../sql/migrations/20261029_platform_operations_schema.sql#L32) |
| 流转／门店快照 | `listing_turnover_stat.listing_id, stat_month, listing_to_viewing_days, viewing_to_deal_days, total_turnover_days`；`store_dashboard_snapshot.store_name, stat_date, active_listing_count, today_viewing_count, today_deal_count, today_performance_amount` | 既有只读分析源；成交总价、佣金和经营业绩不能混为一个金额。[DDL](../../../sql/migrations/20261029_platform_operations_schema.sql#L53) |
| 访谈案例／会话 | `interview_case.id, scene, case_status, respondent_role, store_name, listing_name, respondent_name, created_by_user_id`；`interview_session.id, case_id, mode, status, version, started_at, closed_at` | 提纲已覆盖业主、经纪人、店长；案例缺少可核验的门店、人员档案及房源 ID 关联，姓名不能用于自动归并。[案例](../../../interview-service/src/main/java/com/bkanent/interview/entity/InterviewCaseEntity.java#L10)、[提纲路由](../../../interview-service/src/main/java/com/bkanent/interview/engine/OutlineRouter.java#L33) |
| 访谈参与者／用途票据 | `interview_participant.session_id, user_id, relation, state, invited_by_user_id, confirmed_at, revision`；`interview_participant_ticket.session_id, user_id, purpose, ticket_hash, expires_at, revoked_at, revision` | 当前参与者和票据按已认证平台 user_id 匹配。业主档案受访主体需明确类型及认证绑定，不能将档案编号直接当平台用户编号。[参与关系](../../../interview-service/src/main/java/com/bkanent/interview/service/InterviewParticipantService.java#L26)、[票据](../../../interview-service/src/main/java/com/bkanent/interview/service/InterviewParticipantTicketService.java#L43) |
| 逐字稿 `interview_asset` | `id, session_id, case_id, source, content, raw_content, snapshot_hash, archive_grade, metadata_json, content_hash, content_revision, sanitization_revision, visibility, publication_revision, approved_by_user_id, published_at` | 脱敏正文与原文分开；公开来源需显式发布、合格等级和版本校验，AUTO/UPLOAD 不证明真实业务效果。[实体](../../../interview-service/src/main/java/com/bkanent/interview/entity/InterviewAssetEntity.java#L12)、[来源读取](../../../platform-operations-service/src/main/java/com/bkanent/knowledge/source/InterviewTranscriptSource.java#L13) |
| 知识及来源 | `knowledge_case.knowledge_id, scope_type, owner_actor_id, store_id, lifecycle_state, current_revision, published_revision`；`knowledge_revision.revision_no, content_hash, body_json, evidence_level, data_mode`；`knowledge_source_ref.asset_id, snapshot_hash, content_hash, content_revision, sanitization_revision, publication_revision` | 知识修订保存访谈证据绑定；已发布知识可供获准复盘复用，不等于复盘已直接读取访谈。[DDL](../../../sql/migrations/20261029_platform_operations_schema.sql#L213)、[生成](../../../platform-operations-service/src/main/java/com/bkanent/knowledge/service/KnowledgeGenerationService.java#L122) |
| 复盘事项／证据 | `store_review_matter.review_id, store_id, actor_id, dataset_id, data_mode, status, version, matter_json`；`store_review_evidence.source_system, source_id, revision, observed_at, event_time, source_status, evidence_json` | 有来源版本和观察时间结构；当前 HTTP 来源是房源＋已发布知识，需补带看、成交及访谈用途。[DDL](../../../sql/migrations/20261029_platform_operations_schema.sql#L96)、[实际取数](../../../platform-operations-service/src/main/java/com/bkanent/businessreview/domain/DomainParallelHttpReadAdapter.java#L82) |
| 计划／动作／回执 | `store_review_plan_revision.review_id, plan_version, diagnosis_revision, owner_actor_id, due_at, parameter_hash, plan_status, plan_json`；`store_review_action.action_id, plan_version, action_version, action_status, evidence_level, feedback_note, action_json`；`store_review_action_receipt.request_id, receipt_type, receipt_json` | 已有版本化计划、确认及人工反馈。`ReviewAction.actorId` 位于 action_json，确认时写确认操作者、反馈时写反馈操作者，并非独立受派执行人。[DDL](../../../sql/migrations/20261029_platform_operations_schema.sql#L142)、[动作写入](../../../platform-operations-service/src/main/java/com/bkanent/businessreview/persistence/JdbcReviewRepository.java#L179) |

## 对实际使用的主要缺口

1. **带看事实不完整**：自由文本跟进不足以表达行程、逐套房源、实际发生时间、多轮复看和反馈。跟进新增直接 save，缺请求去重，不能直接作为带看次数的可靠计数源。
2. **成交事实不完整**：`ON_SALE→SOLD` 没有正式合同签订事件、买方、签约时间及金额的稳定关联，没有唯一签约占用及作废回已登记路径。咨询 CLOSED、人工动作 DONE 和房源 SOLD 不能相互替代，更不能直接推定业绩收入。
3. **汇总没有来源闭环**：四类经营统计表已有读接口，当前活动生产源码未检出从带看／成交事实生成或重建统计的链路。迁移对应用只授予这四表 SELECT。无来源与真实零发生需分别表达。
4. **范围与投影未分层**：经营入口使用 `business.*.all`；尚无满足“本人明细／本门店明细／授权范围／同店排行摘要”的统一契约。KI-281、KI-282 已登记总量依赖 topN、按显示名称归并的问题。
5. **访谈关联与诊断用途待接通**：现有角色提纲可复用，但文本门店名、房源名、姓名不能证明业务关联。需区分受访者陈述、可核实事实及分析假设；遵守既有脱敏、来源撤回与 LR-116/117/167 边界。
6. **计划已有骨架但责任不齐**：计划修订和确认可复用，动作没有独立受派执行人。现有反馈仅允许 USER_REPORTED，不可将人工“完成”解释为带看、成交或改进有效的客观证明。[服务](../../../platform-operations-service/src/main/java/com/bkanent/businessreview/service/ReviewApplicationService.java#L118)
7. **真实来源仍有阻断**：KI-273 已记录复盘房源 HTTP 授权不匹配，取样未绑定 storeId 与事件窗口；新增事实接入必须同时修正，不能在跨门店混样上继续生成诊断。
8. **金额来源尚未区分**：现有 `performance_amount / today_performance_amount` 是通用汇总值，MySQL 和 Redis 排行都消费它；活动模块未检出实际到账事实模型及写入链。旧 bootstrap 的佣金、结算记录属于退役路径，不能作为当前实收来源。[排行实现](../../../platform-operations-service/src/main/java/com/bkanent/business/service/impl/BusinessAnalyticsServiceImpl.java#L242)

## 拟议对象，不是现有表

- 带看行程及逐套反馈、签约登记及其状态历史、唯一主位和候补顺位、实际递补和经纪人限期确认回执、签约审核决定、交易完成依据及管理员确认记录。签约月统计、审核通过时的房源选用限制和成功交易的访谈资格分别取各自事实；房源 SOLD 不能替代任何一项依据。取消／终止／作废以状态软删除，不物理删除原记录。具体表名、领域承载和最终字段由设计阶段确定。
- 经纪人发起的业主本人访谈及其已有业主档案受访主体、可信门店／相关房客源的明确引用及受权诊断投影；由门店负责人确认的改进计划、逐项独立负责人及期限、验收依据及后续观察。它们尚未落库或接通，不能从同名字段、任意摘要或 Memory 自动推断。
- 经纪人确认的逐套反馈修订；成交中的实际总价；另行关联成交的分侧佣金逐笔事实、管理员确认及汇总。费用默认规则和交易快照、买卖侧经纪人及门店归属、外部财务同笔核实契约均属于目标设计，尚未落库或接通，不能用挂牌价或旧通用业绩值填充实收。
