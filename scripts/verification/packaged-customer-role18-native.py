"""独占真实当前咨询首位、本人签约前的实际咨询与原回执；不调用生产。"""
import json,sys,time,uuid
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from urllib import error,request

port,w=sys.argv[1:]
w=Path(w)
assert (w/'customer-role18-isolated').read_text().strip()=='DISPOSABLE_CUSTOMER_ROLE18' and port.isdecimal()
base='http://127.0.0.1:'+port
browser=request.build_opener(request.ProxyHandler({}))
def raw(method,path,token=None,body=None):
    headers={'Authorization':'Bearer '+token} if token else {}
    if body is not None: headers['Content-Type']='application/json'
    r=request.Request(base+path,None if body is None else json.dumps(body,ensure_ascii=False).encode(),headers,method=method)
    try:
        with browser.open(r,timeout=22) as response: return response.status,json.load(response)
    except error.HTTPError as response:
        try:return response.code,json.load(response)
        except ValueError:return response.code,{}
def call(method,path,token=None,body=None,expect=200,code=None):
    status,value=raw(method,path,token,body)
    assert status==expect,('真实合成业务',method,path.split('?')[0],status,value.get('code'))
    if expect!=200:
        if code is not None:assert value.get('code')==code,(value.get('code'),code)
        return value
    if isinstance(value,dict) and 'success' in value:
        assert value['success'] is True,value.get('code')
        return value['data']
    return value
def login(who):
    return call('POST','/auth/login',body={'username':who,'password':(w/'pass').read_text().strip()})['accessToken']
admin,a,b,reviewer=map(login,('pilot-admin','pilot-agent','pilot-buyer','pilot-review'))
roles='/auth/authorization/roles'
def grants(uid):return f'/auth/authorization/users/{uid}/roles'
def me(t):return call('GET','/auth/me',t)
def event(value,target):
    assert value['targetId']==target and str(uuid.UUID(value['eventId']))==value['eventId']
    return value
rights=['customer.identity.attest.own','customer.identity.read.own','customer.inquiry.write.own','customer.inquiry.read.own','listing.signing.write.own','listing.signing.precheck.own','customer.signing.identity.own','listing.signing.collaboration.invite.own','listing.signing.collaboration.receive.own','listing.signing.collaboration.buyer.confirm.own','listing.signing.collaboration.seller.confirm.own','listing.signing.collaboration.registration.check.own','listing.signing.collaboration.registration.write.own']
def normalize(rows):return sorted((r['roleId'],r.get('validFrom'),r.get('validUntil')) for r in rows)
users=[(103,a),(105,b)]
granted={uid:call('GET',grants(uid),admin) for uid,t in users}
role_def={'code':'CUSTOMER_ROLE18_INQUIRY_QA','name':'本轮合成原源核验','description':'仅独占验证夹具','roleType':'JOB','active':True,'assignable':True,'permissionCodes':rights}
made=call('POST',roles,admin,role_def);rid=made['targetId'];event(made,rid)
for uid,t in users:
    prior=me(t)['permissionRevision']
    changed=event(call('PUT',grants(uid),admin,{'grants':granted[uid]+[{'roleId':rid,'validFrom':None,'validUntil':None}]}),uid)
    assert any(v['userId']==uid and v['permissionRevision']>prior for v in changed['versions'])
def doc(seq):
    bare='99999919900101'+str(seq).zfill(3)
    return bare+'10X98765432'[sum(int(n)*i for n,i in zip(bare,[7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2]))%11]
def owner(t,key):
    name='合成十八原业主'+key
    p=call('POST','/customers',t,{'profileType':'OWNER','name':name,'mobile':'+12025550170'})
    return int(p['id']),name
from datetime import datetime,timedelta,timezone
fixture=json.loads((w/'customer-role17-witness.json').read_text())
first,second,third=map(int,(fixture['first'],fixture['second'],fixture['third']))
def current(lid,t):return call('GET',f'/listings/{lid}',t)
def approve(lid,t,key):
    version=int(current(lid,t)['version']);path=f'/listings/{lid}/listing-applications'
    app=call('POST',path,t,{'requestId':key+'-apply','expectedVersion':version})
    result=call('POST',path+'/'+app['applicationId']+'/review',reviewer,
        {'requestId':key+'-review','expectedSubmittedVersion':version,'decision':'APPROVE'})
    assert result['listingStatus']=='ON_SALE'
    return int(current(lid,t)['version'])
