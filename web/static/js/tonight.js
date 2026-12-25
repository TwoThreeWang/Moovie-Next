// 今晚看啥：盲盒抽片 + 二选一 PK 弹层，以及同款/双拼找片页交互。
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

function formatMeta(item) {
  const parts = [];
  if (item.rating) parts.push(`<span class="blind-score">★ ${esc(item.rating)}</span>`);
  if (item.year) parts.push(esc(item.year));
  if (item.type_name) parts.push(esc(item.type_name));
  if (item.duration) parts.push(`${esc(item.duration)} 分钟`);
  if (Array.isArray(item.genres) && item.genres.length) parts.push(esc(item.genres.slice(0, 2).join(' / ')));
  return parts.join(' · ');
}

function initTonightDialog() {
  const dialog = document.getElementById('tonight-modal');
  if (!dialog) return;

  const logged = dialog.dataset.logged === '1';
  const noteEl = document.getElementById('tonight-note');
  const blindPanel = document.getElementById('tonight-blind');
  const pkPanel = document.getElementById('tonight-pk');
  const blindStage = document.getElementById('blind-stage');
  const blindActions = document.getElementById('blind-actions');
  const blindGo = document.getElementById('blind-go');
  const pkStage = document.getElementById('pk-stage');
  const pkRoundText = document.getElementById('pk-round-text');
  const pkDots = document.getElementById('pk-dots');
  const pkWinnerActions = document.getElementById('pk-winner-actions');
  const pkGo = document.getElementById('pk-go');

  const state = {
    tab: 'blind',
    pool: 'all',
    items: [],
    skipped: new Set(),
    blindIndex: 0,
    blindCurrent: null,
    pkRound: 1,
    pkMaxRounds: 3,
    pkChampion: null,
    pkChallenger: null,
    pkCursor: 0,
    pkDeck: [],
    loading: false,
    loadSeq: 0,
    loadCtrl: null,
  };

  function setTab(tab) {
    state.tab = tab;
    dialog.querySelectorAll('[data-tonight-tab]').forEach((btn) => {
      btn.setAttribute('aria-selected', btn.dataset.tonightTab === tab ? 'true' : 'false');
    });
    blindPanel.hidden = tab !== 'blind';
    pkPanel.hidden = tab !== 'pk';
    if (tab === 'blind') renderBlind();
    else startPK();
  }

  function setPoolUI(pool) {
    state.pool = pool;
    dialog.querySelectorAll('[data-tonight-pool]').forEach((btn) => {
      btn.classList.toggle('is-active', btn.dataset.tonightPool === pool);
    });
  }

  async function loadPool(pool, append = false) {
    if (append && state.loading) return false;
    if (!append && state.loadCtrl) {
      state.loadCtrl.abort();
      state.loadCtrl = null;
    }
    const seq = ++state.loadSeq;
    const ctrl = new AbortController();
    state.loadCtrl = ctrl;
    state.loading = true;
    noteEl.hidden = true;
    if (!append) {
      blindStage.innerHTML = '<p class="tonight-loading">正在摇出今晚好片…</p>';
      pkStage.innerHTML = '<p class="tonight-loading">正在准备对决…</p>';
    }
    try {
      const exclude = append ? [...state.skipped, ...state.items.map((x) => x.id)].slice(-60).join(',') : '';
      const url = `/api/tonight/pool?pool=${encodeURIComponent(pool)}&limit=18${exclude ? `&exclude=${exclude}` : ''}`;
      const res = await fetch(url, { headers: { Accept: 'application/json' }, signal: ctrl.signal });
      if (!res.ok) throw new Error('load failed');
      const data = await res.json();
      if (seq !== state.loadSeq) return false;
      const fresh = Array.isArray(data.items) ? data.items : [];
      if (append) {
        const existing = new Set(state.items.map((x) => x.id));
        state.items.push(...fresh.filter((x) => !existing.has(x.id)));
      } else {
        state.items = fresh;
        state.blindIndex = 0;
        state.skipped.clear();
      }
      if (data.needs_login) {
        noteEl.textContent = '登录后可抽「我的想看」，先给你全站高分';
        noteEl.hidden = false;
      } else if (data.fallback && pool === 'wish') {
        noteEl.textContent = '想看数量偏少，已混入高分好片';
        noteEl.hidden = false;
      }
      return true;
    } catch (err) {
      if (err?.name === 'AbortError' || seq !== state.loadSeq) return false;
      if (!append) {
        blindStage.innerHTML = '<p class="tonight-loading">加载失败，请稍后再试。</p>';
        pkStage.innerHTML = '<p class="tonight-loading">加载失败，请稍后再试。</p>';
      }
      return false;
    } finally {
      if (seq === state.loadSeq) {
        state.loading = false;
        state.loadCtrl = null;
      }
    }
  }

  function renderBlind() {
    if (!state.items.length) {
      blindActions.hidden = true;
      blindStage.innerHTML = '<p class="tonight-loading">暂时没有可抽的作品。</p>';
      return;
    }
    let tries = 0;
    while (tries < state.items.length && state.skipped.has(state.items[state.blindIndex]?.id)) {
      state.blindIndex = (state.blindIndex + 1) % state.items.length;
      tries++;
    }
    if (tries >= state.items.length) {
      state.skipped.clear();
      state.blindIndex = 0;
    }
    const item = state.items[state.blindIndex];
    state.blindCurrent = item;
    blindActions.hidden = false;
    blindGo.href = item.href;
    const poster = item.poster ? `<img src="${esc(item.poster)}" alt="《${esc(item.title)}》海报">` : '';
    blindStage.innerHTML = `
      <article class="blind-card">
        <div class="blind-art" style="--c:${esc(item.color || '')}">${poster}</div>
        <div class="blind-info">
          <span class="blind-kicker">${state.pool === 'wish' ? '来自你的想看' : '今晚盲盒推荐'}</span>
          <h3 class="blind-title">${esc(item.title)}</h3>
          <div class="blind-meta">${formatMeta(item)}</div>
          ${item.summary ? `<p class="blind-summary">${esc(item.summary)}</p>` : ''}
        </div>
      </article>`;
  }

  function nextBlind(skipCurrent) {
    if (skipCurrent && state.blindCurrent) {
      state.skipped.add(state.blindCurrent.id);
    }
    state.blindIndex++;
    if (state.blindIndex >= state.items.length) {
      state.blindIndex = 0;
      loadPool(state.pool, true).then((ok) => { if (ok) renderBlind(); });
      return;
    }
    renderBlind();
  }

  function updatePKDots() {
    const dots = pkDots.querySelectorAll('i');
    dots.forEach((dot, idx) => {
      dot.className = idx + 1 < state.pkRound ? 'is-done' : idx + 1 === state.pkRound ? 'is-now' : '';
    });
  }

  function pkCardHTML(item, side) {
    const poster = item.poster ? `<img src="${esc(item.poster)}" alt="《${esc(item.title)}》海报">` : '';
    const meta = [item.rating ? `★ ${item.rating}` : '', item.year || '', item.genres?.[0] || item.type_name || ''].filter(Boolean).join(' · ');
    return `<button type="button" class="pk-card" data-pk-pick="${side}">
      <div class="pk-art" style="--c:${esc(item.color || '')}">${poster}</div>
      <b>${esc(item.title)}</b>
      <small>${esc(meta)}</small>
      <span class="pk-tap">选这部</span>
    </button>`;
  }

  function startPK() {
    pkWinnerActions.hidden = true;
    const deck = state.items.filter((x) => !state.skipped.has(x.id));
    if (deck.length < 2) {
      pkRoundText.textContent = '候选作品不足';
      pkStage.innerHTML = '<p class="tonight-loading">片池暂时不足 2 部，试试切到「全站高分」。</p>';
      return;
    }
    state.pkDeck = [...deck].sort(() => Math.random() - 0.5);
    state.pkMaxRounds = Math.min(3, state.pkDeck.length - 1);
    state.pkRound = 1;
    state.pkChampion = state.pkDeck[0];
    state.pkChallenger = state.pkDeck[1];
    state.pkCursor = 2;
    renderPK();
  }

  function renderPK() {
    updatePKDots();
    pkRoundText.textContent = `第 ${state.pkRound} / ${state.pkMaxRounds} 轮 · 凭直觉选一部`;
    pkWinnerActions.hidden = true;
    pkStage.innerHTML = `<div class="pk-arena">
      ${pkCardHTML(state.pkChampion, 'left')}
      <span class="pk-vs" aria-hidden="true">VS</span>
      ${pkCardHTML(state.pkChallenger, 'right')}
    </div>`;
  }

  function pickPK(side) {
    const winner = side === 'left' ? state.pkChampion : state.pkChallenger;
    if (state.pkRound >= state.pkMaxRounds || state.pkCursor >= state.pkDeck.length) {
      state.pkRound = state.pkMaxRounds + 1;
      updatePKDots();
      pkRoundText.textContent = '🎉 冠军出炉';
      pkWinnerActions.hidden = false;
      pkGo.href = winner.href;
      const poster = winner.poster ? `<img src="${esc(winner.poster)}" alt="《${esc(winner.title)}》海报">` : '';
      pkStage.innerHTML = `<p class="pk-winner-label">今晚就看它！</p>
        <article class="blind-card">
          <div class="blind-art" style="--c:${esc(winner.color || '')}">${poster}</div>
          <div class="blind-info">
            <span class="blind-kicker">3 轮 PK 胜出</span>
            <h3 class="blind-title">${esc(winner.title)}</h3>
            <div class="blind-meta">${formatMeta(winner)}</div>
            ${winner.summary ? `<p class="blind-summary">${esc(winner.summary)}</p>` : ''}
          </div>
        </article>`;
      return;
    }
    state.pkRound++;
    state.pkChampion = winner;
    state.pkChallenger = state.pkDeck[state.pkCursor++];
    renderPK();
  }

  async function openDialog(opts = {}) {
    const pool = opts.pool || 'all';
    const tab = opts.tab || 'blind';
    const needReload = pool !== state.pool || !state.items.length;
    setPoolUI(pool);
    if (!dialog.open) dialog.showModal();
    if (needReload) {
      const ok = await loadPool(pool, false);
      if (!ok) return;
    }
    setTab(tab);
  }

  document.addEventListener('click', (ev) => {
    const trigger = ev.target.closest('[data-open-tonight]');
    if (!trigger) return;
    ev.preventDefault();
    openDialog({ pool: trigger.dataset.tonightPool || 'all', tab: trigger.dataset.tonightTab || 'blind' });
  });

  dialog.addEventListener('click', (ev) => {
    if (ev.target === dialog || ev.target.closest('[data-tonight-close]')) {
      dialog.close();
      return;
    }
    const tabBtn = ev.target.closest('[data-tonight-tab]');
    if (tabBtn) {
      setTab(tabBtn.dataset.tonightTab);
      return;
    }
    const poolBtn = ev.target.closest('[data-tonight-pool]');
    if (poolBtn) {
      const pool = poolBtn.dataset.tonightPool;
      if (pool === state.pool && !noteEl.hidden && logged) return;
      setPoolUI(pool);
      loadPool(pool, false).then((ok) => {
        if (!ok) return;
        if (state.tab === 'blind') renderBlind();
        else startPK();
      });
      return;
    }
    const blindAct = ev.target.closest('[data-blind-act]');
    if (blindAct) {
      nextBlind(blindAct.dataset.blindAct === 'skip');
      return;
    }
    const pkPick = ev.target.closest('[data-pk-pick]');
    if (pkPick) {
      pickPK(pkPick.dataset.pkPick);
      return;
    }
    if (ev.target.closest('[data-pk-act="restart"]')) {
      startPK();
    }
  });
}

