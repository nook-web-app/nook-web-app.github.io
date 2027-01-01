import { createClient } from "npm:@supabase/supabase-js@2";
import { pepper } from "./pepper.ts";

const URL_ = Deno.env.get("SUPABASE_URL")!;
const admin = createClient(URL_, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
const mk = () => createClient(URL_, Deno.env.get("SUPABASE_ANON_KEY")!, { auth: { persistSession: false, autoRefreshToken: false } });
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};
// a device that signed in less than this long ago cannot change the password or the email (a reset link from the email is not held to it):
// somebody who got hold of a password cannot take the account over in seconds, and the real owner gets the alert emails in the meantime
const NEW_DEVICE_MS = 24 * 3600 * 1000;
// the owner asked to switch off the password rules for now (the one day wait on a new device, the once a week limit and
// "you already used this password"); set back to false when the owner says so
const PW_RULES_OFF = true;
// accounts made before passwords were mixed with the server secret (pepper.ts) may still have a plain one; a plain password on a newer
// account can only have been set straight at the login server, around Nook's rules, so it is not accepted
const LEGACY_BEFORE = Date.parse("2026-11-15T00:00:00Z");
const MAX_TRIES = 5;
// all the tries on one email, from any place: far looser, so strangers cannot lock a person out with a few guesses
const MAX_TRIES_ALL = 200;
// all the failed tries from one place on any email: one stranger cannot spray or use up the email-wide count alone
const MAX_TRIES_IP = 30;
// the email-wide lock (only after many different places failed) starts short and is capped at 1 hour
const ALL_FIRST = 10;
const ALL_CAP = 60;
// the email-wide lock only applies once this many different places have failed on the email inside an hour
const ALL_MIN_IPS = 10;

// a short fingerprint of the caller's network address; the address itself is never stored
async function ipTag(req: Request): Promise<string> {
  // the first x-forwarded-for entry is written by the caller, so the last hop (added by the proxy) is used; cf-connecting-ip is not trusted, a caller can set it
  const fwd = (req.headers.get("x-forwarded-for") || "").split(",").map((x) => x.trim()).filter(Boolean);
  const raw = fwd[fwd.length - 1] || "none";
  if (raw === "none") return "none";
  const d = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode("nook-ip|" + raw)));
  return Array.from(d.slice(0, 6), (b) => b.toString(16).padStart(2, "0")).join("");
}

async function ipTag2(s: string): Promise<string> {
  const d = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode("nook-dummy|" + s)));
  return Array.from(d.slice(0, 6), (b) => b.toString(16).padStart(2, "0")).join("");
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { ...cors, "Content-Type": "application/json" } });
}
const iso = (t: unknown) => new Date(String(t)).toISOString();
const okEmail = (e: string) => e.length <= 254 && /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(e);

