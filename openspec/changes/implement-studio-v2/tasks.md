## 1. P0 Public contracts and authentication

- [x] 1.1 Fix exact-method refresh Gateway routing while preserving existing token verification.
- [x] 1.2 Implement principal-filtered public capability contracts and stable Studio errors.
- [x] 1.3 对现已公开的 Studio 工作、候选/比较、私人体系与回执按真实主体、确切业务动作及来源授权；目录只显示当前可见能力，各领域仍逐请求独立验权。[实际隔离验收和权限边界](identity-acceptance.md)。

## 2. P1 Persistent work

- [x] 2.1 Add work, context/UI revision, run/message/command association migrations and current initialization manifest entries.
- [x] 2.2 Implement private work creation, authorized cursor history, snapshot and whitelisted UI state.
- [x] 2.3 Implement context OCC and preserved input snapshots with affected-result freshness.
- [x] 2.4 Implement idempotent run submission/receipts using existing NEW/CONTINUE rules and runtime query.
- [x] 2.5 Implement run/message/artifact pagination and event recovery watermarks or explicit buffered recovery contract.

## 3. P2 Artifacts and comparison

- [x] 3.1 Add typed public artifact projections and stable series/revision mapping without rewriting legacy records.
- [x] 3.2 Implement authorized append-only save/history/restore with expectedVersion and source/dependency metadata.
- [x] 3.3 Implement read-only compare command, reliable receipt and server-side Work result registration.
- [x] 3.4 Correct compare snapshot/cache invalidation and price units based on authoritative source semantics.
- [x] 3.5 Implement safe AI revision references and dirty-edit conflict semantics.

## 4. P3 Controlled business actions

- [x] 4.1 Extend command receipts and actual hashed invocation arguments with immutable plan/version bindings. [真实审批、原版参数与原回执验收](approval-binding-acceptance.md#r2-实际结果2026-12-23)。
- [x] 4.2 按现行首版验收营销发布：工作台与对话复用同一 V2 面板；本人从原已审领域稿明确申请，原部门具名有权人员复核冻结申请、稿件与素材确切版本及当前权限后明确确认内部入队；未配置不写，未知按原键核对，不重发。真实 Broker ACK 仅表示已入队，不要求外部账号、平台发布或旧 Studio 通用发布命令。[现行证据与边界](current-entry-audit.md#42-可复核的现行发布合同)。
- [ ] 4.3 Implement selected-settlement preview/confirm and distinguish batch creation from payment bookkeeping. （历史方案已由[合同与结算退役](../../specs/contract-settlement-retirement/spec.md)替代，未按旧方案交付，不重建或计为通过。）
- [x] 4.4 对保留的当前直达业务写入口执行等价主体、动作、原资源和审核保护。隔离真实验证现行营销 V2、旧模拟兼容两路径的冻结状态、撤权、同键原回执及零重复；复用已验复盘的同一签名入口。[4.4 实际验收和范围](direct-write-acceptance.md#r1-实际结果2026-12-23)。

## 5. P4 Domain integration

- [x] 5.1 Expose contract status-check separately from actual clause review/evidence and missing-document outcomes.
- [ ] 5.2 Implement authorized interview entry recovery and reliable turn-receipt contract without exposing persistent tickets.
- [x] 5.3 按确认的首版复用现行业务域私有文件登记、上传和读取、本人 Media 原批次任务状态和证据的受保护入口；Studio 旧媒体只读安全历史，不新增通用工作附件、任意 URL 或裸任务读取。实际 MinIO 与目标 Media 部署联验保留为 KI-239 独立部署门禁。[隔离证据与边界](protected-assets-acceptance.md)。
- [x] 5.4 保留本人工作关键词/游标与独立实时待决策入口；按真实接口提供现行专业分页和来源、可用性、权限边界，不从工作摘要推断待办，不对列表数组伪造服务端分页。[实际验收及后续会话方向](professional-pagination-acceptance.md)。

## 6. Delivery

- [x] 6.1 Compile affected modules and resolve implementation diagnostics.
- [x] 6.2 Update API/schema examples, LR/KI and deployment/rollback prerequisites with actual verification limits.
- [x] 6.3 Commit and push verified scoped changes according to repository instructions.

## Implementation handoff

P0/P1/P2 source and the frontend are delivered in this batch; full P3/P4 remains explicit work under KI-114. The retired generic Studio publish-plan action is closed; current V2 publication acceptance follows 4.2. Persisted interview-response lookup is a partial KI-12 improvement. No deployment or schema application has been performed. Current work stays owner-scoped with keyword/cursor pagination. Current approvals stay in their independent endpoints; work-list status and needsDecision filters are outside the confirmed scope. See the 5.4 evidence; shared Session across multiple Works is an explicitly deferred design direction, not an implemented first-edition feature. See docs/studio-v2-api.md and the sibling frontend backend-integration-prompts-v2.md for concrete continuation instructions.

Source delivery commit 35afd8d was pushed to origin/dev-fix with explicit user authorization after automatic approval initially rejected the unverified destination. Frontend production build and affected backend module compile succeeded; no test suite or runtime migration was executed. Unrelated working-tree changes remain outside this delivery.
