// 同时下 3 段：hls.js 要第 k 段时，顺手把第 k+1、k+2 段也开始下，等它要的时候已经下好了。
//
// 资源站的视频服务器每次请求都要等一会儿才开始传（实测 0.25～0.65 秒），分片又小，
// 一段一段下时大部分时间花在等上。几段同时下，等待就重叠了。规矩：
// 1. 眼前的优先：缓冲快没了（刚开播、拖动、卡住）时，等 hls.js 要的那一段开始传数据了，后面的再跟上；
// 2. 攒够就停：只提前下缓冲目标以内的段，最多比 hls.js 多下 2 段；
// 3. 跳走就作废：hls.js 要的不是预料中的那一段（拖动、换清晰度）时，提前下的作废并停止下载；
// 4. 不行就退回：提前下的被拒（403 / 429 / 503）或出错，这条线路马上退回一段一段下，被拒的服务器记一周；
//    提前下的没用上，hls.js 照常自己下，所以不会比原来差。
// 直播、用 BYTERANGE 的清单、音轨和字幕不提前下。
import { hostOf } from '../lib/linespeed.js';

const WINDOW = 2;              // 除了 hls.js 要的那一段，最多再提前下几段
const STARVING = 8;            // 缓冲不到 8 秒算"快没了"
const TIMEOUT = 40000;         // 和 hls.js 的分片超时一样
const STALL = 8000;            // hls.js 在等的那一段 8 秒没有新数据：放弃，让 hls.js 自己下
const MAX_HELD = 40e6;         // 提前下好、还没交出去的最多这么多字节

/**
 * 每次 new Hls 时建一个。
 * - video：用来看缓冲还剩多少；
 * - onNetwork(start, end, bytes, mediaSeconds, url)：每下完一段（不管是 hls.js 自己下的还是提前下的）报一次，用来量速度；
 * - allowed(host)：这台服务器能不能同时下；
 * - onRefused(host, persistent)：提前下的被拒或出错。persistent 为 true 时是对方明确拒绝，值得记住。
 */
