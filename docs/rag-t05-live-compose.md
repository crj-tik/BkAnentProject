# T05-LIVE　r01 Compose 实测记录

2026-12-30，候选联调通过部分场景。正式回放 0 轮，T05-LIVE 阻塞，T13 未解锁。冻结 A 为 b2b838bb7adfc2950cf6f6fca618a9c596b05bc8。

## 容器与制品

全 Docker 初盘 45 个容器，包括另外四个已停止的 T05 项目。r01 最初 14 个运行、3 个初始化任务已退出，另外三个业务 JVM 在工作台。改后 18 个健康运行。原网络及 12 个持久卷保留。下表业务行给出 JAR 摘要前 12 位，依赖行给出镜像 ID 前 12 位。

| 服务 | Compose | 原运行版本 | 核实目标 | 处理 |
|---|---|---|---|---|
| agent-service | 是 | b2d49a685424 | 4520cff6ca91 | 工作台移入 |
| auth-service | 是 | 5a9f99961a5d | ccf7f71ea474 | 重建替换 |
| gateway | 是 | 未部署 | f7aa1ce4dcae | 新接入 |
| listing-master-service | 是 | 1acbaf92b097 | 1a39227bb8de | 工作台移入 |
| memory-service | 是 | 6a206c9426ec | 8ecf88adb85a | 工作台移入 |
| rag-service | 是 | 2ff5bc1b616f | 88f39f031d64 | 重建替换 |
| config-init | 是 | python:3.12-alpine | 1b668429b351 | 原一次性任务已退出 |
| elasticsearch | 是 | elasticsearch:8.15.3 | 01c1732062b4 | 保留原实例 |
| milvus | 是 | milvus:v2.4.17 | 27de2175c84d | 保留原实例 |
| milvus-etcd | 是 | etcd:v3.5.5 | 89b6debd4350 | 保留原实例 |
| milvus-minio | 是 | minio | 14cea493d9a3 | 保留原实例 |
| minio | 是 | minio | 14cea493d9a3 | 保留原实例 |
| mysql | 是 | mysql:8.4.11 | 0f51e63e537a | 保留原实例 |
| mysql-mcp | 是 | bk-rag-infra-r01-mysql-mc | d6ac0bc5ea61 | 保留原实例 |
| nacos | 是 | nacos-server:v3.1.0 | 259157f92e97 | 保留原实例 |
| rag-workbench | 是 | maven:3.9.9-eclipse-temur | f58d59b6273e | 保留原实例 |
| redis | 是 | redis:7.4.11-alpine | d9436322172a | 保留原实例 |
| rocketmq-broker | 是 | rocketmq:5.3.1 | d2b231c1b920 | 保留原实例 |
| rocketmq-namesrv | 是 | rocketmq:5.3.1 | d2b231c1b920 | 保留原实例 |
| rocketmq-store-init | 是 | rocketmq:5.3.1 | d2b231c1b920 | 原一次性任务已退出 |
| volume-init | 是 | maven:3.9.9-eclipse-temur | f58d59b6273e | 原一次性任务已退出 |

候选取材提交 4b6274d5ccee9134ef017365836bc7a43f2bc948，按冻结 A 和允许变更文件重建，源码摘要 8b33df642717ed262875615c191de2a4d93e6160926fca7283e2a50f2cb467a2。五包按嵌套内容与上次候选核对。统一镜像 bk-rag-live@sha256:56c11c12cc1e4a3984478aaf862d17018ae72f53f07c15deadbe726cb098add2，配置对象 sha256:a96905a2f2ab4e38b7866775078e72f62781a21a21a2b06d01574e318d1923b6。网关包以只读挂载运行。

| PID 1 对应服务 | JAR SHA-256 | 环境摘要 |
|---|---|---|
| agent-service | 4520cff6ca91f10d1d961ce7000a8171f9ea1dcb980c958a021a374001ad256b | 1545e8d3dbcac3c42605afc08ca42609a7e875b678733da68cd1afbf194c15cb |
| auth-service | ccf7f71ea474dcece81a41a17b8c598e271d0cf5885d4c13cd702a6113ebe491 | 8dd6a7e8f1c8d68de0b4a09cc8378f34db1f303485429bdad57949f1782e77bc |
| gateway | f7aa1ce4dcae6407e51821228e67938b4d87b21e5056b752cae388ad456e7712 | 31fe3b6785631f79c5ec5ae8d91f7c77d03d5770e8311bf5c3d8d23cc1b8d4cc |
| listing-master-service | 1a39227bb8de0608b622591e6d0abbe96e9ca722ddbfdff4aa84c23b7a7bf8bf | 048229137766e4cf249130555f834d0295a7fc6912d8085f8894ea3ca8e4dc57 |
| memory-service | 8ecf88adb85a2bb3ad2e441d6120f8162437e8f1324e52e61483517e04819b37 | aa86822aef7a965c8ed58b7e97679e1dd3a83ee36d9b87186ff446fe3bd56034 |
| rag-service | 88f39f031d64b22b534b7b77196c72323dd9fbd67ca2c9310b22082c7e2ec655 | db9be0f8b3b0d10e12c6140a84c236a89564224df789236ab7d0fea40f1916fe |

