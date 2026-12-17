// Listen Together chat + song-request rules (see docs/listen-together-chat.md).
// Pure functions: everything a listener sends is untrusted, so the host runs it through these first.

export const NAME_MAX = 20;
export const TEXT_MAX = 300;
export const REQ_MIN = 2, REQ_MAX = 120;
export const REQ_GAP_MS = 8000;      // one request per listener per 8 s
export const MAX_PENDING_REQ = 15;   // requests waiting to be played, in total
export const CHAT_GAP_MS = 700, CHAT_BURST = 3;
export const HISTORY = 50;

// eslint-disable-next-line no-control-regex
const CTRL = /[\u0000-\u001f\u007f-\u009f\u00ad\u200b-\u200f\u202a-\u202e\u2060-\u2064\u2066-\u2069\ufeff]/g;

// only strings, and only the first few hundred characters, ever reach the regexes (a stranger can send anything)
const cut = (t, n) => { const x = t.slice(0, n); return /[\ud800-\udbff]$/.test(x) ? x.slice(0, -1) : x; };
const str = (s, n = 400) => (typeof s === 'string' ? s.slice(0, n) : '');
// what a name LOOKS like: same skeleton = same person for the rules (blocks "Host", "Hоst" with a Cyrillic о, "Ho\u00adst")
const LOOK = { а:'a', в:'b', е:'e', к:'k', м:'m', н:'h', о:'o', р:'p', с:'c', т:'t', у:'y', х:'x', і:'i', ј:'j', ѕ:'s', ο:'o', η:'h', һ:'h', ѕ:'s', ø:'o', ʜ:'h', ꜱ:'s', α:'a', ε:'e', ι:'i', κ:'k', ν:'v', ρ:'p', τ:'t', υ:'u', χ:'x', 0:'o', 1:'l' };
export function nameKey(s) {
  return str(s, 80).normalize('NFKD').replace(/[\p{Cf}\p{M}\s\u3164\uFFA0\u2800\u180e_.\-]/gu, '').toLowerCase().replace(/./gu, (c) => LOOK[c] || c);
}
export function cleanName(s) {
  const t = str(s).replace(CTRL, ' ').replace(/[<>]/g, '').replace(/\s+/g, ' ').trim();
  // a name made only of invisible characters (Hangul fillers, braille blank...) shows as nothing in the chat
  if (!t.replace(/[\p{Cf}\p{M}\s\u3164\uFFA0\u2800\u180e]/gu, '')) return '';
  return cut(t, NAME_MAX).trim();
}
export function guestName() { return 'Guest-' + String(Math.floor(1000 + Math.random() * 9000)); }
// a name nobody else in the party (or the host) is using
export function uniqueName(want, taken, fallback = guestName()) {
  const lower = new Set([...taken].map((n) => nameKey(n)));
  let base = cleanName(want) || fallback;
  let name = base, i = 2;
  while (lower.has(nameKey(name))) { const suf = ` ${i++}`; name = cut(base, NAME_MAX - suf.length).trim() + suf; }
  return name;
}
export function cleanText(s) { return cut(str(s, 1200).replace(CTRL, ' ').replace(/\s+/g, ' ').trim(), TEXT_MAX).trimEnd(); }

// token bucket: `burst` messages at once, then one per `gap` ms
export class RateLimiter {
  constructor(gap, burst = 1) { this.gap = gap; this.burst = burst; this.tokens = burst; this.t = 0; }
  take(now = Date.now()) {
    if (!this.t) this.t = now;
    this.tokens = Math.min(this.burst, this.tokens + (now - this.t) / this.gap); this.t = now;
    if (this.tokens < 1) return false;
    this.tokens -= 1; return true;
  }
}

// a request must be a song NAME. Links and playlists are refused: the host's downloader must never be pointed at an address a stranger chose.
const LINKISH = /(https?:\/\/|www\.|\byoutu(\.be|be\.com)\b|\.(com|net|org|io|be|tv|me|ly|to)\/|[a-z]+:\/\/|\blist=)/i;
export function checkRequest(q) {
  const t = cleanText(str(q));
  if (t.length < REQ_MIN) return { ok: false, msg: 'Type a song name' };
  if (t.length > REQ_MAX) return { ok: false, msg: `Keep it under ${REQ_MAX} characters` };
  if (LINKISH.test(t)) return { ok: false, msg: 'Type the song name, not a link' };
  return { ok: true, q: t };
}
