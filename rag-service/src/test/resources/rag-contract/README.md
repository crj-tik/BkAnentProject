# RAG 业务边界黄金样本 v1

`business-v1.json` 的 `source=OFFLINE_CONTRACT` 表示**给定输入、当前真源与故障下的预期**，不是某轮检索的实测输出。类路径为 `/rag-contract/business-v1.json`；用 JSON Pointer `/cases/<id>/input`、`/cases/<id>/expected` 定位。数组顺序有意义；对象键顺序不作为签名依据，签名使用 common 的 `RagCanonicalHash`。额外的观察字段不进入业务 DTO。每轮另记该 JSON 的文件 SHA-256（LF 原始字节，不是 Git blob OID）、开发组 manifest SHA-256、制品版本和独立 runId。

| 用例 ID | 输入、观察点与判定 |
|---|---|
| `agent.listing`、`agent.memory` | 分别解码 `RagListingSearchRequest`、`MemoryRagSearchRequest`；验 `agent-service` 的 USER/SEARCH 信封，受众为对应领域而非 RAG。离线调用的是 common 领域接口替身，不是 Agent JVM。 |
| `listing.request`、`listing.*Counts`、`listing.*Overflow` | 以 `agent.listing` 和 `dev-filter-0` 核对首次 `RagSearchRequest`。硬过滤含字段、顺序、类型、上下界和万元单位；两路各不超过 500，最终不超过 200 且不超过两路之和。开发题过滤集合与域相同，不擅自重排域签名入参。 |
| `listing.readback`、`listing.filteredReadback` | `returnIds` 指向 dev 合成投影；`current` 是**独立的领域当前行**（`revision` 和真实 `ListingDTO`）。按原候选顺序核对最终 `RagListingSearchResponse.matches`、安全候选和上下文；旧修订、非在售、硬过滤不匹配及缺失行不保留。回查重建内容，不复制 RETURN 或从标注补证据。|
| `auth.legacy`、`auth.versioned`、`auth.tampered`、`auth.expired`、`auth.withdrawn` | 同一开发题经真实 RAG RPC 校验。旧协议带临时凭据并两次解析；版本证明不转发 bearer、零回调。篡改、过期、调用中撤回按 `expected.error` 拒绝，失败不返回候选。模拟的是 Auth 的发证/解析方，不是生产 Auth。 |
| `memory.partial`、`memory.withdrawn`、`memory.wrongRequest`、`memory.outsidePool`、`memory.unavailable` | `/privateMemory` 给出原请求模板、主体、域、助手和两条同主合成来源。`input.readable` 为许可时的可读来源（非标准排名）；`fault` 只修改回执或注入不可用。核对含版本/哈希的有序引用、签名、请求号、实际重排输入和返回来源。部分许可只放行 `a`，全撤回不重排；错绑请求号、池外 ID 和不可用在两种失败策略下都拒绝。`memory.constraint` 仅作零许可回调对照。 |

## 开发与 LIVE 共用什么

- `RagBusinessContract.load()` 读取版本与来源；`input(id)`、`expected(id)` 分开读，`dto(node, 类型.class)` 直接解码 common DTO。`RagReplayFixture` 初始化时用 `RagDatasetAudit.audit(root, "dev")` 对照既有冻结 `PINS` 和各文件 SHA；不读取封存组。独立采集器也需先完成同一开发组审计，不另存一套预期摘要。
- **开发替身**：`RagBusinessContract.searchListing(request, spaces, retrieval, versioned, currentRows)` 以原 `RagRetrievalRpcServiceImpl`、`RagAccessControl` 和真实签名执行；调用者注入 `RagRetrievalService`（自行选择检索后端），在 RPC 返回后才读取 `currentRows`。`listingRequest`、`readback` 亦可单独接入已取得授权的检索入口。此替身面向合成 BROKER 7。`listing.expandOnce` 与 `listing.noExpansionBudget` 分别验证满池回查不足时仅补一次、预算已耗尽时不补；第二批使用新请求号、重新签名和回查，最终截到原始 topK。只给 `readback` 单批数据而又需要补取时会明确拒绝，不把中间结果当成最终 DOMAIN。正式复核仍须换回原版 `ListingRagFacade`。`memoryAuthorizer(callback, temporaryKey)` 可注入真实 `RagRetrievalService` 的 `CandidateAuthorizer`：只换 `RagCandidateAuthorizationRpcService`，出站签名、请求号和子集校验仍用生产适配器。离线测试演示如何校验 scope 与回调、接入真源许可替身、观察实际重排入参。
- **LIVE 换接**：另行获准后，用原 Agent/Listing/Memory/Auth 制品和运行时签发的凭据发起请求，换掉上述调用方、回查表和许可回调。用例 ID/开发题号与每次新 RPC requestId 单独关联，不复用固定时间、签名或测试密钥。`assertListing(expected, observedDomainResponse)` 对照**实际领域响应**；`assertMemory(expected, error, steps, rerankSources, returnSources)` 要求从真实回调、重排入参和最终响应分别采集，不能从最终响应推断前两项。不得把 `expected` 当作替身输出，不记录 token、签名、密钥或未授权正文。缺采集点标未测；契约用例不代替 LIVE 全部 120 题的独立回放、补取和物理预算。
- 离线 `RagBusinessContractTest`、`RagMemoryReplayTest` 与已有 `RagLocalReplayTest`、`RagOfflineScoreTest` 可一起选跑。在**干净工作树**仓库根目录执行 `mvn -o -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am "-Dtest=RagBusinessContractTest,RagMemoryReplayTest,RagLocalReplayTest,RagOfflineScoreTest" -Dsurefire.failIfNoSpecifiedTests=false test`（需本地依赖齐备）。有禁止读取的额外测试源时，不应跑默认 `testCompile`；白名单编译指定源后单独运行 Maven 的 `testResources`、`surefire:test`。本组只用 H2/合成输入，不代表运行过真实 ES、Milvus、MySQL、模型或 Dubbo 链路，也不产生 T05-DEV/LIVE 通过回执。
