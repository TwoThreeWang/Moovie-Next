import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

// 在模拟环境里运行 sw.js：假的 caches、fetch 和事件。
function load({ online = true, respond, staticV = 'v1', swVersion = 'v1-abcd', dev = false, stores = new Map() } = {}) {
  const clock = { now: 1_000_000 };
  let isOnline = online;
  let skipWaitingCalls = 0;
  const network = [];
  const listeners = {};
  const self = {
    location: new URL('https://moovie.example/sw.js'),
    addEventListener: (type, fn) => { listeners[type] = fn; },
    skipWaiting: async () => { skipWaitingCalls += 1; },
    clients: { claim: async () => {} },
    registration: { navigationPreload: { enable: async () => {} } },
  };
  const cacheKey = (request) => {
    const u = new URL(typeof request === 'string' ? request : request.url, self.location.origin);
    return u.pathname + u.search;
  };
  const cacheFor = (name) => {
    if (!stores.has(name)) stores.set(name, new Map());
    const store = stores.get(name);
    return {
      addAll: async (urls) => urls.forEach((url) => store.set(url, new Response('cached ' + url))),
      put: async (request, response) => store.set(cacheKey(request), response),
      match: async (request) => {
        const hit = store.get(cacheKey(request));
        return hit ? hit.clone() : undefined;
      },
      keys: async () => [...store.keys()],
    };
  };
  const caches = {
    open: async (name) => cacheFor(name),
    keys: async () => [...stores.keys()],
    delete: async (name) => stores.delete(name),
    match: async (request) => {
      const key = cacheKey(request);
      for (const store of stores.values()) if (store.has(key)) return store.get(key).clone();
      return undefined;
    },
  };
  const context = vm.createContext({
    self, caches, URL, Response, Promise, setTimeout, addEventListener: self.addEventListener,
    Date: { now: () => clock.now },
    fetch: async (request, init) => {
      const url = typeof request === 'string' ? request : request.url;
      network.push(url);
      if (!isOnline) throw new TypeError('offline');
      return respond ? respond(url, init, network.length) : new Response('network');
    },
  });
  const src = fs.readFileSync(new URL('../static/sw.js', import.meta.url), 'utf8')
    .replaceAll('__STATIC_V__', staticV)
    .replaceAll('__SW_VERSION__', swVersion)
    .replaceAll('__DEV__', dev ? 'true' : 'false');
  vm.runInContext(src, context);
  const dispatch = async (type, event) => {
    let responded = null;
    const waits = [];
    listeners[type]({ ...event, waitUntil: (p) => { waits.push(p); }, respondWith: (p) => { responded = p; } });
    if (responded) return await responded;
    await Promise.all(waits);
    return null;
  };
  const request = (url, mode = 'no-cors', cache = 'default') => ({ url, mode, method: 'GET', cache });
  return { dispatch, request, stores, network, clock, setOnline: (v) => { isOnline = v; }, get skipWaitingCalls() { return skipWaitingCalls; } };
}

const immutableResponse = (body = 'network') => new Response(body, {
  headers: { 'Cache-Control': 'public, max-age=31536000, immutable' },
});

test('安装时分桶缓存离线页与静态核心文件；激活时仅清理过期桶和历史单桶', async () => {
  const sw = load({
    staticV: 'v1',
    swVersion: 'v1-site1',
    respond: (url) => ((url.startsWith('/static/') && url.includes('?v=')) || url.startsWith('/static/vendor/') ? immutableResponse('static ' + url) : new Response('shell ' + url)),
  });
  sw.stores.set('moovie-old', new Map([['x', new Response('old')]]));
  sw.stores.set('moovie-shell-old', new Map([['/offline', new Response('old shell')]]));
  sw.stores.set('moovie-static-old', new Map([['/static/css/app.css?v=old', new Response('old static')]]));
  sw.stores.set('other-app', new Map());
  await sw.dispatch('install', {});
  await sw.dispatch('activate', {});
  assert.deepEqual([...sw.stores.keys()].sort(), ['moovie-shell-v1-site1', 'moovie-static-v1', 'other-app']);
  assert.ok(sw.stores.get('moovie-shell-v1-site1').has('/offline'));
  assert.ok(sw.stores.get('moovie-shell-v1-site1').has('/static/img/apple-touch-icon.png'));
  assert.ok(sw.stores.get('moovie-static-v1').has('/static/css/app.css?v=v1'));
  assert.ok(sw.stores.get('moovie-static-v1').has('/static/css/site.css?v=v1'));
  assert.ok(sw.stores.get('moovie-static-v1').has('/static/vendor/htmx-1.9.10.min.js'));
});

