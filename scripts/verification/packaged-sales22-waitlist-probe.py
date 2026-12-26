"""销售候补 2.2：合成数据走实际 Gateway/Auth，不读写线上也不向外发送。"""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo
import json
import time

def profile(call, document, token, role, n):
    name="合成候补本人"+str(n)
    person=call("POST","/customers",token,{"profileType":role,"name":name,"mobile":"00000000"+str(n)})
    proof=call("POST",f"/customers/{person['id']}/identity-attestation",token,
               {"documentName":name,"documentNumber":document(n),"originalChecked":True})
    assert proof["status"]=="DOCUMENT_CHECK_RECORDED" and proof["attestationId"]
    return int(person["id"])

def qualify_project(call,listing,buyer,token,tag):
    # 现行项目正式签约约束：实际已核证买方先有自己的有效原咨询，不伪造核验或归属。
    receipt=call("POST",f"/customers/{buyer}/inquiries",token,{"listingId":listing,"requestId":tag+"-inquiry",
                "inquiryChannel":"OTHER","inquiryContent":"隔离实际合成正式候补业务咨询"})
    original=str(receipt["id"]);deadline=time.monotonic()+15
    while True:
        current=[x for x in call("GET",f"/customers/{buyer}/inquiries",token) if str(x["id"])==original]
        assert len(current)==1
        if current[0]["validationState"]=="CONFIRMED" and current[0]["projectAttributionStatus"] in ("FIRST_CONFIRMED","NOT_FIRST"):return
        assert current[0]["projectAttributionStatus"]=="PENDING_VERIFICATION" and time.monotonic()<deadline
        time.sleep(.2)

def make_draft(call, listing, version, buyer, token, tag):
    root=f"/listings/{listing}/signing/drafts"
    saved=call("POST",root,token,{"buyerProfileId":buyer,"expectedVersion":version,"requestId":tag+"-draft"})
    return root+"/"+saved["draftId"]

def select(call, draft, version, who, key):
    return call("POST",draft+"/waitlist",who,{"requestId":key,"expectedVersion":version})

def seal_body(key):
    return {"requestId":key,"signedConfirmed":True,
            "signedAt":(datetime.now(timezone.utc)-timedelta(seconds=20)).isoformat(timespec="milliseconds"),
            "declaredPriceYuan":101,"evidenceNote":"合成真实正式签署声明"}

def order_path(listing, order):
    return f"/listings/{listing}/signing/waitlist/{order['waitlistId']}"

