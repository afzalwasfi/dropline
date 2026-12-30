import { Engine } from './engine.js';
import { analyzeBytes, cacheGet, cachePut, ANALYSIS_VERSION } from './analysis.js';
import { STYLES, CUSTOM_PRESETS, chooseNext, barTime, mixScore, resolveStyle, cleanCustom } from './planner.js';
import { mountCustom, describeCustom, PICK_KEYS } from './custom.js';
import { PartyHost, PUBLIC_LISTEN_URL, normCode } from './party.js';
import { cleanName } from './chat.js';

// ---------------------------------------------------------------- state
const $ = (s, r = document) => r.querySelector(s);
const items = [];
let uidSeq = 1;
let engine = null;
const settings = Object.assign({ style: 'hooks', smart: true, shuffle: true, harmonic: true, fx: true, replay: true, volume: 0.9 }, JSON.parse(localStorage.getItem('dropline.settings') || '{}'));
if (!STYLES[settings.style]) settings.style = 'hooks'; // a saved style that no longer exists
if (settings.custom || settings.style === 'custom') settings.custom = cleanCustom(settings.custom); // Custom vibe: always replaced as a whole, never edited in place
const AUDIO_RE = /\.(mp3|m4a|aac|wav|flac|ogg|oga|opus|webm|aif|aiff|wma)$/i;

function saveSettings() { localStorage.setItem('dropline.settings', JSON.stringify(settings)); }
function saveQueue() {
  const yt = items.filter((i) => i.kind === 'yt' && i.status !== 'error').map((i) => ({ ytId: i.ytId, title: i.title, channel: i.channel, duration: i.duration }));
  localStorage.setItem('dropline.queue', JSON.stringify(yt));
}

// ---------------------------------------------------------------- helpers
const fmt = (s) => { if (!Number.isFinite(s) || s < 0) s = 0; const m = Math.floor(s / 60), x = Math.floor(s % 60); return `${m}:${String(x).padStart(2, '0')}`; };
const camelotColor = (k) => (k ? `hsl(${((k.num - 1) * 30 + 140) % 360} 85% 62%)` : '#444');
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
function cleanTitle(t) {
  return String(t || '').replace(/[\u{1D400}-\u{1D7FF}]/gu, (ch) => {
    const cp = ch.codePointAt(0);
    // mathematical bold/italic alphanumerics -> plain ascii
    const blocks = [[0x1D400, 'A'], [0x1D41A, 'a'], [0x1D434, 'A'], [0x1D44E, 'a'], [0x1D468, 'A'], [0x1D482, 'a'], [0x1D5A0, 'A'], [0x1D5BA, 'a'], [0x1D5D4, 'A'], [0x1D5EE, 'a']];
    for (const [base, a] of blocks) if (cp >= base && cp < base + 26) return String.fromCharCode(a.charCodeAt(0) + cp - base);
    return ch;
  }).replace(/\s*[|｜].*$/, '').replace(/\((official|full|lyric|lyrical|audio|video)[^)]*\)/gi, '').replace(/\[(official|full|lyric|audio|video)[^\]]*\]/gi, '').replace(/\s{2,}/g, ' ').trim() || t;
}
function log(msg, cls = '') {
  const el = document.createElement('div');
  el.className = 'le ' + cls;
  el.innerHTML = `<div class="lt">${new Date().toLocaleTimeString()}</div><div class="lm">${msg}</div>`;
  const l = $('#loglist'); l.prepend(el);
  while (l.children.length > 80) l.lastChild.remove();
}

// ---------------------------------------------------------------- adding music
function addItem(it) {
  it.uid = uidSeq++; it.status = it.status || 'queued'; it.played = false; it.pinned = false;
  items.push(it);
  return it;
}
function addFiles(files) {
  let n = 0;
  for (const f of files) {
    if (!AUDIO_RE.test(f.name) && !(f.type || '').startsWith('audio/')) continue;
    addItem({ kind: 'file', file: f, title: f.name.replace(/\.[^.]+$/, '').replace(/_/g, ' '), channel: 'Local file', key: `file:${f.name}:${f.size}:${f.lastModified}` });
    n++;
  }
  if (n) { log(`Added ${n} local file${n > 1 ? 's' : ''}`); renderQueue(); pump(); }
  return n;
}
async function collectEntries(dtItems) {
  const out = [];
  const walk = async (entry) => {
    if (!entry) return;
    if (entry.isFile) { out.push(await new Promise((res, rej) => entry.file(res, rej))); }
    else if (entry.isDirectory) {
      const reader = entry.createReader();
      let batch;
      do { batch = await new Promise((res) => reader.readEntries(res, () => res([]))); for (const e of batch) await walk(e); } while (batch.length);
    }
  };
  // grab every entry synchronously: the DataTransfer list dies after the first await
  const entries = [], loose = [];
  for (const it of dtItems) { const e = it.webkitGetAsEntry ? it.webkitGetAsEntry() : null; if (e) entries.push(e); else { const f = it.getAsFile(); if (f) loose.push(f); } }
  out.push(...loose);
  for (const e of entries) await walk(e);
  return out;
}
async function addLinks(text) {
  const lines = text.split(/\n+/).map((s) => s.trim()).filter(Boolean);
  const queries = [];
  for (const line of lines) {
    const urls = line.match(/https?:\/\/\S+/g);
    if (urls) queries.push(...urls); else queries.push(line);
  }
  if (!queries.length) return;
  $('#addHint').textContent = `Looking up ${queries.length} item${queries.length > 1 ? 's' : ''}…`;
  let added = 0;
  await Promise.all(queries.map(async (q) => {
    const ph = addItem({ kind: 'yt', title: q.length > 60 ? q.slice(0, 57) + '…' : q, channel: 'Resolving…', status: 'resolving' });
    renderQueue();
    try {
      const r = await fetch('/api/resolve?q=' + encodeURIComponent(q));
      const j = await r.json();
      if (!r.ok || j.error) throw new Error(j.error || r.statusText);
      const idx = items.indexOf(ph);
      items.splice(idx, 1);
      const fresh = [];
      for (const e of j.items) {
        if (items.some((i) => i.kind === 'yt' && i.ytId === e.id && !i.played)) continue;
        const it = { kind: 'yt', ytId: e.id, title: e.title, channel: e.channel, duration: e.duration, key: `yt:${e.id}` };
        it.uid = uidSeq++; it.status = 'queued'; it.played = false; it.pinned = false;
        fresh.push(it);
      }
      items.splice(idx, 0, ...fresh);
      added += fresh.length;
      if (!j.items.length) log(`Nothing found for “${esc(q)}”`, 'err');
    } catch (e) {
      ph.status = 'error'; ph.error = String(e.message || e); ph.channel = 'Could not load';
      log(`Couldn’t load “${esc(q)}”: ${esc(ph.error)}`, 'err');
    }
    renderQueue(); pump();
  }));
  $('#addHint').textContent = added ? `Added ${added} track${added > 1 ? 's' : ''}` : '';
  if (added) log(`Added ${added} track${added > 1 ? 's' : ''} from YouTube`);
  saveQueue();
}

