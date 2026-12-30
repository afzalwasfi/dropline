// DropLine Custom vibe panel: builds the sliders and toggles from the lists below and keeps them in step with settings.custom.
// The limits, presets and clean-up live in planner.js (CUSTOM_*), next to the code that uses the values.
import { CUSTOM_RANGES, CUSTOM_GAP, CUSTOM_PRESETS, CUSTOM_WEIGHTS, STYLES, cleanCustom, customModes, customMinSec } from './planner.js';

const time = (s) => (s < 60 ? `${s} s` : `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`);
const bars = (n) => `${n} bar${n === 1 ? '' : 's'}`;
const pct = (n) => `${n}%`;
const MODE_NAMES = { wBlend: 'blends', wDrums: 'drums-only blends', wMashIn: 'new-vocal mashups', wMashOut: 'old-vocal mashups', wEcho: 'echo drops', wReverb: 'reverb drops', wFilter: 'filter drops' };

// slider: [key, label, format, help] · toggle: [key, label, help] · choice: [key, label, [[value, text]…]]
const GROUPS = [
  { id: 'length', title: 'Song length', open: true, sum: (c) => (c.whole ? 'Whole songs' : `${time(c.minSec)} – ${time(c.maxSec)}`), fields: [
    { toggle: ['whole', 'Play whole songs', 'blends each outro into the next song'] },
    { slider: ['minSec', 'Shortest', time], off: (c) => c.whole },
    { slider: ['maxSec', 'Longest', time], off: (c) => c.whole },
    { note: (c) => (!c.whole && customMinSec(c) > c.maxSec ? `${bars(c.blend)} of blending need about ${time(customMinSec(c))}, so some songs will play longer than this.` : '') },
    { toggle: ['randomLen', 'Random length', 'a new length for every song, inside those limits'], off: (c) => c.whole },
    { choice: ['entry', 'Bring songs in at', [['hook', 'The hook'], ['entry', 'Main beat'], ['mix', 'Either']]] },
    { choice: ['firstEntry', 'Open the set at', [['hook', 'The hook'], ['start', 'The start']]] },
  ] },
  { id: 'mix', title: 'Transitions', open: true, sum: topModes, fields: [
    { note: () => 'How often each kind is used. If two songs can’t be mixed that way, the DJ picks one that works.', plain: true },
    { weight: ['wBlend', 'Beatmatched blend'] },
    { weight: ['wDrums', 'Drums-only blend'] },
    { weight: ['wMashIn', 'Mashup: new vocal, old beat'] },
    { weight: ['wMashOut', 'Mashup: old vocal, new beat'] },
    { weight: ['wEcho', 'Echo out + drop'], fx: true },
    { weight: ['wReverb', 'Reverb wash + drop'], fx: true },
    { weight: ['wFilter', 'Filter fade + drop'] },
    { note: (c, fx) => (fx ? '' : 'Turn on FX transitions below to use echo and reverb.') },
  ] },
  { id: 'blend', title: 'Blending', sum: (c) => (c.vary ? `Up to ${bars(c.blend)}` : bars(c.blend)), fields: [
    { slider: ['blend', 'Blend length', bars] },
    { toggle: ['vary', 'Vary the length', 'a different blend length every time, up to this'] },
    { slider: ['fade', 'Fade-out', bars, 'how long the old song stays after the bass swap'] },
    { slider: ['vocal', 'New vocal before the swap', pct, 'higher lets the next singer in early'] },
    { slider: ['tempo', 'Biggest tempo change', (n) => (n ? pct(n) : 'none'), 'songs further apart than this drop in instead of blending'] },
    { toggle: ['sweep', 'Filter sweeps', 'opens the new song up, thins the old one out'] },
    { toggle: ['ride', 'Level matching', 'evens out loud and quiet songs at the swap'] },
  ] },
  { id: 'fx', title: 'Drops & effects', sum: (c, fx) => (fx ? `${bars(c.build)}, FX ${pct(c.fxAmt)}` : bars(c.build)), fields: [
    { slider: ['build', 'Build-up before a drop', bars] },
    { slider: ['fxAmt', 'Echo & reverb amount', pct], fx: true },
    { toggle: ['tail', 'Echo tail after blends', 'the old song echoes away'], fx: true },
    { note: (c, fx) => (fx ? '' : 'Turn on FX transitions below to use echo and reverb.') },
  ] },
  { id: 'next', title: 'Next song', sum: (c) => ({ down: 'Winding down', natural: 'Natural energy', peak: 'Peak energy' }[c.flow] + (c.wild ? `, ${pct(c.wild)} surprises` : '')), fields: [
    { choice: ['flow', 'Energy', [['down', 'Wind down'], ['natural', 'Natural'], ['peak', 'Peak']]] },
    { slider: ['wild', 'Surprise picks', pct, 'how often any song can come next, not just a good match'] },
  ] },
];
// settings that change which song comes next (the others keep the song that is already lined up)
export const PICK_KEYS = ['flow', 'wild', 'tempo'];