def handoff_seed(call, document, login, available, old, subject,project_qualified=False):
    listing=int(subject["return_reg"].split("/")[2])
    current=call("GET",f"/listings/{listing}",old)
    v=int(current["version"])
    who=profile(call,document,old,"CUSTOMER",153)
    if project_qualified:qualify_project(call,subject["vhome"],who,old,"sales22-hr-original-qualified")
    draft=make_draft(call,listing,v,who,old,"sales22-hr-original")
    saved=select(call,draft,v,old,"sales22-waitlist-before-hr")
    assert saved["status"]=="WAITING" and saved["position"]==1 and saved.get("originalDeadline") is None
    assert saved==select(call,draft,v,old,"sales22-waitlist-before-hr")
    # 原卖方的挂牌与买方候补并不归同一经纪人；本交接只接买方候补这项现经办责任。
    seller=login("pilot-hr-outsider")
    home,version=available(profile(call,document,seller,"OWNER",154),seller,"sales22-hr-reserved-home")
    own=profile(call,document,seller,"CUSTOMER",163)
    if project_qualified:qualify_project(call,home,own,seller,"sales22-hr-original-seller-qualified")
    original_draft=make_draft(call,home,version,own,seller,"sales22-hr-reserved-main")
    main=call("POST",original_draft+"/submit",seller,seal_body("sales22-hr-reserved-main-sign"))
    assert main["originalStatus"]=="PENDING_REVIEW"
    buyer=profile(call,document,old,"CUSTOMER",162)
    if project_qualified:qualify_project(call,subject["vhome"],buyer,old,"sales22-hr-reserved-qualified")
    collab=f"/listings/{home}/signing/collaborations"
    opened=call("POST",collab,seller,{"buyerUserId":103,"expectedListingVersion":version,"requestId":"sales22-original-buyer-invite"})
    intake=collab+"/"+opened["collaborationId"]
    call("POST",intake+"/buyer-confirmation",old,
         {"expectedCollaborationVersion":1,"buyerProfileId":buyer,"requestId":"sales22-hr-reserved-old-buyer-confirm"})
    admission={"requestId":"sales22-hr-reserved-join","expectedVersion":1}
    call("POST",intake+"/waitlist",old,admission,expect=409)
    call("POST",intake+"/seller-confirmation",seller,
         {"expectedCollaborationVersion":1,"requestId":"sales22-hr-reserved-unchanged-seller-confirm"})
    call("POST",intake+"/waitlist",seller,admission,expect=403)
    queued=call("POST",intake+"/waitlist",old,admission)
    assert queued["status"]=="WAITING" and queued["position"]==1
    reserve_path=order_path(home,queued)
    main_path=f"/listings/{home}/signing/registrations/{main['signingId']}"
    cancellation={"holdId":main["holdId"],"expectedRegistrationRevision":1,"requestId":"sales22-hr-reserved-cancel",
                  "reason":"合成隔离场景审核员释放原主位"}
    signer=login("pilot-sign-review")
    released=call("POST",main_path+"/cancel",signer,cancellation)
    reserved=call("GET",reserve_path,old)
    assert reserved["status"]=="RESERVED" and reserved["position"] is None and reserved["originalDeadline"]
    assert reserved["waitlistId"]==queued["waitlistId"] and reserved["version"]==queued["version"]+1
    assert call("POST",main_path+"/cancel",signer,cancellation)==released
    notices(call,old,"LISTING_SIGNING_WAITLIST_PROMOTED",1)
    return {"listing":listing,"path":order_path(listing,saved),"original":saved,"projectQualified":project_qualified,
            "reserved":{"listing":home,"path":reserve_path,"original":reserved,"signing":main["signingId"],
                        "hold":main["holdId"],"cancel":released["cancellationId"],"buyer":buyer,
                        "listingVersion":version,"oldCollaborationPath":intake,"oldCollaboration":opened["collaborationId"]}}

def handoff_reads(call, member, holder, denied, outsider):
    for entry in (member,member["reserved"]):
        expected=member.get("coexistConfirmed",entry["original"]) if entry is member["reserved"] else entry["original"]
        assert call("GET",entry["path"],holder)==expected
        call("GET",entry["path"],denied,expect=403)
        call("GET",entry["path"],outsider,expect=403)

def notices(call, token, scene, minimum):
    deadline=time.monotonic()+38
    while True:
        rows=[x for x in call("GET","/notifications?channel=STATION",token) if x["sceneCode"]==scene]
        if len(rows)>=minimum:
            assert all(x["channel"]=="STATION" and x["readStatus"]=="UNREAD" for x in rows)
            return rows
        assert time.monotonic()<deadline,("候补有真实站内落账要求",scene,len(rows),minimum)
        time.sleep(.35)

def confirm_coexisting_first_holder(call,member,old,receiver,outsider,ungranted_admin):
    me=call("GET","/auth/me",receiver)
    assert int(me["userId"])==105 and me["businessAdmin"] is True
    handoff_reads(call,member,receiver,old,outsider)
    reserved=member["reserved"]
    command={"requestId":"role111-real-first-handoff-current-reservation-confirm","expectedVersion":reserved["original"]["version"]}
    for denied in (old,outsider,ungranted_admin):
        call("GET",reserved["path"],denied,expect=403)
        call("POST",reserved["path"]+"/confirm",denied,command,expect=403)
    accepted=call("POST",reserved["path"]+"/confirm",receiver,command)
    assert accepted["status"]=="CONFIRMED" and accepted["waitlistId"]==reserved["original"]["waitlistId"]
    assert accepted["originalDeadline"]==reserved["original"]["originalDeadline"] and accepted["version"]==reserved["original"]["version"]+1
    assert call("POST",reserved["path"]+"/confirm",receiver,command)==accepted
    member["coexistConfirmed"]=accepted
    print("CUSTOMER_ROLE111_NATIVE_REAL_COEXISTING_FIRST_HOLDER_CONFIRMS_ORIGINAL_CANDIDATE_NO_OTHER_ROLE_OK",flush=True)

