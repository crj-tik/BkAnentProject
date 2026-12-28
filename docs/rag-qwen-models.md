# 千问双模型接入与回退

2026-12-27 [第二次实测](rag-t05-dev-r01-qwen02.md)在版本化授权第二轮第 77 题复现同请求向量变化。原始响应数值已变化，客户端两条独立解析结果相符。本地已在 Milvus 派发前自动停止，等待可复现的服务条件。

2026-12-27 [千问第三次实测](rag-t05-dev-r01-qwen03.md)仅在隔离的房源测试工具中选择 2560 维 Base64，严格通过 T05-DEV。默认服务仍为 1024 维 float。不能复用 2560 维确认值、索引或账本。单改编码在 1024 维下仍可复现漂移。

2026-12-27 [房源 T05-DEV 实测](rag-t05-dev-r01-qwen01.md)中，固定双轮探针通过。旧授权两轮候选一致，仍有一次相同查询的向量摘要变化。固定探针只确认该组样本的模型输出，不能保证全部请求逐位一致。尚未实测 33 个空间的全量迁移。

2026-12-26 已用本地模拟响应、H2 和存储替身验证。覆盖 [Nacos 模板](../nacos/rag-service.yaml) 的 33 个空间。默认仍走原配置，千问需要显式选择。本次未发布配置、调用真实模型、外发业务正文或重建数据。

## 1　接口选择

两条北京区兼容接口共用 `rag-service` 原有的受管 HTTP 客户端、超时和出站校验。无需添加 DashScope Java SDK 或修改全局 `Constants.baseHttpApiUrl`。请求使用 Bearer 凭据，调用方仍走原有 RAG RPC。

| 用途 | 固定模型 | HTTPS 地址 |
| --- | --- | --- |
| 写入和检索向量 | `qwen3.7-text-embedding` | `https://cn-beijing.maas.qianwenaiapi.com/compatible-mode/v1/embeddings` |
| 候选重排 | `qwen3.7-text-rerank` | `https://cn-beijing.maas.qianwenaiapi.com/compatible-api/v1/reranks` |

