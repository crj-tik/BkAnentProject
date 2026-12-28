# 销售 3.4 签约前费率审批与正式冻结：分层验收

## 确定边界与可追溯事实

本轮用户确认（北京时间 2026-12-28 23:08、23:11、23:15）：从未提报调费的一侧使用项目默认150基点，免额外费率审批（不免正常签约审核）；任何已经提报的侧，包括提报待审/已批准/已拒绝后恢复150，必须提交新版本由有权审核人确认，不得清空旧申请绕过。两侧使用独立版本，同人、同店仍分开审，签约仅以两侧当前精确准入为准。金额按现行3.1真正获准的最终合同金额，原费率不变，分侧按CNY分 HALF_UP。无可信历史冻结不猜，不重建退役服务或新增收费/到账。

普通经纪调费审核归对应侧实际当前店；经理自己作为真实经纪提报时仅其实际直属上级可审核，不能本人自审或其他店经理替代。现行实际角色和身份是独立门禁，不以管理员标记、旧角色名、组织名称猜岗位。若兼有同店审核许可而没有已知真实直属关系，保守禁止按普通路径代审，默认未调整仍可走真实原签约。该最小关系独立于延后的五层组织模型，不接入HR人员流程。配置者须具有 `auth.commission.rate.supervisor.configure`，另一独立获权复核人具有 `auth.commission.rate.supervisor.review`，不得配置/复核本人或关系参与人；生效的实际同公司主组织（门店或职能部门）成员作为直属上级，保留有效期、原关系版本、配置/复核审计与操作摘要。提请撤回尚未正式确认不影响原关系，独立复核确认才失效。配置、复核、直属上级独立业务权限均不默认授权任何角色。普通显式角色分配仅 BROKER 本人的 read.own/request.own、MANAGER 实店的 read.store/review.store；经理本人经纪业务仍须有明确本人权和真实 BROKER 身份。新费率权与3.1佣金异议/确认分离。

Store/主管阅读逐笔按当下来源、请求侧主办人、签名公司/当前店、有效关系范围和角色权重新验证；本人侧私有审批历史不向不相关经纪泄露。当前负责人变动经已生效的中央交接确证后旧审批不支持新负责人，真实接手人新申请；没有中央可信证据不猜，原签约和历史业绩归属不回写。费率理由只存受限业务账。现行资格返回当前本地计划是否齐备，正式写仍再次现实核证，不可将一次只读结果当成持久授权。

## 实际入口与事务

- Listing 原单经纪草稿/双经纪协作共用费率服务：`GET /listings/{listingId}/signing/fee-rates/{sourceKind}/{sourceId}/v1`，`POST .../{side}/request/v1`，sourceKind = DRAFT / COLLABORATION，sourceVersion = 原真实房源版本。普通审核 GET `/listings/commission-rate-reviews/store/v1`、`/{proposalId}/v1`、POST `/{proposalId}/review/v1`；同一业务方法独立主管范围 GET `/supervisor/v1`、`/{proposalId}/supervisor/v1`、POST `/{proposalId}/supervisor-review/v1`。精确字段、原键及返回见本专项 contracts/README.md 和替换后的佣金Schema费率四定义。Listing沿原 ApiResponse 封装、no-store。
- 真实 Auth 管理 raw DTO：`/auth/authorization/commission-rate-supervisors/v1` 列表/提交，`/candidates/v1` 精确候选、`/{relationId}/v1` 本单读取、`/{relationId}/review/v1` 当前独立复核。只有实际有权配置/复核者可读管理历史，不从用户名、管理员称谓推导权限。仅配置人可取当前公司候选，不开放通用用户管理。
- 正式提交前原现行 Gateway 可信请求经过独立 Listing→Auth 短时签名核验。只对实际已调费侧核原批准人/当前资源/直属关系及准确申请摘要、两侧实际身份；默认免额外审批侧不额外调用。原房源事实锁串行申请、审核及正式发起；锁内比较锁外短证、原批准动作的精确版本/摘要/审批人/理由/时间、当前日店凭证，业务事务最终写入前再次核同次证明未过期，超过有效期拒绝整笔。本域事务不宣称跨数据库全局原子；目标网络与时钟需实际验收。首次正式登记同事务写唯一费率冻结、原签约固定费率及原金额/业绩店，补正金额仅新金额版不修改费率。正式写和费率审批既有请求回执严格同键同内容、历史不回写；发生 HR、角色、原店、主管关系漂移或旧审批失效拒绝新提交，旧真实回执依法读取不得借重放新写。
- 三项受管迁移3880/3890/3900：原提报、动作、冻结及直属关系账，独立角色目录/精确默认分配及现行授权版本出站，旧审计不删。SQL明确列名、唯一键、真实校验探针；现行Compose Auth/Listing共用原项目自身受管数据库身份，本轮不扩数据库授权。部署原默认关闭；实际目标须由获权运维提供独立服务私钥、公钥、统一安全游标密钥及原可信 Gateway/日店/其他依赖，`docker-compose.commission-rate.yml` 仅显式选择时给 Listing 专用私钥只读挂载，主Compose不自动开启或创建密钥。独立配置缺失时新调费拒绝，严禁默默绕过既有调费；原默认无新计划的既有签约保留。专用ACL仅 CHECK_LISTING_COMMISSION_RATE_STORE/Listing受众和精确8业务权限；不含管理配置权。
- 既有3.1两侧生成/确认、HR当前办理人与原日期归属、2.3过户及候补、3.2统一经营事件保持，未扩大3.5退款、3.6外部受访凭证或目标部署。

## 已通过的组合取证