def confirm_after_cold(call,member,old,current,outsider,work):
    handoff_reads(call,member,current,old,outsider)
    reserved=member["reserved"]
    if "coexistConfirmed" in member:
        # C 接的是 B 真实已确认原候补，不冒用 B 的原请求，也不再确认一次。
        accepted=member["coexistConfirmed"]
        assert call("GET",reserved["path"],current)==accepted and accepted["status"]=="CONFIRMED"
        assert accepted["originalDeadline"]==reserved["original"]["originalDeadline"]
        with (work/"sales22-cold-confirmed-original.json").open("x") as out:json.dump(accepted,out)
        print("CUSTOMER_ROLE111_NATIVE_COLD_C_REUSES_B_CONFIRMED_EXACT_ORIGINAL_72H_NO_DUPLICATE_OK",flush=True)
        return
    accept={"requestId":"sales22-hr-two-cases-original-reservation-confirm",
            "expectedVersion":reserved["original"]["version"]}
    call("POST",reserved["path"]+"/confirm",old,accept,expect=403)
    call("POST",reserved["path"]+"/confirm",outsider,accept,expect=403)
    accepted=call("POST",reserved["path"]+"/confirm",current,accept)
    assert accepted["status"]=="CONFIRMED" and accepted["originalDeadline"]==reserved["original"]["originalDeadline"]
    assert call("POST",reserved["path"]+"/confirm",current,accept)==accepted
    assert call("GET",member["path"],current)==member["original"]
    with (work/"sales22-cold-confirmed-original.json").open("x") as out:json.dump(accepted,out)
    print("SALES22_NATIVE_CURRENT_SUCCESSOR_CONFIRMS_SAME_ORIGINAL_72H_WITHOUT_PRIOR_SIGNATURE_REWRITE_OK",flush=True)

