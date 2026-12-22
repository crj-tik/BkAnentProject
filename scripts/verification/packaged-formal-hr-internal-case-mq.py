"""只在本轮 loopback 隔离中执行实际 STORE/原部门签名请求与同案只读入口。"""
import hashlib
import json
import struct
import subprocess
import time
import uuid
import zlib

def seed(w,call,raw,login,author,source):
    assert (w/'hr-internal-case-mq').read_text().strip()=='ISOLATED_ORIGINAL_DEPARTMENT_CASE_MQ'
    dept,operator=892,228
    officer=login('pilot-case-mq-operator')
    reviewer=login('pilot-case-mq-review')
    lid=int(source['candidate']['listingRef']['sourceId'])
    use_group=(w/'hr-internal-case-group-mq').is_file()
    trade_void=(w/'hr-completed-trade-void').is_file()
    assert not trade_void or use_group
    # 本轮合成媒体生成员仅签名实际本地 HTTPS 对象；营销真实 API 登记并发布原作者的 V1 图。
    def chunk(label,payload):
        record=label+payload
        return struct.pack('>I',len(payload))+record+struct.pack('>I',zlib.crc32(record))
    def original_image(rgb):
        pixels=(b'\0'+bytes(rgb)*640)*400
        image_data=b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',640,400,8,2,0,0,0))+chunk(b'IDAT',zlib.compress(pixels))+chunk(b'IEND',b'')
        batch=call('POST','/marketing/draft-images/batches',author,{'listingId':lid})['batchId']
        assert str(uuid.UUID(batch))==batch
        image=str(uuid.uuid4());item=str(uuid.uuid4())
        sha=hashlib.sha256(image_data).hexdigest()
        root=w/'hr-case-mq-objects'/str(lid)/batch/image;root.mkdir(parents=True)
        (root/'v1.png').write_bytes(image_data)
        j=(w/'hr-root-java').read_text().strip();c=w/'hr-full-java'
        cp=f"{c}/classes:{c}/auth/BOOT-INF/classes:{c}/marketing/BOOT-INF/classes:{c}/auth/BOOT-INF/lib/*:{c}/marketing/BOOT-INF/lib/*"
        evidence=subprocess.run([j,'-cp',cp,'com.bkanent.auth.authorization.PackagedHrFullFixture','root-media',
                str(w),batch,str(lid),item,image,sha],check=True,capture_output=True,timeout=12).stdout
        call('POST','/marketing/draft-images/evidence',author,raw_body=evidence,mime='application/json')
        published=call('POST','/marketing/draft-images/library/'+image+'/publish',author,{'version':1,'contentHash':sha})
        assert published['imageUuid']==image and published['version']==1
        return image,sha
    image,sha=original_image((42,149,129))
    second=original_image((61,40,132)) if use_group else None
    dest='/marketing/publication/channels/'+str(dept)
    output=[]
    for which in ('ack','lost'):
        store='/marketing/drafts/v2/trade'
        key='hr-mq-'+which
        draft=call('POST',store,author,{'requestId':key+'-save','expectedRevision':0,'candidate':source['candidate']})
        root=store+'/'+draft['draftId']
        if use_group and which=='ack':
            output.append(group_accepted(call,raw,login,author,officer,reviewer,draft,root,dest,dept,operator,[(image,sha),second],trade_void))
            continue
        nom=call('POST',root+'/image-candidates',author,{'requestId':key+'-candidate','revision':draft['revision'],
              'contentDigest':draft['contentDigest'],'marketingUse':'COMPLETED_CASE','imageUuid':image,'imageVersion':1,'imageHash':sha})
        status,preview=raw('GET',root+'/image-candidates/'+nom['candidateId']+'/preview',author)
        assert status==200 and preview.startswith(b'\x89PNG')
        preview_hash=hashlib.sha256(preview).hexdigest();assert preview_hash!=sha
        packet=call('POST',root+'/image-review-packets',author,{'requestId':key+'-freeze','candidateId':nom['candidateId'],
              'revision':draft['revision'],'contentDigest':draft['contentDigest'],'previewSha256':preview_hash})
        p=root+'/image-review-packets/'+packet['packetId'];path=p+'/internal-confirmation'
        consent={'requestId':key+'-original-confirmation','previewSha256':preview_hash,
                 'humanReviewedDeidentification':True,'internalMq':{'departmentId':dept,'operatorUserId':operator}}
        first=call('POST',path,author,consent)
        assert first['publishable'] is False and call('POST',path,author,consent)==first
        call('GET',root,officer,expect=403)
        call('GET',p+'/preview',reviewer,expect=403)
        t={k:packet[k] for k in ('draftId','packetId','revision','previewSha256')}
        right={'requestId':key+'-image','expectedBindingVersion':1,'target':t,'internalDepartmentMq':True,
               'expiresAtEpochSecond':int(time.time())+900,'evidenceRef':key+'-original-image'}
        call('POST',dest+'/rights/trade-case-image',officer,right,expect=403)
        ri=call('POST',dest+'/rights/trade-case-image',reviewer,right)['rightId']
        rb=call('POST',dest+'/rights/trade-case-body',reviewer,{**right,'requestId':key+'-body',
                'evidenceRef':key+'-original-body'})['rightId']
        terminal=call('POST',dest+'/rights/trade-case-final',reviewer,{'expectedBindingVersion':1,'target':t,'requestId':key+'-final',
            'internalDepartmentMq':True,'imageRightId':ri,'bodyRightId':rb,'confirmDeidentifiedCombination':True})
        assert terminal['status']=='APPROVED_INTERNAL' and not terminal['publishable']
        cmd={'expectedBindingVersion':1,'target':t,'requestId':key+'-confirmed','internalDepartmentMq':True,
            'confirmFirstSend':True,'decisionId':terminal['decisionId']}
        post=dest+'/trade-cases/enqueue'
        for wrong in (author,reviewer,login('pilot-buyer')):
            call('POST',post,wrong,cmd,expect=403)
        call('POST',dest+'/trade-cases/first-send',officer,cmd,expect=400)
        if trade_void:
            # 原单图已真终审但从未申请投递或展示；不造已完成入队证。
            output.append({'draftId':draft['draftId'],'decision':terminal['decisionId'],'post':post,
                'input':cmd,'read':'/marketing/publication/trade-cases/'+draft['draftId']+'/revisions/1/queue-receipt'})
            continue
        response=call('POST',post,officer,cmd,expect=200 if which=='ack' else 500)
        read='/marketing/publication/trade-cases/'+draft['draftId']+'/revisions/1/queue-receipt'
        original=call('GET',read,officer)
        expect='ENQUEUED' if which=='ack' else 'QUEUE_OUTCOME_UNKNOWN'
        if which=='ack':assert response['queueMessageKey']==original['queueMessageKey']
        assert original['status']==expect and not original['externalPublished'] and original['originalDeadline']
        for wrong in (author,reviewer,login('pilot-buyer')):
            call('GET',read,wrong,expect=403)
        repeated=call('POST',post,officer,cmd,expect=200 if which=='ack' else 409)
        if which=='lost':repeated=repeated['data']
        assert repeated['queueMessageKey']==original['queueMessageKey'] and repeated['receiptId']==original['receiptId']
        assert call('GET',read,officer)==original
        output.append({'draftId':draft['draftId'],'receiptId':original['receiptId'],'messageKey':original['queueMessageKey'],
            'status':expect,'deadline':original['originalDeadline'],'decision':terminal['decisionId'],'department':str(dept),
            'read':read,'post':post,'input':cmd,'preview':preview_hash,'imageId':image,'imageHash':sha})
    (w/'hr-case-mq-proof.json').write_text(json.dumps(output if not trade_void else [x for x in output if 'messageKey' in x]))
    if trade_void:return output
    print('HR_MQ_REAL_INDEPENDENT_REVIEW_DEPT_ACK_AND_LOST_ORIGINAL_STATUS_SEED_OK',flush=True)
    return output

