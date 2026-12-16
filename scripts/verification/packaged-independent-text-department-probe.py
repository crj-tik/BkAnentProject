"""只验证隔离的内部部门受理，绝不发消息，不输出原文或凭据。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
import json
import runpy
import sys
import time
import uuid
from urllib import error, request

base=runpy.run_path(str(Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call,login=base["call"],base["login"]
phase=sys.argv[2]
secret=Path(sys.argv[3])
data=secret.parent/"internal-department-synthetic.json"
service="/marketing/drafts/independent-text/v1/"
end=time.monotonic()+90
while True:
    try:
        call("/auth/health")
        owner=login("pilot-agent")
        break
    except (OSError,ValueError,AssertionError):
        if time.monotonic()>=end:
            raise
        time.sleep(.3)


def put(path, body, token=owner, expected=200):
    return call(path,body,token,"PUT",expected)


def prepare(label, action):
    text={"title":"合成占位"+label,"text":"隔离部门受理样本"}
    draft=put(service+str(uuid.uuid4()),text)
    route=f"{service}{draft['workId']}/reviews/{draft['revision']}/{draft['contentSha256']}"
    review=put(route+"/submissions/"+str(uuid.uuid4()),{})
    answer={"decision":action}
    if action=="RETURN_FOR_CHANGES":
        answer["reason"]="合成拒绝"
    packet=f"{route}/packets/{review['reviewId']}"
    decision=put(packet+"/decisions/"+str(uuid.uuid4()),answer)
    assert decision["outcome"]==action
    return f"{packet}/decisions/{decision['decisionId']}/department-applications/"


if phase=="disabled":
    route=f"{service}{uuid.uuid4()}/reviews/1/{'0'*64}/packets/{uuid.uuid4()}/decisions/{uuid.uuid4()}/department-applications/{uuid.uuid4()}"
    put(route,{"confirm":True},expected=404)
    put(service+"department-applications/"+str(uuid.uuid4())+"/queue-confirmations/"+str(uuid.uuid4()),
        {"confirm":True},expected=404)
elif phase=="before-grant":
    approved=prepare("甲","APPROVE")
    rejected=prepare("乙","RETURN_FOR_CHANGES")
    empty=prepare("丙","APPROVE")
    case={"approved":approved,"rejected":rejected,"new":empty,"command":str(uuid.uuid4()),"pending":str(uuid.uuid4())}
    put(approved+case["command"],{"confirm":True},expected=403)
    data.write_text(json.dumps(case),encoding="ascii")
elif phase=="authorized":
    case=json.loads(data.read_text())
    path=case["approved"]+case["command"]
    put(path,{"confirm":True},login("pilot-buyer"),403)
    put(path,{"confirm":True},login("pilot-admin"),403)
    put(path,{"confirm":True},login("pilot-other"),403)
    put(case["rejected"]+str(uuid.uuid4()),{"confirm":True},expected=403)
    put(path,{"confirm":True,"targetId":1},expected=400)
    put(path,{"confirm":True,"targetId":str(uuid.uuid4())},expected=403)
    put(path,{"confirm":False},expected=400)
    before=path.split("/reviews/1/",1)
    wrong=before[0]+"/reviews/1/"+("a"*64)+before[1][64:]
    put(wrong,{"confirm":True},expected=409)
    barrier=Barrier(4,timeout=8)
    def repeat():
        barrier.wait()
        return put(path,{"confirm":True})
    with ThreadPoolExecutor(max_workers=4) as threads:
        pending=[threads.submit(repeat) for _ in range(4)]
        receipts=[x.result() for x in pending]
    assert all(item==receipts[0] for item in receipts)
    receipt=receipts[0]
    assert set(receipt)=={"applicationId","workId","revision","contentSha256","decisionId","outcome","acceptedMs"}
    assert receipt["outcome"]=="ACCEPTED"
    put(case["approved"]+str(uuid.uuid4()),{"confirm":True},expected=409)
    case["receipt"]=receipt
    data.write_text(json.dumps(case),encoding="ascii")
    print("MARKETING_INDEPENDENT_TEXT_DEPARTMENT_APPLICATION_REAL_GATEWAY_ACCEPTED_ONLY_OK",flush=True)
elif phase=="cold":
    case=json.loads(data.read_text())
    assert put(case["approved"]+case["command"],{"confirm":True})==case["receipt"]
elif phase=="revoked":
    case=json.loads(data.read_text())
    put(case["approved"]+case["command"],{"confirm":True},expected=403)
    put(case["new"]+case["pending"],{"confirm":True},expected=403)
elif phase.startswith("queue-"):
    case=json.loads(data.read_text())
    receipt=case["receipt"]
    route=service+"department-applications/"+receipt["applicationId"]+"/queue-confirmations/"
    if phase=="queue-authorized":
        command=str(uuid.uuid4())
        put(route+command,{"confirm":True},login("pilot-buyer"),403)
        put(route+command,{"confirm":False},expected=400)
        barrier=Barrier(4,timeout=8)
        def confirm():
            barrier.wait()
            req=request.Request(f"http://127.0.0.1:{sys.argv[1]}"+route+command,b'{"confirm": true}',
                    {"Authorization":"Bearer "+owner,"Content-Type":"application/json"},method="PUT")
            try:
                with base["opener"].open(req,timeout=18) as response:
                    wrapper=json.load(response)
                    assert response.status==200 and wrapper["success"] is True and wrapper["data"]["outcome"]=="ENQUEUED"
            except error.HTTPError as failure:
                with failure:
                    wrapper=json.load(failure)
                    assert failure.code==409 and wrapper["success"] is False
                    assert wrapper["code"]=="QUEUE_OUTCOME_UNKNOWN" and wrapper["data"]["outcome"]=="OUTCOME_UNKNOWN"
            return wrapper["data"]
        with ThreadPoolExecutor(max_workers=4) as threads:
            pending=[threads.submit(confirm) for _ in range(4)]
            receipts=[future.result() for future in pending]
        # 并发的旁支可先观察到结果未知，最后必须能取同一物理 ACK，绝不能多一个消息键。
        assert len({r["attemptId"] for r in receipts})==1
        assert all(r["outcome"] in ("ENQUEUED","OUTCOME_UNKNOWN") for r in receipts)
        result=put(route+command,{"confirm":True})
        assert result["outcome"]=="ENQUEUED" and result["ack"]["offset"]==0
        assert all(r==result for r in receipts if r["outcome"]=="ENQUEUED")
        put(route+str(uuid.uuid4()),{"confirm":True},expected=409)
        case["queue"],case["queueCommand"]=result,command
        data.write_text(json.dumps(case),encoding="ascii")
    elif phase=="queue-cold":
        assert put(route+case["queueCommand"],{"confirm":True})==case["queue"]
    elif phase=="queue-revoked":
        put(route+case["queueCommand"],{"confirm":True},expected=403)
    else:
        raise AssertionError("未识别的内部队列阶段")
else:
    raise AssertionError("未识别的隔离阶段")
