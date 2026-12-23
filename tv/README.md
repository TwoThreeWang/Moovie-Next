# Moovie Android TV 端技术方案与设计文档

> 本文档整理自项目组关于 Android TV（电视盒子）版本的架构讨论与设计共识，面向后续服务端接口补充与安卓客户端正式开发。

---

## 1. 产品目标与核心约束

从第一性原理出发，老旧电视盒子（尤其是 **Android 6.0 / API 23**）有四个决定技术选型的硬约束：

1. **硬件资源极低**：常见 1～2 GB 内存、低端四核 SoC、弱 GPU（OpenGL ES 2.0/3.0）；系统内置 WebView 大多停留在 Chrome 44 左右（内存开销 200 MB+、缺少现代 JS/MSE 特性、遥控器焦点极易卡顿）。
2. **纯遥控器交互**：只有方向键（D-Pad）、确认键、返回键，没有触屏与鼠标；交互层级必须扁平、焦点高亮清晰、列表滚动不掉帧、返回时焦点必须回到原位置。
3. **系统证书库老旧**：大量 Android 6 ROM 未内置 Let's Encrypt 新根证书（`ISRG Root X1`），直接走系统默认 HTTPS 客户端极易在影牛域名、图片 CDN、播放源或豆瓣接口上报错；且 **`network_security_config.xml` 从 Android 7（API 24）才开始支持，Android 6 不生效**。
4. **家庭宽带采集与体验隔离**：盒子运行在家庭宽带住宅 IP 下，适合分担服务端豆瓣详情采集、缓解机房 IP 限流压力；**采集是免费服务的内置组成部分（不设开关、不弹窗单独征求同意）**，但必须严格节流并让路前台，确保用户搜片、选片、观影与家庭网络完全无感。

---

## 2. 客户端技术选型

| 模块 | 选型 | 选型原因与低端设备优化策略 |
| --- | --- | --- |
| 开发语言与最低兼容 | **Kotlin**，`minSdk = 23`（Android 6.0） | 兼顾开发效率与原生性能，不引入冗余运行时开销。 |
| UI 与列表架构 | **原生 XML + `RecyclerView`**（配合 Leanback 或轻量自定义焦点框） | 放弃 WebView 套壳（OOM/卡顿）、Flutter 与 Jetpack Compose（弱 GPU 首帧与滚动掉帧、包体积大）。原生 View 内存可控制在 **60～100 MB**，APK 体积可压在 **10 MB 以内**，焦点响应瞬时。 |
| 视频播放器 | **AndroidX Media3 (`ExoPlayer`)** | 支持 API 21+，采用 `SurfaceView` + 硬件解码优先；原生接管 HLS（m3u8）与 MP4，稳定性远超浏览器 MSE。 |
| 网络层与 TLS | **OkHttp 4.x + 信任兜底（内置 `ISRG Root X1` 或集成 `Conscrypt`）** | 绕开 Android 6 缺少新根证书和缺少 `network_security_config` 的问题；集成 Conscrypt 还可顺带补齐 TLS 1.3 支持。 |
| 图片与播放器联动 | **Glide（接入 `OkHttpUrlLoader`）+ `media3-datasource-okhttp`** | 图片加载和视频分片**必须全部共用同一个 OkHttp 实例**，否则封面图与视频源在 Android 6 上仍会报证书错误。Glide 需限制磁盘/内存缓存上限、列表仅加载小尺寸缩略图，默认使用 `RGB_565` 防止低端盒子 OOM。 |
| 弹幕渲染 | 轻量 `Canvas` 绘制（提供关闭选项） | 保证低端芯片播放不因高频弹幕绘制而丢帧。 |
| 应用打包与签名 | **APK 同时开启 v1 + v2 签名** | v3 签名仅 Android 9+ 识别，老盒子必须保留 v1 + v2。 |

---

## 3. 核心功能范围（MVP 与分阶段规划）

TV 端保持极简克制，不把网页端复杂的社区评论、片单编辑、豆瓣标记同步搬上电视。

### 3.1 阶段一（P0 实机验证包）
在写完整业务逻辑前，先出最小可运行包（仅含 **列表、详情、播放器**），在**两台不同芯片的 Android 6 老盒子**上完成基准验证：
- 优先跑通 **H.264 / AAC 的 720p HLS（m3u8）与 MP4** 播放链路。
- 实测影牛站点域名、图片代理与测试播放源在 Android 6 上的 TLS 证书链连通性。
- 验收硬指标：首帧起播时间、遥控器连续移动焦点响应、从详情/播放器返回列表后焦点归位、连续播放 30 分钟及多次换集后的内存曲线（无明显增长/OOM）。

