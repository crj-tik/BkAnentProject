# 销售 4.1：实际合成业务闭环与授权下游联合验收

## 本轮范围和真源

基线：`ac25573b2859e0125aed2410d7bcccdff1f4fa05`；原树 `3521986e7830bbc70fadac82f308fb8b1e2c946e`。前16项既有验收只作背景，本轮在准确基线重新执行以下真实链及所需最小回归。用户明确以 Agent 为核心，业务仅需实际跑通；外部接口仅定义并隔离模拟，不建设第三方系统。无生产功能、角色授权、业务设计增量，只有实际链接测试、复跑编排与两处过时静态断言同步。使用合成数据、Java17、独立H2和真实签名HTTP/部分真实原生Dubbo，真实业务服务、事务与账源，不伪造业务确认或源事实。

**不能把不同独立测试库的业务ID当成同一笔交易。** 以下必要相联的真实业务链以同源房源/客户/交易引用、真实状态与业务入口衔接：A实际带看→真实签约取消→新签约/过户，B同一个另设的真实业务库从实际签约写入→办结→双方确认→作废→实退模拟核实→真实经营月报原月更新，C真实同笔交易授权营销下游及其作废、D正式卖方历史/邀请与受限访谈。各自真实链内使用原业务事实，不把A/B/C/D不同合成库的ID伪称同一全局记录，也不以以前通过的测试总数替代本轮组合。

## A. 带看与签约/过户同源事实（本轮19/19）

- `scripts/verification/run-actual-viewing-dubbo-rehearsal.sh`：实际 Customer 签名 HTTP 客户本人读写至独立真实 Listing 原生Dubbo（IPv6环回、实际序列化和签名核验），`buyerId/listingId/occurredMs` 从真实 Customer 实看提交回执传入同源 Listing 签约入口。不是按今天属性猜历史，不用预约次数代替实看次数。
- 唯一增强测试夹具 `ListingSigningRegistrationTest.startViewingTradeRehearsal`：同一实际已带看的买方/房源，首次真实签约登记→实际签约取消、原签约历史当前授权读回、非权拒和同键回执→同一原房/买方新登记→真实独立审核批准→过户材料/退回补正/独立办结。取消不篡改原来历史、新主位不重复覆盖；完成前后真实实看原事实仍能从同一原源读回，原源断开后新写拒绝。初始其他预约测试为合成种子，不冒称创建预约是真实操作；实际撤销预约和归档/分页读回、失权拒绝为真实入口。
- 临客实看、真实终止后未复挂牌拒、原真实性复挂牌同一房源新版本、北京自然日批准当天规则与次日异常不计、经理历史月原期版本、归档合并实看/预约时间线和真实源失权均执行。相关临客/正式签名源规则保持，不扩展4.2。
- 准确测试候选 `eecd17d5900ae1ef0a73c8f9a5283573ad05d76b`（一个测试文件独立25新增/1删），8 reactor成功，19项（Listing1+Customer18）全过无跳过、7个完整验收标志，脚本退出0。日志 SHA256 `75c5f025293dfd0a7bd47034b4c885d06905ef54652043b2f529f1d790476785`。前次云机重分配中断未计为通过；准确恢复后一次完整复跑通过。真实源停服时预期HTTP503及无新写反例通过，日志中的合成停服错误不是业务测试失败。

## B. 同一真实成交库、佣金、作废、退款及经营事件报告（本轮新组合）

