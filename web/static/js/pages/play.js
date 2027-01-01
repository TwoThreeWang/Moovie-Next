// 播放页。
//
// 视频由浏览器直接连用户自己的源播放，本站服务器不参与。这个脚本负责：
// 找到这一集在各个源里的地址 → 播放，失败时自动换下一个 → 记录进度 → 跳过已确认的广告 → 弹幕。
import { api, h, icon, toast, userId, userKey } from '../core/api.js';
import { trackInviteWatch } from '../core/invite-watch.js';
import * as idb from '../core/idb.js';
import * as sources from '../core/sources.js';
import { reportPosition, savePrivate, getPrivate } from '../core/history.js';
import { bestMatch, findEpisode, sameWork } from '../lib/match.js';
import { normalizeTitle } from '../lib/title.js';
import { analyze, isMaster, pickVariant } from '../lib/m3u8.js';
import { parseList, lookup } from '../lib/fplist.js';
import { collapseEpisodes, fillEpisodeGrid, renderIssueGrid, sourceStatus } from '../core/episodes.js';
import { assignIssues, resolveIssue, issueLabel, latestIssue } from '../lib/issue.js';
import { checkURL } from '../lib/cms.js';
import { BusyMeter, fasterLine, formatSpeed } from '../lib/speed.js';
import { compareLines, lineLabel, hostOf, FAST, SLOW } from '../lib/linespeed.js';
import * as lines from '../core/linecheck.js';
import { createPrefetcher } from '../core/prefetch.js';
import { castMode, castErrorText, watchCastDevices } from '../lib/cast.js';

const d = document;
const pl = d.getElementById('pl'), vp = d.getElementById('vp'), v = vp.querySelector('video');
trackInviteWatch(v);
const q = (s) => vp.querySelector(s);
const bar = q('#vp-bar'), hint = q('#vp-hint'), nextCard = q('#vp-next'), menu = q('#vp-menu'), message = q('#vp-msg'), adBox = q('#vp-tip');
const settings = q('#vp-settings'), guide = q('#vp-guide'), castDialog = q('#vp-cast');
const srcBox = d.getElementById('src'), srcStatus = d.getElementById('src-status'), epGrid = d.getElementById('ep-grid');
const fine = matchMedia('(hover: hover) and (pointer: fine)').matches;
const local = pl.dataset.local === '1';
const manual = pl.dataset.manual === '1';

// ---------- 播放器偏好（存在本机） ----------
// 播放倍速、弹幕和自动播放下一集设置。
const PREFS_KEY = 'mv:player';
const rateOptions = [...menu.querySelectorAll('[data-rate]')];
const prefs = { playbackRate: 1, dm: true, dmSize: 1, dmOpacity: 1, dmSpeed: 1, dmArea: 0.75, autoNext: true };
try { Object.assign(prefs, JSON.parse(localStorage.getItem(PREFS_KEY) || '{}')); } catch { /* 用默认值 */ }
if (!rateOptions.some((option) => Number(option.dataset.rate) === prefs.playbackRate)) prefs.playbackRate = 1;
const savePrefs = () => { try { localStorage.setItem(PREFS_KEY, JSON.stringify(prefs)); } catch { /* 存不了就算了 */ } };
function applyPlaybackRate() {
  v.defaultPlaybackRate = prefs.playbackRate; // 更换视频地址时，浏览器会恢复此值。
  v.playbackRate = prefs.playbackRate;
  d.getElementById('vp-speed').textContent = `${prefs.playbackRate}×`;
  for (const option of rateOptions) {
    option.setAttribute('aria-checked', String(Number(option.dataset.rate) === prefs.playbackRate));
  }
}
function applyPrefs() {
  vp.dataset.dm = prefs.dm ? 'on' : 'off';
  q('[data-act="dm"]')?.setAttribute('aria-pressed', String(prefs.dm));
  vp.style.setProperty('--dm-size', prefs.dmSize);
  vp.style.setProperty('--dm-opacity', prefs.dmOpacity);
  vp.style.setProperty('--dm-area', prefs.dmArea);
  for (const option of vp.querySelectorAll('[data-pref]')) {
    option.setAttribute('aria-checked', String(String(prefs[option.dataset.pref]) === option.dataset.value));
  }
}
applyPrefs();
applyPlaybackRate();

const fmt = (t) => {
  t = Math.max(0, Math.floor(t || 0));
  const hours = Math.floor(t / 3600), minutes = Math.floor((t % 3600) / 60), seconds = t % 60;
  return (hours ? hours + ':' + String(minutes).padStart(2, '0') : minutes) + ':' + String(seconds).padStart(2, '0');
};

// ---------- 这一页要播什么 ----------

const state = {
  media: null,      // 有元数据：{ id, title, type, season, episode_count, … }；没有：{ title, year, type, source, vodId, pic }
  rid: '',          // 没有元数据时的加密记录 ID
  isMovie: false,
  isShow: false,    // 综艺：按期选集，集号的编法见 lib/issue.js
  positions: [],
  season: 1,
  episode: 1,
  resume: 0,        // 从哪里继续播（秒）
  entries: [],      // 各个源的查询结果
  options: [],      // 这一集可用的（源, 线路）组合
  current: -1,
  failed: new Set(),
  fallback: false,  // 没有元数据的作品：已经去其他源找过同一部了
  started: false,
  switched: false,  // 是否换过源（换源后往回倒几秒）
  cast: null,       // 本次安卓投屏，换线路时丢弃旧的准备和选设备结果
  castTime: null,   // 同一条线路切换播放方式时精确恢复一次进度
  autoRequeried: false,
  queryDone: false,
  queryController: null,
};

function showMessage(...children) {
  message.replaceChildren(...children.filter(Boolean));
  message.hidden = false;
  vp.classList.remove('is-loading');
}

async function setup() {
  const params = new URLSearchParams(location.search);
  if (manual) {
    setupPlayer();
    return false; // 有没有链接都由 setupPlayer 处理，不走下面的查源流程
  }
  if (!local) {
    state.media = JSON.parse(pl.dataset.media);
    state.isMovie = state.media.type === 'movie';
    state.isShow = state.media.type === 'show';
    state.season = state.media.season || 1;
    state.episode = state.isMovie ? 1 : Math.max(1, +pl.dataset.episode || 1);
    state.positions = JSON.parse(pl.dataset.positions || '[]');
    resumeFromSaved();
    state.explicit = params.get('src') || ''; // 在详情页点了某个源进来
    state.preferred = state.explicit || (await sources.getLast('m:' + state.media.id))?.source || '';
    await lines.ready;
    return true;
  }
  const hash = new URLSearchParams(location.hash.slice(1));
  state.rid = hash.get('rid') ?? '';
  if (!/^[0-9a-f]{64}$/.test(state.rid)) {
    showMessage(h('p', { text: '没有找到要播放的内容。' }), h('a', { class: 'btn btn-glass', href: '/search', text: '去搜索' }));
    return false;
  }
  const record = await getPrivate(state.rid);
  const cached = await idb.get('cache', userKey('local:' + state.rid));
  const info = record ?? cached;
  if (!info) {
    showMessage(h('p', { text: '这台设备上没有这部作品的播放信息。请从搜索页重新进入。' }), h('a', { class: 'btn btn-glass', href: '/search', text: '去搜索' }));
    return false;
  }
  state.media = { title: info.title, year: info.year, type: info.type, source: info.source, vodId: info.vodId, pic: info.pic, doubanId: cached?.doubanId };
  state.isMovie = info.type === 'movie';
  state.episode = state.isMovie ? 1 : Math.max(1, +hash.get('e') || record?.ep || 1);
  if (record && (record.ep || 1) === state.episode && !record.done) state.resume = record.pos || 0;
  state.preferred = state.explicit = info.source;
  await lines.ready;
  d.getElementById('vp-title').textContent = info.title;
  d.getElementById('pl-title').textContent = info.title;
  d.title = info.title + ' - 播放';
  return true;
}

function resumeFromSaved() {
  const saved = state.positions.find((p) => p.season === state.season && p.episode === state.episode);
  state.resume = saved && !saved.completed ? saved.position : 0;
}

/** "第 3 集"，综艺是"第 3 期 下"。 */
const episodeName = (episode) => (state.isShow ? issueLabel(episode) : `第 ${episode} 集`);
const episodeKey = () => (state.isShow ? 'issue' : 'number');

function updateEpisodeUI() {
  d.getElementById('vp-sub').textContent = state.isMovie ? '' : episodeName(state.episode);
  for (const link of epGrid.querySelectorAll('[data-ep]')) {
    if (+link.dataset.ep === state.episode) { link.setAttribute('aria-current', 'true'); link.scrollIntoView({ block: 'nearest' }); } else link.removeAttribute('aria-current');
  }
}

/** 某一集的地址。 */
function episodeHref(episode) {
  if (local) return `/play/local#rid=${state.rid}&e=${episode}`;
  const params = new URLSearchParams({ s: state.season, e: episode });
  const key = state.options[state.current]?.key;
  if (key) params.set('src', key);
  return `/play/${state.media.id}?${params}`;
}

/** 各个源里一共有哪些集。 */
function availableEpisodes() {
  const numbers = new Set();
  const key = episodeKey();
  for (const entry of state.entries) if (entry.status === 'ok') for (const line of entry.item.lines) for (const episode of line.episodes) if (episode[key] != null) numbers.add(episode[key]);
  return [...numbers].sort((a, b) => a - b);
}

/**
 * 综艺：给各个源的集写上期号（lib/issue.js），"第 N 期，哪段都行"换成实际的段落。
 * 每次源有更新都要重新算：只有日期的集名要靠别的源对齐。
 */
let issueGridKey = '';
function alignIssues() {
  if (!state.isShow) return;
  assignIssues(state.entries.filter((entry) => entry.status === 'ok').flatMap((entry) => entry.item.lines));
  if (state.episode % 100 === 0 && !state.started) {
    const resolved = resolveIssue(state.episode, availableEpisodes());
    if (resolved !== state.episode) {
      state.episode = resolved;
      resumeFromSaved();
      const url = new URL(location.href);
      url.searchParams.set('e', String(resolved));
      history.replaceState(history.state, '', url);
    }
  }
}

function renderIssues(codes) {
  const key = codes.join(',') + '|' + state.episode;
  if (!codes.length || key === issueGridKey) return;
  issueGridKey = key;
  const seen = new Set(state.positions.filter((p) => p.season === state.season && p.completed).map((p) => p.episode));
  renderIssueGrid(epGrid, codes, { href: episodeHref, current: state.episode, seen });
  d.getElementById('ep-sec').hidden = false;
  // 源里比作品资料新：状态改成源里最新的一期
  const latest = latestIssue(codes), status = d.getElementById('ep-status');
  const known = +(/(\d+)/.exec(status?.textContent ?? '')?.[1] ?? 0);
  if (status && latest > known) status.textContent = `更新至第 ${latest} 期`;
}

function renderEpisodes() {
  if (state.isMovie) return;
  const numbers = availableEpisodes();
  if (state.isShow) renderIssues(numbers);
  // 选集以源里实际有的集为准：作品资料没有集数、集数比源里少（资料 61 集，源里 1180 集），
  // 或者这部作品不在作品库里时，补上源里有、选集里还没有的集（见 fillEpisodeGrid）。
  else if (numbers.length) {
    const seen = new Set(state.positions.filter((p) => p.season === state.season && p.completed).map((p) => p.episode));
    const added = fillEpisodeGrid(epGrid, numbers, (n) => h('a', { href: episodeHref(n), dataset: { ep: n }, 'data-seen': seen.has(n), text: String(n) }));
    if (added) {
      d.getElementById('ep-sec').hidden = false;
      const status = d.getElementById('ep-status');
      if (status && !local) status.textContent = sourceStatus(status.textContent, numbers[numbers.length - 1]);
    }
  }
  updateEpisodeUI();
  const next = numbers.find((n) => n > state.episode);
  state.next = next ?? (epGrid.querySelector(`[data-ep="${state.episode + 1}"]`) ? state.episode + 1 : 0);
  const previous = numbers.filter((n) => n < state.episode).pop();
  state.prev = previous ?? (epGrid.querySelector(`[data-ep="${state.episode - 1}"]`) ? state.episode - 1 : 0);
  d.getElementById('vp-next-btn').hidden = !state.next;
  d.getElementById('vp-prev-btn').hidden = !state.prev;
  collapseEpisodes(epGrid);
}

