# 0.4.74-alpha / 78 · 播放失败与季集字幕

## 0.4.73 两次实机导出的证据

两份均为 685db7ea、versionCode 77、API 28，选播事件 ID 无重叠，未报告丢弃或淘汰。第一份保留应用异常类名，第二份有混淆迹象。旧版未导出构建类型，故按文件名区分。按 SELECTION_STARTED 的会话标识关联 playback.jsonl、runtime.log、authorization.jsonl 和 exceptions.jsonl。没有保存地址明文，也无法从失败统计可靠定位到某一站点。

| 互斥的选播结果 | diagnostics1 | diagnostics | 合计 |
| --- | ---: | ---: | ---: |
| 本机路径拒绝 ROUTE_INVALID_PROXY_PATH | 8 | 17 | 25 |
| 查询参数拒绝 ROUTE_INVALID_QUERY | 1 | 3 | 4 |
| 不支持的地址 ROUTE_UNSUPPORTED_URL | 8 | 0 | 8 |
| 未返回媒体 ROUTE_NO_MEDIA | 3 | 1 | 4 |
| Spider 其他拒绝，缺少下一级原因 | 3 | 1 | 4 |
| 缺少可播放选择 RESOURCE_SELECTION_MISSING | 0 | 3 | 3 |
| 出首帧后超时 ERROR_CODE_TIMEOUT | 0 | 2 | 2 |
| 出首帧且日志内未见终止错误 | 2 | 4 | 6 |
| 合计 | 25 | 31 | 56 |

前五项为 45 次 PLAYER_CONTENT_REJECTED。25 次路径拒绝均有 PARSER_DIRECT、RESPONSE_URL_STRING 和 HEADER_FALLBACK。4 次未分类拒绝的会话仅有选播、拒绝、终止事件，历时约 4.2 至 9.6 秒。没有足够证据归因于登录、网络或 R8。前两项为 29 次 PROXY_ROUTE_REJECTED，均在发起媒体请求前被拦截。两次 1003 分别出现在首帧后约 96.1 秒和 54.3 秒，HTTP_STATUS 均为 -1。没有观察到与这些失败对应的 HTTP 400/502。四次旧授权弹窗记录对应路径或参数拒绝，不能证明已授权或授权失败。未上传私人 ZIP。

## 代理兼容与进一步取证

