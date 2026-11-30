# 房源与客户接口契约（待完成）

**统一契约入口**：[前后端接口契约 v1](README.md)。本文仍是待完成草稿，不作为字段级契约权威来源。

按当前控制器和数据模型整理；字段必填条件、错误码及全部授权分支尚需与服务实现逐项核对。所有 JSON 返回一般使用 `{success,code,message,data}`，比较报告 PDF 返回 `application/pdf`。当前仓库模板已补齐 Gateway 路由受众；目标环境发布与逐路由运行态验收仍按 [KI-236](../known-issues.md) 跟踪。

## 房源

| 方法和路径 | 请求 | 成功 data |
| --- | --- | --- |
| POST `/listings` | `ListingUpsert` | `ListingDetail` |
| PUT `/listings/{id}` | `ListingUpsert` | `ListingDetail` |
| DELETE `/listings/{id}` | 路径 id | null |
| GET `/listings/{id}` | 路径 id | `ListingDetail` |
| GET `/listings/search` | 可选 query：`keyword,status,brokerId,minArea,maxArea,minTotalPrice,maxTotalPrice,verifiedOnly` | `ListingDetail[]` |
| GET `/listings` | 可选 query `keyword`，默认空串 | `ListingSummary[]` |
| PUT `/listings/{id}/status` | `{status}` | 允许的变更仍返回 `ListingDetail`；实际从待上架或已下架转入在售返回 `409 LISTING_APPROVAL_REQUIRED`，不能直接发布 |
| POST `/listings/{id}/delist` | `{requestId,expectedVersion,reason?}` | 下架窄回执；操作人、原流水和业务行版本绑定到本次真实下架 |
| GET `/listings/{id}/delist/latest-snapshot` | 路径 id，无 body | 最近真实下架快照，或历史不足/无下架记录 |
| GET `/listings/{id}/relist/precheck` | 路径 id（int64），无 body、无查询参数 | [再次上架预检响应 Schema](listing-relist-precheck.schema.json)；只读，不受理申请或批准上架 |
| POST `/listings/{id}/listing-applications` | `requestId,expectedVersion,expectedDelistRecordId?` | 申请受理回执，含冻结资料和 `PENDING`，不执行上架 |
| GET `/listings/{id}/listing-applications/{applicationId}` | 路径房源 ID 与申请 UUID | 本申请的状态及冻结资料；按当前资源归属复核读取 |
| PUT `/listings/{id}/assets` | `{imageUrls,floorPlanUrls,videoUrls}`，各为字符串数组 | `ListingDetail` |
| POST `/listings/{id}/assets/legacy-register` | 路径 id；无 body | integer |
| DELETE `/listings/assets/{assetId}` | 路径 assetId | null |
| GET `/listings/buyer/search` | 可选 query `districtCode,communityName,layout,minArea,maxArea,minAskingPriceYuan,maxAskingPriceYuan,cursor,limit` | `ListingBuyerSearchResponse` |
| GET `/listings/buyer/{id}` | 路径 id | `ListingBuyerViewResponse` |
| POST `/listings/{id}/ocr` | `{propertyCertificateUrl,contractUrl}` | `ListingDetail` |
| POST `/listings/{id}/verify` | `{externalSource,certificateNo,ownerName}` | `ListingDetail` |
| PUT `/listings/{id}/owner` | `{ownerCustomerId}` | `ListingDetail` |
| DELETE `/listings/{id}/owner` | 路径 id；无 body | `ListingDetail` |
| POST `/listings/comparisons` | `ListingComparisonCreateRequest` | `ListingComparisonReportResponse` |
| GET `/listings/comparisons/{reportId}` | 路径 reportId | `ListingComparisonReportResponse` |
| GET `/listings/comparisons/{reportId}/pdf` | 路径 reportId | PDF 二进制 |

