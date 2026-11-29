# P0 实机验证包

对应 [tv/README.md](../README.md) 第 3.1 节：在写完整业务之前，先用一个最小的包（列表、详情、播放器）在两台不同芯片的 Android 6 盒子上把技术路线跑通。

## 不需要登录

P0 要验证的四件事（TLS 连通性、播放链路、遥控器响应、内存）都和账号无关，所以这一版不做扫码登录，也不调用 Moovie 的接口：

| 页面 | 数据从哪来 |
| --- | --- |
| 列表（首页） | 每个资源站一行「最近更新」（苹果 CMS `ac=detail&pg=1`），加上本机的「继续观看」 |
| 详情与选集 | 同一个资源站的 `ac=detail&ids=` |
| 播放器 | 片源地址直接播放（HLS / MP4），进度只存在本机 |
| 连通性自检 | 逐个请求站点、资源站、海报、播放地址、豆瓣，记录 TLS 结果 |

播放源**不打进安装包**：测试的人用 adb 把自己的订阅推到盒子上（见下面第 3 步）。这和主站「服务端不提供、不存储播放源」的原则一致。

## 1. 编译

在 GitHub Actions 上编译（`.github/workflows/tv-android.yml`），本机不用装 JDK、Android SDK 和 Gradle：

- 推送改动了 `tv/` 代码的提交会自动编译；也可以在仓库的 Actions 页面选「TV 安装包」手动运行。
- 运行页的摘要里有安装包体积、v1 / v2 签名检查和 SHA-256；缺 v1 签名（Android 6 装不上）会直接判失败。
- APK 在运行页底部的 Artifacts 里下载（保存 14 天），解压出 `app-release.apk`。这是测试用的；正式版用 `tv-v` 标签发布到 GitHub Release，见 [../README.md](../README.md) 第 8 节。
- 目标体积在 10 MB 以内（只打 `armeabi-v7a` 和 `arm64-v8a` 两种 CPU 架构）。

**固定签名（建议配）**：不配的话每次用 CI 机器临时生成的调试签名，盒子上覆盖安装会失败，要先卸载（卸载会清掉配置和进度）。在仓库 Settings → Secrets and variables → Actions 里加四项：

| Secret | 内容 |
| --- | --- |
| `TV_KEYSTORE_BASE64` | keystore 文件的 base64 |
| `TV_KEYSTORE_PASSWORD` | keystore 密码 |
| `TV_KEY_ALIAS` | 密钥别名 |
| `TV_KEY_PASSWORD` | 密钥密码 |

想在本机编译的话，用 Android Studio 打开 `tv/` 即可（它会补齐 Gradle Wrapper）。

## 2. 安装

```bash
adb connect 盒子IP:5555      # 盒子要先在设置里打开 ADB 调试
adb install -r app-release.apk   # 从 Actions 下载解压出来的文件
```

## 3. 推配置

```bash
tv/p0/push-config.sh https://你的站点域名
```

不带参数时只测资源站；第二个参数可以换成别的订阅文件（格式和网页端「设置 → 播放源」的订阅一样）。配置推到 `/sdcard/Android/data/com.moovie.tv/files/p0.json`。

## 4. 测什么、怎么算通过

下面的通过线是建议值，跑完第一台盒子后可以再调。

| 项目 | 怎么测 | 建议通过线 | 记录在哪 |
| --- | --- | --- | --- |
| TLS 连通性 | 首页按 ↑ 到「连通性自检」 | 站点、海报、播放地址都 ✓；Let's Encrypt 测试页 ✓ 说明内置根证书生效 | `metrics/check-*.txt` |
| 首帧起播时间 | 详情页按 OK 到出画面 | 720p HLS ≤ 3 秒 | CSV 里 `first_frame_ms` |
| 硬解 | 播放器右上角「解码器」 | 是 `OMX.厂商名…` 而不是 `OMX.google…` / `c2.android…` | CSV 里 `decoder` |
| 遥控器响应 | 在首页连续按方向键一分钟 | p95 ≤ 100 毫秒 | CSV 里 `key_p95_ms` |
| 焦点归位 | 首页任意一行进详情、再进播放器，按返回两次 | 每次都回到离开时那张卡 | 人工记录 |
| 内存曲线 | 连续播放 30 分钟，期间用 ↓ 换集 10 次以上 | PSS 不持续上涨，结束时比开始多不超过 20 MB，不闪退 | CSV 里 `pss_mb` 列 |
| 安装包体积 | 看 APK 文件大小 | ≤ 10 MB | — |

播放器里的按键：OK 暂停 / 继续，← → 快退快进 10 秒（按住 30 秒），↓ 下一集，↑ 上一集，菜单键显示 / 隐藏调试信息，返回两次退出。起播 8 秒没出画面或者报错，会自动换下一条线路。

## 5. 拉结果

```bash
tv/p0/pull-metrics.sh
```

结果按盒子型号放在 `tv/p0/results/型号/`（已加进 `.gitignore`）。CSV 每 10 秒一行，列是：

```
t_s,screen,pss_mb,java_mb,native_mb,event,value
```

`event` 为空的行是定时采样；其他行是事件（`first_frame_ms`、`decoder`、`video_format`、`switch_episode`、`play_error`、`startup_timeout`、`key_p50_ms`、`key_p95_ms`、`check`）。

## 实现要点

- **TLS**：启动时把 Conscrypt 插到第一位（补 TLS 1.3），再把系统信任库和内置的 ISRG Root X1 / X2 合并：先用系统的验，失败再用内置的验（`net/Tls.kt`）。接口、Glide 图片、Media3 视频分片共用这一个 OkHttp（`net/Net.kt`）。
- **证书错误的原因**：盒子时间早于安装包构建时间，就判定为「盒子时间不对」，对应设计稿里的出错页（`net/NetError.kt`）。
- **焦点**：用 Leanback 的 `HorizontalGridView` / `VerticalGridView`，焦点卡固定停在左边距 48dp 处，每一行记住上次停的位置。焦点效果和设计稿一致：放大 1.07、白色 2dp 描边、200ms。
- **舞台剧照**：两张 ImageView 交叉淡化，焦点停稳 300ms 才加载，内存里最多两张大图。
- **图片**：Glide 内存缓存 16 MB、磁盘 100 MB，默认 RGB_565。
- **播放缓冲**：最多 30 秒、32 MB；硬解优先，硬解初始化失败退到软解。

## 这一版没有做的

扫码登录、Moovie 的接口（首页榜单、搜索、进度同步）、广告跳过、弹幕、氛围色、长按移除、搜索页、我的页、自更新。这些等 P0 在两台盒子上通过后再做。
