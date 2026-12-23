// 播放源引擎：订阅管理、查询、缓存。
//
// 订阅由后端统一读取和解析，播放源搜索、详情也由后端转发。开发用的本机地址直接读取。
// 播放链接不经过这里，由播放器直接加载。返回的内容一律当作不可信数据。
import * as idb from './idb.js';
import { userKey } from './api.js';
import { checkURL, searchURL, parseResponse, inspectResponse, parseSubscription } from '../lib/cms.js';
import { bestMatch, hiddenMatch, searchKeyword } from '../lib/match.js';

const QUERY_TIMEOUT = 8000; // 转发要多走一段路，给够时间
const SUBSCRIPTION_TTL = 6 * 3600 * 1000;
const RESULT_FRESH = 10 * 60 * 1000;   // 10 分钟内的结果直接用
export const PLAY_FRESH = 4 * 3600 * 1000; // 播放/切集复用最近 4 小时的已查结果
const RESULT_KEEP = 24 * 3600 * 1000;  // 更旧的先显示，同时在后台刷新
const COOLDOWN_FAILS = 3;              // 连续失败 3 次起触发熔断冷却
const COOLDOWN_BASE = 60 * 60 * 1000;  // 首次冷却 1 小时，之后指数退避到最多 6 小时
const COOLDOWN_MAX = 6 * 60 * 60 * 1000;
const PROBE_LIMIT = 2;                 // 全源冷却后，每次最多探测 2 个源

const FETCH_OPTIONS = { credentials: 'omit', referrerPolicy: 'no-referrer', mode: 'cors' };
const abortErr = () => new DOMException('已取消', 'AbortError');
const isOffline = (error) => globalThis.navigator?.onLine === false || !!error?.relayOffline;
export const healthKey = (source) => `${source?.key ?? ''}\0${String(source?.api ?? source?.url ?? '').trim()}`;

const isLocal = (target) => target.hostname === 'localhost' || target.hostname === '127.0.0.1';

/** 读取一个地址的文本：本机模拟源直接访问，其他的走本站转发。 */
function fetchText(url, { signal, timeout = QUERY_TIMEOUT, fresh = false } = {}) {
  if (signal?.aborted) return Promise.reject(abortErr());
  const target = new URL(url, globalThis.location?.href ?? 'https://moovie.test/');
  const local = isLocal(target);
  return local ? direct(target.href, { signal, timeout, fresh }) : relay(target.href, { signal, timeout, fresh });
}

/** 由本站服务器转发。要登录；对方超时、连不上、返回错误，分别对应 timeout / network / http。 */
async function relay(url, { signal, timeout, fresh = false, subscription = false }) {
  if (signal?.aborted) throw abortErr();
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new DOMException('timeout', 'TimeoutError')), timeout);
  const onAbort = () => controller.abort(signal.reason);
  signal?.addEventListener('abort', onAbort, { once: true });
  try {
    const params = new URLSearchParams({ url });
    if (fresh) params.set('fresh', '1');
    const endpoint = subscription ? '/api/subscription/read?' : '/api/relay?';
    const response = await fetch(endpoint + params, { credentials: 'same-origin', signal: controller.signal });
    if (response.ok) return subscription ? await response.json() : await response.text();
    if (subscription && response.status === 422) {
      const body = await response.json();
      throw Object.assign(new Error(body.error || '订阅里没有可用的源'), { code: 'subscription' });
    }
    const code = response.status === 504 ? 'timeout' : response.status === 502 || response.status === 401 || response.status === 403 ? 'network' : 'http';
    throw Object.assign(new Error('HTTP ' + response.status), { code, status: response.status });
  } catch (error) {
    if (error.code || signal?.aborted) throw error;
    const timedOut = controller.signal.aborted && controller.signal.reason?.name === 'TimeoutError';
    throw Object.assign(new Error(timedOut ? '超时' : '无法连接'), { code: timedOut ? 'timeout' : 'network', relayOffline: !timedOut });
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', onAbort);
  }
}

