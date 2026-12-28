# KI-296｜纯角色业务授权：隔离开发验收

基线：`BkAnentProject/dev-fix@bf4761b202e6330d1c704e27cc49de7c7dfb4995`。本轮仅调整原业务权限、在用入口和受管迁移，不部署、不改任何实际账号，也不变更五层组织模型。角色分配、上线前预检和回退边界见[已确认权限表](ki296-role-allocation.md)。

## 1. 角色、范围与真实入口

| 验收目标 | 已验证 | 证据/保留边界 |
|---|---|---|
| 登录不等于获业务权 | 技术登录态、自身身份、刷新、退出保留。授权签发/刷新只含当期显式角色；零角色、过期、禁用、撤回、旧工作和旧快照不继承原 26 码。| `AuthAuthorizationRpcServiceImplTest`、`AuthPermissionRpcServiceImplTest`、`AuthzOperationPolicyTest`、`AgentAuthorizationConsumerRefreshTest`。不取消进站验签、实际经纪身份和数据范围。 |
| 已批准的角色分配 | 运行受管迁移的实际业务 SQL（H2 方言仅转换变量、字符集、JSON 等），核对 BROKER 26、MANAGER 5、其余零自动增加；已有显式有效关系保留。第二次不重发版本/出箱，不撤销后来人工调整。发现未批准的休眠关联整单拒绝。 | `ExplicitBusinessRolesMigrationTest` 2/2；真实 MySQL 未执行。 |
| 客户档案、跟进、委托、收藏 | 当前签名 HTTP 经过真实鉴权过滤器、Controller 和同公司档案来源查询。非管理员仅有指定子业务全读可读其同公司资料；跨公司、持旁项全读或无角色均拒绝。本人跟进写还要有真实 BROKER 和对应负责人。 | `CustomerCapabilityBoundary33Test`、`CustomerProfileOriginalStoreHttpTest`。子资料返回组件受控替身，H2 验证原公司与真实角色表。无权限不发实际子资料查询。 |
| 房源引用他人正式业主 | 原房源命令权限＋`customer.read.all`＋当前同公司、未删且源修订匹配的正式 OWNER，可由非管理员引用；本人原规则保留。没有房源动作、缺少全读、证据缺失、类型/修订不符均不放行。不转经办、不代签。 | `ListingSubmissionOwnerVerifyProviderTest`（真实签名、Dubbo 编解码，受控存储）及原签约和预约用例；其余正式档案 H2 回归独立保留。 |
| 旧只读协议仅本人 | 用户确认保留旧兼容接口，但只验证本人源；明确负责人优先，存量空负责人按签名 BROKER 回退。即使明确的全客户读也不通过旧协议跨经办；被拒绝时不返回档案字段或其类型。新版正式命令与普通客户列表、签约原规则不变。 | 旧协议真实签名 `CustomerProfileVerifyRpcServiceImplTest` 15/15；新版 `ListingSubmissionOwnerVerifyProviderTest` 17/17、原 Listing 客户端 `CustomerProfileVerifyClientTest` 16/16；不恢复退役入口。 |
| Studio 发现与实际操作分离 | 签名 `GET /agent/studio/v1/capabilities` 无须本人工作读即可发现已注册服务；只显式映射实际授权的档案 READ、到期委托 READ_ENTRUST、房源 READ。Work 和成果各核本人所有权/各自权限，拒绝后不返回成果摘要。 | `AgentAuthorizationConsumerRefreshTest`、`StudioCapabilityServiceTest`。未发现/未授权从不宣告可操作；测试的发现表为受控输入，并非目标 Nacos 实测。 |
| 原工作、媒体、旧管理员 | 工作/成果分别授权；原人才能读取其媒体任务，零授权不能读取。正常对比、通知和访谈仍依其各自角色/来源，技术管理员标识本身不发码。 | 19 模块默认测试和 `MediaImageBatchRuntimeTest`；未打开已退役服务、匿名分享或外部渠道。 |

## 2. 复验口径与数目

