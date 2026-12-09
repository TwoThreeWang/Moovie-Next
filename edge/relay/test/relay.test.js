import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash, createHmac } from 'node:crypto';
import { checkTarget, handle, readCookie, verifyToken } from '../src/relay.js';

const SECRET = 'test-secret';
const SESSION = 'test-session';
// 和 internal/relay/token_test.go 里的是同一个例子（登录凭证 test-session）：两边的格式必须一致。
const VECTOR = '42.1800000000.SUPkO8A0yL-Q4cKJ.CREzMA8hVU0W83g6s0fsSjkhW-xzHM_J2N7QLovWAB8';

function sign(userId, expiresAt, { secret = SECRET, session = SESSION } = {}) {
  const tag = createHash('sha256').update(session).digest().subarray(0, 12).toString('base64url');
  const payload = `${userId}.${Math.floor(expiresAt / 1000)}.${tag}`;
  const mac = createHmac('sha256', secret).update('moovie-relay-v2\n' + payload).digest('base64url');
  return `${payload}.${mac}`;
}

const SITE = 'https://mooviebox.example';
const env = { RELAY_SECRET: SECRET };

function relayRequest(target, { token = sign(42, Date.now() + 6 * 3600e3), session = SESSION, method = 'GET', path = '/api/relay' } = {}) {
  const headers = new Headers();
  const cookies = ['mv_csrf=abc', session && `mv_session=${session}`, token && `mv_relay=${token}`, 'other=1'].filter(Boolean);
  headers.set('Cookie', cookies.join('; '));
  return new Request(`${SITE}${path}?url=${encodeURIComponent(target)}`, { method, headers });
}

// 假的 fetch：交给源站时收到的是原请求（Request 对象），去资源站时收到的是地址字符串。
function fakeFetch(routes) {
  const calls = [];
  const impl = async (input, init) => {
    if (input instanceof Request) {
      calls.push({ origin: true });
      return new Response('from origin', { headers: { 'X-Relay': 'origin' } });
    }
    calls.push({ url: input, init });
    const route = routes[input];
    if (!route) throw new TypeError('fetch failed');
    return typeof route === 'function' ? route(init) : route.clone();
  };
  return { impl, calls, toOrigin: () => calls.some((call) => call.origin) };
}

const SOURCE = 'https://api.source.example/api.php/provide/vod/?ac=detail&wd=x';
const json = (body, headers = {}) => new Response(body, { headers: { 'Content-Type': 'text/html; charset=utf-8', ...headers } });

test('通行证：和源站的格式一致，过期、快过期、改过的、和登录凭证对不上的都不认', async () => {
  const before = 1800000000 * 1000 - 3600e3;
  assert.equal(await verifyToken(SECRET, VECTOR, SESSION, before), '42');
  assert.equal(await verifyToken('other', VECTOR, SESSION, before), null);
  assert.equal(await verifyToken(SECRET, VECTOR, 'other-session', before), null, '换了账号或重新登录');
  assert.equal(await verifyToken(SECRET, VECTOR, '', before), null, '退出登录后没有登录凭证');
  assert.equal(await verifyToken(SECRET, VECTOR, SESSION, 1800000000 * 1000 - 60e3), null, '剩下不到 5 分钟交回源站续发');
  assert.equal(await verifyToken(SECRET, VECTOR.replace('42.', '43.'), SESSION, before), null);
  for (const bad of ['', '42.1800000000', VECTOR + '.x', 'a.b.c.d', undefined]) assert.equal(await verifyToken(SECRET, bad, SESSION, before), null, String(bad));
  assert.equal(await verifyToken('', VECTOR, SESSION, before), null, '没配密钥时一律不认');
  assert.equal(readCookie('a=1; mv_relay=x.y.z; b=2', 'mv_relay'), 'x.y.z');
  assert.equal(readCookie('mv_relayx=1', 'mv_relay'), '');
});

test('地址检查：IP、非标准端口、本站交回源站，格式不对的直接拒绝', () => {
  assert.ok(checkTarget(SOURCE, 'mooviebox.example').url);
  for (const raw of ['http://1.2.3.4/api', 'http://[::1]/api', 'https://a.example:8443/api', 'https://mooviebox.example/x',
    'http://localhost/api', 'http://danmu-api/', 'http://a.local/', 'http://db.internal/x', 'http://router.lan/']) {
    assert.deepEqual(checkTarget(raw, 'mooviebox.example'), { origin: true }, raw);
  }
  for (const raw of ['', 'ftp://a.example/', 'https://user:pass@a.example/', 'not a url']) {
    assert.equal(checkTarget(raw, 'mooviebox.example').status, 400, raw);
  }
});

