# HANDOFF.md — HERRIN 跨 AI 唯一最新交接入口

> 2026-12-12 · 0.4.73-alpha / 77 · 以[本轮台账](android-tv/docs/detail-player/H-089-H-095-20261212.md)为准。基线 f299e502，Run 48806804883 已通过。H-089/090 见 1309805d，H-091 见 674be70e，H-095 见 b61a941b，H-092～094 见 af80603c。双包独立测试见 db5c48e4，等待最终流水线。保持首页、冷启动、搜索与 R8 优化冻结，真实网盘和电视验收待做。下方 0.4.72 及更早记录仅作历史参考。

> 本文件作为 Codex、Gemini 及后续 AI 接手 HERRIN Android TV 项目的唯一最新状态入口。历史台账参见 [android-tv/docs/detail-player/PROGRESS.md](android-tv/docs/detail-player/PROGRESS.md)、[android-tv/docs/detail-player/H-20261202-TCL-HISENSE.md](android-tv/docs/detail-player/H-20261202-TCL-HISENSE.md)、[android-tv/docs/detail-player/H-20261205-PLAYBACK-AND-SEARCH.md](android-tv/docs/detail-player/H-20261205-PLAYBACK-AND-SEARCH.md) 与 [android-tv/docs/detail-player/TCL-H-ACCEPTANCE.md](android-tv/docs/detail-player/TCL-H-ACCEPTANCE.md)。

---

## 1. 当前分支与 Commit

- **仓库**：`shawnhhh/aura-tv`
- **当前分支**：`codex/herrin-p0-live-playback-20261110`
- **PR 状态**：`#85`（Draft，保持不合并主分支、不强推、不另建 PR）
- **当前已验证 APK 交付 Commit**：待本轮 CI 验证完成回填（上一全绿基线：`a503fc30f81bdc97b70351ffe60c91185274a961`，CI Run `48576276464`）
- **当前构建版本**：`versionCode = 76`，`versionName = "0.4.72-alpha"`（见 [android-tv/app/build.gradle.kts](android-tv/app/build.gradle.kts)）

---

## 2. 核心架构与关键源码位置

