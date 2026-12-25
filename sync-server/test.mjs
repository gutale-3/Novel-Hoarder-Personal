import assert from "node:assert/strict";
import worker from "./worker.js";

/**
 * Simulates Cloudflare KV including BOTH real platform limits:
 *  - 1 write/sec per individual key (throws 429 on hot-key collisions)
 *  - 50 KV subrequests per Worker fetch invocation (Free plan limit!)
 *  - key metadata storage returned by list()
 */
function makeKv({ failDeleteAfter = Infinity, maxSubrequestsPerFetch = 50 } = {}) {
  const m = new Map(); // key -> { value, metadata }
  const lastWriteAt = new Map();
  let writeCount = 0;
  let deleteCount = 0;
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
    get size() { return m.size; },
    keys() { return [...m.keys()]; },
    seed(k, v, metadata = { bytes: String(v).length }) { m.set(k, { value: v, metadata }); },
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
//    while manifest.json and existing book_*.json ALWAYS keep syncing when full!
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
  // Even when byte quota is hit, manifest.json and existing book_1.json MUST still update!
  await new Promise((r) => setTimeout(r, 1050)); // respect 1-write/sec on same key
  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m2-progress")).status, 204);
  assert.equal((await call(env, "PUT", `/v1/${space}/book_1.json`, tok, "b1-progress")).status, 204);
}

// 3. ALLOWED_SPACES blocks 300/300 stranger spaces while allowing the owner's space.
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

// 4. Paginated DELETE of 2,800 files under Cloudflare Workers' strict 50-subrequest Free-plan cap!
//    First batches return 200 {"complete":false}, __auth stays alive until the final batch,
//    final batch deletes __auth and returns 204 with 0 keys left.
{
  const kv = makeKv({ maxSubrequestsPerFetch: 50 });
  const env = { SYNC: kv };
  const space = "e".repeat(32);
  const tok = "5".repeat(32);
  const wrongTok = "6".repeat(32);

  // Create space with 1 real PUT so __auth is properly hashed, then seed 2,800 files.
  assert.equal((await call(env, "PUT", `/v1/${space}/manifest.json`, tok, "m")).status, 204);
  for (let i = 0; i < 2800; i++) {
    kv.seed(`${space}/text_book_${i}.json`, "payload");
  }
  assert.equal(kv.size, 2802); // 2800 + manifest + __auth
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
    // __auth MUST still exist while incomplete so auth & retries stay protected!
    assert.ok(kv.keys().includes(`${space}/__auth`), "__auth must stay until all data keys are gone");
    assert.ok(batches < 200, "pagination should terminate cleanly");
  }
  assert.equal(kv.size, 0, "all 2,800+ keys including __auth must be deleted");
  assert.ok(batches >= 70 && totalDeleted >= 2760, `expected paginated batches, got ${batches}`);
}

// 5. Interrupted DELETE keeps __auth intact so retrying finishes deleting every key.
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

console.log("worker ok");
