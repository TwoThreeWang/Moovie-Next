// 线路检查和测速：详情页、播放页共用。规则和数值见 lib/linespeed.js。
//
// 三种测量，越靠前越准：
// - 实测：播放时边播边量的速度，按视频服务器记在本机，3 天内有效（recordSpeed）。
// - 检查：读播放清单，再打开中间一段视频、收到回应就断开。每条几 KB 到几十 KB，
//   看能不能播、视频实际放在哪台服务器上、服务器回应快不快（check）。
// - 试下：像播放一样同时下中间 3 段，最多 1.5 MB，量出倍速（probe）。什么时候试由页面决定。
//
// 这些请求都由浏览器直接发给资源站，不经过本站。记录只存在本机，不上报。
import * as idb from './idb.js';
import { userKey } from './api.js';
import { isMaster, pickVariant, analyze } from '../lib/m3u8.js';
import { parseMedia, middleSegments, mergeRecord, freshRatio, probeRatio, hostOf, CHECK_TTL, RECORD_TTL, PROBE_BYTES, PROBE_SEGMENTS } from '../lib/linespeed.js';

const PLAYLIST_TIMEOUT = 8000, HEAD_TIMEOUT = 8000, PROBE_TIMEOUT = 20000;
const BLOCK_TTL = 7 * 24 * 3600 * 1000; // 不让同时下、或者只能用系统播放器的服务器，记一周，之后再试
const MAP_TTL = 30 * 24 * 3600 * 1000;

// ---------- 本机记录 ----------
// { hosts: { 视频服务器: { r, at } }, map: { 清单所在服务器: { seg: 视频服务器, at } },
//   serial: { 视频服务器: 到期时间 }（不让同时下）, native: { 服务器: 到期时间 }（Safari 只能用系统播放器） }

let saveTimer = 0;
const empty = () => ({ hosts: {}, map: {}, serial: {}, native: {} });
// 离开页面时还没写进 IndexedDB 的记录，先同步写在这里（页面关闭时 IndexedDB 的写入可能被浏览器丢掉），下次打开再并回去
const PENDING_KEY = userKey('linespeed-pending');
function takePending() {
  try {
    const raw = localStorage.getItem(PENDING_KEY);
    localStorage.removeItem(PENDING_KEY);
    return raw ? JSON.parse(raw) : null;
  } catch { return null; }
}
const store = idb.get('kv', userKey('linespeed')).then((value) => ({ ...empty(), ...(value || {}) })).catch(empty);
let data = empty();
const recordsLoaded = store.then((value) => {
  data = value;
  const pending = takePending();
  if (pending?.records && pending.at > (data.savedAt || 0)) { data = { ...empty(), ...pending.records }; save(); }
  return pending;
});

function writeRecords() {
  saveTimer = 0;
  const now = Date.now();
  data.savedAt = now;
  for (const [host, record] of Object.entries(data.hosts)) if (now - record.at > RECORD_TTL) delete data.hosts[host];
  for (const [host, entry] of Object.entries(data.map)) if (now - entry.at > MAP_TTL) delete data.map[host];
  for (const name of ['serial', 'native']) for (const [host, until] of Object.entries(data[name])) if (until < now) delete data[name][host];
  idb.set('kv', userKey('linespeed'), data).catch(() => {});
}

/** 攒一会儿再写（播放时每 30 秒记一次，连着的几次合成一次写入）。离开页面前用 flush 立即写。 */
function save() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(writeRecords, 800);
}

/** 记住"这个清单地址的视频放在哪台服务器上"：下次不用读清单，就能查到这台服务器的速度。 */
export function noteHost(playlistUrl, segmentHost) {
  const from = hostOf(playlistUrl);
  if (!from || !segmentHost || data.map[from]?.seg === segmentHost) return;
  data.map[from] = { seg: segmentHost, at: Date.now() };
  save();
}

/** 记一次测量（实测或试下）。 */
export function recordSpeed(segmentHost, ratio, playlistUrl = '') {
  if (!segmentHost || !(ratio > 0)) return;
  data.hosts[segmentHost] = mergeRecord(data.hosts[segmentHost], ratio, Date.now());
  if (playlistUrl) noteHost(playlistUrl, segmentHost);
  save();
}

/** 视频服务器：检查过就用检查到的，否则用记下的对应关系，都没有就是清单所在的服务器。 */
export function segmentHostFor(url) {
  const checked = cachedCheck(url);
  if (checked?.host) return checked.host;
  const from = hostOf(url);
  return data.map[from]?.seg || from;
}

