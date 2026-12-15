"""真实签约专项退回与原经办显式重提；只验新修订，不审批、不办过户。"""
from datetime import datetime, timedelta, timezone
import json
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read = (base[k] for k in ("call", "login", "wait_read"))
stage = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "actual-single-signing-submit-fixtures.json"
wait_read()
a, b, reviewer = map(login, ("pilot-agent", "pilot-buyer", "pilot-sign-review"))
cases = json.loads(cache.read_text(encoding="utf-8"))


def save():
    cache.write_text(json.dumps(cases), encoding="utf-8")


def prepare_return(item, expected, suffix, owner):
    receipt = item["receipt"]
    root = f"/listings/{item['listing']}/signing/registrations/{receipt['signingId']}"
    item["path"] = root + "/resubmit"
    request = {"holdId": receipt["holdId"], "expectedRegistrationRevision": expected,
               "requestId": f"real-return-{suffix}", "reason": "隔离专项审核明确退回"}
    if expected == 1 and suffix == "same":
        call(root+"/return", request, owner, expected=403, code="PERMISSION_DENIED")
    returned = call(root+"/return", request, reviewer)
    assert returned["status"] == "CORRECTION_REQUIRED" and returned["holdId"] == receipt["holdId"]
    assert returned["eventId"] and int(returned["registrationRevision"]) == expected + 1
    cmd = {"holdId": receipt["holdId"], "expectedRegistrationRevision": expected + 1,
           "reason": "原经办明确重提", "declaration": {"requestId": f"real-single-resubmit-{suffix}", "signedConfirmed": True,
             "signedAt": (datetime.now(timezone.utc)-timedelta(seconds=30)).isoformat(timespec="milliseconds"),
             "declaredPriceYuan": 103 if expected == 1 else 106, "evidenceNote": "隔离重提原声明"}}
    item.setdefault("cycles", {})[suffix] = {"return": returned, "command": cmd}


if stage == "setup":
    for key, actor in (("same", a), ("next", b), ("legacy", a)):
        prepare_return(cases[key], 1, key, actor)
    save()
elif stage == "return-again":
    prepare_return(cases["same"], 3, "same-again", a)
    save()
else:
    key = {"legacy": "legacy", "legacy-replay": "legacy", "next": "next"}.get(stage, "same")
    item = cases[key]
    key_for_cycle = "same-again" if stage in ("same-again", "cold-latest") else key
    cycle = item["cycles"][key_for_cycle]
    cmd, path = cycle["command"], item["path"]
    actor = b if stage in ("foreign", "next") else a
    if stage in ("foreign", "old-purpose"):
        call(path, cmd, actor, expected=403, code="PERMISSION_DENIED")
    elif stage == "wrong-revision":
        call(path, {**cmd, "expectedRegistrationRevision": 3}, actor, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "no-return":
        call(path, {**cmd, "expectedRegistrationRevision": 3,
             "declaration": {**cmd["declaration"], "requestId": "not-returned-new-request"}},
             actor, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "changed":
        call(path, {**cmd, "reason": "原请求号但不同理由"}, actor, expected=409, code="CONTEXT_CONFLICT")
    else:
        receipt = call(path, cmd, actor)
        assert receipt["status"] == "PENDING_REVIEW" and receipt["signingId"] == item["receipt"]["signingId"]
        assert receipt["holdId"] == cycle["return"]["holdId"] and receipt["eventId"] != cycle["return"]["eventId"]
        assert int(receipt["registrationRevision"]) == int(cycle["return"]["registrationRevision"])+1
        if stage in ("cold", "cold-latest", "same-replay", "legacy-replay"):
            assert receipt == cycle["receipt"]
        else:
            assert stage in ("same", "same-again", "next", "legacy")
            cycle["receipt"] = receipt
        observed = call(path.removesuffix("/resubmit"), token=actor)
        expected = 5 if stage in ("cold", "cold-latest", "same-again") else int(receipt["registrationRevision"])
        assert observed["status"] == "PENDING_REVIEW" and int(observed["registrationRevision"]) == expected
        assert observed["originalHoldId"] == receipt["holdId"] and observed["primaryHoldActive"]
        save()
print(f"SINGLE_SIGNING_RESUBMIT_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)