async function direct(url, { signal, timeout, fresh = false }) {
  if (signal?.aborted) throw abortErr();
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new DOMException('timeout', 'TimeoutError')), timeout);
  const onAbort = () => controller.abort(signal.reason);
  signal?.addEventListener('abort', onAbort, { once: true });
  try {
    const response = await fetch(url, { ...FETCH_OPTIONS, ...(fresh ? { cache: 'no-store' } : {}), signal: controller.signal });
    if (!response.ok) throw Object.assign(new Error('HTTP ' + response.status), { code: 'http', status: response.status });
    return await response.text();
  } catch (error) {
    if (error.code || signal?.aborted) throw error;
    const timedOut = controller.signal.aborted && controller.signal.reason?.name === 'TimeoutError';
    throw Object.assign(new Error(timedOut ? '超时' : '无法连接'), { code: timedOut ? 'timeout' : 'network' });
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', onAbort);
  }
}

// ---------- 订阅 ----------

/** 读取本地保存的订阅：{ url, sources, errors, fetchedAt } 或 null。 */
export const getSubscription = (keyOf = userKey) => idb.get('kv', keyOf('subscription'));

function subscriptionSig(list) {
  const text = list.map((s) => `${s.key}\0${s.api}`).sort().join('\n');
  let h1 = 2166136261, h2 = 0x9e3779b9;
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    h1 = Math.imul(h1 ^ c, 16777619);
    h2 = Math.imul(h2 ^ c, 2246822519);
  }
  return `${(h1 >>> 0).toString(36)}_${(h2 >>> 0).toString(36)}`;
}

async function readSourcesSnapshot({ bypassCooldown = false } = {}) {
  const subscription = await getSubscription();
  if (!subscription?.sources?.length) return { subscription, sources: [], allInCooldown: false };
  const health = (await idb.get('kv', userKey('health')).catch(() => null)) ?? {};
  const now = Date.now();
  const active = bypassCooldown ? [...subscription.sources] : subscription.sources.filter((s) => !(health[healthKey(s)]?.until > now));
  const allInCooldown = !bypassCooldown && active.length === 0;
  // 全部都在冷却时（如断网或上游集体波动恢复后）不能返回 0 个源，放行以便自动探测恢复。
  const list = active.length ? active : [...subscription.sources];
  const score = (source) => {
    const stats = health[healthKey(source)];
    if (!stats || stats.ok + stats.fail === 0) return 0.5;
    return stats.ok / (stats.ok + stats.fail) - Math.min(stats.ms, 4000) / 40000;
  };
  return {
    subscription,
    sources: list.sort((a, b) => score(b) - score(a)),
    allInCooldown,
  };
}

/** 当前可用的源，按最近的表现排序（成功率高、速度快的在前；默认跳过冷却中的失效源）。 */
export async function getSources({ bypassCooldown = false } = {}) {
  return (await readSourcesSnapshot({ bypassCooldown })).sources;
}

/**
 * 保存订阅地址并读取一次。返回订阅状态；地址不对或读取失败时抛错（error.message 可以直接给用户看）。
 */
export async function setSubscription(url, keyOf = userKey) {
  return saveSubscription(await readSubscription(url), keyOf);
}

/** 读取并校验候选订阅，不改动本机已经生效的配置。 */
export async function readSubscription(url) {
  const checked = checkURL(url, location.href);
  if (!checked.url) throw new Error('订阅地址不正确');
  return readCheckedSubscription(checked.url);
}

async function readCheckedSubscription(url, { fresh = false } = {}) {
  let parsed;
  try {
    parsed = isLocal(new URL(url))
      ? parseSubscription(await fetchText(url, { timeout: 8000, fresh }), url)
      : await relay(url, { timeout: 10000, fresh, subscription: true });
  } catch (error) {
    if (error.code === 'subscription') throw error;
    throw new Error(error.code === 'http' ? `读取订阅失败（${error.message}）` : error.code === 'timeout' ? '读取订阅失败：对方响应太慢' : '读取订阅失败：地址打不开');
  }
  const { sources, errors = [] } = parsed;
  if (!sources.length) throw new Error(errors[0] ?? '订阅里没有可用的源');
  return { url, sources, errors, fetchedAt: Date.now() };
}

