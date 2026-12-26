# 房源自部署双模型接入与切换验证

2026-12-26 已用本地替身验证双模型切换、带数据重启、异常中断恢复和单路补偿，真实模型待部署。默认实例仍使用原配置和 33 个空间。新模式只供独立的 `listing.knowledge` 实例联调，启动时同时选择 Embedding 与重排服务。不会在线改地址、发布 Nacos、自动建库建索引或替其他空间切换模型。

## 1　先用本地替身复核

从仓库根目录用 Java 17 执行。依赖缓存齐全时可加 `-o`。用例读取受管配置模板，通过内存 HTTP 响应、H2 和 Milvus SDK 替身完成两轮、切换、异常和回退。无需密钥或真实服务。

```powershell
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=SelfHostedModelsTest,ListingModelSwitchTest,ListingRestartTest,ListingRecoveryTest,ListingProjectionTest" test
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am package
$jar = 'rag-service/target/rag-service-1.0.0-SNAPSHOT.jar'
```

集成用例覆盖原配置的 33 个空间、候选隔离、实际 Spring AI 写入与检索代码、查询关联和回退。重启用例在同一 H2 库里保留 34 条文档控制记录，其中 1 条为删除状态。关闭并重建 Spring 上下文后，核实跨页核对、重复提交、下一版写入及再次重启。另用 ES 和 Milvus 协议响应复核完整投影和向量。未写入实库、回放业务题或测量召回和重排质量。

## 2　登记服务并离线预检

将[示例清单](examples/rag-listing-self-hosted.yml)复制到仓库外的受管位置。填写两个实际地址、模型名、精确制品版本、精度、向量维度和网段。每个地址均须通过 HTTPS 证书和现有出口校验。私网域名需在允许列表内，且各自配置实际私网 CIDR。示例的主机和地址只作说明。不要向共享环境发布这份覆盖配置。

| 项目 | 约定 |
| --- | --- |
| Embedding | `POST /v1/embeddings`。请求含 `model`、文本数组 `input` 和 `encoding_format=float`。响应须回显 `model`，`data` 每项含整数 `index` 和数值数组 `embedding` |
| 向量 | 按下标还原每条 float32 向量，维度逐条核对，有限且 L2 范数与 1 相差不超过 0.001。仅用 COSINE。该容差只校验单位长度，两轮摘要仍逐位相等 |
| 重排 | `POST /v1/rerank`。请求含 `model`、`query`、`documents`、全池 `top_n`、`return_documents=false`。响应须回显 `model`，`results` 每项含整数 `index` 与 0 到 1 的有限数值 `relevance_score` |
| 共同约束 | 每个输入位置恰好返回一次，下标从 0 开始。仅接受 HTTP 200，单次响应最多 16 MiB。不接收 logit、不补齐、不传字符串分数。若服务不回显模型名，先让受管网关按实际服务身份返回 |
| 制品登记 | 分别注入 `RAG_LISTING_EMBEDDING_ARTIFACT_SHA256`、`RAG_LISTING_RERANK_ARTIFACT_SHA256`，取各模型实际不可变制品清单的 64 位小写十六进制摘要 |
| 推理登记 | 分别注入 `RAG_LISTING_EMBEDDING_INFERENCE_SHA256`、`RAG_LISTING_RERANK_INFERENCE_SHA256`，取各自冻结的推理配置文件摘要。留存分词与截断、池化、输入前缀、精度、批处理、运行时和确定性设置等实际配置 |
| 密钥 | 仅真实探测及候选实例需要 `RAG_LISTING_EMBEDDING_API_KEY` 与 `RAG_LISTING_RERANK_API_KEY`，分别发给对应服务。不要将密钥写进清单或命令行。不得沿用硅基流动密钥或专用探测预算文件 |

```powershell
$manifest = 'D:/managed/rag-listing-self-hosted.yml'
java -jar $jar --listing-model-check=plan $manifest
```

`plan` 只读取独立清单和环境，计算组合标识 `pair`、向量版本、维度、评分版本及目标集合和索引。无网络和数据库访问。改变制品或推理配置会改变该模型版本。只改重排不会改变向量版本。地址变化会使旧组合确认失效，轮换密钥不改变数值版本。服务回显的模型名无法独立证明制品摘要，应另行核对部署台账。

## 3　模型部署后做两轮合成探测

仅在两个目标、固定合成文本外发和调用额度均获确认后执行。核对上一步全部输出，再把本次的 `pair` 传给命令。重读清单后若组合不符，发送前即停止。命令只装配受管 HTTP 客户端，不启动业务服务。

```powershell
$pair = Read-Host '输入已核对的 pair'
java -jar $jar --listing-model-check=probe $manifest $pair
```

每轮先用 3 条固定合成文本批量向量化，再用其中 1 条查询与 2 条文档重排。两轮串行共 4 个应用请求，单次分别限时 5 秒、8 秒，无应用重试。对齐下标后逐条比对向量摘要，并核对候选顺序及每个原分。不会缓存结果、舍入分数或使用相似度容差。

