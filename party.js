// DropLine "Listen Together": the host streams its live mix over WebRTC.
// Listeners join with a 6-character code. To serve any number of people, the
// host feeds a few listeners directly and those listeners relay the stream on
// (a tree), so the host's upload stays small. Everyone hears the same mix.
// Signalling uses the free public PeerJS server; audio flows peer-to-peer.

import { cleanName, cleanText, uniqueName, RateLimiter, checkRequest, CHAT_GAP_MS, CHAT_BURST, REQ_GAP_MS, MAX_PENDING_REQ, HISTORY } from './chat.js';

export const PREFIX = 'dropline-live-';
export const PUBLIC_LISTEN_URL = 'https://afzalwasfi.github.io/dropline/listen.html';
const ALPH = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
const MAX_DIRECT = 4;   // listeners fed directly by the host
const MAX_NODES = 60;     // listeners at once: every one is a direct data connection to the host (chat fan-out grows with it)
const MAX_RELAY = 3;    // listeners each listener may relay to
const OPEN_TIMEOUT = 15000; // ms to wait for a connection to the host to open
const OPEN_TRIES = 3;   // give up and say so after this many attempts that never open
const PEER_OPTS = {
  debug: 1,
  config: { iceServers: [{ urls: 'stun:stun.l.google.com:19302' }, { urls: 'stun:stun1.l.google.com:19302' }, { urls: 'stun:global.stun.twilio.com:3478' }] },
};

function PeerCtor() { const P = window.Peer || (window.peerjs && window.peerjs.Peer); if (!P) throw new Error('PeerJS failed to load'); return P; }
export function makeCode() {
  const b = new Uint8Array(6); crypto.getRandomValues(b);
  return Array.from(b, (v) => ALPH[v % ALPH.length]).join('');
}
export function normCode(s) { return String(s || '').toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, 6); }

// Ask for high-quality stereo Opus (WebRTC defaults are tuned for voice).
export function hiFi(sdp) {
  const m = sdp.match(/a=rtpmap:(\d+) opus\/48000\/2/i);
  if (!m) return sdp;
  const pt = m[1], extra = 'stereo=1;sprop-stereo=1;maxaveragebitrate=256000;useinbandfec=1;cbr=0';
  const re = new RegExp(`a=fmtp:${pt} ([^\\r\\n]*)`);
  if (re.test(sdp)) {
    return sdp.replace(re, (all, p) => {
      const kept = p.split(';').map((x) => x.trim()).filter((x) => x && !/^(stereo|sprop-stereo|maxaveragebitrate|useinbandfec|cbr)=/.test(x));
      return `a=fmtp:${pt} ${[...kept, extra].join(';')}`;
    });
  }
  return sdp.replace(m[0], `${m[0]}\r\na=fmtp:${pt} ${extra}`);
}
const CALL_OPTS = { sdpTransform: hiFi };

function openPeer(id) {
  const Peer = PeerCtor();
  return new Promise((resolve, reject) => {
    const p = id ? new Peer(id, PEER_OPTS) : new Peer(PEER_OPTS);
    const t = setTimeout(() => { p.destroy(); reject(new Error('Could not reach the session server')); }, 15000);
    p.once('open', () => { clearTimeout(t); resolve(p); });
    p.once('error', (e) => { clearTimeout(t); p.destroy(); reject(e); });
  });
}

