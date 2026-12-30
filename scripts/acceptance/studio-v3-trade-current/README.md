# 原签约/过户当前态只读隔离复跑

本轮只读取原 current；原当前入口不再有效（终止/办结脱离活动范围、撤权或未知）时不回查 history，不推定为空、不产生完成事件。签约登记与过户当前态分别沿原本人/专项范围；原角色权限保持不变，无新写入口。

- SIGNING_REGISTRATION：ID 为原 listingId:signingId（十进制房源编号与原 canonical UUID）；version=原 registrationRevision。
- TRANSFER_EVIDENCE：ID 为 listingId:signingId:submissionId（原 canonical UUID），version=原 evidenceRevision。只有当前权威接口明确 NOT_SUBMITTED、submissionId=null、evidenceRevision=0 时，ID 末段为 none；无权限、缺失、未知不是 none。
- 目标 SIGNING_REGISTRATION_READ、TRANSFER_EVIDENCE_READ、TRADE_STATUS_READ（明确同时选择两种目标）。用户句：请核对这份签约单的状态 / 请核对这份过户材料的状态 / 请核对选中的签约和过户状态。
- 结果只暴露各选中对象 ID、当前状态、原版本、受权原读回执摘要（SIGNING_STATUS_READ / TRANSFER_STATUS_READ）。金额、材料、私人的原因/文字、业务写入摘要/票据一律不进入 V3。
- 原读取路径：/listings/{listing}/signing/registrations/{signing}；本人 /transfer-submissions/current、专项 /transfer-review/current（接在原签约路径下）。原历史界面不变。

同一统一候选 checkout Java17/Maven：

    mvn -pl agent-service,listing-master-service -am -Dtest=StudioTradeCurrentGoalSourceTest,StudioTradeCurrentReadTest -Dsurefire.failIfNoSpecifiedTests=false test
    out="$(mktemp -d)"
    BK_V3_REPO=/path/to/candidate BK_V3_HTTP_FIXTURE_DIR="$out" scripts/acceptance/studio-v3-trade-current/native-run.sh &
    python3 scripts/acceptance/studio-v3-trade-current/native-smoke.py "$out"
    wait

默认实际原单样例在原签约登记+独立专项批准后，由原本人 HTTP 提交合成过户材料。可设 BK_V3_TRADE_SEED=none 复跑另一隔离库，原批准但未提交材料（不造 submissionId）。用户浏览器只允许原 current/队列 GET 和真实已整合 V3 入口，不开放任何原写/history/附件。真实 Tomcat、原签名入口、原角色及独立专项过滤、原授权事务、Listing H2、已绑定 Agent Work 与原逐项事件使用同一候选产品类；受控平台签发和意图模型，跨域 JVM 直调且走真实 fastjson2ctor，不是 Dubbo TCP/真实生产。ready 0600、本次目录0700，退出删 ready 和临时私钥；证据含实际业务原表计数 before/after，必须一致。Chromium UI 在此前提上另验。
