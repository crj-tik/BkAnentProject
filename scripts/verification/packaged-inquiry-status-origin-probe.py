"""真实本人咨询状态变更及冷读；不改任何负责人或对外发通知。"""
from datetime import datetime, timedelta, timezone
import json
import os
import pathlib
import runpy
import sys

base = runpy.run_path(str(pathlib.Path(__file__).with_name("packaged-signing-draft-day-store-probe.py")))
call, login, wait_read = (base[k] for k in ("call", "login", "wait_read"))
phase = sys.argv[2]
cache = pathlib.Path(sys.argv[3]).parent / "inquiry-status-origin.json"
wait_read()
a, b = map(login, ("pilot-agent","pilot-buyer"))
if phase in ("profile-create", "profile-create-rollback"):
    # 仅给本次隔离 API 生成必填占位；输出中不保留资料字段。
    payload = {"profileType": "CUSTOMER", "name": "隔离占位", "mobile": str(900).zfill(11)}
    if phase == "profile-create":
        created = call("/customers", payload, a)
        cache.with_name("created-profile-id").write_text(str(int(created["id"])))
    else:
        call("/customers", payload, a, expected=500)
elif phase == "prepare":
    reviewer = login("pilot-review")
    house = call("/listings", {"ownerCustomerId":70001,"requestId":"inquiry-status-origin-listing",
        "title":"隔离咨询状态房源","address":"隔离地址","communityName":"隔离小区","districtCode":"440106",
        "layout":"3室2厅","area":120,"totalPrice":100, 'projectName':'packaged-inquiry-status-origin-probe合成项目','projectAddress':'packaged-inquiry-status-origin-probe合成项目地址','buildingNo':'1栋','unitNo':'无单元','roomNo':str('inquiry-status-origin-listing')}, a)
    listing = str(house["id"])
    root = "/listings/" + listing + "/listing-applications"
    opened = call(root,{"requestId":"inquiry-status-origin-listing-review","expectedVersion":0},a)
    approved = call(root+"/"+opened["applicationId"]+"/review",
        {"requestId":"inquiry-status-origin-listing-approve","expectedSubmittedVersion":0,"decision":"APPROVE"},reviewer)
    assert approved["listingStatus"] == "ON_SALE"
    creates = []
    for key in ("positive","rollback","drift"):
        inquiry = call("/customers/70003/inquiries",{"listingId":int(listing),"requestId":"inquiry-status-origin-"+key,
            "inquiryChannel":"OTHER","inquiryContent":"隔离合成咨询"},a)
        assert inquiry["status"] == "OPEN" and inquiry["validationState"] == "CONFIRMED"
        assert int(inquiry["checkedListingVersion"]) == 1
        creates.append(inquiry["id"])
    cache.write_text(json.dumps({"positive":creates[0],"rollback":creates[1],"drift":creates[2],"listing":listing}))
