"""用独立回环的真实原咨询创建正式预约；不发外部通知、不登记实看。"""
from datetime import datetime,timedelta
import json
import pathlib
import runpy
import sys
from zoneinfo import ZoneInfo

base=runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call,login,wait_read=(base[x] for x in ("call","login","wait_read"))
stage=sys.argv[2]
cwd=pathlib.Path(sys.argv[3]).parent
cache=cwd/"formal-appointment-day-fixtures.json"
wait_read()
a,b=map(login,("pilot-agent","pilot-buyer"))
if stage=="prepare":
    houses=json.loads((cwd/"inquiry-day-fixture.json").read_text(encoding="utf-8"))
    items={}
    future=(datetime.now(ZoneInfo("Asia/Shanghai")).replace(hour=9,minute=0,second=0,microsecond=0)+timedelta(days=3))
    for key,token,profile in (("after",a,70003),("next",b,70007)):
        house=houses[key]
        inquiry=call(f"/customers/{profile}/inquiries",{"listingId":house["listing"],"requestId":"appt-origin-inquiry-"+key,
                    "inquiryChannel":"OTHER","inquiryContent":"隔离正式预约原咨询"},token)
        assert inquiry["validationState"]=="CONFIRMED" and int(inquiry["checkedListingVersion"])==house["version"]
        items[key]={**house,"inquiry":inquiry["id"],"plannedAt":future.isoformat(timespec="milliseconds")}
    items["legacy"]=dict(items["after"])
else:
    items=json.loads(cache.read_text(encoding="utf-8"))

    def arg(key):
        item=items[key]
        return f"/listings/{item['listing']}/viewing-appointments", {
            "expectedListingVersion": item["version"],"inquiryId":item["inquiry"],
            "plannedAt":item["plannedAt"],"requestId":"formal-appointment-"+key
        }, b if key=="next" else a

    def check(key,replay):
        path,body,token=arg(key)
        result=call(path,body,token)
        assert result["originalStatus"]=="SCHEDULED" and result["inquiryId"]==body["inquiryId"]
        assert "businessDate" not in result and "currentStore" not in result
        if replay:
            assert result==items[key]["receipt"]
        else:
            items[key]["receipt"]=result
        if stage=="cold":
            current=call(path+"/"+result["appointmentId"], token=token)
            assert current["status"]=="SCHEDULED" and current["appointmentId"]==result["appointmentId"]
            assert current["source"]=="FORMAL"

    if stage in {"legacy","after","next"}:
        check(stage,False)
    elif stage in {"replay","cold"}:
        for key in ("legacy","after","next"):
            check(key,True)
    elif stage=="mismatch":
        path,body,_=arg("after")
        call(path,{**body,"requestId":"appointment-other"},b,expected=403)
        future=datetime.fromisoformat(body["plannedAt"])+timedelta(hours=1)
        call(path,{**body,"plannedAt":future.isoformat(timespec="milliseconds")},a,expected=409,code="CONTEXT_CONFLICT")
        call(path,{**body,"expectedListingVersion":body["expectedListingVersion"]+1,"requestId":"appointment-drift"},a,expected=409)
    else:
        raise AssertionError(stage)
cache.write_text(json.dumps(items),encoding="utf-8")
print("FORMAL_APPOINTMENT_DAY_GATEWAY_"+stage.upper()+"_OK",flush=True)
