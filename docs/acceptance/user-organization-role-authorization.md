# 用户、组织与角色授权开发验收手册

适用于当前没有前端工程的开发环境。浏览器交互专项暂缓；Auth、Gateway、Agent、组织和业务归属验收均使用实际 HTTP API。执行记录需注明代码提交、镜像版本、迁移清单版本和日期，不能把源码或 Mock 测试结果写成容器验收。

## 配置位置

版本化授权开关必须同时在根目录被忽略的 `.env`、`docker-compose.yml` 对应服务环境和 Nacos Data ID 中一致：

| 能力 | `.env` | Compose 服务 | Nacos 配置 |
| --- | --- | --- | --- |
| Auth 版本化鉴权 | `AUTH_AUTHORIZATION_ENABLED` | `auth-service` | `nacos/auth-service.yaml` 的 `auth.authorization.enabled` |
| Gateway 请求签名 | `GATEWAY_AUTHORIZATION_ENABLED` | `gateway` | `nacos/gateway.yaml` 的 `gateway.authorization.enabled` |
| Agent 请求级授权上下文 | `AGENT_AUTHORIZATION_ENABLED` | `agent-service` | `nacos/agent-service.yaml` 的 `agent.authorization.enabled` |
| 显式登记的 A2A 基础能力 | `AGENT_AUTHORIZATION_BASELINE_CAPABILITIES` | `agent-service` | `nacos/agent-service.yaml` 的 `agent.authorization.baseline-capabilities` |
| Auth Redis writer | `AUTH_AUTHORIZATION_REDIS_ENABLED`、`AUTHZ_REDIS_WRITER_CONFIGURED`、`AUTHZ_REDIS_WRITER_PASSWORD` | `auth-service` | `nacos/auth-service.yaml` 的 `auth.authorization.redis` |
| Agent Redis reader | `AUTHZ_REDIS_READER_CONFIGURED`、`AUTHZ_REDIS_READER_PASSWORD` | `agent-service` | `nacos/agent-service.yaml` 的 `agent.authorization.redis` |

ACL 凭据只保存在本机 `.env`/密钥文件；不得打印、提交或放进命令行参数。Auth 与 Agent 使用不同的 Redis ACL 用户和密码。Auth、Gateway、Agent 公钥、受信调用方和精确 operation 登记分别核对 `nacos/auth-service.yaml`、`nacos/gateway.yaml`、`nacos/agent-service.yaml` 及 `.secrets/service-identities/public-keys.env`。

## WSL 开发栈准备

从 Windows PowerShell 在项目根目录调用 WSL Ubuntu。先预览受管迁移和全部校验和：

```powershell
wsl.exe -d Ubuntu -- bash -lc "cd /mnt/d/project/BkAnentProject && ./scripts/deploy/apply-migrations.sh --dry-run"
```

检查输出只包含预期的 manifest upgrade 项后，应用 forward-only 迁移。不得删除 Docker 数据卷：

```powershell
wsl.exe -d Ubuntu -- bash -lc "cd /mnt/d/project/BkAnentProject && ./scripts/deploy/apply-migrations.sh --yes"
```

本变更的迁移为 manifest 顺序 720–800，涵盖 Auth 组织、角色分类、预备管理员角色、成员有效期/outbox、角色授权切换策略、Customer/Listing/Marketing user owner 和通知幂等键。历史 owner 账本只有在逐条证据复核后才允许应用；空值或冲突不自动补负责人。

启动最小验收依赖并检查容器状态：

```powershell
wsl.exe -d Ubuntu -- bash -lc "cd /mnt/d/project/BkAnentProject && docker compose --profile minimal up -d auth-service gateway agent-service"
wsl.exe -d Ubuntu -- bash -lc "cd /mnt/d/project/BkAnentProject && docker compose ps"
```

Auth、Gateway、Agent、MySQL、Redis、Nacos 和 RocketMQ 的 readiness 都需为健康状态；任何容器异常应先记录具体服务及日志错误，再决定修复，不删除卷或执行全局 prune。

## API 验收

