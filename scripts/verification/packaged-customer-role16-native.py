"""本轮只验独立人员及原角色/授权资源投影；不制造楼盘房屋首归属或签约资格。"""
import json,sys,time,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from datetime import datetime,timedelta,timezone
from urllib.parse import urlencode
from urllib import error,request

port,w=sys.argv[1:]
w=Path(w)
assert (w/'customer-role16-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_ROLE16' and port.isdecimal()
base='http://127.0.0.1:'+port
browser=request.build_opener(request.ProxyHandler({}))
def raw(method,path,token=None,body=None):
    headers={'Authorization':'Bearer '+token} if token else {}
    if body is not None:headers['Content-Type']='application/json'
    payload=None if body is None else json.dumps(body,ensure_ascii=False).encode()
    r=request.Request(base+path,payload,headers,method=method)
    try:
        with browser.open(r,timeout=22) as response:return response.status,json.load(response)
    except error.HTTPError as response:
        try: value=json.load(response)
        except ValueError:value={}
        return response.code,value
def call(method,path,token=None,body=None,expect=200):
    status,value=raw(method,path,token,body)
    assert status==expect,('隔离响应状态',method,path.split('?')[0],status)
    if expect!=200:return value
    if isinstance(value,dict) and 'success' in value:
        assert value['success'] is True,value.get('code')
        return value['data']
    return value
deadline=time.monotonic()+120
while time.monotonic()<deadline:
    try:
        if raw('GET','/auth/health')[0]==200:break
    except OSError:pass
    time.sleep(.25)
else:raise AssertionError('隔离网关/认证未就绪')
def login(who):
    return call('POST','/auth/login',body={'username':who,'password':(w/'pass').read_text().strip()})['accessToken']
admin,a,b,foreign,reviewer=map(login,('pilot-admin','pilot-agent','pilot-buyer','pilot-other','pilot-review'))
def event(value,target):
    assert value['targetId']==target and str(uuid.UUID(value['eventId']))==value['eventId']
    return value
def me(token):return call('GET','/auth/me',token)
assert me(admin)['businessAdmin'] is True and me(b)['businessAdmin'] is False and me(foreign)['businessAdmin'] is False
# 现行受限权限仅在独占合成角色上通过正常角色管理配置。旧真实角色配置记录于本次夹具并恢复。
roles='/auth/authorization/roles'
def grants(uid):return f'/auth/authorization/users/{uid}/roles'
def normalize(rows):return sorted((r['roleId'],r.get('validFrom'),r.get('validUntil')) for r in rows)
base_temp='/customers/temporary-buyers'
codes=['customer.temporary-buyer.verify.own','customer.temporary-buyer.read.own',
       'customer.temporary-buyer.link.own','customer.temporary-buyer.archive.identity',
       'customer.identity.attest.own','customer.identity.read.own','customer.viewing.write.own','customer.viewing.read.own',
       'listing.viewing.appointment.write.own','listing.viewing.appointment.read.own',
       'listing.viewing.appointment.cancel.own','customer.temporary-buyer.appointment.source.own','customer.inquiry.write.own']
cid={}
def add_role(code,rights,users):
    definition={'code':code,'name':'合成临客权限','description':'仅本轮独占隔离','roleType':'JOB',
        'active':True,'assignable':True,'permissionCodes':rights}
    made=call('POST',roles,admin,definition); rid=made['targetId'];event(made,rid)
    prior={uid:call('GET',grants(uid),admin) for uid,t in users}
    for uid,t in users:
        before=me(t)['permissionRevision']
        changed=event(call('PUT',grants(uid),admin,{'grants':prior[uid]+[{'roleId':rid,'validFrom':None,'validUntil':None}]}),uid)
        v=[v for v in changed['versions'] if v['userId']==uid]
        assert len(v)==1 and me(t)['permissionRevision']==v[0]['permissionRevision']>before
    return rid,definition,prior
def remove_role(rec,users):
    rid,definition,prior=rec
    for uid,t in users:
        before=me(t)['permissionRevision'];result=event(call('PUT',grants(uid),admin,{'grants':prior[uid]}),uid)
        v=[v for v in result['versions'] if v['userId']==uid]
        assert len(v)==1 and me(t)['permissionRevision']==v[0]['permissionRevision']>before
        assert normalize(call('GET',grants(uid),admin))==normalize(prior[uid])
    event(call('PUT',roles+'/'+str(rid),admin,{**definition,'permissionCodes':[]}),rid)
    event(call('DELETE',roles+'/'+str(rid),admin),rid)
def temporary(name,phone,key,actor,expect=200):
    return call('POST',base_temp,actor,{'requestId':key,'name':name,'telephone':phone,'contactChecked':True},expect)
def race(fn1,fn2):
    barrier=Barrier(2)
    def wrapped(f):
        barrier.wait(timeout=8); return f()
    with ThreadPoolExecutor(max_workers=2) as executor:
        a1=executor.submit(wrapped,fn1);a2=executor.submit(wrapped,fn2)
        return a1.result(timeout=30),a2.result(timeout=30)

from urllib.parse import urlencode
fixture=json.loads((w/'customer-person15-witness.json').read_text())
owner,buyer,foreign_source=fixture['owner'],fixture['buyer'],fixture['foreign']
name='合成人员十五'
buyer_phone='+12025550156';owner_phone='+12025550157'
private_area='角色十六隔离甲区'
owner_hidden='业主旧表无关买方字段十六'
buyer_intention='角色十六独立买方意向'
route='/customers/persons'
def role_list(token,role,keyword=None,intention=None):
    q={'roleCode':role}
    if keyword is not None:q['keyword']=keyword
    if intention is not None:q['intention']=intention
    rows=call('GET',route+'?'+urlencode(q),token)
    assert isinstance(rows,list)
    for row in rows:check_shape(row,role)
    return rows
def role_detail(token,person,role,expect=200):
    r=call('GET',route+'/'+person+'?'+urlencode({'roleCode':role}),token,expect=expect)
    if expect==200:check_shape(r,role)
    return r
def check_shape(row,role):
    assert row['roleCode']==role and str(uuid.UUID(row['personId']))==row['personId']
    assert set(row)<= {'personId','roleCode','personalBase','sources'} and row['sources']
    assert set(row['personalBase'])<= {'name'}
    seen=set()
    for src in row['sources']:
        assert type(src['sourceProfileId']) is int and src['sourceProfileId']>0 and src['sourceProfileId'] not in seen
        seen.add(src['sourceProfileId'])
        assert set(src['personal'])<= {'name','mobile','wechatNo','gender'}
        assert ('buyer' in src)==(role=='CUSTOMER') and ('owner' in src)==(role=='OWNER')
        assert set(src)<= {'sourceProfileId','personal','buyer','owner'}
def group_by_source(rows,pid):
    matches=[r for r in rows if any(s['sourceProfileId']==pid for s in r['sources'])]
    assert len(matches)==1
    return matches[0]
def source_ids(row):return {s['sourceProfileId'] for s in row['sources']}
def source_of(row,pid):return next(s for s in row['sources'] if s['sourceProfileId']==pid)
def original_profile(pid,token):return call('GET',f'/customers/{pid}',token)
def explicit_profile(pid,role,token,expect=200):
    return call('GET',f'/customers/{pid}?profileType={role}',token,expect=expect)
def update_profile(pid,token,body):
    return call('PUT',f'/customers/{pid}',token,body)
call('GET',route,a,expect=400)
call('GET',route+'?roleCode=INVALID',a,expect=400)
call('GET',route+'?roleCode=OWNER&intention=INVALID',a,expect=400)
# 正常合法原来源资料更新，身份姓名不变，各自联系记录与买方需求不同；不改原身份/负责人。
update_profile(owner,a,{'profileType':'OWNER','name':name,'mobile':owner_phone,'wechatNo':'合成业主联系',
       'preferredArea':owner_hidden,'preferredLayout':'旧无关字段','budgetMax':999})
update_profile(buyer,b,{'profileType':'CUSTOMER','name':name,'mobile':buyer_phone,'wechatNo':'合成买方联系',
       'intention':buyer_intention,'preferredArea':private_area,'preferredLayout':'2室','budgetMin':100,'budgetMax':100})
orow=group_by_source(role_list(a,'OWNER',name),owner)
brow=group_by_source(role_list(b,'CUSTOMER',name,buyer_intention),buyer)
person=orow['personId']
assert brow['personId']==person and orow['personalBase']['name']==name and brow['personalBase']['name']==name
assert source_ids(orow)=={owner} and source_ids(brow)=={buyer}
assert source_of(orow,owner)['personal']['mobile']==owner_phone and source_of(brow,buyer)['personal']['mobile']==buyer_phone
assert source_of(brow,buyer)['buyer']['preferredArea']==private_area
assert role_detail(a,person,'OWNER')==orow and role_detail(b,person,'CUSTOMER')==brow
assert all(r['personId']!=person for r in role_list(a,'CUSTOMER',name))
assert all(r['personId']!=person for r in role_list(b,'OWNER',name))
role_detail(a,person,'CUSTOMER',403);role_detail(b,person,'OWNER',403)
role_detail(a,str(uuid.uuid4()),'OWNER',403)
assert not role_list(a,'OWNER',owner_hidden)
od=explicit_profile(owner,'OWNER',a);bd=explicit_profile(buyer,'CUSTOMER',b)
assert od['profile']['id']==owner and od['profile']['profileType']=='OWNER'
assert all(od['profile'].get(k) is None for k in ('intention','preferredArea','preferredLayout','budgetMin','budgetMax','preferredAreaMin','preferredAreaMax'))
assert od['favoriteListings']==[] and bd['entrustRecords']==[]
assert bd['profile']['id']==buyer and bd['profile']['preferredArea']==private_area
explicit_profile(owner,'CUSTOMER',a,403);explicit_profile(buyer,'OWNER',b,403);explicit_profile(owner,'OWNER',b,403)
print('CUSTOMER_ROLE16_NATIVE_REAL_SAME_VERIFIED_PERSON_EXPLICIT_ROLE_SOURCE_CONTACTS_AND_DENIALS_OK',flush=True)
# 同人再形成另一已授权独立买方原来源，仅身份归档，不提前创造楼盘首次关系。
attest_role=add_role('CUSTOMER_ROLE16_ATTEST_QA',['customer.identity.attest.own'],[(103,a)])
r=call('POST','/customers/registrations',a,{'requestId':'role16-own-buyer','roleCode':'CUSTOMER','mode':'ORDINARY',
    'profile':{'profileType':'CUSTOMER','name':name,'mobile':'+12025550158','intention':'另一实际原来源','preferredArea':'另一隔离区域'}})
buyer_a=r['sourceProfileId']
bare='99999919900101151'
doc=bare+'10X98765432'[sum(int(n)*i for n,i in zip(bare,[7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2]))%11]
arch=call('POST','/customers/registrations',a,{'requestId':'role16-own-buyer-archive','roleCode':'CUSTOMER','mode':'ATTEST',
    'sourceProfileId':buyer_a,'name':name,'documentNumber':doc,'originalChecked':True})
assert arch['status']=='IDENTITY_ARCHIVED' and arch['sourceProfileId']==buyer_a
a_buyer=role_detail(a,person,'CUSTOMER')
assert source_ids(a_buyer)=={buyer_a} and role_detail(b,person,'CUSTOMER')==brow and role_detail(a,person,'OWNER')==orow
explicit_profile(buyer,'CUSTOMER',a,403);explicit_profile(buyer_a,'CUSTOMER',b,403)
remove_role(attest_role,[(103,a)])
call('POST','/customers/registrations',a,{'requestId':'role16-own-buyer-archive','roleCode':'CUSTOMER','mode':'ATTEST',
    'sourceProfileId':buyer_a,'name':name,'documentNumber':doc,'originalChecked':True},expect=403)
print('CUSTOMER_ROLE16_NATIVE_REAL_ADDED_OWN_SOURCE_SAME_PERSON_SAME_ROLE_NO_GLOBAL_HANDLER_OK',flush=True)
# 真实房源登记/审核使用原 OWNER 源，不以 Person 身份或同人的买方档案替代实际资源资格。
listing_cmd={'ownerCustomerId':owner,'requestId':'role16-owner-register','title':private_area+'真实合成房源',
    'address':private_area+'实际隔离地址','communityName':private_area+'小区','districtCode':'440106',
    'layout':'2室','area':85,'totalPrice':100, 'projectName':'packaged-customer-role16-native合成项目','projectAddress':'packaged-customer-role16-native合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('role16-owner-register')}
house=call('POST','/listings',a,listing_cmd)
lid=int(house['id']);ver=int(house['version'])
app_path=f'/listings/{lid}/listing-applications'
app=call('POST',app_path,a,{'requestId':'role16-owner-submit','expectedVersion':ver})
approved=call('POST',app_path+'/'+app['applicationId']+'/review',reviewer,
    {'requestId':'role16-owner-approve','expectedSubmittedVersion':ver,'decision':'APPROVE'})
assert approved['listingStatus']=='ON_SALE'
call('POST','/listings',b,{**listing_cmd,'ownerCustomerId':buyer,'requestId':'role16-invalid-buyer-as-owner'},expect=403)
def match(pid,token,expect=200):return call('GET',f'/customers/{pid}/matched-listings',token,expect=expect)
first_match=match(buyer,b)
assert len(first_match)==1 and int(first_match[0]['customerId'])==buyer and int(first_match[0]['listing']['id'])==lid and first_match[0]['matchScore']>=50
match(owner,a,403);match(buyer,a,403)
read_role=add_role('CUSTOMER_ROLE16_READ_QA',['customer.read.all'],[(103,a)])
wide=role_detail(a,person,'CUSTOMER')
assert source_ids(wide)=={buyer,buyer_a} and source_of(wide,buyer)['personal']['mobile']==buyer_phone
assert source_of(wide,buyer_a)['personal']['mobile']=='+12025550158'
assert all(foreign_source not in source_ids(r) for r in role_list(a,'CUSTOMER',name))
assert role_detail(a,person,'OWNER')==orow
match(buyer,a,403)
match_role=add_role('CUSTOMER_ROLE16_MATCH_QA',['customer.match.all'],[(103,a)])
assert match(buyer,a)==first_match
remove_role(match_role,[(103,a)])
match(buyer,a,403)
remove_role(read_role,[(103,a)])
assert role_detail(a,person,'CUSTOMER')==a_buyer and role_detail(b,person,'CUSTOMER')==brow
explicit_profile(buyer,'CUSTOMER',a,403)
print('CUSTOMER_ROLE16_NATIVE_REAL_OWNER_REGISTRATION_ACTUAL_BUYER_MATCH_SCOPE_AND_ROLE_WITHDRAWAL_OK',flush=True)
(w/'customer-role16-witness.json').write_text(json.dumps({'person':person,'owner':owner,'buyer':buyer,'buyerA':buyer_a,
    'listing':lid,'foreign':foreign_source,'originalWinner':fixture['winner']}))
