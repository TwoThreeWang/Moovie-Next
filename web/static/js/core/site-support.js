import { h } from './api.js';

const REMINDER_KEY = 'mv:supportReminder';
const REMINDER_INTERVAL = 7 * 86400e3;
export const AD_PROVIDER_URL = 'https://a.magsrv.com/ad-provider.js';
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

// 使用两个内容相同的站内小资源做对照。HTTP 错误或超时只算未知，避免把部署或弱网问题当成屏蔽。
async function loadProbe(ad, attempt) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 3000);
  try {
    const response = await fetch(`/static/img/${ad ? 'ads/ad-banner' : 'support-probe'}.svg?check=${attempt}`, { cache: 'no-store', signal: controller.signal });
    return response.ok ? true : null;
  } catch {
    return controller.signal.aborted ? null : false;
  } finally {
    clearTimeout(timer);
  }
}

// 对照相同尺寸的普通元素和常见广告类名元素，识别仅隐藏元素的内容过滤器。
async function cosmeticBlocked() {
  const control = h('div', { 'aria-hidden': 'true' }, '\u00a0');
  const bait = h('div', { class: 'adsbox ad-banner ad-slot ad-unit', 'aria-hidden': 'true' }, '\u00a0');
  for (const el of [control, bait]) {
    Object.assign(el.style, { position: 'absolute', left: '-10000px', top: '0', width: '24px', height: '24px', pointerEvents: 'none' });
    document.body.append(el);
  }
  try {
    await delay(350);
    const hidden = (el) => {
      if (!el.isConnected) return true;
      const style = getComputedStyle(el);
      return style.display === 'none' || style.visibility === 'hidden' || !el.offsetWidth || !el.offsetHeight;
    };
    return !hidden(control) && hidden(bait);
  } finally {
    control.remove();
    bait.remove();
  }
}

// 仅在本地判断；第三方广告无填充、超时或图片失败均不能单独作为屏蔽证据。
export async function detectBlocking({ cosmetic = cosmeticBlocked, probe = loadProbe, online = () => navigator.onLine !== false, pause = delay } = {}) {
  if (!online()) return 'unknown';
  const [cosmeticHit, control, ad] = await Promise.all([cosmetic(), probe(false, 1), probe(true, 1)]);
  if (!online()) return 'unknown';
  if (cosmeticHit) return 'blocked';
  if (control !== true || ad === null) return 'unknown';
  if (ad === true) return 'clear';
  await pause(350);
  const [controlAgain, adAgain] = await Promise.all([probe(false, 2), probe(true, 2)]);
  if (!online() || controlAgain !== true || adAgain === null) return 'unknown';
  return adAgain === false ? 'blocked' : 'clear';
}

/** 判断 ExoClick 队列是否仍未被接管（如广告脚本被重定向到 noop.js）。 */
export function isAdProviderStub(adProvider = window.AdProvider) {
  return Array.isArray(adProvider) && adProvider.push === Array.prototype.push && adProvider.length > 0;
}

/** 结合广告脚本加载结果（noop.js 重定向或直接拦截）判断屏蔽状态，断网时不误报。 */
export async function checkAdScriptState(state, { online = () => navigator.onLine !== false, probe = () => loadProbe(false, 2), isStub = isAdProviderStub } = {}) {
  if (!online()) return 'unknown';
  if (state === 'stub') return isStub() ? 'blocked' : 'clear';
  if (state === 'error') {
    const normal = await probe();
    if (!online() || normal !== true) return 'unknown';
    return 'blocked';
  }
  return 'unknown';
}

function probeAdScript(url = AD_PROVIDER_URL) {
  return new Promise((resolve) => {
    window.AdProvider = [{ serve: {} }];
    const script = document.createElement('script');
    script.async = true;
    script.src = url;
    let settled = false;
    const finish = (state) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      script.remove();
      if (state === 'loaded') resolve('clear');
      else if (state) resolve(checkAdScriptState(state, { isStub: () => isAdProviderStub(window.AdProvider) }));
      else resolve('unknown');
    };
    const timer = setTimeout(() => finish(null), 3000);
    script.addEventListener('load', () => finish(isAdProviderStub(window.AdProvider) ? 'stub' : 'loaded'), { once: true });
    script.addEventListener('error', () => finish('error'), { once: true });
    document.head.append(script);
  });
}

