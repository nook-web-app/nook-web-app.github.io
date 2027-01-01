// One account on several devices, and bad wifi, on the website: the real app.js in separate browsers against the pretend server.
// node tests/stress/web.js [part of a scenario's name]
const http = require("http"), fs = require("fs"), path = require("path");
const { chromium, devices } = require("playwright");
const { Pretend } = require("./pretend");
const root = path.join(__dirname, "../.."), HOST = "dekvjxjwjknfydswkihy.supabase.co";
const MIME = { ".html": "text/html", ".js": "text/javascript", ".css": "text/css", ".png": "image/png", ".woff2": "font/woff2", ".webmanifest": "application/manifest+json", ".json": "application/json", ".txt": "text/plain" };
// a site can put out a new version while a device is using it (ver)
const siteOf = (o = {}) => http.createServer((q, r) => { const p = path.join(root, decodeURIComponent(q.url.split("?")[0]).replace(/\/$/, "/index.html")); if (!p.startsWith(root) || !fs.existsSync(p) || fs.statSync(p).isDirectory()) { r.writeHead(404); return r.end(); } r.writeHead(200, { "content-type": MIME[path.extname(p)] || "application/octet-stream" });
  if (o.ver && p.endsWith("/app.js")) return r.end(fs.readFileSync(p, "utf8").replace(/APP_VERSION = "[^"]*"/, 'APP_VERSION = "' + o.ver + '"')); if (o.ver && p.endsWith("/CLAUDE_READ_THIS.txt")) return r.end("## " + o.ver + "\n- new: x\n"); fs.createReadStream(p).pipe(r); });
const site = siteOf();
const wait = ms => new Promise(r => setTimeout(r, ms));
async function until(f, ms = 8000) { const t = Date.now(); for (;;) { let v; try { v = await f(); } catch (e) {} if (v) return Date.now() - t || 1; if (Date.now() - t > ms) return 0; await wait(60); } }
let browser, port;

class Device {
  constructor(srv, uid, name) { Object.assign(this, { srv, uid, name, online: true, lose: null, drop: null, slow: 0, socks: new Set(), dead: false, errs: [] }); }
  async open(keyFrom) {
    this.ctx = await browser.newContext({ ...devices["Pixel 7"], serviceWorkers: this.sw ? "allow" : "block" });
    await this.ctx.route(u => u.hostname !== "localhost" && !/^(data|blob):/.test(u.href), async route => {
      const q = route.request(), url = q.url();
      if (!this.online) return route.abort("internetdisconnected");
      if (!url.includes(HOST)) return route.fulfill({ status: 200, headers: { "access-control-allow-origin": "*" }, contentType: "application/json", body: "{}" });
      if (this.slow) await wait(this.slow);
      if (!this.online || (this.drop && this.drop(q.method(), url))) return route.abort("connectionreset").catch(() => {});
      if (this.hotel) return route.fulfill({ status: 200, headers: { "access-control-allow-origin": "*" }, contentType: "text/html", body: "<html><body>Welcome, please accept the terms</body></html>" }).catch(() => {});
      if (this.answer) return route.fulfill({ headers: { "access-control-allow-origin": "*", "access-control-allow-headers": "*", "access-control-allow-methods": "*" }, contentType: "application/json", ...this.answer }).catch(() => {});
      const a = this.srv.handle(q.method(), url, q.headers(), q.postDataBuffer());
      if (this.lose && this.lose(q.method(), url, q.postData())) return route.abort("connectionreset").catch(() => {});
      return route.fulfill(a).catch(() => {});
    });
    await this.ctx.routeWebSocket(u => u.hostname === HOST, ws => {
      if (!this.online) { ws.close(); return; }
      const s = this.srv.socket(t => { if (!this.dead) ws.send(t); }); s.ws = ws; this.socks.add(s);
      ws.onMessage(t => { if (!this.dead && this.online) this.srv.hear(s, String(t)); });
      ws.onClose(() => { this.srv.gone(s); this.socks.delete(s); });
    });
    await this.ctx.addInitScript(([s, uid]) => { try { if (!localStorage.getItem("nook-seeded")) { localStorage.setItem("nook-seeded", "1"); localStorage.setItem("sb-dekvjxjwjknfydswkihy-auth-token", JSON.stringify(s)); localStorage.setItem("nook-local-uid", uid); localStorage.setItem("nook-install-hide", String(Date.now() + 864e5)); } } catch (e) {} }, [this.srv.session(this.uid), this.uid]);
    if (keyFrom) { const k = await keyFrom.key(); const p = await this.ctx.newPage(); await p.goto("http://localhost:" + (this.port || port) + "/manifest.webmanifest"); await p.evaluate(putKey, [this.uid, k]); await p.close(); }
    await this.page();
    return this;
  }
  async page() {
    this.p = await this.ctx.newPage();
    this.p.on("pageerror", e => this.errs.push(e.message));
    await this.p.goto("http://localhost:" + (this.port || port) + "/index.html");
    if (!await until(() => this.p.evaluate(() => !!sbUser && !!S && document.querySelectorAll("#nav button").length > 2), 15000)) throw new Error(this.name + " did not start: " + this.errs.join(" | "));
    return this;
  }
  async key() { await until(() => this.p.evaluate(() => ensureE2E().then(() => true))); return this.p.evaluate(async uid => { const r = await readLocalKeys(await keyDb(), uid); return { priv: await crypto.subtle.exportKey("jwk", r.priv), pub: r.pub }; }, this.uid); }
  async wifi(on) { this.online = on; if (!on) { for (const s of this.socks) { this.srv.gone(s); s.ws.close().catch(() => {}); } this.socks.clear(); } await this.ctx.setOffline(!on); }
  // the app is killed (no goodbye) and opened again
  async kill() { await this.p.close({ runBeforeUnload: false }); }
  chat(other) { return this.p.evaluate(o => openDm(o), other).then(() => this.p.waitForSelector(".cdock textarea")); }
  host() { return this.port || port; }
  send() { return this.p.locator(".cdock .cin > button").last().click(); }
  // (what covers the chat, like the notice about the Android app, is closed first)
  async say(t) { await this.p.click("#layer .sx", { timeout: 300 }).catch(() => {}); await this.p.fill(".cdock textarea", t); await this.p.locator(".cdock .cin > button").last().click({ timeout: 6000 }).catch(() => {}); }
  shows() { return this.p.evaluate(() => [...document.querySelectorAll("[data-mid], .tmpm")].map(e => (e._m && e._m.text) || e.innerText.trim())); }
  posts() { return this.p.evaluate(() => S.posts.map(p => ({ text: p.text, remote: p.remote || null, id: p.id }))); }
}
async function putKey([uid, k]) { const priv = await crypto.subtle.importKey("jwk", k.priv, { name: "ECDH", namedCurve: "P-256" }, true, ["deriveKey"]); await new Promise((res, rej) => { const r = indexedDB.open("nook-keys", 1); r.onupgradeneeded = () => r.result.createObjectStore("k"); r.onsuccess = () => { const t = r.result.transaction("k", "readwrite"); t.objectStore("k").put({ priv, pub: k.pub }, uid); t.oncomplete = () => { r.result.close(); res(); }; }; r.onerror = () => rej(r.error); }); }

const post = (d, text) => d.p.evaluate(t => { const p = { id: uid(), text: t, t: Date.now(), imgs: [], liked: false, reposted: false, rc: 0, parent: null }; S.posts.unshift(p); persist(); pushPost(p); }, text);
const isIns = t => (m, u) => m === "POST" && u.includes("/rest/v1/" + t);
const once = f => { let done = false; return (...a) => { if (done || !f(...a)) return false; done = true; return true; }; };
// S on two devices and the friend F, all signed in, with the same key on both of S's devices
async function trio(friend = true) { const srv = new Pretend(), s = srv.user("lvs"), f = srv.user("lvf"); srv.mutual(s, f); const F = friend ? await new Device(srv, f, "F").open() : null; if (F) await F.key(); const A = await new Device(srv, s, "A").open(); await A.key(); const B = await new Device(srv, s, "B").open(A); return { srv, s, f, A, B, F }; }
async function solo() { const srv = new Pretend(), s = srv.user("lvs"), f = srv.user("lvf"); srv.mutual(s, f); const F = await new Device(srv, f, "F").open(); await F.key(); const A = await new Device(srv, s, "A").open(); await A.key(); return { srv, s, f, A, F }; }

const T = {
  "message sent on one device shows in the open chat of the other": async ok => {
    const { srv, f, A, B } = await trio(); await A.chat(f); await B.chat(f); await until(() => B.p.evaluate(() => rtOk)); await wait(700);
    await A.say("from phone one"); const ms = await until(async () => (await B.shows()).includes("from phone one"), 20000);
    ok(ms && ms < 3000, "it is there at once (" + (ms || "never within 20 s") + " ms)"); ok(srv.table("messages").length === 1, "one message on the server");
  },
  "message whose answer is lost": async ok => {
    const { srv, f, A } = await solo(); await A.chat(f); A.lose = once(isIns("messages")); await A.say("hello once");
    await wait(2500); ok(srv.table("messages").length === 1, "one on the server"); ok((await A.shows()).filter(x => x === "hello once").length === 1, "one on the screen"); ok(await A.p.inputValue(".cdock textarea") === "", "the box is empty");
  },
  "ok sent twice, the second never arrives": async ok => {
    const { srv, f, A } = await solo(); await A.chat(f); await A.say("ok"); await until(() => srv.table("messages").length === 1); await wait(400);
    A.drop = isIns("messages"); await A.say("ok"); await wait(2500); const box = await A.p.inputValue(".cdock textarea"), n = (await A.shows()).filter(x => x === "ok").length;
    ok(n + (box === "ok" ? 1 : 0) === 2 && n === 1, "the second ok is back in the box, not taken for sent (" + n + " shown, box: " + box + ")");
  },
  "photo message whose answer is lost, sent again": async ok => {
    const { srv, f, A } = await solo(); await A.chat(f); A.lose = once(isIns("messages"));
    await A.p.setInputFiles(".cdock input[type=file]", path.join(root, "icon-192.png")); await A.p.waitForSelector(".cdock img"); await wait(500); await A.say("look");
    await wait(3500); const again = await A.p.inputValue(".cdock textarea"); if (again) await A.send(); await wait(3000);
    ok(srv.table("messages").length === 1, "the friend gets it once (" + srv.table("messages").length + ")");
  },
  "wifi goes away while a message is sent": async ok => {
    const { srv, f, A } = await solo(); await A.chat(f); A.slow = 600; const p = A.say("in the lift"); await p; await wait(200); await A.wifi(false); await wait(2500); await A.wifi(true); A.slow = 0; await wait(7500);
    const box = await A.p.inputValue(".cdock textarea"), n = srv.table("messages").length; ok(n + (box === "in the lift" ? 1 : 0) === 1, "sent once, or back in the box (" + n + " sent, box: " + box + ")");
  },
  "live connection dies without a word": async ok => {
    const { srv, s, f, A, F } = await solo(); await A.chat(f); await F.chat(s); await until(() => A.p.evaluate(() => rtOk)); A.dead = true; await F.say("are you there"); const ms = await until(async () => (await A.shows()).includes("are you there"), 25000); ok(ms, "the message still comes (" + ms + " ms)");
  },
  "post whose answer is lost": async ok => { const { srv, A } = await solo(); A.lose = once(isIns("posts")); await post(A, "one post"); await wait(1500); await A.p.evaluate(() => retryUnsent()); await wait(1500); ok(srv.table("posts").length === 1, "one post (" + srv.table("posts").length + ")"); ok((await A.posts()).filter(p => p.text === "one post" && p.remote).length === 1, "and the app knows it is sent"); },
  "post written offline, app killed, opened again": async ok => {
    const { srv, A } = await solo(); await A.wifi(false); await post(A, "from the tunnel"); await wait(900); await A.kill(); await A.wifi(true); await A.page();
    ok(await until(() => srv.table("posts").length === 1, 15000), "it is sent by itself"); await wait(2000); ok(srv.table("posts").length === 1, "once");
  },
  "wifi on and off 12 times during posts and messages": async ok => {
    const { srv, f, A } = await solo(); await A.chat(f); let said = 0;
    for (let i = 0; i < 12; i++) { await A.wifi(i % 2 === 0 ? false : true); if (i % 3 === 0) await post(A, "flap " + i); await wait(250); }
    await A.wifi(true); ok(await until(async () => (await A.posts()).filter(p => /^flap/.test(p.text)).every(p => p.remote), 60000), "every post arrived"); await wait(500);
    const t = srv.table("posts").map(p => p.body); ok(new Set(t).size === t.length && t.length === 4, "each one once (" + t.length + ")");
  },
  "one device deletes a post while the other is offline and likes it": async ok => {
    const { srv, A, B } = await trio(false); await post(A, "short life"); await until(() => srv.table("posts").length === 1); await B.p.evaluate(() => loadFeed()); ok(await until(async () => (await B.posts()).some(p => p.text === "short life")), "it was on both"); await B.p.evaluate(() => S.posts.forEach(p => { p.t -= 200000; }));
    await B.wifi(false); await A.p.evaluate(() => { const p = S.posts.find(x => x.text === "short life"); return deletePost ? deletePost(p) : null; }).catch(() => {}); await A.p.evaluate(() => { const p = S.posts.find(x => x.text === "short life"); if (p) { S.posts = S.posts.filter(x => x !== p); persist(); serverDelete([p]); } });
    ok(await until(() => srv.table("posts").length === 0), "it is gone on the server"); await B.wifi(true); await wait(1500); await B.p.evaluate(() => { feedTries = 0; return loadFeed(); }).catch(() => {});
    ok(await until(async () => !(await B.posts()).some(p => p.text === "short life"), 9000), "and on the other device"); await wait(1500); ok(srv.table("posts").length === 0, "and it does not come back");
  },
  "notes written on both devices while offline": async ok => {
    const { srv, A, B } = await trio(false); const note = (d, c, t) => d.p.evaluate(([c, t]) => { let x = S.chats.find(y => y.id === c); if (!x) { x = { id: c, name: "Notes", t: Date.now(), msgs: [], draft: "" }; S.chats.unshift(x); } x.msgs.push({ id: uid(), text: t, t: Date.now(), imgs: [] }); persist(); }, [c, t]);
    const has = d => d.p.evaluate(() => { const x = S.chats.find(y => y.id === "n1"); return x ? x.msgs.map(m => m.text).sort().join() : ""; }), sync = d => d.p.evaluate(() => notesSync());
    await note(A, "n1", "start"); await until(() => srv.table("notes_self").some(r => r.id.startsWith("m:"))); await sync(B); ok(await until(async () => (await has(B)) === "start"), "a note comes over");
    await A.wifi(false); await B.wifi(false); await note(A, "n1", "from A"); await note(B, "n1", "from B"); await wait(500); await A.wifi(true); await B.wifi(true);
    ok(await until(async () => { await sync(A); await sync(B); await wait(300); return (await has(A)) === "from A,from B,start" && (await has(B)) === "from A,from B,start"; }, 20000), "both have both (" + await has(A) + " | " + await has(B) + ")");
  },
  "a list added on each device while offline": async ok => {
    const { A, B } = await trio(false); const add = (d, n) => d.p.evaluate(n => { S.lists.push({ id: uid(), name: n, desc: "", ids: [] }); persist(); }, n), has = d => d.p.evaluate(() => S.lists.map(l => l.name).sort().join()), sync = d => d.p.evaluate(() => notesSync());
    await add(A, "start"); await wait(3500); await sync(A); await wait(500); await until(async () => { await sync(B); await wait(200); return (await has(B)) === "start"; });
    await A.wifi(false); await B.wifi(false); await add(A, "from A"); await add(B, "from B"); await wait(400); await A.wifi(true); await B.wifi(true);
    for (let i = 0; i < 5; i++) { await sync(A); await wait(500); await sync(B); await wait(500); }
    ok((await has(A)) === "from A,from B,start" && (await has(B)) === (await has(A)), "both lists survive (" + await has(A) + " | " + await has(B) + ")");
  },
  "a new account opened on two devices at the same moment": async ok => {
    const srv = new Pretend(), s = srv.user("lvn"); const A = new Device(srv, s, "A"), B = new Device(srv, s, "B"); A.slow = B.slow = 250; await Promise.all([A.open(), B.open()]); await wait(2500);
    for (const d of [A, B]) { d.slow = 0; d.state = await d.p.evaluate(async () => { try { await ensureE2E(); return "open"; } catch (e) { return "locked"; } }); d.pub = await d.p.evaluate(async uid => (await readLocalKeys(await keyDb(), uid) || {}).pub, s); }
    const pub = srv.table("accounts").find(a => a.id === s).public_key; ok([A, B].filter(d => d.pub === pub).length >= 1, "one device holds the account's key"); ok([A, B].filter(d => d.state === "open" && d.pub !== pub).length === 0, "none works on with another key (" + A.state + ", " + B.state + ")");
    if (A.state === "locked" || B.state === "locked") console.log("   note: the second device has to open the messages once");
  },
  "typing shows to the friend and stops": async ok => {
    const { srv, s, f, A, F } = await trio(); await A.chat(f); await F.chat(s);
    await F.p.evaluate(s => cacheWrite("inbox:" + sbUser.id, [{ other: s }]), s); const sees = () => F.p.evaluate(s => typeIn.has(s), s);
    await A.p.locator(".cdock textarea").first().pressSequentially("hel", { delay: 40 }); ok(await until(sees, 4000), "the friend sees it"); await A.p.locator(".cdock textarea").first().fill(""); ok(await until(async () => !(await sees()), 4000), "and it stops");
  },
  "a login ended on another phone": async ok => {
    const { srv, A } = await solo(); const sid = await A.p.evaluate(async () => JSON.parse(atob((await sb.auth.getSession()).data.session.access_token.split(".")[1].replace(/-/g, "+").replace(/_/g, "/"))).session_id);
    srv.ended = new Set([sid]); srv.noRenew = true; await A.p.evaluate(() => loadFeed()).catch(() => {});
    ok(await until(() => A.p.evaluate(() => !sbUser && !document.querySelector(".cdock")).catch(() => false), 9000), "the phone is signed out by itself"); await wait(2500); ok(await A.p.evaluate(() => !sbUser && stack[stack.length - 1].r === "auth"), "and the sign in screen stays");
  },
  "two tabs of the same browser": async ok => {
    const { srv, A } = await solo(); const p1 = A.p; await A.page(); const p2 = A.p; A.p = p1; await post(A, "tab one"); await wait(700); A.p = p2; await post(A, "tab two"); await wait(1500); await p1.close(); await p2.close(); await A.page();
    await A.p.evaluate(() => loadFeed()).catch(() => {}); ok(await until(async () => { const t = (await A.posts()).map(p => p.text); return t.includes("tab one") && t.includes("tab two"); }, 9000), "both posts are there after opening again"); const t = (await A.posts()).map(p => p.text); ok(new Set(t).size === t.length && srv.table("posts").length === 2, "none doubled (" + t.join() + ")");
  },
  "an update waits for work and for typing": async ok => {
    const { f, A } = await solo(); const busy = () => A.p.evaluate(() => typeof nookBusy === "function" ? nookBusy() : "no check at all");
    ok((await busy()) === false, "nothing to wait for on the home page (" + await busy() + ")"); A.slow = 1500; await post(A, "uploading"); await wait(200); ok((await busy()) === true, "waits during a post"); await until(async () => !(await busy()), 15000); A.slow = 0; ok((await busy()) === false, "and goes on after it");
    await A.chat(f); await A.p.fill(".cdock textarea", "half a sen"); ok((await busy()) === true, "waits while something is typed"); await A.p.fill(".cdock textarea", ""); ok((await busy()) === false, "and not after");
  },
  "a real update while posting with a photo": async ok => {
    const o = {}, st = siteOf(o); await new Promise(r => st.listen(0, "127.0.0.1", r));
    const srv = new Pretend(), s = srv.user("lvs"), A = new Device(srv, s, "A"); A.sw = true; A.port = st.address().port; await A.open();
    const old = await A.p.evaluate(() => navigator.serviceWorker.ready.then(() => APP_VERSION));
    ok(await until(() => A.p.evaluate(() => !!navigator.serviceWorker.controller), 8000), "the app runs from its own copy");
    await A.p.evaluate(() => { const c = document.createElement("canvas"); c.width = c.height = 400; const x = c.getContext("2d"); for (let i = 0; i < 400; i++) { x.fillStyle = "hsl(" + i * 7 + ",80%,50%)"; x.fillRect(i, 0, 1, 400); } window.pic = c.toDataURL("image/png"); });
    o.ver = "99.0.0"; A.slow = 1200;
    await A.p.evaluate(() => { const p = { id: uid(), text: "mid upload", t: Date.now(), imgs: [pic], liked: false, reposted: false, rc: 0, parent: null }; S.posts.unshift(p); persist(); pushPost(p); });
    // the new version is found, and the person leaves the app at once
    await A.p.evaluate(() => { navigator.serviceWorker.register("sw.js?v=99.0.0"); Object.defineProperty(document, "visibilityState", { get: () => "hidden", configurable: true }); document.dispatchEvent(new Event("visibilitychange")); window.oldPage = true; });
    let early = false; const seen = await until(async () => { const v = await A.p.evaluate(() => APP_VERSION); if (v !== old && !srv.table("posts").length) early = true; return v === "99.0.0"; }, 30000);
    ok(seen, "the new version came by itself (" + seen + " ms)"); ok(!early, "only after the post was on the server"); A.slow = 0;
    ok(await until(async () => (await A.posts()).some(p => p.text === "mid upload" && p.remote), 9000), "the new version shows the post as sent");
    await wait(1500); const rows = srv.table("posts"); ok(rows.length === 1, "one post (" + rows.length + ")"); ok(rows[0] && String(rows[0].media_url || "").includes("http"), "with its photo"); ok(!A.errs.length, "no errors " + A.errs.join("|")); st.close();
  },
  "a real update while typing a message": async ok => {
    const o = {}, st = siteOf(o); await new Promise(r => st.listen(0, "127.0.0.1", r));
    const srv = new Pretend(), s = srv.user("lvs"), f = srv.user("lvf"); srv.mutual(s, f); const F = await new Device(srv, f, "F").open(); await F.key(); const A = new Device(srv, s, "A"); A.sw = true; A.port = st.address().port; await A.open(); await A.key();
    await until(() => A.p.evaluate(() => !!navigator.serviceWorker.controller), 8000); await A.chat(f); await A.p.fill(".cdock textarea", "not finished"); o.ver = "99.0.0";
    const leave = v => A.p.evaluate(v => { Object.defineProperty(document, "visibilityState", { get: () => v, configurable: true }); document.dispatchEvent(new Event("visibilitychange")); }, v);
    await A.p.evaluate(() => navigator.serviceWorker.register("sw.js?v=99.0.0").then(() => {})); await wait(2500); await leave("hidden"); await wait(5000);
    ok(await A.p.evaluate(() => APP_VERSION) !== "99.0.0", "no reload while words are in the box"); ok(await A.p.inputValue(".cdock textarea") === "not finished", "the words are still there"); await leave("visible");
    await A.p.click("#layer .sx", { timeout: 1500 }).catch(() => {}); A.slow = 700; await A.p.locator(".cdock .cin > button").last().click({ timeout: 4000 }).catch(async e => { throw e; }); await leave("hidden"); ok(await until(() => A.p.evaluate(() => APP_VERSION === "99.0.0"), 25000), "it updates once the message is gone"); A.slow = 0;
    ok(srv.table("messages").length === 1, "one message (" + srv.table("messages").length + ")"); st.close();
  },
  "login that runs out while offline": async ok => {
    const { srv, A } = await solo(); await A.wifi(false); await A.p.evaluate(() => { const k = "sb-dekvjxjwjknfydswkihy-auth-token", s = JSON.parse(localStorage.getItem(k)); s.expires_at = Math.floor(Date.now() / 1000) - 5; localStorage.setItem(k, JSON.stringify(s)); }); await wait(300); await A.kill(); await A.wifi(true); A.lose = once((m, u) => u.includes("/auth/v1/token")); await A.page();
    ok(await A.p.evaluate(() => !!sbUser), "still signed in"); await post(A, "after the night"); ok(await until(() => srv.table("posts").length === 1, 9000), "and it can post");
  },
};

Object.assign(T, require("./more")({ Pretend, Device, trio, solo, post, isIns, once, until, wait, siteOf }));

(async () => {
  await new Promise(r => site.listen(0, "127.0.0.1", r)); port = site.address().port; browser = await chromium.launch();
  const want = Object.keys(T).filter(n => !process.argv[2] || process.argv[2].split("|").some(w => n.includes(w))); let bad = 0; const lines = [];
  const run = async n => { const l = []; const t = Date.now(); const ok = (c, m) => { l.push((c ? "  PASS " : "  FAIL ") + m); if (!c) bad++; }; try { await Promise.race([T[n](ok), wait(90000).then(() => { throw new Error("took too long"); })]); } catch (e) { bad++; l.push("  FAIL " + String(e.message || e).split("\n")[0]); } lines.push("# " + n + " (" + ((Date.now() - t) / 1000).toFixed(0) + " s)\n" + l.join("\n")); };
  const q = want.slice(); await Promise.all([0, 1, 2, 3].map(async () => { while (q.length) await run(q.shift()); }));
  console.log(lines.join("\n")); console.log(bad ? bad + " FAILED" : "ALL PASSED (pretend server)"); await browser.close(); site.close(); process.exit(bad ? 1 : 0);
})();
