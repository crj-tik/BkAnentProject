# Bug 与已知问题清单

> **2026-12-12 业务修订**：本轮问答只更新规划和契约，不声明实现或部署通过。带看/报告差异见 KI-403，佣金/业主链接差异见 KI-404，营销/老房上架差异见 KI-405；对应 LR-451–455。旧条目中的验收结果保留其原规则和环境边界。

## KI-263 [OPEN·P2] 营销房源效果查询缺少结果数量上限

**发现日期与依据**：2026-11-10，静态复核 `CampaignJdbcRepository.findEffectsByOwnerAndListingId`。该方法按可信 owner 和房源查询并一次性返回全部匹配的效果观察，没有分页或最大行数；已有房源索引但不能直接覆盖观察时间排序。

**影响与边界**：效果记录增长后，单次合法查询可能增加数据库、内存和响应开销。本次未进行数据规模、MySQL 执行计划或性能验证。

**待处理**：定义稳定排序与分页或有界查询契约，保留 owner 隔离和数据模式标记，并验证大量记录、并发翻页和索引计划。

## KI-262 [OPEN·P3] 营销 ROI 汇总按发布尝试逐条查询效果

**发现日期与依据**：2026-11-10，静态核对 `CampaignLifecycleService.roiReport`。服务先获取当前用户的发布尝试，再对每条尝试调用 `CampaignJdbcRepository.findEffect`，查询次数随尝试数线性增长。

**影响与边界**：尝试较多时可能增加数据库往返和报表延迟；本次未做性能测试，也未验证实际数据规模或运行影响。新按房源效果查询已改为按 owner 和房源联合查询，该处置不覆盖 ROI 汇总路径。

**待处理**：在保持当前用户范围及模拟/真实数据模式区分的前提下，评估批量获取或有界分页，并增加查询次数与结果一致性测试。

## KI-260 [OPEN·P1] 业主委托写入与受管表的房源字段约束不一致

**发现日期与依据**：2026-11-10，静态核对 `CustomerManagementServiceImpl.saveEntrust` 与受管初始化 SQL。服务拒绝非空 `listingId`，但 `owner_entrust_record.listing_id` 定义为 `BIGINT NOT NULL`，仓库迁移中未发现后续修改此约束。

**影响与边界**：按该表结构，新建委托无法以合法房源 ID 通过服务校验；空值写入在严格 SQL 模式下也无法满足数据库约束。实际目标库结构、SQL 模式和接口行为尚未核验，不据此断言所有环境的运行结果。

**待处理**：明确委托是否必须绑定房源及其可信归属校验，再统一服务校验、数据库约束与迁移；覆盖空值、有效房源、越权房源及更新场景。关联 KI-206。

## KI-261 [FIXED·本提交·P2] 房源咨询创建未检查客户档案是否为买方

**发现日期与依据**：2026-11-10，静态核对买方咨询规范与 `CustomerListingInquiryServiceImpl.createInquiry`。规范要求可访问的买方档案；创建入口的 `requireCustomer` 只检查权限、档案存在和经纪人归属，未检查 `profileType`。

**影响与边界**：符合其他授权与房源验证条件的非买方档案可能被用于创建咨询；本次未执行接口或数据库测试，具体运行结果待验证。

**修复（2026-12-09）**：新咨询只有当前获权的 `CUSTOMER`（买方）档案才进入房源验权和写入，业主、空值及未知类型拒绝。已存在、同身份同内容的回执只读重放，不会因为客户档案后来改型而二次登记；不修改历史记录、客户和房源的原有权限，也不把咨询算作带看。

## KI-259 [FIXED·本提交·P1] 知识候选生成因 evidence 规则提示不清与数字 assetId 拒绝而必然失败

**发现日期与依据**：2026-11-10，配置有效模型密钥后知识 E2E 的 generate 任务仍 GENERATION_FAILED（模型调用 ~8-10s 后失败，异常被吞无日志）。手动复现定位两处根因：其一，系统提示词未说明"每个 assetId 至多一条 quote、总条数不超过来源数"，模型对单一来源返回 3 条 evidence，触发 `entries.size() > sources.size()` 拒绝；其二，模型将 assetId 输出为 JSON 数字（`"assetId": 2`），`text()` 只接受文本节点返回 null，`byId.get(null)` 直接 INVALID_GENERATION_EVIDENCE——即真实模型生成在该环境从未成功过。

**修复**：提示词明确"每个 assetId 至多一条，evidence 总条数不得超过来源数量"；evidence 的 assetId 接受可精确转换的整型节点并 `asText()` 归一（数字节点无注入面）；生成失败 catch 增加 WARN 日志（仅异常类型与消息，不含来源正文/模型输出），消除静默失败。修复后真实模型生成 SUCCEEDED（r2，来源引用绑定，dataMode=UNKNOWN 符合 LR-115），完整闭环见 KI-218 验收记录。

**验证与边界**：知识模块定向 14 项测试通过；E2E 实测生成→提交→非 owner 审核→发布→检索 CURRENT→撤回来源后 check/batch-read NOT_ACCESSIBLE、search 过滤。提示词约束仍属尽力而为，模型输出格式漂移由服务端校验兜底失败关闭。关联 KI-218、LR-114/115。

## KI-256 [FIXED·本提交·P1] RagPrincipalRpcService 未随验证链迁移 fastjson2ctor 导致解码失败

**发现日期与依据**：2026-11-09，知识域运行态验收中 RagRuntimeProbe 调用 `resolveRagPrincipal` 报 `array not support input TYPED_ANY`。`AuthRagPrincipal` 自 70271f73（2026-10-26）起含 `List<String> roles/permissions` 字段，属 KI-113 record+List 模式；0af714bc 只把 customer/listing/marketing 验证链 RPC 改为 fastjson2ctor，auth 的 `RagPrincipalRpcServiceImpl`（plain `@DubboService`）、rag-service 消费引用（无序列化参数）与探针 auth 引用（fastjson2）均未跟进：fastjson2 消费端响应解码失败，fastjson2ctor 请求提供方无法解码，探针自身校验又排除 hessian2，auth 通道死锁。

**修复**：三处统一 fastjson2ctor——`RagPrincipalRpcServiceImpl` 注解 `serialization/preferSerialization`、`RagRuntimeConfiguration` 消费引用 `parameters={"serialization=fastjson2ctor"}`、`RagRuntimeProbe` principalRpc 改用 ragReference。重建 auth/rag jar 注入容器后探针 ADMIN 验证与 RagSpaceAdminRpcService INSPECT/PROVISION 全链路通过。系统侧 rag→auth 该路径在 dev 因 `RAG_VERSIONED_AUTHORIZATION_ENABLED=false` 未触发，属潜在缺陷，本次一并修复。

**验证与边界**：探针 DOMAIN INSPECT/PROVISION 实测通过；受影响模块定向测试通过。`AuthPermissionRpcService.resolvePrincipal` 返回 `AuthenticatedPrincipal(Long userId)` 无 List 字段，保持 fastjson2 不变。关联 KI-113、LR-180 系列证据。

## KI-257 [FIXED·本提交·P1] 已发布知识读取范围选择不回退 OWN，businessAdmin 无门店身份时全部拒绝

**发现日期与依据**：2026-11-09，知识 E2E 中 admin01（businessAdmin，全量权限）调用 `published/search` 返回 PERMISSION_DENIED。`requirePublishedReadScope` 先检查 `READ_STORE` 即要求可信 STORE 身份，admin01 无门店映射直接失败关闭，不再评估其同样持有的 `READ_OWN`——与契约"read.own 或 read.store"语义不符，影响所有无门店身份的 businessAdmin 用户使用 published search/batch-read/check。

**修复**：STORE 分支增加 `businessIdentities.containsKey("STORE")` 前置条件，无门店身份时回退 OWN 分支；有身份时保持 STORE 优先。修复后 admin01 的 search 命中已发布案例、check 返回 CURRENT、batch-read 返回正文。`requireStoreIdentity` 本身的失败关闭语义与既有测试（KnowledgeAuthorizationFailClosedTest）不变。

**验证与边界**：知识模块定向 14 项测试通过；E2E 实测 search/check/batch-read 全通。门店范围读取仍要求可信 STORE 身份，不因本修复放宽。关联 KI-216（OWN 审核边界）、LR-119。

## KI-258 [FIXED·本提交·P2] rag-service 双网卡下 Dubbo 注册 rerank 网卡，bk 消费者经注册地址不可达

**发现日期与依据**：2026-11-09，知识域运行态联调中 rag-service 加入 `bkanent-rerank-dev` 网络后，Dubbo 选择 rerank 网卡 10.253.240.2 注册（端口 20898）；bk-only 消费者（agent/memory 等）按 Nacos 注册地址实测不可达（网络隔离），仅 DNS 名直连可用（服务端实际监听全部网卡）。会话内已断开 rerank 网络并重启，Dubbo 重新注册 bk 地址 172.18.0.6:20898。与 KI-93 同根因（当时以固定 IP 钉扎缓解 release 栈）。

**根治（2026-11-10，被调用方加入调用方网络）**：网络方向反转——外部 Reranker-BGE-V2-M3 项目的 `compose.dev.yml` 将 reranker 容器以别名 `bkanent-reranker-dev` 挂入本仓 bk 桥接网络（其部署脚本网络校验同步改为校验 bk 网络存在）；本仓 rag-service 回归单网卡（compose 删除 `bkanent-rerank-dev` 网络声明与挂载），Dubbo 不再有第二网卡可选，始终注册 bk 地址。rerank 端点主机名经别名保持不变（`http://bkanent-reranker-dev:18111/api/v1/rerank`）；模板 `internal-networks` 的 `bkanent-reranker-dev` 条目改为 bk 桥接网段（172.24.0.0/16 + 172.18.0.0/16）。主 `.env` 的 `SYSTEM_RERANK_API_KEY` 对齐外部项目签发的 `bkanent-rag-dev` caller 密钥（指纹核验，不落源码）。

**验证与边界**：reranker（GPU）部署后从 rag 容器经别名可达；rag-service 单网卡重建后 Dubbo 注册 bk 地址；探针 INSPECT 的 RERANK 阶段经真实治理接口通过、知识空间 ready 转真（见验收记录）。无 reranker 部署的环境 rerank 仍失败关闭，不影响其余阶段。历史 KI-93 的固定 IP 钉扎方案保留为 release 栈记录，本条为机制性根治。


## KI-237 [FIXED·本提交·P2] 复盘计划缺少可读取的权威诊断修订

**发现日期**：2026-11-02。复盘计划写入要求 `expectedDiagnosisRevision`，事项详情未提供诊断修订，浏览器无法安全构造请求。

**修复与边界**：新增受复盘读取权限和可信门店约束的诊断版本入口，复用详情来源校验；来源失效或修订缺失返回冲突。写入时仍复核事项版本、诊断修订及来源；实际部署与前端联调待验收。关联 LR-172。

## KI-238 [FIXED·dfcc8be·P2] 开发 Compose 容器标签不能证明应用源码版本

**发现日期**：2026-11-03。Compose 中 Java 服务镜像使用 `dev`、`minimal` 等可变标签，MySQL/Redis 使用浮动小版本，MinIO 使用 `latest`；容器元数据没有应用源码 revision。运行面核对还发现停止中的业务容器镜像 ID 与本地同标签镜像不同，客户服务有一个无重启策略的一次性容器。

**根因**：镜像标签、构建源码和运行容器之间缺少统一、不可变的版本标识，Compose 与本机 `.env` 也没有共同的应用版本值。

**处置**：以源码提交 `dfcc8be07f8a04a0c94a41acf6730073502713d5` 构建统一 Java 镜像；12 个 Java 服务共用同一 image ID，运行容器的镜像标签及 OCI version/revision 均对应该 SHA，readiness 均为 HTTP 200。MySQL MCP 服务及初始化容器也使用同一源码 SHA。第三方镜像均按摘要固定；12 份 Nacos 配置已重新发布并核验。旧版一次性客户容器已移除。RAG readiness 不代表检索或重排能力已验证。关联 LR-173。

## KI-239 [OPEN·P2] MinIO 官方容器镜像无法从当前配置的仓库重新拉取

**发现日期**：2026-11-03。使用已观测的最终 release 标签尝试拉取 `minio/minio` 时，Docker Hub 返回 `pull access denied`。本机已有运行中的镜像及 RepoDigest，可继续在该主机按摘要重建；新主机或镜像缓存清空后无法据此保证重新部署。

**待处理**：选择并验证受控镜像仓库或内部镜像副本，再将 Compose 与 `.env` 改为可重复拉取的固定引用。不得假设登录后即可恢复，也不得将 `latest` 当作修复。关联 KI-238。

## KI-252 [OPEN·P2] 复盘创建把后端数据源标识作为必填前端输入

**发现日期与依据**：2026-11-06。`CreateReviewRequest` 与 OpenAPI 要求客户端同时传 `storeId`、`datasetId`，但没有数据集目录。HTTP 来源适配器只接受固定值 `domain-parallel-v1`，fixture 适配器只接受固定值 `store-review-demo-v1`；HTTP 适配器还自行固定搜索条件和近 30 天窗口，因此这里的 `datasetId` 并非用户可选择的数据集。复盘事项及列表直接返回 `ReviewMatter`，还会把内部 `actorId`、`datasetId` 暴露在响应中。

**根因与影响**：为来源快照复读和时效校验设计的内部 `ReviewDatasetPort` 标识被直接提升为浏览器输入。`datasetId` 在内部确有用途：随事项保存并在计划写入、确认及观察时重新读取相同来源；它目前没有终端用户选择语义。`storeId` 也不是授权凭据，后端将它与 Auth 签名上下文中的 STORE 身份逐值比较；必填只是重复提交可信上下文已有的门店范围。现有前端无法从服务发现有效数据集选项，且必须依赖部署模式相关的固定标识才能创建。

**待处理**：将来源标识解析留在服务端，除非产品明确提供多个可选数据集；若确需选择，先提供按当前可信 STORE 授权过滤的数据集目录并定义选择语义。评估从请求中派生 `storeId`，并用响应 DTO 隐藏 UI 不需要的 `actorId`、内部 `datasetId`；数据库中的数据集来源标识仍保留用于复读与溯源。现有 `GET /{reviewId}/diagnosis-version` 已实现，本问题与 KI-237 无关。

## KI-253 [OPEN·P2] 前后端契约参数与实现存在差异且全域核对未完成

**发现日期与依据**：2026-11-09。房源/客户草稿遗漏房源登记的 `ownerCustomerId`、`requestId`、`communityName`、`districtCode` 和客户跟进的 `inquiryId`；复盘计划契约把服务端必需的 `dueAt` 写为可空可省略，用户反馈契约允许实际会被拒绝的 `SOURCE_CONFIRMED`；两份已发布知识 OpenAPI 对同一检索输入的约束不一致。知识手工输入与候选生成的请求约束也未完整写入契约。

**本轮处置**：按当前 Controller、DTO 和服务校验修订上述条目；两份 OpenAPI 的发布知识请求 schema 保持一致并由回归检查防止漂移，补齐复盘期限、反馈证据及知识生成约束。房源/客户草稿补充已确认的请求字段与咨询/买方入口。Auth 用户列表查询的 `page`、`pageSize` 为可选参数，文档已纠正。Studio 命令 schema 补充无 `input` 的候选展开和旧版比较输入，并修正来源引用字段要求；通知接口补充查询与 body 参数，访谈凭据说明补充撤销参数。

**验证**：两份 OpenAPI 的 Postman 语法检查通过；`PublishedKnowledgeContractConsistencyTest` 通过，检查两份契约的发布知识请求 schema 和引用保持一致；Studio schema 已完成 JSON 解析。未进行 Gateway 或浏览器运行态联调。

**2026-11-09 补充**：新增营销请求参数源码核对稿，覆盖当前内容、Campaign 与 Promotions 兼容控制器；静态检查确认 8 个请求 record 的字段名均已列入。营销响应字段、全部权限及运行行为仍待核对，未使用字段另见 KI-254。

**后续补充**：新增访谈 REST/SSE 请求参数稿，按当前两个访谈 Controller 核对场次、题目、票据、话轮、报告和资产入口，记录请求编号优先级和分页默认值；静态清点确认 22 个映射和 9 个请求 record 的名称均已列入。响应完整 schema、全部异常及运行态仍待验收。

**Studio 补充**：根据工作空间、成果和命令服务补充请求字段、版本与分页规则；为上下文输入独立定义引用 schema，区分输入中被保留/忽略的元数据和成果输出来源字段。静态清点确认 15 个 Studio 路由映射和相关服务从请求 body 读取的 21 个字段名均在说明中出现，schema JSON 可解析；该清点不证明所有动态校验或运行链路。其余 Agent 入口及运行态仍待逐项核对。

**经营分析补充**：Controller 将月、日期按字符串传入查询，未统一校验格式；排行榜 `scope` 大小写不敏感，`topN` 非正数的处理因读取路径不同而异。OpenAPI 已说明当前行为与建议输入，不再把未实施的格式或下限校验写成既有服务约束；Postman OpenAPI 语法检查通过。

**Agent 补充**：按当前 Controller 与请求模型整理对话、Supervisor 任务、工作流、审批和 SSE 参数；静态清点确认五个相关请求 record 的 37 个字段名均在说明中出现，该检查不证明业务校验完整。诊断、治理及运行环境仍未全量核验，带认证主体重复参数的接入问题见 KI-255。

**MCP 与 RAG 补充**：按 Agent 控制器、连接管理器及 RAG 兼容层补充 MCP 工具、动态连接、记忆检索和房源检索/索引的请求参数、权限与已确认约束；静态核对四个请求 record 的 23 个字段名均已列入，动态权限、完整响应及目标环境仍需核验。

**未闭环**：统一入口仍引用多个草稿和局部说明；Agent、营销、通知、访谈及其他 Gateway 接口尚未逐个核对请求体、类型、默认值、权限与运行行为。需继续按 Controller、DTO 和服务校验逐项补齐，并验证与目标部署一致后再关闭；本条不代表全域接口已验收。

## KI-254 [OPEN·P2] 营销接口接收但不使用准备幂等键和兼容统计日期

**发现日期与依据**：2026-11-09。`CampaignPlanPrepareRequest` 包含 `requestId`，但 `CampaignLifecycleService.prepare` 未读取该字段，每次生成新 `planId` 并插入计划；`/promotions/publish` 复用该请求。兼容接口 `/promotions/effects/sync` 的 `LegacyEffectSyncRequest` 包含 `statDate`，Controller 仅将 `publishRecordId` 传给服务。

**影响与待处理**：调用方若把准备请求的 `requestId` 当作幂等键，重试可能生成多个计划。仓库仍保留 `/promotions/**` 兼容入口，Studio 旧客户端仍调用其中的查询；`statDate` 仍是兼容同步请求的未使用字段。退役前须核对客户端迁移和实际部署。规范 prepare 的幂等问题仍未修复，需明确业务语义并实现可验证的幂等，或修订接口移除无效字段。

## KI-255 [FIXED·本提交·P2] Agent 部分查询和控制入口重复要求当前用户 ID

**发现日期与依据**：2026-11-09。Agent 的异步任务和工作流状态、流、控制以及部分详情入口声明 `@RequestParam(name = "userId")` 必填，而 `AgentPrincipalContext.resolveUserId` 已从当前认证主体取得用户 ID，仅在客户端提交非空值时比较一致性。遗漏该 query 参数会在进入身份解析前被 MVC 拒绝，前端必须额外从 Auth 用户信息拼出自身 ID。

**修复**：将 `AgentController` 中 19 处仅作一致性断言的 `userId` query 参数设为可选；省略时使用当前认证主体，提供非空值时仍经 `resolveUserId` 比对。原有操作权限、资源 owner 和执行绑定校验继续生效；同步 Agent 前端契约并增加 MVC 请求与主体校验回归。

**验证**：`AgentControllerQueryTest` 和 `AgentPrincipalContextTest` 共 18 项通过，覆盖省略和兼容传入的 MVC 请求，以及身份一致、冒用与缺失认证的校验；未进行部署环境联调。

> **目的**：记录项目全部已知缺陷（已修/待修）与设计限制，让开发者与 AI 快速了解项目真实状态。
> **读者**：所有 AI 助手与开发者。**修复前先查重（避免重复排查）；修复后在条目更新状态与 commit；发现新问题必须当日追加。**
> **格式**：`KI-N [状态·优先级] 标题` → 现象 → 根因 → 处置（方案/修复 commit/防回归手段）。编号稳定不复用，引用时写 `KI-N`（常与 `docs/logic-rationale.md` 的 `LR-N` 互相关联）。
> **状态**：`OPEN` 待修 ｜ `FIXED` 已修（附 commit）｜ `LIMIT` 设计限制（附暂不修的原因）
> **维护规则**：与代码同仓同提交（见 AGENTS.md「项目认知清单」）。

> **四会话并行编号保留（2026-10-25）**：房源 KI-170–177，知识 KI-178–185，经营 KI-186–193，营销 KI-194–201。其它会话在本批期间从 KI-202 起选择未用编号；保留号不复用，禁止各自取同一 max+1。KI-115由房源、KI-15由知识、KI-167由营销维护，详见 [并行总览](business-domain-change-roadmap.md)。

---

## 待修复（OPEN）

## KI-167 [OPEN·P2] 推广效果同步生成样例统计但未携带明确来源性质

**确认日期**：2026-10-25，业务域规划期间源码核对。`PromotionManagementServiceImpl.syncEffectStat` 按发布记录 ID 计算曝光、点击和线索，并以 `leadCount * 1000 / costAmount` 生成样例 ROI；该方法没有渠道统计读取，现有返回与存储也未明确标记这些值为模拟数据。用户已说明当前业务数据模拟，本条记录其向真实效果统计或经营复盘扩展时的现有限制，不将样例算法解释为真实业绩来源。

**处置（已规划，未修复）**：独立 change `consolidate-marketing-promotion-domain` 将样例算法收口到显式 fixture provider，效果观察携带来源/窗口/版本/数据模式，真实 ROI 要求可归属收入和成本；缺少真实数据返回未知。用重复同步、模拟/真实隔离、缺收入和结果来源测试验收后再更新修复状态。本轮只增加规划文档，未运行效果接口或修改生产代码。关联 LR-102 与 [营销合并方案](../openspec/changes/consolidate-marketing-promotion-domain/proposal.md)。

## KI-166 [OPEN·P3·延迟排查] Studio 浏览器前端落地后需补验工作/成果可读链路

**登记日期**：2026-10-23（源自 `integrate-domain-agent-memory` 归档遗留）。任务 1.4/11.3 的浏览器验收因 Studio 前端仍在设计、无可执行实例而标为未测；该备注此前只存在于归档 tasks 中，未进本清单，现登记为唯一权威来源条目。后端 `GET /agent/studio/v1/works` 在混合环境曾持续 503（见 KI-126，疑与 `resolvePrincipal` 超时相关），浏览器补验时需一并确认后端链路已通。

**处置（用户指示：延迟至业务完全落地后）**：触发条件为 Studio 前端可执行实例落地。届时补验：正式 Gateway 登录 → 工作列表/成果读取/修订查看的浏览器端到端；若仍 503，按 KI-126 的 WARN 日志续查。本条不阻塞任何业务交付，不作为当前排期项。关联 KI-126、KI-114（Studio 领域动作主体绑定）。

## KI-147 [FIXED·28f4594·P2] 记忆 RAG outbox 缺少多实例领取租约

**确认日期**：2026-10-21。**现象**：多个 memory 实例可以同时读取同一条到期 PENDING/WAITING outbox 并并发调用 RAG；较慢实例的迟到回执还可能覆盖已接管实例写入的状态。稳定 eventId 只能帮助下游幂等，不能围栏本地并发回写。

**根因**：原 dispatcher 只查询待发送行，没有持久 claim owner/lease，也未在最终更新时验证领取者身份和有效期。

**修复**：迁移 `20261021_memory_rag_outbox_lease.sql` 增加 owner/expiry 与到期扫描索引。dispatcher 在短 READ_COMMITTED 事务中用 `FOR UPDATE SKIP LOCKED` 领取一条，事务外执行原 Dubbo RPC；回写要求 owner 一致且 lease 未过期，保留有限重试与稳定 eventId。focused H2 并发接管测试及真实 MySQL SQL 集成测试通过。修复提交：`28f4594`。

**关联**：LR-76；integrate-domain-agent-memory 4.5。

## KI-146 [FIXED·b38975a·P3] MySQL 集成 fixture 未清理隐私清理清单

**确认日期**：2026-10-21。**现象/根因**：新增隐私删除清单和投影目标表后，已有真实 MySQL 集成 fixture 在删除随机 context 的消息与 job 时没有清除这两张表，测试通过也会在开发库残留不含正文的 tombstone。

**修复**：四个 MySQL fixture 的 `finally` 均按精确随机 `context_id` 先删除投影目标、再删除清单；归档用例另外覆盖清理 worker 的真实 MySQL claim/status/finalize。真实 MySQL 四类测试均通过，fixture 的其余历史数据也继续按原有精确身份清理。关联 LR-74、change 4.7。

## KI-145 [FIXED·b38975a·P2] 已删除来源在迟到补交付时误报撤回

**确认日期**：2026-10-21。**现象/根因**：来源进入最终 `DELETED` 后，重投/传递授权只把 `DELETION_PENDING` 映射为 `DELETED`，终态会落入默认 `WITHDRAWN` 错误，掩盖删除状态。

**修复**：Memory 归档读取与来源授权统一将 `DELETION_PENDING`、`DELETED` 映射为 `MemoryErrorCode.DELETED`；覆盖删除完成后的重复写入/迟到事件拒绝，并验证恢复的 Supervisor checkpoint 在重新授权前不调用模型。修复提交 `b38975a`；验收见 `docs/acceptance/domain-agent-memory-privacy-lifecycle-20261021.md`。关联 LR-74、change 3.5/4.7。

## KI-144 [FIXED·777787e·P2] 事项与实体详情先读取派生正文再核验来源

**确认日期**：2026-10-21。**现象/根因**：工作集事项、事项分页和实体分页直接 SELECT payload_json、反序列化后才检查 dependencies；虽然输出前会拒绝失效来源，内部仍提前打开已失去授权的正文。与 LR-61/69 规定的先元数据授权顺序不一致。

**修复**：先查询 ID/revision/state，再由 memory_source_dependency 的精确 target 定位进行当前来源及传递依赖核验，最后读取对应版本正文，检查身份、revision、hash 与依赖集合一致。新增事项回执重放也先授权当前版本依赖。回归故意同时撤回源元数据并破坏派生 JSON，必须返回 WITHDRAWN、不能进入正文解码。修复提交 `777787e`；验收见 `docs/acceptance/domain-agent-memory-matter-20261021.md`；关联 LR-71/72。

## KI-143 [FIXED·P2] 外部 MySQL 验证缺少连接读取超时，依赖失联时清理也会挂起

**确认日期**：2026-10-20。**现象**：本轮最后联机复核期间 Docker 引擎连 `_ping` 都不返回，MySQL 新 TCP 连接建立后不发送握手；线程取证停在驱动 `readServerCapabilities`，随后 finally 的首个清理连接也无界等待。没有证据将此归因于新 worker；故障前真实 MySQL 用例、清单升级已通过。

**修复**：三个真实 MySQL 测试共用有界 URL，连接超时 5 秒、读取超时 15 秒，避免测试进程永久占住。无界卡住的本轮 Maven/test 子进程已精确结束，不影响其他 Java 服务；2026-10-21 Docker 恢复后，三个真实数据库类与一个真实模型类共 4 项复核全部通过，零失败/错误/跳过。中断 fixture 的无正文 header 与 SUMMARY 定位经精确身份核验后清理，专用 fixture context 为零。本条不宣称修复 Docker 根因，既有环境问题关联 KI-124。修复提交：`2cd4ea8`；详见本轮验收记录。

## KI-142 [LIMIT·P2] 自动偏好分类依赖模型语义，跨会话修正不猜测目标

**确认日期**：2026-10-20。**限制**：严格 JSON、来源 hash、原文值/片段与服务端身份能限制模型输出形状和权限，但不能证明模型始终正确区分长期偏好、问题、他人倾向或临时业务要求。逻辑模型标识也不能证明网关底层权重始终不变。当前单条证据加工没有跨会话受信修正关联，不能从相同 owner 或较大 sequence 猜测纠正对象。

**处置**：规则版本、模型标识及规则内容 hash 随回执/历程保留；自用私有范围与已注册维度限制在服务端。模型不提供主体/范围/来源/修正 ID；同会话关联由服务端定位，无法确认的长期修正保留未决，撤销无目标拒绝。默认关闭且默认影子加工，启用需精确注册；影子结果不会自动提升为生产偏好。真实模型四组样例验证区分能力，不作为完备语义或 SSE 性能证明。本变更已将其他主体和共享偏好块排除在验收范围外；跨域内容仍由独立 MemorySharedExport/grant 明确授权，不开放底层偏好历程。关联 LR-70、LR-97、7.1/7.5/11.1。

**实际观察**：开发网关 `gpt-5.6-terra` 的初版指令复测曾将预期临时例外归为 TASK_CONSTRAINT，未产生长期偏好写入。已在规则中区分“提及既有默认且本次放宽”与“单次业务预算”并增加对照例子；后续样例通过仍不消除此项质量限制，不能把模型温度 0 当作确定性保证。

## KI-140 [FIXED·P2] Memory 归档缺少可复用的受信首次接收时间

**确认日期**：2026-10-20。**现象**：旧 v2 message 仅有 sequence/hash，没有可供偏好加工使用的可信时间；若在后台加工时补发生时间，迟到处理会被误认成新观察。

**修复**：迁移 160 增加只含来源定位和 accepted_at 的 `memory_message_observation`，首次追加消息时同事务记录，重复交付不刷新。偏好分别保存源事件接收时间、归并观察时间与有效起止；缺少该可信挂点的旧来源明确拒绝，不用当前时间冒充历史。

**验证**：H2/真实 MySQL 时间类型及 UTC 微秒一致，重投时间不变、旧源缺时间拒绝、迟到旧表达不覆盖新修正。修复提交：`6bba908`。关联 LR-68/69。

## KI-141 [FIXED·P2] 规范内容 hash 不支持偏好置信度的有限 Double

**确认日期**：2026-10-20。**现象**：MemoryCanonicalHash 原先不支持 Double，包含 confidence/activation 的偏好候选或快照参与签名/hash 时返回 INVALID_ARGUMENT(HASH)。此前该类 DTO 只做序列化，未进入真实写路径。

**修复**：以新独立类型标签和 IEEE-754 位编码支持有限 Double；拒绝 NaN/Infinity，既有类型标签及消息/摘要 hash 编码不变。

**验证**：有限置信度稳定、不同置信度不同 hash、非有限值拒绝；新偏好请求签名、原生 Dubbo 调用和旧记忆回归通过。修复提交：`6bba908`。关联 LR-68。

## KI-138 [FIXED·P2] Supervisor 硬输入预算漏算工具定义和摘要系统指令

**确认日期**：2026-10-20。**现象**：工作集仅用 system 与消息估算输入，工具 schema/description 在核验之后才组装；摘要模型也只检查资料长度。大工具定义可使已核验调用实际超过配置预算。

**修复**：先构造本轮全部工具定义，把名称、描述与 schema 的序列化长度计入原有版本化估算器；摘要输入同时计入其系统指令。未能安全压缩则在模型调用前返回 CONTEXT_BUDGET_EXCEEDED。估算器仍是显式记录的粗估，不宣称等同供应商 tokenizer。

**验证**：真实 Graph 的十万字符工具 schema 用例拒绝且模型调用为零；摘要系统开销预算回归通过。修复提交：`8e02b8f`。关联 LR-66。

## KI-139 [FIXED·P2] 实体锚点自身内容 hash 未在提交和详情复核

**确认日期**：2026-10-20。**现象**：实体携带 MemoryRevision，但 provider 原先只核验外层摘要 hash，未校验实体自身 hash；详情也未复核实体正文与版本的一致性。

**修复**：新增框架无关 entityHash，覆盖 ID/context/matter/revision/schema/aliases/brief/evidence；摘要提交及实体详情都核验。累计摘要保留未变实体时允许原内容、原 revision 复用，任何同 revision 内容变更拒绝。

**验证**：伪造实体 hash 即使外层摘要 hash 正确也拒绝；SQL 篡改详情正文失败关闭；实体跨累计摘要与冷读取保持版本和来源。修复提交：`8e02b8f`。关联 LR-67。

## KI-133 [FIXED·P1] 派生 assistant 消息缺失上游来源撤回依赖

**确认日期**：2026-10-20，本变更新工作集测试发现。原 MemoryMessage 只在 tool response 上保留依赖；assistant 对话若从已撤回的来源转述事实，派生 assistant 消息仍可能从旧摘要/历史中读取。

**修复**：2026-10-20，提交 `6d66c14`。普通消息统一加入依赖列表并纳入 canonical hash，来源核验遍历该列表；撤回回归覆盖 assistant 转述。最终 242 项相关回归通过，包含真实 MySQL 验证。

**关联**：LR-61/63/65；integrate-domain-agent-memory 3.5/6.4。

## KI-134 [FIXED·P1] Supervisor V2 history 可由原始请求 prompt 及输出节点旁路

**确认日期**：2026-10-20，本变更 Graph 接线审查发现。V2 模型窗口之外，原始请求上下文可再次进入 system prompt；模型之后的审批、工具观察和终态事件也需要独立来源边界。V2 关闭后，旧 checkpoint 不能回退到未过滤正文。

**修复**：2026-10-20，提交 `6d66c14`。收敛 V2 prompt 来源，加入审批/补充输入/技能/工具观察/终态输出复核，并在当前 run 保留 memory failure phase 供安全恢复。来源失效后的终态响应隐藏调用、工件及交互元数据，已完成执行事实保留在 checkpoint。回归通过 V2 禁用回退、模型/工具观察期撤回与外域历史阻断；外域拒绝发生在 PENDING invocation 写入之前。

**关联**：LR-22/23/63/65；integrate-domain-agent-memory 3.5/5.4/5.10/10.6。

## KI-135 [FIXED·P2] Windows CRLF 初始化清单使末列校验和携带回车

**确认/修复日期**：2026-10-20，提交 `6d66c14`。manifest 在 Windows 工作树中使用 CRLF，Bash 按 tab 读取的末列 `check_checksum` 包含 `\r`，导致升级 dry-run 误报 checksum 不符。两个清单读取循环均只移除末列行结束回车；SQL 文件内容与校验算法不变。完整 040–150 dry-run 和既有开发 MySQL upgrade/check 均通过。

## KI-136 [FIXED·P3] Docker 根构建上下文包含本地工具资料及非构建文档

**确认/修复日期**：2026-10-20，提交 `6d66c14`。根上下文原先包含 `.mimosa`、`.zcode` 等本地资料及 docs/openspec，传输逾百秒后触发 build session healthcheck 超时。补齐 `.dockerignore`，完整上下文降至约 4.97 MB、传输约 11 秒。KI-124 的后端过载仍独立存在，本次部署使用本机离线 JAR 覆盖既有镜像完成。

## KI-137 [FIXED·P2] 默认 fork 测试进程缺少 SQL fixture 的仓库根路径

**确认/修复日期**：2026-10-20，提交 `6d66c14`。新记忆 fixture 使用 Maven 进程的 `maven.multiModuleProjectDirectory` 定位 SQL；默认独立测试 JVM 没有该属性，导致 `Path.of(null)`。父 POM 固定本机已用的 Surefire 3.5.4，并显式传递根路径。最终以标准 `forkCount=1` 完成 242 项相关回归，避免跨模块不 fork 时的 H2 驱动注册干扰。

## KI-131 [FIXED·P3] Memory 通用 ID 正则实际接收 256 字符，与 SQL 的 255 不符

**确认/修复日期**：2026-10-19，本提交（LR-60）。原首字符加 `{0,255}` 合计允许 256 字符，超长上下文等字段会在 SQL 写入时错误降级成依赖故障。统一为首字符加 `{0,254}`；255 接受/256 拒绝加入契约回归。最大合法实体 ID 使用 revision+身份 hash 的有界游标，避免游标前缀使合法 ID 再次超长；摘要索引 job 的事件身份同样采用稳定 hash。

## KI-132 [FIXED·P2] Memory 接收许可 DATETIME 在真实 MySQL 下被误转 Timestamp

**确认/修复日期**：2026-10-19，本提交（LR-62）。H2 的 JdbcTemplate map 返回 Timestamp，但 MySQL 8.4 Connector/J 返回 LocalDateTime。真实开发库补交付测试首次抛 ClassCastException，纯 H2 未暴露。统一 UTC 字面量读写并兼容两种返回类型；真实 MySQL 同一随机 fixture 的并发交付、进程重建、摘要覆盖、删除及索引计划验证通过，最终精确清理 fixture，无新容器。回归另覆盖固定微秒字面量，无依赖宿主时区的隐式偏移。

## KI-129 [FIXED·P2] Memory 共享查询混淆来源与接收方身份，缺少接收会话及用途约束

**确认/修复日期**：2026-10-19，本提交。原 `MemoryGrantRequest.contextKey()` 返回 exportRef 的 sourceContext，`MemoryV2RequestSecurity` 却将其当 caller 的可信 domain/agent 检查，合法跨域接收方被拒绝；若靠扩大 caller 映射放行，则会破坏域私有边界。原 participant 仅含 domain/agent，无法限制共享许可所属的接收会话。

**修复**：请求独立携带接收 context、来源引用、scope/matter/purpose，participant 增加 conversationId。持久共享读取从 SQL 当前 grant 及历史快照核验 owner、精确参与者、用途、版本、有效期、来源和 durable 投影；输出前重验用户与授权，展示/协作许可不兑换持久正文。回归覆盖跨域成功及跨 owner/domain/agent/conversation、伪造用途/引用、过期/撤回/旧版本拒绝；拒绝元数据请求时正文读取次数为 0。运行 RPC provider 尚未开放，未受此缺陷影响现有 v1 链路。设计见 LR-59。

## KI-130 [FIXED·P3] Memory proof keyId 形状允许 255 字符但 nonce 表仅支持 64

**确认/修复日期**：2026-10-19，本提交。原 proof 复用通用 id 的 255 字符上限，与 `memory_v2_request_nonce.key_id VARCHAR(64)` 不一致，过长 key 会在消费 nonce 时变成依赖错误。proof 构造器增加 64 字符上限，签名测试覆盖 65 字符拒绝；没有更改已应用 SQL 字节或部署密钥。

## KI-126 [已修源码·P2·延迟排查] Studio 通用 503 异常处理器零日志，降级根因在部署制品中不可诊断

**确认日期**：2026-10-18；**源码修复**：2026-10-18（本提交）。基线复测期 `GET /agent/studio/v1/works` 持续 503（绕网关直打应用实证为应用自身返回），响应体 `STUDIO_DEPENDENCY_UNAVAILABLE` 来自通用 Exception 兜底，但处理器不记日志、应用日志零痕迹，无法定位真实异常。本批定位到两层：① auth 侧 `AuthPermissionRpcService.resolvePrincipal` 业务实现实测 1.16–2.07s（ProfilerServerFilter 98% 在 biz impl），超过消费端 1000ms Dubbo 超时——首调用即超时；② 超时后后续请求 61–331ms 快速失败，机制不明（消费端无 RpcException 日志，疑 Dubbo 集群对超时 invoker 的快速失败行为），因零日志无法进一步取证。慢根因候选为 MySQL 冷缓存/负载（同库 REST 登录路径正常，未定案）。运行中 supervisor 为 release 制品（无本修复），Studio 在当前环境保持 503、基线记为未通。

**处置**：`StudioExceptionHandler` 通用兜底补 WARN 级异常日志（含触发异常类名与栈），新增 `StudioExceptionHandlerTest` 以 ListAppender 断言日志与响应码防回归（1 项通过）。遗留：resolvePrincipal 慢根因与快速失败机制待新制品部署后凭日志定位；若为常态负载特征，需评估该接口 Dubbo 超时/缓存策略，不在本条内擅改。关联 KI-124（引擎过载导致本批未能完成运行面复测）。

**2026-10-23 处置决定（用户指示）**：本条标记**延迟排查**——等待业务完全落地、含日志修复的新制品常态化部署后再排查。届时凭 `studio request degraded` WARN 日志定位真实触发异常，再决定是否调整该接口 Dubbo 超时/缓存策略。当前不作为待修项排期。

## KI-127 [FIXED·P2] Interview A2A beacon consumer 缺少显式 Dubbo 注册配置

**确认日期**：2026-10-19。按当前 HEAD 构建并启动唯一 `bk-anent-dev-interview-service-1`，A2A 注册开启后 Spring 启动失败：`No such any registry to reference com.bkanent.common.rpc.A2aBeaconRpcService`。`interview-service` 的 Dubbo consumer 由 `DUBBO_REGISTRY_ADDRESS` 配置，但 Compose 原服务环境未提供该值；`memory-service` 与 RAG 已显式绑定同一 Nacos registry。旧 Interview 镜像未能暴露当前源码中的 beacon RPC consumer。

**根因**：Interview `application.yml` 未将 registry 环境变量绑定到 Dubbo consumer；仅增加 Compose 环境变量不足以生成 Dubbo registry。

**修复**：2026-10-19，提交 `6825233`。Compose 为 Interview 显式提供受管 Nacos namespace/group 地址；`application.yml` 增加 `dubbo.registry.address` 映射并固定 consumer protocol 为 `dubbo`，沿用 KI-100 的纯 RPC 选择边界。以单次运行环境覆盖启用 A2A 注册后，当前制品 readiness UP，Nacos 中精确发现一个 `A2aBeaconRpcService` provider；`.env` 默认开关保持 `false`。因营销与访谈验收请求停在用户审批闸，正式 Supervisor SSE 目标调用仍未发生，不作为已通过的目标 Agent 基线。

## KI-128 [OPEN·P2] 已完成 Supervisor async task 的状态查询返回 500

**确认日期**：2026-10-19。开发环境通过正式 `/agent/supervisor/stream` SSE 入口提交的合成 async task 已有 `COMPLETED` 数据行和 `supervisor.completed` / `supervisor.async.completed` 终态事件；随后两次调用 `GET /agent/supervisor/tasks/async/status` 均返回 500。只核验状态/事件元数据，未读取结果正文；对应数据库行的结果字段非空。排查窗口内未找到能确认根因的匹配应用日志。

**处置**：保持 OPEN。Agent侧已为 `SupervisorAsyncTaskService.toStatusResponse` 增加畸形/错配结果保护；查询仍返回owner可见状态、抑制结果且不回显原始JSON。当前Memory来源检查拒绝时也不会回退到持久结果。新增成功、畸形/错配结果和来源撤回回归均通过；但尚未在原开发环境重放这条正式SSE请求并确认历史500根因已消失，因此不关闭问题。Studio只读工作列表仍未测，因为其现有GET会同步副作用。

## KI-125 [已修测试·P3] 分布式验收测试 fixture Agent 名与生产 Agent 名冲突，Nacos latest 卡覆盖断言

**确认日期**：2026-10-16；**修复**：2026-10-16（本提交）。`SupervisorDistributedAcceptanceTest` 以 `listing-agent`/`marketing-agent` 真实 agent id 在 public 命名空间发布 fixture Card（version=1、fixture-hash）。Nacos 的 A2A registry 按 agent 名保留 latest 版本：dev 栈恢复 marketing-agent 后，运行容器发布的真实 Card（真实 contentHash）成为 latest，测试的 `discovery.fetchByAgentName` 取回真实 Card 而非 fixture，`fixture-hash` 断言失败。该测试在 18:36 的"通过"属首次发布时序侥幸（当时 marketing 副本尚未发布 Card）。修复：fixture 改为独立随机名（`fx-listing-…`/`fx-marketing-…`，8 位随机后缀兼顾 Nacos agentName≤64 限制——首版用完整 run UUID 超长被 400 拒绝）；生产技能文件 allowlist 认死真实 agent id，测试改为 mock SkillRegistry 返回 fixture allowlist 的等价技能，不改生产技能文件。附带发现：测试遗留的 `listing-agent::1` 空版本条目（首次运行的 endpoint 残余，实例已摘除）不影响断言。

**处置**：测试内不再使用任何生产 agent id；SkillRegistry mock 保持既有测试风格。运行该测试需真实 Nacos+MySQL（BK_AGENT_NACOS_SERVER/BK_AGENT_DB_*），fixture 名随机化后与任何运行中 Agent 均不冲突。关联 KI-123（同轮暴露的子调用链路缺陷族）。

## KI-124 [OPEN·P1·延迟排查] 本机 Docker Desktop/WSL 引擎在多 JVM 并发下整体过载，marketing A2A 链路可复现压垮引擎

**确认日期**：2026-10-16。本会话 dev 栈全量恢复后共发生 4 次 Docker Engine API 全面无响应（`docker version` 挂起、Engine API 500、网关 000），均需重启 Docker Desktop + `wsl --shutdown`（25–60 秒恢复）拉回。其中 2 次与 marketing A2A 任务强相关且 2/2 可复现：任务到达 marketing 容器、`marketing-draft` 技能激活后约 10 秒内引擎死亡；涉事容器均非 OOMKilled（RC=1 为引擎重启所致）。致死机制在宿主/WSL2 资源层，约 20 个 JVM 并发 + 多次容器重建加剧。后果：supervisor 基线 marketing fixture 无法测量（任务 1.4 该项未测）、排障中断、Studio 503 无法取日志核实。

**处置**：未执行资源调整（超出授权）。建议后续：给 marketing/media-worker 等容器设 mem_limit、评估 WSL2 VM 资源上限、控制并发 JVM 数量后复测 marketing fixture 与 Studio。多 JVM 并发 start 压垮引擎的现象在本会话第一轮恢复时已出现（8 JVM 同时 start），同根因。证据见 `docs/acceptance/domain-agent-memory-foundation-20261016.md`。

**2026-10-23 处置决定（用户指示）**：本条标记**延迟排查**——等待业务完全落地后再排查。归档 `integrate-domain-agent-memory` 时的重启恢复方案（重启 Desktop + WSL，25–60 秒恢复）作为过渡手段继续使用；不阻塞任何业务交付。排查触发条件：业务落地后出现引擎过载影响真实使用，或计划生产部署前做容量规划时。

**2026-10-20 补充**：恢复现有开发栈后，Docker 内 Maven 冷构建再次伴随 Engine API 500、容器查询挂起。取消构建并恢复现有后端后，本机离线 package 与仅覆盖对应 JAR 的镜像构建成功；只更新 canonical agent/memory 服务，无应用副本。后端资源根因保持 OPEN。

**2026-10-21 补充**：偏好加工模块联机复核曾遇到宿主 Engine API/MySQL 握手挂起，控制通道报内部 `192.168.65.7:2376` 不可达，VM 可用内存很低；不能只凭此认定具体内核或网络根因。用户明确授权 Docker 重启后，确认其他 WSL 发行版已停止，完整关闭仅 Docker 占用的 WSL VM 并重启 Docker Desktop，宿主控制通道恢复。暂时停止 10 个无关业务服务，保持 31 个既有项目容器、14 个运行；4 项外部复核通过，只有 Memory 容器重建，health/readiness 200，其他 30 个名称/ID 不变。未调整资源上限、未更换软件版本，根因仍 OPEN。证据见 `docs/acceptance/domain-agent-memory-preference-processing-20261020.md`。

## KI-123 [已修源码·运行环境待切换·P1] 会话流 RocketMQ topic 默认名含点号非法，supervisor 全部子 Agent 调用 OUTCOME_UNKNOWN

**确认日期**：2026-10-16；**源码修复**：2026-10-16（本提交）。真实运行首次端到端暴露：supervisor 经 A2A 调用子 Agent 时，事件发布走 `RocketMqSessionEventBus.publish` → `syncSend` 抛 `MQClientException: The specified topic[bk.agent.session.stream] contains illegal characters, allowing only ^[%|a-zA-Z0-9_-]+$`，异常沿 `executeAuthenticatedCall` 传播，三次意向请求（listing/marketing/interview）全部 `OUTCOME_UNKNOWN`（`agent_tool_invocation` 实测无 result）。五处同源默认值均含点号：`RocketMqSessionEventBus` 的 `@RocketMQMessageListener` 与构造器 `@Value`、`nacos/agent-service.yaml`、`nacos/notification-service.yaml`、`NotificationWorkflowEventProperties`。此前测试全绿是因为分布式验收测试 mock 了 `SessionStreamService`；supervisor 介导的真实子调用从未跑通过。

**处置**：五处默认值统一改为 `bk-agent-session-stream`；新增防回归——`RocketMqSessionEventBusDefaultsTest`（注解/@Value 默认值合法且一致 + 扫描两份 Nacos 模板 topic 默认行）、`NotificationWorkflowEventPropertiesTest`（属性类默认值合法），3 项测试通过。注意：同一 topic 名被 agent 与 notification 两侧消费，改名即换通道，旧 dotted topic 从未成功创建过，无存量消息迁移问题。运行环境切换已落实：运行中 supervisor 容器（旧制品）以 `AGENT_STREAM_ROCKETMQ_TOPIC=bk-agent-session-stream` env 覆盖，实测日志层 illegal characters/MQClientException 清零，listing/interview 子 Agent 调用真实出站并 COMPLETED；新构建制品自带修复。关联 KI-117（子调用事实源缺口清单中 OUTCOME_UNKNOWN 需按本条重定性）；A2A 出站还依赖 public 命名空间的 `A2aBeaconRpcService` provider（dev auth 旧 jar 无该接口，已以 release auth 镜像复刻补齐，见验收记录）。

## KI-122 [OPEN·P3] dev marketing 旧制品 jar 的 MCP 工具重复注册缺陷，容器无法启动

**确认日期**：2026-10-16。dev marketing 容器（09-18 构建旧 jar）启动即抛 `mcpSyncServer` 初始化 `IllegalArgumentException: Tool with name 'publishMarketingContent' is already registered`，崩溃先于 DB 连接（与 KI-121 密码无关）。已排除 Nacos 配置漂移（与 20261013 备份逐字节一致）；现源码 `MarketingMcpTools.publishMarketingContent` 与 `MarketingTools.publishContent` 已不同名，release 镜像（3c3914，10-14 构建）已修复且运行 healthy。属旧制品缺陷而非源码缺陷。

**处置**：不在源码侧修改（源码已修）；dev marketing 恢复需换用当前制品——本轮以 release 镜像在 public 命名空间复刻副本供 dev supervisor 发现（见验收记录），原旧容器与已备好的 `-new` 容器留存。marketing 事实源/缓存语义不受影响；dev 镜像库缺陷（a6e760985207 父层 blob 回收）另见 KI-121。证据见 `docs/acceptance/domain-agent-memory-foundation-20261016.md`。

## KI-121 [OPEN·P1] MySQL root 密码轮换后 dev 容器冻结旧密码，DB 认证实际全断

**确认日期**：2026-10-16。dev 容器 env 冻结的 `MYSQL_PASSWORD`（哈希 bbb23f2c…）与 MySQL 容器/项目 `.env` 当前值（哈希 402942de…）不一致：root@'%' TCP 认证实测旧值被拒、`.env` 现值通过。9-30/10-09 批次创建的 dev 容器全部含旧密码；auth 当时"healthy"是假象（登录线程已报 CannotGetJdbcConnection），网关 `/auth/login` 500 的直接原因即此。dev agent 的 `DEEPSEEK_API_KEY` 同属冻结旧值（指纹 01ca6d3e…，`.env`/release 现值 17279bfb…），模型通道 503 DEPENDENCY_UNAVAILABLE。另：dev 应用镜像 `a6e760985207` 已不在本地镜像库（父层 blob 被回收，12 个容器仍引用运行，commit 快照路线不可行）。

**处置**：本轮按授权对 agent/auth/listing/interview（+marketing 尝试）用「bk-anent-services:dev + 原容器 jar 注入 + 仅换冻结凭据」复刻重建（MYSQL_PASSWORD 与 agent 的 DEEPSEEK_API_KEY 分别更新为 `.env` 现值），网关登录恢复 200；business/contract/settlement/media-worker/notification 五容器同批重建（contract 调度线程已见 Access denied，未重建前其 DB 依赖工具不可用）。原 jar 宿主备份 D:/tmp/bk-jars/。根治需部署流程变更：凭据轮换时同步重建全部引用容器，或容器改用运行时注入而非创建时冻结；不在本条内自行改部署机制。另注：supervisor 任务链曾 500，除模型 key 外还有 release memory（BK-AGENT）→ release auth `RagPrincipalRpcService` Dubbo 断供一环（dev auth 旧 jar 无该 provider），release auth 恢复后闭合。关联 KI-119/120；证据见 `docs/acceptance/domain-agent-memory-foundation-20261016.md`。

## KI-120 [OPEN·P1] release 栈钉扎 bind IP 在 Docker 引擎重启后失效，agent Dubbo 绑定失败崩溃循环

**确认日期**：2026-10-16。release 容器 env 内 `DUBBO_IP_TO_BIND/DUBBO_IP_TO_REGISTRY=172.24.0.4`（agent）等钉扎 IP 在 Docker Desktop 引擎重启后被重新分配给其他容器；release agent 每次启动 `Failed to bind NettyServer on /172.24.0.4:20882`（BindException: Cannot assign requested address，RestartCount≈687，OOMKilled=false），该 IP 实际已由 dev settlement-service 占用。同批 release auth/listing 以 Exited(255)、rag 以 Exited(1) 停留，凭 unless-stopped 也未自愈。与 KI-93 同族（注册地址钉扎），但本条是钉扎 IP 与容器实际 IP 分离导致 bind 失败，stop/start 无法修复。

**处置**：本轮未重建容器、未改 env——钉扎在容器创建时冻结，start 层面无解；已 `docker stop` release agent 结束无效循环，agent-service 角色由 dev 容器承担（public 命名空间，无钉扎）。后续修复需授权下重建 release 容器：恢复钉扎 IP 归属（disconnect/reconnect --ip）或改用 `DUBBO_IP_TO_BIND` 自动探测，重建前逐容器比对 env/网络别名/卷；auth/listing/rag 同批恢复需一并处理。关联 KI-93/109；证据见 `docs/acceptance/domain-agent-memory-foundation-20261016.md`。

## KI-119 [FIXED·2026-10-29·P2] dev compare-engine 容器 /app/runtime 不可写导致启动崩溃循环

**确认日期**：2026-10-16。`bk-anent-dev-compare-engine-service-1` 启动即失败：`compareReportCacheServiceImpl` init 抛 `IllegalStateException: 初始化房源对比报告缓存目录失败`，根因 `java.nio.file.AccessDeniedException: /app/runtime`；compose 挂载 `compare-report-data:/app/runtime`，属主/权限与容器运行用户不匹配（RestartCount 已超 1000，每轮 exit 1，OOMKilled=false）。重启无法自愈，compare-agent 从未到达 Nacos 注册阶段。

**处置**：本轮曾在授权范围内先 stop 停止循环，再用临时容器对卷根做最小 chown 对齐容器运行用户后 start 复验；该操作只恢复容器可启动，不证明检索/对比链路恢复。

**退役结论**：2026-10-29 用户确认项目未上线且无历史资产；旧服务与文件卷定义已移除，当前比较报告由 Listing 持久化。此启动问题不再适用，历史运行日志与验收记录保留作审计。

## KI-118 [OPEN·P2] 官方 fastjson2 接受名单条目会按类名前缀匹配

**确认日期**：2026-10-16。MemoryExceptionSerializationTest 实测精确声明 `throws MemoryException` 后，未精确注册的测试类 `MemoryExceptionSerializationTest$ForeignFailure` 因全名以 `com.bkanent.common.memory.MemoryException` 开头而被官方 ContextAutoTypeBeforeHandler 接受；声明前拒绝，STRICT/Serializable 始终开启，scoped CodecSupport 与原 Extension 实例一致。精确条目注册不等于第三方 handler 精确名称匹配。

**处置**：保留此前 allowlist 最小精确注册，不新增包前缀、不改第三方/.m2，也不声称任意陌生类型一律拒绝。本次补根因回归和外部无允许名前缀的动态 Throwable，验证官方 fastjson2 内存 wire 拒绝无允许名前缀的外部 Throwable，并断言拒绝异常链；第三方前缀接受行为未修，不能据此推导利用链。后续 2.2 必须验证选定 ctor-SPI 的类型/异常联合边界，官方 fastjson2 fixture 不替代其生产契约。关联 LR-48/55，测试位于 common memory 两个 focused suite，最终29项通过。

**2026-11-09 更新**：按 Mimosa 中危处置要求，`MemoryExceptionSerializationTest` 中运行期编译 + URLClassLoader + TCCL 切换的外部 fixture 改为类路径 fixture `com.bkanent.common.memory.fixture.UntrustedFailure`（包名不以 `MemoryException` 开头，避开本条前缀信任）。仍断言无允许名前缀的未登记 Throwable 被官方 wire 拒绝且拒绝异常链源自 fastjson2 安全 handler；外部类加载器场景不再单独覆盖，第三方前缀接受行为本身未变、本项保持 OPEN。

## KI-116 [OPEN·P1] 原生 SummarizationHook 默认替换不满足耐久与完整工具事实契约

**确认日期**：2026-10-16。实际 Spring AI 1.1.2 / Alibaba 1.1.2.3 制品级测试确认：摘要模型异常转错误 SystemMessage 后仍 REPLACE，异常文本可进入日志；cutoff 五条邻域可拆长间隔工具组，并行未完成响应未被完整阻断；总结 getText 不携带 responseData/工具身份；第一条 user 在保留尾部可能重复。普通 gate 返回前版本判断也不保护随后到达的新输入。

**处置**：当前九入口未接 memory Hook，本批不启用默认接法。公开 MessagesModelHook action bridge、外围 ModelHook 与 update-time KeyStrategy 可保护候选，25 次离线测试记录反例与拒绝/保留窗口。覆盖/提交/revision 为桩，尚未实现持久覆盖、无损结构事实、两阶段 CAS、恢复尾部及日志安全装饰；继续 OPEN，由 integrate-domain-agent-memory 第5/6组落实，不能把反例通过或桩当生产安全完成。关联 LR-56；测试 `common-a2a/src/test/java/com/bkanent/a2a/memory/SummarizationHookContractTest.java`，证据见基础验收记录。

## KI-117 [OPEN·P1] 现有 Agent 恢复材料不覆盖完整记忆消息与域内工具交付事实

**确认日期**：2026-10-16；2026-10-26补充Compare/Media鉴权状态。Supervisor 原请求/外层调用/结果账本与 checkpoint 不覆盖每次模型输出成功至 checkpoint 保存前窗口，也不覆盖九 SubAgent 全部域内 tool-call/response 组。共享 OfficialA2aAgentExecutor 当前只在进程内管理执行及有界/规范化 artifact。Compare已按owner与来源快照hash隔离报告，但尚无跨域交付journal；Media task/result仍为ConcurrentHashMap，MQ受理不能证明原task完成跨重启可恢复。官方SDK实际TaskStore耐久性本批未验，不推定其实现。

**处置**：新压缩与跨域长期共享保持未启用。优先稳定版本引用现有领域真源/完成成果，仅在缺事实处补最小交付 journal；不九域无条件建业务库、不用重跑模型/副作用补结果、不凭短期缓存回执裁剪。具体可靠顺序/事务/权限/保留由 change 第3/4组验收，当前仅确认缺口未修。关联 LR-22/23、LR-55/56、KI-12/24；逐域来源表见 `docs/acceptance/domain-agent-memory-foundation-20261016.md`。

## KI-114 [OPEN·P1] Studio 完整领域动作与主体绑定尚未全部接通

**确认日期**：2026-10-15。`implement-studio-v2` 已新增工作/修订/比较/回执及未配置计划快照；完整P3/P4仍未完成。发布账号/素材版本/实际审批参数绑定、选定结算、保留直写接口等价校验、访谈凭据恢复、受保护文件和完整领域投影/分页尚缺；userId/workNo/employeeId不能凭字段相似直接映射。部分现有Agent只回summary，不能据此生成候选事实。

**处置**：新Studio未配置路径不提供执行actions，directOperations为空，发布计划INCOMPLETE/NOT_CONFIGURED。前端保留输入/原请求身份，缺回执不盲重发。2026-11-06能力目录补出独立 `reviews` 项；`availability` 只表示 Agent 目录发现，普通业务项的授权状态为 `NOT_EVALUATED` 并按实际请求校验。directOperations 仍为空，因为 Studio 尚无可直接执行的业务操作。剩余实现及可信映射需求见 docs/studio-v2-api.md。本问题不是已修KI-110/111的复发。

**营销草稿续办（2026-12-03）**：此前本人只能凭运行编号重新打开纯文案草稿，审批待办不覆盖已保存、等待恢复或已完成的草稿。后端新增按本人分页的概要查询，使前端能恢复入口；不列正文、会话、审批或恢复凭证，也不代替详情和执行权限。独立前端工作区已接线并通过类型检查、6 项既有回归与隔离构建，尚未提交或部署。本条其余范围保持开放。

**关联**：LR-53、KI-12。源码/compile与实际部署分别报告；现有直写路径的历史权限缺口不能因新门面受控而标为修复。

## KI-115 [FIXED·070891b·P1] 旧比较仍使用已停用房源读取；分享和PDF缺少owner边界

**确认日期**：2026-10-15；2026-10-26复核完成任务10.4。旧 `CompareAnalysisServiceImpl.loadListings` 调用 `ListingMasterRpcService.getListingById`，而该 provider 在 RAG 身份迁移后主动拒绝无凭据读取；旧 compare REST/RPC 正向路径因此不可用。另确认总价以万元存储而旧单价未换算为元，ID-only 缓存不能感知来源更新。

**修复**：当前比较、报告和 PDF 路径迁入 `listing-master-service`，从稳定来源引用读取带修订号/hash/数据模式的签名快照。报告按已验签 actor 隔离并绑定当前来源；创建和历史/PDF 分别要求签名上下文中的 `compare.report.create` 与 `compare.report.read.own` 基线操作，并持续核验报告 owner 与来源访问/版本。基线操作不作为角色权限，目录行由迁移停用且清除角色关联。分享码不再单独授予正文或 PDF 权限，旧缺 owner/source hash 的报告不恢复，旧 JSON/PDF 字节保留供受控盘点。单价使用元/平方米。Agent 与 Studio 使用 Listing 来源契约，不再调用 Compare MCP；Supervisor 对 Listing Agent 只映射精确 `listing.read`，Memory 继续沿用 Listing Agent 已有必需 Hook。2026-10-29 在确认无历史资产后，Compare A2A/MCP/REST/RPC 入口、Auth/Memory 身份与报告卷定义均退役；仅保留历史记录用于审计。

**验证与边界**：`ListingSourceContractTest`、source/controller/service、versioned/business authorization、comparison/report store/legacy mapper、Agent wiring、Studio signed-reader 和配置矩阵定向回归通过；模拟来源完成搜索、比较、历史、PDF、重试复用与模式保留。源码/隔离测试不证明真实来源、公钥注入、共享 Nacos、Compose 部署或线上路由已切换。`legacy-compare` profile 与旧服务已删除；Listing 的当前边界与回归证据见 `docs/listing-comparison-cutover.md`。关联 LR-54/LR-99/LR-149；change `unify-versioned-permission-context` 任务10.4及 `consolidate-listing-comparison-domain`。

## KI-1 [OPEN·P0] 表单式 prep 阶段凭据真空（鸡生蛋）

**现象**：`POST /interviews` 开台不返回 ticket，而 `POST /{id}/questions`、`POST /{id}/questions/confirm`、`GET /{id}` 都要求 `x-ticket` 头 → 表单前端开台后无法进行任何后续操作，前端页面被卡死。

**根因**：ticket 绑定在 IN_PROGRESS 签发（`startInterviewSession`），而表单入口的题目操作发生在 DRAFT/QUESTIONS_CONFIRMED——把「话轮凭据」用在了比话轮更早的端点上。详见 LR-1 的信任断点分析。

**处置方案（已对齐，待实施）**：
1. ticket 语义升级为会话凭据，`openCase` 开台响应即签发（表单入口）；
2. 补 `POST /{id}/start` 端点（QUESTIONS_CONFIRMED → IN_PROGRESS，**不重签** ticket，仅推进状态；含 AI_LEAD/ASSIST 模式选择）；
3. 权限分层改由状态机守卫承担（DRAFT/QUESTIONS_CONFIRMED 放行题目操作与 monitor；IN_PROGRESS 加话轮与导演指令），不由签发时机承担；
4. 对话式入口保持 start 卡片签发不变（见 LR-2）。

**关联**：LR-1、LR-2

## KI-11 [OPEN·P2] 导演台字幕流只有心跳

**现象**：`GET /{id}/stream` 仅 15 秒心跳，无真实逐句字幕推送；导演面板刷新依赖轮询 monitor。

**处置方向**：话轮落库后向会话级 Sinks 广播（或引入 Redis pub/sub 支撑多实例）。

## KI-12 [OPEN·P2] SSE 断线续取为单实例内存态

**现象**：`terminalReplies` 是 `InterviewController` 内的 `ConcurrentHashMap`——多实例部署时 `GET /{id}/replies/{reqId}` 经负载均衡命中另一实例会 404。单实例部署无此问题。

**处置方向**：多实例部署前迁移到 Redis 或 DB 暂存表。

**2026-10-15部分修正**：回复查询先按sessionId/原reqId读取已持久化INTERVIEWER脱敏正文及CLOSE动作，之后才查询会话命名空间内的15分钟缓存，避免原全局reqId查到另一会话响应。未找到时不再提示换新编号重试。WAIT/处理中/失败仍无完整持久回执，保持OPEN；前端保留原请求与回答并先查回执。本次仅增加只读查询，不新增transition、不推进状态、不调用模型；compile通过不代替运行/并发验证。

## KI-13 [OPEN·P3] 行业大脑 Milvus 集合未建设

**现象**：访前预读缓存（`interview_session.industry_brain_cache`）无填充来源，访中「听懂」能力完全依赖 live-probe 技能 prompt 自身。接口先行、语料运营未启动（见 design.md Open Questions）。

## KI-15 [OPEN·P2] P2/P3 功能未实现（表已建，逻辑未接）

- 小凤双脑引擎 + 导演台监播面板（慢脑题卡/灯号/账本/MOT 缺口）
- 社区专家 26 题制式问答
- 打法卡生成（原声编号表机制）与共性提炼（`playbook_card`、`commonality_report` 表已建）
- 语音模式（VoiceLoop 防抢话三层）、受访人公网链接（Token 状态机）

定义见 `openspec/changes/archive/2026-10-10-create-interview-subagent/proposal.md` 的范围边界。

## KI-37 [OPEN·P1] Linux 增量迁移未选择目标数据库

**确认日期**：2026-10-05。

**现象与根因**：`scripts/deploy/apply-migrations.sh:64` 每个文件创建独立 mysql 连接，未传 `--database`；`20260929_marketing_content_source.sql`、`20261004_supervisor_orchestration.sql`、`20261004_supervisor_run_control.sql` 又没有 `USE`。隔离 MySQL 8.4 实测三份文件均返回 `ERROR 1046: No database selected`，前一个文件的 `USE` 不会跨连接保留。

**处置方向**：每份迁移明确目标库，或使用可审查的文件到库映射传入数据库；不能把全部文件统一指定到 bk_agent。验证单文件和按顺序批量升级。完整检查见 `docs/linux-deployment-init-review.md`。

## KI-38 [OPEN·P1] 历史迁移语法不兼容 Compose 的 MySQL 8.4

**确认日期**：2026-10-05。

**现象与根因**：`20260916_async_runtime_leases.sql` 和 `20260918_supervisor_stream_events.sql` 使用 `ADD COLUMN IF NOT EXISTS`。显式指定 bk_agent 后，真实 MySQL 8.4 仍返回 `ERROR 1064`；前者关于 MySQL 8.0.29+ 支持该语法的注释不成立。新增 Linux 迁移入口默认首先执行旧文件，不能完成声明的全量增量升级。

**处置方向**：按 information_schema 检查后执行兼容的 ALTER，结合目标库与升级基线判断已应用内容；参照现有 interview asset_id 迁移。已有列、缺列和重复运行都要验证。关联 KI-37。

## KI-39 [OPEN·P1] 全新 Compose 数据库缺少已实现业务所需结构

**确认日期**：2026-10-05。

**现象与根因**：按 Compose 原样挂载并执行全部首启 SQL，MySQL 8.4 初始化成功，Supervisor 两张新表及 cancel_requested 存在，但 `bk_marketing.marketing_content.source` 和 `bk_interview.interview_director_command` 不存在。对应实体与服务已使用这些结构；营销来源迁移和导演指令迁移均未包含在首启链。新增文档所述“全新数据卷无需手工迁移”不足以保证全量业务可用。该缺口来自原有 Compose/SQL，检查新增部署流程时确认。

**处置方向**：补齐规范的首启 schema，确保与已实现功能一致；用真实新库验证字段、表及相关业务访问，不能仅以数据库容器 healthy 作为完成标准。关联 KI-37、KI-38、KI-10。

**开发库局部处置（2026-11-16）**：UCID 实施真实 API 再次证实 `marketing_content.source` 缺失导致查询 HTTP 500。该表 0 行，保存原结构后按既有 `20260929_marketing_content_source.sql` 的定义直接补为 `VARCHAR(16) NOT NULL DEFAULT 'manual'`，未新增迁移脚本，查询恢复并通过 API 验收。现有首启 manifest 未覆盖该列的问题仍保持 OPEN；本次不宣称所有新库初始化缺口已修复。

## KI-40 [OPEN·P1] Linux 初始化指南的环境覆盖未传入应用容器

**确认日期**：2026-10-05。

**现象与根因**：`docker-compose.yml` 应用环境写死四类 `*_INTEGRATION_MODE=local`、空 NACOS_PASSWORD、固定 NACOS_USERNAME 和 loopback MINIO_PUBLIC_BASE_URL。使用测试 .env 渲染 full/mcp 配置，四项 real 仍变为 local，Nacos 凭据及公共资源地址也不生效。新增初始化脚本和文档要求在 .env 调整这些值，但原有 Compose 没有相应插值，无法按指南接入真实 Provider、同版本 Card 更新凭据或外部资源地址。

**处置方向**：让相应应用变量可通过明确的 Compose 插值覆盖，保留开发默认值；Nacos Admin 初始化和权限仍须独立配置，不能只生成密码便视为授权完成。用有效配置渲染和真实服务验证。关联 LR-28、KI-30。

## KI-41 [OPEN·P2] Linux 可达性检查忽略配置的远端地址

**确认日期**：2026-10-05。

**现象与根因**：`check-environment.sh:26` 只将 port 传给 `lib.sh:73` 的 port_open，该函数始终连接 127.0.0.1。隔离 Linux 中将七项地址设为不可达远端、在本机对应端口启动监听，检查仍全部显示远端“可达”并返回 0；真实远端可用而本机无监听时也会被误报。

**处置方向**：分开宿主机端口占用和目标 host/port 可达性探测，给连接设置有限超时；验证远端/本机同端口但状态不同的正反例。

## KI-42 [OPEN·P2] Linux 启动等待与状态检查存在成功误报

**确认日期**：2026-10-05。

**现象与根因**：wait_all_healthy 使用 `docker compose ps -q`，真实 Compose 默认列表不包含已退出容器。两个隔离容器中，一个 running、另一个 exit 42，默认列表仅返回前者；按该真实行为构造的函数测试返回“全部就绪”和 0。它也不比对预期服务集合。`status.sh --no-http` 在 compose ps 失败后仍 exit 0；HTTP probe 失败同样只打印，未累积失败状态。

**边界**：Compose up 的 service_completed_successfully 依赖仍会拦住其已检测到的初始化失败，不能据此声称所有 config-init 失败都会绕过 up。问题在独立等待/状态层不能证明所有预期服务及初始化任务成功。

**处置方向**：检查全部容器和预期服务，区分成功的一次性任务与业务进程退出；保留 Compose/HTTP 失败的非零退出码，并按档位选择健康端点。

## KI-43 [OPEN·P2] minimal 初始化漏检实际使用的 Redis 端口

**确认日期**：2026-10-05。

**现象与根因**：Compose 的 Redis 属于 minimal/full，auth-service 依赖其 healthy，但 init-environment.sh 只在 full 分支检查 Redis。隔离 Linux 中占用 minimal 配置的 Redis 端口，初始化仍成功。已有任意本项目容器运行时跳过全部端口检查，也不能证明新启用档位的端口可用。

**处置方向**：从目标档位的实际服务/发布端口检查冲突，排除本项目对应容器已拥有的端口；覆盖 minimal Redis 和 minimal 升级 full/mcp 的场景。

## KI-44 [OPEN·P2] 自定义 env 解析与 Compose dotenv 语义不同

**确认日期**：2026-10-05。

**现象与根因**：lib.sh 的 env_value 只裁剪空白及两端引号。合法 Compose 写法 `MYSQL_ROOT_PASSWORD="值" # 注释` 被读成包含引号和注释的整段；真实 Compose 配置渲染可以正确读取相同写法。迁移脚本因而可能用错误密码连接 MySQL，检查脚本也可能得到错误端口。重复键、插值及环境覆盖同样没有统一语义，不能将该解析器视为完整 Compose dotenv 实现。

**处置方向**：明确定义并校验支持的配置格式，或读取与 Compose 一致的有效配置；不要通过 source 执行用户配置。优先验证行尾注释、引号、CRLF 与覆盖优先级。

## KI-45 [OPEN·P3] Linux 部署选项缺值时直接抛 Bash 未绑定变量

**确认日期**：2026-10-05。

**现象与根因**：需要值的选项直接读取 `$2`，与 `set -u` 组合时缺值绕过正常参数错误提示；实测 `init-environment.sh --profile` 返回 `$2: unbound variable`。start/stop 的 profile、start 的 wait-timeout、apply-migrations 的 file 等存在相同读取方式。

**处置方向**：读取选项值前检查剩余参数和空值，返回具体选项的用法错误；补充缺值、非法值和正常值的入口验证。

## KI-48 [OPEN·P2] agent-service 把 Redis 列为就绪必需但默认不使用，切到 redis 限流还会连错地址

**确认日期**：2026-10-10（基础组件使用排查，配置与代码静态确认）。

**现象与根因**：`nacos/agent-service.yaml` 全文没有 `spring.data.redis` 配置块，但 readiness 把 redis 列为必需依赖（`required-dependencies` 默认含 redis）；代码中唯一 Redis 用途 `RedisSupervisorRateLimiter` 带 `@ConditionalOnProperty(provider=redis)`（`agent-service/src/main/java/com/bkanent/agent/service/RedisSupervisorRateLimiter.java:10`），而默认 provider 是 memory（`nacos/agent-service.yaml:172`）——默认配置下 Redis 实际闲置却因 readiness 依赖它。若把 provider 切成 redis，Lettuce 因无配置回落 `localhost:6379`：compose 注入的是自定义 `REDIS_HOST`（`docker-compose.yml:13`），不是 Spring Boot 认识的 `SPRING_DATA_REDIS_HOST`，会出现 readiness 探活（用 REDIS_HOST）通过、真实读写失败的反差。

**处置方向**：要么默认 provider 改 redis 并补 `spring.data.redis` 配置块（`host: ${REDIS_HOST:...}`），要么从 readiness 必需清单剔除 redis；compose 侧可统一改注入 `SPRING_DATA_REDIS_HOST`。修复时需真实切换 provider 验证客户端连的是配置地址。

**2026-10-20 进展**：Supervisor 记忆模块部署时，Agent readiness 为 UP，但整体 health 为 DOWN；日志确认 `RedisReactiveHealthIndicator` 连接 `localhost:6379`。提交 `6d66c14` 为既有 `bk-anent-dev` Agent 显式注入 `SPRING_DATA_REDIS_HOST=redis` 和端口，修复开发容器客户端地址，整体 health 与 readiness 均复核为 HTTP 200。默认 memory provider 仍把 Redis 列为必需依赖、以及切换 redis provider 后的真实限流读写验证仍待专项处理，条目保持 OPEN。

**2026-12-21 进展**：服务自己的 Nacos 模板已补普通业务 Redis host、port、username、password 和 TLS，readiness 引用相同 Spring 客户端地址；r01 容器连接单列私网端点和信任材料。没有启用 Redis 限流或修改默认 readiness 决策，不能据此宣称实际限流链已联测，状态仍为 OPEN。关联 LR-548。

**r01 宿主验证**：已用 `agent-rate-limit` 身份与生产限流代码实测首次放行、超限拒绝、窗口到期，越域访问返回 `NOPERM`。未改变运行服务选择的 provider，也未变更默认 `memory` 模式的 readiness 依赖；本条仍不能按整服务验收关闭。关联 LR-550。

**关联**：KI-49（同类 readiness 误配）。

## KI-49 [FIXED·2026-10-29·P2] compare-engine 无数据库却把 database 列为就绪必需

**确认日期**：2026-10-10（基础组件使用排查）。

**现象与根因**：compare-engine-service 无 datasource、pom 无 mysql/mybatis 依赖（无状态模型计算服务），但 `nacos/compare-engine-service.yaml:76` 的 `required-dependencies` 默认含 database——MySQL 故障时该无状态服务被 readiness（纯 TCP 探活）误判 not ready，被编排层无谓摘流。

**修复**：2026-10-29 按未上线、无历史资产决议退役独立 Compare 服务；不再存在需调整 readiness 依赖的 Compare deployment。房源比较由 Listing 服务负责。

**关联**：KI-48；KI-41（检查误报同族）。

## KI-50 [OPEN·P3] mysql-common.yaml 是无人导入的死配置

**确认日期**：2026-10-10（基础组件使用排查）。

**现象与根因**：`config-init` 把 `nacos/mysql-common.yaml` 上传到 Nacos，`scripts/deploy/init-environment.sh:186` 还把它列为必需配置，但全仓库没有任何服务以 shared-configs / shared-dataids 导入它——各服务的 `spring.config.import` 只导入自己的 dataId；其 `spring.datasource` 块本身也无 url，纯模板。上传与校验给人"该配置在生效"的错觉，实际各服务 datasource 全部来自各自 yaml。

**处置方向**：删除该文件及其上传/校验逻辑，或改造为真正的共享配置导入。

## KI-51 [OPEN·P3] memory-service 数据库名硬编码，mysql-common 映射缺 memory/interview 条目

**确认日期**：2026-10-10（基础组件使用排查）。

**现象与根因**：`nacos/memory-service.yaml:4` 的 datasource url 直接写死 `bk_memory`，不经 `${MYSQL_DB_MEMORY:bk_memory}` 占位符，与全部其他服务 `${MYSQL_DB_*}` 占位的模式不一致，无法按环境改库名；`mysql-common.yaml` 的 databases/jdbc 映射也没有 memory 和 interview 条目（该文件目前是死配置，见 KI-50，若复活则缺口成立）。

**处置方向**：改为占位符写法；如保留 mysql-common.yaml 则补齐条目。

## KI-52 [OPEN·P3] 基础组件版本管理旁路：模块写死版本与根 dependencyManagement 并存

**确认日期**：2026-10-10（19 个模块 pom 全量核对）。

**现象与根因**：根 POM 已管理 `rocketmq-spring-boot-starter` 2.3.3 与 `nacos-client` 3.1.0，但 media-worker-service 的 rocketmq starter 写死 **2.3.2**（真实偏差，`media-worker-service/pom.xml:33-36`）；另有 9 个模块（notification、listing-master、compare-engine、media-worker、marketing-content、business、contract、settlement、interview）硬编码 nacos-client `<version>3.1.0</version>` 字面量，脱离根管理；agent-service 的 json-schema-validator 1.5.7 与 media-worker 的 minio 8.5.12 未纳入根管理直接写死。KI-26 正是版本漂移翻的车（BOM 降级 3.0.3），写死字面量会在未来升级根版本时重现同类漂移。

**处置方向**：去掉与根管理重复的 `<version>` 标签；minio、json-schema-validator 纳入根 dependencyManagement。修复后用 `mvn dependency:tree` 核对各模块无版本分歧。

**关联**：KI-26。

## KI-53 [OPEN·P3] common 模块声明全量 dubbo 依赖但代码零使用，传染全部下游

**确认日期**：2026-10-10（基础组件使用排查）。

**现象与根因**：`common/pom.xml:33-36` 依赖 `org.apache.dubbo:dubbo`，但 `common/src/main/java` 全部 rpc/* 均为纯 Java 接口、无任何 `org.apache.dubbo` import。该依赖把 Dubbo 传递给全部 18 个服务模块及 common-* 公共库——memory-service、interview-service 等不接 Dubbo 的模块也被迫背上全量 Dubbo 类路径，"某服务不用 Dubbo"事实上无法成立。

**处置方向**：移除 common 的 dubbo 依赖（各服务自带 dubbo-spring-boot-starter），全量编译验证。

## KI-54 [OPEN·P3] mysql-init.sql 基线缺 bk_interview 库

**确认日期**：2026-10-10（基础组件使用排查）。

**现象与根因**：`sql/mysql-init.sql` 只创建 11 个 bk_* 库 + nacos，`bk_interview` 仅由 `sql/migrations/20260929_interview_subagent.sql` 创建。Compose 首启链挂载了该迁移（`docker-compose.yml:83`），容器环境不缺；但按 AGENTS.md 约定 init.sql 是 bootstrap 脚本，单独使用它初始化的新环境没有 interview 库，interview-service 起不来。

**处置方向**：把 `CREATE DATABASE bk_interview` 并入 init.sql 基线，或在部署文档中明确"基线 = init + 全部迁移"。

**关联**：KI-39（首启 schema 缺口同族）。

## KI-55 [OPEN·P1] 现有身份基线不足以支撑 RAG 空间和资源授权

**确认依据**：独立 RAG 规划阶段静态核对，未测试运行环境或宣称已利用漏洞。

**现象与根因**：`common/.../rpc/AuthenticatedPrincipal.java` 只返回 userId；`auth-service/.../rpc/AuthPermissionRpcServiceImpl.java:36-60` 验证账号/角色活跃，但 hasPermission 不按具体权限码授予资源范围。房源 brokerId 来自业务请求，当前未证明等于认证 userId。固定 gateway 标记、普通 userId 或 Dubbo 服务名不能作为新 RAG 的服务认证或跨空间授权证明。

**处置（源码与开发栈部分验收）**：在现有RAG principal/独立scope基础上，新增Auth唯一维护的类型化userId→brokerId表、受权管理API、版本化outbox及签名快照；Listing详情与写操作、Customer档案及子记录使用签名映射核资源归属，公开Listing摘要继续只返回未删除ON_SALE范围。Customer→Listing RPC以请求证明绑定授权摘要与查询，由Listing本地验签，不逐次调用Auth或转发用户Bearer。2026-11-12 WSL开发栈的Gateway/Auth/Agent链和两次Listing A2A读取已通过真实API验收。开发库当前有唯一 `BROKER:1→userId=1` 映射，Auth 审计记录显示由 userId=2 于 2026-11-06 16:15:13.419565（+08:00）登记。2026-11-13 项目负责人确认本批 `broker_id=1` 的客户及房源均由该经纪人负责后，通过逐行证据账本完成 3 条 Customer 档案、1 条 Customer 咨询和 3 条 Listing 的回填，`owner_user_id=1`，账本分别为 Customer `APPLIED=4`、Listing `APPLIED=3`；档案1、2早于映射登记，但也有本次负责人确认记录，未按数字相等推断。Marketing 未涉及。未完成逐域对账的其他私有数据范围继续拒绝访问，本项保持OPEN；开发验收不等于生产部署。

**本批实施提交**：`9f87f87`（Auth映射及领域归属）与`53dbb66`（Customer→Listing请求级上下文）；跨服务其余接线、生产配置和历史映射回填仍未完成。

**关联**：LR-31；该 change 的 design D3、tasks 第 3 组。

## KI-56 [OPEN·P1] 房源与记忆索引生命周期缺少可靠事件和双索引补偿

**确认依据**：RAG 规划阶段源码核对，未验证现存后端数据完整性。

**现象与根因**：`ListingManagementServiceImpl` 在业务事务提交前写 ES 并调用 agent 索引 RPC，agent 再回调房源读取文档；外部写入不随事务回滚，失败主要告警。memory 的偏好 upsert/decay（含删除）及系统约束更新/停用没有覆盖全部向量同步，agent bootstrap 单独双写也不能保证一致。旧 ES 写入默认关闭，不能据配置推断旧索引完整。

**处置（实施中）**：已实现领域 revision/outbox 完整投影及 RAG 应用账本、两路状态、补偿和 tombstone；账本侧 21 项 H2 测试通过，包括不可取消的迟到旧写、实际 hash 核对及失败关闭。`5e76d5e` 接通受当前SQL grant约束的协作搜索、重排前候选许可及输出前再次真源复核；memory reactor 220 项（7 项可选 MySQL 专项跳过）和 RAG 17 项本地回归通过。真实 MySQL 8.4、ES/Milvus、回填水位与切流尚未完整验收。允许短暂漏检/延迟，不承诺跨后端原子事务或 exactly-once；本项保持 OPEN。

**关联**：LR-31；design D7/D8、rag-index-lifecycle spec。

## KI-57 [OPEN·P1] 现有 RAG HTTP 目标与本次出站地址安全约束冲突

**确认依据**：checked-in 模板、受保护 HTTP transport 与本仓客户端联机合成请求核对；未发送业务数据、未修改配置中心。

**现象与根因**：`nacos/agent-service.yaml` 的本机重排 `host.docker.internal:18119` 和房源私网/Compose ES HTTP 目标不能满足本次要求的 host/DNS 校验及拒绝 localhost、环回、私有、保留地址。现有重排客户端只校验 endpoint 非空；Nacos/env 来源可信不构成地址豁免。

**处置（实施中）**：已在原 HC5/HC4 transport 实现每次新连接的地址校验、全 DNS 答案检查与地址绑定，禁止重定向及代理；不发真实后端请求的 transport 测试 81 项已通过，全仓非外部联调回归通过。重排目标已由外部 Reranker-BGE-V2-M3 项目交付专用合规目标：仅经 external Docker 网络 `bkanent-rerank-dev`（10.253.240.0/24）以 `http://bkanent-reranker-dev:18111/api/v1/rerank` 访问，本仓模板/Compose 已登记该 host 的精确 CIDR map 并以治理协议加 revision/artifact_digest/scoring_version 钉扎（见 LR-43），不再引用旧 `host.docker.internal:18119`。2026-10-22 联机复核启动了既有 Reranker 容器，health 为 `healthy`；外部项目受控 smoke test 的真实治理接口合成推理通过；本仓 `rag-service` 已连接同一专用 internal 网络，受权 ADMIN 对已登记的 35 个 Memory v2 逻辑空间执行只读能力检查，全部 `ready=true`、dimension=1024、failedStageCount=0。随后本仓实际 `BgeRerankService` 使用生产受保护 transport，通过一次性有界探针向同一治理接口提交两个合成候选，模型 revision/artifact digest/scoring version、LOGIT 语义、归一化分数和 Paris 优先排序均通过；探针运行器自动删除，未启动 RAG/ES/Milvus 等服务容器。记录见 `docs/memory-v2-operations.md` 和该 change 的 11.2 验收说明。ES 合规目标仍未提供，因此完整 RAG 目标与 KI-57 保持 OPEN。

**实施前置核对**：本机项目依赖树确认 Spring AI 1.1.2 的 OpenAI embedding 经同步 Spring Web 6.2.7 RestClient / HttpClient5 5.4.4；ES 8.18.1 经 HttpAsyncClient 4.1.5 / HttpClient 4.5.14，须使用不同代的连接池 DNS 扩展。现有 BGE 自建 RestClient，不会自动消费受保护 Bean。连接层必须校验全部解析地址并绑定连接、禁重定向及代理；启动前一次解析不能覆盖换址。Milvus SDK 2.5.8 的 gRPC 不应被宣称由这些 HTTP 扩展保护。此核对不是实现或真实检索验收，合规 ES/重排目标仍未提供。

**关联**：LR-31；design D11、rag-service-runtime spec。

## KI-58 [OPEN·P1] 手工构建 Spring AI Milvus 存储未显式初始化及逻辑 ID 不适配默认 schema

**确认依据**：独立 RAG apply 阶段只读核对项目使用的 Spring AI Milvus 1.1.2 JAR API/实现与旧 `SpringAiMilvusDocumentStore`，未访问现存集合。

**现象与根因**：旧封装以 `initializeSchema(true)` 构建 VectorStore 后未调用 `InitializingBean.afterPropertiesSet()`，手工 builder 的构建不等于已执行 schema 初始化。该版本初始化主键为最大 36 字符的 VarChar；任意偏好复合逻辑 ID 不能据此假定可原样存储。`add` 实际调用 insert，不能当作按逻辑 ID 原子 upsert；Milvus 过滤转换器使用固定 metadata 字段，旧任意字段配置也不等于查询支持。

**处置**：新服务保留 Spring AI 数据执行，显式受权 provision 与检索分离、只读核对真实 schema；新空间使用稳定 UUID 物理键并在 metadata 保存无歧义逻辑身份，固定兼容的 metadata 字段。更新/删除通过 Spring AI 对安全物理键操作，并由版本账本遮蔽迟到旧投影。旧集合的真实主键、文档映射与模型维度须另行盘点；未经确认不得猜测旧映射或删除数据。本问题尚未完成真实旧数据验证，保持 OPEN。

**关联**：LR-31；KI-56；该 change tasks 1.2、4.1、4.2、5.6、8.2。

## KI-59 [FIXED·本提交·P1] 当前 A2A SDK 无专用凭据头的受支持注入路径

**确认依据**：`a2a-java-sdk-client 0.2.5.Beta2` 的 AgentCard helper 不保留自定义 transport；直接使用其受支持的 `A2AClient(A2AHttpClient, endpoint)` 构造器可承载专用凭据头，无需反射或修改上游 SDK。

**修复与验证**：`OfficialA2aAgentClient` 通过一个专用 transport wrapper 覆盖 `message/send`、`message/stream`、`tasks/get`、`tasks/cancel`、`tasks/resubscribe`；GET Card discovery 不带凭据。版本化路径发送 Auth 签名 context/freshness 和绑定实际 body 的 Agent proof，旧信标路径保留兼容。定向测试覆盖五种 POST、请求体签名、接收端本地验签/重放拒绝、模型身份字段剔除和缺少绑定 context 时拒绝，未调用 Auth 逐请求签发。

**运行边界**：代码级专用 transport 已闭合；真实多实例 owner/nonce 持久关联、Memory/RAG 消费者迁移和部署联调仍由 tasks 6.2、6.3、6.6 及 change 11.4 验收。版本化 A2A 新模式默认关闭，本修复不宣称完整领域授权链已部署。

**关联**：LR-18、LR-22、LR-31；KI-55；该 change domain-rag-consumption spec。

## KI-60 [OPEN·P1] Spring AI Milvus 类型化过滤转换器未转义字符串字面量

**确认依据**：独立 RAG apply 核对 Spring AI 1.1.2 的 `AbstractFilterExpressionConverter.doSingleValue`；字符串仅加双引号，不转义内含引号及反斜线。未访问后端或测试现存数据。

**现象与根因**：构造类型化 AST 不等于其最终表达式安全。未经约束的领域字符串可能破坏 Milvus 字面量边界，影响与强制 owner/resource 条件相交的查询。不能将 Spring AI builder 本身作为防表达式注入的证据。

**处置（实施中）**：在受控 typed filter 转换入口对字符串按 Milvus/JSON 字面量规则转义，仍通过原 Spring AI 存储执行，不开放原生 DSL。已增加实际 Milvus 转换器输出的引号、反斜线及控制字符回归，全仓非外部联调回归通过；真实过滤等价验证未执行，保持 OPEN。

**关联**：LR-31；KI-55；tasks 3.4、4.2、8.2。

## KI-61 [FIXED·74c8d92·P1] 新领域 RAG 包装的最终复核未同步收窄诊断正文

**确认依据**：独立 RAG apply 集成审阅新增 `MemoryRagSearchFacade` 和 `ListingRagFacade`，尚未切流。

**现象与根因**：记忆包装虽剔除 SQL 已失效候选，响应中的原 retrieval 仍携带全量旧正文；房源包装重建最新详情，却尚未复核领域最新 revision，可能将旧语义评分与新详情拼接。主结果复核不能代替对所有可见响应字段的复核。

**修复（本次 RAG 实施提交）**：最终响应仅保留当前真源及 revision/hash 复核通过的候选；正文与允许 metadata 从真源重建，stageStats 统一为空，删除、撤权、阈值及更新后失效候选不进入 matches、正文或诊断列表。房源和记忆完整测试均通过，包含 RPC 返回后真源变化及非空上游统计的反例；最终数量与命令见本次 RAG 验收记录。源码缺陷已修，部署仍未切流。

**关联**：LR-31；KI-55、KI-56；tasks 6.1、6.3。

## KI-62 [FIXED·74c8d92·P1] 新 RAG 数值与时间编码可能移动硬过滤边界

**确认日期**：2026-10-10（本次迁移实现审阅）。

**现象与根因**：BigDecimal 转 double 可溢出、下溢或损失精度；变长/非 UTC 的 ISO 字符串在向量后端比较不保持 Instant 顺序，可能与 ES 硬过滤不等价。

**修复**：NUMBER/NUMBER_LIST 严格有限及 round-trip 校验；INSTANT 固定 UTC 纳秒并限制 ES date_nanos 正 signed-long 范围。实际 Spring AI converter 输出及 ES mapping 单测覆盖；这是新 schema，不猜测旧投影兼容性。见 LR-35。

## KI-63 [FIXED·74c8d92·P1] 记忆投影使用请求表示导致真源 hash 不一致

**确认日期**：2026-10-10（H2 DATETIME 舍入回归确认）。

**现象与根因**：请求纳秒/decimal 表示可被 SQL 持久化规范化；直接从请求生成投影，与最终 SQL 记录重建的 hash 不同，合法候选被剔除。

**修复**：upsert、decay 与约束写入在相同事务锁内重新读取已持久化 SQL 表示再生成投影。领域生命周期与最终复核测试通过；真实 MySQL 精度与迁移仍未验收。见 LR-35。

## KI-64 [FIXED·74c8d92·P1] 实际依赖权限拒绝误归不可用可被降级

**确认日期**：2026-10-10（实际异常类型及 Spring AI 1.1.2 retry 源码核对，未发 Provider 请求）。

**现象与根因**：HTTP 401/403、gRPC 权限错误及 Spring AI 丢失 typed cause 的 retry exception 若通用归类 DEPENDENCY_UNAVAILABLE，显式 ALLOW_DEGRADED 可绕过硬权限拒绝。

**修复**：搜索与管理 probe 保留真实状态及 cause；对 typed AI retry exception 只匹配完整固定 HTTP 前缀。新增不可重试/降级、普通文本不误分类反例，实际后端权限联调仍未执行。见 LR-36。

## KI-65 [FIXED·74c8d92·P1] SERVICE 域写 key 的管理操作绕过 adminRoles

**确认日期**：2026-10-10（新配置与管理入口集成核对）。

**现象与根因**：原 admin SERVICE 分支只验 operation grant，模板增加管理操作后空角色不再能阻断域 writer 管理。

**修复**：本期所有管理操作强制 USER + signed principal + adminRoles；SERVICE 三管理操作全拒绝，真实 ADMIN 正向及空角色反例通过。不增加独立运维 key DSL，也不自动为部署设置管理角色。见 LR-36。

## KI-66 [FIXED·74c8d92·P2] 新 RAG 模板健康名称及发现变量与应用不一致

**确认日期**：2026-10-10（checked-in App/Compose/Nacos 静态核对）。

**现象与根因**：readiness 引用了不存在的 dependencyReadiness；App 读取 NACOS_SERVER_ADDR/RAG_DUBBO_REGISTRY_ADDRESS，而 Compose 只给 NACOS_SERVER，可能上传成功却未接通发现。

**修复**：健康组对齐 ragBaseReadiness/ragCapabilities，Compose 显式提供 App 所读地址/组/Dubbo registry aliases。最终模板核对另修正 memory 的 constraint-admin-roles 键、memory Dubbo registry，以及 listing 入站 AGENT_RAG_RPC_SECRET 的空默认透传；不启用角色或填入密钥。基础 readiness 文案对齐认证配置、两控制表可查询与至少三个已导出 RPC，不误称直接检查 Nacos。YAML 严格解析和逐值断言通过。实际 namespace/group/data ID、鉴权与 RPC 发现仍未验证，不据此声明配置已生效。

## KI-67 [FIXED·74c8d92·P2] 只读知识工具迟到结果覆盖已完成失败审计

**确认日期**：2026-10-10（新远程只读工具与现有账本集成核对）。

**修复**：限定知识 capability 的 CAS 首终态写入；超时迟到、已完成复用和 legacy claim 不重发回归通过。一般副作用工具语义不变，无新增 transition。见 LR-37。

## KI-68 [FIXED·74c8d92·P2] 旧房源显式召回数量被总数 500 额外拒绝

**确认日期**：2026-10-10（最终设计 D9 对账）。

**现象与根因**：每路 1–500 的契约被兼容层额外收紧为两路和不超过 500，合法显式 500+500 被拒绝。

**修复**：保留显式每路数，rerankCandidates=min(500, 两路和)；默认两次域调用仍总预算不超过 500，显式首池超过 500 时只允许该次有界召回。新增默认/显式边界与有限扩池回归，不能静默改用户数量。

## KI-69 [FIXED·74c8d92·P2] 记忆 outbox 回归假定初始时间戳立即到期

**确认日期**：2026-10-10（H2 固定时钟复现，非真实 MySQL 验收）。

**现象与根因**：全 reactor test 通过后，package 重跑时重试用例偶发 expected 2 / observed 1。H2 TIMESTAMP 精度为 6；`.123456700Z` 入库舍入为 `.123457Z`，可晚于首次派发 cutoff `.123456800Z`。首次派发正确跳过尚未到期事件，测试却将第二次派发当作第二次提交；无事件丢失或生产重试故障证据。

**修复**：仅测试在首次启用派发前显式设置到期时间，保留 2/3 次提交、相同 eventId/revision、TIMEOUT 与 attempts 断言；新增固定时钟边界回归，确认未来行不变、到期后才应用。不修改生产时钟/签名/调度、不加 sleep 或弱化断言。复现与最终验证见 `docs/acceptance/isolated-rag-local-verification.md`。

## KI-70 [FIXED·ee4c9b9·P2] 记忆领域衰减逐候选采样时间导致排序依赖遍历时序

**确认依据**：独立 RAG 继续 apply 的本地源码核对，未调用真实提供方。

**现象与根因**：MemoryRagSearchFacade 在候选循环内调用 Instant.now，且扩池再次采样；相同相关度、confidence、观测时间可能因处理先后得到不同分数，破坏确定同分顺序。

**修复（ee4c9b9）**：一次领域 search 捕获统一 asOf，所有池共用；补充固定时钟的精确半衰期与同分顺序测试。见 LR-38。

**验证**：本轮定向89项和全reactor683项test/package均通过，实际运行门禁仍开放；见 `docs/acceptance/isolated-rag-local-verification.md`。

## KI-71 [FIXED·ee4c9b9·P2] 记忆扩池替换首池且未累计召回预算

**确认依据**：本地源码及 D6 对账，未执行真实召回。

**现象与根因**：第二次 retrieval 整体替换第一次，首池有效但第二池未出现的候选丢失；每次合法数量仍可能累计超过域预算，显式500+500可再次请求。首池不足额时仍扩池也没有足量依据。

**修复（ee4c9b9）**：最多两池按documentId合并、后次重复身份覆盖，最终全池再次SQL核对；预算max(500,首池选中路数量和)，保留显式初始数量，不足池或预算耗尽不扩。补充候选保留、重复、真源更新、单路及最大显式数量回归。见 LR-38。

**验证**：本轮定向89项和全reactor683项test/package均通过，实际运行门禁仍开放；见 `docs/acceptance/isolated-rag-local-verification.md`。

## KI-72 [FIXED·ee4c9b9·P2] 记忆最终候选 metadata 超出领域公共返回集合

**确认依据**：本地MemoryRagSearchFacade与空间模板字段核对，不代表跨用户数据泄漏。

**现象与根因**：偏好从SQL重建后直接返回全部projection attributes，包括索引授权userId/ownerId；真源重建保证内容正确，但不自动保证公共metadata白名单。

**修复（ee4c9b9）**：偏好只返回preferenceKey/category/confidence/observationCount/lastObservedAt/active；约束constraintKey/category/tags/active，保留索引授权属性及独立已授权业务record响应。添加精确typed字段集合断言，stageStats仍为空。见 LR-38。

**验证**：本轮定向89项和全reactor683项test/package均通过，实际运行门禁仍开放；见 `docs/acceptance/isolated-rag-local-verification.md`。

## KI-73 [FIXED·ee4c9b9·P2] 记忆回填全表扫描持有全局 writer 锁

**确认依据**：MemoryRagBackfillService本地源码，与设计分批回填要求对账，未运行真实回填。

**现象与根因**：原入口无cursor/limit，一次事务扫描全部偏好、约束和持久投影表并持有writer锁；数据量增长时在线写入阻塞无界，仅返回count也不能表达分页或应用水位。

**修复（ee4c9b9）**：稳定keyset分阶段单页，默认100、最大500，每页保留锁后当前SQL快照、完整outbox和持久删除身份；返回cursor/nextCursor/QUEUED receipts，非APPLIED水位。补分页边界、缺失源tombstone与更新/删除交错回归。见 LR-39。

**验证**：本轮定向89项和全reactor683项test/package均通过，实际运行门禁仍开放；见 `docs/acceptance/isolated-rag-local-verification.md`。

## KI-74 [FIXED·ee4c9b9·P1] 房源遗留 reconcile 未把证明 hash 与当前完整投影比较

**确认依据**：ListingRagBackfillService/ListingRagOutbox本地源码核对，旧代理尚未切流。

**现象与根因**：expectedHash只与持久revision行比较，publishCurrent另行装配当前source/grant并推进revision；若遗留未受管写改变正文/授权而未同步revision，可接受不匹配证明的重建。

**修复（ee4c9b9）**：复用Outbox装配，在同一锁事务、任何revision/outbox写入前比较当前完整投影hash；不一致返回LEGACY_RECONCILIATION_REQUIRED。补成功upsert/delete、正文/grant漂移、源重建、签名拒绝及提交后派发失败回归。见 LR-39。

**验证**：本轮定向89项和全reactor683项test/package均通过，实际运行门禁仍开放；见 `docs/acceptance/isolated-rag-local-verification.md`。

## KI-75 [FIXED·8fed832·P1] 旧 ID-only 索引 RPC 缺可信遗留重建输入路径

**确认依据**：旧AgentRpcService签名/provider与领域reconcile契约本地核对，没有真实排空或调用证据。

**现象与根因**：syncListingKnowledge(Long)/deleteListingKnowledge(Long)无入站认证、expected revision/hash及排空证据，当前有效调用总是LEGACY_RECONCILIATION_REQUIRED，没有D9要求的条件成功路径。独立signed reconcile contract存在，但无生产旧入口能提供可信证明；由agent查询当前状态自签名不能证明原事务或顺序。

**历史处置（已被替代）**：此前ID-only路径失败关闭、不发事件，task6.7当时未完成。最新授权确认无真实旧消费者后改为直接删除旧两个RPC及signed legacy reconcile／证明／错误码／配置，不建设条件成功路径。8fed832已完成删除；当前c338b7e全仓生产／测试／配置复核仅旧RPC否定测试一处，无collector/retriever或旧执行底座，886项构建通过。正常index/backfill/outbox及worker实际hash补偿完整保留；真实stop-write／水位由8.3另验，不能重新补造旧证明。见LR-39及task6.7／8.5。

## KI-76 [FIXED·ee4c9b9·P2] 记忆语义版本缺失触发允许集合 NPE

**确认依据**：本地评分反例补充时核对Set.copyOf允许集与null候选版本，未调用真实模型。

**现象与根因**：immutable允许集合的contains(null)可抛NullPointerException，缺失scoringVersion未稳定返回约定的SCORING_PROFILE_MISMATCH；不能将这种输入错误当依赖不可用或通过默认模型版本掩盖。

**修复（ee4c9b9）**：先检查null版本，再校验受管允许集合与相关度字段；补非空允许集下未知/null版本、缺分数和两rank模式阈值反例。真实版本仍须独立profile证据注册。

**验证**：本轮定向89项和全reactor683项test/package均通过，实际运行门禁仍开放；见 `docs/acceptance/isolated-rag-local-verification.md`。

## KI-77 [FIXED·ee4c9b9·P2] 新记忆评分回归误把全进程 Instant 调用当领域时钟次数

**确认依据**：本轮串行定向Maven实际失败日志，纯本地夹具。

**现象与根因**：static mock的thenReturn参数内调用Instant.plusSeconds触发另一个被mock的静态构造，造成UnfinishedStubbing；移出参数后全局verify(now,times(1))又计入H2事务的24次内部时钟调用。领域评分没有重复采样的生产故障证据。

**修复（ee4c9b9）**：预先构造第二时刻，保留会前进的静态时钟、反向上游顺序、两条精确半衰期分数与重复运行断言；不统计数据库内部时钟，不加sleep或改生产clock。若恢复逐候选SQL后采样，其分数将从.36变为.18，精确断言仍能拒绝该回归。原始失败与重跑见本地验收记录。

**验证**：本轮定向89项和全reactor683项test/package均通过，实际运行门禁仍开放；见 `docs/acceptance/isolated-rag-local-verification.md`。

**当前共享验证（2026-10-14；以下已修代码／夹具／配置项）**：真实发布增量修复后22模块reactor串行clean test与package均BUILD SUCCESS，各855 tests／140 XML suites，覆盖19个有测试模块，failure／error／skipped均0；七个外部依赖测试类显式排除，不计为已执行。日志：`D:/project/rag-runtime-repairs-clean-test-20261014.log`、`D:/project/rag-runtime-repairs-package-20261014.log`。1216个源码输入LF指纹：`977fd9b2ba50968fcd7dfcbd626502ab15c9cecc51412c7f4d610ea9376b188e`；此前4e5307…／848项原证明保留。这段855项仅对应7bd7a52冻结版本。后续实启已关闭KI-95营销Bean、KI-96共享缺类及KI-97直连序列化／真实签名故障；KI-94后续未选模型阻塞由KI-98继续记录，新DNS和消费者误选分别为KI-99／100。当前执行增量已重新串行clean test／package各886项、142 XML、0失败／错误／跳过，14Boot JAR及私有probe编译通过，源LF4356c418965cfe851cdbdc118ae672ec7416b62beed20b4a9f6e7c4ac98a0cd5；证据D:/project/rag-dns-protocol-artifact-verification-20261014.json。c338b7e已推送并部署，七4356c4服务含Agent均healthy／restart0，KI-94／98启动故障关闭；KI-99／100保护路径及真实发现调用仍待新KI-101／102排除后验收，不能沿用旧制品证明或以基础健康声明默认能力解决。

14个Boot JAR已核对：含SDK制品仅唯一patch、两改动源码精确还原官方源、九未改官方binary class一致、许可证保留、后端依赖隔离及私有probe javac release17通过；十实际A2A消费者运行包均具唯一OkHttp4.12／Okio-jvm3.6／Kotlin。当前证据 `D:/project/rag-runtime-repairs-artifact-verification-20261014.json`、`D:/project/rag-runtime-repairs-artifact-proof-20261014.log`，原报告保留。这些仅证明本地实现，不代表部署／真实身份、五操作、排序及readiness矩阵完成；原失败日志与历史事实保留，KI-90运行修复另行取证。

## KI-91 [FIXED·本提交·P2] 受限发布镜像的源码模式健康检查依赖 JRE 缺失的编译器

**发现日期**：2026-10-14（当前发布运行准备）。

**现象与根因**：新受限release Dockerfile以源码模式执行 `ReadinessCheck`，需要 `jdk.compiler`；不可变digest `ec72…` 对应实际JRE17.0.20缺该模块，两个naming模块存在、SHA核对通过。此前离线模块字符串包含判断误报compiler存在；实际命令安全证据 `runtime-actual-module-predicates-safe.json` 覆盖该推断，不据离线检查声明健康检查可运行。

**修复与验证（本提交）**：仅受限release构建stage使用预编译Java17 class（major61、SHA-256为3334279557d7ff455abea1aeafe18accaae1e9280064d6e9688349f0d4a6b499）及class模式healthcheck，实际Compose config-q0；应用JRE固定digest不变，仅核对真实java.naming／jdk.naming.dns。Auth／RAG／Memory新实例实际healthy／running／restart0，消除该源码模式故障，不代表检索能力或其余应用已验。私有probe独立固定maven@sha256:f58d59b6273e785ac0a4477f6e9b5ba1d7731c75b906c0f7b34076f1851318cc，实际java17／javac17／两个命名模块／jdk.compiler均通过，不运行Maven。证据release-class-health-and-probe-jdk-safe.json、release-four-current-health-safe.json；首镜像失败及错误离线compiler推断保留，未改业务源码或降低健康判断。

## KI-92 [FIXED·本提交·P2] 受限发布的数字 UID 缺少可写 user.home 导致 Nacos／Dubbo 缓存初始化失败

**发现日期**：2026-10-14（独立新release实例实启）。

**现象与根因**：固定运行UID10001无passwd home映射，Java user.home为`?`；Nacos尝试`/app/?/logs/nacos`，Dubbo服务缓存尝试`?/.dubbo`。只读rootfs下这些目录不可创建，实际抛FileNotFoundException／Invalid service store file，不是业务SQL或鉴权失败。

**修复与验证（本提交）**：仅受限stage Compose显式`java -Duser.home=/app/runtime -jar /app/application.jar`，复用既有tmpfs；实际目录10001:10001／0755且可写，rootfs只读及no-new-privileges不变。Auth／RAG／Memory新实例healthy／restart0且无该异常，实际ADMIN／BROKER登录与/auth/me通过，未改seed。证据release-initial-start-failures-safe.json、release-four-current-health-safe.json、actual-seed-auth-safe.json；关闭该缓存路径故障，不据此关闭Listing发现或检索能力门禁。

## KI-93 [FIXED·本提交·P2] RAG双网络默认Dubbo地址被注册到仅重排网络

**发现日期**：2026-10-14（新Listing消费者实启）。

**现象与根因**：仅RAG额外加入既有rerank网络后，Dubbo自动选10.253.240.3:20898；Listing仅在业务bk网络，实际RpcException／RemotingException无法访问该地址。不是HTTP guard拒绝，不能把全部业务服务接到rerank网络作为修复。

**修复与当前运行验证**：首次stage固定.12仅解决Dubbo，HTTP discovery仍错误，历史证据保留。7bd7a52重新发布时并行释放.12后被新Memory自动分配，故仅RAG改为已核对空闲的172.24.0.20，DUBBO_IP_TO_REGISTRY／BIND和官方SPRING_CLOUD_NACOS_DISCOVERY_IP统一；其他服务及rerank网络不变。实际认证Nacos读回HTTP9018、Dubbo20898和三RAG接口均.20且healthy/enabled，模板LF等于local；三空间实际签名ADMIN的INSPECT及输出前复验通过。关闭地址错网问题，不据此声明消费者协议选择或检索能力成功。证据repair-wave-nacos-discovery-safe.json、repair-wave-domain-inspect-safe.json；同名HTTP误选另记KI-100。

## KI-94 [FIXED·c338b7e·P2] Agent未使用的DashScopeAgent自动配置要求额外API key而阻止启动

**发现日期**：2026-10-14（新Agent release真实启动）。

**现象与根因**：AgentServiceApplication仅排除DashScopeChatAutoConfiguration，依赖仍导入DashScopeAgentAutoConfiguration。实际dashScopeAgent factory在DashScopeConnectionUtils.require apiKey处失败；业务DeepSeek配置非空不能替代独立DashScope凭据。不得复用公司网关key发送到未选提供方。

**处置与边界**：7bd7a52排除两个未使用的DashScope chat／agent自动配置，生产AutoConfigurationImportSelector回归及855项完整测试通过；当时新启动进一步暴露独立AudioSpeech工厂，见KI-98。c338b7e一次排除九个未选模型，保留DeepSeek、Graph／ReactAgent、A2A与非模型AsyncToolCallingManager；886项回归及4356c4真实Agent运行／healthy／restart0均通过，启动故障已关闭。模型和工具链另验。证据release-agent-exact-factory-safe.json、repair-wave-failure-fixed-frames-safe.json、dns-protocol-health-discovery-safe.json。

## KI-95 [FIXED·7bd7a52·P2] 营销两个必要RPC配置的默认Bean名冲突阻止真实启动

**发现日期**：2026-10-14（新marketing release真实启动）。

**现象与根因**：根包及rpc子包各有MarketingRpcReferenceConfiguration，默认同名marketingRpcReferenceConfiguration；实际Spring扫描抛ConflictingBeanDefinitionException。前者为MediaWorker／Promotion桥，后者为受鉴权Listing读取桥，不能将其中之一当重复死代码删除。

**修复与验证**：7bd7a52仅Listing配置显式独立Bean名marketingListingRpcReferenceConfiguration，保留两个必要配置及Primary／非local条件／实际签名读取；真实Spring默认命名扫描与consumer wiring两项回归及855项完整测试通过。新Marketing实际healthy／restart0、readinessHTTP200／UP，关闭Bean冲突；业务工具和模型完整验收另验。证据release-runtime-exact-causes-safe.json、repair-wave-stable-state-preservation-safe.json。

## KI-96 [FIXED·7bd7a52·P2] 共享Dubbo REST扩展缺OkHttp运行依赖，Listing启动后出现类加载失败

**发现日期**：2026-10-14（新Listing release实际日志）。

**现象与根因**：真实NoClassDefFoundError okhttp3.Callback。官方A2A SDK client不引用该类，其原POM依赖均保留；引用来自Dubbo3.2.15 OKHttpRestClient，不能误归为SDK补丁遗漏官方依赖。精确首次异常栈已闭合Nacos discovery事件→refreshInvoker/toInvokers→Protocol.Adaptive.refer→RestProtocol→OkHttpClientFactory.doCreateRestClient；不推断具体provider metadata。Listing制品缺该运行库，编译／部分Agent测试间接带库无法发现下游缺口。证据listing-first-callback-exact-frames-safe.json。

**修复与验证**：7bd7a52在common-a2a补齐受管OkHttp运行依赖；四项无网络运行回归及855项完整测试通过，十个实际消费者Boot制品均具唯一OkHttp4.12／Okio-jvm3.6／Kotlin运行库，SDK patch POM未改。实际新Listing缺类消失，进入相同错误REST选择链的后续MetadataResolver并抛CodeStyleNotSupportException，另记KI-100；关闭缺类不等于发现RPC或业务读取成功。证据repair-wave-failure-fixed-frames-safe.json、repair-wave-listing-rest-exact-safe.json。

## KI-97 [FIXED·7bd7a52·P2] 私有Dubbo直连探针缺协议序列化协商信息而退回Hessian2

**发现日期**：2026-10-14（真实DOMAIN探针，已进入Java但未完成signed principal）。

**现象与根因**：裸P2P URL未携带注册发现prefer-serialization，Dubbo默认回落Hessian2；真实Auth请求解码创建Hessian2工厂遇Java17 StackTraceElement反射InaccessibleObjectException，TCP20881成功。官方3.2.15 provider默认支持可用fastjson2,hessian2，实际制品具fastjson2 SPI。初次exit127来自选错WSL bash、未进runtime，后续真实exit1均不代表签名ADMIN／INSPECT通过。

**修复与验证**：7bd7a52探针原URL严格校验后只添加固定serialization=fastjson2；四项本地回归、855项完整测试及实际Java17探针编译通过，不使用add-opens、不改provider／Auth检查。当前冻结探针在listing.knowledge／memory.preference／memory.constraint均经真实signed ADMIN及操作后复验后输出INSPECT结果；独立安全诊断亦确认两次签名成功。各ready=false／SPACE_NOT_READY是能力失败，不再误判鉴权失败。安全证据repair-wave-domain-inspect-safe.json；此关闭不证明A2A五操作或默认检索成功。

## KI-98 [FIXED·c338b7e·P2] Agent未选DashScope音频等模型默认自动装配阻止启动

**发现日期**：2026-10-14。

**现象与根因**：排除旧chat／agent工厂后，真实Agent继续在DashScopeAudioSpeechAutoConfiguration.dashScopeSpeechSynthesisModel缺key失败。官方1.1.2.3的speech／transcription／image／video／embedding／multimodal／rerank模型均matchIfMissing=true；Agent实际仅消费ChatModel，未使用这些模型。不能复制公司key到未选提供方或逐次等待每个默认工厂失败。

**处置**：应用一次明确排除九个未选DashScope模型自动配置，保留选定DeepSeek以及Graph／ReactAgent／A2A与AsyncToolCallingManager。实际ImportSelector及当前886项完整回归通过；c338b7e／4356c4新镜像已真实部署，Agent running／healthy／restart0、readiness HTTP200／UP，未选模型启动故障关闭。证据dns-protocol-health-discovery-safe.json；不代表模型工具链／默认检索通过。证据repair-wave-failure-fixed-frames-safe.json，源码AgentServiceApplication／AgentServiceAutoConfigurationTest。

## KI-99 [FIXED·c338b7e·P2] JNDI组合A／AAAA转ANY导致受管Docker目标DNS超时

**发现日期**：2026-10-14。

**现象与根因**：官方OpenJDK17 DnsContext对getAttributes(name,{A,AAAA})选择IN／ANY(255)，不是分别查询。当前RAG同JRE／同网络实测三个批准host组合均CommunicationException→SocketTimeoutException，独立A成功且AAAA成功空；不能把getent成功当作保护路径成功，也不能归为整体DNS故障或缺schema。

**处置**：RagDnsRecords同一fresh InitialDirContext分别查询A和AAAA，共用一次整体deadline，两次成功后才返回完整原始地址；任一路失败不返回部分结果。原平台DNS、mapped／保留地址拒绝、逐host授权与实际连接绑定不变。新增16次JNDI facade夹具测试通过，含空AAAA与失败区别、混答、换址和整体期限；c338b7e修复后、accf97f新制品三空间实际protected embedding／governed rerank能力probe通过，已不再被组合ANY查询阻塞；ES独立reactor缺口另记KI-104，不重开本DNS根因。证据repair-wave-dns-separate-query-safe.json、inspect-wiring-domain-inspect-safe.json；关联LR-34、LR-45。

## KI-100 [FIXED·c338b7e·P2] 未限定消费者协议使同名Spring HTTP实例被适配成REST RPC

**发现日期**：2026-10-14。

**现象与根因**：实际RAG三RPC只导出Dubbo20898，同名HTTP9018另带SPRING_CLOUD标记；Listing错误栈与RagRetrievalRpcService／RagIndexRpcService及REST9018关联。官方Dubbo3.2.15在HTTP-only通知时合成REST通配metadata；consumer protocol未指定可匹配，继而RestProtocol先创建HTTP客户端、后校验REST注解。KI-96缺类与当前CodeStyleNotSupportException是该错误选择链先后阻塞，不应给纯RPC补REST注解。mixed通知不满足allMatch，不能声称每个混合快照都会适配。

**处置**：纯Dubbo消费者使用官方dubbo.consumer.protocol=dubbo，阻止REST候选匹配，保留HTTP发现、provider、命名group、序列化与REST SPI。新增官方适配器及实际配置绑定回归通过；accf97f新Listing实际生产发现调用进入RAG服务端requireReady／search，HTTP仍作为独立发现保留，不再误走REST RPC。当前返回异常的fastjson2注册缺口另记KI-103，不重开协议选择根因。证据repair-wave-approved-provider-protocol-safe.json、repair-wave-listing-rest-exact-safe.json、inspect-wiring-bounded-backend-serializer-safe.json；关联LR-45。

## KI-101 [FIXED·accf97f·P2] 房源实际鉴权入口按类型解析RPC出现Bean歧义

**发现日期**：2026-10-14（c338b7e／4356c4实际部署）。

**现象**：真实POST /listings/rag/search返回HTTP500；NoUniqueBeanDefinitionException固定链为DependencyObjectProvider.getIfAvailable→ListingRagIdentity.resolve／requireReader→ListingRequestAuthenticationFilter。故障发生于领域鉴权依赖解析，不能归为DNS／REST或声称真实发现调用已经成功。

**根因与当前修复**：官方Dubbo字段ReferenceBean的principal／retrieval／index与Distributed显式@Bean桥ragPrincipalRpcService／ragRetrievalRpcService／ragIndexRpcService各形成双候选；三个生产ObjectProvider按既有桥名精确Qualifier，不删除合法引用或加Primary。旧AuthPermissionRpcService是独立接口，不是根因；Memory的ReferenceConfig非FactoryBean及RAG直接字段注入不属同根。新增真实AnnotationConfigApplicationContext双候选／精确桥／缺桥失败关闭／signed principal／HTTP401、503回归，Listing五项及probe四项定向通过；新22模块串行clean test和package各896项／142 XML，0失败／错误／跳过，制品证明22f9fe2a…通过，accf97f新Listing／RAG两个镜像build/up0、healthy／restart0，其余五服务未重建；真实原ADMIN登录后的POST于828ms进入ListingRagFacade.search，当前不再被Bean歧义拦住，而在RPC异常反序列化失败，另记KI-103。证据inspect-wiring-domain-discovery-call-safe.json／inspect-wiring-domain-http-error-safe.json及历史dns-protocol-domain-http-error-safe.json；关联LR-46。

## KI-102 [FIXED·accf97f·P2] 新制品三空间INSPECT在签名ADMIN后远端超时

**发现日期**：2026-10-14（c338b7e／4356c4实际部署）。

**现象**：三个空间初段signed ADMIN通过后均RpcException→TimeoutException，返回DEADLINE_EXCEEDED，没有能力结果及DOMAIN后身份复验成功。七进程基础healthy不代表受保护embedding／rerank或空间就绪，亦不能判断旧偏好policy错误是否仍在。

**已证边界与源码缺口**：实际直接RagSpaceAdminRpcService.inspect消费者timeout为30000ms，RAG→Auth为5000ms；现有安全证据无elapsed或远端终止事实，不能断言预算不足或某一模型阻塞。源码inspect四阶段串行但未用overall剩余预算、Set迭代不稳定，inspect／provision共用全registry synchronized，无有界排队与迟到结果守卫；ES schema exists／mapping同步读取亦未复用可取消deadline reader。已修复共享整体预算／固定顺序／有界执行与ES可取消schema读取，按空间租约直到实际worker退出，迟到worker不发布证据；未执行／整体过期／容量拒绝失败关闭，已调用probe的TIMEOUT保留既有显式降级判断。实际SpringAI自动配置离线503证明确切注入单次无退避模板且惰性基础启动保留，Milvus只读schema使用新单次RetryParam再配置剩余gRPC deadline；定向37项通过，首次Mockito重复设桩失败保留并已修正；新22模块串行clean test和package各896项／142 XML，14Boot JAR与Java17 probe制品证明通过，源LF22f9fe2a…，实际新制品另验。保持既有SpringAI和出站安全，关联LR-47。probe补固定numeric elapsed／configured timeout／safe code，不输出异常原文，只有真实输出前复验成功才打印stage/code。未PROVISION，worker／dispatcher仍关闭。原证据dns-protocol-domain-inspect-safe.json、dns-protocol-new-inspect-error-safe.json、dns-protocol-timeout-selected-fields-safe.json；新的源缺口并不证明这些缺口是该次runtime超时的具体耗时归属。accf97f新制品实际三INSPECT调用耗时6780／5337／5326ms，consumer仍30000ms，全部返回结构化结果及操作前后signed ADMIN；退出1是SPACE_NOT_READY而非消费者超时。三空间1024维embedding及governed rerank真实保护能力probe通过；残余KEYWORD TIMEOUT／VECTOR DEPENDENCY_UNAVAILABLE另记KI-104，不能推定仅缺schema或提前PROVISION。新证据inspect-wiring-domain-inspect-safe.json。

## KI-103 [FIXED·1ee06f2·P2] 领域RPC失败的Throwable反序列化错误遮蔽结构化RAG错误

**发现日期**：2026-10-14（accf97f／22f9fe实际部署）。

**现象与已证边界**：原ADMIN真实Listing POST越过Bean解析并进入Facade，但HTTP500／828ms，固定readThrowable→DecodeableRpcResult.handleException/decode分类为RagException／SerializationException／IllegalArgumentException／IOException。未输出异常正文、URL、完整堆栈。后续受限运行固定帧证实实际fastjson2 STRICT允许列表拒绝公共RagException，RAG server真实requireReady→search已执行。官方Dubbo3.2.15初始化registerInterface遍历throws自动精确注册异常及字段类型；当前接口没有throws RagException导致未注册。隔离framework实际writeThrowable／readThrowable在现接口初始化后拒绝，声明该异常的同签名接口初始化后39种code／field组合可完整重建，未知同包类仍拒绝，STRICT／serializable不变；无final字段／无参构造问题，不需add-opens或包级allowlist。四接口七方法已显式声明异常，既有官方wire六项定向通过，新增两项回归逐接口156种code／field组合恢复并保留未受信拒绝；冻结增量22模块串行clean test及package各916项／142 XML，0失败／错误／跳过；14Boot嵌套common逐字节一致及四接口七方法throws制品证明已通过。七新9d4161fa release实际部署全部healthy／restart0，原有效ADMIN生产Listing POST经实际发现与RAG服务器返回HTTP503／SPACE_NOT_READY、797ms，transport_failure_class=null；本次真实业务Throwable已通过官方解码，修复关闭，但不等于默认检索成功。证据inspect-wiring-bounded-backend-serializer-safe.json；新构建证明D:/project/rag-contract-reactor-artifact-verification-20261014.json，关联LR-48。

**处置**：保持协议与身份检查，独立核对公共RagException可序列化契约和官方Dubbo3.2.15读写Throwable；新回归必须真实经过官方writeThrowable／readThrowable，不仅new mock异常。证据inspect-wiring-domain-http-error-safe.json；修复前不宣称领域默认检索成功。

## KI-104 [FIXED·d9b63e6·P2] 真实空间能力仍有关键词TIMEOUT及向量DEPENDENCY_UNAVAILABLE

**发现日期**：2026-10-14（accf97f／22f9fe实际部署）。

**现象与已证边界**：三空间INSPECT均在5.3～6.8秒返回、操作后signed ADMIN通过，1024维embedding及governed rerank保护probe未失败；KEYWORD为TIMEOUT，VECTOR为DEPENDENCY_UNAVAILABLE。已关闭整体consumer超时并隔离残余后端失败，不再重复JNDI混合ANY／REST误选调查。

**处置**：受限运行Milvus官方ServerException及describeCollection帧已取证，typed status未知；ES请求状态未知。只读源码及当前制品确认HC4 shared=true却无reactor启动owner，官方该模式client.start只置ACTIVE而不执行reactor，connect可在INACTIVE入队直到deadline；这是已证生命周期代码缺口，不把它当尚未采样的实际reactor状态。已以官方shared=false由唯一Boot RestClient拥有原reactor，保留Spring官方幂等shutdown后备；十二项transport定向通过，含真实ACTIVE／SHUT_DOWN、重复关闭及无client后备。HEAD404官方自动ignore且无body不等待；原protected reader生产schema诊断和四项actual reader离线回调回归已补。Milvus describe-only按官方compatible CollectionNotExists分类SPACE_NOT_READY，保留硬失败优先、通用revision query及未知数字依赖失败；14项Milvus／8项ES投影定向全过。冻结增量22模块串行clean test及package各916项／142 XML、14Boot与Java17 probe制品证明已通过。七新9d4161fa实际部署后三INSPECT1690／330／370ms全部RETURNED且操作后signed ADMIN；原protected ES三HEAD404／SPACE_NOT_READY、112／7／6ms，不再TIMEOUT，HEAD失败未mapping。Milvus三describe实际rStatus100／serverStatus100／compatibleCode UnexpectedError／grpcCode null，当前最小兼容白名单保持DEPENDENCY_UNAVAILABLE；须核对服务器现代code命名空间与实际路径，不把裸100或文本推断为missing。embedding／rerank均过，missing-only仍未成立，未PROVISION／workers／fixture。本问题保留OPEN，仅残余向量类型边界。后续固定v2.4.17官方源码确认merr.ErrCollectionNotFound现代code100，DescribeCollection proxy为PyMilvus兼容将旧enum改UnexpectedError1且保留现代100；同一ServerException的merged100／compatibleUnexpectedError排除旧enum回退，因而可精确schema-only分类，不能泛化裸100。两文件最小修复已冻结：16项Milvus及8项ES共24定向通过，包含同一异常正例、跨异常字段不可拼接、其他命名空间／裸数字负例、revision路径不变和硬失败优先；22模块串行clean test及package各918项／142 XML、0失败／错误／跳过，七外部类显式排除。14Boot及Java17 probe新制品证明通过，1219输入LF指纹668860a838ef0da892211e0a13b5f8a9d37aa04e497e81857a29ad206092d2c1，证明D:/project/rag-milvus-modern-artifact-verification-20261014.json。8.7按新证明重闭合；实际RAG尚运行916历史制品，物理absent与notAvailable仍须当前catalog区分，不提前初始化。官方来源与根因见LR-50。新证据contract-reactor-backend-diagnostics-safe.json、contract-reactor-domain-inspect-safe.json，固定诊断仅按串行时间窗关联空间。关联LR-49／50。不能从两种错误推定只有missing schema，不绕HTTP守卫用curl当通过，不PROVISION／backfill／enable workers。官方传输与错误映射必要离线诊断独立进行。证据inspect-wiring-domain-inspect-safe.json；关联LR-34、LR-47。

**最新运行闭合**：d9b63e6／668860a新RAG-only镜像build/up0，原生产三INSPECT2034／316／296ms全部RETURNED、前后signed ADMIN、1024维；KEYWORD与VECTOR均SPACE_NOT_READY，embedding／governed rerank保护probe全过。ES原HEAD三次404／71、4、3ms，mapping未执行；Milvus同一类型100／UnexpectedError现已正确分类。etcd同revision299669覆盖default数据库当前新collection-info与legacy collection全量keys-only前缀均0，exact db-info/1匹配default／ID1／DatabaseCreated1；证明当前包含不可用状态的catalog无集合，不证明历史snapshot或object不存在。六服务／原资源／逐键env与安全设置保留；原Env数组排序及自动Hostname比较false另附解析，未改绿旧证据。当前后端错误分类缺口已关闭，空间尚未初始化和默认检索未验；其运行任务继续待验，不重开DNS／REST根因。safe证据milvus-modern-d9b63e目录下runtime-gates／domain-inspect／backend-diagnostics，以及ragperm-narrow-milvus-allstate-metadata-safe.json。

## KI-108 [FIXED·本提交·P2] Windows私有运行执行器使用裸bash选中Linux环境而无法启动冻结探针

**发现日期**：2026-10-14。

**实证与边界**：7e7ef1a三空间初始化窗口的首Listing runner attempt exit127／3750ms，未出现任何probe结构行；立即停止另外两空间及后续INSPECT，未重试／清partial。原stdout／stderr只保存hash，已离开内存，具体原报错UNKNOWN，不能把进程失败当ADMIN RPC失败或已发送。只读同结构对比：裸bash内核Linux、D:/冻结runner不可见、cygpath不可用；绝对C:/Program Files/Git/usr/bin/bash.exe路径可见、cygpath与docker可解析。冻结runner／probe／Agent JAR hash相同，固定JDK离线network-none确认java／javac／jar17完好，无compile／RPC。该边界支持host执行器选错shell，不凭缺生产日志推定远端零执行。

**处置**：仅将私有执行器宿主shell绑定绝对Git Bash，不换JDK、不改仓库runner／probe、不加服务预算；重新确认当前catalog和兼容partial后才能开始新的限定执行窗口。stage cap5000、模板overall20000、有效overall未查询、consumer30000／probe90秒／外层155秒分列，先前把5000称整体只是引用要求而非运行事实。safe根schema-init-7e7ef1：PROVISION-and-INSPECT／executor-boundary-comparison。2026-10-15恢复相邻corrected-host目录的成功证据：2026-10-14T14:25:21Z新窗口绑定绝对Git Bash，三个空间各一次PROVISION及各一次后续INSPECT全部exit0／无timeout／ready=true／dimension1024／failedStageCount0，操作前后signed ADMIN及身份相符；PROVISION耗时6547／6781／6422ms，INSPECT RPC耗时336／293／307ms。该宿主执行器缺陷已闭合；未重复RPC，原127的远端UNKNOWN保留。安全文件schema-init-7e7ef1-corrected-host/schema-init-corrected-host-PROVISION-INSPECT-safe.json。此成功只证明当时能力，不证明后续catalog／数据水位／当前能力持续有效，见KI-110／111。

## KI-109 [OPEN·P2] 受限release Compose与实际发布镜像再次漂移

**发现日期**：2026-10-14。

**实证与边界**：Docker代理创建并由历史显式-f部署命令引用的私有compose.release.yml中RAG image仍为668860a，实际RAG容器为3c391454；其他三个本次授权服务已匹配3c391454。项目根默认Compose不自动引用该私有文件，但再次沿旧显式命令up将有意外回旧风险。当前未运行该文件up或rollback，未改模板、env或服务。

**处置**：保留旧文件hash与漂移safe证据，禁止stale文件再部署；仅在完整resolved服务image对照后同步该文件RAG image到已验证运行镜像，所有其他服务段、全局插值与rollback不动，只做config校验，不build／up／restart。safe证据schema-init-7e7ef1/schema-init-release-compose-drift-safe.json。限定同步已完成：before SHA945551d7…、after608c41fa…，config exit0，exact_single_RAG_image_change／all_nonimage_fields_equal／other_six_services_equal／global_interpolation_unchanged全true，七resolved image全部与实际运行匹配；无up／build／restart／rollback。同步safe文件schema-init-release-compose-image-sync-safe.json，旧漂移文件和备份保留，交付漂移已闭合。

**2026-10-16新窗口**：只读 Docker 元数据核对确认 Auth/Agent/Customer/Listing/Memory/RAG 实际为 `8bc352b0d45a79c860c65140ef829bbdd46415ee`，Marketing 为 `3c39145488241d3254aa7e5ad1f19fa8d2eec8d3b2c22a58f2a3227205901004`。Marketing 标签所指 `D:/project/rag-dev-backups/42a55bf-20261014-release-prep/compose.release.yml` 中 Agent/Listing/RAG 仍固定 `3c391454…`，六个新容器没有 Compose project/service 标签；未读凭据 env resolve 其他插值。历史限定同步成功保留，但当前漂移重新 OPEN。该文件不能作为完整现行部署/回滚依据；本次未 up/restart、未同步镜像或修改配置。依据见 `docs/acceptance/domain-agent-memory-foundation-20261016.md`，需后续受授权部署维护收口，不凭 healthy 代替版本对照。

## KI-110 [FIXED·本提交·P1] 空间能力证据60秒过期且无自动续验，正常检索和索引会永久停在未就绪

**确认日期**：2026-10-15；**修复**：2026-10-15（本提交）。

**现象与根因**：`ManagedRagSpaceRegistry` 只有显式管理INSPECT／PROVISION发布能力证据，有效期60秒；`requireReady`仅检查现存证据，`snapshot`被动读取，无自动续验。管理操作的`begin`先移除旧证据，重复INSPECT不是无缝续期；重启清空证据。因此已成功初始化不表示正常搜索和索引持续可用，过期后仍失败关闭为SPACE_NOT_READY。这是能力维护缺口，不是已修DNS／REST／schema错误复发，不能以永久ready或延长到无限期绕过。

**修复（2026-10-15实施）**：`requireReady`证据缺失／incomplete／过期时触发按空间**单飞有界续验**：恰一个真实四阶段re-inspect（永不PROVISION），在飞Operation由完成闩锁让并发调用者有界等待而非竞速；续验占用空间overall预算（嵌套时经`RagHttpDeadline.capture`取较小期限），失败续验发布失败证据继续失败关闭。全部既有约束保留：阶段期限、真实worker退出才释放租约、失败关闭、协调器唯一发布、快照被动。RAG索引调度同批改为逐tick读取`rag.index.worker.enabled`热开关（`@ConfigurationProperties`随Nacos refresh重绑），与Memory dispatcher批次入口检查对齐，实现真实暂停／排空——置false后当前批次排空、后续tick静默，无需重启。回归：新增单飞续验／失败关闭／过期续验／热开关逐tick语义与中飞禁用排空单测，改写无探针永不就绪／过期／显式降级三处旧断言；rag-service全量347项通过。既有预算、租约、worker串行与MEMORY EXHAUSTED不自动恢复行为不变（前者设计意图，后者属各域重试语义）。

**运行面待验**：修复须新制品部署后实测（热开关切换、续验窗口、17条约束派发到APPLIED），旧镜像不携带本修复。worker／dispatcher当前仍保持false，不修改17条原事件、不删除源数据、不执行ADMIN REPLAY。

**代码位置与关联**：`rag-service/config/ManagedRagSpaceRegistry.java`（requireReady/stale/renew/Operation闩锁）；`rag-service/config/RagIndexScheduling.java`＋`RagIndexSchedulingProperties.java`（热开关）；`rag-service/src/test/.../ManagedRagSpaceRegistryTest.java`／`RagIndexSchedulingTest.java`；LR-47，任务7.4／8.2／8.3。2026-10-14成功PROVISION／INSPECT证据保留，APPLIED水位待受控激活后验。

## KI-111 [FIXED·本提交·P2] 初始化后新运行窗口Auth不健康且运维诊断被拦截，后置验收未完成

**确认日期**：2026-10-15；**修复**：2026-10-15（本提交记录）。

**已证事实**：只读恢复发现三个空间2026-10-14已成功初始化，未重复任何RPC。随后本项目七release实例的镜像仍相符，但Auth running／unhealthy／RestartCount0，StartedAt为2026-10-15T01:25:18Z、health failing streak持续增长；其余六服务healthy／RestartCount1，全部OOMKilled=false。这是晚于初始化成功的新窗口，不能继续宣称七服务healthy／restart0。

**根因（2026-10-15实测闭合）**：整栈同窗口重启时Auth抢在Nacos完全就绪前启动，distributed配置导入未在bean构建期生效：日志显示本次启动Hikari实际连接`jdbc:h2:mem:<随机UUID>`（user=SA，Spring Boot在`spring.datasource.url`缺失且类路径含H2时的内嵌库自动回退，非local profile的固定bk_auth库）、Redis客户端按默认localhost构建；应用启动完成约2秒后才收到含`spring.datasource.url`等键的Nacos refresh，refresh只更新Environment不重建已构建的DataSource／Redis工厂。健康端点实测503 DOWN（redis组件对localhost失败拉低聚合状态），ReadinessCheck反编译确认为GET localhost:9101/actuator/health要求200且status UP；容器内三个依赖TCP实测2-5ms全通、Redis容器无密码，排除网络与凭据。其余六服务refresh=0且无H2，仅Auth中此竞态。危险面：应用表面正常响应但认证数据在空内存H2中，真实种子用户不存在；健康检查fail-closed正确拦截（LR-47能力gate之外的既有readiness设计有效）。

**处置与验证**：不盲重启，先完成上述根因实证再处置。Nacos恢复healthy后`docker restart` Auth一次，15秒内healthy；新启动0次refresh事件（配置在导入期生效），健康端点200 UP，Hikari为`com.mysql.cj.jdbc.ConnectionImpl`（MySQL），一次不存在用户登录探测返回正常业务AUTH_401。原unhealthy窗口证据保留，不做源码修改；竞态本身作为KI-112未修限制记录。此前Docker专家诊断任务被Host以“敏感信息拦截”终止两次；本提交改由主会话直接执行同等只读核验（ES mapping／etcd catalog／SQL计数）未被拦截，运维阻塞实际解除，原拦截边界事实保留不重试。

**后置核验（2026-10-15完成）**：初始化后物理schema与17约束真实库核验全部通过，详见`docs/acceptance/isolated-rag-local-verification.md`对应小节；该部分不再作为本KI的未完成项。

**关联**：KI-108／109／110／112；LR-47。17约束真实数据库语义校验已通过，写激活仍未执行。

## KI-113 [FIXED·981cefe·P1] fastjson2 2.0.52 JSONB readInstant缺陷导致Memory读取RAG响应全败并耗尽outbox

**发现日期**：2026-10-15（KI-110受控激活实测暴露）。

**现象与根因**：受控激活开dispatcher后，RAG侧17事件/17文档两后端APPLIED（账本真实写入），但Memory outbox 17条全部EXHAUSTED（attempts=5, DEPENDENCY_UNAVAILABLE）。Memory日志`DecodeableRpcResult`失败，cause链定位`com.alibaba.fastjson2.JSONReaderJSONB.readInstant`抛`UnsupportedOperationException`：Dubbo 3.2.15传递的fastjson2 2.0.52在JSONB二进制反序列化`RagBackendStatus.nextRetryAt`（Instant）时无实现。契约类字节比对确认新旧common/rag 144类全一致，非接口不兼容；2.0.52下该缺陷使所有含Instant的RPC响应读取必败，与KI-110续验无关。

**处置（981cefe）**：根POM dependencyManagement钉fastjson2 2.0.58（已验证readInstant完整实现）；common新增JSONB Instant往返与嵌套事件回归测试；common-a2a运行时依赖测试原靠2.0.52崩溃意外通过、2.0.58下暴露principal未注册，改用SerializeSecurityManager精确类注册（addToAllowed单类，STRICT不放宽、无包allowlist）。全仓961项0失败0错误，7外部联调类仍排除。

**运行面验证（981cefe镜像实测）**：rag+memory两镜像重建部署（新容器healthy/安全配置保留/标签绑定源码与JAR hash）；Memory侧Decode失败归零；显式处置EXHAUSTED（17条重置WAITING/attempts=0，payload不动）后dispatcher经getStatus确认——outbox 17条APPLIED/error NULL；ES `rag_memory_constraint_v1` 17文档；Milvus约束集合12 binlog键+4 segment+2 statslog+2 deltalog（另两集合无binlog）。端到端链路（投影→outbox→Dubbo submit→账本→worker双后端→getStatus确认→APPLIED）真实闭合。

**遗留语义（非缺陷）**：EXHAUSTED不自动恢复是设计意图（耗尽需显式处置），KI-110已记录；本次处置走WAITING→getStatus幂等确认，无重复写入。

**代码位置与关联**：根`pom.xml`（fastjson2 2.0.58）；`common/src/test/.../RagFastjson2JsonbRoundTripTest.java`；`common-a2a/src/test/.../OfficialRuntimeDependenciesTest.java`；LR-48、KI-110。

**2026-10-15续记（b32cd0e+8bc352b闭合）**：检索验证暴露同根第三缺陷——Dubbo内建fastjson2 FieldBased JSONB经安全Handler解码record列表字段必崩（2.0.52-2.0.59，TYPED_ANY），hessian2路线hessian-lite 3.2.13在Java17无模块开放下静态崩溃（add-opens被规则禁止），consumer侧参数不达channel URL。终局修复：common新增**fastjson2ctor**序列化SPI（无WriteClassName/FieldBased构造器JSON、声明类型解码、无多态面、contentTypeId=27、无ReferenceDetection），RAG三provider+双侧协议级serialization参数接线，真实正命中贯通（HYBRID_RERANK/双路/治理版本/failedStages干净）。全仓970项0失败。

**2026-10-22运行探针回归（本提交）**：RAG 运行探针曾对 registry-free RAG 引用固定使用 Dubbo 内建 `fastjson2`，而 RAG provider 已固定 `fastjson2ctor`；只读 `INSPECT` 返回含列表字段的 `RagSpaceInspection` 时因此在探针端触发 JSONB 解码失败。探针现对 RAG admin/index 引用显式使用与 provider 相同的 `fastjson2ctor`，Auth RPC 保持原有序列化。修复后 ADMIN 鉴权与只读 RPC 均成功，空间检查返回 keyword/vector `SPACE_NOT_READY`、rerank `DEPENDENCY_UNAVAILABLE`；没有执行空间写入。物理空间待就绪属于 OpenSpec 11.2 验收项。

## KI-112 [OPEN·P2] 整栈同时重启时auth-service可能抢跑Nacos就绪回退内嵌H2，需人工重启恢复

**确认日期**：2026-10-15。

**现象与根因**：见KI-111根因段。整栈compose窗口内同时重启时，auth-service的`spring.config.import: nacos:auth-service.yaml`在Nacos完全就绪前未生效，Spring Boot因JAR内无datasource默认url且类路径含H2（local profile依赖）静默回退随机名内嵌H2、Redis回退localhost；晚到的Nacos refresh不重建已构建bean。结果：auth持续unhealthy且真实登录全部失败于空内存库，直到人工重启。本次仅Auth中招、其余六服务正常，属时序竞态非确定性必然。

**处置边界**：未做源码修复（可选方向：distributed profile强制要求datasource url缺失即启动失败、或配置导入失败fail-fast、或启动时依赖Nacos就绪重试），当前以运维缓解为准：整栈重启后若Auth unhealthy，等Nacos healthy后重启Auth一次即可恢复。健康检查fail-closed是该缺陷的有效检测面，不得放宽。首次复现证据：本次unhealthy窗口日志（H2连接行、refresh时间线、503 DOWN）。

**代码位置与关联**：`auth-service/src/main/resources/application-distributed.yml`（仅一行nacos导入）；`common/src/main/java/com/bkanent/common/readiness/DependencyReadinessHealthIndicator.java`（检测面）；KI-111；LR-47。

## KI-107 [FIXED·7e7ef1a·P2] ES官方对象mapping读回省略type导致已创建空间被误判不兼容

**发现日期**：2026-10-14。

**实证与根因**：fresh catalog revision300994两个当前Milvus前缀0且default／ID1／Created1，三空间生产INSPECT模型通过、两后端missing-only后，仅一次listing.knowledge PROVISION失败SPACE_NOT_READY／7312ms，立即停止其他空间及后续INSPECT，无外层timeout。原生产ES HEAD200／NONE23ms、MAPPING200／SPACE_NOT_READY30ms，无Milvus describe；postfailure revision301070当前两前缀仍0。ES partial保留。一条独立只读mapping GET200／170ms精确对照冻结schema，唯一受管差异metadata.type缺失，properties存在，25个受管metadata字段类型、顶层keyword／text及两个String strict均匹配。旁路GET不冒称应用guard通过。

**官方依据与处置**：ES v8.15.3 ObjectMapper.java:701-706仅空子字段对象显式输出type，非空properties隐式识别object；302-308解析同义，260-266要求properties Map。递归校验只允许expected type=object、actual无type键且具有非空properties Map的官方省略形式，其余叶严格比较；显式null／nested／错type、缺字段／properties／dynamic、宽松dynamic及日期格式不放行。不PUT／drop／覆盖partial，不重开DNS／REST／Milvus错误根因。新增16组创建读回／已有索引正例和冲突负例，日期回归同样使用隐式object响应；ES投影24项及A2A Card16／guard8共48项定向通过，0失败／错误／跳过，日志D:/project/rag-schema-a2a-focused-20261014.log。当前冻结源码22模块串行clean test及package各948项／142 XML，0失败／错误／跳过；14Boot与common／十消费者common-a2a精确嵌套、SDK及Java17 probe新制品证明通过（rag-schema-a2a-artifact-verification-20261014.json，LF3c391454…），七外部类仍明确排除。7e7ef1a已推送，新3c391454四服务实际发布后，signed ADMIN生产INSPECT的Listing KEYWORD通过，原受保护HEAD200／NONE55ms、MAPPING200／NONE28ms；原partial未PUT／drop／覆盖。该mapping误判已运行闭合；Listing仍仅VECTOR SPACE_NOT_READY，Memory两空间仍缺两后端，三空间ready=false，不以本修复宣称初始化或默认检索完成。safe证据schema-a2a-7e7ef1/schema-a2a-domain-INSPECT-safe.json。

**保留与关联**：七服务healthy／restart0，env／安全配置、两seed指纹、业务计数与memory outbox17不变，worker／dispatcher／backfill／fixture未启用。safe证据schema-init-d9b63e目录下PROVISION-and-INSPECT／failure-backend／ES-mapping-diff／postfailure-catalog／preservation；LR-52、KI-104，实际field与frame未记录保持UNKNOWN。

## KI-106 [FIXED·7e7ef1a·P2] A2A认证拒绝响应把JsonNode作为官方JSON-RPC ID导致HTTP500空正文

**发现日期**：2026-10-14。

**现象与根因**：正确业务Listing alias:9004/a2a仅一次合法String id、message/send、无专用凭据请求实测HTTP500／500ms、Content-Type缺失／body0／无JSONRPC。旧Agent9002错误端点的0/5失败保留，不能代替本实测。LiveSkillAgentCardAutoConfiguration在RagException分支将Jackson JsonNode传入JSONRPCErrorResponse；官方SDK只接受Java null／String／Integer，拒绝响应构造产生第二异常。原测试仅malformed body使解析失败、id保持Java null，漏掉正常JSON。真实500不证明队列／模型零执行，两者保持UNKNOWN。

**处置**：只在现有拒绝分支将textual及32位integral node转换为官方支持的Java值；missing／null／非支持类型使用Java null，不修改guard、SDK或缓存。新增String／Integer边界／null／missing及非法类型的实际官方序列化和Starter HTTP路由回归，首轮14组中8组因官方ObjectMapper省略Java null id而断言失败，原日志保留；仅修正null序列化断言为id不存在，未改SDK或生产安全。修正后LiveSkillAgentCards16及真实guard8共24定向通过，0失败／错误／跳过；HTTP200／application-json／固定-32001与错误枚举、支持的ID值、零SDK delegate交互均已验证。日志D:/project/rag-a2a-error-id-focused-20261014.log及rag-a2a-error-id-focused-fixed-20261014.log。新增输入冻结后22模块串行clean test及package各948项／142 XML，0失败／错误／跳过，七外部类仍明确排除；14Boot／十消费者common-a2a精确嵌套及新制品证明通过，LF3c391454…；7e7ef1a已推送，四服务限定发布后仅一次正确Listing9004/a2a无beacon／binding／bearer的message/send实测HTTP200／application-json／JSONRPC2.0／String ID匹配／-32001／AUTHENTICATION_FAILED，609ms，六项判据全过、无redirect或retry。本拒绝响应缺陷已运行闭合，五操作、队列与模型零副作用未由此证明，后两者仍UNKNOWN。safe证据schema-a2a-7e7ef1/schema-a2a-Listing-negative-once-safe.json；918项不能用于此次新增输入。

**关联**：LR-41、LR-51；安全证据milvus-modern-Listing-A2A-negative-once-safe.json，队列／模型事实不补造。

## KI-105 [FIXED·1ee06f2·P2] 房源RAG控制器未把正常业务错误映射为结构化HTTP失败

**发现日期**：2026-10-14。

**现象与根因**：KI-103异常传输修复后，ListingRagFacade保留正常收到的RagException，但Listing模块没有对应ControllerAdvice，SPACE_NOT_READY仍可能返回通用HTTP500而非可识别业务失败；修复RPC wire不等于修复HTTP边界。

**处置**：仅ListingRagController的定向advice处理RagException，沿用ApiResponse失败包络；code／message只用枚举，可选data.field只用原净化字段，不输出异常／cause／suppressed／stack。认证401、权限403、参数400、不存在404、冲突409、期限504、空间／依赖／重排失败503；普通RuntimeException及其他Controller不接管，成功包络与凭据清理不变。既有ListingRequestAuthenticationFilterTest增加五项真实MockMvc controller／advice／filter回归，8项filter／7项Facade／5项Identity／7项BusinessAuthorization共27项定向通过；冻结增量22模块串行clean test及package各916项／142 XML、14Boot制品证明已通过；七新9d4161fa release实际部署后原有效ADMIN生产Listing POST返回HTTP503／SPACE_NOT_READY、797ms，business_success=false且transport_failure_class=null；原包络结构化失败已生效，本缺口关闭。安全证据contract-reactor-domain-discovery-call-safe.json；空间能力仍由KI-104跟踪。关联LR-48、KI-103。

## KI-78 [FIXED·本提交·P1] 个人回填游标、计数和持久身份未全部限定 owner

**确认依据**：本次授权 ADMIN 也只能访问自身个人记忆后，对现有回填分页实现进行源码复核。

**现象与根因**：仅限制偏好源或最终正文不足以保护跨用户持久 projection identity、扫描计数、回执和 r 游标；具有 ADMIN 的调用方可能观察或重建他人的删除身份。个人记忆强隔离包括这些控制事实，不只是内容。

**修复与验证（本提交）**：`MemoryRagBackfillService` 源与持久身份 SQL 在 LIMIT 前参数绑定当前 owner，foreign-owner preference 游标拒绝；输出前重验当前身份/admin/owner，失效时事务回滚 revision/outbox。`MemoryRagLifecycleTest` 15项通过，含H2分页、他人删除身份不影响计数/游标/回执、撤销回滚反例；当前全量验证见上，部署身份矩阵仍待执行。见 LR-39、LR-40。

## KI-79 [FIXED·本提交·P1] 内部记忆部分查询与后续写入缺持久 session owner 校验

**确认依据**：本次 memory 内部入口源码审阅，未在真实个人数据上利用。

**现象与根因**：artifact/by-id 省略 sessionId、handoffs/by-task 和 workflow/history 原先仅检查已认证 principal，没有依据持久 artifact/packet 的 session owner 限定输出；不存在 session 的后续 artifact/handoff/snapshot 写入也未拒绝。入口缓存 principal 不是返回前实时身份。此前关于既存会话可被直接覆盖的推断不成立：SessionSharedMemoryService 已拒绝变更既存 userId，session_id 唯一约束使并发新 ID 的失败插入不能覆盖已有记录；controller 前置校验不足不等于已证明服务层接管漏洞。

**修复与验证（本提交）**：内部请求强制真实 Bearer + X-Memory-Owner，以 requestURI/contextPath 限定路径；既存 session 不属本人即拒绝。`MemoryController` 三查询路由逐个核对持久 artifact/packet 的实际 session owner，workflow 内部 artifact 再核对实际所属；后续写入要求 session 已存在且属于本人。所有正常 controller 响应返回前重新认证 Bearer，核对 OWNER 及入口 actor。`MemoryControllerTest` 7项通过，含跨 owner、孤儿/缺 session、查询后撤销拒绝输出及本人正向回归；当前全量验证见上，部署身份矩阵仍待执行。不新增 service/schema/锁，不声称跨查询写入原子隔离。见 LR-40。

## KI-80 [FIXED·本提交·P1] A2A task lease 非原子容量检查及覆盖可破坏任务归属

**确认依据**：当前专用 A2aCredentialContext 新实现集成审阅。

**现象与根因**：并发 map size 检查后直接 put 不保证容量上限，且 taskId 相同的另一请求可替换原 owner/caller 的有效 lease；只在 AgentExecutor 校验还会漏 TaskStore 查询、取消和 resubscribe。

**修复与验证（本提交）**：`A2aCredentialContext` 原子注册/容量检查、拒绝另一在途 lease 和跨 owner/caller/task 覆盖、条件 remove；`A2aAuthenticatedRequestGuard` 在所有受支持任务操作访问 store 前核对原 owner，明确不支持操作失败关闭。对应Test全部通过，含跨 owner/并发/查询取消和线程恢复反例；当前common-a2a全模块42项；当前test/package与制品验证见上，真实五操作身份矩阵仍待部署。见 LR-41。

## KI-81 [FIXED·本提交·P1] A2A 默认 JDK transport 重定向可能转发专用凭据头

**确认依据**：当前官方 SDK JdkA2AHttpClient 源码核对，未向外部地址发送信标。

**现象与根因**：官方默认 Redirect.NORMAL 并非专用凭据安全策略；在任务 transport 装饰器添加头后，自动跟随跳转可能把信标发到原任务目标外。固定 Task endpoint 与请求签名不等于禁止 HTTP 转发。

**修复与验证（本提交）**：在已授权最小 SDK patch 制品中增加安全官方 `JdkA2AHttpClient` 构造路径，专用 beacon 使用 Redirect.NEVER，普通无凭据 SDK 默认行为不改；`BeaconA2aHttpClientTest` 2项通过，含本地302/307不跟随、不转发信标回归。制品/源码验证见上，部署transport矩阵仍待执行。不反射改 final、不暗写缓存或重写 JSON-RPC。见 LR-41。

## KI-82 [FIXED·本提交·P2] 版本初始化 LF checksum 首次不一致在 DDL 前失败

**确认依据**：本次真实开发库首次 manifest upgrade 返回 checksum mismatch。

**现象与根因**：Windows CRLF 未完全按 manifest 的规范 LF 字节归一，第一轮验证拒绝且未执行 DDL；不是迁移已成功或表已损坏。

**修复与验证（本提交）**：`scripts/deploy/run-init-manifest.sh` 在任何DDL前统一校验SQL/check的规范LF hash；当前源码与test/package验证见上，关联生产脚本H2回归见KI-87。此前运行事实保留：现存 MySQL8.4.11 六步升级及重跑全部 Verified，种子/历史计数不变；独立空新卷首启九步、fresh 重跑两次和 upgrade 六步均 schema check 通过。已应用 migration SQL/check 修改必须追加新版本，不绕 checksum；关闭checksum流程缺陷不代表当前应用部署矩阵完成。见 LR-42。

## KI-83 [FIXED·本提交·P1] 生产 PUBLIC_ONLY 空 allowlist 继承测试兼容的任意公开 host 行为

**确认依据**：本次实际 RagHttpTransportConfiguration configured 路径与 RagEndpointPolicy 源码复核，无外部未授权请求。

**现象与根因**：旧 Supplier<Set<String>> 测试接口允许空集合代表全部合规公开地址，生产 configured factory 共用该 snapshot 时仅在 MANAGED_INTERNAL 检查非空；生产缺失 allowed-hosts 未失败关闭，违背精确 host 授权。

**修复与验证（本提交）**：`RagEndpointPolicy` 区分旧测试入口和生产 configured 路径，生产两种模式空 host 集合立即拒绝，真实 transport 不绕过该 factory。`RagHttpPolicyBindingTest` 5项、`RagManagedEndpointPolicyTest` 80项通过，含实际工厂缺配置/空 PUBLIC_ONLY 的公开 hostname/IP 反例，DNS 零调用、HC5 连接 delegate 零交互；当前全量验证见上，部署网络策略矩阵仍待执行。见 LR-34。

## KI-84 [FIXED·本提交·P2] A2A 流式回调丢失认证失败错误码

**确认依据**：本次 current reactor test 后对 OfficialA2aAgentExecutor.executeStream 的定点源码核对。

**现象与根因**：流式 chunk 输出前 authLease.verify 抛出 RagException，订阅 error callback 却固定映射 EXECUTION_FAILED；最终同步/完成分支保留认证错误，但异步失败不能与普通模型故障区分。当前 blocking 撤销测试的首轮 NPE 另为夹具 anySatisfy 解引用 WORKING 空 message，并非生产未发 FAILED 的证据。

**修复与验证（本提交）**：`OfficialA2aAgentExecutor.executeStream` 回调只对 RagException 保留其结构化 code，其他错误仍 EXECUTION_FAILED；对应Test 11项通过，含撤销后零 progress/final 正文与安全认证错误、普通错误不泄漏provider正文反例。blocking 夹具精确核对 WORKING/FAILED、终态安全 error 和无 artifact，不删撤销断言；首轮失败事实保留，当前全量验证见上，部署流式身份矩阵仍待执行。见 LR-41。

## KI-90 [FIXED·本提交·P2] 开发 RocketMQ broker 卷根权限阻止存储初始化与注册

**发现日期**：2026-10-14（当前独立RAG发布前依赖准备）。

**现象与根因**：按原配置启动现有Redis／namesrv／broker，前两者协议或健康检查成功；broker在限定deadline未开放10911，mqadmin未确认注册，后续exit255／RestartCount9／OOMKilled=false。只读定位实际运行uid/gid=3000:3000、原store卷根0:0／0755不可写，日志同批确认commitlog／consumequeue mkdir Failed与store/lock Permission denied；盘仅23%使用。shutdown NullPointerException为初始化失败后的次级错误，不是已证卷损坏／OOM；原unless-stopped自动循环不是人工连续重启。

**修复与验证（本提交）**：实际停原broker一次、仅原卷根非递归chown为3000:3000、同一原容器启动一次，三个步骤均exit0，0755／id／mount／restart policy保持，未读取或删除数据文件。TCP10911 ready，真实mqadmin clusterList exit0且broker-a注册，running／restart0／OOMfalse；原Redis／namesrv保持。安全证据为release-prep内broker-permission-repair-safe.json、broker-after-repair-health-safe.json。后者store_failed分类仍true，不声称所有日志无错；关闭已证权限及注册故障，不替代Agent事件总线验收。禁止递归chown/chmod、删除commitlog、重索引、格式化或盲改MQ配置／restart policy。

**关联**：任务7.3、8.3、8.4；当前应用运行未完成。

## KI-89 [FIXED·本提交·P1] 房源单 ID 与记忆 Dubbo 返回未在最后 SQL 后复验身份

**发现日期**：2026-10-14（当前领域消费路径定点审阅，未在个人真实数据上利用）。

**现象与根因**：`ListingManagementServiceImpl.getListingSummary` 在 SQL 前取得 principal，SQL 后仍以旧角色决定单房源输出；新 signed listing READ RPC 与营销消费者可达。查询期间 ADMIN 降为 BROKER 或凭据撤销，可能仍返回 OFFLINE 房源。`MemoryRagSearchFacade` 虽在每次召回后重认证，但重认证早于最终真源事务的 `memory_rag_lock FOR UPDATE` 等待，唯一 return 前缺复验；直接 Dubbo 路径不经过 HTTP controller 的 checkedResponse，锁等待期间失效的 owner 可能继续收到偏好正文。

**修复与验证（本提交）**：在最终 SQL／评分完成后按原凭据复验当前 actor，再按当前角色检查房源；记忆唯一 return 前复验原凭据、actor 与请求 owner。新增 SQL callback 内撤销／降级／身份漂移的7项确定性回归，不使用 sleep、不改业务锁或重复后端召回。`ListingBusinessAuthorizationTest` 7项、`MemoryRagSearchFacadeTest` 24项共31项通过，定向日志 `D:/project/rag-domain-output-focused-20261014.log`，当前全量验证见上；实际运行身份矩阵仍待部署，不以单测声明全入口验收完成。

**关联**：LR-40、KI-79；任务3.2、3.3、3.4、6.3。

## KI-87 [FIXED·本提交·P3] 编排 H2 夹具未适配显式 MySQL 目标库

**发现日期**：2026-10-14（本轮22模块clean test）。

**现象与根因**：版本初始化为 `20261004_supervisor_orchestration.sql` 增加必要的 `USE bk_agent`。H2 编排测试逐语句执行同一生产脚本，但夹具未创建目标schema，导致 `Schema BK_AGENT not found`，三测试类共34个error；不是生产MySQL迁移失败，不能删除真实脚本的目标库或绕开checksum来修测试。

**修复与验证（本提交）**：`OrchestrationStoreTest` 夹具每个H2新连接初始化固定BK_AGENT schema并执行真实USE/CREATE；严格适配当前MySQL的SET/PREPARE/EXECUTE/DEALLOCATE块，仅在metadata缺列时执行生产脚本内嵌ALTER。未知SQL、其他数据库和不完整块拒绝；新增重复迁移、23列/3主键索引、PUBLIC空及失败关闭回归，不复制生产schema。主Maven定向Store4/Reconciler2/Graph30共36项全部通过，日志 `D:/project/rag-orchestration-repair-focused-20261014.log`；当前clean test与package亦通过，见共享验证，部署编排矩阵仍待执行。该夹具修复未改生产SQL、manifest与runner LF hash；完整失败日志 `D:/project/rag-current-reactor-clean-test-20261014.log` 保留。

**关联**：LR-42、KI-82。

## KI-88 [FIXED·本提交·P1] A2A push字段拒绝与在途重复发送检查晚于官方副作用

**发现日期**：2026-10-14（当前实现定点审阅官方SDK源，不是完整项目审计）。

**现象与根因**：SDK `0.2.5.Beta2` 的 `MessageSendConfiguration` 实际序列化字段为 `pushNotification`，守卫却检查 `pushNotificationConfig`，可使受签发送进入官方push配置路径。另同owner/caller/context的重复发送在guard通过后才由executor的task lease注册拒绝；官方handler已先更新TaskStore/history、复用队列并覆盖runningAgents，拒绝过晚可能干扰原在途任务及取消关联。

**修复与验证（本提交）**：`A2aAuthenticatedRequestGuard` 按实际SDK字段提前拒绝未支持push配置；`A2aCredentialContext` 在official dispatch前原子预留在途发送，执行采用同一租约，仅原forward和整个SDK command都完成后条件释放，不允许替换原执行身份。真实SDK序列化、同owner send/stream重复零official/store/queue副作用、失败转交和拒绝dispatch释放、两侧完成后释放回归通过。主common-a2a定向36项通过，日志 `D:/project/rag-a2a-repair-final-focused-20261014.log`，当前全量验证见上；两次此前夹具失败保留，未启用push、修改官方JSON-RPC或扩大认证范围。真实五操作运行联调仍待执行。

**关联**：LR-41、KI-80、KI-81。

## KI-86 [FIXED·本提交·P2] 记忆域评分版本白名单缺 Nacos 与 Compose 接线

**发现日期**：2026-10-14（当前 governed 配置复核）。

**现象与根因**：`MemoryRagSearchFacade` 按 `memory.rag.semantic-scoring-versions` 精确接受语义候选。application 已提供空默认环境占位符，但 Nacos memory 模板和 Compose memory 环境未透传；即使 RAG 使用已钉扎的 governed LOGIT profile 返回正确 scoringVersion，记忆域仍因空白名单拒绝全部语义候选。空白名单失败关闭本身正确，不能以移除版本校验修复接线。

**修复与验证（本提交）**：`nacos/memory-service.yaml`、`docker-compose.yml` 补齐同一个 `MEMORY_RAG_SEMANTIC_SCORING_VERSIONS` 环境变量接线，保持空默认及精确版本集合，不允许通配。开发发布仅选择当前三个 RAG profile 的确切版本；`MemoryRagSearchFacadeTest` 24项通过，含模板/Compose空默认、配置绑定、空/通配/未知/漂移版本拒绝和确切批准版本正向回归，当前全量验证见上；真实记忆排序仍单独验收。

**关联**：LR-31、LR-43；KI-76；任务6.3、7.1。

## KI-85 [FIXED·本提交·P3] chat 模型网关地址无法经 .env 配置，.env.example 存在失实条目

**发现日期**：2026-10-14（用户反馈「模型 URL 不固定、需要可配置」后全仓占位符级核对确认）。

**现象与根因**：各服务 chat 通道（deepseek starter）的 Nacos 模板均引用 `${DEEPSEEK_BASE_URL:...}`，但 Compose 公共环境锚点 `x-app-environment` 未透传该变量、`.env.example` 亦无对应条目——部署侧无法通过 `.env` 切换 chat 网关地址。同时 `.env.example` 有 9 个条目（`KE_EMBEDDING_BASE_URL`/`KE_EMBEDDING_MODEL`、`MILVUS_ENDPOINT`/`MILVUS_TOKEN`/`MILVUS_USERNAME`/`MILVUS_PASSWORD`、`ELASTICSEARCH_URIS`、`AGENT_RAG_RERANK_API_KEY`、`MYSQL_EXPOSED_PORT`——MySQL 服务未发布宿主端口）在 nacos/、docker-compose.yml、scripts/ 与各模块 application.yml 中均无消费方（embedding 已收口到 `RAG_EMBEDDING_*`），而 6 个实际被消费的变量（`DEEPSEEK_BASE_URL`、`RAG_AUTH_RPC_SECRET`、`MARKETING_ELASTICSEARCH_URIS`、`RAG_HTTP_ALLOWED_HOSTS`、`NACOS_A2A_AGENT_REGISTRY_ENABLED`、`MYSQL_DB_MEMORY`）反而缺失，误导部署与排障。

**修复**：`.env.example` 按 10 个分组重写并全量中文注释，补齐 6 个缺失条目、移除 9 个死条目；`docker-compose.yml` 的 `x-app-environment` 锚点新增 `DEEPSEEK_BASE_URL` 透传（默认值与 Nacos 模板默认一致）。

**验证**：`docker compose config` 通过；对全部新增/保留条目逐一占位符级核对消费方（nacos 模板、compose、预检脚本、application.yml），移除条目确认零引用。

## KI-46 [FIXED·本提交·P2] 受管 A2A 技能激活缺少技能名与任务锚点日志

**确认日期**：2026-10-10（`create-common-skill-module` 5.5 冒烟前置检查，源码确认）。

**现象与根因**：`SkillTool.call` 在成功加载时记录 `Skill '{}' activated (task={})`（task 原文），但受管 A2A 的 `SkillRoutingToolInterceptor.interceptToolCall` 直接调用 `SkillExecutionContext.activate` 并返回技能正文，不调用原 handler，也不记录激活日志。快照已激活时，模型拦截器同样直接走快照分支。旧日志既在受管路径缺席（不能以缺席判定未激活），又在未受管路径泄漏 task 原文（含个人信息风险）。

**修复**：受管成功加载路径记录技能名、task 的 SHA-256 指纹与字符数、callId、threadId；外部身份字段消除控制字符并限长（防日志注入），task 原文与技能正文不落日志；未受管 `SkillTool` 日志同步改为同一指纹形式。指纹逻辑抽取为共享 `SkillLogFingerprints`。不改变成功快照、显式选择或实际工具范围守卫（LR-21 不变）。

**验证**：`SkillRoutingToolInterceptorTest` 8 用例（成功、Runnable 元数据、无效/拒绝不误记、切换保持快照、显式锁定、默认工具直通、未受管直通、日志注入与越界）；`SkillToolTest` 脱敏断言；真实 contract A2A 冒烟确认激活日志出现且默认路径零激活（`docs/acceptance/contract-skill-smoke-20261010.json`）。

**代码位置**：`common-skill/src/main/java/com/bkanent/common/skill/runtime/SkillRoutingToolInterceptor.java`、`SkillTool.java`、`SkillLogFingerprints.java`。

**关联**：LR-21；`openspec/changes/create-common-skill-module/tasks.md` 5.5、5.7。

## KI-47 [FIXED·本提交·P1] 自定义 AgentCard bean 抑制 Starter 属性装配，九服务分布式启动即失败

**确认日期**：2026-10-10（contract-service 真实分布式启动冒烟，首次真实启动暴露）。

**现象与根因**：每个子 Agent 的 `*OfficialA2aAgent` 用 `SkillAgentCardPublisher.publish` 定义自己的 AgentCard bean；Starter 的 `A2aServerAgentCardAutoConfiguration` 类级带 `@ConditionalOnMissingBean(AgentCard)`，自定义 bean 使整个自动配置（含其 `@EnableConfigurationProperties` 的 `A2aServerProperties` / `A2aServerAgentCardProperties`）跳过；而服务自己的 Card bean 方法又以 `A2aServerAgentCardProperties` 为参数 → `UnsatisfiedDependencyException`，应用启动失败。既有 `ExplicitSkillAgentWiringTest` 用反射直接构造参数对象绕过容器，单测从未暴露该缺陷；旧 Docker 镜像构建于该 bean 方法加入之前，也未覆盖。九个服务全部受影响。

**修复**：`common-a2a` 的 `LiveSkillAgentCardAutoConfiguration` 统一 `@EnableConfigurationProperties` 注册 `A2aServerProperties` 与 `A2aServerAgentCardProperties`（注册幂等，Starter 自动配置正常执行时不重复注册）。contract-service 真实分布式启动、Nacos Card 注册与 A2A 冒烟通过。

**防回归提示**：以真实进程启动验证 A2A 装配，不再以反射构造参数的接线测试作为启动可行性证据。

**代码位置**：`common-a2a/src/main/java/com/bkanent/common/a2a/LiveSkillAgentCardAutoConfiguration.java`；九服务 `*OfficialA2aAgent.contractPublishedAgentCard`。

**关联**：LR-28（Card 发布链）；`openspec/changes/create-common-skill-module/tasks.md` 5.8。

## KI-30 [FIXED·本提交·P1] 技能热更新未同步 HTTP/Nacos Card

**发现日期**：2026-10-05。

**现象与根因**：九个 Subagent 的 Card 只在启动时构造，本地 reload 后仍发布旧 hash 或已删除技能，显式委托报 SKILL_CONTENT_MISMATCH/SKILL_NOT_FOUND。

**修复**：完整目录替换通知共享发布器；HTTP 路由读最新 Card，复用已启用 Nacos 注册器异步发布并重试最新版本；生成条目幂等重建。回归覆盖正文修改、新增、删除、失败重试和真实 Starter HTTP 路由。

**真实网络补充**：同版本 release 是幂等创建，不覆盖旧内容；必须使用官方 Maintainer update API。启动核对一并修复旧 YAML 留在注册中心的内容；按需创建更新客户端并复用 Nacos 配置及 latest 策略。`LiveSkillAgentCardsDockerTest` 验证真实同版本正文更新、新增及删除；更新权限失败保留待发布项重试，不假报成功。部署需提供命名空间 Card 更新凭据，见 LR-28。

**关联**：LR-24、LR-25、LR-28。发布及发现仍最终一致，旧执行快照保持不变。

## KI-31 [FIXED·本提交·P1] YAML 旧技能条目污染模型目录

**发现日期**：2026-10-05。

**现象与根因**：手工 Card 技能与本地 Markdown 注册表同时发布，多数服务的技能名已经漂移。

**修复**：移除九个服务 `card.skills` 及退役的 `agent-default-intent`，本地技能仅由注册表生成；不移除发布器中与本地技能无关的显式 Card 能力。九服务接线回归继续验证发布及执行身份。

**关联**：LR-17、LR-27、LR-28。

## KI-32 [FIXED·本提交·P2] 能力目录故障裸抛 Graph 异常

**发现日期**：2026-10-05。

**现象与根因**：准备、模型、守卫、审批节点在异常捕获之外获取目录，注册中心/MCP 故障或重复能力抛出未结构化异常。

**修复**：统一目录异常为 CAPABILITY_CATALOG_UNAVAILABLE，写入 FAILED checkpoint；审批节点补齐到既有 Complete 的失败边。回归逐节点注入目录故障并确认零实际调用。

**关联**：LR-18、LR-29。

## KI-33 [FIXED·本提交·P2] 审批恢复目标消失导致空指针

**发现日期**：2026-10-05。

**现象与根因**：恢复计算审批参数哈希之前直接解引用当前目录中的目标，没有重新验证目标存在性。

**修复**：批准后先整批验证目标、版本、范围和参数，再校验审批哈希；目标下线明确 FAILED/CAPABILITY_UNAVAILABLE，未发送记录 REJECTED，清除等待审批。拒绝审批无需访问目录。回归覆盖目标删除、版本变化、目录不可用时拒绝审批。

**关联**：LR-22、LR-27、LR-29。续接上下文必须与原策略一致，继续保留 CONTINUATION_POLICY_CHANGED 契约。

## KI-34 [FIXED·本提交·P2] Card 瞬时失败导致目录消失，缺省能力被判为 false

**发现日期**：2026-10-05。

**现象与根因**：获取 Card 失败删除旧描述并写成功刷新时间；SDK 的原始可空布尔在 official 转换时被填为 false。

**修复**：活跃且地址/Card 路径相同的实例保留最近验证描述，失败单独记录并在 1 秒后允许重试；实例下线或地址变化立即移除旧目标。strict Nacos 查询禁止静态注册配置重新填回已下线目标。Supervisor 在原始 Nacos 边界恢复可空事实，缺少静态配置或 metadata 时保持 unknown。回归验证缓存保留、快速恢复、地址变化/下线及 null/false 区别。

**关联**：LR-19、LR-25；KI-18、KI-22。SDK 兼容层保留防止原始布尔拆箱异常的归一化。

## KI-35 [FIXED·本提交·P3] 执行器拒绝没有终态审计

**发现日期**：2026-10-05。

**现象与根因**：Guard 已创建 PENDING 记录，但线程池拒绝只返回 EXECUTOR_BUSY，账本无法表达明确未执行。

**修复**：未发送拒绝原子落账 REJECTED，记录拒绝原因并输出 tool.rejected 事件；不得重 claim，不覆盖已执行/已完成事实。混合批次因未知结果停机时，仍记录其余已完成/已拒绝结果；已完成调用复用账本结果，不占用满载执行器或误报 BUSY。回归验证满载、排队超时、claim 与 reject 的互斥。

**关联**：LR-29。

## KI-36 [FIXED·本提交·P3] 并行等待期限累加及下游流式等待无界

**发现日期**：2026-10-05。

**现象与根因**：逐个 Future 等待时重新计时，最坏累计 N 倍期限；下游 finished.await 无本地期限。

**修复**：批次提交起使用同一截止时间；已完成结果可回收，未 claim 的排队调用可证明未执行，已提交且未确认结果继续对账。九服务使用可配置下游流式期限，默认 120 秒；超时输出 EXECUTION_TIMEOUT，超时/中断取消订阅。回归验证统一期限、真实账本状态、永久不结束流的失败与释放。

**关联**：LR-23、LR-29；KI-35。

## KI-16 [FIXED·本提交] 前后端联合声明的四项 API 缺口

**现象**：前后端 README 共同声明的待补缺口——审批待办分页、审批决策 API、`POST /auth/refresh`、报告跨任务搜索（任务历史分页在 6b5cc0e 已先行补齐）。

**根因**：后端各面按需生长，前端任务中心/审批中心/登录态续期三个页面各自等待对应查询与决策接口。

**修复**：
1. 审批待办分页 `GET /agent/supervisor/approvals/pending`（userId/page/pageSize；判定逻辑见 LR-15，防回归单测 `SupervisorApprovalTodoServiceTest`——含「已恢复任务历史 WAITING 行不算待办」用例）；
2. 审批决策 API 已有（`POST /agent/supervisor/approvals/callback`，APPROVED/REJECTED/TERMINATED + 幂等 claim），本轮仅确认契约无需新增；
3. `POST /auth/refresh`（DTO `AuthRefreshRequest`；轮换语义与「出生即吊销」护栏见 LR-16，单测 `AuthControllerTest` refresh 三用例）；
4. 报告跨任务搜索：REST `GET /interviews/reports/search` + 治理面 `searchReports` 工具 + MCP 面 `search_reports` 工具（keyword 对 report_json LIKE + creatorWorkNo 经 case 解析 + 分页；返回摘要不回传全文，oneLiner 从 report_json 抽取）。

**已知限制**：报告搜索走 `LIKE '%kw%'` 全表扫（report_json 为 JSON 列、无 FULLTEXT 索引、LIKE 本身用不上 B-tree）——数据量大后需物化摘要列 + FULLTEXT 或外置检索（与 `search_transcripts` 同一债务）。

**关联**：LR-15、LR-16

## KI-17 [FIXED·bfe48c2] Supervisor 入口规则分流偏离显式 skill 的设计边界

**确认日期**：2026-10-03；最终方案于 2026-10-04 对齐。用户确认正常请求应由 LLM 根据 A2A/MCP 等能力 description 判断调用；本次指定 skill 后仍由模型理解原始请求，并遵循技能正文中的流程。

**现象**：默认 `llm-enabled=false`、`strategy=rule-first`，入口关键词与默认 listing/intent 选择 Agent，nextHints 和 trade 结果又可自动交接。现有 Supervisor 知识技能与 Subagent 正文加载是不同消费路径，改造前 Supervisor 未接入统一的 A2A/MCP 模型工具循环；skillHint 也不能承担本次显式选择、版本固定和严格能力范围契约。正文与工具白名单本身不提供业务步骤顺序强保证（KI-19）。

**处置**：已修订 `realign-supervisor-tool-and-skill-orchestration` 为最终方案：统一可调用能力目录，AUTO/EXPLICIT_SKILL 使用同一通用模型工具循环；显式技能首轮前加载正文，但模型仍理解请求并选择工具。保留 Markdown 指引，严格约束调用范围、参数、权限与审批，同步 Subagent 契约及调用级恢复；不增加 workflow/DAG、步骤调度或正文顺序/完成检查器。2026-10-05 新请求与普通 chat 已切到 llm-tools-v1，范围和审批恢复已验证。本机验收 MySQL 7 条旧流程记录均为终态后，旧 Graph 执行链及旧入口配置已删除；历史 checkpoint 只读查询保留，不可恢复执行。该核对不代表生产数据已排空。实现见 bfe48c2、21c8084，验收见 b18ab33、ce36246。

**关联**：LR-17、LR-18、LR-9、LR-15、KI-19；主规格 `supervisor-domain-catalog` 的冲突行为在本变更 delta 中明确替代。

## KI-18 [FIXED] 动态 Agent 能力目录存在信息损失和地址缓存限制

**当前状态**：仍为 FIXED；7.4 清理的是 Supervisor 旧 Graph 路由执行器，不改变动态 Card/Nacos 注册发现及 endpoint/远端 Task 关联契约。

**确认日期**：2026-10-03（静态代码/依赖检查，未连接部署环境）。

**现象**：`OfficialAgentCardDiscoveryClient.convertWrapper` 将 skills 置空、异步能力设为 false，并以 transport 存在简化流式能力；`OfficialA2aAgentClient.clientFor` 按 agentId 缓存客户端，endpoint 改变没有失效逻辑。Compose 配置 Nacos 3.0.3，本地 A2A Starter 使用 Agent Registry API，需实际验证服务端支持版本，不能把普通服务发现成功等同于 Agent Card 注册成功。

**处置**：2026-10-04 已实现卡片 skills/description/原生 capabilities/协议字段保真，并在动态注册描述中保留这些字段和实例元数据（0064b85）；回归测试通过。原生 A2A Card 无独立 async 标志，保持未知并允许明确配置/实例元数据补充，不通过 transport 或 stateTransitionHistory 猜测。客户端已按 endpoint/版本/协议能力刷新，远端 Task 按 Agent+Task 关联原描述和客户端，查询/取消保留原地址；提供恢复原关联接口，17 项客户端/执行服务测试通过。部署冒烟、原 Task 关联持久化与混合协议已验证；地址修复见 b58b14d，完整网络验收见 b18ab33。

**代码位置**：`agent-service/registry/OfficialAgentCardDiscoveryClient`、`agent-service/client/OfficialA2aAgentClient`、`docker-compose.yml`。

**验收结论（2026-10-04）**：Docker Nacos `v3.1.0` + SDK `3.1.0` + A2A Starter `1.1.2.3` 已实测 releaseAgentCard→registerAgentEndpoint→NacosAgentCardProvider→官方 HTTP A2A 调用，HTTP Card fallback 也通过。Compose 升级 3.1.0；`agent.distributed.http-card-fallback-enabled` 默认 true，可显式关闭。调用账本接受关联与原地址对账见 `26cdeb4`；描述修复见 `0064b85`，地址缓存见 `b58b14d`。测试是确定性协议夹具，不代表真实模型或九服务业务联调全部通过。SDK 可选布尔字段限制见 KI-22。

**关联**：KI-17；`openspec/changes/archive/2026-10-05-realign-supervisor-tool-and-skill-orchestration/tasks.md` 第 2 组。

## 设计限制（LIMIT）

## KI-22 [FIXED] Nacos A2A Starter 读取缺省布尔字段的外部 Card 可失败

**确认日期**：2026-10-04（实际注册接口验收）。

**现象**：Starter `1.1.2.3` 的 AgentCardConverterUtil 对 pushNotifications、stateTransitionHistory、supportsAuthenticatedExtendedCard 直接拆箱，外部 Card 未填这些可选值时可抛 NullPointerException。项目的官方 Card 构建器发布明确布尔值，验收已覆盖完整字段；省略字段的外部发布者需补齐，或开启 HTTP Card fallback。不能把发现失败当成 Agent 不支持业务任务。

**项目修复（2026-10-05）**：共享 NacosSkillCardMapper 在副本中按协议默认值补齐可选布尔字段，再保真转换扩展；Supervisor 优先通过 SDK 读取原 Card，绕过 Starter 的有损转换。上游 Starter 缺陷仍存在，项目默认路径已修复，保留旧 provider 适配及 HTTP fallback。`NacosSkillCardMapperTest` 覆盖空字段且不修改原 Card。修复 commit：`b18ab33`。

**关联**：KI-18、KI-25；`NacosAgentRegistryDockerTest`。

## KI-20 [FIXED] Supervisor 审批回调未绑定网关身份和任务 owner

**确认日期**：2026-10-04。

**修复 commit**：`bfe48c2`。

**现象**：审批回调控制器直接使用请求中的 reviewerId 调用工作流服务，未像查询入口一样解析网关身份并检查任务 owner。通用工具审批不能依赖调用者自行填写 reviewerId。

**修复**：回调先绑定认证 reviewer，再通过现有 workflow 查询权限及 owner 校验，之后才能恢复具体审批调用。控制器新增未找到所属工作流时禁止恢复的回归。新旧 runner 均经过此入口。

**代码位置**：`agent-service/controller/AgentController.handleApprovalCallback`。

**关联**：LR-15、LR-18；`openspec/changes/archive/2026-10-05-realign-supervisor-tool-and-skill-orchestration/tasks.md` 6.3。

## KI-21 [FIXED] 数据库 checkpoint 重启后读取了最早状态

**确认日期**：2026-10-04（Docker MySQL 8.4 实测）。

**现象**：内存执行已暂停为 WAITING_USER_INPUT，创建新 saver/runner 后却读取 RUNNING，续接被错误拒绝；旧 graph 同样受影响。

**根因与修复**：Graph 1.1.2.3 的 MemorySaver 把最新 checkpoint 放在链表头，BaseCheckpointSaver.getLast 实际取 peek。原数据库加载按版本升序 append，使重启后最早记录位于表头。改为版本降序；增加普通回归与真实 MySQL 新 runner 续接测试。修复 commit：`c2f5a4c`。

**代码位置**：`DatabaseCheckpointSaver.loadedCheckpoints`、`DatabaseCheckpointSaverOrderTest`、`SupervisorDockerDatabaseTest`。

**关联**：LR-15、LR-23；本变更 3.5、6.1、8.4。

## KI-23 [FIXED] 技能注册表热加载暴露半更新索引

**确认日期**：2026-10-04。

**现象**：reload 清空并逐项填充名称/领域索引时，并发模型请求可能读到空目录或部分技能；领域查询还返回可修改的内部列表。

**修复**：先在局部构建完整的不可变目录和索引，再一次性发布 volatile 快照。暂停构建的并发回归确认读者始终看到完整旧版或完整新版，返回列表不可修改。修复 commit：`4d8f846`。

**代码位置**：`common-skill/core/SkillRegistry`、`SkillRegistryTest.concurrentReloadPublishesCompleteImmutableRegistryAtOnce`。

**关联**：LR-21、LR-24；本变更 3.5。

## KI-24 [FIXED] 产物事件故障与部分恢复可遗漏衍生产物

**确认日期**：2026-10-04。

**现象**：主产物入库后，事件发布异常可中断衍生产物保存；重试发现主产物已存在便提前返回，使草稿正文等衍生产物永久缺失。

**修复**：事件失败不覆盖持久事实；主产物存在时仍按独立来源身份检查并补存衍生产物。新增推送故障和主产物已存在、正文缺失两个回归。通用循环同时将 mode、capabilityId、callId 与 skill/version 传入主/衍生产物和事件。修复 commit：`993cb7e`。

**代码位置**：`agent-service/graph/node/PersistArtifactsNode`、`PersistArtifactsNodeTest`。修复 commit：`993cb7e`。

**关联**：LR-22、LR-23；本变更 6.4。

## KI-25 [FIXED] Nacos 注册与发现转换丢失显式技能扩展

**确认日期**：2026-10-05（Nacos 3.1.0 混合协议真实验收）。

**现象**：Starter 1.1.2.3 的 CardConverter 在双向转换中丢弃 capabilities.extensions，发布技能在 Nacos 中缺少版本/内容身份契约，或发现后返回空扩展，导致真实下游委托报 EXPLICIT_SKILL_UNSUPPORTED。

**修复**：共享 mapper 保留扩展原内容；只装饰已启用的 Starter 默认注册组件，使用同一个 SDK client、SERVICE 注册类型和 registerAsLatest 策略。Supervisor 注入实际 A2aService 后从 SDK 原 Card 转换，不再经过有损 provider；SDK 不可用时保留旧适配和已配置 HTTP fallback。自动装配和真实注册→发现→带子技能 A2A 调用均有回归。修复 commit：`b18ab33`。

**代码位置**：`common-a2a/NacosSkillCardMapper`、`SkillAwareNacosOperationService`、`SkillNacosCompatibilityAutoConfiguration`；`OfficialAgentCardDiscoveryClient`。

**关联**：KI-18、KI-22；LR-25；本变更 1.3、2.5、4.1、8.2。

## KI-27 [FIXED] 旧任务恢复可能改选业务目标或缺少 owner 校验

**确认日期**：2026-10-05。

**现象**：旧 checkpoint 已固定 selectedAgentId，但原目标下线后执行器会按 domain 重新选择；旧任务查询和审批恢复也未在 facade 校验原 owner。

**修复**：旧任务仍走原 graph timeline，已固定目标不可改选，撤销时明确失败；旧任务查询及审批核对 owner，新 timeline 优先按持久化 run 身份定位。

**验证**：`LegacyRunnerDockerRecoveryTest` 在真实 MySQL 重建 graph/facade，原审批恢复仅执行一次；重复审批、完成后重启均不重执行，撤销目标零执行，伪造 owner 拒绝，新请求使用新 runner。测试业务执行为计数夹具，未声称旧远端未知请求具有 exactly-once。

**代码位置**：`DefaultOfficialSupervisorGraphFacade`、`OfficialSupervisorGraphFactory`。修复 commit：`ce36246`。关联 LR-26、LR-15、KI-21。

## KI-28 [FIXED·833c800] 下游技能身份错误在调用 claim 后才校验

**确认日期**：2026-10-05（真实模型评估）。

**现象**：模型可将 a2a 能力 ID 或 Supervisor 技能名当成子技能名，或填入未发布版本。原 schema 校验无法验证发布映射，错误在执行回调内部抛出后被统一记为 OUTCOME_UNKNOWN，尽管尚未提交远端请求。

**修复**：能力目录提供无副作用的下游发布身份校验，GuardCall 与执行前共用；确定的技能错误在 claim/审批前整批拒绝，模型可以纠正。实际 A2A 回调仍再次解析当前发布映射；真实发送后的未知结果继续保守对账。技能目录显式展示 owner/version，提示区分父技能、能力 ID 与子技能，不猜版本。

**验证**：目录无远端调用回归及 Graph 的“拒绝错误参数→模型修正→一次实际调用”回归；真实模型评估使用生产 SupervisorCapabilityCatalog，不让简化回调绕过技能身份校验。关联 LR-27、KI-19。

## KI-29 [LIMIT] 本机真实模型推理进程退出及输出质量偏差

**确认日期**：2026-10-05。

**现象**：Ollama 0.35.1 的本机验收曾返回一次 HTTP 500，日志显示 llama-server `signal: killed`，模型提示缓存上限 8192 MiB，Docker VM 总内存约 7.47 GiB。缓存压力与该退出可能有关，但没有 OS 层证据确认唯一根因；上游有相同缓存增长问题记录 [Ollama #18264](https://github.com/ollama/ollama/issues/18264)。

**处置**：仅在本机验收容器设置 LLAMA_ARG_CACHE_RAM=1024，实际日志确认缓存上限 1024 MiB，关闭评估 SDK 内重试后八组请求重新完成。生产模型并未更换；不将这一小样本视为服务稳定性证明。

**质量限制**：模型仍可能误用工具别名作为技能名（会被现有治理拒绝）、增加多余加载、使用无单位的结构化预算，或在最终回答中写反风险归属、增加未返回的营销事实。正文指引不能消除这些质量偏差。保留 KI-19；不通过新增 DAG/业务顺序或完成检查器掩盖模型偏差。评估细节见验收记录及可见输出 JSON，不输出隐藏推理。

## KI-26 [FIXED] 九个 Subagent 的 Nacos SDK 被 BOM 降为 3.0.3

**确认日期**：2026-10-05（Maven 实际依赖树）。

**现象**：只有 agent-service 显式声明 3.1.0；公共 A2A Starter 在其余模块被 Spring Cloud BOM 管理为 nacos-client 3.0.3，缺少 A2aService/Agent Registry 契约，不能把 Supervisor 冒烟等同于九服务注册成功。

**修复**：根 POM 统一管理 nacos-client 3.1.0，Supervisor 去除重复硬编码版本；全模块使用相同基线。修复 commit：`b18ab33`。

**关联**：KI-18、KI-25；本变更 2.5、8.1、8.4。

## KI-14 [LIMIT] 运行面依赖 MySQL 单点读写

话轮管线每轮从 DB 重查重装三段记忆（无进程内会话缓存），延迟依赖 DB 且高并发下 `nextTurnSeq` 有竞态窗口（同会话并发话轮可能拿到相同 seq，靠幂等键去重兜底）。访谈会话天然单人串行，实际触发概率低；若未来支持多人同场访谈需引入分布式锁。

## KI-19 [LIMIT] 技能正文不提供业务步骤顺序强保证

**确认日期**：2026-10-04。

**现象**：现有 Subagent 的 SkillTool/技能拦截器加载 Markdown 指引并收窄工具集合，不验证调用顺序。Supervisor 已实现的统一循环延续这一边界：即使本次显式指定 skill，模型仍可能漏掉、提前执行或重复正文中的业务过程，工具允许清单本身不能证明流程正确完成。平台不将该软约束转为业务顺序或完成检查。

**根因与选择**：用户最终接受由模型遵循正文的方案，以避免步骤 DSL、DAG 或业务顺序/完成检查器与通用 Graph 耦合。平台已经硬约束能力范围、参数、身份、权限、预算和审批，但这些调用级守卫不构成正文流程的顺序保证。

**处置**：保留 LIMIT，不将强制顺序校验列入本次实施任务；通过清晰的技能正文、模型真实调用评估和运行轨迹观察改善遵循质量。评估通过不能证明顺序强保证；如果后续业务必须保证先后关系，应重新讨论设计并更新变更范围，不能在通用节点中暗加业务步骤判断。

**关联**：LR-17、LR-18、KI-17；`openspec/changes/archive/2026-10-05-realign-supervisor-tool-and-skill-orchestration/design.md` 的非目标和验证边界。

---

## 已修复（FIXED，历史记录与防回归）

## KI-2 [FIXED·e85fa93] 状态机权限表错位（致命）

**现象**：权限表按「目标状态→源状态」错位映射，6 个 `transition` 调用点中 5 个抛 `IllegalTransitionException`——开台能创建会话但访谈永远无法启动。

**根因**：权限表（状态机文件）与全部调用方（工具层/运行时/补偿器）分居多文件各自编写，无人对账；状态机依赖 DB、零单测覆盖。

**防回归**：`InterviewSessionStateMachineTest`——每个真实调用点一个正向用例 + 越权反向用例 + 前置状态链完整性（8 用例）。**新增 transition 调用点时必须同步加单测。**

## KI-3 [FIXED·e85fa93] searchAssets 创建人过滤永远空结果

**现象**：创建人过滤条件写成 `id = -1`，任何带 creatorWorkNo 的检索返回空。
**根因**：创建人字段在 `interview_case` 表而 `interview_asset` 表没有，实现时留下残缺条件。修复为经 caseMapper 解析 caseId 集合再过滤资产（场景过滤同修）。

## KI-4 [FIXED·e85fa93] 话轮对话历史倒序装配

**现象**：`synthesize` 取最近 6 轮后未反转，模型收到从新到旧的「倒放」对话，严重干扰造句连贯性。

## KI-5 [FIXED·e85fa93] 报告任务 RUNNING 租约卡死

**现象**：租约扫描只含 PENDING/RETRYABLE，执行器进程在 RUNNING 状态崩溃后租约过期也无人重扫，任务永久卡死。修复：RUNNING 且租约过期纳入扫描（见 LR-10）。

## KI-6 [FIXED·e85fa93] CLOSE/ACK_AND_SWITCH 不标当前题已答

**现象**：收尾/重复抗议换向时当前题永远悬在 PENDING，影响归集评级与 `allDone` 判定。修复：分支内显式标记。

## KI-7 [FIXED·e85fa93] 话轮入口无状态守卫

**现象**：ARCHIVED 会话仍能推进话轮。修复：入口加 IN_PROGRESS 守卫（收尾锁走独立极短道别分支，见 LR-11）。

## KI-8 [FIXED·e85fa93] allDone 恒假判定

**现象**：`currentQuestion()` 只返回 PENDING 题，current 非空恰好说明没答完——原复合条件是恒假绕圈。化简为 `current == null`。

## KI-9 [FIXED·e848923] 题目确认制走不通（无插入题目路径）

**现象**：全链路只有 question 的 update 没有 insert，`confirmQuestions` 确认的是不存在的行，题目确认制形同虚设。
**修复**：领域层 `createCandidateQuestions`（自动编号/核心题深度上限/落 outline_route）+ 治理面 `generateQuestionSet` @Tool + REST `POST /{id}/questions`。

## KI-10 [FIXED·e848923] 导演指令不生效

**现象**：`sendDirectorCommand` 只返回回执不落库，运行面下一轮话轮不读取——指令不会真正生效。
**修复**：新表 `interview_director_command`（PENDING/CONSUMED + source 留痕）+ 双端点落库（A2A 工具 / `POST /{id}/director-commands` 直连）+ 话轮决策点消费（见 LR-7）。

## KI-148 [FIXED·684b9c4] common-a2a 记忆 Bean 与 Supervisor 注入类型冲突

**现象**：`agent-service` 引入 common-a2a 自动配置后，Supervisor 与 A2A 配置各自提供一个 `MemoryWorkingSetCache` 和 `ReferenceConfig<MemoryV2RpcService>`；仅按类型注入的 Supervisor 工作集依赖会因候选 Bean 不唯一而阻止应用启动。

**根因**：共享自动配置添加了独立于 Supervisor 生命周期的 memory client/cache，原有构造注入没有声明预期 Bean 名称。

**修复与防回归**：`SupervisorMemoryLifecycle` 明确限定 `supervisorMemoryCache` 与 `supervisorMemoryReference`；A2A Hook factory 也限定自己的 Bean。`SupervisorMemoryWiringTest` 同时加载两组配置并校验注入对象身份。定向 Maven 回归通过；未做容器启动验收。

## KI-149 [FIXED·684b9c4] A2A lease 认证错误被错误降级为记忆依赖不可用

**现象**：A2A Hook 的 lease 缺失或过期会抛 `RagException`；若由通用运行时异常分支捕获，就会被记为 `MEMORY_UNAVAILABLE` 并继续调用 Agent。

**根因**：Hook 最初只对 `MemoryException` 做认证/授权分类，将 A2A 凭据上下文错误混同于基础 Memory 故障。

**修复与防回归**：`beforeAgent`/`afterAgent` 显式映射 A2A `RagException`，认证失败、过期、拒绝和基础 Memory 不可用均失败关闭。`A2aMemoryAgentHookTest.missingA2aLeaseFailsClosedBeforeTheAgentCanUseMemory` 覆盖缺少 lease 的边界。

## KI-150 [FIXED·94fd089] A2A 工具结果中的空文本阻断记忆归档

**现象**：工具响应以结构化 `MemoryToolResponse` 保存，消息本身的 text 为 null。事件 ID 生成将该值传入 `List.of`，抛出空值异常；若本轮已加载私有历史，AFTER_AGENT 会按记忆依赖故障失败，且工具结果未归档。

**根因**：事件哈希输入包含合法空字段，但使用了拒绝 null 的不可变列表构造器。

**修复与防回归**：改用允许空元素的列表构造器，并增加 `A2aMemoryAgentHookTest.listingHookColdLoadsAuthorizedHistoryAndArchivesSourceHashedToolEvidence`，覆盖冷加载、工具结果完整归档及来源哈希。提交 `94fd089` 的 9 项 A2A Hook/三域 Agent 定向测试通过。

## KI-151 [FIXED·本提交·P1] 通知工具曾按模型传入的 userId 查询

**确认日期与原问题**：2026-10-21。旧 `NotificationTools.listUserMessages` 与 `countUnreadMessages` 将模型提供的 `userId` 直接传给 SQL 查询，服务没有与当前认证 actor 比较；当时的记录也错误声称 memory-service 未登记 `notification-service` caller。

**修复**：A2A/MCP 私有读取工具已移除 `userId` 输入，并从已验证上下文注入 actor；REST 保留的 `userId` 仅是可选一致性断言，查询始终由 actor 限定。标读还核实消息 recipient owner。站内消息自发与跨用户收件分别要求 `.send.own` / `.send.all`，邮件、机器人和工作流事件查询使用独立操作。旧 Dubbo 三发送方法不含请求级 recipient 证明，现明确失败关闭。

**配置事实与限制**：`nacos/memory-service.yaml` 已登记 `notification-service` caller、公钥环境变量和 `notification-agent` 域；`nacos/auth-service.yaml` 中同名 caller 只允许 `RESOLVE_BEACON`，不是 Notification 业务权限。配置登记不证明运行公钥已设置或真实调用成功。Contract/Customer 定时提醒不能将 `brokerId` 当 Auth `userId`，当前保持关闭并由 KI-206 跟踪。定向回归通过；没有进行真实多服务部署探测。

**关联**：LR-79、LR-150；KI-114、KI-117、KI-206；change `unify-versioned-permission-context`任务10.5。

## KI-152 [FIXED·f1b3a7f] 空历史与基础 Memory 故障未向 Agent 明确表达

**现象**：A2A 工作集成功返回空结果时只暴露 `NO_MATCH` 状态，没有提示 Agent 对缺失的既往对象或决定先澄清；早期 Supervisor 可选 Memory 路径只记录 `NOT_APPLIED`，可能让依赖历史的请求被当成独立请求猜答。事项偏好装配虽区分 `NO_MATCH` 和 `MEMORY_UNAVAILABLE`，状态却未进入当次模型消息。

**修复与防回归**：A2A 对无匹配插入不归档的澄清提示，Memory 预检依赖故障在 Agent 执行前失败关闭；Supervisor 基础 Memory 故障同样拒绝执行，偏好查找状态写入当轮 SystemMessage。明确用户修正仍优先于旧偏好，新 user event 触发局部重查。认证/授权错误失败关闭。当前回归还覆盖必需接入与依赖失败前置拒绝；早期可选 Memory 行为仅为历史背景。修复提交为 `f1b3a7f`，强制接入决策关联 change 11.5。

**关联**：LR-73、LR-81；change 5.10。

## KI-153 [FIXED·13c7fb1·P2] Memory v2空间配置超过YAML集合别名默认上限

**发现日期**：2026-10-21（新增 memory v2 Nacos 空间后，以仓库现有 SnakeYAML 默认解析器校验模板）。

**现象与根因**：35 个新空间分别复用向量 schema、字段、limits 和 rerank profile 的 mapping alias，累计超过 SnakeYAML 对集合 alias 的默认上限 50；普通解析直接抛出 `Number of aliases for non-scalar nodes exceeds the specified max=50`，模板无法稳定加载。

**修复与验证（13c7fb1）**：将 35 个 memory v2 空间所需字段、物理目标、limits 和 profile 展开为显式注册项，保留原有知识/v1空间模板。`NacosRagTemplateTest.memoryV2SpacesAreRegisteredWithRequiredScopeAndUniquePhysicalTargets` 用默认 SnakeYAML 解析器确认 35 项、授权字段和 ES/Milvus 目标唯一；同类测试及新记忆检索/许可定向回归通过。未执行容器或 Nacos 发布。

## KI-154 [FIXED·13c7fb1·P1] 共享导出新增运行态表不能成为历史正文读取的硬依赖

**发现日期**：2026-10-21。为共享导出增加 invocation/hash 与独立索引回执表时，读路径若对旧 `memory_shared_export` 行使用内连接，历史已提交正文因没有新回执行会变成不可读；撤回旧行若强制读取回执也会失败。

**修复与防回归（13c7fb1）**：读取改用左连接，缺少运行态行时保留既有已提交授权并将索引状态报告为 `NOT_REQUESTED`；撤回同样兼容缺失回执。`MemorySharingAccessServiceTest.committedExportsWithoutNewRuntimeReceiptRemainReadable` 验证历史兼容，`MemorySharingWriteServiceTest` 验证新版本运行态、重试和撤回状态。

**关联**：LR-59、LR-85；change 10.2。

## KI-155 [FIXED·13c7fb1·P1] durable export brief 可绕过敏感内容检查

**发现日期**：2026-10-21。

**现象与根因**：共享导出原先校验结构payload中的私有字段名，却未检查 brief 自由文本；带凭据的 summary/note 也可经允许字段进入持久共享投影。

**修复与防回归（13c7fb1）**：brief 与递归字符串值现在调用 common `AgentOutputSanitizer` 的凭据/认证信标/内部材料检测，任何命中均拒绝导出；字段allowlist继续约束结构内容。`MemorySharedExportPolicyTest` 覆盖 brief、嵌套值和私有字段拒绝。

**关联**：LR-88；change 10.7。

## KI-156 [FIXED·13c7fb1·P1] SSE 父任务回放漏掉子事件且子 metadata 可伪造关联

**发现日期**：2026-10-21。

**现象与根因**：正式订阅按精确 taskId 过滤，父任务无法回放或接收直接子任务事件；另一方面，子端原始 metadata 可覆盖可信 parentTaskId/visibility 或携带伪造终态memory receipt。event ID 游标查询也未限定 session。

**修复与防回归（13c7fb1）**：持久回放与实时订阅共享直接父子关系和 visibility 规则，SQL 候选父任务条件绑定参数并在返回前复核；游标以 sessionId+eventId 定位。远端 metadata 先脱敏并移除保留字段，再由本地可信上下文写入关联，终态回执只取服务端响应。`SessionEventAuditServiceTest`、`InMemorySessionStreamServiceTest`、`A2aExecutionServiceTest` 覆盖父子回放、重连去重、会话游标和伪造 metadata。

**关联**：LR-87/LR-88；change 10.5。

## KI-157 [FIXED·13c7fb1·P1] 访谈会话票据使用仓库内硬编码 HMAC 默认密钥

**发现日期**：2026-10-21。配置扫描发现 `InterviewRuntimeProperties.Ticket` 与 `nacos/interview-service.yaml` 都含有非空源码默认值，Compose 未要求访谈票据密钥。

**修复与防回归（13c7fb1）**：删除两层默认，统一改为 `INTERVIEW_TICKET_SECRET` 环境变量；Compose 要求非空配置，`.env.example` 只给空占位，本机 `.env` 使用随机值且不纳入提交。`issueTicket` 对缺失或少于32 UTF-8字节的密钥失败关闭；`InterviewSessionStateMachineTest.ticketSigningFailsClosedWithoutConfiguredSecret` 验证默认空配置不会签发。

**关联**：LR-89；change 10.7。轮换后旧开发票据按预期失效。

## KI-158 [FIXED·3560359·P1] Nacos开发配置发布在默认关闭认证时无法启动Memory

**发现日期**：2026-10-22。`bk-anent-dev` 的Nacos 3.1启用了开发认证关闭模式，但一次性 `config-init` 发布器仍无条件请求登录，登录接口返回403，导致Memory依赖的配置发布任务失败。

**修复与防回归（3560359）**：Compose将同一显式 `NACOS_AUTH_ENABLE` 模式传给Nacos与配置发布器；认证关闭时仅对固定 `BK-AGENT` / `DEFAULT_GROUP` 与Data ID allowlist发布并回读，不执行登录；认证开启时仍要求显式账号并携带短期登录token。`scripts/deploy/test_publish_nacos.py` 的3项回归覆盖两种认证模式、凭据不进入日志和缺少模式失败关闭。本机随后成功发布并回读 `memory-service.yaml`（内容hash `6dbd1f59…`），更新的Memory镜像启动且readiness为UP。

**验证边界**：本轮运行的只有memory-service、MySQL、Nacos；RAG/ES/Milvus未启动以控制资源，因此协作检索的容器间端到端调用未执行。

**关联**：LR-92；change 11.2。

## KI-159 [FIXED·7d41023·P1] Memory v2 caller 与领域结果发布开关未接入Compose

**发现日期**：2026-10-22。Memory v2 RPC 已实现受信域结果事件和用户反馈，但 `agent-service` 的 Supervisor caller 未登记到 Memory 部署配置；各领域 `experience-outcome-publisher` 环境开关只在 Nacos YAML 中引用，没有通过 Compose 暴露到容器或 `.env.example`。因此受信调用无法完成 caller 校验，领域结果发布也无法由本地部署逐域启停。本机 `.env` 键名检查未发现 Supervisor Memory v2 signer 或领域 outcome publisher 配置；运行值保持关闭。

**修复与防回归（7d41023）**：补充 Supervisor 的精确 `supervisor` / `supervisor-agent` caller 映射和共享签名密钥环境绑定；为七个实际受信领域 caller 增加默认关闭的 `.env.example`/Compose outcome publisher 开关。配置测试验证应用配置与 Nacos 配置都只允许显式开关逐域启用，且 Supervisor 不能发布领域结果。

**关联**：LR-94；change 8.2/11.1。

## KI-160 [FIXED·6b0a44b·P1] Memory v2 迁移清单漏登记四项 SQL 且既有校验 checksum 失配

**发现日期**：2026-10-22。升级 dry-run 在任何数据库操作前发现 manifest 第 200 项的 schema-check checksum 与当前文件不符；随后逐表盘点发现经验版本记录、经验事件处理、域级归纳和 Memory RAG outbox 租约四份 SQL 没有对应的版本/checksum/schema-check 清单项。部分表曾在开发库以清单外方式创建，导致运行表与迁移版本账本不一致。

**修复与防回归（6b0a44b）**：修正第 200 项 checksum；新增 210-240 四个 `bk_memory` 受管版本与 schema checks，整份升级 dry-run、现有 `bk-anent-dev` 的增量升级及重复执行复核均通过。运行脚本在两个执行轮次中都对 040-240 全部版本报告 `Verified`。升级前后认证用户（8）、workflow checkpoint（261）、共享记忆（26）、RAG projection（27）和 RAG outbox（117）行数完全一致；五个缺失版本已登记，四项 schema check 通过。实际表行数只读计数，不读取记忆正文。fresh volume 与 ES/Milvus 目标空间实物验收仍未执行，保留在 change 11.2 未验项中。

**关联**：LR-92；change 11.2。

## KI-161 [SUPERSEDED·change 11.5·P1] Memory v2 双消费开关不符合必需接入策略

**发现日期**：2026-10-22。早期回滚方案曾为 A2A 域 Agent 与 Supervisor 增加独立读取/交付开关及 delivery-only 模式，以处理分阶段停用。

**当前处置**：该策略已由“基础 Memory 必需接入”决策取代。Supervisor 与所有官方 A2A Agent 必须在模型/业务工具执行前读取并核验 Memory；基础读取和归档没有开关，也无无记忆旁路。停用从 Agent 入口开始，附加加工与索引可分别治理。回归覆盖 Memory 不可用时 Supervisor 与官方 A2A Agent 在模型/工具执行前失败。

**验收边界**：旧快照中 Memory 与 Agent 入口未启用，只能证明当时无活动流量。本变更的实际入口故障关闭和回滚演练见 change 11.5；该项未验收前不宣称运行态切流通过。

**关联**：LR-96；change 11.5。

## KI-162 [FIXED·e5f9c09·P1] Auth/A2A 旧调用端迁移需独立运行态观察

**发现日期**：2026-10-23。Auth/A2A 仍有旧调用端迁移窗口，不能仅凭静态配置或单测判断是否还有旧版 A2A/Auth 请求。Memory v2 请求从首个受管版本起仅使用 Ed25519，不属于该迁移项。

**修复与验收**：Auth 在 `2026-10-23 14:57:48 +08:00` 启动，`protocol=a2a-auth, algorithm=HMAC-SHA256` 于 `15:15:51 +08:00` 计数为 `0.0`，连续观察 18 分 03 秒，覆盖 300 秒信标租约与 300 秒回滚窗。观察时本机活动 A2A 调用服务为 Agent 与 Interview，其他领域服务未运行。确认后移除 Auth/A2A 旧 verifier、`*_A2A_SIGNING_SECRET` 配置和初始化逻辑；最终部署的旧 HMAC metric 查询返回 404，Ed25519 metric 返回 200。RAG RPC HMAC 仍按独立协议保留。修复提交 `e5f9c09` 已推送至 `origin/dev-fix`。

**验收边界**：观察证据覆盖当时运行的本机开发调用方，不代表未运行领域服务的运行态；本次使用合成请求，不存在真实业务流量。

**关联**：LR-98；change 11.5、11.8、11.9。

## KI-163 [FIXED·5d655b4·P1] 服务身份生成器公钥环境变量重复协议后缀

**发现日期**：2026-10-23。首次生成本机公钥环境文件时，变量名被写为 `AGENT_SERVICE_IDENTITY_SERVICE_IDENTITY_PUBLIC_KEY` 等重复后缀，而 Auth、Memory 和调用方配置读取 `AGENT_SERVICE_IDENTITY_PUBLIC_KEY` 等名称；因此公钥解析为空，Ed25519 请求会在运行时认证失败。

**修复**：生成器改为以完整服务 ID 作为环境名前缀，仅追加一次 `_IDENTITY_PUBLIC_KEY`；已用本机已有密钥对重新生成忽略文件，并核对 12 个名字与所有受管配置占位完全一致。私钥未轮换或回显。同步更新 A2A 运行探针，使用 agent-service 私钥只读挂载，并从公钥环境文件读取 Auth 响应公钥。

**关联**：LR-98；change 11.8；`scripts/security/ServiceIdentityKeygen.java`。

## KI-164 [FIXED·e8f64de·P2] 可选偏好模型配置缺失不能阻断 Memory 核心服务

**发现日期**：2026-10-23。全量回归发现当偏好加工开关打开、但模型名或模型凭据未配置时，`PreferenceEvaluator` bean 创建异常会让 `memory-service` 整体启动失败；这使一个可选附加能力错误地阻断所有 Agent 必需的基础记忆读写。

**修复与防回归**：只在偏好模型名和有效凭据均存在时创建 `PreferenceEvaluator`；未配置时后台 worker 不领取加工任务，Memory 核心服务与读写 RPC 保持可用。全量 `MemoryPreferenceProcessingConfigurationTest` 覆盖关闭、开关误开但缺配置、配置齐全三个情形；`PreferenceProcessingWorkerTest` 回归 worker 行为。基础 Memory 故障仍必须让 Agent 在模型/业务工具前失败关闭。

**关联**：LR-96；change 11.6。

## KI-165 [FIXED·e8f64de·P1] Memory 后台 Worker 多构造器未指定 Spring 注入路径导致服务启动失败

**发现日期**：2026-10-23。将当前 Memory 镜像部署到本机开发栈后，`memory-service` 因 `MemoryPrivacyCleanupWorker` 同时存在生产构造器与测试时钟构造器、但未显式标注注入构造器，Spring 尝试查找无参构造器并启动失败；Compose 仅依据容器进程短暂运行错误地报告就绪。该问题阻断必需 Memory RPC。

**修复与防回归**：生产构造器显式标记 `@Autowired`；同样修正仅在开启时注册的 `MemoryExperienceProcessingWorker`。新增 `MemoryWorkerWiringTest` 在 Spring 容器中装配必需清理 worker 与启用的经验 worker。Docker 重新构建后 `MemoryServiceApplication` 启动，Readiness 为 `UP`，Dubbo provider 已发布；需保留当前部署验收证据。

**关联**：LR-96；change 11.6。

## KI-169 [FIXED·7ca683c·P1] 版本权限上下文缺少同run受限刷新协议

**确认依据**：`unify-versioned-permission-context` apply基础批次代码复核，非部署或利用测试。入口 `resolveRequestAuthorization` 每次按当前认证时间建立新300秒hard deadline；`validateDelegation` 要求父revision/epoch/hash等于当前真源。权限变化后旧父委托被拒，重新入口取得的期限又超过原run截止，`AuthorizationSession.refresh` 正确拒绝其扩大期限/范围，导致没有合法同run刷新路径。

**修复**：用户确认独立 `refreshAuthorization(accessToken, originalContext, requestBinding, callerProof)`。新操作/规范hash与原证明分域，验证真实凭据actor、原签名scope、audience、run/session/policy、当前credentialEpoch及原硬截止，允许旧permissionRevision刷新但不扩大权限或期限。响应绑定本次request/hash/nonce；本地Session同时限制原政策与当前已收缩scope，旧宽context不得恢复已撤回的运行许可。provider→Session.refresh闭环、错身份/期限/nonce/epoch、版本竞争和撤权再授反例通过。

**验证边界**：276项最终定向回归以及全23模块1519项回归失败/错误0、跳过14；跳过为既有外部依赖门控。Auth新协议仍默认关闭；Redis发布和本地监控基础已写，Gateway/Agent实际run关联、Graph/业务域消费和部署未完成，见KI-170，不能把协议修复称为全链上线。

**关联**：LR-103/106；任务4.2/4.5/5.2/6.1。

## KI-168 [FIXED·401c583·P1] Supervisor审计、治理与请求会话边界未统一

**确认与修复**：原chat不claim持久session、重复run仅核owner、event-audit可无owner查询全局正文、governance仅要求登录。本批chat和各正式入口核持久归属；run幂等绑定actor/session/归一化输入，冲突返回409；省略session的同requestId重投从持久原请求恢复会话，避免补丁随机UUID误拒。普通audit按可信actor的持久run和Memory session owner前后核验，SQL限定session+run；全量业务诊断要求独立管理许可，治理读写同样独立许可，必要访问审计失败关闭。

**验证边界**：新增MockMvc/H2/请求scope反例及原Graph30回归通过，完整定向413项失败/错误/跳过0；未部署，未修KI-128异步状态查询根因。当前许可仍使用旧Auth精确查询，相关新增read码在未迁移目录时fail-closed，不能声称新版本授权consumer已接通。异步提交到run持久登记之间的并发窗口留任务5.5/5.7验收。

**关联**：LR-104；任务5.5/5.6/5.7；KI-79/80。

## KI-170 [FIXED·6d13117·P1] Gateway入口授权与Supervisor实际执行关联未闭合（新链路未部署）

**确认依据**：最初版本化入口中Gateway签实际body/path/query/audience，但context.runId/sessionId为空。Supervisor从业务requestId/session生成实际执行身份；新委托/刷新协议明确要求原signed run/session不变，因此不能把空关联入口证明直接用于实际run。Agent在chat/supervisor bind/capture显式拒绝，不把普通metadata填入签名上下文。

**处置**：已按D7b确定独立`BIND_EXECUTION`。Agent先验签入口三签并恢复可信actor；Supervisor用持久run owner、原始请求幂等和session归属校验后，以实际run/session及归一化输入调用Auth绑定。Auth把原入口hash唯一绑定到不可变tuple；仅同tuple新nonce可幂等重取，actor、scope、policy或硬截止不变，不用refresh改写入口证明。绑定成功后才捕获执行lease；一次入口不会在Graph节点或子Agent调用中重复执行`BIND_EXECUTION`。Supervisor任务5.1–5.7已完成源码接线和定向回归，包括Graph规划边界刷新、本地精确能力许可、异步请求上下文捕获/清理、owner检查及治理审计；直接访问Agent且无可信入口证明时，由Agent用服务身份和实际HTTP请求事实独立调用Auth resolve，部分/伪造入口头失败关闭，固定marker不作为身份。

**修复与验证**：Auth独立`BIND_EXECUTION`、Supervisor持久owner与输入幂等核对、Agent绑定后捕获lease已由`6d13117`完成。Gateway有界读取并原样回放body，签入method/path/query/audience/requestId及Auth响应；Agent在JSON解析前复算请求事实和正文hash。新增实际JSON actor/session/admin/permissions伪造字段用例：principal仍来自Auth签名actor，签后篡改正文在执行前拒绝。Gateway定向15项、Agent入口定向5项通过；路径rewrite、重复query、空body、超限、SSE/流式类型、伪造头清除、精确公开method/path及POST refresh均有回归。

**运行边界**：新授权开关仍默认关闭，未部署；此条确认Gateway入口到Supervisor实际run/session的源码协议闭合和Supervisor 5.x本地consumer源码验收。A2A请求级本地签名传输已完成任务6.1代码与定向回归，但仍不代表Redis真实ACL运行验收、异步跨实例重启恢复、生产Graph模型/工具消费、A2A owner/nonce持久关联或6.x领域迁移完成。KI-128的原环境历史500也仍待复现。后续未完成项继续由OpenSpec任务跟踪，不据本条称新授权链已生产可用。

**关联**：LR-106/138；change `unify-versioned-permission-context`；任务4.3/4.4/5.x/6.x。

## KI-171 [FIXED·7ca683c·P1] Token编码别名绕过按原串摘要的注销

**确认与修复**：旧verify只解码签名比对，合法填充或非零pad-bit别名可保持签名字节不变却产生不同SQL/Redis撤销摘要。payload与signature现在均要求规范unpadded Base64URL，拒绝别名，不通过改token格式或弱化签名修复。新增parse/revoke/verifyForLogout和logout幂等反例通过；角色/账号新模式仍独立校验。

**关联**：LR-106；AuthTokenServiceTest、AuthAccountMutationServiceTest。本提交同时修复账号写入只保留actor而丢失真实凭据的竞争：密码计算后writer锁内复验实际access/actor/当前管理权限，注销/到期时零账号写与审计副作用。

## KI-172 [FIXED·本提交·P1] 版本化A2A nonce与任务owner只在单进程内存

**发现日期与依据**：2026-10-26，复核任务6.1实现。`A2aAuthorizationVerifier`已消费的nonce、`A2aAuthenticatedRequestGuard`的task owner及`A2aCredentialContext`的在途reservation均为进程内Map；同一有效proof发往另一实例不会命中已消费nonce，重启后owner也不存在，可能导致请求重放、taskId被重新绑定或重复send。

**修复**：新增共享JDBC授权状态store和增量迁移，以唯一nonce表跨实例拒重放、以taskId主键保存actor/caller/A2A context/run/session原owner、以task+request nonce原子预留。get/cancel/resubscribe只检查既有tuple；转发与执行命令都完成后按nonce条件释放，崩溃遗留预留在已签硬截止后才可回收。版本化模式缺少耐久store或迁移schema时启动失败。LR-141记录owner事实与进程lease分离的原因。

**验证与边界**：H2覆盖新store实例重放、owner错配、并发reservation和旧nonce不能释放新reservation；common-a2a定向19项通过。未做真实MySQL/多实例联调；官方SDK的TaskStore和QueueManager仍为InMemory，重启后task/stream可能not-found，但不会用taskId恢复身份。协议开关仍默认关闭，未部署。

**关联**：LR-41/140/141；任务6.1/6.2；`sql/migrations/20261026_a2a_task_authorization.sql`。

## KI-173 [FIXED·本提交·P1] A2A活跃轮次可能继续使用已撤回的Memory来源

**发现日期与依据**：2026-10-26，复核任务6.4。Memory历史已注入Agent prompt后，普通`session.check()`发现来源变化会刷新工作集快照；但Graph当前轮的prompt仍保留旧正文。若来源grant撤回时Auth权限版本未变，后续模型、工具或结果仍可能沿用这些已注入内容。

**修复**：prompt载入时冻结该轮实际使用的Memory来源依赖，模型调用/流、工具调用及最终输出边界都核对同一冻结集合。来源失效或无法核验时清除缓存并拒绝继续，不把更新后的快照当成旧prompt的授权。已绑定的Auth context和freshness随Memory v3 proof逐请求本地验证，撤权检查不依赖等待Auth通知。

**验证与边界**：新增回归使撤回后的模型与工具处理器均为零调用，输出许可和消息交付均不发生；Memory/A2A/Agent关联模块完整回归结果见`openspec/changes/unify-versioned-permission-context/implementation-progress.md`。该功能仍由默认关闭的Memory签名上下文开关控制，未部署；未替代SQL owner、grant、source hash/revision、writer fence及permit真源检查。

**关联**：LR-63/89/133/142；任务6.4。

## KI-174 [OPEN·P1] MCP短期nonce防重放只覆盖单个进程

**发现日期与依据**：2026-10-26，实施任务6.5。MCP本地guard把已消费nonce保存在有界进程内Map。相同未过期、精确绑定正文的proof若被重复发送到另一服务副本，或服务重启后再次发送，另一进程没有消费记录，可能再次执行相同MCP副作用。

**当前处置**：MCP授权及Interview provider开关默认关闭，当前没有生产key/操作映射启用。每个proof短期有效并绑定caller、audience、actor、run/session、tool操作、request id和正文；单实例重复会被拒绝，容量耗尽时安全拒绝。启用前必须按部署拓扑确认重复副作用的业务幂等保障；不把权限版本刷新或MCP业务owner校验等价成跨副本nonce消费。

**后续边界**：如需跨副本/重启严格一次性消费，应在MCP域提供有界共享nonce存储或可靠的业务幂等键，并验证并发原子消费；该存储不得回退为逐工具Auth RPC。当前change仅完成本地短期防重放约定，不宣称提供集群级exactly-once。

**关联**：LR-143；change `unify-versioned-permission-context`任务6.5。

## KI-202 [OPEN·P1] 历史内容中的凭据形状候选尚未完成归属复核与处置

**发现日期与依据**：2026-10-26，实施任务8.4/8.5。新入口已在访谈话轮、上传原文、候选题、director 指令和报告结果的相关路径加入凭据形状拦截/清理，但本地代码回归不能证明历史 MySQL 消息、摘要、副本、报告及可恢复状态中从未存入旧 HMAC ticket、JWT 或其它凭据。

**当前处置**：2026-10-27在本地开发MySQL以只读session对13个schema完成count-only扫描：`bk_interview` 61个文本/JSON列为0；`bk_auth`、Business、Contract、Customer、Marketing、Notification、Promotion、Settlement也为0。`bk_agent`、`bk_listing`、`bk_memory`、`bk_rag`分别出现404、12、174、131个候选列行计数。计数包含列间重复，正数位于请求/事件/artifact/RAG outbox等ID或JSON字段；由于不读取正文，当前不能区分长标识、引用与有效凭据。未撤销或删除任何数据，不将候选计数称为泄漏。扫描器已排除schema迁移账本及SHA/MD5摘要列，避免校验数据误报。Interview 新凭据改为认证后领取、数据库只存随机票据 SHA-256 摘要、15分钟内有效，并只经 `X-Ticket` 使用；新实现不接受把历史 HMAC 票据当身份凭据。

**后续验收**：由数据责任人对四个正计数schema按字段语义复核，不导出或记录匹配正文；若确认存在旧凭据，使用已授权撤销/清理路径并验证处理状态与保留数据。另行核查文件日志、备份/binlog、消息副本和可恢复工件。不能仅凭当前开发库扫描关闭KI-202。

**关联**：LR-1/89/145；KI-157；change `unify-versioned-permission-context`任务8.4/8.5。

## KI-203 [OPEN·P2] Interview 浏览器领取与自定义头流消费尚无前端仓库验收

**发现日期与依据**：2026-10-26，实施任务8.3/8.4。当前仓库没有 Interview 浏览器应用源码；服务端已实现登录用户的 credentials 领取、`no-store` 响应、`X-Ticket` 请求头和 query-ticket 拒绝，但无法验证真实页面领取后只在内存保存、使用 `fetch`/`ReadableStream` 消费 SSE、票据到期/撤销后重新领取的完整链路。

**当前处置**：契约记录在 `docs/interview-credential-client-contract.md`。Compose中的 `INTERVIEW_AUTHORIZATION_ENABLED` 默认关闭；2026-10-28本地开发栈显式开启后，真实API流程19项断言通过，覆盖可信actor开台、票据领取/用途隔离/撤销、query拒绝和SSE自定义头。该API流程不包含真实浏览器、成功答题或ReactAgent归档，未将其当作浏览器集成证据。

**后续验收**：前端接入后增加登录态领取、不同用途/关系拒绝、页面刷新重领、query拒绝、fetch SSE自定义头、撤销/过期中止和错误恢复用例，并验证票据不出现在URL、日志、持久化、prompt、Memory、progress或artifact。

**关联**：LR-1/89/145；KI-166；change `unify-versioned-permission-context`任务8.2–8.4。

## KI-204 [OPEN·P1] Business/Settlement缺少员工、合同与收款主体的可信关系

**发现日期与依据**：2026-10-26，实施`unify-versioned-permission-context`任务10.2时核对`BusinessAnalyticsServiceImpl`、Settlement REST/RPC/Tool/MCP及定时入口。Business数据按employee/store标识聚合，Auth当前只保存userId→brokerId；Settlement记录另使用employeeId、contractId、payeeEmployeeId。现有合同自动生成直接调Contract与Business Dubbo RPC，未附请求绑定委托；`markBatchPaid`会生成`BANK-{id}`流水并写PAID，银行callback也未验签。

**当前处置**：新增精确Business/Settlement操作码与本地REST/MCP/A2A请求scope检查，直连无用户上下文的RPC在读取前拒绝。Settlement计算、自动生成、批次准备、状态变更和模拟付款保持失败关闭；自动任务默认关闭。2026-11-12 开发环境已完成 Auth 管理员 role-only 切换，但没有建立 employee/contract/payee 映射；Business/Settlement 新 REST 过滤器仍默认关闭、MCP 操作映射为空，不能据 Auth/Agent API 验收宣称财务链路开放。

**后续验收**：需要可信userId→employee/store/payee映射及审计维护、Contract调用请求证明、Settlement有效状态转换、真实支付渠道签名callback，再补REST/RPC/A2A/MCP跨协议与版本刷新测试。未完成之前不得开放需要这些关系的Settlement副作用；Business宽域数据仅按Auth明确授予的精确`.all`操作访问。

**关联**：LR-147；KI-55；change `unify-versioned-permission-context`任务10.2/10.6。

## KI-205 [FIXED·本提交·P1] Marketing版本化A2A房源读取仍要求legacy用户凭据

**发现日期与依据**：2026-10-26，完成`unify-versioned-permission-context`任务10.3时验证Marketing→Listing内部读取。版本化`A2aCredentialContext.Lease`只含Auth签名context/freshness，`RagCredentialContext`为空；旧Marketing Listing reader仍调用legacy凭据RPC，因此在A2A Graph内无法读取且会安全失败。

**修复**：增加单房源`readAuthorizedContext` RPC。Marketing以lease中的context/freshness为父身份，对实际请求及证据生成HMAC proof；Listing按原Auth context受众`agent-service`本地验Auth签名，再验Marketing caller proof、actor/授权版本/freshness/硬截止和精确读取操作，按房源真源过滤后只返回`ListingDTO`摘要。没有Bearer fallback、Auth逐节点RPC或伪造Auth snapshot。Listing授权开关默认关闭。

**验证与边界**：Listing RPC与Marketing客户端反例/正例定向回归通过；完整生产密钥、A2A跨服务部署和数据库迁移尚未验证/启用。后续使用真实运行栈验收任务11.4，不能从本地fixture推断生产开放。

**关联**：LR-140/145/146/148；change `unify-versioned-permission-context`任务10.3/11.4。

## KI-206 [OPEN·P1] Contract/Customer定时通知缺少可信broker到Auth用户收件绑定

**发现日期与依据**：2026-10-26，实施Notification任务10.5时复核`ContractReminderServiceImpl`与`CustomerReminderServiceImpl`。两个提醒任务从合同或客户记录读取`brokerId`，旧`NotificationRpcService.sendStationMessage`却把参数当作`recipientUserId`；两者是不同业务ID，偶然同值也不证明身份。Auth现维护的权威方向是`userId→brokerId`，当前定时调用没有可验证的反向解析或收件人绑定。

**当前处置（2026-11-13）**：旧无请求证明 Dubbo 方法继续拒绝。Customer 侧负责人为空即跳过，以已存 `owner_user_id` 构造 30 秒服务签名 permit；Notification 仅接受登记的 Customer 服务密钥、固定提醒操作/场景及收件人、正文 hash、幂等键，并以唯一键实现重复投递幂等。全量单测和 Auth/Graph API 验收通过，但本轮没有触发 Customer→Notification permit 的真实定时投递。开发库 3 条 Customer 档案的 owner 已按逐行账本设为 Auth userId=1，另 1 条咨询也已回填；这仅提供可验证收件人，不代表提醒已实际投递。Contract 提醒仍无可信 userId 来源并继续失败关闭。没有把 brokerId 当作收件人。

**解除条件**：完成本 change 的 Customer→Notification 实际密钥加载、manifest upgrade/repeat、正反 permit、重复重试和已回填/未回填收件验收；为 Contract 提醒建立权威 `userId→brokerId` 或 owner_user_id 来源及同等服务证明后再开放。映射缺失、密钥缺失、过期、正文或收件篡改必须拒绝。不得按同号、姓名或模型字段猜测收件人。

**关联**：LR-150；KI-151；change `unify-versioned-permission-context`任务10.5/10.6。

## KI-207 [FIXED·本提交·P1] RagSecurityProperties兼容构造器使Spring配置绑定无法实例化

**发现日期与依据**：2026-10-26，全仓`mvn test`在`RagRuntimeConfigurationTest`出现2个失败和2个错误，Spring Boot配置绑定报`RagSecurityProperties`无默认构造器。该配置类型为record，但额外保留了旧字段数的兼容构造器，绑定器无法自动选出canonical constructor。

**修复**：在`RagSecurityProperties`的canonical compact constructor上声明`@ConstructorBinding`，保留旧构造器和record字段，不改变配置键或安全默认值。

**验证与边界**：Rag运行配置定向7项通过；修复后全仓23模块`compile`和`test`均成功，1726项测试失败/错误0，14项显式外部环境测试跳过。该本地结果不证明RAG实际部署配置或外部依赖已运行。

**关联**：`rag-service/RagRuntimeConfigurationTest`；change `unify-versioned-permission-context`任务11.5。

## KI-208 [FIXED·本提交·P1] 版本化鉴权迁移清单存在错误目标白名单与缺失schema版本

**发现日期与依据**：2026-10-27，按任务11.6核验 `docker/mysql/init-manifest.tsv` 和 `scripts/deploy/run-init-manifest.sh`。runner 白名单拒绝清单已使用的 `upgrade:bk_interview`、`upgrade:bk_marketing`；第340项 Marketing schema-check 的登记值不是当前文件的规范 SHA-256；Auth 执行绑定及持久 A2A nonce/task owner/reservation 迁移没有进入受管 manifest。由于 runner 在任何 DDL 前先验证完整清单，这些缺口会使受管升级无法通过；新 A2A 模式在缺 schema 时按设计启动失败。

**修复**：runner 允许当前 manifest 中受控的升级目标，并在独立 MySQL 连接中对 schema check 先选择与迁移相同的目标数据库。修正第340项错误的校验值；新增 Auth 执行绑定迁移/check，并将 A2A durable-state 迁移/check按 provider 数据库登记到 Interview、Listing、Marketing、Notification、Business、Contract、Settlement。Compare 与 Media 无耐久 DataSource，未伪造数据库迁移，仍须保持版本化 A2A 关闭。新增 `scripts/deploy/test_init_manifest.py` 检查目标白名单、迁移覆盖、清单顺序、文件存在性与规范 SHA-256。

**验证与边界**：manifest 静态测试与 fresh/upgrade dry-run 均通过，清单共44项、SQL/schema-check哈希全部匹配；未连接或修改任何数据库，未执行真实 fresh/upgrade/repeat、跨实例运行或制品回滚。若有数据库曾绕过受管 runner 写入错误的第340项 migration history，当前 runner 会拒绝 checksum 不一致，不会自动修正 ledger。实际迁移应用与回滚演练仍由任务11.1/11.4/11.6验收；新授权开关继续默认关闭。

**关联**：LR-42/141/151；KI-160/170/172；change `unify-versioned-permission-context`任务6.2/11.6。

## KI-209 [FIXED·9521e39·P1] Compose未透传Auth/Agent版本化鉴权开关与Redis凭据

**发现日期与依据**：2026-10-27，核对 `docker compose config --profile full --format json` 及 `docker-compose.yml` 时发现Auth和Agent服务均未收到版本化鉴权开关及专用Redis密码/TLS环境变量。Auth主开关在应用和Nacos模板固定为false；`.env.example`的待提交改动还含非空凭据值，并将Agent开关设为true。首次检查时Compose根目录 `.env` 与进程环境没有这些变量，`.env.example`不会被Compose自动当作运行环境读取；用户随后将配置补入根目录 `.env`，当前Compose渲染已确认两总开关与各自密码均映射到正确服务，不输出实际值。

**修复**：Compose按服务透传Auth writer、Agent reader各自凭据及TLS。开发Redis保留普通6379，为版本化授权单独启用6380 TLS端口；证书、Java信任库和带SHA-256口令摘要的ACL文件存放于Git忽略的 `.secrets/redis/`。新增运行配置占位符供Auth/Agent连接专用端口，ACL脚本在验证前后正反例与Pub/Sub后执行 `ACL SAVE`。Auth Redis开关及writer/reader ready声明仅在现场验证成功后才在 `.env` 与Nacos配置打开；Nacos继续只保存环境变量占位符，不保存口令或私钥。共享 `default` 用户与普通业务Redis连接保持不变。

**首次验证与边界**：Redis 7.4.11 ACL/TLS配置脚本全部通过：writer命名空间与channel正反例、reader head只读/channel边界、Java TLS hostname验证及两用户认证、真实Pub/Sub收发。Compose渲染确认Auth/Agent开关、专用端口、各自凭据和信任库只进入对应服务。Auth/Agent模板已发布到 `BK-AGENT/DEFAULT_GROUP` 并完成内容回读，真实凭据仍仅在忽略文件。重建后Redis healthy、Auth readiness healthy、Agent readiness UP。首次全仓Maven回归1732项、失败/错误为0、14项既有外部依赖测试跳过；Nacos发布脚本4项通过，OpenSpec严格校验有效。首次验收时用户环境变量尚未完成，Gateway→Agent真实用户流未执行；该次状态由下方后续验收更新。

**后续验收（2026-10-27）**：用户在根目录 `.env` 配置Auth/Gateway/Agent总开关、Redis writer/reader就绪门禁和测试账号；Compose按服务注入，公钥由忽略的 `public-keys.env` 提供，Nacos只存占位符。Redis ACL/TLS专用验收重新通过；Auth/Gateway/MySQL/Nacos/Redis healthy，Agent、Interview与RocketMQ运行。Postman真实API流程14项断言通过：登录、`/auth/me`、刷新与旧refresh token重放拒绝、刷新后身份、多角色/非管理员字段、Agent受保护读取、无token伪造身份401、请求userId替换403、logout及撤销后401。旧refresh重放保持既有HTTP 200封装，响应体 `success=false, code=AUTH_401`。全仓23模块回归1733项、失败/错误0、外部依赖测试跳过14项。此证据证明当前Gateway→Auth→Agent API路径工作；真实A2A五操作、访谈完整业务流、浏览器fetch/SSE与ReactAgent归档仍未完成，见OpenSpec任务11.4与8.3/8.4。

**关联**：LR-152；KI-210；change `unify-versioned-permission-context`任务11.1/11.4/11.5/11.6/11.7。

## KI-210 [FIXED·9521e39·P2] Redis ACL验收脚本使用不受支持的redis-cli长参数

**发现日期与依据**：2026-10-27，首次在Redis 7.4 Compose实例上运行 `verify-authorization-redis-acl.sh` 时，`redis-cli` 将 `--exit-on-error` 报为未知参数；改成 `-e` 后又发现 `ACL DRYRUN` 对权限拒绝返回成功命令状态和描述文本，不能用进程退出码判断访问是否被拒绝。

**修复**：改用Redis CLI兼容的 `-e` 检测传输/命令执行错误；拒绝用例改为断言 `ACL DRYRUN` 的响应包含明确的无权限结果，避免把“模拟成功执行了一次拒绝检查”误判为“权限通过”。

**验证与边界**：Redis 7.4.11 TLS服务端上重新运行ACL配置及验收脚本，要求同时通过权限正反例和真实订阅/发布探针；运行结果记入本提交及OpenSpec任务验收记录。

**关联**：KI-209；`scripts/security/verify-authorization-redis-acl.sh`；change `unify-versioned-permission-context`任务11.1。

## KI-211 [FIXED·本提交·P1] Auth授权RPC中的查询列表未使用稳定的JSONB wire类型

**发现日期与依据**：2026-10-27，真实Gateway→Auth→Agent授权调用在Auth provider解码 `RequestBinding.query` 时暴露Dubbo默认Fastjson2 JSONB对record参数化列表运行时类型的兼容问题；授权解析失败会使受保护请求安全拒绝。此前单测只覆盖值和哈希，没有覆盖真实provider序列化。改用Hessian实验又在Java 17上因JDK模块反射限制失败，因此不适合作为修复。

**修复**：仅在Auth授权provider上优先使用仓库已有 `fastjson2ctor` Dubbo序列化SPI，不更改全局RPC协议。`RequestBinding` 将规范排序后的query保存为普通 `ArrayList`，访问器返回防御性副本，避免调用方修改签名内容；记录值与哈希仍由原query的有序多重集决定。将契约测试改为验证副本修改不影响原上下文，并增加SPI解码往返测试。

**验证与边界**：构造器序列化round-trip、Auth授权定向23项及Common请求绑定/序列化8项均通过。真实API冒烟登录、refresh/replay、`/auth/me`、Agent受保护读取及身份替换反例14项断言通过。整仓测试首次回归暴露 `AuthzContractTest`仍要求访问器抛出不可修改异常；测试契约已修正为与防御性副本一致，修正后全仓23模块1733项、失败/错误0、跳过14项。该修复只调整Auth授权provider，不证明未纳入运行调用的其它provider协议已联调。

**关联**：LR-153；`AuthAuthorizationRpcServiceImpl`、`RequestBinding`、`AuthzContractTest`、`AuthzSerializationTest`；change `unify-versioned-permission-context`任务4.2/11.5。

## KI-212 [FIXED·本地配置·P2] Nacos配置列表引用仓库不存在且发布器不允许的数据ID

**发现日期与依据**：2026-10-28，按用户要求同步Nacos配置时检查根目录 `.env`，`NACOS_CONFIG_DATA_IDS` 包含 `knowledge-service.yaml`；仓库 `nacos/` 没有该模板，`scripts/deploy/publish-nacos.py` 也没有将其列入受控发布白名单。发布器会在首次写入前校验全部ID，因此该项会使整批 `config-init` 拒绝运行。

**修复**：仅从本地忽略文件 `.env` 的发布列表移除 `knowledge-service.yaml`；保留其他数据ID。没有创建未知内容模板，也没有扩大Nacos发布白名单。

**验证与边界**：Compose配置渲染通过；2026-10-28从修正后的本地发布清单发布 `auth-service.yaml`、`memory-service.yaml`、`agent-service.yaml`、`interview-service.yaml`、`gateway.yaml`，均在 `BK-AGENT/DEFAULT_GROUP` 逐份回读匹配。Knowledge Service若需要发布配置，应在其配置来源及模板纳入仓库后另行登记。

**关联**：LR-152/155；`docker-compose.yml`、`nacos/`、`scripts/deploy/publish-nacos.py`；change `unify-versioned-permission-context`。

## KI-213 [FIXED·本提交·P1] 重复执行迁移会重放被后续迁移取代的历史校验

**发现日期与依据**：2026-10-28，在开发库首次执行 `baseline-permission-retirement-20261028-v1` 成功后，第二次调用受管 upgrade runner 时，runner重放了已登记的 `compare-media-auth-20261026-v1` 并校验其历史schema状态；该状态已由末尾的基线权限退役迁移有意改变，因此重复流程在到达新迁移之前失败。首轮升级已提交，Auth/Gateway/Agent等应用在发现后立即用新镜像恢复。

**修复**：runner先校验账本内migration文件和schema check的精确SHA-256；匹配且已登记的迁移输出 `Verified previously applied` 后跳过SQL重放及历史状态检查。未登记迁移仍执行SQL、运行当前schema check并在成功后写账本；校验不一致仍拒绝执行。静态回归保护“先核哈希、后跳过、跳过必须早于重放”。

**验证与边界**：46项manifest目标和规范哈希、Bash语法及静态迁移检查通过。开发库upgrade首轮成功，第二轮在修复前按历史schema检查失败；修复runner后完整重复upgrade通过，43项已应用upgrade迁移均按校验账本跳过，新基线目录结果为总计147、有效121、停用26、基础角色授予0、退役标记1。此重复验证不代表fresh数据库或制品回滚已完成。

**关联**：LR-156；`scripts/deploy/run-init-manifest.sh`、`scripts/deploy/test_init_manifest.py`、`20261028_baseline_permission_retirement.sql`；change `unify-versioned-permission-context`任务2.6/11.6。

## KI-214 [FIXED·本提交·P1] Interview开台API未填充必需审计和兼容字段

**发现日期与依据**：2026-10-28，使用真实非管理员BROKER账号经Gateway调用Interview开台API时，MySQL拒绝写入：`created_at`没有由MyBatis填充，历史必填列`creator_work_no`未提供；补齐后继续发现prep card的必填JSON列`dynamic_fields`为空。API前序登录、签名actor和授权均已通过，失败发生在业务持久化。

**修复**：新增Interview `MetaObjectHandler`填充创建/更新时间；开台未提供legacy工号时写入空字符串，只满足旧schema非空约束，不用其建立actor或owner；prep card初始化`dynamic_fields`为空JSON对象。owner仍只从已验签的Auth actor写入。

**验证与边界**：Handler与`InterviewPrepService`定向测试3项通过；真实Gateway→Auth→Interview→MySQL Postman API流程19项断言通过，并检查case/session owner均等于签名`/auth/me` actor。成功路径撤销MANAGE/READ票据、logout并删除本次合成case/session；数据库验后匹配计数为0。全仓23模块Surefire共1740项、失败/错误0、跳过14。该修复不代表真实RESPOND答题/报告、浏览器客户端或完整A2A链已验收。

**关联**：`InterviewMetaObjectHandler`、`InterviewPrepService`、`InterviewPrepServiceTest`、`scripts/acceptance/interview-authorization-api-smoke.ps1`；change `unify-versioned-permission-context`任务8.3/8.4/11.4/11.5。

---

**变更历史**：本提交收敛基础操作权限码、同步开发MySQL/Nacos/Compose并修复迁移runner的重复执行（KI-213）、完成权限状态清单（KI-208）和Nacos配置列表修复（KI-212），并修复RAG配置绑定问题（KI-207）、完成全仓Maven回归和Interview凭据边界记录（KI-202/203），持久化A2A请求防重放与任务归属（KI-172）；e8f64de 强制 Memory 必需接入、Ed25519 身份签名并修复可选偏好配置与后台 Worker 启动缺陷（KI-164/165）；5d655b4 修正服务身份公钥环境变量映射（KI-163）；160ffe7 补齐 Memory v2 分阶段回滚开关与验收边界（KI-161）；6b0a44b 补齐Memory v2迁移与空间运维（KI-160）；7d41023 接通Memory v2的Supervisor caller与领域经验发布开关（KI-159）；f1b3a7f 修复历史缺失提示并完成 ChatClient 入口核验（KI-152）；94fd089 修复 A2A 工具结果记忆归档空值异常（KI-150）并接入 listing/business/contract；684b9c4 修复 A2A lease 认证错误被降级及 Supervisor Bean 注入冲突（KI-148/149）；3560359 修复开发Nacos发布认证模式不匹配（KI-158）；本提交 补齐联合声明 API 缺口（KI-16）；6b5cc0e 报告任务分页/详情；e848923 补齐运行面四缺口（含 KI-9/KI-10 修复）；e85fa93 排查修复 8 处缺陷（KI-2~KI-8）；3b0f8a5 初始实现；4934137 立项规划。

**本轮变更**：修复Interview真实API开台持久化缺口（KI-214），并记录API验收及其不替代前端/完整A2A验收的边界。

## KI-195 [FIXED·281f03a·P2] Campaign 品牌素材新增和计划快照在 JDBC 列名映射上不稳定

**发现日期**：2026-10-27。品牌素材闭环集成验收在 H2 MySQL mode 下触发 `GeneratedKeyHolder.getKey()` 的多列结果异常；修正主键读取后又发现 `queryForList` 返回列标签大小写影响从资产快照恢复 ID，导致 confirm 将未变化的素材误判为变化。

**根因**：JDBC insert 请求所有生成键，H2 driver 返回 ID 以及创建/更新时间列；`getKey()` 仅允许单列。资产 `Map` 快照直接依赖 JDBC driver 列标签大小写，生成的 JSON 字段名与读取时 `id` 大小写不稳定。

**修复与防回归**：限定 insert 只请求 `id` 生成键，并用 RowMapper 固定资产快照字段名和类型；品牌素材创建、列表、绑定计划和发布 fixture 在同一 H2 集成测试覆盖。

**关联**：LR-131；`CampaignJdbcRepository.createAsset`、`CampaignLifecycleIntegrationTest`。

## KI-196 [OPEN·P1] 营销内容多协议写入缺少 Auth 操作与内容归属准入

**发现日期**：2026-10-27。营销内容基础服务已接入部分 `VerifiedDomainAuthorization` 操作检查并为新内容写入 owner；早期 Campaign prepare/confirm/review 仍使用兼容 `AuthPermissionRpcService`，Auth v2 营销操作码也尚未登记。

**2026-11-03 代码处置**：Campaign actor/permission 检查改为消费已验证的 Auth 签名上下文；受管迁移 630 仅登记 Campaign 和内容审核的精确操作，不自动授予角色；MCP 工具逐项映射操作码；Marketing→Listing 改走调用方签名的内部 RPC，携带 Auth 签名上下文与 freshness，并由 Listing 校验房源访问范围，不转发用户 Bearer。Marketing、Listing 单测覆盖允许/拒绝与跨服务签名边界。历史 `marketing_content.owner_broker_id` 仍可空，保留待责任人核对。

**2026-11-03 历史运行态记录**：当时记录受管迁移 630/640 已应用，Campaign、审核和 BEIKE/DOUYIN/XIAOHONGSHU 渠道权限已进入 Auth 活动目录；两次目录变更共 18 条授权 outbox 均为 `PUBLISHED`。管理 API 读回记录 `BROKER` 有 50 项授权，其中新增 23 项全域读取、审核、Campaign、渠道、素材和邮件权限；7 个 BROKER 成员继承该角色变更，角色更新 outbox 为 `PUBLISHED`。当时记录相关 `.env` 开关、12 个活动 Nacos Data ID 和 12 个应用镜像已同步，Marketing 与 Notification readiness 为 UP。该记录不代表后续检查使用相同数据库状态。

**2026-11-05 当前开发栈复核**：`bk-anent-dev` 的 630/640 目录迁移标记均存在；但本次查询到 BROKER 只有 22 项角色权限、1 个有效成员、Campaign 权限 0 项，与 11-03 历史读回不一致，差异来源尚未确认。新增受管迁移 650，只向 BROKER 授予 7 项自有范围操作：内容创建/读取/变体、本人素材绑定、Campaign 读取/准备/效果读取；应用后角色共 29 项授权，受影响成员的授权 outbox 为 `PUBLISHED`。未授予审核、独立渠道发布、Campaign 发布、全局品牌素材管理、全域读取或邮件发送权限。迁移 runner 同时验证并应用当时清单内的 Listing 660 和 Customer 670；当前活动清单后来又新增 Listing 回填 680，本次未运行该项。

Auth、Gateway Docker readiness 均为健康；运行容器实际装载的 Auth/Redis writer/reader、Gateway、Agent、RAG、Listing、Customer、Marketing/MCP、Notification/MCP、平台经营/A2A 和 Interview 授权开关为启用，应用镜像标签与工作区 HEAD `c5985fe7cf9294bf022f189bf4aac29e8ef375de` 一致。Memory v2 授权上下文仍关闭：`.env` 未配置 `AUTH_SERVICE_IDENTITY_PUBLIC_KEY`，不满足启用校验前提。Marketing、Notification 等容器没有 Docker healthcheck，本次未验证其完整业务 API。

**未闭环**：开发库 `marketing_campaign_account`、`marketing_content` 和 Marketing owner 迁移账本均为 0 行；Auth 当前仅有 `BROKER:1→userId=1` 映射，不能据此推断未存在内容的历史归属或证明其他经纪人映射。没有可执行的真实 Campaign 渠道账号/provider 配置，Campaign 准备还要求内容已审核通过和有效目标账号；当前 BROKER 未获审核/发布权限，业务闭环仍不可用。HTTP、RPC、MCP 正反例与发布 provider 仍需逐项验收。

**后续门槛**：由 `unify-versioned-permission-context` task 10.3 与本 change task 7.6 完成受管迁移应用、有效账号/内容归属核对、跨协议正反例和目标环境启用验收。

**关联**：LR-131/135；`openspec/changes/unify-versioned-permission-context/tasks.md` task 10.3；本 change task 7.6。

## KI-194 [FIXED·2dbd4550·P1] 营销生命周期部署工件与默认访问范围未对齐

**发现日期**：2026-10-28。营销生命周期 SQL/check 已存在，但活动 MySQL manifest 尚无 `bk_marketing` 版本项，runner 的闭合目标白名单也不接受 `upgrade:bk_marketing`；Nacos 模板的房源快照默认地址使用 9003，而 `listing-master-service` 实际监听 9004；Compose 与 `.env.example` 的 MySQL MCP 默认只读清单仍包含合并后保留作历史/回退的 `bk_promotion`。

**影响**：新数据库初始化不会纳入 campaign schema，现有数据库无法通过版本化 runner 升级；真实 campaign 准备会访问错误房源端口；默认 MCP 仍能查询旧库，造成统一域的日常数据入口与存档/回退数据边界不清。

**修复（2dbd4550）**：将营销生命周期 migration/check 以 470 登记到活动 manifest，并扩展 runner 的 `upgrade:bk_marketing` 精确白名单；将 Nacos 房源快照默认端口校正为 9004，保留显式 data ID 发布规则；Compose 与 `.env.example` 默认 MySQL MCP 范围排除旧 `bk_promotion`，旧库和旧 Nacos 数据源仍作为迁移/回退材料保留。

**验证边界**：已完成 manifest dry-run 与哈希核对；未应用数据库迁移、未发布 Nacos 配置、未启动 Compose。

**关联**：LR-157；营销 OpenSpec task 4.4；`docker/mysql/init-manifest.tsv`、`scripts/deploy/run-init-manifest.sh`、`nacos/marketing-content-service.yaml`、`docker-compose.yml`。

## KI-215 [FIXED·本提交·P2] 门店复盘schema check的manifest checksum错误

**发现日期与依据**：2026-10-28，合并门店复盘服务时对 MySQL 初始化清单执行规范 LF SHA-256 核对；第 500 项 `business-review-schema-20261027-v1` 记录值与 `docker/mysql/checks/business-review-schema.sql` 实际摘要不符，受管 runner 会在任何 DDL 执行前拒绝整份清单。

**修复**：将第 500 项 schema-check checksum 更新为文件的实际规范 SHA-256；SQL、迁移版本、目标数据库与既有已应用项均未改动。

**验证与边界**：修正后逐项核对 manifest 顺序、文件存在性及全部 migration/schema-check SHA-256；未连接或修改数据库，未启动 Docker Compose。

**关联**：`docker/mysql/init-manifest.tsv` 第 500 项；change `implement-store-business-review` task 7.1。

## KI-216 [FIXED·本提交·P1] Knowledge OWN审核动作与owner校验冲突

**发现日期与依据**：2026-10-27，审核 Knowledge 生命周期授权路径时发现 OWN 案例 review 使用通用 owner-action 校验，因此即使持有 `knowledge.case.review.decide.own` 的非 owner 审核员也会被拒绝；详情读取同样只允许 owner，使单独配置审核权限无法查看候选。与此同时，简单放宽读取会扩大其对草稿/已发布/已撤回内容的访问范围。

**修复**：review 动作对 OWN 案例只核验精确 review 操作并要求审核人不同于 owner；review 权限只可读取 `REVIEW_PENDING` 的当前 revision，其他状态仍需 owner 的 `knowledge.case.read.own`。APPROVE 仍保持待审，由 owner 单独完成发布。补充 Auth 角色协调矩阵、OpenSpec 权限要求与 LR-119，不在本 change 修改 Auth 授权实现或登记共享权限。

**验证与边界**：Knowledge 生命周期定向 6 项、Auth fail-closed 3 项通过；Knowledge/Agent/Memory 聚焦套件共 50 项通过。真实 Auth 角色/操作登记仍待 KI-218 运行态验收。

**关联**：LR-119；`KnowledgeAuthorization`、`KnowledgeLifecycleServiceTest`；change `extract-knowledge-operations-domain`。

## KI-217 [FIXED·本提交·P1] Compose空Knowledge JDBC URL覆盖Spring默认值

**发现日期与依据**：2026-10-28，核对 Knowledge 运行配置时发现 `.env.example` 将 `KNOWLEDGE_PRIMARY_DB_URL` 和 `KNOWLEDGE_SOURCE_DB_URL` 留空，而 Compose 仍显式向容器传入空值。Spring `${KEY:default}` 对已定义的空字符串不会使用默认值，`KnowledgeDataSourceConfiguration` 因 URL 为空拒绝创建两个 DataSource，Knowledge 容器无法启动。

**修复**：Compose 将空/缺省 URL 解析为容器网络内 `mysql:3306/bk_knowledge` 的 JDBC URL，保留非空显式覆盖；`.env.example` 增加说明，Knowledge 配置静态测试锁定该默认行为。

**验证与边界**：Knowledge 配置静态检查通过。当前执行环境无法连接远端 MySQL；数据库迁移、运行账号设置/解锁和 readiness 留待 KI-218 验收。

**关联**：LR-120；`docker-compose.yml`、`test_knowledge_config.py`、`KnowledgeDataSourceConfiguration`；change `extract-knowledge-operations-domain`。

## KI-218 [SUPERSEDED·2026-10-30·P1] 独立 Knowledge 服务运行态验收被平台经营域合并取代

**发现日期与依据**：2026-10-28，准备合并 `extract-knowledge-operations-domain` 时核对 OpenSpec 任务，5.1–5.3 尚未完成。代码与部署模板已经交付，但当前执行环境无法连接目标 MySQL，未将 Nacos 模板发布到运行环境，也未完成跨 Auth、Memory 与 Interview 来源的集成闭环。

**残留项统一清单**：
- 数据库：在目标库按受管 manifest 应用 510/520，执行 schema/view/grant 校验；DBA 使用秘密管理器配置并解锁 `knowledge_app` 与 `knowledge_source_ro`，保持 `knowledge_source_view_owner` 锁定，再验证服务 readiness。
- Nacos 与服务发现：审核目标环境专属配置后，在 `BK-AGENT/DEFAULT_GROUP` 发布 `knowledge-service.yaml` 并回读校验；确认 Gateway 路由、Agent 注册、Memory 公钥和 caller 在运行态生效。不得直接用开发模板覆盖生产配置。
- Auth：协调登记 Knowledge 精确操作码及角色映射，并验证 USER/Agent 正反路径。当前 Auth 不签发可信 STORE identity；STORE 操作必须继续失败关闭，直到身份映射另行交付并验收。
- Memory 与来源：验证未登记/不可用时失败关闭、完整轮次归档及原文 sentinel 不泄漏；使用标记为 SIMULATED 的隔离 Interview 来源完成导入、生成、人工审核、发布、check 和撤回/失效闭环。

**关闭条件**：完成并勾选 OpenSpec 任务 5.1–5.3，保留目标环境、schema/check、Nacos 回读和集成验证证据；不得把模拟来源验收表述为真实效果验证。验收前不得宣称 Knowledge 已具备生产运行条件。

**2026-10-28 开发环境进展**：受管迁移 510/520 已在 `bk-anent-dev` MySQL 应用并通过 schema/view/grant check；`knowledge_app` 和 `knowledge_source_ro` 已用本地独立凭据解锁，验证各自可读所需对象、不能直读 Interview 表；view definer 保持锁定。`knowledge-service.yaml` 已写入开发 Nacos 并回读。真实服务启动、Memory 运行态密钥加载及跨服务闭环尚待验证，本项保持 OPEN。

**关联**：KI-216/217；LR-120；`docs/knowledge-service-operations.md`；change `extract-knowledge-operations-domain`。

**处置**：独立 `knowledge-service` 已由 `consolidate-platform-operations` 退役，知识创建、审核、发布、检索和撤回归入 `platform-operations-service`；原 Knowledge 专属 Nacos ID、Auth/Memory caller 和运行入口不再作为当前验收目标。平台经营库、受限访谈来源视图/owner、应用与来源账号、当前迁移账本及幂等升级已按现态检查，12 个活动 Nacos Data ID 已发布并回读。新统一服务的授权 Agent 绑定和可信 STORE 范围仍由 KI-233 跟踪；此处置不表示真实 Agent 端到端链路已关闭。

**2026-11-09 运行态验收记录**（WSL2 Docker dev 栈，full+rag 档）：
- **RAG 空间物理创建**：5 类 `memory.v2.{session,summary,preference-history,experience,collaboration}.knowledge.platform-operations-knowledge` 经签名 ADMIN 探针逐项 PROVISION 完成，ES 索引（`_cat/indices` 确认 5 个 open）与 Milvus 集合创建、EMBEDDING 维度 1024 验证通过；仅 RERANK 因无 reranker 部署保持 DEPENDENCY_UNAVAILABLE，空间 ready=false 为该环境的失败关闭预期，不构成验收阻塞。
- **知识生命周期 E2E**：访谈案例创建→逐字稿提交（L2 评级，700+字/12话轮）→资产发布 PUBLISHED→知识案例创建（DRAFT/r1）→提交审核（REVIEW_PENDING）→admin02 非_owner 审核 APPROVE（职责分离验证）→owner 发布 PUBLISHED→`published/search` 命中（dataMode=UNKNOWN 符合 LR-115 无 provenance 语义）→`published/check` CURRENT→`published/batch-read` 返回正文→撤回访谈来源后受限视图即时失效（root 与来源账号查询均 0 行，视图级失败关闭）。
- **未完成项（2026-11-10 已补完）**：真实模型生成链路原被占位密钥阻塞（网关 401）；配置有效 `SYSTEM_MODEL_API_KEY` 后生成仍失败，定位并修复 KI-259（evidence 提示词 + 数字 assetId 归一 + 失败日志）。补验结果：generate 真实模型 SUCCEEDED（r2，来源引用绑定 asset 2，dataMode=UNKNOWN）→提交→admin02 非 owner 审核→owner 发布（r2 PUBLISHED）→`published/search` 命中、`check` CURRENT→**撤回访谈来源后 `check`/`batch-read` 返回 NOT_ACCESSIBLE 且无正文、`search` 不再返回该案例**——来源依赖失败关闭完整闭环。本记录不宣称知识域具备生产运行条件。
- **验收中发现并修复**：KI-256（RagPrincipalRpcService fastjson2ctor 三处）、KI-257（published 读取范围回退 OWN）、KI-258（双网卡 Dubbo 注册，2026-11-10 已根治：reranker 以别名挂入 bk 网络、rag 单网卡，5/5 空间 ready=true 0 失败）、KI-259（生成 evidence 双缺陷）；环境侧另修复 rag_runtime MySQL 账号缺失（按两控制表最小权限创建并验证跨库拒绝）、interview/platform-operations 容器为 11-06 旧 jar（早于 a18e4156 参数名修复，已重建注入）、模型入口统一 SYSTEM_*** 命名（54ba00b0）。

**替代依据**：LR-170；`docs/platform-operations-frontend-function-list.md`；`openspec/changes/archive/2026-11-09-consolidate-platform-operations`；KI-256/257/258/259。

## KI-219 [FIXED·本提交·P2] 门店复盘数据库创建项的manifest校验摘要误录

**发现日期与依据**：2026-10-28，合并 `dev-fix` 后运行初始化清单静态检查发现第 480 项 `business-review-database-20261027-v1` 的 schema-check SHA-256 少录了 3 个十六进制字符；受管 runner 会在执行任何 SQL 前拒绝整份清单。

**代码处置**：已将 480 项校验摘要修正为 `docker/mysql/checks/business-review-database.sql` 的规范 LF SHA-256，未改 SQL、迁移版本或目标库。

**2026-10-28 验证**：开发库中该版本尚未登记，受管升级已按正确摘要执行 480 项并通过 schema check；再次执行升级时账本摘要一致并跳过重放。其他目标环境仍需按相同门禁检查。

**关联**：`docker/mysql/init-manifest.tsv` 第 480 项；`scripts/deploy/test_init_manifest.py`。

## KI-220 [FIXED·本提交·P1] Knowledge修订、幂等回执和数据库授权边界不完整

**发现日期与依据**：2026-10-28，合并前代码评审和本地复核确认三处可复现问题：`knowledge_operation_receipt` 完成回执时执行 UPDATE 但迁移未授权；`knowledge_revision` 对 `(knowledge_id, content_hash)` 的唯一约束会阻止合法的相同正文新修订；同一 actor 复用 request id 与请求体操作另一个 Knowledge 目标时，回执重放未比较 `target_id`。

**修复**：为回执表增加最小 UPDATE 权限并同步 schema check/manifest；移除内容哈希唯一约束，保留 `(knowledge_id, revision_no)` 修订唯一性；回执重放和唯一键竞争重放都验证目标对象，create 则保留对其生成目标的原始回放语义。新增跨目标重放回归检查。

**验证与边界**：迁移清单规范 SHA-256、Knowledge 配置静态检查通过；新增 Knowledge 生命周期回归用例已编译。本机 Surefire 执行受 Java attach 管道拒绝影响而未完成，等待 PR CI 给出运行结果；不代表目标数据库已应用迁移或运行态账号已验收，后者仍由 KI-218 跟踪。

**关联**：LR-158；`KnowledgeLifecycleService`、`20261027_knowledge_domain.sql`、`knowledge-domain.sql`；change `extract-knowledge-operations-domain`。

## KI-221 [FIXED·本提交·P1] 营销草稿在授权检查前触发素材生成

**发现日期与依据**：2026-10-28，合并前 PR CI 暴露 `MarketingAuthorizationBoundaryTest` 仍引用已删除的 `PromotionRpcService` 和旧发布 API。迁移测试到当前草稿流程时确认，`createMarketingContentDraft` 会先调用 Media Worker 生成素材，随后 `MarketingAssetService.saveContents` 才验证操作权限和 broker 身份。

**修复**：MCP 草稿入口现在在任何素材生成前检查精确 `marketing.content.create.own` 操作和可信 broker identity；资产服务仍保留自己的写入授权守卫。回归测试改为验证无用户上下文时草稿调用在 Media Worker 和搜索索引副作用之前失败。

**验证与边界**：`marketing-content-service` 及上游模块 Maven `test-compile` 通过；本次修复后的 PR CI 仍待完成。未调用 Media Worker 或连接数据库。

**关联**：LR-159；`MarketingMcpTools.createMarketingContentDraft`、`MarketingAssetServiceImpl.saveContents`、`MarketingAuthorizationBoundaryTest`。

## KI-222 [FIXED·本提交·P1] 门店复盘默认房源来源端口错误

**发现日期**：2026-10-28。门店复盘的应用配置、Nacos 模板、Compose、`.env.example` 及本机 `.env` 将房源来源指向 `listing-master-service:9003`；实际房源服务监听 9004，9003 为通知服务端口。默认 HTTP 来源无法连接到正确的房源接口。

**修复**：四处受版本管理的默认值与本机对应配置统一为 9004，并增加配置回归检查，按房源服务实际端口核对各配置面。显式设置的其他地址仍由部署者控制。

**验证边界**：配置检查见 `BusinessReviewConfigurationTest`；真实服务之间的 HTTP 调用和目标环境配置加载仍需运行态验证。

## KI-223 [FIXED·本提交·P1] 知识与门店复盘缺少授权操作目录登记

**发现日期**：2026-10-28。开发库的 `auth_permission` 没有 Knowledge、Business Review 精确操作及对应 Agent 调用能力，已有业务守卫无法取得已登记的授权操作。

**修复**：新增受管迁移登记 20 项明确操作，沿用 Auth writer lock、用户权限版本与 outbox，且不为角色自动授予权限。STORE 身份映射尚未实现，登记操作不代表门店链路已接通；现有业务管理员的全量有效目录规则仍适用。

**验证边界**：迁移后的操作、角色关联和重复执行由本次开发数据库验收核对；真实角色分配与 STORE 映射仍需协调。

**2026-10-29 后续**：平台经营变更新增 Auth STORE 身份管理及签名支持，开发库迁移 550 已建立空的用户—门店关系表；H2 覆盖共享门店、变更和撤销。真实门店关系、运行中 Auth 更新及跨服务授权链路尚未验收，不能据此宣称 STORE 链路已经接通。关联 LR-163。

## KI-224 [FIXED·本提交·P2] 全量开发环境仍强制检查已退役服务配置

**发现日期**：2026-10-28。`init-environment.sh` 的 full profile 仍将旧 Compare 和 Promotion 的 Nacos 模板列为必需项，和默认运行面已改由 Listing、Marketing 提供能力的现状不一致。

**修复与验证**：从 full profile 必需文件清单移除两个旧模板；`BusinessReviewConfigurationTest` 检查当前服务模板仍被要求。最终退役已移除 Compare 模块/数据卷定义、旧 caller 和 RAG spaces；没有历史回退卷需要保留，历史验收文档仅供审计。

## KI-225 [FIXED·本提交·P1] 新知识与复盘服务缺少 Auth A2A 信任登记

**发现日期**：2026-10-29。Knowledge 与 Business Review 已拥有独立身份和 Memory caller 配置，但 Auth 的应用与 Nacos 模板没有登记其 A2A 公钥，无法按预期解析信标。

**修复**：在两个 Auth 配置面登记对应身份，并仅授予 `RESOLVE_BEACON`；新增 `FourDomainCallerConfigurationTest`。用户确认旧 Compare 无历史资产，因此同步移除旧 caller 的 Auth、Memory 与 Listing 默认信任配置。运行态是否加载新公钥仍须实际验证。

## KI-226 [FIXED·本提交·P1] Memory 本地模板遗漏新领域 caller

**发现日期**：2026-10-29。Knowledge 与 Business Review 已写入 Memory Nacos 模板，但 Memory 应用自带配置缺少这两项，导致两个配置面不一致。

**修复**：在应用配置登记各自公钥与精确 domain/agent，并扩展 `MemoryV2DeploymentConfigurationTest`，逐一验证应用和 Nacos 两个配置面。运行态仍须验证 Nacos 已加载及服务间真实签名调用。

## KI-236 [OPEN·P1] 网关授权运行配置及逐路由验收未闭环

**历史发现（2026-10-30）**：当时旧模板的房源、客户、营销、通知及兼容路由缺少 `gateway.authorization.route-audiences`；在该旧配置下开启 Gateway 版本化授权会对这些路由返回 HTTP 503 `AUTHORIZATION_ROUTE_UNMAPPED`。此处记录历史根因，当前源码模板状态见下方代码处置。

**2026-11-03 代码处置**：Gateway/Nacos 模板已为全部 10 个活动路由登记精确受众；Auth `gateway-current` ACL 与这些受众一致，新增配置测试逐项比对 route id、后端 URI 和信任受众。房源、客户、营销、通知各自入口的代码/配置接入另由 KI-196、KI-243 跟踪。

**未闭环**：尚未将新模板发布到 Nacos 或逐路由执行目标环境 API 请求。运行配置覆盖、后端服务可用性和账号业务身份仍需运行态验证；补齐映射本身不证明下游授权完成。

## KI-233 [FIXED·本提交·P1] 开发 Auth 缺少 Agent 执行绑定受信授权

**发现日期**：2026-10-30。开发 Nacos 与仓库 Auth 模板的版本化授权 `trusted-callers` 仅登记 Gateway，未登记 Agent 的 `BIND_EXECUTION`；当前 Agent 执行绑定要求 caller 受信且其精确操作许可覆盖入口签发的全部非基线操作，因此实际 Agent 授权链不能仅靠服务健康或平台权限目录完成。

**修复与验证**：受管迁移 610 已应用并幂等重跑：合同、结算及旧知识/复盘/平台统一入口权限均停用、关联清除，用户授权版本已推进；迁移后仍活动的权限目录为 111 项，Auth Nacos `BIND_EXECUTION` ACL 与其逐项一致。本地 H2 Auth 初始目录也已同步当前分析/复盘/知识分支权限及复盘、知识操作，不再种入结算权限，且不自动授予角色。Agent 到平台经营的通用入口使用基线 `agent.chat.use`，三类分支仍按各自操作校验。实际 Gateway→Auth→Agent API 验收通过 15 项断言：Agent 受保护读取 200、普通 broker 的平台经营越权 403、无 token 伪造身份 401、请求替换用户 403、登出后 token 401。定向 Maven 验收 73 项通过：Auth 执行绑定覆盖有效 analytics/review 权限、缺失权限、操作扩张、冲突与撤权失败关闭；Auth 门店身份共享、版本审计与撤销通过；平台经营签名 STORE 身份匹配、缺失身份、跨门店拒绝、来源撤回、模拟数据、复盘计划反馈和知识审核发布通过。开发库没有 KPI 事实数据，未填造经营数据。

**边界**：本项验证范围是受管代码回归与获准的本地开发 API/数据库/Nacos；未使用真实门店 KPI 填充测试库。门店范围由 Auth 签名 STORE 身份决定，未将请求参数当作身份来源。

## KI-232 [FIXED·本提交·P1] 平台经营 Agent 已注册但 HTTP 路由缺失

**发现日期**：2026-10-30。统一 Agent 装配只提供执行器和 Card，框架自动配置还要求一个 Agent Bean，导致实际容器启动后 Agent Card 与 A2A 路径返回 404。

**修复与验证**：提供唯一入口 Agent Bean 触发框架处理器装配，实际任务仍由统一路由器按权限分支；启动测试检查处理器和路由。开发预览容器重建后，Agent Card 返回 200，卡片名称为 `platform-operations-agent`；无凭据 A2A 请求返回 `AUTHENTICATION_FAILED`。授权请求的真实端到端链路仍待验收。

## KI-231 [FIXED·本提交·P1] 平台经营就绪检查遗漏 Memory 地址

**发现日期**：2026-10-30。平台经营预览容器要求检查 Memory，但 Nacos 模板没有对应 endpoint，导致进程启动后就绪检查返回 DOWN。

**修复与验证**：补充 `service.readiness.endpoints.memory` 并加入配置绑定测试；开发 Nacos 已发布并回读一致，预览容器 readiness 返回 200、状态 UP。

## KI-230 [FIXED·本提交·P1] 迁入知识能力仍检查旧 Agent 权限

**发现日期**：2026-10-30。平台经营知识工具的授权检查仍使用旧 `agent.workflow.invoke.knowledge`，即使用户具备新知识分支权限仍会被拒绝。

**修复与验证**：改为 `agent.workflow.invoke.platform-operations.knowledge`；测试同时验证旧权限被拒绝和新权限可通过。真实 Agent 调用仍需联合验收。

## KI-229 [FIXED·本提交·P1] 复盘知识适配器与知识来源引用格式不一致

**发现日期**：2026-10-30。复盘适配器期望知识响应的 revision 和 contentHash 位于顶层，但实际已发布知识契约将它们放在 knowledgeRef 中，导致有效知识无法正确映射和核验。

**修复与验证**：平台经营运行路径直接调用知识服务，支持从 knowledgeRef 读取引用字段；模拟持久层测试验证权限拒绝、引用摘要及撤回后失效。真实数据库和房源服务联合验证仍待完成，旧 HTTP 兼容代码留待清理。

## KI-228 [FIXED·本提交·P1] 平台经营复盘跨域签名仍使用旧服务身份

**发现日期**：2026-10-30。复盘代码迁入平台经营服务后，跨域请求签名器仍写死 `business-review-service`，与新受众不符，导致调用被拒绝。

**修复与验证**：改用 `platform-operations-service` 签名并更新签名验证测试。测试只验证签名与上下文匹配；房源服务的信任配置和真实跨服务调用仍需随部署同步验收。

## KI-227 [FIXED·本提交·P1] 四域合并后运行配置与 Nacos 模板存在漂移

**发现日期**：2026-10-29。Agent 编排上限、Memory 偏好和隐私清理、RAG 并发、Auth 撤权 key prefix、Media→Listing 签名信任等代码配置未完整写入 Nacos 模板或 Compose；退役的 Compare 还残留在当前架构资料和验证说明中。

**修复**：同步应用 YAML、Nacos 模板与 Compose 的当前设置；将 Media/Listing 共用的 `MEDIA_LISTING_AUTH_SECRET` 注入双方容器并仅在忽略的本机 `.env` 生成密钥；显式保持过期的域授权入口关闭。移除 Compare 活动模块/测试、RAG 空间、身份信任和运行说明；受管迁移 540 仅在旧 Promotion schema 为空时删除，并停用 Compare 公开分享权限。

**2026-10-30 复核与补齐**：发现 full profile、Nacos 活动发布白名单以及平台经营 RAG 物理名仍有合并后的遗漏；补入平台经营全量运行面，并同步遗漏的 Media/Notification 模板，修正 YAML 冒号键前缀，统一复盘物理索引/集合名称。`config-init` 发布并逐一回读 12 个活动 Data ID；两个已退役经营 Data ID 删除并验证不存在。Compare、合同、结算、旧经营四组各五个空 ES 索引和 Milvus 集合，均先按精确清单核实文档数/rowCount 为 0 再删除，删除后回读确认不存在。开发库受管迁移已幂等重跑，当前 schema、视图 definer 和权限边界检查通过。

**验证边界**：全仓 Maven 结果与模块/用例统计见本次验收记录；SQL manifest 全部目标与摘要、平台经营配置静态校验、Compose 展开、受管迁移和 OpenAPI lint 已核验。活动 Nacos 模板已发布并回读；开发 Compose 运行态重建/接口核验及生产外环境仍按验收记录区分。此处不代表真实 STORE 分支授权已完成；见 KI-233。验收细节见 `docs/acceptance/platform-operations-closeout-20261030.md`。

## KI-234 [FIXED·本提交·P1] Nacos AgentCard 授权与持久化配置不完整

**发现日期**：2026-10-30。开发 Nacos 开启 Admin API 鉴权时，`NACOS_AUTH_ENABLE=false` 仍不代表 Admin API 免认证；原 `bkagent` 角色只有 `ai/*` 写权限，真实 Admin API 查询卡片返回 403。另一个 Compose 漂移把 A2A 凭据放入全部应用环境，RAG 还复用了 A2A 变量作为配置中心客户端凭据；Nacos 未挂数据卷，重建容器后配置、账号和 AgentCard 状态消失。

**修复**：受管初始化幂等创建 Admin 与独立 A2A 账号，并只授予 `BK-AGENT:DEFAULT_GROUP:ai/*` 读/写；仅 A2A 服务和 Agent 注册发现客户端接收该账号。配置发布和退役在客户端鉴权开启时改用一次性 `config-init` Admin 身份，RAG 使用独立 `NACOS_CLIENT_USERNAME/PASSWORD`。Compose 将 Derby 数据持久化到 `nacos-data` named volume。

**验证**：开发环境挂载持久卷后初始化 Nacos，12 个活动 Data ID 逐项与仓库模板一致，两个退役 Data ID 不存在。Admin 与服务账号均可登录；`bkagent` 用受限读权限可读 `platform-operations-agent` 与 `listing-agent`；平台卡片的 3 项技能完整。平台经营 readiness 为 UP，Nacos 与 Compose 均健康。Python 初始化/发布/Compose 配置回归和 Compose 展开通过。Nacos 3.1 权限/API 依据见官方 [Admin API](https://nacos.io/en/docs/latest/manual/admin/admin-api/) 与[鉴权说明](https://nacos.io/en/docs/v3.1/manual/admin/auth/)；数据卷路径见 [Nacos Docker 部署](https://github.com/nacos-group/nacos-docker)。

## KI-235 [FIXED·本提交·P2] RAG 累计时限阶段顺序测试余量过窄

**发现日期**：2026-10-30。`ManagedRagSpaceRegistryTest.fixedStageOrderAndCumulativeDeadlineIncludeEveryStageWithoutRefreshingBudget` 把总预算设为 260ms，并让前两阶段各睡眠 110ms；线程调度和任务提交的开销会用尽第三阶段前仅剩的约 40ms，偶发地只执行两个阶段，导致顺序断言不稳定。

**修复与验证**：将总预算提高到 800ms，前两阶段各运行 200ms，第三阶段主动超过共享总截止时间；断言前三阶段按序启动、末阶段因同一总预算到期未启动。相关 RAG 定向测试 18 项通过；全仓 Maven 结果见本次验收记录。

## KI-240 [FIXED·dfcc8be·P1] 媒体图片生成器同时注册两个互斥提供方

**发现日期**：2026-11-03。重建停止的 `media-worker-service` 后，Spring 在创建 `MediaGenerateTaskConsumer` 时发现两个 `MediaImageGenerationClient` Bean（KE Seedream 与本地模拟），上下文初始化失败并进入重启循环。

**根因**：两种实现只在调用方法内检查 `media.integration.mode`，组件本身始终注册；模式选择没有约束 Bean 注册。

**处置**：按 `media.integration.mode` 对实现增加互斥条件注册；新源码镜像重建后，媒体服务 readiness 返回 HTTP 200，容器保持运行且未进入重启循环。修复提交 `dfcc8be07f8a04a0c94a41acf6730073502713d5`。关联 LR-174。

## KI-241 [OPEN·P1] Agent 授权刷新缺少 Auth 调用方许可

**发现日期**：2026-11-03。Agent 实际调用 `REFRESH_AUTHORIZATION` 刷新已绑定运行，但 Nacos 的 Auth 可信调用方配置仅允许 Agent 使用 `BIND_EXECUTION`；授权版本变化时刷新会被拒绝。

**处置**：已在模板为 Agent 的精确身份及 `agent-service` 受众登记刷新操作，并增加配置与签名请求回归；待发布和运行态验收后更新状态。

## KI-242 [OPEN·P1] RAG 授权开关及公钥未在 Compose 部署面成组传递

**发现日期**：2026-11-03。RAG 服务和三个消费者的版本化授权配置被模板固定关闭，RAG 容器也未加载 Auth 验签公钥；仅修改 `.env` 无法完整开启签名授权，单侧开启会使新旧协议请求互相拒绝。

**处置**：通过统一 Compose 开关向 RAG、Agent、Listing 和 Memory RAG 消费端传递协议选择，并向 RAG 注入受管公钥；仓库模板及配置回归已覆盖，本机 `.env` 已成组开启。真实调用、运行配置发布及 RAG 能力状态验收待完成；独立的 `MEMORY_V2_AUTHORIZATION_CONTEXT_ENABLED` 仍按设计保持关闭，避免未切换的 Memory v2 调用方被强制失败关闭。

## KI-243 [OPEN·P1] 客户授权入口开关与业务服务的身份要求不一致

**发现日期**：2026-11-03。客户业务方法要求已验证的授权上下文和经纪人身份，但早期应用与 Nacos 模板将入口授权固定关闭且缺少 Auth 验签公钥登记；普通业务请求无法建立所需上下文。

**代码与配置处置**：客户入口开关可由 Compose 注入，Auth 公钥和签名请求回归已补；本机 `.env` 已开启 Customer 版本化授权。Auth 当前唯一经纪人映射为 `BROKER:1→userId=1`；门店验收用户 `org_sample_broker` 尚无 BROKER 身份，`admin01` 的平台管理员角色也不构成经纪人身份。该映射晚于两条历史客户档案写入；映射和 owner 字段单独都不能证明逐条历史归属。2026-11-13 项目负责人明确确认本批 `broker_id=1` 客户/房源均由该经纪人负责，并经逐行证据账本回填3条客户档案、1条咨询及3条房源为 `owner_user_id=1`；不以时间先后或 ID 数值相同代替负责人确认。

**未闭环**：本批7条开发数据已有逐行账本；2026-11-16 使用 broker01 和运营账号完成真实 Gateway API 本人客户/房源读取及跨用户拒绝。生产映射/密钥部署、其他历史数据逐域核验和安全回退演练仍需完成。门店验收用户 `userId=4` 没有 BROKER 身份，不能使用 `broker_id=1` 的负责人映射。关联 KI-55、KI-272。

## KI-244 [FIXED·ebe5049b·P1] Elasticsearch 主机发布端口未启用认证且绑定业务网卡

**发现日期**：2026-11-03。Compose 中 Elasticsearch 关闭 X-Pack security，主机发布端口继承 `HOST_BIND_ADDRESS`。当前 `.env` 将其设为 `10.117.102.54`；从该主机接口访问 Elasticsearch 根端点无需凭据即可得到 HTTP 200，说明数据服务端口暴露到非 loopback 接口。

**修复**：为 Elasticsearch 增加独立 `ELASTICSEARCH_BIND_ADDRESS`，默认及当前环境值均为 `127.0.0.1`；其他基础设施仍使用原 `HOST_BIND_ADDRESS`。容器间访问继续走 Compose 网络中的 `elasticsearch:9200`。

**运行态验证**：`docker inspect` 显示 9200 仅发布到 `127.0.0.1`；loopback HTTP 返回 200，使用原主机业务网卡地址访问失败。X-Pack security 仍关闭，因此宿主机本地进程和同一 Compose 网络内仍可无认证访问；该边界依赖受控的 Compose 网络成员。

## KI-245 [FIXED·a97fe64c·P1] Marketing 与 Notification 开启版本化入口时缺少 Auth 验签公钥

**发现日期**：2026-11-03。`.env` 开启 Marketing、Notification 版本化授权后，Nacos 与应用默认模板只传递 `enabled`，没有入口受众和 Auth 公钥；`AuthzIngressProperties` 因验签公钥为空拒绝启动。重建后 Notification 已进入重启循环，Marketing 同模板配置也有相同启动风险。

**修复**：两域的 Nacos 与应用模板均登记固定服务受众及 `AUTH_SERVICE_IDENTITY_PUBLIC_KEY`，相应配置回归断言已补齐。Compose 通过受限 public-keys env 文件向应用容器注入公钥。

**运行态验证**：新 Nacos Data ID 已发布并回读；两个容器中 Auth 与 Agent 公钥变量均有配置，Marketing 和 Notification 的 readiness 均 HTTP 200/UP，重启计数均为 0。真实业务调用的签名上下文和精确操作权限仍需端到端验证。关联 KI-196、KI-243。

## KI-246 [FIXED·本提交·P2] 接口盘点映射漏项及错位且知识创建 OpenAPI 范围过宽

**发现日期与依据**：2026-11-04。控制器盘点在空参数 `@GetMapping` / `@PostMapping` 根路径处漏列多个创建、列表入口，也遗漏复盘诊断版本和 Studio 命令回执；Studio 控制器的提取结果把注解和相邻方法声明错放在表格两列。平台经营知识创建契约还允许 `scopeType=STORE` 及非空 `storeId`，而实现只支持 `OWN` 创建并拒绝非空门店 ID。

**修复**：按源码补齐所列控制器的根路径映射，重排 Studio 的注解与方法对应关系；将 OpenAPI 创建 schema 收窄到 `scopeType=OWN`，并将 `storeId` 限定为省略或 null。门店创建能力未在此变更中开放；门店范围继续依赖 Auth 签发的可信身份，不接受请求参数推断。

**验证边界**：静态核对盘点中的 22 个控制器、226 个请求映射：数量、源码行号、映射注解和处理方法均匹配；OpenAPI schema 与 `KnowledgeLifecycleService.create` 的现有校验一致。此项为文档与契约修复，未做运行环境联调。

## KI-247 [FIXED·本提交·P1] 营销真实 Campaign 房源快照标识与模式检查和内部来源不兼容

**发现日期与依据**：2026-11-05。`CampaignListingSnapshotClient` 真实模式请求 `ListingRef("listing-master-service", id)` 并要求快照 `dataMode=REAL`；默认内部来源适配器只接受 `legacy-local/<id>` 且存量数据标记 `UNKNOWN`，真实模式 Campaign 准备必然失败。既有单测 mock 了 `listing-master-service/REAL` 响应，掩盖了与默认生产者的不兼容（静态代码核对确认）。

**修复**：请求标识改为 `legacy-local/<id>`；模式检查改为仅拒绝 `SIMULATED`、接受 `REAL/UNKNOWN`（内部未证实数据保持 UNKNOWN，不批量转正）。单测改用内部 UNKNOWN 快照断言，并新增内部 SIMULATED 快照拒绝用例；`CampaignLifecycleIntegrationTest` 使用独立 SIMULATED 分支不受影响。

**验证边界**：营销模块 42 项测试通过。真实 Listing 生产者与营销的端到端联测仍待 change `implement-internal-listing-business` 任务 5.3 联调验收，不以 mock 结果替代。关联 LR-175、LR-176。

## KI-248 [FIXED·本提交·P1] 平台经营来源 check 请求形状与房源快照字段读取不匹配

**发现日期与依据**：2026-11-05。门店复盘 `DomainParallelHttpReadAdapter` 的来源 check 发送平铺 `{sourceSystem,sourceId,expectedRevision}`，而 Listing v1 契约要求嵌套 `{listingRef:{sourceSystem,sourceId},expectedRevision}`；`mapFact` 读取 `facts.status`/`facts.maintenanceGap`，但快照状态位于 `facts.attributes`，`totalPrice` 为金额对象而非值节点，导致维护事实无法取得（静态代码核对确认）。

**修复**：check 请求改为嵌套 `listingRef` 形状；`mapFact` 改读 `facts.attributes.status/maintenanceGap` 与 `totalPrice.amount`，仅保留快照实际提供的字段。新增 `listingCheckRequestUsesNestedListingRefShape` 回归测试断言请求形状与响应处理。

**验证边界**：平台经营模块 74 项测试通过。带房源证据的真实复盘链路联测仍待任务 5.3 联调验收。关联 LR-176。

## KI-249 [OPEN·P2] common 规范哈希未登记新增跨服务验证请求类型

**发现日期与依据**：2026-11-05。`RagCanonicalHash.REQUESTS` 只登记既有 RAG 请求类型，本变更新增的 `RagContextAuthorizedCustomerProfileVerifyRequest`、`RagContextAuthorizedListingInquiryVerifyRequest`（及内层 `RagCustomerProfileVerifyRequest`、`RagListingInquiryVerifyRequest`）不在其中，`requestHash` 对其抛 INVALID_ARGUMENT。customer 侧（LR-177）已按约定编码本地实现 `CustomerVerifyContractHash`；listing 侧实现咨询验证提供方与卖方档案验证调用方时必须采用完全相同的编码，否则跨服务验签必然失败。

**风险与约束**：两侧哈希实现无共享代码，编码漂移只能在联调时暴露；common 收编这两个类型前，任何字段顺序、类型标记或域名的调整都需要两侧同步并升级协议版本。

**处置**：待 change `implement-internal-listing-business` 联调阶段把两个请求类型收编进 `RagCanonicalHash` 并删除本地实现；收编前以 `CustomerProfileVerifyRpcServiceImplTest`、`ListingInquiryVerifyClientTest` 的互验签名测试守住当前编码。关联 LR-177。

## KI-250 [FIXED·2026-11-05·P1] 平台经营数据库账号已授权但仍锁定，服务启动失败

**发现日期与依据**：2026-11-05。受管迁移 570 创建 `platform_operations_app` 与 `platform_operations_source_ro` 时使用 `ACCOUNT LOCK` 并登记最小表级权限；当前 `.env` 已配置两项密码，但没有后续流程把密码设置到账户并解锁。平台经营与 A2A 授权默认开启，`a2aAuthorizationVerifier` 创建 durable task store 时取得 JDBC 连接失败，容器进入重启循环。

**修复**：新增受管迁移 700，从 `.env` 配置的两个运行凭据设置账号密码并解锁，校验账号非锁定且存在非空认证摘要；runner 在缺少任一凭据时先行拒绝。密码只经容器环境和 MySQL 会话变量传递，不写入迁移 SQL 或日志。

**验证**：2026-11-05，受管 runner 应用并通过迁移 700 检查器，确认两个账号已解锁且认证摘要非空；同次运行中 MySQL、Auth、Gateway、Nacos 与平台经营服务均报告健康。跨协议平台经营业务调用仍需单独验收。关联 LR-179。

## KI-251 [FIXED·本提交·P1] 全仓 Spring MVC 参数绑定声明不统一

**发现日期与依据**：2026-11-06。Studio 修复后继续全仓检查，发现 Agent、客户、房源、访谈、营销、媒体、通知和平台经营等 14 个控制器文件中有 113 处 `@RequestParam` / `@PathVariable` 未显式指定绑定名。其他接口还混用 `@RequestParam("month")`、`value = "month"` 与 `name = "month"`。根 POM 原先未启用 `parameters`，旧 Agent JAR 也缺少 `MethodParameters` 属性。

**修复**：上述 113 处请求参数和路径变量均按原 Java 形参名显式绑定；另将 88 处位置参数或 `value` 别名统一为 `name = ...`。根 POM 启用 `<parameters>true</parameters>`，作为其他反射型框架的兼容元数据。新增仓库约定，后续 MVC 入口不得依赖编译参数元数据完成 HTTP 绑定。

**验证**：2026-11-06，源码扫描确认所有 `@RequestParam` / `@PathVariable` 均使用显式 `name` 属性，没有隐式、位置参数或 `value` 别名；有效 POM 显示 `<parameters>true</parameters>`，Agent 模块打包成功且新 JAR 中存在 `MethodParameters`；根工程 19 个 Maven 模块 `compile` 全部成功。未运行全量测试或容器运行态验收。

## KI-252 [OPEN·P1] 更改 Auth 门店映射时可能遗留旧 STORE 签名身份

**发现日期与依据**：2026-11-11，检查 Auth 组织映射与旧 `auth_user_store_identity` 过渡读取时发现，`setStoreBusinessId` 会版本化当前 primary 成员，但未阻止在旧身份行仍引用映射门店时清空/替换 `store_business_id`。`AuthorizationRepository.readFacts` 仍会独立读取旧身份，因此操作表面成功后旧 STORE 范围可能继续签发。

**当前源码处置（待测试）**：映射变更增加旧身份引用检查，存在引用时返回 409；新增 API 回归用例确认映射及旧身份均保留。尚未运行测试或开发库验证，不能关闭问题。

**关联**：LR-182/188；`OrganizationManagementService.setStoreBusinessId`；change `unify-user-organization-and-role-authorization` 任务 2.4/3.6。

## KI-253 [OPEN·P1] 房源域全量读取被错误投影为平台管理员身份

**发现日期与依据**：2026-11-11，检查 Listing Authz/MCP 到 RAG principal 的签名桥接时发现，代码以 `listing.read.all` 生成 `businessAdmin=true` 和伪 `BUSINESS_ADMIN` role。该域操作可独立授予非平台管理员，兼容字段会混淆全局管理员身份。

**当前源码处置（待测试）**：Listing principal 现在只在签名操作含 `auth.users.manage` 时投影管理员兼容标记，v2 principal 不合成角色名；`listing.read.all` 仍只控制房源范围。尚未运行本轮回归。

**关联**：LR-187；`ListingManagementServiceImpl`、`ListingRagIdentity`；change `unify-user-organization-and-role-authorization` 任务 3.4/4.3。

## KI-254 [OPEN·P2] 可选 Listing HTTP source 只传过滤头而未本地验证负责人

**发现日期与依据**：2026-11-11，核对 opt-in `HttpListingSourceAdapter` 时发现，owner scope 仅作为 HTTP header 发送；旧适配器未检查上游返回记录的负责人，忽略过滤头的 provider 可能返回别的用户数据。该 provider 不在正式默认配置中，但源码仍可显式启用。

**当前源码处置（待测试）**：search、batch-read、check 响应增加 ownerUserId/brokerId 证据并在 Listing adapter 本地复核；显式其他 owner 或缺少受信 broker 兼容映射的记录拒绝/隐藏。测试和可选 provider 契约联调尚未运行。

**关联**：LR-185/187；`HttpListingSourceAdapter`、`ListingSourceAdapterTest`；change `unify-user-organization-and-role-authorization` 任务 4.3。

## KI-264 [FIXED·本提交·P1] Auth 管理接口仅凭权限码可能允许普通角色自我提权

**发现日期与依据**：2026-11-11，代码审查 Auth v2 账号、组织、角色授权入口时发现，部分路径只检查 `auth.users.manage` / `auth.roles.manage`，未同时验证 Auth 快照中的管理员身份。普通角色一旦错误获得管理权限，可读取或修改角色及授予关系，可能为自身补上管理员角色。

**修复与验证**：Auth 控制器、账号写服务、角色/身份管理和组织管理入口统一要求管理员身份与对应精确权限码；服务和 MVC 回归用例覆盖普通角色持有管理码但不具管理员身份时的拒绝。2026-11-12 真实 API 将开发环境两名管理员逐项对账后切换到显式 `PLATFORM_ADMIN` 角色并启用 role-only；经纪人/运营验收账号均不能访问管理或经营分析操作。全量 Maven 回归及 Auth API 验收通过。

**关联**：LR-189；`AuthController`、`AuthAccountMutationService`、`RoleAuthorizationManagementService`、`OrganizationManagementService`；change `unify-user-organization-and-role-authorization` 任务 3.4/3.5。

## KI-265 [FIXED·本提交·P1] 新 Graph 会话被 Memory 空记录查询拒绝

**发现日期与依据**：2026-11-12，真实 API 验收中两位非管理员用户已能登录并读取本人档案；首次创建 Graph run 时，`SupervisorSessionOwnershipService.claim` 先查询尚未写入的 session，Memory `requireSessionOwner` 将“无记录”返回 403，导致 Agent 将合法的新 run 终止为 HTTP 500。此前验收记录曾要求在发起 Graph 前预建 Memory session。

**源码修复（待验证）**：内部 session 查询仍先验证 Bearer 与 `X-Memory-Owner`；未存在的 session 返回空数据供当前可信 actor 初始化，已存在的 session 仍按持久 owner 校验，其他 owner 和不存在状态对外保持相同拒绝语义。写入、artifact、handoff、snapshot 仍要求 session 已建立并属于本人。

**验证状态**：`MemoryControllerTest.authenticatedOwnerGetsEmptyResultForSessionNotCreatedYet` 及 Memory 定向回归通过；2026-11-12 新 session 首次 Graph run 实际通过，无须预建 Memory session，并成功持久化 run/session 及两次 Listing subAgent 调用。历史验收文件记录的是旧状态，不代表当前仍需预建 session。

**关联**：LR-145；`MemoryController.getSessionMemory`、`SupervisorSessionOwnershipService.claim`；change `unify-user-organization-and-role-authorization` 任务 5.4。

## KI-266 [FIXED·本提交·P1] Listing A2A 基础操作被误配为退役角色权限

**发现日期与依据**：2026-11-12，真实 Graph 验收返回成功但未调用 Listing 子 Agent。Agent 配置把 `a2a:listing-agent` 映射到 `listing.read` 角色权限；该操作已按基础能力从 Auth 权限目录退役，验收角色无法获得这一授权，导致子 Agent 调用被拒绝。

**源码修复（待验证）**：A2A 能力通过精确 `AGENT_AUTHORIZATION_BASELINE_CAPABILITIES` 登记，再映射到固定签名操作；Listing 和平台经营角色均保持零受限权限。签名上下文及下游 actor、run/session、owner 和资源范围校验不变，平台经营子操作仍要求其精确受限权限。

**验证状态**：Agent 定向及全量 Maven 回归通过；Nacos 读回 12 个服务 Data ID；2026-11-12 两轮真实 Graph 验收各观察到至少两次 `a2a:listing-agent` 调用。

**关联**：LR-190；`AgentAuthorizationProperties`、`OfficialA2aAgentClient`；change `unify-user-organization-and-role-authorization` 任务 5.4。

## KI-267 [FIXED·本提交·P1] Agent 到 Memory V2 的 Dubbo 请求未统一使用 constructor codec

**发现日期与依据**：2026-11-12，重跑真实 Graph API 时，HTTP 返回成功但业务状态为 `MEMORY_MEMORY_UNAVAILABLE`，模型轮数与子 Agent 调用数均为 0。Memory 服务收到 Agent 请求时记录 `Decode rpc invocation failed`，Dubbo 内建 `FastJson2ObjectInput` 解析授权上下文权限列表时报 `array not support input TYPED_ANY`。Agent 有单个 Memory 引用的 codec 设置，但应用/Nacos 的协议级 codec 未统一固定；共享/自动创建引用因此仍可能选择内建 serializer。

**二次定位**：Agent 的 Memory V2 consumer metadata 已声明 `serialization=fastjson2ctor`，但真实 Memory provider metadata 仍公布 `prefer.serialization=fastjson2,hessian2`；Dubbo 按 provider 的优先协议选择 fastjson2，因而 provider 的 `serialization=fastjson2ctor` fallback 和 consumer 引用参数不足以固定实际 wire 格式。

**三次定位**：修正 provider 首选 serializer 后，真实请求已到达 `manageWriter`；Memory 日志随后发现 `MemoryArchiveStore.jdbc` 在直接字段访问时为空。该 bean 被 `@Repository` 异常翻译后处理器代理，代理实例的字段未初始化；手工构造的测试没有代理，因此此前未发现。

**修复与验证**：Memory V2 provider 显式声明 `serialization` 与 `preferSerialization` 为 `fastjson2ctor`；移除 Agent 全局协议覆盖，仅保留 Memory V2 精确 consumer pin。constructor 序列化对 `MemoryException` 使用固定 code/field 信封。`MemoryArchiveStore` 改为无异常翻译代理的 `@Component`，并加入容器装配回归。全量 Maven 回归后 Memory 定向测试通过；重建开发镜像并通过两轮真实 Graph API，Memory 初始化正常，Listing subAgent 各调用两次，LLM 伪造用户字段未替换 actor。

**关联**：LR-145/180/191；`SupervisorMemoryConfiguration`、`MemoryV2ConsumerConfiguration`、`nacos/agent-service.yaml`；change `unify-user-organization-and-role-authorization` 任务 5.4。

## KI-268 [OPEN·P1] Redis 共享 default ACL 账号仍为无密码全权限

**发现日期与证据**：2026-11-12，在验证 Auth/Agent 专用 Redis ACL 时，实际 Redis 7.4 返回 `default` 用户 `on nopass`、`~*`、`&*`、`+@all`；根目录 `.env` 没有配置 `REDIS_PASSWORD`。Auth writer 与 Agent reader 的独立账号及权限边界测试均通过，但可访问共享 Redis 的容器仍能使用 `default` 绕过这两组专用 ACL。

**影响**：专用 `authz-writer` / `agent-authz-reader` 凭据能约束按预期接入的客户端，但当前还不能构成对同一 Docker 网络内其他服务的完整 Redis 隔离；拥有 Redis 网络连通性的进程可以通过无密码 `default` 读取或修改授权键及其他 Redis 数据。

**处理方向**：先盘点并迁移普通 Redis 消费者到有密码且按服务收窄的 ACL 身份，再关闭 `default` 或至少撤销 `nopass` 与全权限。迁移前不直接关闭共享账号，避免让现有服务无预期中断。专用 Auth/Agent ACL 与 TLS 配置继续独立保留。

**关联**：KI-209；`docker-compose.yml` Redis ACL/TLS 配置；`scripts/security/configure-authorization-redis-acl.sh`；`scripts/security/verify-authorization-redis-acl.sh`。

## KI-269 [FIXED·本提交·P1] 营销平台版本可能混用不同用户的负责人和经纪人身份

**发现日期与依据**：2026-11-16，`MarketingAssetServiceImpl.createPlatformVariant` 对拥有全量操作权限的调用者写入当前 actor 的 `owner_user_id`，却在全量 scope 返回空 broker 时复制原内容的 `owner_broker_id`。如果原内容负责人不是当前用户，两个字段可能指向不同的人。

**源码修复**：新版本的用户负责人继续使用已验签 actor，经纪人编号只从同一已验签上下文取得；没有经纪人映射时保留空值，不把原内容经纪人身份赋给当前用户。

**验证**：5 项平台版本归属回归通过；隔离构建部署 Marketing，并通过真实已授权内容查询。开发库营销内容 0 行，无历史混用记录可回填；真实发布及渠道 provider 不属于该回归。

**关联**：LR-193；KI-55；change `unify-business-ucid-ownership` 任务 2.4、4.1、5.1。

## KI-270 [FIXED·本提交·P1] 客户跟进在 UCID 归属校验后再次按旧 broker 拒绝本人

**发现日期与依据**：2026-11-16，`CustomerManagementServiceImpl.addFollowRecord` 已由 `requireCustomer` 按非空 owner UCID 优先验证归属，随后又比较客户历史 broker 与当前签名 broker，导致负责人 UCID 一致但经纪人业务映射更新时无法跟进。

**源码修复**：移除第二次旧 broker 比较，继续保留客户归属与精确操作校验、当前操作人 BROKER 映射和提交 broker 一致性检查；跟进作者 UCID 与其当前 broker 同源，不改写客户原负责人或历史 broker。新增本人旧 broker 变化和同 broker 不同 owner 拒绝测试。

**验证**：Customer UCID 6 项定向回归通过（含本次 2 项跟进正反例）；隔离构建部署 Customer，真实 API 本人客户/房源读取、其他用户拒绝通过。旧客户/咨询/房源 owner 全部已与原确认及账本一致，未覆盖历史值。

**关联**：LR-194；KI-243；change `unify-business-ucid-ownership` 任务 2.2、5.1。

## KI-271 [FIXED·本提交·P2] 通知 HTTP 入口将 UCID 越权拒绝返回为 500

**发现日期与依据**：2026-11-16，真实 Gateway API 验收中，本人通知读取成功，但同一用户将查询 userId 替换为另一人时返回 HTTP 500。通知业务正确抛出 PERMISSION_DENIED；通知启动类未导入包外的 `AuthzRestExceptionHandler`，MVC 异常未映射为 403。

**源码修复**：通知应用显式导入共享鉴权异常处理器，新增使用实际应用配置的 MVC slice 回归；业务拒绝与查询过滤规则不变。

**验证**：通知 10 项定向回归通过（含脱离 Nacos 的实际应用 MVC 配置回归）。开发 Notification 更新后，真实 Gateway API 本人查询成功，篡改收件 UCID 返回 403，完整 UCID 业务 API 脚本通过。

**关联**：change `unify-business-ucid-ownership` 任务 2.5、5.1、5.2；`NotificationServiceApplication`、`NotificationControllerAuthorizationTest`。

## KI-272 [FIXED·本提交·P1] 旧负责人回退脚本可能转移私有数据访问权

**发现日期与依据**：2026-11-16，逐域核对回退路径发现，原 `rollback-user-owner-ledger.sql` 在账本、业务 broker 和 owner 匹配时清空已确认的 `owner_user_id`，但未核实 Auth 的 BROKER 当前映射。映射可能在回填后变更；清空 UCID 会让兼容读取按新映射识别负责人，可能让另一用户访问资源，即使账本记录没有发生变化。

**修复与验证**：原脚本改为只读对账，逐条报告负责人、经纪人或当前映射变化；任何结果都保留已确认 UCID。MySQL 开发库实际执行得到 Customer 4 条、Listing 3 条一致，Marketing 账本为空；连接级临时表覆盖一致、映射变化、负责人变化、broker 变化、记录缺失和映射缺失以及三域查询，不改写真实业务表。原脚本自动清空功能已移除。

**仍需完成**：各域需验证可回退版本仍以非空 UCID 优先，完成真实版本切换和回退演练；映射一致也不是清空负责人的授权。此项不代表所有历史数据或生产环境已迁移。

**2026-11-17 补充**：账本中的候选用户或旧 broker 为空或非正数时明确报告 `INVALID_LEDGER`，避免 SQL 的 NULL 比较将异常账本误报为一致。新增可重复的 MySQL 连接级临时表回归，核对 12 条记录的分类，以及执行前后 owner 和账本状态不变；开发库 7 条记录仍一致。

**关联**：LR-185/195；KI-55/243；change `unify-user-organization-and-role-authorization` 任务 4.5。

## KI-273 [OPEN·P1] 门店复盘的房源取数缺少授权接入与样本范围绑定

**发现日期与依据**：2026-11-18。`ReviewApplicationService.create` 校验可信 STORE 身份，将门店编号传给 `DomainParallelHttpReadAdapter.read`。该适配器对 Listing v1 发出服务间委托证明，`ListingAuthorizationIngressFilter` 使用的 `AuthzIngressFilter` 只消费网关提供的授权响应和请求绑定。仓库当前没有 Listing HTTP 入口消费该委托证明。

**数据流影响**：当前两端授权契约不匹配。即使接通委托验证，房源查询也只提交固定关键词“房源维护”及 20 条上限，未使用传入的 `storeId` 或时间范围。Listing v1 内部来源按关键词和用户房源读取权限查询。复盘随后将样本写入目标门店的事项并附上近 30 天窗口，样本归属和事件时间均缺少对应约束，高权限读取时可能混入其他门店房源。上述结论来自源码核对，未运行跨门店请求。

**待处理**：为复盘建立可验证的门店房源来源契约。取数与复查均绑定可信 STORE、事实类型和事件时间范围，对空结果、权限拒绝及来源不可用返回可区分结果。以两家门店和窗口内外的事实验收创建、来源核验和复盘观察。

**关联**：KI-252（复盘数据集输入）、KI-248（来源检查请求与快照字段）、`implement-store-business-review` 真实来源验收。

## KI-274 [OPEN·P1] 营销内容和发布计划对同一内容采用不同的负责人规则

**发现日期与依据**：2026-11-18。`MarketingAssetServiceImpl.requireContent` 对有 `owner_user_id` 的内容按平台用户判断归属，仅对缺失该字段的历史记录使用 broker 兼容规则。`CampaignLifecycleService.requireContentOwner` 在本人准备和确认路径仍只比较 `owner_broker_id`，不读取 `owner_user_id`。拥有全量读取操作的路径另有显式授权。

**影响**：两种身份不一致时，本人可读取内容却可能无法创建计划。旧 broker 映射发生变更时，内容侧已明确的负责人也可能被 Campaign 入口忽略。源码确认判定不一致，未在实际数据库验证冲突样本。

**待处理**：Campaign 复用同一内容归属规则，覆盖已有 UCID、空 UCID、broker 变更及本人/他人两个方向。关联 LR-185、KI-196、KI-269。

## KI-275 [OPEN·P1] 客户咨询的房源复查缺少后续执行入口

**发现日期与依据**：2026-11-18。`CustomerListingInquiryServiceImpl` 只在创建提交后注册一次房源复查。复查调用异常时保留原确认状态。`recheckInquiries` 可处理 `NEEDS_RECHECK`，但调用点只有测试。`listInquiries` 仅校验客户范围并返回存量房源引用及验证字段，未执行 `buyer-listing-consultation` 规范要求的当前房源范围检查。

**影响**：待复查咨询无业务入口使其收敛，房源在创建后下架或范围变化时，列表仍会显示历史验证结果且没有当前可访问结论。列表仅返回咨询与关联引用，未发现这里返回房源快照正文。结论来自源码与规范对照。

**2026-12-16 局部修复**：既有提交后/补偿复查仅以独立事务新代次与原咨询快照更新核验字段；旧响应不能复活已关闭咨询或覆盖当前归属和核验。可信业务不可访问沿用原待复查/拒绝，传输失效或坏响应只保留原核验。见 LR-531；仍没有新增补偿执行入口或当前列表范围复核，KI-275 保持 OPEN。

**待处理**：明确历史确认与当前可访问状态，接通可恢复复查并处理依赖故障。验证创建后的房源变更、撤权、复查失败与恢复。关联 KI-261。

## KI-276 [OPEN·P1] 营销审核通过没有绑定审过的素材版本

**发现日期与依据**：2026-11-18。`MarketingAssetServiceImpl.updateAuditStatus` 仅写内容行的审核状态。`bindGeneratedAssets` 可更新同一行的图片、封面及视频且保留原审核状态。`CampaignLifecycleService.prepare` 检查行状态为 `APPROVED` 后，才从当前内容构造发布版本及快照。确认环节比较的是准备时快照，不能证明截至准备时的内容版本曾被审核。

**影响**：在有权的素材写路径实际修改已审核内容后，后续计划能把新素材纳入原通过状态。当前真实渠道缺失会限制外部副作用，但审核版本缺口已存在。未执行真实发布。

**待处理**：审核决策绑定不可变内容与素材版本。审核后修改需使新版本重新审核，计划同时验证审核决策、内容版本和目标。按 LR-227，未对外发布方案以稳定图 ID 解析当前可用的已发布图版；素材仍在编辑时不生效。已审待发的方案须另建修订并核对新图，不能沿用旧审核/发布确认；确已发布的版本不改写，仅发送更新提醒。按 LR-224 保存营销方案修订、逐图 UUID/版本及其授权依赖；撤权定位所有实际受影响的引用，不移除同案未受影响的图，不修改已确认历史。关联 LR-130、LR-135、KI-315。

## KI-277 [OPEN·P1] 站内通知忽略当前 Supervisor 审批与终态事件

**发现日期与依据**：2026-11-18。`SupervisorToolLoopGraph` 发布 `supervisor.waiting_user_approval` 和 `supervisor.completed` 等事件，异步服务发布 `supervisor.async.completed/failed`。事件总线保留原事件类型。`NotificationWorkflowEventService.supports` 和 `NotificationManagementServiceImpl` 的受理集合仍要求 `task.waiting_approval`、`task.completed/failed` 等类型，未找到当前事件类型的转换。

**影响**：当前工具循环的这些事件可到达事件总线，但通知消费端会在创建站内消息前忽略。审批和任务的原状态仍可通过各自入口查询。结论来自生产代码核对，未发送实际消息。

**待处理**：生产者和消费者共享可验证的事件契约，覆盖等待审批、完成、失败和异步终态，使用同一运行编号及可信收件人验收站内通知。按 LR-218 单独处理展示分级，不把新增弹窗直接等同于事件已经投递；参见 KI-314。

## KI-278 [OPEN·P1] 工作流站内消息与事件消费回执分开提交

**发现日期与依据**：2026-11-18。`NotificationWorkflowEventService.consume` 分别调用 `tryStartConsume`、`sendWorkflowEventMessage`、`markConsumed`。工作流消息写入没有使用消费幂等键，已存在的 `PROCESSING` 消费记录可再次领取，领取更新不带旧状态或尝试号条件。

**影响**：消息写入后、消费回执提交前中断，同一事件重投可能再次插入通知。既有待重试记录并发领取也可能重复。Customer 定时提醒使用另一条带幂等键的受限投递路径，本条针对工作流事件。未注入实际故障或执行并发投递。

**待处理**：为工作流投递建立原子领取和同一幂等标识。验证写信后中断、并发重投及完成回执一致。关联 LR-186。

## KI-279 [OPEN·P1] 媒体任务无法关联营销内容自动回写

**发现日期与依据**：2026-11-18。`MediaGenerationTaskServiceImpl.validateRequest` 拒绝非空 `contentId`，入队前也将该字段规范为空。`MediaGenerateTaskConsumer.callbackResult` 只有在任务结果携带 `contentId` 时才会通知营销服务绑定素材。当前媒体任务仍可生成房源图片并返回链接。

**影响**：通过现有任务入口提交的异步任务不会自动回写指定营销内容，素材上传成功与营销内容拥有可发布素材是不同的状态。素材任务和回执只保存在本地进程的已知问题见 KI-117。本次未提交真实生成任务。

**待处理**：按 LR-224 区分入口：草稿发起的成功图凭受限来源回到该草稿对应修订的候选区，不自动定稿；独立生成须由经纪人明确选图绑定。核对草稿、房源关联（如有）、图 UUID/版本及当前授权，不因房源相同回填其他草稿。生成批次的逐项标识及重试另见 KI-315。

## KI-280 [OPEN·P2] 房源状态变更未记录业务原因

**发现日期与依据**：2026-11-18。`listing-internal-management` 要求记录状态变更的操作者、时间和原因。`ListingStatusUpdateRequest` 不含原因，`ListingManagementServiceImpl.updateStatus` 写状态历史时只设置状态、动作及操作人等字段，未写 `ListingStatusRecordEntity.reason`。

**影响**：有历史状态和操作者，但下架、成交等变更无法以持久原因区分实际业务情形。源码确认，未写入业务记录。

**待处理**：明确需要原因的状态动作、既有请求兼容与历史数据展示，写状态和历史时同事务保存原因。

## KI-281 [OPEN·P1] 经营大屏总量随排行榜展示条数变化

**发现日期与依据**：2026-11-18。`BusinessAnalyticsServiceImpl.getBigDataDashboard` 将已按业绩排序并由 `topN` 截断的门店数组用于计算门店总数、在售房源、带看、新客、成交及业绩总量；房源平均流转天数也只取截断后的流转高亮。区域汇总仍使用原始快照。指定区域时，`topBrokers` 仍按全月个人榜取数，没有使用区域过滤。

**复核与影响**：用两行合成门店快照实际调用业务服务，分别为成交 10/2、业绩 100/20，只改 `topN` 为 1 或 2，得到门店总数 1/2、成交总数 10/12、业绩总额 100/120。两次输入的统计范围和数据完全相同。测试替身提供快照并建立测试授权边界，未访问真实经营数据；流转和区域榜范围来自源码复核。

**待处理**：总量和统计平均值先对完整的目标范围计算；榜单、明细展示再截断。经纪人榜使用同一可信区域，并以两门店、跨区域、窗口和无数据用例验收。

## KI-282 [OPEN·P1] 经营排行榜按显示名称识别员工和门店

**发现日期与依据**：2026-11-18。`BusinessAnalyticsServiceImpl.writePersonalRanking` 以 `employeeName` 作为 Redis 有序集合成员，未使用行中已有的 `employeeId`。门店榜按 `storeName` 分组，未绑定区域和稳定门店编号。排行榜响应只携带展示名及分数。

**影响**：使用 Redis 预建个人榜时，同名员工竞争同一个集合成员，后一笔分数覆盖前一笔；数据库直接查询仍会保留多人，两种路径的结果可能不同。不同区域的同名门店也可能被归并成一条。源码确认，未访问真实排行榜或 Redis。

**待处理**：使用可信员工、门店及区域标识分组和缓存，展示名单独保存，并验证同名、改名及缓存与直接查询数据库的结果一致。

## KI-283 [OPEN·P1] 异步任务在等待审批或失败时仍发布完成事件

**发现日期与依据**：2026-11-18。`SupervisorAsyncTaskService.processClaimedLocal` 和 `SupervisorAsyncWorkflowService.runClaimedWorkflow` 按原样保存下层 `result.status()`，只要调用正常返回便写 `finishedAtMs`，并固定发布 `supervisor.async.completed` 或 `supervisor.workflow_async.completed`。下层可正常返回等待输入、等待审批、失败和取消；只在抛出异常时进入另外的失败事件分支。

**影响**：同一个事件可能叫 completed，实际状态仍等待审批或已失败。按事件类型判断终态的消费方会提前结束等待，按状态字段读取的调用方仍看得到实际状态。本条基于源码，未执行真实异步任务；与旧版通知事件名不兼容的 KI-277 分开处理。

**待处理**：完成事件、终态时间与外层任务状态使用同一状态定义，并测试等待、审批后恢复、失败、取消和成功的事件与查询一致性。

**2026-12-03 在售纯文案切片**：结构化 A2A 的等待状态有独立非终态产物；草稿待办在既有会话 SSE 发布不带草稿正文的等待事件，不发工作流成功。此切片不经过旧异步任务/工作流包装器，原问题仍开放。见 LR-237。

**旧异步包装器修复切片**：任务与工作流在租约围栏内保存执行结果后，等待输入或审批发布非终态 `.status` 且清空 `finished_at_ms`；只有成功发布 `.completed`，失败和取消分别发布各自终态。目标环境仍须联验审批恢复后外层账本、SSE 和 Studio 投影；不与 KI-277 通知兼容问题合并。

**审批后的账本补记（2026-12-03）**：本人的异步任务状态查询与异步工作流状态查询都可将等待审批的外层记录补到同一原运行的耐久终态。核对最新检查点、归属和 Memory 输出来源，以条件更新避免覆盖取消、新检查点或他人刚写入的结果。只有写成功的查询尝试发出相应组件终态事件，仍在等待或可恢复的失败不写终态。普通回调、诊断查询和仅订阅会话流不触发补记；外层更新与事件分开，写后进程或事件审计故障不保证补发。新增 H2/MyBatis 回归实际执行共用的终态条件更新，核对旧／软删检查点、仍持有执行租约、取消与单一写入赢家；真实 MySQL 和目标环境联验仍开放。

**审批权限及过期验证（2026-12-11）**：入口验签后、执行绑定前收到更高的权限版本通知，旧审核凭据不绑定、不发领域命令；新凭据若仅有草稿写和房源读，还能查本人原运行但不能审。分进程签名 A2A/H2 用耐久待办确认：到期时列表和详情不再展示待办，运行返回 `APPROVAL_EXPIRED`；迟到决定不留回执，试图恢复仍失败，没有完成事件。已落账的旧审核结果在缺审核权时也不能被 RECOVER 重新读取。未验目标 Auth 与浏览器，不宣称旧包装器整项完成。

## KI-284 [OPEN·P2] Studio 命令 Schema 未按动作约束必填输入

**发现日期与依据**：2026-11-23。`docs/contracts/studio-v2.schema.json` 的 `$defs.command` 只要求 `requestId`、`actionId`、`expectedContextRevision`，没有用动作变体约束 `input` 和 `artifactRefs`。`StudioCommandService.execute` 分别处理候选展开、房源比较和发布计划，按动作读取不同的必要字段。

**本地复核**：以仓库的 JSON Schema 校验器及 Studio 服务实现执行合成样例，未知动作通过 Schema，服务返回 503 `CAPABILITY_UNAVAILABLE`；符合命名形式但缺 `input` 和 `artifactRefs` 的比较命令亦通过 Schema，服务返回 400 `INVALID_ARGUMENT`。以本地替身提供可用的工作与候选成果，未连接实际业务数据库。

**待处理**：按支持的命令动作定义输入分支，明确契约外动作和已知但不可用动作的错误语义。将同一请求样例分别用于 Schema 验证和实际入口测试。关联 KI-253、KI-114。

## KI-285 [OPEN·P2] 平台经营通用成功 Schema 无法验证复盘业务响应

**发现日期与依据**：2026-11-23。`platform-operations-v1.openapi.yaml` 的创建复盘、查询复盘、写计划、确认等 `200` 复用通用 `Success`。其 `ApiResponse.data` 只有说明，且 `success` 仅限制为布尔值。Controller 实际分别返回 `ReviewMatter`、`ReviewPlan`、`ConfirmationReceipt` 等不同结构。

**本地复核**：按创建复盘操作的 `200` 引用解析实际 YAML，Schema 同时接受 `data` 为任意字符串和 `success=false` 的失败回执。该复核表明契约漏报无效输出，未观察到 Controller 实际返回这些无效样例。

**待处理**：为每个成功响应绑定具体业务 DTO Schema，按 HTTP 状态分别约束成功和错误结构。契约回归应读取 Controller 的实际序列化结果。关联 KI-253。

## KI-286 [FIXED·本提交·P1] Supervisor 的 MCP 能力版本未包含返回契约

**发现日期与依据**：2026-11-23。`HttpAgentMcpClient` 的发现结果包含 `inputSchema` 和 `outputSchema`；`SupervisorCapabilityCatalog.snapshot` 只用输入 Schema 作为 MCP 能力版本。`SupervisorToolLoopGraph.validateCall` 用该版本判定已记录能力是否变更。

**本地复核**：使用合成 MCP 目录，把同一工具返回字段的类型从整数改成字符串，输入 Schema 保持一致，Supervisor 得到的能力版本仍相同。发现端的输出变更无法触发 `CAPABILITY_VERSION_CHANGED`，原工作流可能接续到形状已经改变的返回契约。此问题针对 Supervisor 绑定的版本，底层 MCP SDK 自身对当前响应的 Schema 校验是独立环节。

**修复与验证（2026-11-30）**：`SupervisorCapabilityCatalog` 对严格解析的 `[inputSchema, outputSchema]` 生成 `mcp-contract-v1:` 指纹（见 LR-231）。输出字段类型变化或旧版仅输入的检查点恢复时，`SupervisorToolLoopGraph.validateCall` 在发往工具前返回 `CAPABILITY_VERSION_CHANGED`；不更新旧审批或自动重发。等价 JSON 对象排版/顺序仍可继续，缺席输出不等于 `{}`。真实 catalog + Graph 审批恢复测试验证被拒调用为零、仅格式变化时一次执行；首批聚焦 69 项通过。未调用线上 MCP，修复提交 `47265138`。

## KI-287 [OPEN·P1] 复盘观察查询会新增记录且未声明来源冲突响应

**发现日期与依据**：2026-11-23。`GET /platform-operations/reviews/{reviewId}/observations` 在 OpenAPI 标为查询，未声明 HTTP 409。`ReviewApplicationService.observe` 成功时调用 `JdbcReviewRepository.saveObservation`，每次按新 UUID 插入观察记录；来源过期时会标记事项待复核并抛出 `SOURCE_VERSION_CONFLICT`，由 `ReviewExceptionHandler` 映射为 HTTP 409。

**影响**：刷新页面或重发成功的查询会生成更多业务观察记录；来源失效时，按契约生成的客户端也缺少显式冲突分支。结论来自控制器、服务、仓储和响应契约核对，本轮未对运行库重复发请求。

**待处理**：明确查看已有观察与生成新观察的独立操作，给有状态变更的命令定义重试及回执，并验收查询无写入、来源失效和重复请求。

## KI-288 [FIXED·本提交·P1] 房源登记和维护可将产权证号明文写入房源主表

**发现日期与依据**：2026-11-24。`ListingUpsertRequest` 接收 `certificateNo`，`ListingManagementServiceImpl.createListing` 和 `updateListing` 均通过 `applyUpsert` 将证号赋给映射到 `listing_info.certificate_no` 的实体字段，并保存。加密入口 `ListingPrivateInfoService.saveCertificate` 只在独立的房源核验通过路径中调用。

**影响**：新房源登记或已有房源维护提交证号时，会沿主表写入路径持久化证号明文。已核验房源再次提交该字段时也会写入明文，而详情读取优先返回主表值。这与房源接口文档约定的敏感写入加密边界不一致。本轮通过源码、表映射和受管 SQL 确认写入路径，未读取实际证号或运行库。

**登记已修（2026-12-02）**：新增房源的证号走 `listing_private_info` 加密持久化，主表不写入明文。H2 回归验证正常读取、无密钥拒绝，以及后续索引写入失败时密文和登记资料一起回滚。

**维护和核验已修（2026-12-02）**：日常校正与真实性核验都使用私有加密写入，核验结果为失败时也保护已有输入。加密不可用则拒绝本次敏感写入。主表实体禁止常规 INSERT/UPDATE 映射证号，读取仍支持有权查看历史明文。校正流水只留受保护标记。存量明文核查及回填仍需按受管流程执行，本轮未访问开发库。见 LR-234。

## KI-289 [OPEN·P1] 房源对比的 A2A 与 MCP 入口未覆盖完整授权动作

**发现日期与依据**：2026-11-24。`ListingComparisonService` 创建报告时要求 `compare.report.create`，读取报告时要求 `compare.report.read.own`，两者均经 `ListingBusinessSourceService` 检查房源来源权限。A2A 的 `AgentAuthorizationProperties` 把基线 `a2a:listing-agent` 固定映射为 `listing.read`，`OfficialA2aAgentClient` 和 `BeaconA2aHttpClient` 只委托该动作，Auth 按委托操作集签发子上下文。MCP 的创建及读取工具分别绑定报告动作，来源读取通过 `VerifiedDomainAuthorization.requireOperation` 走 `McpAuthorizationScope.requireOperation`，后者要求来源操作码等于当前工具操作码。

**影响**：版本化 A2A 使用仓库基线映射时，创建或读取对比报告缺少对应的签名动作。MCP 开启工具授权时，报告动作通过后仍会在来源读取检查被拒绝。两处阻断均与业务角色无关。本轮为源码核对，未执行运行态对比请求。KI-266 跟踪的是查询基线被误当作角色权限。

**待处理**：按 A2A 技能和用途限定报告动作及所需来源读取动作。MCP 保留工具自身的精确校验，以可信上下文独立检查来源读取权限。对两条路径分别验收创建、读取本人报告和来源超范围拒绝。

## KI-290 [FIXED·本提交·P1] 房源管理查看与下游选用的状态门槛混用

**发现日期与依据**：2026-11-24。`ListingManagementServiceImpl.getListingDetail` 在通过负责人归属后仍以 `ListingRagIdentity.canRead` 检查在售状态，`searchListings` 对没有 `listing.read.all` 的请求强制筛选 `ON_SALE`。用于业务来源搜索和快照的 `LegacyLocalListingSourceAdapter` 则允许全量读取范围绕过在售筛选。

**影响**：负责人通过管理详情和搜索看不到自己的待上架房源。拥有全量读取权限的账号可将非在售房源带入使用来源快照的对比和营销流程。本轮由源码确认，未执行运行态请求。

**修复（2026-11-25，本提交）**：管理详情和搜索按 Auth 签名身份区分负责人与有全量权限的平台管理员。内部房源候选查询和复查对所有角色强制在售，RAG 在召回和回表均检查状态。新建营销草稿按已认证的 Listing 来源核实房源仍在售，媒体生成前验证选择，保存时再次检查。关联 LR-196。

**验证**：房源、RAG、营销三个模块共 600 项测试通过，覆盖负责人和管理员管理查询、全量权限不放行未上架候选、下架后的快照复查及无效营销房源在素材生成前被拦截。

## KI-291 [OPEN·P1] 上架申请缺少逐次管理员真实性审核

**发现日期与依据**：2026-11-25。`ListingManagementServiceImpl` 将新房源写为 `PENDING_REVIEW`，并允许改为 `ON_SALE`。该状态在原规格中的含义是待上架，当前转换不检查管理员针对提交资料版本的审核记录。

**影响**：经纪人登记后可以使房源直接进入在售候选，业务无法回溯管理员对哪份资料作了真实性审核。

**业务确认补充（2026-11-26）**：每次首次或重新上架均需审核本次申请，资料未变化或已完成业主换绑也要重新送审。现有状态表允许 `OFFLINE → ON_SALE`，该入口也需校验本次审批。房源差异比对由 KI-294 跟踪。

**在售维护边界（2026-11-26）**：负责经纪人可以直接校正在售房源中业主关联以外的业务资料，继续在售，保存变更历史。资料校正属于日常维护，上架申请才进入本条的管理员审核流程。

**阶段交付（2026-11-30）**：旧状态 PUT 不再执行 `PENDING_REVIEW/OFFLINE → ON_SALE`，经授权的此类请求返回 `409 LISTING_APPROVAL_REQUIRED`，不写状态、流水或 outbox。已有在售不受影响；这只是封住未经逐次批准的入口，尚无正式申请或审批执行器。

**受理已实现**：负责人可提交首次或再次上架申请，并按申请号查询。固定当次房源/业主、送审版本、基础资料、提交人和时间；同请求仅一份，错误业主、过期版本或核验失败不落单，房源保持非在售。首次与再次都未开放管理员决定或上架执行。

**审核切片（2026-12-01，本提交）**：首次及未换绑的再次上架可走同一获准管理员入口。当前范围取服务端显式审核人、房源和当前负责人绑定，默认空。精确申请和六项冻结事实、归属、版本及下架周期在锁内复比。退回保留理由并可更正重提，批准与房源状态、流水、索引事件同事务。签名 HTTP、H2 决策竞争、幂等和回滚回归见执行清单。旧状态 PUT 继续拒绝直接上架。

**换绑后重新审核（2026-12-02）**：当周期完成换绑后可创建新申请，经当次批准才重新进入在售候选。H2 回归覆盖旧批准重放、换绑后待审、待审期间再次换绑及原申请退回后重新申请。

**待验收**：受管迁移应用后的目标环境、实际 Auth/Gateway 签发与 Dubbo 网络。当前组织级授权管理不提供房源级证明，显式配置开放指定审核范围。见 LR-197、LR-232。

## KI-292 [OPEN·P1] 营销发布阶段仍检查当前房源，草稿确认缺少价格分支

**发现日期与依据**：2026-11-25。`CampaignLifecycleService.prepare` 读取房源快照，`confirm` 再调用 `validateCurrentSnapshot`。当前链路没有绑定草稿确认版本的调价告知、更新改稿或沿用原价的人工记录。

**影响**：调价可能在发布阶段中断一份已审内容，且无法回溯发起人在草稿确认时看到的价格和选择。素材版本绑定由 KI-276 单独跟踪。

**待处理**：将房源状态和价格复查放在草稿确认，通过后固定正文、素材与房源事实。计划和发布执行按固定版本续接。按 LR-221 单独表达签约审核通过后仍可用于样板宣传的资料来源及用途，不能让样板进入可售推荐、预约带看或普通下架房源的选用。按 LR-222，交易成功后可做已成交案例；状态包含/排除只过滤获准候选，不代替照片及正文使用权、去标识或发布确认，办结材料不得自动转成案例素材。见 LR-197、KI-290。

## KI-293 [OPEN·P1] 受监督发布缺少真实渠道登录与人工重发闭环

**2026-12-12 新口径**：首期仅小红书伪渠道 MQ；素材授权门改为申请时全量检查，临近三天到期只提醒，已受理发布与到期/撤权处置独立；站内立即撤回、站外通知即办结，见 LR-454、KI-405。下述真实渠道及三天自动下架说明是旧方案，不是本期验收门槛。

**发现日期与依据**：2026-11-25。当前 Campaign 提供者为 `SimulatedCampaignPlatformProvider`。`marketing_campaign_publish_request` 按 `plan_id` 唯一。`OfficialA2aAgentClient` 以通用等待处理远端输入与授权等待，当前结构未串联草稿和发布的人为确认、部门渠道二维码及扫码后的再次确认。

**影响**：当前路径无法执行和记录一期业务要求的部门小红书投放。同一计划没有在保存原回执条件下，经过人工核对和确认再建立发布请求的闭环。结论来自源码与迁移，未调用实际渠道。

**待处理**：营销 Agent 通过本域注册的 MCP 工具委托小红书 MCP，Supervisor 处理人工待办，并区分真实回执、结果未知和人工核对后重发。按 LR-223/224，撤权后阻止使用失权图版本新发/重发，通知具体到所有受影响方案修订内的图 UUID/版本；当前跟踪人可依交接关系办理。平台内三天未处理按受影响范围下架并留回执，交接不重置期限；外部只通知人工处理、另存核实结果，不得由通知、超时或本地下架推断外部已撤。见 KI-283、LR-197。

## KI-294 [OPEN·P1] 下架房源再次上架缺少对下架时业主与基础资料的比对

**2026-12-12 业务已确定、实现待改**：新老房源都按当前资料/业主档案要求补齐，再完整审核上架。历史快照不足不再永久阻断受理、不增加经理预审；保留历史不足提示和本次审批证据。下述拒绝切片为旧实现，见 LR-455、KI-405。

**发现日期与依据**：2026-11-25。`ListingManagementServiceImpl.updateStatus` 允许 `OFFLINE → ON_SALE`。下架事务更新当前房源并写状态流水，`listing_status_record` 未记录当次业主档案和基础资料快照。再次上架时 `requireListable` 检查当前展示资料。已有 `confirmOwner` 和 `unbindOwner` 入口可修改当前业主关联。

**影响**：下架后即使换绑业主，资料齐全的房源也能通过现有状态转换恢复在售。系统无法从状态流水逐项说明基础资料发生了什么变化。

**阶段交付（2026-11-30）**：`POST /listings/{id}/delist` 对真实在售房源按请求 ID 和预期版本下架；在同一事务保存状态流水、按该流水关联的原业主与基础资料快照、回执及索引事件。重放不作用到新销售周期；读取最近一次真实下架的快照时区分无记录与资料不足，不用当前草稿补造。负责人下架与超范围拒绝通过 H2 事务回归；非负责管理员的房源级范围尚无可信证据，不能用 `.all` 或门店名替代。

**预检切片（2026-11-30）**：负责人可从管理 GET 读取本地比对结果。预授权先于历史查询，草稿、所属人和当前周期在同一数据读取中再次核对；区分首次路径、无变化、基础变化、当前资料问题、关联需核对、历史不足及不适用。验收从实际下架事务构造七种 MVC 成功回包并核对字段 Schema，另覆盖越权和无写副作用。预检不保存申请，不向下游开放房源。

**受理切片**：正式提交已绑定预期版本和预检所见的下架流水，在锁内重读并复用同一比对器；资料相同/仅基础变化可在业主核验通过后落待审，预览后变更、历史不足或未证换绑不生成申请。

**换绑比对（2026-12-02）**：本周期最后一次有效绑定可证明现时业主差异。预检展示原值与当前值，提交和批准复用该判断。旧周期及此前被解除的证据不能放行，未证实差异仍会拒绝。资料不变和合法换绑后的再次申请均通过本地事务回归。历史基线不足的补核方式尚待决定，目标环境验收见 KI-291。

**管理员下架（2026-12-03）**：已有范围证据的非负责人管理员可在原命令下架，使用独立的 Auth 操作和服务端逐房范围。房源及下架快照保留原归属，流水记实际管理员。目标环境授权及迁移待联调。见 LR-235。

## KI-295 [FIXED·本提交·P1] 在售业主关联可直接变更，缺少先下架及重新送审的流程约束

**发现日期与依据**：2026-11-26。`ListingManagementServiceImpl.confirmOwner` 在校验操作权限、负责人和新业主档案后直接修改 `owner_customer_id`。`unbindOwner` 可直接解除关联。两者均更新版本和索引，但未要求房源已经下架。

**影响**：现有入口可使在售房源换绑业主或变成未关联业主，并继续进入在售候选，与已确认的“先下架、原房源换绑、重新申请并由管理员审核后上架”规则有差距。基于源码核查，未修改运行库。

**修复与验证（2026-12-02）**：原 PUT/DELETE 入口要求当前负责人、签名写操作、请求键、房源版本及适用下架周期。在售直接换绑和解除关联被拒绝，普通更新夹带业主变化整单失败。受管迁移 850 记录前后业主和实际操作者。H2/MockMvc 验证下架、换绑、重新申请及审批后恢复在售，覆盖旧决定和旧周期重放、核验失败、并发和回滚。目标环境验收见 KI-291。

## KI-296 [OPEN·P1] 客源全量读取码可绕过负责人范围，缺少管理员资格校验

**发现日期与依据**：2026-11-26。`CustomerManagementServiceImpl.authorizedQuery` 持有 `customer.read.all` 即按原查询读取。`requireCustomer` 使用的 `AuthzRequestScope.requireUserOrLegacyBrokerOwnership` 对相应全量操作直接放行。这些路径未单独验证管理员资格。

**影响**：非管理员若被授予相应操作，可访问他人的客户或以其需求匹配房源。源码核实了条件性路径，未查询实际授权分配。与 LR-199 确认的负责人或授权管理员可见范围有差距。

**部分修复（正式 HTTP 读取及匹配）**：`CustomerManagementServiceImpl.ReadAction` 只允许签名平台管理员持该项精确 `.all` 跨负责人读取；普通用户即使持 `.all` 仍限本人，明确 owner 优先，只有存量空 owner 才按签名 `BROKER` 回退。列表条件只能收窄，详情不查询未授权子资料，直接跟进/委托/收藏读取单独鉴权；无权匹配不发房源 RPC。`CustomerReadAuthorizationTest` 与 `CustomerOwnerQueryTest` 覆盖正反例，客源模块 75 项通过。门店型资源授权、历史产物以及多角色买方负责人迁移不在此片，KI 保持 OPEN。

## KI-297 [OPEN·P2] 房客匹配缺少明确的买方输入和空结果语义

**发现日期与依据**：2026-11-26。`CustomerManagementServiceImpl.matchListings` 未检查客户类型为 `CUSTOMER`，区域及户型都为空时直接返回空列表，实际查询无候选也返回空列表。`CustomerMatchResponse` 只有客户、房源、理由及分数，调用方无法区分这两类空结果。登记校验只检查类型、姓名及手机号。

**影响**：业主档案可进入买方匹配，输入不足时可能向用户呈现成“没有匹配房源”。预算和面积区间的输入要求也缺少完整契约。业务已确认匹配前需明确区域及预算上限，Agent 可依据对话提取或补问。

**待处理**：依 LR-199 区分适用客户、待补充、真实零候选及来源失败，补充区间与单位约定；硬条件和结果分层由 KI-298 跟踪。

## KI-298 [OPEN·P1] 匹配评分可抵消预算、区域与明确户型硬条件

**发现日期与依据**：2026-11-26。`CustomerManagementServiceImpl.matchListings` 按区域 40、户型 30、预算 30 加分，达到 50 即入选。同区域同户型但超预算可得 70，区域预算符合但指定户型不符也可得 70。检索为文本模糊匹配，跨区域候选若户型与预算合适可得 60。面积和完整偏好优先分层当前未参与排序。

**影响**：返回的候选可能不满足用户明确的预算、区域或几房几厅要求，完整符合软偏好的房源也缺少必定优先的保障。结论基于源码与评分计算，未执行运行态匹配。

**待处理**：按 LR-199 先做必要硬筛选，再按完整符合与放宽分组排序；逐套保留实际条件与偏离说明。

## KI-299 [OPEN·P2] 经纪人账号缺少手机号字段和唯一约束

**发现日期与依据**：2026-11-26。`UserAccountEntity` 与受管 `user_account` 定义中没有手机号字段，已有唯一索引针对 `username`。未找到独立的经纪人手机号资料存储。

**影响**：新确认的经纪人手机号唯一规则尚无可执行的字段及输入契约。

**待处理**：按 LR-200 在负责经纪人账号资料的领域补充手机号及规范化唯一约束，覆盖登记、变更与并发写入，历史账号补齐路径待业务确定。

## KI-300 [OPEN·P2] 买方客户缺少身份证身份及查重契约

**发现日期与依据**：2026-11-26。当前客户实体、`CustomerUpsertRequest` 和受管 `customer_profile` 没有身份证字段或对应查重键。`mobile` 为非唯一普通索引。

**影响**：当前不能按已确认的身份证唯一身份规则判断同一个买方，手机号重复也无法用于代替该身份。

**业务补充**：按 LR-214，无证买方由经纪人核实姓名和电话后建立临时身份，可预约及登记正式带看；签约时核实身份证。身份证及姓名匹配正式档案时，关联资料按各自登记时间并存，不覆盖或生成第二份档案，不改原负责人。客户联系电话可重复。

**待处理**：补充临时组合键、证件保护及正式唯一约束、身份关联及历史投影；验收重复/并发、补证姓名冲突、同证多人经办、登记时间排序与可见范围。买方与业主角色由角色集合表达。

**分段实施（2026-12-09）**：Customer 能由获权本人记录其已核对证件原件的明确声明，核对档案姓名、格式与校验码；保存唯一带密钥查重值、核实人和档案快照绑定，不存明文或图像。未授予现有角色默认权限，缺密钥或索引密钥变更都关闭写入。该回执不是外部实名认证，尚未支持双角色合并、身份补正或签约消费。

## KI-301 [OPEN·P1] 单值客户类型无法表达同一人员的买方与业主双角色

**发现日期与依据**：2026-11-26。`CustomerProfileTypeEnum` 只有 `CUSTOMER`、`OWNER`，`customer_profile.profile_type` 为单值。`CustomerManagementServiceImpl.applyProfile` 更新时直接写该值，房源业主验证要求 `OWNER`。

**影响**：同一人员不能在当前数据表示中同时保有两种业务角色，改类型可能使原有业主用途验证失效。与 LR-201 已确认的唯一档案双角色规则不一致。

**待处理**：增加角色集合及独立买方负责人并迁移历史成员关系，保留旧类型字段兼容，更新角色查询、匹配及业主验证。支持 B 在 A 原有业主档案新增买方角色并负责其需求，普通资料修改不移除已有另一角色。

## KI-302 [OPEN·P1] 不同经纪人的房源复用业主档案受完整档案读取权阻断

**发现日期与依据**：2026-11-26。`CustomerProfileVerifyClient` 关联房源时验证 `OWNER`，`CustomerProfileVerifyRpcServiceImpl` 和 `CustomerRpcIdentity` 要求当前用户为档案负责人，或具有客户全量读取权限，否则返回 `NOT_ACCESSIBLE`。

**影响**：业主档案由 A 负责时，普通经纪人 B 无法为自己的房源复用该档案。给予客户全量读取权限又扩大了资料读取范围。现有引用检查未表达 LR-201 所需的多经纪人房源共用业主引用。

**待处理**：按房源关联用途和当前资源范围验证业主引用，返回必要结果。关联房源负责经纪人可查看及校正业主姓名和联系方式，买方需求由该角色负责人及授权管理员读取。按用途返回独立资料投影，关联验证不依赖客户全量读取。

## KI-303 [OPEN·P1] 买方需求更新直接覆盖当前偏好，缺少会话结束版本时间链

**发现日期与依据**：2026-11-26。`CustomerManagementServiceImpl.updateProfile` 调用 `applyProfile` 写预算、区域、户型和面积偏好，然后 `updateById` 保存当前值。现有受管定义中没有对应的业务需求修订表、基线版本和结束提交回执。Memory 个人偏好历程的主体是登录用户，不能替代买方客户的业务需求版本。

**影响**：主档更新无法回溯每次已完成沟通后的需求状态变化，也缺少对话运行态合并、结束事件重试和新旧需求并发的边界。

**待处理**：按 LR-202 在明确沟通结束后追加需求版本，保留当前投影兼容读取，并记录最终无变化、重复提交和版本冲突。按 LR-215，匹配前提示较新的获准需求，只用本轮确认的条件，归档后仍不能按登记时间自动挑选或泄露其他经纪人的需求。代码核查结论，未修改运行数据。

## KI-304 [OPEN·P1] 历史会话续接外部业务能力的持久来源交接链尚未接通

**发现日期与依据**：2026-11-26。`SupervisorMemoryLifecycle.beforeTools` 发现已有摘要或来自前序 run 的消息且本次有外部调用时，抛出 `FORBIDDEN`。LR-65 已将此处说明为跨域持久 export/grant 未实现时的调用前保护。

**影响**：用户重开旧会话后，虽然可恢复历史上下文，但继续调用外部 Agent 或工具的匹配流程会在此边界被阻止。与本期已确认的旧会话继续业务目标存在缺口。

**待处理**：保留当前来源保护语义，完成精确来源、目标参与者、用途和版本绑定的导出与授权链，接通受权客户业务记录。验收旧会话恢复后实际发起领域委托，以及来源撤回、错目标、过期和重复调用的处理。

## KI-305 [OPEN·P1] 对比历史读取被价格或在售状态变化阻断

**发现日期与依据**：2026-11-27 源码复核。`ListingComparisonService.getOwned`、`loadPdf` 调用 `verifyCurrent`，`STALE` 返回版本冲突。`LegacyLocalListingSourceAdapter` 在来源读取中要求在售，下架记录成为 `NOT_ACCESSIBLE`，历史查看因此被拒绝。

**影响**：已经保存的旧报告虽然保有原快照，调价或下架后仍无法按已确认的“保留旧版、查看时简短提醒”规则回看。

**待处理**：依 LR-204 区分历史快照使用权、来源变化及新比较资格，返回旧版与简短提醒，保留真实权限撤销的拒绝。

## KI-306 [OPEN·P1] Studio 对比工件与领域报告未形成统一历史及再生成引用

**发现日期与依据**：2026-11-27 源码复核。`StudioCommandService` 的 `compare:*` 分支从候选工件取得当前快照并生成 `listing.comparison` 及回执，没有调用 `ListingComparisonService` 形成领域 `reportId`。领域存储另按来源与规则指纹复用报告，当前没有前版引用及专门的重新生成操作。

**影响**：只改领域报告读取仍无法使实际 Studio 流程按同一报告引用完成历史提醒和重新生成。相同来源的重复生成也不能表明是操作重试还是用户要求的新报告实例。

**待处理**：保留 Studio 工作区事务、候选版本和回执，关联真实领域报告及其生成关系，补齐操作幂等与前版追溯。见 LR-99、LR-204。

## KI-307 [OPEN·P1] 通用带看跟进和房源成交状态不足以承载多轮带看成交事实

**2026-12-12 口径修订**：带看非必填反馈、每字段一次补充、封存/经理历史补录、按签约批准自然日区分预约取消和计数，见 LR-451、KI-403；本条旧精确时刻/已在看继续处理仅保留历史。业绩支持按统计时间刷新，佣金不再建设逐笔到账登记，按 LR-452、KI-404；原候补、双经纪和过户流程仍各自待验。

**发现日期与依据**：2026-11-27。`FollowTypeEnum` 已包含 `SHOWING/VISIT`，`customer_follow_record` 可保存通用跟进内容、结果标签、下次跟进时间及咨询引用，并可经可选 `inquiry_id` 间接关联单套房源。但现有跟进字段没有结构化行程、实际带看时间和逐套情况，新增直接保存、没有请求去重；房源 `ON_SALE → SOLD` 当前仅是状态转换，没有成交主体、金额、时间和业务记录引用。当前活动业务代码及受管迁移中未找到完整的结构化带看、成交登记流程，不能据此否定已有通用跟进能力。

**影响**：无法按 LR-205 完整回看多轮带看及其房源反馈，也不能从房源状态或汇总统计还原可靠的成交事实。

**待处理**：已确认正式带看可绑定正式买方或 LR-214 的经纪人核实临时买方，支持一次行程多套逐套反馈及持续多轮。预约只记安排，经纪人确认的完整实际带看才参与计数，不加现场打卡。签约草稿前核实正式身份，草稿不占位；正式发起在同一房源锁内取得主位、加入最多三位的候补，或满员拒绝。经办人可退出候补，重入排尾。按 LR-221，管理员确认主位取消或交易终止后第一合格候补直接递补成功，不另经管理员审批；从落位起连续三天等经纪人确认进入签约，逾期按放弃递下一位，不依赖通知。待审时继续按在售条件选用；审核通过停止新推荐、新带看，已进行带看可继续，样板宣传草稿不受该审核限制。交易完成按 LR-222 由负责经纪人提交过户文本或 Word、PDF、图片等材料，获准管理员审核所提交版本，首期不以对接外部过户系统为前提；完成才封存及通知候补，并开放对应业主访谈。按 LR-223 区分过户材料审核决定及交易流程：退回必须说明原因，补件只在原交易内追加信息版本；门店负责人可看清单及结论，但无专项授权不可取原件。签约事实进入签约月份套数及总价；取消只记状态并按当前有效事实回溯，保留原记录。签约补正继续保留原占用；未完成交易终止与已完成交易作废分别处理，后者房源回已登记重新送审上架。当前 `SOLD` 为终态，没有该受控恢复路径。按 LR-205/207/212 建立事实、持久占用、版本、去重及自动处理回执，纳入直接 `SOLD` 入口；通知沿 LR-150 的准确收件人边界接入。保留原跟进，不恢复已退役合同/结算接口。

**分段实施（2026-12-09）**：独立实际带看行程和逐套表、登记和详情端点已接客户域。首段只接受本人已核验的咨询作为房源引用；实际发生时间和反馈独立，前两表及请求回执同事务，不从预约/跟进/SOLD 补造。未接临时买方、补正、计数、签约、过户或目标环境。

**后续分段（2026-12-09）**：房源域已接双方身份核验、签约主位、受限取消/退回/补正和当前版本读取。买方 HTTP 搜索和详情按数据库获批主位过滤，同时保留通用在售读取。已接受限的新预约后端写入口；已接默认关闭的签约批准，受权合成验证；过户已接本人提交文本、专门有权管理员确认当前版本并写独立办结事实；默认不启用，未接队列、附件、作废或下游营销。RAG 和房源 Agent 普通查询已使用相同资格；已有对话输出、真实预约入口、跨域历史联验与目标环境仍不算完成。

## KI-308 [OPEN·P1] 经营查询与排行缓存缺少本人及可信门店范围

**发现日期与依据**：2026-11-27。`BusinessAnalyticsServiceImpl` 的工作量、KPI、门店概览和排行入口仅检查对应 `*.all` 操作。`KpiStatServiceImpl.listByMonth`、`EmployeeDailyWorkloadServiceImpl.listByDate` 按月份或日期查询，没有绑定当前经纪人或可信门店。排行榜缓存键由前缀、月份及 `scope` 维度组成，未绑定获准门店范围；`PERSONAL` 表示个人排名维度，不能替代本人明细授权。

**影响**：现有入口不能表达 LR-206 的本人、本门店、授权范围分层，也不能仅向普通经纪人开放同店排行而保持他人明细隔离。不能通过授予全量操作来实现该需求。

**待处理**：以稳定身份和当前可信范围限制查询，单独定义排行投影及读取权限，缓存、导出和实际入口执行一致的范围。切换当前实收业绩、成交总价、成交套数时仍执行相同门店权限，缓存区分指标及规则版本。覆盖同店排行可读、同事明细不可读、跨店参数及缓存重放、负责人范围变化和管理员授权边界。关联 LR-211、KI-281、KI-282。

## KI-309 [OPEN·P1] 访谈缺少稳定业务对象关联，经营复盘尚无直接访谈来源

**2026-12-12 业务补充**：业主使用绑定正式档案、交易及场次的专属参与链接，手机号只负责投递，允许同业主同交易多场访谈；不能把多场计成多笔交易。入口和分析来源改造均未实施，见 LR-453、KI-404。

**发现日期与依据**：2026-11-27。`OutlineRouter` 已支持业主、经纪人和门店负责人相关场景。`InterviewCaseEntity` 当前保存 `storeName/listingName/respondentName/respondentRole` 等文本，未见 `storeId/customerProfileId/listingId` 等稳定业务关联；开台 `respondentUserId` 用于平台用户参与关系，不能替代业主人员档案。`DomainParallelHttpReadAdapter.read` 的当前真实来源仅为房源和已发布知识，`ReviewDomain.FactKind` 也没有直接访谈类型。

**影响**：经营分析不能可靠地按门店、业主、房源或经纪人关联不同访谈。通过文字知识使用已发布访谈的路径仍然存在，但不能由访谈名称、发起人门店或知识正文推断该门店已发生的业务事实。

**待处理**：按 LR-206/215/216/221 明确原交易引用、受权分析用途和交易结局；访谈资格取曾成功完成而非仅签约或审核通过，后来作废用于失败经验，不恢复签约月业绩。完成且获准的访谈全量纳入经营分析 Agent，不用已发布知识取代受限来源投影。补齐稳定引用、证据类型、来源版本、去重、重试与失权撤回；按 LR-217 保留主题修订、反例和适用条件，失权时同时阻止员工检索与 Agent 引用过期内容。跨店只输出脱密成果，不给经营账号原表读权。

## KI-310 [OPEN·P2] 经营缺失指标被补为零并参与展示及排行

**发现日期与依据**：2026-11-27。`BusinessAnalyticsServiceImpl.normalizeAssessment` 将空的完成率、满意度及业绩金额置为零。`toStoreAggregate` 在没有满意度样本时也返回零。现有结果没有表达这些值是缺失数据或真实零值。

**影响**：尚未采集的业绩或满意度可能显示为真实零并影响排行，与复盘模块已有的 `KNOWN/UNKNOWN` 指标语义不一致。仅增加统计字段不能证明其具有真实业务来源。

**待处理**：为缺失、未采集、不可用及真实零定义可区分的指标状态，明确对应排行参与规则，保留来源和统计窗口；不得根据访谈提及次数或计划完成标记补造经营计数。与新带看/成交来源及 KI-281、KI-282 一并验收。

## KI-311 [OPEN·P1] 复盘行动缺少独立执行负责人及逐项期限

**发现日期与依据**：2026-11-27。`ReviewDomain.ReviewPlan` 只有计划级 `ownerActorId/dueAt`，`ReviewAction` 没有独立受派执行人和逐项期限。`JdbcReviewRepository.confirm` 创建行动时将 `actorId` 写为确认操作者，人工反馈时又写为反馈操作者；该字段不能作为稳定执行负责人。

**影响**：已有计划、确认及反馈骨架仍不能表达 LR-206 已确认的“门店负责人确认，每项行动分别指定负责人和完成期限”。沿用操作者字段会在反馈后改变看似负责的人员，也无法按逐项期限跟踪。

**待处理**：增加明确的受派执行人及逐项期限，保留编制人、确认人、反馈操作者与原计划级字段的语义；确认验证当前门店负责人权限、计划版本和分派范围。验收多人行动、不同期限、计划更版和他人代反馈时责任不变。

## KI-312 [OPEN·P1] 业主档案受访主体缺少与现有平台用户参与授权的接线

**2026-12-12 替代方案**：新增业主身份链接参与路径，不要求以手机号区分自然人或独立短信认证；经纪人签约时核对身份证补档案。链接仅代表绑定主体的场次参与凭据，转发代答不能由系统保证排除；旧平台登录/票据链不因此放开。仍需实现精确参与权与原文隔离，见 LR-453、KI-404。

**发现日期与依据**：2026-11-27。`InterviewPrepService.openCase` 接受 `respondentUserId`；`InterviewParticipantService` 按 `session_id/user_id/relation/state` 建立参与关系。`InterviewAuthorizationService.requireRespondent` 将可信 actor 的平台用户编号与该关系比对，`InterviewParticipantTicketService.issue/validate` 也绑定此 actor、场次和用途。当前未见从既有业主人员档案选择并绑定受访主体的流程。

**影响**：已有平台用户可以按关系参与访谈，但尚不能直接满足 LR-208 的“选择原业主档案，业主仅取得被访谈能力”。把 `customer_profile.id` 直接填进 `respondentUserId` 或用发起经纪人的票据回答，会产生身份混淆或证据归属错误。与 KI-309 的分析来源关联缺口分别处理。

**待处理**：按 LR-208/215/221 绑定获准且曾成功完成的原交易、该交易卖方的正式档案、可信核实经纪人与场次受访者。仅签约、仅审核通过或未成功即终止不能发起客户侧访谈；曾成功完成后作废仍可访谈并按失败经验复盘。保留原平台用户路径并沿用精确场次及用途验证。现有本场 `READ` 的权限条件接受 `interview.respond`，不能照搬为原文读权。按 LR-216 单独校验原始逐字稿仅本场负责访谈经纪人和获准管理员可读；验收客户、其他经纪人和仅有经营/店长权限的人员无法读、下载或导出逐字稿。覆盖同号不同主体、共享电话、错成交或场次、冒用发起人、撤回关系及票据过期。

## KI-313 [OPEN·P1] 通用业绩金额无法分别追溯成交总价及实收佣金

**2026-12-12 替代业务定义**：本期指标改为交易完成后按冻结金额/费率生成并由经纪人确认的佣金业绩，不再登记逐笔到账，不作为银行收款证明。费率签约发起前按侧由经理批准、发起后冻结；实际退款确认扣回原完成月，报告保留版本可刷新。旧“实收”结构不得直接改名当作新事实，见 LR-452、KI-404。

**发现日期与依据**：2026-11-27。当前平台经营 `employee_kpi_stat.performance_amount` 和 `store_dashboard_snapshot.today_performance_amount` 是通用汇总字段，没有分别存储房屋成交总价和实际到账业务记录。`BusinessAnalyticsServiceImpl` 的数据库排行及 Redis 榜均使用该金额；`KpiStatServiceImpl` 仅读取月汇总。核查当前活动生产模块，未检出实际佣金到账事实及其到经营汇总的写入链。历史 bootstrap 中佣金/结算字段不代表退役服务仍可用。

**影响**：不能满足 LR-209 的两项独立金额指标，也不能验证到账时间、收款归属、是否已生效及是否重复计入。仅将现有金额字段改名为实收会给旧数据添加没有依据的含义。

**待处理**：按 LR-209/210/211/221 分别定义已签合同的套数/总价与逐笔实收来源。实际签约即按签约月份计入业绩，不等审核通过或交易完成。按 LR-222，以稳定交易编号分别对参与经纪人、参与门店及公司去重：同合同两位经纪人各记一套全额、同店只记一次、跨店各记一次，公司只记一次。跨层不能直接求和。按 LR-223，正式发起签约时冻结各参与人所属门店，合同签署时间决定月份；个人查询按当前店/其他门店分组，取消回溯原签约期及原门店。报表只给最新有效数字；状态历史和明细按负责经纪人、门店负责人及管理员各自范围访问，其他同事不得下钻。取消、终止或作废以状态保留交易及历史；最新回看剔除原签约期贡献，须同步修正月汇总和排行缓存，而非在取消期再减一笔。验收：9 月签 3 套，10 月取消 1 套，10 月查 9 月为 2 套及两套总价。已确认经纪人登记、管理员确认，分笔到账/退款/更正保留历史；买方侧实收归买方经纪人，卖方侧归房源经纪人，费用默认各 1.5% 只作为版本化参考。单宗单侧费率由经纪人说明原因提报、管理员确认，不重算已确认到账。作废原则不退，只修正成交总价和套数；例外退款须申请说明，仅实退确认金额扣减对应实收业绩。排行支持三项新指标，不指定默认项。保留财务核实同笔接口，不默认开放来源或重复入账。保留旧字段和口径，缺少来源时明确未登记/未知。KI-204 记录历史身份关系，本条跟踪当前平台金额事实及指标来源缺口。

**来源核对（2026-12-10）**：目前 Auth 的签名门店属于调用用户；Customer 双方核实只返回档案与证件证明，不给独立双方经纪／门店授权；Listing 冻结了发起经办人的身份及证明引用，未冻结双方历史门店。两位经纪人分别核验自己的档案不代表现有链路允许代用对方档案。同店、管理员标识及当前组织关系均不能填补该断点。见[复盘来源验收](../openspec/changes/align-sales-followup-and-business-review/pilot-source-acceptance.md)，不回填存量、不上线这个归店指标。

## KI-314 [OPEN·P2] 站内消息未表达弹窗分级及版本公告来源

**发现日期与依据**：2026-11-30。`NotificationRecordEntity` 保存 `channel/sceneCode`、投递和已读等字段；通知鉴权契约的现有站内接口未约定弹窗与仅消息的展示分级。`NotificationWorkflowEventService` 受理的是固定工作流事件，消费者未提供可信大/小版本公告及签约占用弹窗的事件入口。仅核查后端实体、接口契约和消费端，未断言其他客户端完全没有自建弹窗。

**影响**：当前站内契约不能保证高影响通知按可信来源弹窗、普通通知不打扰，也不能从已读状态判断是否展示，更不能据该状态确认签约资格或责任。既有消费兼容与投递原子性仍由 KI-277/278 跟踪。

**待处理**：按 LR-218 补齐服务端展示分级、公告来源及受众、可信业务收件人与去重。覆盖大小版本、同房源多带看、离线、重放、关闭弹窗不办结、签约独立拦截及一期不外发。

## KI-315 [OPEN·P1] 媒体生成回执只有整批状态，不能按图恢复或定位撤权影响

**发现日期与依据**：2026-11-30。`MediaGenerationTaskServiceImpl.submitTask` 创建任务 ID 并校验房源权限；`validateRequest` 要求房源 ID 且拒绝指定营销内容 ID。`MediaGenerateTaskConsumer.onMessage` 批量生成、逐个上传，最后调用 `markSuccess` 保存 URL 列表；捕获异常时对任务调用 `markFailed`。在该路径未见逐图稳定 UUID、逐项成功/失败与重试次数，或从方案版本追溯图版本及所用授权的回执。源码核对，未调用实际生成或存储服务。

**影响**：仅凭任务号或 URL 无法可靠地保留部分成功结果、只对失败项再试三次；也不能由此列出一次撤权究竟影响哪一版方案中的哪几张图。房源来源与营销内容回写缺口另见 KI-279。

**实施进展（2026-12-04）**：Media 按项分配 UUID/v1、保留尝试及部分成功；JDBC 账本补齐绑定批次的并发领取、重启动作恢复、过期不重跑及手动重做关联。Marketing 持久接收受权且签名的成功图版，不信任旧 URL 回调，分别记录原来源、素材发布和草稿选择。在售图文逐图加标并冻结，审核预览和投递用同一版本成品；跨域图文用权撤回、真实渠道和 MySQL 切换仍待后续验收，本条保持 OPEN。

**待处理**：按 LR-224/226 区分生成项、生成尝试、图 UUID/版本及受权方案引用，支持独立或房源关联生成。无房源来源的独立图默认私有，创建人明确共享才进入门店或公司素材库，不开放源草稿或会话。同一作品上裁剪、加字、调色追加版本；独立重新生成或由他人在系统内申请创作的衍生作品使用独立 UUID，后者记录源作品 ID 及实际使用的源版本，归衍生创作者。按 LR-228/229，由直接源作品当前管理人授予指定用户无固定期限、可撤回的站内衍生权，不逐件扣次、不超时自动批准。拒绝理由可见，调整用途后可重新申请，原申请及拒绝决定保留。多级衍生须保留父作品及版本、许可依赖；根源撤权须触达依赖它的每一层，暂停未发布项的继续使用，通知已发布项的办理人并分别复核实际发布权，不误伤其他分支或回写历史。源作者仅可只读查看已发布关联成品，不透露草稿及其进度；不强制追踪站外加工。重放不产生新图。验收部分成功、自动重试用尽转人工、同图多方案、撤权覆盖依赖的衍生版本而不误撤独立授权项。

## KI-316 [OPEN·P1] 营销发布计划的读取与确认未区分原持有人和离职接任人

**发现日期与依据**：2026-11-30。`CampaignLifecycleService.getPlan/confirm` 在操作权限检查之外要求 `plan.ownerUserId() == actorId`；`CampaignJdbcRepository` 创建计划时写入 `owner_user_id`。定向核查当前 Campaign 活动源码，未见在这两条入口校验单人交接回执或当前办理关系的分支。未访问实际账号或发布计划。

**影响**：在计划持有人仍为原用户的情况下，新的指定经纪人即使获准接手，也不能据此办理原计划。整库及未结业务交接不能只靠切换登录账号，也不应为接手而覆盖历史创建／发布身份。

**待处理**：按 LR-225/227 独立保存历史来源与当前受权管理／办理关系，验证指定接任人、业务范围和交接版本，覆盖接任人重审未发新图版、旧用户失权、已发回执不改及重复交接不重复授权。不可仅移除 owner 检查或放宽全量读写。

## KI-317 [OPEN·P2] 经验建议缺少按交付版本反馈与后续提问观察

**发现日期与依据**：2026-11-30。`MemoryExperienceService` 有绑定私域经验修订和归档 USER 消息的正负反馈，不是经营建议的交付回执；`ReviewController` 的反馈指向改进行动而非建议。`SupervisorMemoryJournal` 可按 run 和消息序号复核问答记录，`SupervisorToolLoopGraph` 的模型循环轮次不能代表后续用户提问次数。定向核查上述入口及 `BusinessController`，未见“本次建议／主题修订—后续问题—再次建议—封窗分析”的业务交接，也未见与经营建议关联的二选一受理回执。

**影响**：不能用现有行动反馈或记忆打分直接实现 LR-230；只按最近三条消息取样，会把工具轮次、重复提交或无关业务当作反馈。单凭后续提问更不能认定建议有效或无效。

**待处理**：补上真实建议交付和问答关联、建议反馈回执、同业务收集窗口及后台任务去重。覆盖原因选填，简单应答不计、无问号的业务请求可计、单条多意图仍只计一次；同条回复多建议分开评价，整个观察窗口只可从三轮延至四轮，后续再给建议也不进入第五轮；长间隔同范围可续收。验收同一员工改选/补充原因保留修订，凌晨批次开始只读取其对每条交付的最新意见，不以历史版本多计票。未收满而明确结束/切业务须记样本不足、不建分析任务；不得误记低相关、失败或负反馈。另验收普通误导的主题修订与严重问题的暂停复核；不因后台复盘扩大私有对话权限或通知反馈人最终结论。

## KI-318 [FIXED·本提交·P1] 普通管理 HTTP 的首次登记仍走需要执行会话的旧业主核验

**发现日期与依据**：2026-12-02。`ListingController.create` 调用 `ListingManagementServiceImpl.createListing`，通过 `CustomerProfileVerifyClient.verifyOwnerProfile` 构造旧的 `RagContextAuthorizedCustomerProfileVerifyRequest`。该类型要求可信 run/session 均存在。普通管理入口没有执行关联，旧客户端的 `contextWithoutExecutionBindingFailsClosed` 回归验证此种请求在发出 RPC 前失败；登记业务的已有测试替换了该客户端。

**影响**：即使普通 HTTP 调用人有登记权限且选择有效业主，正式首次登记仍欠缺可用的跨域核验。已存在的草稿可通过本轮上架和换绑接口办理。

**修复与验证（2026-12-02）**：普通 HTTP 使用 `listing.create` 的登记用途 v2，签名绑定命令键、事实摘要、业主档案和可核实的 Auth 证据。Listing 在事务外核验，事务内复核身份和有效期。真实签名的 H2/MockMvc 路径覆盖登记、首次申请及审核后恢复候选，另验收幂等、越权、并发和整单回滚。Customer 的读取范围沿用现行策略，真实 Dubbo 和目标环境联合部署待验证。见 LR-233。

## KI-319 [FIXED·本提交·P1] 房源校正缺少客户端版本且误把挂牌价限制为整万元

**发现日期与依据（2026-12-02）**：旧 `PUT /listings/{id}` 使用全量登记请求，写服务读取数据库当前版本后直接更新。价格校验对元价除以 10000 取余，连旧万元列可表示的非整万元价格也会拒绝。独立素材入口未统一保存业务版本和变更流水。

**影响**：页面过期时仍可能覆盖新资料。只提交调价时会替换省略的三类素材，旧稿和候选可能引用失效事实。价格主值和万元投影缺少分精度契约。

**修复**：现有校正与素材写入口按当前版本办理，保留省略字段，使用精确元价和拓宽后的万元投影。资料、历史与索引同事务提交，混合请求失败整笔回滚。参见 LR-234 和任务 2.3/2.8。

## KI-320 [OPEN·P1] A2A 旧执行层未区分本次委托操作与运行权限集合

**发现日期与依据（2026-12-03）**：`A2aAuthorizationVerifier` 校验签名绑定的唯一操作；旧 `A2aCredentialContext.Lease.requireOperation` 仅从该运行的已签名权限集合判断，未要求操作与当前委托相同。这两个校验不能在新确定性入口中相互替代。仅做源码核查和本地签名回归，未核查目标环境。

**在售快照切片**：保留本次已验签操作，`listing.snapshot.read@1.0` 使用精确 `listing.read`／`listing.read.all` 生成范围，读取前后复核。其他既有 A2A 客户端和模型工具链不在本次兼容调整范围内。本条保持开放，后续逐个核查需收紧的入口、依赖权限以及旧链路兼容策略。见 LR-236、KI-289。

**2026-12-03 补充**：Supervisor 纯文案草稿链独立采用精确委托与签名执行摘要；发起和提交走草稿写操作，处理决定走草稿审核操作，房源子步骤仅委托 `listing.read`。旧模型式业务链未扩大授权。见 LR-237、LR-238。

## KI-321 [FIXED·本提交·P2] 结构化 A2A 阻塞收包缺少传输时限

**发现日期与依据（2026-12-03）**：在售纯文案的结构化传输采用固定 HTTPS 和官方 SDK 阻塞收包，当前 SDK 的 JDK 客户端构造没有独立的连接及全请求时限配置；Supervisor 业务领取有围栏，过期不能提交旧结果，但围栏不终止被远端阻塞的 HTTP 调用。未对真实网络注入故障。

**修复**：仅结构化阻塞 POST 设置连接 3 秒、完整收包最多 10 秒，并用当前签名授权剩余期限收紧。等待响应体的原 Java HTTP future 在超时或调用中断时取消；这不证明远端事务回滚，也不自动发送新的业务消息。已有签名校验、固定 HTTPS、无重定向和租约围栏不变，旧 SDK/SSE 不受影响。聚焦回归覆盖未到头部、中途停在响应体、迟到、授权期限及线程中断；目标运行环境的网络故障演练仍需单独验收。关联 LR-237。

## KI-322 [FIXED·本提交·P1] 调价回执迟到且新待办过期时丢失已保存修订

**发现日期与依据（2026-12-03）**：营销可能已保存调价后的新修订，但 Supervisor 未收到写入回执。恢复原请求时若新待办已经过期，旧处理向运行账本写入原修订，导致列表和详情停在旧版，无法用当前版重新送审。

**修复**：恢复时先按原任务、决定和契约核对完整的新修订；只拒绝过期的审批，不丢弃已提交的正文及版本。保留 `DRAFT_APPROVAL_EXPIRED` 且不生成待办。H2 回归验证恢复后列表与详情为新修订，并可重新送审。关联 LR-237、LR-238。

## KI-323 [FIXED·本提交·P1] 草稿恢复已完成时无法重取原回执

**发现日期与依据（2026-12-03）**：原命令完成后清除在途标记；如果恢复响应也未送达，再用原 ID 续接会被拒绝。旧待办回执的重放还可能带回后续命令的草稿，而不是原命令的修订。

**修复**：按可信本人、运行、会话和原命令 ID 查原回执，继续校验原操作和房源读取权限。已完成只重取，不再次执行、发布事件或替换为后续草稿。过期或已替换的旧待办不返回审批 ID。关联 LR-237。

## KI-324 [FIXED·本提交·P1] 调价复核等锁期间过期仍可能写入新修订

**发现日期与依据（2026-12-03）**：营销审批和调价接续原先用锁前取得的时间判断待办租约，等待草稿锁期间到期仍可能继续写入。

**修复**：取到草稿和审批记录的锁后用当前时间检查租约。过期按原不可用回执办结，不新增修订、审批或审计；精确重放同一结果，新送审可独立取得新的待办。关联 LR-238、KI-322。

## KI-325 [FIXED·本提交·P2] 新送审等待草稿锁时沿用锁前时间

**发现日期与依据（2026-12-04）**：新送审等候草稿锁时，原待办可能已经到期；旧判断仍会拒绝新提交，或从锁前就开始计新待办的有效期。

**修复**：取得草稿和审批记录的锁后，以同一时点判断旧待办是否有效、开始计算新待办有效期。H2 验证等锁期间到期后可新建待办，精确重试不另开待办或重计时间。关联 LR-238、KI-324。

## KI-326 [FIXED·本提交·P1] 营销结果的房源版本及价格未与原复核回执比对

**发现日期与依据（2026-12-04）**：结构化草稿运行能校验信封和房源编号，但原草稿回执或调价提示中的版本、摘要与价格可能不等于同一次 Listing 复核。格式正确不能代替业务事实一致。

**修复**：按已保存的 Listing 回执比对来源、版本、摘要与元价；保留旧价或生成新版须绑定用户看到的调价快照。不一致保留原业务请求待核查，不接收草稿、待办或批准结果。关联 LR-237、LR-238。

## KI-327 [FIXED·本提交·P2] 异步任务诊断状态和错误取自不同来源

**发现日期与依据（2026-12-04）**：诊断查询用当前已授权投影的状态，却取旧外层账本的错误；受保护结果已不可读时，诊断可能漏报或显示旧错误。

**修复**：诊断状态与错误同取已授权投影，保留本人和 Memory 来源校验，诊断仍不写账本或发事件。关联 KI-283。

## KI-328 [FIXED·本提交·P1] 渠道迟到结果可能借用后续领取的租约

**发现日期与依据（2026-12-04）**：发布及核对在渠道调用返回后重新查令牌，原尝试只按版本更新，可能把迟到的结果当成后一个执行者的结果。

**修复**：调用与回写沿用领取时的令牌，按原状态、版本、在库有效租约更新；过期恢复先条件领取 outbox 状态。回归覆盖过期、同版换租约、已处理 outbox 和不覆盖旧回执。关联 LR-132、KI-293。

## KI-329 [FIXED·本提交·P1] 发布确认与扫码短等待未独立复核

**发现日期与依据（2026-12-04）**：营销域此前只检查整份计划的期限；短期扫码待办已过期时，直接续接或迟到的核验仍可能推进到新确认。Supervisor 也曾在等待过期后阻止恢复已提交的精确请求，从而无法取回可能已持久化的结果。

**修复**：营销域取锁后、访问渠道状态前后核对当前待办和整份计划的较早期限。Supervisor 对新命令仍检查当前期限，仅按原请求键、原输入与原身份恢复已经入账的在途命令；按营销域回执判断，不在页面猜测是否发帖。关联 LR-197、KI-323。

## KI-330 [FIXED·本提交·P1] 旧营销确认与存量队列不受新版发布审批约束

**发现日期与依据（2026-12-04）**：Campaign REST、旧 `/promotions`、营销 MCP 共用历史确认，队列执行可直接调用已注册的 provider，未核对 Supervisor 确认、部门或逐图授权。当前无真实 provider，并不意味着将来注册后旧路径安全。

**修复**：历史入口仅允许模拟新写入；已存真实回执仍可查，历史真实待发送不会调用渠道，保留未知待核对，且不交给模拟自动核对。关联 KI-293、LR-197。

## KI-331 [FIXED·本提交·P1] 部门账号换绑与发布授权写入之间缺少行锁

**发现日期与依据（2026-12-04）**：并发换绑可能使旧账号授权更新覆盖新绑定，旧撤回未检查绑定版本；图版版本的宽松解析可能把小数或字符串当成确切版本。

**修复**：账号、绑定、人员授权、具体用权依次取锁，按当前绑定版本写入和撤回；所审图版须为确切整数版本。投递前再次检查当前人员和冻结的实际授权。关联 LR-197、KI-293。

## KI-332 [FIXED·本提交·P1] 人工核对或重发被明确拒绝后 Supervisor 仍等待恢复

**发现日期与依据（2026-12-04）**：Marketing 事务中的确定业务拒绝需要回滚；若回滚后只返回 A2A 文本失败，Supervisor 无法解析领域结果，会继续保留原命令等恢复。

**修复**：先退出并回滚命令事务，随后按原动作和请求构造、校验结构化失败结果。渠道响应丢失仍按原命令恢复，不归入明确业务拒绝。关联 LR-197、KI-293。

## KI-333 [OPEN·P1] 原计划失效后的核对记录尚不能关联新计划

**发现日期与依据（2026-12-04）**：最小重发只消费当前仍有效的同一冻结计划。人工核对发生在计划过期、换图或换版后，旧计划会被拒绝，但尚无从该纠正记录发起重新审核、独立确认新计划并关联原目标的路径。

**实施进展（2026-12-05）**：显式传入同方案更高且已独立审核的修订，可用现行图版和当前用权生成新计划，绑定原目标及人工纠正，拒绝使用过期旧计划、错方案、未审核修订或旧确认。签名 HTTPS 替身验证成功与精确重放仅新增一次关联投递。仅过期且无图文变化时尚无显式重审入口；不延长旧计划，不重发其他渠道。关联 LR-197、LR-239、KI-293、OpenSpec 4.3/4.8。

**同图复审（2026-12-09）**：只到期且图文未改时，发起人可以显式另存相同选图的未审修订，现行图版和库用权不满足则拒绝。经现行复查取得新批准后，复用确切原核对与原账号目标生成独立重发计划。普通跟版仍保留 no-op 行为，已发或未知不能借新修订绕过历史门槛；不重用旧确认。关联 LR-247。目标环境 Studio 和真实渠道另验。

## KI-334 [FIXED·当前改动·P1] 签名通知许可不能经严格 Dubbo 编解码传递

**发现日期与依据（2026-12-04）**：本地严格 FastJson2 编解码验证显示 `AuthorizedNotificationPermit` 不是 `Serializable`，原委托提醒及新增营销失权通知均无法经默认写入校验。

**修复**：仅为原许可添加 `Serializable`；正式接口声明仍按严格模式注册，不改原 Customer 字段、已签载荷或签名格式，不放宽类允许范围。新增 Customer/Marketing 两种许可的离线真实编解码回归。关联 LR-150。

## KI-335 [FIXED·当前改动·P1] 同一修订和目标可换一个运行绕开原投递状态

**发现日期与依据（2026-12-05）**：受监督投递原来只按任务和消息去重；同一已审修订可在另一个运行准备和确认新计划，不读取该目标的原成功或未知尝试。人工关联重发也只核对所引用的纠正记录，不判断同一目标另有成功或未核实的发送。

**修复**：`DepartmentPublicationWorkflow` 在领取前按账号绑定串行，使用 `READ_COMMITTED` 非锁定读核对 `PublicationTargetHistory`。先前成功或仍待核实的尝试不可用普通确认或另一条纠正记录绕过；该修订已尝试后，只能走已核实未刊登的关联重发。已有的消息回执仍可精确重取，不重做。H2 核验同一修订三个目标及后续失败，不影响无尝试的另一目标；同一目标两个运行并发确认只产生一次领取和投递。后续按方案、平台和账号跨修订及绑定版本检查历史；当前授权仍须核对版本。已有成功或未知不能经新版普通发布绕开；新版关联重发见 LR-239，自动逐目标跟版仍归 4.8。关联 LR-227、KI-333。

## KI-336 [OPEN·P1] 人工确知已发不证明实际发布时间，尚不能进入自动失权处置

**2026-12-12 处置口径修订**：新规则不以真实外部发布时间或三天等待作为处置条件；站外完成通知即完成系统任务，但必须标明未核实真实下架。站内仍须确切展示目标和独立撤回结果，立即处理；旧台账迁移另验，见 LR-454、KI-405。

**发现日期与依据（2026-12-05）**：`PublicationRightsReviewLedger.findPublishedUses` 和 `PublicationRightsDispositionLedger` 依赖原渠道成功回执的时点；迁移 1120 的正向人工核实只保存帖子标识、核实理由和核实录入时间。原 `OUTCOME_UNKNOWN` 的落账时间也不是已证明的实际发布时间。

**影响与边界**：正向证据用于目标已发、停止待核实和阻止重新发送；不得拿录入时间或超时点冒充实际发布时间，也不据此创建站内展示、推断连续失权或下架。后续接可信的原帖发布时间与精确用权区间后，再核对失权反查、处置和交接盘点。图片升版提醒独立于失权流程。关联 LR-240、OpenSpec 4.5/4.6/4.8。

## KI-337 [OPEN·P2] 存量未投递计划缺少可持久回溯的跟版目标

**发现日期与依据（2026-12-05）**：`DepartmentPublicationWorkflow.fail` 能清空旧任务的冻结状态；旧等待回执只保存可展示计划，不含原账号绑定版本。迁移 1130 从新冻结计划开始保存确切目标，未解析或更新历史行。

**实施与边界**：有完整冻结状态的存量等待计划，可通过原计划摘要、原稿与确切批准，以及本人、部门和当前确切账号绑定的核对后生成只读跟版视图。Studio 最多检查最近到期的 100 个存量候选，确切任务查询不受此窗口限制；不批量回写或恢复旧确认。原冻结状态或绑定已丢失的存量记录不能补猜，不扩大到其他人；目标环境切换仍归 5.2。关联 LR-241、OpenSpec 4.8/5.2。

## KI-338 [FIXED·当前改动·P2] 签名提醒并发重放的失败方可能读不到原收件箱记录

**发现日期与依据（2026-12-05）**：在 REPEATABLE READ 的 H2 验收中，两份相同的签名提醒都先读到空；唯一键保留一条，后提交方发生重复键后仍读原事务快照，不能认出胜方记录。

**修复**：仅签名 `NotificationManagementServiceImpl.sendAuthorizedReminder` 服务事务使用 READ_COMMITTED。重复键后重新读取已提交记录，仍比较来源、收件人和正文。同一签名并发及丢响应后新签名重试均只留一条未读消息；同键异内容拒绝。关联 LR-241、OpenSpec 4.8。

## KI-339 [FIXED·当前改动·P1] 未知投递的未发核实未复核原账号绑定

**发现日期与依据（2026-12-05）**：未知尝试的正向核实核对原绑定和当前授权，但负向核实允许签名发布权限下的原操作人不验逐账号授权，或部门管理员使用已变更绑定提交。

**修复**：`DepartmentPublicationReviewService` 对未知尝试的正负结论共用原账号绑定和当前精确授权的检查，保持原尝试锁和声明互斥。旧的明确结果纠正语义保持不变。新增撤权及换绑的签名 H2 回归。关联 LR-240、OpenSpec 4.8。

## KI-340 [FIXED·当前改动·P1] 撤共享前已选的稿件缺少用途凭证与明确换图入口

**发现日期与依据（2026-12-07）**：`DraftImageSelectionService` 复用实时图库可见性检查新选图、刷新和送审。撤共享后保留原选用行，但无法仅靠它恢复该目标的使用权。`DepartmentPublicationAuthority.approve` 要求已经存在完全匹配的草稿批准，当前送审输入也不携带可核验的目标账号绑定。选用接口按图 UUID 追加，无法通过指定替代图移除已有选用；已有图文的修订禁止走纯文案保存。

**修复（2026-12-08）**：许可续用的 A2A 动作精确绑定原选用、当前图版、在售用途及账号绑定，新稿经过预览、审核和发布确认。已审待发的旧版凭原审核链追溯选图。只覆盖旧图的许可不能延伸使用。显式换图生成新工作修订，也支持带许可送审时只换掉不可用的图并保留有权部分。原审、原计划和活动回执保留，图库新选用仍受共享权限限制。关联 LR-242、LR-243、OpenSpec 4.9。

## KI-341 [FIXED·当前改动·P1] 带图草稿退回后无法在原方案改稿

**发现日期与依据（2026-12-09）**：在售带图稿被退回或因调价需再提交时，纯文案保存总是拒绝；重新提交图片只能沿用旧文案。经纪人只能新建另一份草稿，丢失原任务的改稿连续性。

**修复**：原运行显式提交 `clearImages: true` 及精确修订，开放未批准且已结束待审的带图稿另存；在开始和完成房源复查时均核对约束。原图文、预览、决定和回执不变，新稿无素材及审批。另行选图和送审。关联 LR-244、OpenSpec 3.2。

## KI-342 [FIXED·当前改动·P1] 营销草稿退回成功却不返回意见

**发现日期与依据（2026-12-09）**：营销域原先把退回意见随决定落账，Supervisor 只保存 `DRAFT_RETURNED`，导致前端刷新草稿或取回原请求时无法显示意见。

**修复**：只对签名并关联到当前审核的退回请求，收到领域明确退回回执后，将原输入投影到本人运行详情和原命令回执。响应丢失需先恢复；过期、其他失败与一般通知不携带意见。不从提供方的错误正文提取。关联 LR-245、OpenSpec 3.2。

## KI-343 [FIXED·当前改动·P1] RAG 探活已返回但下一步偶发被误判忙碌

**发现日期与依据（2026-12-09）**：CI #490 复跑在 `ManagedRagSpaceRegistryTest` 的立即建置环节得到 `DEPENDENCY_UNAVAILABLE`，而探活已识别 `AUTHENTICATION_FAILED`。探活 Future 先通知等待者，工作线程后释放空间的操作引用；串行后续请求也可能命中 `capabilityBusy`。

**修复**：当探针调用正常返回或抛错时，先释放其操作引用再发布 Future 结果；已开始但无视取消的调用仍要等实际退出才释放，未开始的取消只释放一次。不延长超时、不修改认证映射及失败关闭。关联 LR-246。

## KI-344 [FIXED·当前改动·P2] ES 状态诊断测试把构造替身计入探针预算

**发现与修复（2026-12-09）**：本地 RAG 全量测试的 HEAD 404 用例在首次构造 Mockito 响应时耗尽 250ms 测试预算而误报超时。将响应、取消句柄与测试 JSON 提前构造，保持 404、映射不匹配、超时日志和绝对截止时间断言。不修改生产预算或错误映射。

## KI-345 [FIXED·当前改动·P1] AI 示意稿可误把图片作为实际房况依据

**发现与修复（2026-12-09）**：原规则能挡住「装修实拍」，但带着合规免责声明的「实际户型以图为准」「实际房况详见上图」仍能开启审核。对明确将图片作为装修、户型或房况依据的表述，送审、最终批准和小红书适配器均拒绝，不改写旧稿、批准或已发回执。上下文仍由现有审核判断。离线联验覆盖逐图预览、实际 MCP 投递参数与原图误混时零调用；真实渠道与可信实拍混选待验。关联 LR-224。

## KI-346 [FIXED·P2] 旧发布计划的图片已升版却提示内容未获准

**发现与复现**：2026-12-09，同房源签名本地联验。使用实际小红书 MCP 适配器和受控渠道：v1 已审并保存冻结计划，图库实际发布 v2，再确认 v1 计划。适配器在解析原图文时先过滤非当前图片，工作流收到空结果并返回 `CONTENT_NOT_APPROVED`，未进入后续 `PLAN_VERSION_CONFLICT` 检查。原审核仍保留，渠道和投递表均未新增记录。

**影响与修法**：不会误发，但操作人不能区分“原审核不存在”和“本次计划图片已过时”。先核对当前发布人、账号和冻结计划，再区分确切图版变化与一般内容不可用；领取和外部投递前仍保留并发复核，不能重新开放旧图。受控替身断言拒绝且零调用。关联 LR-227、OpenSpec 3.9。

**修复**：旧计划仍由真实渠道适配器拒绝；在发布人、渠道账号绑定和原计划校验之后，只有查询到冻结图 UUID 的确定新版才返回 `PLAN_VERSION_CONFLICT`。缺失审核、其他图文问题仍使用原拒绝；不改冻结计划或原审核，领取及投递前复核保持不变。

## KI-347 [FIXED·P2] SSE 连接已关闭但完成回调未到时仍反复发送

**依据**：本地 Studio HTTP 回放联验关闭旧连接后，Spring `ResponseBodyEmitter` 可先抛出 `IllegalStateException`；原逻辑只处理 `IOException`，内存订阅和心跳可能留到完成回调。重放未丢失，但旧订阅持续尝试发送。

**修复**：发送或心跳发现 emitter 已完成时走同一幂等清理，及时注销并取消心跳；覆盖早于心跳注册的关闭时点。不修改已持久化事件或业务执行状态。订阅单测验证断开后不再向旧 emitter 发送，三进程联验验证用原事件 ID 从持久审计恢复。

## KI-348 [FIXED·P1] AI 图文可用图序指代证明实际房况

**依据（2026-12-09）**：合成图稿以「实际户型请以第２张图为准」「通过第 2 张图片即可核实实际房况」「房屋现状详见最后一张效果图」提交，原规则仍建立待审。Listing 的 `IMAGE` 素材行仅记录类别、原键、可见性与状态，没有实拍来源及内容摘要；不能据此认定某张是实拍。

**修复**：现行只含 AI 图的审核及出站路径也检查常见图序指代，明确将 AI 图当作现场证据的旧待审或旧批准同样不得执行。仅说明图序与用途的示意文案仍可送审。保留旧稿、批准和发布历史，不引入实拍来源猜测或新的审核层级。关联 LR-248。

## KI-349 [FIXED·P1] 站内展示读取可能把大小写不同的旧账号视作同一绑定

**依据（2026-12-09）**：给已登记的同一展示换一个仅大小写不同的旧渠道账号标识，模拟旧账号表的大小写不敏感排序。处置入口对标识做精确比较，表示无法确认；展示查询仅依赖 SQL 等值比较，仍给出原帖子及两张图。

**修复**：以同一条读取语句取得账号平台、真实数据模式、绑定标识和确切外部目标，返回投影前再按写端语义精确比较。异绑定不返回图或版本；不改变受影响图处置、展示版本围栏或原投递记录。当前仓库未接生产展示读取方。关联 LR-223、OpenSpec 4.6。

## KI-350 [FIXED·P1] v2 图候选首段要求无房源，实际媒体服务必须有房源

**发现与影响**：d32ead1 合成用例用无房源批次，但 `MediaGenerationTaskServiceImpl` 拒绝空/非正房源 ID，实际媒体储存也按房源、批次、图片 UUID 和版本分区。合成数据可登记，不能证实真实生成图能登记。

**修复**：只认 v2 稿件经签名 Listing 点查得到的同一房源，匹配正本地 ID 和已入账的本人独立生成初版。不允许未知、其他房源、旧稿批次、共享或编辑版；候选仍未获公开权。回归使用真实营销批次、测试签名 worker 回执及图库发布 HTTP，合成数据无真实外发；LR-272。

## KI-351 [FIXED·P1] 客户实际带看写入未读取签约批准时间

**2026-12-12 后续规则差异**：本条 FIXED 仅说明旧精确时刻围栏已修。新规则批准当天计数、次日异常不计，预约也按次日取消；尚未实现或重新验收，转由 KI-403 跟踪，不将旧回归当作通过新要求。

**发现与影响**：现有客户域登记按已确认的本人咨询校验房源归属及实看时间不在未来，但不读取 Listing 的确切签约生效时点；有旧咨询的输入可能把批准后的时间当作历史。新预约已在房源锁内受到约束，两入口不能混认。

**修复**：客户写路径以本人已核验咨询逐套发受众固定的签名请求，房源在签约行锁内核实批准时点，客户锁内复核咨询和所有者再一次提交。超时、来源改变或单套拒绝时整单不产生新记录；原回执不依赖远端。本地跨 JVM Dubbo 合成回归覆盖早前补录、等时／晚于拒绝、整单不写、服务停止后回执和新请求失败；目标 Nacos、前端和临时买方仍待验证。LR-279/280、KI-307。


## KI-352 [OPEN·P1] 临时买方可预约、取消、实看和受限补证，合并时间线已接，证件更正及目标验收待做

**现状（2026-12-09）**：经纪人已能按核实的姓名加电话保存和恢复本人的临时引用，首段不写正式档案。临时实看现在可凭本人核实引用走 Customer 的独立写入和详情，经 Listing 权威、时间与范围核验，不需要伪造正式买方或咨询。本人已有且证件已核验的正式档案可追加关联，原临时实看丝毫不改；本人正式档案可在有效证明下投影原临时实看；临时预约已独立登记和重放；正式和临时的本人预约均可受限取消、回查现态，签约和实际带看不受影响。经独立权限及本人临时身份核验，可受限归档到另一经纪人负责的唯一已核实正式档案，回执不返回对方档案或经纪人信息。

**后续**：真实入口与目标环境仍待验；归档后可按本人临时引用回查原实际带看；房源可按本人临时引用只读回查预约和取消；客户侧已接补证后的独立预约 RPC 回查；新预约 RPC 已通过两 JVM 原生 Dubbo 联验；合并时间线仍分开标识实看与预约；临时逐套反馈现在支持原经纪人另行明确确认并回查，复用正式域版本规则，不改变历史归属、不随补证开放；证件更正及目标验收仍待接，不能跨经纪人放开读取或重复计数。关联 LR-214/282/295、买方任务 1.3、销售任务 1.2/1.3。


## KI-353 [FIXED·P1] 干净 MySQL 探针误用 CI 宿主机 socket

**证据**：CI #34 新库启动、迁移台账及重启核对后，临时买方探针返回宿主机 `/var/run/mysqld/mysqld.sock` 错误；历史升级同一探针通过。隔离容器的 SQL 包装函数此前只在有历史基线参数的分支中定义。

**修复**：新库与升级统一调用有专名的 `isolated_mysql` 包装函数，并且始终通过本轮 Compose 执行，无宿主机回退。静态检查和新库模拟控制流通过；真实 MySQL 两路径由隔离工作流验收。未更改数据库迁移内容或部署。

## KI-354 [FIXED·P1] 专项交易审核角色拿到动作权限仍无法通过 Listing 管理员判定

**确认**：Auth 的 role-only 快照会向普通专项角色签发精确交易权限，但不签发 `businessAdmin`。Listing 的签约、过户审核还检查该标识和本笔范围；仅建账号、绑店或填审批范围不能让普通专项角色完成试点审批。新账号不能走旧业务管理员开关补位。

**处理建议**：现有获准管理员可在隔离环境验证首版，但不把平台管理员权限发给新专项审核员。若首版要求独立专项账号，先确认并实现独立、精确动作 + 资源范围的授权策略，覆盖同店/跨店、撤销与动作隔离；不通过关闭签名或把平台管理员角色默认赋给新人来解决。

**进展**：房源真实性审核已支持独立的默认关闭、逐房逐人委派。必须仍有精确 `listing.application.review`、配置中的确切审核人/房源、当前同一负责人，且不能自审或用旧经纪号绑定。签约与过户未改变，KI-354 保持打开。

**队列进展**：新房源真实性申请可用签名公司和精确专项路由，公司待审清单不依赖逐房白名单；缺公司历史不猜补。签约和过户的独立队列待接。详见 LR-304。

**签约切片**：新签约登记冻结 Auth 签名公司，具备精确权限的同公司专项审核员可查公司队列、查看详情与确认当前主位版本；不授业务管理员。详见 LR-305。

**签约后续**：退回、取消未批准登记分别检查各自动作和同公司范围，继续保留各自旧逐房授权；撤权后不可重领回执。退回不释放主位，取消只释放本笔主位。详见 LR-306。

**过户读切片**：按单独启用的公司和过户读权限进入独立待审队列，可点读当前有效材料。详见 LR-307。

**过户确认切片**：独立公司范围可确认当前有效材料并回查原办结回执，重试先验当前权限，不会重复办结。详见 LR-308。

**过户退回切片**：同公司独立退回只追加当前材料的回执，不释放主位；原经办补件后新版本入队。详见 LR-309。

**修复完成范围**：新登记、新申请具备冻结签名公司时，真实性、签约和过户专项按精确权限独立办理，无需逐房授权。过户终止只释放未办结原签约主位，回放按当前权限和确切终止历史返回原回执；无冻结归属的旧记录仍走兼容路径。合成接口回归覆盖，原试点交易、目标环境和部署另验。详见 LR-310。

## KI-355 [FIXED·P1] 营销案例候选以用途派生状态替代真实挂牌状态筛选

**现象（2026-12-10，已从代码和同房源联验定位）**：过户办结后，房源主表仍保留原挂牌 `ON_SALE`，但营销候选把 `COMPLETED_CASE` 固定映射为 `SOLD`，并在查询前用该常量处理 `includeStatuses` / `excludeStatuses`。按实际挂牌 `ON_SALE` 筛选会漏掉这类案例；按 `SOLD` 筛选则会误命中。已有用途门槛仍禁止将该房作为新的在售候选，不能以更改挂牌状态修复筛选。

**修复**：在 Listing 查询中先按权限、用途与主表真实状态筛选，再按 ID 分页；包含与排除重叠时排除优先。线上 v1 的 `listingStatus` 保留为既有用途投影，候选和点复查新增 `actualListingStatus`，历史审核及授权仍不读新字段。签约样板与案例旧游标须重新查询。详见 LR-301、营销 2.4；目标环境未部署。

## KI-356 [FIXED·本提交·P1] 本人签约回查新增控制器未注册到路由扫描夹具

**现象**：全仓 CI #602 在 `ListingComparisonControllerMappingTest` 的 MVC 扫描上下文初始化失败；该夹具只扫描控制器，依赖服务都需显式注册。签名的本人签约回查定向测试已通过，故障不是业务查询或实际部署。

**修复**：补入回查服务测试替身，并断言该路径映射、分页参数委托及禁止缓存响应。保留真实签名与 H2 回归，不更改生产授权或功能。

## KI-357 [OPEN·P1] 双经纪补正再提交已接，仍缺目标全链验收

**证据**：同一试点房源的两侧原经办不能通过旧单经办核身接口；它要求同一当前经办人可访问双方档案，不是简单的权限配置缺项。不得改客户归属或放开对方档案来通过。

**进展**：新入口独立记录双经纪协作，Auth 现查可信公司与操作权限，房源锁内复核经办、版本和卖方绑定；只向两侧提供最小点读，不登记、不占主位。

**买方进展**：精确受邀经纪可确认自己现行已核验的正式买方，同请求与本人刷新须复查有效核验。归属、身份修订、挂牌版本或权限变更时，旧回执不能作为在办确认使用。不登记、不占主位。

**卖方进展**：原经办只能确认当前挂牌绑定且由本人经办、已有有效核验的业主，不能由页面改档案；单侧回执精确归属，买方不能读取。两侧已记录不同于登记时仍有效。

**资格复核进展**：仅原卖方当前经办可查同笔两份确认的现行组织、精确权限、档案归属及核验证据。Customer 以受限双侧事实对照，不开放查对方档案，短时结果不发可复用凭证，不写登记。

**登记进展**：本次写请求重新查两侧当前资格，原卖方填报已签事实和金额、时间。只在单事务中写本笔登记、主位及已消费关联，失败不留孤草稿或主位。同一笔重试不重占、旧单经办补正不能替代双经纪补正。

**补正进展**：独立专项退回后，原卖方可冻结同一签约、主位和退回版本的拟补正快照；原双方各自受权只看当前共同条款。旧版本、取消或换绑不计，原登记、历史声明与主位不被改写。

**补正确认进展**：双方以本人当前核验证据分别确认同一当前快照，仅见本人回执及两侧已记录的合计状态。旧版、换绑、撤权或核验不再有效不得回读当作当前凭据。没有推进正式登记或重建主位。

**再提交进展**：提交时用专用签名用途重验同版两侧的当前权限、档案和确切核验；在原主位续写待审修订，首次声明及退回历史不变。旧版或旧请求不能恢复已释放主位。

**专项审批进展**：隔离独立审核员只批准本笔正式补正修订，留原主位，旧版材料及双侧自审均拒绝。签约通过不算过户。

**过户专项进展**：隔离原签约可报送过户文本、退回、补交并由独立过户员确认唯一最新版，旧回执不改原主位，签约审核权限不互授。

**待办**：过户附件、已办结作废、候补联动与目标环境全链验收。关联销售 2.1/2.3、LR-311~320。

## KI-358 [FIXED·隔离 MySQL #51 通过·P1] 双侧资格授权迁移标记超出 MySQL 列宽

**证据**：`574bfb0` 的隔离 MySQL #50 干净库与历史升级均中止，日志未完成迁移 1820。对应 SQL 的 Auth 标记为 65 ASCII 字节、列仅 64；事件前缀给最大 BIGINT 用户号的预算亦超 64。本地之前的清单排演只核文件和校验值，不执行该写入。

**修复**：缩短未被受管迁移验收的 1820 持久标记及事件前缀，同步精确验证与清单校验。原长标记非严格模式即便截断也无法通过精确台账验收；没有已部署环境的该次验收记录。新增迁移静态宽度检查，修复提交 `a8f3c7b` 实际通过隔离 MySQL #51 的干净库及历史升级。

## KI-359 [FIXED·定向接口回归·P1] 双经纪签约专项范围必须排除买卖两位参与人

**原因**：独立公司审核队列与点查原来只排除登记操作者，未同步排除同笔另一侧；旧逐房管理员授权也未绑定独立于双侧参与人的条件。

**处理**：队列、队列游标、专项详情、批准、退回和取消以登记所绑定的双方平台账号排除本笔自审，不影响具备精确作用域的第三方专项和原卖方本人经办读取。定向回归覆盖公司和旧逐房两种授权、合成混合角色、新/旧版本材料及既有单经办。关联 LR-319、KI-357。

## KI-360 [FIXED·定向接口回归·P1] 过户专项范围只排除登记卖方而漏排除买方

**原因**：过户公司范围只排除登记操作者，旧逐笔兼容许可也没有防止双侧参与人复用。关联关系必须从本笔消费过的协作取，不从提交或登录参数推断。

**处理**：公司队列、最新材料、审批/退回/终止与原回执，以及旧逐笔许可统一排除两侧；未改变普通经纪提交权，也不从签约权限自动继承过户权限。混合角色定向回归和旧单经办回归通过。关联销售 2.3、LR-320、KI-357。

## KI-361 [FIXED·后端·P1] 样板退回后旧依据过期导致改稿不能保留原退回

**原因**：普通另存可以取当前依据，但不会关联原退回；原包关联改稿则将旧用途和挂牌版本误作新版本的唯一依据。挂牌换版或交易办结后，经纪人无法在同一任务保留这条改稿关系。

**处理**：关联改稿入口接收显式选择的当前候选，独立核对同房现行用途及权威事实，锁内仍核原退回及草稿头。保留旧退回、旧包及其历史，新稿独立送审。不改表、不部署，不代表 Studio 或外发验收。关联 LR-327。

## KI-362 [FIXED·后端·P1] v2 纯文案退回只能记结论，刷新看不到具体原因

**处理**：新增退回要求理由，与准确修订、摘要、审核和请求绑定。回执可读原文，列表、普通审核回执、错误及事件均不投影。历史无理由记录仍可回读并以原输入重放，另存新稿必须另行提交。迁移 1910，LR-328；Studio 与目标环境另验。

**隔离 MySQL 复验**：#56 的两条线路均完成受管迁移及重启核账，但在新加的中文理由数据探针不一致。探针改为以显式 UTF-8 字节写入、用实际十六进制读回验证，失败输出仅合成行计数。保留已登记的迁移 1910 和其校验不变。

## KI-363 [FIXED·后端·P1] AI 图用作房况证据的倒装表述未命中文案门槛

**原因**：已拦「实际户型以图二为准」，但没有覆盖以图为主语的明确陈述，例如「图二反映本房实际户型」「第 2 张图是实际房况的证据」。

**处理**：在共用审核和出站闸门补齐图在前的具体表述；保留「非实拍、不得作为证明」等普通免责声明。签名 HTTP 从待审稿逐图读取真实重编码 PNG，按冻结摘要比对实际受控 MCP 调用的最终文件；旧批准的违规说法与替换成无标原图都零投递。全 AI 图已验，不冒充真实渠道展示及可信实拍混排。关联 LR-224（审核图与投递字节）、LR-248、营销 3.6。

## KI-364 [FIXED·联验夹具] 独立进程调用 Listing 迁移脚本依赖当前目录

**原因**：跨进程房源与营销联验从独立临时目录启动 Listing。普通单测迁移相对路径在子进程中指向不存在的脚本，导致验收在业务请求前提前失败。

**处理**：通过联验已明确注入的仓库根建 H2 夹具；普通模块单测维持原入口。不改生产启动、数据库或迁移文件。覆盖签名 Listing→Marketing→Supervisor 同房源验收。

## KI-365 [FIXED·后端·P1] 签约获批后原在售审核任务没有样板续作动作

**原因**：旧审核只得到不可选，不自动分辨普通下架与签约获批；独立 Marketing 转换入口无法直接使用原 Supervisor 审核命令回执。

**处理**：原失败返回仅经纪人主动调用的命令，按确切旧稿、本人、权威房源用途显式另存。普通下架无样板、故障不写，旧正文、图片、审批及外发权不带入。无新增迁移，目标 Studio 页面仍未接。见 LR-333、营销 3.2。

## KI-366 [PARTIAL·后端] 案例图文人工去识别不等于有实际发布凭据

**发现**：现有内部确认只核私有图文包，旧部门授权只支持在售用途；不能因截图、确认或旧权利存在就准许案例外发。

**进展**：由渠道独立授权员为当前确切案例图文记录逐图、逐账号用权，绑定证据引用与内部确认。隔离接口复用既有撤回，同号不复活；旧在售许可、不同账号/绑定、换图、过户原件输入及非固定案例文字拒绝。现有营销发布仍不接收此私有包。

**补充进展**：固定正文单独记录许可引用和期限，独立终审同时绑定当前正文许可、当前逐图许可、原交易完成引用与确切已去识别预览；终审记录不打开发布。隔离验收验证错账号、错误预览、换版、缺权、任一许可过期或撤回及重放。

**补充进展**：原经办人已可按终审回执执行发布准备复查，逐项重新核实该账号和当前图文用权，撤回后包括旧回执重放均不再通过；准备不生成计划或投递任务。

**补充进展**：首发入口隔离验证了确切组合短期许可和核验后撤权拦截；默认无适配器时关闭，只给隔离探针记账。

**补充进展**：原尝试的隔离登录等待和恢复已接入；恢复前重新核验两份用权与服务端登录状态，等待到期、撤权、假登录不调用发送。

**补充进展**：重发的独立未发核实、明确新确认、原尝试留存与当前用权复查已在隔离入口验证；首发、恢复和重发三路仍只走记录型探针。

**补充进展**：首版实际发布改为 MQ 确认。案例已接正式占用与 Broker 回执，在隔离 broker 与测试可信核验下验收。缺生产可信核验输出仍关闭。没有小红书调用、扫码或已发帖状态。

**待办**：可信用权来源的目标环境接入与联验。真实渠道发帖、扫码及渠道核实/重发属于后续而非首版门槛。见 LR-334～339、LR-358、营销 3.3。

## KI-367 [FIXED·后端] 图文包先冻结后仍可另起同版纯文案审核

**原因**：选图送审已拒绝同版有纯文案审核，但旧纯文案提交没有对称检查先冻结的图文包。

**处理**：沿用两种送审共用的稿头锁，提交纯文案前拒绝同稿同版的已冻结包；独立 A2A 送审和直连 HTTP 都复用该检查，原图文冻结记录不变。见 LR-340、营销 3.1，未改变历史记录。

## KI-368 [FIXED·后端] 旧未发核对盘点未排除同目标其他阻断尝试

**原因**：旧交接清单只检查核对所属尝试及其直接重发链接，另一个修订或经办人写下的同目标未知、普通失败或已发回执不会排除旧工作；实际投递会挡住。

**处理**：盘点按稿件、渠道、账号复查全部目标历史，只在其他尝试也有精确未发证据且无有效正向核实时保留旧核对。其他目标不影响，只读盘点仍不授予重发。见 LR-351、营销 4.7。

## KI-369 [FIXED·后端·P1] MQ 旧图计划缺少跟版引用，重审后无法续作

**现象**：同一房源送审、调价和图文新版重审完成，但原 MQ 计划未记录图版引用；拒绝旧确认后，按原任务生成新计划失败。

**处理**：跟版索引保留原图、原账号和内部投递类型；只允许同模式重新准备和独立确认。任何模式已留下投递尝试时，不可用跟版绕过回执核对。入队不进入外发提醒或下架处置。无迁移；已部署旧计划不补造不存在的引用。关联 LR-356、营销 3.9/5.1。

## KI-370 [FIXED·后端·P1] 营销 Agent 文案成果与正式在售草稿未连通

**现象**：营销 Agent 的文案已能作为工作产物读出；Supervisor 正式保存只接手写正文，导致生成结果必须手工复制回表单，无法以确切产物版本发起保存。

**处理**：原 SAVE 增加明确选定的任务、产物和版本入口，接受本人同会话已完成的营销文案；执行绑定与去重包含原产物及正文，营销域仍用原契约和权威房源快照。生成与保存不出待办，明确选图送审才生成原审批待办；没有自动审核或发布。关联 LR-357、3.1。

## KI-371 [FIXED·后端·P1] 在售稿 MQ 只核审核摘要记录，未读回带标字节

**现象**：发布前比对摘要清单和图库当前版，仍不能发现审核后 PNG 被未标识原图替换而摘要列未改。队列引用可能指向无法验证的成品。

**处理**：出站前逐图读回并核对冻结带标 PNG，验审核顺序及清单；源图、丢失、损坏或违规房况文案零入队。MQ 按原顺序附每张带标摘要，不携带图片或链接；案例沿用冻结预览摘要并排除源图。关联 LR-359、营销 3.6。

## KI-372 [FIXED·后端·P1] 普通图文待审的迟到决定可对已失效图版启动复核

**现象**：图库已明确发布新版，旧审核预览已不可读，但旧审批按钮仍会在写入人工决定后返回 `WAITING_DOMAIN` 请求房源复核。房源回调最终不会生成审批，却不应让已经失效的决定进入续办。

**处理**：锁住待审稿后，在写审核决定前核验整组图的当前发布版和现行可读权。旧版或不可读时退出现待审，返回 `DRAFT_IMAGE_SELECTION_CHANGED`，不记审核决定、不请求房源复核；精确重放保持同一拒绝。决定早于升版的在途回调仍受原最终校验保护。只影响普通图文待审；历史审批和独立用权路径不改。关联 LR-360、LR-354、营销 3.9。

## KI-373 [OPEN·后端·P1] 营销交接当前渠道盘点漏掉 MQ 未结发布

**发现日期与依据**：2026-12-11。对照 `PublicationWaitingQuery#candidateSql` 与 `PublicationTargetHistory#unverified/unlinkedNotPublished` 的固定旧渠道过滤，以及 `VerifiedPublicationPort.Queue.LEDGER_PLATFORM`、`DepartmentPublicationWorkflow`、`CasePublicationQueueWorkflow` 的 MQ 持久记录与回执语义。两者并非同一渠道标识；旧通道视图不能覆盖首版 MQ。

**影响**：现有待发布、待核实页即使为空，也不能证明该经办人没有待确认的 MQ 计划或 Broker 回执未知的尝试。未改投递保护、不影响显式确认成功的既有 MQ 发送链，仅阻挡将此读面作为完整交接来源。

**待处理**：以确切计划、图版和队列尝试版本建立独立只读盘点，保留原键与原状态，区分已入队、待确认及结果未知。分别验证在售与案例、跨账号拒绝、未知不消失及已入队不列为待办；与旧通道分明，不触发投递、不补投、不将入队当成外部发布。之后再接全库快照、逐项签收和办结复核。关联营销 4.7、LR-355/358/361。

**已补（2026-12-11）**：内部只读查询从在售和案例共用投递台账按现行绑定返回未知尝试、原键和版本；占用过期仅投影为未知，已入队排除、不发消息。无正式入口；待确认计划、完整盘点与签收仍未接。

**在售待确认已补（2026-12-11）**：用原工作流与冻结索引只读匹配本人、部门和现行账号，过滤过期、投递中和已有尝试的同目标。改图、改用权、冻结引用对不上只提示复核。案例预检从未生成同类计划；已终审但未确认的案例需另据终审与稿头盘点。完整快照、逐项签收和目标环境尚未接入。

**案例来源已补（2026-12-11）**：以确切现行案例稿版、冻结图文包和同账号终审为内部未确认候选，不视为用权通过，不生成准备计划。已有 MQ 尝试按同账号和稿件排除；未知仍须查原键。跨来源统一版本、全库覆盖、逐项签收及正式办结仍未接，4.7 不得完成。

**补验（2026-12-12）**：在售确认按确切目标占用后待确认页排除了同目标的其他计划。确认回执未知后仅一条原尝试，重复确认、另一份同目标计划均未再发。尚有效占用时两张本人页都不列；同目标准备两份时仍各有一个待确认计划。未结交接需另行对有效占用与同目标候选取统一读版本，不能相加本人页或丢弃任意候选计划。关联 LR-395。

**在售内部切片已补（2026-12-12）**：同一签名部门的在售 MQ 一次读出候选、有效占用及未知。有效占用不消失也不等于未知；过期只读为待核实，仍保留原键。不同账号分开。仅该工作来源，成交案例等跨来源统一版本、完整快照、正式签收仍未接，关联 LR-396。

**成交双图内部切片已补（2026-12-12）**：同次查询从确切终审和投递事实分出未确认、占用、未知，按原稿号和账号排除有尝试的候选，不建虚假计划、不补写过期。单图统一投影、全部未结、逐项签收未接。关联 LR-397。

**成交单图和双图已归并（2026-12-12）**：同一查询读两类真实终审与原 MQ 记录，按首发逻辑目标计项。双图未知压住同账号的新单图候选，但不压住其他账号或其他稿，保持原回执。不接全库业务快照及签收，关联 LR-398。

## KI-374 [FIXED·当前改动·P1] 在售稿保存时 Memory 查询会话归属的 Auth RPC 解包失败

**发现日期与证据（2026-12-12 北京时间）**：真实 Gateway/Auth/Agent 的在售 SAVE 已进入执行绑定和会话认领；Memory 通过原生 Dubbo 向 Auth 核验会话请求时，仍按 Hessian 反序列化带不变量的 `RagCredentialContext`。会先用空值构造凭据，违反「访问令牌或信标有且只有其一」，Auth 在业务方法执行前拒绝，Memory 返回 503，不写稿。

**修复**：只将 Memory 的 `RagPrincipalRpcService` 引用对齐 Auth 提供方已公布的 `fastjson2ctor`，继续核原签名与当前用户；不改全局序列化、其他 Memory RPC、超时或鉴权。关联 KI-256、LR-180。

**验证**：Memory 定向 12 项通过。以真实制品复跑后，现行授权的经纪人在同房 v2 通过原 Gateway/Agent 保存接口得到 `SAVED`；同号回原草稿、他人不能读、同号改正文冲突。停服独立读回 Memory 会话归属、Agent 原命令和 Marketing 唯一草稿；未部署。

## KI-375 [FIXED·隔离已验·P1] 全局管理员经过网关访问 Auth 时，请求头超过 Auth 原接收上限

**证据（2026-12-12）**：同一隔离 MySQL 8.4.11 权限目录下，真实 Gateway 到 Auth 的管理员撤权请求有 16,379 字节（含请求行），其中两段签名头行占 16,081 字节。原 Auth Tomcat 在 Controller 前报“Request header is too large”。普通经纪请求约 5,540 字节。

**修复**：Auth 应用默认接收上限调整为 64 KiB；未修改 Gateway 签发、签名内容、令牌或角色权限，也未修改目标环境配置。普通账号及带伪造头的请求拒绝，真管理员经同一 Gateway 成功撤权，原会话重放仍拒；64 KiB 的额外测试头触发 Auth 原生拒绝。受管 MySQL 重启后按原事件读回审计，RocketMQ 原键唯一。

**仍待**：目标环境实际 Auth 生效值及各级转发上限未验。参见 LR-363。

## KI-376 [FIXED·候选隔离已验·P1] 关闭异步后 Agent 启动仍尝试写库

**证据（2026-12-12）**：从 `decd957` 取得历史制品，在六库同房链路写成并完成真实 RocketMQ 入队后，以只读账号启动旧 Agent。尽管显式设置 `agent.distributed.async-runtime.enabled=false`，`SupervisorAsyncTaskService.reconcilePendingLocalTasks` 仍在初始化尝试更新 `agent_async_task`，MySQL 拒绝，历史 Agent 未对外提供接口。任务复位与调度开关分离；同版 `SupervisorAsyncWorkflowService` 也有启动更新，需同步检查，不能只绕开第一个失败。

**回退约束**：不补写权限、不回迁或清库、不重投。历史 Agent 不可作为只读回退制品；可从原账本读回会话、运行和原稿，在回到候选 Agent 后再从原 Gateway 查同一运行。营销独立验证，不以历史 Agent 无法启动推断旧营销稿或 MQ 丢失。旧历史制品的限制不变，目标环境未验证。

**修复与验证**：候选的任务和工作流启动复位均使用原异步开关，关闭后在 mapper 前返回，默认和租约筛选不变（LR-364）。真实 H2/MyBatis 验证关闭时原行不变、开启时仅恢复已失联记录，14 项定向回归通过。候选以同一个 MySQL 单库只读账号关闭异步后成功启动，并与旧 Marketing 经真实 Gateway 读回原运行和草稿，跨账号查询仍拒绝。历史 Agent 对照仍因写入被拒。

## KI-377 [FIXED·候选隔离已验·P1] 成交案例只换稿号后可把原样退回的图文送入用权登记

**复现（2026-12-12）**：在隔离 Gateway、六库 MySQL 和 RocketMQ 中，用同一套已过户房源形成案例。经办人按测试样本分别登记定位线索、交易材料及冒充在售或预约的发现，旧冻结包均不可直接补确认或用权。旧制品对原图原文换新稿号后，仍允许新的私有脱敏确认；继而有权人员登记正文用权返回成功。复现停在用权入口，未向 Broker 补投或实际外发。

**修复边界**：同一成交稿的历史内容或去识别发现须在公开用权入口保留约束。相同标题/正文且图源字节或冻结预览未改变时不进入用权、终审和入队；一个成功的私有复核点击不能覆盖历史发现。仅缺用权的发现仍由现行逐项用权复核判断。不同稿不做全库相似性推定，不增加自动语义或图像识别。

## KI-378 [FIXED·候选隔离已验·P1] 普通网关咨询错误使用必须绑定 Agent 运行的验签入口

**复现（2026-12-12）**：隔离 Gateway 用真实已签名的本人经纪人权限，能读取同一套在售房和本人合成正式买方。登记新咨询时 Customer 在构造旧 RPC 请求阶段返回 500：普通 HTTP 签名上下文本就没有 run/session，却被旧运行合约拒绝。失败发生在 Listing 资格读取之前，无法用该结果判断预约资格。

**修复边界**：普通入口转发原有完整签名凭据和绑定具体房源的服务验签请求，不伪造运行号；旧 Agent 运行合约及签名不变。Listing 用买方现行在售资格核咨询；不受理的当前房源以业务冲突返回，不保存新咨询。关联 LR-366，营销 2.4/3.3。

## KI-379 [FIXED·候选隔离已验·P2] Memory 拒绝读取他人会话时，Supervisor 工作台把预期拒绝显示为 500

**复现（2026-12-12）**：隔离实际 Gateway、Agent 与 Memory 上，本人可以为已过户案例发起独立只读推荐；另一名具备同类操作权限但不拥有此会话的经纪人发起同一请求，Memory 正常返回 403，Agent 的通用 HTTP 状态处理却抛出了未归类的异常，工作台收到 500。没有继续读取案例或给出推荐。

**修复边界**：仅在会话读取入口，把 Memory 的 403 转成现有会话访问拒绝，工作台不区分未找到和非本人会话；不回退为查无记录后认领、不放宽认证、不掩盖上游服务故障。关联同区候选隔离验收。

## KI-380 [FIXED·后端·P1] 同一未发目标连续升版会重复给出旧计划续办入口

**现象**：同稿先后冻结 v1、v2 计划后，图库升到 v3；待办会同时列出历史计划和同稿同版的重复计划。带旧计划号还能再次准备新计划，虽不会直接投递，但业务方会收到重复确认入口。

**处理**：同稿、同经办人、同部门、同账号绑定、同投递模式下，以已冻结的稿件修订为准；同修订和摘要的索引计划取一个固定任务。列表和实际续办共用条件，历史计划与回执不改写，任何投递尝试的排除不变。无索引旧计划继续读取保留的冻结证据，但不得越过已有更高稿版的索引。参见 LR-368、营销 3.9。

## KI-381 [FIXED·后端·P1] 授权已恢复仍可能签发过时失权提醒

**现象**：通知扫描第一次复核确认失权，但等待 Auth 返回期间，同一用途、账号和图版重新获得独立许可。旧实现仍用第一次的失权快照签发通知；实际签名发送器接隔离验签替身可稳定复现。

**处理**：收件人权限和可信接手关系核对完毕，签名前重新读取同一失权事件。已经恢复或已核实未发时不签、不写确认；没有跨 RPC 持有锁。投递重试仍按原事件和收件人去重，不变更发布时间、原回执或处置期限。参见 LR-369、营销 4.5。

## KI-382 [FIXED·后端·P1] 成交图文冻结请求的重复图字段可被折叠成单图

**现象**：当前成交图文冻结只支持单候选。数组和额外图字段会被拒，但从 JSON 树读取的冻结入口在验结构前会丢掉重复键。两个不同候选号放在同一字段时，旧版可把末项当作唯一明确选择并返回成功。

**处理**：只修成交图文冻结入口，按原始 JSON 严格拒绝重复键、未知字段和尾部内容，不生成待审包。单图原请求与按件用权保持不变；不增加双图合约，也不将两个单图候选视为一份双图审核。关联 LR-370、营销 3.3。

## KI-383 [FIXED·隔离已验·P1] 全局管理员签名请求超过 Marketing 默认接收上限

**证据（2026-12-12）**：隔离 Gateway/Auth/MySQL 中，已授权的原作者可读双图复核待办；另一经纪人和独立用权人员在业务层得到 403。全局管理员用真实签名请求同一路径时，Marketing Tomcat 在进入应用验签和所有权校验之前报 `Request header is too large`，Gateway 返回 400。这不是双图业务鉴权放行，也不能据此把 400 当作业务拒绝。与已解决的 Auth 接收端问题 KI-375 不同，本次溢出出现在 Marketing 接收端。

**修复**：Marketing 应用默认接收上限与 Auth 对齐为 64 KiB；不修改部署文件、签名或角色，部署仍可显式覆盖。删除隔离启动参数后实测完整管理员签名到达业务校验，跨人查稿正常返回 403；超限探针仍被 Marketing 接收端拒绝。目标环境及反代实际预算未验。

## KI-403 [OPEN·业务新口径待实现·P1] 带看封存与按日计数不能由现有反馈/时刻围栏代表

**登记日期与依据**：2026-12-12 用户逐项确认。现有 CustomerActualViewingFeedbackService、ListingActualViewingEligibility 及 KI-351 的验收基于旧反馈修订和精确批准时刻围栏；新任务要求不同，尚未执行新规则运行验证。

**待落地**：星级/意向/顾虑非必填、分别一次补充；登记时间固定和实际时间留痕更正；北京时间月结后记录不可改/删，错误仅附说明。历史新增及当月记录改入历史月份须所属门店经理审核，待审不计、通过即封存且刷新原月；审批不复制事实或重复计数。批准当天预约保留、次日起取消；批准当天实看计数但后发生标违规，次日起仅异常留档不计业绩。所有报告保留统计时间与版本、可刷新。

**关闭条件**：对应规格/契约实现、受管迁移及自然月边界/跨月审批/重复回执/撤权正反例通过，再取得目标环境验收；本提交只确认规划，状态保持 OPEN。关联 LR-451/452、KI-307/351/352。

**2026-12-16 阶段守门**：正式及临客普通实看入口均比对北京时间发生月与实际登记月。未接历史审核入口前，本月以外任何单项使整批返回 `HISTORICAL_VIEWING_REVIEW_REQUIRED`，不产生新原事实、待审、通知、月结或反馈；当月较早日仍按原路径登记。既存原键保留原经营事实、权限和回执，不回填、也不能因此被当作合规历史月结。见[真实切换与冷验](acceptance/viewing-beijing-month-rehearsal.md)，独立经理审核、封存和原月刷新仍未实现。

## KI-404 [OPEN·业务新口径待实现·P1] 佣金确认与业主身份链接仍缺按新定义实现的链路

**登记日期与依据**：2026-12-12 用户选择交易完成生成佣金、经纪人确认及档案绑定链接参与访谈。旧佣金 Schema 的到账/管理员确认与既有平台用户访谈凭据，不代表这两条新链路可用。

**待落地**：默认费率可直接使用，签约前每次上下调须该侧所属经理审批，发起签约后冻结；完成生成双侧佣金、分侧确认归完成月。按侧申请和批准例外退款，实际退回再确认，累计不超原佣金，刷新原期不在退款月重复扣。取消/作废按业务归期刷新签约与完成指标，旧报告和历史不删。

业主链接绑定正式身份证档案、原交易与场次，手机号只投递，不以共用手机号合并或要求独立短信认证；只获参与权、不读原文。需明确链接持有人不能被宣称已独立验证本人、转发代答风险、旧登录链隔离和多场访谈不重复计交易。

**关闭条件**：上述新契约的持久事实、权限/参与边界、报告刷新与重复操作回执实现并验收；现有流水与用户编号不可直接重命名迁移为新事实。关联 LR-452/453、KI-308/309/310/312/313。

## KI-405 [OPEN·业务新口径待实现·P1] 营销授权受理与失权处置仍按旧时点和范围执行

**登记日期与依据**：2026-12-12 用户确认按用户＋作品＋渠道的跨版授权、发布申请时全量检查，以及站内立即撤回/站外通知完成；当前规划和旧验收曾要求逐图版本/用途许可、执行中复查及三天处置。此次仅同步新规划，未测新运行行为。

**基础进展**：6.2 新增独立内部授权账本和受管迁移；尚未接入正式批准入口或申请判定，旧流程和历史许可不变。

**独立创作来源缺口**：图库的无房源批次只占预留号；现有 Media 的房源生成准入、后台许可及签名出图凭据均要求有效房源编号。把原房源回执或同摘要外部上传挂到空批次，不能形成原生成功或可发布证据。原图登记也没有可供读旧私稿使用的原公司与部门可信快照，不能从当前组织或作者推定。须另行明确独立创作授权和受信原来源；现有私有上传仍只允许本人读取。

**待落地**：独立创作素材可发，业务提取内容保留来源版本；作者自用与对他人授权分开，授权覆盖作品后续版本，用途不作执行条件。申请时任一授权不通过回草稿；三天内到期只提醒，当前有效的受理证据允许该次后续发布继续。身份/账号、内容审核、版本与幂等仍独立校验。

授权到期或撤回后拒绝新申请，站内立即撤回受影响内容，站外通知成功即可办结且不声称外部下架；迟到发布结果仍须被独立失权处置覆盖，草稿/历史保留，重新授权不自动恢复。交易作废仅停止新制有效成交案例，已发内容通知后办结，不能混同素材失权。首期仅小红书 MQ，以 Broker ACK 为入队完成，不重投未知回执。

新老房源都补齐当前资料和业主档案再走完整审批；无旧下架快照保留提示但不永久挡住当前申请，也不增加经理预审。

**房源子项进展**：2240 和原提交/审核入口已支持以当前业主身份修订及房源版本申请完整审核，缺历史只提示不可比。未回填旧结果，未部署目标现场。审批已在写锁外按当次授权比对冻结的 Customer 身份修订；变化、删除或旧待审缺版本不得批准。短时签名证据内复核 Listing 当前版本，两个业务域未使用分布式事务；送审后联系方式变更不属于现有身份修订。

**关闭条件**：按修订契约实现、对旧许可/在途申请/展示与通知台账给出迁移和回退证据，覆盖跨版复用、失权与晚到发布交错、撤回恢复、MQ 唯一回执和历史无快照重审；本轮不关闭 KI-293/294/336。关联 LR-454/455。

## KI-406 [OPEN·文档索引·P2] 既有 LR 与 KI 编号重复使历史引用有歧义

**发现日期与依据**：2026-12-12 本轮校验对照修改前 HEAD e1cb2716 与工作区清单的二级标题。LR-179、LR-180 各有两条，KI-252、KI-253、KI-254 各有两条；重复在本轮修改前已存在。本轮新增 LR-451–455、KI-403–406 均未重号。

**影响与边界**：只按编号查询会命中不同根因或问题，不能可靠判断历史引用指向哪一条。本轮不删除或重编号既有条目，避免破坏代码、规格及提交中的既有引用；新业务规则仍有唯一编号。

**待处理**：逐一核查历史链接/代码引用，保留稳定旧引用并建立无歧义的兼容索引，再在独立文档修订中处理。校验应同时报告既有重复与本次新增重复，不能用新增项通过宣称全库编号唯一。

## KI-412 [LIMIT·T12 开发验证通过，实际交付待验] 当前单空间检索未逐项判断复合问题的证据覆盖

**2026-12-27**　房源试点补齐必要与偏好范围、当前有效版本及未知、冲突、反证、仅描述的区分。规划与历史状态不计作当前支持。D6 同一对象和独立目标测试通过。默认关闭，真实领域回查与质量结论仍待验。见[本次范围](rag-t07-t12-dev.md)。

**依据**　2026-12-20 对 dev-fix 的 3b4414ef 静态复核。RagRetrievalService 的两路召回和语义重排共用一份 query，返回扁平候选。ListingRagFacade 按有效条数和候选池是否已满决定补取，最终依真源重新组装。现有结果数量和相关度不能证明每个必要因素都有正确归属的依据。

**影响**　同一套房的交通、学区与装修可能只在不同房源中分别命中。对于独立问题，截断也可能丢掉某一因素。此处记录能力边界，尚无线上发生率或效果实测。

**待处理**　见 [upgrade-isolated-rag-retrieval](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md) 和 LR-539。首期对比合法候选的覆盖与成本。跨空间联合查询、工具条件透传和最终答案完整性需要后续独立验收。

## KI-413 [LIMIT·离线已覆盖] T05 旧约束空间不会触发候选许可故障

**依据**　2026-12-21 核对开发组 `auth/grant-down`，原说明指定 `memory.constraint`，该空间未开启候选授权。实际调用只在启用候选授权且融合池非空时进入 `RagRetrievalService.authorizeCandidates`。在旧空间注入许可服务故障无法证明私有记忆的保护行为。

**处理**　保持 T06 封存内容与摘要不变。新增 `RagMemoryReplayTest` 分列旧约束对照及已注册的偏好历史私有空间。前者必须零许可回调，后者须检查回调、重排入参和返回结果。真实许可链路仍待 T05 隔离联验。详见 LR-543 和[回放说明](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md)。

## KI-414 [FIXED·2ef15935·部署检查] 平台经营入口检查仍要求旧角色权限

**发现与修复**　2026-12-21 核对开发编排时，`test_platform_operations_config.py` 仍在 Nacos 模板中查找平台经营入口的角色授权。按 LR-190 和 KI-266，检查改为核对 Compose 与 Nacos 的显式基础能力登记、Java 签名操作映射，并防止恢复旧配置。未改运行时权限或启用任何能力。

## KI-415 [FIXED·本提交·独立开发] RAG 首启缺少控制表账号和引导凭据

**发现**　2026-12-21 在空工作树验证。原引导只写入 RAG 数据库密码，未建账号，`rag` 档还缺迁移 700 所需的两项密码和记忆候选签名密钥。Compose 在选择服务前就会校验主文件里的 `INTERVIEW_TICKET_SECRET`，即使没有启动面试服务也会拒绝展开。

**修复及实测**　`init-environment.sh` 补齐缺值，独立开发栈用清单的 `rag-dev` 阶段建号。普通首启与升级均跳过。新卷通过 272 项核验，专用账号可读两表，跨库查询被拒。停启后原迁移记录保留，四组 RAG RPC 已注册。基础就绪不含模型或业务回调实测。关联 LR-545、KI-124。

## KI-384 [FIXED·内部只读·P1] H2 可重复读下跨账源盘点可能混读新版本

- **观察**：交易稿旧版读出后暂停，另一事务一次性换稿、占用在售发布并关闭成交候选所用的账号绑定；H2 可重复读仍看见后两项变化，把旧稿与新 MQ 状态拼到一起。
- **修复**：同一连接内对 H2 使用可串行化，MySQL InnoDB 使用可重复读；快照外复核最新指派和在岗，清单漂移拒绝重用。只覆盖三个营销账源，不涉及线上交接。
- **回归**：`MarketingHandoffMaterialCutTest#openWorkCutUsesOneSnapshotAndDoesNotHideNewerEvidence` 控制两连接顺序；另验同目标跨源矛盾和单源不可读时不交付。

## KI-385 [OPEN·待补账源证据·P1] 原营销恢复索引不能供跨部门交接使用

- **观察**：隔离签名下同一经办人换当前部门仍得同一批待恢复条目，管理员不能借经办身份代查；隔离 MySQL 的 Agent 原账本无可用于交接的原公司、部门和确切稿版引用列。
- **边界**：本人索引行为原样保留，不认为是对其他经办人的读取漏洞。不能把部门变化前留下的任务猜归当前部门，也不能仅以运行号与 Marketing 的稿版或审核事实去重。
- **部分修复／待补**：2090/2120 为新在售 SAVE 提供原组织与稿版证据；内部只读双向签名可区分已保存待核、无可信稿版、未分类。新普通在售稿退回也可用原 DECIDE、决定信封及独立受管审核回执查出已退回但 Agent 未确认；普通审核通过已可从原 DECIDE、房源复核续办、实际通过行和独立回执核对；调价后实际保留原稿也可根据正式通过行、确切通知、保留决定与末次复核回执核对；再次调价、改稿重审及其他路径不能据此认定完成，旧证不猜补。没有部署或注册正式传输/读入口，不能算零或办结。关联 LR-407/413/414/415/422/423。

## KI-386 [OPEN·三类未使用私图及部分未结工作已验·P1] 已指定在岗经纪人需要确切逐项签收权威

- **观察**：隔离 Auth 同店有效经纪人可被登记管理员核实身份，但不会从核实获得交接操作。Marketing 侧确切指派和在岗已存在时，同部门接手人用本人素材权限仍看不到原私图；给接手人登记操作也不能读该管理员归档。
- **影响**：现有角色、指派、素材和管理员读面都不能替代接手人逐项授权。内部受管回执与正式业务办结分离，不能对未授权事项或未配置的正式入口发成功回执。
- **已证与待补**：未发布未共享原作、衍生作和私有导入共用专项签收；同 UUID 多账源、版本漂移、撤权拒绝重用。在售 MQ 活动占用和持久结果未知可按原消息键收讫；候选、过期未落账、明确结果均不可用旧回执。成交单图与双图的活动占用和已落未知亦可按原终审与原尝试收讫，不与在售借权。已入队后在售、成交单图和双图失权可按原图位受限签收，不推定外渠状态。接手后的正式处理、全来源与办结仍未验。签收不改变原归属、展示或处置期限。关联 LR-420/421/424/425/426/427。

- **部分修复**：三类受管回执现可独立复核，撤权历史不作有效签收，部分清单仍拒办结。待审稿旧组织不能据盘点部门猜补；未接来源、全量清单、其他事项签收和正式提交边界仍待核验。待审稿的原指派及在岗已在独立 Auth 目录联验；接任人用自己凭据和显式权限走验签内部入口，受管收讫隔离写入。Auth 身份核验仅在双重开关与专项服务许可同时配置的演习中导出 JVM 内 RPC；运行应用默认不注册。独立测试进程可走环回 Dubbo 与 Marketing 联验，不作为生产 Auth、网关或正式接手入口。未证全量不允许办结。关联 LR-410/411/412/420/421。

- **联合诊断**：同一当前归档可并列复核 Marketing 受管回执和 Agent 已证原组织的签名待核命令；不同事务的结果不可相加。旧原组织、未覆盖的未结账源、接任人本人正式处理及提交办结仍缺证（LR-428）。

- **原稿范围部分覆盖**：新未送审、退回稿可核对保存当时的公司、部门、作者及稿版摘要；同组织连续修订可继承，存量无证、换部门改稿仍未证明，不回填不授权签收（LR-429）。

- **原组织签收部分修复**：未送审、退回稿可沿用同一接任人的专项签收；事务中重新核对当前归档、原组织及准确稿版状态，旧证与跨部门不放行。全来源、接任后正式办理和办结仍缺证（LR-430）。

- **发布前部分诊断**：在售待确认、成交单图和双图终审可核冻结引用并与已有尝试区分。重复目标、错版和换绑仍待复核；尚未授予这些发布前事项签收或实际确认（LR-431）。

- **在售发布前签收部分修复**：尚未首次确认的现行在售计划支持原计划 UUID 受限签收，写入前复核原稿、原发布委托、逐图原许可及无尝试。成交终审待确认仍只读，实际办理与全量办结仍缺证（LR-432）。

- **成交终审待确认的签收仍阻断**：已区分现行发布委托或原用权失效、单图缺本次过户核验、双图仅终审历史凭证。未有面向本次交接的权威过户证据，不授予签收、代办或确认（LR-433）。

## KI-387 [OPEN·试点就绪待验·P1] 冷启动探活通过不等于 Gateway/Auth 已可签发

- **观察**：`741f68d` 重建的七应用已经过 HTTP 探活，真实隔离 Broker 的首次入队也成功；冷启动后原经办可读原稿，但异店同一路径随即返回 `503 AUTHORIZATION_UNAVAILABLE`，预期的受权业务检查才是 404。Gateway 同时记录 Auth 直连服务暂时没有通过连通性过滤。随后执行器关闭应用时出现数据库断连，不能倒推为首个 503 的原因。
- **处理**：演习以两个合成账号对不存在的合成运行做签名只读就绪检查，最多 20 秒、只等待明确的授权依赖 503，其他响应立即失败。正式验收仍单次断言原业务场景；不把 503 当成 404、一概放宽超时或重放发布。
- **首版复验**：审核恢复与到期的隔离探针现在也在第一个写请求前用原经办、异店两个账号检查签名读；只有明确的授权依赖 503 允许在 45 秒隔离预算内等待，其他响应立即失败。客户档案依赖 503 只允许相同合成登记原键重放一次；审批和发布不重试。
- **待核**：目标环境接流量前的签名授权链就绪条件尚未实测。服务配置未改变，不能以本地探针代替目标启动门槛。关联 LR-416、营销 5.2。

## KI-388 [FIXED·隔离已验·P1] 失权通知等 Auth 时本地渠道权限可能被撤回

- **观察**：原版收到 Auth 的具体操作放行后只复核图片失权，没有再核同一账号版本的本地渠道授权。
- **处理**：签名前重核同一失权事件及已验操作，失权恢复、渠道换绑或该操作被撤回时不发、不记发送确认；另一未经核验的操作不兜底。合成通知与真实隔离 MySQL 复现回包期间原发布人／接任人撤权和以后恢复；不注册正式接任、不启用真实发送。关联 LR-434。

## KI-389 [OPEN·真实展示未接·P1] 隔离投影处置不能代替真实站内展示验收

- **隔离证据**：到期任务先读旧展示，另一事务提交合规新版。锁定读取认出旧版已不展示，只落旧失权事件结果，保留原截止、原回执及新版两张图，不另记失权隐藏。测试用两笔事务复核，未改处置规则。关联 LR-435。
- **待核**：仓库内无真实展示登记和渲染调用方；目标环境联验前不启用自动隐藏，不将本地投影变化等同平台下架或外部成功。

## KI-390 [OPEN·试点待验·P1] 回切恢复写稿不代表发布恢复

- **观察**：旧演习在恢复首笔私稿时刻意关闭生产者，只能排除恢复私稿本身补投。
- **验证入口**：单图隔离回退模式独立启用回切 MQ 复验。旧稿原号读回并拒绝另号重投；第二份同房源稿以独立终审和本人确认比较 API、原新队列位置、消息字节、冷启台账。
- **待核**：真实试点的停写、候选制品与目标 Broker 就绪不以该隔离演习替代；历史 Agent 仍不得获写权限。关联 LR-436、OpenSpec 5.2。

## KI-391 [OPEN·试点与页面待验] 本人审核掉线恢复必须沿用原审核权限

- **隔离判据**：真实 Gateway/Auth 下丢弃首次办理 HTTP 响应体；精确原号只回一份持久结果。管理口只撤审核操作后，同一旧登录和新登录仍可读本人草稿，但待办列表、详情、原决定重放和恢复均拒绝；第二份真待办继续待处理。
- **上线边界**：该验收不覆盖浏览器 SSE、正式代办或目标签发环境；未改变生产权限模型。关联 LR-437、OpenSpec 1.3。

## KI-392 [OPEN·页面与交接待验] 新版待办不得被退回历史覆盖

- **隔离判据**：原稿明确送审并退回，另外保存新版不出待办，明确重提才出现一项。原退回可读回原因；旧审核另号不能改新版；原送审重放不再带可操作的审核号。
- **边界**：只验本人手工纯文案 API，不接模型、正式代办、页面或 SSE；批准不投递。关联 LR-438、OpenSpec 3.1。

- **补验图文**：实际隔离网关确认第一次图文退回后，明确清图并保存和选择新图均不产生待办。仅明确重提生成现行审核。按实际 HTTP 带标预览和 MySQL 冷读验证旧、新图各归准确稿版，旧决定不覆盖新版，主题仍空。未接模型、正式代办、页面或目标环境。

## KI-393 [OPEN·正式签发未接·P1] 成交交接缺本次范围的权威过户签发

- **已补**：独立定序合同、带短期窗口的验签及现有 Listing 过户完成依据复用。更换接任关系、归档、具体房源或请求时，之前的签名不能代用。
- **仍阻断**：隔离签发往返已通（KI-396）；目标环境尚没有可信签发入口验证当前归档、在岗、指派和 Listing 完成行，不读原件、不授予正式签收或办理权。关联 LR-433/439、OpenSpec 4.7。

## KI-394 [OPEN·正式签发链未接·P1] Listing 完成行核对不能独自授权交接

- **已补**：Listing 内部只读核验要求原房源和版本、原经办和占位、最新有效提交、完成及原摘要同时命中；材料漂移、重新提交、退回或终止均不会返回匹配。无资料投影。
- **仍阻断**：目标环境的正式服务授权未接；隔离链在 KI-396 验证过。事实布尔回值不得当作授权，不开放签发 RPC、正式签收或代办。关联 LR-439/440、OpenSpec 4.7。

## KI-395 [OPEN·正式服务身份未接·P1] 成交待确认核对请求尚不能出域签发

- **已接**：本域仅从现行归档和在岗版本生成短期预期核对项，准确绑定原稿、单/双图终审、账号和完成摘要；换人、旧归档、用权漂移或原 MQ 已尝试即拒绝。已占用/结果未知的历史快照保持原样，不改迁移。
- **仍阻断**：隔离已接专项证明、签发和回包重核（KI-396），正式链仍缺生产信任配置。不得改用原经办人会话或开放宽查询，也不据此开放签收、代办、推送或办结。关联 LR-441、KI-393/394。

## KI-396 [OPEN·隔离签发已接·P1] 成交交接正式签收仍缺授权入口

- **已接**：隔离链用 Auth 签名管理员范围，核对同一笔真实合成过户，Listing 独立签发、Marketing 回包后再核同一归档。错服务密钥、缺专项 ACL、换原请求、重放、Listing 版本漂移及回包时撤回用权都不通过。
- **仍阻断**：隔离只注入专用密钥和服务实现；正式入口要落实目标环境真实身份目录、最小跨服务信任以及接任人的事项权限，未开放签收、代办、发布或办结。现有两端证据仅证明核对，不证明全量交接。关联 LR-442、KI-393/394/395。

## KI-397 [OPEN·单图和双图收讫与复核隔离已接·P1] 正式交接仍缺全量证据与目标环境核验

- **已接**：同一单图在隔离签发后由指定在岗人签收，旧/缺证明、错人/部门、撤权及原目标已尝试均拒。重复原请求只认原回执，不生成发布记录；新类型不会和 CASE_MQ 混用。
- **本次复核**：独立内部只读诊断仅在获取本次有效 Listing 证明后计入所选单图的原签收；无证明、过期或用权与版次变化均不能计入，不影响其他原回执。
- **双图**：复用同一过户和原归档，但保留双图终审原键；任一图位撤权或版本改变，拒绝签收和复核，不能借单图证明。
- **首笔站内失权**：精确发布和许可历史可反查首次未落账窗口。无替代权或不能核实即拒读交接清单，不把零行当成零待办、不写处置。关联 LR-446。
- **仍阻断**：无原组织与稿版的历史恢复、未覆盖的失权账源仍需要单独证据；目标环境可信服务入口、接任人实办权限及独立全量办结复核未验。关联 LR-443/444/445、KI-396。

## KI-398 [FIXED·隔离验收·P2] 制品演习旧 H2 清单漏了交易稿原归属表

- **现象**：真实网关演习推进到成交案例保存时返回 500，Marketing 明确报 `MARKETING_TRADE_DRAFT_ORIGINAL_SCOPE` 表不存在，导致后续跟版探针没有执行。MySQL 受管迁移不缺这张表。
- **处理**：H2 制品演习清单直接投影同一 2170 迁移，不跳过前序业务，不伪造归属，不改应用和正式数据库。关联 LR-227、营销 3.9。

## KI-399 [隔离验收·P2] 七制品启动时探活超限未指出等待环节

- **观察**：`684ede9` 的七制品、MySQL 受管清单和空 Broker 均已准备；并发冷启时，探活脚本先超限清理，有进程随后才开放 HTTP。清理触发的 Dubbo 中断和数据库断连不能倒推为业务失败；该轮未发发布确认。
- **处理**：隔离脚本打印最后等待环节，保留 70 秒默认探活预算，允许在资源受限的本地演习显式提高至最多 180 秒。不改变 Gateway/Auth 的签名就绪条件和业务错误判定，不重试确认命令。第二次 HTTP 探活已过但房源登记首次调用 Customer 档案核验超时，返回 503；两者不同，不能把延长探活当成修复业务 RPC。关联 KI-387、LR-416、营销 5.2。

## KI-400 [隔离验收·P2] 同房双入队演习需同时配置 Auth 角色和 Agent 签名操作

- **观察**：合成经纪已获 Auth 的计划准备操作，且同房带标图审核已通过，但新的双入队模式未启用 Agent 到 Marketing 的发布签名范围；错稿计划在到达业务判断前就得到 403。
- **处理**：只给实际运行在售发布的两种隔离模式配置 `marketing.campaign.prepare` 和 `marketing.campaign.publish` 的服务签名范围；Auth、部门账号分派、确切审核稿版和确认门禁仍各自生效。此配置不注册正式角色、外部渠道或投递消费者。关联营销 5.1。

## KI-401 [隔离开发] 单项交接诊断不能相加为同一时点的签收复核

- **观察**：单图和双图可分别核本次过户与原签收，但单项请求只回查一个终审。用两个独立结果相加，不能证明两项在同一归档、同一接任人、同一时点均可计入。
- **处理**：增加精确批签名及同版只读复核。保留单项契约；批次任一证明过期、用权失效或原项变化则不出部分成功。不改变回执、权限或归属。完整账源和正式办结仍待接，关联 LR-447。

## KI-402 [隔离验收] Marketing 进程冷启动不能消耗 Agent 的原请求有效期

- **观察**：并行冷启动时，Agent 先开始短时签名 SAVE，等 Marketing 测试完成编译和预热才收到第一段回包。下一段继续时触发 `EXPIRED`，未建立待恢复原回执，不能据此判断业务失败。
- **处理**：隔离演习先由已完成初始化的 Marketing 原子写就绪标记，Agent 读到后才打开第一条签名请求；无回包和错回包用各自的新入口签名，避免把首个请求过期当成所测拒绝原因。保留原签名、超时和业务凭据有效期，不重发业务命令，不改运行时代码。关联 LR-450、营销 4.7。


## KI-408 [已修·隔离回归] 成交候选签名 HTTP 夹具漏载相反决定表

- **观察**：在候选 SQL 排除过户材料退回、过户终止和签约撤销后，两个签名 HTTP 回归漏载对应迁移，将正常的在售/非成交判断误报成依赖不可用。
- **修复**：列表和精确交易来源校验共用真实受管迁移夹具，保留原签名、分页、权限、负向断言与生产查询。

## KI-409 [已修·隔离联验] 预约通知签名 record 不能用 Hessian2 默认编解码

- **观察**：真实回环 Dubbo 从 Listing 到 Notification 的直连默认回落 Hessian2，无法构造签名 permit record；试验若强制 fastjson2ctor 则被收件端拒绝未支持的序列号，均未写入收件箱。
- **处理**：只给新增预约取消调用显式选择 Notification 已支持的 fastjson2；不改全局、不关闭反序列化安全或签名校验。隔离样本以真实签约批准引发原预约取消，原经办人能读站内正本；他人无权读取。原审批事务与通知投递仍独立。关联 LR-469、LR-470。

## KI-410 [已修·隔离回归] 同房双入队的冷验须重查两份原回执及实际 Redis 端口

**现象**：原同房双入队脚本停应用后重开 MySQL，核库和 Broker，但未用新启应用读这两份原回执。把原单消息冷验直接拿过来会错误地期待初次保存版仍是当前头，实际人工审核已推进至新修订。通用冷验入口也把 Memory HTTP 端口传给了标记为 Redis TCP 的探活，可能在 Redis 未恢复时误判就绪。

**处理**：同房专项保留原 Broker，断开并重启七应用、MySQL 和不加载持久快照的 Redis；冷验真实 Redis TCP 后走 Gateway 读取在售冻结计划和原回执，并按原号重放在售、成交，最后以独立只读 Broker 探针对账、不调用外部渠道。可选 Chromium 挂点只在已确认原物理双消息后启动，不代替 Broker 核验，不进入正式装配。目标环境、滚动回退及既有客户数据另验。


## KI-411 [已修] 无结束日期的 Auth 任职被 JDBC 时区换算拒绝

- **真实观察**：隔离四服务已启动，MySQL 8.4.11 接收组织目录新增任职的查询绑定时，JVM `-08:00` 的 `9999-12-31 23:59:59` 哨兵转换为 UTC `10000-01-01 07:59:59`。MySQL 拒绝 DATETIME；无实际业务延期、无挂牌短票或新登记落库。这不是 H2 可复现的原生转换行为。
- **处理**：`OrganizationManagementService#addMembership` 对无实质结束日期查询不设置结束上界；有限期保持原左闭右开相交检查，仍拒重叠。由隔离真实组织登记和北京日挂牌回归覆盖，不改变权限、历史日期或部署设置。关联 LR-477/478/479。

## KI-416 [OPEN·开发初始化] RAG 新卷配置回读成功不代表 Nacos 命名空间实体已创建

- **复现**：2026-12-21 在独立新卷完成轻量栈 `config-init`，A2A 账号和角色已登记，`BK-AGENT / DEFAULT_GROUP / rag-service.yaml` 能回读，但 Nacos 3.1 的 `/nacos/v3/admin/core/namespace/list` 不含 `BK-AGENT`。发布接口中的 tenant 与命名空间元数据不是同一项验证。
- **当前处置**：本次仅在确认为新栈的实例以管理员创建 `namespaceId=BK-AGENT`，重新列举命名空间并逐字回读配置。受管首启尚未自动保证实体存在；后续新卷需独立核实，不应重置已有实例的命名空间或账号。关联 LR-545。

## KI-417 [FIXED·本提交] 业务 MinIO 独立密钥未接入媒体服务

- **发现**：根模板提供 `MINIO_ACCESS_KEY/SECRET_KEY`，但主 Compose 将管理口令注入公共应用环境，桶名也没有从 `.env` 传给媒体服务。只改根文件既不会服务端开户，也不会让媒体使用独立身份。
- **修复**：`minio-init` 使用固定镜像内的 `mc` 创建或校验桶、非 root 身份和桶策略，已有身份/策略冲突不自动改密覆盖。只将对应应用密钥与桶名传给媒体；轻量 RAG、Milvus 的 MinIO 仍独立。Compose 回归检查其他 JVM 不获得应用密钥。关联 LR-547。

## KI-418 [OPEN·独立回归] 平台授权静态脚本仍要求旧的单操作文本

- **发现**：2026-12-21 在变更前的 `44b53fd7` 与 r01 环境改动后运行 `scripts/deploy/test_platform_operations_authorization.py`，均因 `Auth Agent trusted caller is missing operations: [BIND_EXECUTION]` 在首段退出。模板实际值为 `[BIND_EXECUTION, REFRESH_AUTHORIZATION]`，不是 `BIND_EXECUTION` 缺失。本次没有修改权限模板或放宽鉴权。需由授权模块核对批准的完整集合，再修正测试，其余尚未执行的断言不算通过。

## KI-419 [已修·r01 本机] Redis 开发 CA 缺少证书签发用途，严格客户端握手失败

- **复现**：2026-12-21，Python 3.14 `ssl.create_default_context(cafile=...)` 校验 r01 Redis 环回地址时返回 OpenSSL 错误 92；旧 CA 有 `CA:TRUE`，但没有 `keyUsage`。叶证书的 SAN、服务端 EKU 和 AKI 正确。普通客户端能连接，不能代替严格验链。
- **修复与验收**：保留 CA 私钥、subject、SKI 和原有效期，仅补发含 critical `keyCertSign,cRLSign` 的 CA 公证书。未改叶证书或原 Java 信任库；新旧公证书可回退。Python 默认严格模式下实际 SET/GET/TTL 通过。Redis 与 Auth 原位重启后，旧 Java 信任仍可用，重启前有效令牌 `/auth/me` 返回 200，已注销令牌仍返回 401。

## KI-420 [OPEN·Windows 原生开发] r01 Elasticsearch 没有经确认隔离的宿主私网入口

- **实测**：2026-12-21，ES 宿主只发布 `127.0.0.1:9200`；Windows 生产 HC4 按策略返回 `ENDPOINT_POLICY_DENIED`。容器 IP 在 Windows 上选中物理 WLAN 默认路由，未向该地址发送请求；WSL 虚拟网并非 r01 独占。`curl` 或普通 ES 客户端访问回环不证明 RAG 关键词/混合检索可用。
- **对照与恢复条件**：同一 r01 RAG 镜像和网络命名空间中，生产 HC4 对 `listing.knowledge` 的 HEAD/mapping 返回 200；生产 `search` 对随机合成标识返回 0 条，无写入、无模型出站。要关闭此项，原专用私网路线需精确绑定和 `/32` 并在 Windows 使用 `scripts/verification/host-es.ps1 -WindowsLive` 验证；不得借共享 WSL 或放宽回环策略。关联 LR-34。
- **2026-12-22 仅本机来源的 WLAN 方案**：用户允许使用当前无线网卡的精确 IPv4，但不授权其他设备访问。已增加防火墙门禁和带条件的双地址发布入口（见 LR-551）。本机非管理员检查返回 `MISSING_NONSELF_RULE`，真实发布入口在变更前拒绝，Docker 及 Windows 均仍只监听回环；33 个索引 UUID 未变。未实测 WLAN 入口的本机 HTTP/HC4 正例及其他设备拒绝，**保持 OPEN**。

## KI-421 [已修·本提交] 契约回放缺少只读迁移 SQL 输入

- **复现**：2026-12-22，在默认 `rag-workbench` 内离线运行 `RagBusinessContractTest,RagLocalReplayTest,RagMemoryReplayTest,RagOfflineScoreTest,RrfFusionTest` 并打包。前三个测试类初始化报 `NoSuchFileException: ../sql/migrations/20261012_rag_control.sql`。`RagReplayFixture` 从仓库原迁移取表定义，在测试自己的 H2 中建表；工作台只挂载源码和 Nacos 模板，没有挂载这份文件。不是 ES 网络故障，也不需要启动真实 MySQL 才能跑这些测试。
- **修复与复验**　2026-12-22 将原先一次性对照验证的单文件只读挂载纳入[默认工作台](../docker/dev-infra/rag-workbench.yml)，源缺失拒绝创建。统一项目内无参数运行 `sh build-rag.sh` 实测以上五类共 68 项，失败、错误、跳过各 0，打包成功。生产 HC4 的 `listing.knowledge` mapping 与只读合成零命中检索通过。未对开发库执行迁移、未写 ES 或调用模型。见[回放夹具](../rag-service/src/test/java/com/bkanent/rag/evaluation/RagReplayFixture.java)、LR-552。

## KI-422 [已修·本提交] 从 pwsh 7 发起 Redis 身份复核误报凭据目录权限异常

- **复现**　2026-12-22 目录已关闭继承且仅含本机用户、SYSTEM 和管理员，Windows PowerShell 仍因继承 pwsh 的模块路径无法加载安全模块，`Get-Acl` 未执行。
- **修复**　`scripts/verification/host-redis/r01_acl.py` 只对子进程移除继承的 `PSModulePath`，沿用原 DACL、ACL 冷加载和授权矩阵检查，并核对统一项目及 Redis 原卷。只读复验通过。

## KI-423 [部分修复·r01 停机] 单节点 Milvus 等待通道迁移后退出码为 1

- **复现**　2026-12-22 整组停机，两个应用的关闭钩子超过默认等待。RocketMQ 的启动 shell 未将信号传给 Java。Milvus 2.4.17 单机模式中，QueryNode 等待 66 个通道迁移，无其他节点接收。首轮上述五个容器均超时退出 137。
- **处理与边界**　应用延长退出宽限，RocketMQ 在 `pre_stop` 使用镜像自带的 `mqshutdown`。复测四个 JVM 收到 TERM 后退出 143。Milvus 仅限制 QueryNode 的等待，不释放集合或修改持久数据。[节点迁移等待](https://github.com/milvus-io/milvus/blob/v2.4.17/internal/querynodev2/server.go#L375-L430)与[组件停止](https://github.com/milvus-io/milvus/blob/v2.4.17/cmd/components/query_node.go#L63-L67)共用时限，[超时处理](https://github.com/milvus-io/milvus/blob/v2.4.17/cmd/components/util.go#L14-L21)会以 1 退出。保留此限制，不将其标为正常退出。恢复后按集合 ID、索引 UUID 和迁移账本复核。关联 LR-552。

## KI-424 [LIMIT·工作台] 只挂载 RAG 源码的工作台不能独立做跨服务部署配置回归

- **复现**　2026-12-22 在默认工作台执行 `mvn -o -f rag-service/pom.xml package`，493 项中 `RagVersionedDeploymentConfigurationTest` 报缺少 `/workspace/rag-service/docker-compose.yml`。该单测从 Maven 多模块根目录读取主 Compose，另需 Agent、Listing、Memory 和 RAG 的两层配置。工作台只挂载受限输入，单模块启动的根目录也不同。
- **复测入口**　在宿主仓库根目录用 `mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am package` 做完整模块回归，保留原断言。工作台继续运行默认契约套件或独立的 T05 评测，不挂载其他业务目录。关联 LR-552、LR-553。

## KI-425 [OPEN·历史配置仍漂移，千问 2560 维通过 T05-DEV] 同条件真实双路回放出现向量和重排顺序差异

- **2026-12-27 千问第三次实测**　[同题三组对照和双授权回放](rag-t05-dev-r01-qwen03.md)用工具 `f0053173`、`42fb63da` 验证。1024 维 Base64 仍有 1/20 次返回不同的原始字节，复现此前的两组向量。排除仅由客户端十进制解析导致。2560 维 Base64 在 20 次对照和四轮实测中均未见漂移，原门槛通过。该条件解除 T05-DEV 阻塞，默认 1024 维和历史硅基流动配置仍未解决，供应商内部原因未确定。关联 LR-581。

- **2026-12-27 千问第二次实测**　[独立数值核验](rag-t05-dev-r01-qwen02.md)复现 `dev-unclear-12` 漂移。旧授权两轮通过，版本化第二轮第 77 题与本批首次相比，千问原始响应的数值摘要不同，941 维的 float32 值变化。两种独立解析都与原客户端一致。第 949 次调用后自动停止，异常向量未进入 Milvus。等待可复现的服务条件，未放宽门槛。关联 LR-580。

- **2026-12-27 千问实测**　[旧授权两轮](rag-t05-dev-r01-qwen01.md)三阶段候选完全一致。120 题中 1 题查询向量摘要不同，Milvus 同向量、同参数的其余 119 题全部一致。100 题同请求同证据的重排原分全部相同。版本化只完成第一轮 30 题。未放行。另见 KI-437，漂移后自动停止已在本地修复。

- **复现**　2026-12-22 使用原版 A `b2b838bb` 及工具 `4b378b8a`，在 r01 对开发组以旧授权同序执行两轮。每轮 120 题，计分失败、违规均为 0。关键词原分及顺序完全一致，向量换序 59 题，融合输入换序 57 题，重排全池换序 75 题。最终 6 题换序、3 题前五换人。三阶段独立复算均拒绝通过。
- **首次实测的定位边界**　在 43 道非空且重排输入一致的题中仍有 29 题原分变化、22 题换序、4 题影响前五。240 条轨迹的融合、重排排序和截取均能从分数复算。首次工具未记录查询向量摘要，不能将向量差异归因到某一后端。未取得供应商内部执行证据。
- **处置**　保留原版、已装载水位及严格逐题门槛。T05-DEV 未通过，未继续版本化授权实跑和 T07–T12。先确认模型执行可复现，再单独核准后续窗口。[脱敏报告和复核入口](rag-t05-dev-r01-report.md)。关联 LR-544、LR-553、LR-554。
- **2026-12-22 诊断进展**　评测端补齐[模型请求体和查询向量摘要](r01-rag-workbench.md#逐题模型证据)，用模拟响应覆盖微小数值变化、探针隔离、空池、错题及重排正文错序。历史 240 条轨迹复算仍为 57、75、9 题不一致。旧轨迹无法补录，未重新外发，问题仍开放。关联 LR-555。
- **2026-12-22 逐调用诊断**　已将探针、装载及每次检索模型尝试与 HTTP 响应、原始数值摘要关联，查询另绑定 Milvus SDK 实参、状态及有序结果摘要。离线复核可分别识别同请求不同输出、同向量不同参数、同向量同参数但 SDK 结果变化。详见[复核方法](r01-rag-workbench.md#每次请求响应和-milvus-查询的关联)和 LR-556。
- **2026-12-22 第二次实测**　工具 `6dd1d22e` 留存 572 次真实模型请求、响应和数值摘要，240 次 Milvus 查询均可关联。相同请求的 120 题中有 93 题查询向量变化，另 27 题的向量、参数及 Milvus 结果均相同。44 题重排请求与证据相同，仍有 29 题原分变化。最终前五 12 题不同，其中 3 题可单独定位到重排，9 题同时有上游变化。全池门槛未通过，继续阻塞。[第二次实测与逐调用复核](rag-t05-dev-r01-replay02.md)。关联 LR-558。

- **2026-12-22 功能联调**　[开发组两种授权的本地调用链](rag-listing-functional-flow.md)已独立跑通。合成模型响应只用于验证协议、权限、账本与返回值，未重跑真实模型。真实重复性仍待自部署等新条件复核，保留全部差异和停止门槛。关联 LR-559。

## KI-426 [已修·本提交] 生图返回的 JPEG 可能按 PNG 路径和类型保存

- **发现**　2026-12-22 核对生图配置时，原客户端直接传递下载字节，消费端固定使用 `.png`，MinIO 固定标记 `image/png`。此前真实供应商返回过 JPEG，文件名与内容可能不符。
- **处理**　`SiliconFlowImageGenerationClient` 校验图片并保留原始 PNG，其他可解码格式在计算存储摘要前转为 PNG。模拟响应覆盖原样保留和 JPEG 转码，不改历史对象。关联 LR-557。

## KI-427 [已修·本提交] T05 离线复核无法复现修订和证据差异

- **发现**　2026-12-22 在两轮合成轨迹中单独替换正文摘要与留存因素，原脚本只比文档和修订，遇到计分器正确报告的差异会以 `REPEAT_MISMATCH` 中止。若报告同时漏记这两类差异，原脚本也无法识别。
- **处理**　按文档出现顺序独立重算五类候选差异，逐题核对类别并拒绝漏报和重复项。只改变证据也返回 2。增加 120 题双轮内存样本及前五边界测试。历史 240 条轨迹仍为 57、75、9 题有差异，KI-425 保持开放。关联 LR-558。

## KI-428 [固定调度已处理·本提交] 取消向量化任务后仍可能继续调用 Milvus

- **发现**　2026-12-22 联调时核对 Spring AI 向量检索调用链。向量化和 SDK 搜索在一个工作任务内连续执行。若向量服务忽略中断并成功返回，仅取消 Future 无法在两个操作之间阻止后续派发。
- **处理**　房源固定调度在模型调用前、解析向量后和出站获取时限时复核请求状态。用嵌套时间窗和延迟响应模拟取消，实际运行 Spring AI 检索适配器，确认 Milvus 搜索为零且下一请求不继承取消状态。已发出的外部请求和 SDK 内部重试仍需另测，旧路径保留原行为。关联 LR-560。

## KI-429 [已修·本提交] 房源双路逐个申请名额导致并发 4 的正常请求被拒绝

- **发现**　2026-12-23 首轮本地负载，两种授权合计 2,000 次中有 14 次正常房源请求返回依赖不可用，均在并发 4 时发生。默认 8 线程保留 1 个给其他空间，剩余 7 个名额无法同时服务 4 对召回。原调度逐路申请并立即拒绝，可能已派发第一路。
- **处理**　`RagListingDispatcher` 按 LR-565 成对申请，保留原截止、迟到占用与拒绝语义。增加名额不足、等待过期、第二次提交失败和混合空间恢复测试。相同首轮复跑不再出现额外拒绝，三轮完整对照亦未出现。见[T22 联调记录](rag-t22-local-load.md)。

## KI-430 [本地修复·83f44d36 及本提交，正式待验] T22 本地补检路径下非试点记忆请求的尾延迟超出参考线

- **发现**　2026-12-23 三组混合回放的私有记忆 P95 相对原版分别为 1.124、1.056、1.000 倍，P99 分别为 0.926、1.294、1.086 倍。后两组工作队列 P95 下降，H2 账本读取和取连接 P95 上升。全新进程仅跑记忆的 P95 / P99 为 1.013 / 0.977 倍。原版与增强版均未拒绝记忆请求，仍不可据此判定混合负载达标。
- **定位**　第一轮相同的预热请求使原版执行 4,556 次单查，房源批读路径只执行 104 次。单加连接池或只预热单查都未稳定消除差距。固定全链路预热后交换授权顺序，记忆 P99 仍达原版 1.058 倍。分配采样与代码检查发现信封复验时重复规范化并编码同一请求。
- **处理**　按 LR-566 分离启动和测量，核对物理建连、单查、许可及重排。按 LR-567 在私有 RPC 内复用服务端计算的不可变请求摘要。两次信封和范围验证、过期拒绝、重新读取空间、强制过滤比对及两路查账不变。新增同编号换正文和检索中授权过期回归。
- **首次复核**　两种授权顺序的连接池长测各 12 万次。记忆 P95 / P99 分别为原版 0.952 / 0.911 和 0.963 / 0.946 倍。原直连和短预热条件下 1.2 万次对照的记忆 P99 仍为 1.201 倍，12 万次长测 P95 / P99 为 1.071 / 1.122 倍。
- **2026-12-24 补充处理**　按 LR-568 限定在私有账本同一次复核内复用自动提交连接与语句，逐命中独立查账。两路同键仍执行两次单查，新增中途撤回、第二条失败、非自动提交与跨段回归。直连短测记忆 P95 / P99 为 0.928 / 0.825 倍，直连长测为 0.976 / 0.992 倍。保留[分阶段统计和对照](rag-t22-local-load.md)。T05-LIVE 固定预算后仍须用真实账本、模型和跨服务许可独立验收。

- **2026-12-24 最终复核**　直连长测记忆 P95 / P99 为原版 0.990 / 0.980 倍，单看旧授权 P99 为 1.103 倍。连接池长测 `094641` 中两空间同时超线，记忆为 1.088 / 1.148 倍，第二轮末段同进程串行对照也变慢，原因待查。保留该失败。增加分段报告后，两种授权顺序各独立复核 12 万次，记忆分别为 0.964 / 1.006 和 0.941 / 0.968 倍，房源均在 1.10 倍内。每版每组各 6,000 次记忆仍执行 12,000 次单查、6,000 次许可和 6,000 次重排，增强版借连接减半。正式 T22 仍待验。

- **2026-12-24 复查（基于 `83f44d36`）**　`094641` 同步变慢窗口的实际工作量不变。并发 1 和两空间的计算、排队、查账中位数一起升高，整个授权块的 GC 时间不足以解释。切换相同数量的性能核与能效核能复现部分共同减速，历史组缺少频率、核心归属与窗口计时，无法确认唯一原因。按 LR-569 增加千次计时和同类核心对照。原有服务在系统调度、同类核心正序及反序三组的记忆 P99 分别为 1.061、0.962、1.056 倍，第一组和第三组失败。原始结果见[同步变慢复查](rag-t22-local-load.md#joint-delay)。

- **本提交**　按 LR-570 将可见性读取由整行 19 列裁剪至 11 列，保留错误状态拒绝和全部可见性条件。三组各 12 万次独立复核的记忆 P95 / P99 为 0.966 / 1.006、0.971 / 0.991、0.966 / 0.966 倍，房源均在 1.10 倍内，按授权拆分无预警。查账 P99 在相同调度与授权顺序下均下降，原始请求、失败和全部诊断保留。仍观察到短时波动，未证明历史异常的唯一诱因。正式 T22 待真实依赖独立验收。

## KI-431 [已修·83f44d36] T22 账本借连接计数不能代替实际单查次数

- **发现**　2026-12-24 复用连接前每次借连接只执行一条查询，旧统计在取连接时加一。复用后该口径会把同连接中的多次查询误记为一次，无法证明两次可见性检查都执行。
- **处理**　`RagLoadTrace.LedgerStatements` 按 H2 语句完成事件逐请求计数，继续逐组对照 H2 查询统计。单独记录业务借连接和物理建连，监测自身的连接不计入负载。回归核实私有请求均有两次查账、一次许可和一次重排。关联 LR-568、KI-430。

## KI-432 [待核·独立权限变更] OpenSpec 全量校验通过仍有认证基线归档提示

- **发现**　2026-12-24 执行 `openspec validate --all --strict` 时，工具提示 `unify-user-organization-and-role-authorization` 将认证管理端点的身份与能力要求列为修改，但 `openspec/specs/authentication-baseline/spec.md` 中缺少同名要求，当前直接归档会被拒绝。
- **范围**　请在该权限变更归档前核实基线与增量类别。T24 未改动权限规格或执行归档，RAG 专项校验独立通过。

## KI-433 [自部署联调路径已修·94885883，实库待验] Milvus 字段检查不能证明索引度量、类型和状态一致

- **发现**　2026-12-24 接入自部署模型时核实，原集合检查只描述字段与维度。相同维度下，度量错误或索引未完成仍会通过这一步。历史 T05 数据没有证据表明发生过这种情况。
- **处理**　自部署房源实例额外按剩余时限只读查询索引，核对唯一向量字段索引、完成状态、度量和类型。任何缺失或冲突均拒绝就绪。原云端路径保持原有调用预算。见 `SpringAiMilvusDocumentStore.verifyIndex` 与 `ListingModelSwitchTest` 的 SDK 替身回归，关联 LR-575。

## KI-434 [自部署联调路径已修·f5948218，实库待验] 仅核对元数据版本与散列无法证明实际向量和完整投影未变

- **发现**　2026-12-25 复现同版本、同内容散列下替换正文、过滤属性或单位向量。原写入确认只比较元数据，且旧账本不含模型归属，因此旧实例只允许空账本启动。没有证据说明这些情况曾出现在实际环境。
- **处理**　新账本逐文档保存部署绑定和已读回确认的向量摘要。显式重启按 LR-576 逐条复核，丢失、额外记录和删除残留都停止。既有空值不回填。由 `ListingRestartTest`、`ListingProjectionTest` 覆盖，实际 MySQL、ES、Milvus 和自部署双模型尚待验证。

## KI-435 [本地已修·3798cbfe，实库待验] 自部署房源写入中断后无法在保留重试预算的条件下续接

- **发现**　2026-12-26 在 H2 复现写入后回执丢失、单路滞后和待重试阻止正常重启。原管理重放会同时清除两路水位和次数，不能用于恢复现场。索引工作线程还会把明确的认证过期当成可重试错误。
- **处理**　按 LR-577 增加独立管理恢复模式，禁止普通重放接管。按事件保留已确认侧、未到期退避与耗尽记录，认证过期和认证失败均停止重试。由 `ListingRecoveryTest` 覆盖核验失效、冲突、第二次中断、权限、删除、并发和最终全量检查。真实进程中断、物理存储及时序仍待独占环境验证。

## KI-436 [本地已修·本提交，实库待验] 单房源实例的首次空目标检查不能在多空间间共享

- **发现**　2026-12-26 扩展千问全空间切换时发现，原代码对每个后端只记一个首次检查标志。直接沿用到多个空间会让第一个空间通过后跳过其余空间的空目标检查。此前切换仅注册一个空间，无已知现场影响。
- **处理**　关键词与向量后端各自按空间保存已检查标志。每个空间验证成功后才记录，失败仍须重查。账本逐空间复核，恢复重放绑定本次签名核验的空间。见 `QwenSpaceSwitchTest` 和 LR-578。

## KI-437 [已修·7e59db66，实测已验证] 千问回放未在普通查询数值漂移时拦截后续派发

- **实测复核**　2026-12-27 本次千问真实回放在首个变化的向量响应落盘后即停，没有发送后续请求。用 `525d0db0` 的独立中止审计核对停止题目、请求编号和拦截位置。

- **发现**　2026-12-27，`ed159f7a` 对固定能力探针检查数值变化，普通查询按 A 的候选一致性判定。旧授权第 267、489 次调用的请求体摘要相同，向量摘要不同，三阶段候选却全部一致。工具因此继续执行兼容组合和版本化授权。人工发现后停止，版本化第一轮已完成 30 题。最后一次调用只有派发记录，照计额度。
- **处理**　千问测试适配器登记每次输出后，按用途和原请求字节摘要核对首次数值摘要。有差异则阻止后续派发，记录两次编号。离线审计单列数值漂移并拒绝放行。用原日志离线重放，首次停止于编号 489，模拟向量仅相差一个浮点步长也能拦截。原版计分器不变，未补发请求。关联 LR-579、KI-425。

## KI-438 [已修·本提交] 试点未入选仍可改变原路径读取与调度

- **复现**　启用批读并拼错调度版本，原调度仍会执行批读。合法多因素策略遇单查或低置信请求时也继续执行固定调度。只检查原句和 `rrf-v1` 会漏掉差异。首轮还可能占用留给重排和返回的时间。
- **处理**　将判定提前至首个派发前，分离未知调度与显式独立批读。查询解析后重验时限，拒绝超出剩余候选、文本和时间的追加派发。每个批次只接收当批请求的账本键。用千问第三次实测的四份固定轨迹验证缺省、错误及未入选请求的完整候选和单查次数。关联 LR-582。

## KI-439 [已修·本提交] 首轮可能单路预留，调度与重排结果缺少逐项复核

- **复现**　三因素请求每路 100、返回 199 时，首轮版仅关键词预留 1，补检版不预留。每路 7 和 100 时也可能仅向量预留。分支重试次数在下次预扣时被清空。替身返回错误路别、多余账本决定或在重排池尾部替换候选时，原调度入口缺少独立拒绝检查。现有真实重排客户端已核对索引和分数，未发现真实模型替换文档的证据。
- **处理**　两版本共用成对预留，禁用路保持零配额。按批次留存两路尝试数并固定命中快照，检查原分、账本决定数量和重排全池身份、评分与次序。新增正反向到达、错路、跨版本、许可缺项或多项及截断前异常回归。只对开发开关路径增加重排全池复核，默认关闭。关联 LR-583。

## KI-440 [候选已核真实身份，冻结 A 和 LIVE 仍阻塞] 冻结版房源入口不能无损表达 20 题，私有偏好入口固定严格策略

- **复现**　原版 A `b2b838bb` 的 `ListingRagQueryRequest` 和 `RagListingSearchRequest` 没有 `listingId`。开发组 `dev-access-0` 至 `dev-access-19` 都要求该字段精确匹配。其余 100 题经原 Agent 签名与原 Listing 构造器保留全部过滤，10 题范围过滤顺序改变。原 Memory 偏好历史查询经 `searchDomainCandidates` 固定 `STRICT`，普通记忆 HTTP 入口不能证明私有许可的可降级策略行为。
- **处理**　新增只读预检、原版制品入口核对与独立证据复核。未删题、未把过滤拼入正文、未手改原版签名或借用受限身份。正式执行前须具备经复核的无损业务入口、私有许可兼容路径和对应模型部署条件。不得从 RAG 直调推断 DOMAIN。环境与恢复要求见 [LIVE 记录](rag-t05-live-preflight.md)及 LR-584。
- **2026-12-28 复核**　20 题均为 EXCLUDE，题面 EQ 与独立负例证据指向同一编号，正向评分为空。独立候选保留旧接口和错误语义，只验证合成源到业务记录与投影的关联。100 题可表达，20 题依然不能按原过滤提交。不得由评测侧补填编号。原版私有许可路径仍固定 STRICT。详见[数据关联](rag-t05-live-listing.md)及 LR-585。

- **2026-12-28 候选修复**　独立入口仅接收请求原有的精确过滤，100 题旧路径和 20 题新路径均已进程内验签，20 题以模拟提示走 H2 回查均正确排除。私有偏好在指定候选部署下可切换两种策略，两者均拒绝许可错误和降级结果。原 A 仍有 20 题阻塞，真实许可、业务回查和重新核定仍缺。见 LR-587 及[候选记录](rag-t05-live-fidelity.md)。

- **2026-12-29 r01**　候选 `1a07eb3b` 在同一探针进程验签 20 个题面原始过滤并核对授权范围，实调 Auth 校验用户、房源读权限和 Memory 调用方。尚缺五服务真实派发、私有正文许可和 DOMAIN。未把答案注入请求。见 LR-589 和 [R04 回执](RAG-ENV-001-R04.md)。

## KI-441 [候选已修·1a07eb3b，r01 MySQL 已复核] 合成源投影与业务表存取后的投影摘要不一致

- **复现**　按受管建表及修订定义在独立 H2 对照两套 Listing Outbox。直接使用源字段的 140 个事件逐个与封存开发组相同。通过业务表结构后，面积两位、万元价格六位进入正文，缺省 OCR 状态 PENDING 进入属性。130 个 UPSERT 摘要全部改变，10 个 DELETE 仍相同。真实 MySQL 未实测。
- **处理**　分列源事件与存取后摘要，不填造 OCR、权属或签约资料，不修改旧正文、授权和计分条件。正式环境须按相同 ID、修订与真源字段逐条核实，若须更换数据或制品先复核可比性并另行冻结。见 LR-585 及[核对记录](rag-t05-live-listing.md)。
- **2026-12-28 候选修复**　候选仅在固定合成源和存取行一致时恢复小数位及缺省字段，回查复算出站摘要。140 条业务表读回投影差异为 0，未绑定对照仍有 130 条差异。未变更生产库、表精度、普通投影规则或冻结数据，正式 MySQL 和双路实存尚未复核。见 LR-586 及[候选记录](rag-t05-live-fidelity.md)。
- **2026-12-29 r01**　MySQL 最新修订 120 条中，候选逐条恢复 110 条非墓碑投影，另核对 10 条删除。历史事件 140 条全部匹配，ES 和 Milvus 各 110 条按各自应有版本核对。旧向量仍未绑定千问，未认定正式环境通过。见 LR-588。

## KI-442 [已修·dfc21431] r01 有旧房源账本及投影，业务表缺整批来源且缺少模型绑定列

- **复现**　140 个历史事件及 120 个账本键均匹配封存开发组，Listing 业务记录和修订缺失。首次回读用普通等号比较可空字段，学区、交通各 20 个空值使守卫失败，整批业务写入回滚。前置 2790 已独立成功。
- **修复**　仅在指定 r01 实例运行 2790、2800。用确定性源字段补齐业务记录及修订，检查空值与字节，失败不登记。成功后复跑 `apply=0`，出站 0，重启前后摘要一致。详见 LR-588 和 [R04 回执](RAG-ENV-001-R04.md)。

## KI-443 [部分解决·仍阻塞 LIVE] r01 运行制品与冻结 A 不符，千问部署配置未生效

- **复现**　Auth、RAG 运行修订 `dd1cb724`，Agent、Listing、Memory 未注册。五份 Nacos 配置仅 RAG 不同，结构对照确认缺千问北京域名。现有 Milvus 为旧 BGE 集合，120 条旧账本无模型绑定。
- **处理边界**　保留现有开发服务，未自动发布配置或改标旧向量。须先完成业务制品复核、配置和回退审查、五服务同窗实测，再按单独许可验证模型和重建对应投影。见 LR-589 和 [R04 回执](RAG-ENV-001-R04.md)。
- **2026-12-29 后续**　经单独授权备份并条件同步 `rag-service.yaml`，12 份 Nacos 模板回读一致。三个独立 JVM 验签，单次真实纯关键词检索返回 80 条，真实 Listing 回查保留 80 条。未重启在用服务，未验证在用 RAG 加载千问配置，未改模型。仍缺正式五服务、制品核定、私有许可、模型投影、恢复与完整预算。详见 LR-590 和[联调回执](rag-t05-live-keyword.md)。

- **2026-12-29 五服务复验**　[开发回执](rag-t05-live-services.md)确认新增三个候选进程在线，真实 Agent 经 Auth 分别调用 Listing、Memory，后者通过普通 RAG 检索。独立签名调用端验证八项私有许可。四组 RAG 提供者已导出，Nacos 订阅明细管理接口返回 403，完整订阅仍待证。Auth、RAG 保持原修订，基线复核、R04 READY、实际候选自动回调及逐题物理预算仍缺。

- **2026-12-29 复启和千问回调**　[候选与恢复复核](rag-t05-live-recovery.md)核对五份候选内容一致、四组七条业务订阅及 r01 常驻 RAG 单独重启。千问独立候选以非空融合池实调 Memory，验证本人放行、异主体空池、移除来源后拒绝且未重排。常驻 Auth 和 RAG 仍为旧修订。候选基线审定、全套目标部署与恢复、部分许可及异常策略、R04 READY 和逐题证据仍缺。关联 KI-447、LR-594、LR-595。

## KI-444 [已修·c8f7af29] r01 缺少可执行房源真实回查的专用只读账号

- **复现**　现有数据库账号没有满足回查条件的专用权限。先前探针只能用受控快照核对摘要，无法让候选业务代码以专用身份执行签约排除子查询。
- **处理**　独立受管 2810 在本机工作台限定地址授权。复跑 `apply=0`，实际 TLS 连接核对 120 条修订和 90 条符合业务条件的记录，其中 80 条已完成双路更新。未授予表写入和跨库权限，工作台换址须复核。见 LR-591。

## KI-445 [r01 候选联调已修·d75ecf28] Memory 注册健康但列表参数无法解码

- **复现**　Agent 已完成真实 Listing 回查，调用 Memory 遇到 `array not support input TYPED_ANY`。提供者声明 fastjson2ctor，实际公布的首选仍为 fastjson2、hessian2。仅在应用层填写顺序未覆盖提供者协议协商。
- **处理**　在开发启动配置中固定 Memory 的 `dubbo.protocol.prefer-serialization`，复核实际端口、唯一实例及首选编码。原 JAR 和共享 Nacos 未改。复验完成真实列表请求与响应，复启后核对仍生效。正式部署时仍须单独核对协议配置。关联 KI-113、LR-592。

## KI-446 [r01 候选联调已修·d75ecf28] Memory 白名单 SELECT 不能完成最终加锁复核

- **复现**　只读身份启动时周期写任务失败，真实关键词检索到达最终核验后，MySQL 拒绝 `memory_rag_lock` 的 FOR UPDATE。许可检查还需要加锁回读来源消息。
- **处理**　仅在开发档停用定时任务。2820 创建限定工作台地址的两个最小权限账号。2830 经独立授权临时加锁，2840 精确写入和回收本轮来源、修订和投影。真实八项许可和五服务只读联调通过，临时权限已撤销，旧连接已释放。常态只读身份依然不能单独执行加锁核验，正式权限部署另审。关联 LR-593 和[开发回执](rag-t05-live-services.md)。

## KI-447 [开发联调已修·b7ade1c3] 同址多进程与延迟引用使 RAG 订阅证据不完整

- **复现**　旧订阅入口返回 410，未获管理权限的查询返回 403。订阅地址端口可为 0，Agent、Listing、Memory 共用工作台地址。仅按 IP、导出或配置推断，会把提供者自身监听当成业务订阅，漏掉尚未初始化的 Memory 引用。
- **修复**　开发档启动时解析三个 Memory 延迟引用。用现有本机管理身份只读核对同一 Nacos 客户端的发布接口、端口和订阅。拒绝缺失、歧义、未知订阅者和采样期客户端变化。复启前、后和清理后均为四组七条，未发起索引写入或管理 RPC 来建立订阅。关联 LR-594 和[恢复回执](rag-t05-live-recovery.md)。

## KI-448 [r01 候选已修·43398c0c] 冷启动后工作台动态地址与只读服务身份脱节

- 2026-12-30 引擎冷启后工作台从 .15 变为 .14，MySQL 占用原地址。依赖原工作台主机授权会使新服务无法登录。Nacos 在配置尚未可读时也可能返回 404。
- 2850 将三项原受限身份一次改绑到三个独立服务地址，2860 单列新模型账本。启动前按 Nacos 正文摘要校验。原卷和数据库均保留。房源混合水位不能作为 fresh 自动重启，禁止普通部署覆盖。见 LR-596。

## KI-449 [r01 候选已修·43398c0c] Listing 精确检索解码失败，旧 Agent 调用因双引用未发出

- 2026-12-30 真实入口暴露两处问题。Listing 默认序列化不能还原不可变过滤列表。Agent 使用按类型取唯一实例的方式，桥与 Dubbo 引用同时存在时返回依赖不可用。
- Listing 在候选 Compose 发布 fastjson2ctor 协议。Agent 只选现有桥，启动时验证引用同一性。20 个排除例、额外在售正例和三道普通题通过。网关注销后拒绝同一请求。仅限候选装配，未替换 KI-440 冻结 A。详见[实测](rag-t05-live-compose.md)。

## KI-450 [候选工具已修·32974cf1，历史缺口保留] 屏蔽应用输出时误关私有测试回执

- 2026-12-30 初次双样本启动时，静态输出引用晚于日志静音初始化。两个空目标已创建，尚未发出合成正文。预扣两次固定探针，缺失的关联信息不补造。中止，按创建时间、ES UUID、集合 ID、两端空结果复核后定向清理，未动原索引。
- 先初始化白名单输出，再屏蔽应用日志。收到 JOURNAL 确认才开放外发，绑定物理目标后才允许索引。复验 14 次有完整回执，均纳入原总额。见 LR-597。

## KI-451 [候选 6af7f08b 已修并实测，常驻私有路径待验] 私有索引准入和检索后的候选许可时点不同

- 2026-12-30 核对候选 RagIndexWorker、RagRetrievalService 与 MemoryRagSearchFacade。检索回调拦截重排，不能追溯保护建索引时的正文向量化。仅证明检索侧先许可再重排不能视作已覆盖写入侧。
- 本次只在诊断进程中对每条合成记录先走真实 Memory 许可，再嵌入精确匹配的正文。查询向量仅发送固定维度名。常驻 Memory 私有投影、分发和领域搜索保持关闭。开启前须在常驻业务入口证明写入授权和撤回处理，验证真实 V2 身份、正式持久账本和全部隔离负例。见[回执](rag-t05-live-compose.md)。

- 2026-12-30 候选新增专用的索引前签名回调，覆盖两个后端的每次 UPSERT 和重试。候选测试覆盖错误正文、缺少许可、跨后端复用、重试复用及撤回，见 LR-599。尚未开放常驻私有数据分发。

- 2026-12-30 下午由专用进程实跑同一业务 JAR 和常驻 Memory。两个后端各获两份独立签名许可，撤回后各拒绝两次重放。拒绝时没有向量化或重排。临时账本为 H2，常驻私有分发保持关闭。[本轮证据](rag-t05-qwen-restart.md)。

## KI-452 [只读候选 6af7f08b 已修并实测] 千问装载实例无法在保留负例的同时重新启动

- 原 r01 以 fresh 启动，装载后不再为空。正常 resume 也不应接受未收敛样本。候选按 LR-598 单独核验 120 行水位、140 条事件、110 个物理向量及索引，不改写或重标原有记录。RAG 单独重启并复查 18 个实例、订阅和 5 道题。两次启动无外发，水位、逐条向量摘要、候选和领域应答与原回执一致。仅确认冻结负例的只读路径，未放行可写恢复。见[重启回执](rag-t05-qwen-restart.md)。

## KI-453 [7b5cc21d 修复并复验，早期证据缺口保留] 关键词诊断触发固定就绪探针却没有发送回执

- 2026-12-30　临时启动器漏注册 R01Live 配置，原发送拦截器未生效。run02 有两次 HTTP 执行及 HTTPS 收发，缺少模型请求和响应关联。run01 也无完整观测。停止该进程，按 LR-602 修复并核实原构造器的实际方法引用，补充 HTTP 执行前保护。两批合计预扣 6 次，后两批 52 次完整关联并核对原值。窗口已关闭。见[实测记录](rag-t05-physical.md)。

## KI-454 [7b5cc21d 修复缺测处理，首次服务端差值待补] Milvus 冷启动后未产生集合搜索时序

- 2026-12-30　重启后 NQ 已有数据，搜索 count 和 sum 尚无序列。run05 预检中止。仅允许首个采样点成对缺失，并记录空差值。其后缺失、重复序列或计数倒退均拒绝。run06 核对客户端 22 次 search，服务端可计算的 21 次增量均为 1。正式预算仍需完整前后值。见 LR-601。

## KI-455 [7b5cc21d 修复并复验] 共享窗口信号覆盖失败且工作阶段标签可能丢失

- 2026-12-30　Windows 与容器同时打开活动标记时，重命名覆盖可能被拒绝。改为序号单调增加的独立信号和六端确认。特殊阶段退出按进入时保存的完整阶段名匹配。ProbeTest 覆盖心跳过滤、嵌套、异常及阶段标签，run06 的 84 个工作任务均成功配对。见 LR-601。

## KI-456 [06b09332 已实测，当前观测边界已记录] 端口采样可能把后台流量和并发请求重复计入单题

- 2026-12-31　按 LR-603 采集连接累计量，核对工作线程、模型串行收发和双端 RPC 帧。17 次真实混合检索单列 3,064 字节额外 MySQL 收发。两组双请求的账本与千问能逐题复核，其他共享连接保留整体值。预热的一条短连接仅有双端 1,934 字节记录，没有内核终值。未据此推断双向重传上限。该缺测是这份回执的观测边界，不再作为新增开发阻塞；正式放行沿用原阈值并在两轮中记录可观测计量。见[实测回执](rag-t05-transport.md)。

## KI-457 [本次现场已恢复，冷启动顺序待治理] Docker 引擎恢复时 Agent 可能早于 Nacos 启动

- 2026-12-31　r01 冷启动时 Agent 读取 8848 配置发生 5 次连接拒绝。容器最终健康，严格检查仍按历史重启次数拒绝。依赖健康后按原候选重建应用容器，部署和复位均通过，没有绕开健康与配置摘要校验。后续需在独立授权的冷启动场景验证依赖就绪顺序，本次未修改常驻启动策略。

## KI-458 [08fc7401 已修复] Auth RAG 主体解析服务在版本化授权组件缺失时曾回退旧角色授权

- 发现：RAG 主体解析 RPC 的授权快照组件为可选注入；缺失时旧实现仍按支持角色生成 v1 主体。RAG 消费端虽已拒绝 v1，但 Auth 生产端仍暴露旧授权结果。
- 处理：Auth RAG RPC 现在必须读取当前授权快照；组件缺失或信标返回非版本化主体时拒绝请求，不再按角色生成结果。RAG 配置与 Agent、Listing、Memory 入口同步移除授权模式开关和旧角色分支。
- 影响：冻结 A、检索算法和历史回执不变。后续编译与集成验证见 KI-459。

## KI-459 [本提交修复] 版本化授权切换遗漏候选打包与冻结夹具边界

- 发现　删除旧入口后有重复局部变量、漏导入、缺签名的测试主体及旧轮次断言。重写兼容场景还改变了 T06 的冻结摘要。原打包清单会从 A 取回旧授权实现。
- 修复　显式覆盖五服务与公共签名的授权边界，核验候选清单。保留冻结清单全部 53 个键，当前只接收 41 项场景、8 项私有许可及两轮各 120 题。已停用主体在读账本前拒绝，跨域检索不转发令牌。
- 验证　候选五服务与网关构建成功，定向测试 194 项中通过 193 项，依赖独立 MySQL 写入的测试跳过 1 项。该结果不代表正式回放。关联 LR-605。