- `scripts/verification/run-sales41-transaction-report-acceptance.sh`：同一个 `SalesRateComposedAcceptance.Flow` 的实际 Listing 业务库、实际签名原Auth/角色和真实签约、办结及佣金原账；复用冻结、审核、过户、侧别确认、双人作废和实退外部模拟查询。报告通过独立原生Dubbo服务实际读取该库的 `ListingSalesFactsService`，不复制或插入模拟成交事实；真实 Platform HTTP 签名/当前角色与报告版本、实际生产RocketMQ生产/消费适配器，**仅网络运输受控替身**，不是目标Broker。
- 初始原月报告空版→真实签约→办结→独立双侧确认，实际事件驱动生成新报告版本，原先版本保持、同一笔交易按原不同侧负责人和门店去重。作废真实两人确认后原已确认6000不自动扣，成交贡献按原期剔除；卖方经纪真实申请/经理审核/合法外部只读模拟确认实退1000，原11月公司净5000、卖方净2000、买方3000，12月/异公司不变；原金额、原归属、原交易及旧报告历史不改。原历史被当前权限撤回后实际拒读，重新获权按同一原版读回。六个真实业务事件重投不重复增版。实际当前经纪/本店经理、独立获权公司读取、异店/异公司/无授权拒绝均真实角色校验，发起人不能假扮独立审核者。
- 两个独立实际服务均使用 IPv6 原生环回Dubbo；签名HTTP是实际业务域Ingress签名协议及真实Auth RPC，不等同部署目标网关。基础本轮Maven 9 reactor、24/24实际相关测试通过，新端到端不机械重复计为另一批基础单测。最终测试专用6文件树 `c8451109f0ffdb1a5bdfb9236561ecc4604ced5d`，其中仅测试合成角色授予、真实签名辅助和同一数据库投影，不改生产权限、源表或业务。两轮真实完整组合3标志皆过，终轮退出0：
  - `SALES41_REAL_SIGNING_TRANSFER_TWO_CONFIRMATIONS_EVENT_REPORT_VERSIONS_OK`
  - `SALES41_REAL_VOID_REFUND_ORIGINAL_MONTH_NET_HISTORY_REVOKE_EVENT_REPLAY_OK`
  - `SALES41_ACTUAL_TRANSACTION_THREE_DOMAIN_REPORT_CHAIN_OK`
- 最终日志 SHA256 `fc0c55ffd4a23c6888f39513e0072b51dde208062ebdd2aa37260d857d6bbfb4`；首次日志 SHA256 `06ba88a54d80a3aca606c25bab580a5480f4f36b5e251bdbd9accecd0d6d2e29`。不将退款模拟冒称实付/银行到账。

## C. 同笔真实成交授权营销下游及真实复挂牌（本轮去重6/6）

- `scripts/verification/run-trade-marketing-rehearsal.sh`：真实独立Gateway、签名Marketing HTTP以及跨进程实际Listing provider（本夹具是受控HTTP transport桥，非Dubbo）。原签约批准、退回/材料补正和实际独立过户确认；真实营销样板与完成案例资格用Listing实际源，当前用途、实际原房源及现有历史权限控制。初始候选分页或特定权属负例由合成测试种子，不据此冒称真实业务写入。
- 在同一真完成交易的Marketing工作流继续验证：先仅恢复之前用作撤权负例的合成owner字段，再用实际 signed GET/发起/另一独立人确认的双人作废，不能直接更新成交状态承冒。确认作废后有效成功案例、样板、普通在售候选皆为空；原案例精确再核经Gateway 403、旧稿件续作 `SOURCE_UNAVAILABLE`，历史审核决定、8份稿件版本/4次提交及2项决定保持。真实标志 `TRADE_REAL_INDEPENDENT_VOID_CURRENT_CASE_CLOSED_OK` 及原 `TRADE_GATEWAY_REHEARSAL_OK`、`TRADE_MARKETING_REHEARSAL_OK`、两原库存只读交接标志全部通过，3/3退出0。
- 另一次真实Listing独立回归 `privateTransferOriginalsAndIndependentVoidAreActualSignedVersionedWorkflow`、`onlyAnApprovedRelistAfterExactTerminationReopensBothAppointmentKinds`、`actualCandidateAndScopedTradeBasisExcludeOnlyConfirmedVoid` 3/3通过，核真实性重新审核恢复而非 `ON_SALE` 字段推断，明确不是同一Gateway营销作废链再复挂牌。测试专用3文件38新增行准确树 `49693d6cec146837e8e6d9cccf8660902665a46b`；增强实际脚本日志 SHA256 `2e3d2c87a85f4cb7eea9fd356a310d0448de0fa880bb4fed43f8cddc5f740c9c`、独立实际复挂牌日志 SHA256 `eb85cba4e80e2bd7318eb2e9cab5ddeaa2218fff29b1b198f27457f3c6f82390`。原基础脚本再次通过的3项和增强脚本重叠不重复计。不连接实际渠道/MQ，不发送真实发布或通知。

