# 业务闭环改造执行清单

这是实施索引，不是新的业务决策来源。规则以 [LR](logic-rationale.md)、缺陷状态以 [KI](known-issues.md)、单项任务与验收以对应 OpenSpec 为准。各批验收区分：契约/单元测试通过、领域行为跑通、跨域联调、已部署；前一项不能替代后一项。2026-11-30 起从第一批执行，暂不启动容器、迁移开发库或调用真实发布渠道。

## 保留的四个业务问题（暂停，均未决）

1. **公司制度、办理流程和材料清单，要不要也能查？** 建议支持，但与访谈提炼的经验分开标识。例如“过户办结须由管理员审核”属于办理规则，“提前整理材料能减少补件”属于经验建议，回答时不能混称为硬性要求。
2. **同一个问题因地区不同而答案不同时，怎么答？** 建议优先用当前业务所在地有效的正式资料；如果员工只问“过户要带什么”，系统也不知道城市，就先问城市，不拿广州的清单当全国通用答案。
3. **新制度尚未生效，或员工在查旧业务时，引用哪一版？** 建议办理今天的新业务用当前有效版；复盘过去的交易用当时有效版，并标清日期。已公告但下月才生效的版本可以提示，不能提前作为今天的要求。
4. **查不到可靠依据，Agent 能否凭经验回答？** 建议分两种：销售沟通类可以给明确标注的参考建议；涉及资格、收费、审批或必交材料时，如果没有有效正式依据，就明确说“目前无法核实”，不把经验包装成规定。

上述建议未获决定，不作为本轮实现或默认配置。它们只影响后续正式知识查询的产品口径，不阻塞下面的基础改造。

## 分批执行

| 批次 | 业务结果与依赖 | 验收与暂不覆盖 | 状态 |
| --- | --- | --- | --- |
| 1. 共同契约与版本保护 | [房源营销任务 1.1](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/tasks.md)、KI-286。共享包提供受监督 A2A 消息和动作/待办登记；Supervisor 不能在 MCP 工具只改了返回契约时按旧版本继续调用。 | 离线校验请求、结果、等待与续接，验证 JAR 资源和真实调用前拦截。这里只交付组件与版本保护，不计持久编排、前端或真实跨域业务完成。 | 已推送 `5ffeacb9`、`47265138`，聚焦验收通过，未部署 |
| 2. 房源供给、客源读取 | 基于第 1 批，[房源任务 2.x](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/tasks.md)、[客源任务 1.x](../openspec/changes/archive/2026-12-28-align-customer-matching-boundaries/tasks.md)；KI-288、291、294–296、318、319。覆盖首次登记、下架快照、逐次上架审核及日常维护。KI-290 已修，只回归。 | 下架前后同一房源，签名身份、操作、范围及当次申请分别校验。普通 HTTP 的登记、换绑和送审各用专用业主核验，开发库迁移按受管清单另行执行。 | 首次登记、负责人及授权管理员下架、换绑、上架、在售校正调价和客源正式读范围已通过本地验收。房源快照动作接线和目标环境联调待完成 |
| 3. 匹配、推荐、历史对比 | 依赖前两批和可信来源。[客源匹配](../openspec/changes/archive/2026-12-28-align-customer-matching-boundaries/tasks.md)、[推荐对比](../openspec/changes/archive/2026-12-29-align-recommendation-comparison-flow/tasks.md)；KI-297/298、303–306。 | 硬条件不能被评分抵消；区分待补输入/零候选/来源失败；选两套，旧报告不改写、失权拒绝。客户、Listing、Studio 及官方 A2A 联调分开报告。 | 客户匹配与推荐对比专项已完成分层开发验收并归档；通用跨域历史授权独立范围与实际目标配置/存储/网络门禁另验，未部署 |
| 4. 营销、媒体、渠道回执 | 依赖第 1 批等待/续接在 Supervisor 及 Studio 实际接通（1.2/1.3，不在首批），以及第 2 批房源资格；[营销任务 3–4](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/tasks.md)，KI-276/279、292/293、315/316。 | 候选不自动定稿、逐图重试与使用权、草稿确认不等于发布确认、未知不得冒充成功，撤权逐项处置。真实渠道测试另验。 | 待执行 |
| 5. 带看、签约、交易、佣金与经营 | 依赖正式/临时身份、可信在售事实与状态通知。[已归档销售与复盘](../openspec/changes/archive/2026-12-29-align-sales-followup-and-business-review/tasks.md)，KI-403/404/405等原门禁。按实际带看、独立签约/过户、候补、真实成交生成并由对应侧确认的佣金、原月经营事件执行，不做逐笔实收。 | 同房源并发唯一主位；真作废与复挂牌；签约月/完成月分别回算；原件权限与明细分离。真实目标及独立跨服务授权仍另验。 | 已完成分层开发验收19/19并归档，未部署 |
| 6. 访谈、知识运营与 Memory/RAG | 依赖受访身份、交易及来源版本、授权交接；[经验及反馈规格](../openspec/changes/archive/2026-12-29-align-sales-followup-and-business-review/specs/interview-informed-improvement/spec.md)，KI-273、304、309、311/312、317。 | 全量获准来源才送分析、跨店只共享脱密结果、撤回复核、反馈封窗与凌晨取最新意见；正式知识四问仍暂停。不得绕开历史来源保护。 | 正式卖方受限参与和同域复盘已分层开发验收；真实跨域自动摄取、知识/Memory/RAG独立任务及目标部署仍后置 |

