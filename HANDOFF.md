# HANDOFF.md — HERRIN 跨 AI 唯一最新交接入口

> 本文件作为 Codex、Gemini 及后续 AI 接手 HERRIN Android TV 项目的唯一最新状态入口。历史台账参见 [android-tv/docs/detail-player/PROGRESS.md](android-tv/docs/detail-player/PROGRESS.md)、[android-tv/docs/detail-player/H-20261202-TCL-HISENSE.md](android-tv/docs/detail-player/H-20261202-TCL-HISENSE.md)、[android-tv/docs/detail-player/H-20261205-PLAYBACK-AND-SEARCH.md](android-tv/docs/detail-player/H-20261205-PLAYBACK-AND-SEARCH.md) 与 [android-tv/docs/detail-player/TCL-H-ACCEPTANCE.md](android-tv/docs/detail-player/TCL-H-ACCEPTANCE.md)。

---

## 1. 当前分支与 Commit

- **仓库**：`shawnhhh/aura-tv`
- **当前分支**：`codex/herrin-p0-live-playback-20261110`
- **PR 状态**：`#85`（Draft，保持不合并主分支、不强推、不另建 PR）
- **当前已验证 APK 交付 Commit**：`b8a59607b3727a7ef123bb92503a5fe262fb630f`（对应 CI Run `48314730000`）
- **当前构建版本**：`versionCode = 74`，`versionName = "0.4.70-alpha"`（见 [android-tv/app/build.gradle.kts](android-tv/app/build.gradle.kts)）

---

## 2. 核心架构与关键源码位置

