# 销售 2.3：私有过户材料、独立审核、作废及原真实性复挂牌

## 用户确认、本轮范围

基线 dev-fix `98ec153fb95180fdf4e6833fd1ef82ebe1dc93e6`（销售 7/19）。2026-12-28 14:16（UTC+8）明确确认两项：首版有界 Listing MySQL 私有原件，不建 MinIO；保留原过户办结事实及原挂牌版本，管理员显式授权发起、独立获权审核员确认作废后回已登记，按原真实性审核重新挂牌。复用原签约、唯一主位、候补、原签名业务入口和已归档营销事实；不开发销售 2.4/2.5/3.2。只用隔离合成材料与账号，未接真实数据。

| 规则 | 落地 |
| --- | --- |
| 原件、说明与版本 | 每件 5 MiB 内、每次材料版本最多 5 件，512 KiB 分块、SHA-256、受限格式、同笔实际经办。文本或完整原件至少一项。原摘要 v1 保留；含原件时确切清单与各文件元数据摘要共同绑定。原受理/同键、旧材料与退回原因保留。上传储存不代表成交。 |
| 原件安全 | 仅现时获权本笔本人或独立专项审核读入口，非普通明细/排行或管理员名称；按具体 submissionId、attachmentId 核验；不生成公开 URL、媒体记录或营销素材，不在服务端渲染，响应 attachment/no-store/nosniff。申请中未绑定暂存允许本人显式丢弃，已绑定不能删除；只回收确切同笔、同经办超时且未绑定暂存。 |
| 过户审核 | 现行公司范围、过户专权和买卖双方/实际接手人独立排除。审核 READ 与 RETURN、COMPLETE、TERMINATE 分离；只批准当前完整材料版本。退回必有理由，原主位及候补保持，补正同单新版本。终止允许未提交/已退回等未办结原主位，精确释放，旧决定重放不影响后来签约。 |
| 原成交事实、作废和复上架 | 原办结仍是唯一成功真源，不强制写 SOLD 或改变原挂牌版本，按原候补规则封存与通知。作废发起需独立权限和理由，不改变主位；不同、与经办独立且当前获权的审核员确认确切提案和成交摘要，事务内登记取消及原主位释放、OFFLINE、真实下架快照、状态流水、索引 Outbox 和效果账；不动原成交、审批、材料、已封候补/提醒。仅真实 RELIST 房源真实性审核后恢复在售及预约；旧作废标记无真实效果不能冒称已恢复。 |
| 历史与授权审计 | 经办和专项分别核本笔实际权限的完整材料版本、旧退回/终止/办结/作废原因、原人员/时间和当下状态；历史动作不提供新操作权。提交、退回、确认、终止同事务保存签入的权限修订/世代/权限快照摘要、实际用户及签入公司/业务身份；作废原因及其两个动作授权版本单独追加。缺证旧数据不补、不存访问凭证原文。 |

## 现行 API 与配置

- 原经办 `/listings/{id}/signing/registrations/{signingId}/transfer-submissions`、`/correct-returned`、`/current` 保留，新 `/attachments/chunks`（Base64 有界分段）、`/attachments/{attachmentId}/discard`、`/history`、`/{submissionId}/attachments/{attachmentId}`。提交增加可选 `attachmentIds`。请求体上限仍为原全局 1 MiB。旧纯文本协议不变。
- 原专项 `/transfer-review/current`、`GET /listings/transfer-review/queue`、`/return`、`/confirm`、`/terminate`、`/completion`；增加 `/history`、`/submissions/{submissionId}/attachments/{attachmentId}`。待审队列仍只列 SUBMITTED，具有现行终止权的独立人员能读对应未提交/退回当前原批准主位；实际写操作逐次核权。历史响应区分 `authorizationHistory`、真实 `canReadAttachments`、每个材料的版本和独立动作。原已办结回执不被后续作废替换。
- 原 `/transfer-review/completion/{completionId}/void` 增发起原因、独立双方及时间、确认/发起门禁、`effectApplied`；确认走原 `/{proposalId}/confirm`。原版仅有作废标记时不补造效果或理由，不能借旧标记恢复预约。
- 权限全部复用既有 `listing.transfer.evidence.write.own`、`listing.transfer.evidence.review.read`、`listing.transfer.evidence.return`、`listing.transfer.complete`、`listing.transfer.terminate`、`listing.transfer.void.initiate`、`listing.transfer.void.confirm`，不自动赋予 ADMIN、MANAGER、BROKER 或其他角色。实际公司范围与 completion/return/termination/void 原开关按目标授权配置；任何历史读取不赋新写权。普通具有交易明细权但没有独立材料专权的角色不获原件，经理经营明细读模型的真实目标接口留后续专项实际核验。
- 受管迁移 3670 追加六张私有原件/作废及授权审计表，无旧状态删除、回填、重授、生产字段覆盖。原有旧理由缺失的待审作废不猜补。真实作废新效果写入来源版本、旧主位和原批准/成交、实际索引事件与真实状态记录。真正上线仍需单独核准。

