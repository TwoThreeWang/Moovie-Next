import test from 'node:test';
import assert from 'node:assert/strict';
import * as idb from '../static/js/core/idb.js';
import * as sources from '../static/js/core/sources.js';
import { saveAccountSubscription } from '../static/js/core/account-data.js';
import { deriveWrapKey, generateMasterKey, toBase64, wrapKeyring } from '../static/js/lib/vault.js';

// 只模拟本次操作用到的 DOM 接口，运行真实的设置页事件处理代码。
class Element {
  constructor() { this.value=''; this.textContent=''; this.disabled=false; this.events={}; this.children=[]; this.attributes={}; this.dataset={}; const classes=new Set(); this.classList={add:x=>classes.add(x),remove:x=>classes.delete(x),contains:x=>classes.has(x)}; }
  addEventListener(name, fn) { this.events[name]=fn; }
  setAttribute(name, value) { this.attributes[name]=value; }
  replaceChildren() { this.children=[]; }
  append(...items) { this.children.push(...items); }
  querySelector() { return null; }
  querySelectorAll() { return []; }
}
let nodes,remote,mode,started,release,passwordPosts;
const OriginalFormData=globalThis.FormData;
const oldURL='https://moovie.test/old.json',newURL='https://moovie.test/new.json';

test.beforeEach(async t=>{
  await idb.clearPrefix('u1:'); remote={migrated:true,subscription:""}; mode='ok'; started=false; release=null;passwordPosts=0;
  delete globalThis.isSecureContext;
  nodes=Object.fromEntries(['sub-form','sub-url','sub-status','src-table','sub-refresh','sub-clear'].map(k=>[k,new Element()]));
  nodes['account-recovery-form']=new Element(); nodes['account-recovery-status']=new Element();
  nodes['recovery-button']=new Element();nodes['recovery-password']=new Element();
  nodes['account-recovery-form'].querySelector=selector=>selector==='button'?nodes['recovery-button']:nodes['recovery-password'];
  nodes['sub-form'].buttons=[new Element(),nodes['sub-refresh'],nodes['sub-clear']];
  nodes['sub-form'].querySelectorAll=()=>nodes['sub-form'].buttons;
  nodes['password-form']=new Element(); nodes['password-button']=new Element();
  nodes['current']=new Element();nodes['current'].value='password-123';
  nodes['password']=new Element();nodes['password'].value='new-password-456';
  nodes['password-form'].action='/settings/password';
  nodes['password-form'].querySelector=selector=>selector==='button'?nodes['password-button']:selector.includes('current')?nodes['current']:selector.includes('name=')?nodes['password']:nodes['password-form'].children.find(x=>Object.hasOwn(x.attributes,'data-password-status'));
  globalThis.FormData=class {constructor(){this.values=new Map([['current',nodes['current'].value],['password',nodes['password'].value]])}set(k,v){this.values.set(k,v)}get(k){return this.values.get(k)}};
  t.after(()=>{globalThis.FormData=OriginalFormData;delete globalThis.isSecureContext});
  globalThis.document={querySelectorAll:()=>[],body:{dataset:{user:'1'}},querySelector:selector=>selector.includes('csrf-token')?{content:'csrf'}:selector.includes('/settings/password')?nodes['password-form']:null,getElementById:id=>nodes[id]??null,createElement:()=>new Element(),createTextNode:text=>text};
  globalThis.location=new URL('https://moovie.test/settings');
  globalThis.confirm=()=>true;
  globalThis.CSS={escape:value=>value};
  globalThis.fetch=async(path,options={})=>{
    const u=new URL(path,location.href);
    if(u.pathname==='/api/account-data'||u.pathname==='/api/account-data/subscription'){
      if(options.method==='PUT'){
        if(mode==='hold'){started=true;await new Promise(resolve=>release=resolve)}
        if(mode==='fail')return Response.json({error:'failure'},{status:500});
        const body=JSON.parse(options.body);
        remote={migrated:true,subscription:body.url};
        return Response.json({ok:true});
      }
      return remote?Response.json(remote):Response.json({error:'none'},{status:404});
    }
    if(u.pathname==='/settings/password'){
      passwordPosts++;
      if(mode==='fail')return Response.json({error:'密码修改失败，请重试。'},{status:500});
      assert.equal(options.body.get('keyring'),undefined);
      return Response.json({redirect:'https://moovie.test/settings?saved=account#account'});
    }
    if(u.pathname==='/api/subscription/read')return Response.json({sources:[{key:'test',name:'测试源',api:'https://source.example/api.php/provide/vod/'}]});
    if(u.pathname==='/api/relay')return Response.json({list:[]});
    throw new Error('unexpected request');
  };
  await saveAccountSubscription(oldURL);
  await import('../static/js/pages/settings.js?case='+t.name);
  await new Promise(resolve=>setTimeout(resolve,0));
});

