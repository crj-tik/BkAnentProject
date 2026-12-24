## Context

动机与范围见 proposal.md。本设计对应九份差量规范。原历史调查、迁移及验收事实保留。按用户后续确认的[纯角色正式方案](../../../../docs/acceptance/user-organization-role-authorization.md)收敛冲突的规范性规则；旧 RAG 差量规范同步不代表其代码、实际消费者、部署或目标权限迁移已经验证。

已核源码基线为 `dbc13db`：Auth 一般 principal 只有userId，权限判定混用精确码与前后缀；Gateway一次解析后Agent入口继续重复解析；Graph每节点、目录、工具和A2A输出存在真实Auth往返。Auth/Agent已有Redis依赖，但权限缓存、变更outbox和广播尚未接线；A2A beacon是Auth进程内Map。服务Ed25519密钥原语可以复用，LR-98要求协议标签隔离，独立RAG HMAC不能一起删除。

Interviewer已完整审阅51个main Java、4资源、10测试及3迁移；82项既有测试通过，不证明跨用户授权。实际存在：工号为模型/请求参数、统一场次票不绑定用户职责、开台工具携票入模/归档而终态sanitizer删票、题单更新未守全部状态、case/asset关联未查、MCP报告未复核L2/L3源、上传未真正脱敏。Memory已有owner/domain/agent/context、来源/grant和SERVICE精确交付边界；这些资源事实不能用Auth操作集合替代。

## Goals / Non-Goals

**Goals:**
- 单次可信入口获得完整有效操作集合，普通执行不重复调用Auth；Model重规划只核版本。
- 消费者可独立验证委托，不相信模型或普通身份头；新业务执行边界一次验证，内部复用。
- MySQL是授权真源、Auth是Redis权限唯一writer；内存引用共享用户版本而非每run复制Redis集合。
- 兼容窗口有界且可观测，授权/凭据失效与资源撤回分开；多会话、多实例和恢复保持原actor/执行事实。
- 首批Supervisor/Interviewer/Memory有真实反例和I/O次数验收，其余域通过准入清单逐项迁移。

**Non-Goals:**
- 不引入OPA/OpenFGA/Cedar，不建立通用组织/租户关系引擎，不凭空把工号、brokerId、employeeId视为Auth userId。
- 不改造全部登录token格式、refresh族或设备管理；现有access/refresh认证保留，撤销/停用事件接入版本发布。完整sid/jti生命周期另案。
- 不实现未落地签章、支付、外部发布、视频生成、共性提炼等业务；不退回匿名/无Memory路径。
- 不保证零延迟撤权、分布式副作用自动撤销或exactly-once；资源隐私删除仍沿原领域政策。
- 不修改本次规划之外的主规范或代码。实现阶段再同步LR/KI，不提前关闭问题。

## Decisions

### D1. 显式目录与纯角色组合

增加 `auth_permission(permission_code, domain, operation, active, version)`、`auth_role_permission(role_id, permission_code)`、`auth_user_role(user_id, role_id, valid_from, valid_until, active)`，沿用auth_role的active/assignable/deleted。所有用户的受限操作权限均为在效角色明确授予的有效权限去重并集。管理员身份仅由在效显式 PLATFORM_ADMIN 角色派生；历史 `business_admin` 字段仅作受控迁移和审计，不参与正常授权。普遍面向有效登录用户的基础能力不进入权限目录，仍要求可信身份上下文及适用的owner/状态校验。历史初始迁移曾保留 ADMIN/BROKER 映射，现行切换须逐项对账并显式配置实际角色授权；已生效纯角色策略是正式运行前置。不给未知角色或任意前后缀追加权限，不因新增目录项自动扩权。

权限目录只登记默认不向所有有效登录用户开放、必须显式授予的受限能力；不按接口、CRUD、Graph节点或subAgent拆码。管理API可以调整受限操作的角色组合和用户授予，不能创建未落地工具的任意可执行码。所有关联有审计。管理入口同时要求 Auth 派生的在效显式 PLATFORM_ADMIN 角色身份与入口精确管理权限。所有用户（含管理员）只使用显式获授的受限操作，实际资源范围仍由领域决定。Memory self-only不例外，服务调用ACL也不因业务管理员扩大。

逐项复核当前目录与调用点后，将26个普遍基础动作归入“签名身份+适用资源关系/状态检查”，不再作为权限授予：`agent.chat.use`、`agent.workflow.read`、`agent.workflow.artifact.read`、`listing.read/create/update.own`、`customer.read/create/update.own/follow.read.own/follow.write.own/favorite.read.own/favorite.write.own/match.own`、`compare.report.create/read.own`、`media.task.read.own`、`notification.message.read.own/mark-read.own`、`interview.initiate/read/respond/end`、`memory.read/write/search`。其余121个现有目录码均归为受限拦截点，保留精确码和显式授予。受限示例包括 `agent.governance.read/manage`、`agent.audit.read/manage`、受策略限制的 `agent.workflow.invoke.<domain>`、跨资源或敏感MCP能力、访谈协助/报告/资产发布与重评、Memory跨用户共享/删除/治理、Auth管理、签章、付费媒体生成及通知发送。新增业务码仍须记录限制理由、入口、owner关系和状态规则；`.own` 本身不决定是否免码。

