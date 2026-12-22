"""只由现有回环验收装载。衍生提示不进入经纪人的原 Agent 会话。"""
import http.client
import json
import re
from urllib.parse import urlencode

EVENT='supervisor.derivative.refresh_required'
NOTE='隔离申请被拒的精确理由，不能进入任何流'
DRAFT='隔离私人工作稿正文，不能进入任何流'
RETURN='隔离站内退回意见，不进入会话流'

def connect(path,token,*,accept=None,after=None,body=None):
    conn=http.client.HTTPConnection('127.0.0.1',int(port),timeout=16)
    headers={'Authorization':'Bearer '+token}
    if accept:headers['Accept']=accept
    if after:headers['Last-Event-ID']=after
    if body is not None:headers['Content-Type']='application/json'
    conn.request('POST' if body is not None else 'GET',path,
                 body=json.dumps(body,ensure_ascii=False).encode() if body is not None else None,headers=headers)
    return conn,conn.getresponse()

def signal(path,token,after=None,status=200):
    conn,rsp=connect(path,token,accept='text/event-stream',after=after)
    try:
        content=rsp.read()
        assert rsp.status==status,('衍生提示状态',rsp.status,status)
        if status==200:
            assert rsp.getheader('Content-Type','').startswith('text/event-stream')
            assert 'no-store' in rsp.getheader('Cache-Control','')
            m=re.fullmatch(rb'event: supervisor\.derivative\.refresh_required\nid: ([a-f0-9]{64})\ndata: \{"version":1}\n\n',content)
            assert m is not None,'衍生提示只允许无内容确切事件'
            return m[1].decode('ascii')
        if status==204:assert not content
    finally:
        conn.close()

def before(requests,source,app,old,grantee):
    pending=requests+'/sources/'+source+'/pending'
    path=requests+'/'+app
    mark=signal(pending,old)
    mine=signal(path,grantee)
    assert mark!=mine
    signal(pending,grantee,mark,status=403)
    return {'old':mark,'mine':mine}

def reject_and_resubmit(requests,data,old,receiver,grantee,outsider):
    pending=requests+'/sources/'+data['direct_source']+'/pending'
    app=requests+'/'+data['direct_pending']
    seed=data['studio_domain_original']
    # 正式生效后，旧待办游标也没有读取或办理权。
    signal(pending,old,seed['old'],status=403)
    signal(pending,outsider,seed['old'],status=403)
    start=signal(pending,receiver)
    signal(pending,receiver,start,status=204)
    assert signal(app,grantee,seed['mine'],status=204) is None
    call('PUT',app+'/decision',receiver,{'decision':'REJECT','reason':'  '},expect=400)
    reject={'decision':'REJECT','reason':NOTE}
    call('PUT',app+'/decision',old,reject,expect=403)
    rejection=call('PUT',app+'/decision',receiver,reject)
    assert rejection['decision']['decidedByUserId']=='105' and 'grant' not in rejection
    assert signal(app,grantee,seed['mine'])!=seed['mine']
    mid=signal(pending,receiver,start)
    original=call('GET',app,grantee)
    assert original['outcome']['decision']['answer']['reason']==NOTE
    original_app=original['application']
    assert (original_app['sourceImageUuid'],original_app['sourceRevision'],original_app['sourceHash'],original['sourcePublicationRef'])==(
        data['direct_source'],1,data['direct_sha'],data['direct_pub'])
    manager_view=call('GET',app,receiver)
    assert 'reason' not in manager_view['outcome']['decision']['answer'] and 'sourcePublicationRef' not in manager_view
    call('GET',app,outsider,expect=403)
    assert call('GET',pending,receiver)==[]
    linked={'sourceImageUuid':original_app['sourceImageUuid'],'sourcePublicationRef':original['sourcePublicationRef'],
            'requestedUse':'原店内部培训','expectedSourceVersion':original_app['sourceRevision'],
            'expectedSourceHash':original_app['sourceHash'],
            'previousDecisionId':original['outcome']['decision']['decisionId']}
    call('PUT',requests+'/requests/studio-domain-wrong-version/exact',grantee,
         {**linked,'expectedSourceVersion':linked['expectedSourceVersion']+1},expect=409)
    submitted=call('PUT',requests+'/requests/studio-domain-linked/exact',grantee,linked)
    assert submitted['previousDecisionId']==linked['previousDecisionId'] and submitted['applicationId']!=data['direct_pending']
    assert 'sourcePublicationRef' not in submitted
    data['studio_domain_original_ref']=linked['sourcePublicationRef']
    assert signal(pending,receiver,mid)!=mid
    assert call('PUT',app+'/decision',receiver,reject)==rejection
    call('PUT',app+'/decision',receiver,{'decision':'APPROVE'},expect=409)
    only,=call('GET',pending,receiver)
    assert only==submitted
    assert call('GET',requests+'/'+submitted['applicationId'],grantee).get('outcome') is None
    data['studio_domain_new_application']=submitted['applicationId']
    data['studio_domain_rejection']=rejection
    print('STUDIO_DOMAIN_NATIVE_REAL_CURRENT_MANAGER_REJECT_RELINK_REPLAY_SCOPE_OK',flush=True)

