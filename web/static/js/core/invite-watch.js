// 只报实际播放秒数，不上传影片、播放源或进度。服务器按账号合并设备的重叠时间。
import { api, userId } from './api.js';

export function trackInviteWatch(video) {
  if (!userId()) return;
  let previous = null;
  let elapsed = 0;
  let started = false;

  async function send(seconds) {
    // 短暂故障只重试一次，服务端按实际间隔封顶，避免重复计时。
    for (let attempt = 0; attempt < 2; attempt++) {
      const response = await api('/api/invitations/watch', {
        method: 'POST', json: { seconds }, keepalive: true,
      }).catch(() => null);
      if (response?.ok) return;
      if (response && response.status < 500) break;
    }
    console.warn('观看时长上报失败');
  }

  function flush() {
    const seconds = Math.floor(elapsed);
    if (seconds > 0) send(seconds);
    elapsed -= seconds;
  }

  function stop() {
    previous = null;
    flush();
    started = false;
  }

  for (const event of ['pause', 'waiting', 'seeking', 'ended', 'emptied', 'ratechange']) {
    video.addEventListener(event, stop);
  }
  window.addEventListener('pagehide', stop);
  video.addEventListener('timeupdate', () => {
    if (video.paused || video.seeking || video.readyState < 3 || video.ended) return;
    const now = performance.now();
    const position = video.currentTime;
    const last = previous;
    previous = { now, position };
    if (!started) {
      send(0);
      started = true;
    }
    if (!last) return;
    const seconds = (now - last.now) / 1000;
    const progress = position - last.position;
    if (seconds <= 0 || seconds > 5 || progress <= 0 || progress > seconds * video.playbackRate + 0.5) return;
    elapsed += Math.min(seconds, progress / video.playbackRate);
    // 为单次最多 5 秒的播放增量预留空间。
    if (elapsed >= 55) flush();
  });
}
