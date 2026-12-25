"""真实隔离 Gateway/Auth/Listing/Customer，昨日独立批准只是明确标记的第二笔合成历史输入。"""
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib import request, error
from zoneinfo import ZoneInfo
import json, os, subprocess, sys, time, uuid

port, pwd, cache, phase=sys.argv[1:]
password=Path(pwd).read_text().strip()
cache=Path(cache)
opener=request.build_opener(request.ProxyHandler({}))
BASE='/customers/viewing-history/requests/anomalies'
SUMMARY='/customers/actual-viewing-summary/mine/current-month/v1'

def call(path, body=None, token=None, method=None, status=200, raw=False):
    headers={'Content-Type':'application/json'}
    if token: headers['Authorization']='Bearer '+token
    q=request.Request(f'http://127.0.0.1:{port}'+path,None if body is None else json.dumps(body).encode(),headers,method=method)
    try:
        with opener.open(q,timeout=18) as r: actual, payload=r.status,json.load(r)
    except error.HTTPError as r:
        actual=r.code
        response=r.read()
        payload=json.loads(response) if response else {}
    assert actual==status,(path,actual,payload.get('code'))
    if actual!=200: return None
    if raw: return payload
    assert payload.get('success') is True,(path,payload.get('code'))
    return payload.get('data')

def login(user):
    return call('/auth/login',{'username':user,'password':password})['accessToken']

def db(sql):
    env=os.environ
    return subprocess.run([env['BK_RELIST_MYSQL'],'--no-defaults','--protocol=TCP','--host=127.0.0.1',
        '--port='+env['BK_RELIST_MYSQL_PORT'],'-uroot','-NB','bk_listing','-e',sql],check=True,text=True,capture_output=True,
        env={**env,'MYSQL_PWD':env['BK_RELIST_MYSQL_PW']}).stdout.strip()

until=time.monotonic()+150
while True:
    try:
        call('/auth/health'); owner=login('pilot-agent'); call(SUMMARY,token=owner); break
    except (OSError,ValueError,AssertionError) as exc:
        if isinstance(exc,AssertionError) and exc.args and isinstance(exc.args[0],tuple) and exc.args[0][1] not in (502,503,504): raise
        assert time.monotonic()<until,'隔离 HTTP 入口未就绪'
        time.sleep(.5)

admin=login('pilot-admin')
manager=login('pilot-exact-manager')
history=login('pilot-history-manager')
other=login('pilot-other')

