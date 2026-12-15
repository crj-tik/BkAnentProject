# 6.8 北京发生月及反馈留痕隔离验收

后端 `0f775ceca3dc834cda24087881e1f48b95505de4` 构建 Gateway、Auth、Customer、Listing；原生 MySQL 8.4.11 执行 253 个受管迁移。终态退出码 0，未部署。

- 先用真实独立专项审核产生批准回执，再仅在合成库固定该独立历史夹具的批准时刻。Customer 走真实签名 RPC 向 Listing 核对原批准。在北京时间上月最后一毫秒登记同批准日实看，持久分类 `SIGNING_APPROVAL_DAY`、业务计数资格为真；次月零点须说明原因，登记为 `AFTER_SIGNING_APPROVAL_DAY_ANOMALY`、资格为假。同一隔离案件的两条原事实未产生预约。
- 晚录和反馈确认都在次月，前一条实看仍归上月；后一条异常不因确认变可计数。原反馈与确认历史显示相同的源实看分类；他人拒读；原键返回原回执、改正文拒绝。
- MySQL 和四服务完整重启后重新读回两条实看、两个独立反馈确认和原历史，记录时间、发生时间、分类、异常原因及确认版本/回执不变。标记：`VIEWING_BEIJING_MONTH_NATIVE_SIGNED_APPROVAL_DAY_COUNTS_NEXT_DAY_EXCLUDED_FEEDBACK_STAYS_OK`、`VIEWING_BEIJING_MONTH_COLD_ORIGINAL_FACTS_AND_FEEDBACK_OK`。

复跑：准备同源码四个可执行包与隔离回环 MySQL 8.4.11，沿用仓库受管 runner 的 MySQL/依赖路径环境，运行 `BK_LISTING_REGISTRATION_DAY_STORE_PROBE=1 BK_VIEWING_MONTH_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only`。这个入口复用隔离四服务启动器、关闭无关的挂牌门店专项，只配置本次 Customer → Listing 的既有签名信任。不得用交付或生产库。

本次是原事实读取及级别资格的验证，不是月结统计或封存验收。它同时复现了已知缺口：旧月事实仍能走普通登记，当前 `businessCountEligible` 表示 Listing 时间分类，不是历史月审核或封存状态。不能把该字段直接作为旧月计入依据。补齐需要可信原门店/原经办和版本、同原店经理的专项审核、待审不计及通过后原期一次封存/刷新；旧史不补造。上述缺口在 KI-403 中仍开放。既有站内取消通知独立真验 `9e4d2ff`，不是此用例同一个签约事实，真实页面的反馈月分离另见前端 `3897445`；未声明 6.8 完整闭环。
