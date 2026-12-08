import test from 'node:test';
import assert from 'node:assert/strict';
import { episodeRanges, episodesToAdd, sourceStatus, visibleIndexes } from '../static/js/core/episodes.js';

const sorted = (set) => [...set].sort((a, b) => a - b);

test('折叠选集：保留开头两集、结尾两集和当前集前后两集', () => {
  assert.deepEqual(sorted(visibleIndexes(100, 50)), [0, 1, 48, 49, 50, 51, 52, 98, 99]);
});

test('折叠选集：没有当前集时只保留首尾', () => {
  assert.deepEqual(sorted(visibleIndexes(100, -1)), [0, 1, 98, 99]);
});

test('折叠选集：当前集靠近开头时不越界、不重复', () => {
  assert.deepEqual(sorted(visibleIndexes(40, 1)), [0, 1, 2, 3, 38, 39]);
  assert.deepEqual(sorted(visibleIndexes(40, 39)), [0, 1, 37, 38, 39]);
});

test('选集以源里为准：资料 61 集、源里 1180 集时补上 62–1180', () => {
  const metadata = Array.from({ length: 61 }, (_, i) => i + 1);
  const found = Array.from({ length: 1180 }, (_, i) => i + 1);
  const add = episodesToAdd(metadata, found);
  assert.equal(add.length, 1119);
  assert.equal(add[0], 62);
  assert.equal(add.at(-1), 1180);
});

test('选集以源里为准：资料没有集数时全用源里的，去重、排序、丢掉不像集号的', () => {
  assert.deepEqual(episodesToAdd([], [3, 1, 2, 2, null, 0, 1.5]), [1, 2, 3]);
});

test('选集以源里为准：资料比源里多（还没播出的集）时什么都不补', () => {
  assert.deepEqual(episodesToAdd([1, 2, 3, 4, 5], [1, 2, 3]), []);
});

test('上千集展开后每 100 集一段', () => {
  const ranges = episodeRanges(1180);
  assert.equal(ranges.length, 12);
  assert.deepEqual(ranges[0], [0, 100]);
  assert.deepEqual(ranges.at(-1), [1100, 1180]);
  assert.deepEqual(episodeRanges(100), [[0, 100]]);
});

test('源里比资料新时状态改成"更新至"，不比资料新时不动', () => {
  assert.equal(sourceStatus('全 61 集', 1180), '更新至第 1180 集');
  assert.equal(sourceStatus('', 24), '更新至第 24 集');
  assert.equal(sourceStatus('全 24 集', 24), '全 24 集');
  assert.equal(sourceStatus('更新至第 8 集', 6), '更新至第 8 集');
  assert.equal(sourceStatus('第 2 季 · 全 12 集', 10), '第 2 季 · 全 12 集', '前面的季数不当成集数');
  assert.equal(sourceStatus('24 分钟', 3), '更新至第 3 集', '没有集数的状态');
});
