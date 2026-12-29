# 规划门店复盘的 Listing 真实来源授权

状态：**仅规划，未启动，默认不启用**。不修改现行代码、角色、权限目录、接口、环境或本人确认入口。

## Why

[门店复盘替代归档](../archive/2026-12-23-implement-store-business-review/archive-disposition.md)保留了尚未满足的来源门禁。已确认本人在工作台与对话复用同一平台经营流程；真实 Listing HTTP 只验证了拒绝（`SOURCE_ACCESS_DENIED`、不回退模拟、不新增事项），并未验证有权取到门店真实来源。根据 2026-12-23 的用户决定，正向来源接入单独规划，不并入 [对话受限委托](../archive/2026-12-29-implement-store-review-scoped-delegation/proposal.md)，不以归档替代验收。相关问题见 [KI-273](../../../docs/known-issues.md)。

## What Changes

- 仅规划现行 `platform-operations-service` 到 Listing 的受限业务事实**只读查询与复查**；先核现有获准接口/身份能否承接，不新增权限点、角色、默认授予、通用服务代理或权限旁路。
- 输入必须可核到当前已认证人、可信门店、用途、事实类型与期间，以及下游真实来源的精确版本和摘要。若现有契约无法证明这些绑定，维持关闭，另行确认方案，不以关键词、当前门店推算历史、宽范围读、模拟结果或旧回执替代。
- 独立隔离联验真实服务的有权正向、拒绝、空结果、撤销/过期、版本变化、不可用及无副作用。不连接生产，不凭模拟证明企业实际数据；不处理交易/客户/访谈明细、经营归期口径、Memory 或生产部署。

## Capabilities

### New Capabilities

- `store-review-listing-source-authorization`：仅定义门店复盘消费 Listing 事实的最小只读授权及验收门槛。

### Modified Capabilities

无。首版本人确认、原权限边界及模拟标识保持不变。
