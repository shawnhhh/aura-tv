# HERRIN 技术交接给 Google Antigravity / Gemini

2026-12-23，Mac mini 本地仓库 `/Users/huaxia/Projects/Herrin`。用户已明确暂停功能开发和代码改动。本次交接只读核查，并更新文档。

## 从哪里接手

| 项目 | 当前状态 |
| --- | --- |
| 仓库和分支 | `shawnhhh/aura-tv`，`codex/herrin-p0-live-playback-20261110` |
| PR | [#85](https://github.com/shawnhhh/aura-tv/pull/85) 已从 GitHub 核实为打开的 Draft。继续沿用原分支和 PR |
| 应用源码最后提交 | `fdea469c95242702d6f1222953b130216ab822c9`，Profile 5 自动兼容首版，提交带 `[skip ci]`。核查时本地和远端同一提交。交接文档提交可能位于其后 |
| 工作区 | 交接前无暂存、无未跟踪文件。唯一未提交的应用改动为 `android-tv/app/src/main/java/tv/herrin/app/Profile5Renderer.kt`，21 行新增、1 行删除。未编译、未安装、未验收 |
| 未提交改动作用 | 显式转发 Media3 的 Java 默认监听方法，包括解码计数、视频尺寸、错误及编解码器事件。首帧仍由实际 EGL 换帧后发布。Kotlin `by listener` 没有生成这些默认方法的转发。它修的是事件丢失，实测再缓冲需要继续独立定位 |
| 本地补丁备份 | `.local-test-artifacts/handoff-20261223/profile5-event-forwarding.patch`，SHA-256 `da69b070ff2b2fc741b3a718aabb86b5d32c085777a3e203280c862c854daece`。已留在忽略目录。当前工作区已有同一改动，从干净的 `fdea469c` 恢复时才应用该补丁 |
| 版本与设备 | `0.4.81-alpha`，versionCode 85。Vidda C1 为 Android 9 / API 28 / ARM64，ADB `192.168.31.55:5555`，最近确认安装的是 `fdea469c` 同签名验证包。TCL T7L Ultra 本轮未连接、未测试 |

接手先读根目录 [AGENTS.md](../../../AGENTS.md)，运行 `git status --short --branch`、`git diff --cached`、`git diff` 和 `git log -12 --oneline`。保留这处本地改动。提交时保持原 PR Draft，禁止重置、强推或合并主分支。串行开发，继续用同一播放器和已确认的 UI。

## 《火遮眼》原文件的实测结论

经授权的饭太硬节点中搜索《火遮眼》，精确卡片 `card-tmdb-movie-1280738`。选择「玩偶哥哥｜4K弹幕」节点和「嘟嘟无限2」线路，按文件大小核对焦点。饭太硬配置地址为 `http://www.饭太硬.net/tv`。

| 原文件 | 最后有证据的构建 | Vidda 结果 |
| --- | --- | --- |
| 19.47 GB，`episode-6` | `f7071bf4` | HEVC 硬解 + FFmpeg EAC3。回退到零秒后 22.916 秒就绪，随后 149 个样本覆盖 5.058–749.430 秒，连续推进 744.372 秒，增加 17,788 视频帧和 23,262 音频缓冲，零再缓冲，最低可播 8.569 秒。通过原片头 OOM、160 秒和 588 秒卡点。入口等待仍偏长 |
| 19.95 GB，`episode-7` | `fdea469c` | 明文 `dvhe.05.06` 3840×2160 已选中，自动兼容路径实际输出到 1920×1080 显示面。点击至首帧 22.455 秒，播放器初始化到首帧 5.368 秒。约 10 秒时记录 `DV5_SDR_PRESENTED FRAMES=240 TABLES=6`。到约 17 秒后首次缓冲 14.834 秒，恢复约 1.925 秒又缓冲，随后脚本退出。未通过稳定播放，未完成颜色和拖动验证 |
| 2.90 GB，`episode-5` | `f7071bf4` | 同线路独立选择的对照文件。首帧 4.228 秒，连续 120.479 秒，视频增加 7,149 帧、音频增加 5,648 个缓冲，零再缓冲 |

19.95 GB 这轮视频计数一直为 0，音频和播放器位置有进展，GPU 直接统计确认画面已提交。第二次进入缓冲后，退出快照的播放器已分配字节约 15.5 MiB，可播余量 0。现有证据不足以把停顿归因于 GPU、解码器或网络；退出快照也不能单独证明是哪条轨先断。保留原文件、原授权和播放历史。用户要求自动兼容，最终流程里不加解码开关或手动选解码器的步骤。

### 原因、代码和接手顺序

1. 先核对未提交的回调改动，编译并用精确 19.95 GB 原文件复现。以 `DV5_SDR_PRESENTED`、`VIDEO_TRACK`、`RENDER_PROGRESS`、`PLAYBACK_STATE`、`PROXY_MEDIA_RANGE`、`STARTUP_PROGRESS`、`DV5_*_ERROR` 为证据。采集再缓冲前后的分轨样本时间、传输量、加载状态及 GPU 提交帧数，确认先停的是哪一层。以同一会话不少于 13 个进度点、至少 59 秒、每段音视频都增长且无再缓冲作为最低门槛。兼容路径还需用非黑帧或直接看电视确认颜色与运动，验证拖动、暂停和从播放器返回。记录真实等待时长。
2. `FongMiExoPlayerFactory.kt` 按平台渲染器、`Profile5Renderer.kt`、现有 SDR FFmpeg 视频渲染器排序。Profile 5 只用于明确识别的明文轨，在无原生 DV 解码器且有硬件 HEVC Main 10 时尝试。Vidda Mali-G52 的 GLES 3.2 和 `GL_EXT_YUV_target` 已实查，两组着色器链接通过。GPU 初始化、EGL 换帧、原始颜色、旋转/尺寸、原生兼容设备和保护轨仍需分开验证。现有 FFmpeg SDR Surface 不承担 Profile 5 的颜色解释。
3. `Profile5Rpu.kt` 检查 Annex B 元数据、CRC、参考帧和时间戳。渲染器以 HEVC Main 10 解码到私有 `SurfaceTexture`，`Profile5Surface.kt` 加载 `res/raw/profile5_*.glsl`，以 RPU 变换生成查找表，提交 SDR 到 PlayerView。实际首帧在 EGL swap 后通知。继续沿用原时钟、音轨、字幕和 provider 授权；保护轨和原生 Dolby Vision 有自己的路径。语法与颜色实现参考 [FFmpeg RPU](https://github.com/FFmpeg/FFmpeg/blob/master/libavcodec/dovi_rpudec.c) 和 [libplacebo 色彩处理](https://github.com/haasn/libplacebo/blob/master/src/shaders/colorspace.c)。当前不是覆盖所有 DV 配置的交付承诺。
4. 19.47 GB 原因是 MKV 视频块远早于对应音频，提前约 85 秒，填满 Media3 默认目标后会停读。初版磁盘队列能继续读，但片头曾 OOM。48 MiB 目标解决低堆压力，下一大组仍发生一次 51.181 秒再缓冲。随后 `PlaybackVideoSupport.kt` 接入 `MatroskaInterleave.kt` 的受限磁盘缓存和预读。明文单轨 HEVC + EAC3 才可进入，临时文件先解除目录项，最大 896 MiB。真实样本持续写入时才有额外加载宽限。不要直接给 Profile 5 放开队列条件，应先拿到再缓冲时的轨道证据。

## 其他 Batch 10～12 项目

| 工作项 | 已知结果 | 接手验收 |
| --- | --- | --- |
| B10 WebDAV FLAC / TCL EAC3 | `18867d97` 在 Vidda 的《苍穹浩瀚》S01E02 4K FLAC 5.1 从旧包每分钟 558 次容量不足降为本轮 0，连续 60.112 秒。FFmpeg FLAC、对 Android 9 不可靠 EAC3 解码器的回退和 TCL EAC3/JOC PCM 路径已有实现 | 用接手提交复测同集、同声道。TCL 接入后实测直通阻塞与 PCM 降级 |
| B11 HLS / 代理 / 1004 | 受限 HLS 子地址重写和 64 位 Content-Range 校验已合入。`18867d97` 的奶酪、光影各测试《哆啦A梦》与《穹顶之上》，四次都出帧，有一次再缓冲 | 复验两部两节点，区分代理拒绝、服务器失败、格式重试与轨道断供。《穹顶之上》为 TMDB 343700，《哆啦A梦》为 65733 |
| B11 网盘扫码 | 有监听准确归属和扫码返回后再次解析的实现。部分真实线路曾成功点播，尚缺「授权完成→同会话原版本持续播放」的完整验收 | 保留账号与授权，等用户实际完成所需扫码。关联同一会话，避免记录 QR 或令牌 |
| B12 搜索与 Spider | 《火遮眼》最近 `f7071bf4` 样本 31/31 已检查，其中 15 个实际执行、16 个缓存复用。13 个有条目、10 个可选、6 个超时、3 个失败。先前两节点大量详情为空或返回了其他 `vod_id`，并发 watchdog 仍会回收进程。旧对照重复主查询 25→8，`9b2f5757` 另一次为 3。缓存和点播抢占不同，无法当作纯耗时对比 | 用相同片目分开冷搜、缓存命中和点播并发。统计首节点、全节点、可选数、超时和重启。定位剩余详情失败，保留精确片名、年份、站点和 ID 核对 |
| B12 季、线路、集数 | `35dc3c54` 已将播放按钮绑定当前季集和线路，旧历史保留。旧版 full 复现过第一季卡片与播放按钮走向不同季 | 以《苍穹浩瀚》多季验证遥控选择、换线、续播和跨集 |
| B12 字幕 | 有当前播放代际、跨集匹配和脱敏异常导出。之前观察到在线字幕挂载，旧版 full 没有完成跨集断言 | 验证实际显示归属、两次切轨、跨集和异常记录 |
| B12 我的库与元数据 | 已将背景绑定个人索引，调整聚焦延时 240→120 ms、淡入 180→140 ms，并有海报请求合并。18867d97 的两卡往返背景已恢复对齐 | 用原配置验证高频 D-pad、快速换片和迟到图片，补量化耗时 |
| QA-01～05 | 13 类矩阵已接上真实业务断言。CAT-07 焦点、快进和返回，CAT-09 增量索引，CAT-11 断连恢复、诊断和撤销均有脚本。上一轮 `6ccf5ba7` 的 full 整体失败，最终候选未执行 full。真实扫码、索引增量缺观测时保持未验收 | 本轮可复用原库和 WebDAV。合成增量样片只在明确隔离的测试环境执行。CAT-11 的 LAN 配对不能替代 CAT-06 的网盘授权 |

台账和早期验证见 [Batch 10～12](BATCH-10-12.md)、[12 月 20 日报告](VIDDA-20261220.md)、[12 月 22 日报告](VIDDA-20261222.md) 及 [TCL 验收清单](../detail-player/TCL-H-ACCEPTANCE.md)。

## 关键提交和模块位置

| Git 提交 | 可从这里定位 |
| --- | --- |
| `9357ceb2`、`58c495a2` | 起始 R8 真机测试矩阵、搜索取消、解码器与路由基础 |
| `0c101f31`、`18867d97` | HLS 授权回调、真实播放器回退、个人库首次匹配和背景 |
| `221eb1ad`、`35dc3c54`、`a0d98da2`、`701279a3` | JNI 插件初始化、内容匹配、206 区间、诊断、worker 重绑定 |
| `e9b473ee`、`9b2f5757`、`f7071bf4` | MKV 临时缓存、低堆、真实样本加载宽限、长分组预读与回退后采样 |
| `fdea469c` | 明文 DV5 自动兼容候选、测试与图形转换 |

- 应用入口和授权点播见 `MainActivity.kt`、`HerrinFreshSpiderSelection.kt`。搜索和缓存见 `HerrinSourceDiscovery.kt`、`HerrinDiscoveryCache.kt`、`HerrinTvBoxSpiderSource.kt`。进程边界见 `TvBoxSpiderRemote.kt`、`TvBoxSpiderBridge.kt`、`SpiderActivationAccess.kt`、`SpiderNetworkTrace.kt`。前台播放锁前等待使用 `WAIT_FOR_SEARCHES`，只有请求尚未发给插件且同一授权有效时才重新取同一来源。
- 媒体入口见 `HerrinPlayerSession.kt`、`HerrinPlaybackAdapter.kt`、`FongMiExoPlayerFactory.kt`、`com/fongmi/android/tv/player/PlayerManager.kt`。授权媒体代理见 `nativeplayback/NativeFongMiRoute.java`、`NativeFongMiProxy.java`、`SpiderOwnedMedia.kt`、`SpiderMediaTransport.kt`。
- 音轨管理见 `SessionDecoders.kt`、`SwitchableAudioSink.kt` 和 `vendor/nextlib-video`。季集见 `SeasonEpisodes.kt`、`PlaybackHistory.kt`；字幕与用户操作见 `AuthorizedPlaybackPanel.kt`、`SubtitleClock.kt`、`OnlineSubtitleSearch.kt`、`RemoteHoldSeek.kt`；个人库和海报见 `PersonalLibrary.kt`、`HeroArtworkTransition.kt`、`FilmArtwork.kt`、`PosterRequestBudget.kt`。
- Android 是 `android-tv/` 内的 Kotlin / Compose 原生项目。保留根目录 GitHub Pages，遵循 [CatVod 许可与分发说明](../CATVOD_GPL.md) 和 [NextLib 说明](../../vendor/nextlib-video/README.md)。

## 构建、复测与数据保留

JDK 17，Gradle 8.9，AGP 8.7.3，Kotlin 2.0.21，Android SDK 35 / Build Tools 35.0.0，Media3 1.9.4。Mac 已缓存的 JDK、SDK、Gradle 和 `fixture.init.gradle` 在 `.local-test-artifacts/toolchain/`。原验证包为 `tv.herrin.app.vidda`，ARM64/ARMv7，R8 非 debuggable。本机签名摘要 `dda72b2941ec32c56b955b10c022dc1ef7f80a928b25aa57d3d6f541023e7c94`。正式包 `tv.herrin.app` 与 CI 包可能签名不同。

用户恢复开发后可执行以下命令。Mac 工具链环境设置应在运行前核对，`--install` 只用于同包名同签名的验证包。保留两包影视源、影视墙、WebDAV、网盘、收藏、历史。禁止卸载、清数据或给此验证包导入测试库。脚本的预检和完整参数见 [真机测试手册](DEVICE-TEST-MANUAL.md)。

```sh
cd android-tv
./gradlew :app:testDebugUnitTest --tests '*Profile5RpuTest*' --tests '*MatroskaInterleaveTest*'
./gradlew :app:assembleVidda :app:assembleDebug :app:lintDebug :app:testDebugUnitTest --continue
cd ..
python3 -B -m unittest discover -s scripts/device_test -t . -p 'test*.py'
adb devices -l
adb connect 192.168.31.55:5555
scripts/device-test.sh --serial 192.168.31.55:5555 --vidda-build --apk android-tv/app/build/outputs/apk/vidda/app-vidda.apk --preflight-only
# APK 的提交、包名、签名和 SHA-256 与本次候选对应后，再运行同签名升级
scripts/device-test.sh --serial 192.168.31.55:5555 --vidda-build --apk android-tv/app/build/outputs/apk/vidda/app-vidda.apk --install --suite smoke
scripts/device-test.sh --serial 192.168.31.55:5555 --vidda-build --apk android-tv/app/build/outputs/apk/vidda/app-vidda.apk --suite p0-media --title 火遮眼 --card card-tmdb-movie-1280738 --provider 玩偶哥哥 --line 嘟嘟无限2 --edition 19.95GB --duration 120
scripts/device-test.sh --serial 192.168.31.55:5555 --vidda-build --apk android-tv/app/build/outputs/apk/vidda/app-vidda.apk --suite full --title 穹顶之上 --card card-tmdb-tv-343700 --provider 光影 --library-title 苍穹浩瀚 --duration 60
```

精确电影版本测试从当前选中线路和有焦点的文件卡进入，进度判定在 `scripts/device_test/business.py`。测试后的 ZIP 导出和撤销由局域网配置服务提供。仓库文档只带脱敏统计和本机相对路径。原始诊断 ZIP、凭据、私有媒体地址、签名资料、构建缓存和截图留在本机。

## 自动化与 CI 的结论

- `fdea469c` 本机 19 项定向 JVM 通过，包括 Profile5 RPU、非保护轨筛选和 Matroska 测试；Debug 与 Vidda ARM R8 构建和 R8 冒烟通过。这些结果不包含未提交的监听改动。该代码提交跳过完整 CI。设备脚本单测最近为 25/25。
- `f7071bf4` 本机全量 990/995。5 项失败全部为需要真实 SMB 服务的 `SmbProtocolIntegrationTest`，本机出现连接拒绝。Linux 上的真实 Samba、JVM、Lint、APK、API 28/34 导出、API 31 启动和交付审计通过。
- `f7071bf4` 的 CI 整体失败。API 30 TV 模拟器中出现 `ORIGINAL_EMPTY_HOME_UI_DIAGNOSTIC`，等待 Compose 条件 15 秒超时；需针对原失败类及近期播放返回测试复查。ABBA 候选/基线构建遇到 Maven Central HTTP 429，未生成比较结果，随后上传步骤也失败。失败日志本地为 `.local-test-artifacts/handoff-20261223/ci-157699683621.log` 和 `ci-157714136931.log`。[整轮 CI](https://github.com/shawnhhh/aura-tv/actions/runs/51067436261) · [TV 模拟器](https://github.com/shawnhhh/aura-tv/actions/runs/51067436261/job/157699683621) · [ABBA](https://github.com/shawnhhh/aura-tv/actions/runs/51067436261/job/157714136931)
- 最终交付必须在确切源码提交上跑全套。使用 `[device-audit] [dec05-audit]` 启动统一验证，检查真实设备证据和失败 CI。保留现有断言，按根因复测。

## 本机 APK 与证据索引

以下包已用相邻的 `SOURCE_COMMIT.txt` 和 `SHA256SUMS.txt` 校验。它们是交接证据和复现候选。

| 本机相对路径 | SHA-256 | 用途 |
| --- | --- | --- |
| `.local-test-artifacts/delivery/f7071bf4/local/app-vidda.apk` | `62dcea96bf18eade330f20647f1f55b9f54bb8e498a4906d640ae052a78267aa` | 19.47 GB 长测通过的同签名 ARM R8 |
| `.local-test-artifacts/delivery/f7071bf4/local/app-debug.apk` | `32db3883cdccca6edd7bf2d77bd0224fe2cf1c8e2492552ba95cd0b88a8bac53` | 同源码 Debug |
| `.local-test-artifacts/delivery/fdea469c/local/app-vidda.apk` | `7f706dad68494ba38156497da93dd071a6b9f5991cea64243fd5eaf572f5990d` | 最近安装候选，19.95 GB 出画但仍再缓冲 |
| `.local-test-artifacts/delivery/fdea469c/local/app-debug.apk` | `f2b41bbe700407608a34ffd230c81e6d87044ceb839cfaa5b13173e1491b40fc` | 同源码 Debug |
| `.local-test-artifacts/delivery/f7071bf4/ci-arm/app-perf-arm.apk` | `88b87544c2ff4a13431fc4265cc21f247c7524c7da29bf0080614e537a253f9d` | CI ARM perf 独立产物，签名及包名核对后才可用于任何覆盖安装 |

- 19.95 GB 最新 `.local-test-artifacts/runs/dv22-auto1/`，检查 `diag.zip` 中的 `playback.jsonl`，22:00:45–22:01:54，按第 7 张卡片的会话聚合。配对导出、断连恢复和撤销均返回成功。
- 19.47 GB、2.90 GB 最新实测均在 `.local-test-artifacts/runs/fire22-f707/`。相应旧版本快照在 `fire22-9blong`、`fire22-e9zero`、`fire22-seek`。最后一次安装与冷启动见 `.local-test-artifacts/runs/fdea22-smoke/report.md`。上一轮失败 full 见 `.local-test-artifacts/runs/final85-full/report.json`。
- 可下载的 `f7071bf4` CI 工件包括 [ARM perf](https://github.com/shawnhhh/aura-tv/actions/runs/51067436261/artifacts/17552897584)、[ARM Vidda](https://github.com/shawnhhh/aura-tv/actions/runs/51067436261/artifacts/17554200442)、[Debug](https://github.com/shawnhhh/aura-tv/actions/runs/51067436261/artifacts/17552153695) 和 [报告](https://github.com/shawnhhh/aura-tv/actions/runs/51067436261/artifacts/17553462851)。本轮真机使用本机签名的 Vidda APK。
