import test from 'node:test';
import assert from 'node:assert/strict';
import * as idb from '../static/js/core/idb.js';
import { testSource } from '../static/js/core/sources.js';

test('testSource 校验地址、走转发并返回诊断结果且不写健康统计', async (t) => {
  const originalFetch = globalThis.fetch;
  const originalLocation = globalThis.location;
  t.after(() => {
    globalThis.fetch = originalFetch;
    if (originalLocation === undefined) delete globalThis.location;
    else globalThis.location = originalLocation;
  });

  await idb.clearPrefix('u1:');
  globalThis.location = { href: 'https://moovie.test/settings/source-test', origin: 'https://moovie.test' };

  await assert.rejects(() => testSource('not a url', '流浪地球'), /格式不正确/);

  const calls = [];
  globalThis.fetch = async (url) => {
    calls.push(url);
    return new Response(JSON.stringify({
      code: 1,
      list: [{
        vod_id: 99,
        vod_name: '流浪地球',
        vod_year: '2019',
        type_name: '科幻片',
        vod_remarks: 'HD',
        vod_play_from: '主线',
        vod_play_url: '正片$https://cdn.example/earth.m3u8',
      }],
    }), { status: 200 });
  };

  const res = await testSource('https://src.example/api.php/provide/vod/', '流浪地球');
  assert.equal(calls.length, 1);
  assert.match(calls[0], /^\/api\/relay\?url=/);
  assert.equal(res.format, 'json');
  assert.equal(res.rawCount, 1);
  assert.equal(res.items.length, 1);
  assert.equal(res.items[0].name, '流浪地球');
  assert.equal(res.items[0].lines[0].episodes[0].url, 'https://cdn.example/earth.m3u8');
  assert.equal(await idb.get('kv', 'u1:health'), undefined);
});
