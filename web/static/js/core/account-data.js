// The only remaining use of the legacy encryption keys is reading old data.
import { api, userKey } from './api.js';
import * as idb from './idb.js';
import * as sources from './sources.js';
import { normalizeTitle } from '../lib/title.js';
import { sha256 } from '../lib/pow.js';
import { deriveWrapKey, unwrapKeyring, fromBase64, deriveKeys, open } from '../lib/vault.js';

function responseError(response, message, { conflict = false } = {}) {
  const status = response.status;
  return Object.assign(new Error(message), { temporary: status >= 500 || status === 408 || status === 429 || (conflict && status === 409) });
}

export async function accountData() {
  const response = await api('/api/account-data', { cache: 'no-store' });
  if (!response.ok) throw responseError(response, '账号配置读取失败，请重试。');
  return response.json();
}

export async function historyId({ title, year, type }) {
  const text = `${normalizeTitle(title)}|${year || 0}|${type || ''}`;
  // SHA-256 is only a deterministic identifier here; it does not depend on a password.
  // sha256() returns 8 uint32 words, so each word must be padded to 8 hex chars (64 total).
  return sha256(new TextEncoder().encode(text)).map((w) => (w >>> 0).toString(16).padStart(8, '0')).join('');
}

async function applySubscription(url) {
  const current = await sources.getSubscription();
  if ((current?.url ?? '') === url) return false;
  if (!url) await sources.clearSubscription();
  else {
    try { await sources.setSubscription(url); }
    catch { await sources.saveSubscription({ url, sources: [], errors: ['订阅地址已同步，但暂时读取失败。'], fetchedAt: 0 }); }
  }
  return true;
}

async function legacyPayload(password) {
  const response = await api('/api/keyring', { cache: 'no-store' });
  if (response.status === 404) return { payload: {}, version: 0 };
  if (!response.ok) throw responseError(response, '旧账号配置暂时不可用，请稍后重试。');
  const remote = await response.json();
  const local = await idb.get('kv', userKey('keyring'));
  let key = local?.salt === remote.salt ? local.wrapKey : null;
  let payload;
  if (key) {
    try { payload = await unwrapKeyring(key, fromBase64(remote.blob)); } catch { key = null; }
  }
  if (!payload && password) {
    key = await deriveWrapKey(password, fromBase64(remote.salt), remote.iterations);
    try { payload = await unwrapKeyring(key, fromBase64(remote.blob)); } catch { /* retain legacy data */ }
  }
  if (!payload) throw new Error('旧账号数据尚未迁移，请在原设备上登录，或使用原密码登录一次。');
  return { payload, version: remote.version, key, remote };
}

function normalizeLegacyData(data) {
  if (!data || typeof data !== 'object' || Array.isArray(data)) return null;
  if (typeof data.title !== 'string' || !data.title.trim()) return null;
  const at = data.at == null ? 0 : Number(data.at);
  if (!Number.isFinite(at) || at < 0) return null;
  const normalized = Number.isInteger(data.at) ? data : { ...data, at: Math.trunc(at) };
  if (new TextEncoder().encode(JSON.stringify(normalized)).length > 16384) return null;
  return normalized;
}

