# RAG-T05-001｜牛逼dot 执行任务书

**2026-12-29 开发期执行口径**　按[全仓复用规则](../AGENTS.md)，环境预检先查现有非生产实例，优先复用 r01。用数据范围、权限、时段与可核验回退点满足隔离要求，旧数据按受管迁移就地适配。下文新建实例步骤仅在存在无法消除的冲突且另行确认后适用。R04 READY、冻结 A、模型外发许可、真实业务取证和严格验收要求保持不变。详见[本轮回执](RAG-ENV-001-R04.md)。

**轮次 r01　·　2026-12-21　·　责任人 牛逼dot　·　关联 RAG-ENV-001 修订 4、RAG-T06-001**

牛逼dot，请先确认自己能否操作目标测试机，再恢复隔离环境。当前可以执行第一部分，交回环境状态和真实回放准备清单。第二部分是环境就绪后的执行规范。未满足放行条件时，停在对应步骤，继续其他独立准备工作，并一次性回报缺口。**收到本文件不等于获准调用模型、灌数、压测或注入故障。**

**本轮先交两份文件**　`RAG-ENV-001-R04.md` 和 `RAG-T05-001-r01-准备回执.md`。即使当前仍是 BLOCKED，也请把已核对的事实、已完成工作、剩余缺口和恢复条件交回。模板见文末。

## 交付目标和现状

**2026-12-28 LIVE 更新**　可先运行[只读部署核对、原版入口检查与证据复核工具](rag-t05-live-preflight.md)。本机 r01 开发实例预检为 BLOCKED。原版入口对 20 题的硬过滤和私有许可异常路径有缺口，详见 KI-440。不得使用不完整的请求子集或借用 DEV 许可继续派发。

T05 仍是一个工作包，分开发准入和正式对比准入。**[千问 2560 维 Base64](rag-t05-dev-r01-qwen03.md) 已通过 T05-DEV，T05-LIVE 仍待验。当前工作包状态见[开发排程](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md)。** 本单不开发增强功能、不动主线、不切换后端。旧 r01 的回执、命令固定版本和结论保留；新提测单须标明门槛并绑定实际工具 SHA。

| 本次要判哪道门 | 本地开发端复核什么 | 放行范围 |
|---|---|---|
| T05-DEV | 修订 4 原版 A 连真实 ES、Milvus、MySQL 账本及指定双模型；原签名与 DTO、两套授权、投影版本/可见性、许可和错误语义照旧，只有业务调用方或回调可按契约模拟。用 dev 与兼容夹具，两轮各 120 题同条件复现；分列实测 RAG 成本和模拟/未测环节。 | 仅开放 T07～T12，不必先取 R04 READY 或启动四个真实业务 JVM，不勾选 T05。 |
| T05-LIVE | 五个原版制品在正式对比条件下完成两轮 A 回放。补齐真实旧客户端、授权、领域回查和私有 Memory 许可，逐阶段取证并冻结物理预算。不能把 DEV 的模拟结果或单独的模型调用拼入实测。 | 首次正式对比或验收前必须通过，特别是 T13 真实 A/B，不等到 T20 才补。两门均通过才勾选 T05；T20～T26、全仓回归、实际主线复核与一次最终交付不变。 |

两门的[输入、阶段来源及判据](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md)和[直接任务依赖](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md)以当前任务书版本为准。两门均不开 `first` 或 `reserve`；模型外发、额度、数据写入、资源创建和故障窗口逐项另行授权。

