"""真回环只用合成文字，永不输出正文、标题、意见、凭证或原请求。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
from urllib import error, request
import json
import runpy
import sys
import time
import uuid

base = runpy.run_path(str(Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, opener = (base[k] for k in ("call","login","opener"))
phase = sys.argv[2]
cache = Path(sys.argv[3]).parent / "independent-text-review.json"
route = "/marketing/drafts/independent-text/v1/"
text = {"title":"隔离占位", "text":"隔离合成原文"}
approve = {"decision":"APPROVE"}
returned = {"decision":"RETURN_FOR_CHANGES","reason":"隔离退回说明"}
deadline = time.monotonic()+90
for path in ("/auth/health","/marketing/health"):
    # 404 也证明真实 Marketing 目标已监听；连接型 500 不计。
    while True:
        try:
            if path == "/marketing/health":
                req=request.Request(f"http://127.0.0.1:{sys.argv[1]}"+path,
                    headers={"Authorization":"Bearer "+login("pilot-agent")})
                try:
                    with opener.open(req,timeout=2) as r:
                        if r.status != 500: break
                except error.HTTPError as e:
                    if e.code in (401,403,404): break
            else:
                call(path)
                break
        except (AssertionError,OSError,ValueError):
            pass
        assert time.monotonic()<deadline, "isolated service not ready"
        time.sleep(.3)
token = login("pilot-agent")
put = lambda path,body,who=token,expected=200: call(path,body,who,method="PUT",expected=expected)

def ready_protected(path, method=None, data=None, expected=200):
    deadline=time.monotonic()+45
    while True:
        try:
            return call(path,data,token,method=method,expected=expected)
        except AssertionError as failure:
            result=failure.args[0]
            if not isinstance(result,tuple) or result[2:]!=(503,"AUTHORIZATION_UNAVAILABLE"):
                raise
            assert time.monotonic()<deadline, "protected authorization did not become ready"
            time.sleep(.4)

ready_protected("/auth/me")
# 只探既有草稿路由。启用后的无效命令不创建原稿。
ready_protected(route+"not-a-command",method="PUT",data=text,expected=404 if phase=="disabled" else 400)


def packet(path,expected):
    req=request.Request(f"http://127.0.0.1:{sys.argv[1]}"+path,
                         headers={"Authorization":"Bearer "+token})
    with opener.open(req,timeout=5) as res:
        assert res.status == 200 and res.headers.get("Cache-Control") == "no-store"
        out=json.load(res)["data"]
        assert out["reviewId"] == expected["reviewId"] and out["workId"] == expected["workId"]
        assert out["title"] == text["title"] and out["text"] == text["text"]
        assert out["contentSha256"] == expected["contentSha256"]
        assert out["origin"] == "DECLARED_ORIGINAL_TEXT"

if phase == "disabled":
    put(route+str(uuid.uuid4())+"/reviews/1/"+"0"*64+"/submissions/"+str(uuid.uuid4()),{},expected=404)
elif phase == "submit":
    facts=[]
    for n in range(3):
        work=put(route+str(uuid.uuid4()),text)
        root=f"{route}{work['workId']}/reviews/1/{work['contentSha256']}"
        endpoint=root+"/submissions/"+str(uuid.uuid4())
        if n==0:
            gang=Barrier(4)
            def same(_):
                gang.wait(timeout=8)
                return put(endpoint,{})
            with ThreadPoolExecutor(max_workers=4) as pool:
                replies=list(pool.map(same,range(4)))
            submitted=replies[0]
            assert all(x==submitted for x in replies)
        else:
            submitted=put(endpoint,{})
        assert "title" not in submitted and "text" not in submitted and submitted["outcome"] == "SUBMITTED"
        assert put(endpoint,{}) == submitted
        put(endpoint,{"other":"合成"},expected=400)
        put(root+"/submissions/"+str(uuid.uuid4()),{},expected=409)
        old=root.replace("/reviews/1/","/reviews/2/")+"/submissions/"+str(uuid.uuid4())
        put(old,{},expected=409)
        entry=root+"/packets/"+submitted["reviewId"]
        current=entry+"/decisions/"+str(uuid.uuid4())
        call(entry,token=token,expected=403)
        put(current,approve,expected=403)
        facts.append({"submit":submitted,"entry":entry,"command":current})
    cache.write_text(json.dumps(facts))
else:
    facts=json.loads(cache.read_text())
    if phase == "decide":
        other=login("pilot-buyer")
        for n, f in enumerate(facts[:2]):
            packet(f["entry"],f["submit"])
            call(f["entry"],token=other,expected=403)
            put(f["command"],approve,other,403)
            old=f["command"].replace("/reviews/1/","/reviews/2/")
            put(old,approve,expected=409)
            gang=Barrier(4)
            args=[f["command"]]*4 if n==0 else [f["command"].rsplit("/",1)[0]+"/"+str(uuid.uuid4()) for _ in range(4)]
            def decide(path):
                gang.wait(timeout=8)
                try:
                    return (path,put(path,approve if n==0 else returned))
                except AssertionError as e:
                    if n!=1 or e.args[0][2]!=409: raise
                    return None
            with ThreadPoolExecutor(max_workers=4) as pool:
                replies=[x for x in pool.map(decide,args) if x is not None]
            assert len(replies)==(4 if n==0 else 1)
            assert all(x==replies[0] for x in replies)
            accepted, receipt = replies[0]
            assert receipt["reviewId"]==f["submit"]["reviewId"] and receipt["outcome"] == (approve if n==0 else returned)["decision"]
            assert "title" not in receipt and "text" not in receipt and "reason" not in receipt
            assert put(accepted,approve if n==0 else returned) == receipt
            put(accepted,returned if n==0 else approve,expected=409)
            call(f["entry"],token=token,expected=403)
            f.update({"accepted":accepted,"receipt":receipt})
        cache.write_text(json.dumps(facts))
    elif phase == "revoked":
        call(facts[2]["entry"],token=token,expected=403)
        put(facts[2]["command"],approve,expected=403)
        put(facts[0]["accepted"],approve,expected=403)
    else:
        assert phase=="cold"
        for n,f in enumerate(facts[:2]):
            assert put(f["accepted"],approve if n==0 else returned) == f["receipt"]
        packet(facts[2]["entry"],facts[2]["submit"])
print("INDEPENDENT_TEXT_REVIEW_" + phase.upper() + "_SIGNED_GATEWAY_OK")
