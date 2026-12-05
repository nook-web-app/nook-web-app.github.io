import { createClient } from "npm:@supabase/supabase-js@2";

// Called once a day by pg_cron (see supabase/lapsed.sql). Accounts that have not signed in for 30 days get an email that says they can
// delete the account; again at 90 days; then once a year while they stay away. The email is sent by the login server (the one-time code
// email, with the "Nook account" template), so the mail goes out from the same sender as every other Nook email.
// A login made later restarts the count. Nothing in the email gives access: a one-time link from it is refused by nook_token_hook.
const URL_ = Deno.env.get("SUPABASE_URL")!;
const admin = createClient(URL_, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
const DAY = 24 * 3600 * 1000;
const MAX_SENDS = 300;

let cached: string | null = null;
async function expectedSecret(): Promise<string | null> {
  if (cached) return cached;
  const { data } = await admin.rpc("nook_purge_secret");
  cached = typeof data === "string" && data ? data : null;
  return cached;
}
function same(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return d === 0;
}
function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

// the stage an account is in for its idle time: 0 (none), 30, 90, 365 (every year after)
const stageOf = (days: number) => (days >= 365 ? 365 : days >= 90 ? 90 : days >= 30 ? 30 : 0);

Deno.serve(async (req) => {
  if (req.method !== "POST") return json({ error: "method" }, 405);
  const want = await expectedSecret();
  const got = req.headers.get("x-nook-secret") || "";
  if (!want || !same(got, want)) return json({ error: "forbidden" }, 403);

  const now = Date.now();
  const sent: string[] = [];
  const failed: string[] = [];
  let page = 1;
  let more = true;
  while (more && sent.length < MAX_SENDS) {
    const { data, error } = await admin.auth.admin.listUsers({ page, perPage: 200 });
    if (error || !data) return json({ error: "server" }, 500);
    const users = data.users;
    more = users.length === 200;
    page++;
    const ids = users.map((u) => u.id);
    const { data: rows } = await admin.from("nook_lapse").select("user_id, stage, sent_at, login_at").in("user_id", ids);
    const have = new Map((rows || []).map((r) => [r.user_id as string, r]));
    for (const u of users) {
      if (!u.email || !u.email_confirmed_at) continue;
      const last = Date.parse(String(u.last_sign_in_at || u.created_at));
      const row = have.get(u.id);
      // came back since the last email: the count starts again
      if (row && Date.parse(String(row.login_at)) < last) {
        await admin.from("nook_lapse").delete().eq("user_id", u.id);
        have.delete(u.id);
      }
      const days = (now - last) / DAY;
      const stage = stageOf(days);
      if (stage === 0) continue;
      const cur = have.get(u.id);
      const due = !cur || (cur.stage as number) < stage || (stage === 365 && Date.parse(String(cur.sent_at)) <= now - 365 * DAY);
      if (!due) continue;
      if (sent.length >= MAX_SENDS) break;
      // the email is sent by the login server; a user who has no sign in mail left is only counted when it went out
      const r = await fetch(URL_ + "/auth/v1/otp", {
        method: "POST",
        headers: { "apikey": Deno.env.get("SUPABASE_ANON_KEY")!, "Content-Type": "application/json" },
        body: JSON.stringify({ email: u.email, create_user: false }),
      });
      if (!r.ok) { failed.push(u.id); continue; }
      await admin.from("nook_lapse").upsert({ user_id: u.id, stage, sent_at: new Date(now).toISOString(), login_at: new Date(last).toISOString() });
      sent.push(u.id);
    }
  }
  return json({ sent: sent.length, failed: failed.length });
});
