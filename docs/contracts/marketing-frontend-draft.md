# 营销接口请求参数（源码核对稿）

统一入口见[前后端接口契约 v1](README.md)。本文根据当前营销 Controller、请求 DTO 和服务校验整理 Gateway 路径；响应各字段、全部错误码及目标环境运行行为仍需逐项验收。受保护接口携带 Bearer token，服务端按当前用户及资源范围授权。

## 内容接口

| 方法和路径 | 参数 |
| --- | --- |
| `POST /marketing/contents` | 必填 JSON body `MarketingContentUpsertRequest` |
| `POST /marketing/contents/{id}/variants` | `id:int64`；必填 JSON body `MarketingContentUpsertRequest` |
| `PUT /marketing/contents/{id}/publish-status` | `id:int64`；必填 JSON body `MarketingPublishStatusUpdateRequest`。当前服务拒绝该旧写入，发布状态由 campaign 回执管理 |
| `GET /marketing/contents` | 必填 query `listingId:int64` |
| `GET /marketing/contents/search` | 可选 query `listingId:int64`、`platform:string`、`keyword:string`、`tag:string`、`contentType:string`、`auditStatus:string`、`publishStatus:string` |

`MarketingContentUpsertRequest={listingId:int64,platform:string,title:string,contentType:string,copywriting:string,assetUrls:string[],coverImageUrl:string,videoUrl:string,platformVariant:string,tags:string[],auditStatus:string,parentContentId:int64,source:string}`。`listingId` 不可为 null，`platform` 须非空白，`contentType` 须为 `TEXT`、`IMAGE`、`VIDEO` 或 `MIXED`（大小写不敏感）；非空 `auditStatus` 只接受 `DRAFT`。`platformVariant` 为空时使用 `DEFAULT`，`source` 为空时使用 `manual`。创建变体时服务端将 `parentContentId` 设为路径中的原内容 ID。

`MarketingPublishStatusUpdateRequest={publishStatus:string,publishMessage:string,externalPublishId:string,publishTime:LocalDateTime}`。字段存在于旧 DTO，但当前入口始终拒绝直接更新，不应当作可用的发布执行接口。

## Campaign 接口

| 方法和路径 | 参数 |
| --- | --- |
| `POST /marketing/campaigns/prepare` | 必填 JSON body `CampaignPlanPrepareRequest` |
| `POST /marketing/campaigns/contents/{contentId}/review` | `contentId:int64`；必填 body `{auditStatus:string}`，值为 `APPROVED`、`REJECTED`、`REVIEWING`，大小写不敏感 |
| `GET /marketing/campaigns/plans/{planId}` | `planId:string` |
| `POST /marketing/campaigns/plans/{planId}/confirm` | `planId:string`；必填 body `CampaignConfirmRequest` |
| `GET /marketing/campaigns/plans/{planId}/receipts/{requestId}` | `planId:string`、`requestId:string` |
| `GET /marketing/campaigns/receipts/{receiptId}` | `receiptId:string` |
| `POST /marketing/campaigns/attempts/{attemptId}/reconcile` | `attemptId:string`，无 body |
| `GET /marketing/campaigns/attempts/{attemptId}/effects` | `attemptId:string` |
| `POST /marketing/campaigns/attempts/{attemptId}/effects/sync` | `attemptId:string`，无 body |
| `GET /marketing/campaigns/listings/{listingId}/effects` | `listingId:int64`，须为正数；需要 `marketing.campaign.effects.read`。只读当前用户拥有的历史 Campaign 计划关联的已保存效果记录，无记录返回空数组；不触发同步，不读取受控发布投递账本。 |
| `GET /marketing/campaigns/roi-report` | 可选 query `platform:string` |
| `POST /marketing/campaigns/brand-assets` | 必填 JSON body `CampaignBrandAssetRequest` |
| `GET /marketing/campaigns/brand-assets` | 可选 query `assetType:string`、`keyword:string` |

