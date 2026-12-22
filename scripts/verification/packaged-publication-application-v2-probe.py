"""仅由原生回环单栈执行。业务草稿、审核、授权和申请均走真实 Gateway；不触发 MQ。"""
import hashlib
import http.client
import json
import pathlib
import struct
import subprocess
import zlib
import runpy
import sys
import time
import uuid
from datetime import datetime,timedelta,timezone

here=pathlib.Path(__file__).parent
argv=sys.argv[:]
_,port,directory,stage=argv
w=pathlib.Path(directory)
try:
    sys.argv=[argv[0],port,'application-v2',str(w/'pass')]
    fixture=runpy.run_path(str(here/'packaged-signing-draft-day-store-probe.py'))
finally:
    sys.argv=argv
call,login=fixture['call'],fixture['login']
target=(w/'application-v2-target').read_text().strip()

def readiness(path, expected, valid, token=None):
    deadline=time.monotonic()+36
    while True:
        conn=http.client.HTTPConnection('127.0.0.1',int(port),timeout=2)
        try:
            conn.request('GET',path,headers={'Authorization':'Bearer '+token} if token else {})
            response=conn.getresponse()
            if response.status==expected:
                assert valid(json.loads(response.read())),(stage,path,'unexpected readiness response')
                return
            # 只让明确的启动期传输或上游不可达重试；401、403、错路由及错误业务体立即失败。
            assert response.status in (502,503,504),(stage,path,response.status)
        except (ConnectionRefusedError,ConnectionResetError,TimeoutError):
            pass
        finally:
            conn.close()
        assert time.monotonic()<deadline,(stage,path,'startup readiness timed out')
        time.sleep(.4)

def auth_up(value):
    data=value.get('data') or {}
    return value.get('success') is True and data.get('service')=='auth-service' and data.get('status')=='UP'

readiness('/auth/health',200,auth_up)
broker=login('pilot-agent')
operator=login('pilot-application-v2-operator')
route='/marketing/publication/channels/892/v2-application-targets/'+target+'/confirmation'
readiness('/agent/supervisor/marketing-draft-runs/application-v2-isolated-no-such-run',404,
          lambda data:data.get('code')=='DRAFT_WORKFLOW_NOT_FOUND',broker)
if stage=='disabled':
    call(route,{'confirm':True},operator,method='PUT',expected=404)
    print('PUBLICATION_APPLICATION_V2_NATIVE_DEFAULT_OFF_OK',flush=True)
    sys.exit(0)
if stage=='cold':
    for uri,body,expected in json.loads((w/'application-v2-replays.json').read_text()):
        assert call(uri,body,broker)==expected
    print('PUBLICATION_APPLICATION_V2_NATIVE_REAL_GATEWAY_COLD_REPLAY_OK',flush=True)
    sys.exit(0)
assert stage=='warm'
call(route,{'confirm':True},broker,method='PUT',expected=403)
assert call(route,{'confirm':True},operator,method='PUT')['targetRef']==target
reviewer=login('pilot-review')
admin=login('pilot-admin')
expected_actors={103,105}
def selected_primary(org):
    rows=call(f'/auth/authorization/organizations/{org}/members',token=admin)
    return sorted(row['userId'] for row in rows if row['userId'] in expected_actors
                  and row['orgId']==org and row['primary'] is True and row['effective'] is True)

# 基线两个合成经纪人已在本公司部门 81，不能通过 POST 叠加第二个主组织。
assert selected_primary(81)==[103,105] and selected_primary(881)==[]
for actor in sorted(expected_actors):
    moved=call(f'/auth/authorization/organizations/81/members/{actor}/organization',
               {'targetOrgId':881},admin,method='PUT')
    assert moved['userId']==actor and moved['orgId']==881 and moved['eventId']
assert selected_primary(81)==[] and selected_primary(881)==[103,105]
print('PUBLICATION_APPLICATION_V2_NATIVE_TWO_EXACT_PRIMARY_MOVES_OK',flush=True)
# 新门店任职与 signed epoch 均可见后才读原店图；不改原作者、不放公司宽读。
time.sleep(1.1)
broker=login('pilot-agent')
artist=login('pilot-buyer')
# 普通待审原工作流的本人显式确认不是部门受理；两真实身份分别完成各自入口。
owner=call('/customers',{'profileType':'OWNER','name':'申请合成房主','mobile':'00000000076'},broker)
listing=call('/listings',{'ownerCustomerId':int(owner['id']),'requestId':'app-v2-listing','title':'隔离申请在售',
  'address':'合成地址','communityName':'合成小区','districtCode':'440106','layout':'3室2厅','area':100,'totalPrice':100},broker)
