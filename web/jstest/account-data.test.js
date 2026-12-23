import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import * as idb from '../static/js/core/idb.js';
import * as sources from '../static/js/core/sources.js';
import { syncAccountData, historyId } from '../static/js/core/account-data.js';
import { generateMasterKey, deriveKeys, deriveWrapKey, wrapKeyring, seal, toBase64 } from '../static/js/lib/vault.js';

globalThis.document = { body: { dataset: { user: '1' } }, querySelector: () => ({content:'csrf'}) };
globalThis.location = new URL('https://moovie.test/');

test('原密码或者缓存的密钥能够完整迁移旧订阅与观看记录，失败保留旧数据', async () => {
  await idb.clearPrefix('u1:');
  const master = generateMasterKey(), salt = new Uint8Array(16), password = 'password-123';
  const wrapKey = await deriveWrapKey(password, salt);
  const subscription = 'https://moovie.test/sub.json';
  const keyring = { salt:toBase64(salt), iterations:310000, version:3, blob:toBase64(await wrapKeyring(wrapKey,{v:1,key:master,sub:subscription})) };
  const data = {title:'旧电影',year:2020,type:'movie',source:'legacy',line:'线路',vodId:'13',pic:'https://example.com/p.jpg',pos:123,dur:1200,at:1000};
  const {encKey} = await deriveKeys(master);
  const legacyRid = 'ab'.repeat(32);
  const deletedRid = 'cd'.repeat(32);
  const legacy = [{rid:legacyRid,version:4,blob:toBase64(await seal(encKey,data))},{rid:deletedRid,version:5,blob:null}];
  let migrated = false, fail = true, attempts = 0;
  await idb.set('kv','u1:keyring',{wrapKey,salt:keyring.salt,version:3});
  await idb.set('private','u1:p:'+legacyRid,{rid:legacyRid,data,version:4,dirty:false});
  globalThis.fetch = async (path,options={})=>{
    const u = new URL(path,location.href);
    if (u.pathname==='/api/account-data') return Response.json({migrated,subscription:migrated?subscription:null});
    if (u.pathname==='/api/keyring') return Response.json(keyring);
    if (u.pathname==='/api/private-history') return Response.json({items:legacy,version:5});
    if (u.pathname==='/api/account-data/migrate') {
      attempts++;
      const body=JSON.parse(options.body);
      assert.equal(body.subscription,subscription);
      assert.equal(body.keyring_version,3);
      assert.equal(body.records.length,2);
      assert.deepEqual(body.records[0],{legacy_rid:legacyRid,version:4,rid:await historyId(data),data});
      assert.equal(body.records[1].data,null);
      if(fail)return Response.json({}, {status:409});
      migrated=true;return Response.json({migrated,subscription});
    }
    if(u.pathname==='/api/subscription/read')return Response.json({sources:[{key:'one',name:'源',api:'https://example.com/api'}]});
    throw new Error('unexpected '+u.pathname);
  };
  await assert.rejects(syncAccountData(),/迁移/);
  assert.deepEqual((await idb.get('private','u1:p:'+legacyRid)).data,data);
  assert.equal((await idb.get('kv','u1:keyring')).version,3);
  fail=false;
  await idb.del('kv','u1:keyring');
  await syncAccountData(password);
  assert.equal((await sources.getSubscription()).url,subscription);
  await syncAccountData();
  assert.equal(attempts,2);
});

test('另一设备完成迁移后，本机旧历史在同步网络失败时仍然可读', async () => {
  await idb.clearPrefix('u1:');
  const data = {title:'旧电影',year:2020,type:'movie',pos:20,at:1};
  const rid = await historyId(data), legacyRid='ab'.repeat(32);
  await idb.set('private','u1:p:'+legacyRid,{rid:legacyRid,data,version:4,dirty:false});
  let fail = true;
  globalThis.fetch = async path=>{
    const u=new URL(path,location.href);
    if(u.pathname==='/api/account-data')return Response.json({migrated:true,subscription:''});
    if(u.pathname==='/api/account-data/history/legacy-ids')return Response.json({[legacyRid]:rid});
    if(u.pathname==='/api/account-data/history')return fail?Response.json({}, {status:500}):Response.json({items:[{rid,data:{...data,pos:50},version:10}],version:10});
    throw new Error('unexpected '+u.pathname);
  };
  const {syncPrivate,getPrivate,listPrivate}=await import('../static/js/core/history.js');
  await syncPrivate();
  assert.deepEqual(await getPrivate(legacyRid),data);
  assert.equal((await listPrivate()).length,1);
  fail=false;
  await syncPrivate();
  assert.equal((await getPrivate(legacyRid)).pos,50);
  assert.equal((await listPrivate()).length,1);
});

