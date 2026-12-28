# KI-296｜角色权限分配表（2026-12-28 已确认）
后端依据：`dev-fix@bf4761b`。用于决定“哪些角色需要原先登录即得的业务能力”。本表只查项目代码/受管种子，并未读取线上数据库，也不代表任何真实账号已获权。角色与业务身份、实际资源范围和审批准入仍分开。登录、刷新、退出和读取自身身份不在这 26 码之内，保留技术入口。

## 1. 哪些角色实际可由代码证明
受管 MySQL 初始化创建四个不同角色；名称相近的 ADMIN 与 PLATFORM_ADMIN 不能合并或互相推断。客户档案不是员工登录角色。以下“建议”仅指本轮 26 码增量；其他已明确的角色授权均保持原状，不重算、不替换整组。

|受管角色|现行种子/实际含义|本轮批准配置|不能据此获得|
|---|---|---|---|
|BROKER 经纪人|有明确种子；旧迁移曾明确授予部分本人码，450 后移除。仍需真实 BROKER 绑定|恢复下表“原种子”的 21 码，作为显式角色配置。另已批准本人对比、本人媒体任务及本人通知共 5 码；这 5 码是**新增业务分配**，并非还原旧授权。本次已批准这五项。|无 `.all`、自审、管理、其他经纪人客户或其他楼盘历史|
|MANAGER 门店经理|有角色种子；未发现受管 SQL 明确绑定此 26 码。管理职责/门店范围不自动变成经纪业务能力|经理纯管理按已批准的范围只选 01/02/03、18/19（工作、本人通知）；兼任经纪业务应另行明确授予所需经纪权限，或显式绑定 BROKER 角色及真实业务身份，不从岗位自动推导|不自动看全客户、代办经纪人业务或审批|
|ADMIN 历史“系统管理员”|有角色种子，与平台管理角色不同；登录名/旧管理员标志不证明任何当前操作授权|不因角色名恢复这 26 码；若实际兼任工作台业务，逐码批准。保留原有效权限|不能自动获得 PLATFORM_ADMIN 身份、经纪人、审核或任何 `.all`|
|PLATFORM_ADMIN 平台管理员|受管740仅准备保留角色，当时给已激活且排除这26码的目录授予，不给所有将来新码；不能按普通岗位任意分配|同上：26 项默认全部不加，仅对明确职责单独配置；原授权管理双门禁与受限角色分配政策不变|不能仅凭 admin 标志跨来源读写，也不取代独立审核|

**专项与环境自定义角色**：以下是现有业务职责/真实权限点，并非全都由通用数据库种子预建成独立 role_code。生产可自定义角色或一人多角色；用有权只读导出核实后逐项映射，不替真实用户起名或授予。临时 QA 角色仅测试。

|专项职责|已有独立权限示例（不同于本轮 26 码）|本轮建议|
|---|---|---|
|房源真实性审核|`listing.application.review`＋本公司已启用的专项队列|仅工作台/本人消息按需，不授客户/经纪/签约/过户|
|签约审核|`listing.signing.review.read/approve`、`listing.signing.return`、`listing.signing.cancel` 按动作分别授权|同上，不以一个审批权限推导整组|
|过户审核|`listing.transfer.evidence.review.read`、`listing.transfer.complete`、`listing.transfer.evidence.return`、`listing.transfer.terminate`|同上；业务按已核实公司、队列、独立审核约束|
|交接办结、权限复核、其他职能审核及营销岗位|保留各专项已有的独立配置、原部门与利益隔离，不猜尚未从目标库导出的角色码|如使用对话和站内消息，建议仅 01/02/03、18/19；不从审核岗位授经纪人身份或私人资料|
|自定义/QA/未知角色|仓库无法列出目标库中通过 API 创建的任意角色及有效授权|不自动改；列清后人工确认；零权限占位继续零权限|

