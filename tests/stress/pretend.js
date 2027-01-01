// A pretend Nook server for the stress test: accounts, posts, messages, notes and the live connection, kept in memory. It answers like the
// real one where the apps look (filters, ids that are taken, live inserts). It does NOT prove the real database's own rules.
const crypto = require("crypto");
const b64u = o => Buffer.from(JSON.stringify(o)).toString("base64url");
const cors = { "access-control-allow-origin": "*", "access-control-allow-headers": "*", "access-control-allow-methods": "*", "access-control-expose-headers": "*" };
const ID = { accounts: ["id"], follows: ["follower_id", "followee_id"], blocks: ["blocker_id", "blocked_id"], likes: ["post_id", "user_id"], reposts: ["post_id", "user_id"], post_saves: ["post_id", "user_id"], notes_self: ["owner_id", "id"], key_backups: ["user_id", "mode"], devices: ["user_id", "device_id"], dm_mutes: ["owner_id", "target_id"], push_subs: ["endpoint"], post_shares: ["post_id", "user_id"], posts: ["id"], messages: ["id"] };
// who may read a row, for the tables where it matters here
const SEE = { messages: (r, me) => r.sender_id === me || r.recipient_id === me, notes_self: (r, me) => r.owner_id === me, key_backups: (r, me) => r.user_id === me, notifications: (r, me) => r.user_id === me, post_saves: (r, me) => r.user_id === me, dm_mutes: (r, me) => r.owner_id === me, posts: (r, me) => !r.archived_at || r.user_id === me };

class Pretend {
  constructor() { this.t = {}; this.files = new Map(); this.socks = new Set(); this.seq = 1; this.users = new Map(); this.log = []; this.clock = 0; }
  table(n) { return this.t[n] || (this.t[n] = []); }
  now() { this.clock = Math.max(this.clock + 1, Date.now()); return new Date(this.clock).toISOString(); }
  user(name) {
    const id = crypto.randomUUID(), email = name + "@example.com";
    this.users.set(id, { id, email });
    this.table("accounts").push({ id, username: name, display_name: name, bio: "", avatar: null, banner: null, banner_theme: "default", deactivated: false, public_key: null, created_at: "2025-01-01T00:00:00Z" });
    return id;
  }
  session(id, ttl = 3600) {
    const u = this.users.get(id), exp = Math.floor(Date.now() / 1000) + ttl;
    const user = { id, aud: "authenticated", role: "authenticated", email: u.email, app_metadata: {}, user_metadata: {}, created_at: "2025-01-01T00:00:00Z" };
    return { access_token: b64u({ alg: "HS256", typ: "JWT" }) + "." + b64u({ sub: id, role: "authenticated", aud: "authenticated", email: u.email, exp, iat: exp - ttl, session_id: crypto.randomUUID() }) + ".sig", refresh_token: "r." + id + "." + crypto.randomBytes(5).toString("hex"), token_type: "bearer", expires_in: ttl, expires_at: exp, user };
  }
  mutual(a, b) { this.table("follows").push({ follower_id: a, followee_id: b, created_at: this.now() }, { follower_id: b, followee_id: a, created_at: this.now() }); }