- 独立实际 Auth H2 治理2/2：有效真实 bearer、明确配置角色及独立复核、候选精确搜索、配置待审无效、反复同键只读、独立确认有效、撤回待审保原权与实际复核才失效、不同公司及无可信根身份拒绝、过期、角色撤权和实际店变更、过时版本及旧历史保留。迁移二次执行不重复授予。
- 独立 Auth+Agent 14/14：真实身份及即时签令、普通本人/同店/直属上级权限、过期/其他店/错误直属关系/原版本拒绝，经理自己不能自审，当前原签约准入可发独立短证，Studio无角色名捷径；Listing实际签名 HTTP/H2 5/5（恢复150、独立侧、已生效中央交接、有效直属关系漂移拒、原审核动作摘要异常不冻结）；原控制器映射2/2。最后总回归按模块去重，不与这些专项数字机械相加。
- 合并的可复跑脚本 `scripts/verification/run-sales34-composed-acceptance.sh`；标准 Java17/Maven缓存、安全合成数据和本机原生IPv6回环。如果使用缓存，传现有 Maven offline/settings 参数；不要开启实际目标网络。19/19前置构建/测试通过，脚本 exit0 五标志：
  - SALES34_DEFAULT_SIGNED_NO_MANAGER_ACTION_NATIVE_AUTH_OK
  - SALES34_SINGLE_TWO_SIDES_RACE_FIXED_FEES_CORRECTION_COMPLETION_EVENT_OK
  - SALES34_DUAL_INDEPENDENT_MANAGER_RESET_AND_REAL_DAY_STORE_MOVE_OK
  - SALES34_MANAGER_DIRECT_SUPERVISOR_GOVERNANCE_REVOCATION_REFREEZE_OK
  - SALES34_NATIVE_AUTH_SIGNING_RATE_COMPLETE_AND_EVENTS_OK
- 真实原生 Auth Dubbo、Listing签名HTTP、真实 Auth bearer管理；单经纪双侧高低费率、原签约锁竞争、正式审批后晚到拒绝、原合同补正、真实过户及两侧佣金独立确认和经营事件受控ACK；真实跨店双经纪当前经理各自批准、恢复150再审批、真实调店后旧店批准失效并原业绩店不搬动、权限撤回；经理的真实职能部门直属上级、配置PENDING→ACTIVE、本人/同店代审/其他主管拒绝、正式撤回后原批准冻结拒绝、换真实直属关系与新版本审批后签约，旧历史保留。实际客户核验采用合成签名替身，MySQL为H2、RocketMQ为受控ACK，不能声称真实目标跨域/Broker。组合取证日志 SHA256 `9fd99b44db0d57eb7cd37404a7bb932ef5895b07dbd0b4278055cfba203ee641`；与合并候选相关生产源码及迁移逐文件字节核对一致。

## 前端与结构验收

最终前端精确树 `55a64b7eebe11fa317d3b4229fa65916054a81bc`（生产src树 `741629a57fe8fd02fb6f87975ffabc2963d48858`）。Vue-tsc/Vite 默认1930模块、V2隔离1932模块；真实 Vue/Chromium 受控API 原66/66＋专项5/5＝71/71，V2 1/1。原批首轮60/66，6项实际 Chromium context 启动/关闭故障均保留日志，原源码、构建、断言独立复验6/6成功。新实际界面通过四个费率主链标志（本人双侧、不同经纪双侧、恢复默认及原快照竞态、原冻结不改、无权限不给新操作、真实直属关系范围/撤权）、精确 Auth raw DTO配置/独立复核、撤回及丢响应原键回读，原签约和用户管理回归通过；不宣称真实目标Gateway或MySQL。

本地无网络结构核验：382/382受管迁移的真实文件/规范LF SHA256；本地18个实际费率Schema正/反例、销售专项42需求/112场景WHEN/THEN结构、5项部署YAML解析及独立服务ACL/可选只读密钥挂载静态核验通过。不重复先前因CLI外部传输风险被审查拒绝的严格OpenSpec命令，不冒称这次严格全仓通过。

## 最终后端集成回归

同一集成生产源码两批完整取证（仅测试执行分段，不改变产品）。首轮10模块：Common、Common Memory、Common Skill、Common A2A及Auth共835项，条件跳过2项，0失败/错误；Agent完成91类471项，15条件跳过，0断言失败，剩余3个类前同一测试JVM heap耗尽导致构建中止，Listing未开始。保留首轮日志 SHA256 `787bf596a4c57f63472ff48e140348f78d1cac32f8c43e33383a7b1821674a6a`。随后只分配新测试JVM 2.6G复跑缺的3个Agent类45/45、完整Listing 576（575通过、1条件跳过），9模块 BUILD SUCCESS，退出0，日志 SHA256 `1f112a5818c9018b8d1b8b7696697ed9d3444f5c525b29f9f2a9be5163f2b606`。不重复累计已通过类、不把资源中止冒充成功；未修改业务逻辑，未扩大原授权、时效或测试门禁。最终按实际 Surefire XML 去重：Common236/1跳过、Memory3、Skill54、A2A203/1跳过、Auth339、Agent516/15跳过、Listing576/1跳过，共 **1927项、1909通过、18条件跳过、0失败/错误**；独立组合四场景保留单列实证。

3.4 已按用户确认规则完成分层开发验收；目标 MySQL 实际迁移、真实 Gateway/跨服务网络、正式组织及实际角色配置、专用密钥及时间一致性、真实 RocketMQ Broker、目标部署联合验收均未执行/未关闭，保留4.x上线门禁。按用户此前确定不重复 Dot 本机真实 MySQL netlink EPERM 或绕过其限制。本项不开放3.5退款或3.6外部受访；未实际部署。