### 3.2 阶段二（V1 首发完整功能）
1. **手机扫码 / 短码登录与源配置同步**（见第 4 节）
2. **首页推荐与榜单**：展示「继续观看」、热门电影/剧集榜、精选片单入口。
3. **搜索**：适配遥控器输入（精简键盘 / 联想提示），按片名、原名、别名搜库。
4. **作品详情与选集**：海报、片名、年份、类型、简介、评分、分季/分集列表、继续播放入口。
5. **播放器核心体验**：选线路切换、记忆播放进度与续播（对接 `/api/positions`）、结合众包广告指纹库（`/api/ad-fingerprints/list`）本地自动跳过片头片尾广告（支持遥控器一键撤销误跳）。
6. **静默豆瓣采集上传**（见第 5 节，无用户开关）。
7. **应用内自更新**：电视盒子普遍缺乏应用商店，客户端需内置「检查版本 → 下载 APK → 调起系统安装器」闭环。

---

## 4. 鉴权、扫码配对与播放源链路

### 4.1 手机扫码配对与 Token 权限模型
用电视遥控器输入邮箱、密码和订阅 URL 体验极差，采用**手机扫码配对**：
1. 盒子启动未登录时展示**二维码 + 6 位短码**，并向服务端轮询配对状态。
2. 用户用已登录影牛的手机浏览器扫码（或打开配对页输入短码）确认授权。
3. 服务端签发电视端专用 Bearer Token（可复用 `extension_tokens` 结构加客户端类型/权限作用域 `scope`，或独立 `tv_tokens` 表）：
   - 绑定 `user_id` 与 `session_epoch`（用户改密或全端撤销登录时自动失效）。
   - **最小权限原则**：仅放行 TV 端所需的读接口、进度同步、弹幕以及豆瓣采集任务接口（`/api/ext/tasks`、`/api/ext/douban/subject`），不暴露删号、数据导出等敏感账户操作。

### 4.2 播放源如何进入盒子

用户在网页端填写订阅地址，服务器将其保存为账号私有配置。电视使用 `/api/tv/me` 获取最新订阅地址，通过 `/api/tv/subscription/read` 读取服务器解析好的源列表，使用 `/api/tv/relay` 查询播放源，与网页共用后端中转缓存。视频由电视播放器直接加载。

- 正常扫码配对只负责登录授权。启用了公众号登录的站点也提供微信登录，仅允许已经绑定微信的账号登录电视；注册和首次绑定在网页完成。
- 服务端返回 `subscription_migrated: false` 时，电视保留本机旧订阅；返回 `true` 后使用账号订阅，空地址代表清除。地址变化立即重新读取，内容每六小时刷新，首页每五分钟检查账号配置，也可手动更新。
- 迁移期间保留旧配对协议，兼容尚未升级的客户端或服务器。电视不持有网页账号密码和旧钥匙圈密码。
- 订阅支持标准 JSON 源列表及 TVBox 中可直接访问的苹果 CMS 站点；其他爬虫站点不执行。
- 登录后的未收录作品观看记录通过 `/api/tv/account-data/history` 与网页账号历史双向同步。电视本地保存待上传进度，首页和「我的 → 观看历史」可续播；旧版无账号归属的本机记录可在观看历史中手动导入。

---

## 5. 豆瓣采集上传机制（静默内置、保护家庭网络）

电视盒子采集直接利用用户的家庭宽带出口，是缓解服务端机房 IP 限流最有效的补充。按产品决策：**不设置开关、不弹窗征得同意，作为免费服务的基础设施一部分静默运行**；通过严格的低占用调度保护用户体验与家庭 IP 信誉。

### 5.1 调度原则：严格空闲触发、零后台常驻
- **无后台 Service**：仅在 App 处于前台运行期间随应用生命周期协程调度，退出即停，不驻留后台占用 Android 6 稀缺内存。
- **操作/播放让路**：仅在用户近期（2 分钟）无遥控器操作时拉取并执行，一按遥控器立即挂起当前批次。
- **播放中也做，但让着视频**：2026-12 起，播放页里要**已经稳定播放 1 分钟**（播放器处于 READY，含暂停）才做；起播、缓冲、换线路、出错时立即挂起，缓冲恢复后重新计 1 分钟。
  原因：实际用电视时几乎总在播放页，「不在播放且 2 分钟没按键」的窗口太少，上线后 19 台电视一部也没交上来；而一次详情请求只有几十 KB、十几秒一次，和视频流相比可以忽略。
- **版本上报**：发给影牛的请求都带 `X-Moovie-Version`（`VERSION_NAME`），后台概览的「资料采集」按版本统计，并显示最近来领任务的设备数。
- **结果上报**：豆瓣上没有、要登录才能看、其他错误跳过、被限流或因 need_permission 太多停下的，资料不会交上来；每批做完把这些数报给 `POST /api/tv/ext/tasks/report`，后台「豆瓣那边」一栏显示。交资料时影牛回 4xx（资料对不上等，原因影牛已记）只跳过这一部，401、429、5xx 才整批停。

