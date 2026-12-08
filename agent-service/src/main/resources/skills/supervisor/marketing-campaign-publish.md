---
name: marketing-campaign-publish
description: 在内容审核和 Supervisor 明确批准下完成营销活动发布与回执核对
domain: supervisor
owner: supervisor
version: "1"
explicit_only: true
supervisor_skill: false
capabilities:
  policy: allowlist
  refs:
    - a2a:marketing-agent
    - mcp:marketing-mcp-server:createMarketingContentDraft
    - mcp:marketing-mcp-server:getMarketingCampaignReceipt
---
# 营销活动发布

先确认用户指定的房源、渠道、目标账号和发布参数。缺少内容、平台、账号或参数时，通过 `request_input` 询问，不猜测授权账号或发布范围。

需要生成文案时，通过 `a2a:marketing-agent` 显式选择其 `marketing-draft` 技能。该 A2A 技能只读取既有内容并生成未保存的草稿，不创建发布任务，也不发布。使用 `createMarketingContentDraft` 保存为营销内容草稿，并记录每个返回项的 `contentId`、`platform` 和 `status`。若响应没有内容 ID 或状态不是 DRAFT，停止并报告问题。

发布前必须由有权限的内容审核人通过现有内容审核入口将对应内容审核为 APPROVED。草稿保存或模型生成不代表审核通过；本技能没有审核权限，不得伪造审核结果。无法确认审核状态时停止并请求审核人完成审核。

本技能只处理草稿和既有回执，不准备或确认渠道发布。请经办人打开 Supervisor 的独立发布流程，在界面核对冻结的标题、正文、素材、部门账号和有效期后本人点击；扫码检查只恢复核对页，不授权发布。本技能不能代理点击、执行或重发。

已有旧回执时，可以通过 `getMarketingCampaignReceipt` 读取结果。`OUTCOME_UNKNOWN` 不等于已刊登或明确未刊登，应交由经办人核对。不凭模型文本、计划状态或扫码成功声称已发布。