| 模块 | 关键源码路径 |
| --- | --- |
| 入口与主路由状态 | [MainActivity.kt](android-tv/app/src/main/java/tv/herrin/app/MainActivity.kt)、[TmdbScreenState.kt](android-tv/app/src/main/java/tv/herrin/app/TmdbScreenState.kt) |
| 单播放器与 Exo/Media3 工厂 | [HerrinPlayerSession.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPlayerSession.kt)、[HerrinPlaybackAdapter.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPlaybackAdapter.kt)、[FongMiExoPlayerFactory.kt](android-tv/app/src/main/java/tv/herrin/app/FongMiExoPlayerFactory.kt)、[PlayerManager.kt](android-tv/app/src/main/java/com/fongmi/android/tv/player/PlayerManager.kt)、[ExoMediaSourceFactory.java](android-tv/app/src/main/java/com/fongmi/android/tv/player/exo/ExoMediaSourceFactory.java)、[MediaItemFactory.kt](android-tv/app/src/main/java/com/fongmi/android/tv/player/media/MediaItemFactory.kt) |
| 播放器界面与交互 | [AuthorizedPlaybackPanel.kt](android-tv/app/src/main/java/tv/herrin/app/AuthorizedPlaybackPanel.kt)、[KernelMinimalControls.kt](android-tv/app/src/main/java/tv/herrin/app/KernelMinimalControls.kt)、[PlayerControlBar.kt](android-tv/app/src/main/java/tv/herrin/app/PlayerControlBar.kt)、[PlayerControlMenu.kt](android-tv/app/src/main/java/tv/herrin/app/PlayerControlMenu.kt)、[PlaybackSelectionDialog.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackSelectionDialog.kt)、[RemoteHoldSeek.kt](android-tv/app/src/main/java/tv/herrin/app/RemoteHoldSeek.kt)、[PlaybackBackGate.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackBackGate.kt)、[PlaybackSubtitlePresentation.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackSubtitlePresentation.kt) |
| 代理、路由与媒体探针 | [NativeFongMiProxy.java](android-tv/app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiProxy.java)、[NativeFongMiRoute.java](android-tv/app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiRoute.java)、[NativeFongMiHls.java](android-tv/app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiHls.java)、[HerrinRemoteMediaProbe.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinRemoteMediaProbe.kt)、[PlaybackFormatRetry.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackFormatRetry.kt)、[MediaProbePrefix.kt](android-tv/app/src/main/java/tv/herrin/app/MediaProbePrefix.kt)、[MediaLoopbackProxy.kt](android-tv/app/src/main/java/tv/herrin/app/MediaLoopbackProxy.kt) |
| Spider 进程、会话与授权弹窗 | [TvBoxSpiderBridge.kt](android-tv/app/src/main/java/tv/herrin/app/TvBoxSpiderBridge.kt)、[TvBoxSpiderRemote.kt](android-tv/app/src/main/java/tv/herrin/app/TvBoxSpiderRemote.kt)、[SpiderSourceSession.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderSourceSession.kt)、[SpiderRuntimeActivity.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderRuntimeActivity.kt)、[SpiderAuthorizationHost.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderAuthorizationHost.kt)、[SpiderAuthorizationProtocol.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderAuthorizationProtocol.kt)、[FongMiParsePlayback.kt](android-tv/app/src/main/java/tv/herrin/app/FongMiParsePlayback.kt) |
| 多站点搜索调度与缓存 | [HerrinSourceDiscovery.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinSourceDiscovery.kt)、[HerrinDiscoveryNodes.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinDiscoveryNodes.kt)、[HerrinDiscoveryCache.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinDiscoveryCache.kt)、[HerrinTvBoxSpiderSource.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinTvBoxSpiderSource.kt)、[SelectedSpiderPlayback.kt](android-tv/app/src/main/java/tv/herrin/app/SelectedSpiderPlayback.kt) |
| 个人媒体库、SMB/WebDAV 与刮削 | [PersonalLibrary.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalLibrary.kt)、[PersonalMediaIndex.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalMediaIndex.kt)、[PersonalFilename.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalFilename.kt)、[PersonalMediaMatching.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalMediaMatching.kt)、[HerrinPersonalPlaylistBuilder.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPersonalPlaylistBuilder.kt)、[HerrinPersonalPlaybackGate.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPersonalPlaybackGate.kt)、[HerrinSmbSessions.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinSmbSessions.kt) |
| 详情 UI 与浏览性能 | [DetailPlayLabel.kt](android-tv/app/src/main/java/tv/herrin/app/DetailPlayLabel.kt)、[SeasonEpisodeCard.kt](android-tv/app/src/main/java/tv/herrin/app/SeasonEpisodeCard.kt)、[SeasonEpisodes.kt](android-tv/app/src/main/java/tv/herrin/app/SeasonEpisodes.kt)、[TmdbBrowseRails.kt](android-tv/app/src/main/java/tv/herrin/app/TmdbBrowseRails.kt)、[FilmMetadataEnrichment.kt](android-tv/app/src/main/java/tv/herrin/app/FilmMetadataEnrichment.kt)、[StartupPresentation.kt](android-tv/app/src/main/java/tv/herrin/app/StartupPresentation.kt) |
| 手机扫码配置与诊断导出 | [LanConfigServer.kt](android-tv/app/src/main/java/tv/herrin/app/LanConfigServer.kt)、[LanConfigDialog.kt](android-tv/app/src/main/java/tv/herrin/app/LanConfigDialog.kt)、[ConfigPairingSession.kt](android-tv/app/src/main/java/tv/herrin/app/ConfigPairingSession.kt)、[LanSourceImport.kt](android-tv/app/src/main/java/tv/herrin/app/LanSourceImport.kt)、[center.html](android-tv/app/src/main/assets/config/center.html)、[center.js](android-tv/app/src/main/assets/config/center.js)、[DiagnosticExport.kt](android-tv/app/src/main/java/tv/herrin/app/DiagnosticExport.kt)、[PlaybackTermination.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackTermination.kt) |
| 完整 FongMi 内核门禁 | [fongmi-kernel/README.md](android-tv/fongmi-kernel/README.md)、[dependencies.json](android-tv/fongmi-kernel/dependencies.json)、[verify_dependencies.py](android-tv/fongmi-kernel/verify_dependencies.py)、[stage_dependencies.py](android-tv/fongmi-kernel/stage_dependencies.py) |

---

## 3. 已完成事项及实际证据（交付 Commit `b8a59607` / CI Run `48314730000`）

