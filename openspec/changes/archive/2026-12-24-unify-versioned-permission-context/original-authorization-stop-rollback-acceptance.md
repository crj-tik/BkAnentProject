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

历史R4当时的验收入口：[隔离 runner](../../../../scripts/verification/run-store-review73-native.sh) 的 `--interview-agent-privacy` 模式，当时明确已封原组和真实候选制品 SHA 清单、独占依赖及本轮批准的合成角色；先 `BK_UVPC116_FRESH_ONLY=1` 真实全量fresh，后同组回滚模式正常运行。该旧组重启模式现已被新策略明确禁止，不得用此历史参数复跑旧策略。独立私有环境、密钥和旧制品封存只由授权维护者管理。脚本没有生产资源入口授权，也不启用未验域。

**完成与保留门禁**：11.6 已在当时用户明确范围的独立开发目标实际验收，任务65/65。后续用户明确只允许已授权的本场CREATE发起人管理指定凭据，受访者离开可返回且管理身份不得跨场次撤票；上面实际R4、原封存制品和结果仍为当时规则下真实历史，不能改写为新策略的回滚验收。原041e7旧组和44b465均含当时持票人可自撤能力，在新策略下不得作为等安全回滚目标，当前runner拒绝启动旧组。新策略的实际现行正常入口和原授权撤回状态复验见下方；正式上线前须再明确符合新边界的真实同策略安全兼容制品组和现场演练，不伪造新旧版本、不为演练恢复旧规则。正式目标部署仍须逐域维护真实 consumer/ACL/密钥及受管迁移和备份、KI-202历史凭据归属/清理、11.1真实异常组合独立门禁，未运行业务域及其他未验证目标入口必须保持关闭；不能回滚到更弱版本、旧账号标记、匿名、审计旁路、票入模或旧query-ticket。本次没有关闭 KI-117 等无关恢复问题。


## 2026-12-24 用户进一步确认：离开可返回，仅本场发起人管理凭据

用户确认受访目标离开访谈而不是管理凭据：页面离开可返回；主动撤销仅由经真实认证、当前现行操作及本场已确认 CREATE 关系的发起人实施，管理员跨场次撤票也不允许。只修现有撤票入口的授权前置检查，在读取票之前先核真实发起人，不增新权限点/身份/接口/数据库字段/退出终态，不改变原领票、用途、到期、数据、答题及回执。前端 `5f2e29737ab5c0197e14a733b544330033815113` 已实现离开时终止页面请求并清内存票，本次未修改前端产品。

- **当前真实浏览器 R1 退出0**：真实fresh300项清单、Auth/Gateway/Interview、独立真实MySQL/Redis及现行前端 Chromium。受访者尝试管理本场自有票与不具CREATE关系的管理员实际拒绝；真实页面离开再返回、原READ票及场次进度仍有效，离开没有发出撤票请求；按用途真实重新领票。实际发起人撤销原话轮在途RESPOND票和另一条READ流票，失效流拒绝私人正文、原回执仍真实可读，独立短票自然到期，外人无本场私有读取/撤票。物理仅两条受访者票被指定撤销且各revision=2，其他未撤票revision=1，1原答题回执/1回环模型/零重放。验收标记 `UVPC_TICKET_NATIVE_RESPONDENT_AND_ADMIN_DENIED_LEAVE_RETURN_ORIGINAL_SCOPE_OK`、`UVPC_TICKET_NATIVE_TWO_CREATOR_ONLY_REVOCATIONS_AND_ALL_UNRELATED_TICKETS_UNCHANGED_OK`、`UVPC83_NATIVE_REAL_BROWSER_FETCH_READ_STREAM_REVOKED_EXPIRED_RECLAIM_OK`、`UVPC83_NATIVE_REAL_BROWSER_ORIGINAL_ONE_RECEIPT_ONE_MODEL_ZERO_REPLAY_OK`。
- **当前五服务 R1 退出0**：不启动旧弱制品，独立真实298项旧结构到300项受管3070/3080升级及重复；同案真实报告、真实官方 send/stream/get/cancel/resubscribe、原回执复用、本人原批准后真实角色权限撤回，原请求明确 PERMISSION_DENIED，当前本人真实查询 FAILED、上游原批准、确证原 `interview.report.generate` 已撤，原下游物理 OUTCOME_UNKNOWN 无结果且不重执；原报告不变、无新报告、原取消不启动访谈。标记 `UVPC116_REAL_OWNER_APPROVED_UPSTREAM_FAILED_CURRENT_EXACT_REVOKED_PERMISSION_AND_UNKNOWN_OK`、`UVPC_TICKET_NATIVE_ORIGINAL_AUTHORIZATION_STOP_CURRENT_PROJECTION_AND_UNKNOWN_OK`、`UVPC114_NATIVE_FULL_NORMAL_CURRENT_SCOPE_SEND_STREAM_GET_CANCEL_RESUBSCRIBE_REPORT_AND_REVOCATION_OK`。
- 实际231项相关五服务和依赖Maven回归全部通过，零失败/错误/跳过；清单300项；同一现行前端真实构建通过。两段最终自身清理退出0，浏览器段一个、五服务段两个本轮登记JVM在正常停止等待后由自身清理强制结束；这是隔离测试清理，不冒称五组安全回滚演练或正常成组关停证据。旧R4所有当时实测不篡改；本次没有重新执行旧弱制品，系统当前拒绝以旧策略组进行回退。
- 相关5.2及8.3原自撤夹具已明确改为当前真实发起人撤票；5.2历史旧版迁移/双实例接受结论保留为当时证据，本轮直接重验现行浏览器活动撤销、原结果只读恢复及当前正常五服务原工作链，不声称再次运行旧弱历史制品。

