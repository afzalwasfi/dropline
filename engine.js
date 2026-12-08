// DropLine mixing engine (Web Audio). Two decks with 3-band isolator EQ,
// HP/LP filters, echo + reverb sends, sample-accurate tempo timelines and
// per-beat phase-locked sync. Every transition is scheduled ahead on the
// audio clock, so it plays perfectly even when the tab is in the background.
import { STYLES, barTime, beatTime, barToBeat, barAtPos, tempoMatch, keyScore, entryBarFor, chooseExitBar } from './planner.js';

const dbToLin = (d) => Math.pow(10, d / 20);
const BUTTER = -3.0103; // Q in dB for Butterworth (lowpass/highpass biquads take dB)

function curve(param, t0, t1, v0, v1, shape = 'lin', n = 14) {
  param.setValueAtTime(v0, t0);
  if (t1 <= t0 + 0.001) { param.setValueAtTime(v1, t0 + 0.001); return; }
  for (let i = 1; i <= n; i++) {
    const x = i / n;
    const y = shape === 'in' ? Math.sin(x * Math.PI / 2) : shape === 'out' ? 1 - Math.cos(x * Math.PI / 2) : shape === 'smooth' ? 0.5 - 0.5 * Math.cos(Math.PI * x) : x;
    param.linearRampToValueAtTime(v0 + (v1 - v0) * y, t0 + x * (t1 - t0));
  }
}
function expRamp(param, t0, t1, f0, f1) { param.setValueAtTime(f0, t0); param.exponentialRampToValueAtTime(f1, Math.max(t0 + 0.01, t1)); }

function makeIR(ctx, sec) {
  const sr = ctx.sampleRate, n = Math.floor(sec * sr), b = ctx.createBuffer(2, n, sr);
  for (let ch = 0; ch < 2; ch++) {
    const d = b.getChannelData(ch);
    let lp = 0;
    for (let i = 0; i < n; i++) {
      const t = i / sr;
      const env = Math.pow(1 - i / n, 2) * Math.exp(-t * 1.1);
      const a = Math.min(0.92, 0.15 + t * 0.3);
      lp = lp * a + (Math.random() * 2 - 1) * (1 - a);
      d[i] = lp * env * 2.2 * (i < sr * 0.012 ? i / (sr * 0.012) : 1);
    }
  }
  return b;
}