/** 一条线路已知的倍速（3 天内的实测或试下），不知道是 0。 */
export const ratioFor = (url) => freshRatio(data.hosts[segmentHostFor(url)], Date.now());

export const parallelAllowed = (host) => !(data.serial[host] > Date.now());
export function blockParallel(host) { if (host) { data.serial[host] = Date.now() + BLOCK_TTL; save(); } }
export const nativeOnly = (host) => data.native[host] > Date.now();
export function markNative(host) { if (host) { data.native[host] = Date.now() + BLOCK_TTL; save(); } }

// ---------- 检查 ----------
// 结果：{ url, at, status: 'ok' | 'dead' | 'unknown', reason, host（视频服务器）, ttfb（毫秒）, insecure }
// 内存里另外留着分片列表（segments、ads），试下时用，不写进本机存储。

const memory = new Map(); // url → 结果（含分片列表）
const running = new Map(); // url → Promise
const heads = new Map(); // 视频服务器 → { at, job }：同一台服务器 10 分钟内只碰一次
let saved = null;
const savedChecks = idb.get('cache', userKey('linecheck')).then((value) => { saved = value || {}; }).catch(() => { saved = {}; })
  .then(() => recordsLoaded).then((pending) => {
    // 上次离开时还没写进去的检查结果：按地址取新的那份
    let changed = false;
    for (const [url, item] of Object.entries(pending?.checks || {})) {
      if (!saved[url] || item.at > saved[url].at) { saved[url] = item; changed = true; }
    }
    if (changed) { clearTimeout(checkSaveTimer); checkSaveTimer = setTimeout(writeChecks, 800); }
  });
/** 本机记录读好以后才能用同步的查询（ratioFor、cachedCheck 等）。页面开头 await 一次就行。 */
export const ready = Promise.all([recordsLoaded, savedChecks]);
let checkSaveTimer = 0;

function writeChecks() {
  checkSaveTimer = 0;
  const now = Date.now();
  for (const [url, item] of Object.entries(saved)) if (now - item.at > CHECK_TTL) delete saved[url];
  idb.set('cache', userKey('linecheck'), saved).catch(() => {});
}

function persistCheck(result) {
  if (!saved || result.status === 'unknown') return;
  const { segments, ads, ...plain } = result;
  saved[result.url] = plain;
  clearTimeout(checkSaveTimer);
  checkSaveTimer = setTimeout(writeChecks, 800);
}

/**
 * 还没写进本机的记录立即写（离开页面、切到后台时调用）：页面关掉以后，攒着等写的定时器就不会再跑了。
 * 页面关闭时浏览器可能丢掉 IndexedDB 的写入，所以同时同步写一份到 localStorage，下次打开时并回去。
 */
export function flush() {
  if (!saveTimer && !checkSaveTimer) return;
  try { localStorage.setItem(PENDING_KEY, JSON.stringify({ at: Date.now(), records: data, checks: saved || {} })); } catch { /* 存不了就只靠 IndexedDB */ }
  if (saveTimer) { clearTimeout(saveTimer); writeRecords(); }
  if (checkSaveTimer) { clearTimeout(checkSaveTimer); writeChecks(); }
}

/** 10 分钟内的检查结果（没有就是 null）。 */
export function cachedCheck(url) {
  const now = Date.now();
  const fresh = (item) => (item && now - item.at < CHECK_TTL ? item : null);
  return fresh(memory.get(url)) ?? fresh(saved?.[url]);
}

const isAbort = (error) => error?.name === 'AbortError' && !error.timeout;

/** fetch 加超时：超时抛出带 timeout 标记的错误，外部 signal 取消时原样抛出 AbortError。 */
async function timedFetch(url, { signal, timeout, init = {} }) {
  const controller = new AbortController();
  let timedOut = false;
  const timer = setTimeout(() => { timedOut = true; controller.abort(); }, timeout);
  const onAbort = () => controller.abort();
  signal?.addEventListener('abort', onAbort, { once: true });
  try {
    return { response: await fetch(url, { credentials: 'omit', mode: 'cors', ...init, signal: controller.signal }), controller };
  } catch (error) {
    if (timedOut) throw Object.assign(new Error('超时'), { timeout: true });
    throw error;
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', onAbort);
  }
}

/** 网络错误怎么算：corsMatters 为 false（Safari 能退回系统播放器）时，跨域被拒不等于播不了。 */
function failure(error, corsMatters, what) {
  if (error?.timeout) return { status: 'dead', reason: `${what}超时` };
  if (error?.status) return { status: 'dead', reason: `${what}返回 HTTP ${error.status}` };
  return corsMatters ? { status: 'dead', reason: `${what}连不上，或者不允许网页播放` } : { status: 'unknown', reason: '' };
}

