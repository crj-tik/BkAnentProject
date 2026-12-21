# 牛逼dot 任务书｜搭建 RAG-TEST 并接收后续提测

**首单 RAG-ENV-001 · 修订 4 · 接单人 牛逼dot · 本轮只搭环境**

[免费托管检索验证单 RAG-FREE-001](rag-free-search-probe.md) 独立安排，本首单不执行。保留修订 4 锁定的原版 A 提交和测试组件。

> **牛逼dot，保留你正在开发的其他任务。** 使用独立会话处理 RAG，现有任务优先。本版替代原先“立即执行”的调度要求。已按旧版开工时先清点现状，复用已确认的 RAG 专用资源，禁止为切换版本拆掉原有环境。无法安全并行时先回报排队原因，原任务照常进行。

请在你所在的电脑上，实际搭建一套可重复启动、可复核、能回退的独立测试环境。先完成下文 E0～E6，保留环境，按第 4 节回传首单回执。遇到阻塞时继续做不依赖该项的工作，集中报告剩余缺口。不要只返回安装建议，也不要等本地助手交付测试数据才开始准备。

本轮允许拉取项目、在专用测试区配置依赖、构建原版、启动隔离实例、核查基础健康与注册信息。**止于环境回执**。不执行检索、造流量、灌入专项数据、压测、故障演练或业务试点，不发收费模型推理请求，不改业务源码、公共契约、迁移、部署脚本或已有服务。第 5～7 节用于后续有明确提测单时执行。

**修订 4 变更。** 不部署本地 Embedding 或 Reranker，不下载权重，不加入旧重排网络。仅 `rag-service` 经 HTTPS 调用硅基流动 `BAAI/bge-m3` 和 `BAAI/bge-reranker-v2-m3`，保留 ES 和 Milvus。R02 中的 Docker、磁盘、构建网络等阻塞需分别复查。本单只确认配置及连通前提，禁止发送推理请求、装载数据或动用其他任务资源。

**适用范围（T05 分段后）**　第 3～4 节的五 JVM、R04 READY 及恢复检查仍是完整环境要求，第 5～6 节关于「T05 通过才开发」的旧表述仅指现在的 T05-DEV 开发准入，不要求先取得 R04 READY。T05-LIVE 仍需完整真实环境，在首次正式对比或验收（包括 T13 真实 A/B）前通过。以现行[任务依赖表](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md)和[T05 分段执行单](rag-t05-001-handoff.md)区分两者；本环境单的权限和历史回执不变。

## 1. 认准项目和责任

