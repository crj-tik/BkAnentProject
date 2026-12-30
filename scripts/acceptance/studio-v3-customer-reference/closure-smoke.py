"""仅同壳隔离回环。选择真实关系、原V3 Work、既有 Customer GET 与明确结束命令；不增加字段。"""
import json,os,stat,sys,time,urllib.request,urllib.error,urllib.parse
from pathlib import Path
r=Path(sys.argv[1]);assert r.is_file() and not r.is_symlink() and r.stat().st_uid==os.getuid() and not stat.S_IMODE(r.stat().st_mode)&0o077
a=json.loads(r.read_text());u=urllib.parse.urlsplit(a['origin'])
assert u.scheme=='http' and u.hostname=='127.0.0.1' and u.port and not any((u.username,u.password,u.path,u.query,u.fragment))
class LocalOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
client=urllib.request.build_opener(urllib.request.ProxyHandler({}),LocalOnly())
def req(path,body=None,token='token'):
    kw={'headers':{'Authorization':'Bearer '+a[token],'Content-Type':'application/json'}}
    if body is not None:kw['data']=json.dumps(body,ensure_ascii=False).encode()
    try:
        with client.open(urllib.request.Request(a['origin']+path,**kw),timeout=25) as f:return f.status,json.load(f)
    except urllib.error.HTTPError as e:
        assert not 300<=e.code<400
        raw=e.read();return e.code,json.loads(raw) if raw else {}
def ok(path,body=None,token='token'):
    s,v=req(path,body,token);assert s==200 and v.get('success'),(path,s,v.get('code'),v.get('message'))
    return v['data']
def denied(path,body=None,token='token'):
    s,v=req(path,body,token);assert s in (400,401,403,404,409) or (s==200 and not v.get('success')),(path,s,v.get('code'))
relation=str(a['relationId']);version=a['relationVersion']
source='/customers/buyer-project-relations/'+relation
ok(source)
base='/agent/studio/v3/conversations';cid=ok(base,dict(requestId='closure-conv'))['conversationId'];route=base+'/'+cid
sent=ok(route+'/messages',dict(requestId='closure-match',content='匹配房源，地区编码 440106，预算上限 100 万元',
    businessRefs=[dict(type='BUYER_PROJECT_RELATION',id=relation,version=version)]))
assert sent['intent']=='NEW_WORK'
work=sent['workId'];run=sent['runId'];path='/agent/studio/v1/works/'+work
for _ in range(100):
    events=ok(route+'/events')['items']
    if any(o.get('receiptRef',{}).get('type')=='CUSTOMER_MATCH_RECORD' for e in events for o in e['objectOutcomes']):break
    time.sleep(.2)
else:raise AssertionError('未生成真实原匹配记录')
w=ok(path);session=w['sessionId'];active=w['activeRun'];revision=w['contextRevision']
assert active['runId']==run and active['rawStatus']=='COMPLETED'
assert active['demandClosureAvailable'] is True and active['matchingRevisionAvailable'] is False
refs=w['context']['refs'];rel=next(x for x in refs if x['type']=='buyerProjectRelation');profile=next(x for x in refs if x['sourceSystem']=='customer-project-match-only')
assert rel['id']==relation and rel['sourceRevision']=='source:'+str(version) and profile['sourceRevision']==rel['sourceRevision']
assert 'matchBindingRef' not in json.dumps(refs) and 'bindingRef' not in json.dumps(refs)
q='?sessionId='+urllib.parse.quote(session,safe='')
match='/customers/matching-records/'+run+q
record=ok(match);recordid=record['matchRecordId']
preview=ok('/customers/matching-runtime/'+run+'/closure-preview'+q)
assert preview['runId']==run and preview['sessionId']==session and preview['customerId']==profile['id']
assert preview['conflict'] is False
body=dict(actionId='customer.demand.finalize',requestId='explicit-formal-profile-end',expectedContextRevision=revision,artifactRefs=[],
    input={k:preview[k] for k in ('runId','sessionId','runtimeRef','runtimeRevision','baselineDemandVersion','roleVersion')})
commands=path+'/commands'
denied(commands,body,'otherToken')
denied(commands,{**body,'input':{**body['input'],'sessionId':'not-this-session'}})
# 原工作不能换成另一楼盘或客户整档后再关闭；不能把旧匹配修订变成全档执行。
denied(path+'/context',dict(requestId='change-to-other-project',expectedContextRevision=revision,changes={'refs':[{'type':'customer','id':profile['id']}]}))
denied(path+'/runs',dict(requestId='revision-should-not-fall-back',expectedContextRevision=revision,mode='NEW',action='customer.listings.match',message='重新匹配',matchingRevision={'previousRunId':run,'runtimeRef':preview['runtimeRef']}))
# 同一明确结束：此次更新买方源档全档正式需求，而非楼盘独立需求。
end=ok(commands,body)
assert end['status']=='COMPLETED' and end['outcome'] in ('UPDATED','UNCHANGED') and end['sourceRunId']==run and end['sessionId']==session,end
assert int(end['demandVersion'])==int(preview['baselineDemandVersion'])+int(end['outcome']=='UPDATED')
assert ok(commands,body)['closureId']==end['closureId']
assert ok(commands+'/'+body['requestId'])['closureId']==end['closureId']
assert ok(match)['matchRecordId']==recordid
after=ok(path);assert after['activeRun']['runId']==run and after['activeRun']['demandClosure']['state']=='COMPLETED'
assert not after['activeRun']['matchingReopenAvailable'] and not after['activeRun']['matchingRebaseAvailable']
denied(commands,body,'revokedToken')
print('PASS V3 exact project / original Work / original preview and finalize SDK / same receipt / denial / old matching record:',run,end['closureId'],end['outcome'],end['demandVersion'])