export function createPrefetcher({ video, onNetwork, allowed, onRefused }) {
  const entries = new Map(); // 分片地址 → 提前下的那一段
  let hls = null, disabled = false;

  const bufferAhead = () => {
    const t = video.currentTime;
    for (let i = 0; i < video.buffered.length; i++) {
      if (video.buffered.start(i) <= t + 0.5 && video.buffered.end(i) > t) return video.buffered.end(i) - t;
    }
    return 0;
  };
  const held = () => [...entries.values()].reduce((sum, e) => sum + (e.data ? e.bytes : 0), 0);
  // 按"第几段 + 地址"记：有的清单里同一个地址出现好几次（比如重复的广告占位段），只按地址会串到别的位置
  const keyOf = (sn, url) => sn + '|' + url;

  function drop(entry) { entry.controller.abort(); entries.delete(entry.key); }

  function refuse(status, url) {
    if (disabled) return;
    const persistent = status === 403 || status === 429 || status === 503;
    pf.disable();
    onRefused?.(hostOf(url), persistent);
  }

  function start(frag) {
    if (held() > MAX_HELD) return;
    const controller = new AbortController();
    const entry = { key: keyOf(frag.sn, frag.url), url: frag.url, sn: frag.sn, level: frag.level, duration: frag.duration, controller, start: performance.now(), first: 0, end: 0, bytes: 0, data: null, lastProgress: Date.now(), done: false };
    entry.promise = (async () => {
      const timer = setTimeout(() => controller.abort(), TIMEOUT);
      try {
        // 和 hls.js 自己下载时的请求一样：跨域、不带 Cookie
        const response = await fetch(frag.url, { credentials: 'same-origin', mode: 'cors', signal: controller.signal });
        entry.first = performance.now();
        if (!response.ok) { response.body?.cancel().catch(() => {}); refuse(response.status, frag.url); return false; }
        const reader = response.body.getReader();
        const chunks = [];
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          chunks.push(value);
          entry.bytes += value.length;
          entry.lastProgress = Date.now();
        }
        entry.end = performance.now();
        const data = new Uint8Array(entry.bytes);
        let offset = 0;
        for (const chunk of chunks) { data.set(chunk, offset); offset += chunk.length; }
        entry.data = data.buffer;
        if (!disabled) onNetwork?.(entry.start, entry.end, entry.bytes, entry.duration, frag.url);
        return true;
      } catch {
        if (!controller.signal.aborted) refuse(0, frag.url); // 网络错误：可能是对方不让同时连
        return false;
      } finally {
        clearTimeout(timer);
        entry.done = true;
      }
    })();
    entries.set(entry.key, entry);
  }

  /** hls.js 开始要 frag 这一段了：把后面的几段也开始下。ready() 为真表示 frag 已经开始传数据。 */
  function ahead(frag, ready) {
    if (disabled || !hls) return;
    const details = hls.levels?.[frag.level]?.details;
    if (!details || details.live || !allowed(hostOf(frag.url))) return;
    const go = () => {
      if (disabled) return;
      const base = frag.sn - details.startSN;
      const limit = video.currentTime + (hls.config.maxBufferLength || 60);
      for (let i = 1; i <= WINDOW; i++) {
        const next = details.fragments[base + i];
        if (!next || next.byteRange?.length || next.start > limit) break;
        if (!entries.has(keyOf(next.sn, next.url))) start(next);
      }
    };
    if (bufferAhead() >= STARVING || ready()) { go(); return; }
    const since = Date.now();
    const wait = () => {
      if (disabled) return; // 等的时候已经换了线路或停用：不再开始
      if (ready() || Date.now() - since > 3000) go(); else setTimeout(wait, 50);
    };
    setTimeout(wait, 50);
  }

  /** hls.js 要 frag 了：有提前下的就拿出来；预料之外的（拖动、换清晰度）全部作废。 */
  function take(url, frag) {
    let found = null;
    const key = keyOf(frag.sn, url);
    for (const entry of [...entries.values()]) {
      if (entry.key === key && entry.level === frag.level) { found = entry; entries.delete(key); continue; }
      if (entry.level !== frag.level || entry.sn <= frag.sn || entry.sn > frag.sn + WINDOW) drop(entry);
    }
    return found;
  }

  const pf = {
    attach(instance) { hls = instance; },
    /**
     * 停用：作废所有提前下的、停掉还在等着开始的（换线路、销毁播放器、被拒或出错时）。
     * 停用后不再报下载速度，迟到的结果不会混进下一条线路。
     */
    disable() {
      disabled = true;
      for (const entry of [...entries.values()]) drop(entry);
    },
    get disabled() { return disabled; },
    /** 给 hls.js 的 fLoader：在它默认的下载器上加"拿提前下好的"和"顺手提前下"。 */
    loader(Base) {
      return class PrefetchLoader extends Base {
        load(context, config, callbacks) {
          const frag = context.frag;
          const plain = !frag || frag.type !== 'main' || typeof frag.sn !== 'number' || context.rangeEnd;
          if (plain) return super.load(context, config, callbacks);
          const entry = disabled ? null : take(context.url, frag);
          if (entry) return this.fromPrefetch(entry, context, config, callbacks);
          // hls.js 自己下的也报速度：停用同时下以后（比如对方不让），一段一段下的速度照样量
          super.load(context, config, {
            ...callbacks,
            onSuccess: (response, stats, ctx, details) => {
              onNetwork?.(stats.loading.start, stats.loading.end, stats.loaded, frag.duration, ctx.url);
              callbacks.onSuccess(response, stats, ctx, details);
            },
          });
          if (!disabled) ahead(frag, () => this.stats?.loading.first > 0);
        }

        fromPrefetch(entry, context, config, callbacks) {
          const stats = this.stats;
          stats.loading.start = performance.now(); // 标记这个下载器已经用过
          Object.assign(this, { context, config, callbacks, waiting: entry });
          const watch = setInterval(() => { if (!entry.done && Date.now() - entry.lastProgress > STALL) entry.controller.abort(); }, 1000);
          entry.promise.then((ok) => {
            clearInterval(watch);
            if (this.waiting !== entry) return; // 等的时候被取消了
            this.waiting = null;
            if (!ok || !entry.data) {
              // 提前下的没成：照常自己下
              stats.loading.start = 0;
              stats.loading.first = 0;
              return super.load(context, config, callbacks);
            }
            stats.loading.start = entry.start;
            stats.loading.first = entry.first;
            stats.loading.end = entry.end;
            stats.loaded = stats.total = entry.bytes;
            const data = entry.data;
            entry.data = null;
            callbacks.onSuccess({ url: entry.url, data, code: 200 }, stats, context, null);
          });
          ahead(context.frag, () => true);
        }

        abort() {
          if (this.waiting) {
            this.waiting.controller.abort(); // hls.js 不要这一段了（拖动、换线路），提前下的也停掉
            this.waiting = null;
            this.stats.aborted = true;
            this.callbacks?.onAbort?.(this.stats, this.context, null);
            return;
          }
          super.abort();
        }

        destroy() {
          this.waiting = null;
          super.destroy();
        }
      };
    },
  };
  return pf;
}