test('设置页只在服务器确认后提示已保存到账号',async()=>{
  nodes['sub-url'].value=newURL;mode='hold';
  const saving=nodes['sub-form'].events.submit({preventDefault(){}});
  for(let i=0;i<200&&!started;i++)await new Promise(resolve=>setTimeout(resolve,2));
  assert.ok(started);
  assert.equal(nodes['sub-form'].buttons[0].disabled,true);
  assert.ok(!nodes['sub-status'].textContent.includes('已保存到账号'));
  assert.equal((await sources.getSubscription()).url,oldURL);
  release();await saving;
  assert.ok(nodes['sub-status'].textContent.includes('已保存到账号'));
  assert.equal(nodes['sub-form'].buttons[0].disabled,false);
  assert.equal((await sources.getSubscription()).url,newURL);
});

test('设置页上传失败有持续可见的失败提示，并保留旧配置和待重试输入',async()=>{
  nodes['sub-url'].value=newURL;mode='fail';
  await nodes['sub-form'].events.submit({preventDefault(){}});
  assert.equal(nodes['sub-status'].classList.contains('error'),true);
  assert.equal(nodes['sub-status'].attributes.role,'alert');
  assert.match(nodes['sub-status'].textContent,/保存订阅失败/);
  assert.equal(nodes['sub-url'].value,newURL);
  assert.equal((await sources.getSubscription()).url,oldURL);
  assert.equal(nodes['sub-form'].buttons[0].disabled,false);
});

test('清除失败时保留旧订阅并显示错误',async()=>{
  mode='fail';
  await nodes['sub-clear'].events.click();
  assert.match(nodes['sub-status'].textContent,/保存订阅失败/);
  assert.equal(nodes['sub-status'].attributes.role,'alert');
  assert.equal((await sources.getSubscription()).url,oldURL);
});


test('已迁移的账号改密码不依赖浏览器加密',async()=>{
  globalThis.isSecureContext=false;
  await nodes['password-form'].events.submit({preventDefault(){},currentTarget:nodes['password-form']});
  assert.equal(passwordPosts,1);
  assert.equal(remote.subscription,oldURL);
  assert.equal(nodes['password-button'].disabled,false);
});

test('改密码服务端失败会显示错误并保留原账号配置',async()=>{
  const originalBlob=remote.subscription;mode='fail';
  await nodes['password-form'].events.submit({preventDefault(){},currentTarget:nodes['password-form']});
  assert.equal(passwordPosts,1);
  assert.equal(remote.subscription,originalBlob);
  assert.match(nodes['password-form'].children[0].textContent,/密码修改失败/);
  assert.equal(nodes['password-form'].children[0].attributes.role,'alert');
});

test('改密码不再更新订阅配置，成功后跳转',async()=>{
  await nodes['password-form'].events.submit({preventDefault(){},currentTarget:nodes['password-form']});
  assert.equal(passwordPosts,1);
  assert.equal(remote.subscription,oldURL);
  assert.equal((await sources.getSubscription()).url,oldURL);
  assert.match(location.href,/saved=account/);
});


test('已绑定微信但仍未迁移的旧账号可以在设置页用原密码恢复订阅', async()=>{
  const password = 'password-123';
  const salt = new Uint8Array(16);
  const wrapKey = await deriveWrapKey(password, salt);
  const blob = toBase64(await wrapKeyring(wrapKey,{v:1,key:generateMasterKey(),sub:oldURL}));
  const originalFetch = globalThis.fetch;
  remote = {migrated:false,subscription:null};
  globalThis.fetch=async(path,options={})=>{
    const u=new URL(path,location.href);
    if(u.pathname==='/api/keyring')return Response.json({salt:toBase64(salt),iterations:310000,version:3,blob});
    if(u.pathname==='/api/private-history')return Response.json({items:[],version:0});
    if(u.pathname==='/api/account-data/migrate'){
      assert.equal(JSON.parse(options.body).subscription,oldURL);
      remote={migrated:true,subscription:oldURL};
      return Response.json(remote);
    }
    return originalFetch(path,options);
  };
  nodes['recovery-password'].value='wrong-password';
  await nodes['account-recovery-form'].events.submit({preventDefault(){}});
  assert.equal(remote.migrated,false);
  assert.equal(nodes['account-recovery-status'].classList.contains('error'),true);
  nodes['recovery-password'].value=password;
  await nodes['account-recovery-form'].events.submit({preventDefault(){}});
  assert.equal(remote.subscription,oldURL);
  assert.equal(remote.migrated,true);
  assert.equal(nodes['account-recovery-form'].hidden,true);
  assert.equal(nodes['recovery-password'].value,'');
});