// ---------- 找源 ----------

const optionKey = (option) => JSON.stringify([option.key, option.line, option.url]);

function buildOptions() {
  const previous = new Map(state.options.map((o) => [optionKey(o), o]));
  const options = [];
  for (const entry of state.entries) {
    if (entry.status !== 'ok') continue;
    for (const line of entry.item.lines) {
      const episode = findEpisode(line, state.episode, state.isMovie, episodeKey());
      if (episode) {
        const option = { key: entry.key, name: entry.name, line: line.name, url: episode.url, insecure: episode.insecure, label: episode.label, order: options.length,
          vodId: entry.item.vodId, pic: entry.item.pic, desc: [entry.item.name, entry.item.remarks].filter(Boolean).join(' · '), other: !!entry.other, unsure: !!entry.other && !entry.sure };
        const before = previous.get(optionKey(option));
        option.native = before?.native; // 这条线路已经换成系统播放器（Safari）
        option.airplay = before?.airplay;
        options.push(option);
      }
    }
  }
  const current = state.started ? state.options[state.current] : null;
  let index = current ? options.findIndex((o) => optionKey(o) === optionKey(current)) : -1;
  if (current && index < 0) {
    current.retained = true; // 查询结果已移除这条地址，保留到当前播放结束或切线
    index = options.length;
    options.push(current);
  }
  state.options = options;
  state.current = index;
  rankOptions();
}

const isDead = (option) => lines.cachedCheck(option.url)?.status === 'dead';

/** 一条线路排序和显示用的信息（规则见 lib/linespeed.js）。 */
function lineInfo(option) {
  const checked = state.manual ? null : lines.cachedCheck(option.url);
  // 正在播的线路：边播边量的速度比记录新
  const live = option.url === line.url && line.meter.known ? line.meter.value : 0;
  return {
    insecure: option.insecure, failed: state.failed.has(option.url),
    dead: checked?.status === 'dead', reason: checked?.reason, ok: checked?.status === 'ok',
    ratio: state.manual ? 0 : live || lines.ratioFor(option.url), ttfb: checked?.ttfb,
    probing: probeJob?.url === option.url, checking: checksRunning && !checked,
    order: option.order,
  };
}

/** 按速度排序：能播的在前，快的在前。正在播的那条跟着移动，仍然高亮。 */
function rankOptions() {
  const current = state.options[state.current];
  state.options.sort((a, b) => compareLines(lineInfo(a), lineInfo(b)));
  state.current = current ? state.options.indexOf(current) : -1;
}

function selectOption(option) {
  const current = state.options[state.current];
  if (current?.retained && current !== option) state.options.splice(state.current, 1);
  state.current = option ? state.options.indexOf(option) : -1;
  renderOptions();
}

function renderOptions() {
  lines.flip(srcBox, () => srcBox.replaceChildren(...state.options.map((option, index) => {
    const label = lineLabel(lineInfo(option));
    return h('button', {
      type: 'button', role: 'radio', 'aria-checked': String(index === state.current), dataset: { index, key: optionKey(option) },
      class: state.failed.has(option.url) ? 'is-failed' : '',
    }, icon('layers'), h('span', { class: 'src-text' },
      h('span', { class: 'src-title' }, h('b', { text: option.line ? `${option.name} · ${option.line}` : option.name }),
        option.other ? h('small', { class: 'src-other', text: option.unsure ? '同名，请确认' : '其他源' }) : null),
      option.desc ? h('small', { class: 'src-desc', text: option.desc }) : null),
    h('span', { class: 'lat is-' + label.tone, text: label.text, title: label.title || undefined }));
  })));
}

/** 只更新每条线路右边的速度文字，不重建列表（不打断焦点，也不重排）。 */
function refreshLabels() {
  for (const button of srcBox.children) {
    const option = state.options[+button.dataset.index];
    const el = button.querySelector('.lat');
    if (!option || !el) continue;
    const label = lineLabel(lineInfo(option));
    el.textContent = label.text;
    el.className = 'lat is-' + label.tone;
    if (label.title) el.title = label.title; else el.removeAttribute('title');
  }
}

/** 能自动播放的线路里排第一的。都被检查判成播不了时，仍然按顺序试（检查也可能看错）。 */
function bestOption() {
  const usable = (o) => !state.failed.has(o.url) && !o.unsure;
  const index = state.options.findIndex((o) => usable(o) && !isDead(o) && !o.insecure);
  return index >= 0 ? index : state.options.findIndex(usable);
}

/**
 * 开播用哪条线路：
 * 1. 在详情页点了某个源进来：用这个源（它自己的几条线路按速度排）；
 * 2. 上次用的源：接着用，除非已知它会卡、而别的线路已知流畅；
 * 3. 否则用排第一的。源还在陆续返回时最多再等 1.5 秒，免得先返回的慢线路抢先开播。
 * 其他源里同名、但没法用年份确认是同一部的（unsure），不自动播放，让用户自己选。
 */
function pickStart(done) {
  if (state.started || !state.options.length) return -1;
  const usable = (o) => !state.failed.has(o.url) && !o.unsure && !o.insecure;
  const fromSource = (key) => {
    const own = state.options.map((o, i) => [o, i]).filter(([o]) => o.key === key && usable(o));
    return (own.find(([o]) => !isDead(o)) ?? own[0])?.[1] ?? -1;
  };
  const arrived = (key) => state.entries.some((e) => e.key === key);
  if (state.explicit) {
    const index = fromSource(state.explicit);
    if (index >= 0) return index;
    if (!done && !arrived(state.explicit)) return -1; // 还没查到，等等
  }
  const best = bestOption();
  if (state.preferred && state.preferred !== state.explicit) {
    const index = fromSource(state.preferred);
    if (index >= 0) {
      const mine = lines.ratioFor(state.options[index].url), top = best >= 0 ? lines.ratioFor(state.options[best].url) : 0;
      return mine > 0 && mine < SLOW && top >= FAST ? best : index;
    }
    if (!done && !arrived(state.preferred)) return -1;
  }
  if (!done) {
    state.firstOptionsAt ||= Date.now();
    const left = 1500 - (Date.now() - state.firstOptionsAt);
    if (left > 0) {
      clearTimeout(state.startWait);
      state.startWait = setTimeout(() => { const index = pickStart(false); if (index >= 0) playOption(index); }, left);
      return -1;
    }
  }
  return best;
}

function hasPlayableEpisode(entries) {
  const ok = entries.filter((e) => e.status === 'ok');
  if (!ok.length) return false;
  if (state.isShow) {
    assignIssues(ok.flatMap((e) => e.item.lines));
    const codes = ok.flatMap((e) => e.item.lines.flatMap((l) => l.episodes.map((ep) => ep.issue))).filter((c) => c != null);
    const target = state.episode % 100 === 0 ? resolveIssue(state.episode, codes) : state.episode;
    return ok.some((e) => e.item.lines.some((l) => findEpisode(l, target, false, 'issue')));
  }
  return ok.some((e) => e.item.lines.some((l) => findEpisode(l, state.episode, state.isMovie, 'number')));
}

function onEntries(result, { done }) {
  state.entries = result.entries;
  state.queryDone = !!done;
  alignIssues();
  buildOptions();
  renderOptions();
  renderEpisodes();
  scheduleChecks();
  if (done) clearTimeout(state.startWait);
  const index = pickStart(done);
  if (index >= 0) playOption(index);
  if (!done) { srcStatus.textContent = '正在查询…'; return; }
  srcStatus.textContent = state.options.length > 1 ? '按速度排序，播放失败会自动换下一个' : state.options.length ? '播放失败会自动切换到下一个' : '';
  if (state.started) return;
  if (state.options.length) {
    if (!state.options.some((o) => o.unsure)) finishExhausted();
    return;
  }
  const found = state.entries.some((e) => e.status === 'ok');
  const hidden = state.entries.some((e) => e.hidden); // 只有预告片或枪版，见 match.js 的 incompleteKind
  showMessage(h('p', { text: found ? `你的源里没有${episodeName(state.episode)}。` : hidden ? '你的源里目前只有预告片或枪版（已隐藏），还没有正片。' : '你的源里没有找到这部作品。' }),
    h('button', { class: 'btn btn-glass', type: 'button', text: '重新查询', onclick: () => { message.hidden = true; findSources(true); } }),
    local ? h('a', { class: 'btn btn-glass', href: '/search?q=' + encodeURIComponent(state.media.title), text: '换个名字搜' }) : null);
}

async function findSources(force = false) {
  state.queryController?.abort();
  state.queryController = new AbortController();
  const { signal } = state.queryController;
  if (force) state.autoRequeried = true;
  // 重新查询：开播前"再等一会儿看有没有更快的"重新计时
  state.firstOptionsAt = 0;
  state.queryDone = false;
  clearTimeout(state.startWait);
  if (state.manual) {
    state.options = [{ key: 'manual', name: '你的链接', line: '', url: state.manual.url, insecure: state.manual.insecure, ms: 0 }];
    srcStatus.textContent = '';
    renderOptions();
    playOption(0);
    return;
  }
  const subscription = await sources.getSubscription();
  if (signal.aborted) return;
  if (!subscription) {
    showMessage(h('p', { text: '还没有设置播放源。本站只提供播放器，视频来源需要你自己配置。' }), h('a', { class: 'btn btn-primary', href: '/settings#sources', text: '去设置播放源' }));
    return;
  }
  vp.classList.add('is-loading');
  if (!local) {
    await sources.findForMedia(state.media, {
      onUpdate: onEntries,
      force,
      signal,
      freshMs: sources.PLAY_FRESH,
      preferred: state.explicit || state.preferred,
      hasPlayable: hasPlayableEpisode,
    });
    return;
  }
  // 没有元数据的作品：先查当初找到它的那个源；那里找不到了，再去其他源找同名的同一部。
  const list = await sources.getSources({ bypassCooldown: true });
  if (signal.aborted) return;
  const original = list.find((s) => s.key === state.media.source);
  const entries = [];
  if (original) {
    const entry = { key: original.key, name: original.name, status: 'none', ms: 0, item: null };
    try {
      const { items, ms } = await sources.querySource(original, state.media.title, { fresh: force, signal });
      entry.ms = ms;
      const item = items.find((i) => i.vodId === state.media.vodId) ?? items.find((i) => normalizeTitle(i.name) === normalizeTitle(state.media.title))
        ?? bestMatch({ ...state.media, type: state.isMovie ? 'movie' : 'tv' }, items)?.item;
      if (item) { entry.status = 'ok'; entry.item = item; }
    } catch { entry.status = 'error'; }
    if (signal.aborted) return;
    entries.push(entry);
  }
  const playable = entries.some((e) => e.status === 'ok' && e.item.lines.some((line) => findEpisode(line, state.episode, state.isMovie)));
  if (playable) {
    onEntries({ entries }, { done: true });
    return;
  }
  await searchOthers(list, entries, original ? '原来的源里找不到这部了' : '找到这部作品的那个源已经不在你的订阅里了', { fresh: force });
}

/**
 * 没有元数据的作品：在原来那个源以外的源里找同一部（规则见 sameWork）。
 * 年份能对上的自动换过去；对不上号的只列出来。换过去之后，观看记录会跟着新的源走。
 */
async function searchOthers(list, entries, reason, { fresh = false } = {}) {
  state.fallback = true;
  const { signal } = state.queryController;
  const others = list.filter((source) => source.key !== state.media.source);
  if (others.length) state.queryDone = false;
  srcStatus.textContent = reason + '，正在其他源里找…';
  if (!others.length) {
    onEntries({ entries }, { done: true });
    return;
  }
  const media = { title: state.media.title, year: state.media.year, type: state.isMovie ? 'movie' : 'series' };
  let finished = 0;
  await Promise.all(others.map(async (source) => {
    const entry = { key: source.key, name: source.name, status: 'none', ms: 0, item: null, other: true, sure: false };
    try {
      const { items, ms } = await sources.querySource(source, state.media.title, { fresh, signal });
      entry.ms = ms;
      const found = sameWork(media, items);
      if (found) { entry.status = 'ok'; entry.item = found.item; entry.sure = found.sure; }
    } catch { entry.status = 'error'; }
    if (signal.aborted) return;
    entries.push(entry);
    // 确定的排前面，再按速度
    entries.sort((a, b) => (b.status === 'ok') - (a.status === 'ok') || (b.sure === true) - (a.sure === true) || a.ms - b.ms);
    const wasStarted = state.started;
    onEntries({ entries: [...entries] }, { done: ++finished === others.length });
    if (!wasStarted && state.started) toast(`${reason}，已换到「${state.options[state.current]?.name}」上的同名作品。不是同一部的话，在下面换一个。`);
  }));
  if (!signal.aborted && !state.started && state.options.length) {
    showMessage(h('p', { text: reason + '。其他源里有同名的作品，但没法确认是不是同一部（资源站没写年份），请在下面的「来源」里选一个。' }));
    srcStatus.textContent = '同名作品，请确认后再播放';
  }
}

