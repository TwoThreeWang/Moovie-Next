import test from 'node:test';
import assert from 'node:assert/strict';
import { tierOf, compareLines, lineLabel, mergeRecord, freshRatio, parseMedia, middleSegments, probeRatio, hostOf, RECORD_TTL, MAX_RATIO } from '../static/js/lib/linespeed.js';
import { BusyMeter } from '../static/js/lib/speed.js';

test('档位：2 倍速以上流畅，1.3 以下会卡，没有速度是 unknown', () => {
  assert.equal(tierOf(2.6), 'fast');
  assert.equal(tierOf(2), 'fast');
  assert.equal(tierOf(1.5), 'ok');
  assert.equal(tierOf(1.29), 'slow');
  assert.equal(tierOf(0), 'unknown');
  assert.equal(tierOf(undefined), 'unknown');
});

test('排序：播不了的最后，没这一集的其次；流畅 > 没测 > 偏慢 > 会卡', () => {
  const lines = [
    { name: 'dead', dead: true, ratio: 5, order: 0 },
    { name: 'slow', ratio: 0.8, order: 1 },
    { name: 'unknown-far', ttfb: 600, order: 2 },
    { name: 'fast', ratio: 2.4, order: 3 },
    { name: 'faster', ratio: 4, order: 4 },
    { name: 'ok', ratio: 1.6, order: 5 },
    { name: 'unknown-near', ttfb: 200, order: 6 },
    { name: 'missing', missing: true, ratio: 9, order: 7 },
    { name: 'http', insecure: true, order: 8 },
    { name: 'unknown-unchecked', order: 9 },
  ];
  const sorted = [...lines].sort(compareLines).map((x) => x.name);
  assert.deepEqual(sorted, ['faster', 'fast', 'unknown-near', 'unknown-far', 'unknown-unchecked', 'ok', 'slow', 'missing', 'dead', 'http']);
});

test('排序：一样的保持原来的顺序', () => {
  const lines = [{ name: 'a', order: 0 }, { name: 'b', order: 1 }, { name: 'c', order: 2 }];
  assert.deepEqual([...lines].reverse().sort(compareLines).map((x) => x.name), ['a', 'b', 'c']);
});

test('标签：按优先级显示', () => {
  assert.equal(lineLabel({ insecure: true, ratio: 3 }).text, 'HTTP');
  assert.equal(lineLabel({ failed: true, ratio: 3 }).text, '播放失败');
  assert.deepEqual(lineLabel({ dead: true, reason: '清单返回 HTTP 404' }), { text: '播不了', tone: 'bad', title: '清单返回 HTTP 404' });
  assert.equal(lineLabel({ missing: true }).text, '没有这一集');
  assert.deepEqual([lineLabel({ ratio: 2.64 }).text, lineLabel({ ratio: 2.64 }).tone], ['2.6 倍速', 'fast']);
  assert.equal(lineLabel({ ratio: 1.5 }).tone, 'ok');
  assert.equal(lineLabel({ ratio: 0.7 }).tone, 'slow');
  assert.equal(lineLabel({ probing: true, ok: true }).text, '测速中…');
  assert.equal(lineLabel({ ok: true }).text, '可以播');
  assert.equal(lineLabel({ checking: true }).text, '检查中…');
  assert.equal(lineLabel({}).text, '');
});

test('记录：3 天内新旧各占一半，过期直接换', () => {
  const now = 1e12;
  assert.deepEqual(mergeRecord(null, 2, now), { r: 2, at: now });
  assert.deepEqual(mergeRecord({ r: 2, at: now - 1000 }, 4, now), { r: 3, at: now });
  assert.deepEqual(mergeRecord({ r: 2, at: now - RECORD_TTL - 1 }, 4, now), { r: 4, at: now });
  assert.deepEqual(mergeRecord({ r: 2, at: now }, 0, now), { r: 2, at: now }, '测不出来的不改记录');
  assert.deepEqual(mergeRecord(null, 1530, now), { r: MAX_RATIO, at: now }, '记录有上限');
  assert.equal(freshRatio({ r: 2, at: now - 1000 }, now), 2);
  assert.equal(freshRatio({ r: 2, at: now - RECORD_TTL - 1 }, now), 0);
  assert.equal(freshRatio(undefined, now), 0);
});

