import '../core/email-field.js';
import { api } from '../core/api.js';
import { hasWechatKey, prepareWechatReset, restoreWechatKeyring } from '../core/keyring.js';
import { syncAccountData } from '../core/account-data.js';

const root = document.querySelector('[data-wechat]');
const find = (name) => root.querySelector(`[data-${name}]`);
const scan = find('scan'), choice = find('choice'), form = find('complete');
const { purpose, redirect } = root.dataset;
let info, action, timer, pendingSync, currentQrUrl = '', generation = 0, expires = 0, busy = false;

function error(message = '') { find('error').textContent = message; find('error').hidden = !message; }
function view(panel) { for (const element of [scan, choice, form, find('reset-done')]) element.hidden = element !== panel; }
async function post(name, json = {}) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 12000);
  try {
    const response = await api(`/auth/wechat/${name}`, { method: 'POST', json, signal: controller.signal, cache: 'no-store', headers: { Accept: 'application/json' } });
    const data = await response.json().catch(() => ({}));
    if (!response.ok) {
      const failure = new Error(data.error || '请求失败，请稍后重试。');
      failure.status = response.status;
      throw failure;
    }
    return data;
  } finally { clearTimeout(timeout); }
}
function expired() {
  find('status').textContent = '登录码已过期，请重新获取。';
  find('refresh').hidden = false;
  find('copy').hidden = true;
}
function setQrState(message) {
  const qr = find('qr'), img = qr.querySelector('img'), state = find('qr-state');
  qr.hidden = false;
  if (message) {
    img.hidden = true;
    state.textContent = message;
    state.hidden = false;
  } else {
    state.hidden = true;
    img.hidden = false;
  }
}
function retryScan(message) {
  view(scan); error(message);
  find('qr').hidden = true; find('code').textContent = ''; find('copy').hidden = true;
  find('status').textContent = ''; find('refresh').hidden = false;
}
async function start() {
  clearTimeout(timer); const id = ++generation;
  view(scan); error(); find('code').textContent = ''; find('copy').hidden = true; find('copy').textContent = '复制登录码'; find('refresh').hidden = true;
  if (!currentQrUrl) setQrState('正在加载二维码…');
  find('status').textContent = '正在获取登录码…';
  try {
    const result = await post('create', { purpose, redirect });
    if (id !== generation) return;
    const img = find('qr').querySelector('img');
    if (currentQrUrl === result.qr_url && img.complete && img.naturalWidth > 0) {
      setQrState('');
    } else {
      setQrState('正在加载二维码…');
      img.onload = () => { if (id === generation) setQrState(''); };
      img.onerror = () => {
        if (id !== generation) return;
        currentQrUrl = '';
        setQrState('二维码加载失败，请点击下方重新获取');
        find('refresh').hidden = false;
      };
      currentQrUrl = result.qr_url;
      img.src = result.qr_url;
    }
    find('code').textContent = result.code; find('copy').hidden = false;
    expires = Date.now() + result.expires_in * 1000;
    await poll(id);
  } catch (e) {
    error(e.message);
    if (!currentQrUrl) setQrState('二维码获取失败');
    find('refresh').hidden = false;
    find('status').textContent = '';
  }
}
async function poll(id) {
  if (id !== generation) return;
  try {
    const result = await post('check');
    if (id !== generation) return;
    if (result.status === 'expired') { expired(); return; }
    if (result.status === 'verified') { error(); await verified(result); return; }
    find('status').textContent = `等待微信确认… 剩余 ${Math.max(0, Math.ceil((expires - Date.now()) / 1000))} 秒`;
  } catch (e) {
    error(e.message);
    if (e.status === 409) { retryScan(e.message); return; }
    if (e.status === 403 || e.status === 410) { find('status').textContent = ''; find('refresh').hidden = false; return; }
  }
  if (Date.now() >= expires) { expired(); return; }
  timer = setTimeout(() => poll(id), 2000);
}
async function verified(result) {
  info = result;
  if (purpose === 'bind') { showForm('bind'); return; }
  if (purpose === 'reset') {
    if (!result.linked) { error('此微信尚未绑定账号，可以通过邮箱找回密码。'); find('refresh').hidden = false; return; }
    showForm('reset'); return;
  }
  if (!result.linked) { view(choice); return; }
  if (result.migrated) { await finish({ action: 'login' }); return; }
  if (result.trusted && result.keyring) {
    try {
      find('status').textContent = '微信验证成功，正在恢复本机数据…';
      await restoreWechatKeyring(result.user_id, result.keyring);
      await finish({ action: 'trusted', salt: result.keyring.salt, version: result.keyring.version });
      return;
    }
    catch (e) { error(e.message); }
  }
  showForm('unlock');
}
function showForm(mode) {
  action = mode; pendingSync = null; view(form); form.reset();
  find('verified-text').textContent = '微信验证成功';
  const newPassword = mode === 'register' || mode === 'reset';
  const email = mode === 'bind' && purpose !== 'bind';
  find('email').hidden = !email; form.elements.email.required = email;
  find('confirm').hidden = !newPassword; form.elements.confirm.required = newPassword;
  form.elements.password.autocomplete = newPassword ? 'new-password' : 'current-password';
  form.elements.password.minLength = newPassword ? 8 : 0;
  find('password-label').textContent = newPassword ? '设置新密码' : '账号密码';
  find('heading').textContent = { register: '设置密码，完成注册', bind: '绑定原账号', unlock: '解锁账号数据', reset: '设置新密码' }[mode];
  find('explanation').textContent = {
    register: '设置账号密码，便于以后登录和找回账号。',
    bind: '输入原账号的密码，即可绑定当前微信，原来的账号数据都会保留。',
    unlock: '为了保护你的隐私，Moovie 会加密保存播放源和私人观看记录。这台设备需要输入一次账号密码恢复这些数据，以后在同一个浏览器使用微信登录时，就可以直接进入网站。',
    reset: '设置新密码后，原密码和其他设备的登录状态将失效。曾经登录过的设备可以恢复原有加密数据。',
  }[mode];
  find('submit').textContent = { register: '创建账号并登录', bind: '绑定微信', unlock: '解锁并登录', reset: '设置新密码并登录' }[mode];
  find('forgot').hidden = mode !== 'unlock'; find('terms').hidden = mode !== 'register';
  find('back').hidden = !!info.linked || purpose !== 'login'; find('recover').hidden = true;
  if (mode === 'reset' && info.salt) hasWechatKey(info.user_id, info.salt).then((has) => { if (action === 'reset') find('recover').hidden = has; });
  form.elements.password.focus();
}
async function finish(body) {
  busy = true; const button = find('submit'); button.disabled = true;
  try {
    const result = await post('finish', body);
    if (result.recovery_required) { form.reset(); view(find('reset-done')); return; }
    document.body.dataset.user = String(result.user_id);
    if (body.action === 'bind') find('verified-text').textContent = '微信绑定成功';
    if (body.action === 'trusted' || body.action === 'login') {
      location.href = result.redirect || '/';
    } else {
      pendingSync = { password: body.password, redirect: result.redirect };
      await syncAndEnter();
    }
  } finally { busy = false; button.disabled = false; }
}
async function syncAndEnter() {
  find('submit').textContent = '正在同步账号数据…';
  try { await syncAccountData(pendingSync.password); }
  catch (error) { find('submit').textContent = '重试恢复数据'; throw error; }
  const destination = pendingSync.redirect || '/';
  pendingSync = null; form.reset(); location.href = destination;
}
form.addEventListener('submit', async (event) => {
  event.preventDefault(); if (busy) return; error();
  if (pendingSync) {
    busy = true; find('submit').disabled = true;
    pendingSync.password = form.elements.password.value || pendingSync.password;
    try { await syncAndEnter(); } catch (e) { error(e.message); }
    finally { busy = false; find('submit').disabled = false; }
    return;
  }
  const { email, password, confirm, discard } = form.elements;
  if (!find('confirm').hidden && password.value !== confirm.value) { error('两次输入的密码不一致。'); return; }
  const body = { action, email: email.value, password: password.value, discard: discard.checked };
  try {
    if (action === 'reset' && info.keyring && await hasWechatKey(info.user_id, info.salt)) body.keyring = await prepareWechatReset(info.user_id, info.keyring, password.value);
    await finish(body);
  } catch (e) {
    if (purpose === 'bind' && e.status === 409) { form.reset(); retryScan(e.message); }
    else error(e.message);
  }
});
choice.querySelectorAll('[data-action]').forEach((button) => button.addEventListener('click', () => { error(); showForm(button.dataset.action); }));
find('back').addEventListener('click', () => { error(); view(choice); });
find('refresh').addEventListener('click', start);
find('copy').addEventListener('click', async () => {
  try { await navigator.clipboard.writeText(find('code').textContent); find('copy').textContent = '已复制'; }
  catch { error('请手动复制页面上的六位登录码。'); }
});
addEventListener('pagehide', () => { clearTimeout(timer); generation++; });
addEventListener('pageshow', (event) => { if (event.persisted) start(); });
start();
