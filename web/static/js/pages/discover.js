const selects = [...document.querySelectorAll('[data-discover-filter]')];
const resetSelects = () => {
  for (const select of selects) {
    const current = [...select.options].find((option) => option.defaultSelected) ?? select.options[0];
    if (current) select.value = current.value;
  }
};
for (const select of selects) {
  select.addEventListener('change', () => {
    if (!select.value) return;
    window.dispatchEvent(new Event('moovie:nav-start'));
    window.location.assign(select.value);
  });
}
window.addEventListener('pageshow', (ev) => {
  if (ev.persisted) resetSelects();
});
