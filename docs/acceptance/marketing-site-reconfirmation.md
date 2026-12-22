# 4.6 统一失权与重新确认恢复：首版站内隔离验收

2026-12-22，在真实签名 Gateway/Auth 的既有营销入口验收。继续使用 [4.5 实际使用反查](marketing-actual-use-rights-loss.md)及 [6.5 站内撤回](marketing-site-display-rights.md)的证据与角色；不新增账号、角色或用户界面。首版只验站内展示，MQ ACK 只证明已入队。

| 验收点 | 实际验证 |
| --- | --- |
| 到期、主动撤回同一规则 | 原店实际审核的同一份双图稿经具名有权部门真实确认，在站内可读取两张 V2 PNG。原许可撤回但另有独立有效许可的图片仍显示，另图到期立即隐藏；相同独立许可也真实撤回时，仅受影响的第二张图片也立即不可读，正常正文仍在。原失权起点和处置截止一致，不等待三天。 |
| 重获权限不能用旧确认恢复 | 真实作者重新授予两份许可。旧确认键重放仍返回已失权的原展示，同旧申请新键仍被拒。原经纪人用旧审批发起的另一次申请能够正常受理，但即使原具名有权部门确认，也不能据此重新展示；该申请仍无展示，原两张 PNG 仍不可读。 |
| 本人新确认、新申请和明确展示 | 去除验证用许可后，原经纪人再次申请确实整单回可编辑稿。实际重新获权后，由原经纪人在同一稿件新修订完成本人确认、提交新申请。新申请仍未展示；原经纪人和另一部门不能代替有权部门确认。原具名部门显式确认后，产生不同展示编号，真实读取两张审核后的 V2 PNG；原展示保留且不可读原图。 |
| 原截止、历史与冷启 | MySQL 对账两个真实展示、两条原处置、不同的新旧本人审批、旧审批申请无展示或新增 MQ 尝试、新展示没有生成 MQ 尝试。原有效入队的消息键及回执不变；冷启后新展示和 PNG 可访问、原展示仍隐藏，原失权、截止和原回执逐项一致，Broker 三条原物理记录冷启核对一致、无重复。 |

[受管单栈](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)通过 BK_PUBLICATION_APPLICATION_V2_SITE_RESTORE_NATIVE=1 沿用 4.5 的原生签名链，真实七服务、MySQL 8.4.11、Redis 和专用回环 RocketMQ 5.3.1 空主题。定向 Maven 15 项通过、无跳过；282 个受管迁移通过，原生 R1 退出码 0，MySQL 和 Redis 正常关闭。

- R1 原生启动日志 SHA-256：161146b4d65f906e07f5ed2329514172a04fa52fee8959557495fbb39b75dad8。
- R1 原生结果日志 SHA-256：f83dae41af7a0c707a6749e1908b19bef694b1c221532d14c911b0f570721229。
- 本次新增标记：PUBLICATION_V2_SITE_RESTORE_NATIVE_REAL_REGRANT_OLD_RECEIPT_AND_OLD_REVIEW_DENIED_OK、PUBLICATION_V2_SITE_RESTORE_NATIVE_REAL_NEW_SELF_CONFIRM_AND_DEPARTMENT_DISPLAY_OK、PUBLICATION_V2_SITE_RESTORE_NATIVE_PHYSICAL_NEW_APPROVAL_OLD_LOSS_AND_ZERO_NEW_MQ_OK、PUBLICATION_V2_SITE_RESTORE_NATIVE_COLD_REAL_NEW_PNG_OLD_DISPLAY_STILL_HIDDEN_OK、PUBLICATION_V2_SITE_RESTORE_NATIVE_COLD_MYSQL_ORIGINAL_DEADLINES_AND_RECEIPT_OK。

首版外部渠道后置，未调用或验收真实外部通知和下架。若以后启用真实外部渠道，成功通知只完成通知处置，不等或推断外部下架。站内入口仍默认关闭，未部署目标环境。
