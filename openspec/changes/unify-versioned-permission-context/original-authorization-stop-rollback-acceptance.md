# 11.6 原工作授权停止与真实同等安全制品成组回滚验收

2026-12-24，用户确认：运行中授权撤回时，已完成的原上游节点不倒退，当前原工作显示报错，详细说明能核实的具体撤回权限；已经被下游接收但结果未确认的原调用仍是 OUTCOME_UNKNOWN，不能称为下游失败、取消或成功，也不自动重发。原真正待审批不受旧调用影响。仅本人当前可信查询显示，无法确认具体撤回项时不得从旧标记、模型或错误文本猜测。没有新增业务权限、角色、委托、业务路由、外部服务或生产启用。

## 实现与同等安全回滚边界

- 现有原调用账本追加可空 `authorization_stop_json`（受管3080），只写入原已接受/UNKNOWN的当前确证授权停止事实。保存原签名作用域的必要版本和已授权操作、原真实审批绑定与固定错误类别，不保存真实签名、票据、令牌、模型正文或业务正文。当前本人读取以真实当前有效版本对比原范围，显示确切丧失权限、上游原已批准及原下游结果未知；无证据时保守显示未能确证具体撤回项。不改写旧检查点、旧审批、原报告、原调用关联和历史结果，不重放原任务。
- 旧组为已真实完成11.4 R9且双CI通过的后端 `041e7b35dcc570cca0f0bc93133979b2fbfe3e8d` 独立封存制品；恢复并逐件校验，两个封存分卷是同一旧组，不冒充两个版本。新组是实际不同源码的授权停止投影候选五服务。旧组已有真实签名、纯角色、原任务绑定、原取消/恢复及撤权强制停止保护；不回退到已知弱授权版本。旧组未具备本轮新诊断视图，回滚时其旧检查点可能显示 WAITING_USER_APPROVAL/RUNNING，物理已接受原调用仍真实 UNKNOWN；不能将旧显示解释为正在执行或重新审批，返回新组后本人实际重新读取 FAILED 及原确证停止诊断。
- 只在独立回环真实MySQL 8.4、Redis、Auth/Gateway/Agent/Memory/Interview五服务及本次合成身份、同一目标数据和配置验证；停新流量、原消费者明确退出/持久未知事实后顺序正常关闭并实际回收各登记进程。已接受无法确认的远端业务没有伪造结束或重新发送。正式真实业务流量和外部渠道及RAG不在本轮范围；模型仅本地确定性合成替身。本轮不是生产部署或生产数据恢复。
- 现有Studio工作台独立状态卡保留已批准上游、现行失败说明、原未知需核对和历史产物；不清除其他待办，不从模型正文猜授权，不自动重发。前端实际构建与受控 Chromium 入口通过，未把受控浏览器冒充本轮服务器同栈浏览器验收。8.3 已有真实浏览器取得/撤销/到期短票实证；本轮另有真实服务器跨组原票及原回执实证。

## 实际验收结果

