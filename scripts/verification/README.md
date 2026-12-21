# 私有 RAG / A2A 运行探针

独立 Java 17 `main`，不属于 Maven 模块，不导出服务/API，不使用 stub。runner 仅在**既有项目私有 Docker 网络**中用已 package 的 **agent-service 可执行 jar** 内 classes/libs 编译运行；不会执行 Maven、Compose、下载镜像或读取 `.env`。应由统一构建完成后的操作者执行。

## 公共前置

全部参数通过当前进程环境传入，不接受命令行参数。不要把令牌/密钥写在命令历史或开启 shell tracing；缺少 secret 时，有交互终端的 Java Console 可隐藏输入。runner 仅传显式 allowlist 中的变量，无 Docker socket/端口映射，挂载只读，编译产物在容器 tmpfs，退出即删除。

- `RAG_PROBE_ENABLED=true`
- `RAG_PROBE_DOCKER_NETWORK`：既有私有项目网络；`RAG_PROBE_JDK_IMAGE`：本机已有的 Java 17 JDK 镜像。
- `RAG_PROBE_RUNTIME_JAR`：当前新 package 的 agent-service Boot jar 绝对路径，必须包含唯一的 `a2a-java-sdk-client-0.2.5.Beta2-bk-transport1.jar`。
- `RAG_PROBE_ACCESS_TOKEN`：真实当前 access token；不接受 userId 代替认证。
- `RAG_PROBE_AUTH_DUBBO_URL`：明确的 `dubbo://auth-service:20880` 等真实私网直连地址；端口以实际导出为准。URL 禁止凭据、查询和 fragment。
- `AUTH_RAG_RPC_RESPONSE_KEY_ID` / `AUTH_RAG_RPC_RESPONSE_SECRET`：当前 auth 响应验签配置。
- `RAG_PROBE_DEADLINE_SECONDS`：10–300，默认 240；`RAG_PROBE_RPC_TIMEOUT_MILLIS`：1000–60000，默认 15000。全进程 deadline 强制退出，不宣称远端副作用已取消。

执行 `bash scripts/verification/run-rag-runtime-probe.sh`。第三方 stdout/stderr 在 Java 内关闭；只打印白名单操作、空间、状态、计数、身份 hash 和结构化错误码，绝不打印响应正文、异常消息/stack、token、信标、凭据摘要或配置。编译错误可见但不含运行凭据。Docker 管理员仍能查看容器进程环境；本工具不将进程 env 当作防宿主管理员的 secret manager。

## DOMAIN

`RAG_PROBE_MODE=DOMAIN`，`RAG_PROBE_OPERATION=INSPECT|PROVISION|GET_STATUS|REPLAY`。

- `RAG_PROBE_RAG_DUBBO_URL`：真实 RAG 服务直连 Dubbo URL。
- RAG 接口按服务端契约使用 `fastjson2ctor` 序列化；Auth 直连仍使用其既有 `fastjson2` 配置。
- `RAG_PROBE_SPACE_ID`：`listing.knowledge` / `memory.preference` / `memory.constraint`，或已登记的 Memory v2 逻辑空间。Memory v2 仅接受 `session`、`summary`、`preference-history`、`experience`、`collaboration` 五类和 `marketing/marketing-agent`、`interview/interview-agent`、`listing/listing-agent`、`analytics/platform-operations-analytics`、`review/platform-operations-review`、`knowledge/platform-operations-knowledge` 六组精确映射；它们全部由 `memory-service` 管理，不能传入物理索引或集合名。
- `RAG_PROBE_DOMAIN_KEY_ID`：当前运行配置已信任的 owner keyId；listing 使用 `LISTING_RAG_RPC_SECRET`，memory 使用 `MEMORY_RAG_RPC_SECRET`，不新增 key、不扩大 allowedClients/operation。
- 全部操作要求真实当前 **ADMIN**（执行前与返回前验签/复核）。INSPECT/PROVISION/REPLAY 使用 USER envelope + 专用 token 参数。现有 GET_STATUS 契约无 credential 参数，严格按 owner-domain SERVICE envelope 调用，但探针另外先后验证真实 ADMIN，不新增 SERVICE READ/管理 fallback。
- PROVISION 必须设置 `RAG_PROBE_ALLOW_MUTATIONS=true`、`RAG_PROBE_SCHEMA_VERSION`、`RAG_PROBE_DIMENSION`，仅调用已配置逻辑空间 provision，不提供物理集合/index 定义。Memory v2 当前模板的 schema version 为 `memory-v2.1`、dimension 为 `1024`；运行前仍须与 RAG readiness/实际配置及 embedding 模型响应核对，受管注册表不匹配时拒绝 provision。
- GET_STATUS/REPLAY 必须设置恰好一个 `RAG_PROBE_EVENT_ID` 或 `RAG_PROBE_DOCUMENT_ID`；REPLAY 还须 `RAG_PROBE_ALLOW_MUTATIONS=true`。**个人偏好只接受本人 canonical documentId，不接受 eventId**，避免 service-only status 暴露他人偏好控制事实。
- INSPECT/PROVISION `ready=false` 非零退出。GET_STATUS/REPLAY 返回水位状态不是证明双路 APPLIED、回填/切流完成。
- Memory v2 空间按逐项验收清单显式 INSPECT/PROVISION，不批量启用全部空间。Provision 只创建已注册逻辑空间所绑定的 ES/Milvus schema，不开启 memory ingress、投影或索引 worker。

