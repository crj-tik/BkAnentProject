from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo
from pathlib import Path
import json, os, re, subprocess, sys, time, uuid
from urllib import request, error

gw, listing_api, passfile, phase = sys.argv[1:]
assert os.environ.get("BK_LISTING_ORIGIN_LOCAL_TCP") == "1" or [x.split(":")[0].strip() for x in Path("/proc/net/dev").read_text().splitlines()[2:]] == ["lo"]
pw = Path(passfile).read_text().strip()
opener = request.build_opener(request.ProxyHandler({}))

def call(port, path, body=None, token=None, method=None):
    headers = {"Content-Type": "application/json"}
    if token: headers["Authorization"] = "Bearer " + token
    req = request.Request(f"http://127.0.0.1:{port}" + path, None if body is None else json.dumps(body).encode(), headers, method=method)
    try:
        with opener.open(req, timeout=18) as r: return r.status, json.load(r)
    except error.HTTPError as e: return e.code, json.load(e)

def ok(response):
    status, body = response
    assert status == 200 and body["success"], (status, body.get("code"), body.get("message"))
    return body["data"]

def get(path, token):
    return ok(call(gw, path, token=token))

def post(path, body, token=None):
    return ok(call(gw, path, body, token))

def mysql(statement):
    env = os.environ
    return subprocess.run([env["BK_RELIST_MYSQL"], "--no-defaults", "--protocol=TCP", "--host=127.0.0.1",
        "--port=" + env["BK_RELIST_MYSQL_PORT"], "-uroot", "-NB", "bk_listing", "-e", statement],
        env={**env, "MYSQL_PWD": env["BK_RELIST_MYSQL_PW"]}, check=True, text=True, capture_output=True).stdout.strip()

deadline = time.monotonic()+180
for port, path in [(gw,"/auth/health"),(listing_api,"/listings/health")]:
    while True:
        try:
            if call(port,path)[0] == 200: break
        except (OSError, ValueError): pass
        assert time.monotonic()<deadline, path
        time.sleep(0.5)

owner = post("/auth/login", {"username":"pilot-agent","password":pw})["accessToken"]
reviewer = post("/auth/login", {"username":"pilot-review","password":pw})["accessToken"]
foreign = post("/auth/login", {"username":"pilot-other","password":pw})["accessToken"]
deadline = time.monotonic()+45
while True:
    r = call(gw,"/listings",token=owner)
    if r[0] == 200: break
    assert r[0] == 503 and r[1].get("code") == "AUTHORIZATION_UNAVAILABLE" and time.monotonic()<deadline
    time.sleep(0.5)

