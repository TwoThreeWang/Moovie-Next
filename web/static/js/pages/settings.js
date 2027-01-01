// 设置页：订阅保存到账号，收到确认后在本机生效。
import '../core/email-field.js';
import { h, toast } from '../core/api.js';
import * as idb from '../core/idb.js';
import { userKey } from '../core/api.js';
import * as sources from '../core/sources.js';

const $ = (id) => document.getElementById(id);
const form = $('sub-form'), input = $('sub-url'), status = $('sub-status'), table = $('src-table');
let saving = false;
function busy(value) {
  saving = value;
  input.disabled = value;
  for (const button of form.querySelectorAll('button')) button.disabled = value;
}
function failure(error) {
  status.textContent = error.message || '保存失败，请稍后重试。';
  status.classList.add('error');
  status.setAttribute('role', 'alert');
}
globalThis.addEventListener?.('moovie:subscription-change', () => { if (!saving) render().catch(failure); });

function timeAgo(at) {
  const minutes = Math.floor((Date.now() - at) / 60000);
  if (minutes < 1) return '刚刚';
  if (minutes < 60) return `${minutes} 分钟前`;
  if (minutes < 1440) return `${Math.floor(minutes / 60)} 小时前`;
  return `${Math.floor(minutes / 1440)} 天前`;
}

// 源很多时只显示前 10 个，其余点"展开全部"再看（和详情页的播放源列表一样），设置页不会被拉得很长。
// 展开后重新读取订阅也保持展开。
const LIMIT = 10;
let expanded = false;
const toggle = $('src-more');
toggle?.addEventListener('click', () => {
  expanded = true;
  for (const row of table.children) row.hidden = false;
  toggle.hidden = true;
});

async function render() {
  const subscription = await sources.getSubscription();
  const count = $('settings-source-count');
  if (count && subscription) count.textContent = '已配置 ' + subscription.sources.length + ' 个源';
  table.replaceChildren();
  if (toggle) toggle.hidden = true;
  if (!subscription) {
    status.textContent = '还没有设置。没有播放源时，想看、看过、片单等功能照常可用，只是不能播放。';
    return;
  }
  input.value = subscription.url;
  status.textContent = `共 ${subscription.sources.length} 个源，${timeAgo(subscription.fetchedAt)}读取。`;
  const health = (await idb.get('kv', userKey('health'))) ?? {};
  const now = Date.now();
  subscription.sources.forEach((source, index) => {
    const stats = health[sources.healthKey(source)];
    let state = '还没用过';
    if (stats && stats.ok + stats.fail > 0) {
      state = stats.ok ? `成功 ${stats.ok} 次，失败 ${stats.fail} 次，平均 ${stats.ms}ms` : `最近 ${stats.fail} 次都失败了`;
      if (stats.until > now) state += '（已暂停）';
    }
    const row = h('li', {}, h('b', { text: source.name }), h('span', { class: 'dim', text: new URL(source.api).hostname }),
      h('span', { class: 'state', dataset: { key: source.key }, text: state }));
    row.hidden = !expanded && index >= LIMIT;
    table.append(row);
  });
  // 跳过的源总是显示：订阅文件哪里写错了，要让人看得到
  for (const error of subscription.errors ?? []) table.append(h('li', { class: 'error' }, h('span', { text: '已跳过 · ' + error })));
  if (toggle && !expanded && subscription.sources.length > LIMIT) {
    toggle.textContent = `展开全部 ${subscription.sources.length} 个源`;
    toggle.hidden = false;
  }
}

// 保存后顺便测一下每个源能不能连上。
async function probe() {
  const list = await sources.getSources({ bypassCooldown: true });
  await Promise.all(list.map(async (source) => {
    const cell = table.querySelector(`.state[data-key="${CSS.escape(source.key)}"]`);
    if (cell) cell.textContent = '正在测试…';
    try {
      const { ms } = await sources.querySource(source, '的', { fresh: true });
      if (cell) { cell.textContent = `可用 · ${ms}ms`; cell.classList.add('ok'); }
    } catch (error) {
      const text = { timeout: '超时', network: '连不上', http: '接口返回了错误' }[error.code] ?? '出错';
      if (cell) { cell.textContent = text; cell.classList.add('error'); }
    }
  }));
}