else:
    fact = json.loads(cache.read_text())
    lid = fact["listing"]
    positive = "/customers/inquiries/"+str(fact["positive"])+"/status"
    rollback = "/customers/inquiries/"+str(fact["rollback"])+"/status"
    if phase == "verification":
        payload={"listingId":int(lid),"requestId":"inquiry-verification-native-drift","inquiryChannel":"OTHER"}
        first=call("/customers/70003/inquiries",payload,a)
        assert first["validationState"] == "CONFIRMED" and first["checkedListingVersion"] == "1"
        replay=call("/customers/70003/inquiries",payload,a)
        assert replay["id"] == first["id"] and replay["validationState"] == "NEEDS_RECHECK"
        assert replay["checkedListingVersion"] == "1"
        call("/customers/70003/inquiries",payload,b,expected=403)
    elif phase in ("owner-verify","owner-verify-cold"):
        test_appointment=os.environ.get("BK_INQUIRY_OWNER_APPOINTMENT_PROBE")=="1"
        proof_path=cache.with_name("owner-inquiry-verify.json")
        if phase == "owner-verify":
            rows=call("/customers/70003/inquiries",token=a)
            eligible=[row for row in rows if row["validationState"]=="NEEDS_RECHECK"]
            target,=eligible
            path="/customers/inquiries/"+str(target["id"])+"/verification/v1"
            call(path,token=b,expected=403)
            offer=call(path,token=a)
            assert offer["expectedCheckedListingVersion"]=="1" and offer["expectedListingVersion"]=="2"
            body={k:offer[k] for k in ("expectedGeneration","expectedCheckedListingVersion","expectedListingVersion")}
            body["requestId"]="owner-inquiry-verification-v1"
            if test_appointment:
                appt_path=f"/listings/{lid}/viewing-appointments"
                appt_source=f"/listings/{lid}/viewing-appointment-source/v1?inquiryId={target['id']}"
                planned=(datetime.now(timezone.utc)+timedelta(days=2)).isoformat(timespec="milliseconds")
                appt={"inquiryId":target["id"],"expectedListingVersion":2,"plannedAt":planned,
                      "requestId":"after-real-inquiry-recheck"}
                call(appt_source,token=a,expected=403)
                call(appt_path,appt,a,expected=403)
                call(path,dict(body,expectedGeneration="9"),a,expected=409)
                call(appt_path,appt,a,expected=403)
            call(path,body,b,expected=403)
            call(path,dict(body,expectedListingVersion="9"),a,expected=409)
            result=call(path,body,a)
            assert result["checkedListingVersion"]=="2" and int(result["verificationGeneration"])==int(offer["expectedGeneration"])+1
            call(path,dict(body,expectedCheckedListingVersion="7"),a,expected=409)
            assert call(path,body,a)==result
            proof={"path":path,"body":body,"result":result}
            if test_appointment:
                qualification=call(appt_source,token=a)
                assert qualification=={"listingId":str(lid),"listingVersion":"2","inquiryId":str(target["id"])}
                scheduled=call(appt_path,appt,a)
                assert scheduled["originalStatus"]=="SCHEDULED" and str(scheduled["inquiryId"])==str(target["id"])
                proof.update({"appointmentPath":appt_path,"appointment":appt,"appointmentReceipt":scheduled})
            proof_path.write_text(json.dumps(proof))
        else:
            proof=json.loads(proof_path.read_text())
            assert call(proof["path"],proof["body"],a)==proof["result"]
            call(proof["path"],proof["body"],b,expected=403)
            readback=[row for row in call("/customers/70003/inquiries",token=a) if str(row["id"])==proof["result"]["inquiryId"]]
            row,=readback
            assert row["validationState"]=="CONFIRMED" and row["checkedListingVersion"]=="2"
            if test_appointment:
                scheduled=proof["appointmentReceipt"]
                assert call(proof["appointmentPath"],proof["appointment"],a)==scheduled
                current=call(proof["appointmentPath"]+"/"+scheduled["appointmentId"],token=a)
                assert current["status"]=="SCHEDULED" and current["source"]=="FORMAL"
    elif phase == "warm":
        call(positive,{"status":"FOLLOWING"},b,method="PUT",expected=403)
        f = call(positive,{"status":"FOLLOWING"},a,method="PUT")
        assert f["status"] == "FOLLOWING" and f["checkedListingVersion"] == "1"
        done = call(positive,{"status":"CLOSED"},a,method="PUT")
        assert done["status"] == "CLOSED" and done["checkedListingVersion"] == "1"
    elif phase == "drift":
        path = "/customers/inquiries/"+str(fact["drift"])+"/status"
        updated = call(path,{"status":"FOLLOWING"},a,method="PUT")
        assert updated["status"] == "FOLLOWING" and updated["checkedListingVersion"] == "2"
    elif phase == "rollback":
        call(rollback,{"status":"FOLLOWING"},a,method="PUT",expected=500)
    else:
        assert phase == "cold"
        values = call("/customers/70003/inquiries",token=a)
        assert isinstance(values,list)
        states = {str(item["id"]):item for item in values
                  if os.environ.get("BK_INQUIRY_VERIFICATION_CAS_PROBE") != "1"
                  or str(item["id"]) in [str(fact[name]) for name in ("positive","rollback","drift")]}
        assert states[str(fact["positive"])]["status"] == "CLOSED"
        assert states[str(fact["rollback"])]["status"] == "OPEN"
        assert states[str(fact["drift"])]["status"] == "FOLLOWING"
        assert states[str(fact["drift"])]["checkedListingVersion"] == "2"
        assert all(str(item["listingId"]) == lid for item in states.values())
        call(positive,{"status":"CLOSED"},a,method="PUT",expected=500)
print("CUSTOMER_INQUIRY_STATUS_ORIGIN_"+phase.upper()+"_SIGNED_GATEWAY_OK")