实测摘要 SHA-256：
- 当前231项定向 `3c0ae2ebe31eea9af5490af000fcffe45169582cb382959befb59e0f1cbd8c1a`；实际同版前端构建 `2f39809534778ea35f2f616b777585d91c5c936fe439857adba5a43af623cb82`。
- 当前真实浏览器 R1 `5c40d3972dd3557f8d8b610f66a6e6091bd6a028a00924ca2bb1b0caeba328bf`，真实浏览器子证据 `1a76ed139fc4df98ab44af84246ebe0229fc73b491f0d40bfc0689b5ff7e1dd3`。
- 当前五服务 R1 `83776d12ca79f2b7ace68946026d2cf5b8858efb6703e2ffa72f9b830bd92653`，3070/3080受管upgrade `3f839d3266ab51e016717bf9a8003dcc6c1c06bb457b409e8da5b3b8297f3fec`，repeat `b157d87aff5bd7db78c21d97711e9c1c5f8c3a4a885ba5472d3de71d41b0bb6d`。

当前复验为同一独立新策略候选的真实 `--interview-browser-auth`（`BK_UVPC83_INTERVIEW_BROWSER_NATIVE=1`）及 `--interview-agent-privacy`（当前 `BK_UVPC84_INTERVIEW_AGENT_NATIVE=1`、`BK_UVPC114_NATIVE=1`、`BK_UVPC114_CONTROL_NATIVE=1`、`BK_UVPC_TICKET_SCOPE_NATIVE=1`）两段正常业务。必须显式 `BK_REVIEW73_ISOLATED_NATIVE=1`；旧 `BK_UVPC116_NATIVE` / `BK_UVPC116_FRESH_ONLY` 启动器直接拒绝。本次验收闭合用户新增的本场凭据管理职责及已完成任务的当前入口回归，原65/65历史事实不变；新策略正式部署须有独立真实同策略安全制品组及目标成组回滚门禁，未执行、不能借以前R4宣称已验，不为归档制造第二组或恢复旧权限。无生产部署、无外部业务/RAG调用，无新增角色授予或能力范围。

## 2026-12-24 用户明确纠正跨场次撤票按专属角色权限

