"""真网关成交案例验收；这里只创作了隔离账户合法的、确切成交素材。"""
import hashlib
import json
import time
import uuid

assert (w/'hr-completed-trade-void').read_text().strip()=='ISOLATED_COMPLETED_TRADE_VOID_ONLY'
assert phase in ('trade-void-warm','trade-void-cold')
admin=login('pilot-admin')
reviewer=login('pilot-trade-void-review')
old=login('pilot-agent')
author_review=login('pilot-case-mq-review')
officer=login('pilot-case-mq-operator')
original_reviewer=login('pilot-transfer-review')
outsider=login('pilot-buyer')
root='/marketing/publication/v2/applications/'
notice_scene='MARKETING_TRADE_CASE_VOID'
notice_title='已展示成交案例的原交易已作废'
notice_body='原交易已确认作废。原站内展示和历史记录仍保留，不得新增成功案例。'
saved=w/'completed-trade-void-witness.json'

def inbox(token):
    return [n for n in call('GET','/notifications?channel=STATION',token)
            if n.get('sceneCode')==notice_scene]

def image_checks(uri,view,token,original):
    assert view['status'] in ('VISIBLE','PARTIALLY_WITHDRAWN')
    found={m['assetId']:m for m in view['images']}
    for expected in original:
        key=expected['assetId']
        status,png=raw('GET',uri+'/'+view['displayId']+'/images/'+key,token)
        if key not in found:
            assert status==404
            continue
        seen=found[key]
        assert seen=={k:expected[k] for k in ('assetId','version','contentHash')}|{'displayHash':expected['previewSha256']}
        assert status==200 and png.startswith(b'\x89PNG\r\n\x1a\n') and hashlib.sha256(png).hexdigest()==seen['displayHash']

def blocked(s,after_right_revoke=False):
    ready=call('GET',s['pending_uri'],officer)
    assert ready['applicationId']==s['pending']['decision'] and ready['status']=='NOT_DISPLAYED'
    assert ready['canConfirm'] is False and ready.get('displayId') is None and ready.get('title') is None
    assert ready.get('body') is None and ready['images']==[]
    assert call('PUT',s['pending_put'],officer,{'confirm':True},expect=409)['code']=='CONTEXT_CONFLICT'
    # 第二项真终审但从未有占用；不是对原 ACK 换键再造一笔。
    assert call('POST',s['pending']['post'],officer,s['pending']['input'],expect=409)['code']=='CONTEXT_CONFLICT'
    no_source=call('POST','/marketing/drafts/v2/trade',old,
        {'requestId':'trade-void-no-new-success-case','expectedRevision':0,'candidate':s['trade']['candidate']},expect=403)
    assert no_source['code']=='FORBIDDEN'
    draft_uri='/marketing/drafts/v2/trade/'+s['trade']['id']
    before=call('GET',draft_uri,old)
    assert before['status']=='DRAFT' and before['revision']==1
    refused=call('POST',draft_uri+'/reviews',old,{'requestId':'trade-void-no-new-review','revision':before['revision'],
        'contentDigest':before['contentDigest']},expect=403)
    assert refused['code']=='FORBIDDEN' and call('GET',draft_uri,old)==before
    assert call('GET',s['original']['read'],officer)==s['original_receipt']
    if after_right_revoke:
        # 右边真实撤权后，不借旧请求越过原投递权限；原部门只读凭证始终不变。
        call('POST',s['original']['post'],officer,s['original']['input'],expect=403)
    else:
        assert call('POST',s['original']['post'],officer,s['original']['input'])==s['original_sent']
    assert call('GET',s['trade']['completion_path'],original_reviewer)==s['trade']['completion']

