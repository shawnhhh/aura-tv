# 0.4.79-alpha / 83 · 播放稳定、插件提示拦截、跨集字幕、预加载与安装包瘦身

继承 `5d9c085d`（0.4.78-alpha / 82）。本轮依据海信 VIDAA_TV（Android 9 / API 28，0.4.78 Perf）实机诊断包及现场截图 `IMG_6991.jpeg` 集中修复 7 类问题。

## 诊断证据与根因修复

1. **播放界面弹出插件原始提示「此資源失敗」（`IMG_6991.jpeg`）**
   - 根因：宿主缺少 `com.github.catvod.utils.Notify`，插件 JAR 内置 `Notify` 直接调用 `Toast.makeText` 将线路探测/备用源瞬态错误弹到视频画面上。
   - 修复：新增宿主父类优先类 [`com.github.catvod.utils.Notify`](../../app/src/main/java/com/github/catvod/utils/Notify.java)，统一转交 `com.github.catvod.Runtime.toast` 静默拦截并记入脱敏诊断（`PLUGIN_NOTIFICATION_SUPPRESSED`），已由既有 `-keep class com.github.catvod.** { *; }` 保留。

2. **播放兼容、同集偶发可播但复播失败、玩偶哥哥重播失败**
   - 诊断证据：54 次起播、22 次首帧、30 次终态失败：13 次 `PROXY_ROUTE_REJECTED`（`ADDRESS_LISTENER_UNATTRIBUTED`）、8 次 `PLAYER_BUFFER_DEADLINE`（6 次误标/超大 HLS、2 次 4K 网盘慢启动 `HTTP 206`）、3 次本地代理 `502`（`HLS_HEADER_INVALID`）、2 次 `SOURCE_SESSION_EXPIRED`（`PLAY_SOURCE_EXPIRED_IN_QUEUE`）。
   - 修复：
     - [`TvBoxSpiderRemote.kt`](../../app/src/main/java/tv/herrin/app/TvBoxSpiderRemote.kt)、[`TvBoxSpiderBridge.kt`](../../app/src/main/java/tv/herrin/app/TvBoxSpiderBridge.kt)、[`SpiderOwnedMedia.kt`](../../app/src/main/java/tv/herrin/app/SpiderOwnedMedia.kt)：`DETAILS`/`PLAY` 与二维码授权弹窗在同一线程持有 `SpiderActivationAccess` 写锁，避免并发 `SEARCH` 干扰本地监听端口归属（消除 `ADDRESS_LISTENER_UNATTRIBUTED`），新增 60ms 异步监听落盘复核；区分显式切站/注销与后台 `searchOnly` 预热，`DETAILS`/`PLAY` 及 `probePlayback` 仅在配置和显式切站未变化且仍持有有效 `filmSecret` 时继续执行，消除误判 `PLAY_SOURCE_EXPIRED_IN_QUEUE` 与 41 次排队详情失败。
     - [`NativeFongMiHls.java`](../../app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiHls.java)、[`NativeFongMiProxy.java`](../../app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiProxy.java)：HLS 清单上限自 256 KiB 提升至 4 MiB；兼容头部注释行或省略 `#EXTM3U` 的合法播放列表；先检测可读文本再缓冲清单，非文本二进制分片/伪装图头 TS/fMP4 即使被插件误标为 `m3u8` 也直接流式透传，消除误报 `502` 和 15s 缓冲卡死。
     - [`PlayerManager.kt`](../../app/src/main/java/com/fongmi/android/tv/player/PlayerManager.kt)：`VideoBufferProgress` 纳入媒体已下载字节推进（`>= 64 KiB`），使慢启动 4K 网盘直链获得单次有界 +15s 缓冲宽限，死链仍按 15s 超时退出。

3. **在线字幕跨集同渠道自动匹配与错剧/低质过滤**
   - 诊断证据：`subtitles.jsonl` 显示 4 集均 `MATCH_MASK=24`（仅季集命中、片名位为 0），第 5 集因 `GROUP` 失败，第 7 集因每集副标题改变 `family` 哈希而 `UNCONFIRMED`。
   - 修复：[`SubtitleEpisode.kt`](../../app/src/main/java/tv/herrin/app/SubtitleEpisode.kt) 新增 `seriesStem()`，计算 `family` 时剥离 `SxxEyy` 后的单集标题差异；[`SubtitleRelease.kt`](../../app/src/main/java/tv/herrin/app/SubtitleRelease.kt) 增强多词片名匹配、同语系错剧冲突标记 `CONFLICT_WRONG_SHOW`、迅雷候选时长偏差惩罚与评分加权；[`OnlineSubtitleSearch.kt`](../../app/src/main/java/tv/herrin/app/OnlineSubtitleSearch.kt) 扩展迅雷多查询与字段解析、优先外文检索 SubtitleCat、过滤 `CONFLICT_WRONG_SHOW`；[`SubtitleMemory.kt`](../../app/src/main/java/tv/herrin/app/SubtitleMemory.kt) 支持同渠道 `zh`/`zh-en` 互补回退并在已有稳定 `family` 时不再被脆弱字幕组名硬拦截。