| 已有材料 | 可以沿用 | 尚不能证明 |
| --- | --- | --- |
| RAG-T06-001 | `listing-53901-v1` 离线独立复核通过，使用既有合成规则和固定摘要 | 新环境实际装载成功、两个索引及账本的版本正确 |
| 本地开发端 | 455 项 RAG 测试通过。开发组两轮各 120 题，三个可观察阶段一致，均为 `OFFLINE_ONLY` | 真实模型质量、真实授权回调、MySQL 成本及线上时限。离线重排输入池不能冒充原始召回结果 |
| 严格契约样本/单测（`OFFLINE_CONTRACT`）及既有双模型直调 | 前者核对指定业务输入的授权、过滤、版本和许可等预期，后者只核对实调模型接口 | 不能把单测或模型直调算作 A 真实双路回放，也不能把它们与 `OFFLINE_ONLY` 拼成 T05-DEV 或 T05-LIVE |
| 上次环境回执 R02 | 2026-12-20 在 Dot 云端预备区记录为 BLOCKED，未部署 | 目前宿主状态、修订 4 的五个制品、可恢复的完整环境。不要把旧回执直接改成 READY |
| RAG-FREE-001 | 12/12 离线通过，已结案 | 与本单无依赖。禁止连接 Aiven、Zilliz 或创建相关资源 |

## 第一部分　现在执行

### 1. 先判断在哪台机器工作，保护原有任务

1. 用独立会话和目录，先只读记录机器代号、系统、CPU、可用内存、工作盘和 Docker 数据盘、当前负载、引擎实际宿主和可操作权限。不要把云端执行器、用户本机和另一台开发电脑当成同一台。用户本机安装 Docker 不代表你能访问该引擎。
2. R02 当时可见 9 核、约 9.73 GiB 内存、工作盘约 5.9 GiB、临时盘约 4.8 GiB，未发现可用 Docker 引擎或 Compose，内核 `vm.max_map_count=65530`，Maven 无法解析 `maven.aliyun.com`。逐项重新实测，不相加两块盘的容量，不照抄旧结论。
3. 目标为获准使用的独立 Linux 容器环境。核对 Docker Engine 24+、Compose V2、Bash 4+、JDK 17、Maven 3.9+、Git。full 档参考 16 GB 内存和 30 GB 可用盘，按实际构建峰值和原任务保留量判断。引擎所在 Linux 内核 `vm.max_map_count` 至少 262144。无需本地 GPU 或模型权重。
4. 若仅能访问原云端预备区且仍无引擎，立即回报“实际可达机器、缺少的主机或权限、建议恢复方式”。不要重复尝试启动容器。仍可执行下文版本、依赖、工具及入口核查。不得擅自购买资源、开放远程 Docker 接口、调整宿主内核或全局网络。
5. 保留房源营销及其他在研工作。先记录受保护工作区版本，容器 ID、启动时间、端口、网络、卷、队列与资源余量。使用独立克隆、Maven 缓存、配置、身份、日志和隔离引擎。原任务优先，争用时排队。不得切换其他工作树、复用其测试库或密钥、重启其他服务、清卷或做全局清理。共享引擎仅改 Compose 项目名不足以隔离，无法证明隔离就暂停写操作。

### 2. 取准三个版本

