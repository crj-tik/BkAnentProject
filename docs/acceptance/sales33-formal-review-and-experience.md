# 销售 3.3：正式经营复盘、逐项行动与脱密经验分层验收

## 用户确认的范围（2026-12-28）
- 21:46：先收敛当前正式经营复盘、逐项责任行动和经验/反馈机制；直接受权访谈自动摄取、业务事实逐笔与真实 Supervisor 建议交付的跨服务授权和实际分析联验，另专项完成。不得把旧模拟、泛房源维护搜索、已发布知识或私人 Memory 当作直接受权来源。
- 21:47：经理本店创建、阅读、编制、确认及观察与实际指定员工的本人行动读取/反馈分开；经理不能代反馈，业务授权全部来自独立角色、公司和当前真实门店。经验治理独立配置、不默认授管理员。
- 仍遵循系统未上线的当前数据契约：旧业务逻辑不作并行正式入口，原历史数据、审计与既有有效授权保留。

## 本轮确切业务接口及证据边界

### 真实正式月报 → 同一复盘事项
1. 复用 3.2 已独立授权产生并持久保存的 `STORE` 正式本店月报。创建引用为 `month, reportId, reportVersion, requestId, storeId?`，必须同时满足实际本店复盘操作权、`business.sales.report.read.store` 权、签名同公司/组织及业务门店。旧固定 `datasetId` 新建不再接受；旧来源适配器移出生产代码、仅保留隔离历史测试。
2. 不重放报表专用跨域短票，不借用户身份进行新跨服务读取。正式依据包含原月、统计时间、规则版本、事实水位、已确认的四项指标，未知不补零；没有逐套实际带看、逐笔交易细节或直接受权访谈，明确 `NOT_CONNECTED`，不创建成交或增加经营数据。
3. 报告同原范围发布新版本时，旧事项进入 `PLAN_PENDING_REVIEW`，失效待确认计划正文不作当前方案，实际已确认行动留历史并可由当前获权本人执行。经理可在同一事项 `POST /reviews/{reviewId}/refresh` 明确选原月最新合法报告并持原事项预期版本、原键；追加诊断与证据修订，旧待确认计划不执行、已确认原行动/原月报不改变，`GET /diagnoses` 可按实际权限追溯正式历史。迟到的旧源读取不能覆盖已复核的新案；重放原创建/复核回执不重复写或让新案件回退。
4. 计划保存时独立 `description, ownerActorId, dueAt`，记录真实编制人、诊断和确切来源版、参数摘要，确认时重查本店当前名单及对应权点，记录真实确认人；行动 `actorId` 仍是最近操作人，`ownerActorId` 独立，完成期限随原计划冻结。真实 Auth 当前唯一门店名单（专用短签、绑定原当前HTTP请求、不缓存）只列实际有本人读/反馈双权的同店员工，不按展示名、角色名或客户端参数猜定。计划/确认对精确 version、requestId、原摘要同事务幂等，旧版、异店、权限撤回或短票过期均拒。
5. 本人 `GET /reviews/actions/mine` 独立读权，不允许查看整店复盘或他人明细。本人反馈另独立反馈权，当前公司/原门店与真实指定人一致才可写，经理不能代填（如经理也是本项真实本人负责人，也须独立双权）。反馈保留原请求及原审计，`USER_REPORTED` 不代表业务效果或真实成交；已办结同键原回执可核当前授权回读，不新写。指定人调离原店或撤权时拒绝继续操作；本轮不冒称新增经营行动已接入统一HR交接账（原历史不改，无其他人员代办）。

### 脱密经验、实际建议交付与三/四轮观察机制
- 独立 11 张持久事实账，真实来源端口必须核确切用途、用户、实际交付、原消息/会话/业务引用、来源版本及有效期。没有实际来源适配器时默认明确拒绝（即便员工有经验权），无公开候选/交付/问题/分析写入接口，不从人工自报、旧知识或私人 Memory 构造真实数据。
- 已获准的合格候选在独立机制中按稳定主题追加版本，保留适用条件、限制和反例；同源版幂等。公开仅脱密结构、不附原始客户、原话、底层来源或反查引用。公开检索与实际建议读取逐次核当前可用来源和版本，禁止用历史或缓存绕开。
- 真实逐条交付后建立同员工、会话、获准业务的单窗口；有效提问去重，普通致谢不计，三轮后首次续给可一次扩成四轮。Q3/Q4 的新建议仅关联它实际交付后发生的问题，不回溯自己的本轮或此前问题。明确结束/切换业务导致不足，不建分析任务；时间间隔不自行封窗。封窗唯一入队，真实分析开始才冻结最新反馈修订及截止点，重试复用原输入；低相关、失败、失权、不确定分开记录。
- 员工每条实际交付独立反馈，原因选填，追加最新修订，原键回放不覆盖新意见。本人选没用不在本次业务重复主动推荐（同业务新会话也抑制），不按票数改写全局经验。严重风险暂停确切版本，即刻拦截公开/Agent 读取，人工独立治理许可才可恢复误报或开放明确修正版；旧问题版不能借原候选重放返回正文。不向反馈人发送治理结果。
- 上述持久状态机以隔离合成但真实结构的来源证明事件、实际签名HTTP与持久数据库验证；**并非证明真实外部访谈、逐笔业务证据、Supervisor 实际交付或 LLM 自动分析已接通。** 真实调度/模型、分析用途授权、来源撤回和交易结局复核等真实端口及实际跨域联验由用户确认的独立专项承接（KI-273、`implement-store-review-scoped-delegation`、`plan-store-review-listing-source-authorization`，正式外部业主参与仍3.6），`platform-operations.experience.enabled` 默认 false，缺真实源明确503。当前真实经营对话工具只允许受权上下文草稿，不冒称直接取新报表/访谈，不增外部渠道能力。

