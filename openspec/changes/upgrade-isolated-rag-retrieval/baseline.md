# T01　首期冻结记录 v1

## 千问 T05-DEV 运行条件

2026-12-27 [第三次千问实测](../../../docs/rag-t05-dev-r01-qwen03.md)通过 T05-DEV。冻结原版 A `b2b838bb`、回放器 `6dd1d22e`、千问客户端 `8fce4ca9` 和工具 `42fb63da`。只在测试层使用 `qwen3.7-text-embedding` 2560 维 Base64、`qwen3.7-text-rerank` 原分。开发组不变，执行映射 SHA-256 为 `08a5ca189128421c4149356eaa3c23031910b6bbf0bc395970edc184e78cc90e`，确认与存储独立。两种授权各两轮 120 题全池一致且无数值漂移，放行 T07～T12。默认 1024 维不获此结论。T05-LIVE 需另行取得同条件的完整实测，禁止混用历史报告。

2026-12-27 [第二次千问实测](../../../docs/rag-t05-dev-r01-qwen02.md)使用新隔离现场、同一运行映射和工具 `51277472`。原始十进制摘要与两条独立解析路径证明，版本化第二轮第 77 题的响应在进入检索前已经变化。中止复核只解释停止原因，不能代替双轮复现。该窗口未通过。

2026-12-27 的[千问独立窗口](../../../docs/rag-t05-dev-r01-qwen01.md)沿用原版 A `b2b838bb`，固定回放器 `6dd1d22e` 和千问适配版本 `ed159f7a`。开发组清单不变，运行映射另行冻结，旧版报告不得与千问结果配对。旧授权候选逐题一致，出现一次同请求向量漂移，版本化未完成。后续执行按 KI-437 同时检查模型数值和候选，任一不符即停。T05-DEV 未通过，未生成候选 B 或 T05-LIVE 对照。

## 硅基流动切换后的执行版本