test('页面导航走网络，断网时显示离线页', async () => {
  const sw = load({ respond: (url) => new Response(url === '/offline' ? 'cached /offline' : 'network') });
  await sw.dispatch('install', {});
  const page = await sw.dispatch('fetch', { request: sw.request('https://moovie.example/m/1', 'navigate') });
  assert.equal(await page.text(), 'network');

  sw.setOnline(false);
  const fallback = await sw.dispatch('fetch', { request: sw.request('https://moovie.example/m/1', 'navigate') });
  assert.equal(await fallback.text(), 'cached /offline');
});

test('只缓存匹配 STATIC_V 且响应允许 immutable 的静态文件；旧版本、no-cache 和 Dev 不缓存', async () => {
  const immutable = () => immutableResponse('network');
  const sw = load({ staticV: 'v2', swVersion: 'v2-site1', respond: immutable });
  await sw.dispatch('install', {});
  const first = await sw.dispatch('fetch', { request: sw.request('https://moovie.example/static/js/app.js?v=v2') });
  assert.equal(await first.text(), 'network');
  await new Promise((r) => setTimeout(r, 10));
  const before = sw.network.length;
  const second = await sw.dispatch('fetch', { request: sw.request('https://moovie.example/static/js/app.js?v=v2') });
  assert.equal(await second.text(), 'network', '第二次从缓存读');
  assert.equal(sw.network.length, before, '第二次不再请求网络');

  // 旧版本 ?v=old、无 ?v=、接口、跨域请求一律不拦截也不写入缓存
  for (const url of [
    'https://moovie.example/static/js/hls.min.js?v=v1',
    'https://moovie.example/static/js/focus.js?v=old',
    'https://moovie.example/static/js/app.js',
    'https://moovie.example/api/positions',
    'https://source.example/api.php/provide/vod/',
    'https://cdn.example/a.m3u8',
  ]) {
    assert.equal(await sw.dispatch('fetch', { request: sw.request(url) }), null, url);
  }
  assert.equal(sw.stores.get('moovie-static-v2').has('/static/js/hls.min.js?v=v1'), false, '旧版本不得写入 CacheStorage');
  assert.equal(sw.stores.get('moovie-static-v2').has('/static/js/focus.js?v=old'), false, '旧版本不得写入 CacheStorage');

  // 即使 ?v= 匹配当前版本，若响应为 no-cache / no-store / 无 immutable，也不写入缓存
  for (const cc of ['no-cache', 'no-store', 'public, max-age=300', 'public, max-age=31536000, immutable, no-cache']) {
    const swNoCache = load({
      staticV: 'v2',
      swVersion: 'v2-site1',
      respond: (url) => (url === '/offline'
        ? new Response('offline', { headers: { 'Cache-Control': 'no-cache' } })
        : new Response('fresh', { headers: { 'Cache-Control': cc } })),
    });
    await swNoCache.dispatch('install', {});
    await swNoCache.dispatch('fetch', { request: swNoCache.request('https://moovie.example/static/js/focus.js?v=v2') });
    await new Promise((r) => setTimeout(r, 10));
    assert.equal(swNoCache.stores.get('moovie-static-v2').has('/static/js/focus.js?v=v2'), false, cc);
  }

  // Dev 模式下不预缓存静态资源，激活时清理静态桶，fetch 也不拦截 /static/
  const swDev = load({ staticV: 'v2', swVersion: 'v2-dev', dev: true, respond: immutable });
  swDev.stores.set('moovie-static-v2', new Map([['/static/js/app.js?v=v2', immutableResponse('stale')]]));
  await swDev.dispatch('install', {});
  await swDev.dispatch('activate', {});
  assert.deepEqual([...swDev.stores.keys()], ['moovie-shell-v2-dev']);
  assert.deepEqual([...swDev.stores.get('moovie-shell-v2-dev').keys()], ['/offline']);
  assert.equal(await swDev.dispatch('fetch', { request: swDev.request('https://moovie.example/static/js/app.js?v=v2') }), null);

  // 只拦截 GET
  assert.equal(await sw.dispatch('fetch', { request: { url: 'https://moovie.example/static/x.js?v=v2', mode: 'no-cors', method: 'POST' } }), null);
});