1. 需要时先执行 `python3 scripts/acceptance/bootstrap-auth-organizations.py --apply-development`。脚本只访问本机 Gateway，创建一家公司、门店、运营部门、门店经纪人与运营职能用户；两种样例角色都不授予受限权限。只读 Listing A2A 与平台经营 A2A 的入口分别由精确的 `a2a:listing-agent`、`a2a:platform-operations-agent` 配置为基础能力；运行时仍以 `listing.read`、`agent.chat.use` 绑定签名动作，平台经营的具体受限能力另行检查权限码。下游继续核验 actor、run、资源归属和数据范围。已有非预期权限或数据冲突会停止，不覆盖账户。凭据仅写入被忽略的 `.env`，不会输出。
2. 从 Windows PowerShell 项目根目录执行下方脚本。它使用 `.env` 中的管理员、经纪人和运营验收账号，通过真实 Gateway API 验证两用户登录、`/auth/me`、角色和组织关系、refresh 轮换/重放拒绝、本人资源读取、跨用户身份替换拒绝、受限操作拒绝及匿名伪造头拒绝；默认还会运行只读 Graph 场景。

```powershell
wsl.exe -d Ubuntu -- bash -lc "cd /mnt/d/project/BkAnentProject && python3 scripts/acceptance/user-organization-role-api-smoke.py"
```

Graph 场景会调用已配置的模型服务，只要求以 `a2a:listing-agent` 分别查询浦东和徐汇房源，不执行创建、修改、发布或发送；它在请求 `context` 和普通文本中放入伪造的 userId/brokerId，检查实际调用仍绑定登录用户，并要求持久化 run 状态包含至少两次 listing subAgent 调用。脚本不输出密码、token 或完整业务响应。调试纯 Auth/组织/基础 Agent API 时可附加 `--auth-only`，该模式不算完成 Graph 验收。

首次 Graph 请求无需预建 Memory session：已认证的当前 owner 查询不存在的 session 会得到空结果，Agent 随后建立本人会话；已有 session 继续严格核对持久 owner。该流程一并验证首次运行绑定和多次 subAgent 调用。

3. 开发环境可使用 `wsl.exe -d Ubuntu -- bash -lc "cd /mnt/d/project/BkAnentProject && python3 scripts/acceptance/auth-role-cutover-api-smoke.py"` 在下述离线迁移完成并核实策略为 1 后，核验当前显式管理员、最后管理员保护、30 秒 freshness 和成员迁移版本/outbox。该脚本不迁移管理员、不写 role-only 策略；其临时撤销和恢复及组织变更仍仅允许在明确获准的隔离验收环境。只有实际完成的 API/数据库/容器证据可以计入验收；源码检查或 Mock 测试不能替代运行验收。

### 纯角色正式切换前置（2026-12-23 已确认）

- 正式 Auth 需要 `AUTH_AUTHORIZATION_ENABLED=true`、受管策略行 `role_only_mode=1` 和至少一个真实在效管理员；任一缺失则拒绝启动，运行期不会因模式回退恢复旧扩权。新版 Auth 的应用、Compose、Nacos 和 `.env.example` 使用相同的 true 模板；已有私有 `.env` 或发布配置的显式 false 不会被覆盖。不要在未对账目标直接启动，也不要仅改开关或手工改策略行跳过迁移。核对原 Auth 签发私钥与公钥/key ID、每个受信调用方的签名公钥和精准 operation/audience、受控 Redis 及令牌吊销。Agent、Gateway、其他消费端与授权 Redis 的独立开关、业务角色、组织范围和数据卷均不随本动作改变。
- 先在明确获准目标停 Auth/业务写入并备份。旧 Auth 正常签发短期管理员凭据（禁止把凭据放命令行/日志），确认目录、显式管理员角色和有效旧人员账。保留现有 Auth/Dubbo 签名、权限版本和存储配置，并明确使用共享 Redis 凭据吊销源（`auth.token.revocation.provider=redis`）及禁用随机令牌签发密钥（`auth.token.allow-random-secret=false`）；内存吊销状态不能跨进程作为迁移凭据依据。仅单次执行新版 Auth Boot Jar 的 `auth-role-cutover-offline` profile，同时明确传入 `--spring.main.web-application-type=none --dubbo.provider.export=false --dubbo.registry.address=N/A --dubbo.application.qos-enable=false --spring.cloud.nacos.discovery.enabled=false --spring.cloud.nacos.config.enabled=false --spring.cloud.service-registry.auto-registration.enabled=false`。不要给它配置 HTTP、Dubbo 或对外注册入口。
- stdin 私下提供 `mode=plan` 和原管理员 `accessToken`。计划不提交数据库变化，只输出原有效权限及建议的常规显式权限（不含独立专项），以供逐人核准。再次运行 `mode=apply` 的 stdin 同时带现有短凭据、计划中按顺序明确核准的 `legacyAdministratorIds` 与明确的角色 `permissionCodes`；不允许把目录整体当模板同步给管理员。任一人员缺失、未经批准的权限差异、专项变相永久授权或最后管理员缺失都会拒绝并回滚。真实成功后核实审计、权限版本/outbox 和策略，再关闭维护进程、启动正式制品；不要只依据配置名字判通过。
- 兼容回退只用验证尊重策略 1 的 Auth 制品，保留策略、显式授权、审计、版本和 outbox；不要回退到会扩权的 0，也不要把只读快照说成实际生产切换。受控动作不是上线。本说明不替旧 change 同步它的 RAG 或代理规范。

