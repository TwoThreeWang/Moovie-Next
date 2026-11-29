// 电视版介绍页：三种安装方式的分页。
const tabs = document.querySelectorAll('[data-guide-tab]'), guides = document.querySelectorAll('[data-guide]');
const show = (name) => {
  for (const tab of tabs) tab.setAttribute('aria-current', String(tab.dataset.guideTab === name));
  for (const guide of guides) guide.hidden = guide.dataset.guide !== name;
};
for (const tab of tabs) tab.addEventListener('click', (event) => { event.preventDefault(); show(tab.dataset.guideTab); });
show(['usb', 'lan', 'adb'].includes(location.hash.slice(1)) ? location.hash.slice(1) : 'usb');
