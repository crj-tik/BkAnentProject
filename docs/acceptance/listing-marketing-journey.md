# 在售房源营销最小链路（OpenSpec 5.1）

## 本轮验收边界

同一个由数据库分配的房源 ID，从签名管理 HTTP 首次登记、上架申请及批准，走到营销草稿的确认。不是先用 SQL 造在售房源或把价格直接写入表。

| 业务步骤 | 核对依据 |
| --- | --- |
| 首次登记、同请求重试、上架 | 同一房源及登记回执；提交申请仍不可推荐，批准后进入在售；历史从 PENDING_REVIEW 到 ON_SALE |
| 从候选进草稿 | 登记产生的新房源由本人通过签名 Listing 候选 HTTP 选出；只把返回的房源引用送入实际 Studio 后端保存命令，重新读取当前 Listing 权威快照 |
| 保存、送审、房源负责人调价 | Supervisor 调正式 Listing A2A 读同一房源；原稿 3,202,500 元，管理 HTTP 调整为 3,302,500.23 元，保持在售 |
| 调价提醒与明确保留旧文案 | 旧稿及金额不被静默覆盖；Marketing 审核记录保存新的权威价格和原草稿 ID |
| 刷新及原请求重放 | 从新建的 Supervisor 协调器读取同一个已审草稿；重复决定保留一条批准、一份修订，房源只有一次调价及对应索引事件 |
| 本房源的图文稿与模拟发布 | 同一房源按最新真实报价另开图文稿，显式提交、实际渲染 AI 标识并审核；不预置审核记录或发布计划。发布二次确认前零投递；确认后实际小红书 MCP 适配器将冻结文件发给进程内工具替身 |
| 待发时素材升级 | 实际图库保存并发布同一 UUID 的 v2，重复发布不重复记事件；v1 冻结计划的迟到确认被拒绝。同稿的签名 GET 先见当前版、发布 v2 后见确切新版；其他经纪人拒绝，重复读不变更领域证据。工作稿跟版使用查询的同一确切图版，不复制审核；旧稿头查询冲突，重新审核后，旧目标使用独立的新计划和确认。 |
| 首次投递结果未知 | 模拟 MCP 在收到已审图文后超时，留存原尝试及未知回执；刷新、精确重放和另用请求键点旧确认均不会再次调用渠道 |
| 人工核对与关联重发 | 原发布人按原尝试版本记录已核实未发布；原回执不改。重发须使用新确认，旧确认无效；模拟渠道成功后，新尝试关联原回执和核对记录 |
| 图文、历史与去重 | 两次工具调用使用同一审核冻结的正文、图字节、内容 ID 和修订；重新创建 Supervisor 协调器后可读回三段原结果，重复确认不产生第三次调用 |
| 旧候选在保存时已下架 | 在保存读取 Listing 快照前，负责人通过签名 HTTP 下架；新候选查询为空，旧引用明确返回 `DRAFT_LISTING_UNAVAILABLE`。刷新与重复同命令保留拒绝结果，不增加 Marketing 草稿修订或审核。 |
| 已审查中的房源下架后换房 | 旧稿待审后签名下架，确认时拒绝且保留原稿；另两套经签名登记和审核后，非本人房不出现在候选，手填其 ID 也无权保存。选择本人替代房后保留原内容 ID，新建修订并读取新挂牌价 4,551,234.57 元。刷新返回新稿，原决定回放仍是失败，旧审批无法确认新稿。只有重新送审、确认才写入新房审核，原稿和原审计保留。 |

仅用本机 H2、合成身份和客户业主核验替身；Listing 与 Marketing 使用独立测试进程，Supervisor 通过回环签名 HTTPS/A2A 交互。图片输入、选图账本及测试渠道用权由夹具提供，审核、发布计划、确认及回执走实际后端。纯文案试验不直接发布；另开图文稿仍用同一条房源的最新事实。候选走真实 Listing HTTP，不等同于实际 Studio 页面经 Marketing、Dubbo 一路请求；Marketing 候选调用与 Listing RPC 分别另有签名/序列化测试。没有对接生产 Auth/Gateway、Studio 页面或真实发布账号。同链覆盖模拟超时、人工核对和关联重发；扫码恢复由独立 Publication 演练覆盖。重新创建协调器并非重启服务或数据库，后端刷新并非浏览器页面验收。5.1 仍待补 Studio 页面与目标环境证据；5.2 另验。

## 复现

在支持 POSIX 文件权限的环境（如 Linux / WSL 文件系统）从仓库根运行两条命令。并行运行时换用不同 ID；执行第二条命令后本次 classpath 清单会被领取清理。

```bash
mvn -gs .mvn-settings.xml -s .mvn-settings.xml \
  -pl listing-master-service,marketing-content-service -am test \
  -Dtest=LocalDraftProviderClasspathTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DlocalDraftRehearsalId=local-listing-journey
mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl agent-service -am test \
  -Dtest=SupervisedDraftLocalRehearsalTest -Dsurefire.failIfNoSpecifiedTests=false \
  -DlocalDraftRehearsalId=local-listing-journey -DlocalListingJourney=true
```

## 结构化营销产物接原保存、送审链（3.1）