def after(requests,data,old,receiver,grantee,cold=False):
    pending=requests+'/sources/'+data['direct_source']+'/pending'
    reason=requests+'/'+data['direct_pending']
    target=requests+'/'+data['studio_domain_new_application']
    assert call('GET',pending,receiver)==[]
    old_view=call('GET',reason,grantee)
    assert old_view['outcome']==data['studio_domain_rejection'] and old_view['sourcePublicationRef']==data['studio_domain_original_ref']
    manager_view=call('GET',reason,receiver)
    assert 'reason' not in manager_view['outcome']['decision']['answer'] and 'sourcePublicationRef' not in manager_view
    new_view=call('GET',target,grantee)
    assert new_view['outcome']==data['direct_proof']['approved'] and 'sourcePublicationRef' not in new_view
    if cold:
        for path,user,cursor in ((pending,receiver,'manager'),(reason,grantee,'rejected'),(target,grantee,'approved')):
            signal(path,user,data['studio_domain_cursors'][cursor],status=204)
        signal(pending,old,data['studio_domain_original']['old'],status=403)
        print('STUDIO_DOMAIN_NATIVE_COLD_EXACT_PRIVATE_HINTS_AND_ORIGINAL_DECISIONS_OK',flush=True)
        print('STUDIO_DOMAIN_NATIVE_APPLICANT_ORIGINAL_B_REFERENCE_RELINK_ONLY_OK',flush=True)
    else:
        data['studio_domain_cursors']={'manager':signal(pending,receiver),'rejected':signal(reason,grantee),
                                        'approved':signal(target,grantee)}

def stream_event(path,token,kind,after=None,status=200):
    conn,rsp=connect(path,token,accept='text/event-stream',after=after)
    try:
        assert rsp.status==status,('Supervisor 原流 HTTP 状态',rsp.status,status)
        if status!=200:return
        assert rsp.getheader('Content-Type','').startswith('text/event-stream')
        seen={}
        for _ in range(48):
            line=rsp.readline(32768)
            assert line,'未接到本次只读会话事件'
            line=line.decode().strip()
            if not line:
                if 'event' not in seen:continue
                name=seen['event']
                if name=='heartbeat':seen={};continue
                assert name==kind,('会话游标后事件不符',name,kind)
                obj=json.loads(seen['data'])
                assert obj['eventType']==kind and obj['eventId']==seen['id']
                assert obj.get('content') is None
                assert set(obj['metadata'])<={'status','approvalId','phase','terminal','visibility'}
                assert DRAFT not in seen['data'] and RETURN not in seen['data'] and NOTE not in seen['data']
                return obj
            if ':' in line:
                k,v=line.split(':',1);seen[k]=v.strip()
        raise AssertionError('未读到确切会话事件')
    finally:
        conn.close()

def agent_review(listing,owner,outsider,phase):
    run='formal-studio-domain-run'; session='formal-studio-domain-session'
    path='/agent/supervisor/marketing-draft-runs/'+run
    commands=path+'/commands'
    flow='/agent/supervisor/stream?'+urlencode({'sessionId':session,'taskId':run})
    base={'sessionId':session}
    recover={**base,'requestId':'domain-studio-return','type':'RECOVER'}
    witness=w/'studio-domain-agent.json'
    if phase=='resume':
        saved=call('POST',commands,owner,{**base,'requestId':'domain-studio-save','type':'SAVE','title':'隔离工作台原稿','body':DRAFT,
                   'listingRef':{'sourceSystem':'legacy-local','sourceId':str(listing)}})
        assert saved['status']=='SAVED'
        saved_event=stream_event(flow,owner,'supervisor.draft.saved')
        pending=call('POST',commands,owner,{**base,'requestId':'domain-studio-submit','type':'SUBMIT',
                    'draft':saved['draft']['ref'],'selectedAssets':[]})
        assert pending['status']=='WAITING_HUMAN'
        queue='/agent/studio/v1/marketing-draft-approvals'
        assert any(x['approvalId']==pending['approvalId'] for x in call('GET',queue,owner)['items'])
        item=call('GET',queue+'/'+pending['approvalId'],owner)
        call('GET',queue+'/'+pending['approvalId'],outsider,expect=404)
        waiting=stream_event(flow,owner,'supervisor.draft.waiting_human',saved_event['eventId'])
        assert waiting['terminal'] is False and waiting['metadata']['approvalId']==pending['approvalId']
        stream_event(flow,outsider,'',waiting['eventId'],403)
        rejected={**base,'requestId':recover['requestId'],'type':'DECIDE','decision':'RETURN_FOR_CHANGES',
                  'approvalId':pending['approvalId'],'subject':item['subject'],'answers':{'reason':RETURN}}
        conn,rsp=connect(commands,owner,body=rejected)
        try:assert rsp.status==200
        finally:conn.close() # 首个真实决定回包不读，随后按原业务键恢复。
        result=call('POST',commands,owner,recover)
        assert result['status']=='FAILED' and result['failure']=={'code':'DRAFT_RETURNED','returnReason':RETURN}
        assert call('POST',commands,owner,rejected)==result
        assert not any(x['approvalId']==pending['approvalId'] for x in call('GET',queue,owner)['items'])
        failure=stream_event(flow,owner,'supervisor.draft.failed',waiting['eventId'])
        assert failure['terminal'] is True and failure['metadata']['status']=='FAILED'
        assert 'approvalId' not in failure['metadata']
        assert failure['sequence']>waiting['sequence']
        witness.write_text(json.dumps({'cursor':waiting['eventId'],'event':failure,'result':result,'original':rejected}))
        print('STUDIO_DOMAIN_NATIVE_AGENT_WAIT_FAILURE_AND_SAME_KEY_RECOVERY_OK',flush=True)
    else:
        assert phase=='cold'
        data=json.loads(witness.read_text())
        assert call('POST',commands,owner,recover)==data['result']
        assert call('POST',commands,owner,data['original'])==data['result']
        assert stream_event(flow,owner,'supervisor.draft.failed',data['cursor'])==data['event']
        print('STUDIO_DOMAIN_NATIVE_AGENT_COLD_AUTHORIZED_EXACT_SSE_REPLAY_OK',flush=True)
