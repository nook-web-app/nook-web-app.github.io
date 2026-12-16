import { createClient } from "npm:@supabase/supabase-js@2";
// Passes the files of a TikTok post (videos, pictures, sound), and the data and files of an X post, through to the app, for
// phones in countries where those servers are blocked. Only signed-in people may use it, and only TikTok's file servers can be reached through it.

const admin = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, range, x-client-info",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
  "Access-Control-Expose-Headers": "content-length, content-range, accept-ranges, content-type",
};
function fail(msg: string, status: number): Response {
  return new Response(JSON.stringify({ error: msg }), { status, headers: { ...cors, "Content-Type": "application/json" } });
}

// the file servers of TikTok (and tikwm, which hands out their addresses); nothing else is fetched
const HOSTS = [".tiktokcdn.com", ".tiktokcdn-us.com", ".tiktokcdn-eu.com", ".tiktokv.com", ".tiktokv.us", ".tiktokv.eu", ".ibyteimg.com", ".byteoversea.com", ".muscdn.com"];
// X: the open data services that read a post, X's own embed data, and X's file servers (for phones whose network blocks them)
const X_HOSTS = ["api.fxtwitter.com", "api.vxtwitter.com", "cdn.syndication.twimg.com", "video.twimg.com", "pbs.twimg.com"];
function allowed(u: string): URL | null {
  try {
    const x = new URL(u);
    const h = x.hostname.toLowerCase();
    if (x.protocol !== "https:" || (x.port && x.port !== "443")) return null;
    if (h === "tikwm.com" || h === "www.tikwm.com" || HOSTS.some((s) => h.endsWith(s)) || X_HOSTS.includes(h)) return x;
    return null;
  } catch { return null; }
}

const okUntil = new Map<string, { id: string; until: number }>();
const hits = new Map<string, number[]>();
// the largest file passed through (a long TikTok video in HD is far below this)
const MAX = 600 * 1024 * 1024;

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: cors });
  if (req.method !== "GET" && req.method !== "HEAD") return fail("method", 405);
  const jwt = (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "");
  if (!jwt) return fail("not signed in", 401);
  let who = okUntil.get(jwt);
  if (!who || who.until < Date.now()) {
    const { data, error } = await admin.auth.getUser(jwt);
    if (error || !data.user) return fail("not signed in", 401);
    if (okUntil.size > 200) okUntil.clear();
    who = { id: data.user.id, until: Date.now() + 5 * 60000 };
    okUntil.set(jwt, who);
  }
  // a download is cut into pieces that are asked for together: a generous limit per minute
  const now = Date.now();
  const mine = (hits.get(who.id) || []).filter((t) => now - t < 60000);
  if (mine.length >= 600) return fail("slow down", 429);
  mine.push(now);
  hits.set(who.id, mine);
  if (hits.size > 500) hits.clear();

  let target = allowed(new URL(req.url).searchParams.get("u") || "");
  if (!target) return fail("bad url", 400);
  const range = req.headers.get("range");
  // redirects are followed by hand, so every hop stays on TikTok's servers
  let r: Response | null = null;
  for (let hop = 0; hop < 5; hop++) {
    r = await fetch(target.href, {
      method: req.method,
      redirect: "manual",
      headers: { "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36", ...(range ? { Range: range } : {}) },
      signal: AbortSignal.timeout(120000),
    });
    if (r.status < 300 || r.status >= 400) break;
    const next = allowed(new URL(r.headers.get("location") || "", target).href);
    await r.body?.cancel();
    if (!next) return fail("redirect not allowed", 502);
    target = next;
    r = null;
  }
  if (!r) return fail("too many redirects", 502);
  const len = Number(r.headers.get("content-length") || "0");
  if (len > MAX) { await r.body?.cancel(); return fail("too large", 413); }
  const h = new Headers(cors);
  for (const k of ["content-type", "content-length", "content-range", "accept-ranges"]) { const v = r.headers.get(k); if (v) h.set(k, v); }
  h.set("Cache-Control", "private, max-age=600");
  // a response without a content-length is cut off once it passes the same cap
  let seen = 0;
  const capped = r.body ? r.body.pipeThrough(new TransformStream<Uint8Array, Uint8Array>({
    transform(chunk, ctrl) {
      seen += chunk.length;
      if (seen > MAX) { ctrl.error(new Error("too large")); return; }
      ctrl.enqueue(chunk);
    },
  })) : null;
  return new Response(capped, { status: r.status, headers: h });
});