test('第三方库（/static/vendor/，文件名带版本号）不带 ?v= 也缓存；响应不允许长缓存时不缓存', async () => {
  const sw = load({ staticV: 'v2', swVersion: 'v2-site1', respond: () => immutableResponse('hls') });
  const url = 'https://moovie.example/static/vendor/hls-1.7.1.min.js';
  assert.equal(await (await sw.dispatch('fetch', { request: sw.request(url) })).text(), 'hls');
  await new Promise((r) => setTimeout(r, 10));
  const before = sw.network.length;
  assert.equal(await (await sw.dispatch('fetch', { request: sw.request(url) })).text(), 'hls', '第二次从缓存读');
  assert.equal(sw.network.length, before, '第二次不再请求网络');

  const plain = load({ staticV: 'v2', swVersion: 'v2-site1', respond: () => new Response('x', { headers: { 'Cache-Control': 'no-cache' } }) });
  await plain.dispatch('fetch', { request: plain.request(url) });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(plain.stores.get('moovie-static-v2')?.has('/static/vendor/hls-1.7.1.min.js') ?? false, false);

  const dev = load({ dev: true, respond: () => immutableResponse('hls') });
  assert.equal(await dev.dispatch('fetch', { request: dev.request(url) }), null, '开发环境不拦截');
});

test('改站名后 SW_VERSION 变化而 STATIC_V 不变：更新离线页且保留 STATIC_CACHE 中的按需静态资源', async () => {
  const stores = new Map();
  let siteTitle = '影牛一号';
  const respond = (url) => {
    if (url === '/offline') return new Response('offline:' + siteTitle, { headers: { 'Cache-Control': 'no-cache' } });
    if (url === '/static/img/apple-touch-icon.png') return new Response('icon');
    return immutableResponse('asset:' + url);
  };

  const sw1 = load({ stores, staticV: 'v1', swVersion: 'v1-site1', respond });
  await sw1.dispatch('install', {});
  await sw1.dispatch('activate', {});
  await sw1.dispatch('fetch', { request: sw1.request('https://moovie.example/static/js/hls.min.js?v=v1') });
  await sw1.dispatch('fetch', { request: sw1.request('https://moovie.example/static/js/focus.js?v=v1') });
  await sleep(10);

  siteTitle = '影牛二号';
  const sw2 = load({ stores, staticV: 'v1', swVersion: 'v1-site2', respond });
  await sw2.dispatch('install', {});
  await sw2.dispatch('activate', {});

  assert.deepEqual([...stores.keys()].sort(), ['moovie-shell-v1-site2', 'moovie-static-v1']);
  assert.deepEqual(sw2.network.sort(), ['/offline', '/static/img/apple-touch-icon.png']);
  assert.equal(await (await stores.get('moovie-shell-v1-site2').get('/offline').clone()).text(), 'offline:影牛二号');
  assert.ok(stores.get('moovie-static-v1').has('/static/js/hls.min.js?v=v1'));
  assert.ok(stores.get('moovie-static-v1').has('/static/js/focus.js?v=v1'));

  const before = sw2.network.length;
  const cachedHls = await sw2.dispatch('fetch', { request: sw2.request('https://moovie.example/static/js/hls.min.js?v=v1') });
  assert.equal(await cachedHls.text(), 'asset:https://moovie.example/static/js/hls.min.js?v=v1');
  assert.equal(sw2.network.length, before, 'STATIC_CACHE 中的按需资源命中缓存不再请求网络');
});

