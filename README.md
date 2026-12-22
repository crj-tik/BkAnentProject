# 房地产中台 Agent 系统

基于 Spring Boot、Spring Cloud Alibaba、Spring AI、Dubbo、MCP 的多模块微服务工程。

## 模块说明

- `common`：公共 DTO、基础模型、Dubbo 接口
- `gateway`：统一入口网关
- `auth-service`：认证与权限
- `agent-service`：Supervisor 模型工具循环，统一调用 A2A、MCP 与本地能力
- `listing-master-service`：房源主数据
- `customer-service`：客源与业主管理
- `notification-service`：统一消息通知
- `marketing-content-service`：营销内容、品牌素材、发布计划、平台回执与效果来源统一管理
- `platform-operations-service`：经营分析、门店复盘、知识运营（单一 Agent 入口，三类隔离能力）
- 房源对比与报告生成由 `listing-master-service` 承担
- `media-worker-service`：异步媒体任务

## 前后端接口契约

统一入口、Auth 登录与授权契约、各业务域契约目录及覆盖状态见[前后端接口契约 v1](docs/contracts/README.md)。

## 当前架构

- Agent 主链路使用 `DeepSeek` 官方模型接入
- 新请求由 LLM 根据真实 A2A/MCP/本地工具的描述和参数选择调用；模型节点不直接执行工具
- 本次指定 skill 时首轮前固定正文、版本与能力范围，模型继续理解需求并遵循 Markdown 指引；不提供 DAG 或业务顺序强校验
- AUTO 与 EXPLICIT_SKILL 使用同一通用 Graph，统一处理范围、身份、权限、预算、实际调用审批和恢复；历史 checkpoint 仅用于只读查询，不再恢复旧 Graph 执行
- 业务服务之间的 RPC 仍通过 `Dubbo` 进行正常调用
- 基础配置统一通过 `Nacos` 管理

部署顺序、迁移字段及暂停新接收见 [Supervisor 部署说明](docs/supervisor-orchestration-deployment.md)，本机 Docker 与模型验收见 [验收记录](docs/supervisor-orchestration-acceptance.md)。Nacos Server/SDK 基线为 3.1.0；九 Subagent 共享显式技能契约。正文流程遵循属于模型质量，不能把工具范围约束当作顺序保证。

## 配置约定

