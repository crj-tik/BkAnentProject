"""Only the native isolated runner: genuine confirmed derivative sources, station views and receipt replay."""
import hashlib
import http.client
import json
import sys
import time
import uuid
from urllib.parse import urlencode

base='/marketing/draft-images'
requests=base+'/derivative-applications'
pubs=base+'/derivative-publications'
drafts=base+'/derivative-drafts'
inbox='/notifications?channel=STATION'
use='隔离站内教学'
witness=w/'derivative-marketing-site-actual.json'
control=(w/'application-v2-loss-control-target').read_text().strip()
control_operator=login('pilot-application-v2-loss-control')

def png_put(uri,actor,raw,expected=200):
    conn=http.client.HTTPConnection('127.0.0.1',int(port),timeout=16)
    try:
        conn.request('PUT',uri,raw,{'Authorization':'Bearer '+actor,'Content-Type':'image/png'})
        res=conn.getresponse()
        payload=json.loads(res.read())
        assert res.status==expected,('衍生图片动作',mode,res.status,payload.get('code'))
        if expected==200:
            assert payload['success'] is True
            return payload['data']
    finally:
        conn.close()

def image_ref(image):
    return {'assetId':image['imageUuid'],'version':image['version'],'contentHash':image['contentHash']}

def create(actor,source,grant,label,color,expect=200):
    args=urlencode({'sourceUuid':source['imageUuid'],'sourceRevision':source['version'],
                    'sourceHash':source['contentHash'],'grantId':grant,'requestedUse':use})
    pixels=png(color) # warm only; cold does not create new business data.
    created=png_put(drafts+'/requests/g1g2-'+label+'?'+args,actor,pixels,expect)
    if expect==200:
        ref=created['image']
        assert ref['contentHash']==hashlib.sha256(pixels).hexdigest() and ref['version']==1
        return ref

def permit(manager,actor,source,parent_ref,label,expected=200):
    body={'sourceImageUuid':source['imageUuid'],'requestedUse':use,'expectedSourceVersion':source['version'],
          'expectedSourceHash':source['contentHash']}
    if parent_ref:body['sourcePublicationRef']=parent_ref
    result=call(requests+'/requests/g1g2-'+label+'/exact',body,actor,method='PUT',expected=expected)
    if expected!=200:return
    app=result['applicationId']
    decision=call(requests+'/'+app+'/decision',{'decision':'APPROVE'},manager,method='PUT')
    return decision['grant']

def publish(actor,source,label,expected=200):
    return call(pubs+'/'+source['imageUuid'],
                {'version':1,'contentHash':source['contentHash'],'title':'隔离真实衍生 '+label},
                actor,method='PUT',expected=expected)

def select(actor,draft,image,expected=200):
    ref=image_ref(image)
    return call(base+'/selections',{'draft':draft,'image':{'imageUuid':ref['assetId'],
                'version':ref['version'],'contentHash':ref['contentHash']}},actor,expected=expected)

def begin_image_review(path,session,ref,suffix,actor,image):
    pending=call(path+'/commands',{'sessionId':session,'requestId':session+'-submit-'+suffix,
        'type':'SUBMIT_WITH_IMAGES','draft':ref,'selectedAssets':[image_ref(image)]},actor)
    assert pending['status']=='WAITING_HUMAN', (mode,'image-review-open',pending.get('status'),pending.get('failure',{}).get('code'))
    decision=call('/agent/studio/v1/marketing-draft-approvals/'+pending['approvalId'],token=actor)
    actual=pending['draft']['ref']
    uri=f"{base}/drafts/{actual['contentId']}/reviews/{actual['revision']}/{actual['contentHash']}"
    return actual,uri,{'sessionId':session,'requestId':session+'-approve-'+suffix,'type':'DECIDE',
        'approvalId':pending['approvalId'],'subject':decision['subject'],'decision':'APPROVE','answers':{}}