  // one request; returns { status, headers, body }
  handle(method, href, headers, body) {
    const url = new URL(href), p = url.pathname, H = {};
    for (const k in headers) H[k.toLowerCase()] = headers[k];
    const out = (b, status = 200, h = {}) => ({ status, headers: { ...cors, "content-type": "application/json", ...h }, body: b === undefined ? "" : JSON.stringify(b) });
    if (method === "OPTIONS") return { status: 204, headers: cors, body: "" };
    let me = null;
    try { me = JSON.parse(Buffer.from((H.authorization || "").split(" ")[1].split(".")[1], "base64url")).sub || null; } catch (e) {}
    const J = () => { try { return JSON.parse(body ? body.toString() : "null"); } catch (e) { return null; } };
    this.log.push(method + " " + p);
    // a login ended on another phone (supabase/session_alive.sql)
    if (me && this.ended && p.startsWith("/rest/v1/")) { let sid = null; try { sid = JSON.parse(Buffer.from(H.authorization.split(" ")[1].split(".")[1], "base64url")).session_id; } catch (e) {} if (this.ended.has(sid)) return out({ code: "PT401", details: null, hint: "Sign in again", message: "JWT session ended" }, 401); }
    if (this.noRenew && p.startsWith("/auth/v1/token")) return out({ error: "invalid_grant", error_code: "refresh_token_not_found" }, 400);
    if (p.startsWith("/auth/v1/token")) { const id = String((J() || {}).refresh_token || "").split(".")[1]; return this.users.has(id) ? out(this.session(id)) : out({ error: "invalid_grant", error_code: "refresh_token_not_found" }, 400); }
    if (p.startsWith("/auth/v1/user")) return me ? out(this.session(me).user) : out({ msg: "no session" }, 401);
    if (p.startsWith("/auth/v1/")) return out({});
    if (p.startsWith("/storage/v1/object/sign/")) { const b = J() || {}; const bk = p.split("/")[5]; const one = f => ({ path: f, signedURL: "/object/public/" + bk + "/" + f + "?token=1", error: null }); return out(b.paths ? b.paths.map(one) : one(p.split("/").slice(6).join("/"))); }
    if (p.startsWith("/storage/v1/object/")) {
      const key = p.replace("/storage/v1/object/", "").replace(/^(public|authenticated)\//, "");
      if (method === "POST" || method === "PUT") { this.files.set(key, body); return out({ Key: key, Id: "x" }); }
      if (method === "DELETE") { const b = J(); (b && b.prefixes || []).forEach(x => this.files.delete(key.split("/")[0] + "/" + x)); return out([]); }
      const f = this.files.get(key); return f ? { status: 200, headers: { ...cors, "content-type": "application/octet-stream" }, body: f } : out({ error: "not found" }, 404);
    }
    if (p.startsWith("/functions/v1/")) return out({ ok: true });
    if (!p.startsWith("/rest/v1/")) return out({});
    const name = p.replace("/rest/v1/", "");
    if (name.startsWith("rpc/")) return out(this.rpc(name.slice(4), J() || {}, me));
    // the feed's view: the posts everybody may see
    if (name === "posts_feed") return this.rest(method, "posts", url.searchParams, H, J(), me, out, r => !r.archived_at);
    return this.rest(method, name, url.searchParams, H, J(), me, out);
  }

  rpc(fn, a, me) {
    if (fn === "my_age_verified") return true;
    if (fn === "nook_typing") {
      const f = this.table("follows"), to = a.p_to, has = (x, y) => f.some(r => r.follower_id === x && r.followee_id === y);
      if (me && to !== me && has(me, to) && has(to, me)) this.cast("tp-" + to, "typing", { from: me, on: !!a.p_on });
      return null;
    }
    if (fn === "dm_inbox") {
      const last = new Map(), un = new Map();
      this.table("messages").forEach(m => { const o = m.sender_id === me ? m.recipient_id : m.recipient_id === me ? m.sender_id : null; if (!o) return; last.set(o, m); if (m.recipient_id === me && !m.read_at) un.set(o, (un.get(o) || 0) + 1); });
      return [...last].map(([o, m]) => ({ ...m, other_id: o, unread: un.get(o) || 0 }));
    }
    if (/discover|search|stats/.test(fn)) return [];
    return null;
  }

  match(q, me, name) {
    const tests = [];
    const one = (col, expr) => {
      let neg = false; if (expr.startsWith("not.")) { neg = true; expr = expr.slice(4); }
      const i = expr.indexOf("."), op = expr.slice(0, i), v = expr.slice(i + 1), c = col.split("->")[0];
      const num = x => (typeof x === "number" ? Number(v) : v);
      const f = { eq: r => String(r[c]) === v, neq: r => String(r[c]) !== v, is: r => (v === "null" ? r[c] == null : String(r[c]) === v), gt: r => r[c] > num(r[c]), gte: r => r[c] >= num(r[c]), lt: r => r[c] < num(r[c]), lte: r => r[c] <= num(r[c]), in: r => v.slice(1, -1).split(",").map(x => x.replace(/^"|"$/g, "")).includes(String(r[c])) }[op] || (() => true);
      return r => f(r) !== neg;
    };
    const split = s => { const o = []; let d = 0, c = ""; for (const x of s) { if (x === "(") d++; if (x === ")") d--; if (x === "," && !d) { o.push(c); c = ""; } else c += x; } if (c) o.push(c); return o; };
    const tree = s => { const m = /^(and|or)\((.*)\)$/.exec(s); if (m) { const k = split(m[2]).map(tree); return m[1] === "and" ? r => k.every(f => f(r)) : r => k.some(f => f(r)); } const i = s.indexOf("."); return one(s.slice(0, i), s.slice(i + 1)); };
    for (const [k, v] of q) { if (["select", "order", "limit", "offset", "on_conflict", "columns"].includes(k)) continue; if (k === "or" || k === "and") tests.push(tree(k + v)); else tests.push(one(k, v)); }
    return r => (!SEE[name] || SEE[name](r, me)) && tests.every(f => f(r));
  }

  rest(method, name, q, H, body, me, out, only) {
    const rows = this.table(name), hit = this.match(q, me, name), back = /return=representation/.test(H.prefer || ""), single = /vnd.pgrst.object/.test(H.accept || "");
    const give = (list, status = 200) => single ? (list.length === 1 ? out(list[0], status) : out({ code: "PGRST116", message: "no rows", details: "The result contains " + list.length + " rows" }, 406)) : out(list, status, { "content-range": (list.length ? "0-" + (list.length - 1) : "*") + "/" + list.length });
    if (method === "GET" || method === "HEAD") {
      let l = rows.filter(only ? r => only(r) && hit(r) : hit);
      const ord = (q.get("order") || "").split(",").filter(Boolean).map(o => o.split("."));
      if (ord.length) l = l.slice().sort((a, b) => { for (const [c, d] of ord) { if (a[c] < b[c]) return d === "desc" ? 1 : -1; if (a[c] > b[c]) return d === "desc" ? -1 : 1; } return 0; });
      const n = l.length, off = Number(q.get("offset") || 0); l = l.slice(off, q.get("limit") ? off + Number(q.get("limit")) : undefined);
      if (method === "HEAD") return out(undefined, 200, { "content-range": "0-0/" + n });
      if (name === "posts") l = l.map(r => ({ ...r, media_inline: false, likes: [{ count: this.table("likes").filter(x => x.post_id === r.id).length }], reposts: [{ count: this.table("reposts").filter(x => x.post_id === r.id).length }] }));
      return give(l);
    }
    if (method === "POST") {
      const list = Array.isArray(body) ? body : [body], made = [], merge = /merge-duplicates/.test(H.prefer || ""), skip = /ignore-duplicates/.test(H.prefer || "");
      for (const b of list) {
        const keys = (q.get("on_conflict") || "").split(",").filter(Boolean), k = keys.length ? keys : ID[name] || ["id"];
        const same = rows.find(r => k.every(c => b[c] !== undefined && String(r[c]) === String(b[c])));
        if (same) { if (merge) { Object.assign(same, b, { updated_at: this.now() }); made.push(same); continue; } if (skip) continue; return out({ code: "23505", message: "duplicate key value violates unique constraint" }, 409); }
        if (name === "messages") { const F = (a, c) => this.table("follows").some(x => x.follower_id === a && x.followee_id === c); if (!F(b.sender_id, b.recipient_id) || !F(b.recipient_id, b.sender_id) || this.table("blocks").some(x => x.blocker_id === b.recipient_id && x.blocked_id === b.sender_id)) return out({ code: "42501", message: "new row violates row-level security policy" }, 403); }
        const r = { ...(name === "messages" ? { id: this.seq++, media: [], read_at: null } : { id: crypto.randomUUID() }), ...(name === "posts" ? { parent_id: null, media_url: null, edited_at: null, archived_at: null, mod_status: "ok" } : {}), created_at: this.now(), updated_at: this.now(), ...b };
        rows.push(r); made.push(r); this.live("INSERT", name, r);
      }
      return back || single ? give(made, 201) : out(undefined, 201);
    }
    const l = rows.filter(hit);
    if (method === "PATCH") {
      // one edit of a post every 15 seconds and ten changes of a profile a minute, as the real triggers do
      const cols = name === "posts" ? ["body", "media_url"] : name === "accounts" ? ["bio", "display_name", "avatar", "banner", "username"] : [];
      const edits = l.filter(r => cols.some(c => c in body && (body[c] ?? null) !== (r[c] ?? null)));
      if (name === "accounts") { const now = Date.now(); if (edits.some(r => r._edit && now - r._edit < 60000 && r._n >= 10)) return out({ code: "P0001", message: "rate_limited" }, 400); edits.forEach(r => { const on = r._edit && now - r._edit < 60000; for (const [k, v] of [["_n", on ? r._n + 1 : 1], ["_edit", on ? r._edit : now]]) Object.defineProperty(r, k, { value: v, writable: true, configurable: true, enumerable: false }); }); }
      else if (edits.some(r => r._edit && Date.now() - r._edit < 15000)) return out({ code: "P0001", message: "rate_limited" }, 400);
      if (name === "posts") edits.forEach(r => { Object.defineProperty(r, "_edit", { value: Date.now(), writable: true, configurable: true, enumerable: false }); });
      l.forEach(r => { Object.assign(r, body, { updated_at: this.now() }); if (name === "posts" && "body" in body) r.edited_at = this.now(); this.live("UPDATE", name, r); }); return back || single ? give(l) : out(undefined, 204); }
    if (method === "DELETE") { this.t[name] = rows.filter(r => !l.includes(r)); if (name === "messages") l.forEach(r => [r.sender_id, r.recipient_id].forEach(u => this.cast("dmdel-" + u, "del", { id: r.id }))); return back || single ? give(l) : out(undefined, 204); }
    return out({}, 405);
  }

  // ---- the live connection (both message shapes the apps speak) ----
  socket(send) { const s = { send, chans: new Map(), arr: false }; this.socks.add(s); return s; }
  gone(s) { this.socks.delete(s); }
  out(s, topic, event, payload, ref = null, jr = null) { try { s.send(JSON.stringify(s.arr ? [jr, ref, topic, event, payload] : { topic, event, payload, ref, join_ref: jr })); } catch (e) {} }
  hear(s, text) {
    if (!/^[[{]/.test(text)) return; // (typing signals come packed; they are not needed here)
    const m = JSON.parse(text); s.arr = Array.isArray(m);
    const [jr, ref, topic, event, payload] = s.arr ? m : [m.join_ref, m.ref, m.topic, m.event, m.payload];
    if (event === "phx_join") {
      const cfg = ((payload.config || {}).postgres_changes || []).map((c, i) => ({ ...c, id: i + 1 + s.chans.size * 100 }));
      s.chans.set(topic, { cfg, jr });
      this.out(s, topic, "phx_reply", { status: "ok", response: { postgres_changes: cfg } }, ref, jr);
      if (cfg.length) this.out(s, topic, "system", { status: "ok", extension: "postgres_changes", channel: topic.replace("realtime:", ""), message: "Subscribed to PostgreSQL" }, null, jr);
    } else if (event === "phx_leave") { s.chans.delete(topic); this.out(s, topic, "phx_reply", { status: "ok", response: {} }, ref, jr); }
    else if (event === "broadcast") { for (const o of this.socks) if (o !== s && o.chans.has(topic)) this.out(o, topic, "broadcast", payload); }
    else this.out(s, topic, "phx_reply", { status: "ok", response: {} }, ref, jr);
  }
  cast(topic, event, payload) { for (const s of this.socks) if (s.chans.has("realtime:" + topic)) this.out(s, "realtime:" + topic, "broadcast", { type: "broadcast", event, payload }); }
  live(type, table, record) {
    for (const s of this.socks) for (const [topic, ch] of s.chans) {
      const ids = ch.cfg.filter(c => c.table === table && (c.event === "*" || c.event === type) && (!c.filter || (([col, v]) => String(record[col]) === v)(c.filter.split("=eq.")))).map(c => c.id);
      if (ids.length) this.out(s, topic, "postgres_changes", { ids, data: { type, table, schema: "public", record, columns: Object.keys(record).map(name => ({ name, type: typeof record[name] === "number" ? "int8" : "text" })), commit_timestamp: this.now(), errors: null } });
    }
  }
}
module.exports = { Pretend, cors };
