## Why
现有工作台以每个 Work 的私有 session 恢复运行，不能表达普通问答和同一产品会话中的多个并行目标。用户要求 V2 继续工作，V3 独立建设，验收后再切换。

## What Changes
- 增加私有产品会话、时间线、Work 关联及可恢复命令，保留所有既有运行标识。
- Supervisor 入口在创建工作之前理解指令；普通问答不创建 Work，待决策仍使用原审批。
- 复用工作台和 Agent 的权威领域方法，只为冻结清单中的既有业务补齐缺失的受权入口。
- 仅隔离接入，不在本轮启用生产入口，不改 RAG、组织架构或外部系统。

## Impact
- 前端配套：BkAnentFrontend 的 design-conversation-workspace-v3；HTTP 契约见 contract.md。
- 涉及 Agent Studio、Gateway/Auth 路由验证及已有业务领域授权入口；受影响的领域按清单逐项联验。
- 使用受管迁移清单和独立测试数据；真实 MySQL、MQ 与切换是独立验收门禁。
