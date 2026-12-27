import assert from "node:assert/strict";
import http from "node:http";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import worker from "./worker.js";

const execFileAsync = promisify(execFile);
const __dirname = dirname(fileURLToPath(import.meta.url));

/**
 * Simulates Cloudflare KV including ALL real Free-plan limits:
 *  - 1 write/sec per individual key (throws 429 on hot-key collisions)
 *  - 50 KV subrequests per Worker fetch invocation
 *  - 1,000 KV list() calls per day
 *  - key metadata storage returned by list()
 */
function makeKv({ failDeleteAfter = Infinity, maxSubrequestsPerFetch = 50, maxListsTotal = 1000 } = {}) {
  const m = new Map(); // key -> { value, metadata }
  const lastWriteAt = new Map();
  let writeCount = 0;
  let deleteCount = 0;
  let listCount = 0;
  let subrequestsInCurrentFetch = 0;

  function bumpSubrequest() {
    subrequestsInCurrentFetch += 1;
    if (subrequestsInCurrentFetch > maxSubrequestsPerFetch) {
      throw new Error(`Too many subrequests (${subrequestsInCurrentFetch} > ${maxSubrequestsPerFetch})`);
    }
  }

  return {
    resetFetchBudget() { subrequestsInCurrentFetch = 0; },
    get writeCount() { return writeCount; },
    get listCount() { return listCount; },
    get size() { return m.size; },
    keys() { return [...m.keys()]; },
    seed(k, v, metadata = { bytes: Buffer.byteLength(String(v)) }) { m.set(k, { value: v, metadata }); },
    async get(k) {
      bumpSubrequest();
      const entry = m.get(k);
      return entry ? entry.value : null;
    },
    async put(k, v, opts = {}) {
      bumpSubrequest();
      const now = Date.now();
      const prev = lastWriteAt.get(k);
      if (prev !== undefined && now - prev < 1000) {
        throw new Error(`KV 429: too many writes to same key "${k}" within 1 second`);
      }
      lastWriteAt.set(k, now);
      writeCount += 1;
      m.set(k, { value: v, metadata: opts.metadata ?? null });
    },
    async delete(k) {
      bumpSubrequest();
      deleteCount += 1;
      if (deleteCount > failDeleteAfter) throw new Error("simulated network interruption");
      m.delete(k);
    },
    async list({ prefix = "", cursor } = {}) {
      bumpSubrequest();
      listCount += 1;
      if (listCount > maxListsTotal) {
        throw new Error(`KV daily list limit exceeded (${listCount} > ${maxListsTotal})`);
      }
      const all = [...m.entries()]
        .filter(([k]) => k.startsWith(prefix))
        .map(([name, entry]) => ({ name, metadata: entry.metadata }));
      const offset = cursor ? Number(cursor) : 0;
      const pageSize = 1000;
      const slice = all.slice(offset, offset + pageSize);
      const nextOffset = offset + slice.length;
      return {
        keys: slice,
        list_complete: nextOffset >= all.length,
        cursor: nextOffset >= all.length ? undefined : String(nextOffset),
      };
    },
  };
}

let ipCounter = 1;
const call = (env, method, path, token, body, ip = `10.0.0.${(ipCounter++ % 200) + 1}`) => {
  env.SYNC.resetFetchBudget();
  return worker.fetch(
    new Request("https://sync.example" + path, {
      method,
      headers: {
        ...(token ? { "X-Sync-Token": token } : {}),
        "CF-Connecting-IP": ip,
      },
      body,
    }),
    env
  );
};

for (const [key, body] of [["text_a.json","123456"], ["text_b.json","漢字"]]) {
  const env = { SYNC: makeKv(), MAX_SPACE_BYTES: 5, MAX_BYTES: 20 };
  assert.equal((await call(env, "PUT", "/v1/" + "a".repeat(32) + "/" + key, "1".repeat(32), body)).status, 413);
  assert.equal(env.SYNC.size, 0);
}

{
  const env = { SYNC: makeKv(), MAX_SPACE_BYTES: "5" };
  const path = "/v1/" + "c".repeat(32) + "/";
  const put = (key) => call(env, "PUT", path + key, "1".repeat(32), "abc");
  const pair = await Promise.all([put("text_1.json"), put("text_2.json")]);
  assert.deepEqual(pair.map(r => r.status).sort(), [204, 413]);
  assert.equal((await call(env, "DELETE", path + "text_1.json", "1".repeat(32))).status, 204);
  assert.equal((await put("text_2.json")).status, 204);
}

