/**
 * Minimal sync relay for Inkvault.
 *
 * Stores encrypted blobs in a Cloudflare KV namespace (binding: SYNC).
 * Everything is encrypted on the phone with a key derived from the sync password, so this
 * service only ever sees random-looking ids and encrypted bytes.
 *
 *   GET    /v1/<space>/<name>   -> the blob, or 404
 *   PUT    /v1/<space>/<name>   -> stores the blob (1 KV write; no list() for the manifest or
 *                                  an existing novel, one cached scan for the rest)
 *                                  (GET with X-Sync-Have: <first 40 characters> -> 304 if unchanged)
 *   GET    /v1/<space>          -> signs in: 204, 404 (no such account) or 403 (wrong password)
 *                                  (with ?usage=1: 200 {"bytes":N,"limit":N}, how full the space is)
 *   PUT    /v1/<space>          -> creates an account: 201, 409 (username taken) or 507 (no room for more)
 *   DELETE /v1/<space>          -> paginated delete (<=40 keys/req to stay under CF's 50-subrequest
 *                                  Free-plan cap). Deletes all data blobs FIRST, then __auth LAST.
 *                                  Returns 200 {"complete":false,"deleted":N} while more remain,
 *                                  and 204 once everything including __auth is gone.
 *
 * <space> is a fingerprint of the username (or, for phones set up before usernames, of the password).
 *
 * Every request carries X-Sync-Token (also derived from the password). The first write to a
 * space records a hash of it; afterwards only requests with the same token are accepted.
 *
 * Optional Cloudflare Worker env vars:
 *   - ALLOWED_SPACES: comma-separated 32-hex space IDs allowed to access this Worker (blocks strangers).
 *   - MAX_ACCOUNTS: on a locked Worker, how many accounts can be created besides ALLOWED_SPACES (default 3).
 *   - MAX_SPACE_KEYS: max chapter text bundles (text_*) per space (default 2500).
 *   - MAX_META_KEYS: max novel metadata keys (non-text_*) per space (default 1000).
 *   - MAX_SPACE_BYTES: max total stored bytes per space via KV key metadata (default 250 MB).
 *   - MAX_BYTES: max size of a single blob (default 5 MB).
 *   - MAX_DELETES_PER_REQUEST: max KV deletes per DELETE call (default 40).
 */
const MAX_BYTES = 5 * 1024 * 1024;
const DEFAULT_MAX_SPACE_KEYS = 2500;
const DEFAULT_MAX_META_KEYS = 1000;
const DEFAULT_MAX_SPACE_BYTES = 250 * 1024 * 1024;
const DEFAULT_MAX_DELETES_PER_REQUEST = 40;
const MAX_REQUESTS_PER_MINUTE = 240;
const RATE_WINDOW_MS = 60_000;
// Files start with a random part, so this much of one tells its versions apart. Must match CloudStore.kt.
const HAVE_LENGTH = 40;
const DEFAULT_MAX_ACCOUNTS = 3;
const ACCOUNTS_KEY = "__accounts"; // spaces created with a username on a locked Worker
const MAX_WRONG_PASSWORDS_PER_MINUTE = 10;
const QUOTA_CACHE_TTL_MS = 5 * 60_000;
const ITEM_PATH = /^\/v1\/([0-9a-f]{32})\/([A-Za-z0-9._-]{1,100})$/;
const SPACE_PATH = /^\/v1\/([0-9a-f]{32})$/;

// Best-effort in-isolate per-IP sliding window limiter (zero KV writes).
const ipHits = new Map();
// Per-isolate space usage cache keyed by (SYNC binding -> Map<space, { textKeys, metaKeys, totalBytes, keys: Map<name, bytes>, checkedAt }>)
// Avoids burning Cloudflare KV's 1,000 list()/day Free-plan limit on large libraries!
const quotaCaches = new WeakMap();

function getSpaceCache(env) {
  let cache = quotaCaches.get(env.SYNC);
  if (!cache) {
    cache = new Map();
    quotaCaches.set(env.SYNC, cache);
  }
  return cache;
}

