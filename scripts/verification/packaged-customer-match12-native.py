"""只运行独占本轮回环合法业务：实际客户、挂牌、匹配和现行角色维护，不造匹配产物。"""
import json,sys,time,uuid
from pathlib import Path
from urllib import error,request

port,w=sys.argv[1:]
w=Path(w)
assert (w/'customer-match12-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_MATCH12' and port.isdecimal()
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
body={'profileType':'CUSTOMER','name':'隔离合成买方','mobile':'00000007121','preferredArea':'匹配隔离甲区',
      'preferredLayout':'2室','budgetMin':100,'budgetMax':100}
# 先由真实原登录在机构部门建档：原买方公司凭证实际存在，尚无原店，不将它伪造为未知公司。
no_store=int(call('POST','/customers',a,body)['id'])
for actor in (103,105):
    moved=call('PUT',f'/auth/authorization/organizations/81/members/{actor}/organization',admin,{'targetOrgId':881})
    assert moved['userId']==actor and moved['orgId']==881 and str(uuid.UUID(moved['eventId']))==moved['eventId']
time.sleep(1.05)
buyer=int(call('POST','/customers',a,{**body,'mobile':'00000007122'})['id'])
owner=int(call('POST','/customers',a,{'profileType':'OWNER','name':'隔离合成卖方','mobile':'00000007123'})['id'])
# 本次实际匹配仍使用原本人已正式核验业主的真上架房源。
bare='99999919900101121'
document=bare+'10X98765432'[sum(int(n)*i for n,i in zip(bare,[7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2]))%11]
proof=call('POST',f'/customers/{owner}/identity-attestation',a,
    {'documentName':'隔离合成卖方','documentNumber':document,'originalChecked':True})
assert proof['status']=='DOCUMENT_CHECK_RECORDED' and proof['attestationId']
house=call('POST','/listings',a,{'ownerCustomerId':owner,'requestId':'match12-origin-register',
    'title':'匹配隔离甲区合成房源','address':'匹配隔离甲区合成地址','communityName':'匹配隔离甲区合成小区',
    'districtCode':'440106','layout':'2室','area':85,'totalPrice':100, 'projectName':'packaged-customer-match12-native合成项目','projectAddress':'packaged-customer-match12-native合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('match12-origin-register')})
lid=int(house['id']);ver=int(house['version'])
app_path=f'/listings/{lid}/listing-applications'
app=call('POST',app_path,a,{'requestId':'match12-origin-apply','expectedVersion':ver})
approved=call('POST',app_path+'/'+app['applicationId']+'/review',reviewer,
    {'requestId':'match12-origin-approved','expectedSubmittedVersion':ver,'decision':'APPROVE'})
assert approved['listingStatus']=='ON_SALE'
assert call('GET',f'/listings/{lid}',a)['status']=='ON_SALE'
def match(cid,token,expect=200):
    return call('GET',f'/customers/{cid}/matched-listings',token,expect=expect)
def expected(cid,token):
    rows=match(cid,token)
    assert len(rows)==1 and int(rows[0]['customerId'])==cid and int(rows[0]['listing']['id'])==lid
    assert rows[0]['matchScore']>=50 and rows[0]['matchReason']
    return rows
first=expected(buyer,a)
expected(no_store,a)
expected(70041,a) # 仅现有本人明确角色关系，不虚构公司证据。
match(owner,a,403)
match(buyer,b,403)
match(buyer,admin,403)
print('CUSTOMER_MATCH12_NATIVE_REAL_OWNER_MATCH_LISTING_SOURCE_PEER_ADMIN_AND_OWNER_ROLE_DENIED_OK',flush=True)
roles='/auth/authorization/roles'
def grants(uid):return f'/auth/authorization/users/{uid}/roles'
def normalized(rows):return sorted((r['roleId'],r.get('validFrom'),r.get('validUntil')) for r in rows)
before_b=me(b);before_f=me(foreign);before_admin=me(admin)
old_b=call('GET',grants(105),admin);old_f=call('GET',grants(104),admin)
assert normalized(old_b)==[(13,None,None)] and normalized(old_f)==[(14,None,None)]
definition={'code':'CUSTOMER_MATCH12_QA','name':'合成独立匹配权限','description':'仅本轮隔离',
    'roleType':'JOB','active':True,'assignable':True,'permissionCodes':['customer.read.all']}
made=call('POST',roles,admin,definition)
rid=made['targetId'];assert type(rid) is int and rid>0;event(made,rid)
def current_role(codes):
    exact=[r for r in call('GET',roles,admin) if r['id']==rid]
    assert len(exact)==1 and sorted(exact[0]['permissionCodes'])==sorted(codes)
def current_version(result,token,uid,before):
    versions=[v for v in result['versions'] if v['userId']==uid]
    now=me(token)
    assert len(versions)==1 and now['permissionRevision']==versions[0]['permissionRevision']>before['permissionRevision']
    return now
current_role(['customer.read.all'])
grant_b=event(call('PUT',grants(105),admin,{'grants':old_b+[{'roleId':rid,'validFrom':None,'validUntil':None}]}),105)
read_granted=current_version(grant_b,b,105,before_b)
assert int(call('GET',f'/customers/{buyer}',b)['profile']['id'])==buyer
match(buyer,b,403)
# 只在合成测试角色上将档案全读换成明确匹配权限，不给实际角色或其他动作增权。
updated=event(call('PUT',roles+'/'+str(rid),admin,{**definition,'permissionCodes':['customer.match.all']}),rid)
b_granted=current_version(updated,b,105,read_granted);assert b_granted['businessAdmin'] is False
current_role(['customer.match.all'])
assert expected(buyer,b)==first
expected(no_store,b)
match(70041,b,503) # 未知原公司不能以现任门店猜。
call('GET',f'/customers/{buyer}',b,expect=403)
call('PUT',f'/customers/{buyer}',b,body,expect=403)
# 既有对照fixture其他公司身份：即使明确配置本项受限码也不能匹配本公司原档。
grant_f=event(call('PUT',grants(104),admin,{'grants':old_f+[{'roleId':rid,'validFrom':None,'validUntil':None}]}),104)
f_granted=current_version(grant_f,foreign,104,before_f)
match(buyer,foreign,403);match(no_store,foreign,403)
f_return=event(call('PUT',grants(104),admin,{'grants':old_f}),104)
current_version(f_return,foreign,104,f_granted)
assert normalized(call('GET',grants(104),admin))==normalized(old_f)
b_return=event(call('PUT',grants(105),admin,{'grants':old_b}),105)
current_version(b_return,b,105,b_granted)
assert normalized(call('GET',grants(105),admin))==normalized(old_b)
match(buyer,b,403)
event(call('PUT',roles+'/'+str(rid),admin,{**definition,'permissionCodes':[]}),rid)
event(call('DELETE',roles+'/'+str(rid),admin),rid)
print('CUSTOMER_MATCH12_NATIVE_REAL_EXACT_NON_ADMIN_ROLE_NOT_PROFILE_READ_COMPANY_UNKNOWN_AND_REVOCATION_OK',flush=True)
# 实际管理身份无码拒；明确配置本项允许同公司，撤回同一有效登录拒，原管理权完全恢复。
admin_roles=[r for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']
assert len(admin_roles)==1
ar=admin_roles[0];prior=sorted(ar['permissionCodes'])
assert prior==['auth.roles.manage','auth.users.manage']
admin_role_path=roles+'/platform-administrator/permissions'
admin_grant=event(call('PUT',admin_role_path,admin,{'permissionCodes':prior+['customer.match.all']}),ar['id'])
ag=current_version(admin_grant,admin,101,before_admin)
# 初始平台管理员直挂公司根节点，Auth 不签出该形态的业务公司范围；明确匹配权限也不能替代真实范围。
match(buyer,admin,503)
match(no_store,admin,503)
organization='/auth/authorization/organizations'
root_members=f'{organization}/50/members'
department_members=f'{organization}/81/members'
assert len([m for m in call('GET',root_members,admin) if m['userId']==101 and m['primary'] and m['effective']])==1
assert not [m for m in call('GET',department_members,admin) if m['userId']==101]
ended=call('DELETE',root_members+'/101',admin)
assert ended['userId']==101 and ended['orgId']==50 and str(uuid.UUID(ended['eventId']))==ended['eventId']
after_end=me(admin)
assert after_end['permissionRevision']==ended['permissionRevision']>ag['permissionRevision']
assert not [m for m in call('GET',root_members,admin) if m['userId']==101 and m['effective']]
# 仅独占合成管理人员，走现有正常成员配置取得实际同公司部门，不借身份、猜范围或新增权限。
added=call('POST',department_members,admin,{'userId':101,'primary':True})
assert added['userId']==101 and added['orgId']==81 and str(uuid.UUID(added['eventId']))==added['eventId']
ag=me(admin)
assert ag['permissionRevision']==added['permissionRevision']>after_end['permissionRevision']
assert ag['businessAdmin'] is True
assert len([m for m in call('GET',department_members,admin) if m['userId']==101 and m['primary'] and m['effective']])==1
assert expected(buyer,admin)==first
print('CUSTOMER_MATCH12_NATIVE_REAL_ADMIN_WITHOUT_COMPANY_DENIED_AND_EXACT_DEPARTMENT_SCOPE_GRANTED_OK',flush=True)
expected(no_store,admin)
match(70041,admin,503)
admin_return=event(call('PUT',admin_role_path,admin,{'permissionCodes':prior}),ar['id'])
current_version(admin_return,admin,101,ag)
assert [sorted(r['permissionCodes']) for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']==[prior]
match(buyer,admin,403)
assert expected(buyer,a)==first
(w/'customer-match12-witness.json').write_text(json.dumps({'buyer':buyer,'noStore':no_store,'owner':owner,'listing':lid}))
print('CUSTOMER_MATCH12_NATIVE_REAL_ADMIN_EXPLICIT_ONLY_CURRENT_MATCH_RESULT_AND_REVOKED_OK',flush=True)