def decide_image_review(path,actor,actual,command,allowed):
    result=call(path+'/commands',command,actor)
    status,code=result.get('status'),result.get('failure',{}).get('code')
    assert call(path+'/commands',command,actor)==result
    if allowed:
        assert status=='APPROVED' and result['draft']['ref']==actual,(mode,'image-review-confirm',status,code)
        return actual
    assert (status,code)==('FAILED','DRAFT_IMAGE_SELECTION_CHANGED'),(mode,'image-review-revoked',status,code)

def exact_review_png(uri,image,actor,expected):
    conn=http.client.HTTPConnection('127.0.0.1',int(port),timeout=16)
    try:
        conn.request('GET',uri+'/images/'+image['imageUuid'],headers={'Authorization':'Bearer '+actor})
        rsp=conn.getresponse()
        body=rsp.read()
        assert rsp.status==expected,(mode,'exact-review-image',rsp.status)
        if expected==200:
            assert rsp.getheader('content-type','').lower().startswith('image/png')
            assert body.startswith(b'\x89PNG\r\n\x1a\n') and hashlib.sha256(body).hexdigest()!=image['contentHash']
    finally:
        conn.close()

def show(app,department,applicant):
    uri='/marketing/publication/v2/applications/'+app['applicationId']+'/site-display'
    command=uri+'-confirmations/'+str(uuid.uuid4())
    shown=call(command,{'confirm':True},department,method='PUT')
    assert shown==call(uri,token=applicant) and shown['status']=='VISIBLE' and len(shown['images'])==1
    pictured(shown,shown['images'][0],applicant)
    return {'uri':uri,'confirm':command,'view':shown}

def receive(actor,publication,wait=True):
    deadline=time.monotonic()+(40 if wait else 1)
    while True:
        rows=call(inbox,token=actor)
        if rows:
            row,=rows
            assert row['channel']=='STATION' and row['readStatus']=='UNREAD'
            assert publication in json.dumps(row,ensure_ascii=False)
            return str(row['id'])
        assert time.monotonic()<deadline,'原衍生成品站内通知尚未送达'
        time.sleep(.25)

def current(target_info,actor,publisher,visible):
    old=target_info['view']
    checked=call(target_info['uri'],token=actor)
    if visible:
        assert checked==old
        pictured(old,old['images'][0],actor)
    else:
        assert checked['displayId']==old['displayId'] and checked['applicationId']==old['applicationId']
        assert checked['status']=='PARTIALLY_WITHDRAWN' and checked['body']==old['body'] and not checked['images']
        pictured(old,old['images'][0],actor,404)
    assert call(target_info['confirm'],{'confirm':True},publisher,method='PUT')==checked

def notice_check(data,A,B,C,D,outsider):
    assert receive(B,data['publishedB'])==data['noticeB']
    assert receive(C,data['publishedC'])==data['noticeC']
    assert data['noticeB']!=data['noticeC']
    assert all(not call(inbox,token=u) for u in (A,D,outsider))

if mode=='cold':
    A=broker;B=login('pilot-buyer');C=login('pilot-derivative-sibling')
    D=login('pilot-derivative-g2');outsider=login('pilot-other')
    data=json.loads(witness.read_text())
    assert call(data['revokeG1'],token=A,method='PUT')['revocationRef']==data['originalEvent']
    notice_check(data,A,B,C,D,outsider)
    assert call(drafts+'/'+data['private']['image']['imageUuid'],token=C)==data['private']
    call(drafts+'/'+data['private']['image']['imageUuid'],token=A,expected=404)
    assert call(drafts+'/'+data['deepPrivate']['image']['imageUuid'],token=B)==data['deepPrivate']
    call(drafts+'/'+data['deepPrivate']['image']['imageUuid'],token=A,expected=404)
    assert {x['publishedPreviewRef'] for x in call(pubs+'/sources/'+data['root'],token=A)}==set(data['rootPublications'])
    current(data['ownSite'],C,operator,True)
    current(data['grantedSite'],A,control_operator,False)
    print('DERIVATIVE_G1_NATIVE_REAL_SITE_G2_PRIVATE_AND_ORIGINAL_NOTICES_COLD_OK',flush=True)
    sys.exit(0)

