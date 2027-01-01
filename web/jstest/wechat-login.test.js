import test from 'node:test';
import assert from 'node:assert/strict';
import * as idb from '../static/js/core/idb.js';
import { deriveWrapKey, generateMasterKey, toBase64, wrapKeyring } from '../static/js/lib/vault.js';

// 使用真实登录页和加密逻辑，模拟浏览器控件及微信接口。
class Element {
  constructor() { this.hidden = true; this.textContent = ''; this.disabled = false; this.events = {}; this.value = ''; }
  addEventListener(name, handler) { this.events[name] = handler; }
  querySelector() { return this.image ??= new Element(); }
  querySelectorAll() { return []; }
  reset() {}
  focus() {}
}

const salt = new Uint8Array(16);
const uid = 7;
const password = 'password-123';
const subscription = 'https://moovie.test/subscription.json';
let nodes, remote, requests, master;

async function runPage(t, mode) {
  await idb.clearPrefix('u7:');
  const wrapKey = await deriveWrapKey(password, salt);
  master = generateMasterKey();
  remote = { salt: toBase64(salt), blob: toBase64(await wrapKeyring(wrapKey, { v: 1, key: master, sub: subscription })), iterations: 310000, version: 2 };
  const cachedKey = mode === 'corrupt' ? await deriveWrapKey('wrong-password', salt) : wrapKey;
  if (mode !== 'bind-legacy') await idb.set('kv', 'u7:keyring', { salt: remote.salt, wrapKey: cachedKey, version: 1, iterations: remote.iterations });
  await idb.set('kv', 'u7:masterKey', master);
  nodes = new Map(); requests = [];
  const node = (name) => { if (!nodes.has(name)) nodes.set(name, new Element()); return nodes.get(name); };
  const root = new Element();
  root.dataset = { purpose: ['conflict', 'bind-legacy'].includes(mode) ? 'bind' : 'login', redirect: '/me' };
  root.querySelector = (selector) => node(selector.slice(6, -1));
  node('complete').elements = Object.fromEntries(['email', 'password', 'confirm', 'discard'].map((name) => [name, new Element()]));
  globalThis.document = { querySelectorAll: () => [], body: { dataset: { user: mode === 'bind-legacy' ? String(uid) : '' } }, querySelector: (selector) => selector === '[data-wechat]' ? root : { content: 'csrf' } };
  globalThis.location = { href: 'https://moovie.test/auth/wechat', origin: 'https://moovie.test' };
  globalThis.dispatchEvent = () => {
    if (mode === 'changed-local') void idb.del('kv', 'u7:keyring');
  };
  const events = {};
  globalThis.addEventListener = (name, handler) => { events[name] = handler; };
  t.after(() => { events.pagehide?.(); delete globalThis.dispatchEvent; });
  let migrateAttempts = 0;
  globalThis.fetch = async (path, options = {}) => {
    const pathname = new URL(path, location.href).pathname;
    requests.push(pathname);
    if (pathname === '/auth/wechat/create') return Response.json({ qr_url: 'https://moovie.test/qr.png', code: '001234', expires_in: 120 });
    if (pathname === '/auth/wechat/check') {
      if (mode === 'conflict') return Response.json({ error: '此微信已绑定其他账号，请使用其他微信' }, { status: 409 });
      if (mode === 'bind-legacy') return Response.json({status:'verified',purpose:'bind'});
      if (mode === 'network') return Response.json({ error: '微信服务连接失败，请稍后重试' }, { status: 503 });
      return Response.json({ status: 'verified', linked: true, trusted: true, user_id: uid, salt: remote.salt, keyring: remote });
    }
    if (pathname === '/auth/wechat/finish') {
      if (mode === 'bind-legacy') {
        assert.equal(JSON.parse(options.body).password, password);
        return Response.json({user_id:uid,redirect:'/settings?saved=wechat#account'});
      }
      assert.equal(document.body.dataset.user, '');
      assert.equal((await idb.get('kv', 'u7:keyring')).version, 2);
      assert.equal((await idb.get('kv', 'u7:subscription')).url, subscription);
      assert.deepEqual(JSON.parse(options.body), { action: 'trusted', salt: remote.salt, version: 2 });
      return Response.json({ user_id: uid, redirect: '/me' });
    }
    if (mode === 'bind-legacy') {
      if (pathname === '/api/account-data') return Response.json({migrated:false,subscription:null});
      if (pathname === '/api/keyring') return Response.json(remote);
      if (pathname === '/api/private-history') return Response.json({items:[],version:0});
      if (pathname === '/api/account-data/migrate') {
        assert.equal(JSON.parse(options.body).subscription,subscription);
        if (++migrateAttempts === 1) return Response.json({}, {status:503});
        return Response.json({migrated:true,subscription});
      }
      if (pathname === '/api/subscription/read') return Response.json({sources:[{key:'one',name:'源',api:'https://example.com/api'}]});
    }
    throw new Error('unexpected request: ' + pathname);
  };
  await import('../static/js/pages/wechat.js?case=' + t.name);
  for (let attempt = 0; attempt < 200; attempt++) {
    if ((mode !== 'bind-legacy' && document.body.dataset.user === String(uid)) || !node('complete').hidden || !node('refresh').hidden ||
        (mode === 'network' && !node('error').hidden)) return;
    await new Promise(resolve => setTimeout(resolve, 5));
  }
  assert.fail('登录流程未结束');
}