if phase=='trade-void-warm':
    for user in (103,105):
        call('POST','/auth/authorization/organizations/881/members',admin,{'userId':user,'primary':True})
    time.sleep(1.05)
    buyer_name='作废联验合成买方'
    buyer=call('POST','/customers',old,{'profileType':'CUSTOMER','name':buyer_name,'mobile':'00000000069'})
    attestation=call('POST',f"/customers/{buyer['id']}/identity-attestation",old,
        {'documentName':buyer_name,'documentNumber':synthetic_document(96),'originalChecked':True})
    assert attestation['status']=='DOCUMENT_CHECK_RECORDED'
    trade=seed_completed_trade(old,int(buyer['id']))
    original,pending=mq_probe['seed'](w,call,raw,login,old,trade)
    assert original['status']=='ENQUEUED' and 'messageKey' not in pending
    uri=root+original['decision']+'/site-display'
    cmd=uri+'-confirmations/'+str(uuid.uuid4())
    pending_uri=root+pending['decision']+'/site-display'
    pending_put=pending_uri+'-confirmations/'+str(uuid.uuid4())
    assert call('GET',pending_uri,officer)['canConfirm'] is True
    assert call('GET',uri,officer)['status']=='NOT_DISPLAYED'
    call('PUT',cmd,author_review,{'confirm':True},expect=403)
    call('PUT',cmd,old,{'confirm':True},expect=403)
    call('GET',uri,outsider,expect=403)
    view=call('PUT',cmd,officer,{'confirm':True})
    assert view['status']=='VISIBLE' and view['applicationId']==original['decision'] and len(view['images'])==2
    assert call('GET',uri,old)==view and call('GET',uri,officer)==view
    assert all(p not in (view['title']+' '+view['body']) for p in (buyer_name,'合成原成交卖方','00000000069','00000000078'))
    image_checks(uri,view,officer,original['orderedImages'])
    print('TRADE_VOID_NATIVE_REAL_DEIDENTIFIED_GROUP_DISPLAY_AND_EXISTING_RIGHTS_OK',flush=True)
    cancel=trade['completion_path']+'/'+trade['completion_id']+'/void'
    read=call('GET',cancel,admin)
    assert read['status']=='NOT_PROPOSED'
    call('GET',cancel,outsider,expect=403)
    call('GET',trade['completion_path']+'/'+str(uuid.uuid4())+'/void',reviewer,expect=403)
    begin={'requestId':'case-void-real-admin','completionDigest':read['completionDigest'],'reason':'合成真实作废原因'}
    call('POST',cancel,reviewer,begin,expect=403)
    proposed=call('POST',cancel,admin,begin)
    assert proposed['status']=='PENDING_REVIEW'
    review=call('GET',cancel,reviewer)
    assert review['status']=='PENDING_REVIEW' and review['proposalId']==proposed['proposalId'] and review['proposalDigest']==proposed['proposalDigest'] and review['completionDigest']==read['completionDigest'] and review['reason']==begin['reason'] and review['canConfirm'] and not review['effectApplied']
    assert call('GET',pending_uri,officer)['canConfirm'] is True and call('GET',uri,old)==view and not inbox(officer)
    confirm=cancel+'/'+review['proposalId']+'/confirm'
    approve={'requestId':'case-void-real-independent','completionDigest':review['completionDigest'],'proposalDigest':review['proposalDigest']}
    call('POST',confirm,admin,approve,expect=403)
    call('POST',confirm,outsider,approve,expect=403)
    call('POST',confirm,reviewer,{**approve,'proposalDigest':'0'*64},expect=409)
    final=call('POST',confirm,reviewer,approve)
    assert final['status']=='VOID_CONFIRMED' and call('POST',confirm,reviewer,approve)==final
    assert call('POST',cancel,admin,begin)==proposed and call('GET',cancel,reviewer)['status']=='VOID_CONFIRMED' and call('GET',cancel,reviewer)['effectApplied']
    print('TRADE_VOID_NATIVE_REAL_ADMIN_REQUEST_ONLY_AND_DISTINCT_REVIEWER_ACTUAL_CONFIRM_OK',flush=True)
    original_receipt=call('GET',original['read'],officer)
    original_sent=call('POST',original['post'],officer,original['input'])
    assert original_sent['status']=='ENQUEUED' and original_sent['receiptId']==original_receipt['receiptId']
    assert original_sent['queueMessageKey']==original_receipt['queueMessageKey'] and not original_receipt['externalPublished']
    state={'trade':trade,'original':original,'pending':pending,'pending_uri':pending_uri,'pending_put':pending_put,'cancel':cancel,
           'confirm':confirm,'begin':begin,'approve':approve,'proposed':proposed,'final':final,'uri':uri,'command':cmd,
           'view':view,'original_receipt':original_receipt,'original_sent':original_sent}
    blocked(state)
    assert call('GET',uri,officer)==view and call('PUT',cmd,officer,{'confirm':True})==view
    call('PUT',uri+'-confirmations/'+str(uuid.uuid4()),officer,{'confirm':True},expect=409)
    image_checks(uri,view,old,original['orderedImages'])
    until=time.monotonic()+30
    records=[]
    while time.monotonic()<until:
        records=inbox(officer)
        if records:break
        time.sleep(.3)
    exact_notice=(len(records)==1 and records[0].get('title')==notice_title and records[0].get('content')==notice_body
        and str(records[0].get('recipientUserId'))=='228' and records[0].get('channel')=='STATION')
    assert exact_notice,('原站内通知不符',len(records),
        len(records)==1 and records[0].get('title')==notice_title,
        len(records)==1 and records[0].get('content')==notice_body,
        len(records)==1 and str(records[0].get('recipientUserId'))=='228')
    assert not inbox(old) and not inbox(outsider)
    state['notice']=records[0]['id']
    print('TRADE_VOID_NATIVE_BLOCKS_FRESH_SOURCE_AND_QUEUE_BUT_EXACT_PNG_AND_ONLY_PUBLISHER_NOTICE_OK',flush=True)
    # 另一项真实动作：原独审独立撤回第一图许可；这不改作废的唯一通知、原队列或第二图。
    endpoint='/marketing/publication/channels/892/rights/trade-case-group/parts/'+original['siteRightIds'][1]+'/revoke'
    call('POST',endpoint,author_review,{'expectedBindingVersion':1,'confirmRevoke':True})
    partial=call('GET',uri,officer)
    assert partial=={**view,'status':'PARTIALLY_WITHDRAWN','images':[view['images'][1]]}
    image_checks(uri,partial,officer,original['orderedImages'])
    assert [n['id'] for n in inbox(officer)]==[state['notice']]
    state['partial']=partial
    saved.write_text(json.dumps(state),encoding='utf-8')
    print('TRADE_VOID_NATIVE_INDEPENDENT_RIGHT_REVOKE_ONLY_REMOVES_EXACT_FIRST_PNG_OK',flush=True)
else:
    state=json.loads(saved.read_text(encoding='utf-8'))
    cold_void=call('GET',state['cancel'],reviewer)
    assert cold_void['status']=='VOID_CONFIRMED' and cold_void['effectApplied'] and cold_void['reason']==state['begin']['reason']
    assert call('POST',state['confirm'],reviewer,state['approve'])==state['final']
    assert call('POST',state['cancel'],admin,state['begin'])==state['proposed']
    blocked(state,after_right_revoke=True)
    current=call('GET',state['uri'],officer)
    assert current==state['partial'] and call('PUT',state['command'],officer,{'confirm':True})==current
    image_checks(state['uri'],current,old,state['original']['orderedImages'])
    assert [n['id'] for n in inbox(officer)]==[state['notice']]
    assert not inbox(old) and not inbox(outsider)
    print('TRADE_VOID_NATIVE_COLD_ORIGINAL_CONFIRMATION_RECEIPTS_NOTICE_AND_AUTHORIZED_PNG_OK',flush=True)