test('媒体清单：分片地址按清单地址补全，起点累加；BYTERANGE 清单不处理', () => {
  const text = '#EXTM3U\n#EXTINF:4,\na.ts\n#EXTINF:6.5,\nhttps://cdn.example.com/b.ts\n#EXT-X-ENDLIST\n';
  assert.deepEqual(parseMedia(text, 'https://play.example.com/v/index.m3u8'), [
    { url: 'https://play.example.com/v/a.ts', duration: 4, start: 0 },
    { url: 'https://cdn.example.com/b.ts', duration: 6.5, start: 4 },
  ]);
  assert.deepEqual(parseMedia('#EXTM3U\n#EXTINF:4,\n#EXT-X-BYTERANGE:100@0\nall.ts\n', 'https://x.test/a.m3u8'), []);
  assert.equal(hostOf('https://c.example.com:18443/a.ts'), 'c.example.com:18443');
  assert.equal(hostOf('not a url'), '');
});

test('挑中间的分片，避开广告', () => {
  const segments = Array.from({ length: 10 }, (_, i) => ({ url: `s${i}`, duration: 10, start: i * 10 }));
  assert.deepEqual(middleSegments(segments, 3).map((s) => s.url), ['s3', 's4', 's5']);
  assert.deepEqual(middleSegments(segments, 1).map((s) => s.url), ['s4']);
  // 中间 30～60 秒是广告：往后挪到第一段不碰广告的地方
  assert.deepEqual(middleSegments(segments, 3, [{ start: 30, end: 60 }]).map((s) => s.url), ['s6', 's7', 's8']);
  assert.deepEqual(middleSegments(segments.slice(0, 2), 3).map((s) => s.url), ['s0', 's1'], '分片不够时全拿');
  assert.deepEqual(middleSegments([], 3), []);
});

test('试下：没下完的按比例折算，不知道总大小又没下完的不算', () => {
  const parts = [
    { bytes: 1e6, total: 1e6, duration: 6, complete: true },
    { bytes: 5e5, total: 1e6, duration: 6, complete: false },
    { bytes: 3e5, total: 0, duration: 6, complete: false },
  ];
  assert.equal(probeRatio(parts, 3000), 3); // (6 + 3) 秒视频 / 3 秒
  assert.equal(probeRatio(parts, 0), 0);
  assert.equal(probeRatio([], 1000), 0);
});

test('同时下几段：等待重叠的时间只算一次，空档不算', () => {
  const meter = new BusyMeter();
  // 三段同时下：0～2 秒、0.5～2.5 秒、1～3 秒，每段 6 秒视频
  meter.add(0, 2000, 1e6, 6);
  meter.add(500, 2500, 1e6, 6);
  meter.add(1000, 3000, 1e6, 6);
  assert.equal(meter.busyMs, 3000);
  assert.equal(meter.value, 6); // 18 秒视频 / 3 秒
  assert.equal(meter.known, true);
  // 缓冲攒满后停了 30 秒再下：空档不算
  meter.add(33000, 34000, 1e6, 6);
  assert.equal(meter.busyMs, 4000);
  assert.equal(meter.value, 6);
  assert.equal(meter.bytesPerSecond, 1e6);
  assert.equal(meter.isSlow(), false);
  assert.equal(meter.isSlow(5), true);
});

test('同时下几段：只看最近几段', () => {
  const meter = new BusyMeter(2);
  meter.add(0, 10000, 1e6, 1); // 很慢的一段，会被挤出去
  meter.add(20000, 21000, 1e6, 6);
  meter.add(22000, 23000, 1e6, 6);
  assert.equal(meter.value, 6);
  assert.equal(meter.known, false, '样本不到 3 个不下结论');
  meter.add(0, 0, 1e6, 6);
  assert.equal(meter.samples.length, 2, '无效的样本不收');
  meter.add(30000, 30005, 1e6, 6);
  assert.equal(meter.samples.length, 2, '5 毫秒下完的是浏览器缓存，不算');
});