test('微信免密登录先恢复密文和订阅，再完成正式登录', async t => {
  await runPage(t, 'success');
  assert.equal(location.href, '/me');
  assert.equal(document.body.dataset.user, String(uid));
  assert.deepEqual(requests, ['/auth/wechat/create', '/auth/wechat/check', '/auth/wechat/finish']);
  assert.equal(await idb.get('kv', 'u:subscription'), undefined);
});

test('本机密钥损坏时回到密码验证，绝不发送免密登录请求', async t => {
  await runPage(t, 'corrupt');
  assert.equal(requests.includes('/auth/wechat/finish'), false);
  assert.equal(document.body.dataset.user, '');
  assert.equal(nodes.get('complete').hidden, false);
  assert.match(nodes.get('error').textContent, /无法解密/);
  assert.equal((await idb.get('kv', 'u7:keyring')).version, 1);
});

test('恢复过程中本机密钥被删除时，不发送免密登录请求', async t => {
  await runPage(t, 'changed-local');
  assert.equal(requests.includes('/auth/wechat/finish'), false);
  assert.equal(document.body.dataset.user, '');
  assert.equal(nodes.get('complete').hidden, false);
  assert.match(nodes.get('error').textContent, /本机配置已变化/);
});

test('微信授权期间网络故障，保持未登录状态并等待重试', async t => {
  await runPage(t, 'network');
  assert.equal(requests.includes('/auth/wechat/finish'), false);
  assert.equal(document.body.dataset.user, '');
  assert.match(nodes.get('error').textContent, /连接失败/);
});

test('绑定被占用的微信时直接显示冲突，保持密码表单隐藏', async t => {
  await runPage(t, 'conflict');
  assert.equal(nodes.get('complete').hidden, true);
  assert.equal(nodes.get('refresh').hidden, false);
  assert.equal(requests.includes('/auth/wechat/finish'), false);
  assert.match(nodes.get('error').textContent, /已绑定其他账号/);
});


test('已登录的旧账号绑定微信后必须使用原密码完成迁移，失败只重试迁移', async t => {
  await runPage(t, 'bind-legacy');
  const form = nodes.get('complete');
  assert.equal(form.hidden,false);
  form.elements.password.value = password;
  await form.events.submit({preventDefault(){}});
  assert.equal(requests.filter(path=>path==='/auth/wechat/finish').length,1);
  assert.ok(requests.includes('/api/account-data/migrate'));
  assert.equal(location.href,'https://moovie.test/auth/wechat');
  assert.match(nodes.get('error').textContent,/迁移/);
  await form.events.submit({preventDefault(){}});
  assert.equal(requests.filter(path=>path==='/auth/wechat/finish').length,1);
  assert.equal(requests.filter(path=>path==='/api/account-data/migrate').length,2);
  assert.equal(location.href,'/settings?saved=wechat#account');
  assert.equal((await idb.get('kv','u7:subscription')).url,subscription);
});
