# 成交案例双图审前冻结：内部契约草案 v1

范围：营销 OpenSpec 3.3。原审核和发布接口仍只接受单图。本文描述**原作者私有的双图审前证据及签名 API**，不是已授权素材或可投递方案；不代表目标环境已部署。现有 `image-review-packets`、Supervisor 的 `image` 和 MQ 单图消息保持不变。

## 一份证据，两张有序图片

服务端根据已签名的请求确定作者，不接收客户端自报身份。采用现有成交候选的稿号、当前修订、正文摘要、Listing 版本和过户办结依据。两个候选必须是该作者此份成交稿**同一个当前修订**下的已有候选；按用户明确选择的顺序组织：

| 组级证据 | 逐项证据 |
| --- | --- |
| 作者 ID、稿号、修订、正文摘要、Listing 版本、过户办结依据 | 位置 1 或 2、候选号、图片 UUID、图版、原图 SHA-256、带标预览 SHA-256 |

1. **预览**：用现有服务回读每个候选并重新校验实际图片版，再生成带可见标记的 PNG。待两张可读且各自字节摘要吻合，才把它们作为该次确认的输入。单张已就绪不代表图组就绪。
2. **审前冻结**：写入前重新验证当前稿、作者、成交依据和逐图现行版本。拒绝任一项缺失、图版/预览/交易依据不符、跨稿/跨人或重复候选号和图片 UUID。即使版本不同，同 UUID 也不能重复入组。两张同序一起落账或都不落；预览渲染、Auth/Listing 外部核验不持本地写锁。组内展示顺序与数据库锁顺序独立。
3. **回读**：回读按组编号返回原顺序和原冻结 PNG 或其不可变对象引用；逐项校验字节。缺一项、摘要损坏或图序不符时不返回可用组，也不现场重渲染替代冻结版。稿件升版之后，旧组只能在权限允许时查历史，不能作为新修订的送审依据。相同作者和请求键只允许完全相同的组摘要重放原回执；调序需要新的选择和请求键，不能改写既有组。相同修订、相同顺序和内容但另用请求键会冲突，不为相同证据开第二条记录。
4. **后续另验**：图组冻结不是送审，作者送审回执也不是分派、审核决定、发布确认或用权。逐图用权和最终图文去识别必须覆盖整份确切组，缺一项不放行；本次只有既有本人内部复核权限下的只读待办，没有向其他人分派、登记用权或 MQ 入口；人工内部确认用独立回执。

## 原作者通过 Gateway 冻结与回读

所有路径在 `/marketing/drafts/v2/trade/{draftId}/image-group-evidence` 下。沿用交易稿本人的权限：`marketing.draft.write.own` 和房源读取权限，仍需稿件归属本人；部门用权权限、普通房源读取权和同门店身份都不能代替作者。请求不接收作者 ID、稿件外部事实、审核状态或渠道。

| 方法与后缀 | 请求与回执 |
| --- | --- |
| `POST`（无后缀） | 只接受 `{requestId,revision,contentDigest,images}`；`images` 恰好包含两项，按已核对的预览顺序，每项仅 `{candidateId,imageUuid,imageVersion,imageHash,previewSha256}`。发送此请求就是明确选择冻结证据，不自动送审。|
| `GET /{groupId}` | 按原编号读该稿的私有回执（包括历史版）。 |
| `GET /{groupId}/previews/{position}` | `position=1` 或 `2`，返回原冻结带标 PNG 和 `X-Marketing-Preview-SHA256`，不回源重渲染。 |

JSON 成功返回既有 `ApiResponse`；数据含 `groupId`（`mtg-`）、`draftId`、`revision`、`contentDigest`、`listingVersion`、`basisRef`、`groupHash`、`savedAt`、有序 `images`、`status=FROZEN_BEFORE_REVIEW`、`publishable=false`；三个接口均为 `private, no-store`。请求字段严格，不接受重复/额外字段、尾随 JSON、类型转换或不足两项（400）。签名缺失（401）、归属或权限不符（403）、旧版/错摘要/同键调序（409）、冻结证据损坏（503）均不返回可用证据。PNG 返回 `nosniff` 并禁止执行内容。组号不能代替单图 `mtp-` 包号。

## 原作者明确送审及状态回读

冻结之后，原作者用同一个签名入口的 `/{groupId}/review-submission`：

