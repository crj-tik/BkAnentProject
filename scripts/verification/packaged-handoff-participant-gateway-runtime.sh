#!/usr/bin/env bash
# 原生单栈验证签名 GET；正例仅为合成的封存形状，不冒充产品自动触发。
verify_handoff_participant_gateway() {
    local ref=00000000-0000-0032-0000-000000000067
    local duty=00000000-0000-0032-0000-000000000069
    local old=00000000-0000-0032-0000-00000000006a
    local opaque=00000000-0000-4000-8000-000000002760
    local event=00000000-0000-4000-8000-000000002761
    local before after
    sale_mysql_root bk_auth <<SQL
INSERT IGNORE INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE permission_code='customer.inquiry.read.own';
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
 VALUES (881,'HOF_OLD','合成原店','STORE',50,55),(882,'HOF_NEW','合成新店','STORE',50,56);
UPDATE auth_org_membership SET status='ENDED',valid_until=CURRENT_TIMESTAMP(6) WHERE user_id IN (103,105);
INSERT INTO auth_org_membership(id,user_id,org_id,is_primary,status,valid_from,valid_until) VALUES
 (1881,103,881,1,'ENDED',TIMESTAMPADD(HOUR,-3,CURRENT_TIMESTAMP(6)),TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP(6))),
 (1882,103,882,1,'ACTIVE',TIMESTAMPADD(HOUR,-1,CURRENT_TIMESTAMP(6)),NULL),
 (1883,105,881,1,'ACTIVE',TIMESTAMPADD(HOUR,-3,CURRENT_TIMESTAMP(6)),NULL);
INSERT INTO auth_work_store_membership_event
 (membership_id,event_slot,action_code,user_id,company_id,store_org_id,store_business_id,store_org_revision,valid_from,planned_until,event_at,operator_user_id,auth_event_id)
 SELECT id,'OPEN','ADD_EFFECTIVE',user_id,50,881,55,1,valid_from,NULL,valid_from,101,'handoff-synthetic-open'
 FROM auth_org_membership WHERE id=1881;
INSERT INTO auth_work_store_membership_event
 (membership_id,event_slot,action_code,user_id,company_id,store_org_id,store_business_id,store_org_revision,valid_from,planned_until,event_at,operator_user_id,auth_event_id)
 SELECT id,'CLOSE','MOVE_OUT',user_id,50,881,55,1,valid_from,NULL,valid_until,101,'$event'
 FROM auth_org_membership WHERE id=1881;
INSERT INTO auth_work_store_membership_event
 (membership_id,event_slot,action_code,user_id,company_id,store_org_id,store_business_id,store_org_revision,valid_from,planned_until,event_at,operator_user_id,auth_event_id)
 SELECT id,'OPEN','MOVE_IN',user_id,50,882,56,1,valid_from,NULL,valid_from,101,'$event'
 FROM auth_org_membership WHERE id=1882;
SQL
    sale_mysql_root bk_marketing <<SQL
SET @feed_day=DATE_FORMAT(CONVERT_TZ(UTC_TIMESTAMP(),'+00:00','+08:00'),'%Y-%m-%d');
SET @payload=CONCAT(REPEAT('b',64),':',REPEAT('c',64));
SET @cut=REPEAT('a',64);
SET @scope=REPEAT('d',64);
SET @projection=SHA2(CONCAT_WS(CHAR(10),'CUSTOMER_OPEN_INQUIRY_MOVE_CASE_PARTIAL_V2','$opaque','$event',@scope,'$ref',81,1,1,1,50,103,105,881,1881,1,55,@feed_day,@cut,@payload),256);
INSERT INTO marketing_handoff_evidence VALUES
 ('ASSIGNMENT','$ref',1,50,103,105,403,101,'handoff-move:$event:1',CURRENT_TIMESTAMP(6),TIMESTAMPADD(HOUR,3,CURRENT_TIMESTAMP(6)),CURRENT_TIMESTAMP(6),0),
 ('DUTY','$duty',1,50,0,105,403,101,'handoff-duty:$event',CURRENT_TIMESTAMP(6),TIMESTAMPADD(HOUR,3,CURRENT_TIMESTAMP(6)),CURRENT_TIMESTAMP(6),0);