def group_accepted(call,raw,login,author,officer,reviewer,draft,root,dest,dept,operator,pair,trade_void=False):
    # 同一原稿真正整组确认、独立阅览、Listing 实时源记录及三个现行用权；第一第二图不可调序。
    c=draft['contentDigest'];v=draft['revision']; selected=[]
    for pos,(img,source) in enumerate(pair,1):
        nominee=call('POST',root+'/image-candidates',author,{'requestId':f'hr-group-mq-image-{pos}','revision':v,
            'contentDigest':c,'marketingUse':'COMPLETED_CASE','imageUuid':img,'imageVersion':1,'imageHash':source})
        status,preview=raw('GET',root+'/image-candidates/'+nominee['candidateId']+'/preview',author)
        assert status==200 and preview.startswith(b'\x89PNG')
        digest=hashlib.sha256(preview).hexdigest();assert digest!=source
        selected.append({'candidateId':nominee['candidateId'],'imageUuid':img,'imageVersion':1,'imageHash':source,'previewSha256':digest})
    groups=root+'/image-group-evidence'
    freeze_request={'requestId':'hr-group-mq-freeze','revision':v,'contentDigest':c,'images':selected}
    frozen=call('POST',groups,author,freeze_request)
    group=groups+'/'+frozen['groupId']
    submitted=call('POST',group+'/review-submission',author,{'requestId':'hr-group-mq-submit','revision':v,'contentDigest':c,
        'groupHash':frozen['groupHash'],'confirmSubmit':True})
    previews=[i['previewSha256'] for i in selected]
    command={'requestId':'hr-group-mq-owner-confirm','revision':v,'contentDigest':c,'groupHash':frozen['groupHash'],
        'submissionId':submitted['submissionId'],'previewSha256':previews,'humanReviewedDeidentification':True,
        'internalMq':{'departmentId':dept,'operatorUserId':operator,'reviewerUserId':227}}
    confirmed=call('POST',group+'/internal-confirmation',author,command)
    assert call('POST',group+'/internal-confirmation',author,command)==confirmed
    # 同版原作者不能另开倒序组；原冻结键仍只返回原回执。
    reversed_result=call('POST',groups,author,{**freeze_request,'requestId':'hr-group-mq-reorder-denied',
        'images':selected[::-1]},expect=409)
    assert reversed_result['code']=='CONTEXT_CONFLICT'
    assert call('POST',groups,author,freeze_request)==frozen
    print('HR_MQ_ORIGINAL_ORDER_GROUP_REAL_HTTP_REPLAY_AND_REORDER_DENIED_OK',flush=True)
    target={k:confirmed[k] for k in ('draftId','revision','groupId','groupHash','submissionId','confirmationId')}
    channel=dest+'/rights/trade-case-group'
    reviewed=channel+'/preview-handoffs/'+confirmed['internalReviewRef']
    call('GET',root,officer,expect=403)
    call('GET',reviewed,officer,expect=403)
    shown=call('GET',reviewed,reviewer);assert shown['orderedPreviewSha256']==previews and not shown['publishable']
    for pos,h in enumerate(previews,1):
        status,png=raw('GET',reviewed+'/images/'+str(pos),reviewer)
        assert status==200 and hashlib.sha256(png).hexdigest()==h
    typed={'expectedBindingVersion':1,'target':target}
    needs=call('POST',channel+'/inspect',reviewer,typed)
    expires=int(time.time())+900
    parts=[]
    for pos,h in enumerate(needs['partHashes']):
        right=call('POST',channel+'/parts',reviewer,{**typed,'requestId':f'hr-group-mq-part-{pos}',
            'position':pos,'partHash':h,'purpose':'TRADE_COMPLETED_CASE','evidenceVerified':True,
            'evidenceRef':f'hr-group-mq-confirmed-{pos}','expiresAtEpochSecond':expires})
        assert right['status']=='RIGHT_RECORDED'
        parts.append(right['rightId'])
    # 只在全部用权已记且准备最终决定时重查 Listing；30 秒原窗口不人为延长。
    source=call('POST',group+'/source-proof',author,{**{k:target[k] for k in ('revision','groupHash','submissionId','confirmationId')},
        'requestId':'hr-group-mq-fresh-completion','confirmRefresh':True})
    cmd={'expectedBindingVersion':1,'requestId':'hr-group-mq-independent-final','groupHash':target['groupHash'],
        'contentDigest':c,'orderedPreviewSha256':previews,'sourceProofId':source['proofId'],'bodyRightId':parts[0],
        'firstImageRightId':parts[1],'secondImageRightId':parts[2],'confirmDeidentifiedCombination':True}
    call('POST',reviewed+'/final-decision',reviewer,{**cmd,'orderedPreviewSha256':list(reversed(previews))},expect=403)
    decision=call('POST',reviewed+'/final-decision',reviewer,cmd)
    assert decision['status']=='APPROVED_INTERNAL' and not decision['publishable']
    accept={**typed,'requestId':'hr-group-mq-original-key','decisionId':decision['decisionId'],'confirmFirstSend':True}
    post=dest+'/trade-cases/group-enqueue'
    call('POST',post,reviewer,accept,expect=403)
    sent=call('POST',post,officer,accept)
    read='/marketing/publication/trade-cases/'+draft['draftId']+'/revisions/1/queue-receipt'
    prior=call('GET',read,officer)
    assert sent['status']=='ENQUEUED' and not sent['externalPublished'] and sent['queueMessageKey']==prior['queueMessageKey']
    assert call('POST',post,officer,accept)==sent and call('GET',read,officer)==prior
    return {'draftId':draft['draftId'],'receiptId':prior['receiptId'],'messageKey':prior['queueMessageKey'],'status':prior['status'],
        'deadline':prior['originalDeadline'],'decision':decision['decisionId'],'department':str(dept),'read':read,'post':post,'input':accept,
        **({'siteRightIds':parts} if trade_void else {}),
        'groupRef':{k:target[k] for k in ('draftId','revision','groupId','groupHash','confirmationId')},
        'orderedImages':[{'position':p,'assetId':x['imageUuid'],'version':x['imageVersion'],'contentHash':x['imageHash'],
                          'previewSha256':x['previewSha256']} for p,x in enumerate(selected,1)]}