class Deck {
  constructor(eng, name) {
    this.eng = eng; this.name = name;
    const ctx = eng.ctx;
    this.nyq = ctx.sampleRate / 2 - 200;
    const bq = (type, f, q = BUTTER) => { const b = ctx.createBiquadFilter(); b.type = type; b.frequency.value = f; b.Q.value = q; return b; };
    const chain = (...n) => { for (let i = 0; i < n.length - 1; i++) n[i].connect(n[i + 1]); return n[n.length - 1]; };
    this.trim = ctx.createGain();
    this.low = ctx.createGain(); this.mid = ctx.createGain(); this.high = ctx.createGain();
    // Linkwitz-Riley style isolator (true kills, like a DJ mixer)
    chain(this.trim, bq('lowpass', 220), bq('lowpass', 220), this.low);
    chain(this.trim, bq('highpass', 220), bq('highpass', 220), bq('lowpass', 2600), bq('lowpass', 2600), this.mid);
    chain(this.trim, bq('highpass', 2600), bq('highpass', 2600), this.high);
    this.sum = ctx.createGain();
    this.low.connect(this.sum); this.mid.connect(this.sum); this.high.connect(this.sum);
    this.hpf = bq('highpass', 10, 1.5); this.lpf = bq('lowpass', this.nyq, 1.5);
    this.fader = ctx.createGain();
    chain(this.sum, this.hpf, this.lpf, this.fader, eng.bus);
    // echo (pre-fader send so the tail survives the fader cut)
    this.echoSend = ctx.createGain(); this.delay = ctx.createDelay(4);
    this.echoHp = bq('highpass', 380); this.echoLp = bq('lowpass', 6000);
    this.echoFb = ctx.createGain(); this.echoOut = ctx.createGain(); this.echoOut.gain.value = 0.85;
    chain(this.lpf, this.echoSend, this.delay, this.echoHp, this.echoLp, this.echoFb, this.delay);
    this.echoLp.connect(this.echoOut); this.echoOut.connect(eng.bus);
    this.revSend = ctx.createGain(); this.lpf.connect(this.revSend); this.revSend.connect(eng.revIn);
    this.meter = ctx.createAnalyser(); this.meter.fftSize = 512; this.fader.connect(this.meter);
    this.params = [this.trim.gain, this.low.gain, this.mid.gain, this.high.gain, this.hpf.frequency, this.lpf.frequency, this.fader.gain, this.echoSend.gain, this.echoFb.gain, this.delay.delayTime, this.revSend.gain];
    this.reset();
  }
  reset() {
    if (this.src) { try { this.src.stop(); } catch { /* not started */ } try { this.src.disconnect(); } catch { /* */ } }
    this.src = null; this.buffer = null; this.item = null; this.a = null;
    this.segs = [{ t0: 0, p0: 0, r0: 1, k: 0 }]; this.lastRateT = 0; this.started = false;
    for (const p of this.params) p.cancelScheduledValues(0);
    this.trim.gain.value = 1; this.low.gain.value = 1; this.mid.gain.value = 1; this.high.gain.value = 1;
    this.hpf.frequency.value = 10; this.lpf.frequency.value = this.nyq; this.fader.gain.value = 0;
    this.echoSend.gain.value = 0; this.echoFb.gain.value = 0.45; this.delay.delayTime.value = 0.35; this.revSend.gain.value = 0;
  }
  load(item, a, buffer) { this.item = item; this.a = a; this.buffer = buffer; }
  play(when, offset, rate) {
    const src = this.eng.ctx.createBufferSource();
    src.buffer = this.buffer;
    src.playbackRate.value = rate;
    src.playbackRate.setValueAtTime(rate, when);
    src.connect(this.trim);
    src.start(when, Math.max(0, offset));
    this.src = src; this.started = true;
    this.segs = [{ t0: when, p0: Math.max(0, offset), r0: rate, k: 0 }];
    this.lastRateT = when;
  }
  // ---- tempo timeline: piecewise linear playbackRate -> exact buffer position at any context time
  seg(t) { let s = this.segs[0]; for (const x of this.segs) { if (x.t0 <= t) s = x; else break; } return s; }
  posAt(t) { const s = this.seg(t); if (t < s.t0) return s.p0; const dt = t - s.t0; return s.p0 + s.r0 * dt + 0.5 * s.k * dt * dt; }
  rateAt(t) { const s = this.seg(t); return t < s.t0 ? s.r0 : s.r0 + s.k * (t - s.t0); }
  timeAtPos(p) {
    const S = this.segs;
    if (p <= S[0].p0) return S[0].t0 - (S[0].p0 - p) / S[0].r0;
    for (let i = 0; i < S.length; i++) {
      const s = S[i], next = S[i + 1];
      const pEnd = next ? next.p0 : Infinity;
      if (p <= pEnd) {
        const dp = p - s.p0;
        if (Math.abs(s.k) < 1e-12) return s.t0 + dp / s.r0;
        return s.t0 + (-s.r0 + Math.sqrt(Math.max(0, s.r0 * s.r0 + 2 * s.k * dp))) / s.k;
      }
    }
    return Infinity;
  }
  truncate(t) {
    const p = this.posAt(t), r = this.rateAt(t);
    this.segs = this.segs.filter((s) => s.t0 < t);
    // close the last segment at t with a constant continuation
    this.segs.push({ t0: t, p0: p, r0: r, k: 0 });
  }
  setRate(t, r) {
    this.truncate(t);
    this.segs[this.segs.length - 1].r0 = r;
    this.src.playbackRate.setValueAtTime(r, t);
    this.lastRateT = Math.max(this.lastRateT, t);
  }
  rampRate(t0, t1, r1) {
    this.truncate(t0);
    const s = this.segs[this.segs.length - 1];
    s.k = (r1 - s.r0) / (t1 - t0);
    const dt = t1 - t0;
    this.segs.push({ t0: t1, p0: s.p0 + s.r0 * dt + 0.5 * s.k * dt * dt, r0: r1, k: 0 });
    this.src.playbackRate.setValueAtTime(s.r0, t0);
    this.src.playbackRate.linearRampToValueAtTime(r1, t1);
    this.lastRateT = Math.max(this.lastRateT, t1);
  }
  cancelFrom(t, rate = true) {
    for (const p of this.params) p.cancelScheduledValues(t);
    if (!rate || !this.src) return;
    this.src.playbackRate.cancelScheduledValues(t);
    this.lastRateT = Math.min(this.lastRateT, t);
    this.truncate(t);
    this.src.playbackRate.setValueAtTime(this.rateAt(t), t);
  }
  endTime() { return this.buffer ? this.timeAtPos(this.buffer.duration) : 0; }
  // undo a half-scheduled transition on a playing deck (keeps tempo timeline)
  restore(t) {
    for (const p of this.params) p.cancelScheduledValues(t);
    const set = (p, v) => p.setValueAtTime(v, t);
    set(this.low.gain, 1); set(this.mid.gain, 1); set(this.high.gain, 1); set(this.hpf.frequency, 10); set(this.lpf.frequency, this.nyq);
    set(this.fader.gain, 1); set(this.echoSend.gain, 0); set(this.revSend.gain, 0);
  }
}

