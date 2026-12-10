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

## Studio 待补验：原目标跟版

- 通过 Gateway 读取 `GET /marketing/publication/image-updates`。这不是自动授权：只展示当前发布人有权且仍可跟版的目标。以返回的 `taskId` 关联原目标，不以房源 ID 或图 UUID 猜账号。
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

## 同一房源签约→过户→样板／案例（本地两进程）

与上述投递演练分开。本测试让两个 JVM 各持独立 H2；Listing 的初始在售房源是合成夹具，之后签约登记、批准、过户材料提交及办结走 Listing 真实签名业务控制器。Marketing 的真实候选客户端把其签名 DTO 经回环测试桥交给 Listing 真正的 RPC 实现，后者检查签名并按数据库当前事实返回。测试桥替代 Dubbo 传输，不伪造查询结果；人员身份是合成的，未连接生产 Auth、Gateway、Studio 页面、对象存储或渠道。

| 检查时点 | 验收结果 |
| --- | --- |
| 签约尚待审核 | 同一房源可作在售候选，尚无样板 |
| 签约已审批 | 该套房仍登记为 `ON_SALE`，新在售候选不再出现，旧在售点查拒绝；原经纪人可选签约样板，另一用户看不到 |
| 实际过户确认 | 权威成交事实带真实写入的业务时间，同一房源只允许案例；旧样板的新请求被拒；响应不返回过户材料 |
| Marketing 刷新与重试 | 同一私有稿能新建案例修订；准确重放和历史 GET 返回原样板，现版 GET 返回案例，只写两个版本，不生成发布批准 |

用同一脚本在本地或仓库质量门槛复跑。脚本使用本次独立 ID 导出 Listing fixture classpath，在同一 Maven reactor 的 Marketing 步骤执行两 JVM 联验；必须出现用例实际通过的标记，缺 fixture 或用例没跑都会失败。退出自动清理本次文件，不占外网端口。

```bash
bash scripts/verification/run-trade-marketing-rehearsal.sh -s .mvn-settings.xml
```

基线的负例使用合成签名请求，证明 Listing 拒绝失效测试签名；同一正常签名点查随后成功。CI 中「Rehearse signing, transfer, and Marketing together」只在常规编译/测试之后运行，不使用生产凭据或渠道。
该用例默认不启动子进程。测试 JVM 动态端口仅绑定 127.0.0.1，结束销毁子进程，使用合成数据和测试签名。不以本结果代替实际登录、真实 Dubbo／网关连线、目标环境迁移回退或渠道发布。


## 同一买方与房源：实看 → 签约发起及批准 → 过户退回、补件并办结

正式买方的 Customer 签名入口将本人已核验咨询交给实际 Listing 客户端。两个 JVM 各用独立 H2，走 Dubbo TCP 及 `fastjson2ctor`，不改造业务答复。签约不预建：先写入并回读逐套实看，取得买方、房源与实际时间，再用获授权的签名入口为该买方与房源发起签约并审批。批准的准确毫秒及以后返回 409，整单不新增。对同一签约提交过户材料 v1、退回、拒绝用 v1 办结，再补交 v2 并确认，核对唯一办结回执关联原签约和当前材料。过户后可补录早前同房源的实际带看，同时保留另套房源。停止 Listing 进程后，按同一请求和 GET 仍读原行程和逐套数据，新登记返回 503 且不落库。

```bash
bash scripts/verification/run-actual-viewing-dubbo-rehearsal.sh -s .mvn-settings.xml
```

脚本从同一次 Maven reactor 获取独立 classpath，要求 `ACTUAL_VIEWING_DUBBO_REHEARSAL_OK`；只用 IPv6 回环临时端口、测试签名和合成数据。这条验收独立于上面的 Marketing 联验，尚不是同一客户、经纪人和营销稿三方的目标环境验收，也没有验证真实 Gateway、Nacos、MySQL 或 Studio。

同一脚本还须输出 `TEMPORARY_ACTUAL_VIEWING_DUBBO_REHEARSAL_OK`，即客户域临时买方的**无咨询实看**经过原生 Dubbo 调用独立 Listing 权威，使用第二套隔离夹具。已覆盖错误房源读取范围、旧版本、待审登记、批准时点整单拒绝、过户后早前补录、房源停止后原回执与详情。没有创建正式档案、咨询、预约或营销稿；目标环境与补证关联不在这条联验内。