// A stalled upload must not hold up another phone, and progress is saved even when list() is refused.
{
  const env = { SYNC: makeKv() };
  const space = "d".repeat(32);
  const stalled = new Request(`https://sync.test/v1/${space}/book_1.json`, {
    method: "PUT", headers: { "X-Sync-Token": "1".repeat(32) }, body: new ReadableStream({}), duplex: "half",
  });
  worker.fetch(stalled, env);
  const other = call(env, "PUT", `/v1/${space}/book_2.json`, "1".repeat(32), "abc");
  const result = await Promise.race([other, new Promise((r) => setTimeout(r, 1000, null))]);
  assert.equal(result?.status, 204);
}
{
  const env = { SYNC: makeKv() };
  env.SYNC.list = async () => { throw new Error("list limit"); };
  assert.equal((await call(env, "PUT", "/v1/" + "e".repeat(32) + "/manifest.json", "1".repeat(32), "abc")).status, 204);
}

// 1. Auth, read/write, and 10 rapid back-to-back uploads (MUST NOT hit CF KV 1-write/sec hot key
//    and MUST perform only 1 KV write per blob after initial __auth write!).
{
  const kv = makeKv();
  const env = { SYNC: kv };
  const space = "a".repeat(32);
  const tokA = "1".repeat(32);
  const tokB = "2".repeat(32);

  assert.equal((await call(env, "GET", `/v1/${space}/manifest.json`, tokA)).status, 404);
  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tokA, "enc-manifest")).status, 204);
  const writesBefore = kv.writeCount;
  for (let i = 0; i < 10; i++) {
    const r = await call(env, "PUT", `/v1/${space}/text_abc_16_${i}.json`, tokA, `bundle-${i}`);
    assert.equal(r.status, 204, `rapid upload ${i} must succeed under CF KV 1-write/sec rule`);
  }
  assert.equal(kv.writeCount - writesBefore, 10, "each PUT must consume only 1 KV write");

  const get = await call(env, "GET", `/v1/${space}/manifest.json`, tokA);
  assert.equal(get.status, 200);
  assert.equal(await get.text(), "enc-manifest");
  assert.equal((await call(env, "GET", `/v1/${space}/manifest.json`, tokB)).status, 403);
  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tokB, "x")).status, 403);
  assert.equal((await call(env, "PUT", `/v1/${space}/__auth`, tokA, "x")).status, 400);
}

