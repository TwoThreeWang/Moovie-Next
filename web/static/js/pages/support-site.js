import { recheckBlocking } from '../core/site-support.js';
import { toast } from '../core/api.js';

const host = document.getElementById('support-host');
host.value = location.hostname;
document.getElementById('support-copy').addEventListener('click', async () => {
  try {
    await navigator.clipboard.writeText(host.value);
    toast('站点域名已复制');
  } catch {
    host.focus();
    host.select();
    toast('请选择复制当前域名');
  }
});

const check = document.getElementById('support-check');
const status = document.getElementById('support-result');
check.addEventListener('click', async () => {
  check.disabled = true;
  status.textContent = '正在检测…';
  try {
    const result = await recheckBlocking();
    status.textContent = result === 'blocked' ? '仍检测到可能存在的广告屏蔽。可以检查本站的白名单设置后再试。' :
      result === 'clear' ? '暂未检测到广告屏蔽信号，感谢你的支持！' : '暂时无法判断屏蔽状态，可以稍后再试。';
  } catch {
    status.textContent = '暂时无法判断屏蔽状态，可以稍后再试。';
  } finally {
    check.disabled = false;
  }
});