按用户指定，全项目由硅基流动提供 Embedding `BAAI/bge-m3` 和重排 `BAAI/bge-reranker-v2-m3`。从[环境任务书修订 4](../../../docs/rag-test-environment-handoff.md)起，所有实际比较以 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8` 构建原版检索基线 A。原始 T01 的 `7c59c30e1a69de948261f68eb0af6e5e74b81394` 及下方旧 JAR 摘要只用于历史追溯。旧注册表拒绝含斜杠的模型名，不可用旧包直连新配置。

- 已比对 common、各模块 POM、四个外部服务生产源码和 rag-service 检索算法，无差异。生产差异仅为 RAG 注册表兼容校验、硅基流动重排协议适配、应用及部署配置。新的五个 JAR 摘要由独立环境登记，后续只替换 RAG。
- T06 三份封存清单和原始数据不改写。用本修订的评测工具生成开发组，数据根目录额外生成 `execution.json`，绑定原清单摘要、硅基流动双接口地址、模型、1024 维、新集合及重排评分尺度和版本。旧 manifest 的 embedding、reranker 仅为历史字段。运行前核对该文件并将配置摘要和实际索引水位纳入 conditions。不得将旧模型结果和新模型结果计为算法改进。
- 重排直接取经校验的 0～1 相关分，评分版本 `siliconflow-bge-reranker-v2-m3-relevance-v1`。实测前核对查询及候选正文的外发授权，旧 LOGIT 验收结果不沿用。DEV 的 Memory 契约校验同一评分版本；LIVE 按[重排验收](../../../docs/linux-deployment-init.md#siliconflow-rerank)在真实 Memory 端登记已验证版本，保持基线与候选一致。
- 准备独立账本和 `rag_listing_knowledge_sf_bge_m3_v1`。T05-DEV 和 T05-LIVE 的真实操作均需按范围另单获准，在相同模型、同一套新配置下重建、验证水位并实测。以下离线验证不证明 API 已就绪。

## 制品与环境归属（历史 T01）

| 项目 | 固定值或准入规则 |
|---|---|
| 原版 A | 7c59c30e1a69de948261f68eb0af6e5e74b81394。common 树 56693507200bef739aa0c8966a9bda56fa91bfae，rag-service 树 c875672a078144f29e11dc66e0fd35e4caeb95d2 |
| 分支 | codex/upgrade-isolated-rag-retrieval，从 c55239ab034819138a5382351f06fee7e7188b64 分出。T01 记录的 dev-fix 为 362964fde8e96c3d7ca4a37e0e4f0a65adada1a9，仅多 MarketingDraftWorkflowTest。合并前重新比对 |
| 制品 | 原版以 A 干净构建的 bk-anent-services:A 为准，实际标签用完整 SHA。服务 JAR 为 rag-service、agent-service、listing-master-service、auth-service、memory-service 各自的 -1.0.0-SNAPSHOT.jar。镜像 ID、五个包摘要、配置和运行版本由 [环境回执](../../../docs/rag-test-environment-handoff.md) 登记，未回执不视为已部署 |
| 资源保护 | 本地 BkAgentProject-rag 专用工作树仅做串行离线准备，未占用远程资源。牛逼dot 的在研任务保留现有全部分配和压测窗口。收到资源余量、上限及隔离回执前，RAG 可占用其共享资源额度为零。负载和故障单均需独占窗口。OOM、其他任务受影响、身份或版本漂移立即停本单 |

## RPC 冻结矩阵

固定 common 的 rpc 与 rag 包，version=1，Dubbo fastjson2ctor 优先，保留 JSONCreator、record 字段、枚举、异常及参数顺序。以下方法均抛 RagException。以原类型的规范编码和原请求签名为准，禁止重签内部子句或将凭据、scope、私有许可放入业务正文。

| 接口 | 输入 → 输出 | 正反例 |
|---|---|---|
| RagRetrievalRpcService.search | RagSearchRequest、RagAuthEnvelope、RagCredentialContext、RagAuthorizationScope → RagSearchResponse | 原签名/改正文、有效/过期、空池、满池补取、权限撤回 |
| MemoryRagRetrievalRpcService.search | RagSearchRequest、RagAuthEnvelope、MemoryRagAuthorizationScope → RagSearchResponse | owner/domain/agent/grant 不得串用，正文重排前先查候选许可 |
| RagIndexRpcService.submit / getStatus | RagIndexEvent 或 RagStatusRequest、RagAuthEnvelope → RagIndexStatus | SERVICE 写入、同事件幂等、冲突、旧版、删除、部分写、按 eventId 查状态 |
| RagSpaceAdminRpcService.inspect / provision / replay | 对应 RagInspectRequest、RagProvisionRequest 或 RagReplayRequest，后接 RagAuthEnvelope、RagCredentialContext → 前两项 RagSpaceInspection，重放 RagIndexStatus | USER 管理身份，错误签名和越权拒绝，禁止自动建空间 |

| 模式 | 数量与评分 | 拒绝或降级 |
|---|---|---|
| 归一化 | query 非空且长度 ≤8192，filters ≤100，启用路各 1～500 默认 100。双路无 singleRecall，单路另一侧数量为空。RRF k=60、权重各 1，k 范围 1～200、权重 0.1～10 | 空、越界、容量不足、禁用路带数量、错误类型均 INVALID_ARGUMENT |
| 六种模式 | KEYWORD、VECTOR、HYBRID 各含有无重排两种。输出 1～200 默认 50，不超过启用容量。开重排时池默认 100、至少输出量、至多 min(500, 容量)，关闭时池必须为空 | RANK_SINGLE / RANK_FUSION 保留 rrf-v1，语义分 SEMANTIC_NORMALIZED 保留模型评分版本。核对 requestedMode、effectiveMode、stage、failure 与原分 |
| STRICT / ALLOW_DEGRADED | 默认 STRICT。仅显式允许时可在召回或重排可降级失败后保留成功路或原融合分。有效路全失效拒绝。零命中与依赖失败分开 | 保留 TIMEOUT、DEPENDENCY_UNAVAILABLE、RERANK_PROTOCOL_ERROR、SCORING_PROFILE_MISMATCH。账本失败、AUTHENTICATION_FAILED/EXPIRED、FORBIDDEN、ENDPOINT_POLICY_DENIED 不得降级 |
| 兼容性 | 搜索、写入、管理均保留原失败顺序。其余码为 RESOURCE_SCOPE_TOO_LARGE、SPACE_NOT_READY、INDEX_CONFLICT、SOURCE_VERSION_CONFLICT、NOT_FOUND | 单文档上限 32768 字节、召回 1 MiB、重排 512 KiB。模板总计 20s、召回 5s、重排 8s，服从更早的实际截止时间，物理预算由 T05 锁定 |

## 冻结决议

按 [D7](design.md#data-standard) 固定种子 53901、三组独立的 120 题和 120 个逻辑对象、六类细分配额、0/1/2 等级、阶段分母与不可答规则。T06 前禁止执行专项测试，T05 仅用开发组和兼容夹具。数据版本变化重新做可比对照。固定成对问题族 bootstrap 10,000 次、种子 53901、双侧百分位 95% 区间。两类目标合并完整命中@5 至少提升 5 个百分点，各自不降，区间下界 >0。Recall@5、NDCG@5 各下降 ≤0.01。关闭等价 100%，权限、硬过滤、错拼、旧版泄漏和预算违例为零。

三轮各策略 1,000 次同序交替，排除预热。P95/P99 相对 A 试点 ≤1.10，非试点 ≤1.05，错误和超时率不增。5%、25%、100% 每档一个开发工作日且至少 100 个合格请求，样本不足回切。T20 至 T26 共一次范围内修正和一次独立备用复验，未通过保持关闭，不合并、不扩大范围。

## T02　房源字段清单

空间 listing.knowledge，schema 1，policy listing-v2。核对 ListingRagOutbox.document、ListingKnowledgeDocumentAssembler、nacos/rag-service.yaml、ProjectionCodec、ProjectionFilters、ElasticsearchProjectionStore、ListingRagFacade。ES 模板 rag_listing_knowledge_v1 的 content 为 text，metadata 严格映射。Milvus 模板 default 同名集合，doc_id、content、metadata、embedding，1024 维 COSINE。两路统一使用类型化 metadata，数值需能无损往返 double。部署实际字段覆盖率、模型维度和物理水位待环境回执与 T05，以下仅为静态契约。

| 属性与样例 | 来源与缺值 | 注册过滤 | RAG 允许返回 |
|---|---|---|---|
| listingId 字符串 1001、active 布尔 true | ID 与 ON_SALE 派生，均必需 | ID EQ/IN、active EQ | 是 |
| title、address 字符串 | DTO 非空才写 | 无 | 是 |
| region 字符串 青禾路 | 同 address，不是行政区 | EQ/IN，CONTAINS_CI 在两路受限批次后过滤 | 是 |
| layout 字符串 两室一厅、status 字符串 ON_SALE | DTO 非空才写 | EQ/IN | 是 |
| area、totalPrice 数字 | DTO 原值，null 时缺省，不能推断单位或填零 | EQ/GTE/LTE 闭区间 | 是 |
| verified 布尔 | verificationStatus 为 VERIFIED | EQ | 是 |
| ownerDomain、policyVersion 字符串 | Outbox 写服务名及策略版本，模板可选 | 无 | 否 |
| allowedActorIds 字符串列表 | 注册可选，当前投影未写 | 无 | 否 |
| imageUrls、floorPlanUrls、videoUrls、ocrStatus、verificationStatus 字符串 | 实体非空才写 | 无 | 否 |
| 楼层、交通、装修、学区 | 组装器正文标签，缺值、null、未知均不支持。组装器自身 metadata 不等于 Outbox attributes | 不新增过滤 | 正文可见 |
| 房源描述 | Outbox 追加非空描述 | 无 | 仅索引正文，领域重组后消失 |

可见性按文档 ID、修订、哈希、双路当前状态及授权联合判断。领域层还会核对源对象、删除、在售、版本与条件，重新生成正文并清空候选 metadata。覆盖正例、下架/已售、撤回、旧版迟到、单路落后、仅标签、事实冲突、属性缺失和仅描述存在。ADMIN 也不能跳过领域可见性。异常物理状态由隔离夹具模拟，禁止注入共享账本。

## T04　内部接口与夹具模板

| 输入 → 输出 | 最小样例及约束 |
|---|---|
| 已鉴权原请求 → Context | requestRef、授权范围引用、强制条件 active=true、原过滤、绝对截止、策略版本。签名原件不可变，向解析器仅给原句与允许字段 |
| Context → Plan | SAME，因素 f1 交通 [0,2)、f2 学区 [3,5)，均必需，锚点 g1，原句“交通和学区”。每路原句 60、两分支各 20，合计 100，补检只能使用留存配额。冲突、歧义或跨域转原路径 |
| 分支 → Hit | f1、KEYWORD、名次 2、listing:1001、修订 2、哈希、原分、账本校验结论。校验前禁止按 ID 合并 |
| Hit → Evidence | g1/f1、同一 ID 和修订、支持/未知/反驳、来源及缺失原因。跨目标独立记账。重排截断后重新计分 |
| 各阶段 → Stats | stage、各路次数/耗时/字节、SQL、剩余时限、取消与退出分类。无原文、ID、Token。对外仅原 RagCandidate 与既有枚举 |

主体模板为 BROKER 在售可读、ADMIN 管理、无权主体、SERVICE 写入、Memory 同主及跨主。每组使用隔离的虚构身份，运行时按两套授权协议即时签发。兼容矩阵按 T01 六模式 × 两失败策略 × 两授权配置，附记忆许可、身份异常、索引与依赖故障。不对 common、外部消费者和部署接口增加字段。

## T03 与 T06　listing-53901-v1 准入记录

**结论**　通过本地数据准入。依 D7 单人分两遍执行，第一遍从空目录生成，第二遍从成品投影、双路水位和在售状态独立复算，不调用被测系统。两次生成的文件逐字节相同，Java 核查与另一次独立按 JSON 聚合复核一致。正式评测端由牛逼dot 再核摘要并保管首验与备用组。当前没有远端装载、原版检索或真实环境通过的结论。

| 组 | manifest.json SHA-256 |
|---|---|
| dev | `56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277` |
| first | `2a3786b24ed314fe073ae867e021caa5d5414e7898bce9973091e4aa4aa572f6` |
| reserve | `761a655667e61d7266df4de566f1196bb2f916a5bdc7ce46c18b0ac10f1c2939` |

每组各 20 个互异的虚构小区、120 个逻辑房源和 120 道题。每组 80 套可见，20 套非在售，另有撤回、删除、旧修订、单路滞后各 5 套。旧修订两路均为 1，单路滞后为 2/1，目标为 2。禁用真实数据、共享账本或真实凭据。每组 80 道可答，含糊及不可答 20 道，权限及版本 20 道。权限组预期为成功排除，拒绝型用例在兼容夹具中单验。开发组另有模式 32、授权 8、索引 6、故障 7 项，以及三份各 1,000 步的回放序列。场景是输入和预期，尚未执行故障和负载。

- 字段按 ListingDTO.totalPrice 与 ListingRagOutbox 原值使用万元。总价差 1 元对应 0.0001 万元，三组各 5 条此类边界反例。面积使用平方米。对照正文、过滤标量及类型，查询金额不可二次换算。
- 检查分组配额、唯一身份、事件递增、文档哈希、状态、双路版本、主体、可答性、禁止项与标签绑定。移除虚构地名、数值、标点及空白，跨组归一化编辑距离 ≤20% 的问题判为近重复。未发现交叉或凭据字段。未标注的合法候选相关等级为 0。禁止项还应涵盖全局不可见版本及不满足该请求硬过滤的文档。
- D6 手算对照：同套房 A 支持交通和装修，B 仅支持学区，旧版 C 三项齐全也须排除。最佳为 max(2,1)/3=2/3，完整命中为 0。若合格 D 排第 6，召回池完整命中为 1，返回前五仍为 0。独立三目标有一项只在其他对象出现时同样为 2/3。不可答题不进入可答分母，失败的可答题仍占一题。
- 目录只在受控机器生成。每组 listings.json 保存事件链及水位，queries.json 保存请求、证据、等级和禁止项。开发目录另含 compatibility.json 及 load-1～3.json。兼容场景以 key 标识，注入在指定序号对应的单请求生效，正常与故障样本分开报告。重复请求的回放 ID 与运行请求 ID 分开，使用测试身份即时签发，不复用凭据。

### RAG-T06-001　牛逼dot 独立复核入口

本单绑定包含本记录的专项提交 SHA。只需专用目录和 JDK 17，不占用共享服务。按部署任务书先保护其他工作。Linux Bash 示例在项目根目录执行。使用专用 Maven 缓存，先准备依赖。仓库 Spring Boot 3.5.0 对应 Jackson 2.19.0，序列化依赖与摘要一并核对。

```bash
set -euo pipefail
umask 077
repo="$HOME/.cache/bk-rag-test/m2"
mvn -gs .mvn-settings.xml -s .mvn-settings.xml "-Dmaven.repo.local=$repo" -pl rag-service -am -DskipTests test-compile
cp_eval="rag-service/target/test-classes:common/target/classes"
for artifact in jackson-annotations jackson-core jackson-databind
do
  lib="$repo/com/fasterxml/jackson/core/$artifact/2.19.0/$artifact-2.19.0.jar"
  test -r "$lib"
  cp_eval="$cp_eval:$lib"
