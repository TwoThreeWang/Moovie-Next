// 观看历史的同步。
//
// 有元数据的作品：进度按"作品 ID + 季 + 集"明文上报，不含任何源信息。
// 没有元数据的作品：私人观看记录按账号同步。
import * as idb from './idb.js';
import { api, userKey } from './api.js';
import { historyId, syncAccountData } from './account-data.js';

// ---------- 明文进度 ----------

/** 上报一条进度。失败时存在本地，下次再补。 */
export async function reportPosition(position, { keepalive = false } = {}) {
  const item = { ...position, at: Date.now() };
  try {
    const response = await api('/api/positions', { method: 'POST', json: { items: [item] }, keepalive });
    if (!response.ok && response.status >= 500) throw new Error('server');
  } catch {
    const pending = (await idb.get('kv', userKey('pendingPositions'))) ?? [];
    const key = (p) => `${p.media_id}:${p.season}:${p.episode}`;
    await idb.set('kv', userKey('pendingPositions'), [...pending.filter((p) => key(p) !== key(item)), item].slice(-100));
  }
}

/** 把之前没发出去的进度补发。 */
export async function flushPositions() {
  const pending = await idb.get('kv', userKey('pendingPositions'));
  if (!pending?.length) return;
  try {
    const response = await api('/api/positions', { method: 'POST', json: { items: pending } });
    if (response.ok || response.status < 500) await idb.del('kv', userKey('pendingPositions'));
  } catch { /* 下次再试 */ }
}

// ---------- 私人观看记录 ----------
// 本地每条记录：{ rid, data, version, dirty }。data 为 null 表示已删除。

const privateKey = (rid) => userKey('p:' + rid);

/** 计算一部作品的记录 ID。 */
export async function privateId(info) {
  return historyId(info);
}

/** 读取一条本地记录的内容；没有或已删除时返回 null。 */
export async function getPrivate(rid) {
  const record = await idb.get('private', privateKey(rid));
  if (record) return record.data ?? null;
  const alias = await idb.get('kv', userKey('history-alias:' + rid));
  return alias ? (await idb.get('private', privateKey(alias)))?.data ?? null : null;
}

/** 列出本地的私人观看记录，最近看的在前。 */
export async function listPrivate() {
  const records = await idb.entries('private', userKey('p:'));
  return records.map((r) => r.value).filter((r) => r.data).map((r) => ({ rid: r.rid, ...r.data })).sort((a, b) => b.at - a.at);
}

/** 保存一条记录（data 为 null 表示删除），并尝试上传。 */
export async function savePrivate(rid, data, { keepalive = false } = {}) {
  const old = await idb.get('private', privateKey(rid));
  const canonical = data ? await historyId(data) : (await idb.get('kv', userKey('history-alias:' + rid))) || (old?.data ? await historyId(old.data) : rid);
  const existing = await idb.get('private', privateKey(canonical));
  const record = { rid: canonical, data, version: existing?.managed ? existing.version : 0, dirty: true, managed: true, ...(canonical !== rid ? { legacyRID: rid } : {}) };
  if (canonical !== rid) {
    await idb.set('kv',userKey('history-alias:' + rid), canonical);
    await idb.del('private',privateKey(rid));
  }
  rid = canonical;
  await idb.set('private', privateKey(rid), record);
  await push(record, { keepalive });
}

async function push(record, { keepalive = false, retry = true } = {}) {
  const data = record.data;
  let response;
  try {
    response = await api('/api/account-data/history/' + record.rid, { method: 'PUT', json: { data, base: record.version }, keepalive });
  } catch { return; } // 离线：保持 dirty，下次同步再传
  if (response.ok) {
    const { version } = await response.json();
    await idb.set('private', privateKey(record.rid), { ...record, version, dirty: false });
    return;
  }
  if (response.status !== 409) return;
  // 另一台设备改过这条记录：比较两边的播放时间，保留较新的。
  const { current } = await response.json();
  const remote = current?.data ?? null;
  const remoteAt = remote?.at ?? 0, localAt = record.data?.at ?? Date.now();
  if (current && remoteAt > localAt) {
    await idb.set('private', privateKey(record.rid), { rid: record.rid, data: remote, version: current.version, dirty: false, managed: true });
  } else if (retry) {
    await push({ ...record, version: current?.version ?? 0 }, { keepalive, retry: false });
  }
}

