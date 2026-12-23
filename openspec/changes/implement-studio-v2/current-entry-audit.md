# Studio V2：现行入口与未完成义务核对（2026-12-23）

基线：后端 `0b3fff1f21bcd4ac422e383aa4ec47ebd3b51fb2`，前端 `eff7bb75a2049f33f2919743f9813927cfcbe958`。源和既有范围按原基线核对；随后只新增 1.3 的隔离原生验收，未部署。现行状态见 [任务表](tasks.md)。工作区、成果和现行权限仍有有效义务，本变更继续保持活动；不将旧设计全部同步为主规范。

| 旧任务 | 现行能力与已见证据 | 剩余边界 |
| --- | --- | --- |
| 1.3 本人及动作 | `StudioIdentity` 复核当前 Bearer 和 `agent.workflow.read`，`StudioController` 在返回前校验身份，工作和回执按 owner。已开展[营销待办](../../../docs/acceptance/marketing-studio-domain-approvals.md)、[营销当前入口](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)及[门店复盘本人确认](../archive/2026-12-23-implement-store-business-review/evidence/7.3-owner-confirmation.md)的真实分域验证。目录发现和界面提示均不授权。 | [1.3 R2 原生](identity-acceptance.md#2026-12-23-r2-实际结果)已核真实本人工作、同店/跨店/无门店管理员拒绝、签名房源确切版本、当前目录角色/门店投影和真实登录吊销。角色权限撤回与领域审批继续由既有目标域证据承接；目录不授权，4.4 直写同等检查不随之关闭。 |
| 4.1 冻结动作参数及回执 | `StudioCommandService` 现存候选加载与只读比较保存请求摘要、根工作和原编号；现行 Supervisor hash 实际工具参数并核 `pendingApproval.subjectVersion`。营销 V2、复盘等正向链已独立绑定域源、原人和当前版本。 | 不把只读 `studio_command` 当领域批准。只对确定保留的受控写入口核动作实际入参/摘要、原审批版本、原回执及旧版拒绝；不要为退役动作建立第二套计划或审批。 |
| 4.2 发布 | 当前工作台、对话复用现行 V2 面板；本人从真实已审领域稿提交申请，原部门具名有权人从工作台或对话的共用面板走同一发布方法，核原申请并显式确认。见下文及[推广 7.6](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)。 | 原通用 `publish-plan:*` 已在写事务前返回 `503 CAPABILITY_UNAVAILABLE`，旧外部账号/自动外发不是首版前置。不能将任意 Studio 编辑器修订号当作已审领域稿号，不能把现行面板验收写成旧通用命令已执行。 |
| 4.3 选定结算 | [现行退役规范](../../specs/contract-settlement-retirement/spec.md)不提供合同/结算 Agent 或业务路由，Studio capability 目录不包含两者。已勾 5.1 仅为原有成果的历史状态投影；不构成在线合同办理、独立条款证据或付款。 | 留作被替代的历史未完成项，不重建预览、批次、付款、旧角色或服务；不将退役改记为当初已交付。 |
| 4.4 保留直写入口 | 营销本人送审、独立发布确认和复盘的当前 REST 仍由目标域核身份、动作、资源及确切审批；[4.4 R1](direct-write-acceptance.md#r1-实际结果2026-12-23)补齐 canonical/alias 的签名暖冷冻结、真实撤审核/撤权、同键原回执及旧 publish-status 拒绝，复用实际 V2 原键和复盘双入口。旧推广兼容只验证 SIMULATED，不恢复旧 Agent RPC。 | 本条仅限当前保留的直达写范围；未对全部域开放写入，不替代 4.1 的工作动作/审批参数绑定或 5.x，也不代表部署。 |
| 5.2 访谈 | [现行凭据契约](../../../docs/interview-credential-client-contract.md)由登录本人重新领取短期、按场次和用途限定的凭据；只在请求头持有，不写 URL、模型、持久前端状态。确切会话和原请求号的已完成话轮可只读回收；WAIT、处理中、失败未完整耐久化。 | 未见 Studio 与原访谈场次的可信关联入口，也未见完整跨进程/冷启话轮回执。先确认实际关联真源，不用工号、人名、裸场次号、模型文本或永久票推定；按 KI-12 和既有浏览器领取/验收义务承接，不自行改凭据规则。 |
| 5.3 文件/媒体 | 现有授权的营销确切图版、私有 PNG、访谈资产、Listing 本人比较 PDF 等由各域按资源复核。Gateway 当前只放行 Media 已绑定的批次子路由 `/media/tasks/batches/**`，不是通用文件注册、上传、下载或 Media Worker 全暴露。 | Studio 未提供通用受保护文件登记/上传、内容读取或完整媒体任务投影。先固定真实工作流需要的文件类型、owner/引用真源、允许动作和 provider；不以公开桶、任意 URL、放开内部 Media 或历史不安全链接补。 |
| 5.4 查询与能力描述 | 当前工作仅本人关键字/游标，按更新时间与 ID 确定排序；`status` 或 `needsDecision` 明确 400。实际领域待办另有精确入口；Studio 能力卡中发现不代表授权/依赖健康，复盘对已签门店和精确权限才投影直接动作。 | 核对真的被页面消费的专业能力/受权分页及元数据；保留 `NOT_CONFIGURED`、未上线和不同数据模式。不要以单个工作列表筛选宣称完整 5.4；如须合并任务、审批、目录权限或改变旧筛选语义，应先明确产品范围。 |

## 4.2 可复核的现行发布合同

1. 用户本人经 Gateway 进入 `POST /agent/supervisor/marketing-draft-runs/{runId}/commands`，显式 `APPLY_PUBLICATION`，提交原会话/原请求编号、确切已审稿 `draft{contentId,revision,contentHash}`、授权渠道标签与明确内部 `targetRef`。后端锁定原批准、确切正文/素材/源和申请时有效授权；受理不是入队。
2. 原部门具名有权人经 `GET /marketing/publication/v2/applications/{applicationId}/queue-confirmation` 查看本件冻结版本、原部门、内部目标、核验时间与已有回执。GET 不写、不返回私稿正文或可代办凭据。本人显式 `PUT …/queue-confirmations/{commandId}`、`{"confirm":true}`，不复用作者权限。
3. [6.3 受理](../../../docs/acceptance/marketing-publication-application-v2.md)、[6.4 投递](../../../docs/acceptance/marketing-accepted-publication-queue-v2.md)与 [7.6 完整暖冷](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)独立证明：两个身份、拒绝和源漂移、失权/晚回执仍关联原键、同键不重复、一笔确证未发无物理消息、丢 ACK 未决不重发。推广 R8 实际三条 Broker 物理消息冷前后一致；默认关闭无写。ACK 仅代表站内入队，不等于真实站内展示或外发。
4. 现行前端工作台和对话共用 `MarketingPublicationV2Panel`；对话在当前工作营销成果下打开面板，用户选择/输入原已审运行，不能把面板所在任意 Studio 文本当成批准原件。归档验收中的前端构建和受控 Chromium 已测两入口复用、本人确认及原回执；真实 Gateway 服务授权由原生 API 证明，不称推广浏览器联机验收、目标 ACL 发布或正式部署。

4.2 按确认的现行 V2 面板和领域动作验收，不恢复旧命令、不新增 Agent 代办。工作画布选中的 Studio 修订不自动成为发布申请的已审领域稿；后续若要建立关联，需另行以同人同版的真实已审原件为据，不能静默代办。这里只关闭现行 4.2，不将隔离验收当作正式部署。

## 建议只推进一条可验主线

4.2 按当前确认的首版验收；独立保留 4.3 退役边界。1.3 已用真实 Gateway/Auth 收口当前公开入口的授权表，复用已有营销和复盘域结果。4.4 已按此矩阵补齐保留直达保护并真实暖冷对账，未联带勾选 4.1 或其他项。之后逐项处理 4.1 剩余活跃动作、5.4 有实际页面消费者的分页和状态，再处理 5.2 的耐久话轮、5.3 的确定私有文件场景。部署、跨服务受限委托、真实外部渠道及其他业务保持各自负责范围。
