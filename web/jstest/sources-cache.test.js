import test from 'node:test';
import assert from 'node:assert/strict';
import * as idb from '../static/js/core/idb.js';
import * as sources from '../static/js/core/sources.js';

const SUB = {
  url: 'https://moovie.test/sub.json',
  fetchedAt: Date.now(),
  errors: [],
  sources: [
    { key: 's1', name: '一号源', api: 'https://s1.example/api.php/provide/vod/' },
    { key: 's2', name: '二号源', api: 'https://s2.example/api.php/provide/vod/' },
    { key: 's3', name: '三号源', api: 'https://s3.example/api.php/provide/vod/' },
  ],
};

function subSigFor(list) {
  const text = list.map((s) => `${s.key}\0${s.api}`).sort().join('\n');
  let h1 = 2166136261, h2 = 0x9e3779b9;
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    h1 = Math.imul(h1 ^ c, 16777619);
    h2 = Math.imul(h2 ^ c, 2246822519);
  }
  return `${(h1 >>> 0).toString(36)}_${(h2 >>> 0).toString(36)}`;
}
const SUB_SIG = subSigFor(SUB.sources);

const MEDIA = { id: 42, title: '雾港', year: 2024, type: 'series', season: 1 };

function vodResponse(episodes, stem = 'ep', extension = 'm3u8') {
  return new Response(JSON.stringify({
    code: 1,
    list: [{
      vod_id: 101,
      vod_name: '雾港',
      vod_year: '2024',
      type_name: '国产剧',
      vod_remarks: '更新中',
      vod_play_from: '主线',
      vod_play_url: episodes.map((e) => `第${e}集$https://cdn.example/${stem}${e}.${extension}`).join('#'),
    }],
  }), { status: 200 });
}

function relayTarget(rawUrl) {
  const u = new URL(rawUrl, 'https://moovie.test');
  return new URL(u.searchParams.get('url'));
}

test.beforeEach(async (t) => {
  await idb.clearPrefix('u1:');
  const originalFetch = globalThis.fetch;
  const originalLocation = globalThis.location;
  const originalDocument = globalThis.document;
  t.after(() => {
    globalThis.fetch = originalFetch;
    if (originalLocation === undefined) delete globalThis.location;
    else globalThis.location = originalLocation;
    if (originalDocument === undefined) delete globalThis.document;
    else globalThis.document = originalDocument;
  });
  globalThis.document = { body: { dataset: { user: '1' } } };
  globalThis.location = { href: 'https://moovie.test/m/42', origin: 'https://moovie.test' };
  await sources.saveSubscription(SUB);
});

test('findForMedia 增量落盘并在续查时跳过已完成的源', async () => {
  const calls = new Map();
  let releaseSlow;
  const slowGate = new Promise((resolve) => { releaseSlow = resolve; });
  let firstFastDone;
  const fastWait = new Promise((resolve) => { firstFastDone = resolve; });

  globalThis.fetch = async (url, opts = {}) => {
    const target = relayTarget(url);
    calls.set(target.hostname, (calls.get(target.hostname) ?? 0) + 1);
    if (target.hostname === 's1.example') {
      return vodResponse([1, 2]);
    }
    await new Promise((resolve, reject) => {
      opts.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')), { once: true });
      slowGate.then(resolve);
    });
    return vodResponse([1, 2]);
  };

  const controller = new AbortController();
  const pending = sources.findForMedia(MEDIA, {
    signal: controller.signal,
    onUpdate(res) {
      if (res.entries.some((e) => e.key === 's1')) firstFastDone();
    },
  });

  await fastWait;
  // 等微任务完成首次增量落盘后中止（模拟详情页快速点进播放或离开）
  await new Promise((r) => setTimeout(r, 10));
  controller.abort();
  await pending;

  const savedPartial = await idb.get('cache', 'u1:m2:42');
  assert.equal(savedPartial.partial, true);
  assert.deepEqual(savedPartial.entries.map((e) => e.key), ['s1']);

  // 续查：释放慢源，应只查 s2 / s3，不再重查 s1
  releaseSlow();
  const updates = [];
  const res = await sources.findForMedia(MEDIA, {
    onUpdate(r, meta) { updates.push({ keys: r.entries.map((e) => e.key), meta }); },
  });

  assert.equal(calls.get('s1.example'), 1);
  assert.equal(calls.get('s2.example'), 2);
  assert.equal(calls.get('s3.example'), 2);
  assert.equal(res.partial, false);
  assert.equal(res.entries.length, 3);
  assert.equal(updates[0].meta.done, false);
  assert.equal(updates.at(-1).meta.done, true);
});

test('播放页复用近期缓存（0 请求）、缺新集时仅刷新首选源（1 请求）、force 强制全查', async () => {
  const calls = [];
  let s1Episodes = [1, 2];
  globalThis.fetch = async (url) => {
    const target = relayTarget(url);
    calls.push(target.hostname);
    if (target.hostname === 's1.example') return vodResponse(s1Episodes);
    return vodResponse([1, 2]);
  };

  // 先在详情页查一次完整结果
  await sources.findForMedia(MEDIA);
  assert.equal(calls.length, 3);
  calls.length = 0;

  // 模拟缓存已超过 10 分钟（超过详情页 RESULT_FRESH）但仍在 PLAY_FRESH（4 小时）内
  const old = await idb.get('cache', 'u1:m2:42');
  await idb.set('cache', 'u1:m2:42', { ...old, at: Date.now() - 2 * 3600 * 1000 });

  const hasEp = (ep) => (entries) => entries.some((e) => e.status === 'ok' && e.item.lines.some((l) => l.episodes.some((x) => x.number === ep)));

  // 1. 切到第 2 集：缓存中已有，0 请求
  const playMeta = [];
  await sources.findForMedia(MEDIA, {
    freshMs: sources.PLAY_FRESH,
    preferred: 's1',
    hasPlayable: hasEp(2),
    onUpdate(_, meta) { playMeta.push(meta); },
  });
  assert.equal(calls.length, 0);
  assert.deepEqual(playMeta, [{ done: true }]);

  // 2. 切到第 3 集（刚更新的一集，旧缓存没有）：仅刷新首选源 s1（1 次请求）
  s1Episodes = [1, 2, 3];
  const ep3 = await sources.findForMedia(MEDIA, {
    freshMs: sources.PLAY_FRESH,
    preferred: 's1',
    hasPlayable: hasEp(3),
  });
  assert.deepEqual(calls, ['s1.example']);
  assert.equal(hasEp(3)(ep3.entries), true);

  // 3. 显式 force: true 重新查询：全量查询所有源
  calls.length = 0;
  await sources.findForMedia(MEDIA, {
    force: true,
    freshMs: sources.PLAY_FRESH,
    preferred: 's1',
    hasPlayable: hasEp(3),
  });
  assert.equal(calls.length, 3);
});

test('播放页衔接部分缓存：首选源未落库时只补查首选源，已落库时 0 请求', async () => {
  const calls = [];
  globalThis.fetch = async (url) => {
    const target = relayTarget(url);
    calls.push(target.hostname);
    return vodResponse([1, 2]);
  };

  // 预置部分缓存（只包含 s2，还没查完 s1 和 s3）
  await idb.set('cache', 'u1:m2:42', {
    at: Date.now() - 5000,
    partial: true,
    subSig: SUB_SIG,
    entries: [{ key: 's2', name: '二号源', status: 'ok', ms: 40, item: { name: '雾港', lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/1.m3u8' }] }] }, message: '', hidden: '' }],
  });

  const hasEp1 = (entries) => entries.some((e) => e.status === 'ok' && e.item.lines.some((l) => l.episodes.some((x) => x.number === 1)));

  // 首选源就是 s2：0 请求直接复用
  await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH, preferred: 's2', hasPlayable: hasEp1 });
  assert.equal(calls.length, 0);

  // 首选源是 s1（尚未在 partial 缓存里）：只查 s1（1 次请求），不重查 s2 也不等 s3
  await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH, preferred: 's1', hasPlayable: hasEp1 });
  assert.deepEqual(calls, ['s1.example']);
});