export class Engine {
  constructor(hooks, ctxOverride) {
    this.hooks = hooks; // { pickNext(curItem) -> {item,a}|null, loadBuffer(item) -> AudioBuffer, onEvent(type, data) }
    const ctx = this.ctx = ctxOverride || new AudioContext({ latencyHint: 'playback' });
    this.bus = ctx.createGain(); this.bus.gain.value = 0.85;
    this.limiter = ctx.createDynamicsCompressor();
    this.limiter.threshold.value = -2.5; this.limiter.knee.value = 1.5; this.limiter.ratio.value = 20;
    this.limiter.attack.value = 0.002; this.limiter.release.value = 0.12;
    this.master = ctx.createGain();
    this.analyser = ctx.createAnalyser(); this.analyser.fftSize = 2048; this.analyser.smoothingTimeConstant = 0.78;
    this.revIn = ctx.createGain();
    const conv = ctx.createConvolver(); conv.buffer = makeIR(ctx, 3.4);
    const revOut = ctx.createGain(); revOut.gain.value = 0.5;
    this.revIn.connect(conv); conv.connect(revOut); revOut.connect(this.bus);
    this.bus.connect(this.limiter); this.limiter.connect(this.master); this.master.connect(this.analyser); this.analyser.connect(ctx.destination);
    this.decks = [new Deck(this, 'A'), new Deck(this, 'B')];
    this.settings = { style: 'hooks', harmonic: true, smart: true, fx: true };
    this.cur = null; this.plan = null;
    this.running = false; this.busy = false; this.urgent = false;
    this.failCount = 0;
    if (!ctxOverride) {
      this.timer = setInterval(() => this.tick(), 200);
      ctx.onstatechange = () => { if (this.running && ctx.state !== 'running' && ctx.state !== 'closed') ctx.resume().catch(() => {}); };
    }
    this.retryAt = 0; // back-off after load failures (audio-clock seconds)
  }
  emit(type, data) { try { this.hooks.onEvent(type, data); } catch (e) { console.error(e); } }

  async start() {
    await this.ctx.resume();
    this.running = true;
    this.tick();
  }
  async pause() { this.running = false; await this.ctx.suspend(); this.emit('state'); }
  async resume() { await this.ctx.resume(); this.running = true; this.emit('state'); }
  // live mix for Listen Together (taken after the limiter, before the local volume)
  getBroadcastStream() {
    if (!this.castDest) { this.castDest = this.ctx.createMediaStreamDestination(); this.limiter.connect(this.castDest); }
    return this.castDest.stream;
  }
  setVolume(v) { this.master.gain.setTargetAtTime(v, this.ctx.currentTime, 0.05); }

  tick() {
    if (!this.running || this.ctx.state !== 'running') return;
    const now = this.ctx.currentTime;
    const p = this.plan;
    if (p) {
      if (!p.swapped && now >= p.tSw) {
        p.swapped = true;
        const old = this.cur;
        this.cur = p.incoming;
        this.emit('trackstart', { item: this.cur.item, prev: old && old.item, plan: p });
      }
      if (now >= p.tFree) { p.outDeck.reset(); this.plan = null; this.emit('state'); }
    }
    if (this.busy) return;
    if (now < this.retryAt && !(this.cur && !this.plan && now >= this.cur.deck.endTime() - 0.05)) return;
    if (!this.cur) { if (!this.plan) this.startFresh(); return; }
    // a clearly better-matching track became ready before the mix starts -> re-plan
    if (this.plan && !this.plan.swapped && now - (this.lastBetterCheck || 0) > 3) {
      this.lastBetterCheck = now;
      if (now < this.plan.firstEventTime - 8 && this.hooks.shouldReplan && this.hooks.shouldReplan(this.plan)) {
        if (this.cancelPlan()) this.emit('better', null);
      }
    }
    if (!this.plan && now >= this.cur.deck.endTime() - 0.05) {
      const old = this.cur; old.deck.reset(); this.cur = null; this.urgent = false;
      this.emit('trackend', { item: old.item });
      return;
    }
    if (!this.plan) this.planNext();
  }

