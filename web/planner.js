// DropLine planner: musical maths (bars/beats), tempo & key compatibility,
// next-track selection and exit/entry point choice. Pure functions.

// playSec = target time from one swap to the next; minSec/maxSec = hard window (when the song allows it)
export const STYLES = {
  hooks: { label: 'Hook Party', desc: 'Drops straight into every hook · 40–50 s per song · smooth 8-bar blends', playSec: 45, minSec: 40, maxSec: 50, minLead: 4, blend: 8, fade: 4, entry: 'hook', firstEntry: 'hook' },
  energy: { label: 'Full Energy', desc: 'Peak-time, non-stop: only the hottest parts · 30–40 s per song · high-energy tracks first', playSec: 35, minSec: 30, maxSec: 40, minLead: 4, blend: 4, fade: 2, entry: 'hook', firstEntry: 'hook', energy: true },
  club: { label: 'Club Mix', desc: 'Long, silky 16-bar blends · ~2.5 min per song', playSec: 150, minLead: 16, blend: 16, fade: 4, entry: 'entry', firstEntry: 'start' },
  // Auto: the DJ decides. Every transition is rolled at random (see rollAuto): how long a song plays, how long the blend is,
  // where the next song comes in and what kind of transition it is, including vocal-over-music mashups.
  auto: { label: 'Auto', desc: 'The DJ decides: every mix is a surprise, with random blends, drops, echo-outs and vocal-over-music mashups · any song can come next', playSec: 45, minSec: 28, maxSec: 62, minLead: 4, blend: 8, fade: 4, entry: 'hook', firstEntry: 'hook', auto: true },
  full: { label: 'Full Songs', desc: 'Plays whole songs, blends each outro into the next intro', playSec: Infinity, minLead: 16, blend: 16, fade: 8, entry: 'entry', firstEntry: 'start' },
  // Custom: every number comes from the user's own settings (settings.custom), see customStyle below. The values here are only a safety net.
  custom: { label: 'Custom', desc: 'Your own vibe: set every part of the mix by hand', playSec: 45, minSec: 40, maxSec: 50, minLead: 4, blend: 8, fade: 4, entry: 'hook', firstEntry: 'hook', custom: true },
};

// a style entry, or a style object an Auto / Custom roll made up for one transition
export function styleOf(style) { return typeof style === 'string' ? STYLES[style] : style; }
// the style the settings ask for right now (use this, not STYLES[settings.style]: Custom is built from settings.custom)
export function resolveStyle(settings) { return settings.style === 'custom' ? customStyle(settings.custom) : STYLES[settings.style]; }

// ---------------------------------------------------------------- Auto: one random transition
// modes: blend = the normal beatmatched EQ blend · long = a 16-bar blend · drums = drums and hats only
// mashupIn = the NEW song's vocal band over the CURRENT song's bass/drums/highs, then the bass swaps
// mashupOut = the CURRENT song's vocal band over the NEW song's bass/drums/highs, then the vocal swaps
// cut-echo / cut-reverb / cut-filter = a drop (echo out, reverb wash, filter fade) into the next song
// (mashups use the 3-band isolator, not real stem separation: "vocal band" = the mids, where the singer sits)
export const AUTO_MODES = [['blend', 26], ['long', 6], ['drums', 5], ['mashupIn', 20], ['mashupOut', 16], ['cut-echo', 10], ['cut-reverb', 8], ['cut-filter', 5]];
export function weightedPick(table, rnd = Math.random) {
  let total = 0; for (const [, w] of table) total += w;
  let r = rnd() * total;
  for (const [v, w] of table) { if ((r -= w) < 0) return v; }
  return table[table.length - 1][0];
}
export function rollAuto(rnd = Math.random) {
  const mode = weightedPick(AUTO_MODES, rnd);
  const mash = mode === 'mashupIn' || mode === 'mashupOut';
  const L = mash ? (rnd() < 0.4 ? 16 : 8) : mode === 'long' ? 16 : mode === 'drums' ? 4 : weightedPick([[4, 2], [8, 5], [16, 2]], rnd);
  const playSec = 24 + Math.floor(rnd() * 56); // 24-79 s between swaps
  const spread = Math.max(6, Math.round(playSec * 0.25));
  const style = { auto: true, label: 'Auto', playSec, minSec: playSec - spread, maxSec: playSec + spread, minLead: 4, blend: L, fade: L >= 8 ? 4 : 2, entry: rnd() < 0.65 ? 'hook' : 'entry', firstEntry: 'hook' };
  return { mode, L, style };
}