test('跨版本安装遇到旧后端返回 200/no-cache 旧版 CSS 时不写入 STATIC_CACHE，切到新后端后正常缓存', async () => {
  let backend = 'old';
  const sw = load({
    staticV: 'v2',
    swVersion: 'v2-site1',
    respond: (url) => {
      if (url === '/offline' || url === '/static/img/apple-touch-icon.png') {
        return new Response('shell:' + url, { status: 200, headers: { 'Cache-Control': 'no-cache' } });
      }
      if (backend === 'old') {
        return new Response('old-body', { status: 200, headers: { 'Cache-Control': 'no-cache' } });
      }
      return immutableResponse('new-body');
    },
  });

  await sw.dispatch('install', {});
  await sw.dispatch('activate', {});
  assert.ok(sw.stores.get('moovie-shell-v2-site1').has('/offline'));
  const staticStore = sw.stores.get('moovie-static-v2');
  assert.equal(staticStore?.has('/static/css/app.css?v=v2') ?? false, false);
  assert.equal(staticStore?.has('/static/css/site.css?v=v2') ?? false, false);
  assert.equal(staticStore?.has('/static/vendor/htmx-1.9.10.min.js') ?? false, false);

  const oldCss = await sw.dispatch('fetch', { request: sw.request('https://moovie.example/static/css/app.css?v=v2') });
  assert.equal(await oldCss.text(), 'old-body');
  await sleep(10);
  assert.equal(sw.stores.get('moovie-static-v2').has('/static/css/app.css?v=v2'), false, '切换期旧后端 200/no-cache 不写入缓存');

  backend = 'new';
  const newCss = await sw.dispatch('fetch', { request: sw.request('https://moovie.example/static/css/app.css?v=v2') });
  assert.equal(await newCss.text(), 'new-body');
  await sleep(10);
  assert.equal(sw.stores.get('moovie-static-v2').has('/static/css/app.css?v=v2'), true, '切到新后端返回 immutable 后写入缓存');

  const before = sw.network.length;
  const cachedCss = await sw.dispatch('fetch', { request: sw.request('https://moovie.example/static/css/app.css?v=v2') });
  assert.equal(await cachedCss.text(), 'new-body');
  assert.equal(sw.network.length, before, '再次请求直接命中新缓存');
});

test('旧离线页可用 → 新版安装遇到 /offline 返回 503 → 仍能离线打开', async () => {
  const stores = new Map();
  const sw1 = load({
    stores,
    staticV: 'v1',
    swVersion: 'v1-site1',
    respond: (url) => {
      if (url === '/offline') return new Response('old offline shell', { status: 200, headers: { 'Cache-Control': 'no-cache' } });
      if (url === '/static/img/apple-touch-icon.png') return new Response('old-icon', { status: 200 });
      return immutableResponse('v1:' + url);
    },
  });
  await sw1.dispatch('install', {});
  await sw1.dispatch('activate', {});
  assert.equal(sw1.skipWaitingCalls, 1);
  assert.ok(stores.get('moovie-shell-v1-site1')?.has('/offline'));

  const sw2 = load({
    stores,
    staticV: 'v2',
    swVersion: 'v2-site1',
    respond: (url) => {
      if (url === '/offline') return new Response('service unavailable', { status: 503 });
      if (url === '/static/img/apple-touch-icon.png') return new Response('new-icon', { status: 200 });
      return immutableResponse('v2:' + url);
    },
  });
  await assert.rejects(() => sw2.dispatch('install', {}));
  assert.equal(sw2.skipWaitingCalls, 0, '/offline 503 时不得调用 skipWaiting');
  assert.equal(stores.has('moovie-shell-v2-site1'), false, '安装失败不应留下半吊子 SHELL_CACHE');
  assert.ok(stores.get('moovie-shell-v1-site1')?.has('/offline'), '旧版 SHELL_CACHE 应保持可用');

  // 新版未激活，模拟旧版 SW 继续接管，断网导航仍命中旧 /offline
  sw1.setOnline(false);
  const fallback = await sw1.dispatch('fetch', { request: sw1.request('https://moovie.example/m/1', 'navigate') });
  assert.equal(fallback.status, 200);
  assert.equal(await fallback.text(), 'old offline shell');
});

