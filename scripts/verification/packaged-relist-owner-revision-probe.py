"""真实四栈复验：下架历史不可比仍可由原经办提交新的待审。"""
from pathlib import Path
import json, os, subprocess, sys, time
from urllib import request, error

gw, listing_http, passfile, phase = sys.argv[1:]
assert os.environ.get("BK_LISTING_ORIGIN_LOCAL_TCP") == "1" or [line.split(":")[0].strip() for line in Path("/proc/net/dev").read_text().splitlines()[2:]] == ["lo"]
password = Path(passfile).read_text().strip()
opener = request.build_opener(request.ProxyHandler({}))

def call(path, body=None, token=None, expected=200, port=gw, method=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = request.Request(f"http://127.0.0.1:{port}" + path,
                          None if body is None else json.dumps(body, ensure_ascii=False).encode(), headers, method=method)
    try:
        with opener.open(req, timeout=15) as response:
            status, envelope = response.status, json.load(response)
    except error.HTTPError as response:
        status = response.code
        try:
            envelope = json.load(response)
        except json.JSONDecodeError:
            envelope = {}
    assert status == expected, (path, status, envelope.get("code"))
    if expected == 200:
        assert envelope.get("success"), (path, envelope.get("code"))
        return envelope["data"]
    return envelope.get("code")

def login(username):
    return call("/auth/login", {"username": username, "password": password})

deadline = time.monotonic() + 180
for port, url in ((gw, "/auth/health"), (listing_http, "/listings/health")):
    while True:
        try:
            call(url, port=port)
            break
        except (OSError, AssertionError, ValueError):
            assert time.monotonic() < deadline, url
            time.sleep(.5)

owner, other, reviewer = [login(who)["accessToken"] for who in ("pilot-agent", "pilot-buyer", "pilot-review")]
end = time.monotonic() + 60
while True:
    try:
        call("/listings", token=owner)
        call("/customers/70001", token=owner)
        break
    except AssertionError as cause:
        assert cause.args[0][1] == 503 and time.monotonic() < end, cause
        time.sleep(.5)

def setup(tag):
    created = call("/listings", {"ownerCustomerId": 70001, "requestId": "real-relist-create-" + tag,
        "title": "隔离重新送审房源 " + tag, "address":"隔离地址 " + tag, "communityName":"隔离小区",
        "districtCode":"440106","layout":"4室2厅","area":200,"totalPrice":950, 'projectName':'packaged-relist-owner-revision-probe合成项目','projectAddress':'packaged-relist-owner-revision-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('real-relist-create-' + tag)},owner)
    lid=str(created["id"])
    root=f"/listings/{lid}"
    apps=root+"/listing-applications"
    old=call(apps,{"requestId":"real-relist-first-"+tag,"expectedVersion":0},owner)
    review=apps+"/"+old["applicationId"]+"/review"
    approval={"requestId":"real-relist-approval-"+tag,"expectedSubmittedVersion":0,"decision":"APPROVE"}
    approved=call(review,approval,reviewer)
    assert approved["listingStatus"]=="ON_SALE"
    version=int(approved["resultingVersion"])
    assert call(root+"/delist",token=owner)["canDelist"]
    delisted=call(root+"/delist",{"requestId":"real-relist-delist-"+tag,"expectedVersion":version,"reason":"隔离流程验证"},owner)
    assert delisted["status"]=="OFFLINE"
    checked=call(root+"/relist/precheck",token=owner)
    assert checked["listingStatus"]=="OFFLINE" and checked["result"]=="UNCHANGED" and not checked["issues"], checked
    return lid,root,apps,old,review,approval,approved,int(delisted["delistRecordId"])

case = Path(passfile).parent / "relist-case.json"
if phase == "cold":
    original, returned, approved, stale_path, fresh_path, command = json.loads(case.read_text())
    assert call(original[4], original[5], reviewer) == original[6]
    assert call(stale_path, token=reviewer) == returned
    assert call(fresh_path, token=reviewer) == approved
    assert call(fresh_path, command, reviewer) == approved
    assert call(original[1]+"/relist/precheck", token=owner)["listingStatus"] == "ON_SALE"
    print("RELIST_OWNER_CHANGED_MYSQL_COLD_ORIGINAL_RETURN_AND_APPROVAL_OK")
    sys.exit(0)
assert phase == "warm"
good = setup("legacy")
# 仅模拟隔离旧实例未保留下架快照，保留原真实下架流水和旧决定。
subprocess.run([os.environ["BK_RELIST_MYSQL"],"--protocol=tcp","-h","127.0.0.1","-P",
                os.environ["BK_RELIST_MYSQL_PORT"],"-u","root","bk_listing"],
    check=True,text=True,input=f"DELETE FROM listing_delist_snapshot WHERE delist_record_id={int(good[-1])};\n",
    env={**os.environ,"MYSQL_PWD":os.environ["BK_RELIST_MYSQL_PW"]})
precheck = good[1]+"/relist/precheck"
ref = call(precheck, token=owner)
assert ref["result"] == "HISTORY_INSUFFICIENT" and ref["snapshotVersion"] is None and not ref["issues"]
assert ref["delistRecordId"] == str(good[-1])
version = int(ref["listingVersion"])
call(good[2], {"requestId":"test-relist-wrong-version","expectedVersion":version-1,"expectedDelistRecordId":good[-1]}, owner, expected=409)
stale = call(good[2], {"requestId":"test-relist-before-edit","expectedVersion":version,"expectedDelistRecordId":good[-1]}, owner)
stale_app = good[2]+"/"+stale["applicationId"]
stale_path = stale_app+"/review"
assert stale["historyIncomparable"] is True and stale["status"] == "PENDING"
assert call(good[4],good[5],reviewer) == good[6]
assert call(precheck, token=owner) == ref
# 通过真实 Customer 入口修改身份字段，触发受管身份修订，不手改修订或伪造 RPC。
call("/customers/70001", {"profileType":"OWNER","name":"隔离更正业主档案","mobile":"00000000001"}, owner, method="PUT")
blocked = {"requestId":"test-relist-stale-owner","expectedSubmittedVersion":version,"decision":"APPROVE"}
assert call(stale_path,blocked,reviewer,expected=409) == "OWNER_IDENTITY_CHANGED"
assert call(stale_app,token=owner)["status"] == "PENDING"
assert call(precheck,token=owner) == ref
print("RELIST_OWNER_CHANGED_ACTUAL_CUSTOMER_GATEWAY_REJECTS_APPROVAL_WITH_NO_STATE_CHANGE_OK")
returned = call(stale_path,{**blocked,"requestId":"test-relist-owner-return","decision":"RETURN","reason":"隔离业主身份更新"},reviewer)
fresh = call(good[2],{"requestId":"test-relist-owner-fresh","expectedVersion":version,"expectedDelistRecordId":good[-1]},owner)
assert fresh["applicationId"] != stale["applicationId"] and fresh["snapshotVersion"] is None
assert int(fresh["ownerIdentityRevision"]) == int(stale["ownerIdentityRevision"])+1
fresh_path = good[2]+"/"+fresh["applicationId"]+"/review"
command = {"requestId":"test-relist-owner-new-review","expectedSubmittedVersion":version,"decision":"APPROVE"}
call(fresh_path,command,owner,expected=403)
call(fresh_path,command,other,expected=403)
call(fresh_path,{**command,"expectedSubmittedVersion":version-1},reviewer,expected=409)
approved = call(fresh_path,command,reviewer)
assert approved["listingStatus"] == "ON_SALE" and int(approved["resultingVersion"]) == version+1
assert call(good[4],good[5],reviewer) == good[6]
case.write_text(json.dumps([good,returned,approved,stale_path,fresh_path,command]))