// ---------------------------------------------------------------- Custom: the user's own vibe
// [min, max, step] of every slider. The engine only ever sees values that went through cleanCustom.
export const CUSTOM_RANGES = {
  minSec: [20, 290, 5], maxSec: [30, 300, 5], // seconds from one swap to the next
  blend: [4, 32, 4], fade: [1, 8, 1], vocal: [0, 40, 1], tempo: [0, 10, 1], // bars, bars, % of the new vocal heard before the swap (above 40 two singers would clash in the swap), % tempo gap
  build: [1, 4, 1], fxAmt: [30, 130, 5], wild: [0, 100, 5], // bars, %, % of songs picked as a surprise
  wBlend: [0, 100, 1], wDrums: [0, 100, 1], wMashIn: [0, 100, 1], wMashOut: [0, 100, 1], wEcho: [0, 100, 1], wReverb: [0, 100, 1], wFilter: [0, 100, 1],
};
export const CUSTOM_CHOICES = { entry: ['hook', 'entry', 'mix'], firstEntry: ['hook', 'start'], flow: ['down', 'natural', 'peak'] };
export const CUSTOM_GAP = 10; // the longest play time stays at least this far above the shortest, so there is always a phrase to leave on
// [setting, transition mode]: how often each kind of transition is used
export const CUSTOM_WEIGHTS = [['wBlend', 'blend'], ['wDrums', 'drums'], ['wMashIn', 'mashupIn'], ['wMashOut', 'mashupOut'], ['wEcho', 'cut-echo'], ['wReverb', 'cut-reverb'], ['wFilter', 'cut-filter']];

const CUSTOM_BASE = {
  whole: false, minSec: 40, maxSec: 50, randomLen: false, entry: 'hook', firstEntry: 'hook',
  blend: 8, vary: false, fade: 4, vocal: 16, tempo: 10, sweep: true, ride: true, tail: true,
  wBlend: 100, wDrums: 0, wMashIn: 0, wMashOut: 0, wEcho: 0, wReverb: 0, wFilter: 0,
  build: 2, fxAmt: 100, flow: 'natural', wild: 0,
};
// each built-in vibe as Custom settings: the starting points to tweak from
export const CUSTOM_PRESETS = {
  hooks: { ...CUSTOM_BASE },
  energy: { ...CUSTOM_BASE, minSec: 30, maxSec: 40, blend: 4, fade: 2, flow: 'peak' },
  club: { ...CUSTOM_BASE, minSec: 120, maxSec: 180, blend: 16, entry: 'entry', firstEntry: 'start' },
  full: { ...CUSTOM_BASE, whole: true, minSec: 120, maxSec: 180, blend: 16, fade: 8, tail: false, entry: 'entry', firstEntry: 'start' },
  auto: { ...CUSTOM_BASE, minSec: 25, maxSec: 80, randomLen: true, entry: 'mix', blend: 16, vary: true, wBlend: 32, wDrums: 5, wMashIn: 20, wMashOut: 16, wEcho: 10, wReverb: 8, wFilter: 5, wild: 100 },
};

