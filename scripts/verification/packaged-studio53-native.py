"""真实回环 Gateway 入口：私有原件与历史状态。只提交本轮合成资料，不调用外部存储/模型。"""
from pathlib import Path
import hashlib
import json
import struct
import sys
import urllib.error
import urllib.request
import zlib

_, directory, port, stage = sys.argv
workdir = Path(directory)
assert workdir.is_dir() and port.isdecimal() and 1024 < int(port) < 65536
assert stage in {"warm", "history", "cold", "same-facts", "drift"}
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
saved = workdir / "studio53-witness.json"


def call(method, path, actor=None, data=None, *, mime=None, status=200):
    assert path.startswith("/") and not path.startswith("//")
    headers = {}
    if actor:
        headers["Authorization"] = "Bearer " + actor
    if data is not None:
        if isinstance(data, bytes):
            assert mime == "image/png"
        else:
            mime = "application/json"
            data = json.dumps(data, ensure_ascii=False).encode()
        headers["Content-Type"] = mime
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data, headers=headers, method=method)
    try:
        with opener.open(req, timeout=20) as resp:
            code, body, h = resp.status, resp.read(1048577), resp.headers
    except urllib.error.HTTPError as e:
        code, body, h = e.code, e.read(1048577), e.headers
    assert code == status, (stage, method, code, status, path.split("?")[0])
    assert len(body) <= 1048576
    return body, h


def envelope(method, path, actor=None, data=None, *, failure=None, **kw):
    body, headers = call(method, path, actor, data, **kw)
    answer = json.loads(body)
    if failure:
        assert answer["success"] is False and answer["code"] == failure, (stage, method, answer["code"])
        return None, headers
    assert answer["success"] is True, (stage, method, answer["code"])
    return answer["data"], headers


def login(username):
    actor, _ = envelope("POST", "/auth/login", data={"username": "review73-" + username,
                        "password": (workdir / "review73-pass").read_text().strip()})
    token = actor["accessToken"]
    profile, _ = envelope("GET", "/auth/me", token)
    expected_id, existing_role = {
        "manager": (87007301, "PILOT_REVIEW73_MGR"),
        "reader": (87007302, "PILOT_REVIEW73_READ"),
    }[username]
    assert profile["userId"] == actor["userId"] == expected_id and profile["businessAdmin"] is False
    assert set(profile["roles"]) == {existing_role, "PILOT_STUDIO53_SELF"}
    return token


def no_store(headers):
    assert "no-store" in headers["Cache-Control"]


def digest(data):
    return hashlib.sha256(data).hexdigest()


def chunk(name, content):
    return struct.pack(">I", len(content)) + name + content + struct.pack(">I", zlib.crc32(name + content))


def sample_png(pixel):
    return (bytes.fromhex("89504e470d0a1a0a") + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes([0, pixel, 110, 210])))
            + chunk(b"IEND", b""))


owner = login("manager")
peer = login("reader")
reports = "/listings/comparisons"
images = "/marketing/draft-images/library/imports"
private = images + "?requestId=studio53-private-png"
assets = "/interviews/assets"
works = "/agent/studio/v1/works"
old_series = "/agent/studio/v1/artifact-series/studio53-legacy-series"


def read_report(report, expected=None):
    url = reports + "/" + report["reportId"]
    assert report["pdfDownloadPath"] == url + "/pdf"
    current, h = envelope("GET", url, owner)
    no_store(h)
    assert current == report
    body, h = call("GET", url + "/pdf", owner)
    no_store(h)
    assert h.get_content_type() == "application/pdf" and body.startswith(b"%PDF-")
    assert expected is None or digest(body) == expected
    for suffix in ("", "/pdf"):
        call("GET", url + suffix, peer, status=403)
        call("GET", url + suffix, status=401)
    return digest(body)


def read_png(expected, png):
    asset = expected["image"]
    url = images + "/" + asset["imageUuid"]
    exact = url + "/versions/1/" + asset["contentHash"]
    private_meta, h = envelope("GET", url, owner)
    no_store(h)
    assert private_meta == expected
    value, h = call("GET", exact, owner)
    assert h.get_content_type() == "image/png" and h["X-Content-Type-Options"] == "nosniff"
    no_store(h)
    assert value == png and digest(value) == asset["contentHash"]
    call("GET", exact, peer, status=404)
    call("GET", exact, status=401)
    call("GET", url + "/versions/1/" + "0" * 64, owner, status=404)
    call("GET", url + "/versions/2/" + asset["contentHash"], owner, status=404)


def history(witness):
    series, _ = envelope("GET", old_series + "?version=1", owner)
    assert series["type"] == "media.task" and series["content"] == {"status": "SUCCESS"}
    assert series["version"] == 1 and series["freshness"]["status"] == "UNKNOWN" and not series["actions"]
    owner_list, _ = envelope("GET", works + "/" + witness["workId"] + "/artifacts", owner)
    assert len(owner_list["items"]) == 1 and owner_list["items"][0] == series
    call("GET", old_series, peer, status=404)
    call("GET", works + "/" + witness["workId"] + "/artifacts", peer, status=404)
    call("GET", "/agent/studio/v1/files/studio53-legacy-series/content", owner, status=404)
    print("STUDIO53_NATIVE_ORIGINAL_MEDIA_HISTORY_STATUS_ONLY_OWNER_AND_NO_GENERIC_DOWNLOAD_OK")