// the only place that checks a password for the app. Every try is counted per email: 5 are free, then the waits grow 45 minutes, 90 minutes, 3 hours ... up to 48 hours.
// Passwords are stored mixed with a server secret (see pepper.ts), so the login service cannot be used to guess them directly.
// Actions: login (default), check (a signed in person proves the current password), signup, setpw (change or reset the password).
Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: cors });
  if (req.method !== "POST") return json({ error: "method" }, 405);
  let body: { action?: unknown; email?: unknown; password?: unknown; current?: unknown; check?: unknown; target?: unknown; code?: unknown; username?: unknown; display_name?: unknown };
  try { body = await req.json(); } catch { return json({ error: "bad_request" }, 400); }
  if (!body || typeof body !== "object") return json({ error: "bad_request" }, 400);
  const ip = await ipTag(req);
  const action = typeof body.action === "string" ? body.action : body.check === true ? "check" : "login";
  const password = typeof body.password === "string" ? body.password : "";
  // the code of the second step (authenticator app or email), when the app already has it
  const code = typeof body.code === "string" ? body.code.replace(/\s+/g, "") : "";

  try {
    if (action === "signup") return await signup(typeof body.email === "string" ? body.email.trim().toLowerCase() : "", password, ip, String(body.username ?? "").trim(), String(body.display_name ?? "").trim());

    // everything else needs an email: the one in the request (login) or the one of the signed in person
    let email = typeof body.email === "string" ? body.email.trim().toLowerCase() : "";
    let user: { id: string; email?: string } | null = null;
    let jwt = "";
    if (action !== "login") {
      jwt = (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "");
      const { data, error } = jwt ? await admin.auth.getUser(jwt) : { data: { user: null }, error: true };
      if (error || !data || !data.user || !data.user.email) return json({ error: "not_signed_in" }, 401);
      user = data.user;
      email = data.user.email!.trim().toLowerCase();
    }

    // an email change: only from a device that has been signed in for a day; the login server then sends the confirmation link
    // (an email change asked for straight at the login server is refused by the database: see nook_email_change_guard)
    if (action === "email") {
      const next = typeof body.email === "string" ? body.email.trim().toLowerCase() : "";
      if (!okEmail(next)) return json({ error: "bad_email" }, 400);
      if (next === email) return json({ error: "same_email" }, 400);
      const age = await sessionAge(jwt);
      if (age < NEW_DEVICE_MS) return newDevice(age, "email");
      // the second step: the authenticator code, or a code sent to the email in use now
      const step = await second(jwt, user!, code);
      if (step) return step;
      const redirect = typeof (body as { redirectTo?: unknown }).redirectTo === "string" && /^https:\/\/nook-web-app\.github\.io\//.test((body as { redirectTo: string }).redirectTo) ? (body as { redirectTo: string }).redirectTo : "https://nook-web-app.github.io/";
      const t = await admin.rpc("nook_email_ticket", { p_user: user!.id, p_email: next });
      if (t.error) return json({ error: "server" }, 500);
      // the confirmation links of the change turn into a login only when Nook sent them (nook_token_hook)
      await admin.rpc("nook_session_ticket", { p_user: user!.id, p_kind: "email", p_secs: 65 * 60 });
      const r = await fetch(URL_ + "/auth/v1/user?redirect_to=" + encodeURIComponent(redirect), {
        method: "PUT",
        headers: { "apikey": Deno.env.get("SUPABASE_ANON_KEY")!, "Authorization": "Bearer " + jwt, "Content-Type": "application/json" },
        body: JSON.stringify({ email: next }),
      });
      if (r.ok) return json({ ok: true });
      const j = await r.json().catch(() => ({}));
      return json({ error: "email_failed", code: String(j.error_code || j.code || ""), message: String(j.msg || j.message || "") }, r.status === 429 ? 429 : 400);
    }

    // a linked account of the signed in person opens with its own password, checked with the same limits as a normal login
    if (action === "linked") {
      const target = typeof body.target === "string" && /^[0-9a-f-]{36}$/i.test(body.target) ? body.target : "";
      if (!target || !password) return json({ error: "bad_request" }, 400);
      const { data: link } = await admin.from("account_links").select("a").eq("a", user!.id).eq("b", target).maybeSingle();
      if (!link) return json({ error: "not_linked" }, 403);
      const { data: tu } = await admin.auth.admin.getUserById(target);
      const tEmail = tu && tu.user && tu.user.email ? tu.user.email.trim().toLowerCase() : "";
      if (!tEmail) return json({ error: "no_account" }, 404);
      const got = await proveOld(tEmail, password, ip);
      if (got instanceof Response) return got;
      // the linked account's own second step too, like any sign in
      const step = await second(got.access_token, { id: target, email: tEmail }, code, ip);
      if (step) { await dropLogin(got.access_token); return step; }
      return json({ session: { access_token: got.access_token, refresh_token: got.refresh_token } });
    }

    // the second step on its own, for changes made in another function (adding a passkey): ok once the code fits
    if (action === "prove") {
      const step = await second(jwt, user!, code);
      return step || json({ ok: true });
    }

    // setpw: a new password with the current one (or from the link of a reset email); secure: "This wasn't me", a new password without
    // the current one, from a device that is signed in. Both need the second step (a reset link only when the account has an authenticator,
    // since the link already proved the email)
    if (action === "setpw" || action === "secure") {
      // spaces at the ends (usually from pasting) are not part of a password
      const next = password.trim();
      if (next.length < 8 || next.length > 72) return json({ error: "setpw_failed", message: "Password needs 8 to 72 characters." , code: "weak_password" }, 400);
      if (recovering(jwt, user)) {
        if (await appOn(user!.id)) { const step = await second(jwt, user!, code); if (step) return step; }
      } else if (action === "secure") {
        const step = await second(jwt, user!, code);
        if (step) return step;
      } else {
        // everybody else must prove the old password, then pass the second step
        const age = await sessionAge(jwt);
        if (!PW_RULES_OFF && age < NEW_DEVICE_MS) return newDevice(age, "password");
        const current = typeof body.current === "string" ? body.current : "";
        if (!current) return json({ error: "no_password" }, 400);
        if (current.trim() === next) return json({ error: "setpw_failed", code: "same_password", message: "New password should be different from the old password." }, 400);
        const bad = await proveOld(email, current, ip);
        if (bad instanceof Response) return bad;
        // the check above made a login of its own; only this device's login is kept
        await dropLogin(bad.access_token);
        const step = await second(jwt, user!, code);
        if (step) return step;
        // the password in use now counts as an old one too, from the first change on
        for (const c of new Set([current, current.trim()])) await admin.rpc("nook_pw_add", { p_user: user!.id, p_mixed: await pepper(admin, c), p_kind: "seed" });
      }
      const mixedNew = await pepper(admin, next);
      // no going back to an older password; a change once a week (a reset by email is not held to the week)
      const reset = recovering(jwt, user) || action === "secure";
      const chk = PW_RULES_OFF ? { data: "ok", error: null } : await admin.rpc("nook_pw_check", { p_user: user!.id, p_mixed: mixedNew, p_week: !reset });
      if (chk.error) return json({ error: "server" }, 500);
      if (chk.data === "reused") return json({ error: "setpw_failed", code: "reused_password", message: "You already used this password before. Pick a new one." }, 400);
      if (typeof chk.data === "string" && chk.data.startsWith("week:")) {
        const until = chk.data.slice(5);
        const day = new Date(until).toLocaleDateString("en-US", { weekday: "short", month: "short", day: "numeric", timeZone: "UTC" });
        return json({ error: "setpw_failed", code: "weekly_limit", until, message: "You can change your password once a week. Try again on " + day + "." }, 400);
      }
      // the change is made with the person's own login (not as the admin), so Supabase sends its "your password was changed" email;
      // the admin way is only the fallback (for example when the login server asks for a fresh sign-in first)
      // the database refuses a password change that Nook did not allow just now (nook_pw_change_guard)
      const tk = await admin.rpc("nook_pw_ticket", { p_user: user!.id });
      if (tk.error) return json({ error: "server" }, 500);
      let own = false;
      try {
        const r = await fetch(URL_ + "/auth/v1/user", {
          method: "PUT",
          headers: { "apikey": Deno.env.get("SUPABASE_ANON_KEY")!, "Authorization": "Bearer " + jwt, "Content-Type": "application/json" },
          body: JSON.stringify({ password: mixedNew }),
        });
        own = r.ok;
        if (!own) console.error("signin setpw own", r.status, (await r.text()).slice(0, 200));
      } catch (e) { console.error("signin setpw own", String(e).slice(0, 200)); }
      if (!own) {
        const upd = await admin.auth.admin.updateUserById(user!.id, { password: mixedNew });
        if (upd.error) return json({ error: "setpw_failed", code: (upd.error as { code?: string }).code || "", message: upd.error.message }, 400);
      }
      await admin.rpc("nook_pw_add", { p_user: user!.id, p_mixed: mixedNew, p_kind: reset ? "reset" : "change" });
      // every other device is signed out (whoever else had the password loses the account at once); this one gets a fresh login below
      await admin.auth.admin.signOut(jwt, "others").catch(() => {});
      // changed with the person's own login, this device keeps its login (and how long it has been signed in); the admin way ends
      // every session, so then the person gets a fresh one
      if (own) return json({ ok: true, session: null });
      const fresh = await mk().auth.signInWithPassword({ email, password: mixedNew });
      return json({ ok: true, session: fresh.data && fresh.data.session ? { access_token: fresh.data.session.access_token, refresh_token: fresh.data.session.refresh_token } : null });
    }

    if (!email) return json({ error: "no_email" }, 400);
    if (!okEmail(email)) return json({ error: "bad_email" }, 400);
    if (!password) return json({ error: "no_password" }, 400);
    const res = await proveOld(email, password, ip);
    if (res instanceof Response) return res;
    // an account that was just upgraded lost its sessions, so the person gets the fresh one
    if (action === "check") {
      if (res.upgraded) return json({ ok: true, session: { access_token: res.access_token, refresh_token: res.refresh_token } });
      // the check made a login of its own, which nobody uses
      await dropLogin(res.access_token);
      return json({ ok: true });
    }
    // a sign in: the password was right, then the second step. The very first sign in of an account whose email was confirmed in the
    // last hour skips it (the email was just proved, and there is nothing in the account yet); that is also when its profile is made
    const uid = String(claimsOf(res.access_token).sub || "");
    const { data: acc } = await admin.from("accounts").select("id").eq("id", uid).maybeSingle();
    let skip = false, au: Record<string, unknown> | null = null;
    if (!acc) {
      const { data } = await admin.auth.admin.getUserById(uid);
      au = data && data.user ? (data.user as unknown as Record<string, unknown>) : null;
      const at = au && au.email_confirmed_at ? Date.parse(String(au.email_confirmed_at)) : 0;
      skip = at > 0 && Date.now() - at < 3600_000;
    }
    if (!skip) {
      const step = await second(res.access_token, { id: uid, email }, code, ip);
      if (step) { await dropLogin(res.access_token); return step; }
    }
    if (!acc && au) {
      await makeProfile(uid, (au.user_metadata || {}) as Record<string, unknown>);
      // the confirmation link made a login of its own in the browser; only this one is kept
      if (skip) await admin.auth.admin.signOut(res.access_token, "others").catch(() => {});
    }
    return json({ session: { access_token: res.access_token, refresh_token: res.refresh_token } });
  } catch (_e) {
    return json({ error: "server" }, 500);
  }
});

