document.addEventListener('click', (ev) => {
  const opener = ev.target.closest('[data-open-community-qr]');
  if (opener) {
    const dialog = document.getElementById('wechat-group-modal');
    if (dialog && !dialog.open) dialog.showModal();
    return;
  }
  const dialog = ev.target.closest('#wechat-group-modal');
  if (dialog && (ev.target === dialog || ev.target.closest('[data-close-community-qr]'))) {
    dialog.close();
  }
});
