// DropLine "Listen Together": the host streams its live mix over WebRTC.
// Listeners join with a 6-character code. To serve any number of people, the
// host feeds a few listeners directly and those listeners relay the stream on
// (a tree), so the host's upload stays small. Everyone hears the same mix.
// Signalling uses the free public PeerJS server; audio flows peer-to-peer.

export const PREFIX = 'dropline-live-';
export const PUBLIC_LISTEN_URL = 'https://afzalwasfi.github.io/dropline/listen.html';
const ALPH = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';
const MAX_DIRECT = 4;   // listeners fed directly by the host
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
  constructor(stream, onChange) {
    this.stream = stream; this.onChange = onChange || (() => {});
    this.nodes = new Map(); // id -> {id, conn, parent: 'host'|id, children, depth, ok, call, canRelay}
    this.meta = {}; this.code = null; this.peer = null;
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
    conn.on('close', () => this.drop(conn.peer));
    conn.on('error', () => this.drop(conn.peer));
  }
  onMsg(conn, msg) {
    if (!msg || typeof msg !== 'object') return;
    const id = conn.peer;
    if (msg.type === 'hello') this.assign(id, conn, null, msg.canRelay !== false); // native app listeners say canRelay:false
    else if (msg.type === 'playing') { const n = this.nodes.get(id); if (n) n.ok = true; }
    else if (msg.type === 'feedfail') { const n = this.nodes.get(msg.child); if (n) this.assign(msg.child, n.conn, id); }
    else if (msg.type === 'children') { const n = this.nodes.get(id); if (n) n.reported = msg.n; }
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
    this.send(n, { type: 'meta', ...this.meta, listeners: this.count });
    this.broadcastCount();
  }
  drop(id) {
    const n = this.nodes.get(id);
    if (!n) return;
    this.detach(n);
    this.nodes.delete(id);
    // its children notice their stream closing and say hello again
    this.broadcastCount();
  }
  send(n, msg) { try { if (n && n.conn && n.conn.open) n.conn.send(msg); } catch { /* */ } }
  setMeta(meta) { this.meta = meta || {}; for (const n of this.nodes.values()) this.send(n, { type: 'meta', ...this.meta, listeners: this.count }); }
  broadcastCount() { for (const n of this.nodes.values()) this.send(n, { type: 'count', listeners: this.count }); this.onChange(); }
  stop() {
    this.closed = true;
    for (const n of this.nodes.values()) this.send(n, { type: 'end' });
    setTimeout(() => { try { this.peer && this.peer.destroy(); } catch { /* */ } }, 300);
    this.nodes.clear();
    this.onChange();
  }
}

// ---------------------------------------------------------------- listener
export class PartyListener {
  constructor(code, { onStream, onMeta, onStatus } = {}) {
    this.code = normCode(code);
    this.onStream = onStream || (() => {}); this.onMeta = onMeta || (() => {}); this.onStatus = onStatus || (() => {});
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
    try { this.hostConn.send({ type: 'hello' }); } catch { /* */ }
    clearTimeout(this.watchdog);
    this.watchdog = setTimeout(() => { if (!this.gotStream) this.hello(); }, 12000);
  }
  onMsg(m) {
    if (!m || typeof m !== 'object') return;
    if (m.type === 'assign') this.onStatus('joining', m.parent === 'host' ? 'Joining…' : 'Joining via another listener…');
    else if (m.type === 'feed') this.feed(m.child);
    else if (m.type === 'meta') this.onMeta(m);
    else if (m.type === 'count') this.onMeta({ listeners: m.listeners, countOnly: true });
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
