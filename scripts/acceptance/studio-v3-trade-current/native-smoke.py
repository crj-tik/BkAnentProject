"""实际 localhost 原签约/过户 GET、V3 只读多对象和误权/错版/撤权，不打印任何票据。"""
import json,os,sys,time,uuid,urllib.request,urllib.error
from pathlib import Path
d=Path(sys.argv[1]);ready=d/'ready.json'
for _ in range(200):
    if ready.exists():break
    time.sleep(.5)
else:raise AssertionError('native trade not ready')
assert ready.stat().st_mode&0o777==0o600 and ready.stat().st_uid==os.getuid()
config=json.loads(ready.read_text());origin=config['origin']
assert origin.startswith('http://127.0.0.1:') and origin.rsplit(':',1)[1].isdigit()
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),type('NoRedirect',(urllib.request.HTTPRedirectHandler,),{'redirect_request':lambda *args:None})())
owner=config['token'];signreview=config['signingReviewerToken'];transferreview=config['transferReviewerToken'];other=config['otherToken'];revoked=config['revokedToken']
def req(method,path,body=None,who=owner,want=(200,)):
    r=urllib.request.Request(origin+path,data=json.dumps(body,ensure_ascii=False).encode() if body is not None else None,
          headers={'Authorization':'Bearer '+who,'Content-Type':'application/json'},method=method)
    try:
        with opener.open(r,timeout=25) as response:
            assert response.status in want,(method,path,response.status,want)
            return json.loads(response.read())
    except urllib.error.HTTPError as e:
        assert e.code in want,(method,path,e.code,want)
        return json.loads(e.read()) if e.headers.get('Content-Type','').startswith('application/json') else {}
def ok(method,path,body=None,who=owner):
    value=req(method,path,body,who);assert value.get('success') is True,(method,path,value.get('code'))
    return value['data']
def uid():return str(uuid.uuid4())
def conversation(who=owner):return ok('POST','/agent/studio/v3/conversations',{'requestId':uid()},who)['conversationId']
def send(cid,text,refs,who=owner,requestId=None,want=(200,)):
    return req('POST',f'/agent/studio/v3/conversations/{cid}/messages',{'requestId':requestId or uid(),'content':text,'businessRefs':refs},who,want)
def result(cid,work,who=owner):
    end=time.monotonic()+20
    while time.monotonic()<end:
        for n in ok('GET',f'/agent/studio/v3/conversations/{cid}/events?limit=50',who=who)['items']:
            if n['kind']=='WORK_RESULT' and n['workId']==work and n['status']=='SUCCEEDED':return n
        time.sleep(.3)
    raise AssertionError('signed current work result absent')
base='/listings/'+config['listingId']+'/signing/registrations/'+config['signingId']
sign=ok('GET',base);assert sign['signingId']==config['signingId'] and sign['registrationRevision']==config['registrationRevision']
assert ok('GET',base,who=signreview)['registrationRevision']==sign['registrationRevision']
transfer=ok('GET',base+'/transfer-submissions/current');assert transfer['evidenceRevision']==config['evidenceRevision']
sid=transfer.get('submissionId')
assert (sid or 'none')==config['submissionId'] and transfer['status']==config['transferStatus']
if sid:assert ok('GET',base+'/transfer-review/current',who=transferreview)['submissionId']==sid
else: req('GET',base+'/transfer-review/current',who=transferreview,want=(403,))
refs=[{'type':'SIGNING_REGISTRATION','id':config['signingRefId'],'version':sign['registrationRevision']},
      {'type':'TRANSFER_EVIDENCE','id':config['transferRefId'],'version':transfer['evidenceRevision']}]
cid=conversation();key=uid();phrase='请核对选中的签约和过户状态'
accepted=send(cid,phrase,refs,requestId=key);assert accepted['success'] is True
work=accepted['data']['workId'];e=result(cid,work)
assert len(e['objectOutcomes'])==2 and {r['ref']['id'] for r in e['objectOutcomes']}=={r['id'] for r in refs}
assert len({r['receiptRef']['id'] for r in e['objectOutcomes']})==2
assert {r['receiptRef']['type'] for r in e['objectOutcomes']}=={'SIGNING_STATUS_READ','TRANSFER_STATUS_READ'}
assert all(r['status']=='SUCCEEDED' for r in e['objectOutcomes'])
serialized=json.dumps(e)
for hidden in ('SYNTHETIC_PRIVATE_TRANSFER_TEXT','askingPrice','declaredPrice','evidenceNote','returnReason','attachmentId','contentDigest','versionDigest','holdId','approvalId'):
    assert hidden not in serialized,hidden
assert send(cid,phrase,refs,requestId=key)['data']['runId']==accepted['data']['runId']
send(cid,'请核对这份签约单的状态',[dict(refs[0],version=refs[0]['version']+1)],want=(409,))
if sid:
    send(cid,'请核对这份过户材料的状态',[dict(refs[1],id=config['listingId']+':'+config['signingId']+':'+uid())],want=(409,))
req('GET',f'/agent/studio/v3/conversations/{cid}',who=other,want=(404,))
foreign=conversation(other);send(foreign,'请核对这份签约单的状态',refs[:1],who=other,want=(403,404))
r=conversation(signreview);s=send(r,'请核对这份签约单的状态',refs[:1],who=signreview)
assert s['success'] is True and len(result(r,s['data']['workId'],signreview)['objectOutcomes'])==1
if sid:
    r=conversation(transferreview);s=send(r,'请核对这份过户材料的状态',refs[1:],who=transferreview)
    assert s['success'] is True and len(result(r,s['data']['workId'],transferreview)['objectOutcomes'])==1
send(cid,'请核对这份签约单的状态',refs[:1],who=revoked,want=(403,404))
assert not any(x['kind']=='WORK_RESULT' and x['workId']==work for x in ok('GET',f'/agent/studio/v3/conversations/{cid}/events?limit=50',who=revoked)['items'])
# The gateway itself never exposes a mutation path.
req('POST',base+'/approve',{},who=signreview,want=(404,));ready.unlink()
print('PASS original read-only HTTP/V3 mixed goal; seed='+config['transferStatus']+'; original specialist reads, exact object/version, privacy, same-key and revocation.')
