"""只允许当前隔离 MySQL 对账过程中验证旧/新 Auth 真正权限，无凭据写入业务日志。"""
import json
import os
from pathlib import Path
import sys
import time
from urllib import error, request

port, work, mode=sys.argv[1:]
w=Path(work)
assert (w/'ucid-cutover-isolated').is_file() and port.isdecimal() and 1024<int(port)<65536
manager='pilot-admin'
other='pilot-other'
policy='/auth/authorization/policy/role-only'
roles='/auth/authorization/roles'
base='http://127.0.0.1:'+port
proxy=request.build_opener(request.ProxyHandler({}))
state=w/'ucid-role-stdin'

def fixed_legacy_inventory():
    rows=[line.split('\t') for line in (w/'ucid-role-legacy-inventory.tsv').read_text().splitlines()]
    # 合成环境的两位管理员必须由旧库独立验证，拒绝按离线计划自动扩大授权名单。
    assert len(rows)==2 and all(len(r)==3 and r[0].isdecimal() and int(r[0])>0 for r in rows), '旧管理员合成清单形状不符'
    by_identity={(username,tenant):int(uid) for uid,username,tenant in rows}
    assert set(by_identity)=={('admin01','local-demo'),('pilot-admin','rehearsal')}, '旧管理员合成身份不符'
    bootstrap=by_identity[('admin01','local-demo')]
    assert by_identity[('pilot-admin','rehearsal')]==101 and bootstrap!=101, '旧管理员合成用户不符'
    return sorted((bootstrap,101)),bootstrap

def call(method,path,token=None,body=None,expected=200):
    header={'Authorization':'Bearer '+token} if token else {}
    if body is not None:header['Content-Type']='application/json'
    req=request.Request(base+path,json.dumps(body).encode() if body is not None else None,header,method=method)
    try:
        with proxy.open(req,timeout=20) as reply: code,data=reply.status,json.load(reply)
    except error.HTTPError as reply:
        code=reply.code
        data=None
    assert code==expected,(mode,method,path,code)
    if expected!=200:return
    if isinstance(data,dict) and 'success' in data:
        assert data['success'] is True,(mode,path,data.get('code'))
        return data['data']
    return data

def login(name):
    return call('POST','/auth/login',body={'username':name,'password':(w/'pass').read_text().strip()})['accessToken']