Auth签名 `AuthorizationContext.allowedOperations` 携带当前有效受限权限和固定的26个基础动作标识，供下游将签名请求路由到正确业务动作；`AuthorizationSnapshot.permissions` 只携带受限权限。基础动作标识不代表角色授予，消费端仍须取得有效上下文，并检查actor、资源owner/参与关系、状态和适用业务映射。角色授权表中对应关系在目录迁移中清除，目录行停用保留以便审计。

替代方案：每SubAgent硬编码角色或沿当前前后缀规则更省迁移，但无法精确审计操作；通用策略引擎当前成本高于业务规则规模，因此不选。

### D2. MySQL授权版本与Redis不可变快照

新增每用户 `auth_user_authorization_state(user_id, permission_revision, credential_epoch, status)`；角色权限、角色停用和用户角色授予变化（含管理员角色授予/撤回）在同一短事务递增受影响用户revision。目录变更同样更新实际受影响用户，不以历史管理员标记扩权。初期用户规模按事务内批量更新实现，后期才拆全局策略epoch，避免现在引入多种版本组合。事务锁按userId排序；每次变更写 `auth_authorization_outbox(event_id, affected_users, revisions, reason, committed_at, status, attempts, lease_epoch)` 和审计。

Redis使用用户hash-tag：`authz:{userId}:head` 保存revision/credentialEpoch/status、permissionHash与独立签名的新鲜度证明；`authz:{userId}:snapshot:<revision>` 仅保存稳定去重权限、由在效显式管理员角色派生的 businessAdmin、catalogVersion、最早授予截止grantDeadline、contentHash与Auth签名，不含可滑动的签发时间或缓存TTL。Auth先写不可变snapshot，随后Lua条件更新head（revision只增，等版只允许相同permissionHash以及更晚的真实核验时刻），再通知。head和snapshot同用户slot；缺snapshot不能指向该revision。只有Auth写这些key和发布指定通知channel；消费者只允许精确namespace读和指定channel订阅，禁止写/TTL修改/PUBLISH/SPUBLISH及其他channel访问，使用独立Redis账号与受保护连接。

snapshot内容不因读取改变；Redis回收TTL属于缓存存储属性，过期同版可从MySQL重建完全相同内容/hash。新鲜度证明与请求context可以再次签发，但不能改变snapshot内容或延长已建立run的hard deadline。grantDeadline是最早有效授予变化点，过期授予既用MySQL定时处理发布失效事件，也靠有效期本地阻断。旧snapshot不作为新入口准入。角色批量变更、权限停用和access/logout/账号状态变更都在MySQL登记版本事件；logout第一版递增该用户credentialEpoch，使该用户所有已有运行上下文要求重新认证，同时仍仅按既有协议吊销提交的token。其他设备尚有效access/refresh可以重新认证建立新上下文：这不是“全设备退出”。同一logout请求以撤销token摘要幂等，不能反复增加epoch制造失效风暴。

选择用户级而非run级Redis集合：同用户N个run仅一份同版权限，Auth不枚举所有任务、不与业务进程共同修改权限集合；run只存版本引用/政策和执行事实。缓存缺失由Auth从MySQL重建，消费者不得回写旧内存补缓存。

### D3. 可信请求上下文与一期运行有效期

新增共享框架无关DTO：`AuthorizationSnapshot`、`AuthorizationContext`、`DelegationBinding`、`AuthorizationStatus`和固定错误码。snapshot为Auth签名不可变数据；context包含actorId、permissionRevision、credentialEpoch、permissionHash、认证expiresAt、audience、requestId/run/session绑定及policyDigest，绝不进入模型或业务metadata。Auth维护显式类型化的用户业务身份映射，首个类型为BROKER；映射同时进入snapshot/context签名和快照hash，映射变更在同一writer事务递增permissionRevision并写outbox。A2A/MCP沿现有签名context传播映射，接收域本地取用，不额外逐工具调用Auth。权限引用本身不是Bearer；对请求持有与调用服务的证明必须另外验证。

### D3a. Auth是用户到经纪人身份映射的唯一真源（用户已选择）

增加Auth管理的userId→brokerId显式映射表，一种身份类型同一时刻最多归属一个Auth用户；创建、替换、撤销必须经过独立管理权限、审计、单调permissionRevision和授权outbox。业务域只相信签名AuthorizationContext中的BROKER映射，不以相同数字、roleCode、request body或LLM参数推断。映射未配置、签名上下文已过期/变更或本地状态DIRTY时，经纪人私有范围拒绝；具有明确业务操作许可的用户可按领域核准范围管理业务数据；businessAdmin 仅代表在效管理员角色身份，不能代替业务范围许可、伪造broker身份或读取他人个人Memory。后续EMPLOYEE等身份类型需在对应领域核实后再登记，不由本决定自动推出。

一期默认：入口建立固定 `runHardDeadline=min(entryAuthenticatedAt+300秒, accessExpiresAt, grantDeadline)`，且快照没有授予截止时该项视为无穷。每次域context期限 `min(parentContextExpiresAt, runHardDeadline, 当前grantDeadline, verifiedAt+300秒)`；专用请求绑定证明期限 `min(now+60秒, contextExpiresAt)`。同run版本刷新或新鲜证明签发只更新版本和new-check时刻，不重置runHardDeadline；原有较早授权截止也不能因权限新增自动延长。自动刷新需仍有效的真实交互凭据或未到期父委托，不能从owner/run/旧版本号生成新凭据。停止/重启、run硬到期或原access到期后要求原用户新的认证续接，保留当前任务待续接事实，不盲重发。长访谈前端可用仍有效登录session在认证领取端刷新自己的参与票，不通过模型续票。