`ListingUpsert` 实际请求字段：`brokerId`、`ownerCustomerId` 为 int64；`requestId`、`title`、`address`、`communityName`、`districtCode`、`layout`、`floorLevel`、`decoration`、`schoolZone`、`traffic`、`ownerName`、`certificateNo`、`propertyCertificateUrl`、`contractUrl` 为字符串；`area`、`totalPrice` 为十进制数；`imageUrls`、`floorPlanUrls`、`videoUrls` 为字符串数组。创建时 `ownerCustomerId` 必须为正整数并通过业主档案校验；`brokerId` 可省略，提供时须与可信经纪人身份一致；`requestId` 可省略，提供非空值时用于登记幂等。更新时提供的 `brokerId` 须与房源现有归属一致，`ownerCustomerId` 和 `requestId` 不用于更新；业主绑定使用独立 owner 接口。`totalPrice` 使用万元；买方搜索的 `minAskingPriceYuan` / `maxAskingPriceYuan` 使用元。更新规则和其余字段约束应参照 [ListingUpsertRequest](../../listing-master-service/src/main/java/com/bkanent/listing/model/ListingUpsertRequest.java) 与服务实现。

买方搜索 query 的 `districtCode`、`communityName`、`layout`、`cursor` 为字符串，`minArea`、`maxArea`、`minAskingPriceYuan`、`maxAskingPriceYuan` 为十进制数，`limit` 为整数；均可省略。`limit` 为空或小于 1 时使用 20，大于 100 时取 100。路径中的 `id` 和 `assetId` 为 int64。`ListingSummary` 包含 `id,title,address,layout,area,totalPrice,status,floorLevel,decoration,schoolZone,traffic,verificationStatus`。

`ListingComparisonCreateRequest={contractVersion:string,refs:ListingSourceVersionRef[],includeConclusion:boolean}`；`contractVersion` 为 `domain-parallel-v1`，`refs` 为 2–6 项且来源身份不能重复。每项为 `{listingRef:{sourceSystem:string,sourceId:string},expectedRevision:string}`，比较创建时 `expectedRevision` 必填且非空；`includeConclusion` 省略时 Java 原始类型默认为 `false`。

授权服务使用 `listing.create`、`listing.read`/`listing.read.all`、`listing.update.own`/`listing.update.all` 等具体操作和资源归属校验；比较创建与读取分别使用 `compare.report.create` 和 `compare.report.read.own`。比较请求和响应的字段仍须按 [请求模型](../../common/src/main/java/com/bkanent/common/listing/ListingComparisonCreateRequest.java) 与 [响应模型](../../listing-master-service/src/main/java/com/bkanent/listing/comparison/model/ListingComparisonReportResponse.java) 核对。

### 再次上架预检（管理读）

`GET /listings/11/relist/precheck` 不接收客户端快照、业主或负责人。服务端校验当前负责人后，将草稿与最近一次真实 `ON_SALE → OFFLINE` 时的快照比较。读权限与下架快照管理读相同：只有当前负责人（仅当历史行未填 `owner_user_id` 时才用可信 `BROKER` 回退）可见这些差异。非负责人没有经验证的房源管理范围时不返回任何差异。不存在、未认证、无权属于 HTTP 错误，不冒充“历史不足”。

| `data.result` | 页面含义 |
| --- | --- |
| `FIRST_APPLICATION_REQUIRED` | 应走首次申请，不是再次上架许可。仅有从待上架撤回到 `OFFLINE` 且无在售记录的历史也可能属此类。 |
| `NOT_APPLICABLE` | 当前状态不适用此次预检，例如已在售或已成交。 |
| `HISTORY_INSUFFICIENT` | 缺少或无法核实本周期的历史基线；不使用当前草稿或更早周期的快照补造。 |
| `OWNER_ADJUSTMENT_REQUIRED` | 当前业主关联缺失或与快照不一致，且无法验证本周期换绑；其他基础差异仍列出。 |
| `CURRENT_FACTS_INVALID` | 当前资料未满足比对要求，查看 `issues`。 |
| `BASIC_FACTS_CHANGED` / `UNCHANGED` | 仅基础资料变化或本地可比较资料一致。都不代表管理员已批准、业主档案已通过 Customer 核实或房源已在售。 |

例如，若其他资料未变、挂牌价从 320 万元降至 310 万元，可得到：

```json
{"success":true,"code":"0","message":"OK","data":{"listingId":"11","listingStatus":"OFFLINE","listingVersion":"7","delistRecordId":"42","snapshotVersion":"5","result":"BASIC_FACTS_CHANGED","differences":[{"field":"askingPriceYuan","before":"3200000","after":"3100000"}],"issues":[]}}
```

