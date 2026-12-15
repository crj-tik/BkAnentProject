"""隔离 Gateway：先由独立过户审核员明确退回，再由材料原经办按同退回补正。"""
from datetime import datetime, timezone
import json
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read = (base[name] for name in ("call", "login", "wait_read"))
stage = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "actual-transfer-first-fixtures.json"
wait_read()
a, b, t = map(login, ("pilot-agent", "pilot-buyer", "pilot-transfer-review"))
cases = json.loads(cache.read_text(encoding="utf-8"))


def save():
    cache.write_text(json.dumps(cases), encoding="utf-8")


def setup(item, owner, legacy):
    path = item["reg"] + "/transfer-submissions"
    first = call(path, item["command"], owner)
    assert int(first["evidenceRevision"]) == 1 and first["originalStatus"] == "SUBMITTED"
    if legacy:
        first = call(path, {**item["command"], "requestId": "legacy-voluntary-supplement",
                           "expectedEvidenceRevision": 1, "revisionReason": "主动追加合成资料",
                           "evidenceNote": "主动补件而非退回补正"}, owner)
        assert int(first["evidenceRevision"]) == 2
    current = call(item["reg"]+"/transfer-review/current", token=t)
    assert current["submissionId"] == first["submissionId"] and current["status"] == "SUBMITTED"
    keys = ("approvalId", "holdId", "registrationRevision", "submissionId", "evidenceRevision", "contentDigest")
    receipt = call(item["reg"]+"/transfer-review/return", {**{key: current[key] for key in keys},
                   "requestId": f"return-correction-{item['owner']}", "reason": "隔离场景由独立过户审核退回"}, t)
    assert receipt["returnId"] and receipt["submissionId"] == first["submissionId"]
    returned = call(path+"/current", token=owner)
    assert returned["status"] == "RETURNED" and returned["returnDetails"]["returnId"] == receipt["returnId"]
    assert returned["submissionId"] == first["submissionId"]
    item["prior"] = {**{key: current[key] for key in keys}, "returnId": receipt["returnId"]}
    item["correction"] = {**item["command"], "requestId": f"formal-correction-{item['owner']}",
                          "expectedEvidenceRevision": int(current["evidenceRevision"]),
                          "expectedReturnId": receipt["returnId"], "revisionReason": "按精确退回显式补正",
                          "evidenceNote": "隔离正式补正材料",
                          "reportedTransferredAt": datetime.now(timezone.utc).isoformat(timespec="milliseconds")}


if stage == "setup":
    for key, owner in (("same", a), ("next", b), ("legacy", a)):
        setup(cases[key], owner, key == "legacy")
    save()
elif stage == "return-again":
    # 只追加独立的材料退回，不确认过户。
    item = cases["same"]
    current = call(item["reg"]+"/transfer-review/current", token=t)
    assert current["submissionId"] == item["correctionReceipt"]["submissionId"]
    parts = ("approvalId", "holdId", "registrationRevision", "submissionId", "evidenceRevision", "contentDigest")
    returned = call(item["reg"]+"/transfer-review/return", {**{key: current[key] for key in parts},
                    "requestId": "inventory-cold-independent-return", "reason": "仅验补正材料原证据"}, t)
    assert returned["submissionId"] == current["submissionId"] and returned["returnId"] != item["prior"]["returnId"]
else:
    key = {"legacy": "legacy", "legacy-replay": "legacy", "next": "next"}.get(stage, "same")
    item = cases[key]
    owner = b if stage in ("next", "foreign") else a
    materials_path = item["reg"]+"/transfer-submissions"
    path = materials_path+"/correct-returned"
    cmd = item["correction"]
    if stage in ("foreign", "old-purpose"):
        call(path, cmd, owner, expected=403, code="PERMISSION_DENIED")
    elif stage == "wrong-return":
        call(path, {**cmd, "expectedReturnId": cases["next"]["prior"]["returnId"]},
             owner, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "wrong-version":
        call(path, {**cmd, "expectedEvidenceRevision": int(cmd["expectedEvidenceRevision"])+1},
             owner, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "changed":
        call(path, {**cmd, "evidenceNote": "不同补正正文"}, owner, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "wrong-route":
        call(materials_path, cmd, owner, expected=400, code="INVALID_ARGUMENT")
    else:
        result = call(path, cmd, owner)
        assert result["submissionId"] != item["prior"]["submissionId"]
        assert result["originalStatus"] == "SUBMITTED" and int(result["evidenceRevision"]) == int(cmd["expectedEvidenceRevision"])+1
        assert all(result[field] == cmd[field] for field in ("approvalId", "holdId"))
        if stage in ("same-replay", "legacy-replay", "cold"):
            assert result == item["correctionReceipt"]
        else:
            assert stage in ("same", "next", "legacy")
            item["correctionReceipt"] = result
        current = call(materials_path+"/current", token=owner)
        assert current["status"] == "SUBMITTED" and current["submissionId"] == result["submissionId"]
        assert current["contentDigest"] != item["prior"]["contentDigest"] and not current["canCorrectReturnedMaterial"]
        if "correctionDigest" in item:
            assert current["contentDigest"] == item["correctionDigest"]
        else:
            item["correctionDigest"] = current["contentDigest"]
        save()

print(f"TRANSFER_CORRECTION_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)