| 模块 | 关键源码路径 |
| --- | --- |
| 入口与主路由状态 | [MainActivity.kt](android-tv/app/src/main/java/tv/herrin/app/MainActivity.kt)、[TmdbScreenState.kt](android-tv/app/src/main/java/tv/herrin/app/TmdbScreenState.kt)、[FocusIdTracker.kt](android-tv/app/src/main/java/tv/herrin/app/FocusIdTracker.kt) |
| 单播放器与 Exo/Media3 工厂 | [HerrinPlayerSession.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPlayerSession.kt)、[HerrinPlaybackAdapter.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPlaybackAdapter.kt)、[FongMiExoPlayerFactory.kt](android-tv/app/src/main/java/tv/herrin/app/FongMiExoPlayerFactory.kt)、[SwitchableAudioSink.kt](android-tv/app/src/main/java/tv/herrin/app/SwitchableAudioSink.kt)、[PlayerManager.kt](android-tv/app/src/main/java/com/fongmi/android/tv/player/PlayerManager.kt)、[ExoMediaSourceFactory.java](android-tv/app/src/main/java/com/fongmi/android/tv/player/exo/ExoMediaSourceFactory.java)、[MediaItemFactory.kt](android-tv/app/src/main/java/com/fongmi/android/tv/player/media/MediaItemFactory.kt) |
| 播放器界面、在线字幕与跳过片头 | [AuthorizedPlaybackPanel.kt](android-tv/app/src/main/java/tv/herrin/app/AuthorizedPlaybackPanel.kt)、[KernelMinimalControls.kt](android-tv/app/src/main/java/tv/herrin/app/KernelMinimalControls.kt)、[PlayerControlBar.kt](android-tv/app/src/main/java/tv/herrin/app/PlayerControlBar.kt)、[PlayerControlMenu.kt](android-tv/app/src/main/java/tv/herrin/app/PlayerControlMenu.kt)、[OnlineSubtitleSearch.kt](android-tv/app/src/main/java/tv/herrin/app/OnlineSubtitleSearch.kt)、[SkipIntroDetector.kt](android-tv/app/src/main/java/tv/herrin/app/SkipIntroDetector.kt)、[SkipIntroStore.kt](android-tv/app/src/main/java/tv/herrin/app/SkipIntroStore.kt)、[SkipIntroOverlay.kt](android-tv/app/src/main/java/tv/herrin/app/SkipIntroOverlay.kt)、[PlaybackSelectionDialog.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackSelectionDialog.kt)、[RemoteHoldSeek.kt](android-tv/app/src/main/java/tv/herrin/app/RemoteHoldSeek.kt)、[PlaybackBackGate.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackBackGate.kt)、[PlaybackSubtitlePresentation.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackSubtitlePresentation.kt) |
| 代理、路由与媒体探针 | [NativeFongMiProxy.java](android-tv/app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiProxy.java)、[NativeFongMiRoute.java](android-tv/app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiRoute.java)、[NativeFongMiHls.java](android-tv/app/src/main/java/tv/herrin/app/nativeplayback/NativeFongMiHls.java)、[HerrinRemoteMediaProbe.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinRemoteMediaProbe.kt)、[PlaybackFormatRetry.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackFormatRetry.kt)、[MediaProbePrefix.kt](android-tv/app/src/main/java/tv/herrin/app/MediaProbePrefix.kt)、[MediaLoopbackProxy.kt](android-tv/app/src/main/java/tv/herrin/app/MediaLoopbackProxy.kt) |
| Spider 进程、会话与授权弹窗 | [TvBoxSpiderBridge.kt](android-tv/app/src/main/java/tv/herrin/app/TvBoxSpiderBridge.kt)、[TvBoxSpiderRemote.kt](android-tv/app/src/main/java/tv/herrin/app/TvBoxSpiderRemote.kt)、[SpiderSourceSession.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderSourceSession.kt)、[SpiderRuntimeActivity.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderRuntimeActivity.kt)、[SpiderAuthorizationHost.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderAuthorizationHost.kt)、[SpiderAuthorizationProtocol.kt](android-tv/app/src/main/java/tv/herrin/app/SpiderAuthorizationProtocol.kt)、[FongMiParsePlayback.kt](android-tv/app/src/main/java/tv/herrin/app/FongMiParsePlayback.kt) |
| 多站点搜索调度与缓存 | [HerrinSourceDiscovery.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinSourceDiscovery.kt)、[HerrinDiscoveryNodes.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinDiscoveryNodes.kt)、[HerrinDiscoveryCache.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinDiscoveryCache.kt)、[HerrinTvBoxSpiderSource.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinTvBoxSpiderSource.kt)、[SelectedSpiderPlayback.kt](android-tv/app/src/main/java/tv/herrin/app/SelectedSpiderPlayback.kt) |
| 个人媒体库、SMB/WebDAV 与刮削 | [PersonalLibrary.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalLibrary.kt)、[PersonalMediaIndex.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalMediaIndex.kt)、[PersonalFilename.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalFilename.kt)、[PersonalMediaMatching.kt](android-tv/app/src/main/java/tv/herrin/app/PersonalMediaMatching.kt)、[HerrinPersonalPlaylistBuilder.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPersonalPlaylistBuilder.kt)、[HerrinPersonalPlaybackGate.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinPersonalPlaybackGate.kt)、[HerrinSmbSessions.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinSmbSessions.kt) |
| 详情 UI 与浏览性能 | [DetailPlayLabel.kt](android-tv/app/src/main/java/tv/herrin/app/DetailPlayLabel.kt)、[SeasonEpisodeCard.kt](android-tv/app/src/main/java/tv/herrin/app/SeasonEpisodeCard.kt)、[SeasonEpisodes.kt](android-tv/app/src/main/java/tv/herrin/app/SeasonEpisodes.kt)、[TmdbBrowseRails.kt](android-tv/app/src/main/java/tv/herrin/app/TmdbBrowseRails.kt)、[FilmMetadataEnrichment.kt](android-tv/app/src/main/java/tv/herrin/app/FilmMetadataEnrichment.kt)、[StartupWordmarkView.kt](android-tv/app/src/main/java/tv/herrin/app/StartupWordmarkView.kt)、[StartupPresentation.kt](android-tv/app/src/main/java/tv/herrin/app/StartupPresentation.kt)、[HerrinWordmarkSplash.kt](android-tv/app/src/main/java/tv/herrin/app/HerrinWordmarkSplash.kt) |
| 手机扫码配置与诊断导出 | [LanConfigServer.kt](android-tv/app/src/main/java/tv/herrin/app/LanConfigServer.kt)、[LanConfigDialog.kt](android-tv/app/src/main/java/tv/herrin/app/LanConfigDialog.kt)、[ConfigPairingSession.kt](android-tv/app/src/main/java/tv/herrin/app/ConfigPairingSession.kt)、[LanSourceImport.kt](android-tv/app/src/main/java/tv/herrin/app/LanSourceImport.kt)、[center.html](android-tv/app/src/main/assets/config/center.html)、[center.js](android-tv/app/src/main/assets/config/center.js)、[DiagnosticExport.kt](android-tv/app/src/main/java/tv/herrin/app/DiagnosticExport.kt)、[PlaybackTermination.kt](android-tv/app/src/main/java/tv/herrin/app/PlaybackTermination.kt) |
| 完整 FongMi 内核门禁与 R8 性能构建 | [fongmi-kernel/README.md](android-tv/fongmi-kernel/README.md)、[dependencies.json](android-tv/fongmi-kernel/dependencies.json)、[verify_dependencies.py](android-tv/fongmi-kernel/verify_dependencies.py)、[stage_dependencies.py](android-tv/fongmi-kernel/stage_dependencies.py)、[proguard-rules.pro](android-tv/app/proguard-rules.pro) |