## D. 真正式卖方原成交通往独立受限访谈（本轮13/13）

- 当前 `scripts/verification/run-owner-trade-interview-rehearsal.sh` 不再只执行原6条，明确增加同一轮 `OwnerTradeInvitationHttpTest` 2项、`OwnerTradeRespondRuntimeTest` 2项、`InterviewOwnerGuestAuthorizationFilterTest` 3项，验证每轮实际报告生成时间、通过数和无跳过，再使用原本脚本的真实 Listing+Customer 原生Dubbo及Interview签名HTTP透传。生产源码不新写。
- 13/13全部通过、9 reactor成功；原生三域实际原过户完成与正式卖方、后续独立作废失败证据不改原成功，原已发邀请仍有效，同人同手机号不同场不合并；错场、过期、撤销拒、受访主体非平台USER、不虚报本人认证。真实HTTP/MyBatis/H2原AgentRuntime（可控模型替身）、UTF-8中文SSE、原键幂等、模型中途撤权提交点真实事务回滚及原私有归档。真实两标志 `SALES36_REAL_FORMAL_OWNER_TRADE_INVITATION_NATIVE_DUBBO_EXCHANGE_VOID_REVOKE_EXPIRY_OK` 和 `OWNER_TRADE_REAL_SIGNED_HTTP_NATIVE_DUBBO_THREE_DOMAINS_OK`，脚本退出0。日志 SHA256 `44d2b7582a8acd66b333e777b76f29cf6481c838d4b59d1345e71f76a605c5a6`。无真实短信、独立身份认证、支付或外部渠道，不伪造通用Agent跨域授权。

## 当前权限和目标配置核对

实际当前权限以独立真实签名角色、资源范围及实际原授权为准。4.1 中的真实授权拒绝、当前权撤回及旧版合法读回见上述 A–D；不凭管理员名、手机号、门店称谓或平台登录自动授业务能力。当前静态旧验证存在两处与既有新规范不符，**只同步旧静态测试**，不修改生产配置：Nacos Agent caller 当前独立原 `BIND_EXECUTION, REFRESH_AUTHORIZATION` 两操作；平台能力已改为默认空、显式登记，并保留三个独立用途限制，不是旧硬编码 `agent.chat.use`。新静态核对精确当前120权限唯一码、退役调用者和三用途权限；独立真实当前 Java `PlatformOperationsCallerConfigurationTest` 3/3、`OfficialA2aAgentClientTest` 17/17，9 reactor 20/20 全通过，日志 SHA256 `bc32b15692c2d2c157ccf20df42eeef80dd2f574cf236eb2b342de09ab44c051`。当前386/386受管迁移清单静态、费率/退款独立配置和Guest默认关闭检查通过。旧Python测试调整有真实源码与本轮Java证据，非放宽角色。