-- 验收专用 2750 绑定；不是实际管理员的业务操作，也不要求未来接手前人工审核。
INSERT INTO marketing_handoff_move_case VALUES
 ('$event','$opaque',50,103,881,1881,105,'ASSIGNMENT','$ref',1,'DUTY','$duty',1,101,101,@scope,CURRENT_TIMESTAMP(6));
INSERT INTO marketing_handoff_joint_cut VALUES
 ('$ref',81,1,'{}','{}',@cut,CURRENT_TIMESTAMP(6)),
 ('$old',81,1,'{}','{}',REPEAT('f',64),TIMESTAMPADD(DAY,-30,CURRENT_TIMESTAMP(6)));
INSERT INTO marketing_handoff_participant_cut VALUES
 ('$ref',81,1,1,1,50,103,105,881,1881,1,55,@feed_day,@cut,REPEAT('d',64),@projection,@payload,CURRENT_TIMESTAMP(6));
SQL
    handoff_http() {
        python3 - "$gwport" "$w/pass" "$1" "$opaque" "$ref" "$old" "$marketingport" <<'PY'
import json, sys, time
from pathlib import Path
from urllib import request, error
port, secret, phase, case, slot, old, marketing = sys.argv[1:]
client = request.build_opener(request.ProxyHandler({}))
def hit(path, token=None, body=None, method=None, direct=False):
    headers = {}
    if token: headers['Authorization'] = 'Bearer ' + token
    if body is not None: headers['Content-Type'] = 'application/json'
    req = request.Request('http://127.0.0.1:'+(marketing if direct else port)+path,
                          None if body is None else json.dumps(body).encode(), headers, method=method)
    try:
        with client.open(req, timeout=12) as resp:
            return resp.status, json.load(resp), resp.headers
    except error.HTTPError as exc:
        try: value = json.load(exc)
        except ValueError: value = {}
        return exc.code, value, exc.headers

def login(user):
    code, obj, _ = hit('/auth/login',body={'username':user,'password':Path(secret).read_text().strip()})
    assert code==200, (phase,'login',user,code,obj.get('code'))
    return obj['data']['accessToken']

def path(ref=case,version=1):
    return f'/marketing/handoff/cases/{ref}/versions/{version}/participant-list'

def expect(path,status,token=None,**kwargs):
    given,obj,header=hit(path,token,**kwargs)
    assert given in (status if isinstance(status,tuple) else (status,)), (phase,path,given,obj.get('code'))
    return obj,header

deadline=time.monotonic()+120
while True:
    try:
        available, health, _ = hit('/marketing/health',direct=True)
        assert available==200 and health.get('success') is True, (phase,'marketing-readiness',available)
        owner=login('pilot-agent') if phase!='outgoing-disabled' else login('pilot-buyer')
        break
    except (AssertionError,OSError):
        if time.monotonic()>=deadline: raise
        time.sleep(1)
if phase=='disabled':
    expect(path(),404,owner)
elif phase in ('warm','cold'):
    receiver=login('pilot-buyer')
    a, headers=expect(path(),200,owner)
    b, _=expect(path(),200,receiver)
    value=a['data']; assert value==b['data'] and 'no-store' in headers.get('Cache-Control','')
    assert set(value)=={'caseRef','archiveVersion','listDigest','state','confirmable','items','unprovenSources'}
    assert value['caseRef']==case and str(value['archiveVersion'])=='1' and len(value['listDigest'])==64
    assert value['state']=='INCOMPLETE_INVENTORY' and value['confirmable'] is False
    assert value['items']==[{'opaqueRef':'b'*64,'versionDigest':'c'*64}]
    assert set(value['unprovenSources'])=={'CUSTOMER_FULL_INVENTORY','OTHER_DOMAINS'}
    expect(path(),401)
    expect(path(),(401,403),receiver,direct=True)
    expect(path(),403,login('pilot-review'))
    expect(path(old),403,receiver)
    expect(path(slot),403,owner)
    expect(path(slot),403,receiver)
    expect(path(version=2),403,receiver)
    expect(path()+'?actorId=103',(400,403),receiver)
    expect(path(),(403,404,405),receiver,method='POST')
elif phase in ('receiver-invalid','superseded'):
    expect(path(),403,owner)
    expect(path(),403,login('pilot-buyer'))
elif phase=='outgoing-disabled':
    status, refusal, _ = hit('/auth/login',body={'username':'pilot-agent','password':Path(secret).read_text().strip()})
    assert status==200 and refusal.get('success') is False and refusal.get('code')=='AUTH_401'
    assert not refusal.get('data')
    expect(path(),200,owner)
else:
    raise AssertionError(phase)
print('HANDOFF_PARTICIPANT_REAL_GATEWAY_'+phase.upper().replace('-','_')+'_OK',flush=True)
PY
    }
    handoff_snapshot() {
        sale_mysql_root bk_marketing <<'SQL'
START TRANSACTION READ ONLY;
SELECT * FROM marketing_handoff_move_case ORDER BY auth_event_id;
SELECT * FROM marketing_handoff_participant_cut ORDER BY assignment_ref,department_id,archive_version;
SELECT * FROM marketing_handoff_joint_cut ORDER BY assignment_ref,department_id,cut_version;
SELECT * FROM marketing_handoff_evidence ORDER BY evidence_kind,evidence_ref,evidence_version;
SELECT COUNT(*) FROM marketing_handoff_work_receipt;
SELECT COUNT(*) FROM marketing_handoff_customer_supplement_receipt;
COMMIT;
SQL
    }
    handoff_http disabled | tee -a "$logs/result.log"
    stop_packaged_apps marketing
    sed -i '/^    participants:/,+1 s/enabled: false/enabled: true/' "$w/marketing.yml"
    launch_packaged_app marketing
    wait_frontend_mq_app_rpc marketing
    before="$(handoff_snapshot)"
    handoff_http warm | tee -a "$logs/result.log"
    [[ "$(handoff_snapshot)" == "$before" ]]
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    app_stage=-handoff-cold
    launch_packaged_app auth
    wait_frontend_mq_app_rpc auth
    launch_packaged_app marketing
    wait_frontend_mq_app_rpc marketing
    launch_packaged_app gateway
    handoff_http cold | tee -a "$logs/result.log"
    [[ "$(handoff_snapshot)" == "$before" ]]
    printf '%s\n' HANDOFF_PARTICIPANT_NATIVE_COLD_NO_BUSINESS_WRITE_OK | tee -a "$logs/result.log"
    # 以下为测试专用故障注入，不是一条业务换店或重新指派入口。
    sale_mysql_root bk_auth -e "UPDATE auth_org_membership SET org_id=882 WHERE id=1883"
    handoff_http receiver-invalid | tee -a "$logs/result.log"
    sale_mysql_root bk_auth -e "UPDATE auth_org_membership SET org_id=881 WHERE id=1883"
    sale_mysql_root bk_auth -e "UPDATE auth_user_authorization_state SET status='DISABLED',credential_epoch=credential_epoch+1 WHERE user_id=103; UPDATE user_account SET account_status='DISABLED' WHERE id=103"
    handoff_http outgoing-disabled | tee -a "$logs/result.log"
    [[ "$(handoff_snapshot)" == "$before" ]]
    sale_mysql_root bk_auth -e "UPDATE auth_user_authorization_state SET status='ACTIVE',credential_epoch=credential_epoch+1 WHERE user_id=103; UPDATE user_account SET account_status='ACTIVE' WHERE id=103"
    sale_mysql_root bk_marketing -e "INSERT INTO marketing_handoff_joint_cut VALUES ('$ref',81,2,'{}','{}',REPEAT('e',64),CURRENT_TIMESTAMP(6))"
    before="$(handoff_snapshot)"
    handoff_http superseded | tee -a "$logs/result.log"
    after="$(handoff_snapshot)"
    [[ "$after" == "$before" ]]
}