async function legacyRecords(payload) {
  const localMaster = await idb.get('kv', userKey('masterKey'));
  const masters = [...new Set([payload.key, localMaster].filter(Boolean))];
  const encKeys = [];
  let keysLoaded = false;
  const records = [];
  const unreadable = new Set();
  let since = 0;
  for (;;) {
    const response = await api('/api/private-history?since=' + since, { cache: 'no-store' });
    if (!response.ok) throw responseError(response, '旧观看记录读取失败。');
    const page = await response.json();
    for (const item of page.items) {
      let data = null;
      if (item.blob) {
        if (!masters.length) throw new Error('缺少旧观看记录的密钥，请在原设备迁移。');
        if (!keysLoaded) {
          for (const master of masters) {
            try { encKeys.push((await deriveKeys(master)).encKey); } catch { /* ignore invalid key */ }
          }
          keysLoaded = true;
        }
        try {
          const bytes = fromBase64(item.blob);
          for (const encKey of encKeys) {
            try { data = await open(encKey, bytes); break; } catch { /* try next key */ }
          }
        } catch { /* unreadable blob */ }
        data = normalizeLegacyData(data);
        if (!data) unreadable.add(item.rid);
      }
      records.push({ legacy_rid: item.rid, version: item.version, rid: data ? await historyId(data) : item.rid, data });
    }
    if (page.items.length < 500) break;
    if (page.version <= since) throw new Error('旧观看记录版本异常。');
    since = page.version;
  }
  if (unreadable.size) console.warn(`账号迁移：跳过 ${unreadable.size} 条无法解密的旧观看记录`);
  return { records, unreadable };
}

async function migrateLegacy(password) {
  const { payload, version } = await legacyPayload(password);
  const { records, unreadable } = await legacyRecords(payload);
  const local = [];
  const legacyIDs = new Set(records.map(r => r.legacy_rid));
  const logged = await idb.entries('private', userKey('p:'));
  for (const { value } of logged) {
    const legacyID = value.legacyRID || value.rid;
    const original = records.find(r => r.legacy_rid === legacyID);
    if (original && !original.data) {
      if (unreadable.has(original.legacy_rid)) {
        // An undecryptable server record is not a deletion; keep readable local progress if present.
        if (value.data) local.push({ rid: await historyId(value.data), data: value.data });
        continue;
      }
      // A server-side legacy deletion may still have readable identity on this device.
      if (value.data) original.rid = await historyId(value.data);
      else if (value.managed || value.legacyRID) original.rid = value.rid;
      continue;
    }
    if (value.dirty && !value.data) {
      if (original) original.data = null;
      else if (value.managed || value.legacyRID) local.push({ rid: value.rid, data: null });
      continue;
    }
    if (value.data && (!legacyIDs.has(value.rid) || (value.dirty && (value.data.at ?? 0) >= (original?.data?.at ?? 0)))) {
      local.push({ rid: await historyId(value.data), data: value.data });
    }
  }
  let subscription = payload.sub || (!payload.subSet ? (await sources.getSubscription())?.url : '') || '';
  if (!version && !subscription) {
    const response = await api('/api/example-subscription', { cache: 'no-store' });
    if (response.ok) subscription = (await response.json()).url || '';
    else if (response.status !== 404) throw responseError(response, '示例订阅暂时不可用，请稍后重试。');
  }
  const response = await api('/api/account-data/migrate', { method: 'POST', json: { subscription, keyring_version: version, records, local } });
  if (!response.ok) {
    const detail = await response.json().catch(() => null);
    const message = detail?.error ? `账号迁移暂未完成（${detail.error}），旧数据已保留。` : '账号迁移暂未完成，旧数据已保留，请稍后重试。';
    throw responseError(response, message, { conflict: true });
  }
  return response.json();
}

let pending = Promise.resolve();
function serial(work) {
  const result = pending.then(work);
  pending = result.catch(() => {});
  return result;
}

async function sync(password) {
  let data = await accountData();
  if (!data.migrated) data = await migrateLegacy(password);
  if (!data.migrated) throw new Error('账号迁移暂未完成。');
  await applySubscription(data.subscription ?? '');
  return 'synced';
}

export const syncAccountData = (password) => serial(() => sync(password));

export const saveAccountSubscription = (url) => serial(async () => {
  await sync();
  const candidate = url ? await sources.readSubscription(url) : null;
  const response = await api('/api/account-data/subscription', { method: 'PUT', json: { url: candidate?.url ?? '' } });
  if (!response.ok) throw new Error('保存订阅失败，请稍后重试。');
  if (candidate) await sources.saveSubscription(candidate);
  else await sources.clearSubscription();
});