## 受管迁移及真实部署账号限制
- 3790：复盘事项真实 company/org 绑定、行动独立责任人/期限及每次诊断来源修订。旧共同负责人/期限原历史及无可信来源只读保留、不猜。
- 3800：明确 MANAGER 本店五码；BROKER/MANAGER 本人行动读与反馈两码；旧全店代反馈码唯一精确退役（写锁后判迁移标记，明示用户确认的准确旧码，原角色其他授权、历史审计保留）。3810：标准内部员工四角色仅普通脱密经验读取及本人反馈；独立治理码目录有效但不默认授任何角色，自定义角色不猜配。
- 3820：11张经验、版本、精确暂停、真实会话和交付、独立反馈与唯一分析任务事实表。无实际来源端口不发布，数据库结构不证明跨域已通。
- 3830：发现原生产 `platform_operations_app` 仅有旧表逐表权限、3.2/新体验15表全缺必要应用SQL权限；按真实源代码补同域15表 SELECT+INSERT，确切7个可变头/状态表另 UPDATE，合计37个最小表级授权。无DELETE、DDL、授权传播、schema级或跨域权限，不授来源只读账号对新表权限。旧迁移校验走独立标记，fresh在旧权限条件验过后再执行新版本；重复迁移核摘要、不回放旧检查，不擅改已应用历史SQL。
- 本轮未连接真实目标数据库、未重新尝试用户取消的 Dot 原生 MySQL 权限失败。真实上线仍要通过受管 fresh/upgrade/repeat、真实应用账号权限、实际独立 Auth/Platform 专用签名密钥/范围、真实目标 Gateway/服务与用户角色、后台启用配置，不能把隔离H2或静态SQL当目标MySQL通过。3.2原月报授权来源同样为上线条件，3.3不打开真实访谈/Agent分析。旧 `PLATFORM_OPERATIONS_SOURCE_MODE` 与泛Listing搜索配置不再作为正式来源。经验和负责人真实签名配置默认关闭，不提供新密钥内容、不恢复通用身份签名兜底。

## 本次验证清单与结果
### 后端（精确同生产源码）
- Auth、Agent 和共用模块完整 Maven reactor：BUILD SUCCESS。Common 235（1 条件跳过）、Common Memory 3、Common Skill 54、Common A2A 203（1 条件跳过）、Auth 332、Agent 515（15 条件跳过）。
- Listing、Platform 和共用模块同树完整 reactor：BUILD SUCCESS。Listing 569（1 条件跳过）、Platform 93（0 跳过）。跨两轮对相同共用模块去重：**2004 项，1986 通过，18 条件跳过，0 失败、0 错误**。原生实际目标服务、外部模型等明确条件跳过不算通过。
- 完整 Listing/Platform 测试树 `928bc1dffa51abf529b31678e3d7a009f42d2a1f`，最终源码完全一致；随后仅实际 SQL/Compose/静态门禁/文档变动，末轮 `ReviewAuthorizationMigrationTest, PlatformOperationsConfigurationTest, PlatformOperationsStartupTest` 以最新实际文件重新验证通过（同源重复项不重复计数）。
- 新定向证据：独立真实 Auth 当前名单和角色分配、原操作映射，来源准确/过期/异店拒绝；逐项计划与同键、独立本人反馈、旧报告源更新同案复核、新旧诊断来源与原行动保持。默认能力关闭的实际签名经验HTTP明确503，无权403。
- `ExperienceServiceTest` 四个实际标志全部取得：`SALES33_EXPERIENCE_THREE_ROUND_EXPLICIT_INSUFFICIENT_NO_FAKE_JOB_OK`、`SALES33_EXPERIENCE_REAL_SIGNED_FEEDBACK_FOUR_ROUND_RETRY_CUTOFF_OK`、`SALES33_EXPERIENCE_SEVERE_EXACT_PAUSE_REVIEW_AND_NO_SOURCE_FAIL_CLOSED_OK`、`SALES33_EXPERIENCE_CONCURRENT_REPLAY_ONE_JOB_DISTINCT_UNKNOWN_OK`。仅合成独立受限来源证明注入，不是目标访谈/LLM/真实Supervisor。