不改token格式：保持既有签名和parse/type/撤销检查，由新入口Auth RPC解析一次。后续内存快照不证明token永远有效；credentialEpoch通知和对账用于已接受运行的有界失效。Gateway不持用户权限写权。

### D4. 初始入口只调用一次Auth

Gateway清除客户端所有可信身份/授权头，通过 `resolveRequestAuthorization(accessToken, requestBinding)` 一次解析账号、角色和有效集合，签给确切下游受众。Supervisor本地验证Auth签名、audience、路径/方法及请求关联，再建立run；Agent filter和AgentPrincipalContext不再重复解析相同Bearer。Gateway对实际转发请求生成唯一入口requestId，计算有界原始body字节SHA-256，签名绑定actor、method、原路径、实际转发路径、规范化query、目标audience、bodyHash、授权版本与有效期；下游在JSON解析/执行前对接收原始字节和路径重新计算并比对。query按明确排序保留重复参数，禁止歧义编码/重复身份字段；路由rewrite在签名中显式保存原/目标路径，不以字符串猜测。空body使用固定empty hash；第一版不支持可变流式上传的授权路径，超出配置正文上限拒绝，不跳过绑定。MCP按实际序列化JSON-RPC method/id/params/tool arguments绑定，A2A沿实际SDK bodyHash，不只在RPC fixture核验；固定gateway marker不作认证。

直接访问业务服务的外部HTTP（无Gateway可信上下文）独立用真实凭据调用同一入口RPC；可信Gateway上下文则本地消费，不能重复算成新入口。公开路径按path+method精确列举；`POST /auth/refresh`由refresh验证自身，保留Studio现有明确豁免，不开放相似路径。请求上下文可只在内存保留到run结束，不把原token放进checkpoint。

### D5. 本地缓存、Model核版本、单飞刷新

各消费者通过common授权适配器共享有界cache：`(actorId, permissionRevision)` -> 不可变snapshot，单独保存credentialEpoch/最近权威核验时刻；每run引用snapshot与原政策，不把当前version写到模型。角色新授权可以扩大当前用户集合，但允许执行仍取原请求政策、技能/审批和域委托交集。

首次Model复用入口结果；仅业务Model重新规划读Redis head及权威新鲜度（一次MGET/pipeline，不下载snapshot）。同revision/credentialEpoch、有效期与新鲜度成立则本地继续；version变化/notification dirty时按已绑定的原run/session单飞调用Auth刷新签名context。同一用户的不同run不能共用刷新响应，因为每个响应绑定原context、run/session和本次requestId/nonce/body；跨session只可共享不可变snapshot与head读取。每SubAgent内部model也仅在它自己的重新规划阶段核版本，不在每工具回调重查。摘要/评分/一次性造句调用不是Supervisor规划边界，不为了它们重复取操作权限。

本地状态为VALID、DIRTY、EXPIRED、UNVERIFIED。通知到达立即标DIRTY；未完成刷新前不启动受保护新动作，刷新确认仍允许的再继续。每动作仅本地检查到期/dirty/许可，不请求Auth/Redis。模型误选未获准工具返回结构化拒绝；不能已claim副作用后才发现粗权限拒绝。

### D6. 通知、对账与30秒兼容窗的真实上限

Auth outbox dispatcher独占领取epoch，在事务外读最新MySQL revision/状态并发布，失败有限重试/告警，不用缓存旧事件正文覆盖最新版本。发布成功后Redis Pub/Sub通知 `{eventId,userId,newRevision,credentialEpoch,reason}`；通知不含权限、token或资源正文。所有运行消费者订阅同一权限版本channel，按本地是否缓存该用户过滤，不需Auth按每个beacon追踪消费者。每实例去重活跃用户、10秒一次批量核对Redis head；无活跃用户不查，重新入站总走Auth。

Pub/Sub只加速，不作为唯一可靠交付。Auth每5秒对活跃缓存head进行MySQL一致快照版本/outbox核验，签署独立 `FreshnessAttestation(userId, revision, credentialEpoch, status, permissionHash, checkedAt, notAfter, nonce, kid)`；checkedAt采用读取MySQL前的时刻，notAfter不超过checkedAt+30秒，不用计算完成/晚发布时刻制造新鲜度。核验发布前再次读MySQL当前版本，变更则丢弃旧证明；Redis Lua还需head revision/epoch/hash匹配且checkedAt不倒退。核验后立即发生提交仍可能有竞争，但证明截止仍从真实核验开始，窗口不延长。消费者本地验证Auth签名和字段，再结合MySQL/outbox滞后监控；GET head不更新证明。存在未发布变更时不为旧head签新证明。许可截止取min(contextExpiresAt, runHardDeadline, grantDeadline, FreshnessAttestation.notAfter)；网络/缓存/dispatcher失效超过期限则本地EXPIRED阻止新动作。这样不会因不断GET陈旧Redis而把兼容窗无限续长。

收到撤回的消费者不用完剩余30秒；立即DIRTY并阻止相关新动作/未输出私有正文。已运行外部副作用不自动回滚，保留实际状态。账号/角色操作权限撤销可兼容；Memory来源/共享grant、业务删除/参与关系变化在原领域边界即时核验，不等待Auth outbox。