- 退出码 0 且出现 `PROBE_ONLY_OK` 时，留存完整两轮记录及输出的 `RAG_LISTING_VERIFIED_PAIR`。值由组合标识、向量样本摘要和重排样本摘要组成，用于核对部署条件，不具有授权或签名效力。
- 退出码 2、无完整记录、出现 `embeddingRepeat` 或 `rerankRepeat` 时停止。按调用编号核查服务版本和数值，禁止只挑成功轮。离线 `pair` 单独使用无法启动候选。

## 4　独立实例切换与回退

1. 保留原服务、制品、配置和读写水位。对候选进程使用独立网络、端口、凭据和全新资源。用[初始化清单](../docker/mysql/init-manifest.tsv)及[受管执行器](../scripts/deploy/run-init-manifest.sh)准备空的 `bk_rag`，确认第 2790 项 `rag-listing-binding-20261224-v1` 已应用并通过检查。仅在另获授权后创建目标索引和集合。一个实例独占这些资源。
2. 在隔离实例使用[基础配置](../nacos/rag-service.yaml)与同一份覆盖清单，确保覆盖清单优先。仅给候选进程注入上一步完整的 `RAG_LISTING_VERIFIED_PAIR`。保持 Dubbo 注册地址 `N/A`、Nacos 服务发现关闭、增强策略关闭。核对实际生效的地址和权限，禁止接入共享流量。应用不自动从探测结果修改配置。
3. 以有权限的签名管理请求执行空间核验。在原有时限内重新发送合成探针并核对两项数值摘要。检查失效时的能力续检也会实际调用模型，必须另计预算。确认 Milvus 主键、字段、维度、唯一向量索引、完成状态、类型与度量。按管理流程获准建索引后，重建开发投影并逐项核对两路版本、删除标记、内容摘要和水位。就绪仅代表依赖能力，不能代替数据核对。
4. 有条件差异、`embeddingDrift` 或 `rerankDrift`、未绑定的账本或错误索引时，保持候选关闭。停止联调请求，等待在途任务结束，保留现场。将隔离调用方恢复到原进程，核对原模型、原集合、权限及两路水位。候选不会自动向云端重发。

## 5　带数据重启

| `rag.listing-models.ledger-mode` | 适用条件 | 启动及就绪检查 |
| --- | --- | --- |
| `fresh` 或未配置 | 首次装载、新部署条件 | 两张控制表为空，首次核验的 ES 索引和 Milvus 集合均为空 |
| `resume` | 原进程已退出，同一独占环境的已绑定账本 | 非空、全部已应用、模型及物理条件一致，逐条重读双路投影，重启后重新核验模型 |
| `recover` | 同一环境异常中断，存在待处理事件 | 只读检查非空账本，核验后仅供管理重放，始终不接流 |

首次写入文档时，`rag_document_state.listing_binding_sha256` 随事件事务绑定两项模型版本和地址、两项探针摘要、空间、策略、模式版本及物理结构。写向量时从实际模型返回值计算摘要，用 Milvus 强一致查询读回，逐位相符才把 `listing_vector_sha256` 与向量应用水位一起提交。新版本先清除旧向量摘要，删除完成后必须没有向量。迁移只增加可空列，旧数据不会自动取得绑定。

1. **停写并保留现场**。先停增量来源，等两路写入、重试和在途任务结束，确认最新事件和文档皆为 `APPLIED`，停掉原进程与其他写入方。保留原账本、两路数据和已验证的组合确认值。部署环境负责独占，程序没有跨进程租约。
2. **选择续跑**。只在候选实例覆盖清单中将 `ledger-mode` 改成 `resume`，或给原启动命令追加 `--rag.listing-models.ledger-mode=resume`。复查服务、版本、索引及连接目标。只轮换独立密钥不改变绑定。更换模型、推理配置、地址、数值确认或物理结构时用全新独占资源重建。历史云端、早期未绑定以及处于单路滞后的账本均不自动接续。
3. **检查重启记录**。在仓库可供业务与后台任务使用前，程序只读扫描最新事件、内容与载荷散列、删除标记、错误和双路水位。按主键每页 32 条，检查两路结构和实际总数，逐条核对正文、全部元数据及向量摘要。删除键必须两路都不存在。核对前后比较账本水位和物理总数，整体限时 2 分钟。成功输出 `listing-resume`，包含绑定摘要、当前水位摘要、有效文档数、删除数与事件数。此阶段不调用模型。
4. **恢复前再核验**。旧就绪状态不继承。按第 4 节执行获准的签名核验，重新实测固定探针，任一阶段失败都不能用单路降级绕过。确认独占、就绪与水位后再恢复增量。在独立演练中核对同一事件重复提交不新增版本、新版本重新登记向量摘要、再次重启能接续。