form.addEventListener('submit', async (ev) => {
  ev.preventDefault();
  if (saving) return;
  const url = input.value.trim();
  if (!url) { failure(new Error('请输入订阅地址；如需删除，请点击“清除”。')); return; }
  busy(true);
  status.classList.remove('error');
  status.setAttribute('role', 'status');
  status.textContent = '正在校验并保存订阅…';
  try {
    const { saveAccountSubscription } = await import('../core/account-data.js');
    await saveAccountSubscription(url);
    await render();
    $('account-sync-error')?.remove();
    status.textContent += ' 已保存到账号。';
    toast('订阅已保存到账号');
    probe();
  } catch (error) {
    failure(error);
  } finally { busy(false); }
});
input.addEventListener('input', () => status.classList.remove('error'));

// 临时：示例订阅（见 internal/app/example_subscription.go）。填进输入框，照常保存并检查。
$('sub-example')?.addEventListener('click', (ev) => {
  input.value = new URL(ev.currentTarget.dataset.url, location.href).href;
  form.requestSubmit();
});

$('sub-refresh').addEventListener('click', async () => {
  status.textContent = '正在重新读取…';
  try {
    if (!(await sources.refreshSubscription({ force: true }))) { status.textContent = '还没有设置订阅地址。'; return; }
    await render();
    probe();
  } catch (error) {
    failure(error);
  }
});

$('sub-clear').addEventListener('click', async () => {
  if (saving) return;
  if (!confirm('清除订阅地址？登录这个账号的其他设备也会一起清除。')) return;
  busy(true);
  status.classList.remove('error');
  status.textContent = '正在从账号清除订阅…';
  try {
    const { saveAccountSubscription } = await import('../core/account-data.js');
    await saveAccountSubscription('');
    $('account-sync-error')?.remove();
    input.value = '';
    if ($('settings-source-count')) $('settings-source-count').textContent = '未配置';
    await render();
    toast('账号订阅已清除');
  } catch (error) { failure(error); }
  finally { busy(false); }
});

const recoveryForm = $('account-recovery-form');
recoveryForm?.addEventListener('submit', async (event) => {
  event.preventDefault();
  if (saving) return;
  const button = recoveryForm.querySelector('button');
  const password = recoveryForm.querySelector('[name="password"]');
  const notice = $('account-recovery-status');
  busy(true); button.disabled = true;
  notice.classList.remove('error'); notice.setAttribute('role', 'status');
  notice.textContent = '正在修复播放源同步…';
  try {
    const { syncAccountData } = await import('../core/account-data.js');
    await syncAccountData(password.value);
    password.value = '';
    await render();
    $('account-sync-error')?.remove();
    recoveryForm.hidden = true;
    toast('播放源同步已修复，可以在电视上立即同步');
  } catch (error) {
    notice.classList.add('error'); notice.setAttribute('role', 'alert');
    notice.textContent = error.message || '修复失败，请重试。';
  } finally { busy(false); button.disabled = false; }
});

render().catch(failure);

// ---------- 账号同步 ----------
// 已迁移账号直接改密码；旧账号暂时无法迁移时保留原本的密钥恢复机制。
document.querySelector('form[action="/settings/password"]')?.addEventListener('submit', async (ev) => {
  ev.preventDefault();
  const formEl = ev.currentTarget, button = formEl.querySelector('button');
  if (button.disabled) return;
  const current = formEl.querySelector('[name="current"]').value;
  let notice = formEl.querySelector('[data-password-status]');
  if (!notice) { notice = h('p', { class: 'hint', role: 'status', 'data-password-status': '' }); formEl.append(notice); }
  notice.classList.remove('error');
  notice.setAttribute('role', 'status');
  notice.textContent = '正在同步账号数据…';
  button.disabled = true;
  try {
    const { syncAccountData } = await import('../core/account-data.js');
    const data = new FormData(formEl);
    let prepared = null, finishLegacy;
    try { await syncAccountData(current); }
    catch (error) {
      const account = await import('../core/account-data.js').then(m=>m.accountData());
      if (account.migrated) throw error;
      const { preparePasswordChange, finishPasswordChange } = await import('../core/keyring.js');
      prepared = await preparePasswordChange(formEl.querySelector('[name="password"]').value, current);
      finishLegacy = finishPasswordChange;
      data.set('keyring',JSON.stringify(prepared.wire));
    }
    notice.textContent = '正在修改密码…';
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 15000);
    let response, result;
    try {
      response = await fetch(formEl.action, { method: 'POST', body: data, credentials: 'same-origin', headers: { Accept: 'application/json' }, signal: controller.signal });
      result = await response.json();
    } catch { throw new Error('未能确认修改结果，请检查网络，必要时使用新密码重新登录确认。'); }
    finally { clearTimeout(timer); }
    if (!response.ok) throw new Error(result.error || '密码修改失败，请稍后重试。');
    if (prepared && result.keyring_version) await finishLegacy(prepared,result.keyring_version);
    location.href = result.redirect;
  } catch (error) {
    notice.textContent = error.message || '修改失败，请稍后重试。';
    notice.classList.add('error');
    notice.setAttribute('role', 'alert');
  } finally { button.disabled = false; }
});