const wrong = (e: { code?: string; status?: number }) => String(e.code || "") === "invalid_credentials" || (!e.code && e.status === 400);

function claimsOf(jwt: string): Record<string, unknown> {
  try {
    const part = jwt.split(".")[1].replace(/-/g, "+").replace(/_/g, "/");
    return JSON.parse(atob(part + "=".repeat((4 - (part.length % 4)) % 4)));
  } catch { return {}; }
}
// ends one login (a check made one that nobody uses, or a sign in that did not pass the second step); the other devices stay signed in
async function dropLogin(jwt: string) { await admin.auth.admin.signOut(jwt, "local").catch(() => {}); }
async function appOn(id: string): Promise<boolean> {
  const { data } = await admin.from("totp_secrets").select("enabled").eq("user_id", id).maybeSingle();
  return !!(data && data.enabled);
}
// "ha•••@gmail.com": enough to know which inbox to open
function mask(e: string): string {
  const [a, d] = e.split("@");
  return (a || "").slice(0, Math.min(2, Math.max(1, (a || "").length - 1))) + "•••@" + (d || "");
}

// The second step, after the password (or on its own for a signed in device): the 6 digit code of the authenticator app when the account
// has one, else a code sent by email (the login server's reauthentication code, checked by nook_code_check). Without a code the email code
// is sent and the app is told what to ask for; null means the step is passed. A device that passed it in the last 10 minutes is not asked
// again (from = the place of a sign in being made, which never counts as passed before). Wrong codes are counted per place for a sign in
// and per login for a signed in phone, each with a looser count for the account: whoever knows the password and types wrong codes on
// purpose cannot lock the phones that are signed in, nor the owner's own place.
async function second(jwt: string, user: { id: string; email?: string }, code: string, from = ""): Promise<Response | null> {
  const sid = String(claimsOf(jwt).session_id || "");
  const login = from !== "";
  if (!login && sid) {
    const { data: s } = await admin.from("nook_stepup").select("until").eq("session_id", sid).eq("user_id", user.id).maybeSingle();
    if (s && Date.parse(String(s.until)) > Date.now()) return null;
  }
  const app = await appOn(user.id);
  const via = app ? "app" : "email";
  const to = user.email ? mask(user.email) : "";
  if (!code) {
    if (app) return json({ error: "need_code", via }, 400);
    const r = await fetch(URL_ + "/auth/v1/reauthenticate", { headers: { "apikey": Deno.env.get("SUPABASE_ANON_KEY")!, "Authorization": "Bearer " + jwt } });
    // the login server sends at most one code a minute: the one sent just before still works
    if (r.status === 429) return json({ error: "need_code", via, to, sent: false, wait: 60 }, 400);
    if (!r.ok) { console.error("signin reauthenticate", r.status, (await r.text()).slice(0, 200)); return json({ error: "server" }, 500); }
    return json({ error: "need_code", via, to, sent: true }, 400);
  }
  const near = { p_key: "c:" + user.id + "|" + (login ? from : sid), p_max: 5, p_first: 15, p_cap: 2880 };
  const wide = { p_key: (login ? "cw:" : "cs:") + user.id, p_max: login ? 20 : 40, p_first: 15, p_cap: 360 };
  for (const k of [near, wide]) {
    const g = await admin.rpc("nook_login_gate", k);
    if (g.error) return json({ error: "server" }, 500);
    if (g.data) return json({ error: "locked", until: iso(g.data) }, 429);
  }
  let ok = false;
  if (app) {
    // the authenticator function checks it (its own lock, and a code is used up once)
    const r = await fetch(URL_ + "/functions/v1/totp", {
      method: "POST",
      headers: { "apikey": Deno.env.get("SUPABASE_ANON_KEY")!, "Authorization": "Bearer " + jwt, "Content-Type": "application/json" },
      body: JSON.stringify({ action: "confirm", code, door: login ? "login" : "" }),
    });
    const j = await r.json().catch(() => ({}));
    ok = r.ok && j.ok === true && j.enabled === true;
  } else {
    const c = await admin.rpc("nook_code_check", { p_user: user.id, p_code: code });
    if (c.error) return json({ error: "server" }, 500);
    if (c.data === "expired" || c.data === "none") return json({ error: "code_expired", via, to }, 400);
    ok = c.data === "ok";
  }
  if (!ok) {
    const [f] = await Promise.all([admin.rpc("nook_login_fail", near), admin.rpc("nook_login_fail", wide)]);
    const row = Array.isArray(f.data) ? f.data[0] : f.data;
    if (row && row.locked_until) return json({ error: "locked", until: iso(row.locked_until) }, 429);
    return json({ error: "wrong_code", via, to, left: Math.max(0, 5 - (row ? row.used : 5)) }, 400);
  }
  await Promise.all([admin.rpc("nook_login_ok", { p_key: near.p_key }), admin.rpc("nook_login_ok", { p_key: wide.p_key })]);
  if (!login && sid) await admin.from("nook_stepup").upsert({ session_id: sid, user_id: user.id, until: new Date(Date.now() + 10 * 60_000).toISOString() });
  return null;
}