// anything (saved settings, an older version, garbage) -> a complete, valid set of Custom settings
export function cleanCustom(raw) {
  const r = raw && typeof raw === 'object' ? raw : {}, c = {};
  for (const [k, d] of Object.entries(CUSTOM_BASE)) {
    const v = r[k];
    if (CUSTOM_RANGES[k]) {
      const [lo, hi, step] = CUSTOM_RANGES[k];
      c[k] = typeof v === 'number' && Number.isFinite(v) ? Math.max(lo, Math.min(hi, lo + Math.round((v - lo) / step) * step)) : d;
    } else if (CUSTOM_CHOICES[k]) c[k] = CUSTOM_CHOICES[k].includes(v) ? v : d;
    else c[k] = typeof v === 'boolean' ? v : d;
  }
  c.maxSec = Math.max(c.maxSec, c.minSec + CUSTOM_GAP);
  return c;
}

// how likely each kind of transition is: [[mode, weight]]. Echo and reverb need FX transitions; with nothing left it is a plain blend.
export function customModes(c, fx = true) {
  const t = CUSTOM_WEIGHTS.map(([k, mode]) => [mode, !fx && (mode === 'cut-echo' || mode === 'cut-reverb') ? 0 : c[k]]);
  return t.some(([, w]) => w > 0) ? t : [['blend', 1]];
}

// Custom settings -> a style object the planner and engine understand. Cached per settings object, so change settings.custom by replacing it.
const customCache = new WeakMap();
export function customStyle(raw) {
  let st = raw && typeof raw === 'object' ? customCache.get(raw) : null;
  if (st) return st;
  const c = cleanCustom(raw);
  st = {
    custom: true, label: 'Custom', c, key: JSON.stringify(c), minLead: 4, blend: c.blend, fade: c.fade, entry: c.entry === 'mix' ? 'hook' : c.entry, firstEntry: c.firstEntry,
    whole: c.whole, playSec: c.whole ? Infinity : (c.minSec + c.maxSec) / 2, energy: c.flow === 'peak', flow: c.flow, wild: c.wild / 100,
    maxTempo: c.tempo / 100, midIn: c.vocal / 100, sweep: c.sweep, ride: c.ride, tail: c.tail, build: c.build, fxAmt: c.fxAmt / 100,
  };
  if (!c.whole) { st.minSec = c.minSec; st.maxSec = c.maxSec; }
  if (raw && typeof raw === 'object') customCache.set(raw, st);
  return st;
}

// one Custom transition: like rollAuto, but only from what the user allows. Same shape: { mode, L, style }
export function rollCustom(base, fx = true, rnd = Math.random) {
  const c = base.c, modes = customModes(c, fx), mode = weightedPick(modes, rnd);
  let L = c.blend;
  if (c.vary) { const lens = [4, 8, 16, 24, 32].filter((n) => n <= c.blend); L = lens[Math.floor(rnd() * lens.length)]; }
  if (mode === 'mashupIn' || mode === 'mashupOut') L = Math.max(8, L); // a mashup needs room to be heard
  const style = { ...base, blend: L, cuts: modes.filter(([m, w]) => w > 0 && m.startsWith('cut-')).map(([m, w]) => [m.slice(4), w]) };
  if (c.entry === 'mix') style.entry = rnd() < 0.5 ? 'hook' : 'entry';
  if (c.randomLen && !c.whole) {
    // a new length for every song, with a little room around it to leave on a phrase, never outside the user's limits
    const t = c.minSec + rnd() * (c.maxSec - c.minSec), room = Math.max(CUSTOM_GAP / 2, t * 0.15);
    const lo = Math.max(c.minSec, Math.min(t - room, c.maxSec - CUSTOM_GAP)), hi = Math.min(c.maxSec, Math.max(t + room, c.minSec + CUSTOM_GAP));
    Object.assign(style, { playSec: t, minSec: lo, maxSec: hi });
  }
  return { mode, L, style };
}

// about how long a song has to play before a blend this long can finish (at 124 BPM: the tail of the last mix, then the blend)
export function customMinSec(c) { return Math.round((c.fade + c.blend + 2) * 240 / 124 + 4); }

export const MAX_TEMPO_DIFF = 0.10; // up to 10 % apart: both decks glide half-way (<=5 % each), slowly, like a DJ riding the pitch faders

