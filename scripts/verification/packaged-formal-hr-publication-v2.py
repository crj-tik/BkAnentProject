"""隔离正式双案：原站内申请、确切部门及独占 Broker；不写测试业务台账。"""
import http.client
import json
import uuid
from datetime import datetime, timezone

KINDS=('unqueued','enqueued','claimed','notSent','unknown')
DEPT_NAME='pilot-hr-v2-operator-'
OUTPUT='hr-v2-original-queue.json'

def queue(port,uri,token,expected):
    conn=http.client.HTTPConnection('127.0.0.1',int(port),timeout=24)
    try:
        conn.request('PUT',uri,b'{"confirm":true}',
                     {'Authorization':'Bearer '+token,'Content-Type':'application/json'})
        answer=conn.getresponse()
        data=json.loads(answer.read())
        assert answer.status==expected,('V2 原队列 HTTP',answer.status,data.get('code'))
        return data
    finally:
        conn.close()

def seed(w,port,call,login,old,path,session,draft):
    controls=(w/'hr-v2-department-targets').read_text().splitlines()
    assert len(controls)==len(KINDS)
    result={}
    for index,(line,kind) in enumerate(zip(controls,KINDS)):
        dept,user,ref=line.split()
        assert (int(dept),int(user))==(901+index,240+index)
        ref=str(uuid.UUID(ref))
        actor=login(DEPT_NAME+str(index))
        target='/marketing/publication/channels/'+dept+'/v2-application-targets/'+ref+'/confirmation'
        call('PUT',target,old,{'confirm':True},expect=403)
        assert call('PUT',target,actor,{'confirm':True})['targetRef']==ref
        body={'sessionId':session,'requestId':'hr-v2-original-'+kind,'type':'APPLY_PUBLICATION',
              'draft':draft,'channel':'XIAOHONGSHU','targetRef':ref}
        got=call('POST',path,old,body)
        assert got['status']=='APPROVED' and call('POST',path,old,body)==got
        assert got['publicationApplication']['state']=='ACCEPTED'
        a=got['publicationApplication']['accepted']
        assert a['applicantUserId']=='103' and a['draft']==draft and a['targetRef']==ref
        assert (a['targetEvidence']['department'],a['targetEvidence']['confirmedBy'])==(int(dept),int(user))
        uri='/marketing/publication/v2/applications/'+str(uuid.UUID(a['applicationId']))+'/queue-confirmations/'+str(uuid.uuid4())
        queue(port,uri,old,403)
        queue(port,uri,login(DEPT_NAME+str((index+1)%len(KINDS))),403)
        result[kind]={'application':a,'route':uri,'index':index}
    assert len({x['application']['applicationId'] for x in result.values()})==len(KINDS)
    (w/OUTPUT).write_text(json.dumps(result))
    print('HR_V2_PUBLICATION_NATIVE_REAL_FIVE_DISTINCT_ORIGINAL_ACCEPTED_APPLICATIONS_NO_QUEUE_ROLE_INHERITANCE_OK',flush=True)

def dispatch(w,port,login,kind):
    data=json.loads((w/OUTPUT).read_text())
    item=data[kind]
    assert 'receipt' not in item and kind!='unqueued'
    operator=login(DEPT_NAME+str(item['index']))
    code={'enqueued':'ENQUEUED','claimed':'QUEUE_OUTCOME_UNKNOWN','notSent':'NOT_SENT',
          'unknown':'QUEUE_OUTCOME_UNKNOWN'}[kind]
    response=queue(port,item['route'],operator,200 if kind=='enqueued' else 409)
    receipt=response['data']
    assert receipt['status']==code and receipt['applicationId']==item['application']['applicationId']
    assert receipt['externalPublished'] is False and bool(receipt['brokerAck'])==(kind=='enqueued')
    assert queue(port,item['route'],operator,200 if kind=='enqueued' else 409)==response
    wrong=item['route'].rsplit('/',1)[0]+'/'+str(uuid.uuid4())
    assert queue(port,wrong,operator,409).get('code')=='CONTEXT_CONFLICT'
    item['receipt']=receipt
    (w/OUTPUT).write_text(json.dumps(data))

def check(w,port,call,login,root,v,viewer,predecessor,outsider,reviewer,phase):
    records=json.loads((w/OUTPUT).read_text())
    uri=root+str(v)+'/participant-list?handoff=hr&view=work'
    response=call('GET',uri,viewer)
    assert response['state']=='COMPLETE'
    links=[r for r in response['stationResources'] if r['kind']=='V2_PUBLICATION_ORIGINAL_READ_ONLY']
    assert len(links)==4 and {r['itemRef'] for r in links}=={
        i['itemRef'] for i in response['items'] if i['family']=='MARKETING_CONFIRM'}
    expected={'unqueued':'ACCEPTED','claimed':'CLAIMED','notSent':'NOT_SENT','unknown':'OUTCOME_UNKNOWN'}
    by_state={r['input']['status']:r for r in links}
    assert set(by_state)==set(expected.values())
    for label,status in expected.items():
        link=by_state[status]
        assert link['href']==uri
        item=link['input']
        base={'status':status,'currentHandlerIsCaller':True,'externalPublished':False}
        if label!='unqueued':
            original=records[label]['receipt']
            deadline={k:int(s) for k,s in (line.split() for line in (w/'hr-v2-queue-deadlines').read_text().splitlines())}
            until=datetime.fromisoformat(item['originalDeadline'].replace('Z','+00:00'))
            epoch=datetime(1970,1,1,tzinfo=timezone.utc)
            interval=until-epoch
            assert ((interval.days*86400+interval.seconds)*1000+interval.microseconds//1000
                     ==deadline[original['messageKey']])
            base.update(originalMessageKey=original['messageKey'],originalReceiptId=original['receiptId'],
                        originalDeadline=item['originalDeadline'])
        assert item==base,('原状态投影结构',status,sorted(item))
    for other in (predecessor,outsider,reviewer,login(DEPT_NAME+'1')):
        call('GET',uri,other,expect=403)
    for label,entry in records.items():
        queue(port,entry['route'],viewer,403)
        if label=='unqueued':
            continue # 核查本人不可用，不调用部门入口领取未入队件。
        receipt=queue(port,entry['route'],login(DEPT_NAME+str(entry['index'])),200 if label=='enqueued' else 409)
        assert receipt['data']==entry['receipt']
    print('HR_V2_PUBLICATION_NATIVE_'+phase.upper().replace('-','_')+
          '_EXACT_READ_ONLY_FOUR_STATION_ITEMS_ORIGINAL_OWNER_AND_DEPARTMENT_RECEIPTS_OK',flush=True)
