"""经办人先从真实 Gateway 保存草稿，再显式提交正式登记；不发起签约审批。"""
from datetime import datetime, timedelta, timezone
import json
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read, setup_house = (base[k] for k in ("call", "login", "wait_read", "setup_house"))
stage = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "actual-single-signing-submit-fixtures.json"
wait_read()
a, b = map(login, ("pilot-agent", "pilot-buyer"))


def save(cases):
    cache.write_text(json.dumps(cases), encoding="utf-8")


if stage == "prepare":
    review = login("pilot-review")
    cases = {}
    entries = (
        ("same", a, 70001, 70006, "隔离合成业主", "同经纪委托买方", 31),
        ("next", b, 70005, 70007, "隔离新店合成业主", "新店同人买方", 33),
        ("legacy", a, 70008, 70009, "合成历史业主", "合成历史买方", 35),
        ("drift", a, 70010, 70011, "合成改价业主", "合成改价买方", 37),
    )
    for key, actor, seller, buyer, seller_name, buyer_name, seq in entries:
        house = setup_house(actor, review, seller, buyer, seller_name, buyer_name, seq)
        path = f"/listings/{house['listing']}/signing/drafts"
        draft = call(path, {"buyerProfileId": buyer, "expectedVersion": house["version"],
                           "requestId": f"single-submit-origin-draft-{key}"}, actor)
        assert draft["draftId"] and int(draft["listingVersion"]) == house["version"]
        cases[key] = {**house, "draft": draft["draftId"], "body": {"requestId": f"single-submit-origin-{key}",
                      "signedConfirmed": True, "signedAt": (datetime.now(timezone.utc)-timedelta(seconds=30)).isoformat(timespec="milliseconds"),
                      "declaredPriceYuan": 100, "evidenceNote": "隔离合成签约事实，不自动审批"}}
    drift = cases["drift"]
    changed = call(f"/listings/{drift['listing']}", {"expectedVersion": drift["version"], "askingPriceYuan": 125}, a, method="PUT")
    assert int(changed["version"]) == drift["version"]+1
    save(cases)
else:
    cases = json.loads(cache.read_text(encoding="utf-8"))
    key = {"legacy": "legacy", "legacy-replay": "legacy", "next": "next", "wrong-version": "drift"}.get(stage, "same")
    item = cases[key]
    actor = b if stage in ("next", "foreign") else a
    path = f"/listings/{item['listing']}/signing/drafts/{item['draft']}/submit"
    body = item["body"]
    if stage in ("foreign", "old-purpose"):
        call(path, body, actor, expected=403, code="PERMISSION_DENIED")
    elif stage == "wrong-version":
        call(path, body, actor, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "changed":
        call(path, {**body, "evidenceNote": "同键不同正文"}, actor, expected=409, code="CONTEXT_CONFLICT")
    else:
        result = call(path, body, actor)
        assert result["draftId"] == item["draft"] and result["signingId"] and result["holdId"]
        assert int(result["registrationRevision"]) == 1 and result["originalStatus"] == "PENDING_REVIEW"
        assert not {"customer", "partyProofDigest", "businessDate", "storeOrg"}.intersection(result)
        if stage in ("same-replay", "legacy-replay", "cold"):
            assert result == item["receipt"]
        else:
            assert stage in ("same", "next", "legacy")
            item["receipt"] = result
        observed = call(f"/listings/{item['listing']}/signing/registrations/{result['signingId']}", token=actor)
        assert observed["status"] == "PENDING_REVIEW" and int(observed["registrationRevision"]) == 1
        save(cases)
print(f"SINGLE_SIGNING_SUBMIT_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)