// ---------------------------------------------------------------- download + analysis pipeline
let active = 0;
const MAX_ACTIVE = 2;
function pump() {
  while (active < MAX_ACTIVE) {
    const queued = items.filter((i) => i.status === 'queued' && !(i.retryAt > Date.now()));
    if (!queued.length) break;
    // shuffle: load songs in random order, so a long playlist isn't only ready from the top down
    // requests from the party jump the line; otherwise shuffle loads in random order
    const it = queued.find((i) => i.requestedBy) || (settings.shuffle ? queued[Math.floor(Math.random() * queued.length)] : queued[0]);
    active++;
    it.status = 'checking';
    processItem(it).finally(() => { active--; nudgeRequest(it); pump(); renderQueue(); });
  }
}
async function getBytes(it) {
  if (it.kind === 'file') return await it.file.arrayBuffer();
  const ac = new AbortController();
  const to = setTimeout(() => ac.abort(), 150000);
  let r;
  try { r = await fetch('/api/audio?id=' + encodeURIComponent(it.ytId), { signal: ac.signal }); }
  catch (e) { clearTimeout(to); throw new Error(e.name === 'AbortError' ? 'download timed out' : 'server not reachable'); }
  clearTimeout(to);
  if (!r.ok) { let m = r.statusText; try { m = (await r.json()).error || m; } catch { /* */ } throw new Error(m); }
  return await r.arrayBuffer();
}
async function processItem(it) {
  try {
    const cached = it.key ? await cacheGet(it.key) : null;
    if (cached) { it.a = cached; it.status = 'ready'; if (!it.duration) it.duration = cached.duration; renderQueue(); return; }
    it.status = it.kind === 'yt' ? 'downloading' : 'analyzing'; renderQueue();
    const bytes = await getBytes(it);
    it.status = 'analyzing'; renderQueue();
    const a = await analyzeBytes(bytes);
    it.a = a; it.status = 'ready';
    if (!it.duration) it.duration = a.duration;
    if (it.key) cachePut(it.key, a);
  } catch (e) {
    console.error(e);
    it.fails = (it.fails || 0) + 1; it.error = String(e.message || e);
    if (it.fails < 3) {
      it.status = 'queued'; it.retryAt = Date.now() + 5000 * 2 ** it.fails;
      setTimeout(pump, 5000 * 2 ** it.fails + 50);
    } else {
      it.status = 'error'; it.pinned = false;
      log(`Skipped “${esc(cleanTitle(it.title))}”: ${esc(it.error.slice(0, 140))}`, 'err');
      if (it.requestedBy && party) { party.say({ sys: true, text: `⚠ “${cleanTitle(it.title)}” (requested by ${it.requestedBy}) couldn't be loaded` }); it.requestedBy = null; }
    }
  }
  renderQueue();
}

// ---------------------------------------------------------------- engine hooks
const decodedCache = new Map(); // uid -> AudioBuffer (re-used when a planned mix is re-planned)
// speculative pick + decode of the most likely next song as soon as a track starts, so the next mix
// (or a Skip) never waits for decoding. pickNext keeps that choice while it's still valid.
let prefetch = null; // { after: item, pick: {item, a} }
function engineHooks() {
  const hooks = {
    pickNext(curItem) {
      if (prefetch && prefetch.after === curItem && curItem) {
        const it = prefetch.pick.item;
        const busy = new Set(engine.decks.map((d) => d.item).filter(Boolean));
        prefetch = null;
        if (it.status === 'ready' && !it.played && !busy.has(it) && !(it.retryAt > Date.now()) && it.avoidAfter !== curItem && !items.some((i) => i.pinned && i.status === 'ready' && !i.played && i !== it)) return { item: it, a: it.a };
      }
      return hooks.choose(curItem);
    },
    choose(curItem) {
      const busy = new Set(engine.decks.map((d) => d.item).filter(Boolean));
      let cands = items.map((item, index) => ({ item, a: item.a, index, pinned: item.pinned, rank: pinRank(item) }))
        .filter((c) => c.item.status === 'ready' && !c.item.played && c.item !== curItem && !busy.has(c.item) && !(c.item.retryAt > Date.now()) && !(curItem && c.item.avoidAfter === curItem));
      if (!cands.length && settings.replay) {
        const playable = items.filter((i) => i.a && i.status !== 'error' && i !== curItem && !busy.has(i));
        if (playable.length >= 1) {
          const recent = playable.filter((i) => i.played).sort((x, y) => (y.playedAt || 0) - (x.playedAt || 0)).slice(0, playable.length >= 4 ? 1 : 0); // only avoid an instant repeat of the last track
          for (const i of playable) if (!recent.includes(i)) { i.played = false; if (i.status === 'played') i.status = 'ready'; }
          cands = items.map((item, index) => ({ item, a: item.a, index, pinned: item.pinned }))
            .filter((c) => c.item.status === 'ready' && !c.item.played && c.item !== curItem && !busy.has(c.item));
          if (cands.length) log('Queue finished — starting a fresh pass through your set');
        }
      }
      const pick = chooseNext(curItem && curItem.a, cands, settings);
      return pick ? { item: pick.item, a: pick.item.a } : null;
    },
    shouldReplan(plan) {
      if (!settings.smart || resolveStyle(settings).auto || resolveStyle(settings).wild > 0 || plan.incoming.item.pinned || plan.outgoing.replanned) return false; // Auto picks at random: nothing to improve
      const cur = plan.outgoing;
      const busy = new Set(engine.decks.map((d) => d.item).filter(Boolean));
      const sc = (i) => mixScore(cur.a, i.a, settings).total - items.indexOf(i) * (settings.shuffle ? 0 : 0.004); // same scoring as chooseNext
      const planned = sc(plan.incoming.item);
      let best = -Infinity;
      for (const i of items) {
        if (i.status !== 'ready' || i.played || busy.has(i) || i === cur.item || !i.a) continue;
        if (settings.shuffle && plan.readyAtPlan && plan.readyAtPlan.has(i)) continue; // shuffle passed it over on purpose
        best = Math.max(best, sc(i));
      }
      if (best > planned + 0.12) { plan.outgoing.replanned = true; return true; }
      return false;
    },
    async loadBuffer(item) {
      if (decodedCache.has(item.uid)) return decodedCache.get(item.uid);
      const bytes = await getBytes(item);
      const buf = await engine.ctx.decodeAudioData(bytes);
      decodedCache.set(item.uid, buf);
      while (decodedCache.size > 3) decodedCache.delete(decodedCache.keys().next().value);
      return buf;
    },
    onEvent(type, d) {
      if (type === 'trackstart' || type === 'plan' || type === 'plancancel') setTimeout(pushPartyMeta, 0);
      if (type === 'trackstart') {
        const it = d.item;
        setTimeout(() => {
          if (!engine || !engine.cur || engine.cur.item !== it || (engine.plan && !engine.plan.swapped)) return;
          const pick = hooks.choose(it);
          if (!pick) return;
          prefetch = { after: it, pick };
          hooks.loadBuffer(pick.item).catch(() => {});
        }, 300);
        const amb = $('#ambient');
        if (it.ytId) { amb.style.backgroundImage = `url(https://i.ytimg.com/vi/${it.ytId}/hqdefault.jpg)`; amb.classList.add('on'); } else amb.classList.remove('on');
        it.status = 'playing'; it.pinned = false; it.requestedBy = null;
        if (d.prev) { d.prev.status = 'played'; d.prev.played = true; d.prev.playedAt = Date.now(); }
        log(`▶ <b>${esc(cleanTitle(it.title))}</b>` + (d.plan ? ` <span style="color:var(--dim)">· ${esc(d.plan.label)}</span>` : ''));
      } else if (type === 'loadslow') {
        log(`“${esc(cleanTitle(d.item.title))}” is taking long to download — trying again shortly`);
      } else if (type === 'trackend') {
        d.item.status = 'played'; d.item.played = true; d.item.playedAt = Date.now();
        decodedCache.delete(d.item.uid); // a finished song's decoded audio (~100 MB) is not needed again soon
      } else if (type === 'plan') {
        const p = d;
        p.readyAtPlan = new Set(items.filter((i) => i.status === 'ready' && i.a)); // shuffle: only songs ready later can re-plan
        const A = p.outgoing.a, B = p.incoming.a;
        log(`Planned: ${esc(cleanTitle(p.outgoing.item.title))} → <b>${esc(cleanTitle(p.incoming.item.title))}</b><br><span style="color:var(--dim)">${esc(p.label)} · ${A.key.camelot}→${B.key.camelot} · ${A.bpm.toFixed(1)}→${B.bpm.toFixed(1)} BPM</span>`);
        p.incoming.item.status = 'next';
      } else if (type === 'plancancel') {
        if (d.incoming.item.status === 'next') d.incoming.item.status = 'ready';
      } else if (type === 'better') {
        log('A better-matching track just finished analysing — re-planning the mix');
      } else if (type === 'loaderror') {
        const it = d.item; it.fails = (it.fails || 0) + 1; it.error = String(d.error && d.error.message || d.error);
        decodedCache.delete(it.uid);
        if (it.fails < 3) { it.status = 'ready'; it.retryAt = Date.now() + 8000 * it.fails; log(`Couldn’t load “${esc(cleanTitle(it.title))}” — will retry`, 'err'); }
        else { it.status = 'error'; log(`Couldn’t play “${esc(cleanTitle(it.title))}” — skipped`, 'err'); }
      }
      renderQueue();
    },
  };
  return hooks;
}