- `POST`：仅接受 `{requestId,revision,contentDigest,groupHash,confirmSubmit:true}`，布尔值必须明确为真。服务先查确切证据、现行草稿与成交依据，再在稿头锁内确认两张图的版本，并与纯文案和单图送审互斥。进入送审的是这一份完整图组，不认另一个顺序的摘要。响应是固定 `mgs-` 回执，状态 `SUBMITTED_AWAITING_REVIEW_ROUTING`，`publishable=false`；同人同键原样重放可以查原回执，换内容、换键重提同稿或旧版新提交返回 409。
- `GET`：仍限本人。返回 `NOT_SUBMITTED`、`AWAITING_REVIEW_ROUTING` 或 `HISTORICAL_SUBMISSION`，以及 `currentRevision`；有提交才附原回执。稿件升版后旧回执仍可查，但不当作当前待审。该状态描述作者提交及稿头，不是实时用权或审核员的工作队列。部门用权者不能凭该权限查看私稿或代提交。

## 本人内部去识别待办（只读）

沿用单图人工去识别的本人权限模型：Auth 签名需有 `marketing.draft.review.own`，并校验本人草稿写权、房源读权和稿件归属。普通作者（没有该专项权限）、其他经纪人、同部门用权者、非作者管理员都不能读审核视图。不新授角色，不分派给第三方；有权管理员登记或核实用权仍是另一个动作。

- `GET /marketing/drafts/v2/trade/{draftId}/image-group-review-tasks/current`：先按归属、现行稿版和两张当前图版过滤，返回零或一条摘要；不读 PNG，不逐条调用 Listing。
- `GET /marketing/drafts/v2/trade/{draftId}/image-group-evidence/{groupId}/review-readiness?submissionId=...&groupHash=...`：必须精确匹配本次送审编号与有序摘要，参数不重复。服务复验权威成交依据、现行稿与逐图版，回读验证两张冻结 PNG，返回 `READY_FOR_OWNER_INTERNAL_REVIEW`、确切任务与按原位置排序的两个带标摘要。只读返回，不保存人工决定。权限不足返回 403；错号、换摘要、任一图版失效或草稿升版均不能进入现行复核。

## 本人明确确认整组图文已人工去识别

在原组号下调用 `POST /marketing/drafts/v2/trade/{draftId}/image-group-evidence/{groupId}/internal-confirmation`。沿用本人专项复核资格，调用方先人工查看确切正文和两张带标图。请求仅接受 `{requestId,submissionId,revision,contentDigest,groupHash,previewSha256:[第一张,第二张],humanReviewedDeidentification:true}`。不接受默认确认、字符串布尔值、漏图、调序或由读取就绪自动确认。

写入前重查成交依据、现行稿、图版以及原冻结字节摘要；并发同键只返回一份 `mgc-` 回执，不同键重做返回 409。回执记录原提交身份、当前精确证据与次序，状态 `INTERNAL_DEIDENTIFICATION_CONFIRMED`、`publishable=false`。同路径 `GET` 只允许本人复核角色读取原回执；升版后显示 `HISTORICAL_INTERNAL_CONFIRMATION`，不再作为当前稿的复核结论。同号只恢复原历史回执，不能传播到新稿。已确认项目退出待办；回执不是独立终审、逐图用权或 MQ。该送审号不能再被退回。

## 本人明确退回及历史回查

原组号下的 `POST /marketing/drafts/v2/trade/{draftId}/image-group-evidence/{groupId}/findings` 复用本人去识别复核身份。请求仅接受 `{requestId,submissionId,revision,contentDigest,groupHash,previewSha256:[第一张,第二张],confirmReturn:true,reason}`。布尔值必须明确为真；`reason` 为既有结构化原因之一（地址定位、人脸或联系方式、证件交易资料、组合可识别、缺用权证据、仍宣称可售/可约）。不接收自由文本或原件。仍查验现行过户依据、稿件和两张带标图；不是无人自动打回。

确认与退回共用一条决定记录和请求键空间。相同请求、组、内容和原因只恢复 `mgf-` 原回执；换原因、用同键做相反决定、或已决后另换键均返回 409。决定保留角色、原送审号、冻结图文以及具体更正提示，`publishable=false`；退回从待办移除。既有 `mgc-` 确认回执及编号通过加法迁移补齐互斥位置，不改旧表和回执。 目标环境开放写入前须确认所有复核写入口已切到同版；旧制品与新决定台账混跑、回退未验。

