import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { savePosterPreview } from '../static/js/core/api.js';

function memoryStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    getItem: (k) => (map.has(k) ? map.get(k) : null),
    setItem: (k, v) => map.set(k, String(v)),
    removeItem: (k) => map.delete(k),
    dump: () => Object.fromEntries(map),
  };
}

function loadImageGuardSource() {
  const src = fs.readFileSync(new URL('../../internal/app/modules.go', import.meta.url), 'utf8');
  const start = src.indexOf('const imageGuard = ');
  assert.notEqual(start, -1, 'imageGuard not found in modules.go');
  const end = src.indexOf('\n\nfunc scriptHash', start);
  const block = src.slice(start, end);
  const parts = [...block.matchAll(/`([^`]*)`/g)].map((m) => m[1]);
  assert.ok(parts.length > 0, 'failed to extract imageGuard backtick literals');
  return parts.join('');
}

function runImageGuard({
  pathname = '/m/42',
  storage,
  prerendering = false,
  hero = null,
  now = 1_700_000_005_000,
  opacity = '1',
  transitionProperty = 'opacity',
  transitionDuration = '0.7s',
} = {}) {
  const code = loadImageGuardSource();
  const listeners = new Map();
  const props = new Map();
  const classes = new Set();
  const doc = {
    prerendering,
    documentElement: {
      classList: { add: (c) => classes.add(c) },
      style: {
        setProperty: (k, v) => props.set(k, v),
        removeProperty: (k) => props.delete(k),
        getPropertyValue: (k) => props.get(k) ?? '',
      },
    },
    addEventListener: (type, fn) => {
      if (!listeners.has(type)) listeners.set(type, []);
      listeners.get(type).push(fn);
    },
    querySelector: (sel) => {
      if (sel === '.d-media img') return hero;
      if (sel === '.d-media img.is-loaded' && hero?.classList.contains('is-loaded')) return hero;
      return null;
    },
  };
  const DateMock = Object.assign(function (...args) { return new Date(...args); }, Date, { now: () => now });
  vm.runInNewContext(code, {
    document: doc,
    location: { pathname },
    sessionStorage: storage,
    Date: DateMock,
    getComputedStyle: (img) => {
      assert.equal(img.classList.contains('is-loaded'), true);
      return { opacity, transitionProperty, transitionDuration };
    },
  });
  return {
    classes,
    props,
    fire: (type, event = { target: {} }) => {
      for (const fn of listeners.get(type) ?? []) fn(event);
    },
  };
}

function makeFakeElement(tagName, { id = '', attrs = {}, dataset = {}, children = [] } = {}) {
  const attrMap = new Map(Object.entries(attrs));
  const classSet = new Set();
  const el = {
    tagName,
    id,
    dataset,
    hidden: false,
    children,
    parentElement: null,
    style: { setProperty() {}, removeProperty() {}, getPropertyValue() { return ''; } },
    classList: {
      add: (c) => classSet.add(c),
      remove: (c) => classSet.delete(c),
      toggle: (c, f) => (f ? classSet.add(c) : classSet.delete(c)),
      contains: (c) => classSet.has(c),
    },
    hasAttribute: (k) => attrMap.has(k),
    getAttribute: (k) => (attrMap.has(k) ? attrMap.get(k) : null),
    setAttribute: (k, v) => attrMap.set(k, String(v)),
    removeAttribute: (k) => attrMap.delete(k),
    addEventListener() {},
    append() {},
    querySelector: () => null,
    querySelectorAll: () => [],
    closest: () => null,
  };
  for (const child of children) child.parentElement = el;
  return el;
}

async function mountApp(t, { storageDesc, incompleteImages = [] } = {}) {
  const prev = {
    window: globalThis.window,
    document: globalThis.document,
    location: globalThis.location,
    matchMedia: globalThis.matchMedia,
    requestAnimationFrame: globalThis.requestAnimationFrame,
    scrollTo: globalThis.scrollTo,
    scrollY: globalThis.scrollY,
    innerHeight: globalThis.innerHeight,
    getComputedStyle: globalThis.getComputedStyle,
    HTMLScriptElement: globalThis.HTMLScriptElement,
    localStorage: globalThis.localStorage,
    addEventListener: globalThis.addEventListener,
    sessionStorageDesc: Object.getOwnPropertyDescriptor(globalThis, 'sessionStorage'),
  };

  const docListeners = new Map();
  const winListeners = new Map();
  const addTo = (map) => (type, fn) => {
    if (!map.has(type)) map.set(type, []);
    map.get(type).push(fn);
  };

  const sheetImg = makeFakeElement('IMG', { id: 'sheet-img' });
  const sheetTitle = makeFakeElement('STRONG', { id: 'sheet-title' });
  const sheetMeta = makeFakeElement('SPAN', { id: 'sheet-meta' });
  const sheetPlay = makeFakeElement('A', { id: 'sheet-play' });
  const sheetDetail = makeFakeElement('A', { id: 'sheet-detail' });
  Object.assign(sheetDetail, { origin: 'https://moovie.test', pathname: '/', search: '', hash: '' });
  Object.defineProperty(sheetDetail, 'href', {
    get() { return `https://moovie.test${this.pathname}`; },
    set(v) { const u = new URL(v, 'https://moovie.test'); this.origin = u.origin; this.pathname = u.pathname; },
  });
  const wishBtn = makeFakeElement('BUTTON');
  const removeBtn = makeFakeElement('BUTTON');
  const sheet = makeFakeElement('DIALOG', { id: 'sheet' });
  sheet.open = false;
  sheet.showModal = () => { sheet.open = true; };
  sheet.close = () => { sheet.open = false; };
  sheet.querySelector = (sel) => ({ '[data-sheet="wish"]': wishBtn, '[data-sheet="remove"]': removeBtn }[sel] ?? null);

  const byId = {
    'sheet': sheet,
    'sheet-img': sheetImg,
    'sheet-title': sheetTitle,
    'sheet-meta': sheetMeta,
    'sheet-play': sheetPlay,
    'sheet-detail': sheetDetail,
  };

  globalThis.window = globalThis;
  globalThis.location = new URL('https://moovie.test/');
  globalThis.matchMedia = () => ({ matches: false });
  globalThis.requestAnimationFrame = (fn) => { fn(); return 1; };
  globalThis.scrollTo = () => {};
  globalThis.scrollY = 0;
  globalThis.innerHeight = 800;
  globalThis.getComputedStyle = () => ({ top: '0px' });
  globalThis.HTMLScriptElement = { supports: () => false };
  globalThis.localStorage = memoryStorage();
  globalThis.addEventListener = addTo(winListeners);
  if (storageDesc) Object.defineProperty(globalThis, 'sessionStorage', { configurable: true, ...storageDesc });

  globalThis.document = {
    readyState: 'complete',
    hidden: false,
    referrer: '',
    activeElement: null,
    images: incompleteImages,
    documentElement: makeFakeElement('HTML'),
    body: Object.assign(makeFakeElement('BODY', { dataset: {} }), { append() {} }),
    head: { append() {} },
    getElementById: (id) => byId[id] ?? null,
    querySelector: (sel) => (sel.startsWith('#') ? byId[sel.slice(1)] ?? null : null),
    querySelectorAll: (sel) => {
      if (sel.includes('data-parked-src')) return incompleteImages.filter((el) => el.hasAttribute('data-parked-src'));
      return [];
    },
    createElement: (tag) => makeFakeElement(tag.toUpperCase()),
    createElementNS: (_, tag) => makeFakeElement(tag.toUpperCase()),
    addEventListener: addTo(docListeners),
  };

  t.after(() => {
    for (const [k, v] of Object.entries(prev)) {
      if (k === 'sessionStorageDesc') {
        if (v) Object.defineProperty(globalThis, 'sessionStorage', v);
        else delete globalThis.sessionStorage;
      } else if (v === undefined) delete globalThis[k];
      else globalThis[k] = v;
    }
  });

  await import(`../static/js/app.js?case=${encodeURIComponent(t.name)}-${Math.random()}`);

  return {
    sheet,
    sheetImg,
    sheetDetail,
    dispatchDoc: (type, ev) => { for (const fn of docListeners.get(type) ?? []) fn(ev); },
    dispatchWinClick: (link) => {
      const ev = { defaultPrevented: false, button: 0, metaKey: false, ctrlKey: false, shiftKey: false, altKey: false, target: link };
      for (const fn of winListeners.get('click') ?? []) fn(ev);
    },
  };
}

