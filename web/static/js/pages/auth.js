// 登录、注册页：页面一打开就在后台做人机校验，用户填表的时候通常已经算完了。
// 提交时如果还没算完，就等它算完再提交；服务器要求打开页面 2 秒后才能提交，这里也拦一下。
import '../core/email-field.js';
import { parseToken, search } from '../lib/pow.js';
import { showFormError, syncThenEnter } from '../core/signin.js';

const form = document.querySelector('form[data-pow]');
const tokenInput = form?.querySelector('[name="pow_token"]');
const nonceInput = form?.querySelector('[name="pow_nonce"]');

function solve(token) {
  return new Promise((resolve) => {
    try {
      const worker = new Worker(new URL('./pow-worker.js', import.meta.url), { type: 'module' });
      worker.addEventListener('message', (event) => { worker.terminate(); resolve(event.data?.nonce ?? null); });
      worker.addEventListener('error', () => { worker.terminate(); resolve(fallback(token)); });
      worker.postMessage({ token });
    } catch {
      resolve(fallback(token)); // 不支持模块 Worker 的老浏览器：在主线程算
    }
  });
}

function fallback(token) {
  const parsed = parseToken(token);
  return parsed ? search(parsed.challenge, parsed.bits) : null;
}

/**
 * 登录和完成注册：用脚本提交，成功后趁密码还在内存里同步钥匙圈（设备密钥和订阅地址），再跳转。
 * 这样换设备登录同一个账号，播放源和观看记录就都在，不用扫码配对。
 */
async function login(form, button) {
  const password = form.querySelector('[name="password"]').value;
  let response;
  try {
    response = await fetch(form.action, { method: 'POST', body: new FormData(form), credentials: 'same-origin', headers: { Accept: 'application/json' } });
  } catch {
    showFormError(form, '网络不通，请稍后再试');
    return false;
  }
  const fallbackMessage = form.hasAttribute('data-verify') ? '注册失败，请重试' : '登录失败，请重试';
  const result = await response.json().catch(() => ({}));
  if (!response.ok || !result.user_id) {
    showFormError(form, result.error || fallbackMessage);
    if (result.pow) { tokenInput.value = result.pow; nonceInput.value = ''; answer = start(result.pow); openedAt = performance.now(); }
    return false;
  }
  document.body.dataset.user = String(result.user_id);
  await syncThenEnter({ form, button, password, redirect: result.redirect, failedPrefix: '已登录，但账号同步未完成：' });
  return true;
}

let answer, openedAt = performance.now();
const start = (token) => solve(token).then((nonce) => { if (nonce) nonceInput.value = nonce; return nonce; });

if (form && !form.hasAttribute('data-resend') && tokenInput && nonceInput) {
  // 按返回键从往返缓存回到这一页时，表单里还是上次提交过的挑战（已经用掉了），脚本也不会重跑。
  // 重新打开一次，拿服务器新签发的挑战。用 GET 而不是 reload：这一页可能是注册失败后 POST 返回的，
  // reload 会弹"重新提交表单"。
  addEventListener('pageshow', (event) => { if (event.persisted) location.replace(location.href); });
  answer = start(tokenInput.value);
  let submitting = false;
  form.addEventListener('submit', async (event) => {
    if (submitting) return;
    const isLogin = form.hasAttribute('data-login');
    if (!isLogin && nonceInput.value && performance.now() - openedAt > 2100) return;
    event.preventDefault();
    const button = form.querySelector('button:not([type="button"])');
    const label = button?.textContent;
    if (button) { button.disabled = true; button.textContent = '正在进行安全校验…'; }
    await answer;
    const wait = 2100 - (performance.now() - openedAt);
    if (wait > 0) await new Promise((resolve) => setTimeout(resolve, wait));
    if (isLogin) {
      if (button) button.textContent = '正在登录…';
      if (!(await login(form, button)) && button) { button.disabled = false; button.textContent = label; }
      return;
    }
    if (button) { button.disabled = false; button.textContent = label; }
    submitting = true;
    form.requestSubmit();
  });
}

const verify = document.querySelector('form[data-verify]');
if (verify) {
  const button = verify.querySelector('[type="submit"]');
  const reveal = verify.querySelector('[data-reveal]');
  const password = verify.elements.password;
  reveal.addEventListener('click', () => {
    const visible = password.type === 'text';
    password.type = visible ? 'password' : 'text';
    reveal.textContent = visible ? '显示密码' : '隐藏密码';
  });
  verify.addEventListener('submit', async (event) => {
    event.preventDefault();
    if (button.disabled || button.type !== 'submit') return;
    button.disabled = true;
    button.textContent = '正在注册…';
    if (!await login(verify, button)) {
      button.disabled = false;
      button.textContent = '注册并登录';
    }
  });

  // 独立表单重发，不提交密码，也不清空用户输入。
  const resend = form.querySelector('button');
  const status = form.querySelector('[role="status"]');
  function cooldown() {
    const until = Date.now() + 60000;
    resend.disabled = true;
    const tick = () => {
      const seconds = Math.ceil((until - Date.now()) / 1000);
      resend.textContent = seconds > 0 ? seconds + ' 秒后重新发送' : '重新发送验证码';
      if (seconds > 0) setTimeout(tick, 1000);
      else resend.disabled = false;
    };
    tick();
  }
  cooldown();
  form.addEventListener('submit', async (event) => {
    event.preventDefault();
    if (resend.disabled || button.disabled || button.type !== 'submit') return;
    resend.disabled = true;
    button.disabled = true;
    resend.textContent = '正在发送…';
    try {
      if (tokenInput) await start(tokenInput.value);
      const response = await fetch(form.action, { method: 'POST', body: new FormData(form), headers: { Accept: 'application/json' } });
      const result = await response.json();
      if (result.pow && tokenInput) tokenInput.value = result.pow;
      if (!response.ok) throw new Error(result.error || '请稍后再试');
      status.textContent = '验证码已重新发送，请查看最新邮件。';
      verify.elements.code.value = '';
      verify.elements.code.focus();
      verify.querySelector('.flash.error')?.remove();
      cooldown();
    } catch (error) {
      status.textContent = error.message || '发送失败，请稍后再试';
      resend.disabled = false;
      resend.textContent = '重新发送验证码';
    } finally {
      button.disabled = false;
    }
  });
}