---

## 3. 已完成事项及实际证据（待回填 0.4.72-alpha CI / 上一全绿基线 `a503fc30` / CI Run `48576276464`）

- **本地已通过验证（`0.4.72-alpha` Batch 8）**：
  - 6 项强制离线门禁全绿：`check_static.py`、边界回归 `4/4`、原生边界校验器 `14/14`、`fongmi-kernel/tests` `9/9`、JS 语法检查、`git diff --check`；根目录 GitHub Pages 资产保持零改动。
  - JVM 单元测试 `904/904` 通过（含新增 5 项 `HerrinBatch8FixesTest` 覆盖 `SwitchableAudioSink` `CODE=1004`、`OnlineSubtitleSearch` BOM/HTML 拦截/格式探测与轨道 ID、`SpiderSourceSession` 顺序刷新与 `WordmarkFrameClock` 交接；仅 5 项需 Samba `smbd` 的 `SmbProtocolIntegrationTest` 交由 CI `debug` 执行）。
  - `:app:compileDebugAndroidTestKotlin`、`:app:compilePerfKotlin`、`:app:lintVitalPerf`、`:app:lintDebug` 全绿。
- **上一完整 CI 基线（`a503fc30` / Run `48576276464`）**：`verification-scope`、`debug`、`emulator`（`424/424`）、`diagnostic-api28`、`diagnostic-api34`、`startup-api31`、`tmdb-abba` 全绿。
- **真机验证通过**：暂无。TCL T7L Ultra 对 `0.4.72-alpha` 4 项定向根因修复（详情搜节点、在线字幕防崩溃与秒切、播放直接左右快进、独立线程 SurfaceView 60fps 冷启动）仍待实机复验（受控环境结果不冒充真机）。

---

## 4. 尚未完成的问题及优先级

