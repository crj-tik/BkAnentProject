"""真实 localhost V3/Interview HTTP smoke。只打印非私有结果，不打印 ready 或短票。"""
import json,os,sys,time,uuid,urllib.request,urllib.error
from pathlib import Path
d=Path(sys.argv[1])
for _ in range(200):
    if (d/'ready.json').exists():break
    time.sleep(.5)
else:raise AssertionError('native interview not ready')
ready=d/'ready.json'
assert ready.stat().st_mode&0o777==0o600 and ready.stat().st_uid==os.getuid()
config=json.loads(ready.read_text());origin=config['origin']
assert origin.startswith('http://127.0.0.1:') and origin.rsplit(':',1)[1].isdigit()
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),type('NoRedirect',(urllib.request.HTTPRedirectHandler,),{'redirect_request':lambda *a:None})())
token=config['token']
def req(method,path,body=None,who=token,ticket=None,expected=200):
    headers={'Authorization':'Bearer '+who,'Content-Type':'application/json'}
    if ticket:headers['X-Ticket']=ticket
    r=urllib.request.Request(origin+path,data=json.dumps(body,ensure_ascii=False).encode() if body is not None else None,headers=headers,method=method)
    try:
        with opener.open(r,timeout=25) as response:
            assert response.status==expected,(method,path,response.status)
            return json.loads(response.read())
    except urllib.error.HTTPError as e:
        assert e.code==expected,(method,path,e.code,expected)
        return json.loads(e.read()) if e.headers.get('Content-Type','').startswith('application/json') else {}
def ok(method,path,body=None,**kw):
    result=req(method,path,body,**kw);assert result.get('success') is True,(method,path,result.get('code'))
    return result['data']
def wait_result(cid,work,status,successful):
    end=time.monotonic()+30; p=f'/agent/studio/v3/conversations/{cid}/events?limit=30'
    while time.monotonic()<end:
        row=ok('GET',p)
        for event in row['items']:
            if event['workId']==work and event['kind']=='WORK_RESULT' and event['status']==status:
                outcomes=event['objectOutcomes']
                if sum(x['status']=='SUCCEEDED' for x in outcomes)==successful:return event
        time.sleep(.35)
    raise AssertionError('actual original result not reached')
def manage(sid):
    return ok('POST',f'/interviews/{sid}/credentials',{'purpose':'MANAGE'})['credential']
def confirm_start(sid,confirm_only=False):
    base=f'/interviews/{sid}';ticket=manage(sid);sheet=ok('GET',base+'/questions',ticket=ticket)
    assert sheet['sessionId']==str(sid) and len(sheet['questions'])==2 and sheet['version']==0
    q=sheet['questions'][0]
    assert not q['confirmed']
    req('GET',base+'/questions',who=config['otherToken'],ticket=ticket,expected=403)
    result=ok('POST',base+'/questions/confirm',{'questionIds':[q['questionId']]},ticket=ticket)
    assert result['confirmedCount']==1
    if not confirm_only:
        assert ok('POST',base+'/start',ticket=ticket)['status']=='IN_PROGRESS'
def uid():return str(uuid.uuid4())
conv=ok('POST','/agent/studio/v3/conversations',{'requestId':uid()});cid=conv['conversationId'];path=f'/agent/studio/v3/conversations/{cid}/messages'
body={'requestId':uid(),'content':'请发起访谈：门店经营｜店长｜复盘本月带看；社区专家｜社区专家｜核对供需'}
rec=ok('POST',path,body);w=rec['workId'];assert w
pending=wait_result(cid,w,'PARTIAL',0);outcomes=pending['objectOutcomes']
assert len(outcomes)==2
ids=[x['receiptRef']['id'] for x in outcomes]
assert len(set(ids))==2 and all(x['receiptRef']['type']=='INTERVIEW_SESSION' and x['receiptRef']['version']==0 for x in outcomes)
assert ok('POST',path,body)['runId']==rec['runId']
req('GET',f'/agent/studio/v3/conversations/{cid}',who=config['otherToken'],expected=404)
assert all(x['status']=='DRAFT' for x in ok('GET','/interviews') if str(x['sessionId']) in ids)
confirm_start(ids[0]);one=wait_result(cid,w,'PARTIAL',1)
assert one['eventId']==pending['eventId']
confirm_start(ids[1]);both=wait_result(cid,w,'SUCCEEDED',2)
assert both['eventId']==pending['eventId'] and all(x['receiptRef']['version']==2 for x in both['objectOutcomes'])
opened=ok('POST','/interviews',{'scene':'STORE_MANAGER','respondentRole':'店长','objective':'原工作台独立合成访谈','caseStatus':'active','referenceMinutes':30})
sid=str(opened['sessionId']);ticket=manage(sid)
ok('POST',f'/interviews/{sid}/questions',{'questions':[{'content':'当前发生了哪些变化？','focusLabel':'事实','core':True},{'content':'还需什么支持？','focusLabel':'复盘','core':True}]},ticket=ticket)
confirm_start(sid,confirm_only=True)
selected=next(x for x in ok('GET','/interviews') if str(x['sessionId'])==sid);assert selected['version']==1
selected_body={'requestId':uid(),'content':'请启动这场访谈','businessRefs':[{'type':'INTERVIEW_SESSION','id':sid,'version':1}]}
selected_rec=ok('POST',path,selected_body);event=wait_result(cid,selected_rec['workId'],'SUCCEEDED',1)
assert event['objectOutcomes'][0]['receiptRef']['id']==sid and event['objectOutcomes'][0]['receiptRef']['version']==2
assert ok('POST',path,selected_body)['runId']==selected_rec['runId']
req('POST',path,{'requestId':uid(),'content':'请发起访谈：门店经营｜店长｜撤权负例'},who=config['revokedToken'],expected=403)
assert len(ok('GET','/interviews',who=config['revokedToken']))==3
ready.unlink()
print('PASS native original HTTP: same Work 2 actual starts; existing FORM original session started from V3; private and revoked scopes denied.')
