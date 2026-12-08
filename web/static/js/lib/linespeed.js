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
export const PROBE_BYTES = 1.5e6;               // 试下一条线路最多下载这么多
export const PROBE_SEGMENTS = 3;                // 和播放一样，同时下 3 段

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
 * 3. 按档位：流畅 > 还没测 > 偏慢 > 会卡。同一档里快的在前；还没测的按视频服务器回应快慢（ttfb）；
 * 4. 都一样时保持原来的顺序（order）。
 */
export function compareLines(a, b) {
  const bad = (x) => (x.dead || x.insecure ? 1 : 0);
  const ttfb = (x) => (x.ttfb > 0 ? x.ttfb : 1e9);
  return bad(a) - bad(b)
    || (a.missing ? 1 : 0) - (b.missing ? 1 : 0)
    || TIER_RANK[tierOf(a.ratio)] - TIER_RANK[tierOf(b.ratio)]
    || (b.ratio || 0) - (a.ratio || 0)
    || ttfb(a) - ttfb(b)
    || (a.order ?? 0) - (b.order ?? 0);
}

export const speedText = (ratio) => `${ratio.toFixed(1)} 倍速`;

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

/** 合并一次新的测量：3 天内的旧记录和新值各占一半；过期的直接换成新值。记录：{ r: 倍速, at: 时间 } */
export function mergeRecord(old, ratio, now) {
  if (!(ratio > 0)) return old ?? null;
  ratio = Math.min(ratio, MAX_RATIO);
  const fresh = old && old.r > 0 && now - old.at < RECORD_TTL;
  return { r: fresh ? old.r * 0.5 + ratio * 0.5 : ratio, at: now };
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
 * 同时下几段的结果算倍速。parts：[{ bytes, total, duration, complete }]，ms 是从开始到停下的时间。
 * 没下完的段按下到的比例折算成视频秒数；不知道总大小又没下完的不算。
 */
export function probeRatio(parts, ms) {
  let media = 0;
  for (const part of parts) {
    if (part.complete) media += part.duration;
    else if (part.total > 0) media += part.duration * Math.min(1, part.bytes / part.total);
  }
  return ms > 0 && media > 0 ? media / (ms / 1000) : 0;
}