| 优先级 | 问题编号 / 主题 | 状态 |
| --- | --- | --- |
| **P0** | 问题 A：完整 FongMi 播放核心移植 | 外部依赖阻塞（见第 9 节），已采用可编译增强方案 `media3-ffmpeg-decoder:1.9.0+1` 并保留严格依赖门禁 |
| **P0** | 问题 B（H-069～H-072）：3003 容器错误、`STALE_EPISODE_SELECTION`、失败分类治理 | 代码已完成 + 受控测试通过，真机待验证 |
| **P0** | 问题 C（H-073、H-079）：详情页搜不出节点（`:spider` 协作取消误杀进程 + 并发 `BROWSE`/`SEARCH` 竞争 + 锁外快照 `epoch` 失效） | `0.4.72-alpha` 已根因修复（公平读写锁 `runtimeRwLock` + 协作取消 200ms/350ms + 锁内刷新 `effectiveInvocation` + 2 路稳定并发 + 脱敏 `DETAIL` 进程退出诊断），本地全绿，待 CI 与真机复验 |
| **P0** | 问题 D：百度 SVIP 仅 200p/260p 与网盘二维码时长/重弹异常 | 代码已完成 + 受控测试通过，真实百度 SVIP 账号待实机验证 |
| **P0** | 问题 E（H-084）：4K MKV + 6ch FLAC `CODE=1004` 崩溃与在线字幕加载/切换异常 | `0.4.72-alpha` 字节码实证定位 Media3 1.9.4 `DefaultAudioSink.handleBuffer` L897 `ByteBuffer` 身份断言崩溃，在 `SwitchableAudioSink` 引入复用直接暂存缓冲根治；同步修复 `PlayerManager` 外部字幕优先选中、`OnlineSubtitleSearch` BOM/HTML 拦截/格式探测与 `file:///` 规范化、已挂字幕零重载瞬切与去重，本地全绿，待 CI 与真机复验 |
| **P0** | 播放加载流程与首帧（H-080～H-083）：取消详情页播放旁转圈、点击集数立即进播放器 | 代码已完成 + 受控测试通过，真机待验证 |
| **P1** | H-074：冷启动 V13 动画掉帧卡顿与 R8 性能包 | `0.4.72-alpha` 将 `StartupWordmarkView` 升级为独立 `HandlerThread`（`THREAD_PRIORITY_DISPLAY`）+ `Choreographer` 驱动的硬件加速 `SurfaceView`（`setZOrderOnTop(true)`），全程覆盖 `ComposeView` 初始化（1.1s）与 `Herrin()` 首帧构建（2.8s）零卡顿，待 `SplashExitCurtain` 同步两帧后无缝衔接淡出，本地全绿，待 CI 与真机复验 |
| **P1** | 播放器遥控器直接左右快进/后退无响应 | `0.4.72-alpha` 在 `AuthorizedPlaybackPanel` 改用 `PlacedFocusRequester` + 焦点保活 `LaunchedEffect`、将 `.onPreviewKeyEvent` 移至 `.focusable()` 前、优先分发活跃 `remoteHoldSeek` 重复/抬起事件并禁止 `SkipIntroOverlay` 抢占 D-pad 焦点，本地全绿，待 CI 与真机复验 |
| **P1** | H-075～H-077：刮削能力、末路兼职 8 集 16 版本、恶搞之家多季映射、最近播放 TMDB 缺失 | 代码已完成 + 受控测试通过，真机待验证 |
| **P1** | H-078 & H-088：详情页剧集区 UI 改版与播放器多季双列选集面板 | 代码已完成 + 受控测试通过，真机复验待补 |
| **P1** | H-085～H-087：取消独立运行授权弹窗、手机扫码改 HTTP、设置输入优化 | 代码已完成 + 受控测试通过（API 28/30/34 + Playwright 浏览器回归），Safari 实机扫码待验证 |
| **P1** | 第 16 节诊断监控体系字段补齐 | 代码已完成 + `0.4.72-alpha` 补齐 `DETAIL`（Spider 进程退出/绑定断开原因）与 `SUBTITLES` 在线字幕脱敏诊断 |

---

## 5. 当前开发位置

