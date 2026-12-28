# T05-LIVE 房源源数据与投影核对

2026-12-28，独立候选分支 `codex/t05-live-listing-candidate`。**BLOCKED，不能开始正式 LIVE 回放。** 冻结 A 仍为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`。本次只读历史 DEV 归档、本机 Docker 清单与官方接口说明，使用离线构建、H2 和合成源。没有发起模型请求、启动服务、建共享资源、写入远端业务数据或重跑 DEV。没有变更 T05、T13、T17 的验收状态。

## 编号来自哪里

[原始生成器](../rag-service/src/test/java/com/bkanent/rag/evaluation/RagDataset.java)用 `539010000 + 10 × i + slot` 生成开发组稳定编号，i 从 0 到 19，slot 从 0 到 5。`Home` 提供源字段，`corpus` 决定 UPSERT 与 DELETE 历史。源导出只在该步骤收集数据。每个编号关联 `listing:<编号>`，再经 `ProjectionCodec.physicalId` 生成存储键。投影修订取自事件序列，不代填 listing_info.version、经纪人、所有人、签约信息、OCR 或其他缺失事实。

评测方单独保留原 `dev/queries.json` 的 grades、facts、forbidden 和题面 request。20 个 dev-access 样本都是 EXCLUDE，grades 为空，每题 facts 中一个 FORBIDDEN 对象、forbidden 中两个禁入对象。**编号是要验证排除的对象，不能作正向答案。** 原始 request.filters 已有 listingId EQ 字符串，逐题与独立证据交叉核对。测试不从答案拼装条件，不改业务 DTO，不用模型、向量或命中反推任何真值。Embedding 只接收文本与模型参数。

| 题号 | 被测 listingId，依题序 | 当前源记录 | 账本目标 | ES / Milvus 物理修订 |
|---|---|---|---|---|
| 0–4 | 539010004、539010014、539010024、539010034、539010044 | 售出、下架交替，5 条 | 1 | 1 / 1 |
| 5–9 | 539010055、539010065、539010075、539010085、539010095 | 5 个删除标记 | 2 | 均无文档 |
| 10–14 | 539010105、539010115、539010125、539010135、539010145 | 5 条新版 | 2 | 1 / 1 |
| 15–19 | 539010155、539010165、539010175、539010185、539010195 | 5 条新版 | 2 | 2 / 1 |

表中源记录来自本地合成历史，水位来自 T06 确定性清单与历史 DEV 装载校验。**全部 120 个 ID 在正式库的实存状态均未知。** 未经授权未启动已停止的 `bk-rag-dev-r01-t05-qwen03`。当前运行的 r01 开发项目与该归档及正式目标各自独立。

| 全集分组 | 本地业务字段与状态 | 历史 DEV 装载时的对应水位 | 正式环境 |
|---|---|---|---|
| slot 0–3 | 80 条 ON_SALE | 80 条双路 1，账本已应用 | 待实测 |
| slot 4 | 10 条 SOLD、10 条 OFFLINE | 20 条双路 1，账本已应用，状态限制仍生效 | 待实测 |
| slot 5，i=0–9 | 5 条撤回、5 条删除，均无当前有效行 | 10 条账本墓碑 2，双路无文档 | 待实测 |
| slot 5，i=10–14 | 5 条新版 ON_SALE | 旧版双路 1，目标 2，ACCEPTED | 待实测 |
| slot 5，i=15–19 | 5 条新版 ON_SALE | ES 2，Milvus 物理 1，账本向量确认值 0，RETRY_PENDING | 待实测 |

历史证据来自 `runtime-logs/diagnostics/2026-12-27/qwen-t05-03/`。reports/loaded.json 与 verify-loaded.json 均为 120 个对象、双路各 110、已应用 100、墓碑 10、滞后 5、旧版 5。回放工具 `6dd1d22e` 的 RagBaselineFlow.inspect 在记录汇总前逐条核对账本及两路完整的 ID、版本和摘要映射。归档未保留独立可重新查库的逐行快照，表中编号按冻结夹具关联。reports/provenance.json 明确 Auth 为替身，DOMAIN 未实测。受管账本中有记录不能证明 Listing 业务库中已有相应真源。

## 断点与本地验证

1. **题面到业务入口，KI-440。** 原 Agent 与 Listing 查询 DTO 均无精确编号字段。原版与候选从各自五个 JAR 加载实际类和内嵌公共契约，均为 100 题进程内签名映射一致、10 题 AND 顺序变化、20 题不可表达。未删条件或添加新 RPC，派发为零。需要单独评审可无损表达原始过滤的业务路径。
2. **源到领域。** [源夹具](../rag-service/src/test/java/com/bkanent/rag/evaluation/RagLiveSourceIT.java)将 listing/source.json 与 evaluation 独立存放。[Listing 对照](../listing-master-service/src/test/java/com/bkanent/listing/rag/ListingLiveFixtureIT.java)只接受固定源摘要，保留空值、面积和万元价格精度。实际调用 ListingConverter、ListingKnowledgeDocumentAssembler、ListingRagOutbox，在两套 H2 表中独立产生事件。合成源字段路径的 130 个 UPSERT 与 10 个 DELETE 逐个匹配 T06。出站事件号和时间每次新建，按编号、修订、操作、状态、正文和属性规范摘要关联。
3. **业务存取到投影，KI-441。** 对照组提取受管初始化及 `20261202_listing_correction.sql` 中有关列定义，内存模拟当前表。源中面积 70 和总价 350.0000 存取后为 70.00 和 350.000000。数值相等，组装正文不同。源未提供 ocrStatus，表默认 PENDING 进入投影属性。130 个 UPSERT 摘要均不同，10 个 DELETE 仍相同。禁止去尾零、补写默认属性或把差异当成相同。真实 MySQL、JDBC 和实际迁移状态待查。若确认需改变数据表示或制品，须单独重核基线。
4. **回查与物理映射。** 以 120 个首版提示验证原 ListingRagFacade，只返回 80 条有效同版真源。使用临时身份、召回和 Mapper 替身，Mapper 执行 H2 的状态及删除筛选，未覆盖真实签约排除 SQL。版本不符、下架和墓碑均被排除。[投影核对](../rag-service/src/test/java/com/bkanent/rag/evaluation/RagLiveProjectionIT.java)逐事件核对来源、修订、摘要，调用 ProjectionCodec 模拟两路编解码。预期水位文件不代表真实读数。
5. **正式验收仍缺** R04 READY、独占资源及恢复点、服务身份、两种授权与外发费用许可、空账本与索引授权、真实 Auth/Listing/Memory 私有许可和故障路径。私有偏好仍固定 STRICT，ALLOW_DEGRADED 缺真实业务入口。还缺同条件每种授权各两轮 120 题、每轮前后水位、RECALL/RERANK/RETURN/DOMAIN 原始证据与物理预算。RETURN 取 RAG 出口，DOMAIN 取最后一次业务回查。数值漂移、授权或版本错配仍停止。无召回质量、重排质量或上线结论。

## 候选制品与千问

[候选生成器](../scripts/verification/t05_live_candidate.py)从 A 的 git archive 取源码，只按清单引入受管模型、装配、通信、存储与账本支持、部署配置及测试。H2 账本计数器适配按列读取，原断言保留。候选源码 SHA-256 是按相对路径和文件摘要计算的构建输入指纹，与 Git 提交号分别记录。A 原有检索、融合、排序校验、授权及业务契约没有被替换。下表类文件逐项与同机 A 对照。RAG 范围限 retrieval、rpc、RerankValidator 和 RagAccessControl，其他四服务是 com/bkanent 下全部应用类。common 另比 567 个类，合计 1,599 个一致。相同字节不能代替实际授权和故障验收。

| 对象 | SHA-256 | 一致类数 |
|---|---|---:|
| 候选源码 | `493cae0d03c63cae2556320407e162d5bfe46ab226ca92f4cc19b62b056f42a3` | |
| Agent JAR | `fe06a41f175252cfb5d9ddb1238bca50a131cae7e548f3b981cabe8c4ad06bd6` | 343 |
| Auth JAR | `552cf62f7cee2806cd8769535e6baebc7ac1b3ca542bceb3c3ee9da9c3165d4b` | 131 |
| Listing JAR | `a5250c4d48331bd21e7b0e5c7b9267766d678ff7c9e6fcd9608d61c3d31fbd78` | 439 |
| Memory JAR | `f45a5fce14aad9abcac83f977584cb270b0235c3eeec2ebb312ba6a586c4ca2d` | 102 |
| RAG JAR | `fda64ade015e4e8cf50e468cf327585967de1e21dd7aca91a70c32b1c072d728` | 17 |
| 独立 RAG Nacos 模板 | `07ba5a9e082beefdca56b01c9321b8235acbb874305329f0c0a98b28da11a130` | |
| 旧授权 fresh 部署计划 | `37c6075b90eed5aaa51492b3ddeeaef8c23a59d71befa6eee5f03d2cca27433d` | |
| 旧授权 resume 部署计划 | `5a26a3bcae0794b9d6775778e6a2b1a47e9ba272eedeba3d43706711327ecbf2` | |
| 版本化 resume 部署计划 | `d4fcc895d0f941fd81e2c752be9c94d83bdb1782dbe8cefb4c73746a8cd2fb67` | |

本次部署计划仅在隔离目录用占位变量执行 Compose config。独立项目、内部网络与受管 ES 子网、无宿主端口、项目专属卷、五服务加九个依赖及配置初始化，只有 RAG 挂接额外出口。检测时未发现同名容器项目、卷、网络及重叠 Docker 子网。未验证外部路由、出口防火墙、专用身份、镜像、实库权限、实际 Nacos、注册及资源余量。不得直接启动。构建时间等会影响 JAR 和计划摘要。

沿用现有受管客户端。[百炼向量接口](https://help.aliyun.com/zh/model-studio/text-embedding-synchronous-api/)配置 qwen3.7-text-embedding、2560 维、Base64、每批最多 20 条。按下标恢复顺序，严格校验编码、长度、小端 float32、有限值和单位向量，拒绝 float 回退。旧配置默认仍为 float-1024。[百炼重排接口](https://help.aliyun.com/zh/model-studio/text-rerank-api)沿用 qwen3.7-text-rerank 的下标与分数绑定。离线计划有 33 个独立目标。历史日志按 callId 关联 623 条 2560 维向量独立解析摘要和 419 条重排分数摘要。未保存原始响应的记录不能重解码。本次协议验证用模拟响应。模型组合、双轮确认值、独立索引、集合及账本不能跨配置复用。

## 复验

使用 Java 17、Maven、Python 3.11 以上及 PyYAML、Docker Compose。仅使用开发组。下列目录必须是本轮新目录。先按[原版预检](rag-t05-live-preflight.md)准备干净的原版工作树 `$original` 和其只读清点 `$logs/inventory.json`。清点阻塞不影响离线核对。在仓库根目录依次执行命令，任何构建或测试失败均停查。

```powershell
$root = (Get-Location).Path
$case = "$root/.work/$(Get-Date -Format yyyy-MM-dd)/live-source-$([guid]::NewGuid().ToString('N'))"
$c = "$case/candidate"
$data = "$case/data"
$archive = "$root/runtime-logs/diagnostics/2026-12-27/qwen-t05-03"
$opts = @('-gs','.mvn-settings.xml','-s','.mvn-settings.xml','-o','-B','-ntp','-am','-Dsurefire.failIfNoSpecifiedTests=false')
python -I -B scripts/verification/t05_live_candidate.py prepare --out $c
mvn @opts -pl rag-service "-Dtest=RagLiveSourceIT" "-Drag.live.fixture=$data" "-Drag.t05.archive=$archive" test
Push-Location $c
try {
    mvn @opts -pl rag-service,auth-service,listing-master-service,memory-service,agent-service "-Dtest=*Rag*Test,ListingMilvusServiceTest,AgentControllerQueryTest,ListingLiveFixtureIT" "-Drag.live.listing=$data/listing" package
} finally { Pop-Location }
python -I -B scripts/verification/t05_live_candidate.py inventory --out $c
mvn @opts -pl rag-service "-Dtest=*Test,RagDevDefaultPathIT,RagLiveEntryIT,RagLiveCandidateIT,RagLiveProjectionIT" "-Drag.t05.archive=$archive" "-Drag.live.fixture=$data" "-Drag.live.original=$original" "-Drag.live.inventory=$logs/inventory.json" "-Drag.live.candidate=$c" "-Drag.live.result=$logs/frozen-entry.json" "-Drag.live.candidateResult=$logs/candidate-entry.json" package
python -I -B scripts/verification/test_t05_live_preflight.py
python -I -B scripts/verification/test_t05_live_plan.py
python -I -B scripts/verification/t05_live_plan.py --candidate $c --project bk-rag-live-check --subnet 172.30.76.0/24 --auth legacy --ledger fresh --check-empty-engine-scope
java -jar "$c/rag-service/target/rag-service-1.0.0-SNAPSHOT.jar" --rag-model-check=plan "$c/docs/examples/rag-qwen-live.yml" "$c/bk-rag-live-check-nacos/rag-service.yaml"
```

另用 `--ledger resume` 分别选 legacy 和 versioned 展开续跑计划，去掉首次空资源检查。清单核对了 274 项 SQL 及其检查文件。候选五模块关联套件 510 项，509 通过，需专用 MySQL 的 MemoryRagOutboxMySqlTest 跳过。当前分支 common 和 RAG 999 项、源导出 1 项、独立 Listing 定向回归 13 项、Python 7 项通过。归档位于 `runtime-logs/diagnostics/2026-12-28/ki440/`，包含评测方 exclude.json、expected-routes.json、源绑定、逐事件摘要、候选清单与阻塞回执。原 DEV 清单摘要 `56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277`，原 DEV 执行摘要 `08a5ca189128421c4149356eaa3c23031910b6bbf0bc395970edc184e78cc90e`，源字段文件摘要 `c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc`。
