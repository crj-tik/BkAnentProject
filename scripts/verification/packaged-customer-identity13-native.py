"""只运行本轮独占回环合法业务：临时买方、正式核验、预约实看与原引用归档。"""
import json,sys,time,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from datetime import datetime,timedelta,timezone
from urllib.parse import urlencode
from urllib import error,request

port,w=sys.argv[1:]
w=Path(w)
assert (w/'customer-identity13-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_IDENTITY13' and port.isdecimal()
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
name='合成临客十三'
phone='+12025550131'
same_user=[(103,a),(105,b)]
for uid,t in same_user:
    moved=call('PUT',f'/auth/authorization/organizations/81/members/{uid}/organization',admin,{'targetOrgId':881})
    assert moved['userId']==uid and moved['orgId']==881
time.sleep(1.05)
normal_role=add_role('CUSTOMER_IDENTITY13_QA',codes,same_user)
foreign_role=add_role('CUSTOMER_IDENTITY13_SCOPE_QA',codes[:2]+[codes[3]],[(104,foreign)])
orig1,orig2=race(lambda:temporary(name,phone,'temp13-first',a),lambda:temporary(name,phone,'temp13-first',a))
assert orig1==orig2 and orig1['status']=='TEMPORARY_CONTACT_CHECKED'
a_ref=orig1['buyerRef']
assert temporary(name,'+1 (202) 555-0131','temp13-first',a)==orig1
assert temporary(name,phone,'temp13-again',a)==orig1
b_ref=temporary(name,phone,'temp13-second',b)['buyerRef']
other_ref=temporary(name,phone,'temp13-other',foreign)['buyerRef']
rival_ref=temporary('合成同电话异名',phone,'temp13-distinct',a)['buyerRef']
assert len({a_ref,b_ref,other_ref,rival_ref})==4
call('GET',base_temp+'/'+a_ref,b,expect=403)
assert call('GET',base_temp+'/'+a_ref,a)==orig1
temporary('合成同电话异名',phone,'temp13-first',a,409)
print('CUSTOMER_IDENTITY13_NATIVE_REAL_CONCURRENT_TEMPORARY_CONTACT_DEDUP_DISTINCT_NAME_AND_OWN_REF_OK',flush=True)
def create_buyer(label,actor,mobile=phone):
    return int(call('POST','/customers',actor,{'profileType':'CUSTOMER','name':label,'mobile':mobile})['id'])
def doc(seq):
    # 非实际发证区划的独占合成测试号，与既有正式核验单测使用同一合成规则。
    bare='99999919900101'+f'{seq:03d}'
    return bare+'10X98765432'[sum(int(n)*i for n,i in zip(bare,[7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2]))%11]
def attest(pid,label,seq,actor,expect=200):
    return call('POST',f'/customers/{pid}/identity-attestation',actor,
        {'documentName':label,'documentNumber':doc(seq),'originalChecked':True},expect)
buyer=create_buyer(name,a)
other_buyer=create_buyer('合成同电话异名',b)
e=attest(buyer,name,131,a);other_e=attest(other_buyer,'合成同电话异名',132,b)
assert e['status']==other_e['status']=='DOCUMENT_CHECK_RECORDED'
assert attest(buyer,name,131,a)==e
assert attest(other_buyer,'合成同电话异名',132,b)==other_e
assert e['attestationId']!=other_e['attestationId']
# 用户明确允许无证主档先建；两份竞争的未核证档案不冒称两份正式身份。正式核验证据只有一份，可重放胜者。
race1=create_buyer('合成同证核验竞争',a);race2=create_buyer('合成同证核验竞争',b)
def competing(pid,actor):
    return raw('POST',f'/customers/{pid}/identity-attestation',actor,
        {'documentName':'合成同证核验竞争','documentNumber':doc(133),'originalChecked':True})
r1,r2=race(lambda:competing(race1,a),lambda:competing(race2,b))
assert sorted([r1[0],r2[0]])==[200,409]
winner,actor,result=(race1,a,r1) if r1[0]==200 else (race2,b,r2)
loser,other_actor=(race2,b) if winner==race1 else (race1,a)
assert attest(winner,'合成同证核验竞争',133,actor)==result[1]['data']
assert call('GET',f'/customers/{loser}/identity-attestation',other_actor)['status']=='NOT_CHECKED'
call('GET',f'/customers/{buyer}/identity-attestation',b,expect=403)
print('CUSTOMER_IDENTITY13_NATIVE_REAL_TWO_UNVERIFIED_DRAFTS_ONE_DOCUMENT_ATTESTATION_RACE_AND_REPLAY_OK',flush=True)
# 两经纪分别用其本人真实业主和在售房源；不使用对方源或增加房源读权来通过测试。
def approved_house(actor,suffix,mobile):
    owner=int(call('POST','/customers',actor,{'profileType':'OWNER','name':'合成十三业主'+suffix,'mobile':mobile})['id'])
    # 原带看契约不变；新正式房源必须先在原本人业主档案完成真实核验。
    proof=attest(owner,'合成十三业主'+suffix,135 if suffix=='a' else 136,actor)
    assert proof['status']=='DOCUMENT_CHECK_RECORDED' and proof['attestationId']
    house=call('POST','/listings',actor,{'ownerCustomerId':owner,'requestId':'identity13-register-'+suffix,
        'title':'临客十三合成房源'+suffix,'address':'隔离地址'+suffix,'communityName':'隔离小区','districtCode':'440106',
        'layout':'2室','area':85,'totalPrice':100, 'projectName':'packaged-customer-identity13-native合成项目','projectAddress':'packaged-customer-identity13-native合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('identity13-register-' + suffix)})
    lid=int(house['id']);ver=int(house['version']);path=f'/listings/{lid}';app_path=path+'/listing-applications'
    app=call('POST',app_path,actor,{'requestId':'identity13-apply-'+suffix,'expectedVersion':ver})
    approved=call('POST',app_path+'/'+app['applicationId']+'/review',reviewer,
        {'requestId':'identity13-approved-'+suffix,'expectedSubmittedVersion':ver,'decision':'APPROVE'})
    assert approved['listingStatus']=='ON_SALE'
    return lid,path
lid,path=approved_house(a,'a','+12025550132')
lid_b,path_b=approved_house(b,'b','+12025550133')
assert lid_b!=lid
call('GET',path+'/temporary-actual-viewing-source/v1',b,expect=403)
call('GET',path_b+'/temporary-actual-viewing-source/v1',a,expect=403)
def now():return datetime.now(timezone.utc).isoformat(timespec='milliseconds')
def temp_view(ref,actor,key,source_id,source_path):
    source=call('GET',source_path+'/temporary-actual-viewing-source/v1',actor)
    cmd={'requestId':key,'items':[{'listingId':source_id,'expectedListingVersion':int(source['listingVersion']),'occurredAt':now()}]}
    route=base_temp+'/'+ref+'/actual-viewings'
    trip=call('POST',route,actor,cmd)
    assert call('POST',route,actor,cmd)==trip and trip['temporaryBuyerRef']==ref
    assert len(trip['items'])==1 and trip['items'][0]['businessCountEligible'] is True
    return trip
a_trip=temp_view(a_ref,a,'identity13-a-view',lid,path)
b_trip=temp_view(b_ref,b,'identity13-b-view',lid_b,path_b)
source=call('GET',path_b+'/temporary-viewing-appointment-source/v1',b)
appointment_route=path_b+'/temporary-viewing-appointments'
appointment_cmd={'requestId':'identity13-appt','temporaryBuyerRef':b_ref,'expectedListingVersion':int(source['listingVersion']),
    'plannedAt':(datetime.now(timezone.utc)+timedelta(hours=1)).isoformat(timespec='milliseconds')}
appointment=call('POST',appointment_route,b,appointment_cmd)
assert appointment['originalStatus']=='SCHEDULED' and call('POST',appointment_route,b,appointment_cmd)==appointment
appt_path=appointment_route+'/'+appointment['appointmentId']
cancel=call('POST',appt_path+'/cancel',b,{'requestId':'identity13-appt-cancel','reason':'合成正常取消'})
assert cancel['appointmentId']==appointment['appointmentId']
current=call('GET',appt_path,b);assert current['status']=='CANCELLED'
call('GET',appt_path,a,expect=403)
# 同买方原已核验正式咨询的实际带看，与临时实看一起保留，不复制历史。
inquiry=call('POST',f'/customers/{buyer}/inquiries',a,{'listingId':lid,'requestId':'identity13-inquiry',
      'inquiryChannel':'OTHER','inquiryContent':'合成咨询'})
assert inquiry['validationState']=='CONFIRMED'
formal_trip=call('POST',f'/customers/{buyer}/actual-viewings',a,
    {'requestId':'identity13-formal-view','items':[{'inquiryId':inquiry['id'],'occurredAt':now()}]})
print('CUSTOMER_IDENTITY13_NATIVE_REAL_TEMPORARY_ACTUAL_VIEW_AND_APPOINTMENT_CANCEL_ORIGINAL_FORMAL_TRIP_OK',flush=True)
def link(ref,actor,label,key,seq,archive=False,expect=200):
    suffix='/identity-archive' if archive else '/formal-link'
    return call('POST',base_temp+'/'+ref+suffix,actor,{'requestId':key,'name':label,'telephone':phone,
        'documentNumber':doc(seq),'contactRechecked':True,'documentOriginalChecked':True},expect)
link(b_ref,b,name,'identity13-ungranted-own',131,expect=409)
link(b_ref,b,'合成姓名冲突','identity13-wrong-name',131,True,409)
link(b_ref,b,name,'identity13-wrong-name',132,True,409)
link(other_ref,foreign,name,'identity13-foreign-company',131,True,409)
# 明确原合成旧未知来源。真实独立证件核验不补出旧公司，跨经纪归档不能据此猜测。
legacy_name='合成未知原公司旧档'
legacy_e=attest(70041,legacy_name,134,a)
assert legacy_e['status']=='DOCUMENT_CHECK_RECORDED'
legacy_ref=temporary(legacy_name,phone,'identity13-legacy-unknown',b)['buyerRef']
link(legacy_ref,b,legacy_name,'identity13-unknown-company',134,True,409)
l1,l2=race(lambda:link(a_ref,a,name,'identity13-own-link',131),lambda:link(a_ref,a,name,'identity13-own-link',131))
assert l1==l2 and l1['formalBuyerId']==buyer and l1['status']=='LINKED_TO_EXISTING_BUYER'
archive=link(b_ref,b,name,'identity13-archive',131,True)
assert archive['status']=='IDENTITY_ARCHIVED' and set(archive)=={'status','temporaryBuyerRef','linkedAt'}
assert link(b_ref,b,name,'identity13-archive',131,True)==archive
def page_all(route,actor):
    items=[];after=None
    for _ in range(6):
        query={'limit':1}
        if after:query['after']=after
        result=call('GET',route+'?'+urlencode(query),actor)
        items+=result['items'];after=result.get('nextAfter')
        if not after:return items
    raise AssertionError('原历史页数超出精确合成范围')
formal_history=page_all(f'/customers/{buyer}/actual-viewing-timeline/v1',a)
assert [t['tripId'] for t in formal_history]==[formal_trip['tripId'],a_trip['tripId']]
assert [t['origin'] for t in formal_history]==['FORMAL','LINKED_TEMPORARY']
combined_route=base_temp+'/'+b_ref+'/archived-timeline/v1'
combined=page_all(combined_route,b)
assert [r['recordId'] for r in combined]==[appointment['appointmentId'],b_trip['tripId']]
assert combined[0]['appointment']['status']=='CANCELLED'
assert combined[1]['actualViewing']['tripId']==b_trip['tripId']
assert combined[0]['recordedAt']>=combined[1]['recordedAt']
assert page_all(combined_route,b)==combined
call('GET',combined_route,a,expect=403)
call('GET',f'/customers/{buyer}/actual-viewing-timeline/v1',b,expect=403)
call('GET',f'/customers/{buyer}',b,expect=403)
assert call('GET',base_temp+'/'+a_ref+'/actual-viewings/'+a_trip['tripId'],a)==a_trip
assert call('GET',base_temp+'/'+b_ref+'/actual-viewings/'+b_trip['tripId'],b)==b_trip
print('CUSTOMER_IDENTITY13_NATIVE_REAL_OWN_LINK_RESTRICTED_ARCHIVE_COMPANY_GUARD_ORIGINAL_PAGED_HISTORY_NO_PRIVATE_EXPANSION_OK',flush=True)
remove_role(foreign_role,[(104,foreign)])
remove_role(normal_role,same_user)
# 现行权限撤回后同一真实登录不再可用原专属身份操作。
call('GET',base_temp+'/'+b_ref,b,expect=403)
link(b_ref,b,name,'identity13-archive',131,True,403)
(w/'customer-identity13-witness.json').write_text(json.dumps({'aRef':a_ref,'bRef':b_ref,'otherRef':other_ref,
    'rivalRef':rival_ref,'buyer':buyer,'otherBuyer':other_buyer,'race1':race1,'race2':race2,
    'aTrip':a_trip['tripId'],'bTrip':b_trip['tripId'],'formalTrip':formal_trip['tripId'],
    'appointment':appointment['appointmentId'],'listing':lid,'bListing':lid_b}))
print('CUSTOMER_IDENTITY13_NATIVE_REAL_ORIGINAL_RECEIPTS_CURRENT_ROLE_REVOCATION_OK',flush=True)