function checkRateLimit(request, now = Date.now()) {
  const ip = request.headers.get("CF-Connecting-IP") || request.headers.get("X-Forwarded-For") || "unknown";
  let bucket = ipHits.get(ip);
  if (!bucket || now - bucket.start >= RATE_WINDOW_MS) {
    bucket = { start: now, count: 0, wrong: 0 };
    ipHits.set(ip, bucket);
  }
  bucket.count += 1;
  if (ipHits.size > 2000) {
    for (const [k, v] of ipHits) {
      if (now - v.start >= RATE_WINDOW_MS) ipHits.delete(k);
    }
  }
  return bucket.count <= MAX_REQUESTS_PER_MINUTE && bucket.wrong < MAX_WRONG_PASSWORDS_PER_MINUTE;
}

/** Counted, so a password can't be guessed by trying many. */
function wrongPassword(request) {
  const ip = request.headers.get("CF-Connecting-IP") || request.headers.get("X-Forwarded-For") || "unknown";
  const bucket = ipHits.get(ip);
  if (bucket) bucket.wrong += 1;
  return new Response("wrong password", { status: 403 });
}

async function readAccounts(env) {
  try { return JSON.parse((await env.SYNC.get(ACCOUNTS_KEY)) || "[]"); } catch { return []; }
}

async function createAccount(env, space, tokenHash) {
  if (!isSpaceAllowed(env, space)) {
    const accounts = await readAccounts(env);
    if (!accounts.includes(space)) {
      if (accounts.length >= (Number(env.MAX_ACCOUNTS) || DEFAULT_MAX_ACCOUNTS)) {
        return new Response("no room for more accounts", { status: 507 });
      }
      await env.SYNC.put(ACCOUNTS_KEY, JSON.stringify([...accounts, space]));
    }
  }
  await env.SYNC.put(`${space}/__auth`, tokenHash);
  return new Response(null, { status: 201 });
}