网关配置 934ffdb794063014522475bc518972be432cfa1e503f48d5eb7164c2bcd3a442。四组订阅按客户端核实。MemoryRagRetrieval 由 Memory 订阅，RagIndex 由 Listing 和 Memory 订阅，RagRetrieval 由 Agent、Listing 和 Memory 订阅，RagSpaceAdmin 由 Agent 订阅。RPC 验证与注册分开计。

## 复核与恢复

原 Auth、RAG 镜像 sha256:09e739e3a3eebe7616259c9ad02f2ca14aac96d64f8c88829a98aa9c1ca2e7f3 和配置私有备份保留。原工作台三服务回退须先排空连接并通过受管迁移重新绑定已核验地址，不可依旧地址直接恢复。切千问前仅重启 RAG 一次，健康 32.319 秒，复核 47.793 秒，内存峰值 378650624 字节，OOM 0。千问现场含 10 条非终态，未验证其带数据重启，不得重复 fresh 装载。

实际命令及退出状态见下表。运行时配置从本机受限文件经标准输入叠加，不提交密钥或展开后的配置。复现需要对应的已封存输入及独立授权窗口。

| 命令或脚本动作 | 结果 |
|---|---|
| t05_live_candidate.py prepare / inventory | 0，未经放行 |
| mvn -gs .mvn-settings.xml -s .mvn-settings.xml -o -B -ntp -pl rag-service,auth-service,listing-master-service,memory-service,agent-service -am -Drag.live.listing=本轮夹具目录 -Dsurefire.failIfNoSpecifiedTests=false -Dtest=*Rag*Test,ListingMilvusServiceTest,AgentControllerQueryTest,ListingLiveFixtureIT package | 首次缺 requests.json，补齐封存输入后 0，517 通过，1 跳过 |
| mvn 离线构建 gateway -am package，r01_compose.py build / deploy，网关 Compose up -d --no-deps --no-build --pull never | 0 |
| run-init-manifest.sh --mode r01-t05-addresses / r01-t05-qwen --container bk-rag-dev-r01-mysql-1 | 0，分别首次执行 1 次，复核重复执行 0 次写入 |
| r01_compose.py restart / qwen / inspect-qwen | 0，重启先于模型切换 |
| r01_live_probe.py PROBE / LOAD / SEARCH / watermark / pilot / session / CLOSE / summary | 0，修复前入口错误另存 |
| Python 单测 test_r01_compose、test_r01_live*、test_t05_live*、retired、Nacos、host-agent | 6 + 17 + 19 + 4 + 19 + 8 通过。test_init_manifest.py 单独执行校验 281 项 |

本机原件保存在 runtime-logs 下 sessions 和 diagnostics 的 2026-12-29/live-compose 与 2026-12-30/live-compose。含 containers-before、before、build、recovery、qwen、watermark、domain、session、summary 和 qwen/calls.log。首次 Maven 失败日志被后续构建日志覆用，保留重建成功日志。

## 真实房源入口与计量边界

工作台 → 网关 → Agent → Listing → RAG → ES 与 Milvus → Listing 再验身份及真源 → Agent。直访缺网关认证被拒。修复 KI-449 后，两索引各 110 条，账本 120 条，140 事件。110 APPLIED 含 10 删除，另有 5 ACCEPTED 旧版、5 RETRY_PENDING 单路。原业务主键、事件版本和旧库快照保持。只使用原题自带的编号 EQ，未加载标准答案。

23 个不同题面均核验成功。20 道精确排除题分别为 5 删除、3 售出、2 下架、5 旧版及 5 单路滞后，均无结果及重排。普通 0、1、2 返回 5、1、5 条。对照真源顺序、文档号、版本、11 字段正文和拼接上下文。投影附加描述不应出现在最终正文。另从业务夹具选一套在售记录精确命中，注销本次会话后同请求 401 且新增模型调用为 0。账号为 ADMIN，不能等同两种授权，亦未验证检索中途撤权。

| 物理观测 | 实测 | 边界 |
|---|---|---|
| 双模型 | 房源窗口 166 次。固定探针各 9、文档向量 120、查询向量 24、重排 4，162 个重排输入 | 含额外正例。HTTP 派发点计数、输入摘要、请求标识摘要、原分及每个向量摘要。SDK 下层传输重试未独立取证 |
| 查询 Embedding / 重排 | 累计 4.824 / 1.177 秒，收发正文 335861 / 56531 字节 | 不含传输头 |
| ES / Milvus | 23 道题的分片查询计数增量 23、查询耗时增量 182 毫秒，Milvus search NQ 增量 23 | NQ 不是物理 RPC 次数 |
| MySQL / 网络 | 全库 SELECT 增量 916，六容器收发增量 3631778 字节 | 含采集、心跳等，线程快照在逐题回执 |
| 端到端 | 成功的 23 题按最近排名法 P50 685.125、P95 2519.624、P99 5576.505 毫秒，成功样本无超时 | 包括 Docker 调用端。早期失败另存，不推断整体超时率 |

未冻结预算。仍缺请求级 SQL 与 RPC 次数、耗时、应用与 SDK 重试分层、Milvus 物理耗时、队列与并发上限及独立四阶段全序列。返回接口会移除内部阶段信息。独立日志和成功返回无法代替 DOMAIN 全池及拒绝证据。正式核定、R04 READY 和二种授权各两轮 120 题均未完成。未改算法、质量阈值或重试上限。
