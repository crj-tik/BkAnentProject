import json,os,stat,urllib.request,urllib.error,urllib.parse,sys,uuid
from pathlib import Path
ready=Path(sys.argv[1])
if ready.is_symlink() or not ready.is_file() or ready.stat().st_uid!=os.getuid() or stat.S_IMODE(ready.stat().st_mode)&0o077:
    raise SystemExit("只允许当前测试用户私有文件")
a=json.loads(ready.read_text());u=urllib.parse.urlsplit(a["origin"])
if u.scheme!="http" or u.hostname!="127.0.0.1" or not u.port or u.path or u.query or u.fragment or u.username or u.password:
    raise SystemExit("只允许本机隔离目标")
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
def request(path,body=None,token="token"):
    args={"headers":{"Authorization":"Bearer "+a[token],"Content-Type":"application/json"}}
    if body is not None:args["data"]=json.dumps(body,ensure_ascii=False).encode()
    try:
        r=opener.open(urllib.request.Request(a["origin"]+path,**args),timeout=25)
        return r.status,json.loads(r.read())
    except urllib.error.HTTPError as e:
        if 300<=e.code<400:raise RuntimeError("测试接口禁止重定向") from None
        payload=e.read()
        return e.code,json.loads(payload) if payload else {}
def data(path,body=None,token="token"):
    code,body=request(path,body,token)
    assert code==200 and body["success"],(path,code,body.get("code"))
    return body["data"]
def sources(role,token="token"):
    return [(p["personId"],str(s["sourceProfileId"])) for p in data("/customers/persons?roleCode="+role,token=token) for s in p["sources"]]
buyer=str(a["buyerSourceProfileId"]);owner=str(a["ownerSourceProfileId"]);rel=str(a["relationId"])
buyers=sources("CUSTOMER");owners=sources("OWNER")
assert len(buyers)==1 and buyers[0][1]==buyer
assert len(owners)==1 and owners[0][1]==owner
for role,(person,source) in (("CUSTOMER",buyers[0]),("OWNER",owners[0])):
    exact=data("/customers/persons/"+person+"?roleCode="+role)
    assert [str(s["sourceProfileId"]) for s in exact["sources"]]==[source]
    assert str(data("/customers/"+source+"?profileType="+role)["profile"]["id"])==source
relations=data("/customers/buyer-project-relations")
assert [str(r["relationId"]) for r in relations]==[rel]
assert str(data("/customers/buyer-project-relations/"+rel)["relationVersion"])==str(a["relationVersion"])
base="/agent/studio/v3/conversations"
cid=data(base,{"requestId":str(uuid.uuid4())})["conversationId"];route=base+"/"+cid
cases=[
 ("BUYER",buyer,None,"查看这位买方的当前档案"),
 ("OWNER",owner,None,"查看这位业主的当前档案"),
 ("BUYER_PROJECT_RELATION",rel,a["relationVersion"],"查看这条买方楼盘关系当前版本")]
for t,id,version,content in cases:
    ref={"type":t,"id":id}
    if version is not None:ref["version"]=version
    cmd={"requestId":str(uuid.uuid4()),"content":content,"businessRefs":[ref]}
    receipt=data(route+"/messages",cmd)
    assert receipt["intent"]=="NEW_WORK"
    assert data(route+"/messages",cmd)["runId"]==receipt["runId"]
    events=data(route+"/events")["items"]
    matches=[event for event in events if event["workId"]==receipt["workId"]]
    assert len(matches)==1 and matches[0]["status"]=="SUCCEEDED"
    item=matches[0]["objectOutcomes"][0]
    assert item["ref"]["type"]==t and item["ref"]["id"]==id and item["receiptRef"]["type"]=="CUSTOMER_READ_RECEIPT"
    if t=="BUYER":assert int(item["ref"]["version"])==3
    if t=="OWNER":assert int(item["ref"]["version"])==1
    if version is not None:assert int(item["ref"]["version"])==version
    assert not any(secret in json.dumps(matches,ensure_ascii=False) for secret in ("+1202555","Private buyer","Private owner","private-demand","bindingRef"))
assert request(route,token="otherToken")[0]==404
assert request("/customers/"+buyer+"?profileType=CUSTOMER",token="otherToken")[0]==403
assert request("/customers/buyer-project-relations/"+rel,token="otherToken")[0]==403
assert [s for _,s in sources("OWNER","otherToken")]==["2"]
assert request(route+"/messages",{"requestId":str(uuid.uuid4()),"content":cases[2][3],
    "businessRefs":[{"type":"BUYER_PROJECT_RELATION","id":rel,"version":2}]})[0]==409
print("PASS 原角色列表/详情、原项目关系、三项 V3 最小读回执、原键重放，同人跨源拒绝与跨会话隔离。")
assert request("/customers/"+buyer+"?profileType=CUSTOMER",token="revokedToken")[0]==403
assert data(route+"/events",token="revokedToken")["items"]==[]
assert request(route+"/messages",{"requestId":str(uuid.uuid4()),"content":cases[0][3],
    "businessRefs":[{"type":"BUYER","id":buyer}]},token="revokedToken")[0]==403
print("PASS 撤销真实源读取范围后，原角色读拒绝、旧 V3 证据不再展示、新 V3 读拒绝。")