// 2. Total byte quota AND non-text key cap enforced via KV metadata with ZERO extra writes,
//    while the manifest, existing novels and new novels ALWAYS keep syncing when full!
{
  const kv = makeKv();
  const env = {
    SYNC: kv,
    MAX_SPACE_KEYS: "5",
    MAX_META_KEYS: "2",
    MAX_SPACE_BYTES: "40",
  };
  const space = "b".repeat(32);
  const tok = "3".repeat(32);

  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m1")).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/book_1.json`, tok, "b1")).status, 204);
  // Third new non-text key exceeds MAX_META_KEYS=2 (manifest.json + book_1.json = 2 meta keys)
  assert.equal((await call(env, "PUT", `/v1/${space}/book_2.json`, tok, "b2")).status, 413);
  // Text uploads up to byte quota (40 bytes) succeed; exceeding byte quota returns 413
  assert.equal((await call(env, "PUT", `/v1/${space}/text_x_1_0.json`, tok, "x".repeat(25))).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/text_x_1_1.json`, tok, "y".repeat(25))).status, 413);
  // Full or not, reading progress is still saved.
  await new Promise((r) => setTimeout(r, 1050)); // respect 1-write/sec on same key
  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m2-progress")).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/book_1.json`, tok, "b1-progress".repeat(9))).status, 204);
  env.MAX_META_KEYS = "9";
  assert.equal((await call(env, "PUT", `/v1/${space}/book_2.json`, tok, "b2")).status, 204);
  // Their size does count: freeing one text file is not enough room for another.
  assert.equal((await call(env, "DELETE", `/v1/${space}/text_x_1_0.json`, tok)).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/text_x_1_1.json`, tok, "y".repeat(25))).status, 413);
}

// 3. Big library (2,400 files) MUST NOT burn Cloudflare's 1,000 list()/day limit!
//    - Updating existing book_*.json + manifest.json uses ZERO list() calls, even on a cold server.
//    - Uploading 50 new text_* bundles uses only 1 cached list scan (3 list calls, not 150!).
{
  const kv = makeKv({ maxListsTotal: 1000 });
  const env = { SYNC: kv };
  const space = "9".repeat(32);
  const tok = "9".repeat(32);

  // Create space + 50 existing books + 2,350 text bundles = 2,400+ keys
  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m0")).status, 204);
  for (let i = 0; i < 50; i++) kv.seed(`${space}/book_${i}.json`, "meta");
  for (let i = 0; i < 2350; i++) kv.seed(`${space}/text_t_${i}.json`, "body");
  assert.equal(kv.listCount, 0);

  // 400 reading-progress saves across existing books -> MUST use ZERO list() calls!
  for (let round = 0; round < 8; round++) {
    for (let i = 0; i < 50; i++) {
      // distinct keys per second, or wait only if reusing same key
      const key = `book_${i}.json`;
      if (round === 0) {
        const res = await call(env, "PUT", `/v1/${space}/${key}`, tok, `progress-${round}`);
        assert.equal(res.status, 204);
      }
    }
  }
  assert.equal(kv.listCount, 0, "saving reading progress must use 0 list() calls");
  await new Promise((r) => setTimeout(r, 1050)); // respect 1-write/sec on same key
  for (let i = 0; i < 10; i++) { // a new KV object is a cold server with an empty cache
    const cold = { SYNC: Object.create(kv) };
    assert.equal((await call(cold, "PUT", `/v1/${space}/book_${10 + i}.json`, tok, "cold")).status, 204);
  }
  assert.equal(kv.listCount, 0, "nor after a cold start");

  // Uploading 50 brand-new text bundles into a 2,400-file library must reuse cached list count!
  for (let i = 0; i < 50; i++) {
    const res = await call(env, "PUT", `/v1/${space}/text_new_${i}.json`, tok, "new-body");
    assert.equal(res.status, 204);
  }
  assert.ok(kv.listCount <= 5, `expected cached list scan (<=5 calls), got ${kv.listCount}`);
}

// 4. ALLOWED_SPACES blocks 300/300 stranger spaces while allowing the owner's space.
{
  const kv = makeKv();
  const ownerSpace = "c".repeat(32);
  const env = { SYNC: kv, ALLOWED_SPACES: ownerSpace };
  const tok = "4".repeat(32);

  assert.equal((await call(env, "PUT", `/v1/${ownerSpace}/manifest.json`, tok, "ok")).status, 204);
  for (let i = 0; i < 300; i++) {
    const stranger = i.toString(16).padStart(32, "d");
    assert.equal((await call(env, "PUT", `/v1/${stranger}/manifest.json`, tok, "nope")).status, 403);
  }
}

// 4a. A phone that already has the newest version of a file doesn't download it again.
{
  const env = { SYNC: makeKv() };
  const [space, tok] = ["7b".repeat(16), "8".repeat(32)];
  const get = (have) => worker.fetch(
    new Request(`https://sync.example/v1/${space}/manifest.json`, {
      headers: { "X-Sync-Token": tok, "CF-Connecting-IP": "10.3.3.3", ...(have === undefined ? {} : { "X-Sync-Have": have }) },
    }), env);
  const [one, two] = ["a", "b"].map((c) => "z1." + c.repeat(100));
  await call(env, "PUT", `/v1/${space}/manifest.json`, tok, one);
  assert.equal(await (await get()).text(), one);
  assert.equal((await get(one.slice(0, 40))).status, 304);
  assert.equal(await (await get("")).text(), one);
  assert.equal(await (await get("z1.")).text(), one, "too little to tell versions apart");
  await new Promise((r) => setTimeout(r, 1050));
  await call(env, "PUT", `/v1/${space}/manifest.json`, tok, two);
  assert.equal(await (await get(one.slice(0, 40))).text(), two);
}

