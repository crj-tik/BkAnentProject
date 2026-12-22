# 3.1 结构化草稿、明确送审与正式接手：完整隔离验收

2026-12-23，使用真实 Gateway/Auth、Memory、Agent、Marketing、Listing、Customer 的原生服务与隔离合成数据；MySQL 8.4.11、Redis、七个应用服务，284 项受管迁移。R2 实际退出 0，MySQL 暖冷两次正常停机、Redis 正常停机。未部署、无外部投递或发帖，未验生产模型推理。

| 原验收点 | 实际证据 |
| --- | --- |
| 结构化来源与同一 Campaign 草稿 | 合格接手人的本人会话由真实入口创建。用合成营销产物代替模型推理，经真实 Memory 认证写入技术产物；隔离检查点只关联该产物，不植营销业务稿或交接证据。实际 Gateway 先读本人原产物，再用原 `SAVE` 确认确切任务/产物/版本。外人和错版本均拒；只采本人确认的产物正文，房源用 Listing 权威快照，不采模型声称的房号或已发布状态。SAVE 后无素材、无待审；MySQL 冷启，同源同请求回本人原稿，物理同源、同正文、同快照、同回执且仅一笔。 |
| 明确选择、首送冻结与发起人待审 | 同一轮正式链原经办真实保存 v1，明确选择正本的确切图版及摘要。保存或选材都没有待审；实际 `SUBMIT_WITH_IMAGES` 首次送审，冻结新 v2，正文/挂牌快照与原稿一致，原图库图版、实际带标 PNG 和清单固定，原本人待办只有一个，原号重放不另开待审。单项物理 SQL 同时核对原选人、原事务、稿版、源摘要、实际冻结 PNG 和原截止；既有 v1 待审及已审同店证明回归不变。 |
| 正式同案与实际现负责人 | 原 v2 待审和另一原 v1 已审在同一份正式清单。故障时无提前生效，同一批准键重放后四域皆有效。现负责人本人经真实隔离 Gateway 的正式办结案读到原档同一待审项、冻结版与原截止，暖冷一致；原流程、旧挑战和图片不转交，旁人无权，现负责人不能调用原审核，原办理历史仍按权限保留。另验现负责人按已有权限以自己的会话续作。 |
| 不伪证与原运行边界 | R1 实际图文首送、冻结 PNG 和零发送已过，但盘点发现实际选择表的行没有与原待审关联而拒绝办结。R2 只在真实原首次送审的 v1 物理选择与 v2 的有序冻结清单全数一致时纳入原待审证据；错人、额外、遗漏、错版或摘要、顺序变化及未覆盖衍生选用不假认；无新权限、无发布、无旧会话或审核权限继承。 |
| 工作台 | 前端提交 `4d9d5c6c8e59c09e66c2632a4fe23a82d78fe84f` 已回读，精确树 `63278bf65a5d126d1b640379a6bd16ec50ffeb70` 的七文件通过生产构建和四个受控 Chromium 测试。本人操作真实结构化保存契约；现负责人只在原工作台输入或取得已知正式案号/版本，从既有案内只读原待审摘要。不枚举案件，不露正文、图、旧会话、旧审批链接或办理按钮。受控浏览器不是连接真实 Gateway 的网页实跑，服务端相同协议由 R2 原生验证。 |

离线回归合计 142 项通过、2 项原有条件跳过：Common 新旧各 1，Agent 签名 HTTP 14，Marketing 54，Listing 72。2920 仅允许持久原审证据行的 v1 或确切首送 v2 OPEN，原 FK 与原行不变。没有把任意改稿或缺证旧业务认作已交接。

[原生复验入口](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)：在既有正式原 STORE 审核单栈 `--source-only` 下附加 `BK_HANDOFF_HR_STORE_FIRST_IMAGE_REVIEW_NATIVE=1`。目标环境复验归 5.2，不用另外开启外部渠道。

- 原图文：`STUDIO_V2_FIRST_IMAGE_NATIVE_SELECTION_EXPLICIT_REVIEW_AND_EXACT_FROZEN_PNG_OK`、`STUDIO_V2_FIRST_IMAGE_NATIVE_PHYSICAL_EXACT_REVIEW_PNG_ZERO_DELIVERY_OK`、`STUDIO_V2_FIRST_IMAGE_NATIVE_EXACT_CURRENT_RECIPIENT_RESUME_NO_OLD_SESSION_OK`、`STUDIO_V2_FIRST_IMAGE_NATIVE_EXACT_CURRENT_RECIPIENT_COLD_NO_OLD_SESSION_OK`、`STUDIO_V2_FIRST_IMAGE_NATIVE_COLD_PHYSICAL_ORIGINAL_VERSION_HASH_DEADLINE_OK`。
- 本人产物：`STUDIO_V2_GENERATED_NATIVE_REAL_OWN_ARTIFACT_GATEWAY_SAVE_NO_TASK_OK`、`STUDIO_V2_GENERATED_NATIVE_COLD_SAME_BODY_SOURCE_AND_SAVE_RECEIPT_OK`、`STUDIO_V2_GENERATED_NATIVE_COLD_PHYSICAL_ONE_SAVE_NO_REVIEW_OK`；旧正式交接末标记 `HR_COMBINED_REAL_SUCCESSOR_NATIVE_COLD_ACTIONS_OK` 同时通过。
- result.log SHA-256：`28c22f2eeafd6242e83b21236f641f39335b8ab0b95617665152aef8b5b0c0b8`。
- launcher.log SHA-256：`ec55d826da55edddd2b855a7afcc3a056be1d6c0b786f4f244286dc08f520a2a`。
