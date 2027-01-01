import { createClient } from "npm:@supabase/supabase-js@2";
// The profile picture of an account for Nook's emails (email apps cannot show the small pictures kept inside the profile).
// It is found by a long random key kept on the login (user_metadata.pfp_key, set by the nook_sync_meta trigger), never by the account id,
// so nobody can walk through the pictures of every account.

const URL_ = Deno.env.get("SUPABASE_URL")!;
const admin = createClient(URL_, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
const TYPES = ["image/png", "image/jpeg", "image/webp", "image/gif"];
const MAX = 3 * 1024 * 1024;

// a picture that may not be shown (a banned, held or deleted account, or one not checked yet): one grey dot, so an old email shows a
// plain circle instead of a broken picture
const GREY = Uint8Array.from(atob("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGPo6p8BAANYAbKMazHIAAAAAElFTkSuQmCC"), (c) => c.charCodeAt(0));
function none(status = 404): Response { return new Response(null, { status, headers: { "Cache-Control": "public, max-age=300" } }); }

Deno.serve(async (req) => {
  if (req.method !== "GET" && req.method !== "HEAD") return none(405);
  const k = new URL(req.url).searchParams.get("k") || "";
  if (!/^[0-9a-f]{36}$/.test(k)) return none();
  const { data, error } = await admin.rpc("nook_pfp_by_key", { p_key: k });
  if (error || typeof data !== "string" || !data) return none();
  if (data === "hidden") return new Response(req.method === "HEAD" ? null : GREY, { headers: { "Content-Type": "image/png", "Cache-Control": "public, max-age=300", "X-Content-Type-Options": "nosniff" } });
  let bytes: Uint8Array | null = null, type = "";
  const m = /^data:(image\/(?:png|jpeg|webp|gif));base64,([A-Za-z0-9+/=]+)$/.exec(data);
  if (m) {
    type = m[1];
    // a stored picture over the size cap is not decoded at all
    if (m[2].length > MAX * 4 / 3 + 8) return none();
    const bin = atob(m[2]);
    bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  } else if (data.startsWith(URL_ + "/storage/v1/object/public/media/")) {
    // a picture kept as a file (a moving one): only the app's own storage is read
    const r = await fetch(data, { signal: AbortSignal.timeout(10000) }).catch(() => null);
    if (!r || !r.ok) return none();
    // the size is checked before the body is read
    if (Number(r.headers.get("content-length") || "0") > MAX) { await r.body?.cancel(); return none(); }
    type = (r.headers.get("content-type") || "").split(";")[0];
    const buf = new Uint8Array(await r.arrayBuffer());
    if (buf.length > MAX) return none();
    bytes = buf;
  }
  if (!bytes || !TYPES.includes(type)) return none();
  return new Response(req.method === "HEAD" ? null : bytes, { headers: { "Content-Type": type, "Cache-Control": "public, max-age=3600", "X-Content-Type-Options": "nosniff" } });
});