### 限额的开发建空间窗口

`INSPECT` 也会执行真实向量化与重排。需要 132 次合计硬上限时，只在专用 RAG 服务进程设置 `RAG_MODEL_BUDGET_FILE`，不是设在 DOMAIN 探针客户端。路径须指向本地持久化的**单一普通文件**；由运维在新窗口首次独占创建恰好 132 个 ASCII `0`，无 BOM、换行或其他内容。以可读写单文件挂入 RAG（不让应用替换父目录或自行初始化）。所有可发送进程必须受同一账本限制；禁止同时运行独立的模型验收工具。停机或容器重建也不得重置、复制或恢复账本快照。

受限实例只转发固定诊断请求，不用于普通业务搜索；未设置该变量的普通实例行为不变。按已授权空间逐个 `INSPECT`；只有模型阶段成功、失败项仅为目标 schema 且后端确证目标不存在时，才执行一次 `PROVISION`，使用它内置的复检。已就绪的空间跳过；失败、超时或身份不明确时停，不把只返回 `SPACE_NOT_READY` 等同于物理资源缺失。账本前缀 `1` 的数量是已预扣份数，余下 `0` 的数量是剩余额度；不能用扣额数代替成功请求数、供应商账单或空间数。见 [LR-546](../../docs/logic-rationale.md#lr-546-受限建空间窗口按模型出站尝试预扣不按成功空间计数)。

## A2A

`RAG_PROBE_MODE=A2A`，`RAG_PROBE_OPERATION=SEND|STREAM|GET|RESUBSCRIBE|CANCEL`。

- `AGENT_RAG_RPC_SECRET`：仅供探针通过独立 RAG principal RPC 复核当前用户，使用 Auth 已登记的 `agent-current` RAG key。A2A 信标本身用 agent-service 的 Ed25519 私钥签名，按 `BK-ANENT:A2A-AUTH:v1` 协议域签名。探针只读挂载 `.secrets/service-identities/agent-service/private-key.pem`，并从同目录公钥环境文件读取 Auth 公钥。真实 Spring `@DubboReference` 给生产 `A2aBeaconAuthentication` 接 auth，官方 per-interface P2P override 指定原 auth URL；复用生产 beacon decorator 和官方 patched SDK，JDK transport `Redirect.NEVER`。
- `RAG_PROBE_A2A_AUDIENCE`：九个已支持 service 之一；`RAG_PROBE_A2A_URL`：该 service 原 JSON-RPC endpoint。
- `RAG_PROBE_TASK_ID` / `RAG_PROBE_CONTEXT_ID`：显式隔离任务/上下文，不打印原值。发送和后续 get/resubscribe/cancel **必须保留同一个原 endpoint/audience/task/context/owner**，不得根据新注册地址猜测原任务所在。
- SEND/STREAM 还需 `RAG_PROBE_PROMPT`（最大8192字符）与 `RAG_PROBE_ALLOW_MUTATIONS=true`；prompt 可能触发真实模型/业务工具，必须使用授权的隔离资源。SEND 默认非 blocking；`RAG_PROBE_BLOCKING=true` 显式等待。
- CANCEL 需要 `RAG_PROBE_ALLOW_MUTATIONS=true`，仅取消已明确指定的原任务。GET/RESUBSCRIBE 不重发任务；原 task/context 关联由真实服务器进一步守卫。
- 当前 ADMIN/BROKER 均可走真实 auth 正向链；MANAGER/失效/撤销用户失败关闭。每个实际请求发新精确信标，专用原凭据租约最多300秒且不超过 token expiry；回调与最终 summary 前复核当前授权，凭据不进 business metadata/模型/checkpoint。
- 建议先对一个隔离 task 执行非blocking SEND，再用同原关联 GET/RESUBSCRIBE/CANCEL；另一个隔离 task 用 STREAM。resubscribe/cancel 对已终态任务的真实协议拒绝必须记录为拒绝，不能当作传输未覆盖或自动创建替代任务。

退出码 0 表示本次调用通过本工具检查；1 为结构化失败，124 为 deadline/远端结果未确认。有限样本不是完整角色撤销矩阵、真实模型质量、两索引水位或跨进程恢复验收证明。

- `run-trade-source-preflight.sh`：在独立 HTTPS 进程里运行实际 A2A 签名，验证 Supervisor 从本人当前交易草稿取准确快照、房源复核及营销回查，并拒绝其他经纪人与过时来源；本脚本不做送审、批准或发布。


## 营销首版：Gateway/Auth 实际制品签发

先用 Java 17 构建本版 `gateway` 与 `auth-service` 可执行包，再运行：

```bash
bash scripts/verification/run-marketing-gateway-auth-rehearsal.sh
```

需要本机 IPv4/IPv6 回环、Python 3、OpenSSL 和 curl，不读取 `.env` 或外部地址。脚本新建隔离 H2、临时密钥与公司/部门/账号，真实网关走真实 Auth 登录与 Dubbo 签发，独立只读探针核验上下文。不启动 Marketing、MQ 或任何外部渠道。以 `GATEWAY_REAL_AUTH_ISOLATED_REVIEW_SCOPE_OK` 为通过标记，可用 `BK_GATEWAY_AUTH_LOGDIR` 指定本地私有日志目录。角色撤回只改本轮临时 H2；退出清理进程、凭据和数据。网关收到的签发证明不表示实际用权、终审或发布成功。


加 `--case-rights` 可进一步启动预先构建的 Marketing Boot JAR。脚本先通过一个显式选择的 Maven 用例生成全新合成案例与 H2 快照，可用 `MAVEN_BIN` 指定 Maven。三个应用独立进程的真实 HTTP/Dubbo 贯通，客户端不伪造签名。核验只有角色、只有账号分派、部门不一致、冻结包不一致或已撤角色时不成立；实际正文许可、图权、独立终审分别写入。停应用后按原 ID 和冻结版本核对台账，以 `PACKAGED_MARKETING_CASE_RIGHTS_LEDGER_OK` 为通过标记。该模式仍关闭 MQ 生产者和所有外发，以零新增投递验收；不代表待上线环境的迁移、端到端发布或回退。


将该模式改为 `--case-mq` 并设置 `ROCKETMQ_HOME` 为本机已解包的 RocketMQ 5.3.1。仅有回环网卡时才创建本轮专用 Broker、临时数据目录、单队列空主题。确认后读回 HTTP `ENQUEUED`、数据库唯一尝试及 Broker 原消息；完全相同的确认返回原回执，换请求号拒绝。以 `PACKAGED_CASE_MQ_RECEIPT_READBACK_OK` 为通过标记。无小红书调用、渠道凭据或业务消费者，退出停止本次服务。


## 营销首版：原生 MySQL 升级与只读制品回退

`run-marketing-native-mysql-cutover.sh` 使用已验签的 MySQL 8.4.11 二进制和本机已核验的兼容库，在仅回环环境新建历史样本。复用正式迁移清单验证基线、升级、重启不重放，额外切换三次实际 Marketing 应用制品并核对同一回执。不接旧库、Broker 或外部下游。运行前提和验证边界见[营销切换与回退验收](../../docs/acceptance/listing-marketing-cutover.md#mysql-8411-原生历史库与制品回退)。

## 营销候选：真实房源制品与原生 Dubbo

构建本版 Gateway、Auth、Customer、Listing 和 Marketing 可执行 Java 17 JAR 后，在仅有回环网卡的 Linux 环境执行：

```bash
bash scripts/verification/run-packaged-listing-source-rehearsal.sh
```

脚本用临时库与随机凭据，只预置合成组织、账户及买卖双方档案。真实接口完成房源登记、公司专项审核上架和本人调价；旧候选必须返回 409。两位经纪各自确认本方，单次正式登记后由独立签约审核员批准。另一个专项审核员退回并拒绝过期过户材料，随后针对最新补件办结。Marketing 经过原生 Dubbo，在办结前只读到签约样板，在办结后只读到同房成交依据；拒绝跨公司读取。停止应用后独立回读原房源、签约、审核及过户记录。随后以准确的成交依据直接新建本人私稿，重放读回同一稿，拒绝旧房源版本和跨账号保存。以 `REAL_LISTING_FOR_SALE_SOURCE_OK`、`PACKAGED_REAL_COMPLETED_CASE_OK`、`PACKAGED_REAL_COMPLETED_CASE_DRAFT_OK` 、`PACKAGED_REAL_CASE_CONVERTED_FROM_SEEDED_SALE_OK` 和 `PACKAGED_LISTING_SOURCE_LEDGER_OK` 均出现为通过。

可设置 `BK_LISTING_SOURCE_LOGDIR` 保存日志。另以精确的合成历史在售稿为输入，验证实际转换、原稿反查和错摘要拒绝；这不是在售稿保存链路。不验终审或入队，不访问外部渠道，不能代替目标 MySQL、页面或部署验收。

同一成交转换可选两级扩展：

- `run-packaged-listing-source-rehearsal.sh --case-rights`：用回环 HTTPS 提供一张合成图，实际 Marketing 渲染带标预览、冻结、同版去识别复核。专门授权的另一账号逐项登记正文和图片许可并独立终审。检查错预览、未复核、无分派或本人终审均被拒，确认后仍无投递。
- `run-packaged-listing-source-rehearsal.sh --case-mq`：设置本机 `ROCKETMQ_HOME` 指向 RocketMQ 5.3.1。仅新建独占空主题，原经办人明确确认后才得到 `ENQUEUED`；原请求重放不增写，换号和审核员代确认被拒。停服务回读原在售稿、真实过户依据、冻结图文包、两权、终审及唯一入队回执，再以真实 Broker 原键复核。通过标记为 `PACKAGED_CONVERTED_CASE_RIGHTS_LEDGER_OK` 与 `PACKAGED_CASE_MQ_RECEIPT_READBACK_OK`。

两种模式都需要支持“AI示意图”的本地中文字体（可用 `BK_REHEARSAL_CJK_FONT` 指定）。原在售稿、图片和授权材料是合成输入；不接真实渠道、账号、线上 MQ 或目标部署。无参模式仍只验来源与草稿。

`run-packaged-listing-source-rehearsal.sh --actual-sale-mq` 在上述入队模式复用同案流程，但不导入历史在售稿。额外启动 Agent、Memory、隔离 Redis 以及固定回环 A2A 的 HTTPS 转接；需要 `BK_SALE_REDIS_SERVER` 指向已核验的本机 `redis-server`（原生库额外目录可用 `BK_SALE_REDIS_LIBRARY_PATH` 提供）。服务空库启动，使用真实登录、执行绑定和服务信标，主动调用在售稿 SAVE 并回读。后续转换必须使用本次返回的原稿 ID、修订与摘要，确认 MQ 后再独立读回会话归属、原命令、原稿、过户事实、两份用权、终审及唯一回执。通过标记包括 `PACKAGED_REAL_AGENT_SAVE_LEDGER_OK`、`PACKAGED_CASE_CONVERTED_FROM_REAL_SALE_OK` 和 `PACKAGED_CASE_MQ_RECEIPT_READBACK_OK`。

`BK_CASE_DOUBLE_IMAGE_PROBE=1` 在同一次 `--actual-sale-mq` 额外联验一个独立新建双图案例。原经办人经真实签名明确确认后，专用主题须恰有两条消息：双图原键及原顺序一条，另一个逻辑稿的原单图一条。读回验标记 `PACKAGED_CASE_GROUP_MQ_RECEIPT_READBACK_OK` 与 `PACKAGED_CASE_GROUP_ENQUEUE_NATIVE_LEDGER_OK`；撤权、换版、错误身份和重复确认不能增加消息。

`BK_CASE_DOUBLE_IMAGE_PROBE=1` 可叠加 `BK_CASE_GROUP_REPLACEMENT_PROBE=1` 或 `2`。均使用第三张合成图把同逻辑稿的一张旧图替换，经独立重审、三项新用权和新确认。模式 1 原稿未入队，只能读回新版一条；模式 2 旧稿已入队，新版明确确认返回冲突，Broker 仍只保留旧版一条。两种模式均另验独立单图稿且核对换图专项标记、原键、图序和重启后台账；不启动外部渠道。先完成打包，联验期间不能覆盖在用 JAR。

`BK_CASE_DOUBLE_IMAGE_PROBE=1 BK_CASE_SUPERVISOR_GROUP_PENDING_PROBE=1` 将独立双图用例绑定到真实在售 SAVE 的同一个来源修订。检查不同稿分开、保存和冻结零待审、明确送审后 Supervisor 仅有原号一条、默认旧列表不显示、内部确认和旧版不进入当前待办。通过标记是 `PACKAGED_SUPERVISOR_GROUP_PENDING_EXPLICIT_SUBMIT_AND_CLOSE_OK`、`PACKAGED_SUPERVISOR_GROUP_PENDING_HISTORICAL_SUPPRESSED_OK`。若再加 `BK_CASE_SUPERVISOR_GROUP_SUBMIT_PROBE=1`，改用原任务明确送审入口，并增加第二个同房的真实原工作。只允许原工作的确切组入审核账本，同键并发原号、直连读回原号、改版后旧号仅查历史。检查 `PACKAGED_SUPERVISOR_EXPLICIT_GROUP_SUBMIT_SAME_LEDGER_OK` 和 `PACKAGED_SUPERVISOR_EXPLICIT_GROUP_SUBMIT_HISTORY_ONLY_OK`。 再加 `BK_CASE_SUPERVISOR_GROUP_DECIDE_PROBE=1` 将原组的内部确认与另一修订的结构化退回都走原任务：同键并发原号、反序/错组/换动作/换理由拒绝，办理后待办退出并保留旧回执。看 `PACKAGED_SUPERVISOR_GROUP_CONFIRMATION_SAME_LEDGER_OK`、`PACKAGED_SUPERVISOR_GROUP_RETURN_SAME_LEDGER_OK` 及 `PACKAGED_SUPERVISOR_GROUP_DECISION_HISTORY_ONLY_OK`。

`BK_CASE_DOUBLE_IMAGE_PROBE=1 BK_CASE_GROUP_QUEUE_LOSS_PROBE=1` 使用确切双图入队原键重跑图片失权反查。原图许可撤回时只列失权的一张；同范围另有许可只标待复核，换新稿仍保留原回执，已入队不当成外部已发，未知或单图不命中。验 `PACKAGED_CASE_GROUP_QUEUE_EXACT_IMAGE_LOSS_ONLY_OK`、`PACKAGED_CASE_GROUP_QUEUE_LOSS_PRESERVES_ORIGINAL_RECEIPT_OK`、`PACKAGED_CASE_GROUP_QUEUE_LOSS_NATIVE_LEDGER_OK` 与原 Broker 读回标记。

上述失权模式另用同两张合成图反序制作第二个独立双图案例；第一稿撤权后不影响第二稿，直至其本次许可也撤回。按每页一条验证两个原键各出现一次，原稿可同时显示两张失权图。三条实际 Broker 消息（两份双图、一份单图）按原键、回执和图序独立回读；以 `PACKAGED_CASE_GROUP_QUEUE_LOSS_TWO_DRAFTS_PAGED_OK`、`PACKAGED_CASE_GROUP_QUEUE_LOSS_TWO_DRAFTS_NATIVE_OK`、`PACKAGED_CASE_GROUP_LOSS_SECOND_MQ_READBACK_OK` 为追加验收标记。

仅证明隔离后端流程。回环 Redis、测试图及合成用权材料不证明目标 Redis 7.4/TLS/ACL、MySQL 或真实运营授权。没有真实图片服务、小红书、浏览器 UI 或生产部署。
