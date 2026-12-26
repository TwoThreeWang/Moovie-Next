// 详情页：页面一显示就去用户自己的源里找这部作品。
// 作品资料来自本站，秒开；源的查询由浏览器直连，结果缓存在本机，到播放页时直接用。
//
// 找到的源按速度排序（规则见 lib/linespeed.js，测量见 core/linecheck.js）：
// 1. 没有这部作品的源不列出来，底部一行汇总，点开能看是哪些；
// 2. 找到的源都做一次检查：要看的那一集（播放按钮对应的那集），每条线路读清单、打开一段视频，
//    看能不能播、视频服务器回应快不快；有速度记录（以前播过或测过）的直接显示倍速；
// 3. 排在前面又没有速度记录的，最多 3 个，逐个试下（每个最多 1.5 MB）。页面停留 3 秒以上才开始，
//    开了省流量不试，离开页面就停；
// 4. 检查完排一次序，试下完再排一次（带移动动画），之后不再动，免得要点的那一行跑掉。
// 检查结果保存 10 分钟，进播放页直接用。
import { h, icon } from '../core/api.js';
import * as sources from '../core/sources.js';
import * as lines from '../core/linecheck.js';
import { collapseEpisodes, fillEpisodeGrid, renderIssueGrid, sourceStatus } from '../core/episodes.js';
import { assignIssues, latestIssue, resolveIssue } from '../lib/issue.js';
import { findEpisode } from '../lib/match.js';
import { compareLines, lineLabel } from '../lib/linespeed.js';

const main = document.querySelector('main.detail');
const media = JSON.parse(main.dataset.media);
const list = document.getElementById('src-list'), status = document.getElementById('src-status');
const isMovie = media.type === 'movie';
// 综艺：源里的集名按期对齐（lib/issue.js），选集按期重排
const isShow = media.type === 'show';
const corsMatters = !lines.isAppleSafari(); // Safari 能退回系统播放器：跨域被拒不算播不了
const shownAt = Date.now();

const issueCodes = (item) => item.lines.flatMap((line) => line.episodes.map((episode) => episode.issue)).filter((code) => code != null);

function describe(item) {
  const episodes = Math.max(...item.lines.map((line) => line.episodes.length));
  const parts = [item.name];
  const latest = isShow ? latestIssue(issueCodes(item)) : 0;
  // 综艺的集数没有意义（上下、加更、纯享都算一集），写最新一期
  if (latest) parts.push(`更新至第 ${latest} 期`);
  else if (!isMovie) parts.push(`${episodes} 集`);
  if (item.lines.length > 1) parts.push(`${item.lines.length} 条线路`);
  if (item.remarks) parts.push(item.remarks);
  return parts.join(' · ');
}

// 源里只有预告片或枪版时（见 match.js 的 incompleteKind），不能播，但说明一下为什么
const HIDDEN_TEXT = { trailer: '只有预告片，已隐藏', cam: '只有枪版或抢先版，已隐藏', commentary: '只有解说版，已隐藏' };

// ---------- 要检查的那一集 ----------

/** 播放按钮对应的那一集（继续看的那集，没看过就是第 1 集）。 */
const targetEpisode = (() => {
  try { return Math.max(1, +new URL(document.querySelector('[data-play]').href).searchParams.get('e') || 1); } catch { return 1; }
})();

/** 这个源每条线路里要看的那一集（没有的是 null）。 */
function targetsOf(entry) {
  const key = isShow ? 'issue' : 'number';
  return entry.item.lines.map((line) => {
    const episode = isShow ? resolveIssue(targetEpisode, line.episodes.map((e) => e.issue).filter((code) => code != null)) : targetEpisode;
    return findEpisode(line, episode, isMovie, key);
  });
}

// ---------- 检查和测速 ----------

const view = {
  entries: [], done: false, expanded: false, showOff: false,
  order: new Map(),   // 源 → 第一次出现的顺序
  ranked: null,       // 上一次排好的顺序（源的 key）；null 表示还没排过，按查到的顺序
  started: new Set(), // 已经开始检查的地址（综艺的期号会随着更多源返回重新对齐，要看的那一集可能变，所以按地址记）
  pending: 0,         // 还没查完的检查
  probing: '',        // 正在试下的源
  probed: false,      // 试下已经做完
  round: 0,           // 第几次查询（点"重新查询"加一，丢掉上一次迟到的检查结果）
  force: false,
};
const run = lines.queue(6);
let probeController = null, queryController = null;

