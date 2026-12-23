# Studio 4.4 候选：保留直达写入口的等价保护

后端基线 `48c819706876ab9bccf3360b0ba510acce248c95`，任务 18/24。这个候选只加隔离验收，不改产品、角色、权限、配置默认、路由或任务勾选；该候选的实际 R1 运行结果如下，不代表部署或对其他任务的验收。

## 直接入口与边界

- **复盘**：真实工作台与对话使用同一 `POST /platform-operations/reviews/{reviewId}/plans` 与 `…/plans/confirm`。复用[已归档的真实浏览器/Gateway 验收](../archive/2026-12-23-implement-store-business-review/evidence/7.3-owner-confirmation.md)：本人明确动作，当前门店和角色，跨店/只读/无门店管理员拒绝；同键只写一次、旧版不确认、保存不产生行动。经营输入是合成 `SIMULATED`；真实 Listing 来源与动态委托仍是单独义务。
- **现行营销 V2**：实际本人经 `APPLY_PUBLICATION` 提交准确已审领域稿；原部门具名人使用同一受签 V2 预览 GET 与明确确认 PUT。复用[已受理发布](../../../docs/acceptance/marketing-publication-application-v2.md)、[实际内部队列](../../../docs/acceptance/marketing-accepted-publication-queue-v2.md)、[推广 R8 暖冷](../archive/2026-12-23-consolidate-marketing-promotion-domain/evidence/7.6-current-authorized-entries.md)和[真实成交作废](../../../docs/acceptance/marketing-completed-trade-void.md)；本次同一原生脚本再次核两主体、确切稿/素材/审批、错来源、失权，原键 ACK/UNKNOWN/NOT_SENT 与实际独占空 Topic 暖冷三条物理消息。队列确认绝不替代审批；ACK 不是展示或外发。
- **历史推广兼容写，仅模拟**：`POST /marketing/campaigns/prepare` 和 `POST /promotions/publish`、canonical `POST /marketing/campaigns/plans/{planId}/confirm` 和 alias `POST /promotions/{planId}/confirm` 共用 `CampaignLifecycleService`。本轮新证据在同一真实合成稿上建立两个明确不同的模拟预览，比较确切冻结字段；两条路径拒绝未审、缺权、假摘要或版号。只批准一笔；另一入口沿同案同键重放。另一个原案通过既有有权审核写入真实否决后，两路都拒绝，保留冻结原件。最后通过实际 Auth 改变合成角色，暖冷确认写都被拒，但原读权仍能准确读此前回执。旧模式既有合规审核资格与 V2 独立审核不是同一项，不把模拟收据当成 V2 受理或外部发送。
- **明确关闭**：旧发布状态直写只做现行签名用户拒绝和源行状态不变的负例，未新增或复活旧权限。此前旧 Agent HTTP、未发出的旧 DTO、旧计划模式各自仅证明原关闭边界。不恢复外部账号/外发/旧 Agent RPC、合同、结算或其他旧服务；不因为测试而开外部 provider。普通房源和销售全域 ACL、部署检查不归该条。

## 单次复验

```bash
BK_LISTING_ORIGIN_LOCAL_TCP=1 BK_STORE_SAVE_BASELINE_PROBE=1 \
BK_PUBLICATION_APPLICATION_V2_NATIVE=1 BK_PUBLICATION_APPLICATION_V2_QUEUE_NATIVE=1 \
BK_MARKETING_PROMOTION_AUTH_NATIVE=1 BK_MARKETING_PROMOTION_TEXT_NATIVE=1 \
BK_STUDIO44_DIRECT_WRITE_NATIVE=1 \
bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only
```