function shares(c, fx) {
  const by = Object.fromEntries(customModes(c, fx)), total = Object.values(by).reduce((a, w) => a + w, 0);
  return Object.fromEntries(CUSTOM_WEIGHTS.map(([k, mode]) => [k, Math.round(100 * (by[mode] || 0) / total)]));
}
function topModes(c, fx) {
  const s = Object.entries(shares(c, fx)).sort((a, b) => b[1] - a[1]).filter(([, v]) => v > 0), n = MODE_NAMES[s[0][0]];
  return s.length === 1 ? `Only ${n}` : `${s.length} kinds`;
}
// one line under the vibe buttons
export function describeCustom(raw, fx) {
  const c = cleanCustom(raw), s = Object.entries(shares(c, fx)).sort((a, b) => b[1] - a[1]);
  const len = c.whole ? 'Whole songs' : `${time(c.minSec)} – ${time(c.maxSec)} per song`;
  return `${len} · ${s[0][1] === 100 ? 'only' : 'mostly'} ${MODE_NAMES[s[0][0]]} · ${c.vary ? 'up to ' : ''}${c.blend}-bar blends`;
}

const el = (tag, cls, text) => { const n = document.createElement(tag); if (cls) n.className = cls; if (text) n.textContent = text; return n; };

// root: where to build · get() -> { custom, fx } · change(custom, keys): the user settled on new values (keys = what changed)
export function mountCustom(root, { get, change }) {
  const sync = []; // one function per control: (c, fx, share) => update it
  let undo = null, live = null; // live = values while a slider is being dragged
  const now = () => live || cleanCustom(get().custom);
  const set = (patch, settled) => {
    const before = cleanCustom(get().custom), c = cleanCustom({ ...now(), ...patch });
    // the two length sliders push each other along instead of blocking
    if ('maxSec' in patch && patch.maxSec < c.minSec + CUSTOM_GAP) { c.minSec = Math.max(CUSTOM_RANGES.minSec[0], patch.maxSec - CUSTOM_GAP); c.maxSec = Math.max(patch.maxSec, c.minSec + CUSTOM_GAP); }
    live = settled ? null : c;
    if (settled) {
      const keys = Object.keys(c).filter((k) => c[k] !== before[k]);
      if (keys.length) { undo = null; change(c, keys); }
    }
    render();
  };

  // ---- starting points
  const head = el('div', 'cu-head'); head.append(el('span', 'cu-t', 'Start from'));
  const undoBtn = el('button', 'cu-undo', 'Undo'); undoBtn.type = 'button'; undoBtn.hidden = true; head.append(undoBtn);
  const presets = el('div', 'cu-presets'); presets.setAttribute('role', 'group'); presets.setAttribute('aria-label', 'Start from a built-in vibe');
  const load = (next) => {
    const before = cleanCustom(get().custom);
    live = null; change({ ...next }, Object.keys(next).filter((k) => next[k] !== before[k])); render();
    return before;
  };
  for (const [id, preset] of Object.entries(CUSTOM_PRESETS)) {
    const b = el('button', '', STYLES[id].label); b.type = 'button';
    b.addEventListener('click', () => { if (b.getAttribute('aria-pressed') === 'true') return; const was = load(preset); undo = was; render(); });
    sync.push((c) => b.setAttribute('aria-pressed', String(Object.keys(preset).every((k) => preset[k] === c[k]))));
    presets.append(b);
  }
  undoBtn.addEventListener('click', () => { const u = undo; undo = null; if (u) load(u); presets.querySelector('button').focus(); });
  root.append(head, presets);

  // ---- controls
  const range = (f, key, label, help, show) => {
    const row = el('div', 'cu-row'), id = `cu-${key}`, l = el('label', '', label), out = el('span', 'cu-v'), i = el('input');
    const [min, max, step] = CUSTOM_RANGES[key];
    Object.assign(i, { type: 'range', id, min, max, step }); l.htmlFor = id; out.setAttribute('aria-hidden', 'true');
    row.append(l, out, i);
    if (help) { const h = el('small', '', help); h.id = `${id}-h`; i.setAttribute('aria-describedby', h.id); row.append(h); }
    i.addEventListener('input', () => set({ [key]: +i.value }, false));
    i.addEventListener('change', () => set({ [key]: +i.value }, true));
    sync.push((c, fx, share) => {
      const off = (f.fx && !fx) || !!(f.off && f.off(c)), text = off && f.fx ? 'off' : show(c[key], share);
      i.disabled = off; row.classList.toggle('off', off);
      if (+i.value !== c[key]) i.value = c[key];
      i.style.setProperty('--p', `${100 * (c[key] - min) / (max - min)}%`);
      out.textContent = text; i.setAttribute('aria-valuetext', f.weight ? `${text} of transitions` : text);
    });
    return row;
  };
  const build = (f) => {
    if (f.slider) { const [key, label, fmt, help] = f.slider; return range(f, key, label, help, fmt); }
    if (f.weight) { const [key, label] = f.weight; return range(f, key, label, '', (_, share) => pct(share[key])); }
    if (f.toggle) {
      const [key, label, help] = f.toggle, l = el('label', 'sw'), i = el('input'), ui = el('span', 'sw-ui'), t = el('span', 'sw-t', label);
      i.type = 'checkbox'; i.id = `cu-${key}`; ui.setAttribute('aria-hidden', 'true'); t.append(el('small', '', help)); l.append(i, ui, t);
      i.addEventListener('change', () => set({ [key]: i.checked }, true));
      sync.push((c, fx) => { i.checked = c[key]; i.disabled = (f.fx && !fx) || !!(f.off && f.off(c)); l.classList.toggle('off', i.disabled); });
      return l;
    }
    if (f.choice) {
      const [key, label, opts] = f.choice, fs = el('fieldset', 'cu-choice'), seg = el('div', 'cu-seg'); fs.append(el('legend', '', label), seg);
      for (const [v, text] of opts) {
        const l = el('label'), i = el('input'); Object.assign(i, { type: 'radio', name: `cu-${key}`, value: v }); l.append(i, el('span', '', text)); seg.append(l);
        i.addEventListener('change', () => set({ [key]: v }, true));
        sync.push((c) => { i.checked = c[key] === v; });
      }
      return fs;
    }
    const n = el('p', f.plain ? 'cu-note plain' : 'cu-note');
    sync.push((c, fx) => { const t = f.note(c, fx); n.hidden = !t; if (n.textContent !== t) n.textContent = t; });
    return n;
  };
  for (const g of GROUPS) {
    const d = el('details', 'cu-group'), s = el('summary'), v = el('span', 'cu-sum'), body = el('div', 'cu-body');
    d.open = !!g.open; d.dataset.group = g.id; s.append(el('span', 'cu-t', g.title), v); d.append(s, body);
    s.insertAdjacentHTML('beforeend', '<svg class="ic" aria-hidden="true"><use href="#i-chev"/></svg>');
    sync.push((c, fx) => { v.textContent = g.sum(c, fx); });
    body.append(...g.fields.map(build)); root.append(d);
  }
  function render() {
    const c = now(), fx = get().fx, share = shares(c, fx);
    for (const f of sync) f(c, fx, share);
    undoBtn.hidden = !undo;
  }
  render();
  return { render };
}