- **当前位置**：已完成 **0.4.72-alpha（versionCode 76）** 基于 TCL T7L Ultra `0.4.71-alpha` 实机诊断 ZIP（`9325d64a`）的 4 项根因修复与单元测试 `HerrinBatch8FixesTest`：
  1. **详情页搜不出节点根治（`TvBoxSpiderRemote.kt`、`MainActivity.kt`）**：
     - 诊断证据：首轮详情页 `:spider`（`pid=9576`）成功搜索 11 站（`PLAYABLE: 4`），随后并发搜索取消触发 `TvBoxSpiderService` 强杀进程、`searchExecutor`（4 线程）与 `BROWSE`/`Init.init`（`libftyguard_v8.so`）并发竞争；重建 `:spider` 后 `TvBoxSpiderBridge.browse()` 在 `requests.withLock` 外提前捕获 `sourceSession.snapshot()`，导致 1 号协程 `beginBrowse()` 递增 `epoch` 后 2～4 号协程在 3ms 内全数报 `NODE_ACTIVATE_ACTIVATE_FAILED`；且 `RuntimeDiagnostics.modules` 丢弃了 `"SPIDER"` 模块事件。
     - 修复：`TvBoxSpiderService` 引入公平读写锁 `ReentrantReadWriteLock(true)` 隔离 `BROWSE`（写锁）与 `SEARCH`（读锁、2 线程），并发搜索取消改为 200ms 协作检查仅对真卡死请求杀进程（兼容 `P0SpiderDeadlineRecoveryTest`）；`TvBoxSpiderBridge` 并发度调稳为 2、350ms 协作取消回收、`searchOnly=true` 在 `requests.withLock` 锁内刷新 `effectiveInvocation`/`originSecret`（受 `SpiderSearchAuthority` 保护），并向 `DETAIL` 模块上报脱敏进程退出诊断。
  2. **在线字幕加载/切换异常与 4K FLAC `CODE=1004` 播放崩溃根治（`SwitchableAudioSink.kt`、`OnlineSubtitleSearch.kt`、`PlayerManager.kt`、`HerrinPlaybackAdapter.kt`、`PlaybackTransport.kt`、`KernelMinimalControls.kt`、`PlayerControlMenu.kt`）**：
     - 诊断与字节码实证：反编译 Media3 1.9.4 `DefaultAudioSink.handleBuffer`（L897）证实 `checkArgument(inputBuffer == null || buffer == inputBuffer)` 在 Android 14 TCL T7L Ultra 播放 4K MKV + 6ch 48kHz FLAC（`c2.android.flac.decoder`）部分排空重试时，因 `MediaCodec.getOutputBuffer()` 返回新 `ByteBuffer` 包装实例而触发 `IllegalArgumentException`（`CODE=1004`），切字幕重载时高频复现；同时 `PlayerManager.restoreTrackSelection()` 会用旧偏好覆盖刚挂载的在线字幕，`OnlineSubtitleSearch` 未剥离 UTF-8 BOM/HTML 错误页且未做内容格式探测。
     - 修复：`SwitchableAudioSink` 新增可复用直接 `LITTLE_ENDIAN` 暂存缓冲（跨重试/异常保持完全一致的 `ByteBuffer` 引用，`flush`/`reset`/`release` 清理）；`OnlineSubtitleSearch` 剥离 UTF-8 BOM、拦截 HTML/JSON 错误页、按内容识别 VTT/ASS/SRT、规范 `file:///` URI、补充 SubtitleCat `Referer` 与 `SUBTITLES` 诊断；`PlayerManager` 新增 `pendingExternalSubtitleId`/`expectExternalSubtitleId`/`selectExternalSubtitleById` 确保外挂字幕优先选中；`HerrinPlaybackAdapter` & `KernelMinimalControls` 支持已挂字幕零重载瞬切、去重内置列表、区分搜索态与单项应用态并同步真实勾选状态。
  3. **播放时遥控器左右键直接快进/后退失效根治（`AuthorizedPlaybackPanel.kt`、`SkipIntroOverlay.kt`）**：
     - 诊断证据：`focus.jsonl` 显示 13/18 次播放中 `DPAD_LEFT`/`DPAD_RIGHT` 返回 `HANDLED=0`，主因 `playerRootFocus` 使用裸 `FocusRequester` 未做布局后附着保护、`.onPreviewKeyEvent` 置于 `.focusable()` 之后、活跃长按快进未在 `directRemoteReady` 前优先分发、`SkipIntroOverlay` 可被 D-pad 误抢焦点。
     - 修复：切换为 `PlacedFocusRequester` 并新增无弹窗时的焦点保活 `LaunchedEffect`；将 `.onPreviewKeyEvent` 提前至 `.focusable()` 之前；在检查 `directRemoteReady` 前优先处理活跃 `remoteHoldSeek` 的重复与抬起事件；为 `SkipIntroOverlay` 增加 `.focusProperties { canFocus = false }`（按 OK 仍可直接跳过片头）。
  4. **冷启动 V13 字标动画卡顿根治（`StartupWordmarkView.kt`、`StartupPresentation.kt`、`HerrinWordmarkSplash.kt`、`MainActivity.kt`）**：
     - 诊断证据：`startup.jsonl` 显示主线程存在两处长冻结——`+884ms..+2097ms`（1.13s `ComposeView.setContent` 初始化）与 `+3987ms..+6870ms`（2.88s `Herrin()` 首帧构建），导致主线程 `View` 与 Compose `Canvas` 字标两度彻底定格。
     - 修复：`StartupWordmarkView` 重写为独立 `HandlerThread("herrin-wordmark-render", THREAD_PRIORITY_DISPLAY)` + `Choreographer` 驱动的硬件加速 `SurfaceView`（`setZOrderOnTop(true)`、`lockHardwareCanvas` + `lockCanvas` 兜底、`surfaceLock` 同步），并将 `StartupTiming` 加 `@Synchronized`；`ComposeView` 以 index `0` 挂载于其下，直到 `Herrin()` 首帧就绪且达到 V13 展示时长后，由 `SplashExitCurtain` 等待 2 帧同步相同进度再卸载 `SurfaceView` 执行平滑淡出。
  - **下一轮精准续跑位置**：推送 `0.4.72-alpha` 交付 commit 触发 `HERRIN P0 Serial Verification` 全量 CI，待全部作业全绿后下载核验 `HERRIN-TV-perf-r8` 与 `HERRIN-TV-debug-diagnostic` 双 APK 并交付。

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

