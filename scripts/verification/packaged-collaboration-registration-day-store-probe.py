"""真实合成协作：买卖双方各自确认，只有原卖方提交正式登记。"""
from datetime import datetime, timedelta, timezone
import json
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read, synthetic_document = (base[k] for k in ("call", "login", "wait_read", "synthetic_document"))
stage = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "actual-collab-day-fixtures.json"
wait_read()
a, b = map(login, ("pilot-agent", "pilot-buyer"))


def save(data):
    cache.write_text(json.dumps(data), encoding="utf-8")


def prepare(tag, seller, buyer, buyer_id, reviewer, seller_profile, buyer_profile, seller_name, buyer_name, seq):
    listing = call("/listings", {"ownerCustomerId": seller_profile, "requestId": f"dual-day-listing-{tag}",
                   "title": "隔离双经纪挂牌", "address": "合成验收地址", "layout": "2室", "area": 70, "totalPrice": 100}, seller)
    path = f"/listings/{listing['id']}"
    application = call(path+"/listing-applications", {"requestId": f"dual-day-apply-{tag}", "expectedVersion": 0}, seller)
    approved = call(path+f"/listing-applications/{application['applicationId']}/review",
                    {"requestId": f"dual-day-review-{tag}", "expectedSubmittedVersion": 0, "decision": "APPROVE"}, reviewer)
    version = int(approved["resultingVersion"])
    assert approved["listingStatus"] == "ON_SALE" and version == 1
    for current, profile, name, sequence in ((seller, seller_profile, seller_name, seq), (buyer, buyer_profile, buyer_name, seq+1)):
        evidence = call(f"/customers/{profile}/identity-attestation", {"documentName": name,
                        "documentNumber": synthetic_document(sequence), "originalChecked": True}, current)
        assert evidence["status"] == "DOCUMENT_CHECK_RECORDED" and evidence["attestationId"]
        assert call(f"/customers/{profile}/identity-attestation", token=current)["attestationId"] == evidence["attestationId"]
    collab = call(path+"/signing/collaborations", {"buyerUserId": buyer_id, "expectedListingVersion": version,
                   "requestId": f"dual-day-invite-{tag}"}, seller)
    root = path + "/signing/collaborations/" + collab["collaborationId"]
    registration = {"requestId": f"dual-day-registration-{tag}", "expectedCollaborationVersion": 1, "signedConfirmed": True,
                    "signedAt": (datetime.now(timezone.utc)-timedelta(seconds=90)).isoformat(timespec="milliseconds"),
                    "declaredPriceYuan": 100, "evidenceNote": "合成正式登记，不授权审批"}
    buyer_cmd = {"requestId": f"dual-day-buyer-{tag}", "buyerProfileId": buyer_profile, "expectedCollaborationVersion": 1}
    seller_cmd = {"requestId": f"dual-day-seller-{tag}", "expectedCollaborationVersion": 1}
    call(root+"/buyer-confirmation", buyer_cmd, seller, expected=403, code="PERMISSION_DENIED")
    call(root+"/seller-confirmation", seller_cmd, buyer, expected=403, code="PERMISSION_DENIED")
    call(root+"/buyer-confirmation", {**buyer_cmd, "expectedCollaborationVersion": 2}, buyer, expected=409, code="CONTEXT_CONFLICT")
    bc = call(root+"/buyer-confirmation", buyer_cmd, buyer)
    call(root+"/registration", registration, seller, expected=409, code="CONTEXT_CONFLICT")
    sc = call(root+"/seller-confirmation", seller_cmd, seller)
    assert bc["collaborationId"] == sc["collaborationId"] == collab["collaborationId"]
    assert int(bc["collaborationVersion"]) == int(sc["collaborationVersion"]) == 1
    return {"path": root+"/registration", "command": registration, "base": collab["collaborationId"], "listing": str(listing["id"])}


if stage == "prepare":
    r = login("pilot-review")
    save({"same": prepare("same", a, b, 105, r, 70001, 70002, "隔离合成业主", "隔离合成买方", 41),
          "next": prepare("next", b, a, 103, r, 70005, 70006, "隔离新店合成业主", "合成次日买方", 43),
          "legacy": prepare("legacy", a, b, 105, r, 70008, 70007, "合成历史业主", "合成历史买方", 45)})
else:
    data = json.loads(cache.read_text(encoding="utf-8"))
    key = {"legacy": "legacy", "legacy-replay": "legacy", "next": "next"}.get(stage, "same")
    item = data[key]
    actor = b if stage in ("next", "buyer-cannot-file") else a
    path, cmd = item["path"], item["command"]
    if stage in ("buyer-cannot-file", "old-purpose"):
        call(path, cmd, actor, expected=403, code="PERMISSION_DENIED")
    elif stage == "wrong-version":
        call(path, {**cmd, "expectedCollaborationVersion": 2}, actor, expected=409, code="CONTEXT_CONFLICT")
    elif stage == "wrong-facts":
        # 资料摘要必须来自已存双方确认，不接收客户端附加确认/档案摘要。
        call(path, {**cmd, "partyProofDigest": "0"*64}, actor, expected=400)
    elif stage == "changed":
        call(path, {**cmd, "evidenceNote": "同键不同声明"}, actor, expected=409, code="CONTEXT_CONFLICT")
    else:
        result = call(path, cmd, actor)
        assert result["collaborationId"] == item["base"] and result["signingId"] and result["holdId"]
        assert result["originalStatus"] == "PENDING_REVIEW" and int(result["registrationRevision"]) == 1
        assert not {"buyerStore", "sellerStore", "partyProofDigest"}.intersection(result)
        if stage in ("legacy-replay", "same-replay", "cold"):
            assert result == item["receipt"]
        else:
            assert stage in ("same", "next", "legacy")
            item["receipt"] = result
        observed = call(path, token=actor)
        assert observed["signingId"] == result["signingId"] and observed["status"] == "PENDING_REVIEW" and observed["primaryHoldActive"]
        save(data)
print(f"DUAL_SIGNING_REGISTER_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)
