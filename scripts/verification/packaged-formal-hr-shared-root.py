"""仅由正式回环验收载入：真实网关、真实原件事务和同案当前管理，不发送。"""
import hashlib, json, subprocess, uuid

images='/marketing/draft-images'
requests=images+'/derivative-applications'
issue={'granteeUserId':'216','channel':'XIAOHONGSHU','expiresAt':None,'purposeNote':'隔离合成确切许可'}
def verified_root(w,call,old,listing,png,initial,updated,publish=True,actor='103'):
    batch=call('POST',images+'/batches',old,{'listingId':listing})['batchId']
    image=str(uuid.uuid4());item=str(uuid.uuid4())
    v1=hashlib.sha256(png(initial)).hexdigest()
    java=(w/'hr-root-java').read_text().strip()
    c=w/'hr-full-java'
    cp=f"{c}/classes:{c}/auth/BOOT-INF/classes:{c}/marketing/BOOT-INF/classes:{c}/auth/BOOT-INF/lib/*:{c}/marketing/BOOT-INF/lib/*"
    evidence=subprocess.run([java,'-cp',cp,'com.bkanent.auth.authorization.PackagedHrFullFixture','root-media',str(w),batch,str(listing),item,image,v1,actor],
                             check=True,capture_output=True,timeout=12).stdout
    call('POST',images+'/evidence',old,raw_body=evidence,mime='application/json')
    base=images+'/library/'+image
    if publish:assert call('POST',base+'/publish',old,{'version':1,'contentHash':v1})['imageUuid']==image
    v2=call('PUT',base+'/draft?expectedVersion=1&expectedHash='+v1,old,raw_body=png(updated),mime='image/png')
    assert v2['imageUuid']==image and v2['version']==2 and v2['contentHash']==hashlib.sha256(png(updated)).hexdigest()
    if publish:assert call('POST',base+'/publish',old,{'version':2,'contentHash':v2['contentHash']})==v2
    return v2

def seed_multimember(w,call,old,listing,png,upstream,upstream_listing):
    extra=call('POST',images+'/library/imports?requestId=hr-new-exact-private-scope',old,raw_body=png(0x71),mime='image/png')
    assert extra['visibility']=='PRIVATE' and extra['publishable'] is False
    second=verified_root(w,call,old,listing,png,0x31,0x32)
    draft_root=verified_root(w,call,old,listing,png,0x51,0x52,publish=False)
    # 另一在岗原作者先走真实同店挂牌、图版、源批准，原经办人再用自己的现有许可真实另作；不植源行。
    ancestor=verified_root(w,call,upstream,upstream_listing,png,0x61,0x62,actor='216')
    root=images+'/library/'+ancestor['imageUuid']
    call('PUT',root+'/scope',upstream,{'scope':'STORE'})
    use='隔离合成原店私稿'
    application=call('PUT',requests+'/requests/hr-multi-private-root-origin/exact',old,
        {'sourceImageUuid':ancestor['imageUuid'],'requestedUse':use,'expectedSourceVersion':2,'expectedSourceHash':ancestor['contentHash']})
    grant=call('PUT',requests+'/'+application['applicationId']+'/decision',upstream,{'decision':'APPROVE'})['grant']
    from urllib.parse import urlencode
    q=urlencode(dict(sourceUuid=ancestor['imageUuid'],sourceRevision=2,sourceHash=ancestor['contentHash'],
        grantId=grant['grantId'],requestedUse=use))
    draft=call('PUT',images+'/derivative-drafts/requests/hr-multi-private-root-derived?'+q,old,
        raw_body=png(0x63),mime='image/png')['image']
    return dict(extra_private=extra['image'],extra_root=second,draft_root=draft_root,draft_derivative=draft,
        private_derivative_source_grant=grant['grantId'])