def check(call,login,data,station,receiver,old,outsider):
    found={x['input']['originalMessageKey']:x['input'] for x in station['stationResources'] if x['kind']=='CASE_MQ_ORIGINAL_READ_ONLY'}
    original={x['messageKey']:x for x in data['internal_case_mq']}
    assert set(found)==set(original) and len(found)==2
    for k,actual in found.items():
        o=original[k]
        assert actual=={'originalMessageKey':k,'originalReceiptId':o['receiptId'],'originalDeadline':o['deadline'],
                        'status':o['status'],'externalPublished':False}
        # 只能从已经完成的这版读，知道原链接也不能借原部门办理，原部门真实本人读回原记录。
        for wrong in (receiver,old,outsider):
            call('GET',o['read'],wrong,expect=403)
            call('POST',o['post'],wrong,o['input'],expect=403)
        replay=call('GET',o['read'],login('pilot-case-mq-operator'))
        assert replay['queueMessageKey']==k and replay['receiptId']==o['receiptId'] and replay['status']==o['status']
        assert replay['originalDeadline']==o['deadline']
    print('HR_MQ_COMPLETE_CURRENT_RECEIVER_ONLY_ORIGINAL_ACK_AND_UNKNOWN_NO_DEPT_OPERATION_OK',flush=True)
