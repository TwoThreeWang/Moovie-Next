// 和本站服务器通信的小工具，以及几个全站通用的界面函数。

export const csrfToken = () => document.querySelector('meta[name="csrf-token"]')?.content ?? '';

/** 当前登录用户的 ID（字符串）。未登录时为空字符串。本地数据都按用户分开存放。 */
export const userId = () => (typeof document !== 'undefined' ? (document.body?.dataset?.user ?? '') : '');

/** 本地存储用的 key：加上用户前缀，同一台设备上的不同账号互不影响。 */
export const userKey = (name) => `u${userId()}:${name}`;

/** 为动态加载的静态资源附上服务端注入的版本号 ?v=<assetV>，兼容无 DOM 测试环境。 */
export function assetURL(path) {
  const v = typeof document !== 'undefined' ? (document.body?.dataset?.v ?? '') : '';
  if (!v) return path;
  return `${path}${path.includes('?') ? '&' : '?'}v=${encodeURIComponent(v)}`;
}

const POSTER_KEY = 'mv:poster';
const POSTER_IMG_RE = /^\/img\/[A-Za-z0-9_-]+$/;
const POSTER_Q_RE = /^\?[A-Za-z0-9_=&%-]+$/;

/** 点击作品链接跳往 /m/:id 前，把当前渲染好的同源海报 currentSrc 暂存给详情页作过渡底图。 */
export function savePosterPreview(link, { card = null, origin = typeof location !== 'undefined' ? location.origin : '', storage, now = Date.now() } = {}) {
  const store = () => { try { return storage !== undefined ? storage : globalThis.sessionStorage; } catch { return null; } };
  const clear = () => { try { store()?.removeItem(POSTER_KEY); } catch { /* 禁用存储时忽略 */ } };
  const match = /^\/m\/(\d+)$/.exec(link?.pathname ?? '');
  if (!match || !origin || link.origin !== origin) { clear(); return null; }
  const id = match[1];
  let img = null;
  if (link.id === 'sheet-detail') {
    const cardMatch = /^\/m\/(\d+)$/.exec(card?.pathname ?? '');
    const cardId = card?.dataset?.id || cardMatch?.[1] || '';
    if (card && cardId === id && (!cardMatch || cardMatch[1] === id)) img = card.querySelector?.('img') ?? null;
  } else {
    img = link.querySelector?.('img') ?? link.closest?.('.slide')?.querySelector?.('.slide-media img') ?? null;
  }
  const raw = img?.complete && img.naturalWidth > 0 && !img.dataset?.fallback ? (img.currentSrc || img.src || '') : '';
  if (!raw) { clear(); return null; }
  let url;
  try { url = new URL(raw, origin); } catch { url = null; }
  if (!url || url.origin !== origin || !POSTER_IMG_RE.test(url.pathname) || !POSTER_Q_RE.test(url.search)
    || !url.searchParams.has('size') || !url.searchParams.has('sig')) {
    clear();
    return null;
  }
  const src = url.pathname + url.search;
  if (src.length > 4096) { clear(); return null; }
  const entry = { id, src, at: now };
  try { store()?.setItem(POSTER_KEY, JSON.stringify(entry)); } catch { return null; }
  return entry;
}

/** 调用本站接口。json 非空时以 JSON 发送。 */
export function api(path, { method = 'GET', json, keepalive = false, headers = {}, signal, cache } = {}) {
  const init = { method, credentials: 'same-origin', keepalive, signal, cache, headers: { 'X-CSRF-Token': csrfToken(), ...headers } };
  if (json !== undefined) {
    init.body = JSON.stringify(json);
    init.headers['Content-Type'] = 'application/json';
  }
  return fetch(path, init);
}

let toastTimer;
/** 在页面底部显示一条短提示。 */
export function toast(message, duration = 2200) {
  const el = document.getElementById('toast');
  if (!el) return;
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), duration);
}

/** 后台同步失败时保留可见提示，不用一闪而过的成功提示掩盖失败。 */
export function showSyncError(message) {
  let el = document.getElementById('account-sync-error');
  if (!el) {
    el = h('p', { id: 'account-sync-error', class: 'flash error', role: 'alert' });
    (document.querySelector('main') ?? document.body).prepend(el);
  }
  el.textContent = '账号同步失败：' + message;
}

/** 创建元素。文字一律走 textContent，资源站返回的内容不会被当成 HTML 解析。 */
export function h(tag, props = {}, ...children) {
  const el = document.createElement(tag);
  for (const [key, value] of Object.entries(props)) {
    if (value === undefined || value === null || value === false) continue;
    if (key === 'class') el.className = value;
    else if (key === 'text') el.textContent = value;
    else if (key === 'dataset') Object.assign(el.dataset, value);
    else if (key.startsWith('on')) el.addEventListener(key.slice(2), value);
    else el.setAttribute(key, value === true ? '' : value);
  }
  for (const child of children.flat()) {
    if (child === null || child === undefined || child === false) continue;
    el.append(child);
  }
  return el;
}

/** 图标（引用页面里的 SVG 符号）。 */
export function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('class', 'i');
  const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
  use.setAttribute('href', '#i-' + name);
  svg.append(use);
  return svg;
}

