// 真实前端页面、隔离 Gateway/Auth/Interview。仅访问合成身份的合法场次；不 mock API 或保存票据。
import assert from "node:assert/strict";
import { readFileSync, existsSync, writeFileSync } from "node:fs";
import path from "node:path";
import { setTimeout as delay } from "node:timers/promises";

assert.equal(process.env.BK_UVPC83_INTERVIEW_BROWSER_NATIVE, "1");
const origin = process.env.STUDIO_TEST_ORIGIN;
assert.match(origin, /^http:\/\/127\.0\.0\.1:\d+$/);
const dir = process.env.BK_UVPC83_RUNTIME_DIR;
assert.ok(path.isAbsolute(dir));
const witness = JSON.parse(readFileSync(path.join(dir, "interview52-witness.json"), "utf8"));
const sid = String(witness.browserSid);
assert.match(sid, /^[1-9][0-9]*$/);
const password = readFileSync(path.join(dir, "review73-pass"), "utf8").trim();
const countFile = path.join(dir, "interview52-model-count");
const release = path.join(dir, "interview52-release");
assert.ok(!existsSync(countFile) && !existsSync(release));
const { chromium } = await import(process.env.PLAYWRIGHT_MODULE);
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_BIN,
    args: ["--no-sandbox", "--disable-dev-shm-usage"] });
