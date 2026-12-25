"""仅接既有单栈。通过实际入口产生有证/缺证历史，不植权属或许可。"""
import hashlib
import json
import runpy
import subprocess
import time
import uuid
from datetime import datetime,timedelta,timezone
from pathlib import Path
from urllib.parse import urlencode

state=w/'legacy-work-grant-state.json'
assert (w/'hr-legacy-work-grant').read_text().strip()=='ISOLATED_LEGACY_WORK_GRANTS_ONLY'
images='/marketing/draft-images'
apps=images+'/derivative-applications'
author=login('pilot-hr-grantee')
creator=login('pilot-buyer')
outsider=login('pilot-hr-outsider')

# 端口就绪后用真实签名只读探活；拒绝不是就绪，写请求不自动重试。
end=time.monotonic()+30
while True:
    try:
        ready,_=raw('GET',images+'/library',author)
    except OSError:
        ready=503
    if ready==200:break
    assert ready in (502,503,504) and time.monotonic()<end,('legacy-work-grant-readiness',ready)
    time.sleep(.25)

def library(id):
    return images+'/library/'+id

def grants(id):
    return library(id)+'/publication-grants'

def issue_route(id,key):
    return grants(id)+'/requests/'+key

def read_route(id,grant):
    return grants(id)+'/'+grant+'?channel=XIAOHONGSHU'

def initial_root(lid,color):
    batch=call('POST',images+'/batches',author,{'listingId':lid})['batchId']
    asset,item=str(uuid.uuid4()),str(uuid.uuid4())
    digest=hashlib.sha256(png(color)).hexdigest()
    java=(w/'hr-root-java').read_text().strip()
    c=w/'hr-full-java';cp=f"{c}/classes:{c}/auth/BOOT-INF/classes:{c}/marketing/BOOT-INF/classes:{c}/auth/BOOT-INF/lib/*:{c}/marketing/BOOT-INF/lib/*"
    evidence=subprocess.run([java,'-cp',cp,'com.bkanent.auth.authorization.PackagedHrFullFixture','root-media',
        str(w),batch,str(lid),item,asset,digest,'216'],check=True,capture_output=True,timeout=12).stdout
    call('POST',images+'/evidence',author,raw_body=evidence,mime='application/json')
    old={'version':1,'contentHash':digest}
    assert call('POST',library(asset)+'/publish',author,old)['imageUuid']==asset
    return {'id':asset,'batch':batch,'item':item,'hash':digest}

def derivative(root,key,exact,color):
    use='隔离旧件'+str(color)
    data={'sourceImageUuid':root['id'],'requestedUse':use}
    if exact:data.update(expectedSourceVersion=1,expectedSourceHash=root['hash'])
    application=call('PUT',apps+'/requests/'+key+('/exact' if exact else ''),creator,data)['applicationId']
    permission=call('PUT',apps+'/'+application+'/decision',author,{'decision':'APPROVE'})['grant']['grantId']
    picture=png(color)
    query=urlencode(dict(sourceUuid=root['id'],sourceRevision=1,sourceHash=root['hash'],grantId=permission,requestedUse=use))
    result=call('PUT',images+'/derivative-drafts/requests/'+key+'-draw?'+query,creator,
        raw_body=picture,mime='image/png')['image']
    confirmed=call('PUT',images+'/derivative-publications/'+result['imageUuid'],creator,
        {'version':1,'contentHash':result['contentHash'],'title':'隔离旧件实际出版'})
    assert confirmed['image']['imageUuid']==result['imageUuid'] and result['contentHash']==hashlib.sha256(picture).hexdigest()
    return {'id':result['imageUuid'],'publication':confirmed['publishedPreviewRef'],'app':application,'sourceGrant':permission,'hash':result['contentHash']}