替代方案：每工具读Redis更快看到变更但网络依赖多；完全只通知会漏失效；每Model重新下载权限徒增计算。版本核对+单飞刷新+批量对账契合现有Graph/异步多轮和容许短传播窗。

### D7. 域入口独立验证与请求完整性

新增版本化原生Dubbo授权RPC `validateDelegation(parentContext, binding, callerProof)`，供尚未迁移为本地验证的MCP/业务执行边界使用一次。**Agent-to-Agent A2A 采用请求级本地验证**：Supervisor入口取得并绑定Auth签名的`AuthorizationContext`与`AuthzFreshness`；Agent对每个实际JSON-RPC请求构造窄`DelegationBinding`（稳定CapabilityId/动作标识、若命中受限拦截点则带精确权限码、caller/audience、actor、run/task、requestId、精确bodyHash、policyDigest、nonce、期限），再用Agent服务Ed25519 key对父context与binding签署`CallerProof`。接收端在官方TaskStore/Queue前本地验证Auth的context/freshness签名、Agent caller proof、请求方法/ID/task/body/audience、动作分类、受限权限（仅受限时）、nonce与期限，不调用Auth；基础动作仍需验有效身份并由目标域核资源关系/状态。Agent只在已存在的Graph规划刷新边界发现DIRTY/过期时调用Auth refresh，之后新的子调用使用更新后的同run context。每个流事件只检查已建立的本地lease与输出/来源条件，不发Auth请求。binding仅包含可信配置确定的动作分类和必要权限码，不从正文userId/role/admin字段构造actor或权限。MCP/业务RPC完成独立迁移后采用同一分类与请求证明协议；不得因A2A方案放宽Memory/RAG owner、来源、grant、业务状态、审批或执行租约检查。

登录/login、refresh、me及UserManagement按真实账号认证和在效角色集合处理；管理员身份仅由在效显式 PLATFORM_ADMIN 角色派生，无角色合法账号可正常认证但不获受限权限，管理入口还要求精确管理权限。旧roleCode及历史标记仅供兼容展示或受控迁移，不决定新授权、也不继续只准ADMIN/BROKER。RAG版本化principal/scope新增permissionRevision/credentialEpoch/businessAdmin及明确操作集合与受权业务范围，保留独立HMAC但两侧同步DTO/算法域版本。businessAdmin 如保留为签名兼容字段，仅表示 Auth 派生的在效显式管理员角色身份，不代替角色显式权限。businessWideRead/activeOnly由领域依据明确业务操作许可和实际资源范围签发，RAG独立验证事实与空间操作交集；未获业务全读许可的获准用户默认仅ON_SALE，明确全读许可仍只适用未删除且符合实际范围的资源。legacy ADMIN/BROKER只作受控迁移。空间管理和旧REST仍须精确角色权限及原有管理入口条件，不按历史标记、任意角色名或普通user参数扩大；个人Memory仍self-only。此处不宣称完成实际 RAG 消费或部署。

现有A2A专用transport承载新上下文，wire v2并行迁移；guard仍在官方TaskStore/queue前做请求和owner/caller/context检查。send/stream/get/cancel/resubscribe 每个请求携带有效父 context 与新的请求证明，由接收端本地验签；请求 proof 绑定实际序列化 body，不能跨请求复用。Agent 不再为每次 A2A 派发向 Auth 签发 beacon，也不向子 Agent 发送用户 bearer；Auth 仅在入口授权和 Graph 规划刷新时调用。启用版本化模式时，接收端使用共享 SQL 状态原子消费 nonce、持久保存 taskId→actor/caller/A2A-context/run/session 所有权，并按task+nonce建立有界在途预留；get/cancel/resubscribe只核对已有的完整owner tuple，不能从taskId创建身份。预留期限不超过签名context/freshness硬截止，只有转发与原执行命令都结束后才能按原nonce条件释放；DB不可用或迁移缺失时新模式启动失败。线程、工具和 SSE 回调仍只使用进程内已验证 lease。官方 SDK TaskStore/QueueManager 当前仍为内存实现，因此服务重启后任务/队列可能返回not-found；owner记录不会重建执行上下文或让taskId恢复身份。授权材料不进入 A2A body、模型 metadata 或 checkpoint。能力操作从 Agent 可信 CapabilityId 映射取得，actor 始终取自 Auth 签名 context；结构化业务正文中的 userId/admin/role 声明不改变身份。

Memory独立外部RPC是执行边界，首次验证得到短期域context；后续同context本地验Auth证明与本请求Memory服务签名/nonce，然后做当前资源check。重复内部Memory调用不重新去Auth，不能移除Memory的源/permit/fence检查。其余RAG保持现有签名协议，通过适配消费新身份，未迁移链不开放弱fallback。

### D7a. 独立的同运行授权刷新接口（用户已确认）

新增原生Dubbo `refreshAuthorization(accessToken, originalContext, requestBinding, callerProof)`，RPC操作为 `REFRESH_AUTHORIZATION`。它不同于首次 `resolveRequestAuthorization` 和跨域 `validateDelegation`：只更新尚未硬到期运行的授权版本，不创建新run、不向其他audience转移身份、不延长期限。普通重规划同版仍只核Redis head；版本变化时才由持有有效真实用户凭据的服务调用本接口。受限子Agent没有用户凭据时不得凭parent或userId刷新，需将失效交回Supervisor；Supervisor刷新后为子调用取得新的受限委托，不扩大原执行或审批。

