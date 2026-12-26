"""单一回环原生交接案：真实网关动作从已认证用户读取同版清单，不从数据库取确认摘要。"""
from datetime import datetime,timezone,timedelta
import hashlib
import json
from pathlib import Path
import struct
import sys
import time
import uuid
import zlib
from urllib import error, request

port,w,phase=sys.argv[1:]
w=Path(w)
assert (w/'hr-full-isolated').is_file() and port.isdecimal() and 1024<int(port)<65536
opener=request.build_opener(request.ProxyHandler({}))
base=f'http://127.0.0.1:{port}'
library='/marketing/draft-images/library/imports'
nonempty=(w/'hr-full-nonempty').is_file()

def raw(method,path,token=None,payload=None,mime=None,timeout=16):
    headers={}
    if token:headers['Authorization']='Bearer '+token
    if mime:headers['Content-Type']=mime
    req=request.Request(base+path,payload,headers,method=method)
    try:
        with opener.open(req,timeout=timeout) as res:return res.status,res.read()
    except error.HTTPError as exc:return exc.code,exc.read()

def call(method,path,token=None,body=None,expect=200,raw_body=None,mime=None):
    if body is not None:raw_body=json.dumps(body,ensure_ascii=False).encode();mime='application/json'
    status,reply=raw(method,path,token,raw_body,mime)
    try: parsed=json.loads(reply)
    except ValueError: parsed={}
    assert status==expect,(phase,method,path.split('?')[0],status,parsed.get('code'))
    if expect in (200,202) and 'success' in parsed:
        assert parsed['success'] is True,parsed.get('code')
        return parsed['data']
    return parsed

def login(name):
    return call('POST','/auth/login',body={'username':name,'password':(w/'pass').read_text().strip()})['accessToken']

def await_gateway():
    end=time.monotonic()+120
    while time.monotonic()<end:
        try:
            if raw('GET','/auth/health')[0]==200:return
        except OSError:pass
        time.sleep(.22)
    raise AssertionError('隔离网关/Auth未就绪')

def png(red=0x45):
    def chunk(k,d):
        p=k+d
        return struct.pack('>I',len(d))+p+struct.pack('>I',zlib.crc32(p))
    return b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',1,1,8,2,0,0,0))+chunk(b'IDAT',zlib.compress(bytes((0,red,0x13,0x91))))+chunk(b'IEND',b'')

await_gateway()
if phase.startswith('workgrant-legacy-'):
    import runpy
    runpy.run_path(str(Path(__file__).with_name('packaged-formal-hr-legacy-work-grant.py')),init_globals={
        'w':w,'phase':phase,'login':login,'call':call,'raw':raw,'png':png})
    sys.exit(0)
if (w/'hr-full-linked').is_file():
    import runpy
    runpy.run_path(str(Path(__file__).with_name('packaged-formal-hr-linked-save.py')),init_globals={
       'w':w,'phase':phase,'port':port,'login':login,'call':call,'raw':raw,'png':png})
    sys.exit(0)
