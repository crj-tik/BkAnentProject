"""只由现有隔离正式交接探针载入：同一实际 STORE SAVE 的原稿、站内待核和挂牌。"""
import json,time,uuid
run='hr-linked-store-draft'
request='hr-linked-save-one'
command_route='/agent/supervisor/marketing-draft-runs/'+run+'/commands'
old_login='pilot-agent'
recipient_login='pilot-buyer'

import hashlib
from collections import Counter
from pathlib import Path
from datetime import datetime,timezone,timedelta

combined=(w/'hr-full-combined').is_file()
successor_reuse=(w/'hr-full-successor-reuse').is_file()
station=(w/'hr-full-station-rights').is_file()
derivative_manager=(w/'hr-direct-derivative-manager').is_file()
assert not derivative_manager or station
studio_domain=(w/'hr-studio-domain').is_file()
assert not studio_domain or derivative_manager
if studio_domain:
    import runpy
    from pathlib import Path
    studio_probe=runpy.run_path(str(Path(__file__).with_name('packaged-studio-domain-approval-probe.py')),init_globals={
        'port':port,'call':call,'w':w})
shared=(w/'hr-shared-root').is_file()
multi=(w/'hr-multimember').is_file()
multi_listings=(w/'hr-multi-listings').is_file()
assert not multi_listings or (multi and combined and shared and not station)
store_continuation=(w/'hr-store-continuation').is_file()
assert not store_continuation or multi_listings
original_store_review=(w/'hr-original-store-review').is_file()
assert not original_store_review or store_continuation
first_image_review=(w/'hr-store-first-image-review').is_file()
assert not first_image_review or (original_store_review and multi and shared)
completed_trade=(w/'hr-completed-trade-continuation').is_file()
assert not completed_trade or original_store_review
site_display=(w/'hr-site-display').is_file()
internal_case_mq=(w/'hr-internal-case-mq').is_file()
assert not internal_case_mq or completed_trade
if internal_case_mq:
    import runpy
    from pathlib import Path
    mq_probe=runpy.run_path(str(Path(__file__).with_name('packaged-formal-hr-internal-case-mq.py')))
if shared:
    import runpy
    from pathlib import Path
    shared_probe=runpy.run_path(str(Path(__file__).with_name('packaged-formal-hr-shared-root.py')))
    def shared_checks(data,old,receiver,outsider,effective,finish=False):
        shared_probe['shared_root_checks'](data,call,raw,png,old,receiver,outsider,login('pilot-hr-grantee'),effective,finish)
        if multi:shared_probe['multimember_checks'](data,call,raw,old,receiver,outsider,effective,finish)
dual_pending=(w/'hr-original-dual-pending').is_file()
publication_v2=(w/'hr-v2-formal-publication').is_file()
if publication_v2:
    import runpy
    from pathlib import Path
    v2_hr=runpy.run_path(str(Path(__file__).with_name('packaged-formal-hr-publication-v2.py')))
sales22=(w/'sales22-enabled').is_file()
if sales22:
    import runpy
    from pathlib import Path
    sales_probe=runpy.run_path(str(Path(__file__).with_name('packaged-sales22-waitlist-probe.py')))
library='/marketing/draft-images/library/imports'
project_hr=(w/'customer-role110-hr-native').is_file()
coverage111=(w/'customer-role111-native').is_file()
capacity111=(w/'customer-role111-capacity-native').is_file()
coexist111=(w/'customer-role111-coexist-native').is_file()
paged111=(w/'customer-role111-paged-native').is_file()


