// Runs worker.js locally with an in-memory KV store (with metadata, list, delete):
//   node sync-server/local-server.mjs [port]
import http from "node:http";
import worker from "./worker.js";

const kv = new Map(); // key -> { value, metadata }
const env = {
  ALLOWED_SPACES: process.env.ALLOWED_SPACES,
  SYNC: {
    get: async (k) => (kv.has(k) ? kv.get(k).value : null),
    put: async (k, v, opts = {}) => void kv.set(k, { value: v, metadata: opts.metadata ?? null }),
    delete: async (k) => void kv.delete(k),
    list: async ({ prefix = "", cursor } = {}) => {
      const all = [...kv.entries()]
        .filter(([k]) => k.startsWith(prefix))
        .map(([name, e]) => ({ name, metadata: e.metadata }));
      const offset = cursor ? Number(cursor) : 0;
      const slice = all.slice(offset, offset + 1000);
      const next = offset + slice.length;
      return { keys: slice, list_complete: next >= all.length, cursor: next >= all.length ? undefined : String(next) };
    },
  },
};

const port = Number(process.argv[2] || 8787);
http.createServer(async (req, res) => {
  const chunks = [];
  for await (const c of req) chunks.push(c);
  const body = chunks.length ? Buffer.concat(chunks) : undefined;
  const r = await worker.fetch(
    new Request(`http://localhost:${port}${req.url}`, {
      method: req.method,
      headers: req.headers,
      body: req.method === "GET" || req.method === "DELETE" ? undefined : body,
    }),
    env
  );
  res.writeHead(r.status, Object.fromEntries(r.headers));
  res.end(Buffer.from(await r.arrayBuffer()));
}).listen(port, function () { console.log("listening " + this.address().port); });