const scene = "/api/interviews/" + sid;
const otherSid=String(witness.otherBrowserSid);
assert.match(otherSid,/^[1-9][0-9]*$/);
assert.notEqual(otherSid,sid);
const otherScene="/api/interviews/"+otherSid;
const revokePermission="interview.credential.revoke.all";
const rolesPath="/api/auth/authorization/roles";
const uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
function managementResult(x,id) {
    assert.ok(x.status===200 && x.value?.targetId===id && uuid.test(x.value.eventId) && Array.isArray(x.value.versions));
    return x.value;
}
async function roles(page) {
    const x=await api(page,rolesPath);
    assert.ok(x.status===200 && Array.isArray(x.value));
    return x.value;
}
async function exactRevision(page,data,userId,before) {
    const current=ok(await api(page,"/api/auth/me"));
    const changed=data.versions.filter(v=>v.userId===userId);
    assert.equal(changed.length,1);
    assert.equal(current.permissionRevision,changed[0].permissionRevision);
    assert.ok(current.permissionRevision>before.permissionRevision);
    return current;
}
const answer = "我把实际记录分为两个批次并逐条核对。";
const modelReply = "你当时怎么核对这条具体记录？";
const ui = async (role) => {
    const context = await browser.newContext({serviceWorkers: "block", timezoneId:"UTC"});
    await context.route("**/*", route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort());
    const page = await context.newPage();
    page.setDefaultTimeout(18000);
    await page.goto(origin + "/interviews");
    await page.locator("#username").fill("review73-" + role);
    await page.locator("#password").fill(password);
    await page.getByRole("button", {name:"登录 Studio"}).click();
    await page.waitForURL(url => url.pathname === "/interviews");
    return {context,page};
};
// 仅在真实浏览器内存中执行已公开的认证入口，响应由实际服务处理；不造凭据。
async function api(page, url, method="GET", body=null, credential=null) {
    const x = await page.evaluate(async ({url,method,body,credential}) => {
        const bearer=sessionStorage.getItem("bkanent.access-token");
        if (!bearer) throw new Error("无当前登录");
        const headers={"Authorization":"Bearer "+bearer,"Content-Type":"application/json"};
        if (credential) headers["X-Ticket"]=credential;
        const r=await fetch(url,{method,headers,body:body===null?undefined:JSON.stringify(body)});
        return {status:r.status,cache:r.headers.get("Cache-Control"),value:await r.json()};
    }, {url,method,body,credential});
    return x;
}
function ok(x) {
    assert.ok(x.status === 200 && x.value?.success === true, "真实业务响应未成功");
    return x.value.data;
}
async function claim(page, purpose, target=scene) {
    const x=await api(page, target+"/credentials","POST",{purpose});
    const grant=ok(x);
    assert.ok(x.cache?.includes("no-store") && grant.purpose===purpose && grant.headerName==="X-Ticket"
        && typeof grant.credential==="string" && grant.credential.length===43);
    return grant;
}
async function invalid(page, credential) {
    const x=await api(page,scene,"GET",null,credential);
    assert.ok(x.status===200 && x.value?.success===false && x.value.code==="INTERVIEW_INVALID_CREDENTIAL");
}
async function revoke(creatorPage,grant,target=scene) {
    const x=await api(creatorPage,target+"/credentials/"+grant.credentialId,"DELETE");
    assert.ok(ok(x).revoked===true);
}
async function cannotRevoke(page,grant,target=scene) {
    const denied=await api(page,target+"/credentials/"+grant.credentialId,"DELETE");
    assert.ok(denied.status===200&&denied.value?.success===false&&denied.value.code==="PERMISSION_DENIED");
}
// 监播流是现有 GET 公开合同；当前访谈页面实际使用 POST 话轮 fetch 流，此处用同真实 browser 的 fetch 直接补测已有 READ 长流。
async function startReadStream(page,grant) {
    const first=await page.evaluate(async ({url,credential})=>{
        const bearer=sessionStorage.getItem("bkanent.access-token");
        const ctrl=new AbortController();
        const timer=setTimeout(()=>ctrl.abort(),85000);
        const response=await fetch(url,{headers:{Authorization:"Bearer "+bearer,"X-Ticket":credential,Accept:"text/event-stream"},signal:ctrl.signal});
        if (!response.ok || !response.headers.get("content-type")?.includes("text/event-stream")) throw new Error("监播流未建立");
        const reader=response.body.getReader(), decoder=new TextDecoder();
        window.__uvpc83Read={reader,decoder,ctrl,timer};
        let first="";
        while (!first.includes("\n\n") && !first.includes("\r\n\r\n")) {
            const x=await reader.read();
            if (x.done) break;
            first+=decoder.decode(x.value,{stream:true});
        }
        return first.includes("event:heartbeat") && first.includes("data:alive") ||
            first.includes("event: heartbeat") && first.includes("data: alive");
    },{url:scene+"/stream",credential:grant.credential});
    assert.ok(first,"未观察到实际 READ 长流心跳");
}
async function finishReadStream(page) {
    return page.evaluate(async ()=>{
        const s=window.__uvpc83Read;
        if (!s) throw new Error("无原长流");
        let remaining="";
        try{
            for(;;){
                const x=await s.reader.read();
                if(x.done) break;
                remaining+=s.decoder.decode(x.value,{stream:true});
                if(remaining.length>4000) throw new Error("流输出超过验收边界");
            }
            return {closed:true,endedAt:Date.now(),onlyHeartbeats:remaining.split(/\r?\n/).every(x=>!x || /^(event:\s*heartbeat|data:\s*alive)$/.test(x)),remaining:remaining.length};
        } finally {clearTimeout(s.timer);s.reader.releaseLock();delete window.__uvpc83Read;}
    });
}
async function noPersistentTicket(page, grants) {
    const found=await page.evaluate(({values,answer})=>{
        const stored=[...Object.values(localStorage),...Object.values(sessionStorage)];
        const keys=[...Object.keys(localStorage),...Object.keys(sessionStorage)];
        return stored.some(x=>values.some(v=>x.includes(v))||x.includes(answer)) ||
            keys.some(x=>x.startsWith("bkanent.interview-ticket.")||x.startsWith("bkanent.interview-turn.")) ||
            values.some(v=>location.href.includes(v));
    }, {values:grants.map(x=>x.credential),answer});
    assert.ok(!found,"票据或原回答不应持久化");
}
try {
    // 各自真实登录。持票/受访不授权，普通管理身份也必须另有明确专项。
    const creator=await ui("manager");
    const administrator=await ui("admin");
    const {page}=await ui("reader");
    const legitimateRead=page.waitForResponse(r=>new URL(r.url()).pathname===scene+"/credentials" &&
        r.request().method()==="POST" && r.request().postDataJSON()?.purpose==="READ");
    await page.getByRole("link",{name:"访谈会话 "+sid}).click();
    const readResponse=await legitimateRead;
    let readGrant=(await readResponse.json()).data;
    assert.ok(readResponse.status()===200 && readResponse.headers()["cache-control"]?.includes("no-store") && readGrant.purpose==="READ");
    // 只记录失败类别，不打印真实票据、原返回体或登录信息。服务器与浏览器采用不同的真实时区。
    assert.ok(typeof readGrant.expiresAt==="string" && readGrant.expiresAt.endsWith("Z"),"短票未返回绝对UTC截止");
    assert.ok(Date.parse(readGrant.expiresAt)>Date.now()&&Date.parse(readGrant.expiresAt)-Date.now()<=65000,"真实UTC短票期限不符合隔离配置");
    await page.getByText("上一次登记时你先做了什么？",{exact:true}).waitFor();
    const input=page.getByLabel("记录受访者的回答");
    assert.ok(await input.isEnabled());
    const wrong=await api(page,scene+"/credentials","POST",{purpose:"MANAGE"});
    assert.ok(wrong.status===403 && wrong.value.success===false);
    await noPersistentTicket(page,[readGrant]);
    await cannotRevoke(page,readGrant);
    await cannotRevoke(administrator.page,readGrant);
    assert.equal(String(ok(await api(page,scene,"GET",null,readGrant.credential)).sessionId),sid);
    // 浏览器正常离场仅关闭本次页面请求；原READ票、场次和参与关系仍有效。
    const priorRead=readGrant;
    let navigationDeletes=0;
    const observeNavigation=request=>{
        if(new URL(request.url()).pathname.startsWith(scene+"/credentials/")&&request.method()==="DELETE") navigationDeletes++;
    };
    page.on("request",observeNavigation);
    await page.goBack();
    await page.waitForURL(url=>url.pathname==="/interviews");
    await page.getByRole("link",{name:"访谈会话 "+sid}).waitFor();
    const priorProgress=ok(await api(page,scene,"GET",null,priorRead.credential));
    assert.equal(String(priorProgress.sessionId),sid);
    const reenter=page.waitForResponse(r=>new URL(r.url()).pathname===scene+"/credentials"&&
        r.request().method()==="POST"&&r.request().postDataJSON()?.purpose==="READ");
    await page.getByRole("link",{name:"访谈会话 "+sid}).click();
    const reentered=await reenter;
    readGrant=(await reentered.json()).data;
    assert.ok(reentered.status()===200&&readGrant.purpose==="READ"&&readGrant.credential!==priorRead.credential);
    await page.getByText("上一次登记时你先做了什么？",{exact:true}).waitFor();
    assert.ok(await input.isEnabled());
    const currentProgress=ok(await api(page,scene,"GET",null,priorRead.credential));
    assert.equal(currentProgress.status,priorProgress.status);
    page.off("request",observeNavigation);
    assert.equal(navigationDeletes,0);
    await noPersistentTicket(page,[priorRead,readGrant]);
    console.log("INTERVIEW_ADMIN_TICKET_NATIVE_RESPONDENT_AND_UNGRANTED_ADMIN_DENIED_LEAVE_RETURN_ORIGINAL_SCOPE_OK");
    // 仅使用无凭据含义的探测文本核既有 query 入口已关闭，绝不把实际票放进 URL。
    const oldQuery=await api(page,scene+"?ticket=fixture-no-credential");
    assert.ok(oldQuery.status===400&&oldQuery.value?.success===false);
    const writeResponse=page.waitForResponse(r=>new URL(r.url()).pathname===scene+"/credentials" &&
        r.request().method()==="POST" && r.request().postDataJSON()?.purpose==="RESPOND");
    const turnRequest=page.waitForRequest(r=>new URL(r.url()).pathname===scene+"/turns"&&r.method()==="POST");
    // 在真实 fetch 返回 Response 时观察流副本；原响应仍由页面原 ReadableStream 处理。
    // 避免流被页面读完后由 Chromium/CDP 再索取已释放的 body，不替换响应、不重发网络请求。
    await page.evaluate(({target,privateReply})=>{
        const originalFetch=window.fetch;
        const observed={count:0, result:null};
        window.__uvpc83TurnObserved=observed;
        window.fetch=async function(resource,init){
            const response=await originalFetch.call(this,resource,init);
            const url=typeof resource==="string"?new URL(resource,location.href):new URL(resource.url);
            if(url.origin===location.origin&&url.pathname===target&&init?.method==="POST"){
                observed.count++;
                if(observed.count===1){
                    const status=response.status, mime=response.headers.get("content-type")||"";
                    observed.result=response.clone().text().then(body=>({
                        status, sse:mime.includes("text/event-stream"),
                        rejected:body.includes("INTERVIEW_INVALID_CREDENTIAL"),
                        privateContent:body.includes(privateReply)
                    }),()=>({captureFailed:true}));
                }
            }
            return response;
        };
        observed.restore=()=>{window.fetch=originalFetch;delete window.__uvpc83TurnObserved;};
    },{target:scene+"/turns",privateReply:modelReply});
    await input.fill(answer);
    await page.getByRole("button",{name:"提交回答",exact:true}).click();
    const write=await writeResponse; const send=(await write.json()).data;
    assert.ok(write.status()===200 && write.headers()["cache-control"]?.includes("no-store") && send.purpose==="RESPOND");
    const actual=await turnRequest, headers=await actual.allHeaders(), reqId=headers["x-req-id"];
    assert.match(reqId,/^[a-f0-9-]{36}$/);
    assert.ok(new URL(actual.url()).search==="" && headers["x-ticket"]===send.credential && Boolean(headers.authorization)
        && actual.postDataJSON().idempotencyKey===reqId);
    await invalid(page,send.credential); // RESPOND 票不能替代 READ。
    const stop=Date.now()+7000;
    while(!existsSync(countFile)){assert.ok(Date.now()<stop,"实际模型未开始");await delay(25);}
    try {await revoke(creator.page,send);} finally {writeFileSync(release,"release\n");}
    const turn=await page.evaluate(async ()=>{
        const ob=window.__uvpc83TurnObserved;
        const deadline=Date.now()+18000;
        while(!ob?.result && Date.now()<deadline)
            await new Promise(resolve=>setTimeout(resolve,25));
        if(!ob?.result) throw new Error("未观察到页面实际话轮流");
        let timer;
        try{
            const result=await Promise.race([ob.result,new Promise((_,reject)=>{
                timer=setTimeout(()=>reject(new Error("未观察到真实话轮流结束")),18000);
            })]);
            return {...result,count:ob.count};
        } finally {clearTimeout(timer);ob.restore();}
    });
    assert.ok(turn.count===1 && turn.status===200 && turn.sse &&
        turn.rejected===true && turn.privateContent===false,"真实原流未证实失权后拒绝私有正文");
    await page.getByText(modelReply,{exact:true}).first().waitFor();
    const verified=ok(await api(page,scene+"/replies/"+reqId,"GET",null,readGrant.credential));
    assert.ok(verified.reqId===reqId&&verified.status==="COMPLETED"&&verified.reply===modelReply);
    await noPersistentTicket(page,[readGrant,send]);
    console.log("UVPC83_NATIVE_REAL_UI_LOGIN_OWN_SCENE_PURPOSE_AND_REVOKED_TURN_RECOVERY_OK");
    const adminBefore=ok(await api(administrator.page,"/api/auth/me"));
    const respondentBefore=ok(await api(page,"/api/auth/me"));
    const foreign=await ui("foreign");
    const foreignBefore=ok(await api(foreign.page,"/api/auth/me"));
    assert.equal(adminBefore.businessAdmin,true);
    assert.equal(respondentBefore.businessAdmin,false);
    assert.equal(foreignBefore.businessAdmin,false);
    const foreignGrantsPath="/api/auth/authorization/users/87007303/roles";
    const grantShape=rows=>rows.map(g=>[g.roleId,g.validFrom??null,g.validUntil??null]).sort((a,b)=>a[0]-b[0]);
    const grantsResponse=await api(administrator.page,foreignGrantsPath);
    assert.ok(grantsResponse.status===200&&Array.isArray(grantsResponse.value));
    const originalGrants=grantsResponse.value;
    assert.deepEqual(grantShape(originalGrants),[[87007301,null,null]]);
    const scopeProbe=await claim(page,"READ");
    const unrelated=await claim(page,"READ",otherScene);
    await cannotRevoke(foreign.page,scopeProbe); // 原别店经纪人不是本场创建人。
    await cannotRevoke(creator.page,unrelated,otherScene); // 本场发起人的原权限不越另一真实创建人场次。
    // 本轮专用合成角色仅配置一个新目录码，不依赖角色名称或管理员身份；不改原真实角色定义。
    const roleDefinition={code:"INTERVIEW_TICKET_REVOKE_QA",name:"合成专属撤票",description:"仅本轮隔离验证",
        active:true,assignable:true,roleType:"JOB",permissionCodes:[revokePermission]};
    const createdRole=await api(administrator.page,rolesPath,"POST",roleDefinition);
    assert.ok(createdRole.status===200 && Number.isSafeInteger(createdRole.value?.targetId) && createdRole.value.targetId>0);
    const roleId=createdRole.value.targetId;
    managementResult(createdRole,roleId);
    let roleRows=(await roles(administrator.page)).filter(r=>r.id===roleId);
    assert.equal(roleRows.length,1); assert.deepEqual(roleRows[0].permissionCodes,[revokePermission]);
    const exactGrants=[...originalGrants,{roleId,validFrom:null,validUntil:null}];
    const foreignGrant=managementResult(await api(administrator.page,foreignGrantsPath,"PUT",{grants:exactGrants}),87007303);
    const foreignGranted=await exactRevision(foreign.page,foreignGrant,87007303,foreignBefore);
    assert.equal(foreignGranted.businessAdmin,false);
    const foreignReadDenied=await api(foreign.page,scene+"/credentials","POST",{purpose:"READ"});
    assert.ok(foreignReadDenied.status===403&&foreignReadDenied.value?.success===false);
    const extraTicket=await claim(page,"READ");
    await revoke(foreign.page,extraTicket);
    await invalid(page,extraTicket.credential);
    const stillOther=await claim(page,"READ",otherScene);
    assert.equal(String(ok(await api(page,otherScene,"GET",null,stillOther.credential)).sessionId),otherSid);
    const foreignReturn=managementResult(await api(administrator.page,foreignGrantsPath,"PUT",{grants:originalGrants}),87007303);
    assert.equal((await exactRevision(foreign.page,foreignReturn,87007303,foreignGranted)).businessAdmin,false);
    const currentGrants=await api(administrator.page,foreignGrantsPath);
    assert.ok(currentGrants.status===200); assert.deepEqual(grantShape(currentGrants.value),grantShape(originalGrants));
    const afterForeign=await claim(page,"READ");
    await cannotRevoke(foreign.page,afterForeign);
    managementResult(await api(administrator.page,rolesPath+"/"+roleId,"PUT",{...roleDefinition,permissionCodes:[]}),roleId);
    managementResult(await api(administrator.page,rolesPath+"/"+roleId,"DELETE"),roleId);
    console.log("INTERVIEW_ADMIN_TICKET_NATIVE_NON_ADMIN_EXPLICIT_ROLE_PERMISSION_CROSS_SCENE_AND_WITHDRAWAL_OK");
    // 原无专属权限管理员与普通持票人均真实被拒；后续明确执行者另走同一原业务。
    const adminRoles=(await roles(administrator.page)).filter(r=>r.code==="PLATFORM_ADMIN");
    assert.equal(adminRoles.length,1);
    const adminRole=adminRoles[0], adminOriginal=[...adminRole.permissionCodes].sort();
    assert.deepEqual(adminOriginal,["auth.roles.manage","auth.users.manage"]);
    const adminRolePath=rolesPath+"/platform-administrator/permissions";
    const adminGrantResult=managementResult(await api(administrator.page,adminRolePath,"PUT",
        {permissionCodes:[...adminOriginal,revokePermission]}),adminRole.id);
    const adminGranted=await exactRevision(administrator.page,adminGrantResult,87007304,adminBefore);
    assert.equal(adminGranted.businessAdmin,true);
    const currentAdmins=(await roles(administrator.page)).filter(r=>r.id===adminRole.id);
    assert.equal(currentAdmins.length,1);
    assert.deepEqual([...currentAdmins[0].permissionCodes].sort(),[...adminOriginal,revokePermission].sort());
    // 管理撤票并不授权借本人名义领取别人的 READ/MANAGE 或读取私有场次。
    for (const purpose of ["READ","MANAGE"]) {
        const claimDenied=await api(administrator.page,scene+"/credentials","POST",{purpose});
        assert.ok(claimDenied.status===403&&claimDenied.value?.success===false);
    }
    const unrelatedCheck=await claim(page,"READ",otherScene);
    assert.equal(String(ok(await api(page,otherScene,"GET",null,unrelatedCheck.credential)).sessionId),otherSid);
    // 另一实际场次的票不与本场票混用。
    const scopeTicket=await claim(page,"READ");
    const wrongScene=await api(administrator.page,otherScene+"/credentials/"+scopeTicket.credentialId,"DELETE");
    assert.ok(wrongScene.status===200&&wrongScene.value?.success===false&&wrongScene.value.code==="INTERVIEW_CREDENTIAL_NOT_FOUND");
    assert.equal(String(ok(await api(page,scene,"GET",null,scopeTicket.credential)).sessionId),sid);
    console.log("INTERVIEW_ADMIN_TICKET_NATIVE_EXPLICIT_ROLE_AUTH_REQUIRED_AND_EXACT_SCENE_SCOPE_OK");
    const rev=await claim(page,"READ"); await startReadStream(page,rev);
    const unrelatedFresh=await claim(page,"READ",otherScene);
    await revoke(administrator.page,rev);
    const replay=await api(administrator.page,scene+"/credentials/"+rev.credentialId,"DELETE");
    assert.ok(replay.status===200&&replay.value?.success===false&&replay.value.code==="INTERVIEW_CREDENTIAL_NOT_FOUND");
    assert.equal(String(ok(await api(page,otherScene,"GET",null,unrelatedFresh.credential)).sessionId),otherSid);
    const revoked=await finishReadStream(page);
    assert.ok(revoked.closed&&revoked.onlyHeartbeats&&revoked.remaining===0);
    await invalid(page,rev.credential);
    const expired=await claim(page,"READ");
    // 真实服务接受隔离 TTL=1 分钟；自然流逝，未直接改DB到期值或浏览器时间。
    const expiryAt=Date.parse(expired.expiresAt);
    assert.ok(Number.isFinite(expiryAt)&&expiryAt-Date.now()>35000&&expiryAt-Date.now()<65000);
    // 原签名请求自己的 freshness 可能早于短票期限。待真实短票只剩约19秒后另发一次合法 READ，
    // 使其短票截止位于新请求的新鲜窗口内；仍有一次15秒真心跳，随后自然到期。
    await delay(Math.max(0,expiryAt-Date.now()-19000));
    await startReadStream(page,expired);
    const ended=await finishReadStream(page);
    assert.ok(ended.closed&&ended.onlyHeartbeats&&ended.endedAt>=expiryAt-1000&&ended.endedAt<expiryAt+20000);
    await invalid(page,expired.credential);
    // 合法管理员只撤尚有效的票；已自然到期的票不被写成人为撤销。
    const elapsedTicket=await api(administrator.page,scene+"/credentials/"+expired.credentialId,"DELETE");
    assert.ok(elapsedTicket.status===200&&elapsedTicket.value?.success===false&&elapsedTicket.value.code==="INTERVIEW_CREDENTIAL_NOT_FOUND");
    const adminRestored=managementResult(await api(administrator.page,adminRolePath,"PUT",{permissionCodes:adminOriginal}),adminRole.id);
    assert.equal((await exactRevision(administrator.page,adminRestored,87007304,adminGranted)).businessAdmin,true);
    const afterAdmins=(await roles(administrator.page)).filter(r=>r.id===adminRole.id);
    assert.equal(afterAdmins.length,1); assert.deepEqual([...afterAdmins[0].permissionCodes].sort(),adminOriginal);
    await noPersistentTicket(page,[readGrant,send,rev,expired,extraTicket,scopeProbe,unrelated,stillOther,afterForeign,unrelatedCheck,scopeTicket,unrelatedFresh]);
    const newRead=page.waitForResponse(r=>new URL(r.url()).pathname===scene+"/credentials"&&r.request().method()==="POST"&&r.request().postDataJSON()?.purpose==="READ");
    await page.reload();
    const fresh=(await (await newRead).json()).data;
    assert.ok(fresh.purpose==="READ"&&fresh.credential!==expired.credential);
    await cannotRevoke(administrator.page,fresh);
    assert.equal(String(ok(await api(page,scene,"GET",null,fresh.credential)).sessionId),sid);
    const readAgain=ok(await api(page,scene+"/replies/"+reqId,"GET",null,fresh.credential));
    assert.ok(readAgain.reqId===reqId&&readAgain.status==="COMPLETED"&&readAgain.reply===verified.reply);
    await noPersistentTicket(page,[priorRead,readGrant,send,rev,expired,fresh]);
    console.log("UVPC83_NATIVE_REAL_BROWSER_FETCH_READ_STREAM_REVOKED_EXPIRED_RECLAIM_OK");
    await foreign.page.reload();
    await foreign.page.getByRole("link",{name:"访谈会话 "+otherSid}).waitFor();
    assert.equal(await foreign.page.getByRole("link",{name:"访谈会话 "+sid}).count(),0);
    const denied=await api(foreign.page,scene+"/credentials","POST",{purpose:"READ"});
    assert.ok(denied.status===403&&denied.value.success===false);
    await cannotRevoke(foreign.page,fresh);
    await foreign.context.close();
    // 仅入本轮私有临时合成编号及当前审核版本，不保存任何票原值。
    const creatorFacts=ok(await api(creator.page,"/api/auth/me"));
    const ids=[send.credentialId,rev.credentialId,extraTicket.credentialId,expired.credentialId,unrelatedFresh.credentialId].map(String);
    assert.ok(ids.every(x=>/^[1-9][0-9]*$/.test(x))&&new Set(ids).size===5);
    writeFileSync(path.join(dir,"uvpc-ticket-authorized-revocations.json"),JSON.stringify({
        ids, sid,otherSid,creatorRevision:creatorFacts.permissionRevision,adminRevision:adminGranted.permissionRevision,foreignRevision:foreignGranted.permissionRevision
    }));
    console.log("INTERVIEW_ADMIN_TICKET_NATIVE_ACTIVE_CROSS_SCENE_REVOCATION_NATURAL_EXPIRY_AND_ROLE_WITHDRAWAL_OK");
    await creator.context.close();
    await administrator.context.close();
    assert.ok(readFileSync(countFile,"utf8").trim().split("\n").length===1);
    console.log("UVPC83_NATIVE_REAL_BROWSER_OUTSIDER_NO_ORIGINAL_SCENE_OR_PRIVATE_CREDENTIAL_OK");
} finally {
    // 防止验收失败后本次合成替身一直等待，原请求由本域如实处理；不重放业务动作。
    if (!existsSync(release)) writeFileSync(release,"release\n");
    await browser.close();
}