test('失效源连续失败触发冷却与指数退避，429 不计入，force 绕过并重置冷却', async () => {
  const calls = new Map();
  let modeS3 = 'fail'; // 'fail' | '429' | 'ok'
  globalThis.fetch = async (url) => {
    const target = relayTarget(url);
    calls.set(target.hostname, (calls.get(target.hostname) ?? 0) + 1);
    if (target.hostname === 's3.example') {
      if (modeS3 === 'fail') return new Response('err', { status: 500 });
      if (modeS3 === '429') return new Response('rate limit', { status: 429 });
    }
    return vodResponse([1]);
  };

  // 429 不应触发失败计数或冷却
  modeS3 = '429';
  const s3 = SUB.sources[2];
  const s3Key = sources.healthKey(s3);
  for (let i = 0; i < 4; i++) await assert.rejects(() => sources.querySource(s3, '雾港'));
  const health429 = await idb.get('kv', 'u1:health');
  assert.equal(health429?.[s3Key], undefined);

  // 连续 3 次 500 触发冷却（约 1 小时）
  modeS3 = 'fail';
  for (let i = 0; i < 3; i++) await assert.rejects(() => sources.querySource(s3, '雾港'));
  const h3 = (await idb.get('kv', 'u1:health'))[s3Key];
  assert.equal(h3.streak, 3);
  const firstCooldown = h3.until - Date.now();
  assert.ok(firstCooldown > 50 * 60 * 1000 && firstCooldown <= 60 * 60 * 1000);

  // getSources 和 findForMedia 默认跳过冷却中的 s3
  assert.deepEqual((await sources.getSources()).map((s) => s.key).sort(), ['s1', 's2']);
  calls.clear();
  await sources.findForMedia(MEDIA);
  assert.equal(calls.has('s3.example'), false);

  // 绕过冷却再失败第 4 次：退避翻倍（约 2 小时）
  await assert.rejects(() => sources.querySource(s3, '雾港'));
  const h4 = (await idb.get('kv', 'u1:health'))[s3Key];
  assert.equal(h4.streak, 4);
  const secondCooldown = h4.until - Date.now();
  assert.ok(secondCooldown > 100 * 60 * 1000 && secondCooldown <= 2 * 60 * 60 * 1000);

  // s3 恢复正常后，force: true 绕过并重置冷却，此后 getSources 恢复包含 s3
  modeS3 = 'ok';
  calls.clear();
  await sources.findForMedia(MEDIA, { force: true });
  assert.equal(calls.get('s3.example'), 1);
  const hRecovered = (await idb.get('kv', 'u1:health'))[s3Key];
  assert.equal(hRecovered.streak, 0);
  assert.equal(hRecovered.until, 0);
  assert.equal((await sources.getSources()).some((s) => s.key === 's3'), true);
});

test('断网期间连续失败不触发全源冷却，全源冷却时 getSources 也不返回 0 个源', async (t) => {
  const navDesc = Object.getOwnPropertyDescriptor(globalThis, 'navigator');
  t.after(() => {
    if (navDesc) Object.defineProperty(globalThis, 'navigator', navDesc);
    else delete globalThis.navigator;
  });

  let online = false;
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    get: () => ({ onLine: online }),
  });

  const calls = [];
  globalThis.fetch = async (url) => {
    const target = relayTarget(url);
    calls.push(target.hostname);
    if (!online) throw new TypeError('Failed to fetch');
    return vodResponse([1, 2]);
  };

  // 断网连续查询 3 次（含普通查询与 502/TypeError），不应把任何源写入冷却，也不应缓存全失败结果
  for (let i = 0; i < 3; i++) {
    const res = await sources.findForMedia(MEDIA);
    assert.equal(res.entries.every((e) => e.status === 'error'), true);
  }
  const health = await idb.get('kv', 'u1:health');
  assert.equal(health, undefined);
  assert.equal(await idb.get('cache', 'u1:m2:42'), undefined);

  // 恢复网络后立即正常发请求，而非返回 0 个源
  online = true;
  calls.length = 0;
  const recovered = await sources.findForMedia(MEDIA);
  assert.equal(calls.length, 3);
  assert.equal(recovered.entries.filter((e) => e.status === 'ok').length, 3);

  // 兜底：即便全部源都在冷却期（例如全部刚返回过 502），getSources 仍不会返回 0 个源
  const future = Date.now() + 3600 * 1000;
  await idb.set('kv', 'u1:health', Object.fromEntries(SUB.sources.map((s) => [sources.healthKey(s), { ok: 0, fail: 3, ms: 0, streak: 3, until: future }])));
  const fallbackList = await sources.getSources();
  assert.equal(fallbackList.length, 3);
});

test('强制重查与补找新集时转发请求带 fresh=1 绕过中转缓存', async () => {
  const seen = [];
  let s1Episodes = [1, 2];
  globalThis.fetch = async (url) => {
    const u = new URL(url, 'https://moovie.test');
    const host = new URL(u.searchParams.get('url')).hostname;
    seen.push({ host, fresh: u.searchParams.get('fresh') });
    return vodResponse(host === 's1.example' ? s1Episodes : [1, 2]);
  };

  // 普通查询不带 fresh=1
  await sources.findForMedia(MEDIA);
  assert.equal(seen.length, 3);
  assert.equal(seen.every((x) => x.fresh === null), true);

  // force: true 全部带 fresh=1
  seen.length = 0;
  await sources.findForMedia(MEDIA, { force: true });
  assert.equal(seen.length, 3);
  assert.equal(seen.every((x) => x.fresh === '1'), true);

  // 播放页缺少新集只刷新首选源时，也应带 fresh=1
  seen.length = 0;
  s1Episodes = [1, 2, 3];
  const hasEp3 = (entries) => entries.some((e) => e.status === 'ok' && e.item.lines.some((l) => l.episodes.some((x) => x.number === 3)));
  await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH, preferred: 's1', hasPlayable: hasEp3 });
  assert.deepEqual(seen, [{ host: 's1.example', fresh: '1' }]);
});

test('增量续查在无首选源且缺集时不会跳过已缓存源', async () => {
  const calls = [];
  globalThis.fetch = async (url) => {
    const u = new URL(url, 'https://moovie.test');
    const host = new URL(u.searchParams.get('url')).hostname;
    calls.push({ host, fresh: u.searchParams.get('fresh') });
    // 新上线第 3 集只在 s1 上可用
    if (host === 's1.example') return vodResponse([1, 2, 3]);
    return vodResponse([1, 2]);
  };

  // 预置部分缓存：s1 已落盘但当时只有 1、2 集
  await idb.set('cache', 'u1:m2:42', {
    at: Date.now() - 5000,
    partial: true,
    subSig: SUB_SIG,
    entries: [{
      key: 's1',
      name: '一号源',
      status: 'ok',
      ms: 30,
      item: { name: '雾港', lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/ep1.m3u8' }, { number: 2, url: 'https://cdn.example/ep2.m3u8' }] }] },
      message: '',
      hidden: '',
    }],
  });

  const hasEp3 = (entries) => entries.some((e) => e.status === 'ok' && e.item.lines.some((l) => l.episodes.some((x) => x.number === 3)));
  const res = await sources.findForMedia(MEDIA, {
    freshMs: sources.PLAY_FRESH,
    preferred: '',
    hasPlayable: hasEp3,
  });

  assert.equal(calls.some((c) => c.host === 's1.example' && c.fresh === '1'), true);
  assert.equal(calls.length, 3);
  assert.equal(hasEp3(res.entries), true);
  assert.equal(res.partial, false);
});

test('删源、改接口或换订阅后不会继续返回旧源缓存并会查询新源', async () => {
  const calls = [];
  globalThis.fetch = async (url) => {
    calls.push(relayTarget(url).hostname);
    return vodResponse([1, 2]);
  };

  await sources.findForMedia(MEDIA);
  assert.equal(calls.length, 3);
  calls.length = 0;

  // 场景 A：直接变更订阅（绕过 saveSubscription 验证 findForMedia 本身），删掉 s1 保留 s2、s3
  await idb.set('kv', 'u1:subscription', {
    ...SUB,
    sources: SUB.sources.slice(1),
  });
  const afterDelete = await sources.findForMedia(MEDIA);
  assert.deepEqual(calls.sort(), ['s2.example', 's3.example']);
  assert.deepEqual(afterDelete.entries.map((e) => e.key).sort(), ['s2', 's3']);

  // 场景 B：直接换成全新订阅 s4、s5，必须忽略旧缓存并查询新源
  calls.length = 0;
  await idb.set('kv', 'u1:subscription', {
    url: 'https://moovie.test/sub2.json',
    fetchedAt: Date.now(),
    errors: [],
    sources: [
      { key: 's4', name: '四号源', api: 'https://s4.example/api.php/provide/vod/' },
      { key: 's5', name: '五号源', api: 'https://s5.example/api.php/provide/vod/' },
    ],
  });
  const afterSwitch = await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH });
  assert.deepEqual(calls.sort(), ['s4.example', 's5.example']);
  assert.deepEqual(afterSwitch.entries.map((e) => e.key).sort(), ['s4', 's5']);

  // 场景 C：通过 saveSubscription 更换订阅，旧 m2 缓存同样应失效
  calls.length = 0;
  await sources.saveSubscription({
    url: 'https://moovie.test/sub3.json',
    fetchedAt: Date.now(),
    errors: [],
    sources: [
      { key: 's4', name: '四号源新版', api: 'https://s4-new.example/api.php/provide/vod/' },
    ],
  });
  const afterSave = await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH });
  assert.deepEqual(calls, ['s4-new.example']);
  assert.deepEqual(afterSave.entries.map((e) => e.key), ['s4']);
});

test('只刷新首选源时不给其他源的旧结果续期，详情页仍会按真实年龄重查', async () => {
  const calls = [];
  let s1Episodes = [1, 2];
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    calls.push(host);
    if (host === 's1.example') return vodResponse(s1Episodes);
    return vodResponse([1, 2]);
  };

  // 先生成完整缓存，并将缓存时间设为 2 小时前
  await sources.findForMedia(MEDIA);
  const old = await idb.get('cache', 'u1:m2:42');
  const twoHoursAgo = Date.now() - 2 * 3600 * 1000;
  await idb.set('cache', 'u1:m2:42', { ...old, at: twoHoursAgo });
  calls.length = 0;

  // 播放页因第 3 集缺失只刷新首选源 s1（1 次请求）
  s1Episodes = [1, 2, 3];
  const hasEp3 = (entries) => entries.some((e) => e.status === 'ok' && e.item.lines.some((l) => l.episodes.some((x) => x.number === 3)));
  const metas = [];
  const merged = await sources.findForMedia(MEDIA, {
    freshMs: sources.PLAY_FRESH,
    preferred: 's1',
    hasPlayable: hasEp3,
    onUpdate(_, meta) { metas.push(meta); },
  });
  assert.deepEqual(calls, ['s1.example']);
  assert.equal(metas.at(-1).done, true);
  assert.equal(merged.entries.length, 3);

  // 此时缓存基准时间不能被续期成"刚刚"，否则详情页（10 分钟窗口）会跳过查询
  const afterPref = await idb.get('cache', 'u1:m2:42');
  assert.equal(afterPref.at, twoHoursAgo);

  // 播放页再次打开第 3 集（4 小时内且首选源已有第 3 集）仍可 0 请求复用
  calls.length = 0;
  await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH, preferred: 's1', hasPlayable: hasEp3 });
  assert.equal(calls.length, 0);

  // 回到详情页（默认 10 分钟新鲜度）：不会把两小时前的 s2/s3 当作新结果跳过
  await sources.findForMedia(MEDIA);
  assert.equal(calls.length, 3);
});