同路径 `GET` 仅对有本人复核权的原作者回查；旧版显示 `HISTORICAL_INTERNAL_FINDING`。另存在现有草稿接口明确生成新修订，然后独立选图、预览和送审；不会替换旧组或复用旧决定。后续用权仍需独立核验，不会因另存或退回记录存在而授予。

## 摘要测试向量格式

对下列嵌套 JSON **数组**（UTF-8、无 BOM/空白，整数十进制，现有 ASCII 标识原样、字符串按 JSON 规则转义）取 SHA-256 小写十六进制。位置从 1 开始，不按 UUID 排序。请求键、保存时间和回执号不改变内容摘要，组摘要本身不授予任何权限。

```text
[["marketing.case.image-group:v1",author,draftId,revision,contentDigest,listingVersion,basisRef,2],
 [1,candidateA,uuidA,versionA,imageShaA,previewShaA],
 [2,candidateB,uuidB,versionB,imageShaB,previewShaB]]
```

`TradeMarketingDraftHttpTest#proposedCaseImageGroupBindsOrderedLabeledPreviewsAndDoesNotCreateAnApproval` 使用现有签名草稿和私有预览 HTTP 入口获两份不同的带标字节，再用验签上下文直接调用内部服务，验证两份字节一同写入、同键竞争只产生一个原回执、过期与不完整输入不写入、跨人和错位损坏无法回读。组表同时约束两项和原作者；签名 HTTP 入口供原作者冻结、明确送审、回读且默认不可发布；没有跨人分派、发布终审、用权或 MQ 消费者。后续任何可产生业务决定的消费方都须重新核验当次稿件与权限，不得把这份冻结的历史证明当作实时的 Listing 或用权授权。

默认测试使用 H2；专项测试可由已运行受管清单的隔离回环 MySQL 提供 `BK_CASE_GROUP_TEST_PORT` 与 `BK_CASE_GROUP_TEST_SECRET`，使用临时 `bk_case_group_probe` 账号且需求涉及的三张核心表必须为空。只单独执行上述专项方法；不要指向已有业务或共享测试库。

## 站内逐项用权的权限与数据契约

只接受 Auth 已验签的站内身份、同部门现行渠道绑定、`marketing.campaign.rights.review` 和该账号的 `RIGHTS_REVIEW` 明确授予。当前还要求原经办人保有同账号的 `PUBLISH` 授予；管理员身份、同门店、可看原件或原作者身份都不是用权凭据，作者不能给自己的图组登记。不开放用权待办搜索、组枚举或其他人的私稿读取入口。

- 用权标的是确切账号及绑定版本、稿号和当前修订、图组有序摘要、原送审和人工去识别确认号、用途 `TRADE_COMPLETED_CASE` 和位置。位置 0 为正文摘要；位置 1/2 分别取 UTF-8 字段以换行相连的 SHA-256：`trade-case:group-image-right:v1`、组摘要、位置、候选号、图片 UUID、图版、原图 SHA-256、带标预览 SHA-256。权限标的含完整组，不可拿单图包或另一位置的摘要代替。
- 数据库事务内复核当前稿、原决定、确切正文及两张图的本地原始来源与当前版本。先前按内容原因退回过的同稿原样组合，换修订、候选号或调序仍不进入登记；只有「缺用权证据」退回不按内容封锁。本段不声称为本次调用取得了实时 Listing 业务事实，不能代替终审和入队再核；也不做全库的相似图文判断。
- 有权人员须明确确认自己核验过许可，提供受控证据引用和到期时点，不上传许可原件。此记录是该管理员的核验事实，不是系统对外部文件鉴真。通过下述精确引用交接标的，不开放原稿或图片读取权。
- 同账号、同人员同请求键只恢复同一条权利；改证据或改项拒绝，撤回后重放仍为已撤回。覆盖检查只统计同账号当前绑定的正文、第一图、第二图三项均匹配且有效的记录，不返回正文、图片或证据引用。下一阶段独立终审必须拒绝未齐状态；齐全也不自动终审，所有返回 `publishable=false`。无终审消费者、发布准备、MQ 或小红书调用；旧单图路径及权限不变。