// the profile of a new account is made at its first sign in, from the name and username given when it signed up
async function makeProfile(id: string, meta: Record<string, unknown>) {
  const name = String(meta.want_name || "").trim().slice(0, 15);
  let user = String(meta.want_username || "").trim();
  if (!/^[A-Za-z0-9._]{1,15}$/.test(user) || user.toLowerCase() === "zenith") return;
  for (let i = 0; i < 4; i++) {
    const ins = await admin.from("accounts").insert({ id, username: user, display_name: name || user });
    if (!ins.error) return;
    if (ins.error.code !== "23505") { console.error("signin profile", ins.error.message); return; }
    // taken since the signup: a few digits are added (it can be changed in the app)
    user = user.slice(0, 11) + String(Math.floor(1000 + Math.random() * 9000));
  }
}

// true for a session that came from the link in a reset email, which GoTrue marks in the token (as "otp"; the app has no other sign in by link)
// how long ago the session behind this token was started (Infinity when it cannot be told, so nobody is locked out by a failed lookup)
async function sessionAge(jwt: string): Promise<number> {
  try {
    const part = jwt.split(".")[1].replace(/-/g, "+").replace(/_/g, "/");
    const claims = JSON.parse(atob(part + "=".repeat((4 - (part.length % 4)) % 4)));
    if (typeof claims.session_id !== "string") return Infinity;
    const { data, error } = await admin.rpc("nook_session_started", { p_sid: claims.session_id });
    if (error || !data) return Infinity;
    return Date.now() - new Date(String(data)).getTime();
  } catch { return Infinity; }
}
function newDevice(age: number, what: string): Response {
  const until = new Date(Date.now() + NEW_DEVICE_MS - age).toISOString();
  const hours = Math.max(1, Math.ceil((NEW_DEVICE_MS - age) / 3600000));
  return json({ error: "setpw_failed", code: "new_device", until, message: "For your safety, a device that signed in less than a day ago can't change the " + what + ". Try again in " + hours + (hours === 1 ? " hour" : " hours") + (what === "password" ? ", or use Forgot password to get a link by email." : ".") }, 400);
}

