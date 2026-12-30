"""使用原 V3/V1 HTTP 与真实 Supervisor 状态验收冻范围，不诱导或执行任何不在范围内的领域操作。"""
import json,os,stat,sys,time,urllib.request,urllib.error,urllib.parse
from pathlib import Path
p=Path(sys.argv[1]);assert p.is_file() and not p.is_symlink() and p.stat().st_uid==os.getuid() and not stat.S_IMODE(p.stat().st_mode)&0o077
a=json.loads(p.read_text());u=urllib.parse.urlsplit(a['origin'])
assert u.scheme=='http' and u.hostname=='127.0.0.1' and u.port and not any((u.username,u.password,u.path,u.query,u.fragment))
class LocalOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
client=urllib.request.build_opener(urllib.request.ProxyHandler({}),LocalOnly())
def ok(path,body=None,token='token'):
    kw={'headers':{'Authorization':'Bearer '+a[token],'Content-Type':'application/json'}}
    if body is not None:kw['data']=json.dumps(body,ensure_ascii=False).encode()
    try:
        with client.open(urllib.request.Request(a['origin']+path,**kw),timeout=25) as f:s,v=f.status,json.load(f)
    except urllib.error.HTTPError as e:
        raw=e.read();s,v=e.code,json.loads(raw) if raw else {}
    assert s==200 and v.get('success'),(path,s,v.get('code'),v.get('message'))
    return v['data']
def state(run):
    return ok('/agent/supervisor/workflows/state?taskId='+urllib.parse.quote(run,safe=''))
def wait(run,desired,after=None):
    until=time.monotonic()+35
    while time.monotonic()<until:
        w=state(run)
        if w:
            if w['workflowStatus']==desired and (after is None or after(w)):return w
            if w['workflowStatus'] in ('FAILED','CANCELED','COMPLETED') and w['workflowStatus']!=desired:
                raise AssertionError((run,w['workflowStatus'],w.get('orchestration'),w.get('finalAnswer')))
        time.sleep(.2)
    raise AssertionError(('等待原工作流真实状态超时',run,w and w.get('workflowStatus'),w and w.get('orchestration')))
def controls(w):
    calls=w.get('orchestration',{}).get('calls',[])
    assert all(c['capabilityId'].startswith('control:') for c in calls),calls
    return [c for c in calls if c['capabilityId']=='control:request_input' and c['status']=='COMPLETED']
def clarified(w):
    pending=w['orchestration']['pendingInput']
    assert w['workflowStatus']=='WAITING_USER_INPUT' and not w.get('pendingApproval')
    assert pending['question'] and controls(w),w
    return pending
base='/agent/studio/v3/conversations';workbase='/agent/studio/v1/works'
def conversation(key):
    return base+'/'+ok(base,{'requestId':key})['conversationId']
c=conversation('scope-unknown-conversation')
first=ok(c+'/messages',dict(requestId='scope-unknown',content='请处理下一个尚未明确的工作',businessRefs=[]))
assert first['intent']=='NEW_WORK';a_run,a_work=first['runId'],first['workId']
w=wait(a_run,'WAITING_USER_INPUT');clarified(w)
initial=len(controls(w));assert initial==1
repeat=ok(c+'/messages',dict(requestId='scope-user-supplement',content='具体要求还没有确认',targetWorkId=a_work,businessRefs=[]))
assert repeat['intent']=='WAIT_INPUT' and repeat['workId']==a_work and repeat['runId']==a_run,repeat
w2=wait(a_run,'WAITING_USER_INPUT',lambda x:len(controls(x))>initial)
clarified(w2);assert len(ok(c+'/works')['items'])==1
print('PASS unclassified V3 request + follow-up clarify in same real Work/Run with no domain call',a_run,flush=True)

d=conversation('scope-known-conversation')
listing=str(a['listingId']);version=a['version']
known=ok(d+'/messages',dict(requestId='scope-known-read',content='请核对这套房源的当前管理状态',
                      businessRefs=[dict(type='LISTING',id=listing,version=version)]))
assert known['intent']=='NEW_WORK';b_work,b_run=known['workId'],known['runId']
assert wait(b_run,'COMPLETED')['taskId']==b_run
assert any(o.get('receiptRef',{}).get('type')=='LISTING_READ_RECEIPT' for e in ok(d+'/events')['items'] if e['workId']==b_work for o in e['objectOutcomes'])
next=ok(d+'/messages',dict(requestId='scope-next-unknown',content='在原工作开始下一轮尚未明确的事项',targetWorkId=b_work,businessRefs=[]))
assert next['workId']==b_work and next['runId']!=b_run and next['intent']=='NEW_RUN',next
clarified(wait(next['runId'],'WAITING_USER_INPUT'))
assert len(ok(d+'/works')['items'])==1
print('PASS previously scoped read fact; new logical Run on same Work requires independent scope and clarifies',b_run,next['runId'],flush=True)

legacy=ok(workbase,dict(requestId='scope-legacy-work',goal='原普通工作待澄清',context={'refs':[]}))
v1=ok(workbase+'/'+legacy['workId']+'/runs',dict(requestId='scope-legacy-run',expectedContextRevision=legacy['contextRevision'],
              mode='NEW',message='原普通工作请明确处理范围'))
oldrun=v1['runId'];clarified(wait(oldrun,'WAITING_USER_INPUT'))
assert ok('/listings/'+listing)['status']=='PENDING_REVIEW'
assert ok('/listings/application-review/queue?limit=20',None,'reviewerToken')['items']==[]
# 持久证据关联只采用稳定运行ID和Work ID，不保存测试票据。
summary=dict(unknownWork=a_work,unknownRun=a_run,readWork=b_work,readRun=b_run,newRun=next['runId'],legacyWork=legacy['workId'],legacyRun=oldrun)
out=p.with_name('scope-expected.json');out.write_text(json.dumps(summary));os.chmod(out,0o600)
print('PASS original V1 ordinary graph still reaches ordinary question with no domain dispatch',oldrun,flush=True)