- **受控测试全部通过（CI Run `48314730000`，`https://github.com/shawnhhh/aura-tv/actions/runs/48314730000`）**：
  - `verification-scope`：通过。
  - `debug`（全量 JVM 单元测试、`lintDebug`、Debug APK 组装、`SmbProtocolIntegrationTest` 真实 Samba SMB2/SMB3 协议专项、手机端 HTTP Playwright 浏览回归测试）：全部通过。
  - `emulator`（Android TV API 30 模拟器全量主套件 `339/339` 通过 + 隔离专项批 `41 + 1 + 1 + 1 + 20 + 21` 全部通过；含手机端 HTTP 直接输入凭据与 `/tmdb/test` 404 回归、详情单排真实线路名回归、MP4/HLS/DASH/MKV 真实首帧解码、3003 错误与 STALE 保护、Spider 多站点隔离与进程重启恢复、H-078/H-088/H-085/H-086/WebDAV 字幕去重与无黑底验证）：全部通过。
  - `diagnostic-api28` & `diagnostic-api34`：API 28 / API 34 手机 HTTP 诊断 ZIP 导出、脱敏及 SHA-256 校验通过。
  - `startup-api31`：Android 12+ 启动 V13 字标动画与焦点落点验证通过（`force-stop` 首帧 `112 ms`/主屏 `6330 ms`，`configured-offline` 首帧 `110 ms`/主屏 `5544 ms`）。
  - `tmdb-abba`：同 AVD 基线 `70c7ec36` 对照候选 `b8a59607` 通过（`activity_to_first_draw_ms` `-111.0 ms`，`activity_to_home_ms` `-296.5 ms`，`cached_navigation_11_transitions_ms` `-10.0 ms`）。
- **离线静态门禁通过**：`check_static.py`、边界回归 `4/4`、原生边界校验器 `14/14`、`fongmi-kernel/tests` `9/9`、JS 语法检查、`git diff --check` 全绿；根目录 GitHub Pages（`index.html`、`icon.svg`、`manifest.webmanifest`、`apple-touch-icon.png`）保持零改动。
- **真机验证通过**：暂无。TCL T7L Ultra、海信 C2、手机直输 WebDAV/SMB 密码与 TMDB Token、详情单排线路展示、真实玩偶哥哥/百度网盘 SVIP 扫码授权与起播、家庭 NAS 与真实 `http://www.饭太硬.net/tv` 全链路播放仍待真机逐项复验（受控环境结果不冒充真机）。

---

## 4. 尚未完成的问题及优先级

| 优先级 | 问题编号 / 主题 | 状态 |
| --- | --- | --- |
| **P0** | 问题 A：完整 FongMi 播放核心移植 | 外部依赖阻塞（见第 9 节），已采用可编译增强方案 `media3-ffmpeg-decoder:1.9.0+1` 并保留严格依赖门禁 |
| **P0** | 问题 B（H-069～H-072）：3003 容器错误、`STALE_EPISODE_SELECTION`、失败分类治理 | 代码已完成 + 受控测试通过（CI `48200601437`），真机待验证 |
| **P0** | 问题 C（H-073、H-079）：Spider 302 次重复初始化/仅 6 次复用、节点搜索慢与检出率低 | 代码已完成 + 受控测试通过（`SpiderWarmPool` + 并发调度），真机待验证 |
| **P0** | 问题 D：百度 SVIP 仅 200p/260p 与网盘二维码时长/重弹异常 | 代码已完成 + 受控测试通过（画质排序 + 原画保留 + 协同授权窗口），真实百度 SVIP 账号待实机验证 |
| **P0** | 问题 E（H-084）：个人库首次播放失败、HEVC/DTS-HD 解码兼容性及 1.25x 倍速回退 1.0x | 代码已完成 + 受控测试通过（`SwitchableAudioSink` + `FfmpegAudioRenderer` PCM 切换 + 诊断），TCL/海信真机待验证 |
| **P0** | 播放加载流程与首帧（H-080～H-083）：取消详情页播放旁转圈、点击集数立即进播放器 | 代码已完成 + 受控测试通过（`CLICK_TO_FIRST_FRAME` p50 `1236 ms`），真机待验证 |
| **P1** | H-074：遥控器跟手性、Compose 重组性能与冷启动 | 代码已完成 + 同设备 ABBA 通过（首帧 `-40 ms` / 11 次缓存切换 `-281.5 ms`），真机待验证 |
| **P1** | H-075～H-077：刮削能力、末路兼职 8 集 16 版本、恶搞之家多季映射、最近播放 TMDB 缺失 | 代码已完成 + 受控测试通过，真机待验证 |
| **P1** | 字幕黑底/重复与播放器长按快进/Back/无意义提示 | 代码已完成 + 受控测试通过（`deduplicate` + 无黑底 + 2s 双返窗口），真机待验证 |
| **P1** | H-078 & H-088：详情页剧集区 UI 改版与播放器多季双列选集面板 | 代码已完成 + 受控测试通过（含 `detail.png` 白药丸 CTA 实图与 D-pad 测试），多季双列真机/截图复验待补 |
| **P1** | H-085～H-087：取消独立运行授权弹窗、手机扫码改 HTTP、设置输入优化 | 代码已完成 + 受控测试通过（API 28/30/34 + Playwright 浏览器回归），Safari 实机扫码待验证 |
| **P1** | 第 16 节诊断监控体系字段补齐 | 代码已完成 + 受控导出校验通过（严格脱敏） |