def available(owner,token,key):
    body={'ownerCustomerId':int(owner),'requestId':key+'-register',
          'title':'隔离合成原店挂牌','address':'隔离合成地址','communityName':'隔离合成小区',
          'districtCode':'440106','layout':'2室','area':85,'totalPrice':100, 'projectName':'packaged-formal-hr-linked-save合成项目','projectAddress':'packaged-formal-hr-linked-save合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str(key + '-register')}
    house=call('POST','/listings',token,body)
    lid=int(house['id']); v=int(house['version']); path=f'/listings/{lid}/listing-applications'
    app=call('POST',path,token,{'requestId':key+'-open','expectedVersion':v})
    review=call('POST',path+'/'+app['applicationId']+'/review',login('pilot-review'),
                {'requestId':key+'-open-reviewed','expectedSubmittedVersion':v,'decision':'APPROVE'})
    assert review['listingStatus']=='ON_SALE'
    return lid,int(call('GET',f'/listings/{lid}',token)['version'])

def synthetic_document(seq):
    bare="999999"+"19900101"+f"{seq:03d}"
    weights=(7,9,10,5,8,4,2,1,6,3,7,9,10,5,8,4,2)
    return bare+"10X98765432"[sum(int(n)*w for n,w in zip(bare,weights))%11]

def project_fixture(token,house,name,serial,key):
    profile=call('POST','/customers',token,{'profileType':'CUSTOMER','name':name,'mobile':'00000000301'})
    source=int(profile['id'])
    witness=call('POST',f'/customers/{source}/identity-attestation',token,
        {'documentName':name,'documentNumber':synthetic_document(serial),'originalChecked':True})
    assert witness['status']=='DOCUMENT_CHECK_RECORDED'
    inquiry=call('POST',f'/customers/{source}/inquiries',token,
        {'listingId':house,'requestId':key,'inquiryChannel':'OTHER','inquiryContent':'同次隔离项目实际有效咨询'})
    # 原 POST 回执可能仍是待核，必须只读原咨询的实际确认，不把收件当首位。
    rel=str(inquiry['id']);deadline=time.monotonic()+15
    while True:
        rows=[x for x in call('GET',f'/customers/{source}/inquiries',token) if str(x['id'])==rel]
        assert len(rows)==1
        current=rows[0]
        if current['validationState']=='CONFIRMED' and current['projectAttributionStatus']=='FIRST_CONFIRMED':break
        assert current['projectAttributionStatus']=='PENDING_VERIFICATION' and time.monotonic()<deadline
        time.sleep(.2)
    root='/customers/buyer-project-relations'
    view=call('GET',root+'/'+rel,token)
    assert view['relationId']==rel and view['relationVersion']=='1' and view['currentActor']==view['firstActor']
    return {'source':source,'relation':int(rel),'initial':view}

def seed_capacity111(data,old,listing):
    # 普通档案和已核证买方均从真实本人 API 产生，不写源表；同一真实楼盘的不同人是不同关系。
    projects=[project_fixture(old,data['vhome'],f'容量核证买方{n:03}',400+n,f'role111-capacity-project-{n}') for n in range(65)]
    profiles=[x['source'] for x in projects]
    for n in range(195):
        receipt=call('POST','/customers',old,{'profileType':'CUSTOMER','name':f'容量普通档案{n:03}','mobile':'00000000309'})
        profiles.append(int(receipt['id']))
    assert len(set(profiles))==260 and len({x['relation'] for x in projects})==65
    data['capacityProfiles']=profiles;data['capacityProjects']=projects
    if coverage111:
        # 私图上传原每作者32限制保留；预留最后一个槽给冻结后真实补入。
        imports=[];roots=[]
        for n in range(30):
            result=call('POST',library+f'?requestId=role111-capacity-import-{n}',old,raw_body=png(16+n),mime='image/png')
            assert result['visibility']=='PRIVATE' and result['publishable'] is False
            imports.append(result['image'])
        import runpy
        probe=runpy.run_path(str(Path(__file__).with_name('packaged-formal-hr-shared-root.py')))
        for n in range(34):
            roots.append(probe['verified_root'](w,call,old,listing,png,128+n,192+n,publish=False))
        assert len({x['imageUuid'] for x in imports+roots+[data['image']]})==65
        data['capacityImports']=imports;data['capacityRoots']=roots
    print('CUSTOMER_ROLE111_NATIVE_CAPACITY_REAL_NORMAL_SOURCE_260_PROFILES_65_PROJECTS'+('_65_MATERIALS' if coverage111 else '')+'_OK',flush=True)

def enable_coexist111(admin,target,expect_id):
    # 唯一隔离账户：原已授角色保持，仅复用现行管理接口添加实际平台管理角色。
    before=call('GET','/auth/me',target)
    assert int(before['userId'])==expect_id and before['businessAdmin'] is False
    grants=f'/auth/authorization/users/{expect_id}/roles'
    old=call('GET',grants,admin)
    platform=next(x for x in call('GET','/auth/authorization/roles',admin) if x['code']=='PLATFORM_ADMIN')
    assert old and platform['id'] not in {x['roleId'] for x in old}
    result=call('PUT',f'/auth/authorization/users/{expect_id}/platform-administrator',admin,{'enabled':True})
    assert result['targetId']==expect_id
    observed=call('GET','/auth/me',target)
    assert observed['businessAdmin'] is True and observed['permissionRevision']>before['permissionRevision']
    actual=call('GET',grants,admin)
    assert {x['roleId'] for x in actual}=={x['roleId'] for x in old}|{platform['id']}
    assert [x for x in actual if x['roleId']!=platform['id']]==old

def independent_project_before_hr(old,receiver,house):
    data=project_fixture(old,house,'前次独立转入合成买方',301,'role110-hr-admin-first-inquiry')
    path='/customers/buyer-project-relations/'+str(data['relation'])
    admin=login('pilot-admin');roles='/auth/authorization/roles';role=next(x for x in call('GET',roles,admin) if x['code']=='PLATFORM_ADMIN')
    prior=sorted(role['permissionCodes']);grant_path=roles+'/platform-administrator/permissions'
    assert 'customer.buyer.project.transfer' not in prior and 'customer.read.all' not in prior
    call('PUT',grant_path,admin,{'permissionCodes':prior+['customer.buyer.project.transfer','customer.read.all']})
    view=call('GET',path,admin);assert view['canTransfer'] and view['bindingRef']==data['initial']['bindingRef']
    body={'requestId':'role110-hr-first-independent','expectedRelationVersion':view['relationVersion'],
          'bindingRef':view['bindingRef'],'targetUserId':'105'}
    receipt=call('PUT',path+'/transfer',admin,body)
    assert receipt['relationVersion']=='2' and receipt['previousActor']=='103' and receipt['newActor']=='105'
    assert call('PUT',path+'/transfer',admin,body)==receipt
    call('PUT',grant_path,admin,{'permissionCodes':prior})
    call('GET',path,old,expect=403)
    assert call('GET',path,receiver)['currentActor']=='105'
    call('GET',f"/customers/{data['source']}",receiver,expect=403)
    data['receipt']=receipt
    (w/'role110-hr-independent.json').write_text(json.dumps(data))
    print('CUSTOMER_ROLE110_NATIVE_REAL_A_INDEPENDENT_TRANSFER_TO_B_ORIGINAL_SOURCE_UNCHANGED_OK',flush=True)

def seed_combined(old,receiver):
    buyer_name='同案合成买方'
    bp=call('POST','/customers',old,{'profileType':'CUSTOMER','name':buyer_name,'mobile':'00000000056'})
    buyer=int(bp['id'])
    if (w/'customer-role11-native').is_file():
        from urllib.parse import urlencode
        query='/customers?'+urlencode({'profileType':'CUSTOMER','keyword':buyer_name})
        assert [int(c['id']) for c in call('GET',query,old)]==[buyer]
        assert not call('GET',query,receiver)
        call('GET',f'/customers/{buyer}',receiver,expect=403)
        assert int(call('GET',f'/customers/{buyer}',old)['profile']['brokerId'])==401
        # 日常编辑不应删除/替换已有角色；先验证原正常编辑，再确认类型变化不受理。
        body={'profileType':'CUSTOMER','name':buyer_name,'mobile':'00000000056','remark':'合成同一档案原正常编辑'}
        assert int(call('PUT',f'/customers/{buyer}',old,body)['id'])==buyer
        call('PUT',f'/customers/{buyer}',old,{**body,'profileType':'OWNER'},expect=409)
        assert call('GET',f'/customers/{buyer}',old)['profile']['profileType']=='CUSTOMER'
        assert [int(c['id']) for c in call('GET',query,old)]==[buyer]
        print('CUSTOMER_ROLE11_NATIVE_REAL_CREATE_LIST_SEARCH_DETAIL_UPDATE_TYPE_FIXED_AND_PEER_DENIED_OK',flush=True)
        # 只在本轮合成身份正常角色管理接口临时配置既有明确权限；不修改原角色或任何正式授权目录。
        admin=login('pilot-admin')
        other=login('pilot-hr-outsider')
        profile_path=f'/customers/{buyer}'
        grants_path='/auth/authorization/users/214/roles'
        admin_me=call('GET','/auth/me',admin)
        before=call('GET','/auth/me',other)
        assert admin_me['businessAdmin'] is True and before['businessAdmin'] is False and int(before['userId'])==214
        assert not call('GET',query,admin) and not call('GET',query,other)
        call('GET',profile_path,admin,expect=403)
        call('GET',profile_path,other,expect=403)
        def normalized_grants(rows):
            assert isinstance(rows,list) and all(type(r['roleId']) is int for r in rows)
            return sorted((r['roleId'],r.get('validFrom'),r.get('validUntil')) for r in rows)
        original=call('GET',grants_path,admin)
        assert normalized_grants(original)==[(13,None,None)]
        role_path='/auth/authorization/roles'
        created=call('POST',role_path,admin,{'code':'CUSTOMER_ROLE11_WIDE_QA',
            'name':'合成明确全量客源读取','description':'仅本轮原角色范围联验',
            'active':True,'assignable':True,'permissionCodes':['customer.read.all'],'roleType':'JOB'})
        role_id=created['targetId']
        assert type(role_id) is int and role_id>0 and str(uuid.UUID(created['eventId']))==created['eventId']
        configured=[r for r in call('GET',role_path,admin) if r['id']==role_id]
        assert len(configured)==1 and configured[0]['permissionCodes']==['customer.read.all'] and configured[0]['assignable'] is True
        exact=original+[{'roleId':role_id,'validFrom':None,'validUntil':None}]
        changed=call('PUT',grants_path,admin,{'grants':exact})
        assert changed['targetId']==214 and str(uuid.UUID(changed['eventId']))==changed['eventId']
        assert len(changed['versions'])==1 and changed['versions'][0]['userId']==214
        granted=call('GET','/auth/me',other)
        assert granted['businessAdmin'] is False and 'CUSTOMER_ROLE11_WIDE_QA' in granted['roles']
        assert granted['permissionRevision']==changed['versions'][0]['permissionRevision']>before['permissionRevision']
        assert normalized_grants(call('GET',grants_path,admin))==normalized_grants(exact)
        # 原签名本人身份不变，仅明确本项读权限生效；请求条件仍只能收窄。
        assert [int(c['id']) for c in call('GET',query,other)]==[buyer]
        assert not call('GET',query+'&brokerId=414',other)
        data=call('GET',profile_path,other)
        assert int(data['profile']['id'])==buyer and int(data['profile']['brokerId'])==401
        assert data['followRecords']==[] and data['entrustRecords']==[] and data['favoriteListings']==[]
        # 未扩大任何其他业务动作；同一有效登录的这次角色撤回必须立即重新核权。
        call('PUT',profile_path,other,body,expect=403)
        changed_back=call('PUT',grants_path,admin,{'grants':original})
        assert changed_back['targetId']==214 and str(uuid.UUID(changed_back['eventId']))==changed_back['eventId']
        assert len(changed_back['versions'])==1 and changed_back['versions'][0]['userId']==214
        after=call('GET','/auth/me',other)
        assert after['businessAdmin'] is False and 'CUSTOMER_ROLE11_WIDE_QA' not in after['roles']
        assert after['permissionRevision']==changed_back['versions'][0]['permissionRevision']>granted['permissionRevision']
        assert normalized_grants(call('GET',grants_path,admin))==normalized_grants(original) and not call('GET',query,other)
        call('GET',profile_path,other,expect=403)
        assert [int(c['id']) for c in call('GET',query,old)]==[buyer]
        deleted=call('DELETE',role_path+'/'+str(role_id),admin)
        assert deleted['targetId']==role_id and str(uuid.UUID(deleted['eventId']))==deleted['eventId']
        # 管理员同样仅从显式配置取得本项权限。仍用本轮合成角色与原正常配置入口，
        # 保证不更改其他管理权限，验完恢复原清单及原读拒绝；生产角色配置不在范围内。
        admins=[r for r in call('GET',role_path,admin) if r['code']=='PLATFORM_ADMIN']
        assert len(admins)==1
        admin_role=admins[0]
        existing=sorted(admin_role['permissionCodes'])
        assert existing==['auth.handoff.finalize.scope.configure','auth.roles.manage','auth.users.manage']
        adm_path=role_path+'/platform-administrator/permissions'
        before_admin=call('GET','/auth/me',admin)
        admin_change=call('PUT',adm_path,admin,{'permissionCodes':existing+['customer.read.all']})
        assert admin_change['targetId']==admin_role['id'] and str(uuid.UUID(admin_change['eventId']))==admin_change['eventId']
        versions=[v for v in admin_change['versions'] if v['userId']==101]
        admin_granted=call('GET','/auth/me',admin)
        assert len(versions)==1 and admin_granted['businessAdmin'] is True
        assert admin_granted['permissionRevision']==versions[0]['permissionRevision']>before_admin['permissionRevision']
        assert [int(c['id']) for c in call('GET',query,admin)]==[buyer]
        assert int(call('GET',profile_path,admin)['profile']['id'])==buyer
        admin_back=call('PUT',adm_path,admin,{'permissionCodes':existing})
        assert admin_back['targetId']==admin_role['id'] and str(uuid.UUID(admin_back['eventId']))==admin_back['eventId']
        after_admin=call('GET','/auth/me',admin)
        versions_back=[v for v in admin_back['versions'] if v['userId']==101]
        assert len(versions_back)==1 and after_admin['businessAdmin'] is True
        assert after_admin['permissionRevision']==versions_back[0]['permissionRevision']>admin_granted['permissionRevision']
        assert [sorted(r['permissionCodes']) for r in call('GET',role_path,admin) if r['code']=='PLATFORM_ADMIN']==[existing]
        assert not call('GET',query,admin)
        call('GET',profile_path,admin,expect=403)
        print('CUSTOMER_ROLE11_NATIVE_REAL_CURRENT_EXACT_ROLE_GRANT_NON_ADMIN_WIDE_ADMIN_EXPLICIT_ONLY_AND_REVOKED_OK',flush=True)
    owner=call('POST','/customers',receiver,{'profileType':'OWNER','name':'预约房合成房主','mobile':'00000000057'})
    proof=call('POST',f"/customers/{owner['id']}/identity-attestation",receiver,
        {'documentName':'预约房合成房主','documentNumber':synthetic_document(169),'originalChecked':True})
    assert proof['status']=='DOCUMENT_CHECK_RECORDED' and proof['attestationId']
    vhome,ver=available(owner['id'],receiver,'hr-combined-view')
    # 本轮新正式签约前须有本人实际正式咨询；原买方核验移到原咨询之前，不追加或伪造原记录。
    buyer_identity=call('POST',f'/customers/{buyer}/identity-attestation',old,
        {'documentName':buyer_name,'documentNumber':synthetic_document(92),'originalChecked':True})
    assert buyer_identity['status']=='DOCUMENT_CHECK_RECORDED' and buyer_identity['attestationId']
    inquiry=call('POST',f'/customers/{buyer}/inquiries',old,{'listingId':vhome,'requestId':'hr-combined-inquiry',
        'inquiryChannel':'OTHER','inquiryContent':'合成客户本人未结问询'})
    assert inquiry['status']=='OPEN' and inquiry['validationState']=='CONFIRMED' and int(inquiry['checkedListingVersion'])==ver
    if project_hr:independent_project_before_hr(old,receiver,vhome)
    planned=(datetime.now(timezone.utc)+timedelta(days=3)).replace(microsecond=0).isoformat(timespec='milliseconds')
    appointment=call('POST',f'/listings/{vhome}/viewing-appointments',old,{'inquiryId':int(inquiry['id']),
        'expectedListingVersion':ver,'requestId':'hr-combined-appointment','plannedAt':planned})
    assert appointment['originalStatus']=='SCHEDULED'
    picture=call('POST',library+'?requestId=hr-combined-private',old,raw_body=png(),mime='image/png')
    assert picture['visibility']=='PRIVATE' and picture['publishable'] is False and picture['image']['version']==1
    seller_name='退回房合成房主'
    hold_owner=call('POST','/customers',old,{'profileType':'OWNER','name':seller_name,'mobile':'00000000058'})
    seller=int(hold_owner['id'])
    doc=call('POST',f'/customers/{seller}/identity-attestation',old,
        {'documentName':seller_name,'documentNumber':synthetic_document(91),'originalChecked':True})
    assert doc['status']=='DOCUMENT_CHECK_RECORDED' and doc['attestationId']
    thome,ver=available(seller,old,'hr-combined-transfer')
    # 真实同一项目、本人原有效咨询可复用，不另造问询或首次，按当前实际读回有效结论。
    if (w/'customer-role18-hr-native').is_file():
        known=call('POST',f'/customers/{buyer}/inquiries',old,{'listingId':thome,'requestId':'role18-hr-reuse',
            'inquiryChannel':'OTHER','inquiryContent':'合成同项目签约原咨询','reuseVerifiedProject':True})
        assert known['id']==inquiry['id'] and known['projectReuse'] is True and int(known['requestedListingId'])==thome
        assert any(x['id']==inquiry['id'] and x['validationState']=='CONFIRMED' and x['projectAttributionStatus']=='FIRST_CONFIRMED'
            for x in call('GET',f'/customers/{buyer}/inquiries',old))

    drafts=f'/listings/{thome}/signing/drafts'
    draft=call('POST',drafts,old,{'buyerProfileId':buyer,'expectedVersion':ver,'requestId':'hr-combined-signing-draft'})
    signed=call('POST',drafts+f"/{draft['draftId']}/submit",old,
             {'requestId':'hr-combined-sign','signedConfirmed':True,
              'signedAt':(datetime.now(timezone.utc)-timedelta(seconds=60)).isoformat(timespec='milliseconds'),
              'declaredPriceYuan':100,'evidenceNote':'隔离确切合成签约'})
    assert signed['originalStatus']=='PENDING_REVIEW'
    reg=f"/listings/{thome}/signing/registrations/{signed['signingId']}"
    signer=login('pilot-sign-review');transfer_reviewer=login('pilot-transfer-review')
    sr=call('GET',reg,signer)
    approved=call('POST',reg+'/approve',signer,{'requestId':'hr-combined-sign-approved','holdId':signed['holdId'],
        'expectedRegistrationRevision':sr['registrationRevision'],'expectedFactsRevision':sr['factsRevision'],
        'versionDigest':sr['versionDigest'],'reason':'隔离独立专岗确认'})
    submit=reg+'/transfer-submissions'
    cmd={'requestId':'hr-combined-transfer-first','approvalId':approved['approvalId'],'holdId':approved['holdId'],
        'expectedRegistrationRevision':approved['registrationRevision'],'expectedEvidenceRevision':0,
        'reportedTransferredAt':datetime.now(timezone.utc).isoformat(timespec='milliseconds'),'evidenceNote':'合成真实首次材料'}
    first=call('POST',submit,old,cmd)
    check=call('GET',reg+'/transfer-review/current',transfer_reviewer)
    assert first['submissionId']==check['submissionId'] and int(first['evidenceRevision'])==1
    returned=call('POST',reg+'/transfer-review/return',transfer_reviewer,
         {**{k:check[k] for k in ('approvalId','holdId','registrationRevision','submissionId','evidenceRevision','contentDigest')},
          'requestId':'hr-combined-transfer-return','reason':'隔离独立审核原件退回'})
    assert call('GET',submit+'/current',old)['status']=='RETURNED'
    correction={**cmd,'requestId':'hr-combined-transfer-recipient-correction','expectedEvidenceRevision':1,
                'expectedReturnId':returned['returnId'],'revisionReason':'指定接手人补正同一真实退回',
                'evidenceNote':'同案精确补正非替换原件'}
    return {'buyer':buyer,'inquiry':int(inquiry['id']),'vhome':vhome,'appointment':appointment['appointmentId'],
            'planned':appointment['plannedAt'],'image':picture['image'],'return_reg':reg,'return_first':first['submissionId'],
            'return_digest':check['contentDigest'],'correction':correction}

def seed_multi_listing(old,buyer):
    # 真实签约、退回和待审均走原路由和独审，只把既有类型放进同一全量清单。
    signer=login('pilot-sign-review');transfer=login('pilot-transfer-review')
    def submit(key,seq):
        name='原店合成卖方'+str(seq)
        owner=call('POST','/customers',old,{'profileType':'OWNER','name':name,'mobile':'000000000'+str(seq)})
        att=call('POST',f"/customers/{owner['id']}/identity-attestation",old,{'documentName':name,
            'documentNumber':synthetic_document(seq),'originalChecked':True})
        assert att['status']=='DOCUMENT_CHECK_RECORDED'
        lid,version=available(owner['id'],old,key)
        root=f'/listings/{lid}/signing/drafts'
        draft=call('POST',root,old,{'buyerProfileId':buyer,'expectedVersion':version,'requestId':key+'-draft'})
        when=(datetime.now(timezone.utc)-timedelta(seconds=45)).isoformat(timespec='milliseconds')
        signed=call('POST',root+'/'+draft['draftId']+'/submit',old,{'requestId':key+'-signed','signedConfirmed':True,
             'signedAt':when,'declaredPriceYuan':100,'evidenceNote':'隔离同案并列签约的确切原件'})
        assert signed['originalStatus']=='PENDING_REVIEW'
        return f"/listings/{lid}/signing/registrations/{signed['signingId']}",signed['holdId']
    reg,hold=submit('hr-multi-returned-second',96)
    x=call('GET',reg,signer)
    approved=call('POST',reg+'/approve',signer,{'requestId':'hr-multi-returned-signed-approved','holdId':hold,
        'expectedRegistrationRevision':x['registrationRevision'],'expectedFactsRevision':x['factsRevision'],
        'versionDigest':x['versionDigest'],'reason':'隔离原专项真实签约批准'})
    path=reg+'/transfer-submissions'
    command={'requestId':'hr-multi-returned-first','approvalId':approved['approvalId'],'holdId':approved['holdId'],
         'expectedRegistrationRevision':approved['registrationRevision'],'expectedEvidenceRevision':0,
         'reportedTransferredAt':datetime.now(timezone.utc).isoformat(timespec='milliseconds'),'evidenceNote':'隔离真实第二笔待核材料'}
    first=call('POST',path,old,command)
    current=call('GET',reg+'/transfer-review/current',transfer)
    assert current['submissionId']==first['submissionId']
    returned=call('POST',reg+'/transfer-review/return',transfer,{**{k:current[k] for k in ('approvalId','holdId','registrationRevision','submissionId','evidenceRevision','contentDigest')},
          'requestId':'hr-multi-returned-independent','reason':'隔离原审核第二笔真实退回'})
    correction={**command,'requestId':'hr-multi-returned-correction','expectedEvidenceRevision':1,
          'expectedReturnId':returned['returnId'],'revisionReason':'同案第二原回执','evidenceNote':'隔离合成第二笔接手人的材料'}
    return dict(transfer=path,source=first['submissionId'],correction=correction,
        pending=[submit('hr-multi-pending-one',97),submit('hr-multi-pending-two',98)])

def assert_multi_listing(data,old,receiver,outsider,effective,finish=False):
    submit=data['transfer']
    path=submit+'/current'
    if not effective:
        call('GET',path,receiver,expect=403)
        assert call('GET',path,old)['submissionId']==data['source']
    else:
        for denied in (old,outsider):call('GET',path,denied,expect=403)
        assert call('GET',path,receiver)['submissionId']==data['source']
    signer=login('pilot-sign-review')
    for reg,hold in data['pending']:
        if not effective:
            call('GET',reg,receiver,expect=403)
            assert call('GET',reg,old)['status']=='PENDING_REVIEW'
        else:
            for denied in (old,outsider):call('GET',reg,denied,expect=403)
            view=call('GET',reg,receiver)
            assert view['status']=='PENDING_REVIEW' and view['primaryHoldActive'] is True and view.get('versionDigest') is None
        if finish:
            x=call('GET',reg,signer)
            requested={'requestId':'hr-multi-confirm-'+hold,'holdId':hold,
                'expectedRegistrationRevision':x['registrationRevision'],'expectedFactsRevision':x['factsRevision'],
                'versionDigest':x['versionDigest'],'reason':'同案仍由原签约独立专岗办理'}
            call('POST',reg+'/approve',receiver,requested,expect=403)
            approved=call('POST',reg+'/approve',signer,requested)
            assert approved['holdId']==hold and call('POST',reg+'/approve',signer,requested)==approved
    if finish:
        path=submit+'/correct-returned'
        correction={**data['correction'],'reportedTransferredAt':datetime.now(timezone.utc).isoformat(timespec='milliseconds')}
        call('POST',path,old,correction,expect=403)
        done=call('POST',path,receiver,correction)
        assert done['submissionId']!=data['source'] and int(done['evidenceRevision'])==2
        assert call('POST',path,receiver,correction)==done
        assert call('GET',submit.removesuffix('/transfer-submissions')+'/transfer-review/current',login('pilot-transfer-review'))['submissionId']==done['submissionId']
        print('HR_FORMAL_V2_MULTIPLE_SIGNING_AND_RETURNED_CONTINUE_WITH_REAL_ROLES_OK',flush=True)

def seed_station_rights(old,receiver,data):
    # 新单经纪待审只挂确切原首审和原交易；原过户房和业务版各自独立。
    owner_name='待审房合成房主'
    owner=call('POST','/customers',old,{'profileType':'OWNER','name':owner_name,'mobile':'00000000059'})
    attest=call('POST',f"/customers/{owner['id']}/identity-attestation",old,
        {'documentName':owner_name,'documentNumber':synthetic_document(94),'originalChecked':True})
    assert attest['status']=='DOCUMENT_CHECK_RECORDED'
    house,ver=available(owner['id'],old,'hr-station-pending')
    body={'requestId':'hr-station-pending-signed','signedConfirmed':True,
          'signedAt':(datetime.now(timezone.utc)-timedelta(seconds=60)).isoformat(timespec='milliseconds'),
          'declaredPriceYuan':100,'evidenceNote':'隔离原待审签约真实材料'}
    if dual_pending:
        buyer=login('pilot-hr-outsider')
        buyer_name='隔离确切跨店原买方档案'
        profile=call('POST','/customers',buyer,{'profileType':'CUSTOMER','name':buyer_name,'mobile':'00000000060'})
        proof=call('POST',f"/customers/{profile['id']}/identity-attestation",buyer,
            {'documentName':buyer_name,'documentNumber':synthetic_document(95),'originalChecked':True})
        assert proof['status']=='DOCUMENT_CHECK_RECORDED'
        path=f'/listings/{house}/signing/collaborations'
        invite=call('POST',path,old,{'expectedListingVersion':ver,'buyerUserId':214,'requestId':'hr-station-original-dual-invite'})
        collaboration=path+'/'+invite['collaborationId']
        bc={'expectedCollaborationVersion':1,'requestId':'hr-station-original-dual-bc','buyerProfileId':int(profile['id'])}
        sc={'expectedCollaborationVersion':1,'requestId':'hr-station-original-dual-sc'}
        call('POST',collaboration+'/buyer-confirmation',old,bc,expect=403)
        call('POST',collaboration+'/seller-confirmation',buyer,sc,expect=403)
        call('POST',collaboration+'/buyer-confirmation',receiver,bc,expect=403)
        actual_inquiry=call('POST',f"/customers/{profile['id']}/inquiries",buyer,
            {'listingId':house,'requestId':'hr-station-dual-inquiry','inquiryChannel':'OTHER',
             'inquiryContent':'隔离当前买方真实签约咨询','reuseVerifiedProject':True})
        assert any(x['id']==actual_inquiry['id'] and x['validationState']=='CONFIRMED'
            and x['projectAttributionStatus'] in ('FIRST_CONFIRMED','NOT_FIRST')
            for x in call('GET',f"/customers/{profile['id']}/inquiries",buyer))
        original_buyer=call('POST',collaboration+'/buyer-confirmation',buyer,bc)
        body['expectedCollaborationVersion']=1
        call('POST',collaboration+'/registration',old,body,expect=409) # 买方单签不能登记或占主位。
        original_seller=call('POST',collaboration+'/seller-confirmation',old,sc)
        assert original_buyer['collaborationId']==original_seller['collaborationId']==invite['collaborationId']
        call('POST',collaboration+'/registration',buyer,body,expect=403)
        signed=call('POST',collaboration+'/registration',old,body)
        assert call('POST',collaboration+'/registration',old,body)==signed
        assert call('GET',collaboration+'/registration',old)['signingId']==signed['signingId']
        data.update(dual_collaboration=collaboration,dual_buyer=original_buyer,dual_register=body,dual_receipt=signed)
    else:
        root=f'/listings/{house}/signing/drafts'
        draft=call('POST',root,old,{'buyerProfileId':data['buyer'],'expectedVersion':ver,'requestId':'hr-station-pending-draft'})
        signed=call('POST',root+f"/{draft['draftId']}/submit",old,body)
    assert signed['originalStatus']=='PENDING_REVIEW'
    data['pending_signing']=f"/listings/{house}/signing/registrations/{signed['signingId']}"
    data['pending_hold']=signed['holdId']
    data['pending_home']=house
    base='/marketing/draft-images'
    requests=base+'/derivative-applications'
    upstream=login('pilot-hr-upstream'); grantee=login('pilot-hr-grantee')
    rootid,rootsha=(w/'hr-station-root').read_text().split()
    publish=call('POST',base+'/library/'+rootid+'/publish',upstream,{'version':1,'contentHash':rootsha})
    assert publish['imageUuid']==rootid
    call('PUT',base+'/library/'+rootid+'/scope',upstream,{'scope':'STORE'})
    purpose='原店内部培训'
    app=call('PUT',requests+'/requests/hr-station-upstream/exact',old,
        {'sourceImageUuid':rootid,'requestedUse':purpose,'expectedSourceVersion':1,'expectedSourceHash':rootsha})
    grant=call('PUT',requests+'/'+app['applicationId']+'/decision',upstream,{'decision':'APPROVE'})['grant']['grantId']
    from urllib.parse import urlencode
    pixels=png()
    query=urlencode({'sourceUuid':rootid,'sourceRevision':1,'sourceHash':rootsha,'grantId':grant,'requestedUse':purpose})
    derived=call('PUT',base+'/derivative-drafts/requests/hr-station-direct-exact?'+query,old,raw_body=pixels,mime='image/png')['image']
    derived_id=derived['imageUuid']
    pub=call('PUT',base+'/derivative-publications/'+derived_id,old,
        {'version':1,'contentHash':derived['contentHash'],'title':'合成实际站内衍生源'})['publishedPreviewRef']
    body={'sourceImageUuid':derived_id,'sourcePublicationRef':pub,'requestedUse':purpose,
          'expectedSourceVersion':1,'expectedSourceHash':derived['contentHash']}
    before=call('PUT',requests+'/requests/hr-station-old-child/exact',grantee,body)['applicationId']
    old_grant=call('PUT',requests+'/'+before+'/decision',old,{'decision':'APPROVE'})['grant']
    alternate={**body,'requestedUse':'隔离申请超出原店培训'} if studio_domain else body
    after=call('PUT',requests+'/requests/hr-station-new-child/exact',grantee,alternate)['applicationId']
    if studio_domain:
        data['studio_domain_original']=studio_probe['before'](requests,derived_id,after,old,grantee)
    assert old_grant['upstreamGrants'][0]['grantId']==grant
    data.update({'upstream_right':grant,'upstream_application':app['applicationId'],'direct_source':derived_id,
                 'direct_pending':after,'direct_old_app':before,'direct_old_grant':old_grant['grantId'],
                 'direct_pub':pub,'direct_sha':derived['contentHash']})

def direct_manager_checks(data,old,receiver,outsider,phase):
    from urllib.parse import urlencode
    requests='/marketing/draft-images/derivative-applications'
    drafts='/marketing/draft-images/derivative-drafts'
    upstream=login('pilot-hr-upstream'); grantee=login('pilot-hr-grantee')
    new_app=requests+'/'+data.get('studio_domain_new_application',data['direct_pending'])
    approval=new_app+'/decision'
    revocation=requests+'/grants/'+data['direct_old_grant']+'/revocation'
    old_app=requests+'/'+data['direct_old_app']
    approve={'decision':'APPROVE'}
    top=call('GET',requests+'/'+data['upstream_application'],old)
    assert top['effective'] is True and top.get('revocation') is None
    assert top['outcome']['grant']['grantId']==data['upstream_right']
    for other in (old,outsider,upstream,grantee):
        call('PUT',approval,other,approve,expect=403)
        call('PUT',revocation,other,expect=403)
    def create(key,grant,color,who=grantee,expect=200):
        q=urlencode({'sourceUuid':data['direct_source'],'sourceRevision':1,'sourceHash':data['direct_sha'],
             'grantId':grant,'requestedUse':'原店内部培训'})
        made=call('PUT',drafts+'/requests/manager-'+key+'?'+q,who,raw_body=png(color),mime='image/png',expect=expect)
        if expect==200:
            assert made['creatorUserId']=='216' and made['directGrant']['grantId']==grant
            assert made['sourceImage']=={'imageUuid':data['direct_source'],'version':1,'contentHash':data['direct_sha']}
            assert made['image']['contentHash']==hashlib.sha256(png(color)).hexdigest()
            return made
    if phase=='resume':
        former=call('GET',old_app,grantee)
        assert former['effective'] is True and former['outcome']['grant']['approvedByUserId']=='103'
        prior=create('old-before-revocation',data['direct_old_grant'],0x66)
        if studio_domain:
            studio_probe['reject_and_resubmit'](requests,data,old,receiver,grantee,outsider)
            new_app=requests+'/'+data['studio_domain_new_application']
            approval=new_app+'/decision'
        for expires in (None,'2090-01-02T00:00:00Z'):
            call('PUT',approval,receiver,{**approve,'expiresAt':expires},expect=400)
        assert call('GET',new_app,grantee).get('outcome') is None
        saved=call('PUT',approval,receiver,approve)
        assert saved['decision']['decidedByUserId']=='105' and saved['grant']['approvedByUserId']=='105'
        assert 'expiresAt' not in saved['grant'] and saved['grant']['granteeUserId']=='216'
        assert [g['grantId'] for g in saved['grant']['upstreamGrants']]==[data['upstream_right']]
        new_grant=saved['grant']['grantId']
        assert new_grant!=data['direct_old_grant']
        first=create('new-one',new_grant,0x67)
        second=create('new-two',new_grant,0x68)
        assert len({data['direct_source'],*(x['image']['imageUuid'] for x in (prior,first,second))})==4
        stopped=call('PUT',revocation,receiver)
        assert stopped['revokedByUserId']=='105' and stopped['grant']['grantId']==data['direct_old_grant']
        assert call('GET',old_app,grantee)['outcome']==former['outcome']
        data['direct_proof']={'approved':saved,'revoked':stopped,'drafts':[prior,first,second]}
        (w/'hr-full-data').write_text(json.dumps(data))
        if studio_domain:
            studio_probe['after'](requests,data,old,receiver,grantee)
            (w/'hr-full-data').write_text(json.dumps(data))
        print('CREATION_GRANT_NATIVE_REAL_SUCCESSOR_APPROVES_AND_REVOKES_ONLY_OLD_DIRECT_GRANT_OK',flush=True)
    else:
        assert phase=='cold'
    proof=data['direct_proof']
    assert call('PUT',approval,receiver,approve)==proof['approved']
    assert call('PUT',revocation,receiver)==proof['revoked']
    old_state=call('GET',old_app,grantee); current=call('GET',new_app,grantee)
    assert old_state['effective'] is False and old_state['revocation']==proof['revoked']
    assert old_state['outcome']['grant']['approvedByUserId']=='103'
    assert current['effective'] is True and current['outcome']==proof['approved'] and current.get('revocation') is None
    for draft in proof['drafts']:
        path=drafts+'/'+draft['image']['imageUuid']
        assert call('GET',path,grantee)==draft
        code,pixels=raw('GET',path+'/image',grantee)
        assert code==200 and hashlib.sha256(pixels).hexdigest()==draft['image']['contentHash']
        for person in (old,receiver,outsider):call('GET',path,person,expect=404)
    create('old-denied-'+phase,data['direct_old_grant'],0x69,expect=403)
    create('cannot-borrow-'+phase,proof['approved']['grant']['grantId'],0x6a,who=receiver,expect=403)
    if phase=='cold':
        if studio_domain:studio_probe['after'](requests,data,old,receiver,grantee,cold=True)
        print('CREATION_GRANT_NATIVE_COLD_SAME_DIRECT_RECEIPTS_AND_PRIVATE_PNG_OK',flush=True)

def station_checks(data,old,receiver,outsider,effective,actual=False):
    if not station:return
    reg=data['pending_signing']
    requests='/marketing/draft-images/derivative-applications'
    pending=requests+'/sources/'+data['direct_source']+'/pending'
    decision=requests+'/'+data['direct_pending']+'/decision'
    if not effective:
        call('GET',reg,receiver,expect=403)
        call('GET',pending,receiver,expect=403)
        assert call('GET',reg,old)['status']=='PENDING_REVIEW'
        return
    call('GET',reg,old,expect=403);call('GET',reg,outsider,expect=403)
    stage=call('GET',reg,receiver)
    assert stage['status']=='PENDING_REVIEW' and stage['primaryHoldActive'] is True
    assert stage.get('originalHoldId') is None and stage.get('versionDigest') is None
    visible=call('GET',pending,receiver)
    expected=set() if derivative_manager and 'direct_proof' in data else {data['direct_pending']}
    assert {a['applicationId'] for a in visible}==expected
    call('GET',pending,old,expect=403);call('GET',pending,outsider,expect=403)
    if not actual:return
    if dual_pending:
        path=data['dual_collaboration']
        call('GET',path+'/registration',old,expect=403)
        call('GET',path+'/registration',receiver,expect=403)
        call('GET',path+'/buyer-confirmation',receiver,expect=403)
        call('GET',path+'/seller-confirmation',receiver,expect=403)
        assert call('GET',path+'/buyer-confirmation',outsider)==data['dual_buyer']
        call('POST',path+'/registration',receiver,data['dual_register'],expect=403)
        call('POST',path+'/registration',outsider,data['dual_register'],expect=403)
        for changed in ({'expectedCollaborationVersion':2},{'requestId':'hr-dual-other-business-key'},
                        {'evidenceNote':'隔离同键不同声明原件'}):
            call('POST',path+'/registration',old,{**data['dual_register'],**changed},expect=409)
        assert call('POST',path+'/registration',old,data['dual_register'])==data['dual_receipt']
    if not derivative_manager:
        # 原负例照旧：上游撤回后接手不能重新批准下游。
        call('PUT',decision,receiver,{'decision':'APPROVE'},expect=403)
        call('PUT',decision,old,{'decision':'REJECT','reason':'旧作者不得迟到决定'},expect=403)
        rejected={'decision':'REJECT','reason':'上游正式撤回，当前用途无可依赖许可'}
        saved=call('PUT',decision,receiver,rejected)
        assert saved['decision']['decidedByUserId']=='105' and call('PUT',decision,receiver,rejected)==saved
        revoked=call('PUT',requests+'/grants/'+data['direct_old_grant']+'/revocation',receiver)
        assert revoked['revokedByUserId']=='105' and call('PUT',requests+'/grants/'+data['direct_old_grant']+'/revocation',receiver)==revoked
        former=call('GET',requests+'/'+data['direct_old_app'],login('pilot-hr-grantee'))
        assert former['effective'] is False and former['outcome']['grant']['approvedByUserId']=='103'
    signer=login('pilot-sign-review'); current=call('GET',reg,signer)
    if dual_pending:
        queue='/listings/signing-review/queue?limit=50'
        assert any(q['signingId']==reg.rsplit('/',1)[-1] for q in call('GET',queue,signer)['items'])
        for actor in (old,receiver,outsider):call('GET',queue,actor,expect=403)
    command={'requestId':'hr-station-independent-signing-approve','holdId':data['pending_hold'],
          'expectedRegistrationRevision':current['registrationRevision'],'expectedFactsRevision':current['factsRevision'],
          'versionDigest':current['versionDigest'],'reason':'仍由实际原独立签约专岗办理'}
    call('POST',reg+'/approve',receiver,command,expect=403)
    result=call('POST',reg+'/approve',signer,command)
    assert result['holdId']==data['pending_hold'] and result['approvalId']
    assert call('POST',reg+'/approve',signer,command)==result
    if dual_pending:
        # 原卖方正常历史仍可读，在审职责投影不把原买方或接手人变成原登记人。
        assert call('GET',data['dual_collaboration']+'/registration',old)['status']=='APPROVED'



def exact_customer_visibility_read(path,receiver):
    """一条真实获准读请求证明业务授权可用；503 本身从不等于拒绝。"""
    import os
    from pathlib import Path
    service=Path(os.environ['BK_HR_SHARED_CUSTOMER_COLD_LOG'])
    access=Path(os.environ['BK_HR_SHARED_CUSTOMER_COLD_ACCESS'])
    off=service.stat().st_size
    access_off=access.stat().st_size if access.exists() else 0
    status,reply=raw('GET',path,receiver)
    if status==503 and not successor_reuse:
        def tail(p,offset):
            if not p.exists():return ''
            with p.open('rb') as f:
                f.seek(offset)
                return f.read(262144).decode('utf-8',errors='replace')
        body=json.loads(reply)
        assert body.get('code')=='AUTHORIZATION_UNAVAILABLE',('冷客户读取非验证过的503类型',body.get('code'))
        target='GET '+path+' 503'
        # 只等访问日志落盘，不发送额外访问；跨入 Customer 才允许匹配该独立 RPC。
        access_lines=tail(access,access_off).splitlines()
        if target not in access_lines:
            time.sleep(.15)
            access_lines=tail(access,access_off).splitlines()
        event=tail(service,off)
        prefix='HR_CUSTOMER_COLD_VISIBILITY_RPC_CHECK_TIMEOUT '
        verified_timeout=any(line.endswith(prefix+phase) for line in event.splitlines()
                             for phase in ('CLIENT_SEND','SERVER_RESPONSE'))
        reached_customer=target in access_lines
        assert reached_customer and verified_timeout,(
            '冷客户授权不可用，未证实该可见性RPC超时',reached_customer,verified_timeout)
        print('HR_SHARED_COLD_CUSTOMER_VISIBILITY_TIMEOUT_ONE_READ_RETRY',flush=True)
        status,reply=raw('GET',path,receiver)
    assert status==200,('客户获准读取必须成功',status)
    parsed=json.loads(reply)
    assert parsed.get('success') is True and 'data' in parsed
    return parsed['data']


def capacity_current_checks(data,previous,receiver,outsider):
    current_id=str(call('GET','/auth/me',receiver)['userId'])
    assert current_id in ('105','236')
    version='2' if current_id=='105' else '3'
    immutable=('relationId','projectKey','firstListingId','firstActor','firstBroker','firstStore')
    for project in data['capacityProjects']:
        path='/customers/buyer-project-relations/'+str(project['relation'])
        assigned=call('GET',path,receiver)
        assert all(assigned[k]==project['initial'][k] for k in immutable)
        assert assigned['firstActor']=='103' and assigned['currentActor']==current_id and assigned['relationVersion']==version
        call('GET',path,previous,expect=403)
    for source in (data['capacityProfiles'][0],data['capacityProfiles'][len(data['capacityProfiles'])//2],data['capacityProfiles'][-1]):
        path='/customers/'+str(source)
        profile=call('GET',path,receiver)['profile']
        assert int(profile['id'])==source and int(profile['brokerId'])==(403 if current_id=='105' else 436)
        call('GET',path,previous,expect=403);call('GET',path,outsider,expect=403)
    print('CUSTOMER_ROLE111_NATIVE_CAPACITY_REAL_ALL_65_ORIGINAL_RELATIONS_NEW_HANDLER_NO_PRIOR_ACCESS_OK '+phase,flush=True)
    if coverage111:
        assert current_id=='105' or (paged111 and current_id=='236')
        for image in data['capacityImports']:
            path=library+'/'+image['imageUuid'];exact=path+'/versions/1/'+image['contentHash']
            head=call('GET',path,receiver)
            assert head['visibility']=='PRIVATE' and head['publishable'] is False and head['image']==image
            code,body=raw('GET',exact,receiver)
            assert code==200 and hashlib.sha256(body).hexdigest()==image['contentHash']
            assert raw('GET',exact,previous)[0] in (403,404) and raw('GET',exact,outsider)[0] in (403,404)
        for image in data['capacityRoots']:
            path='/marketing/draft-images/library/'+image['imageUuid']+'/draft'
            exact=path+'/versions/'+str(image['version'])+'/'+image['contentHash']
            assert call('GET',path,receiver)==image
            code,body=raw('GET',exact,receiver)
            assert code==200 and hashlib.sha256(body).hexdigest()==image['contentHash']
            assert raw('GET',exact,previous)[0] in (403,404) and raw('GET',exact,outsider)[0] in (403,404)
        print('CUSTOMER_ROLE111_NATIVE_CAPACITY_REAL_ALL_64_ADDITIONAL_PRIVATE_BYTES_AND_OLD_OWNER_DENIAL_OK '+phase,flush=True)

def combined_checks(data,previous,receiver,outsider,effective,act_now=False,previous_private_status=403):
    buyer='/customers/'+str(data['buyer']); inquiries=buyer+'/inquiries'
    app=f"/listings/{data['vhome']}/viewing-appointments/{data['appointment']}"
    submit=data['return_reg']+'/transfer-submissions'
    pic=library+'/'+data['image']['imageUuid']; exact=pic+'/versions/1/'+data['image']['contentHash']
    if coverage111:
        # 新图始终未引用、未共享；按实际原版本和字节核对，不把管理责任等同发布用权。
        second=data['latePrivate']; second_path=library+'/'+second['imageUuid']
        call('GET',second_path,outsider,expect=404)
        if effective:
            call('GET',second_path,previous,expect=previous_private_status)
            managed=call('GET',second_path,receiver)
            assert managed['visibility']=='PRIVATE' and managed['publishable'] is False and managed['image']==second
            code,body=raw('GET',second_path+'/versions/1/'+second['contentHash'],receiver)
        else:
            call('GET',second_path,receiver,expect=404)
            code,body=raw('GET',second_path+'/versions/1/'+second['contentHash'],previous)
        assert code==200 and hashlib.sha256(body).hexdigest()==second['contentHash']
        print('CUSTOMER_ROLE111_NATIVE_REAL_IDLE_SECOND_PRIVATE_EXACT_BYTES_VISIBILITY_OK '+('EFFECTIVE' if effective else 'UNCOMMITTED'),flush=True)
    if not effective:
        call('GET',buyer,receiver,expect=403); call('GET',app,receiver,expect=403)
        call('GET',pic,receiver,expect=404); call('GET',submit+'/current',receiver,expect=403)
        pre_status,pre_bytes=raw('GET',exact,previous)
        assert pre_status==200 and hashlib.sha256(pre_bytes).hexdigest()==data['image']['contentHash'],('原作者私图不应提前失权',pre_status)
        if sales22:sales_probe['handoff_reads'](call,data['candidate_origin'],previous,receiver,outsider)
        return
    customer_probe=((shared or coverage111) and phase=='cold') or (
        successor_reuse and phase in ('resume','cold','successor-warm','successor-cold') and not act_now)
    if customer_probe:
        # RPC 端口已就绪并不等于本条惰性证据链已连接；用本案获准人真实 GET，之后仍分别要求前经办和外人403。
        profile=exact_customer_visibility_read(buyer,receiver)['profile']
        expected_broker=436 if phase in ('successor-warm','successor-cold') else 403
        assert int(profile['id'])==data['buyer'] and int(profile['brokerId'])==expected_broker
        assert any(int(i['id'])==data['inquiry'] and i['status']=='OPEN'
                   for i in call('GET',inquiries,receiver))
        # 在同一已生效业务链路下逐一验原人/他人真的403，错误响应不计入通过。
        for path in (buyer,inquiries):
            call('GET',path,previous,expect=403);call('GET',path,outsider,expect=403)
        marker='HR_SHARED_COLD_CUSTOMER_EFFECTIVE_READS_AND_ACTUAL_DENIALS_OK'
        if successor_reuse:
            case='SECOND' if phase.startswith('successor-') else 'FIRST'
            temperature='COLD' if phase.endswith('cold') else 'WARM'
            marker='HR_REPEAT_'+case+'_CASE_CUSTOMER_'+temperature+'_REAL_READ_AND_DENIALS_OK'
        print(marker,flush=True)
    if capacity111 and effective and not act_now and phase in ('resume','cold','successor-warm','successor-cold'):
        capacity_current_checks(data,previous,receiver,outsider)
    if (w/'customer-role11-native').is_file():
        from urllib.parse import urlencode
        query='/customers?'+urlencode({'profileType':'CUSTOMER','keyword':'同案合成买方'})
        assert [int(c['id']) for c in call('GET',query,receiver)]==[data['buyer']]
        assert not call('GET',query,previous) and not call('GET',query,outsider)
        print('CUSTOMER_ROLE11_NATIVE_CURRENT_HANDLER_SEARCH_EXACT_OLD_AND_FOREIGN_DENIED_OK',phase,flush=True)
    if sales22:sales_probe['handoff_reads'](call,data['candidate_origin'],receiver,previous,outsider)
    for path in ((app,submit+'/current') if customer_probe else (buyer,inquiries,app,submit+'/current')):
        call('GET',path,previous,expect=403);call('GET',path,outsider,expect=403)
    call('GET',pic,previous,expect=previous_private_status);call('GET',pic,outsider,expect=404)
    actual=call('GET',pic,receiver)
    assert actual['visibility']=='PRIVATE' and actual['publishable'] is False and actual['image']==data['image']
    status,png_body=raw('GET',exact,receiver)
    assert status==200 and hashlib.sha256(png_body).hexdigest()==data['image']['contentHash']
    if not customer_probe:
        assert call('GET',buyer,receiver)
        assert any(int(i['id'])==data['inquiry'] and i['status']=='OPEN' for i in call('GET',inquiries,receiver))
    booking=call('GET',app,receiver)
    assert booking['status']=='SCHEDULED' and booking['plannedAt']==data['planned']
    old_transfer=call('GET',submit+'/current',receiver)
    assert old_transfer['submissionId']==data['return_first'] and old_transfer['contentDigest']==data['return_digest'] and old_transfer['status']=='RETURNED'
    if not act_now:return
    req={'requestId':'hr-combined-receiver-cancel','reason':'指定接手方办理本预约'}
    call('POST',app+'/cancel',previous,req,expect=403)
    canceled=call('POST',app+'/cancel',receiver,req)
    assert canceled['originalStatus']=='CANCELLED' and call('POST',app+'/cancel',receiver,req)==canceled
    c={**data['correction'],'reportedTransferredAt':datetime.now(timezone.utc).isoformat(timespec='milliseconds')}
    path=submit+'/correct-returned'
    call('POST',path,previous,c,expect=403)
    invalid={**c,'expectedReturnId':str(uuid.uuid4())}
    call('POST',path,receiver,invalid,expect=409)
    added=call('POST',path,receiver,c)
    assert added['submissionId']!=data['return_first'] and int(added['evidenceRevision'])==2
    assert call('POST',path,receiver,c)==added
    visible=call('GET',data['return_reg']+'/transfer-review/current',login('pilot-transfer-review'))
    assert visible['submissionId']==added['submissionId'] and visible['status']=='SUBMITTED'

def seed_completed_trade(old,buyer):
    name='合成原成交卖方'
    owner=call('POST','/customers',old,{'profileType':'OWNER','name':name,'mobile':'00000000078'})
    attestation=call('POST',f"/customers/{owner['id']}/identity-attestation",old,{'documentName':name,
        'documentNumber':synthetic_document(99),'originalChecked':True})
    assert attestation['status']=='DOCUMENT_CHECK_RECORDED' and attestation['attestationId']
    lid,v=available(owner['id'],old,'hr-completed-original-business')
    root=f'/listings/{lid}/signing/drafts'
    d=call('POST',root,old,{'buyerProfileId':buyer,'expectedVersion':v,'requestId':'hr-completed-original-draft'})
    signer=login('pilot-sign-review');reviewer=login('pilot-transfer-review')
    reg=call('POST',root+'/'+d['draftId']+'/submit',old,{'requestId':'hr-completed-original-submit','signedConfirmed':True,
        'signedAt':(datetime.now(timezone.utc)-timedelta(seconds=45)).isoformat(timespec='milliseconds'),
        'declaredPriceYuan':100,'evidenceNote':'隔离确切业务原件'})
    regpath=f"/listings/{lid}/signing/registrations/{reg['signingId']}"
    observed=call('GET',regpath,signer)
    approved=call('POST',regpath+'/approve',signer,{'requestId':'hr-completed-original-approval','holdId':reg['holdId'],
        'expectedRegistrationRevision':observed['registrationRevision'],'expectedFactsRevision':observed['factsRevision'],
        'versionDigest':observed['versionDigest'],'reason':'真实独立签约批准'})
    call('POST',regpath+'/transfer-submissions',old,{'requestId':'hr-completed-original-transfer','approvalId':approved['approvalId'],
        'holdId':approved['holdId'],'expectedRegistrationRevision':approved['registrationRevision'],'expectedEvidenceRevision':0,
        'reportedTransferredAt':datetime.now(timezone.utc).isoformat(timespec='milliseconds'),'evidenceNote':'实际成交首笔提交'})
    q=call('GET',regpath+'/transfer-review/current',reviewer)
    completion=call('POST',regpath+'/transfer-review/confirm',reviewer,{**{k:q[k] for k in
        ('approvalId','holdId','registrationRevision','submissionId','evidenceRevision','contentDigest')},
        'requestId':'hr-completed-original-confirm','reason':'确切完成事实测试'})
    assert completion['originalStatus']=='TRANSFER_COMPLETED'
    v=int(call('GET',f'/listings/{lid}',old)['version'])
    millis=int(datetime.fromisoformat(completion['transferredAt'].replace('Z','+00:00')).timestamp()*1000+0.5)
    basis='transfer-completion:'+hashlib.sha256(('\n'.join(('listing-marketing-trade-candidate:v1','legacy-local',str(lid),
        'listing-v'+str(v),'COMPLETED_CASE',completion['completionId'],str(millis)))).encode()).hexdigest()
    candidate={'listingRef':{'sourceSystem':'legacy-local','sourceId':str(lid)},
               'marketingUse':'COMPLETED_CASE','expectedListingVersion':'listing-v'+str(v),'expectedBasisRef':basis}
    draft=call('POST','/marketing/drafts/v2/trade',old,{'requestId':'hr-completed-trade-private-original','expectedRevision':0,'candidate':candidate})
    assert draft['status']=='DRAFT' and draft['revision']==1 and not draft['publishable']
    return {'id':draft['draftId'],'candidate':candidate,'completion_id':completion['completionId'],
            **({'completion_path':regpath+'/transfer-review/completion','completion':completion}
               if (w/'hr-completed-trade-void').is_file() else {})}

def large_fixture_png(red=0x45):
    import struct,zlib
    def chunk(kind,value):
        data=kind+value
        return struct.pack('>I',len(value))+data+struct.pack('>I',zlib.crc32(data))
    rows=(b'\x00'+bytes((red,0x13,0x91))*512)*256
    return b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',512,256,8,2,0,0,0))+chunk(b'IDAT',zlib.compress(rows))+chunk(b'IEND',b'')

def settle_original_review(path,old,origin,approved,asset=None):
    # 真 SAVE 已落账且只丢回包；由原人按原键恢复后，用既有独立站内命令取得待审/批准。
    saved=call('POST',path,old,{'sessionId':origin['sessionId'],'requestId':origin['requestId'],'type':'RECOVER'})
    assert saved['status']=='SAVED' and saved['draft']['ref']['revision']==1
    suffix='approved' if approved else 'pending'
    if asset:
        queue='/agent/studio/v1/marketing-draft-approvals'
        def no_wait():return not any(x['runId']==run for x in call('GET',queue,old)['items'])
        assert no_wait() and saved['draft']['assetRefs']==[]
        call('POST','/marketing/draft-images/selections',old,{'draft':saved['draft']['ref'],
              'image':{'imageUuid':asset['assetId'],'version':asset['version'],'contentHash':asset['contentHash']}})
        assert no_wait() # 选材不等于送审
    submission={'sessionId':origin['sessionId'],'requestId':'hr-original-submit-'+suffix,
                'type':'SUBMIT_WITH_IMAGES' if asset else 'SUBMIT',
                'draft':saved['draft']['ref'],'selectedAssets':[asset] if asset else []}
    waiting=call('POST',path,old,submission)
    assert waiting['status']=='WAITING_HUMAN'
    uri='/agent/studio/v1/marketing-draft-approvals/'+waiting['approvalId']
    view=call('GET',uri,old)
    image_review=None
    if asset:
        assert call('POST',path,old,submission)==waiting
        assert [x['approvalId'] for x in call('GET',queue,old)['items'] if x['runId']==run]==[waiting['approvalId']]
        cold_ref=waiting['draft']['ref']; original=saved['draft']
        assert cold_ref['contentId']==original['ref']['contentId'] and cold_ref['revision']==2
        assert cold_ref['contentHash']!=original['ref']['contentHash']
        assert waiting['draft']['listingSnapshot']==original['listingSnapshot'] and waiting['draft']['body']==origin['body']
        assert view['view']['draft']['ref']==cold_ref and view['view']['draft']['assetRefs']==[asset]
        preview=(f"/marketing/draft-images/drafts/{cold_ref['contentId']}/reviews/"
                 f"{cold_ref['revision']}/{cold_ref['contentHash']}/images/{asset['assetId']}")
        status,rendered=raw('GET',preview,old)
        assert status==200 and rendered.startswith(b'\x89PNG\r\n\x1a\n')
        rendered_hash=hashlib.sha256(rendered).hexdigest()
        assert rendered_hash!=asset['contentHash']
        assert raw('GET',preview,login(recipient_login))[0] in (403,404)
        image_review={'revision':cold_ref,'asset':asset,'preview':preview,'previewHash':rendered_hash,
                      'listingRef':origin['listingRef'],'approval':waiting['approvalId']}
        print('STUDIO_V2_FIRST_IMAGE_NATIVE_SELECTION_EXPLICIT_REVIEW_AND_EXACT_FROZEN_PNG_OK',flush=True)
    decision={'sessionId':origin['sessionId'],'requestId':'hr-original-decide-'+suffix,'type':'DECIDE',
              'approvalId':waiting['approvalId'],'subject':view['subject'],'decision':'APPROVE','answers':{}}
    if approved:
        result=call('POST',path,old,decision)
        assert result['status']=='APPROVED' and result['draft']==waiting['draft']
    witness={'decision':decision,'expires':view['expiresAt'],'ref':saved['draft']['ref'],'imageReview':image_review}
    if publication_v2:witness['saveReceipt']=saved
    return witness

def site_approve(path,session,draft,actor,label):
    pending=call('POST',path,actor,{'sessionId':session,'requestId':label+'-submit','type':'SUBMIT',
                                    'draft':draft,'selectedAssets':[]})
    assert pending['status']=='WAITING_HUMAN'
    before=call('GET','/agent/studio/v1/marketing-draft-approvals/'+pending['approvalId'],actor)
    done=call('POST',path,actor,{'sessionId':session,'requestId':label+'-approve','type':'DECIDE',
      'approvalId':pending['approvalId'],'subject':before['subject'],'decision':'APPROVE','answers':{}})
    assert done['status']=='APPROVED' and done['draft']['ref']==pending['draft']['ref']
    return done['draft']['ref']

def site_apply(path,session,draft,actor,label,target):
    result=call('POST',path,actor,{'sessionId':session,'requestId':label+'-application','type':'APPLY_PUBLICATION',
                                   'draft':draft,'channel':'XIAOHONGSHU','targetRef':target})
    assert result['publicationApplication']['state']=='ACCEPTED'
    return result['publicationApplication']['accepted']['applicationId']

def site_show(app,caller,owner,expected):
    base='/marketing/publication/v2/applications/'+app
    read=base+'/site-display'
    call('PUT',base+'/site-display-confirmations/'+str(uuid.uuid4()),owner,{'confirm':True},expect=403)
    assert call('GET',read,owner)['status']=='NOT_DISPLAYED'
    assert call('GET',read,caller)['canConfirm'] is True and call('GET',read,owner)['canConfirm'] is False
    command=base+'/site-display-confirmations/'+str(uuid.uuid4())
    written=call('PUT',command,caller,{'confirm':True})
    observed=call('GET',read,owner)
    assert observed==written and observed['status']=='VISIBLE' and observed['body']==expected and observed['images']==[]
    assert call('PUT',command,caller,{'confirm':True})==observed
    call('PUT',base+'/site-display-confirmations/'+str(uuid.uuid4()),caller,{'confirm':True},expect=409)
    return {'app':app,'show':command,'read':read,'displayId':observed['displayId']}

def site_author():
    # 与原店交接互不授予权限：可证明另一作者独立原文，所授只是原 6.2/6.3 的确切作品许可。
    writer=login('pilot-hr-outsider')
    holder=call('POST','/customers',writer,{'profileType':'OWNER','name':'站内正本作者合成档案','mobile':'00000000096'})
    proof=call('POST',f"/customers/{holder['id']}/identity-attestation",writer,
        {'documentName':'站内正本作者合成档案','documentNumber':synthetic_document(166),'originalChecked':True})
    assert proof['status']=='DOCUMENT_CHECK_RECORDED' and proof['attestationId']
    lid,_=available(holder['id'],writer,'hr-v2-site-real-author-home')
    path='/agent/supervisor/marketing-draft-runs/hr-v2-station-other-author/commands'
    session='hr-v2-station-other-author-session'
    body='隔离原作者真实站内受控正文 65'
    started=call('POST',path,writer,{'sessionId':session,'requestId':'hr-v2-site-real-author-save','type':'SAVE',
        'listingRef':{'sourceSystem':'legacy-local','sourceId':str(lid)},'title':'站内真实授权原稿','body':body,
        'bodyAuthority':{'kind':'OWN_WRITTEN'}})
    assert started['status']=='SAVED'
    draft=site_approve(path,session,started['draft']['ref'],writer,'hr-v2-site-real-author')
    work=call('GET',f"/marketing/draft-images/drafts/{draft['contentId']}/application-bodies/{draft['revision']}/{draft['contentHash']}",writer)
    operator=login('pilot-site-display-operator')
    target=(w/'hr-site-display-target').read_text().strip()
    target_path='/marketing/publication/channels/892/v2-application-targets/'+target+'/confirmation'
    call('PUT',target_path,writer,{'confirm':True},expect=403)
    call('PUT',target_path,operator,{'confirm':True})
    grants='/marketing/draft-images/drafts/application-body-grants/'+work['bodyWorkUuid']
    granted=call('PUT',grants+'/requests/'+str(uuid.uuid4()),writer,{'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':None})
    own=site_apply(path,session,draft,writer,'hr-v2-station-unaffected',target)
    unaffected=site_show(own,operator,writer,body)
    return {'body':body,'grant':granted['grantId'],'grants':grants,'target':target,'work':work['bodyWorkUuid'],'unaffected':unaffected}

def site_positive(data,receiver,old,outsider,versions,phase):
    wdata=data['site_display']
    origin=wdata['affected']
    active=call('GET',origin['read'],old)
    assert active['status']=='WITHDRAWN' and active['displayId']==origin['displayId'] and active['body'] is None and not active['images']
    call('GET',origin['read'],receiver,expect=403)
    assert call('GET',wdata['unaffected']['read'],outsider)['body']==wdata['body']
    path=versions+str(data['version'])+'/participant-list?handoff=hr&view=work'
    work=call('GET',path,receiver)
    call('GET',path,outsider,expect=403)
    rows=[i for i in work['items'] if i['family']=='MARKETING_RIGHTS_DISPOSITION']
    links=[i for i in work['stationResources'] if i['kind']=='MARKETING_SITE_LOSS']
    assert len(links)==len(rows)==1 and links[0]['itemRef']==rows[0]['itemRef']
    evidence=links[0]['input']
    assert evidence['originalCutoffEpochMs']==evidence['lossEpochMs'] and evidence['currentHandlerIsCaller'] is True
    if phase=='resume':
        assert evidence['state']=='PENDING'
        assert type(evidence['originalCutoffEpochMs']) is int and evidence['originalCutoffEpochMs']>0
        (w/'site-loss.authenticated-cutoff-ms').write_text(str(evidence['originalCutoffEpochMs'])+'\n',encoding='ascii')
        renewed=call('PUT',wdata['grants']+'/requests/'+str(uuid.uuid4()),outsider,
                      {'granteeUserId':'103','channel':'XIAOHONGSHU','expiresAt':None})
        assert renewed['grantId']!=wdata['grant']
        assert call('PUT',origin['show'],login('pilot-site-display-operator'),{'confirm':True})==active
        assert call('GET',origin['read'],old)==active
        print('HR_V2_SITE_REAL_NONEMPTY_SAME_CASE_PENDING_AND_REGRANT_NO_RESTORE_OK',flush=True)
    if phase=='cold':
        cutoff=int((w/'site-loss.authenticated-cutoff-ms').read_text(encoding='ascii'))
        assert evidence['state']=='WITHDRAWN' and evidence['originalCutoffEpochMs']==cutoff
        print('HR_V2_SITE_COLD_EXACT_AFFECTED_UNRELATED_AND_ORIGINAL_CUTOFF_OK',flush=True)

if phase in ('trade-void-warm','trade-void-cold'):
    import runpy
    from pathlib import Path
    runpy.run_path(str(Path(__file__).with_name('packaged-completed-trade-void-probe.py')),init_globals={
        'phase':phase,'w':w,'call':call,'raw':raw,'login':login,'mq_probe':mq_probe,
        'seed_completed_trade':seed_completed_trade,'synthetic_document':synthetic_document})
elif publication_v2 and phase.startswith('v2-send-'):
    v2_hr['dispatch'](w,port,login,phase.removeprefix('v2-send-'))
elif phase=='seed':
    seed=login('pilot-admin')
    def initial_authorized_read(path,token):
        # 本轮真实已授身份的入站只读预检；只允许原503依赖未就绪短暂重读，非业务写、更不得忽略403。
        deadline=time.monotonic()+16;attempts=0
        while True:
            attempts+=1;remaining=deadline-time.monotonic()
            assert remaining>0,'原只读签名传输就绪窗口结束'
            code,reply=raw('GET',path,token,timeout=remaining)
            if code==200:
                result=json.loads(reply)
                if isinstance(result,dict) and 'success' in result:
                    assert result['success'] is True
                    result=result['data']
                print('HR_ROLE111_NATIVE_CURRENT_AUTHORIZED_READ_READY attempts='+str(attempts),flush=True)
                return result
            if code!=503 or attempts>=2 or deadline-time.monotonic()<1:
                raise AssertionError(('当前实际只读入站未就绪',code,attempts))
            time.sleep(.25)
    if capacity111:
        orgs=initial_authorized_read('/auth/authorization/organizations',seed)
        assert isinstance(orgs,list)
        for org in (881,882):
            present=[x for x in orgs if int(x['id'])==org]
            assert len(present)==1 and present[0]['type']=='STORE' and present[0]['status']=='ACTIVE'
    people=((103,881),(105,881),(214,882))+(((215,881),(216,881)) if station else (((216,881),) if shared else ()))
    if (w/'hr-full-successor-reuse').is_file():
        people+=((236,881),)
    for person,shop in people:
        call('POST',f'/auth/authorization/organizations/{shop}/members',seed,{'userId':person,'primary':True})
    # 任职按微秒生效，网关签名以整秒记时；首次挂牌的签名要晚于已响应的合成任职。
    time.sleep(1.05)
    old=login(old_login)
    if coexist111 and coverage111:enable_coexist111(seed,old,103)
    if capacity111:
        from urllib.parse import urlencode
        assert initial_authorized_read('/customers?'+urlencode({'profileType':'OWNER','keyword':'原店合成房主'}),old)==[]
        assert initial_authorized_read('/listings?'+urlencode({'keyword':'原店合成在售挂牌'}),old)==[]
    owner=call('POST','/customers',old,{'profileType':'OWNER','name':'原店合成房主','mobile':'00000000045'})
    # 真实原经纪人核实本人业主原件；新正式房源不再允许未核实资料预占物理键。
    proof=call('POST',f"/customers/{owner['id']}/identity-attestation",old,{'documentName':'原店合成房主',
        'documentNumber':synthetic_document(170),'originalChecked':True})
    assert proof['status']=='DOCUMENT_CHECK_RECORDED' and proof['attestationId']
    if capacity111:
        current=call('GET',f"/customers/{owner['id']}/identity-attestation",old)
        assert current['status']=='DOCUMENT_CHECK_RECORDED' and current['profileRole']=='OWNER' and current['attestationId']==proof['attestationId']
        print('HR_ROLE111_NATIVE_CURRENT_VERIFIED_OWNER_ORIGINAL_PROOF_READ_OK',flush=True)
    house=call('POST','/listings',old,{'ownerCustomerId':int(owner['id']),'requestId':'hr-linked-real-home',
        'title':'原店合成在售挂牌','address':'合成样本地址','communityName':'合成样本小区','districtCode':'440106','layout':'2室','area':85,'totalPrice':100, 'projectName':'packaged-formal-hr-linked-save合成项目','projectAddress':'packaged-formal-hr-linked-save合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('hr-linked-real-home')})
    if (w/'customer-role17-hr-native').is_file():
        assert house['physicalIdentityStatus']=='FORMAL' and house['sellerAttributionStatus']=='CONFIRMED'
    lid=int(house['id']); review_route=f'/listings/{lid}/listing-applications'
    first=call('POST',review_route,old,{'requestId':'hr-linked-real-first','expectedVersion':int(house['version'])})
    done=call('POST',review_route+'/'+first['applicationId']+'/review',login('pilot-review'),{'requestId':'hr-linked-real-first-approved',
        'expectedSubmittedVersion':int(house['version']),'decision':'APPROVE'})
    assert done['listingStatus']=='ON_SALE'
    site_data=site_author() if site_display else None
    run_data={'sessionId':'hr-linked-separate-session','requestId':request,'type':'SAVE',
        'listingRef':{'sourceSystem':'legacy-local','sourceId':str(lid)},'title':'一次合成站内 SAVE','body':'只丢该次成功响应，保留真实原稿。'}
    if publication_v2:run_data['bodyAuthority']={'kind':'OWN_WRITTEN'}
    result=call('POST',command_route,old,run_data)
    assert result['status']=='RECOVERY_REQUIRED' and result['failure']['code']=='DRAFT_TRANSPORT_UNKNOWN'
    assert call('GET',command_route.removesuffix('/commands'),old)['recoveryRequestId']==request
    call('GET',command_route.removesuffix('/commands'),login(recipient_login),expect=404)
    if publication_v2:
        plain=settle_original_review(command_route,old,run_data,True)
        v2_hr['seed'](w,port,call,login,old,command_route,run_data['sessionId'],plain['ref'])
    orig_wait=settle_original_review(command_route,old,run_data,False) if original_store_review and not first_image_review else None
    orig_approved=None
    second_listing=lid
    if multi_listings:
        second_owner=call('POST','/customers',old,{'profileType':'OWNER','name':'第二在售挂牌合成房主','mobile':'00000000065'})
        proof=call('POST',f"/customers/{second_owner['id']}/identity-attestation",old,
            {'documentName':'第二在售挂牌合成房主','documentNumber':synthetic_document(167),'originalChecked':True})
        assert proof['status']=='DOCUMENT_CHECK_RECORDED' and proof['attestationId']
        second_listing,_=available(second_owner['id'],old,'hr-two-active-original-homes')
        assert second_listing!=lid
    if multi:
        path='/agent/supervisor/marketing-draft-runs/hr-linked-store-draft-second'
        other={**run_data,'requestId':'hr-linked-save-two','sessionId':'hr-linked-separate-session-second',
               'listingRef':{'sourceSystem':'legacy-local','sourceId':str(second_listing)},
               'title':'第二份合成 SAVE','body':'第二份原稿也只丢成功回包。'}
        if site_display:
            other.update(body=site_data['body'],bodyAuthority={'kind':'LICENSED','bodyWorkUuid':site_data['work'],
                          'bodyVersion':1,'grantId':site_data['grant']})
        second=call('POST',path+'/commands',old,other)
        assert second['status']=='RECOVERY_REQUIRED' and second['failure']['code']=='DRAFT_TRANSPORT_UNKNOWN'
        assert call('GET',path,old)['recoveryRequestId']=='hr-linked-save-two'
        call('GET',path,login(recipient_login),expect=404)
        if original_store_review:orig_approved=settle_original_review(path+'/commands',old,other,True)
    side=seed_combined(old,login(recipient_login)) if combined else {}
    if publication_v2:side['v2OriginalSaveReceipt']=plain['saveReceipt']
    if sales22:side['candidate_origin']=sales_probe['handoff_seed'](call,synthetic_document,login,available,old,side,project_qualified=coexist111 and project_hr)
    if multi:side['multi_listing']=seed_multi_listing(old,side['buyer'])
    if completed_trade:side['completed_trade']=seed_completed_trade(old,side['buyer'])
    if internal_case_mq:side['internal_case_mq']=mq_probe['seed'](w,call,raw,login,old,side['completed_trade'])
    if station:seed_station_rights(old,login(recipient_login),side)
    if shared:side.update(shared_probe['seed_shared_root'](w,call,old,login('pilot-hr-grantee'),lid,large_fixture_png if first_image_review else png))
    if first_image_review:
        chosen={'assetId':side['root'],'version':2,'contentHash':side['root_v2']}
        orig_wait=settle_original_review(command_route,old,run_data,False,chosen)
    if multi:
        upstream=login('pilot-hr-grantee')
        upstream_owner=call('POST','/customers',upstream,{'profileType':'OWNER','name':'另一合成原作者挂牌资料','mobile':'00000000064'})
        proof=call('POST',f"/customers/{upstream_owner['id']}/identity-attestation",upstream,
            {'documentName':'原作者挂牌资料','documentNumber':synthetic_document(168),'originalChecked':True})
        assert proof['status']=='DOCUMENT_CHECK_RECORDED' and proof['attestationId']
        own_listing,_=available(upstream_owner['id'],upstream,'hr-multi-unpublished-upstream')
        side.update(shared_probe['seed_multimember'](w,call,old,lid,png,upstream,own_listing))
    if site_display:
        operator=login('pilot-site-display-operator')
        app=site_apply(path+'/commands',other['sessionId'],orig_approved['ref'],old,'hr-v2-site-affected',site_data['target'])
        site_data['affected']=site_show(app,operator,old,site_data['body'])
        call('PUT',site_data['grants']+'/'+site_data['grant']+'/revocation',login('pilot-hr-outsider'))
        lost=call('GET',site_data['affected']['read'],old)
        assert lost['status']=='WITHDRAWN' and lost['body'] is None and lost['images']==[]
        untouched=call('GET',site_data['unaffected']['read'],login('pilot-hr-outsider'))
        assert untouched['status']=='VISIBLE' and untouched['body']==site_data['body']
        side['site_display']=site_data
        print('HR_V2_SITE_REAL_RENDER_WITHOUT_MQ_AND_IMMEDIATE_EXACT_REVOCATION_OK',flush=True)
    if capacity111:seed_capacity111(side,old,lid)
    if multi_listings:side['second_listing']=second_listing
    if original_store_review:
        assert orig_wait and orig_approved and orig_wait['ref']!=orig_approved['ref']
        side.update(original_wait=orig_wait,original_approved=orig_approved)
    (w/'hr-full-data').write_text(json.dumps({'listing':lid,'application':first['applicationId'],'profile':str(owner['id']),**side}))
    print('HR_LINKED_ORIGINAL_AUTH_GATEWAY_SAVE_LISTING_AND_RECOVERY_REQUIRED_OK',flush=True)
else:
    assert phase in ('prepare-negative','resume','cold','combined-actions','committed-negative','revoke-while-committed',
                     'activation-rollback','revoke-before-commit','precommit-cold','store-continuation','trade-continuation',
                     'generated-warm-material','generated-warm-save','generated-cold-replay',
                     'successor-seed','successor-warm','successor-observe-approved','successor-cold','sales22-confirm','sales22-finish','role111-frozen','paged-start')
    old=login(old_login);receiver=login(recipient_login);reviewer=login('pilot-hr-custodian');outsider=login('pilot-hr-outsider')
    case=str(uuid.UUID((w/'hr-full-one-case-ref').read_text()))
    data=json.loads((w/'hr-full-data').read_text());versions=f'/marketing/handoff/cases/{case}/versions/'
    def act(op,token,key,status=200,manifest=None):
        return call('POST',versions+str(data['version'])+'/'+op,token,expect=status,
            raw_body=(str(key)+'\n'+(manifest or data['manifest'])+'\n').encode('ascii'),mime='text/plain')
    def read(version,token,status=200):
        path=versions+str(version)+'/participant-list?handoff=hr'
        if not capacity111 or status!=200:return call('GET',path,token,expect=status)
        # 已知同案本人正向只读：仅真实503依赖失败在原有HTTP观察窗口再次读取；403不重查，不重发任何写。
        deadline=time.monotonic()+16;attempts=0
        while True:
            attempts+=1;remaining=deadline-time.monotonic()
            assert remaining>0,'已知原版本的只读窗口结束'
            code,reply=raw('GET',path,token,timeout=remaining)
            if code==200:
                parsed=json.loads(reply)
                assert parsed['success'] is True
                if attempts>1:print('HR_ROLE111_NATIVE_KNOWN_EXACT_READ_REAL_503_RECOVERED attempts='+str(attempts),flush=True)
                return parsed['data']
            if code!=503 or attempts>=2 or deadline-time.monotonic()<1:
                raise AssertionError(('原已知版本的真实读取未通过',code,attempts))
            print('HR_ROLE111_NATIVE_KNOWN_EXACT_READ_REAL_503_READ_ONLY_RECOVERY',flush=True)
            time.sleep(.25)
    if phase=='role111-frozen':
        assert coverage111 and combined and not shared and (not successor_reuse or paged111)
        def frozen(after=0):
            start=time.monotonic();deadline=start+125;states=Counter()
            while True:
                code,reply=raw('GET',versions+'0/participant-list?handoff=hr',receiver)
                states[f"HTTP_{code}"]+=1
                if code==200:
                    view=json.loads(reply)['data']
                    assert view['caseRef']==case and len(view['coveredFamilies'])==19
                    if view['archiveVersion']>after:
                        assert view['state']=='FROZEN' and view['confirmable'] is True
                        peer=read(view['archiveVersion'],reviewer)
                        assert peer['archiveVersion']==view['archiveVersion'] and peer['listDigest']==view['listDigest'] and peer['items']==view['items']
                        print(f'HR_ROLE111_NATIVE_FROZEN_REAL_HTTP_OBSERVATION states={dict(sorted(states.items()))}',flush=True)
                        return view
                else:assert code in (403,409,503),code
                if time.monotonic()>=deadline:
                    # 仅固定 HTTP 分类和耗时，不输出原清单、身份或签名。
                    raise AssertionError(f'完整同案清单未更新 elapsed_ms={int((time.monotonic()-start)*1000)} states={dict(sorted(states.items()))}')
                time.sleep(.8)
        before=frozen()
        assert len([x for x in before['items'] if x['family']=='MARKETING_MATERIALS'])==1+64*int(capacity111)
        if capacity111:
            counts=Counter(x['family'] for x in before['items'])
            qualified=int(bool(sales22 and data['candidate_origin'].get('projectQualified'))) if paged111 else 0
            # 与既有独立项目交接及候补的真实原业务来源相同：后续新增的一次原咨询/档案不推导新首位。
            assert counts['CUSTOMER_PROFILES']==263+int(paged111)*(2*int(sales22)+int(project_hr))
            assert counts['CUSTOMER_SCOPE_CONTINUITY']==66+2*qualified
            assert counts['CUSTOMER_OPEN_INQUIRIES']==66+int(paged111 and project_hr)+2*qualified and len(before['items'])>256
            late_profile=call('POST','/customers',old,{'profileType':'CUSTOMER','name':'冻结后新增真实后页合成档案','mobile':'00000000309'})
            assert int(late_profile['id']) not in data['capacityProfiles']
            data['capacityProfiles'].append(int(late_profile['id']))
        # 原作者合法新增一张未用私图；旧冻结版本不能签收。
        late=call('POST',library+'?requestId=hr-111-unreferenced-after-freeze',old,raw_body=png(0x6d),mime='image/png')
        assert late['visibility']=='PRIVATE' and late['publishable'] is False and late['image']['version']==1 and late['image']!=data['image']
        data['latePrivate']=late['image']; data['version']=before['archiveVersion']; data['manifest']=before['listDigest']
        act('accept',receiver,uuid.uuid4(),409)
        after=frozen(before['archiveVersion'])
        assert after['archiveVersion']==before['archiveVersion']+1 and after['listDigest']!=before['listDigest']
        before_items={(x['family'],x['itemRef'],x['versionDigest']) for x in before['items']}
        after_items={(x['family'],x['itemRef'],x['versionDigest']) for x in after['items']}
        assert before_items<after_items
        additions=Counter(x[0] for x in after_items-before_items)
        assert additions==({'MARKETING_MATERIALS':1,'CUSTOMER_PROFILES':1} if capacity111 else {'MARKETING_MATERIALS':1})
        assert late['image']['imageUuid'] not in json.dumps(after) and late['image']['contentHash'] not in json.dumps(after)
        data['staleVersion']=before['archiveVersion']; data['version']=after['archiveVersion']; data['manifest']=after['listDigest']
        # 本轮合成接手人仅缺一项真实办理权限，使用现行角色配置入口，其他授权保持；不改共享角色。
        admin=login('pilot-admin'); roles='/auth/authorization/roles'; grants='/auth/authorization/users/105/roles'
        stored=call('GET',grants,admin)
        assert [r['roleId'] for r in stored]==[13]
        exact=next(r for r in call('GET',roles,admin) if r['id']==13)
        active_catalog={r['code'] for r in call('GET','/auth/authorization/catalog',admin) if r['active']}
        permissions=set(exact['permissionCodes']) & active_catalog; removed='marketing.draft.write.own'
        assert removed in permissions and len(permissions)>1
        # 配置入口只接现行有效目录码；历史不生效项留在原角色，不复制、不修改。
        definition={'code':'HR111_ONE_PERMISSION_MISSING','name':'隔离接手人单项权限不足','description':'仅本次同案真实验收','active':True,'assignable':True,'roleType':'JOB','permissionCodes':sorted(permissions-{removed})}
        restricted=call('POST',roles,admin,definition)['targetId']
        actual=next(r for r in call('GET',roles,admin) if r['id']==restricted)
        assert set(actual['permissionCodes'])==permissions-{removed}
        before_revision=call('GET','/auth/me',receiver)['permissionRevision']
        replacement=[{'roleId':restricted,'validFrom':None,'validUntil':None}]
        changed=call('PUT',grants,admin,{'grants':replacement})
        assert changed['targetId']==105 and [r['roleId'] for r in call('GET',grants,admin)]==[restricted]
        current_auth=call('GET','/auth/me',receiver)
        assert current_auth['permissionRevision']>before_revision
        read(after['archiveVersion'],receiver,403)
        act('accept',receiver,uuid.uuid4(),403)
        act('approve',reviewer,uuid.uuid4(),409)
        call('PUT',grants,admin,{'grants':stored})
        assert call('GET',grants,admin)==stored and call('GET','/auth/me',receiver)['permissionRevision']>current_auth['permissionRevision']
        call('DELETE',roles+'/'+str(restricted),admin)
        assert read(after['archiveVersion'],receiver)==after
        read(after['archiveVersion'],admin,403)
        if coexist111:
            enable_coexist111(admin,receiver,105)
            review_identity=int(call('GET','/auth/me',reviewer)['userId'])
            assert review_identity not in (101,103,105)
            enable_coexist111(admin,reviewer,review_identity)
            # 同一实际接手人/独审账号仍须读取同版，管理员专属标记不能替工作权限。
            assert read(after['archiveVersion'],receiver)==after
            peer=read(after['archiveVersion'],reviewer)
            assert not peer['confirmable'] and all(peer[k]==after[k] for k in ('caseRef','archiveVersion','listDigest','coveredFamilies','items'))
            read(after['archiveVersion'],admin,403)
            print('CUSTOMER_ROLE111_NATIVE_REAL_QUALIFIED_COEXISTING_SOURCE_RECEIVER_REVIEWER_AND_UNGRANTED_ADMIN_OK',flush=True)
        combined_checks(data,old,receiver,outsider,False)
        (w/'hr-full-data').write_text(json.dumps(data))
        print('CUSTOMER_ROLE111_NATIVE_REAL_STALE_COMPLETE_LIST_REFUSED_NEW_IDLE_IMAGE_AND_PARTIAL_ROLE_DENIED_OK',flush=True)
    elif phase=='paged-start':
        assert paged111 and coverage111 and capacity111
        view=read(data['version'],receiver)
        assert view['caseRef']==case and view['listDigest']==data['manifest'] and view['state']=='FROZEN'
        assert len(view['coveredFamilies'])==19 and len(view['items'])>256
        actual=read(data['version'],reviewer)
        assert actual['items']==view['items'] and actual['listDigest']==view['listDigest'] and not actual['confirmable']
        data['pagedManifestItems']=view['items']
        data['accept']=str(uuid.uuid4());data['approve']=str(uuid.uuid4())
        (w/'hr-full-data').write_text(json.dumps(data))
        act('approve',reviewer,uuid.uuid4(),409)
        act('accept',old,uuid.uuid4(),403)
        act('accept',receiver,uuid.uuid4(),409,manifest='0'*64)
        assert act('accept',receiver,data['accept'])['state']=='ACCEPTED'
        act('approve',outsider,uuid.uuid4(),403)
        combined_checks(data,old,receiver,outsider,False)
        station_checks(data,old,receiver,outsider,False)
        try:result=act('approve',reviewer,data['approve'])
        except TimeoutError:
            print('HR_PAGED_NATIVE_ORIGINAL_SINGLE_APPROVAL_HTTP_UNKNOWN_READBACK_ONLY',flush=True)
            raise SystemExit(78) from None
        assert result['caseRef']==case and result['version']==data['version'] and result['state'] in ('ACCEPTED','APPROVED')
        print('HR_PAGED_NATIVE_ONE_REAL_APPROVAL_REQUEST_NOT_EFFECTIVE_OK',flush=True)
    elif phase=='sales22-confirm':
        assert sales22
        sales_probe['confirm_after_cold'](call,data['candidate_origin'],receiver,login('pilot-hr-repeat-successor'),outsider,w)
    elif phase=='sales22-finish':
        assert sales22
        sales_probe['finish_after_cold'](call,raw,login,data,data['candidate_origin'],receiver,login('pilot-hr-repeat-successor'),
                outsider,available,synthetic_document,w)
    elif phase.startswith('successor-'):
        from pathlib import Path
        after=Path(w/'hr-successor-data')
        current=login('pilot-hr-repeat-successor')
        if phase=='successor-seed':
            # 已办结清单只用原店当时现经办 B 的既有站内 GET；独审不借权限读取办结清单。
            prior=read(data['version'],receiver)
            assert prior['state']=='COMPLETE' and prior['listDigest']==data['manifest']
            combined_checks(data,old,receiver,outsider,True)
            # B 本人使用原店现经办档案产生新问询；必须进入下一真案，不补造冻结历史。
            house=int(data['vhome'])
            added=call('POST',f"/customers/{data['buyer']}/inquiries",receiver,{'listingId':house,
                'requestId':'hr-successor-native-new-inquiry','inquiryChannel':'OTHER','inquiryContent':'合成接手任期新增问询'})
            assert added['validationState']=='CONFIRMED' and added['status']=='OPEN'
            if project_hr:
                own_project=project_fixture(receiver,house,'接手人B自有合成买方',302,'role110-hr-b-own')
                unrelated=project_fixture(current,house,'其他C自有合成买方',303,'role110-hr-c-own')
                assert own_project['initial']['firstActor']=='105' and unrelated['initial']['firstActor']=='236'
                prior_project=json.loads((w/'role110-hr-independent.json').read_text())
                assert call('GET','/customers/buyer-project-relations/'+str(prior_project['relation']),receiver)['relationVersion']=='2'
                (w/'role110-hr-other.json').write_text(json.dumps({'own':own_project,'unrelated':unrelated}))

            own=call('POST',library+'?requestId=hr-successor-own-private',receiver,raw_body=png(0x47),mime='image/png')
            assert own['visibility']=='PRIVATE' and own['publishable'] is False and own['image']!=data['image']
            ordinary_listing,_=raw('GET',f"/listings/{data['vhome']}",current)
            assert ordinary_listing in (200,403,404)
            # 真同公司调店通过原 Auth 权限入口，原店历史不能被当前新店替代。
            moved=call('PUT','/auth/authorization/organizations/881/members/105/organization',login('pilot-admin'),{'targetOrgId':882})
            assert moved['userId']==105 and moved['orgId']==882 and moved['eventId']
            with after.open('x',encoding='utf8') as out:
                json.dump({'newInquiry':int(added['id']),'newPrivate':own['image'],
                           'ordinaryListingStatus':ordinary_listing},out)
        else:
            z=json.loads(after.read_text())
            read(data['version'],current,403)
            new_ref=str(uuid.UUID((w/'hr-full-successor-case-ref').read_text()))
            assert new_ref!=case
            root='/marketing/handoff/cases/'+new_ref+'/versions/'
            def here_get(v,actor,expected=200):
                return call('GET',root+str(v)+'/participant-list?handoff=hr',actor,expect=expected)
            def here_act(v,op,actor,key,manifest,expected=200):
                return call('POST',root+str(v)+'/'+op,actor,expect=expected,
                    raw_body=(str(key)+'\n'+manifest+'\n').encode('ascii'),mime='text/plain')
            last=login(recipient_login)
            def ordinary():
                # 上一接手人不是原作者；对继承的私图恢复匿名不存在，原作者切断才返回403。
                combined_checks(data,last,current,outsider,True,previous_private_status=404)
                current_items=call('GET',f"/customers/{data['buyer']}/inquiries",current)
                assert {int(i['id']) for i in current_items if i['status']=='OPEN'} >= {data['inquiry'],z['newInquiry']}
                own=z['newPrivate']; good='/marketing/draft-images/library/imports/'+own['imageUuid']
                val=call('GET',good,current)
                assert val['visibility']=='PRIVATE' and val['publishable'] is False and val['image']==own
                status,payload=raw('GET',good+'/versions/1/'+own['contentHash'],current)
                assert status==200 and hashlib.sha256(payload).hexdigest()==own['contentHash']
                call('GET',good,last,expect=403)
                call('GET',command_route.removesuffix('/commands'),current,expect=404)
                if publication_v2:
                    call('POST',command_route,current,{'sessionId':'hr-linked-separate-session','requestId':request,
                                                     'type':'RECOVER'},expect=404)
                baseline,_=raw('GET',f"/listings/{data['vhome']}",current)
                assert baseline==z['ordinaryListingStatus']
                if project_hr:
                    meta=json.loads((w/'role110-hr-other.json').read_text())
                    previous=json.loads((w/'role110-hr-independent.json').read_text())
                    root='/customers/buyer-project-relations/'
                    for data_project,actor,version in ((previous,'103','3'),(meta['own'],'105','2')):
                        assigned=call('GET',root+str(data_project['relation']),current)
                        assert assigned['firstActor']==actor and assigned['currentActor']=='236' and assigned['relationVersion']==version
                        call('GET',root+str(data_project['relation']),last,expect=403)
                    assert call('GET',root+str(meta['unrelated']['relation']),current)==meta['unrelated']['initial']
                    print('CUSTOMER_ROLE110_NATIVE_REAL_B_OWN_AND_A_TRANSFERRED_BOTH_C_UNRELATED_UNCHANGED_OK '+phase,flush=True)

            def successor_done(v,digest):
                done=here_get(v,current)
                assert done['caseRef']==new_ref and done['archiveVersion']==v and done['listDigest']==digest
                assert done['state']=='COMPLETE' and done['confirmable'] is False
                z.update(case=new_ref,version=v,manifest=digest,view=done)
                with (w/'hr-successor-expected').open('x',encoding='utf8') as out:json.dump(z,out)
                if publication_v2:v2_hr['check'](w,port,call,login,root,v,current,last,outsider,reviewer,'second-warm')
                ordinary()
                print('HR_NEW_ORDINARY_SUCCESSOR_CASE_REAL_AUTH_READ_AND_NO_GENERAL_LISTING_AUTH_OK',flush=True)
            if phase=='successor-warm':
                import os
                end=time.monotonic()+60
                auth_cold_log=Path(os.environ['BK_HR_REPEAT_MARKETING_AUTH_LOG'])
                has_read_retry=False
                while True:
                    offset=auth_cold_log.stat().st_size
                    code,reply=raw('GET',root+'0/participant-list?handoff=hr',current)
                    if code==200:
                        result=json.loads(reply)
                        assert result.get('success') is True and 'data' in result
                        view=result['data']
                        break
                    if code==500:
                        with auth_cold_log.open('rb') as log:
                            log.seek(offset)
                            event=log.read(262144).decode('utf-8',errors='replace')
                        known=('Waiting server-side response timeout' in event or
                               'Sending request timeout in client-side by scan timer' in event)
                        assert not has_read_retry and known and all(s in event for s in (
                            'Failed to invoke the method authorize in the service com.bkanent.common.authz.HrHandoffAuthorityRpc',
                            'MarketingHrCaseWorkflow.preview')), '新案清单 GET 失败不是已证的 Auth RPC 冷超时'
                        has_read_retry=True
                        print('HR_REPEAT_NEW_CASE_AUTH_TIMEOUT_ONE_READ_RETRY',flush=True)
                        code,reply=raw('GET',root+'0/participant-list?handoff=hr',current)
                        assert code==200,('新案只读重查须真实成功',code)
                        result=json.loads(reply)
                        assert result.get('success') is True and 'data' in result
                        view=result['data']
                        break
                    assert code in (403,409,503) and time.monotonic()<end,('新的原店完整真案未出清单',code)
                    time.sleep(.8)
                assert view['state']=='FROZEN' and view['confirmable'] is True and len(view['coveredFamilies'])==19
                expected={'CUSTOMER_PROFILES':4+2*int(sales22),'CUSTOMER_OPEN_INQUIRIES':2,'LISTING_APPOINTMENTS_AND_OTHER_WORK':3+2*int(sales22),
                    'LISTING_RETURNED_TRANSFER':1,'MARKETING_MATERIALS':2,'MARKETING_DRAFTS':1,'AGENT_RECOVERY_AND_OTHER_WORK':1}
                if publication_v2:expected['MARKETING_CONFIRM']=4
                expected['CUSTOMER_SCOPE_CONTINUITY']=1
                if project_hr:
                    expected['CUSTOMER_PROFILES']+=2
                    expected['CUSTOMER_OPEN_INQUIRIES']+=2
                    expected['CUSTOMER_SCOPE_CONTINUITY']=3
                if sales22 and data['candidate_origin'].get('projectQualified'):
                    expected['CUSTOMER_OPEN_INQUIRIES']+=2;expected['CUSTOMER_SCOPE_CONTINUITY']+=2
                if capacity111:
                    expected['CUSTOMER_PROFILES']+=260;expected['CUSTOMER_OPEN_INQUIRIES']+=65;expected['CUSTOMER_SCOPE_CONTINUITY']+=65
                    assert len(view['items'])>256
                    if paged111 and coverage111:
                        expected['MARKETING_MATERIALS']+=65
                        expected['CUSTOMER_PROFILES']+=1  # 冻结后合法新增的原真实档案也随B继续交接。
                assert Counter(x['family'] for x in view['items'])==expected
                if paged111:
                    z['pagedManifestItems']=view['items']
                    after.write_text(json.dumps(z))
                v=view['archiveVersion']; h=view['listDigest']
                assert h!=data['manifest']
                here_get(v+1,current,403); here_get(v,outsider,403)
                buyer='/customers/'+str(data['buyer'])
                call('GET',buyer,current,expect=403)
                accept=str(uuid.uuid4()); approve=str(uuid.uuid4())
                here_act(v,'accept',last,uuid.uuid4(),h,403)
                here_act(v,'accept',current,uuid.uuid4(),'0'*64,409)
                here_act(v,'approve',reviewer,uuid.uuid4(),h,409)
                assert here_act(v,'accept',current,accept,h)['state']=='ACCEPTED'
                here_act(v,'approve',outsider,uuid.uuid4(),h,403)
                # 先封存唯一真实请求；客户端读超时不等于未提交，后续只从原案读证。
                with (w/'hr-successor-approval-sent').open('x',encoding='ascii') as out:
                    out.write(f'{new_ref} {v} {h} {accept} {approve}\n')
                started=time.monotonic()
                try:
                    result=here_act(v,'approve',reviewer,approve,h)
                except TimeoutError:
                    print(f'HR_REPEAT_SECOND_APPROVAL_HTTP_SOCKET_TIMEOUT elapsed_ms={int((time.monotonic()-started)*1000)}',flush=True)
                    raise SystemExit(79) from None
                if paged111:
                    assert result['caseRef']==new_ref and result['version']==v and result['state'] in ('ACCEPTED','APPROVED')
                    raise SystemExit(78)
                assert result['state']=='COMPLETE'
                successor_done(v,h)
            elif phase=='successor-observe-approved':
                # 只有执行器以原键核实已提交及八份回执后才启动该只读阶段，不再提交审核。
                saved,v,digest,_,_=(w/'hr-successor-approval-sent').read_text().split()
                assert saved==new_ref and int(v)>0
                successor_done(int(v),digest)
            elif phase=='successor-cold':
                z=json.loads((w/'hr-successor-expected').read_text())
                assert z['case']==new_ref
                # 两案原审批键和四域回执由物理快照精确核对；冷启只读同版，不再提交审批。
                assert here_get(z['version'],current)==z['view']
                if publication_v2:v2_hr['check'](w,port,call,login,root,z['version'],current,last,outsider,reviewer,'second-cold')
                ordinary()
                combined_checks(data,last,current,outsider,True,act_now=True,previous_private_status=404)
                print('HR_NEW_ORDINARY_SUCCESSOR_CASE_REAL_COLD_APPOINTMENT_AND_TRANSFER_OK',flush=True)
            else:
                raise ValueError('未知隔离阶段')
    elif phase.startswith('generated-'):
        assert first_image_review and read(data['version'],receiver)['state']=='COMPLETE'
        # 真实接手人已持同案涉及的自有挂牌；不取旧人的私有模型工作、会话或批准。
        session='formal-first-image-generated-session'
        source_task='formal-first-image-model-output'
        trace='formal-first-image-model-output-trace'
        case_listing={'sourceSystem':'legacy-local','sourceId':str(data['vhome'])}
        content='合成营销代理正文，真实原稿应从已核准产物取回'
        out=w/'first-image-generated'
        if phase=='generated-warm-material':
            claim='/agent/supervisor/marketing-draft-runs/formal-first-image-generated-owner/commands'
            saved=call('POST',claim,receiver,{'type':'SAVE','sessionId':session,'requestId':'native-claim-own-session',
                'listingRef':case_listing,'title':'真实本人会话的常规入口','body':'独立隔离账号自有会话'})
            assert saved['status']=='SAVED' and saved['sessionId']==session
            # 仅替代模型输出：本轮隔离 Memory 正常写入接口仍通过真实 Auth 和既有 session owner 约束。
            from urllib import request as local_http
            mem=(w/'hr-formal-first-image-memory-port').read_text().strip()
            assert mem.isdecimal() and 1024<int(mem)<65536
            url=f'http://127.0.0.1:{mem}/internal/memory/artifacts'
            payload={'taskId':source_task,'sessionId':session,'agentId':'marketing-agent','artifactType':'copy_draft','version':1,
                        'traceId':trace,'content':{'draftText':content,'listingId':9999999,'publishStatus':'PUBLISHED'}}
            artifact_request=local_http.Request(url,json.dumps(payload,ensure_ascii=False).encode('utf-8'),
                  {'Authorization':'Bearer '+receiver,'X-Memory-Owner':'105','Content-Type':'application/json'},method='POST')
            with local_http.build_opener(local_http.ProxyHandler({})).open(artifact_request,timeout=16) as response:
                material=json.load(response)
            assert material['success'] is True and material['data']['content']['draftText']==content
            meta=material['data']['meta']
            assert meta['taskId']==source_task and meta['sessionId']==session and meta['version']==1
            proof=str(uuid.UUID(meta['artifactId']))
            (w/'first-image-model-artifact-id').write_text(proof+'\n')
        elif phase=='generated-warm-save':
            rows=call('GET','/agent/supervisor/workflows/artifacts?taskId='+source_task,receiver)
            actual,=rows
            assert actual['artifactId']==(w/'first-image-model-artifact-id').read_text().strip()
            assert actual['taskId']==source_task and actual['sessionId']==session and actual['agentId']=='marketing-agent'
            assert actual['artifactType']=='copy_draft' and actual['versionNo']==1
            assert json.loads(actual['contentJson'])['draftText']==content
            dest='/agent/supervisor/marketing-draft-runs/formal-first-image-generated-save/commands'
            body={'type':'SAVE','sessionId':session,'requestId':'native-accept-model-output','title':'本人核准的合成营销稿',
                  'listingRef':case_listing,
                  'generatedDraft':{'taskId':source_task,'artifactId':actual['artifactId'],'version':actual['versionNo']}}
            call('POST',dest,receiver,{**body,'generatedDraft':{**body['generatedDraft'],'version':2}},expect=404)
            call('POST',dest,outsider,body,expect=404)
            result=call('POST',dest,receiver,body)
            assert result['status']=='SAVED' and result['draft']['body']==content and result['draft']['assetRefs']==[]
            assert result['draft']['listingSnapshot']['listingRef']==case_listing and 'approvalId' not in result
            assert call('POST',dest,receiver,body)==result
            out.write_text(json.dumps({'dest':dest,'body':body,'result':result}))
            print('STUDIO_V2_GENERATED_NATIVE_REAL_OWN_ARTIFACT_GATEWAY_SAVE_NO_TASK_OK',flush=True)
        else:
            prior=json.loads(out.read_text())
            assert call('POST',prior['dest'],receiver,prior['body'])==prior['result']
            assert call('GET',prior['dest'].removesuffix('/commands'),receiver)['draft']==prior['result']['draft']
            call('GET',prior['dest'].removesuffix('/commands'),outsider,expect=404)
            print('STUDIO_V2_GENERATED_NATIVE_COLD_SAME_BODY_SOURCE_AND_SAVE_RECEIPT_OK',flush=True)
    elif phase=='trade-continuation':
        assert completed_trade
        plan=call('GET',versions+str(data['version'])+'/participant-list?handoff=hr&view=work',receiver)
        links=[x for x in plan['stationResources'] if x['kind']=='TRADE_DRAFT_CONTINUE']
        assert len(links)==1
        link=links[0]; old_trade=data['completed_trade']
        assert link['href']=='/marketing/drafts/v2/trade' and link['input']['candidate']==old_trade['candidate']
        assert link['input']['handoff']['originalDraft']==old_trade['id']
        body={**link['input'],'requestId':'hr-completed-trade-current-receiver'}
        wrong={**body,'requestId':'hr-completed-trade-wrong-version','candidate':{**body['candidate'],'expectedListingVersion':'listing-v999'}}
        call('POST',link['href'],receiver,wrong,expect=403)
        call('POST',link['href'],outsider,body,expect=403)
        older=call('GET',link['href']+'/'+old_trade['id'],old)
        call('GET',link['href']+'/'+old_trade['id'],receiver,expect=403)
        fresh=call('POST',link['href'],receiver,body)
        assert fresh['draftId']!=old_trade['id'] and fresh['revision']==1 and fresh['status']=='DRAFT' and not fresh['publishable']
        assert call('POST',link['href'],receiver,body)==fresh
        assert call('GET',link['href']+'/'+old_trade['id'],old)==older
        print('HR_FORMAL_COMPLETED_TRADE_AUTHORIZED_SCOPED_REST_FOLLOW_UP_HISTORY_OK',flush=True)
    elif phase=='store-continuation':
        assert combined and store_continuation and read(data['version'],receiver)['state']=='COMPLETE'
        ws=call('GET',versions+str(data['version'])+'/participant-list?handoff=hr&view=work',receiver)
        routes=[x['href'] for x in ws['stationResources'] if x['kind']=='STORE_DRAFT_CONTINUE']
        assert len(routes)==2
        def key_of(path):
            prefix='/agent/supervisor/marketing-draft-runs/'
            assert path.startswith(prefix) and path.endswith('/commands')
            key=path[len(prefix):-len('/commands')].split('.')
            assert len(key)==7 and key[:2]==['h47',uuid.UUID(case).hex] and int(key[2],36)==data['version']
            return key
        by_house={int(key_of(p)[3],36):p for p in routes}
        assert set(by_house)=={data['listing'],data['second_listing']}
        def command(path,token,house,suffix,expect_draft=None):
            req={'sessionId':'isolated-hr-store-continue-'+suffix,'requestId':'hr-store-continue-'+suffix,'type':'SAVE',
                 'listingRef':{'sourceSystem':'legacy-local','sourceId':str(house)},'title':'交接后本人明确新建纯文案',
                 'body':'隔离续作本案原挂牌，不复制旧正文或素材。'}
            out=call('POST',path,token,req)
            if expect_draft is None:assert out.get('draft') is None and out['status']!='SAVED'
            return req,out
        exact=by_house[data['listing']]
        bits=key_of(exact)
        def altered(index,value):
            x=bits[:];x[index]=value;x[-1]=uuid.uuid4().hex[:12]
            return '/agent/supervisor/marketing-draft-runs/'+'.'.join(x)+'/commands'
        danger=by_house[data['second_listing']]
        command(altered(5,key_of(danger)[5]),receiver,data['listing'],'wrong-source')
        command(altered(1,uuid.uuid4().hex),receiver,data['listing'],'wrong-case')
        command(altered(2,'z'),receiver,data['listing'],'wrong-version')
        wrong=bits[:];wrong[-1]=uuid.uuid4().hex[:12]
        command('/agent/supervisor/marketing-draft-runs/'+'.'.join(wrong)+'/commands',outsider,data['listing'],'wrong-actor')
        command('/agent/supervisor/marketing-draft-runs/hr-ordinary-original-listing-check/commands',receiver,data['listing'],'plain-other-case')
        # 本人显式 SAVE → 普通本人待审 → 本人使用新确认，真实 Listing 护栏再次核准而非恢复旧会话。
        start,created=command(exact,receiver,data['listing'],'fresh-author',True)
        assert created['status']=='SAVED' and created['draft']['ref']['revision']==1 and not created['draft']['assetRefs']
        original='mwd-'+str(uuid.UUID(hex=bits[5]))
        assert created['draft']['ref']['contentId']!=original and call('POST',exact,receiver,start)==created
        fresh={'sessionId':start['sessionId'],'requestId':'hr-store-continue-submit','type':'SUBMIT',
               'draft':created['draft']['ref'],'selectedAssets':[]}
        waiting=call('POST',exact,receiver,fresh)
        assert waiting['status']=='WAITING_HUMAN'
        approval='/agent/studio/v1/marketing-draft-approvals/'+waiting['approvalId']
        current=call('GET',approval,receiver)
        call('GET',approval,old,expect=404)
        decision={'sessionId':start['sessionId'],'requestId':'hr-store-continue-new-approve','type':'DECIDE',
                  'approvalId':waiting['approvalId'],'subject':current['subject'],'decision':'APPROVE','answers':{}}
        final=call('POST',exact,receiver,decision)
        assert final['status']=='APPROVED' and final['draft']==waiting['draft']
        assert call('POST',exact,receiver,decision)==final
        print('HR_FORMAL_STORE_CONTINUATION_FROM_ORIGINAL_EXACT_WORK_LINK_TO_NEW_SELF_APPROVAL_OK',flush=True)
    elif phase=='combined-actions':
        assert combined and read(data['version'],receiver)['state']=='COMPLETE'
        combined_checks(data,old,receiver,outsider,True,True)
        station_checks(data,old,receiver,outsider,True,True)
        if shared:shared_checks(data,old,receiver,outsider,True,True)
        if multi:assert_multi_listing(data['multi_listing'],old,receiver,outsider,True,True)
    elif phase in ('activation-rollback','revoke-before-commit','precommit-cold'):
        assert station and (w/'hr-station-precommit-negative').is_file()
        base='/marketing/draft-images/derivative-applications'
        if phase=='revoke-before-commit':
            revoke=base+'/grants/'+data['upstream_right']+'/revocation'
            upstream=login('pilot-hr-upstream')
            result=call('PUT',revoke,upstream)
            assert result['revokedByUserId']=='215' and call('PUT',revoke,upstream)==result
        if phase!='activation-rollback':
            outcome=call('GET',base+'/'+data['direct_old_app'],login('pilot-hr-grantee'))
            assert outcome['effective'] is False
        rejected=act('approve',reviewer,data['approve'],503)
        assert rejected.get('code')=='AUTHORIZATION_UNAVAILABLE'
        combined_checks(data,old,receiver,outsider,False)
        station_checks(data,old,receiver,outsider,False)
        if phase=='activation-rollback':
            assert read(data['version'],receiver)['state']=='APPROVED'
    elif phase=='committed-negative':
        assert station
        rejected=act('approve',reviewer,data['approve'],503)
        assert rejected.get('code')=='AUTHORIZATION_UNAVAILABLE'
        read(data['version'],receiver,403)
        pic=library+'/'+data['image']['imageUuid']
        holder=raw('GET',pic+'/versions/1/'+data['image']['contentHash'],old)
        assert holder[0]==200 and hashlib.sha256(holder[1]).hexdigest()==data['image']['contentHash']
        call('GET',pic,receiver,expect=404)
    elif phase=='revoke-while-committed':
        assert station
        base='/marketing/draft-images/derivative-applications'
        revoke=base+'/grants/'+data['upstream_right']+'/revocation'
        upstream=login('pilot-hr-upstream')
        result=call('PUT',revoke,upstream)
        assert result['revokedByUserId']=='215' and call('PUT',revoke,upstream)==result
        facts=call('GET',base+'/'+data['direct_old_app'],login('pilot-hr-grantee'))
        assert facts['effective'] is False
        print('HR_STATION_REAL_UPSTREAM_REVOKE_WHILE_COMMITTED_NO_INHERITANCE_OK',flush=True)
    elif phase=='prepare-negative':
        if coexist111 and sales22 and successor_reuse:enable_coexist111(login('pilot-admin'),receiver,105)
        end=time.monotonic()+125
        while True:
            code,_=raw('GET',versions+'0/participant-list?handoff=hr',receiver)
            if code==200:break
            assert code in (403,409,503) and time.monotonic()<end,('未取得真 STORE 草稿待办同版',code)
            time.sleep(.8)
        view=read(0,receiver)
        assert view['state']=='FROZEN' and view['confirmable'] is True and len(view['coveredFamilies'])==19
        if combined:
            expected={'CUSTOMER_PROFILES':3,'CUSTOMER_OPEN_INQUIRIES':1,'LISTING_APPOINTMENTS_AND_OTHER_WORK':2,
                'LISTING_RETURNED_TRANSFER':1,'MARKETING_MATERIALS':1,'MARKETING_DRAFTS':1,'AGENT_RECOVERY_AND_OTHER_WORK':1}
            if station:expected.update(CUSTOMER_PROFILES=4,MARKETING_MATERIALS=2,MARKETING_MATERIAL_RIGHTS=1,LISTING_PENDING_SIGNING=1)
            if shared:expected.update(MARKETING_MATERIALS=2,MARKETING_MATERIAL_RIGHTS=1)
            if multi:expected.update(CUSTOMER_PROFILES=6,LISTING_RETURNED_TRANSFER=2,LISTING_PENDING_SIGNING=2,
                MARKETING_MATERIALS=6,MARKETING_MATERIAL_RIGHTS=2,MARKETING_DRAFTS=2,AGENT_RECOVERY_AND_OTHER_WORK=2)
            if multi_listings:expected.update(CUSTOMER_PROFILES=7,LISTING_APPOINTMENTS_AND_OTHER_WORK=3)
            if completed_trade:expected.update(CUSTOMER_PROFILES=8,LISTING_APPOINTMENTS_AND_OTHER_WORK=4,MARKETING_DRAFTS=3)
            if internal_case_mq:
                extra=int((w/'hr-internal-case-group-mq').is_file())
                expected.update(MARKETING_DRAFTS=5,MARKETING_MATERIALS=7+extra,MARKETING_MATERIAL_RIGHTS=3+extra)
            if site_display:expected['MARKETING_RIGHTS_DISPOSITION']=1
            if sales22:
                expected['CUSTOMER_PROFILES']+=2
                expected['LISTING_APPOINTMENTS_AND_OTHER_WORK']+=2
            if publication_v2:expected['MARKETING_CONFIRM']=4
            expected['CUSTOMER_SCOPE_CONTINUITY']=1
            if coverage111:expected['MARKETING_MATERIALS']+=1
            if project_hr:
                expected['CUSTOMER_PROFILES']+=1
                expected['CUSTOMER_OPEN_INQUIRIES']+=1
            if sales22 and data['candidate_origin'].get('projectQualified'):
                expected['CUSTOMER_OPEN_INQUIRIES']+=2;expected['CUSTOMER_SCOPE_CONTINUITY']+=2
            if capacity111:
                expected['CUSTOMER_PROFILES']+=len(data['capacityProfiles']);expected['CUSTOMER_OPEN_INQUIRIES']+=65;expected['CUSTOMER_SCOPE_CONTINUITY']+=65
                if coverage111:expected['MARKETING_MATERIALS']+=64
                assert len(view['items'])>256
            assert Counter(x['family'] for x in view['items'])==expected
            if publication_v2:
                for party in (receiver,old,outsider):
                    call('GET',versions+str(view['archiveVersion'])+'/participant-list?handoff=hr&view=work',party,expect=403)
            combined_checks(data,old,receiver,outsider,False)
            station_checks(data,old,receiver,outsider,False)
        else:
            assert [x['family'] for x in view['items']]==['CUSTOMER_PROFILES','LISTING_APPOINTMENTS_AND_OTHER_WORK','MARKETING_DRAFTS','AGENT_RECOVERY_AND_OTHER_WORK']
        assert run not in json.dumps(view) and request not in json.dumps(view)
        data.update({'version':view['archiveVersion'],'manifest':view['listDigest'],'accept':str(uuid.uuid4()),'approve':str(uuid.uuid4())})
        (w/'hr-full-data').write_text(json.dumps(data))
        read(0,old,403); read(0,outsider,403); read(data['version']+1,receiver,403)
        if multi:call('GET',versions+str(data['version'])+'/participant-list?handoff=hr&view=work',receiver,expect=403)
        act('approve',reviewer,uuid.uuid4(),409)
        act('accept',old,uuid.uuid4(),403); act('accept',receiver,uuid.uuid4(),409,manifest='0'*64)
        assert act('accept',receiver,data['accept'])['state']=='ACCEPTED'
        act('approve',outsider,uuid.uuid4(),403)
        rejected=act('approve',reviewer,data['approve'],503)
        assert rejected.get('code')=='AUTHORIZATION_UNAVAILABLE'
        if combined:combined_checks(data,old,receiver,outsider,False)
        station_checks(data,old,receiver,outsider,False)
        if shared:shared_checks(data,old,receiver,outsider,False)
        if multi:assert_multi_listing(data['multi_listing'],old,receiver,outsider,False)
        assert read(data['version'],receiver)['state']=='APPROVED'
    else:
        if phase=='resume':act('approve',reviewer,uuid.uuid4(),409)
        if paged111 and phase in ('resume','cold'):
            # 已确实观察到原动作八份回执；后续只读取原同案，不用重复独审冒称恢复。
            assert read(data['version'],receiver)['state']=='COMPLETE'
        elif successor_reuse and phase=='cold':
            # 初案原审批已在暖态故障恢复真实重放，当前只冷读同版办结；不再发审批。
            pass
        elif (shared or coverage111) and phase=='cold':
            # 暖态该原审批已完成；冷启动首次惰性 RPC 建连仅确证超时后回读一次原键，不重新执行业务。
            import os
            coldlog=Path(os.environ['BK_HR_SHARED_COLD_LOG'])
            offset=coldlog.stat().st_size
            path=versions+str(data['version'])+'/approve'
            payload=(data['approve']+'\n'+data['manifest']+'\n').encode('ascii')
            status,reply=raw('POST',path,reviewer,payload,'text/plain')
            if status==500:
                with coldlog.open('rb') as log:
                    log.seek(offset)
                    event=log.read(262144).decode('utf-8',errors='replace')
                known_timeout=('Waiting server-side response timeout' in event or 'Sending request timeout in client-side by scan timer' in event)
                assert known_timeout and all(stamp in event for stamp in ('method: authorize','interface=com.bkanent.common.authz.HrHandoffAuthorityRpc','MarketingHrCaseWorkflow.review')), '冷启失败并非已识别认证 RPC 超时'
                print('HR_SHARED_COLD_AUTH_RPC_TIMEOUT_SAME_REQUEST_REPLAY',flush=True)
                assert act('approve',reviewer,data['approve'])['state']=='COMPLETE'
            else:
                assert status==200, ('cold same review',status)
                parsed=json.loads(reply)
                assert parsed['success'] is True and parsed['data']['state']=='COMPLETE'
        else:
            assert act('approve',reviewer,data['approve'])['state']=='COMPLETE'
        c=read(data['version'],receiver)
        assert c['state']=='COMPLETE' and c['confirmable'] is False and c['listDigest']==data['manifest']
        assert {'MARKETING_DRAFTS','AGENT_RECOVERY_AND_OTHER_WORK'} <= {i['family'] for i in c['items']}
        assert run not in json.dumps(c) and request not in json.dumps(c) and '一次合成站内 SAVE' not in json.dumps(c,ensure_ascii=False)
        assert c.get('stationResources') in (None,[])
        if publication_v2:v2_hr['check'](w,port,call,login,versions,data['version'],receiver,old,outsider,reviewer,'first-'+phase)
        if multi:
            station_path=versions+str(data['version'])+'/participant-list?handoff=hr&view=work'
            station_view=call('GET',station_path,receiver)
            assert station_view['listDigest']==data['manifest'] and station_view['confirmable'] is False
            private=[x for x in station_view['stationResources']
                     if x['kind'] not in ('STORE_DRAFT_CONTINUE','TRADE_DRAFT_CONTINUE','CASE_MQ_ORIGINAL_READ_ONLY','MARKETING_SITE_LOSS')]
            if site_display and phase in ('resume','cold'):
                site_positive(data,receiver,old,outsider,versions,phase)
            if internal_case_mq:
                if phase in ('resume','cold'):mq_probe['check'](call,login,data,station_view,receiver,old,outsider)
                mq_links=[x for x in station_view['stationResources'] if x['kind']=='CASE_MQ_ORIGINAL_READ_ONLY']
                assert len(mq_links)==2
            else:mq_links=[]
            if store_continuation:
                station_drafts=[x for x in station_view['stationResources'] if x['kind']=='STORE_DRAFT_CONTINUE']
                assert len(station_drafts)==2
                trade_links=[x for x in station_view['stationResources'] if x['kind']=='TRADE_DRAFT_CONTINUE']
                assert len(trade_links)==int(completed_trade)
                assert {x['itemRef'] for x in station_drafts+trade_links+mq_links}=={m['itemRef'] for m in c['items'] if m['family']=='MARKETING_DRAFTS'}
            else:
                assert len(private)==len(station_view['stationResources'])
            resources={x['kind']+':'+x['href']:x for x in private}
            expected={'EXTERNAL_UPLOAD:'+library+'/'+data['image']['imageUuid'],
                      'EXTERNAL_UPLOAD:'+library+'/'+data['extra_private']['imageUuid'],
                      'ORIGINAL_DRAFT:/marketing/draft-images/library/'+data['draft_root']['imageUuid']+'/draft',
                      'DERIVATIVE_DRAFT:/marketing/draft-images/derivative-drafts/'+data['draft_derivative']['imageUuid']+'/edit-head'}
            assert set(resources)==expected and len(resources)==len(private)
            assert {x['itemRef'] for x in resources.values()} <= {x['itemRef'] for x in c['items'] if x['family']=='MARKETING_MATERIALS'}
            for x in resources.values():assert call('GET',x['href'],receiver)
            for p in (old,outsider,reviewer):call('GET',station_path,p,expect=403)
            call('GET',station_path+'&view=work',receiver,expect=403)
            print('HR_FORMAL_NATIVE_EXACT_RECIPIENT_PRIVATE_WORK_LINKS_'+('COLD' if phase=='cold' else 'WARM')+'_NO_CHANNEL_ACTIONS_OK',flush=True)
        if combined:
            assert data['image']['imageUuid'] not in json.dumps(c) and data['correction']['expectedReturnId'] not in json.dumps(c)
            combined_checks(data,old,receiver,outsider,True)
            if coexist111 and sales22 and successor_reuse and phase=='resume':
                sales_probe['confirm_coexisting_first_holder'](call,data['candidate_origin'],old,receiver,outsider,login('pilot-admin'))
                (w/'hr-full-data').write_text(json.dumps(data))
            station_checks(data,old,receiver,outsider,True)
            if derivative_manager and phase in ('resume','cold'):
                direct_manager_checks(data,old,receiver,outsider,phase)
            if shared:shared_checks(data,old,receiver,outsider,True)
            if multi:assert_multi_listing(data['multi_listing'],old,receiver,outsider,True)
        if multi:
            extra='/agent/supervisor/marketing-draft-runs/hr-linked-store-draft-second'
            call('GET',extra,receiver,expect=404)
            call('POST',extra+'/commands',receiver,{'sessionId':'hr-linked-separate-session-second','requestId':'hr-linked-save-two','type':'RECOVER'},expect=404)
            if original_store_review:
                orig=data['original_approved']
                original=call('POST',extra+'/commands',old,orig['decision'])
                assert original['status']=='APPROVED' and original['draft']['ref']==orig['ref']
            else:
                call('POST',extra+'/commands',old,{'sessionId':'hr-linked-separate-session-second','requestId':'hr-linked-save-two','type':'RECOVER'},expect=409)
        read(data['version'],old,403);read(data['version'],outsider,403);read(data['version']+1,receiver,403)
        call('GET',command_route.removesuffix('/commands'),receiver,expect=404)
        # 指定人不得替原人打开工作流或执行旧恢复；现经办以本人的站内同案指针可见。
        call('POST',command_route,receiver,{'sessionId':'hr-linked-separate-session','requestId':request,'type':'RECOVER'},expect=404)
        if original_store_review:
            wait=data['original_wait']
            uri='/agent/studio/v1/marketing-draft-approvals/'+wait['decision']['approvalId']
            call('GET',uri,receiver,expect=404)
            assert call('GET',uri,old)['expiresAt']==wait['expires']
            if first_image_review and phase in ('resume','cold'):
                image=wait['imageReview']
                secure=versions+str(data['version'])+'/participant-list?handoff=hr&view=work'
                ws=call('GET',secure,receiver)
                expected={'originalReview':{'status':'WAITING_HUMAN','originalDeadline':wait['expires'],
                            'originalRevision':2,'canDecide':False},'listingRef':image['listingRef']}
                rows=[r for r in ws['stationResources'] if r['kind']=='STORE_DRAFT_CONTINUE' and r.get('input')]
                assert len(rows)==1 and rows[0]['input']==expected
                assert any(r['itemRef']==rows[0]['itemRef'] and r['family']=='MARKETING_DRAFTS' for r in ws['items'])
                assert image['approval'] not in json.dumps(rows) and image['asset']['assetId'] not in json.dumps(rows)
                assert raw('GET',image['preview'],receiver)[0] in (403,404)
                code,original_png=raw('GET',image['preview'],old)
                assert code==200 and hashlib.sha256(original_png).hexdigest()==image['previewHash']
                call('GET',secure,outsider,expect=403)
                call('POST',command_route,receiver,wait['decision'],expect=404)
                print('STUDIO_V2_FIRST_IMAGE_NATIVE_EXACT_CURRENT_RECIPIENT_'+phase.upper()+'_NO_OLD_SESSION_OK',flush=True)
            item=call('POST',command_route,old,wait['decision'],expect=409)
            assert item['code']=='CONTEXT_CONFLICT'
            print('HR_FORMAL_ORIGINAL_PENDING_NOT_REUSED_APPROVED_EXACT_HISTORY_'+phase.upper()+'_OK',flush=True)
        elif publication_v2:
            # 这个 V2 分支已在送审前结清原 SAVE。A 仅能取回已存的原回执，不能再执行任何原工作流。
            same={'sessionId':'hr-linked-separate-session','requestId':request,'type':'RECOVER'}
            original=data['v2OriginalSaveReceipt']
            assert original['status']=='SAVED' and original.get('approvalId') is None
            assert call('POST',command_route,old,same)==original
            assert call('POST',command_route,old,{**same,'requestId':'hr-v2-nonexistent-save'},expect=409)['code']=='DRAFT_NOT_IN_FLIGHT'
            proof=json.loads((w/'hr-v2-original-queue.json').read_text())['unqueued']['application']
            assert original['draft']['ref']==proof['draft']
            fresh={'sessionId':same['sessionId'],'requestId':'hr-v2-old-owner-new-'+phase,'type':'APPLY_PUBLICATION',
                   'draft':proof['draft'],'channel':proof['channel'],'targetRef':proof['targetRef']}
            assert call('POST',command_route,old,fresh,expect=409)['code']=='CONTEXT_CONFLICT'
            print('HR_V2_PUBLICATION_NATIVE_'+phase.upper()+'_OLD_OWNER_ONLY_IMMUTABLE_SAVE_RECEIPT_NO_OLD_WORKFLOW_EXECUTION_OK',flush=True)
        else:
            call('POST',command_route,old,{'sessionId':'hr-linked-separate-session','requestId':request,'type':'RECOVER'},expect=409)
        if studio_domain and phase in ('resume','cold'):
            studio_probe['agent_review'](data['vhome'],receiver,outsider,phase)
        print('HR_LINKED_SAME_CASE_STATION_CURRENT_RECIPIENT_'+phase.upper()+'_OK',flush=True)
