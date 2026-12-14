import assert from "node:assert/strict";
import { readFile, mkdtemp, writeFile, rm } from "node:fs/promises";
import { stripTypeScriptTypes } from "node:module";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { pathToFileURL } from "node:url";

const [, , port, frontendPath] = process.argv;
assert.deepEqual((await readFile("/proc/net/dev", "utf8")).trim().split("\n").slice(2)
  .map(line => line.trim().split(":")[0]), ["lo"]);
assert.match(port, /^[0-9]{1,5}$/);
assert(+port >= 1025 && +port <= 65535);
const frontend = resolve(frontendPath);
process.stdin.setEncoding("utf8");
let input = "";
for await (const chunk of process.stdin) input += chunk;
const { token, route, plan, command } = JSON.parse(input);
const routeMatch = /^\/agent\/supervisor\/marketing-publication-runs\/([A-Za-z0-9_.:-]+)$/.exec(route);
assert(routeMatch && token && command.type === "PUBLISH");
assert.equal(plan.deliveryMode, "ROCKETMQ");
const work = await mkdtemp(join(tmpdir(), "onsale-mq-frontend-"));
let vite;
try {
  // 只补 Node 没有的环境与会话接口；真实前端客户端走 Vite /api 与真实 Gateway。
  process.env.VITE_DEV_PROXY_TARGET = `http://127.0.0.1:${port}`;
  const { createServer } = await import(pathToFileURL(join(frontend, "node_modules/vite/dist/node/index.js")).href);
  vite = await createServer({ root: frontend, configFile: join(frontend, "vite.config.ts"), logLevel: "silent",
    server: { host: "127.0.0.1", port: 0, watch: null } });
  await vite.listen();
  const sameOrigin = `http://127.0.0.1:${vite.httpServer.address().port}/api`;
  const http = await readFile(join(frontend, "src/api/http.ts"), "utf8");
  const publication = await readFile(join(frontend, "src/api/marketingPublication.ts"), "utf8");
  assert.equal(http.split("import.meta.env.VITE_API_BASE_URL").length, 2);
  await writeFile(join(work, "http.mjs"), stripTypeScriptTypes(
    http.replace("import.meta.env.VITE_API_BASE_URL", JSON.stringify(sameOrigin)), { mode: "transform" }));
  await writeFile(join(work, "publication.mjs"), stripTypeScriptTypes(
    publication.replace('from "./http"', 'from "./http.mjs"'), { mode: "transform" }));
  globalThis.sessionStorage = { getItem: key => key === "bkanent.access-token" ? token : null };
  const { marketingPublicationApi, verifiedQueueReceipt } = await import(pathToFileURL(join(work, "publication.mjs")).href);
  const signal = () => AbortSignal.timeout(25000);
  // 就绪只读探测不存在的运行；超时不能重送确认，也不能用新请求键补发。
  let ready = false;
  for (let ix = 0; ix < 8 && !ready; ix++) {
    try {
      await marketingPublicationApi.run("onsale-frontend-readiness-no-such-run", signal());
      assert.fail("探活必须是独立、不存在的运行");
    } catch (e) {
      if (e.status === 404) ready = true;
      else if (e.status === 503 && e.code === "AUTHORIZATION_UNAVAILABLE")
        await new Promise(resolve => setTimeout(resolve, 700));
      else throw e;
    }
  }
  assert(ready);
  const prepared = await marketingPublicationApi.run(routeMatch[1], signal());
  assert.equal(prepared.status, "WAITING_CONFIRMATION");
  assert.deepEqual(prepared.plan, plan);
  assert.equal(prepared.approval?.approvalId, command.approvalId);
  assert.deepEqual(prepared.approval?.subject, command.subject);
  assert(prepared.approval.allowedDecisions.includes("PUBLISH"));
  assert(Date.parse(prepared.approval.expiresAt) > Date.now());
  console.error("FRONTEND_ONSALE_ONE_CONFIRM_BEGIN");
  const result = await marketingPublicationApi.command(routeMatch[1], command, signal());
  const receipt = verifiedQueueReceipt(result);
  assert(receipt, "只有确切原回执才能判定已入队");
  assert.deepEqual(result.plan, plan);
  assert.equal(receipt.queueMessageKey, receipt.attemptId);
  const current = await marketingPublicationApi.run(routeMatch[1], signal());
  assert.deepEqual(verifiedQueueReceipt(current), receipt);
  console.log(JSON.stringify(result));
} finally {
  await vite?.close();
  await rm(work, { recursive: true, force: true });
}
