# r01 本机开发基础设施

全仓个人开发默认复用已有非生产实例。RAG 预检、联调与回归优先使用本机 r01，换任务、分支或模型沿用现有库和服务。数据变化先留恢复点，再按受管迁移就地升级并核对历史、删除与重试状态。范围、权限、时段或恢复条件有冲突时先说明具体影响。详见[全仓规则](../AGENTS.md)和 [T05 旧数据适配及 R04 回执](RAG-ENV-001-R04.md)。

本工作树使用[统一 Compose](../docker-compose.r01.yml)。唯一项目为 `bk-rag-dev-r01`，沿用原网 `bk-rag-dev-r01_bk`。14 个常驻服务各用一个容器，均有健康检查并按 `unless-stopped` 重启。宿主端口只绑定 `127.0.0.1`，不发布到 Windows WLAN。未启动 Gateway、Agent 等整套业务 JVM。

## 日常启停与只读复验

T05 房源回查沿用此工作台和 MySQL。开发只读账号限本次工作台私网地址，换址或账号漂移时探针会拒绝，不自动重建或扩大授权。见[只读联调回执及复验方法](rag-t05-live-keyword.md)。

在仓库根目录执行。使用支持 `extends`、`!override`、`!reset`、`pre_stop` 和 `--wait` 的 Docker Compose（本机实测 v5.5.1）。本地受限 `.env` 设置以下两项。终端若设置了同名变量，先清除覆盖。

```dotenv
COMPOSE_PROJECT_NAME=bk-rag-dev-r01
COMPOSE_FILE=docker-compose.r01.yml
```

```sh
docker compose config -q
docker compose up -d --wait
docker compose ps -a
docker compose logs --tail 80 config-init auth-service rag-service
docker compose logs -f --tail 50 mysql-mcp
```

`config-init` 只回读并比对已有的 Auth、RAG 模板，缺失或不一致时阻止应用启动。`volume-init` 和 `rocketmq-store-init` 分别处理构建卷与 Broker 卷根目录权限。三项成功后均应显示 `Exited (0)`。开户任务 `minio-init`、`mysql-mcp-init` 仅显式运行，不要对整组启用 `init`。不打印带密的 `docker compose config`，也不要导出完整 inspect 环境。

```sh
python -I -B scripts/deploy/r01-nacos-sync.py check
python -I -B scripts/verification/r01-workbench.py
python -I -B scripts/deploy/rag-dev-mcp.py --verify-only
python -I -B scripts/deploy/rag-dev-minio-verify.py --read-only
python -I -B scripts/verification/host-redis/r01_acl.py
docker compose exec -T rocketmq-broker sh mqadmin clusterList -n rocketmq-namesrv:9876
docker compose exec -T rag-workbench sh build-rag.sh
docker compose exec -T rag-workbench sh scripts/verification/rag-workbench-es.sh
```

停机前结束工作台构建、宿主调试进程。若已启用转发，先执行 `python -I scripts/verification/host-dubbo/bridge.py down`。下列命令保留数据与缓存。Docker 引擎重启不会自动重跑一次性任务，依赖异常时从根目录再执行 `up` 并检查健康状态。

```sh
docker compose stop
docker compose ps -a
docker compose up -d --wait
docker compose ls -a
```

**停机判读**　主动停机时 JVM 可显示 143。单机 Milvus 2.4.17 在已有通道无法转移时，QueryNode 等待 15 秒后可能退出 1（KI-423）。不要清卷、卸载集合或把它当成初始化任务成功。再次启动后须核对健康、集合和索引。三个一次性任务仍须全部退出 0。

## 原卷接管和回退

这份编排只用于已开通的 r01。原网络和 12 个卷都声明为外部资源。空机或名称不匹配时应停止，不要创建同名空卷。项目归属查容器标签，历史卷仍保留原来的 Compose 标签。