test('savePosterPreview 捕获同源卡片 currentSrc（含高 DPR thumb）并写入 mv:poster', () => {
  const origin = 'https://moovie.test';
  const storage = memoryStorage();
  const link = {
    origin,
    pathname: '/m/42',
    querySelector: () => ({
      complete: true,
      naturalWidth: 540,
      src: 'https://moovie.test/img/abc123?sig=s1&size=card',
      currentSrc: 'https://moovie.test/img/abc123?sig=s2&size=thumb',
    }),
  };
  const entry = savePosterPreview(link, { origin, storage, now: 12345 });
  assert.deepEqual(entry, { id: '42', src: '/img/abc123?sig=s2&size=thumb', at: 12345 });
  assert.equal(storage.getItem('mv:poster'), JSON.stringify(entry));
});

test('savePosterPreview 支持首页轮播 .slide 与严格校验传入的 sheetCard', () => {
  const origin = 'https://moovie.test';
  const storage = memoryStorage();
  const slideLink = {
    origin,
    pathname: '/m/77',
    querySelector: () => null,
    closest: (sel) => (sel === '.slide' ? {
      querySelector: () => ({ complete: true, naturalWidth: 720, currentSrc: 'https://moovie.test/img/hero77?sig=ok&size=hero' }),
    } : null),
  };
  const entry = savePosterPreview(slideLink, { origin, storage, now: 500 });
  assert.equal(entry?.id, '77');
  assert.equal(entry?.src, '/img/hero77?sig=ok&size=hero');

  // 即使全局存在残留的 #sheet-img，也不得去读面板 DOM；必须从 ID 匹配的 card 读取
  const prevDoc = globalThis.document;
  try {
    globalThis.document = {
      getElementById: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/img/stale?sig=bad&size=thumb' }),
    };
    const sheetDetail = { origin, pathname: '/m/88', id: 'sheet-detail', querySelector: () => null };
    assert.equal(savePosterPreview(sheetDetail, { origin, storage, now: 600 }), null);
    assert.equal(storage.getItem('mv:poster'), null, '未传 card 时不得读 #sheet-img 且需清理旧缓存');

    const mismatchedCard = {
      dataset: { id: '11' },
      pathname: '/m/11',
      querySelector: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/img/card11?sig=ok&size=card' }),
    };
    storage.setItem('mv:poster', '{"id":"11","src":"/img/old?sig=1&size=card","at":1}');
    assert.equal(savePosterPreview(sheetDetail, { card: mismatchedCard, origin, storage, now: 601 }), null);
    assert.equal(storage.getItem('mv:poster'), null, 'card ID 与 #sheet-detail 不一致时清除旧缓存');

    const matchedCard = {
      dataset: { id: '88' },
      pathname: '/m/88',
      querySelector: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/img/card88?sig=ok&size=card' }),
    };
    const okEntry = savePosterPreview(sheetDetail, { card: matchedCard, origin, storage, now: 602 });
    assert.deepEqual(okEntry, { id: '88', src: '/img/card88?sig=ok&size=card', at: 602 });
  } finally {
    if (prevDoc === undefined) delete globalThis.document;
    else globalThis.document = prevDoc;
  }
});