| 门禁 | 实际结果 |
| --- | --- |
| fresh / upgrade / repeat | 独立fresh 300项真实应用退出0；主链使用原299项、原封存五服务真正生成非空原业务后停止全部应用，在同一MySQL内执行3080升级与重复，旧业务全摘要、旧索引及历史账本保持，旧记录新可空列仍为空。迁移不作down、不重建业务库、不恢复历史弱授权。 |
| 原版本权限与票交付 | 旧组、新组和回退/返回验证真实当前签名head与snapshot的签名、hash、版本、硬截止和精确角色范围；撤回后仅报告生成权限丧失，旧角色原有其它权限（含访谈协助/资料提交）保留。原同一未到期READ票在一个内存观察器内跨各组合法读取；独立已撤READ票每组实际拒绝，外人领票/私有报告/原任务读取实际拒绝；一原答题回执、一回环答题模型，零重放，始终不保存票原值。 |
| 真实原工作 | 复用R9真实官方send/stream/get/cancel/resubscribe；两个原报告任务显式同源复用，一报告生成模型、一实际报告、原归属和报告内容不变；原恢复同任务、原取消不启动访谈。第三原任务经真实原审批、原下游受理、现行合法角色撤回和31秒原新鲜度后，原HTTP明确PERMISSION_DENIED，新版本人读取FAILED、上游审批已完成及精确 `interview.report.generate` 撤回说明，原下游UNKNOWN无结果，无新报告。不以显示替代物理事实。 |
| 成组回退与返回 | 旧299组→候选300组→旧组→候选组，在同一真实数据库、Redis和原密钥配置中分别启动五个实际制品、真实API、验证原短票/答题/报告/原工作原回执、原角色撤回后的当前认证和签名范围；每阶段五个登记应用正常停止及回收后再封事实，未打开任何旧入口或匿名路径，不重播原业务。旧组只保留已知旧显示，不把它等同成功；返回候选后原新诊断真实恢复。 |
| 原事实物理对账 | 封签比较覆盖32项非审计原事实（角色/版本/原已发布outbox/原执行绑定/原审批/原调用/UNKNOWN/报告/票据hash与回执/Memory permit、归档等）保持完全相等，运行时租约和普通新认证nonce不是原业务事实。仍保留33项全摘要；审计既有原PK边界全列SHA/count不变。回滚与返回阶段各真实两次外人只读拒绝，新增恰好两条同原报告、原会话/trace/实际身份/既有读权限的固定 security.permission_denied，汇总2:1:1:2，返回组含旧组新增两条的全列原PK前缀仍不变，无新业务或其他审计事件。 |
| 实际回归 | 相关五服务+依赖定向 Maven 223/223，0失败/错误/跳过；前端构建与受控Chromium退出0。最终主链R4实际退出0。 |

实际标记：`UVPC116_REAL_FULL_FRESH_300_MANIFEST_AND_NEW_NULLABLE_COLUMN_OK`、`UVPC116_REAL_299_TO_300_3080_REPEAT_AND_NONEMPTY_OLD_HISTORY_EXACT_OK`、`UVPC116_REAL_OWNER_APPROVED_UPSTREAM_FAILED_CURRENT_EXACT_REVOKED_PERMISSION_AND_UNKNOWN_OK`、`UVPC116_REAL_PUBLISHED_OUTBOX_SIGNED_REVISION_PERMIT_ORIGINAL_TICKET_AND_UNKNOWN_FACT_OK`、`UVPC116_REAL_FIVE_OLD_APPLICATIONS_AUTHORIZED_HISTORY_UNKNOWN_AND_ALL_ORIGINAL_DIGESTS_OK`、`UVPC116_REAL_PUBLISHED_OUTBOX_PERMITS_RECEIPTS_ORIGINAL_TASKS_AND_DATA_INTACT_NO_REEXECUTION_OK`、`UVPC116_REAL_DISTINCT_GROUP_ROLLBACK_AND_RETURN_COMPLETE_OK`。真实前端独立受控标记 `STUDIO_116_EXISTING_WORK_ARTIFACT_AUTHORIZATION_STOP_UPSTREAM_AND_ORIGINAL_UNKNOWN_SCOPE_OK`。

### 制品 SHA-256（同一旧组与实际候选）

| 制品 | 旧封存041e7组 | 新候选实际构建 |
| --- | --- | --- |
| Auth | `b79f8e831d0904eb32c3569cb0ed8ff5d0e152a76bc44eb4d6715f4ddd3d1293` | `cb762e078fd0de37cbab2e65cc37f72f3247c9e61c76322408de81cf2435e8e5` |
| Gateway | `e1948388be4be70f66e46cdd827da0176156dfba9654f64665ce5722d7ac3130` | `52c1e026a33e5d7965d76796f578b3eb389c3c9689484058c52e29faa11c2032` |
| Agent | `1b70ae5cfcfe4b59f389d0f1fef38c7db339611879c2acd4393365dfd655bd0b` | `0069a2b4e77e3450797dea78b8f186f72d93ef4935bde03d3b90a57e38937948` |
| Memory | `2bb47f97e79fc2a5a2d4e6524ae5ee8360de20ad5c0e059abc9741998bc7b02f` | `4954b69fb43c2404a02f56006b2177be6ee99094c334f7354490aa05d886d43e` |
| Interview | `18719479387bcb0433b005efe3c1ddf322050d8adc1d4f112ac20f916995e712` | `75e9d07eabb0b7c3e5265fb5742dd765aae521f827cd59d8580830c25af43aca` |

