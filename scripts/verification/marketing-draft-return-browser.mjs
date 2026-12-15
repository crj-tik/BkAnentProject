import assert from "node:assert/strict";
import {createHash} from "node:crypto";
import {readFile, writeFile, stat} from "node:fs/promises";
import {createServer, request as forward} from "node:http";
import {extname, resolve} from "node:path";

const [port, passfile, originFile, stateFile] = process.argv.slice(2);
assert.match(port,/^[1-9][0-9]{0,4}$/);
assert.deepEqual((await readFile("/proc/net/dev","utf8")).trim().split("\n").slice(2).map(s=>s.split(":")[0].trim()),["lo"]);
assert.equal((await stat(passfile)).mode & 0o077,0);
const {runId}=JSON.parse(await readFile(originFile,"utf8"));
assert.match(runId,/^[a-z0-9-]{1,80}$/);
const {oldRef, oldId, reason, assets}=JSON.parse(await readFile(stateFile,"utf8"));
const dist=resolve(process.env.BK_IMAGE_DRAFT_FRONTEND_DIST);
const base="/agent/supervisor/marketing-draft-runs/"+runId;
const approvals="/agent/studio/v1/marketing-draft-approvals";
const images="/marketing/draft-images";
const commands=[], selections=[], forbidden=[];
const previews=new Map();
const server=createServer(async(req,res)=>{
  const url=new URL(req.url,"http://localhost");
  if (url.pathname.startsWith("/api/")){
    const path=url.pathname.slice(4), get=req.method==="GET", post=req.method==="POST";
    const readable=get&&(["/auth/me","/auth/roles",base,approvals,images+"/library",images+"/selections"].includes(path)
      || path.startsWith(approvals+"/") || path.startsWith(images+"/library/") || path.startsWith(images+"/drafts/"));
    const writable=post&&(["/auth/login",base+"/commands",images+"/selections"].includes(path));
    if(!readable&&!writable){if(!get)forbidden.push(path);res.writeHead(405).end();return;}
    const rpc=forward({hostname:"127.0.0.1",port:Number(port),method:req.method,path:path+url.search,
      headers:{...req.headers,host:"127.0.0.1:"+port,"accept-encoding":"identity"}},up=>{
      if(get&&up.statusCode===200&&up.headers["content-type"]==="image/png"&&path.includes("/reviews/")){
        const digest=createHash("sha256");let prefix=Buffer.alloc(0),size=0;
        up.on("data",bytes=>{
          digest.update(bytes);size+=bytes.length;
          if(prefix.length<8)prefix=Buffer.concat([prefix,bytes.subarray(0,8-prefix.length)]);
        });
        up.on("end",()=>previews.set(url.pathname,{sha:digest.digest("hex"),prefix,size}));
      }
      res.writeHead(up.statusCode,up.headers);up.pipe(res);
    });
    rpc.on("error",()=>{if(!res.headersSent)res.writeHead(502);res.end();});
    req.pipe(rpc);return;
  }
  const path=url.pathname.startsWith("/assets/")||url.pathname.startsWith("/design-assets/")?resolve(dist,"."+url.pathname):dist+"/index.html";
  if(!path.startsWith(dist+"/")){res.writeHead(404).end();return;}
  try { const body=await readFile(path);res.writeHead(200,{"content-type":({".html":"text/html",".js":"text/javascript",
    ".css":"text/css",".webp":"image/webp"})[extname(path)]||"application/octet-stream"}).end(body);}
  catch {res.writeHead(404).end();}
});
await new Promise(done=>server.listen(0,"127.0.0.1",done));
const host="http://127.0.0.1:"+server.address().port;
let browser;
try{
  const {chromium}=await import(process.env.PLAYWRIGHT_MODULE||"playwright");
  browser=await chromium.launch({executablePath:process.env.CHROMIUM_BIN,args:["--no-sandbox","--disable-dev-shm-usage"]});
  const ctx=await browser.newContext({serviceWorkers:"block"});
  await ctx.route("**/*",route=>new URL(route.request().url()).origin===host?route.continue():route.abort());
  const page=await ctx.newPage();
  page.on("request",r=>{
    if(r.method()!=="POST")return;
    const p=new URL(r.url()).pathname;
    if(p==="/api"+base+"/commands")commands.push(r.postDataJSON());
    if(p==="/api"+images+"/selections")selections.push(r.postDataJSON());
  });
  async function response(path,method){
    const r=await page.waitForResponse(r=>new URL(r.url()).pathname==="/api"+path&&r.request().method()===method);
    const payload=await r.json();
    assert.equal(r.status(),200,method+" "+path+" "+(payload.code||""));
    return payload.data;
  }
  async function submit(button){
    const done=response(base+"/commands","POST");
    await button.click();return done;
  }
  await page.goto(host+"/tools/marketing/drafts/"+runId);
  await page.getByLabel("账号",{exact:true}).fill("pilot-agent");
  await page.getByLabel("密码",{exact:true}).fill((await readFile(passfile,"utf8")).trim());
  const opened=response(base,"GET");
  await page.getByRole("button",{name:"登录 Studio"}).click();
  assert.equal((await opened).approvalId,oldId);
  const review=page.getByRole("region",{name:"审核决定"});
  const approve=review.getByRole("button",{name:"确认此版草稿（不发布）"});
  await page.getByRole("img",{name:"经审核的 AI示意图预览"}).waitFor();
  const oldButton=await approve.elementHandle(), oldForm=await review.locator("form").elementHandle();
  await review.getByLabel(/退回理由/).fill(reason);
  const returned=await submit(review.getByRole("button",{name:"退回修改"}));
  assert.equal(returned.status,"FAILED");
  assert.deepEqual(returned.draft.ref,oldRef);
  await page.getByText("本版退回原因："+reason,{exact:true}).waitFor();
  const clear=page.getByRole("button",{name:"清旧图并保存新修订（不送审）"});
  assert(await clear.isDisabled());
  await page.getByLabel(/正文（最多/).fill("补充合成四室户型的在售说明。");
  await page.getByLabel("清除新修订的旧选图，保留已退回的原图文").check();
  const saved=await submit(clear);
  await page.getByRole("heading",{name:"已保存，尚未送审"}).waitFor();
  assert.equal(saved.status,"SAVED");assert.equal(saved.draft.ref.revision,oldRef.revision+1);
  assert.deepEqual(saved.draft.assetRefs,[]);assert(!saved.approvalId);
  assert.equal(await review.count(),0);assert.equal(commands.length,2);assert.equal(selections.length,0);
  const library=page.getByRole("region",{name:"站内素材库"});
  await library.getByRole("button",{name:"读取素材库首页"}).click();
  await library.getByRole("listitem").filter({hasText:assets[1].assetId}).getByRole("button",{name:"预览当前发布版"}).click();
  await library.getByRole("img",{name:"当前发布版第 1 版预览"}).waitFor();
  const selected=response(images+"/selections","POST");
  await library.getByRole("button",{name:"选入当前营销草稿"}).click();await selected;
  await library.getByText(/已将发布版第 1 版选入/).waitFor();
  assert.equal(commands.length,2);assert.equal(selections.length,1);
  assert.equal(selections[0].image.imageUuid,assets[1].assetId);
  const preview=page.waitForResponse(r=>r.request().method()==="GET" &&
    new URL(r.url()).pathname.startsWith("/api"+images+"/drafts/"+oldRef.contentId+"/reviews/") &&
    new URL(r.url()).pathname.endsWith("/images/"+assets[1].assetId));
  const pending=await submit(page.getByRole("button",{name:"将已选图文送审"}));
  assert.equal(pending.status,"WAITING_HUMAN");assert.notEqual(pending.approvalId,oldId);
  await page.getByRole("img",{name:"经审核的 AI示意图预览"}).waitFor();
  await oldButton.evaluate(e=>e.dispatchEvent(new MouseEvent("click",{bubbles:true})));
  await oldForm.evaluate(e=>e.dispatchEvent(new Event("submit",{bubbles:true,cancelable:true})));
  await page.evaluate(()=>new Promise(done=>requestAnimationFrame(()=>requestAnimationFrame(done))));
  assert.equal(commands.length,3);
  // 带标预览只在待审时可读，批准结束后从冷账本核对这一份真实响应字节。
  const reviewedImage=await preview;
  assert.equal(reviewedImage.status(),200);assert.equal(reviewedImage.headers()["content-type"],"image/png");
  await reviewedImage.finished();
  const previewPath=new URL(reviewedImage.url()).pathname;
  const evidence=previews.get(previewPath);
  assert(evidence?.size>8,"真 Gateway 未返回带标 PNG 字节");
  assert.deepEqual(evidence.prefix,Buffer.from([137,80,78,71,13,10,26,10]));
  const previewHash=evidence.sha;
  const approved=await submit(approve);
  await page.getByRole("heading",{name:"草稿已确认，未发布"}).waitFor();
  assert.equal(approved.status,"APPROVED");assert.deepEqual(approved.draft.assetRefs,[assets[1]]);
  assert.equal(approved.draft.ref.revision,oldRef.revision+2);
  const ref=approved.draft.ref;
  assert.equal(previewPath,"/api"+images+"/drafts/"+ref.contentId+"/reviews/"+ref.revision+"/"+ref.contentHash+"/images/"+assets[1].assetId);
  assert.deepEqual(commands.map(x=>x.type),["DECIDE","SAVE","SUBMIT_WITH_IMAGES","DECIDE"]);
  assert.equal(commands[1].clearImages,true);assert.equal(commands[3].approvalId,pending.approvalId);
  assert.deepEqual(forbidden,[]);
  const reload=response(base,"GET");await page.reload();assert.deepEqual((await reload).draft.ref,approved.draft.ref);
  await page.getByRole("heading",{name:"草稿已确认，未发布"}).waitFor();
  await writeFile(stateFile,JSON.stringify({commands,returned,saved,pending,approved,previewHash}));
  console.log("MARKETING_DRAFT_RETURN_TRUE_CHROMIUM_WRITE_OK");
}finally{
  await browser?.close();server.closeAllConnections?.();await new Promise(done=>server.close(done));
}
