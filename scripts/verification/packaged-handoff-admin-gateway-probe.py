"""只用回环签名网关；不输出凭据、联系人、原档或咨询正文。"""
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import runpy
import sys
import time
from urllib import error, request
import uuid

port, phase, secret, marketing = sys.argv[1:]
base = runpy.run_path(str(Path(__file__).with_name('packaged-signing-draft-day-store-probe.py')))
call, login = base['call'], base['login']
client = request.build_opener(request.ProxyHandler({}))
cache = Path(secret).parent / 'isolated-handoff-admin-facts.json'
assign_path = '/marketing/handoff/assignments'
duty_path = '/marketing/handoff/duty-verifications'


def write(path, body, token, expected):
    req = request.Request(f'http://127.0.0.1:{port}'+path, body.encode('ascii'),
                          {'Content-Type':'text/plain','Authorization':'Bearer '+token}, method='POST')
    try:
        with client.open(req, timeout=30) as response:
            status, obj = response.status, json.load(response)
    except error.HTTPError as failure:
        try: obj = json.load(failure)
        except ValueError: obj = {}
        status = failure.code
    assert status==expected, (phase, path, status, obj.get('code'), (obj.get('data') or {}).get('state'))
    if expected==200:
        assert obj['success'] is True
        return obj['data']
    return obj


def request_body(action, event, previous=0):
    now=datetime.now(timezone.utc).replace(microsecond=0)
    valid_from=(now-timedelta(seconds=2)).strftime('%Y-%m-%dT%H:%M:%SZ')
    expires=(now+timedelta(hours=1)).strftime('%Y-%m-%dT%H:%M:%SZ')
    code=(f'handoff-move:{event}:1' if action=='ASSIGN' else f'handoff-duty:{event}')
    return '\n'.join(['marketing-handoff-registration-v1',action,'103' if action=='ASSIGN' else '0','105',str(previous),code,valid_from,expires])


def wait_ready():
    until=time.monotonic()+150
    while True:
        try:
            with client.open(f'http://127.0.0.1:{marketing}/marketing/health', timeout=3) as r:
                assert r.status==200 and json.load(r)['success'] is True
            return login('pilot-handoff-admin')
        except (OSError, AssertionError, KeyError, ValueError):
            if time.monotonic()>=until: raise
            time.sleep(.5)


specialist=wait_ready()
if phase=='disabled':
    nonexistent=str(uuid.uuid4())
    write(assign_path,request_body('ASSIGN',nonexistent),specialist,404)
    write(duty_path,request_body('VERIFY_DUTY',nonexistent),specialist,404)
    call(f'/marketing/handoff/cases/{nonexistent}/versions/1/participant-list',token=specialist,expected=404)
    print('HANDOFF_ADMIN_EXACT_ROUTES_DEFAULT_OFF_OK',flush=True)
    sys.exit(0)

owner, receiver, org_admin=map(login,('pilot-agent','pilot-buyer','pilot-admin'))
if phase=='prepare':
    membership='/auth/authorization/organizations/881/members'
    call(membership,{'userId':103,'primary':True},org_admin)
    call(membership,{'userId':105,'primary':True},org_admin)
    owner=login('pilot-agent')
    customer=call('/customers',{'profileType':'CUSTOMER','name':'隔离接手首看客户','mobile':'00000000291'},owner)
    listing=call('/listings',{'ownerCustomerId':70001,'requestId':'isolated-handoff-origin-listing',
        'title':'隔离合成房源','address':'隔离地址','communityName':'隔离小区','districtCode':'440106','layout':'3室2厅','area':110,'totalPrice':100},owner)
    root=f"/listings/{listing['id']}/listing-applications"
    opened=call(root,{'requestId':'isolated-handoff-origin-listing-review','expectedVersion':0},owner)
    sold=call(root+'/'+opened['applicationId']+'/review',{'requestId':'isolated-handoff-origin-listing-approved','expectedSubmittedVersion':0,
              'decision':'APPROVE'},login('pilot-review'))
    assert sold['listingStatus']=='ON_SALE'
    inquiry=call(f"/customers/{customer['id']}/inquiries",{'listingId':int(listing['id']),'requestId':'isolated-handoff-origin-inquiry',
               'inquiryChannel':'OTHER','inquiryContent':'隔离开放咨询'},owner)
    assert inquiry['status']=='OPEN' and inquiry['validationState']=='CONFIRMED'
    moved=call(membership+'/103/organization',{'targetOrgId':882},org_admin,method='PUT')
    event=str(uuid.UUID(moved['eventId']))
    cache.write_text(json.dumps({'event':event,'customer':customer['id'],'inquiry':inquiry['id']},ensure_ascii=True))
    print('HANDOFF_ADMIN_GATEWAY_REAL_ORIGINAL_CUSTOMER_INQUIRY_AND_MOVEMENT_OK',flush=True)
    sys.exit(0)

facts=json.loads(cache.read_text())
if phase=='register':
    event=facts['event']; forged=str(uuid.uuid4())
    duties=request_body('VERIFY_DUTY',event); assign=request_body('ASSIGN',event)
    write(duty_path,duties,org_admin,403)
    write(duty_path,duties,receiver,403)
    write(assign_path,assign,receiver,403)
    write(duty_path,request_body('VERIFY_DUTY',forged),specialist,403)
    write(assign_path,request_body('ASSIGN',forged),specialist,403)
    write(assign_path,assign,specialist,409)
    assert write(duty_path,duties,specialist,200)=={'state':'DUTY_RECORDED'}
    result=write(assign_path,assign,specialist,200)
    assert result['state']=='INCOMPLETE_INVENTORY' and result['confirmable'] is False and int(result['archiveVersion'])>=1
    UUID=str(uuid.UUID(result['caseRef']))
    assert UUID!=event and UUID!='00000000-0000-0032-0000-000000000067'
    replay=write(assign_path,assign,specialist,200)
    assert replay==result
    facts['case']=UUID; facts['version']=result['archiveVersion']
    cache.write_text(json.dumps(facts,ensure_ascii=True))
    print('HANDOFF_ADMIN_ACTUAL_DUTY_ASSIGN_AUTO_FIRST_VIEW_IDEMPOTENT_OK',flush=True)
else:
    assert phase in ('warm','cold')
    def target(case=facts['case'],version=facts['version']):
        return f'/marketing/handoff/cases/{case}/versions/{version}/participant-list'
    first=call(target(),token=owner); second=call(target(),token=receiver)
    assert first==second and first['caseRef']==facts['case'] and int(first['archiveVersion'])==int(facts['version'])
    assert first['state']=='INCOMPLETE_INVENTORY' and first['confirmable'] is False and len(first['items'])==1
    assert set(first['items'][0])=={'opaqueRef','versionDigest'} and all(len(v)==64 for v in first['items'][0].values())
    assert set(first['unprovenSources'])=={'CUSTOMER_FULL_INVENTORY','OTHER_DOMAINS'}
    call(target(),token=specialist,expected=403)
    call(target(),token=org_admin,expected=403)
    call(target(),token=login('pilot-review'),expected=403)
    call(target(case='00000000-0000-0032-0000-000000000067'),token=receiver,expected=403)
    call(target(version=int(facts['version'])+1),token=receiver,expected=403)
    call(target(),expected=401)
    if phase=='warm':
        facts['list']=first; cache.write_text(json.dumps(facts,ensure_ascii=True))
    else: assert first==facts['list']
    print('HANDOFF_ADMIN_CASE_PARTICIPANT_ONLY_'+phase.upper()+'_OK',flush=True)