### 实际签名组合验证
执行 `scripts/verification/run-sales33-composed-acceptance.sh`（Java17、项目离线依赖、隔离H2、实际 Auth/Listing 原生 IPv6 环回 Dubbo、真实签名HTTP入口、真实事务）。前置 Auth18/Listing3/Platform5 基础测试通过，最终组合真实标志 `SALES33_NATIVE_AUTH_LISTING_PLATFORM_REVIEW_OWNER_AND_SOURCE_VERSION_OK`，进程退出0。覆盖实际3.2正式STORE报告及起源、两个实际获权员工各负责独立行动、同键原回执、未经授权/异店/被撤回角色拒绝、正式报告真实变更、同案原月重新复核、历史诊断来源与原行动不重复计。该组合不替代目标 Gateway/Nacos/实际 MySQL 或真实跨域自动访谈。

### 静态、部署及契约
- `scripts/deploy/test_init_manifest.py`：375/375 条目，目标、canonical SHA-256、明确列与精确用户确认的唯一旧权限退役谓词校验通过；新增3830 逐表最小SQL权限校验。
- `scripts/deploy/test_platform_operations_config.py`：当前合并Platform服务、Compose、Nacos、独立真实角色/凭据、源视图与逐表最小权限检查通过；旧泛来源正式入口不再注册。
- 本地 OpenSpec 当前任务/规范及 OpenAPI YAML 结构检查、Git差异检查通过。未重复先前被审查拒绝的外发严格CLI。旧3.2定时器在本轮验收保持不变；任何后续触发机制调整另轮真实验收。
- 原 7.3 旧隔离泛来源试点脚本/结果属于历史契约，不替代本轮真实正式源组合，也不得因旧适配器在测试目录存在而恢复生产入口。
- 日志 SHA256：Auth/Agent `b507ae10e1173b1026209a2b0141e14a7b8049f4ea56b875856bff56aeda3bac`；Listing/Platform `eff7e940aebe5d6d6c7d86614c717222d0223076ff58125db1daf65c937d687b`；组合 `a0e9e7656b61a6b6a5634142a8f96195578092f0ebabb5ef855d5a90b053d1f2`；末轮授权迁移/配置 `de7fc7e28e888b765c66b73b16d372e5db3c942d241555d82cfcde7ae4522cfd`。

### 前端
- 前端确切候选树 `44d7ae53de6cf6b0789142c3bfbb279aaf143b4f`（原父 `a2c92280bcda62be32e944cccc64be83695fc288`）。Vue-tsc/Vite 默认构建 1921 modules，67 条实际 Chromium 回归终轮 **67/67**。首轮62/67，5条均为 Chromium context.close/newPage提前关闭导致外层124（原日志保留，无产品断言失败），不改源码、构建及断言独立复验5/5全过。独立 V2 构建1923 modules，1/1通过。
- 实际浏览器+受控API主链标志：`SALES33_FORMAL_STORE_REPORT_EXACT_PER_ACTION_ASSIGNEE_DEADLINE_OWN_FEEDBACK_HISTORY_NO_CROSS_DOMAIN_CLAIM_OK`、`SALES33_SAME_REVIEW_ORIGINAL_MONTH_REFRESH_EXACT_IDEMPOTENT_DIAGNOSIS_HISTORY_ACTIONS_PRESERVED_OK`、`SALES33_DEIDENTIFIED_EXPERIENCE_ACTUAL_PERMISSION_ONLY_SOURCE_UNAVAILABLE_DISTINCT_EMPTY_NO_FAKE_DELIVERY_OR_GOVERNANCE_OK`。独立本人行动页面与经理复盘复用同一反馈入口；角色、每项期限、来源/旧历史、变更同案重核实测；经验明确区分不可用及合法空结果，真实交付未接通不造反馈/治理动作。不等于真实目标环境浏览器→Gateway或真实MySQL通过。

**结论：** 按用户21:46/47明确的分层验收范围，3.3 当前开发及验证闭环。保留真实跨域分析/实际交付后置与目标环境上线门禁，不勾选3.4–3.6或4.x，不作部署宣称。
