"""只验证隔离的内部部门受理，绝不发消息，不输出原文或凭据。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
import json
import runpy
import sys
import time
import uuid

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
else:
    raise AssertionError("未识别的隔离阶段")