test('/offline 网络异常、非 200 或 no-store 阻断安装；非必需预缓存失败不阻断安装', async () => {
  const cases = [
    ['网络异常', { online: false }],
    ['204 非 200', { respond: (url) => (url === '/offline' ? new Response(null, { status: 204 }) : immutableResponse('ok')) }],
    ['no-store', { respond: (url) => (url === '/offline' ? new Response('no-store', { status: 200, headers: { 'Cache-Control': 'private, no-store' } }) : immutableResponse('ok')) }],
  ];
  for (const [name, opts] of cases) {
    const sw = load({ staticV: 'v2', swVersion: 'v2-fail', ...opts });
    await assert.rejects(() => sw.dispatch('install', {}), name);
    assert.equal(sw.skipWaitingCalls, 0, name + ' 不得调用 skipWaiting');
    assert.equal(sw.stores.has('moovie-shell-v2-fail'), false, name + ' 不得留下半吊子 SHELL_CACHE');
  }

  const swOptionalFail = load({
    staticV: 'v2',
    swVersion: 'v2-ok',
    respond: (url) => {
      if (url === '/offline') return new Response('ok offline', { status: 200, headers: { 'Cache-Control': 'no-cache' } });
      if (url === '/static/img/apple-touch-icon.png') throw new TypeError('icon error');
      if (url.includes('app.css')) return new Response('bad', { status: 503 });
      return new Response('old-backend', { status: 200, headers: { 'Cache-Control': 'no-cache' } });
    },
  });
  await swOptionalFail.dispatch('install', {});
  assert.equal(swOptionalFail.skipWaitingCalls, 1);
  assert.ok(swOptionalFail.stores.get('moovie-shell-v2-ok')?.has('/offline'));
  assert.equal(swOptionalFail.stores.get('moovie-shell-v2-ok')?.has('/static/img/apple-touch-icon.png'), false);
});

// ---------- 预取交接 ----------
const ORIGIN = 'https://moovie.example';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
// 预取（init 带 credentials）立刻回来，导航本身的请求慢 50ms，好看出用的是哪一份
function page(body, { status = 200, type = 'text/html; charset=utf-8', cache, redirected = false, delay = 0, hang = false } = {}) {
  return async () => {
    if (hang) return new Promise(() => {});
    if (delay) await sleep(delay);
    const headers = { 'Content-Type': type };
    if (cache) headers['Cache-Control'] = cache;
    const response = new Response(body, { status, headers });
    if (redirected) Object.defineProperty(response, 'redirected', { value: true });
    return response;
  };
}
function handoff(prefetchResponse = page('prefetched')) {
  return load({ respond: (url, init) => (init?.credentials ? prefetchResponse() : page('network', { delay: 50 })()) });
}
const nav = (sw, path, cache) => sw.dispatch('fetch', { request: sw.request(ORIGIN + path, 'navigate', cache) });
const ask = (sw, path) => sw.dispatch('message', { data: { type: 'prefetch', url: ORIGIN + path } });