`CampaignPlanPrepareRequest={contentId:int64,brandAssetIds:int64[],targets:CampaignTargetRequest[],requestId:string}`。`contentId` 必须为正数并指向已审核通过、当前用户可用的内容；`brandAssetIds` 可省略或为 null（按空数组处理），提供时各项为正数且不重复；`targets` 必须有 1–20 项，同一平台和账号不能重复。`requestId` 当前被接受但准备逻辑未读取，每次准备会新建计划，不能依赖它去重，见 KI-254。

`CampaignTargetRequest={platform:string,accountId:int64,arguments:object<string,string>}`。`platform` 匹配 `[A-Za-z0-9_-]{2,32}`，`accountId` 为正数且须是该平台的有效授权账号；`arguments` 可省略或为 null（按空对象处理）。

`CampaignConfirmRequest={requestId:string,expectedPlanVersion:int32,expectedSnapshotHash:string}`。`requestId` 非空白且最多 128 字符；`expectedSnapshotHash` 非空白，版本和摘要须与准备结果一致。确认接口按当前用户与 `requestId` 处理幂等，重复请求的计划和参数不一致时冲突。

`CampaignBrandAssetRequest={assetType:string,assetName:string,assetUrl:string,platformScope:string,tags:string[],status:string,remark:string}`。`assetType`、`assetName` 和 `assetUrl` 必须非空白；名称最多 128 字符，地址最多 1024 字符且以 `https://` 开头；`tags` 可省略或为 null，最多 32 项，每项最多 64 字符且不能含逗号；`status` 为 `ACTIVE` 或 `INACTIVE`，省略时为 `ACTIVE`。

## Promotions 兼容路径

| 方法和路径 | 参数 |
| --- | --- |
| `POST /promotions/publish` | `CampaignPlanPrepareRequest`；缺少 `contentId` 且携带旧 `listingId/platforms/prompt` 时拒绝旧请求 |
| `POST /promotions/{planId}/confirm` | `planId:string`、`CampaignConfirmRequest` body |
| `GET /promotions/receipts/{receiptId}` | `receiptId:string` |
| `POST /promotions/effects/sync` | 必填 body `{publishRecordId:int64,statDate:string}`；`publishRecordId` 必填，`statDate` 当前未使用，见 KI-254 |
| `GET /promotions/effects` | 必填 query `listingId:int64`；与新版按房源查询使用同一权限和归属检查 |
| `GET /promotions/roi-report` | 无参数 |
| `POST /promotions/brand-assets` | 必填 `CampaignBrandAssetRequest` body |
| `GET /promotions/brand-assets` | 可选 query `assetType:string`、`keyword:string` |

准备计划、审核、确认和效果读取有不同授权及业务状态要求；模拟数据和真实效果必须按服务返回的数据模式区分。接口路径存在不代表对应 provider 已配置或运行验收通过。

## 样板与成交案例：旧稿续作

`GET /marketing/drafts/v2/trade/{draftId}/continuation?revision={revision}&contentDigest={digest}`：只查本人当前草稿，房源引用取自服务端，不由页面指定。须有 `listing.read` 和 `marketing.draft.write.own`。响应不缓存，`data` 始终包括草稿 ID、修订和 `status`；只有如下两个续作分支携带 `candidate={listingRef,marketingUse,expectedListingVersion,expectedBasisRef}`：

| 状态 | 页面处理 |
| --- | --- |
| `CURRENT` | 依据目前匹配，仍由经纪人显式送审；不是批准凭据 |
| `REFRESH_LISTING_SOURCE` | 同房、原用途的新依据，可由经纪人显式另存新修订 |
| `CONVERT_TO_COMPLETED_CASE` | 原样板已不适用，有同房权威成交事实，可由经纪人显式改作成交案例 |
| `SOURCE_UNAVAILABLE` | 没有可返回的同房候选。不区分权威事实不存在或当前房源不可见，不展示房源详情 |