/** 账号保存确认后，或同步账号配置时，才让候选配置在本机生效。 */
export async function saveSubscription(subscription, keyOf = userKey) {
  const subKey = keyOf('subscription'), healthStoreKey = keyOf('health');
  let previous;
  await idb.updateKV([subKey, healthStoreKey], (saved, health) => {
    previous = saved;
    const changes = { [subKey]: subscription };
    if (health) {
      const valid = new Set(subscription.sources.map(healthKey));
      const entries = Object.entries(health);
      const kept = entries.filter(([key]) => valid.has(key));
      if (kept.length !== entries.length) changes[healthStoreKey] = Object.fromEntries(kept);
    }
    return changes;
  });
  globalThis.dispatchEvent?.(new CustomEvent('moovie:subscription-change'));
  const alive = new Set(subscription.sources.map((s) => s.key));
  if (previous?.sources.some((s) => !alive.has(s.key))) {
    for (const { key, value } of await idb.entries('kv', keyOf('last:'))) {
      if (!alive.has(value?.source)) await idb.del('kv', key);
    }
  }
  return subscription;
}

/** 订阅超过 6 小时没更新时重新读取。失败时继续用旧的。 */
export async function refreshSubscription({ force = false } = {}) {
  const subscription = await getSubscription();
  if (!subscription) return null;
  if (!force && Date.now() - subscription.fetchedAt < SUBSCRIPTION_TTL) return subscription;
  try {
    const refreshed = await readCheckedSubscription(subscription.url, { fresh: force });
    const latest = await getSubscription();
    if (latest?.url !== subscription.url) return latest;
    return await saveSubscription(refreshed);
  } catch (error) {
    if (force) throw error;
    return subscription;
  }
}

/** 清除订阅和所有相关的本地缓存。 */
export async function clearSubscription(keyOf = userKey) {
  const changes = { [keyOf('subscription')]: undefined, [keyOf('health')]: undefined, [keyOf('probeOffset')]: undefined };
  await idb.updateKV([], () => changes);
  for (const { key } of await idb.entries('kv', keyOf('last:'))) await idb.del('kv', key);
  for (const prefix of ['m:', 'm2:']) for (const { key } of await idb.entries('cache', keyOf(prefix))) await idb.del('cache', key);
  globalThis.dispatchEvent?.(new CustomEvent('moovie:subscription-change'));
}

// ---------- 查询 ----------

function applyHealth(health, key, ok, ms, now) {
  const stats = health[key] ?? { ok: 0, fail: 0, ms: 0, streak: 0, until: 0 };
  if (ok) {
    stats.ms = stats.ok ? Math.round(stats.ms * 0.7 + ms * 0.3) : ms;
    stats.ok++;
    stats.streak = 0;
    stats.until = 0;
  } else {
    stats.fail++;
    stats.streak = (stats.streak || 0) + 1;
    if (stats.streak >= COOLDOWN_FAILS) {
      stats.until = now + Math.min(COOLDOWN_MAX, COOLDOWN_BASE * (2 ** (stats.streak - COOLDOWN_FAILS)));
    }
  }
  // 只看最近的表现：次数多了就整体减半
  if (stats.ok + stats.fail > 40) { stats.ok = Math.ceil(stats.ok / 2); stats.fail = Math.floor(stats.fail / 2); }
  health[key] = stats;
}

function recordHealthBatch(updates) {
  const subKey = userKey('subscription'), healthStoreKey = userKey('health');
  // 同一事务校验并落库，另一页的订阅变更不能插到两步之间。
  return idb.updateKV([subKey, healthStoreKey], (subscription, savedHealth) => {
    const valid = new Set(subscription?.sources.map(healthKey));
    const current = updates.filter(({ key }) => valid.has(key));
    if (!current.length) return;
    const health = savedHealth ?? {};
    const now = Date.now();
    for (const { key, ok, ms } of current) applyHealth(health, key, ok, ms, now);
    return { [healthStoreKey]: health };
  }).catch(() => { /* 存储失败不影响已拿到的查询结果 */ });
}

const recordHealth = (key, ok, ms) => recordHealthBatch([{ key, ok, ms }]);

const shouldPenalize = (error) => error?.status !== 429 && error?.status !== 401 && !isOffline(error);

function clearCooldown() {
  const key = userKey('health');
  return idb.updateKV([key], (health) => {
    if (!health) return;
    const cooled = Object.values(health).filter((stats) => stats?.until || stats?.streak);
    if (!cooled.length) return;
    for (const stats of cooled) { stats.until = 0; stats.streak = 0; }
    return { [key]: health };
  }).catch(() => {});
}