test('预取交接：按下链接时取回的页面，打开时直接交出，只用一次', async () => {
  const sw = handoff();
  await ask(sw, '/m/1#cast');
  assert.deepEqual(sw.network, [ORIGIN + '/m/1'], '去掉 # 之后取一次');
  await ask(sw, '/m/1');
  assert.equal(sw.network.length, 1, '同一页有效期内不重复取');
  assert.equal(await (await nav(sw, '/m/1')).text(), 'prefetched');
  assert.equal(await (await nav(sw, '/m/1')).text(), 'network', '第二次打开走网络');
});

test('预取交接：任何一次导航都清空，别的页面的预取不会留到之后', async () => {
  const sw = handoff();
  await ask(sw, '/m/1');
  await ask(sw, '/m/2');
  assert.equal(await (await nav(sw, '/m/2')).text(), 'prefetched');
  assert.equal(await (await nav(sw, '/m/1')).text(), 'network');
});

test('预取交接：写操作清空预取，之后一小段时间内不再预取', async () => {
  const sw = handoff();
  await ask(sw, '/m/1');
  await sw.dispatch('fetch', { request: { url: ORIGIN + '/api/positions', mode: 'cors', method: 'POST' } });
  assert.equal(await (await nav(sw, '/m/1')).text(), 'network');

  const before = sw.network.length;
  await ask(sw, '/m/3');
  assert.equal(sw.network.length, before, '刚写过，不预取');
  sw.clock.now += 3001;
  await ask(sw, '/m/3');
  assert.equal(sw.network.length, before + 1, '过了安静期可以预取');
});

test('预取交接：预取还没回来时发生写操作，结果不用', async () => {
  const sw = handoff(page('prefetched', { delay: 20 }));
  await ask(sw, '/m/1');
  const opening = nav(sw, '/m/1');
  await sw.dispatch('fetch', { request: { url: ORIGIN + '/collections/x', mode: 'navigate', method: 'POST' } });
  assert.equal(await (await opening).text(), 'network');
});

test('预取交接：过期、刷新、不能用的响应都走网络', async () => {
  const expired = handoff();
  await ask(expired, '/m/1');
  expired.clock.now += 10001;
  assert.equal(await (await nav(expired, '/m/1')).text(), 'network', '过期');

  const reload = handoff();
  await ask(reload, '/m/1');
  assert.equal(await (await nav(reload, '/m/1', 'no-cache')).text(), 'network', '刷新');

  for (const [name, options] of [['404', { status: 404 }], ['跳转过', { redirected: true }], ['no-store', { cache: 'private, no-store' }], ['不是 HTML', { type: 'application/json' }]]) {
    const sw = handoff(page('prefetched', options));
    await ask(sw, '/m/1');
    assert.equal(await (await nav(sw, '/m/1')).text(), 'network', name);
  }
});

test('预取交接：预取卡住不拖慢打开', async () => {
  const sw = handoff(page('prefetched', { hang: true }));
  await ask(sw, '/m/1');
  const started = Date.now();
  assert.equal(await (await nav(sw, '/m/1')).text(), 'network');
  assert.ok(Date.now() - started < 500);
});

test('预取交接：播放、登录、后台、通知和跨域的地址不预取', async () => {
  const sw = handoff();
  for (const path of ['/play/1', '/play', '/auth/logout', '/admin', '/admin/users', '/notifications']) await ask(sw, path);
  await sw.dispatch('message', { data: { type: 'prefetch', url: 'https://other.example/m/1' } });
  await sw.dispatch('message', { data: { type: 'prefetch', url: 'not a url' } });
  await sw.dispatch('message', { data: { type: 'other', url: ORIGIN + '/m/1' } });
  assert.deepEqual(sw.network, []);
  await ask(sw, '/players');
  assert.equal(sw.network.length, 1, '只排除整段路径，不误伤 /players');
});