  async startFresh() {
    const next = this.hooks.pickNext(null);
    if (!next) return;
    this.busy = true;
    try {
      const buf = await this.hooks.loadBuffer(next.item);
      if (this.cur || !this.running) return;
      const deck = this.decks.find((d) => !d.item) || this.decks[0];
      deck.reset();
      deck.load(next.item, next.a, buf);
      const a = next.a, st = STYLES[this.settings.style];
      let startBar = st.firstEntry === 'hook' ? a.hookBar : a.firstMusicBar;
      if (startBar > a.lastMusicBar - 12) startBar = a.firstMusicBar;
      const fromTop = startBar <= a.firstMusicBar;
      const pos = fromTop ? 0 : Math.max(0, barTime(a, startBar) - 0.03);
      const when = this.ctx.currentTime + 0.12;
      deck.trim.gain.setValueAtTime(dbToLin(a.gainDb), when - 0.01);
      deck.play(when, pos, 1);
      curve(deck.fader.gain, when, when + (fromTop ? 0.02 : 0.35), 0, 1, 'in');
      this.cur = { deck, item: next.item, a, startBar };
      this.failCount = 0; this.urgent = false;
      this.emit('trackstart', { item: next.item, prev: null, plan: null });
    } catch (e) {
      this.noteFailure();
      this.emit('loaderror', { item: next.item, error: e });
    } finally { this.busy = false; }
  }
  noteFailure() { this.failCount++; this.retryAt = this.ctx.currentTime + Math.min(30, 2 ** this.failCount); }

  async planNext() {
    const cur = this.cur;
    const next = this.hooks.pickNext(cur.item);
    if (!next) return;
    this.busy = true;
    this.emit('loading', { item: next.item });
    const deck = this.decks.find((d) => d !== cur.deck);
    try {
      // never let a slow download hide the end of the current track
      const left = cur.deck.endTime() - this.ctx.currentTime;
      const limit = Math.max(4, left - 4) * 1000;
      let timer;
      const buf = await Promise.race([
        this.hooks.loadBuffer(next.item),
        new Promise((_, rej) => { timer = setTimeout(() => rej(Object.assign(new Error('load timeout'), { soft: true })), limit); }),
      ]).finally(() => clearTimeout(timer));
      if (this.cur !== cur || this.plan) return;
      deck.reset();
      deck.load(next.item, next.a, buf);
      let plan = null;
      try { plan = this.buildPlan(cur, deck, next); }
      catch (e) { deck.reset(); cur.deck.restore(this.ctx.currentTime + 0.02); throw e; }
      if (!plan) { deck.reset(); this.emit('state'); return; }
      this.plan = plan;
      this.urgent = false; this.failCount = 0;
      this.emit('plan', plan);
    } catch (e) {
      console.error(e);
      this.noteFailure();
      if (!e.soft) this.emit('loaderror', { item: next.item, error: e });
      else this.emit('loadslow', { item: next.item });
    } finally { this.busy = false; }
  }

  // cancel a scheduled-but-not-started transition (Mix now / settings change / queue change)
  cancelPlan() {
    const p = this.plan;
    if (!p) return true;
    const now = this.ctx.currentTime;
    if (now >= p.firstEventTime - 0.08) return false;
    p.inDeck.reset();
    p.outDeck.cancelFrom(p.firstEventTime, p.preGlideT != null);
    this.plan = null;
    this.emit('plancancel', p);
    return true;
  }
  mixNow() {
    if (!this.cur) return false;
    if (this.plan && !this.cancelPlan()) return false;
    this.urgent = true;
    return true;
  }
  replan() { if (this.plan) this.cancelPlan(); }

