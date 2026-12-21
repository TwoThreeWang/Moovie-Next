import test from 'node:test';
import assert from 'node:assert/strict';
import { checkAdScriptState, detectBlocking, isAdProviderStub, recheckBlocking, reminderDue } from '../static/js/core/site-support.js';

const detect = (results, cosmeticHit = false, calls = [], online = true) => detectBlocking({
  cosmetic: async () => cosmeticHit,
  probe: async (ad, attempt) => { calls.push([ad, attempt]); return results[attempt - 1][ad ? 1 : 0]; },
  online: () => online,
  pause: async () => {},
});

test('重复的广告资源拦截和明确的元素隐藏均可识别', async () => {
  assert.equal(await detect([[true, false], [true, false]]), 'blocked');
  assert.equal(await detect([[true, true]], true), 'blocked');
});

test('正常加载、首次偶发错误、HTTP 错误、超时及断网不误报', async () => {
  assert.equal(await detect([[true, true]]), 'clear');
  assert.equal(await detect([[true, false], [true, true]]), 'clear');
  assert.equal(await detect([[true, null]]), 'unknown');
  assert.equal(await detect([[false, false]]), 'unknown');
  assert.equal(await detect([[true, false], [null, false]]), 'unknown');
  assert.equal(await detect([[true, false], [true, false]], true, [], false), 'unknown');
});

test('正常访问无需重复检测资源，第一次失败才重复对照', async () => {
  const normal = [], blocked = [];
  await detect([[true, true]], false, normal);
  await detect([[true, false], [true, false]], false, blocked);
  assert.deepEqual(normal, [[false, 1], [true, 1]]);
  assert.deepEqual(blocked, [[false, 1], [true, 1], [false, 2], [true, 2]]);
});

test('识别 noop.js 空脚本重定向和脚本直接拦截，断网时不误报', async () => {
  const stubArray = [{ serve: {} }];
  const hookedArray = [{ serve: {} }];
  hookedArray.push = () => 1;
  assert.equal(isAdProviderStub(stubArray), true);
  assert.equal(isAdProviderStub(hookedArray), false);
  assert.equal(isAdProviderStub([]), false);

  assert.equal(await checkAdScriptState('stub', { isStub: () => true }), 'blocked');
  assert.equal(await checkAdScriptState('stub', { isStub: () => false }), 'clear');
  assert.equal(await checkAdScriptState('stub', { online: () => false, isStub: () => true }), 'unknown');
  assert.equal(await checkAdScriptState('error', { probe: async () => true }), 'blocked');
  assert.equal(await checkAdScriptState('error', { probe: async () => false }), 'unknown');
  assert.equal(await checkAdScriptState('error', { online: () => false, probe: async () => true }), 'unknown');
});

test('教程页重新检测会合并站内探针和广告脚本接管结果', async () => {
  assert.equal(await recheckBlocking({ local: async () => 'blocked', adScript: async () => 'clear' }), 'blocked');
  assert.equal(await recheckBlocking({ local: async () => 'clear', adScript: async () => 'blocked' }), 'blocked');
  assert.equal(await recheckBlocking({ local: async () => 'clear', adScript: async () => 'clear' }), 'clear');
  assert.equal(await recheckBlocking({ local: async () => 'clear', adScript: async () => 'unknown' }), 'unknown');
  assert.equal(await recheckBlocking({ local: async () => 'unknown', adScript: async () => 'clear' }), 'unknown');
});

test('提醒到期可以再次出现，永久关闭不出现', () => {
  const now = 100000;
  assert.equal(reminderDue(null, now), true);
  assert.equal(reminderDue(String(now + 1), now), false);
  assert.equal(reminderDue(String(now), now), true);
  assert.equal(reminderDue('never', now), false);
});
