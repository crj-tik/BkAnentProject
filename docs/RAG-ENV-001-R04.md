# RAG-ENV-001 修订 4 · r01 开发环境回执

**2026-12-29 09:35:34 UTC+8　环境 PARTIAL　T05-LIVE BLOCKED**

执行端为本机开发工作区。按[开发期复用规则](../AGENTS.md)沿用 `bk-rag-dev-r01`。本次确认了旧数据来源、候选内容复现和部分业务身份调用。**尚不能启动正式回放**。冻结 A、历史报告、T05-DEV 结论、逐题重复性和严格停止条件保持原样。未调召回或重排参数。

## 先看业务数据

| 关联 | 现场结果 | 证据边界 |
| --- | --- | --- |
| 开发组题目 → 编号 | 100 题使用旧入口，20 题 `dev-access-0..19` 为排除题，编号只取题面原有 EQ 过滤 | 预期排除编号独立保存，正向答案为空。不从答案、检索命中或模型构造请求 |
| 源 → MySQL | 120 个稳定主键及修订均匹配，110 条未删除、10 条墓碑。最新已应用且满足在售、未删除、未签约排除条件的有 80 条 | 80 是只读 SQL 筛选结果，不代表用户最终命中 |
| MySQL → 账本 | 历史 130 个 UPSERT、10 个 DELETE，120 个最新事件 ID、版本、摘要和删除状态匹配，房源出站为 0 | 候选 Listing 从实库行复算 110 个非墓碑投影，另验 10 个墓碑，未重发历史事件 |
| 账本 → ES / Milvus | `rag_listing_knowledge_v1` 与 `rag_listing_knowledge_sf_bge_m3_v1` 各 110 条。逐条核对物理键、正文、元数据类型、摘要和各路预期版本 | ES 无超时或失败分片，Milvus 强一致查询。未测向量数值一致性、召回或重排质量 |
| 版本与迟到 | 110 条 APPLIED 含 10 个墓碑。5 条 ACCEPTED 目标 2、确认 1/1。5 条 RETRY_PENDING 目标 2、实存 2/1、确认 2/0 | 两列依次为关键词和向量。保留原水位及重试状态。120 行模型绑定为空 |
| 真实状态及授权 | 候选 Listing 签名，实调 RAG `getStatus` 120 次，逐条匹配。匿名访问 Auth 返回 401，开发账号仅正常登录一次，身份及房源读权限通过 | 使用真实 Auth、RAG 服务。令牌只在探针进程内传递，未改 `.env`，未刷新或重登 |
| 候选业务入口 | 20 份独立请求经 Agent 签名、Listing 验签及授权范围核对。Memory 验证调用方、`memory.search` 和真实 Auth 回签 | 候选业务类运行在已有工作台的同一临时 JVM。未跨 Agent、Listing、Memory 三个独立服务检索。私有偏好修订 0，正文许可回调 0，模型请求 0 |

[合成源与答案分离](rag-t05-live-listing.md)及[存取恢复规则](rag-t05-live-fidelity.md)沿用前轮。开发组 manifest 为 `56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277`，execution 为 `08a5ca189128421c4149356eaa3c23031910b6bbf0bc395970edc184e78cc90e`。

## 原地适配与恢复边界

12 月 28 日先为现有 RAG 和 Listing 相关表留存一致性备份。本机忽略目录 `runtime-logs/diagnostics/2026-12-28/live-reuse/recovery/` 的恢复清单 SHA-256 为 `00f458ce9774c6dc1de0bcd5dddfc5893a84c21f9061d4fa9ec9dbab29601f75`。未演练还原。如需恢复，先停相关写入，核对备份摘要、迁移记录、当前版本和后续变更，只处理核准范围。不得整库覆盖、删除新增业务记录或回拨自增序列。

[受管执行器](../scripts/deploy/run-init-manifest.sh)核对 275 项摘要、既有容器、网络、卷和本地端口。`r01-t05` 仅选 2790 和 2800。2790 为旧表补两列可空绑定。2800 仅使用固定摘要的 `listing/source.json` 和 `evaluation/dev/listings.json`，完整匹配事件和账本后才补齐整批缺行。普通初始化及升级跳过 2800。该过程未从评分材料取字段，也没有更新 ES 或 Milvus。

