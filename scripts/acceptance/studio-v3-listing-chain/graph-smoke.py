"""以同源原 MVC APIs 和真实数据库证据验收 Supervisor 图；不从 UI 文案推测办理成功。"""
import json,os,stat,sys,time,urllib.request,urllib.error,urllib.parse
from pathlib import Path
ready=Path(sys.argv[1])
assert ready.is_file() and not ready.is_symlink() and ready.stat().st_uid==os.getuid() and not stat.S_IMODE(ready.stat().st_mode)&0o077
a=json.loads(ready.read_text());u=urllib.parse.urlsplit(a['origin'])
assert u.scheme=='http' and u.hostname=='127.0.0.1' and u.port and not any((u.username,u.password,u.path,u.query,u.fragment))
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
client=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
def req(path,body=None,tok='token'):
    kw={'headers':{'Authorization':'Bearer '+a[tok],'Content-Type':'application/json'}}
    if body is not None:kw['data']=json.dumps(body,ensure_ascii=False).encode()
    try:
        with client.open(urllib.request.Request(a['origin']+path,**kw),timeout=25) as r:
            return r.status,json.load(r)
    except urllib.error.HTTPError as e:
        assert not 300<=e.code<400
        raw=e.read();return e.code,json.loads(raw) if raw else {}
def checked(path,body=None,tok='token'):
    c,v=req(path,body,tok)
    assert c==200 and v.get('success'),(path,c,v.get('code'),v.get('message'))
    return v['data']
def denied(path,body,tok='token'):
    c,v=req(path,body,tok);assert c in (400,401,403,404,409) or c==200 and not v.get('success'),(path,c,v)
def await_value(fn,valid):
    until=time.monotonic()+40
    while time.monotonic()<until:
        latest=fn()
        if valid(latest):return latest
        if latest and latest.get('workflowStatus') in ('FAILED','CANCELED','COMPLETED'):
            raise AssertionError((latest.get('workflowStatus'),latest.get('orchestration'),latest.get('finalAnswer')))
        time.sleep(.2)
    raise AssertionError(('等待真实状态超时',latest))
listing=str(a['listingId']);version=a['version'];detail='/listings/'+listing
queue='/listings/application-review/queue?limit=20';base='/agent/studio/v3/conversations'
assert checked(detail)['status']=='PENDING_REVIEW'
assert checked(queue,None,'reviewerToken')['items']==[]
cid=checked(base,{'requestId':'graph-new'})['conversationId'];route=base+'/'+cid
cmd=dict(requestId='graph-submit',content='请为这套房源申请上架',businessRefs=[dict(type='LISTING',id=listing,version=version)])
work=checked(route+'/messages',cmd);assert work['intent']=='NEW_WORK'
run=work['runId'];state='/agent/supervisor/workflows/state?taskId='+urllib.parse.quote(run,safe='')
mode=os.environ.get('BK_V3_LISTING_GRAPH_MODE','gate')
if mode=='direct':
    w=await_value(lambda:checked(state),lambda x:x and x['workflowStatus']=='COMPLETED')
    assert not w.get('pendingApproval')
    ev=await_value(lambda:{'items':checked(route+'/events')['items']},lambda e:any(x['workId']==work['workId'] and any(o.get('receiptRef',{}).get('type')=='LISTING_APPLICATION' for o in x['objectOutcomes']) for x in e['items']))
    item=next(x for x in ev['items'] if x['workId']==work['workId'] and any(o.get('receiptRef',{}).get('type')=='LISTING_APPLICATION' for o in x['objectOutcomes']))
    app=next(o['receiptRef']['id'] for o in item['objectOutcomes'] if o.get('receiptRef',{}).get('type')=='LISTING_APPLICATION')
    ap=detail+'/listing-applications/'+app
    assert checked(ap)['status']=='PENDING'
    assert any(x['applicationId']==app for x in checked(queue,None,'reviewerToken')['items'])
    review=checked(ap+'/review',dict(requestId='graph-independent-review',decision='APPROVE',expectedSubmittedVersion=version),'reviewerToken')
    assert checked(ap)['status']=='APPROVED' and checked(detail)['status']=='ON_SALE'
    assert checked(ap+'/review')['reviewId']==review['reviewId']
    assert checked(route+'/messages',cmd)['runId']==run
    print('PASS real graph execution, original independent review and same-run replay',run,app,review['reviewId'])
