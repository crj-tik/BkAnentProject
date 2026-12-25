"""Studio 5.4：只验现有本人工作、独立待办和真实专业分页。"""
import json
from urllib.parse import urlencode

STUDIO = "/agent/studio/v1"
SUP = "/agent/supervisor/approvals/pending"
LISTING = "/listings/application-review/queue"
MARKETING = STUDIO + "/marketing-draft-approvals"
WITNESS = "studio54-pagination-witness.json"


def args(path, **fields):
    return path + "?" + urlencode(fields)


def scan(query, next_key):
    out, seen = [], set()
    continuation = None
    for _ in range(25):
        page = query(continuation)
        items = page["items"]
        assert isinstance(items, list) and len(items) <= 1
        out.extend(items)
        continuation = page[next_key]
        if continuation is None:
            return out
        assert items and continuation and continuation not in seen
        seen.add(continuation)
    raise AssertionError("未取得真实终页")


def by_page(call, path, token, field, check_total=False):
    out, seen = [], set()
    for index in range(1, 26):
        page = call(args(path, page=index, pageSize=1), token=token)
        assert (page["page"], page["pageSize"]) == (index, 1)
        assert len(page[field]) <= 1
        if not page[field]:
            if check_total:
                assert page["total"] == len(out) == index - 1
            return out
        if check_total:
            assert page["total"] >= index
        item = page[field][0]
        assert item["approvalId"] not in seen
        seen.add(item["approvalId"])
        out.append(item)
    raise AssertionError("待办未返回真实终页")