payload={'granteeUserId':'105','channel':'XIAOHONGSHU','expiresAt':None,'purposeNote':'站内说明不作为授权条件'}
if phase=='workgrant-legacy-unrecorded':
    owner=call('POST','/customers',author,{'profileType':'OWNER','name':'隔离旧作品上游','mobile':'00000000096'})
    house=call('POST','/listings',author,{'ownerCustomerId':int(owner['id']),'requestId':'workgrant-legacy-source',
        'title':'隔离旧作品来源挂牌','address':'隔离合成样本','communityName':'隔离合成小区','districtCode':'440106',
        'layout':'2室','area':83,'totalPrice':101, 'projectName':'packaged-formal-hr-legacy-work-grant合成项目','projectAddress':'packaged-formal-hr-legacy-work-grant合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('workgrant-legacy-source')})
    lid=int(house['id']);p=f'/listings/{lid}/listing-applications'
    submitted=call('POST',p,author,{'requestId':'workgrant-legacy-open','expectedVersion':int(house['version'])})
    approved=call('POST',p+'/'+submitted['applicationId']+'/review',login('pilot-review'),
        {'requestId':'workgrant-legacy-open-ok','expectedSubmittedVersion':int(house['version']),'decision':'APPROVE'})
    assert approved['listingStatus']=='ON_SALE'
    root=initial_root(lid,0x61)
    call('PUT',library(root['id'])+'/scope',author,{'scope':'STORE'})
    child=derivative(root,'workgrant-original-exact',True,0x62)
    unknown=derivative(root,'workgrant-original-unscoped',False,0x63)
    call('PUT',issue_route(root['id'],str(uuid.uuid4())),author,payload,expect=404)
    state.write_text(json.dumps({'listing':lid,'unrecorded':root,'child':child,'unknown':unknown}))
    print('WORK_GRANT_NATIVE_TRUE_OLD_DERIVATIVE_AND_UNSCOPED_NEGATIVE_SEEDED_WITH_WRITE_OFF_OK',flush=True)
else:
    data=json.loads(state.read_text())
    if phase=='workgrant-legacy-attested':
        data['root']=initial_root(data['listing'],0x65)
        # 有真实原店批和证据，但是本阶段 6.2 未接且不会生成 2800 前向行。
        call('PUT',issue_route(data['root']['id'],str(uuid.uuid4())),author,payload,expect=404)
        state.write_text(json.dumps(data))
        print('WORK_GRANT_NATIVE_TRUSTED_OLD_ROOT_SEEDED_BEFORE_WORK_AUTHORITY_OK',flush=True)
    elif phase=='workgrant-legacy-warm':
        root,child,unknown=data['root'],data['child'],data['unknown']
        child_payload={**payload,'granteeUserId':'216'}
        call('PUT',issue_route(data['unrecorded']['id'],str(uuid.uuid4())),author,payload,expect=403)
        call('PUT',issue_route(unknown['id'],str(uuid.uuid4())),creator,child_payload,expect=403)
        call('PUT',issue_route(child['id'],str(uuid.uuid4())),author,
            {**payload,'granteeUserId':'214'},expect=403)
        call('PUT',issue_route(root['id'],str(uuid.uuid4())),login('pilot-admin'),payload,expect=403)
        original_key=str(uuid.uuid4());original_path=issue_route(root['id'],original_key)
        original=call('PUT',original_path,author,payload)['grantId']
        assert call('PUT',original_path,author,payload)['grantId']==original
        call('PUT',original_path,author,{**payload,'purposeNote':'原请求不可变更'},expect=409)
        version=call('PUT',library(root['id'])+'/draft?expectedVersion=1&expectedHash='+root['hash'],author,
            raw_body=png(0x66),mime='image/png')
        assert version['imageUuid']==root['id'] and version['version']==2
        assert call('POST',library(root['id'])+'/publish',author,{k:version[k] for k in ('version','contentHash')})==version
        status,bits=raw('GET',library(root['id'])+'/versions/2/'+version['contentHash'],author)
        assert status==200 and hashlib.sha256(bits).hexdigest()==version['contentHash']==hashlib.sha256(png(0x66)).hexdigest()
        reads=read_route(root['id'],original)
        initial=call('GET',reads,creator)
        assert initial['workUuid']==root['id'] and initial.get('expiresAt') is None and call('GET',reads,creator)==initial
        call('GET',reads,outsider,expect=403)
        call('GET',grants(root['id'])+'/'+original+'?channel=WECHAT',creator,expect=403)
        call('GET',read_route(child['id'],original),creator,expect=403)
        expires=(datetime.now(timezone.utc)+timedelta(minutes=20)).isoformat(timespec='milliseconds').replace('+00:00','Z')
        valid_payload={**payload,'expiresAt':expires}
        valid_path=issue_route(root['id'],str(uuid.uuid4()))
        finite=call('PUT',valid_path,author,valid_payload)['grantId']
        assert call('PUT',valid_path,author,valid_payload)['grantId']==finite
        finite_read=call('GET',read_route(root['id'],finite),creator)
        assert datetime.fromisoformat(finite_read['expiresAt'].replace('Z','+00:00'))==datetime.fromisoformat(expires.replace('Z','+00:00'))
        call('PUT',issue_route(root['id'],str(uuid.uuid4())),author,{**payload,'expiresAt':'2000-01-01T00:00:00Z'},expect=400)
        child_path=issue_route(child['id'],str(uuid.uuid4()))
        distinct=call('PUT',child_path,creator,child_payload)['grantId']
        distinct_read=call('GET',read_route(child['id'],distinct),author)
        assert distinct_read['workUuid']==child['id'] and call('PUT',child_path,creator,child_payload)['grantId']==distinct
        call('PUT',apps+'/grants/'+child['sourceGrant']+'/revocation',author)
        assert call('GET',read_route(child['id'],distinct),author)==distinct_read
        rev_path=grants(root['id'])+'/'+original+'/revocation'
        call('PUT',rev_path,creator,expect=403)
        stop=call('PUT',rev_path,author)
        assert call('PUT',rev_path,author)==stop
        call('GET',reads,creator,expect=403)
        data.update(original=original,finite=finite,distinct=distinct,finiteRead=finite_read,
                    distinctRead=distinct_read,originalRequest=original_key,revocation=stop,version=version)
        state.write_text(json.dumps(data))
        print('WORK_GRANT_NATIVE_OLD_SOURCES_WARM_SAME_UUID_EXACT_SCOPE_EXPIRY_AND_REVOKE_OK',flush=True)
    elif phase=='workgrant-legacy-cold':
        root,child=data['root'],data['child']
        assert call('PUT',issue_route(root['id'],data['originalRequest']),author,payload)['grantId']==data['original']
        assert call('PUT',grants(root['id'])+'/'+data['original']+'/revocation',author)==data['revocation']
        call('GET',read_route(root['id'],data['original']),creator,expect=403)
        assert call('GET',read_route(root['id'],data['finite']),creator)==data['finiteRead']
        assert call('GET',read_route(child['id'],data['distinct']),author)==data['distinctRead']
        call('GET',read_route(child['id'],data['distinct']),outsider,expect=403)
        call('PUT',issue_route(data['unrecorded']['id'],str(uuid.uuid4())),author,payload,expect=403)
        call('PUT',issue_route(data['unknown']['id'],str(uuid.uuid4())),creator,{**payload,'granteeUserId':'216'},expect=403)
        print('WORK_GRANT_NATIVE_COLD_ORIGINAL_KEYS_OLD_SOURCES_AND_NO_AUTHORITY_FALLBACK_OK',flush=True)
    else:raise AssertionError('unexpected legacy work grant phase')