// ---------------------------------------------------------------- queue rendering
let qDirty = false;
function renderQueue() { if (!qDirty) { qDirty = true; requestAnimationFrame(doRenderQueue); } }
function doRenderQueue() {
  qDirty = false;
  const list = $('#qlist');
  const ready = items.filter((i) => i.a).length;
  $('#qCount').textContent = items.length ? `${items.length} · ${ready} ready` : '';
  if (!items.length) { list.innerHTML = '<div class="empty">Your set is empty. Add some music to get started.</div>'; return; }
  const cur = engine && engine.cur ? engine.cur.item : null;
  const statusChip = (i) => {
    const m = { resolving: ['busy', 'finding'], queued: ['', 'queued'], checking: ['busy', 'loading'], downloading: ['busy', 'downloading'], analyzing: ['busy', 'analyzing'], ready: ['ready', 'ready'], next: ['next', 'up next'], playing: ['playing', 'live'], played: ['', 'played'], error: ['error', 'error'] }[i.status] || ['', i.status];
    return `<span class="chip ${m[0]}" title="${esc(i.error || '')}">${m[1]}</span>`;
  };
  list.innerHTML = items.map((i) => {
    const a = i.a;
    const thumb = i.kind === 'yt' && i.ytId ? `style="background-image:url(https://i.ytimg.com/vi/${i.ytId}/mqdefault.jpg)"` : '';
    const meta = a ? `<span>${a.bpm.toFixed(0)} BPM</span><span class="kc" style="background:${camelotColor(a.key)}">${a.key.camelot}</span><span class="ebar" title="energy"><span style="width:${Math.round(a.energy * 100)}%"></span></span>` : '';
    let fit = '';
    if (a && cur && cur.a && i !== cur && !i.played && settings.smart) {
      const s = mixScore(cur.a, a, settings);
      fit = `<span title="match with current track">${Math.round(s.total * 100)}% match</span>`;
    }
    const cls = i === cur ? 'playing' : i.status === 'next' ? 'next' : i.played ? 'played' : i.status === 'error' ? 'error' : '';
    return `<div class="qi ${cls}" data-uid="${i.uid}">
      <div class="thumb" ${thumb}>${thumb ? '' : '<svg class="ic"><use href="#i-note"/></svg>'}</div>
      <div class="qmeta"><div class="qt" title="${esc(i.title)}">${esc(cleanTitle(i.title))}</div>
        <div class="qs">${statusChip(i)}${i.requestedBy && !i.played ? `<span class="chip req" title="requested by a listener">🎵 ${esc(i.requestedBy)}</span>` : ''}${meta}${fit}<span>${esc(i.channel || '')}</span></div></div>
      <div class="qdur">${i.duration ? fmt(i.duration) : ''}</div>
      <div class="qact"><button data-act="pin" class="${i.pinned ? 'pinned' : ''}" title="Play next" aria-label="Play next"><svg class="ic"><use href="#i-pin"/></svg></button><button data-act="del" title="Remove" aria-label="Remove"><svg class="ic"><use href="#i-x"/></svg></button></div>
    </div>`;
  }).join('');
}
$('#qlist').addEventListener('click', (e) => {
  const b = e.target.closest('button[data-act]'); if (!b) return;
  const uid = +b.closest('.qi').dataset.uid;
  const it = items.find((i) => i.uid === uid); if (!it) return;
  if (b.dataset.act === 'del') {
    if (engine && engine.decks.some((d) => d.item === it)) {
      if (engine.plan && engine.plan.incoming.item === it && engine.cancelPlan()) { /* removed from next */ }
      else { log('That track is on a deck right now'); return; }
    }
    items.splice(items.indexOf(it), 1);
  } else if (b.dataset.act === 'pin') {
    const was = it.pinned;
    for (const i of items) if (!i.requestedBy || i.played) i.pinned = false; // party requests keep their place in line
    it.pinned = !was;
    if (it.pinned && it.played) { it.played = false; if (it.status === 'played') it.status = 'ready'; }
    if (it.pinned && engine && engine.plan && engine.plan.incoming.item !== it) engine.replan();
  }
  saveQueue(); renderQueue();
});
$('#btnClear').addEventListener('click', () => {
  for (let i = items.length - 1; i >= 0; i--) if ((items[i].played || items[i].status === 'error') && !(engine && engine.decks.some((d) => d.item === items[i]))) items.splice(i, 1);
  saveQueue(); renderQueue();
});

