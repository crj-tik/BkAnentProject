"""同一套隔离房的真实签约，收件箱只向原经办人显示一条，重启后原安置不变。"""
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import sys
import time
from urllib import error, request
from zoneinfo import ZoneInfo

gateway, password_file, basis_file, phase = sys.argv[1:]
assert [line.split(":")[0].strip() for line in Path("/proc/net/dev").read_text().splitlines()[2:]] == ["lo"]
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
if phase == "create":
    assert call(inbox, token=S) == []
    buyer, listing_reviewer, signing_reviewer = map(login, ("pilot-buyer", "pilot-review", "pilot-sign-review"))
    B, L, R = [row["accessToken"] for row in (buyer, listing_reviewer, signing_reviewer)]
    row = call("/listings", {"ownerCustomerId": 70001, "requestId": "inbox-listing", "title": "隔离通知房源",
        "address": "隔离合成地址", "communityName": "隔离合成小区", "districtCode": "440106",
        "layout": "4室2厅", "area": 200, "totalPrice": 950}, S)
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
else:
    assert phase == "replay"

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
