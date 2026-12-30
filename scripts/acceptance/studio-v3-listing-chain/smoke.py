import json,os,stat,urllib.request,urllib.error,urllib.parse,sys,uuid
from pathlib import Path
ready=Path(sys.argv[1])
if ready.is_symlink() or not ready.is_file() or ready.stat().st_uid != os.getuid() or stat.S_IMODE(ready.stat().st_mode)&0o077:
    raise SystemExit('只接受本测试用户的私有就绪文件')
a=json.loads(ready.read_text()); u=urllib.parse.urlsplit(a['origin'])
if u.scheme!='http' or u.hostname!='127.0.0.1' or not u.port or u.username is not None or u.password is not None or u.path or u.query or u.fragment:
    raise SystemExit('仅允许本机测试端口')
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):return None
opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
def req(path,body=None, tok='token'):
    args={'headers':{'Authorization':'Bearer '+a[tok],'Content-Type':'application/json'}}
    if body is not None:args['data']=json.dumps(body,ensure_ascii=False).encode()
    try:
        r=opener.open(urllib.request.Request(a['origin']+path,**args),timeout=25)
        return r.status,json.loads(r.read())
    except urllib.error.HTTPError as e:
        if 300<=e.code<400:raise RuntimeError("测试接口不得重定向") from None
        return e.code,json.loads(e.read())
def checked(path,body=None,tok='token'):
    code,res=req(path,body,tok)
    if code!=200 or not res.get('success'):raise AssertionError((path,code,res.get('code'),res.get('message')))
    return res['data']
id=str(a['listingId']);version=a['version']
q=checked('/listings/'+id);assert q['status']=='PENDING_REVIEW' and int(q['id'])==int(id)
path='/agent/studio/v3/conversations';cid=checked(path,dict(requestId='new-conv'))['conversationId'];route=path+'/'+cid
command=dict(requestId='status',content='请核对这套房源的当前管理状态',businessRefs=[dict(type='LISTING',id=id,version=version)])
w=checked(route+'/messages',command);assert w['intent']=='NEW_WORK'
ev=checked(route+'/events')['items'];assert len(ev)==1,ev
item=ev[0];o=item['objectOutcomes'][0];assert item['workId']==w['workId'] and o['receiptRef']['type']=='LISTING_READ_RECEIPT' and o['ref']['id']==id,(item,o)
assert checked(route+'/messages',command)['runId']==w['runId']
print('PASS manual, status, same-key replay: listing=%s/version=%s/work=%s/run=%s/status=%s'%(id,version,w['workId'],w['runId'],o['summary']))
assert req(route,None,'reviewerToken')[0]==404
assert checked('/listings/application-review/queue?limit=20',None,'reviewerToken')['items']==[]
print('PASS foreign-conversation isolation, independently authorized empty queue')
import time
cmd=dict(requestId='submit',content='请为这套房源申请上架',businessRefs=[dict(type='LISTING',id=id,version=version)])
sent=checked(route+'/messages',cmd);assert sent['intent']=='NEW_WORK'
e=None
for _ in range(15):
    e=next((x for x in checked(route+'/events')['items'] if x['workId']==sent['workId']),None)
    if e:break
    time.sleep(0.2)
assert e,'未形成原申请事件'
r=e['objectOutcomes'][0]['receiptRef'];assert r['type']=='LISTING_APPLICATION'
app=r['id'];ap='/listings/'+id+'/listing-applications/'+app;orig=checked(ap)
assert orig['status']=='PENDING' and orig['applicationId']==app
queue=checked('/listings/application-review/queue?limit=20',None,'reviewerToken');assert any(x['applicationId']==app for x in queue['items'])
from datetime import datetime
item=next(x for x in queue['items'] if x['applicationId']==app)
assert isinstance(item['submittedAt'],str) and datetime.fromisoformat(item['submittedAt'].replace('Z','+00:00')).tzinfo and queue['nextAfter'] is None
review=checked(ap+'/review',dict(requestId='independent-review',decision='APPROVE',expectedSubmittedVersion=version),'reviewerToken')
final=checked(ap);assert final['status']=='APPROVED' and checked('/listings/'+id)['status']=='ON_SALE'
assert checked(ap+'/review')['reviewId']==review['reviewId']
assert checked(route+'/messages',cmd)['workId']==sent['workId']
print('PASS original application, original independent review, authoritative state, same-work retry:',app,review['reviewId'])
