import assert from "node:assert/strict";
import { readFile, mkdtemp, writeFile, rm } from "node:fs/promises";
import { stripTypeScriptTypes } from "node:module";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const [, , port, pass, target, frontend] = process.argv;
assert.deepEqual((await readFile("/proc/net/dev", "utf8")).trim().split("\n").slice(2).map(line => line.trim().split(":")[0]), ["lo"]);
assert.match(port, /^[0-9]{1,5}$/);
assert(+port >= 1025 && +port <= 65535);
const origin = `http://127.0.0.1:${port}`;
const metadata = JSON.parse(await readFile(target, "utf8"));
const password = (await readFile(pass, "utf8")).trim();
async function login(username) {
  const res = await fetch(origin + "/auth/login", {
    method: "POST", redirect: "error",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ username, password }),
  });
  const result = await res.json();
  assert.equal(res.status, 200, String(result.code));
  assert.equal(result.success, true);
  assert(result.data.accessToken);
  return result.data.accessToken;
}

// 启动探活只读不存在的记录，等冷启动签发稳定；下方正式断言不重试。
async function awaitSignedReadiness(token) {
  const path = "/marketing/publication/losses/00000000-0000-0000-0000-000000000000";
  let consecutive = 0;
  for (let attempt = 0; attempt < 12; attempt++) {
    const res = await fetch(origin + path, {
      redirect: "error", signal: AbortSignal.timeout(10000),
      headers: { Authorization: `Bearer ${token}` },
    });
    await res.arrayBuffer();
    if (res.status === 404 && res.headers.get("cache-control") === "no-store") {
      if (++consecutive === 2) return;
    } else {
      assert.equal(res.status, 503, "签名探活返回了非暂不可用的意外结果");
      consecutive = 0;
    }
    await new Promise(resolve => setTimeout(resolve, 500));
  }
  assert.fail("签名只读探活未就绪");
}

// 只适配 Node 的编译环境与会话存储；保留前端 HTTP 实现，不替换 fetch 或响应。
const work = await mkdtemp(join(tmpdir(), "site-loss-frontend-"));
let vite;
try {
  process.env.VITE_DEV_PROXY_TARGET = origin;
  const { createServer } = await import(pathToFileURL(join(frontend, "node_modules/vite/dist/node/index.js")).href);
  // 沿用前端自己的 /api 重写规则；只绑定回环地址并停用文件监视。
  vite = await createServer({ root: frontend, configFile: join(frontend, "vite.config.ts"),
    server: { host: "127.0.0.1", port: 0, watch: null } });
  await vite.listen();
  const frontPort = vite.httpServer.address().port;
  const frontendApi = `http://127.0.0.1:${frontPort}/api`;
  const http = await readFile(join(frontend, "src/api/http.ts"), "utf8");
  assert.equal(http.split("import.meta.env.VITE_API_BASE_URL").length, 2);
  const api = await readFile(join(frontend, "src/api/publicationLoss.ts"), "utf8");
  await writeFile(join(work, "http.mjs"), stripTypeScriptTypes(
    http.replace("import.meta.env.VITE_API_BASE_URL", JSON.stringify(frontendApi)), { mode: "transform" }));
  await writeFile(join(work, "publicationLoss.mjs"), stripTypeScriptTypes(
    api.replace('from "./http"', 'from "./http.mjs"'), { mode: "transform" }));
  let accessToken = await login("pilot-agent");
  await awaitSignedReadiness(accessToken);
  globalThis.sessionStorage = { getItem: key => key === "bkanent.access-token" ? accessToken : null };
  const { publicationLossApi } = await import(pathToFileURL(join(work, "publicationLoss.mjs")).href);
  const sig = () => AbortSignal.timeout(12000);
  const page = await publicationLossApi.list(String(metadata.accountId), null, sig());
  assert.deepEqual(page.items.map(item => item.lossId).sort(), [metadata.removed, metadata.pending].sort());
  const removed = await publicationLossApi.detail(metadata.removed, sig());
  const pending = await publicationLossApi.detail(metadata.pending, sig());
  assert.equal(removed.status, "IMAGE_REMOVED");
  assert.equal(pending.status, "PENDING");
  assert.equal(removed.receiptId, metadata.removedReceipt);
  assert.equal(pending.receiptId, metadata.pendingReceipt);
  for (const item of [removed, pending]) {
    assert.equal(new Date(item.deadline).getTime(), new Date(metadata.deadline).getTime());
    assert.equal(new Date(item.deadline).getTime() - new Date(item.lostAt).getTime(), 72 * 3600 * 1000);
  }
  assert(removed.evidence);
  assert(!pending.evidence);
  accessToken = await login("pilot-site-peer");
  const peerPage = await publicationLossApi.list(String(metadata.accountId), null, sig());
  assert.deepEqual(peerPage.items, []);
  await assert.rejects(publicationLossApi.detail(metadata.removed, sig()), error => error.status === 404);
  accessToken = null;
  await assert.rejects(publicationLossApi.detail(metadata.removed, sig()), error => error.status === 401);
  console.log("FRONTEND_REAL_GATEWAY_SITE_LOSS_OWNER_AND_PEER_OK");
} finally {
  await vite?.close();
  await rm(work, { recursive: true, force: true });
}
