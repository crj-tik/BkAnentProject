"""显式选择新版在售房后调用既有咨询、预约入口；旧版本不能写新预约。"""
from datetime import datetime, timedelta, timezone
import json


def select_and_book(request, owner, original, outside, stale, current, result_file):
    listing_ref = current["listingRef"]
    listing = int(listing_ref["sourceId"])
    assert listing_ref != original and stale["listingRef"] == listing_ref
    old_version = int(stale["expectedRevision"].removeprefix("listing-v"))
    version = int(current["expectedRevision"].removeprefix("listing-v"))
    assert old_version + 1 == version
    inquiries = "/customers/70003/inquiries"
    # 查完候选仍没有咨询，必须由经纪人明确选定后才能创建。
    assert request("GET", inquiries, token=owner) == []
    detail = request("GET", f"/listings/buyer/{listing}", token=owner)
    assert detail["id"] == listing and detail["status"] == "ON_SALE"
    inquiry_command = {"listingId": listing, "requestId": "selected-case-alternative-inquiry",
                       "inquiryChannel": "OTHER", "inquiryContent": "隔离案例选中新房后明确咨询"}
    inquiry = request("POST", inquiries, inquiry_command, owner)
    assert inquiry["listingId"] == listing and inquiry["validationState"] == "CONFIRMED"
    assert str(inquiry["checkedListingVersion"]) == str(version)
    replay = request("POST", inquiries, inquiry_command, owner)
    assert replay["id"] == inquiry["id"] and replay["listingId"] == listing

    temporary = request("POST", "/customers/temporary-buyers", {"requestId": "selected-case-temporary-verify",
        "name": "隔离选房临时买方", "telephone": "+12025550104", "contactChecked": True}, owner)
    planned = (datetime.now(timezone.utc) + timedelta(hours=1)).isoformat(timespec="milliseconds")
    accepted = []
    for suffix, source in (("viewing-appointments", {"inquiryId": inquiry["id"]}),
                           ("temporary-viewing-appointments", {"temporaryBuyerRef": temporary["buyerRef"]})):
        path = f"/listings/{listing}/{suffix}"
        command = {**source, "plannedAt": planned, "expectedListingVersion": version,
                   "requestId": "selected-current-" + suffix}
        old = {**command, "expectedListingVersion": old_version, "requestId": "selected-stale-" + suffix}
        assert request("POST", path, old, owner, 409) == "CONTEXT_CONFLICT"
        # 原成交房不能回流；正式咨询也不能借给另一套仍在售的房。
        original_id = original["sourceId"]
        formal = "inquiryId" in source
        request("POST", f"/listings/{original_id}/{suffix}", {**command, "requestId": "fallback-" + suffix},
                owner, 403 if formal else 409)
        if formal:
            request("POST", f"/listings/{outside}/{suffix}", {**command, "expectedListingVersion": 1,
                    "requestId": "wrong-listing-" + suffix}, owner, 403)
        receipt = request("POST", path, command, owner)
        assert receipt["listingId"] == listing and receipt["originalStatus"] == "SCHEDULED"
        assert request("POST", path, command, owner) == receipt
        accepted.append(dict(receipt, requestId=command["requestId"]))

    saved, = request("GET", inquiries, token=owner)
    assert saved["id"] == inquiry["id"] and saved["listingId"] == listing and saved["validationState"] == "CONFIRMED"
    result_file.write_text(json.dumps({"scenario": "SELECTED_CASE_ALTERNATIVE", "originalListing": int(original["sourceId"]),
        "listing": listing, "version": version, "inquiry": inquiry["id"], "temporaryBuyerRef": temporary["buyerRef"],
        "accepted": accepted}))
    print("PACKAGED_CASE_SELECTION_CURRENT_APPOINTMENTS_OK", listing, version, flush=True)