function recovering(jwt: string, user: { app_metadata?: Record<string, unknown> } | null): boolean {
  try {
    const part = jwt.split(".")[1].replace(/-/g, "+").replace(/_/g, "/");
    const claims = JSON.parse(atob(part + "=".repeat((4 - (part.length % 4)) % 4)));
    const now = Date.now() / 1000;
    const pk = Number(user && user.app_metadata ? user.app_metadata.pk_at : 0) || 0;
    return Array.isArray(claims.amr) && claims.amr.some((a: { method?: string; timestamp?: number }) => {
      if (!a || (a.method !== "recovery" && a.method !== "otp")) return false;
      const t = Number(a.timestamp || 0);
      // a session that a passkey sign in just made carries the same "otp" mark, but it is not a reset
      if (pk && t >= pk - 5 && t <= pk + 60) return false;
      return now - t < 3600;
    });
  } catch { return false; }
}

async function signup(email: string, password0: string, ip: string, username: string, name: string): Promise<Response> {
  const password = password0.trim();
  if (!email) return json({ error: "no_email" }, 400);
  if (!okEmail(email)) return json({ error: "bad_email" }, 400);
  if (password.length < 8 || password.length > 72) return json({ error: "signup_failed", code: "weak_password", message: "Password needs 8 to 72 characters." }, 400);
  // the name and username are kept on the login until the email is confirmed; the profile is made at the first sign in
  // (older apps send none and make the profile themselves)
  if (username) {
    if (!/^[A-Za-z0-9._]{1,15}$/.test(username) || username.toLowerCase() === "zenith") return json({ error: "signup_failed", code: "bad_username", message: "Username: letters, numbers, dots or underscores, max 15." }, 400);
    const { data: taken } = await admin.from("accounts").select("id").ilike("username", username.replace(/[_%\\]/g, "\\$&")).maybeSingle();
    if (taken) return json({ error: "signup_failed", code: "username_taken", message: "That username is taken." }, 400);
  }
  // per place cap, so accounts cannot be made in bulk from one address
  if (ip !== "none") {
    const g = await admin.rpc("nook_login_gate", { p_key: "s:" + ip, p_max: 20 });
    if (g.error) return json({ error: "server" }, 500);
    if (g.data) return json({ error: "locked", until: iso(g.data) }, 429);
    // count every signup try from this place (the gate only checks), so the cap can actually fill
    await admin.rpc("nook_login_fail", { p_key: "s:" + ip, p_max: 20 });
  }
  const nm = (name || username).slice(0, 15);
  const meta = username ? { want_username: username, want_name: nm, username, name: nm, initial: nm.slice(0, 1).toUpperCase() } : undefined;
  // the confirmation link goes to a page that sends the person back to the app (or to the website's sign in)
  const { data, error } = await mk().auth.signUp({ email, password: await pepper(admin, password), options: { data: meta, emailRedirectTo: "https://nook-web-app.github.io/confirmed/" } });
  if (error) {
    const code = (error as { code?: string }).code || "";
    // a taken email gets the same answer as any other failure, so signup cannot be used to find out who has an account
    if (code === "email_exists" || code === "user_already_exists" || /already (been )?registered/i.test(error.message)) return json({ error: "signup_failed", code: "", message: "Could not sign up. Try again later.", status: 400 }, 400);
    return json({ error: "signup_failed", code, message: error.message, status: (error as { status?: number }).status || 400 }, 400);
  }
  // the confirmation link turns into a login only when Nook sent it (nook_token_hook); it works for an hour
  if (data.user && data.user.id) await admin.rpc("nook_session_ticket", { p_user: data.user.id, p_kind: "signup", p_secs: 65 * 60 });
  return json({ user: { id: data.user ? data.user.id : null }, session: data.session ? { access_token: data.session.access_token, refresh_token: data.session.refresh_token } : null });
}

