# 房源登记、审核上架与营销发布数据流

本图对应一期目标流程。房源域维护挂牌状态和价格，客户域提供受权业主档案，营销域维护内容与发布结果。Supervisor 保存任务和人工待办，经 A2A 传递业务请求与恢复决定。下文「现有字段」以受管 SQL 为依据，「目标记录」为设计字段，实际表名与迁移实现由实施确定。 [提案](proposal.md) · [受管初始化清单](../../../docker/mysql/init-manifest.tsv)

## 系统上下文

```mermaid
flowchart LR
    Broker[负责经纪人] --> ListingUI[房源管理]
    ReviewAdmin[房源审核管理员] --> ListingUI
    ListingUI -->|登记、提交、审核、资料校正| Listing[房源域]
    Auth[Auth 可信主体、角色与范围] -.-> Listing
    Listing <-->|业主档案引用与核验结果| Customer[客户域]
    Listing --> LDB[(房源、上架申请与审核、价格与状态流水)]
    Listing -->|按权限提供在售候选与版本| Select[咨询、匹配、对比]

    Operator[发起人或授权发布操作者] --> Studio[任务页、审核与发布确认]
    Maintainer[公共账号负责人] --> Studio
    Studio <-->|待办、决定、处理结果| Supervisor[Supervisor]
    Auth -.-> Supervisor
    Supervisor --> ADB[(任务运行、暂停点和决定回执)]
    Supervisor <-->|A2A 房源候选与确认前复查| Listing
    Supervisor <-->|A2A 草稿、人工处理与发布任务| Marketing[营销 Agent]
    Marketing <-->|营销域工具| MDB[(草稿修订、审核记录、发布计划与尝试)]
    Marketing -->|调用营销域发布工具| Publish[营销域 MCP 工具与渠道适配]
    Publish <-->|登录探测、二维码、发布请求与回执| MCP[xiaohongshu-mcp]
    MCP -->|使用部门会话发布| XHS[部门小红书账号]
```

## 房源登记、上架、在售校正与下架后再次申请

```mermaid
flowchart TD
    Create[经纪人代业主录入房源] --> Owner[房源域校验经纪人主体与业主档案]
    Owner -->|Customer 核验通过| Save[事务内保存房源、初始价格和状态流水及索引事件]
    Owner -->|核验拒绝或依赖不可用| RegisterBlocked[保留输入，未创建房源]
    Save -->|首次申请| Submit[记录本次申请编号与送审版本，进入待审]
    Submit --> Review[管理员审核本次申请资料的真实性]
    ReviewScope[签名管理员、精确审核操作和服务端审核范围] --> Review
    Review -->|退回并填写理由| Return[保存退回决定与资料版本]
    Return --> Edit[经纪人按理由修改]
    Edit -->|首次申请重提| Submit
    Edit -->|重新上架申请重提| Compare
    Review -->|通过| Approve[记录申请编号、审核人、审核决定及资料版本]
    Approve --> MarkLive[按本次批准执行上架并写状态流水]
    MarkLive --> IndexEvent[事务内写索引 outbox]
    IndexEvent -->|同事务提交后| Active[ON_SALE 在售]
    Active --> Select[按访问范围选用并返回来源版本]
    Active --> Correct[负责经纪人提交当前版本和变更字段]
    Correct -->|匹配版本且所有字段有效| Commit[同事务保存主表、素材、加密证号、字段流水和索引]
    Correct -->|版本过期或任一字段失效| CorrectionRejected[整笔不生效]
    Commit -->|涉及挂牌价| PriceHistory[同事务保存价格流水]
    PriceHistory --> Active
    Commit --> Active
    Active -->|日常下架或准备更换业主| Delist[保存本次下架流水和当时的资料快照]
    DelistScope[负责人授权或签名管理员及独立逐房下架范围] --> Delist
    Delist --> Registered[已登记：同一套房源的可编辑草稿]
    Registered -->|更换业主| Rebind
    Registered -->|再次点击上架| Compare{与最近一次下架快照比对}
    Compare -->|业主差异未处理或关联缺失| FixOwner[提示先调整业主关联，拦截本次申请]
    FixOwner -->|实际更换业主| Rebind[原房源关联命令：核对请求键、版本与周期]
    Rebind -->|绑定| RebindCheck[Customer 核实可用 OWNER 档案]
    Rebind -->|解除草稿关联| RebindSave
    RebindCheck -->|通过| RebindSave[事务内更新关联和版本，保存变更与索引事件]
    RebindCheck -->|拒绝或不可用| RebindBlocked[保持原草稿]
    RebindSave --> Registered
    Compare -->|本次换绑已完成| OwnerChanged[展示已办理的业主变更及其他资料差异]
    OwnerChanged -->|继续申请| Apply
    Compare -->|同一业主，基础资料变化| Changes[展示字段原值与现值]
    Changes -->|继续申请| Apply[提交时复核当前版本]
    Compare -->|资料一致且有效| Apply
    Apply -->|重新上架申请| Submit
    Compare -->|历史快照缺失| Missing[提示无法比对，保留草稿]
```

