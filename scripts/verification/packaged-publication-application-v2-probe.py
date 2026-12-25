"""仅由原生回环单栈执行。业务草稿、审核、授权和申请均走真实 Gateway；不触发 MQ。"""
import hashlib
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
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
queue_mode=(w/'application-v2-queue-probe').is_file()
promotion76_mode=os.getenv('BK_MARKETING_PROMOTION_AUTH_NATIVE')=='1'
loss_mode=(w/'application-v2-loss-probe').is_file()
restore_mode=(w/'application-v2-site-restore-probe').is_file()
derivative_site_mode=(w/'application-v2-derivative-site-probe').is_file()

def derivative_suite(mode,**extra):
    runpy.run_path(str(here/'packaged-derivative-marketing-site-probe.py'),init_globals={
        'mode':mode,'port':port,'w':w,'target':target,'call':call,'login':login,
        'pictured':pictured,'operator':operator,'broker':broker,**extra})

def site_path(app):
    return '/marketing/publication/v2/applications/'+app

def exact_recovery(recovered,original,broker,operator):
    stale=recovered['staleApplication']
    shown=recovered['shown']
    assert call(site_path(stale)+'/site-display',token=broker)['status']=='NOT_DISPLAYED'
    old=call(site_path(original['applicationId'])+'/site-display',token=broker)
    assert old['displayId']==original['displayId'] and old['status']=='SUPERSEDED'
    assert old['body'] is None and not old['images']
    assert call(recovered['originalConfirmation'],{'confirm':True},operator,method='PUT')==old
    assert call(site_path(shown['applicationId'])+'/site-display',token=broker)==shown
    assert call(recovered['freshConfirmation'],{'confirm':True},operator,method='PUT')==shown
    assert shown['status']=='VISIBLE' and shown['displayId']!=original['displayId']
    for old_image,new_image in zip(original['images'],shown['images'],strict=True):
        assert old_image['assetId']==new_image['assetId'] and old_image['version']==new_image['version']
        assert old_image['contentHash']==new_image['contentHash']
        pictured(original,old_image,broker,404)
        pictured(shown,new_image,broker)

def loss_uri(asset,site_target=target,applicant='103',after='start'):
    return f'/marketing/publication/v2/targets/{site_target}/rights-losses/{applicant}/{asset}/{after}'

def exact_loss(asset,actor):
    answer=call(loss_uri(asset),token=actor)
    assert answer['targetId']==target and answer['applicantUserId']==103
    assert answer['channel']=='XIAOHONGSHU' and answer['workUuid']==asset and answer['nextAfter'] is None
    return answer['items']

def pictured(display,artifact,token,expected=200):
    path=f"/marketing/publication/v2/applications/{display['applicationId']}/site-display/{display['displayId']}/images/{artifact['assetId']}"
    conn=http.client.HTTPConnection('127.0.0.1',int(port),timeout=15)
    try:
        conn.request('GET',path,headers={'Authorization':'Bearer '+token})
        response=conn.getresponse()
        data=response.read()
        assert response.status==expected,(stage,'站内 PNG 状态',response.status)
        if expected==200:
            assert response.getheader('Content-Type')=='image/png'
            assert hashlib.sha256(data).hexdigest()==artifact['displayHash']
    finally:
        conn.close()

# 站内处置 worker 可在两次独立 HTTP 读取之间提交仅有的 PENDING→WITHDRAWN。
# 验收仍逐字段核对不可变证据；冷态或终态不得回退，也不能额外出现一条 MQ 记录。
def compare_loss_items(observed,expected,where,allow_site_advance=False):
    use_kinds={'MQ_ACK_HISTORY','SITE_DISPLAY'}
    states={'ACKNOWLEDGED','PENDING','WITHDRAWN'}
    keys={'applicationId','draftId','draftVersion','slot','materialVersion','contentHash','acceptedGrantId',
          'lossGrantId','reason','lossEpochMs','useKind','state','displayId','messageKey','receiptId','acknowledgedEpochMs'}
    def shape(rows):
        return {'count':len(rows),'entries':[
            (row.get('useKind') if row.get('useKind') in use_kinds else 'UNKNOWN',
             row.get('state') if row.get('state') in states else 'UNKNOWN') for row in rows]}
    assert len(observed)==len(expected),(where,'项数不符',shape(observed),shape(expected))
    for got,want in zip(observed,expected,strict=True):
        assert got.keys()==want.keys()==keys,(where,'字段结构不符',shape(observed),shape(expected))
        differences=sorted(key for key in keys if key!='state' and got[key]!=want[key])
        assert not differences,(where,'原证据字段不符',differences,shape(observed),shape(expected))
        if got['state']==want['state']:
            continue
        forward=got['useKind']=='SITE_DISPLAY' and want['state']=='PENDING' and got['state']=='WITHDRAWN'
        assert allow_site_advance and forward,(where,'处置状态不符',shape(observed),shape(expected))
        print('PUBLICATION_V2_LOSS_NATIVE_WORKER_ADVANCED_BETWEEN_SIGNED_READS',flush=True)

