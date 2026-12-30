# T05-LIVE 千问带数据重启和私有索引许可

2026-12-30 北京时间。r01 候选通过本次限定联调。R04 为 PARTIAL，正式回放 0/4，物理预算未冻结。T13 正式对照继续关闭。

## 实际部署和回退边界

冻结 A 为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`。本次代码 `6af7f08b23c5fd3b765caad74e4c5c31e288d214` 从 A 加候选清单组装，源码摘要 `c9ee5e3074d010ecd3e42800ea56a84cd9a795f1001b3fc1510b077ce9d45d00`。原入口、召回、融合、重排、授权分组和判定阈值沿用。新增独立索引授权 RPC、受限账本模式及诊断工具。业务契约已变更，候选仍为 REVIEW_REQUIRED。

原 r01 五个服务和网关均从镜像 `sha256:56c11c12…` 切换到 `sha256:1fa927ae12b5558ddcf68213659e2b88c35695cc8192278e2b0247cbd5cba3e1`。检查实际 PID、容器所用 JAR、只读挂载、配置摘要、Nacos 注册及订阅。[脱敏回执](rag-t05-restart-evidence.json)保留完整摘要和每段本机原始证据指纹。

| 业务进程 | 运行 JAR SHA-256 前 12 位 | 订阅的 RAG 能力 |
|---|---|---|
| Agent | 7614f4f501dd | 检索、管理 |
| Auth | db9f0bc81183 | 提供授权与身份核验 |
| Listing | f88dd9cfd576 | 检索、索引 |
| Memory | 9c759d314209 | 检索、记忆检索、索引，另提供候选和索引许可 |
| RAG | 3c3ada85eb5d | 提供四组 RAG 接口 |
| Gateway | 9656d10fb493 | 原业务路由 |

复用 MySQL、Nacos、ES、Milvus 及其 etcd 和 MinIO、Redis、RocketMQ、MinIO、MySQL MCP 和工作台。18 个运行实例健康。没有新建数据库、网络、卷或迁移房源。临时权限与两条合成记忆由受管清单和执行器处理。原镜像、部署前容器和配置摘要保留。旧 fresh 启动条件不再满足，禁止把旧镜像直接指向非空千问账本。若核验失败则关闭外发、保留现场，先核对封存绑定和物理数据，再选择与原账本匹配的已验制品。未实测可写回退。

## 重启及领域回查

`t05-snapshot` 仅用于冻结负例的候选。全空间模型绑定不变，仅开放核验过的房源空间，禁止建目标、提交、后台修复和人工重放。完整水位包括 120 个文档、140 条事件、110 条 APPLIED（含 10 条删除）、5 条旧版 1/1 和 5 条单路滞后 2/0。ES、Milvus 各 110 条，逐条向量与原始写入回执匹配。10 条未收敛记录的物理旧向量也参与封存。启动前后摘要为 `30d68720052c783d91b7db6b15ca2521cbde9874c8185adf1a7c897578aa0d0d`。

首次部署和独立重启均无模型请求。重启命令至健康约 45.499 秒，其余 17 个实例启动时间不变，四组订阅矩阵一致。随后经网关、真实 Agent、Auth、Listing、RAG、ES、Milvus 与 Listing 真源回查，对照重启前同题成功记录，完整候选顺序及领域应答一致。

| 开发题 | 返回 | 重排候选 | ES 查询毫秒 | Milvus 延迟计数增量之和 | 端到端毫秒 |
|---|---:|---:|---:|---:|---:|
| dev-single-0 | 5 | 80 | 11 | 177 | 3319.38 |
| dev-access-0 | 0 | 0 | 7 | 172 | 538.80 |
| dev-filter-0 | 1 | 1 | 9 | 169 | 948.50 |
| dev-same-0 | 5 | 80 | 6 | 211 | 1257.72 |
| dev-access-1 | 0 | 0 | 5 | 239 | 552.58 |

每题均观测到一次 ES 查询及一次集合搜索。Milvus 列直接取 `milvus_proxy_collection_sq_latency_sum` 的增量，未猜测单位。网关耗时包含工作台调用开销。仅本次 5 个串行样本，P50 为 948.50 毫秒，P95 和 P99 都为 3319.38 毫秒。未观测到超时。不可外推容量。

## KI-451 和模型调用

受控工作台加载相同的候选 RAG JAR，经专用 Dubbo 入口、真实常驻 Memory、MySQL 和临时双索引验证。私有账本为进程内 H2，未修改常驻房源账本。两条合成偏好各核对来源、投影、版本和内容摘要。索引许可与查询许可分开，索引回调仅传元数据。ES 和向量后端每次 UPSERT 均独立签发，4 次签发耗时 11.19 至 25.60 毫秒。部分及全部撤回后，同一原事件重放共 4 次均在存储写入前返回 FORBIDDEN，耗时 6.56 至 9.60 毫秒，未触发正文嵌入。

STRICT 和 ALLOW_DEGRADED 分别执行部分许可、许可响应丢失、池外编号、全部撤回。8 次实际查询回调中，只有两次部分许可在回调后发送各 1 个候选重排。不可用与池外编号由专用进程在真实回调后定向模拟。临时样本、索引与集合已清理，查锁权限已撤销，Memory 单独轮换后旧会话 1 → 0。常驻私有投影、分发、领域搜索保持关闭。

| HTTP 派发 | 次数 | 请求字节 | 响应字节 | 累计毫秒 |
|---|---:|---:|---:|---:|
| 向量探测 | 4 | 712 | 165048 | 1270.84 |
| 重排探测 | 4 | 708 | 992 | 411.22 |
| 私有正文向量 | 2 | 692 | 27712 | 276.46 |
| 查询向量 | 13 | 1504 | 180102 | 2103.16 |
| 业务重排 | 5 | 48098 | 8911 | 1279.53 |

本次额度 28/60。房源 14 次，含首题自动就绪探测 2 次。控制器先跑 4 次固定探针，再按原拦截器 1300 的计数上限预占 1284 个槽位，故序号从 4 跳至 1289，实际只再发出 10 次。私有侧 14 次，与房源串行。每笔记录请求摘要、响应标识摘要、位置、向量摘要或重排原分，逐项比对未见同输入漂移。窗口已主动关闭，剩余次数不转入正式回放。

计量边界为应用 HTTP 拦截器的正文收发。5 题期间 MySQL 全局 SELECT 增量 491 次，六个容器合计收发增量 1831101 字节，包含心跳和采样。本机 performance_schema 和通用查询日志均关闭。不能把这些差值归为请求专属 SQL、线上字节或连接尝试。缺少逐请求 SQL 和全链路 RPC 耗时、应用与 SDK 和传输重试分层、队列、并发峰值、剩余时限。仍须取得真实 V2 身份及完整跨主体隔离、常驻私有持久化、补检闭环、四阶段全池有序证据、候选重新核定、R04 READY 和独立正式窗口。两种授权各两轮、每轮 120 题的要求不变。

## 重验和日志

以下命令仅核对已有证据。退出 2 表示一致但阻塞，退出 1 表示证据或现场不符。运行态核对不登录业务、不向模型发请求。旧环境证据继续使用 `r01_live_audit.py` 离线重算。

```powershell
python -I -B -X utf8 scripts/verification/r01_restart_audit.py
python -I -B -X utf8 scripts/verification/r01_restart_audit.py --runtime
```

本次执行顺序与退出码如下。这些是历史记录，写操作和外发不能复用本轮许可。

| 步骤 | 执行记录 | 退出 |
|---|---|---:|
| 组装 | t05_live_candidate.py prepare、inventory，目标 .work/2026-12-30/qwen-restart/review3 | 0 |
| 构建 | 下列 Maven 命令，526 通过，MemoryRagOutboxMySqlTest 跳过 1 项 | 0 |
| 实装 | r01_restart.py 对 review3 依次执行 build、deploy、verify、restart、pilot | 各 0 |
| 私有 | R01_T05_ACTION=pool，R01_T05_REVIEW=review3，受管 run-init-manifest.sh --mode r01-t05-permission --container bk-rag-dev-r01-mysql-1 | 0 |
| 撤权后恢复 | r01_restart.py 对 review3 执行 restore、verify | 各 0 |
| 回归 | test_r01_restart、test_r01_pool、test_r01_compose、test_r01_live*、test_t05_live* 和部署脚本测试共 93 项，迁移清单 282 项，OpenSpec 严格校验 | 各 0 |

```powershell
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -o -B -ntp -pl rag-service,auth-service,listing-master-service,memory-service,agent-service,gateway -am "-Drag.live.listing=$data/listing" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=*Rag*Test,*MemoryIndex*Test,*ListingRestart*Test,ListingMilvusServiceTest,AgentControllerQueryTest,ListingLiveFixtureIT,*Snapshot*Test" package
```

在 review3 下执行，`$data` 为同级 fixture3 绝对路径。首次 review1 仅构建，review2 的 ListingLiveFixtureIT 保护性拒绝覆盖已有 events.json，退出 1。review3 复用同一源数据和题面，改用空输出目录后跑通。会话日志位于 `runtime-logs/sessions/2026-12-30/qwen-restart/`，原始诊断位于 `runtime-logs/diagnostics/2026-12-30/qwen-restart/`。完整原始响应与令牌不提交。
