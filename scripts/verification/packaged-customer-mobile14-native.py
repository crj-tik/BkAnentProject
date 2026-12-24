"""仅本轮独占真实管理入口和合成客户/业主非唯一号码。"""
import json,sys,time,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from urllib import error,request

port,w=sys.argv[1:]
w=Path(w)
assert (w/'customer-mobile14-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_MOBILE14' and port.isdecimal()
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
roles='/auth/authorization/roles'
role=[r for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']
assert len(role)==1 and sorted(role[0]['permissionCodes'])==['auth.roles.manage','auth.users.manage']
ar=role[0];prior=sorted(ar['permissionCodes'])
role_path=roles+'/platform-administrator/permissions'
def read_mobile(uid,token=admin,expect=200):
    return call('GET',f'/auth/authorization/users/{uid}/broker-mobile',token,expect=expect)
def bind(uid,broker,mobile=None,token=admin,expect=200):
    data={'brokerId':broker}
    if mobile is not None:data['mobile']=mobile
    return call('PUT',f'/auth/authorization/users/{uid}/broker-identity',token,data,expect)
read_mobile(103,expect=403)
rev0=me(admin)['permissionRevision']
grant=event(call('PUT',role_path,admin,{'permissionCodes':prior+['auth.business-identity.manage']}),ar['id'])
assert me(admin)['permissionRevision']>rev0
assert read_mobile(103)['brokerId']==401 and read_mobile(103).get('mobile') is None
assert read_mobile(105)['brokerId']==403 and read_mobile(105).get('mobile') is None
read_mobile(103,a,403)
bind(103,401,'+12025550141',token=a,expect=403)
bind(102,8102,expect=400)
bind(102,8102,'not-a-number',expect=400)
def changed(uid,broker,number=None):
    r=bind(uid,broker,number)
    assert r['userId']==uid and r['brokerId']==broker and str(uuid.UUID(r['eventId']))==r['eventId']
    return r
first=changed(103,401,'+1 (202) 555-0141')
assert read_mobile(103)['mobile']=='+12025550141'
assert bind(103,401,'+12025550141')['eventId'] is None
# 同一真实 UCID 经纪编号替换与真实同公司组织调店保留号码。
changed(103,449)
assert read_mobile(103)['mobile']=='+12025550141'
changed(103,401)
for start,end in ((81,881),(881,882)):
    mv=call('PUT',f'/auth/authorization/organizations/{start}/members/103/organization',admin,{'targetOrgId':end})
    assert mv['userId']==103 and mv['orgId']==end
    assert read_mobile(103)['mobile']=='+12025550141'
changed(103,401,'+12025550142')
assert read_mobile(103)['mobile']=='+12025550142'
assert me(a)['userId']==103 and 'mobile' not in me(a)
print('CUSTOMER_MOBILE14_NATIVE_REAL_CURRENT_LEGACY_MISSING_EXPLICIT_REGISTER_NORMALIZE_REASSIGN_STORE_KEEP_OK',flush=True)
# 原无手机号的合成经纪身份明确解绑，无猜测历史；两名无当前经纪身份用户竞争同一规范号。
changed(105,None)
assert read_mobile(105).get('mobile') is None and read_mobile(105).get('brokerId') is None
def race(uid,broker,number,barrier):
    barrier.wait(timeout=8)
    return raw('PUT',f'/auth/authorization/users/{uid}/broker-identity',admin,{'brokerId':broker,'mobile':number})
barrier=Barrier(2)
with ThreadPoolExecutor(max_workers=2) as pool:
    r1=pool.submit(race,102,8102,'+1 202-555-0143',barrier)
    r2=pool.submit(race,105,8105,'+12025550143',barrier)
    p1,p2=r1.result(timeout=30),r2.result(timeout=30)
assert sorted([p1[0],p2[0]])==[200,409]
win,lose,lose_broker=(102,105,8105) if p1[0]==200 else (105,102,8102)
assert read_mobile(win)['mobile']=='+12025550143' and read_mobile(lose).get('brokerId') is None
changed(win,None)
assert read_mobile(win).get('mobile') is None
bind(win,8102 if win==102 else 8105,expect=400)
changed(lose,lose_broker,'+12025550143')
assert read_mobile(lose)['mobile']=='+12025550143'
print('CUSTOMER_MOBILE14_NATIVE_REAL_NEW_BIND_REQUIRED_CONCURRENT_UNIQUE_ACTUAL_UNBIND_RELEASE_REBIND_OK',flush=True)
# 客户、两个业主仍可依法使用相同明确合成号码，不推导同一身份，不新增身份证核验。
ids=[]
for role,label in (('CUSTOMER','合成买方'),('OWNER','合成业主甲'),('OWNER','合成业主乙')):
    ids.append(call('POST','/customers',a,{'profileType':role,'name':label,'mobile':'+12025550149'})['id'])
assert len(set(ids))==3
for pid in ids:assert call('GET',f'/customers/{pid}',a)['profile']['id']==pid
returned=event(call('PUT',role_path,admin,{'permissionCodes':prior}),ar['id'])
assert [sorted(r['permissionCodes']) for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']==[prior]
read_mobile(103,expect=403)
bind(103,401,'+12025550148',expect=403)
assert me(login('pilot-agent'))['userId']==103
print('CUSTOMER_MOBILE14_NATIVE_REAL_CUSTOMER_OWNER_PHONE_REPEAT_USERNAME_LOGIN_ROLE_REVOKE_OK',flush=True)
