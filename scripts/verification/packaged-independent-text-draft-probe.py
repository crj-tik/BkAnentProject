"""只验经过真实 Gateway 的私有文字声明，不向外部发送，不输出正文或标题。"""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import runpy
import sys
import time
from threading import Barrier
from uuid import UUID

base = runpy.run_path(str(Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login = (base[k] for k in ("call","login"))
phase = sys.argv[2]
result_path = Path(sys.argv[3]).parent / "independent-text-result.json"
route = "/marketing/drafts/independent-text/v1/"
target = route + "29a958cb-e101-49d9-899b-360a1c12b03b"
unused = route + "f98ac1cd-cc52-413f-a963-48e141fc2eee"
content = {"title":"隔离占位", "text":"专用于本地验收的合成正文"}
deadline = time.monotonic()+90
while True:
    try:
        call("/auth/health")
        break
    except (AssertionError,OSError,ValueError):
        assert time.monotonic() < deadline
        time.sleep(.3)
owner = login("pilot-agent")
if phase == "disabled":
    call(target,content,owner,method="PUT",expected=404)
elif phase == "warm":
    denied = login("pilot-other")
    call(unused,content,denied,method="PUT",expected=403)
    for field in ("listingId","workUuid","creatorUserId","reference","upload","tool","context"):
        call(unused,{**content,field:"合成"},owner,method="PUT",expected=400)
    changed = {**content,"text":"另一个合成值"}
    ready = Barrier(4)
    def race(case):
        ready.wait(timeout=10)
        return call(target,changed if case else content,owner,method="PUT",expected=409 if case else 200)
    # 先进行纯同体争并发，再对已存在的原键并发提交两种不同正文。
    def same(_):
        ready.wait(timeout=10)
        return call(target,content,owner,method="PUT")
    with ThreadPoolExecutor(max_workers=4) as pool:
        successes = list(pool.map(same,range(4)))
    assert len(successes) == 4 and all(x == successes[0] for x in successes)
    with ThreadPoolExecutor(max_workers=4) as pool:
        replies = list(pool.map(race,[False,True,False,True]))
    assert replies[0] == replies[2] == successes[0]
    receipt = replies[0]
    assert set(receipt) == {"workId","revision","contentSha256"}
    assert UUID(receipt["workId"]) and receipt["revision"] == 1 and len(receipt["contentSha256"]) == 64
    result_path.write_text(json.dumps(receipt))
else:
    assert phase == "cold"
    assert call(target,content,owner,method="PUT") == json.loads(result_path.read_text())
print("INDEPENDENT_TEXT_" + phase.upper() + "_SIGNED_GATEWAY_OK")
