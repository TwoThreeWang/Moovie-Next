// 插件里不依赖浏览器的逻辑：node --test extension/test/
import { test } from "node:test";
import assert from "node:assert/strict";

// 假的 chrome.storage：douban.js、settings.js 只在函数里用到它
const store = {};
const notifications = [];
globalThis.chrome = {
  runtime: { getManifest: () => ({ version: "1.0.1" }) },
  notifications: { async create(id, options) { notifications.push(options.title); } },
  action: { async setBadgeText() {}, async setBadgeBackgroundColor() {} },
  storage: {
    local: {
      async get(key) {
        return typeof key === "string" ? { [key]: store[key] } : Object.fromEntries(key.map((k) => [k, store[k]]));
      },
      async set(values) {
        Object.assign(store, values);
      },
    },
  },
};

const { compareVersions } = await import("../src/lib/settings.js");
const { toCSV } = await import("../src/lib/csv.js");
const douban = await import("../src/lib/douban.js");
const jobs = await import("../src/lib/background-jobs.js");
const tasks = await import("../src/lib/tasks.js");
const { ApiError } = await import("../src/lib/api.js");

test("版本号按数字比较", () => {
  assert.ok(compareVersions("1.10.0", "1.9.3") > 0);
  assert.ok(compareVersions("1.0", "1.0.1") < 0);
  assert.equal(compareVersions("2.0.0", "2.0"), 0);
});

test("CSV 带 BOM、转义引号和换行、防公式", () => {
  const csv = toCSV([{ status: "看过", title: '片名,"带引号"', comment: "第一行\n第二行", rating: 5, tags: "=HYPERLINK()" }]);
  assert.ok(csv.startsWith("﻿状态,片名"));
  assert.ok(csv.includes('"片名,""带引号"""'));
  assert.ok(csv.includes('"第一行\n第二行"'));
  assert.ok(csv.includes("'=HYPERLINK()"));
});

function reply(status, body, { url = "https://m.douban.com/x", type = "application/json" } = {}) {
  const response = { status, ok: status >= 200 && status < 300, url, headers: { get: () => type }, json: async () => body, text: async () => JSON.stringify(body) };
  response.clone = () => response;
  return response;
}

// settle 拨快假时钟直到请求做完。各个测试共用同一条通道的节奏（下一次最早什么时候能发），前面发得越多后面要等得越久，
// 偶尔还会多歇一会儿，所以拨到做完为止，不拨固定的次数。
async function settle(t, pending) {
  let done = false;
  pending.then(() => { done = true; }, () => { done = true; });
  for (let i = 0; i < 500 && !done; i++) {
    await Promise.resolve();
    t.mock.timers.tick(20000);
    await new Promise((resolve) => setImmediate(resolve));
  }
  return pending;
}

test("要登录才能看的条目只跳过，不算限流；短时间里 5 个不同条目都这样才歇半小时", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  store.doubanPause = {};
  globalThis.fetch = async () => reply(403, { msg: "need_permission", code: 1000 });
  const errors = [];
  for (const id of ["36000021", "36000022", "36000023", "36000024"]) {
    errors.push(await settle(t, douban.fetchSubject(id, "movie").catch((error) => error)));
  }
  assert.ok(errors.every((error) => error instanceof douban.Restricted), "前 4 个只是跳过");
  assert.equal(await douban.pausedUntil("anon"), 0, "没有暂停匿名通道");
  const fifth = await settle(t, douban.fetchSubject("36000025", "movie").catch((error) => error));
  assert.ok(fifth instanceof douban.Throttled, "第 5 个不同条目就歇一会儿");
  const until = await douban.pausedUntil("anon");
  assert.ok(until > Date.now() + 25 * 60 * 1000 && until < Date.now() + 35 * 60 * 1000, "歇半小时，不是 6 小时");
  store.doubanPause = {};
});

test("要登录的条目记在 storage 里：后台被浏览器停掉再醒来，接着数", async () => {
  store.doubanPause = {};
  store.permissionRefusals = {};
  for (const id of ["36000051", "36000052"]) await assert.rejects(douban.permissionRefused(id), douban.Restricted);
  assert.deepEqual(Object.keys(store.permissionRefusals).sort(), ["36000051", "36000052"]);
  store.permissionRefusals = { ...store.permissionRefusals, 36000053: Date.now(), 36000054: Date.now() }; // 上一批记下的
  await assert.rejects(douban.permissionRefused("36000055"), douban.Throttled, "跨批次凑够 5 个就歇");
  assert.deepEqual(store.permissionRefusals, {});
  store.doubanPause = {};
});

test("同一个条目反复要登录只算一个，过了 15 分钟的不算", async () => {
  store.doubanPause = {};
  const start = Date.now();
  for (let i = 0; i < 6; i++) await assert.rejects(douban.permissionRefused("36000031", start + i), douban.Restricted);
  for (const id of ["36000032", "36000033", "36000034"]) await assert.rejects(douban.permissionRefused(id, start), douban.Restricted);
  // 已经记了 4 个不同条目；再过 20 分钟来第 5 个时，前面 4 个都出了 15 分钟的窗口，凑不够 5 个
  await assert.rejects(douban.permissionRefused("36000035", start + 20 * 60 * 1000), douban.Restricted);
  assert.equal(await douban.pausedUntil("anon"), 0);
});

test("详情先试电影接口，没有再试剧集接口；不带 Cookie", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const calls = [];
  globalThis.fetch = async (url, options) => {
    calls.push([url, options.credentials]);
    return url.includes("/movie/") ? reply(404, {}) : reply(200, { id: "36000001", title: "雾港" });
  };
  const result = await settle(t, douban.fetchSubject("36000001", "movie"));
  assert.equal(result.kind, "tv");
  assert.equal(calls.length, 2);
  assert.ok(calls.every(([, credentials]) => credentials === "omit"));
});

