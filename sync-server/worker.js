/**
 * Inkvault sync service (Cloudflare Worker + KV).
 *
 * Stores small named blobs per "space". A space is derived on the phone from the user's sync
 * password, and every blob is encrypted on the phone with a key from that password, so this
 * service only ever sees random-looking ids and encrypted bytes.
 *
 *   GET    /v1/<space>/<name>   -> the blob, or 404
 *   PUT    /v1/<space>/<name>   -> stores the blob (1 KV write only — no hot-key quota writes!)
 *   DELETE /v1/<space>          -> deletes all data blobs FIRST, then __auth LAST (retry-safe)
 *
 * Every request carries X-Sync-Token (also derived from the password). The first write to a
 * space records a hash of it; afterwards only requests with the same token are accepted.
 *
 * Optional Cloudflare Worker secrets / env vars for private single-owner deployments:
 *   - ALLOWED_SPACES: comma-separated 32-hex space IDs allowed to write (blocks strangers).
 *   - MAX_SPACE_KEYS: max stored blobs per space for text bundles (default 2500). Metadata
 *     writes (manifest.json, book_*.json) are never blocked so reading progress always syncs.
 */
const MAX_BYTES = 5 * 1024 * 1024;
const DEFAULT_MAX_SPACE_KEYS = 2500;
const MAX_REQUESTS_PER_MINUTE = 240;
const RATE_WINDOW_MS = 60_000;
const ITEM_PATH = /^\/v1\/([0-9a-f]{32})\/([A-Za-z0-9._-]{1,100})$/;
const SPACE_PATH = /^\/v1\/([0-9a-f]{32})$/;

// Best-effort in-isolate per-IP sliding window limiter (zero KV writes).
const ipHits = new Map();

function checkRateLimit(request, now = Date.now()) {
  const ip = request.headers.get("cf-connecting-ip") || request.headers.get("x-forwarded-for") || "unknown";
  let bucket = ipHits.get(ip);
  if (!bucket || now - bucket.start >= RATE_WINDOW_MS) {
    bucket = { start: now, count: 0 };
    ipHits.set(ip, bucket);
  }
  bucket.count += 1;
  if (ipHits.size > 2000) {
    for (const [k, v] of ipHits) {
      if (now - v.start >= RATE_WINDOW_MS) ipHits.delete(k);
    }
  }
  return bucket.count <= MAX_REQUESTS_PER_MINUTE;
}

function isSpaceAllowed(env, space) {
  const raw = env && typeof env.ALLOWED_SPACES === "string" ? env.ALLOWED_SPACES.trim() : "";
  if (!raw) return true;
  const allowed = raw.split(",").map((s) => s.trim().toLowerCase()).filter(Boolean);
  return allowed.includes(space.toLowerCase());
}

async function sha256Hex(text) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * Counts keys in a space using KV list (read quota, zero KV writes, no 1-write/sec hot key).
 * Stops counting early as soon as [limit] is exceeded.
 */
async function exceedsKeyLimit(env, space, keyName, maxKeys) {
  if (typeof env.SYNC.list !== "function") return false;
  // Overwriting an existing key never increases total key count.
  const existing = await env.SYNC.get(`${space}/${keyName}`);
  if (existing !== null) return false;
  let count = 0;
  let cursor;
  do {
    const page = await env.SYNC.list({ prefix: `${space}/`, cursor });
    for (const k of page.keys) {
      if (k.name === `${space}/__auth`) continue;
      count += 1;
      if (count >= maxKeys) return true;
    }
    cursor = page.list_complete ? undefined : page.cursor;
  } while (cursor);
  return false;
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/" || url.pathname === "/health") return new Response("inkvault-sync ok");

    if (!checkRateLimit(request)) {
      return new Response("rate limit exceeded", { status: 429, headers: { "retry-after": "60" } });
    }

    const token = request.headers.get("x-sync-token") || "";
    if (token.length < 32) return new Response("missing token", { status: 401 });
    const tokenHash = await sha256Hex(token);

    // Whole-space deletion: DELETE /v1/<space>
    // Deletes every data key FIRST, and deletes __auth LAST so an interrupted delete can always
    // be retried safely without stranding orphaned files.
    const spaceMatch = url.pathname.match(SPACE_PATH);
    if (spaceMatch) {
      if (request.method !== "DELETE") return new Response("method not allowed", { status: 405 });
      const [, space] = spaceMatch;
      if (!isSpaceAllowed(env, space)) return new Response("forbidden", { status: 403 });
      const authKey = `${space}/__auth`;
      const stored = await env.SYNC.get(authKey);
      if (!stored) return new Response(null, { status: 204 });
      if (stored !== tokenHash) return new Response("wrong password", { status: 403 });
      if (typeof env.SYNC.list === "function" && typeof env.SYNC.delete === "function") {
        let cursor;
        do {
          const page = await env.SYNC.list({ prefix: `${space}/`, cursor });
          for (const k of page.keys) {
            if (k.name === authKey) continue;
            await env.SYNC.delete(k.name);
          }
          cursor = page.list_complete ? undefined : page.cursor;
        } while (cursor);
        await env.SYNC.delete(authKey);
      } else if (typeof env.SYNC.delete === "function") {
        await env.SYNC.delete(authKey);
      }
      return new Response(null, { status: 204 });
    }

    const m = url.pathname.match(ITEM_PATH);
    if (!m) return new Response("not found", { status: 404 });
    const [, space, name] = m;
    if (name.startsWith("__")) return new Response("reserved name", { status: 400 });
    if (!isSpaceAllowed(env, space)) return new Response("forbidden", { status: 403 });

    const authKey = `${space}/__auth`;
    const stored = await env.SYNC.get(authKey);

    if (request.method === "GET") {
      if (!stored) return new Response("empty", { status: 404 });
      if (stored !== tokenHash) return new Response("wrong password", { status: 403 });
      const value = await env.SYNC.get(`${space}/${name}`);
      return value === null ? new Response("not found", { status: 404 })
        : new Response(value, { headers: { "content-type": "text/plain; charset=utf-8" } });
    }

    if (request.method === "PUT") {
      if (stored && stored !== tokenHash) return new Response("wrong password", { status: 403 });
      const body = await request.text();
      const maxBlob = Number(env.MAX_BYTES) || MAX_BYTES;
      if (body.length > maxBlob) return new Response("too large", { status: 413 });

      // Enforce per-space key limit ONLY for chapter text bundles (text_*), never for manifest or
      // book metadata, so reading progress always keeps syncing even if text storage is full.
      const maxKeys = Number(env.MAX_SPACE_KEYS) || DEFAULT_MAX_SPACE_KEYS;
      if (name.startsWith("text_") && await exceedsKeyLimit(env, space, name, maxKeys)) {
        return new Response("chapter text storage limit reached", { status: 413 });
      }

      if (!stored) await env.SYNC.put(authKey, tokenHash);
      await env.SYNC.put(`${space}/${name}`, body);
      return new Response(null, { status: 204 });
    }

    return new Response("method not allowed", { status: 405 });
  },
};