// ---------- 播放 ----------

let hls = null, prefetcher = null, startTimer = 0;
// 苹果的 Safari：Mac 和 iPad 也用 hls.js（能同时下几段、量线路速度）；iPhone 和没有 MediaSource 的老系统只能用系统播放器。
// hls.js 打不开的线路（有些视频服务器只允许系统播放器访问）退回系统播放器再试，见 retryNative。
// 其他浏览器即使声称支持系统 HLS，实际也不可靠，统一用 hls.js。
const appleSafari = lines.isAppleSafari();
const mse = typeof MediaSource !== 'undefined' && !!MediaSource.isTypeSupported?.('video/mp4; codecs="avc1.42E01E,mp4a.40.2"');
const nativeHLS = appleSafari && (!mse || /iPhone|iPod/i.test(navigator.userAgent));
/** 这条线路要不要用系统播放器：hls.js 打不开退回来的（native）、正在为 AirPlay 换过来的（airplay）、记住了只能用系统播放器的服务器。 */
const useNative = (option, url) => nativeHLS || (appleSafari && (!!option?.native || !!option?.airplay || lines.nativeOnly(hostOf(url))));
// 检查线路时，跨域被拒算不算播不了：能退回系统播放器的 Safari 不算
const corsMatters = !appleSafari;
const loadScript = (src) => new Promise((resolve, reject) => {
  const script = d.createElement('script');
  script.src = src; script.onload = resolve; script.onerror = reject;
  d.head.append(script);
});
// hls.js 有 188KB：不是 Safari 的话，页面一打开就开始下载，和查源同时进行，查到源时多半已经下好了。
// 文件名带着库自己的版本号，网站更新不会让它失效，下载过一次就一直用浏览器缓存里的。
let hlsLoading = null;
const loadHls = () => (hlsLoading ??= window.Hls ? Promise.resolve() : loadScript('/static/vendor/hls-1.7.1.min.js').catch((error) => { hlsLoading = null; throw error; }));
if (!nativeHLS) loadHls().catch(() => {});

const HLS_CONFIG = {
  // 往前多缓冲：慢的源下载速度只比视频码率快一点，能多攒一点缓冲，后面就少卡一次
  maxBufferLength: 60, maxMaxBufferLength: 180, maxBufferSize: 90 * 1000 * 1000, backBufferLength: 30,
  capLevelToPlayerSize: true, startFragPrefetch: true, enableWorker: true,
  // Mac、iPad 的 Safari 用传统的 MediaSource：缓冲多少由这里决定（ManagedMediaSource 会被系统为了省电清掉缓冲）
  preferManagedMediaSource: false,
  // 慢的源一个分片可能要下十几秒：超时太短会反复中断重下，反而永远下不完
  manifestLoadingTimeOut: 12000, manifestLoadingMaxRetry: 2,
  fragLoadingTimeOut: 40000, fragLoadingMaxRetry: 4, fragLoadingRetryDelay: 800,
};

/**
 * 观察 hls.js 加载的播放清单（不修改）。广告分析要用 hls.js 实际在播的那一份、
 * 以及跳转之后的最终地址，算出来的指纹才对得上；也省掉了再单独下载一次清单。
 */
function playlistObserver(onPlaylist) {
  const Base = window.Hls.DefaultConfig.loader;
  return class PlaylistObserver extends Base {
    load(context, config, callbacks) {
      const onSuccess = callbacks.onSuccess;
      super.load(context, config, {
        ...callbacks,
        onSuccess: (response, stats, ctx, details) => {
          if (typeof response.data === 'string' && response.data.includes('#EXTINF')) {
            try { onPlaylist(response.data, response.url || ctx.url, ctx.level ?? 0); } catch { /* 分析失败不影响播放 */ }
          }
          onSuccess(response, stats, ctx, details);
        },
      });
    }
  };
}

/** 用 hls.js 播放，出错时先自己恢复，恢复不了再换源。 */
function attachHls(url) {
  const token = ads.token;
  // 同时下 3 段（core/prefetch.js）：每下完一段报一次，用来量这条线路的速度
  const pf = createPrefetcher({
    video: v,
    onNetwork: (start, end, bytes, seconds, fragURL) => {
      if (prefetcher !== pf) return; // 已经换了线路：上一条迟到的下载不算进这一条
      line.meter.add(start, end, bytes, seconds);
      line.host ||= hostOf(fragURL);
    },
    allowed: (host) => lines.parallelAllowed(host),
    onRefused: (host, persistent) => { if (persistent) lines.blockParallel(host); },
  });
  prefetcher = pf;
  const player = hls = new window.Hls({ ...HLS_CONFIG, pLoader: playlistObserver((text, finalURL, level) => analyzePlaylist(text, finalURL, level, token)), fLoader: pf.loader(window.Hls.DefaultConfig.loader) });
  pf.attach(player);
  let networkRetries = 0, mediaRecoveries = 0;
  player.on(window.Hls.Events.ERROR, (_, data) => {
    if (hls !== player) return;
    // 分片出错：这条线路先退回一段一段下，免得同时下的请求挤占名额
    if (data.details === window.Hls.ErrorDetails.FRAG_LOAD_ERROR || data.details === window.Hls.ErrorDetails.FRAG_LOAD_TIMEOUT) pf.disable();
    if (!data.fatal) return;
    // 播放清单本身加载失败（链接过期、没权限，或者对方不允许跨域，浏览器只报"网络错误"）：
    // hls.js 自己已经重试过了，再拉也没用，直接换下一个（Safari 先用系统播放器试一次）。分片的网络错误才值得重试。
    const { MANIFEST_LOAD_ERROR, MANIFEST_LOAD_TIMEOUT, MANIFEST_PARSING_ERROR } = window.Hls.ErrorDetails;
    if ([MANIFEST_LOAD_ERROR, MANIFEST_LOAD_TIMEOUT, MANIFEST_PARSING_ERROR].includes(data.details)) return retryNative('线路出错');
    // 网络错误：重新拉流，最多 3 次（加载成功一个分片就清零）
    if (data.type === window.Hls.ErrorTypes.NETWORK_ERROR && networkRetries < 3) {
      networkRetries++;
      setTimeout(() => { if (hls === player) player.startLoad(); }, 500 * networkRetries);
      return;
    }
    // 解码错误：先让 hls.js 自己恢复；第二次连音频编码一起换
    if (data.type === window.Hls.ErrorTypes.MEDIA_ERROR && mediaRecoveries < 2) {
      mediaRecoveries++;
      if (mediaRecoveries === 2) player.swapAudioCodec();
      player.recoverMediaError();
      return;
    }
    retryNative('线路出错');
  });
  player.on(window.Hls.Events.FRAG_LOADED, () => {
    if (hls !== player) return;
    networkRetries = 0;
    applyBufferTarget();
    checkLineSpeed();
    recordLine();
  });
  // 清单拿到了说明线路是通的，给第一个分片再留 15 秒，慢的源不至于还没开播就被换掉
  player.on(window.Hls.Events.MANIFEST_PARSED, () => {
    if (hls !== player) return;
    clearTimeout(startTimer);
    startTimer = setTimeout(() => failover('超时'), 15000);
  });
  player.on(window.Hls.Events.LEVEL_SWITCHED, (_, data) => {
    if (hls !== player) return;
    ads.level = data.level;
    if (ads.levels.has(data.level)) ads.candidates = ads.levels.get(data.level);
  });
  player.loadSource(url);
  player.attachMedia(v);
}

function detachPlayer() {
  clearTimeout(startTimer);
  prefetcher?.disable();
  prefetcher = null;
  const player = hls;
  hls = null;
  if (player) {
    player.destroy();
  } else if (v.hasAttribute('src')) {
    v.removeAttribute('src');
    v.load(); // 取消旧的原生请求，再等新线路的播放组件
  }
}