- **最新通过的完整 CI**：`https://github.com/shawnhhh/aura-tv/actions/runs/48576276464`（对应代码交付 Commit `a503fc30f81bdc97b70351ffe60c91185274a961`，`0.4.71-alpha` / `versionCode = 75`，全部作业一次全绿）
  - `verification-scope`: success
  - `debug`: success（离线门禁 + 全量 `904/904` JVM 单元测试含 `HerrinBatch7FixesTest` + `lintDebug` + Debug APK + R8 `assemblePerf` 性能 APK + Samba SMB2/SMB3 专项 + Playwright 手机 HTTP 中心回归测试）
  - `emulator`: success（Android TV API 30 主套件 `339/339` + 隔离专项 `41 + 1 + 1 + 1 + 20 + 21` 共 `424/424` 全绿）
  - `diagnostic-api28`: success
  - `diagnostic-api34`: success
  - `startup-api31`: success（`force-stop` 首帧 `101 ms`/字标完成 `3196 ms`/主屏初始化 `3202 ms`/主屏 `6134 ms`；`configured-offline` 首帧 `86 ms`/字标完成 `2822 ms`/主屏初始化 `2834 ms`/主屏 `4928 ms`）
  - `tmdb-abba`: success（同 AVD 基线 `70c7ec36` 对照候选 `a503fc30`：`activity_to_home_ms` `-28.5 ms`，6 项测试全绿）
- **上一基线 CI**（历史对照）：`https://github.com/shawnhhh/aura-tv/actions/runs/48314730000`（`b8a59607`，`0.4.70-alpha`）

---

## 11. 最新 APK 信息

- **R8 性能版 APK（日常流畅度与冷启动帧率首选，来自 CI Run `48576276464`）**：
  - Artifact：`HERRIN-TV-perf-r8`（ID `16421636668`）
  - 下载链接：`https://github.com/shawnhhh/aura-tv/actions/runs/48576276464/artifacts/16421636668`
  - 文件与大小：`app-perf.apk`（`15 MB`，R8 混淆优化 + 资源压缩 + ART Baseline Profile，非 debuggable，使用标准 debug 密钥签名可直接覆盖升级，`versionCode = 75`，`versionName = "0.4.71-alpha"`）
  - APK SHA-256（`SHA256SUMS.txt` 与本地 `sha256sum` 双重核验）：`92914abfd4d2f3506919ba81307dac88a83bcf53ae6505c594269188f0e96ece`
  - `SOURCE_COMMIT.txt`：`a503fc30f81bdc97b70351ffe60c91185274a961`
- **TV 全量实测诊断版 APK（含完整调试与手机端诊断 ZIP 导出能力，来自 CI Run `48576276464`）**：
  - Artifact：`HERRIN-TV-debug-diagnostic`（ID `16424406665`）
  - 下载链接：`https://github.com/shawnhhh/aura-tv/actions/runs/48576276464/artifacts/16424406665`
  - 文件与大小：`app-debug.apk`（`35 MB`，`versionCode = 75`，`versionName = "0.4.71-alpha"`）
  - APK SHA-256（`SHA256SUMS.txt` 与本地 `sha256sum` 双重核验）：`150904ce6c5e9be68ee6580a6f164803b190457d002a8527a7960f34e5cc60a2`
  - `SOURCE_COMMIT.txt`：`a503fc30f81bdc97b70351ffe60c91185274a961`
