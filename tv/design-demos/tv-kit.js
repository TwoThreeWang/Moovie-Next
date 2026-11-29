/* Moovie TV 设计稿共用：假数据、占位海报、D-Pad 焦点引擎、画布缩放。
   片名和简介都是虚构的；海报和剧照用 SVG 程序生成，接真数据时换成豆瓣图。 */
(function () {
  // [片名, 英文, 年, 类型, 题材, 评分, 底色, 深色, 点缀色, 图形, 简介]
  const RAW = [
    ['雾港', 'HARBOR IN FOG', 2025, '剧集', '悬疑 / 犯罪', 8.7, '#2f5363', '#0b1519', '#c9d6d8', 'horizon', '常年起雾的港口城市，一桩二十年前的沉船旧案被重新翻开，每个证人都在说谎。'],
    ['风筝', 'THE KITE', 2024, '剧集', '谍战 / 历史', 8.9, '#7a2e24', '#1a0b09', '#e9c9a0', 'diag', '潜伏二十八年的情报员，到最后也没能对任何人说出自己是谁。'],
    ['星云', 'NEBULA', 2025, '电影', '科幻', 8.8, '#2a2457', '#08071a', '#9fb4ff', 'rings', '深空观测站收到一段来自四万年前的信号，信号里有她自己的声音。'],
    ['山海', 'MOUNTAINS & SEAS', 2024, '剧集', '奇幻 / 古装', 8.5, '#2f5a47', '#0a1712', '#e6d7a8', 'bars', '少年循着一本残缺的山海图，走过三十六座有名字的山。'],
    ['梦境', 'DREAMLAND', 2024, '电影', '动画 / 家庭', 8.6, '#d67b5c', '#3a1a2b', '#ffe2b8', 'sun', '一只不会做梦的猫，替整座城市的小孩去取回丢失的梦。'],
    ['沉默', 'SILENCE', 2023, '电影', '剧情', 8.4, '#4a4a50', '#111114', '#d8d2c4', 'split', '小镇聋哑教师在法庭上的四十分钟，没有一句台词。'],
    ['极光', 'AURORA', 2025, '电影', '冒险', 8.2, '#1f5a5c', '#06141a', '#8ff0c8', 'wave', '两个陌生人为了看一眼极光，开车穿过了整个冬天。'],
    ['白夜', 'WHITE NIGHT', 2024, '电影', '剧情 / 悬疑', 8.1, '#9aa3ab', '#2b3036', '#f4efe6', 'moon', '北极圈小镇，太阳整整一个月不落下，失踪的人也一个月没被找到。'],
    ['暗线', 'UNDERCURRENT', 2025, '剧集', '悬疑 / 刑侦', 8.4, '#3b3f2a', '#0e0f09', '#d9e06a', 'grid', '一条不在任何地图上的地铁线，每晚十二点零七分发车。'],
    ['栖霞', 'QIXIA', 2025, '剧集', '家庭', 8.3, '#b0603f', '#2a130c', '#f3d2a2', 'sun', '三姐妹回到栖霞山下的老房子，处理母亲留下的一屋子东西。'],
    ['晚佳', 'LATE BLOOM', 2023, '电影', '家庭 / 喜剧', 8.2, '#6b4a6e', '#1a0f1b', '#f2c4d6', 'rings', '七十岁的父亲报名了业余合唱团，全家人都觉得他疯了。'],
    ['远行', 'FAR AWAY', 2023, '电影', '公路', 8.1, '#a08a52', '#231c0c', '#f6e7bd', 'horizon', '一辆旧车，两千公里，一盒没拆封的磁带。'],
    ['红尘', 'MORTAL WORLD', 2023, '剧集', '古装 / 爱情', 8.0, '#8c2d3a', '#1c070b', '#f0b4a8', 'moon', '长安西市一家酒肆，二十年里来来往往的客人。'],
    ['晓声', 'DAWN CHORUS', 2024, '电影', '音乐', 8.0, '#3c5b7a', '#0c1520', '#ffd27a', 'bars', '凌晨四点的录音棚，一支解散十年的乐队重新聚到一起。'],
    ['长夜', 'LONG NIGHT', 2025, '剧集', '刑侦', 7.9, '#24324a', '#070b12', '#ff9b6b', 'diag', '一夜之间，城东三个街区的路灯全部熄灭。'],
    ['云边', 'BY THE CLOUDS', 2024, '电影', '爱情', 7.9, '#7fa3c4', '#1f2d3d', '#ffffff', 'wave', '山顶气象站只剩一个人值守，直到她收到一封寄错的信。'],
    ['海潮', 'TIDE', 2024, '电影', '爱情 / 剧情', 7.8, '#2c6b7d', '#081a20', '#ffe0b0', 'wave', '每年潮水最大的那一天，他都会回到这片海边。'],
    ['柚子', 'POMELO', 2025, '剧集', '喜剧', 7.8, '#e0a43a', '#4a2a08', '#fff3d6', 'sun', '一家开在老小区楼下的水果店，和店里永远吵不完的一家人。'],
    ['秘密', 'THE SECRET', 2023, '电影', '悬疑', 7.7, '#3a2a4a', '#0c0812', '#cfa6ff', 'split', '婚礼前一晚，新郎收到一盘录像带。'],
    ['归零', 'RESET', 2025, '电影', '科幻 / 动作', 7.6, '#3f4a55', '#0b0e11', '#7fe1ff', 'grid', '城市每天凌晨三点重置一次，只有他记得昨天。'],
    ['夜游', 'NIGHT WALK', 2024, '剧集', '都市', 7.5, '#2a2f5a', '#08091a', '#ff7aa8', 'bars', '六个失眠的人，在同一家通宵便利店里认识了彼此。'],
    ['流星', 'METEOR', 2025, '剧集', '青春', 7.4, '#4b3d8a', '#0f0b22', '#ffe680', 'diag', '高三那年夏天，天文社只剩下了三个人。'],
    ['冰封', 'FROZEN LINE', 2024, '电影', '灾难', 7.3, '#8fb2c6', '#1b2a35', '#ffffff', 'split', '寒潮切断了铁路，一列火车被困在无人区七天。'],
    ['天机', 'HEAVEN\'S CODE', 2025, '电影', '动作', 7.2, '#5a3a1f', '#140c05', '#ffb84d', 'rings', '一枚丢失的铜钱，牵出一个延续三百年的赌局。']
  ];
  const F = {};
  RAW.forEach((r, i) => {
    F[r[0]] = { i, t: r[0], en: r[1], y: r[2], type: r[3], genre: r[4], score: r[5].toFixed(1), c1: r[6], c2: r[7], c3: r[8], motif: r[9], sum: r[10] };
  });

  // 继续观看：片名、看到哪、还剩多少、进度
  const CONTINUE = [
    { t: '雾港', ep: '第 2 季 · 第 5 集', left: '剩 18 分钟', p: 62 },
    { t: '风筝', ep: '第 31 集', left: '剩 9 分钟', p: 79 },
    { t: '星云', ep: '电影', left: '剩 47 分钟', p: 38 },
    { t: '山海', ep: '第 1 季 · 第 8 集', left: '剩 33 分钟', p: 25 },
    { t: '柚子', ep: '第 12 集', left: '剩 21 分钟', p: 51 }
  ];
  // 剧集的分季分集：eps 总集数，aired 已播出，done 看完的集，cur 看到哪一集，p 当前集进度，next 下一集播出日
  const EPISODES = {
    '雾港': [{ n: 1, eps: 10, aired: 10, done: 10 }, { n: 2, eps: 12, aired: 9, done: 4, cur: 5, p: 62, next: '12 月 2 日' }],
    '风筝': [{ n: 1, eps: 46, aired: 46, done: 30, cur: 31, p: 79 }],
    '山海': [{ n: 1, eps: 24, aired: 9, done: 7, cur: 8, p: 25, next: '12 月 1 日' }],
    '柚子': [{ n: 1, eps: 30, aired: 30, done: 11, cur: 12, p: 51 }]
  };
  const MOVIE_RANK = ['星云', '梦境', '沉默', '极光', '白夜', '晚佳', '远行', '晓声', '云边', '海潮'];
  const TV_RANK = ['风筝', '雾港', '山海', '暗线', '栖霞', '红尘', '长夜', '柚子', '夜游', '流星'];
  const LISTS = [
    { name: '雨天适合看的悬疑', n: 12, films: ['雾港', '暗线', '秘密', '白夜'] },
    { name: '一个人的周末长片', n: 9, films: ['远行', '沉默', '晓声', '云边'] },
    { name: '全家能一起看的', n: 15, films: ['梦境', '晚佳', '柚子', '栖霞'] },
    { name: '冷的地方，暖的人', n: 8, films: ['极光', '冰封', '白夜', '海潮'] },
    { name: '抬头看星星', n: 7, films: ['星云', '流星', '归零', '天机'] }
  ];

  // ---------- 占位海报 / 剧照 ----------
  function motif(f, W, H, big) {
    const a = f.c3, k = big ? 1 : 1;
    switch (f.motif) {
      case 'sun': return `<circle cx="${W * .5}" cy="${H * .42}" r="${W * .27}" fill="${a}" opacity=".9"/><rect x="0" y="${H * .55}" width="${W}" height="${H * .45}" fill="${f.c2}" opacity=".85"/>`;
      case 'horizon': {
        let s = `<rect x="0" y="${H * .5}" width="${W}" height="${H * .5}" fill="${f.c2}" opacity=".6"/>`;
        for (let j = 0; j < 9; j++) s += `<rect x="0" y="${H * .5 + j * j * H * .006}" width="${W}" height="${1.5 + j * .4}" fill="${a}" opacity="${.55 - j * .05}"/>`;
        return s + `<circle cx="${W * .72}" cy="${H * .36}" r="${W * .07}" fill="${a}" opacity=".7"/>`;
      }
      case 'rings': { let s = ''; for (let j = 1; j < 8; j++) s += `<circle cx="${W * .5}" cy="${H * .4}" r="${j * W * .07}" fill="none" stroke="${a}" stroke-width="${W * .006}" opacity="${1 - j * .12}"/>`; return s + `<circle cx="${W * .5}" cy="${H * .4}" r="${W * .04}" fill="${a}"/>`; }
      case 'bars': { let s = ''; const n = 9; for (let j = 0; j < n; j++) { const h = H * (.18 + .5 * Math.abs(Math.sin(j * 1.7 + f.i))); s += `<rect x="${j * W / n + W * .012}" y="${H * .72 - h}" width="${W / n - W * .024}" height="${h}" fill="${a}" opacity="${.35 + .07 * (j % 4)}"/>`; } return s; }
      case 'split': return `<polygon points="0,${H * .62} ${W},${H * .3} ${W},${H} 0,${H}" fill="${f.c2}" opacity=".9"/><rect x="${W * .2}" y="${H * .12}" width="${W * .012}" height="${H * .44}" fill="${a}"/>`;
      case 'moon': return `<circle cx="${W * .56}" cy="${H * .34}" r="${W * .22}" fill="${a}" opacity=".92"/><circle cx="${W * .66}" cy="${H * .29}" r="${W * .2}" fill="${f.c1}"/>`;
      case 'grid': { let s = ''; for (let x = 0; x < 7; x++) for (let y = 0; y < 9; y++) s += `<circle cx="${W * (.14 + x * .12)}" cy="${H * (.08 + y * .075)}" r="${W * ((x + y) % 5 === 0 ? .022 : .008)}" fill="${a}" opacity="${(x + y) % 5 === 0 ? 1 : .45}"/>`; return s; }
      case 'diag': { let s = ''; for (let j = -6; j < 12; j++) s += `<rect x="${j * W * .11}" y="-${H * .2}" width="${W * .018}" height="${H * 1.6}" fill="${a}" opacity="${j === 3 ? .95 : .18}" transform="rotate(28 ${W / 2} ${H / 2})"/>`; return s; }
      case 'wave': { let s = ''; for (let j = 0; j < 7; j++) { const y = H * (.38 + j * .07); s += `<path d="M0 ${y} C ${W * .3} ${y - H * .08}, ${W * .6} ${y + H * .08}, ${W} ${y - H * .02}" fill="none" stroke="${a}" stroke-width="${W * .008}" opacity="${.9 - j * .11}"/>`; } return s; }
    }
    return '';
  }
  function grad(id, f, dir) {
    return `<defs><linearGradient id="${id}" x1="0" y1="0" x2="${dir ? 1 : 0}" y2="1"><stop offset="0" stop-color="${f.c1}"/><stop offset="1" stop-color="${f.c2}"/></linearGradient></defs>`;
  }
  let uid = 0;
  // 竖版海报 2:3，带片名（真海报都有片名）
  function poster(t) {
    const f = F[t], W = 200, H = 300, id = 'p' + (uid++);
    const lum = h => { const n = parseInt(h.slice(1), 16); return (.299 * (n >> 16) + .587 * (n >> 8 & 255) + .114 * (n & 255)) / 255; };
    const light = lum(f.c2) > .5;
    const ink = light ? '#141418' : '#fff';
    return `<svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="xMidYMid slice">${grad(id, f)}<rect width="${W}" height="${H}" fill="url(#${id})"/>${motif(f, W, H)}
      <text x="16" y="${H - 40}" fill="${ink}" font-size="46" font-weight="800" letter-spacing="2" font-family="Noto Sans SC, PingFang SC, sans-serif">${f.t}</text>
      <text x="17" y="${H - 18}" fill="${ink}" opacity=".7" font-size="10" letter-spacing="2.5" font-family="Helvetica, Arial, sans-serif">${f.en}</text></svg>`;
  }
  // 横版剧照 16:9，没有字
  function still(t, seed) {
    const f = Object.assign({}, F[t]), W = 320, H = 180, id = 's' + (uid++);
    if (seed) f.i += seed * 3;
    const x = seed ? 60 : 130;
    return `<svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="xMidYMid slice">${grad(id, f, 1)}<rect width="${W}" height="${H}" fill="url(#${id})"/><g transform="translate(${x} -20) scale(1 .75)">${motif(f, 200, 300, 1)}</g></svg>`;
  }

  // ---------- D-Pad 焦点引擎 ----------
  // 规则：只在 [data-f] 之间移动；进入一个 [data-row] 时先回到这一行上次停留的位置（焦点归位）。
  let cur = null, onFocus = () => {}, onOk = () => {}, onBack = null, onLongOk = null, onKey = null;
  const vis = el => { const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0 && !el.closest('[hidden]'); };
  function focus(el, silent) {
    if (!el) return;
    if (cur) cur.classList.remove('is-f');
    cur = el; el.classList.add('is-f');
    const row = el.closest('[data-row]'); if (row) row._last = el;
    const zone = el.closest('[data-zone]'); if (zone) zone._last = el;
    keepInView(el);
    if (!silent) onFocus(el);
  }
  function keepInView(el) {
    // 横向轨道：焦点停在轨道左侧的锚点位置，内容移动（RecyclerView 的做法）
    const tr = el.closest('[data-track]');
    if (tr) {
      const item = [...tr.children].find(c => c === el || c.contains(el));
      const anchor = +tr.dataset.track || 0;
      const last = tr.lastElementChild; // 末尾留出和开头一样的边距，最后一张卡不贴边
      const max = Math.max(0, last.offsetLeft + last.offsetWidth + anchor - tr.parentElement.clientWidth);
      const x = Math.min(max, Math.max(0, item.offsetLeft - anchor));
      tr.style.transform = `translateX(${-x}px)`;
    }
    const vt = el.closest('[data-vtrack]');
    if (vt) {
      const row = [...vt.children].find(c => c.contains(el));
      const anchor = +vt.dataset.vtrack || 0;
      const y = Math.max(0, row.offsetTop - anchor);
      vt.style.transform = `translateY(${-y}px)`;
    }
  }
  function move(dir) {
    if (!cur) return;
    // 连按时轨道还在动画中：先让它们直接到位再量位置，否则会量到半路的坐标
    const tracks = document.querySelectorAll('[data-track], [data-vtrack]');
    tracks.forEach(t => t.style.transition = 'none'); void document.body.offsetHeight;
    const r = cur.getBoundingClientRect();
    const cx = r.left + r.width / 2, cy = r.top + r.height / 2;
    let best = null, bestS = Infinity;
    // 弹窗打开时，焦点只在弹窗里移动
    const scope = [...document.querySelectorAll('[data-modal]')].find(m => !m.hidden) || document;
    scope.querySelectorAll('[data-f]').forEach(el => {
      if (el === cur || !vis(el)) return;
      const b = el.getBoundingClientRect();
      const bx = b.left + b.width / 2, by = b.top + b.height / 2;
      let main, cross;
      if (dir === 'left') { if (b.right > r.left + 2 && bx >= cx) return; main = r.left - b.right; cross = Math.abs(by - cy); }
      if (dir === 'right') { if (b.left < r.right - 2 && bx <= cx) return; main = b.left - r.right; cross = Math.abs(by - cy); }
      if (dir === 'up') { if (b.bottom > r.top + 2 && by >= cy) return; main = r.top - b.bottom; cross = Math.abs(bx - cx); }
      if (dir === 'down') { if (b.top < r.bottom - 2 && by <= cy) return; main = b.top - r.bottom; cross = Math.abs(bx - cx); }
      if ((dir === 'left' || dir === 'right') && cur.closest('[data-row]') && el.closest('[data-row]') !== cur.closest('[data-row]') && cur.closest('[data-row]').contains(cur)) {
        // 行内左右移动不跳到别的行
        cross += 4000;
      }
      const s = Math.max(0, main) + cross * 2.2;
      if (s < bestS) { bestS = s; best = el; }
    });
    tracks.forEach(t => t.style.transition = ''); void document.body.offsetHeight;
    if (!best) return;
    const row = best.closest('[data-row]');
    if ((dir === 'up' || dir === 'down') && row && row !== cur.closest('[data-row]') && row._last && vis(row._last)) best = row._last;
    // 跨区域（比如从左侧导航回到内容区）时回到离开前的那一项
    const zone = best.closest('[data-zone]');
    if (zone && !zone.contains(cur) && zone._last && vis(zone._last)) best = zone._last;
    focus(best);
  }
  function toast(msg) {
    let t = document.querySelector('.toast');
    if (!t) { t = document.createElement('div'); t.className = 'toast'; document.querySelector('.tv').appendChild(t); }
    t.textContent = msg; t.classList.add('on');
    clearTimeout(t._h); t._h = setTimeout(() => t.classList.remove('on'), 1600);
  }
  // OK 在松开时触发；按住超过 600ms 算长按（原生端：onKeyDown 里 startTracking，onKeyLongPress 里处理）
  let okTimer = 0, okLong = false, okDown = false;
  document.addEventListener('keydown', e => {
    if (onKey && onKey(e) === true) { e.preventDefault(); return; }
    const map = { ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down' };
    if (map[e.key]) { e.preventDefault(); move(map[e.key]); }
    else if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      if (e.repeat || okDown) return;
      okDown = true; okLong = false;
      if (onLongOk) okTimer = setTimeout(() => { if (onLongOk(cur) === true) okLong = true; }, 600);
    }
    else if (e.key === 'Escape' || e.key === 'Backspace') { e.preventDefault(); if (onBack) return onBack(cur); toast('返回：焦点回到顶栏，再按一次退出'); const n = document.querySelector('[data-home]'); if (n) focus(n); }
  });
  document.addEventListener('keyup', e => {
    if (e.key !== 'Enter' && e.key !== ' ') return;
    clearTimeout(okTimer);
    if (okDown && !okLong) onOk(cur);
    okDown = false;
  });
  // 演示用：鼠标右键 = 长按 OK
  document.addEventListener('contextmenu', e => { const el = e.target.closest('[data-f]'); if (el && onLongOk) { e.preventDefault(); focus(el); onLongOk(el); } });
  document.addEventListener('click', e => { const el = e.target.closest('[data-f]'); if (el) { if (el === cur) onOk(el); else focus(el); } });

  // ---------- 画布缩放、时钟 ----------
  function fit() { const k = Math.min(innerWidth / 1920, innerHeight / 1080); document.querySelectorAll('.tv').forEach(t => t.style.setProperty('--k', k)); }
  addEventListener('resize', fit);
  function clock() { const d = new Date(); document.querySelectorAll('.clock').forEach(c => c.textContent = String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0')); }
  setInterval(clock, 20000);

  window.TV = {
    F, CONTINUE, MOVIE_RANK, TV_RANK, LISTS, poster, still, focus, toast,
    get cur() { return cur; },
    EPISODES, move, fit,
    q: name => new URLSearchParams(location.search).get(name),
    store(k, v) { try { if (v === undefined) return JSON.parse(sessionStorage.getItem('tv.' + k)); sessionStorage.setItem('tv.' + k, JSON.stringify(v)); } catch (e) { return null; } },
    start(opts) {
      onFocus = opts.onFocus || onFocus; onOk = opts.onOk || onOk; onBack = opts.onBack || null; onLongOk = opts.onLongOk || null; onKey = opts.onKey || null;
      fit(); clock();
      const first = typeof opts.first === 'string' ? document.querySelector(opts.first) : opts.first;
      focus(first, false);
    }
  };
})();