async function readPlaylist(url, signal) {
  const { response } = await timedFetch(url, { signal, timeout: PLAYLIST_TIMEOUT });
  if (!response.ok) { response.body?.cancel().catch(() => {}); throw Object.assign(new Error('HTTP'), { status: response.status }); }
  // 最多读 2 MB：没有扩展名的地址可能其实是整个视频文件，不能全下下来
  const reader = response.body.getReader();
  const chunks = [];
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value);
    size += value.length;
    if (size > 2e6) { reader.cancel().catch(() => {}); break; }
  }
  return { text: await new Blob(chunks).text(), url: response.url || url };
}

/** 打开一段视频，收到回应就断开：能不能连上、回应要多久。同一台服务器 10 分钟内只碰一次。 */
function head(url, host, signal) {
  const known = heads.get(host);
  if (!known || Date.now() - known.at > CHECK_TTL) {
    const job = (async () => {
      const started = performance.now();
      // 不用浏览器缓存：缓存里拿的回应快得不真实，会把这条线路排到最前面
      const { response } = await timedFetch(url, { signal, timeout: HEAD_TIMEOUT, init: { cache: 'no-store' } });
      const ttfb = performance.now() - started;
      response.body?.cancel().catch(() => {});
      if (!response.ok) throw Object.assign(new Error('HTTP'), { status: response.status });
      return Math.round(ttfb);
    })();
    const entry = { at: Date.now(), job };
    heads.set(host, entry);
    job.catch(() => { if (heads.get(host) === entry) heads.delete(host); }); // 失败的（包括被取消的）下次重新碰
  }
  return heads.get(host).job;
}

/**
 * 检查一条线路。segment 为 false 时只读清单（开播时用，几 KB）；之后再以 segment: true 调用会接着碰视频段。
 * 被 signal 取消时抛出 AbortError，不记结果。
 */
export function check(url, { signal, segment = true, corsMatters = true } = {}) {
  const cached = cachedCheck(url);
  if (cached && (cached.status !== 'ok' || cached.ttfb || !segment)) return Promise.resolve(cached);
  const key = url + (segment ? '' : '#playlist');
  if (!running.has(key)) {
    const job = runCheck(url, { signal, segment, corsMatters }).then((result) => {
      memory.set(url, result);
      persistCheck(result);
      return result;
    }).finally(() => running.delete(key));
    running.set(key, job);
  }
  return running.get(key);
}

