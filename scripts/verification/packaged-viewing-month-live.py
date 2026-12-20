"""仅合成隔离：真 Gateway/Auth/Customer/Listing，跨月正式审批与版本冷验。"""
from datetime import datetime, timezone
from pathlib import Path
from urllib import request, error
import json, sys, time, uuid

port, secret, cache, phase, occurred, period = sys.argv[1:]
cache = Path(cache)
password = Path(secret).read_text().strip()
client = request.build_opener(request.ProxyHandler({}))
base = '/customers/viewing-history/requests'
old = base + '/mine/months/' + period
versions = old + '/versions/'
current = '/customers/actual-viewing-summary/mine/current-month/v1'
temporary = 'b228504e-1177-4e90-bfbf-7f49d9baf831'
ordinary = '/customers/temporary-buyers/' + temporary + '/actual-viewings'

def hit(path, token=None, body=None, status=200, method=None, raw=False):
    h = {'Content-Type':'application/json'}
    if token: h['Authorization'] = 'Bearer ' + token
    req = request.Request('http://127.0.0.1:' + port + path, None if body is None else json.dumps(body).encode(), h, method=method)
    try:
        with client.open(req,timeout=20) as response: code,payload = response.status,json.load(response)
    except error.HTTPError as response:
        code = response.code
        data = response.read()
        payload = json.loads(data) if data else {}
    assert code == status, (path,code,payload.get('code'))
    if code!=200: return payload
    if raw: return payload
    assert payload.get('success') is True, (path,payload.get('code'))
    return payload.get('data')

def login(user):
    return hit('/auth/login',body={'username':user,'password':password})['accessToken']

def count(path,who,num):
    stats=hit(path,who)
    assert stats['eligibleTrips']==stats['eligibleListings']==num
    assert stats['anomalyListings']==stats['unclassifiedListings']==0

until=time.monotonic()+150
while True:
    try:
        hit('/auth/health'); owner=login('pilot-agent'); hit(current,owner); break
    except (OSError,ValueError,AssertionError) as exc:
        if isinstance(exc,AssertionError) and exc.args and isinstance(exc.args[0],tuple) and exc.args[0][1] not in (502,503,504): raise
        assert time.monotonic()<until,'隔离 HTTP 入口未就绪'
        time.sleep(.5)

manager = login('pilot-history-manager')
wrong_manager = login('pilot-exact-manager')
foreign = login('pilot-other')

if phase=='warm':
    admin=login('pilot-admin')
    attached=hit('/auth/authorization/organizations/881/members',admin,{'userId':109,'primary':True},raw=True)
    assert attached['eventId']
    manager=login('pilot-history-manager')
    count(current,owner,0); count(old,owner,0)
    hit(versions+'latest',owner,status=403)
    current_when=datetime.now(timezone.utc).isoformat(timespec='milliseconds')
    new=hit(ordinary,owner,{'requestId':'a7-live-current-original','items':[{'listingId':66802,'expectedListingVersion':1,'occurredAt':current_when}]})
    item,=new['items']
    assert item['businessCountEligible'] is True and item['timeBasis']=='ON_SALE_AT_CHECK'
    count(current,owner,1)
    stamp=round(datetime.fromisoformat(new['recordedAt'].replace('Z','+00:00')).timestamp()*1000)
    body={'requestId':'a7-live-correction','expectedRevision':0,'buyerKind':'TEMPORARY','buyerRef':temporary,'actualConfirmed':True,
          'sourceTripId':new['tripId'],'sourceRecordedMs':stamp,'correctionReason':'隔离核对发生月份',
          'items':[{'listingId':66802,'listingVersion':1,'occurredMs':int(occurred)}]}
    case=hit(base,owner,body)
    assert case['state']=='PENDING' and case['businessMonth']==period and case['recordedMs']==stamp
    uuid.UUID(case['caseId'])
    count(current,owner,0); count(old,owner,0)
    hit(versions+'latest',owner,status=403)
    decision=base+'/'+case['caseId']+'/decision'
    original_approve={'requestId':'a7-live-premature','expectedRevision':1,'action':'APPROVE'}
    hit(decision,wrong_manager,original_approve,status=403)
    returned=hit(decision,manager,{'requestId':'a7-live-return','expectedRevision':1,'action':'RETURN','reason':'明确提交退回'})
    assert returned['state']=='RETURNED'
    count(current,owner,0); count(old,owner,0)
    hit(versions+'latest',owner,status=403)
    second={**body,'requestId':'a7-live-resubmit','expectedRevision':1,'correctionReason':'已核对旧发生月'}
    revised=hit(base+'/'+case['caseId']+'/resubmit',owner,second)
    assert revised['state']=='PENDING' and revised['revision']==2
    hit(decision,manager,original_approve,status=409)
    approval={'requestId':'a7-live-approval','expectedRevision':2,'action':'APPROVE'}
    sealed=hit(decision,manager,approval)
    assert sealed['state']=='SEALED' and sealed['recordedMs']==stamp and sealed['sealedMs']>0
    assert hit(decision,manager,approval)==sealed
    count(current,owner,0); count(old,owner,1)
    report1=hit(versions+'1',owner); report2=hit(versions+'latest',owner)
    assert report1['version']==1 and report1['stage']=='BEFORE' and report1['summary']['eligibleListings']==0
    assert report2['version']==2 and report2['stage']=='AFTER' and report2['summary']['eligibleListings']==1
    assert report1['approvalCaseId']==report2['approvalCaseId']==case['caseId']
    assert report1['approvalRevision']==report2['approvalRevision']==2
    hit(versions+'1',foreign,status=403); hit(versions+'2',manager,status=403)
    assert hit(ordinary+'/'+new['tripId'],owner)==new
    cache.write_text(json.dumps({'case':case,'body':body,'sealed':sealed,'decision':decision,'approval':approval,'report1':report1,'report2':report2,'original':new}))
else:
    assert phase=='cold'
    saved=json.loads(cache.read_text())
    assert hit(versions+'1',owner)==saved['report1']
    assert hit(versions+'2',owner)==hit(versions+'latest',owner)==saved['report2']
    assert hit(saved['decision'],manager,saved['approval'])==saved['sealed']
    assert hit(base,owner,saved['body'])==saved['case']
    assert hit(ordinary+'/'+saved['original']['tripId'],owner)==saved['original']
    count(current,owner,0);count(old,owner,1)
    hit(versions+'2',foreign,status=403); hit(versions+'2',manager,status=403)
print('VIEWING_HISTORY_FULL_NATIVE_'+phase.upper()+'_REAL_AUTH_LISTING_SAME_CASE_OK',flush=True)