test('旧 findForMedia 被 force 查询替代后，迟到的旧响应不得触发回调或覆盖 IndexedDB', async () => {
  let releaseSlow;
  const slowGate = new Promise((resolve) => { releaseSlow = resolve; });
  let phase = 'slow';
  globalThis.fetch = async () => {
    if (phase === 'slow') {
      await slowGate;
      return vodResponse([1]);
    }
    return vodResponse([1, 2, 3]);
  };

  const staleUpdates = [];
  const stalePromise = sources.findForMedia(MEDIA, {
    onUpdate(res) { staleUpdates.push(res); },
  });

  // 立即以 force: true 发起新查询并返回新结果
  phase = 'fresh';
  const freshRes = await sources.findForMedia(MEDIA, { force: true });
  assert.equal(freshRes.entries[0].item.lines[0].episodes.length, 3);

  // 释放旧请求：旧查询不得再次触发 onUpdate 或用 [1] 覆盖 [1, 2, 3]
  const countBeforeRelease = staleUpdates.length;
  releaseSlow();
  await stalePromise;
  assert.equal(staleUpdates.length, countBeforeRelease);

  const cached = await idb.get('cache', 'u1:m2:42');
  assert.equal(cached.entries[0].item.lines[0].episodes.length, 3);
});

test('查询途中修改订阅接口，旧结果不会记入新接口签名下', async () => {
  const calls = [];
  let switched = false;
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    calls.push(host);
    if (!switched) {
      switched = true;
      // 模拟查询中途订阅接口被替换为新域名
      await idb.set('kv', 'u1:subscription', {
        ...SUB,
        sources: [
          { key: 's1', name: '一号源', api: 'https://s1-new.example/api.php/provide/vod/' },
        ],
      });
    }
    return vodResponse([1, 2]);
  };

  await sources.findForMedia(MEDIA);
  assert.equal(calls.every((h) => h.endsWith('.example') && h !== 's1-new.example'), true);

  // 下次查询读到新订阅，签名不同，必须重新请求新域名
  calls.length = 0;
  await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH });
  assert.deepEqual(calls, ['s1-new.example']);
});

test('中转统一返回 502 时不累加单源冷却且不跨关键词全局暂停，单个源恢复后正常记录', async () => {
  const calls = [];
  let s1Ok = false;
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    calls.push(host);
    if (s1Ok && host === 's1.example') return vodResponse([1, 2]);
    return new Response('bad gateway', { status: 502 });
  };

  // 连续跨关键词搜索均返回 502：每次均正常发请求（不全局暂停），且不累加单源 streak
  await sources.searchAll('雾港0', () => {});
  await sources.searchAll('雾港1', () => {});
  assert.equal(calls.length, 6);
  assert.equal(await idb.get('kv', 'u1:health'), undefined);

  // s1 恢复后立即请求成功并记录健康统计，其余失败源计 1 次失败
  calls.length = 0;
  s1Ok = true;
  const results = [];
  await sources.searchAll('雾港恢复', (r) => results.push(r));
  assert.equal(calls.length, 3);
  assert.equal(results.filter((r) => r.items.length > 0).length, 1);
  const health = await idb.get('kv', 'u1:health');
  assert.equal(health[sources.healthKey(SUB.sources[0])].streak, 0);
  assert.equal(health[sources.healthKey(SUB.sources[1])].streak, 1);
  assert.equal(health[sources.healthKey(SUB.sources[2])].streak, 1);
  assert.equal((await sources.getSources()).length, 3);
});

test('60 个源全部冷却时每次轮换探测 2 个且无跨关键词全局暂停，恢复后补查其余源', async () => {
  const many = Array.from({ length: 60 }, (_, i) => ({
    key: `m${i}`,
    name: `源${i}`,
    api: `https://m${i}.example/api.php/provide/vod/`,
  }));
  await sources.saveSubscription({ ...SUB, sources: many });
  const future = Date.now() + 3600 * 1000;
  await idb.set('kv', 'u1:health', Object.fromEntries(many.map((s) => [sources.healthKey(s), { ok: 0, fail: 3, ms: 0, streak: 3, until: future }])));

  const calls = [];
  let recover = false;
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    calls.push(host);
    if (recover) return vodResponse([1]);
    return new Response('err', { status: 502 });
  };

  await sources.searchAll('词1', () => {});
  assert.equal(calls.length, 2);
  await sources.searchAll('词2', () => {});
  assert.equal(calls.length, 4); // 不再跨关键词全局暂停，仍限量探测 2 个
  assert.equal(new Set(calls).size, 4); // 轮换探测不同的源

  calls.length = 0;
  recover = true;
  await sources.searchAll('词3', () => {});
  assert.equal(calls.length, 60); // 探测命中恢复后补查其余 58 个源
});

test('已取消的 AbortSignal 在发请求前立即中止且不写健康统计', async () => {
  let fetchCount = 0;
  globalThis.fetch = async () => {
    fetchCount++;
    return vodResponse([1]);
  };
  const controller = new AbortController();
  controller.abort();

  await assert.rejects(() => sources.querySource(SUB.sources[0], '雾港', { signal: controller.signal }), { name: 'AbortError' });
  await sources.searchAll('雾港', () => {}, { signal: controller.signal });
  await sources.findForMedia(MEDIA, { signal: controller.signal });
  assert.equal(fetchCount, 0);
  assert.equal(await idb.get('kv', 'u1:health'), undefined);
});