// ---------------------------------------------------------------- bars & beats
export function barLen(a) { return 240 / a.bpm; }
export function barTime(a, b) {
  const n = a.barTimes.length - 1;
  if (b < 0) return a.barTimes[0] + b * barLen(a);
  if (b <= n) {
    const i = Math.floor(b), f = b - i;
    if (f === 0 || i >= n) return a.barTimes[Math.min(i, n)] + (i >= n ? (b - n) * barLen(a) : 0);
    return a.barTimes[i] * (1 - f) + a.barTimes[i + 1] * f;
  }
  return a.barTimes[n] + (b - n) * barLen(a);
}
export function beatTime(a, j) {
  const bs = a.beats, n = bs.length, P = 60 / a.bpm;
  if (j < 0) return bs[0] + j * P;
  if (j >= n - 1) return bs[n - 1] + (j - (n - 1)) * P;
  const i = Math.floor(j), f = j - i;
  return bs[i] * (1 - f) + bs[i + 1] * f;
}
export function barToBeat(a, b) { return a.downbeatPhase + 4 * b; }
export function barAtPos(a, pos) {
  const bt = a.barTimes;
  if (pos < bt[0]) return Math.floor((pos - bt[0]) / barLen(a));
  let lo = 0, hi = bt.length - 1;
  if (pos >= bt[hi]) return hi + Math.floor((pos - bt[hi]) / barLen(a));
  while (hi - lo > 1) { const m = (lo + hi) >> 1; if (bt[m] <= pos) lo = m; else hi = m; }
  return lo;
}
export function sectionAt(a, bar) { return a.sections.find((s) => bar >= s.start && bar < s.end) || null; }
export function isSectionStart(a, bar) { return a.sections.some((s) => s.start === bar); }

// ---------------------------------------------------------------- compatibility
export function tempoMatch(aBpm, bBpm, maxDiff = MAX_TEMPO_DIFF) {
  let best = null;
  for (const q of [1, 2, 0.5]) {
    const d = Math.log((bBpm * q) / aBpm);
    if (!best || Math.abs(d) < Math.abs(best.d) - 1e-9) best = { q, d, k: 1 / q };
  }
  best.ok = Math.abs(best.d) <= Math.log(1 + maxDiff);
  return best;
}
export function camelotOf(pc, mode) {
  const majPc = mode === 'major' ? pc : (pc + 3) % 12;
  return { num: (((majPc * 7) % 12) + 7) % 12 + 1, letter: mode === 'major' ? 'B' : 'A' };
}
export function camelotCompat(a, b) {
  const dn = (((b.num - a.num) % 12) + 12) % 12;
  const step = dn > 6 ? dn - 12 : dn;
  if (a.letter === b.letter) {
    if (step === 0) return 1;
    if (Math.abs(step) === 1) return 0.9;
    if (step === 2) return 0.6;
    if (dn === 7) return 0.45;
    if (Math.abs(step) === 2) return 0.4;
    return 0.12;
  }
  if (step === 0) return 0.85;
  if ((a.letter === 'A' && step === 1) || (a.letter === 'B' && step === -1)) return 0.55;
  if (Math.abs(step) === 1) return 0.45;
  return 0.1;
}
// semis = pitch shift applied to B relative to A (vinyl-style tempo change)
export function keyScore(kA, kB, semis = 0) {
  if (!kA || !kB) return 0.5;
  const r = Math.round(semis), frac = Math.abs(semis - r);
  const pcB = (((kB.pc + r) % 12) + 12) % 12;
  let s = camelotCompat(camelotOf(kA.pc, kA.mode), camelotOf(pcB, kB.mode));
  s *= 1 - 1.1 * frac; // detuned between keys sounds sour
  const conf = Math.min(kA.conf ?? 1, kB.conf ?? 1);
  if (conf < 0.2) s = Math.max(s, 0.55);
  return Math.max(0, s);
}
export function mixScore(a, b, settings) {
  const st = resolveStyle(settings) || STYLES.hooks;
  const tm = tempoMatch(a.bpm, b.bpm, st.maxTempo);
  const tempoS = tm.ok ? Math.exp(-((tm.d / 0.035) ** 2)) : 0;
  const semis = tm.ok ? 12 * Math.log2(Math.exp(-tm.d)) : 0;
  const keyS = settings.harmonic ? keyScore(a.key, b.key, semis) * (tm.ok ? 1 : 0.6) : 0.6;
  let energyS, total;
  if (st.energy) {
    // peak time: keep the floor at the top - anything at least as hot as now is perfect, low-energy songs drop to the back
    const target = Math.max(0.62, a.energy - 0.04);
    energyS = b.energy >= target ? 1 : 1 - Math.min(1, (target - b.energy) * 3);
    total = 0.36 * tempoS + (settings.harmonic ? 0.3 : 0.1) * keyS + 0.34 * energyS - (b.energy < 0.45 ? 0.25 : 0);
  } else {
    const target = st.flow === 'down' ? Math.max(0, a.energy - 0.06) : Math.min(1, a.energy + 0.03); // gentle upward energy arc (Custom can wind down instead)
    energyS = 1 - Math.min(1, Math.abs(b.energy - target) * 2.2);
    total = 0.42 * tempoS + (settings.harmonic ? 0.38 : 0.1) * keyS + 0.2 * energyS;
  }
  return { total, tempoS, keyS, energyS, tm, semis };
}