## 2. 26 个权限码逐项核对
“原种子”指 20261023/26 曾明确给 BROKER、随后 450 统一删除；不证明现在数据库应当拥有，也不是对其他角色的建议。“已批新增”是本次由用户确认、改为显式角色配置的 5 项。任何显式授权仍需业务能力实际启用。
|编号|代码|业务入口（可检索实现）|附加边界|BROKER 建议依据|
|---|---|---|---|---|
|01|`agent.chat.use`|对话入口/发起指令：`AgentController`|当前账号；不是所有工具的通行证|原种子|
|02|`agent.workflow.read`|读取本人工作/工作流：`StudioIdentity / AgentPermissionService`|仅本人工作、不得当作执行新动作|原种子|
|03|`agent.workflow.artifact.read`|读取本人工作成果：`AgentPermissionService`|核工作 owner 与成果范围，不代替源域权限|原种子|
|04|`listing.read`|房源读取：`ListingManagementServiceImpl / ListingBuyerMatchSource`|现行房源状态、可信主体及数据范围|原种子|
|05|`listing.create`|新建正式房源：`ListingManagementServiceImpl`|实际经纪身份、核验业主及完整地址|原种子|
|06|`listing.update.own`|维护本人房源：`ListingManagementServiceImpl`|本人经办、现有状态及版本|原种子|
|07|`customer.read`|本人客户档案查询：`CustomerManagementServiceImpl / CustomerPersonRoleProjectionService`|选买方/业主来源、本人或经核实的存量身份；非全量|原种子|
|08|`customer.create`|客户/业主建档：`CustomerPersonRegistrationService`|建档需实际经纪身份，不隐含档案回读和认证|原种子|
|09|`customer.update.own`|本人客户编辑/正式需求提交：`CustomerManagementServiceImpl / CustomerDemandClosureService`|本人及真实角色/版本；不隐含身份核实|原种子|
|10|`customer.follow.read.own`|本人客户跟进读取：`CustomerManagementServiceImpl`|按跟进权限读取，档案读不推导|原种子|
|11|`customer.follow.write.own`|本人客户跟进写入：`CustomerManagementServiceImpl`|另核 BROKER 与当前负责人，不隐含读|原种子|
|12|`customer.favorite.read.own`|本人收藏读取：`CustomerManagementServiceImpl`|仅本人客户收藏，不是房源读|原种子|
|13|`customer.favorite.write.own`|本人收藏写入：`CustomerManagementServiceImpl`|本人范围；不隐含全量、跟进或房源读|原种子|
|14|`customer.match.own`|本人客户匹配：`CustomerMatchingWorkflowHandler / ListingBuyerMatchSource`|买方、真实关系和独立房源读；不返回其他业务资料|原种子|
|15|`compare.report.create`|创建本人房源对比：`ListingComparisonService / ListingMcpTools`|逐个验证原房源读权；非独立 Compare 服务|已批新增|
|16|`compare.report.read.own`|读取本人对比报告：`ListingComparisonService / ListingComparisonReportVerifyRpcServiceImpl`|原报告 owner＋每套源房源的当前权限；无匿名公开|已批新增|
|17|`media.task.read.own`|读取本人媒体任务：`MediaGenerationTaskServiceImpl`|按 owner 读任务；不授素材使用权或下载|已批新增|
|18|`notification.message.read.own`|读取本人站内通知：`NotificationManagementServiceImpl`|只读接收人为本人的通知|已批新增|
|19|`notification.message.mark-read.own`|标记本人通知已读：`NotificationManagementServiceImpl`|只改本人通知的已读状态|已批新增|
|20|`interview.initiate`|发起访谈：`InterviewAuthorizationService`|发起与参与身份分开，不能跨场次撤票|原种子|
|21|`interview.read`|读取访谈：`InterviewAuthorizationService`|限授权场次/参与关系|原种子|
|22|`interview.respond`|回复访谈：`InterviewController / InterviewAuthorizationService`|实际目标/参与资格；不等于撤票|原种子|
|23|`interview.end`|结束访谈：`InterviewAuthorizationService`|现场原流程核准；不是访谈目标离开或撤票|原种子|
|24|`memory.read`|读取本人工作记忆：`Memory 既有读入口/签名操作`|拥有角色也不能读取他人私人记忆|原种子|
|25|`memory.write`|写入本人工作记忆：`Memory 既有写入口/签名操作`|本人来源及会话限制，不授跨业务写入|原种子|
|26|`memory.search`|检索本人记忆：`MemoryRagSecurity / 签名检索`|仅有权记忆来源，不接入/改造 RAG|原种子|

## 3. 本轮不新增的既有权限（受管初始种子）