历史 owner 回填通过 `scripts/migrations/apply-user-owner-ledger.sql` 手动执行；仅允许已由管理员复核且状态为 `VERIFIED` 的逐记录账本项进入回填。执行前暂停对应业务写入并备份，执行后运行 `scripts/migrations/report-user-owner-state.sql`。回退只更换已验证兼容的服务版本，保留原业务记录、owner、brokerId 和迁移账本。`scripts/migrations/rollback-user-owner-ledger.sql` 仅做只读对账，列出归属、映射或记录形状发生变化的条目；不会清除 UCID 或修改任何一行。

没有配置可验证的 brokerId/员工映射时，不创建或猜测它；业务私有资源写入应拒绝。浏览器 fetch/SSE、token 存储和多标签页行为待前端工程建立后单独验收，详见 [Auth 与组织前端需求](../auth-frontend-requirements.md)。

## 2026-11-12 开发环境验收记录

本轮在 WSL Ubuntu 的开发 Compose 栈执行；没有删除或重建任何持久数据卷。应用镜像为 `bk-anent-services:0af714bca7ee1d41eee7b2151105e37ba700a24a`。

- 数据库：manifest 720–800 在开发库重复执行均显示 `Verified previously applied`。另用只挂载 tmpfs 的隔离 MySQL 从空库执行完整 fresh manifest，fresh 重放和 upgrade 重放均通过；Auth 用户、权限目录、角色、组织及授权迁移计数在重放前后保持 `2:185:4:0:19`。
- 归属账本：隔离空库验证唯一映射 apply/repeat、回退/repeat、回退时保留并发变更行，以及同一 broker 对应多个候选用户时 fail-closed。夹具只存在于临时 MySQL tmpfs。
- Nacos：`config-init` 发布并读回 12 个服务 Data ID；Auth、Gateway、Agent 和各消费服务配置均通过校验。
- 管理员切换：开发库两名管理员的旧权限与预备 `PLATFORM_ADMIN` 角色逐项对账，125 项受限权限无缺口；两人切换到显式角色后启用 role-only。移除最后一名有效管理员的请求返回 409，管理员能力保留。
- 刷新与组织：撤销验收运营角色的临时 `business.kpi.read.all` 授权后，Gateway 受限 API 在 **0.28 秒**内拒绝；经纪人主归属从门店调往运营部门再恢复，两个变更都递增授权版本并生成 outbox 事件，最终门店归属已恢复。
- 完整 API：两个非管理员样例账号通过登录、`/auth/me`、刷新轮换/重放拒绝、本人资源范围、跨用户身份替换拒绝、受限操作拒绝及匿名伪造头拒绝。首次 Graph run 成功，两次实际 `a2a:listing-agent` 调用均绑定入口登录 actor；prompt/context 中的伪造 `userId`/`brokerId` 没有替换身份。role-only 切换后再次验收仍通过。
- Maven：全量 `package` 为 19 个模块成功，360 个测试套件 / 4104 项，失败和错误均为 0，28 项外部依赖测试跳过。之后 `memory-service -am test` 定向回归通过；容器重建后的 Graph API 通过。

### 尚未切换的历史私有数据