## 分层验收

- 最终源码真实签名 HTTP/H2 `ListingSigningRegistrationTest` 75/75 通过：包括分块重放、未完成不能绑定、不可篡改、附件仅方式提交、格式/完整摘要/路径/大小/数量反例、未绑定丢弃幂等、绑定禁止删除、同笔及跨公司/无权/仅交易明细拒绝、旧原件保留、新版补正、当前独立专项审核、无材料终止、确切历史及原授权审计、双人独立作废和原办结状态版本不变、原真实 OFFLINE→RELIST→ON_SALE 后预约恢复、旧审批同键重放。真实驱动层事务使用合成账号及 H2，不宣称真实目标网关/组织数据。
- 受管 MySQL 初始化探针检查明确 16 个 INSERT、17 行逐列和逐值数量精确对应现行真实 DDL；在独立 H2 加载实际受管表及必要的 SQL 方言函数适配后真实执行返回 `1/1/2/1/0/0/0`：作废发起保留主位、私有完整原件、原动作两条授权审计、原成交不改且实际作废效果、原主位释放，事务回滚后两账为零。正常 MySQL CI 运行同真实脚本，无真实原生 MySQL 或生产写入。（原 Dot 环境 EPERM 按用户指示未重复尝试。）
- 最终运行源码树 `93ee2b37d3e270bb0dd2846a66fb5aeb8960276f`（后续仅验收文档、任务勾选及原生演习核验脚本更新）同源十模块全批去重 **2156 项，2127 通过、29 条件跳过、0 失败/错误**。Common 相关 494（2 跳过，含无独立测试的 SDK patch）、Auth 323、Listing 552（1 跳过）、Customer 213（3 跳过）、Marketing Content 574（23 跳过）。Listing 双人作废真实 MyBatis/H2 7/7、原 HR 预约责任 3/3、原候补状态 3/3；75 条签名 HTTP 全过。第一次 Marketing 全批 574 有 10 条旧隔离测试因未配置明确回环 `DUBBO_IP_TO_BIND` 启动保护拒绝，并非业务断言错误；同树独立工作目录设真实回环绑定后完整重跑三类：`HrHandoffRegistrationControllerTest` 2/2、`DraftImageLibraryTest` 36/37（1 条件跳过）、`MarketingDraftWorkflowTest` 54/56（2 条件跳过），三个 Maven 进程均 BUILD SUCCESS。逐一比对三类原与复验 testcase 标识完全一致、全部 10 个原错误已验证通过；其余原始全部通过结果保留，不降低保护、不改产品或删测试、不重复计数。首次全 reactor 因上述旧环境保护错误退出非零；最终去重分层验证通过。
- 前端最终候选树 `5fc3339f39b468c8e84c26d1d5b958937fa23ad5`，Vue/Vite 1897 模块构建通过、真实 Chromium 受控 API 全批 40/40；含 2 件附件按 ID 集合核对、原文件分块重放、大小拒绝、浏览器不留原文件内容或明文文件名、办理中终止、双人作废与旧原件历史/实际授权快照、原独立真实性复挂牌。一次旧浏览器脚本新页启动环境故障原记录保留，独立重开通过；不是业务失败。未执行实际目标浏览器到真实 Gateway/MySQL。
- OpenSpec 严格 47/47、受管迁移 359/359、MySQL 检查 Shell 和原生暖冷 Shell/Python 语法检查通过。原生营销暖冷脚本已适配新增原作废理由，并在暖/冷读同时核效果、OFFLINE、原主位释放及原成交不变，未实际启动原生 MySQL 或目标链。原合成真实 native 门禁保持，不使用先前旧脚本结果冒称本轮目标环境已验收。

> 保留真实上线门禁：目标 MySQL fresh/upgrade/repeat、真实角色配置与 Gateway、私有存储备份/恢复和原跨域真实链实例，真实经理交易明细数据消费者、实际承接者终态原件有效证明；已验旧候补/营销设计不等于当前目标已部署。2.5 的新旧周期实看自然日分类、2.4 案例和访谈接通、3.2 原月回算另行验收，不因本任务完成假勾。文件只作为私有附件下载，未承诺完整内容解析、恶意代码扫描或服务端在线渲染。
