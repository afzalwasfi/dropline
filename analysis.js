// Main-thread side of analysis: decode -> 22.05 kHz mono (+ K-weighted copy) -> worker.
export const ANALYSIS_VERSION = 7;
const SR = 22050;

let worker = null;
let seq = 0;
const pending = new Map();
function getWorker() {
  if (worker) return worker;
  worker = new Worker('analyzer-worker.js');
  worker.onmessage = (e) => {
    const p = pending.get(e.data.id);
    if (!p) return;
    pending.delete(e.data.id);
    e.data.ok ? p.resolve(e.data.result) : p.reject(new Error(e.data.error));
  };
  worker.onerror = (e) => { for (const p of pending.values()) p.reject(new Error(e.message || 'worker crashed')); pending.clear(); worker = null; };
  return worker;
}

// Analysis jobs run strictly one at a time (memory friendly).
let chain = Promise.resolve();
export function analyzeBytes(arrayBuffer) {
  const job = chain.then(() => doAnalyze(arrayBuffer));
  chain = job.catch(() => {});
  return job;
}

async function doAnalyze(arrayBuffer) {
  const dec = new OfflineAudioContext(2, SR, SR);
  const buf = await dec.decodeAudioData(arrayBuffer);
  const len = Math.max(SR, buf.length);
  const off = new OfflineAudioContext(2, len, SR);
  const src = off.createBufferSource();
  src.buffer = buf;
  const down = off.createGain();
  down.channelCount = 1; down.channelCountMode = 'explicit'; down.channelInterpretation = 'speakers';
  const merger = off.createChannelMerger(2);
  src.connect(down);
  down.connect(merger, 0, 0);
  // K-weighting approximation (BS.1770): high-pass ~38 Hz + high-shelf +4 dB @ 1.5 kHz
  const hp = off.createBiquadFilter(); hp.type = 'highpass'; hp.frequency.value = 38; hp.Q.value = 0.5;
  const shelf = off.createBiquadFilter(); shelf.type = 'highshelf'; shelf.frequency.value = 1500; shelf.gain.value = 4;
  down.connect(hp); hp.connect(shelf); shelf.connect(merger, 0, 1);
  merger.connect(off.destination);
  src.start(0);
  const rendered = await off.startRendering();
  const mono = rendered.getChannelData(0).slice();
  const kw = rendered.getChannelData(1).slice();
  const id = ++seq;
  const w = getWorker();
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    w.postMessage({ id, mono, kw, sr: SR }, [mono.buffer, kw.buffer]);
  });
}

// ---------------------------------------------------------------- IndexedDB cache
let dbp = null;
function openDB() {
  if (dbp) return dbp;
  dbp = new Promise((res, rej) => {
    const r = indexedDB.open('dropline', 1);
    r.onupgradeneeded = () => { r.result.createObjectStore('analysis'); };
    r.onsuccess = () => res(r.result);
    r.onerror = () => rej(r.error);
  });
  return dbp;
}
export async function cacheGet(key) {
  try {
    const db = await openDB();
    return await new Promise((res) => {
      const r = db.transaction('analysis').objectStore('analysis').get(key);
      r.onsuccess = () => { const v = r.result; res(v && v.version === ANALYSIS_VERSION ? v : null); };
      r.onerror = () => res(null);
    });
  } catch { return null; }
}
export async function cachePut(key, val) {
  try {
    const db = await openDB();
    await new Promise((res) => {
      const t = db.transaction('analysis', 'readwrite');
      t.objectStore('analysis').put(val, key);
      t.oncomplete = res; t.onerror = res;
    });
  } catch { /* ignore */ }
}
