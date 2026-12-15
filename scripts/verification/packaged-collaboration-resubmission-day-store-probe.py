"""真实双经纪同版补正只由原卖方重提，不代审、不办过户。"""
from datetime import datetime, timedelta, timezone
import json
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read = (base[k] for k in ("call", "login", "wait_read"))
stage = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "actual-collab-day-fixtures.json"
wait_read()
a, b, reviewer = map(login, ("pilot-agent", "pilot-buyer", "pilot-sign-review"))
cases = json.loads(cache.read_text(encoding="utf-8"))


def save():
    cache.write_text(json.dumps(cases), encoding="utf-8")


def prepare(key, cycle, previous, seller, buyer):
    item = cases[key]
    receipt = item["receipt"]
    root = f"/listings/{item['listing']}/signing/registrations/{receipt['signingId']}"
    command = {"holdId": receipt["holdId"], "expectedRegistrationRevision": previous,
               "requestId": f"dual-rework-return-{cycle}", "reason": "隔离专项独立退回"}
    if key == "same" and previous == 1:
        call(root+"/return", command, seller, expected=403, code="PERMISSION_DENIED")
    returned = call(root+"/return", command, reviewer)
    assert returned["eventId"] and returned["status"] == "CORRECTION_REQUIRED"
    assert returned["holdId"] == receipt["holdId"] and int(returned["registrationRevision"]) == previous+1
    base_revision = previous+1
    path = root+"/collaboration-corrections"
    propose = {"expectedRegistrationRevision": base_revision, "expectedProposalVersion": 0,
               "signedConfirmed": True, "signedAt": (datetime.now(timezone.utc)-timedelta(seconds=35)).isoformat(timespec="milliseconds"),
               "declaredPriceYuan": 102+previous, "evidenceNote": "合成补正独立材料",
               "reason": "隔离原经办补正新声明", "requestId": f"dual-rework-propose-{cycle}-1"}
    proposal = call(path, propose, seller)
    assert int(proposal["proposalVersion"]) == 1
    confirm = {"expectedRegistrationRevision": base_revision, "expectedProposalVersion": 1,
               "confirmed": True, "requestId": f"dual-rework-buy-{cycle}-v1"}
    proposed_path = path+"/"+proposal["proposalId"]
    first = call(proposed_path+"/confirmation", confirm, buyer)
    assert first["side"] == "BUYER"
    if key == "same" and previous == 1:
        old_path = proposed_path
        proposal = call(path, {**propose, "expectedProposalVersion": 1, "declaredPriceYuan": 105,
                              "requestId": f"dual-rework-propose-{cycle}-2"}, seller)
        proposed_path = path+"/"+proposal["proposalId"]
        assert int(proposal["proposalVersion"]) == 2
        call(old_path+"/resubmit", {"expectedRegistrationRevision": base_revision, "expectedProposalVersion": 1,
                                   "submitConfirmed": True, "requestId": "expired-proposal-submit"},
             seller, expected=409, code="CONTEXT_CONFLICT")
        version = int(proposal["proposalVersion"])
        confirm = {**confirm, "expectedProposalVersion": version, "requestId": f"dual-rework-buy-{cycle}-v2"}
        call(proposed_path+"/resubmit", {"expectedRegistrationRevision": base_revision, "expectedProposalVersion": version,
                                        "submitConfirmed": True, "requestId": "unconfirmed-proposal-submit"},
             seller, expected=409, code="CONTEXT_CONFLICT")
        first = call(proposed_path+"/confirmation", confirm, buyer)
        assert first["side"] == "BUYER"
    version = int(proposal["proposalVersion"])
    out = call(proposed_path+"/confirmation", {**confirm, "expectedProposalVersion": version,
                                               "requestId": f"dual-rework-sell-{cycle}"}, seller)
    assert first["proposalId"] == out["proposalId"] == proposal["proposalId"] and out["side"] == "SELLER"
    cmd = {"expectedRegistrationRevision": base_revision, "expectedProposalVersion": version,
           "submitConfirmed": True, "requestId": f"dual-rework-resubmit-{cycle}"}
    item.setdefault("cycles", {})[cycle] = {"return": returned, "proposal": proposal, "path": proposed_path, "command": cmd}


if stage == "setup":
    prepare("same", "same", 1, a, b)
    prepare("next", "next", 1, b, a)
    prepare("legacy", "legacy", 1, a, b)
    save()
elif stage == "return-again":
    prepare("same", "same-again", 3, a, b)
    save()
elif stage == "inventory-return":
    item = cases["same"]
    receipt = item["cycles"]["same-again"]["receipt"]
    root = f"/listings/{item['listing']}/signing/registrations/{receipt['signingId']}"
    returned = call(root+"/return", {"holdId": receipt["holdId"], "expectedRegistrationRevision": 5,
                    "requestId": "inventory-exact-return", "reason": "隔离只读探针的新材料退回"}, reviewer)
    assert int(returned["registrationRevision"]) == 6 and returned["holdId"] == receipt["holdId"]
    item["inventoryReturn"] = returned["eventId"]
    save()
else:
    key = {"legacy": "legacy", "legacy-replay": "legacy", "next": "next", "cold-next": "next"}.get(stage, "same")
    item = cases[key]
    latest = "same-again" if stage in ("same-again", "cold-latest") else key
    cycle = item["cycles"][latest]
    path, cmd = cycle["path"]+"/resubmit", cycle["command"]
    actor = b if stage in ("buyer", "next", "cold-next") else a
    if stage in ("buyer", "old-purpose"):
        call(path, cmd, actor, expected=403, code="PERMISSION_DENIED")
    elif stage in ("changed", "wrong-version"):
        call(path, {**cmd, "expectedProposalVersion": cmd["expectedProposalVersion"] + 1},
             actor, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "stale-after-repeat":
        call(path, cmd, actor, expected=409, code="CONTEXT_CONFLICT")
    else:
        result = call(path, cmd, actor)
        assert result["status"] == "PENDING_REVIEW" and result["signingId"] == item["receipt"]["signingId"]
        assert result["holdId"] == cycle["return"]["holdId"] and result["eventId"] != cycle["return"]["eventId"]
        assert int(result["registrationRevision"]) == int(cycle["return"]["registrationRevision"])+1
        if stage in ("cold-latest", "cold-next", "same-replay", "legacy-replay"):
            assert result == cycle["receipt"]
        else:
            cycle["receipt"] = result
        save()
print(f"DUAL_SIGNING_RESUBMIT_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)