- 服务本地 `application.yml` 只保留最小启动配置
- 数据库、Redis、MQ、对象存储、Elasticsearch、Milvus、模型参数统一放在 `nacos/*.yaml`
- `.env` 仅维护端口、连接地址、密钥和启动引导；集成模式、Token TTL、排行榜/流式 provider、Milvus/ES 搜索开关在 Nacos 中直接使用字面值，不与 `.env` 或 Compose 重复。宿主机工具使用的基础设施地址继续保留；连接与密钥占位符仍从环境变量或密钥管理系统读取，禁止把真实密钥写进 Nacos
- `rag-service` 统一调用[硅基流动重排接口](https://api-docs.siliconflow.cn/docs/api/rerank-post)，模型为 `BAAI/bge-reranker-v2-m3`。与向量服务共用 `SILICONFLOW_API_KEY`，无需部署本地模型、重排容器或专用网络。Memory 的评分版本仍须[联调验收后登记](docs/linux-deployment-init.md#siliconflow-rerank)。
- 文本对话模型走 KE 网关（Bella OpenAI 兼容，`https://open-chatgpt.ke.com/v1`）：九个子 Agent 与 Supervisor 的 chat 经 DeepSeek starter 使用 `gpt-5.6-terra`（2026-10-10 质量优先评估：各家族最新梯队 15 个候选，深度合同风险识别 6/6、陷阱交易拦截、多轮工具链综合输出 5/5 且决策枚举合规，单轮约 12s；完整记录见 `docs/acceptance/ke-gateway-model-evaluation-20261010.json`。早期按延迟选的 `qwen3.8-flash` 在多轮工具链后输出退化为散文，已弃用；`Qwen3.8-Max` 为同网关质量回退，经各服务 `*_AGENT_MODEL` 环境变量切换；`gemini-3.8-flash` 因网关 tool 回传 400 通道缺陷不可用于 ReactAgent 循环）。chat 凭据统一为 `SYSTEM_MODEL_API_KEY`（历史 `DEEPSEEK_API_KEY`/`KE_API_KEY` 双层命名已退役），不写入 Nacos。
- 全项目由 `rag-service` 调用[硅基流动 Embeddings API](https://api-docs.siliconflow.cn/docs/api/embeddings-post)，查询和索引写入统一使用 `BAAI/bge-m3`（1024 维）。只向该服务注入 `SILICONFLOW_API_KEY`，无需部署本地 Embedding 模型。已有环境切换前按[向量迁移步骤](docs/linux-deployment-init.md#siliconflow-embedding)准备新集合和独立账本，重新生成向量。
- 配置类统一通过 `@ConfigurationProperties` 收口
- 不在业务代码中硬编码连接地址、密钥和环境差异参数

## 关键配置

- Agent 模型配置：
  [AgentDeepSeekProperties.java](/D:/project/BkAnentProject/BkAnentProject/agent-service/src/main/java/com/bkanent/agent/config/AgentDeepSeekProperties.java:1)
- Agent MCP 配置：
  [AgentMcpProperties.java](/D:/project/BkAnentProject/BkAnentProject/agent-service/src/main/java/com/bkanent/agent/config/AgentMcpProperties.java:1)
- Agent Nacos 配置：
  [agent-service.yaml](/D:/project/BkAnentProject/BkAnentProject/nacos/agent-service.yaml:1)
- 数据库初始化与升级统一使用受检清单：
  [init-manifest.tsv](/D:/project/BkAnentProject/docker/mysql/init-manifest.tsv)

## 构建

```bash
mvn -gs .mvn-settings.xml -s .mvn-settings.xml compile
```

```bash
mvn -pl agent-service -am compile
```

## 本地启动

仓库包含一个不依赖 Nacos 和 MySQL 的 `auth-service` 本地冒烟配置，用于验证 Java、Maven、Spring Boot 和基础认证链路。该配置仅用于开发测试，不代表完整分布式系统已经脱离基础设施依赖。

```powershell
mvn -pl auth-service -am -DskipTests install
mvn -pl auth-service "-Dspring-boot.run.profiles=local" spring-boot:run
```

启动后访问 `http://127.0.0.1:9101/auth/health`。本地演示管理员账号为 `admin01`，初始密码为 `demo-password`；业务演示账号为 `broker01`，密码同为 `demo-password`。这些账号只用于开发测试，生产环境必须替换并立即修改初始密码。

用户管理由 `auth-service` 提供，账号写入 `user_account`，可分配角色写入 `auth_role`。管理员可通过 `GET /auth/users`、`GET /auth/roles`、`POST /auth/users`、`PUT /auth/users/{userId}`、`PUT /auth/users/{userId}/password` 和 `DELETE /auth/users/{userId}` 管理账号；`GET /auth/me` 返回当前登录用户信息。管理接口要求有效的管理员访问令牌，删除采用逻辑删除，服务端会阻止删除或停用最后一个启用的管理员。

给已有 MySQL 开发库升级时，先运行 `./scripts/deploy/apply-migrations.sh --dry-run` 审核受管升级清单，再运行 `./scripts/deploy/apply-migrations.sh`。新建和已有库统一由 Compose 挂载的受管清单初始化；不要单独执行未纳入清单的 SQL。

## 分布式环境启动

完整系统启动前需要准备 Nacos、MySQL、Redis、RocketMQ、Milvus、MinIO 和 Elasticsearch。`full` 档位包含平台经营服务；开发配置按需从 `nacos/` 发布到指定 namespace，平台经营配置使用 `platform-operations-service.yaml`。合同和结算业务域及独立知识运营、门店复盘服务已退役；知识运营、门店复盘与经营分析统一由平台经营域承载。

Linux 主机推荐直接使用 `scripts/deploy/` 下的初始化脚本完成上述准备与启动：宿主机预检（docker/内核参数/端口）、`.env` 随机密钥引导、已有数据卷迁移、启动/状态/停止均为 bash 脚本，详见 [Linux 部署环境初始化](docs/linux-deployment-init.md)。

```bash
./scripts/deploy/init-environment.sh --profile full
./scripts/deploy/start.sh --profile full
./scripts/deploy/status.sh
```

启动前可执行非破坏性的环境检查：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\local\check-environment.ps1 -Mode distributed
```

分布式部署时还必须为每个 Agent 设置可被其他服务访问的 `A2A_PUBLIC_BASE_URL`，不能使用其他主机上的 `127.0.0.1`。DeepSeek、DashScope、数据库和基础设施凭据必须通过环境变量或密钥管理系统提供。

通知和媒体服务的集成模式由对应 Nacos data ID 管理；营销 campaign 的真实模式在缺少 provider、来源或授权时失败关闭，模拟模式仅用于明确标注的测试数据。

分布式服务提供 `/actuator/health/liveness` 和 `/actuator/health/readiness`。一般业务服务的 readiness 检查当前模板中声明的 Nacos、数据库、Redis、RocketMQ 或 MinIO 依赖；独立 RAG 的 `ragBaseReadiness` 检查安全配置、控制 DB 的 `rag_index_event`/`rag_document_state` 两表查询权限及至少三个已导出 RPC provider，不直接探测 Nacos 或检索后端。应用进程存活或基础 readiness 通过不代表空间、检索能力与切流水位已验收。

提交前可执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\local\check-credentials.ps1
openspec validate --all --strict --no-interactive
```

分布式配置使用显式的 `distributed` profile；该 profile 会从 Nacos 导入配置，缺少 `AUTH_TOKEN_SECRET` 或 `A2A_PUBLIC_BASE_URL` 时应直接补齐环境变量，不要恢复模板中的密钥或 loopback 回退值：

```powershell
$env:AUTH_TOKEN_SECRET = 'replace-with-a-long-random-value'
$env:A2A_PUBLIC_BASE_URL = 'http://reachable-host:9002'
mvn -pl auth-service "-Dspring-boot.run.profiles=distributed" spring-boot:run
```

旧数据库中的 `user_account.password_hash` 如果仍是明文或原型值，必须先用 BCrypt 重新生成哈希并迁移；新认证流程不会再接受原型明文或 `mock-access-token-*`。

### Docker 开发部署

#### 已开通的 r01 开发环境

本工作树根目录的本地 `.env` 选择 `COMPOSE_PROJECT_NAME=bk-rag-dev-r01` 和 `COMPOSE_FILE=docker-compose.r01.yml`。[统一入口](docker-compose.r01.yml) 管理 14 个常驻服务和 3 个启动任务，直接接回原网络和 12 个原卷。仅发布到 Windows 回环地址，容器通过服务名访问。

```sh
docker compose up -d --wait
docker compose ps -a
docker compose logs --tail 80 rag-service auth-service config-init
docker compose exec -T rag-workbench sh build-rag.sh
python -I -B scripts/verification/r01-workbench.py
docker compose exec -T rag-workbench sh scripts/verification/rag-workbench-es.sh
docker compose stop
```

日常开发见[工作台与契约测试](docs/r01-rag-workbench.md)。原卷归属、可选宿主 Dubbo 转发、核验及回退见[基础设施说明](docs/r01-dev-infrastructure.md)。工作台打包不替换已部署的 RAG。环境和离线契约通过后，T05-DEV 仍需另行授权、真双路和两轮回放。

#### 新工作树的轻量 RAG 首次引导

以下命令仅适用于另行隔离的新项目。不要在已选择 r01 的工作树执行首次引导或覆盖其 `.env`。

在独立工作树中单独使用 [docker-compose.rag-dev.yml](docker-compose.rag-dev.yml)，要求 Compose 支持 `!reset` 和 `!override`。默认项目名为 `bk-rag-dev`。新卷重建后以根 `.env` 的 `COMPOSE_PROJECT_NAME` 为准，不要用旧项目名操作新卷。账号、配置项、服务间签名和 33 个空间的对应关系见[开发凭据与空间清单](docs/rag-dev-credential-map.md)。Docker 网络需空出 `172.24.0.0/24`，该地址段在 RAG 的 Elasticsearch 访问白名单内。所有宿主端口只绑定回环地址，退出 Docker 后不会自动启动。

首次在仓库根目录执行。Windows 使用 Git Bash，Java 17 和 Maven 在宿主机运行。

```bash
bash scripts/deploy/init-environment.sh --profile rag
java scripts/security/ServiceIdentityKeygen.java
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am -DskipTests package
docker compose -f docker-compose.rag-dev.yml --profile rag up -d --build --wait --wait-timeout 540
```

Windows 也可在 PowerShell 执行 `./scripts/security/New-ServiceIdentities.ps1` 生成并限制私钥文件访问。已有工作树更新源码后先用 `./scripts/deploy/sync-compose-version.ps1` 同步 `APP_VERSION`，再打包和构建。仅在这套环境专用的本地 `.env` 写入 `COMPOSE_FILE=docker-compose.rag-dev.yml` 后，下面的命令可省略 `-f docker-compose.rag-dev.yml`。

```bash
docker compose -f docker-compose.rag-dev.yml --profile rag up -d --wait --wait-timeout 540
docker compose -f docker-compose.rag-dev.yml --profile rag ps -a
docker compose -f docker-compose.rag-dev.yml --profile rag stop
```

- 只需中间件时执行 `docker compose -f docker-compose.rag-dev.yml up -d`。MySQL 3306、Nacos 8848（控制台 18080）、Elasticsearch 9200、Milvus 19530（健康检查 9091）和 Milvus 专用的 etcd、MinIO 共六个常驻容器。`config-init` 只发布并回读 `BK-AGENT / DEFAULT_GROUP / rag-service.yaml`，成功退出码为 0。已运行的 RAG 可单独用 `stop rag-service` 停止。
- 新卷使用受管清单。仅此编排传入 `RAG_DEV_MYSQL_PASSWORD`，取自 `.env` 自动生成的 `RAG_MYSQL_PASSWORD`（48～64 位十六进制）。`rag_runtime` 仅有两张控制表的查询、插入和更新权限。保留原密码，修改 `.env` 不会轮换已有卷的数据库账号。
- **唯一手填项：**在本工作树根目录的 `.env` 搜索「这里填充」，在 `SILICONFLOW_API_KEY=` 后粘贴硅基流动密钥。向量化 `BAAI/bge-m3` 与重排 `BAAI/bge-reranker-v2-m3` 共用它，不用填聊天模型 Key。如果旧 `.env` 没有这个键，只从 [.env.example](.env.example) 第 7 组复制提示及空键，不覆盖现有文件。不要把密钥写进模板、Compose 或 Nacos。
- **只改 `.env`：**在仓库根目录执行 `docker compose --env-file .env -f docker-compose.rag-dev.yml --profile rag up -d --no-deps --wait rag-service`，让已有容器重新加载环境变量。不必重发 Nacos 或重启数据库。若终端已导出同名变量，先取消覆盖，否则 Compose 会优先采用终端值。
- **改了 [Nacos 模板](nacos/rag-service.yaml)：**先核对当前项目名、挂载目录与本机目标栈一致，控制台没有需要保留的独立改动；再执行以下命令。第一条只更新并回读 `BK-AGENT / DEFAULT_GROUP / rag-service.yaml`，不运行账号初始化；看到 `Verified publication` 且退出码为 0 后，如果改了配置值，用第二条只重建 RAG 以重新加载。只改注释不用重建。

  ```bash
  docker compose --env-file .env -f docker-compose.rag-dev.yml run --rm --no-deps --entrypoint python config-init /scripts/publish-nacos.py
  docker compose --env-file .env -f docker-compose.rag-dev.yml --profile rag up -d --no-deps --force-recreate --wait rag-service
  ```

- [就绪检查](http://127.0.0.1:9018/actuator/health/readiness) 只验证基础状态，不证明密钥有效或两个模型都有额度。此栈不含 Auth、Memory 等业务服务，不自动建索引或执行模型探测，完整联验见 [RAG 部署与迁移](docs/linux-deployment-init.md)。

#### 通用开发环境

仓库提供了 Docker Compose 开发编排。所有 Java 业务服务共用 `bk-anent-services:${APP_VERSION}` 镜像；`APP_VERSION` 使用当前源码提交 SHA，镜像内包含服务 JAR，并通过 `SERVICE_ARTIFACT` 选择运行模块。应用镜像从宿主机 Maven `target/` 构建，先运行一次 `mvn -gs .mvn-settings.xml -s .mvn-settings.xml -DskipTests package`，再执行 Compose 构建。`minimal` profile 只启动 MySQL、Nacos、配置导入、认证服务和网关；`full` profile 会额外启动 Redis、RocketMQ、MinIO、Elasticsearch、Milvus（含 etcd 和内部 MinIO）及全部当前业务服务，包括平台经营服务。MySQL MCP 使用相同源码版本号的独立镜像。第三方运行镜像以及 Python/Java 运行基础镜像以固定标签和摘要统一在 `.env` 与 `.env.example` 中维护；MinIO 目前使用本机已缓存摘要，跨主机拉取仍见 KI-239。配置发布必须显式设置 `NACOS_CONFIG_DATA_IDS` 为此次授权的空格分隔 YAML data ID 列表；默认空列表拒绝发布，不再全目录上传 public。当前活动模板 ID 为 `auth-service.yaml gateway.yaml agent-service.yaml listing-master-service.yaml customer-service.yaml marketing-content-service.yaml media-worker-service.yaml notification-service.yaml interview-service.yaml memory-service.yaml rag-service.yaml platform-operations-service.yaml`；`mysql-common.yaml` 是参考模板，不发布。`NACOS_NAMESPACE` 使用实际 namespace ID（Compose 默认 `BK-AGENT`），group 固定 `DEFAULT_GROUP`。Nacos Derby 使用 `nacos-data` named volume；普通容器重建保留配置与注册状态，`docker compose down -v` 会删除该开发数据。MinIO bucket 与营销 `marketing_content` 索引保留初始化；房源 RAG 索引仅经受权 provision 创建。独立 `rag` profile 不由 full 隐式启动，使用 `--profile rag` 或 `start.sh --with-rag` 显式选择，基础 readiness 不代表默认双路/重排能力或切流水位通过，完整门禁见 [RAG 部署与迁移](docs/linux-deployment-init.md)。

```powershell
.\scripts\deploy\sync-compose-version.ps1
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -DskipTests package
docker compose --profile minimal up -d --build
docker compose --profile minimal ps
```

验证入口：`http://127.0.0.1:5010/gateway/health`；认证服务直连地址为 `http://127.0.0.1:9101/auth/health`。启动全部业务服务：

```powershell
.\scripts\deploy\sync-compose-version.ps1
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -DskipTests package
docker compose --profile full up -d --build
```

停止最小测试环境但保留容器和数据卷：

```powershell
docker compose --profile minimal stop
```

开发环境基础设施对宿主机 `127.0.0.1` 的入口为：Nacos API `8848`、Nacos 控制台/健康接口 `18080`（gRPC `9848/9849`）、Redis `6379`、RocketMQ NameServer `9876`、Broker `10911/10909`、MinIO API/控制台 `19000/19001`、Elasticsearch `9200`、Milvus gRPC/健康检查 `19530/9091`。MySQL 默认仅在 `bk` 网络内部开放 `3306`，容器内部仍使用 `MYSQL_HOST=mysql` 连接。Compose 默认只绑定 `127.0.0.1`，其他基础设施如需局域网访问可在 `.env` 中修改 `HOST_BIND_ADDRESS`。

### 独立 MySQL MCP 容器

MySQL 保留官方 `mysql:8.4` 镜像和原有 `mysql-data` 数据卷，独立的 `mysql-mcp` 容器提供只读数据库工具。启动入口会为缺失的 MCP 数据库密码和 Bearer Token 生成随机值，写入已被 Git 忽略的 `.env`，并保留已有配置：

```powershell
powershell -NoProfile -File scripts/start-mysql-mcp.ps1
```

这条命令只启动 MySQL、一次性账号初始化任务和 MCP，不会启动 Nacos 或业务服务。MCP 地址为 `http://127.0.0.1:18081/mcp`，使用 Streamable HTTP；客户端必须发送 `Authorization: Bearer <MYSQL_MCP_TOKEN>`，Token 取自本机 `.env`。`18080` 已由 Nacos 使用，因此 MCP 默认采用 `18081`。详细工具、验证和维护说明见 [mysql-mcp/README.md](mysql-mcp/README.md)。

账号初始化任务会在已有数据卷上创建或更新专用 `mcp_ro` 用户，只授予 `MYSQL_MCP_DATABASES` 中业务库的 `SELECT`、`SHOW VIEW`，不执行业务初始化 SQL。默认包含 9 个当前 `bk_*` 业务库，不包含 Nacos 或 MySQL 系统库；按需要在 `.env` 缩小范围。不要删除数据卷来创建 MCP 账号。已有数据卷的 root 密码需通过 `MYSQL_ROOT_PASSWORD` 提供。

仅在宿主机数据库客户端或本地 Java 服务需要直连 MySQL 时，显式启用端口覆盖配置：

```powershell
docker compose -f docker-compose.yml -f docker-compose.mysql-client.yml up -d mysql
```

这会把 `3306` 绑定到 `127.0.0.1`（可通过 `MYSQL_EXPOSED_PORT` 调整）。MCP 对外绑定独立使用 `MYSQL_MCP_BIND_ADDRESS`，默认始终为 loopback；远程接入前配置 HTTPS 入口及 `MYSQL_MCP_ALLOWED_HOSTS`，客户端应能提供 Bearer 请求头。

Docker Compose 默认用于开发环境；平台经营服务随 `full` 档位启动，也可单独使用 `platform-preview` 档位联调。生产部署需准备环境专属配置、服务凭据及真实 provider，并完成授权和依赖验收。

变量名称清单见 [.env.example](.env.example)。