// ---------------------------------------------------------------- host
export class PartyHost {
  // opts: { hostName, allowRequests, onChat(msg), onRequest(query, fromName) -> Promise<{ok,msg,title?}>, pendingRequests() -> n }
  constructor(stream, onChange, opts = {}) {
    this.stream = stream; this.onChange = onChange || (() => {});
    this.nodes = new Map(); // id -> {id, conn, parent: 'host'|id, children, depth, ok, call, canRelay, name, chatRl, reqRl}
    this.meta = {}; this.code = null; this.peer = null;
    this.opts = opts;
    this.hostName = cleanName(opts.hostName) || 'Host';
    this.allowRequests = opts.allowRequests !== false;
    this.history = []; this.seq = 0;
  }
  async start() {
    let lastErr;
    for (let i = 0; i < 5; i++) {
      const code = makeCode();
      try { this.peer = await openPeer(PREFIX + code); this.code = code; break; }
      catch (e) { lastErr = e; if (e && e.type !== 'unavailable-id') break; }
    }
    if (!this.peer) throw lastErr || new Error('Could not start session');
    this.peer.on('connection', (conn) => this.onConn(conn));
    this.peer.on('disconnected', () => { if (!this.closed) try { this.peer.reconnect(); } catch { /* */ } });
    this.peer.on('error', (e) => console.warn('party host', e && e.type, e));
    this.onChange();
    return this.code;
  }
  get count() { return this.nodes.size; }
  onConn(conn) {
    conn.on('open', () => {
      conn.on('data', (msg) => this.onMsg(conn, msg));
    });
    // a stale connection closing late must not delete the node that has since reconnected on a new one
    const gone = () => { const n = this.nodes.get(conn.peer); if (!n || n.conn === conn) this.drop(conn.peer); };
    conn.on('close', gone);
    conn.on('error', gone);
  }
  onMsg(conn, msg) {
    if (this.closed || !msg || typeof msg !== 'object') return;
    const id = conn.peer;
    if (typeof id !== 'string' || id === 'host') return; // 'host' is the tree's name for the PC itself
    if (msg.type === 'hello') {
      const known = this.nodes.get(id), now = Date.now();
      if (!known && this.nodes.size >= MAX_NODES) { try { conn.close(); } catch { /* */ } return; }
      if (known && now - (known.helloAt || 0) < 3000) return; // an honest retry waits 12 s; this is a loop
      this.assign(id, conn, null, msg.canRelay !== false); this.nodes.get(id).helloAt = now; this.greet(id, msg.name);
    } // native app listeners say canRelay:false
    else if (msg.type === 'chat') this.onChatMsg(id, msg.text);
    else if (msg.type === 'rename') this.rename(id, msg.name);
    else if (msg.type === 'request') this.onRequestMsg(id, msg.q);
    else if (msg.type === 'playing') { const n = this.nodes.get(id); if (n) n.ok = true; }
    else if (msg.type === 'feedfail') { const n = this.nodes.get(msg.child); if (n && n.parent === id) this.assign(msg.child, n.conn, id); } // only a child's own parent may report it
    else if (msg.type === 'children') { const n = this.nodes.get(id); if (n && Number.isInteger(msg.n) && msg.n >= 0 && msg.n < 100) n.reported = msg.n; }
  }
  isDescendant(nodeId, ofId) { // is nodeId inside ofId's subtree?
    let cur = this.nodes.get(nodeId), guard = 0;
    while (cur && cur.parent !== 'host' && guard++ < 64) { if (cur.parent === ofId) return true; cur = this.nodes.get(cur.parent); }
    return false;
  }
  detach(n) {
    if (!n) return;
    if (n.parent && n.parent !== 'host') { const p = this.nodes.get(n.parent); if (p) p.children = Math.max(0, p.children - 1); }
    if (n.call) { try { n.call.close(); } catch { /* */ } n.call = null; }
    n.parent = null; n.ok = false;
  }
  assign(id, conn, avoid = null, canRelay) {
    let n = this.nodes.get(id);
    if (!n) { n = { id, conn, parent: null, children: 0, depth: 0, ok: false, call: null, canRelay: true }; this.nodes.set(id, n); }
    n.conn = conn;
    if (canRelay !== undefined) n.canRelay = canRelay;
    this.detach(n);
    const direct = [...this.nodes.values()].filter((x) => x.parent === 'host').length;
    let parent = 'host';
    if (direct >= MAX_DIRECT) {
      const relays = [...this.nodes.values()].filter((x) => x.id !== id && x.id !== avoid && x.ok && x.canRelay !== false && x.children < MAX_RELAY && x.parent && !this.isDescendant(x.id, id))
        .sort((a, b) => a.depth - b.depth || a.children - b.children);
      if (relays.length) parent = relays[0].id;
    }
    n.parent = parent;
    if (parent === 'host') {
      n.depth = 1;
      n.call = this.peer.call(id, this.stream, CALL_OPTS);
    } else {
      const r = this.nodes.get(parent);
      r.children++; n.depth = r.depth + 1;
      this.send(r, { type: 'feed', child: id });
    }
    this.send(n, { type: 'assign', parent, code: this.code });
    this.send(n, this.metaOut());
    this.broadcastCount();
  }
  // ---- chat and song requests (rules live in chat.js; everything from a listener is untrusted)
  metaOut() { return { ...this.meta, type: 'meta', listeners: this.count, chat: true, requests: this.allowRequests, hostName: this.hostName }; }
  takenNames(except) { const t = [this.hostName]; for (const x of this.nodes.values()) if (x.id !== except && x.name) t.push(x.name); return t; }
  greet(id, want) {
    const n = this.nodes.get(id);
    if (!n) return;
    const first = !n.name;
    if (first) {
      n.name = uniqueName(want, this.takenNames(id));
      n.chatRl = new RateLimiter(CHAT_GAP_MS, CHAT_BURST); n.reqRl = new RateLimiter(REQ_GAP_MS, 1);
    }
    this.send(n, { type: 'welcome', name: n.name });
    if (first) this.send(n, { type: 'chathist', msgs: this.history }); // not on later hellos: the listener already has it
    if (first) this.say({ sys: true, text: `${n.name} joined` });
  }
  rename(id, want) {
    const n = this.nodes.get(id);
    if (!n || !n.name) return;
    if (!n.chatRl.take()) return;
    const old = n.name, name = uniqueName(want, this.takenNames(id), old);
    if (name === old) { this.send(n, { type: 'welcome', name }); return; }
    n.name = name;
    this.send(n, { type: 'welcome', name });
    this.say({ sys: true, text: `${old} is now ${name}` });
  }
  say({ name = '', text, host = false, sys = false }) {
    const t = cleanText(text);
    if (!t) return null;
    const msg = { id: ++this.seq, name, text: t, ts: Date.now(), host: !!host, sys: !!sys };
    this.history.push(msg); if (this.history.length > HISTORY) this.history.shift();
    for (const n of this.nodes.values()) if (n.name) this.send(n, { type: 'chat', ...msg });
    try { if (this.opts.onChat) this.opts.onChat(msg); } catch (e) { console.warn('onChat', e); }
    return msg;
  }
  hostSay(text) { return this.say({ name: this.hostName, text, host: true }); }
  onChatMsg(id, text) {
    const n = this.nodes.get(id);
    if (!n || !n.name || !n.chatRl.take()) return;
    this.say({ name: n.name, text });
  }
  async onRequestMsg(id, q) {
    const n = this.nodes.get(id);
    if (!n || !n.name) return;
    const ack = (ok, msg) => this.send(n, { type: 'reqack', ok, msg });
    if (!this.allowRequests || !this.opts.onRequest) return ack(false, 'Song requests are off right now');
    if (!n.reqRl.take()) return ack(false, 'Slow down: one request every few seconds');
    const c = checkRequest(q);
    if (!c.ok) return ack(false, c.msg);
    if (this.opts.pendingRequests && this.opts.pendingRequests() >= MAX_PENDING_REQ) return ack(false, 'The request line is full. Try again in a bit');
    if ((this.reqBusy || 0) >= 2) return ack(false, 'The host is busy looking up other songs. Try again in a moment');
    this.reqBusy = (this.reqBusy || 0) + 1;
    ack(true, `Looking for “${c.q}”…`);
    try {
      const r = await this.opts.onRequest(c.q, n.name);
      if (this.closed) return;
      if (!this.nodes.get(id) && !r.ok) return;
      ack(!!r.ok, r.msg || (r.ok ? 'Added to the queue' : 'Could not add that'));
      if (r.ok) this.say({ sys: true, text: `🎵 ${n.name} requested “${r.title || c.q}”` });
    } catch (e) { console.warn('request', e); ack(false, 'Could not find that song'); }
    finally { this.reqBusy--; }
  }
  setHostName(s) { this.hostName = cleanName(s) || 'Host'; this.setMeta(this.meta); }
  setAllowRequests(on) { this.allowRequests = !!on; this.setMeta(this.meta); }
  drop(id) {
    const n = this.nodes.get(id);
    if (!n) return;
    this.detach(n);
    this.nodes.delete(id);
    if (n.name) this.say({ sys: true, text: `${n.name} left` });
    // its children notice their stream closing and say hello again
    this.broadcastCount();
  }
  send(n, msg) { try { if (n && n.conn && n.conn.open) n.conn.send(msg); } catch { /* */ } }
  setMeta(meta) { this.meta = meta || {}; const m = this.metaOut(); for (const n of this.nodes.values()) this.send(n, m); }
  broadcastCount() { for (const n of this.nodes.values()) this.send(n, { type: 'count', listeners: this.count }); this.onChange(); }
  stop() {
    this.closed = true;
    for (const n of this.nodes.values()) this.send(n, { type: 'end' });
    setTimeout(() => { try { this.peer && this.peer.destroy(); } catch { /* */ } }, 300);
    this.nodes.clear();
    this.onChange();
  }
}

