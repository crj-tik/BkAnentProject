# 房源营销首版 API 放行单

**当前决定：可交隔离候选，不放行目标。** 这份单子覆盖 `align-listing-marketing-workflows` 的 1.3、3.1、3.9、5.1、5.2。OpenSpec 整项仍是 **25/35**；下表全通过只决定首版 API 能否放行，不自动勾掉完整任务。首版是经办人明确确认、RocketMQ 确认收到、接口返回成功；不接小红书、扫码、真实渠道消费者或 Studio 页面。3.8、4.5、4.6、4.7、4.10 保持未完成并后置，见[完整剩余清单](listing-marketing-mvp-checklist.md)。

## 0. 固定候选和回退范围

- **候选源码**：[c654fcf1058c96ee4dd53f89553bee89eebbf3cf](https://github.com/crj-tik/BkAnentProject/commit/c654fcf1058c96ee4dd53f89553bee89eebbf3cf)，树 `8637358b7cd7d34cca1464c2110cbf9b60f43005`。[Repository Quality Gates #802](https://github.com/crj-tik/BkAnentProject/actions/runs/49106722977) 已通过，该运行没有上传可部署制品。此放行单是后续文档提交，不改候选源码。
- **历史证据**：各次隔离探针的提交是证据入口，不是本次制品清单。5.2 曾以 `684ede9` 七服务与 `decd957` 历史制品组合演练；旧 Marketing 只读通过，旧 Agent 只读启动失败。隔离记录不能替代目标自己的已验证基线、制品散列和回退路径。 本地复核的历史 SHA-256：Marketing `b2b0b3c618437813fb3a47d6ce9152aa6d63ce8e9613d9cf270928c496f64eeb`；Agent `f7e9a8e00e9be55aa1ff89c53b8c8e1cac006aa19755d89fb6b13115a5e2eafb`（**不列入可用只读回退制品**）。
- 以干净的候选 checkout、JDK 17 和仓库 Maven 配置构建。七服务逐一锁定部署所用 JAR 的 SHA-256 或镜像摘要；同时登记目标旧制品、配置版本、迁移台账和可恢复克隆的编号。只允许部署实际核过的摘要，不能用镜像标签、分支名或旧测试日志代替。

```bash
set -e
test "$(git rev-parse HEAD)" = c654fcf1058c96ee4dd53f89553bee89eebbf3cf
test -z "$(git status --porcelain)"
python3 scripts/deploy/test_init_manifest.py
bash scripts/deploy/run-init-manifest.sh --mode upgrade --dry-run
mvn -gs .mvn-settings.xml -s .mvn-settings.xml \
  -pl auth-service,gateway,listing-master-service,marketing-content-service,agent-service,memory-service,customer-service \
  -am -DskipTests clean package
```

先核对每一条命令成功再继续；前四条是源码和清单检查，最后一条只构建。不配置目标地址、不连数据库、不启动服务、不发 MQ。目标执行不能复用隔离脚本的合成签发器或拨钟能力。

**本次构建记录：** 从候选的 Git 源码快照用 JDK 17 和 Maven 本地依赖缓存重新编译打包，未重跑业务用例。七个包已核对 Spring Boot 主入口、应用类与依赖。以下散列仅标识这次本地制品；没有上传到 GitHub Actions，也不代表任意重建的包或目标部署摘要。清单静态核对 215 项、升级 dry-run 和 OpenSpec 严格校验 40 项通过。

| 服务 | 本次隔离构建的可执行 JAR SHA-256 |
| --- | --- |
| auth-service | `6a63b3e7ab29647cadc72f437c3bb4933ae4276e6ce380bad6d029ede3ce2e5d` |
| gateway | `b860bfd1f3c3e27381bb040e73618b2bacf21171c45df8e2b4eb907011c252e5` |
| listing-master-service | `197ef776e3be23fee95c9a15047c7e8428982019447d7c2757beec5eee65d520` |
| marketing-content-service | `475e221ea87d33f992b3d0196a480c516d52df2212a0b9b28adce93678e330fa` |
| agent-service | `8c25cfcca72980657e56bc4e573737ed9e0b9222f2a4e11d01049306973d3654` |
| memory-service | `bfd5f3134d597fa2c0d81b2390454c1cd561aa7d4c9f9d8fa0d045e1aad4bdc4` |
| customer-service | `253f1482a4e5e9cbceaef05ba0f3b58f219343df07e5b0a1df79fe658bbb96a3` |

## 1. 进场条件：缺任何一项不执行目标写入

| 条件 | 合格 | 目前 |
| --- | --- | --- |
| 入口和安排 | 已授权的隔离目标 Gateway/Auth、部署和只读回查访问；明确执行人、停写窗口、恢复人；候选和实际回退制品分别锁摘要。 | 未核实 |
| 合成样本和权限 | 一套合成房、两名买卖方经纪各自确认、第三名跨店经纪作对照。真实性、签约、过户各用自己的业务队列；案例用权须是独立站内审核员。切换人员仅有运维权限。 | 隔离已有，目标映射未核实 |
| 渠道、存储和回退 | 可恢复的隔离 MySQL 克隆；一个独占空 RocketMQ 主题，仅允许受控生产者和只读核对，无业务消费者。预登记本地合成渠道账号，独立分派原经办 `PUBLISH`、审核员 `RIGHTS_REVIEW`，均匹配当前部门与绑定版本。 | 未核实 |

审核员绑定专项业务，不绑定某套房；有公司审核范围不等于有营销部门账号分派。权限名与正常请求见[试点接口与权限细则](listing-marketing-mvp-checklist.md#目标环境首版最小权限与接口验收)和[接口契约](../studio-v2-api.md#成交案例终审后的首版发布入队)。不使用真实身份、证件、图片、凭据或外部登录。

## 2. 按顺序验收：记录同一轮编号和每项证据

| 顺序 | 执行与通过判据 | 既有隔离证据 |
| --- | --- | --- |
| 0. 停写与只读就绪 | 关闭写入口及 MQ 生产者、外部渠道、失权处置和通知。记录历史稿版、原回执、原键和结果未知项。按受管清单升级克隆，重复执行不重放既有迁移。启动七服务后，探活之外还要用两名已登录的合成账号，各经 Gateway 执行 `GET /agent/supervisor/marketing-draft-runs/{不存在的合成运行号}`，签名业务读均返回 `404 DRAFT_WORKFLOW_NOT_FOUND`。`503 AUTHORIZATION_UNAVAILABLE` 不是权限拒绝，继续停写。再读回原稿、旧回执和拒绝对照。 | [切换验收与只读就绪](listing-marketing-cutover.md#冷启动接流量前检查签名链) |
| 1. 审核待办（1.3） | 仅开放隔离验收写。建立两条待办，经 `GET /agent/studio/v1/marketing-draft-approvals` 核对本人列表；原号恢复原决定且不增加决定。另验撤权后新旧会话不能处理；到期使用服务自然截止，不改制品时钟或正式有效期。过期项仍可读原稿，但旧按钮与原号不能办结，另一条有效待办不受影响。保留新旧会话、原请求和决定 ID。 | [撤权和恢复](listing-marketing-journey.md#本人待办恢复与单独撤销审核权限13)；[到期](listing-marketing-journey.md#本人审核待办到期边界13) |
| 2. 手工草稿（3.1） | 保存、选图不出待办；明确提交才按确切房源、稿版和带标预览生成一个待办。退回后换图，保存仍不出待办，明确重提才出一个；原拒绝保留，旧按钮不能批新版。读回两次预览摘要，仅新版可批准。 | [真实网关退回换图](listing-marketing-journey.md#手工在售图文稿退回后换图重提31) |
| 3. 手动跟版（3.9） | 作者和已获权成员在各自稿点两次跟版，每稿仅多一版；撤共享后成员重放仍拒绝。旧图审批、旧计划或旧确认不能放行新版；新版重新送审并明确确认。前三项不应产生任何 MQ。 | [跟版并发与撤权](listing-marketing-journey.md#39-显式跟版的并发与撤权2026-12-13) |
| 4. 同房两路入队（5.1） | 只向通过检查的独占主题启用试点生产者。上架、调价后准备在售稿，确认前主题为空，原经办明确确认后为第一条。双经纪各自确认、专项签约批准、独立过户办结；从准确的已入队在售稿修订另存成交案例，分别登记正文/图权和独立终审。成交确认前仍一条，原经办明确确认后恰好两条。两次都要返回业务成功、`ENQUEUED`、原消息键和回执、`externalPublished=false`；按原键核对数据库和 Broker 位点/正文摘要，确切重放不增条，另号不能补投。负例用独立未发草稿，避免复用已成功的幂等响应。 | [同房分别入队](listing-marketing-journey.md#同一房源在售与成交分别入队) |
| 5. 冷重启、回退、回切（5.2） | 再次停写停投。冷启后重过签名读就绪，原回执和两条 MQ 原键/位点/摘要不变。仅用实际验证通过的目标旧制品做只读：旧 Agent 若不兼容，保留停写，使用已验证的只读路径，**不能**给旧 Agent 加写权或说整栈回退成功。回到候选先复核原数据，再分别恢复写入和隔离投递；原号仍回原回执，不新增。第二轮回切探针使用另一个隔离主题/克隆或单独基线：新独立批准的合成稿，经过本人确认才新增一条，单独对账，不污染第 4 步恰好两条的证据。缺目标回退路径实测，本项不通过。 | [同房回切恢复入队](listing-marketing-cutover.md#同房源回切后恢复首版-mq-投递) |

**失败即停**：签名链没就绪、摘要不符、越权通过、同键多条、冷读不一致或结果未知，立即关闭隔离投递、保留原 DB/台账及 MQ 原键；不换号、不补投、不反向执行 SQL、不改消息状态。结果未知按 `QUEUE_OUTCOME_UNKNOWN` 查原键并人工对账，不能作为成功。如果不能安全启用旧制品，保持停写和只读，记录实际可用路径，待授权后再恢复。不能以 HTTP 200、健康检查、文档通过或规范校验代替上述证据。

### 锁定候选的入队与回切复验（2026-12-13）

本轮运行的是上表七个已核对 SHA-256 的 `c654fcf` 制品；脚本、迁移和接口均取自该源码快照。两轮分别用临时合成库、不同的独占空主题和仅回环网络，未接生产、外部渠道或业务消费者。仍按第 2 节记录目标环境结果，不能用下表代签。

| 验收项 | 本轮实测证据 |
| --- | --- |
| 5.1 同房两路入队 | 先在售，双经纪各自确认，经签约审核和过户办结后另存成交稿。两份稿均由原经办确认，Broker 总数恰好两条；在售原位点与消息摘要不变，MySQL 冷重启按原稿版和两个原回执读回。判据：`PACKAGED_SAME_HOUSE_TWO_EXACT_MESSAGES_OK`、`PACKAGED_SAME_HOUSE_ORIGINAL_SALE_BYTES_UNCHANGED_OK`、`PACKAGED_SAME_HOUSE_SALE_AND_CASE_COLD_LEDGER_OK`。 |
| 5.2 只读回退及回切 | 历史 Marketing 只读兼容；历史 Agent 因写尝试未能只读启动，保留拒绝，不加写权。候选 Agent 关闭异步时可只读启动。切回候选后，原稿重放返回原回执，另号不补投；第二稿经独立终审和本人确认才新增一条，原消息的位点和摘要不变。停应用重启 MySQL 后，按原键读回两份回执。判据：`PACKAGED_ROLLBACK_MQ_OLD_REPLAY_AND_NEW_CONFIRM_OK`、`PACKAGED_ROLLBACK_MQ_TWO_EXACT_MESSAGES_OK`、`PACKAGED_ROLLBACK_MQ_TWO_EXACT_LEDGER_RECEIPTS_OK`。 |

### 本轮留证字段

`轮次 / 环境 / 候选及回退摘要 / 克隆和迁移台账 / 专用主题 / 步骤 / 合成角色与范围 / requestId / 房源与稿版 / 预览摘要 / decisionId / receiptId / queueMessageKey / Broker 位点和只读查询结果 / 冷读结果 / 执行与复核人 / 放行或保持停写`。只留脱敏字段，不贴授权头、凭据或业务原件。

**本次未访问、停写或部署目标环境。** 无已核实的目标入口和可用窗口，首版目标放行结论仍为未通过；既有隔离证据可用，不必重新搭建一套相同隔离环境。