done
root="$(mktemp -d rag-service/target/d7.XXXXXXXX)"
java -cp "$cp_eval" com.bkanent.rag.evaluation.RagDataset "$root/data" all
java -cp "$cp_eval" com.bkanent.rag.evaluation.RagDatasetAudit "$root/data"
```

仅评测端使用 all。开发端生成时末参用 dev，仅取开发组，不运行三组审计入口。全量复核后仅回传单号、当前 SHA、三组摘要、配额检查及退出码，独立保存两组封存数据，不上传原文件。出现漂移停止执行并返回 T03，不手改摘要。T06 摘要核对一致后，按下文分别复核 DEV 或 LIVE 的隔离环境、装载水位与许可，再按单回放；完整 RAG-ENV-001 就绪仅是 LIVE 的环境前置。

## T05　离线计分和差异报告（DEV 已通过，LIVE 待验）

**2026-12-28**　[T05-LIVE 预检与证据核对](../../../docs/rag-t05-live-preflight.md)记录实际容器、原版 A 五个制品和字段表达能力。R04 仍未就绪，未发送真实业务流量。历史报告按各自运行条件保留。

**2026-12-28 独立候选**　[关联、制品与配置摘要](../../../docs/rag-t05-live-listing.md)只记录本地准备结果。冻结 A、开发组清单、历史执行映射、逐题逐轮门槛和 LIVE 复核器保持原值。禁止把离线出站事件当作实际领域回查，或向原检索请求注入评测答案。

**2026-12-26 千问兼容接口**　新增的北京区双模型配置仅完成本地替身验证。千问真实输出稳定性尚待实测。原硅基流动执行单、调用预算和两轮报告不适用于千问，须重新登记原版和候选的可比条件与授权。保留逐调用证据和逐题完整有序候选一致门槛，KI-425 仍开放。

**2026-12-26 中断恢复联调**　仅用 H2、存储与模型替身演练同一独占实例的中断、单路补偿、退避、停止及全量复核。恢复期间的探针、重放和水位仅用于诊断。正式回放若中断，保留失败证据，不以恢复后的局部结果拼接轮次。KI-425 仍未解决，T05-DEV 未通过，T05-LIVE 待验。

**2026-12-25 重启联调**　受管迁移 `rag-listing-binding-20261224-v1` 为自部署独占账本增加两列可空摘要。只允许同一部署条件下重新打开已经绑定且核对通过的账本。重启记录包含当前投影水位、可见文档、删除与事件数。该记录仅用于检查接续，正式两轮独立回放仍按执行单重新准备各自的隔离环境、原始数据和证据，不将带数据重启当作第二轮。

**2026-12-24 自部署接入准备**　[双模型切换验证](../../../docs/rag-self-hosted-models.md)从 T06 单独开展。已用本地 HTTP、账本和 SDK 替身核对房源隔离与回退。两轮固定合成探针没有开发题、真源回查或真实 Milvus 证据。模型、配置与服务源码均属新条件，须重新登记基线制品、两种授权、独占资源和预算，重建索引，复核两轮各 120 题的完整有序候选、逐调用数值与 SDK 轨迹。保留原 A 和云端两次失败结论，原执行单和旧版本的 T23 至 T26 记录不能给新制品放行。

2026-12-22 在 r01 进行了两次独立的原版 A 实测，每次均在旧授权下执行两轮，实际调用 ES、Milvus、MySQL 及硅基流动双模型。[首次实测](../../../docs/rag-t05-dev-r01-report.md)前五有 9 题差异，当时尚未采集查询向量摘要。[第二次实测](../../../docs/rag-t05-dev-r01-replay02.md)前五有 12 题差异，逐次日志确认两个模型都出现同请求不同输出。向量和参数相同的 27 题未观察到 Milvus 结果变化。两次均未通过全池有序比较。保留各自水位和轨迹，等待模型可复现条件。下方离线回放不能覆盖实测失败。关联 KI-425。

**2026-12-22 本地功能联调**　[房源调用链](../../../docs/rag-listing-functional-flow.md)先独立验证 T09 批读和 T11 默认回退，再接入 T10 共享时限与取消、T11 脱敏统计及 T15 原句固定调度。未更改原版 A、`RagDevRun` 或计分器。该结果不计入任一真实门槛。后续自部署模型须单独登记条件，原云端轨迹仅作历史证据。

[计分器](../../../rag-service/src/test/java/com/bkanent/rag/evaluation/RagOfflineScore.java)只接受上述固定开发组。先核对文件及合成水位，再依据现存证据打分。计分器不能作为 ES、Milvus、账本或模型的运行证明。下列命令接收受控环境导出的有序候选轨迹，沿用上节类路径，报告文件必须不存在。

```bash
java -cp "$cp_eval" com.bkanent.rag.evaluation.RagOfflineScore "$root/data" "$root/A.json" "$root/report-A.json"
java -cp "$cp_eval" com.bkanent.rag.evaluation.RagOfflineScore "$root/data" "$root/A.json" "$root/B.json" "$root/diff-AB.json"
java -cp "$cp_eval" com.bkanent.rag.evaluation.RagOfflineScore --repeat "$root/data" "$root/A-r01.json" "$root/A-r02.json" "$root/repeat-A.json"
```

### 输入契约

以下为结构示意，摘要和提交值需替换，实际每个分组文件包含完整 120 条开发题结果，每题恰好一次。每个阶段、授权模式、K 和运行条件各出一份文件。相同条件重复运行应有独立 runId。命令不读取首验和备用目录。

```json
{
  "runId": "RAG-T05-001-r01",
  "sourceSha": "b2b838bb7adfc2950cf6f6fca618a9c596b05bc8",
  "dataset": "56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277",
  "conditions": "替换为环境清单摘要",
  "strategy": "A",
  "stage": "RETURN",
  "k": 5,
  "outcomes": [
    {
      "requestId": "dev-same-11",
      "error": null,
      "hits": [
        {"documentId": "listing:539010110", "revision": 1, "contentHash": "实际命中版本的投影哈希", "retained": ["交通", "学区", "装修"]}
      ],
      "claimedComplete": null
    },
    {"requestId": "dev-independent-11", "error": "TIMEOUT", "hits": [], "claimedComplete": null}
  ]
}
```

- conditions 覆盖同一组直接可比的配置、词典、模型和评分、固定消费者、授权、资源、请求顺序、索引快照与水位。候选改变的策略另记，非目标因素变化不能沿用旧摘要。分开采集授权后去重的 RECALL、重排后 RERANK、实际返回 RETURN 和领域回查后 DOMAIN，缺少阶段证据时记录未测，不得从其他阶段补造。
- requestId 为合成题号，运行请求 ID 由受控端独立映射。按排名记录文档，版本与原始投影哈希须在受控端取证。仅有 ID 时不得从预期答案补写哈希。retained 由评测方按实际阶段仍有的事实逐项记录，值为标注中的因素名，不能用模型结论或完整预期替代。无判满信号时 claimedComplete 填 null。失败项显式给 RagErrorCode 和空 hits。
- 身份、版本、哈希、硬过滤不符及重复命中计违规，不挤掉原排名。先按标注等级计算检索相关性，再按实际留存的证据计算覆盖。单对象取最佳有效版本，独立目标按指定对象并集。完整命中、平均覆盖、Recall、Precision、MRR、NDCG 在可答组上计算，等级 1/2 均计相关，NDCG 用 2 的等级次方减 1，Precision 分母为 K。无判满信号或空分母返回 null，失败不剔除。
- 报告含逐题结果、分类型/目标组合/全量摘要、成对差值和完整命中得失清单。changes 为候选减 A，比例采用 0～1，0.05 相当于 5 个百分点。出现硬违例须独立处理，禁止由平均指标覆盖。正式置信区间、完整物理成本及兼容验收仍按后续任务执行。

### 同条件两轮回放核对

`--repeat` 按同一阶段分别核对两份实际采集的开发组文件。每轮都必须包含完整 120 题和独立的运行编号。源码、数据清单、运行条件、策略、阶段和 K 必须相同。不得复制首轮文件再改编号。版本、条件或题集不可比时拒绝生成报告。报告路径必须为新文件。

- 报告保留两轮身份、题数、失败与违规计数。按题号列出请求换序、错误码、判满信号、候选增减或替换、候选换序、修订号、内容摘要和留存因素变化。按文档配对核对整个候选池，含 K 之外的位置。
- 有差异或任一轮出现违规时，先写出诊断报告再以非零状态退出。两轮出现相同的失败仍各自计数。退出码为零只说明此阶段记录一致且无计分器识别的违规，不能替代故障、质量和成本验收。
- 该输入契约不含路内原分、SQL 或原始耗时，须另交实际阶段日志核对。原有单轮计分和 A/B 差异命令保持不变。离线回放的 `summary.json` 另在 `repeatChecks` 分列 RECALL、RERANK 和 RETURN，RECALL 仍仅指能观察到的重排输入池。

### RAG-T05-001　两道基线门槛

**共同条件**　T06 已通过；验证 dev 清单与 `execution.json` 摘要、实际配置及装载前后 ES/Milvus/MySQL 水位，旧模型向量和旧账本不得混用。固定上文修订 4 的原版 A（工具 SHA 单列）；按授权模式分别冻结条件，每组独立 runId 同序跑两轮各 120 题。按 D7 和上述 `--repeat` 保留失败、分母、全池顺序及版本/摘要/证据差异；不许挑轮、删题或从标签回填。两个阶段只用 dev 与兼容夹具，均不得开封 `first` 或 `reserve`。写入、创建资源、合成正文外发和实际模型调用分别核准范围、额度、停止点；环境就绪或本方案不是授权，压力/故障另批。

| T05 内部门槛 | 如何取得证据 | 通过与阻塞边界 |
|---|---|---|
| T05-DEV（已通过，限上述 2560 维映射） | A 的原检索、融合、重排和账本校验实际运行；ES、Milvus、MySQL 及指定双模型均为真。仅业务侧可模拟：调用方使用原 DTO、请求签名和两种授权规则；合成投影按实际 ID、修订、摘要、状态和可见范围核对；许可绑定原请求与候选，只准获许可正文进入重排，撤回/无权/异常按原规则拒绝。不接受全放行身份、固定排名或从预期造返回。 | 核对单双路、重排开关、失败策略、授权及许可的契约矩阵，两轮实际检索可复现、无硬违例；实测 RAG 调用与耗时，记录开发预算及尚缺物理项。本地复核后仅开放 T07–T12，不要求真实 Agent、Listing、Memory、Auth JVM 或整套 R04 READY。 |
| T05-LIVE（未通过） | R04 READY，绑定 A、原版四个业务制品及配置；在正式对比的隔离资源与身份条件下重跑 A，不拼接 DEV 报告。实测原 Agent、Listing、Memory、Auth 调用、领域真源回查/补取、私有 Memory 许可与重排边界；从实际运行记录补齐四阶段和失败/降级矩阵。冻结分路物理调用（含 SDK/网络重试和模型）、SQL、字节、并发与排队、阶段耗时、剩余时限。 | 在首次正式对比或验收之前通过，包括 T13 的真实 A/B。必测调用、许可、物理预算或对比条件缺失则阻塞，不得到 T20 再补，不得以 DEV 换算。两门均通过才勾选 T05；后续 D7、T20–T26、全仓回归和唯一交付条件不变。 |

**业务替身验什么**　Agent 保留原工具参数、禁用时不检索；Listing 按原满池/失效条件至多补取一次，按同一 ID、修订、硬过滤和可见性回查并重组正文；Auth 区分两种授权协议、校验签名/过期/撤回，不签发无条件通行证明；私有 Memory 绑定原请求、主体及候选版本/摘要，重排前验证部分许可、全部撤回和许可失败。负例必须观察到正确阶段的拒绝，而非只断言最终空池。DEV 记录所用夹具版本、期望和实际调用顺序；它证明 RAG 与契约的交互，不证明业务 JVM 已部署。

**阶段证据来源（provenance）**　在计分文件外附采集清单，按门槛、runId、授权模式、题号、阶段关联采集位置、组件/替身版本、真实/契约模拟/未测及原因。RECALL 是授权校验后去重池，另留每路原始名次和原分；仅能看见融合后重排输入时标明代理观察点，不冒称完整召回。RERANK 取实际重排结果，RETURN 取原版 RPC 实际返回，DOMAIN 取领域最终回查保留；契约模拟的领域结果单列，不报真实 DOMAIN。无采集点标未测，不从另一阶段反推，模拟许可不证明真实 Memory 回调。DEV 至少要有两轮实际 RETURN 和对应可核查的真实检索/模型/账本记录；LIVE 的必测项未测不得通过。

执行权限、分阶段回执与恢复条件见 [RAG-T05-001 执行单](../../../docs/rag-t05-001-handoff.md)。`OFFLINE_CONTRACT` 的[版本化业务样本](../../../rag-service/src/test/resources/rag-contract/business-v1.json)按用例 ID 分开保存输入及预期；正式接入仍用这些用例核验字段、顺序和失败语义，不用预期值生成实际应答。这些样本和离线断言只证明替身在指定输入下的行为；下文 `OFFLINE_ONLY` 是历史 H2、固定召回和固定分回放的原记录。两种离线来源均不是 T05-DEV。已验模型直调仅证明对应接口/样本，不能代替 A 实际请求中的 Embedding、重排、双路及账本；这些证据均不构成任一门槛通过。

### T05 本地原版构建与开发组离线回放（OFFLINE_ONLY）

已收到 T06 独立复核通过记录。环境回执修订 2 为 BLOCKED。历史 T01 原版 A 的干净独立工作树已在开发机执行以下构建，五个 Spring Boot 包均通过 ZIP 完整性、启动类和内嵌 common 一致性检查。摘要仅对应这一批本地制品，未传输、未部署，远端重新构建需另记摘要。

```text
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -B -ntp -pl rag-service,auth-service,memory-service,agent-service,listing-master-service -am -DskipTests package