test('先开 A 操作面板再从无海报 B 进详情不会串图，且 A 面板点详情可取到 sheetCard.currentSrc', async (t) => {
  const storage = memoryStorage();
  const env = await mountApp(t, { storageDesc: { value: storage, writable: true } });

  const cardA = makeFakeElement('A', { dataset: { id: '101', title: '作品A', img: 'https://moovie.test/img/a?sig=thumb&size=thumb' } });
  cardA.origin = 'https://moovie.test';
  cardA.pathname = '/m/101';
  cardA.closest = (sel) => (sel === '.card[data-id]' ? cardA : null);
  cardA.querySelector = () => ({
    complete: true,
    naturalWidth: 204,
    currentSrc: 'https://moovie.test/img/a?sig=card&size=card',
  });

  const cardB = makeFakeElement('A', { dataset: { id: '202', title: '无海报B', img: '' } });
  cardB.origin = 'https://moovie.test';
  cardB.pathname = '/m/202';
  cardB.closest = (sel) => (sel === '.card[data-id]' ? cardB : null);
  cardB.querySelector = () => null;

  // 1) 打开 A 的操作面板并点击 #sheet-detail：从 sheetCard 捕获 currentSrc（而非 #sheet-img 的 thumb）
  env.dispatchDoc('contextmenu', { target: cardA, preventDefault() {} });
  assert.equal(env.sheetImg.src, 'https://moovie.test/img/a?sig=thumb&size=thumb');
  env.sheetDetail.closest = (sel) => (sel === 'a[href]' ? env.sheetDetail : null);
  env.dispatchWinClick(env.sheetDetail);
  const savedA = JSON.parse(storage.getItem('mv:poster'));
  assert.equal(savedA.id, '101');
  assert.equal(savedA.src, '/img/a?sig=card&size=card');

  // 2) 关闭 A 面板后再打开无海报 B 的操作面板并点 #sheet-detail：不得复用 A 的图，且清掉 mv:poster
  env.sheet.close();
  env.dispatchDoc('contextmenu', { target: cardB, preventDefault() {} });
  assert.equal(env.sheetImg.hidden, true);
  assert.equal(env.sheetImg.hasAttribute('src'), false);
  env.dispatchWinClick(env.sheetDetail);
  assert.equal(storage.getItem('mv:poster'), null, '无海报作品 B 进入详情必须清除残留的 mv:poster');
});

