/**
 * Inkvault sync service (Cloudflare Worker + KV).
 *
 * Stores small named blobs per "space". A space is derived on the phone from the user's sync
 * password, and every blob is encrypted on the phone with a key from that password, so this
 * service only ever sees random-looking ids and encrypted bytes.
 *
 *   GET    /v1/<space>/<name>   -> the blob, or 404
 *   PUT    /v1/<space>/<name>   -> stores the blob
 *   DELETE /v1/<space>          -> deletes all blobs + auth + quota for this space
 *
 * Every request carries X-Sync-Token (also derived from the password). The first write to a
 * space records a hash of it; afterwards only requests with the same token are accepted.
 * Enforces per-IP rate limiting (240 req/min) AND per-space storage quotas (100 MB, 500 blobs).
 */
const MAX_BYTES = 5 * 1024 * 1024;
const MAX_SPACE_BYTES = 100 * 1024 * 1024;
const MAX_SPACE_KEYS = 500;
const MAX_REQUESTS_PER_MINUTE = 240;
const RATE_WINDOW_MS = 60_000;
const ITEM_PATH = /^\/v1\/([0-9a-f]{32})\/([A-Za-z0-9._-]{1,100})$/;
const SPACE_PATH = /^\/v1\/([0-9a-f]{32})$/;

// Best-effort in-isolate per-IP sliding window limiter (zero extra KV writes).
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

async function sha256Hex(text) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function readQuota(env, space) {
  const raw = await env.SYNC.get(`${space}/__quota`);
  if (!raw) return { files: {} };
  try {
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed.files === "object" ? parsed : { files: {} };
  } catch {
    return { files: {} };
  }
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
    const spaceMatch = url.pathname.match(SPACE_PATH);
    if (spaceMatch) {
      if (request.method !== "DELETE") return new Response("method not allowed", { status: 405 });
      const [, space] = spaceMatch;
      const authKey = `${space}/__auth`;
      const stored = await env.SYNC.get(authKey);
      if (!stored) return new Response(null, { status: 204 });
      if (stored !== tokenHash) return new Response("wrong password", { status: 403 });
      if (typeof env.SYNC.list === "function" && typeof env.SYNC.delete === "function") {
        let cursor;
        do {
          const page = await env.SYNC.list({ prefix: `${space}/`, cursor });
          for (const k of page.keys) {
            await env.SYNC.delete(k.name);
          }
          cursor = page.list_complete ? undefined : page.cursor;
        } while (cursor);
      } else if (typeof env.SYNC.delete === "function") {
        await env.SYNC.delete(authKey);
        await env.SYNC.delete(`${space}/__quota`);
      }
      return new Response(null, { status: 204 });
    }

    const m = url.pathname.match(ITEM_PATH);
    if (!m) return new Response("not found", { status: 404 });
    const [, space, name] = m;
    if (name.startsWith("__")) return new Response("reserved name", { status: 400 });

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
      const maxBlob = env.MAX_BYTES ?? MAX_BYTES;
      const maxSpaceBytes = env.MAX_SPACE_BYTES ?? MAX_SPACE_BYTES;
      const maxSpaceKeys = env.MAX_SPACE_KEYS ?? MAX_SPACE_KEYS;
      if (body.length > maxBlob) return new Response("too large", { status: 413 });

      const quota = await readQuota(env, space);
      const nextFiles = { ...quota.files, [name]: body.length };
      const keyCount = Object.keys(nextFiles).length;
      const totalBytes = Object.values(nextFiles).reduce((a, b) => a + b, 0);
      if (keyCount > maxSpaceKeys || totalBytes > maxSpaceBytes) {
        return new Response("space storage quota exceeded", { status: 413 });
      }

      if (!stored) await env.SYNC.put(authKey, tokenHash);
      await env.SYNC.put(`${space}/${name}`, body);
      await env.SYNC.put(`${space}/__quota`, JSON.stringify({ files: nextFiles }));
      return new Response(null, { status: 204 });
    }

    return new Response("method not allowed", { status: 405 });
  },
};
