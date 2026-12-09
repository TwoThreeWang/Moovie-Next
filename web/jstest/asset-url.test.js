import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { assetURL, userId } from '../static/js/core/api.js';

test('assetURL 在无 DOM 环境下安全退回原路径', () => {
  assert.equal(userId(), '');
  assert.equal(assetURL('/static/js/focus.js'), '/static/js/focus.js');
  assert.equal(assetURL('/static/js/hls.min.js'), '/static/js/hls.min.js');
});

test('assetURL 读取 body.dataset.v 并正确拼接查询参数', () => {
  const prev = globalThis.document;
  try {
    globalThis.document = { body: { dataset: { v: 'deadbeef12345678', user: '42' } } };
    assert.equal(userId(), '42');
    assert.equal(assetURL('/static/js/focus.js'), '/static/js/focus.js?v=deadbeef12345678');
    assert.equal(assetURL('/static/js/hls.min.js?foo=1'), '/static/js/hls.min.js?foo=1&v=deadbeef12345678');

    globalThis.document = { body: { dataset: {} } };
    assert.equal(assetURL('/static/js/focus.js'), '/static/js/focus.js');
  } finally {
    if (prev === undefined) delete globalThis.document;
    else globalThis.document = prev;
  }
});

test('动态加载的站内脚本通过 assetURL 附带版本参数，第三方库用带库版本号的文件名', () => {
  const appSrc = fs.readFileSync(new URL('../static/js/app.js', import.meta.url), 'utf8');
  const playSrc = fs.readFileSync(new URL('../static/js/pages/play.js', import.meta.url), 'utf8');
  assert.match(appSrc, /assetURL\('\/static\/js\/focus\.js'\)/);
  // hls.js 不跟网站版本走：网站更新后不用重新下载
  assert.match(playSrc, /loadScript\('\/static\/vendor\/hls-\d+\.\d+\.\d+\.min\.js'\)/);
});
