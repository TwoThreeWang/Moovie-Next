// 线路测速的规则：分档、排序、显示的文字、挑哪几段来测。只做计算，不发请求（请求在 core/linecheck.js）。
// 详情页和播放页共用；TV 端（tv/…/data/LineSpeed.kt）用同样的数值，改的时候两边一起改。
//
// "倍速"是每秒能下载几秒视频，按播放时的下法（同时下 3 段）量。2 倍速 = 下载比播放快一倍，基本不卡；不到 1 倍一定会卡。
import { parseSegments } from './m3u8.js';

export const FAST = 2;          // 2 倍速以上：流畅
export const SLOW = 1.3;        // 1.3 倍速以下：会卡
export const SWITCH = 1.5;      // 快 1.5 倍以上才值得提示换线路；差得更少的当作一样快
export const RECORD_TTL = 3 * 24 * 3600 * 1000; // 实测记录 3 天内有效
export const CHECK_TTL = 10 * 60 * 1000;        // 检查结果 10 分钟内直接用（详情页查过，进播放页不再查）
export const PROBE_BYTES = 3.5e6;               // 试下计时的那部分最多下载这么多（另有一段热身，整条线路一般 2～5 MB）
export const PROBE_SEGMENTS = 3;                // 和播放一样，同时下 3 段
export const SHOW_MAX = 10;                     // 10 倍速以上显示成"10+ 倍速"、排序时当作一样快：再快对看片没有区别，测量误差也大

/** 档位：fast 流畅、ok 偶尔卡、slow 会卡、unknown 还没有速度。 */
export function tierOf(ratio) {
  if (!(ratio > 0)) return 'unknown';
  return ratio >= FAST ? 'fast' : ratio >= SLOW ? 'ok' : 'slow';
}

// 没测过的排在已知偏慢的前面：没测过的可能很快，已知慢的就是慢
const TIER_RANK = { fast: 0, unknown: 1, ok: 2, slow: 3 };

/**
 * 线路排序。每一项：{ dead, insecure, missing, ratio, ttfb, order }
 * 1. 播不了的（dead、HTTP 地址）放最后；
 * 2. 剧集没有要看的那一集的（missing）放在能播的后面；
 * 3. 按档位：流畅 > 还没测 > 偏慢 > 会卡。同一档里快的在前（10 倍速以上算一样快）；还没测的按视频服务器回应快慢（ttfb）；
 * 4. 都一样时保持原来的顺序（order）。
 */
export function compareLines(a, b) {
  const bad = (x) => (x.dead || x.insecure ? 1 : 0);
  const ttfb = (x) => (x.ttfb > 0 ? x.ttfb : 1e9);
  return bad(a) - bad(b)
    || (a.missing ? 1 : 0) - (b.missing ? 1 : 0)
    || TIER_RANK[tierOf(a.ratio)] - TIER_RANK[tierOf(b.ratio)]
    || Math.min(b.ratio || 0, SHOW_MAX) - Math.min(a.ratio || 0, SHOW_MAX)
    || ttfb(a) - ttfb(b)
    || (a.order ?? 0) - (b.order ?? 0);
}

export const speedText = (ratio) => (ratio >= SHOW_MAX ? `${SHOW_MAX}+ 倍速` : `${ratio.toFixed(1)} 倍速`);

/**
 * 线路右边显示什么：{ text, tone, title }。tone 取 fast / ok / slow（按档位上色）、muted、bad。
 * 输入：{ insecure, failed, dead, reason, missing, ratio, probing, ok, checking }
 */
export function lineLabel(x) {
  if (x.insecure) return { text: 'HTTP', tone: 'bad', title: '浏览器不允许在 HTTPS 页面里播放 HTTP 地址' };
  if (x.failed) return { text: '播放失败', tone: 'bad', title: '' };
  if (x.dead) return { text: '播不了', tone: 'bad', title: x.reason || '' };
  if (x.missing) return { text: '没有这一集', tone: 'muted', title: '' };
  if (x.ratio > 0) return { text: speedText(x.ratio), tone: tierOf(x.ratio), title: '每秒能下载几秒视频。2 倍速以上基本不卡，不到 1.3 倍速容易卡' };
  if (x.probing) return { text: '测速中…', tone: 'muted', title: '' };
  if (x.ok) return { text: '可以播', tone: 'muted', title: '能打开，还没有测过速度' };
  if (x.checking) return { text: '检查中…', tone: 'muted', title: '' };
  return { text: '', tone: 'muted', title: '' };
}

export const MAX_RATIO = 50; // 记录的上限：再快也没有区别，免得个别异常值（比如命中缓存）把记录拉得离谱