---

## 5. 当前开发位置

- **当前位置**：已完成 **0.4.70-alpha（versionCode 74）** 真机反馈专项修复，并通过完整 CI 回归（交付 Commit `b8a59607b3727a7ef123bb92503a5fe262fb630f`，CI Run `48314730000` 全绿）：
  1. **手机扫码端恢复凭据直接输入 & 移除所有 TMDB 连通性测试按钮**：`LanConfigServer.kt` / `center.html` / `center.js` / `LanConfigDialog.kt` 恢复已配对局域网会话直接输入个人媒体库（WebDAV/SMB）密码与 TMDB Token（编辑留空保持原密码，不记录日志、不回显密钥）；删除手机端「检测 TMDB 连通性」与 `/tmdb/test` 及电视端「检测 TMDB 图片服务」按钮；手机端保存 TMDB Token 后直接刷新刮削与个人媒体库元数据。
  2. **详情页合并为单排线路并显示真实线路名**：`HerrinDiscoveryUi.kt` 新增 `discoveryRouteLabel` 与 `hasDiscoveryVisibleRoutes`，统一展示真实线路名（如 `优汐智1`、`优汐无限1`、`夸父原2`，无名时兜底 `线路 N`）；`MainActivity.kt` 当多源发现已渲染线路栏时隐藏旧版 `DetailLineRow`，彻底消除非 TMDB 详情页两排重复线路与焦点冲突。
  3. **玩偶哥哥（网盘 Spider）播放与扫码授权全链路修复**：
     - `MainActivity.kt`：修复点击播放立即进播放器时 Spider 播放 `LaunchedEffect` 抢跑在 `discoverySelection` 绑定之前导致秒退「暂时无法播放」的竞态；非 TMDB 影片也优先读取 `tmdbPlaybackRoutes.sourceFilm(film.id)`，防止丢失 `spiderOrigin`；恢复非 TMDB 路由并在详情页避免旧 Spider 刷新逻辑干扰多源发现。
     - `NativeFongMiRoute.java` & `NativeFongMiProxy.java`：恢复对 CatVod/网盘 JAR 常见 `?session=<token>?do=...` 拼接的严格校验兼容修复；支持网盘代理返回 `302` 重定向且流为 `null`（不再误判 `502`）；`FongMiExoPlayerFactory.kt` 允许本机代理 `http://127.0.0.1/proxy` 跨协议重定向至 `https://` CDN；`HerrinRemoteMediaProbe.kt` 为用户显式点播提供 5s/8s 放宽超时及跨源重定向保留 `Referer`（`Cookie`/`Authorization` 仍严格同源隔离）。
     - `SpiderRuntimeActivity.kt` & `TvBoxSpiderBridge.kt`：跟踪 `SpiderRuntimeActivity` 子对话框窗口焦点与前后台状态，兼容传统网盘 Spider 通过 `Init.run(() -> AlertDialog.show())` 异步弹出二维码后直接返回空串的场景，保持授权窗口存活并延长看门狗，扫码关闭后自动重试一次 `playerContent` 起播。
  - **下一轮精准续跑位置**：进入 TCL T7L Ultra / 海信 C2 真机安装 `0.4.70-alpha`（`HERRIN-TV-debug-diagnostic`，Artifact `16294557980`）实测验收，重点复验手机直接输入密码与 TMDB Token、详情页单排真实线路名、玩偶哥哥真实扫码授权与起播；如实机仍出现异常，优先导出手机端诊断 ZIP 并按诊断事件精准定位。

---

## 6. 已确认根因及源码证据

1. **B1（3003 容器错误）**：
   - `NativeFongMiProxy.java` L198–275：`rewriteHls` 仅预读 10 字节且只检查开头 `#EXTM3U`；对返回 200 状态但内容是 HTML 错误页、JSON 错误体、XML 错误页、单条跳转 URL 文本或空响应直接以 200 透传给 Media3 引发 `3003`。压缩 HLS（`Content-Encoding: gzip`）直接跳过重写。
   - `NativeFongMiRoute.java` L204：`validCaption` 使用 `!value.matches("[A-Za-z][A-Za-z0-9+.-]*:.*")` 拒绝所有含冒号的画质标签（如 `HDR:4K`），导致整个合法多画质数组被拒绝。
   - `HerrinRemoteMediaProbe.kt` L56–57：仅当 `PlaybackFormatRetry.needsInitialMimeProbe(address)` 为真时才回写检测到的 `declaredMime`，未将所有明确探测到的清单/容器 MIME 传给播放器，且 `AuthorizedPlaybackPanel.kt` 未在无明确扩展名的 3001–3004 失败时调用已有的 `PlaybackFormatRetry.nextMime`。