async function runCheck(url, { signal, segment, corsMatters }) {
  const result = { url, at: Date.now(), status: 'unknown', reason: '', host: '', ttfb: 0, insecure: false };
  if (/^http:/i.test(url) && globalThis.location?.protocol === 'https:') return { ...result, status: 'dead', insecure: true, reason: 'HTTP 地址' };
  // MP4 直链：直接打开文件
  if (/\.mp4(\?|#|$)/i.test(url)) {
    result.host = hostOf(url);
    try { result.ttfb = await head(url, result.host, signal); result.status = 'ok'; } catch (error) {
      if (isAbort(error)) throw error;
      Object.assign(result, failure(error, corsMatters, '视频'));
    }
    return result;
  }
  let segments = memory.get(url)?.segments, ads = memory.get(url)?.ads ?? [];
  if (!segments) {
    let playlist;
    try {
      playlist = await readPlaylist(url, signal);
      if (isMaster(playlist.text)) {
        const variant = pickVariant(playlist.text, playlist.url);
        if (!variant) return { ...result, status: 'dead', reason: '清单里没有视频' };
        playlist = await readPlaylist(variant, signal);
      }
    } catch (error) {
      if (isAbort(error)) throw error;
      return { ...result, ...failure(error, corsMatters, '清单') };
    }
    if (!/^﻿?\s*#EXTM3U/.test(playlist.text)) return { ...result, status: 'dead', reason: '链接打开的不是视频（可能已经失效）' };
    segments = parseMedia(playlist.text, playlist.url);
    if (!segments.length) return { ...result, status: 'ok', host: hostOf(playlist.url), ttfb: -1 }; // BYTERANGE 等少见格式：不细查
    try { ads = (await analyze(playlist.text, playlist.url)).map(({ start, end }) => ({ start, end })); } catch { ads = []; }
  }
  const [pick] = middleSegments(segments, 1, ads);
  Object.assign(result, { status: 'ok', host: hostOf(pick.url), segments, ads });
  noteHost(url, result.host);
  if (!segment) return result;
  try {
    result.ttfb = await head(pick.url, result.host, signal);
  } catch (error) {
    if (isAbort(error)) throw error;
    Object.assign(result, failure(error, corsMatters, '视频服务器'));
  }
  return result;
}

// ---------- 试下 ----------

/**
 * 像播放一样同时下中间 3 段，最多 1.5 MB，返回倍速（测不出来是 0），并记下来。
 * 被 signal 取消时抛出 AbortError。
 */
export async function probe(url, { signal, corsMatters = true, budget = PROBE_BYTES } = {}) {
  let info = memory.get(url);
  if (!info?.segments) {
    info = await runCheck(url, { signal, segment: false, corsMatters });
    if (info.segments) memory.set(url, { ...info, ttfb: memory.get(url)?.ttfb || 0 });
  }
  if (info.status !== 'ok' || !info.segments?.length) return 0;
  const picks = middleSegments(info.segments, PROBE_SEGMENTS, info.ads);
  const controller = new AbortController();
  let stopped = '', total = 0;
  const stop = (why) => { stopped ||= why; controller.abort(); };
  const timer = setTimeout(() => stop('timeout'), PROBE_TIMEOUT);
  const onAbort = () => stop('cancel');
  signal?.addEventListener('abort', onAbort, { once: true });
  const parts = picks.map((s) => ({ duration: s.duration, bytes: 0, total: 0, complete: false }));
  const started = performance.now();
  let endedAt = 0;
  try {
    await Promise.all(picks.map(async (s, i) => {
      const response = await fetch(s.url, { credentials: 'omit', mode: 'cors', cache: 'no-store', signal: controller.signal }); // 不用缓存，量的是网速
      if (!response.ok) throw Object.assign(new Error('HTTP'), { status: response.status });
      parts[i].total = Number(response.headers.get('Content-Length')) || 0;
      const reader = response.body.getReader();
      for (;;) {
        const { done, value } = await reader.read();
        if (done) { parts[i].complete = true; break; }
        parts[i].bytes += value.length;
        total += value.length;
        if (total >= budget) { endedAt = performance.now(); stop('budget'); break; }
      }
    }));
  } catch (error) {
    if (stopped === 'cancel') throw Object.assign(new Error('取消'), { name: 'AbortError' });
    if (!stopped) { controller.abort(); return 0; } // 出错（被拒、断开）：这次测不出来
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', onAbort);
  }
  const ms = (endedAt || performance.now()) - started;
  const ratio = total > 50e3 ? probeRatio(parts, ms) : 0;
  if (ratio > 0) recordSpeed(info.host, ratio, url);
  return ratio;
}

// ---------- 工具 ----------

/** 同时最多跑 limit 个任务的队列。 */
export function queue(limit) {
  let active = 0;
  const waiting = [];
  const next = () => { active--; waiting.shift()?.(); };
  return (task) => new Promise((resolve, reject) => {
    const run = () => { active++; Promise.resolve().then(task).then(resolve, reject).finally(next); };
    if (active < limit) run(); else waiting.push(run);
  });
}

/** 苹果的 Safari（Mac、iPad、iPhone）：能用系统播放器播 HLS，视频服务器不允许跨域的线路也能播。 */
export function isAppleSafari() {
  return !!document.createElement('video').canPlayType('application/vnd.apple.mpegurl') && /^((?!chrome|chromium|android|edg).)*safari/i.test(navigator.userAgent);
}

/** 用户有没有开省流量（只有部分浏览器告诉网页）。开了就不主动试下。 */
export const saveData = () => !!navigator.connection?.saveData;

/** 列表重排时的移动动画：先记下每一行的位置，重排之后从原位置滑过去。rows 用 data-key 对应。 */
export function flip(container, mutate) {
  // 没有 data-key 的（提示文字、展开按钮）不参与，免得几个没 key 的互相对错位置
  const before = new Map([...container.children].filter((el) => el.dataset.key).map((el) => [el.dataset.key, el.getBoundingClientRect().top]));
  mutate();
  if (matchMedia('(prefers-reduced-motion: reduce)').matches) return;
  for (const el of container.children) {
    if (!el.dataset.key) continue;
    const top = before.get(el.dataset.key);
    if (top == null) continue;
    const delta = top - el.getBoundingClientRect().top;
    if (Math.abs(delta) < 1) continue;
    el.animate([{ transform: `translateY(${delta}px)` }, { transform: 'none' }], { duration: 260, easing: 'cubic-bezier(.2,.8,.2,1)' });
  }
}
