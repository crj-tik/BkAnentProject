# T24 默认关闭部署的本地预检

2026-12-24 · [OpenSpec 依赖图](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md) · [原版冻结条件](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md) · [T23 原始核对](rag-t23-local-review.md)

**本地预检通过，正式判定 `BLOCKED`。** 没有部署、发布配置、访问真实依赖、开封或消耗正式复验机会。T24 尚未正式验收，T25 未启动。原本的逐题可复现、召回质量、重排质量及性能门槛全部保留。

## 本次实际核对

| 项目 | 观察结果 |
| --- | --- |
| 上游 | 单号 `local-20261224-065909-145848`，重核 T20、T22 并重算负载。T21 缺失，演练和手填结论不能作为放行依据 |
| 版本 | T23 来源 `4899a430`，本次工作树基点 `024fe8e2`，本机目标跟踪引用 `3066de68`。生产源码、POM、受管配置及账本迁移无差异。脚本与测试源另计摘要 |
| 制品 | 重新打包冻结原版 `b2b838bb` 和候选。核对 Spring Boot 入口、应用配置、生产类和内嵌 common。候选编译树、配置、原回放工具摘要与 T23 一致。T23 没有冻结这次的 JAR 字节 |
| 配置 | 两份包各自的 `application.yml` 引用 `rag-service.yaml`，缺省组为 `DEFAULT_GROUP`。两个进程读取同一受管模板。未引入宿主凭据、活动配置中心或调试实例。候选构造后为 `LEGACY`，没有增强调度器或批读对象 |
| 房源 | 33 个空间模板。房源策略 `listing-v2`，schema 1，核对必填及过滤字段、返回白名单、ES 索引、向量集合、1,024 维 COSINE、模型与评分版本。仅对房源使用此关闭态探针 |
| 每个制品、每种授权 | 开发组复合请求 `dev-same-11`，原句各走一次关键词与向量替身，逐条查账 10 次，重排一次，未降级，返回 `rrf-v1`。比较有序候选摘要，不据此评估质量 |
| 水位 | H2 独立装载相同 120 套房源。逐文档比较目标版本、摘要、删除标记、状态、schema 与两路应用版本。每次检索前后相同，且两包相同。写入、状态查询、幂等和管理操作用另一个隔离账本验证 |
| 兼容 | 冻结版 Auth 35 项独立测试，Agent 11 项、Listing 24 项、Memory 45 项。旧消费者通过各自的 common 与候选包做两种授权的编解码回放，覆盖检索、私有检索、索引与空间管理。每种授权有两次房源调用、一次私有重排。进程间没有真实 Dubbo 注册或远端 Auth 调用 |

## 复核与重跑

在仓库根目录使用本机已缓存的 Maven 依赖、JDK 17、Python 3.12 以上和本地 Git 历史。需要独立留存的 T23 原始目录和清单摘要。归档只在采集机上，仓库中不包含 JAR、凭据或原始证据。

```powershell
$tool = 'rag-service/src/test/resources/t24/run.py'
$t23 = 'runtime-logs/diagnostics/2026-12-24/rag-t23/local-20261224-065909-145848'
$prior = '8f3e96b54f7e8f9beacdbe3c55eeefafd5cc69858a58f3866690ec0781392698'
$t24 = 'runtime-logs/diagnostics/2026-12-24/rag-t24/local-20261224-072404-034514'
$expected = 'ca3b7bc59a0a41558f36e81922b65166f59967a1ff46663bc218f845b217b297'

# 只读复核本次记录，重新核对 T23 原始数据、回执摘要和本地版本
python -I -B $tool $t23 --sha256 $prior --verify $t24 --manifest $expected

# 重新离线构建、运行并生成独立目录
python -I -B $tool $t23 --sha256 $prior
python -I -B rag-service/src/test/resources/t24/test_run.py
```

[预检工具](../rag-service/src/test/resources/t24/run.py)的采集、复核出口相同。**退出码 2** 且 `localChecksPassed=true` 表示本地核对通过、正式阻塞。**退出码 3** 表示缺证、漂移或构建与回放失败。参数错误不产生回执。自动化须同时核对 JSON，任何情况均不得据此执行部署。结果始终含 `formalT24Passed=false`、`t24Allowed=false`、`t25Allowed=false`、`rolloutAllowed=false` 与 `formalRetriesConsumed=0`。

每次采集写入 `rag-service/target/t24/local-<UTC 时间>/`，不会覆盖上轮。用独立保存的清单摘要复核。需长期保留的记录按日期转存到本地诊断目录。两包可能因打包时间产生不同摘要，新一轮须使用自己输出的摘要。复核还核对本地生产输入、工具与目标跟踪引用，发生漂移时应在原条件下复核或重新采集，禁止修改回执凑齐。

| 本次留存 | SHA-256 |
| --- | --- |
| 原版 A.jar | `b7811c1985924ad7c77e41182639eb403d5f1d57b9ce8a3edfa13b5b0c986799` |
| 候选 candidate.jar | `7f8d39b98a6566dc53b3d9f8d4e0f065c821878cbdf5fce2c2c1e65863a8ee91` |
| 每份逐文档水位 | `8d1d0a27a11c77024e9fbe2f914cf5a13de0a81d94fbf886b4fabec3cbf7ec6b` |

`inputs.json` 绑定原版、四个旧服务摘要、旧客户端回执、版本、模板与工具。两份探针结果和水位与两份制品、模板一起进入 `manifest.json`。`decision.json` 是派生结果，独立复核时重新判定并比对。受管模板只保存仓库占位符。失败现场没有完整清单时不能作为回退点。

## 正式关闭部署还缺什么

1. T05-DEV 两轮严格通过，T05-LIVE 取得真实基线、时限、并发、重试开销和预算。T13 至 T22 按原依赖验收，T23 对同版正式三组报告与环境隔离证据作出通过决定。自部署模型到位后重新冻结模型和向量空间，沿用逐次调用诊断与全池比较。
2. 按独立环境单保留正在运行的旧包、其余四服务的版本、受管配置前像、读写水位和回退点，核对实际 Nacos 命名空间、分组、Data ID、启动参数及覆盖来源。只更换 RAG，启动时配置需按计划重启后复查。
3. 核实 T02 实际字段覆盖、两路映射、空间就绪、真实 ES、Milvus、Embedding、重排与账本。核对原客户端、四组 RPC、两种授权、实际读写与积压。仅收到写入受理回执不能证明两路应用成功。
4. 任一项证据不足或与冻结条件不一致，维持关闭，定位变更并重验受影响路径。候选制品变化按 T23 重做三组验收。只有正式 T24 通过才能安排 T25 隔离回切。
