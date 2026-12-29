#!/usr/bin/env python3
"""核对当前真实HTTP采集的合成JSON与现行LR-452 Schema；结构校验不是授权/实际业务验证。"""
import copy
import json
import sys
from pathlib import Path
from jsonschema import Draft202012Validator, FormatChecker
from referencing import Registry, Resource

root = Path(__file__).resolve().parents[4]
schema = json.loads((root / "openspec/changes/archive/2026-12-29-align-sales-followup-and-business-review/contracts/commission-facts.schema.json").read_text())
Draft202012Validator.check_schema(schema)
registry = Registry().with_resource(schema["$id"], Resource.from_contents(schema))
checker = FormatChecker()
def validator(name):
    target = {"$ref": schema["$id"] + "#/$defs/" + name}
    return Draft202012Validator(target, registry=registry, format_checker=checker)

data = json.loads(Path(sys.argv[1]).read_text())
wire = Draft202012Validator(schema, registry=registry, format_checker=checker)
for sample in data:
    validator(sample["definition"]).validate(sample["data"])
    if sample["output"]:
        wire.validate(sample["data"])

def sample(name):
    return copy.deepcopy(next(item["data"] for item in data if item["definition"] == name))
def denied(name, value):
    assert not validator(name).is_valid(value), f"旧/矛盾结构误通过：{name}"
    return 1
n = 0
old = sample("CommissionConfirmationInput")
old["commissionId"] = sample("ConfirmedCommission")["commissionId"]
old.pop("requestId")
n += denied("CommissionConfirmationInput", old)
extra = sample("CommissionConfirmationInput")
extra["amountYuan"] = "0.00"
n += denied("CommissionConfirmationInput", extra)
extra = sample("CommissionConfirmationInput")
extra["confirmDecision"] = False
n += denied("CommissionConfirmationInput", extra)
wrong = sample("CommissionConfirmationReceipt")
wrong["status"] = "PENDING_BROKER_CONFIRMATION"
n += denied("CommissionConfirmationReceipt", wrong)
wrong = sample("ConfirmedCommission")
wrong["confirmedByUserId"] = "1"
n += denied("ConfirmedCommission", wrong)
wrong = sample("PerformanceReportSnapshot")
wrong["ruleVersion"] = "2"
n += denied("PerformanceReportSnapshot", wrong)
wrong = sample("PerformanceReportSnapshot")
wrong["period"] = wrong.pop("month")
n += denied("PerformanceReportSnapshot", wrong)
# 独立字段练习不是业务结果：实际旧规则1DTO的历史拆分null与未知侧结构。
historical = sample("PerformanceReportSnapshot")
historical["ruleVersion"] = 1
for m in [historical["metrics"], historical["currentStoreMetrics"], historical["otherStoreMetrics"]]:
    if m is not None:
        for key in ["grossConfirmedCommissionYuan", "confirmedRefundYuan", "netConfirmedCommissionYuan"]:
            m[key] = None
validator("PerformanceReportSnapshot").validate(historical)
unknown = sample("GeneratedCommission")
unknown["kind"], unknown["status"], unknown["feeSide"] = "COMMISSION_SOURCE_UNKNOWN", "SOURCE_UNKNOWN", None
for key in ["commissionId","version","termsVersion","policyId","policyVersion","amountYuan","currency","unit","rateBps","baseDealAmountYuan","attributedStoreId","generatedAt","commissionDataHash","currentHandlerUserId","currentHandlerBrokerId"]:
    unknown[key] = None
for key in ["canConfirm","canIssue","canReviewIssue"]:
    unknown[key] = False
unknown["actions"] = []
validator("UnknownCommission").validate(unknown)
unknown["amountYuan"]="0.00"
n += denied("UnknownCommission", unknown)
issue = sample("CommissionConfirmationReceipt")
issue.update({"kind":"COMMISSION_ISSUE_RECORDED","status":"PENDING_ISSUE_REVIEW","reason":"isolated review"})
validator("CommissionIssueReceipt").validate(issue)
issue.update({"kind":"COMMISSION_ISSUE_REVIEWED","status":"PENDING_BROKER_CONFIRMATION"})
validator("CommissionIssueReceipt").validate(issue)
issue["status"] = "CONFIRMED"
n += denied("CommissionIssueReceipt", issue)
print(f"SALES43_LR452_SCHEMA_ACTUAL_{len(data)}_NEGATIVE_{n}_HISTORY_AND_ISSUE_4_OK")
