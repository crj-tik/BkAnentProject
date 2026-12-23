# 房源与客户接口契约（待完成）

**统一契约入口**：[前后端接口契约 v1](README.md)。本文仍是待完成草稿，不作为字段级契约权威来源。

按当前控制器和数据模型整理；字段必填条件、错误码及全部授权分支尚需与服务实现逐项核对。所有 JSON 返回一般使用 `{success,code,message,data}`，比较报告 PDF 返回 `application/pdf`。当前仓库模板已补齐 Gateway 路由受众；目标环境发布与逐路由运行态验收仍按 [KI-236](../known-issues.md) 跟踪。

## 房源

| 方法和路径 | 请求 | 成功 data |
| --- | --- | --- |
| POST `/listings` | `ListingUpsert` | `ListingDetail` |
| PUT `/listings/{id}` | [CorrectionInput](listing-correction.schema.json)，含 `expectedVersion` | `ListingDetail`，含当前版本及元价 |
| DELETE `/listings/{id}` | 路径 id | null |
| GET `/listings/{id}` | 路径 id | `ListingDetail` |
| GET `/listings/search` | 可选 query：`keyword,status,brokerId,minArea,maxArea,minTotalPrice,maxTotalPrice,verifiedOnly` | `ListingDetail[]` |
| GET `/listings` | 可选 query `keyword`，默认空串 | `ListingSummary[]` |
| PUT `/listings/{id}/status` | `{status}` | 允许的变更仍返回 `ListingDetail`；实际从待上架或已下架转入在售返回 `409 LISTING_APPROVAL_REQUIRED`，不能直接发布 |
| GET `/listings/{id}/delist` | 路径房源 ID | [下架操作预检](listing-delist.schema.json#/$defs/PreflightSuccess)，含状态、原始版本和可下架标记 |
| POST `/listings/{id}/delist` | [下架命令](listing-delist.schema.json#/$defs/DelistInput)，含 `requestId,expectedVersion,reason?` | 当次下架窄回执，跨周期重试仍引用原流水 |
| GET `/listings/{id}/delist/latest-snapshot` | 路径 id，无 body | 最近真实下架快照，或历史不足/无下架记录 |
| GET `/listings/{id}/relist/precheck` | 路径 id（int64），无 body、无查询参数 | [再次上架预检响应 Schema](listing-relist-precheck.schema.json)；只读，不受理申请或批准上架 |
| POST `/listings/{id}/listing-applications` | `requestId,expectedVersion,expectedDelistRecordId?` | 申请受理回执，含冻结资料和 `PENDING`，不执行上架 |
| GET `/listings/{id}/listing-applications/{applicationId}` | 路径房源 ID 与申请 UUID | 本申请的状态及冻结资料；按当前资源归属复核读取 |
| GET `/listings/application-review/queue` | 可选查询 `after,limit` | 同一启用公司的真实性待审申请，含 `items,nextAfter` |
| POST `/listings/{id}/listing-applications/{applicationId}/review` | `requestId,expectedSubmittedVersion,decision,reason?` | 获准真实性审核员的不可变回执；批准同事务上架 |
| GET `/listings/{id}/listing-applications/{applicationId}/review` | 路径房源 ID 与申请 UUID | 有权负责人或真实性审核员读取决定；尚无决定返回 `404` |
| PUT `/listings/{id}/assets` | [AssetsInput](listing-correction.schema.json#/$defs/AssetsInput)，含 `expectedVersion` 与要替换的素材数组 | `ListingDetail` |
| POST `/listings/{id}/assets/legacy-register` | 路径 id；无 body | integer |
| DELETE `/listings/assets/{assetId}` | 路径 assetId，查询参数 `expectedVersion` 为当前房源版本 | null |
| GET `/listings/buyer/search` | 可选 query `districtCode,communityName,layout,minArea,maxArea,minAskingPriceYuan,maxAskingPriceYuan,cursor,limit` | `ListingBuyerSearchResponse` |
| GET `/listings/buyer/{id}` | 路径 id | `ListingBuyerViewResponse` |
| POST `/listings/{id}/ocr` | `{propertyCertificateUrl,contractUrl}` | `ListingDetail` |
| POST `/listings/{id}/verify` | `{externalSource,certificateNo,ownerName}` | `ListingDetail` |
| PUT `/listings/{id}/owner` | JSON：`requestId,expectedVersion,expectedDelistRecordId?,ownerCustomerId` | [业主变更窄回执](listing-owner-change.schema.json)，不是当前详情或上架申请 |
| DELETE `/listings/{id}/owner` | query：`requestId,expectedVersion,expectedDelistRecordId?`；无 body | 业主变更窄回执，结果 `ownerCustomerId=null` |
| POST `/listings/comparisons` | `ListingComparisonCreateRequest` | `ListingComparisonReportResponse` |
| GET `/listings/comparisons/{reportId}` | 路径 reportId | `ListingComparisonReportResponse` |
| GET `/listings/comparisons/{reportId}/pdf` | 路径 reportId | PDF 二进制 |

`ListingUpsert` 用于首次登记。字段见 [ListingUpsertRequest](../../listing-master-service/src/main/java/com/bkanent/listing/model/ListingUpsertRequest.java)。`ownerCustomerId` 必须为正整数并通过业主档案核验。可省略 `brokerId`，提供时须与可信经纪人身份一致。`requestId` 可省略，提供非空值时用于登记幂等。`totalPrice` 使用万元，买方搜索的 `minAskingPriceYuan` 和 `maxAskingPriceYuan` 使用元。

买方搜索 query 的 `districtCode`、`communityName`、`layout`、`cursor` 为字符串，`minArea`、`maxArea`、`minAskingPriceYuan`、`maxAskingPriceYuan` 为十进制数，`limit` 为整数；均可省略。`limit` 为空或小于 1 时使用 20，大于 100 时取 100。路径中的 `id` 和 `assetId` 为 int64。`ListingSummary` 包含 `id,title,address,layout,area,totalPrice,status,floorLevel,decoration,schoolZone,traffic,verificationStatus`。

`ListingComparisonCreateRequest={contractVersion:string,refs:ListingSourceVersionRef[],includeConclusion:boolean}`；`contractVersion` 为 `domain-parallel-v1`，`refs` 为 2–6 项且来源身份不能重复。每项为 `{listingRef:{sourceSystem:string,sourceId:string},expectedRevision:string}`，比较创建时 `expectedRevision` 必填且非空；`includeConclusion` 省略时 Java 原始类型默认为 `false`。

授权服务使用 `listing.create`、`listing.read`/`listing.read.all`、`listing.update.own`/`listing.update.all` 等具体操作和资源归属校验；比较创建与读取分别使用 `compare.report.create` 和 `compare.report.read.own`。比较请求和响应的字段仍须按 [请求模型](../../common/src/main/java/com/bkanent/common/listing/ListingComparisonCreateRequest.java) 与 [响应模型](../../listing-master-service/src/main/java/com/bkanent/listing/comparison/model/ListingComparisonReportResponse.java) 核对。

### 首次登记

`POST /listings` 使用现有 `ListingUpsert` 和 `ListingDetail`。普通管理请求须有可信经纪人身份和 `listing.create`，并能在 Customer 的读权限和资源范围内引用指定的有效 `OWNER` 档案。房源编号由 Listing 保存时生成，`owner_user_id` 来自当前平台用户，`owner_customer_id` 来自核验通过的档案。登记成功返回 `PENDING_REVIEW` 和版本 `0`，首次上架需另行提交申请。

- 建议传入最多 128 字符的 `requestId`，超时重试须保留原键及请求内容。当前负责人精确重试可取回原房源的当前管理详情；同键异参返回 `400 INVALID_ARGUMENT`。省略请求键时没有跨请求去重。
- 档案超范围、失效或类型不符统一返回 `403 FORBIDDEN`。依赖不可用返回 `503 DEPENDENCY_UNAVAILABLE`，核验回执在登记事务中到期返回 `409 OWNER_VERIFICATION_EXPIRED`。这些请求均不创建房源。
- 可选的 `certificateNo` 通过房源私有资料加密存储。提交证号时，需要服务端已配置加密密钥。初始价格和状态历史、素材和索引事件随登记事务提交。

### 在售资料校正与调价

`PUT /listings/{id}` 由负责经纪人使用。取管理详情的 `version`，以 JSON 整数 `expectedVersion` 提交要修改的字段。示例将挂牌价改为 3,100,000.01 元。

```json
{"expectedVersion":5,"askingPriceYuan":3100000.01}
```

- 省略的字段保留原值。可空文本传 `null` 可清空，证号的 `null` 表示保留。素材只替换明确传入的类型，空数组清空该类型。素材还需要 `listing.assets.bind.own`，专用绑定及退役入口同样需要当前版本。业主档案换绑使用独立入口，普通维护只能回传当前关联。
- 价格提交优先使用 `askingPriceYuan`，最多两位小数。旧前端可继续单独提交万元 `totalPrice`，最多六位小数。两者互斥。返回 `askingPriceYuan` 及精确折算的 `totalPrice`，面积 `area` 使用平方米。
- 修改成功返回当前管理详情及新版本，原在售房源继续在售。字段实际未变时返回当前详情，版本和变更历史保持原值。明确保存非空证号会重做加密并记录受保护变更。
- 旧版本返回 `409 LISTING_VERSION_CONFLICT`，应刷新后核对资料。不同的业主档案 ID 返回 `409 OWNER_ASSOCIATION_COMMAND_REQUIRED`。无效字段、非法精度和不符合契约的素材返回 `400 INVALID_ARGUMENT`。混合校正的失败整笔回滚。

字段流水、价格流水及索引事件与房源更新同事务。字段流水中普通字段保存前后值，素材保存前后行 ID，产权证号、业主姓名和私有链接仅保存受保护标记。

### 负责人或授权管理员下架

`GET /listings/{id}/delist` 返回 `listingId,listingStatus,listingVersion,canDelist`，用来获取该次操作所需的状态和版本。GET 将版本表示为十进制字符串，POST 的 `expectedVersion` 使用对应的 JSON 整数，提交时应保留精度。

```json
{"requestId":"delist-01","expectedVersion":5,"reason":"暂停出售"}
```

- 当前负责人使用签名 `listing.status.update.own`。非负责人管理员使用签名平台管理员身份、`listing.delist.admin` 和本房源的有效下架范围。
- 成功后房源回到原负责经纪人的「已登记」，业务状态为 `OFFLINE`，退出在售候选。窄回执包含 `listingId,requestId,delistRecordId,status,resultingVersion`。下架的实际操作者与原有归属分别保存。
- 请求超时后重试时保留原编号、版本和原因。当前仍获授权的精确重试返回原回执。同键改参、版本过期或新请求命中非在售房源分别返回 `409 REQUEST_ID_CONFLICT`、`409 LISTING_VERSION_CONFLICT`、`409 LISTING_NOT_ON_SALE`。
- 独立管理读仍使用各自权限，包括完整详情、下架快照、再次上架预检和申请审核。原状态 PUT 若尝试执行在售下架仍返回 `409 DELIST_COMMAND_REQUIRED`。

管理员房源范围在 Listing 服务端独立配置，默认空。新迁移 870 登记精确 Auth 操作，不写角色授权或房源范围。在角色制下由有权人员授予操作，在旧管理员兼容模式下 Auth 仍可能展开现有目录，两个模式都要求下列逐房范围生效。

```yaml
listing:
  delist:
    grants:
      - administrator-user-id: 456
        listing-id: 11
        expected-owner-user-id: 123
```

存量房源尚无 `owner_user_id` 时，可改填 `expected-legacy-broker-id`，两个条件只能填一个。房源已有明确负责人后，旧经纪人编号不再匹配。审核授权与下架授权分别配置。范围配置变更生效后，后续请求和重放都会按当前归属重新校验。

### 再次上架预检（管理读）

`GET /listings/11/relist/precheck` 不接收客户端快照、业主或负责人。服务端校验当前负责人后，将草稿与最近一次真实 `ON_SALE → OFFLINE` 时的快照比较。读权限与下架快照管理读相同：只有当前负责人（仅当历史行未填 `owner_user_id` 时才用可信 `BROKER` 回退）可见这些差异。非负责人没有经验证的房源管理范围时不返回任何差异。不存在、未认证、无权属于 HTTP 错误，不冒充“历史不足”。

| `data.result` | 页面含义 |
| --- | --- |
| `FIRST_APPLICATION_REQUIRED` | 应走首次申请，不是再次上架许可。仅有从待上架撤回到 `OFFLINE` 且无在售记录的历史也可能属此类。 |
| `NOT_APPLICABLE` | 当前状态不适用此次预检，例如已在售或已成交。 |
| `HISTORY_INSUFFICIENT` | 历史不可比；不使用当前草稿或更早周期的快照补造。已下架且当前资料有效时，仍可提交完整上架审核。 |
| `OWNER_ADJUSTMENT_REQUIRED` | 当前业主关联缺失或与快照不一致，且无法验证本周期换绑；其他基础差异仍列出。 |
| `OWNER_REBIND_VERIFIED` | 当前业主与下架快照不同，但有本周期可核实的变更记录且本次资料有效。仍展示业主前后差异，`issues` 为空；不是已申请或已批准。 |
| `CURRENT_FACTS_INVALID` | 当前资料未满足比对要求，查看 `issues`。 |
| `BASIC_FACTS_CHANGED` / `UNCHANGED` | 仅基础资料变化或本地可比较资料一致。都不代表真实性审核已批准、业主档案已通过 Customer 核实或房源已在售。 |

例如，若其他资料未变、挂牌价从 320 万元降至 310 万元，可得到：

```json
{"success":true,"code":"0","message":"OK","data":{"listingId":"11","listingStatus":"OFFLINE","listingVersion":"7","delistRecordId":"42","snapshotVersion":"5","result":"BASIC_FACTS_CHANGED","differences":[{"field":"askingPriceYuan","before":"3200000","after":"3100000"}],"issues":[]}}
```

`listingVersion` 是读取时的业务行版本，`snapshotVersion` 是当次下架前版本；ID 和版本在本接口用十进制字符串。差异仅含业主档案 ID、标题、地址、户型、面积（平方米）和挂牌价（元）；未知为 `null`，不得把差异用于自动改资料。刷新只重新比对，不创建申请、不写状态或索引。旧 `PUT /listings/{id}/status` 不能替代逐次审核；不应将预检响应转为“已提交”。正式提交、查询和真实性审核决定分别见下节。

### 正式提交、查询上架申请

`POST /listings/{id}/listing-applications` 仅接受受权负责人的管理请求，要求 `listing.status.update.own` 和 Customer 对本次业主引用的核验；有 `.all` 或客户端自报角色不能代替两域授权。`GET /listings/{id}/listing-applications/{applicationId}` 返回该房源申请的送审事实：负责人仍按管理读和当前归属授权，真实性审核员须通过下节的专项权限与资源范围检查。两个入口均不开放给普通买方。库表需先经受管清单应用 820 及后续审核补充迁移，不能仅有原申请表就启用新代码。

- 首次：`{"requestId":"submit-01","expectedVersion":5}`。重申：`{"requestId":"submit-02","expectedVersion":7,"expectedDelistRecordId":42}`。预检输出 ID、版本是十进制字符串；输入为 int64 整数，不要用有精度损失的数值转换。类型由服务端判定，不能带自报的提交人、审批状态、业主或资料快照。首次基线为空；重申有当前真实下架流水时必须传其 ID，即使该流水没有快照。不存在真实流水时省略该字段。
- 受理成功：HTTP 200，`data.applicationId` 是本次申请 UUID，`type` 为 `FIRST` 或 `RELIST`，`status=PENDING`。`submittedVersion` 为申请时草稿版本；`facts` 是当时核过的业主档案引用、标题、地址、户型、面积（平方米）、挂牌价（元），不含产权证、联系方式或私有附件。新受理返回 `ownerIdentityRevision`，冻结 Customer 本次核实的业主身份修订；历史不可比的重申另带 `historyIncomparable:true`、不会伪造快照版本。历史回执不补版本。受理不改房源状态、版本或索引。提交成功不表示已经上架或存在审核通过决定。
- 查询当前申请：`GET` 的 `status` 为 `PENDING / APPROVED / RETURNED`，`facts` 仍为本次冻结资料，不换成最新草稿。原提交请求精确重放继续返回原 `PENDING` 受理回执，不能用它替代当前状态查询。
- 重试须保持房源、请求键及预期版本、周期不变；同一操作者的精确重试可在权限仍有效时取原受理回执。不同操作遇同房源已有待审，返回 `409 LISTING_APPLICATION_PENDING`；同键异参为 `409 REQUEST_ID_CONFLICT`；草稿版本或下架周期过期分别为 `LISTING_VERSION_CONFLICT`、`DELIST_CYCLE_CONFLICT`。预检不适用、资料不全、可比较历史中的未证换绑、缺少可信业主身份修订或核验凭证在锁内过期，均不生成新申请。Customer 不可用或拒绝引用时不能降级为本地档案有效。
- [申请及审核 Schema](listing-application.schema.json)：提交输入只用 `#/$defs/SubmitInput`，受理回执用 `#/$defs/SubmitSuccess`，查询成功用 `#/$defs/Success`。不能用根 `oneOf` 放行服务端输出。ID、金额及版本的输出用十进制字符串，时间使用带时区的 ISO-8601；字段结构不是身份、所有权或幂等凭据。

### 草稿业主绑定、换绑与解除关联

沿用 `PUT /listings/{id}/owner` 和 `DELETE /listings/{id}/owner`，但它们现在是有请求键、预期业务版本和下架周期的命令，不能再只传一个 `ownerCustomerId`。目标是 Customer 的业主人员档案，`owner_user_id` 所表示的负责经纪人不随换绑改变。

```json
{"requestId":"owner-change-01","expectedVersion":7,"expectedDelistRecordId":42,"ownerCustomerId":902}
```

PUT 使用 [Schema 的 `BindInput`](listing-owner-change.schema.json)。解除关联使用 `DELETE /listings/11/owner?requestId=owner-clear-01&expectedVersion=8&expectedDelistRecordId=42`。DELETE 的 `UnbindQuery` 描述 MVC 解析后的查询值。版本和数值 ID 输入为 int64，输出为十进制字符串。首次草稿无真实下架周期时省略周期参数。

命令要求 Auth 签名的精确 `listing.update.own` 及当前负责人归属，`.all` 或真实性审核范围不能代替负责人的写授权。PUT 还核实当前目标人员档案是可用于本次操作的有效 `OWNER`，普通 HTTP 不伪造 run/session。第一次对相同目标业主的显式绑定也重新核实并记录，不因 ID 未变而免核验。DELETE 不调用 Customer；当前仍获准的精确重放也不重新调用 Customer，而是返回原不可变回执。

仅允许首次 `PENDING_REVIEW` 或 `OFFLINE` 草稿。已下架有本次真实流水时须用该流水作为版本锚点；无流水可补办现在的关联，不伪造旧快照；从未在售、只从待上架撤回的草稿按首次规则处理。状态/周期/归属/版本和新业主事实在写入前复核，变更记录、原草稿更新和所需投影事件可靠提交。成功不自动创建上架申请，不改变房源编号、基础资料或挂牌状态；原下架快照继续保存旧业主。

成功 data 固定为 `listingId,requestId,changeId,delistRecordId,previousOwnerCustomerId,ownerCustomerId,listingStatus,resultingVersion`。`changeId` 是变更记录的 UUID，`delistRecordId` 首次草稿时可为 `null`。`previousOwnerCustomerId` 保留历史值，允许空值、零或负数。绑定成功的 `ownerCustomerId` 为正 ID，解除成功为 `null`。`listingStatus` 仍为 `PENDING_REVIEW` 或 `OFFLINE`。写入分别使用 `BindInput / UnbindQuery`，成功分别使用 `BindSuccess / UnbindSuccess`。

| HTTP/错误码 | 含义 |
| --- | --- |
| `400 INVALID_ARGUMENT` | 缺请求键、负版本、无效目标 ID、周期或其他输入不符合契约。 |
| `401/403` | 当前认证、精确操作、房源负责人或 Customer 用途范围不满足，不因同数字或 `.all` 放行。 |
| `409 OWNER_CHANGE_REQUIRES_DELIST` | 房源仍在售，必须先下架；本次不换绑、不解除。 |
| `409 OWNER_ASSOCIATION_COMMAND_REQUIRED` | 普通房源资料更新包含不同的业主档案 ID，整次更新被拒绝，请使用独立业主入口。 |
| `409 OWNER_CHANGE_NOT_ALLOWED` | 当前其他业务状态不允许此草稿变更。 |
| `409 HISTORY_INSUFFICIENT` | 非首次 `PENDING_REVIEW` 草稿的周期不可核实；正常 `OFFLINE` 草稿缺历史不挡当前关联。 |
| `409 LISTING_VERSION_CONFLICT / DELIST_CYCLE_CONFLICT` | 页面读取后资料或周期已变化，刷新后重新确认；旧请求不能修改新周期。 |
| `409 REQUEST_ID_CONFLICT` | 同请求键对应不同参数或目标，不能覆盖原操作。 |
| `409 OWNER_VERIFICATION_EXPIRED` | PUT 的目标核验证据在写入前过期，本次不生效。 |

同键同参重试须保持原版本和周期，仍重新检查当前负责人的写权限；返回原 `changeId`、前后业主和结果版本，不拼接当前详情。完成本周期换绑后，预检可返回 `OWNER_REBIND_VERIFIED`：业主差异仍列出，不再带 `REBIND_NOT_VERIFIED`；提交及审批仍独立核验当前资料和该周期，旧变更记录不能放行新周期。资料有效时，经纪人还需另行提交新的上架申请，并由有权的真实性审核员批准后才可上架。

如果再次修改业主时已有待审申请，原申请保留冻结资料，有权审核员须退回该申请后方可重新送审。换绑拒绝或依赖出错时保留现有草稿。

<a id="管理员审核与执行上架"></a>

### 真实性审核与执行上架

`GET /listings/application-review/queue` 是新申请的真实性审核入口。服务端校验当前 Auth 签名 `COMPANY` 和精确 `listing.application.review`，公司需在 `listing.application-review.queue-company-ids` 启用（默认空）；不要求管理员身份或逐房分派。跨公司、无可信冻结公司、负责人已变更或经办人自审不进入此队列。禁止从同门店、客户端角色或自填公司号推断授权。

分页 `limit` 默认 20，范围 1–50；`after` 使用上次响应的 `nextAfter`，不得拼接他公司或未知申请。响应 `data.items` 只含 `applicationId,listingId,type,submittedVersion,submittedAt`，`data.nextAfter` 为空时无下一页，不缓存队列或送审事实。

`POST /listings/{id}/listing-applications/{applicationId}/review` 对路径中的当次申请作真实性决定，首次与每次重新上架走同一入口。有权审核员先查询获准申请的冻结资料，再将其 `submittedVersion` 以 `expectedSubmittedVersion` 提交；不得用当前房源版本取代送审版本，也不得复用上一申请的批准。批准前仅对当次冻结的业主身份修订做 Customer 受限比对，不提供档案详情。档案缺失、删除或身份修订改变返回 `409 OWNER_IDENTITY_CHANGED`；旧待审缺身份修订返回 `409 OWNER_IDENTITY_EVIDENCE_UNAVAILABLE`，均可退回后重新送审。比对依赖失败或凭证过期不写批准，已完成的原请求仍只读返回历史回执。

负责人或有权真实性审核员可用 `GET /listings/{id}/listing-applications/{applicationId}/review` 回看不可变决定和退回理由，响应复用 `ReviewSuccess`。负责人仍按管理读权限和当前归属校验。无决定时返回 `404 NOT_FOUND`，不能当成已批准或自动重提；是否待审由申请详情判断。

```json
{"requestId":"review-01","expectedSubmittedVersion":7,"decision":"APPROVE"}
```

退回使用 `decision=RETURN` 并填写非空白且最多 255 字符的 `reason`。批准的理由可以省略或为 `null`；若提供字符串也须非空白且不超过 255 字符。`requestId` 格式沿用提交键，`expectedSubmittedVersion` 为非负 int64 整数。禁止自报审核人、角色、资源范围或替换送审事实。审核输入使用 `#/$defs/ReviewInput`，成功回包使用 `#/$defs/ReviewSuccess`；Schema 的日期/UUID 格式断言须启用。

**存量兼容**：未记录可信提交公司的旧申请不按今天归属补猜，仍可按既有逐房范围及精确操作办理。逐房管理员范围仍校验审核人、房源和当前负责人；普通审核员的旧逐房委派须显式启用且不得自审。只有未绑定 `owner_user_id` 的存量记录才允许原管理员逐房范围使用 `expected-legacy-broker-id`，不能与 `expected-owner-user-id` 并填。申请详情、决定和精确重放均复核当前范围。此队列不授予直接下架权限。

| 结果 | 真实业务含义与页面动作 |
| --- | --- |
| `decision=APPROVE` | 锁内重新比对待审状态、冻结与当前归属、业务版本、六项送审事实及下架周期。成功时 `applicationStatus=APPROVED,listingStatus=ON_SALE`，同事务写决定、房源状态及版本、上架流水和索引 outbox；只有成功提交后才允许下游选用。 |
| `decision=RETURN` | 保存原申请和退回理由，`applicationStatus=RETURNED`，不改变房源状态/版本，不写上架流水或索引。经纪人在原房源修改后用新提交键申请，形成新申请 UUID，不能沿用本次决定。 |
| 精确重试 | 当前仍获准时返回同一不可变审核回执，不重复上架，不改造成后来周期的房源状态。相同审核人/请求键对应其他申请或不同内容时冲突。 |

审核回执 `data` 固定包含 `reviewId,applicationId,listingId,decision,reason,reviewerUserId,requestId,reviewedSubmittedVersion,decidedAt,applicationStatus,listingStatus,resultingVersion,statusRecordId,indexEventId`。数字 ID 和版本为十进制字符串，决定/申请/索引事件标识为 UUID，`reason` 可为 `null`。批准时 `statusRecordId`、`indexEventId` 必须非空，可关联当次上架流水和索引事件；退回时两者均为 `null`。索引事件入 outbox 不表示外部索引已经消费，更不代表线上环境已经部署。

| HTTP/错误码 | 处理方式 |
| --- | --- |
| `400 INVALID_ARGUMENT` | 检查申请 UUID、请求键、非负版本、决策及理由；退回无理由或空白理由不受理。 |
| `401/403` 授权错误 | 不展示受限送审事实；按真实认证或范围处理，不降级成负责人或 `.all` 可审。 |
| `404 NOT_FOUND` | 对应路径内没有该房源或申请，不跨房源寻找同号申请。 |
| `409 APPLICATION_ALREADY_REVIEWED` | 另一审核已生效，刷新当前申请；不是重新批准入口。 |
| `409 APPLICATION_VERSION_CONFLICT` | 所提版本不等于本申请冻结的送审版本，重新读取该申请。 |
| `409 LISTING_VERSION_CONFLICT` / `SUBMITTED_FACTS_CHANGED` | 当前业务版本、冻结归属或实际送审事实变化；即使版本数未变，字段不符也不能上架。 |
| `409 DELIST_CYCLE_CONFLICT` 及预检资格冲突 | 本次申请已不适用于当前周期或业主关联仍未证实，不允许旧决定上架。 |
| `409 APPLICATION_BINDING_UNAVAILABLE` | 历史待审申请没有可信归属绑定，不能补造当前事实后批准；有权审核员可退回，再由负责人重新提交。 |
| `409 REQUEST_ID_CONFLICT` | 同审核键与原申请或内容不一致，不能替换原决定。 |

授权或事实检查失败不留下批准、上架流水或索引半成品。并发批准/退回最多一项生效，失败整体回滚。当前实现验收以本地 Spring/H2 事务及 HTTP 契约为范围；受管迁移、Auth 操作授予、服务端范围配置、目标环境发布和真实链路均须单独执行并报告，不能由本节接口描述推定已完成。

## 客户

| 方法和路径 | 请求 | 成功 data |
| --- | --- | --- |
| POST `/customers` | `CustomerUpsert` | `CustomerProfile` |
| PUT `/customers/{id}` | `CustomerUpsert` | `CustomerProfile` |
| DELETE `/customers/{id}` | 路径 id | null |
| GET `/customers/{id}` | 路径 id | `CustomerDetail` |
| GET `/customers` | 可选 query `profileType,keyword,brokerId,intention,budgetMin,budgetMax` | `CustomerProfile[]` |
| POST `/customers/{id}/follow-records` | `FollowRequest` | `FollowRecord` |
| GET `/customers/{id}/follow-records` | 路径 id | `FollowRecord[]` |
| GET `/customers/{id}/matched-listings` | 路径 id | `{customerId,listing,matchReason,matchScore}[]` |
| POST `/customers/{id}/entrusts` | `EntrustRequest` | `Entrust` |
| GET `/customers/{id}/entrusts` | 路径 id | `Entrust[]` |
| GET `/customers/entrusts/expiring` | query `days` 默认 7 | `Entrust[]` |
| POST `/customers/entrusts/remind` | query `days` 默认 7 | integer；需要业务管理员和 `customer.reminder.send` |
| POST `/customers/{id}/favorites` | `{listingId,favoriteSource,remark}` | `Favorite` |
| DELETE `/customers/{id}/favorites/{listingId}` | 路径 id、listingId | null |
| GET `/customers/{id}/favorites` | 路径 id | `Favorite[]` |
| POST `/customers/{id}/inquiries` | `{listingId,inquiryChannel,inquiryContent,requestId}` | `CustomerInquiryResponse` |
| GET `/customers/{id}/inquiries` | 路径 id | `CustomerInquiryResponse[]` |
| PUT `/customers/inquiries/{inquiryId}/status` | `{status}` | `CustomerInquiryResponse` |
| POST `/customers/inquiries/{inquiryId}/comparison-reports` | `{reportId}` | `CustomerInquiryComparisonView` |

`CustomerUpsert`：`profileType,name,mobile,wechatNo,gender,intention,preferredArea,preferredLayout,sourceChannel,remark` 为字符串；`budgetMin,budgetMax,preferredAreaMin,preferredAreaMax` 为十进制数；`brokerId` 为 int64。`profileType` 必须为 `CUSTOMER` 或 `OWNER`（大小写不敏感），`name`、`mobile` 必须非空白；创建时提交的 `brokerId` 与可信经纪人身份比较，更新时与客户现有归属比较。`CustomerProfile` 增加 `id`。`CustomerDetail={profile,followRecords,entrustRecords,favoriteListings}`。

`FollowRequest={brokerId:int64,followType:string,content:string,resultTag:string,nextFollowTime:LocalDateTime,inquiryId:int64}`；`inquiryId` 可省略，提供时须属于同一客户；`followType` 须为 `PHONE`、`WECHAT`、`SHOWING` 或 `VISIT`（大小写不敏感）。`EntrustRequest={entrustId?:int64,listingId?:int64,contractNo:string,entrustStartDate:LocalDate,entrustEndDate:LocalDate,reminderDays:int32,status:string,remark:string}`；先用委托资料创建（不传两个 ID），返回的 listingId 为空。已明确的原委托可仅提交 `{entrustId,listingId}` 完成同一业主档案与当前 UCID 的真实房源绑定；同房源重放只读，不允许重新绑定或解绑。显式更新原委托资料只传委托号及资料、不传房源号，既有绑定不变；不指定委托号的请求不得覆盖已有记录。此关联不是挂牌、上架、产权或委托签约审核的前置；`FavoriteRequest={listingId:int64,favoriteSource:string,remark:string}`。

咨询创建请求的 `listingId:int64` 必须为正数，`requestId:string` 必须非空白且最多 128 字符；`inquiryChannel:string` 可省略，非空时最多 32 字符，`inquiryContent:string` 可省略。状态更新请求 `{status:string}` 的流转为 `OPEN → FOLLOWING/CLOSED`、`FOLLOWING → CLOSED`；报告关联 `{reportId:string}` 使用已有报告 ID。`id`、`listingId`、`inquiryId` 路径参数均为 int64。客户读写、跟进、委托、收藏和匹配分别按具体操作及本人/全局资源范围授权，不能用请求中的 `brokerId` 替代可信身份。