if stage == "warm":
    data, _ = envelope("POST", "/listings/business/v1/search", owner,
                       {"contractVersion": "domain-parallel-v1", "keyword": "STUDIO53_SYNTHETIC", "limit": 10})
    assert len(data["items"]) == 2
    refs = [{"listingRef": x["listingRef"], "expectedRevision": x["revision"]} for x in data["items"]]
    assert {r["listingRef"]["sourceId"] for r in refs} == {"87007311", "87007312"}
    report, _ = envelope("POST", reports, owner,
                         {"contractVersion": "domain-parallel-v1", "refs": refs, "includeConclusion": True})
    pdf = read_report(report)
    print("STUDIO53_NATIVE_OWNER_REAL_LISTING_REPORT_AND_PDF_NO_STORE_OK")

    png = sample_png(7)
    imp, _ = envelope("POST", private, owner, png, mime="image/png")
    assert imp["sourceKind"] == "EXTERNAL_UPLOAD" and imp["visibility"] == "PRIVATE" and not imp["publishable"]
    assert imp["image"]["version"] == 1
    again, _ = envelope("POST", private, owner, png, mime="image/png")
    assert imp == again
    call("POST", private, owner, sample_png(8), mime="image/png", status=409)
    read_png(imp, png)
    print("STUDIO53_NATIVE_PRIVATE_PNG_REGISTRATION_UPLOAD_EXACT_READ_OTHER_DENIED_OK")

    interview, _ = envelope("POST", "/interviews", owner, {"scene": "SECOND_HAND_PARTY", "respondentRole": "OWNER",
                             "objective": "隔离资料验收", "caseStatus": "active"})
    payload = {"caseId": interview["caseId"], "title": "隔离逐字稿", "content": "主持人：合成原文，仅作隔离验证。"}
    original, _ = envelope("POST", assets, owner, payload)
    assert set(original) == {"assetId", "caseId", "visibility", "grade", "publicationRevision"}
    assert original["caseId"] == payload["caseId"] and original["visibility"] == "PRIVATE"
    assert original["publicationRevision"] == 0
    envelope("POST", assets, peer, payload, failure="PERMISSION_DENIED")
    call("GET", assets + "/" + str(original["assetId"]), owner, status=404)
    print("STUDIO53_NATIVE_INTERVIEW_PRIVATE_STRUCTURED_SUBMISSION_NO_TRANSCRIPT_DOWNLOAD_OK")

    workspace, _ = envelope("POST", works, owner,
                            {"requestId": "studio53-original-work", "goal": "隔离媒体历史",
                             "context": {"refs": [], "criteria": {}}})
    (workdir / "studio53-work").write_text(workspace["workId"] + " " + workspace["sessionId"] + "\n")
    saved.write_text(json.dumps({"report": report, "pdfDigest": pdf, "import": imp,
                                 "interview": original, "workId": workspace["workId"]}, ensure_ascii=False))
else:
    witness = json.loads(saved.read_text())
    if stage in ("history", "cold"):
        history(witness)
    if stage == "cold":
        read_report(witness["report"], witness["pdfDigest"])
        read_png(witness["import"], sample_png(7))
        call("GET", assets + "/" + str(witness["interview"]["assetId"]), owner, status=404)
        print("STUDIO53_NATIVE_COLD_IDENTICAL_PDF_AND_EXACT_PNG_NO_INTERVIEW_CONTENT_ROUTE_OK")
    if stage in ("same-facts", "drift"):
        # 按原真实报告的精确来源/版本检查，不能拿泛查询或仅改变存储版本当证明。
        refs = [{"listingRef": x["listingRef"], "expectedRevision": x["revision"]}
                for x in witness["report"]["sources"]]
        result, _ = envelope("POST", "/listings/business/v1/snapshots/check", owner,
                             {"contractVersion": "domain-parallel-v1", "refs": refs})
        expected = {"87007311": "CURRENT", "87007312": "STALE" if stage == "drift" else "CURRENT"}
        actual = {x["listingRef"]["sourceId"]: x["status"] for x in result["items"]}
        assert len(result["items"]) == len(expected) and actual == expected, (stage, actual)
        assert {x["listingRef"]["sourceId"]: x["expectedRevision"] for x in result["items"]} == {
            r["listingRef"]["sourceId"]: r["expectedRevision"] for r in refs}
        if stage == "same-facts":
            read_report(witness["report"], witness["pdfDigest"])
            print("STUDIO53_NATIVE_STORAGE_VERSION_ONLY_DOES_NOT_STALE_EXACT_REPORT_OR_PDF_OK")
        else:
            path = reports + "/" + witness["report"]["reportId"]
            for suffix in ("", "/pdf"):
                envelope("GET", path + suffix, owner, status=409, failure="SOURCE_VERSION_CONFLICT")
            print("STUDIO53_NATIVE_CACHED_OWNER_REPORT_AND_PDF_BLOCKED_AFTER_ACTUAL_SOURCE_DRIFT_OK")