- **默认验证影视源配置地址**：`http://www.饭太硬.net/tv`（IDN `http://www.xn--sss604efuw.net/tv`，本次保持受控 HTTP/IDN/图片尾部解码与协议测试，真实在线源链路仍待真机实网确认）。

---

## 12. 已确认 UI 及交互规范

- **V13 冷启动**：保持黑背景、居中 **HERRIN** 逐字消隐至 **H**、过渡首页，不因优化删除动画，支持跳过与减少动态效果偏好。
- **H-078 详情页剧集区与单排线路**：白色圆角主播放按钮（黑图标黑字含真实季集与进度）、节点菜单下仅展示单排真实线路名（如 `优汐智1`、`夸父原2`，无名时兜底 `线路 N`）、横向纯文字季 Tab（选中白粗加底条、未选中灰字）、16:9 剧照卡片（中央播放图标、右下角黑底时长、`00:46/50:02` 进度、底部蓝色细进度条、`1. 碎片` 标题），不改背景/遮罩/色调/演职人员。
- **H-088 播放器选集面板与增强交互**：左侧半透明深色选集面板；右侧字幕抽屉标题栏最右「在线搜索」按钮，搜得字幕紧跟内置字幕之后；观看时直接按 OK 暂停/恢复、直接按左右键 ±10s/长按加速快进（按 下键 打开底部控制栏）；首次按返回弹出底部居中浅色胶囊「再按一次退出播放」，2s 内第二次返回退出；片头窗口右下角高亮白药丸「跳过片头」，按 OK 跳过。
- **H-085～H-087 手机与设置**：取消独立运行授权弹窗（应用即授权）；手机扫码改用纯 HTTP（经电视端确认配对的局域网会话支持直接输入个人媒体库密码与 TMDB Token，日志/状态接口严禁泄漏）；移除手机端与电视端所有 TMDB 连通性/图片服务测试按钮，保存 Token 后直接生效刮削；电视输入框焦点移动不弹键盘、仅 OK 进入编辑。

---

## 13. 下一步具体开发任务

1. **Batch 1**：接入 Jellyfin Media3 FFmpeg 解码器 + `SwitchableAudioSink` 解决 H-084 个人库倍速回退与首次播放；修复 `NativeFongMiProxy`/`NativeFongMiRoute`/`HerrinRemoteMediaProbe` 3003 错误；修复 `HerrinDiscoveryCache`/`stillOwns` stale 选集与 `attemptId` 快照；修复百度 SVIP 跨源降质与授权窗口。
2. **Batch 2**：实现 `SpiderWarmPool` 多站点复用与会话隔离、搜索调度优先级与并发优化、点击集数立即进入播放器与 `PlaybackResolutionCache`。
3. **Batch 3**：优化 `TmdbBrowseRails` 与详情焦点/重组性能；修复 `PersonalFilename`/`PersonalMediaIndex` 末路兼职 8 集 16 版本与恶搞之家多季；修复最近播放 TMDB 详情完整性；修复 WebDAV 字幕黑底与重复字幕。
4. **Batch 4**：落地 H-078 详情页剧集 UI、H-088 多季双列面板、H-085～H-087 手机 HTTP 扫码及设置优化、第 16 节诊断字段。
5. **Batch 5（已完成）**：同步 H-085/H-086/CMS 并发边界与播放器 Back/UI 去重测试，新增 `HerrinBatchP0FixesTest`、`NativeFongMiProxyTest` 与字幕去重单测，递增至 `versionCode = 73` / `0.4.69-alpha`，完整通过 `HERRIN P0 Serial Verification` Run `48200601437`（`7c0725af`）。
6. **Batch 6（已完成）**：恢复手机配对页直接输入个人媒体库（WebDAV/SMB）密码与 TMDB Token、彻底删除手机端与电视端 TMDB 连通性/图片服务测试按钮、合并详情页为单排真实线路名、修复玩偶哥哥（网盘 Spider）秒退竞态/代理 302 与跨协议重定向/异步二维码窗口保活，递增至 `versionCode = 74` / `0.4.70-alpha`，完整通过 `HERRIN P0 Serial Verification` Run `48314730000`（`b8a59607`）。
7. **Batch 7（已完成）**：落地 TCL T7L Ultra 真机诊断与 3 张参考图全部 10 项需求——冷启动 60fps 延后主屏挂载、`FocusIdTracker` 零重组焦踪与 R8 性能构建 `HERRIN-TV-perf-r8`、4 路并发温池搜索与 5.5s 软超时保活、网盘/多季匹配恢复玩偶哥哥节点、修复 `502`/`PARSER_WEB`/4K `CODE=1004` 播放错误、直接遥控器暂停/快进与等比流畅加速快进、在线字幕搜索、首返「再按一次退出播放」提示、三层「跳过片头」，递增至 `versionCode = 75` / `0.4.71-alpha`，完整通过 `HERRIN P0 Serial Verification` Run `48576276464`（`a503fc30`）。
8. **后续实机验收**：按第 14 节对 TCL T7L Ultra、海信 C2、真实玩偶哥哥/百度 SVIP、真实家庭 NAS 与 `http://www.饭太硬.net/tv` 开展真机复验并导出诊断 ZIP 分析（若有新反馈，可直接依据本交接文档续跑）。