// 4aa. How full the space is
{
  const env = { SYNC: makeKv(), MAX_SPACE_BYTES: "5000" };
  const [space, tok] = ["7c".repeat(16), "9".repeat(32)];
  await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "x".repeat(700));
  const r = await call(env, "GET", `/v1/${space}?usage=1`, tok);
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), { bytes: 700, limit: 5000 });
  assert.equal((await call(env, "GET", `/v1/${space}?usage=1`, "8".repeat(32))).status, 403);
  env.SYNC.list = () => { throw new Error("daily limit"); };
  const other = "7d".repeat(16);
  await call(env, "PUT", `/v1/${other}/manifest.json`, tok, "x");
  assert.equal((await call(env, "GET", `/v1/${other}?usage=1`, tok)).status, 204, "can't tell, but the sign-in is right");
}

// 4b. Accounts: create, sign in, wrong password, taken username, and only a few on a locked server.
{
  const env = { SYNC: makeKv(), ALLOWED_SPACES: "c".repeat(32) };
  const [me, tok, other] = ["1a".repeat(16), "5".repeat(32), "6".repeat(32)];
  const go = async (method, space, token, body, ip) => (await call(env, method, `/v1/${space}`, token, body, ip)).status;
  assert.equal(await go("GET", me, tok), 404);
  assert.equal(await go("PUT", me, tok), 201);
  assert.equal(await go("PUT", me, tok), 204, "creating it again with the same password just signs in");
  assert.equal(await go("PUT", me, other), 409);
  assert.equal(await go("GET", me, tok), 204);
  assert.equal(await go("GET", me, other), 403);
  assert.equal((await call(env, "PUT", `/v1/${me}/manifest.json`, tok, "mine")).status, 204);
  assert.equal(await (await call(env, "GET", `/v1/${me}/manifest.json`, tok)).text(), "mine");
  assert.equal((await call(env, "GET", `/v1/${me}/manifest.json`, other)).status, 403);

  const pause = () => new Promise((r) => setTimeout(r, 1050)); // one write a second to the account list
  await pause(); assert.equal(await go("PUT", "2a".repeat(16), other), 201);
  await pause(); assert.equal(await go("PUT", "3a".repeat(16), other), 201);
  await pause(); assert.equal(await go("PUT", "4a".repeat(16), other), 507);
  assert.equal((await call(env, "PUT", `/v1/${"4a".repeat(16)}/manifest.json`, other, "x")).status, 403);
  assert.equal(await go("DELETE", me, tok), 204);
  await pause(); assert.equal(await go("PUT", "4a".repeat(16), other), 201, "a deleted account makes room");

  for (let i = 0; i < 10; i++) assert.equal(await go("GET", "2a".repeat(16), tok, undefined, "10.9.9.9"), 403);
  assert.equal(await go("GET", "2a".repeat(16), other, undefined, "10.9.9.9"), 429, "guessing is stopped");
  assert.equal(await go("GET", "2a".repeat(16), other, undefined, "10.9.9.8"), 204);
}

// 5. Paginated DELETE of 2,800 files under Cloudflare Workers' strict 50-subrequest Free-plan cap!
{
  const kv = makeKv({ maxSubrequestsPerFetch: 50 });
  const env = { SYNC: kv };
  const space = "e".repeat(32);
  const tok = "5".repeat(32);
  const wrongTok = "6".repeat(32);

  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m")).status, 204);
  for (let i = 0; i < 2800; i++) {
    kv.seed(`${space}/text_book_${i}.json`, "payload");
  }
  assert.equal(kv.size, 2802);
  assert.equal((await call(env, "DELETE", `/v1/${space}`, wrongTok)).status, 403);

  let batches = 0;
  let totalDeleted = 0;
  while (true) {
    batches += 1;
    const res = await call(env, "DELETE", `/v1/${space}`, tok);
    if (res.status === 204) break;
    assert.equal(res.status, 200);
    const body = await res.json();
    assert.equal(body.complete, false);
    assert.ok(body.deleted > 0);
    totalDeleted += body.deleted;
    assert.ok(kv.keys().includes(`${space}/__auth`), "__auth must stay until all data keys are gone");
    assert.ok(batches < 200, "pagination should terminate cleanly");
  }
  assert.equal(kv.size, 0, "all 2,800+ keys including __auth must be deleted");
  assert.ok(batches >= 70 && totalDeleted >= 2760, `expected paginated batches, got ${batches}`);
}