2. **B2（`STALE_EPISODE_SELECTION`）**：
   - `MainActivity.kt` L1772–1776 与 `HerrinSourceDiscovery.kt` L48–59：`hit.stillOwns` 在缓存恢复或 `previousLayout` 下严格比对 `lineTitle` 和 `savedTitle`。而 `HerrinDiscoveryCache.kt` L83–84 对 `lineEpisodeTitles` 使用 `label(..., "")`，当标题含 `[]`/`|` 等不在白名单的字符时被静默置空，回退到原始 `episode.title`（第 1 线路名）导致比对失败误触发 `STALE_EPISODE_SELECTION`。同时点击播放后若尚未绑定详情会重新触发详情拉取，缺乏稳定不可变请求快照。
3. **C1（302 次运行时初始化、仅 6 次复用）**：
   - `TvBoxSpiderBridge.kt` `TvBoxSpiderWorker.browseInSession`（L608–617）每次切换站点就调用 `detachLocked()` 关闭上一个站点的 `Spider`、`HttpHost` 与 `NativeFongMiProxy`，同一配置下多站点搜索无法保持温池；
   - `TvBoxSpiderRemote.kt` `browse()`（L980）在 `searchOnly=true` 时虽未递增 `configurationEpoch`，但 `SpiderSourceSession.beginBrowse()` 每次切换站点递增 `epoch` 并置空 `applied`，使前一个站点的已签名 `Film` 在下一轮 `details()`/`play()` 时 `ownsFilm()` 失效，迫使重新初始化和搜索。
4. **D（百度 SVIP 仅 200p/260p 与授权窗口）**：
   - `TvBoxSpiderBridge.kt` `SpiderVodCodec.bestQuality`（L198–206）在存在 `Cookie`/`Referer` 时要求候选画质与 `preferred.uri` 完全 `sameMediaOrigin`；网盘 260p 预览/本地代理与 4K 直链 CDN 往往不同 host，导致高清晰度变体被过滤，被迫使用低清首项！同时 `.take(8)` 与 `quality()` 关键词匹配不完整也导致 4K/原画标签未被识别。
5. **E2（H-084 个人库 1.25x 回退 1.0x）**：
   - `FongMiExoPlayerFactory.kt` 使用默认 `DefaultRenderersFactory` + `DefaultAudioSink` 且未禁止音频直通/offload，且未打包 FFmpeg 音频软解库。个人库 MKV 常含 AC3/EAC3/DTS/DTS-HD 等压缩音轨，Android TV AudioTrack 直通或 offload 不支持非 1.0x `SonicAudioProcessor` 变速，Media3 内部或平台在重新配置/缓冲时将 `PlaybackParameters.speed` 夹回 `1.0f`，触发 `onPlaybackParametersChanged` 导致 UI 自动回退。
6. **末路兼职 8 集 16 版本与最近播放 TMDB 缺失**：
   - `PersonalFilename.numberedVersion`（L50–60）要求父目录严格匹配纯清晰度标签 `qualityFolder`，若目录名为 `末路兼职 1080P` 或含字幕标签则失败，且 `PersonalMediaIndex.inferVersionCoordinatesInSnapshot` 仅在同一目录前缀查找参考季，跨清晰度兄弟目录无法关联。
   - `MainActivity.kt` L2468 后台补充 TMDB 详情时仅从 `tmdbBrowseIndex + tmdbTop250Films` 查找 `filmToEnrich`，遗漏 `recentIndexFilms` 与 `personalBrowseFilms`，且 `FilmMetadataEnrichment.mergeOfficialDetails` 未补齐 `genres`/`rating`/`title`/`category`。
7. **H-086（手机扫码 HTTPS 与过期提示）**：
   - `LanConfigServer.kt` 使用自签名 HTTPS（`LanTlsIdentity`）导致手机浏览器触发证书警告；`ConfigPairingSession.kt` 在 180s 到期瞬间即使 TV 已点确认也可能在下次 `/pair` 轮询拒绝 `claim`，且 `center.js` 刷新未优先恢复有效 `sessionStorage` 会话。