// ---------------------------------------------------------------- controls
const btnPlay = $('#btnPlay');
btnPlay.addEventListener('click', togglePlay);
async function togglePlay() {
  if (!engine) {
    engine = new Engine(engineHooks());
    engine.settings = settings;
    engine.setVolume(settings.volume);
    await engine.start();
    log('DJ started');
  } else if (engine.running) { await engine.pause(); }
  else { await engine.resume(); }
  updateTransport();
}
function updateTransport() {
  const on = !!(engine && engine.running);
  const label = !engine ? 'Start' : on ? 'Pause' : 'Resume';
  if (btnPlay.dataset.label !== label) {
    btnPlay.dataset.label = label;
    btnPlay.innerHTML = `<svg class="ic"><use href="#i-${on ? 'pause' : 'play'}"/></svg><span>${label}</span>`;
    btnPlay.classList.toggle('on', on);
  }
}
// skip the playing song: drops into the next one within a bar or two (or finishes a running blend early)
function hasNextReady() {
  const cur = engine && engine.cur ? engine.cur.item : null;
  return items.some((i) => i !== cur && i.a && i.status !== 'error' && (!i.played || settings.replay));
}
$('#btnSkip').addEventListener('click', () => {
  if (!engine || !engine.cur) return;
  if (!hasNextReady()) { log('Nothing else is ready yet — add more music or wait for downloads'); return; }
  const r = engine.skip();
  const msg = { skipping: 'Skipping — dropping into the next song…', finishing: 'Skipping — finishing the mix early…', queued: 'Skipping this one as soon as the current mix ends', mixing: 'A drop is happening right now' }[r];
  if (msg) log(msg);
});
$('#btnReroll').addEventListener('click', () => {
  const p = engine && engine.plan;
  if (!p || p.swapped) return;
  const it = p.incoming.item, cur = p.outgoing.item;
  if (!engine.cancelPlan()) { log('Too late — this mix has already started'); return; }
  it.avoidAfter = cur;
  log(`Picking a different song than “${esc(cleanTitle(it.title))}”…`);
  renderQueue();
});
$('#btnMix').addEventListener('click', () => {
  if (!engine || !engine.cur) return;
  if (engine.mixNow()) log('Mixing into the next track at the next phrase…');
  else log('A transition is already in progress');
});
$('#vol').value = settings.volume;
$('#vol').addEventListener('input', (e) => { settings.volume = +e.target.value; saveSettings(); if (engine) engine.setVolume(settings.volume); });
document.addEventListener('keydown', (e) => {
  if (e.target.matches('textarea, input:not([type=range]), summary, .custom button')) return; // sliders keep the shortcuts: tweak, then S to hear it
  if (e.code === 'Space') { e.preventDefault(); togglePlay(); }
  if (e.key === 'n' || e.key === 'N') $('#btnMix').click();
  if (e.key === 's' || e.key === 'S') $('#btnSkip').click();
});
// Custom vibe panel. Values are saved at once; the planned mix is re-planned when the user pauses, so arrow keys don't re-plan on every press
let customTimer = 0, customPick = false;
const customUi = mountCustom($('#customPanel'), {
  get: () => ({ custom: settings.custom, fx: settings.fx }),
  change(c, keys) {
    settings.custom = c; saveSettings(); renderSettings(); renderQueue();
    customPick = customPick || keys.some((k) => PICK_KEYS.includes(k));
    clearTimeout(customTimer);
    customTimer = setTimeout(() => { const pick = customPick; customPick = false; if (settings.style === 'custom') replanCustom(pick); }, 350);
  },
});
function replanCustom(newSong) {
  const p = engine && engine.plan;
  if (!p || p.swapped) return;
  const next = p.incoming, after = p.outgoing.item;
  engine.replan();
  if (!engine.plan && !newSong) prefetch = { after, pick: { item: next.item, a: next.a } }; // same next song, mixed the new way
}
// style + toggles
function renderSettings() {
  for (const b of document.querySelectorAll('#styleSeg button')) { const on = b.dataset.style === settings.style; b.classList.toggle('on', on); b.setAttribute('aria-pressed', String(on)); }
  const custom = settings.style === 'custom', cb = $('#styleSeg [data-style="custom"]');
  $('#styleDesc').textContent = custom ? describeCustom(settings.custom, settings.fx) : STYLES[settings.style].desc;
  $('#customPanel').hidden = !custom; cb.setAttribute('aria-expanded', String(custom));
  if (custom) customUi.render();
  $('#optSmart').checked = settings.smart; $('#optShuffle').checked = settings.shuffle; $('#optHarmonic').checked = settings.harmonic; $('#optFx').checked = settings.fx; $('#optReplay').checked = settings.replay;
}
$('#styleSeg').addEventListener('click', (e) => {
  const b = e.target.closest('button'); if (!b) return;
  if (b.dataset.style === settings.style) return;
  if (b.dataset.style === 'custom' && !settings.custom) settings.custom = { ...CUSTOM_PRESETS[settings.style] }; // first time: start from the vibe that was on
  settings.style = b.dataset.style; saveSettings(); renderSettings();
  if (engine) engine.replan();
});
for (const [id, key] of [['#optSmart', 'smart'], ['#optShuffle', 'shuffle'], ['#optHarmonic', 'harmonic'], ['#optFx', 'fx'], ['#optReplay', 'replay']]) {
  $(id).addEventListener('change', (e) => { settings[key] = e.target.checked; saveSettings(); renderSettings(); if (engine && key !== 'replay') engine.replan(); renderQueue(); });
}
renderSettings();
// adding
$('#btnAdd').addEventListener('click', () => { const t = $('#links').value; $('#links').value = ''; addLinks(t); });
$('#links').addEventListener('keydown', (e) => { if (e.key === 'Enter' && (e.ctrlKey || !e.shiftKey) && !e.target.value.includes('\n')) { e.preventDefault(); $('#btnAdd').click(); } });
$('#fileIn').addEventListener('change', (e) => { addFiles(e.target.files); e.target.value = ''; });
const drop = $('#drop');
for (const ev of ['dragenter', 'dragover']) document.addEventListener(ev, (e) => { e.preventDefault(); drop.classList.add('over'); });
for (const ev of ['dragleave', 'drop']) document.addEventListener(ev, (e) => { if (ev === 'dragleave' && e.relatedTarget) return; drop.classList.remove('over'); });
document.addEventListener('drop', async (e) => {
  e.preventDefault();
  const dt = e.dataTransfer;
  const txt = dt.getData('text/uri-list') || dt.getData('text/plain');
  const fileItems = dt.items ? [...dt.items].filter((i) => i.kind === 'file') : [];
  if (fileItems.length) addFiles(await collectEntries(fileItems));
  else if (dt.files && dt.files.length) addFiles(dt.files);
  else if (txt) addLinks(txt);
});

