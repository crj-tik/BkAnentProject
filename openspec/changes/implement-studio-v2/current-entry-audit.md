# Studio V2：现行入口与未完成义务核对（2026-12-23）

基线：后端 `0b3fff1f21bcd4ac422e383aa4ec47ebd3b51fb2`，前端 `eff7bb75a2049f33f2919743f9813927cfcbe958`。源和既有范围按原基线核对；随后只新增 1.3 的隔离原生验收，未部署。现行状态见 [任务表](tasks.md)。工作区、成果和现行权限仍有有效义务，本变更继续保持活动；不将旧设计全部同步为主规范。

| 旧任务 | 现行能力与已见证据 | 剩余边界 |
| --- | --- | --- |
| 1.3 本人及动作 | `StudioIdentity` 复核当前 Bearer 和 `agent.workflow.read`，`StudioController` 在返回前校验身份，工作和回执按 owner。已开展[营销待办](../../../docs/acceptance/marketing-studio-domain-approvals.md)、[营销当前入口](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)及[门店复盘本人确认](../archive/2026-12-23-implement-store-business-review/evidence/7.3-owner-confirmation.md)的真实分域验证。目录发现和界面提示均不授权。 | [1.3 R2 原生](identity-acceptance.md#2026-12-23-r2-实际结果)已核真实本人工作、同店/跨店/无门店管理员拒绝、签名房源确切版本、当前目录角色/门店投影和真实登录吊销。角色权限撤回与领域审批继续由既有目标域证据承接；目录不授权，4.4 直写同等检查不随之关闭。 |
| 4.1 冻结动作参数及回执 | [4.1 R2](approval-binding-acceptance.md#r2-实际结果2026-12-23)从 Studio 实际工作入口进入既有 Supervisor 审批，核服务端冻结版本、原审批决定、真实调用参数及原回执；现行营销 V2、复盘等保留各自的域版本和批准合同。 | 不把只读 `studio_command` 当领域批准，不恢复退役动作。旧制品仅实证本人原有工作/流程查询且不改原事实；未验旧包写入、生产滚动升级或正式部署。 |
| 4.2 发布 | 当前工作台、对话复用现行 V2 面板；本人从真实已审领域稿提交申请，原部门具名有权人从工作台或对话的共用面板走同一发布方法，核原申请并显式确认。见下文及[推广 7.6](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)。 | 原通用 `publish-plan:*` 已在写事务前返回 `503 CAPABILITY_UNAVAILABLE`，旧外部账号/自动外发不是首版前置。不能将任意 Studio 编辑器修订号当作已审领域稿号，不能把现行面板验收写成旧通用命令已执行。 |
| 4.3 选定结算 | [现行退役规范](../../specs/contract-settlement-retirement/spec.md)不提供合同/结算 Agent 或业务路由，Studio capability 目录不包含两者。已勾 5.1 仅为原有成果的历史状态投影；不构成在线合同办理、独立条款证据或付款。 | 留作被替代的历史未完成项，不重建预览、批次、付款、旧角色或服务；不将退役改记为当初已交付。 |
| 4.4 保留直写入口 | 营销本人送审、独立发布确认和复盘的当前 REST 仍由目标域核身份、动作、资源及确切审批；[4.4 R1](direct-write-acceptance.md#r1-实际结果2026-12-23)补齐 canonical/alias 的签名暖冷冻结、真实撤审核/撤权、同键原回执及旧 publish-status 拒绝，复用实际 V2 原键和复盘双入口。旧推广兼容只验证 SIMULATED，不恢复旧 Agent RPC。 | 本条仅限当前保留的直达写范围；未对全部域开放写入，不替代 4.1 的工作动作/审批参数绑定或 5.x，也不代表部署。 |
| 5.2 访谈 | [原生双实例、统一历史迁移与浏览器分项证据](interview-receipt-acceptance.md)：真实签名本人授权场次、按用途领取内存票据；新话轮原编号恢复，撤销后不显示私人正文。3050 将确可核历史来源统一到新 GET 回执标准，不补造旧提交主体、摘要、受理时间或终态；旧号 POST 拒绝、暖冷原历史可读且零重执行。 | 用户确认旧系统未上线、不保留旧数据标准或旧 POST 回显；现行本人授权场次选择足以验收本版。Session 多 Work、Work 多类型化业务对象关联留后续统一设计，不造访谈专用绑定，不从裸号、模型文本、工号或永久凭据推定权限。无正式环境部署。 |
| 5.3 文件/媒体 | [首版隔离证据](protected-assets-acceptance.md)：真实本人 Listing 报告/PDF、营销私有 PNG 登记及确切字节、访谈 JSON 原资料元数据、安全 Studio 媒体历史均已完成隔离入口验证；Media 既有本人原批次使用签名 HTTP/H2 定向验证，不提供裸任务或对象 URL。R4 已实证只有实际来源事实漂移才拒绝旧比较报告与 PDF。 | 用户确认复用现行业务入口、不新增通用 Studio 附件或可信任意文件绑定。实存储和目标 Media 运行条件归 KI-239 独立部署门禁；不宣称 MinIO 或生产可用已验，不扩大权限或部署。 |
| 5.4 查询与能力描述 | [现行消费者实证](professional-pagination-acceptance.md)：本人工作、通用审批、营销待办、Listing 审核和门店复盘使用各自真实分页；复盘目录回到既有经营工作台，来源、未知与零值明确。 | 按用户确认保留独立数据源及工作、待决策端点；工作摘要不推断待办，未支持的合并筛选仍返回 400。后续一个 Session 承载多个 Work、同目标追加 Run、独立目标新 Work、待决策绑定运行节点是设计方向；现行只实现 Work 内多个 Run，不称跨 Work 已接通。部署及其他领域数据不随本项关闭。 |

## 4.2 可复核的现行发布合同

1. 用户本人经 Gateway 进入 `POST /agent/supervisor/marketing-draft-runs/{runId}/commands`，显式 `APPLY_PUBLICATION`，提交原会话/原请求编号、确切已审稿 `draft{contentId,revision,contentHash}`、授权渠道标签与明确内部 `targetRef`。后端锁定原批准、确切正文/素材/源和申请时有效授权；受理不是入队。
2. 原部门具名有权人经 `GET /marketing/publication/v2/applications/{applicationId}/queue-confirmation` 查看本件冻结版本、原部门、内部目标、核验时间与已有回执。GET 不写、不返回私稿正文或可代办凭据。本人显式 `PUT …/queue-confirmations/{commandId}`、`{"confirm":true}`，不复用作者权限。
3. [6.3 受理](../../../docs/acceptance/marketing-publication-application-v2.md)、[6.4 投递](../../../docs/acceptance/marketing-accepted-publication-queue-v2.md)与 [7.6 完整暖冷](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)独立证明：两个身份、拒绝和源漂移、失权/晚回执仍关联原键、同键不重复、一笔确证未发无物理消息、丢 ACK 未决不重发。推广 R8 实际三条 Broker 物理消息冷前后一致；默认关闭无写。ACK 仅代表站内入队，不等于真实站内展示或外发。
4. 现行前端工作台和对话共用 `MarketingPublicationV2Panel`；对话在当前工作营销成果下打开面板，用户选择/输入原已审运行，不能把面板所在任意 Studio 文本当成批准原件。归档验收中的前端构建和受控 Chromium 已测两入口复用、本人确认及原回执；真实 Gateway 服务授权由原生 API 证明，不称推广浏览器联机验收、目标 ACL 发布或正式部署。

4.2 按确认的现行 V2 面板和领域动作验收，不恢复旧命令、不新增 Agent 代办。工作画布选中的 Studio 修订不自动成为发布申请的已审领域稿；后续若要建立关联，需另行以同人同版的真实已审原件为据，不能静默代办。这里只关闭现行 4.2，不将隔离验收当作正式部署。

## 建议只推进一条可验主线

4.2 按确认的首版验收；4.3 独立保留退役历史。1.3 验了当前入口的真实身份授权，4.4 验了保留直达保护，4.1 已独立验收真实工作动作、冻结审批和原回执。5.3 已按确认的现行业务私有入口验收，5.4 已按独立查询和专业入口验收；5.2 按用户确认的新标准及现行本人场次入口完成；统一 Session/Work/业务对象关联留后续，不把设计方向当已实现。部署、跨服务受限委托、真实外部渠道及其他业务保持各自负责范围。