### 实际日志及摘要 SHA-256（不附私有数据、票、秘密或存储路径）

- 独立 fresh300 `a03f610f3806cf800662472fdd0d43e62f4e34bc24cf5a6a222a0a3a41546ab7`，R4 主链 `7459dab6eb02536d946e59a820765e6b66cd98501bccbc538088bc861bcfc96b`，跨组本人读取 `8dd2673277f0db271d8b4a34d862befe106f09e08064d8192785569369c0173b`。
- 3080 upgrade `1d532c1a432a60513e0a79954ae744d7debfe15032a7a523e8e72cb1fe79c663`，repeat `b157d87aff5bd7db78c21d97711e9c1c5f8c3a4a885ba5472d3de71d41b0bb6d`；迁移前/后/重复的非空旧业务摘要清单完全一致 `c090215d05e51946e559ac2a52994b39816b6014b88ebb615bc8ae38a1c2aac3`。
- 封签完整33项清单 `5c0d3819d7d9848f5370eaffdc32d35e9aa7684110cdb72215d8a2406422923a`，旧组 `fc771c605e8de2437e48f8efaed4978b58b25cf07783764a618188fa660acd2c`，返回 `b8399cce72862cb288cb39f3114f9fee9d40c05c78a97f8a814f83cf94eb2152`；全清单不同是严格验实的追加审计，不是原业务摘要差异。
- 最终223项Maven `29d5b1e5a0daeac067c7ce6e0a1971d683c43a11de51d7c7c21c3766e3ed75ef`；前端build `168c2a781c234727ff641ef137677e29c7b814368993a56157d973950d807532`、受控浏览器 `7af463a5ca9ccd37a5d003471bd7d01313006873f9bc2bef31ec678a7d0f5801`。
- 保留失败记录，不冒称历史通过：R1 `76ad4f1ac9b1200ac397687f94c0aee097ae8e1b662de44d38898712e9abd030`，既有原合成角色中的精确 interview.assist 被观察预期遗漏；R2 `6e74e75a5c997b8c0766fd55c07446c693d02d749ef8f67dc2056339c742f2fe`，真实新投影等业务门禁已过，Interview正常关闭超过旧脚本30秒等待，未完整切换；R3 `df6b3bf72d869a6dfd8112eb81c3963c76e3e228fbd3b6b17c54a778c38951eb`，真实旧组读取/停机已过，唯整表安全审计摘要不等，不能追认具体差异；R4严验保留原行及精确追加拒绝事件，实际完整退出0。

复验入口：[隔离 runner](../../../scripts/verification/run-store-review73-native.sh) 现行 `--interview-agent-privacy` 模式，明确已封原组和真实候选制品 SHA 清单、独占依赖及本轮批准的合成角色；先 `BK_UVPC116_FRESH_ONLY=1` 真实全量fresh，后同一现行组回滚模式正常运行。独立私有环境、密钥和旧制品封存只由授权维护者管理。脚本没有生产资源入口授权，也不启用未验域。

**完成与保留门禁**：11.6 已在当前用户明确范围的独立开发目标实际验收，任务65/65。正式目标部署仍须逐域维护真实 consumer/ACL/密钥及受管迁移和备份、KI-202历史凭据归属/清理、11.1真实异常组合独立门禁，未运行业务域及其他未验证目标入口必须保持关闭；不能回滚到更弱版本、旧账号标记、匿名、审计旁路、票入模或旧query-ticket。本次没有关闭 KI-117 等无关恢复问题。
