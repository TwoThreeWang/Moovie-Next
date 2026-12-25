import { csrfToken, h, toast } from '../core/api.js';

const layout = document.querySelector('[data-ad-layout]');
const dock = layout.querySelector('[data-image-dock]');
const library = dock.querySelector('[data-image-library]');
const dialog = document.querySelector('[data-library-dialog]');
const desktop = matchMedia('(min-width: 1024px)');
const list = library.querySelector('[data-image-list]');
const empty = library.querySelector('[data-image-empty]');
const status = library.querySelector('[data-library-status]');
const selectionStatus = library.querySelector('[data-selection-status]');
const upload = library.querySelector('[data-image-upload]');
const close = library.querySelector('[data-close-library]');
let target = null;
let opener = null;
let busy = false;

function showStatus(message = '', error = false) {
  status.textContent = message;
  status.classList.toggle('is-error', error);
}

function updateSelection(button = null) {
  target?.setAttribute('aria-pressed', 'false');
  target = button;
  target?.setAttribute('aria-pressed', 'true');
  selectionStatus.textContent = target
    ? `正在为「${target.closest('[data-ad-label]').dataset.adLabel}」选择图片`
    : '点击广告表单中的「选择图片」，即可将素材填入对应表单。';
  for (const use of list.querySelectorAll('[data-use-image]')) {
    use.disabled = !target;
    use.hidden = false;
  }
  for (const copy of list.querySelectorAll('[data-copy-image]')) copy.hidden = false;
  empty.hidden = !!list.firstElementChild;
}

function openLibrary(button, choose = false) {
  showStatus();
  updateSelection(choose ? button : null);
  if (!desktop.matches) {
    opener = button;
    close.hidden = false;
    dialog.append(library);
    dialog.showModal();
  } else {
    (list.querySelector('[data-use-image]:not(:disabled)') || upload.querySelector('input[type="file"]')).focus();
  }
}

function applyImage(item) {
  if (!target) return;
  const button = target;
  const form = button.closest('form');
  form.elements.image_url.value = item.dataset.imageUrl;
  const kindRadio = form.querySelector('input[name="kind"][value="image"]');
  if (kindRadio) kindRadio.checked = true;
  const preview = form.closest('.pick-edit').querySelector('.pick-preview');
  if (preview) {
    const mark = preview.querySelector('.side-pick-mark');
    if (mark) {
      const card = mark.parentElement;
      card.replaceChildren(h('img', { src: item.dataset.imageUrl, alt: form.elements.text?.value || '', height: '60', dataset: { fallback: 'off' } }), mark);
      card.hidden = false;
    } else {
      preview.replaceChildren(h('img', { src: item.dataset.imageUrl, alt: '微信群二维码预览', style: 'width:120px;height:120px;object-fit:contain;background:#fff;border-radius:10px;padding:6px;' }));
    }
    preview.hidden = false;
  }
  updateSelection();
  if (dialog.open) dialog.close();
  else button.focus();
  toast('图片已选中，保存广告后生效');
}

async function copyImage(item) {
  const input = item.querySelector('.ad-image-address');
  try {
    if (!navigator.clipboard) throw new Error();
    await navigator.clipboard.writeText(input.value);
    showStatus('已复制图片相对地址');
  } catch {
    input.focus();
    input.select();
    let copied = false;
    try { copied = document.execCommand('copy'); } catch { /* 可以手动复制已选中的地址 */ }
    showStatus(copied ? '已复制图片相对地址' : '已选中地址，可以手动复制');
  }
}

async function editLibrary(form, isUpload) {
  if (busy) return;
  const input = upload.elements.image;
  if (isUpload && input.files[0]?.size > 4 * 1024 * 1024) {
    showStatus('图片不能超过 4 MB', true);
    return;
  }
  busy = true;
  const submit = form.querySelector('button[type="submit"]');
  submit.disabled = true;
  showStatus(isUpload ? '正在上传图片…' : '正在删除图片…');
  try {
    const response = await fetch(form.action, {
      method: 'POST', credentials: 'same-origin', body: new FormData(form),
      headers: { 'HX-Request': 'true', 'X-CSRF-Token': csrfToken() },
    });
    if (!response.ok || response.redirected) {
      const message = (response.headers.get('Content-Type') || '').startsWith('text/plain') ? await response.text() : '';
      throw new Error(message || '操作失败，请刷新页面后重试');
    }
    if (isUpload) {
      const fragment = document.createElement('template');
      fragment.innerHTML = await response.text();
      const item = fragment.content.firstElementChild;
      if (!item?.matches('[data-image-url]')) throw new Error('上传结果无法显示，请刷新页面');
      list.prepend(item);
      upload.reset();
      list.scrollTop = 0;
      showStatus('图片已上传');
    } else {
      form.closest('[data-image-url]').remove();
      showStatus('图片已删除');
    }
    updateSelection(target);
  } catch (error) {
    showStatus(error.message || '操作失败，请稍后重试', true);
  } finally {
    busy = false;
    submit.disabled = false;
  }
}

document.addEventListener('click', event => {
  const button = event.target.closest('button');
  if (!button) return;
  if (button.matches('[data-choose-image]')) openLibrary(button, true);
  else if (button.matches('[data-open-library]')) openLibrary(button);
  else if (button === close) dialog.close();
  else if (button.matches('[data-use-image]')) applyImage(button.closest('[data-image-url]'));
  else if (button.matches('[data-copy-image]')) copyImage(button.closest('[data-image-url]'));
});

// 上传和删除只更新素材库，其他广告表单还没保存的内容仍保留。
document.addEventListener('submit', event => {
  const form = event.target;
  if (event.defaultPrevented || !form.matches('[data-image-upload], [data-image-delete]')) return;
  event.preventDefault();
  editLibrary(form, form === upload);
});

dialog.addEventListener('close', () => {
  if (dialog.open) return;
  dock.append(library);
  close.hidden = true;
  updateSelection();
  opener?.focus();
  opener = null;
});
desktop.addEventListener('change', () => { if (desktop.matches && dialog.open) dialog.close(); });

layout.classList.add('is-enhanced');
for (const button of layout.querySelectorAll('[data-choose-image], [data-open-library]')) button.hidden = false;
selectionStatus.hidden = false;
updateSelection();