else:
    assert mode in ('gate','governance','governance-approve')
    w=await_value(lambda:checked(state),lambda x:x and x['workflowStatus']=='WAITING_USER_APPROVAL')
    pending=w['pendingApproval'];calls=pending['payload']['calls']
    assert w['taskId']==run and pending['taskId']==run and pending['sessionId']==w['sessionId']
    assert pending['approvalType']=='TOOL_CALL' and pending['subjectType']=='TOOL_BATCH' and len(pending['subjectId'])==64
    assert len(calls)==1 and calls[0]['capabilityId']=='local:studioListingApplicationSubmit' and calls[0]['arguments']=={},calls
    ev=checked(route+'/events')['items'];item=next(x for x in ev if x['workId']==work['workId'] and x['kind']=='DECISION_REQUIRED')
    assert item['status']=='WAITING_DECISION' and item['decisionRef']==dict(id=pending['approvalId'],runId=run,nodeId='ApprovalGate')
    assert not any(o.get('receiptRef') for e in ev if e['workId']==work['workId'] for o in e['objectOutcomes'])
    assert checked(detail)['status']=='PENDING_REVIEW'
    assert checked(queue,None,'reviewerToken')['items']==[]
    assert checked(route+'/messages',cmd)['runId']==run
    print('PASS original bound run, real ApprovalGate and V3 decision, no domain write',run,pending['approvalId'],flush=True)
    callback='/agent/supervisor/approvals/callback'
    rejected=dict(approvalId=pending['approvalId'],taskId=run,sessionId=w['sessionId'],status='REJECTED',feedback='隔离用例拒绝执行',traceId=w['traceId'],approvalVersion=pending['subjectVersion'])
    denied(callback,rejected,'reviewerToken')
    denied(callback,{**rejected,'approvalVersion':pending['subjectVersion']+1})
    assert checked(state)['workflowStatus']=='WAITING_USER_APPROVAL'
    assert checked(queue,None,'reviewerToken')['items']==[]
    print('PASS cross-user and stale-version attempts did not advance original approval',flush=True)
    if mode=='governance-approve':
        approved={**rejected,'status':'APPROVED','feedback':'隔离用例同意原批次'}
        assert checked(callback,approved)['status']=='COMPLETED'
        assert checked(callback,approved)['status']=='COMPLETED'
        ev=checked(route+'/events')['items']
        item=next(x for x in ev if x['workId']==work['workId'] and any(o.get('receiptRef',{}).get('type')=='LISTING_APPLICATION' for o in x['objectOutcomes']))
        app=next(o['receiptRef']['id'] for o in item['objectOutcomes'] if o.get('receiptRef',{}).get('type')=='LISTING_APPLICATION')
        ap=detail+'/listing-applications/'+app
        assert checked(ap)['status']=='PENDING'
        assert [x['applicationId'] for x in checked(queue,None,'reviewerToken')['items']]==[app]
        review=checked(ap+'/review',dict(requestId='graph-independent-review',decision='APPROVE',expectedSubmittedVersion=version),'reviewerToken')
        assert checked(ap)['status']=='APPROVED' and checked(detail)['status']=='ON_SALE'
        assert checked(ap+'/review')['reviewId']==review['reviewId']
        print('PASS original explicit approval, repeated callback one submission, independent reviewer approved',flush=True)
    else:
        assert checked(callback,rejected)['status']=='CANCELED'
        assert checked(state)['workflowStatus']=='CANCELED'
        assert checked(callback,rejected)['status']=='CANCELED'
        assert checked(detail)['status']=='PENDING_REVIEW' and checked(queue,None,'reviewerToken')['items']==[]
        print('PASS real original approval refusal and idempotent replay, no write',flush=True)
