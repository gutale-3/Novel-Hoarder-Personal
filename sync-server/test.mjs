// Local check of worker.js with a simulated Cloudflare KV (including 1-write/sec per key limit):
// node sync-server/test.mjs
import worker from "./worker.js";
import assert from "node:assert";

const kv = new Map();
const lastWriteAt = new Map();
let totalWrites = 0;
let failDeleteOnKey = null;

const env = {
  MAX_SPACE_KEYS: 3,
  SYNC: {
    get: async (k) => kv.get(k) ?? null,
    put: async (k, v) => {
      // Simulate Cloudflare KV's strict 1 write/sec limit per individual key.
      const now = Date.now();
      const prev = lastWriteAt.get(k) ?? 0;
      if (now - prev < 1000) {
        throw new Error(`429 KV write rate limit on hot key: ${k}`);
      }
      lastWriteAt.set(k, now);
      totalWrites += 1;
      kv.set(k, v);
    },
    delete: async (k) => {
      if (failDeleteOnKey && k === failDeleteOnKey) {
        throw new Error("Simulated mid-delete failure");
      }
      kv.delete(k);
    },
    list: async ({ prefix = "" } = {}) => ({
      keys: [...kv.keys()].filter((k) => k.startsWith(prefix)).map((name) => ({ name })),
      list_complete: true,
    }),
  },
};

const space = "0123456789abcdef0123456789abcdef";
const req = (method, name, token, body, customEnv = env, customSpace = space) => worker.fetch(
  new Request(name ? `https://x/v1/${customSpace}/${name}` : `https://x/v1/${customSpace}`, {
    method,
    body,
    headers: token ? { "x-sync-token": token, "cf-connecting-ip": "1.2.3.4" } : { "cf-connecting-ip": "1.2.3.4" },
  }),
  customEnv
);

const good = "a".repeat(40), bad = "b".repeat(40);
assert.equal((await req("GET", "manifest.json", good)).status, 404);

// 1. Burst uploads to distinct keys succeed with 1 KV write per upload (zero hot-key contention!)
totalWrites = 0;
assert.equal((await req("PUT", "manifest.json", good, "m1")).status, 204);
assert.equal((await req("PUT", "book_1.json", good, "b1")).status, 204);
assert.equal((await req("PUT", "text_a_1_0.json", good, "t1")).status, 204);
// 1 write for __auth + 3 writes for the 3 files = 4 writes total (no extra __quota writes!)
assert.equal(totalWrites, 4);
assert.equal(await (await req("GET", "manifest.json", good)).text(), "m1");

// Auth checks
assert.equal((await req("GET", "manifest.json", bad)).status, 403);
assert.equal((await req("PUT", "manifest.json", bad, "evil")).status, 403);
assert.equal((await req("GET", "manifest.json", "")).status, 401);
assert.equal((await req("PUT", "__auth", good, "x")).status, 400);

// 2. When text key cap (3) is reached, new text_ upload gets 413,
//    BUT metadata (book_2.json) STILL succeeds so reading progress never stops syncing!
assert.equal((await req("PUT", "text_b_1_0.json", good, "t2")).status, 413);
assert.equal((await req("PUT", "book_2.json", good, "b2")).status, 204);

// 3. ALLOWED_SPACES blocks strangers from creating spaces
const lockedEnv = { ...env, ALLOWED_SPACES: space };
const strangerSpace = "ffffffffffffffffffffffffffffffff";
assert.equal((await req("PUT", "manifest.json", good, "x", lockedEnv, strangerSpace)).status, 403);

// 4. Interrupted DELETE leaves __auth intact so retrying finishes wiping every file!
assert.equal((await req("DELETE", null, bad)).status, 403);
failDeleteOnKey = `${space}/book_2.json`;
let threw = false;
try {
  await req("DELETE", null, good);
} catch {
  threw = true;
}
assert.equal(threw, true);
assert.ok(kv.has(`${space}/__auth`), "__auth must remain until all data keys are deleted");
assert.ok(kv.has(`${space}/book_2.json`), "remaining file still present before retry");

failDeleteOnKey = null;
assert.equal((await req("DELETE", null, good)).status, 204);
assert.equal(kv.size, 0, "retry must wipe every remaining file and __auth");
assert.equal((await req("GET", "manifest.json", good)).status, 404);
console.log("worker ok");
