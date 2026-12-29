# 替代归档：门店经营卡点复盘

**这是替代归档，不是原计划全部交付。** 原任务表保持 **35/37**；7.3、7.4 保持未勾。独立 `business-review-service` 已由平台经营域接替。本文不部署、不申请新权限，也不将历史 delta 同步到主规范。旧提案、设计及规范保留原貌，仅供追溯，不能用来恢复旧路由、旧库、旧配置或交易 Agent 身份。

现行规范以[平台经营域](../../../specs/platform-operations/spec.md)、[当前 OpenAPI](../../../../docs/contracts/platform-operations-v1.openapi.yaml)和[平台经营域合并清册](../2026-11-09-consolidate-platform-operations/implementation-inventory.md)为准。隔离证据只证明本文列出的路径，不代表实际目标已经部署。

## 已承接及保留的业务边界

| 原义务 | 现行事实、证据和未验证边界 |
| --- | --- |
| 0–6、7.1：领域状态、统一配置和分析兼容 | 现行 `platform-operations-service` 的 `/platform-operations/reviews` 承接事项、诊断、计划、行动、回执和观察；经营分析与知识使用平台经营各自的路径和权限，旧 `/business-review/**`、`/business/**` 和独立身份、数据库、Nacos/Compose 登记仅是历史，不重新同步。原隔离工作和配置验收保持历史记录，不代表目标环境转换。 |
| 1.1–1.4、2.2–2.4、3.2–3.4：事实来源及复查 | 现实事实、假设、缺口、动作反馈和业务结果不互相替代。保留来源 ID、版本、事件/观察时间、门店、数据集和数据模式；缺失或不可核为 `UNKNOWN`，人工反馈不是上游回执，不能以任务完成或模拟指标宣称真实成交、增长、业绩或生产经验。来源变更/撤回不能批准旧计划或继续展示失效正文，原可核执行记录按权限保留。现行已发布知识不等同逐字稿、交易或房源事实。 |
| 7.2：保留经营分析 | [现行经营分析兼容证据](evidence/7.2-retained-analytics-compatibility.md)记录八个签名 REST 入口、六个本进程分析回调、月度 KPI MCP bean 和复盘前后原事实一致。合成数据、进程内工具不能证明动态远端工具、全部消费者或生产历史已切换。 |
| 7.3：首版本人确认与动态委托分开 | [首版本人确认](evidence/7.3-owner-confirmation.md)已通过真实 Gateway/Auth/Agent/Platform/MySQL 和 Chromium 隔离验证：本人工作台和对话用同一计划与版本，明确点击，门店/精确权限独立检查，保存不生成行动，同键仅回原回执。它不是动态目录、模型触发或代用户批准。动态准备/确认、拒绝/撤权/跨店、时序和回执验证由[独立受限委托任务](../2026-12-29-implement-store-review-scoped-delegation/tasks.md)承接（此替代归档当时 0/4；2026-12-29 已隔离开发验收 4/4，保留目标上线门禁），保持未启用，不能恢复旧服务或借用交易 Agent 权限。 |
| 7.4：正式身份、权限和 Memory | 现行模板使用 `agent.workflow.invoke.platform-operations.review`、六项现有 `business.review.*.store`、可信当前 STORE，以及 `platform-operations-service / review / platform-operations-review` 的 Memory 身份边界。仅有模板、合成角色或本人确认不证明动态授权与真实目标注册。正式启用前要核实际精确操作与已授权角色/当前 STORE、身份/公钥/受众、Memory 域和失效关闭（含错域、撤权、Memory 不可用）；不能跳过 Memory 预检，不能读取旧交易私域，不把 Memory 归档当经营事实。 |
| 真实 Listing 与经营明细 | 现行切换到 HTTP 的隔离联验中，Listing 实际拒绝、Platform 返回 `SOURCE_ACCESS_DENIED`，无模拟回退、无新增事项。按 2026-12-23 的用户决定，正向真实读取归[独立的 Listing 来源授权规划](../../plan-store-review-listing-source-authorization/tasks.md)（0/4），不启动实现、不勾 7.4，也不并入只处理对话→复盘的 0/4 任务。正式方案要绑定可信同公司原门店、用途/事实类型、明确期间及精确版本/摘要、对端/调用人与可撤权的最小操作；必须区分真空、拒绝、过期/撤回和不可用，验两个门店及窗口内外、查询与复查、实际正向数据以及无意外写入。不得复用审核员的明细权限、扩店、回填历史或把样例/知识当实际来源。 |
| 交易事实与目标上线门禁 | 实看/跟进/议价、签约/过户/作废、历史归店及实收等经营口径按[销售复盘来源矩阵](../2026-12-29-align-sales-followup-and-business-review/pilot-source-acceptance.md)和所属后续任务确认；有领域 API 不等于已被复盘消费、缺来源不等于零。目标上线须另查实际路由、两端签名/权限、Memory、受管迁移和兼容消费者、旧部署历史与切换/回退，先备份核对，再按授权实施；本次未读取或修改正式配置、生产数据或真实企业历史。 |

[KI-273（真实房源来源）](../../../../docs/known-issues.md#ki-273-openp1-门店复盘的房源取数缺少授权接入与样本范围绑定)仍开放；Studio 相关 KI-114、KI-128、KI-166 亦不因归档而关闭。