此前本场发起人限定规则及其真实 65/65、两段 R1 和旧 11.6 R4 均保留为当时事实，不重开已归档 OpenSpec。用户随后确认跨场次撤票向显式有效角色开放；纯角色下不依据管理员身份或角色名称额外赋权/拒绝。现行主规范及客户端合同据此修订。本场发起人仍按当前认证、CREATE 与原操作管理本场；受访者仅离开可返回，持票及业务全读不授权撤票。专属 `interview.credential.revoke.all` 只登记目录、无默认授予；管理仅对当前明确核签主体和真实场次的尚有效指定票，不授予 READ/MANAGE 领取、访问私有资料或其他业务操作。新成功的撤销同一原票 CAS 写实际操作者、当前权限版本及实际操作，保持原时间/版本，旧历史未知为 NULL。

- 受管 3100/3110 独立隔离旧301→303升级及重复实际退出 0：真实旧合成票原字段不改、未知历史审计不猜、新目录码零默认授予、原角色映射不变，真实 Auth 版本和 outbox 一次生效、重复不改；未启动原旧应用。标记 `INTERVIEW_ADMIN_TICKET_MANAGED_301_TO_303_REPEAT_NO_DEFAULT_GRANT_UNCHANGED_OLD_TICKETS_UNKNOWN_AUDIT_OK`，日志 SHA-256 `b02ebe68af6506716153d3aa045f935935143ac080d8b59171c23cffcf7c1f9f`。
- fresh303 独立真实 Gateway/Auth/Interview 与当前精确前端浏览器退出 0：初始零专属授予及空票；两真实不同发起人场次，受访者和无专属授权的管理者、普通发起人跨场请求真实拒绝；页面离开可返回原场次/用途且不撤票。现有角色管理正常接口明确临时授予合成非管理员及管理员该单项受限权限，两者实际仅撤指定票、恢复原角色/许可且撤回后同登录真实拒绝；无权获得其他场次 READ/MANAGE 票、错场不改、重复不再写、自然到期不写成人为撤销。实际活动 READ 流及原创建人活动话轮撤票，仍保留同一原回执、一回环合成模型、零重执行；物理正好三条实际指定票审计 actor、当前权限版本、操作均精确匹配，其他票及原业务事实不变。最终标记 `INTERVIEW_ADMIN_TICKET_NATIVE_ACTUAL_CREATOR_EXPLICIT_OPERATORS_ACTOR_REVISION_EXACT_THREE_ONLY_UNRELATED_UNCHANGED_OK`、`UVPC83_NATIVE_REAL_BROWSER_ORIGINAL_ONE_RECEIPT_ONE_MODEL_ZERO_REPLAY_OK`，日志 SHA-256 `4e3c903f33b6997e7c56c7f2290c0560142089bdfdaab783b09ff94953f9db84`，自身隔离 runner 清理后退出 0。
- 首轮完整回归实际两项断言因普通测试 Configuration 未启现行下划线列映射而失败；按已存在服务实际配置修正测试初始化，所有原权限、有效期及物理写字段断言保持。最终完整上游及 Interview 617 项：616 通过、1 既有条件跳过，0 失败/错误，Interview 137 项全部通过，日志 SHA-256 `76694452b3847f6018265f787157ae308ccd9ec7a1e59475009cbce409dff1ec`；真实三服务构建退出 0 日志 SHA-256 `f3e06a9b1b3439d5ab364b132f45a3c63ce001692e123a7b0e4929c764d95c6f`。前端仍为既有 `5f2e297`，恢复141个实际文件核对并构建退出0，SHA-256 `0c4e9d76abf29c33e808616878d252a32826c23148c13e1aff98af2badf2a8ac`；前端产品不改。

当前两段入口仍为 [既有正常隔离运行器](../../../../scripts/verification/run-store-review73-native.sh) `--interview-browser-auth`，显式 `BK_REVIEW73_ISOLATED_NATIVE=1 BK_UVPC83_INTERVIEW_BROWSER_NATIVE=1`，迁移阶段单加 `BK_INTERVIEW_ADMIN_TICKET_MIGRATION_ONLY=1` 后先结束再另开 fresh303。无正式角色配置、真实业务外部访问或外部模型调用、生产部署、旧弱制品回退，不在本轮重跑前次已验五服务原工作状态投影。旧041e7/44b465等历史组不再是当前策略等安全制品；新同策略制品组及真实目标发布/迁移/回滚门禁仍未执行，不能借旧证据冒称。已归档进度不变。