刷新请求hash使用独立类型标签，覆盖accessToken的digest、完整原已签context（含algorithm/kid/signature）与新的RequestBinding。新binding.callerService及audience均须等于originalContext.audience，runId/sessionId/policyDigest必须等于原值；requestId和nonce为本次刷新新值，method/path/query/bodyHash覆盖实际刷新请求而非复用旧请求签名。callerProof签给auth-service、声明REFRESH_AUTHORIZATION、覆盖该hash/本次requestId/nonce；Auth核服务公钥、独立操作ACL和audience准入。不能把RESOLVE或VALIDATE证明跨类型复用。

Auth先验证原context签名及真实actor/audience/期限，不要求原permissionRevision仍为最新，也不要求旧30秒freshness仍有效——否则无法修复收到版本通知后的DIRTY状态。但原context.expiresAt与runHardDeadline必须尚未到期；解析真实accessToken且actor一致，再读取当前MySQL授权、处理授予时间边界并核最新revision/status。旧credentialEpoch必须等于当前epoch：logout/密码或账号级失效不得靠原运行刷新跨越，需新外部认证续接；停用/删除用户直接拒绝。权限revision不能倒退，当前账号与操作仍须有效。

返回新的完整稳定snapshot与freshness，签名context范围严格取 `originalContext.allowedOperations ∩ currentSnapshot.permissions`；管理员身份变化不能扩该范围。`runHardDeadline`原值保留，`expiresAt=min(originalContext.expiresAt, originalContext.runHardDeadline, currentAccessExpiresAt, currentGrantDeadline, refreshedAt+300秒)`，更早的原截止不被新增权限或更长token延长。actor/run/session/audience/policyDigest保持原值，新context的requestId/requestHash/nonce关联本次刷新；freshness从真实权威读取起算不超过30秒。

签发前复核MySQL当前revision/epoch/status，竞争变更则返回409，不签已知陈旧结果；成功准入消费caller/key/nonce持久唯一记录，重复证明返回REPLAY_DETECTED。签发期间的通知竞争仍按原30秒有界失效语义处理。消费者 `AuthorizationSession.refresh` 继续验证三签、响应关联、单调版本、原身份、原范围及不延长期限，不因新增接口放宽本地守卫。没有剩余许可可返回有效空scope，后续受保护动作明确拒绝；原审批、已完成调用和未知副作用事实不变。

验收必须执行真实provider→签名response→AuthorizationSession.refresh闭环：T0建立300秒run，T0+10改变permissionRevision后刷新成功但hardDeadline仍T0+300；原子域委托拒旧版本且接受刷新后的受限版本。增加撤权/再授予不扩scope、错actor/audience/run/session/policy、伪造原签名、错操作proof、nonce重放、epoch变化、access/context硬到期、签发并发版本变化和依赖失败反例。该接口不自动标记4.2/4.5完成，须实现与测试后更新KI-169。

### D7b. 独立执行绑定接口（用户明确选择）

新增 `bindExecution(ingressResponse, executionBinding, callerProof)`，操作为 `BIND_EXECUTION`；保留独立refresh接口，不使用刷新把null run/session改成具体身份。Gateway入口仍签实际请求字节与用户权限、不预猜持久run/session。Supervisor本地验证入口三签和实际请求，解析缺省/重投/续接/审批的真实run与session，先核持久owner、输入/政策幂等、会话归属，再调用绑定；绑定成功后才能捕获执行lease、入异步队列、调用模型或发起工具。Auth不读取业务数据库，会话归属由受信Supervisor执行点负责，绑定RPC只核授权与服务证明。

`ExecutionBinding`包含callerService、actorId、runId、sessionId、operations、原入口requestHash、归一化业务executionHash、原policyDigest、本次requestId/nonce以及短请求期限。caller必须等于原context.audience且在独立BIND_EXECUTION ACL内；只允许原context.runId/sessionId均null的入口证明，已绑定context不能再次换run/session。绑定hash以独立类型覆盖完整入口三签响应和ExecutionBinding；证明签给Auth。Auth验证三签、原入口freshness、当前revision/credentialEpoch/status、scope子集及期限，再持久消费nonce与原入口绑定记录。记录以原入口requestHash唯一，保存actor/caller/run/session/executionHash/operationsHash/policyDigest/原hard期限的最小事实；同入口不同tuple返回409，合法同tuple带新nonce可幂等重取，但不延长原截止。

签发的context保留actor、audience、policyDigest、permissionHash/revision/epoch及原runHardDeadline，加入经Supervisor核查的run/session；scope只能收窄，expiresAt不超过原context、原hard期限和当前grant截止。response.requestId/requestHash/nonce关联本次绑定，与Gateway原请求binding分开。旧入口响应/原始请求验证事实保留在请求内，不被新执行上下文覆盖；消费者建立新的已验运行session并更新原专用Entry，原权限证明不原地改签。原入口到绑定最多一次新增Auth调用；该开销不扩成每节点调用，Model同版仍只核Redis版本。

新增增量MySQL绑定表，不能修改已应用250/260迁移；绑定记录既不是用户登录凭据，也不允许从checkpoint恢复。初始REST/A2A执行接线先覆盖chat、Supervisor sync/async tasks/workflows及已有run的显式续接；审批/取消等恢复入口只在核原关联后绑定，未完成路径保持拒绝并记录未验，不虚构上线。依赖故障失败关闭，原请求冲突在任何业务副作用之前返回，权限版本竞争须刷新或重新认证后再绑定，不以旧证明放行。