def seed(w, call, login, owner, peer, profile, receipt, start):
    assert not (w / WITNESS).exists()
    # 两个待办必须由真实 Studio 工作与已注册工具形成，不在数据库补造。
    step = [["getMarketingCampaignReceipt", {"receiptId": receipt["receiptId"]}]]
    approvals = [start("STUDIO54_" + lab, step) for lab in ("A", "B")]
    peer_work = call(STUDIO + "/works",
                     {"requestId": "studio54-peer", "goal": "STUDIO41_STUDIO54_peer"}, peer)
    listing_keys = {}
    for lab in ("alpha", "beta"):
        listing = call("/listings", {"ownerCustomerId": profile["id"], "requestId": "studio54-listing-" + lab,
                       "title": "专业分页隔离 " + lab, "address": "仅合成 " + lab, "communityName": "合成",
                       "districtCode": "440106", "layout": "2室", "area": 70, "totalPrice": 100, 'projectName':'packaged_studio54_pagination合成项目','projectAddress':'packaged_studio54_pagination合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('studio54-listing-' + lab)}, owner)
        app = call("/listings/" + str(listing["id"]) + "/listing-applications",
                   {"requestId": "studio54-listing-open-" + lab, "expectedVersion": int(listing["version"])}, owner)
        listing_keys[app["applicationId"]] = [str(listing["id"]), str(listing["version"])]
    assert len(listing_keys) == 2
    author = login("pilot-agent")
    sources = call(args("/listings/search", keyword="隔离申请在售"), token=author)
    assert isinstance(sources, list)
    ids = [str(x["id"]) for x in sources if x["title"] == "隔离申请在售" and x["status"] == "ON_SALE"]
    assert len(ids) == 1
    drafts = {}
    for lab in ("alpha", "beta"):
        run = "studio54-draft-" + lab
        path = "/agent/supervisor/marketing-draft-runs/" + run + "/commands"
        session = run + "-session"
        saved = call(path, {"type": "SAVE", "sessionId": session, "requestId": run + "-save",
                     "title": "营销待办隔离 " + lab, "body": "第五项专业查询隔离文稿 " + lab,
                     "listingRef": {"sourceSystem": "legacy-local", "sourceId": ids[0]}}, author)
        assert saved["status"] == "SAVED"
        pending = call(path, {"type": "SUBMIT", "sessionId": session, "requestId": run + "-submit",
                       "draft": saved["draft"]["ref"], "selectedAssets": []}, author)
        assert pending["status"] == "WAITING_HUMAN" and pending["approvalId"]
        drafts[pending["approvalId"]] = run
    assert len(drafts) == 2
    (w / WITNESS).write_text(json.dumps({"approvals": approvals, "peerWork": peer_work["workId"],
                        "listing": listing_keys, "marketing": drafts}, ensure_ascii=False))


def observe(w, call, login, owner, peer, callback=None, decide=None):
    facts = json.loads((w / WITNESS).read_text())
    prefix = "STUDIO41_STUDIO54_"

    def works(token):
        return scan(lambda cur: call(args(STUDIO + "/works", keyword=prefix, limit=1,
                         **({"cursor": cur} if cur else {})), token=token), "nextCursor")

    own = works(owner)
    assert len(own) == 2 and len({x["workId"] for x in own}) == 2
    assert {x["goal"] for x in own} == {prefix + "A", prefix + "B"}
    assert [x["workId"] for x in works(peer)] == [facts["peerWork"]]
    call(STUDIO + "/works/" + facts["peerWork"], token=owner, expected=404, code="WORK_NOT_FOUND")
    call(args(STUDIO + "/works", cursor="!"), token=owner, expected=400, code="INVALID_ARGUMENT")
    cards = {x["id"]: x for x in call(STUDIO + "/capabilities", token=owner)}
    assert not {"contracts", "settlements", "admin"} & cards.keys()
    assert cards["promotions"]["availability"] == "NOT_CONFIGURED" and cards["promotions"]["directOperations"] == []
    assert cards["customers"]["availability"] == "UNKNOWN"
    assert cards["customers"]["authorization"]["status"] == "NOT_EVALUATED"
    pending = by_page(call, SUP, owner, "approvals", True)
    expected = {x["approvalId"]: x for x in facts["approvals"]}
    assert {x["approvalId"] for x in pending} == expected.keys()
    assert all(x["ownerUserId"] == "230" and x["workflowStatus"] == "WAITING_USER_APPROVAL"
               and x["taskId"] == expected[x["approvalId"]]["taskId"]
               and x["sessionId"] == expected[x["approvalId"]]["sessionId"] for x in pending)
    assert by_page(call, SUP, peer, "approvals", True) == []
    call(args(SUP, userId="230", page=1, pageSize=1), token=peer, expected=403, code="PERMISSION_DENIED")
    reviewer = login("pilot-review")
    queue = scan(lambda cur: call(args(LISTING, limit=1, **({"after": cur} if cur else {})),
                                  token=reviewer), "nextAfter")
    assert len({x["applicationId"] for x in queue}) == len(queue)
    assert {x["applicationId"]: [x["listingId"], x["submittedVersion"]]
            for x in queue if x["applicationId"] in facts["listing"]} == facts["listing"]
    call(args(LISTING, limit=1), token=peer, expected=403)
    drafts = by_page(call, MARKETING, login("pilot-agent"), "items")
    assert {x["approvalId"]: x["runId"] for x in drafts if x["approvalId"] in facts["marketing"]} == facts["marketing"]
    call(args(MARKETING, page=1, pageSize=1), token=peer, expected=403)
    if decide is not None:
        # 冷启后仅当事人明确拒绝：原回执可读、已决待办消失、另一个原待办不动。
        rejected = dict(callback(facts["approvals"][0]), status="REJECTED")
        receipt = decide(rejected)
        assert receipt["status"] == "CANCELED" and decide(rejected) == receipt
        assert [x["approvalId"] for x in by_page(call, SUP, owner, "approvals", True)] == [
            facts["approvals"][1]["approvalId"]]
    print("STUDIO54_NATIVE_REAL_OWNER_WORK_AND_THREE_INDEPENDENT_APPROVAL_PAGINATION_OK",
          "cold" if decide is not None else "warm", flush=True)