if phase=='seed':
    admin=login('pilot-admin')
    for uid in (103,105):call('POST','/auth/authorization/organizations/881/members',admin,{'userId':uid,'primary':True})
    call('POST','/auth/authorization/organizations/882/members',admin,{'userId':214,'primary':True})
    old=login('pilot-agent')
    profile=call('POST','/customers',old,{'profileType':'CUSTOMER','name':'合成履历档案','mobile':'00000000043'})
    p=profile.get('customerId',profile.get('id'));assert p
    side={}
    if not nonempty:
        call('DELETE',f'/customers/{p}',old)
    else:
        receiver=login('pilot-buyer')
        seller=call('POST','/customers',receiver,{'profileType':'OWNER','name':'合成挂牌业主','mobile':'00000000044'})
        house=call('POST','/listings',receiver,{'ownerCustomerId':int(seller['id']),'requestId':'hr-same-case-listing',
                 'title':'合成原店挂牌','address':'合成原店地址','communityName':'合成小区','districtCode':'440106','layout':'2室','area':85,'totalPrice':100, 'projectName':'packaged-formal-hr-probe合成项目','projectAddress':'packaged-formal-hr-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('hr-same-case-listing')})
        lid=int(house['id'])
        ls=f'/listings/{lid}/listing-applications'
        opened=call('POST',ls,receiver,{'requestId':'hr-same-case-open','expectedVersion':int(house['version'])})
        approved=call('POST',ls+'/'+opened['applicationId']+'/review',login('pilot-review'),{
            'requestId':'hr-same-case-listing-review','expectedSubmittedVersion':int(house['version']),'decision':'APPROVE'})
        assert approved['listingStatus']=='ON_SALE'
        view=call('GET',f'/listings/{lid}',receiver)
        version=int(view.get('version',approved.get('listingVersion',int(house['version'])+1)))
        inquiry=call('POST',f'/customers/{p}/inquiries',old,{'listingId':lid,'requestId':'hr-same-case-inquiry',
            'inquiryChannel':'OTHER','inquiryContent':'合成客户本人未结问询'})
        assert inquiry['status']=='OPEN' and inquiry['validationState']=='CONFIRMED' and int(inquiry['checkedListingVersion'])==version
        planned=(datetime.now(timezone.utc)+timedelta(days=3)).replace(microsecond=0).isoformat(timespec='milliseconds').replace('+00:00','Z')
        body={'inquiryId':int(inquiry['id']),'expectedListingVersion':version,'requestId':'hr-same-case-formal','plannedAt':planned}
        appointment=call('POST',f'/listings/{lid}/viewing-appointments',old,body)
        assert appointment['originalStatus']=='SCHEDULED' and int(appointment['inquiryId'])==int(inquiry['id'])
        side={'listing':lid,'inquiry':int(inquiry['id']),'appointment':appointment['appointmentId'],'planned':appointment['plannedAt']}
        print('HR_FORMAL_NATIVE_REAL_OPEN_CUSTOMER_INQUIRY_AND_SIGNED_APPOINTMENT_ORIGIN_OK',flush=True)
    imported=call('POST',library+'?requestId=hr-formal-one-private-fixture',old,raw_body=png(),mime='image/png')
    assert imported['visibility']=='PRIVATE' and imported['publishable'] is False
    image=imported['image']
    assert image['version']==1 and len(image['contentHash'])==64
    (w/'hr-full-data').write_text(json.dumps({'profile':str(p),'image':image,**side}))
    if not nonempty: print('HR_FORMAL_NATIVE_TRUE_OLD_STORE_AND_ONE_PRIVATE_WITH_REAL_CLOSED_CUSTOMER_OK',flush=True)
else:
    assert phase in ('warm','cold','prepare-negative','resume')
    case=str(uuid.UUID((w/'hr-full-one-case-ref').read_text()))
    facts=json.loads((w/'hr-full-data').read_text())
    image=facts['image']
    path=library+'/'+str(uuid.UUID(image['imageUuid']))
    exact=path+'/versions/1/'+image['contentHash']
    old=login('pilot-agent')
    receiver=login('pilot-buyer')
    reviewer=login('pilot-hr-custodian')
    other=login('pilot-review')
    external=login('pilot-hr-outsider')
    casebase=f'/marketing/handoff/cases/{case}/versions'
    if nonempty:
        profile='/customers/'+facts['profile']
        inquiries=profile+'/inquiries'
        appointment=f"/listings/{facts['listing']}/viewing-appointments/{facts['appointment']}"
        cancel_key={'requestId':'hr-full-cold-actual-recipient','reason':'同案接手人处理本预约'}
        # 旁人没有这套房的真实权利，知道 UUID 不授任何操作权。
        call('GET',appointment,external,expect=403)
        call('POST',appointment+'/cancel',external,cancel_key,expect=403)
    def case_view(v,token):return call('GET',f'{casebase}/{v}/participant-list?handoff=hr',token)
    def act(action,who,key,expect=200,version=None,proof=None):
        return call('POST',f"{casebase}/{version or facts['version']}/{action}",who,
                expect=expect,raw_body=(str(key)+'\n'+(proof or facts['manifest'])+'\n').encode('ascii'),mime='text/plain')
    if phase in ('warm','prepare-negative'):
        # 轮询只是等待中枢按真实四域逐一归档；没有从物理表读取摘要或回填 case_version。
        until=time.monotonic()+125
        while True:
            status,_=raw('GET',casebase+'/0/participant-list?handoff=hr',receiver)
            if status==200:break
            assert status in (403,409,503) and time.monotonic()<until,('未取得真四域当前归档',status)
            time.sleep(.8)
        public=case_view(0,receiver)
        check=case_view(public['archiveVersion'],reviewer)
        assert public['state']=='FROZEN' and public['confirmable'] is True and check['confirmable'] is False
        assert check['archiveVersion']==public['archiveVersion'] and check['listDigest']==public['listDigest']
        families=['CUSTOMER_PROFILES','CUSTOMER_OPEN_INQUIRIES','LISTING_APPOINTMENTS_AND_OTHER_WORK','MARKETING_MATERIALS'] if nonempty else ['MARKETING_MATERIALS']
        assert len(public['coveredFamilies'])==19 and [r['family'] for r in public['items']]==families
        assert image['imageUuid'] not in json.dumps(public) and image['contentHash'] not in json.dumps(public)
        facts.update({'version':public['archiveVersion'],'manifest':public['listDigest'],'accept':str(uuid.uuid4()),'approve':str(uuid.uuid4())})
        (w/'hr-full-data').write_text(json.dumps(facts))
        call('GET',casebase+'/0/participant-list?handoff=hr',other,expect=403)
        call('GET',casebase+'/0/participant-list?handoff=hr',external,expect=403)
        call('GET',casebase+'/0/participant-list?handoff=hr',old,expect=403)
        call('GET',casebase+'/'+str(facts['version']+1)+'/participant-list?handoff=hr',receiver,expect=403)
        call('GET',path,receiver,expect=404)
        assert raw('GET',exact,old)[0]==200
        act('approve',reviewer,uuid.uuid4(),409)
        if nonempty:
            assert any(int(x['id'])==facts['inquiry'] for x in call('GET',inquiries,old))
            call('GET',profile,receiver,expect=403)
            call('GET',appointment,receiver,expect=403)
        act('accept',old,uuid.uuid4(),403)
        act('accept',receiver,uuid.uuid4(),409,proof='0'*64)
        assert act('accept',receiver,facts['accept'])['state']=='ACCEPTED'
        assert act('accept',receiver,facts['accept'])['state']=='ACCEPTED'
        act('approve',other,uuid.uuid4(),403)
        call('GET',path,receiver,expect=404)
        if phase=='prepare-negative':
            assert nonempty
            rejected=act('approve',reviewer,facts['approve'],503)
            assert rejected.get('code')=='AUTHORIZATION_UNAVAILABLE'
            call('GET',profile,receiver,expect=403)
            call('GET',appointment,receiver,expect=403)
            call('GET',path,receiver,expect=404)
            sys.exit(0)
        assert act('approve',reviewer,facts['approve'])['state']=='COMPLETE'
        print('HR_FORMAL_NATIVE_REAL_GATEWAY_ONE_VERSION_RECIPIENT_INDEPENDENT_REVIEW_AUTO_EFFECT_OK',flush=True)
    if phase=='resume':act('approve',reviewer,uuid.uuid4(),409)
    assert act('approve',reviewer,facts['approve'])['state']=='COMPLETE'
    if phase=='resume':print('HR_FORMAL_NATIVE_SAME_VERSION_REVIEW_RECOVERED_AFTER_REAL_PREPARE_ROLLBACK_OK',flush=True)
    act('approve',reviewer,uuid.uuid4(),409)
    call('GET',path,old,expect=403)
    managed=call('GET',path,receiver)
    assert managed['visibility']=='PRIVATE' and managed['publishable'] is False and managed['image']==image
    good=raw('GET',exact,receiver)
    assert good[0]==200 and hashlib.sha256(good[1]).hexdigest()==image['contentHash']
    call('GET',path,external,expect=404)
    call('GET','/marketing/draft-images/library/'+image['imageUuid'],receiver,expect=404)
    if nonempty:
        call('GET',profile,receiver)
        assert any(int(x['id'])==facts['inquiry'] and x['status']=='OPEN' for x in call('GET',inquiries,receiver))
        call('GET',profile,old,expect=403)
        call('GET',inquiries,old,expect=403)
        call('GET',appointment,old,expect=403)
        ap=call('GET',appointment,receiver)
        assert ap['status']=='SCHEDULED' and ap['appointmentId']==facts['appointment'] and ap['plannedAt']==facts['planned']
        if phase=='cold':
            call('POST',appointment+'/cancel',old,cancel_key,expect=403)
            done=call('POST',appointment+'/cancel',receiver,cancel_key)
            assert done['appointmentId']==facts['appointment'] and done['originalStatus']=='CANCELLED'
            assert call('POST',appointment+'/cancel',receiver,cancel_key)==done
            assert call('GET',appointment,receiver)['status']=='CANCELLED'
        print('HR_FORMAL_NATIVE_ACTIVE_CUSTOMER_APPOINTMENT_AND_PRIVATE_SAME_CASE_'+('WARM' if phase=='resume' else phase.upper())+'_OK',flush=True)
    else:
        print('HR_FORMAL_NATIVE_FOUR_DOMAIN_SAME_CASE_PRIVATE_EFFECT_'+phase.upper()+'_OK',flush=True)
