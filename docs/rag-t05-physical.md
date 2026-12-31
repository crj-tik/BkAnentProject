# T05-LIVE 逐请求物理计量

2026-12-30 晚，r01。**历史诊断快照：当时 R04 PARTIAL、正式回放 0/4、物理预算未冻结。** [脱敏回执](rag-t05-physical-evidence.json)与[重启前序记录](rag-t05-qwen-restart.md)分别核验。下列数字只适用于这批获准的合成请求，不是资源配额或放行条件。12 月 31 日传输、故障与并发实测后的当前范围见 [T05-LIVE 传输回执](rag-t05-transport.md) 和 OpenSpec 的单一放行门。

## 运行范围与恢复

本轮计量工具和脱敏回执提交为 `7b5cc21de46b4b0767babcd6cd51e8724b6661cd`。已逐文件核对该提交中的诊断包 Java 源文件、Compose 附加层与 run06 构建输入摘要。

- 冻结 A 仍为 `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8`。使用独立候选 `6af7f08b23c5fd3b765caad74e4c5c31e288d214` 的 review3 构建，业务源码组合摘要 `c9ee5e3074d010ecd3e42800ea56a84cd9a795f1001b3fc1510b077ce9d45d00`。当晚工具从 `e93a07d6` 接续。未重编或替换业务 JAR。
- 同一 Compose 项目 `bk-rag-dev-r01`，五服务及网关使用 `sha256:1fa927ae12b5558ddcf68213659e2b88c35695cc8192278e2b0247cbd5cba3e1`。使用附加层 `docker-compose.r01-meter.yml` 和 Java 17 诊断包临时重建应用容器。运行时只读核对 JAR、挂载、配置和 Nacos 注册与订阅。计量包、启动器、6 个业务 JAR、Nacos 配置及命令日志的完整摘要见回执 deployment。
- 只读复用 120 行房源、140 个事件、110 个向量及原旧版和滞后负例，未改索引、账本或数据库权限。每轮后及卸载前后逐项比对，封存值 `30d68720052c783d91b7db6b15ca2521cbde9874c8185adf1a7c897578aa0d0d`。未发送私有记忆，未压测或注入故障。
- 卸载计量包及临时套接字后恢复原只读启动器，使用新的已关闭日志目录，避免追加历史证据。6 个应用的业务 JAR、镜像和订阅一致，另 12 个常驻依赖与 3 个已退出的初始化容器身份未变。18 个运行实例健康，原启动器只有就绪记录，模型外发窗口关闭。

## 逐题实测

[逐请求计量表](rag-t05-physical-requests.csv)使用 iteration 和 devIndex 两个零基序号定位每次调用。Ns 为纳秒，SocketRx 和 SocketTx 为端口窗口读写字节。QUERY 和 RANK 的 sent、received 为应用正文长度。首题的 Milvus 服务端差值和无重排题的 RANK 列留空。每次审计都从本机原始记录重建并逐列核对该表。

按 dev/queries.json 的零基序号 0–9 和 11 串行执行两遍，涵盖六类题目，同一测试身份和原授权配置。18 次 query，4 次 query-filtered。经工作台调用网关、Auth、Agent、Listing、RAG、ES、千问和 Milvus，再核对 Listing 真源字段、版本、返回顺序及组装内容摘要。11 对结果相同，22 次成功，超时 0/22，无降级。另有独立关键词探针通过 Listing 进程调用真实读接口，候选 80 条，领域回查 80 条，不计入这 22 次。