---

## 14. TCL T7L Ultra 与海信 C2 真机待验证事项

- 安装 R8 性能版（`HERRIN-TV-perf-r8`）实测冷启动 V13 字标动画是否顺滑无冻结，以及首页/分类/详情/选集 D-pad 切换跟手性。
- 详情页多源并发搜索速度与全节点检出率，重点确认玩偶哥哥等网盘节点是否快速加载并能正常弹出清晰二维码扫码授权、起播高画质。
- 此前报「暂时无法播放」的在线节点与个人库 WebDAV 4K 视频是否恢复正常播放（不再出现 `CODE=1004` 或代理误报 `502`）。
- 播放中无需先展开底部弹窗，直接按遥控器 OK 立即暂停/恢复、直接按左右键立即 ±10s 与长按高速快进（确认长按全片快进速度充足且不因缓冲中途卡停），按 下键 展开底部控制栏。
- 字幕抽屉标题栏最右点击「在线搜索」，确认免登录搜出字幕紧跟内置字幕显示，选中后不黑屏不重建播放器直接叠加生效。
- 播放中首次按返回键底部居中显示「再按一次退出播放」，2s 内再按一次立即退出播放。
- 剧集/带章节 MKV 播放片头窗口期右下角弹出「跳过片头」白药丸，按 OK 一键跳过；无章节/无社区库剧集在首集手动快进片头后，后续剧集自动记忆并弹出「跳过片头」。
- 个人库 WebDAV / SMB 4K HEVC Main10 + DTS / DTS-HD 1.25x/1.5x/2.0x 倍速与音画同步、手机 Safari HTTP 扫码配对与诊断 ZIP 下载（需用 `HERRIN-TV-debug-diagnostic`）。

---

## 15. 长期开发与云端同步规范（永久生效，Codex / Gemini 通用）

1. **分支与 PR**：持续在 `codex/herrin-p0-live-playback-20261110` 与 Draft PR `#85` 开发；保持 `#85` Draft，不合并默认主分支、不强推、不另建无关 PR。
2. **分批提交与同步**：每完成一个重要开发批次即更新 `HANDOFF.md` 及相关问题台账，分批提交并推送至 GitHub，防止额度耗尽、会话中断或本地故障导致开发成果丢失。
3. **CI 触发控制**：中间开发批次遵循 `AGENTS.md` / `GEMINI.md` 规则保留 `[skip ci]`；完成主要开发任务后统一推送不含 `[skip ci]` 的交付 commit（含 `[device-audit] [dec05-audit]`）触发完整 GitHub Actions，持续检查 CI 并针对真实根因修复，避免机械重复构建。
4. **交付与干净工作区**：最终必须交付真实可用的 APK 下载链接、饭太硬配置地址（`http://www.饭太硬.net/tv`，IDN `http://www.xn--sss604efuw.net/tv`）、交付 Commit SHA 及 CI 链接，确保本地与 GitHub 远端同步且工作区干净。
5. **敏感信息与协作保护**：严禁上传密码、Token、Cookie、私人媒体地址及本地缓存（如 `__pycache__`、构建缓存）；因额度不足或中断停止前尽可能提交并推送已完成的安全修改与准确续跑位置；如发现远端存在其他 AI 的新提交，先检查差异并安全集成，不得覆盖其他开发成果。