path='/listings/'+str(listing['id'])+'/listing-applications'
opened=call(path,{'requestId':'app-v2-listing-submit','expectedVersion':int(listing['version'])},broker)
assert call(path+'/'+opened['applicationId']+'/review',{'requestId':'app-v2-open-approved',
    'expectedSubmittedVersion':int(listing['version']),'decision':'APPROVE'},reviewer)['listingStatus']=='ON_SALE'
listing_ref={'sourceSystem':'legacy-local','sourceId':str(listing['id'])}

def run(prefix,kind=None,body='隔离确切本人原创正文',who=None,source=None):
    path='/agent/supervisor/marketing-draft-runs/'+prefix
    session=prefix+'-session'
    save={'sessionId':session,'requestId':prefix+'-save','type':'SAVE','title':'隔离申请稿','body':body,'listingRef':source or listing_ref}
    if kind:save['bodyAuthority']=kind
    draft=call(path+'/commands',save,who or broker)
    assert draft['status']=='SAVED'
    return path,session,draft['draft']['ref']

def approve(path,session,ref,suffix,assets=None,who=None):
    who=who or broker
    wait=call(path+'/commands',{'sessionId':session,'requestId':session+'-submit-'+suffix,
        'type':'SUBMIT_WITH_IMAGES' if assets else 'SUBMIT','draft':ref,'selectedAssets':assets or []},who)
    assert wait['status']=='WAITING_HUMAN'
    decision=call('/agent/studio/v1/marketing-draft-approvals/'+wait['approvalId'],token=who)
    approved=call(path+'/commands',{'sessionId':session,'requestId':session+'-approve-'+suffix,
        'type':'DECIDE','approvalId':wait['approvalId'],'subject':decision['subject'],'decision':'APPROVE','answers':{}},who)
    assert approved['status']=='APPROVED' and approved['draft']['ref']==wait['draft']['ref']
    return approved['draft']['ref']

replays=[]
def apply(path,session,ref,suffix,state):
    body={'sessionId':session,'requestId':session+'-request-'+suffix,'type':'APPLY_PUBLICATION',
        'draft':ref,'channel':'XIAOHONGSHU','targetRef':target}
    result=call(path+'/commands',body,broker)
    assert result['publicationApplication']['state']==state
    assert call(path+'/commands',body,broker)==result
    replays.append((path+'/commands',body,result))
    return result

work,session,ref=run('app-v2-own-written',{'kind':'OWN_WRITTEN'})
accepted=apply(work,session,approve(work,session,ref,'initial'),'original','ACCEPTED')
assert accepted['publicationApplication']['accepted']['applicantUserId']=='103'
assert accepted['publicationApplication']['accepted']['authorizations'][0]['kind']=='OWN_CREATION'
legacy,legacy_session,legacy_ref=run('app-v2-unknown-body',body='隔离无签名正文来源')
failed=apply(legacy,legacy_session,approve(legacy,legacy_session,legacy_ref,'initial'),'unknown','RETURNED_TO_DRAFT')
assert failed['status']=='SAVED' and failed['draft']['ref']['revision']==legacy_ref['revision']+1
# 原始回草稿的重复键不能装入不同修订。保留原审批，用户以同真实入口明确重新提交。
correction=call(legacy+'/commands',{'sessionId':legacy_session,'requestId':'app-v2-new-real-authored-v3','type':'SAVE',
    'listingRef':listing_ref,'title':'隔离申请稿','body':'隔离实际本人新写正文','expectedDraft':failed['draft']['ref'],
    'bodyAuthority':{'kind':'OWN_WRITTEN'},'clearImages':True},broker)
assert correction['status']=='SAVED' and correction['draft']['ref']['revision']==legacy_ref['revision']+2
new=approve(legacy,legacy_session,correction['draft']['ref'],'corrected')
apply(legacy,legacy_session,new,'corrected','ACCEPTED')
wrong,wrong_session,wrong_ref=run('app-v2-unknown-second',body='第二份隔离无签名正文来源')
apply(wrong,wrong_session,approve(wrong,wrong_session,wrong_ref,'initial'),'unknown','RETURNED_TO_DRAFT')
def png(red):
    def chunk(kind,content):
        data=kind+content
        return struct.pack('>I',len(content))+data+struct.pack('>I',zlib.crc32(data))
    pixels=(b'\x00'+bytes((red,0x13,0x91))*512)*256
    return b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',512,256,8,2,0,0,0))+chunk(b'IDAT',zlib.compress(pixels))+chunk(b'IEND',b'')