async function playOption(index, { keepTime = false, handoff = null } = {}) {
  const option = state.options[index];
  if (!option) return;
  clearTimeout(state.startWait);
  if (!handoff && state.cast && v.remote?.state === 'disconnected') clearCast();
  state.castTime = handoff?.time ?? null;
  if (keepTime) {
    const time = v.currentTime;
    // 已加载时 0 秒就是片头。尚未读到媒体信息时的 0 不能覆盖待恢复的进度。
    if (time > 0 || v.readyState > 0) state.resume = Math.max(0, time - 5);
    if (time > 0) state.switched = true;
  }
  const autoplay = handoff ? !handoff.paused : !v.paused || state.switched || state.autoplay !== false;
  detachPlayer();
  resetLine(option.url); // 先记下上一条线路量到的速度，下面的列表就能显示出来
  state.started = true;
  selectOption(option);
  message.hidden = true;
  vp.classList.add('is-loading');
  resetAds();
  const token = ads.token;
  // HTTP 地址浏览器不让播：有些 CDN 两种协议都支持，换成 HTTPS 试一次。
  const url = option.insecure ? option.url.replace(/^http:/, 'https:') : option.url;
  startTimer = state.cast?.phase === 'preparing'
    ? setTimeout(() => castFailed('准备投屏超时，请重试或换一条线路'), 8000)
    : setTimeout(() => failover('超时'), 15000);
  v.preload = 'metadata';
  const native = /\.mp4(\?|#|$)/i.test(url) || useNative(option, url);
  if (state.cast && !handoff) {
    // 投屏中换线，断开时按新线路的播放方式恢复。新视频还没读到进度时用换线目标。
    state.cast.restoreHls = !native && window.Hls?.isSupported() !== false;
    state.cast.before = { time: state.resume, paused: !autoplay };
  }
  if (native || state.cast) {
    v.src = url;
  } else {
    try {
      await loadHls();
    } catch {
      if (state.started && token === ads.token) showMessage(h('p', { text: '播放组件加载失败，请刷新重试。' }));
      return;
    }
    if (!state.started || token !== ads.token) return;
    if (window.Hls?.isSupported()) {
      attachHls(url);
    } else if (v.canPlayType('application/vnd.apple.mpegurl')) {
      v.src = url;
    } else {
      return showMessage(h('p', { text: '当前浏览器不支持播放这种视频。' }));
    }
  }
  if (autoplay) v.play().catch(() => {});
  if (!hls) prepareAds(url); // 用 hls.js 时，广告分析由 playlistObserver 做
  updateDownload(url);
}

// 第三方下载：把当前这一集的地址交给第三方的 M3U8 下载工具。在新标签页打开，不带来源页面地址。
function updateDownload(url) {
  const link = d.getElementById('dl-link');
  if (!link) return;
  link.href = 'https://www.zngg.net/tool/detail/M3U8V2Pro?url=' + encodeURIComponent(url);
  link.hidden = false;
}

v.addEventListener('error', () => {
  if (!state.started || !v.error) return;
  // 原生播放失败不代表 hls.js 播不了，不能把这条线路记为失效。
  if (state.cast?.restoreHls && v.remote?.state === 'disconnected') {
    return castFailed('浏览器无法直接播放这条线路，请换一条线路投屏');
  }
  failover('线路出错');
});

/**
 * hls.js 播不了这条线路：Safari 上先用系统播放器再试一次（有些视频服务器只允许系统播放器访问，
 * 能播起来就记住这台服务器，下次直接用系统播放器），不行再换下一条。
 */
function retryNative(reason) {
  const option = state.options[state.current];
  if (appleSafari && option && !option.native && !state.cast) {
    option.native = true;
    showHint('换用系统播放器重试…', 1600);
    playOption(state.current, { keepTime: true });
    return;
  }
  failover(reason);
}

function stopPlayback() {
  state.started = false;
  clearCast();
  detachPlayer();
  resetLine();
  selectOption(null);
}

function finishExhausted() {
  stopPlayback();
  if (!local && state.queryDone && !state.autoRequeried) {
    state.failed.clear();
    showHint('线路不可用，正在重新查询…', 2000);
    findSources(true);
    return;
  }
  const http = state.options.length > 0 && state.options.every((o) => o.insecure);
  showMessage(h('p', { text: http ? '这一集只有 HTTP 地址，浏览器不允许在 HTTPS 页面里播放。' : '这一集在你的源里都没能播放。' }),
    h('button', { class: 'btn btn-glass', type: 'button', text: '重新查询', onclick: () => { state.failed.clear(); message.hidden = true; findSources(true); } }));
}

function failover(reason) {
  const option = state.options[state.current];
  if (!option || state.failed.has(line.url)) return;
  clearTimeout(startTimer);
  state.failed.add(line.url);
  // 按排好的顺序往下换，先跳过检查判成播不了的
  const candidates = state.options.filter((o) => !state.failed.has(o.url) && !o.unsure);
  const next = state.options.indexOf(candidates.find((o) => !isDead(o)) ?? candidates[0]);
  if (next < 0 && local && !state.fallback) {
    // 原来那个源的地址都播不了（比如视频被删了）：去其他源找同一部
    stopPlayback();
    const { signal } = state.queryController;
    sources.getSources().then((list) => {
      if (!signal.aborted) searchOthers(list, state.entries.filter((e) => !e.other), `「${option.name}」上的视频播放不了`);
    });
    return;
  }
  if (next < 0 && manual) {
    stopPlayback();
    showMessage(h('p', { text: option.insecure
      ? '这是 HTTP 链接，浏览器不允许在 HTTPS 页面里播放。换成 HTTPS 地址再试试。'
      : '这个链接播放不了：可能已经过期，或者对方的服务器不允许在其他网站播放。' }),
    h('button', { class: 'btn btn-glass', type: 'button', text: '重试', onclick: () => openLink(option.url) }));
    return;
  }
  if (next < 0 && !state.queryDone) {
    stopPlayback();
    state.autoplay = true;
    vp.classList.add('is-loading');
    showHint(`${option.name}${reason}，正在等待其他源…`, 2000);
    return;
  }
  if (next < 0) {
    finishExhausted();
    return;
  }
  showHint(`${option.name}${reason}，正在切换…`, 2000);
  state.autoplay = true;
  playOption(next, { keepTime: true });
}

v.addEventListener('loadedmetadata', () => {
  clearTimeout(startTimer);
  d.getElementById('vp-dur').textContent = fmt(v.duration);
  if (state.castTime != null) {
    if (state.castTime > 0 && state.castTime < v.duration) v.currentTime = state.castTime;
    state.castTime = null;
    if (state.cast?.phase === 'preparing') pickCastDevice();
  } else if (state.resume > 5 && state.resume < v.duration - 15) {
    v.currentTime = state.resume;
    showHint(state.switched ? '已切换来源，进度可能有几秒偏差' : `从 ${fmt(state.resume)} 继续播放`, 2400);
  }
  if (manual) { rememberLink(state.manual.url, { dur: Math.round(v.duration || 0) }); return; }
  if (local) discoverLocal();
  const option = state.options[state.current];
  // hls.js 打不开、系统播放器能播：记住这台服务器，下次直接用系统播放器
  if (option?.native && !nativeHLS && !state.cast) lines.markNative(hostOf(option.url));
  if (option) sources.setLast(local ? 'p:' + state.rid : 'm:' + state.media.id, { source: option.key, line: option.line });
  loadDanmaku();
});

const play = () => {
  if (!state.started) { state.autoplay = true; const index = pickStart(true); if (index >= 0) playOption(index); return; }
  v.play().catch(() => {});
};
const toggle = () => (v.paused ? play() : v.pause());

srcBox.addEventListener('click', (ev) => {
  const button = ev.target.closest('[data-index]');
  if (!button || +button.dataset.index === state.current) return;
  state.failed.delete(state.options[+button.dataset.index].url);
  state.autoplay = !v.paused || !state.started;
  playOption(+button.dataset.index, { keepTime: true });
});

function goEpisode(episode) {
  saveProgress({ keepalive: true });
  if (!local) { location.href = episodeHref(episode); return; }
  location.hash = `rid=${state.rid}&e=${episode}`;
}
// 没有元数据的作品：换集只改 # 后面的部分，页面不重新加载。
addEventListener('hashchange', () => { if (local) location.reload(); });
epGrid.addEventListener('click', (ev) => {
  const link = ev.target.closest('[data-ep]');
  if (!link || !local) return;
  ev.preventDefault();
  goEpisode(+link.dataset.ep);
});

// ---------- 进度 ----------

let lastSaved = 0;
function saveProgress({ keepalive = false, ended = false } = {}) {
  const duration = v.duration || 0, position = v.currentTime || 0;
  if (!state.started || !duration || (position < 5 && !ended)) return;
  const completed = ended || position / duration > 0.93;
  lastSaved = Date.now();
  if (manual) {
    rememberLink(state.manual.url, { pos: Math.round(position), dur: Math.round(duration), done: completed }, v.paused || ended);
    return;
  }
  if (!local) {
    reportPosition({ media_id: state.media.id, season: state.season, episode: state.episode, position, duration, completed }, { keepalive });
    return;
  }
  const option = state.options[state.current];
  savePrivate(state.rid, {
    title: state.media.title, year: state.media.year || 0, type: state.media.type, pic: option?.pic || state.media.pic || '',
    source: option?.key ?? state.media.source, vodId: option?.vodId ?? state.media.vodId, line: option?.line ?? '',
    ep: state.episode, pos: Math.round(position), dur: Math.round(duration), done: completed, at: Date.now(),
  }, { keepalive }).catch(() => {});
}
v.addEventListener('pause', () => saveProgress());
// 往前缓冲多少，按情况调整（只对 hls.js 有效；Safari 的系统播放器自己决定）：
// - 下载速率达到当前播放倍速的 2 倍：以 60 秒为目标；
// - 下载余量较小时：边播边多攒到 3 分钟，扛住更长的低谷；
// - 暂停：用户多半去干别的了，趁这时攒到 5 分钟。
// 线路比视频码率还慢时，缓冲多少都会被耗光，这时靠的是提示换线路。
const BUFFER = {
  normal: { maxBufferLength: 60, maxMaxBufferLength: 180, maxBufferSize: 90 * 1000 * 1000 },
  marginal: { maxBufferLength: 180, maxMaxBufferLength: 300, maxBufferSize: 120 * 1000 * 1000 },
  paused: { maxBufferLength: 300, maxMaxBufferLength: 600, maxBufferSize: 150 * 1000 * 1000 },
};
function applyBufferTarget() {
  if (!hls) return;
  const limited = line.meter.known && line.meter.value < 2 * prefs.playbackRate;
  const mode = v.paused && !v.ended ? 'paused' : limited ? 'marginal' : 'normal';
  Object.assign(hls.config, BUFFER[mode]); // hls.js 每一拍都按配置检查缓冲目标，改了就会接着下载
}
v.addEventListener('pause', applyBufferTarget);
v.addEventListener('play', applyBufferTarget);
// 不注册 unload，这样浏览器的页面缓存（后退秒开）还能用。
// 离开页面、切到后台：进度和量到的线路速度都立即存（速度记录平时攒一会儿再写，页面关了就来不及了）
addEventListener('pagehide', () => { saveProgress({ keepalive: true }); recordLine(true); lines.flush(); });
d.addEventListener('visibilitychange', () => { if (d.hidden) { saveProgress({ keepalive: true }); recordLine(true); lines.flush(); } });

// ---------- 状态同步 ----------

v.addEventListener('play', () => { vp.dataset.state = 'playing'; wake(); });
v.addEventListener('pause', () => { stopBufferingTimers(); line.phase = 'idle'; vp.dataset.state = 'paused'; wake(); });
// 卡住超过 1.2 秒：先看是不是卡在刚跳过的广告结尾，是的话跳到已经缓冲好的位置；否则让 hls.js 重新拉流。
let stallTimer = 0, bufferingTimer = 0;

function stopBufferingTimers() {
  clearTimeout(stallTimer);
  clearTimeout(bufferingTimer);
  bufferingTimer = 0;
}
v.addEventListener('waiting', () => {
  vp.classList.add('is-loading');
  clearTimeout(stallTimer);
  const nearAd = skippedAdAt(v.currentTime);
  stallTimer = setTimeout(() => {
    if (v.paused || v.readyState >= 3) return;
    if (!jumpPastAd(skippedAdAt(v.currentTime))) hls?.startLoad();
    v.play().catch(() => {});
  }, nearAd ? 400 : 1200);
  // 首次起播和跳转后都要等到 playing，才把下一次 waiting 当作卡顿。
  if (line.phase === 'playing' && !dragging && !v.seeking && !v.paused && v.readyState < 3) {
    line.phase = 'stalled';
  }
  line.lastStall = Date.now();
  if (probeJob && !probeJob.urgent) probeJob.controller.abort(); // 播放一卡，主动试下马上停
  if (!bufferingTimer) showBuffering();
});
v.addEventListener('seeking', () => {
  line.phase = 'idle';
  if (probeJob && !probeJob.urgent) probeJob.controller.abort();
});
for (const type of ['playing', 'canplay', 'seeked']) {
  v.addEventListener(type, () => {
    vp.classList.remove('is-loading');
    stopBufferingTimers();
    if (spinText) spinText.textContent = '';
    if (type === 'playing' || (type === 'seeked' && !v.paused && v.readyState >= 3)) line.phase = 'playing';
    else if (line.phase === 'stalled') line.phase = 'idle';
  });
}

// ---------- 线路速度 ----------
// 资源站的线路速度差别很大。规则见 lib/linespeed.js，测量见 core/linecheck.js：
// - 正在播的线路边播边量"倍速"（每秒能下载几秒视频），记在本机，下次排序用；
// - 其他线路：开播时只读清单（几 KB），出画面后再打开一段视频，看能不能播、视频服务器回应快不快；
// - 没有速度记录的、排在前面的线路，缓冲充足时一条一条试下（最多 1.5 MB），播放一卡就停；
// - 只有播放中卡顿才提示换线；流畅时即使测速偏慢也只在后台测速。

const spinText = vp.querySelector('.vp-spin-text');
// url：meter 量的是哪条线路（播放地址）。换线路时 state.current 已经指向新线路，记录要用这里的，不能记到新线路头上
const line = { meter: new BusyMeter(), host: '', url: '', phase: 'idle', lastStall: 0 };
const PROBE_BUFFER = 30, PROBE_KEEP = 15; // 缓冲 30 秒以上才主动试下；掉到 15 秒以下就停
const probedHosts = new Set(); // 这一页试下过的视频服务器
let probeJob = null, probedAt = 0, checksRunning = false, checkTimer = 0, recordedAt = 0;

/** 换线路、换地址前调用：先把上一条线路量到的速度记下来，再从头量 url 这一条。 */
function resetLine(url = '') {
  stopBufferingTimers();
  recordLine(true);
  line.meter = new BusyMeter();
  line.host = ''; line.url = url; line.phase = 'idle';
  if (spinText) spinText.textContent = '';
}

/** 把正在播的线路实测的速度记下来（最多 30 秒一次）。 */
function recordLine(force = false) {
  if (!line.url || !line.host || !line.meter.known || state.manual) return;
  if (!force && Date.now() - recordedAt < 30000) return;
  recordedAt = Date.now();
  lines.recordSpeed(line.host, line.meter.value, line.url);
  refreshLabels();
}

function bufferAhead() {
  const t = v.currentTime;
  for (let i = 0; i < v.buffered.length; i++) if (v.buffered.start(i) <= t + 0.5 && v.buffered.end(i) > t) return v.buffered.end(i) - t;
  return 0;
}

/**
 * 检查其他线路。开播前后只读清单（segment 为 false，几 KB）；出画面以后再打开视频段。
 * 一批查完再重新排序一次，不让列表跟着每个结果跳。
 */
function scheduleChecks(segment = state.playing) {
  if (state.manual) return;
  clearTimeout(checkTimer);
  checkTimer = setTimeout(async () => {
    const run = lines.queue(4);
    // 还没查过的；或者只读过清单、这回要接着碰视频段的。判成播不了的不再查
    const needs = (o) => { const c = lines.cachedCheck(o.url); return !c || (segment && c.status === 'ok' && !c.ttfb); };
    const todo = state.options.filter((o, i) => i !== state.current && !o.insecure && needs(o));
    if (!todo.length) return;
    checksRunning = true;
    renderOptions();
    await Promise.allSettled(todo.map((o) => run(() => lines.check(o.url, { segment, corsMatters }))));
    checksRunning = false;
    rankOptions();
    renderOptions();
    maybeProbe();
  }, 300);
}
v.addEventListener('playing', () => { if (!state.playing) { state.playing = true; scheduleChecks(true); } });

/** 该试下哪条：排在前 3 位（按不同的视频服务器算）、还没有速度、这一页没试过的。 */
function probeCandidate() {
  const current = state.options[state.current];
  const seen = new Set([line.host || (current ? lines.segmentHostFor(current.url) : '')]);
  let counted = 0;
  for (const option of state.options) {
    if (counted >= 3) break;
    if (option === current || option.insecure || option.unsure || state.failed.has(option.url) || isDead(option)) continue;
    const host = lines.segmentHostFor(option.url);
    if (seen.has(host)) continue;
    seen.add(host);
    counted++;
    if (!lines.ratioFor(option.url) && !probedHosts.has(host)) return option;
  }
  return null;
}

/**
 * 主动试下一条线路。平时要满足：缓冲 30 秒以上、没在拖动或卡顿、页面在前台、没开省流量，一次只试一条；
 * urgent（当前线路偏慢或卡住）时不看缓冲，但一分钟最多一次。
 */
function maybeProbe({ urgent = false } = {}) {
  if (probeJob || !state.started || state.manual || d.hidden || lines.saveData()) return;
  if (!urgent && (bufferAhead() < PROBE_BUFFER || v.seeking || vp.classList.contains('is-loading') || Date.now() - line.lastStall < 10000)) return;
  if (Date.now() - probedAt < (urgent ? 60000 : 5000)) return;
  const option = probeCandidate();
  if (!option) return;
  const host = lines.segmentHostFor(option.url);
  probedHosts.add(host);
  probedAt = Date.now();
  probeJob = { controller: new AbortController(), url: option.url, urgent };
  renderOptions(); // 显示"测速中…"
  lines.probe(option.url, { signal: probeJob.controller.signal, corsMatters }).catch(() => 0).then((ratio) => {
    probeJob = null;
    if (!ratio) probedHosts.delete(host); // 被打断或测不出来：之后还可以再试
    rankOptions();
    renderOptions();
    if (line.phase === 'stalled') offerFaster();
  });
}
// 边播边看：缓冲够了就试下；缓冲掉下去就停
let probeTick = 0;
v.addEventListener('timeupdate', () => {
  if (Date.now() - probeTick < 2000) return;
  probeTick = Date.now();
  if (probeJob && !probeJob.urgent && bufferAhead() < PROBE_KEEP) probeJob.controller.abort();
  else maybeProbe();
});

/** 缓冲时在转圈下面显示下载速度。 */
function showBuffering() {
  bufferingTimer = 0;
  if (!vp.classList.contains('is-loading')) return;
  if (line.phase === 'stalled') checkLineSpeed();
  if (spinText) {
    const speed = formatSpeed(line.meter.bytesPerSecond);
    spinText.textContent = speed ? `正在缓冲 · ${speed}` : '正在缓冲…';
  }
  bufferingTimer = setTimeout(showBuffering, 1000);
}

/** 提示换到更快的线路：一个按钮，点了才换。同一次卡顿只提示一次。 */
function offerLine(option, ratio) {
  if (line.phase !== 'stalled' || !state.started || dragging || v.seeking || v.paused || v.readyState >= 3) return;
  if (!adBox.hidden) return; // 广告提示结束时仍在缓冲，下一轮再试
  line.phase = 'offered';

  const times = ratio / Math.max(line.meter.value, 0.1);
  adBox.replaceChildren(h('span', { text: `当前线路偏慢，「${option.name} · ${option.line}」${times >= 1.5 ? `快 ${times.toFixed(1)} 倍` : '更快'}` }),
    // 后台刷新会重建线路对象，只切到测速时看到的地址。
    h('button', { type: 'button', text: '切换线路', onclick: () => {
      hideAdBox();
      const index = state.options.findIndex((o) => optionKey(o) === optionKey(option));
      if (index >= 0) playOption(index, { keepTime: true });
    } }),
    h('button', { type: 'button', 'aria-label': '关闭', text: '×', onclick: hideAdBox }));
  adBox.hidden = false;
  ads.prompt = 'line';
  // 提示框也用于广告和后续换线提醒，只关闭本次提示。
  const prompt = adBox.firstChild;
  setTimeout(() => {
    if (adBox.firstChild === prompt) hideAdBox();
  }, 15_000);
}

/** 返回是否有明显更快的线路。只有播放中卡顿才提示。 */
function offerFaster() {
  const current = state.options[state.current];
  const known = state.options.map((option, index) => ({ index, ratio: option === current || option.unsure || option.insecure || state.failed.has(option.url) || isDead(option) ? 0 : lines.ratioFor(option.url) }))
    .filter((p) => p.ratio > 0);
  const faster = fasterLine(line.meter.value, known, prefs.playbackRate);
  if (faster) offerLine(state.options[faster.index], faster.ratio);
  return !!faster;
}

/** 测速偏慢或卡顿，且没有已知更快的线路时，试下一条（一分钟最多一次）。 */
function checkLineSpeed() {
  if (state.options.length < 2 || (line.phase !== 'stalled' && !line.meter.isSlow(prefs.playbackRate))) return;
  if (!offerFaster()) maybeProbe({ urgent: true });
}

/** 快看完时，先把下一集的播放清单取一次：DNS、TLS 连接和 CDN 缓存都热了，换集更快。 */
let warmed = '';
function warmNextEpisode() {
  const option = state.options[state.current];
  if (!state.next || !option || !state.entries) return;
  const entry = state.entries.find((e) => e.key === option.key && e.status === 'ok');
  const sourceLine = entry?.item.lines.find((l) => l.name === option.line);
  const next = sourceLine && findEpisode(sourceLine, state.next, state.isMovie, episodeKey());
  if (!next || next.url === warmed || next.insecure) return;
  warmed = next.url;
  fetchPlaylist(next.url, 8000).catch(() => {});
}
let dragging = false;
const setPos = (p) => bar.style.setProperty('--pos', (Math.min(1, Math.max(0, p)) * 100).toFixed(2) + '%');
v.addEventListener('timeupdate', () => {
  const t = v.currentTime, duration = v.duration || 0;
  if (!dragging) setPos(duration ? t / duration : 0);
  d.getElementById('vp-cur').textContent = fmt(t);
  const left = duration - t;
  const showNext = !!state.next && prefs.autoNext && !state.nextDismissed && duration > 60 && left < 20;
  nextCard.classList.toggle('show', showNext);
  if (showNext) nextCard.querySelector('.ring').style.setProperty('--deg', (((20 - left) / 20) * 360).toFixed(0) + 'deg');
  if (!v.paused && Date.now() - lastSaved > 30000) saveProgress();
  checkAds(t);
  tickDanmaku(t);
  if (left > 0 && left < 90) warmNextEpisode();
});
v.addEventListener('progress', () => {
  if (!v.duration || !v.buffered.length) return;
  bar.style.setProperty('--buf', ((v.buffered.end(v.buffered.length - 1) / v.duration) * 100).toFixed(1) + '%');
});
function showFinishRoute() {
  const box = d.getElementById('vp-finish');
  const mediaId = state.media?.id;
  if (!box || !mediaId) return;
  const escHtml = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  fetch(`/api/tonight/next/${mediaId}`, { headers: { Accept: 'application/json' } })
    .then((r) => r.ok ? r.json() : null)
    .then((data) => {
      const items = Array.isArray(data?.items) ? data.items : [];
      if (!items.length) return;
      box.innerHTML = `<div class="vp-finish-box">
        <div class="vp-finish-head">
          <b>看完啦，接下来适合接</b>
          <div class="vp-finish-acts">
            <button type="button" class="btn btn-glass" data-finish-act="replay">重播</button>
            <button type="button" class="btn btn-glass" data-finish-act="close">关闭</button>
          </div>
        </div>
        <div class="next-route-grid">${items.map((it) => `<a class="nr-card" href="${escHtml(it.href)}">
          <div class="nr-art" style="--c:${escHtml(it.color || '')}">${it.poster ? `<img src="${escHtml(it.poster)}" alt="《${escHtml(it.title)}》海报">` : ''}</div>
          <div class="nr-body">
            <span class="nr-tag${it.tag === '换换口味' ? ' is-alt' : ''}">${escHtml(it.tag || '')}</span>
            <strong>${escHtml(it.title)}</strong>
            <span class="nr-meta">${escHtml([it.rating ? `★ ${it.rating}` : '', it.year || '', it.genres?.[0] || it.type_name || ''].filter(Boolean).join(' · '))}</span>
            <span class="nr-reason">${escHtml(it.reason || '')}</span>
          </div>
        </a>`).join('')}</div>
      </div>`;
      box.hidden = false;
      box.onclick = (ev) => {
        const act = ev.target.closest('[data-finish-act]')?.dataset.finishAct;
        if (act === 'close') { box.hidden = true; }
        else if (act === 'replay') { box.hidden = true; v.currentTime = 0; v.play().catch(() => {}); }
      };
    })
    .catch(() => {});
}
function finishEpisode() {
  saveProgress({ ended: true, keepalive: true });
  if (state.next && prefs.autoNext && !state.nextDismissed) {
    goEpisode(state.next);
    return;
  }
  showFinishRoute();
}
v.addEventListener('ended', finishEpisode);

// 第一次开始播放时提醒：资源站常在视频里插博彩、贷款广告。
v.addEventListener('playing', () => {
  const warn = d.getElementById('vp-warn');
  if (!warn || warn.dataset.shown) return;
  warn.dataset.shown = '1';
  warn.hidden = false;
  setTimeout(() => {
    warn.hidden = true;
    if (fine || prefs.gestureHint || v.paused || d.hidden || locked() || !vp.classList.contains('is-idle') ||
        hint.classList.contains('show') || !adBox.hidden || guide?.open || castDialog?.open) return;
    showHint('双击左侧快退 10 秒，右侧快进 10 秒', 3600);
    prefs.gestureHint = true;
    savePrefs();
  }, 6000);
}, { once: true });

// 投屏入口：苹果设备的 Safari 用系统 AirPlay 选择器，安卓用 Remote Playback API（见下面"投屏"一节）。
// 都由系统在打开选择器后列出可用设备。
const cast = castMode(v, navigator.userAgent);
q('[data-act="airplay"]').hidden = cast !== 'airplay';
q('[data-act="cast"]').hidden = cast !== 'remote' || !castDialog;
const castHelp = q('#vp-cast-help');
if (castHelp && /Android/i.test(navigator.userAgent)) castHelp.hidden = false;
v.addEventListener('seeking', () => { danmakuIndex = -1; });

// ---------- 投屏（安卓） ----------
// hls.js 的 MediaSource 地址不能交给电视。只有这类线路才临时切到原生播放，
// 等 loadedmetadata 再调选择器。切换前后都保留进度和暂停状态，不走换源回退。
const castPosition = () => ({ time: v.currentTime, paused: v.paused });

function clearCast() {
  const session = state.cast;
  if (!session) return; // 投屏已结束后的错误说明由用户关闭，后台自动换线时保留。
  state.cast = null;
  if (session.phase === 'preparing') hint.classList.remove('show');
  session.unwatch?.();
  if (castDialog?.open) castDialog.close();
}

function stopCast() {
  const session = state.cast;
  clearCast();
  if (!session?.restoreHls) return;
  const handoff = session.phase === 'preparing' || !v.readyState || v.error ? session.before : castPosition();
  playOption(state.current, { handoff });
}

function castPanel(text, action) {
  q('#vp-cast-status').textContent = text;
  castDialog.querySelector('[data-act="cast"]').textContent = action;
  if (!castDialog.open) castDialog.showModal();
}

function castFailed(text) {
  stopCast();
  if (text) castPanel(text, '重试');
}

function waitForDevice(error) {
  const session = state.cast;
  session.phase = 'waiting';
  const action = error.name === 'NotFoundError' ? '重新搜索' : '选择设备';
  castPanel(castErrorText(error), action);
  session.unwatch = watchCastDevices(v.remote, (available) => {
    if (castDialog.open) castPanel(available ? '已发现可投屏的设备' : castErrorText(error), available ? '选择设备' : action);
  });
}

async function pickCastDevice() {
  const session = state.cast;
  session.unwatch?.();
  session.unwatch = null;
  hint.classList.remove('show');
  if (navigator.userActivation && !navigator.userActivation.isActive) {
    return waitForDevice({ name: 'InvalidAccessError' });
  }
  session.phase = 'prompt';
  if (castDialog.open) castDialog.close();
  try {
    await v.remote.prompt();
  } catch (error) {
    if (state.cast !== session || v.remote?.state !== 'disconnected') return;
    if (error.name === 'InvalidAccessError' || error.name === 'NotFoundError') return waitForDevice(error);
    castFailed(castErrorText(error));
    if (error.name === 'NotAllowedError' && !fine) showHint('未选择设备，可在「手势」里查看投屏说明', 4200);
  }
}

function castPrompt() {
  const remote = v.remote;
  if (!remote?.prompt || !castDialog) return showHint('当前浏览器不支持网页投屏');
  if (remote.state !== 'disconnected') return remote.prompt().catch(() => {});
  if (state.cast?.phase === 'waiting') return pickCastDevice();
  if (state.cast) return;
  if (!state.started || state.current < 0 || !v.readyState) {
    if (castDialog.open) return castPanel('正在恢复播放，请等视频加载好后再试', '重试');
    return showHint('等视频加载好后再投屏', 2400);
  }
  const before = castPosition();
  state.cast = { before, restoreHls: !!hls, phase: 'preparing' };
  if (!hls) return pickCastDevice();
  if (castDialog.open) castDialog.close();
  showHint('正在准备投屏…', 8000);
  playOption(state.current, { handoff: before });
}

if (cast === 'remote' && castDialog) {
  castDialog.addEventListener('close', () => {
    if (!castDialog.open && state.cast?.phase === 'waiting') stopCast();
  });
  v.remote.addEventListener('connect', () => {
    if (state.cast) {
      state.cast.phase = 'connected';
      state.cast.unwatch?.();
      state.cast.unwatch = null;
    }
    if (castDialog.open) castDialog.close();
    showHint('正在电视上播放', 2400);
  });
  v.remote.addEventListener('disconnect', () => {
    if (!state.cast) return;
    if (state.cast.phase !== 'connected') return castFailed('未能连接电视，请检查网络后重试');
    stopCast();
    showHint('已停止投屏', 1600);
  });
}
// AirPlay 结束：为了投屏换成系统播放器的线路，换回 hls.js
if (cast === 'airplay') {
  v.addEventListener('webkitcurrentplaybacktargetiswirelesschanged', () => {
    const option = state.options[state.current];
    if (v.webkitCurrentPlaybackTargetIsWireless || !option?.airplay) return;
    option.airplay = false;
    playOption(state.current, { keepTime: true });
  });
}

// ---------- 广告跳过 ----------
// 判断完全在本地完成：分析播放清单的文本算出指纹，和服务器下发的列表比对。
// 发给服务器的只有用户主动投的票（一个指纹加"是 / 不是"）。

const ads = {
  enabled: d.body.dataset.adskip === 'true', list: null, candidates: [], undone: new Set(), asked: new Set(), yes: new Set(), recovered: new Set(), prompt: null,
  token: 0,          // 换线路时加一，丢掉上一条线路迟到的分析结果
  levels: new Map(), // 清晰度序号 → 这一路的候选片段（各清晰度的分片地址不同，指纹也不同）
  level: -1,         // 正在播放的清晰度
};

function resetAds() {
  ads.token++;
  ads.candidates = [];
  ads.levels.clear();
  ads.level = -1;
  hideAdBox();
}

/** 分析一份媒体播放清单。url 必须是跳转之后的最终地址（分片的相对路径以它为准）。 */
async function analyzePlaylist(text, url, level, token) {
  const found = await analyze(text, url);
  const list = found.length ? await fingerprintList() : null;
  if (token !== ads.token) return;
  const candidates = found.map((c) => ({ ...c, status: lookup(list, c.hex) }));
  ads.levels.set(level, candidates);
  if (ads.level === -1 || ads.level === level) { ads.level = level; ads.candidates = candidates; }
}
function hideAdBox() { adBox.hidden = true; adBox.replaceChildren(); ads.prompt = null; }

async function fingerprintList() {
  if (ads.list) return ads.list;
  const cached = await idb.get('kv', 'fplist');
  if (cached) ads.list = parseList(cached.bytes);
  if (!cached || Date.now() - cached.at > 6 * 3600 * 1000) {
    try {
      const response = await api('/api/ad-fingerprints/list', { headers: cached?.etag ? { 'If-None-Match': cached.etag } : {} });
      if (response.status === 200) {
        const bytes = new Uint8Array(await response.arrayBuffer());
        const parsed = parseList(bytes);
        if (parsed) { ads.list = parsed; await idb.set('kv', 'fplist', { bytes, etag: response.headers.get('ETag'), at: Date.now() }); }
      } else if (response.status === 304 && cached) {
        await idb.set('kv', 'fplist', { ...cached, at: Date.now() });
      }
    } catch { /* 拿不到列表就不跳过任何片段 */ }
  }
  return ads.list;
}

/** 下载播放清单，返回 { text, url }。url 是跳转之后的最终地址。 */
async function fetchPlaylist(url, timeout = 6000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeout);
  try {
    const response = await fetch(url, { credentials: 'omit', referrerPolicy: 'no-referrer', signal: controller.signal });
    return response.ok ? { text: await response.text(), url: response.url || url } : { text: '', url };
  } catch { return { text: '', url }; } finally { clearTimeout(timer); }
}

