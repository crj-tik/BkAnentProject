"""仅记录本轮合成账号真实通知的事件编号及版本，不读取或写任何授权数据。"""
from pathlib import Path
import subprocess,signal,sys,os,csv,json,re
w=Path(sys.argv[1]);exe=sys.argv[2];port=sys.argv[3]
assert w.is_dir() and port.isdecimal() and Path(exe).name=="redis-cli"
p=subprocess.Popen([exe,"-h","127.0.0.1","-p",port,"--user","agent-authz-reader","--csv","SUBSCRIBE","authz:versions"],stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,text=True)
def stop(*_):
    p.terminate()
    try:p.wait(timeout=3)
    except subprocess.TimeoutExpired:p.kill();p.wait()
    sys.exit(0)
signal.signal(signal.SIGTERM,stop);signal.signal(signal.SIGINT,stop)
try:
    for line in p.stdout:
        # redis-cli --csv 使用 C 风格反斜杠转义，不能按默认 RFC CSV 解读 JSON。
        fields=next(csv.reader([line],escapechar=chr(92),strict=True))
        if fields[:2]==["subscribe","authz:versions"]:
            (w/"uvpc111-notify-ready").touch()
        elif len(fields)==3 and fields[:2]==["message","authz:versions"]:
            value=json.loads(fields[2]);actor=value.get("userId");event=value.get("eventId");rev=value.get("newRevision")
            if actor in (87007301,87007302,87007303) and isinstance(event,str) and re.fullmatch(r"[0-9a-f-]{36}",event) and isinstance(rev,int):
                print("UVPC111_NOTIFY",event,actor,rev,flush=True)
finally:
    if p.poll() is None:p.terminate();p.wait(timeout=3)