[千问文本向量接口](https://platform.qianwenai.com/docs/api-reference/text-embedding/openai-embedding)的请求显式指定维数和格式，默认 1024 维 float，可选 2560 维 Base64，单批最多 20 条。沿用单位向量及 COSINE 校验，禁止截断、补齐或在本地重算归一化。[千问重排接口](https://platform.qianwenai.com/docs/api-reference/rerank/openai-rerank)使用复数路径 `reranks`，请求所有已授权候选的分数，关闭正文回显。按原下标核对完整性并保留 0～1 原分。模型、响应标识、下标、维度或原分不合规时拒绝该次结果，不自动换供应商。

## 2　离线核对

以下步骤不调用千问，不连接数据库。先在仓库根目录使用 Java 17 打包。依赖已齐备时可加 `-o`。

```powershell
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am package
$jar = 'rag-service/target/rag-service-1.0.0-SNAPSHOT.jar'
$plan = 'docs/examples/rag-qwen.yml'
java -jar $jar --rag-model-check=plan $plan nacos/rag-service.yaml
```

逐行核对 `space`、`collection` 和 `index`。每个空间的新索引、集合名按配置选择 `rag_qwen37_v1_` 或 `rag_qwen37_b64_2560_v1_`，再加空间标识 UTF-8 字节的 SHA-256 小写十六进制值。最后一行中的目标以房源空间为例。`pair` 为两项模型、版本及地址的组合标识。独立房源自部署仍使用[原命令和清单](rag-self-hosted-models.md)，不能同时启用。

## 3　获准后才执行双轮探针

仅向 RAG 进程安全注入北京区千问专用的 `RAG_QWEN_API_KEY`。两项模型共用它，程序不读取聊天模型的密钥作为备用。不得将密钥写入清单、Nacos、命令行或提交记录。若使用 Compose，在运行环境提供下表变量，并按当前 [Compose 模板](../docker-compose.yml) 重新创建对应服务。

```powershell
$pair = Read-Host '输入本次离线预检的 pair'
java -jar $jar --rag-model-check=probe $plan $pair
```

成功路径共 4 次真实 HTTP 调用，每轮各一次向量和重排，仅发送固定合成文本，可能产生费用。返回的全部向量和候选原分必须按输入位置逐值一致。只有输出 `PROBE_ONLY_OK` 才能使用返回的完整确认值。失败时保留诊断并停止，不能手工拼接确认值。确认值不会自动发布或改变运行配置。

| 环境变量 | 千问实例配置 |
| --- | --- |
| `RAG_MODEL_PROVIDER` | `qwen`，同时切换两个模型和所有已注册空间 |
| `RAG_QWEN_EMBEDDING_PROFILE` | 空或 `float-1024` 沿用旧配置。`base64-2560` 要求独立目标和确认值，按小端 float32 严格解码。参见 [LIVE 候选说明](rag-t05-live-listing.md) |
| `RAG_QWEN_API_KEY` | 由受控环境注入，禁止复用硅基流动凭据 |
| `RAG_QWEN_VERIFIED_PAIR` | 上一步返回的完整三段值，单独的 `pair` 无效 |
| `RAG_QWEN_LEDGER_MODE` | 首次 `fresh`，正常停机后 `resume`，中断修复 `recover` |
| `RAG_HTTP_ALLOWED_HOSTS` | 现有覆盖配置须包含 `cn-beijing.maas.qianwenaiapi.com` 并保留 ES 受管地址。不得给千问域名配置私网映射 |

## 4　数据、授权和恢复

1. 保留原进程配置、制品、账本和物理资源。为千问准备独占空账本，使用[受管初始化清单](../docker/mysql/init-manifest.tsv)及其[执行器](../scripts/deploy/run-init-manifest.sh)，包括 `rag-listing-binding-20261224-v1`。复用已有摘要列，无新增 SQL。旧模型即使同为 1024 维也不得接续旧集合。
2. 首次启动前保持业务流量和后台调度关闭。按管理流程另行授权建索引、建集合及发送业务正文。首次核验按空间分别确认两路为空。每个空间的能力核验及过期续检都会重发合成探针，单独核算调用预算。完成授权范围内的重建和两路投影、水位核对后才能切换调用方。
3. 记忆仍执行原有逐候选许可、过滤和敏感字段控制。向量请求只发送文本，重排只发送查询及已许可候选正文。Memory 独立验收阈值后，显式登记 `MEMORY_RAG_SEMANTIC_SCORING_VERSIONS` 中的 `qwen3.7-text-rerank-relevance-v1`。未验证时保持该版本关闭。聊天、图片和其他供应商调用不受此次切换影响。
4. `resume` 要求原进程停止、整个账本非空，并逐空间复核实际投影、向量摘要、删除记录和总数。单个空间可无数据，仍需有可核对的物理目标。增删空间、改变绑定或任一处不一致均停止。
5. `recover` 要求原进程停止、资源独占、Dubbo 注册地址为 `N/A`、Nacos 服务发现及索引调度关闭。沿用[签名核验与补偿步骤](rag-self-hosted-models.md#6中断恢复与补偿重放)，用本节的千问变量，并以目标空间和有权的所属服务发起请求。每次 INSPECT 仅允许该空间重放，检查新空间即作废上一个空间的授权现场。逐空间处理完后停机，再走全量 `resume` 复核。
6. **回退**　先停千问实例及投递并等在途请求退出。恢复原制品、原配置、原账本、原索引及对应评分版本。清除千问凭据、确认值、向量配置及账本模式变量，恢复原供应商选择或显式设 `RAG_MODEL_PROVIDER=siliconflow`。补齐停写期间的增量并独立核对水位后再接流。不得将回退实例指向千问账本。

## 5　证据边界

`listing-model` 记录本地调用编号、模型组合、请求与响应摘要、HTTP 状态、上游标识摘要及数值摘要。`listing-vector` 关联查询向量及客户端查询状态。沿用原日志名以兼容诊断。未记录明文密钥、正文或原始向量。

本地验证覆盖 `QwenModelsTest` 与 `QwenSpaceSwitchTest`。默认配置仍有 KI-425 限制，33 个空间的物理重建和评分阈值尚待验证。原硅基流动执行器保持冻结。T05-LIVE 待验，必须按新条件取得独立授权并重新回放两轮，每轮 120 题，逐题比较完整有序候选。
