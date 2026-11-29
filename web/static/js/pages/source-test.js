// 播放源测试页：输入单个苹果 CMS 源地址和搜索词，测试连通性、解析结果和可播链接。
import { h } from '../core/api.js';
import * as sources from '../core/sources.js';

const $ = (id) => document.getElementById(id);
const form = $('source-test-form');
const apiInput = $('test-api');
const kwInput = $('test-kw');
const submitBtn = $('test-submit');
const statusEl = $('test-status');
const metaEl = $('test-meta');
const resultsCard = $('test-results-card');
const resultsEl = $('test-results');
const rawWrap = $('test-raw-wrap');
const rawEl = $('test-raw');
const savedWrap = $('saved-sources-wrap');
const savedSelect = $('saved-sources');

let inflight = null;

function setStatus(text, kind = '') {
  statusEl.textContent = text;
  statusEl.classList.remove('error', 'ok');
  if (kind) statusEl.classList.add(kind);
  statusEl.setAttribute('role', kind === 'error' ? 'alert' : 'status');
}

function formatError(error) {
  if (error?.code === 'timeout') return '请求超时（对方超过 8 秒未响应）';
  if (error?.code === 'network') return '无法连接到对方接口，或地址被拦截';
  if (error?.code === 'http') return `接口返回错误状态（${error.message}）`;
  return error?.message || '测试失败，请检查地址后重试';
}

function renderSavedSources(subscription) {
  if (!savedWrap || !savedSelect || !subscription?.sources?.length) return;
  savedSelect.replaceChildren(
    h('option', { value: '', text: `选择已订阅的源（共 ${subscription.sources.length} 个）` }),
    ...subscription.sources.map((s) => h('option', { value: s.api, text: `${s.name} · ${s.api}` })),
  );
  savedWrap.hidden = false;
  savedSelect.addEventListener('change', () => {
    if (savedSelect.value) apiInput.value = savedSelect.value;
  });
}

function renderItem(item) {
  const totalEpisodes = item.lines.reduce((sum, line) => sum + line.episodes.length, 0);
  const subtitleParts = [
    item.year || '',
    item.typeName,
    item.remarks,
    `${item.lines.length} 条线路 · 共 ${totalEpisodes} 集`,
  ].filter(Boolean);

  const linesBox = h('div', { class: 'src-test-lines' });
  for (const line of item.lines) {
    const shown = line.episodes.slice(0, 20);
    const epList = h('ul', { class: 'src-test-eps' },
      ...shown.map((ep) => {
        const playHref = '/m3u8#' + new URLSearchParams({ u: ep.url });
        return h('li', {},
          h('span', { class: 'src-test-ep-label', text: ep.label }),
          ep.insecure ? h('span', { class: 'tag', text: 'HTTP' }) : null,
          h('code', { class: 'src-test-ep-url', text: ep.url }),
          h('a', { class: 'btn btn-glass src-test-play', href: playHref, target: '_blank', rel: 'noopener noreferrer', text: '试播' }),
        );
      }),
    );
    if (line.episodes.length > shown.length) {
      epList.append(h('li', { class: 'hint', text: `还有 ${line.episodes.length - shown.length} 集未展开` }));
    }
    linesBox.append(
      h('div', { class: 'src-test-line' },
        h('div', { class: 'src-test-line-head' }, h('b', { text: line.name }), h('span', { class: 'hint', text: `${line.episodes.length} 集` })),
        epList,
      ),
    );
  }

  return h('li', { class: 'src-test-item' },
    h('div', { class: 'src-test-head' },
      h('b', { text: item.name }),
      item.doubanId ? h('span', { class: 'tag', text: `豆瓣 ${item.doubanId}` }) : null,
    ),
    h('p', { class: 'hint', text: subtitleParts.join(' · ') }),
    h('details', {}, h('summary', { text: '查看线路与播放地址' }), linesBox),
  );
}

async function runTest(api, kw) {
  inflight?.abort();
  const controller = new AbortController();
  inflight = controller;
  submitBtn.disabled = true;
  resultsCard.hidden = true;
  resultsEl.replaceChildren();
  metaEl.hidden = true;
  metaEl.replaceChildren();
  rawWrap.hidden = true;
  rawWrap.open = false;
  setStatus('正在请求播放源接口…');

  try {
    const res = await sources.testSource(api, kw, { signal: controller.signal });
    if (controller.signal.aborted) return;

    const metaNodes = [
      h('p', { class: 'hint' }, h('span', { text: '请求地址：' }), h('code', { text: res.requestUrl })),
    ];
    if (!res.checked.ok) {
      metaNodes.push(h('p', { class: 'notice', text: '这个源本身是 HTTP 地址：搜索由本站转发，但 HTTPS 网页里如果返回 HTTP 视频流，浏览器可能会拦截播放（电视端不影响）。' }));
    }
    metaEl.replaceChildren(...metaNodes);
    metaEl.hidden = false;

    if (res.preview) {
      rawEl.textContent = res.preview;
      rawWrap.hidden = false;
    }

    if (res.format === 'unknown') {
      setStatus(`接口有响应（${res.ms}ms），但返回内容不是苹果 CMS 的 JSON 或 XML（可能是网页或拦截页）。`, 'error');
      rawWrap.open = true;
      resultsCard.hidden = false;
      return;
    }

    const fmt = res.format.toUpperCase();
    if (res.rawCount === 0) {
      setStatus(`接口连通（${fmt} · ${res.ms}ms），但没有搜到“${kw}”的结果，可以换个常见片名再试。`, 'error');
      resultsCard.hidden = !res.preview;
      return;
    }

    if (res.items.length === 0) {
      setStatus(`接口返回了 ${res.rawCount} 条结果（${fmt} · ${res.ms}ms），但都没有可直接播放的 .m3u8 或 .mp4 线路。`, 'error');
      rawWrap.open = true;
      resultsCard.hidden = false;
      return;
    }

    setStatus(`可用 · ${fmt} · ${res.ms}ms · 返回 ${res.rawCount} 条，可播 ${res.items.length} 条。`, 'ok');
    resultsEl.replaceChildren(...res.items.map(renderItem));
    resultsCard.hidden = false;
  } catch (error) {
    if (controller.signal.aborted) return;
    setStatus(formatError(error), 'error');
  } finally {
    if (inflight === controller) {
      inflight = null;
      submitBtn.disabled = false;
    }
  }
}

form.addEventListener('submit', (ev) => {
  ev.preventDefault();
  const api = apiInput.value.trim();
  const kw = kwInput.value.trim();
  if (!api) { setStatus('请输入播放源地址', 'error'); apiInput.focus(); return; }
  if (!kw) { setStatus('请输入搜索词', 'error'); kwInput.focus(); return; }
  runTest(api, kw);
});

sources.getSubscription().then(renderSavedSources).catch(() => {});

const params = new URLSearchParams(location.search);
if (params.get('api')) apiInput.value = params.get('api');
if (params.get('kw')) kwInput.value = params.get('kw');
if (params.get('api') && params.get('kw')) runTest(apiInput.value.trim(), kwInput.value.trim());