def exact_final_loss(asset,reason,original,actual,display,receipt,broker,operator):
    items=exact_loss(asset['assetId'],operator)
    assert sorted(x['useKind'] for x in items)==['MQ_ACK_HISTORY','SITE_DISPLAY']
    assert {x['applicationId'] for x in items}=={display['applicationId']}
    assert len({x['lossEpochMs'] for x in items})==1 and {x['reason'] for x in items}=={reason}
    assert {x['materialVersion'] for x in items}=={asset['version']}
    assert {x['slot'] for x in items}=={'IMAGE'}
    assert {x['contentHash'] for x in items}=={asset['contentHash']}
    assert {x['acceptedGrantId'] for x in items}=={original} and {x['lossGrantId'] for x in items}=={actual}
    site=next(x for x in items if x['useKind']=='SITE_DISPLAY')
    assert site['displayId']==display['displayId'] and site['state'] in ('PENDING','WITHDRAWN')
    assert all(site[key] is None for key in ('messageKey','receiptId','acknowledgedEpochMs'))
    mq=next(x for x in items if x['useKind']=='MQ_ACK_HISTORY')
    assert mq['displayId'] is None and mq['state']=='ACKNOWLEDGED'
    assert mq['messageKey']==receipt['messageKey'] and mq['receiptId']==receipt['receiptId'] and mq['acknowledgedEpochMs']>0
    compare_loss_items(exact_loss(asset['assetId'],broker),[site],'暖机原申请人',allow_site_advance=True)
    if reason=='EXPIRED':assert mq['acknowledgedEpochMs']>=mq['lossEpochMs']
    return items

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

def queue_uri(application, command):
    return '/marketing/publication/v2/applications/'+application+'/queue-confirmations/'+command

def queue_preview(application,actor,expected=200):
    data=call('/marketing/publication/v2/applications/'+application['applicationId']+'/queue-confirmation',
              token=actor,expected=expected)
    if expected!=200:
        return data
    assert data['applicationId']==application['applicationId']
    assert data['applicationVersion']==application['applicationVersion']
    assert data['draft']==application['draft'] and data['targetRef']==application['targetRef']
    assert data['departmentId']==str(application['targetEvidence']['department'])
    assert data['checkedAt']==application['acceptedAt']
    assert data['materials']==[{k:x[k] for k in ('slot','version','contentHash')} for x in application['materials']]
    assert set(data)==set(('applicationId','applicationVersion','draft','targetRef','departmentId','checkedAt',
                            'materials','canConfirm','receipt'))
    return data

def queue_call(uri, actor, codes, body=None):
    # 验收要同时检查真实 HTTP 状态和原回执；未知不能经通用 helper 被误读为成功。
    conn=http.client.HTTPConnection('127.0.0.1',int(port),timeout=20)
    try:
        conn.request('PUT',uri,json.dumps(body or {'confirm':True}).encode(),{'Authorization':'Bearer '+actor,'Content-Type':'application/json'})
        response=conn.getresponse()
        reply=json.loads(response.read())
        assert response.status in codes,('队列 HTTP 状态',response.status,reply.get('code'))
        return response.status,reply
    finally:
        conn.close()

readiness('/auth/health',200,auth_up)
broker=login('pilot-agent')
operator=login('pilot-application-v2-operator')
route='/marketing/publication/channels/892/v2-application-targets/'+target+'/confirmation'
readiness('/agent/supervisor/marketing-draft-runs/application-v2-isolated-no-such-run',404,
          lambda data:data.get('code')=='DRAFT_WORKFLOW_NOT_FOUND',broker)
