# 6.7 重新上架与原业主身份修订

- [真实经办及独立审核 Chromium](https://github.com/crj-tik/BkAnentFrontend/commit/380d6a41ca748de3d5bbc4d9d4f3d73f471dd181)：历史下架快照缺失而当前资料齐全时可直接生成独立 RELIST 待审；当前户型缺失不能提交。原经办和无专项经纪不能代审核。原批准同请求只回原历史，不能使房源重新上架；独立专项审核员对本次确切版本批准后上架。原下架流水不补造历史。
- 增量后端复验使用 `9e1a09d2923bb280b6a477c3ad06b6f0c75d88a7` 的 Gateway、Auth、Customer、Listing，真实 MySQL 8.4.11 执行 253 个受管迁移。隔离经办提交重上架后通过真实 Customer PUT 更正姓名，由受管触发器递增身份修订，不手改修订号。旧版本及旧身份申请被拒；后一项返回 `409 OWNER_IDENTITY_CHANGED`，房源仍下架、申请仍待审，不能生成批准。独立审核员明确退回旧申请，原经办据现资料及新身份修订重提；错版和非审核员均拒，只对正确版本重新批准。
- 完全重启 MySQL 和四服务后读回同一原批准、明确退回和新批准；共两次实际上架、三份审批决定、零补造下架快照、旧失败尝试零回执。实际退出码 0。证据标记为 `RELIST_OWNER_CHANGED_ACTUAL_CUSTOMER_GATEWAY_REJECTS_APPROVAL_WITH_NO_STATE_CHANGE_OK` 和 `RELIST_OWNER_CHANGED_MYSQL_COLD_ORIGINAL_RETURN_AND_APPROVAL_OK`。
- 独立回环及合成账号复跑：准备同版本四个可执行包和 MySQL 8.4.11（沿用受管 runner 的 MySQL 与依赖路径设置），运行 `BK_LISTING_REGISTRATION_DAY_STORE_PROBE=1 BK_RELIST_OWNER_REVISION_PROBE=1 bash scripts/verification/run-packaged-listing-source-rehearsal.sh --source-only`。此旗标借用四服启动器，不开启无关的挂牌门店归属专项。探针仅用临时合成数据，不更改目标配置、权限、已交付环境或生产。
- 证明范围：客户身份变更已提交、实际审批比对随后发生。LR-461 在房源锁外读取有效期最多五秒的签名比对，房源事务内复核本次资料和证据期限；不证明签发后客户并发更新与房源提交跨库原子，也不代表目标环境已部署。