用当前 `draftId`、`expectedRevision`、新的 `requestId` 和返回的 `candidate` 调用既有 `POST /marketing/drafts/v2/trade`。另存会重新核验权威来源；新修订不继承旧审批，仍走原送审接口。查续作期间草稿换版返回 409，重新读取本人当前稿；依赖不可用返回 503，不提示另一用途。整个续作查询不另存、不送审、不外发。此节是后端接口约定，不代表 Studio 已接通。

隔离联验入口：`scripts/verification/run-trade-marketing-rehearsal.sh`。由网关 HTTP 端口进入，使用仓库营销路由的 Path 和实际网关签名过滤器，经测试授权签发与本地转发，进入 Marketing 正式 HTTP 控制器和独立 Listing 提供方。覆盖读取、显式另存、送审重试及回执回读；未使用目标网关的服务发现、真实用户授权服务或 Studio 页面。

## 图文案例：人工内部去识别确认

`POST /marketing/drafts/v2/trade/{draftId}/image-review-packets/{packetId}/internal-confirmation` 的请求体为 `{requestId,previewSha256,humanReviewedDeidentification:true}`。仅本人且有内部审核权限，在查看确切的冻结图文后显式提交；校验当前草稿、当前图片、预览字节摘要和房源依据。已退回、过期、错误摘要或另一账号不接受。同号只返回原历史回执；新修订及新图文包必须独立复核。

`GET .../use-status` 对准确图文包返回 `INTERNAL_DEIDENTIFICATION_CONFIRMED` 和私有回执，`publishable` 仍为 `false`。这是人工确认记录，不是算法判定、普通纯文案批准、图片用权或外发许可；不产生发布或渠道计划。历史旧包的状态不能渲染为当前修订的复核。

### 本人图文待审和刷新恢复

`GET /marketing/drafts/v2/trade/image-review-packets/pending?page=1&pageSize=20` 需本人草稿与内部审核权限。独立于纯文案待审：在服务端先过滤当前稿、当前自有图版、未确认且未退回的包，再按提交时间及包 ID 倒序分页。清单不携带图片标识、候选原件、房源依据或预览字节；返回确切包的 `packetPath`、`previewPath`、`useStatusPath`、`readinessPath`。

打开待审条目时先读 `readinessPath`，再进入私有预览和人工复核。就绪检查在线核验房源用途、当前稿和图版、冻结预览字节及尚未办结的状态；失败需刷新或恢复原稿，不发起审批写入。清单本身不把局部待审状态当作跨服务资格；已办或旧版不再出现在待审页，原包、已办状态和原回执仍可按本人确切引用查阅。

### 原图版失效后的换图续作

`GET /marketing/drafts/v2/trade/{draftId}/image-review-packets/{packetId}/replacement-options?page=1&pageSize=20` 只接收本人当前确切的图文包。先向房源域核实该现行稿用途；失效房源依据不返回候选。如果原图版仍有效，返回 `CURRENT_IMAGE` 和空候选；如图版已升版、撤回或不再适用，返回 `RESELECT_IMAGE`，并只列同一套房、本人独立生成且图库当前仍为确切可信初版的图片。未发布到图库、其他房源、别的作者、旧营销稿生成图和缺少版本证据的新版均不返回。候选没有文件地址，也不代表公开使用许可。

经纪人明确选图后，按返回的 `saveDraftPath`、`expectedDraftRevision` 和 `saveCandidate` 走既有另存，再调用现有 `image-candidates`、带标预览和显式送审接口。各写入独立复查，并按各自请求号进行幂等。旧稿、冻结预览和审核留档；新包进入待人工去识别，不继承旧决定，不自动换图或对外发。

## 成交双图审前证据

见[独立作者签名 API](marketing-case-image-group-v1-draft.md)。原作者可冻结两张已预览图、明确提交并回读原号；冻结不自动送审。具备本人内部复核专项权限才可看现行待办并明确选择整组去识别确认或按结构化原因退回。二者互斥；退回后可另存新稿并重新选图、送审。未分派给其他审核员；内部确认不能显示为发布终审、用权或投递成功。已提交的同一稿件修订不能另开文案或单图审核。