function initTastePage() {
  const mixer = document.getElementById('taste-mixer');
  const resultsEl = document.getElementById('taste-results');
  if (!mixer || !resultsEl) return;

  const slotEls = [document.getElementById('taste-slot-1'), document.getElementById('taste-slot-2')];
  const searchInput = document.getElementById('taste-search-input');
  const suggestEl = document.getElementById('taste-suggest');
  const filtersEl = document.getElementById('taste-filters');

  let activeSlot = 0;
  const picks = [
    resultsEl.dataset.pickA ? { id: Number(resultsEl.dataset.pickA) } : null,
    resultsEl.dataset.pickB ? { id: Number(resultsEl.dataset.pickB) } : null,
  ];
  let mediaType = resultsEl.dataset.type || '';
  let highOnly = resultsEl.dataset.high === '1';
  let unseenOnly = resultsEl.dataset.unseen === '1';

  function renderSlot(idx, item) {
    const el = slotEls[idx];
    if (!el) return;
    el.classList.toggle('is-filled', !!item);
    el.classList.toggle('is-active', idx === activeSlot);
    if (!item) {
      el.innerHTML = `<span class="slot-plus">+</span><span><b>${idx === 0 ? '选第 1 部影片' : '选第 2 部（可选）'}</b><small>${idx === 0 ? '必选' : '双拼口味'}</small></span>`;
      return;
    }
    const sub = [item.rating ? `★ ${item.rating}` : '', item.year || ''].filter(Boolean).join(' · ');
    const img = item.poster ? `<img src="${esc(item.poster)}" alt="">` : '<span class="slot-plus">🎬</span>';
    el.innerHTML = `${img}<span><b>${esc(item.title)}</b><small>${esc(sub)}</small></span><i class="slot-clear" data-clear="${idx}" aria-label="移除">×</i>`;
  }

  function updateURLAndFetch() {
    const params = new URLSearchParams();
    if (picks[0]?.id) params.set('a', String(picks[0].id));
    if (picks[1]?.id) params.set('b', String(picks[1].id));
    if (mediaType) params.set('type', mediaType);
    if (highOnly) params.set('high', '1');
    if (unseenOnly) params.set('unseen', '1');
    const qs = params.toString();
    history.replaceState(null, '', qs ? `/taste?${qs}` : '/taste');
    fetch(`/api/htmx/taste/results${qs ? `?${qs}` : ''}`)
      .then((r) => r.text())
      .then((html) => { resultsEl.innerHTML = html; })
      .catch(() => {});
  }

  function setPick(idx, item) {
    if (item && picks[1 - idx]?.id === item.id) return;
    picks[idx] = item;
    if (!picks[0] && picks[1]) {
      picks[0] = picks[1];
      picks[1] = null;
    }
    activeSlot = !picks[0] ? 0 : !picks[1] ? 1 : idx;
    renderSlot(0, picks[0]);
    renderSlot(1, picks[1]);
    suggestEl.hidden = true;
    searchInput.value = '';
    updateURLAndFetch();
  }

  slotEls.forEach((el, idx) => {
    if (!el) return;
    if (el.classList.contains('is-filled') && picks[idx]) {
      const img = el.querySelector('img');
      picks[idx] = {
        id: picks[idx].id,
        title: el.querySelector('b')?.textContent || '',
        poster: img?.getAttribute('src') || '',
      };
    }
    el.addEventListener('click', (ev) => {
      const clearBtn = ev.target.closest('[data-clear]');
      if (clearBtn) {
        ev.stopPropagation();
        setPick(Number(clearBtn.dataset.clear), null);
        return;
      }
      activeSlot = idx;
      renderSlot(0, picks[0]);
      renderSlot(1, picks[1]);
      searchInput.focus();
    });
  });

  if (picks[0] && !picks[1]) activeSlot = 1;
  slotEls.forEach((el, idx) => el?.classList.toggle('is-active', idx === activeSlot));

  mixer.addEventListener('click', (ev) => {
    const seed = ev.target.closest('.taste-seed');
    if (seed) {
      const item = {
        id: Number(seed.dataset.id),
        title: seed.dataset.title,
        poster: seed.dataset.poster,
        rating: seed.dataset.rating,
        year: seed.dataset.year,
      };
      const target = !picks[0] ? 0 : !picks[1] ? 1 : activeSlot;
      setPick(target, item);
      return;
    }
    const typeBtn = ev.target.closest('[data-type]');
    if (typeBtn) {
      mediaType = typeBtn.dataset.type;
      filtersEl.querySelectorAll('[data-type]').forEach((b) => b.setAttribute('aria-current', b === typeBtn ? 'true' : 'false'));
      updateURLAndFetch();
      return;
    }
    const toggleBtn = ev.target.closest('[data-toggle]');
    if (toggleBtn) {
      const key = toggleBtn.dataset.toggle;
      if (key === 'high') {
        highOnly = !highOnly;
        toggleBtn.setAttribute('aria-pressed', highOnly ? 'true' : 'false');
        toggleBtn.setAttribute('aria-current', highOnly ? 'true' : 'false');
      } else if (key === 'unseen') {
        unseenOnly = !unseenOnly;
        toggleBtn.setAttribute('aria-pressed', unseenOnly ? 'true' : 'false');
        toggleBtn.setAttribute('aria-current', unseenOnly ? 'true' : 'false');
      }
      updateURLAndFetch();
    }
  });

  let timer = null;
  searchInput.addEventListener('input', () => {
    clearTimeout(timer);
    const q = searchInput.value.trim();
    if (!q) { suggestEl.hidden = true; return; }
    timer = setTimeout(async () => {
      try {
        const res = await fetch(`/api/taste/search?q=${encodeURIComponent(q)}`);
        const data = await res.json();
        const items = Array.isArray(data.items) ? data.items : [];
        if (!items.length) {
          suggestEl.innerHTML = '<li><button type="button" disabled>没找到相关影片</button></li>';
          suggestEl.hidden = false;
          return;
        }
        suggestEl.innerHTML = items.map((it) => `<li><button type="button" data-pick-json="${esc(JSON.stringify(it))}">
          ${it.poster ? `<img src="${esc(it.poster)}" alt="">` : ''}
          <span><b>${esc(it.title)}</b><small>${esc([it.year, it.type_name, it.rating ? `★ ${it.rating}` : ''].filter(Boolean).join(' · '))}</small></span>
        </button></li>`).join('');
        suggestEl.hidden = false;
      } catch {}
    }, 180);
  });

  suggestEl.addEventListener('click', (ev) => {
    const btn = ev.target.closest('[data-pick-json]');
    if (!btn) return;
    try {
      const item = JSON.parse(btn.dataset.pickJson);
      const target = !picks[0] ? 0 : !picks[1] ? 1 : activeSlot;
      setPick(target, item);
    } catch {}
  });

  document.addEventListener('click', (ev) => {
    if (!ev.target.closest('.taste-search-wrap')) suggestEl.hidden = true;
  });
}

initTonightDialog();
initTastePage();