def raw_put(uri,actor,content,mime):
    import urllib.request
    connection=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req=urllib.request.Request('http://127.0.0.1:'+port+uri,data=content,method='PUT',
         headers={'Content-Type':mime,'Authorization':'Bearer '+actor})
    with connection.open(req,timeout=15) as response:
        out=json.load(response)
    assert out['success'],out.get('code')
    return out['data']

def raw_post(uri,actor,content):
    import urllib.request
    connection=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req=urllib.request.Request('http://127.0.0.1:'+port+uri,data=content,method='POST',
        headers={'Content-Type':'application/json','Authorization':'Bearer '+actor})
    with connection.open(req,timeout=15) as response:
        out=json.load(response)
    assert out['success'],out.get('code')
    return out['data']

images='/marketing/draft-images'
def material(channel_actor,actor_number,color):
    batch=call(images+'/batches',{'listingId':int(listing['id'])},channel_actor)['batchId']
    image,item=map(str,[uuid.uuid4(),uuid.uuid4()])
    v1=hashlib.sha256(png(color)).hexdigest()
    java,classpath=(w/'application-v2-media-argv').read_text().splitlines()
    wire=subprocess.run([java,'-cp',classpath,'PackagedV2ApplicationMedia',str(w),batch,str(actor_number),
        str(listing['id']),item,image,v1],check=True,capture_output=True,timeout=12).stdout
    raw_post(images+'/evidence',channel_actor,wire)
    lib=images+'/library/'+image
    call(lib+'/publish',{'version':1,'contentHash':v1},channel_actor)
    bytes_v2=png(color+1)
    changed=raw_put(lib+'/draft?expectedVersion=1&expectedHash='+v1,channel_actor,bytes_v2,'image/png')
    digest=hashlib.sha256(bytes_v2).hexdigest()
    assert changed['version']==2 and changed['contentHash']==digest
    call(lib+'/publish',{'version':2,'contentHash':digest},channel_actor)
    if actor_number!=103:call(lib+'/scope',{'scope':'STORE'},channel_actor,method='PUT')
    return {'assetId':image,'version':2,'contentHash':digest},lib

primary,_=material(broker,103,0x25)
foreign,foreign_lib=material(artist,105,0x35)
assert call(foreign_lib,token=broker)['imageUuid']==foreign['assetId']
composite,composite_session,composite_ref=run('app-v2-real-joint-images',{'kind':'OWN_WRITTEN'},'原人同稿两图')
for item in (primary,foreign):
    call(images+'/selections',{'draft':composite_ref,'image':{'imageUuid':item['assetId'],'version':item['version'],
          'contentHash':item['contentHash']}},broker)
composite_ref=approve(composite,composite_session,composite_ref,'first-image',[primary,foreign])
def grant_foreign(expires):
    return call(foreign_lib+'/publication-grants/requests/'+str(uuid.uuid4()),
        {'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':expires},artist,method='PUT')['grantId']

expires=datetime.now(timezone.utc)+timedelta(seconds=28)
own_grant=grant_foreign(expires.isoformat(timespec='milliseconds').replace('+00:00','Z'))
pictured=apply(composite,composite_session,composite_ref,'image-warning','ACCEPTED')
records=pictured['publicationApplication']['accepted']
assert [(item['materialId'],item['version']) for item in records['materials'][1:]]==[(primary['assetId'],2),(foreign['assetId'],2)]
assert [item['materialId'] for item in records['expiryWarnings']]==[foreign['assetId']]
assert [auth['grant']['grantId'] for auth in records['authorizations'] if auth['kind']=='USER_GRANT']==[own_grant]
# 隔离真实许可在原截止自然到期，刷新不延续，另一申请不能复用已受理的证据。
time.sleep(max(0,(expires-datetime.now(timezone.utc)).total_seconds()+.07))
expired=apply(composite,composite_session,composite_ref,'image-expired','RETURNED_TO_DRAFT')
assert expired['publicationApplication']['unauthorizedMaterialIds']==[foreign['assetId']]
assert expired['draft']['assetRefs']==pictured['draft']['assetRefs']
replacement=grant_foreign(None)
again=approve(composite,composite_session,expired['draft']['ref'],'image-regrant',[primary,foreign])
reconfirmed=apply(composite,composite_session,again,'image-regrant','ACCEPTED')
assert [proof['grant']['grantId'] for proof in reconfirmed['publicationApplication']['accepted']['authorizations']
        if proof['kind']=='USER_GRANT']==[replacement]

# 新撤回不使原成功审批消失；新申请退回后本人显式清空两张，原两份关联仍在原审稿。
call(foreign_lib+'/publication-grants/'+replacement+'/revocation',token=artist,method='PUT')
without=apply(composite,composite_session,again,'image-revoked','RETURNED_TO_DRAFT')
cleared=call(composite+'/commands',{'sessionId':composite_session,'requestId':'application-remove-entire-image-group',
    'type':'SAVE','listingRef':listing_ref,'title':without['draft']['title'],'body':without['draft']['body'],
    'expectedDraft':without['draft']['ref'],'clearImages':True},broker)