test('部分缓存续查会重查暂态失败（429/502/超时）的源，不会把它当作已完成', async () => {
  const calls = [];
  let mode = 'partial-fail';
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    calls.push(host);
    if (mode === 'partial-fail' && host === 's2.example') return new Response('rate limit', { status: 429 });
    return vodResponse([1, 2]);
  };

  // 先预置 A 成功、B 暂态失败（429）的部分缓存（C 尚未查完）
  await idb.set('cache', 'u1:m2:42', {
    at: Date.now() - 2000,
    partial: true,
    subSig: SUB_SIG,
    entries: [
      { key: 's1', name: '一号源', status: 'ok', ms: 20, item: { name: '雾港', lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/1.m3u8' }] }] }, message: '', hidden: '' },
      { key: 's2', name: '二号源', status: 'error', ms: 0, item: null, message: '接口出错', hidden: '', transient: true },
    ],
  });

  // 所有源恢复后，续查必须跳过 s1，并同时重查 s2 与未查过的 s3
  mode = 'ok';
  const res = await sources.findForMedia(MEDIA);
  assert.deepEqual(calls.sort(), ['s2.example', 's3.example']);
  assert.equal(res.partial, false);
  assert.equal(res.entries.length, 3);
  assert.equal(res.entries.every((e) => e.status === 'ok'), true);
});

test('健康统计写入抛 QuotaExceededError 时不丢弃有效 CMS 响应', async (t) => {
  const origSet = Map.prototype.set;
  t.after(() => { Map.prototype.set = origSet; });
  Map.prototype.set = function (k, v) {
    if (k === 'u1:health') throw new DOMException('Quota exceeded', 'QuotaExceededError');
    return origSet.call(this, k, v);
  };

  globalThis.fetch = async () => vodResponse([1, 2]);
  const res = await sources.querySource(SUB.sources[0], '雾港');
  assert.equal(res.items.length, 1);
  assert.equal(res.items[0].name, '雾港');
});

test('缺少 subSig 的旧缓存直接失效并重新查询所有源', async () => {
  const calls = [];
  globalThis.fetch = async (url) => {
    calls.push(relayTarget(url).hostname);
    return vodResponse([1, 2]);
  };

  await idb.set('cache', 'u1:m2:42', {
    at: Date.now() - 1000,
    partial: false,
    entries: SUB.sources.map((s) => ({
      key: s.key,
      name: s.name,
      status: 'ok',
      ms: 20,
      item: { name: '雾港', lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/old.m3u8' }] }] },
      message: '',
      hidden: '',
    })),
  });

  const res = await sources.findForMedia(MEDIA, { freshMs: sources.PLAY_FRESH });
  assert.deepEqual(calls.sort(), ['s1.example', 's2.example', 's3.example']);
  assert.equal(res.entries.length, 3);
  assert.equal((await idb.get('cache', 'u1:m2:42')).subSig, SUB_SIG);
});

test('401 登录失效不计入单源失败冷却', async () => {
  globalThis.fetch = async (url) => {
    if (relayTarget(url).hostname === 's2.example') return new Response('unauthorized', { status: 401 });
    return vodResponse([1]);
  };

  for (let i = 0; i < 4; i++) {
    await assert.rejects(() => sources.querySource(SUB.sources[1], '雾港'), { status: 401 });
  }
  await sources.searchAll('雾港', () => {});
  await sources.findForMedia(MEDIA);

  const health = await idb.get('kv', 'u1:health');
  assert.equal(health?.[sources.healthKey(SUB.sources[1])], undefined);
  assert.equal((await sources.getSources()).some((s) => s.key === 's2'), true);
});

class FakeEl {
  constructor(tag = 'div', props = {}) {
    this.tagName = tag.toUpperCase();
    this.dataset = {};
    this.style = { setProperty() {}, removeProperty() {}, getPropertyValue() { return ''; } };
    this.attributes = {};
    this.children = [];
    this.events = {};
    this.hidden = false;
    this.textContent = '';
    this.value = '';
    const cls = new Set();
    this.classList = {
      add: (x) => cls.add(x),
      remove: (x) => cls.delete(x),
      toggle: (x, f) => (f ? cls.add(x) : cls.delete(x)),
      contains: (x) => cls.has(x),
    };
    Object.assign(this, props);
  }
  addEventListener(type, fn) { (this.events[type] ??= []).push(fn); }
  removeEventListener() {}
  setAttribute(k, v) { this.attributes[k] = String(v); }
  getAttribute(k) { return this.attributes[k] ?? null; }
  hasAttribute(k) { return this.getAttribute(k) !== null; }
  removeAttribute(k) { delete this.attributes[k]; }
  append(...items) { for (const x of items.flat()) if (x != null) this.children.push(x); }
  prepend(...items) { this.children.unshift(...items.flat().filter((x) => x != null)); }
  replaceChildren(...items) { this.children = items.flat().filter((x) => x != null); }
  querySelector() { return null; }
  querySelectorAll() { return []; }
  closest() { return null; }
  scrollIntoView() {}
  blur() {}
  canPlayType() { return ''; }
  getBoundingClientRect() { return { top: 0, left: 0, width: 100, height: 100 }; }
  animate() {}
}

async function waitFor(pred, timeoutMs = 500) {
  const deadline = Date.now() + timeoutMs;
  while (!pred()) {
    if (Date.now() > deadline) throw new Error('waitFor timeout');
    await new Promise((r) => setTimeout(r, 5));
  }
}

test('search.js 限量探测与全源报错时显示不可用提示而非没有结果', async (t) => {
  const prevWin = globalThis.window;
  const prevMatchMedia = globalThis.matchMedia;
  const prevHistory = globalThis.history;
  t.after(() => {
    if (prevWin === undefined) delete globalThis.window; else globalThis.window = prevWin;
    if (prevMatchMedia === undefined) delete globalThis.matchMedia; else globalThis.matchMedia = prevMatchMedia;
    if (prevHistory === undefined) delete globalThis.history; else globalThis.history = prevHistory;
  });

  const ids = {
    q: new FakeEl('input'),
    'search-empty': new FakeEl(),
    'source-search': new FakeEl(),
    'source-results': new FakeEl(),
    'source-status': new FakeEl(),
    modal: new FakeEl(),
    'modal-body': new FakeEl(),
    'recent-wrap': new FakeEl(),
    recent: new FakeEl(),
    'recent-clear': new FakeEl(),
    results: new FakeEl(),
  };
  const searchBox = new FakeEl('form');
  globalThis.window = globalThis;
  globalThis.document = {
    body: { dataset: { user: '1' } },
    getElementById: (id) => ids[id] ?? null,
    querySelector: (sel) => (sel === '.search-box' ? searchBox : null),
    createElement: (tag) => new FakeEl(tag),
    addEventListener() {},
  };
  globalThis.location = { href: 'https://moovie.test/search', origin: 'https://moovie.test' };
  globalThis.history = { state: null, replaceState() {} };

  const future = Date.now() + 3600 * 1000;
  await idb.set('kv', 'u1:health', Object.fromEntries(SUB.sources.map((s) => [sources.healthKey(s), { ok: 0, fail: 3, ms: 0, streak: 3, until: future }])));

  let mode = '502';
  globalThis.fetch = async (url) => {
    if (String(url).startsWith('/api/relay')) {
      if (mode === '502') return new Response('err', { status: 502 });
      return new Response(JSON.stringify({ code: 1, list: [] }), { status: 200 });
    }
    return new Response('{}', { status: 200 });
  };

  await import('../static/js/pages/search.js?case=' + Math.random());
  ids.q.value = '雾港';
  searchBox.events.submit[0]({ preventDefault() {} });
  await waitFor(() => ids['source-status'].textContent === '播放源暂时不可用，请稍后再试');

  mode = 'empty';
  searchBox.events.submit[0]({ preventDefault() {} });
  await waitFor(() => ids['source-status'].textContent === '没有结果');
});

function trackTimers(t) {
  const timers = new Set();
  const origSetTimeout = globalThis.setTimeout;
  const origClearTimeout = globalThis.clearTimeout;
  globalThis.setTimeout = (fn, ms, ...args) => {
    const id = origSetTimeout(() => { timers.delete(id); fn(...args); }, ms);
    timers.add(id);
    return id;
  };
  globalThis.clearTimeout = (id) => { timers.delete(id); return origClearTimeout(id); };
  t.after(() => {
    for (const id of timers) origClearTimeout(id);
    globalThis.setTimeout = origSetTimeout;
    globalThis.clearTimeout = origClearTimeout;
  });
}

test('detail.js BFCache pageshow 恢复未完成查询时自动续查', async (t) => {
  trackTimers(t);
  const prevAdd = globalThis.addEventListener;
  const prevMatchMedia = globalThis.matchMedia;
  const prevNav = Object.getOwnPropertyDescriptor(globalThis, 'navigator');
  const realNow = Date.now;
  let timeShift = 0;
  Date.now = () => realNow() + timeShift;
  t.after(() => {
    Date.now = realNow;
    if (prevAdd === undefined) delete globalThis.addEventListener; else globalThis.addEventListener = prevAdd;
    if (prevMatchMedia === undefined) delete globalThis.matchMedia; else globalThis.matchMedia = prevMatchMedia;
    if (prevNav) Object.defineProperty(globalThis, 'navigator', prevNav); else delete globalThis.navigator;
  });

  const winEvents = {};
  globalThis.addEventListener = (type, fn) => { (winEvents[type] ??= []).push(fn); };
  globalThis.matchMedia = () => ({ matches: true });
  Object.defineProperty(globalThis, 'navigator', { configurable: true, get: () => ({ userAgent: 'Chrome', onLine: true, connection: { saveData: true } }) });

  const main = new FakeEl('main');
  main.dataset.media = JSON.stringify(MEDIA);
  const srcList = new FakeEl('div');
  const srcStatus = new FakeEl('span');
  const playLink = new FakeEl('a', { href: 'https://moovie.test/play/42?s=1&e=1' });
  globalThis.document = {
    body: { dataset: { user: '1' } },
    hidden: false,
    getElementById: (id) => (id === 'src-list' ? srcList : id === 'src-status' ? srcStatus : null),
    querySelector: (sel) => (sel === 'main.detail' ? main : sel === '[data-play]' ? playLink : null),
    createElement: (tag) => new FakeEl(tag),
    createElementNS: (_, tag) => new FakeEl(tag),
    addEventListener() {},
  };

  let releaseSlow;
  const slowGate = new Promise((r) => { releaseSlow = r; });
  const calls = [];
  let lineChecks = 0;
  globalThis.fetch = async (url, opts = {}) => {
    const raw = String(url);
    if (!raw.startsWith('/api/relay')) {
      lineChecks++;
      return new Response('#EXTM3U\n#EXTINF:5,\nhttps://cdn.example/s.ts', { status: 200 });
    }
    const host = relayTarget(raw).hostname;
    calls.push(host);
    if (host === 's1.example') return vodResponse([1]);
    await new Promise((resolve, reject) => {
      opts.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')), { once: true });
      slowGate.then(resolve);
    });
    return vodResponse([1]);
  };

  await import('../static/js/pages/detail.js?case=' + Math.random());
  await waitFor(() => calls.includes('s1.example'));
  await new Promise((r) => setTimeout(r, 15));

  // 离开页面中断未完成查源，随后 BFCache 恢复（persisted: true）
  for (const fn of winEvents.pagehide ?? []) fn();
  assert.match(srcStatus.textContent, /正在查询/);

  timeShift = 4000;
  releaseSlow();
  for (const fn of winEvents.pageshow ?? []) fn({ persisted: true });
  await waitFor(() => srcStatus.textContent.includes('3 个源可以播放') && lineChecks >= 2);
  await new Promise((r) => setTimeout(r, 20));
  for (const fn of winEvents.pagehide ?? []) fn();
  assert.equal(calls.filter((h) => h === 's1.example').length, 1); // 增量续查跳过已完成的 s1
});

function setupPlayEnv(t, { deferHls = false } = {}) {
  trackTimers(t);
  const prevWin = globalThis.window;
  const prevHls = globalThis.Hls;
  const prevAdd = globalThis.addEventListener;
  const prevMatchMedia = globalThis.matchMedia;
  const prevHistory = globalThis.history;
  const prevNav = Object.getOwnPropertyDescriptor(globalThis, 'navigator');
  t.after(() => {
    if (prevWin === undefined) delete globalThis.window; else globalThis.window = prevWin;
    if (prevHls === undefined) delete globalThis.Hls; else globalThis.Hls = prevHls;
    if (prevAdd === undefined) delete globalThis.addEventListener; else globalThis.addEventListener = prevAdd;
    if (prevMatchMedia === undefined) delete globalThis.matchMedia; else globalThis.matchMedia = prevMatchMedia;
    if (prevHistory === undefined) delete globalThis.history; else globalThis.history = prevHistory;
    if (prevNav) Object.defineProperty(globalThis, 'navigator', prevNav); else delete globalThis.navigator;
  });

  const hlsInstances = [];
  const loadedUrls = [];
  class FakeHls {
    static isSupported() { return true; }
    static Events = { ERROR: 'error', FRAG_LOADED: 'fragLoaded', MANIFEST_PARSED: 'manifestParsed', LEVEL_SWITCHED: 'levelSwitched' };
    static ErrorTypes = { NETWORK_ERROR: 'networkError', MEDIA_ERROR: 'mediaError' };
    static ErrorDetails = {
      FRAG_LOAD_ERROR: 'fragLoadError',
      FRAG_LOAD_TIMEOUT: 'fragLoadTimeout',
      MANIFEST_LOAD_ERROR: 'manifestLoadError',
      MANIFEST_LOAD_TIMEOUT: 'manifestLoadTimeout',
      MANIFEST_PARSING_ERROR: 'manifestParsingError',
    };
    static DefaultConfig = { loader: class {} };
    constructor() { this.handlers = {}; this.config = {}; hlsInstances.push(this); }
    on(ev, fn) { (this.handlers[ev] ??= []).push(fn); }
    loadSource(url) { loadedUrls.push(url); }
    attachMedia() {}
    destroy() { this.destroyed = true; }
    emitError(data) { for (const fn of this.handlers.error ?? []) fn('error', data); }
  }

  globalThis.window = globalThis;
  if (deferHls) delete globalThis.Hls; else globalThis.Hls = FakeHls;
  globalThis.addEventListener = () => {};
  globalThis.matchMedia = () => ({ matches: false });
  globalThis.history = { state: null, replaceState() {} };
  Object.defineProperty(globalThis, 'navigator', { configurable: true, get: () => ({ userAgent: 'Chrome', onLine: true }) });

  const video = new FakeEl('video', {
    canPlayType: () => '', play: () => Promise.resolve(), pause() {},
    buffered: { length: 0 }, paused: true, currentTime: 0, duration: 0, volume: 1,
  });
  let script;
  const bar = new FakeEl('div');
  bar.querySelector = () => new FakeEl('span');
  const nextCard = new FakeEl('div');
  nextCard.querySelector = () => new FakeEl('span');
  const msg = new FakeEl('div', { hidden: true });
  const vpSub = {
    video, '#vp-bar': bar, '#vp-hint': new FakeEl(), '#vp-next': nextCard, '#vp-menu': new FakeEl(),
    '#vp-msg': msg, '#vp-tip': new FakeEl(), '#vp-settings': new FakeEl(), '.vp-spin-text': new FakeEl(),
    '.vp-dm': new FakeEl(), '[data-act="airplay"]': new FakeEl(), '[data-act="cast"]': new FakeEl(),
  };
  const vp = new FakeEl('div');
  vp.querySelector = (sel) => vpSub[sel] ?? null;

  const pl = new FakeEl('div');
  const documentEvents = {};
  pl.dataset = { media: JSON.stringify(MEDIA), episode: '1', positions: '[]', local: '0', manual: '0' };
  const byId = {
    pl, vp, src: new FakeEl(), 'src-status': new FakeEl(), 'ep-grid': new FakeEl(), 'ep-sec': new FakeEl(),
    'ep-status': new FakeEl(), 'vp-speed': new FakeEl(), 'vp-sub': new FakeEl(), 'vp-dur': new FakeEl(),
    'vp-next-btn': new FakeEl(), 'vp-prev-btn': new FakeEl(), 'dl-link': new FakeEl(),
  };
  globalThis.document = {
    body: { dataset: { user: '1' } },
    hidden: false,
    head: { append: (el) => { script = el; } },
    activeElement: new FakeEl('body'),
    getElementById: (id) => byId[id] ?? null,
    querySelector: () => null,
    createElement: (tag) => new FakeEl(tag),
    createElementNS: (_, tag) => new FakeEl(tag),
    addEventListener(type, fn) { documentEvents[type] = fn; },
  };
  globalThis.location = { href: 'https://moovie.test/play/42?s=1&e=1', origin: 'https://moovie.test', search: '?s=1&e=1', hash: '' };
  const press = (act) => vp.events.click[0]({ target: { closest: () => ({ dataset: { act } }) }, stopPropagation() {} });
  const key = (key) => documentEvents.keydown({ key, preventDefault() {} });
  return { FakeHls, hlsInstances, loadedUrls, msg, src: byId.src, status: byId['src-status'], video, vp, vpSub, press, key,
    finishHls: () => { globalThis.Hls = FakeHls; script.onload(); } };
}

test('play.js 部分缓存首选源失败时等待增量查询继续起播，全部结束后仍无可用源再重查并提示', async (t) => {
  const { FakeHls, hlsInstances, loadedUrls, msg } = setupPlayEnv(t);

  await idb.set('cache', 'u1:m2:42', {
    at: Date.now() - 2000,
    partial: true,
    subSig: SUB_SIG,
    entries: [{
      key: 's1', name: '一号源', status: 'ok', ms: 20,
      item: { name: '雾港', lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/s1-ep1.m3u8' }] }] },
      message: '', hidden: '',
    }],
  });
  await idb.set('kv', 'u1:last:m:42', { source: 's1', line: '主线' });

  let releasePending;
  const pendingGate = new Promise((r) => { releasePending = r; });
  let abortedCount = 0;
  let freshCalls = 0;
  let phase = 'incremental';
  globalThis.fetch = async (url, opts = {}) => {
    const raw = String(url);
    if (!raw.startsWith('/api/relay')) return new Response('#EXTM3U\n#EXTINF:5,\nhttps://cdn.example/s.ts', { status: 200 });
    const u = new URL(raw, 'https://moovie.test');
    if (u.searchParams.get('fresh') === '1') freshCalls++;
    const host = new URL(u.searchParams.get('url')).hostname;
    if (phase === 'incremental') {
      await new Promise((resolve, reject) => {
        opts.signal?.addEventListener('abort', () => { abortedCount++; reject(new DOMException('aborted', 'AbortError')); }, { once: true });
        pendingGate.then(resolve);
      });
      if (host === 's2.example') return vodResponse([1]);
    }
    return new Response(JSON.stringify({ code: 1, list: [] }), { status: 200 });
  };

  await import('../static/js/pages/play.js?case=' + Math.random());
  await waitFor(() => loadedUrls.length === 1);
  assert.equal(loadedUrls[0], 'https://cdn.example/s1-ep1.m3u8');

  // 增量查询还在进行中时缓存首选源 s1 失败：不得 abort 进行中的请求，也不得提前重查或弹失败提示
  hlsInstances[0].emitError({ fatal: true, details: FakeHls.ErrorDetails.MANIFEST_LOAD_ERROR });
  assert.equal(abortedCount, 0);
  assert.equal(freshCalls, 0);
  assert.equal(msg.hidden, true);

  // 后续 s2 返回后自动继续起播
  releasePending();
  await waitFor(() => loadedUrls.length === 2);
  assert.equal(loadedUrls[1], 'https://cdn.example/ep1.m3u8');

  // 等全部增量查询完成（done: true）后，若 s2 也失败，才触发绕过缓存重查并最终提示
  await new Promise((r) => setTimeout(r, 20));
  phase = 'requery';
  hlsInstances[1].emitError({ fatal: true, details: FakeHls.ErrorDetails.MANIFEST_LOAD_ERROR });
  await waitFor(() => !msg.hidden && freshCalls === 3);
  assert.equal(freshCalls, 3);
});

test('play.js 空 IDB 只命中 Relay 缓存后播放耗尽触发 1 次 fresh=1，再失败不再循环', async (t) => {
  const { FakeHls, hlsInstances, loadedUrls, msg } = setupPlayEnv(t);
  let freshCalls = 0;
  let normalCalls = 0;
  globalThis.fetch = async (url) => {
    const raw = String(url);
    if (!raw.startsWith('/api/relay')) return new Response('#EXTM3U\n#EXTINF:5,\nhttps://cdn.example/s.ts', { status: 200 });
    const u = new URL(raw, 'https://moovie.test');
    const host = new URL(u.searchParams.get('url')).hostname;
    const isFresh = u.searchParams.get('fresh') === '1';
    if (isFresh) freshCalls++;
    else normalCalls++;
    if (host === 's1.example') {
      const epUrl = isFresh ? 'https://cdn.example/fresh-dead.m3u8' : 'https://cdn.example/relay-cached.m3u8';
      return new Response(JSON.stringify({
        code: 1,
        list: [{ vod_id: 1, vod_name: '雾港', vod_year: '2024', type_name: '国产剧', vod_play_from: '主线', vod_play_url: `第1集$${epUrl}` }],
      }), { status: 200 });
    }
    return new Response(JSON.stringify({ code: 1, list: [] }), { status: 200 });
  };

  await import('../static/js/pages/play.js?case=' + Math.random());
  await waitFor(() => loadedUrls.length === 1);
  assert.equal(normalCalls, 3);
  assert.equal(freshCalls, 0);
  assert.equal(loadedUrls[0], 'https://cdn.example/relay-cached.m3u8');

  // Relay 缓存线路播放失败 -> 触发一次性 fresh=1 强刷
  hlsInstances[0].emitError({ fatal: true, details: FakeHls.ErrorDetails.MANIFEST_LOAD_ERROR });
  await waitFor(() => loadedUrls.length === 2);
  assert.equal(freshCalls, 3);
  assert.equal(loadedUrls[1], 'https://cdn.example/fresh-dead.m3u8');

  // 强刷后的线路仍失败 -> 直接展示失败提示，不再触发第二次 fresh=1
  await new Promise((r) => setTimeout(r, 20));
  hlsInstances[1].emitError({ fatal: true, details: FakeHls.ErrorDetails.MANIFEST_LOAD_ERROR });
  await waitFor(() => !msg.hidden);
  assert.equal(freshCalls, 3);
});

for (const [title, firstHost, latest, click] of [
  ['同源同线路换址后只标记旧 URL 失败并播放新 URL', 's1.example', 'new'],
  ['旧线路移除后，自动切到 B 时从列表清掉 A', 's2.example', 'b'],
  ['旧线路移除后，手动切到 B 时从列表清掉 A', 's2.example', 'b', true],
  ['旧线路移除且没有回退目标时，停止并从列表清掉 A', 's2.example', ''],
]) test(`play.js ${title}`, async (t) => {
  const { FakeHls, hlsInstances, loadedUrls, msg, src, status } = setupPlayEnv(t);
  // 预置 5 小时前旧缓存（超过 PLAY_FRESH 4h、在 RESULT_KEEP 24h 内）：会先用旧缓存 A 起播，再后台重查
  await idb.set('cache', 'u1:m2:42', {
    at: Date.now() - 5 * 3600 * 1000,
    partial: false,
    subSig: SUB_SIG,
    entries: [{
      key: 's1', name: '一号源', status: 'ok', ms: 20,
      item: { name: '雾港', lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/a.m3u8' }] }] },
      message: '', hidden: '',
    }],
  });
  await idb.set('kv', 'u1:last:m:42', { source: 's1', line: '主线' });

  let releaseFirst, releaseRest;
  const firstGate = new Promise((r) => { releaseFirst = r; });
  const restGate = new Promise((r) => { releaseRest = r; });
  t.after(() => { releaseFirst(); releaseRest(); });
  globalThis.fetch = async (url) => {
    const raw = String(url);
    if (!raw.startsWith('/api/relay')) return new Response('#EXTM3U\n#EXTINF:5,\nhttps://cdn.example/s.ts', { status: 200 });
    if (relayTarget(raw).hostname === firstHost) {
      await firstGate;
      if (latest) return vodResponse([1], latest);
    } else {
      await restGate;
    }
    return Response.json({ code: 1, list: [] });
  };

  await import('../static/js/pages/play.js?case=' + Math.random());
  await waitFor(() => loadedUrls.length === 1);
  assert.equal(loadedUrls[0], 'https://cdn.example/a.m3u8');
  const cachedButton = src.children[0];
  releaseFirst();
  await waitFor(() => src.children.length === (latest ? 2 : 1) && src.children[0] !== cachedButton);

  const error = { fatal: true, details: FakeHls.ErrorDetails.MANIFEST_LOAD_ERROR };
  if (click) {
    const target = src.children.find((button) => button.getAttribute('aria-checked') === 'false');
    assert.ok(target);
    src.events.click[0]({ target: { closest: () => target } });
  } else {
    hlsInstances[0].emitError(error);
  }
  assert.equal(hlsInstances[0].destroyed, true);
  assert.equal(src.children.length, latest ? 1 : 0); // 其余源仍在查询，旧地址已不可选
  if (latest) {
    await waitFor(() => loadedUrls.length === 2);
    assert.equal(loadedUrls[1], `https://cdn.example/${latest}1.m3u8`);
    hlsInstances[0].emitError(error); // 旧播放器迟到的错误不能使新播放器回退
    assert.equal(hlsInstances[1].destroyed, undefined);
    assert.equal(src.children[0].getAttribute('aria-checked'), 'true');
  }

  releaseRest();
  await waitFor(() => status.textContent !== '正在查询…');
  assert.equal(msg.hidden, Boolean(latest));
  assert.equal(loadedUrls.length, latest ? 2 : 1);
});

function setupCastEnv(t) {
  const env = setupPlayEnv(t);
  const { video, vpSub } = env;
  const remote = video.remote = new FakeEl('remote', { state: 'disconnected' });
  const connect = () => {
    remote.state = 'connected';
    remote.events.connect[0]();
  };
  remote.prompt = async () => connect();
  const disconnect = () => {
    remote.state = 'disconnected';
    remote.events.disconnect[0]();
  };
  const panel = vpSub['#vp-cast'] = new FakeEl();
  const status = vpSub['#vp-cast-status'] = new FakeEl();
  vpSub['#vp-cast-help'] = new FakeEl();
  panel.querySelector = () => new FakeEl('button');
  panel.showModal = () => { panel.open = true; };
  panel.close = () => { panel.open = false; panel.events.close[0](); };
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { userAgent: 'Android Chrome', onLine: true } });
  globalThis.location.search += '&src=s1';
  return { ...env, remote, connect, disconnect, panel, castStatus: status };
}

test('play.js 暂停时点按 ±5 秒，安卓投屏无设备、重试、断开和原生播放失败都不回退或误换源', async (t) => {
  const { video, press, loadedUrls, msg, remote, connect, disconnect, panel, castStatus } = setupCastEnv(t);
  let attempts = 0;
  remote.prompt = async () => {
    if (++attempts === 1) throw new DOMException('No devices', 'NotFoundError');
    connect();
  };
  globalThis.fetch = async (url) => {
    if (!String(url).startsWith('/api/relay')) return new Response('', { status: 404 });
    return relayTarget(url).hostname === 's1.example' ? vodResponse([1], 'a') : Response.json({ code: 1, list: [] });
  };
  await import('../static/js/pages/play.js?case=' + Math.random());
  await waitFor(() => loadedUrls.length === 1);
  Object.assign(video, { duration: 120, currentTime: 112, readyState: 4, play: () => assert.fail('暂停时不应自动开播') });
  press('back');
  assert.equal(video.currentTime, 107);
  press('fwd');
  assert.equal(video.currentTime, 112);
  const metadata = () => {
    video.currentTime = 0;
    for (const fn of video.events.loadedmetadata) fn();
  };
  press('cast');
  press('cast');
  metadata();
  assert.equal(video.currentTime, 112);
  await waitFor(() => panel.open);
  assert.match(castStatus.textContent, /未找到/);
  press('cast');
  assert.equal(attempts, 2);
  assert.equal(panel.open, false);
  video.currentTime = 3;
  disconnect();
  await waitFor(() => loadedUrls.length === 2);
  metadata();
  assert.equal(video.currentTime, 3);
  press('cast');
  video.currentTime = 0;
  video.error = { code: 4 };
  video.events.error[0]();
  video.error = null;
  await waitFor(() => loadedUrls.length === 3);
  metadata();
  assert.equal(video.currentTime, 3);
  assert.equal(msg.hidden, true);
  assert.equal(new Set(loadedUrls).size, 1);
});

async function setupCastLines(t, resume = 0) {
  const env = setupCastEnv(t);
  const { video, src } = env;
  document.getElementById('pl').dataset.positions = JSON.stringify([{ season: 1, episode: 1, position: resume }]);
  globalThis.fetch = async (url) => {
    if (!String(url).startsWith('/api/relay')) return new Response('', { status: 404 });
    const host = relayTarget(url).hostname;
    if (host === 's1.example') return vodResponse([1], 'a', 'mp4');
    if (host === 's2.example') return vodResponse([1], 'b');
    return Response.json({ code: 1, list: [] });
  };
  await import('../static/js/pages/play.js?cast-switch=' + Math.random());
  await waitFor(() => video.src?.endsWith('.mp4') && src.children.length === 2);
  const changeLine = () => {
    const target = src.children.find((button) => button.getAttribute('aria-checked') === 'false');
    src.events.click[0]({ target: { closest: () => target } });
  };
  return { ...env, changeLine };
}

for (const [scenario, ready, casting, expected] of [
  ['投屏回到片头切线，加载前断开', true, true, 0],
  ['普通播放回到片头切线', true, false, 0],
  ['首条线路尚未加载就切线', false, false, 42],
]) test(`play.js ${scenario}，从 ${expected} 秒播放`, async (t) => {
  const { video, loadedUrls, press, changeLine, disconnect } = await setupCastLines(t, 42);
  video.duration = 120;
  video.readyState = ready ? 4 : 0;
  if (ready) {
    video.events.loadedmetadata[0]();
    assert.equal(video.currentTime, 42);
    if (casting) press('cast');
    video.currentTime = 0;
  }
  changeLine();
  video.readyState = 0;
  if (casting) disconnect();
  await waitFor(() => loadedUrls.length === 1);
  video.readyState = 4;
  video.events.loadedmetadata[0]();
  assert.equal(video.currentTime, expected);
});

test('play.js 投屏中 MP4 和 HLS 互切，断开时按当前线路恢复，后续自动换线保留投屏错误', async (t) => {
  const { video, changeLine, loadedUrls, press, disconnect, panel, castStatus, FakeHls, hlsInstances } = await setupCastLines(t);
  Object.assign(video, { duration: 120, currentTime: 30, readyState: 4 });
  press('cast');
  changeLine();
  assert.match(video.src, /b1\.m3u8$/);
  assert.equal(loadedUrls.length, 0);
  video.currentTime = 87;
  disconnect();
  await waitFor(() => loadedUrls.length === 1);
  assert.match(loadedUrls[0], /b1\.m3u8$/);
  const metadata = () => video.events.loadedmetadata[0]();
  video.currentTime = 0;
  metadata();
  assert.equal(video.currentTime, 87);
  press('cast');
  metadata();
  changeLine();
  let reloads = 0;
  const mp4 = video.src;
  Object.defineProperty(video, 'src', { configurable: true, get: () => mp4, set: () => { reloads++; } });
  disconnect();
  assert.equal(reloads, 0);
  assert.match(mp4, /a1\.mp4$/);
  delete video.src;
  changeLine();
  await waitFor(() => loadedUrls.length === 2);
  press('cast');
  video.error = { code: 4 };
  video.events.error[0]();
  video.error = null;
  await waitFor(() => loadedUrls.length === 3);
  assert.equal(panel.open, true);
  const failure = castStatus.textContent;
  hlsInstances[2].emitError({ fatal: true, details: FakeHls.ErrorDetails.MANIFEST_LOAD_ERROR });
  assert.match(video.src, /a1\.mp4$/);
  assert.equal(panel.open, true);
  assert.equal(castStatus.textContent, failure);
});

test('play.js 静音后键盘调低或下滑不覆盖音量，取消静音能恢复', async (t) => {
  const { video, key, press, loadedUrls, vp } = setupPlayEnv(t);
  globalThis.fetch = async () => vodResponse([1]);
  await import('../static/js/pages/play.js?muted-volume');
  await waitFor(() => loadedUrls.length > 0);
  video.volume = 0.8;
  key('m');
  key('ArrowDown');
  assert.equal(video.muted, true);
  press('mute');
  assert.equal(video.muted, false);
  assert.equal(video.volume, 0.8);
  document.fullscreenElement = vp;
  vp.setPointerCapture = () => {};
  const style = globalThis.getComputedStyle;
  globalThis.getComputedStyle = (el) => el.style;
  t.after(() => { if (style) globalThis.getComputedStyle = style; else delete globalThis.getComputedStyle; });
  press('mute');
  const ev = { pointerType: 'touch', pointerId: 1, target: vp, clientX: 80, clientY: 20 };
  vp.events.pointerdown[0](ev);
  vp.events.pointermove[0]({ ...ev, clientY: 60 });
  vp.events.pointerup[0](ev);
  key('m');
  assert.equal(video.muted, false);
  assert.equal(video.volume, 0.8);
  key('ArrowUp');
  assert.equal(video.volume, 0.9);
});

test('play.js 只读音量设备首次上调和下调都提示使用设备音量键', async (t) => {
  const { video, key, vpSub, loadedUrls } = setupPlayEnv(t);
  globalThis.fetch = async () => vodResponse([1]);
  Object.defineProperty(video, 'volume', { get: () => 1, set() {} });
  const create = document.createElement;
  document.createElement = (tag) => tag === 'video' ? video : create(tag);
  await import('../static/js/pages/play.js?readonly-volume');
  await waitFor(() => loadedUrls.length > 0);
  for (const direction of ['ArrowUp', 'ArrowDown', 'ArrowUp']) {
    key(direction);
    assert.match(vpSub['#vp-hint'].textContent, /设备音量键/);
  }
});

test('play.js 切到等待 hls.js 的线路前取消原生 MP4，支持后续来回切换', async (t) => {
  const { video, src, hlsInstances, loadedUrls, finishHls } = setupPlayEnv(t, { deferHls: true });
  const mp4 = 'https://cdn.example/a1.mp4';
  const hls = 'https://cdn.example/b1.m3u8';
  let nativeLoads = 0;
  Object.defineProperty(video, 'src', { set: (url) => video.setAttribute('src', url) });
  video.load = () => { assert.equal(video.hasAttribute('src'), false); nativeLoads++; };
  globalThis.location.search += '&src=s1';
  globalThis.fetch = async (url) => {
    if (!String(url).startsWith('/api/relay')) return new Response('', { status: 404 });
    const host = relayTarget(url).hostname;
    if (host === 's1.example') return vodResponse([1], 'a', 'mp4');
    if (host === 's2.example') return vodResponse([1], 'b');
    return Response.json({ code: 1, list: [] });
  };

  await import('../static/js/pages/play.js?native-before-hls');
  await waitFor(() => video.getAttribute('src') === mp4 && src.children.length === 2);
  const clickOther = () => {
    const target = src.children.find((button) => button.getAttribute('aria-checked') === 'false');
    src.events.click[0]({ target: { closest: () => target } });
  };
  assert.equal(nativeLoads, 0);
  clickOther();
  assert.equal(nativeLoads, 1);
  assert.deepEqual(loadedUrls, []);
  clickOther(); // 播放器仍无 src，撤回还没起播的 B
  assert.equal(nativeLoads, 1);
  assert.equal(video.getAttribute('src'), mp4);
  clickOther();
  assert.equal(nativeLoads, 2);
  finishHls();
  await waitFor(() => loadedUrls.length > 0);
  assert.deepEqual(loadedUrls, [hls]);
  clickOther();
  assert.equal(hlsInstances[0].destroyed, true);
  assert.equal(nativeLoads, 2);
  assert.equal(video.getAttribute('src'), mp4);
});

test('全源冷却换页后继续轮换到第 3 家，恢复后重新启用', async () => {
  const future = Date.now() + 3600 * 1000;
  await idb.set('kv', 'u1:health', Object.fromEntries(SUB.sources.map((s) => [sources.healthKey(s), { ok: 0, fail: 3, ms: 0, streak: 3, until: future }])));

  const rounds = [];
  let s3Ok = false;
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    rounds.at(-1).push(host);
    if (s3Ok && host === 's3.example') return vodResponse([1]);
    return new Response('err', { status: 502 });
  };

  for (let i = 0; i < 3; i++) {
    rounds.push([]);
    // 每页重新加载 JS 模块，但共享同一账号的 IndexedDB。
    const page = await import(`../static/js/core/sources.js?cooldownPage=${i}`);
    await page.searchAll(`词${i}`, () => {});
  }
  assert.deepEqual(rounds, [['s1.example', 's2.example'], ['s3.example', 's1.example'], ['s2.example', 's3.example']]);

  // s3 恢复后，最多两轮即可探测到 s3 并补查全部源，随后 s3 恢复可用
  s3Ok = true;
  let expanded = false;
  for (let i = 0; i < 2; i++) {
    rounds.push([]);
    await sources.searchAll(`恢复${i}`, () => {});
    if (rounds.at(-1).length === 3) { expanded = true; break; }
  }
  assert.equal(expanded, true);
  assert.equal((await sources.getSources()).some((s) => s.key === 's3'), true);
});

test('播放缓存缺集且指定首选源时，全源冷却仍只走两家探测', async () => {
  const future = Date.now() + 3600 * 1000;
  const health = Object.fromEntries(SUB.sources.map((s) => [sources.healthKey(s), { ok: 0, fail: 3, ms: 0, streak: 3, until: future }]));
  await idb.set('kv', 'u1:health', health);
  await idb.set('cache', 'u1:m2:42', {
    at: Date.now(), partial: true, subSig: SUB_SIG,
    entries: [{
      key: 's3', status: 'ok', ms: 10,
      item: { lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/ep1.m3u8' }] }] },
    }],
  });
  const calls = [];
  globalThis.fetch = async (url) => {
    calls.push(relayTarget(url).hostname);
    return new Response('unavailable', { status: 503 });
  };

  const res = await sources.findForMedia(MEDIA, {
    freshMs: sources.PLAY_FRESH,
    preferred: 's3',
    hasPlayable: (entries) => entries.some((e) => e.item?.lines.some((l) => l.episodes.some((ep) => ep.number === 2))),
  });
  assert.deepEqual(calls, ['s1.example', 's2.example']);
  assert.equal(res.entries.length, 2);
  assert.deepEqual(await idb.get('kv', 'u1:health'), health);

  const nextPage = await import('../static/js/core/sources.js?afterPlayback');
  await nextPage.searchAll('下一页', () => {});
  assert.deepEqual(calls.slice(2), ['s3.example', 's1.example']);
});

test('换址和删源会清理旧健康记录，旧地址迟到的响应不会写回', async () => {
  let hangOld = false;
  let releaseLate;
  const lateGate = new Promise((r) => { releaseLate = r; });
  const calls = [];
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    calls.push(host);
    if (host === 's1-old.example') {
      if (hangOld) {
        await lateGate;
        return new Response('err', { status: 500 });
      }
      return new Response('err', { status: 500 });
    }
    return vodResponse([1, 2]);
  };

  const oldS1 = { key: 's1', name: '一号源', api: 'https://s1-old.example/api.php/provide/vod/' };
  const [s2, s3] = SUB.sources.slice(1);
  const s2Key = sources.healthKey(s2);
  const stats = { ok: 1, fail: 0, ms: 10, streak: 0, until: 0 };
  await sources.saveSubscription({ ...SUB, sources: [oldS1, s2, s3] });
  await idb.set('kv', 'u1:health', { [s2Key]: stats, [sources.healthKey(s3)]: stats, s1: stats });
  for (let i = 0; i < 3; i++) await assert.rejects(() => sources.querySource(oldS1, '雾港'));
  assert.equal((await idb.get('kv', 'u1:health'))[sources.healthKey(oldS1)].streak, 3);

  // 发起一个在途旧请求，随后将订阅里的 s1 保留 key 换成新地址
  hangOld = true;
  const lateReq = sources.querySource(oldS1, '雾港').catch(() => {});
  const newS1 = { key: 's1', name: '一号源', api: 'https://s1-new.example/api.php/provide/vod/' };
  const otherPage = await import('../static/js/core/sources.js?subscription-change');
  await otherPage.saveSubscription({ ...SUB, sources: [newS1, s2] });
  assert.deepEqual(await idb.get('kv', 'u1:health'), { [s2Key]: stats });

  // 新地址不继承旧地址冷却，且旧地址迟到错误也不污染新地址
  assert.equal((await sources.getSources()).some((s) => s.key === 's1'), true);
  releaseLate();
  await lateReq;
  assert.deepEqual(await idb.get('kv', 'u1:health'), { [s2Key]: stats });

  calls.length = 0;
  const res = await sources.findForMedia(MEDIA);
  assert.deepEqual(calls.sort(), ['s1-new.example', 's2.example']);
  assert.equal(res.entries.find((e) => e.key === 's1').status, 'ok');
});

test('旧页面开始写健康统计后，新的订阅清理不会被旧快照覆盖', async (t) => {
  const oldSource = SUB.sources[0];
  const oldKey = sources.healthKey(oldSource);
  const keptKey = sources.healthKey(SUB.sources[1]);
  const kept = { ok: 1, fail: 0, ms: 10, streak: 0, until: 0 };
  await idb.set('kv', 'u1:health', { [keptKey]: kept });
  globalThis.fetch = async () => vodResponse([1]);

  const get = Map.prototype.get;
  let committed;
  t.after(() => { Map.prototype.get = get; });
  Map.prototype.get = function (key) {
    const value = get.call(this, key);
    if (key === 'u1:subscription' && committed === undefined) {
      queueMicrotask(() => {
        // 模拟另一页提交订阅和健康清理，必须等这次已开始的读写结束。
        const health = { ...get.call(this, 'u1:health') };
        committed = health[oldKey]?.ok ?? 0;
        delete health[oldKey];
        this.set('u1:subscription', { ...SUB, sources: SUB.sources.slice(1) });
        this.set('u1:health', health);
      });
    }
    return value;
  };

  await sources.querySource(oldSource, '雾港');
  assert.equal(committed, 1);
  assert.deepEqual(await idb.get('kv', 'u1:health'), { [keptKey]: kept });
});

test('detail.js BFCache 恢复未完成强刷查询时保留 force=true', async (t) => {
  trackTimers(t);
  const prevAdd = globalThis.addEventListener;
  const prevMatchMedia = globalThis.matchMedia;
  const prevNav = Object.getOwnPropertyDescriptor(globalThis, 'navigator');
  t.after(() => {
    if (prevAdd === undefined) delete globalThis.addEventListener; else globalThis.addEventListener = prevAdd;
    if (prevMatchMedia === undefined) delete globalThis.matchMedia; else globalThis.matchMedia = prevMatchMedia;
    if (prevNav) Object.defineProperty(globalThis, 'navigator', prevNav); else delete globalThis.navigator;
  });

  const winEvents = {};
  globalThis.addEventListener = (type, fn) => { (winEvents[type] ??= []).push(fn); };
  globalThis.matchMedia = () => ({ matches: true });
  Object.defineProperty(globalThis, 'navigator', { configurable: true, get: () => ({ userAgent: 'Chrome', onLine: true, connection: { saveData: true } }) });

  const main = new FakeEl('main');
  main.dataset.media = JSON.stringify(MEDIA);
  const srcList = new FakeEl('div');
  const srcStatus = new FakeEl('span');
  const playLink = new FakeEl('a', { href: 'https://moovie.test/play/42?s=1&e=1' });
  const rowHead = new FakeEl('div');
  rowHead.insertBefore = (el) => { rowHead.children.push(el); return el; };
  globalThis.document = {
    body: { dataset: { user: '1' } },
    hidden: false,
    getElementById: (id) => (id === 'src-list' ? srcList : id === 'src-status' ? srcStatus : null),
    querySelector: (sel) => (sel === 'main.detail' ? main : sel === '[data-play]' ? playLink : sel === '#sources .row-head' ? rowHead : null),
    createElement: (tag) => new FakeEl(tag),
    createElementNS: (_, tag) => new FakeEl(tag),
    addEventListener() {},
  };

  let holdSlow = false;
  let releaseSlow;
  let slowGate = new Promise((r) => { releaseSlow = r; });
  const freshSeen = [];
  globalThis.fetch = async (url, opts = {}) => {
    const raw = String(url);
    if (!raw.startsWith('/api/relay')) return new Response('#EXTM3U\n#EXTINF:5,\nhttps://cdn.example/s.ts', { status: 200 });
    const u = new URL(raw, 'https://moovie.test');
    const host = new URL(u.searchParams.get('url')).hostname;
    if (holdSlow) {
      freshSeen.push({ host, fresh: u.searchParams.get('fresh') });
      if (host !== 's1.example') {
        await new Promise((resolve, reject) => {
          opts.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')), { once: true });
          slowGate.then(resolve);
        });
      }
    }
    return vodResponse([1]);
  };

  await import('../static/js/pages/detail.js?case=' + Math.random());
  await waitFor(() => srcStatus.textContent.includes('3 个源可以播放'));

  // 点击"重新查询"触发 force=true，未查完前离开页面再经 BFCache 恢复
  holdSlow = true;
  const refreshBtn = rowHead.children.find((el) => el.textContent === '重新查询');
  assert.ok(refreshBtn);
  refreshBtn.events.click[0]();
  await waitFor(() => freshSeen.some((x) => x.host === 's1.example' && x.fresh === '1'));
  await new Promise((r) => setTimeout(r, 10));

  for (const fn of winEvents.pagehide ?? []) fn();
  freshSeen.length = 0;
  slowGate = Promise.resolve();
  for (const fn of winEvents.pageshow ?? []) fn({ persisted: true });
  await waitFor(() => freshSeen.length === 3 && srcStatus.textContent.includes('3 个源可以播放'));
  assert.equal(freshSeen.every((x) => x.fresh === '1'), true);
  await new Promise((r) => setTimeout(r, 20));
  for (const fn of winEvents.pagehide ?? []) fn();
});

test('首选源返回 503 后本轮只请求和计数 1 次', async () => {
  const calls = [];
  globalThis.fetch = async (url) => {
    const host = relayTarget(url).hostname;
    calls.push(host);
    if (host === 's1.example') return new Response('unavailable', { status: 503 });
    return vodResponse([1, 2]);
  };

  await idb.set('cache', 'u1:m2:42', {
    at: Date.now() - 1000,
    partial: false,
    subSig: SUB_SIG,
    entries: SUB.sources.map((s) => ({
      key: s.key,
      name: s.name,
      status: 'ok',
      ms: 20,
      item: { name: '雾港', lines: [{ name: '主线', episodes: [{ number: 1, url: 'https://cdn.example/1.m3u8' }, { number: 2, url: 'https://cdn.example/2.m3u8' }] }] },
      message: '',
      hidden: '',
    })),
  });

  const hasEp3 = (entries) => entries.some((e) => e.status === 'ok' && e.item.lines.some((l) => l.episodes.some((x) => x.number === 3)));
  const res = await sources.findForMedia(MEDIA, {
    freshMs: sources.PLAY_FRESH,
    preferred: 's1',
    hasPlayable: hasEp3,
  });

  assert.equal(calls.filter((h) => h === 's1.example').length, 1);
  assert.equal(calls.length, 3);
  assert.equal(res.entries.find((e) => e.key === 's1').status, 'error');
  const health = await idb.get('kv', 'u1:health');
  const s1Stats = health[sources.healthKey(SUB.sources[0])];
  assert.equal(s1Stats.fail, 1);
  assert.equal(s1Stats.streak, 1);
});

test('外部订阅使用后端解析结果，强制刷新绕过中转缓存，失败保留旧列表', async () => {
  const url = 'https://config.example/sub.json';
  const requests = [];
  let fail = false;
  globalThis.fetch = async (path) => {
    const request = new URL(path, location.href);
    assert.equal(request.pathname, '/api/subscription/read');
    assert.equal(request.searchParams.get('url'), url);
    requests.push(request.searchParams.get('fresh'));
    if (fail) return Response.json({ error: 'TVBox 多仓配置暂不支持' }, { status: 422 });
    return Response.json({ sources: SUB.sources, errors: ['跳过一个爬虫站点'] });
  };
  await sources.setSubscription(url);
  assert.deepEqual((await sources.getSubscription()).sources, SUB.sources);
  assert.equal((await sources.getSubscription()).errors[0], '跳过一个爬虫站点');
  await sources.refreshSubscription();
  assert.deepEqual(requests, [null]);
  fail = true;
  await assert.rejects(sources.refreshSubscription({ force: true }), /多仓配置/);
  assert.deepEqual(requests, [null, '1']);
  assert.deepEqual((await sources.getSubscription()).sources, SUB.sources);
});