// shuffle picks at random among the songs that fit (nearly) as well as the best one
export const SHUFFLE_MARGIN = 0.1, SHUFFLE_TOP = 5;

// pick the next item. items: [{item, a, index, pinned}]
export function chooseNext(curA, cands, settings, rnd = Math.random) {
  if (!cands.length) return null;
  const pinned = cands.filter((c) => c.pinned);
  if (pinned.length) return pinned.sort((x, y) => (x.rank ?? x.index) - (y.rank ?? y.index))[0];
  const st = resolveStyle(settings) || STYLES.hooks;
  if (st.auto || (curA && st.wild > 0 && rnd() < st.wild)) {
    // Auto (and Custom's surprise picks): any song can come next. Songs that mix well with the current one are only a bit more likely, so there are
    // plenty of surprises, but also enough real blends and mashups
    if (!curA) return cands[Math.floor(rnd() * cands.length)];
    return weightedPick(cands.map((c) => [c, 0.35 + mixScore(curA, c.a, settings).total]), rnd);
  }
  if (!settings.smart || !curA) {
    if (settings.shuffle) return cands[Math.floor(Math.random() * cands.length)];
    return cands.sort((x, y) => x.index - y.index)[0];
  }
  // two-step look-ahead: also value how well the candidate leads on to the rest of the set,
  // so tempo/key outliers don't get stranded and force a hard cut later
  const pool = cands.length > 60 ? cands.slice().sort(() => Math.random() - 0.5).slice(0, 60) : cands;
  const bias = settings.shuffle ? 0 : 0.004; // without shuffle, prefer the order the songs were added in
  const scored = [];
  for (const c of cands) {
    let s = mixScore(curA, c.a, settings).total - c.index * bias + Math.random() * 0.03;
    if (cands.length > 2) {
      let ahead = 0;
      for (const d of pool) if (d !== c) ahead = Math.max(ahead, mixScore(c.a, d.a, settings).total);
      s += 0.35 * ahead;
    }
    scored.push({ c, s });
  }
  scored.sort((x, y) => y.s - x.s);
  if (!settings.shuffle) return scored[0].c;
  // shuffle: any of the few best-fitting songs, so the order changes every set but every mix still fits
  const good = scored.filter((x) => x.s >= scored[0].s - SHUFFLE_MARGIN).slice(0, SHUFFLE_TOP);
  return good[Math.floor(Math.random() * good.length)].c;
}

