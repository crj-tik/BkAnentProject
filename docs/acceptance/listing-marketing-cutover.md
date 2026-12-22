# 房源营销切换与回退验收（OpenSpec 5.2）

本清单区分静态清单校验、隔离 MySQL 演练和目标环境验收。通过前一项不代表后一项通过。演练使用合成账号与可追溯的同一房源；4.4 首版只验 MQ 确认，真实渠道另行验收；不能用生产账号或真实发帖代替回归。

## 迁移前

- 记录目标环境、基线提交、待上线提交、五个服务（Auth、Gateway、Agent、Listing、Marketing） 的实际镜像版本、有效配置及数据库版本。用隔离克隆和验证过可还原的备份演练，比例未知的历史数据不得直接填为已审批。
- 先停止发布写入口，关闭 MQ 生产者（`marketing.campaign.publication-mq.enabled`）及旧渠道登录和投递（`marketing.campaign.xiaohongshu.login.enabled` / `marketing.campaign.xiaohongshu.delivery.enabled`），隔离期间关闭失权处置与通知（`marketing.publication-loss.worker-enabled` / `marketing.publication-loss.notices-enabled`）；目标环境配置以实际启动值为准。
- 转记合成样本的房源 ID、旧价流水、送审申请及结果、营销内容 ID/修订/摘要、计划引用及各投递尝试 ID。样本包含旧在售房源、已完成和待审的旧记录、缺确切修订的历史发布资料及一条结果未知尝试；不能用“没有历史数据”的空库替代兼容验收。

## 迁移与重新读取

| 检查点 | 操作 | 通过证据 |
| --- | --- | --- |
| 清单静态校验 | `python3 scripts/deploy/test_init_manifest.py`；分别运行 `bash scripts/deploy/run-init-manifest.sh --mode fresh --dry-run` 和 `--mode upgrade --dry-run` | 版本、用途、目标库、SQL 与检查文件 SHA 正确。此步骤不连接 MySQL。 |
| 空库与旧库升级 | 隔离空库使用 `docker/mysql/compose.init-check.yml`；对旧基线备份克隆用同一受管 runner 的 upgrade 模式，重复执行 upgrade | 真实 MySQL 通过全部适用 schema checks，迁移台账一致；第二次不重放已经应用的 SQL；原记录数量、ID 和关键字段一致。 |
| 历史兼容 | 用升级后的 API 读旧房源、上架和营销历史；使用该用户的原请求精确重放，另用无权账号读取 | 原状态和版本准确；无权限不返回历史。不把旧记录提升为可发布批准；缺少确切已审版本须重新审核和独立确认，旧发布入口不得绕过。 |
| 重启 | 保持数据库和下游渠道替身，依次重启 Listing、Marketing、Agent；刷新同一任务，重放原请求 | 同 ID、版本、金额、结果和回执；已发送数不增加；未确认任务继续等待；结果未知必须人工核对，不能因重启自动重发。 |
| 回退 | 关闭新写入入口和相关调度后，回退应用制品与相匹配的 Auth/Gateway 签发版本；先在隔离克隆验证；保留新增表、历史行和迁移台账 | 旧基线的兼容读取和业务冒烟通过，期间没有投递；重新启用新制品后，核对新旧历史及未知回执均未变化。不能安全运行旧制品时停写并保留数据库，不能以删表或覆盖在线数据库充当回退。 |

