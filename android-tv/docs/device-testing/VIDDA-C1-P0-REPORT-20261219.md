# HERRIN 海信 Vidda C1 真机 P0 实测与根因定位报告（2026-12-19）

> 本报告基于 2026-12-19 在已连接真机 **海信 Vidda C1（`192.168.31.55:5555`）** 上实跑的 **R8 非 debuggable 正式性能包（`0.4.79-alpha / 83`）** 采集结果生成。全程未修改任何应用业务/UI 代码，未执行 `pm clear` 或卸载重装，未对 WebDAV 远端执行任何写/改/删操作；全部日志与报告已自动脱敏。
> **设备真实性声明**：**TCL T7L Ultra（TCL 98T7L）本轮「未连接/未测试」**（用户随对话上传的历史 `HERRIN-diagnostics.zip` 经 `device.json` 核验来自 TCL Smart TV Pro Android 14，仅作前置对照线索，不充当本轮 TCL 真机验收结果）。

---

## 一、3.0 环境与版本一致性预检

| 维度 | 实测核验结果 |
| --- | --- |
| 本地 Git 分支 / HEAD | `codex/herrin-p0-live-playback-20261110` / `436bdda23bebd686f8b97bc7e840b29272541c21`（相对交付源码 `cbed3dcb` 生产代码零差异） |
| Gradle 配置版本 | `versionName = "0.4.79-alpha"`，`versionCode = 83` |
| **海信 Vidda C1 (`192.168.31.55:5555`)** | **已连接实测** · `Hisense / VIDAA_TV / MT9669` · Android **9（API 28）** · `abilist = arm64-v8a,armeabi-v7a,armeabi` |
| 在机 `tv.herrin.app` 核验 | `0.4.79-alpha (83)` · `primaryCpuAbi = arm64-v8a` · `lastUpdateTime = 2026-12-16 22:21:09` · `flags = [HAS_CODE ALLOW_CLEAR_USER_DATA]`（**R8 非 debuggable 性能包**，`run-as` 不可用） |
| 在机包完整性与签名 | `15,867,434` 字节（`arm64-v8a`+`armeabi-v7a` 共 12 个 `.so`），APK SHA-256 `29ce22c1...cc3f5e`，v3 签名证书 SHA-256 `38bd1a35...ff70ef38`（与 `cbed3dcb` 交付包 `HERRIN-TV-perf-r8-arm` 逐字节一致，零重装保数据实测） |
| **TCL T7L Ultra（TCL 98T7L）** | **未连接/未测试** |

---

## 二、3.1 饭太硬源全节点并发搜索性能与覆盖率

### 2.1 配置拉取与站点结构
- **配置链路**：`http://www.饭太硬.net/tv` → IDN 转码 `http://www.xn--sss604efuw.net/tv`，UA `okhttp/3.15`；Vidda C1 实测 `WAREHOUSE_RESPONSE HTTP=200 MS=418`、`WAREHOUSE_PARSED MS=636`；在线响应为 `image/x-ms-bmp`（18,351 字节，`2409` 字节处 `**` 后 Base64 解包为 11,953 字节 JSON）。
- **站点分组（在线现网 49 站；Vidda C1 本地 12-16 缓存 50 站）**：
  - `type` 分布：**全部 49 站均为 `type=3`**（`type 0/1/4` 为 `0`）；
  - `api` 分布：**46 个 `csp_*Guard`（Java Spider）+ 3 个 `drpy2.min.js`（JS 脚本，详情页按 `PLAN_SITE_INACTIVE_SCRIPT` 跳过）**；
  - `searchable` 分布：**`searchable=1` 32 站、`searchable=0` 17 站**（缓存版 18 站，全部由 `HerrinDiscoveryNodes.eligibility` 正确拦截记为 `PLAN_SITE_SEARCH_DISABLED`，**未误纳入并发**）；
  - `quickSearch` 分布：`quickSearch=1` 24 站、`quickSearch=0` 23 站、未声明 2 站；但源码调用链路中一律发送 `SPIDER_SEARCH_FALSE`（未区分 `quickSearch=1`）；
  - **网盘类节点**：9～10 站（`MDrive`、`玩偶`、`seed/聚剧`、`JPan/易搜`、`ZPan/盘搜`、`YpanSo/盘她`、`BpanSo/盘他`、`UC/优汐`、`抠搜` 等）。