## 第一批交付记录

- 业务契约以[已归档合同目录](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/contracts/README.md)的共同信封、Listing 与 Marketing 已登记动作及人工待办为范围；未登记的字段草案不代表可调用能力。
- 复用现有 Draft 2020-12 校验和 `CAPABILITY_VERSION_CHANGED` 保护，不新建协议、不开放新的写入口。A2A 登记校验与 MCP 目录版本是两个独立边界。
- [共享登记](../common-a2a/src/main/java/com/bkanent/common/a2a/workflow/WorkflowContractRegistry.java)（1 个 Listing 动作、4 个 Marketing 动作），按可信动作绑定执行 `validateRequest`、`validateResponse`、`validateResume`，通过 `fingerprint` 取登记指纹。示例为[共享的八条消息](../common-a2a/src/main/resources/contracts/a2a-workflow/examples/draft-workflow.json)。投入编排时，传入的原请求和等待记录必须来自可信任务状态；本 API 不加载用户提供的 Schema，不把客户端自报动作、批准或结果当授权。
- 2026-11-30 使用仓库 Maven 配置、Java 17：改前 Supervisor 两组基线 **40/40**；改后四组聚焦回归 **69/69**（`A2aWorkflowContractTest` 21、`SupervisorCapabilityCatalogTest` 8、`SupervisorToolLoopGraphTest` 39、`SupervisorMcpActorBindingTest` 1），0 失败、0 错误、0 跳过。`-pl common-a2a -am package` 产出的 JAR 中三份 Schema 与 OpenSpec 源逐字节一致；独立 Java 进程在非源码工作目录仅凭 JAR 和依赖完成房源请求校验。严格 OpenSpec 验证通过。
- 限制：未运行全仓 Maven 测试、生产服务、数据库、Studio 界面或真实跨域联调；并非已开通五种业务动作。持久任务绑定和原子续接归 1.2，Studio/授权待办归 1.3。MCP 旧 raw-input 版本的在途调用会被拒绝，不能自行替换旧批准。本批已分别正常提交并推送到 `origin/dev-fix`，未部署。原项目提交检查涉及的本机验收脚本已独立修复（`a3c10fbe`，5 项离线测试）；Mimosa 仍报告 Python AST 部分覆盖不完整，放行不是完整安全审计结论。四组设计基线为 `5ad79c04`。

复验（仓库根目录）：

```bash
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl agent-service -am "-Dtest=A2aWorkflowContractTest,SupervisorCapabilityCatalogTest,SupervisorToolLoopGraphTest,SupervisorMcpActorBindingTest" -Dsurefire.failIfNoSpecifiedTests=false test
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl common-a2a -am "-Dtest=A2aWorkflowContractTest" -Dsurefire.failIfNoSpecifiedTests=false package
jar tf common-a2a/target/common-a2a-1.0.0-SNAPSHOT.jar
openspec validate align-listing-marketing-workflows --strict
```

## 第二批：已交付的领域切片