  buildPlan(cur, inDeck, next) {
    const A = cur.a, B = next.a, outDeck = cur.deck, ctx = this.ctx;
    const now = ctx.currentTime;
    const style = this.settings.style, st = STYLES[style];
    const urgent = this.urgent;
    const tm = tempoMatch(A.bpm, B.bpm);
    const confOk = A.conf.beat >= 0.42 && B.conf.beat >= 0.42;
    const posSoon = outDeck.posAt(now + 0.8);
    const curBar = barAtPos(A, posSoon);
    const semis = 12 * Math.log2(Math.exp(-tm.d));
    const kS = keyScore(A.key, B.key, semis);
    const minPlayBar = urgent ? curBar : Math.max(curBar, cur.startBar + (style === 'hooks' ? 12 : 16));
    let plan = null;
    if (tm.ok && confOk) plan = this.planBlend({ A, B, cur, inDeck, outDeck, next, tm, kS, semis, curBar, minPlayBar, urgent, st, style, now });
    if (!plan) plan = this.planCut({ A, B, cur, inDeck, outDeck, next, tm, kS, semis, curBar, minPlayBar, urgent, st, style, now });
    if (!plan) plan = this.planTail({ A, B, cur, inDeck, outDeck, next, tm, kS, now, style });
    return plan;
  }

