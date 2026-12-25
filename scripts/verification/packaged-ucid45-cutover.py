"""只在独有回环 Gateway/MySQL 验证原 UCID、业务编号与版本回退。"""
import json
from pathlib import Path
import sys
import time
from urllib import error, request

port, work, phase=sys.argv[1:]
w=Path(work)
assert (w/'ucid-cutover-isolated').is_file() and port.isdecimal() and 1024<int(port)<65536
proxy=request.build_opener(request.ProxyHandler({}))
root='http://127.0.0.1:'+port

def raw(method,path,token=None,body=None):
    headers={'Authorization':'Bearer '+token} if token else {}
    if body is not None:headers['Content-Type']='application/json'
    req=request.Request(root+path,json.dumps(body).encode() if body is not None else None,headers,method=method)
    try:
        with proxy.open(req,timeout=16) as result:return result.status,json.load(result)
    except error.HTTPError as result:
        data=result.read()
        try: return result.code,json.loads(data)
        except ValueError: return result.code,{}

def call(method,path,token=None,body=None,expect=200):
    status, reply=raw(method,path,token,body)
    if status!=expect and status==409 and isinstance(reply,dict) and reply.get('code')=='PLAN_VERSION_CONFLICT':
        known={
            'prepared plan version has changed':'PLAN_VERSION',
            'target account changed after preparation':'TARGET_ACCOUNT',
            'content approval or identity changed after preparation':'CONTENT_APPROVAL',
            'content or listing snapshot changed after preparation':'CONTENT_OR_SOURCE_SNAPSHOT',
            'selected brand assets changed after preparation':'BRAND_ASSETS',
        }
        print('UCID45_NATIVE_PLAN_CONFLICT_BRANCH',known.get(reply.get('message'),'UNRECOGNIZED'),flush=True)
    assert status==expect,(phase,method,path.split('?')[0],status,reply.get('code') if isinstance(reply,dict) else None)
    if expect!=200:return reply
    if isinstance(reply,dict) and 'success' in reply:
        assert reply['success'] is True,(phase,method,path.split('?')[0],reply.get('code'))
        return reply['data']
    return reply

def login(user):
    return call('POST','/auth/login',body={'username':user,'password':(w/'pass').read_text().strip()})['accessToken']

def ready():
    end=time.monotonic()+65
    while True:
        try:
            if raw('GET','/auth/health')[0]==200:return
        except (OSError,error.URLError):
            pass
        assert time.monotonic()<end,'隔离 Auth/Gateway 尚未就绪'
        time.sleep(.5)

def ident(x):
    value=int(x['id']);assert value>0
    return value

def values(rows):
    return {int(r['id']) for r in rows}

def create_customer(actor,kind,num):
    return ident(call('POST','/customers',actor,{'profileType':kind,'name':'合成 UCID 业务事实','mobile':f'000000{num:05d}'}))