test('savePosterPreview 拒绝无效图/fallback/跨域/纯文字链接并清理旧缓存', () => {
  const origin = 'https://moovie.test';
  const badCases = [
    { origin, pathname: '/m/42', querySelector: () => null },
    { origin, pathname: '/m/42', querySelector: () => ({ complete: false, naturalWidth: 240, currentSrc: 'https://moovie.test/img/a?sig=1&size=card' }) },
    { origin, pathname: '/m/42', querySelector: () => ({ complete: true, naturalWidth: 0, currentSrc: 'https://moovie.test/img/a?sig=1&size=card' }) },
    { origin, pathname: '/m/42', querySelector: () => ({ complete: true, naturalWidth: 240, dataset: { fallback: '1' }, currentSrc: 'https://moovie.test/img/a?sig=1&size=card' }) },
    { origin, pathname: '/m/42', querySelector: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/static/img/fallback.svg' }) },
    { origin, pathname: '/m/42', querySelector: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://evil.example/img/a?sig=1&size=card' }) },
    { origin, pathname: '/m/42', querySelector: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/img/a?bad=1' }) },
    { origin, pathname: '/list/top', querySelector: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/img/a?sig=1&size=card' }) },
  ];
  for (const link of badCases) {
    const storage = memoryStorage({ 'mv:poster': '{"id":"42","src":"/img/old?sig=1&size=card","at":1}' });
    assert.equal(savePosterPreview(link, { origin, storage, now: 100 }), null);
    assert.equal(storage.getItem('mv:poster'), null, 'must clear stale mv:poster');
  }
});

test('sessionStorage 抛 SecurityError 时 savePosterPreview 不抛异常且不中断 app.js 的 parkImages', async (t) => {
  const secErr = () => Object.assign(new Error('The operation is insecure.'), { name: 'SecurityError' });
  const throwingStorage = {
    getItem() { throw secErr(); },
    setItem() { throw secErr(); },
    removeItem() { throw secErr(); },
  };
  const plainLink = {
    origin: 'https://moovie.test',
    pathname: '/m/42',
    querySelector: () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/img/a?sig=1&size=card' }),
  };
  assert.equal(savePosterPreview(plainLink, { origin: 'https://moovie.test', storage: throwingStorage, now: 100 }), null);

  // 浏览器禁用存储时读取 globalThis.sessionStorage 自身就会抛 SecurityError，仍必须执行 parkImages()
  const pendingImg = makeFakeElement('IMG', {
    attrs: { src: '/img/slow?size=card&sig=1', srcset: '/img/slow?size=card&sig=1 240w' },
  });
  pendingImg.complete = false;
  const env = await mountApp(t, {
    storageDesc: { get() { throw secErr(); } },
    incompleteImages: [pendingImg],
  });

  const cardLink = makeFakeElement('A');
  cardLink.origin = 'https://moovie.test';
  cardLink.pathname = '/m/42';
  cardLink.search = '';
  cardLink.hash = '';
  cardLink.closest = (sel) => (sel === 'a[href]' ? cardLink : null);
  cardLink.querySelector = () => ({ complete: true, naturalWidth: 240, currentSrc: 'https://moovie.test/img/a?sig=1&size=card' });

  assert.doesNotThrow(() => env.dispatchWinClick(cardLink));
  assert.equal(pendingImg.hasAttribute('src'), false, 'parkImages 必须移除未完成图片的 src');
  assert.equal(pendingImg.getAttribute('data-parked-src'), '/img/slow?size=card&sig=1');
  assert.equal(pendingImg.getAttribute('data-parked-srcset'), '/img/slow?size=card&sig=1 240w');
});

test('imageGuard 正确消费预览图、防止刷新复现和跨作品串图，并在 SecurityError 下静默降级', () => {
  const now = 1_700_000_010_000;
  const payload = JSON.stringify({ id: '42', src: '/img/ok42?size=card&sig=abc', at: now - 2000 });
  const storage = memoryStorage({ 'mv:poster': payload });

  // 首次打开：生效并立即清掉 mv:poster
  const first = runImageGuard({ pathname: '/m/42', storage, now });
  assert.equal(first.classes.has('js'), true);
  assert.equal(first.props.get('--d-preview'), 'url("/img/ok42?size=card&sig=abc")');
  assert.equal(storage.getItem('mv:poster'), null);

  // 刷新同页：不再保留 --d-preview
  const refresh = runImageGuard({ pathname: '/m/42', storage, now: now + 500 });
  assert.equal(refresh.props.get('--d-preview'), undefined);

  // 跨作品访问：id 不匹配时拒绝且清掉缓存
  const wrongID = runImageGuard({ pathname: '/m/99', storage: memoryStorage({ 'mv:poster': payload }), now });
  assert.equal(wrongID.props.get('--d-preview'), undefined);

  // 过期条目（> 15s）与非法注入路径都必须被拒绝
  const expired = runImageGuard({ pathname: '/m/42', storage: memoryStorage({ 'mv:poster': JSON.stringify({ id: '42', src: '/img/ok42?size=card&sig=abc', at: now - 20000 }) }), now });
  assert.equal(expired.props.get('--d-preview'), undefined);

  const injected = runImageGuard({ pathname: '/m/42', storage: memoryStorage({ 'mv:poster': JSON.stringify({ id: '42', src: '/img/ok?a=1");background:url(//evil', at: now }) }), now });
  assert.equal(injected.props.get('--d-preview'), undefined);

  // sessionStorage 抛 SecurityError 时静默降级
  const throwing = {
    getItem() { throw Object.assign(new Error('blocked'), { name: 'SecurityError' }); },
    removeItem() { throw Object.assign(new Error('blocked'), { name: 'SecurityError' }); },
  };
  assert.doesNotThrow(() => runImageGuard({ pathname: '/m/42', storage: throwing, now }));
});

test('imageGuard 按大图的实际渲染状态清理预览', async (t) => {
  const now = 1_700_000_010_000;
  const src = '/img/ok42?size=card&sig=abc';
  const preview = `url("${src}")`;
  const setup = (style, image = {}) => {
    const hero = Object.assign(makeFakeElement('IMG'), {
      closest: (sel) => (sel === '.d-media' ? {} : null),
      ...image,
    });
    const storage = memoryStorage({ 'mv:poster': JSON.stringify({ id: '42', src, at: now - 1000 }) });
    const guard = runImageGuard({ storage, now, hero, ...style });
    assert.equal(guard.props.get('--d-preview'), preview);
    return { ...guard, hero };
  };

  await t.test('热缓存图直接显示，load 同步清理', () => {
    const { fire, props, hero } = setup({ opacity: '1', transitionDuration: '0.7s' });
    fire('load', { target: hero });
    assert.equal(hero.classList.contains('is-loaded'), true);
    assert.equal(props.get('--d-preview'), undefined);
  });

  await t.test('慢图渐显时保留底图，opacity transitionend 后清理', () => {
    const { fire, props, hero } = setup({ opacity: '0.35', transitionDuration: '0.7s' });
    fire('load', { target: hero });
    assert.equal(props.get('--d-preview'), preview);
    fire('DOMContentLoaded');
    assert.equal(props.get('--d-preview'), preview);
    fire('transitionend', { propertyName: 'transform', target: hero });
    assert.equal(props.get('--d-preview'), preview);
    fire('transitionend', { propertyName: 'opacity', target: hero });
    assert.equal(props.get('--d-preview'), undefined);
  });

  await t.test('无过渡时长时 load 同步清理', () => {
    const { fire, props, hero } = setup({ opacity: '0', transitionDuration: '0s' });
    fire('load', { target: hero });
    assert.equal(props.get('--d-preview'), undefined);
  });

  await t.test('减少动态效果关闭过渡时，1ms 的全局时长也不影响清理', () => {
    const { fire, props, hero } = setup({ opacity: '0', transitionProperty: 'none', transitionDuration: '0.001s' });
    fire('load', { target: hero });
    assert.equal(props.get('--d-preview'), undefined);
  });

  await t.test('DOMContentLoaded 兜底识别已加载的图和加载失败的图', () => {
    const complete = setup({}, { complete: true, naturalWidth: 720 });
    complete.fire('DOMContentLoaded');
    assert.equal(complete.hero.classList.contains('is-loaded'), true);
    assert.equal(complete.props.get('--d-preview'), undefined);

    const marked = setup();
    marked.hero.classList.add('is-loaded');
    marked.fire('DOMContentLoaded');
    assert.equal(marked.props.get('--d-preview'), undefined);

    const broken = setup({}, { complete: true, naturalWidth: 0 });
    broken.fire('DOMContentLoaded');
    assert.equal(broken.hero.classList.contains('is-loaded'), false);
    assert.equal(broken.props.get('--d-preview'), preview);
  });
});

test('imageGuard 等到预渲染激活才读取预览，已加载的大图跳过预览', () => {
  const now = 1_700_000_010_000;
  const preStorage = memoryStorage();
  const pre = runImageGuard({ storage: preStorage, prerendering: true, now });
  assert.equal(pre.props.get('--d-preview'), undefined);
  preStorage.setItem('mv:poster', JSON.stringify({ id: '42', src: '/img/pre42?size=thumb&sig=s', at: now }));
  pre.fire('prerenderingchange');
  assert.equal(pre.props.get('--d-preview'), 'url("/img/pre42?size=thumb&sig=s")');
  assert.equal(preStorage.getItem('mv:poster'), null);

  const storageLoaded = memoryStorage({ 'mv:poster': JSON.stringify({ id: '42', src: '/img/pre42?size=thumb&sig=s', at: now }) });
  const hero = makeFakeElement('IMG');
  hero.classList.add('is-loaded');
  const preLoaded = runImageGuard({ storage: storageLoaded, prerendering: true, hero, now });
  preLoaded.fire('prerenderingchange');
  assert.equal(preLoaded.props.get('--d-preview'), undefined);
  assert.equal(storageLoaded.getItem('mv:poster'), null);
});
