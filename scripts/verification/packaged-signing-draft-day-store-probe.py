"""单经纪用自己的买卖档案各走原核验，再显式保存签约草稿。"""
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request

port, stage, secret = int(sys.argv[1]), sys.argv[2], pathlib.Path(sys.argv[3])
cache = secret.parent / "actual-signing-draft-fixtures.json"
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def call(path, body=None, token=None, method=None, expected=200, code=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    command = urllib.request.Request(f"http://127.0.0.1:{port}{path}",
                                     None if body is None else json.dumps(body, ensure_ascii=False).encode(),
                                     headers, method=method)
    try:
        with opener.open(command, timeout=18) as response:
            status, reply = response.status, json.load(response)
    except urllib.error.HTTPError as failure:
        try:
            status, reply = failure.code, json.load(failure)
        except (ValueError, UnicodeError):
            status, reply = failure.code, {}
    assert status == expected, (stage, path, status, reply.get("code"))
    if code:
        assert reply.get("code") == code, (stage, path, reply.get("code"))
    if expected == 200 and "success" in reply:
        assert reply["success"] is True, (stage, path, reply.get("code"))
        return reply["data"]
    return reply


def login(user):
    return call("/auth/login", {"username": user, "password": secret.read_text().strip()})["accessToken"]


def wait_read():
    end = time.monotonic() + 90
    while True:
        try:
            call("/auth/health")
            break
        except (OSError, ValueError, AssertionError):
            assert time.monotonic() < end
            time.sleep(.3)
    token = login("pilot-agent")
    while True:
        try:
            call("/listings", token=token)
            break
        except (OSError, ValueError, AssertionError):
            assert time.monotonic() < end
            time.sleep(.3)


def synthetic_document(seq):
    # 不存在的区划前缀；不输出档案号码、令牌或原始凭据。
    bare = "999999" + "19900101" + f"{seq:03d}"
    weights = (7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
    return bare + "10X98765432"[sum(int(n)*w for n,w in zip(bare,weights)) % 11]


def setup_house(actor, reviewer, owner, buyer, seller_name, buyer_name, sequence):
    conf = {"ownerCustomerId": owner, "requestId": f"single-source-listing-{owner}",
            "title": "合成单经纪房源", "address": "独立验收地址", "layout": "2室", "area": 70, "totalPrice": 100,
            "districtCode":"440106","projectName":"单经纪归属合成项目","projectAddress":"单经纪归属合成项目地址","buildingNo":"1栋","unitNo":"无单元","roomNo":str(owner)}
    listing = call("/listings", conf, actor)
    assert listing["status"] == "PENDING_REVIEW" and str(listing["version"]) == "0"
    path = f"/listings/{listing['id']}"
    application = call(path+"/listing-applications", {"requestId": f"single-source-app-{owner}", "expectedVersion": 0}, actor)
    decision = call(path+f"/listing-applications/{application['applicationId']}/review",
                    {"requestId": f"single-source-review-{owner}", "expectedSubmittedVersion": 0, "decision": "APPROVE"}, reviewer)
    assert decision["listingStatus"] == "ON_SALE" and str(decision["resultingVersion"]) == "1"
    for index, (profile, name) in enumerate(((owner, seller_name), (buyer, buyer_name))):
        path2 = f"/customers/{profile}/identity-attestation"
        receipt = call(path2, {"documentName": name, "documentNumber": synthetic_document(sequence+index),
                               "originalChecked": True}, actor)
        assert receipt["status"] == "DOCUMENT_CHECK_RECORDED" and receipt["attestationId"]
        observed = call(path2, token=actor)
        assert observed["attestationId"] == receipt["attestationId"]
    return {"listing": str(listing["id"]), "buyer": buyer, "version": 1}


def main():
    wait_read()
    if stage == "prepare":
        reviewer = login("pilot-review")
        cases = {
            "main": setup_house(login("pilot-agent"), reviewer, 70001, 70006, "隔离合成业主", "同经纪委托买方", 21),
            "other": setup_house(login("pilot-buyer"), reviewer, 70005, 70007, "隔离新店合成业主", "新店同人买方", 23),
            "drafts": {},
        }
        cache.write_text(json.dumps(cases), encoding="utf-8")
        print("SIGNING_DRAFT_DAY_GATEWAY_CUSTOMER_FOUR_OWN_CASES_VERIFIED_OK", flush=True)
        return
    cases = json.loads(cache.read_text(encoding="utf-8"))
    item = cases["other" if stage == "next" else "main"]
    actor = login("pilot-buyer" if stage in ("next", "foreign") else "pilot-agent")
    key = {"legacy-replay": "legacy", "same-replay": "after", "changed": "after", "cold": "after"}.get(stage, stage)
    data = {"buyerProfileId": item["buyer"], "expectedVersion": item["version"], "requestId": f"fixture-single-draft-{key}"}
    if stage == "wrong-version":
        data["expectedVersion"] += 1
    if stage in ("changed", "foreign-customer"):
        data["buyerProfileId"] = cases["other"]["buyer"]
    negative = {"changed": (409,"CONTEXT_CONFLICT"), "wrong-version": (409,"CONTEXT_CONFLICT"),
                "foreign": (403,"PERMISSION_DENIED"), "foreign-customer": (403,"PERMISSION_DENIED"),
                "old-purpose": (403,"PERMISSION_DENIED")}
    path = f"/listings/{item['listing']}/signing/drafts"
    if stage in negative:
        status, code = negative[stage]
        call(path, data, actor, expected=status, code=code)
    else:
        result = call(path, data, actor)
        assert result["draftId"] and str(result["listingVersion"]) == str(item["version"])
        assert not {"storeOrgId", "businessDate", "signingId", "holdId"}.intersection(result)
        if stage in ("legacy-replay","same-replay","cold"):
            assert cases["drafts"][key] == result["draftId"]
        else:
            cases["drafts"][key] = result["draftId"]
            cache.write_text(json.dumps(cases), encoding="utf-8")
    print(f"SIGNING_DRAFT_DAY_GATEWAY_{stage.upper().replace('-', '_')}_OK", flush=True)


if __name__ == "__main__":
    main()
