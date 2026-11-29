import test from 'node:test';
import assert from 'node:assert/strict';
import { sealForTV, openSealed, tvPayload } from '../static/js/lib/tvseal.js';
import { toBase64 } from '../static/js/lib/vault.js';

const CURVE = { name: 'ECDH', namedCurve: 'P-256' };

async function tvKeys() {
  const pair = await crypto.subtle.generateKey(CURVE, true, ['deriveBits']);
  const spki = toBase64(new Uint8Array(await crypto.subtle.exportKey('spki', pair.publicKey)));
  return { pair, spki };
}

test('电视能解开手机加密的订阅配置', async () => {
  const { pair, spki } = await tvKeys();
  const payload = tvPayload({ url: 'https://example.com/sub.json', sources: [{ key: 'a', name: '源甲', api: 'https://a.example/api.php/provide/vod/', extra: 1 }] });
  assert.deepEqual(payload, { v: 1, subscription: 'https://example.com/sub.json', sources: [{ key: 'a', name: '源甲', api: 'https://a.example/api.php/provide/vod/' }] });
  const sealed = await sealForTV(spki, '012345', payload);
  assert.match(sealed, /^v1\.[A-Za-z0-9+/=]+\.[A-Za-z0-9+/=]+\.[A-Za-z0-9+/=]+$/);
  assert.equal(sealed.includes('example.com'), false);
  assert.deepEqual(await openSealed(pair.privateKey, '012345', sealed), payload);
});

test('配对码不同、密文被改都解不开', async () => {
  const { pair, spki } = await tvKeys();
  const sealed = await sealForTV(spki, '111111', { v: 1, subscription: 'https://example.com/s' });
  await assert.rejects(openSealed(pair.privateKey, '222222', sealed));
  const parts = sealed.split('.');
  const tampered = Uint8Array.from(atob(parts[3]), (c) => c.charCodeAt(0));
  tampered[0] ^= 1;
  parts[3] = toBase64(tampered);
  await assert.rejects(openSealed(pair.privateKey, '111111', parts.join('.')));
  const other = await tvKeys();
  await assert.rejects(openSealed(other.pair.privateKey, '111111', sealed));
});

test('没有订阅时不交配置', () => {
  assert.equal(tvPayload(null), null);
  assert.equal(tvPayload({ sources: [] }), null);
});
