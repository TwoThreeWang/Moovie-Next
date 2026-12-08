import test from 'node:test';
import assert from 'node:assert/strict';
import { tierOf, compareLines, lineLabel, mergeRecord, mergeStores, mergeChecks, freshRatio, parseMedia, middleSegments, probeRatio, hostOf, RECORD_TTL, MAX_RATIO } from '../static/js/lib/linespeed.js';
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

test('记录：同一种的 3 天内新旧各占一半，过期直接换', () => {
  const now = 1e12;
  assert.deepEqual(mergeRecord(null, 2, now), { r: 2, at: now, k: 'play' });
  assert.deepEqual(mergeRecord({ r: 2, at: now - 1000, k: 'play' }, 4, now), { r: 3, at: now, k: 'play' });
  assert.deepEqual(mergeRecord({ r: 2, at: now - 1000, k: 'probe' }, 4, now, 'probe'), { r: 3, at: now, k: 'probe' });
  assert.deepEqual(mergeRecord({ r: 2, at: now - RECORD_TTL - 1, k: 'play' }, 4, now), { r: 4, at: now, k: 'play' });
  assert.deepEqual(mergeRecord({ r: 2, at: now, k: 'play' }, 0, now), { r: 2, at: now, k: 'play' }, '测不出来的不改记录');
  assert.deepEqual(mergeRecord(null, 1530, now), { r: MAX_RATIO, at: now, k: 'play' }, '记录有上限');
  assert.equal(freshRatio({ r: 2, at: now - 1000 }, now), 2);
  assert.equal(freshRatio({ r: 2, at: now - RECORD_TTL - 1 }, now), 0);
  assert.equal(freshRatio(undefined, now), 0);
});

test('记录：实测比试下可信', () => {
  const now = 1e12;
  const played = { r: 8.8, at: now - 1000, k: 'play' };
  assert.equal(mergeRecord(played, 48, now, 'probe'), played, '有实测时试下不改它');
  assert.deepEqual(mergeRecord({ r: 48, at: now - 1000, k: 'probe' }, 8.8, now), { r: 8.8, at: now, k: 'play' }, '实测直接换掉试下');
  assert.deepEqual(mergeRecord({ r: 48, at: now - 1000 }, 8.8, now), { r: 8.8, at: now, k: 'play' }, '旧版本没写 k 的当作试下');
  assert.deepEqual(mergeRecord({ r: 8.8, at: now - RECORD_TTL - 1, k: 'play' }, 3, now, 'probe'), { r: 3, at: now, k: 'probe' }, '实测过期了，试下可以换上');
});

test('10 倍速以上显示成 10+、排序时当作一样快', () => {
  assert.equal(lineLabel({ ratio: 48 }).text, '10+ 倍速');
  assert.equal(lineLabel({ ratio: 9.96 }).text, '10.0 倍速');
  const sorted = [{ name: 'a', ratio: 12, order: 0 }, { name: 'b', ratio: 48, order: 1 }, { name: 'c', ratio: 9, order: 2 }].sort(compareLines).map((x) => x.name);
  assert.deepEqual(sorted, ['a', 'b', 'c']);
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

test('试下：计时那段的下载速度 ÷ 下完的段算出的码率', () => {
  // 热身段 1 MB / 4 秒 → 码率 250 KB/秒；计时 2 秒下了 3 MB → 1.5 MB/秒 → 6 倍速
  const completed = [{ bytes: 1e6, duration: 4 }];
  assert.equal(probeRatio({ bytes: 3e6, ms: 2000, completed }), 6);
  // 服务器不告诉大小、计时的段也没下完：照样能算（码率来自热身段）
  assert.equal(probeRatio({ bytes: 1e6, ms: 1000, completed }), 4);
  // 下完的段越多，码率越准
  assert.equal(probeRatio({ bytes: 3e6, ms: 2000, completed: [...completed, { bytes: 1.5e6, duration: 4 }] }), 3e6 / 2 / (2.5e6 / 8));
  assert.equal(probeRatio({ bytes: 3e6, ms: 0, completed }), 0);
  assert.equal(probeRatio({ bytes: 3e6, ms: 2000, completed: [] }), 0, '一段都没下完：不知道码率');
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

test('本机记录合并：每台服务器取更新的那条，不整份覆盖', () => {
  const stored = { hosts: { a: { r: 3, at: 200 }, b: { r: 5, at: 100 } }, map: { p: { seg: 'a', at: 50 } }, serial: { a: 1000 }, native: {}, savedAt: 200 };
  const mine = { hosts: { b: { r: 9, at: 300 }, c: { r: 2, at: 10 } }, map: {}, serial: { a: 500, b: 800 }, native: { n: 7 }, savedAt: 150 };
  assert.deepEqual(mergeStores(stored, mine), {
    hosts: { a: { r: 3, at: 200 }, b: { r: 9, at: 300 }, c: { r: 2, at: 10 } },
    map: { p: { seg: 'a', at: 50 } },
    serial: { a: 1000, b: 800 },
    native: { n: 7 },
    savedAt: 200,
  });
  assert.deepEqual(mergeStores(null, mine).hosts, mine.hosts, '没有存过的');
  assert.deepEqual(mergeChecks({ u: { at: 5, status: 'ok' } }, { u: { at: 3, status: 'dead' }, v: { at: 1 } }), { u: { at: 5, status: 'ok' }, v: { at: 1 } });
});
