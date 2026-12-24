# 房源自部署双模型接入与切换验证

2026-12-24 本地联调完成，真实模型待部署。默认实例仍使用原配置和 33 个空间。新模式只供独立的 `listing.knowledge` 实例联调，启动时同时选择 Embedding 与重排服务。不会在线改地址、发布 Nacos、自动建库建索引或替其他空间切换模型。

## 1　先用本地替身复核

从仓库根目录用 Java 17 执行。依赖缓存齐全时可加 `-o`。用例读取受管配置模板，通过内存 HTTP 响应、H2 和 Milvus SDK 替身完成两轮、切换、异常和回退。无需密钥或真实服务。

```powershell
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=SelfHostedModelsTest,ListingModelSwitchTest" test
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am package
$jar = 'rag-service/target/rag-service-1.0.0-SNAPSHOT.jar'
```

本次通过 42 项新增用例。集成用例先按原配置启动，随后验证只注册房源的候选上下文，再重建原配置上下文。检查了文档向量化不携带元数据、实际 Spring AI 搜索参数、原配置的 33 个空间、拒绝旧账本，以及查询关联与失败状态。没有部署实际进程、写入实库、回放业务题或测量召回和重排质量。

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

1. 保留原服务、制品、配置和读写水位。对候选进程使用独立网络、端口、凭据和全新资源。用受管初始化清单及执行器准备空的 `bk_rag`，仅在另获授权后创建目标索引和集合。一个实例独占这些资源。启动仅检查两张控制表是否为空，不能证明其他实例未占用资源。
2. 在隔离实例使用[基础配置](../nacos/rag-service.yaml)与同一份覆盖清单，确保覆盖清单优先。仅给候选进程注入上一步完整的 `RAG_LISTING_VERIFIED_PAIR`。保持 Dubbo 注册地址 `N/A`、Nacos 服务发现关闭、增强策略关闭。核对实际生效的地址和权限，禁止接入共享流量。应用不自动从探测结果修改配置。
3. 以有权限的签名管理请求执行空间核验。在原有时限内重新发送合成探针并核对两项数值摘要。检查失效时的能力续检也会实际调用模型，必须另计预算。确认 Milvus 主键、字段、维度、唯一向量索引、完成状态、类型与度量。按管理流程获准建索引后，重建开发投影并逐项核对两路版本、删除标记、内容摘要和水位。就绪仅代表依赖能力，不能代替数据核对。
4. 有条件差异、`embeddingDrift` 或 `rerankDrift`、旧账本或错误索引时，保持候选关闭。停止联调请求，等待在途任务结束，保留现场。将隔离调用方恢复到原进程，核对原模型、原集合、权限及两路水位。候选不会自动向云端重发。当前不支持带数据重启候选，重做演练使用新的独占空资源，不清空旧账本。

## 5　证据与正式门槛

`listing-model` 用 `call` 关联请求摘要、HTTP 状态、服务返回的请求号摘要（如有）、响应摘要和按输入位置生成的数值摘要。向量按大端 float32，重排原分按大端 float64。服务收到的 `X-Request-ID` 为本次调用号。`listing-vector` 用 `search` 串联 Spring AI 查询和向量调用，记录开始、返回条数或失败。观察范围到同步客户端，不能由此断定 Milvus 已收到失败请求。独立模型探针不查询 Milvus。诊断记录按[运行日志规范](runtime-logging.md)保留，不保存密钥、原始向量、原文或上游错误正文。

[OpenSpec 基线](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md)仍为 T05-DEV 未通过，T05-LIVE 待验。自部署模型接入后须重新登记可比的原版与候选制品、配置、资源、授权和调用预算，按新条件接通真实回放采集，逐次留存模型及 SDK 查询证据。每轮 120 题，两轮独立，逐题完整有序候选必须一致。沿用 D7、硬错误与正式复验规则。原硅基流动执行器及历史记录保持冻结。旧 T23 至 T26 记录不放行此次修改后的服务，质量优化等待自部署模型就绪。