  planBlend(o) {
    const { A, B, cur, inDeck, outDeck, next, tm, kS, semis, curBar, minPlayBar, urgent, st, style, now } = o;
    let L = urgent ? 4 : st.blend, F = urgent ? 2 : st.fade;
    let drumsOnly = false;
    if (this.settings.harmonic && kS < 0.42) { L = Math.min(L, 4); drumsOnly = true; }
    const k = tm.k; // incoming beats per outgoing beat
    const E = entryBarFor(B, style, 'blend');
    // limit L so incoming start position stays inside the file
    while (L >= 4 && beatTime(B, barToBeat(B, E) - 4 * L * k) < 0) L -= 4;
    if (L < 4) { this.why = `no room before entry bar ${E}`; return null; }
    let S = chooseExitBar(A, style, cur.startBar, Math.max(curBar + 1 + L, minPlayBar + L), F, urgent);
    if (S == null && minPlayBar > curBar) S = chooseExitBar(A, style, cur.startBar, curBar + 1 + L, F, true);
    if (S == null) { this.why = `no exit bar (min ${Math.max(curBar + 1 + L, minPlayBar + L)}, last ${A.lastMusicBar})`; return null; }
    // ---- tempo: meet in the middle (outgoing glides half-way while it is still alone)
    const Bq = B.bpm * tm.q;
    const mid = Math.sqrt(A.bpm * Bq);
    const rOutTarget = mid / A.bpm;
    let tG0 = null;
    const gBar = S - L - 8;
    if (!urgent && gBar > curBar + 1) {
      tG0 = outDeck.timeAtPos(barTime(A, gBar));
      const r0 = outDeck.rateAt(tG0);
      if (tG0 > now + 0.4 && tG0 >= outDeck.lastRateT + 0.01 && Math.abs(rOutTarget - r0) > 0.0015) {
        const D = barTime(A, S - L) - barTime(A, gBar);
        outDeck.rampRate(tG0, tG0 + (2 * D) / (r0 + rOutTarget), rOutTarget);
      } else tG0 = null;
    }
    // ---- per-beat phase lock: incoming beat i lands exactly on outgoing beat j
    const jOut0 = barToBeat(A, S - L), jSw = barToBeat(A, S), jEnd = barToBeat(A, S + F);
    const jIn0 = barToBeat(B, E) - 4 * L * k;
    const tA = (j) => outDeck.timeAtPos(beatTime(A, j));
    const pB = (j) => beatTime(B, jIn0 + (j - jOut0) * k);
    const times = [], rates = [];
    for (let j = jOut0; j <= jEnd; j++) times.push(tA(j));
    for (let i = 0; i < times.length - 1; i++) rates.push((pB(jOut0 + i + 1) - pB(jOut0 + i)) / (times[i + 1] - times[i]));
    const t0 = times[0];
    const pre = Math.min(0.05, pB(jOut0) / rates[0]);
    const startPos = Math.max(0, pB(jOut0) - pre * rates[0]);
    const bad = rates.some((r) => !(r > 0.86 && r < 1.14));
    if (bad || t0 - pre < now + 0.15 || startPos < 0) {
      this.why = `bad=${bad} t0-now=${(t0 - pre - now).toFixed(2)} startPos=${startPos.toFixed(2)} rates=${Math.min(...rates).toFixed(3)}..${Math.max(...rates).toFixed(3)}`;
      if (tG0 != null) outDeck.cancelFrom(tG0);
      return null;
    }
    inDeck.play(t0 - pre, startPos, rates[0]);
    for (let i = 1; i < rates.length; i++) inDeck.setRate(times[i], rates[i]);
    const tSw = tA(jSw), tEnd = times[times.length - 1];
    const rLast = rates[rates.length - 1];
    const glideSec = (16 * 240) / B.bpm;
    if (Math.abs(rLast - 1) > 0.002) inDeck.rampRate(tEnd + 0.01, tEnd + 0.01 + glideSec, 1);

    // ---- mixer automation
    const tS0 = t0;
    const barSec = (tSw - tS0) / L;
    const tIn = tS0 - pre;
    const I = inDeck, O = outDeck;
    I.trim.gain.setValueAtTime(dbToLin(B.gainDb), tIn - 0.01);
    curve(I.fader.gain, tIn, tS0 + Math.max(1, L / 2) * barSec, 0, 1, 'in');
    I.low.gain.setValueAtTime(0, tIn); I.low.gain.setValueAtTime(0, tSw - 0.03); I.low.gain.linearRampToValueAtTime(1, tSw + 0.03);
    const midV = drumsOnly ? 0.1 : 0.55, hiV = drumsOnly ? 0.95 : 0.85;
    I.mid.gain.setValueAtTime(midV, tIn); I.mid.gain.setValueAtTime(midV, tSw); I.mid.gain.linearRampToValueAtTime(1, tSw + barSec / 4);
    I.high.gain.setValueAtTime(hiV, tIn); I.high.gain.setValueAtTime(hiV, tSw); I.high.gain.linearRampToValueAtTime(1, tSw + barSec / 2);
    if (drumsOnly) { I.hpf.frequency.setValueAtTime(500, tIn); I.hpf.frequency.setValueAtTime(500, tSw - 0.02); I.hpf.frequency.exponentialRampToValueAtTime(10, tSw + 0.08); }
    else if (L >= 16) { expRamp(I.hpf.frequency, tIn, tS0 + L * 0.5 * barSec, 320, 10); }
    // outgoing: bass swap on the downbeat, then filter + fade
    O.low.gain.setValueAtTime(1, tSw - 0.03); O.low.gain.linearRampToValueAtTime(0, tSw + 0.03);
    O.mid.gain.setValueAtTime(1, tSw); O.mid.gain.linearRampToValueAtTime(0.6, tSw + barSec);
    expRamp(O.hpf.frequency, tSw, tEnd, 10, F <= 2 ? 900 : 380);
    const fStart = F >= 4 ? tSw + barSec : tSw;
    curve(O.fader.gain, fStart, tEnd, 1, 0, 'out');
    let tFree = tEnd + 0.3;
    if (this.settings.fx && F <= 4) {
      const beat = barSec / 4;
      O.delay.delayTime.setValueAtTime(beat * 0.75, tSw - 0.05);
      O.echoFb.gain.setValueAtTime(0.5, tSw - 0.05);
      curve(O.echoSend.gain, tEnd - Math.min(barSec, tEnd - tSw), tEnd - 0.02, 0, 0.6, 'lin', 4);
      O.echoSend.gain.linearRampToValueAtTime(0, tEnd + 0.03);
      tFree = tEnd + 4.5;
    }
    const firstEventTime = Math.min(tG0 ?? Infinity, tIn - 0.02);
    return {
      kind: 'blend', variant: drumsOnly ? 'drums' : L >= 16 ? 'long' : 'blend',
      label: drumsOnly ? 'Drum-only blend (key clash avoided)' : `Beatmatched ${L}-bar blend + bass swap`,
      L, F, S, E, tm, keyScore: kS, semis, rOut: outDeck.rateAt(tS0), rIn: rates[0],
      tS0, tSw, tEnd, tFree, firstEventTime, preGlideT: tG0,
      outDeck, inDeck, outgoing: cur, incoming: { deck: inDeck, item: next.item, a: B, startBar: E },
    };
  }

