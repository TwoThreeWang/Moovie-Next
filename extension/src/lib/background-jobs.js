// 几件定期做的小事：检查新版本、追剧更新提醒、把影牛上的标记写回豆瓣（实验功能）。

import { api, resolve } from "./api.js";
import { doubanAccount, writeInterest, Throttled } from "./douban.js";
import { compareVersions, getSettings, getState, setState } from "./settings.js";

// ---------- 新版本 ----------

// 同一个新版本最多提醒几次、隔多久再提醒：系统通知一闪而过，很容易错过。
const REMIND_TIMES = 3;
const REMIND_EVERY = 3 * 24 * 60 * 60 * 1000;

// remindState 读上次提醒到哪儿了。1.0.0 只记了版本号（字符串），当作已经提醒过一次。
export function remindState(saved, version, now) {
  if (typeof saved === "string") return saved === version ? { version, count: 1, at: now } : { version, count: 0, at: 0 };
  if (!saved || saved.version !== version) return { version, count: 0, at: 0 };
  return saved;
}

// shouldRemind 判断这次要不要再提醒。
export function shouldRemind(remind, now) {
  return remind.count < REMIND_TIMES && now - remind.at >= REMIND_EVERY;
}

// checkUpdate 问影牛最新的插件版本。有新版本时图标上显示"新"，并发系统通知：
// 同一个版本隔 3 天再提醒，最多 3 次。影牛网站上也会在页面右下角提醒（网站读 <html data-moovie-ext>）。
export async function checkUpdate() {
  const reply = await api("/api/ext/version", { token: "" });
  const info = { ...reply, page: resolve(reply.page), download: resolve(reply.download) };
  const current = chrome.runtime.getManifest().version;
  const newer = compareVersions(info.version, current) > 0;
  const now = Date.now();
  await setState("update", newer ? { ...info, checkedAt: now } : null);
  await setState("updateCheckedAt", now);
  if (newer) {
    let remind = remindState(await getState("updateNotified", null), info.version, now);
    if (shouldRemind(remind, now)) {
      const what = Array.isArray(info.notes) && info.notes.length ? `更新了：${info.notes[0]}。` : "";
      await notify(`update-${info.version}`, `影牛插件有新版本 ${info.version}`, `你在用 ${current}。${what}点这里看怎么更新。`, `${info.page}#update`);
      remind = { version: info.version, count: remind.count + 1, at: now };
    }
    // 每次都存下来：1.0.0 记的是字符串，换算出的"上次提醒时间"不存的话，下次检查又会从现在算起，永远等不到 3 天
    await setState("updateNotified", remind);
  }
  await refreshBadge();
  return { current, ...info, newer };
}

// refreshBadge 更新图标上的小字：有新版本显示红底的"新"（点开弹窗顶部有更新说明），连接失效显示"!"。
export async function refreshBadge() {
  const update = await getState("update", null);
  const token = await getState("token", "");
  const lost = await getState("connectionLost", false);
  let text = "";
  let color = "#e5484d";
  if (update) text = "新";
  else if (!token || lost) {
    text = "!";
    color = "#d04040";
  }
  await chrome.action.setBadgeText({ text });
  if (text) await chrome.action.setBadgeBackgroundColor({ color });
}

// ---------- 通知 ----------

export async function notify(id, title, message, url) {
  const links = await getState("notifyLinks", {});
  if (url) {
    links[id] = url;
    const keys = Object.keys(links);
    for (const key of keys.slice(0, Math.max(0, keys.length - 50))) delete links[key];
    await setState("notifyLinks", links);
  }
  await chrome.notifications.create(id, { type: "basic", iconUrl: "icons/icon-128.png", title, message, priority: 0 });
}

// ---------- 追剧更新 ----------

// checkAiring 和上次看到的比，追的剧最新一集变大了就提醒。第一次只记下来，不提醒。
export async function checkAiring() {
  const settings = await getSettings();
  if (!settings.airing || !(await getState("token", ""))) return;
  const { items } = await api("/api/ext/airing");
  const seen = await getState("airingSeen", null);
  const next = {};
  for (const item of items) {
    next[item.media_id] = item.latest;
    const before = seen ? seen[item.media_id] : undefined;
    if (before !== undefined && item.latest > before) {
      await notify(`airing-${item.media_id}-${item.latest}`, `《${item.title}》更新了`, `已经更新到第 ${item.latest} ${item.unit}`, resolve(item.url));
    }
  }
  await setState("airingSeen", next);
  await setState("airingCheckedAt", Date.now());
}

// ---------- 写回豆瓣 ----------

// runWriteBack 把你在影牛上新做的标记写到豆瓣。第一次打开这个功能时只记下位置，以前的标记不写回去。
// 只写"想看"和"看过"（带评分），不写短评，也不会在豆瓣上删除标记。
export async function runWriteBack() {
  const settings = await getSettings();
  if (!settings.writeBack || !(await getState("token", ""))) return;
  const account = await doubanAccount();
  if (!account) return;
  const cursor = await getState("outboxCursor", 0);
  const data = await api(`/api/ext/outbox?after=${cursor}`);
  if (!cursor) {
    await setState("outboxCursor", Math.max(data.cursor, 1));
    return;
  }
  const log = await getState("writeBack", { written: 0, error: "", at: 0 });
  for (const item of data.items) {
    try {
      await writeInterest(account, item.douban_id, item.status, item.rating);
      log.written++;
      log.error = "";
    } catch (error) {
      log.error = error.message;
      log.at = Date.now();
      await setState("writeBack", log);
      if (error instanceof Throttled) return;
      return; // 写失败多半是豆瓣接口变了或者登录过期，停下来，下次从这一条接着试
    }
    await setState("outboxCursor", item.id);
  }
  log.at = Date.now();
  await setState("writeBack", log);
}
