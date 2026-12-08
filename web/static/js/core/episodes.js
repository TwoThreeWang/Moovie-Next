// 选集很多（几百集的动漫）时折叠：只显示前两集、最后两集、当前集前后两集，中间用省略号，
// 下面一个"展开全部"按钮。展开后超过 100 集（上千集的长篇动画）按每 100 集分段，上面一排"1–100""101–200"切换。
// 重复调用是安全的（播放页查到新的源后会重新调用）。
// 综艺按期分行显示（见 renderIssueGrid），一行一期，超过 12 期就折叠。
import { groupIssues, partName } from '../lib/issue.js';

const LIMIT = 30, ISSUE_LIMIT = 12, RANGE = 100;

/** 算出折叠时要显示哪些位置。纯函数，方便测试。 */
export function visibleIndexes(total, current) {
  const keep = new Set();
  for (let i = 0; i < total; i++) {
    if (i < 2 || i >= total - 2 || (current >= 0 && Math.abs(i - current) <= 2)) keep.add(i);
  }
  return keep;
}

/** 展开后分段：每段在列表里的 [开始, 结束)。纯函数。 */
export function episodeRanges(total, size = RANGE) {
  const ranges = [];
  for (let start = 0; start < total; start += size) ranges.push([start, Math.min(total, start + size)]);
  return ranges;
}

export function collapseEpisodes(grid) {
  if (!grid) return;
  const items = [...grid.children].filter((el) => !el.classList.contains('episode-gap'));
  for (const gap of grid.querySelectorAll('.episode-gap')) gap.remove();
  let toggle = grid.nextElementSibling?.classList.contains('episodes-toggle') ? grid.nextElementSibling : null;
  const tabs = grid.previousElementSibling?.classList.contains('ep-ranges') ? grid.previousElementSibling : null;
  const rows = grid.classList.contains('ep-issues');
  if (items.length <= (rows ? ISSUE_LIMIT : LIMIT)) {
    items.forEach((item) => { item.hidden = false; });
    toggle?.remove();
    tabs?.remove();
    return;
  }
  const current = items.findIndex((item) => item.getAttribute('aria-current') === 'true' || item.querySelector('[aria-current="true"]'));
  const expanded = grid.dataset.expanded === '1';
  if (expanded && !rows && items.length > RANGE) {
    showRange(grid, items, current, tabs);
  } else {
    tabs?.remove();
    const keep = visibleIndexes(items.length, current);
    let last = -1;
    items.forEach((item, index) => {
      const visible = expanded || keep.has(index);
      item.hidden = !visible;
      if (!expanded && visible && last >= 0 && index - last > 1) {
        const gap = document.createElement('span');
        gap.className = 'episode-gap';
        gap.textContent = '…';
        gap.setAttribute('aria-hidden', 'true');
        grid.insertBefore(gap, item);
      }
      if (visible) last = index;
    });
  }
  if (!toggle) {
    toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'episodes-toggle';
    toggle.addEventListener('click', () => {
      grid.dataset.expanded = grid.dataset.expanded === '1' ? '0' : '1';
      delete grid.dataset.range; // 再展开时回到当前集所在的那一段
      collapseEpisodes(grid);
    });
    grid.after(toggle);
  }
  toggle.textContent = expanded ? '收起选集' : `展开全部 ${items.length} ${rows ? '期' : '集'}`;
  toggle.setAttribute('aria-expanded', String(expanded));
}

/** 展开后的分段：只显示一段（默认是当前集所在的那段），上面一排按钮换段。 */
function showRange(grid, items, current, tabs) {
  const ranges = episodeRanges(items.length);
  let page = grid.dataset.range == null ? -1 : +grid.dataset.range;
  if (!(page >= 0 && page < ranges.length)) page = current >= 0 ? Math.floor(current / RANGE) : 0;
  items.forEach((item, index) => { item.hidden = Math.floor(index / RANGE) !== page; });
  const bar = tabs ?? document.createElement('div');
  bar.className = 'ep-ranges';
  bar.replaceChildren(...ranges.map(([start, end], index) => {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = `${items[start].textContent}–${items[end - 1].textContent}`;
    button.setAttribute('aria-pressed', String(index === page));
    button.addEventListener('click', () => {
      grid.dataset.range = String(index);
      collapseEpisodes(grid);
    });
    return button;
  }));
  if (!tabs) grid.before(bar);
  // 选中的那段横向滚进来（只滚这一排，不带着整页跳）
  const active = bar.children[page];
  if (active && bar.scrollWidth > bar.clientWidth) bar.scrollLeft = Math.max(0, active.offsetLeft - bar.firstElementChild.offsetLeft - 24);
}