验收：入口Auth一次、执行绑定一次，实际Supervisor模型执行与lease捕获使用非null绑定；同actor缺省session重投沿原持久关联，显式跨session/变输入拒绝；跨actor、已绑定换run、错scope/nonce/body/epoch/过期拒绝；同步/异步线程清理与恢复不保存凭据，已完成工具不因绑定失败重发。Gateway和下游header预算及所有新模式配置仍按启用门禁管理。

### D8. MCP第一阶段只开放可验证服务

InterviewMcpTools当前6个普通@Tool无真实provider bean，先完成明确ToolCallbackProvider/官方注册及服务端受限委托入口。**MCP采用请求级签名上下文**：Supervisor从当前有效的已绑定run/session上下文取Auth签名context/freshness；可信配置先将server+tool分类为基础或受限能力，专用客户端transport为每个实际`tools/call`签发新的短期binding和Agent服务proof，绑定实际JSON-RPC method/id/body及稳定动作标识，受限能力再绑定已登记权限码，不让授权材料进入模型可见参数或日志。服务端在工具分发前本地验证Auth签名、Freshness、caller/audience、tool分类/受限权限、actor/run/body/nonce/期限并做有界一次性重放拦截；基础能力也不得缺少可信用户上下文及目标域owner/状态检查。同一调用内代码不逐步认证，权限只在Supervisor已有的规划刷新边界联系Auth，工具调用不新增Auth/Redis往返。缺context、分类、签名、服务能力声明或本地验证配置时拒绝用户委托调用。外部MCP不支持该协议时，Supervisor只允许可信清单显式标记为无私有数据的能力，且不向其发送用户身份；绝不从userId业务参数推断actor。MCP admin连接管理权限与用户工具操作/业务资源权限分开。

不新增任意HTTP授权回调URL；权限RPC用受管注册中心，版本广播用Redis。涉及新增服务端URL请求时只允许http/https、请求前校验精确host并拒绝localhost、环回、私有和保留地址，同时防重定向和DNS换址；不扩大已有RAG受管网络策略，本次新增HTTP调用不借已有私网例外。内部MCP验收优先原生适配/服务器入口，不新增绕过地址策略的客户端。

### D9. Supervisor资源与执行边界修正

统一chat、sync/async、continuation/approval、SSE、audit、query的持久session owner核查。run幂等注册以actor+session+requestId定位并比较规范化输入/policy hash，重复不同正文/会话返回409。已完成/unknown工具保持原call关联；当前结果读取仍做资源/来源核验，不因先前成功绕过。业务诊断全读须独立管理permission、实际业务范围及原有入口条件并审计，不允许ordinary audit无筛选查全局，不把诊断权扩至Memory私有正文。

将目录能力->授权策略改为可信配置中的稳定CapabilityId分类：A2A按agentId，MCP按server+tool，本地工具按tool；限制明确时再映射到Auth已登记精确权限码。基础能力须显式标记为仅需已绑定身份上下文，并由目标域检查owner/状态；受限能力须具备权限码映射及有效签名授权。不得从首domain、Agent Card声明、模型参数、server.read或chat.use推导分类或权限。缺少分类的能力隐藏，直接调用也拒绝；管理员身份不生成通配操作。动态目录每轮按当前发现结果、本地身份上下文和受限权限集合生成。Graph仅在已有run重新进入业务Model时读一次签名head；同版更新本地freshness后复用会话，版本变化时对原run/session签名refresh并在其后刷新目录，节点/工具/子Agent不逐个请求Auth。审批原call/args hash、run租约/cancel、预算/副作用账本仍实时守卫，新增transition同步KI-2回归。

### D10. 访谈主体关系与操作矩阵

在case/session增加可信created_by_user_id；新增 `interview_participant(session_id,user_id,relation,confirmed_at,revision,state)`，relation仅CREATE/RESPOND资源关系，不是Auth角色。现行 `interview.initiate` 为基础动作，不需单独角色授予；普遍开放的创建及本人参与操作由已认证actor、参与关系和状态控制，未来改变发起资格须另行产品决定。受访绑定通过已认证用户接受邀请确认（邀请引用非认证票，不替代登录）。创建人录入工号只能作为业务metadata，服务端映射需可靠身份来源；没有员工目录时用平台userId明确选择+受访接受，不靠姓名猜测。第一版不支持匿名受访者。

| 动作 | 操作条件 | 资源条件 | 业务条件 |
|---|---|---|---|
| 发起 | 现行基础 `interview.initiate` 不需单独角色授予 | actor成为created_by | 要素校验，不代建他人owner |
| 本人列表/详情/结果/回执 | 基础参与读取无需权限码；跨参与者业务全读须角色明确授予 `interview.read.all` | CREATE或RESPOND；明确业务全读只读范围，不由管理员身份授予 | 未删；结果确属于该session |
| 提交回答 | 现行基础 `interview.respond` 不需单独角色授予 | 已确认RESPOND；创建人自访时明确自受访 | IN_PROGRESS，原幂等键 |
| 题目创建/确认、启动 | 现行基础动作按身份、关系及状态校验 | 已确认CREATE，不由业务全读或管理员身份扩写 | DRAFT/QUESTIONS_CONFIRMED；禁止运行后写题单 |
| 协助加问/下一题/收束 | 现行明确受限 `interview.assist` 及状态校验 | 已确认CREATE，不由业务全读或管理员身份扩写 | IN_PROGRESS；不设导演用户 |
| 主动结束 | 现行基础 `interview.end` 按身份、关系及状态校验 | 已确认CREATE，不由业务全读或管理员身份扩写 | 入原运行结束指令，不从工具冒用RUNTIME |
| 报告生成 | 现行明确受限 `interview.report.generate` | 已确认CREATE，不由业务全读或管理员身份扩写 | case/asset/session同源且源可用 |
| 上传/发布/重评级 | 现行各自受限 `interview.asset.submit` / `interview.asset.publish` / `interview.asset.regrade` | 对应case的已确认CREATE关系，不由业务全读或管理员身份扩写 | 脱敏、metadata、grade及发布审查 |