test('后台账号同步标记各阶段临时服务端错误，真实账号错误仍能提示', async () => {
  const stages = ['/api/account-data', '/api/keyring', '/api/private-history', '/api/example-subscription', '/api/account-data/migrate'];
  for (const stage of stages) {
    await idb.clearPrefix('u1:');
    for (const status of [500, 502, 503, 408, 429]) {
      globalThis.fetch = async path => {
        const u = new URL(path, location.href);
        if (u.pathname === stage) return Response.json({}, {status});
        if (u.pathname === '/api/account-data') return Response.json({migrated:false});
        if (u.pathname === '/api/keyring' || u.pathname === '/api/example-subscription') return Response.json({}, {status:404});
        if (u.pathname === '/api/private-history') return Response.json({items:[],version:0});
        throw new Error('unexpected '+u.pathname);
      };
      await assert.rejects(syncAccountData(), error => error.temporary === true, `${stage} ${status}`);
    }
  }
  globalThis.fetch = async () => Response.json({}, {status:401});
  await assert.rejects(syncAccountData(), error => error.temporary !== true);
});

test('旧服务器的删除从设备缓存恢复规范 ID，避免将旧本地进度重新迁移', async () => {
  await idb.clearPrefix('u1:');
  const legacyRid = 'ab'.repeat(32);
  const data = {title:'已删除影片',year:2024,type:'movie',pos:12,at:1};
  const rid = await historyId(data);
  await idb.set('private','u1:p:'+legacyRid,{rid:legacyRid,data,version:1,dirty:false});
  globalThis.fetch = async (path,options={})=>{
    const u = new URL(path,location.href);
    if (u.pathname === '/api/account-data') return Response.json({migrated:false});
    if (u.pathname === '/api/keyring' || u.pathname === '/api/example-subscription') return Response.json({}, {status:404});
    if (u.pathname === '/api/private-history') return Response.json({items:[{rid:legacyRid,version:2,blob:null}],version:2});
    if (u.pathname === '/api/account-data/migrate') {
      const body=JSON.parse(options.body);
      assert.deepEqual(body.records,[{legacy_rid:legacyRid,version:2,rid,data:null}]);
      assert.deepEqual(body.local,[]);
      return Response.json({migrated:true,subscription:''});
    }
    throw new Error('unexpected '+u.pathname);
  };
  await syncAccountData();
});

test('旧观看记录优先尝试钥匙圈和本机密钥，仍无法解密的记录跳过并保留订阅迁移', async () => {
  await idb.clearPrefix('u1:');
  const keyringMaster = generateMasterKey();
  const localMaster = generateMasterKey();
  const lostMaster = generateMasterKey();
  const salt = new Uint8Array(16), password = 'password-123';
  const wrapKey = await deriveWrapKey(password, salt);
  const subscription = 'https://moovie.test/sub.json';
  const keyring = { salt:toBase64(salt), iterations:310000, version:2, blob:toBase64(await wrapKeyring(wrapKey,{v:1,key:keyringMaster,sub:subscription})) };
  const fromLocal = {title:'本机密钥电影',year:2023,type:'movie',pos:45,at:2};
  const {encKey: localKey} = await deriveKeys(localMaster);
  const {encKey: lostKey} = await deriveKeys(lostMaster);
  const localRid = '11'.repeat(32);
  const lostRid = '22'.repeat(32);
  await idb.set('kv','u1:masterKey',localMaster);
  const legacy = [
    {rid:localRid,version:1,blob:toBase64(await seal(localKey,fromLocal))},
    {rid:lostRid,version:2,blob:toBase64(await seal(lostKey,{title:'已丢失密钥',year:2021,type:'movie',pos:10,at:1}))},
  ];
  globalThis.fetch = async (path,options={})=>{
    const u = new URL(path,location.href);
    if (u.pathname === '/api/account-data') return Response.json({migrated:false});
    if (u.pathname === '/api/keyring') return Response.json(keyring);
    if (u.pathname === '/api/private-history') return Response.json({items:legacy,version:2});
    if (u.pathname === '/api/account-data/migrate') {
      const body=JSON.parse(options.body);
      assert.equal(body.subscription,subscription);
      assert.deepEqual(body.records[0],{legacy_rid:localRid,version:1,rid:await historyId(fromLocal),data:fromLocal});
      assert.deepEqual(body.records[1],{legacy_rid:lostRid,version:2,rid:lostRid,data:null});
      return Response.json({migrated:true,subscription});
    }
    if (u.pathname === '/api/subscription/read') return Response.json({sources:[{key:'one',name:'源',api:'https://example.com/api'}]});
    throw new Error('unexpected '+u.pathname);
  };
  await syncAccountData(password);
  assert.equal((await sources.getSubscription()).url,subscription);
});

test('historyId 始终返回 64 位小写十六进制 SHA-256', async () => {
  for (let i = 0; i < 100; i++) {
    const title = `测试影片${i}`;
    const year = 2000 + (i % 25);
    const type = i % 2 ? 'movie' : 'tv';
    const expected = createHash('sha256').update(`${title}|${year}|${type}`).digest('hex');
    const actual = await historyId({ title, year, type });
    assert.equal(actual.length, 64, `${title} length`);
    assert.equal(actual, expected, `${title} digest`);
  }
});