| 服务 | 原卷全名 |
|---|---|
| MySQL、Nacos、ES | `bk-rag-dev-r01_mysql-data`、`bk-rag-dev-r01_nacos-data`、`bk-rag-dev-r01_elasticsearch-data` |
| Milvus、etcd、专用 MinIO | `bk-rag-dev-r01_milvus-data`、`bk-rag-dev-r01_milvus-etcd-data`、`bk-rag-dev-r01_milvus-minio-data` |
| Redis | `bk-rag-auth-r01_redis-data` |
| 业务 MinIO、Broker | `bk-rag-infra-r01_minio-data`、`bk-rag-infra-r01_rocketmq-broker-data` |
| 工作台 Maven 缓存、两个构建目录 | `bk-rag-workbench-r01_maven-cache`、`bk-rag-workbench-r01_common-target`、`bk-rag-workbench-r01_rag-target` |

保留已核对的 `APP_VERSION` 和本地应用镜像、MCP 镜像、`auth-service/target/auth-service-1.0.0-SNAPSHOT.jar`、服务身份文件、原 TLS 文件与 ACL。Auth 沿用原本机 MySQL 管理身份，未新建或扩权；仅 Auth 与 Redis 使用 `RAG_LOCAL_REDIS_PASSWORD`，来源为原受限 `.secrets/rag-auth-r01/redis.env`。Auth 的 `R01_REDIS_TRUSTSTORE_PASSWORD` 沿用原 JKS 口令。勿将宿主 Redis 普通账号、授权读写账号互换。工作台不读取这些文件。

1. 切换前以当前用户、SYSTEM 和管理员可读的本地目录备份 `.env`、旧编排、转发映射、TLS、ACL 和本机账号文件。核对容器 ID、项目与服务标签、工作目录、镜像、网络 ID、卷名、创建时间、挂载点和端口。记录 ES 集群及索引 UUID、Milvus 集合 ID、控制表行数和各库 `bk_schema_migration` 的版本、摘要与时间。账本由 MySQL 内的管理进程核对，工作台只验受限身份。
2. 依次停旧转发、工作台、应用及附属服务；确认端口和网络别名已释放。切换根 `.env` 后统一启动。核对全部资源前后相同，再按先前核实的 ID 移除已退出的旧项目容器，不带卷参数。不可让同一卷同时挂到新旧写入者。不要执行 `down -v`、清卷、重新开户或重跑初始化清单。
3. **失败回退**　先停转发和统一项目，检查 `docker compose ps -a` 以及网络无活动端点。按服务名用 `docker compose rm -f` 仅移除接管的已停附属容器，保留六个核心卷和原网。还原受限备份的 `.env` 和原编排，按原项目名与配置文件恢复核心、Auth/Redis、基础设施和工作台。已保留的旧容器可按原 ID 启动，已移除的用备份定义和原卷重建。转发映射按恢复后的提供者重新生成。复核同一组 ID、账本、授权和健康状态，若有差异先停写排查。配置备份不包含业务数据。