/** 和服务器同步私人观看记录：先拉取别的设备的改动，再上传本地没传的。返回是否有变化。 */
export async function syncPrivate() {
  await syncAccountData();
  let changed = false;
  const old = (await idb.entries('private', userKey('p:'))).filter(({value}) => !value.managed);
  if (old.length) {
    const response = await api('/api/account-data/history/legacy-ids', {cache:'no-store'});
    if (!response.ok) throw new Error('旧观看记录对应关系读取失败。');
    const aliases = await response.json();
    for (const { key, value } of old) {
      const alias = aliases[value.rid];
      // A legacy tombstone has no title from which to derive its new ID.
      if (alias === value.rid && !value.dirty) { await idb.del('private', key); changed = true; continue; }
      const rid = alias && alias !== value.rid ? alias : value.data ? await historyId(value.data) : value.rid;
      if (value.rid !== rid) await idb.set('kv', userKey('history-alias:' + value.rid), rid);
      const existing = await idb.get('private', privateKey(rid));
      const newer = value.dirty && (!value.data || (value.data.at ?? 0) >= (existing?.data?.at ?? 0));
      if (!existing?.managed || newer) {
        await idb.set('private', privateKey(rid), { ...value, rid, version: existing?.managed ? existing.version : 0,
          dirty: value.dirty || !alias, managed: true });
      }
      if (rid !== value.rid) await idb.del('private', key);
      changed = true;
    }
  }
  let since = (await idb.get('kv', userKey('accountHistoryVersion'))) ?? 0;
  for (let page = 0; page < 10; page++) {
    let payload;
    try {
      const response = await api('/api/account-data/history?since=' + since);
      if (!response.ok) break;
      payload = await response.json();
    } catch { break; }
    for (const item of payload.items) {
      const local = await idb.get('private', privateKey(item.rid));
      if (local && local.version >= item.version) continue;
      const data = item.data ?? null;
      if (local?.dirty && (local.data?.at ?? 0) >= (data?.at ?? 0)) {
        await idb.set('private', privateKey(item.rid), { ...local, version: item.version }); // 本地更新，稍后上传
      } else {
        await idb.set('private', privateKey(item.rid), { rid: item.rid, data, version: item.version, dirty: false, managed: true });
        changed = true;
      }
    }
    since = payload.version;
    if (payload.items.length < 500) break;
  }
  await idb.set('kv', userKey('accountHistoryVersion'), since);
  for (const { value } of await idb.entries('private', userKey('p:'))) if (value.dirty) await push(value);
  return changed;
}

/**
 * 作品库后来收录了这部作品：把私人记录转成普通的进度记录，然后删除私人记录。
 * 每天最多检查一次。请求里只有片名、年份和类型。
 */
export async function promotePrivate() {
  const last = (await idb.get('kv', userKey('promotedAt'))) ?? 0;
  if (Date.now() - last < 24 * 3600 * 1000) return 0;
  const records = (await listPrivate()).slice(0, 40);
  if (!records.length) return 0;
  await idb.set('kv', userKey('promotedAt'), Date.now());
  let response;
  try {
    response = await api('/api/media/resolve', { method: 'POST', json: { items: records.map((r) => ({ title: r.title, year: r.year, type: r.type === 'movie' ? 'movie' : r.type ? 'tv' : '' })) } });
    if (!response.ok) return 0;
  } catch { return 0; }
  const { results } = await response.json();
  let promoted = 0;
  for (const [index, result] of results.entries()) {
    if (result.status !== 'matched') continue;
    const record = records[index], media = result.media;
    const item = { media_id: media.id, season: media.season || 1, episode: record.ep || 1, position: record.pos || 0, duration: record.dur || 0, completed: !!record.done, at: record.at };
    try {
      const saved = await api('/api/positions', { method: 'POST', json: { items: [item] } });
      if (!saved.ok) continue;
    } catch { continue; }
    await savePrivate(record.rid, null);
    promoted++;
  }
  return promoted;
}
