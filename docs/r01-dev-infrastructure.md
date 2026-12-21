# r01 本机开发基础设施

这里按**实际客户端应使用的身份**列配置。`bk-rag-dev-r01` 保存数据和 RAG，`bk-rag-auth-r01` 提供本地 Auth/Redis，`bk-rag-infra-r01` 补足对象存储、消息和只读工具。三者使用同一私网 `bk-rag-dev-r01_bk`，不复用其他工作树的卷。没有启动 Gateway、Agent 等整套业务 JVM，也不以中间件验收代替业务联测。

## 地址和账号

真实值在本工作树被 Git 忽略的根 `.env` 或表中指定的受限文件；不要把整个 `.env` 注入任意容器，也不要把管理口令写进 Nacos。本机应用运行前应通过开发工具显式加载对应变量，Java 本身不会自动读取 `.env`。

| 用途 | 宿主机 / 开发网络 | 凭据来源与开发边界 |
|---|---|---|
| MySQL | `127.0.0.1:3306` / `mysql:3306` | 本机数据库管理 `MYSQL_USER=root`，`MYSQL_PASSWORD` 与 `MYSQL_ROOT_PASSWORD` 一致。**不是给新应用分发的共享凭据**。RAG 用 `RAG_MYSQL_USER/PASSWORD`（`rag_runtime`）；平台应用及来源只读视图分别用 `PLATFORM_OPERATIONS_DB_USER/PASSWORD`、`PLATFORM_OPERATIONS_SOURCE_DB_USER/PASSWORD`。使用现有受管库和表，不重跑空卷迁移。 |
| Nacos | API `127.0.0.1:8848`，控制台 [localhost:18080](http://127.0.0.1:18080) / `nacos:8848` | 管理员 `NACOS_ADMIN_USERNAME/PASSWORD`，A2A `NACOS_USERNAME/PASSWORD`；目标是已存在的 `BK-AGENT / DEFAULT_GROUP`。客户端鉴权未开启时 `NACOS_CLIENT_*` 留空，不借用管理账号。 |
| Redis | 宿主只用 TLS `127.0.0.1:6380`；容器经 `redis:6380` 和其挂载的 CA | 宿主普通应用用 `REDIS_USERNAME/PASSWORD`、`REDIS_TLS_CA_CERT`，当前仅获 `rag:dev:*` 测试键空间。根文件的 `SPRING_DATA_REDIS_*` 和 PEM trust bundle 用于宿主 Spring 客户端，**不应原样注入容器**。`REDIS_ADMIN_USER/PASSWORD` 仅运维；`authz-writer`、`agent-authz-reader` 分别用 `AUTHZ_REDIS_WRITER_PASSWORD`、`AUTHZ_REDIS_READER_PASSWORD`。附属 Auth 保留自己用于令牌撤销的连接，`REDIS_EXPOSED_PORT=6379` 是主模板选项，不代表本机已经开放明文端口。 |
| 业务 MinIO | API [localhost:19000](http://127.0.0.1:19000)，控制台 [localhost:19001](http://127.0.0.1:19001) / `minio:9000` | 运维用 `MINIO_ROOT_USER/PASSWORD`；业务用 `MINIO_ACCESS_KEY/SECRET_KEY`，桶是 `MINIO_BUCKET`（默认 `generated-assets`）。权限限定目标桶及媒体产物路径，不含 IAM 管理；私有对象 URL 不是匿名授权。不同业务若使用同样受限的产物契约，可复用应用身份，不复用 root。 |
| RocketMQ | `127.0.0.1:9876` / `rocketmq-namesrv:9876`，Broker 公告 `rocketmq-broker:10911` | 当前无账号密码。客户端从 NameServer 拿到 Broker 服务名后须能解析它；Docker 网络内直接可用，宿主 Java 客户端使用下文的进程级名称映射，不修改全局 hosts。仅注册了 NameServer 不等于能收发。 |
| Elasticsearch | [localhost:9200](http://127.0.0.1:9200) / `elasticsearch:9200` | 本机回环开发模式不启用内置用户认证。营销索引 `marketing_content` 与 33 个受管 RAG 索引分别核对；单节点有未分配副本时可能为 `yellow`，不应因此删除索引或改动检索 schema。 |
| Milvus、其专用 MinIO 和 etcd | `127.0.0.1:19530` / `milvus:19530`；健康端口 `9091` | 本地 Milvus 不要求 `RAG_MILVUS_TOKEN`，数据库 `default`。内部 `milvus-minio:9000` 使用 `MILVUS_MINIO_ROOT_USER/PASSWORD`，不是业务 MinIO；`milvus-etcd:2379` 无账号，二者不发布宿主端口。 |
| MySQL MCP | [localhost:18081/mcp](http://127.0.0.1:18081/mcp) / `mysql-mcp:8000/mcp` | 客户端用 `MYSQL_MCP_TOKEN` 作 Bearer；服务端仅以 `mcp_ro`、`MYSQL_MCP_PASSWORD` 读白名单九库（不含 `bk_rag` 或系统库）。无 Token 拒绝，写语句拒绝；不将数据库 root 传给常驻 MCP 服务。 |
| Auth、RAG | [Auth 就绪](http://127.0.0.1:9101/actuator/health/readiness)、[RAG 就绪](http://127.0.0.1:9018/actuator/health/readiness) | 房源及 Memory 的开发管理员复用本机 `.secrets/rag-auth-r01/account.env` 的业务登录，由 `/auth/login` 发短期 token。RPC 签名不混用，见[六组签名与空间表](rag-dev-credential-map.md)。普通 RAG 使用两种非 Pro 模型共享的 `SILICONFLOW_API_KEY`，不再挂载建空间专用预算；历史的 132 个预扣槽不是供应商余额。 |

## 日常启停（仓库根目录，Git Bash）

```bash
# 使用三个显式项目名，避免根 .env 的 COMPOSE_PROJECT_NAME 误选数据卷。
core=(docker compose --project-directory . --env-file .env -p bk-rag-dev-r01 -f docker-compose.rag-dev.yml --profile rag)
auth=(docker compose --project-directory . --env-file .env --env-file .secrets/rag-auth-r01/redis.env -p bk-rag-auth-r01 -f .secrets/rag-auth-r01/compose.yaml)
infra=(docker compose --project-directory . --env-file .env -p bk-rag-infra-r01 -f docker/dev-infra/minio.yml -f docker/dev-infra/rocketmq.yml -f docker/dev-infra/mysql-mcp.yml)
"${core[@]}" ps -a; "${auth[@]}" ps -a; "${infra[@]}" ps -a

# 已开通过的环境恢复顺序（保留卷，复用原口令）。
"${core[@]}" up -d --no-build --wait --wait-timeout 540
"${auth[@]}" up -d --no-build --wait
"${infra[@]}" up -d --no-build --wait minio rocketmq-namesrv rocketmq-broker mysql-mcp

# 停服务不删资源；不要用 down -v 或 --remove-orphans。
"${infra[@]}" stop; "${auth[@]}" stop; "${core[@]}" stop
```

**仅在首次开通或核查变更时运行初始化入口：**业务 MinIO 先 `powershell.exe -NoProfile -File scripts/deploy/rag-dev-minio-prepare.ps1`，再在服务健康后 `"${infra[@]}" --profile init run --rm --no-deps minio-init`；不会用随机值接管同名旧身份。`python -I scripts/deploy/rag-dev-minio-verify.py` 可复测应用上传、下载、匿名/越权拒绝，并仅清理本次测试对象。MCP 首次运行 `python -I scripts/deploy/rag-dev-mcp.py`，以后可用 `--verify-only` 复测认证/查询。Redis 使用现有 Auth 附属项目和受限 CA/账户，不用主栈另起一套 `redis` 或对未知服务执行权限重置脚本。

**消息烟测：**当前 r01 已建专用 `bk_rag_r01_dev_test`（1 个读队列、1 个写队列）及 `bk_rag_r01_dev_test_cg`。只有重新创建空 Broker 卷时才需补这两项，先用 `mqadmin clusterList` 确认目标为本机 `bk-rag-r01` / `broker-r01`。在仓库根目录、使用上面的 `infra` 命令数组：

```bash
"${infra[@]}" exec -T rocketmq-broker sh -c 'sh "$ROCKETMQ_HOME/bin/mqadmin" updateTopic -n rocketmq-namesrv:9876 -c bk-rag-r01 -t bk_rag_r01_dev_test -r 1 -w 1'
"${infra[@]}" exec -T rocketmq-broker sh -c 'sh "$ROCKETMQ_HOME/bin/mqadmin" updateSubGroup -n rocketmq-namesrv:9876 -c bk-rag-r01 -g bk_rag_r01_dev_test_cg'
```

当前验收未在业务主题生产或消费消息。Broker 不自动建主题/组；以后启动 Agent/Notification 时需先准备 `bk-agent-session-stream`、`agent-service-session-stream` 和 `notification-service-workflow-events`；启动 Media 时需准备 `media_generate_task` 和 `media-worker-consumer-group`。这些不是烟测资源，也未算作本次业务联验。

测试资源就绪后运行 `bash docker/dev-infra/rocketmq-smoke.sh container` 或 `bash docker/dev-infra/rocketmq-smoke.sh host`。宿主模式只为测试 JVM 指定 `-Djdk.net.hosts.file=<仓库绝对路径>/docker/dev-infra/rocketmq-hosts`，将 `rocketmq-broker` 解析为回环地址。不支持该解析配置的宿主 SDK 应在开发 Docker 网络运行，不能仅改 NameServer 地址就假定可用。

**Redis 客户端证书校验：**以 `REDIS_TLS_CA_CERT` 为信任锚，并保持主机名校验。r01 的 CA 公证书已用原密钥补上严格验链所需的 `keyCertSign,cRLSign`，宿主 Python 和 Java 都已验证，不要设置 `verify=false`。缓存了旧 SSLContext 的本地进程需重新读取同一路径。见 KI-419。

**不需要填的空项：**短期 `RAG_PROBE_ACCESS_TOKEN`、开发模式下的 Nacos 普通客户端密码和 Milvus token 不造随机值。聊天/图像所用外部凭据不属于本地开户，本次不调用；只有启用真实聊天/图像流程时才需要供应商授权。索引 worker、Memory 投影、版本化授权等业务开关保持原状。