### 2.2 全节点搜索耗时拆解（Vidda C1 三部作品冷/温对比）

| 指标 | 《最后生还者》（`7b8041f2`，含个人库） | 《绝命毒师》（`a90f3f79`，纯外部源） | 《盗梦空间》（单电影） |
| --- | --- | --- | --- |
| 计划节点数 (`PLANNED`) | 31（1 个人库 + 30 Java） | 31（1 个人库 + 30 Java） | 31 |
| 首个节点就绪 (`DISCOVERY_FIRST_NODE`) | `729 ms`（命中个人库） | **`4,709 ms`** | ~5s |
| 全节点收敛总耗时 (`DISCOVERY_ALL_NODES_FINISHED`) | **`62,759 ms` (62.8s)** | **`76,200 ms` (76.2s)** | **`79,570 ms` (79.6s)** |
| Spider 初始化次数 / 复用次数 | 启动 30+ / 极低复用 | **启动 `33` 次 / 仅复用 `4` 次**（P50=`173ms` / P95=`1,831ms` / Max=`1,946ms`） | 同右 |
| 单节点搜索调用耗时 (`SEARCH_RETURNED`) | P50=`874ms` / P95=`5,534ms` / Max=`5,676ms` | 57 次调用：P50=`683ms` / P95=`5,200ms` / Max=`5,521ms` | — |
| 详情拉取耗时 (`DETAILS_EPISODES_RETURNED`) | — | 7 次：P50=`2,034ms` / P95=`9,689ms` / Max=`9,689ms` | — |
| 最终搜索命中 (`FOUND`) → 详情页可见 (`PLAYABLE`) | **17 站命中 → 仅 2 外部站可见（+1 个人库）** | **14 站命中 → 仅 2 站可见** | **8 站可见** |

### 2.3 Top 10 拖慢耗时节点及超时/报错/空结果清单（《绝命毒师》`a90f3f79` 实测）

| 排名 | 站点名 (`key` / `api`) | 激活耗时 | 搜索耗时（单次列表） | 累计耗时 | 原始命中 (`RAW`) | 最终归类与问题 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | `🌞光影┃不卡` (`光影` / `csp_T4Guard`) | 5,024 ms | `[2417, 1881, 815, 2098]` | **12,235 ms** | 52 | 多次激活重载，播时 `CODE=1004` |
| 2 | `🏝皮蛋┃多线` (`皮蛋` / `csp_PianDiGuard`) | 9,828 ms | `[683, 1389]` | **11,900 ms** | 10 | 激活接近 10s；命中全部落入 `POSSIBLE` |
| 3 | `🌈优汐┃搜搜` (`UC` / `csp_UuSsGuard`) | 8,165 ms | `[1410]` | **9,575 ms** | 20 | 网盘激活 8.2s；搜索被中断/降级 |
| 4 | `👀瓜子┃不卡` (`瓜子` / `csp_AppgzGuard`) | 2,667 ms | `[5200, 345]` | **8,212 ms** | 8 | `ProxyOrigin.getUrl()` 扫本地 9978 异常 + `TIMEOUT` |
| 5 | `🧀奶酪┃秒播` (`奶酪` / `csp_T4Guard`) | 5,190 ms | `[682, 809, 588, 349]` | **7,618 ms** | 20 | 多次重初始化，播时 `CODE=1004` |
| 6 | `☁️风云┃多线` (`风云` / `csp_FyGuard`) | 1,393 ms | `[2921, 2869]` | **7,183 ms** | 0 | 空结果双查询各 ~2.9s |
| 7 | `🐞盘他┃嘟嘟` (`BpanSo` / `csp_BpanSoGuard`) | 1,243 ms | `[1170, 413]` | **2,826 ms** | 7 | 命中降级为 `POSSIBLE`（《最后生还者》报 `TIMEOUT`） |
| 8 | `🗂我的云盘┃配置` (`MDrive` / `csp_MyDriveGuard`) | 245 ms | `[67, 2415]` | **2,727 ms** | 0 | 空结果/非搜索向配置站 |
| 9 | `🦊粤迷┃港剧` (`粤迷` / `csp_MaiDuiDuiGuard`) | 2,159 ms | `[331, 200]` | **2,690 ms** | 0 | 空结果 |
| 10 | `💡聚剧┃四盘` (`seed` / `csp_SeedhubGuard`) | 1,597 ms | `[1067]` | **2,664 ms** | 5 | 5 条全部归入 `OTHER` 被隐藏 |