// where the incoming track should become "the" track (the swap / drop point)
export function entryBarFor(b, style, kind = 'blend') {
  const st = styleOf(style);
  const first = b.firstMusicBar;
  let e;
  if (st.entry === 'hook') e = b.hookBar;
  else if (kind === 'cut' && (style === 'full' || st.whole)) e = first;
  else e = b.entryBar <= first + 40 ? b.entryBar : b.hookBar;
  if (kind === 'blend' && e - first < 4) {
    const nxt = b.sections.map((s) => s.start).filter((s) => s >= first + 4 && s <= first + 16).sort((x, y) => x - y)[0];
    e = nxt ?? first + 8;
  }
  // leave enough song after the entry for a full play window (seconds, so slow songs work too)
  const room = st.maxSec ? Math.ceil((st.maxSec + 6) / barLen(b)) : 12;
  return Math.max(first, Math.min(e, b.lastMusicBar - room));
}

// choose the outgoing exit bar S (swap point). minBar = earliest legal bar.
// urgent: true = "mix now" (next phrase), 'skip' = next bar, any bar
export function chooseExitBar(a, style, startBar, minBar, needAfter, urgent = false) {
  const st = styleOf(style);
  const maxBar = Math.min(a.lastMusicBar + 1, a.nBars) - Math.max(1, Math.min(needAfter, 2));
  if (minBar > maxBar) return null;
  let target;
  if (urgent) target = minBar;
  else if (st.playSec === Infinity) target = a.lastMusicBar + 1 - needAfter;
  else target = barAtPos(a, barTime(a, startBar) + st.playSec);
  target = Math.max(minBar, Math.min(maxBar, target));
  // hard play-time window (Hook Party 40-50 s, Full Energy 30-40 s), measured swap to swap
  let wLo = -Infinity, wHi = Infinity;
  if (!urgent && st.minSec) {
    const t0 = barTime(a, startBar);
    const tLo = t0 + st.minSec - 0.5, tHi = t0 + st.maxSec + 0.5;
    let lo = barAtPos(a, tLo); if (barTime(a, lo) < tLo) lo++;
    const hi = barAtPos(a, tHi);
    if (Math.max(lo, minBar) <= Math.min(hi, maxBar)) { wLo = lo; wHi = hi; }
  }
  const pick = (strictGrid) => {
    let best = null, bestS = -Infinity;
    for (let c = Math.max(minBar, wLo); c <= Math.min(maxBar, wHi); c++) {
      const g = c - a.phraseOffset;
      const onGrid4 = ((g % 4) + 4) % 4 === 0;
      const sec = isSectionStart(a, c);
      if (strictGrid && urgent !== 'skip' && !onGrid4 && !sec) continue;
      let s = scoreExit(a, st, c, g, sec, target, urgent, needAfter);
      if (!onGrid4 && !sec) s -= 3;
      if (s > bestS) { bestS = s; best = c; }
    }
    return best;
  };
  return pick(true) ?? (wLo > -Infinity ? pick(false) : null);
}
function scoreExit(a, st, c, g, sec, target, urgent, needAfter) {
  let s = -Math.abs(c - target) * (urgent === 'skip' ? 12 : urgent ? 1.5 : st.playSec === Infinity ? 0.35 : 0.22); // skip: the very next bar
  if (sec) s += 2.5;
  if (((g % 8) + 8) % 8 === 0) s += 1.2;
  if (((g % 16) + 16) % 16 === 0) s += 0.6;
  const before = sectionAt(a, c - 1), after = sectionAt(a, c);
  if (before && after && before !== after) {
    if (after.energy < before.energy - 1.5) s += 1.2; // natural exit: energy drops
    if (before.label === 'hook' || before.label === 'chorus') s += 0.8; // leave right after a hook
  }
  if (c >= a.lastMusicBar - 1 && needAfter > 1) s -= 2;
  if (st.energy && a.intense) {
    // peak time: get out while it's still hot - before a breakdown, never in the middle of one
    const hotBefore = a.intense[c - 1] && a.intense[c - 2];
    if (hotBefore && !a.intense[c]) s += 2.2;
    if (!a.intense[c - 1] && !a.intense[c - 2]) s -= 1.5;
  }
  return s;
}