仅复用既有隔离 JDK 17、七服务 JAR、MySQL、Redis、RocketMQ 等实际二进制配置；无新打包或产品权限差异。旧模拟目标只在独立合成库，分发器依旧关闭，不调用真实模型、生产账户或外部渠道。核三个新的 `STUDIO44_NATIVE_*` 接口标记及暖冷 `STUDIO44_NATIVE_MYSQL_ONE_SIMULATED_ORIGINAL_AND_ONE_STALE_NO_ADDITIONAL_ATTEMPT_OK`；MySQL 强校验唯一旧接受键、唯一模拟回执和一份仅 `PREPARED` 原案零写尝试；还需原 V2 Broker、冷启对账与真实退出码 0。若两路线实际授权/审批判定发生实质冲突，先记录真实失败，不改现行规则以求通过。


## R1 实际结果（2026-12-23）

基线 `48c819706876ab9bccf3360b0ba510acce248c95`；按上面的 flags 实际暖冷完整执行，退出码 0。真 Auth、Gateway、Agent、Marketing、Listing、Customer、Memory 七服务，MySQL 8.4.11 的 294 条受管初始化，以及隔离 Redis 和独占的真实 RocketMQ。未访问生产、真实外部渠道或真实账号；复盘复用上列既有真实浏览器及 Gateway 结果，本轮没有伪称重跑复盘浏览器或正式环境。

- **真实兼容直达**：两个 `SIMULATED` 计划冻结的稿件、素材、目标、版及摘要完全一致；缺权限、未审核、错摘要或错计划版被拒。真实撤掉未确认件的原审核批准后，两个确认路由均拒，该原计划仍 `PREPARED`，无尝试或回执；已有批准件只沿原键读回一个模拟收据。通过现有 Auth 撤角色后，两路暖冷写均被拒，原读权回到完全相同的历史收据。废弃发布状态直写以既有角色被拒且原稿状态未改，没有新增旧权限。
- **真实物理对账**：MySQL 暖冷均一笔确切模拟原键、原收据和模拟尝试、一个仍未派发的原 outbox 项，另一个失权模拟计划零新增；没有外部 ID 或真实外发。现行 V2 同轮仍核具名部门、原稿冻结证据、失权与平台无关、确证 `NOT_SENT` 未入 Broker，丢 ACK 留原 `OUTCOME_UNKNOWN` 不重复。三条真实 Broker 物理消息的原键、位点和摘要冷前后一致，ACK 只代表内部入队。
- **结果标记**：`STUDIO44_NATIVE_TWO_DIRECT_ENTRIES_EXACT_FREEZE_ORIGINAL_KEY_AND_REAL_REVIEW_WITHDRAWAL_OK`、`STUDIO44_NATIVE_WARM_BOTH_DIRECT_WRITES_REVOKED_ORIGINAL_RECEIPT_RETAINED_OK`、`STUDIO44_NATIVE_COLD_BOTH_DIRECT_WRITES_REVOKED_ORIGINAL_RECEIPT_AND_STALE_PLAN_UNCHANGED_OK`、`STUDIO44_NATIVE_MYSQL_ONE_SIMULATED_ORIGINAL_AND_ONE_STALE_NO_ADDITIONAL_ATTEMPT_OK`（暖、冷各一次）、`PUBLICATION_V2_QUEUE_NATIVE_COLD_MYSQL_EXACT_AND_BROKER_NO_DUPLICATE_OK`。MySQL、Redis 暖冷均记录正常停止。
- **脱敏凭证**：执行日志 SHA-256 `42ee09ef3f671517a3d9452e0d8a98adfea153e842b1e08542ceb59c5cfd6195`；结果 SHA-256 `238066ed0874bf845efa0955d8af3ce36512f1b29b2b7b30fe96b5bec4ec3fd0`；迁移日志 SHA-256 `f69087d498ef4ad48bd9bb32ec4b3df9c65555d37e24235236ac697eb13b9a0d`。

该结果只关闭当前受控业务的保留直达写保护；不关闭 4.1 的动作参数与审批回调合同，也不关闭访谈、文件、专业筛选/能力目录或目标环境部署门禁。