/**
 * 合并一次新的测量。记录：{ r: 倍速, at: 时间, k: 'play' 实测（播放时边播边量）| 'probe' 试下 }
 * - 实测比试下可信：3 天内有实测记录时，试下的结果不改它；有了实测，直接换掉只有试下的记录；
 * - 同一种的，3 天内的旧记录和新值各占一半；过期的直接换成新值。
 * 旧版本存的记录没有 k，当作试下（那时实测和试下混在一起，不如新的实测可信）。
 */
export function mergeRecord(old, ratio, now, kind = 'play') {
  if (!(ratio > 0)) return old ?? null;
  const value = Math.min(ratio, MAX_RATIO);
  const fresh = old && old.r > 0 && now - old.at < RECORD_TTL;
  const oldKind = old?.k ?? 'probe';
  if (fresh && oldKind === 'play' && kind === 'probe') return old;
  if (!fresh || oldKind !== kind) return { r: value, at: now, k: kind };
  return { r: old.r * 0.5 + value * 0.5, at: now, k: kind };
}

/**
 * 两份本机速度记录合并：每台服务器取更新（at 更大）的那条，"不让同时下"等到期时间取更晚的。
 * 别的标签页也在写、上次离开时还有没写进去的：整份替换会让旧页面把别的页面刚写的速度盖掉。
 * 记录的样子见 core/linecheck.js：{ hosts, map, serial, native, savedAt }
 */
export function mergeStores(a, b) {
  const out = { hosts: {}, map: {}, serial: {}, native: {}, savedAt: Math.max(a?.savedAt || 0, b?.savedAt || 0) };
  for (const name of ['hosts', 'map']) {
    for (const source of [a?.[name], b?.[name]]) {
      for (const [key, value] of Object.entries(source || {})) if (!out[name][key] || value.at > out[name][key].at) out[name][key] = value;
    }
  }
  for (const name of ['serial', 'native']) {
    for (const source of [a?.[name], b?.[name]]) {
      for (const [key, until] of Object.entries(source || {})) out[name][key] = Math.max(out[name][key] || 0, until);
    }
  }
  return out;
}

/** 两份检查结果合并：每个地址取更新的那份。 */
export function mergeChecks(a, b) {
  const out = { ...(a || {}) };
  for (const [url, item] of Object.entries(b || {})) if (!out[url] || item.at > out[url].at) out[url] = item;
  return out;
}

/** 记录还有效就返回倍速，否则 0。 */
export const freshRatio = (record, now) => (record && record.r > 0 && now - record.at < RECORD_TTL ? record.r : 0);

export function hostOf(url) {
  try { return new URL(url).host; } catch { return ''; }
}

/**
 * 媒体播放清单里的分片：[{ url, duration, start }]。start 是这一段在视频里的起点（秒）。
 * 用 BYTERANGE 的清单（一个文件分段取）返回空数组：这种清单不测，也不提前下。
 */
export function parseMedia(text, baseURL) {
  const out = [];
  let start = 0;
  for (const segment of parseSegments(text, baseURL)) {
    if (segment.br) return [];
    let url;
    try { url = new URL(segment.uri, baseURL).href; } catch { continue; }
    out.push({ url, duration: segment.dur, start });
    start += segment.dur;
  }
  return out;
}

/**
 * 挑中间的几段连续分片来测：片头常是广告（可能放在别的服务器上），也最容易被 CDN 缓存住，测出来偏快。
 * ads 是疑似广告的时间段 [{ start, end }]，挑的时候避开。
 */
export function middleSegments(segments, count, ads = []) {
  if (!segments.length) return [];
  const want = Math.min(count, segments.length);
  const inAd = (s) => ads.some((a) => s.start < a.end && s.start + s.duration > a.start);
  const mid = Math.floor((segments.length - want) / 2);
  for (let offset = 0; offset <= segments.length; offset++) {
    for (const at of offset ? [mid + offset, mid - offset] : [mid]) {
      if (at < 0 || at + want > segments.length) continue;
      const pick = segments.slice(at, at + want);
      if (!pick.some(inAd)) return pick;
    }
  }
  return segments.slice(mid, mid + want);
}

/**
 * 试下的倍速 = 计时那段时间的下载速度 ÷ 这条线路的码率。
 * bytes、ms：计时那段时间一共下了多少、用了多久；completed：下完的段 [{ bytes, duration }]，用来算码率（字节 ÷ 秒）。
 * 码率只用下完的段算：很多服务器不告诉文件大小，没下完的段折算不了视频时长。
 */
export function probeRatio({ bytes, ms, completed }) {
  const size = completed.reduce((sum, c) => sum + c.bytes, 0);
  const seconds = completed.reduce((sum, c) => sum + c.duration, 0);
  if (!(bytes > 0) || !(ms > 0) || !(size > 0) || !(seconds > 0)) return 0;
  return bytes / (ms / 1000) / (size / seconds);
}
