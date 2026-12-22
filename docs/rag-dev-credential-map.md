# 本机 RAG 轻量重建：凭据与检索空间清单

适用范围：本机轻量开发栈。默认项目为 `bk-rag-dev`，新卷重建时按根 `.env` 中的 `COMPOSE_PROJECT_NAME` 选用隔离的项目和卷，单独使用[轻量 Compose](../docker-compose.rag-dev.yml)，服务定义继承自[主 Compose](../docker-compose.yml)。默认包括 MySQL、Nacos、Elasticsearch、Milvus 及其专用 etcd、MinIO，另有一次性任务 `config-init`；`rag` 档加入 `rag-service`。下文是模板约定，不是本机资源存在性、权限生效或模型可用性的记录。

本机已有的 `bk-rag-dev-r01` 使用[统一编排](../docker-compose.r01.yml)，包含 Auth、Redis、业务 MinIO、RocketMQ、只读 MCP 和工作台。原卷与实际连接方式见[开发基础设施清单](r01-dev-infrastructure.md)。以下轻量模板只适用于独立引导。

## 重建时哪些要填

- **唯一手填的模型凭据：`SILICONFLOW_API_KEY`。** 在本工作树根目录 `.env` 的“这里填充”项设置，仅注入 `rag-service`。向量化用 `https://api.siliconflow.cn/v1/embeddings`（`BAAI/bge-m3`，不传 `dimensions`，输出应为 1024 维）；重排用 `https://api.siliconflow.cn/v1/rerank`（`BAAI/bge-reranker-v2-m3`）。两者共用同一 Key，不用聊天模型 Key，也不向 ES、Milvus、MinIO 或 Nacos 提供模型 Key。
- **自动补齐：**[环境引导器](../scripts/deploy/init-environment.sh)的 `--profile rag` 使用[公开模板](../.env.example)的账号名、开关和 keyId 默认值；缺失的本机密码和下列六个 HMAC 秘密分别生成，已有非空值保留。生成变量不等于给旧卷建号或改密；复用数据卷时保留匹配的受限配置。Ed25519 密钥对由独立身份生成器处理。
- **不是手填项：**`RAG_PROBE_ACCESS_TOKEN` 仅供受控业务验收探针使用，是短时用户令牌；启动轻量栈和调用模型均不需要它。不要用 HMAC keyId、Nacos 或 MySQL 账号代替用户授权。不要把秘密值、密钥文件内容或展开后的容器配置写入文档、日志或 Nacos。

## 基础设施账号与消费方

表中账号名是模板标识，不是口令。“自动”指引导器补空值，数据库权限以[受管初始化清单](../docker/mysql/init-manifest.tsv)为准。

| 系统 / 模板账号 | 账号、秘密的配置键 | 消费方与权限边界 |
|---|---|---|
| MySQL 管理员 `root` | `MYSQL_ROOT_PASSWORD`（自动） | MySQL 首启和受管迁移使用；不是 RAG 数据源或轻量健康检查的账号。 |
| MySQL RAG 运行账号 `rag_runtime`@`%` | `RAG_MYSQL_USER` 模板为 `rag_runtime`；`RAG_MYSQL_PASSWORD`（自动） | 轻量编排固定 RAG 的 `MYSQL_USER=rag_runtime`、`MYSQL_DB_RAG=bk_rag`。同一密码注入 MySQL 的 `RAG_DEV_MYSQL_PASSWORD` 和 RAG 的 `MYSQL_PASSWORD`。专用新卷首启的 `rag-dev` 步骤接受 48～64 位十六进制密码；仅授予 `bk_rag.rag_document_state`、`bk_rag.rag_index_event` 的 `SELECT`、`INSERT`、`UPDATE`。健康检查用此账号查询两表。 |
| MySQL 平台经营账号 `platform_operations_app`@`%` | `PLATFORM_OPERATIONS_DB_USER`；`PLATFORM_OPERATIONS_DB_PASSWORD`（自动） | 共用清单第 700 步需要此密码；供平台经营应用按表授权访问 `bk_platform_operations`，不注入 RAG。 |
| MySQL 平台来源只读账号 `platform_operations_source_ro`@`%` | `PLATFORM_OPERATIONS_SOURCE_DB_USER`；`PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD`（自动） | 同一迁移的第二个独立密码，仅供读取视图 `bk_platform_operations.knowledge_interview_public_source_v1`。锁定的视图定义者 `platform_operations_view_owner` 不作登录账号。 |
| Nacos 管理员 `nacos` | `NACOS_ADMIN_USERNAME`；`NACOS_ADMIN_PASSWORD`（自动） | `config-init` 登录管理 API，同步受限账号与权限；内置管理员可在首次初始化时设密。启用客户端鉴权时，发布器也用它登录。管理员口令不注入 RAG。 |
| Nacos A2A 服务账号 `bkagent` | `NACOS_USERNAME`；`NACOS_PASSWORD`（自动） | 初始化器登记角色 `bkagent-a2a-card-writer`，授权 `BK-AGENT:DEFAULT_GROUP:ai/*` 的 `r`、`w`。这是 A2A 卡片账号，不是配置发布管理员，也不是 RAG 默认客户端账号。 |
| Nacos 配置 / 发现客户端 | `NACOS_CLIENT_USERNAME`、`NACOS_CLIENT_PASSWORD`（默认留空） | RAG 的 Spring 客户端分别接收 `SPRING_CLOUD_NACOS_USERNAME`、`SPRING_CLOUD_NACOS_PASSWORD`。改用客户端鉴权时才需配备相应权限的身份；不复用管理员，不假定 A2A 卡片授权涵盖配置读取。 |
| Milvus 专用对象存储 `milvus-internal` | `MILVUS_MINIO_ROOT_USER`（空时自动填该账号）；`MILVUS_MINIO_ROOT_PASSWORD`（自动） | 同一对凭据在 `milvus-minio` 服务端映射为 `MINIO_ROOT_USER` / `MINIO_ROOT_PASSWORD`，在 `milvus` 客户端映射为 `MINIO_ACCESS_KEY_ID` / `MINIO_SECRET_ACCESS_KEY`，目标 `milvus-minio:9000`。不注入 RAG，也不是 Milvus gRPC 的登录凭据。 |