2026-12-22 切换及停启复核覆盖 33 个受管 ES 索引、1 个营销索引、33 个 Milvus 集合、10 库 267 条迁移记录（其中 `bk_rag` 2 条），两张 RAG 控制表均为 0 行。原网络和卷未变。工作台测试明细见[契约记录](r01-rag-workbench.md#默认契约测试)。本轮未灌数、未调用模型，T05-DEV 未执行。

本机 MCP 的旧容器镜像 ID 与同版本本地标签当前指向的 ID 不同。切换前在无网络、只读的临时容器比对五个 Python 文件的 SHA-256，均与旧容器相同。统一项目使用现有本地标签，复核匿名拒绝、认证查询与写语句拒绝。未重建镜像或重置账号。

## 地址和账号

真实值在本工作树被 Git 忽略的根 `.env` 或表中指定的受限文件；不要把整个 `.env` 注入任意容器，也不要把管理口令写进 Nacos。本机应用运行前应通过开发工具显式加载对应变量，Java 本身不会自动读取 `.env`。

| 用途 | 宿主机 / 开发网络 | 凭据来源与开发边界 |
|---|---|---|
| MySQL | `127.0.0.1:3306` / `mysql:3306` | 本机数据库管理 `MYSQL_USER=root`，`MYSQL_PASSWORD` 与 `MYSQL_ROOT_PASSWORD` 一致。**不是给新应用分发的共享凭据**。RAG 用 `RAG_MYSQL_USER/PASSWORD`（`rag_runtime`）；平台应用及来源只读视图分别用 `PLATFORM_OPERATIONS_DB_USER/PASSWORD`、`PLATFORM_OPERATIONS_SOURCE_DB_USER/PASSWORD`。使用现有受管库和表，不重跑空卷迁移。 |
| Nacos | API `127.0.0.1:8848`，控制台 [localhost:18080](http://127.0.0.1:18080) / `nacos:8848` | 管理员 `NACOS_ADMIN_USERNAME/PASSWORD`，A2A `NACOS_USERNAME/PASSWORD`；目标是已存在的 `BK-AGENT / DEFAULT_GROUP`。客户端鉴权未开启时 `NACOS_CLIENT_*` 留空，不借用管理账号。 |
| Redis | 宿主只用 TLS `127.0.0.1:6380`；容器经 `redis:6380` 和其挂载的 CA | 宿主普通应用用 `REDIS_USERNAME/PASSWORD`、`REDIS_TLS_CA_CERT`，当前仅获 `rag:dev:*` 测试键空间。根文件的 `SPRING_DATA_REDIS_*` 和 PEM trust bundle 用于宿主 Spring 客户端，**不应原样注入容器**。`REDIS_ADMIN_USER/PASSWORD` 仅运维；`authz-writer`、`agent-authz-reader` 分别用 `AUTHZ_REDIS_WRITER_PASSWORD`、`AUTHZ_REDIS_READER_PASSWORD`。Auth 保留自己用于令牌撤销的连接，`REDIS_EXPOSED_PORT=6379` 是主模板选项，不代表本机已经开放明文端口。 |
| 业务 MinIO | API [localhost:19000](http://127.0.0.1:19000)，控制台 [localhost:19001](http://127.0.0.1:19001) / `minio:9000` | 运维用 `MINIO_ROOT_USER/PASSWORD`；业务用 `MINIO_ACCESS_KEY/SECRET_KEY`，桶是 `MINIO_BUCKET`（默认 `generated-assets`）。权限限定目标桶及媒体产物路径，不含 IAM 管理；私有对象 URL 不是匿名授权。不同业务若使用同样受限的产物契约，可复用应用身份，不复用 root。 |
| RocketMQ | `127.0.0.1:9876` / `rocketmq-namesrv:9876`，Broker 公告 `rocketmq-broker:10911` | 当前无账号密码。客户端从 NameServer 拿到 Broker 服务名后须能解析它；Docker 网络内直接可用，宿主 Java 客户端使用下文的进程级名称映射，不修改全局 hosts。仅注册了 NameServer 不等于能收发。 |
| Elasticsearch | [localhost:9200](http://127.0.0.1:9200) / `elasticsearch:9200` | 本机回环开发模式不启用内置用户认证。营销索引 `marketing_content` 与 33 个受管 RAG 索引分别核对；单节点有未分配副本时可能为 `yellow`，不应因此删除索引或改动检索 schema。 |
| Milvus、其专用 MinIO 和 etcd | `127.0.0.1:19530` / `milvus:19530`；健康端口 `9091` | 本地 Milvus 不要求 `RAG_MILVUS_TOKEN`，数据库 `default`。内部 `milvus-minio:9000` 使用 `MILVUS_MINIO_ROOT_USER/PASSWORD`，不是业务 MinIO；`milvus-etcd:2379` 无账号，二者不发布宿主端口。 |
| MySQL MCP | [localhost:18081/mcp](http://127.0.0.1:18081/mcp) / `mysql-mcp:8000/mcp` | 客户端用 `MYSQL_MCP_TOKEN` 作 Bearer；服务端仅以 `mcp_ro`、`MYSQL_MCP_PASSWORD` 读白名单九库（不含 `bk_rag` 或系统库）。无 Token 拒绝，写语句拒绝；不将数据库 root 传给常驻 MCP 服务。 |
| Auth、RAG | [Auth 就绪](http://127.0.0.1:9101/actuator/health/readiness)、[RAG 就绪](http://127.0.0.1:9018/actuator/health/readiness) | 房源及 Memory 的开发管理员复用本机 `.secrets/rag-auth-r01/account.env` 的业务登录，由 `/auth/login` 发短期 token。RPC 签名不混用，见[六组签名与空间表](rag-dev-credential-map.md)。普通 RAG 使用两种非 Pro 模型共享的 `SILICONFLOW_API_KEY`，不再挂载建空间专用预算；历史的 132 个预扣槽不是供应商余额。 |

## Nacos 全量服务模板同步

在 [Nacos 控制台](http://127.0.0.1:18080) 选择 namespace ID `BK-AGENT`，进入配置列表并筛选 `DEFAULT_GROUP`。12 个 Data ID 与各服务的启动导入一一对应，见[模板表](../nacos/README.md#当前配置)。例如 RAG 的密码在 `.env` 的 `RAG_MYSQL_PASSWORD`，控制台应显示 `${RAG_MYSQL_PASSWORD:}`，**不应显示密码原值**。MySQL MCP、RocketMQ、MinIO 由同一项目管理，不会向 Nacos 导入服务 YAML。

- **只改密码/连接变量：**更新本机受限配置，只让实际消费该变量的进程重新取得环境。若模板没有变化，不需要重新发布。Auth Redis 撤销用户继续使用原有的专用身份；宿主 `rag:dev:*`、授权 writer/reader 和存储管理员都不能替代它。
- **改 YAML：**从仓库根用 r01 专用同步工具，只发布根 `.env` 中明确选择的 12 项。先检查差异，来源未知的在线变更不覆盖。统一栈的 `config-init` 只检查 Auth 和 RAG，不能用来发布。
- **验证分两层：**12 项逐字回读相同表示配置中心已同步。运行中的 Auth 和 RAG 另验客户端快照、实际业务认证/数据源与 readiness；未启动的 10 个业务服务只能确认静态配置接线，不能据此认定已通过业务联测。r01 没有向未启动服务预授权 Redis 排名写入、限流或数据库读写的额外权限。

在本工作树根目录用 Windows Python（带 PyYAML）和 Docker Desktop 执行。**日常只读检查**不需要管理员交互，也不打印配置正文：

```bash
python -I scripts/deploy/r01-nacos-sync.py check
```

`same/skip` 表示线上与模板相同；退出码 0 表示整组一致。更新已存在的模板时，先确认**上一次发布且复核过的 Git 提交**和一个新建的、Git 忽略且仅本机授权账户可读的备份目录，再执行（Git Bash，下面两个变量由操作者提供）：

```bash
python -I scripts/deploy/r01-nacos-sync.py check --base-ref "$PREVIOUS_PUBLISHED_SHA"
python -I scripts/deploy/r01-nacos-sync.py apply --base-ref "$PREVIOUS_PUBLISHED_SHA" --backup-dir "$PRIVATE_BACKUP_DIR"
python -I scripts/deploy/r01-nacos-sync.py check
```

只获准更新 Media 时，在上面的 `check` 和 `apply` 命令都加 `--only media-worker-service.yaml`，保留 `--base-ref`，写入仍须受限备份。工具会只读核对其余 11 项；最后不带 `--only` 的 `check` 用于全量回读。

r01 默认不启动媒体服务，`media.integration.mode=local` 只使用模拟图。真实生图默认使用硅基流动 `Kwai-Kolors/Kolors`（`https://api.siliconflow.cn/v1`）。获准复用本机硅基流动密钥时，在根 `.env` 的 `SILICONFLOW_API_KEY` 定义之后写 `SYSTEM_IMAGE_API_KEY=${SILICONFLOW_API_KEY}`，由 Compose 展开。不要沿用旧聊天网关的密钥。实际调用需以 `real` 模式启动更新后的媒体服务，配置同步本身不验证真实生图或消息消费。

带可信基线的检查返回 2 表示有可应用的差异；返回 1 则按输出审查阻断/错误项。同步按 Data ID 独立写入，不是十二项事务，失败后先回读，不删除配置或强行覆盖新版本。不要填写 `public`，也不要用 `envsubst` 展开凭据。

**尚未启动的 JVM：**另有 [r01 环境覆盖](../docker/dev-infra/service-env.r01.yml)，与主 `docker-compose.yml` 合并可检查指定业务的私网地址、TLS 公证书挂载和按服务注入的变量。当前 `DEV_APP_MYSQL_USER/PASSWORD` 只属于 **Agent 宿主开发**，不能交给其他业务 JVM。其他通用业务域不继承它、不回退宿主 root；RAG、平台经营和运行中的Auth 继续使用各自的接线。Agent、平台的业务 Redis 各用自己的一对凭据。不要用这套组合启动整套 `full` 或重复启动 Auth；已有 Auth、RAG 的日常命令如下。

## Windows 宿主 JVM 联调

| 目标 | 宿主接线 | 已验证的边界 |
|---|---|---|
| Auth / RAG Dubbo | `RAG_DUBBO_REGISTRY_ADDRESS="nacos://127.0.0.1:8848?namespace=BK-AGENT&group=DEFAULT_GROUP&register=false"`。Windows 通过 Nacos 订阅，受控消费端适配只转换已识别的 provider 到 `127.0.0.1:21881`、`:21898`；不是 per-interface 直连。 | Windows 用实际 RAG、Agent 制品，Auth 返回并验签 ADMIN DTO。RAG 对无账本记录返回鉴权后的 `NOT_FOUND`；错签被拒，未注册版本返回 `NO_PROVIDER`。容器客户端不启用适配，仍走私网原端口 `20881/20898`。 |
| 本机 RAG 调试进程 | `host-r01` profile 独立监听 `127.0.0.1:19018`，不抢容器 HTTP `9101/9018`。选择 `FORCE_INTERFACE`、不注册、不导出、不启动 worker；不加载供应商真实密钥。 | `--verify` 启动时检查 liveness，退出后检查端口释放、provider 名单不变。**此模式不是新的 RAG 服务端**：原生 readiness 要求导出 RPC，因此不把 consumer-only 的 readiness 503 改成 UP。 |
| Agent MySQL | Windows 用 `DEV_APP_MYSQL_USER/PASSWORD`，受管用户 `agent_host_jvm` 限定实测来源。宿主 Java 连接应映射到进程内 `MYSQL_USER/PASSWORD`，只传 Agent，用 `bk_agent`；不能把根 `.env` 的宿主管理账号整体导出给 JVM。 | 本机 Connector/J 经 TLS 成功，26 张表共 68 项表权，合成行插入/更新/读取后回滚。8 个越权反例被拒，包括 `bk_auth`、`bk_rag`、迁移表、DDL、物理 DELETE。该 Host 限制不证明同一账号允许 Docker 容器来源；不把它扩大为 `%`。 |
| 业务 Redis | Agent 选 `AGENT_REDIS_USERNAME/PASSWORD`；平台选 `PLATFORM_OPERATIONS_REDIS_USERNAME/PASSWORD`。宿主各自映射到 Spring 的 Redis username/password，并保持 TLS 和 CA；**不要仍使用普通宿主 `SPRING_DATA_REDIS_USERNAME/PASSWORD` 或授权 reader/writer**。 | Windows 用实际 Spring Data/Lettuce 跑计数、限流/到期和三类排行读写，8 项真实越权操作 `NOPERM`。真实服务仍保持原有开关。见[精确命令、键范围与验证入口](../scripts/verification/host-redis/README.md)。 |
| ES / Milvus | Milvus 回环端口可连接；ES 的 `127.0.0.1:9200` 只适合普通客户端，**不适合宿主 RAG 的生产 HC4**。 | Windows `ENDPOINT_POLICY_DENIED`；容器侧 schema 和无命中检索通过。宿主关键词/混合链路仍 **BLOCKED**，见 KI-420。未修改系统 hosts、路由、网卡、防火墙或 Nacos 出站策略。 |

在仓库根目录复验（Java 17；`verify` 不调用模型、不灌数）：

```bash
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service,agent-service -am -DskipTests package
python -I scripts/verification/host-dubbo/bridge.py up
python -I scripts/verification/host-dubbo/verify.py
python -I scripts/local/r01-host-rag.py --verify
python -I -B scripts/verification/host-redis/verify.py
powershell.exe -NoProfile -File scripts/verification/host-es.ps1 -ContainerControl
```

`bridge.py up` 在统一项目的 `host-dubbo` 档中按需创建两个只发布回环端口的转发容器，核对注册实例与当前容器身份，写本机受限映射。它不把提供者注册成静态清单。Auth 或 RAG provider 重建后先重新 `up`，再重启宿主引用。手工启动业务 JVM 时，使用包含最新 `common` 的制品、`BK_HOST_DUBBO_ENABLED=true`、`BK_HOST_DUBBO_MAP=<工作树绝对路径>/.secrets/host-jvm-r01/dubbo-map.properties` 和 JVM 参数 `-Ddubbo.application.migration.step=FORCE_INTERFACE`；不要传接口直连 `url`。`bridge.py down` 只移除转发器，不触碰 Auth/RAG 卷；完整回退或停止核心栈前先停宿主调试 JVM 和转发器。

Agent 数据库只复核本项时，使用 `bash scripts/deploy/run-init-manifest.sh --mode r01-host-agent --container bk-rag-dev-r01-mysql-1`；预览加 `--dry-run`。不要使用全局 `upgrade` 重演历史。凭据来源受限，不提交真实值。

### Windows 网络边界

r01 统一入口不启用 WLAN 覆盖文件。工作台只走 Docker 私网。`KI-420` 保持 OPEN。

<details>
<summary>独立的历史 WLAN 试验说明，日常 r01 不执行</summary>


普通宿主客户端默认使用 `http://127.0.0.1:9200`，工作台用 `http://elasticsearch:9200`。只有确实要通过电脑自身 IPv4（而非回环）访问的开发程序才做以下操作。此模式**不需要新建网卡**，不需要变更系统 hosts、DNS 或路由。请勿直接把 `127.0.0.1` 改成 `0.0.0.0`，也不要直接 `up` 端口覆盖文件：当前 ES 无内置用户认证。

以下命令都在仓库根目录运行。用 `Get-NetIPConfiguration` 核实当前 WLAN IPv4，再给 `$ip` 赋值；以下为 2026-12-22 本机实测值，DHCP 换址后不能继续沿用。先单独启动原回环 ES 并等待就绪，再配置防火墙和端口；若仅需要容器工作台，无需执行此段。

```powershell
$ip = '10.117.101.85'
# 第一步：在管理员 PowerShell 执行。只安装/验证本地址和 TCP 9200 的入站限制。
.\scripts\local\r01-es-localhost-firewall.ps1 -Action Install -Address $ip
```

确认防火墙检查返回 `ready: true` 后，在该用户平时使用 Docker Desktop 的 PowerShell 中执行：

```powershell
$ip = '10.117.101.85'
python -I scripts/local/r01-es-localhost-publish.py up --address $ip
python -I scripts/local/r01-es-localhost-publish.py check --address $ip
curl.exe --noproxy '*' -I "http://${ip}:9200/"
```

`up` 只重建 r01 ES，核对归属、数据卷、集群与 33 个索引的 UUID，要求 **Docker 和 Windows 两侧恰好只有 `127.0.0.1:9200` 和所选 `IP:9200`**，不接受通配。`check` 不写配置。来自另一台获准测试设备的 `Test-NetConnection <开发机IP> -Port 9200` 应失败，本机对同一 IP 则应成功；没有做过这项对照就不要声称远端拒绝已实测。没有防火墙权限、规则不生效、地址变更或出现其他监听时停止，不将 `curl` 结果当作 RAG 验收。不要与其他管理员并发修改规则或 Docker 发布。Docker 私网内原有客户端不受 Windows WLAN 访问限制管理，应继续只让可信开发容器加入。

**如果调用方是项目 RAG，而不是普通 HTTP 客户端**，发布成功后先执行 `powershell.exe -NoProfile -File scripts/verification/host-es.ps1 -WindowsGuarded`，再在完整宿主 RAG 调试 JVM 里运行 `python -I scripts/local/r01-host-rag.py --guarded-es --verify`。两者均从当前 r01 绑定派生目标、复核防火墙并限定该 IP 的 `/32`；不需要把 WLAN IP 填进共享 Nacos。独立探针成功不等于完整进程成功；未出现进程内 schema/search 成功回执就不标作已通。完整调试另需现有 Auth、Nacos 等依赖就绪（见上方宿主验证步骤）。

**撤销顺序不能反过来。** 用同一个 `$ip`（换址时为上次发布的旧 IP）先执行 `python -I scripts/local/r01-es-localhost-publish.py down --address $ip`；确认原回环绑定恢复且没有残留的非回环映射之后，再在管理员 PowerShell 执行 `.\scripts\local\r01-es-localhost-firewall.ps1 -Action Remove -Address $ip`。不删除卷，不更改 Nacos。不要同时运行基础栈重建和上述命令。

</details>

## 另行授权的初始化与写入烟测

**仅在首次开通或核查变更时运行初始化入口：**业务 MinIO 先 `powershell.exe -NoProfile -File scripts/deploy/rag-dev-minio-prepare.ps1`，再在服务健康后 `docker compose --profile init run --rm --no-deps minio-init`；不会用随机值接管同名旧身份。`python -I scripts/deploy/rag-dev-minio-verify.py` 可复测应用上传、下载、匿名/越权拒绝，并仅清理本次测试对象。MCP 首次运行 `python -I scripts/deploy/rag-dev-mcp.py`，以后可用 `--verify-only` 复测认证/查询。Redis 沿用统一项目的原卷和受限 CA/账户，不用主栈另起一套 `redis` 或对未知服务执行权限重置脚本。

**消息烟测：**当前 r01 已建专用 `bk_rag_r01_dev_test`（1 个读队列、1 个写队列）及 `bk_rag_r01_dev_test_cg`。只有重新创建空 Broker 卷时才需补这两项，先用 `mqadmin clusterList` 确认目标为本机 `bk-rag-r01` / `broker-r01`。只有已获准为新卷补建测试资源时才在仓库根目录执行下列命令。

```bash
docker compose exec -T rocketmq-broker sh -c 'sh "$ROCKETMQ_HOME/bin/mqadmin" updateTopic -n rocketmq-namesrv:9876 -c bk-rag-r01 -t bk_rag_r01_dev_test -r 1 -w 1'
docker compose exec -T rocketmq-broker sh -c 'sh "$ROCKETMQ_HOME/bin/mqadmin" updateSubGroup -n rocketmq-namesrv:9876 -c bk-rag-r01 -g bk_rag_r01_dev_test_cg'
```

当前验收未在业务主题生产或消费消息。Broker 不自动建主题/组；以后启动 Agent/Notification 时需先准备 `bk-agent-session-stream`、`agent-service-session-stream` 和 `notification-service-workflow-events`；启动 Media 时需准备 `media_generate_task` 和 `media-worker-consumer-group`。这些不是烟测资源，也未算作本次业务联验。

测试资源就绪后运行 `bash docker/dev-infra/rocketmq-smoke.sh container` 或 `bash docker/dev-infra/rocketmq-smoke.sh host`。宿主模式只为测试 JVM 指定 `-Djdk.net.hosts.file=<仓库绝对路径>/docker/dev-infra/rocketmq-hosts`，将 `rocketmq-broker` 解析为回环地址。不支持该解析配置的宿主 SDK 应在开发 Docker 网络运行，不能仅改 NameServer 地址就假定可用。

**Redis 客户端证书校验：**以 `REDIS_TLS_CA_CERT` 为信任锚，并保持主机名校验。r01 的 CA 公证书已用原密钥补上严格验链所需的 `keyCertSign,cRLSign`，宿主 Python 和 Java 都已验证，不要设置 `verify=false`。缓存了旧 SSLContext 的本地进程需重新读取同一路径。见 KI-419。

**不需要填的空项：**短期 `RAG_PROBE_ACCESS_TOKEN`、开发模式下的 Nacos 普通客户端密码和 Milvus token 不造随机值。聊天/图像所用外部凭据不属于本地开户，本次不调用；只有启用真实聊天/图像流程时才需要供应商授权。索引 worker、Memory 投影、版本化授权等业务开关保持原状。