/** A deleted account makes room for a new one. */
async function forgetAccount(env, space) {
  const accounts = await readAccounts(env);
  if (accounts.includes(space)) await env.SYNC.put(ACCOUNTS_KEY, JSON.stringify(accounts.filter((s) => s !== space)));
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

// One inventory per cache window, including metadata and existing-file updates.
async function loadSpaceUsage(env, space, now = Date.now()) {
  const cache = getSpaceCache(env);
  const hit = cache.get(space);
  if (hit && now - hit.checkedAt < QUOTA_CACHE_TTL_MS) {
    return hit;
  }

  let textKeys = 0;
  let metaKeys = 0;
  let totalBytes = 0;
  const keys = new Map();
  let cursor;
  do {
    const page = await env.SYNC.list({ prefix: `${space}/`, cursor });
    for (const k of page.keys) {
      if (k.name === `${space}/__auth`) continue;
      const bytes = Number(k.metadata && k.metadata.bytes) || 0;
      const itemName = k.name.slice(space.length + 1);
      keys.set(itemName, bytes);
      totalBytes += bytes;
      if (itemName.startsWith("text_")) textKeys += 1;
      else metaKeys += 1;
    }
    cursor = page.list_complete ? undefined : page.cursor;
  } while (cursor);

  // Another upload may have finished the same scan first: share its entry, with the space it reserved.
  const raced = cache.get(space);
  if (raced && raced !== hit) return raced;

  const entry = { textKeys, metaKeys, totalBytes, keys, checkedAt: now };
  if (cache.size > 200) cache.clear();
  cache.set(space, entry);
  return entry;
}

function reserveSpace(env, space, name, bodyLength) {
  const cache = getSpaceCache(env);
  const entry = cache.get(space);
  if (!entry) return;
  const hadKey = entry.keys.has(name);
  const prevBytes = hadKey ? entry.keys.get(name) : 0;
  entry.keys.set(name, bodyLength);
  entry.totalBytes = Math.max(0, entry.totalBytes - prevBytes + bodyLength);
  if (!hadKey) {
    if (name.startsWith("text_")) entry.textKeys += 1;
    else entry.metaKeys += 1;
  }
}

function releaseSpace(env, space, name) {
  const entry = getSpaceCache(env).get(space);
  if (!entry || !entry.keys.has(name)) return;
  entry.totalBytes = Math.max(0, entry.totalBytes - entry.keys.get(name));
  entry.keys.delete(name);
  if (name.startsWith("text_")) entry.textKeys -= 1;
  else entry.metaKeys -= 1;
}

/**
 * All stored files count toward the byte budget, but a full space only refuses chapter text: refusing a
 * novel's details would stop the phone's whole sync, reading progress included. The manifest and existing
 * novels need no list() call either (the free plan has 1,000 a day, and a scan takes one per 1,000 files).
 */
async function checkSpaceQuota(env, space, name, bodyLength, maxTextKeys, maxMetaKeys, maxSpaceBytes) {
  const isText = name.startsWith("text_");
  if (name === "manifest.json" || (!isText && (await env.SYNC.get(`${space}/${name}`)) !== null)) {
    reserveSpace(env, space, name, bodyLength);
    return null;
  }
  let usage;
  try {
    usage = await loadSpaceUsage(env, space);
  } catch (e) {
    if (isText) throw e; // the daily list() allowance can run out: a new novel is still accepted then
    return null;
  }
  if (!isText && !usage.keys.has(name) && usage.metaKeys >= maxMetaKeys) {
    return "novel metadata key limit reached";
  }
  const exists = usage.keys.has(name);
  const existingBytes = exists ? usage.keys.get(name) : 0;
  const nextTextKeys = usage.textKeys + (exists || !isText ? 0 : 1);
  const nextTotalBytes = usage.totalBytes - existingBytes + bodyLength;
  if (isText && !exists && nextTextKeys > maxTextKeys) return "chapter text storage key limit reached";
  if (isText && nextTotalBytes > maxSpaceBytes && bodyLength > existingBytes) return "space storage byte limit reached";
  // Reserved before anything else runs, so two uploads can't both use the last of the space. Uploads never
  // wait for each other: one stalled phone would hold up all the others.
  reserveSpace(env, space, name, bodyLength);
  return null;
}

export default {
  async fetch(request, env) {
    if (!checkRateLimit(request)) {
      return new Response("rate limit exceeded", { status: 429, headers: { "Retry-After": "60" } });
    }
    const url = new URL(request.url);
    if (url.pathname === "/health") return new Response("ok");

    const token = request.headers.get("X-Sync-Token");
    if (!token || token.length < 16) return new Response("missing token", { status: 401 });
    const tokenHash = await sha256Hex(token);

    // Whole-space deletion (DELETE /v1/<space>) OR legacy pre-118 chapter bundle cleanup
    // (DELETE /v1/<space>?legacyText=1). Both paginate at <= MAX_DELETES_PER_REQUEST keys per
    // invocation to stay under Cloudflare Workers' 50-subrequest Free-plan limit.
    const spaceMatch = url.pathname.match(SPACE_PATH);
    if (spaceMatch) {
      const [, space] = spaceMatch;
      const authKey = `${space}/__auth`;
      const stored = await env.SYNC.get(authKey);
      if (request.method === "GET") {
        if (!stored) return new Response("no such account", { status: 404 });
        if (stored !== tokenHash) return wrongPassword(request);
        if (url.searchParams.get("usage") === "1") {
          try {
            const usage = await loadSpaceUsage(env, space);
            return Response.json({ bytes: usage.totalBytes, limit: Number(env.MAX_SPACE_BYTES) || DEFAULT_MAX_SPACE_BYTES });
          } catch {
            return new Response(null, { status: 204 }); // the daily list() allowance has run out
          }
        }
        return new Response(null, { status: 204 });
      }
      if (request.method === "PUT") {
        if (!stored) return createAccount(env, space, tokenHash);
        return stored === tokenHash ? new Response(null, { status: 204 }) : new Response("username taken", { status: 409 });
      }
      if (request.method !== "DELETE") return new Response("method not allowed", { status: 405 });
      if (!stored && !isSpaceAllowed(env, space)) return new Response("forbidden", { status: 403 });
      if (!stored) return new Response(null, { status: 204 });
      if (stored !== tokenHash) return wrongPassword(request);

      getSpaceCache(env).delete(space);

      const legacyOnly = url.searchParams.get("legacyText") === "1";
      const legacyTextKeyRe = /^text_[0-9a-f]{16}_\d+(?:_\d+)?\.json$/;

      if (typeof env.SYNC.list === "function" && typeof env.SYNC.delete === "function") {
        const maxDeletes = Number(env.MAX_DELETES_PER_REQUEST) || DEFAULT_MAX_DELETES_PER_REQUEST;
        const toDelete = [];
        let hasMore = false;
        let cursor;
        const listPrefix = legacyOnly ? `${space}/text_` : `${space}/`;
        do {
          const page = await env.SYNC.list({ prefix: listPrefix, cursor });
          for (const k of page.keys) {
            if (k.name === authKey) continue;
            if (legacyOnly) {
              const itemName = k.name.slice(space.length + 1);
              if (!legacyTextKeyRe.test(itemName)) continue;
            }
            if (toDelete.length < maxDeletes) {
              toDelete.push(k.name);
            } else {
              hasMore = true;
              break;
            }
          }
          if (hasMore) break;
          cursor = page.list_complete ? undefined : page.cursor;
        } while (cursor);

        for (const keyName of toDelete) {
          await env.SYNC.delete(keyName);
        }

        if (hasMore) {
          return new Response(
            JSON.stringify({ complete: false, deleted: toDelete.length }),
            { status: 200, headers: { "Content-Type": "application/json" } }
          );
        }
        if (legacyOnly) {
          return new Response(
            JSON.stringify({ complete: true, deleted: toDelete.length }),
            { status: 200, headers: { "Content-Type": "application/json" } }
          );
        }
        await env.SYNC.delete(authKey);
        await forgetAccount(env, space);
      } else if (!legacyOnly && typeof env.SYNC.delete === "function") {
        await env.SYNC.delete(authKey);
      }
      return new Response(null, { status: 204 });
    }

    const m = url.pathname.match(ITEM_PATH);
    if (!m) return new Response("not found", { status: 404 });
    const [, space, name] = m;
    if (name.startsWith("__")) return new Response("reserved name", { status: 400 });
    const authKey = `${space}/__auth`;
    const stored = await env.SYNC.get(authKey);
    // An account exists only if it was let in when it was created.
    if (!stored && !isSpaceAllowed(env, space)) return new Response("forbidden", { status: 403 });

    if (request.method === "GET") {
      if (!stored) return new Response(null, { status: 404 });
      if (stored !== tokenHash) return wrongPassword(request);
      const val = await env.SYNC.get(`${space}/${name}`);
      if (val === null) return new Response(null, { status: 404 });
      const have = request.headers.get("X-Sync-Have");
      if (have && have.length === HAVE_LENGTH && val.slice(0, HAVE_LENGTH) === have) {
        return new Response(null, { status: 304 });
      }
      return new Response(val, { headers: { "Content-Type": "text/plain; charset=utf-8" } });
    }

    if (request.method === "DELETE") {
      if (!stored) return new Response(null, { status: 204 });
      if (stored !== tokenHash) return wrongPassword(request);
      if (typeof env.SYNC.delete === "function") {
        await env.SYNC.delete(`${space}/${name}`);
      }
      releaseSpace(env, space, name);
      return new Response(null, { status: 204 });
    }

    if (request.method === "PUT") {
      if (stored && stored !== tokenHash) return wrongPassword(request);
      const body = await request.text();
      const byteLength = new TextEncoder().encode(body).byteLength;
      const maxBlob = Number(env.MAX_BYTES) || MAX_BYTES;
      if (byteLength > maxBlob) return new Response("too large", { status: 413 });

      const maxTextKeys = Number(env.MAX_SPACE_KEYS) || DEFAULT_MAX_SPACE_KEYS;
      const maxMetaKeys = Number(env.MAX_META_KEYS) || DEFAULT_MAX_META_KEYS;
      const maxSpaceBytes = Number(env.MAX_SPACE_BYTES) || DEFAULT_MAX_SPACE_BYTES;
      const quotaErr = await checkSpaceQuota(
        env, space, name, byteLength, maxTextKeys, maxMetaKeys, maxSpaceBytes
      );
      if (quotaErr) return new Response(quotaErr, { status: 413 });

      try {
        if (!stored) await env.SYNC.put(authKey, tokenHash);
        await env.SYNC.put(`${space}/${name}`, body, { metadata: { bytes: byteLength } });
      } catch (e) {
        getSpaceCache(env).delete(space); // the reserved space was not used
        throw e;
      }
      return new Response(null, { status: 204 });
    }

    return new Response("method not allowed", { status: 405 });
  },
};