2026-11-12 对开发库做只读逐行核查：`customer_profile` 3 条、`customer_listing_inquiry` 1 条、`listing_info` 3 条的 `owner_user_id` 均为空；Customer、Listing、Marketing 迁移账本均为 0 条。Auth 当前唯一经纪人映射是 `BROKER:1→userId=1`，审计记录显示由 userId=2 于 **2026-11-06 16:15:13.419565（UTC+08:00）**登记。Customer 档案 1、2 的 `created_at` 为 2026-11-06 12:34:59，早于映射登记约 3 小时 40 分；Customer 档案 3、咨询 1 及房源 1–3 写入于 2026-11-09 映射登记之后。其余五条仍需逐条 owner 账本复核，不能仅凭 brokerId 批量改写。相关记录的 `source_channel` 或标题标明 E2E；表中没有 `created_by`/请求 ID，无法从当前表还原具体写入账号或 API 请求。依赖 owner 的私有访问与 Customer 提醒仍对空 owner 拒绝/跳过；逐域数据对账和切换仍是本 change 唯一未完成任务 4.5。浏览器专项仍按前端需求单冻结。


## 2026-12-23 任务 4.5：隔离真实联验

R8 在受控独立环境完成，实际退出码 **0**，MySQL 8.4.11 的 **294 项受管迁移**通过（含 3010、3020）；七个本地服务进程（包括真实 Gateway）使用隔离合成数据，MySQL 和 Redis 两阶段均正常停止。完整 Auth/Common 回归 **536 通过**（Auth 310、Common 226），另 Listing/Customer **31**、Marketing **20** 个定向用例，全体均无失败及跳过；未重复累计先前 108 项 Auth 子集。

| 链路 | 实际证据 |
| --- | --- |
| 原版与数据核对 | Gateway 上核对 Customer 档案、跟进、咨询、收藏和原委托读，Listing 本人私有与在售原件，Marketing 实际原内容与冻结计划。使用可核来源的 5 条隔离历史回填，3 条未知不归属，第二次零写；原业务 BROKER 与有意义的业务编号保留。 |
| 纯角色 Auth | 切换前，新正式 Auth 在实际策略 0 时拒绝启动。核对两位原合成管理员逐人的实际权限，未经许可的普通人及真实已注销凭据拒绝；离线计划不改数据，正式切换仅按已核明确角色生效，保留策略、权限版本、审计与 outbox 证据，不将原非专项范围扩成专项。纯角色下旧账号标记不能获权，末位真实管理员撤销被拒。测试中临时撤/还另一合成管理员通过真实管理入口。 |
| 候选 | 原用户的 BROKER 映射发生变化后，仍凭同一可信 UCID 确认原 SIMULATED 计划，取得旧经纪编号的其他用户被拒；原版阶段仅准备，候选首次确认才生成原回执，相同请求不增写。新委托真实先录后绑，验相同重放、错误房源/档案及原历史不变。 |
| 兼容、恢复、冷重启 | Customer、Listing、Marketing 使用独立固定的 `86459e6` 兼容制品，同库可锁定读取、拒绝业务 SQL 更新；原 Auth `d6fec57` 二进制遵守策略 1，不恢复旧标记扩权。恢复候选并冷启 MySQL/Redis/应用，按原键复核本人、他人拒绝、UCID 和原回执，账本和业务快照一致。仅本地 SIMULATED 原受理，未运行 MQ 生产者或外部派发；物理核对原尝试/outbox 单条，无外部发布编号，不把站内受理当实际外发。 |

终点：`UCID45_NATIVE_ORIGINAL_CANDIDATE_COMPATIBLE_ROLLBACK_RESTORED_COLD_EXACT_UCID_NO_EXTERNAL_NO_REAL_SHIP_OK`。隔离 runner SHA-256 `ba180f51e9a9d1523f523c092f558429e8fc89a69b8cb8a77a88c92894af2a9d`；结果 SHA-256 `8a7d38360cd06844729af93f314f1daa3f850c0f2f3085268567887a438bb9f9`。早期失败不折算为成功：R6 在旧 Gateway 连接目录重建时出现 503；R7 的旧版同秒重新登录仍可能拿到被注销凭据（KI-413）。R8 只在隔离夹具等待真实下一秒及 Gateway/Auth 确切启动，仍分别验证旧凭据 401 与新凭据可读；未修改令牌协议、权限或业务超时。

演练不是生产部署，没有重验历史开发库旧样本、生产全量历史、未纳入的消费者、浏览器或 RAG；没有改变长期收件人门禁（KI-206），也没有退役历史兼容路径。后续只有在对应目标的全部消费者和历史记录有据可核后，才可退役不再使用的兼容路径。