// a chat line from the host, cleaned again here: the listener page must never trust what arrives
function sanitizeIn(m) {
  m = m && typeof m === 'object' ? m : {};
  return { id: +m.id || 0, name: cleanName(m.name), text: cleanText(m.text), ts: +m.ts || Date.now(), host: !!m.host, sys: !!m.sys };
}

// ---------------------------------------------------------------- listener
export class PartyListener {
  // chat callbacks: onChat(msg), onHistory(msgs), onWelcome(name), onAck({ok,msg})
  constructor(code, { onStream, onMeta, onStatus, name, onChat, onHistory, onWelcome, onAck } = {}) {
    this.code = normCode(code);
    this.onStream = onStream || (() => {}); this.onMeta = onMeta || (() => {}); this.onStatus = onStatus || (() => {});
    this.name = cleanName(name);
    this.onChat = onChat || (() => {}); this.onHistory = onHistory || (() => {}); this.onWelcome = onWelcome || (() => {}); this.onAck = onAck || (() => {});
    this.children = new Map(); this.stream = null; this.mediaCall = null; this.closed = false; this.retries = 0; this.unopened = 0;
  }
  async start() {
    this.onStatus('connecting', 'Connecting…');
    this.peer = await openPeer(null);
    this.peer.on('call', (call) => this.onCall(call));
    this.peer.on('disconnected', () => { if (!this.closed) try { this.peer.reconnect(); } catch { /* */ } });
    this.peer.on('error', (e) => {
      if (e && e.type === 'peer-unavailable' && String(e.message || '').includes(PREFIX)) this.onStatus('notfound', 'No session with that code (or it has ended).');
      else console.warn('party listener', e && e.type, e);
    });
    this.connectHost();
  }
  connectHost() {
    if (this.closed) return;
    const conn = this.peer.connect(PREFIX + this.code, { reliable: true }); // undefined while the session server is unreachable
    this.hostConn = conn;
    let opened = false, done = false;
    // PeerJS emits no 'close' for a connection that never opened, so that case needs its own timeout
    const neverOpened = () => {
      if (opened || done) return;
      done = true; clearTimeout(this.openTimer);
      try { conn && conn.close(); } catch { /* */ }
      if (!this.closed && !this.ended) this.hostUnreachable(conn ? 1500 : 6000); // give the session server time to come back
    };
    clearTimeout(this.openTimer);
    if (!conn) { neverOpened(); return; }
    this.openTimer = setTimeout(neverOpened, OPEN_TIMEOUT);
    conn.on('error', neverOpened);
    conn.on('open', () => { opened = true; clearTimeout(this.openTimer); this.retries = 0; this.unopened = 0; this.hello(); });
    conn.on('data', (m) => this.onMsg(m));
    conn.on('close', () => {
      if (done || this.closed || this.ended) return;
      done = true;
      this.onStatus('reconnecting', 'Lost the host — reconnecting…');
      if (this.retries++ < 6) setTimeout(() => this.connectHost(), 2500);
      else this.onStatus('ended', 'The session has ended.');
    });
  }
  hostUnreachable(retryIn) {
    if (++this.unopened < OPEN_TRIES) {
      this.onStatus('connecting', `Still trying to reach the host (attempt ${this.unopened + 1} of ${OPEN_TRIES})…`);
      setTimeout(() => this.connectHost(), retryIn);
    } else this.onStatus('unreachable', 'Could not reach the host. A VPN or a strict network on either side can block the connection. Turn off any VPN on both devices, or try another network, then join again.');
  }
  hello() {
    if (this.closed || this.ended) return; // a late timer must not revive a listener that already left
    try { this.hostConn.send({ type: 'hello', name: this.name }); } catch { /* */ }
    clearTimeout(this.watchdog);
    this.watchdog = setTimeout(() => { if (!this.gotStream) this.hello(); }, 12000);
  }
  onMsg(m) {
    if (!m || typeof m !== 'object') return;
    if (m.type === 'assign') this.onStatus('joining', m.parent === 'host' ? 'Joining…' : 'Joining via another listener…');
    else if (m.type === 'feed') this.feed(m.child);
    else if (m.type === 'meta') this.onMeta(m);
    else if (m.type === 'count') this.onMeta({ listeners: m.listeners, countOnly: true });
    else if (m.type === 'chat') this.onChat(sanitizeIn(m));
    else if (m.type === 'chathist') this.onHistory(Array.isArray(m.msgs) ? m.msgs.slice(-HISTORY).map(sanitizeIn) : []);
    else if (m.type === 'welcome') { this.name = cleanName(m.name) || this.name; this.onWelcome(this.name); }
    else if (m.type === 'reqack') this.onAck({ ok: !!m.ok, msg: cleanText(m.msg) });
    else if (m.type === 'end') { this.ended = true; this.onStatus('ended', 'The host ended the session.'); this.close(); }
  }
  onCall(call) {
    call.answer(undefined, CALL_OPTS);
    this.gotStream = false;
    if (this.mediaCall && this.mediaCall !== call) { const old = this.mediaCall; setTimeout(() => { try { old.close(); } catch { /* */ } }, 1500); }
    this.mediaCall = call;
    call.on('stream', (s) => {
      if (this.mediaCall !== call) return;
      this.stream = s; this.gotStream = true;
      clearTimeout(this.watchdog);
      this.onStream(s);
      this.onStatus('live', 'Live');
      try { this.hostConn.send({ type: 'playing' }); } catch { /* */ }
      // keep relayed children on the newest stream
      for (const [child, c] of this.children) { try { c.close(); } catch { /* */ } this.children.delete(child); this.feed(child); }
    });
    const lost = () => {
      if (this.mediaCall !== call || this.closed || this.ended) return;
      this.mediaCall = null; this.gotStream = false;
      this.onStatus('reconnecting', 'Stream dropped — reconnecting…');
      setTimeout(() => this.hello(), 800);
    };
    call.on('close', lost); call.on('error', lost);
    const pc = call.peerConnection;
    if (pc) pc.addEventListener('iceconnectionstatechange', () => { if (pc.iceConnectionState === 'failed') lost(); });
  }
  sendChat(text) { const t = cleanText(text); if (t) try { this.hostConn.send({ type: 'chat', text: t }); } catch { /* */ } return !!t; }
  sendRequest(q) { try { this.hostConn.send({ type: 'request', q: String(q ?? '').slice(0, 400) }); } catch { /* */ } }
  rename(name) { this.name = cleanName(name) || this.name; try { this.hostConn.send({ type: 'rename', name: this.name }); } catch { /* */ } }
  feed(child) {
    if (!this.stream) { try { this.hostConn.send({ type: 'feedfail', child }); } catch { /* */ } return; }
    const c = this.peer.call(child, this.stream, CALL_OPTS);
    this.children.set(child, c);
    const gone = () => { if (this.children.get(child) === c) { this.children.delete(child); try { this.hostConn.send({ type: 'children', n: this.children.size }); } catch { /* */ } } };
    c.on('close', gone); c.on('error', gone);
  }
  close() {
    this.closed = true;
    clearTimeout(this.watchdog); clearTimeout(this.openTimer);
    for (const c of this.children.values()) try { c.close(); } catch { /* */ }
    try { this.peer && this.peer.destroy(); } catch { /* */ }
  }
}