// counts the try, checks the password, answers with a Response when something is wrong and with the session when it is right
async function proveOld(email: string, password: string, ip: string): Promise<Response | { access_token: string; refresh_token: string; upgraded: boolean }> {
  if (password.length > 200) return json({ error: "wrong_password", left: 0 }, 401);
  // the strict count is per email and place, so somebody far away cannot use up the tries of the real owner
  const key = "e:" + email + "|" + ip;
  const all = "a:" + email;
  // per-place tier over every email (skipped when no address is known, so unknown callers do not share one bucket)
  const perIp = ip === "none" ? "" : "i:" + ip;
  const gate = await admin.rpc("nook_login_gate", { p_key: key, p_max: MAX_TRIES });
  if (gate.error) return json({ error: "server" }, 500);
  if (gate.data) return json({ error: "locked", until: iso(gate.data) }, 429);
  if (perIp) {
    const gateIp = await admin.rpc("nook_login_gate", { p_key: perIp, p_max: MAX_TRIES_IP });
    if (gateIp.error) return json({ error: "server" }, 500);
    if (gateIp.data) return json({ error: "locked", until: iso(gateIp.data) }, 429);
  }
  // the email-wide lock is for an attack from many places; one place (or a few) can never lock the real owner out for everyone
  const spread = await admin.rpc("nook_login_distinct_ips", { p_key: email, p_window: "1 hour" });
  const wide = !spread.error && typeof spread.data === "number" && spread.data >= ALL_MIN_IPS;
  if (wide) {
    const gateAll = await admin.rpc("nook_login_gate", { p_key: all, p_max: MAX_TRIES_ALL, p_first: ALL_FIRST, p_cap: ALL_CAP });
    if (gateAll.error) return json({ error: "server" }, 500);
    if (gateAll.data) return json({ error: "locked", until: iso(gateAll.data) }, 429);
  }

  const miss = async (error: string, status: number) => {
    const [f, , g, gi] = await Promise.all([
      admin.rpc("nook_login_fail", { p_key: key, p_max: MAX_TRIES }),
      perIp ? admin.rpc("nook_login_note_ip", { p_key: email, p_ip: ip }) : null,
      wide ? admin.rpc("nook_login_fail", { p_key: all, p_max: MAX_TRIES_ALL, p_first: ALL_FIRST, p_cap: ALL_CAP }) : { data: null },
      // the place count is never reset by a success, so a sprayer cannot clear it by signing in to an account of its own
      perIp ? admin.rpc("nook_login_fail", { p_key: perIp, p_max: MAX_TRIES_IP }) : null,
    ]);
    const rowIp = gi ? (Array.isArray(gi.data) ? gi.data[0] : gi.data) : null;
    const row = Array.isArray(f.data) ? f.data[0] : f.data;
    const rowAll = Array.isArray(g.data) ? g.data[0] : g.data;
    if (rowIp && rowIp.locked_until) return json({ error: "locked", until: iso(rowIp.locked_until) }, 429);
    if (rowAll && rowAll.locked_until) return json({ error: "locked", until: iso(rowAll.locked_until) }, 429);
    if (row && row.locked_until) return json({ error: "locked", until: iso(row.locked_until) }, 429);
    return json({ error, left: Math.max(0, MAX_TRIES - (row ? row.used : MAX_TRIES)) }, status);
  };

  const found = await admin.rpc("nook_find_user", { ident: email });
  if (found.error) return json({ error: "server" }, 500);
  if (!found.data) {
    // same answer and similar work as a wrong password, so the reply does not tell whether the email has an account
    await pepper(admin, password);
    await mk().auth.signInWithPassword({ email: "nobody-" + (await ipTag2(email)) + "@invalid.example", password: "x".repeat(64) }).catch(() => {});
    await mk().auth.signInWithPassword({ email: "nobody-" + (await ipTag2(email)) + "@invalid.example", password: "x".repeat(64) }).catch(() => {});
    return await miss("wrong_password", 401);
  }

  const mixed = await pepper(admin, password);
  let upgraded = false;
  let r = await mk().auth.signInWithPassword({ email, password: mixed });
  if (r.error && wrong(r.error)) {
    // an account that was not upgraded yet still has its plain password stored: if that one fits, upgrade it now
    const mixedErr = r.error;
    r = await mk().auth.signInWithPassword({ email, password });
    if (!r.error && r.data.user && !(Date.parse(String(r.data.user.created_at)) < LEGACY_BEFORE)) {
      // a newer account with a plain password: it was set around Nook's rules, so that sign in is ended and counted as a wrong try
      if (r.data.session) await admin.auth.admin.signOut(r.data.session.access_token, "local").catch(() => {});
      r = { data: { user: null, session: null }, error: mixedErr } as typeof r;
    }
    if (!r.error && r.data.user) {
      await admin.rpc("nook_pw_ticket", { p_user: r.data.user.id });
      const up = await admin.auth.admin.updateUserById(r.data.user.id, { password: mixed });
      // the upgrade ends every session that exists, so a fresh one is made
      if (!up.error) { r = await mk().auth.signInWithPassword({ email, password: mixed }); upgraded = true; }
    }
  }
  if (r.error && wrong(r.error) && password !== password.trim() && password.trim()) {
    const m2 = await pepper(admin, password.trim());
    const r2 = await mk().auth.signInWithPassword({ email, password: m2 });
    if (!r2.error) r = r2;
  }
  if (r.error) {
    const code = String((r.error as { code?: string }).code || "");
    // a banned or unconfirmed account got its password right, so that is not a wrong try
    if (code === "user_banned" || /banned/i.test(r.error.message || "")) { await admin.rpc("nook_login_ok", { p_key: key }); return json({ error: "banned" }, 403); }
    if (code === "email_not_confirmed") { await admin.rpc("nook_login_ok", { p_key: key }); return json({ error: "not_confirmed" }, 403); }
    if (wrong(r.error)) return await miss("wrong_password", 401);
    if (code === "over_request_rate_limit" || (r.error as { status?: number }).status === 429) return json({ error: "busy" }, 429);
    return json({ error: "server" }, 500);
  }
  await Promise.all([
    admin.rpc("nook_login_ok", { p_key: key }),
    admin.rpc("nook_login_ok", { p_key: all }),
    admin.rpc("nook_login_clear_ips", { p_key: email }),
  ]);
  return { access_token: r.data.session!.access_token, refresh_token: r.data.session!.refresh_token, upgraded };
}