/** 系统播放器（Safari）播放时没法看到它加载的清单，只能自己再下载一份来分析。 */
async function prepareAds(url) {
  if (!/\.m3u8(\?|#|$)/i.test(url)) return;
  const token = ads.token;
  let playlist = await fetchPlaylist(url);
  if (playlist.text && isMaster(playlist.text)) {
    const variant = pickVariant(playlist.text, playlist.url);
    playlist = variant ? await fetchPlaylist(variant) : { text: '', url: '' };
  }
  if (playlist.text && token === ads.token) await analyzePlaylist(playlist.text, playlist.url, 0, token);
}

/** 广告结尾之后、已经缓冲好的第一个位置。跳到正好的结尾有时会卡住（那里的分片还没下载）。 */
function afterAd(candidate) {
  const boundary = candidate.end, fallback = boundary + 0.5;
  try {
    for (let i = 0; i < v.buffered.length; i++) {
      const start = v.buffered.start(i), end = v.buffered.end(i);
      if (end <= boundary) continue;
      if (start > boundary + 0.5) break;
      const target = Math.max(fallback, start + 0.05);
      if (target < end) return Math.min(target, boundary + 0.5);
    }
  } catch { /* buffered 读不了就用默认值 */ }
  return Math.min(fallback, (v.duration || fallback) - 0.5);
}

/** 当前时间是不是在一段已经确认、正在跳过的广告附近。 */
function skippedAdAt(t) {
  return ads.candidates.find((c) => (c.status === 'confirmed' || ads.yes.has(c.hex)) && ads.enabled && !ads.undone.has(c.hex)
    && t >= c.start - 0.5 && t <= c.end + 0.45) ?? null;
}

/** 卡在广告结尾时跳到已缓冲的位置。每段广告只跳一次，避免来回跳。 */
function jumpPastAd(candidate) {
  if (!candidate || ads.recovered.has(candidate.hex + candidate.start)) return false;
  const target = afterAd(candidate);
  if (target <= v.currentTime + 0.01) return false;
  ads.recovered.add(candidate.hex + candidate.start);
  v.currentTime = target;
  hls?.startLoad();
  return true;
}

function vote(hex, kind) {
  if (!userId()) return; // 游客不投票：防止匿名刷票。跳过广告照样可以用
  api('/api/ad-fingerprints/vote', { method: 'POST', json: { fingerprint: hex, vote: kind } }).catch(() => {});
}

/**
 * 撤销自动跳过之后：问一句是不是跳错了。点"这段不是广告"就投一张否认票；
 * 投的人多了，这个指纹会变成已否认，大家都不会再跳过。只是想看看的话点"只是看看"，不投票。
 */
function offerNotAd(candidate) {
  if (!userId()) return hideAdBox();
  adBox.replaceChildren(h('span', { text: '跳错了吗？' }),
    h('button', { type: 'button', text: '这段不是广告', onclick: () => { vote(candidate.hex, 'reject'); hideAdBox(); toast('谢谢，已记下'); } }),
    h('button', { type: 'button', text: '只是看看', onclick: hideAdBox }));
  adBox.hidden = false;
  ads.prompt = 'undo';
  setTimeout(() => { if (ads.prompt === 'undo') hideAdBox(); }, 8000);
}

/**
 * 跳过一段广告，返回是不是片尾广告。
 * 片尾广告后面没有正片，跳过去还会落回广告里（自动跳过会每一帧重跳一次；手动跳过会停在最后半秒的广告上缓冲）。
 * 这种情况停在正片最后一帧、不露出广告画面，直接当作这一集播完。
 */
function skipAd(candidate) {
  const target = afterAd(candidate);
  const tail = target < candidate.end - 0.3;
  if (!tail) { v.currentTime = target; return false; }
  v.pause();
  v.currentTime = Math.max(0, candidate.start - 0.1);
  finishEpisode();
  return true;
}

function checkAds(t) {
  if (!ads.candidates.length) return;
  const candidate = ads.candidates.find((c) => t >= c.start && t < c.end - 0.3);
  if (!candidate) { if (ads.prompt && ads.prompt !== 'line' && ads.prompt !== 'undo') hideAdBox(); return; }
  const confirmed = candidate.status === 'confirmed' || ads.yes.has(candidate.hex);
  if (confirmed && ads.enabled && !ads.undone.has(candidate.hex)) {
    const tail = skipAd(candidate);
    adBox.replaceChildren(h('span', { text: tail ? `已跳过片尾 ${Math.round(candidate.dur)} 秒广告` : `已跳过 ${Math.round(candidate.dur)} 秒广告` }),
      h('button', { type: 'button', text: '撤销', onclick: () => { ads.undone.add(candidate.hex); v.currentTime = candidate.start; if (tail) v.play().catch(() => {}); offerNotAd(candidate); } }));
    adBox.hidden = false;
    ads.prompt = null;
    setTimeout(() => { if (!ads.prompt) hideAdBox(); }, 5000);
    return;
  }
  // 结构上很像广告，但还没有足够多的人确认：问一下用户。同一段只问一次。
  if (candidate.status !== 'unknown' || confirmed || ads.asked.has(candidate.hex) || ads.undone.has(candidate.hex)) return;
  ads.asked.add(candidate.hex);
  ads.prompt = candidate.hex;
  adBox.replaceChildren(h('span', { text: '这一段是广告吗？' }),
    h('button', { type: 'button', text: '是，跳过', onclick: () => { vote(candidate.hex, 'confirm'); ads.yes.add(candidate.hex); hideAdBox(); skipAd(candidate); } }),
    h('button', { type: 'button', text: '不是', onclick: () => { vote(candidate.hex, 'reject'); hideAdBox(); } }),
    h('button', { type: 'button', 'aria-label': '关闭', text: '×', onclick: hideAdBox }));
  adBox.hidden = false;
}

// 作品库里还没有、播放源给了豆瓣 ID 的：真正开始播放后让本站收录，后台去豆瓣抓资料。
// 之后搜索能直接匹配到作品页，本地观看记录也会在每天的检查里转成普通进度。每个页面只报一次。
let discovered = false;
function discoverLocal() {
  if (discovered || !/^\d{6,9}$/.test(state.media.doubanId ?? '')) return;
  discovered = true;
  api('/api/media/discover', { method: 'POST', json: { douban_id: state.media.doubanId } }).catch(() => {});
}

// ---------- 弹幕 ----------

const dmLayer = q('.vp-dm');
let danmaku = [], danmakuIndex = -1, danmakuLoaded = '';
const LANES = 6, laneFree = new Array(LANES).fill(0);

function danmakuQuery() {
  if (!local) return { media_id: state.media.id, season: state.season, episode: state.episode };
  return { title: state.media.title, season: 1, episode: state.episode };
}

// 第三方弹幕库第一次查一集比较慢，服务器没等到时返回 pending，这里隔几秒再取（那时一般已经进了服务器缓存）。
async function loadDanmaku(attempt = 0) {
  const key = new URLSearchParams(danmakuQuery()).toString();
  if (!attempt && danmakuLoaded === key) return;
  danmakuLoaded = key;
  try {
    const response = await api('/api/danmaku?' + key);
    if (!response.ok || danmakuLoaded !== key) return;
    const body = await response.json();
    if (danmakuLoaded !== key) return; // 等结果的时候已经换了集
    danmaku = body.items ?? [];
    danmakuIndex = -1;
    const more = body.pending && attempt < 4;
    d.getElementById('dm-count').textContent = more ? `${danmaku.length ? danmaku.length + ' 条，' : ''}弹幕库加载中…`
      : danmaku.length ? `${danmaku.length} 条` : '还没有弹幕';
    if (more) setTimeout(() => { if (danmakuLoaded === key) loadDanmaku(attempt + 1); }, 5000);
  } catch { /* 弹幕不影响播放 */ }
}

function spawn(item, mine = false) {
  if (vp.dataset.dm !== 'on' || d.hidden) return;
  const now = performance.now();
  let lane = laneFree.findIndex((t) => t < now);
  if (lane < 0) { if (!mine) return; lane = 0; }
  const span = h('span', { text: item.text, class: mine ? 'is-mine' : '' });
  span.style.top = `${(lane / LANES) * 100}%`;
  if (/^#[0-9A-F]{6}$/.test(item.color ?? '') && item.color !== '#FFFFFF') span.style.color = item.color;
  // 速度跟着弹幕设置和播放倍速走：2 倍速看的时候弹幕也快一倍
  const duration = (7 + Math.random() * 3) / prefs.dmSpeed / (v.playbackRate || 1);
  span.style.setProperty('--d', duration + 's');
  dmLayer.append(span);
  laneFree[lane] = now + duration * 1000 * 0.35;
  span.addEventListener('animationend', () => span.remove(), { once: true });
}

function tickDanmaku(t) {
  if (!danmaku.length || v.paused) return;
  if (danmakuIndex < 0) { danmakuIndex = danmaku.findIndex((item) => item.time >= t); if (danmakuIndex < 0) danmakuIndex = danmaku.length; return; }
  let shown = 0;
  while (danmakuIndex < danmaku.length && danmaku[danmakuIndex].time <= t) {
    if (shown++ < 4) spawn(danmaku[danmakuIndex]);
    danmakuIndex++;
  }
}

d.getElementById('dm-form')?.addEventListener('submit', async (ev) => {
  ev.preventDefault();
  const input = ev.target.elements.t, text = input.value.trim();
  if (!text) return;
  if (!state.started) return toast('开始播放后才能发弹幕');
  const item = { ...danmakuQuery(), time: v.currentTime, text, mode: 0, color: '#FFFFFF' };
  input.value = '';
  spawn(item, true);
  const response = await api('/api/danmaku', { method: 'POST', json: item }).catch(() => null);
  if (!response?.ok) {
    let reason = '发送失败';
    try { reason = (await response.json()).error ?? reason; } catch { /* 用默认提示 */ }
    toast(reason);
    return;
  }
  // 放进本页的弹幕列表（按时间排好），往回拉进度时还能看到自己发的。
  const at = danmaku.findIndex((x) => x.time > item.time);
  const index = at < 0 ? danmaku.length : at;
  danmaku.splice(index, 0, item);
  if (danmakuIndex >= 0 && index < danmakuIndex) danmakuIndex++; // 插在已经播过的位置：游标跟着后移，不重复弹出
  d.getElementById('dm-count').textContent = `${danmaku.length} 条`;
});

// ---------- 控件自动隐藏 ----------

let idleTimer = 0;
function wake() {
  vp.classList.remove('is-idle');
  clearTimeout(idleTimer);
  if (!v.paused && !menu.classList.contains('show') && !settings.classList.contains('show')) idleTimer = setTimeout(() => vp.classList.add('is-idle'), 3000);
}
const sleep = () => { if (!v.paused) { clearTimeout(idleTimer); vp.classList.add('is-idle'); } };
if (fine) {
  vp.addEventListener('pointermove', wake, { passive: true });
  vp.addEventListener('pointerleave', () => { if (!v.paused) idleTimer = setTimeout(sleep, 800); });
}

let hintTimer = 0;
function showHint(text, ms = 900) {
  hint.textContent = text;
  hint.classList.add('show');
  clearTimeout(hintTimer);
  hintTimer = setTimeout(() => hint.classList.remove('show'), ms);
}
function seekBy(seconds) {
  if (!Number.isFinite(v.duration) || v.duration <= 0) return;
  v.currentTime = Math.max(0, Math.min(v.duration - 0.5, v.currentTime + seconds));
  showHint(`${seconds > 0 ? '+' : '−'}${Math.abs(seconds)} 秒 · ${fmt(v.currentTime)}`);
}
function ripple(side) {
  const el = q(`.vp-ripple[data-side="${side}"]`);
  el.classList.remove('show'); void el.offsetWidth; el.classList.add('show');
}

// ---------- 进度条：拖动和悬停预览 ----------

const ratioAt = (x) => { const rect = bar.getBoundingClientRect(); return Math.min(1, Math.max(0, (x - rect.left) / rect.width)); };
function preview(x) {
  const p = ratioAt(x);
  bar.style.setProperty('--hov', p * 100 + '%');
  bar.querySelector('.tip').textContent = fmt(p * v.duration);
  return p;
}
bar.addEventListener('pointerdown', (ev) => {
  if (!v.duration) return;
  dragging = true;
  bar.setPointerCapture(ev.pointerId);
  bar.classList.add('is-drag');
  setPos(preview(ev.clientX));
});
bar.addEventListener('pointermove', (ev) => {
  if (!v.duration) return;
  const p = preview(ev.clientX);
  if (dragging) setPos(p);
});
bar.addEventListener('pointerup', (ev) => {
  if (!dragging) return;
  dragging = false;
  bar.classList.remove('is-drag');
  v.currentTime = ratioAt(ev.clientX) * v.duration;
  wake();
});
bar.addEventListener('pointercancel', () => { dragging = false; bar.classList.remove('is-drag'); });
bar.addEventListener('keydown', (ev) => {
  if (ev.key === 'ArrowLeft' || ev.key === 'ArrowRight') { ev.preventDefault(); ev.stopPropagation(); seekBy(ev.key === 'ArrowLeft' ? -5 : 5); }
});

// ---------- 画面上的手势 ----------
// 触屏：单击显隐控件，双击两侧快退快进，横滑拖进度，全屏或手机横屏时左侧调亮度、右侧调音量。
// 鼠标：单击播放或暂停，双击全屏。

const isControl = (el) => el.closest('button, a, dialog, .vp-bar, .vp-menu, .vp-msg, .vp-tip, input');
let gesture = null, tapTimer = 0, lastTap = 0, lastTapSide = 0;
const sideOf = (x) => {
  const rect = vp.getBoundingClientRect(), p = (x - rect.left) / rect.width;
  return p < 0.38 ? -1 : p > 0.62 ? 1 : 0;
};
const immersive = () => d.fullscreenElement === vp || matchMedia('(orientation: landscape) and (max-height: 520px)').matches;

const locked = () => vp.dataset.locked === '1';

let volumeWritable;
function setVolume(value) {
  if (v.muted && value <= 0) return showHint('已静音');
  const volume = Math.max(0, Math.min(1, value));
  // 首次在上限继续调高时，写回 1 无法辨别只读设备。用未播放的元素探测，避免改变正在播放的音量。
  try {
    if (volumeWritable == null && volume === v.volume) {
      const probe = d.createElement('video');
      probe.volume = 0.5;
      volumeWritable = probe.volume === 0.5;
    }
    if (volumeWritable !== false) {
      v.volume = volume;
      volumeWritable = Math.abs(v.volume - volume) < 0.0001;
    }
  } catch { volumeWritable = false; }
  if (!volumeWritable) return showHint('请用设备音量键调节');
  if (volume > 0) v.muted = false;
  showHint(`音量 ${Math.round(v.volume * 100)}%`, 1000);
}

// 长按画面：3 倍速快进，松手恢复。
function endFast(g) {
  clearTimeout(g?.pressTimer);
  if (g?.mode !== 'fast') return false;
  v.playbackRate = prefs.playbackRate;
  hint.classList.remove('show');
  return true;
}

vp.addEventListener('pointerdown', (ev) => {
  if (isControl(ev.target) || ev.isPrimary === false) return;
  if (locked()) { vp.classList.add('show-lock'); clearTimeout(vp._lockTimer); vp._lockTimer = setTimeout(() => vp.classList.remove('show-lock'), 2500); return; }
  gesture = { id: ev.pointerId, x: ev.clientX, y: ev.clientY, t0: v.currentTime, volume: v.muted ? 0 : v.volume,
    dim: +getComputedStyle(vp).getPropertyValue('--dim') || 0, mode: '', type: ev.pointerType };
  const current = gesture;
  if (!v.paused && state.started) {
    current.pressTimer = setTimeout(() => {
      if (gesture !== current || current.mode) return;
      current.mode = 'fast';
      v.playbackRate = 3;
      clearTimeout(hintTimer);
      hint.textContent = '3× 快进中';
      hint.classList.add('show');
      navigator.vibrate?.(10);
    }, 500);
  }
});
vp.addEventListener('pointermove', (ev) => {
  if (!gesture || ev.pointerId !== gesture.id) return;
  if (!gesture.mode && Math.hypot(ev.clientX - gesture.x, ev.clientY - gesture.y) > 12) clearTimeout(gesture.pressTimer);
  if (gesture.type !== 'touch' || gesture.mode === 'fast') return;
  const dx = ev.clientX - gesture.x, dy = ev.clientY - gesture.y, rect = vp.getBoundingClientRect();
  if (!gesture.mode && Math.hypot(dx, dy) > 12) {
    if (Math.abs(dx) > Math.abs(dy)) gesture.mode = 'seek';
    else if (immersive()) gesture.mode = gesture.x > rect.left + rect.width / 2 ? 'volume' : 'bright';
    else gesture.mode = 'none';
    if (gesture.mode !== 'none') vp.setPointerCapture(ev.pointerId);
  }
  if (gesture.mode === 'seek' && v.duration) {
    const span = Math.min(v.duration, 240);
    gesture.target = Math.min(v.duration, Math.max(0, gesture.t0 + (dx / rect.width) * span));
    const delta = gesture.target - gesture.t0;
    setPos(gesture.target / v.duration);
    showHint(`${fmt(gesture.target)} / ${fmt(v.duration)}  (${delta >= 0 ? '+' : '−'}${fmt(Math.abs(delta))})`, 1200);
    dragging = true;
  } else if (gesture.mode === 'volume') {
    setVolume(gesture.volume - dy / rect.height);
  } else if (gesture.mode === 'bright') {
    const dim = Math.min(0.75, Math.max(0, gesture.dim + dy / rect.height));
    vp.style.setProperty('--dim', dim.toFixed(2));
    showHint(`亮度 ${Math.round((1 - dim / 0.75) * 100)}%`, 1000);
  }
}, { passive: true });
vp.addEventListener('pointercancel', (ev) => {
  if (gesture?.id !== ev.pointerId) return;
  endFast(gesture); gesture = null; dragging = false;
});
vp.addEventListener('contextmenu', (ev) => { if (gesture?.mode === 'fast') ev.preventDefault(); });
vp.addEventListener('pointerup', (ev) => {
  if (!gesture || ev.pointerId !== gesture.id) return;
  const ended = gesture;
  gesture = null;
  if (endFast(ended)) return;
  if (ended.mode === 'seek') { dragging = false; if (ended.target != null) v.currentTime = ended.target; wake(); return; }
  if (ended.mode || isControl(ev.target)) return;
  const now = Date.now();
  if (ended.type !== 'touch') {
    if (now - lastTap < 280) { clearTimeout(tapTimer); fullscreen(); lastTap = 0; return; }
    lastTap = now;
    tapTimer = setTimeout(toggle, 220);
    return;
  }
  const side = sideOf(ev.clientX);
  if (side && now - lastTap < 300 && side === lastTapSide) {
    clearTimeout(tapTimer);
    seekBy(side * 10); ripple(side);
    lastTap = now; // 连续双击可以累计
    return;
  }
  lastTap = now; lastTapSide = side;
  clearTimeout(tapTimer);
  tapTimer = setTimeout(() => {
    if (!state.started) return play();
    if (vp.classList.contains('is-idle') || v.paused) wake(); else sleep();
  }, side ? 300 : 0);
});

// ---------- 按钮和键盘 ----------

function fullscreen() {
  if (d.fullscreenElement) return d.exitFullscreen();
  if (vp.requestFullscreen) {
    vp.requestFullscreen({ navigationUI: 'hide' }).then(() => screen.orientation?.lock?.('landscape').catch(() => {})).catch(() => {});
  } else if (v.webkitEnterFullscreen) v.webkitEnterFullscreen(); // iPhone 只能让 <video> 进入系统全屏
}
const actions = {
  toggle,
  back: () => seekBy(-5),
  fwd: () => seekBy(5),
  guide: () => {
    settings.classList.remove('show');
    menu.classList.remove('show');
    guide?.showModal();
    if (!fine && !prefs.gestureHint) { prefs.gestureHint = true; savePrefs(); }
  },
  close: (button) => button.closest('dialog').close(),
  next: () => { if (state.next) goEpisode(state.next); },
  mute: () => { v.muted = !v.muted; showHint(v.muted ? '已静音' : '取消静音'); },
  dm: () => {
    prefs.dm = !prefs.dm;
    savePrefs();
    applyPrefs();
    showHint(prefs.dm ? '弹幕已开启' : '弹幕已关闭');
  },
  speed: () => { settings.classList.remove('show'); menu.classList.toggle('show'); wake(); },
  settings: () => { menu.classList.remove('show'); settings.classList.toggle('show'); wake(); },
  prev: () => { if (state.prev) goEpisode(state.prev); },
  'next-cancel': () => { state.nextDismissed = true; nextCard.classList.remove('show'); },
  lock: () => {
    const locked = vp.dataset.locked !== '1';
    vp.dataset.locked = locked ? '1' : '0';
    q('[data-act="lock"]')?.setAttribute('aria-pressed', String(locked));
    showHint(locked ? '已锁定，点锁图标解锁' : '已解锁');
  },
  airplay: () => {
    // Mac、iPad 上用 hls.js 播的是网页拼出来的流，AirPlay 投不过去：先把这条线路换成系统播放器播原地址（从当前位置接着），
    // 投屏结束后换回 hls.js。换地址是同步的，设备列表仍然在这次点击里弹出。
    // 只标在这条线路上：没连上就关掉了列表（Safari 不通知这件事），也只是这条线路继续用系统播放器，照样能播、出错照样换线；
    // 换到别的线路就回到 hls.js。
    const option = state.options[state.current];
    if (hls && option) { option.airplay = true; playOption(state.current, { keepTime: true }); }
    v.webkitShowPlaybackTargetPicker?.();
  },
  cast: castPrompt,
  pip: () => {
    if (d.pictureInPictureElement) return d.exitPictureInPicture();
    if (v.requestPictureInPicture) v.requestPictureInPicture().catch(() => {});
    else v.webkitSetPresentationMode?.('picture-in-picture');
  },
  fs: fullscreen,
  theater: () => pl.classList.toggle('is-theater'),
};
vp.addEventListener('click', (ev) => {
  if (ev.target === guide || ev.target === castDialog) {
    const r = ev.target.getBoundingClientRect();
    if (ev.clientX < r.left || ev.clientX > r.right || ev.clientY < r.top || ev.clientY > r.bottom) ev.target.close();
    return;
  }
  const button = ev.target.closest('[data-act]');
  if (button) { ev.stopPropagation(); actions[button.dataset.act]?.(button); wake(); return; }
  const pref = ev.target.closest('[data-pref]');
  if (pref) {
    const value = pref.dataset.value;
    prefs[pref.dataset.pref] = value === 'true' ? true : value === 'false' ? false : Number(value);
    savePrefs();
    applyPrefs();
    return;
  }
  const rate = ev.target.closest('[data-rate]');
  if (rate) {
    prefs.playbackRate = Number(rate.dataset.rate);
    savePrefs();
    applyPlaybackRate();
    applyBufferTarget();
    menu.classList.remove('show');
    showHint(`${rate.dataset.rate}× 倍速`);
  } else if (!ev.target.closest('.vp-menu')) { menu.classList.remove('show'); settings.classList.remove('show'); }
});
d.addEventListener('keydown', (ev) => {
  if (d.querySelector('dialog[open]') || /INPUT|TEXTAREA|SELECT/.test(d.activeElement.tagName) || ev.metaKey || ev.ctrlKey || ev.altKey) return;
  const key = ev.key.toLowerCase();
  const map = {
    ' ': toggle, k: toggle, f: fullscreen, m: actions.mute, n: actions.next, t: actions.theater,
    arrowleft: () => seekBy(-10), arrowright: () => seekBy(10), j: () => seekBy(-10), l: () => seekBy(10),
    d: () => actions.dm(q('[data-act="dm"]')),
    arrowup: () => setVolume((v.muted ? 0 : v.volume) + 0.1),
    arrowdown: () => setVolume((v.muted ? 0 : v.volume) - 0.1),
  };
  if (!map[key]) return;
  if (key === ' ' && d.activeElement.closest('button, a')) return;
  ev.preventDefault();
  map[key]();
  wake();
});

// ---------- 在线播放器（/m3u8） ----------
// 游客也能用。链接放在网址的 # 后面，只在浏览器里用；最近播放和进度只存在本机。

const RECENT_KEY = 'mv:recent-links', RECENT_MAX = 10;
const linkInput = d.getElementById('manual-url'), linkError = d.getElementById('manual-error');

function recentList() {
  try { return JSON.parse(localStorage.getItem(RECENT_KEY) || '[]').filter((item) => item && typeof item.url === 'string'); } catch { return []; }
}
function saveRecent(list) {
  try { localStorage.setItem(RECENT_KEY, JSON.stringify(list.slice(0, RECENT_MAX))); } catch { /* 存不了就算了 */ }
}
/** 记下一个链接（放到最前面），可以顺带更新进度。render 为 false 时只存不重画列表（播放中定时保存用）。 */
function rememberLink(url, patch = {}, render = true) {
  const list = recentList();
  const old = list.find((item) => item.url === url) ?? { url, pos: 0, dur: 0 };
  saveRecent([{ ...old, ...patch, at: Date.now() }, ...list.filter((item) => item.url !== url)]);
  if (render) renderRecent();
}

/** 显示用的短地址：域名 + 文件名。 */
function shortURL(raw) {
  try {
    const url = new URL(raw);
    const name = url.pathname.split('/').filter(Boolean).pop() ?? '';
    return url.hostname + (name ? ' · ' + decodeURIComponent(name) : '');
  } catch { return raw; }
}

function renderRecent() {
  const box = d.getElementById('recent'), section = d.getElementById('recent-sec');
  if (!box) return;
  const list = recentList();
  section.hidden = !list.length;
  box.replaceChildren(...list.map((item) => {
    const progress = item.done ? '看完了' : item.pos > 5 && item.dur ? `看到 ${fmt(item.pos)} / ${fmt(item.dur)}` : item.dur ? `时长 ${fmt(item.dur)}` : '';
    const current = state.manual?.url === item.url;
    return h('li', { class: current ? 'is-current' : '' },
      h('button', { type: 'button', class: 'recent-open', title: item.url, onclick: () => openLink(item.url) },
        h('span', { class: 'recent-url', text: shortURL(item.url) }), progress && h('small', { text: progress })),
      h('button', { type: 'button', class: 'recent-x', 'aria-label': '删除这条记录', onclick: () => { saveRecent(recentList().filter((x) => x.url !== item.url)); renderRecent(); } }, icon('x')));
  }));
}

function linkProblem(checked) {
  if (checked.ok) return '';
  if (checked.reason === 'http') return '这是 HTTP 链接。浏览器不允许在 HTTPS 页面里播放 HTTP 视频，会先换成 HTTPS 试一次。';
  return '链接格式不对：应该是以 https:// 开头的完整地址。';
}

/** 播放一个链接：更新地址栏的 #、输入框、最近播放，然后开始播。 */
function openLink(raw) {
  const checked = checkURL(raw);
  linkError.hidden = true;
  if (!checked.ok && checked.reason !== 'http') {
    linkError.textContent = linkProblem(checked);
    linkError.hidden = false;
    linkInput.focus();
    return;
  }
  if (checked.reason === 'http') { linkError.textContent = linkProblem(checked); linkError.hidden = false; }
  history.replaceState(null, '', '#' + new URLSearchParams({ u: checked.url }));
  linkInput.value = checked.url;
  const saved = recentList().find((item) => item.url === checked.url);
  saveProgress(); // 换链接之前，先把正在播的那个的进度存下来
  Object.assign(state, { manual: { url: checked.url, insecure: !checked.ok }, resume: saved && !saved.done ? saved.pos || 0 : 0,
    started: false, switched: false, autoplay: true, current: -1 });
  state.failed.clear();
  d.getElementById('vp-title').textContent = shortURL(checked.url);
  d.getElementById('manual-share').hidden = false;
  message.hidden = true;
  delete vp.dataset.idle;
  renderRecent(); // 能播起来才记进最近播放（见 loadedmetadata）
  findSources();
  if (!fine) d.getElementById('vp').scrollIntoView({ block: 'start', behavior: 'smooth' });
}

function setupPlayer() {
  state.media = { title: '在线播放', type: 'movie' };
  state.isMovie = true;
  updateEpisodeUI();
  wake();
  renderRecent();
  d.getElementById('manual-form').addEventListener('submit', (ev) => { ev.preventDefault(); openLink(linkInput.value); });
  // 粘贴一个完整的链接就直接开始播，不用再点按钮。
  linkInput.addEventListener('paste', () => setTimeout(() => { if (checkURL(linkInput.value).url) openLink(linkInput.value); }, 0));
  linkInput.addEventListener('input', () => { linkError.hidden = true; });
  d.getElementById('recent-clear').addEventListener('click', () => { saveRecent([]); renderRecent(); });
  d.getElementById('manual-share').addEventListener('click', async () => {
    const link = location.origin + location.pathname + '#' + new URLSearchParams({ u: state.manual?.url ?? '' });
    try { await navigator.clipboard.writeText(link); toast('已复制，对方打开就能播'); } catch { prompt('复制这个链接', link); }
  });
  // 把链接拖到播放器上也能播。
  vp.addEventListener('dragover', (ev) => ev.preventDefault());
  vp.addEventListener('drop', (ev) => {
    const text = ev.dataTransfer?.getData('text/uri-list') || ev.dataTransfer?.getData('text/plain') || '';
    if (text.trim()) { ev.preventDefault(); openLink(text.trim().split(/\s+/)[0]); }
  });
  addEventListener('hashchange', () => { const u = new URLSearchParams(location.hash.slice(1)).get('u'); if (u && u !== state.manual?.url) openLink(u); });
  const fromHash = new URLSearchParams(location.hash.slice(1)).get('u');
  if (fromHash) { openLink(fromHash); return; }
  vp.dataset.idle = '1';
  showMessage(h('p', { text: '粘贴视频链接，开始播放' }),
    h('button', { class: 'btn btn-glass', type: 'button', text: '输入链接', onclick: () => linkInput.focus() }));
}

// ---------- 开始 ----------

(async () => {
  if (!(await setup())) return;
  updateEpisodeUI();
  wake();
  await findSources();
})();