权限通过不跳状态。`transition`先验组件actor和目标合法性再返回已目标状态的幂等值，不能让重复调用绕过；工具内部mode更新/重签与start分开。题目服务在任何写前核状态及关系，批次原子校验，非法questionIds不能先反确认再报错。协助指令保存actor/permission revision/来源场次并在消费前核当前关系，关闭行为保持纯运行管线。

### D11. 票据从模型结果迁至认证前端领取

A2A open/start工具只返回sessionId/caseId/entryPath/status/claimPath，不返回ticket；REST开台同样返回安全领取路径。新增 `POST /interviews/{id}/credentials`，消费Gateway可信context和参与关系，创建256-bit随机不透明票。存 `ticket_hash,user_id,session_id,purpose,expires_at,revoked_at,revision`；票有效期默认15分钟且具体请求仍要求有效登录上下文，不把业务票变成跨用户授权。创建/受访各有purpose（MANAGE/RESPOND/READ），同用户可有多条，按原用途重新领取不影响其他人的票；主动撤销只允许当前实际本场CREATE发起人且核现行 `interview.initiate`，只针对本场指定票。受访目标离开页面只中止本地请求并丢弃内存票，可在仍获授权时返回，既不撤票也不增加持久退出终态；持票者/受访者及管理员、全读身份不自动获撤票能力（管理员也不得跨场次操作）。原15分钟内有效期及系统到期检查不变。

GET monitor/replies和POST turns等用专用x-ticket头+可信context核user/purpose；长期SSE用可带请求头的fetch流，不把票放query。GET stream删除query-ticket后有明确兼容期公告：旧query票拒绝，不redirect转发。撤销票在本域立即核查，Auth失效按统一版本处理；密钥更换不被当作自动票撤销。票原文领取响应标Cache-Control:no-store，并禁止应用访问日志记录授权header/body。导航引用不是票，不能仅凭引用取票。

不扩大泛化输出sanitizer放行ticket；在工具响应入模/Memory前移除真实凭据，从来源解决冲突。按用户确认的首版，现行对话访谈复用本人工作台的领域方法及相同权属/状态/角色授权；基础访谈能力仅显式登记到已有普遍基础操作，不自动启用或增加角色授予。仅访谈 Agent 在有效 lease 下使用固定处理阶段，不发送逐片模型正文；完成时交付经现有策略处理的完整终态文本与非凭据业务引用。其他 Agent、失效和撤回规则保持不变。构造实际ReactAgent调用测试捕获工具后模型消息/归档/progress/终态/前端领取，证明无票但正式领取成功。存量归档若有票字段按受权清理清单撤销相关票并清除可恢复副本，不能读取或回显值作审计；仅记录计数/状态。

### D12. 私有和公开资产分轨，报告有来源授权

新增asset `visibility=PRIVATE|PUBLISHED`、publication revision、approved_by、脱敏投影/内容hash；默认PRIVATE。评级L2/L3是质量条件非发布许可，显式asset.publish+来源范围核查后才公开。本人参与者及经明确授予业务读取权限并符合领域范围的用户访问私有业务资料，raw话轮仅受权域内保留；个人Memory存副本仍owner-only，不能使用访谈业务读取范围反查私有Memory。

报告提交验证case存在、asset同case、session关联与允许的源状态，记录真实source contentHash/revision/publication policy。`inputSnapshotHash`包含这些源事实和报告模板版本，不仅ID。worker只按已接受任务来源执行，模型之前再核源可用与脱敏，提交报告及最终公开读取重新核source/visibility。MySQL短事务获取lease epoch，事务外模型调用，最终CAS和报告唯一键以当前epoch/源版本提交，迟到失败也不能把新任务写成RETRYABLE。用户离线不自动取消已接受任务，但撤回/删除/来源变更阻止继续用正文及公开发布。

上传实际调用Sanitizer，不用`String sanitized=content`；缺脱敏字段不回退raw入模型，旧未知数据隔离待治理。用户明确公开只读MCP保留。仅公共投影的报告/asset列表、详情、搜索与公开结果复用要求PUBLISHED、L2/L3和有效源；本人参与者/经明确许可且符合领域范围的用户的私有业务详情与获准私有报告生成不要求PUBLISHED，但仍查各自操作、资源、关联、脱敏及源状态。公开只读无需个人委托，但仍要求清单登记的调用服务/接口和当前公开政策；上传/报告生成等写操作必须用户上下文，不因“无私有数据”免除调用服务认证。上传仍只新增，报告生成是受权后台任务，不解释成纯读取。重评级核真实metadata和证据，不固定true升公开等级。外部原文、派生结果与Memory授权共享各有政策，不自动授予跨owner Memory grant。

