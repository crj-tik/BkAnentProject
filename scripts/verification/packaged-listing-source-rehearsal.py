"""以实际 Gateway 签发，联验源头登记和 Marketing 候选，不发消息。"""
import decimal
import json
import pathlib
import socket
import sys
import time
import urllib.error
import urllib.request

gateway, listing, customer_rpc = map(int, sys.argv[1:4])
marketing = int(sys.argv[5])
password = pathlib.Path(sys.argv[4]).read_text().strip()
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def request(method, path, data=None, token=None, expected=200, port=gateway):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    wire = None if data is None else json.dumps(data, ensure_ascii=False).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=wire, headers=headers, method=method)
    try:
        with opener.open(req, timeout=8) as response:
            status, reply = response.status, json.load(response)
    except urllib.error.HTTPError as error:
        status, reply = error.code, json.load(error)
    assert status == expected, (path, method, status, reply.get("code"), reply.get("message"))
    if expected != 200:
        return reply.get("code")
    assert reply.get("success") is True, (path, method, reply.get("code"), reply.get("message"))
    return reply.get("data")

for _ in range(70):
    try:
        with socket.create_connection(("::1", customer_rpc), 1):
            pass
        request("GET", "/listings/health", port=listing)
        request("GET", "/auth/health")
        request("GET", "/marketing/health", port=marketing)
        break
    except (OSError, AssertionError):
        time.sleep(1)
else:
    raise AssertionError("实际制品未全部就绪")

def login(name):
    return request("POST", "/auth/login", {"username": name, "password": password})["accessToken"]

owner, reviewer, foreign = map(login, ("pilot-agent", "pilot-review", "pilot-other"))
base = "/listings/business/v1"
candidates = base + "/marketing-candidates"
registration = {"ownerCustomerId": 70001, "requestId": "pilot-fresh-one-listing",
    "title": "隔离试验一号房", "address": "合成地址不对应门牌", "communityName": "合成小区",
    "districtCode": "440106", "layout": "4室2厅", "area": 200, "totalPrice": 950}
created = request("POST", "/listings", registration, owner)
ident = str(created["id"])
assert str(created["version"]) == "0" and created["status"] == "PENDING_REVIEW"
assert str(request("POST", "/listings", registration, owner)["id"]) == ident
assert not request("POST", candidates, {}, owner)["items"]
print("LISTING_CREATED", ident, "version=0", flush=True)
path = "/listings/" + ident
application = request("POST", path + "/listing-applications", {"requestId": "pilot-submit", "expectedVersion": 0}, owner)
review_path = path + "/listing-applications/" + application["applicationId"] + "/review"
decision = {"requestId": "pilot-approve", "expectedSubmittedVersion": 0, "decision": "APPROVE"}
for actor in (owner, foreign):
    request("POST", review_path, decision, actor, 403)
approved = request("POST", review_path, decision, reviewer)
assert approved["listingStatus"] == "ON_SALE" and str(approved["resultingVersion"]) == "1"
assert request("POST", review_path, decision, reviewer) == approved
print("LISTING_APPROVED", ident, "version=1", "review=" + approved["reviewId"], flush=True)

old, = request("POST", candidates, {}, owner)["items"]
assert old["listingRef"]["sourceId"] == ident and old["listingVersion"] == "listing-v1"
def candidate_check(item, token, expected=200):
    return request("POST", candidates + "/check", {"listingRef": item["listingRef"], "marketingUse": "FOR_SALE",
        "expectedListingVersion": item["listingVersion"], "expectedBasisRef": item["basisRef"]}, token, expected)
def evidence(item):
    return {key: value for key, value in item.items() if key != "observedAt"}
assert evidence(candidate_check(old, owner)) == evidence(old)
market_path = "/marketing/draft-listing-candidates"
def market_check(item, token, expected=200):
    return request("POST", market_path + "/check", {"listingRef": item["listingRef"], "marketingUse": "FOR_SALE",
        "expectedListingVersion": item["listingVersion"], "expectedBasisRef": item["basisRef"]}, token, expected)
assert [evidence(row) for row in request("POST", market_path, {}, owner)["items"]] == [evidence(old)]
assert evidence(market_check(old, owner)) == evidence(old)
assert not request("POST", market_path, {}, foreign)["items"]
request("POST", market_path, {}, reviewer, 403)
assert not request("POST", candidates, {}, foreign)["items"]
request("PUT", path, {"expectedVersion": 1, "askingPriceYuan": 9600000.01}, foreign, 403)
reprice = request("PUT", path, {"expectedVersion": 1, "askingPriceYuan": 9600000.01}, owner)
assert str(reprice["version"]) == "2"
assert candidate_check(old, owner, 409) == "SOURCE_VERSION_CONFLICT"
new, = request("POST", candidates, {}, owner)["items"]
assert new["listingRef"] == old["listingRef"] and new["listingVersion"] != old["listingVersion"]
assert new["basisRef"] != old["basisRef"] and evidence(candidate_check(new, owner)) == evidence(new)
# 旧候选经 Marketing 的原生 Dubbo 路径仍须拒绝，不能换新版假作原授权。
assert market_check(old, owner, 409) == "SOURCE_VERSION_CONFLICT"
assert [evidence(row) for row in request("POST", market_path, {}, owner)["items"]] == [evidence(new)]
assert evidence(market_check(new, owner)) == evidence(new)
def snapshot_item(token, item):
    body = {"contractVersion": "domain-parallel-v1", "refs": [
        {"listingRef": item["listingRef"]}]}
    returned, = request("POST", base + "/snapshots/batch-read", body, token)["items"]
    return returned
snapshot = snapshot_item(owner, new)["snapshot"]
assert snapshot["listingRef"] == new["listingRef"]
assert decimal.Decimal(snapshot["facts"]["totalPrice"]["amount"]) == decimal.Decimal("9600000.01")
assert snapshot["facts"]["totalPrice"]["unit"] == "YUAN"
assert snapshot_item(foreign, new)["status"] == "NOT_ACCESSIBLE"
assert new["listingVersion"] == "listing-v2"
assert not request("POST", candidates, {"marketingUse": "COMPLETED_CASE"}, owner)["items"]
print("REAL_LISTING_FOR_SALE_SOURCE_OK", ident, "row_versions=0/1/2", "old=" + old["listingVersion"],
      "current=" + new["listingVersion"], "price=9600000.01", flush=True)