def multimember_checks(data,call,raw,old,receiver,outsider,effective,finish):
    for field in ('draft_root','draft_derivative'):
        edition=data[field]
        uid=edition['imageUuid'];v=edition['version'];sha=edition['contentHash']
        if field=='draft_root':
            head=images+'/library/'+uid+'/draft'
            exact=head+'/versions/'+str(v)+'/'+sha
            public=images+'/library/'+uid+'/versions/'+str(v)+'/'+sha
            publish=images+'/library/'+uid+'/publish'
            body={'version':v,'contentHash':sha}
        else:
            head=images+'/derivative-drafts/'+uid+'/edit-head'
            exact=head.removesuffix('/edit-head')+'/editions/'+str(v)+'/'+sha
            public=images+'/library/'+uid+'/versions/'+str(v)+'/'+sha
            publish=images+'/derivative-publications/'+uid
            body={'version':v,'contentHash':sha,'title':'不可借接手发布'}
        selected=receiver if effective else old
        other=old if effective else receiver
        code,bytes_=raw('GET',exact,selected)
        assert code==200 and hashlib.sha256(bytes_).hexdigest()==sha
        assert call('GET',head,selected)==edition
        assert raw('GET',exact,other)[0] in (403,404)
        assert raw('GET',exact,outsider)[0] in (403,404)
        assert raw('GET',public,selected)[0] in (403,404)
        if effective:
            method='POST' if field=='draft_root' else 'PUT'
            call(method,publish,receiver,body,expect=403)
            call(method,publish,old,body,expect=403)
    if finish:print('HR_FORMAL_NATIVE_TWO_UNPUBLISHED_AUTHORED_EDITIONS_PRIVATE_COLD_OK',flush=True)
    image=data['extra_private']
    base=images+'/library/imports/'+image['imageUuid']
    assert (image['imageUuid']!=data['image']['imageUuid'])
    exact=base+'/versions/1/'+image['contentHash']
    rights=requests+'/sources/'+data['extra_root']['imageUuid']+'/pending'
    if not effective:
        call('GET',base,receiver,expect=404)
        code,pixels=raw('GET',exact,old)
        assert code==200 and hashlib.sha256(pixels).hexdigest()==image['contentHash']
        call('GET',rights,receiver,expect=403)
        assert call('GET',rights,old)==[]
        return
    call('GET',base,old,expect=403);call('GET',base,outsider,expect=404)
    got=call('GET',base,receiver)
    assert got['image']==image and got['visibility']=='PRIVATE' and got['publishable'] is False
    code,pixels=raw('GET',exact,receiver)
    assert code==200 and hashlib.sha256(pixels).hexdigest()==image['contentHash']
    call('GET',rights,old,expect=403);call('GET',rights,outsider,expect=403)
    assert call('GET',rights,receiver)==[]
    if finish:print('HR_FORMAL_V2_MULTI_EXACT_PRIVATE_AND_DIRECT_VISIBILITY_OK',flush=True)

def seed_shared_root(w,call,old,grantee,listing,png):
    batch=call('POST',images+'/batches',old,{'listingId':listing})['batchId']
    # 只用当次合成 Media 身份，沿既有签名格式；不直接写作品、权属或任何许可。
    test_png=png()
    image=str(uuid.uuid4());item=str(uuid.uuid4())
    v1=hashlib.sha256(test_png).hexdigest()
    java=(w/'hr-root-java').read_text().strip()
    c=w/'hr-full-java'
    cp=f"{c}/classes:{c}/auth/BOOT-INF/classes:{c}/marketing/BOOT-INF/classes:{c}/auth/BOOT-INF/lib/*:{c}/marketing/BOOT-INF/lib/*"
    wire=subprocess.run([java,'-cp',cp,'com.bkanent.auth.authorization.PackagedHrFullFixture','root-media',
        str(w),batch,str(listing),item,image,v1],check=True,capture_output=True,timeout=12).stdout
    assert json.loads(wire)['image']['imageUuid']==image
    call('POST',images+'/evidence',old,raw_body=wire,mime='application/json')
    call('POST',images+'/evidence',old,raw_body=wire,mime='application/json')
    lib=images+'/library/'+image
    orig={'version':1,'contentHash':v1}
    assert call('POST',lib+'/publish',old,orig)['imageUuid']==image
    call('PUT',lib+'/scope',old,{'scope':'STORE'})
    grants=lib+'/publication-grants'
    old_req=str(uuid.uuid4())
    issued=call('PUT',grants+'/requests/'+old_req,old,issue)
    assert call('PUT',grants+'/requests/'+old_req,old,issue)==issued
    exact=lambda stamp:{'sourceImageUuid':image,'requestedUse':'仅用于原店培训','expectedSourceVersion':stamp['version'],
                         'expectedSourceHash':stamp['contentHash']}
    accepted=call('PUT',requests+'/requests/hr-shared-root-before/exact',grantee,exact(orig))['applicationId']
    d1=call('PUT',requests+'/'+accepted+'/decision',old,{'decision':'APPROVE'})['grant']
    assert d1['approvedByUserId']=='103'
    # 真实保存并出版同 UUID V2；不是用新 UUID 规避作品权属或授权。
    new=call('PUT',lib+'/draft?expectedVersion=1&expectedHash='+v1,old,raw_body=png(0x3d),mime='image/png')
    assert new['imageUuid']==image and new['version']==2 and new['contentHash']!=v1
    assert call('POST',lib+'/publish',old,{k:new[k] for k in ('version','contentHash')})==new
    pending=call('PUT',requests+'/requests/hr-shared-root-after/exact',grantee,exact(new))['applicationId']
    assert pending!=accepted
    assert call('GET',grants+'/'+issued['grantId']+'?channel=XIAOHONGSHU',grantee)['workUuid']==image
    return dict(root=image,root_v1=v1,root_v2=new['contentHash'],root_station_old=accepted,
                root_station_grant=d1['grantId'],root_station_pending=pending,root_publication_old=issued['grantId'],
                root_new_request=str(uuid.uuid4()))