### D13. 操作迁移清单与停用门禁

首批仅在共享链/Supervisor/Interview/Memory正反验收后启用。其余域文件级清单记录：listing读/写状态范围；customer用户-经纪人/客户关系；business员工/门店报表；contract附件/办理/签署；settlement计算/确认/分账不等支付；compare迁移旧拒绝RPC及shareCode结果范围；media task/material owner；notification本人消息读取/发送recipient授权；marketing内容owner/编辑/发布。无法证明关系或真实能力则操作关闭，不因登记Memory caller自动开放（KI-151）。前缀所有调用与真实工具schema一并迁移，未知/未实现保持明确不可用。

### D14. 验收与兼容

测试分四级：纯权限计算/版本原子性；真实MySQL+Redis并发与故障；真实Graph/ReactAgent/MCP本地fixture；开发栈真实transport与用户反例。统计I/O次数而非猜测延迟：正常Gateway->Supervisor入口Auth一次；同版重规划只版本读取；稳定已绑定run内多次 A2A send/stream/control 与 SSE 事件本地验证，不新增 Auth 调用；权限刷新只出现在 Graph 规划边界。尚未迁移的 MCP/Memory/RAG 新域入口按其既定边界计数，不能套用 A2A 例外或删除资源查询来凑零。跨实例、重启和持久 owner 另按任务6.2验证。

权限格式/错误HTTP状态、票领取、旧公开范围和角色映射都公告。版本v1/v2并存只用于明确已审查消费者，不允许验签失败后退v1或把缺桥认匿名。无有效新协议配置先启动失败/能力关闭；回滚成组保持新资源拒绝规则，不能回到已知审计越权或票据入模实现。Studio当前未就绪浏览器验收标未测，API/fixture不冒充UI完成。

## Risks / Trade-offs

- [撤权短传播窗] → 第一版允许最多30秒，只适用于账号/操作权限；notification dirty/硬到期立即停止新动作，资源撤回不放宽，记录change提交/发布/消费者观察时间而不记录正文。
- [MySQL与Redis非原子] → 同事务outbox、snapshot先写/head CAS、权威新鲜度不能只由GET续期；Auth首次入口从真源核版本，dispatcher滞后超过窗口不续旧head。
- [角色影响用户很多] → 当前规模用有界事务和批量锁；大规模全局epoch优化另案，不把异步用户版本更新期伪称立即一致。
- [Redis或Auth不可用] → 已知有效上下文仅剩余窗口可用，新入口/已知撤回/到期拒绝；单飞、批量对账、有界队列/缓存，不通用自动重试鉴权。
- [服务过度委托或请求篡改] → 协议域Ed25519、caller-operation ACL、父子范围交集、nonce/bodyHash绑定，消费者不能写权限Redis。
- [权限刷新改变执行计划] → 原actor、请求政策、审批call/args和账本不变；新许可只供后续模型决定，不自动执行业务或重发旧副作用。
- [存量工号未映射/已公开内容] → 数据保留、未知归属隔离、管理员审计补映射；不自动按姓名授权，不宣称撤回能收回已交付外部内容。
- [凭据生命周期影响长访谈] → 前端在仍有效登录下独立刷新参与票；run硬到期保留待续接事实，需要原用户重认证，不以延长snapshot TTL绕过。
- [其他域未落地] → 分操作准入和明确阻塞，不把统一权限建设扩成业务功能实现。

## Migration Plan

1. 盘点权限调用、三样本所有入口、当前注册服务与测试，冻结有效角色/能力映射；记录LR/KI现状，不读或输出运行秘密。
2. 只增量创建权限关联、版本/outbox、访谈主体/credential/publication/source/lease迁移；校验fresh/upgrade/repeat，保留旧用户、业务表、checkpoint与归档。
3. 发布Auth新RPC/Redis快照与ACL、dispatcher/通知/对账；影子比对旧正常操作与新显式权限，不实际扩大服务或资源访问。
4. 同组迁移Gateway/common/Agent/A2A/Memory，真实测试新入口和原任务恢复；先封审计/governance/chat旁路，禁止弱协议fallback。未迁移caller按清单停用。
5. 迁移Interviewer工号映射、参与确认、领取票、题单状态守卫、报告私有/公开投影和worker CAS；无可信归属隔离。前端契约公告和API/浏览器分别验收。
6. 按domain矩阵逐操作迁移，尤其notification/media不得使用旧“未登记caller所以安全”假设；真实能力尚未就绪则保持禁用。
7. 故障/撤权/期限/多实例/重启矩阵及全量Maven验证，严格OpenSpec校验，同步LR-33/40/41/63新语义及KI实际修复状态；每次实现验证后的中文提交推对应分支。
8. 回滚先停止新请求并排空有副作用调用、保留outbox/版本/permit和原任务事实；只能成组回退到同等资源拒绝边界的兼容制品，不删数据/卷/密钥、不恢复旧票/公开授权。基础Memory始终接入。

## Open Questions

- 生产环境准确用户/权限数量、Pub/Sub/对账批次上限和内存字节预算需测定；初版协议、30秒兼容上限、10秒对账、300秒context已确定，调参不得扩大安全窗口。
- Studio正式浏览器实例可用时间与员工目录连接器实现可后续确定；初版使用平台用户选择和受访接受，未映射工号隔离，不阻塞本方案资源关系定义。