执行后记录服务/数据库版本、迁移清单、脱敏的 ID/版本与前后读回对照、每个目标的替身调用次数、重启和回退日志。只运行了静态检查，或只重建了协调器，不得勾选 5.2。变更逻辑见 [LR-197](../logic-rationale.md#lr-197-上架申请审核草稿自审与发布确认各自绑定业务版本)；同房源业务试验见 [5.1 本地联验](listing-marketing-journey.md)。

### 冷启动接流量前检查签名链

Gateway、Auth 与 Agent 的 HTTP 探活只能证明进程活着。用目标测试区合成账号，先经 Gateway 对一个保证不存在的合成营销运行做只读查询。两个隔离账号都得到明确的 `404 DRAFT_WORKFLOW_NOT_FOUND`，才验原稿、越权拒绝和原入队回执。启动窗口的 `503 AUTHORIZATION_UNAVAILABLE` 要单独记录为授权依赖未就绪；不能代替越权结论，也不能自动重放发布。探活后依赖仍不可用应继续停写；不调整业务权限或依靠旧会话。见 [KI-387](../known-issues.md#ki-387-fixed独立试点已验p1-冷启动探活通过不等于-gatewayauth-已可签发)。

### 持久隔离试点实证

2026-12-23（北京时间），在用户批准的独立持久试点使用合成数据、回环端口及独占 RocketMQ 主题，真实运行 Java 17、MySQL 8.4.11、Redis、RocketMQ 5.3.1 和八个应用。基线采用 `56b74b2479c68bb00153df1b2c4a09323f4d534b` 已验证的七个制品，加此前 `099b3261` 试验封签的 Notification 制品（其应用源码相同、内嵌 Common 不同）；并非八件同一提交，也不是早期 `decd957` 的整栈。候选为 `6fbbdf53f924e56aac2de4cc29aaefde1564a2ca`。前端 `4d9d5c6` 与测试改动 `31a7e2a` 的 62 个 `dist` 文件逐项封存一致；未以此声称试点浏览器已实际访问。

1. **原历史和备份**：在基线经真实 Gateway/Auth 生成挂牌、独立审核、精确价格及营销历史。保持原待审、原受理稿与后续回草稿两个版本、缺可证正文权属而退回的原记录。MQ 在试点专用空主题仅为建立真实基线证据短时启用，取得三条原物理消息（包括应用仍保留“结果待核对”的原键）；明确未发送的原键没有物理消息。停机冷备 MySQL、Redis 和 Broker 的原目录，校验压缩包并实际恢复副本，逐文件核对后切入；原数据另行保留。

2. **升级、冷启和回退**：旧清单 284 项、目标清单 286 项；受管升级实际只新增 2930、2940，重复升级不重放，原迁移签名与应用时间不变。新增 Auth 目录两项权限及受管版本事件，不给角色授予新权限；旧授权和历史不改。恢复、升级、冷重启、近版回退和回切期间均经 Gateway/Auth 读取原版、原待审和原回执，并核验无权身份被拒；HTTP 探活不代替签名业务就绪。七域应用账号的业务写实际被 MySQL 拒绝；Auth 保留签名防重放 nonce 写入，必要锁定读不等同业务写，受管 Auth 目录事件另行核对。只更换 Listing、Marketing、Notification 三个有差异的制品，应用切换时另外五个字节相同的进程保持原 PID；没有数据库降级、旧版办理或补投。

3. **回切恢复及收尾**：恢复原应用库权限后，真实本人 SAVE 一份第一版私稿；同键只回原稿，其他身份不能读取。首笔只新增本单草稿及命令证据、一条无权属推断的正文来源记录与一条空的本人会话归属，不新增申请、审批、投递或真实外发。逐项核对旧七域摘要、原三条消息键/回执/位点/字节及迁移账。主链完成恢复、升级、回退和实际首笔 SAVE，但收尾把正常新增行误计为旧历史差异，退出 1；第一份只读补证确认正文来源和三条 Broker 原消息，但仍未区分新会话，退出 1；最后仅用原 MySQL 物理只读证明新会话的原键和归属，再核对只排除该新增行后的旧七域摘要完全相同，退出 0。三次真实结果都保留，不重做首笔业务、迁移或回退。末次结果 SHA-256：`8c41e9ff259b323f7a09b23af9f801fecb4dbb95e311fc4605ef94e9b299062b`。

**边界**：能力默认关闭；回切后的生产者和外部渠道没有开启，ACK 只证明入队，不代表站内展示或外部发布。未部署生产，未验目标浏览器、KI-390 的生产者恢复或 6.9 的新契约发布。本次勾选仅对应 5.2。

### 隔离 MySQL 自动演练

`bash scripts/deploy/check-isolated-mysql-init.sh` 使用本次独立 Compose 项目和空卷，随机生成三个测试口令，不映射宿主端口；完成后只移除该临时项目和卷。它核对初始化日志与整个清单，再重启 MySQL 并确认所有已应用版本仍由原台账验证，不重放 SQL。需要 Docker Engine 与 Compose，GitHub 上见 `Isolated MySQL Initialization`。这只覆盖空库和同库重启，不替代旧库升级、应用回退和目标环境验收。

`bash scripts/deploy/check-isolated-mysql-init.sh 21c57086e1ad7dca02f6a3786604b886fbbc5274` 另起临时项目，从该固定历史版本初始化旧库并写入一条合成草稿；候选版本只应用新增迁移。对照升级和重启前后同一草稿、精确价格、版本内容及原迁移签名和时间戳；没有生产数据，也不代表历史应用制品回退已验证。


[真实旧库升级 CI](https://github.com/crj-tik/BkAnentProject/actions/runs/48263235236) 已验证从 `21c5708` 执行 24 项新增迁移，合成草稿与旧回执前后相同，重启后验证全部 115 条历史台账。没有部署或使用生产数据。

若设置 `BK_INITCHECK_STORE_PROBE=1`，旧库演练在升级后的数据库上，用候选、历史 commit 编译的真实草稿仓储类、再用候选类读取同一草稿，并检查另一用户读不到。目标是验证两个版本的**应用查询代码**能兼容同一数据库，数据库还须在探针前后读回相同历史。在本机无 MySQL 时可只用 H2 验证探针；完整旧应用制品、Gateway/Auth 和目标环境回退仍须另验。


[升库后的查询兼容 CI](https://github.com/crj-tik/BkAnentProject/actions/runs/48264484546) 已在真实隔离 MySQL 依次切换到当前、旧版、当前草稿仓储类，读回同一历史记录，且非所有者无权读。探针前后数据库样本与原迁移回执一致；这是对查询代码的兼容验证，不是整套应用制品回退。

### 隔离应用制品回退演练

隔离 CI 在临时升级卷上额外构建指定基线和当前的 Marketing Spring Boot JAR。以 **当前 → 基线 → 当前** 分别启动三次真实应用上下文，用同一库核对实际 HTTP 健康入口、数据源连通性、原草稿版本／摘要／内容／精确挂牌价及他人不可读取。子进程只从选定的 JAR 加载应用类；关闭真实注册发现和投递，其他服务引用指向本机隔离地址。数据库账号限定旧草稿表，演练明确不做降级 SQL，退出后复比历史证据。本地可用 H2 文件复现进程顺序；MySQL 使用隔离 CI，不用生产数据。

HTTP 健康与仓储本人范围是两项证据，不等同于通过目标 Gateway/Auth 的真实草稿界面、整栈回退、真实通知或渠道验收。

[隔离 MySQL 升级及应用包回退 CI](https://github.com/crj-tik/BkAnentProject/actions/runs/48288266804/job/148248627935) 已在基线之上验证 28 项增量迁移、精确历史读回，以及回退前后两版 Marketing 实际应用包的健康及读范围。该结果仅针对隔离验证，不代替目标环境的发布或全栈回退。

[隔离 MySQL #57](https://github.com/crj-tik/BkAnentProject/actions/runs/48601095069) 对迁移 1910 重跑通过：空库、历史升级、重启及合成中文理由逐字节读回均通过；旧无理由回执保持原格式。#56 失败的是新增读回探针，不是受管迁移的应用；修复 `4f64534` 未更改原迁移文件或校验。未部署目标环境。

### 首版 MQ 回执的冷启动与兼容回退

`bash scripts/verification/run-marketing-mq-cutover.sh` 固定以首个 MQ 改动前的 `decd957` 为旧制品，在一个临时 H2 文件库先保留旧渠道已发回执，再应用原迁移 1960，并写入隔离的 `ENQUEUED` 和 `OUTCOME_UNKNOWN` 样本。启动实际 Marketing Spring Boot 应用包完成「候选 → 旧版 → 候选」三个独立 JVM；核对健康、原请求重放、错误操作者或更改请求拒绝、历史渠道投影、消息键及回执逐字段不变，投递尝试与业务回执都不增加。期间 MQ、外发、处置和通知全部关闭。这里使用合成台账和隔离制品，不是目标 Gateway、Supervisor/Studio 或真实 Broker 重启。

隔离 MySQL 的空库及旧库升级任务也写三种合成回执，对比重启前后的尝试、消息键、回执、状态、外部 ID 及回执 JSON 摘要；仍由原清单校验迁移未重放。MySQL 探针与 H2 制品回退是两份独立证据，不把一个代替另一个。

[隔离 MySQL #63](https://github.com/crj-tik/BkAnentProject/actions/runs/48735100745) 的空库初始化、历史升级与两版应用包只读回退三项均通过；前两项在 MySQL 8.4 验证冷重启，最后一项在 H2 验证实际应用包切换。[全仓 CI #673](https://github.com/crj-tik/BkAnentProject/actions/runs/48735100861) 同一提交通过。未验证目标环境切换或回退时继续写入。

### MySQL 8.4.11 原生历史库与制品回退

`scripts/verification/run-marketing-native-mysql-cutover.sh` 可在只有回环网卡的 Linux 中独立演练，不需要 Docker，也不读已运行的数据库。提供从 [MySQL 官方来源并按官方指纹验签](https://dev.mysql.com/doc/refman/8.4/en/checking-gpg-signature.html) 的 8.4.11 解包目录 `BK_CUTOVER_MYSQL_BASEDIR`、对应已验证 `libaio.so.1` 的目录 `BK_CUTOVER_LIBAIO_DIR`、基线 `decd957` 构建的 `BK_CUTOVER_BASELINE_JAR`，并预编译当前 Marketing Boot JAR。需要 Python 3、OpenSSL、Java 17 和 Maven。

它在新建数据库执行 190 条基线迁移并写一条旧稿、旧发布合成台账，再升级验证只有 1960、1970 新增。重启后 192 条台账均仍已应用且不重放。随后以仅能锁定读取的临时账号运行真实制品「当前 → 基线 → 当前」的原回执重放、无权限查询和旧稿读回；已确认入队、结果未知和旧渠道回执逐项保持原键，不新增投递。启动前实际验证该账号的 UPDATE 被拒绝。以 `MYSQL_8_4_NATIVE_MARKETING_READONLY_ROLLBACK_OK` 为完整通过信号。没有启动 Broker 或外部投递；不代表目标环境整栈实际部署或回退。

### 隔离 RocketMQ 实际进程冷重启验收

在只有回环网卡的隔离 Linux 环境预热 Maven 依赖。使用 Java 17 及本机解包的 RocketMQ 5.3.1，不接已有 Broker、生产者或业务消费者：

```bash
ROCKETMQ_HOME=/path/to/rocketmq-5.3.1 bash scripts/verification/run-marketing-mq-broker-restart.sh
```

从已验同房源 Studio 后端 HTTP 链路分别产生一条正常确认入队及一条已由 Broker 确认、但在测试中丢弃确认的真实消息。先在独占主题核对每条消息的原键、回执 ID、队列位点和正文 SHA-256。发布链进程退出后正常关闭本次 Broker，以**同一数据目录**启动新 Broker 进程；旧主题不重建，无生产者运行。用新的只读探针从同一位置读取；Broker 已启动但主题路由尚未恢复时，只有限等待路由注册，不补建主题。两份前后快照须完全相同，每个主题的最大位点仍是 1，以 `MARKETING_MQ_BROKER_COLD_RESTART_OK` 为准。

测试仅证明隔离 Broker 的同步刷盘和正常冷重启可保留消息。丢确认的应用状态仍是「结果待核对」，读到消息不自动写回账本或补投。未验证非正常宕机、应用随 Broker 一起重启、目标 MySQL、Gateway/Studio 或整栈回退。

**回退只读，禁止让旧代码重新投递。** 回退前关闭发布写入口与两个投递模式；新版队列状态只保留，不降级为旧渠道成功或未知外发，不透给旧版界面当作发帖。回到新制品后才按原键查询/恢复，结果未知不重发；配置恢复前仍须在目标环境验证 Gateway、旧前端、整栈重启及启用顺序。

### 同一在售稿到成交稿链路：历史 Marketing 只读回退

准备 `decd95759fc440807716d710626f7c105e17155a` 构建的 Agent 和 Marketing Boot JAR，目录结构保留各模块的 `target/`。使用 `BK_SALE_ROLLBACK_BASELINE` 指向该目录，沿用六库联验的候选包和隔离依赖，运行：

```bash
bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-rollback
```

脚本默认校验本次构建记录的两个制品 SHA-256；重新从同一提交构建时，可显式传入本次可信构建记录的 `BK_SALE_ROLLBACK_AGENT_SHA256` 和 `BK_SALE_ROLLBACK_MARKETING_SHA256`。候选包与历史制品不能相同。

同一主链先产生真实入队回执，再仅切换 Agent 和 Marketing，保留另外五个服务进程及相同的 MySQL、Redis、Broker。旧制品账号实际授予且仅授予各自单库的 SELECT；禁用投递和业务调度。**历史 Agent 无法启动**：关闭异步仍会更新任务表，MySQL 在启动时拒绝（KI-376）。这时只从独立只读账本查原 Agent run、会话和在售稿，不向旧版授写权限。历史 Marketing 用真实网关读取原成交稿版本和摘要，校验他人不可读；回切后用候选接口读取原 run 和同一稿。 修复后的候选 Agent 还须在同一只读账号且异步关闭时起服，配合旧 Marketing 用网关读同一 run、同一在售稿及成交稿，校验跨账号拒绝；此独立阶段以 `PACKAGED_ROLLBACK_CANDIDATE_AGENT_READONLY_API_OK` 为准。入队回执以原 SQL 台账和 Broker 原键核对，逐阶段对比位点与消息字节摘要；回退或回切期间不调用发布命令。旧 Campaign 的回执查询只读其独立回执表，不是本轮成交 MQ 的回执查询入口。

`PACKAGED_SALE_MARKETING_READONLY_ROLLBACK_AND_AGENT_RESTORED_OK` 仅表示旧 Marketing 和候选回切成功，不表示历史 Agent、目标环境、旧前端或整栈回退通过。

2026-12-12 以 `741f68d` 的七制品重跑本段；兼容性与新版回切通过。四个阶段的原 MQ 键、位点、回执和字节摘要逐项相等，业务查询读到同一在售原稿和成交稿，跨账号仍拒。历史 Agent 仍被只读库拒绝，不放宽授权；此轮回切后只做查询和对账，**没有试写新业务记录**，还不能当作恢复写入、历史 Agent 可启动或目标环境整栈回退证据。

### 回切后的首笔私稿写入

在仅回环的单图回退演习中，显式设置 `BK_SALE_ROLLBACK_RESTORE_WRITE_PROBE=1`。旧制品仍只读、不投递，历史 Agent 仍按 KI-376 不能启动。回切候选后仅恢复业务库写能力，保持 Marketing MQ 生产者和外部渠道关闭、Agent 异步关闭。先确认原稿和原 Broker 快照仍一致，再用真实网关保存一份同房、同过户依据的独立案例私稿。

合格条件：经办人能读且同号重放不新增，他人操作/查询 403；唯一新增的私稿留在第 1 版，无送审、用权、终审或投递。独立只读 MySQL 核对新稿、原入队回执和消息，在库重启后再次读回；Broker 保留原键及唯一消息。只证明隔离环境恢复指定业务写入，不等于生产者重新启用、旧 Agent 可回退或目标环境验收。

2026-12-12 隔离复跑：经办人保存同房新稿，原号重放返回同一版本；异公司账号写和读均 403。受管库仅新增一份私稿、一个版本，前后读回原终审、原入队回执和原消息位点不变，无新增发布。新版运行时关闭生产者；不代表已部署试点。

### 同一 MySQL 的双图入队历史只读回退

沿用上面的历史制品、校验和及隔离依赖，使用两个开关：

```bash
BK_CASE_DOUBLE_IMAGE_PROBE=1 BK_CASE_GROUP_QUEUE_LOSS_PROBE=1 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-rollback
```

先从同案产生两条双图和一条单图真实入队。第一稿的两个原图已失权，第二稿同一图片只因独立撤权才入清单。先用实际网关读回两页。降至历史 Marketing 后，可只读各稿原修订；旧应用的双图清单入口不存在，旧渠道核对清单也不把这三条入队当作外发未知。历史 Agent 仍受 KI-376 限制，保留原账本读取，不补写权限。

候选回切继续使用各自单库的 SELECT 账号，禁用投递与调度；再验原经办人的逐图和分页结果、跨账号拒绝。对比原版、历史版、候选 Agent 配历史 Marketing、候选回切四阶段：MySQL 原回执、逐图引用、授权和终审的有序摘要必须一致，三条 Broker 消息逐条比较原键、回执、位点和字节摘要。以 `PACKAGED_ROLLBACK_GROUP_LOSS_RESTORED_API_OK` 和 `PACKAGED_ROLLBACK_GROUP_HISTORY_AND_BROKER_UNCHANGED_OK` 为准。这个演练不证明目标环境回退、旧 Agent 可用或恢复写入安全。

### 同房源回切后恢复首版 MQ 投递

沿用同一套候选和校验过的历史制品，只在环回运行：

```bash
BK_SALE_ROLLBACK_RESTORE_MQ_PROBE=1 \
  bash scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-rollback
```

准备用同房源、同过户事实的两份独立案例：一份已有入队回执；另一份有自己的冻结预览、两项用权和终审，但不确认。历史制品只读且不启生产者；候选回切后仅恢复本地独占主题的生产者，不启外部登录、外部投递或失权通知。第二稿切换前无投递，旧稿原号回旧回执、另号不补投；第二稿无本人明确确认或使用其他账号不放行，本人确认后恰好新增一条，原键、原位点和原消息摘要不变。由只读库复核两份终审与回执，重启后再查。以 `PACKAGED_ROLLBACK_MQ_OLD_REPLAY_AND_NEW_CONFIRM_OK`、`PACKAGED_ROLLBACK_MQ_TWO_EXACT_MESSAGES_OK` 及重启后的 `PACKAGED_ROLLBACK_MQ_TWO_EXACT_LEDGER_RECEIPTS_OK` 为判据。此演习不等于目标环境验收。

2026-12-13：以 `106b1bf` 的七个候选制品、经散列核对的 `decd957` 历史制品、MySQL 8.4.11 和隔离 RocketMQ 5.3.1 实跑通过。原消息位点 0，回切后新确认位点 1，同号重放及新号重复均未增加消息；停应用重启 MySQL 后两条原样读回。实际外发仍关闭，未部署目标试点。

### 同房双入队的应用冷重启复跑入口

在已完成七服务 JAR 构建的源码树中，用同房参数 `BK_SAME_HOUSE_MQ_PROBE=1` 和回环专用运行器执行 `scripts/verification/run-packaged-listing-source-rehearsal.sh --actual-sale-mq-mysql-full`。切勿复用正式数据库、Redis、Broker 或真实渠道账号。该模式在一套合成房源实际登记、审核、调价后先确认在售入队；双经纪确认、专项签约和独立过户后，成交稿从首次真实入队的在售稿版转换，再获独立用权、终审和确认。

第二阶段重启实际七应用、MySQL 和 Redis，不重启同一隔离 Broker；经 Gateway 读在售原冻结计划、以原键复查两分支，再独立核对唯一主题的两条物理消息、顺序、原键、原回执和两条原消息在重启前后的字节；数据库冷读同时核对历史。冷启后还经真实 Gateway 按成交稿号和确切修订读取唯一原回执，确认和办结后保存的原入队决定完全相同，无权身份不得读出。可选只读浏览器程序通过 `BK_SAME_HOUSE_BROWSER_PROBE` 提供，接收 Gateway 端口、该轮合成口令文件、在售原回执、经 Broker 核对的证据文件和成交结果。浏览器可从确切在售稿版读取原同源转换、核对成交版和第二条 Broker 原回执，不得触发发布或越出隔离网络。

部署仍需真实目标的入口和签发配置、现场测试权限、可还原的历史数据克隆以及独占目标 MQ 主题；冻结候选和匹配回退制品后还需约定停写、回退及实际接流验证窗口。该脚本只给隔离证据，不勾选 5.1 或 5.2。

### 从历史 Agent 源码构建独立只读兼容包

试验使用 `decd95759fc440807716d710626f7c105e17155a` 固定源码，运行 `bash scripts/verification/build-decd957-readonly-compat-agent.sh <隔离空目录> [Maven 参数...]`。只给两个 Agent 启动复位方法加既有异步开关判定；默认运行行为和异步调度开关不变。构建输出新名称、SHA-256 与原源码版本，不覆盖历史封签包，不保留任何部署配置，不作为历史官方制品。

在隔离且七包已封签的 `--actual-sale-mq-mysql-rollback` 演练给出 `BK_SALE_COMPAT_AGENT_JAR`、`BK_SALE_COMPAT_AGENT_SHA256` 和原 `BK_SALE_ROLLBACK_BASELINE`，以及 `BK_SALE_ROLLBACK_RESTORE_MQ_PROBE=1`。旧原包先在单库 SELECT-only 上被拒；才用衍生包与原 Marketing 读取本人既有原稿和独立原待办，旁人拒绝或不见条目，原待办不作决定。回退期以真实 MySQL 原回执和隔离 RocketMQ 的原键、位点及字节核对零新投递；回切后仅合成另一份稿的明确新确认可产生一条新消息。旧 Agent 不获得任何 SQL 写权，旧站外、发布和相关调度关闭。未配置生产/目标路由，不承诺旧版可继续办理，不改 5.2 勾选。目标匹配 Auth/Gateway、旧库克隆、专用主题及批准停写与回退窗口仍必验。

**2026-12-16 隔离实证（北京时间）**：候选使用既有封签 `7977cf3` 的七份应用包（不代表后续 dev-fix 制品）；MySQL 8.4.11 走了 223 项受管迁移，实际基线仍是原 `decd957` 的两个未替换 JAR。兼容 Agent 本轮 SHA-256 为 `3a97c06392a0d4743c622bc571e8e6cf8c31d2c6a6cde834c62495dbc1090f95`。实际原包启动的 UPDATE 被单库 SELECT-only 拒绝；同一权限下衍生包与原 Marketing 起服，通过 Gateway/Auth 查看原在售稿、成交稿和同一原待办，校验其稿版、审核 subject、原截止时间，另一个账号不得取得该事项。回退前、衍生兼容时、新候选只读时与恢复后物理原入队均为同一条；回切后同原键回原收据、不补投，另一份稿明确确认后真实主题从一条增至两条，第一条的键／位置／字节不变。验证标记：`PACKAGED_ROLLBACK_HISTORICAL_AGENT_READONLY_BOOT_BLOCKED`、`PACKAGED_ROLLBACK_HISTORICAL_COMPAT_AGENT_READONLY_API_OK`、`PACKAGED_ROLLBACK_COMPAT_PENDING_ORIGINAL_READ_OK`、`PACKAGED_ROLLBACK_MQ_TWO_EXACT_MESSAGES_OK`。目标环境与旧官方整栈回退均未验。