async function selectTargets(list, allInCooldown) {
  if (!allInCooldown || list.length <= PROBE_LIMIT) return { targets: list, rest: [] };
  const key = userKey('probeOffset');
  let start = 0;
  await idb.updateKV([key], (offset) => {
    start = (offset ?? 0) % list.length;
    return { [key]: (start + PROBE_LIMIT) % list.length };
  }).catch(() => {});
  const rotated = start ? [...list.slice(start), ...list.slice(0, start)] : list;
  return { targets: rotated.slice(0, PROBE_LIMIT), rest: rotated.slice(PROBE_LIMIT) };
}

async function commitBatchHealth(outcomes, probing = false) {
  const active = outcomes.filter((o) => !o.aborted);
  if (!active.length) return false;
  const okItems = active.filter((o) => o.ok);
  const failItems = active.filter((o) => !o.ok && shouldPenalize(o.error));

  if (okItems.length > 0) {
    await recordHealthBatch([
      ...okItems.map((o) => ({ key: healthKey(o.source), ok: true, ms: o.ms })),
      ...failItems.map((o) => ({ key: healthKey(o.source), ok: false, ms: 0 })),
    ]);
    return true;
  }

  // 批量查询全部失败（≥2 个源全报错，或全源冷却探测失败）：不累加单源失败计数，避免中转整体波动误伤全部源。
  if (failItems.length === 1 && !probing) await recordHealth(healthKey(failItems[0].source), false, 0);
  return false;
}

/**
 * 测试单个播放源地址：用关键词发一次搜索请求，返回连通耗时、原始格式和可播条目，不写入健康统计。
 * 地址格式不对时抛错；请求失败时抛出带 code 的错误（timeout / network / http）。
 */
export async function testSource(api, keyword, { signal } = {}) {
  const checked = checkURL(api);
  if (!checked.url) throw new Error('播放源地址格式不正确，请填写 http:// 或 https:// 开头的完整地址');
  const requestUrl = searchURL(checked.url, keyword);
  const started = performance.now();
  const text = await fetchText(requestUrl, { signal, fresh: true });
  const ms = Math.round(performance.now() - started);
  const parsed = inspectResponse(text);
  return { requestUrl, checked, ms, ...parsed, preview: String(text ?? '').slice(0, 800) };
}

/** 在一个源里搜索。返回 { items, ms }；失败时抛出带 code 的错误（timeout / network / http）。 */
export async function querySource(source, keyword, { signal, fresh = false, recordHealth: shouldRecord = true } = {}) {
  if (signal?.aborted) throw abortErr();
  const started = performance.now();
  try {
    const text = await fetchText(searchURL(source.api, keyword), { signal, fresh });
    const ms = Math.round(performance.now() - started);
    const items = parseResponse(text);
    if (shouldRecord) await recordHealth(healthKey(source), true, ms);
    return { items, ms };
  } catch (error) {
    if (shouldRecord && !signal?.aborted && shouldPenalize(error)) {
      await recordHealth(healthKey(source), false, 0);
    }
    throw error;
  }
}

/**
 * 在所有源里搜索一个关键词。每个源一有结果就调用 onResult({ source, items, ms, total })，不等其他源。
 */
export async function searchAll(keyword, onResult, { signal } = {}) {
  const { sources, allInCooldown } = await readSourcesSnapshot();
  if (!sources.length || signal?.aborted) return 0;
  const { targets, rest } = await selectTargets(sources, allInCooldown);
  let total = targets.length;

  const runBatch = (batch) => Promise.all(batch.map(async (source) => {
    try {
      const { items, ms } = await querySource(source, keyword, { signal, recordHealth: false });
      if (rest.length) total = sources.length;
      if (!signal?.aborted) onResult({ source, items, ms, total });
      return { source, ok: true, ms };
    } catch (error) {
      if (!signal?.aborted) onResult({ source, items: [], error, total });
      return { source, ok: false, error, aborted: !!signal?.aborted };
    }
  }));

  const outcomes = await runBatch(targets);
  if (await commitBatchHealth(outcomes, allInCooldown) && rest.length && !signal?.aborted) {
    await commitBatchHealth(await runBatch(rest));
    return sources.length;
  }
  return targets.length;
}