def create_listing(actor,owner,suffix,opened=False):
    row=call('POST','/listings',actor,{'ownerCustomerId':owner,'requestId':'ucid-listing-'+suffix,
             'title':'合成 UCID 房源','address':'合成路段','communityName':'合成小区',
             'districtCode':'440106','layout':'2室','area':85,'totalPrice':100, 'projectName':'packaged-ucid45-cutover合成项目','projectAddress':'packaged-ucid45-cutover合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('ucid-listing-' + suffix)})
    lid=ident(row)
    if opened:
        url=f'/listings/{lid}/listing-applications'
        ticket=call('POST',url,actor,{'requestId':'ucid-submit-'+suffix,'expectedVersion':int(row['version'])})
        assert call('POST',url+'/'+ticket['applicationId']+'/review',login('pilot-review'),
            {'requestId':'ucid-review-'+suffix,'expectedSubmittedVersion':int(row['version']),
             'decision':'APPROVE'})['listingStatus']=='ON_SALE'
    return lid

def market(actor,lid,name):
    return ident(call('POST','/marketing/contents',actor,{'listingId':lid,'platform':'DOUYIN',
         'title':'合成 UCID 营销 '+name,'contentType':'TEXT','copywriting':'隔离验证原稿'+name}))

def plan(content,key):
    return {'contentId':content,'brandAssetIds':[],
            'targets':[{'platform':'DOUYIN','accountId':9881,'arguments':{}}],'requestId':key}

def verify_native_entrust_write(a,b,d):
    # 新写只能由候选 Customer 经真实 Gateway/Auth 进入，不拿原隔离历史行作写入见证。
    owner, listing = d['owner'], d['sale']
    path=f'/customers/{owner}/entrusts'
    previous=call('GET',path,a)
    assert [r['id'] for r in previous] == [d['entrust']]
    command={'contractNo':'UCID45-REAL-UNBOUND', 'status':'ACTIVE', 'remark':'新委托原资料'}
    row=call('POST',path,a,command)
    nid=ident(row)
    assert row['listingId'] is None and row['customerId']==owner and nid!=d['entrust']
    assert call('POST',path,a,command)==row
    call('POST',path,a,{**command,'remark':'不得隐式覆盖'},expect=409)
    call('POST',path,a,{'listingId':listing,'contractNo':'不得跳过首次登记','status':'ACTIVE'},expect=403)
    call('POST',path,b,{'entrustId':nid,'listingId':listing},expect=403)
    call('POST',path,a,{'entrustId':nid,'listingId':999999},expect=403)
    other=create_customer(a,'OWNER',61994)
    alternate_path=f'/customers/{other}/entrusts'
    unbound=call('POST',alternate_path,a,{'contractNo':'UCID45-REAL-OTHER-OWNER','status':'ACTIVE'})
    assert unbound['listingId'] is None
    call('POST',alternate_path,a,{'entrustId':ident(unbound),'listingId':listing},expect=403)
    call('POST',path,a,{'entrustId':ident(unbound),'listingId':listing},expect=403)
    assert row in call('GET',path,a) and unbound in call('GET',alternate_path,a)

    exact={'entrustId':nid,'listingId':listing}
    bound=call('POST',path,a,exact)
    assert bound=={**row,'listingId':listing}
    assert call('POST',path,a,exact)==bound
    call('POST',path,a,{'entrustId':nid,'listingId':d['private']},expect=409)
    call('POST',path,a,{'entrustId':d['entrust'],'listingId':d['private']},expect=409)
    assert call('POST',path,a,{'entrustId':d['entrust'],'listingId':listing})==previous[0]
    edited=call('POST',path,a,{'entrustId':nid,**command,'remark':'仅精确更新原委托资料'})
    assert edited=={**bound,'remark':'仅精确更新原委托资料'}
    assert call('POST',path,a,exact)==edited
    assert call('GET',alternate_path,a)==[unbound]
    assert sorted(call('GET',path,a),key=ident)==sorted([previous[0],edited],key=ident)
    d.update(nativeEntrust=edited,nativeUnboundEntrust=unbound,originalEntrust=previous[0])
    print('UCID45_REAL_OWNER_ENTRUST_CREATED_WITHOUT_LISTING_EXACT_BIND_REPLAY_AND_OTHER_DENIED_OK',flush=True)

def stores_and_users(a,b):
    x,y=(call('GET','/auth/me',token) for token in (a,b))
    assert (int(x['userId']),int(y['userId']))==(103,105)
    assert not x.get('businessAdmin',False) and not y.get('businessAdmin',False)

def check_read(a,b,d,changed):
    buyer=d['buyer']; owner=d['owner']; listing=d['private']; sale=d['sale']
    for url,test in (
      (f'/customers/{buyer}',lambda x:ident(x['profile'])==buyer),
      (f'/customers/{owner}',lambda x:ident(x['profile'])==owner),
      (f'/customers/{buyer}/follow-records',lambda x:d['follow'] in values(x)),
      (f'/customers/{buyer}/inquiries',lambda x:d['inquiry'] in values(x)),
      (f'/customers/{buyer}/favorites',lambda x:d['favorite'] in values(x)),
      (f'/listings/{listing}',lambda x:ident(x)==listing)):
        assert test(call('GET',url,a)),(phase,'本人历史确切资源未返回',url.rsplit('/',1)[-1])
        call('GET',url,b,expect=403)
    if 'entrust' in d:
        historical=f'/customers/{owner}/entrusts'
        assert d['entrust'] in values(call('GET',historical,a))
        call('GET',historical,b,expect=403)
    if 'nativeEntrust' in d:
        assert sorted(call('GET',historical,a),key=ident)==sorted([d['originalEntrust'],d['nativeEntrust']],key=ident)
        unbound_path=f"/customers/{d['nativeUnboundEntrust']['customerId']}/entrusts"
        assert call('GET',unbound_path,a)==[d['nativeUnboundEntrust']]
        call('GET',unbound_path,b,expect=403)
    for url in (f'/marketing/contents?listingId={sale}',f'/marketing/contents/search?listingId={sale}'):
        assert d['marketing'] in values(call('GET',url,a))
        assert d['marketing'] not in values(call('GET',url,b))
        if changed:
            assert d['unknownMarketing'] not in values(call('GET',url,a))
            assert d['unknownMarketing'] not in values(call('GET',url,b))
    path='/marketing/campaigns/plans/'+d['plan']['planId']
    assert call('GET',path,a)==d['plan']
    call('GET',path,b,expect=403)
    if changed:
        for actor in (a,b):
            call('GET',f"/customers/{d['unknownCustomer']}",actor,expect=403)
            call('GET',f"/listings/{d['unknownListing']}",actor,expect=403)
        assert call('GET',path+'/receipts/ucid-original-confirm',a)==d['receipt']
        call('GET',path+'/receipts/ucid-original-confirm',b,expect=403)
    return path

ready()
a=login('pilot-agent'); b=login('pilot-buyer')
stores_and_users(a,b)
state=w/'ucid-cutover-data'
if phase=='original':
    buyer=create_customer(a,'CUSTOMER',61991); owner=create_customer(a,'OWNER',61992)
    private=create_listing(a,owner,'private'); sale=create_listing(a,owner,'on-sale',True)
    # 真实 Listing RPC 核证咨询关系；顾客收藏、委托继续从客户及真实关联读取。
    q=call('POST',f'/customers/{buyer}/inquiries',a,{'listingId':sale,'requestId':'ucid-inquiry-original',
          'inquiryChannel':'OTHER','inquiryContent':'合成原咨询'})
    inquiry=ident(q)
    follow=ident(call('POST',f'/customers/{buyer}/follow-records',a,{'followType':'PHONE','content':'合成原跟进','inquiryId':inquiry}))
    favorite=ident(call('POST',f'/customers/{buyer}/favorites',a,{'listingId':sale,'favoriteSource':'MANUAL','remark':'合成原收藏'}))
    # 现有未闭环的委托写入不作为 UCID 验收绕行；确切带挂牌的写入仍须按原授权规则拒绝。
    call('POST',f'/customers/{owner}/entrusts',a,{'listingId':sale,'contractNo':'SYNTHETIC-DENIED',
                                                'status':'ACTIVE'},expect=403)
    content=market(a,sale,'原件')
    assert call('POST',f'/marketing/campaigns/contents/{content}/review',a,{'auditStatus':'APPROVED'})['auditStatus']=='APPROVED'
    original=call('POST','/marketing/campaigns/prepare',a,plan(content,'ucid-original-prepare'))
    assert original['dataMode']=='SIMULATED' and original['status']=='PREPARED'
    readback=call('GET','/marketing/campaigns/plans/'+original['planId'],a)
    assert all(readback[k]==original[k] for k in ('planId','contentId','contentHash','snapshotHash','planVersion','status','dataMode'))
    original=readback
    call('POST','/marketing/campaigns/prepare',b,plan(content,'ucid-peer-denied'),expect=403)
    d={'buyer':buyer,'owner':owner,'private':private,'sale':sale,'follow':follow,'inquiry':inquiry,'favorite':favorite,
       'marketing':content,'plan':original,
       'unknownCustomer':create_customer(a,'CUSTOMER',61993),'unknownListing':create_listing(a,owner,'unknown'),
       'unknownMarketing':market(a,sale,'待核样本')}
    with state.open('x') as f:json.dump(d,f)
    check_read(a,b,d,False)
    print('UCID45_REAL_ORIGINAL_CUSTOMER_LISTING_MARKETING_OWNERS_AND_PEER_DENIAL_OK',flush=True)
else:
    d=json.loads(state.read_text())
    if phase=='original-history':
        assert d.get('entrust')==9882
        check_read(a,b,d,False)
        print('UCID45_REAL_ORIGINAL_READ_OF_SCOPED_SYNTHETIC_HISTORICAL_ENTRUST_NOT_WRITE_OK',flush=True)
    elif phase=='candidate':
        admin=login('pilot-admin')
        unauth=call('PUT','/auth/authorization/users/103/broker-identity',b,{'brokerId':7441},expect=403)
        assert unauth is not None
        assert int(call('PUT','/auth/authorization/users/103/broker-identity',admin,{'brokerId':7441})['brokerId'])==7441
        assert int(call('PUT','/auth/authorization/users/105/broker-identity',admin,{'brokerId':401})['brokerId'])==401
        a,b=login('pilot-agent'),login('pilot-buyer')
        stores_and_users(a,b)
        exact={'requestId':'ucid-original-confirm','expectedPlanVersion':d['plan']['planVersion'],
               'expectedSnapshotHash':d['plan']['snapshotHash']}
        url='/marketing/campaigns/plans/'+d['plan']['planId']+'/confirm'
        call('POST',url,b,exact,expect=403)
        receipt=call('POST',url,a,exact)
        assert receipt['dataMode']=='SIMULATED' and receipt['requestId']=='ucid-original-confirm'
        assert receipt['planId']==d['plan']['planId'] and call('POST',url,a,exact)==receipt
        # 查询同一已办计划的当前状态；不把真实确认后的状态变化当成原稿被覆盖。
        confirmed=call('GET',url.removesuffix('/confirm'),a)
        assert all(confirmed[k]==d['plan'][k] for k in ('planId','contentId','contentHash','snapshotHash','planVersion'))
        d.update(receipt=receipt,confirmCommand=exact,plan=confirmed)
        verify_native_entrust_write(a,b,d)
        state.write_text(json.dumps(d))
        check_read(a,b,d,True)
        print('UCID45_REAL_CANDIDATE_BROKER_REASSIGNED_BUT_EXPLICIT_UCID_AND_CAMPAIGN_RECEIPT_RETAINED_OK',flush=True)
    elif phase in ('rollback','restored','cold'):
        path=check_read(a,b,d,True)
        if phase=='restored':
            assert call('POST',path+'/confirm',a,d['confirmCommand'])==d['receipt']
            call('POST',path+'/confirm',b,d['confirmCommand'],expect=403)
        print('UCID45_REAL_'+phase.upper()+'_THREE_DOMAIN_UCID_ORIGINAL_RECEIPT_READ_AND_OTHER_DENIED_OK',flush=True)
    else:
        raise ValueError('未知 UCID 验收阶段')