- **超时节点（3 站）**：`cc`（`csp_XPathGuard`，且 `NODE_ACTIVATE_ACTIVATE_FAILED` 报 `BOOT_CLASS_MISSING`）、`瓜子`、`盘他`（《最后生还者》）；另有 `NODE_LAYOUT_TIMEOUT (12,007 ms)`。
- **报错节点（7 站）**：`Dm84`（`SocketException: Connection reset`）、`ZPan`（`ConnectException`）、`厂长/NewCz`（`ArrayIndexOutOfBoundsException`）、`cc`（`BOOT_CLASS_MISSING`）、`奶酪/光影` 伴随子进程被杀后 `SEARCH:ERROR` 与 `NODE_LAYOUT_FAILED`（全量累计 35 次 `z4.nm`）。
- **核心性能根因（已抓实锤）**：**单次 76.2 秒搜索期间，`:spider` 子进程被 `TvBoxSpiderService` 的超时强杀逻辑（`Process.killProcess`）连续杀掉并冷重启 4 次（`pid 14485 → 14697 → 14826 → 14917`）！** 单个慢节点在 3 路并发下超时且未在 200ms 响应中断即触发整进程自杀，连带击毁另外 2 个正常在途并发站、清空温池、迫使重新加载 `libftyguard_v8.so` 和 Chromium WebView 沙箱，导致 **33 次冷初始化 vs 仅 4 次复用**，总耗时飙升至 62–79 秒。

---

## 三、3.2 详情页搜索不到与季数/线路/集数同步

### 3.1 全局搜索 vs 详情页搜索实测与源码差异
| 对比维度 | 全局搜索（`MainActivity.kt:1500-1555`） | 详情页搜索（`MainActivity.kt:1880-2170` + `HerrinSourceDiscovery.kt`） |
| --- | --- | --- |
| 实际路由 | 当 TMDB Token 已配置（Vidda C1 现网状态），`selectedSearchKey == null`，日志实测 `SEARCH_ROUTE_TMDB`，**完全不调用任何饭太硬 Spider 节点**；仅无 Token 时才搜**单一当前站点** | 并发检索全部已授权 Java Spider（30 站）+ 个人库（1 站） |
| 传入关键字 | 用户输入原串（如 `"Breaking Bad"`） | TMDB `names + aliases` 经 `ArtworkTitle.searchQuery` 清洗后 **`.take(2)` 仅取前 2 个**（`HerrinTvBoxSpiderSource.kt:28`） |
| 结果过滤规则 | 无 `HerrinSourceRelevance` 过滤，原样展示 | **强依赖 `HerrinSourceRelevance.classify == CONFIRMED`**（`HerrinSourceDiscovery.kt:94`），`POSSIBLE` 与 `OTHER` **100% 隐藏且不拉详情** |

### 3.2 「详情页搜索不到 / 只出 2 站」精确根因
- **实测证据对照**：
  - 《绝命毒师》：`14` 站共返回 **`157` 条原始结果**，但 **`12/14` 站 `CONFIRMED=0`**（**`59` 条全部落入 `POSSIBLE`**、`88` 条落入 `OTHER`），仅 `光影`/`奶酪` 2 站可见；
  - 《最后生还者》：`17` 站共返回 **`168` 条原始结果**，但 **`14/17` 站 `CONFIRMED=0`**（**`57` 条落入 `POSSIBLE`**），仅 `光影`/`奶酪` + 个人库可见；
  - 《盗梦空间》（单标题无季数电影）：检出 **`8` 站可见**（`玩偶哥哥`、`厂长`、`奶酪`、`橘猫`、`文采`、`荐片`、`皮蛋`、`优汐`）。
