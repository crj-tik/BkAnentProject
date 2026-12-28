"""同一套隔离房的真实签约，收件箱只向原经办人显示一条，重启后原安置不变。"""
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import sys
import time
from urllib import error, request
from zoneinfo import ZoneInfo

gateway, password_file, basis_file, phase = sys.argv[1:]
chain = os.environ.get("BK_VIEWING_INBOX_CHAIN_PROBE") == "1"
assert (chain and os.environ.get("BK_LISTING_ORIGIN_LOCAL_TCP") == "1") or [line.split(":")[0].strip() for line in Path("/proc/net/dev").read_text().splitlines()[2:]] == ["lo"]
password = Path(password_file).read_text().strip()
basis = Path(basis_file)
opener = request.build_opener(request.ProxyHandler({}))
OWN, OTHER = "pilot-agent", "pilot-other"


def call(path, body=None, token=None, expected=200):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    command = request.Request(f"http://127.0.0.1:{gateway}{path}",
                              None if body is None else json.dumps(body, ensure_ascii=False).encode(), headers)
    try:
        with opener.open(command, timeout=15) as response:
            status, payload = response.status, json.load(response)
    except error.HTTPError as response:
        status, payload = response.code, json.load(response)
    assert status == expected, (path, status, payload.get("code"))
    if status == 200:
        assert payload.get("success"), (path, payload.get("code"))
        return payload["data"]
    return None


def await_read(path, token=None, match=lambda _: True, seconds=75):
    until = time.monotonic() + seconds
    while True:
        try:
            data = call(path, token=token)
            if match(data):
                return data
        except (OSError, ValueError, AssertionError) as exc:
            if isinstance(exc, AssertionError) and exc.args[0][1] not in (502, 503, 504):
                raise
        assert time.monotonic() < until, f"受控回环读未就绪：{path}"
        time.sleep(.5)


def login(username):
    return call("/auth/login", {"username": username, "password": password})


await_read("/auth/health")
owner, outsider = map(login, (OWN, OTHER))
S, O = owner["accessToken"], outsider["accessToken"]
inbox = "/notifications?channel=STATION"
await_read(inbox, S)
await_read("/customers/70001", S)
summary_path = "/customers/actual-viewing-summary/mine/current-month/v1"
actual_path = "/customers/70003/actual-viewings"
def own_month():
    result = call(summary_path, token=S)
    assert result["businessMonth"] == datetime.now(ZoneInfo("Asia/Shanghai")).strftime("%Y-%m")
    result.pop("calculatedAt")
    assert result["eligibleTrips"] == result["eligibleListings"] == 1
    assert result["anomalyListings"] == result["unclassifiedListings"] == 0
    call(summary_path, token=O, expected=403)
    return result