---

## 7. 尚未确认的推测

- TCL T7L Ultra 与海信 C2 对 `FfmpegAudioRenderer` 解码 DTS-HD / TrueHD 后输出多声道 PCM 的真实硬件兼容性与音频延时需实机验证。
- 百度网盘 SVIP 真实账号在真实第三方 Spider 插件下返回的 JSON 多画质字段具体形态与防盗链 Header 细节需实机抓包对照。

---

## 8. 已尝试且失败的技术方案

- `webhtv/webhtv@4e30ffaf`（Media3 `1.11.0-alpha01-fongmi`）：CI Run `43144759251` 审计缺少 `DecoderMode`、`DiscMenuController`、`SubtitleSelectionState`、`IsoDiscPreparation`、`PlayerView.setBackendPlayer`，**已拒绝**。
- `FongMi/media@release`（`2bc207851df311340767e913931ca7b28cab1794`）：源码检查缺少全部定制符号与 MPV 包装类，**已拒绝**。
- `FongMi/media@3c2cbe8ac742c2fe15eff52f03eeb3b1b648848d`：CI Run `43152499210` 编译出 ARM `.so`，但缺少 `MpvConfigFileInspector`、`MpvDecoderMode`、`MpvSubtitleContentLoader`、`MpvDrmSupport`，无法满足 `FongMi/TV@305dff2` ABI，**已拒绝**。

---

## 9. 外部依赖阻塞（问题 A 实证定论）

- **最新核验（2026-12-08）**：
  - `FongMi/TV` 固定基线 `305dff2`（5.8.7）以及上游最新 `cdc311120b`（5.9.3）均在 `app/build.gradle` 通过 `fileTree(dir: "libs", include: ["*.aar"])` 依赖私有未开源发布二进制的定制 `Media3`、`lib-mpvplayer`、`lib-decoder-ffmpeg`（公开仓库 `app/libs/` 仅含 `hook-release.aar` 和 `tvbus-release.aar`）。
  - `FongMi/Release` 仅提供签名 APK 产物（`5.9.3` 等），不提供 AAR 或对应源码清单；按合规与许可要求严禁反编译/提取 APK 冒充源码依赖。
  - **缺失的构建条件**：与 `FongMi/TV` 匹配的定制 Media3 AAR（含 `DecoderMode`、`DiscMenuController`、`SubtitleSelectionState`、`IsoDiscPreparation`、`PlayerView.setBackendPlayer`）以及匹配的 `lib-mpvplayer-release.aar`（含 `MpvConfigFileInspector` 等 4 个类）与 `lib-decoder-ffmpeg-release.aar`。
  - **保留门禁与替代兼容方案**：严禁删弱 `android-tv/fongmi-kernel/verify_dependencies.py`；生产端保持单播放器 `HerrinPlayerSession` + Media3 `1.9.4`，引入真实可追溯的开源 `org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1`（`jellyfin/jellyfin-androidx-media` `v1.9.0+1`）提供 FFmpeg 音频解码与倍速 PCM 兼容能力。

---

## 10. 最近测试及 CI 结果

- **最新通过的完整 CI**：`https://github.com/shawnhhh/aura-tv/actions/runs/48314730000`（对应代码交付 Commit `b8a59607b3727a7ef123bb92503a5fe262fb630f`；注：首次执行中 `startup-api31` 遇到 Maven Central 瞬时 `HTTP 429`，执行 `--failed` 重跑后全作业通过）
  - `verification-scope`: success
  - `debug`: success（离线门禁 + 全量 JVM 单元测试 + `lintDebug` + Debug APK + Samba SMB2/SMB3 专项 + Playwright 手机 HTTP 中心回归测试）
  - `emulator`: success（Android TV API 30 主套件 `339/339` + 隔离专项 `41 + 1 + 1 + 1 + 20 + 21` 全绿）
  - `diagnostic-api28`: success
  - `diagnostic-api34`: success
  - `startup-api31`: success（`force-stop` 首帧 `112 ms`/主屏 `6330 ms`，`configured-offline` 首帧 `110 ms`/主屏 `5544 ms`）
  - `tmdb-abba`: success（同 AVD 基线 `70c7ec36` 对照候选 `b8a59607`：`activity_to_first_draw_ms` `-111.0 ms`，`activity_to_home_ms` `-296.5 ms`，`cached_navigation_11_transitions_ms` `-10.0 ms`）