if stage=='disabled':
    call(route,{'confirm':True},operator,method='PUT',expected=404)
    if queue_mode:
        absent={'applicationId':str(uuid.uuid4())}
        queue_call(queue_uri(absent['applicationId'],str(uuid.uuid4())),operator,{404})
        if promotion76_mode:queue_preview(absent,operator,404)
        print('PUBLICATION_V2_QUEUE_NATIVE_DEFAULT_OFF_NO_WRITE_OK',flush=True)
    if loss_mode:
        call(loss_uri(str(uuid.uuid4())),token=operator,expected=404)
        print('PUBLICATION_V2_LOSS_NATIVE_DEFAULT_OFF_OK',flush=True)
    print('PUBLICATION_APPLICATION_V2_NATIVE_DEFAULT_OFF_OK',flush=True)
    sys.exit(0)
if queue_mode and stage in ('queue-not-sent','queue-fresh-retry','queue-unknown','cold'):
    records=json.loads((w/'application-v2-queue-requests.json').read_text())
    if stage=='queue-not-sent':
        item=records['notSent']
        _,result=queue_call(item['route'],operator,{409})
        assert result.get('code')=='NOT_SENT' and result['data']['brokerAck'] is None
        assert result['data']['externalPublished'] is False
        item['receipt']=result['data']
        (w/'application-v2-queue-requests.json').write_text(json.dumps(records,ensure_ascii=False))
        print('PUBLICATION_V2_QUEUE_NATIVE_VERIFIED_BEFORE_TRANSPORT_NOT_SENT_OK',flush=True)
    elif stage=='queue-fresh-retry':
        item=records['notSent']
        _,repeated=queue_call(item['route'],operator,{409})
        assert repeated.get('code')=='NOT_SENT' and repeated['data']==item['receipt']
        _,forbidden=queue_call(queue_uri(item['application']['applicationId'],str(uuid.uuid4())),operator,{409})
        assert forbidden.get('code')=='CONTEXT_CONFLICT' and forbidden.get('data') is None
        # 相同确切图文也必须用原经纪人重新走完整申请；不存在运营方代原人续签。
        orig=item['application']; run=item['run']; session=item['session']
        result=call(run+'/commands',{'sessionId':session,'requestId':session+'-new-authorized-retry',
          'type':'APPLY_PUBLICATION','draft':orig['draft'],'channel':orig['channel'],'targetRef':orig['targetRef']},broker)
        assert result['publicationApplication']['state']=='ACCEPTED'
        fresh=result['publicationApplication']['accepted']
        assert fresh['applicationId']!=orig['applicationId'] and fresh['draft']==orig['draft']
        uri=queue_uri(fresh['applicationId'],str(uuid.uuid4()))
        prior={'confirm':True,'priorAttemptId':item['receipt']['messageKey']}
        _,wrong=queue_call(uri,operator,{409},{'confirm':True,'priorAttemptId':str(uuid.uuid4())})
        assert wrong.get('code')=='CONTEXT_CONFLICT' and wrong.get('data') is None
        _,ack=queue_call(uri,operator,{200},prior)
        assert ack['data']['brokerAck']['offset']==1 and ack['data']['messageKey']!=item['receipt']['messageKey']
        records['freshRetry']={'route':uri,'application':fresh,'receipt':ack['data'],'body':prior}
        (w/'application-v2-queue-requests.json').write_text(json.dumps(records,ensure_ascii=False))
        print('PUBLICATION_V2_QUEUE_NATIVE_FRESH_AUTHORIZATION_REQUIRED_FOR_REAL_NOT_SENT_RETRY_OK',flush=True)
    elif stage=='queue-unknown':
        _,result=queue_call(records['unknown']['route'],operator,{409})
        assert result.get('success') is False and result.get('code')=='QUEUE_OUTCOME_UNKNOWN'
        assert result['data']['applicationId']==records['unknown']['application']['applicationId']
        assert result['data']['brokerAck'] is None and result['data']['externalPublished'] is False
        records['unknown']['receipt']=result['data']
        assert queue_call(records['unknown']['route'],operator,{409})==(409,result)
        wrong_command=queue_uri(records['unknown']['application']['applicationId'],str(uuid.uuid4()))
        _,wrong=queue_call(wrong_command,operator,{409})
        assert wrong.get('code')=='CONTEXT_CONFLICT' and wrong.get('data') is None
        (w/'application-v2-queue-requests.json').write_text(json.dumps(records,ensure_ascii=False))
        print('PUBLICATION_V2_QUEUE_NATIVE_LOST_ORIGINAL_ACK_UNKNOWN_NO_REPEAT_OK',flush=True)
    else:
        for kind,code in (('enqueued',200),('freshRetry',200),('notSent',409),('unknown',409)):
            item=records[kind]
            _,replay=queue_call(item['route'],operator,{code},item.get('body'))
            assert replay.get('success') is (code==200) and replay['data']==item['receipt']
        queue_call(records['enqueued']['route'],broker,{403})
        if promotion76_mode:
            for item in records.values():
                if isinstance(item,dict) and 'application' in item and 'receipt' in item:
                    display=queue_preview(item['application'],operator)
                    assert display['canConfirm'] is False and display['receipt']==item['receipt']
            queue_preview(records['enqueued']['application'],broker,403)
            print('PROMOTION76_NATIVE_V2_QUEUE_PREVIEW_ORIGINAL_ACK_UNKNOWN_AND_NOT_SENT_COLD_GET_ONLY_OK',flush=True)
        print('PUBLICATION_V2_QUEUE_NATIVE_COLD_ORIGINAL_RECEIPTS_AND_NO_ROLE_INHERITANCE_OK',flush=True)
        if loss_mode:
            site=json.loads((w/'application-v2-loss-warm.json').read_text())
            control=(w/'application-v2-loss-control-target').read_text().strip()
            control_operator=login('pilot-application-v2-loss-control')
            for asset,expected in zip(site['images'],site['history'],strict=True):
                compare_loss_items(exact_loss(asset['assetId'],operator),expected,'冷启原部门')
                compare_loss_items(exact_loss(asset['assetId'],broker),[x for x in expected if x['useKind']=='SITE_DISPLAY'],'冷启原申请人')
                assert call(loss_uri(asset['assetId'],control),token=control_operator)['items']==[]
                call(loss_uri(asset['assetId']),token=control_operator,expected=403)
                pictured(site,asset,broker,404)
            print('PUBLICATION_V2_LOSS_NATIVE_REAL_REVERSE_COLD_EXACT_NO_MQ_AS_SITE_OK',flush=True)
            if restore_mode:
                assert 'recovery' in site
                exact_recovery(site['recovery'],site,broker,operator)
                print('PUBLICATION_V2_SITE_RESTORE_NATIVE_COLD_REAL_NEW_PNG_OLD_DISPLAY_STILL_HIDDEN_OK',flush=True)
    sys.exit(0)