- 管理员逐次审核送审版本中的业主关联与基础展示信息。首次与重新申请都在审核通过并执行上架后才进入在售候选。待审或退回时，仅负责人和有管理权限的管理员按管理规则查看。审核决定和上架各留业务记录，可在同一事务提交。版本不符时需重新核对送审资料。
- 当前管理 API 支持冻结申请读取、审核及决定查询。`listing_application` 新申请冻结 `submitted_owner_user_id, submitted_broker_id, binding_recorded`，连同六项送审事实和下架周期在锁内复核。`listing_application_review` 保存审核人、送审版本、决定、理由和不可变回执，批准时以 `status_record_id, index_event_id` 关联同事务的流水和索引事件。详见[审核契约](../../../docs/contracts/listing-customer-frontend-draft.md#管理员审核与执行上架)。
- 负责经纪人可直接校正地址、户型、面积、挂牌价、素材等有权维护的资料，保存后继续在售，记录字段前后值、操作者、时间和资料版本。涉及价格时同事务保存价格流水。普通校正不生成上架申请或审核待办。匹配、对比和在售宣传的候选及引用复查要求 `ON_SALE`。购房签约审核通过后不再允许新推荐、新带看；起草和确认样板时按宣传用途复核，不把该房当作可出售的标的。房源全量读取权限决定访问范围。 [现有资料维护实现](../../../listing-master-service/src/main/java/com/bkanent/listing/service/impl/ListingManagementServiceImpl.java#L245) · [管理与选用规则 LR-196](../../../docs/logic-rationale.md#L1778)
- 业主比对使用档案 ID。同名的两个档案也会产生差异。经纪人在原房源完成换绑后，再次申请时可看到原业主、现业主及其他资料差异；管理员在同一次上架审核中核实当前关联。
- 在售房源更换业主依次经过下架、原房源换绑、重新申请、管理员审核及执行上架。下架时保存旧业主，换绑时保存新旧关联，审核目标为新业主及本次送审资料。
- 负责经纪人和授权管理员都可直接下架，保存实际操作者，并回到原负责经纪人的「已登记」。管理员操作按其当前权限和房源范围校验。

| 数据表 | 当前关联、历史证据与接续字段 |
| --- | --- |
| `listing_info`（首次登记） | `id` 由数据库分配，`owner_user_id, broker_id` 来自可信身份，`owner_customer_id` 来自已核验档案。保存资料和元价，`status=PENDING_REVIEW`、`version=0`。 |
| `listing_command_receipt` / `listing_price_record` / `listing_status_record` | 有请求键时以 `actor_user_id, operation, request_id` 去重，匹配 `request_hash` 后返回已有 `listing_id`。同一命令键串接初始 `new_price_yuan` 和 `action=REGISTER` 流水。 |
| `listing_private_info` | 首次登记的证号以 `listing_id, certificate_no_ciphertext, certificate_key_id` 保存。管理响应按权限读取。 |
| `listing_info`（校正及调价） | 以 `id, version` 更新提交字段，递增 `version`，保持 `status, owner_user_id, owner_customer_id`。面积为平方米，`asking_price_yuan` 为分精度元价，`total_price` 为精确万元投影。 |
| `listing_correction_record` | `id, listing_id, operator_user_id, previous_version, resulting_version, changed_fields, occurred_at, index_event_id` 串接一次校正及索引。字段 JSON 记录普通资料前后值及素材行 ID，受保护字段仅记录发生变更。调价把变更 UUID 写入 `listing_price_record.request_id`，保存 `old_price_yuan, new_price_yuan`。 |
| `listing_info` | `id` 保持不变。只更新 `owner_customer_id, version, updated_at`。换绑时 `owner_user_id, broker_id, status` 及基础资料保持原值。 |
| `listing_delist_snapshot` | 通过 `listing_id, delist_record_id` 找到下架基线，保留 `listing_version, owner_customer_id` 及五项基础资料。 |
| `listing_info`、`listing_status_record`、`listing_command_receipt`（下架） | 保持 `listing_info.owner_user_id, broker_id, owner_customer_id`，变更 `status, version`。流水记录 `from_status, to_status, operator_user_id, request_id, reason`。命令回执以实际操作人、操作、请求编号去重，并通过房源、操作者和请求编号关联原下架流水。 |
| `listing_owner_binding_change` | `id` 是变更 UUID，`actor_user_id, request_id` 唯一。按 `listing_id, delist_record_id, resulting_version` 找本周期最后一次变更。保留 `previous_owner_customer_id, owner_customer_id, listing_status, expected_version, resulting_version, decided_at`。其中新业主为空表示解除。 |
| `listing_application` | 新申请写入 `application_id, listing_id, delist_record_id, submitted_version, owner_customer_id` 及其余冻结事实。仅基线有效且同周期最新关联与当前业主一致时，预检可显示 `OWNER_REBIND_VERIFIED`；再提交时 Customer 重新验证目标。 |
| `listing_application_review` / `listing_rag_outbox` | 审核保存 `application_id, reviewed_submitted_version, decision, status_record_id, index_event_id`。换绑与下架各自的 outbox 只投影当前草稿，房源进入在售候选由当次审批后 `ON_SALE` 状态驱动。 |

## 生图来源、候选与草稿选用

| 发起方式 | 成功图片落点 | 进入送审稿的条件 |
| --- | --- | --- |
| 从方案 P 的草稿 A、修订 R 发起 | 按发起记录回到 P/A/R 的候选区；不改写 R 的已审内容，不投给同房源的草稿 B 或下一修订 | 图片已有确认发布版，经纪人明确选用其 UUID 和当前发布版，提交所见稿件 |
| 独立生成，关联房源 | 先作为独立素材保存，没有目标草稿；房源引用只说明生成来源 | 经纪人明确选择图片 UUID/版本及有权操作的目标草稿后才绑定，另记选用人和时间 |
| 独立生成，无房源关联 | 未主动共享则他人不能从库中读取或选用；作者可按作品 UUID 共享到本店或公司，库成员不可读编辑中版本、源草稿或会话 | 作者或共享范围内仍有权的成员明确选图和目标草稿；内部共享不授予市场使用权 |

素材草稿 → 作者确认发布图片 → 切换该 `imageUuid` 的当前发布版。保存编辑不动当前版；即使作者本人也不能把素材草稿用于营销选材、送审或其他消费。上述三种来源的选用入口都只接受当前发布版。发布图片既不自动共享也不等于向渠道发帖。已有共享按作品及范围延续，无须逐版重分享。方案选图时记稳定 UUID 及当时所见版本；送审和对外交付须核实确切图片版本。

同作者编辑原作 → 同 UUID 的素材草稿；重新生成不同画面 → 新 UUID。站内基于他人源作品另作时，分别记录：

1. **申请 → 决定**：申请人就直接源作品说明用途，只有该作品当前管理人可决定（交接后为接任人），不另设管理员、不超时默认同意。拒绝必须填写理由并告知申请人；调整用途重提时，新申请引用原拒绝决定，不回写原申请。批准产生指定用户对该作品和用途的许可，不设有效期或可选到期日；当前管理人可显式撤回。待办不附创作草稿。
2. **许可 → 父子版本与依赖链**：同一用户可在获准范围内创作多件，不逐件申请或扣次。A/v2 → B/v1 → C/v1 中，C 归 C 的创作者，用新 UUID，直接父引用为 B/v1，不是 A 的当前版。领域由 B/v1 取回其真实父引用及上游许可，连同本级许可逐级核对；有环、缺链或用途超出任一级范围均不放行。不因 B 拥有新 UUID 而重置权限，也不取得营销发布权。下载后站外加工再上传不追踪、不推定来源。
3. **站内素材发布 → 源作者只读视图**（不触发营销发布）：仅取站内已发布衍生成品，只返回创作者、实际源版本、成品名称、已发布状态和已发布版预览。未发布作品及后续编辑稿不进入列表或计数；不显示其名称、进度、数量、存在与否、预览或私人会话。

**生成批次的重试。**首次失败 → 只重试仍失败的项（最多再三次）；成功即停止。同一批次、项及尝试的回执重放不新建 UUID、版本、失败记录或重试；不同项或不同尝试即使同一失败码也分别记录。耗尽后展示成功与失败项，由经纪人手动重新生成所选失败项，或仅选用成功素材的当前发布版送审。没有人工选择不送审，失败项不进冻结快照。AI 图可作销售宣传，逐图在预览和渠道成品明确显示「AI示意图」，不得标作实拍或用来证明房屋实际状况。

## 营销草稿、房源复查和人工决定

```mermaid
sequenceDiagram
    actor U as 发起人
    participant F as 前端
    participant S as Supervisor
    participant L as Listing Agent
    participant M as 营销 Agent
    U->>F: 按挂牌状态包含、排除或组合选房或案例
    F->>S: 提交筛选，委托营销选材
    S->>M: 传递两个状态条件
    M-->>S: 请求 Listing 候选
    S->>L: 传递同一筛选和受信上下文
    L-->>S: 仅返回授权且用途合格的候选引用、真实状态和版本
    S->>M: 回传候选结果
    M-->>S: 返回可选择的候选页
    S-->>F: 展示受权候选，不提供该案例房源的预约入口
    F->>S: 提交所选引用及用途，新建或继续原方案
    S->>M: A2A 委托起草，携带已选房源引用
    M-->>S: WAITING_DOMAIN 请求房源可选状态与快照
    S->>L: A2A 校验可选状态并取房源快照
    L-->>S: 当次营销用途的房源事实或不可选结果
    S->>M: RESUME_DOMAIN 回传房源结果
    alt 房源可选
        M-->>S: 已存草稿及候选素材
        S-->>F: 展示同一草稿的候选，列出生成失败项
        U->>F: 选定成功素材的当前发布版并提交营销草稿送审
        F->>S: 提交稿件修订与所选图片 UUID 和版本
        S->>M: 校验草稿、选用关系与经纪人权限
        M-->>S: WAITING_HUMAN 所选稿件的待审核动作
    else 普通下架等不适用本次营销用途
        M-->>S: WAITING_HUMAN 重新选择房源
        S-->>F: 保留任务，提醒重新选择房源
    end
    loop 当前草稿存在且待审核
        S-->>F: 展示草稿与具体审核待办
        U->>F: 提交退回意见或确认草稿
        F->>S: 办理决定，关联待办和草稿版本
        alt 退回修改
            S->>M: A2A 退回决定、版本和意见
            M-->>S: 保存同任务新版，等待经纪人选材并再次送审
        else 确认草稿
            S->>M: RESUME_HUMAN 确认当前草稿版本
            M-->>S: WAITING_DOMAIN 请求复查当前房源
            S->>L: A2A 复查房源状态和草稿引用的挂牌价
            L-->>S: 当次营销用途的房源事实或不可选结果
            S->>M: RESUME_DOMAIN 回传复查结果
            alt 普通下架等不适用本次营销用途
                M-->>S: WAITING_HUMAN 重新选择房源
                S-->>F: 返回草稿阶段，保留旧稿并提示重新选择
            else 签约审核通过且交易尚未完成
                M-->>S: 作为样板复核，不换房；仍称可售则改稿并重新送审
            else 交易已确认成功
                M-->>S: 明示已成交案例，复核所选图文用权、去识别和无该房预约；不合格不批准
            else 在售房源挂牌价变化
                M-->>S: WAITING_HUMAN 价格变更与可选决定
                S-->>F: 暂停确认并展示原引用价和当前价
                U->>F: 选择更新改稿或不更新并确认原稿
                F->>S: 提交绑定该次提醒的选择
                S->>M: RESUME_HUMAN 回传用户选择
                M-->>S: 按最新复查结果送审新版或冻结原稿
            else 可选且价格一致
                M-->>S: 保存审核结论和已确认的内容素材快照
            end
        end
    end
```

草稿可以多次退回。每次使用原任务和草稿标识，保存新的草稿版本并创建新待办，同一退回决定重放时复用已经生成的新版。重新选择房源后先取新房源快照，再在原任务内送审。调价时，用户选择「不更新，确认原稿」可继续发布准备，营销域同一笔审核记录须能说明「已提示调价，用户选择不更新」，并保留原引用价、提示时现价、发生时间、操作者和内容版本。草稿审核通过时绑定审核对象、素材及房源事实快照。此后发布阶段以该冻结快照为输入。 [现有内容版本与发布快照](../../../sql/migrations/20261026_marketing_campaign_lifecycle.sql#L2) · [审核素材版本缺口 KI-276](../../../docs/known-issues.md#L2262)

### 已选图片发布新版后按目标分流

| 确认发布图片 → 按稳定 `imageUuid` 查所有引用 → 核对渠道目标及实际尝试 | 方案、快照与下一次操作 |
| --- | --- |
| 未发：工作稿、待审核 | 工作稿解析当前发布版，送审/决定须对应新图；不准针对旧版的迟到决定。 |
| 未发：已审待发、已确认待执行或等待扫码 | 基于新图新建方案修订 → 重新审核 → 明确确认新计划 → 才可交付该目标。旧审核和旧计划确认不得再用，保留旧图文、原房源事实及确认记录。 |
| 已实际发布 | 通知该次实际发布人有新图，不改原帖、已发快照、外部 ID 或回执，不要求重发。 |
| 已送出但回执不明 | 保留原尝试，先核对。查实已发只作更新提醒；查实未发按未发目标走新图修订及两次人工确认，不带上其他已发目标。 |

同一方案可能同时命中多行，不能按整单状态更新。执行时仍须比对当前图片发布版和已确认的确切版本，不因事件延迟放行旧计划。保存素材草稿、收到更新通知、读过通知都不会向渠道发请求。

## 发布确认、渠道登录和人工重发

```mermaid
sequenceDiagram
    actor U as 发布确认人
    actor A as 公共账号负责人
    participant F as 前端
    participant S as Supervisor
    participant M as 营销 Agent 与本域发布工具
    participant X as xiaohongshu-mcp
    S->>M: A2A 从已确认快照准备发布
    M-->>S: 计划编号、版本、快照摘要及目标账号
    S-->>F: 展示最终文案、素材和目标账号
    U->>F: 点击发布，确认当前计划版本
    F->>S: 提交人工确认记录
    S->>M: A2A 执行，携带计划版本和本次确认
    M->>X: 核对部门会话与目标账号
    alt 登录失效
        X-->>M: 登录过期或待登录，返回二维码
        M-->>S: 待登录与恢复指引
        S-->>F: 保留计划并展示登录待办
        A->>X: 扫码恢复部门账号登录
        X-->>M: 部门会话已恢复
        M-->>S: 登录恢复结果
        alt 当前计划仍有效
            S-->>F: 回到原计划确认页
            U->>F: 核对后再次点击发布
            F->>S: 提交新的人工确认记录
            S->>M: A2A 执行并核对已选会话
        else 图片已发布新版
            S-->>F: 旧确认不能用，转新修订审核及新计划确认
        end
    end
    alt 目标明确未发、图为当前发布版、计划确认及用权均有效
        M->>X: 使用部门账号提交已审版本，不查询挂牌状态或价格
        X-->>M: 明确成功、失败或结果待核实
        M-->>S: A2A 返回已记录的发布尝试和回执
        S-->>F: 展示本次发布状态
    else 已发、结果待核实、图版过时或确认及用权不满足
        M-->>S: 不向渠道提交，保留已有回执
        S-->>F: 按目标显示已发提醒、核实原尝试或新图重审待办；用权未核实不放行
    end
```

执行前核对目标的实际尝试、图片当前发布版、计划及快照、确认记录、用权和目标账号会话，不重查房源价格或状态。部门账号与平台确认人分别记录。MCP 明确返回成功只办结对应目标的尝试，保存响应和实际返回的外部笔记 ID。登录恢复不替代计划确认；计划过时不能回到旧确认继续发。渠道返回不明确时，保留原尝试待核对。

人工发现漏发时，原确认人、按离职交接规则有权接续的经纪人或相应部门发布管理员登记「确认未发布」，保存复核人、时间、原因和原尝试引用。操作人核对并明确确认重发后，创建新的发布尝试，关联原确认、原尝试及本次确认。同一次点击重复送达复用同一回执。原回执与人工复核记录可一起查看。 [现有请求、回执和尝试 SQL](../../../sql/migrations/20261026_marketing_campaign_lifecycle.sql#L90)

## 撤权通知、到期处置与离职交接

**撤衍生许可**：记录撤回事件、直接源当前管理人、受授人、许可 ID/版本和生效时间 → 由该许可反查全部实际依赖的父子版本，逐层至叶节点。每个未发布衍生版本（含已发作品的新草稿）暂停加工、选用及首次素材发布，保留本人草稿和不可变历史；只有重新获准且整链覆盖才恢复。每个已发布的受影响素材版本，无论是否用于营销，都向对应有权办理人发成品提醒，不强改帖、不据此调用渠道。若有实际营销使用，按确切图版、用途、目标渠道另核发布权，仍有独立覆盖则继续展示，仅实际失权才走下述三天处置。按撤回事件、受影响版本或实际使用、收件人去重；办理前复核当前版本和所依赖许可，不以旧事件暂停已重授权版本。内部遍历结果不作为源作者的草稿列表或计数。

1. 仅撤库共享 → 新方案不可再从该库选图 → 通知已发布者，不强改原帖；已发目标仍有独立有效发布权则继续展示，无三天处置。撤前已选而未发的目标不重新选库图：核实独立有效发布权是否同时覆盖本次精确用途、目标渠道和实际使用的当前发布版。齐备 → 依原流程跟版、送审并确认计划后发布；缺失、不匹配或无法核实 → 换图。入选不代表授权；跟版或换图后旧审核及旧计划确认均不能沿用。另有发布许可失效时，从该许可 → 实际依赖的方案及版本 → 图片 UUID/版本 → 实际尝试及渠道目标，逐项核对本次用途与独立许可；只有目标实际发布权失效才进入以下处置，立即禁该项新发、重发。
2. 立即站内通知仍有权接收的该次实际发布人；已交接的待办送有权的现负责人，不依赖已停权账号接收。通知与处置记录逐项列明授权、方案及版本、图片 UUID/版本、渠道目标和同一截止时间；处置另记每项结果、证据、实际处理人和时间。已读、认领、转交不是办结。
3. 截止时间 = 该目标实际发布授权失效时间 + 三天。届时复核当前展示，未处理的站内受影响项自动下架；仅当平台版本无法单图替换时，才下架并保留最小受影响发布版本。其他图片、版本及独立有效授权保留，不改冻结图文、房源事实或原回执。换图走新版重审、确认；旧待办不能撤新版。外部只通知手工处理、核实；无对应证据保留待处理或未知，不因到期调用外部强制下架。
4. 正常离职申请 → 分别从全库和待办取清单（含未使用、未共享私图和全部未结业务）→ 指定同一名有权在岗经纪人 → 逐项核对动作、资源权限及本人接收记录 → 两份清单均交妥才办结。任一漏项、分给多人或默认管理员接管都不算办结。紧急停权独立执行。仅更新素材管理和待办责任人；保留 UUID、来源及实际源版本、作者、权利依赖和原共享范围，私图不入共享库。不移交原账号、凭据或私人会话；接手人以本人权限办理，各次实际发布人及原三天截止不变，交接和处置另记实际操作者及时间。

## 主要表与字段

| 落库方与用途 | 现有表与字段 | 目标记录及关联 |
| --- | --- | --- |
| Listing 在售资料校正 | 当前资料与版本存于 `listing_info`，素材存于 `listing_asset`，价格变化有 `listing_price_record`。 | 字段级变更记录拟保存 `listing_id, from_version, to_version, changed_fields_json, operator_user_id, request_id, created_at`，按字段权限保留前后值。普通校正与当前资料原子提交，房源状态仍为 `ON_SALE`。敏感值沿用其保护方式。 |
| Listing 更换业主 | `listing_info.id, owner_customer_id, version`。新业主指向 `customer_profile.id` 对应的有效业主档案。 | 拟在变更记录保存 `listing_id, delist_record_id, from_owner_customer_id, to_owner_customer_id, listing_version, operator_user_id, created_at`。当前关联和记录在同一事务写入。申请时核对本次下架周期的变更记录和当前有效关联。 |
| Listing 下架草稿与再次申请 | 当前草稿沿用 `listing_info.id, owner_customer_id, title, address, layout, area, asking_price_yuan, status, version`。下架动作见 `listing_status_record`。 | 拟按下架流水关联不可变的 `listing_id, delist_record_id, listing_version, owner_customer_id, facts_json`。预检和提交均由服务端读取最近一次下架快照。按当前办理人的管理权限展示字段、原值及现值。 |
| Auth 和 Customer 提供可信身份、业主与部门关系 | `bk_auth.user_account.id`；`auth_user_business_identity.user_id, identity_type, identity_id`；`auth_org_membership.user_id, org_id, status, valid_from, valid_until`；`bk_customer.customer_profile.id, profile_type, owner_user_id`。 [用户和客户表](../../../sql/migrations/20261013_mysql_init_bootstrap.sql#L17) · [业务身份](../../../sql/migrations/20261026_auth_business_identity_mapping.sql#L4) · [组织](../../../sql/migrations/20261110_auth_organization.sql#L27) · [客户负责人](../../../sql/migrations/20261111_customer_user_owner.sql) | `actor_user_id` 取可信 Auth 主体，`broker_id` 取受信经纪人映射；`owner_customer_id` 引用客户域 `OWNER` 档案。发布管理员权限和部门范围用 Auth 事实核验。 |
| Listing 房源及上架 | `listing_info.id, broker_id, owner_user_id, owner_customer_id, title, address, community_name, district_code, layout, area, floor_level, decoration, school_zone, traffic, total_price, asking_price_yuan, status, ocr_status, verification_status, verification_source, verification_remark, version, deleted`。主表还有历史 `owner_name, certificate_no, property_certificate_url, contract_url` 字段。关联 `listing_asset.listing_id, asset_type, storage_key, visibility, status` 和 `listing_private_info.listing_id, certificate_no_ciphertext, certificate_key_id`。 [房源表](../../../sql/migrations/20261013_mysql_init_bootstrap.sql#L71) · [扩展列和子表](../../../sql/migrations/20261105_listing_internal_business.sql#L5) · [房源负责人](../../../sql/migrations/20261111_listing_user_owner.sql#L4) | 上架申请记录包含 `application_id, application_type, listing_id, listing_version, submitted_by_user_id, submitted_at, status`。审核决定关联 `application_id` 和送审版本，并记录 `reviewer_user_id, decision, reviewed_at, return_reason`。上架流水引用本次申请及通过决定，生效后业务状态转入 `ON_SALE`。 |
| Listing 价格、状态及写入回执 | `listing_price_record.listing_id, old_price_yuan, new_price_yuan, reason, operator_user_id, request_id, created_at`；`listing_status_record.listing_id, from_status, to_status, action, reason, operator_user_id, request_id, created_at`；`listing_command_receipt.actor_user_id, operation, request_id, request_hash, listing_id, status`。 [房源流水与回执](../../../sql/migrations/20261105_listing_internal_business.sql#L126) | 复用现有流水和操作归属。对外来源快照携带 `listingRef`、`revision`、`contentHash`、价格单位、挂牌状态及观察时间，供 Supervisor 交给营销确认流程。 |
| Supervisor 任务暂停、待办与续接 | `agent_orchestration_run.run_id, user_id, request_json`；`agent_tool_invocation.run_id, call_id, capability_id, arguments_hash, status, result_json, remote_association_json`；`agent_workflow_checkpoint.task_id, session_id, trace_id, workflow_status, pending_approval_id, snapshot_json, checkpoint_version`；`agent_workflow_approval_claim.approval_id, task_id, approval_version, decision_status, result_json`。 [编排日志](../../../sql/migrations/20261004_supervisor_orchestration.sql#L3) · [暂停点与审批回执](../../../sql/migrations/20261013_mysql_init_bootstrap.sql#L761) | 待办关联 `runId`、原 A2A Agent 和子任务、`actionId`、动作与契约版本、业务对象和版本、办理人或授权范围、展示快照引用。续接记录携带决定标识与实际操作者；重复提交核对动作和内容摘要后复用结果。 |
| Marketing 图片生成与选用 | 草稿中的 URL 或封面字段不能区分生成来源与草稿选用。 | 批次记录生成时的房源引用、可空的发起方案/草稿/修订；项记录图片 UUID、版本、尝试序号及结果。方案选用关系记目标草稿、稳定 `imageUuid`、选用时所见版本、选用人及时间；审核和发布快照另存确切版本及对应 AI 示意标识，不随当前发布版变化。 |
| Marketing 作品、共享与衍生来源 | 不从方案、URL 或图片相似度推断作品归属。 | 作品记 UUID、原作者和现管理人，区分编辑草稿与当前发布版本；库共享关联作品和范围。申请记申请 ID、直接源 UUID、申请人、用途、重提所引用的原拒绝决定；决定另记审批人、结果、理由和时间。衍生许可记 ID/版本、受授人、作品及范围，不设到期字段；显式撤回另记事件、管理人及时间。每个衍生版本关联直接父 UUID/版本和各级实际依赖的许可 ID/版本，同一许可可被多件引用；重新获准追加授权关联，不覆盖旧链。源作者视图仅从站内发布记录取五项成品信息，不以草稿表生成列表或计数。 |
| Marketing 用权、处置与责任交接 | 发布尝试可定位计划和渠道目标，不单凭回执推断图像权限或处置结果。 | 用权依赖关联授权、方案及版本、图片 UUID/版本、用途和渠道；处置项另关联发布尝试、目标、撤权生效时间、原截止时间、结果及依据。创建人、尝试的实际发布人、开放事项现负责人分开存，每次交接与处理留实际操作者及时间。 |
| Marketing 草稿版本与人工内容审核 | `marketing_content.id, listing_id, owner_user_id, title, copywriting, asset_urls, cover_image_url, video_url, version_no, audit_status, status`；`marketing_campaign_content_revision.id, content_id, revision_no, content_hash, snapshot_json, data_mode, created_at`。 [草稿表](../../../sql/migrations/20261013_mysql_init_bootstrap.sql#L235) · [内容负责人](../../../sql/migrations/20261111_marketing_user_owner.sql#L4) · [内容修订表](../../../sql/migrations/20261026_marketing_campaign_lifecycle.sql#L2) | 保存草稿修订与素材摘要、原稿中的房源引用和来源版本。审核决策绑定该修订、审核人、时间、退回意见，并关联 Supervisor 决定。调价审计包含提醒编号、展示的新旧价格与单位、当前来源版本、用户选择和最终保留的草稿版本。 |
| Marketing 发布计划与目标账号 | `marketing_campaign_plan.plan_id, owner_user_id, content_id, content_revision, content_hash, asset_hash, targets_hash, snapshot_hash, plan_version, status, content_snapshot_json, assets_snapshot_json`；`marketing_campaign_plan_target.plan_id, target_index, platform, account_id, account_revision, external_account_ref, arguments_hash`；`marketing_campaign_account.id, platform, external_account_ref, permission_code, revision_no, active`。 [账号、计划及目标](../../../sql/migrations/20261026_marketing_campaign_lifecycle.sql#L35) | 计划绑定已通过的草稿审核记录。平台用户的发布确认绑定 `plan_id`、`plan_version`、`snapshot_hash`、目标账号、本次确认人和时间；部门归属绑定共享渠道账号。会话凭据由渠道适配维护。 |
| Marketing 执行、回执与人工重发 | `marketing_campaign_publish_request.plan_id, owner_user_id, request_id, body_hash, receipt_id`；`marketing_campaign_publish_receipt.receipt_id, plan_id, request_id, status, data_mode`；`marketing_campaign_publish_attempt.attempt_id, receipt_id, plan_id, target_index, account_id, status, external_publish_id, message, attempt_version`；`marketing_campaign_outbox.event_id, attempt_id, state`；`marketing_campaign_event.event_id, attempt_id, event_type, payload_json, created_at`。 [发布流水](../../../sql/migrations/20261026_marketing_campaign_lifecycle.sql#L90) | 本次执行与确认记录关联；重发增加原尝试引用和人工复核记录。现有请求表 `UNIQUE(plan_id)` 需要演进为可保留多次受确认发布请求的存储关系，继续对单次点击执行幂等。 |

## 关键验收点

| 场景 | 从用户操作追溯到的结果 |
| --- | --- |
| 首次上架、重新上架、退回后重提 | 每次申请都生成本次待审记录。管理员批准这份申请后才可执行上架，只有进入 `ON_SALE` 后才纳入候选。 |
| 下架后只改挂牌价 / 更换业主 | 只改价时展示两次价格。换业主时在原房源办理换绑，保存前后业主，当次申请数为零。经纪人再次申请时可使用新的业主关联。 |
| 在售房源调价 | 价格和版本同步更新，原价、新价、操作者、时间和请求编号可查。 |
| 在售校正地址、户型、面积或素材 | 保存新版本与变更记录，房源继续在售，本次上架申请和审核待办的数量均不增加。 |
| 在售更换业主关联 | 先下架并退出候选，原房源换绑后仍处于已登记；重新申请并取得本次管理员批准，执行上架成功后才再次进入候选。 |
| 草稿退回、确认期间调价或普通下架 | 同任务生成新版并重新送审，或明确确认保留原价并有提醒审计；普通下架提示换房并保留原任务。 |
| 草稿通过、发布计划确认 | 保存的发布版本可按确认记录追溯到草稿和素材快照；确认后的房源价格变化留在房源业务中。 |
| 部门小红书账号待登录或人工重发 | 扫码后计划仍有效才可再次确认；新图已发布则先重审并确认新计划。MCP 回执与原尝试、复核决定、新尝试均可单独查询。 |
| 甲 v2 保存、确认发布、重放通知 | 保存时仍用 v1；作者确认发布 v2 后，作者和共享范围内有权者均使用 v2，私图仍私有。未发方案不得用 v1 旧批准确认；重放不增加修订或渠道调用。 |
| 同方案目标 A 已发、B 待发、C 超时 | A 仅通知，不改已发快照和帖子；B 就新图修订重审、确认后单独发。C 核实前不重发，按结果走已发或未发分支；旧房源事实不被改写。 |
| 同作者编辑、获准用户站内另作两件、下载加工再上传 | 原作编辑同 UUID；两件衍生作品各用新 UUID、归创作者，记录实际源版本及同一有效许可，不扣次。只发布一件时源作者只见该成品，不知另一草稿是否存在；站外加工不追踪或推定来源。 |
| 仅撤库共享，撤前已选的方案尚未发布 | 新方案不能从库选；原方案按当前发布版逐目标核验独立发布权，用途、渠道、版本均覆盖则可继续，否则换图；不跳过跟版、重审和计划确认。 |
| 撤库共享、独立发布许可随后失效 | 已发布者先收通知，持证期间继续展示，不启动处置。只从实际发布权失效起计三天。 |
| 全库中仅剩一张从未使用、从未共享的私图 | 漏交不能办结；同一人接收私图管理责任和全部未结业务，不改来源、作者、权利和原范围，不得借交接进入原账号或私人会话。 |