首次业务事务因学区、交通各 20 个缺值在普通等号下无法通过回读而回滚，2790 保留。在 2800 登记前修正可空字段比较，成功写入一次，第二次执行仅验证（`apply=0`）。使用原始非连续 ID 539010000 至 539010195，`listing_info` 下一自增值为 **539010196**。12 月 28 日核对、29 日启动后及真实身份核对三次快照摘要一致，为 `64135a1d09dcb7ca7e07506720b978f9c961739460f53774a39d0b76e9505d51`。

## R04 环境和配置

| 项目 | 所见与判断 |
| --- | --- |
| E0 资源与并行 | Windows 11 x64，宿主可用内存约 5.1 GiB，D 盘可用约 381 GB。Docker Desktop Linux 29.8.0、Compose 5.5.1，24 个逻辑处理器，7.47 GiB，max_map_count 262144。宿主 JDK 17.0.12、Maven 3.9.14。14 个常驻容器采样合计约 3.7 GiB，正式并发余量及峰值未测。使用本地 Maven 缓存，未验证外部模型出口 |
| E1 构建 | 干净 A 独立构建五个 JAR。候选复建与上轮内容相符，仍需正式业务变更复核 |
| E2 范围 | 12 月 28 日晚、29 日上午沿用 r01 原网、原卷和本机端口。MySQL 为 127.0.0.1:3306。未新建 Docker 资源、未重发配置、未启用后台发布。未完成五服务专用身份、队列、ACL 和全时段并行保护核定。发现归属、数据或授权不符即停 |
| E3 依赖 | 下表列出现场核对结果。Nacos 使用 BK-AGENT / DEFAULT_GROUP。四份配置匹配，一份有差异 |
| E4 业务 | 仅 Auth 和 RAG 就绪，两者的实际修订和包摘要均与 A 不符。普通检索、记忆检索、索引、管理四组 RPC 导出及订阅矩阵未齐 |
| E5 重启 | 两次启动 Docker Desktop 后，预检跟踪的 11 个容器 ID 一致，启动时间变化，无 OOM。未进行五服务同窗的 RAG 单独重启、注册恢复、峰值及回退演练 |
| E6 判定 | PARTIAL。具备本地复核条件，缺 R04 READY |

| 组件 | 版本或运行信息 | 实际检查 |
| --- | --- | --- |
| MySQL | 8.4.11 | 健康，事务、迁移回读和重跑通过 |
| Nacos | v3.1.0 | 健康，已读配置与注册 |
| config-init | 既有初始化任务 | 历史退出 0，本次未重跑 |
| Redis | 7.4.11-alpine | 健康 |
| RocketMQ NameServer、Broker | 5.3.1 | 均健康，未发送测试消息 |
| ES | 8.15.3 | 容器健康，单节点 yellow，目标索引可读 |
| etcd | 3.5.5 | 健康 |
| milvus-minio | 镜像短 ID 14cea493d9a3 | 健康 |
| Milvus | v2.4.17 | 健康，19530 数据查询成功 |
| Auth | 9101 / 20881 | 已注册，readiness UP，真实身份及权限 RPC 成功 |
| RAG | 9018 / 20898 | 已注册，readiness UP，真实状态 RPC 成功 |
| Agent、Listing、Memory | 无健康注册 | 仅在探针中加载候选业务类 |

实际运行的 Auth 和 RAG 共享镜像 `sha256:09e739e3a3eebe7616259c9ad02f2ca14aac96d64f8c88829a98aa9c1ca2e7f3`，修订 `dd1cb724a110f4317381b070bc5f1a736896d4e5`。两个运行 JAR 分别为 `5a9f99961a5de090657a54cfce832806ce91aa8c21e86833b5a3d2dcbce135f2` 和 `2ff5bc1b616f9f469f47758454a3e4f25529423fbd3d082e75bebc8ee87cdfe6`。

`rag-service.yaml` 线上内容按 LF 规范化的 SHA-256 为 `05685fa7613d5834e347c7ab4a1b2c9748950f20992568c83848f17adda4308b`，仓库为 `48dc8b74f44e8da02152ededc0b4fd96879d712b65f9db6c78f14482e08d94d3`。解析 YAML 后唯一差异为现有允许列表缺少 `cn-beijing.maas.qianwenaiapi.com`。未修改网络权限。旧 BGE 集合不能充当千问 2560 维 Base64 的索引。原 BGE 双模型及千问 `qwen3.7-text-embedding`、`qwen3.7-text-rerank` 均未在本轮推理。评分版本、Memory 登记、外发范围、额度、回退条件和正式投影仍须逐项核定。

## 制品重新核对