def finish_after_cold(call,raw,login,data,member,old,current,outsider,available,document,work):
    reserved=member["reserved"]
    confirmed_after_hr=json.loads((work/"sales22-cold-confirmed-original.json").read_text())
    assert confirmed_after_hr["waitlistId"]==reserved["original"]["waitlistId"]
    assert call("GET",reserved["path"],current)==confirmed_after_hr
    call("GET",reserved["oldCollaborationPath"],current,expect=403)
    # 当前买方经办和未移交的卖方各自重新确认；旧买方协作既不借用也不迁移。
    house=reserved["listing"];collab=f"/listings/{house}/signing/collaborations"
    opened=call("POST",collab,outsider,{"buyerUserId":236,"expectedListingVersion":reserved["listingVersion"],
                                      "requestId":"sales22-received-new-real-collaboration"})
    assert opened["collaborationId"]!=reserved["oldCollaboration"]
    later=collab+"/"+opened["collaborationId"]
    bought={"expectedCollaborationVersion":1,"buyerProfileId":reserved["buyer"],"requestId":"sales22-received-new-actual-buyer"}
    call("POST",later+"/buyer-confirmation",old,bought,expect=403)
    call("POST",later+"/buyer-confirmation",current,bought)
    final={**seal_body("sales22-received-new-real-contract"),"expectedCollaborationVersion":1}
    call("POST",later+"/registration",outsider,final,expect=409)
    call("POST",later+"/seller-confirmation",outsider,
         {"expectedCollaborationVersion":1,"requestId":"sales22-received-new-unchanged-seller"})
    call("POST",later+"/registration",current,final,expect=403)
    dreal=call("POST",later+"/registration",outsider,final)
    assert dreal["originalStatus"]=="PENDING_REVIEW" and dreal["signingId"]!=reserved["signing"]
    assert dreal["holdId"]!=reserved["hold"] and call("GET",reserved["path"],current)["status"]=="REGISTERED"
    assert dreal==call("POST",later+"/registration",outsider,final)
    call("GET",reserved["path"],old,expect=403)
    print("SALES22_NATIVE_DUAL_BUYER_CONFIRM_BOTH_REAL_PARTIES_AND_SELLER_REGISTRATION_OK",flush=True)
    print("SALES22_NATIVE_SAME_COLD_HANDOFF_C_AND_ORIGINAL_SELLER_NEW_CONTRACT_ON_ORIGINAL_PROMOTION_OK",flush=True)
    # 原已办理中的交易由现既有专项独立审批人终止，候补不同于这笔成交。
    reviewer=login("pilot-transfer-review");base=data["return_reg"]+"/transfer-review"
    actual=call("GET",base+"/current",reviewer)
    body={k:actual[k] for k in ("approvalId","holdId","registrationRevision")}
    body.update(requestId="sales22-original-transfer-terminate",reason="合成原办理中交易终止")
    call("POST",base+"/terminate",current,body,expect=403)
    decision=call("POST",base+"/terminate",reviewer,body)
    assert decision["originalStatus"]=="TERMINATED_BEFORE_COMPLETION"
    moved=call("GET",member["path"],current)
    assert moved["status"]=="RESERVED" and moved["waitlistId"]==member["original"]["waitlistId"]
    assert decision==call("POST",base+"/terminate",reviewer,body)
    assert moved==call("GET",member["path"],current)
    call("GET",member["path"],old,expect=403)
    notices(call,current,"LISTING_SIGNING_WAITLIST_PROMOTED",1)
    print("SALES22_NATIVE_CURRENT_HR_RECIPIENT_ACTUAL_TERMINATION_PROMOTES_ORIGINAL_ORDER_AND_STATION_OK",flush=True)

    # 此房不在前一交接案中；验证容量、满额拒绝键和同一主位保护独立。
    owner=outsider
    lid,v=available(profile(call,document,owner,"OWNER",155),owner,"sales22-independent-sale")
    profiles=[profile(call,document,owner,"CUSTOMER",n) for n in range(156,161)]
    if member.get("projectQualified"):
        for i,buyer in enumerate(profiles):qualify_project(call,lid,buyer,owner,f"sales22-independent-qualified-{i}")
    drafts=[make_draft(call,lid,v,buyer,owner,"sales22-independent-"+str(i)) for i,buyer in enumerate(profiles)]
    initial=call("POST",drafts[0]+"/submit",owner,seal_body("sales22-initial-fact"))
    assert initial["originalStatus"]=="PENDING_REVIEW"
    a=select(call,drafts[1],v,owner,"sales22-slot1")
    b=select(call,drafts[2],v,owner,"sales22-slot2")
    def put(slot):
        payload=json.dumps({"requestId":"sales22-race-"+str(slot),"expectedVersion":v}).encode("utf8")
        status,response=raw("POST",drafts[slot]+"/waitlist",owner,payload,"application/json")
        return slot,status,json.loads(response)["data"]
    with ThreadPoolExecutor(max_workers=2) as pool:
        won,missed=sorted(pool.map(put,(3,4)),key=lambda result:result[1])
    assert won[1]==200 and won[2]["position"]==3 and won[2]["queueFull"]
    assert missed[1]==409 and missed[2]["status"]=="WAITLIST_FULL" and missed[2].get("waitlistId") is None
    path_a=order_path(lid,a);path_b=order_path(lid,b);path_c=order_path(lid,won[2])
    call("GET",path_b,current,expect=403)
    assert call("GET",path_b,owner)["position"]==2
    left=call("POST",path_a+"/withdraw",owner,{"requestId":"sales22-left","expectedVersion":a["version"]})
    assert left["status"]=="LEFT" and put(missed[0])==missed
    rejoin=select(call,drafts[1],v,owner,"sales22-same-buyer-joins-tail")
    assert rejoin["waitlistId"]!=a["waitlistId"] and rejoin["status"]=="WAITING" and rejoin["position"]==3
    assert call("GET",path_b,owner)["position"]==1 and call("GET",path_c,owner)["position"]==2
    assert call("POST",order_path(lid,rejoin)+"/withdraw",owner,
                {"requestId":"sales22-left-second-admission","expectedVersion":rejoin["version"]})["status"]=="LEFT"
    tail=select(call,drafts[missed[0]],v,owner,"sales22-race-new")
    assert tail["position"]==3 and tail["waitlistId"]!=a["waitlistId"]
    tail_path=order_path(lid,tail)
    # 通知未读与被选人身份都不影响唯一占位；原管理员只能取消当前真实事实。
    signer=login("pilot-sign-review")
    old_path=f"/listings/{lid}/signing/registrations/{initial['signingId']}"
    cancel={"holdId":initial["holdId"],"expectedRegistrationRevision":1,"requestId":"sales22-authorized-cancel","reason":"合成取消原登记"}
    call("POST",old_path+"/cancel",owner,cancel,expect=403)
    canceled=call("POST",old_path+"/cancel",signer,cancel)
    expiry_reservation=call("GET",path_b,owner)
    assert expiry_reservation["status"]=="RESERVED" and call("GET",path_c,owner)["position"]==1
    assert call("POST",old_path+"/cancel",signer,cancel)==canceled
    assert call("GET",path_b,owner)==expiry_reservation
    call("POST",drafts[won[0]]+"/submit",owner,seal_body("sales22-cannot-jump-occupied"),expect=409)
    notices(call,owner,"LISTING_SIGNING_WAITLIST_PROMOTED",1)
    moment=datetime.fromisoformat(expiry_reservation["originalDeadline"].replace("Z","+00:00"))
    exact_ms=int(moment.timestamp()*1000+0.5)
    def clock(ms):
        file=work/"sales22-business-ms";scratch=file.with_suffix(".next")
        scratch.write_text(str(ms)+"\n");scratch.replace(file)
    clock(exact_ms-1)
    assert call("GET",path_b,owner)==expiry_reservation
    clock(exact_ms)
    end=time.monotonic()+15
    while True:
        next_pick=call("GET",path_c,owner)
        if next_pick["status"]=="RESERVED":break
        assert next_pick["status"]=="WAITING" and time.monotonic()<end
        time.sleep(.2)
    assert call("GET",path_b,owner)["status"]=="EXPIRED"
    next_ms=int(datetime.fromisoformat(next_pick["originalDeadline"].replace("Z","+00:00")).timestamp()*1000+0.5)
    assert next_ms==exact_ms+259200000
    command={"requestId":"sales22-next-accept","expectedVersion":next_pick["version"]}
    call("POST",path_c+"/confirm",current,command,expect=403)
    confirmed=call("POST",path_c+"/confirm",owner,command)
    assert confirmed["status"]=="CONFIRMED" and confirmed["originalDeadline"]==next_pick["originalDeadline"]
    # 自然日和签约审批沿用系统北京时间；上面专用候补时钟不改变预约时间语义。
    local=ZoneInfo("Asia/Shanghai")
    now=datetime.now(local)
    today=now+timedelta(minutes=7)
    assert today.date()==now.date(), "请在北京时间当日最后七分钟之前执行同日预约实测"
    tomorrow=(now+timedelta(days=1)).replace(hour=9,minute=0,second=0,microsecond=0)
    other_listing,other_version=available(profile(call,document,owner,"OWNER",161),owner,"sales22-appointments-other-house")
    appoint=[]
    for property_id,pinned,planned,tag in ((lid,v,today,"today"),(lid,v,tomorrow,"next"),(other_listing,other_version,tomorrow,"unrelated")):
        inquiry=call("POST",f"/customers/{profiles[won[0]]}/inquiries",owner,
                     {"listingId":property_id,"requestId":"sales22-appointment-inquiry-"+tag,
                      "inquiryChannel":"OTHER","inquiryContent":"隔离自然日预约"})
        assert inquiry["status"]=="OPEN" and inquiry["validationState"]=="CONFIRMED"
        base=f"/listings/{property_id}/viewing-appointments"
        row=call("POST",base,owner,{"inquiryId":int(inquiry["id"]),"expectedListingVersion":pinned,
                                    "plannedAt":planned.isoformat(timespec="milliseconds"),"requestId":"sales22-appointment-"+tag})
        assert row["originalStatus"]=="SCHEDULED"
        appoint.append((base+"/"+row["appointmentId"],row["appointmentId"]))
    clock(next_ms+1)
    assert call("POST",path_c+"/confirm",owner,command)==confirmed
    real=call("POST",drafts[won[0]]+"/submit",owner,seal_body("sales22-confirmed-real-signature"))
    assert real["signingId"]!=initial["signingId"] and real["holdId"]!=initial["holdId"] and real["originalStatus"]=="PENDING_REVIEW"
    assert call("GET",path_c,owner)["status"]=="REGISTERED" and call("GET",tail_path,owner)["status"]=="WAITING"
    reg=f"/listings/{lid}/signing/registrations/{real['signingId']}"
    version=call("GET",reg,signer)
    accepted=call("POST",reg+"/approve",signer,{"requestId":"sales22-final-review","holdId":real["holdId"],
        "expectedRegistrationRevision":version["registrationRevision"],"expectedFactsRevision":version["factsRevision"],
        "versionDigest":version["versionDigest"],"reason":"本轮确切原主位复核"})
    assert datetime.now(local).date()==now.date()
    assert [call("GET",path,owner)["status"] for path,_ in appoint]==["SCHEDULED","CANCELLED","SCHEDULED"]
    assert len(notices(call,owner,"LISTING_APPOINTMENT_CANCELLED_BY_SIGNING",1))==1
    assert all(x["sceneCode"]!="LISTING_APPOINTMENT_CANCELLED_BY_SIGNING"
               for x in call("GET","/notifications?channel=STATION",current))
    print("SALES22_NATIVE_BEIJING_SAME_DAY_UNRELATED_STAY_AND_NEXT_DAY_STATION_ONLY_OK",flush=True)
    proof=call("POST",reg+"/transfer-submissions",owner,{"requestId":"sales22-transfer-material","approvalId":accepted["approvalId"],
        "holdId":accepted["holdId"],"expectedRegistrationRevision":accepted["registrationRevision"],"expectedEvidenceRevision":0,
        "reportedTransferredAt":datetime.now(timezone.utc).isoformat(timespec="milliseconds"),"evidenceNote":"合成过户真实材料声明"})
    fresh=call("GET",reg+"/transfer-review/current",reviewer)
    assert proof["submissionId"]==fresh["submissionId"] and call("GET",tail_path,owner)["status"]=="WAITING"
    complete={k:fresh[k] for k in ("approvalId","holdId","registrationRevision","submissionId","evidenceRevision","contentDigest")}
    complete.update(requestId="sales22-completed-seals-queue",reason="隔离专项确认同笔当前材料")
    got=call("POST",reg+"/transfer-review/confirm",reviewer,complete)
    assert got==call("POST",reg+"/transfer-review/confirm",reviewer,complete)
    assert call("GET",tail_path,owner)["status"]=="SEALED"
    notices(call,owner,"LISTING_SIGNING_WAITLIST_COMPLETED",1)
    mark={"listing":lid,"dual":reserved["original"]["waitlistId"],"dual_signed":dreal["signingId"],"dual_hold":dreal["holdId"],
          "fresh_collaboration":opened["collaborationId"],"first":a["waitlistId"],"expired":b["waitlistId"],
          "registered":confirmed["waitlistId"],"tail":tail["waitlistId"],"signed":real["signingId"],
          "hold":real["holdId"],"completed":got["completionId"]}
    mark.update(approved=accepted["approvalId"],today_appt=appoint[0][1],next_appt=appoint[1][1],
                unrelated_appt=appoint[2][1])
    with (work/"sales22-native-final.json").open("x") as out:json.dump(mark,out)
    print("SALES22_NATIVE_CAPACITY_FIFO_EXCLUSIVE_72H_AND_REAL_REGISTRATION_COMPLETION_OK",flush=True)