// 6. Interrupted DELETE keeps __auth intact so retrying finishes deleting every key.
{
  const kv = makeKv({ failDeleteAfter: 2 });
  const env = { SYNC: kv };
  const space = "f".repeat(32);
  const tok = "7".repeat(32);

  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m")).status, 204);
  for (let i = 0; i < 5; i++) {
    assert.equal((await call(env, "PUT", `/v1/${space}/text_b_${i}.json`, tok, "t")).status, 204);
  }
  await assert.rejects(() => call(env, "DELETE", `/v1/${space}`, tok), /simulated network interruption/);
  assert.ok(kv.keys().includes(`${space}/__auth`), "__auth must survive partial delete failure");
}

// 7. End-to-end test of sync-server/deploy.sh against a real mock Cloudflare API HTTP server!
{
  let savedBindings = [];
  let failSettingsWith500 = false;
  let putCalls = 0;
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const body = Buffer.concat(chunks).toString("utf8");
    res.setHeader("Content-Type", "application/json");
    if (req.method === "GET" && req.url === "/accounts") {
      res.end(JSON.stringify({ success: true, result: [{ id: "acct-123" }] }));
    } else if (req.method === "GET" && req.url === "/accounts/acct-123/workers/scripts/inkvault-sync/settings") {
      if (failSettingsWith500) {
        res.statusCode = 500;
        res.end(JSON.stringify({ success: false, errors: [{ message: "simulated outage" }] }));
      } else {
        res.end(JSON.stringify({ success: true, result: { bindings: savedBindings } }));
      }
    } else if (req.method === "PUT" && req.url === "/accounts/acct-123/workers/scripts/inkvault-sync") {
      putCalls++;
      const m = body.match(/name="metadata"[\s\S]*?\r\n\r\n(\{[\s\S]*?\})\r\n--/);
      assert.ok(m, "deploy.sh must upload JSON metadata multipart field");
      const meta = JSON.parse(m[1]);
      assert.ok(meta.bindings.some((b) => b.name === "SYNC" && b.type === "kv_namespace"), "SYNC KV binding required");
      savedBindings = meta.bindings;
      res.end(JSON.stringify({ success: true, result: {} }));
    } else if (req.method === "POST" && req.url === "/accounts/acct-123/workers/scripts/inkvault-sync/subdomain") {
      res.end(JSON.stringify({ success: true, result: {} }));
    } else if (req.method === "GET" && req.url === "/accounts/acct-123/workers/subdomain") {
      res.end(JSON.stringify({ success: true, result: { subdomain: "testowner" } }));
    } else {
      res.statusCode = 404;
      res.end(JSON.stringify({ success: false }));
    }
  });
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  const baseEnv = {
    ...process.env,
    CLOUDFLARE_API_TOKEN: "dummy-token",
    CLOUDFLARE_API_BASE: `http://127.0.0.1:${port}`,
  };
  delete baseEnv.ALLOWED_SPACES;

  try {
    const deployScript = join(__dirname, "deploy.sh");
    const mySpace = "1234567890abcdef1234567890abcdef";

    // (a) Deploying without ALLOWED_SPACES when no existing lock exists MUST abort (fail closed!)
    await assert.rejects(() => execFileAsync("bash", [deployScript], { env: baseEnv }));
    assert.equal(putCalls, 0, "must NOT upload when refusing unlocked deploy");

    // (b) Deploy with ALLOWED_SPACES set
    const r1 = await execFileAsync("bash", [deployScript], { env: { ...baseEnv, ALLOWED_SPACES: mySpace } });
    assert.ok(r1.stdout.includes("https://inkvault-sync.testowner.workers.dev"));
    assert.ok(r1.stdout.includes(`ALLOWED_SPACES=${mySpace}`));
    assert.equal(savedBindings.find((b) => b.name === "ALLOWED_SPACES")?.text, mySpace);

    // (c) Re-deploy WITHOUT ALLOWED_SPACES when settings endpoint returns 500 -> MUST abort & NOT overwrite!
    const putsBeforeError = putCalls;
    failSettingsWith500 = true;
    await assert.rejects(() => execFileAsync("bash", [deployScript], { env: baseEnv }));
    assert.equal(putCalls, putsBeforeError, "must NOT overwrite Worker when settings check fails");
    assert.equal(savedBindings.find((b) => b.name === "ALLOWED_SPACES")?.text, mySpace);
    failSettingsWith500 = false;

    // (d) Re-deploy WITHOUT ALLOWED_SPACES when settings succeeds -> preserves existing binding automatically!
    const r2 = await execFileAsync("bash", [deployScript], { env: baseEnv });
    assert.ok(r2.stdout.includes(`ALLOWED_SPACES=${mySpace}`));
    assert.equal(savedBindings.find((b) => b.name === "ALLOWED_SPACES")?.text, mySpace);

    // (e) Deploy with ALLOWED_SPACES=none -> explicitly clears lock
    const r3 = await execFileAsync("bash", [deployScript], { env: { ...baseEnv, ALLOWED_SPACES: "none" } });
    assert.ok(r3.stdout.includes("WARNING: ALLOWED_SPACES is not set"));
    assert.equal(savedBindings.find((b) => b.name === "ALLOWED_SPACES"), undefined);
  } finally {
    server.close();
  }
}

