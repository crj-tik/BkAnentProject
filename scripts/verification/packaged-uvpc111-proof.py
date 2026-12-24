"""只操作本次已受管独占合成角色的正常生命周期，不输出账号凭据或授权正文。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import datetime as dt, json, sys, urllib.request, re
w=Path(sys.argv[1]); port=sys.argv[2]; phase=sys.argv[3]
assert port.isdecimal() and (w/"review73-pass").is_file()
actors={"manager":87007301,"reader":87007302,"foreign":87007303}
manager=actors["manager"]; peer=actors["foreign"]; role_id=87007301
full={"business.review.create.store","business.review.read.store","business.review.plan.write.store","business.review.plan.confirm.store","business.review.observation.read.store"}
removed="business.review.observation.read.store"
state=w/"uvpc111-witness.json"
opener=lambda:urllib.request.build_opener(urllib.request.ProxyHandler({}))
def call(path,body=None,token=None,verb=None):
    headers={"Content-Type":"application/json"}
    if token: headers["Authorization"]="Bearer "+token
    request=urllib.request.Request("http://127.0.0.1:"+port+path,None if body is None else json.dumps(body).encode(),headers,method=verb)
    with opener().open(request,timeout=18) as res: data=json.loads(res.read())
    if isinstance(data,dict) and "success" in data:
        assert data["success"] is True,("authorized response",data.get("code"))
        return data["data"]
    return data
def login(name):
    d=call("/auth/login",{"username":"review73-"+name,"password":(w/"review73-pass").read_text().strip()})
    return d["accessToken"]
def me(name):
    value=call("/auth/me",token=login(name))
    assert value["userId"]==actors[name] and value["businessAdmin"] is False
    return int(value["permissionRevision"])
admin=login("admin")
admin_me=call("/auth/me",token=admin)
assert admin_me["userId"]==87007304 and admin_me["businessAdmin"] is True and "PLATFORM_ADMIN" in admin_me["roles"]
def role():
    matches=[r for r in call("/auth/authorization/roles",token=admin) if r["id"]==role_id]
    assert len(matches)==1 and matches[0]["code"]=="PILOT_REVIEW73_MGR" and matches[0]["active"] and matches[0]["assignable"]
    return matches[0]
def events(r,users):
    assert r.get("eventId") and re.fullmatch(r"[0-9a-f-]{36}",r["eventId"])
    versions={int(v["userId"]):int(v["permissionRevision"]) for v in r["versions"]}
    assert set(versions)==set(users)
    return {"id":r["eventId"],"versions":versions}
def update(permissions):
    r=role()
    definition={k:r[k] for k in ("code","name","description","active","assignable","roleType")}
    definition["permissionCodes"]=sorted(permissions)
    return events(call("/auth/authorization/roles/"+str(role_id),definition,admin,"PUT"),[manager,peer])
def grant(expires):
    return events(call(f"/auth/authorization/users/{manager}/roles",{"grants":[{"roleId":role_id,"validFrom":None,"validUntil":expires}]},admin,"PUT"),[manager])
def save(witness):
    state.write_text(json.dumps(witness))
if phase=="initial":
    assert set(role()["permissionCodes"])==full
    for name in ("manager","foreign"):
        grants=call(f"/auth/authorization/users/{actors[name]}/roles",token=admin)
        assert len(grants)==1 and grants[0]["roleId"]==role_id and grants[0]["validFrom"] is None and grants[0]["validUntil"] is None
    save({"initial":{name:me(name) for name in actors},"events":[]})
elif phase=="narrow":
    d=json.loads(state.read_text());e=update(full-{removed})
    assert e["versions"][manager]==d["initial"]["manager"]+1 and e["versions"][peer]==d["initial"]["foreign"]+1
    assert me("manager")==e["versions"][manager] and me("foreign")==e["versions"][peer] and me("reader")==d["initial"]["reader"]
    d["narrow"]={"manager":me("manager"),"foreign":me("foreign")};d["events"].append(e);save(d)
elif phase=="parallel":
    d=json.loads(state.read_text());assert set(role()["permissionCodes"])==full-{removed}
    expiry=dt.datetime.now(dt.timezone.utc)+dt.timedelta(seconds=75)
    # 两笔都是恢复原角色/维持原绑定的正常业务写，不触及其他真实或合成角色。
    with ThreadPoolExecutor(max_workers=2) as pool:
        restore=pool.submit(update,full);interval=pool.submit(grant,expiry.isoformat())
        a=restore.result();b=interval.result()
    assert sorted([a["versions"][manager],b["versions"][manager]])==[d["narrow"]["manager"]+1,d["narrow"]["manager"]+2]
    assert a["versions"][peer]==d["narrow"]["foreign"]+1
    d["parallel"]={"manager":me("manager"),"foreign":me("foreign")}
    assert d["parallel"]=={"manager":d["narrow"]["manager"]+2,"foreign":d["narrow"]["foreign"]+1}
    d["expiry"]=int(expiry.timestamp());d["events"] += [a,b];save(d)
elif phase=="expired":
    d=json.loads(state.read_text())
    assert me("manager")==d["parallel"]["manager"]+1 and me("foreign")==d["parallel"]["foreign"]
    assert me("manager")==d["parallel"]["manager"]+1 and me("reader")==d["initial"]["reader"]
    d["expired"]={"manager":me("manager")};save(d)
elif phase=="restore":
    d=json.loads(state.read_text()); e=grant(None)
    assert e["versions"][manager]==d["expired"]["manager"]+1
    assert me("manager")==e["versions"][manager] and me("foreign")==d["parallel"]["foreign"] and me("reader")==d["initial"]["reader"]
    d["restored"]={"manager":me("manager"),"foreign":me("foreign")};d["events"].append(e);save(d)
elif phase=="final":
    d=json.loads(state.read_text())
    assert me("manager")==d["restored"]["manager"] and me("foreign")==d["restored"]["foreign"] and me("reader")==d["initial"]["reader"]
else:raise AssertionError("invalid isolated phase")
print("UVPC111_AUTH_REAL_API_PHASE_OK",phase)
