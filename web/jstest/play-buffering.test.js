import test from 'node:test';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import { readFileSync } from 'node:fs';
import { BusyMeter, fasterLine, formatSpeed } from '../static/js/lib/speed.js';

const src = readFileSync(new URL('../static/js/pages/play.js', import.meta.url), 'utf8');
function section(from, to) {
  const start = src.indexOf(from), end = src.indexOf(to, start);
  assert.ok(start >= 0 && end > start);
  return src.slice(start, end);
}

function player() {
  const events = {}, timers = new Map(), classes = new Set();
  let id = 0;
  const adBox = { hidden: true, replaceChildren(...nodes) { this.firstChild = nodes[0]; } };
  const ctx = vm.createContext({
    v: { addEventListener(type, cb) { events[type] = cb; }, readyState: 2, paused: false, seeking: false },
    vp: { dataset: {}, querySelector: () => ({}), classList: {
      add: k => classes.add(k), remove: k => classes.delete(k), contains: k => classes.has(k),
    } },
    state: { started: true, options: [{ url: 'a' }, { url: 'b' }], current: 0, failed: new Set() },
    adBox, ads: {}, dragging: false, lines: { ratioFor: () => 3 }, prefs: { playbackRate: 1 },
    BusyMeter, fasterLine, formatSpeed, skippedAdAt() {}, wake() {}, isDead: () => false,
    h: (_, attrs) => attrs, setTimeout(fn, ms) { timers.set(++id, { fn, ms }); return id; },
    clearTimeout(key) { timers.delete(key); },
  });
  vm.runInContext(section("v.addEventListener('play', () => { vp.dataset", '/** 把正在播的线路实测的速度记下来')
    + section('function showBuffering()', '/** 快看完时') + src.match(/function hideAdBox.*$/m)[0]
    + ';line.meter = { value: 1, isSlow: () => true };', ctx);
  function tick(delay) {
    const matches = [...timers].filter(([, t]) => t.ms === delay);
    assert.equal(matches.length, 1);
    const [[key, timer]] = matches;
    timers.delete(key);
    timer.fn();
  }
  return { events, ctx, tick, timers };
}

test('广告占位后持续缓冲可补提示，重复 waiting 只保留一条轮询', () => {
  const { events, ctx, tick, timers } = player();
  events.playing();
  ctx.checkLineSpeed();
  assert.ok(ctx.adBox.hidden);
  ctx.adBox.hidden = false;
  for (let i = 0; i < 10; i++) events.waiting();
  assert.equal(timers.size, 2); // 一次自动恢复和一次缓冲轮询
  ctx.hideAdBox();
  tick(1000);
  assert.equal(ctx.ads.prompt, 'line');
  tick(15000);
  tick(1000);
  assert.ok(ctx.adBox.hidden);
  events.playing();
  assert.equal(timers.size, 0);
});

test('首次加载、跳转和已恢复的卡顿不补弹，正常卡顿立即提示并保留 15 秒', () => {
  const { events, ctx, tick } = player();
  events.waiting();
  events.playing();
  events.seeking();
  events.waiting();
  tick(1000);
  assert.ok(ctx.adBox.hidden);
  events.playing();
  ctx.adBox.hidden = false;
  events.waiting();
  events.playing();
  ctx.hideAdBox();
  ctx.checkLineSpeed();
  assert.ok(ctx.adBox.hidden);
  events.waiting();
  events.playing();
  assert.equal(ctx.ads.prompt, 'line');
  tick(15000);
  assert.ok(ctx.adBox.hidden);
});