4. **详情页节点搜索更快更全**
   - 修复：[`HerrinSourceDiscovery.kt`](../../app/src/main/java/tv/herrin/app/HerrinSourceDiscovery.kt) 优先铺开各 Spider 站点的主搜索与首条确认命中，避免单一多命中站点过早占满队列；[`MainActivity.kt`](../../app/src/main/java/tv/herrin/app/MainActivity.kt) 与 [`TvBoxSpiderRemote.kt`](../../app/src/main/java/tv/herrin/app/TvBoxSpiderRemote.kt) 并发检索槽位由 2 提升至 3。

5. **首页/电影/剧集/动漫预加载与个人库剧集剧照预加载**
   - 修复：拆分独立文件 [`BrowseAndEpisodePreload.kt`](../../app/src/main/java/tv/herrin/app/BrowseAndEpisodePreload.kt)（`BrowseTabPreloader`、`EpisodeStillPreloader`、`PersonalLibraryEpisodePreloader`），不阻塞冷启动并让位于前台可见海报；[`TmdbBrowseState.kt`](../../app/src/main/java/tv/herrin/app/TmdbBrowseState.kt) 覆盖全部四个浏览页签；[`FilmArtwork.kt`](../../app/src/main/java/tv/herrin/app/FilmArtwork.kt)、[`SeasonEpisodeCard.kt`](../../app/src/main/java/tv/herrin/app/SeasonEpisodeCard.kt)、[`TmdbSeasonEpisodes.kt`](../../app/src/main/java/tv/herrin/app/TmdbSeasonEpisodes.kt) 新增无锁内存直读 `peekMemory()`，个人库分集剧照与浏览海报在首帧同步命中内存缓存，无需二次重载。

6. **安装包体积修复（0.4.78 暴涨至 44.7 MB / 66.1 MB）**
   - 根因：0.4.78 引入 4 ABI NextLib FFmpeg/dav1d（未压缩 `.so` 达 35.6 MB，其中电视机不需要的 `x86`/`x86_64` 占 20+ MB）且未开启原生库压缩打包。
   - 修复：[`android-tv/app/build.gradle.kts`](../../app/build.gradle.kts) 开启 `packaging { jniLibs { useLegacyPackaging = true } }`，将全架构 Debug 从 66.1 MB 降至 ~45 MB、全架构 R8 从 44.7 MB 降至 ~24 MB（保留全 4 ABI 兼容 x86 CI 模拟器）；[`build_delivery_audit.sh`](../../scripts/build_delivery_audit.sh) 与 [`.github/workflows/android-debug.yml`](../../../.github/workflows/android-debug.yml) 从同一验证通过的 `app-perf.apk` 仅剥离 `x86`/`x86_64`、4 字节对齐并用同一证书重签校验全部 12 个 ARM 原生库（含 10 个 ARM64/ARMv7 FFmpeg/Media3 解码库）一致后产出电视精简包 `HERRIN-TV-perf-r8-arm`（约 15–16 MB，回到 0.4.72 体积水平）。
   - 同时在 [`android-tv/settings.gradle.kts`](../../settings.gradle.kts) 优先配置 Google 官方 Maven Central 镜像以缓解 CI/本地 HTTP 429 限流。

## 最终验证与交付核验

（待 CI 完整回归通过后回填 Commit SHA、Run URL、Artifact ID、APK 字节数与 SHA-256。）

## 真机复测清单（TCL T7L Ultra 与海信 C2 待验）

- [ ] 优先安装电视精简版 `HERRIN-TV-perf-r8-arm`（约 15–16 MB，ARM64/ARMv7 电视专用）；如需全架构或抓诊断则装 `HERRIN-TV-perf-r8` / `HERRIN-personal-library-debug-diagnostic`。
- [ ] 配置 `http://www.饭太硬.net/tv`，播放曾弹「此資源失敗」的片源，确认画面上方不再出现插件 Toast。
- [ ] 连续两次以上打开同一集及玩偶哥哥扫码后的网盘片源，确认复播稳定、无误报会话过期或代理拒绝，先前无法播放的高清/长 HLS/慢启 4K 片源恢复播放。
- [ ] 个人库剧集首集选定在线字幕后切换下一集，确认自动沿用同渠道并过滤错剧低质字幕。
- [ ] 进入首页后切换电影/剧集/动漫及打开个人库剧集详情页，确认无需重复等待重载与分集剧照闪烁。
- [ ] 详情页节点搜索确认覆盖更快更全。