| 层 | 本轮真实开发证据 | 真实目标待核门禁（未声称通过） |
| --- | --- | --- |
| Gateway / Auth / 服务验签 | 真实签名HTTP、当前合成显式角色及资源、实际原生RPC，营销独立实际Gateway，外部Guest窄边界 | `.env.example` 当前Gateway及多个域默认安全关闭；部署须核实真实版本化开关、实际公钥/独立密钥及原角色/身份/门店授权；不能由配置模板推出目标现场已启用 |
| Customer / Listing | 真实合成H2原实看、签约取消与新签、候补相关原源、独立过户、真实性复挂牌和已授权原历史 | 真实目标组织时间证据、受管MySQL原库迁移、实际写读/重启恢复保留4.2；不可用时拒新写，不重复本地MySQL EPERM |
| Listing / 佣金 / Platform | 真冻结与真实事务出站、签名事实源、版本化报告及当前读取、生产MQ适配器受控运输 | `LISTING_COMMISSION_FREEZE_ENABLED`、报告与投影 `PLATFORM_SALES_REPORT_ENABLED`/`LISTING_SALES_REPORT_PROJECTION_ENABLED`、统一事件两端开关与同topic、独立密钥及实际Broker ACK/持久收件和目标数据库均须实际部署核验；不把受控ACK当真实Broker |
| Marketing / Interview / Agent | 真实业务下游权限与旧历史、作废/复挂牌来源、受限匿名能力与实际模型管线 | 严格当前Nacos实际路由、各域不同用途授权；`INTERVIEW_OWNER_TRADE_ENABLED` 与 `INTERVIEW_OWNER_GUEST_ENABLED` 默认关闭，实际目标双端启用和密钥/回环隔离另验，不开放宽scope；不虚报真实外部短信，不伪造现行独立跨域授权或归档公开能力 |

当前用户明确不要求真实外部支付/短信等系统，Dot原生MySQL隔离测试此前明确取消，本轮真实目标未部署、未读取目标组织和密钥、未核目标真实数据库/Broker消息和真实用户现场。本表是当前模板与实际合成授权边界核对，不是实际生产权限/事件/历史回读通过证明。既有跨域真实授权、组织/部署、KI-403/404/405/416和KI-273等未关闭；不得把分层验收代替真实上线门禁。

## 可复跑入口及前端

当前 `scripts/verification/run-sales41-acceptance.sh` 将本轮上述真实已执行的必要相联脚本和既有定向回归编排成一个合成验收入口（各组成已分别执行、各结果如实分列；不重复执行同一整批获取虚假累加数量）。脚本明确不使用任何其他任务的可选MQ broker参数；只允许以前已核准的本地独立测试流程。可用 Java17 和项目实际 Maven 配置传参运行；不连接目标环境。脚本语法和精确合并均已检查。 两个独立增强场景共同修改的 `ListingSigningRegistrationTest` 在最终准确合并后真实7 reactor `test-compile` 通过，日志 SHA256 `13a0f2bf2b495f49ca8cf47e68691ea31b22569645635a7f2e5fcb8ee365705c`；只核合并编译，不重复已验业务数量。

前端当前准确远端 `14cd246c36b93bb8f31483f45ff6e592eb2222c0` / tree `4cd907c50dd69383ce99ba4b9ebda6400eecedb8` 原样，无新增提交、产品或测试源码更改。本轮按同一准确当前Vue构建实际 vue-tsc、Vite默认1943模块，真实Chromium受控API 89/89脚本（89次启动、157个实际页面），0产品断言失败；原有营销V2隔离构建1945模块及独立真实受控Chromium1/1通过。覆盖带看、签约/审核/候补、取消/办结、退款、经营报表及复盘、访谈、营销、原角色权限等现行业务入口。另1条专项 `specialist-queue-scope.browser.mjs` 使用真实目标 Gateway 与 `STUDIO_TEST_ACCOUNTS_FILE`，本轮没有该实际环境和已授权合成账号文件，浏览器启动前即阻塞，**未执行**，不计89/89或虚报90/90；不借其他任务账号、不造凭据。真实后端上述当前角色和资源权限已分层验证，目标专项仍是实际部署门禁，不属于前端产品失败。

4.2 受管迁移真实fresh/upgrade/repeat、应用重启回退及禁止绕开审批的组合门禁，4.3 现行 LR 契约、输入、结果、SSE、历史矩阵及同等语义回退，是剩余独立任务；本轮不勾。生产业务代码和角色未改。
