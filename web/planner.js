// DropLine planner: musical maths (bars/beats), tempo & key compatibility,
// next-track selection and exit/entry point choice. Pure functions.

export const STYLES = {
  hooks: { label: 'Hook Party', desc: 'Drops into every hook, ~70 s per song, quick punchy mixes', playSec: 70, blend: 8, fade: 2, entry: 'hook', firstEntry: 'hook' },
  club: { label: 'Club Mix', desc: 'Long beatmatched blends, ~2.5 min per song', playSec: 150, blend: 16, fade: 4, entry: 'entry', firstEntry: 'start' },
  full: { label: 'Full Songs', desc: 'Plays whole songs, blends outro into intro', playSec: Infinity, blend: 16, fade: 8, entry: 'entry', firstEntry: 'start' },
};

export const MAX_TEMPO_DIFF = 0.08; // +/-8 % (shared between both decks -> <=4 % each)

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
export function tempoMatch(aBpm, bBpm) {
  let best = null;
  for (const q of [1, 2, 0.5]) {
    const d = Math.log((bBpm * q) / aBpm);
    if (!best || Math.abs(d) < Math.abs(best.d) - 1e-9) best = { q, d, k: 1 / q };
  }
  best.ok = Math.abs(best.d) <= Math.log(1 + MAX_TEMPO_DIFF);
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
  const tm = tempoMatch(a.bpm, b.bpm);
  const tempoS = tm.ok ? Math.exp(-((tm.d / 0.035) ** 2)) : 0;
  const semis = tm.ok ? 12 * Math.log2(Math.exp(-tm.d)) : 0;
  const keyS = settings.harmonic ? keyScore(a.key, b.key, semis) * (tm.ok ? 1 : 0.6) : 0.6;
  const target = Math.min(1, a.energy + 0.03);
  const energyS = 1 - Math.min(1, Math.abs(b.energy - target) * 2.2);
  return { total: 0.42 * tempoS + (settings.harmonic ? 0.38 : 0.1) * keyS + 0.2 * energyS, tempoS, keyS, energyS, tm, semis };
}

// pick the next item. items: [{item, a, index, pinned}]
export function chooseNext(curA, cands, settings) {
  if (!cands.length) return null;
  const pinned = cands.filter((c) => c.pinned);
  if (pinned.length) return pinned.sort((x, y) => x.index - y.index)[0];
  if (!settings.smart || !curA) return cands.sort((x, y) => x.index - y.index)[0];
  let best = null, bestS = -Infinity;
  for (const c of cands) {
    const s = mixScore(curA, c.a, settings).total - c.index * 0.004 + Math.random() * 0.04;
    if (s > bestS) { bestS = s; best = c; }
  }
  return best;
}

// where the incoming track should become "the" track (the swap / drop point)
export function entryBarFor(b, style, kind = 'blend') {
  const st = STYLES[style];
  const first = b.firstMusicBar;
  let e;
  if (st.entry === 'hook') e = b.hookBar;
  else if (kind === 'cut' && style === 'full') e = first;
  else e = b.entryBar <= first + 40 ? b.entryBar : b.hookBar;
  if (kind === 'blend' && e - first < 4) {
    const nxt = b.sections.map((s) => s.start).filter((s) => s >= first + 4 && s <= first + 16).sort((x, y) => x - y)[0];
    e = nxt ?? first + 8;
  }
  return Math.max(first, Math.min(e, b.lastMusicBar - (st.entry === 'hook' ? 24 : 12)));
}

// choose the outgoing exit bar S (swap point). minBar = earliest legal bar.
export function chooseExitBar(a, style, startBar, minBar, needAfter, urgent = false) {
  const st = STYLES[style];
  const maxBar = Math.min(a.lastMusicBar + 1, a.nBars) - Math.max(1, Math.min(needAfter, 2));
  if (minBar > maxBar) return null;
  let target;
  if (urgent) target = minBar;
  else if (st.playSec === Infinity) target = a.lastMusicBar + 1 - needAfter;
  else target = barAtPos(a, barTime(a, startBar) + st.playSec);
  target = Math.max(minBar, Math.min(maxBar, target));
  let best = null, bestS = -Infinity;
  for (let c = minBar; c <= maxBar; c++) {
    const g = c - a.phraseOffset;
    const onGrid4 = ((g % 4) + 4) % 4 === 0;
    const sec = isSectionStart(a, c);
    if (!onGrid4 && !sec) continue;
    let s = -Math.abs(c - target) * (urgent ? 1.5 : st.playSec === Infinity ? 0.35 : 0.22);
    if (sec) s += 2.5;
    if (((g % 8) + 8) % 8 === 0) s += 1.2;
    if (((g % 16) + 16) % 16 === 0) s += 0.6;
    const before = sectionAt(a, c - 1), after = sectionAt(a, c);
    if (before && after && before !== after) {
      if (after.energy < before.energy - 1.5) s += 1.2; // natural exit: energy drops
      if (before.label === 'hook' || before.label === 'chorus') s += 0.8; // leave right after a hook
    }
    if (c >= a.lastMusicBar - 1 && needAfter > 1) s -= 2;
    if (s > bestS) { bestS = s; best = c; }
  }
  return best;
}