// ---------------------------------------------------------------- visuals
const deckEls = [...document.querySelectorAll('.deck')].map((el) => ({
  el, role: $('[data-role]', el), title: $('[data-title]', el), sub: $('[data-sub]', el), bpm: $('[data-bpm]', el), pitch: $('[data-pitch]', el),
  key: $('[data-key]', el), art: $('[data-art]', el), time: $('[data-time]', el), remain: $('[data-remain]', el), wave: $('[data-wave]', el), ov: $('[data-overview]', el),
  knobs: Object.fromEntries([...el.querySelectorAll('.knob')].map((k) => [k.dataset.k, $('span', k)])), last: null,
}));
const COLORS = [{ low: '#ff2d95', mid: '#ff8ac4', high: '#ffffff' }, { low: '#19e3ff', mid: '#8ff1ff', high: '#ffffff' }];
function fitCanvas(c) {
  const dpr = Math.min(2, window.devicePixelRatio || 1);
  const w = Math.round(c.clientWidth * dpr), h = Math.round(c.clientHeight * dpr);
  if (c.width !== w || c.height !== h) { c.width = w; c.height = h; }
  return [w, h, dpr];
}
function drawWave(c, d, idx, pos, markers) {
  const [w, h, dpr] = fitCanvas(c);
  const g = c.getContext('2d');
  g.clearRect(0, 0, w, h);
  if (!d || !d.a) return;
  const a = d.a, wave = a.wave, fps = a.waveFps, nF = wave.length / 3;
  const span = 10; // seconds visible
  const mid = h / 2, col = COLORS[idx];
  // bars (beat grid)
  const t0 = pos - span / 2, t1 = pos + span / 2;
  const x = (t) => ((t - t0) / span) * w;
  g.lineWidth = 1;
  const beats = a.beats;
  for (let j = 0; j < beats.length; j++) {
    const bt = beats[j]; if (bt < t0) continue; if (bt > t1) break;
    const isBar = (j - a.downbeatPhase) % 4 === 0;
    g.strokeStyle = isBar ? '#ffffff38' : '#ffffff12';
    g.beginPath(); g.moveTo(Math.round(x(bt)) + 0.5, isBar ? 0 : h * 0.82); g.lineTo(Math.round(x(bt)) + 0.5, h); g.stroke();
  }
  // section starts
  g.font = `${10 * dpr}px Segoe UI, sans-serif`;
  for (const s of a.sections) {
    const st = a.barTimes[s.start]; if (st == null || st < t0 - 1 || st > t1) continue;
    g.fillStyle = s.label === 'hook' ? '#ffd24d' : '#ffffff55';
    g.fillRect(x(st), 0, 2 * dpr, h);
    g.fillText(s.label.toUpperCase(), x(st) + 4 * dpr, 12 * dpr);
  }
  // waveform
  const step = Math.max(1, Math.floor(dpr));
  for (let px = 0; px < w; px += step) {
    const t = t0 + (px / w) * span;
    const f = Math.floor(t * fps);
    if (f < 0 || f >= nF) continue;
    const lo = wave[f * 3] / 255, mi = wave[f * 3 + 1] / 255, hi = wave[f * 3 + 2] / 255;
    const past = t < pos;
    g.globalAlpha = past ? 0.45 : 1;
    let hh = lo * mid * 0.95; g.fillStyle = col.low; g.fillRect(px, mid - hh, step, hh * 2);
    hh = mi * mid * 0.7; g.fillStyle = col.mid; g.fillRect(px, mid - hh, step, hh * 2);
    hh = hi * mid * 0.45; g.fillStyle = col.high; g.fillRect(px, mid - hh, step, hh * 2);
  }
  g.globalAlpha = 1;
  // plan markers
  for (const m of markers) {
    if (m.t < t0 || m.t > t1) continue;
    g.fillStyle = m.color; g.fillRect(x(m.t) - dpr, 0, 2 * dpr, h);
    g.fillText(m.label, x(m.t) + 4 * dpr, h - 6 * dpr);
  }
  // playhead
  g.fillStyle = '#fff'; g.fillRect(w / 2 - dpr, 0, 2 * dpr, h);
}
function drawOverview(c, d, idx, pos, markers) {
  const [w, h, dpr] = fitCanvas(c);
  const g = c.getContext('2d');
  g.clearRect(0, 0, w, h);
  if (!d || !d.a) return;
  const a = d.a, dur = a.duration, wave = a.wave, nF = wave.length / 3, col = COLORS[idx];
  for (const s of a.sections) {
    const xs = (a.barTimes[s.start] / dur) * w, xe = ((a.barTimes[s.end] ?? dur) / dur) * w;
    g.fillStyle = s.label === 'hook' ? '#ffd24d22' : s.intense > 0.5 ? '#ffffff10' : '#00000000';
    g.fillRect(xs, 0, xe - xs, h);
  }
  const per = nF / w;
  g.fillStyle = col.low;
  for (let px = 0; px < w; px++) {
    let m = 0; const f0 = Math.floor(px * per), f1 = Math.min(nF, Math.floor((px + 1) * per));
    for (let f = f0; f < f1; f += 2) m = Math.max(m, wave[f * 3], wave[f * 3 + 1]);
    const hh = (m / 255) * h * 0.45;
    g.globalAlpha = px / w < pos / dur ? 0.35 : 0.9;
    g.fillRect(px, h / 2 - hh, 1, hh * 2);
  }
  g.globalAlpha = 1;
  const hk = a.barTimes[a.hookBar];
  if (hk != null) { g.fillStyle = '#ffd24d'; g.fillRect((hk / dur) * w, 0, 2 * dpr, h); }
  for (const m of markers) { g.fillStyle = m.color; g.fillRect((m.t / dur) * w - dpr, 0, 2 * dpr, h); }
  g.fillStyle = '#fff'; g.fillRect((pos / dur) * w - dpr, 0, 2 * dpr, h);
}
const viz = $('#viz');
let vizData = null;
function drawViz(now) {
  const [w, h, dpr] = fitCanvas(viz);
  const g = viz.getContext('2d');
  g.clearRect(0, 0, w, h);
  const cx = w / 2, cy = h / 2, R = Math.min(w, h) * 0.26;
  let bins;
  if (engine && engine.running) {
    if (!vizData) vizData = new Uint8Array(engine.analyser.frequencyBinCount);
    engine.analyser.getByteFrequencyData(vizData);
    bins = vizData;
  }
  const N = 96;
  let bass = 0;
  if (bins) { for (let i = 1; i < 8; i++) bass += bins[i]; bass /= 7 * 255; }
  const t = now / 1000;
  const pulse = 1 + bass * 0.18;
  // glow
  const grad = g.createRadialGradient(cx, cy, R * 0.2, cx, cy, R * 1.9);
  grad.addColorStop(0, `rgba(178,107,255,${0.25 + bass * 0.35})`); grad.addColorStop(1, 'rgba(0,0,0,0)');
  g.fillStyle = grad; g.fillRect(0, 0, w, h);
  for (let i = 0; i < N; i++) {
    const ang = (i / N) * Math.PI * 2 - Math.PI / 2 + t * 0.05;
    let v;
    if (bins) { const bi = Math.floor(Math.pow(i / N, 1.8) * bins.length * 0.55) + 1; v = bins[bi] / 255; }
    else v = 0.08 + 0.05 * Math.sin(t * 2 + i * 0.4);
    const len = R * 0.15 + v * R * 0.85;
    const r0 = R * pulse;
    const hue = 330 + (i / N) * 200;
    g.strokeStyle = `hsl(${hue % 360} 100% ${55 + v * 15}%)`;
    g.lineWidth = Math.max(2, (2 * Math.PI * r0) / N * 0.55);
    g.lineCap = 'round';
    g.beginPath();
    g.moveTo(cx + Math.cos(ang) * r0, cy + Math.sin(ang) * r0);
    g.lineTo(cx + Math.cos(ang) * (r0 + len), cy + Math.sin(ang) * (r0 + len));
    g.stroke();
  }
  g.beginPath(); g.arc(cx, cy, R * pulse * 0.92, 0, Math.PI * 2);
  g.fillStyle = '#0a0a12'; g.fill();
  g.lineWidth = 2 * dpr; g.strokeStyle = '#ffffff22'; g.stroke();
  // center text: master bpm / key
  const cur = engine && engine.cur;
  g.textAlign = 'center'; g.fillStyle = '#fff';
  if (cur) {
    const r = cur.deck.rateAt(engine.ctx.currentTime);
    g.font = `800 ${Math.round(R * 0.42)}px Segoe UI Variable Display, Segoe UI, sans-serif`;
    g.fillText((cur.a.bpm * r).toFixed(1), cx, cy + R * 0.08);
    g.font = `600 ${Math.round(R * 0.14)}px Segoe UI, sans-serif`;
    g.fillStyle = '#8b8aa8';
    g.fillText('BPM · ' + cur.a.key.camelot, cx, cy + R * 0.34);
  } else {
    g.font = `800 ${Math.round(R * 0.22)}px Segoe UI Variable Display, Segoe UI, sans-serif`;
    g.fillText('DROPLINE', cx, cy + R * 0.08);
  }
}