assert mode=='warm'
A=broker;B=artist
for member in (190,191):
    moved=call(f'/auth/authorization/organizations/81/members/{member}/organization',
               {'targetOrgId':881},admin,method='PUT')
    assert moved['userId']==member and moved['orgId']==881 and moved['eventId']
time.sleep(1.1) # 签名的整秒时间须晚于已确认的真实任职。
C=login('pilot-derivative-sibling');D=login('pilot-derivative-g2');outsider=login('pilot-other')
assert call('/marketing/publication/channels/893/v2-application-targets/'+control+'/confirmation',
            {'confirm':True},control_operator,method='PUT')['targetRef']==control
root_asset,root_library=material(A,103,0x21)
root={'imageUuid':root_asset['assetId'],'version':root_asset['version'],'contentHash':root_asset['contentHash']}
call(root_library+'/scope',{'scope':'COMPANY'},A,method='PUT')
g1=permit(A,B,root,None,'g1-root')['grantId']
g2=permit(A,D,root,None,'g2-root')['grantId']
assert g1!=g2
b=create(B,root,g1,'b-first',0x31)
b_pub=publish(B,b,'b')
child_perm=permit(B,C,b,b_pub['publishedPreviewRef'],'c-child')
assert [g['grantId'] for g in child_perm['upstreamGrants']]==[g1]
gc=child_perm['grantId']
c=create(C,b,gc,'c-first',0x41)
c_pub=publish(C,c,'c')
d=create(D,root,g2,'d-first',0x51)
d_pub=publish(D,d,'d')
private=create(C,b,gc,'c-private',0x52)
private_uri=drafts+'/'+private['imageUuid']
private_before=call(private_uri,token=C)
call(private_uri,token=A,expected=404)
call(pubs+'/sources/'+b['imageUuid'],token=A,expected=403)
visible_root={x['publishedPreviewRef'] for x in call(pubs+'/sources/'+root['imageUuid'],token=A)}
assert visible_root=={b_pub['publishedPreviewRef'],d_pub['publishedPreviewRef']}
edit_uri=drafts+'/'+c['imageUuid']+'/edit-requests/'
query='?'+urlencode({'expectedVersion':1,'expectedHash':c['contentHash']})
edit=png_put(edit_uri+'g1g2-c-before'+query,C,png(0x53))
assert edit['version']==2
deep_grant=permit(C,B,c,c_pub['publishedPreviewRef'],'deep-private')['grantId']
deep=create(B,c,deep_grant,'own-deep-private',0x54)
deep_uri=drafts+'/'+deep['imageUuid']
deep_before=call(deep_uri,token=B)
call(deep_uri,token=A,expected=404)
assert all(not call(inbox,token=u) for u in (A,B,C,D,outsider))
c_lib=base+'/library/'+c['imageUuid']+'/publication-grants'
new_owner=call('/customers',{'profileType':'OWNER','name':'隔离衍生经纪合成房主','mobile':'00000000089'},C)
home=call('/listings',{'ownerCustomerId':int(new_owner['id']),'requestId':'g1g2-actual-c-listing',
          'title':'隔离衍生营销挂牌','address':'合成地址','communityName':'合成小区','districtCode':'440106',
          'layout':'3室2厅','area':100,'totalPrice':100, 'projectName':'packaged-derivative-marketing-site-probe合成项目','projectAddress':'packaged-derivative-marketing-site-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('g1g2-actual-c-listing')},C)
home_path='/listings/'+str(home['id'])+'/listing-applications'
pending=call(home_path,{'requestId':'g1g2-actual-c-submit','expectedVersion':int(home['version'])},C)
assert call(home_path+'/'+pending['applicationId']+'/review',
            {'requestId':'g1g2-actual-c-review','expectedSubmittedVersion':int(home['version']),'decision':'APPROVE'},
            reviewer)['listingStatus']=='ON_SALE'
c_home={'sourceSystem':'legacy-local','sourceId':str(home['id'])}
rights={'kind':'OWN_WRITTEN'}
c_path,c_session,c_ref=run('g1g2-c-own-commercial',rights,'衍生成品作者独立站内正文',who=C,source=c_home)
a_path,a_session,a_ref=run('g1g2-a-granted-commercial',rights,'衍生成品独立授权站内正文',who=A)
wait_path,wait_session,wait_ref=run('g1g2-existing-selection',rights,'撤前已选的隔离未审稿',who=A)
_,_,ordinary_ref=run('g1g2-unrelated-selection',rights,'与撤回无关的隔离普通稿',who=A)
creator_path,creator_session,creator_ref=run('g1g2-c-new-selection',rights,'作者也不能绕过已撤祖先',who=C,source=c_home)
select(A,wait_ref,c,403)
independent=call(c_lib+'/requests/'+str(uuid.uuid4()),
                 {'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':None},C,method='PUT')['grantId']
for actor,ref in ((C,c_ref),(A,a_ref),(A,wait_ref),(C,creator_ref)):select(actor,ref,c)
select(A,wait_ref,private,403)
c_actual,c_review,c_command=begin_image_review(c_path,c_session,c_ref,'g1g2-c-own',C,c)
assert call(c_review+'/image-state',token=C)=='CURRENT'
call(c_review+'/image-state',token=A,expected=404)
exact_review_png(c_review,c,C,200)
exact_review_png(c_review,c,A,404)
c_approved=decide_image_review(c_path,C,c_actual,c_command,True)
a_actual,_,a_command=begin_image_review(a_path,a_session,a_ref,'g1g2-a-granted',A,c)
a_approved=decide_image_review(a_path,A,a_actual,a_command,True)
revoke_actual,revoke_review,revoke_command=begin_image_review(creator_path,creator_session,creator_ref,'g1g2-existing-g1',C,c)
c_accept=apply(c_path,c_session,c_approved,'g1g2-c-own','ACCEPTED',who=C)['publicationApplication']['accepted']
a_accept=apply(a_path,a_session,a_approved,'g1g2-a-granted','ACCEPTED',who=A,site_target=control)['publicationApplication']['accepted']
assert not [x for x in c_accept['authorizations'] if x['kind']=='USER_GRANT']
assert [x['grant']['grantId'] for x in a_accept['authorizations'] if x['kind']=='USER_GRANT']==[independent]
c_site=show(c_accept,operator,C)
a_site=show(a_accept,control_operator,A)
assert c_site['view']['images'][0]['assetId']==a_site['view']['images'][0]['assetId']==c['imageUuid']
revoke=requests+'/grants/'+g1+'/revocation'
event=call(revoke,token=A,method='PUT')['revocationRef']
assert call(revoke,token=A,method='PUT')['revocationRef']==event
b_id=receive(B,b_pub['publishedPreviewRef']);c_id=receive(C,c_pub['publishedPreviewRef'])
data={'root':root['imageUuid'],'publishedB':b_pub['publishedPreviewRef'],'publishedC':c_pub['publishedPreviewRef'],
      'originalEvent':event,'revokeG1':revoke,'noticeB':b_id,'noticeC':c_id,'private':private_before,'deepPrivate':deep_before,
      'ownSite':c_site,'grantedSite':a_site}
notice_check(data,A,B,C,D,outsider)
assert call(private_uri,token=C)==private_before
call(private_uri,token=A,expected=404)
assert call(drafts+'/'+c['imageUuid']+'/edit-head',token=C)==edit
edit_query='?'+urlencode({'expectedVersion':edit['version'],'expectedHash':edit['contentHash']})
png_put(edit_uri+'g1g2-c-after'+edit_query,C,png(0x54),403)
create(C,b,gc,'new-c-denied',0x55,403)
publish(C,private,'private-frozen',403)
assert call(deep_uri,token=B)==deep_before
call(deep_uri,token=A,expected=404)
create(B,c,deep_grant,'deep-new-denied',0x59,403)
publish(B,deep,'deep-frozen',403)
select(A,wait_ref,c,403)
assert call(revoke_review+'/image-state',token=C)=='UNAVAILABLE'
exact_review_png(revoke_review,c,C,404)
decide_image_review(creator_path,C,revoke_actual,revoke_command,False)
print('DERIVATIVE_G1_NATIVE_EXACT_EXISTING_REVIEW_AND_REVOKED_DECISION_OK',flush=True)
locked=call(wait_path+'/commands',{'sessionId':wait_session,'requestId':'g1g2-send-old-selection',
     'type':'SUBMIT_WITH_IMAGES','draft':wait_ref,'selectedAssets':[image_ref(c)]},A)
assert (locked.get('status'),locked.get('failure',{}).get('code'))==('FAILED','DRAFT_IMAGE_SELECTION_CHANGED'),(
    mode,'image-submit-revoked',locked.get('status'),locked.get('failure',{}).get('code'))
stale_application=apply(a_path,a_session,a_approved,'g1g2-g1-old-source','RETURNED_TO_DRAFT',who=A,site_target=control)
assert stale_application['publicationApplication']['unauthorizedMaterialIds']==[c['imageUuid']]
# 被影响的是创作链；已存在且独立获权的真实营销展示不能连带撤掉。
current(c_site,C,operator,True);current(a_site,A,control_operator,True)
call(c_lib+'/'+independent+'/revocation',token=C,method='PUT')
current(c_site,C,operator,True);current(a_site,A,control_operator,False)
loss_path='/marketing/publication/v2/targets/'+control+'/rights-losses/103/'+c['imageUuid']+'/start'
until=time.monotonic()+25
while True:
    side=call(loss_path,token=control_operator)['items']
    assert len(side)==1 and side[0]['acceptedGrantId']==independent and side[0]['lossGrantId']==independent
    assert side[0]['useKind']=='SITE_DISPLAY' and side[0]['reason']=='REVOKED' and side[0]['messageKey'] is None
    if side[0]['state']=='WITHDRAWN':break
    assert time.monotonic()<until,'当前独立失权未到终态'
    time.sleep(.25)
assert call('/marketing/publication/v2/targets/'+target+'/rights-losses/190/'+c['imageUuid']+'/start',
            token=operator)['items']==[]
print('DERIVATIVE_G1_NATIVE_INDEPENDENT_REAL_PNG_ONLY_ACTUAL_LAST_RIGHT_WITHDRAWS_OK',flush=True)
# G2 和无关原图仍可用；新完整父链另起已发布父，不自动把任何旧私稿换父。
create(D,root,g2,'after-g1-unaffected',0x56)
ordinary={'imageUuid':root_asset['assetId'],'version':root_asset['version'],'contentHash':root_asset['contentHash']}
select(A,ordinary_ref,ordinary)
permit(B,C,b,b_pub['publishedPreviewRef'],'old-parent-remains-frozen',403)
g1_new=permit(A,B,root,None,'fresh-b-new-chain')['grantId']
assert g1_new!=g1
fresh_b=create(B,root,g1_new,'fresh-b',0x57)
fresh_b_pub=publish(B,fresh_b,'fresh-b')
gc_new=permit(B,C,fresh_b,fresh_b_pub['publishedPreviewRef'],'fresh-c-new-chain')['grantId']
assert gc_new!=gc
assert call(revoke,token=A,method='PUT')['revocationRef']==event
fresh_c=create(C,fresh_b,gc_new,'fresh-c-after-old-replay',0x58)
publish(C,fresh_c,'fresh-c')
assert call(private_uri,token=C)==private_before
call(private_uri,token=A,expected=404)
notice_check(data,A,B,C,D,outsider)
data['rootPublications']=[b_pub['publishedPreviewRef'],d_pub['publishedPreviewRef'],fresh_b_pub['publishedPreviewRef']]
assert {x['publishedPreviewRef'] for x in call(pubs+'/sources/'+root['imageUuid'],token=A)}==set(data['rootPublications'])
witness.write_text(json.dumps(data,ensure_ascii=False))
print('DERIVATIVE_G1_NATIVE_G2_PRIVATE_NEW_LINEAGE_AND_TWO_ACTUAL_NOTICE_RECIPIENTS_OK',flush=True)