**Nacos 认证分三面。** 本机模板 `NACOS_AUTH_ENABLE=false`（普通客户端），`NACOS_AUTH_ADMIN_ENABLE=true`（管理 API），`NACOS_AUTH_CONSOLE_ENABLE=true`（控制台），不能概括为“Nacos 无认证”。`NACOS_AUTH_TOKEN`、`NACOS_AUTH_IDENTITY_KEY`、`NACOS_AUTH_IDENTITY_VALUE` 自动补齐，供 Nacos 服务端令牌签名和服务端身份识别，不是用户口令或客户端 access token。`config-init` 的[账号初始化步骤](../scripts/deploy/init-nacos-a2a-auth.py)始终需要管理员身份；独立的[发布与回读步骤](../scripts/deploy/publish-nacos.py)在 `false` 模式不带 token，在 `true` 模式用管理员登录取得临时 token。轻量编排只选择 `BK-AGENT / DEFAULT_GROUP / rag-service.yaml`。

**无需配置凭据的连接**

| 连接 | 轻量模板约定 |
|---|---|
| RAG → ES：`http://elasticsearch:9200` | `RAG_ELASTICSEARCH_URIS` 是地址。单节点、`xpack.security.enabled=false`，无 ES 用户、密码、API Key 或客户端证书。 |
| RAG → Milvus：`milvus:19530` | `RAG_MILVUS_HOST`、`RAG_MILVUS_PORT` 是地址；`RAG_MILVUS_TOKEN` 默认空，`RAG_MILVUS_SECURE=false`。不填 MinIO 密码；`9091/healthz` 是健康端口而非登录端口。 |
| Milvus → etcd：`http://milvus-etcd:2379` | 使用内部 `ETCD_ENDPOINTS`，不配置用户名、密码或客户端证书，不发布 etcd 宿主端口。 |
| RAG 管理探活：`127.0.0.1:9018/actuator/health/readiness` | 回环探活不带用户令牌或模型 Key。基础就绪不证明空间、模型或业务回调可用。 |

**共享引导项不是 RAG 运行凭据。** 引导器还会补齐全栈业务 MinIO 的 `MINIO_ROOT_USER`（默认 `bkagent`）/ `MINIO_ROOT_PASSWORD`、MySQL MCP 账号 `mcp_ro` 对应的 `MYSQL_MCP_PASSWORD` / MCP 客户端令牌 `MYSQL_MCP_TOKEN`，以及 `AUTH_TOKEN_SECRET`、`INTERVIEW_TICKET_SECRET`、`CUSTOMER_LISTING_READ_SECRET`、`MARKETING_LISTING_READ_SECRET`。它们属于主 Compose 展开或其他模块所需的配置；这些服务不在轻量栈内，不另行手填，也不要拿它们代替上表凭据。

### r01 Windows 宿主业务身份

