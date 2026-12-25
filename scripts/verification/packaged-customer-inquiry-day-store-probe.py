"""只通过本轮回环 Gateway 登记真实合成咨询并核对原回执。"""
import json
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read = (base[k] for k in ("call", "login", "wait_read"))
stage = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "inquiry-day-fixture.json"
wait_read()

if stage in {"open", "move"}:
    admin = login("pilot-admin")
    path = "/auth/authorization/organizations/881/members"
    if stage == "open":
        call(path, {"userId": 103}, admin)
    else:
        call(path + "/103/organization", {"targetOrgId": 882}, admin, method="PUT")
else:
    a, b = map(login, ("pilot-agent", "pilot-buyer"))
    if stage == "prepare":
        reviewer = login("pilot-review")
        items = {}
        for key, actor, seller in (("after", a, 70001), ("next", b, 70005)):
            row = call("/listings", {"ownerCustomerId": seller, "requestId": "inquiry-house-" + key,
                       "title": "隔离咨询房源", "address": "隔离咨询地址", "communityName": "合成小区",
                       "districtCode": "440106", "layout": "2室", "area": 70, "totalPrice": 100, 'projectName':'packaged-customer-inquiry-day-store-probe合成项目','projectAddress':'packaged-customer-inquiry-day-store-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('inquiry-house-' + key)}, actor)
            path = f"/listings/{row['id']}/listing-applications"
            app = call(path, {"requestId": "inquiry-application-" + key, "expectedVersion": 0}, actor)
            decision = call(f"{path}/{app['applicationId']}/review",
                            {"requestId": "inquiry-review-" + key, "expectedSubmittedVersion": 0,
                             "decision": "APPROVE"}, reviewer)
            items[key] = {"listing": row["id"], "version": int(decision["resultingVersion"])}
        items["legacy"] = dict(items["after"])
    else:
        items = json.loads(cache.read_text(encoding="utf-8"))

        def args(key):
            return ("/customers/70007/inquiries" if key == "next" else "/customers/70003/inquiries",
                    {"listingId": items[key]["listing"], "requestId": "inquiry-day-" + key,
                     "inquiryChannel": "OTHER", "inquiryContent": "合成房源咨询"},
                    b if key == "next" else a)

        def same_receipt(key, compare):
            path, body, token = args(key)
            observed = call(path, body, token)
            assert observed["validationState"] == "CONFIRMED"
            assert str(observed["listingId"]) == str(items[key]["listing"])
            assert int(observed["checkedListingVersion"]) == items[key]["version"]
            # checkedAt 是重新查询的状态字段，MySQL 精度为秒；原件身份和核验房源版必须稳定。
            fields = ("id", "customerId", "listingId", "brokerId", "inquiryChannel", "inquiryContent",
                      "status", "validationState", "checkedListingVersion")
            immutable = {field: observed[field] for field in fields}
            if compare:
                assert immutable == items[key]["receipt"], (key, [f for f in fields if immutable[f] != items[key]["receipt"][f]])
            else:
                items[key]["receipt"] = immutable
            return path, observed, token

        if stage in {"legacy", "after", "next"}:
            same_receipt(stage, False)
        elif stage == "replay":
            for key in ("legacy", "after", "next"):
                same_receipt(key, True)
        elif stage == "cold":
            for key in ("legacy", "after", "next"):
                path, original, token = same_receipt(key, True)
                history = call(path, token=token)
                entries = history if isinstance(history, list) else history.get("items", history.get("records", []))
                assert any(str(row.get("id")) == str(original["id"]) and row.get("status") == "OPEN"
                           for row in entries)
        elif stage == "mismatch":
            path, body, _ = args("after")
            call(path, {**body, "requestId": "inquiry-denied-other"}, b, expected=403)
            call(path, {**body, "inquiryContent": "不同正文"}, a, expected=409, code="CONTEXT_CONFLICT")
            legacy_path, legacy_body, _ = args("legacy")
            call(legacy_path, {**legacy_body, "inquiryContent": "不同旧正文"}, a, expected=409, code="CONTEXT_CONFLICT")
        else:
            raise AssertionError(stage)
    cache.write_text(json.dumps(items), encoding="utf-8")
print("CUSTOMER_INQUIRY_GATEWAY_" + stage.upper() + "_OK", flush=True)
