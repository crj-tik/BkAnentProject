"""只用回环签名网关；不输出凭据、联系人、原档或咨询正文。"""
from datetime import datetime, timedelta, timezone
import json
import os
import re
import struct
import zlib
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
private_probe = os.getenv('BK_HANDOFF_ADMIN_PRIVATE_IMAGES_PROBE') == '1'
imports = '/marketing/draft-images/library/imports'


def private_upload(label, owner):
    def chunk(kind, data):
        packet=kind+data
        return struct.pack('>I',len(data))+packet+struct.pack('>I',zlib.crc32(packet))
    # 真实纯合成 1x1 PNG，不读取/输出任何用户素材。
    png=b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',1,1,8,2,0,0,0))
    png+=chunk(b'IDAT',zlib.compress(b'\x00\x31\x92\x37'))+chunk(b'IEND',b'')
    command=request.Request(f'http://127.0.0.1:{port}{imports}?requestId={label}',png,
        {'Authorization':'Bearer '+owner,'Content-Type':'image/png'},method='POST')
    try:
        with client.open(command,timeout=18) as response:
            obj=json.load(response)
    except error.HTTPError as rejected:
        raise AssertionError(('private upload',rejected.code)) from None
    assert obj['success'] is True
    row=obj['data']
    assert row['sourceKind']=='EXTERNAL_UPLOAD' and row['visibility']=='PRIVATE' and row['publishable'] is False
    return row['image']


def private_shape(view, images):
    assert view['state']=='INCOMPLETE_INVENTORY' and view['confirmable'] is False and len(view['items'])==2
    encoded=json.dumps(view,ensure_ascii=True)
    for image in images:
        assert image['imageUuid'] not in encoded and image['contentHash'] not in encoded
    for item in view['items']:
        assert set(item)=={'opaqueRef','versionDigest'} and all(re.fullmatch('[a-f0-9]{64}',v) for v in item.values())
    assert 'https:' not in encoded and 'imageUuid' not in encoded and 'contentHash' not in encoded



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
        'title':'隔离合成房源','address':'隔离地址','communityName':'隔离小区','districtCode':'440106','layout':'3室2厅','area':110,'totalPrice':100, 'projectName':'packaged-handoff-admin-gateway-probe合成项目','projectAddress':'packaged-handoff-admin-gateway-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('isolated-handoff-origin-listing')},owner)
    root=f"/listings/{listing['id']}/listing-applications"
    opened=call(root,{'requestId':'isolated-handoff-origin-listing-review','expectedVersion':0},owner)
    sold=call(root+'/'+opened['applicationId']+'/review',{'requestId':'isolated-handoff-origin-listing-approved','expectedSubmittedVersion':0,
              'decision':'APPROVE'},login('pilot-review'))
    assert sold['listingStatus']=='ON_SALE'
    inquiry=call(f"/customers/{customer['id']}/inquiries",{'listingId':int(listing['id']),'requestId':'isolated-handoff-origin-inquiry',
               'inquiryChannel':'OTHER','inquiryContent':'隔离开放咨询'},owner)
    assert inquiry['status']=='OPEN' and inquiry['validationState']=='CONFIRMED'
    pre=private_upload('handoff-private-pre-move',owner) if private_probe else None
    peer=private_upload('handoff-private-receiver-own',login('pilot-buyer')) if private_probe else None
    moved=call(membership+'/103/organization',{'targetOrgId':882},org_admin,method='PUT')
    event=str(uuid.UUID(moved['eventId']))
    facts={'event':event,'customer':customer['id'],'inquiry':inquiry['id']}
    if private_probe:
        post=private_upload('handoff-private-post-move',login('pilot-agent'))
        assert len({i['imageUuid'] for i in (pre,peer,post)})==3
        assert len({i['contentHash'] for i in (pre,peer,post)})==1
        facts['images']=[pre,peer,post]
        print('HANDOFF_PRIVATE_SOURCE_THREE_REAL_UPLOADS_SHARED_BYTES_NOT_SHARED_RIGHTS_OK',flush=True)
    cache.write_text(json.dumps(facts,ensure_ascii=True))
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
    if private_probe: facts['assignmentCommand']=assign
    cache.write_text(json.dumps(facts,ensure_ascii=True))
    print('HANDOFF_ADMIN_ACTUAL_DUTY_ASSIGN_AUTO_FIRST_VIEW_IDEMPOTENT_OK',flush=True)
else:
    def target(case=facts['case'],version=facts['version']):
        return f'/marketing/handoff/cases/{case}/versions/{version}/participant-list'
    if phase=='drift' and private_probe:
        after=private_upload('handoff-private-after-first-view',owner)
        advanced=write(assign_path,facts['assignmentCommand'],specialist,200)
        assert advanced['caseRef']==facts['case'] and int(advanced['archiveVersion'])>int(facts['version'])
        call(target(),token=receiver,expected=403)
        facts['version']=advanced['archiveVersion']; facts['images'].append(after)
        new=call(target(version=facts['version']),token=receiver)
        assert new==call(target(version=facts['version']),token=owner)
        private_shape(new,facts['images'])
        assert new['listDigest']!=facts['list']['listDigest']
        cache.write_text(json.dumps(facts,ensure_ascii=True))
        print('HANDOFF_PRIVATE_FIRST_VIEW_REAL_ARCHIVE_DRIFT_OLD_VERSION_DENIED_OK',flush=True)
        sys.exit(0)
    if phase=='revoke' and private_probe:
        # 单独验证在岗失权即禁读；不为接任者创建第二单，也不更改旧办结状态。
        call('/auth/authorization/organizations/881/members/105',token=org_admin,method='DELETE')
        call(target(),token=owner,expected=403)
        call(target(),token=login('pilot-buyer'),expected=403)
        print('HANDOFF_PRIVATE_FIRST_VIEW_RECEIVER_CURRENT_SCOPE_LOST_DENIED_OK',flush=True)
        sys.exit(0)
    assert phase in ('warm','cold')
    first=call(target(),token=owner); second=call(target(),token=receiver)
    assert first==second and first['caseRef']==facts['case'] and int(first['archiveVersion'])==int(facts['version'])
    if private_probe:
        private_shape(first,facts['images'])
        pre=facts['images'][0]
        raw=imports+'/'+pre['imageUuid']
        assert call(raw,token=owner)['image']==pre
        call(raw,token=receiver,expected=404)
        call(raw+'/versions/1/'+pre['contentHash'],token=receiver,expected=404)
        print('HANDOFF_PRIVATE_FIRST_VIEW_'+phase.upper()+'_SAME_VERSION_NO_RAW_IMAGE_OK',flush=True)
    else:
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