本轮适配与验证工具提交为 `dfc214319fb2d031b9acafdd0f688243e06e69b6`。该提交用于追溯现场操作，未部署到运行中的五服务。

起点为干净分支 `codex/t05-live-listing-candidate` 的 `ad6b5a11ecca9799c52516076d14a8c8680fd2b5`。候选业务修复来自 `1a07eb3bb191b1ef6bdc4f0f26fd6c2d0c4c53b9`。本轮改动限开发约定、迁移、探针、验证与记录。A 固定为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`，候选源码指纹为 `8b33df642717ed262875615c191de2a4d93e6160926fca7283e2a50f2cb467a2`，本轮候选清单 SHA-256 为 `56893e8f6361463ac83f180bfcc17dc14ad21fec33f8491291f6d5e14b917b62`。

| 服务 | A 本次构建 SHA-256 | 候选本次构建 SHA-256 |
| --- | --- | --- |
| agent-service | `873f24f350b297c4368644e253e291f163be535e448013549131271707d8ff14` | `b2d49a685424690a1b693cae4030ea1233cc04b79381a559bdddf402b7240231` |
| auth-service | `4fd8ee4ab01dee6090f607a73563f77061fe18da1945aea7e18eb7f5669ee587` | `142aefd6dc0c0b08619ab689c9db3f6bf986807ab980f36451fe0e9de30be831` |
| listing-master-service | `eb92f8743f2b51b0a41eca48f1ab17083d3e9f12996daa2bb352893fe9abaff0` | `1acbaf92b0972052bf9a47491e377c18364e07a384197ccd51e6325d2540afab` |
| memory-service | `e36106437efc61bb2ba82ab3a458cd712a3470599114553e8d21208778475d63` | `6a206c9426ecf0f572f92b78a68bb332e56b4a0385dadd2838bcccae2f3b84c1` |
| rag-service | `fe83da615d948e8bfad27faba7d5597ee5768ffebdea8f1b8bf636e71f3d8a66` | `22c5e6c2cfa2249f11137c58ae7a2c495434d4ac776e4015286b8158857a37d2` |

按条目比较上轮和本轮候选，递归核对本地构建的 common 和 a2a 依赖，剔除 ZIP 打包时间影响，五包内容一致。文件摘要仍按原字节分别保存。候选相对 A 有千问协议和绑定校验、合成源存取恢复、原始编号过滤入口及指定私有偏好策略差异。旧入口仍处理其余 100 题。A 仍无法表达 20 题，不允许替换 A 或将候选内容相符当作正式等价。当前为 CONTENT_MATCHED / REVIEW_REQUIRED，未签发放行。

## 复验及留证

构建按[上轮复验步骤](rag-t05-live-fidelity.md#复验和结果)与[冻结 A 构建步骤](rag-t05-live-preflight.md#复跑只读检查)分别执行。使用仓库 Maven 设置和离线缓存。

- `RagLiveSourceIT` 1 项通过。候选五模块 `-am -Dtest=*Rag*Test,ListingMilvusServiceTest,AgentControllerQueryTest,ListingLiveFixtureIT package` 共 518 项，517 通过、1 项跳过。跳过的 `MemoryRagOutboxMySqlTest` 随后单独用现有 MySQL 执行通过，测试前后偏好、投影、出站表均空。该测试使用模拟索引回执。
- 工作区 `-pl rag-service -am -Dtest=*Test,RagDevDefaultPathIT,RagLiveEntryIT,RagLiveCandidateIT,RagLiveProjectionIT package` 共 999 项通过，其中 common 214 项、RAG 785 项。两组测试有交集。
- Python 的 `test_t05_live_reuse.py`、`test_t05_live_plan.py`、`test_t05_live_preflight.py`、`test_r01_host_agent_runner.py`、`test_retired_migration_runner.py` 共 22 项通过。`test_init_manifest.py` 校验 275 条通过。

在本工作区使用留存输入复核。下面的预演只显示迁移范围，业务检查不发起登录。若本机已提供短期令牌，工具会向已核对的 r01 验证身份。`--login-r01` 仅本轮单独授权使用一次，未放入复跑命令。

```powershell
& 'D:/tool/Git/Git/bin/bash.exe' scripts/deploy/run-init-manifest.sh --mode r01-t05 --container bk-rag-dev-r01-mysql-1 --dry-run
$work = '.work/2026-12-28/live-reuse'
$archive = 'runtime-logs/diagnostics/2026-12-29/live-reuse'
$out = "runtime-logs/sessions/2026-12-29/live-reuse/check-$([guid]::NewGuid()).json"
python -I -B -X utf8 scripts/verification/t05_live_reuse.py --data "$work/verified" --previous .work/2026-12-28/live-fidelity/candidate --candidate "$work/review" --entry "$archive/judge-candidate.json" --original "$work/original" --out $out --rpc
```

预检正常产出阻塞回执时退出 2。现场脱敏证据位于上述本机归档，未提交令牌、原文、备份或构建目录。三个文件的 SHA-256 如下。

| 文件 | SHA-256 |
| --- | --- |
| rpc1.json | `e7985741af4729236e82698de5adb7b63ec0297e4cf69821e7ca90c8bfd4bb2b` |
| startup.json | `c6eefe4228f640d9d27ec297f287189d5abdad1057ed0c319ef830176d0d61a7` |
| business.json | `bb8d1e889a0425fe21e7c01b192d0deb0ebcbdc249a7f66a1dd84c09c0fff7d7` |

## 解除阻塞的依赖顺序

1. 基线复核方先核定候选相对 A 的业务差异、配置和回退点。保持 A 可复建，不覆盖历史基线。
2. 开发端在已有服务上确认窗口、身份与后台作业范围，补齐五服务注册、四组 RPC、单独重启恢复和资源实测，重新交回 R04。配置发布、实际模型调用及投影重建须先满足独立授权和费用条件。
3. 有效业务身份及可用的本人偏好样本就绪后，实测 Agent → Listing / Memory → RAG、真实 Auth、私有许可与领域回查，按请求关联 RECALL、RERANK、RETURN、DOMAIN。缺一阶段不得放行。
4. 两种授权各两轮全量执行，逐题严格比较，并按模式、阶段、组件记录物理请求、重试、字节、SQL、并发、排队、分位耗时、最大值、超时及剩余时限。无实测预算不冻结，不放行 T05-LIVE、T13 或 T17。

## 2026-12-30　r01 Compose 增量复核，仍为 PARTIAL

[逐项证据](rag-t05-live-compose.md)更新 E1 至 E5 的候选实测。原 A 和历史回执保持。E1 复建同源、五包内容核对通过，候选未正式核定。E2 工作台原身份拆分为各自固定地址，千问单列受限账本，沿用持久卷，未核齐正式窗口与全部 ACL。E3 五服务和网关配置一致，原依赖和房源快照保持。E4 实装五服务及网关，四组七条订阅可按客户端归属，真实房源双路和私有专用 Dubbo 回调已联调。E5 仅切换前 RAG 单独复启通过。带 5 旧版和 5 单路滞后样本的千问账本不得直接 fresh 复启。E6 未达 READY。无真实双授权逐题四阶段、常驻私有业务全链与请求级物理预算。

## 2026-12-30 下午　千问非空快照候选，仍为 PARTIAL

[实测记录](rag-t05-qwen-restart.md)与[脱敏回执](rag-t05-restart-evidence.json)关联五包、网关、配置及每段原始记录摘要。已验证 RAG 单独重启、房源负例保持、私有写前许可和撤回、临时权限撤销。现场已切换到 6af7f08b，只能用新回执做运行态核验。此前环境的只读历史证据仍可独立重算。常驻私有分发、投影和领域搜索关闭。缺项见实测记录，不签发 READY。

## 2026-12-30 晚　逐请求计量后复位，PARTIAL

同一 r01、同一 6af7f08b 只读制品。临时观测结束后重建五服务和网关，复核 18 个健康实例、业务 JAR、订阅、原账本和 110 个向量摘要。计量扩展已卸载，未启用常驻私有路径。当前实例使用[逐请求回执](rag-t05-physical.md)的 runtime 检查，下午实例仅离线重算。11 道题两遍仅用于诊断，尚无完整的分路、故障、并发和传输计量，候选未重新核定。R04 不签发 READY。

## 2026-12-31　连接及重试实测后恢复，PARTIAL

[传输实测及复核](rag-t05-transport.md)使用原候选 6af7f08b 和原 r01。已复核双请求重叠、三个定向故障、恢复后 18 个健康实例、业务制品、订阅和房源水位。当前实例用 r01_transport_audit.py --runtime 复核，12 月 30 日的两套证据仅离线重算。窗口已关闭，临时计量包已卸载。短连接、共享流量、双授权和常驻私有许可等证据仍不完整，不签发 READY。