同一在售房源已走负责人调价后的新报价。使用固定的合成模型输出，走实际产物投影；记忆读取和任务检查点由夹具提供。生成不落营销草稿。经纪人通过原签名 SAVE 确定房源、标题和本人准确的产物版本后保存正文，业务稿使用 Listing 重新取得的真实快照，不采用模型伪报的房源 ID、稿号或发布状态。刷新和重放读同一修订；同号换另一个正文相同的产物也被拒。保存后没有审核待办。选中确切图版并明确送审后，实际 Studio 后端只返回一个本人的待办，其他账户打不开。此用例之后继续跑旧模拟适配或隔离 RocketMQ 正式入队。验证不代表真实模型、浏览器或交接已验收。请求字段见 [Studio 接口](../studio-v2-api.md#将营销-agent-的本次产物明确保存为在售草稿)。

## 首版 MQ 联验（不接小红书）

使用同一套 Listing 和图文审核夹具，保留签名登记、首次上架、负责人调价、旧文案确认、同房图文重审及旧图版拒绝等断言。图文稿冻结的是同一个房源和 **3,302,500.23 元**的新挂牌价；入队消息以已审稿件和图版的精确引用关联该快照，不复制房源或客户资料。

启动独立回环 RocketMQ 5.3.1，使用同步刷盘，并建一个**全新、空、只含一条读写队列**的 `bk-marketing-publication-it-<唯一后缀>` 主题（不得配置实际消费者）。复用上方第一条 Maven 命令准备新的 rehearsal ID；第二条命令在相同 ID 下，额外传：

```bash
-DlocalListingJourneyMq=true -DpublicationMqTestNamesrv=127.0.0.1:19876 -DlocalPublicationMqTestTopic=bk-marketing-publication-it-your-unique-suffix
```

旧图计划被拒、正式确认前主题仍为空；新计划确认返回 `ENQUEUED`，随后用原键从代理读回一条消息。核对发布回执、营销尝试、消息键、计划摘要、确切已审稿及图版一致，原请求重放和另外请求键的重复点击不新增消息。Studio 后端通过 HTTP 读回原回执；未向小红书发送、登录或扫码。旧模拟渠道流程只做兼容回归，不是首版发布条件。

同一联验可使用另一个全新、空的测试主题，加 `-DlocalListingJourneyMqLostAck=true` 验证 Broker 确认已被测试夹具丢弃：POST 与 GET 只能返回 `QUEUE_OUTCOME_UNKNOWN`，保留原消息键，不返回成功回执。按同一键在代理读回一条消息；精确重放保持未知，换请求键的旧点击也不产生新消息。测试标记 `LISTING_MARKETING_ROCKETMQ_HTTP_UNKNOWN_OK`。HTTP 200 只能说明收到任务视图。

以上联验不覆盖 Studio 浏览器、实际网关及目标部署；5.1 仍待前端和目标环境核验。Studio 文案应把 `ENQUEUED` 显示为「发布请求已入队」，不显示为「小红书已发帖」。

发布入口签发另验：`AgentExecutionBindingMvcTest` 使用真实入口验签过滤器和执行绑定器，合成 Auth 返回绑定凭据。只签入本次确认的发布操作、部门、运行与命令摘要；缺发布权、无部门和错运行返回均被拒。此测试的业务结果使用夹具，不替代上述 Broker 联验或目标 Auth 签发。

## Studio 待补验：原目标跟版

- 通过 Gateway 读取 `GET /marketing/publication/image-updates`。这不是自动授权：只展示当前发布人有权且仍可跟版的目标。以返回的 `taskId` 关联原目标，不以房源 ID 或图 UUID 猜账号。
- 不带参数仍返回原数组；显式请求 `?limit=25`（允许 1–50）才返回 `items` 与 `nextCursor`。原样传 `after` 和相同 `limit` 继续。空页也可能有游标，缺少游标才是本轮末页；权限变更后需从首页重查。分页不改变资格、不写审批、投递或通知。
- 隔离 MySQL 8.4.11 合成库实测：索引相覆盖范围读 65 个候选键；旧计划相在刷新统计后仍选旧索引读取 161 行，定向范围索引后两种续读条件均只扫描 17 个候选键再核资格。索引迁移可重放，冷启查到同样行数和索引定义。该切片不等于 3.9 完整验收。
- 作者核对新版工作稿并完成独立审核后，用 `POST /agent/supervisor/marketing-publication-runs/{runId}/commands` 发送新运行的 `PREPARE`，附精确的 `approvedDraft`、`platform: XIAOHONGSHU`、`followUpTaskId`、`sessionId` 和 `requestId`。显示返回的冻结图文和账号。不能沿用旧审批 ID、旧确认主体或旧运行。
- 由用户点击后才发送 `PUBLISH`；以当前运行的批准 ID 和主体执行。再次查询运行应显示同一计划和回执。若可能已发但未确认，保持待核对，不自动切换到另一计划投递。


### 同房源 Studio 后端入口联验

本地三进程联验的 Agent 命令和刷新经过实际 Spring MVC 控制器：保存草稿、送审、明确决定、发布准备、人工核对与重发。源用户可看到确切待办；列表不带审批正文，按详情从同一待办读取，其他用户/未认证请求拿不到。已完结待办刷新不再出现；发布检查 HTTP 409 和原回执，新协调器重读不触发投递。入口签名身份、绑定 RPC、限流及会话存储由夹具提供，不代表浏览器、真实 Gateway/Auth、目标环境或外部渠道已经联验。

### 待审图版状态（刷新时读取）

`GET /marketing/draft-images/drafts/{contentId}/reviews/{revision}/{contentHash}/image-state` 使用待审详情提供的精确草稿引用。与审核图预览使用同一审核权限及负责人范围，响应不缓存。不读取他人草稿，也不返回新图的 UUID、版本或链接。

| 结果 | 页面处理 |
| --- | --- |
| `CURRENT` | 可以请求当前待审的冻结图预览。状态查询不是批准或发布凭证，点击时后端仍会复查。 |
| `UPDATE_AVAILABLE` | 停止使用旧预览，提示素材已更新；对原运行执行现有 `REFRESH_IMAGES`，读回工作修订再送审。 |
| `UNAVAILABLE` | 素材不再可用或当前用权不能证明；禁止把它当作可跟版。 |
| 404 | 精确待审版本不存在、已变更或过期，或不是本人；重新读取当前工作项。 |

此查询不另存修订、不更换审核对象、不自动选新图。Studio 浏览器需实际接入并验证上述界面行为。

### 营销工作断线重连（不带 `-DlocalListingJourney=true`）

沿用上述两条命令，使用另一组相同的 rehearsal ID；第二条移除 `-DlocalListingJourney=true`，使用签名状态恢复夹具。营销先成功写入后丢失响应，Studio 的实际 GET 反复读取保留待恢复状态，不补发写入；本人按原请求明确恢复，仅重取业务回执。关闭旧会话流后，重新创建协调器与流订阅组件，读取同一 H2 持久审计，真实 SSE HTTP `Last-Event-ID` 只重播遗漏事件。待审不是成功；退回显示失败及本人的 GET 可见原因，流不带私有源正文或退回理由。KI-347：旧连接即使在容器完成回调前报告已结束，也会清除订阅与心跳。其他用户不能订阅或查询，重复 GET／同键重放不增加业务执行。这个测试没有真实 Studio 浏览器或生产消息总线。

## OpenSpec 2.4：同一房源双经纪签约 → 过户 → 样板／案例

采用隔离合成房源，真实 Listing HTTP 控制器由买卖经纪各自确认，再由卖方经纪正式登记。同一房经独立签约审核员批准，随后独立过户审核员退回旧材料、审核补件并办结。Auth 和 Customer 的上游取证使用测试签发或受控响应，不是目标数据。Marketing 的签名候选调用经回环桥进入真实 Listing RPC 提供方；网关使用仓库实际授权过滤器和本地转发，不等同目标 Dubbo、Gateway 服务发现或 Studio 页面。

| 2.4 验收点 | 可重复证据 |
| --- | --- |
| 在售快照不扩作案例 | `ListingSnapshotWorkflowHttpTest` 的官方 A2A HTTP 分别核验 `listing.snapshot.read@1.0` 与独立的 `listing.marketing.trade-source.check@1.0`；草稿建稿与确认均查权威源，拒绝错误用途、过期依据、坏结构。 |
| 样板、案例及新业务限制 | `TradeMarketingDraftHttpTest#actualListingApprovalAndTransferDriveTheSameMarketingDraftAcrossProcesses` 从真实双经纪登记开始：待审可作在售，批准后只作样板，材料退回/补件不等于成交，办结后只作案例。批准和办结阶段均在同一 Listing 数据库验真实买方推荐/详情与 RAG 最终复核、拒绝新预约与批准时点及之后的实看；原预约仍可依当前权限读回，早前发生的实看仍通过历史校验。真实挂牌保持 `ON_SALE`，不将挂牌字段冒充交易结果。 |
| 双入口筛选和分页 | `ListingMarketingCandidateHttpTest` 验房源 HTTP 与签名 RPC 的省略、仅包含、仅排除、组合及重叠，先限现行状态、权属与用途再分页；上述 Marketing 跨进程用例对在售、样板、案例走同一过滤矩阵，并用三条房源验证他人夹在两条本人记录之间不会占页、游标不能换账号使用。案例筛选以真实挂牌状态为准，不误用用途投影 `SOLD`。 |
| 伪造成交、普通下架、越权、故障、金额 | `ListingSigningRegistrationTest#marketingCandidateUsesAuthorityFromTheRealApprovalAndCompletionChainWithoutPrivateEvidence` 中手置 `SOLD`、损坏办结摘要均无法制造案例。普通下架、金额精确到元分、来源数据库故障在 `ListingSnapshotWorkflowHttpTest` 覆盖；非本人、错误签名、失效依据及依赖不可用由房源和营销入口负例覆盖。原材料、身份和交易正文不返回。 |
| 交易后历史和跨进程 | 原签约、过户和 Marketing 记录有独立回执；Marketing 用途转换生成新审查，旧审核和回执可读、不进入新稿。下面独立的原生 Dubbo 用例额外验证 Customer 实看登记与实际时间，不把上一条 Marketing 回环桥说成 Dubbo。 |

```bash
bash scripts/verification/run-trade-marketing-rehearsal.sh -s .mvn-settings.xml
```

必须出现 `TRADE_GATEWAY_REHEARSAL_OK` 与 `TRADE_MARKETING_REHEARSAL_OK`。隔离结果只用于 2.4 的后端合同验证；目标切换、Studio 操作和真实渠道另按 3.x、4.x、5.x 验收。

## OpenSpec 3.2：改稿、换房与确认前复查

| 验收点 | 当前证据与缺口 |
| --- | --- |
| 原稿退回、按原版本回读、改稿重审 | `TradeMarketingDraftHttpTest` 的隔离网关验收拒绝无权决定，只有本人按准确版本读取退回理由；同键重试返回原决定。新稿用不同审核号，原退回留在原版本。 |
| 签约审核后新建或用原在售稿另存样板 | 同房源的签名隔离联验先读在售事实，再由实际 Listing 签约审核批准。新建和原稿另存均使用本房真实样板依据。另存经 Gateway，转换来源指向原修订；输入仍声称在售的正文拒绝，样板固定文案不能约看，原稿、旧审核租约不变；显式送审生成独立待审。旧在售稿在此用例用隔离历史夹具，不把 SQL 写入说成 Studio 经办。 |
| 原 Supervisor 任务续作 | 审核遇到来源不可选时返回仅可由本人显式选择的 `showcaseCommand`，不是资格承诺。独立签名写动作读原审核回执里的同一原稿，经 Marketing 签名 RPC 查实际 Listing 签约及点核；只有获批后另存非在售样板。同键重放只返回同一私稿，另一同房工作不能复用；普通下架零写，依赖失联时新操作返回 503，已落账可回读。新稿从原任务查得到，无审核，须经纪人另行送审。 |
| 调价改稿、知情沿用与提醒审计 | 上面的同房源联验读回实际两个价格、保留原稿及审批使用的权威价。 `MarketingDraftWorkflowTest#updateCreatesImmutableRevisionAndRequiresNewApprovalWhileReturnKeepsRefEditable` 覆盖调价改稿形成同稿新版、旧稿不可重提。 |
| 普通下架换房 | 上面的签名三进程联验确认另一本人实际在售房可以在同一工作替换，外人房拒绝；新提交才可审批，同一旧决定重放不能复活。 |
| 来源不可用、等待中再次调价、旧批准 | `MarketingDraftWorkflowTest#changedFactsUnavailableAndTransportFailureDoNotApprove` 验证无来源与故障均零批准，原修订仍保留。 `changedPriceIsRecheckedKeepRecordsBothPricesAndIgnoresStaleChallenge` 验证再次调价发新提醒、旧动作无效，新旧价及知情决定进审计。交易稿独立签名预检及实际送审均核当前版本、用途和交易事实，旧依据不能新增审核。 |

`scripts/verification/run-trade-source-preflight.sh` 以隔离 Agent HTTP、Marketing 官方签名 A2A 和真实 Listing 授权提供方验写入，要求子进程产生 `TRADE_SHOWCASE_WRITE_FROM_ORIGINAL_RUN_OK`。正反例用已保存的合成历史回执和隔离 Listing 真正签约批准；上面的三进程验收另证明原审核在实际不可选结果中产生确切动作入口，保存失败不误给入口。仅验后端，未接 Studio 浏览器、目标服务发现或真实渠道。

### 样板退回后转案例（3.2／3.3 后端切片）

同一隔离联验在过户前冻结样板图文包并记录退回；过户只补件时拒绝猜测办结依据。实际办结后，经纪人经网关使用同房候选，从原退回另存案例：错房、无权以及相同请求号换内容被拒绝；重复提交返回同一修订。原包和退回仍可回读，并指向准确的新稿；即使随后挂牌换版，新稿仍须用最新依据另存并重新送审。原图、旧审核和外发权都不迁移。该结果不等同于 Studio 页面验收。

### OpenSpec 3.3：成交案例逐项图片用权（后端切片）

沿用签约、过户与合成经纪人跨进程验收：真实 Listing 同一笔办结后另建不沿用纯文案决定的案例稿，从当前生成图做带标冻结包并人工确认，再由目标部门独立授权员记录该账号的逐图用权。实际签名 Gateway 的作者身份不能代授；专项授权员可记、可撤，重放不改原凭据。批准只是这张图、这版包、这个账号的用权记录，并未形成可外发批准。

使用隔离事务探针核对用权准入，不执行发布：精确匹配可用；无去识别、越权、旧在售许可、错账号或绑定、错包、换图、正文不符及撤回均拒绝。授权及失权复查不向 Listing 回查报价或房源状态。未验证真实外部证据、正文授权、最终发布审批、首发／扫码恢复／重发或 Studio 页面，3.3 不勾。

## 同一买方与房源：实看 → 签约发起及批准 → 过户退回、补件并办结

正式买方的 Customer 签名入口将本人已核验咨询交给实际 Listing 客户端。两个 JVM 各用独立 H2，走 Dubbo TCP 及 `fastjson2ctor`，不改造业务答复。签约不预建：先写入并回读逐套实看，取得买方、房源与实际时间，再用获授权的签名入口为该买方与房源发起签约并审批。批准的准确毫秒及以后返回 409，整单不新增。对同一签约提交过户材料 v1、退回、拒绝用 v1 办结，再补交 v2 并确认，核对唯一办结回执关联原签约和当前材料。过户后可补录早前同房源的实际带看，同时保留另套房源。停止 Listing 进程后，按同一请求和 GET 仍读原行程和逐套数据，新登记返回 503 且不落库。

```bash
bash scripts/verification/run-actual-viewing-dubbo-rehearsal.sh -s .mvn-settings.xml
```

脚本从同一次 Maven reactor 获取独立 classpath，要求 `ACTUAL_VIEWING_DUBBO_REHEARSAL_OK`；只用 IPv6 回环临时端口、测试签名和合成数据。这条验收独立于上面的 Marketing 联验，尚不是同一客户、经纪人和营销稿三方的目标环境验收，也没有验证真实 Gateway、Nacos、MySQL 或 Studio。

同一脚本还须输出 `TEMPORARY_ACTUAL_VIEWING_DUBBO_REHEARSAL_OK`，即客户域临时买方的**无咨询实看**经过原生 Dubbo 调用独立 Listing 权威，使用第二套隔离夹具。已覆盖错误房源读取范围、旧版本、待审登记、批准时点整单拒绝、过户后早前补录、房源停止后原回执与详情。没有创建正式档案、咨询、预约或营销稿；目标环境与补证关联不在这条联验内。

## OpenSpec 4.1：发布工具及固定部门账号

| 验收点 | 证据 |
| --- | --- |
| 注册与隔离 | `MarketingMcpToolsTest` 以 Spring AI 实际注册器核对工具目录；兼容工具不能绕过正式渠道确认。 `XiaohongshuLoginConfiguration` 对登录和真实投递分别设默认关闭开关，发布适配用固定终端、账号和私有暂存路径。 |
| 部门、绑定与登录 | `DepartmentPublicationAuthorityTest`、`DepartmentPublicationWorkflowTest`、`XiaohongshuLoginTransportTest`：账号绑定版本和部门动作必须匹配。只接受结构化的平台账号 ID；昵称、异账号、未获权限和不明确的会话不放行。二维码 MCP 协商绑定当前会话和应答，仅向有权主体提供短期私有引用。 |
| 受控 MCP 回执 | `XiaohongshuLoginTransportTest#registeredDeliveryAdapterPassesOnlyExactFrozenBytesToThePinnedMcpTool` 执行正式配置生成的同一适配器，送入已审核合成图版的确切字节，只向固定会话调用一次 `publish_content` 并验收业务完成应答；异终端零请求，临时文件及目录清理。丢包、失配应答、权限与重复处理在各自真实入口验证。 |
| Supervisor 到营销 Agent | `SupervisedPublicationLocalRehearsalTest` 启动独立进程，使用官方 A2A 签名 HTTPS 和实际 Marketing 执行器；只在明确确认后投递，扫码仅恢复登录，重试不重复，模糊结果走原尝试核实。此联验用受控渠道端口，上一步正式适配测试使用受控 MCP 应答，未合并成生产环境。 |

复跑用 Java 17。先用同一新的测试标识（例如 `pub41`），分别跑：

```bash
mvn -s .mvn-settings.xml -pl marketing-content-service -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=LocalDraftProviderClasspathTest,MarketingMcpToolsTest,MarketingRpcReferenceConfigurationTest,DepartmentPublicationAuthorityTest,DepartmentPublicationWorkflowTest,DepartmentPublicationDeliveryLedgerTest,XiaohongshuProtocolParserTest,XiaohongshuLoginTransportTest,XiaohongshuHttpsExchangeTest \
  -DlocalDraftRehearsalId=pub41
mvn -s .mvn-settings.xml -pl agent-service -am test -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=SupervisedPublicationLocalRehearsalTest,SupervisedPublicationHttpBoundaryTest,SupervisedPublicationCoordinatorTest,SupervisedPublicationResendTest \
  -DlocalPublicationRehearsalId=pub41
```

这是 4.1 的后端注册和适配验收；不代表实际小红书账号、现场扫码点击、真实发帖或目标 Studio 验收，不勾 4.4 或 5.2。

## OpenSpec 3.6：核对审核所见与渠道接收图

`MarketingDraftWorkflowTest#mcpReceivesTheSameTwoDistinctLabeledImagesShownForReviewInOrder` 用两张不同且原本无标的合成 PNG，从审核服务逐图绘制、重编码和冻结。由签名 HTTP 读取每份真正的审核预览，核对其数据库摘要和防缓存响应；错稿摘要和非本人不得读，有本人但缺审核操作也不得读。再从正式渠道适配器的受控 MCP `publish_content` 入口提取实际暂存文件，逐一比对预览与投递顺序及字节。将其中一张替换为无标原图，或给旧已审稿换成明确拿示意图证明房况的陈述，均无工具调用。

这段证明的是出站内容，不证明平台二次处理或页面最终呈现。当前也未放行未经可信来源、确切版本及用途授权证明的实拍混用（LR-248）；3.6 整项仍需针对这两条验证，不把模拟发帖算作 4.4。

### 成交案例 3.3：固定正文授权与图文终审

- 相同房源权威过户后走图文包，不经过同稿纯文字审批；内部去识别后分别记录逐图权利与有明确定期的正文权利，独立渠道授权人再对确切组合显式确认。签名接口读取的唯一终审回执仅供内部使用。
- 业务拒绝：缺任一许可、错账号、错误预览/换版、经办自批、任一用权过期或撤回；同命令重发不新增审批，另一路命令提交同一组合也不重复写入。
- 只使用隔离合成业务数据。未接外部授权变更主动复查、真实发布准备或首发/扫码恢复/重发，继续保留 3.3 未勾选。

### 成交案例 3.3：发布准备不产生外发

- 原经办人经签名网关复查同一套房同一图文终审；撤回图片或正文用权后，仍保留旧终审记录，但实际准备入口拒绝。换授图片不恢复旧批准，按新用权重新终审才可再准备。
- 验收检视隔离库的计划、发布请求、尝试及 outbox 均为空。到期、换版、错账号、超范围人员、调用方自带用权均不放行。未接真实派发或 Studio 页面。

### 成交案例 3.3：首发前复查的零外发联验

- 同一套房实际过户并完成图文终审。经签名首发入口验证默认关闭，隔离探针的有效许可只记录一笔模拟尝试；重复确认、重新包装请求不能再调用探针发送。
- 两份许可分别缺失/拒绝、过期、外部不可达、核验间隙撤权和首次确认后撤回均阻断；原终审不改，常规计划/请求/尝试/outbox 都是零。真实许可来源、渠道适配、扫码恢复与重发尚未验收。

### 成交案例 3.3：隔离登录恢复

- 同房源签名流程在终审后的原首发明确进入等待登录，未调用发送；拒绝假成功标记、错误账号/命令/尝试、待登录超时、登录状态不匹配、登录核验期间撤权和图片许可不可用。
- 有效模拟登录后只在原尝试记一次模拟发送，等待只消费一次，原首发编号不变；同请求重放不新增发送。真实扫码、渠道发布和重发未验。

### 成交案例 3.3：隔离重发

- 原尝试模拟结果未知时，不凭客户端声明或超时直接重发。经独立探针确认同一尝试确实未发，并且当前两项用权仍有效，才新增一条模拟重发，原尝试及状态不变。
- 等待登录、明确已发、核验不可用或过期、错尝试、核验间撤权、重复新请求均不调用模拟渠道；同一合法重发请求只回同一回执。真实渠道、外部授权核验源仍待接入；不作为目标环境验收。

### 营销 3.1：原工作选中纯文案转换稿送审

- 签名联验用同房真实签约，原在售工作显式另存样板后从原工作清单读到私稿，尚无审核；选准修订并另一次确认后才出现唯一审核回执及现行待审。
- 错主体、跨同房的其他原稿、未确认、错修订或错摘要均拒绝；同码提交及依赖不可用后重试只回原回执。历史在售任务不被改写，未作批准、未发布。
- 只完成原工作的纯文案切片；选图及图文、统一审批视图、交接和真实 Studio 页面仍待接。

### 营销 3.1：从同一原工作提交选中的单张图文

- 原任务另存同房的私有转换稿，选用独立的已保存图片候选并明确送审。真实签名 Marketing 实例按确切图版重算带标预览，发回唯一审核包，独立待审读接口确认处于待去识别；同请求不多写。
- 未确认、跨原稿、跨主体、图版和预览不符均拒绝。纯文案和图文是独立修订路径，不因送审改变批准、发布或旧任务数据。仍缺原工作统一待办、交接及 Studio 页面联验。

### 营销 3.1：原工作统一回看两种待审

- 同一原工作既有纯文案，也有独立选图的单图案。原经办且具审核权者经签名入口同页读取两种仅当前待审的引用；无审核权不可查扩展，同房另一原稿以及其他经纪人不能看。
- 隔离账本模拟图片升版、草稿换版、图文退回与内部确认以及纯文案退回后，旧待审退出数组，纯文案普通状态及历史保留。测试未将夹具写入冒充真实审批；列表不返回素材、退回原因或批准凭据。无 Studio 页面与合格交接验收。

### 首版发布切换到 MQ（4.4）

启动隔离 RocketMQ 5.3.1，并预建读写各一队列的 `bk-marketing-publication-it-*` 测试主题，再以回环地址与测试主题运行 `PUBLICATION_MQ_TEST_TOPIC=… PUBLICATION_MQ_TEST_NAMESRV=127.0.0.1:19876 bash scripts/verification/run-marketing-publication-mq-rehearsal.sh`。受控环境之外不得运行。

联验使用跨进程真实签名 HTTPS/A2A、实际部门授权与批准账本、合成图文审核产物和实际 RocketMQ。确认前读不到消息；确认后返回 `ENQUEUED`，从代理读取同一键、计划摘要和确切审核引用，精确重放和刷新不再次投递。另验结果不明不得返回业务成功，不触发旧渠道登录、扫码或发送。现有 Studio HTTP 保持返回任务视图，调用者要读取业务状态，不把 HTTP 200 解释为入队。此项不是同一房源全链路、真实外发、Studio 浏览器或目标环境验收。

### 站外加工图再上传（3.8）

`POST /marketing/draft-images/library/imports?requestId=<本次请求键>` 走网关签名，仅接收不超过 1 MiB、单边 4096 且总像素不超过 400 万的静态 `image/png`，不收来源、权利、用途等客户端附加字段。服务校验 PNG 后只保留像素解码所需的区块；为上传者新建一条私有 `EXTERNAL_UPLOAD` 素材。原请求按上传者和请求键精确重放；同键改字节或超过单人 32 份上限返回冲突。不同账号即使使用相同请求键和字节，也只读各自的素材。返回的 `image.contentHash` 是实际保存字节的摘要，不是作品来源证据。

`GET /marketing/draft-images/library/imports/{imageUuid}` 与 `GET /marketing/draft-images/library/imports/{imageUuid}/versions/1/{contentHash}` 只给上传者取详情和确切字节。同作者同摘要也不会被归到站内原图；本人素材盘点单列此项，不出现在原作、共享库或衍生作品里，原作者不能读取。首版不提供共享、外发、从此图申请站内衍生或直接纳入营销稿，也不授予接手权。另行核实许可、审核和发布确认不因上传成功而省略。

用原生 MySQL 的隔离制品联验，打开 `BK_PRIVATE_IMAGE_IMPORT_PROBE=1` 并运行 `scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full`。验证同原图字节、含元数据的上传、并发重放、跨账号读取及营销用途拒绝；关停重启 MySQL 后比对原字节与确切上传者，检查未创建站内衍生、用权、审核候选或 MQ 依赖。额外的正常案例消息是对照，不能算成上传素材已发布。标记：`PACKAGED_PRIVATE_IMAGE_IMPORT_AUTH_SCOPE_NO_PROVENANCE_OK`、`PACKAGED_PRIVATE_IMAGE_IMPORT_NATIVE_LEDGER_OK` 及原有 Broker 回执读回。未部署目标环境或验收正式接手。

### 共享图升版的两份发布计划（3.9）

复用上节签名 MQ runner。合成作者与成员的两份方案独立建稿，引用同一作品 UUID；先换图库发布版，再分别登记新版审核。两次旧确认并发拒绝，缺新版审核或借用另一人的原任务不生成投递。在新计划确认前撤回成员该稿的独立营销用权（不是撤共用图），成员无消息；作者确认后实际 Broker 只新增一条新版，消息键、确切稿版、图版及计划摘要一致。重放原确认不增消息，之前已入队的方案回执不变，两份方案房源事实不被图版改写，无登录、扫码或外发。图版与审批由合成夹具准备；未验自动跟版、Studio 浏览器或目标环境。回归标记 `SHARED_IMAGE_MQ_FOLLOWUP_OK`。

**同稿连续升版后的冻结计划**：前两版先后冻结，第三版才允许从第二份冻结计划继续准备；第一份入口拒绝且不写投递。不同经办人按各自计划续办，计划准备不发消息。最终只确认仍持独立用权的作者，实际隔离 Broker 只新增一条第三版消息；另一人撤权后不入队，先前已发回执不变。另用签名列表/H2 查同一修订重复冻结只保留一个任务号，旧索引及无索引计划被更高稿版压过，原回执不改。真实 Broker 回归标记为 `SHARED_IMAGE_MQ_CONSECUTIVE_UPGRADE_OK`。

**未送审工作稿的待办**：用 `BK_SHARED_DRAFT_UPGRADE_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only` 在实际 Gateway、Auth 和 Marketing 制品上验收，使用隔离 H2。只预置合成私稿和图生成成功；原图发布、共享、两人各自选图、保存新版和再次发布均走正式 HTTP。只保存不提示；明确发布 v2 后，作者与共享成员分别按自己原稿的版本和摘要读到同一图 UUID 的新版待办。反复发布、并发读取不加修订，撤共享后成员读不到新版且不能跟版；作者明确跟版及重放只新增一条自己的修订。关停应用后只读重开数据库，核对一次升版记录、历史 v1、原稿房源事实不变，无新增审核或发布计划。标记 `PACKAGED_SHARED_DRAFT_UPGRADE_API_OK` 与 `PACKAGED_SHARED_DRAFT_UPGRADE_LEDGER_OK`。这项不启动 Broker，不替代已确认计划／扫码待恢复、全量自动跟版或 Studio 页面验收。

**图库升版撞上在途审批**：审批决定先进入房源复核，分作者及同店有权成员两种顺序。用签名图库接口明确发布 v2 后，再交付仍有效的原房源结果；旧回调以 `DRAFT_IMAGE_SELECTION_CHANGED` 拒绝，原稿和另一份已完成审批不改，重放不增。两份方案随后须分别跟版、明确重新送审和批准。另在跨进程签名 HTTPS/A2A 同房链路，取到 Listing 真实结果后先触发图库升版并从签名读入口确认 v2，再把原回调交给 Marketing；待审稿不得生成审批，另一旧计划也不能入队。只允许重审重确的新计划入隔离 RocketMQ，一条原消息，匹配新版图、稿及审批。看 `SIGNED_INFLIGHT_IMAGE_APPROVAL_REJECTS_OLD_CALLBACK_OK` 与 `LISTING_MARKETING_ROCKETMQ_JOURNEY_OK`。签名跨进程夹具的图和身份为合成，不代表全量自动跟版、Studio 浏览器或目标环境。

### 3.3 成交案例终审 → RocketMQ

以前置的同一房源签约、独立过户办结与案例图文工作为来源，复用实际 Gateway 签名、内部去识别、逐项用权、独立终审和明确确认。可设置 `PUBLICATION_CASE_MQ_TEST_TOPIC=bk-marketing-publication-it-your-unique-suffix` 和 `PUBLICATION_CASE_MQ_TEST_NAMESRV=127.0.0.1:19876` 运行 `scripts/verification/run-trade-marketing-rehearsal.sh`；必须是独占的空回环测试主题。成功以 `COMPLETED_CASE_ROCKETMQ_ACK_READBACK_OK` 为准。回读消息必须匹配原消息键、回执、终审 ID、冻结图文包与图版，不含过户材料或客户资料。缺少核验、核验失败、撤权、过期、错账号和错包不发；回执未知使用定向模拟，不换键或重发。首版使用真实站内许可台账核验器，站内用权由独立审核员分别登记、撤回。用权证据、角色与交易资料是隔离合成样本；不是目标环境、Studio 浏览器或小红书验收。

### 3.6 带标图审核预览 → RocketMQ 引用

- **在售稿**：两张不同的合成原图经实际渲染和签名预览接口，记录每张带「AI示意图」字节摘要。隔离 Broker 中的 `images` 与审核选择顺序相同，`reviewedImageSha256s` 逐项等于预览 PNG 实际字节的摘要；原图摘要另存，不能替代。把某张带标图替换为未标原图、反转已审顺序、旧批复的文案冒充房况证据，均不增加队列。跨进程同房源流程另测旧图版拒绝和重审后一次入队。
- **成交案例**：签名 HTTP 读取已人工确认的冻结包预览，以实际 PNG 字节核对 MQ 的 `caseRef.previewSha256`。使用新包替代原包、用未标源图替换冻结 PNG，真实代理不收件；当前终审和用权下才确认入队。消息无原图链接和 PNG 字节。
- 使用同一隔离 Broker 下两个互不重复的空主题，向 `scripts/verification/run-marketing-publication-mq-rehearsal.sh` 同时指定 `PUBLICATION_MQ_TEST_TOPIC` 与 `PUBLICATION_MQ_LABEL_TEST_TOPIC` 可跑在售逐图回归；案例沿用上节入口，使用另一个空主题。首版验收到 Broker 确认及消息引用为止，未接外部消费、真实图片混排、小红书或 Studio 浏览器。

### 3.3 同一成交案例换图后的正式 MQ 确认

在签名 Marketing HTTP 与合成同一过户依据下，先为原稿的确切冻结图文登记两份独立许可、终审和预检。保存同稿新修订，选取另一张独立生成并登记的本人图片，冻结新预览。以旧包点原确认，以及把旧终审套进新包，均拒绝且投递尝试、Broker 位点仍为零。对新包另作去识别、正文与图片用权登记及终审，不能混用任一旧许可；经办人明确确认后才得到 `ENQUEUED`，精确重放读取原回执，新请求号不能重复投递。Broker 的同一键回读一条，包含新版稿、图版、预览摘要和新终审；原终审留历史。该验收不接外部渠道、目标 Gateway/Auth 或 Studio 页面；房源办结依据为合成签发，与另行跨进程 Listing 验收独立。

从根目录使用已启动的本机隔离 Broker 与独占空主题复跑（命令参数中的主题每次更换）：

```bash
mvn -pl marketing-content-service -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=TradeMarketingDraftHttpTest#replacementCaseRequiresNewFrozenImageAndFinalReviewBeforeSingleBrokerAck \
  -DreplacementCaseMqRehearsal=true -DpublicationMqTestNamesrv=127.0.0.1:19876 \
  -DpublicationMqTestTopic=bk-marketing-publication-it-replacement-your-unique-suffix test
```

看到 `REPLACEMENT_CASE_ROCKETMQ_ACK_READBACK_OK` 才算运行了真实 Broker 专项；未启用专用参数时，此测试跳过。

### 真实制品核验在售来源

用 `scripts/verification/run-packaged-listing-source-rehearsal.sh` 启动独立的 Gateway、Auth、Customer、Listing、Marketing 真实制品。只播种虚构用户和业主档案，房源由实际登记接口产生，之后在专项公司队列由非管理员审核上架。房源登记重放不重复，原审核回执对后续调价保持不可变。本人把第 1 版调至第 2 版后，从 Marketing 经原生 Dubbo 取得同一房源的新依据；原版本回查冲突，不会自动采用新事实。跨公司访问被拒，同一房源随后由买卖经纪分别手工核对本方合成档案并确认；买卖双方不能代确认，签约重放只保留一个主位。独立签约审核员批准后，Marketing 只读到签约样板，读不到成交。独立过户审核员退回第一版材料，拒绝原材料版本，第二版显式办结后 Marketing 才收到同一房源 v2 的成交依据；跨公司不出结果，私密凭据不进入候选。停服后独立按原 ID 核对本轮两位经纪、两名专项审核员和唯一办结记录。

同一个成交依据可通过真实 Marketing 接口直接建私稿并刷新读回。旧房源版本和非本人被拒，重放不重复，停服后原房源版本、成交依据和草稿摘要均一致。私稿不可发布，也没有伪造原在售稿来路。另将一份确切的合成历史在售稿通过实际 Marketing 接口转换，同样读取本案的过户依据；错误原稿摘要和非本人被拒，原稿反查只出现这一份转换稿。历史在售稿是独立预置的，不证明在售稿的真实保存。用权、独立终审及 MQ 尚未和这笔来源在同一链路验收；不涉及 Studio 或目标环境。

### 同一实际过户来源的转换稿经用权、终审到首版入队

`run-packaged-listing-source-rehearsal.sh --case-mq` 在同一条 Listing v2、合成历史在售稿与 Marketing 转换稿上联验。合成图片从回环 HTTPS 提供，实际 Marketing 生成“AI示意图”并冻结预览；去识别复核不足以发布，另由有该账号分派且不是作者的专项人逐项登记正文、图片许可和终审。错预览、未复核、无分派或本人终审失败。原经办人明确确认才接收 RocketMQ ACK 并返回 `ENQUEUED`；原请求重放同回执，换号或审核员发送均被拒。停服后查原稿、过户依据、冻结图文、两权、终审与原回执，并以独占测试 Broker 的唯一消息核对原键及最小载荷。

这条链没有模拟 Listing 过户或使用占位终审代替业务接口，但原在售稿仍为历史夹具，图片原件与授权证明是合成材料；未验证从真实在售保存入口到入队的整条链，也未接 Studio 页面、目标 MySQL、小红书或真实渠道消费者。

### 实际在售 SAVE 到同房成交入队

`--actual-sale-mq` 模式移除历史原稿夹具：同一房源调价到 v2 后，通过实际 Gateway/Auth/Agent 的 `POST /agent/supervisor/marketing-draft-runs/{runId}/commands` 新建原在售私稿。真实 Auth 执行绑定和 Memory 会话归属通过后，由 Agent 经固定 HTTPS 调用实际 Listing 与 Marketing 的 A2A。重放同号返回同稿、他人读不到、同号换正文冲突。尝试读原结果不送审，停服后独立回读原会话、命令和唯一在售稿，并核对原稿引用及 9600000.01 元的同房快照。

后续同一房源实际过户，实际转换引用上一步原在售稿 ID、修订及摘要，不导入历史稿；后续原经办人明确确认，数据库和实际隔离 RocketMQ 仅有一条原键投递。只在回环服务、H2、Redis 和合成权利材料验收，无 Studio 浏览器、真实图片服务、目标 MySQL 或外部实发。

#### 同一主链切换到原生营销库

`bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-marketing` 复用实际在售 SAVE 至成交入队的入口、服务和断言。沿用 Redis、RocketMQ、JDK 与中文字体要求，另提供已验签的 MySQL 8.4.11 解包目录 `BK_CUTOVER_MYSQL_BASEDIR` 和 `BK_CUTOVER_LIBAIO_DIR`，参见[原生 MySQL 切换演练](listing-marketing-cutover.md#mysql-8411-原生历史库与制品回退)。

本模式只把 Marketing 数据源换成新建的回环 MySQL：从受管清单初始化，不导入原在售稿。应用账号只操作营销库；提交和入队后，先停止应用并重启同一个 MySQL 实例，再由独立只读账号核对原稿、原过户转换、图文用权、终审和回执，Broker 仍按原键只读回一条。Auth、Customer、Listing、Agent 和 Memory 测试库仍用 H2。这不代替旧库升级、目标环境或 Studio 验收，也未接小红书。

`--actual-sale-mq-mysql-listing-marketing` 在同一临时 MySQL 实例并行使用两套隔离数据库：房源服务只写 `bk_listing`，营销服务只写 `bk_marketing`，两个回读账号也分库只读。房源库从空表开始，由同一组实际 API 产生登记、审核、调价、双经纪各自确认、签约和过户。停服并重启 MySQL 后按房源、协作、签约、主位、审批和过户原 ID 检查关联，原价版本轨迹不能被后续转换改变。Auth、Customer、Agent 和 Memory 仍用 H2。

`--actual-sale-mq-mysql-business` 在上面的双库模式中增加原生 `bk_customer`，使用独立应用和只读账号。仅准备合成买卖双方的基础档案，实际核验走签名 HTTP。先核验、再改买方档案，旧证据失效，跨账号查询和签约用旧证据均拒绝；重新核验须产生新 ID，原请求重放仍返回新 ID。重启后比对新旧核验、身份版本、双方签约确认及同一笔过户，MQ 仍按原键读回唯一消息。Auth、Agent 和 Memory 仍用 H2。

`--actual-sale-mq-mysql-auth` 在业务三库之外也让 Auth 使用受管 `bk_auth`。新增的是隔离用合成用户及其专用角色，既有角色或已退休的通用动作不重写、不重新授权。实际 Gateway 登录后，专项审核员先完成终审；全局管理员通过同一个 Gateway 访问 Auth 管理接口并撤销该用户角色（KI-375），原登录会话仍有效但权限版本更新，重放原终审命令也被拒绝。停止应用并重启 MySQL 后，以只读账号核对撤权状态、原事件及审计记录，同房营销仍按队列原键读回。Agent 与 Memory 仍用 H2。

设置 `BK_SALE_MEASURE_AUTH_HEADERS=1` 可用回环转发探针记录管理员和普通经纪撤权请求的头部字节数。探针只保留长度，不保留令牌、签名或正文；默认不开启，默认直连实际 Gateway 到 Auth 的路径不变。Auth 仍拒绝超过 64 KiB 的请求头。

`--actual-sale-mq-mysql-full` 也让 Agent 和 Memory 使用 `bk_agent`、`bk_memory`。与 Auth、Customer、Listing、Marketing 一起，这条链上的六个服务库均来自同一新建回环 MySQL 8.4.11 的受管迁移，各应用单独授权。Agent 流程和 Memory 会话起始为空，原会话与在售稿必须由实际 SAVE 写出；同号重放保持原稿，跨账号读取与同号换正文拒绝。停服并重启 MySQL 后，以分库只读账号核对原 run、session、命令、所有人、房源、原稿及入队回执，Broker 按原键只读回一条。此模式验证持久化和原生会话归属，不代替应用重启后的 HTTP 续接、Studio、目标环境或 RAG 检索质量验收。

#### 应用冷启后的真实 API 续接

`--actual-sale-mq-mysql-cold-api` 先完成上面的六库同房联验，记住原业务会话、Agent run、SAVE 请求、原稿版本和 MQ 回执；再停止并重新启动 Gateway、Auth、Customer、Listing、Marketing、Agent、Memory。MySQL 使用原数据目录冷启，Redis 在本轮不落盘，重启不保留旧缓存。Broker、TLS 转发和合成图夹具保留原实例；没有外发通道。

新进程中重新通过真实 Gateway 登录，但业务会话、run、请求号与正文保持原值。经纪人先读回原稿，再重放原 SAVE 及原发布命令，必须返回同一稿和同一回执；他人不可读，撤权审核员仍不能终审，换内容重放继续拒绝。停下重启后的应用，再独立以只读权限逐库核原记录及 Broker 原键唯一。此步骤是应用正常停启后的续接，不是异常断电、旧版应用回退或目标环境验证。

### 成交案例 3.3：原样退回的图文不能换稿号放行

在六库、实际 Gateway 和独立 RocketMQ 的同房链路上运行 `BK_CASE_FINDINGS_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full`。三份不同的合成冻结包由本稿有权人员分别记录定位线索、证件或交易材料、冒充在售或预约的退回；审批意见及对应预览保持可查，其他用户不能代审。未将这些标记当作自动识别的结果。尝试从结构化接口附加任意正文及过户原件字段均拒绝；未使用真实资料。

只改稿号并再次作私有复核不能取得公开用权。旧制品曾接受新号的原样图文正文用权，候选在同一场景拒绝正文和图片用权（KI-377）。重新选用不同的合成图，经有权账号逐项登记用权、最终图文审查及经办人明示确认后，接口才返回隔离 MQ 入队成功。前三次退回及原样重送版保留原证据，均无授权、终审或发布尝试；使用新稿的真实批准号也不能在旧冻结包入队。数据库重启后的独立只读检查核对原编号；Broker 唯一消息引用最后一张图的确切字节摘要。此处仅验证后端首版 MQ 和单图流程，未验证目标环境、Studio 或外部平台。

### 2.4 / 3.3：普通咨询、正式及临时预约不回流到成交房

以 `BK_CASE_APPOINTMENT_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full` 运行。实际 Gateway、Auth、Customer、Listing 与 MySQL 上，用同一套合成房、两位独立经纪人、一个本人正式咨询及一个本人临时买方，分阶段验证：

- 正常在售与签约待审：两条预约入口各成功一次；另一经纪人不能使用该正式咨询或临时买方来源。
- 签约获批、过户办结：买方搜索及详情不再显示该房；同一有效身份、同一房源版本、现有可复核的咨询/临时买方来源，以新请求登记均返回业务冲突。用旧编号重放只回原预约回执，未增加新的预约；新的普通咨询也返回冲突，不写咨询记录。
- 同一房仍能形成已成交案例，与出售、买方详情及预约不共用资格。停应用并重启临时数据库后，独立读回原一条咨询、原两条正式预约及两条临时预约，核对原编号、房源版本和无额外写入。

普通咨询在旧制品曾因误要求 Agent 运行绑定而 500，候选以原 Gateway 凭据独立核验（KI-378）。本轮验证的是 Listing 买方现查、咨询和预约的后端，未验证成交案例进入同区替代推荐的专用入口、真实前端或目标环境。

### 3.3：从本人成交案例读取当前的同区替代候选

运行 `BK_CASE_ALTERNATIVES_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full`。实际 Gateway、Supervisor、Marketing、Listing 和 MySQL 的回环环境中，以原 Agent 已保存的在售工作、独立完成过户及同房新案例为起点。专用入口按本人会话和案例修订新签请求；只从当前已核实的原房取区，不接受用户传入地区，旧稿摘要冲突，别人的会话拒绝且不区分是否存在（KI-379）。

原成交房仍在挂牌表标为在售，无其他合格房时接口返回空数组而不回到原房。新增审批通过的异区房、同区他人房及同区待审房时仍为空；再正式上架本人的同区另一套房时只返回这套，调价后重新调用得到新版本。DB 重启后校验对照房的独立状态与归属，查询没有创建咨询、正式或临时预约。原合规案例仍按原路径仅入队一次。此处验的是工作台后端候选，不代表预算或户型排序、自动咨询预约、Studio 页面或目标环境。

### 3.3：选中同区在售新房后，咨询和预约绑定新房

运行 `BK_CASE_SELECTION_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full`。用同一套合成已过户房的 Supervisor 候选接口取另一套在售房，保留旧版本；实际调价后再读，取得同一新房的新版。到此查询仍未创建咨询。经纪人明确选中新房后调用既有接口：创建本人正式买方咨询，且重复同号只回原记录；正式、临时预约用旧挂牌版本均冲突，用刚查得的新版本各产生一条有效预约，同号重放不增加。不能把新咨询借给另一套在售房，也不能把正式或临时预约回挂原成交房。

停止应用及重启临时 MySQL 后，独立核对只存在一条主动咨询、对应原请求回执和两条分别为正式、临时的预约。预约编号、主体、目标及 Listing 新版号一致，旧案例房及拒绝路径不产生记录。此为实际网关的隔离后端验收，不增加产品入口，不代表 Studio 页面、真实目标环境或多图发布验收。

### 4.5 确切图版失权的站内签名通知

`PublicationRightsDispositionLedgerTest` 中使用受管表结构的隔离 H2、真实扫描游标、发布用图与许可历史、Ed25519 签发；Auth 以测试替身影响可控时序，收件以验签和按键去重的替身接入，不发送任何外部消息。合成成功发布有两张图：仅失权图进入通知，另一张独立许可覆盖不通知，同部门非接手人亦不通知。首响应丢失后按相同键重试，成功应答才记本地确认；核对方案及版本、图 UUID/版本、站内账号与从实际失权起算的原期限。另在 Auth 查询期间恢复许可，签名前二次检查关闭该事件且不发送。原发布回执不变，不证明部署或真实继任者已接手。

### 4.10 多级衍生成品与独立站内展示许可

`DraftImageLibraryTest#publishedLineageTraversesEachParentAndOnlyItsActualDescendantsLoseUse` 走签名 HTTP 创作、发布和撤回，复用同根两条授权链。对依赖链中的孙级成品使用同一 UUID、版和摘要，以合成的独立用权与成功回执，在真实站内展示台账登记两个目标。创作许可撤回后原通知只按其成品和实际创作者进入待发，不代替营销失权：超过创作许可撤回三天，两个展示仍可读。另撤其中一个目标的最后一份营销许可，其三天期限才起算；未满时仍展示，到期只隐藏该目标且保留历史。重复处置无改写，另一目标的确切图与两份原发布回执不变。

本项验证隔离 H2 的站内台账与真实展示查询方法，通知沿用隔离签名回归。营销用权与发布回执为合成输入，不代表已接入衍生图营销选材、生产展示或外部渠道。

### 4.10 根许可重授后以新父成品再创作

运行 `DraftImageLibraryTest#ancestorRenewalPermitsOnlyNewParentLineageAndKeepsOldDraftAndNotices`。隔离签名 HTTP 先建旧父成品和两个孙级作品（一个未发私稿、一个已发布），撤回根许可后只为两件旧成品排队。根作者重新批准并不恢复旧父；误把旧发布回执指向新父、用新许可搭旧父、以原私稿原地换父，均拒绝。父作者先发布新的独立成品，再对准确父版本另授同用途；孙级作者才可新建本人稿并显式发布。旧撤回重放返回同一事件，通知扫描回卷仍只保留原两条，原成品回执不变，旧私稿仍仅本人可读。此处复用原有业务入口，不自动恢复、不启动真实通知或外部发布。

### 3.3 成交案例两张候选的单图冻结边界

`BK_CASE_DOUBLE_IMAGE_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full`。通过实际 Gateway、Auth、Supervisor/Marketing、隔离 MySQL 和 Broker，先从本次房源的成交事实建立转换稿，再对两张不同合成图分别预览。两个预览可以存在，但同一修订只有一张能冻结。数组、额外图列表或重复候选号返回 400；冻结第一张后以同一修订再冻结第二张返回 409。第二张的预览摘要不能套用第一张的用权或队列确认。对该转换稿，只有选中的单图在独立用权、终审和明确确认后获得 ACK；数据库重启检查该稿只有一包，Broker 对该稿只有原单图消息。另一个独立双图案例单独核对，不计入此稿。检查标记：`PACKAGED_CASE_DOUBLE_IMAGE_PACKET_BOUNDARY_OK`、`PACKAGED_CASE_DOUBLE_IMAGE_NEGATIVE_LEDGER_OK`、`PACKAGED_CASE_MQ_RECEIPT_READBACK_OK`。

这是旧单图路径拒绝误入的验收。正向双图用独立组、终审与 MQ 消息，不借用单图冻结包或回执，也不接真实渠道。

### 3.3 成交双图换一张后的首次入队

在同一隔离营销环境分别跑两次，每轮创建专用主题、使用三张合成图并从真实签约和过户链获取房源依据：

```bash
BK_CASE_DOUBLE_IMAGE_PROBE=1 BK_CASE_GROUP_REPLACEMENT_PROBE=1 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
BK_CASE_DOUBLE_IMAGE_PROBE=1 BK_CASE_GROUP_REPLACEMENT_PROBE=2 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
```

原双图已有独立终审。保留同一逻辑稿、正文和首图，次图用不同的实际合成 PNG，生成新版、独立图组及明确去识别决定。原终审、旧图序、旧过户核验号或任一旧用权不能使用。经有权管理员在站内逐项登记并核实三份新用权，指定的独立审核人读取实际带标预览，持本次真实过户证明做新终审。无经办人明确确认不入队。

模式 1 在首发前换图，应只有新版得到成功回执；模式 2 原版先入队，新版重新审核和明确确认仍不得另投。Broker 分别按原键验证唯一双图消息和原顺序，隔离 MySQL 重启验证新旧终审、两张冻结成品摘要、三个新许可及同一逻辑稿的唯一首发记录。另一个逻辑稿的单图独立验收。MQ 未知回执的代码回归验证：原结果待确认时，换修订或切到单图也不得重领首发。目标环境、Studio、实际发帖和渠道人工重发不在本项后端验收范围。

## 同一房源冷启动 API 复验（2026-12-12）

以 `741f68d` 的源码重建 Gateway、Auth、Listing、Customer、Agent、Memory、Marketing 七个应用包，执行 `scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-cold-api`。运行限回环，MySQL 8.4.11 用 207 项受管迁移，独占空主题实际运行 RocketMQ 5.3.1，第三方发布关闭。

同一套合成房源经登记、真实性上架、负责人调价到 v2；Agent 实际生成同房原稿，真实双经纪各自确认、专项签约审核和过户办结后，用原稿转成交案例，独立用权终审。经办人明确确认后接口返回成功 `ENQUEUED`，`externalPublished=false`。同号原样返回，换号拒绝。冷重启七个应用、MySQL 和无持久化 Redis 后，先实测签名只读依赖恢复（记录一次启动 503），再验证本人同业务会话、原稿及原请求读回；跨账号、改请求正文、撤权旧会话仍拒绝。Broker 本轮不重启，退出前的独立读回按原键、回执 ID、终审与冻结稿版证实独占主题恰有一条。

启动就绪问题见 KI-387；只验证隔离 API 与冷回读，不代替目标试点的接流量、实际前端或整栈回退。前端和小红书不在本轮接口放行条件内。

## 在售稿经真实网关直接入队（2026-12-12）

用 `BK_ONSALE_MQ_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full` 复跑，只允许专用回环 MySQL 与空 RocketMQ 主题。该支路在过户前结束；不使用成交草稿、过户或旧发布夹具冒充在售发布。仍使用同一套合成房源上架、调价至 `listing-v2`，真实 Gateway/Auth/Agent 创建原稿，选择一张隔离合成图、审核确切新修订并生成带标示预览；独立用权人员通过实际接口登记这版稿的精确图片许可。

`PREPARE` 返回待确认后，独立读 Broker 仍为空，才允许经办人发 `PUBLISH`。确认接口返回 `ENQUEUED`，原号重放/刷新同收据，换号不补投；无权账号和错稿版被拒。Broker 按原键只有一条，计划 ID/摘要、审批 ID、原图引用和实际审核预览的 SHA-256 与 API 一致，无外部已发证据。照片与账号为合成样本，未登录/扫码或发到小红书；未部署目标环境，Studio 页面仍未验。

### 在售计划确认前撤权

在同一在售支路另开一次隔离运行，设置 `BK_ONSALE_MQ_PROBE=1 BK_ONSALE_REVOKE_BEFORE_CONFIRM=1`。先核对确切稿版和许可产生待确认计划，Broker 为空。原经办试撤拒绝，独立审核员撤回该计划绑定的唯一图权；原经办才以同一计划明确确认。API 固定返回 `FAILED / PERMISSION_DENIED`，同号重放和刷新保留原计划及失败结果，换新号确认旧计划拒绝。原稿仍为审核通过的同一版，不把用权撤回伪装成稿件被退回。

再次读 Broker 仍为空；MySQL 独立只读核对一条撤权、同一工作流一条拒绝回执、投递尝试为零。不调用平台、不补投；这是隔离后端验收，不代替目标环境验收。

### 本人待办恢复与单独撤销审核权限（1.3）

```bash
BK_DRAFT_APPROVAL_RECOVERY_PROBE=1 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
```

只在回环的完整合成环境执行。经纪人显式提交纯文案，确认当前待办后提交决定；客户端不读取首次响应体。按原号执行 `RECOVER` 和原决定重放必须回同一批准，当前列表不复活。另建一份仍待办的本人稿，经真实 Auth 管理入口仅移除合成经纪角色的审核权限；旧会话和重新登录均仍能读自己的草稿，但不能读审核列表和详情、恢复旧审核或决定新待办。独立只读查询核对 MySQL 重启后只一份批准回执、第二份仍有待办、无发布尝试且 Broker 主题为空。不涉及浏览器 SSE 和正式代办。

以 `PACKAGED_DRAFT_APPROVAL_RECOVERED_AND_REVOKED_AT_GATEWAY_OK` 和重启后的 `PACKAGED_DRAFT_APPROVAL_ONE_DECISION_AND_PENDING_MYSQL_COLD_OK` 为准。

### 手工在售稿退回、修改和重新提交（3.1）

```bash
BK_DRAFT_RETURN_RESUBMIT_PROBE=1 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
```

只在回环合成环境执行，不能与本人审批恢复或发布探针同时开启。同一在售房和本人工作依次保存 v1、明确送审、带理由退回、另存 v2、明确重新送审、批准 v2。保存和改稿不产生待办；空白理由、交叉账号、旧稿号以及新号点击旧审批均不推进。原退回重放仍返回 v1 与原原因，原送审重放不露活按钮，新待办不变；批准只落 v2。隔离 MySQL 重启后 Agent 和 Marketing 台账分别核对两份决定、两份修订、一个通过及零投递，实际试验主题也为空。以 `PACKAGED_MANUAL_DRAFT_RETURN_RESUBMIT_CURRENT_ONLY_OK` 和 `PACKAGED_MANUAL_DRAFT_TWO_REVISIONS_TWO_DECISIONS_MYSQL_COLD_OK` 为判据；不代表实际页面、委派或目标环境验收。

### 3.9 显式跟版的并发与撤权（2026-12-13）

作者及原已获权成员引用同一作品。图库明确发布新版后，各自从原稿发两次独立签名跟版请求。四个请求同时发出，每份稿只追加一版，两次响应同稿同版；撤共享后，成员重放原请求仍被拒绝，不返回新版引用，作者和两份原稿历史不变。待审路径另用签名接口并发跟版，确认旧审核不继承，需重新送审，不跳过已有图版和发布检查。

`BK_SHARED_DRAFT_UPGRADE_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only`；实际 Gateway/Auth/Marketing 隔离调用，关停应用后只读核对两份稿件的原版和唯一后继、房源事实及图版。没有自动批准或发布。参见 `PACKAGED_SHARED_DRAFT_UPGRADE_CONCURRENT_REFRESH_OK`。全量自动跟版、Studio 和扫码链路仍不计入本项已验范围。

## 同一房源在售与成交分别入队

使用本地合成数据、仅回环网卡、独占空主题和隔离 MySQL 8.4。按制品联验的前置准备启动：

```bash
BK_SAME_HOUSE_MQ_PROBE=1 BK_REHEARSAL_HEALTH_SECONDS=150 \
    bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
```

1. 通过实际网关登记、上架和调价，再保存同房在售原稿；核对明确审核、实际带标预览、独立登记的发布用权与冻结计划。仅有准备任务时从 Broker 确认主题仍空；本人明确确认取得 `ENQUEUED`。同键重放回原回执，换键不能补投。
2. 同一房源两名经纪各自确认，签约专项批准，过户专项独立办结。用第 1 步**已入队的确切在售稿修订**另存成交案例，独立登记正文和图片用权、取得本案例终审。明确确认前，按原位点核对只有原在售消息；错身份和未确认不产生第二条。本人确认才获得第二条 `ENQUEUED`，重放不多投。
3. 停应用并重启 MySQL 后，以只读账号复核在售修订、审批、原回执与成交稿来源的绑定，按独立终审核对成交回执。Broker 仍运行，按位点 0、1 读回不同消息键，原在售消息摘要不变，且主题没有第三条。以 `PACKAGED_SAME_HOUSE_SALE_AND_CASE_COLD_LEDGER_OK`、`PACKAGED_SAME_HOUSE_TWO_EXACT_MESSAGES_OK` 和 `PACKAGED_SAME_HOUSE_ORIGINAL_SALE_BYTES_UNCHANGED_OK` 为判据。

本演习不启动业务消费者，不外发，不代替目标环境 API、整栈切换或浏览器验收。


### 手工在售图文稿退回后换图重提（3.1）

以下只启用隔离网关与合成房源，复用首版原稿、图库及审批接口：

```bash
BK_DRAFT_RETURN_RESUBMIT_PROBE=1 BK_DRAFT_IMAGE_RESUBMIT_PROBE=1 \
  BK_REHEARSAL_HEALTH_SECONDS=150 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
```

保存初稿、选图本身均不出待办；明确提交第一张图才冻结 v2、生成一个审核项，并从 HTTP 读取带标 PNG。退回留原理由，显式清除旧选择另存 v3；选第二张仍不出待办，明确重提才冻结 v4。旧请求可读回原决定但不能推进，旧审核按钮不能处理新稿。仅 v4 获内部批准，两次预览按原图版和实际响应摘要区分。

停应用、重启隔离 MySQL 8.4，以只读账号确认同一房源两次送审、两个决定、各自冻结预览和仅 v4 获批。Broker 独占主题在业务结束和冷读后均为空。以 `PACKAGED_MANUAL_IMAGE_DRAFT_RETURN_AND_REPLACE_API_OK` 及 `PACKAGED_MANUAL_IMAGE_DRAFT_TWO_EXACT_PREVIEWS_COLD_OK` 为判据。无 MQ 发布、模型、交接、页面或目标环境验收。


### 本人审核待办到期边界（1.3）

```bash
BK_DRAFT_APPROVAL_EXPIRY_PROBE=1 BK_REHEARSAL_HEALTH_SECONDS=150 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full
```

实际 Gateway/Auth/Agent/Marketing 和隔离 MySQL。通过临时测试启动器替换 Supervisor 既有业务时钟，先正常创建两个不同的本人待办，再对照原始期限的前一毫秒与确切到期时点。不会改已存截止字段、账号、签名使用的时钟或应用制品。过期项新旧会话仍可读原稿和 `APPROVAL_EXPIRED`；列表和详情不再提供可操作项。原送审重放和原号恢复只回过期状态；旧决定按钮和恢复未接收的决定均不执行。另一项仍能读到完全相同的待办。

停应用重启 MySQL，原两条待办记录仍在，旧决定未入账，零人工决定、零批准、零投递尝试；独占 Broker 主题仍为空。判据为 `PACKAGED_DRAFT_EXACT_EXPIRY_GATEWAY_CONTROL_UNCHANGED_OK` 与 `PACKAGED_DRAFT_EXACT_EXPIRY_TWO_ORIGINAL_ITEMS_ZERO_DECISIONS_COLD_OK`。演习只验证本人的真实 API 到期门禁；不接目标环境、不代替 Marketing 独立时钟、页面、SSE、正式代办或第三方渠道验收。

## 站内图片失权满 72 小时的签名详情联验（4.6，2026-12-14）

在同一隔离数据库里，由合成发布人通过既有签名失权详情 API 读取原回执、失权时间和处置截止；同时使用实际的站内展示读取器和处置扫描器。截止前一微秒仍待处理，确切到期只隐藏失权图片；同目标其他账号及同稿未失权图保持可见。详情显示 `IMAGE_REMOVED`，处置依据对应新的展示版本；原使用记录、回执、期限在扫描重放后不变。无展示登记的另一条记录保持 `PENDING`，不冒称已下架。同部门但非发布人不能读取本条详情。

验收用例：`PublicationOnSiteDisplayTest#signedLossDetailAndDueWorkerReconcileTheSameDisplayAndReceipt`。复用既有入口和签名过滤器，无真实前端、发布或外部调用。测试中的展示登记是合成数据，不代表目标环境已有可信展示登记源；4.6 不勾选。

MySQL 复跑：在专用回环网中用 `BK_SITE_SIGNED_LOSS_ONLY=1 bash scripts/verification/run-marketing-handoff-material-mysql.sh`。签名详情与扫描验收标记为 `MARKETING_SITE_SIGNED_LOSS_DISPOSITION_MYSQL_OK`。MySQL 冷启动后比对两条原始发布回执、失权时间、截止和显示处置证据，已下架与未登记待处理仍区分，标记为 `MARKETING_SITE_SIGNED_LOSS_MYSQL_COLD_OK`。

### 前端通过真实网关读取失权详情（2026-12-14）

使用冻结首版的 Auth、Gateway、Marketing 三个制品，在仅回环网络加载刚创建的合成台账。前端原有的 Vite 同源代理和失权客户端发起实际 HTTP 请求，不做响应替身：发布人可读两条原回执、原截止和各自 `IMAGE_REMOVED` / `PENDING` 状态；同门店、同发布权限和同渠道分派的另一经纪人，列表为空、直接取原详情返回 404。测试不是目标环境部署或真实浏览器验收。

在专用回环网络中运行 `scripts/verification/run-marketing-gateway-auth-rehearsal.sh --site-loss`，指定 `BK_SITE_FRONTEND_DIR`（已安装依赖的前端目录）和 `BK_GATEWAY_REHEARSAL_ARTIFACT_ROOT`（制品目录），使用 JDK 17 和 Node 24。成功标记：`FRONTEND_REAL_GATEWAY_SITE_LOSS_OWNER_AND_PEER_OK`。隔离启动按服务就绪顺序执行，短时授权签发只以不存在的条目作只读冷启动探活；正式联验请求不重试，生产超时、鉴权和调度配置均不变。

### 前端在售稿入队与 Broker 对账（2026-12-14）

使用冻结候选 `c654fcf` 的七个 JAR（按首版放行单逐一核对 SHA-256），前端 HTTP 客户端及 Vite 代理取自 `59768cf`。在专用回环网先启动 Auth、Customer、Listing、Gateway，签名只读通过后仅提交一次合成房源登记，原详情可读且隔离 MySQL 恰一条。随后启动独占 RocketMQ、Marketing、Memory、Agent；同一房源继续审核、调价、保存和审核在售稿，计划冻结后独占主题仍为空。

前端实际客户端经 Vite 和 Gateway 以原审批和请求键仅确认一次，返回 `ENQUEUED` 并重新读取得到同一回执；Broker 独立读回恰一条消息，消息键与回执、冻结计划相符。判据：`REGISTRATION_LOCAL_ONE_WRITE_READBACK_OK`、`FRONTEND_ONSALE_EXPLICIT_QUEUE_CONFIRM_OK` 和 `PACKAGED_ONSALE_MQ_ONLY_ONE_MATCHED_MESSAGE_OK`。

在专用回环网用 `BK_ONSALE_MQ_PROBE=1 BK_ONSALE_FRONTEND_DIR=<已安装依赖的前端目录> bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full`，并按发布演习提供隔离 MySQL、Redis 和 RocketMQ。未做浏览器页面点验、目标部署或外部发布，本条不改变 OpenSpec 或首版 API 验收口径。

#### 3.9：已确认但未发送的旧登录等待，图库升版后不得恢复

`bash scripts/verification/run-old-login-image-upgrade-mysql.sh` 使用隔离 MySQL、真实 Agent→Marketing 签名 HTTPS、同组织两个独立申请人与各自冻结审批。受控本地登录端口只让两份旧计划先等待登录，不会连接真实渠道。合成图 v1 保留真实 PNG 摘要，由作者在经验签的本域事务中共享、另存同 UUID v2 并实际调用图库发布；旧两份独立稿依旧保留 v1 和原房源事实。

升版后原 `CHECK_LOGIN` 均须在登录探查、取二维码引用和创建投递尝试之前返回 `PLAN_VERSION_CONFLICT`。旧 `PUBLISH` 原键的等待回执仍原样留账；旧按钮重放仅返回 `COMMAND_RECORDED` 不复活登录等待，恢复拒绝重放仍返回原拒绝；冷启 MySQL 后从真实双域账本核对两组原键、稿版、计划、图库历史及零尝试。不创建新审核/新确认，不接 Broker、真实扫码或外发，不代表全量自动跟版或正式环境验收。