if phase == "create":
    assert call(inbox, token=S) == []
    buyer, listing_reviewer, signing_reviewer = map(login, ("pilot-buyer", "pilot-review", "pilot-sign-review"))
    B, L, R = [row["accessToken"] for row in (buyer, listing_reviewer, signing_reviewer)]
    row = call("/listings", {"ownerCustomerId": 70001, "requestId": "inbox-listing", "title": "隔离通知房源",
        "address": "隔离合成地址", "communityName": "隔离合成小区", "districtCode": "440106",
        "layout": "4室2厅", "area": 200, "totalPrice": 950, 'projectName':'packaged-appointment-inbox-probe合成项目','projectAddress':'packaged-appointment-inbox-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('inbox-listing')}, S)
    path = "/listings/" + str(row["id"])
    app = call(path + "/listing-applications", {"requestId": "inbox-application", "expectedVersion": 0}, S)
    active = call(path + "/listing-applications/" + app["applicationId"] + "/review",
                  {"requestId": "inbox-activate", "expectedSubmittedVersion": 0, "decision": "APPROVE"}, L)
    version = int(active["resultingVersion"])
    inquiry = call("/customers/70003/inquiries", {"listingId": row["id"], "requestId": "inbox-inquiry",
                   "inquiryChannel": "OTHER", "inquiryContent": "隔离合成咨询"}, S)
    assert inquiry["validationState"] == "CONFIRMED"
    today = datetime.now(ZoneInfo("Asia/Shanghai"))
    planned = (today.replace(hour=9, minute=0, second=0, microsecond=0) + timedelta(days=2)).isoformat(timespec="milliseconds")
    appointment = call(path + "/viewing-appointments", {"inquiryId": inquiry["id"], "expectedListingVersion": version,
                       "plannedAt": planned, "requestId": "inbox-viewing-plan"}, S)
    assert appointment["originalStatus"] == "SCHEDULED" and call(inbox, token=S) == []
    if chain:
        # 当天预约只是计划，批准后登记的真实实看不会消费或改写预约。
        kept_time = today + timedelta(minutes=45)
        assert kept_time.date() == today.date(), "请在北京时间当日结束前45分钟以前运行"
        kept = call(path + "/viewing-appointments", {"inquiryId":inquiry["id"],"expectedListingVersion":version,
                    "plannedAt":kept_time.isoformat(timespec="milliseconds"),"requestId":"same-day-viewing-plan"},S)
        assert kept["originalStatus"] == "SCHEDULED"
        assert call(summary_path,token=S)["eligibleTrips"] == 0
    root = path + "/signing/collaborations"
    invitation = call(root, {"buyerUserId": buyer["userId"], "expectedListingVersion": version,
                             "requestId": "inbox-collaboration"}, S)
    side = root + "/" + invitation["collaborationId"]
    for profile, name, token, seq in [(70001, "隔离合成业主", S, 1), (70002, "隔离合成买方", B, 2)]:
        # 明确不存在的行政区划前缀，只用合成请求且不输出值。
        seed = "99999919900101" + str(seq).zfill(3)
        weights = (7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        document = seed + "10X98765432"[sum(int(n)*w for n, w in zip(seed, weights)) % 11]
        assert call(f"/customers/{profile}/identity-attestation", {"documentName": name, "documentNumber": document,
                    "originalChecked": True}, token)["status"] == "DOCUMENT_CHECK_RECORDED"
    call(side + "/buyer-confirmation", {"buyerProfileId": 70002, "expectedCollaborationVersion": 1, "requestId": "inbox-buyer"}, B)
    call(side + "/seller-confirmation", {"expectedCollaborationVersion": 1, "requestId": "inbox-seller"}, S)
    signed = call(side + "/registration", {"expectedCollaborationVersion": 1, "requestId": "inbox-register",
        "signedConfirmed": True, "signedAt": (datetime.now(timezone.utc)-timedelta(seconds=180)).isoformat(timespec="milliseconds"),
        "declaredPriceYuan": 9500000, "evidenceNote": "隔离签约事实"}, S)
    reg = path + "/signing/registrations/" + signed["signingId"]
    state = call(reg, token=R)
    approval = call(reg + "/approve", {"requestId": "inbox-approve", "holdId": signed["holdId"],
        "expectedRegistrationRevision": state["registrationRevision"], "expectedFactsRevision": state["factsRevision"],
        "versionDigest": state["versionDigest"], "reason": "隔离签约审核"}, R)
    assert approval["approvalId"]
    assert call(path + "/viewing-appointments/" + appointment["appointmentId"], token=S)["status"] == "CANCELLED"
    print("PACKAGED_APPROVAL_ACTUAL_APPOINTMENT_CANCELLED_OK", flush=True)
    if chain:
        assert call(path+"/viewing-appointments/"+kept["appointmentId"],token=S)["status"] == "SCHEDULED"
        event = {"inquiryId":inquiry["id"],"occurredAt":datetime.now(timezone.utc).isoformat(timespec="milliseconds")}
        assert call(actual_path+"/anomaly-precheck",event,S)["reasonStatus"] == "REASON_NOT_REQUIRED"
        event_cmd = {"requestId":"actual-viewing-same-approval-day","items":[event]}
        trip = call(actual_path,event_cmd,S)
        assert call(actual_path,event_cmd,S)==trip
        item, = trip["items"]
        assert item["timeBasis"] == "SIGNING_APPROVAL_DAY" and item["businessCountEligible"] is True
        read_path = f'{actual_path}/{trip["tripId"]}'
        feedback_path = f'{read_path}/items/{row["id"]}/feedback/v1'
        before = call(feedback_path,token=S)
        month_before = own_month()
        feedback = call(feedback_path,{"requestId":"real-viewing-feedback-confirm","expectedVersion":0,
                        "confirmed":True,"concerns":"隔离确认反馈"},S)
        assert feedback["version"] == 1 and feedback["viewingContext"] == before["viewingContext"]
        assert own_month() == month_before
        case = {"kept":path+"/viewing-appointments/"+kept["appointmentId"],
                "cancelled":path+"/viewing-appointments/"+appointment["appointmentId"],"trip":trip,
                "tripRead":read_path,"feedback":feedback,"feedbackRead":feedback_path,
                "approvalId":approval["approvalId"],"month":month_before}
        basis.with_name("same-viewing.json").write_text(json.dumps(case))
        print("VIEWING_ONE_APPROVAL_NATIVE_WARM_STATION_CUSTOMER_MONTH_OK",flush=True)
else:
    assert phase == "replay"
    if chain:
        case = json.loads(basis.with_name("same-viewing.json").read_text())
        assert call(case["kept"],token=S)["status"] == "SCHEDULED"
        assert call(case["cancelled"],token=S)["status"] == "CANCELLED"
        assert call(case["tripRead"],token=S) == case["trip"]
        current_feedback = call(case["feedbackRead"],token=S)
        assert current_feedback.pop("editability", None) is not None
        assert current_feedback == {k:v for k,v in case["feedback"].items() if k!="editability"}
        assert own_month() == case["month"]
        print("VIEWING_ONE_APPROVAL_NATIVE_COLD_STATION_CUSTOMER_MONTH_OK",flush=True)

receipt, = await_read(inbox, S, lambda rows: len(rows) == 1, seconds=25)
assert receipt["sceneCode"] == "LISTING_APPOINTMENT_CANCELLED_BY_SIGNING"
assert receipt["title"] == "带看预约因签约审核通过已取消"
assert receipt["channel"] == "STATION" and receipt["readStatus"] == "UNREAD"
assert call(inbox, token=O) == []
call(inbox + "&userId=" + str(owner["userId"]), token=O, expected=403)
evidence = {"notificationId": str(receipt["id"]), "ownerUsername": OWN, "otherUsername": OTHER}
if phase == "create":
    basis.write_text(json.dumps(evidence))
else:
    assert json.loads(basis.read_text()) == evidence
print("PACKAGED_APPOINTMENT_INBOX_AUTHORIZED_OWNER_ONLY_" + phase.upper() + "_OK", flush=True)
