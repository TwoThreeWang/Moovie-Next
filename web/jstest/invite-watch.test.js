import test from 'node:test';
import assert from 'node:assert/strict';
import { trackInviteWatch } from '../static/js/core/invite-watch.js';

function player(t, playbackRate, statuses = []) {
  const reports = [];
  let clock = 0;
  t.mock.method(performance, 'now', () => clock);
  t.mock.method(globalThis, 'fetch', async (_, options) => {
    reports.push(JSON.parse(options.body).seconds);
    const status = statuses.shift() ?? (reports.at(-1) > 60 ? 400 : 204);
    return { ok: status === 204, status };
  });
  globalThis.document = { body: { dataset: { user: '8' } }, querySelector: () => null };
  globalThis.window = new EventTarget();
  t.after(() => {
    delete globalThis.document;
    delete globalThis.window;
  });
  const video = Object.assign(new EventTarget(), { currentTime: 0, readyState: 4, playbackRate });
  trackInviteWatch(video);
  function advance(ms, seconds) {
    clock += ms;
    video.currentTime += seconds;
  }
  return { video, advance, reports };
}

test('邀请码只累计网页实际播放时间，跳转和缓冲不计时', t => {
  const { video, advance, reports } = player(t, 2);
  const tick = () => video.dispatchEvent(new Event('timeupdate'));
  tick();
  for (let i = 0; i < 60; i++) {
    advance(1000, 2);
    tick();
  }
  assert.deepEqual(reports, [0, 55]);
  video.dispatchEvent(new Event('seeking'));
  advance(1000, 600);
  tick();
  video.dispatchEvent(new Event('waiting'));
  advance(15000, 0);
  tick();
  advance(4000, 8);
  tick();
  video.dispatchEvent(new Event('pause'));
  assert.deepEqual(reports, [0, 55, 5, 0, 0, 4]);
});

test('播放事件抖动时，20 轮连续上报都在 60 秒内且累计时长完整', t => {
  const { video, advance, reports } = player(t, 1);
  video.dispatchEvent(new Event('timeupdate'));
  for (let i = 0; i < 20; i++) {
    for (const delta of [...Array(10).fill(5000), 4500, 3000, 5000]) {
      advance(delta, delta / 1000);
      video.dispatchEvent(new Event('timeupdate'));
    }
  }
  video.dispatchEvent(new Event('pause'));
  assert.ok(reports.every(seconds => seconds <= 60), JSON.stringify(reports));
  assert.equal(reports.reduce((sum, n) => sum + n, 0), 1250);
});

test('短暂服务错误重试一次，400 明确记录失败且不重复提交', async t => {
  const warnings = [];
  t.mock.method(console, 'warn', message => warnings.push(message));
  const { video, advance, reports } = player(t, 1, [204, 503, 204, 400]);
  video.dispatchEvent(new Event('timeupdate'));
  for (let i = 0; i < 12; i++) {
    advance(5000, 5);
    video.dispatchEvent(new Event('timeupdate'));
  }
  await new Promise(resolve => setImmediate(resolve));
  video.dispatchEvent(new Event('pause'));
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(reports, [0, 55, 55, 5]);
  assert.deepEqual(warnings, ['观看时长上报失败']);
});
