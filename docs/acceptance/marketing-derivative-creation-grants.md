# 3.8 站内衍生创作许可：完整隔离验收

2026-12-22，补验正式交接后**已发布衍生成品作为直接源**的现管理人权限；复用原根图、同许可多件、链路及外来上传的既有独立验收。使用合成业务记录、真实签名入口，不新增业务代码、角色、页面、迁移或外部渠道。

| 原验收点 | 实际证据 |
| --- | --- |
| 当前直接源管理人批准、拒绝与撤回 | 既有真实根图证据见 [6.2 共用权源验收](marketing-work-publication-grant.md)：四域生效后接手人实际在原创作决定入口批准，并撤回原人发的根图创作许可（`HR_SHARED_ORIGINAL_ROOT_NATIVE_COLD_EXACT_TWO_RIGHTS_OLD_HISTORY_OK`）。本轮另从原待办完成真实同版接收、独审和四域生效；有效上游不变，已发布直接源的原作者仍为 103、接手人 105。原作者、上游作者、申请人、他人不能代办；接手人真实批准 216 的原申请、撤回先前 103 发的旧许可，原来批准人和确切父版保留。原申请人先凭旧许可真实创作一件，再凭同一新许可创作两件；只撤旧，新许可及上游仍有效。 |
| 不到期、不扣次、范围严格 | 复用已执行的真实签名 HTTP/H2 回归 `DraftImageLibraryTest#oneLiveGrantCreatesTwoPrivateDraftsFromActualRootVersionsWithoutLeakingOrPublishing`（原 2026-12-11 记录、`0eeb455` 全类 19 项通过）。带显式空值或日期的批准被拒；通过隔离数据库受控旧时间验证原许可并未自动失效，不称自然经历多年。原作者编辑 v1→v2 同 UUID，同一许可在两版各创作一件，只有一条申请/许可，两个新 UUID 归真实创作者；借第三人、另一作品、超用途均拒。R2 同时从真实入口验证接手审批不接受可选到期日，以及新许可复用两次，不把签发人当受授人。 |
| 多级与营销使用隔离 | 复用 [4.10 真实暖冷验收](marketing-derivative-branch-withdrawal.md)并保留上述签名回归：站内私稿无法用于选用或营销；同 UUID 的衍生成品正式发布后也仍需实际独立营销权，创作许可不能代替。祖先撤回作用于实际后代而非兄弟，原作者仅能查看依法可见的已发布成品，不获知私稿。 |
| 站外加工后重新上传 | [既有真实签名/MySQL 冷启验收](listing-marketing-journey.md#站外加工图再上传38)以原图同字节和同一请求分别验证，按实际上传者归私有外来图、精确重放只一份，不因字节相同推定原作、父子链或创作和营销权。这里只验证站内接收外来文件，不操作实际外部平台。 |
| 正式接手证据与冷启 | R2 暖机与冷启均经真实入口对照原审批、原撤回回执、三件私有 PNG 摘要、同案绑定的四域原生收据、原作者和实际新决定人；物理对账指定源及三个独立新 UUID 与原摘要，重复批准/撤回不加写，旧许可新创作拒绝，私稿只归实际申请人，零新增投递或外发。 |

本轮未重编或重跑上述独立旧项；以相同业务制品加新测试探针对未覆盖的正式衍生直接源验证。R1 实批、实际创作及撤回已成功，尾部物理 SQL 把原作者误从成品表别名读取，未获最终验收；R2 改从同 UUID 的原草稿表读取，从真实受管记录核对，双方语义未变。

[单栈原生入口](../../scripts/verification/run-packaged-listing-source-rehearsal.sh)：原正式站内权利单栈加 `BK_HANDOFF_HR_DERIVATIVE_MANAGER_NATIVE=1`，`--source-only`。R2 验证 283 项受管迁移、真实 7 个应用服务、MySQL 8.4.11 与 Redis，以及暖冷业务和物理对账；退出码 0，MySQL 和 Redis 正常关闭。未部署目标环境。

- result.log SHA-256：`e50195adb145d3dbc69348a1a263406b6f1d76679133b2412455d79411443f21`。
- launcher.log SHA-256：`61f3bb26a048420839a6bbdbe610cef2324b87ed3ae41153d8be159de4bcbc12`。
- 关键标记：`CREATION_GRANT_NATIVE_REAL_SUCCESSOR_APPROVES_AND_REVOKES_ONLY_OLD_DIRECT_GRANT_OK`、`CREATION_GRANT_NATIVE_COLD_SAME_DIRECT_RECEIPTS_AND_PRIVATE_PNG_OK`、`CREATION_GRANT_NATIVE_COLD_EXACT_MANAGER_AND_THREE_CHILDREN_ZERO_SEND_OK`、`HR_COMBINED_REAL_SUCCESSOR_NATIVE_COLD_ACTIONS_OK`。