test('有通行证时在边缘取：纯文本交回、带上来源标记和对方的字符集', async () => {
  const fake = fakeFetch({ [SOURCE]: json('{"list":[{"vod_name":"雾港"}]}', { 'Content-Type': 'text/html; charset=GBK' }) });
  const response = await handle(relayRequest(SOURCE), env, fake.impl);
  assert.equal(response.status, 200);
  assert.equal(await response.text(), '{"list":[{"vod_name":"雾港"}]}');
  assert.equal(response.headers.get('Content-Type'), 'text/plain; charset=GBK');
  assert.equal(response.headers.get('X-Relay'), 'edge');
  assert.equal(response.headers.get('Cache-Control'), 'no-store');
  assert.match(response.headers.get('Content-Security-Policy'), /sandbox/);
  assert.equal(fake.toOrigin(), false);
  assert.equal(fake.calls[0].init.redirect, 'manual');
});

test('没有通行证、通行证不对、退出登录、换了账号、没配密钥、别的路径和方法：原样交回源站', async () => {
  const cases = [
    [relayRequest(SOURCE, { token: '' }), env],
    [relayRequest(SOURCE, { token: sign(42, Date.now() + 3600e3, { secret: 'wrong' }) }), env],
    [relayRequest(SOURCE, { session: '' }), env],
    [relayRequest(SOURCE, { session: 'another-login' }), env],
    [relayRequest(SOURCE), {}],
    [relayRequest(SOURCE, { method: 'POST' }), env],
    [relayRequest(SOURCE, { path: '/api/relayx' }), env],
    [relayRequest('https://a.example:8443/api'), env],
  ];
  for (const [request, environment] of cases) {
    const fake = fakeFetch({});
    const response = await handle(request, environment, fake.impl);
    assert.equal(await response.text(), 'from origin');
    assert.equal(fake.calls.length, 1);
  }
});

test('跟随跳转最多 3 次，跳到 IP 地址时交回源站，跳去别的协议拒绝', async () => {
  const hop = (to) => new Response(null, { status: 302, headers: { Location: to } });
  const ok = fakeFetch({ [SOURCE]: hop('/final'), 'https://api.source.example/final': json('ok') });
  assert.equal(await (await handle(relayRequest(SOURCE), env, ok.impl)).text(), 'ok');

  const loop = fakeFetch({ [SOURCE]: hop(SOURCE) });
  assert.equal((await handle(relayRequest(SOURCE), env, loop.impl)).status, 502);
  assert.equal(loop.calls.length, 4, '最多跟 3 次');

  const toIP = fakeFetch({ [SOURCE]: hop('http://10.0.0.1/api') });
  assert.equal(await (await handle(relayRequest(SOURCE), env, toIP.impl)).text(), 'from origin');

  const toFile = fakeFetch({ [SOURCE]: hop('file:///etc/passwd') });
  assert.equal((await handle(relayRequest(SOURCE), env, toFile.impl)).status, 403);
});

test('只转发文本：视频、图片、播放清单、太大的内容都拒绝', async () => {
  const big = 'x'.repeat((2 << 20) + 10);
  const cases = {
    415: [new Response('x', { headers: { 'Content-Type': 'video/mp4' } }), new Response('x', { headers: { 'Content-Type': 'image/jpeg' } }), json('  #EXTM3U\n#EXT-X-VERSION:3')],
    413: [json(big), json('small', { 'Content-Length': String(3 << 20) })],
  };
  for (const [status, responses] of Object.entries(cases)) {
    for (const upstream of responses) {
      const response = await handle(relayRequest(SOURCE), env, fakeFetch({ [SOURCE]: upstream }).impl);
      assert.equal(response.status, Number(status));
      assert.equal(response.headers.get('X-Relay'), 'edge');
      assert.ok((await response.json()).error);
    }
  }
});

test('状态码和源站一致：超时 504、连不上 502，对方的错误照转', async () => {
  const timeout = fakeFetch({ [SOURCE]: () => { throw new DOMException('timed out', 'TimeoutError'); } });
  assert.equal((await handle(relayRequest(SOURCE), env, timeout.impl)).status, 504);
  const down = fakeFetch({});
  assert.equal((await handle(relayRequest(SOURCE), env, down.impl)).status, 502);
  assert.equal(down.toOrigin(), false, '资源站连不上不再让源站重试一遍');
  const empty = await handle(relayRequest(SOURCE), env, fakeFetch({ [SOURCE]: new Response(null, { status: 204 }) }).impl);
  assert.equal(empty.status, 204);
  const failing = fakeFetch({ [SOURCE]: new Response('boom', { status: 500 }) });
  const response = await handle(relayRequest(SOURCE), env, failing.impl);
  assert.equal(response.status, 500);
  assert.equal(await response.text(), 'boom');
});