def listing(key):
    row = post("/listings", {"ownerCustomerId":70001,"requestId":key+"-register","title":"合成签约审批房源",
        "address":"隔离合成地址","communityName":"合成小区","districtCode":"440106","layout":"4室2厅",
        "area":200,"totalPrice":950, 'projectName':'packaged-viewing-month-probe合成项目','projectAddress':'packaged-viewing-month-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str(key + '-register')}, owner)
    ls = str(row["id"])
    assert re.fullmatch(r"[1-9][0-9]*",ls)
    apps=f"/listings/{ls}/listing-applications"
    app=post(apps, {"requestId":key+"-application","expectedVersion":0},owner)
    result=post(apps+f"/{app['applicationId']}/review", {"requestId":key+"-first-approve",
        "expectedSubmittedVersion":0,"decision":"APPROVE"},reviewer)
    assert result["listingStatus"]=="ON_SALE" and result["resultingVersion"]=="1"
    return ls


summary_probe = os.environ.get("BK_OWN_VIEWING_MONTH_PROBE") == "1"
summary_path = "/customers/actual-viewing-summary/mine/current-month/v1"
cache = Path(passfile).parent / "viewing-month.json"

def own_summary():
    data = get(summary_path,owner)
    as_of = datetime.fromisoformat(data.pop("calculatedAt").replace("Z","+00:00"))
    assert data == {"businessMonth":as_of.astimezone(ZoneInfo("Asia/Shanghai")).strftime("%Y-%m"),
                    "eligibleTrips":2,"eligibleListings":2,"anomalyListings":1,"unclassifiedListings":1}, data
    assert call(gw,summary_path,token=foreign)[0]==403
    assert call(gw,summary_path,token=reviewer)[0]==403
    assert call(gw,summary_path)[0]==401
    print("OWN_VIEWING_MONTH_NATIVE_" + phase.upper() + "_SIGNATURE_FACTS_NO_CROSS_SCOPE_OK")

profile_cache = cache.with_name("viewing-profile-origin.json")
if phase == "profile-origin-warm":
    payload = {"profileType":"CUSTOMER","name":"隔离占位","mobile":str(901).zfill(11)}
    buyer_id = int(post("/customers",payload,owner)["id"])
    other_id = int(post("/customers",payload,owner)["id"])
    ls = listing("viewing-profile-origin")
    def view(buyer, key):
        q = post(f"/customers/{buyer}/inquiries",{"listingId":int(ls),"requestId":"inquiry-"+key,"inquiryChannel":"OTHER"},owner)
        assert q["validationState"] == "CONFIRMED"
        root = f"/customers/{buyer}/actual-viewings"
        command = {"requestId":key,"items":[{"inquiryId":q["id"],"occurredAt":datetime.now(timezone.utc).isoformat(timespec="milliseconds")}]}
        result = post(root,command,owner)
        return (root,command,result)
    first = view(buyer_id,"profile-origin-revision-0")
    assert int(ok(call(gw,f"/customers/{buyer_id}",{**payload,"name":"隔离修订"},owner,"PUT"))["id"]) == buyer_id
    second = view(buyer_id,"profile-origin-revision-1")
    # 用旧档的合成占位只检验未留建档正本，正式咨询及实看仍走真实签名。
    mysql("INSERT INTO bk_customer.customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted) "
          "VALUES (79999,'CUSTOMER','隔离旧占位','00000000999',401,103,0)")
    legacy = view(79999,"profile-origin-legacy")
    profile_cache.write_text(json.dumps({"buyer":buyer_id,"other":other_id,"records":[first,second,legacy]}))
    sys.exit(0)
if phase in ("profile-origin-fail","profile-origin-cold"):
    facts = json.loads(profile_cache.read_text())
    for root,command,result in facts["records"]:
        assert post(root,command,owner) == result
    if phase == "profile-origin-fail":
        root,command,_ = facts["records"][0]
        assert call(gw,root,{**command,"requestId":"profile-origin-write-fails"},owner)[0] == 500
    else:
        for root,command,result in facts["records"]:
            assert get(root+"/"+result["tripId"],owner) == result
    sys.exit(0)

customer = "/customers/79999/actual-viewings"
if phase == "registration-origin-rollback":
    case = json.loads(cache.with_name("viewing-month-guard.json").read_text())
    root, original, command = case["current"][0]
    response, _ = call(gw, root, {**command,"requestId":"viewing-origin-atomic-write-failure"}, owner)
    assert response == 500
    assert post(root,command,owner) == original
    sys.exit(0)
if phase in ("guard", "guard-cold"):
    fact = json.loads(cache.with_name("viewing-month-guard.json").read_text())
    actual_path = fact["temporary"]
    for registered, record_path, old_request in fact["baseline"]:
        assert post(record_path,old_request,owner) == registered
        assert get(record_path+"/"+registered["tripId"],owner) == registered
    expected = {"recorded":"HISTORICAL_VIEWING_REVIEW_REQUIRED"}
    for root, items, prefix in ((customer,fact["formal"],"formal"),(actual_path,fact["tmp"],"temporary")):
        past, current = items
        for key, details in (("past",[past]),("mixed",[current,past])):
            status, payload = call(gw,root,{"requestId":"month-guard-"+prefix+"-"+key,"items":details},owner)
            assert status == 409 and payload["code"] == expected["recorded"], (root,key,status,payload.get("code"))
        if phase == "guard":
            succeeded = post(root,{"requestId":"month-guard-"+prefix+"-valid","items":[current]},owner)
            fact.setdefault("current",[]).append([root,succeeded,{"requestId":"month-guard-"+prefix+"-valid","items":[current]}])
            assert succeeded["items"][0]["businessCountEligible"] is True
        else:
            original, command = next((value,command) for path,value,command in fact["current"] if path == root)
            assert post(root,command,owner) == original
            assert get(root+"/"+original["tripId"],owner) == original
    cache.with_name("viewing-month-guard.json").write_text(json.dumps(fact))
    print("VIEWING_HISTORICAL_MONTH_GUARD_"+phase.upper().replace("-","_")+"_MIXED_ATOMIC_AND_ORIGINAL_REPLAY_OK")
    sys.exit(0)

if phase == "cold":
    if summary_probe:
        own_summary()
    records = json.loads(cache.read_text())
    for original, body, fpath, feedback, fb, history in records:
        assert post(customer, body, owner) == original
        assert get(customer+"/"+original["tripId"],owner) == original
        assert post(fpath,fb,owner) == feedback
        assert get(fpath+"/history",owner) == history
        assert call(gw,fpath,token=foreign)[0] == 403
    print("VIEWING_BEIJING_MONTH_COLD_ORIGINAL_FACTS_AND_FEEDBACK_OK")
    sys.exit(0)
assert phase == "warm"
one = listing("viewing-month")
draft, signing, hold, buyer_proof, seller_proof = [str(uuid.uuid4()) for _ in range(5)]
now = int(time.time()*1000)
china = ZoneInfo("Asia/Shanghai")
day = datetime.now(china).date()
if summary_probe:
    # 两个事件跨批准日，但都在同一北京时间月。月首应另择日运行此隔离探针。
    assert day.day > 1
else:
    day = day.replace(day=1)
cutoff = int(datetime.combine(day, datetime.min.time(), china).timestamp()*1000)
assert cutoff + 1000 < now
approved_ms = cutoff - 60_000
# 仅为回溯分类准备独立历史件。真实审核角色调用批准；不接通知、不修改任何已运行实例。
mysql(f"""
INSERT INTO listing_signing_draft (draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,
    broker_id,request_id,created_ms) VALUES ('{draft}',{one},1,79999,70001,103,401,'fixture-viewing-month-draft',{approved_ms-1});
INSERT INTO listing_signing_registration (signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,
    signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,
    seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
VALUES ('{signing}','{draft}','{hold}',103,'fixture-viewing-month-registration',UNHEX(REPEAT('aa',32)),{approved_ms-1},9500000,
    '隔离历史签约资料','{buyer_proof}',1,'{seller_proof}',1,{approved_ms-1},'PENDING_REVIEW',1,50);
INSERT INTO listing_signing_primary_hold (listing_id,hold_id,signing_id,held_ms) VALUES ({one},'{hold}','{signing}',{approved_ms-1});
""")
sign_reviewer = post("/auth/login", {"username":"pilot-sign-review","password":pw})["accessToken"]
rpath = f"/listings/{one}/signing/registrations/{signing}"
s = get(rpath,sign_reviewer)
assert s["status"] == "PENDING_REVIEW"
approved = post(rpath+"/approve",{"requestId":"viewing-month-independent-approval","holdId":hold,
    "expectedRegistrationRevision":s["registrationRevision"],"expectedFactsRevision":s["factsRevision"],
    "versionDigest":s["versionDigest"],"reason":"隔离专项审核"},sign_reviewer)
assert approved["originalStatus"] == "APPROVED"
# 固定合成历史批准时刻，测试自然日/月界；分类只由真实签名 Customer → Listing 读取判定。
mysql(f"UPDATE listing_signing_approval SET approved_ms={approved_ms} WHERE approval_id='{approved['approvalId']}'")
mysql(f"""USE bk_customer;
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted)
VALUES (79999,'CUSTOMER','隔离买方','10000009999',401,103,0);
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,
    checked_listing_version,checked_at,deleted) VALUES (90001,79999,{one},401,103,'FOLLOWING','CONFIRMED','1',NOW(),0);
""")
when = lambda ms: datetime.fromtimestamp(ms/1000, timezone.utc).isoformat(timespec="milliseconds")
records = []
for tag, occurred, eligible in (("same",cutoff-1,True),("next",cutoff,False)):
    event = {"inquiryId":90001,"occurredAt":when(occurred)}
    expected_month = datetime.fromtimestamp(occurred/1000,china).strftime("%Y-%m")
    reason = "隔离：客户次日仍按原路线到访"
    assert post(customer+"/anomaly-precheck",event,owner)["reasonStatus"] == ("REASON_NOT_REQUIRED" if eligible else "REASON_REQUIRED")
    if not eligible:
        assert call(gw,customer,{"requestId":"viewing-month-no-reason","items":[event]},owner)[0] == 400
        event["anomalyReason"] = reason
    body = {"requestId":"viewing-month-"+tag,"items":[event]}
    original = post(customer,body,owner)
    assert original == post(customer,body,owner)
    item, = original["items"]
    assert item["businessCountEligible"] is eligible
    assert item["timeBasis"] == ("SIGNING_APPROVAL_DAY" if eligible else "AFTER_SIGNING_APPROVAL_DAY_ANOMALY")
    assert item["anomalyReason"] == (None if eligible else reason)
    fpath = customer+"/"+original["tripId"]+"/items/"+one+"/feedback/v1"
    current = get(fpath,owner)
    check = current["viewingContext"]
    assert check["businessMonth"] == expected_month and check["businessCountEligible"] is eligible
    recorded_month = datetime.fromisoformat(original["recordedAt"].replace("Z","+00:00")).astimezone(china).strftime("%Y-%m")
    assert (recorded_month == expected_month) is (not eligible or summary_probe)
    fb = {"requestId":"viewing-month-feedback-"+tag,"expectedVersion":0,"confirmed":True,"concerns":"隔离后补反馈"}
    feedback = post(fpath,fb,owner)
    assert feedback["viewingContext"] == check and feedback["version"] == 1
    feedback_month = datetime.fromisoformat(feedback["confirmedAt"].replace("Z","+00:00")).astimezone(china).strftime("%Y-%m")
    assert (feedback_month == expected_month) is (not eligible or summary_probe)
    history = get(fpath+"/history",owner)
    assert len(history["items"]) == 2 and all(row["viewingContext"] == check for row in history["items"])
    assert call(gw,fpath,token=foreign)[0] == 403
    assert call(gw,customer,{**body,"items":[{**event,"liked":"同键异体不覆盖"}]},owner)[0] == 409
    records.append([original,body,fpath,feedback,fb,history])
cache.write_text(json.dumps(records))

if summary_probe:
    real = get("/listings/"+one+"/temporary-actual-viewing-source/v1",owner)
    ref = post("/customers/temporary-buyers",{"requestId":"own-summary-temp","name":"隔离临客",
        "telephone":"13800000169","contactChecked":True},owner)["buyerRef"]
    path = "/customers/temporary-buyers/"+ref+"/actual-viewings"
    command = {"requestId":"own-summary-temp-counted","items":[{"listingId":one,
        "expectedListingVersion":int(real["listingVersion"]),"occurredAt":when(cutoff-2)}]}
    real_view = post(path,command,owner)
    assert post(path,command,owner)==real_view and real_view["items"][0]["businessCountEligible"] is True
    old = post(path,{**command,"requestId":"own-summary-temp-legacy"},owner)
    # 合成数据库夹具复现老版本无计数位的真受管形状，不把它说成新接口创建的旧事实。
    mysql(f"USE bk_customer; UPDATE customer_temporary_actual_viewing_item SET time_basis='BEFORE_SIGNING_APPROVAL',"
          f"business_count_eligible=NULL WHERE trip_id='{old['tripId']}'")
    own_summary()

print("VIEWING_BEIJING_MONTH_NATIVE_SIGNED_APPROVAL_DAY_COUNTS_NEXT_DAY_EXCLUDED_FEEDBACK_STAYS_OK")


if os.environ.get("BK_VIEWING_MONTH_GUARD_PROBE") == "1":
    regular = listing("month-guard-current")
    mysql(f"""USE bk_customer;
INSERT INTO customer_listing_inquiry(id,customer_id,listing_id,broker_id,owner_user_id,status,validation_state,
    checked_listing_version,checked_at,deleted) VALUES (90002,79999,{regular},401,103,'FOLLOWING','CONFIRMED','1',NOW(),0);
""")
    temp = post("/customers/temporary-buyers",{"requestId":"month-guard-temp-contact","name":"隔离临时买方",
        "telephone":"13800000168","contactChecked":True},owner)
    temp_path = "/customers/temporary-buyers/"+temp["buyerRef"]+"/actual-viewings"
    old_listing = get("/listings/"+one+"/temporary-actual-viewing-source/v1",owner)
    new_listing = get("/listings/"+regular+"/temporary-actual-viewing-source/v1",owner)
    assert old_listing["listingId"] == one and new_listing["listingId"] == regular
    past = when(cutoff-1)
    earlier = when(min(cutoff+43_200_000,now-1_000))
    assert datetime.fromisoformat(earlier).astimezone(china).date().day == 1
    original_temporary = {"requestId":"month-guard-legacy-temporary","items":[{"listingId":one,
        "expectedListingVersion":int(old_listing["listingVersion"]),"occurredAt":past}]}
    temporary = post(temp_path,original_temporary,owner)
    assert temporary["items"][0]["businessCountEligible"] is True
    cache.with_name("viewing-month-guard.json").write_text(json.dumps({
        "temporary":temp_path,
        "baseline":[[records[0][0],customer,records[0][1]],[temporary,temp_path,original_temporary]],
        "formal":[{"inquiryId":90001,"occurredAt":past},{"inquiryId":90002,"occurredAt":earlier}],
        "tmp":[original_temporary["items"][0],{"listingId":regular,"expectedListingVersion":int(new_listing["listingVersion"]),"occurredAt":earlier}]
    }))
