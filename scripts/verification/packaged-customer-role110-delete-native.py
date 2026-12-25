"""独占合成真实旧原档软删，只核独立已分配项目不受无关原档生命周期影响。"""
import json,sys
from pathlib import Path
from urllib import error,request
port,w=sys.argv[1:];w=Path(w)
assert port.isdecimal() and (w/'customer-role110-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_ROLE110'
fixture=json.loads((w/'customer-role110-witness.json').read_text())
base='http://127.0.0.1:'+port;browser=request.build_opener(request.ProxyHandler({}))
def call(method,path,token=None,body=None,expect=200):
    headers={'Authorization':'Bearer '+token} if token else {}
    if body is not None:headers['Content-Type']='application/json'
    req=request.Request(base+path,None if body is None else json.dumps(body,ensure_ascii=False).encode(),headers,method=method)
    try:
        with browser.open(req,timeout=24) as r:status=r.status;v=json.load(r)
    except error.HTTPError as r:
        status=r.code
        try:v=json.load(r)
        except ValueError:v={}
    assert status==expect,('实际合成原档软删范围',method,path.split('?')[0],status,v.get('code') if isinstance(v,dict) else None)
    if status!=200:return v
    if isinstance(v,dict) and 'success' in v:
        assert v['success'] is True,v.get('code')
        return v['data']
    return v
def login(u):return call('POST','/auth/login',body={'username':u,'password':(w/'pass').read_text().strip()})['accessToken']
admin=login('pilot-admin')
first,second=fixture['former'],fixture['receiver']
users={103:login('pilot-agent'),105:login('pilot-buyer')}
former,receiver=users[first],users[second];source=fixture['source'];rel=str(fixture['relation']);other=str(fixture['other'])
roles='/auth/authorization/roles';admin_path=roles+'/platform-administrator/permissions'
def grants(uid):return f'/auth/authorization/users/{uid}/roles'
def me(t):return call('GET','/auth/me',t)
ar=[r for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']
assert len(ar)==1
ar=ar[0];prior=sorted(ar['permissionCodes']);assert prior==['auth.roles.manage','auth.users.manage']
def configure(codes):
    revision=me(admin)['permissionRevision']
    e=call('PUT',admin_path,admin,{'permissionCodes':codes})
    assert e['targetId']==ar['id'] and any(v['userId']==101 and v['permissionRevision']>revision for v in e['versions'])
    assert me(admin)['permissionRevision']>revision
    assert [sorted(r['permissionCodes']) for r in call('GET',roles,admin) if r['code']=='PLATFORM_ADMIN']==[sorted(codes)]
configure(prior+['customer.read.all','customer.buyer.project.transfer'])
old_roles={uid:call('GET',grants(uid),admin) for uid in users}
roledef={'code':'CUSTOMER_ROLE110_DELETE_QA','name':'合成项目原档生命周期核验','description':'仅独占正常验收','roleType':'JOB','active':True,'assignable':True,
         'permissionCodes':['customer.inquiry.write.own','customer.delete.own']}
rid=call('POST',roles,admin,roledef)['targetId']
for uid,t in users.items():
    rev=me(t)['permissionRevision']
    e=call('PUT',grants(uid),admin,{'grants':old_roles[uid]+[{'roleId':rid,'validFrom':None,'validUntil':None}]})
    assert any(v['userId']==uid and v['permissionRevision']>rev for v in e['versions'])
root='/customers/buyer-project-relations'
p=root+'/'+rel
initial=call('GET',p,admin);assert initial['relationVersion']=='3' and initial['currentActor']==str(first)
cmd={'requestId':'role110-actual-source-delete-transfer','expectedRelationVersion':initial['relationVersion'],
     'bindingRef':initial['bindingRef'],'targetUserId':str(second)}
receipt=call('PUT',p+'/transfer',admin,cmd);assert receipt['relationVersion']=='4' and receipt['newActor']==str(second)
before=call('GET',p,receiver);assert before['bindingRef']==receipt['resultingBindingRef'] and before['firstActor']==initial['firstActor']
# 这是原有真实业务权限下自身原档删除，不是转交产生的副作用，也不能把另一项目谎称已转。
call('GET',f'/customers/{source}?profileType=CUSTOMER',former)
call('DELETE',f'/customers/{source}',former)
call('GET',f'/customers/{source}?profileType=CUSTOMER',former,expect=403)
call('GET',f'/customers/{source}?profileType=CUSTOMER',receiver,expect=403)
assert call('GET',p,receiver)==before
assert rel in [x['relationId'] for x in call('GET',root,receiver)]
call('GET',root+'/'+other,admin,expect=403)
call('GET',p,former,expect=403)
assert call('PUT',p+'/transfer',admin,cmd)==receipt
configure(prior)
for uid,t in users.items():
    rev=me(t)['permissionRevision']
    e=call('PUT',grants(uid),admin,{'grants':old_roles[uid]})
    assert any(v['userId']==uid and v['permissionRevision']>rev for v in e['versions'])
call('PUT',roles+'/'+str(rid),admin,{**roledef,'permissionCodes':[]})
call('DELETE',roles+'/'+str(rid),admin)
call('PUT',p+'/transfer',admin,cmd,403)
assert call('GET',p,receiver)==before
print('CUSTOMER_ROLE110_NATIVE_REAL_AUTHORIZED_ORIGINAL_SOURCE_SOFT_DELETE_INDEPENDENT_RELATION_UNASSIGNED_DENIED_OK',flush=True)