`listingVersion` 是读取时的业务行版本，`snapshotVersion` 是当次下架前版本；ID 和版本在本接口用十进制字符串。差异仅含业主档案 ID、标题、地址、户型、面积（平方米）和挂牌价（元）；未知为 `null`，不得把差异用于自动改资料。刷新只重新比对，不创建申请、不写状态或索引。旧 `PUT /listings/{id}/status` 不能替代逐次审核；不应将预检响应转为“已提交”。正式提交和查询见下节；管理员决定和实际执行上架尚未接入。

### 正式提交、查询上架申请

`POST /listings/{id}/listing-applications` 仅接受受权负责人的管理请求，要求 `listing.status.update.own` 和 Customer 对本次业主引用的核验；有 `.all` 或客户端自报角色不能代替两域授权。`GET /listings/{id}/listing-applications/{applicationId}` 返回该房源申请的送审事实，按当前房源管理读和负责人归属重新授权。两个入口均不开放给普通买方。库表需先经受管清单应用 820 迁移。

- 首次：`{"requestId":"submit-01","expectedVersion":5}`。重申：`{"requestId":"submit-02","expectedVersion":7,"expectedDelistRecordId":42}`。预检输出 ID、版本是十进制字符串；输入为 int64 整数，不要用有精度损失的数值转换。类型由服务端判定，不能带自报的提交人、审批状态、业主或资料快照。首次基线为空；重申必须绑定最近一次真实下架流水。
- 成功：HTTP 200，`data.applicationId` 是本次申请 UUID，`type` 为 `FIRST` 或 `RELIST`，`status=PENDING`。`submittedVersion` 为申请时草稿版本；`facts` 是当时核过的业主档案引用、标题、地址、户型、面积（平方米）、挂牌价（元），不含产权证、联系方式或私有附件。受理不改房源状态、版本或索引。提交成功不表示已经上架或存在管理员通过决定。
- 重试须保持房源、请求键及预期版本、周期不变；同一操作者的精确重试可在权限仍有效时取原受理回执。不同操作遇同房源已有待审，返回 `409 LISTING_APPLICATION_PENDING`；同键异参为 `409 REQUEST_ID_CONFLICT`；草稿版本或下架周期过期分别为 `LISTING_VERSION_CONFLICT`、`DELIST_CYCLE_CONFLICT`。预检不适用、资料不全、历史不足、未证换绑或核验凭证在锁内过期，均不生成新申请。Customer 不可用或拒绝引用时不能降级为本地档案有效。
- [提交输入与成功响应 Schema](listing-application.schema.json)：校验写入只用 `#/$defs/SubmitInput`，不能用根 `oneOf` 放行服务端输出。ID、金额及版本的输出用十进制字符串，`submittedAt` 使用带时区的 ISO-8601 时间；字段结构不是身份、所有权或幂等凭据。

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

`FollowRequest={brokerId:int64,followType:string,content:string,resultTag:string,nextFollowTime:LocalDateTime,inquiryId:int64}`；`inquiryId` 可省略，提供时须属于同一客户；`followType` 须为 `PHONE`、`WECHAT`、`SHOWING` 或 `VISIT`（大小写不敏感）。`EntrustRequest={listingId:int64,contractNo:string,entrustStartDate:LocalDate,entrustEndDate:LocalDate,reminderDays:int32,status:string,remark:string}`；`FavoriteRequest={listingId:int64,favoriteSource:string,remark:string}`。

咨询创建请求的 `listingId:int64` 必须为正数，`requestId:string` 必须非空白且最多 128 字符；`inquiryChannel:string` 可省略，非空时最多 32 字符，`inquiryContent:string` 可省略。状态更新请求 `{status:string}` 的流转为 `OPEN → FOLLOWING/CLOSED`、`FOLLOWING → CLOSED`；报告关联 `{reportId:string}` 使用已有报告 ID。`id`、`listingId`、`inquiryId` 路径参数均为 int64。客户读写、跟进、委托、收藏和匹配分别按具体操作及本人/全局资源范围授权，不能用请求中的 `brokerId` 替代可信身份。