/** 源里有、选集里还点不了的集号（没列出来的，和列出来但标着"即将更新"的），升序不重复。纯函数。 */
export function episodesToAdd(playable, found) {
  const listed = new Set(playable);
  return [...new Set(found)].filter((n) => Number.isInteger(n) && n > 0 && !listed.has(n)).sort((a, b) => a - b);
}

/**
 * 普通剧集的选集以源里实际有的集为准：服务器按作品资料列出"第 1–61 集"（资料没有集数时一集都不列），
 * 资料比源里少时，补上源里有、资料里没有的集，保证源里的每一集都能选到、能播。
 * 资料里已有的集原样保留（标题、看过、当前集）；资料里标着"即将更新"、源里已经有了的，换成能点的链接。
 * found 是源里有的集号，make(number) 生成一集的链接（带 data-ep）。返回补了几集，没有要补的就什么都不动。
 */
export function fillEpisodeGrid(grid, found, make) {
  if (!grid) return 0;
  const listed = new Map(), playable = [];
  for (const el of grid.querySelectorAll(':scope > [data-ep]')) {
    listed.set(+el.dataset.ep, el);
    if (el.tagName === 'A') playable.push(+el.dataset.ep);
  }
  const add = episodesToAdd(playable, found);
  if (!add.length) return 0;
  for (const number of add) listed.set(number, make(number));
  grid.replaceChildren(...[...listed].sort((a, b) => a[0] - b[0]).map(([, el]) => el));
  return add.length;
}

/** 源里比作品资料新（状态写着"全 61 集"，源里已经到第 1180 集）：状态改成"更新至第 N 集"。 */
export function sourceStatus(text, latest, unit = '集') {
  // 取"集 / 期"前面的那个数，前面带着季数、年份之类的别的数字也不会认错
  const known = +(/(\d+)\s*[集期]/.exec(text ?? '')?.[1] ?? 0);
  return latest > known ? `更新至第 ${latest} ${unit}` : text;
}

/**
 * 综艺的选集：按期分行，每行是这一期的各段（上、下、加更……）。每一期都只有一段整期时，像剧集一样排成一排数字。
 * codes 是源里有的集号（见 lib/issue.js），href(code) 生成链接，seen 是看完了的集号。
 */
export function renderIssueGrid(grid, codes, { href, current, seen = new Set() }) {
  const link = (code, text) => {
    const a = document.createElement('a');
    a.href = href(code);
    a.dataset.ep = String(code);
    a.dataset.noPrerender = '';
    a.textContent = text;
    if (seen.has(code)) a.dataset.seen = '';
    if (code === current) a.setAttribute('aria-current', 'true');
    return a;
  };
  const { list, flat } = groupIssues(codes);
  grid.classList.toggle('ep-issues', !flat);
  if (flat) {
    grid.replaceChildren(...list.map(({ issue, parts }) => link(parts[0], issue === 0 ? '先导' : String(issue))));
  } else {
    grid.replaceChildren(...list.map(({ issue, parts }) => {
      const row = document.createElement('div');
      row.className = 'ep-issue';
      const name = document.createElement('span');
      name.className = 'ep-issue-no';
      name.textContent = issue === 0 ? '先导片' : `第 ${issue} 期`;
      const cells = document.createElement('div');
      cells.className = 'ep-parts';
      cells.append(...parts.map((code) => link(code, partName(code))));
      row.append(name, cells);
      return row;
    }));
  }
  collapseEpisodes(grid);
}