const ERROR_TEXT = { timeout: '超时', network: '无法连接', http: '接口出错' };
const sortEntries = (entries) => entries.sort((a, b) => (a.status === 'ok' ? 0 : 1) - (b.status === 'ok' ? 0 : 1) || a.ms - b.ms);
const mediaGens = new Map();

/**
 * 为一部作品找可播放的源。
 * 返回 { at, partial?, entries: [{ key, name, status, ms, item, message }] }，status 取 ok / none / error。
 * 支持增量持久化（未查完的跳过已完成的源），并在播放页模式下复用较新缓存或只刷新首选源。
 */
export async function findForMedia(media, { onUpdate, force = false, signal, freshMs = RESULT_FRESH, preferred = '', hasPlayable } = {}) {
  const cacheKey = userKey('m2:' + media.id);
  const gen = (mediaGens.get(cacheKey) ?? 0) + 1;
  mediaGens.set(cacheKey, gen);
  const isActive = () => mediaGens.get(cacheKey) === gen;
  const isCurrent = () => isActive() && !signal?.aborted;
  const emit = (res, meta) => { if (isCurrent()) onUpdate?.(res, meta); };

  if (force) await clearCooldown();
  if (!isCurrent()) return { at: Date.now(), partial: false, entries: [] };
  const { subscription, sources, allInCooldown } = await readSourcesSnapshot({ bypassCooldown: force });
  if (!isCurrent()) return { at: Date.now(), partial: false, entries: [] };
  if (!sources.length) {
    const empty = { at: Date.now(), partial: false, entries: [] };
    emit(empty, { done: true });
    return empty;
  }
  const subSig = subscriptionSig(subscription.sources);
  const subKeys = new Set(subscription.sources.map((s) => s.key));

  let cached = force ? null : await idb.get('cache', cacheKey).catch(() => null);
  if (!isCurrent()) return { at: Date.now(), partial: false, entries: [] };
  if (cached) {
    if (cached.subSig !== subSig) {
      cached = null;
    } else {
      const valid = (cached.entries ?? []).filter((e) => subKeys.has(e.key));
      cached = valid.length ? { ...cached, entries: valid } : null;
    }
  }

  const usable = (entries) => (hasPlayable ? hasPlayable(entries) : true);
  const age = cached ? Date.now() - cached.at : Infinity;
  const coversActive = cached ? sources.every((s) => cached.entries.some((e) => e.key === s.key)) : false;
  if (cached && age < freshMs) {
    const hasPref = preferred && cached.entries.some((e) => e.key === preferred);
    const prefOk = hasPref && usable(cached.entries.filter((e) => e.key === preferred));
    if ((!cached.partial && coversActive && usable(cached.entries)) || (hasPlayable && (prefOk || ((!preferred || hasPref) && coversActive && usable(cached.entries))))) {
      emit(cached, { done: true });
      return cached;
    }
  }
  if (cached && age < RESULT_KEEP) emit(cached, { done: false });

  const needFresh = force || !!(cached && hasPlayable && !usable(cached.entries));
  const keyword = searchKeyword(media);
  const queryOne = async (source) => {
    const entry = { key: source.key, name: source.name, status: 'none', ms: 0, item: null, message: '', hidden: '' };
    try {
      const { items, ms } = await querySource(source, keyword, { signal, fresh: needFresh, recordHealth: false });
      entry.ms = ms;
      const match = bestMatch(media, items);
      if (match) { entry.status = 'ok'; entry.item = match.item; }
      else entry.hidden = hiddenMatch(media, items); // 只有预告片或枪版：不能播，但告诉用户为什么
      return { entry, outcome: { source, ok: true, ms } };
    } catch (error) {
      entry.status = 'error';
      entry.message = ERROR_TEXT[error.code] ?? '出错';
      entry.transient = error.code === 'timeout' || error.code === 'network' || error.status === 429 || (error.status >= 500 && error.status < 600);
      return { entry, outcome: { source, ok: false, error, aborted: !!signal?.aborted } };
    }
  };
  const persist = (res) => {
    if (!isActive() || res.entries.every((e) => e.status === 'error')) return Promise.resolve();
    return idb.set('cache', cacheKey, { at: res.at, partial: res.partial, subSig, entries: [...res.entries] }).catch(() => {});
  };

  // 播放页在缓存还较新但缺少当前集或首选源尚未落库时，先只查首选源（1 次请求）。
  const prefSource = !allInCooldown && cached && age < freshMs && preferred ? sources.find((s) => s.key === preferred) : null;
  let prefEntry = null;
  if (prefSource && (!cached.entries.some((e) => e.key === preferred) || !usable(cached.entries))) {
    const { entry, outcome } = await queryOne(prefSource);
    if (!isCurrent()) return cached;
    prefEntry = entry;
    await commitBatchHealth([outcome]);
    // 只刷了首选源时保留其余旧结果的基准时间，避免把数小时前的旧缓存伪装成刚刚全量刷新。
    const merged = {
      at: cached.entries.every((e) => e.key === prefEntry.key) ? Date.now() : cached.at,
      partial: !!cached.partial,
      entries: sortEntries([...cached.entries.filter((e) => e.key !== prefEntry.key), prefEntry]),
    };
    await persist(merged);
    if (usable([prefEntry])) {
      emit(merged, { done: true });
      return merged;
    }
    cached = merged;
  }

  // 暂态失败（如限流、超时、网络错误）在续查时不算已完成，需重查；本轮已尝试过的首选源不再重复请求与计数。
  const isSettled = (e) => e.status !== 'error' || e.transient === false;
  // 全源冷却时共用完整源列表上的轮换位置，不能用各作品不同的续查子集。
  const resumePartial = !allInCooldown && cached?.partial && Date.now() - cached.at < RESULT_FRESH && usable(cached.entries);
  const seedEntries = resumePartial
    ? cached.entries.filter((e) => isSettled(e) || e.key === prefEntry?.key)
    : (prefEntry ? [prefEntry] : []);
  const result = {
    at: resumePartial ? cached.at : Date.now(),
    partial: true,
    entries: sortEntries([...seedEntries]),
  };
  const doneKeys = new Set(result.entries.map((e) => e.key));
  const pendingAll = sources.filter((s) => !doneKeys.has(s.key));
  if (!pendingAll.length) {
    result.partial = result.entries.some((e) => e.status === 'error' && e.transient !== false);
    await persist(result);
    emit(result, { done: true });
    return result;
  }

  const { targets, rest } = await selectTargets(pendingAll, allInCooldown);
  if (!isCurrent()) return result;
  let totalCount = targets.length;
  let saveTimer = 0, savedOnce = false, dirty = false, finished = 0;
  const scheduleSave = () => {
    dirty = true;
    if (!savedOnce) { savedOnce = true; dirty = false; persist(result); return; }
    if (saveTimer) return;
    saveTimer = setTimeout(() => {
      saveTimer = 0;
      if (dirty) { dirty = false; persist(result); }
    }, 200);
  };

  const runBatch = (batch) => Promise.all(batch.map(async (source) => {
    const { entry, outcome } = await queryOne(source);
    if (!isCurrent()) return outcome;
    if (outcome.ok && rest.length) totalCount = pendingAll.length;
    result.entries.push(entry);
    sortEntries(result.entries);
    finished++;
    if (finished < totalCount) scheduleSave();
    emit(result, { done: finished === totalCount });
    return outcome;
  }));

  const outcomes = await runBatch(targets);
  if (isActive() && await commitBatchHealth(outcomes, allInCooldown) && rest.length && isCurrent()) {
    const restOutcomes = await runBatch(rest);
    if (isActive()) await commitBatchHealth(restOutcomes);
  }
  clearTimeout(saveTimer);
  if (!isActive()) return result;
  if (signal?.aborted) {
    if (dirty) await persist(result);
    return result;
  }
  result.partial = result.entries.some((e) => e.status === 'error' && e.transient !== false);
  result.at = Date.now();
  await persist(result);
  return result;
}

// ---------- 上次用的源 ----------

/** 读取某部作品上次成功播放时用的源和线路。 */
export const getLast = (mediaKey) => idb.get('kv', userKey('last:' + mediaKey));

/** 记住这次成功播放用的源和线路。只存在本机。 */
export const setLast = (mediaKey, value) => idb.set('kv', userKey('last:' + mediaKey), value);