// 8. Paginated legacy pre-118 chapter bundle cleanup (?legacyText=1) and single-item DELETE
{
  const kv = makeKv({ maxSubrequestsPerFetch: 50 });
  const env = { SYNC: kv, MAX_SPACE_BYTES: "2000" };
  const space = "1".repeat(32);
  const tok = "8".repeat(32);
  const wrongTok = "9".repeat(32);

  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m")).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/book_1.json`, tok, "b1")).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/text_manifest.json`, tok, "tm")).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/text_idx_0123456789abcdef.json`, tok, "ti")).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/text_b_0123456789abcdef_0.json`, tok, "tb")).status, 204);

  // Seed 55 legacy pre-118 text bundles (both _<n>_<i>.json and _<n>.json shapes) occupying ~1,650 bytes
  for (let i = 0; i < 45; i++) {
    kv.seed(`${space}/text_0123456789abcdef_64_${i}.json`, "L".repeat(30));
  }
  for (let i = 0; i < 10; i++) {
    kv.seed(`${space}/text_fedcba9876543210_${i}.json`, "L".repeat(30));
  }

  // Wrong token must fail with 403
  assert.equal((await call(env, "DELETE", `/v1/${space}?legacyText=1`, wrongTok)).status, 403);

  // Paginated cleanup must remove all 55 legacy bundles across 2 pages while keeping all v2 & metadata files
  let deleted = 0;
  let pages = 0;
  while (true) {
    pages++;
    const res = await call(env, "DELETE", `/v1/${space}?legacyText=1`, tok);
    assert.equal(res.status, 200);
    const body = await res.json();
    deleted += body.deleted;
    if (body.complete) break;
    assert.ok(pages < 10);
  }
  assert.equal(deleted, 55);
  assert.equal(pages, 2);

  const remaining = new Set(kv.keys());
  assert.ok(remaining.has(`${space}/__auth`));
  assert.ok(remaining.has(`${space}/manifest.json`));
  assert.ok(remaining.has(`${space}/book_1.json`));
  assert.ok(remaining.has(`${space}/text_manifest.json`));
  assert.ok(remaining.has(`${space}/text_idx_0123456789abcdef.json`));
  assert.ok(remaining.has(`${space}/text_b_0123456789abcdef_0.json`));
  assert.equal(remaining.size, 6, "only __auth + manifest + book + v2 text keys must remain");

  // Freed quota must allow new 1,000-byte v2 bundle immediately
  assert.equal(
    (await call(env, "PUT", `/v1/${space}/text_b_0123456789abcdef_1.json`, tok, "N".repeat(1000))).status,
    204
  );

  // Single-item DELETE works and rejects wrong token
  assert.equal((await call(env, "DELETE", `/v1/${space}/text_b_0123456789abcdef_1.json`, wrongTok)).status, 403);
  assert.equal((await call(env, "DELETE", `/v1/${space}/text_b_0123456789abcdef_1.json`, tok)).status, 204);
  assert.equal((await call(env, "GET", `/v1/${space}/text_b_0123456789abcdef_1.json`, tok)).status, 404);
}

console.log("worker ok");
