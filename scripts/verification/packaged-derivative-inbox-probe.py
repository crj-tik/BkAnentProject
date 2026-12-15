"""真网关成品及撤权；素材根仅一次合成种子，不触发营销发布。"""
import hashlib
import json
import struct
import sys
import time
import urllib.request
import urllib.error
import zlib
from pathlib import Path

port, password_file, asset_file, record_file, phase = sys.argv[1:]
password = Path(password_file).read_text().strip()
http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
base = "/marketing/draft-images"
requests = base + "/derivative-applications"
pubs = base + "/derivative-publications"
inbox = "/notifications?channel=STATION"

def call(verb, path, actor=None, data=None, expected=200):
    body = data if isinstance(data,bytes) else None if data is None else json.dumps(data).encode()
    headers = {"Content-Type":"image/png" if isinstance(data,bytes) else "application/json"}
    if actor:
        headers["Authorization"] = "Bearer " + actor
    req = urllib.request.Request("http://127.0.0.1:"+port+path,body,headers,method=verb)
    try:
        with http.open(req,timeout=15) as response:
            status,payload=response.status,json.load(response)
    except urllib.error.HTTPError as error:
        status,payload=error.code,json.load(error)
    assert status == expected, (verb,path,status,payload.get("code"))
    if status == 200:
        assert payload["success"], (path,payload.get("code"))
        return payload["data"]

def token(who):
    return call("POST","/auth/login",data={"username":who,"password":password})["accessToken"]

def png(rgb):
    def chunk(tag,data):
        return struct.pack(">I",len(data))+tag+data+struct.pack(">I",zlib.crc32(tag+data))
    return b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">2I5B",32,32,8,2,0,0,0))+chunk(
        b"IDAT",zlib.compress((b"\0"+bytes(rgb)*32)*32))+chunk(b"IEND",b"")

def derive(manager, creator, source_id, source_rev, source_hash, source_pub, label):
    use = "内部教学"
    req = {"sourceImageUuid":source_id,"requestedUse":use}
    if source_pub:
        req["sourcePublicationRef"] = source_pub
    app = call("PUT",requests+"/requests/app-"+label,creator,req)["applicationId"]
    grant = call("PUT",requests+"/"+app+"/decision",manager,{"decision":"APPROVE"})["grant"]["grantId"]
    from urllib.parse import urlencode
    query = urlencode({"sourceUuid":source_id,"sourceRevision":source_rev,"sourceHash":source_hash,
                       "grantId":grant,"requestedUse":use})
    pixels = png((37,len(label),81))
    image = call("PUT",base+"/derivative-drafts/requests/edition-"+label+"?"+query,creator,pixels)["image"]
    assert image["contentHash"] == hashlib.sha256(pixels).hexdigest()
    publication = call("PUT",pubs+"/"+image["imageUuid"],creator,
        {"version":1,"contentHash":image["contentHash"],"title":"内部教学 "+label})["publishedPreviewRef"]
    return grant,image,publication

A,B,C,D,outsider = map(token,("pilot-agent","pilot-buyer","pilot-review","pilot-derivative-sibling","pilot-other"))
if phase == "warm":
    root,root_hash = Path(asset_file).read_text().split()
    assert call("POST",base+"/library/"+root+"/publish",A,{"version":1,"contentHash":root_hash})["imageUuid"] == root
    call("PUT",base+"/library/"+root+"/scope",A,{"scope":"COMPANY"})
    g1,b,b_pub = derive(A,B,root,1,root_hash,None,"level-b")
    _,c,c_pub = derive(B,C,b["imageUuid"],1,b["contentHash"],b_pub,"level-cc")
    _,d,d_pub = derive(A,D,root,1,root_hash,None,"sibling-ddd")
    assert all(call("GET",inbox,a)==[] for a in (A,B,C,D,outsider))
    path = requests+"/grants/"+g1+"/revocation"
    event = call("PUT",path,A)["revocationRef"]
    assert call("PUT",path,A)["revocationRef"] == event
else:
    assert phase == "cold"
    saved=json.loads(Path(record_file).read_text())
    event,b_pub,c_pub,d_pub=[saved[key] for key in ("event","b","c","d")]

def receive(actor,pub):
    until=time.monotonic()+40
    while time.monotonic()<until:
        rows=call("GET",inbox,actor)
        if rows:
            row,=rows
            assert pub in json.dumps(row) and row["channel"]=="STATION" and row["readStatus"]=="UNREAD"
            return str(row["id"])
        time.sleep(.25)
    raise AssertionError("原站内通知未送达")

b_id,c_id=receive(B,b_pub),receive(C,c_pub)
assert b_id!=c_id and all(call("GET",inbox,a)==[] for a in (A,D,outsider))
data={"event":event,"b":b_pub,"c":c_pub,"d":d_pub,"b_id":b_id,"c_id":c_id}
if phase=="warm":
    Path(record_file).write_text(json.dumps(data))
else:
    assert data==saved
print("DERIVATIVE_G1_TWO_RECIPIENT_STATION_"+phase.upper()+"_OK",flush=True)