### 5.2 请求方式与保守频控
- **接口复用**：
  - 领任务：复用 `GET /api/ext/tasks?limit=5&help=1`（或更小 `limit`），服务端已自动过滤 `hidden`、`hongguo` 及处于 `douban_restricted_until` 冷却期内的条目。
  - 取详情：电视端**不登录豆瓣**，用 OkHttp 匿名请求 `https://m.douban.com/rexxar/api/v2/{movie|tv}/{id}?ck=&for_mobile=1`，携带移动端 UA 与 `Referer: https://m.douban.com/movie/`。
  - 交结果：复用 `POST /api/ext/douban/subject` 原样提交，命中服务端现有一致性校验、入库及取消服务端待办队列。
- **频率与配额（比浏览器插件更保守）**：
  - 请求间隔：**12～15 秒以上 + 随机抖动**（插件为 7 秒+）。
  - 单批与日上限：每次唤醒只做 **3～5 部**；单台设备每日上限控制在 **50～80 部**。

### 5.3 异常与风控保护（防止连坐家庭 IP）
完整对齐浏览器插件与服务端 `v5.4.1` 的分流逻辑：
1. **`HTTP 403 {"msg": "need_permission", "code": 1000}`（需要登录）**：
   - 单个条目返回时直接跳过（不计入全局封禁），再试下一条；
   - 若短时间内（如 15 分钟窗内）**连续多个不同条目（如 5 部）**返回 `need_permission`，说明当前家庭 IP 的匿名详情额度可能被临时收紧，暂停采集至少 10～30 分钟。
2. **真限流与拦截（`HTTP 429`、`subject_ip_rate_limit`、跳往 `sec.douban.com` 或 `/misc/sorry` 验证页）**：
   - **立即中止本批任务**，本地持久化记录暂停至 **6 小时后**，坚决不死磕，保护用户家庭宽带 IP 不影响家人日常打开豆瓣。
3. **`HTTP 404` / 服务端返回 `409 Conflict`（资料核对不一致）**：
   - 静默跳过，不阻塞队列。

---

## 6. 服务端需要配合补充的接口

Moovie 主站现有 `positions`、`adskip`、`danmaku`、`extapi` 已经是纯 JSON 接口，可直接复用；需补充的接口主要集中在此前仅返回 HTML/HTMX 片段的页面数据与扫码配对：

1. **TV 扫码配对接口**：
   - 创建配对会话（返回 `code`、二维码链接、有效期，支持携带电视端临时公钥）。
   - 手机端确认授权页与提交接口（校验已登录 Cookie + CSRF，签发 TV Token；旧客户端仍兼容初始加密配置）。
   - 电视端轮询接口（换取 Bearer Token，旧客户端可领取初始加密配置）。
2. **TV 轻量只读 JSON API**（对应 `pages_browse.go`、`pages_media.go` 的精简数据版）：
   - `GET /api/tv/home`：继续观看、热门电影/剧集榜、精选片单。
   - `GET /api/tv/search?q=...`：片名/原名/别名搜索结果列表。
   - `GET /api/tv/media/:id`：作品详情元数据、分季/分集列表、当前用户播放进度（用于直达续播和资源站匹配关键词）。
3. **TV 版本更新接口**：
   - `GET /api/tv/version`：返回最新 `versionCode`、`versionName`、更新说明、`apk_url` 与 SHA-256 校验值。

---

## 7. 拟定目录结构（`tv/`）

```text
tv/
├── README.md               # 本文档（架构、选型、协议与验收标准）
├── settings.gradle.kts     # Gradle 工程根（用 Android Studio 打开 tv/）
├── design-demos/           # 界面设计稿（HTML，可用方向键操作）
├── p0/                     # P0 实机验证包的说明、推配置和拉指标的脚本
└── app/                    # Android 应用模块
    ├── build.gradle.kts    # minSdk = 23, Media3, OkHttp, Glide, Conscrypt, Leanback（只用 GridView）
    └── src/main/
        ├── java/.../       # data（找片源、综艺分期、广告、补全资料、更新）、net（TLS、接口）、pair（配对加密）、ui（各个页面）
        └── res/            # TV 横屏布局、D-Pad 焦点框样式（focusable / state_focused）、内置根证书
```

P0 验证包怎么编译、安装、测试，见 [p0/README.md](p0/README.md)。

---

## 8. 现状（V1）

除了拼音首字母键盘，第 3.2 节的功能和设计稿里的页面都已经做了，服务端只加接口、不改网站已有的行为：

