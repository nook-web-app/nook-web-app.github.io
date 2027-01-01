import { createClient } from "npm:@supabase/supabase-js@2";

const admin = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { ...cors, "Content-Type": "application/json" } });
}

// deleting an account hides it and keeps everything for 30 days; signing in again in that time brings it back,
// and a nightly job deletes the accounts whose 30 days are over (nook_purge_deleted)
Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: cors });
  if (req.method !== "POST") return json({ error: "method" }, 405);
  const jwt = (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "");
  if (!jwt) return json({ error: "not signed in" }, 401);
  const { data, error } = await admin.auth.getUser(jwt);
  if (error || !data.user) return json({ error: "not signed in" }, 401);
  const id = data.user.id;

  // a login without an account row (a signup that did not finish) has nothing to keep, so it goes at once
  const row = await admin.from("accounts").select("id").eq("id", id).maybeSingle();
  if (!row.error && !row.data) {
    const del = await admin.auth.admin.deleteUser(id);
    if (del.error) return json({ error: "could not delete login" }, 500);
    return json({ ok: true });
  }
  // the second step, like a password change: a code from the authenticator app or the email (asked and checked by the signin function).
  // Without it an unlocked or stolen phone could delete the account. Any answer but a clear yes stops here.
  const body = await req.json().catch(() => ({}));
  const code = body && typeof body.code === "string" ? body.code.slice(0, 20) : "";
  const r = await fetch(Deno.env.get("SUPABASE_URL")! + "/functions/v1/signin", {
    method: "POST",
    headers: { "apikey": Deno.env.get("SUPABASE_ANON_KEY")!, "Authorization": "Bearer " + jwt, "Content-Type": "application/json" },
    body: JSON.stringify({ action: "prove", code }),
    signal: AbortSignal.timeout(25000),
  }).catch(() => null);
  const proof = r ? await r.json().catch(() => ({})) : {};
  if (!r || !r.ok || proof.ok !== true) return json(proof && proof.error ? proof : { error: "server" }, r && !r.ok ? r.status : 500);
  const hide = await admin.rpc("nook_schedule_delete_user", { p_user: id });
  if (hide.error) return json({ error: "could not delete the account" }, 500);
  // every other phone is signed out too
  try { await admin.auth.admin.signOut(jwt, "global"); } catch (_e) { /* the account is already hidden */ }
  return json({ ok: true });
});