## 部门用权管理签名 API

以下路径在 `/marketing/publication/channels/{accountId}/rights/trade-case-group` 下，均为 JSON POST，响应 `private, no-store`。三条路由共用现有 Auth 签名和账号授权，不新增或默认授予角色。经办人可把原 `internal-confirmation` 回执中的六个字段组成确切标的，在已有业务沟通中交给有权管理员；没有自动转派或批量搜索。管理员凭此引用及其账号授权只能读取分项摘要和覆盖状态，不能回查图组或私稿。

| 路径 | 精确输入 | 成功结果 |
| --- | --- | --- |
| `/inspect` | `{expectedBindingVersion,target:{draftId,revision,groupId,groupHash,submissionId,confirmationId}}` | `{purpose,partHashes,coverage}`。数组位置 0/1/2 对应正文/第一图/第二图；逐项为当前且未撤回的许可覆盖，不返回核验人、原文或图像。 |
| `/parts` | 核对输入加 `{requestId,position,partHash,purpose,evidenceRef,expiresAtEpochSecond,evidenceVerified:true}` | `{rightId,status,publishable:false}`。仅按管理员实际核验单独登记；缺项不会报齐，同键原样可回查。 |
| `/parts/{rightId}/revoke` | `{expectedBindingVersion,confirmRevoke:true}` | 记录撤回；重放不恢复许可或改历史。 |

错签名、角色、同部门账号授权、当前稿件或精确图组不给数据。字段必须显式且类型正确，不接受额外字段、重复键、尾随数据、任意图文或原件。历史稿不能拿来续登记。仍没有独立终审、组发布准备或双图 MQ，覆盖齐全不等于批准。

## 独立终审前的本地证据核验（无对外接口）

终审候选必须明确复核本次确切图文，并分别传入正文、第一图和第二图的许可编号，三号互异。沿用现行账号绑定、用权审核操作和明确账号授权，拒绝原经办人。事务内按渠道、稿头、两张图版、三条确切权利顺序保护一致性；不因分项覆盖齐全而自动替换某条许可。任何错位、错账号、稿件或图片升版、过期、撤回都不能出核验结果；同一原输入生成相同摘要。替换一条合法许可必须生成新的核验摘要。摘要还绑定本地记录的房源 ID/版本及过户依据，并附三项最早到期时点。

这一步只产生 `LOCAL_EVIDENCE_VERIFIED`、`publishable=false`，不新增终审记录、对人开放稿件或触发 MQ。原 Listing 候选核验按签名实际用户、房源读取权和本人草稿写权执行。部门用权角色单独持有的资格不能代用；不冒用原经办人签名，不为此授予全量房源读权。正式终审还需要在该角色边界内取得权威成交核验与可供终审人实际复核的适当证据。

## 原经办人重查实时过户依据

`POST /marketing/drafts/v2/trade/{draftId}/image-group-evidence/{groupId}/source-proof` 只接受
`{requestId,revision,groupHash,submissionId,confirmationId,confirmRefresh:true}`。沿用原经办人签名的本人草稿写权和房源读权，不以管理员身份代查，其他人不能读取或重查此图组。字段没通过精确校验、跨人、稿件或任一图版变化、旧或退回组，不签发来源回执。

服务器先确认当次人工决定、当前稿和两份冻结材料；在本地事务外以同一已验签身份调用真实 Listing，仅核对同房源、版本、成交营销用途和过户办结依据。RPC 成功之后重新锁定并比对准确组，才写来源回执。Listing 的 `observedAt` 是过户发生时间，不是本次核验时间；凭据从服务端本次查询开始最多有效 30 秒。同一请求键只在原回执仍有效且组仍是当前准确目标时恢复同一结果，不续期；过期必须明确用新键再次查询 Listing。拒绝客户端传成功、有效期或过户资料。

最小响应为 `{proofId,groupId,confirmationId,checkedAt,expiresAt,status,publishable:false}`，状态 `LISTING_TRANSFER_VERIFIED`、`private, no-store`。它不是账号发布权或终审决定，不返回经纪人、客户、地址、实际过户原件、正文或图片。当前没有跨角色消费路由；终审以后必须独立核用权、绑定、角色和该回执的当前性，不能以旧回执或历史台账续任。