遇到 `listingBinding`、`listingWatermark`、`listingEvents`、`listingProjection`、`listingChanged` 或两路数量错误时，保留日志和原始现场。检查部署绑定、事件状态、物理索引可见性和并发写入。程序不会在复核时补标、删数据或自动修复。仅在可证明属于同一部署的未完成写入时执行第 6 节。无法证明一致时回到原可用实例并另建全新候选。

## 6　中断恢复与补偿重放

**先隔离**　停止原进程和上游投递，等在途写入结束。保留两张控制表、两路物理数据及原部署清单，确认没有其他写入者。独占由部署环境保证。沿用相同的模型组合、数值确认及绑定。在候选启动命令追加 `--rag.listing-models.ledger-mode=recover --rag.index.worker.enabled=false`。保留第 4 节的隔离要求，单独确认本次探针、正文调用与索引写入已获授权。启动只检查账本，不调用模型。普通提交、检索、调度、建索引和建集合均不可用。

使用已有的 `RagSpaceAdminRpcService`。调用方须有房源空间的相应权限，每次操作单独签名并带有效用户凭证，管理权由 Auth 核实。隔离环境需提供可达的 Auth 服务，不能以服务身份代替用户。以下请求参数省略签名和凭据。

1. **核验现场**　调用 `inspect(new RagInspectRequest(1, requestId, "listing.knowledge"), …)`。重新探测双模型数值和存储能力，逐页比对有效、删除与滞后记录，核对前后账本及双路总数。仅当记录为 `listing-recovery phase=inspected pending=N`，返回唯一失败项 `LEDGER / SPACE_NOT_READY` 时进入补偿。从本次检查开始算 60 秒，超时或新检查失败均需重新核验。检查本身会消耗模型探针预算。
2. **锁定目标**　从原投递记录或获准的只读账本核对 `latest_event_id`，用签名 `GET_STATUS` 按文档确认最新事件、版本、删除标志、两路水位、错误、次数和下次重试时间。只处理 `ACCEPTED`、`APPLYING`、`RETRY_PENDING`。不要手工修改状态、次数或时间。
3. **逐条补偿**　串行调用 `replay(new RagReplayRequest(1, requestId, "listing.knowledge", latestEventId, null), …)`。拒绝按文档重放、旧版本和同版本别名。只补未确认且到期的后端。已落盘的同版 ES 投影核实后无需重写。无已确认向量摘要时须重新调用 Embedding，强一致读回相符才登记。删除只清理可追溯的旧投影，已删除的键不重建。请求中断时先查状态，重进恢复实例须重新核验。
4. **判断停止条件**　未到期保留退避。失败后按返回的 `nextRetryAt` 等待，重新执行第 1 步。最多重试 5 次，次数耗尽、权限或端点拒绝、参数错误时停止。若发现额外记录、已确认侧缺失、未知版本、向量或绑定不符，同样停止并保留现场。不得用普通重放重置次数。超时任务尚未退出时不接受并发操作。
5. **独立复核**　单条 `APPLIED` 只确认该事件。待办全部处理后重新签名调用 `inspect`，要求出现全量 `listing-resume` 水位记录和 `listing-recovery phase=verified pending=0`。此时管理响应仍为 `ready=false`，唯一失败项为 `SPACE / SPACE_NOT_READY`。停止恢复实例，按第 5 节独立执行 `resume` 并重新探测能力，全部通过后再恢复增量。

本地 `ListingRecoveryTest` 通过 H2 保留数据并重建 Spring 上下文，以替身模拟模型、鉴权与两路存储。覆盖回执丢失、补偿失败后再次中断、删除、并发互斥及复核失败。实际进程强停、真实网络与持久化行为仍需在获准的独占环境验证。

## 7　证据与正式门槛

`listing-model` 用 `call` 关联请求摘要、HTTP 状态、服务返回的请求号摘要（如有）、响应摘要和按输入位置生成的数值摘要。向量按大端 float32，重排原分按大端 float64。服务收到的 `X-Request-ID` 为本次调用号。`listing-vector` 用 `search` 串联 Spring AI 查询和向量调用，记录开始、返回条数或失败。观察范围到同步客户端，不能由此断定 Milvus 已收到失败请求。独立模型探针不查询 Milvus。诊断记录按[运行日志规范](runtime-logging.md)保留，不保存密钥、原始向量、原文或上游错误正文。

[OpenSpec 基线](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md)仍为 T05-DEV 未通过，T05-LIVE 待验。自部署模型接入后须重新登记可比的原版与候选制品、配置、资源、授权和调用预算，按新条件接通真实回放采集，逐次留存模型及 SDK 查询证据。每轮 120 题，两轮独立，逐题完整有序候选必须一致。沿用 D7、硬错误与正式复验规则。原硅基流动执行器及历史记录保持冻结。旧 T23 至 T26 记录不放行此次修改后的服务，质量优化等待自部署模型就绪。