  planCut(o) {
    const { A, B, cur, inDeck, outDeck, next, tm, kS, curBar, minPlayBar, urgent, st, style, now } = o;
    const build = urgent ? 1 : 2;
    let S = chooseExitBar(A, style, cur.startBar, Math.max(curBar + 1 + build, minPlayBar), 1, urgent);
    if (S == null && minPlayBar > curBar) S = chooseExitBar(A, style, cur.startBar, curBar + 1 + build, 1, true);
    if (S == null) return null;
    const E = entryBarFor(B, style, 'cut');
    const tSw = outDeck.timeAtPos(barTime(A, S));
    const tB0 = outDeck.timeAtPos(barTime(A, S - build));
    if (tB0 < now + 0.3) return null;
    return this.scheduleCut({ A, B, cur, inDeck, outDeck, next, tm, kS, S, E, tSw, tB0, build, label: null });
  }

  planTail(o) {
    // current track is about to end: quick filter fade into the next one
    const { A, B, cur, inDeck, outDeck, next, tm, kS, now, style } = o;
    const musicEnd = outDeck.timeAtPos(Math.min(outDeck.buffer.duration, barTime(A, A.lastMusicBar + 1)));
    const tSw = Math.max(now + 1.2, musicEnd - 0.4);
    const tB0 = Math.max(now + 0.4, tSw - 3);
    const E = entryBarFor(B, style, 'cut');
    return this.scheduleCut({ A, B, cur, inDeck, outDeck, next, tm, kS, S: null, E, tSw, tB0, build: 0, forceVariant: 'filter', label: 'Quick filter fade' });
  }

  scheduleCut({ A, B, cur, inDeck, outDeck, next, tm, kS, S, E, tSw, tB0, build, forceVariant, label }) {
    const O = outDeck, I = inDeck;
    const fx = this.settings.fx;
    const variants = fx ? ['echo', 'echo', 'reverb', 'filter'] : ['filter'];
    const variant = forceVariant || variants[Math.floor(Math.random() * variants.length)];
    const beatOut = build > 0 ? (tSw - tB0) / (build * 4) : 60 / A.bpm;
    let tFree = tSw + 0.3;
    if (variant === 'echo') {
      O.delay.delayTime.setValueAtTime(beatOut * 0.75, tB0 - 0.05);
      O.echoFb.gain.setValueAtTime(0.55, tB0 - 0.05);
      curve(O.echoSend.gain, tB0, tSw - 0.01, 0, 0.75, 'lin', 4);
      O.echoSend.gain.linearRampToValueAtTime(0, tSw + 0.05);
      expRamp(O.hpf.frequency, tB0, tSw, 10, 900);
      O.fader.gain.setValueAtTime(1, tSw - 0.006); O.fader.gain.linearRampToValueAtTime(0, tSw + 0.035);
      tFree = tSw + 5;
    } else if (variant === 'reverb') {
      curve(O.revSend.gain, tB0, tSw - 0.01, 0, 0.9, 'lin', 4);
      O.revSend.gain.linearRampToValueAtTime(0, tSw + 0.06);
      expRamp(O.hpf.frequency, tB0, tSw, 10, 500);
      O.fader.gain.setValueAtTime(1, tSw - 0.006); O.fader.gain.linearRampToValueAtTime(0, tSw + 0.035);
      tFree = tSw + 4;
    } else {
      const t0 = Math.min(tB0, tSw - 0.5);
      expRamp(O.lpf.frequency, t0, tSw, O.nyq, 280);
      curve(O.fader.gain, t0 + (tSw - t0) * 0.5, tSw + 0.05, 1, 0, 'out', 6);
      tFree = tSw + 0.4;
    }
    const pos = barTime(B, E);
    const pre = Math.min(0.03, pos);
    I.trim.gain.setValueAtTime(dbToLin(B.gainDb), tSw - pre - 0.01);
    I.play(tSw - pre, pos - pre, 1);
    curve(I.fader.gain, tSw - pre, tSw + 0.005, 0, 1, 'in', 3);
    const names = { echo: 'Echo out + drop', reverb: 'Reverb wash + drop', filter: 'Filter fade + drop' };
    return {
      kind: 'cut', variant, label: label || names[variant] + (tm.ok ? '' : ' (tempo jump)'),
      L: 0, F: 0, S, E, tm, keyScore: keyScore(A.key, B.key, 0), semis: 0, rOut: O.rateAt(tSw), rIn: 1, // cuts play at rate 1: no pitch shift
      tS0: tB0, tSw, tEnd: tSw, tFree, firstEventTime: tB0 - 0.1,
      outDeck, inDeck, outgoing: cur, incoming: { deck: inDeck, item: next.item, a: B, startBar: E },
    };
  }
}