test("接连几个条目被拒绝就暂停这条通道", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  globalThis.fetch = async () => reply(403, {});
  const errors = [];
  for (const id of ["36000011", "36000012", "36000013"]) {
    errors.push(await settle(t, douban.fetchSubject(id, "movie").catch((error) => error)));
  }
  assert.ok(!(errors[0] instanceof douban.Throttled), "单个条目被拒绝不算限流");
  assert.ok(errors[2] instanceof douban.Throttled, "第三个不同的条目被拒绝就算限流");
  assert.ok((await douban.pausedUntil("anon")) > Date.now());
  await assert.rejects(douban.fetchSubject("36000014", "movie"), douban.Throttled, "暂停期间直接失败，不再请求豆瓣");
});

test("新版本提醒：同一个版本隔 3 天再提醒，最多 3 次；1.0.0 记的字符串算提醒过一次", () => {
  const now = Date.now(), day = 24 * 60 * 60 * 1000;
  assert.ok(jobs.shouldRemind(jobs.remindState(null, "1.0.1", now), now), "第一次发现就提醒");
  const legacy = jobs.remindState("1.0.1", "1.0.1", now);
  assert.equal(legacy.count, 1);
  assert.ok(!jobs.shouldRemind(legacy, now + day), "旧版刚提醒过，1 天后不再提醒");
  assert.ok(jobs.shouldRemind(legacy, now + 3 * day), "3 天后再提醒");
  assert.ok(jobs.shouldRemind(jobs.remindState("1.0.0", "1.0.1", now), now), "提醒过的是更早的版本：新版本照样提醒");
  assert.ok(!jobs.shouldRemind({ version: "1.0.1", count: 3, at: 0 }, now), "最多 3 次");
  assert.ok(jobs.shouldRemind(jobs.remindState({ version: "1.0.1", count: 3, at: 0 }, "1.0.2", now), now), "又出了新版本，重新计数");
});

test("一批做完把豆瓣那边的情况报给影牛：没有、要登录、出错各几部；影牛自己拒绝的不报", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  Object.assign(store, { token: "mvx_test", doubanPause: {}, tasks: undefined, settings: undefined });
  const reports = [];
  const uploads = [];
  globalThis.fetch = async (url, options = {}) => {
    if (url.includes("/api/ext/tasks/report")) {
      reports.push(JSON.parse(options.body));
      assert.equal(options.headers["X-Moovie-Version"], "1.0.1", "带上插件版本");
      return reply(200, { ok: true });
    }
    if (url.includes("/api/ext/tasks")) {
      return reply(200, { tasks: [
        { douban_id: "36000041", type: "movie" }, { douban_id: "36000042", type: "movie" },
        { douban_id: "36000043", type: "movie" }, { douban_id: "36000044", type: "movie" }, { douban_id: "36000045", type: "movie" },
      ] });
    }
    if (url.includes("/api/ext/douban/subject")) {
      const id = JSON.parse(options.body).douban_id;
      uploads.push(id);
      return id === "36000045" ? reply(409, { error: "对不上" }) : reply(200, { applied: true });
    }
    if (url.includes("36000041")) return reply(404, {});
    if (url.includes("36000042")) return reply(403, { msg: "need_permission", code: 1000 });
    if (url.includes("36000043")) return reply(500, {});
    const id = /\/(\d+)\?/.exec(url)[1];
    return reply(200, { id, title: "片名" + id });
  };
  await settle(t, tasks.runTasks());
  assert.deepEqual(uploads, ["36000044", "36000045"], "取到的才交");
  assert.deepEqual(reports, [{ not_found: 1, restricted: 1, failed: 1, throttled: false, permission_paused: false }]);
  store.doubanPause = {};
});

test("被限流、要登录太多歇一会儿都停下这一批，分开报；影牛网络断了也停下", () => {
  const report = tasks.newReport();
  assert.equal(tasks.noteFailure(report, new douban.Throttled("anon", Date.now(), "permission")), "stop");
  assert.equal(tasks.noteFailure(report, new douban.Throttled("anon", Date.now())), "stop");
  assert.equal(tasks.noteFailure(report, new ApiError(409, "对不上")), "skip");
  assert.equal(tasks.noteFailure(report, new ApiError(0, "连不上")), "stop");
  assert.deepEqual(report, { not_found: 0, restricted: 1, failed: 0, throttled: true, permission_paused: true });
});

test("1.0.0 记的提醒状态换算后存下来：3 天后照样再提醒", async (t) => {
  const start = Date.parse("2026-12-01T12:00:00Z"), day = 24 * 60 * 60 * 1000;
  t.mock.timers.enable({ apis: ["Date"], now: start });
  store.updateNotified = "1.0.2"; // 1.0.0 提醒过 1.0.2
  notifications.length = 0;
  globalThis.fetch = async () => reply(200, { version: "1.0.2", page: "/extension", download: "/extension/download", notes: ["修了点东西"] });
  await jobs.checkUpdate();
  assert.equal(notifications.length, 0, "刚提醒过，这次不提醒");
  assert.deepEqual(store.updateNotified, { version: "1.0.2", count: 1, at: start }, "换算后的状态要存下来");
  t.mock.timers.tick(day);
  await jobs.checkUpdate();
  assert.equal(notifications.length, 0);
  t.mock.timers.tick(2 * day + 1000);
  await jobs.checkUpdate();
  assert.equal(notifications.length, 1, "3 天后再提醒");
  assert.equal(store.updateNotified.count, 2);
});