Java 17、Maven 3.9.11，依赖缓存离线。已保存上一轮 19 个 reactor 模块、16 个有默认测试模块的精确源码树 `5dc38b25ffc25142544b11fd3eab8fef557cdea1` 及逐方法回执（3596 项、3544 通过、52 条件跳过、0 失败）。按最后用户确认的旧只读规则，仅修改 Customer 旧协议 Provider、对应测试和身份判断注释，其余产品源码及依赖配置逐 Git blob 完全相同。

对最终候选重新执行 8 reactor 模块（含 Customer、Listing 及共同依赖）全量离线默认回归，单次 `BUILD SUCCESS`；6 个有测试模块共 185 个类、1245 项（1239 通过、6 条件跳过、0 失败/错误）。旧只读 Provider 由 12 项变为 15 项，其余测试方法集合一致。恢复环境不支持 Mockito 动态 attach，使用其官方显式 JVM 测试代理及原回环绑定；不改运行环境安全策略。

整仓以原始逐方法回执和此次实际复验替换同名套件，未改动且不编译依赖 Customer 实现的 10 个模块保留先前证据，不虚构本轮全仓重跑。**524/524 个测试类，3599 项：通过 3547、条件跳过 52、失败 0、错误 0。** 条件跳过不计通过。整仓逐方法汇总 SHA-256：`174812d7c3f3a72619a1879065647fa722ba77e4e7a13b09aafb8fab5dd4b69f`。最终候选 OpenSpec strict **47/47**、受管 MySQL 静态清单及校验文件 SHA **354/354**。

上一轮初次并行运行的 Agent 测试 JVM 累积堆不足、营销本地 Dubbo 未显式绑定回环、五秒墙钟测试在重载时提前过期、媒体旧夹具缺少实际角色均已按原验证边界独立回归：独立 JVM 覆盖余下 9 个 Agent 测试类；指定原防护回环；仅将非时效断言的测试时钟固定，保留五秒期限及专门过期回归；为媒体正例夹具显式绑定实际角色并新增无权拒绝。复跑从不重复计数。各模块合并结果如下：

| 模块 | 测试类 | 通过 | 条件跳过 |
|---|---:|---:|---:|
| agent-service | 94 | 497 | 15 |
| auth-service | 32 | 322 | 0 |
| common | 56 | 233 | 1 |
| common-a2a | 26 | 202 | 1 |
| common-memory | 2 | 3 | 0 |
| common-skill | 10 | 54 | 0 |
| customer-service | 35 | 201 | 3 |
| gateway | 8 | 24 | 1 |
| interview-service | 25 | 137 | 0 |
| listing-master-service | 56 | 546 | 1 |
| marketing-content-service | 71 | 551 | 23 |
| media-worker-service | 7 | 35 | 0 |
| memory-service | 33 | 229 | 7 |
| notification-service | 9 | 44 | 0 |
| platform-operations-service | 32 | 77 | 0 |
| rag-service | 28 | 392 | 0 |

## 3. 上线边界

未连接生产、未访问真实用户或凭据、未启停数据库；未验证真实 MySQL/InnoDB 上迁移并发、部署切换、历史版本排空和回滚。应先以目标库导出核对真实角色、休眠授权及角色有效期，按权限表计划排空旧消费者，执行受管迁移、版本与出箱复核；未通过不得对外放量。真实跨服务网络、目标浏览器链路亦不由本次分层验证替代。

**用户确认的兼容边界**：当前 Listing 登记调用携带原命令的 `verifyFormalOwner`；挂牌、换绑分别走相应命令门。仍注册的旧通用 `verifyOwnerProfileContext` 仅带原运行/会话和只读请求，不能证明对应的房源命令；本轮已收紧成仅本人只读。仓内原未被调用的私有旧登记辅助函数保持原状，不恢复为现行调用链、不用旧回执替代正式业务证明。非管理员有显式全客户读、原房源操作权限并有同公司正式业主证据时仍可在新版命令引用；普通档案读取、签约资格和实际归属均不受旧兼容收紧影响。实际部署前还须核对所有外部旧兼容调用方及切换顺序。
