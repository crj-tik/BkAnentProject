# T23 本地验收证据核对与放行判定

2026-12-24 · [任务与综合验收总表](../openspec/changes/upgrade-isolated-rag-retrieval/tasks.md#final-acceptance) · [D7](../openspec/changes/upgrade-isolated-rag-retrieval/design.md#data-standard) · [冻结决议](../openspec/changes/upgrade-isolated-rag-retrieval/baseline.md#冻结决议)

**当前判定为 `BLOCKED`。** T20、T22 本地记录属于同一候选，复核通过。T21 未开封，缺少独立效果报告、T05-DEV 通过记录、T05-LIVE 真实基线和物理预算、正式 T13/T18/T19、T20/T22 真实环境结果及隔离回执。T24 和放量都保持关闭。未消耗正式复验机会。

## 本轮采集

| 项目 | 本地证据 |
| --- | --- |
| 单号及轮次 | `local-20261224-065909-145848`，第 1 轮。时间为 UTC |
| 原版 A | `b2b838bb7adfc2950cf6f6fca618a9c596b05bc8` |
| 被测源码与目标 | `codex/upgrade-isolated-rag-retrieval` 的 `4899a4308b9d78efb7a67d7f8283fca146f88f79`，本机 `origin/dev-fix` 跟踪引用 `3066de68145519f64d2328ad40dc482306338a4a` |
| 编译产物 | T20、T22 的 RAG 和 common 编译目录联合 SHA-256 均为 `ae59151003e9316abaceac81206241ff867c2476ddc64f28e64b37e006c2f9b4` |
| 配置 | 模板与 RAG 资源指纹 `340b631e123d3563ef4f186a310ce776d68f8e6e0c3c9fce453800b8930177bf` |
| 开发组 | 两份回执均为 `56160bc5ce5edfed6eca5cd975408d8c3288302a089dd03b056287f8dba4d277` |
| T20 | 06:59:09 至 07:00:10。冻结旧客户端和当前服务隔离加载。两种授权各通过 12 种组合、4 类召回前拒绝、6 个补检路径请求、6 类异常及对应撤回检查。旧包摘要、默认路径和模块测试数在 T20.json |
| T22 | 07:00:11 至 07:02:10。系统调度，三轮交替、两种授权、每份固定负载连续十遍。六份明细重算与保存结果一致 |
| 采集清单 | SHA-256 为 `8f3e96b54f7e8f9beacdbe3c55eeefafd5cc69858a58f3866690ec0781392698`，诊断目录为本机 `runtime-logs/diagnostics/2026-12-24/rag-t23/local-20261224-065909-145848/` |

被测提交是采集时的 HEAD。工具只记录本地跟踪引用，不联网刷新主线，不核准合并。编译目录指纹不能替代部署镜像或实际 JAR 回执，配置模板也不能证明 Nacos 实际生效值。两个阶段串行执行，未对其他任务的真实环境作出无争用结论。

| 空间 | 每版请求数 | 原版 P95 / P99（毫秒） | 增强 P95 / P99（毫秒） | 相对原版 | 原上限 |
| --- | ---: | --- | --- | --- | --- |
| 私有记忆 | 6,000 | 0.4361 / 0.5670 | 0.4145 / 0.5332 | 0.950 / 0.940 | 1.05 |
| 房源 | 54,000 | 0.5248 / 0.6897 | 0.5251 / 0.6657 | 1.001 / 0.965 | 1.10 |

两版记忆全部成功。两版房源各有 60 次预设超时、60 次依赖不可用、60 次重排协议错误。统计保留全部失败及慢请求。模型、搜索后端、许可和领域服务仍按各自联调范围模拟。未外发、未读取封存题或答案、未修改召回或重排。

## 采集与只读复核

在仓库根目录使用 JDK 17、Python 3.12+、Maven 离线缓存和包含原版提交及 `origin/dev-fix` 的 Git 工作树。仅复核已有证据时跳过采集。

```powershell
python -I -B rag-service/src/test/resources/t23/collect.py
```

[采集器](../rag-service/src/test/resources/t23/collect.py)复用 T19 的 `--t20` 与 T22 的 `--extended`，按单号新建 `rag-service/target/t23/` 子目录。标准输出单独记录证据目录和清单摘要。采集完成仅表示已保存回执，判定以复核器退出码和 JSON 为准。每次采集新建本地单，不与正式单号互换。

```powershell
$packet = 'runtime-logs/diagnostics/2026-12-24/rag-t23/local-20261224-065909-145848'
python -I -B rag-service/src/test/resources/t23/run.py review $packet --sha256 8f3e96b54f7e8f9beacdbe3c55eeefafd5cc69858a58f3866690ec0781392698
```

本例预期退出码 2。新证据使用对应的目录和采集端独立保存的摘要。摘要用于发现文件变化，不证明提供方的身份。[复核器](../rag-service/src/test/resources/t23/run.py)按固定文件名检查清单、回执、顺序、版本及编译产物。T22 在临时副本中调用原统计器，从六份明细按纳秒重算，核对故障、调用、窗口和分空间结果。原件只读。仅有摘要报告、伪造 T21、文件缺失或指纹漂移会阻塞。完整回执显示联调失败时返回 `LOCAL_FAILED`，退出码 3。

## 使用合成回执演练

[样例生成器](../rag-service/src/test/resources/t23/example.py)仅构造匿名计数，示意指纹和时间均为虚构。以下命令将样例写入测试输出目录，可用 `blocked`、`correct`、`retry`、`stop` 替换 `pass`。使用 UTF-8 的 PowerShell 7。

```powershell
New-Item -ItemType Directory -Force rag-service/target/t23 | Out-Null
python -I -B rag-service/src/test/resources/t23/example.py pass > rag-service/target/t23/example.json
python -I -B rag-service/src/test/resources/t23/run.py rehearse rag-service/target/t23/example.json
python -I -B rag-service/src/test/resources/t23/test_run.py
```

| 样例 | 唯一判定 | 退出码 | 依据 |
| --- | --- | ---: | --- |
| pass | WOULD_ALLOW_T24 | 0 | 三组同版，全部指标达标 |
| blocked | BLOCKED | 2 | 缺 T21 |
| correct | CORRECT_ONCE | 3 | 一个授权模式的记忆 P99 超出 1 纳秒 |
| retry | WOULD_ALLOW_T24 | 0 | 首验允许修正，关联新单，独立备用组三份回执齐全且通过 |
| stop | STOP | 4 | 备用组样本不足 |

[判定器](../rag-service/src/test/resources/t23/gate.py)接收含首验和可选复验的数组。每项由 `request` 与 `reports` 组成，字段以样例为准。它不持有正式单据或审批权限。退出码 0 也仅表示演练通过。所有输出均有 `formalT23Passed=false`、`t24Allowed=false`、`rolloutAllowed=false` 和 `formalRetriesConsumed=0`。部署流程不能消费演练退出码。

- **同一候选**　逐份核对任务、单号、轮次、请求和实际身份。身份含原版、源与目标、制品、客户端、配置、词典、模型、评分、水位、数据、两种授权和预算摘要。预算单独按固定键排序的紧凑 JSON 复算。相同资源需分时、初态相同、原任务前后状态相同且已恢复。争用、缺证或未完成的首验不得给出通过结论。
- **T20**　两种授权分别核对关闭等价、旧客户端、模式、失败降级、签名、撤权、私有许可、领域变化及硬违例。任何未运行、跳过、断言失败或运行错误均不能通过。
- **T21**　演练使用 A–F 对照摘要、六组各 20 题及两类目标的匿名问题族计数。可答失败不得从分母剔除。完整命中@5 合并至少提高 5 个百分点，两类各自不降。按族排序后固定种子 53901，成对有放回抽样 10,000 次，95% 双侧百分位区间取第 250 和 9,750 项，下界须严格大于 0。可比组 Recall@5 和 NDCG@5 最多各降 0.01。基线已无法提高 5 个百分点时停止另审。演练只验证匿名数据和报告字段，不能验证评测方实际标签或取代独立评分。
- **T22**　演练采用三轮各 1,000 次的标准组，检查分空间 P95/P99、错误、拒绝、超时、阶段依据、物理用量和故障恢复。实际本地长测另由原运行器复算，不能替代 T05-LIVE 预算。
- **复验**　先重算首验。仅范围内失败允许一次修正。新单引用父单，三份回执必须匹配新候选，备用组不能混用首验结果。复验仍不达标、缺证或超过次数均停止。正式机会跨 T20 至 T26 共用，仍由正式登记记录控制。