5fe9d25d4e9199e2c103fc38e799354f30711c5f52beb78d6d663d98bdac4e25  rag-service-1.0.0-SNAPSHOT.jar
9ed942ee0590ce7d034bf3b89ac4ec169565667645ad1d76c8375be8961d70d8  auth-service-1.0.0-SNAPSHOT.jar
67acd734fc927c24a64f260560c185e7adc669ab3c13deafc22740d6406c1c82  agent-service-1.0.0-SNAPSHOT.jar
b40bcc7d0698f45972f3309898d52bb985b0d36ffaa5935269d4da1d2528b42f  memory-service-1.0.0-SNAPSHOT.jar
8178b76168c34511a14441c77bb233ed332d5b4f8672a86fdfe8818712757b47  listing-master-service-1.0.0-SNAPSHOT.jar
common 8fabf7e6bb7b1dbb5c3b371485253be84be8f3cd2b9df66f764d36b70e9a2fe4
```

**复现方法**　在干净的专项工作树根目录执行。使用 Java 17 和已备齐依赖的 Maven 缓存。服务源码、依赖配置或账本定义与 A 不同时停止沿用 A 的提交号。只在显式传入核对后的源码 SHA 时导出文件。

```powershell
$source = 'b2b838bb7adfc2950cf6f6fca618a9c596b05bc8'
git diff --exit-code $source -- common rag-service/src/main rag-service/pom.xml nacos/rag-service.yaml sql/migrations/20261012_rag_control.sql pom.xml
if ($LASTEXITCODE -ne 0) {throw 'Baseline mismatch'}
mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am "-Dtest=RagLocalReplayTest,RagMemoryReplayTest" "-Drag.replay.sourceSha=$source" "-Dsurefire.failIfNoSpecifiedTests=false" test
if ($LASTEXITCODE -ne 0) {throw 'Replay failed'}
```

- 测试先造 dev 并验证封存摘要，再向独立 H2 内存库装入 120 行账本，每路各 110 条投影，账本校验并过滤后各 80 条可见。查询使用固定 active 过滤和原请求条件。关键词按小区名匹配，向量使用相反次序，重排使用序号生成固定分。检索、重试、融合、单条账本可见性检查、重排校验与归一化均执行原版代码。
- 两轮各 120 题，顺序、分数、版本、阶段证据、调用次数及账本读数逐题一致。每轮两路各调用 120 次，重排 100 次，H2 统计到 1114 次账本查询。20 道访问限制及异常版本题均为空。两套房合计有三项证据但各自只有两项的反例按 2/3 计。六种检索模式分别覆盖两种失败策略，另测单路瞬断、向量不可用、重排超时和账本不可用。
- 另按 dev/compatibility.json 复现 dev-same-11 的 24 个组合（6 模式 × 2 失败策略 × 2 授权配置）。进程内调用原版 RagRetrievalRpcServiceImpl、RagAccessControl 和真实签名校验，身份服务由临时密钥签名的本地应答代替。两种授权策略的结果及账本读取与固定 active 过滤一致。旧版每次成功检索解析身份 2 次，版本授权本地验证证明，不请求身份服务。签名后改正文、过期请求均在查账本前拒绝，旧版检索后复验时账号停用也拒绝返回。组合与拒绝场景由 RagLocalReplayTest 断言，不计入 120 题的调用统计，未经过 Dubbo 网络。
- 结果位于 `rag-service/target/rag-replay/offline-*/`。两份 round 文件保留独立耗时与阶段统计，三份 offline 文件可直接交给离线评分器。RECALL 取本组未截断的融合后重排输入，RERANK 取重排结果，RETURN 取实际公开结果。未执行领域回查。summary.json 中的覆盖和排序数值只用于检查计分链路。
- 以上记录不能用于推断真实召回效果、数据库性能、模型成本或剩余时限。T05-DEV 仍需真实双路、模型、账本与两轮报告；T05-LIVE 另需真实授权、记忆许可及领域回查等兼容场景、完整物理预算和同条件回放，两者均需独立测试授权。

### T05 数量边界和记忆许可补充回放（OFFLINE_ONLY）

上节命令同时运行两组兼容回放。先生成并审计开发组，再按开发组的兼容案例构造内存样本。只读仓库空间模板，双路使用固定投影，账本使用独立 H2。样本、凭据和计数与每轮 120 题隔离。结果见 Maven 的两份测试报告，不能用房源质量报告代替。

| 入口 | 本地核对项 | 判断依据 |
| --- | --- | --- |
| 房源双路 | 每路 1、重排 1、输出 1，以及每路 500、重排 500、输出 200，另测空池 | 两种授权下签名请求可执行，空池不重排。上限只验证请求可接受，不代表已返回 200 条 |
| 房源非法数量 | 单路和双路分别传入 501，输出 0，或两路各 2 却申请重排 5 | 原版检索服务拒绝，返回 `INVALID_ARGUMENT`，无新增账本读取 |
| `memory.preference` | 用户 7 读取自己的有效偏好，用户 8 申请读取用户 7 的偏好 | 两种授权下只允许本人有效正文进入重排。跨主体在召回和读取账本前被拒绝 |
| `memory.constraint` | 确认旧空间不使用候选许可 | 作为对照，许可回调次数必须为 0，不能记录为许可故障通过 |
| `memory.v2.preference-history.marketing.marketing-agent` | 六条合成记录，排除跨主体、跨领域、跨助手和失效记录后剩余两条。模拟部分许可、全部撤回、许可服务不可用及返回池外编号 | 许可请求须绑定原查询与两条候选的版本和摘要。只让获准正文进入重排和最终结果。许可异常在两种失败策略下均返回 `DEPENDENCY_UNAVAILABLE` |

**真实提测注意事项**　见 KI-413、LR-543。封存的 `auth/grant-down` 指向旧约束空间。保持原文件和校验值不变，真实执行时须分别记录旧空间对照和私有空间故障，核实许可回调实际发生，禁止将未触发回调的结果算作故障通过。模拟许可没有验证真实 Memory 服务、Dubbo 网络或线上权限撤销。

### 2026-12-30　r01 Compose 候选实测补记

冻结 A 仍为 b2b838bb，T05-LIVE 仍阻塞。[实测清单](../../../docs/rag-t05-live-compose.md)记录五服务和网关重建、真实双路联调及会话失效。23 道开发题和 1 个独立正例不计正式回放。候选重新核定、R04、完整四阶段、私有入口故障证据和物理预算缺项仍须补齐。

### 2026-12-30　追加领域和私有许可复核

[故障与模型计量](../../../docs/rag-t05-live-compose.md)记录真源回查断连、会话撤销和补检段回放，以及专用 Dubbo 下两种策略共八例。房源侧 166 次，私有成功批次 14 次，首次缺回执的固定探针按两次占额。未改变冻结 A、授权分组和停止条件。常驻私有路径保持关闭，R04 PARTIAL，物理预算未冻结，正式回放 0/4。

下午只读核验命令及证据见[重验说明](../../../docs/rag-t05-live-compose.md#只读重验)。当前现场与本轮回执一致，正式对照仍未放行。

### 2026-12-30　千问带数据重启候选

[5 道题和私有许可回执](../../../docs/rag-t05-qwen-restart.md)使用独立候选 6af7f08b，组装源码摘要 c9ee5e30，镜像 1fa927ae。保留 5 条旧版和 5 条单路滞后。候选仅对已逐条验证的千问房源账本开放只读检查，私有进程使用临时 H2 账本。28 次模型 HTTP 派发仅计入这次诊断，统计包含就绪探测。R04 PARTIAL，未冻结物理预算，正式回放 0/4。冻结 A 仍为 b2b838bb，DEV 和封存分组、逐题严格门槛、回放和停止条件不变。

### 2026-12-30 晚　逐请求观测，预算待核定

沿用候选 6af7f08b 和原镜像。冻结 A b2b838bb、两种授权各两轮 120 题、证据和停止门槛保持不变。[计量记录](../../../docs/rag-t05-physical.md)和[脱敏回执](../../../docs/rag-t05-physical-evidence.json)只锁定串行开发样本。22 次请求计得 3,008 次业务 SQL、264 次 Dubbo 调用、84 次任务尝试，未观察到额外重试。早期外发关联、首题 Milvus 差值、分路候选、传输重试及并发容量未完整取证。不得以观测峰值替代预算，候选 REVIEW_REQUIRED，R04 PARTIAL，正式回放 0/4。

### 2026-12-31　传输与重试观测，正式预算保持未核定

[真实连接、故障和双请求记录](../../../docs/rag-t05-transport.md)沿用候选 6af7f08b。17 次混合检索与独立关键词故障分别记账。首次和连续丢失各有一次应用重试，超时触发取消。两个请求真实重叠，模型发送仍串行。单请求观测峰值及共享窗口总值仅作为诊断证据。冻结 A b2b838bb、两种授权各两轮 120 题、四阶段、停止和复验规则保持。R04 PARTIAL，正式回放 0/4。