| 观测范围 | 样本 | P50 毫秒 | P95 毫秒 | P99 及最大毫秒 |
|---|---:|---:|---:|---:|
| 工作台到网关往返，包含 docker exec 和 curl 启动 | 22 | 932.511 | 1487.482 | 2200.393 |
| ES 搜索入口 | 22 | 16.540 | 148.203 | 151.349 |
| 向量存储入口，含向量化 | 22 | 421.892 | 753.319 | 828.438 |
| Milvus 客户端 search | 22 | 255.587 | 406.272 | 441.726 |
| 查询向量 HTTP | 22 | 159.628 | 271.717 | 393.780 |
| 重排 HTTP | 18 | 306.815 | 544.954 | 544.954 |
| 账本任务 | 22 | 34.285 | 53.563 | 75.783 |
| 每请求业务 SQL 累计 | 22 | 34.015 | 47.627 | 63.486 |
| Listing 领域回查方法 | 22 | 4.335 | 5.901 | 6.124 |
| 每请求各阶段提交到开始执行的时间之和 | 22 | 0.262 | 0.389 | 0.543 |

使用最近秩分位数。P99 在此样本数下等于最大值，无法估算长尾上限。嵌套方法、双路并行和等待下游的时长不能相加得到总延迟。

| 项目 | 实测值 | 归属与限制 |
|---|---|---|
| SQL | 3,008 次，Auth 440，Listing 36，RAG 2,532。单题 20–202 次 | 用同进程同线程内的业务跨度识别 Connector/J execSQL，排除另 4 次窗口内 SQL。连接获取、MySQL 协议命令与 SQL 分列。最高 202 次由 20 次 Auth、2 次 Listing、180 次账本读取构成。逐个验证可见性方法内的 SQL，未改变双路候选逐项核验或去重顺序 |
| Dubbo | 264 次，单题 12 次。请求 224,002 B，响应 375,137 B | 按请求号和端口对匹配发送、服务端解码、返回解码，含帧头，排除心跳。每题网关到 Auth 1 次、Agent 到 Auth 5 次、Listing 和 RAG 到 Auth 各 2 次、Agent 到 Listing 及 Listing 到 RAG 各 1 次 |
| 检索及重排 | ES 和 Milvus 各搜索 22 次，重排共接收 1,126 条，单次最多 80 条，最终共返回 76 条 | ES 每次服务端查询增量为 1。Milvus 首题前集合搜索时序缺失，首次 count 和 sum 差值保持 null，其余 21 次 count 增量各 1。未从合并后候选推断分路命中数 |
| 应用层尝试 | 关键词、向量、账本各 22 次，重排 18 次，共 84 次，额外尝试 0 | 在同一工作任务内数实际 Callable 调用。无候选的 4 题未派发重排 |
| SDK 与底层尝试 | Dubbo 264/264，HTTP 40/40，Milvus 24/24，gRPC 24 个调用对应 24 个子流。未观察到重试 | 前两数为逻辑调用和派发。首题有 3 次 Milvus 客户端逻辑调用，只有 1 次 search。ES 22 个入口及 22 个内层节点调用按嵌套和服务端增量校对。Spring Retry 本批未进入。未触发的故障分支不能推导最大重试数 |
| 模型请求和响应体 | Embedding 3,274 / 304,788 B，重排 330,994 / 59,284 B | 按发送拦截器计算，核对发送序号、响应标识摘要、逐位置原值和实际 HTTP 执行次数。对 22 个题面请求和 18 个重排请求分别统计，探针单列 |
| JFR 收发采样 | MySQL 4,948,604 B，ES 1,405,048 B，Milvus 1,407,926 B，HTTPS 573,847 B，Redis 29,502 B | 6 个进程在独占窗口内完成的 socket 读写，按远端端口分类。可能包含后台连接、压缩和握手，无法区分全部连接、传输重发或包头。避免与 Dubbo 帧或未压缩正文相加 |
| 排队和线程 | 同一请求待执行峰值 2，执行峰值 2，RAG 相关业务线程峰值 3。阶段完成后最短剩余时间 4.171 秒 | 按提交至任务开始、任务开始至结束两组半开区间计算。提交耗时包含调度开销。线程占用包括等待。串行窗口没有测量并发容量或压力下队列深度 |

## 外发与失败记录