/** 教程页手动重新检测：先跑站内探针，再复用 ad-provider.js 加载/接管检测。 */
export async function recheckBlocking({ local = detectBlocking, adScript = probeAdScript } = {}) {
  const localResult = await local();
  if (localResult === 'blocked') return 'blocked';
  const scriptResult = await adScript();
  if (scriptResult === 'blocked') return 'blocked';
  return localResult === 'clear' && scriptResult === 'clear' ? 'clear' : 'unknown';
}

export function reminderDue(value, now = Date.now()) {
  return value !== 'never' && !(Number(value) > now);
}

function getPreference() {
  try { const value = localStorage.getItem(REMINDER_KEY); if (value !== null) return value; } catch { /* 隐私模式下尝试会话存储 */ }
  try { return sessionStorage.getItem(REMINDER_KEY); } catch { return null; }
}

function remember(value) {
  try { localStorage.setItem(REMINDER_KEY, String(value)); return; } catch { /* 同上 */ }
  try { sessionStorage.setItem(REMINDER_KEY, String(value)); } catch { /* 本页仍只显示一次 */ }
}

/** 广告位在页面上存在（搜索页需先有结果）才检测；右下角提示不会抢焦点或阻断播放。 */
export function initSupportNotice(banner) {
  const d = document;
  const searchBanner = banner.closest('#search-banner');
  const player = d.querySelector('main.pl');
  const video = player?.querySelector('video');
  let attempted = false, scriptChecked = false, blocked = false, checking = false, notice = null;
  const eligible = () => banner.isConnected && !d.prerendering && !d.hidden && !searchBanner?.hidden &&
    !d.fullscreenElement && !d.webkitFullscreenElement && !video?.webkitDisplayingFullscreen &&
    !(player && matchMedia('(orientation: landscape) and (max-height: 520px)').matches);

  function dismiss(never = false) {
    remember(never ? 'never' : Date.now() + REMINDER_INTERVAL);
    blocked = false;
    notice?.remove();
    notice = null;
  }

  async function check(detect = detectBlocking) {
    if (checking) return;
    checking = true;
    try { return await detect(); } catch { return 'unknown'; }
    finally { checking = false; }
  }

  async function maybeShow() {
    if (!eligible() || checking || notice || !reminderDue(getPreference())) return;
    if (!attempted) {
      attempted = true;
      blocked = await check() === 'blocked';
    }
    const adState = banner.dataset.adState;
    if (!blocked && !scriptChecked && eligible() && adState) {
      scriptChecked = true;
      blocked = await check(() => checkAdScriptState(adState)) === 'blocked';
    }
    if (!blocked || notice || !eligible() || !reminderDue(getPreference())) return;
    remember(Date.now() + REMINDER_INTERVAL);
    notice = h('aside', { class: 'support-float', 'aria-label': '支持影牛' },
      h('div', { role: 'status' },
        h('h2', { text: '❤️ 支持影牛继续免费运营' }),
        h('p', { text: '本站的广告可能被屏蔽了。影牛依靠少量广告补贴服务器、带宽等运营成本。广告不会弹窗、自动跳转，也不会覆盖视频画面。如果你喜欢影牛，欢迎将本站加入广告屏蔽工具的白名单。感谢你的支持！' })),
      h('div', { class: 'support-float-actions' },
        h('a', { class: 'btn btn-primary', href: '/support-site', target: '_blank', rel: 'noopener noreferrer', 'data-no-prerender': true, text: '白名单教程' }),
        h('button', { class: 'btn btn-glass', type: 'button', text: '暂不提醒', onclick: () => dismiss() }),
        h('button', { class: 'link-inline support-never', type: 'button', text: '不再提醒', onclick: () => dismiss(true) })));
    d.body.append(notice);
  }

  function sync() {
    if (notice) notice.hidden = !eligible();
    else void maybeShow();
  }

  async function returning() {
    sync();
    if (notice && eligible() && !checking && await check() === 'clear') {
      blocked = false;
      notice?.remove();
      notice = null;
    }
  }

  if (searchBanner) new MutationObserver(sync).observe(searchBanner, { attributes: true, attributeFilter: ['hidden'] });
  new MutationObserver(sync).observe(banner, { attributes: true, attributeFilter: ['data-ad-state'] });
  d.addEventListener('prerenderingchange', sync, { once: true });
  d.addEventListener('fullscreenchange', sync);
  d.addEventListener('webkitfullscreenchange', sync);
  d.addEventListener('visibilitychange', returning);
  video?.addEventListener('webkitbeginfullscreen', sync);
  video?.addEventListener('webkitendfullscreen', sync);
  addEventListener('resize', sync, { passive: true });
  addEventListener('focus', returning);
  addEventListener('pageshow', (event) => { if (event.persisted) returning(); });
  sync();
}
