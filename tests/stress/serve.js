// The pretend server on a real (local) network, for the Android app's own code: a proxy that takes every connection for Nook's address
// and answers it here, over TLS with a certificate made for this run only. Faults are switched with POST /ctl on the plain port.
// node tests/stress/serve.js <folder with key.pem and cert.pem>
const http = require("http"), https = require("https"), net = require("net"), fs = require("fs"), path = require("path"), crypto = require("crypto");
const { Pretend } = require("./pretend");
const dir = process.argv[2], HOST = "dekvjxjwjknfydswkihy.supabase.co";
let srv = new Pretend(), f = {}, log = []; const open = new Set();
const body = q => new Promise(r => { const b = []; q.on("data", c => b.push(c)); q.on("end", () => r(Buffer.concat(b))); q.on("error", () => r(Buffer.concat(b))); });
const wait = ms => new Promise(r => setTimeout(r, ms));
// { m: method, u: part of the address, b: part of the body, n: how often }
const hit = (rule, q, b) => { if (!rule || (rule.m && rule.m !== q.method) || !q.url.includes(rule.u || "") || (rule.b && !b.toString().includes(rule.b))) return false; if (rule.n != null && rule.n-- <= 0) return false; return true; };
const tls = https.createServer({ key: fs.readFileSync(path.join(dir, "key.pem")), cert: fs.readFileSync(path.join(dir, "cert.pem")) }, async (q, r) => {
  const b = await body(q); if (f.slow) await wait(f.slow);
  if (hit(f.drop, q, b)) return q.socket.destroy();
  if (f.answer) { r.writeHead(f.answer.status, { "content-type": "application/json" }); return r.end(JSON.stringify(f.answer.body || {})); }
  const a = srv.handle(q.method, "https://" + HOST + q.url, q.headers, b); log.push(q.method + " " + q.url.split("?")[0]);
  if (hit(f.lose, q, b)) return q.socket.destroy();
  r.writeHead(a.status, a.headers); r.end(q.method === "HEAD" ? undefined : a.body);
});
// the live connection: text frames only
tls.on("upgrade", (q, s) => {
  s.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + crypto.createHash("sha1").update(q.headers["sec-websocket-key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").digest("base64") + "\r\n\r\n");
  const send = (op, d) => { const n = d.length, h = n < 126 ? Buffer.from([0x80 | op, n]) : n < 65536 ? Buffer.from([0x80 | op, 126, n >> 8, n & 255]) : null; if (h && !s.destroyed) s.write(Buffer.concat([h, d])); };
  const c = srv.socket(t => { if (!f.dead) send(1, Buffer.from(t)); }); c.bye = () => send(8, Buffer.from([3, 233])); let buf = Buffer.alloc(0);
  s.on("data", d => { buf = Buffer.concat([buf, d]); for (;;) { if (buf.length < 2) return; let n = buf[1] & 127, o = 2; if (n === 126) { if (buf.length < 4) return; n = buf.readUInt16BE(2); o = 4; } if (buf.length < o + 4 + n) return; const k = buf.subarray(o, o + 4), p = Buffer.from(buf.subarray(o + 4, o + 4 + n)).map((x, i) => x ^ k[i % 4]), op = buf[0] & 15; buf = buf.subarray(o + 4 + n); if (op === 1 && !f.dead) srv.hear(c, p.toString()); if (op === 8) s.end(); if (op === 9) send(10, p); } });
  const end = () => srv.gone(c); s.on("close", end); s.on("error", end);
});
const plain = http.createServer(async (q, r) => {
  const j = JSON.parse((await body(q)).toString() || "{}"); let out = {};
  if (q.url === "/reset") { srv = new Pretend(); f = {}; log = []; }
  if (q.url === "/user") { const id = srv.user(j.name); out = srv.session(id); }
  if (q.url === "/mutual") srv.mutual(j.a, j.b);
  if (q.url === "/ctl") f = j;
  if (q.url === "/wifi") { f.off = !j.on; if (!j.on) for (const s of open) s.destroy(); }
  if (q.url === "/bye") for (const c of srv.socks) if (c.bye) c.bye();
  if (q.url === "/table") out = { rows: srv.table(j.t) };
  if (q.url === "/files") out = { rows: [...srv.files.keys()].map(k => ({ k })) };
  r.end(JSON.stringify(out));
});
plain.on("connect", (q, s) => {
  s.on("error", () => {}); if (f.off || !q.url.startsWith(HOST)) return s.destroy();
  const t = net.connect(tls.address().port, "127.0.0.1", () => { s.write("HTTP/1.1 200 OK\r\n\r\n"); t.pipe(s); s.pipe(t); }); open.add(s); t.on("error", () => s.destroy()); s.on("close", () => { open.delete(s); t.destroy(); });
});
tls.listen(0, "127.0.0.1", () => plain.listen(0, "127.0.0.1", () => console.log(plain.address().port)));