def shared_root_checks(data,call,raw,png,old,receiver,outsider,grantee,effective,finish=False):
    lib=images+'/library/'+data['root']
    grants=lib+'/publication-grants'
    pending=requests+'/sources/'+data['root']+'/pending'
    dec=requests+'/'+data['root_station_pending']+'/decision'
    oldwork=grants+'/'+data['root_publication_old']
    newreq=grants+'/requests/'+data['root_new_request']
    exact=lib+'/versions/2/'+data['root_v2']
    if not effective:
        call('GET',pending,receiver,expect=403)
        call('PUT',newreq,receiver,issue,expect=403)
        assert any(x['applicationId']==data['root_station_pending'] for x in call('GET',pending,old))
        assert call('GET',oldwork+'?channel=XIAOHONGSHU',grantee)['workUuid']==data['root']
    else:
        active=call('GET',pending,receiver)
        assert {r['applicationId'] for r in active}=={data['root_station_pending']}
        for p in (old,outsider):
            call('GET',pending,p,expect=403)
            call('PUT',oldwork+'/revocation',p,expect=403)
            call('PUT',newreq,p,issue,expect=403)
    code,pixels=raw('GET',exact,old)
    assert code==200 and hashlib.sha256(pixels).hexdigest()==data['root_v2']
    if not finish:return
    call('PUT',dec,old,{'decision':'APPROVE'},expect=403)
    source=call('PUT',dec,receiver,{'decision':'APPROVE'})
    assert source['decision']['decidedByUserId']=='105'
    assert call('PUT',dec,receiver,{'decision':'APPROVE'})==source
    station=requests+'/grants/'+data['root_station_grant']+'/revocation'
    call('PUT',station,old,expect=403)
    stopped=call('PUT',station,receiver)
    assert stopped['revokedByUserId']=='105' and call('PUT',station,receiver)==stopped
    former=call('GET',requests+'/'+data['root_station_old'],grantee)
    assert former['effective'] is False and former['outcome']['grant']['approvedByUserId']=='103'
    stop=call('PUT',oldwork+'/revocation',receiver)
    assert call('PUT',oldwork+'/revocation',receiver)==stop
    call('GET',oldwork+'?channel=XIAOHONGSHU',grantee,expect=403)
    call('PUT',newreq,receiver,{**issue,'channel':'WECHAT'},expect=400)
    created=call('PUT',newreq,receiver,issue)
    assert call('PUT',newreq,receiver,issue)==created
    read=grants+'/'+created['grantId']+'?channel=XIAOHONGSHU'
    yes=call('GET',read,grantee)
    assert yes['workUuid']==data['root'] and yes.get('expiresAt') is None
    call('GET',read,outsider,expect=403)
    call('GET',grants+'/'+created['grantId']+'?channel=WECHAT',grantee,expect=403)
    call('GET',images+'/library/'+data['image']['imageUuid']+'/publication-grants/'+created['grantId']+'?channel=XIAOHONGSHU',grantee,expect=403)
    # 用户本人确切另作：只登记新作品的独立许可，并验证祖先站内撤回不会重写本件发布许可。
    from urllib.parse import urlencode
    q=urlencode(dict(sourceUuid=data['root'],sourceRevision=2,sourceHash=data['root_v2'],
        grantId=source['grant']['grantId'],requestedUse='仅用于原店培训'))
    derivative=call('PUT',images+'/derivative-drafts/requests/hr-shared-native-derived?'+q,grantee,
                    raw_body=png(0x2b),mime='image/png')['image']
    assert derivative['imageUuid']!=data['root'] and derivative['version']==1
    derived=images+'/library/'+derivative['imageUuid']+'/publication-grants'
    ownreq=derived+'/requests/'+str(uuid.uuid4())
    independent={**issue,'granteeUserId':'105','purposeNote':'隔离验收：只授这件另作作品'}
    call('PUT',ownreq,grantee,independent,expect=403)
    call('PUT',images+'/derivative-publications/'+derivative['imageUuid'],grantee,
         {'version':1,'contentHash':derivative['contentHash'],'title':'合成明确另作'})
    call('PUT',ownreq,receiver,{**independent,'granteeUserId':'216'},expect=403)
    own=call('PUT',ownreq,grantee,independent)
    assert call('PUT',ownreq,grantee,independent)==own
    ownread=derived+'/'+own['grantId']+'?channel=XIAOHONGSHU'
    assert call('GET',ownread,receiver)['workUuid']==derivative['imageUuid']
    retraction=requests+'/grants/'+source['grant']['grantId']+'/revocation'
    down=call('PUT',retraction,receiver)
    assert down['revokedByUserId']=='105' and call('PUT',retraction,receiver)==down
    assert call('GET',ownread,receiver)['workUuid']==derivative['imageUuid']
    print('HR_SHARED_ORIGINAL_ROOT_NATIVE_COLD_EXACT_TWO_RIGHTS_OLD_HISTORY_OK',flush=True)
    print('HR_SHARED_SIGNED_DERIVATIVE_OWNS_ONLY_NEW_UUID_RIGHTS_INDEPENDENT_FROM_ANCESTOR_OK',flush=True)
