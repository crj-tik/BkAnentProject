# T14～T16 房源检索开发验收

2026-12-28，三个工作包按[各自的直接依赖](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md)通过开发验收。前置为 [T07～T12](rag-t07-t12-dev.md)。本次使用合成开发组、隔离替身和[千问第三次 T05-DEV](rag-t05-dev-r01-qwen03.md)的本机归档。没有新模型请求，没有读取首验组或备用组，未改变默认开关、模型、质量阈值或 RPC 契约。

## T14 查询计划

前置 T07、T08、T10。用 `RagListingQueryTest` 在 14 种关键词额度、14 种向量额度、两种目标数和四个返回上限位置上执行 1,568 次对照。每组分别构造首轮版和补检版，要求首轮完全相同。逐路核对原句、各分支及预留之和等于该路请求量。两路首轮合计必须容纳返回上限。极小额度无法同时拆分时保留原句。

| 三因素请求的关键词、向量、返回上限 | 关键词的原句 / 各因素 / 预留 | 向量的原句 / 各因素 / 预留 |
|---|---|---|
| 100、100、5 | 45 / 15 × 3 / 10 | 45 / 15 × 3 / 10 |
| 101、53、5 | 46 / 15 × 3 / 10 | 27 / 7 × 3 / 5 |
| 100、100、199 | 55 / 15 × 3 / 0 | 55 / 15 × 3 / 0 |
| 7、100、5 | 4 / 1 × 3 / 0 | 55 / 15 × 3 / 0 |

只有两路都能预留且不挤占返回池时才预留。首轮版不使用预留。单路、无重排、允许降级、非房源、低置信、时间或并发不足均不分解。每条派生查询复用原请求的强制过滤和用户过滤。单路请求不会补出未启用的路。

## T15 固定原句双路调度

前置 T09、T10、T11。单独组合 `batch-v1` 和 `fixed-v1`，原句每路派发一次逻辑请求。检查开关、授权、候选、有限等待、文本额度及重试，不依赖多因素策略。

- `RagListingDispatcherTest` 在首个结果确实入队后才放行另一路，分别覆盖关键词先到、向量先到。注入向量瞬时故障时关键词尝试 1 次、向量尝试 2 次，预扣仍各 2 个候选。验证满载、第二路提交失败、排队到期、取消及迟到任务实际退出才归还名额。
- `RagFixedListingFlowTest` 固定两路返回快照。关键词旧版未获许可、向量新版通过时只保留新版和真实向量原分。同 ID 同版两路均通过时保留两路原分。错误路别或缺少路内原分时中止，账本许可缺项、多项、空值或整批错误时不重排，不退回单查。
- `RagListingBudgetTest` 核对 `listingDispatch` 内的 `byBranch`。按派发顺序从 0 编号，记录是否补检、两路限额与尝试次数。失败和取消保留当前分支计数。DEBUG 的 `listingBranch` 提供原始和复核后命中数。尝试计至适配器边界，SDK 内部物理发包量仍待 T05-LIVE。

## T16 归并与截断

前置 T11、T12。`RagListingMergeTest` 和 `RagListingFactorsTest` 使用模拟命中。先按账本判定剔除不可用版本，再按原句优先、因素轮转归并。每路同一文档只占一个名次。原句命中 2 分的文档再次命中 90 分，仍保留 2 分。RRF 的 k 为 17、权重为 2 和 0.5 时，关键词第一、向量第四的融合分逐项核为 `2/18 + 0.5/21`。交换两路返回顺序后，公开候选列表及其全部字段一致。

一次原句重排收到完整的 6 条候选，返回上限为 5。截断前检查身份、版本、正文、元数据、路别、原分、融合分、语义分、评分版本和顺序。漏项、重复、换文档、改原分、乱序或没有语义分均整次拒绝。验证公开元数据仅保留可返回字段，响应及候选字段清单未增加分支或证据信息。

| 同一房源三因素样例 | 复核后 | 重排输入 | 公开返回 |
|---|---|---|---|
| 唯一完整房源重排第六，返回前五 | 3/3 | 3/3 | 2/3 |
| 融合上限为 1，完整房源未进入重排 | 3/3 | 2/3 | 2/3 |

`listingEvidence` 的三段覆盖只用于归因。覆盖不改变语义分，不触发重排后补查。

## 联调与复跑

`RagListingFlowTest` 用旧授权和版本化授权分别运行 120 题，另核对每种授权的 12 种检索模式与失败策略组合。每组原版逐条读取 1,114 次，独立批读和固定调度均为 110 次，候选一致。多因素首轮每组同一房源 20 题、独立目标 20 题、原路径 80 题。使用签名及 RPC 编解码，存储和模型响应由本地替身提供。

`RagDevDefaultPathIT` 对两种授权各两轮的 480 条既有轨迹校验摘要，执行默认关闭 480 次、错误配置 480 次、未入选 320 次，共 1,280 次离线对照。只用于原路径防回归。T05-LIVE 未通过，T13 的正式 A/B 和 T17 的首轮对照均未开始。召回和重排质量留待自部署模型后评估。

在仓库根目录执行。最后一组 Maven 测试要求本机具备同一份归档，缺失或摘要不符会失败。

```powershell
$archive = (Resolve-Path -LiteralPath 'runtime-logs/diagnostics/2026-12-27/qwen-t05-03').Path
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am -o -B -ntp "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=RagListing*Test,RagFixedListingFlowTest,RagHitVisibilityTest,RrfFusionTest,RagRetrievalServiceTest,RerankValidatorTest,RagIndexLifecycleTest,RagRpcBoundaryTest,RagAccessControlTest,SpringAiMilvusDocumentStoreTest,ElasticsearchProjectionStoreTest" test
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am -o -B -ntp "-Drag.t05.archive=$archive" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=*Test,RagDevDefaultPathIT" test
openspec validate upgrade-isolated-rag-retrieval --strict --no-interactive
```

两组测试均无失败、错误或跳过。专项包含在模块回归内，不重复计数。本机日志位于 `runtime-logs/sessions/2026-12-28/dev-t14-16/`。

| 日志 | 结果 | SHA-256 |
|---|---|---|
| `confirmed.log` | 专项 221 项 | `0ce85a3fed881745bbae1416efd868a27820a99c142676cfa0d4393d7a3ff855` |
| `verified.log` | common 214 项、rag-service 765 项 | `b4ab24c74180f8d3945b8ee67231a309812579edb58f6eebeb9fd8b546cda118` |
