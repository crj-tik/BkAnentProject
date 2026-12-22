# 6.5 站内展示失权与次日交接隔离验收

2026-12-22，首版仅验收现有营销工作台的站内展示。原有权营销部门的具名人员以本人身份，对 [6.3 受理的原件](marketing-publication-application-v2.md)和同一已审版本明确确认展示；申请人不能代确认，其他主体不能凭编号访问。使用原申请下的 `PUT /marketing/publication/v2/applications/{applicationId}/site-display-confirmations/{commandId}` 和 `GET /marketing/publication/v2/applications/{applicationId}/site-display`。同键返回原记录，异键不能重开同一申请；既不授予新角色，也不借用原账户或会话。

| 验收点 | 实际验证 |
| --- | --- |
| 真实展示与直接撤回 | 经真实 Gateway/Auth、Agent、Marketing 和 Listing 创建、审核、受理并展示两笔不同正文。实际作者撤回第一笔的确切正文授权后，该笔读取立即为 `WITHDRAWN`，不再返回内容；另一笔真实展示仍可读取。撤回不等三天、不等待交接，也不依赖 MQ 或外部渠道。原草稿、审核和展示关联留存，原确认键不可重开。 |
| 到期、独立许可和重获权限 | 受控时间测试覆盖授权到期当刻失权、独立许可连续覆盖不误撤，以及撤回先于到期的边界。真实接口重新授予授权后，原展示仍为 `WITHDRAWN`，原确认键重放不恢复。 |
| 真实非空的次日交接 | 在隔离库仅控制该笔 HR 登记所用的业务日期，与已真实发生的撤权按北京时间对账，相差一个自然日；未等待现实时间经过一天。受控故障暂留一笔非空处置待办，但内容始终已隐藏。同案由指定原店经纪人确认、独立审批、四域生效；接手人只在已有同案工作入口查看该笔状态和原截止，不取得展示原文或新处置权限，无关人不能读。撤除故障后原处置完成，原截止等于原失权时点，未重算。 |
| 冷启与工作台 | MySQL、Redis 和七服务冷启后，复核原截止、原展示/审核来源、同版成员和四域回执；原受影响正文仍不可见，无关正文仍可见，物理队列尝试为零。前端独立通过构建和 Chromium 受控工作台验收（实际请求契约、同键重放、图片显示/撤除）；原生跨服务场景验证的是正文展示和撤回，未将该前端测试当作原生图片联验。 |

[受管单栈](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)运行于专用回环环境，使用 MySQL 8.4.11、Redis 与七个应用，`--source-only` 同案分支开启 `BK_HANDOFF_HR_SITE_DISPLAY_NATIVE=1`。282 个受管迁移通过；最终 R7 原生退出码 0，15 项尾部对账实值全部匹配，两次 MySQL（14:10:19Z、14:12:10Z）与 Redis 正常关闭，未触发强制清理。R6 业务断言已全通过，但隔离清理曾因两个 JVM 超过 20 秒而强制结束，退出码 70；这里只把 R7 记为完整通过。Marketing 定向 51 项通过、2 项原有条件跳过；Agent 定向 53 项通过、3 项原有条件跳过，均无失败。默认不开站内展示入口，由默认关闭的配置条件测试验证；未部署目标环境。

- R7 原生启动日志 SHA-256：`b36b9e724479f67cb6cd63b0f765f51f9ec3b2020e3bf44c9a9c04faf3277236`。
- R7 原生结果日志 SHA-256：`53b1d238a43b89be4fc3a84d3b8e74bacc411ffc307bffbaa2bc5eaf3089569c`。
- 关键标记：`HR_V2_SITE_REAL_RENDER_WITHOUT_MQ_AND_IMMEDIATE_EXACT_REVOCATION_OK`、`HR_V2_SITE_REAL_NONEMPTY_SAME_CASE_PENDING_AND_REGRANT_NO_RESTORE_OK`、`HR_V2_SITE_NATIVE_CONTROLLED_BEIJING_NEXT_DAY_AUDIT_AND_PERMISSION_OK`、`HR_V2_SITE_COLD_EXACT_AFFECTED_UNRELATED_AND_ORIGINAL_CUTOFF_OK`、`HR_V2_SITE_NATIVE_COLD_MYSQL_AND_FOUR_DOMAIN_ORIGINAL_HISTORY_OK`、`HR_COMBINED_REAL_SUCCESSOR_NATIVE_COLD_ACTIONS_OK`。

MQ ACK 只代表已入队，不作为展示、外发或下架证据。外部通知与实际下架不在首版；本项不验收交易作废、目标环境切换或部署。