[FongMi/TV 305dff2](https://github.com/FongMi/TV/blob/305dff233cde512e2c83f71529b7c3ecfd61fefc/app/src/main/java/com/fongmi/android/tv/server/process/Proxy.java) 用 /proxy 前缀及参数分发。原 HERRIN 仅接受完全相等的 /proxy。现在允许命名空间内的安全资源后缀、一次外层编码以及重复同值的少量媒体提示。只把参数转交当前受信回调，校验站点、会话与静态回调所有权，拒绝未知本机服务、路径穿越和重复授权参数。此差异不能证明 25 个被拒地址都属于可修复范围。

0.4.74 在 device.json 记录 buildType 与 debuggable。关注同一会话的 ADDRESS_* 结构分类、ROUTE_*、SELECTION_UNAVAILABLE、PLAYBACK_TERMINAL 及 FIRST_VIDEO_FRAME。summary.txt 只统计事件次数。首帧、回调、路由诊断须按会话关联，不能简单相加。下一次验收需在原来源、原版本、同一合法授权状态下重测。

本地 35 项代理相关测试通过。独立测试驱动新增有效会话下 /proxy/video.mp4 到标准回调及导出字段检查，安装结果见下文。

## 失败提示及季集字幕

- 在固定提示位区分代理路径、参数、无地址、版本缺失和会话过期，未知失败保留通用提示。只显示应用自己的文案。WORKER_PREPARE、WORKER_CONTENT 和 WORKER_RESOLVE 前缀区分准备、调用 playerContent 以及解析阶段的异常。PLAY_REPLY_WITHOUT_EVIDENCE 表示失败回包没有附带工作进程的结构日志。
- 左上角从选中线路读取季集。多集且无季号时按第一季处理，明确标记的 S00 为特别篇。多版本电影不显示剧集信息。长片名与季集分开排版。
- 中英文搜索使用本集坐标，合并结果先核对标题和文件名，再去重和排序。排除缺少季集、跨季、错集、合集和相互冲突的条目。无法确认当前季集时不发起全剧搜索。下载压缩包后再次按集号选择字幕，缓存按季集隔离。未修改播放器时钟、字幕偏移、内嵌字幕及本地轨道。
- 新增 API 28 和 TV 受控验证。受控服务返回同一 ID 的错误集和当前集、其他季与整季包，须只显示当前集。错误集请求须为空。TV 在实际视频出首帧后验证片名及第 2 季第 4 集。

本地首轮 JVM 924 项通过（Samba 在 CI 实测），Lint 0 错误、54 警告。补充工作进程异常和季集冲突检查后再次编译 Android 回归代码，97 项定向 JVM 测试通过。

## 交付核验

源码 [8dfd2ff31a6dd553e806a7bd7d41a9372c1d87df](https://github.com/shawnhhh/aura-tv/commit/8dfd2ff31a6dd553e806a7bd7d41a9372c1d87df) · [CI Run 48964014802](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802)。两份交付包来自同一个构建任务，有效期至 2026-12-26。下载后解压取 APK，避免混用其他验证任务的独立签名包。

| 项目 | R8 性能版 | Debug 诊断版 |
| --- | --- | --- |
| 下载及 Artifact ID | [app-perf.apk · 16612433301](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16612433301) | [app-debug.apk · 16612687587](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16612687587) |
| 包名 | tv.herrin.app | tv.herrin.app |
| 版本及 versionCode | 0.4.74-alpha / 78 | 0.4.74-alpha / 78 |
| 可调试 | 否 | 是 |
| 构建时间（归档 APK 文件 UTC） | 2026-12-12T10:52:52Z | 2026-12-12T10:47:16Z |
| APK 字节 | 14811971 | 36095034 |
| APK SHA-256 | `d3330554bd6ab114a626cb998243e5711be2a31e58046ac7b5533968707cd224` | `33f2184b20a7a189caf3e56f7da8a67227eab63b612ab80f9e986320d4d41dcb` |

两个归档摘要均与 GitHub 的 SHA-256 相符。已核对包内 SOURCE_COMMIT.txt、SHA256SUMS.txt、aapt 包名和版本、apksigner v2 签名。两个 APK 的签名证书 SHA-256 均为 `f0eeb50d37978eb3f1ff3c5f90f594de8734d8c8850c3cfa2867855f01782161`。复核上次 0.4.73 两个实际 APK 的证书均为 `df348120f7471a379837c01a593cfc7bbfc4691cba73444903a044256491349e`。签名不同，0.4.74 无法直接覆盖该版。保留原应用及其数据，待具备原签名或合法签名沿革时再验证跨版本覆盖。

## 验证范围

- [JVM 与 Lint 报告](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16613525101)已下载。931 项 JVM 测试全部通过，忽略 0。包含真实认证 Samba SMB2 和 SMB3。Lint 0 错误、70 条警告。
- [API 28](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16612273954) 4 项通过，覆盖 Android 9 代理、字幕筛选与诊断导出。[API 34](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16613305491) 12 项通过。
- [双包实际运行报告](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16613328101)已下载。四份 SHA-256 逐一匹配交付 APK。测试脚本安装后从模拟器回读并逐字节比对。独立驱动运行的 R8 Perf 保持不可调试。先安装 Perf，随后以 adb install -r 安装 Debug 成功。每组测试前清除模拟器测试数据，未验证用户数据保留。
- Perf、Debug 均通过受控小片和 3840×2160 远程 Range 样本（4,667,704,794 字节）。动态 Spider 第一个版本返回受控 400，焦点恢复后切到第二个版本。受信会话下的 /proxy/video.mp4 在四组均有 ADDRESS_BOUND_ACTIVE_PROXY_SUFFIX 和 FIRST_VIDEO_FRAME，且字幕输出、偏移及手机配置中心 ZIP 导出校验通过。这里的 400 是测试主动制造的错误。
- 四组均覆盖缓冲、播放与暂停状态。20、5、10 秒长按期间 seek 为 0，松开各 1 次，取消 0 次。Perf 两组最大更新间隔为 111、113 毫秒，Debug 为 90、94 毫秒。未覆盖所有网络或机型组合。
- [TV API 30](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/job/150604481116) 主套件 347/347，另有 92 次前置及专项通过。覆盖动态 DEX 与隔离进程、代理、SMB 与 WebDAV 首帧、失败后版本焦点、字幕时间轴、本集筛选及播放器顶部季集。TV 的独立测试 APK 仅供回归。
- TV 汇总的 fatal_exception_present 为 true。[对留存日志做只读归因](https://github.com/shawnhhh/aura-tv/actions/runs/48969360184/job/150616388348)后确认只有一条 AndroidRuntime 致命异常，属于 com.google.android.tvlauncher 的 IndexOutOfBoundsException，栈中含视图布局。该段日志未见 HERRIN 或其 Spider 进程的致命异常。c6178b49 只改留存证据核查流程。
- [API 31](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16614008521) 使用相同 SHA-256 的交付 Debug 完成强停后启动及已有配置离线启动。
- [完整 CI](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802) 全部应执行的任务已通过。其[默认同机对照](https://github.com/shawnhhh/aura-tv/actions/runs/48964014802/artifacts/16614649926)基线是较早的 70c7ec36，首次绘制、进入首页和 11 次缓存切换均值分别慢 18、2566.5 和 40.5 毫秒。该基线早于用户验收版。

## 与已验收的 0.4.72 同机对照

[专项性能复核](https://github.com/shawnhhh/aura-tv/actions/runs/48970493241/job/150620449815)直接检出 f299e502 与 8dfd2ff3。第一次构建基线时 Maven Central 返回 429，仅重试该任务后通过。在同一 Android TV API 30 x86 模拟器按基线、新版、新版、基线的顺序执行，每轮 6 项全部通过，以下为各两轮 Debug 平均毫秒数。

| 观测项 | 0.4.72 | 0.4.74 | 新版减基线 |
| --- | ---: | ---: | ---: |
| 首次绘制 | 566 | 574 | +8 |
| 进入首页 | 5052.5 | 4839.5 | −213 |
| 11 次缓存切换 | 3044 | 2868.5 | −175.5 |
| 120 次连按至最终获焦 | 3583.5 | 3648.5 | +65 |

各轮均落在预期焦点。此测试含同步等待，样本有限，不能据此保证电视上 R8 版无性能回退。未更改启动、首页、搜索并发、调度、缓存或 R8 优化。

## 真机复测清单

- [ ] 在具备安装条件且保留旧数据的设备上，选择上次出现问题的合法来源、版本和同一授权状态。记录选播时刻、出现的短提示、是否出首帧、两分钟内是否发生后续超时。先测 Perf，同一条件下用 Debug 复核仍有问题的条目。
- [ ] 若失败，从手机配置中心导出一次 ZIP 即可。用 device.json 确认版本和构建类型，在 playback.jsonl 和 runtime.log 中按会话查看选播、地址类型、工作进程、代理回调、媒体请求、首帧和终止阶段。授权事件见 authorization.jsonl。请不要公开上传原包、截图凭据或完整播放地址。
- [ ] 单季、多季、下一集和切换线路后核对左上角。选择第二季第四集时只列本集字幕，切换第五集后不残留第四集。整季和不明条目不出现。确认多版本电影无剧集标签，内嵌、外挂和个人库字幕仍可选。
- [ ] 玩偶哥哥等真实授权网盘、实际字幕服务、家庭 NAS、TCL 和海信遥控验收待完成。完整 FongMi 内核既有缺失依赖仍记录于 [交接文件](../../../HANDOFF.md)，未重复执行已知缺依赖的构建。