同一 60 次窗口已关闭。**52 次有完整发送和响应记录，另为早期试跑保留 6 次额度，共按 58/60 扣减。** 无法还原早期全部请求，58 是计账值。原始缺口保留，未拿早期试跑作为正式样本。

| 批次 | 实际结果与处置 |
|---|---|
| run01 | 关键词已返回，Windows 共享信号覆盖失败，scenario 退出 1，未形成完整事件。改为按序号单次发布，六端逐个确认 |
| run02 | keyword 退出 0。发现关键词请求可能触发固定双模型就绪检查。RAG 记录到 2 次 HTTP 执行和 443 端口读写，原发送日志只有 READY。暂停计量并停止该 RAG 进程，早期两批合计预扣 6 次，含已观察到的 2 次 |
| run03、run04 | run03 只构建，探针测试暴露阶段名称丢失。run04 修复后，实际拦截器类名校验失败，verify 退出 1，未开启窗口。修正匿名内部类的合成方法引用识别 |
| run05 | 显式注册原发送拦截器并核对实际构造器，真实 HTTP 执行前再次检查活动窗口及发送调用栈。4 次显式探测和 2 次就绪探测全部匹配。首次 Milvus 查询时序尚未生成，scenario 退出 1，未跑混合题 |
| run06 | 继承前次原值、时限和额度。4 次显式探测、2 次自动探测、40 次业务调用全部匹配，未检出已关联原值漂移。启用前持久占用一次性窗口，结束后 STOP 与 CLOSED 均已复核 |

## 命令与取证

| 已执行命令或阶段 | 退出码 |
|---|---|
| `python -I -B -X utf8 scripts/verification/r01_physical.py <动作> run06` 依次 build、deploy、verify、scenario、restore、restored | 各 0，单次执行记录，窗口已关闭，禁止复用 |
| `python -I -B -X utf8 scripts/verification/r01_meter_audit.py run06`，另加 `--runtime` 检查本次恢复实例 | 各 2，证据一致，正式门槛阻塞。退出 1 表示证据或现场异常 |
| `python -I -B -X utf8 scripts/verification/r01_restart_audit.py` | 2，只重算历史回执 |
| `mvn -gs .mvn-settings.xml -s .mvn-settings.xml -o -B -ntp -pl rag-service -am "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=RagLiveReviewTest" test` | 0，6 项 |
| Java 17 编译运行 r01.meter.ProbeTest，Python unittest 运行 test_r01_meter、test_r01_restart、test_r01_pool、test_r01_compose、test_r01_live*、test_t05_live*、test_retired_migration_runner、test_r01_nacos_sync、test_r01_host_agent_runner | 各 0，Python 共 105 项 |
| `python -I -B -X utf8 scripts/deploy/test_init_manifest.py`、`openspec validate upgrade-isolated-rag-retrieval --strict` | 各 0，282 项迁移清单校验通过 |

本机诊断根目录为 `runtime-logs/diagnostics/2026-12-30/physical/`。保留各批次原始日志与证据、run06 的 scope、trace、events、qwen、verified、completed、restored 和逐请求汇总 summary.json。仅提交脱敏字段和摘要。复核使用同机原始文件，`--details` 可输出与 detailsSha256 对应的明细。命令日志放在 `runtime-logs/sessions/2026-12-30/physical/`。

## 正式预算与放行

执行单第 8 节要求按授权、模式和阶段复核物理成本。此处只锁定样本和测量摘要。最大调用次数、候选上限、重试、耗时、并发、SQL、网络及模型成本上限均保持未核定。原总时限、阶段截止、停止规则和复验次数不变。

本段是 2026-12-30 当时记录的继续条件，已由 12 月 31 日实测和范围收敛决定取代：网络收发归属、定向故障重试和双请求受控并发已完成，不再拆成开发线；旧授权四轮从当前矩阵移除。当前只按版本化授权执行两轮各 120 题，并在同一正式放行流程中复核候选、R04 READY、四阶段证据和预算。T13 正式对比仍关闭。