assert cleared['status']=='SAVED' and cleared['draft']['assetRefs']==[]
plain=approve(composite,composite_session,cleared['draft']['ref'],'after-clear')
assert len(apply(composite,composite_session,plain,'clear-and-accept','ACCEPTED')['publicationApplication']['accepted']['materials'])==1
print('PUBLICATION_APPLICATION_V2_NATIVE_TWO_REAL_IMAGES_EXPIRY_REGRANT_AND_EXPLICIT_CLEAR_OK',flush=True)

# 另一位实际经纪人以其真实原挂牌完成普通审核，站内保存授权由真实作者簽发；申请人不继承作者。
orig_owner=call('/customers',{'profileType':'OWNER','name':'原作经纪合成挂牌房主','mobile':'00000000077'},artist)
orig_listing=call('/listings',{'ownerCustomerId':int(orig_owner['id']),'requestId':'app-v2-writer-listing','title':'合成作者在售',
    'address':'合成地址','communityName':'合成小区','districtCode':'440106','layout':'3室2厅','area':100,'totalPrice':100},artist)
orig_path='/listings/'+str(orig_listing['id'])+'/listing-applications'
orig_sub=call(orig_path,{'requestId':'app-v2-writer-submit','expectedVersion':int(orig_listing['version'])},artist)
assert call(orig_path+'/'+orig_sub['applicationId']+'/review',{'requestId':'app-v2-writer-approved',
    'expectedSubmittedVersion':int(orig_listing['version']),'decision':'APPROVE'},reviewer)['listingStatus']=='ON_SALE'
writer_text='隔离真实另一位经纪人独立正文'
author_path,author_session,author_ref=run('app-v2-foreign-body-author',{'kind':'OWN_WRITTEN'},writer_text,
    who=artist,source={'sourceSystem':'legacy-local','sourceId':str(orig_listing['id'])})
author_ref=approve(author_path,author_session,author_ref,'author-internal',who=artist)
body_id_route=images+'/drafts/'+author_ref['contentId']+'/application-bodies/'+str(author_ref['revision'])+'/'+author_ref['contentHash']
body_identity=call(body_id_route,token=artist)
call(body_id_route,token=broker,expected=403)
grant_route=images+'/drafts/application-body-grants/'+body_identity['bodyWorkUuid']+'/requests/'
body_grant=call(grant_route+str(uuid.uuid4()),{'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':None},
    artist,method='PUT')['grantId']
licensed_input={'kind':'LICENSED','bodyWorkUuid':body_identity['bodyWorkUuid'],'bodyVersion':1,'grantId':body_grant}
adopt,adopt_session,adopt_ref=run('app-v2-exact-licensed-copy',licensed_input,writer_text)
adopt_approved=approve(adopt,adopt_session,adopt_ref,'new-draft-own-review')
proof=apply(adopt,adopt_session,adopt_approved,'right-holder-authorized','ACCEPTED')['publicationApplication']['accepted']
assert proof['materials'][0]['creatorUserId']=='105' and proof['authorizations'][0]['grant']['grantId']==body_grant
wrong_copy,wrong_copy_session,wrong_copy_ref=run('app-v2-inexact-licensed-copy',licensed_input,writer_text+'错误变化')
apply(wrong_copy,wrong_copy_session,approve(wrong_copy,wrong_copy_session,wrong_copy_ref,'exact-audit'),
    'body-digest-differs','RETURNED_TO_DRAFT')
known_path,known_session,known_ref=run('app-v2-known-body-cannot-claim-original',{'kind':'OWN_WRITTEN'},writer_text)
known_ref=approve(known_path,known_session,known_ref,'same-known-body')
known_denied=apply(known_path,known_session,known_ref,'independent-claim-unproved','RETURNED_TO_DRAFT')
assert known_denied['publicationApplication']['unauthorizedMaterialIds'] and known_denied['status']=='SAVED'
print('PUBLICATION_APPLICATION_V2_NATIVE_DISTINCT_BODY_GRANT_AND_KNOWN_OTHER_BODY_NOT_OWN_OK',flush=True)
(w/'application-v2-replays.json').write_text(json.dumps(replays,ensure_ascii=False))
print('PUBLICATION_APPLICATION_V2_NATIVE_SIGNED_DISTINCT_TARGET_AND_COMPLETE_RETURN_REAPPROVE_OK',flush=True)