| 功能 | 电视端 | 服务端 |
| --- | --- | --- |
| 扫码登录、播放源同步 | `PairActivity`、`pair/Seal.kt`（ECDH + AES-GCM，和 `web/static/js/lib/tvseal.js` 同一格式） | `internal/tvapi`、`/api/tv/pair*`、手机确认页 `/tv`、设置页「电视」 |
| 首页、详情、搜索、发现、片单、我的 | `HomeActivity`、`MediaActivity`、`SearchActivity`、`DiscoverActivity`、`ListActivity`、`MeActivity` | `/api/tv/home`、`/api/tv/media/:id`（含各季）、`/api/tv/search`、`/api/tv/discover`（和网页发现页同一套筛选）、`/api/tv/lists/:slug` |
| 找片源、综艺按期选集 | `data/Finder.kt`、`Match.kt`、`Issue.kt`（移植自网页端 match.js、issue.js，单元测试用同一批例子） | — |
| 进度同步 | `data/Sync.kt` | `/api/tv/positions`（复用 `/api/positions` 的处理） |
| 搜索输入 | 盒子输入法、语音（有语音识别才显示）、手机扫码在局域网里直接输入（`net/InputServer.kt`） | — |
| 广告跳过 | `data/AdSkip.kt`（移植自 m3u8.js、fplist.js），撤销、投票 | 指纹列表本来就公开；投票 `/api/tv/ad-fingerprints/vote` |
| 补全豆瓣资料 | `data/Collector.kt`（第 5 节的调度和风控） | `/api/tv/ext/tasks`、`/api/tv/ext/douban/subject`（复用插件的处理） |
| 自动更新 | `data/Updater.kt`、`UpdateActivity`（冷启动检查，前台每六小时检查一次，失败遵循同一间隔；支持手动检查、核对 SHA-256 和强制升级） | `/api/tv/version` |

没做的：拼音首字母键盘（服务端要加字段）、弹幕（不在 V1 范围）。作品库里没有的片子可以在资源站里直接搜来看，进度只记在电视本机（不进网页端的加密历史）。

### 发布新版本

安装包发在 GitHub Release 上（不用登录就能下载、不会过期），由 `.github/workflows/tv-android.yml` 自动完成：

1. 第一次发布前，在仓库 Secrets 里配好固定签名（见 [p0/README.md](p0/README.md)）。没配的话发布会直接失败：用调试签名发出去的版本，以后的版本都没法覆盖安装。
2. 打一个 `tv-v` 开头的标签推上去，标签的说明文字就是这一版的更新说明：

```bash
git tag -a tv-v0.2.0 -m "这一版改了什么"
git push origin tv-v0.2.0
```

3. Actions 跑完后会出现 Release「电视版 0.2.0」，附件是 `moovie-tv-0.2.0.apk` 和 `moovie-tv.apk`（后者让 `/releases/latest/download/moovie-tv.apk` 永远指向最新版）。运行摘要和 Release 说明里都有现成的 `tv-version.json` 内容。
4. 把它写进服务器上的 `TV_VERSION_FILE`（默认 `data/tv-version.json`），不用重启。网站的电视版页面（`/tv/app`）和电视上的自动更新就会用这一版：

```json
{"version_code": 15, "version_name": "0.2.0", "apk_url": "https://github.com/…/releases/download/tv-v0.2.0/moovie-tv-0.2.0.apk",
 "sha256": "…64 位十六进制…", "min_version_code": 0, "notes": "这一版改了什么"}
```

`version_code` 是 Actions 的运行编号，每次都比上次大。`min_version_code` 填了以后，比它旧的电视打开就会要求升级（接口改了、旧版有严重问题时才用）。

如果电视直连 GitHub 较慢，可以只把上面 JSON 的 `apk_url` 换成本站的 HTTPS 地址，例如 `https://你的域名/tv/download/0.2.0`。版本号和 Release 标签 `tv-v0.2.0` 对应，不带 `tv-v` 或 `.apk`。保留该版本原有的 SHA-256。保存后网页和电视自动更新都会走本站，改回原地址即可恢复直连。

这个公开接口只从 `TwoThreeWang/Moovie-Next` 的 GitHub Release 流式转发对应版本的 APK，支持 HEAD 和单段 Range 续传。服务器不落盘，每次未命中 CDN 都会回源并消耗本站带宽。成功响应允许缓存 24 小时，使用 CDN 时可为 `/tv/download/*` 配置缓存规则。发新版请使用新的版本号，避免缓存里仍是旧包。

### 开发版

默认编出来的是正式版：没登录时只能扫码，不读 adb 推的 p0.json，也没有右上角的调试信息。要 P0 那套测试工具时用 `-PtvDevTools=true`（或环境变量 `TV_DEV_TOOLS=true`）编译。