second_v=approve(second,a,'role18-second')
def other_listing(key,project,address,room):
    body={'ownerCustomerId':fixture['ownerB'],'requestId':key+'-create','districtCode':'440106',
      'projectName':project,'projectAddress':address,'buildingNo':'1栋','unitNo':'无单元','roomNo':room,
      'communityName':'合成展示楼盘','address':'合成展示地址','title':'合成十八挂牌','layout':'2室','area':87,'totalPrice':100}
    result=call('POST','/listings',b,body);lid=int(result['id'])
    return lid,approve(lid,b,key)
other,other_v=other_listing('role18-other','合成十八独立项目','合成十八独立项目地址','101号')
def buyer(t,name):
    return int(call('POST','/customers',t,{'profileType':'CUSTOMER','name':name,'mobile':'+12025550181'})['id'])
def attest_buyer(t,id,name,sequence,key,expected):
    x=call('POST','/customers/registrations',t,{'requestId':key,'roleCode':'CUSTOMER','mode':'ATTEST',
        'sourceProfileId':id,'name':name,'documentNumber':doc(sequence),'originalChecked':True})
    assert x['status']==expected and x['sourceProfileId']==id
name='合成十七原业主同一自然人' # 使用1.7已经实际核证的同一原业主身份，不另造全局人员
ba,bb=buyer(a,name),buyer(b,name)
def inquiry(t,source,lid,key,reuse=False,expect=200):
    cmd={'listingId':lid,'requestId':key,'inquiryChannel':'PHONE','inquiryContent':'合成用户本轮本人实际咨询'}
    if reuse:cmd['reuseVerifiedProject']=True
    return call('POST',f'/customers/{source}/inquiries',t,cmd,expect)
def read(t,source,inquiry_id):
    deadline=time.monotonic()+20
    while True:
        rows=call('GET',f'/customers/{source}/inquiries',t)
        exact=[x for x in rows if int(x['id'])==int(inquiry_id)]
        assert len(exact)==1
        r=exact[0]
        if r['validationState']=='CONFIRMED' and r['projectAttributionStatus']!='PENDING_VERIFICATION':return r
        assert r['validationState'] in ('PENDING','NEEDS_RECHECK','CONFIRMED') and time.monotonic()<deadline
        time.sleep(.2)
unverified=inquiry(a,ba,first,'role18-preproof')
old=read(a,ba,unverified['id']);assert old['projectAttributionStatus']=='UNVERIFIED_BUYER'
attest_buyer(a,ba,name,172,'role18-a-attest','IDENTITY_ARCHIVED')
assert read(a,ba,unverified['id'])['projectAttributionStatus']=='UNVERIFIED_BUYER'
eligible=inquiry(a,ba,first,'role18-first',True)
one=read(a,ba,eligible['id'])
assert one['projectAttributionStatus']=='FIRST_CONFIRMED' and eligible['id']!=unverified['id'] and eligible['projectReuse'] is False
attest_buyer(b,bb,name,172,'role18-b-attest','IDENTITY_ARCHIVED')
later=inquiry(b,bb,second,'role18-second',True)
two=read(b,bb,later['id']);assert two['projectAttributionStatus']=='NOT_FIRST'
assert call('GET',f'/customers/{ba}/inquiries',b,expect=403)
reused=inquiry(b,bb,first,'role18-reuse-other-house',True)
assert reused['id']==later['id'] and int(reused['listingId'])==second and int(reused['requestedListingId'])==first and reused['projectReuse'] is True
assert inquiry(b,bb,first,'role18-reuse-other-house',True)==reused
independent=inquiry(b,bb,other,'role18-independent',True)
assert read(b,bb,independent['id'])['projectAttributionStatus']=='FIRST_CONFIRMED'
print('CUSTOMER_ROLE18_NATIVE_REAL_PREPROOF_NO_RETRO_SAME_PERSON_SAME_PROJECT_ONE_FIRST_DISTINCT_PROJECT_REUSE_ORIGINAL_SCOPE_OK',flush=True)
# 同一已核实原业主的两个本人买方源在全新实际楼盘并发登记，各自原业务保留、首位只一个。
race_home,_=other_listing('role18-race','合成十八并发独立项目','合成十八并发独立项目地址','102号')
barrier=Barrier(2)
def parallel(t,source,key):
    barrier.wait(timeout=8)
    original=inquiry(t,source,race_home,key,True)
    return read(t,source,original['id'])
with ThreadPoolExecutor(max_workers=2) as pool:
    future_a=pool.submit(parallel,a,ba,'role18-race-a')
    future_b=pool.submit(parallel,b,bb,'role18-race-b')
    race_a,race_b=future_a.result(timeout=55),future_b.result(timeout=55)
assert race_a['id']!=race_b['id'] and sorted([race_a['projectAttributionStatus'],race_b['projectAttributionStatus']])==['FIRST_CONFIRMED','NOT_FIRST']
assert int(race_a['customerId'])==ba and int(race_b['customerId'])==bb
print('CUSTOMER_ROLE18_NATIVE_REAL_TWO_CURRENT_BROKERS_CONCURRENT_ONE_FIRST_AND_BOTH_ORIGINAL_INQUIRIES_OK',flush=True)