if phase=='warm':
    # 原部门仅是初始占位，真实登记导致三条不可变的门店任职 OPEN，而非以现状伪造历史。
    call('/auth/authorization/organizations/81/members/103',token=admin,method='DELETE',raw=True)
    member='/auth/authorization/organizations/881/members'
    for user in (103,109,110): call(member,{'userId':user,'primary':True},admin,raw=True)
    identity='/auth/authorization/users/103/broker-identity'
    first=call(identity,{'brokerId':441},admin,'PUT',raw=True)
    second=call(identity,{'brokerId':401},admin,'PUT',raw=True)
    assert first['eventId'] and second['eventId'] and first['eventId']!=second['eventId']
    owner,manager,history=map(login,('pilot-agent','pilot-exact-manager','pilot-history-manager'))
    baseline=call(SUMMARY,token=owner)
    row=call('/listings',{'ownerCustomerId':70001,'requestId':'native-exact-anomaly-listing','title':'隔离异常历史件',
        'address':'隔离地址','communityName':'合成小区','districtCode':'440106','layout':'3室2厅','area':120,'totalPrice':100, 'projectName':'packaged-viewing-anomaly-native合成项目','projectAddress':'packaged-viewing-anomaly-native合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('native-exact-anomaly-listing')},owner)
    ls=int(row['id']); path=f'/listings/{ls}'
    applications=path+'/listing-applications'
    a=call(applications,{'requestId':'native-exact-anomaly-apply','expectedVersion':0},owner)
    active=call(applications+'/'+a['applicationId']+'/review',{'requestId':'native-exact-anomaly-listing-review',
        'expectedSubmittedVersion':0,'decision':'APPROVE'},login('pilot-review'))
    version=int(active['resultingVersion']); assert active['listingStatus']=='ON_SALE'
    inquiry=call('/customers/70003/inquiries',{'listingId':ls,'requestId':'native-exact-anomaly-inquiry','inquiryChannel':'OTHER'},owner)
    assert inquiry['validationState']=='CONFIRMED'
    draft,signing,hold,buyer_proof,seller_proof=[str(uuid.uuid4()) for _ in range(5)]
    today=datetime.now(ZoneInfo('Asia/Shanghai'))
    approved_ms=int((today.replace(hour=0,minute=0,second=0,microsecond=0)-timedelta(minutes=1)).timestamp()*1000)
    db(f'''INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,actor_user_id,broker_id,request_id,created_ms)
    VALUES('{draft}',{ls},{version},70003,70001,103,401,'native-exact-anomaly-seed',{approved_ms-1});
    INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,request_hash,signed_at_ms,
      declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,seller_attestation_id,seller_identity_revision,
      registered_ms,status,registration_revision,registered_company_id)
    VALUES('{signing}','{draft}','{hold}',103,'native-exact-anomaly-seed',UNHEX(REPEAT('aa',32)),{approved_ms-1},1000000,
      '隔离合成旧签约来源','{buyer_proof}',1,'{seller_proof}',1,{approved_ms-1},'PENDING_REVIEW',1,50);
    INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES({ls},'{hold}','{signing}',{approved_ms-1});''')
    reviewer=login('pilot-sign-review'); sign_path=path+'/signing/registrations/'+signing
    snapshot=call(sign_path,token=reviewer)
    approval=call(sign_path+'/approve',{'requestId':'native-exact-anomaly-review','holdId':hold,'expectedRegistrationRevision':snapshot['registrationRevision'],
        'expectedFactsRevision':snapshot['factsRevision'],'versionDigest':snapshot['versionDigest'],'reason':'隔离专项审核依据'},reviewer)
    assert approval['originalStatus']=='APPROVED'
    approval_id=str(uuid.UUID(approval['approvalId']))
    # 独立合成历史输入，不改原链批准或通知，不冒称真实旧用户数据。
    assert db(f"UPDATE listing_signing_approval SET approved_ms={approved_ms} WHERE approval_id='{approval_id}' AND listing_id={ls}; SELECT ROW_COUNT();")=='1'
    now=datetime.now(timezone.utc).isoformat(timespec='milliseconds')
    formal='/customers/70003/actual-viewings'
    f=call(formal,{'requestId':'native-exact-formal-anomaly','items':[{'inquiryId':inquiry['id'],'occurredAt':now,
         'anomalyReason':'隔离正式次日说明','concerns':'不应出现在经理只读的正式私备注'}]},owner)
    temp_ref=call('/customers/temporary-buyers',{'requestId':'native-exact-anomaly-temp','name':'隔离临客','telephone':'13800000991','contactChecked':True},owner)['buyerRef']
    temporary='/customers/temporary-buyers/'+temp_ref+'/actual-viewings'
    ref=call(path+'/temporary-actual-viewing-source/v1',token=owner)
    t=call(temporary,{'requestId':'native-exact-temporary-anomaly','items':[{'listingId':ls,'expectedListingVersion':int(ref['listingVersion']),
         'occurredAt':now,'anomalyReason':'隔离临客次日说明','concerns':'不应出现在经理只读的临客私备注'}]},owner)
    for trip in (f,t):
        item,=trip['items']; assert item['timeBasis']=='AFTER_SIGNING_APPROVAL_DAY_ANOMALY' and item['businessCountEligible'] is False
    after=call(SUMMARY,token=owner)
    assert after['eligibleListings']==baseline['eligibleListings'] and after['eligibleTrips']==baseline['eligibleTrips']
    assert after['anomalyListings']==baseline['anomalyListings']+2
    case=[{'kind':k,'id':str(uuid.UUID(item['tripId'])),'listing':ls,'reason':why,'occurred':round(datetime.fromisoformat(now).timestamp()*1000)}
          for k,item,why in [('FORMAL',f,'隔离正式次日说明'),('TEMPORARY',t,'隔离临客次日说明')]]
    cache.write_text(json.dumps(case))
else:
    assert phase=='cold'
    case=json.loads(cache.read_text())

for item in case:
    view=f"{BASE}/{item['kind']}/{item['id']}/{item['listing']}"
    assert call(view,token=manager)=={'classification':'AFTER_SIGNING_APPROVAL_DAY_ANOMALY','occurredMs':item['occurred'],
        'anomalyReason':item['reason'],'businessCountEligible':False}
    for wrong in (history,other,admin): call(view,token=wrong,status=403)
    call(view.rsplit('/',1)[0]+'/'+str(item['listing']+17),token=manager,status=403)
if phase=='cold':
    call('/auth/authorization/organizations/881/members/110/organization',{'targetOrgId':882},admin,'PUT',raw=True)
    manager=login('pilot-exact-manager')
    for item in case: call(f"{BASE}/{item['kind']}/{item['id']}/{item['listing']}",token=manager,status=403)
print('VIEWING_ANOMALY_ISOLATED_NATIVE_'+phase.upper()+'_SIGNED_EXACT_SCOPE',flush=True)
