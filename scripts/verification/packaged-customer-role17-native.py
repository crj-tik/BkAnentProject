"""独占真实正常业务：完整物理挂牌、正式原OWNER核实首位、同屋唯一及原上架/重上架。"""
import json,sys,time,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from urllib import error,request

port,w=sys.argv[1:]
w=Path(w)
assert (w/'customer-role17-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_ROLE17' and port.isdecimal()
base='http://127.0.0.1:'+port
browser=request.build_opener(request.ProxyHandler({}))
def raw(method,path,token=None,body=None):
    headers={'Authorization':'Bearer '+token} if token else {}
    if body is not None: headers['Content-Type']='application/json'
    r=request.Request(base+path,None if body is None else json.dumps(body,ensure_ascii=False).encode(),headers,method=method)
    try:
        with browser.open(r,timeout=22) as response: return response.status,json.load(response)
    except error.HTTPError as response:
        try:return response.code,json.load(response)
        except ValueError:return response.code,{}
def call(method,path,token=None,body=None,expect=200,code=None):
    status,value=raw(method,path,token,body)
    assert status==expect,('真实合成业务',method,path.split('?')[0],status,value.get('code'))
    if expect!=200:
        if code is not None:assert value.get('code')==code,(value.get('code'),code)
        return value
    if isinstance(value,dict) and 'success' in value:
        assert value['success'] is True,value.get('code')
        return value['data']
    return value
def login(who):
    return call('POST','/auth/login',body={'username':who,'password':(w/'pass').read_text().strip()})['accessToken']
admin,a,b,reviewer=map(login,('pilot-admin','pilot-agent','pilot-buyer','pilot-review'))
roles='/auth/authorization/roles'
def grants(uid):return f'/auth/authorization/users/{uid}/roles'
def me(t):return call('GET','/auth/me',t)
def event(value,target):
    assert value['targetId']==target and str(uuid.UUID(value['eventId']))==value['eventId']
    return value
rights=['customer.identity.attest.own','customer.identity.read.own']
def normalize(rows):return sorted((r['roleId'],r.get('validFrom'),r.get('validUntil')) for r in rows)
users=[(103,a),(105,b)]
granted={uid:call('GET',grants(uid),admin) for uid,t in users}
role_def={'code':'CUSTOMER_ROLE17_IDENTITY_QA','name':'本轮合成原源核验','description':'仅独占验证夹具','roleType':'JOB','active':True,'assignable':True,'permissionCodes':rights}
made=call('POST',roles,admin,role_def);rid=made['targetId'];event(made,rid)
for uid,t in users:
    prior=me(t)['permissionRevision']
    changed=event(call('PUT',grants(uid),admin,{'grants':granted[uid]+[{'roleId':rid,'validFrom':None,'validUntil':None}]}),uid)
    assert any(v['userId']==uid and v['permissionRevision']>prior for v in changed['versions'])
def doc(seq):
    bare='99999919900101'+str(seq).zfill(3)
    return bare+'10X98765432'[sum(int(n)*i for n,i in zip(bare,[7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2]))%11]
def owner(t,key):
    name='合成十七原业主'+key
    mobile='+12025550190' if (w/'customer-role19-contact-fixture').exists() and t==b and key=='同一自然人' else '+12025550170'
    p=call('POST','/customers',t,{'profileType':'OWNER','name':name,'mobile':mobile})
    return int(p['id']),name
oa,na=owner(a,'同一自然人');ob,nb=owner(b,'同一自然人');oc,nc=owner(b,'独立人员')
def attest(t,source,name,seq,key,expected='IDENTITY_CONFIRMED'):
    x=call('POST','/customers/registrations',t,{'requestId':key,'roleCode':'OWNER','mode':'ATTEST',
        'sourceProfileId':source,'name':name,'documentNumber':doc(seq),'originalChecked':True})
    assert x['status']==expected and x['sourceProfileId']==source
body={'ownerCustomerId':oa,'requestId':'role17-unverified-origin','districtCode':'440106',
    'projectName':'十七独占合成楼盘','projectAddress':'十七独占合成项目地址','buildingNo':'1栋','unitNo':'无单元',
    'roomNo':'101号','communityName':'十七展示名称','address':'十七展示地址','title':'十七展示标题',
    'layout':'2室','area':88,'totalPrice':100}
for key in ('districtCode','projectName','projectAddress','buildingNo','unitNo','roomNo'):
    malformed={**body,'requestId':'role17-missing-'+key}
    malformed.pop(key)
    call('POST','/listings',a,malformed,400,'INVALID_ARGUMENT')
blank={**body,'requestId':'role17-blank-unit','unitNo':' '}
call('POST','/listings',a,blank,400,'INVALID_ARGUMENT')
# 普通业主资料依然可以存在，但不可预占正式物理房屋；随后独立已核实经纪登记同一地址。
call('POST','/listings',a,body,409,'FORMAL_OWNER_REQUIRED')
attest(b,ob,nb,172,'role17-owner-b-attest')
verified_body={**body,'ownerCustomerId':ob,'requestId':'role17-verified-origin'}
first=call('POST','/listings',b,verified_body)
lid=int(first['id']);v=int(first['version']);path=f'/listings/{lid}'
assert v==0 and first['physicalIdentityStatus']=='FORMAL' and first['sellerAttributionStatus']=='CONFIRMED'
assert first['unitNo']=='无单元' and first['roomNo']=='101号'
replayed=call('POST','/listings',b,verified_body)
assert replayed==first,('同键读取差异字段名',sorted(k for k in first.keys()|replayed.keys() if k not in first or k not in replayed or first[k]!=replayed[k]))
print('CUSTOMER_ROLE17_NATIVE_REAL_ALL_SIX_REQUIRED_UNVERIFIED_REJECTED_VERIFIED_OTHER_FIRST_AND_ORIGINAL_REPLAY_OK',flush=True)
# 同一已核实个人的两份本人 OWNER 原档按真实同证归档，绝不共享另一人的源权限。
attest(a,oa,na,172,'role17-owner-a-attest','IDENTITY_ARCHIVED')
attest(b,oc,nc,171,'role17-owner-c-attest')
call('POST','/listings',a,{**body,'requestId':'role17-same-house-a','buildingNo':'１栋',
    'title':'不同经纪合成名称','address':'不同展示地址'},409,'PHYSICAL_IDENTITY_CONFLICT')
call('POST','/listings',a,{**body,'requestId':'role17-renamed-project-a','projectName':'同一实际位置新项目名'},409,'PHYSICAL_IDENTITY_CONFLICT')
second=call('POST','/listings',a,{**body,'requestId':'role17-owner-a-room2','roomNo':'102号'})
third=call('POST','/listings',b,{**body,'ownerCustomerId':oc,'requestId':'role17-owner-b-room3','roomNo':'103号'})
assert len({lid,int(second['id']),int(third['id'])})==3
assert second['sellerAttributionStatus']==third['sellerAttributionStatus']=='CONFIRMED'
print('CUSTOMER_ROLE17_NATIVE_REAL_SAME_CERTIFIED_PERSON_TWO_BROKERS_DIFFERENT_HOUSES_AND_DISTINCT_PERSON_OK',flush=True)
apps=path+'/listing-applications'
def approve(version,key,cycle=None):
    cmd={'requestId':key+'-submit','expectedVersion':version}
    if cycle is not None:cmd['expectedDelistRecordId']=cycle
    app=call('POST',apps,b,cmd)
    decision=call('POST',apps+'/'+app['applicationId']+'/review',reviewer,
        {'requestId':key+'-review','expectedSubmittedVersion':version,'decision':'APPROVE'})
    assert decision['listingStatus']=='ON_SALE'
    return decision
approved=approve(v,'role17-first')
off=call('POST',path+'/delist',b,{'requestId':'role17-delist','expectedVersion':int(approved['resultingVersion']),'reason':'本轮合成重新上架'})
dv=int(off['resultingVersion']);cycle=int(off['delistRecordId'])
changed=call('PUT',path,b,{'expectedVersion':dv,'title':'新展示名称','communityName':'新展示小区名','address':'新展示地址'})
cv=int(changed['version']);assert cv==dv+1 and changed['projectName']==body['projectName'] and changed['sellerAttributionStatus']=='CONFIRMED'
call('PUT',path,b,{'expectedVersion':cv,'projectName':'不同物理楼盘'},409,'PHYSICAL_IDENTITY_IMMUTABLE')
pre=call('GET',path+'/relist/precheck',b);assert not pre['issues'] and pre['listingStatus']=='OFFLINE'
reapproved=approve(cv,'role17-relist',cycle)
final=call('GET',path,b);assert final['status']=='ON_SALE' and final['sellerAttributionStatus']=='CONFIRMED' and final['projectName']==body['projectName']
call('GET',path,a,expect=403)
print('CUSTOMER_ROLE17_NATIVE_REAL_DISPLAY_CORRECTION_AND_RELIST_SAME_FIRST_AND_CURRENT_SCOPE_OK',flush=True)
for uid,t in users:
    prior=me(t)['permissionRevision']
    result=event(call('PUT',grants(uid),admin,{'grants':granted[uid]}),uid)
    assert any(x['userId']==uid and x['permissionRevision']>prior for x in result['versions'])
    assert normalize(call('GET',grants(uid),admin))==normalize(granted[uid])
event(call('PUT',roles+'/'+str(rid),admin,{**role_def,'permissionCodes':[]}),rid)
event(call('DELETE',roles+'/'+str(rid),admin),rid)
(w/'customer-role17-witness.json').write_text(json.dumps({'first':lid,'second':int(second['id']),'third':int(third['id']),'ownerA':oa,'ownerB':ob,'ownerC':oc,'cycle':cycle}))