def wait_legacy_second(first_response_ns):
    # 旧 v1 对同一账号只以秒级到期时间区分同类令牌。同秒重登仍是已注销的原令牌。
    second_ns=1_000_000_000
    next_second=(first_response_ns//second_ns+1)*second_ns
    deadline=time.monotonic()+3
    while (remaining:=next_second-time.time_ns())>0:
        assert time.monotonic()<deadline, '隔离签发墙钟未进入下一秒'
        time.sleep(min(remaining/second_ns,.2))

def result(name):
    prefix='AUTH_ROLE_CUTOVER_RESULT '
    reports=[json.loads(line[len(prefix):]) for line in (w/name).read_text().splitlines() if line.startswith(prefix)]
    assert len(reports)==1,('唯一离线见证',name,len(reports))
    return reports[0]

if mode=='capture':
    fixed_legacy_inventory()
    print('UCID45_NATIVE_SQL_EXACT_TWO_EXISTING_LEGACY_ADMIN_FIXTURES_OK',flush=True)
    revoked=login(manager)
    issued_by=time.time_ns()
    call('POST','/auth/logout',revoked)
    call('GET','/auth/me',revoked,expected=401)
    wait_legacy_second(issued_by)
    a,b=map(login,(manager,other))
    assert a!=revoked, '新签发不得等于原已注销凭据'
    before=call('GET','/auth/me',a)
    call('GET','/auth/me',revoked,expected=401)
    print('UCID45_REAL_LEGACY_FRESH_AND_REVOKED_ACCESS_TOKENS_DISTINCT_OK',flush=True)
    assert int(before['userId'])==101 and before['businessAdmin'] is True and 'PLATFORM_ADMIN' not in before['roles']
    assert call('GET','/auth/me',b)['businessAdmin'] is False
    call('GET',roles,b,expected=403)
    fd=os.open(state,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with os.fdopen(fd,'w') as f: json.dump({'admin':a,'nonAdmin':b,'revoked':revoked,'revision':before['permissionRevision']},f)
elif mode in ('plan-input','reject-input','revoked-input','apply-input'):
    saved=json.loads(state.read_text())
    cmd={'accessToken':saved['admin'],'mode':'plan'}
    if mode=='revoked-input':
        cmd['accessToken']=saved['revoked']
    elif mode!='plan-input':
        plan=result('ucid-role-plan.log')
        ids,_=fixed_legacy_inventory()
        assert plan['roleOnly'] is False and plan['legacyAdministratorIds']==ids, '旧库独立清单与计划不一致'
        expected=plan['proposedStandingRolePermissions']
        before=plan['effectiveBefore']
        assert expected==sorted(set(expected)) and set(before)=={str(uid) for uid in ids}
        assert all(before[str(uid)]==expected for uid in ids), '共享永久角色不能与每位旧管理员的原有效权限等价'
        assert {'auth.users.manage','auth.roles.manage','auth.business-identity.manage'}<=set(expected)
        assert not {'marketing.campaign.rights.review','marketing.campaign.publish.manage',
                    'marketing.campaign.channel.bind','listing.signing.collaboration.invite'}.intersection(expected)
        cmd.update(mode='apply',legacyAdministratorIds=ids,permissionCodes=expected)
        if mode=='reject-input':cmd['accessToken']=saved['nonAdmin']
    print(json.dumps(cmd))
elif mode=='applied':
    out=result('ucid-role-apply.log')
    ids,_=fixed_legacy_inventory()
    assert out['roleOnly'] is True and out['administratorCount']==len(ids) and out['eventId']
    print('UCID45_OFFLINE_EXACT_EXISTING_ADMIN_PARITY_NO_SPECIALTY_AND_ATOMIC_PURE_ROLE_OK',flush=True)
elif mode in ('strict','rollback','restored','cold'):
    a,b=map(login,(manager,other))
    current=call('GET','/auth/me',a)
    assert current['businessAdmin'] is True and 'PLATFORM_ADMIN' in current['roles']
    assert current['permissionRevision']>json.loads(state.read_text())['revision']
    assert call('GET','/auth/me',b)['businessAdmin'] is False
    call('GET',roles,b,expected=403)
    known=next(r for r in call('GET',roles,a) if r['code']=='PLATFORM_ADMIN')
    assert sorted(known['permissionCodes'])==result('ucid-role-plan.log')['proposedStandingRolePermissions']
    ids,bootstrap=fixed_legacy_inventory()
    def admin_bindings(uid):
        grants=call('GET',f'/auth/authorization/users/{uid}/roles',a)
        return [g for g in grants if g['roleId']==known['id']]
    for uid in ids:
        grants=admin_bindings(uid)
        assert len(grants)==1 and grants[0].get('validFrom') is None and grants[0].get('validUntil') is None
    if mode=='strict':
        # 只在本轮合成试点用现有签名管理入口临时撤/还 bootstrap；不跳过实际末位保护。
        bootstrap_path=f'/auth/authorization/users/{bootstrap}/platform-administrator'
        assert call('PUT',bootstrap_path,a,{'enabled':False})['eventId']
        assert admin_bindings(bootstrap)==[]
        call('PUT','/auth/authorization/users/101/platform-administrator',a,{'enabled':False},expected=409)
        call('PUT','/auth/authorization/users/104/platform-administrator',b,{'enabled':True},expected=403)
        assert call('PUT',bootstrap_path,a,{'enabled':True})['eventId'] and len(admin_bindings(bootstrap))==1
        assert call('GET','/auth/me',a)['businessAdmin'] is True
        print('UCID45_NATIVE_LAST_ADMIN_GUARD_AND_EXACT_SYNTHETIC_BOOTSTRAP_RESTORATION_OK',flush=True)
    print('UCID45_REAL_'+mode.upper()+'_ROLE_ONLY_LEGACY_MARKER_DENIED_SAME_EXPLICIT_ADMIN_OK',flush=True)
else:
    raise ValueError('未知纯角色阶段')