- **上一基线 CI**（历史对照）：`https://github.com/shawnhhh/aura-tv/actions/runs/48200601437`（`7c0725af`，`0.4.69-alpha`）

---

## 11. 最新 APK 信息

- **TV 全量实测诊断 APK（推荐实机安装校验，来自 CI Run `48314730000`）**：
  - Artifact：`HERRIN-TV-debug-diagnostic`（ID `16294557980`）
  - 下载链接：`https://github.com/shawnhhh/aura-tv/actions/runs/48314730000/artifacts/16294557980`
  - 文件与大小：`app-debug.apk`（`35,931,194` 字节，`versionCode = 74`，`versionName = "0.4.70-alpha"`）
  - APK SHA-256（`SHA256SUMS.txt` 与本地 `sha256sum -c` 双重核验）：`e3dc69448126568db4e50711e281b8ec0e2e9cdada80335b403bbf5c1d825547`
  - `SOURCE_COMMIT.txt`：`b8a59607b3727a7ef123bb92503a5fe262fb630f`
- **Debug 作业同源码构建 APK**（ID `16289344972`，`HERRIN-personal-library-debug-diagnostic`，同源重编时间戳不同）：
  - 下载链接：`https://github.com/shawnhhh/aura-tv/actions/runs/48314730000/artifacts/16289344972`
  - APK SHA-256：`25810f8016a97498099339355ece27d917a1afa7c72d36d122dfe380fe3482be`
- **默认验证影视源配置地址**：`http://www.饭太硬.net/tv`（IDN `http://www.xn--sss604efuw.net/tv`，本次保持受控 HTTP/IDN/图片尾部解码与协议测试，真实在线源链路仍待真机实网确认）。

---

## 12. 已确认 UI 及交互规范

- **V13 冷启动**：保持黑背景、居中 **HERRIN** 逐字消隐至 **H**、过渡首页，不因优化删除动画，支持跳过与减少动态效果偏好。
- **H-078 详情页剧集区与单排线路**：白色圆角主播放按钮（黑图标黑字含真实季集与进度）、节点菜单下仅展示单排真实线路名（如 `优汐智1`、`夸父原2`，无名时兜底 `线路 N`）、横向纯文字季 Tab（选中白粗加底条、未选中灰字）、16:9 剧照卡片（中央播放图标、右下角黑底时长、`00:46/50:02` 进度、底部蓝色细进度条、`1. 碎片` 标题），不改背景/遮罩/色调/演职人员。
- **H-088 播放器选集面板**：左侧半透明深色面板，顶部标题与线路入口，多季双列（左季右集独立滚动，OK 切换季不打断播放、OK 集即播并关闭），单季隐藏季列收窄面板，当前播放集蓝色字，遥控器焦点白色圆角高亮。
- **H-085～H-087 手机与设置**：取消独立运行授权弹窗（应用即授权）；手机扫码改用纯 HTTP（经电视端确认配对的局域网会话支持直接输入个人媒体库密码与 TMDB Token，日志/状态接口严禁泄漏）；移除手机端与电视端所有 TMDB 连通性/图片服务测试按钮，保存 Token 后直接生效刮削；电视输入框焦点移动不弹键盘、仅 OK 进入编辑。

---

## 13. 下一步具体开发任务