/** 一个源排序和显示用的信息：取它几条线路里最好的那条。 */
function entryInfo(entry) {
  const order = view.order.get(entry.key) ?? 0;
  const episodes = targetsOf(entry).filter(Boolean);
  if (!episodes.length) return { missing: true, order };
  const usable = episodes.filter((e) => !e.insecure);
  if (!usable.length) return { insecure: true, order };
  const checks = usable.map((e) => lines.cachedCheck(e.url));
  const alive = usable.filter((e, i) => checks[i]?.status !== 'dead');
  const dead = !alive.length;
  const ttfbs = checks.filter((c) => c?.status === 'ok' && c.ttfb > 0).map((c) => c.ttfb);
  return {
    dead, reason: dead ? checks.find((c) => c?.reason)?.reason : '',
    ok: checks.some((c) => c?.status === 'ok'),
    ratio: dead ? 0 : Math.max(0, ...alive.map((e) => lines.ratioFor(e.url))),
    ttfb: ttfbs.length ? Math.min(...ttfbs) : 0,
    checking: !checks.every(Boolean),
    probing: view.probing === entry.key,
    order,
  };
}

/** 还没检查过的地址：每个源每条线路要看的那一集，各查一次（同时最多 6 个）。 */
function checkEntries() {
  const round = view.round;
  for (const entry of view.entries) {
    if (entry.status !== 'ok') continue;
    for (const url of targetsOf(entry).filter((e) => e && !e.insecure).map((e) => e.url)) {
      if (view.started.has(url)) continue;
      view.started.add(url);
      view.pending++;
      run(() => lines.check(url, { corsMatters })).catch(() => {}).finally(() => {
        if (round !== view.round) return;
        view.pending--;
        render(); // 更新这一行的标签，不重排
        afterChecks();
      });
    }
  }
}

/** 查完了（源也都返回了）：排一次序，然后试下排在前面、还没有速度的。 */
function afterChecks() {
  if (!view.done || view.pending > 0 || view.ranked) return;
  rank();
  probeTop();
}

function rank() {
  const ok = view.entries.filter((e) => e.status === 'ok');
  view.ranked = ok.map((entry) => [entry, entryInfo(entry)]).sort((a, b) => compareLines(a[1], b[1])).map(([entry]) => entry.key);
  lines.flip(list, render);
}

/** 排在前 3 位、能播、还没有速度的源，一个一个试下。 */
async function probeTop() {
  if (view.probed) return;
  view.probed = true;
  const round = view.round;
  const wait = 3000 - (Date.now() - shownAt);
  if (wait > 0) await new Promise((resolve) => setTimeout(resolve, wait)); // 快速翻过去的页面不试
  let tried = 0;
  for (const key of view.ranked?.slice(0, 3) ?? []) {
    if (lines.saveData() || document.hidden || round !== view.round) break;
    const entry = view.entries.find((e) => e.key === key);
    if (!entry) continue;
    const info = entryInfo(entry);
    if (info.dead || info.insecure || info.missing || info.ratio > 0) continue;
    const episode = targetsOf(entry).find((e) => e && !e.insecure && lines.cachedCheck(e.url)?.status !== 'dead');
    if (!episode) continue;
    view.probing = key;
    render();
    probeController = new AbortController();
    try { await lines.probe(episode.url, { signal: probeController.signal, corsMatters }); } catch { break; } finally { view.probing = ''; probeController = null; }
    tried++;
    render();
  }
  if (tried && round === view.round) rank();
}
// 离开页面：停止试下；检查结果和测到的速度立即存下来，进播放页直接用
addEventListener('pagehide', () => { queryController?.abort(); probeController?.abort(); lines.flush(); });
addEventListener('pageshow', (event) => { if (event.persisted && !view.done) start(view.force); });
document.addEventListener('visibilitychange', () => { if (document.hidden) lines.flush(); }); // 切到后台：手机上之后可能直接被关掉

