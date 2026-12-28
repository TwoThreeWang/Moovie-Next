for (const options of document.querySelectorAll('.email-options')) {
  const field = options.closest('.email-field');
  const input = field.querySelector('input');
  const restricted = field.hasAttribute('data-restricted');
  const domains = options.dataset.domains.split(' ');
  const status = options.querySelector('[role="status"]');
  const choices = options.querySelector('.email-choices');
  const toggle = options.querySelector('.link');
  let expanded = false;
  let warning = '';

  function render() {
    const value = input.value.trim();
    const at = value.lastIndexOf('@');
    const suffix = value.slice(at + 1).toLowerCase();
    const matching = domains.filter(domain => domain.startsWith(suffix));
    // 浏览器会把 a@g 也判为合法邮箱，仍需允许补全 gmail.com。
    const known = domains.includes(suffix);
    const complete = at > 0 && input.validity.valid && suffix.includes('.');
    const suggest = at > 0 && !known && matching.length > 0;
    const unsupported = restricted && complete && !known;
    warning = unsupported ? `暂不支持 @${suffix}，请换一个邮箱` : '';
    status.textContent = suggest && document.activeElement === input ? '' : warning;
    options.hidden = complete && !unsupported && !suggest;
    const visible = expanded ? domains : suggest ? matching.slice(0, 4) : [];
    choices.replaceChildren(...visible.map(domain => {
      const button = document.createElement('button');
      button.type = 'button';
      button.className = 'chip-l';
      button.textContent = '@' + domain;
      button.addEventListener('click', () => {
        input.value = input.value.split('@')[0] + '@' + domain;
        input.focus();
        input.dispatchEvent(new Event('input', { bubbles: true }));
      });
      return button;
    }));
    toggle.hidden = !expanded && visible.length === domains.length;
    toggle.textContent = expanded ? '收起' : suggest ? '查看全部' : restricted ? '支持的邮箱后缀' : '常用邮箱后缀';
    toggle.setAttribute('aria-expanded', String(expanded));
  }

  function refresh() {
    expanded = false;
    render();
  }
  input.addEventListener('input', refresh);
  input.addEventListener('focus', render);
  input.addEventListener('blur', () => {
    // 失焦时只更新提示，保留用户正要点击的候选按钮。
    status.textContent = warning;
  });
  input.form.addEventListener('reset', () => requestAnimationFrame(refresh));
  window.addEventListener('pageshow', refresh);
  toggle.addEventListener('click', () => {
    expanded = !expanded;
    render();
  });
  render();
}