// ---------- 导出数据 ----------
// 同步本机待上传记录后导出账号数据，未迁移账号仍可附上可读的本机旧记录。
document.querySelector('[data-export]')?.addEventListener('click', async (ev) => {
  ev.preventDefault();
  const link = ev.currentTarget;
  link.setAttribute('aria-busy', 'true');
  try {
    const { syncPrivate, listPrivate } = await import('../core/history.js');
    await syncPrivate().catch(() => {});
    const [response, records] = await Promise.all([fetch(link.href, { credentials: 'same-origin' }), listPrivate()]);
    if (!response.ok) throw new Error('export');
    const data = await response.json();
    if (data.subscription_url === null) data.private_history = records;
    const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }));
    const a = h('a', { href: url, download: `moovie-export-${new Date().toISOString().slice(0, 10).replaceAll('-', '')}.json` });
    document.body.append(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 10000);
  } catch {
    location.href = link.href;
  } finally {
    link.removeAttribute('aria-busy');
  }
});

// 自定义头像：输入框里只留最后一个字符（一个 emoji 可能由多个码点组成，按字形切），并选中它。
const customAvatar = $('avatar-custom'), customRadio = $('avatar-custom-radio');
customAvatar?.addEventListener('input', () => {
  const parts = [...new Intl.Segmenter().segment(customAvatar.value.trim())];
  const last = parts.at(-1)?.segment ?? '';
  customAvatar.value = last;
  customRadio.value = last;
  customRadio.checked = !!last;
});
customAvatar?.addEventListener('focus', () => { if (customAvatar.value) customRadio.checked = true; });

// 装了浏览器插件（插件在本站页面上会写 <html data-moovie-ext>）但还没连接账号时，提示去插件里连接。
if (document.documentElement?.dataset?.moovieExt) {
  for (const hint of document.querySelectorAll('[data-ext-installed]')) hint.hidden = false;
}

document.querySelector('[data-wechat-unbind]')?.addEventListener('submit', async (event) => {
  event.preventDefault();
  const form = event.currentTarget;
  const error = form.querySelector('[data-wechat-unbind-error]');
  try {
    const response = await fetch(form.action, { method: 'POST', body: new FormData(form), credentials: 'same-origin', headers: { Accept: 'application/json' } });
    if (response.redirected) { location.href = response.url; return; }
    const result = await response.json();
    error.textContent = result.error || '解除绑定失败，请重试。';
  } catch { error.textContent = '网络连接失败，请重试。'; }
});


// 目录和详情共用同一份状态。保留普通表单提交，脚本可用时直接保存。
for (const quick of document.querySelectorAll('[data-setting-switch]')) {
  const control = quick.querySelector('input[type="checkbox"]');
  const detail = document.querySelector('form.form[action="' + quick.getAttribute('action') + '"] input[type="checkbox"]');
  quick.querySelector('button').hidden = true;
  control.addEventListener('change', async () => {
    const checked = control.checked;
    const data = new FormData(quick);
    control.disabled = true;
    try {
      const response = await fetch(quick.action, { method: 'POST', body: data, headers: { Accept: 'application/json' } });
      if (response.status !== 204) {
        const result = await response.json().catch(() => ({}));
        throw new Error(result.error || '保存失败，请重新登录或稍后重试');
      }
      detail.checked = checked;
      toast('已保存');
    } catch (error) {
      control.checked = !checked;
      toast(error.message || '保存失败，请稍后重试');
    } finally {
      control.disabled = false;
    }
  });
}

const directory = $('settings-list');
if (directory) {
  const links = directory.querySelectorAll('a[href^="#"]');
  const updateSelection = () => {
    for (const link of links) {
      if (link.hash === location.hash) link.setAttribute('aria-current', 'location');
      else link.removeAttribute('aria-current');
    }
  };
  updateSelection();
  window.addEventListener('hashchange', updateSelection);
}