function frame(nowMs) {
  drawViz(nowMs);
  const now = engine ? engine.ctx.currentTime : 0;
  const plan = engine && engine.plan;
  let xf = 0.0, fa = 0, fb = 0;
  for (let i = 0; i < 2; i++) {
    const ui = deckEls[i];
    const d = engine ? engine.decks[i] : null;
    const has = d && d.item && d.a;
    const isLive = engine && engine.cur && engine.cur.deck === d;
    const isCue = plan && plan.inDeck === d && !plan.swapped;
    const isOut = plan && plan.outDeck === d && plan.swapped;
    ui.el.classList.toggle('live', !!isLive);
    ui.role.className = 'role ' + (isLive ? 'live' : isCue ? 'cue' : '');
    ui.role.textContent = isLive ? 'LIVE' : isCue ? (now >= plan.tS0 ? 'MIXING IN' : 'CUED') : isOut ? 'MIXING OUT' : has ? 'LOADED' : 'IDLE';
    if (ui.last !== (d && d.item)) {
      ui.last = d && d.item;
      ui.title.textContent = has ? cleanTitle(d.item.title) : '—';
      ui.sub.textContent = has ? (d.item.channel || '') : ' ';
      ui.key.textContent = has ? `${d.a.key.camelot} · ${d.a.key.name}` : '--';
      ui.key.style.color = has ? camelotColor(d.a.key) : '';
      const art = has && d.item.ytId ? `url(https://i.ytimg.com/vi/${d.item.ytId}/hqdefault.jpg)` : '';
      ui.art.style.backgroundImage = art; ui.art.classList.toggle('has', !!art);
    }
    let pos = 0;
    const markers = [];
    if (has) {
      pos = Math.max(0, d.posAt(now));
      const r = d.rateAt(now);
      ui.bpm.textContent = (d.a.bpm * r).toFixed(1);
      const pct = (r - 1) * 100;
      ui.pitch.textContent = Math.abs(pct) < 0.05 ? 'original tempo' : `${pct > 0 ? '+' : ''}${pct.toFixed(1)}% sync`;
      ui.time.textContent = fmt(pos);
      ui.remain.textContent = '-' + fmt(d.a.duration - pos);
      if (plan) {
        if (plan.outDeck === d && plan.S != null) {
          if (plan.kind === 'blend') markers.push({ t: barTime(d.a, plan.S - plan.L), label: 'MIX', color: '#19e3ff' });
          markers.push({ t: barTime(d.a, plan.S), label: 'OUT', color: '#ff5a6e' });
        }
        if (plan.inDeck === d) markers.push({ t: barTime(d.a, plan.E), label: 'DROP', color: '#3dffa8' });
      }
      const k = ui.knobs;
      k.low.style.height = Math.min(100, d.low.gain.value * 100) + '%';
      k.mid.style.height = Math.min(100, d.mid.gain.value * 100) + '%';
      k.high.style.height = Math.min(100, d.high.gain.value * 100) + '%';
      const hp = d.hpf.frequency.value, lp = d.lpf.frequency.value;
      const filt = Math.max(Math.log(hp / 10) / Math.log(100), Math.log(d.nyq / lp) / Math.log(80));
      k.filter.style.height = Math.min(100, Math.max(0, filt) * 100) + '%';
      k.fx.style.height = Math.min(100, Math.max(d.echoSend.gain.value, d.revSend.gain.value) * 120) + '%';
      k.vol.style.height = Math.min(100, d.fader.gain.value * 100) + '%';
      if (i === 0) fa = d.fader.gain.value; else fb = d.fader.gain.value;
    } else {
      ui.bpm.textContent = '--'; ui.pitch.textContent = ''; ui.time.textContent = '0:00'; ui.remain.textContent = '';
      for (const s of Object.values(ui.knobs)) s.style.height = '0%';
    }
    drawWave(ui.wave, has ? d : null, i, pos, markers);
    drawOverview(ui.ov, has ? d : null, i, pos, markers);
  }
  xf = fa + fb > 0.001 ? fb / (fa + fb) : (engine && engine.cur ? (engine.cur.deck === engine.decks[1] ? 1 : 0) : 0.5);
  $('#xfThumb').style.left = (xf * 100).toFixed(1) + '%';
  updateMixCard(now);
  requestAnimationFrame(frame);
}
let lastStatus = '', lastPhase = -2;
function updateMixCard(now) {
  let label = 'Waiting for music', detail = 'Drop files or paste YouTube links below', prog = 0, phase = -1, reroll = false;
  const readyCount = items.filter((i) => i.status === 'ready' || i.status === 'next').length;
  const working = items.filter((i) => ['checking', 'downloading', 'analyzing', 'resolving'].includes(i.status)).length;
  let status = !items.length ? 'Add music, then press Start' : !engine ? `${readyCount} track${readyCount === 1 ? '' : 's'} ready${working ? ` · preparing ${working} more` : ''} — press Start` : '';
  if (engine) {
    const p = engine.plan, cur = engine.cur;
    if (p) {
      const A = p.outgoing.a, B = p.incoming.a;
      label = p.label;
      const keys = `${A.key.camelot} → ${B.key.camelot}${Math.min(A.key.conf ?? 1, B.key.conf ?? 1) < 0.2 ? ' ? key uncertain' : p.keyScore >= 0.8 ? ' ✓ harmonic' : p.keyScore >= 0.5 ? ' ~ compatible' : ' ⚠ clash'}`;
      const bpms = p.kind === 'blend' ? `${(A.bpm * p.rOut).toFixed(1)} BPM locked` : `${A.bpm.toFixed(0)} → ${B.bpm.toFixed(0)} BPM`;
      if (now < p.tS0) { detail = `Next: ${cleanTitle(p.incoming.item.title)}<br>${keys} · ${bpms} · starts in ${fmt(p.tS0 - now)}`; prog = 0; phase = 0; reroll = now < p.firstEventTime - 0.5; }
      else if (now < p.tSw) { detail = `${p.kind === 'blend' ? 'Bass swap' : 'Drop'} in ${(p.tSw - now).toFixed(1)} s · ${keys}`; prog = (now - p.tS0) / Math.max(0.01, p.tEnd - p.tS0); phase = 1; }
      else { detail = `Now: ${cleanTitle(p.incoming.item.title)} · ${keys}`; prog = Math.min(1, (now - p.tS0) / Math.max(0.01, p.tEnd - p.tS0)); phase = now < p.tEnd ? 2 : 3; }
    } else if (cur) {
      label = 'Playing'; detail = engine.busy ? 'Preparing the next mix…' : readyCount ? 'Planning the next mix…' : working ? 'Downloading & analysing more tracks…' : 'Add more music to keep the party going';
    } else if (engine.running) { label = 'Starting…'; detail = readyCount ? 'Loading first track' : working ? 'Waiting for the first track to be analysed…' : 'Add some music'; }
    if (cur) status = `Now playing: ${cleanTitle(cur.item.title)}`;
    if (!engine.running) status = 'Paused';
    $('#masterBpm').textContent = cur ? (cur.a.bpm * cur.deck.rateAt(now)).toFixed(1) : '--';
  }
  if (status !== lastStatus) { $('#statusText').textContent = status; lastStatus = status; }
  $('#status').classList.toggle('live', !!(engine && engine.running && engine.cur));
  $('#mixLabel').textContent = label;
  if (phase !== lastPhase) {
    lastPhase = phase;
    for (const li of document.querySelectorAll('#mixPhases li')) { const k = +li.dataset.ph; li.classList.toggle('on', k === phase); li.classList.toggle('done', phase >= 0 && k < phase); }
  }
  $('#btnReroll').hidden = !reroll;
  $('#mixDetail').innerHTML = esc(detail).replace(/&lt;br&gt;/g, '<br>');
  $('#mixProg').style.width = (prog * 100).toFixed(1) + '%';
}
requestAnimationFrame(frame);
setInterval(() => { if (engine) renderQueue(); updateTransport(); }, 2000);