if stage=='cold' and derivative_site_mode:
    derivative_suite('cold')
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
  'address':'合成地址','communityName':'合成小区','districtCode':'440106','layout':'3室2厅','area':100,'totalPrice':100, 'projectName':'packaged-publication-application-v2-probe合成项目','projectAddress':'packaged-publication-application-v2-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('app-v2-listing')},broker)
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
def apply(path,session,ref,suffix,state,who=None,site_target=None):
    who=who or broker
    body={'sessionId':session,'requestId':session+'-request-'+suffix,'type':'APPLY_PUBLICATION',
        'draft':ref,'channel':'XIAOHONGSHU','targetRef':site_target or target}
    result=call(path+'/commands',body,who)
    assert result['publicationApplication']['state']==state
    assert call(path+'/commands',body,who)==result
    replays.append((path+'/commands',body,result))
    return result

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
def material(channel_actor,actor_number,color,on_first_publish=None):
    batch=call(images+'/batches',{'listingId':int(listing['id'])},channel_actor)['batchId']
    image,item=map(str,[uuid.uuid4(),uuid.uuid4()])
    v1=hashlib.sha256(png(color)).hexdigest()
    java,classpath=(w/'application-v2-media-argv').read_text().splitlines()
    wire=subprocess.run([java,'-cp',classpath,'PackagedV2ApplicationMedia',str(w),batch,str(actor_number),
        str(listing['id']),item,image,v1],check=True,capture_output=True,timeout=12).stdout
    raw_post(images+'/evidence',channel_actor,wire)
    lib=images+'/library/'+image
    call(lib+'/publish',{'version':1,'contentHash':v1},channel_actor)
    if on_first_publish is not None:on_first_publish(lib)
    bytes_v2=png(color+1)
    changed=raw_put(lib+'/draft?expectedVersion=1&expectedHash='+v1,channel_actor,bytes_v2,'image/png')
    digest=hashlib.sha256(bytes_v2).hexdigest()
    assert changed['version']==2 and changed['contentHash']==digest
    call(lib+'/publish',{'version':2,'contentHash':digest},channel_actor)
    if actor_number!=103:call(lib+'/scope',{'scope':'STORE'},channel_actor,method='PUT')
    return {'assetId':image,'version':2,'contentHash':digest},lib