// ---------- 显示 ----------

function row(entry) {
  if (entry.status === 'ok') {
    const info = entryInfo(entry);
    const label = lineLabel(info);
    const play = document.querySelector('[data-play]');
    const href = new URL(play.href);
    href.searchParams.set('src', entry.key);
    return h('a', { class: 'src-row is-ok', href: href.pathname + href.search, 'data-no-prerender': true, dataset: { key: entry.key } },
      icon('layers'), h('span', { class: 'src-name', text: entry.name }),
      h('span', { class: 'src-desc', text: info.insecure ? '只有 HTTP 地址，可能播不了' : describe(entry.item) }),
      h('span', { class: 'lat is-' + label.tone, text: label.text, title: label.title || undefined }));
  }
  return h('div', { class: 'src-row is-off', dataset: { key: entry.key } }, icon('layers'), h('span', { class: 'src-name', text: entry.name }),
    h('span', { class: 'src-desc', text: entry.status === 'error' ? entry.message : HIDDEN_TEXT[entry.hidden] ?? '没有找到这部作品' }));
}

// 源很多时只显示前 10 个，其余点"展开全部"再看。展开后重新查询也保持展开。
const LIMIT = 10;

// 综艺的选集：用源里实际有的期和段落重排。服务器先按资料列出"第 N 期"，这里换成"第 N 期：上 / 下 / 加更"。
let issueGridKey = '';
function renderIssues(entries) {
  const grid = document.getElementById('ep-grid');
  if (!grid) return;
  const codes = [...new Set(entries.flatMap((entry) => issueCodes(entry.item)))];
  const current = +grid.dataset.current || 0;
  const key = codes.sort((a, b) => a - b).join(',');
  if (!codes.length || key === issueGridKey) return;
  issueGridKey = key;
  const seen = new Set(JSON.parse(grid.dataset.seen || '[]'));
  const season = media.season || 1;
  renderIssueGrid(grid, codes, { href: (code) => `/play/${media.id}?s=${season}&e=${code}`, current, seen });
  document.getElementById('episodes').hidden = false;
  const latest = latestIssue(codes), label = document.getElementById('ep-status');
  const known = +(/(\d+)/.exec(label?.textContent ?? '')?.[1] ?? 0);
  if (label && latest > known) label.textContent = `更新至第 ${latest} 期`;
}

// 普通剧集的选集以源里实际有的集为准：服务器按作品资料列出集，资料没有集数、或者比源里少时
// （资料 61 集，源里 1180 集），补上源里有、资料里没有的集（见 fillEpisodeGrid），上千集的分段折叠。
function renderEpisodes(entries) {
  const grid = document.getElementById('ep-grid');
  if (!grid) return;
  const numbers = [...new Set(entries.flatMap((entry) => entry.item.lines.flatMap((line) => line.episodes.map((e) => e.number))))]
    .filter((n) => n != null).sort((a, b) => a - b);
  if (!numbers.length) return;
  const current = +grid.dataset.current || 0, seen = new Set(JSON.parse(grid.dataset.seen || '[]')), season = media.season || 1;
  const added = fillEpisodeGrid(grid, numbers, (n) => h('a', {
    href: `/play/${media.id}?s=${season}&e=${n}`, dataset: { ep: n, noPrerender: '' }, 'data-seen': seen.has(n),
    'aria-current': n === current ? 'true' : undefined, text: String(n),
  }));
  if (!added) return;
  document.getElementById('episodes').hidden = false;
  const label = document.getElementById('ep-status');
  if (label) label.textContent = sourceStatus(label.textContent, numbers[numbers.length - 1]);
  collapseEpisodes(grid);
}

/** 找到的源按排好的顺序（还没排过就按查到的顺序）；排好以后才查到的跟在后面。 */
function orderedOk() {
  const ok = view.entries.filter((e) => e.status === 'ok');
  if (!view.ranked) return ok;
  const position = new Map(view.ranked.map((key, i) => [key, i]));
  return ok.sort((a, b) => (position.get(a.key) ?? 1e6) - (position.get(b.key) ?? 1e6) || (view.order.get(a.key) ?? 0) - (view.order.get(b.key) ?? 0));
}