// ---------------------------------------------------------------- Listen Together (host)
let party = null;
const pm = $('#partyModal');
function partyMeta() {
  const cur = engine && engine.cur;
  if (!cur) return { title: 'Waiting for the first track…' };
  const p = engine.plan;
  return {
    title: cleanTitle(cur.item.title), channel: cur.item.channel || '', ytId: cur.item.ytId || null,
    bpm: +(cur.a.bpm * cur.deck.rateAt(engine.ctx.currentTime)).toFixed(1), key: cur.a.key.camelot, keyName: cur.a.key.name,
    next: p && !p.swapped ? cleanTitle(p.incoming.item.title) : null, mix: p && !p.swapped ? p.label : null,
  };
}
function pushPartyMeta() { if (party && party.code) party.setMeta(partyMeta()); }
function renderParty() {
  const live = !!(party && party.code && !party.closed);
  $('#partyIdle').hidden = live; $('#partyLive').hidden = !live;
  $('#chatPanel').hidden = !live;
  const b = $('#btnParty');
  b.classList.toggle('live', live);
  b.innerHTML = `<svg class="ic"><use href="#i-users"/></svg><span>${live ? `LIVE · ${party.count}` : 'Listen Together'}</span>`;
  if (live) {
    $('#partyCode').textContent = party.code;
    const local = /^(127\.0\.0\.1|localhost)$/.test(location.hostname) || location.protocol === 'file:';
    const base = local ? PUBLIC_LISTEN_URL : new URL('listen.html', location.href).href;
    $('#partyLink').value = `${base}#${party.code}`;
    $('#partyCount').textContent = party.count;
  }
}
function showPartyTab(t) {
  for (const b of pm.querySelectorAll('.ptabs button')) b.classList.toggle('on', b.dataset.t === t);
  for (const p of pm.querySelectorAll('.ppane')) p.hidden = p.dataset.p !== t;
}
$('#btnParty').addEventListener('click', () => { pm.hidden = false; renderParty(); });
$('#partyClose').addEventListener('click', () => { pm.hidden = true; });
pm.addEventListener('click', (e) => { if (e.target === pm) pm.hidden = true; });
pm.querySelector('.ptabs').addEventListener('click', (e) => { const b = e.target.closest('button'); if (b) showPartyTab(b.dataset.t); });
$('#partyStart').addEventListener('click', async () => {
  $('#partyErr').textContent = '';
  const btn = $('#partyStart'); btn.disabled = true; btn.textContent = 'Starting…';
  try {
    if (!engine) await togglePlay();
    party = new PartyHost(engine.getBroadcastStream(), () => renderParty(), {
      hostName: hostName(), allowRequests: $('#optRequests').checked,
      onChat: addChatLine, onRequest: addRequest, pendingRequests,
    });
    await party.start();
    pushPartyMeta();
    log(`👥 Listen Together started — code <b>${party.code}</b>`);
    resetChat();
  } catch (e) {
    party = null;
    $('#partyErr').textContent = 'Could not start: ' + (e && (e.message || e.type) || e) + '. Check your internet connection.';
  }
  btn.disabled = false; btn.textContent = 'Start a session';
  renderParty();
});
$('#partyStop').addEventListener('click', () => { if (party) { party.stop(); log('👥 Listen Together ended'); } party = null; renderParty(); });
$('#optRequests').checked = localStorage.getItem('dropline.allowRequests') !== '0';
$('#optRequests').addEventListener('change', (e) => { localStorage.setItem('dropline.allowRequests', e.target.checked ? '1' : '0'); if (party) party.setAllowRequests(e.target.checked); });
$('#partyCopy').addEventListener('click', async () => {
  const v = $('#partyLink').value;
  try { await navigator.clipboard.writeText(v); } catch { $('#partyLink').select(); document.execCommand('copy'); }
  $('#partyCopy').textContent = 'Copied!'; setTimeout(() => { $('#partyCopy').textContent = 'Copy link'; }, 1500);
});
function joinParty() {
  const code = normCode($('#joinCode').value);
  if (code.length !== 6) { $('#joinCode').focus(); return; }
  const url = `listen.html#${code}`;
  if (engine && engine.running) { const w = window.open(url, '_blank'); if (w) return; }
  location.href = url;
}
$('#joinGo').addEventListener('click', joinParty);
$('#joinCode').addEventListener('keydown', (e) => { if (e.key === 'Enter') joinParty(); });
setInterval(() => { if (party && party.code) pushPartyMeta(); }, 10000);
window.addEventListener('beforeunload', () => { if (party) party.stop(); });

