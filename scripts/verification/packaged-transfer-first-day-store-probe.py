"""隔离 Gateway：真实双档案核验、单经纪正式签约、独立批准与首次材料。"""
from datetime import datetime, timedelta, timezone
import json
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read, setup_house = (base[key] for key in ("call", "login", "wait_read", "setup_house"))
stage = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "actual-transfer-first-fixtures.json"


def when(seconds=0):
    return (datetime.now(timezone.utc) - timedelta(seconds=seconds)).isoformat(timespec="milliseconds")


def prepare_case(actor, listing_reviewer, signing_reviewer, transfer_reviewer, owner, buyer, owner_name, buyer_name, seq):
    item = setup_house(actor, listing_reviewer, owner, buyer, owner_name, buyer_name, seq)
    drafts = f"/listings/{item['listing']}/signing/drafts"
    draft = call(drafts, {"buyerProfileId": buyer, "expectedVersion": item["version"], "requestId": f"draft-{owner}"}, actor)
    signed = call(drafts+f"/{draft['draftId']}/submit", {"requestId": f"signed-{owner}", "signedConfirmed": True,
                     "signedAt": when(60), "declaredPriceYuan": 100, "evidenceNote": "隔离合成签约材料"}, actor)
    assert signed["originalStatus"] == "PENDING_REVIEW"
    reg = f"/listings/{item['listing']}/signing/registrations/{signed['signingId']}"
    current = call(reg, token=signing_reviewer)
    approve = {"requestId": f"approved-{owner}", "holdId": signed["holdId"], "reason": "独立合成签约审核",
               **{"expectedRegistrationRevision": current["registrationRevision"],
                  "expectedFactsRevision": current["factsRevision"], "versionDigest": current["versionDigest"]}}
    call(reg+"/approve", approve, transfer_reviewer, expected=403, code="PERMISSION_DENIED")
    approval = call(reg+"/approve", approve, signing_reviewer)
    assert approval["approvalId"] and approval["holdId"] == signed["holdId"]
    return {"reg": reg, "command": {"requestId": f"transfer-first-{owner}", "expectedEvidenceRevision": 0,
            "approvalId": approval["approvalId"], "holdId": approval["holdId"],
            "expectedRegistrationRevision": approval["registrationRevision"], "reportedTransferredAt": when(),
            "evidenceNote": "隔离合成首次材料"}, "owner": owner}


def load():
    return json.loads(cache.read_text(encoding="utf-8"))


def save(data):
    cache.write_text(json.dumps(data), encoding="utf-8")


wait_read()
A = login("pilot-agent")
if stage == "prepare":
    B, L, S, T = map(login, ("pilot-buyer", "pilot-review", "pilot-sign-review", "pilot-transfer-review"))
    save({
        "same": prepare_case(A, L, S, T, 70001, 70006, "隔离合成业主", "同经纪委托买方", 21),
        "next": prepare_case(B, L, S, T, 70005, 70007, "隔离新店合成业主", "新店同人买方", 23),
        "legacy": prepare_case(A, L, S, T, 70008, 70009, "合成历史业主", "合成历史买方", 25),
    })
    print("TRANSFER_FIRST_GATEWAY_SIX_OWN_DOCUMENT_CHECKS_THREE_INDEPENDENT_APPROVALS_OK", flush=True)
    sys.exit()
cases = load()
key = {"legacy": "legacy", "legacy-replay": "legacy", "next": "next"}.get(stage, "same")
item = cases[key]
actor = login("pilot-buyer") if stage in ("foreign", "next") else A
path = item["reg"] + "/transfer-submissions"
cmd = item["command"]
if stage == "foreign" or stage == "old-purpose":
    call(path, cmd, actor, expected=403, code="PERMISSION_DENIED")
elif stage == "wrong-version":
    call(path, {**cmd, "expectedRegistrationRevision": int(cmd["expectedRegistrationRevision"])+1},
         actor, expected=409, code="CONTEXT_CONFLICT")
elif stage == "changed":
    call(path, {**cmd, "evidenceNote": "不同材料正文"}, actor, expected=409, code="CONTEXT_CONFLICT")
else:
    result = call(path, cmd, actor)
    assert result["submissionId"] and int(result["evidenceRevision"]) == 1 and result["originalStatus"] == "SUBMITTED"
    assert all(result[f] == cmd[f] for f in ("approvalId", "holdId"))
    if stage in ("same-replay", "legacy-replay", "cold"):
        assert result == item["receipt"]
    elif stage in ("same", "next", "legacy"):
        item["receipt"] = result
    else:
        raise AssertionError(stage)
    observed = call(path+"/current", token=actor)
    assert observed["submissionId"] == result["submissionId"] and observed["status"] == "SUBMITTED"
    assert len(observed["contentDigest"]) == 64
    if "contentDigest" in item:
        assert observed["contentDigest"] == item["contentDigest"]
    else:
        item["contentDigest"] = observed["contentDigest"]
    save(cases)
print(f"TRANSFER_FIRST_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)