def declaration(key):
    return {'requestId':key,'signedConfirmed':True,
        'signedAt':(datetime.now(timezone.utc)-timedelta(seconds=30)).isoformat(timespec='milliseconds'),
        'declaredPriceYuan':100,'evidenceNote':'实际隔离合成签约核对'}
# 实际单经纪同人负责两侧，但签约不能先于相应正式咨询。先无效尝试，不产生落库签约。
singlebuyer=buyer(b,'合成十八单经纪买方')
attest_buyer(b,singlebuyer,'合成十八单经纪买方',182,'role18-single-attest','IDENTITY_CONFIRMED')
drafts=f'/listings/{other}/signing/drafts'
draft=call('POST',drafts,b,{'requestId':'role18-single-draft','buyerProfileId':singlebuyer,'expectedVersion':other_v})
submit=drafts+'/'+draft['draftId']+'/submit'
cmd=declaration('role18-single-sign')
call('POST',submit,b,cmd,409,'BUYER_INQUIRY_REQUIRED')
si=inquiry(b,singlebuyer,other,'role18-single-inquiry',True)
assert read(b,singlebuyer,si['id'])['projectAttributionStatus']=='FIRST_CONFIRMED'
single=call('POST',submit,b,cmd)
assert single['originalStatus']=='PENDING_REVIEW' and call('POST',submit,b,cmd)==single
print('CUSTOMER_ROLE18_NATIVE_REAL_SINGLE_SIGN_REQUIRES_ACTUAL_OWN_FORMAL_INQUIRY_THEN_EXACT_RECEIPT_OK',flush=True)
# 真正双经纪由受邀买方自己登记咨询，不借卖方上下文。
dualbuyer=buyer(b,'合成十八双经纪买方')
attest_buyer(b,dualbuyer,'合成十八双经纪买方',183,'role18-dual-attest','IDENTITY_CONFIRMED')
collabs=f'/listings/{second}/signing/collaborations'
invite=call('POST',collabs,a,{'requestId':'role18-dual-invite','expectedListingVersion':second_v,'buyerUserId':105})
collab=collabs+'/'+invite['collaborationId']
bc={'requestId':'role18-dual-buyer-confirm','expectedCollaborationVersion':1,'buyerProfileId':dualbuyer}
call('POST',collab+'/buyer-confirmation',b,bc,409,'BUYER_INQUIRY_REQUIRED')
di=inquiry(b,dualbuyer,second,'role18-dual-inquiry',True)
assert read(b,dualbuyer,di['id'])['projectAttributionStatus']=='FIRST_CONFIRMED'
confirmed=call('POST',collab+'/buyer-confirmation',b,bc)
assert call('POST',collab+'/buyer-confirmation',b,bc)==confirmed
sc={'requestId':'role18-dual-seller-confirm','expectedCollaborationVersion':1}
call('POST',collab+'/seller-confirmation',a,sc)
dualcmd={**declaration('role18-dual-sign'),'expectedCollaborationVersion':1}
dual=call('POST',collab+'/registration',a,dualcmd)
assert dual['originalStatus']=='PENDING_REVIEW' and call('POST',collab+'/registration',a,dualcmd)==dual
print('CUSTOMER_ROLE18_NATIVE_REAL_DUAL_CURRENT_BUYER_OWN_INQUIRY_CHRONOLOGY_BOTH_CONFIRM_EXACT_SIGN_RECEIPT_OK',flush=True)
for uid,t in users:
    prior=me(t)['permissionRevision']
    result=event(call('PUT',grants(uid),admin,{'grants':granted[uid]}),uid)
    assert any(x['userId']==uid and x['permissionRevision']>prior for x in result['versions'])
    assert normalize(call('GET',grants(uid),admin))==normalize(granted[uid])
event(call('PUT',roles+'/'+str(rid),admin,{**role_def,'permissionCodes':[]}),rid)
event(call('DELETE',roles+'/'+str(rid),admin),rid)
(w/'customer-role18-witness.json').write_text(json.dumps({'ba':ba,'bb':bb,'singleSource':singlebuyer,'dualSource':dualbuyer,
  'old':int(unverified['id']),'first':int(one['id']),'later':int(two['id']),'independent':int(independent['id']),
  'raceA':int(race_a['id']),'raceB':int(race_b['id']),'originalOwner':fixture['ownerB'],
  'singleInquiry':int(si['id']),'dualInquiry':int(di['id']),'singleSign':single['signingId'],'dualSign':dual['signingId']}))