if derivative_site_mode:
    derivative_suite('warm',material=material,png=png,run=run,approve=approve,apply=apply,
                     artist=artist,reviewer=reviewer,admin=admin,listing_ref=listing_ref)
    sys.exit(0)

if queue_mode:
    # 原版本两张确切图使用两个真实许可；先受理，再分别真实撤回、到期，之后部门按原申请确认。
    earlier=[]
    def grant_image(lib,purpose,expiry=None):
        body={'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':expiry,'purposeNote':purpose}
        return call(lib+'/publication-grants/requests/'+str(uuid.uuid4()),body,artist,method='PUT')['grantId']
    def grant_from_v1(lib):
        earlier.append(grant_image(lib,'仅解释：V1 时登记，无素材版限制'))
    first,first_library=material(artist,105,0x41,grant_from_v1 if loss_mode else None)
    second,second_library=material(artist,105,0x51)
    queue_path,queue_session,queue_ref=run('app-v2-queue-two-images',{'kind':'OWN_WRITTEN'},'原件确切两图正文')
    for exact in (first,second):
        call(images+'/selections',{'draft':queue_ref,'image':{'imageUuid':exact['assetId'],'version':exact['version'],
              'contentHash':exact['contentHash']}},broker)
    bound=approve(queue_path,queue_session,queue_ref,'queue-original',[first,second])
    revoke=(earlier[0] if loss_mode else call(first_library+'/publication-grants/requests/'+str(uuid.uuid4()),
      {'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':None},artist,method='PUT')['grantId'])
    expiry=datetime.now(timezone.utc)+timedelta(seconds=45 if loss_mode else 17)
    expiring=call(second_library+'/publication-grants/requests/'+str(uuid.uuid4()),
     {'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':expiry.isoformat(timespec='milliseconds').replace('+00:00','Z')},
     artist,method='PUT')['grantId']
    first_application=apply(queue_path,queue_session,bound,'queue-original','ACCEPTED')['publicationApplication']['accepted']
    evidence=first_application
    assert evidence['applicantUserId']=='103' and [x['materialId'] for x in evidence['materials'][1:]]==[first['assetId'],second['assetId']]
    assert [x['grant']['grantId'] for x in evidence['authorizations'] if x['kind']=='USER_GRANT']==[revoke,expiring]
    if loss_mode:
        site_base='/marketing/publication/v2/applications/'+first_application['applicationId']
        control=(w/'application-v2-loss-control-target').read_text().strip()
        control_operator=login('pilot-application-v2-loss-control')
        assert call('/marketing/publication/channels/893/v2-application-targets/'+control+'/confirmation',
                    {'confirm':True},control_operator,method='PUT')['targetRef']==control
        assert call(loss_uri(first['assetId'],control),token=control_operator)['items']==[]
        call(loss_uri(first['assetId'],control),token=operator,expected=403)
        call(loss_uri(first['assetId']),token=control_operator,expected=403)
        action=site_base+'/site-display-confirmations/'+str(uuid.uuid4())
        shown=call(action,{'confirm':True},operator,method='PUT')
        assert shown['status']=='VISIBLE' and [x['assetId'] for x in shown['images']]==[first['assetId'],second['assetId']]
        for image in shown['images']:pictured(shown,image,broker)
        assert exact_loss(first['assetId'],operator)==[]
        call(loss_uri(first['assetId']),token=artist,expected=403)
        call(loss_uri(first['assetId']),token=reviewer,expected=403)
        assert call(loss_uri(first['assetId'],applicant='105'),token=operator)['items']==[]
        assert call(loss_uri(str(uuid.uuid4())),token=operator)['items']==[]
        replacement=grant_image(first_library,'仅解释：独立授权用途说明不同')
        assert replacement!=revoke
    call(first_library+'/publication-grants/'+revoke+'/revocation',token=artist,method='PUT')
    time.sleep(max(0,(expiry-datetime.now(timezone.utc)).total_seconds()+.10))
    records={}
    enqueued=queue_uri(first_application['applicationId'],str(uuid.uuid4()))
    if promotion76_mode:
        read_one=queue_preview(first_application,operator)
        assert read_one['canConfirm'] is True and read_one['receipt'] is None
        assert queue_preview(first_application,operator)==read_one
        for forbidden in (broker,artist,reviewer):
            queue_preview(first_application,forbidden,403)
        print('PROMOTION76_NATIVE_V2_APPROVED_DRAFT_ACCEPTED_EXACT_REVIEW_AND_NAMED_DEPARTMENT_GET_ONLY_OK',flush=True)
    for forbidden in (broker,artist,reviewer):
        queue_call(enqueued,forbidden,{403})
    # 两个到达同一个原动作，最多一个握手。并发响应允许明确原键待核，完成后必须重放同一真回执。
    with ThreadPoolExecutor(max_workers=2) as executor:
        attempts=list(executor.map(lambda _:queue_call(enqueued,operator,{200,409}),range(2)))
    got=[r['data'] for code,r in attempts if code==200]
    assert got and all(r==got[0] for r in got)
    _,exact=queue_call(enqueued,operator,{200})
    receipt=exact['data']
    assert exact.get('success') is True and receipt==got[0] and receipt['externalPublished'] is False
    assert receipt['status']=='ENQUEUED' and receipt['brokerAck'] is not None and receipt['brokerAck']['offset']==0
    if promotion76_mode:
        after_preview=queue_preview(first_application,operator)
        assert after_preview['canConfirm'] is False and after_preview['receipt']==receipt
    for code,r in attempts:
        if code==409:
            assert r.get('code')=='QUEUE_OUTCOME_UNKNOWN' and r['data']['messageKey']==receipt['messageKey']
    _,wrong=queue_call(queue_uri(first_application['applicationId'],str(uuid.uuid4())),operator,{409})
    assert wrong.get('code')=='CONTEXT_CONFLICT' and wrong.get('data') is None
    if loss_mode:
        # 原许可虽已撤回，首次断点尚未发生：另一独立权覆盖，确切图仍在展示，ACK 也不能成为假失权。
        assert exact_loss(first['assetId'],operator)==[] and exact_loss(first['assetId'],broker)==[]
        partial=call(site_base+'/site-display',token=broker)
        assert partial['status']=='PARTIALLY_WITHDRAWN' and partial['images']==shown['images'][:1]
        pictured(shown,shown['images'][0],broker)
        pictured(shown,shown['images'][1],broker,404)
        print('PUBLICATION_V2_LOSS_NATIVE_REAL_INDEPENDENT_RIGHT_AND_EXACT_V2_PNG_OK',flush=True)
        call(first_library+'/publication-grants/'+replacement+'/revocation',token=artist,method='PUT')
        affected=call(site_base+'/site-display',token=broker)
        assert affected['status']=='PARTIALLY_WITHDRAWN' and not affected['images'] and affected['body']==shown['body']
        for rendered in shown['images']:pictured(shown,rendered,broker,404)
        deadline=time.monotonic()+25
        while True:
            one=exact_final_loss(first,'REVOKED',revoke,replacement,shown,receipt,broker,operator)
            two=exact_final_loss(second,'EXPIRED',expiring,expiring,shown,receipt,broker,operator)
            if all(x['state'] in ('WITHDRAWN','ACKNOWLEDGED') for x in one+two):break
            assert time.monotonic()<deadline,'站内处置未在有界时间内达到终态'
            time.sleep(.25)
        for asset,expected in ((first,one),(second,two)):
            compare_loss_items(exact_loss(asset['assetId'],operator),expected,'暖机原部门终态')
            compare_loss_items(exact_loss(asset['assetId'],broker),
                               [x for x in expected if x['useKind']=='SITE_DISPLAY'],'暖机原申请人终态')
        assert call(loss_uri(first['assetId'],after=first_application['applicationId']),token=operator)['items']==[]
        shown['history']=[one,two]
        (w/'application-v2-loss-warm.json').write_text(json.dumps(shown,ensure_ascii=False))
        print('PUBLICATION_V2_LOSS_NATIVE_ACTUAL_USE_AND_LATE_ACK_SEPARATE_ORIGINAL_KEYS_OK',flush=True)
        if restore_mode:
            # 真实重授暂供旧审批反例；新申请虽可受理，不能代替本人的新确认让旧内容显现。
            probe_one=grant_image(first_library,'隔离复权：原本人确认不能复用')
            probe_two=grant_image(second_library,'隔离复权：原本人确认不能复用')
            assert call(site_base+'/site-display',token=broker)==affected
            assert call(action,{'confirm':True},operator,method='PUT')==affected
            call(site_base+'/site-display-confirmations/'+str(uuid.uuid4()),{'confirm':True},operator,
                 method='PUT',expected=409,code='CONTEXT_CONFLICT')
            stale=apply(queue_path,queue_session,bound,'regrant-old-confirmation','ACCEPTED')['publicationApplication']['accepted']
            assert stale['applicationId']!=shown['applicationId'] and stale['draft']==bound
            assert [x['grant']['grantId'] for x in stale['authorizations'] if x['kind']=='USER_GRANT']==[probe_one,probe_two]
            stale_base=site_path(stale['applicationId'])
            assert call(stale_base+'/site-display',token=broker)['status']=='NOT_DISPLAYED'
            call(stale_base+'/site-display-confirmations/'+str(uuid.uuid4()),{'confirm':True},operator,
                 method='PUT',expected=409,code='CONTEXT_CONFLICT')
            assert call(stale_base+'/site-display',token=broker)['status']=='NOT_DISPLAYED'
            assert call(site_base+'/site-display',token=broker)==affected
            for rendered in shown['images']:pictured(shown,rendered,broker,404)
            print('PUBLICATION_V2_SITE_RESTORE_NATIVE_REAL_REGRANT_OLD_RECEIPT_AND_OLD_REVIEW_DENIED_OK',flush=True)
            # 保留原 4.5 失权时新申请退回真回归；只撤本案上述两次测试许可。
            call(first_library+'/publication-grants/'+probe_one+'/revocation',token=artist,method='PUT')
            call(second_library+'/publication-grants/'+probe_two+'/revocation',token=artist,method='PUT')
    # 新申请不可继承冻结授权；只在原入队试验完成后触发，避免先编辑原审批版。
    returned=apply(queue_path,queue_session,bound,'queue-new-rights-required','RETURNED_TO_DRAFT')
    assert set(returned['publicationApplication']['unauthorizedMaterialIds'])=={first['assetId'],second['assetId']}
    assert returned['draft']['ref']['revision']>bound['revision']
    if restore_mode:
        final_one=grant_image(first_library,'隔离复权：原经纪人本人新确认')
        final_two=grant_image(second_library,'隔离复权：原经纪人本人新确认')
        revised=approve(queue_path,queue_session,returned['draft']['ref'],'new-confirmation-after-real-regrant',[first,second])
        assert revised['contentId']==bound['contentId'] and revised['revision']>bound['revision']
        fresh=apply(queue_path,queue_session,revised,'fresh-confirmation-and-application','ACCEPTED')['publicationApplication']['accepted']
        assert fresh['applicationId'] not in (stale['applicationId'],shown['applicationId']) and fresh['draft']==revised
        assert [x['grant']['grantId'] for x in fresh['authorizations'] if x['kind']=='USER_GRANT']==[final_one,final_two]
        new_base=site_path(fresh['applicationId'])
        assert call(new_base+'/site-display',token=broker)['status']=='NOT_DISPLAYED'
        new_action=new_base+'/site-display-confirmations/'+str(uuid.uuid4())
        call(new_action,{'confirm':True},broker,method='PUT',expected=403,code='PERMISSION_DENIED')
        call(new_action,{'confirm':True},control_operator,method='PUT',expected=403,code='PERMISSION_DENIED')
        new_show=call(new_action,{'confirm':True},operator,method='PUT')
        assert new_show['status']=='VISIBLE' and len(new_show['images'])==2 and new_show['body']==shown['body']
        recovery={'staleApplication':stale['applicationId'],'shown':new_show,
                  'originalConfirmation':action,'freshConfirmation':new_action}
        exact_recovery(recovery,shown,broker,operator)
        for asset,expected in ((first,one),(second,two)):
            compare_loss_items(exact_loss(asset['assetId'],operator),expected,'恢复后原失权和原入队证据')
        assert queue_call(enqueued,operator,{200})[1]['data']==receipt
        shown['recovery']=recovery
        (w/'application-v2-loss-warm.json').write_text(json.dumps(shown,ensure_ascii=False))
        (w/'application-v2-site-restore-ids').write_text('\t'.join(
            (shown['applicationId'],stale['applicationId'],new_show['applicationId']))+'\n',encoding='ascii')
        print('PUBLICATION_V2_SITE_RESTORE_NATIVE_REAL_NEW_SELF_CONFIRM_AND_DEPARTMENT_DISPLAY_OK',flush=True)
    records['enqueued']={'route':enqueued,'application':first_application,'receipt':receipt,'revoke':revoke,'expire':expiring}
    # 同次实验先证明一次确切未进入运输的站内尝试，再用真实新受理按原链恢复。
    retry_path,retry_session,retry_ref=run('app-v2-queue-safely-not-sent',{'kind':'OWN_WRITTEN'},'未发送需要新申请的合成正文')
    retry_version=approve(retry_path,retry_session,retry_ref,'queue-not-sent')
    refused_application=apply(retry_path,retry_session,retry_version,'queue-not-sent','ACCEPTED')['publicationApplication']['accepted']
    records['notSent']={'route':queue_uri(refused_application['applicationId'],str(uuid.uuid4())),
                       'application':refused_application,'run':retry_path,'session':retry_session}
    # 下一原键无图；以真实 Broker 已落盘而应用回执事务失败的故障进行确认。
    unknown_path,unknown_session,unknown_ref=run('app-v2-queue-lost-ack',{'kind':'OWN_WRITTEN'},'原键回执故障合成正文')
    unknown_version=approve(unknown_path,unknown_session,unknown_ref,'queue-unknown')
    unknown_application=apply(unknown_path,unknown_session,unknown_version,'queue-unknown','ACCEPTED')['publicationApplication']['accepted']
    records['unknown']={'route':queue_uri(unknown_application['applicationId'],str(uuid.uuid4())),'application':unknown_application}
    # 另一个真实挂牌先取得已受理原件，再由原挂牌人按真实业务入口换版本。
    other=call('/listings',{'ownerCustomerId':int(owner['id']),'requestId':'app-v2-queue-drift-listing','title':'合成版本漂移挂牌',
       'address':'合成地址','communityName':'合成小区','districtCode':'440106','layout':'3室2厅','area':100,'totalPrice':100, 'projectName':'packaged-publication-application-v2-probe合成项目','projectAddress':'packaged-publication-application-v2-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('app-v2-queue-drift-listing')},broker)
    p='/listings/'+str(other['id'])
    opened2=call(p+'/listing-applications',{'requestId':'app-v2-drift-submit','expectedVersion':int(other['version'])},broker)
    listing_approved=call(p+'/listing-applications/'+opened2['applicationId']+'/review',
         {'requestId':'app-v2-drift-approved','expectedSubmittedVersion':int(other['version']),'decision':'APPROVE'},reviewer)
    assert listing_approved['listingStatus']=='ON_SALE'
    drift_path,drift_session,drift_ref=run('app-v2-queue-drift',{'kind':'OWN_WRITTEN'},'待派发实际挂牌变版核验',
       source={'sourceSystem':'legacy-local','sourceId':str(other['id'])})
    drift_ver=approve(drift_path,drift_session,drift_ref,'queue-drift')
    drift=apply(drift_path,drift_session,drift_ver,'queue-drift','ACCEPTED')['publicationApplication']['accepted']
    v=int(listing_approved['resultingVersion'])
    updated=call(p,{'expectedVersion':v,'askingPriceYuan':9900000},broker,method='PUT')
    assert int(updated['version'])==v+1
    _,rejected=queue_call(queue_uri(drift['applicationId'],str(uuid.uuid4())),operator,{409})
    assert rejected.get('code')=='CONTEXT_CONFLICT' and rejected.get('data') is None
    (w/'application-v2-queue-requests.json').write_text(json.dumps(records,ensure_ascii=False))
    (w/'application-v2-queue-unknown').write_text(unknown_application['applicationId']+'\n')
    (w/'application-v2-queue-not-sent').write_text(refused_application['applicationId']+'\n')
    print('PUBLICATION_V2_QUEUE_NATIVE_ACCEPTED_AFTER_REAL_LOSS_FRESH_SCOPE_AND_LISTING_DRIFT_OK',flush=True)
    sys.exit(0)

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
    'address':'合成地址','communityName':'合成小区','districtCode':'440106','layout':'3室2厅','area':100,'totalPrice':100, 'projectName':'packaged-publication-application-v2-probe合成项目','projectAddress':'packaged-publication-application-v2-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('app-v2-writer-listing')},artist)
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