| 用途 | 根 `.env` 中的输入 | 使用范围 |
|---|---|---|
| Agent JDBC | `DEV_APP_MYSQL_USER` / `DEV_APP_MYSQL_PASSWORD` | 宿主来源的 `agent_host_jvm`，只获 `bk_agent` 的指定表权限；不是其他通用服务的用户。 |
| Agent Redis 限流 | `AGENT_REDIS_USERNAME` / `AGENT_REDIS_PASSWORD` | `agent-rate-limit`：四种 Supervisor 入口的计数及过期。 |
| 平台 Redis 排名 | `PLATFORM_OPERATIONS_REDIS_USERNAME` / `PLATFORM_OPERATIONS_REDIS_PASSWORD` | `platform-ranking`：三种排行榜的 ZSET 读取和重建；不使用 Auth 的撤销账号或宿主 `rag:dev:*` 账号。 |

实际授权验证与宿主 Dubbo/ES 的不同状态见 [Windows 宿主 JVM 联调](r01-dev-infrastructure.md#windows-宿主-jvm-联调)。

### 业务管理员：房源和 Memory 共用一个用户

建空间时，先用同一隔离环境的真实 Auth 登录，再调用 `/auth/me` 确认用户仍启用且具备当前授权模式所需的管理权限。已有合适的开发管理员就复用；没有才通过已授权的 Auth 用户管理接口创建。不要给每个空间或业务各建一个人类登录账号。在配有本地 Auth 附属栈的环境，`AUTH_ADMIN_USERNAME` / `AUTH_ADMIN_PASSWORD` 是本地运维客户端的登录输入，不是服务端建号开关。短期 token 只放在进程内，不写回 `.env` 或 Nacos。

同一个用户可以管理多个获准空间，但两个领域仍分别用 `listing-current` 和 `memory-current` 签管理请求；不能把用户密码、服务间 HMAC 和存储管理员密码混用。

## 六组 RPC HMAC：谁签名，谁验签

各行是独立的 HMAC-SHA256 共享秘密；keyId 是公开的选键标识。箭头表示**签名方 → 验签方**，不是把密钥放入请求。对端名称描述协议，不代表轻量栈包含这些业务服务。

| keyId（模板默认） | 秘密环境变量（自动） | 签名方 → 验签方；绑定用途 |
|---|---|---|
| `listing-current` | `LISTING_RAG_RPC_SECRET` | `listing-master-service` → `rag-service`：房源检索请求、房源域签发的范围、索引/管理请求；`listing-master-service` → `auth-service`：`RESOLVE_PRINCIPAL` 请求。 |
| `memory-current` | `MEMORY_RAG_RPC_SECRET` | `memory-service` → `rag-service`：记忆检索、索引/管理请求及 Memory 签发的范围（包括 v2 的 `MEMORY_SEARCH`）；`memory-service` → `auth-service`：`RESOLVE_PRINCIPAL` 请求。不是 RAG 回调 Memory 用的键。 |
| `agent-current` | `AGENT_RAG_RPC_SECRET` | `agent-service` → `listing-master-service`、`memory-service`：各域验证以自己为受众的 Agent 请求。`rag-service` 只将此键列为可验 `SEARCH`，仍需空间的 `allowed-clients` 授权；下列 33 个空间均未授权 Agent 直搜。`auth-service` 也登记此键以验 Agent 身份解析请求；登记不表示 Agent 每次检索都调用 Auth。 |
| `rag-current` | `RAG_AUTH_RPC_SECRET` | `rag-service` → `auth-service`：RAG 为 `RESOLVE_PRINCIPAL` 请求签名；不用于 Auth 响应。 |
| `auth-current`（`AUTH_RAG_RPC_RESPONSE_KEY_ID`） | `AUTH_RAG_RPC_RESPONSE_SECRET` | `auth-service` → `rag-service`、`listing-master-service` 或 `memory-service`：Auth 为 `RESOLVE_PRINCIPAL_RESPONSE` 主体证明签名，调用方按受众等条件验签；RAG 也可验证领域范围附带的主体证明。不是 Auth 的 Ed25519 私钥。 |
| `rag-memory-candidate-current`（`RAG_MEMORY_CANDIDATE_KEY_ID`） | `RAG_MEMORY_CANDIDATE_KEY_SECRET` | `rag-service` → `memory-service`：RAG 在重排前对 v2 候选许可回调 `AUTHORIZE_CANDIDATES` 的**请求**签名；Memory 验签并核对自己先前签发的范围。不是 Memory 给候选结果签名用的键，也不能用于通用检索或写索引。 |

### Ed25519：独立于 HMAC 的服务身份

[Java 身份生成器](../scripts/security/ServiceIdentityKeygen.java)（Windows 可用 [PowerShell 包装脚本](../scripts/security/New-ServiceIdentities.ps1)限制私钥 ACL）生成或核对密钥对；完整已有对复用，缺半对或不匹配则拒绝。生成范围为 `auth-service`、`gateway`、`agent-service`、`listing-master-service`、`customer-service`、`marketing-content-service`、`platform-operations-service`、`notification-service`、`media-worker-service`、`interview-service`。每对文件位于 `.secrets/service-identities/<服务名>/` 下，名为 `private-key.pem`、`public-key.pem`；汇总文件 `.secrets/service-identities/public-keys.env` 只含公钥变量。

在 RAG 链路中，**Auth 用私钥签发版本化授权上下文，RAG 用公钥验签**。Auth 的 keyId 默认为 `auth-service-current`（`AUTH_SERVICE_IDENTITY_KEY_ID`）；Auth 使用自己的 `auth-service/private-key.pem`，在 Auth 容器内只读挂载为 `/run/secrets/service-identity.pem`。RAG 仅通过 `env_file` 导入公钥，模板将 `AUTH_SERVICE_IDENTITY_PUBLIC_KEY` 绑定到 `rag.security.authz-authority-public-keys.auth-service-current`，用于校验授权快照、上下文及新鲜度证明。不需要为 RAG 生成或挂载签名私钥。`RAG_VERSIONED_AUTHORIZATION_ENABLED` 默认为 `false`；提供公钥本身不会启用该模式。

## 33 项逻辑空间与物理目标

唯一命名依据是[受管模板](../nacos/rag-service.yaml)的 `rag.spaces`。下表取展开后的 `space-id`、`elasticsearch-index`、`vector-schema.database`、`vector-schema.collection`、`schema-version`、`vector-schema.dimension`。方括号是映射键写法，不是逻辑名的一部分。发布模板不负责建索引、建集合或回填；表中不标记现场状态。

- **公共向量结构：**`BAAI/bge-m3`；`doc_id` 为非自增 `VarChar` 主键，`content` 为 `VarChar`，`metadata` 为 JSON（来源键 `source_type`、`source_id`），`embedding` 为 1024 维 `FloatVector`。索引 `IVF_FLAT`，度量 `COSINE`，参数 `nlist=1024`。
- **ES 映射：**顶层 `documentId` 为 `keyword`、`content` 为 `text`、`metadata` 为严格对象；各空间业务元数据按模板的 `fields` 映射。空间的 `schema-version` 不能从物理名末尾的 `_v1` 推断。
- **锚点覆盖：**`memory.preference`、`memory.constraint` 通过 `<<: *listing-vector-schema` 继承数据库、维度及索引结构，但都显式覆盖 `collection`，不与 `listing.knowledge` 共用集合。另有 30 个 v2 空间，为 6 组域/Agent 各 5 类记录。33 个逻辑名、33 个 ES 名和 33 个库内集合名各自唯一。

| 逻辑空间 | ES 索引名 | Milvus 数据库 | Milvus 集合名 | 空间 schema 版本 | 向量维度 |
|---|---|---|---|---|---:|
| `listing.knowledge` | `rag_listing_knowledge_v1` | `default` | `rag_listing_knowledge_sf_bge_m3_v1` | `1` | `1024` |
| `memory.preference` | `rag_memory_preference_v1` | `default` | `rag_memory_preference_sf_bge_m3_v1` | `memory-v1` | `1024` |
| `memory.v2.session.marketing.marketing-agent` | `rag_memory_v2_session_marketing_marketing_agent_v1` | `default` | `rag_memory_v2_session_marketing_marketing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.summary.marketing.marketing-agent` | `rag_memory_v2_summary_marketing_marketing_agent_v1` | `default` | `rag_memory_v2_summary_marketing_marketing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.preference-history.marketing.marketing-agent` | `rag_memory_v2_preference_history_marketing_marketing_agent_v1` | `default` | `rag_memory_v2_preference_history_marketing_marketing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.experience.marketing.marketing-agent` | `rag_memory_v2_experience_marketing_marketing_agent_v1` | `default` | `rag_memory_v2_experience_marketing_marketing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.collaboration.marketing.marketing-agent` | `rag_memory_v2_collaboration_marketing_marketing_agent_v1` | `default` | `rag_memory_v2_collaboration_marketing_marketing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.session.interview.interview-agent` | `rag_memory_v2_session_interview_interview_agent_v1` | `default` | `rag_memory_v2_session_interview_interview_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.summary.interview.interview-agent` | `rag_memory_v2_summary_interview_interview_agent_v1` | `default` | `rag_memory_v2_summary_interview_interview_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.preference-history.interview.interview-agent` | `rag_memory_v2_preference_history_interview_interview_agent_v1` | `default` | `rag_memory_v2_preference_history_interview_interview_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.experience.interview.interview-agent` | `rag_memory_v2_experience_interview_interview_agent_v1` | `default` | `rag_memory_v2_experience_interview_interview_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.collaboration.interview.interview-agent` | `rag_memory_v2_collaboration_interview_interview_agent_v1` | `default` | `rag_memory_v2_collaboration_interview_interview_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.session.listing.listing-agent` | `rag_memory_v2_session_listing_listing_agent_v1` | `default` | `rag_memory_v2_session_listing_listing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.summary.listing.listing-agent` | `rag_memory_v2_summary_listing_listing_agent_v1` | `default` | `rag_memory_v2_summary_listing_listing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.preference-history.listing.listing-agent` | `rag_memory_v2_preference_history_listing_listing_agent_v1` | `default` | `rag_memory_v2_preference_history_listing_listing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.experience.listing.listing-agent` | `rag_memory_v2_experience_listing_listing_agent_v1` | `default` | `rag_memory_v2_experience_listing_listing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.collaboration.listing.listing-agent` | `rag_memory_v2_collaboration_listing_listing_agent_v1` | `default` | `rag_memory_v2_collaboration_listing_listing_agent_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.session.analytics.platform-operations-analytics` | `rag_memory_v2_session_analytics_platform_operations_analytics_v1` | `default` | `rag_memory_v2_session_analytics_platform_operations_analytics_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.summary.analytics.platform-operations-analytics` | `rag_memory_v2_summary_analytics_platform_operations_analytics_v1` | `default` | `rag_memory_v2_summary_analytics_platform_operations_analytics_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.preference-history.analytics.platform-operations-analytics` | `rag_memory_v2_preference_history_analytics_platform_operations_analytics_v1` | `default` | `rag_memory_v2_preference_history_analytics_platform_operations_analytics_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.experience.analytics.platform-operations-analytics` | `rag_memory_v2_experience_analytics_platform_operations_analytics_v1` | `default` | `rag_memory_v2_experience_analytics_platform_operations_analytics_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.collaboration.analytics.platform-operations-analytics` | `rag_memory_v2_collaboration_analytics_platform_operations_analytics_v1` | `default` | `rag_memory_v2_collaboration_analytics_platform_operations_analytics_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.session.review.platform-operations-review` | `rag_memory_v2_session_review_platform_operations_review_v1` | `default` | `rag_memory_v2_session_review_platform_operations_review_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.summary.review.platform-operations-review` | `rag_memory_v2_summary_review_platform_operations_review_v1` | `default` | `rag_memory_v2_summary_review_platform_operations_review_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.preference-history.review.platform-operations-review` | `rag_memory_v2_preference_history_review_platform_operations_review_v1` | `default` | `rag_memory_v2_preference_history_review_platform_operations_review_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.experience.review.platform-operations-review` | `rag_memory_v2_experience_review_platform_operations_review_v1` | `default` | `rag_memory_v2_experience_review_platform_operations_review_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.collaboration.review.platform-operations-review` | `rag_memory_v2_collaboration_review_platform_operations_review_v1` | `default` | `rag_memory_v2_collaboration_review_platform_operations_review_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.session.knowledge.platform-operations-knowledge` | `rag_memory_v2_session_knowledge_platform_operations_knowledge_v1` | `default` | `rag_memory_v2_session_knowledge_platform_operations_knowledge_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.summary.knowledge.platform-operations-knowledge` | `rag_memory_v2_summary_knowledge_platform_operations_knowledge_v1` | `default` | `rag_memory_v2_summary_knowledge_platform_operations_knowledge_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.preference-history.knowledge.platform-operations-knowledge` | `rag_memory_v2_preference_history_knowledge_platform_operations_knowledge_v1` | `default` | `rag_memory_v2_preference_history_knowledge_platform_operations_knowledge_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.experience.knowledge.platform-operations-knowledge` | `rag_memory_v2_experience_knowledge_platform_operations_knowledge_v1` | `default` | `rag_memory_v2_experience_knowledge_platform_operations_knowledge_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.v2.collaboration.knowledge.platform-operations-knowledge` | `rag_memory_v2_collaboration_knowledge_platform_operations_knowledge_v1` | `default` | `rag_memory_v2_collaboration_knowledge_platform_operations_knowledge_sf_bge_m3_v1` | `memory-v2.1` | `1024` |
| `memory.constraint` | `rag_memory_constraint_v1` | `default` | `rag_memory_constraint_sf_bge_m3_v1` | `memory-v1` | `1024` |