1. **Batch 1**：接入 Jellyfin Media3 FFmpeg 解码器 + `SwitchableAudioSink` 解决 H-084 个人库倍速回退与首次播放；修复 `NativeFongMiProxy`/`NativeFongMiRoute`/`HerrinRemoteMediaProbe` 3003 错误；修复 `HerrinDiscoveryCache`/`stillOwns` stale 选集与 `attemptId` 快照；修复百度 SVIP 跨源降质与授权窗口。
2. **Batch 2**：实现 `SpiderWarmPool` 多站点复用与会话隔离、搜索调度优先级与并发优化、点击集数立即进入播放器与 `PlaybackResolutionCache`。
3. **Batch 3**：优化 `TmdbBrowseRails` 与详情焦点/重组性能；修复 `PersonalFilename`/`PersonalMediaIndex` 末路兼职 8 集 16 版本与恶搞之家多季；修复最近播放 TMDB 详情完整性；修复 WebDAV 字幕黑底与重复字幕。
4. **Batch 4**：落地 H-078 详情页剧集 UI、H-088 多季双列面板、H-085～H-087 手机 HTTP 扫码及设置优化、第 16 节诊断字段。
5. **Batch 5（已完成）**：同步 H-085/H-086/CMS 并发边界与播放器 Back/UI 去重测试，新增 `HerrinBatchP0FixesTest`、`NativeFongMiProxyTest` 与字幕去重单测，递增至 `versionCode = 73` / `0.4.69-alpha`，完整通过 `HERRIN P0 Serial Verification` Run `48200601437`（`7c0725af`）。
6. **Batch 6（已完成）**：恢复手机配对页直接输入个人媒体库（WebDAV/SMB）密码与 TMDB Token、彻底删除手机端与电视端 TMDB 连通性/图片服务测试按钮、合并详情页为单排真实线路名、修复玩偶哥哥（网盘 Spider）秒退竞态/代理 302 与跨协议重定向/异步二维码窗口保活，递增至 `versionCode = 74` / `0.4.70-alpha`，完整通过 `HERRIN P0 Serial Verification` Run `48314730000`（`b8a59607`）。
7. **后续实机验收**：按第 14 节对 TCL T7L Ultra、海信 C2、真实玩偶哥哥/百度 SVIP、真实家庭 NAS 与 `http://www.饭太硬.net/tv` 开展真机复验并导出诊断 ZIP 分析（若有新反馈，可直接依据本交接文档续跑）。

---

## 14. TCL T7L Ultra 与海信 C2 真机待验证事项

- 手机扫码 HTTP 配对后直接输入 WebDAV/SMB 密码与 TMDB Token（保存即触发刮削，确认无任何 TMDB 连通性测试按钮、密码/Token 编辑留空保持原值）。
- 详情页节点菜单下方仅显示单排真实线路名（如 `优汐智1`、`优汐无限1`、`夸父原2` 等），不再出现两排重复线路，遥控器焦点移动与选中状态正常。
- 玩偶哥哥（网盘 Spider）及百度网盘 SVIP 真实点击播放：验证不再秒退回详情页提示「暂时无法播放」、扫码授权二维码窗口正常弹出与保持、扫码关闭后自动起播与 4K 原画清晰度解码。
- 冷启动 V13 动画实机观感及首帧黑屏时长、遥控器跟手性同负载 ABBA 实机测量。
- 饭太硬等真实多仓/单仓 30+ 站点的 Spider 温池初始化时间、首节点就绪时间、全节点搜索耗时与真实出帧成功率。
- 个人库 WebDAV / SMB 4K HEVC Main10 + DTS / DTS-HD 首次播放、1.25x/1.5x/2.0x 真实倍速播放进度与音画同步、字幕无黑底无重复。
- 详情页 H-078 焦点/样式、播放器 H-088 多季双列选集、手机 Safari HTTP 扫码配对及诊断 ZIP 下载。

---

## 15. 长期开发与云端同步规范（永久生效，Codex / Gemini 通用）

1. **分支与 PR**：持续在 `codex/herrin-p0-live-playback-20261110` 与 Draft PR `#85` 开发；保持 `#85` Draft，不合并默认主分支、不强推、不另建无关 PR。
2. **分批提交与同步**：每完成一个重要开发批次即更新 `HANDOFF.md` 及相关问题台账，分批提交并推送至 GitHub，防止额度耗尽、会话中断或本地故障导致开发成果丢失。
3. **CI 触发控制**：中间开发批次遵循 `AGENTS.md` / `GEMINI.md` 规则保留 `[skip ci]`；完成主要开发任务后统一推送不含 `[skip ci]` 的交付 commit（含 `[device-audit] [dec05-audit]`）触发完整 GitHub Actions，持续检查 CI 并针对真实根因修复，避免机械重复构建。
4. **交付与干净工作区**：最终必须交付真实可用的 APK 下载链接、饭太硬配置地址（`http://www.饭太硬.net/tv`，IDN `http://www.xn--sss604efuw.net/tv`）、交付 Commit SHA 及 CI 链接，确保本地与 GitHub 远端同步且工作区干净。
5. **敏感信息与协作保护**：严禁上传密码、Token、Cookie、私人媒体地址及本地缓存（如 `__pycache__`、构建缓存）；因额度不足或中断停止前尽可能提交并推送已完成的安全修改与准确续跑位置；如发现远端存在其他 AI 的新提交，先检查差异并安全集成，不得覆盖其他开发成果。