- 客源正式 HTTP 列表、详情、匹配、跟进/委托/收藏只读入口：`163a4909`，客源模块全套 75 项通过；上游另有 1 项真实 Docker/Nacos 测试因环境不满足而跳过。平台级管理员须具备本次精确 `.all`；其他经纪人按 owner（旧空值才按签名 BROKER）读取，越权匹配不发送下游调用。独立买方角色、门店型资源范围和历史产物未验收，KI-296 保留开放。
- 房源下架：受权管理详情的 `version` 是业务行版本。负责人用 `POST /listings/{id}/delist` 提交 `{"requestId":"delist-01","expectedVersion":5,"reason":"业主要求暂停出售"}`。回执仅含房源、请求、当次状态流水、`OFFLINE` 及结果版本，不含证件或合同。传输重试保持原键和版本；旧 `PUT .../status` 不能代替此命令，真实下架或其重放会返回 `409 DELIST_COMMAND_REQUIRED`。
- 负责人用 `GET /listings/{id}/delist/latest-snapshot` 查询最近一次真实下架的快照，区分 `AVAILABLE`、`NO_DELIST_RECORDED`、`HISTORY_INSUFFICIENT`。原草稿仍归原负责人，已下架资源不进入普通在售候选。非负责管理员下架因资源范围证据不足暂不放行，2.10、再上架比对/逐次审批仍未完成。
- 验证：房源 8 组聚焦测试 62 项通过，含真实 Spring/H2 回滚、并发、旧周期回放等 7 项下架事务测试。首次测试发现流水未取回数据库主键，已修复生产 Mapper 并重跑全套。受管清单有 82 项，新增 `810` 的 SQL/check 摘要及 fresh/upgrade dry-run 验证通过；**部署使用前须经受管 runner 应用迁移**。本次没有写开发库、做 MySQL 联机迁移或部署。
- 再次上架预检（2.6 部分）：`GET /listings/{id}/relist/precheck` 返回最近真实下架与当前草稿的受权字段差异，参见[管理读说明与示例](contracts/listing-customer-frontend-draft.md#再次上架预检管理读)。70 项房源聚焦回归通过，含新预检 H2/MockMvc 和旧状态端点 HTTP 409 用例；七种实际成功响应逐一通过 Draft 2020-12 Schema，另验证十个反例。旧 PUT 的 `PENDING_REVIEW/OFFLINE → ON_SALE` 已关闭。此次预检没有写申请或新增迁移。
- 正式上架申请受理（任务 2.1/2.6 部分）：[管理接口与字段契约](contracts/listing-customer-frontend-draft.md#正式提交查询上架申请)。负责人提交预期版本与本周期下架流水；Listing 锁外对 Customer 进行专用 v2 核验，锁内复比后冻结业主及五项基础资料，一房最多一份待审申请。精确重放返回原受理回执，POST 和 GET 均重新校验房源归属。新受管迁移 `820` 需先部署到 `bk_listing`，本次仅校验 83 项清单及两种 dry-run。
- 本次聚焦 Maven 回归 143 项通过（common 3、Listing 115、Customer 25），含 H2 事务及 MockMvc 的首次、重申、核验期间编辑/换绑/更换负责人、并发重放和回滚。另在同进程以真实格式签名的普通 HTTP 请求串接 Listing 客户端与 Customer 提供方，Customer 档案读用替身，验证 H2 落单 `PENDING`；不代表真实 Dubbo 网络或 MySQL 联机验收。对应管理员审核、退回/重提、正式上架和可证明的换绑正例尚未完成。

- 2026-12-01 管理员审核与执行上架（2.1、2.2 部分）：按申请号读取冻结资料，批准或附理由退回，另可查询原决定。批准同事务保存决定、状态、上架流水及索引 outbox。审核需要签名平台管理员、精确审核操作和 Listing 配置的审核人/房源/当前负责人范围，范围默认空。新的受管迁移 830 保存审核绑定和回执，840 登记操作码，实际范围及操作须分别配置。旧申请若无提交时归属证据，可退回重提。详见[接口和范围配置](contracts/listing-customer-frontend-draft.md#管理员审核与执行上架)。
- 本轮聚焦 Maven 回归 **114 项通过**，失败、错误、跳过均为 0。含 39 项审核事务/HTTP 契约及 13 项签名范围回归，首次批准从真实签名 ingress 进入 Spring/H2，覆盖重申、退回重提、同版本字段漂移、旧周期、并发与两类回滚。受管清单 85 项校验及 fresh/upgrade dry-run 通过。开发库、部署、线上 Auth/Gateway 签发与索引消费尚未验收。下一业务切片为 2.7/2.9 当周期换绑并正向重新上架。

- 2026-12-02 完成 2.2、2.6、2.7、2.9 的本地验收。原业主接口升级为版本化命令，回执与变更历史由迁移 850 保存。H2/MockMvc 完成下架、合法换绑、重新申请、新审核和恢复候选，验证过期审批、旧周期、重复、并发和事务回滚。Customer 用途核验的调用方、提供方和 Dubbo 编解码分别有回归。见[业主变更契约](contracts/listing-customer-frontend-draft.md#业主关联变更)与[字段数据流](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/dataflow.md#房源登记上架在售校正与下架后再次申请)。
- 聚焦回归 **180 项通过**（common 2、Listing 159、Customer 19），失败、错误、跳过均为 0。受管清单 86 项校验及新装、升级 dry-run 通过。开发库和目标环境未执行迁移，未部署，未做真实 Dubbo 网络、Auth/Gateway 或索引消费联调。
- 2026-12-02 首次登记（KI-318、2.11）接入独立用途的业主核验。普通 HTTP 绑定登记命令、资料摘要和可信凭证。事务原子保存房源、初始流水、幂等回执、素材、加密证号和索引事件。19 项 Spring/H2 与真实签名 MockMvc 用例覆盖登记、首次申请和授权管理员批准，登记与受理时不进入在售候选。另验证拒绝、同键并发、证号加密和事务回滚。详见[首次登记契约](contracts/listing-customer-frontend-draft.md#首次登记)。
- 聚焦回归 **257 项通过**（common 5、Listing 227、Customer 25），失败、错误、跳过均为 0。调用端和提供端另验证专用签名、权限范围、载荷绑定和 Dubbo 编解码。本次复用现有表，未执行迁移或部署，真实跨服务网络待验收。
- 2026-12-02 在售资料维护与调价（2.3/2.8，KI-288、KI-319）使用原入口的显式版本及字段级提交。元价和万元投影精确同步，维护及核验的证号写入使用私有加密表。字段流水、素材、价格流水和索引事件在同一事务生效。见[接口与 JSON Schema](contracts/listing-customer-frontend-draft.md#在售资料校正与调价)。
- 聚焦回归 **249 项通过**，失败、错误、跳过均为 0。含 35 项校正、素材、JSON Schema、授权和事务测试。迁移清单 87 项和新装、升级 dry-run 通过。未执行开发库或目标库迁移，未部署，未清理历史证号或验证实际索引消费。
- 2026-12-03 授权管理员下架（2.10，LR-235）已通过本地验收。原命令和窄预检校验签名身份、精确操作与有效逐房范围，原经纪人仍负责下架草稿。实测范围撤回后拒绝旧回执，事务中撤回则整体回滚。授权范围默认空，开发库和目标环境未执行迁移。见[下架契约与配置](contracts/listing-customer-frontend-draft.md#负责人或授权管理员下架)。
- 聚焦回归 **301 项通过**（Listing 268、Auth 33），失败、错误、跳过均为 0。含 19 项下架签名、HTTP、JSON Schema、配置绑定与真实事务测试。受管清单 88 项及新装、升级 dry-run 通过。未迁移、部署或对接真实索引消费。
- 2026-12-03 房源权威快照（2.4 部分，LR-236）：Listing 官方 A2A `listing.snapshot.read@1.0` 先校验本次签名委托和当前房源范围，只读取未删除的在售投影及精确元价。真实签名 MockMvc/H2 覆盖创建和确认、暂不可选与来源失败；普通 Listing 问答保留原链路。
- 本次 Maven 聚焦回归 **125 项通过**（common-a2a 57、Listing 68，失败、错误和跳过均为 0），OpenSpec strict 通过。两域候选筛选、样板和已成交案例仅通过契约片段及测试替身验收。生产正例仍依赖实际签约审核、办结、作废事实与当前获准的脱敏素材，订单状态和历史材料不能代替；Supervisor 结构化回转归 1.2。2.4 保持待完成。本次不新增数据库迁移，不部署。

## 在售纯文案草稿（1.2 / 1.3 / 3.1 / 3.2 的后端切片）

- 增加 `SAVE` / `SUBMIT` / `DECIDE` / `RECOVER` 显式命令、结构化 A2A 委托及本人 Studio 待办查询和 SSE。保存、退回改稿、重提、当前挂牌价复查、更新重审或知情保留旧价均保留确切版本；调价决定不代替草稿批准。参见 LR-237/238 与[调用契约](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/contracts/README.md#在售纯文案后端)。
- Maven 聚焦回归 137 项全部通过，失败、错误和跳过均为 0；OpenSpec strict 通过。本地分别验收签名 HTTP、官方 A2A 输入输出、H2 业务状态、恢复与 SSE；不等同于多进程服务一次贯通。样板/已成交案例、获准素材、前端、代办及发布仍未落地。旧营销内容不承载本链的草稿或批准。
- 受管迁移 880–900 仅做离线校验；权限默认未授予、固定 HTTPS 端点默认未配置。未执行真实迁移、部署或渠道调用。
- Studio 前端工作区新增 `/tools/marketing/drafts`，支持本人待办、版本绑定送审、退回改稿、换房、调价和显式恢复；类型检查、隔离构建及 6 项 Node 回归通过。用模拟数据在浏览器验收保存、送审和确认，页面显示已确认、未发布。前端依赖尚未提交的 Studio 底座且没有远端，不混入本轮后端提交。
- Supervisor 本人查询可返回当前有权恢复的原请求 ID；历史回执不恢复已替换或过期的待办。结构化 A2A 完整收包时限见 KI-321。未开放图片选用、样板或已成交案例。
- 两阶段 Maven 共 102 项通过，含[三 JVM 隔离演练](../agent-service/src/test/java/com/bkanent/agent/workflow/SupervisedDraftLocalRehearsalTest.java)。从已绑定的 Supervisor 命令启动，经过 Listing 和 Marketing 官方签名 HTTPS 入口及独立 H2，核对送审批准、两次调价、过期决定拒绝和提交后丢回包恢复。真实 Auth/Gateway、部署配置和目标数据库未参与；不等同上线验收。

## 营销图库撤共享与指定渠道续办（4.9）

- 作品撤回门店或公司共享时，事务内同时保存撤回事件和删除共享范围。新方案读取当前真实共享关系，历史选用保留。对撤回时已受理且随后证明已发的目标，分别按撤回编号、确切尝试与实际发布人去重发站内提醒。发送端和接收端分别通过配置启用，两端默认关闭。详见 LR-242 及[营销任务验收](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/tasks.md#4-发布登录与人工重发)。
- 有独立授权覆盖已发使用时，站内三天到期流程没有可处置的失权记录。最后一项授权失效后，按该次精确使用的连续失权时间计算期限。迁移 1140 已做新装、升级离线预演，尚未应用到真实数据库或启用提醒。
- 2026-12-07 定向回归 102 项通过（营销 78、通知 24），失败、错误、跳过均为 0。覆盖撤回写入回滚、新选用拒绝、迟到回执和待核实分支、重复提醒只留一条消息、持续授权下的站内展示及最后许可撤回后的确切处置期限。OpenSpec 严格校验通过，未调用真实渠道或部署。4.8 的前置实现仍在交接工作区，4.9 切片未单独提交。
- 2026-12-08 接入换图、指定目标续办及迁移 1150。旧已审稿可沿原审核链验证确切选图来源。撤库前已选的未发图按实际当前版本、在售用途和原账号绑定核对许可。用户可保留有许可的图，替换其余图后重审并独立确认。对应契约见 [撤共享后的图文续办](../openspec/changes/archive/2026-12-23-align-listing-marketing-workflows/contracts/README.md#撤共享后的图文续办)。
- 独立发布候选定向验证 **303 项通过**，失败、错误和跳过均为 0。签名 HTTPS 分别演练纯文案确认与受许可发布，包括错目标拒绝、扫码恢复后重新点击和原目标投递。候选受管迁移预演通过，新装 110 项、升级 107 项。OpenSpec 更新至 19/35。实际迁移、部署和渠道帐号验证尚未执行。
