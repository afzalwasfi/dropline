// DropLine analysis worker: tempo, drift-aware beat grid, downbeats, bars,
// sections, hook (chorus) detection, key (Camelot), loudness (LUFS), waveform.
'use strict';

const ANALYSIS_VERSION = 8;

self.onmessage = (e) => {
  const { id, mono, kw, sr } = e.data;
  try {
    const res = analyze(mono, kw, sr);
    self.postMessage({ id, ok: true, result: res }, [res.wave.buffer]);
  } catch (err) {
    self.postMessage({ id, ok: false, error: String((err && err.stack) || err) });
  }
};

// ---------------------------------------------------------------- FFT
const fftCache = {};
function getFFT(n) {
  if (fftCache[n]) return fftCache[n];
  const levels = Math.round(Math.log2(n));
  const cos = new Float64Array(n / 2), sin = new Float64Array(n / 2);
  for (let i = 0; i < n / 2; i++) { cos[i] = Math.cos(2 * Math.PI * i / n); sin[i] = Math.sin(2 * Math.PI * i / n); }
  const rev = new Uint32Array(n);
  for (let i = 0; i < n; i++) { let r = 0, x = i; for (let j = 0; j < levels; j++) { r = (r << 1) | (x & 1); x >>= 1; } rev[i] = r; }
  const fn = (re, im) => {
    for (let i = 0; i < n; i++) { const j = rev[i]; if (j > i) { let t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; } }
    for (let size = 2; size <= n; size <<= 1) {
      const half = size >> 1, step = n / size;
      for (let i = 0; i < n; i += size) {
        for (let j = i, k = 0; j < i + half; j++, k += step) {
          const l = j + half;
          const tre = re[l] * cos[k] + im[l] * sin[k];
          const tim = im[l] * cos[k] - re[l] * sin[k];
          re[l] = re[j] - tre; im[l] = im[j] - tim; re[j] += tre; im[j] += tim;
        }
      }
    }
  };
  fftCache[n] = fn;
  return fn;
}
function hann(n) { const w = new Float64Array(n); for (let i = 0; i < n; i++) w[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / n); return w; }

// ---------------------------------------------------------------- helpers
const clamp = (x, a, b) => Math.max(a, Math.min(b, x));
function mean(a, s = 0, e = a.length) { let t = 0; for (let i = s; i < e; i++) t += a[i]; return e > s ? t / (e - s) : 0; }
function std(a) { const m = mean(a); let t = 0; for (let i = 0; i < a.length; i++) t += (a[i] - m) ** 2; return Math.sqrt(t / Math.max(1, a.length)); }
function percentile(a, p) { const s = Array.from(a).filter(Number.isFinite).sort((x, y) => x - y); if (!s.length) return 0; return s[clamp(Math.floor(p * (s.length - 1)), 0, s.length - 1)]; }
function median(a) { return percentile(a, 0.5); }
function movingAvg(a, w) {
  const n = a.length, out = new Float32Array(n), h = Math.floor(w / 2);
  let s = 0, cnt = 0, lo = 0, hi = -1;
  for (let i = 0; i < n; i++) {
    const L = Math.max(0, i - h), R = Math.min(n - 1, i + h);
    while (hi < R) { hi++; s += a[hi]; cnt++; }
    while (lo < L) { s -= a[lo]; lo++; cnt--; }
    out[i] = s / cnt;
  }
  return out;
}
function zscore(arr) { const m = mean(arr), s = std(arr) || 1; return arr.map((v) => (v - m) / s); }
function interp(a, x) { if (x <= 0) return a[0]; const i = Math.floor(x); if (i >= a.length - 1) return a[a.length - 1]; const f = x - i; return a[i] * (1 - f) + a[i + 1] * f; }
function cosSim(a, b) { let d = 0, na = 0, nb = 0; for (let i = 0; i < a.length; i++) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; } return na > 0 && nb > 0 ? d / Math.sqrt(na * nb) : 0; }
const db = (x) => 10 * Math.log10(x + 1e-12);

// smooth low-band (<150 Hz) amplitude envelope -> attack strength per hop
function smoothLowRise(x, sr, hop) {
  const n = Math.floor(x.length / hop), env = new Float32Array(n), rise = new Float32Array(n);
  const al = Math.exp(-2 * Math.PI * 150 / sr), as = Math.exp(-1 / (0.004 * sr));
  let l1 = 0, l2 = 0, p = 0;
  for (let i = 0; i < n; i++) {
    for (let j = 0; j < hop; j++) { l1 = al * l1 + (1 - al) * x[i * hop + j]; l2 = al * l2 + (1 - al) * l1; p = as * p + (1 - as) * l2 * l2; }
    env[i] = Math.sqrt(p);
  }
  for (let i = 3; i < n; i++) rise[i] = Math.max(0, env[i] - env[i - 3]);
  return rise;
}