独立终审实际应看到准备发布的去识别标题/正文和两张按原顺序排列的带标预览，逐一核对确切冻结摘要并明确点击决定；仅见摘要不是人工已复核。届时待审人只能在同部门确切任务中读该脱敏组合，不可浏览私稿、原图、附件或其他历史素材。本阶段未开放该阅览或终审。

## 独立终审人阅览当次已脱敏组合

路径均在 `/marketing/publication/channels/{accountId}/rights/trade-case-group/preview-handoffs` 下，只走站内签名，不设列表、公开链接或自动通知。当前账号的原经办人须具有本人草稿写权、当前 `PUBLISH` 授予，且明确指定该绑定下已有 `RIGHTS_REVIEW` 授予的非本人身份。接收方每次请求时才最终核对其本人签名、同部门、专项操作和现行账号授予；链接或账号管理员头衔都不授予访问权。

| 方法及后缀 | 契约 |
| --- | --- |
| `POST`（无后缀） | `{expectedBindingVersion,target:{draftId,revision,groupId,groupHash,submissionId,confirmationId},requestId,reviewerUserId,confirmShareReviewedCombination:true}`。仅交接已人工确认且当前的确切组，签发 30 分钟阅览号。相同原请求恢复原号，不能续期或换人；同账号绑定及组同时只有一份有效阅览交接。第二人须由原经办人先撤回或待旧号失效，再用新请求明确交接。 |
| `GET /{handoffId}` | 仅被指定的终审人可读目标的已脱敏标题/正文、组与正文摘要、按原顺序的两张带标预览摘要。没有编辑页入口、来源对象地址、原图、图片候选详情或签约过户资料。 |
| `GET /{handoffId}/images/{position}` | `1` 或 `2`。每次重检权限与整组当前性，再返回该位置的原冻结带标 PNG 和 `X-Marketing-Preview-SHA256`；不现场渲染、不返回原图，不能混用另一个组的图。 |
| `POST /{handoffId}/revoke` | 原经办人提交 `{expectedBindingVersion,confirmRevoke:true}`，撤回后原号不能继续读或恢复。 |

所有成功响应 `private, no-store`，不返回发布资格。错受托人、跨部门、任一相关账号授予失效、解绑、图版或稿版变化都不允许继续读。同一浏览器已下载的内容无法由撤回远程抹掉。阅览不能代替明确的独立终审决定，也不签发任何写入或发布许可。下一独立终审动作仍须核对终审人实际看过的原组合、三条现行用权及短时权威过户来源；阅览入口本身不写终审台账或发送消息。

## 明确独立终审：只记审核决定，不入队

指定受托人通过 `POST /marketing/publication/channels/{accountId}/rights/trade-case-group/preview-handoffs/{handoffId}/final-decision`，人工核对预览后提交：

```text
{expectedBindingVersion,requestId,groupHash,contentDigest,
 orderedPreviewSha256:[第一图摘要,第二图摘要],sourceProofId,
 bodyRightId,firstImageRightId,secondImageRightId,confirmDeidentifiedCombination:true}
```

系统在同一事务内锁定现行签名授权、交接和稿头，再逐条核原确认号、当前稿与两份原带标预览、顺序及正文摘要。三条确切用权须各自有效且对应正确位置；不能从覆盖标志自动挑选其他权利。另按原稿所有者、组、确认号和服务端证据摘要核对当次真实 Listing 短时凭据，管理员不得代用作者身份或录入自报来源。阅览及登记不会自动终审。

`APPROVED_INTERNAL` 回执为 `{decisionId,approvedAt,status,publishable:false}`。相同完整请求且各项条件仍现行才原样回同一回执；同键改源、图序或权利被拒，另换请求号也不能给同一绑定和许可组合重复盖章。失权、旧稿、撤回交接或源证明过期后不再返回可用的当前回执，但原决定历史不改写。旧单图不能代办该决定。终审入口本身不做发布准备、不投递 MQ、不证明外部渠道成功；后续独立重查终审、用权和确切图文。

## 同原经办人的双图发布准备（只核验）