| 项目 | 约定 |
|---|---|
| 代码仓库 | [crj-tik/BkAnentProject](https://github.com/crj-tik/BkAnentProject)。本项目集成主线为 `dev-fix`，不使用 `main`。本地目录可能叫 BkAgentProject，以 Git 远端为准 |
| RAG 方案和开发 | `codex/upgrade-isolated-rag-retrieval`，从 `dev-fix` 的 `c55239ab034819138a5382351f06fee7e7188b64` 建立。后续按提测单锁定候选 SHA，验收后通过 PR 合入 `dev-fix` |
| 原版检索基线 A（硅基流动） | `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`。修订 4 的构建、配置、镜像和回退点均固定此提交。旧 `7c59c30e1a69de948261f68eb0af6e5e74b81394` 只用于对照源码，不能加载新模型名。不得以分支头替代 |
| 本地助手 | 维护方案、源码、可复用测试、造数规则、开发数据与提测单，执行本地检查，分析失败并提交修复，确认是否进入下一阶段，负责最终合并请求 |
| 牛逼dot | 管理隔离环境、固定原版、独立复核数据、保管封存集、执行指定版本、收集证据、回退与出具回执。发现代码问题交回本地，禁止在测试机临时改源码使结果通过，禁止推送产品分支或执行主线合并 |
| 用户 | 首次转发本任务。只在涉及外部资源授权、既有环境风险、费用或范围变化时做决策。无需手工准备样本、传递密码或复制整份日志 |

从专项分支的**任务书提交**读取本文和关联方案，原版 A 仅用于部署。A 早于本任务书，禁止从 A 或旧版 `dev-fix` 取执行指令。到项目根目录阅读 [AGENTS.md](../AGENTS.md)、[部署说明](linux-deployment-init.md)、[日志规范](runtime-logging.md)、[LR-539](logic-rationale.md) 及 [KI-242、KI-258、KI-412](known-issues.md)。项目改造依据为 [提案](../openspec/changes/upgrade-isolated-rag-retrieval/proposal.md)、[设计 D1～D7](../openspec/changes/upgrade-isolated-rag-retrieval/design.md)、[任务依赖表](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md)。历史验收记录仅供定位，不能当作本机的通过证据。

## 2. 开始前的保护措施

### 与在研任务共用电脑时的执行顺序

| 情况 | 牛逼dot 可以做什么 | 何时停下 |
|---|---|---|
| 刚收到任务 | 建立独立会话、专属目录和终端。只读核对正在构建或测试的服务、机器负载、引擎与资源归属。记录其他任务的匿名代号及保护对象 | 归属不明的资源按其他任务资源保护，不查看无关代码、日志正文或凭据 |
| 其他任务正在开发且有余量 | 在专用目录核对提交、准备配置和串行构建。先记录 CPU、内存、磁盘及网络余量，给 RAG 设定资源上限、原任务保留量与停止条件 | 无法限制资源占用、同引擎已有同名栈、端口或配额冲突时，只做无冲突的准备 |
| 其他任务正在联调、构建高峰或压测 | RAG 批量拉镜像、全量编译、导数、模型批调用、压力及故障演练排到独占窗口，记录恢复条件 | 未取得独占窗口不得出具性能结论。压力和故障演练另需授权测试单 |
| 运行中发生争用 | 停止新增 RAG 请求，暂停本单独占的高负载作业，必要时只停已核实归属本单的服务。标出受干扰时段和失效结果 | 禁止为 RAG 停止他人进程、改全局限制或重启主机、Docker Desktop、WSL。恢复前重新核对环境、版本和水位 |
| 完成或挂起 | 对比操作前后受保护容器 ID、启动时间、映射端口与卷。无余量常驻时保留配置、镜像及数据，按需启动，回执写明当前状态 | 如其他任务自行换版，记录可归因的变化。不能确认影响时保留待核项，不得宣称未影响 |

**工作区规则**　使用独立克隆或专属工作树。禁止在其他任务目录内切分支、拉取合并、暂存、提交、stash、reset、clean、覆盖未跟踪文件或改远端。单独使用 Maven 本地仓库、构建输出与测试日志。不写全局 Git、Maven、Docker 或系统环境配置。不要切换其他终端的默认 Docker context，专用会话通过进程环境指定引擎，核实实际目标。不要继承其他项目的 Compose 项目名、覆盖文件或凭据。

**运行隔离规则**　除以下资源外，核实 RocketMQ、Redis、对象存储、后台定时作业、模型并发和配额不会跨任务串用。资源不明或配额不足时按第 4 节回报已完成项、排队项和恢复条件。再次唤起后从未完成步骤继续。

### 基础设施保护清单

1. **先确认目标。** 记录机器代号、Docker context 和引擎实际所在主机，核对已有容器、网络、卷、监听端口、Nacos 命名空间及现用目录。不能只看当前文件夹。发现已有同名项目时先隔离，禁止覆盖、复用数据或停止无关工作负载。
2. **优先独立 Docker 引擎。** 干净专机、专用虚拟机或隔离 Docker 引擎均可。Windows 可用 WSL2 + Linux 容器，仓库放在 Linux 文件系统并保留 LF。另开 WSL 发行版仍可能共用 Docker Desktop 引擎，必须核实。若同机共享，逐项证明项目、端口、卷、网络、配置、服务注册、索引、集合及账号分离后才能启动。
3. **注意现有项目名约束。** [Compose](../docker-compose.yml) 默认名为 `bk-anent-dev`，[升级脚本](../scripts/deploy/apply-migrations.sh) 默认容器为 `bk-anent-dev-mysql-1`，[清单执行器](../scripts/deploy/run-init-manifest.sh) 使用容器模式时校验项目及服务标签。下文命令假定专用引擎、默认项目名。共享引擎不能直接照跑，也不能仅改 `-p` 后照用升级命令。无法证明隔离就暂停有副作用的操作，保留调查结果。
4. **保护数据和凭据。** 仅使用测试身份和测试资源。端口默认绑定回环地址。禁止生产数据、真实客户信息、公开端口、复用其他项目私钥、删除已有卷、全局清理、关闭鉴权或绕过校验。只在受限本机文件或密钥管理器保存秘密。不得把完整环境变量、容器 inspect、配置导出、证书、私钥、Token 或真实请求正文写进聊天、工单或 Git。
5. **保证可恢复。** 记录部署前资源清单。采用单独的测试目录、可保留的卷和版本化配置快照。对已有测试资源的变更先留回退点。首次碰到需改现有系统全局设置、使用非测试空间或删除资源的情况，先报告影响和可替代方案。

## 3. 首单执行表

执行顺序为 **E0 → E1 → E2 → E3 → E4 → E5 → E6**。E1 完成后仅在第 2 节资源预算和窗口允许时并行拉取镜像、准备测试配置和编译原版。E3 各组独立启动。某组缺权限时继续其他组，依赖缺失的项保留阻塞状态。

### E0　清点硬件、软件与网络

- 记录 OS、架构、CPU 核数、物理及当前可用内存、Docker/WSL 实际资源上限、Docker 数据盘可用量、现有负载。向量和重排均无本地显存要求。
- 参考项目 full 档建议的 16 GB 内存、30 GB 可用磁盘，另外评估构建峰值与索引占用。以实测余量决定是否分批启动。资源不足先做组件准备，不能将分组结果写成并发全链路实测。
- Bash 4+、Git、JDK 17、Maven 3.9+、Docker Engine 24+、Compose V2 接口、镜像与 Maven 仓库访问。核对引擎所在 Linux 内核的 `vm.max_map_count`，项目要求至少 262144。未授权不做全局持久化修改。
- 从实际运行网络确认 DNS、路由、模型服务测试权限和额度来源。先查配置及网络条件，模型输出留给后续专项。记录阻塞点，不要求用户发送任何明文凭据。

### E1　取得并锁定原版

以下为 Bash 示例，在专用仓库内分段执行，任一步失败先查明原因。若无仓库，先使用已授权的 Git 身份克隆第 1 节仓库。不要切换用户正在开发的工作区。

```bash
git fetch origin dev-fix codex/upgrade-isolated-rag-retrieval
git branch --remotes --list origin/dev-fix origin/codex/upgrade-isolated-rag-retrieval
HISTORICAL_SHA=7c59c30e1a69de948261f68eb0af6e5e74b81394
BASE_SHA=b2b838bb7adfc2950cf6f6fca618a9c596b05bc8
git rev-parse --verify "${BASE_SHA}^{commit}"
git merge-base --is-ancestor "$HISTORICAL_SHA" origin/dev-fix
git merge-base --is-ancestor "$HISTORICAL_SHA" "$BASE_SHA"
git diff --exit-code "$HISTORICAL_SHA" "$BASE_SHA" -- common pom.xml ':(glob)**/pom.xml' auth-service/src/main listing-master-service/src/main memory-service/src/main agent-service/src/main rag-service/src/main/java/com/bkanent/rag/retrieval
git merge-base --is-ancestor "$BASE_SHA" origin/codex/upgrade-isolated-rag-retrieval
git worktree add --detach ../bk-rag-test-A-sf-r4 "$BASE_SHA"
cd ../bk-rag-test-A-sf-r4
git rev-parse HEAD
git status --short --branch
```

确认 HEAD 与完整 SHA 完全一致，工作树无源码差异。若目录已存在，先核对用途和 HEAD，禁止清空重建。记录工具版本。使用项目的 Maven 设置和 [Dockerfile.prebuilt](../Dockerfile.prebuilt)，首轮只构建，跳过测试。

```bash
mvn -gs .mvn-settings.xml -s .mvn-settings.xml "-Dmaven.repo.local=$HOME/.cache/bk-rag-test/m2" -DskipTests package
```

核对 `rag-service`、`auth-service`、`listing-master-service`、`memory-service`、`agent-service` 的可执行 JAR，记录各自 SHA-256。使用干净构建目录，镜像会复制各模块 `target/*.jar`。不混入历史包。依赖或构建失败时保留模块、错误摘要、命令及退出码，继续准备可独立的基础设施。

### E2　初始化专用配置和身份

仅在 E0 已确认隔离的 Linux 环境执行。下例为首次创建专用运行配置。目录已有文件先核对归属，脚本会更新 APP_VERSION。

```bash
umask 077
mkdir -p "$HOME/.config/bk-rag-test"
export BK_ENV_FILE="$HOME/.config/bk-rag-test/runtime.env"
bash scripts/deploy/run-init-manifest.sh --mode fresh --dry-run
bash scripts/deploy/init-environment.sh --profile full
java scripts/security/ServiceIdentityKeygen.java
```

每次换终端都要重新指定受限 `BK_ENV_FILE`。Windows 原生生成身份可用 [New-ServiceIdentities.ps1](../scripts/security/New-ServiceIdentities.ps1)。首次建立身份后保持密钥稳定，切换代码版本不重新签发。初始化脚本不会补齐下表所有外部依赖。

| 检查对象 | 必须落实的配置 |
|---|---|
| 镜像与身份 | 以本次 SHA 设置 `APP_VERSION`，核对镜像引用、`.secrets/service-identities/public-keys.env`、对应服务私钥只读挂载和身份 key ID。检查是否有宿主机环境变量覆盖测试配置 |
| Redis | 准备测试专用 `.secrets/redis/acl/users.acl` 及 `.secrets/redis/tls/` 下的 `server.crt`、`server.key`、`ca.crt`、`truststore.jks`。证书覆盖实际主机名，应用信任链与 ACL 账号一致。6379 与 6380 用途分别确认。禁止空文件占位或关闭 TLS |
| MySQL | 确认 `MYSQL_DB_RAG` 默认 `bk_rag`、`RAG_MYSQL_USER` 与 `RAG_MYSQL_PASSWORD` 匹配已授权专用账号。生成密码不代表数据库已经创建账户并授予权限。缺账号走批准的测试账号配置流程，不用 root 代替 RAG |
| Nacos | 使用独立 Nacos 测试实例，确认实际 namespace ID 为 `BK-AGENT`，[A2A 初始化脚本](../scripts/deploy/init-nacos-a2a-auth.py) 对此有固定校验。group 为 `DEFAULT_GROUP`。按各服务实际 import 显式填入空格分隔的 `NACOS_CONFIG_DATA_IDS`，初始核对 `auth-service.yaml rag-service.yaml listing-master-service.yaml memory-service.yaml agent-service.yaml`。只发布本轮所需模板，禁止扫目录、写共享 public 或覆盖其他环境 |
| RPC 与权限 | 逐对核对 RAG→Auth、Agent/Listing/Memory→RAG 的签名、Auth 响应、Memory 候选许可的密钥与 ID。分别核对服务身份和 RPC 凭据。记录版本化授权开关及各端是否一致，本轮保持原值 |
| 模型 | 仅向 RAG 注入 `SILICONFLOW_API_KEY`，旧 `SYSTEM_EMBEDDING_*` 和 `SYSTEM_RERANK_*` 不再生效。核对 `RAG_HTTP_ALLOWED_HOSTS`、DNS 和公网 TLS 出口 `api.siliconflow.cn:443`，不得给该域名加内网 CIDR。`POST /v1/embeddings` 固定 `BAAI/bge-m3`，省略 dimensions，校验 1024 维。`POST /v1/rerank` 固定 `BAAI/bge-reranker-v2-m3`。分别核对模型权限和额度，缺权限时标记待接入，不切换替代模型 |
| 评分版本 | 新评分版本 `siliconflow-bge-reranker-v2-m3-relevance-v1`。候选正文随请求发往云端，确认数据外发范围。环境单不运行模型探针。待后续授权，按[重排验收](linux-deployment-init.md#siliconflow-rerank)验证分数后再登记 Memory 的 `MEMORY_RAG_SEMANTIC_SCORING_VERSIONS`。旧 LOGIT 版本不适用，未登记时记忆语义结果会被拒绝 |
| 向量隔离 | 使用新集合后缀 `_sf_bge_m3_v1`，禁止复用旧向量与已完成的旧账本。按[迁移说明](linux-deployment-init.md#siliconflow-embedding)准备隔离存储，实际建集合与回填等后续授权单。实测时以数据根目录 `execution.json` 为运行条件，原 T06 清单中的两项模型仅作历史记录 |
| 运行边界 | 核对 ES、Milvus 容器地址和网络限制、各业务库、后台 worker、消息主题及出站目标。防止消费其他环境的消息或触发真实通知。无关对话模型、训练平台和新中间件均不在首单范围 |

配置完成后只输出校验状态和服务名，禁止将展开后的配置写进报告。

```bash
docker compose --env-file "$BK_ENV_FILE" --profile full --profile rag config --quiet
docker compose --env-file "$BK_ENV_FILE" --profile full --profile rag config --services
```

### E3　分组启动基础设施

在同一 Bash 会话、同一部署目录、同一隔离引擎中使用以下命令。每组单独检查，失败时停止其后继。环境已有实例应先比对状态，不盲目重新初始化。只启动列出的服务及其必要依赖。

```bash
rag_test_compose() {
  docker compose --env-file "$BK_ENV_FILE" --profile full --profile rag "$@"
}
rag_test_compose up -d mysql nacos
rag_test_compose up -d elasticsearch milvus-etcd milvus-minio milvus
rag_test_compose up -d redis rocketmq-namesrv rocketmq-broker
rag_test_compose ps -a
```

| 组 | 首单验收证据 |
|---|---|
| MySQL | 空卷经 [001-manifest.sh](../docker/mysql/001-manifest.sh) 按 [清单](../docker/mysql/init-manifest.tsv) 初始化。核对迁移记录、校验结果、`bk_rag.rag_index_event`、`rag_document_state` 与专用账号权限，确认 Listing 和 Memory 库存在。仅内网 3306。禁止手跑 SQL 目录或用清卷修复失败 |
| Nacos | 核实 API、gRPC、控制台及专用 namespace。按当前配置核对 8848、9848/9849、18080。通过后单独运行下方 config-init |
| ES | 核对 9200、版本、单节点集群状态及磁盘，无红色主分片。索引映射、真实中文召回留到后续。不要为 RAG 自动执行其他业务的索引初始化 |
| Milvus | etcd 和专用 milvus-minio 健康，Milvus 9091 健康接口成功，19530 从目标网络可达。记录服务端版本。集合操作和向量检索留到后续 |
| Redis、MQ | 核对 Redis ACL、TLS 和应用实际连接状态，不能只看 PING。Agent 声明依赖 NameServer，准备配套 Broker，核对注册和公告地址。仅测试网络，禁止借用现网消息集群 |

确认目标 Nacos 仅为测试用途、配置清单已核对、已有受影响项已备份后执行一次。要求任务退出码为 0，按 namespace、group、data ID 逐项读回核对摘要。失败时先查权限和配置清单，不扩大发布范围。

```bash
rag_test_compose up -d config-init
rag_test_compose ps -a config-init
```

### E4　启动原版应用并保留回退点

项目使用共享镜像 `bk-anent-services:<完整SHA>` 和各服务的 `SERVICE_ARTIFACT`。单用 full 不包含 RAG。以下命令沿用 E3 的函数，前提为 Maven 原版包已生成、配置发布成功和所需依赖已核实。共享镜像只需构建一次。分步执行，每步检查容器实际镜像 ID、日志和就绪情况，再继续依赖它的应用。

```bash
rag_test_compose build rag-service
rag_test_compose up -d --no-deps --no-build auth-service memory-service
rag_test_compose up -d --no-deps --no-build rag-service
rag_test_compose up -d --no-deps --no-build listing-master-service agent-service
rag_test_compose ps -a
docker stats --no-stream
```

- `--no-deps` 只用于已逐个就绪的前置，防止重复执行配置发布或重建无关服务。存在其他实际依赖时先报告证据并补齐必要项。Gateway 仅完整 HTTP 验证需要，暂不启动其余无关业务。
- 核对 Auth、Memory、Listing、Agent 和 RAG 的有效配置来源、实际 Nacos/Dubbo 注册地址与可达性。检查四组 RAG RPC 导出及原调用端订阅。记录每项状态，不能根据配置文件推定。
- RAG 默认在本机 `http://127.0.0.1:9018/actuator/health/readiness`。按实际端口记录 HTTP 状态、持续重启、异常类别和资源占用。基础就绪不证明授权、模型、索引水位或双路检索可用。
- 记录原版源码 SHA、镜像 ID、可用时的 digest、五个 JAR 的 SHA-256、配置版本、非敏感模板摘要、服务身份版本、数据卷归属和恢复方法。保留原版镜像和配置，不复用同一标签覆盖历史镜像。

### E5　核对可复用性及边界

在专用测试区确认无业务在途，再单独重启原版 RAG 一次，观察其恢复、注册和 readiness。核对四个关联应用的容器 ID、镜像和启动时间未变化。记录稳定后的内存、CPU、磁盘、重启次数、是否出现 OOM，以及能否保持整套环境。明确重启后如何恢复部署目录、Docker context、受限配置路径、身份挂载和镜像版本。资源预算允许时保留运行实例。否则仅暂停本单自有服务，保留可恢复的环境，并在回执中说明。

如某项失败，记录**首次失败步骤、脱敏错误、已排查事项、受影响范围、恢复条件**。基础设施可用但业务未启动、模型权限缺失、只有部分组件在运行，必须逐项说明。禁止通过改业务代码、改预期、自动启用降级或替换模型获取通过状态。

### E6　返回环境回执并停止

交付下表，保持专项开关在原版状态。**本次到这里结束**。后续没有收到指定测试单时，不能因为分支更新就执行测试、升级服务或启用试点。

## 4. 首单回执模板

将方括号换为实测内容。若因其他任务暂缓，标记 PARTIAL 或 BLOCKED 并列明排队项。**READY** 表示上述必需组件及原版应用在同一环境就绪、配置身份和模型接入前提已具备、回退点已留存。**PARTIAL** 表示已有可用部分且有缺口。**BLOCKED** 表示隔离、授权或基础条件使目标环境无法安全建立。三种结论都不代表 RAG 质量通过。

```text
任务 RAG-ENV-001  /  任务书修订 4  /  回执 [新轮次]  /  时间与时区 [填写]
执行端 牛逼dot  /  环境代号 [填写]  /  结论 [READY | PARTIAL | BLOCKED]
并行保护 [其他任务匿名代号、执行窗口、保留量、资源上限、停止条件]
影响核对 [前后对比、异常归因、当前运行或暂停、排队原因及恢复条件]
机器与引擎 [OS、架构、CPU、宿主和引擎可用内存、磁盘、Docker/Compose、JDK、Maven]
隔离证据 [专用引擎或隔离方案、项目名、端口冲突、卷与网络归属、无其他环境变更]
实际 HEAD [完整 SHA]  /  工作区 [干净或差异]  /  APP_VERSION [填写]
原版制品 [各 JAR 摘要、镜像 ID、配置版本、回退点编号]
组件逐行填写 [组件名 | 版本 | 运行或退出状态 | 检查方式和结果 | 缺口]
必填 MySQL、Nacos、config-init、Redis、RocketMQ、ES、etcd、milvus-minio、Milvus
必填 Auth、Memory、Listing、Agent、RAG、四组 RPC、RAG readiness、重启恢复
模型逐项 [硅基流动 BAAI/bge-m3、1024 维、新集合、BAAI/bge-reranker-v2-m3、评分版本及 Memory 登记状态 | 配置和网络前提 | 授权状态 | 实际推理未测]
资源 [稳定占用、峰值如有、剩余量、重启或 OOM、能否并行]
恢复入口 [目录代号、环境引用、启动顺序、恢复方法，禁止填写秘密]
阻塞清单 [编号 | 证据 | 谁处理 | 所需权限或动作 | 恢复检查 | 可继续部分]
专项数据未装载 / 真实检索、模型推理、故障、性能及兼容验收未执行
下一步 [等待 T06 准入和 T05 提测单，或仍需补齐的环境项]
```

## 5. 后续双方怎么交接

### 5.1 约定交接渠道

**代码走原仓库，任务和报告按同一个单号关联。** 两个助手没有共享会话，也没有自动监听 Git 的常驻进程。每次由用户转发任务或唤起另一端查看指定单号。一次任务在对应端完成后主动给出可复制的结果。没有收到回执不得假定对方已执行。

- **立即可用的方式**　用户把第 6 节提测单发给牛逼dot，把第 4 或第 7 节的脱敏回执转回本地助手。代码通过 Git 获取，无需复制源码或 JAR。外部附件仅通过双方可访问且已授权的受控存储传递，附 SHA-256。对方电脑上的本地绝对路径不能作为唯一证据。
- **减少转发的方式**　若用户授权双方在同一私有仓库发布脱敏交接记录且有写权限，可另设 `codex/rag-test-handoff` 仅收发任务与摘要。用独立工作树，首次由本地助手从已确认的文档提交建立。路径约定为 `handoff/rag/<单号>/request.md`、`ack.md`、`result-r01.md`、`review-r01.md`。本地写 request、review，牛逼dot 写 ack、result。每次先快进同步，再仅提交自己的新记录，中文提交说明，推送交接分支。并发冲突先取回比对，不覆盖、不强推、不合并回开发分支。只需转发单号和交接提交 SHA。未开通时沿用直接转发，不阻塞搭建。
- **只读核查**　接收端先 fetch，再用 `git show <交接提交SHA>:handoff/rag/<单号>/<文件名>` 读取对应记录。交接提交 SHA、待测源码 SHA 和运行镜像 ID 分栏记录。构建只取待测源码。禁止发送密钥、未脱敏堆栈、完整日志、正式封存题、备用题、答案或生产数据。交接分支现有 CI 即便成功，也不能替代指定测试环境回执。

### 5.2 交接的固定顺序

1. **本地发单。** 按已批准的任务完成变更和本地检查，中文提交并仅推送 RAG 专项开发分支，核对远端可取得完整 SHA。写清依赖、测试命令、数据版本、验收口径及禁止执行项。功能开发必须等 T05 通过。环境首单除外。
2. **牛逼dot 接单。** 回复“已接单 + 单号 + 执行轮次 + 目标 SHA + 环境代号 + 缺项”。核对来源、授权及前置回执。命令中不得直接执行来源不明的脚本。单环境同一时间一个变更或负载任务，重复单号、轮次和 SHA 只返回原回执，禁止重复消耗正式验收机会。
3. **锁定源码。** 拉取 RAG 专项分支，核对候选完整 SHA 属于该远端分支，原版 A 按首单固定取值，在新的干净工作树检出指定 SHA。检查原版到候选版的变更范围，代码限 `rag-service/`，允许配套文档。若 common、外部服务、数据库结构或公共接口有未说明变化，暂停比较。不要直接部署当前分支头。
4. **只替换 RAG。** 记录运行前清单，保留原版消费者和配置。候选从干净工作树按指定版本构建，为 RAG 准备同一测试身份的公钥文件及一致配置。在同一专用 Compose 项目内，仅重建、更新 `rag-service`，禁止全栈更新。核对容器实际镜像 ID、JAR 摘要、注册和调用端版本。切换工作树时核实绑定挂载仍指向预期文件，防止其他服务被意外换版。
5. **执行与回传。** 按本单允许的用例运行，报告成功、失败、错误、跳过、未执行和证据。阻塞立即回传，继续互不依赖的任务。牛逼dot 不自行改源码或放宽验收指标。
6. **本地复核。** 对齐请求和报告的 SHA、数据、模型、配置、运行条件及原版。明确回复“接受 / 补证 / 需修复 / 环境待恢复 / 停止”，列出下一步。代码修复使用新 SHA 和新单号，并引用旧单号。环境恢复后同代码复跑使用下一轮次，保留旧结果。正式验收按第 7 节限制执行。

### 5.3 版本替换与恢复

- 日常提测与回退均先核对实际引擎、项目名和原版回退点。候选部署可在新工作树复用 E3 函数，设置仅本次命令生效的 `APP_VERSION` 为候选完整 SHA，执行 `rag_test_compose build rag-service` 以及 `rag_test_compose up -d --no-deps --no-build rag-service`。两条命令必须使用同一版本。核对服务运行镜像与构建产物匹配。禁止复用 A 的标签构建候选。
- 若服务启动失败、资源耗尽、身份或隔离异常，停止本轮请求，保留原始证据，清点在途任务。按已验证的方式关闭增强。恢复原版工作树、原配置引用及原镜像，核对 ID 后只恢复 RAG。确认注册、授权、原客户端、数据及索引水位。原版不可恢复时隔离故障实例并报告。禁止直接把共享数据库、索引或数据卷回滚到旧状态。
- 没有回退证据不得放量。本轮 E5 的服务重启与后续 T25 的版本回切演练分别记录。

### 5.4 开发完成后合入主线

1. **只走专项分支。** 本地助手在 `codex/upgrade-isolated-rag-retrieval` 维护方案和实现。牛逼dot以 detached HEAD 测试，不接管此分支。其他任务的功能分支和可选交接分支都不进入 RAG PR。禁止直接向 `dev-fix` 推开发提交、强推或合并无关历史。
2. **冻结前核对主线。** 本地助手在 T20 前及最终合并前分别 fetch，记录 `origin/dev-fix` 和候选完整 SHA、共同祖先与三点差异。只接受 RAG 模块内实现、测试与对应文档记录。其他任务已合入主线时，在专项工作树内评估并同步必要主线变化，不能覆盖对方成果。解决冲突后生成新 SHA 并提新单。无法判定的跨模块冲突交由相关负责人处理。
3. **核对实际合并结果。** 目标前移时检查预合并结果与已验版本的差异。纯文档变化可附等价证据。代码或依赖变化按影响补验，包括原客户端兼容和外部契约。候选制品变化必须按 T23 重做三组验收，必要时重建可比较的 A 基线，不能重置正式复验次数。无剩余额度或证据不足时停止合并。
4. **验收后合并。** 本地助手汇总 T23 通过、T24 关闭部署、T25 回切和 T26 试点通过的回执，关联源/目标 SHA、制品与回退点，发起或更新目标为 `dev-fix` 的 PR。验证差异、CI 和评审通过，确认源和目标均未发生未核实变化，再由具备权限的合并方执行。不得把回执分支、凭据、封存集或运行产物并入主线。
5. **合并后收尾。** 记录 PR、合并后的实际 SHA、与预合并结果的比对及默认关闭回归。若发现问题，在隔离环境恢复原版，主线用单独回退 PR 撤销本次变更，禁止重置主线或回退其他任务。合并不触发生产发布，不要求牛逼dot切换其他在研任务的工作树。

## 6. 本地发给牛逼dot的提测单模板

```text
单号 RAG-<任务编号>-<序号>   轮次 r01   关联原单 [无或单号]
目的 [本次仅验证什么]   明确排除 [哪些不得执行]
源码分支 codex/upgrade-isolated-rag-retrieval   目标 dev-fix   目标 SHA [填写]
资源窗口 [可并行项、排队项、独占时段、资源上限、原任务保护清单]
待测源码 SHA [40位]   A 基准 SHA [40位]
环境回执 [编号]   直接前置与通过证据 [任务号、回执号]
变更范围 [文件/模块、行为差异、外部接口是否变化]
本地已执行 [命令、通过/失败/未执行、原因]
部署版本 [A/B/C/D/E/F、配置版本、开关状态、原客户端指纹]
数据 [版本、允许分组、来源、清单 SHA-256、T06 准入、应有水位]
模型 [Embedding、维度、重排模型、评分版本和尺度，是否允许真实调用及额度]
执行清单 [按顺序列命令或仓库入口、参数、用例 ID、每步预期、停止条件]
验收 [指标、阈值、基准版本、时间和调用预算、可否重跑]
失败处置 [停止条件、回退点、要求保留的证据、运行完保留哪个版本]
```

先检查数据和调用范围。缺失必需的程序入口、版本、授权或测试输入时，报告具体缺项，不猜测默认分支、密钥和阈值。不要让用户临时提供真实房源或客户数据。

### 数据与验收顺序

| 阶段 | 启动条件和范围 |
|---|---|
| T01 → T02、T04 → T03 | 本地冻结边界，按 D7 用种子 53901 自主造数。三组各 120 条查询、120 个独立逻辑房源。另有至少 24 个兼容及故障场景、3 份各 1,000 次的负载请求序列。1,000 是请求次数，不是并发数 |
| T06 | 牛逼dot 在受控区按规则另行生成或接收受限数据，逐组复算预期、配额、权限、版本、引用和可答性，检查跨组泄漏及摘要。仅回传准入清单和分组摘要。封存组、备用组及答案不得进入共享交接分支。争议回 T03。通过前不执行任何本专项测试 |
| T05 | 收到提测单且 T06 通过后，在隔离账本、索引和集合装载开发组和兼容夹具，先核数量、版本及双路水位。使用授权测试身份按既有流程检查空间，执行原版单双路、重排开关、两种失败策略、两种授权和记忆许可。记录真实模型、实际检索模式、评分和耗时。重复回放结果可复现后才允许 T07～T12 功能开发 |
| T07～T19 | 依照任务表的直接前置并行开发，按单执行 A 原版、B 关闭、C 批量账本、D 中文增强、E 分解与合并、F 覆盖与补检的同条件对照。C～E 只做离线隔离比较，不新增对外开关。T19 保持原客户端 |
| T20～T23 | T18、T19 均通过后冻结同一候选制品。兼容安全、质量、性能及故障按各自独立资源验证。只有一套机器时分时隔离并恢复相同初始状态，避免压测污染质量结果。首验只在获准时开封。正式验收至试点结束共用一次范围内修正和独立备用组复验，禁止按错题补造或反复刷分 |
| T24～T26 | 另行下单后依次执行关闭部署、回切演练、批准范围内的开发试点。首期限 `listing.knowledge` 严格双路且启用重排的合格复合查询。其他空间保持原行为。不进入生产 |

**如何核实三个询问因素。** 以“找同时有交通、学区及装修说明的房子”为例。若房源甲缺装修、乙缺学区，禁止拼成完整命中。逐项标注召回、融合、重排、最终前五、领域回查后各阶段的证据与丢失位置。同一房源同一可见版本最多支持两项时记 2/3，完整命中为 0。三项齐全的房源排第六也不算最终完整命中。独立目标分别按允许的对象判定。报告区分检索候选和调用方最终采用的证据。

## 7. 牛逼dot回传测试结果的模板

```text
单号 [填写] / 轮次 [填写] / 父单 [填写] / 时间与时区 [起止]
结论 [PASS | FAIL | PARTIAL | BLOCKED] / 本次覆盖范围 [填写]
身份核对 [源分支、请求 SHA、实际 HEAD、目标分支和 SHA、镜像 ID、RAG JAR 摘要、原客户端指纹]
并行影响 [执行窗口、受保护对象前后差异、是否受争用干扰、结果是否有效、恢复情况]
环境 [回执号、变化、配置和词典版本、身份模式、模型及评分版本]
数据 [版本、组别、清单摘要、装载数量、ES/Milvus/账本水位]
执行 [逐项命令或入口、退出码、选中、通过、断言失败、运行错误、跳过、未执行]
真实依赖 [逐项列真实/模拟/未连接、requestedMode、effectiveMode、scoreKind、scoringVersion]
效果 [A 与候选值、分母、差值、完整命中@5、因素覆盖、Recall@5、NDCG@5、置信区间]
兼容 [旧调用方、四组 RPC、授权与隔离、硬过滤、旧版本泄露、关闭等价性]
性能 [负载、预热、P50/P95/P99、超时/拒绝/错误、SQL、物理调用、字节、线程及资源峰值]
问题 [编号 | 类别 | 用例或匿名分组 | 预期 | 实际 | 首次偏差阶段 | 脱敏证据 | 可复现性]
未执行及原因 [逐项列出] / 回退 [是否执行、前后版本、水位与恢复结果]
当前保留版本 [填写] / 后续建议 [需要本地修复、环境恢复、补证或可进入下一阶段]
```

- 只对任务单范围下结论。必测项全部执行且符合约定才为 PASS。已证实违例为 FAIL，即使另有缺项也必须保留失败事实。未完成且无已知违例用 PARTIAL，前置不具备用 BLOCKED。未测指标写“未测”，不填 0。模拟结果与真实结果分列。
- 开发组失败应提供最小合成输入、复现命令、预期与实际、关键脱敏栈帧和关联日志编号。正式封存题仅返回经批准的汇总、匿名阶段和违规类别。无法确定原因时保留事实，注明待查，不自行归咎代码或环境。
- 指标按 T01 冻结版本及 T05 预算执行。D7 的初拟目标包括关闭回放等价率 100%、安全及错误拼接违例 0、两类目标合并完整命中@5 提升至少 5 个百分点且各类不降、95% 区间下界大于 0。相关性、各组时延、调用与成本的全部门槛按 D7 核对。单项收益不能抵消越权、错绑或预算违例。
- 首验后若修改制品，按方案重做三组验收。复验仍失败或证据不足，保持增强关闭并归档。环境中断保留已执行范围、已开封状态和剩余复验资格，不擅自把正式失败改成环境重试。
- 可复用测试和合成规则由本地维护在模块测试目录。一次性文件放 `.work/YYYY-MM-DD/<session-id>/`，构建和测试输出放 `target/`，日志放 `runtime-logs/sessions/YYYY-MM-DD/<session-id>/`，必要诊断移入 `runtime-logs/diagnostics/YYYY-MM-DD/`。运行原始文件留在受控测试机，回传经过脱敏的可核查证据。只清理本次明确归属的临时资源，保留长期环境、回退点与封存材料。
