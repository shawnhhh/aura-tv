# HANDOFF.md — HERRIN 跨 AI 唯一最新交接入口

> 2026-12-25（Antigravity / Gemini 4 Neon XHigh · Vidda C1 实机反馈专项修复与交付完成）· 交付源码 [8fd597bf8ea17dde27aae376508583af5bf186f7](https://github.com/shawnhhh/aura-tv/commit/8fd597bf8ea17dde27aae376508583af5bf186f7)，全量回归 [HERRIN P0 Serial Verification Run 51810928059](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059) **8/8 作业全绿**（JVM **1,010/1,010**、TV 全套 **364/364**、`delivery-audit` 双包 **6/6**、Lint 0 错误、API 28/31/34、TMDB ABBA 全通）。基于 `a754624f` 解决用户 12 张 Vidda C1 实拍反馈，详见 [Vidda C1 实机定位与验收报告（2026-12-25）](android-tv/docs/device-testing/VIDDA-20261225.md)：(1) **全模块与个人库海报/大图/分集剧照慢**：新增 `PosterHttpTransport.kt`（共享 OkHttp HTTP/2 + `PreferIpv4Dns` 绕开 Vidda C1 联通 IPv6 丢包黑洞）、扩充 `PosterRequestBudget`（6 Tile / 2 Hero）、`decodeSlot=2` 与磁盘缓存上限 600 项，Vidda C1 实机海报 `NETWORK_MS` P90 由 `10,825 ms` 降至 `1,349 ms`、Max 由 `22,587 ms` 降至 `2,828 ms`、超时 `5 → 0`，《苍穹浩瀚》分集剧照与演员头像即时出图；(2) **开屏期全模块预加载**：`BrowseAndEpisodePreload.kt` 补齐 `综艺`/`纪录片` + `Top 250` 及个人库并发预热，`MainActivity.kt` 在 `startup.networkReady` 就绪即于开屏期启动，`NetworkArtworkFetcher` 节流由 `320 ms` 调优至 `50 ms`，Vidda C1 冷启动直切 `纪录片`/`Top250`/`综艺`/`动漫`/`我的` 全部零空白占位；(3) **找节点慢与播放起播慢（实证非 DV5 导致）**：`OkDns.java` IPv4 优先、`SpiderNetworkTrace` `InheritableThreadLocal` + `OkHttp.java` 搜索期 4s 拦截器、`TvBoxSpiderRemote.kt` 前台 `WAIT_FOR_SEARCHES` 主动软取消并发搜索（`BEFORE_PLAY` 由 `5,600 ms` 降至 `7–58 ms`，保留不可中断插件 `3.5 s` 回收契约）、`HerrinSourceDiscovery` `liveDetails` 扩至 180s；(4) **《雪中悍刀行》橘猫 `线路P1` `CODE=3002` 不可播**：`HerrinRemoteMediaProbe.kt` + `SpiderMediaTransport.kt` 复用已验证的初始 `#EXTM3U` 清单（零二次 GET 消耗单次签名）并兜底异常 raw-gzip/BOM，Vidda C1 实机 `1920×816` `OMX.MS.AVC.Decoder` 硬解首帧 `894 ms` 流畅播放；(5) **根治详情页跨行焦点竞态与 `Herrin()` 闭包参数上限**：新增 `DetailFocusState`（将 `MainActivityKt` 最大闭包参数数降至安全 `251 <= 255`），修复 `DetailRegionFocus` / `DetailEpisodeFocus` 跨行滚动失焦竞态。已交付验证工件（`0.4.81-alpha / 85`）：[ARM R8 Perf（14.18 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17858892283)（ZIP SHA-256 `2a96c20081d4e42eee8b206e669ef95afcd6a9afd55874e6ef1f8f8c56563525`）、[全架构 R8 Perf（21.52 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17859730514)（APK SHA-256 `f686f1e463425acc6d644ea09a0ff8c72d963777dece8bed2564710878a0ee5d`）、[Vidda 隔离 ARM R8（16.03 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17859557750)（ZIP SHA-256 `f937768020c226f5a1587a7d11bc26839fdbea3723288471975521ae97c938fb`）、[Debug 诊断包（40.98 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17859536465)（APK SHA-256 `74d7b6a10868677c68258f20f0839fa04f9c713461d8eab387060eb78624a391`）。Vidda C1 实机已在 `36c156ae` 完成全部 4 项修复实测验收（当前电视处于休眠离线，本地已用匹配证书 `dda72b2941ec...` 编译好最终 `8fd597bf` 15 MB ARM R8 包待开机原地 `adb install -r` 同步）。**TCL T7L Ultra（TCL 98T7L）未连接/未测试**。

> 2026-12-24（Antigravity / Gemini 4 Neon XHigh 交付完成）· 交付源码 [a754624fe0bdacd765b231016da4cd9f52712b4e](https://github.com/shawnhhh/aura-tv/commit/a754624fe0bdacd765b231016da4cd9f52712b4e)，全量回归 [HERRIN P0 Serial Verification Run 51590709857](https://github.com/shawnhhh/aura-tv/actions/runs/51590709857) **8/8 作业全绿**（JVM **1,003/1,003**、TV 全套 **364/364**、`delivery-audit` 双包 **6/6**、Lint、API 28/31/34、TMDB ABBA 全通）。继承 `e3010e58`（[HANDOFF-ANTIGRAVITY-20261223.md](android-tv/docs/device-testing/HANDOFF-ANTIGRAVITY-20261223.md)），详见 [Vidda C1 实机定位与验收报告](android-tv/docs/device-testing/VIDDA-20261223.md)。已完成并实机验收：(1) **个人库剧集集数海报卡片更新不及时**：修复 `TvBoxCatalogSnapshot`/`HerrinTmdbDiscovery`/`PersonalMediaProjection`/`MainActivity` `tmdbTvId` 丢失、相邻季预加载与磁盘缓存快显，Vidda C1 实机《十二猴子》S1–S3 分集剧照、中文集名与时长即时渲染；(2) **剧集/综艺/纪录剧集外部节点季数错乱与漏站**：修复 `纪录片` 多集分类误拒、新增 `NodeSeasonProjection.kt` 聚合独立季命中与升序季 Tab、扩展 `SeasonEpisodes.kt` 中文数字季/综艺`期`/内嵌文件名识别与 `HerrinDiscoveryCache` v1→v2 无损迁移，Vidda C1 实机《克拉克森的农场》可用节点从 3 增至 8+，`橘猫`/`厂长`/`光影`/`奶酪`/`比特`/`瓜子` 均显示准确季数 Tab、对应线路与 TMDB 剧照；(3) **《火遮眼》19.95 GB DV5 实机复验与根因定论**：落盘 `Profile5Renderer.kt` 监听器转发修复并新增 `TRACK_PROGRESS` 分轨采样，Vidda C1 实机连续播放 **82.14 秒、0 次二次缓冲、1,932 帧（24.00 fps）、52 组 RPU SDR 映射、色彩自然**，`TRACK_PROGRESS` 证实 19.95 GB 音视频交错偏差 < 200ms（无需放宽 `MatroskaInterleave`）；(4) **根治模拟器与交付审计竞态**：新增 `PlaybackProgressReportPolicy.kt` 保留已就绪片源暂停拖动退出进度、`TvBoxSpiderRemote.kt` `flushPendingCloseOnMain()`、`MainActivity.kt` 墙钟超时+代际门禁与 `DetailRegionFocus`/`DetailEpisodeFocus` 可见目标同步聚焦。已交付验证 APK 工件：[ARM R8 Perf](https://github.com/shawnhhh/aura-tv/actions/runs/51590709857/artifacts/17771448730)（SHA-256 `30041b74a883faa54047949743ca6e11319240f21af2d577e3d36772d2e7f7d1`）、[全架构 R8 Perf](https://github.com/shawnhhh/aura-tv/actions/runs/51590709857/artifacts/17771647284)（SHA-256 `9d54afd8abcc9f17c254278f72a2c9285e217108c7278d51571fb404cdb50c93`）、[Vidda 隔离 ARM R8](https://github.com/shawnhhh/aura-tv/actions/runs/51590709857/artifacts/17772177832)（SHA-256 `c00ba7c944dd0323ccc3de288191ee7a38ab8566800429cd043d6659fe173262`）、[Debug 诊断包](https://github.com/shawnhhh/aura-tv/actions/runs/51590709857/artifacts/17770967979)（SHA-256 `139cda3ba46eb4eae0d36e6e332df824f87c7202f447f304ebd1f44e75aaae5b`）。**TCL T7L Ultra（TCL 98T7L）未连接/未测试**。

> 2026-12-23 · 用户已暂停功能开发，由 Google Antigravity / Gemini 接手。请从[本次完整交接](android-tv/docs/device-testing/HANDOFF-ANTIGRAVITY-20261223.md)恢复。应用源码最后提交为 `fdea469c`。唯一未提交的应用改动在 `Profile5Renderer.kt`，已保留。19.47 GB 已长测通过，19.95 GB 已自动出画但仍会缓冲，尚未验收。最新真机与 CI 状态以本次交接为准。

> 2026-12-22 · B10-08。f7071bf4 的 19.47 GB 在 Vidda 实测连续 744.372 秒无再缓冲。下一步同签名验证包复测嘟嘟无限2 第 7 张 19.95 GB，检查 DV5_SDR_PRESENTED、实际音视频增量及颜色。TCL 未连接。

> 2026-12-22 · B10-07。9b2f5757 片头不再 OOM，下一组音频到达前停顿 51.181 秒。增加长分组提前读取及回退采样修正。继续同签名 .vidda 复验 19.47 GB，另测 19.95 GB 的 DV5 与 2.90 GB 对照。

> 2026-12-22 · e9b473ee 的 19.47 GB 越过旧卡点，连续 125.549 秒，但片头另有 OOM，禁止交付。新增低内存播放缓冲目标及仅限 MKV 实际进度的有界等待，须用同签名 .vidda 复验片头与旧卡点。19.95 GB 的 Profile 5 仍不支持。TCL 未连接。

> 2026-12-22 · #85 续测。701279a3 的《火遮眼》19.47 GB 在 588 秒处复现音频断供，视频先行约 85 秒。已加明文单轨 MKV 限量临时缓冲、点播前等待搜索锁与分阶段统计。下一步在同签名 .vidda 上验证片头、卡点和 19.95 GB 的 DV5 选轨。保留配置。见 [真机报告](android-tv/docs/device-testing/VIDDA-20261222.md)。

> 2026-12-20 · 35dc3c54 已同步 #85。保留两包资料，只升级同签名 .vidda。修正 206 长度、跨季续播、缺省节点类型、搜索 HTTP 取消和指定版本的 60 秒断言。19.47 GB 已确认代理字节范围正确、首帧后音频样本断供，另有冷启动构造崩溃。19.95 GB 确认为 Vidda 未选中 DV5。全套仍待最终包复验，TCL 未连接。见 [真机报告](android-tv/docs/device-testing/VIDDA-20261220.md)。

> 2026-12-20 · 85 [Vidda 复测与两版本诊断](android-tv/docs/device-testing/VIDDA-20261220.md)。221eb1ad 同片 10 个可选节点，19.47 GB 首帧后 1004，19.95 GB 是设备未选中的 DV5。新增特定 EAC3 降级与节点恢复去重，需交付提交全量验证。

> 2026-12-20 [Vidda 复测](android-tv/docs/device-testing/VIDDA-20261220.md) · [台账](android-tv/docs/device-testing/BATCH-10-12.md)。18867d97 全部必跑 CI 通过，验证包同签名更新。WebDAV FLAC 4K 与四次 HLS 均已出帧。《火遮眼》两版本实测在 Spider 构造阶段中断。只更新本机同签名 .vidda，禁止清数据、卸载或向已配置的验证包导入测试库。TCL 未测试。

> 2026-12-19 [Batch 10～12 台账](android-tv/docs/device-testing/BATCH-10-12.md) · 84。候选 91d6611d 有 5 秒 Spider 回收超时、真机 HLS 502 与刷新来源崩溃，已修复并增加我的库背景同步。Vidda 验证包已有用户配置，务必保留，同签名更新。补正通用代理校验与首次个人匹配，定向 JVM 46/46，待交付包复验。TCL 未连接/未测试。

> 2026-12-19 [海信 Vidda C1 真机自动化测试体系落地与 P0 痛点实测定位](android-tv/docs/device-testing/VIDDA-C1-P0-REPORT-20261219.md)。基于 `436bdda2`（`0.4.79-alpha / 83` 生产代码零改动，零业务/UI 改动）。新建根目录 `.gitignore`、黑盒真机测试入口 [scripts/device-test.sh](scripts/device-test.sh)（支持 R8 非 debuggable 正式包免同签名 `androidTest`、免 `run-as` 局域网诊断导出、多 ABI 自动选包、v1/v2/v3 签名防清数据守卫、自动脱敏与 MD+JSON 报告）、[13 类回归矩阵与发版真机门禁](android-tv/docs/device-testing/REGRESSION-MATRIX-13.md)、[真机测试操作手册](android-tv/docs/device-testing/DEVICE-TEST-MANUAL.md) 与 [报告模板](android-tv/docs/device-testing/DEVICE-TEST-REPORT-TEMPLATE.md)。在已连接真机 **海信 Vidda C1 (`192.168.31.55:5555`, Android 9 / API 28, R8 `app-perf-arm.apk`)** 完成全部 3.0～3.6 实测（**TCL T7L Ultra / TCL 98T7L 明确标记「未连接/未测试」**），抓出 5 个高价值实锤根因：(1) 《苍穹浩瀚》S01 卡死源于 `OMX.google.flac.decoder` 32 KiB 固定缓冲小于 6ch FLAC 帧（34.3–34.8 KiB），2 分钟刷出 34,342 行 `InsufficientCapacityException` 并导致 20 次/秒 `BUFFERING↔READY` 震荡与 0.09 Mbps 停滞，同剧 S02E01 命中内置 `ffmpegLavc63.1.101` 跑满 48 Mbps 零抖动；(2) 详情页剧集仅出 2 站源于 `HerrinFilmIdentityMatch`/`HerrinSourceRelevance` 对中英混排/多季后缀标题过严（12/14～14/17 命中站被降级为 `POSSIBLE` 隐藏）且 `:spider` 并发超时 `Process.killProcess` 单次搜索自杀重启 4 次；(3) `光影`/`奶酪` `CODE=1004` 为本地代理未重写特定响应 `Content-Type` 与 HLS 清单内 `proxy://` 导致 `OkHttpDataSource.open: Malformed URL`；(4) `玩偶哥哥` 夸父原1/阿狸原2（含扫码登录后）仍命中 `SpiderOwnedMedia` `ADDRESS_LISTENER_UNATTRIBUTED` 拒放（而直链 `夸父智1` 正常 4K 出帧）；(5) 在线字幕 S01E01～S02E01 连切零崩溃但 `KernelMinimalControls` 与 Media3 音频解码重试异常未上报 `exceptions.jsonl`。待用户确认定位报告后进入下一轮批量修复。

> 2026-12-16 [0.4.79-alpha / 83 · 播放稳定、插件 Toast 拦截、跨集字幕、预加载与瘦身](android-tv/docs/detail-player/PLAYBACK-0.4.79.md)。继承 5d9c085d。交付源码 [cbed3dcb](https://github.com/shawnhhh/aura-tv/commit/cbed3dcbb9efe0b817580fceb36e9a754a19db1d)（[Run 49672328843](https://github.com/shawnhhh/aura-tv/actions/runs/49672328843)：JVM 968/968、Lint 0 错误、API 28/31/34 全绿、`delivery-audit` 双包 6/6 全绿、`tmdb-abba` 缓存切页快 1173 ms）。后续仅修两处测试辅助代码 `e8d4c70a`（生产代码零差异），[TV 全套复验 Run 49685258908](https://github.com/shawnhhh/aura-tv/actions/runs/49685258908) **364/364 通过**。完成海信诊断包 7 项修复：宿主 `com.github.catvod.utils.Notify` 静默拦截插件「此資源失敗」Toast；`DETAILS`/`PLAY`/二维码写锁隔离并发 `SEARCH` 并区分显式切站与后台 `searchOnly`；HLS 上限 4 MiB/误标二进制透传/`VideoBufferProgress` 字节宽限；跨集字幕剧名词干 `family` 与错剧过滤；Spider 主站优先+3 并发；四栏目与个人库分集剧照预加载；原生库压缩 + ARM 精简包 `HERRIN-TV-perf-r8-arm` 降至 **15.13 MiB**（全架构 R8 22.61 MiB）。TCL 与海信真机待验。

> 2026-12-15 [0.4.78-alpha / 82 · 统一解码兼容性](android-tv/docs/detail-player/PLAYBACK-0.4.78.md)。继承 4ed50293。20aa430a 引入媒体级解码恢复，c32a39b5 让音视频共用 FFmpeg。交付 d1aa9e70，双包九组均有首帧和音频输出，受控 4K 和重播通过。[全量 Run](https://github.com/shawnhhh/aura-tv/actions/runs/49418641938) JVM 963/963，TV 363/364。Maven 限流和多音轨 HEVC 测试提前结束导致原流水线失败，9f189041 [三系统定向验证](https://github.com/shawnhhh/aura-tv/actions/runs/49421089694) 68/68。与 0.4.72 同机对照首绘和连按均值较高，旧版签名不同。真实网盘、杜比视界、NAS、TCL 和海信待验。

> 2026-12-14 [0.4.77-alpha / 81 · 海信日志、双包核验与真机复测](android-tv/docs/detail-player/PLAYBACK-0.4.77.md)。继承 1a54b10e。8f1d7be8 处理重播、代理及缓冲时限，7ce0401d 修复 WebDAV 首次建库。fc1625f2 处理新节点等待、取消误判并交付。[Run 49315947432](https://github.com/shawnhhh/aura-tv/actions/runs/49315947432) 首次电视作业受 Maven 429 影响，定向复测后全部通过。JVM 959/959，TV 352/352，双包四组小样和 4K 测试均有两次独立视频首帧。[相同设备对照](https://github.com/shawnhhh/aura-tv/actions/runs/49334663268)中连按时间波动，最终焦点均正确。旧版签名不同。真实网盘、家庭 NAS、TCL 及海信待复测。

> 2026-12-14 [0.4.76-alpha / 80 · 诊断、双包交付和真机复测清单](android-tv/docs/detail-player/PLAYBACK-0.4.76.md)。继承 3cd4bcb5。347ac8e3、e10fef10、2d78e997 修复首次导入的失效代理与断连重入，处理视频未选轨、请求兼容及跨集字幕。d6b8cbf5 修复字幕恢复线程错误并交付。[Run 49188310302](https://github.com/shawnhhh/aura-tv/actions/runs/49188310302) 在 API 31 模拟器系统进程异常后定向复测，最终通过。JVM 949/949，TV 352/352，实际 Perf 与 Debug 四组通过。[与 0.4.72 同机对照](https://github.com/shawnhhh/aura-tv/actions/runs/49197953012)完成。签名与旧批次不同。真实网盘、TCL、海信均待验。

> 2026-12-13 [0.4.75-alpha / 79 · 诊断、交付和真机清单](android-tv/docs/detail-player/PLAYBACK-0.4.75.md)。继承 01b24490。60f0edbf 增加独立端口核验，395257f8 与 9be6db23 修复进程异常后节点复用和电影剧集预取，d662f063 实现字幕选择记忆并交付双包。[Run 49036996235](https://github.com/shawnhhh/aura-tv/actions/runs/49036996235) JVM 937/937、TV 350/350、实际双包四组通过。原 Run 唯一失败项为 API 28 测试夹具，3c488488 [定向复测 7/7 通过](https://github.com/shawnhhh/aura-tv/actions/runs/49037911890)。旧版签名不同。实网、TCL 和海信未验收。

> 2026-12-12 [0.4.74-alpha / 78 · 实机诊断、交付核验和复测清单](android-tv/docs/detail-player/PLAYBACK-0.4.74.md) 继承 48fffa1d。两份 0.4.73 日志合计 56 次选播，45 次 Spider 拒绝，含 25 次本机路径和 4 次参数拒绝。37918635 补兼容与结构诊断，8dfd2ff3 加入季集标题、本集字幕筛选与失败分类。[全量 CI 48964014802](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802) 通过，JVM 931/931、TV 347/347、双包受控实装四组全部通过。无法直接覆盖上轮 0.4.73。真实节点待复测。

> 2026-12-12 · 0.4.73-alpha / 77 · [上轮台账和验收清单](android-tv/docs/detail-player/H-089-H-095-20261212.md)记录 H-089 至 H-095 的开发、实测范围和签名。实际交付 APK 来自 685db7ea。新旧版本证书不同，不能直接覆盖此前的 0.4.72 Perf。

> 本文件作为 Codex、Gemini 及后续 AI 接手 HERRIN Android TV 项目的唯一最新状态入口。历史台账参见 [android-tv/docs/detail-player/PROGRESS.md](android-tv/docs/detail-player/PROGRESS.md)、[android-tv/docs/detail-player/H-20261202-TCL-HISENSE.md](android-tv/docs/detail-player/H-20261202-TCL-HISENSE.md)、[android-tv/docs/detail-player/H-20261205-PLAYBACK-AND-SEARCH.md](android-tv/docs/detail-player/H-20261205-PLAYBACK-AND-SEARCH.md) 与 [android-tv/docs/detail-player/TCL-H-ACCEPTANCE.md](android-tv/docs/detail-player/TCL-H-ACCEPTANCE.md)。

---

## 1. 当前分支与 Commit

- **仓库**：`shawnhhh/aura-tv`
- **当前分支**：`codex/herrin-p0-live-playback-20261110`
- **PR 状态**：`#85`（Draft，保持不合并主分支、不强推、不另建 PR）
- **最新交付源码**：[8fd597bf8ea17dde27aae376508583af5bf186f7](https://github.com/shawnhhh/aura-tv/commit/8fd597bf8ea17dde27aae376508583af5bf186f7)，[HERRIN P0 Serial Verification Run 51810928059](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059) 全绿（8/8 作业通过：JVM `1,010/1,010`、TV 全套 `364/364`、`delivery-audit` `6/6`、Lint 0 错误、API 28/31/34、TMDB ABBA）。
- 上轮交付源码 [a754624fe0bdacd765b231016da4cd9f52712b4e](https://github.com/shawnhhh/aura-tv/commit/a754624fe0bdacd765b231016da4cd9f52712b4e)，[HERRIN P0 Serial Verification Run 51590709857](https://github.com/shawnhhh/aura-tv/actions/runs/51590709857) 全绿（8/8 作业通过：JVM `1,003/1,003`、TV 全套 `364/364`、`delivery-audit` `6/6`）。
- 历史交付源码 [cbed3dcbb9efe0b817580fceb36e9a754a19db1d](https://github.com/shawnhhh/aura-tv/commit/cbed3dcbb9efe0b817580fceb36e9a754a19db1d)，[Run 49672328843](https://github.com/shawnhhh/aura-tv/actions/runs/49672328843)；纯测试辅助修正 [e8d4c70a42c63557bd2c98c92f67861e9afceb1c](https://github.com/shawnhhh/aura-tv/commit/e8d4c70a42c63557bd2c98c92f67861e9afceb1c) 通过完整 TV API 30 364/364 [Run 49685258908](https://github.com/shawnhhh/aura-tv/actions/runs/49685258908)（不改变 APK）。
- 上轮交付源码 [d1aa9e7054703e9b45782c911ea53bd7fc09d3b5](https://github.com/shawnhhh/aura-tv/commit/d1aa9e7054703e9b45782c911ea53bd7fc09d3b5)，[Run 49418641938](https://github.com/shawnhhh/aura-tv/actions/runs/49418641938)。
- 当前构建为 `versionCode = 85`，`versionName = "0.4.81-alpha"`，见 [android-tv/app/build.gradle.kts](android-tv/app/build.gradle.kts)。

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

## 3. 验收状态与历史基线

- 0.4.78 两个交付 APK 均验证九组受控音视频、失败回焦、同集重入、字幕及长按。默认解码路径各有 4 次视频软解、4 次音频软解。家庭设备的高码率软解和 HDR 仍待验证。

- 0.4.76 两个签名交付包通过独立驱动实装验证。TV 主套件已覆盖首配直接检索、首站初始化失败后继续搜索、播放失败回卡片和跨集字幕。实网、真机与旧数据迁移未验收。

- 0.4.75 实际双包在获准插件独立端口和原有代理资源后缀路径上均已到达首帧。Android 9 与 TV 覆盖字幕重开、换集、切回外挂和关闭记忆。真实插件归属、进程稳定性及家庭库仍待验证。

- 0.4.74 的两个交付 APK 均在受信代理资源路径上播放至首帧。API 28 与 30 已验证只返回本集，无匹配项时列表为空。真实网盘仍须逐项核对。
- 0.4.73 已完成代理、播放失败后焦点、长按、在线字幕和诊断修复。同源两包均在 API 30 上安装、回读比对，并通过受控双片源运行测试。第 10 节记录验证范围。
- TCL 上的 0.4.72 Perf 整体流畅度及节点搜索速度已获用户认可。继续冻结启动、首页、节点搜索策略、整体响应性能、既有 UI 及 R8 优化。下列项目为历史记录。

- **本地已通过验证（`0.4.72-alpha` Batch 8）**：
  - 6 项强制离线门禁全绿：`check_static.py`、边界回归 `4/4`、原生边界校验器 `14/14`、`fongmi-kernel/tests` `9/9`、JS 语法检查、`git diff --check`；根目录 GitHub Pages 资产保持零改动。
  - JVM 单元测试 `904/904` 通过（含新增 5 项 `HerrinBatch8FixesTest` 覆盖 `SwitchableAudioSink` `CODE=1004`、`OnlineSubtitleSearch` BOM/HTML 拦截/格式探测与轨道 ID、`SpiderSourceSession` 顺序刷新与 `WordmarkFrameClock` 交接；仅 5 项需 Samba `smbd` 的 `SmbProtocolIntegrationTest` 交由 CI `debug` 执行）。
  - `:app:compileDebugAndroidTestKotlin`、`:app:compilePerfKotlin`、`:app:lintVitalPerf`、`:app:lintDebug` 全绿。
- **早期 CI 记录（`a503fc30` / Run `48576276464`）**：`verification-scope`、`debug`、`emulator`（`424/424`）、`diagnostic-api28`、`diagnostic-api34`、`startup-api31`、`tmdb-abba` 全绿。
- 0.4.73 至 0.4.77 仍有真实源失败，分层结果见历次台账。0.4.78 的真实网盘、在线字幕服务、家庭 NAS、TCL 和海信待验。

---

## 4. 尚未完成的问题及优先级

| 优先级 | 问题编号 / 主题 | 状态 |
| --- | --- | --- |
| P0 | H-089 / H-090 | 0.4.78 统一授权节点及个人库的硬解、软解和同一媒体恢复，保留 0.4.77 代理修复。海信曾有杜比视界 Profile 5 无视频和一次 Profile 8 错误 4003。须按格式及设备分开复测。 |
| P0 | H-091 | 双包均已验证受控 400 后原卡片恢复、线路下移、换版本与同版本重播，真机多季及个人库组合待核对。 |
| P1 | H-092 / H-093 / H-094 | 保留 0.4.76 同渠道跨集和手动校准。0.4.78 受控时间轴和跨集恢复通过。上次海信家庭库未完成扫描，没有字幕事件，恢复库后再验证。 |
| P1 | H-095 | 双包 5/10/20 秒、取消、4K 远程组均通过，真实高码率家庭网络待验。 |
| **P0** | 问题 A：完整 FongMi 播放核心移植 | 外部依赖阻塞（见第 9 节），已采用可编译增强方案 `media3-ffmpeg-decoder:1.9.0+1` 并保留严格依赖门禁 |
| **P0** | 问题 B（H-069～H-072）：3003 容器错误、`STALE_EPISODE_SELECTION`、失败分类治理 | 代码已完成 + 受控测试通过，真机待验证 |
| **P0** | H-073、H-079 详情节点搜索 | 海信 6 次有首个可用节点，中位 4.644 秒，最慢 45.628 秒。修复同授权新增站点等待和取消误判，不改并发、调度及缓存。须用相同影片实测，检查空返回和进程退出。 |
| P1 | 电影与剧集预加载 | 首屏后恢复本地页，提前预取首行并在栏目进入时接续。首装与无缓存的等待时间待验证。 |
| **P0** | 问题 D：百度 SVIP 仅 200p/260p 与网盘二维码时长/重弹异常 | 代码已完成 + 受控测试通过，真实百度 SVIP 账号待实机验证 |
| **P0** | H-084 个人库 | 海信目录请求等待响应头超时，未提交媒体索引。0.4.77 复用验证目录，WebDAV 单次扫描仅允许一次读超时重试，电视和手机端均可重扫。家庭 NAS、4K MKV 与 6ch FLAC 待验。 |
| **P0** | 播放加载流程与首帧（H-080～H-083）：取消详情页播放旁转圈、点击集数立即进播放器 | 代码已完成 + 受控测试通过，真机待验证 |
| **P1** | H-074 冷启动与 R8 | 继承已验收的 0.4.72 方案。本轮仅做回归，未改动画或启动逻辑。 |
| **P1** | 方向键单击与长按 | 保留 10 秒单击、速度曲线和上限。本轮修复与验证详见 H-095。 |
| **P1** | H-075～H-077：刮削能力、末路兼职 8 集 16 版本、恶搞之家多季映射、最近播放 TMDB 缺失 | 代码已完成 + 受控测试通过，真机待验证 |
| **P1** | H-078 & H-088：详情页剧集区 UI 改版与播放器多季双列选集面板 | 代码已完成 + 受控测试通过，真机复验待补 |
| **P1** | H-085～H-087：取消独立运行授权弹窗、手机扫码改 HTTP、设置输入优化 | 代码已完成 + 受控测试通过（API 28/30/34 + Playwright 浏览器回归），Safari 实机扫码待验证 |
| **P1** | 第 16 节诊断监控体系字段补齐 | 代码已完成 + `0.4.72-alpha` 补齐 `DETAIL`（Spider 进程退出/绑定断开原因）与 `SUBTITLES` 在线字幕脱敏诊断 |

---

## 5. 当前开发位置

- 0.4.78 继承 4ed50293。见[本轮台账](android-tv/docs/detail-player/PLAYBACK-0.4.78.md)和[上轮台账](android-tv/docs/detail-player/PLAYBACK-0.4.77.md)。以下为早期历史。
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
  - 0.4.72 的交付构建 f299e502 已通过 Run 48806804883。

---

## 6. 已确认根因及源码证据

本轮已复现 NanoHTTPD 2.3.1 处理 HEAD 时仍发送媒体字节，下一次请求会将 MP4 内容误作 HTTP 状态行。见 NativeFongMiProxy.HeadersOnly 与 NativeFongMiProxyTest.headNeverLeaksMediaIntoNextRequestOnSameSocket。不能据此解释旧诊断中的每个 400、502、超时或路由拒绝。以下源码行号属于历史排查快照。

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

- [0.4.78 最终验证](android-tv/docs/detail-player/PLAYBACK-0.4.78.md#最终源码的验证)来自 d1aa9e70。JVM 963/963，Lint 0 错误、70 警告，TV 363/364 及 93 次前置和专项，API 31 启动通过。原流水线受 Maven 429 与多轨 HEVC 测试提前结束影响，保留失败状态。9f189041 修正测试后 API 28、30、34 [定向 68/68](https://github.com/shawnhhh/aura-tv/actions/runs/49421089694)。
- [交付包实装记录](android-tv/docs/detail-player/PLAYBACK-0.4.78.md#交付包实装)含受控故障、焦点、两次独立首帧、字幕、4K、弱网长按与诊断导出。
- [0.4.72 与 0.4.78 同机对照](android-tv/docs/detail-player/PLAYBACK-0.4.78.md#性能复核)使用 Debug 和模拟器，性能仍以电视实测为准。

- [0.4.76 最终验证](android-tv/docs/detail-player/PLAYBACK-0.4.76.md#最终源码的验证)来自 d6b8cbf5。JVM 949/949，Lint 0 错误、70 警告，TV 主套件 352/352 及 93 次前置和专项，API 28 为 8/8，API 34 为 13/13。API 31 首次采样因模拟器系统导航栏进程崩溃中断，同一 Debug 在新环境复测通过。全量 CI 最终成功。
- [交付包实装](android-tv/docs/detail-player/PLAYBACK-0.4.76.md#交付包实装)覆盖独立插件监听端口、远程 4K、失败返回与重播首帧、字幕、弱网长按及 ZIP。两包 16 次手势在预览期间均无 seek，12 次松开各一次，4 次取消均为零。
- [与 0.4.72 同机对照](android-tv/docs/detail-player/PLAYBACK-0.4.76.md#性能复核)中四项 Debug 均值未见变慢。真实节点与 R8 电视体感需另测。

**0.4.75 历史记录**

- d662f063 实际安装双包，独立插件服务与受控远程 4K 四组通过，含焦点、出帧、弱网长按、字幕及导出。JVM 937/937，Lint 0 错误、70 警告，TV 350/350 另有 92 次前置和专项，API 34 十二项及 API 31 启动通过。API 28 原 Run 因测试使用 AutoCloseable 失败，3c488488 仅修测试及台账，定向复测 7/7。原 Run 未全绿。
- [相对 0.4.72 的同机对照](android-tv/docs/detail-player/PLAYBACK-0.4.75.md#性能复核)已完成。首次绘制、首页及缓存切换均值降低，120 个遥控事件至获焦均值增加 163 ms，保留真机复核。

**0.4.74 历史记录**

- 8dfd2ff3 通过 JVM 931/931、Lint（0 错误、70 警告）、API 28 四项、API 34 十二项、TV API 30 主套件 347/347 和 92 次前置及专项、API 31 启动。[双包黑盒四项](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16613328101)全通过。模拟器汇总中的唯一致命异常[归属系统桌面](https://github.com/shawnhhh/aura-tv/actions/runs/48969360184)，未见 HERRIN 致命异常。

- [与 0.4.72 同机对照](https://github.com/shawnhhh/aura-tv/actions/runs/48970493241/job/150620449815)通过。新版两轮 Debug 均值中，首次绘制慢 8 毫秒，连按最终获焦慢 65 毫秒，到达首页快 213 毫秒，缓存切换快 175.5 毫秒。R8 真机表现待验。

**上一轮记录**

- 685db7ea 已通过 JVM 922/922、Lint（0 错误、70 警告）、API 28 两项、API 34 十二项、Perf 与 Debug 实际安装运行。独立驱动以 320×180 及远程 3840×2160、4,667,704,794 字节的受控片源分别检验回调、焦点、首帧、字幕、缓冲时长按和 ZIP。详见[运行报告](https://github.com/shawnhhh/aura-tv/actions/runs/48936301958/artifacts/16600669316)。
- 全量 CI 通过。TV API 30 主套件 345/345，另有 92 次前置及专项通过。API 31 核验同一 Debug SHA-256，强停与离线场景通过。相对已验收 f299e502 的[同机性能复核](https://github.com/shawnhhh/aura-tv/actions/runs/48942609835)通过，首次绘制与连续按键最终获焦均值略慢，首页及缓存切换均值更快。仅两轮 Debug 样本，不能证明 Perf 实机没有倒退。
- [先前交接记录](https://github.com/shawnhhh/aura-tv/blob/f299e502/HANDOFF.md)保留早期测试与交付详情。

---

## 11. 最新 APK 信息

- **0.4.81-alpha / 85（最新交付源码 `8fd597bf8ea17dde27aae376508583af5bf186f7`，[HERRIN P0 Serial Verification Run 51810928059](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059) 8/8 全绿）**：
  - [电视精简性能版 · ARM64/ARMv7（推荐装电视，14.18 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17858892283)（直链：[HERRIN-TV-perf-r8-arm.zip](https://nightly.link/shawnhhh/aura-tv/actions/runs/51810928059/HERRIN-TV-perf-r8-arm.zip) · ZIP SHA-256 `2a96c20081d4e42eee8b206e669ef95afcd6a9afd55874e6ef1f8f8c56563525` · CI 证书 `3cc4c47c4e83c3787e6d1bc0565e0a45169751763317272c961cc4cbdd6f7aae`）
  - [全架构 R8 性能版（21.52 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17859730514)（直链：[HERRIN-TV-perf-r8.zip](https://nightly.link/shawnhhh/aura-tv/actions/runs/51810928059/HERRIN-TV-perf-r8.zip) · APK SHA-256 `f686f1e463425acc6d644ea09a0ff8c72d963777dece8bed2564710878a0ee5d`）
  - [Vidda 隔离验证包 · ARM64/ARMv7（`tv.herrin.app.vidda`，16.03 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17859557750)（直链：[HERRIN-TV-vidda-r8-arm.zip](https://nightly.link/shawnhhh/aura-tv/actions/runs/51810928059/HERRIN-TV-vidda-r8-arm.zip) · ZIP SHA-256 `f937768020c226f5a1587a7d11bc26839fdbea3723288471975521ae97c938fb`）
  - [Debug 完整诊断版（40.98 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/51810928059/artifacts/17859536465)（直链：[HERRIN-personal-library-debug-diagnostic.zip](https://nightly.link/shawnhhh/aura-tv/actions/runs/51810928059/HERRIN-personal-library-debug-diagnostic.zip) · APK SHA-256 `74d7b6a10868677c68258f20f0839fa04f9c713461d8eab387060eb78624a391`）
  - 本机 Mac mini 持久化证书（`dda72b2941ec32c56b955b10c022dc1ef7f80a928b25aa57d3d6f541023e7c94`，与 Vidda C1 已装 `tv.herrin.app` 同签可原地无损升级）对应 15 MB ARM R8 包已就绪于本地 `android-tv/app/build/outputs/apk/perf-arm/app-perf-arm.apk`（SHA-256 `ba6bc5515604dc49c74abcaf900ec9d044ab3993bae27ff97f335745d9427c23`）。
- **历史 0.4.79-alpha / 83（交付源码 `cbed3dcb`，[Run 49672328843](https://github.com/shawnhhh/aura-tv/actions/runs/49672328843)）**：
  - [电视精简性能版 · ARM64/ARMv7（推荐装电视，15.13 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/49672328843/artifacts/16941988675)（直链：[HERRIN-TV-perf-r8-arm.zip](https://nightly.link/shawnhhh/aura-tv/actions/runs/49672328843/HERRIN-TV-perf-r8-arm.zip)）
  - [全架构 R8 性能版（22.61 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/49672328843/artifacts/16941424191)（直链：[HERRIN-TV-perf-r8.zip](https://nightly.link/shawnhhh/aura-tv/actions/runs/49672328843/HERRIN-TV-perf-r8.zip)）
  - [Debug 完整诊断版（44.13 MiB）](https://github.com/shawnhhh/aura-tv/actions/runs/49672328843/artifacts/16942677851)（直链：[HERRIN-personal-library-debug-diagnostic.zip](https://nightly.link/shawnhhh/aura-tv/actions/runs/49672328843/HERRIN-personal-library-debug-diagnostic.zip)）
- 三包同包名（`tv.herrin.app`）、同签（`38bd1a3570abd80a96313f8730852a3c38d4e2182d859d98f99b0b0bff70ef38`）、同源（`cbed3dcb`）、同版本（`0.4.79-alpha / 83`），归档有效期至 `2026-12-29`。完整字节数与 SHA-256 见 [PLAYBACK-0.4.79.md](android-tv/docs/detail-player/PLAYBACK-0.4.79.md#交付-apk-核验同源码-cbed3dcb同包名-tvherrinapp同签名证书)。与 0.4.78 临时证书不同，不能直接覆盖旧版，请先保留旧版数据或卸载后安装。
- **默认验证影视源配置地址**：`http://www.饭太硬.net/tv`（IDN `http://www.xn--sss604efuw.net/tv`，本次保持受控 HTTP/IDN/图片尾部解码与协议测试，真实在线源链路仍待真机实网确认）。

---

## 12. 已确认 UI 及交互规范

- **V13 冷启动**：保持黑背景、居中 **HERRIN** 逐字消隐至 **H**、过渡首页，不因优化删除动画，支持跳过与减少动态效果偏好。
- **H-078 详情页剧集区与单排线路**：白色圆角主播放按钮（黑图标黑字含真实季集与进度）、节点菜单下仅展示单排真实线路名（如 `优汐智1`、`夸父原2`，无名时兜底 `线路 N`）、横向纯文字季 Tab（选中白粗加底条、未选中灰字）、16:9 剧照卡片（中央播放图标、右下角黑底时长、`00:46/50:02` 进度、底部蓝色细进度条、`1. 碎片` 标题），不改背景/遮罩/色调/演职人员。
- **H-088 播放器选集面板与增强交互**：左侧半透明深色选集面板；右侧字幕抽屉标题栏最右「在线搜索」按钮，搜得字幕紧跟内置字幕之后；观看时直接按 OK 暂停/恢复、直接按左右键 ±10s/长按加速快进（按 下键 打开底部控制栏）；首次按返回弹出底部居中浅色胶囊「再按一次退出播放」，2s 内第二次返回退出；片头窗口右下角高亮白药丸「跳过片头」，按 OK 跳过。
- **H-085～H-087 手机与设置**：取消独立运行授权弹窗（应用即授权）；手机扫码改用纯 HTTP（经电视端确认配对的局域网会话支持直接输入个人媒体库密码与 TMDB Token，日志/状态接口严禁泄漏）；移除手机端与电视端所有 TMDB 连通性/图片服务测试按钮，保存 Token 后直接生效刮削；电视输入框焦点移动不弹键盘、仅 OK 进入编辑。

---

## 13. 下一步任务与历次批次

**下一轮（待用户确认 [VIDDA-C1-P0-REPORT-20261219.md](android-tv/docs/device-testing/VIDDA-C1-P0-REPORT-20261219.md) 后按「疑难问题优先、批量修复、统一回归」执行）**：
1. **Batch 10（P0 音频解码与卡顿根治）**：在 `FongMiExoPlayerFactory.kt` 将 `audio/flac`（尤其是 6ch/高码率 FLAC）优先路由至内置 `FfmpegAudioRenderer`（绕开 Android OMX 32 KiB 固定输入缓冲上限，彻底根治《苍穹浩瀚》S01 34k 行 `InsufficientCapacityException` 与 20 次/秒缓冲震荡）；同时对照 TCL 历史包评估 4K HDR + `audio/eac3` `PASSTHROUGH` 引发 `CODE=1003` 的降级/时钟保护，并将非终态音频解码/字幕捕获异常上报 `exceptions.jsonl`。
2. **Batch 11（P0 本地代理 `CODE=1004` 与网盘本地监听 `ADDRESS_LISTENER_UNATTRIBUTED`）**：修复 `NativeFongMiProxy.java` / `NativeFongMiHls.java` 对 `NanoHTTPD.Response` 及未声明 MIME 的 HLS 响应重写 `Content-Type` 与清单内 `proxy://`/未编码分片 URI（根治 `光影`/`奶酪` `Malformed URL`）；修复 `SpiderOwnedMedia.kt` 对插件后台线程/初始化期所开本机监听 socket 的归属识别（根治 `玩偶哥哥` 夸父原1/阿狸原2 `PROXY_ROUTE_REJECTED`）。
3. **Batch 12（P0 详情页搜索检出率与 `:spider` 并发稳定性）**：修复 `HerrinSourceRouter.kt` / `HerrinSourceRelevance.kt` / `ArtworkMetadataResolver.kt` 支持中英混排、多季区间与括号后缀标题匹配（释放被 `POSSIBLE` 隐藏的 12～14 个有效饭太硬节点）；移除 `TvBoxSpiderService` 单慢节点超时即 `Process.killProcess` 整进程自杀逻辑，改为任务级软超时/隔离以恢复温池复用并将全节点耗时压回 30–60s 内。
4. **Batch 13（统一回归与剩余真机用例补齐）**：完成上述修复后触发全量 CI + 在海信 Vidda C1（及待接入后的 TCL T7L Ultra）执行 R8 正式包回归；补齐 13 类矩阵中 `CAT-07`/`CAT-09`/`CAT-11(弱网)` 自动化脚本。

优先在海信复测同集重播、授权节点首结果、个人库扫描和跨集字幕，再对照 TCL。处理跨 CI 批次的签名连续性。下列为早期批次记录，继续冻结已验收性能项。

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

本轮操作步骤见[复测清单](android-tv/docs/detail-player/PLAYBACK-0.4.78.md#真机复测清单)，其余用例见[上轮验收清单](android-tv/docs/detail-player/H-089-H-095-20261212.md#本轮真机验收清单)。安装前确认签名和数据保留方案。
- 使用有效授权确认玩偶哥哥等网盘节点是否能完成授权并在原清晰度出首帧。
- 此前报「暂时无法播放」的在线节点与个人库 WebDAV 4K 视频是否恢复正常播放（不再出现 `CODE=1004` 或代理误报 `502`）。
- 播放中无需先展开底部弹窗，直接按遥控器 OK 立即暂停/恢复、直接按左右键立即 ±10s 与长按高速快进（确认长按全片快进速度充足且不因缓冲中途卡停），按 下键 展开底部控制栏。
- 字幕抽屉标题栏最右点击「在线搜索」，确认免登录搜出字幕紧跟内置字幕显示，选中后不黑屏不重建播放器直接叠加生效。
- 播放中首次按返回键底部居中显示「再按一次退出播放」，2s 内再按一次立即退出播放。
- 剧集/带章节 MKV 播放片头窗口期右下角弹出「跳过片头」白药丸，按 OK 一键跳过；无章节/无社区库剧集在首集手动快进片头后，后续剧集自动记忆并弹出「跳过片头」。
- 个人库 WebDAV / SMB 4K HEVC Main10 + DTS / DTS-HD 1.25x/1.5x/2.0x 倍速与音画同步、手机 Safari HTTP 扫码配对与诊断 ZIP 下载（优先验证 Perf，Debug 用于辅助定位）。

---

## 15. 长期开发与云端同步规范（永久生效，Codex / Gemini 通用）

1. **分支与 PR**：持续在 `codex/herrin-p0-live-playback-20261110` 与 Draft PR `#85` 开发；保持 `#85` Draft，不合并默认主分支、不强推、不另建无关 PR。
2. **分批提交与同步**：每完成一个重要开发批次即更新 `HANDOFF.md` 及相关问题台账，分批提交并推送至 GitHub，防止额度耗尽、会话中断或本地故障导致开发成果丢失。
3. **CI 触发控制**：中间开发批次遵循 `AGENTS.md` / `GEMINI.md` 规则保留 `[skip ci]`；完成主要开发任务后统一推送不含 `[skip ci]` 的交付 commit（含 `[device-audit] [dec05-audit]`）触发完整 GitHub Actions，持续检查 CI 并针对真实根因修复，避免机械重复构建。
4. **交付与干净工作区**：最终必须交付真实可用的 APK 下载链接、饭太硬配置地址（`http://www.饭太硬.net/tv`，IDN `http://www.xn--sss604efuw.net/tv`）、交付 Commit SHA 及 CI 链接，确保本地与 GitHub 远端同步且工作区干净。
5. **敏感信息与协作保护**：严禁上传密码、Token、Cookie、私人媒体地址及本地缓存（如 `__pycache__`、构建缓存）；因额度不足或中断停止前尽可能提交并推送已完成的安全修改与准确续跑位置；如发现远端存在其他 AI 的新提交，先检查差异并安全集成，不得覆盖其他开发成果。