`POST /marketing/publication/channels/{accountId}/trade-cases/group-preparation` 只接受
`{expectedBindingVersion,decisionId,target:{draftId,revision,groupId,groupHash,submissionId,confirmationId}}`。
只有签名原经办人持现行账号的 `PUBLISH` 及本人草稿写权能调用。只从该账号及绑定版本的双图独立终审读取原三条许可、原阅览交接和过户核验；不接受传入替代许可、文件、渠道凭据或单图终审号。持锁重核当前草稿和原冻结字节，按原顺序核正文及两张图，原三条许可必须仍有效。撤回阅览交接、解除受托人当时所属的渠道授权、换稿/换图、旧绑定、失权、到期或换新许可均不再沿用原终审做准备。

该环节检查原终审确实落在原交接和可信过户核验各自的有效窗口；两个窗口之后正常结束，不会把历史终审变成实时来源检查，也不因普通调价或下架重查 Listing。与之独立，三条用权到期仍直接拦截准备。响应是原决定号、组和正文摘要、两张有序带标预览摘要及 `PREPARATION_VERIFIED`、`publishable:false`。查询不写计划、终审、投递尝试或队列消息；同请求只读现行事实，不能凭该回执绕过后续明确发布确认和重新验权。

## 双图明确确认与首版 MQ 入队

`POST /marketing/publication/channels/{accountId}/trade-cases/group-enqueue` 在准备入口的完全相同字段之外，仅接受 `requestId` 和布尔 `confirmFirstSend:true`。必须由现行绑定的原经办人用真实站内签名发起。系统独立锁核稿头、原双图终审和过户凭据、两份冻结图及三条在有效期内的确切登记；不消费准备号，不允许换料、换许可或代确认。

单图、双图共用同账号同逻辑稿的首发占用。重放完全相同的请求只读原回执，换模式、稿版或请求号不能补一次首发。先提交一次性发送占用，再重锁验证；发送等待受原权利、签名、占用和三秒上限约束。只有配置主题的实际 `SEND_OK` 返回 HTTP 200 及 `{receiptId,queueMessageKey,status:"ENQUEUED",externalPublished:false}`；无法确认是 HTTP 409 和原消息键，不能自动补投。

MQ 使用独立标签 `CASE_GROUP_PUBLICATION_REQUESTED`、类型 `MARKETING_CASE_GROUP_PUBLICATION_REQUESTED` 与 `schemaVersion:1`。只包含台账/授权目标引用、`approvalId`、`snapshotHash`、`groupRef:{draftId,revision,groupId,groupHash,confirmationId,contentDigest}` 和顺序严格为 1、2 的 `images:[{position,assetId,version,contentHash,previewSha256}]`。消息键等于持久尝试号。禁止上传或携带正文、原图、房源及客户私有资料、用权原件和渠道凭据。只验入队，不扫码、不外发。


## 已入队双图的图片用权反查

`GET /marketing/publication/channels/{accountId}/trade-cases/group-queue/{messageKey}/image-right-losses` 只给同部门、现行账号绑定有发布权的原经办人读取确切双图入队回执。参数是 Broker 原消息键，不是回执号、组号或失权号。未入队、未知回执、旧单图及其他人的消息不返回该记录；不开放正式接手人代查。

只显示原终审准确匹配、在该消息里且原许可已到期或撤回的图片；未失权的同组另一张不列入。结果标明两个原回执标识、经办人、账号绑定、稿版和组，图片逐项含原权利、图位、图版、有效截止和实际终止时刻。若相同账号、绑定、用途、确认组、位置和摘要有另一条当前许可，标为 `ALTERNATE_RIGHT_RECHECK_REQUIRED`，不自动替换原许可或恢复原终审。随后改稿仍按历史快照反查。

回执只证明 `ENQUEUED`，渠道状态固定 `NOT_VERIFIED`。该查询没有撤销、重发、通知或外部核实副作用，不启动已发内容的三天处置时钟；不能用来宣称已发布、已下架或已通知。

### 经办人失权分页

`GET /marketing/publication/group-queue-image-right-losses?accountId=7&limit=20` 不需要预先知道 Broker 消息键。只列当前账号、当前绑定、同部门、原经办人的已确认双图入队记录，且至少一个原图许可已失效。两个受影响的图位仍只占一个清单项。结果为 `{items,nextAfter}`，每个项定义与原键反查相同。按原消息键升序，每页 1–50 条，带上上一页的 `nextAfter` 读取下一页。相同数据下翻页不拆组、不重不漏；若翻页期间有新的撤权，刷新首页重新盘点。查询不授予接手权，不通知、不重发、不启动处置期限。