- **源码定位**：
  1. [HerrinSourceRouter.kt](../../app/src/main/java/tv/herrin/app/HerrinSourceRouter.kt#L267-L311) 的 `HerrinFilmIdentityMatch.matches()` 与 [HerrinSourceRelevance.kt](../../app/src/main/java/tv/herrin/app/HerrinSourceRelevance.kt#L7-L29) 要求规范化片名**完全相等**或仅尾部带 `第X季/S01`（锚定 `$`）。
  2. 饭太硬主力站与网盘站对剧集普遍返回中英混排或带后缀标题（如 `绝命毒师 Breaking Bad`、`绝命毒师 全5季 4K`、`最后生还者(美剧) 第一季 [含花絮]`），经 `ArtworkTitle.normalize()` 后拼接为 `"绝命毒师breakingbad"`，既不等于 `"绝命毒师"` 也不等于 `"breakingbad"`，且 `$` 尾部季号正则被后缀打断，全部被降级为 `POSSIBLE`，随后被 `readyHits` 彻底丢弃！
  3. 历史提交 `694fbff4` 仅调整了 Spider 并发数（2→3）和主站优先排布，**未修改 `HerrinFilmIdentityMatch` 的中英混排/多季标题匹配规则，也未修复 `:spider` 并发超时自杀问题**，导致用户体感依然「详情页搜不到」。
- **季数/线路/集数同步验证**：在《最后生还者》与《苍穹浩瀚》上切换第 1～6 季 Tab 与切换节点（`herrin` / `光影` / `奶酪`）后，主播放按钮（如 `播放 第2季 第1集`）、线路栏与分集卡片数量均能实时同步；但当切到 `荐片`/`皮蛋` 时因 `:spider` 重启丢失 `film` 所有权，触发 `HerrinDiscoveryNodes.kt:99` 二次重搜失败（`SOURCE DISCOVERY_DETAIL_FAILED`）。

---

## 四、3.3 多节点播放连通性、画质与失败归因矩阵

在 Vidda C1 上共实测 **11 组代表性节点/线路**（覆盖直链、HLS、本地代理、网盘原画/智能、多线站）：

| 节点 / 线路 | Spider API | 结果 | 首帧耗时 (`FIRST_FRAME`) | 实际分辨率 / 码率 | 视频 / 音频解码器 | 失败归因分类与精确证据 |
| --- | --- | --- | --- | --- | --- | --- |
| `👽玩偶哥哥┃4K弹幕 · 夸父智1` | `csp_WoGGGuard` | **起播成功** | `2,748 ms`（总 `4,118 ms`） | **`3840×2160` / 4.72 Mbps** | `OMX.MS.AVC.Decoder` (硬解) / AAC | 远端 HTTPS 直链 `HTTP 206`（`UA=1, REFERER=1`），稳定出帧 |
| `📔厂长┃不卡` | `csp_NewCzGuard` | **起播成功** | `1,898 ms`（总 `9,003 ms`） | **`1920×1080` / 20.36 Mbps** | `OMX.MS.AVC.Decoder` (硬解) / `OMX.google.aac.decoder` | 远端 HTTPS 直链 `HTTP 206`，无重复缓冲 |
| `💮文采┃秒播` | `csp_JpysGuard` | **起播成功** | `1,767 ms`（总 `7,060 ms`） | **`1920×800` / HLS** | `OMX.MS.AVC.Decoder` (硬解) / `OMX.google.aac.decoder` | 远端 HLS `HTTP 200`，无重复缓冲 |
| `🌞光影┃不卡` | `csp_T4Guard` | **失败 (`CODE=1004`)** | — | — | — | **本地代理 HLS 重写缺陷**：Attempt 1 `3003 UnrecognizedInputFormatException` → Attempt 2 强切 HLS 后在 `HlsMediaChunk.prepareExtraction` → `OkHttpDataSource.open` 抛出 **`Malformed URL`**（本地代理未重写 `Content-Type` 与清单内 `proxy://` 或非法分片 URI） |
| `🧀奶酪┃秒播` | `csp_T4Guard` | **失败 (`CODE=1004`)** | — | — | — | **同上（本地代理 HLS 重写缺陷）**：完全一致的 `3003 → FORMAT_RETRY HLS → OkHttpDataSource.open: Malformed URL (1004)` 链路 |
| `👽玩偶哥哥┃4K弹幕 · 夸父原1` | `csp_WoGGGuard` | **失败 (`REJECTED`)** | — | — | — | **本地代理端口归属拒放**：Spider 已返回有效地址（`EMPTY=0`），宿主报 `ADDRESS_LISTENER_UNATTRIBUTED → ROUTE_INVALID_PROXY_PATH`（[SpiderOwnedMedia.kt](../../app/src/main/java/tv/herrin/app/SpiderOwnedMedia.kt#L70-L100) 未捕获插件后台线程开启的本地监听 socket） |
| `👽玩偶哥哥┃4K弹幕 · 阿狸原2` | `csp_WoGGGuard` | **扫码后仍 `REJECTED`** | — | — | — | **同上（本地代理端口归属拒放）**：阿里云盘扫码成功且不再弹码，随后报 `ADDRESS_LISTENER_UNATTRIBUTED → ROUTE_INVALID_QUERY → PROXY_ROUTE_REJECTED` |
| `🍊橘猫┃多线` | `csp_JumiTvGuard` | **失败 (`CODE=2004`)** | — | 识别 4 轨至 2160p | — | **上游限流 / Header 兼容**：主清单 `HTTP 200`，拉取子流报 `InvalidResponseCodeException: Response code: 429`（`RATE_LIMIT`） |
| `🥝荐片┃多线` | `csp_JPJGuard` | **失败 (详情阶段)** | — | — | — | **JAR/Spider 初始化与详情失败**：`INITIALIZE_RETURNED MS=12492` 后重初始化失败，报 `SOURCE DISCOVERY_DETAIL_FAILED` |
| `🏝皮蛋┃多线` | `csp_PianDiGuard` | **失败 (详情阶段)** | — | — | — | **会话重建详情失配**：`:spider` 重启后丢失 `film` 所有权，二次重搜未匹配，报 `SOURCE DISCOVERY_DETAIL_FAILED` |
| `🌈优汐┃搜搜` | `csp_UuSsGuard` | **待授权 (`QR_REQUIRED`)** | — | — | — | 正常拉出 5 条线路并触发 UC 网盘 `SpiderRuntimeActivity` 扫码弹窗 |

---

## 五、3.4 网盘节点人机协同扫码授权实测

1. **既有授权复用验证**：测试 `玩偶哥哥 · 夸父原1 / 夸父智1` 时直接复用了电视端已有夸克授权，未弹码、未清数据，其中 `夸父智1` 直接完成 **4K 3840×2160 起播**。
2. **阿里云盘人机协同扫码验证（`玩偶哥哥 · 阿狸原2`）**：
   - 首次点播触发 `tv.herrin.app/.SpiderRuntimeActivity` 扫码弹窗（`FLAG_SECURE` 保护禁止 ADB 截屏）；
   - 人工扫描电视屏幕二维码登录并确认后，弹窗**自动正常关闭**返回详情页；
   - `authorization.jsonl` 完整记录 21 条授权事件（含 `LEGACY_AUTH_DIALOG_SHOWN` 与 `ACTIVITY_FOREGROUND_LAUNCH`）；
   - 再次点播 `阿狸原2` **未重复弹出二维码**（证明登录会话持久化生效），但随后因 `SpiderOwnedMedia` 的 **`ADDRESS_LISTENER_UNATTRIBUTED`** 本地监听拒放问题未能进入播放器（与 3.3 同根因，非授权失效）。
3. **UC 网盘（`🌈优汐┃搜搜`）**：同样正常触发 `LEGACY_AUTH_DIALOG_SHOWN`。全程无二维码 PNG 残留在仓库或归档包中。

---

## 六、3.5 在线字幕加载、切换与稳定性实测

- **实测路径（多集覆盖）**：在 Vidda C1 播放《苍穹浩瀚》**S01E01**（在线搜索 6 条中英 ASS 字幕 → **播放中连续快速切换 6 次**）、**S01E02**（在线搜索 11 条候选 → **播放中连切 3 次 + `-500ms` 偏移校准**）、**S01E03**（自动恢复 `SUBTITLE_RESTORE MODE=3`）、**S02E01**（跨季自动匹配 `RESTORE_MATCH reason=FAMILY`、`ONLINE_DOWNLOAD_OK`、`RELOAD=0`、`SUBTITLE_RESTORE MODE=4`）。
- **稳定性结论**：本次 `0.4.79-alpha` 下 4 集连续检索/下载/高频切换 **零进程崩溃（0 `FATAL EXCEPTION` / 0 ANR）**，`ONLINE_SUBTITLE_ATTACHED` 均为 `RELOAD=0` 零重建叠加，`subtitles.jsonl` 记录完整（139 条）。
- **定位到的 3 处隐患与崩溃关联链**：
  1. **音频缓冲溢出叠加假死**：在 S01E01/S01E02 切字幕时，因底层同时在发生 `OMX.google.flac.decoder` 32 KiB 缓冲溢出，叠加切轨容易导致 `PLAYBACK_STATE 2↔3` 死锁/画面停滞，给用户造成「切字幕卡死/崩了」的现场体感。
  2. **异常吞没导致 `exceptions.jsonl` 缺失**：[KernelMinimalControls.kt](../../app/src/main/java/tv/herrin/app/KernelMinimalControls.kt#L242-L315) 中在线字幕搜索（`runCatching { ... }.getOrDefault(emptyList())`）和下载/挂载（`catch (_: Exception)`）均直接吞掉异常，**未调用 `RuntimeDiagnostics.record("SUBTITLES", ..., error = failure)`**，导致异常无法进入 `exceptions.jsonl`。
  3. **解码器级非终态错误盲区**：`exceptions.jsonl` 中原始模块为 `0`（58 条全为派生异常），Media3 内部吞掉重试的 `MediaCodecAudioRenderer`（34,342 行）和 `DecoderAudioRenderer` 错误完全未上报至 `exceptions.jsonl`。

---

## 七、3.6 WebDAV 个人媒体库与《苍穹浩瀚》多集 60 秒卡顿专项排查

复用 Vidda C1 已配好的 WebDAV 个人库（`herrin`，零写操作），实测《苍穹浩瀚》**S01E01（90s）、S01E02（首轮 27s + 60s 专项）、S01E03（首轮 27s + 60s 专项）、S02E01（60s 专项）**，得到决定性 A/B 对照证据：

| 剧集 | 视频解码器与格式 | 音轨格式与实际解码器 | `Buffer too small` 报错 | `STATE 2↔3` 缓冲抖动 | 60s WebDAV 吞吐 | `playback.jsonl` 写盘 | `gfxinfo` P50/P95 / GC / PSS |
| --- | --- | --- | --- | --- | --- | --- | --- |
| **S01E01** (90s) | `OMX.MS.AVC.Decoder` (硬解 4K `3840×2160`) | `audio/flac` 6ch 48kHz → **`OMX.google.flac.decoder`** | **高发（同轮 34,342 行刷屏）** | **144 次** | 严重受阻 | `1.75 rows/s` | — |
| **S01E02** (60s 专项) | `OMX.MS.AVC.Decoder` (硬解 4K `3840×2160`) | `audio/flac` 6ch 48kHz → **`OMX.google.flac.decoder`** | **558 次**（单帧 34.3–34.8 KiB > 32 KiB） | **2,448 次**（`STATE=2` 1,196 次 + `STATE=3` 1,195 次，**20 次/秒**） | **0.09 Mbps**（0.64 MB/60s，完全卡死） | **22.21 rows/s**（2,465 行，震荡次生） | P50=6ms / P95=9ms（loading 动画空转 1,942 帧）/ GC 15 次 / PSS 288 MB |
| **S01E03** (首轮 27s / 60s 专项) | `OMX.MS.AVC.Decoder` (硬解 4K `3840×2160`) | `audio/flac` 6ch 48kHz → **`OMX.google.flac.decoder`** | 首轮触发；60s 片段 0 次（该段帧均 <32 KiB） | 首轮 148 次；60s 专项 **2 次** | **33.75 Mbps**（241.43 MB/60s） | `0.27 rows/s` | P50=5ms / P95=20ms / Jank 9.59% / MissedVsync=0 / GC 7 次 / PSS 244 MB |
| **S02E01** (60s 黄金对照) | `OMX.MS.AVC.Decoder` (硬解 4K `3840×2160`) | **`audio/vnd.dts.hd` 6ch 48kHz → `ffmpegLavc63.1.101-dca` (FFmpeg 软解)** | **0 次** | **2 次（零抖动）** | **48.00 Mbps**（343.34 MB/60s） | `0.29 rows/s` | P50=5ms / P95=17ms / Jank 6.33% / MissedVsync=0 / GC 7 次 / PSS 278 MB |

### 四维度根因定论
1. **视频解码器（已排除）**：全部 4 集均稳定命中 MStar 硬件解码器 `OMX.MS.AVC.Decoder`（`avc1.640033`，`3840×2160`，初始化 110–144 ms），**未发生硬解回退软解**。
2. **音轨与音画同步（第一决定性根因！）**：
   - 《苍穹浩瀚》第 1 季 MKV 封装 **6 声道 48kHz 无损 FLAC**，动态场景单帧压缩包超过 `32,768` 字节（实测 `34,346～34,848` 字节）。
   - [FongMiExoPlayerFactory.kt](../../app/src/main/java/tv/herrin/app/FongMiExoPlayerFactory.kt) 采用 `EXTENSION_RENDERER_MODE_ON`，对 `audio/flac` 优先交给了 Android 9 系统 **`OMX.google.flac.decoder`**（固定 32 KiB 输入缓冲），导致 `MediaCodecRenderer.feedInputBuffer()` 持续抛出 **`DecoderInputBuffer.InsufficientCapacityException: Buffer too small (32768 < 34483)`**，连带触发 `FLACDecoder: decodeOneFrame: no streaminfo metadata block`（1,132 次）及 `AudioSink$UnexpectedDiscontinuityException`（音频时钟跳变高达 **34.5 秒**），最终引爆 **20 次/秒的 `BUFFERING↔READY` 死循环**！
   - **同剧 S02E01 黄金对照完全验证**：当音轨为 `audio/vnd.dts.hd` 绕过 OMX 并命中 HERRIN 已内置的 **`ffmpegLavc63.1.101`** 时，同网络同 4K 画面跑满 **48.0 Mbps**、零报错、零抖动！这同时完整解释了为何**网易爆米花播放同一文件完全流畅**（网易爆米花由 FFmpeg 解码 FLAC，不存在 Android OMX 32 KiB 缓冲上限）。
   - **TCL 历史线索补充**：上传的 TCL Android 14 诊断包另显示 4K HEVC Main10 HDR10 + `audio/eac3` 6ch 在 `AUDIO_OUTPUT_MODE=PASSTHROUGH` 下 21–22 秒触发 `CODE=1003 onStuckPlayerDetected`，需在下一轮修复中一并纳入音频兼容策略。
3. **WebDAV 拉流吞吐与 Range/302（已排除瓶颈）**：全部直连 `HTTP 206`（0 次 302 重定向），首字节 `291–599 ms`，满速可达 `33.75～48.0 Mbps`；S01E02 跌至 `0.09 Mbps` 属于解码器锁死后的被动反压结果。
4. **字幕渲染与 `playback.jsonl` 写盘（已排除主因）**：稳态带在线 ASS 字幕播放时 `playback.jsonl` 仅 `0.27–0.29 rows/s`（后台线程批量落盘，队列丢弃 `0`）、GC 7 次/60s、`Missed Vsync = 0`；仅在 FLAC 震荡风暴下才被放大至 `22.21 rows/s` 与 GC 15 次/60s。
