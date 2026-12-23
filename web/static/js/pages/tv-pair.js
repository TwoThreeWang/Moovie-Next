// 连接电视的确认页（/tv）：按配对码找到电视，把这个浏览器里的播放源订阅用电视的公钥加密，交给电视。
import { api } from '../core/api.js';
import { getSubscription } from '../core/sources.js';
import { sealForTV, tvPayload } from '../lib/tvseal.js';
import { syncAccountData } from '../core/account-data.js';

const form = document.getElementById('tv-pair-form');
const input = document.getElementById('tv-pair-code');
const confirmBox = document.getElementById('tv-pair-confirm');
const status = document.getElementById('tv-pair-status');
let pairing = null; // { code, device, key }

const normalize = (value) => String(value ?? '').replace(/[\s-]/g, '');

function say(message, error = false) {
  status.hidden = !message;
  status.textContent = message;
  status.classList.toggle('error', error);
}

async function errorText(response, fallback) {
  const body = await response.json().catch(() => null);
  return body?.error || fallback;
}

async function find(code) {
  if (!/^\d{6}$/.test(code)) { say('配对码是电视上显示的 6 位数字', true); return; }
  say('正在查找电视…');
  let response;
  try { response = await api('/api/tv/pair/' + code); } catch { say('网络不通，请稍后再试', true); return; }
  if (!response.ok) { say(await errorText(response, '没找到这个配对码'), true); return; }
  const info = await response.json();
  pairing = { code, device: info.device, key: info.key };
  document.getElementById('tv-pair-device').textContent = info.device || '这台电视';
  const subscription = await getSubscription().catch(() => null);
  const count = subscription?.sources?.length ?? 0;
  document.getElementById('tv-pair-sources').textContent = count
    ? `电视会同步账号订阅（${count} 个源）。`
    : '当前还没有播放源订阅，可以在连接后到「设置 → 播放源」添加。';
  form.hidden = true;
  confirmBox.hidden = false;
  say('');
}

async function allow(button) {
  if (!pairing) return;
  button.disabled = true;
  say('正在连接…');
  try {
    await syncAccountData().catch(() => {});
    const payload = pairing.key ? tvPayload(await getSubscription().catch(() => null)) : null;
    const sealed = payload ? await sealForTV(pairing.key, pairing.code, payload) : '';
    const response = await api(`/api/tv/pair/${pairing.code}/confirm`, { method: 'POST', json: { sealed } });
    if (!response.ok) { say(await errorText(response, '连接失败，请重试'), true); button.disabled = false; return; }
    confirmBox.hidden = true;
    say('已连接。电视几秒钟内会自动登录，可以放下手机了。');
  } catch {
    say('连接失败，请稍后重试', true);
    button.disabled = false;
  }
}

if (form) {
  form.addEventListener('submit', (event) => { event.preventDefault(); find(normalize(input.value)); });
  document.getElementById('tv-pair-allow').addEventListener('click', (event) => allow(event.currentTarget));
  document.getElementById('tv-pair-cancel').addEventListener('click', () => {
    pairing = null;
    confirmBox.hidden = true;
    form.hidden = false;
    say('');
  });
  // 扫二维码打开时链接里带着配对码，直接查找
  const fromLink = normalize(form.dataset.code);
  if (fromLink) find(fromLink);
}