仓库 [crj-tik/BkAnentProject](https://github.com/crj-tik/BkAnentProject)，专项分支 `codex/upgrade-isolated-rag-retrieval`，集成目标 `dev-fix`。禁止使用 `main`。本单不合并、不推送业务代码。

| 用途 | 固定提交 |
| --- | --- |
| 原版 A，唯一部署版本，配置和镜像同版 | `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8` |
| 原 r01 数据、离线计分和两轮比对工具（历史固定版本，不含新门槛或完整真实入口） | `de7def3848568b7f25acc5fb7065e470426f73bd` |
| 发单时远端 dev-fix，仅记录，不部署 | `16f493082c69381bdae3e965b9d2b45badb7fa88` |

旧回执的 `7c59c30e` 只供追溯。分支头前移也不能替代固定提交。以下在已确认的专用克隆中执行。目录已存在时核对 HEAD、状态和归属，符合才复用，不清空重建。取不到提交就回报缺少的 SHA。

```bash
set -euo pipefail
umask 077
A=b2b838bb7adfc2950cf6f6fca618a9c596b05bc8
TOOLS=de7def3848568b7f25acc5fb7065e470426f73bd
git fetch origin dev-fix codex/upgrade-isolated-rag-retrieval
git rev-parse origin/dev-fix origin/codex/upgrade-isolated-rag-retrieval
git merge-base --is-ancestor "$A" "$TOOLS"
git merge-base --is-ancestor "$TOOLS" origin/codex/upgrade-isolated-rag-retrieval
git diff --exit-code "$A" "$TOOLS" -- common rag-service/src/main rag-service/pom.xml nacos/rag-service.yaml sql/migrations/20261012_rag_control.sql pom.xml
# 仅在两个目标目录都空缺时创建
git worktree add --detach ../bk-rag-test-A-sf-r4 "$A"
git worktree add --detach ../bk-rag-test-tools-r01 "$TOOLS"
git -C ../bk-rag-test-A-sf-r4 status --short --branch
git -C ../bk-rag-test-tools-r01 status --short --branch
test "$(git -C ../bk-rag-test-A-sf-r4 rev-parse HEAD)" = "$A"
test "$(git -C ../bk-rag-test-tools-r01 rev-parse HEAD)" = "$TOOLS"
```

### 3. 为 T05-LIVE 完成 RAG-ENV-001 修订 4，并单独出具 R04

以下 E0～E6 是完整环境的准备；缺原业务制品或其依赖时在 R04 照实报 PARTIAL/BLOCKED，不阻塞独立的 DEV 准备和获准回放。DEV 单独核对原版 RAG、真实双后端、模型和账本的版本、连接、隔离、配额、回退点，以及模拟业务契约；缺其中必需项则 DEV 自身仍受阻。

以工具工作树中的 [修订 4 原文及命令](https://github.com/crj-tik/BkAnentProject/blob/de7def3848568b7f25acc5fb7065e470426f73bd/docs/rag-test-environment-handoff.md) 第 2～4 节为准。第 1、2 步已经核过的事项直接复用证据。构建、配置和启动命令在 A 工作树执行，不能在工具工作树部署。E1 完成且资源允许时可并行准备镜像、配置及工具依赖。E3 各组件分组验证，E4 要求前置都可用。

| 顺序 | 执行动作 | 必交证据 |
| --- | --- | --- |
| E0 | 从实际构建和容器网络分别核对 DNS、TLS、Maven 仓库、镜像仓库、硅基流动出口。遇到 Maven DNS 故障先核对获准的网络或专用完整缓存 | 新旧阻塞对照、引擎归属、资源余量、是否有不影响原任务的窗口 |
| E1 | 在 A 的干净工作树按修订 4 使用仓库 Maven 设置独立构建，跳过应用测试。依赖问题保留首个失败坐标和退出码 | RAG、Auth、Listing、Memory、Agent 五个可执行 JAR 各自 SHA-256。禁止用历史包凑齐 |
| E2 | 仅在隔离确认后准备测试配置、服务身份、RPC 签名、Auth 响应、Memory 许可、Redis ACL/TLS、数据库专用账号。核对 Compose 展开后的服务清单和意外出站 | 脱敏版本和状态。禁止输出密钥、完整环境变量、Token 或配置正文 |
| E3 | MySQL、Nacos、ES、Milvus 及配套 etcd 和 MinIO、Redis、RocketMQ NameServer 与 Broker 分组启动。MySQL 只走 `docker/mysql/init-manifest.tsv` 和托管执行器。独立 Nacos 使用 `BK-AGENT / DEFAULT_GROUP`，仅发布批准的 Data ID 并读回 | 真实版本、健康、迁移与权限、应用网络可达性。核对 ES 无红色主分片，Milvus 9091/19530，RAG 账本和事件表、业务库、队列隔离 |
| E4 | 用 A 的共享镜像启动 Auth、Memory、RAG、Listing、Agent，检查实际 Nacos/Dubbo 注册、订阅与 RAG readiness。防止后台作业触发真实消息或模型推理 | 五个运行制品指纹、配置摘要、四组 RPC（普通检索、记忆检索、索引、管理）导出与订阅、服务身份版本和原版回退点 |
| E5 | 确认无在途任务后仅重启本单 RAG 一次，观察就绪、注册恢复和资源峰值 | 其他四服务及受保护工作前后对照，重启次数、OOM、复原方式和保留状态 |
| E6 | 按修订 4 第 4 节交回 `RAG-ENV-001-R04.md` | READY / PARTIAL / BLOCKED。单组件健康或分批启动不能代替整套环境同时可用 |

模型仅检查配置和权限前提。只给 RAG 注入专用 `SILICONFLOW_API_KEY`，核对 `api.siliconflow.cn:443` 的公开 HTTPS 出口与白名单。禁止推理、下载权重、切换其他模型或启用付费兜底。两个模型的权限、免费额度和限流分别填报，未知就写未确认。

### 4. 同步完成 T05 准备核查

下列工作不依赖真实服务，可在独立工具工作树和资源允许时进行。只生成 `dev`，不执行 `all` 或需要三组数据的审计主入口，不打开 `first`、`reserve`，不向后端写入。检查 T06 正本是否仍由评测端保管，丢失或不明时回报，禁止擅自解封。

```bash
set -euo pipefail
umask 077
repo="$HOME/.cache/bk-rag-test/m2"
mvn -gs .mvn-settings.xml -s .mvn-settings.xml "-Dmaven.repo.local=$repo" -pl rag-service -am -DskipTests test-compile
cp_eval="rag-service/target/test-classes:common/target/classes"
for artifact in jackson-annotations jackson-core jackson-databind
do
  lib="$repo/com/fasterxml/jackson/core/$artifact/2.19.0/$artifact-2.19.0.jar"
  test -r "$lib"
  cp_eval="$cp_eval:$lib"
done
root="$(mktemp -d rag-service/target/t05-r01.XXXXXXXX)"
java -cp "$cp_eval" com.bkanent.rag.evaluation.RagDataset "$root/data" dev
printf '%s  %s\n' 56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277 "$root/data/dev/manifest.json" | sha256sum -c -
printf '%s  %s\n' b358467ed45cae703b7a703425f9f874deceaca0c42285205d1248fc0bd2b250 "$root/data/execution.json" | sha256sum -c -
```

核对 `dev/manifest.json` 内各文件摘要和 `execution.json` 的当前运行映射。若摘要不符，停止装载并交回本地查因，不手改清单。T06 通过只适用于原数据。模型以运行映射为准，旧清单中的模型名仅供历史核对。

**核实回放入口。** 请按门槛逐项返回“可用命令或程序路径、版本、所需权限、可导出证据”。下表是 LIVE 的完整范围；DEV 仍要真实装载/核水位、从 A 实际检索及导出证据，但旧调用方、Auth、领域回查和 Memory 许可可用[基线规定的契约替身](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md)。没有入口标缺口，不改产品代码或绕过授权。

| 必需入口 | 需要确认的能力 |
| --- | --- |
| 受控装载 | 能否通过授权流程写入合成事件、保留指定旧版和单路滞后、校验 ES、Milvus 与账本水位，并恢复原快照 |
| 真实检索 | 能否通过原版签名 RPC 和旧调用方发起固定顺序的开发组与兼容请求，切换两种隔离授权配置，关联每次请求 |
| 证据导出 | 能否取得路内名次和原分、融合与重排、返回与领域回查、真实许可回调、失败与重试、SQL、字节、耗时、剩余时限，输出计分文件 |

原 r01 发单时核对至 `de7def38`，当时未找到覆盖上述三项的完整真实执行入口。`RagRuntimeProbe` 的 DOMAIN 操作用于检查、建空间、查状态或事件重放。`RagLocalReplayTest`、`RagMemoryReplayTest` 使用离线替身。`RagOfflineScore` 只消费已采集的文件。它们都不能单独完成真实基线。若无既有获准工具，本地开发端负责补齐并提供独立工具 SHA、命令及核验方法，不要求你自行编写。

**到此先回传 R04 的实际状态和分门槛的准备回执。** DEV 可使用原契约业务替身；LIVE 需上述真实旧调用方、领域回查和许可入口。分别列出当前工具能导出的阶段与缺口，不把历史工具版本当作现行完整入口。下节对应门槛的必需条件缺失，则不开始该项操作。

## 第二部分　真实回放执行规范，待放行

### 5. 放行条件，逐项确认

| 条件 | 谁负责 | 通过依据 |
| --- | --- | --- |
| 环境与回退 | 牛逼dot | DEV：第 3 节的开发依赖及契约替身、两种授权配置、专用身份、隔离与恢复已核对。LIVE：另须 R04 READY，同一环境五个 A 制品及重启恢复已验证 |
| 数据和运行映射 | 牛逼dot | T06 PASS，开发组清单与文件摘要一致，运行映射指向本单两个模型及新集合，已有装载和复原方案 |
| 工具和采集 | 本地开发端提供，牛逼dot 核实 | 真实装载、回放、证据导出三个入口具备可核对版本和命令。可区分真实依赖与模拟，不改 A 的运行代码 |
| 权限、外发和费用 | 用户或已授权负责人 | 单独明确允许创建隔离索引和集合、写入合成数据、调用两项真实模型、合成正文出站及范围。列明免费额度、调用上限、并发、时间窗口、停止点。不得产生费用，未知或不足时停止 |
| 工作窗口 | 牛逼dot 与本地开发端 | 已确认原任务保护名单、资源预算、恢复点和正式回放批次。故障注入另需明确场景授权与独占窗口，不做共享服务停机或压力测试 |
| 执行通知 | 本地开发端 | 核对上述回执，按本单号发出明确放行记录，列明工具、执行步骤、授权模式、批次和额度。只有获准的子项可执行 |

### 6. 先验证模型，再装载，再核水位

1. 从实际 RAG 网络，用批准的合成样本验证两项服务。Embedding 为 `POST /v1/embeddings`、`BAAI/bge-m3`，省略 dimensions，返回 1024 维。重排为 `POST /v1/rerank`、`BAAI/bge-reranker-v2-m3`，检查候选序号完整且无重复、原分有限、尺度 `BOUNDED_0_1`。评分版本 `siliconflow-bge-reranker-v2-m3-relevance-v1`。DEV 按原契约校验评分版本；LIVE 还须核对真实 Memory 允许的评分版本，禁止放宽校验。所有探针、索引向量化、检索、重排及重试均纳入额度。
2. 记录装载前快照。使用专用 ES 索引、Milvus 集合 `rag_listing_knowledge_sf_bge_m3_v1` 和同一隔离实例的新账本。禁止沿用旧模型向量、共享空间或已完成的旧账本。只通过已批准入口执行，禁止手写 SQL 伪造状态、绕过服务权限或重置他人索引。
3. 只用已生成的 `dev/listings.json` 事件链及对应兼容夹具。按目标修订和 ES、向量两路修订装载。逐条查数量、ID、修订、内容摘要、删除标记、账本可见性和硬过滤。记录装载完成、每轮前后水位，关注后台重试是否自行补齐故意滞后的样本。不能稳定复现则停止，不跑质量回放。
4. 预期为 120 个逻辑房源，80 套可见、20 套非在售，撤回、删除、双路旧版和单路滞后各 5 套。两路旧版为 1/1，单路滞后为 2/1，两类账本目标均为 2。按事件清单复核每路 110 条未删除投影的预期及最终 80 条可见记录，另列墓碑或存储统计口径，禁止拿集合总量代替逐条验证。总价用万元，1 元差对应 0.0001 万元，面积用平方米。

### 7. 固定条件，先正常回放，后独立兼容与异常

- **正常回放。** 保留原版 A，不启用增强。冻结配置、模型、评分版本、原调用方、授权模式、请求顺序、资源和数据水位，做成同一份条件摘要。每个获准的可比配置独立执行两轮，每轮按 `dev/queries.json` 原顺序跑 120 题。两轮共 240 次逻辑查询；如两种授权都完整执行则共 480 次。实际 API 次数应逐项测量，额外的建库、兼容、重试和探针都要单算。不得超额补跑。
- **标识。** 每轮使用不同 runId，每次 RPC 使用新运行标识和即时测试签名。保留运行请求到原题号的受控映射。计分文件的 requestId 使用原开发题号，不能用随机请求号替代。相同条件可比，换模型、开关、身份模式或数据后须分组，不把两种授权当成同一条件的两轮。
- **兼容清单。** `dev/compatibility.json` 共 53 个场景，模式 32、授权 8、索引 6、故障 7。按 category/key 逐项记录必测、另单或未授权及原因。24 个健康组合为 KEYWORD、VECTOR、HYBRID 各开关重排，乘 STRICT、ALLOW_DEGRADED，乘旧授权和版本化授权。核对请求模式、实际模式、排序、原分、评分类型与版本。另核对空池、极限、越界、旧客户端补取、工具禁用、签名篡改、过期、撤回、管理边界、索引幂等及不可见状态。未执行项不填通过。
- **私有记忆。** 旧偏好只给本人有效正文，跨主体在召回前拒绝。按 KI-413，原 `auth/grant-down` 指向的 `memory.constraint` 只作零回调对照。真正许可异常单列 `memory.v2.preference-history.marketing.marketing-agent`。需实证非空融合池触发许可，按原请求和版本复核，部分许可只重排获准项，全部撤回不重排，许可服务不可用或答复池外编号时两种失败策略均拒绝。未获准正文进入重排或返回的次数必须为零。禁止为取证外发未授权正文。
- **异常。** 仅在独占时段按已批准故障清单单独操作，先留恢复点。核对 ES 超时、向量不可用、重排失败、维度错误、评分版本漂移、账本异常及取消。记录实际失败阶段、错误码、降级、重试、资源释放和恢复。鉴权或账本失败不得降级。未获准则记为未测，不能用离线结果代替。禁止运行三份 1,000 步负载序列，本单不做 T22 压测。

### 8. 取证、计分与冻结预算

1. 按[现行 T05 输入契约](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md#输入契约)逐题记录阶段来源（provenance）与采集点：每路原始名次和原分、授权校验后去重 `RECALL`、融合、重排后 `RERANK`、实际返回 `RETURN`、领域回查后 `DOMAIN`。实测、契约模拟和未测分列。只看到融合后重排输入，就按该观察点标记，不冒充完整召回。DEV 需两轮实际 RETURN 和真实检索、账本、模型证据；模拟 DOMAIN/许可单列，不能作为 LIVE 实测。LIVE 必测阶段缺失则不通过。记录实际命中版本、摘要与阶段留存证据，不从 RETURN 或标准答案反推其他阶段。
2. 每份文件独立记录 runId、原版 A 完整 sourceSha、dev 清单摘要、conditions、strategy、stage、k 和 120 条 outcomes。失败行保留错误码与空候选。只有确实观察到判满信号才填 claimedComplete，否则填 null。运行文件只保存在受控测试机。
3. 使用第一部分的工具工作树、`cp_eval` 和 `root`。下例是**已有真实导出文件之后**的计分命令，示例目录代表一种授权模式的 RETURN、K=5。每个阶段和授权配置另建独立目录。输出必须是新文件。

```bash
set -euo pipefail
case_dir="$root/legacy/RETURN-k5"
first="$case_dir/A-r01.json"
second="$case_dir/A-r02.json"
test -s "$first" && test -s "$second" || exit 1
score=com.bkanent.rag.evaluation.RagOfflineScore
java -cp "$cp_eval" "$score" "$root/data" "$first" "$case_dir/report-r01.json"
java -cp "$cp_eval" "$score" "$root/data" "$second" "$case_dir/report-r02.json"
java -cp "$cp_eval" "$score" --repeat "$root/data" "$first" "$second" "$case_dir/repeat.json"
```

4. 两轮需可复现。`--repeat` 对比题序、错误、判满、完整候选集合及顺序、修订、摘要与证据。不可比输入会拒绝生成报告；出现差异或任一轮违规会保留诊断并非零退出。保留失败证据和退出码，不得改题、删行、抹平差异或反复运行挑最好的一轮。两轮相同的超时仍是失败。原分、SQL 和时限须另查日志。
5. 每轮 80 道可答、20 道含糊或不可答、20 道权限及异常版本。按六类各 20 题、同对象和独立目标合并组及全量列分母，报告完整命中@5、因素覆盖、错误判满、Recall、Precision、MRR、NDCG；其他 K 仅在请求允许时另列。失败可答题不剔除，空分母填不适用。同房源交通和装修在甲、学区在乙，最佳覆盖 2/3，完整命中为 0。合格记录排第六仍不能算前五完整。分别报告每个阶段的损失。
6. **每门单列预算表。** DEV 只给实测 RAG 成本和暂定开发上限；模拟调用不当作真实业务耗时，无观测项留缺口。以下完整物理预算在 LIVE 冻结： 每个授权模式、检索模式和阶段填样本数、实际调用、重试、请求与响应字节、SQL 次数、并发峰值、排队、阶段及端到端 P50/P95/P99、最大耗时、超时和进入下一阶段的剩余时间。分别列 ES、Milvus、向量 API、重排 API、账本、Auth 和 Memory 许可。区分逻辑派发、SDK 重试与实际网络请求。列实测值、拟锁上限、计量依据及不能观测项，由本地端复核后冻结。模板总时限 20 秒、召回 5 秒、重排 8 秒，服从更早的实际截止时间。模板上限不能替代实测预算。

## 交接、判定与停止

**现在交两份。** `RAG-ENV-001-R04.md` 按原模板填写，另交 `RAG-T05-001-r01-准备回执.md`。**获准并实际执行后**再交 `RAG-T05-001-r01-基线报告.md` 和脱敏的场景矩阵、分组指标、两轮差异及预算表。用已授权的交接渠道返回文件或可访问位置与 SHA-256，禁止上传原始数据、授权材料、完整请求响应或整套日志。只给测试机本地路径时须注明本地开发端是否可读取。

```text
RAG-T05-001 / r01 / 准备回执或基线报告 / 日期与时区
结论及已执行范围
实际执行主机、Docker 宿主、资源余量、原任务保护前后对照
R02 每个阻塞项的复查结果、R04 文件位置和结论
门槛 T05-DEV / T05-LIVE，A 与工具实际 HEAD、dev-fix 当前 SHA、配置摘要
DEV：RAG 制品和业务替身契约版本；LIVE：五个真实制品指纹、实测领域和许可证据编号
T06 正本保管状态、dev 摘要、execution 摘要、装载与水位
三项真实入口的路径、版本、可采字段、缺失部分和责任人
测试身份、模型权限、免费配额、执行许可、窗口及停止条件
按 runId/题号及 RECALL、RERANK、RETURN、DOMAIN 列采集点、实测/契约模拟/未测与缺项原因
真实 / 模拟 / 未连接的组件，模型调用次数与资源创建情况
两轮覆盖、失败与跳过、兼容矩阵、分阶段差异；DEV 开发上限或 LIVE 完整物理预算
首次失败步骤、脱敏错误、退出码、证据编号、未执行项和恢复条件
保留的 A 版本、回退点、恢复结果、交付文件及摘要
```

- **准备回执**用 READY、PARTIAL 或 BLOCKED，分别标注环境状态和执行前提。未执行写“未测”，未知写“未知”，不填假零。遇到阻塞先做互不依赖的准备，再汇总缺项及责任人，不要求用户准备房源数据或粘贴密钥。
- **分门判定**：DEV 须有两轮真实 RAG 链的可比证据、合约矩阵、正确的拒绝/降级和无越权/错拼，列出已测成本及未测物理项。LIVE 须另有两轮同条件真实业务回放，许可、领域回查、四阶段与完整物理预算均可核实。仅本门全部必测项满足才建议 PASS；确认违例记 FAIL，缺证据记 PARTIAL，无法执行记 BLOCKED。未运行不得建议通过；增强收益、封存评测及生产发布不属本单。
- 发生串环境、未授权外发、费用风险、版本漂移、影响其他任务或水位异常时立即停止受影响步骤，保存证据，按已批准的回退点恢复本单资源。禁止擅自扩大范围、停用鉴权、切换模型、覆盖历史报告或清理其他任务。
- 日志按仓库规范进入 `runtime-logs/sessions/日期/会话号/`，诊断留在 `runtime-logs/diagnostics/日期/`，测试输出进 `target/`。完成后保留可恢复的原版 A。执行端不自行勾选、开工、提交或合并；本地复核 T05-DEV 通过才放行 T07～T12，复核 T05-LIVE 通过才放行首次正式对比，两门都通过才勾选 T05。
