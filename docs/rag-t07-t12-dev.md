# T07～T12 开发验收记录

2026-12-28 复核通过。前置为[千问第三次 T05-DEV 实测](rag-t05-dev-r01-qwen03.md)的房源 2560 维 Base64 条件。仅使用开发组。未调用外部模型，未访问封存组，未切换默认模型、索引或线上开关。召回与重排效果优化留待自部署模型后进行。

## 逐项结论

| 工作包 | 验收证据 | 结论 |
|---|---|---|
| T07 查询规范化 | `RagListingQueryTest`、`RagListingExactFieldTest` | 全半角与空白等长处理，原词可按区间追踪。保留地名、同音词、否定、数值、日期、比较符和单位。已有字段的精确匹配实验通过 |
| T08 查询理解 | `RagListingQueryTest`、`RagListingFlowTest` | 单查、多条件、同一对象、独立目标、超范围分别判定。偏好与必需标记有原文范围。歧义、历史、跨域、否定和四因素整题退出。两个授权各 20 题同一对象、20 题独立目标实际拆分，其余各 80 题走原路径 |
| T09 批读 | `RagIndexLifecycleTest`、`RagHitVisibilityTest`、`RagListingFactorsTest` | H2 执行统计覆盖 0、1、99、100、101、199、200、201 个唯一键，每键两个命中。每空间每次复核严格等于唯一键数除以 100 向上取整。新旧版本、哈希、半应用、删除、缺行、错批、重复返回、不可用均验证拒绝或剔除 |
| T10 共享预算 | `RagListingBudgetTest`、`RagListingDispatcherTest`、`RagFixedListingFlowTest`、`RagLocalLoadTest` | 可控时间覆盖解析后重验、排队、超时、一次瞬时重试、取消后迟到、文本耗尽与拒绝补检。在途任务实退才归还名额。限额及消耗仅输出受控字段 |
| T11 策略选择 | `RagDevDefaultPathIT`、`RagListingFlowTest`、`RagRetrievalServiceTest`、`RagMemoryReplayTest` | 公共校验后选路径。默认关闭、错误版本与未入选请求逐题等价。私有记忆先按身份许可再重排。日志检查排除原文、凭据、身份、文档标识和异常正文 |
| T12 证据归属 | `RagListingEvidenceTest`、`RagListingGapTest` | D6 中 A 与 B 最佳覆盖 2/3，C 旧版在判断前排除，D 单独覆盖 3/3。D 排第六时前五仍只有 2/3。独立目标按留存对象复算。支持、反驳、冲突、未知、仅描述分别记录，计划和历史状态不计当前支持 |

## 关闭态对照

四份 `traces.json`、执行映射和条件文件均先核对 SHA-256，测试入口显式要求归档路径。使用开发组真实文档版本与哈希、原版两路实际名次和原分。调用方重新签名并经 RPC 编解码，用 H2 重新逐条校验账本，由当前服务执行融合、根据已记录的重排原分排序、截断以及公开字段投影。逐题核对完整融合池与证据、重排全池与证据、返回顺序、原分、阶段数量、路别及调用和单查次数。实时时长不参与相等判断。空池不发重排。

| 原始记录 | 缺省配置 | 批读开启且调度版本拼错 | 试点开启但未入选 |
|---|---:|---:|---:|
| 旧授权第一轮 | 120 | 120 | 80 |
| 旧授权第二轮 | 120 | 120 | 80 |
| 版本化第一轮 | 120 | 120 | 80 |
| 版本化第二轮 | 120 | 120 | 80 |
| 合计 | 480 | 480 | 320 |

1,280 次离线对照全部一致。未入选列预先按开发组类别排除同一对象、独立目标两组。两种授权的 12 种检索模式与失败策略组合另由签名联调用例检查。单独批读实验中，每种授权 120 题的 H2 查询从 1,114 次降至 110 次，原句固定调度同为 110 次。该数字来自本地合成投影实验。真实业务调用与物理成本仍待 T05-LIVE。

## 约束与复跑

- 词典 `listing-zh-v1` 仅在房源支持的模式内使用。先识别专名和原文区间，首轮、补检分别从原词生成一个受控表达，禁止递归展开。地名缺地域依据时不做别名转换。
- 精确匹配仅核对本地 ES 映射、查询构造与 80 套可见投影的 `metadata.title`、`metadata.address` 完整值、前缀及追加词。没有向 ES 发包或改变生产查询，`content` 仍为原匹配字段。
- 多因素首轮及补检共用原始时限。T05-DEV 的 RPC 耗时扣除较慢的召回路、账本、融合和重排后，两种授权 P95 分别约 4.096 和 3.813 毫秒。开发阶段先预留 5 毫秒及完整重排窗口。此估算不覆盖极端尾延迟，正式网络和序列化预算待 LIVE 冻结。
- 只验证现有适配器边界。此处没有新模型质量结论、T13 正式对比或线上放行。T14、T15、T16 可分别进入独立验收，T05 仍需 LIVE 通过。

在仓库根目录执行，须有本机千问第三次实测归档及本地 Maven 依赖。缺失归档、任一摘要不符或轨迹不完整时复核失败。普通单元测试不会自动运行需要归档的 IT。

```powershell
$archive = (Resolve-Path -LiteralPath 'runtime-logs/diagnostics/2026-12-27/qwen-t05-03').Path
python -I -B scripts/verification/r01-t05-audit.py "$archive/reports" legacy
python -I -B scripts/verification/r01-t05-audit.py "$archive/reports" versioned
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl rag-service -am -o -B -ntp "-Drag.t05.archive=$archive" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtest=*Test,RagDevDefaultPathIT" test
openspec validate upgrade-isolated-rag-retrieval --strict --no-interactive
```

本机两次复核均通过。每次 common 214 项、rag-service 751 项，失败、错误、跳过均为 0。范围仅含这两个模块和指定的开发归档回归。

| 本机日志 | SHA-256 |
|---|---|
| `runtime-logs/sessions/2026-12-27/dev-t07-12/verified.log` | `510ab19ff5d33f50c88a4f1efecf91500ab7b6c3d4a596817f5a2072601c60f0` |
| `runtime-logs/sessions/2026-12-28/dev-t07-12/verified.log` | `bc9befd355fc958f17d570c7e58376ce80ccebcce2377df4c777b90827f87b08` |
