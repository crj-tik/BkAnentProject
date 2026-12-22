# 6.4 已受理发布申请的站内投递隔离验收

2026-12-22，独立候选首版功能验收通过。从 [6.3 已受理原件](marketing-publication-application-v2.md)进入 `PUT /marketing/publication/v2/applications/{applicationId}/queue-confirmations/{commandId}`。原授权部门的具名有权人员以本人身份确认站内入队；不借作者的会话或权限，不授予该部门普通挂牌查看权，也不需要外部平台账号。确认渠道仍严格绑定原申请，**真实 Broker ACK 只表示已入队，不表示已展示或已外发**。

| 验收点 | 实际验证 |
| --- | --- |
| 独立资格与原件 | 经真实 Gateway/Auth 验具名原部门、当前有效权限和明确内部目标；作者、另一位经纪人及挂牌审核员不能代执行。按原申请复核确切已审稿版、双图顺序、实际带标冻结字节和挂牌源；Listing 只返回绑定原申请、原签名和源版本的匹配判断。原挂牌人真改价换版后，未投递的旧申请被拒绝，没有新领取或 Broker 消息。 |
| 原许可失效与原回执并存 | 两项真实许可在同一双图稿受理后分别撤回、自然到期。原部门并发确认同一原键仍只入队一次；原受理证据、原审稿都不改。晚到的真实 ACK 对应同一尝试，同时关联实际撤回和到期两条证据。以同一稿新申请仍因两项失权整单回可编辑稿；新稿、主体或渠道不借旧受理。 |
| 重放、未发与未知 | 同命令读原回执，异键不能重开。只有确证尚未进入运输的 `NOT_SENT`，才允许原申请人走真实完整核权取得新受理，再由原部门绑定原键发起新一次。真实 Broker 已收但应用 ACK 落库被受控故障中断时，接口保留原键为 UNKNOWN，重复不发、不能当成功。 |
| 物理暖冷对账 | MySQL 四次尝试：两次有确切 ACK、一次确切未发、一次原键 UNKNOWN；Broker 实际只有三条，用真实只读物理位置核对原受理、原审核、稿版、图序、队列、原键、回执与字节摘要，未发原键没有消息。七服务、MySQL、Redis 冷启后原回执、已受理证据、授权失效关联和三条 Broker 物理记录逐项一致，没有重复入队或旧计划、投递记录副作用。 |

[受管单栈](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)仅在回环运行真实 Gateway、Auth、Agent、Marketing、Listing、Customer、Memory，使用 MySQL 8.4.11、Redis 与 RocketMQ 5.3.1 独占空测试主题。开启 `BK_PUBLICATION_APPLICATION_V2_NATIVE=1` 与 `BK_PUBLICATION_APPLICATION_V2_QUEUE_NATIVE=1`，仅运行 6.4 的接受后投递分支。281 个受管迁移通过，默认关闭时请求拒绝、账本零写且 Broker 仍空；最终原生退出码 0，两次 MySQL 正常关闭。定向 Maven 构建 125 项通过，5 项原有条件测试跳过，无失败。

- 已验证独立业务树：`caf354ff44328f9a82dadb2ff9b978d05b155725`。
- 原生启动日志 SHA-256：`e908faa184f9a8770c0b71b01d8fe3a88c0aa02206eb3b74f4542713942ded73`。
- 原生结果日志 SHA-256：`40c3270c6d10e48998ca033b0881813bf83d97fc649a5e655111f6ac72a6f57f`。
- 关键标记：`PUBLICATION_V2_QUEUE_NATIVE_ACCEPTED_AFTER_REAL_LOSS_FRESH_SCOPE_AND_LISTING_DRIFT_OK`、`PUBLICATION_V2_QUEUE_NATIVE_FRESH_AUTHORIZATION_REQUIRED_FOR_REAL_NOT_SENT_RETRY_OK`、`PUBLICATION_V2_QUEUE_NATIVE_PHYSICAL_LATE_ACK_AND_TRUE_ORIGINAL_LOSS_CORRELATION_OK`、`PUBLICATION_V2_QUEUE_NATIVE_COLD_MYSQL_EXACT_AND_BROKER_NO_DUPLICATE_OK`。

新投递默认关闭；本项独立候选未推送、未部署，不代表目标环境已切换。失权证据仅关联原站内尝试及原 ACK，不假造展示，6.5 的真实非空站内展示撤回与次日交接联验仍独立未验。外部平台操作不在首版验收范围。