// ---------------------------------------------------------------- main
function analyze(x, kw, sr) {
  const t0 = Date.now();
  const len = x.length;
  const duration = len / sr;
  const N1 = 1024, H = 256;
  const fps = sr / H;
  const nFrames = Math.max(8, Math.floor((len - N1) / H) + 1);
  const fft1 = getFFT(N1), win1 = hann(N1);
  const nb = N1 / 2, binHz = sr / N1;
  const kLow = Math.max(1, Math.round(150 / binHz)), kHigh = Math.round(5000 / binHz);
  const kBandLo = Math.round(200 / binHz), kBandHi = Math.round(2500 / binHz);
  const fluxAll = new Float32Array(nFrames), fluxLow = new Float32Array(nFrames), fluxHigh = new Float32Array(nFrames);
  const eLow = new Float32Array(nFrames), eMid = new Float32Array(nFrames), eHigh = new Float32Array(nFrames);
  const prev = new Float32Array(nb);
  const re = new Float64Array(N1), im = new Float64Array(N1);
  for (let f = 0; f < nFrames; f++) {
    const off = f * H;
    for (let i = 0; i < N1; i++) { const s = off + i < len ? x[off + i] : 0; re[i] = s * win1[i]; im[i] = 0; }
    fft1(re, im);
    let fa = 0, fl = 0, fh = 0, el = 0, em = 0, eh = 0;
    for (let k = 1; k < nb; k++) {
      const p = re[k] * re[k] + im[k] * im[k];
      const mag = Math.sqrt(p);
      if (k <= kBandLo) el += p; else if (k <= kBandHi) em += p; else eh += p;
      const lg = Math.log(1 + 100 * mag);
      const d = lg - prev[k];
      prev[k] = lg;
      if (d > 0) { fa += d; if (k <= kLow) fl += d; if (k >= kHigh) fh += d; }
    }
    fluxAll[f] = fa; fluxLow[f] = fl; fluxHigh[f] = fh;
    eLow[f] = el; eMid[f] = em; eHigh[f] = eh;
  }
  fluxAll[0] = fluxLow[0] = fluxHigh[0] = 0;
  const frameTime = (f) => (f * H + N1 / 2) / sr;

  const prep = (a) => {
    const m = movingAvg(a, Math.round(fps * 0.6));
    const out = new Float32Array(a.length);
    for (let i = 0; i < a.length; i++) out[i] = Math.max(0, a[i] - m[i]);
    const s = mean(out) || 1;
    for (let i = 0; i < a.length; i++) out[i] /= s;
    return out;
  };
  const Oall = prep(fluxAll), Olow = prep(fluxLow), Ohigh = prep(fluxHigh);
  const O = new Float32Array(nFrames);
  for (let i = 0; i < nFrames; i++) O[i] = 0.5 * Oall[i] + 0.5 * Olow[i];

  // ---- coarse tempo: autocorrelation + log-normal prior
  const maxLag = Math.min(nFrames - 2, Math.ceil(60 * fps / 50) * 2 + 4);
  const acf = new Float64Array(maxLag + 1);
  for (let L = 1; L <= maxLag; L++) { let s = 0; for (let n = 0; n + L < nFrames; n++) s += O[n] * O[n + L]; acf[L] = s / (nFrames - L); }
  let bestB = 120, bestS = -Infinity;
  const tempoCurve = [];
  for (let b = 60; b <= 200; b += 0.25) {
    const L = 60 * fps / b;
    if (2 * L >= maxLag) continue;
    const s = interp(acf, L) + 0.4 * interp(acf, 2 * L) + 0.2 * interp(acf, L / 2);
    const w = Math.exp(-0.5 * (Math.log2(b / 118) / 0.75) ** 2);
    const sc = s * w;
    tempoCurve.push(sc);
    if (sc > bestS) { bestS = sc; bestB = b; }
  }

  // ---- fine tempo + phase: DFT of onset envelope at beat frequency
  const dft = (f, sig = O, s0 = 0, s1 = nFrames) => {
    const w = 2 * Math.PI * f, c = Math.cos(w), sn = -Math.sin(w);
    let wr = Math.cos(w * s0), wi = -Math.sin(w * s0), ar = 0, ai = 0;
    for (let n = s0; n < s1; n++) { const v = sig[n]; ar += v * wr; ai += v * wi; const t = wr * c - wi * sn; wi = wr * sn + wi * c; wr = t; }
    return [ar, ai];
  };
  const tScore = (b) => { const f = b / 60 / fps; const [a1, b1] = dft(f); const [a2, b2] = dft(2 * f); return Math.hypot(a1, b1) + 0.5 * Math.hypot(a2, b2); };
  let fb = bestB, fs = -Infinity;
  for (let b = bestB - 2.5; b <= bestB + 2.5; b += 0.02) { const s = tScore(b); if (s > fs) { fs = s; fb = b; } }
  for (let b = fb - 0.03; b <= fb + 0.03; b += 0.002) { const s = tScore(b); if (s > fs) { fs = s; fb = b; } }
  // snap to common integer / .5 tempos when very close (most produced music is on an integer grid)
  const rounded = Math.round(fb * 2) / 2;
  if (Math.abs(rounded - fb) < 0.04 && tScore(rounded) > fs * 0.995) fb = rounded;
  let bpm = fb;
  const P = 60 * fps / bpm; // beat period in frames
  const fBeat = 1 / P;
  const [dr, di] = dft(fBeat);
  let sumO = 0; for (let i = 0; i < nFrames; i++) sumO += O[i];
  void dr; void di; void sumO;

  // ---- global phase: exhaustive grid match, kick-weighted (kicks on the beat, hats off-beat)
  const OlowSm = movingAvg(Olow, 3), OallSm = movingAvg(Oall, 3);
  const Ophase = new Float32Array(nFrames);
  for (let i = 0; i < nFrames; i++) Ophase[i] = OlowSm[i] + 0.45 * OallSm[i];
  const gridScore = (ph, sig, s0 = 0, s1 = nFrames) => { let s = 0, c = 0; const st = ph + Math.ceil((s0 - ph) / P) * P; for (let t = Math.max(ph, st); t < s1 && t < nFrames - 1; t += P) { s += interp(sig, t); c++; } return c ? s / c : 0; };
  let phi = 0, bestPs = -Infinity, sumPs = 0, nPs = 0;
  for (let ph = 0; ph < P; ph += 0.25) { const s = gridScore(ph, Ophase); sumPs += s; nPs++; if (s > bestPs) { bestPs = s; phi = ph; } }
  const clarity = clamp((bestPs - sumPs / nPs) / (bestPs || 1), 0, 1); // pulse salience

  // ---- drift-aware beat tracking
  // pass 1: per-beat best offset vs. the global grid (+-8 beat window) -> strength / validity
  const nBeats = Math.floor((nFrames - 1 - phi) / P) + 1;
  const offs = new Float64Array(nBeats), strength = new Float64Array(nBeats), valid = new Uint8Array(nBeats);
  const maxD = 0.18 * P;
  const winScore = (k, d, W) => { let s = 0; for (let j = -W; j <= W; j++) { const t = phi + (k + j) * P + d; if (t >= 0 && t < nFrames - 1) s += interp(Ophase, t); } return s; };
  for (let k = 0; k < nBeats; k++) {
    let bd = 0, bs = -Infinity, tot = 0, cnt = 0;
    for (let d = -maxD; d <= maxD; d += 0.5) { const sc = winScore(k, d, 8); tot += sc; cnt++; if (sc > bs) { bs = sc; bd = d; } }
    offs[k] = bd;
    strength[k] = bs > 0 ? (bs - tot / cnt) / bs : 0;
  }
  const medStr = median(strength);
  for (let k = 0; k < nBeats; k++) valid[k] = strength[k] >= 0.5 * medStr ? 1 : 0;
  // pass 2: sequential tracking from the strongest beat outwards (follows drift / small tempo errors)
  let anchor = 0; for (let k = 0; k < nBeats; k++) if (strength[k] > strength[anchor]) anchor = k;
  const track = new Float64Array(nBeats);
  track[anchor] = offs[anchor];
  const stepW = 0.07 * P;
  const follow = (k, prev, trend) => {
    if (!valid[k]) return prev + trend;
    let bd = prev, bs = -Infinity;
    for (let d = prev + trend - stepW; d <= prev + trend + stepW; d += 0.25) { const sc = winScore(k, d, 3); if (sc > bs) { bs = sc; bd = d; } }
    return bd;
  };
  const trendOf = (k, dir) => { const k2 = k - 8 * dir; if (k2 < 0 || k2 >= nBeats) return 0; return (track[k] - track[k2]) / 8; };
  for (let k = anchor + 1; k < nBeats; k++) track[k] = follow(k, track[k - 1], valid[k] ? 0 : trendOf(k - 1, 1));
  for (let k = anchor - 1; k >= 0; k--) track[k] = follow(k, track[k + 1], valid[k] ? 0 : trendOf(k + 1, -1));
  // pass 3: regression re-fit of the global tempo through the tracked beats
  let sx = 0, sy = 0, sxx = 0, sxy = 0, sn = 0;
  for (let k = 0; k < nBeats; k++) { if (!valid[k]) continue; const y = phi + k * P + track[k]; sx += k; sy += y; sxx += k * k; sxy += k * y; sn++; }
  let P2 = P, phi2 = phi;
  if (sn > 16) { P2 = (sn * sxy - sx * sy) / (sn * sxx - sx * sx); phi2 = (sy - P2 * sx) / sn; }
  if (!(P2 > 0.9 * P && P2 < 1.1 * P)) { P2 = P; phi2 = phi; }
  const resid = new Float32Array(nBeats);
  for (let k = 0; k < nBeats; k++) resid[k] = phi + k * P + track[k] - (phi2 + k * P2);
  const sm = movingAvg(movingAvg(resid, 9), 9);
  const spread = percentile(sm, 0.95) - percentile(sm, 0.05);
  const quantized = spread < 2.0; // < ~23 ms wander -> machine-tight grid
  bpm = 60 * fps / P2;
  const snapped = Math.round(bpm * 2) / 2;
  if (quantized && Math.abs(snapped - bpm) < 0.02) bpm = snapped;
  const beats = new Float32Array(nBeats);
  for (let k = 0; k < nBeats; k++) beats[k] = frameTime(quantized ? phi2 + k * P2 + (P2 - 60 * fps / bpm) * 0 : phi + k * P + track[k] - (resid[k] - sm[k]));
  if (quantized) { const Pq = 60 * fps / bpm; for (let k = 0; k < nBeats; k++) beats[k] = frameTime(phi2 + k * Pq + (P2 - Pq) * (nBeats / 2)); }
  const validFrac = valid.reduce((a, b) => a + b, 0) / Math.max(1, nBeats);

  const kickDbg = {};
  // ---- kick-attack refinement (~3 ms resolution): fold the low-band energy rise
  // over all beats and move the grid onto the peak, so every track's grid marks
  // the actual transient (consistent across tracks -> tight sync).
  {
    const hopR = 64, nR = Math.floor(len / hopR);
    const rise = smoothLowRise(x, sr, hopR);
    const fpsR = sr / hopR, half = 0.09; // search +-90 ms around each grid beat
    const nb = Math.round(half * fpsR);
    const fold = new Float64Array(2 * nb + 1);
    for (let k = 0; k < nBeats; k++) {
      if (!valid[k]) continue;
      const c = beats[k] * fpsR;
      for (let d = -nb; d <= nb; d++) { const i = Math.round(c + d); if (i >= 0 && i < nR) fold[d + nb] += rise[i]; }
    }
    let bi = nb, bv = -1, tot = 0;
    for (let d = 0; d < fold.length; d++) { tot += fold[d]; if (fold[d] > bv) { bv = fold[d]; bi = d; } }
    const peakiness = tot > 0 ? bv / (tot / fold.length) : 0;
    kickDbg.peak = +peakiness.toFixed(2); kickDbg.bin = bi - nb;
    if (peakiness > 1.8) {
      // parabolic interpolation, then shift slightly earlier so playback starts on the attack
      let sub = 0;
      if (bi > 0 && bi < fold.length - 1) { const a1 = fold[bi - 1], a2 = fold[bi], a3 = fold[bi + 1]; const den = a1 - 2 * a2 + a3; if (den < 0) sub = 0.5 * (a1 - a3) / den; }
      const shift = (bi + sub - nb) / fpsR - 0.004;
      for (let k = 0; k < nBeats; k++) beats[k] += shift;
      kickDbg.shiftMs = Math.round(shift * 1000);
    }
  }

  // ---- chroma (N=4096, hop=2048)
  const N2 = 4096, H2 = 2048, fft2 = getFFT(N2), win2 = hann(N2);
  const nF2 = Math.max(1, Math.floor((len - N2) / H2) + 1);
  const binHz2 = sr / N2;
  const k2lo = Math.ceil(55 / binHz2), k2hi = Math.floor(4200 / binHz2);
  const pcA = new Int8Array(N2 / 2), pcB = new Int8Array(N2 / 2), wA = new Float32Array(N2 / 2);
  for (let k = k2lo; k <= k2hi; k++) {
    const midi = 69 + 12 * Math.log2((k * binHz2) / 440);
    const lo = Math.floor(midi), fr = midi - lo;
    pcA[k] = ((lo % 12) + 12) % 12; pcB[k] = (((lo + 1) % 12) + 12) % 12; wA[k] = 1 - fr;
  }
  const chroma = new Float32Array(nF2 * 12), chromaE = new Float32Array(nF2);
  const re2 = new Float64Array(N2), im2 = new Float64Array(N2);
  for (let f = 0; f < nF2; f++) {
    const off = f * H2;
    for (let i = 0; i < N2; i++) { re2[i] = (off + i < len ? x[off + i] : 0) * win2[i]; im2[i] = 0; }
    fft2(re2, im2);
    let tot = 0;
    for (let k = k2lo; k <= k2hi; k++) {
      const m = Math.sqrt(re2[k] * re2[k] + im2[k] * im2[k]);
      // emphasise spectral peaks over noise floor a bit
      const v = m;
      chroma[f * 12 + pcA[k]] += v * wA[k];
      chroma[f * 12 + pcB[k]] += v * (1 - wA[k]);
      tot += v;
    }
    chromaE[f] = tot;
  }
  const chromaFrameTime = (f) => (f * H2 + N2 / 2) / sr;
  const chromaAt = (t0s, t1s, out) => {
    out.fill(0);
    const f0 = clamp(Math.floor((t0s * sr - N2 / 2) / H2), 0, nF2 - 1), f1 = clamp(Math.ceil((t1s * sr - N2 / 2) / H2), f0 + 1, nF2);
    for (let f = f0; f < f1; f++) for (let c = 0; c < 12; c++) out[c] += chroma[f * 12 + c];
    let n = 0; for (let c = 0; c < 12; c++) n += out[c] * out[c]; n = Math.sqrt(n) || 1;
    for (let c = 0; c < 12; c++) out[c] /= n;
    return out;
  };

  // ---- key detection (Krumhansl-Kessler + Temperley blend, log-compressed energy-weighted chroma)
  const keyCh = new Float64Array(12);
  const eThr = percentile(chromaE, 0.3);
  for (let f = 0; f < nF2; f++) {
    if (chromaE[f] < eThr) continue;
    let mx = 0; for (let c = 0; c < 12; c++) mx = Math.max(mx, chroma[f * 12 + c]);
    if (mx <= 0) continue;
    for (let c = 0; c < 12; c++) keyCh[c] += Math.log(1 + 10 * chroma[f * 12 + c] / mx);
  }
  const KMaj = [6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88];
  const KMin = [6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17];
  const TMaj = [5.0, 2.0, 3.5, 2.0, 4.5, 4.0, 2.0, 4.5, 2.0, 3.5, 1.5, 4.0];
  const TMin = [5.0, 2.0, 3.5, 4.5, 2.0, 4.0, 2.0, 4.5, 3.5, 2.0, 1.5, 4.0];
  const corr = (prof, tonic) => {
    const a = [], b = [];
    for (let i = 0; i < 12; i++) { a.push(keyCh[(i + tonic) % 12]); b.push(prof[i]); }
    const ma = mean(a), mb = mean(b);
    let s = 0, sa = 0, sb = 0;
    for (let i = 0; i < 12; i++) { s += (a[i] - ma) * (b[i] - mb); sa += (a[i] - ma) ** 2; sb += (b[i] - mb) ** 2; }
    return s / Math.sqrt(sa * sb || 1);
  };
  const keyScores = [];
  for (let t = 0; t < 12; t++) {
    keyScores.push({ pc: t, mode: 'major', s: corr(KMaj, t) + corr(TMaj, t) });
    keyScores.push({ pc: t, mode: 'minor', s: corr(KMin, t) + corr(TMin, t) });
  }
  keyScores.sort((a, b) => b.s - a.s);
  const key = keyInfo(keyScores[0].pc, keyScores[0].mode);
  key.conf = clamp((keyScores[0].s - keyScores[1].s) * 4, 0, 1);

  // ---- per-beat features & downbeat phase
  const nb2 = beats.length;
  const bt = (k) => (k < nb2 ? beats[k] : beats[nb2 - 1] + (k - nb2 + 1) * (60 / bpm));
  const beatFrame = (k) => (bt(k) * sr - N1 / 2) / H;
  const peakNear = (sig, fr) => { let m = 0; for (let d = -2; d <= 2; d++) { const i = Math.round(fr) + d; if (i >= 0 && i < sig.length) m = Math.max(m, sig[i]); } return m; };
  const frameEnergy = new Float32Array(nFrames);
  for (let i = 0; i < nFrames; i++) frameEnergy[i] = eLow[i] + eMid[i] + eHigh[i];
  const cumE = new Float64Array(nFrames + 1), cumL = new Float64Array(nFrames + 1), cumHi = new Float64Array(nFrames + 1), cumOn = new Float64Array(nFrames + 1);
  for (let i = 0; i < nFrames; i++) { cumE[i + 1] = cumE[i] + frameEnergy[i]; cumL[i + 1] = cumL[i] + eLow[i]; cumHi[i + 1] = cumHi[i] + eHigh[i]; cumOn[i + 1] = cumOn[i] + Oall[i]; }
  const rangeMean = (cum, f0, f1) => { f0 = clamp(Math.round(f0), 0, nFrames - 1); f1 = clamp(Math.round(f1), f0 + 1, nFrames); return f1 > f0 ? (cum[f1] - cum[f0]) / (f1 - f0) : 0; };

  const beatChroma = [], beatE = new Float32Array(nb2), lowOn = new Float32Array(nb2), highOn = new Float32Array(nb2);
  for (let k = 0; k < nb2; k++) {
    beatChroma.push(chromaAt(bt(k), bt(k + 1), new Float32Array(12)));
    beatE[k] = db(rangeMean(cumE, beatFrame(k), beatFrame(k + 1)));
    lowOn[k] = peakNear(Olow, beatFrame(k));
    highOn[k] = peakNear(Ohigh, beatFrame(k));
  }
  const chChange = new Float32Array(nb2), eRise = new Float32Array(nb2);
  const tmpA = new Float32Array(12), tmpB = new Float32Array(12);
  for (let k = 2; k < nb2 - 2; k++) {
    tmpA.fill(0); tmpB.fill(0);
    for (let c = 0; c < 12; c++) { tmpA[c] = beatChroma[k - 2][c] + beatChroma[k - 1][c]; tmpB[c] = beatChroma[k][c] + beatChroma[k + 1][c]; }
    chChange[k] = 1 - cosSim(tmpA, tmpB);
    eRise[k] = Math.max(0, (beatE[k] + beatE[k + 1]) / 2 - (beatE[k - 2] + beatE[k - 1]) / 2);
  }
  const zc = zscore(Array.from(chChange)), zl = zscore(Array.from(lowOn)), zr = zscore(Array.from(eRise)), zh = zscore(Array.from(highOn));
  const dbScore = [0, 0, 0, 0], dbCnt = [0, 0, 0, 0];
  for (let k = 2; k < nb2 - 2; k++) { const p = k % 4; dbScore[p] += zc[k] + 0.35 * zl[k] + 0.6 * zr[k] + 0.35 * zh[k]; dbCnt[p]++; }
  for (let p = 0; p < 4; p++) dbScore[p] /= Math.max(1, dbCnt[p]);
  // section-change vote: big energy/harmony changes almost always land on a downbeat
  const chg = [];
  for (let k = 4; k < nb2 - 4; k++) {
    let a = 0, b = 0; for (let j = 1; j <= 4; j++) { a += beatE[k - j]; b += beatE[k + j - 1]; }
    chg.push({ k, v: Math.abs(b - a) / 4 + 2 * chChange[k] });
  }
  chg.sort((a, b) => b.v - a.v);
  const votes = [0, 0, 0, 0];
  const topN = Math.max(6, Math.round(nb2 / 40));
  let tv = 0;
  for (let i = 0; i < Math.min(topN, chg.length); i++) { votes[chg[i].k % 4] += chg[i].v; tv += chg[i].v; }
  for (let p = 0; p < 4; p++) dbScore[p] += 1.2 * (tv ? votes[p] / tv : 0);
  let dPhase = 0; for (let p = 1; p < 4; p++) if (dbScore[p] > dbScore[dPhase]) dPhase = p;
  const sortedDb = dbScore.slice().sort((a, b) => b - a);
  const downbeatConf = clamp((sortedDb[0] - sortedDb[1]) * 3, 0, 1);

  // ---- bars
  const nBars = Math.max(1, Math.floor((nb2 - dPhase) / 4));
  const barBeat = (b) => dPhase + 4 * b;
  const barTimes = new Float32Array(nBars + 1);
  for (let b = 0; b <= nBars; b++) barTimes[b] = bt(barBeat(b));
  const barRms = new Float32Array(nBars), barLow = new Float32Array(nBars), barHigh = new Float32Array(nBars), barOn = new Float32Array(nBars);
  const barChroma = [];
  for (let b = 0; b < nBars; b++) {
    const f0 = beatFrame(barBeat(b)), f1 = beatFrame(barBeat(b + 1));
    barRms[b] = db(rangeMean(cumE, f0, f1));
    barLow[b] = db(rangeMean(cumL, f0, f1));
    barHigh[b] = db(rangeMean(cumHi, f0, f1));
    barOn[b] = rangeMean(cumOn, f0, f1);
    barChroma.push(chromaAt(barTimes[b], barTimes[b + 1], new Float32Array(12)));
  }
  const refRms = percentile(barRms, 0.9), refLow = percentile(barLow, 0.9);
  const relRms = barRms.map((v) => Math.max(-40, v - refRms)), relLow = barLow.map((v) => Math.max(-40, v - refLow));
  for (let b = 0; b < nBars; b++) barHigh[b] = Math.max(refRms - 45, barHigh[b]);
  let firstMusicBar = 0; while (firstMusicBar < nBars - 1 && relRms[firstMusicBar] < -22) firstMusicBar++;
  let lastMusicBar = nBars - 1; while (lastMusicBar > firstMusicBar && relRms[lastMusicBar] < -16) lastMusicBar--;
  const intense = new Uint8Array(nBars);
  for (let b = 0; b < nBars; b++) {
    // 2-bar window: many songs alternate a full bar with a lighter one
    const b2 = b % 2 === 0 ? Math.min(nBars - 1, b + 1) : b - 1;
    const r = Math.max(relRms[b], relRms[b2]), l = Math.max(relLow[b], relLow[b2]);
    intense[b] = r > -4 && l > -7 && relRms[b] > -12 ? 1 : 0;
  }

  // ---- novelty between bars (energy + timbre + harmony), section boundaries
  const feat = [];
  const onRef = percentile(barOn, 0.9) || 1;
  for (let b = 0; b < nBars; b++) {
    const v = [Math.max(-20, relRms[b]) / 4, Math.max(-20, relLow[b]) / 5, Math.max(-25, barHigh[b] - refRms) / 6, barOn[b] / onRef];
    for (let c = 0; c < 12; c++) v.push(barChroma[b][c] * 1.6);
    feat.push(v);
  }
  const nov = new Float32Array(nBars + 1);
  const W = 4;
  for (let b = 1; b < nBars; b++) {
    const a0 = Math.max(0, b - W), a1 = b, c0 = b, c1 = Math.min(nBars, b + W);
    let d = 0;
    for (let j = 0; j < feat[0].length; j++) {
      let ma = 0, mc = 0;
      for (let i = a0; i < a1; i++) ma += feat[i][j];
      for (let i = c0; i < c1; i++) mc += feat[i][j];
      ma /= (a1 - a0); mc /= (c1 - c0);
      d += (ma - mc) ** 2;
    }
    nov[b] = Math.sqrt(d);
  }
  // phrase grid offset (8-bar phrases)
  const novZ = zscore(Array.from(nov));
  let phraseOffset = 0, poBest = -Infinity;
  for (let q = 0; q < 8; q++) {
    let s = 0, c = 0;
    for (let b = q; b < nBars; b += 8) { if (b < 2) continue; s += novZ[b]; c++; }
    let s2 = 0, c2 = 0;
    for (let b = q % 4; b < nBars; b += 4) { if (b < 2) continue; s2 += novZ[b]; c2++; }
    let sc = (c ? s / c : 0) + 0.5 * (c2 ? s2 / c2 : 0);
    if (q === firstMusicBar % 8) sc += 0.25;
    if (sc > poBest) { poBest = sc; phraseOffset = q; }
  }
  // boundaries: novelty peaks, snapped to the 4-bar grid when close
  const thr = mean(nov) + 0.4 * std(nov);
  let bounds = [];
  for (let b = 2; b < nBars - 1; b++) {
    if (nov[b] >= thr && nov[b] >= nov[b - 1] && nov[b] >= nov[b + 1]) {
      let bb = b;
      const g = (b - phraseOffset) % 4;
      const gm = ((g % 4) + 4) % 4;
      if (gm === 1 && nov[b - 1] > 0.6 * nov[b]) bb = b - 1;
      else if (gm === 3 && nov[b + 1] > 0.6 * nov[b]) bb = b + 1;
      bounds.push(bb);
    }
  }
  // always include phrase-grid lines with decent novelty, music start, and end
  for (let b = phraseOffset; b < nBars; b += 8) if (b > 1 && novZ[b] > -0.2) bounds.push(b);
  bounds.push(firstMusicBar); bounds.push(lastMusicBar + 1);
  bounds = Array.from(new Set(bounds.filter((b) => b >= firstMusicBar && b <= lastMusicBar + 1))).sort((a, b) => a - b);
  const merged = [];
  for (const b of bounds) {
    if (merged.length && b - merged[merged.length - 1] < 4) {
      const last = merged[merged.length - 1];
      if (nov[b] > nov[last] && last !== firstMusicBar) merged[merged.length - 1] = b;
      continue;
    }
    merged.push(b);
  }
  if (merged[merged.length - 1] !== lastMusicBar + 1) merged.push(lastMusicBar + 1);

  // ---- repetition (chorus) detection via bar-level chroma self-similarity
  const rep = new Float32Array(nBars);
  for (let b = firstMusicBar; b < nBars - 3; b++) {
    let best = 0;
    for (let o = firstMusicBar; o < nBars - 3; o++) {
      if (Math.abs(o - b) < 8) continue;
      let s = 0;
      for (let j = 0; j < 4; j++) s += cosSim(barChroma[b + j], barChroma[o + j]);
      s /= 4;
      // energy should match too
      s -= Math.abs(relRms[b] - relRms[o]) * 0.02;
      if (s > best) best = s;
    }
    rep[b] = best;
  }
  const sections = [];
  for (let i = 0; i < merged.length - 1; i++) {
    const s = merged[i], e = merged[i + 1];
    if (e <= s) continue;
    const energy = mean(relRms, s, e), low = mean(relLow, s, e), r = mean(rep, s, Math.max(s + 1, Math.min(e, nBars - 3)));
    let inten = 0; for (let b = s; b < e; b++) inten += intense[b]; inten /= (e - s);
    sections.push({ start: s, end: e, energy, low, rep: r, intense: inten });
  }
  const eZ = zscore(sections.map((s) => s.energy)), rZ = zscore(sections.map((s) => s.rep)), lZ = zscore(sections.map((s) => s.low));
  sections.forEach((s, i) => { s.hook = (eZ[i] || 0) + 0.9 * (rZ[i] || 0) + 0.4 * (lZ[i] || 0) + (s.end - s.start >= 8 ? 0.3 : 0); });
  const maxHook = Math.max(...sections.map((s) => s.hook));
  const early = sections.filter((s) => s.start < firstMusicBar + 0.7 * (lastMusicBar - firstMusicBar) && s.end - s.start >= 4 && s.start - firstMusicBar >= 4 && lastMusicBar - s.start >= 24);
  const maxEarly = early.length ? Math.max(...early.map((s) => s.hook)) : -Infinity;
  void maxHook;
  let hookSec = early.find((s) => s.hook >= maxEarly - 0.45) || sections.reduce((a, s) => (s.hook > a.hook ? s : a), sections[0]);
  const hookBar = hookSec ? hookSec.start : firstMusicBar;
  // first "main" (intense) section, for full-length mixing
  const mainSec = sections.find((s) => s.intense > 0.5 && s.start - firstMusicBar >= 0) || hookSec;
  const entryBar = mainSec ? mainSec.start : firstMusicBar;
  let outroBar = lastMusicBar + 1;
  for (let i = sections.length - 1; i >= 0; i--) { if (sections[i].intense > 0.5) { outroBar = sections[i].end; break; } }
  sections.forEach((s) => {
    s.label = s === hookSec ? 'hook' : s.start === firstMusicBar && s.intense < 0.5 ? 'intro' : s.start >= outroBar ? 'outro' : s.intense > 0.6 ? (s.rep > 0.9 ? 'chorus' : 'drive') : s.energy < -8 ? 'break' : 'verse';
  });

  // ---- loudness (BS.1770-style gated, mono approx +3 dB)
  const blk = Math.round(0.4 * sr), hopB = Math.round(0.1 * sr);
  const blocks = [];
  for (let s = 0; s + blk <= kw.length; s += hopB) {
    let ms = 0; for (let i = s; i < s + blk; i += 2) ms += kw[i] * kw[i];
    ms /= blk / 2;
    blocks.push(ms);
  }
  const lufsOf = (arr) => -0.691 + 10 * Math.log10(mean(arr) + 1e-12) + 3.01;
  let gated = blocks.filter((ms) => -0.691 + 10 * Math.log10(ms + 1e-12) + 3.01 > -70);
  const rel = lufsOf(gated) - 10;
  gated = gated.filter((ms) => -0.691 + 10 * Math.log10(ms + 1e-12) + 3.01 > rel);
  const lufs = gated.length ? lufsOf(gated) : -30;
  // loudness of the parts a DJ actually plays (choruses / drops): DJs gain-match on the main sections,
  // not on whole-track averages (quiet intros/outros make hooks come out several dB too hot)
  const barMs = new Float64Array(nBars);
  for (let b = 0; b < nBars; b++) {
    const s0 = Math.max(0, Math.floor(barTimes[b] * sr)), s1 = Math.min(kw.length, Math.floor(barTimes[b + 1] * sr));
    let m = 0; for (let i = s0; i < s1; i += 2) m += kw[i] * kw[i];
    barMs[b] = s1 > s0 ? m / ((s1 - s0) / 2) : 0;
  }
  let mainBars = []; for (let b = 0; b < nBars; b++) if (intense[b]) mainBars.push(barMs[b]);
  if (mainBars.length < 8) mainBars = Array.from(barMs).sort((a, b) => b - a).slice(0, Math.max(1, Math.round(nBars * 0.4)));
  const lufsMain = mainBars.length ? lufsOf(mainBars) : lufs;
  const barLufs = Array.from(barMs, (m) => Math.round(Math.max(-60, lufsOf([m])) * 10) / 10);
  let peak = 0; for (let i = 0; i < x.length; i++) { const a = Math.abs(x[i]); if (a > peak) peak = a; }

  // ---- waveform (3-band, per analysis frame)
  const wave = new Uint8Array(nFrames * 3);
  const sq = (a) => a.map((v) => Math.sqrt(v));
  const wl = sq(eLow), wm = sq(eMid), wh = sq(eHigh);
  const nl = percentile(wl, 0.99) || 1, nm = percentile(wm, 0.99) || 1, nh = percentile(wh, 0.99) || 1;
  const ref = Math.max(nl, nm, nh);
  for (let i = 0; i < nFrames; i++) {
    wave[i * 3] = clamp(Math.round(255 * Math.pow(wl[i] / ref, 0.8)), 0, 255);
    wave[i * 3 + 1] = clamp(Math.round(255 * Math.pow(wm[i] / ref, 0.8) * 1.1), 0, 255);
    wave[i * 3 + 2] = clamp(Math.round(255 * Math.pow(wh[i] / ref, 0.8) * 1.4), 0, 255);
  }

  // ---- overall energy score (for set ordering)
  const intenseFrac = mean(intense);
  const density = clamp(mean(barOn) / 1.2, 0, 1);
  const bright = clamp((percentile(barHigh, 0.7) - refRms + 30) / 25, 0, 1);
  const energy = clamp(0.3 * clamp((bpm - 75) / 70, 0, 1) + 0.25 * density + 0.25 * intenseFrac + 0.2 * bright, 0, 1);

  const beatConf = clamp((clarity - 0.35) / 0.35, 0, 1) * (0.5 + 0.5 * validFrac) * (quantized ? 1 : 0.85);

  return {
    version: ANALYSIS_VERSION,
    duration, sr, bpm,
    beats: Array.from(beats, (v) => Math.round(v * 10000) / 10000),
    downbeatPhase: dPhase, nBars,
    barTimes: Array.from(barTimes, (v) => Math.round(v * 10000) / 10000),
    phraseOffset,
    barEnergy: Array.from(relRms, (v) => Math.round(v * 10) / 10),
    barLow: Array.from(relLow, (v) => Math.round(v * 10) / 10),
    intense: Array.from(intense),
    sections: sections.map((s) => ({ start: s.start, end: s.end, label: s.label, energy: +s.energy.toFixed(1), intense: +s.intense.toFixed(2), rep: +s.rep.toFixed(2), hook: +s.hook.toFixed(2) })),
    hookBar, entryBar, outroBar, firstMusicBar, lastMusicBar,
    key,
    lufs, lufsMain, peak, barLufs,
    gainDb: clamp(-13 - lufsMain, -12, 9),
    energy,
    conf: { beat: +beatConf.toFixed(3), clarity: +clarity.toFixed(4), downbeat: +downbeatConf.toFixed(2), validFrac: +validFrac.toFixed(2), quantized, spreadMs: Math.round(spread / fps * 1000) },
    wave, waveFps: fps,
    kickDbg,
    ms: Date.now() - t0,
  };
}

const NOTE = ['C', 'C#', 'D', 'Eb', 'E', 'F', 'F#', 'G', 'Ab', 'A', 'Bb', 'B'];
function keyInfo(pc, mode) {
  const majPc = mode === 'major' ? pc : (pc + 3) % 12;
  const num = (((majPc * 7) % 12) + 7) % 12 + 1;
  return { pc, mode, name: NOTE[pc] + (mode === 'minor' ? 'm' : ''), camelot: num + (mode === 'major' ? 'B' : 'A'), num, letter: mode === 'major' ? 'B' : 'A' };
}
