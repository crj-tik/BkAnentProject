"""实际 Supervisor→Marketing→Listing：从成交稿找其它当前在售房，不写咨询预约。"""


def verify(request, owner, reviewer, foreign, other_broker, converted, registration, selection_result=None):
    path = "/agent/supervisor/marketing-trade-drafts/" + converted["draftId"] + "/case-alternatives"
    command = {"sessionId": "sale-save-isolated-session", "revision": converted["revision"],
               "contentDigest": converted["contentDigest"]}

    def alternatives(key):
        return request("POST", path, {**command, "requestId": key}, owner)["items"]

    assert alternatives("same-district-empty") == []
    request("POST", path, {**command, "requestId": "client-district-not-allowed", "districtCode": "440105"}, owner, 400)
    request("POST", path, {**command, "requestId": "old-case-digest", "contentDigest": "e" * 64}, owner, 409)
    request("POST", path, {**command, "requestId": "foreign-case"}, foreign, 404)

    def listed(key, district, actor=owner, owner_customer=70001, approve=True):
        data = {**registration, "requestId": f"alternative-create-{key}", "districtCode": district,
                "ownerCustomerId": owner_customer, "title": f"隔离候选{key}", "address": f"合成候选{key}，非真实地址", "roomNo":f"alternative-{key}"}
        fresh = request("POST", "/listings", data, actor)
        assert fresh["status"] == "PENDING_REVIEW"
        listing = str(fresh["id"])
        assert listing != converted["listingRef"]["sourceId"]
        app = f"/listings/{listing}/listing-applications"
        submitted = request("POST", app, {"requestId": f"alternative-submit-{key}", "expectedVersion": 0}, actor)
        if not approve:
            return listing
        accepted = request("POST", app + "/" + submitted["applicationId"] + "/review",
                           {"requestId": f"alternative-approve-{key}", "expectedSubmittedVersion": 0,
                            "decision": "APPROVE"}, reviewer)
        assert accepted["listingStatus"] == "ON_SALE" and str(accepted["resultingVersion"]) == "1"
        return listing

    other = listed("outside", "440105")
    not_owned = listed("other-owner", registration["districtCode"], other_broker, 70004)
    pending = listed("pending", registration["districtCode"], approve=False)
    assert alternatives("three-ineligible-are-not-fallbacks") == []
    match = listed("inside", registration["districtCode"])
    expected = {"listingRef": {"sourceSystem": "legacy-local", "sourceId": match}, "expectedRevision": "listing-v1"}
    stale, = alternatives("same-district-new-target")
    assert stale == expected
    request("PUT", "/listings/" + match, {"expectedVersion": 1, "askingPriceYuan": 9400000.32}, owner)
    current, = alternatives("same-district-current-version")
    assert current == {**expected, "expectedRevision": "listing-v2"}
    print("PACKAGED_CASE_ALTERNATIVES_CURRENT_SCOPE_OK", match, other, not_owned, pending, flush=True)
    if selection_result is not None:
        from packaged_case_selection_probe import select_and_book
        select_and_book(request, owner, converted["listingRef"], other, stale, current, selection_result)
