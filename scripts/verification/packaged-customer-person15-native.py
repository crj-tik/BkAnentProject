"""仅本轮合成登记及原人档关联：不开放新角色/交易、楼盘和房屋归属。"""
import json,sys,time,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from datetime import datetime,timedelta,timezone
from urllib.parse import urlencode
from urllib import error,request

port,w=sys.argv[1:]
w=Path(w)
assert (w/'customer-person15-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_PERSON15' and port.isdecimal()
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
# 保留已真实完成的1.3原角色和业务，独立验证新登记；不扩大临时归档或其他业务权限。
codes=['customer.identity.attest.own','customer.identity.read.own','customer.temporary-buyer.verify.own','customer.temporary-buyer.read.own']
same=[(103,a),(105,b)]
def audit_effective(stage):
    # 仅正常合成管理 API 的已知角色赋予计数；不打印用户信息、授权原文或凭证。
    roles_by_id={r['id']:r for r in call('GET',roles,admin)}
    for label,uid in [('a',103),('b',105),('foreign',104)]:
        standing=call('GET',grants(uid),admin)
        for grant in standing:
            assert grant.get('validFrom') is None and grant.get('validUntil') is None
        for code in codes:
            active=[roles_by_id[g['roleId']] for g in standing if roles_by_id[g['roleId']]['active']
                    and code in roles_by_id[g['roleId']]['permissionCodes']]
            seed=sum(r['code']=='TP_BROKER' and r['id']==13 for r in active)
            dedicated=sum(r['code'] in ('CUSTOMER_PERSON15_QA','CUSTOMER_PERSON15_SCOPE_QA') for r in active)
            counts=(seed,dedicated,len(active)-seed-dedicated)
            print('CUSTOMER_PERSON15_NATIVE_API_GRANT_AUDIT',stage,label,code,*counts,flush=True)
            assert counts==(0,1,0) if stage=='after_grant' else counts==(0,0,0)
audit_effective('before')
normal=add_role('CUSTOMER_PERSON15_QA',codes,same)
other=add_role('CUSTOMER_PERSON15_SCOPE_QA',codes,[(104,foreign)])
audit_effective('after_grant')
route='/customers/registrations'
name='合成人员十五'
phone='+12025550155'
def ordinary(actor,key,role,label=name):
    return {'requestId':key,'roleCode':role,'mode':'ORDINARY','profile':{'profileType':role,'name':label,'mobile':phone}}
def request_attest(key,role,pid,seq,label=name):
    return {'requestId':key,'roleCode':role,'mode':'ATTEST','sourceProfileId':pid,
        'name':label,'documentNumber':doc(seq),'originalChecked':True}
def doc(seq):
    bare='99999919900101'+f'{seq:03d}'
    return bare+'10X98765432'[sum(int(n)*i for n,i in zip(bare,[7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2]))%11]
def register(actor,cmd,expect=200):
    result=call('POST',route,actor,cmd,expect)
    if expect==200:
        assert set(result)<= {'receiptId','roleCode','status','sourceProfileId','temporaryBuyerRef','recordedAt'}
        assert result['roleCode']==cmd['roleCode'] and str(uuid.UUID(result['receiptId']))==result['receiptId']
    return result
first=ordinary(a,'person15-a-owner','OWNER')
o1,o2=race(lambda:register(a,first),lambda:register(a,first))
assert o1==o2 and o1['status']=='ORDINARY_REGISTERED'
owner=o1['sourceProfileId']
register(a,{**first,'profile':{**first['profile'],'name':'合成变更'}},409)
buyer_receipt=register(b,ordinary(b,'person15-b-buyer','CUSTOMER'))
buyer=buyer_receipt['sourceProfileId']
foreign_source=register(foreign,ordinary(foreign,'person15-foreign','CUSTOMER'))['sourceProfileId']
distinct=register(a,ordinary(a,'person15-other-name','CUSTOMER','合成另一人员十五'))['sourceProfileId']
assert len({owner,buyer,foreign_source,distinct})==4
t={'requestId':'person15-temp','roleCode':'CUSTOMER','mode':'TEMPORARY','name':name,'telephone':phone,'originalChecked':True}
t1,t2=race(lambda:register(a,t),lambda:register(a,t))
assert t1==t2 and t1['status']=='TEMPORARY_CONTACT_CHECKED'
btemp=register(b,t)
assert btemp['temporaryBuyerRef']!=t1['temporaryBuyerRef']
register(a,{**t,'name':'合成另一人员十五'},409)
register(a,{**t,'roleCode':'OWNER'},400)
call('GET',base_temp+'/'+t1['temporaryBuyerRef'],b,expect=403)
print('CUSTOMER_PERSON15_NATIVE_REAL_ORDINARY_AND_TEMPORARY_REQUEST_REPLAY_DISTINCT_SCOPE_OK',flush=True)
old_owner=call('GET',f'/customers/{owner}',a);old_buyer=call('GET',f'/customers/{buyer}',b)
cmd_a=request_attest('person15-check-a','OWNER',owner,151)
cmd_b=request_attest('person15-check-b','CUSTOMER',buyer,151)
r1,r2=race(lambda:register(a,cmd_a),lambda:register(b,cmd_b))
assert sorted([r1['status'],r2['status']])==['IDENTITY_ARCHIVED','IDENTITY_CONFIRMED']
assert register(a,cmd_a)==r1 and register(b,cmd_b)==r2
register(b,{**cmd_b,'documentNumber':doc(152)},409)
register(b,request_attest('person15-other-source','OWNER',owner,151),403)
register(foreign,request_attest('person15-foreign-company','CUSTOMER',foreign_source,151),409)
register(a,request_attest('person15-name-mismatch','CUSTOMER',distinct,151,'合成另一人员十五'),409)
# 上一轮真实旧入口核验的无原公司档案，不能给不同经纪的本轮建档推测公司事实。
unknown=register(b,ordinary(b,'person15-unknown-ref','CUSTOMER','合成未知原公司旧档'))['sourceProfileId']
register(b,request_attest('person15-unknown-company','CUSTOMER',unknown,134,'合成未知原公司旧档'),409)
assert call('GET',f'/customers/{owner}',a)==old_owner and call('GET',f'/customers/{buyer}',b)==old_buyer
call('GET',f'/customers/{owner}',b,expect=403);call('GET',f'/customers/{buyer}',a,expect=403)
# 新身份关联不能替换旧签约证据：旧接口只返回原源实际证明，未核证源仍不能作现行交易凭据。
winner,loser,loser_actor,loser_role=(owner,buyer,b,'CUSTOMER') if r1['status']=='IDENTITY_CONFIRMED' else (buyer,owner,a,'OWNER')
assert call('GET',f'/customers/{winner}/identity-attestation',a if winner==owner else b)['status']=='DOCUMENT_CHECK_RECORDED'
assert call('GET',f'/customers/{loser}/identity-attestation',loser_actor)['status']=='NOT_CHECKED'
call('POST',f'/customers/{loser}/identity-attestation',loser_actor,{'documentName':name,'documentNumber':doc(153),'originalChecked':True},409)
second_archive=register(loser_actor,request_attest('person15-existing-identity',loser_role,loser,151))
assert second_archive['status']=='IDENTITY_ARCHIVED'
assert second_archive['sourceProfileId']==loser
print('CUSTOMER_PERSON15_NATIVE_REAL_ONE_PERSON_PROOF_BUYER_OWNER_ARCHIVE_EXACT_SCOPE_HISTORY_OK',flush=True)
remove_role(other,[(104,foreign)]);remove_role(normal,same)
audit_effective('after_revoke')
register(a,cmd_a,403);register(b,cmd_b,403);register(a,t,403)
# 普通业务基线不因证件操作权限撤回而丢失。
assert call('GET',f'/customers/{owner}',a)==old_owner and call('GET',f'/customers/{buyer}',b)==old_buyer
(w/'customer-person15-witness.json').write_text(json.dumps({'owner':owner,'buyer':buyer,'winner':winner,'loser':loser,
    'foreign':foreign_source,'distinct':distinct,'unknown':unknown,'aTemp':t1['temporaryBuyerRef'],'bTemp':btemp['temporaryBuyerRef']}))
print('CUSTOMER_PERSON15_NATIVE_REAL_CURRENT_ROLE_REVOCATION_RECEIPT_NO_NEW_OPERATION_OK',flush=True)