function render() {
  const ok = orderedOk();
  const off = view.entries.filter((e) => e.status !== 'ok');
  const rows = ok.map(row);
  if (!view.expanded && rows.length > LIMIT) {
    rows.slice(LIMIT).forEach((el) => { el.hidden = true; });
    rows.push(h('button', { class: 'episodes-toggle src-toggle', type: 'button', text: `展开全部 ${ok.length} 个源`, onclick: () => { view.expanded = true; render(); } }));
  }
  // 没有这部的源不列出来，留一行汇总；一个都没找到时直接列出来，让人知道各个源的情况
  if (off.length && ok.length) {
    const errors = off.filter((e) => e.status === 'error').length, missing = off.length - errors;
    const text = [missing ? `另有 ${missing} 个源没有这部` : '', errors ? `${errors} 个源没连上` : ''].filter(Boolean).join('，');
    rows.push(h('button', { class: 'episodes-toggle src-toggle src-off-toggle', type: 'button', 'aria-expanded': String(view.showOff), text: view.showOff ? '收起' : text, onclick: () => { view.showOff = !view.showOff; render(); } }));
    if (view.showOff) rows.push(...off.map(row));
  } else if (!ok.length) rows.push(...off.map(row));
  list.replaceChildren(...rows);
  const found = ok.length;
  if (!view.done) { status.textContent = `正在查询… 已找到 ${found} 个`; return; }
  if (found) status.textContent = found > 1 ? `${found} 个源可以播放，按速度排序` : '1 个源可以播放';
  else if (view.entries.some((entry) => entry.hidden)) {
    status.textContent = '';
    list.prepend(h('p', { class: 'hint', text: '你的源里目前只有预告片、枪版或解说版（已隐藏），还没有正片。' }));
  } else {
    status.textContent = '';
    list.prepend(h('p', { class: 'hint' }, '你的源里没有找到这部作品。可以', h('a', { href: '/search?q=' + encodeURIComponent(media.title), text: '在搜索页直接搜源' }), '，或者换一批源。'));
  }
}

function onUpdate(result, { done }) {
  view.entries = result.entries;
  view.done = done;
  for (const entry of result.entries) if (!view.order.has(entry.key)) view.order.set(entry.key, view.order.size);
  if (isShow) {
    const playable = result.entries.filter((entry) => entry.status === 'ok');
    assignIssues(playable.flatMap((entry) => entry.item.lines));
    renderIssues(playable);
  } else if (!isMovie) renderEpisodes(result.entries.filter((entry) => entry.status === 'ok'));
  render();
  checkEntries();
  afterChecks();
}

async function start(force = false) {
  queryController?.abort();
  probeController?.abort();
  const round = ++view.round;
  view.force = force;
  const subscription = await sources.getSubscription();
  if (round !== view.round) return;
  if (!subscription) {
    status.textContent = '';
    list.replaceChildren(h('div', { class: 'src-empty' },
      h('p', { text: '还没有设置播放源。本站只提供作品资料和播放器，视频来源需要你自己配置。' }),
      h('a', { class: 'btn btn-glass', href: '/settings#sources', text: '去设置播放源' })));
    return;
  }
  const controller = new AbortController();
  queryController = controller;
  Object.assign(view, { entries: [], done: false, ranked: null, probing: '', probed: false, pending: 0 });
  view.order.clear();
  view.started.clear();
  status.textContent = '正在查询…';
  list.replaceChildren(h('p', { class: 'hint', text: '正在查询你的播放源…' }));
  await lines.ready;
  if (round !== view.round || controller.signal.aborted) return;
  try {
    await sources.findForMedia(media, {
      onUpdate,
      force,
      signal: controller.signal,
    });
  } catch (error) {
    if (round === view.round && error?.name !== 'AbortError') status.textContent = '查询失败';
  }
}

// 手动刷新
document.querySelector('#sources .row-head')?.insertBefore(
  h('button', { class: 'row-more', type: 'button', text: '重新查询', onclick: () => start(true) }),
  document.querySelector('#sources .row-more'));

start();