BROKER 非本轮的显式 SQL 种子条目：`agent.rag.listing.query`、`agent.rag.memory.search`、`agent.rag.read`、`agent.rag.search`、`agent.vector-store.read`、`agent.workflow.invoke.interview`、`agent.workflow.invoke.memory`、`customer.delete.own`、`customer.entrust.read.own`、`customer.entrust.write.own`、`customer.inquiry.read.own`、`customer.inquiry.write.own`、`customer.viewing.read.own`、`customer.viewing.write.own`、`interview.asset.submit`、`interview.assist`、`interview.report.generate`、`listing.assets.bind.own`、`listing.delete.own`、`listing.ocr.own`、`listing.status.update.own`、`listing.verify.own`、`marketing.assets.bind.own`、`marketing.campaign.effects.read`、`marketing.campaign.prepare`、`marketing.campaign.read`、`marketing.content.create.own`、`marketing.content.read.own`、`marketing.content.variant.create.own`、`memory.constraint.read`、`memory.delete`、`memory.revoke`、`memory.share`。以生效目录和当前绑定为准；旧条目不是开放未上线业务的依据。MANAGER / ADMIN 未在上述受管绑定迁移找到显式清单，不代表运行库一定无权。PLATFORM_ADMIN 的实际清单取决于执行 740 时的目录，不能当成今天目录全部；业务角色管理 API 后续变更同样不在 Git 中。

已退役独立 Compare/Promotion 服务和匿名分享不恢复；`compare.report.share.public` 不在 26 码内。跟进、委托、收藏的三个 `.read.all` 是本轮纠正额外管理员门槛的已有独立权限，并非新授予项目；不将 `customer.read.all` 复制到这三项。查看临期委托走专属 `customer.entrust.expiring.read`，不由普通委托读推导。

## 4. 可核验目标库的只读核对（未执行）
通过有权管理端 `GET /auth/authorization/roles`、`GET /auth/authorization/catalog` 核对，或由有权人员在指定库执行以下只读导出（不涉及账号、证件、手机号和密钥）。同时列出禁用、已删角色和失活授权，不能把历史关联当作当前有效权。
```sql
SELECT r.role_code, r.role_name, r.role_type, r.active AS role_active, r.deleted,
       r.assignable, rp.permission_code, p.active AS permission_active
FROM bk_auth.auth_role r
LEFT JOIN bk_auth.auth_role_permission rp ON rp.role_id=r.id
LEFT JOIN bk_auth.auth_permission p ON p.permission_code=rp.permission_code
ORDER BY r.role_code, rp.permission_code;
```
上线先比对真实角色清单、批准后的差额、旧版本快照/撤权，再受管地执行；不改历史迁移450或其校验，不根据岗位名称回填，不在本报告执行写操作。回滚保留审计事实，不重新开启“所有登录者自动获权”。

批准结果：BROKER 26 项；MANAGER 只增 01/02/03/18/19；ADMIN、PLATFORM_ADMIN 和动态角色增量均为零。既有明确授权不撤销，未批准的休眠关联先人工复核，不因迁移复活。


跨经办房源引用要求原房源动作、显式 `customer.read.all` 和同一公司可核实的正式 OWNER 来源；不调整经办人，也不授予签约当事人资格。 用户进一步确认旧只读档案核验仅本人；需要跨经办引用的业务走新版命令，不借旧协议取得业务资格。

## 切换与回退（上线前，不在受控回归执行）

1. 导出目标库当前角色/权限目录、动态角色关联、账号角色期限及授权修订；保存变更前快照。先核同名角色及目录映射，特别核对非批准角色是否有休眠关联。脚本遇到歧义不写数据，迁移后置检查会阻断。
2. 升级期间停止接纳新业务请求并排空旧实例及在途授权，先运行受管迁移，再启动所有严格校验版本（含网关、Auth 和各消费者）。不得让旧消费者继续接受历史登录基线；核准角色增量、版本和出箱通知后再开放流量。在真实 MySQL 下验并发、事务/恢复、快照过期及同公司资源边界。
3. 保留此前显式授权、后续人工调权和审计。若验证异常，保持流量关闭，按目标库备份/审批记录核对，仅逆转本次新增的角色关联并递增授权版本；不要恢复登录即得、重放历史迁移或批量回滚到已退役的授权标准。若不能区分迁移与人工变更，先保持停流并复核。
