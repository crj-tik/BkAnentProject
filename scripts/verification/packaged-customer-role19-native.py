"""独占合成房源实际共享资料合法读写；不连接生产。"""
import json,sys,time,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from urllib import error,request
port,w=sys.argv[1:];w=Path(w)
assert (w/'customer-role19-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_ROLE19' and port.isdecimal()
base='http://127.0.0.1:'+port
browser=request.build_opener(request.ProxyHandler({}))
def raw(method,path,token,body=None):
    headers={'Authorization':'Bearer '+token} if token else {}
    if body is not None: headers['Content-Type']='application/json'
    r=request.Request(base+path,None if body is None else json.dumps(body,ensure_ascii=False).encode(),headers,method=method)
    try:
        with browser.open(r,timeout=22) as response: return response.status,json.load(response)
    except error.HTTPError as response:
        try:return response.code,json.load(response)
        except ValueError:return response.code,{}
def result(v):
    if isinstance(v,dict) and 'success' in v:
        assert v['success'] is True,v.get('code')
        return v['data']
    return v
def call(method,path,token=None,body=None,expect=200):
    status,v=raw(method,path,token,body)
    assert status==expect,('真实合成业务',method,path.split('?')[0],status,v.get('code') if isinstance(v,dict) else None)
    return result(v) if status==200 else v
def login(who):
    return call('POST','/auth/login',body={'username':who,'password':(w/'pass').read_text().strip()})['accessToken']
admin,a,b,peer=map(login,('pilot-admin','pilot-agent','pilot-buyer','pilot-other'))
f=json.loads((w/'customer-role17-witness.json').read_text())
first,second,third=map(int,(f['first'],f['second'],f['third']))
def path(lid):return f'/customers/listings/{lid}/shared-owner-contact'
def read(t,lid):
    r=call('GET',path(lid),t)
    assert set(r)=={'listingId','bindingRef','personVersion','verifiedName','contactStatus','mobile','wechatNo','canCorrect','myListings'}
    assert r['listingId']==str(lid) and len(r['bindingRef'])==64 and int(r['personVersion'])>=1
    assert all(set(l)=={'listingId','version','title','status'} for l in r['myListings'])
    return r
def command(r,key,mobile,wechat):
    return {'requestId':key,'expectedPersonVersion':r['personVersion'],'bindingRef':r['bindingRef'],'mobile':mobile,'wechatNo':wechat}
def correct(t,lid,cmd,expect=200):
    return call('PUT',path(lid),t,cmd,expect)
def receipt(r,cmd,lid):
    assert r['requestId']==cmd['requestId'] and r['listingId']==str(lid) and r['bindingRef']==cmd['bindingRef']
    assert r['priorPersonVersion']==cmd['expectedPersonVersion'] and int(r['personVersion'])==int(cmd['expectedPersonVersion'])+1
    assert r['recordedAt'].endswith('Z')
def marker(s): print('CUSTOMER_ROLE19_NATIVE_REAL_'+s+'_OK',flush=True)
roles='/auth/authorization/roles'
def grants(uid):return f'/auth/authorization/users/{uid}/roles'
def me(t):return call('GET','/auth/me',t)
users=[(103,a),(105,b),(101,admin)]
old={uid:call('GET',grants(uid),admin) for uid,t in users}
def role(code,codes):return {'code':code,'name':'本轮合成授权','description':'仅独占正常测试','roleType':'JOB','active':True,'assignable':True,'permissionCodes':codes}
own='customer.owner.contact.update.own';allop='customer.owner.contact.update.all'
def addrole(uid,t,rid):
    prior=me(t)['permissionRevision']
    evt=call('PUT',grants(uid),admin,{'grants':old[uid]+[{'roleId':rid,'validFrom':None,'validUntil':None}]})
    assert evt['targetId']==uid and any(v['userId']==uid and v['permissionRevision']>prior for v in evt['versions'])
def restore(uid,t):
    prior=me(t)['permissionRevision']
    evt=call('PUT',grants(uid),admin,{'grants':old[uid]})
    assert evt['targetId']==uid and any(v['userId']==uid and v['permissionRevision']>prior for v in evt['versions'])
    assert sorted(x['roleId'] for x in call('GET',grants(uid),admin))==sorted(x['roleId'] for x in old[uid])
av,bv=read(a,second),read(b,first)
for rv in (av,bv):
    assert rv['verifiedName']=='合成十七原业主同一自然人' and rv['contactStatus']=='UNCONFIRMED'
    assert rv['mobile'] is None and rv['wechatNo'] is None and rv['canCorrect'] is False
assert av['personVersion']==bv['personVersion'] and av['bindingRef']!=bv['bindingRef']
assert second in [int(x['listingId']) for x in av['myListings']] and first not in [int(x['listingId']) for x in av['myListings']]
assert first in [int(x['listingId']) for x in bv['myListings']] and second not in [int(x['listingId']) for x in bv['myListings']]
call('GET',f'/customers/{f["ownerB"]}?profileType=OWNER',a,expect=403)
# 原业务角色源仍独立，关联房源的共享联系人不意味着可读其他经纪的买方资料。
buyer=json.loads((w/'customer-role18-witness.json').read_text())['ba']
call('GET',f'/customers/{buyer}?profileType=CUSTOMER',b,expect=403)
call('GET',path(second),peer,expect=403)
correct(a,second,command(av,'role19-ungranted','+12025550195',None),403)
marker('SAME_PERSON_DISTINCT_SOURCE_PROJECTION_UNKNOWN_CONTACT_WITHOUT_GRANT')
d=role('CUSTOMER_ROLE19_OWN_QA',[own]);rid=call('POST',roles,admin,d)['targetId']
for uid,t in users[:2]:addrole(uid,t,rid)
av,bv=read(a,second),read(b,first)
assert av['canCorrect'] and bv['canCorrect']
cmd=command(av,'role19-a','+12025550195','合成共享联系一')
r=correct(a,second,cmd);receipt(r,cmd,second)
assert correct(a,second,cmd)==r
# 原版本冲突不产生新写；下一位确有当前经办权限时显式确认新版本。
correct(b,first,command(bv,'role19-stale','+12025550196',None),409)
now=read(b,first);assert now['personVersion']==r['personVersion'] and now['mobile']==cmd['mobile']
old_version=now['personVersion']
cmd2=command(now,'role19-b','+12025550196',None)
r2=correct(b,first,cmd2);receipt(r2,cmd2,first)
assert read(a,second)['mobile']==cmd2['mobile']
# 禁止把姓名改写混入共享联系确认；权限仍按实际原对象。
bad={**command(read(a,second),'role19-name','+12025550197',None),'name':'合成非证件姓名'}
correct(a,second,bad,400)
thirdread=read(b,third)
correct(b,third,{**command(thirdread,'role19-mismatched-object','+12025550197',None),'bindingRef':bv['bindingRef']},409)
marker('EXACT_CURRENT_VERSION_ORIGINAL_RECEIPT_STALE_BINDING_AND_FORMAL_NAME_IMMUTABLE')
barrier=Barrier(2)
def parallel(t,lid,key,value):
    c=command(read(t,lid),key,value,None);barrier.wait(timeout=10)
    s,v=raw('PUT',path(lid),t,c)
    if s==200:receipt(result(v),c,lid)
    return s
with ThreadPoolExecutor(max_workers=2) as pool:
    x=pool.submit(parallel,a,second,'role19-race-a','+12025550197')
    y=pool.submit(parallel,b,first,'role19-race-b','+12025550198')
    assert sorted([x.result(timeout=40),y.result(timeout=40)])==[200,409]
now=read(a,second);assert now['personVersion']==read(b,first)['personVersion']
# 独立正式自然人可以与此前资料有相同联系电话，绝不触发身份合并。
thirdread=read(b,third);different=command(thirdread,'role19-third',now['mobile'],None)
receipt(correct(b,third,different),different,third)
assert read(b,third)['mobile']==now['mobile']
marker('CONCURRENT_TWO_ACTUAL_BROKERS_ONE_VERSION_AND_NONUNIQUE_CONTACT')
# 复用真实组织成员入口取得合成管理人的当前公司范围。角色名并非写授权。
# 已生效 PLATFORM_ADMIN 的角色清单不得走普通替换接口；沿既有专属角色权限正常配置。
admin_roles=[r for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']
assert len(admin_roles)==1
ar=admin_roles[0];prior_permissions=sorted(ar['permissionCodes'])
assert prior_permissions==['auth.roles.manage','auth.users.manage']
admin_path=roles+'/platform-administrator/permissions'
def configure_admin(codes):
    revision=me(admin)['permissionRevision']
    change=call('PUT',admin_path,admin,{'permissionCodes':codes})
    assert change['targetId']==ar['id'] and any(v['userId']==101 and v['permissionRevision']>revision for v in change['versions'])
    actual=me(admin)
    assert actual['permissionRevision']>revision
    assert [sorted(r['permissionCodes']) for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']==[sorted(codes)]
configure_admin(prior_permissions+['customer.read.all'])
org='/auth/authorization/organizations'
rootmem=f'{org}/50/members';dept=f'{org}/81/members'
assert len([m for m in call('GET',rootmem,admin) if m['userId']==101 and m['primary'] and m['effective']])==1
assert not [m for m in call('GET',dept,admin) if m['userId']==101 and m['effective']]
call('DELETE',rootmem+'/101',admin);call('POST',dept,admin,{'userId':101,'primary':True})
mv=read(admin,first);assert not mv['canCorrect'] and not mv['myListings']
correct(admin,first,command(mv,'role19-readall-only','+12025550199',None),403)
configure_admin(prior_permissions+['customer.read.all',allop])
mv=read(admin,first);assert mv['canCorrect'] and not mv['myListings']
mc=command(mv,'role19-manager','+12025550194',None)
mr=correct(admin,first,mc);receipt(mr,mc,first)
assert correct(admin,first,mc)==mr
configure_admin(prior_permissions)
correct(admin,first,mc,403)
# 根公司不是现行可新增成员的部门；不伪造根归属，保留该合成部门直至独占库清理。
assert len([m for m in call('GET',dept,admin) if m['userId']==101 and m['primary'] and m['effective']])==1
assert not [m for m in call('GET',rootmem,admin) if m['userId']==101 and m['effective']]
assert [sorted(r['permissionCodes']) for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']==[prior_permissions]
for uid,t in users[:2]:restore(uid,t)
correct(a,second,cmd,403)
assert not read(a,second)['canCorrect'] and read(b,first)['mobile']==mc['mobile']
call('PUT',roles+'/'+str(rid),admin,{**d,'permissionCodes':[]})
call('DELETE',roles+'/'+str(rid),admin)
marker('EXPLICIT_COMPANY_ALL_READ_NOT_WRITE_CURRENT_PERMISSION_WITHDRAWAL_AND_ORIGINAL_RECEIPT')
(w/'customer-role19-witness.json').write_text(json.dumps({'first':first,'second':second,'third':third,'ownerA':f['ownerA'],'ownerB':f['ownerB'],'ownerC':f['ownerC']}))
