// Local check of worker.js with an in-memory KV: node sync-server/test.mjs
import worker from "./worker.js";
import assert from "node:assert";
const kv = new Map();
const env = {
  MAX_SPACE_BYTES: 100,
  MAX_SPACE_KEYS: 2,
  SYNC: {
    get: async (k) => kv.get(k) ?? null,
    put: async (k, v) => void kv.set(k, v),
    delete: async (k) => void kv.delete(k),
    list: async ({ prefix = "" } = {}) => ({
      keys: [...kv.keys()].filter((k) => k.startsWith(prefix)).map((name) => ({ name })),
      list_complete: true,
    }),
  },
};
const space = "0123456789abcdef0123456789abcdef";
const req = (method, name, token, body) => worker.fetch(
  new Request(name ? `https://x/v1/${space}/${name}` : `https://x/v1/${space}`, {
    method,
    body,
    headers: token ? { "x-sync-token": token, "cf-connecting-ip": "1.2.3.4" } : { "cf-connecting-ip": "1.2.3.4" },
  }),
  env
);
const good = "a".repeat(40), bad = "b".repeat(40);
assert.equal((await req("GET", "manifest.json", good)).status, 404);
assert.equal((await req("PUT", "manifest.json", good, "cipher1")).status, 204);
assert.equal(await (await req("GET", "manifest.json", good)).text(), "cipher1");
assert.equal((await req("GET", "manifest.json", bad)).status, 403);
assert.equal((await req("PUT", "manifest.json", bad, "evil")).status, 403);
assert.equal((await req("GET", "manifest.json", "")).status, 401);
assert.equal((await req("PUT", "__auth", good, "x")).status, 400);
// Per-space byte & key quota enforcement
assert.equal((await req("PUT", "book_1.json", good, "x".repeat(95))).status, 413);
assert.equal((await req("PUT", "book_1.json", good, "ok")).status, 204);
assert.equal((await req("PUT", "book_2.json", good, "third-key")).status, 413);
// Authenticated cloud deletion wipes the space + quota, wrong token rejected
assert.equal((await req("DELETE", null, bad)).status, 403);
assert.equal((await req("DELETE", null, good)).status, 204);
assert.equal((await req("GET", "manifest.json", good)).status, 404);
console.log("worker ok");
