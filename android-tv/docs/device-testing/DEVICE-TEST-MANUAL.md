# HERRIN 真机测试操作手册

本手册面向 macOS 本地真机测试与回归验证，覆盖多设备识别、多架构自动选包、签名与数据安全守卫、**非 debuggable R8 正式包的黑盒驱动与免 `run-as` 诊断采集原理**，以及网盘人机协同扫码流程。

---

## 一、架构原理：如何不依赖同签名 `androidTest` 与 `run-as` 验证 R8 正式包

在 Android 上测试正式 R8/Perf 包（`debuggable=false`）存在两类典型阻碍：
1. 默认 `androidTest` 要求与被测 APK 同签名，难以跨签名验证正式发布包；
2. `debuggable=false` 会关闭 `adb shell run-as tv.herrin.app`，无法直接从应用私有目录拷贝日志。

HERRIN 真机测试框架采用**全黑盒 + 应用内局域网诊断中心双通道方案**彻底解耦：

1. **黑盒 UI 操控（无同签名要求）**：
   - 利用 HERRIN 在 [HerrinScreenCanvas.kt](../../app/src/main/java/tv/herrin/app/HerrinScreenCanvas.kt#L36) 中对 Compose 节点开启的 `testTagsAsResourceId = true`，通过 `adb shell uiautomator dump` 直接定位稳定 `resource-id`（如 `nav-首页`、`search-input`、`source-node-menu`、`detail-play-cta`、`transport-subtitle`、`subtitle-online-search`、`phone-config-main`、`phone-config-qr`）；
   - 配合 `adb shell input keyevent`（D-pad/OK/BACK）与单次快速双返（`input keyevent 4; sleep 0.35; input keyevent 4` 适配 2 秒双按退出播放门禁）驱动真实 R8 包。
2. **双通道脱敏日志采集（零 `run-as` 依赖）**：
   - **系统实时通道**：后台 `adb logcat -v threadtime`（捕获 `HerrinPlaybackDiag`、Media3/ExoPlayer、MediaCodec/OMX/Codec2、AudioTrack、GC 与 Crash/ANR，流式写入前强制经过 `redact.py` 脱敏）+ `dumpsys gfxinfo tv.herrin.app`（帧率/Jank/P95）+ `dumpsys media.codec` + `dumpsys audio` + `dumpsys meminfo`。
   - **应用内结构化诊断包通道**：复用 HERRIN 既有局域网配置与诊断中心（[LanConfigServer.kt](../../app/src/main/java/tv/herrin/app/LanConfigServer.kt)）。脚本黑盒导航至「设置 → 手机扫码配置」，截屏至临时目录并在**内存内**调用 macOS 原生 Swift `CoreImage (CIDetectorTypeQRCode)` 解码局域网 `http://<tv-ip>:<port>/#<pairing>`（临时截屏立即删除、配对码绝不打印或落盘），自动完成 `/pair` → 电视端确认 → `/diagnostics/export`（默认 `includeMedia=false`）→ `/diagnostics/download` 拉取官方全量 `HERRIN-diagnostics.zip` → `/end` 立即撤销会话。
   - **前提条件**：Mac 与电视位于同一局域网且互通 HTTP 端口；若偶发局域网受限，可传 `--no-export --diag-zip <手动导出包>` 降级分析。
3. **海信 VIDAA 机型实测兼容细节**：
   - 海信 Vidda C1（MT9669 / Android 9）的 `adb exec-out screencap -p` 会在 PNG 文件头前输出 45 字节调试信息（`Init wrapper sys mutex successful. Pid:...`），驱动 `adb_driver.py` 已自动查找 `\x89PNG\r\n\x1a\n` 并剥离前导杂讯。
   - 播放视频时连续高频调用 `uiautomator dump` 会受动画/SurfaceView 影响变慢（约 3–5 秒/次），因此播放期监控采用 `logcat` + `dumpsys` 异步监测，仅在交互节点按需 dump。

---

## 二、安全红线（框架级硬拦截）

1. **严禁破坏设备数据**：`adb_driver.py` 内置命令黑名单，**硬拦截 `pm clear`、`pm uninstall`、`adb uninstall` 与 `/data/data` 删除命令**，保护网盘授权、WebDAV 配置、收藏与播放记录。
2. **多架构选包与签名守卫**：`apk_guard.py` 无需本地 JDK/`apksigner`，直接以纯 Python + OpenSSL 解析 APK 内 `lib/<abi>/*.so` 与 **APK Signature Scheme v1/v2/v3 签名证书 SHA-256** 及二进制 `AndroidManifest.xml`。覆盖安装前若签名不一致或版本降级，**立即中止并报错**。
3. **隐私脱敏与 Git 防泄露**：所有采集日志与报告自动脱敏 Token、Cookie、Bearer/Basic、JWT、WebDAV 账密、网盘凭据及私有资源完整 URL；`.local-test-artifacts/`、`qr_auth_*.png`、`HERRIN-diagnostics*.zip` 已全部纳入根目录 `.gitignore`。
4. **WebDAV 严格只读**：测试过程仅通过 HERRIN 播放器正常读取媒体流，严禁对远端 WebDAV 媒体库执行任何写入、重命名或删除操作。

---

## 三、Mac 本地一键常用命令

```bash
# 0. 查看已连接 ADB 设备（如未连接先执行 adb connect 192.168.31.55:5555）
bash scripts/device-test.sh --list-devices

# 1. 仅执行 3.0 设备/版本/ABI/签名一致性只读预检（不触碰 UI、不安装）
bash scripts/device-test.sh --serial 192.168.31.55:5555 --preflight-only

# 2. 候选 APK（单文件或目录）多架构自动选包 + 签名/版本预检（只检不装）
bash scripts/device-test.sh --serial 192.168.31.55:5555 --apk /path/to/apk-dir --preflight-only

# 3. 验证通过后安全覆盖安装（绝不 pm clear/强卸，签名不符自动中止）并跑冒烟
bash scripts/device-test.sh --serial 192.168.31.55:5555 --apk /path/to/apk-dir --install --suite smoke

# 4. 在海信 Vidda C1 上运行黑盒冒烟套件（保留现有数据）
bash scripts/device-test.sh --serial 192.168.31.55:5555 --suite smoke

# 5. 运行 P0 媒体专项套件（自动采集 logcat + gfxinfo + 免 run-as 导出 HERRIN-diagnostics.zip + 生成 MD/JSON 报告）
bash scripts/device-test.sh --serial 192.168.31.55:5555 --apk /path/to/app-perf-arm.apk --suite p0-media --duration 60

# 6. 结合已有诊断包复跑分析与报告生成（不重复导出）
bash scripts/device-test.sh --serial 192.168.31.55:5555 --suite p0-media --no-export --diag-zip .local-test-artifacts/runs/diag_final_all_p0.zip

# 7. 运行长稳套件（如 30 分钟内存与帧率退化监控）
bash scripts/device-test.sh --serial 192.168.31.55:5555 --suite soak --duration 1800

# 8. 运行框架自身离线单元测试（验证脱敏、签名拦截、禁 pm clear、gfxinfo 解析）
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/device_test -p 'test_*.py' -v
```

---

## 四、网盘节点人机协同扫码流程（3.4）

1. 测试网盘节点（如 `👽玩偶哥哥┃4K弹幕`、`🌈优汐┃搜搜`）前，默认复用设备已有授权，**严禁清除应用数据**。
2. 若触发 `tv.herrin.app/.SpiderRuntimeActivity` 网盘二维码授权弹窗：
   - 保留 `FLAG_SECURE`。第三方网盘授权窗口一律不截屏、不保存二维码、不代替用户授权。
   - 手机直接扫描电视屏幕并确认。脚本等待最多 90 秒。超时保留授权状态并记录未完成。
3. 检查授权请求的关闭或提供商响应、同一次选择或明确重试的持续播放、是否重复弹码。手机配置配对与网盘提供商授权分别验收。

## Batch 10～12 业务门禁

`p0-media` 与 `full` 核对已装包和 `--apk` 的 SHA-256、诊断包的构建类型、版本和源码提交。源码须为当前 HEAD 或其祖先，差异只能包含交接记录、Android 文档、Mac 真机脚本。仅本轮 TV 时钟窗口内的数据可参与判定，离线 ZIP、缺少业务证据、只有冒烟通过均返回非零。报告中 `checks` 是实际结果，矩阵描述仅表明覆盖范围。可用 `--card` 指定可见的剧集卡片测试标识。用户原应用使用现有库，正常播放可能更新观看进度，不自动导入、重扫或代办网盘授权。

当标准包与在机包签名不同时，保留原包并使用相同提交的隔离包。运行下列命令前配置 JDK 17、Android 35 SDK 的 `ANDROID_HOME`、FFmpeg 与 ADB。仅隔离包允许导入受控样片。测试服务只监听主机回环地址，经 ADB reverse 提供只读 PROPFIND、HEAD 和 Range GET。不会访问个人文件。

```sh
bash scripts/device_test/generate_flac.sh
scripts/device-test.sh --serial "$TV" --vidda-build --apk "$VIDDA_APK" --preflight-only
scripts/device-test.sh --serial "$TV" --vidda-build --apk "$VIDDA_APK" --install --suite full --duration 60 --fixture .local-test-artifacts/fixtures/flac-4k.mkv
```

隔离场景以两季四集八版本测试增量归并，播放三集验证音视频时钟、帧数及缓冲，自动检测短按、长按、双返回和局域网连接中断后恢复。第三方节点、扫码、真实在线字幕和原应用升级无法从隔离样片判定，整套会如实显示缺项。人工确认遥控器手感、真实账户授权及声画同步。不要在电视执行模拟器专用的 `run_delivery_audit.sh`。

## 已配置的 Vidda 验证包

在 API 28 上用同签名 APK 和已有配置运行。把下列参数追加到 `scripts/device-test.sh --vidda-build --apk "$APK" --suite full --duration 60`。不要对有真实资料的设备使用 `--fixture`。

- 剧集用 `--title 穹顶之上 --card card-tmdb-tv-343700 --provider 乳酪 --library-title 苍穹浩瀚`。节点名称需与下拉菜单一致。
- 电影用 `--title 火遮眼 --card card-tmdb-movie-1280738 --provider 玩偶哥哥 --line 嘟嘟无限2 --edition 19.47GB`。另跑一次 `19.95GB`。匹配片名、电影 ID、节点、焦点线路和文件大小后才选播。找不到不点默认播放。
- 标题通过 API 28 UIAutomator 写入本应用当前可编辑的搜索框。未出现授权窗口、没有真实增量或缺少断言证据时对应项不能判通过。保留授权，禁止为了触发测试而退出账号。