// ---------------------------------------------------------------- Listen Together: chat + song requests (host side)
function hostName() { return cleanName(localStorage.getItem('dropline.name')) || 'Host'; }
const pinRank = (i) => (i.requestedBy ? i.requestedAt : -1); // the host's own "play next" beats requests, requests keep arrival order
const pendingRequests = () => items.filter((i) => i.requestedBy && !i.played && i.status !== 'error' && i.status !== 'playing').length;
// once a requested song is ready, a mix that was already planned with another song is re-planned so the request really is next
function nudgeRequest(it) {
  if (!it.requestedBy || it.status !== 'ready' || !items.includes(it) || !engine || !engine.plan || engine.plan.swapped || engine.plan.incoming.item === it) return;
  if (!items.some((i) => i.pinned && i.status === 'ready' && i.requestedBy && !i.played && pinRank(i) < pinRank(it))) engine.replan();
}
async function addRequest(q, from) {
  const r = await fetch('/api/resolve?mode=search&q=' + encodeURIComponent(q), { signal: AbortSignal.timeout ? AbortSignal.timeout(25000) : undefined });
  const j = await r.json();
  if (!r.ok || j.error) throw new Error(j.error || r.statusText);
  const e = j.items && j.items[0];
  if (!e) return { ok: false, msg: `Couldn’t find “${q}”` };
  const title = cleanTitle(e.title);
  let it = items.find((i) => i.kind === 'yt' && i.ytId === e.id);
  if (it && it.requestedBy && !it.played) return { ok: false, msg: `“${title}” is already in the request line` };
  if (it && (engine && engine.decks.some((d) => d.item === it))) return { ok: false, msg: `“${title}” is playing right now` };
  if (!it) { it = addItem({ kind: 'yt', ytId: e.id, title: e.title, channel: e.channel, duration: e.duration, key: `yt:${e.id}` }); }
  else if (it.played) { it.played = false; if (it.status === 'played') it.status = it.a ? 'ready' : 'queued'; }
  if (it.status === 'error') { it.status = 'queued'; it.fails = 0; it.retryAt = 0; } // a request is a fresh try for a song that failed before
  it.requestedBy = from; it.requestedAt = Date.now(); it.pinned = true;
  log(`🎵 <b>${esc(from)}</b> requested <b>${esc(title)}</b>`);
  saveQueue(); renderQueue(); pump(); nudgeRequest(it);
  return { ok: true, msg: `“${title}” is up next`, title };
}
const chatList = $('#chatList');
function resetChat() { chatList.textContent = ''; }
function addChatLine(m) {
  const d = document.createElement('div');
  d.className = 'cl' + (m.sys ? ' sys' : '') + (m.host ? ' host' : '');
  if (m.sys) d.textContent = m.text;
  else { const b = document.createElement('b'); b.textContent = m.name; d.append(b, ' ', document.createTextNode(m.text)); }
  const stick = chatList.scrollHeight - chatList.scrollTop - chatList.clientHeight < 40;
  chatList.append(d);
  while (chatList.children.length > 200) chatList.firstChild.remove();
  if (stick) chatList.scrollTop = chatList.scrollHeight;
}
$('#hostName').value = hostName();
$('#hostName').addEventListener('change', (e) => { const n = cleanName(e.target.value) || 'Host'; e.target.value = n; localStorage.setItem('dropline.name', n); if (party) party.setHostName(n); });
$('#chatForm').addEventListener('submit', (e) => { e.preventDefault(); const t = $('#chatInput').value; if (party && party.code && t.trim()) { party.hostSay(t); $('#chatInput').value = ''; } });

// ---------------------------------------------------------------- restore previous YouTube queue
try {
  const saved = JSON.parse(localStorage.getItem('dropline.queue') || '[]');
  for (const s of saved) addItem({ kind: 'yt', ytId: s.ytId, title: s.title, channel: s.channel, duration: s.duration, key: `yt:${s.ytId}` });
  if (saved.length) { log(`Restored ${saved.length} track${saved.length > 1 ? 's' : ''} from last session`); renderQueue(); pump(); }
} catch { /* ignore */ }
fetch('/api/health').then((r) => r.json()).then((j) => { if (!j.ytdlp) log('yt-dlp is not installed — YouTube links won’t work (run: pip install yt-dlp)', 'err'); }).catch(() => log('Server not reachable — start DropLine with “Start DropLine.bat”', 'err'));
window.__dropline = { items, get engine() { return engine; }, settings, ANALYSIS_VERSION };
