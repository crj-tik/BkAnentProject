"""独占合成已核实项目，通过实际现行授权管理入口转交；无生产调用。"""
import json,sys,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from urllib import error,request
port,w=sys.argv[1:];w=Path(w)
assert port.isdecimal() and (w/'customer-role110-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_ROLE110'
base='http://127.0.0.1:'+port
browser=request.build_opener(request.ProxyHandler({}))
def raw(method,path,token=None,body=None):
    headers={'Authorization':'Bearer '+token} if token else {}
    if body is not None:headers['Content-Type']='application/json'
    r=request.Request(base+path,None if body is None else json.dumps(body,ensure_ascii=False).encode(),headers,method=method)
    try:
        with browser.open(r,timeout=24) as response:return response.status,json.load(response)
    except error.HTTPError as response:
        try:return response.code,json.load(response)
        except ValueError:return response.code,{}
def unwrap(v):
    if isinstance(v,dict) and 'success' in v:
        assert v['success'] is True,v.get('code')
        return v['data']
    return v
def call(method,path,token=None,body=None,expect=200):
    code,v=raw(method,path,token,body)
    assert code==expect,('真实合成业务',method,path.split('?')[0],code,v.get('code') if isinstance(v,dict) else None)
    return unwrap(v) if code==200 else v
def login(u):return call('POST','/auth/login',body={'username':u,'password':(w/'pass').read_text().strip()})['accessToken']
admin,a,b,foreign=map(login,('pilot-admin','pilot-agent','pilot-buyer','pilot-other'))
f=json.loads((w/'customer-role18-witness.json').read_text())
root='/customers/buyer-project-relations';roles='/auth/authorization/roles'
def path(rel):return root+'/'+rel
def get(t,rel):return call('GET',path(rel),t)
def ownlist(t,source=None):return call('GET',root+('' if source is None else f'?sourceProfileId={source}'),t)
def command(r,key,target):
    return {'requestId':key,'expectedRelationVersion':r['relationVersion'],'bindingRef':r['bindingRef'],'targetUserId':str(target)}
def transfer(t,rel,cmd,expect=200):return call('PUT',path(rel)+'/transfer',t,cmd,expect)
def me(t):return call('GET','/auth/me',t)
def grants(uid):return f'/auth/authorization/users/{uid}/roles'
def marker(text):print('CUSTOMER_ROLE110_NATIVE_REAL_'+text+'_OK',flush=True)
def exact_view(r):
    assert set(r)=={'relationId','projectKey','firstListingId','firstActor','firstBroker','firstStore','currentActor','currentBroker','relationVersion','bindingRef','canTransfer'}
    assert all(isinstance(r[key],str) and r[key].isdecimal() for key in ('relationId','firstListingId','firstActor','firstBroker','firstStore','currentActor','currentBroker','relationVersion'))
    assert len(r['projectKey'])==len(r['bindingRef'])==64
def verify_receipt(v,cmd,rel,old,new):
    assert v['relationId']==rel and v['requestId']==cmd['requestId'] and v['bindingRef']==cmd['bindingRef']
    assert v['priorRelationVersion']==cmd['expectedRelationVersion'] and int(v['relationVersion'])==int(v['priorRelationVersion'])+1
    assert v['previousActor']==str(old) and v['newActor']==str(new)
    assert len(v['resultingBindingRef'])==64 and v['recordedAt'].endswith('Z')
rights='customer.buyer.project.transfer';read_all='customer.read.all'
users={103:(a,int(f['ba'])),105:(b,int(f['bb']))}
# 已有真实同一自然人的有效项目首位：1.8另一个项目的并发首位归任一方，至少一方同原源具有两个真实楼盘。
entries={uid:ownlist(t,source) for uid,(t,source) in users.items()}
eligible=[uid for uid,rows in entries.items() if len(rows)>=2]
assert len(eligible)==1,('同源双项目真实数量',len(eligible))
former=eligible[0];receiver=105 if former==103 else 103
old,source=users[former];new,newsource=users[receiver]
initial,other=entries[former][:2];exact_view(initial);exact_view(other)
rel=initial['relationId'];otherrel=other['relationId']
assert rel!=otherrel and initial['projectKey']!=other['projectKey']
assert initial['firstActor']==initial['currentActor']==str(former)
# 1.3 真实成员管理已把两经纪从职能部门81转入合成门店881；不以管理员部门推猜原店。
members=call('GET','/auth/authorization/organizations/881/members',admin)
assert sorted(m['userId'] for m in members if m['userId'] in users and m['primary'] and m['effective'])==[103,105]
assert initial['firstStore']==other['firstStore']=='881',('实际首位原店匹配',initial['firstStore']=='881',other['firstStore']=='881')
assert initial['relationVersion']==other['relationVersion']=='1' and not initial['canTransfer']
assert not any(x['relationId']==rel for x in ownlist(new))
call('GET',path(rel),foreign,expect=403)
transfer(old,rel,command(initial,'role110-ungranted',receiver),403)
marker('EXACT_TWO_REAL_PROJECTS_SAME_SOURCE_CURRENT_OWN_AND_UNGRANTED_DENIED')

# 合成管理员已经在1.9通过现行成员管理取得真实公司部门范围；原权限集已实际恢复。
assert len([m for m in call('GET','/auth/authorization/organizations/81/members',admin)
            if m['userId']==101 and m['primary'] and m['effective']])==1
admin_roles=[r for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']
assert len(admin_roles)==1
ar=admin_roles[0];prior=sorted(ar['permissionCodes'])
assert prior==['auth.roles.manage','auth.users.manage']
admin_path=roles+'/platform-administrator/permissions'
def configure_admin(codes):
    revision=me(admin)['permissionRevision']
    changed=call('PUT',admin_path,admin,{'permissionCodes':codes})
    assert changed['targetId']==ar['id'] and any(x['userId']==101 and x['permissionRevision']>revision for x in changed['versions'])
    assert me(admin)['permissionRevision']>revision
    assert [sorted(r['permissionCodes']) for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']==[sorted(codes)]
configure_admin(prior+[read_all])
assert not get(admin,rel)['canTransfer']
transfer(admin,rel,command(initial,'role110-readall-only',receiver),403)
configure_admin(prior+[read_all,rights])
admin_view=get(admin,rel);assert admin_view['canTransfer'] and admin_view['bindingRef']==initial['bindingRef']
assert rel in [r['relationId'] for r in ownlist(admin,source)]

# 目标必须有真实当前买方办理能力；只通过现行角色操作建立独占合成有效承接资格。
old_roles={uid:call('GET',grants(uid),admin) for uid in users}
roledef={'code':'CUSTOMER_ROLE110_TARGET_QA','name':'合成项目接手资格','description':'仅独占验收','roleType':'JOB','active':True,'assignable':True,'permissionCodes':['customer.inquiry.write.own']}
rid=call('POST',roles,admin,roledef)['targetId']
def assign(uid,desired):
    t,_=users[uid];prior_rev=me(t)['permissionRevision']
    changed=call('PUT',grants(uid),admin,{'grants':desired})
    assert changed['targetId']==uid and any(x['userId']==uid and x['permissionRevision']>prior_rev for x in changed['versions'])
    assert me(t)['permissionRevision']>prior_rev
def append(role):return {'roleId':role,'validFrom':None,'validUntil':None}
for uid in users:assign(uid,old_roles[uid]+[append(rid)])
# 不同公司/原店真实人员及无经纪身份管理员均不能被指定承接。
transfer(admin,rel,command(admin_view,'role110-invalid-target-foreign',104),403)
transfer(admin,rel,command(admin_view,'role110-invalid-target-nonbroker',101),403)
wrong=command(admin_view,'role110-wrong-version',receiver);wrong['expectedRelationVersion']='2'
transfer(admin,rel,wrong,409)
wrong=command(admin_view,'role110-wrong-binding',receiver);wrong['bindingRef']=other['bindingRef']
transfer(admin,rel,wrong,409)

barrier=Barrier(2)
def parallel(key):
    c=command(admin_view,key,receiver);barrier.wait(timeout=10)
    s,v=raw('PUT',path(rel)+'/transfer',admin,c)
    return s,unwrap(v) if s==200 else None,c
with ThreadPoolExecutor(max_workers=2) as pool:
    x=pool.submit(parallel,'role110-race-a');y=pool.submit(parallel,'role110-race-b')
    outcome=[x.result(timeout=40),y.result(timeout=40)]
assert sorted(v[0] for v in outcome)==[200,409]
_,receipt,accepted=next(v for v in outcome if v[0]==200)
verify_receipt(receipt,accepted,rel,former,receiver)
assert transfer(admin,rel,accepted)==receipt
transfer(admin,rel,command(admin_view,'role110-stale',receiver),409)
# 同一原键不同目标不可复用，原回执不会成为另一关系命令。
changed={**accepted,'targetUserId':str(former)}
transfer(admin,rel,changed,409)
current=get(new,rel)
assert current['firstActor']==initial['firstActor'] and current['firstBroker']==initial['firstBroker']
assert current['firstStore']==initial['firstStore'] and current['currentActor']==str(receiver)
assert current['relationVersion']==receipt['relationVersion'] and current['bindingRef']==receipt['resultingBindingRef']
assert not current['canTransfer']
call('GET',path(rel),old,expect=403)
assert rel not in [r['relationId'] for r in ownlist(old,source)]
assert rel in [r['relationId'] for r in ownlist(new)]
assert get(old,otherrel)==other
# 旧原档和自己咨询仍真实合法，接手只获得具体项目关系，不获他人原档/咨询。
old_profile=call('GET',f'/customers/{source}?profileType=CUSTOMER',old)
assert int(old_profile['profile']['id'])==source if isinstance(old_profile.get('profile'),dict) else int(old_profile['id'])==source
call('GET',f'/customers/{source}?profileType=CUSTOMER',new,expect=403)
call('GET',f'/customers/{source}/inquiries',new,expect=403)
marker('CONCURRENT_EXACT_ONE_TRANSFER_ORIGINAL_RECEIPT_OLD_CURRENT_SCOPE_AND_OTHER_PROJECT_UNCHANGED')

configure_admin(prior)
transfer(admin,rel,accepted,403)
# 纯角色原则：现有非管理员经独立角色明确配置亦可操作；不以管理员名称或标识判断。
manage={**roledef,'code':'CUSTOMER_ROLE110_MANAGER_QA','name':'合成项目专属转交','permissionCodes':[rights,read_all]}
mrid=call('POST',roles,admin,manage)['targetId']
assign(receiver,old_roles[receiver]+[append(rid),append(mrid)])
nonadmin=get(new,rel);assert nonadmin['canTransfer'] and nonadmin['currentActor']==str(receiver)
cmd2=command(nonadmin,'role110-second-explicit-role',former);receipt2=transfer(new,rel,cmd2)
verify_receipt(receipt2,cmd2,rel,receiver,former)
assert transfer(new,rel,cmd2)==receipt2
assert get(old,rel)['relationVersion']=='3'
assign(receiver,old_roles[receiver]+[append(rid)])
transfer(new,rel,cmd2,403)
call('GET',path(rel),new,expect=403)
assert get(old,otherrel)==other
for uid in users:assign(uid,old_roles[uid])
for role,definition in ((rid,roledef),(mrid,manage)):
    call('PUT',roles+'/'+str(role),admin,{**definition,'permissionCodes':[]})
    call('DELETE',roles+'/'+str(role),admin)
assert [sorted(r['permissionCodes']) for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']==[prior]
marker('PURE_ROLE_NON_ADMIN_EXPLICIT_TRANSFER_CURRENT_REVOCATION_AND_ORIGINAL_SCOPE')
(w/'customer-role110-witness.json').write_text(json.dumps({'relation':int(rel),'other':int(otherrel),'former':former,'receiver':receiver,
    'source':source,'company':50,'store':881}))
