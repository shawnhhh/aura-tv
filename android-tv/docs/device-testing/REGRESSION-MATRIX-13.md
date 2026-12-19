# HERRIN 真机全量回归测试矩阵与发版前真机门禁规范

本文件定义 HERRIN Android TV 的 **13 类全量回归测试矩阵**、目录结构及**发版前真机验收门禁规范**，与现有云端 GitHub Actions（`p0-playback.yml`、`android-signed-release.yml`、`herrin-diagnostic-zip.yml`）互补，不替代、不删弱既有 CI 流水线。

---

## 一、目录结构

```text
Herrin/
├── .gitignore                                           # 忽略 .local-test-artifacts/、qr_auth_*.png、HERRIN-diagnostics*.zip
├── scripts/
│   ├── device-test.sh                                   # macOS + ADB 统一黑盒真机测试入口（R8 正式包兼容）
│   └── device_test/
│       ├── adb_driver.py                                # 黑盒 UIAutomator/DPAD/Logcat/gfxinfo/LanConfigServer 诊断导出
│       ├── apk_guard.py                                 # 多 ABI 自动选包 + APK v1/v2/v3 签名证书/版本防清数据守卫
│       ├── redact.py                                    # 敏感信息与私有 URL 自动脱敏引擎
│       ├── analyzers.py                                 # HERRIN-diagnostics.zip / Logcat / gfxinfo 量化分析器
│       ├── suites.py                                    # smoke / p0-media / full / soak 套件编排与 MD+JSON 报告生成
│       ├── cli.py                                       # CLI 参数解析与安全校验编排
│       └── test_device_test.py                          # 离线单元测试（脱敏、签名拦截、禁 pm clear、gfxinfo 解析）
└── android-tv/docs/device-testing/
    ├── REGRESSION-MATRIX-13.md                          # 本文档：13 类回归矩阵与发版前真机门禁
    ├── DEVICE-TEST-MANUAL.md                            # 《HERRIN 真机测试操作手册》
    ├── DEVICE-TEST-REPORT-TEMPLATE.md                   # 《HERRIN 真机测试报告模板》
    └── VIDDA-C1-P0-REPORT-20261219.md                   # 2026-12-19 海信 Vidda C1 P0 实测定位报告
```

---

## 二、13 类回归测试矩阵

> 状态说明：
> - **已自动化**：可通过 `scripts/device-test.sh` 或专项黑盒脚本在非 debuggable R8 正式包上稳定复跑并输出量化断言；
> - **半自动（人机协同）**：流程自动驱动，遇第三方网盘二维码弹窗暂停由人工扫码确认后继续断言；
> - **待自动实现**：框架已预留套件与诊断接口，待后续轮次补齐完整断言脚本；
> - **人工验收项**：涉及真实付费账号、物理遥控器手感或主观影音画质/字幕视觉观感，必须保留人工抽检。

| 类别 | 编号 | 核心用例与可断言验收标准 | 归属套件 | 自动化状态 | 对应诊断数据源 |
| --- | --- | --- | --- | --- | --- |
| **(1) 冷启动及黑屏** | `CAT-01` | 冷启动进入首页无黑屏卡死；`home_ready` 控件就绪；V13 字标平滑过渡；`STARTUP_FRAME_DISTRIBUTION` P95/掉帧无明显退化 | `smoke` | **已自动化**（视觉观感归属人工验收项） | `startup.jsonl`、`performance.jsonl`、`logcat` |
| **(2) 影视源自动加载与全节点并发搜索** | `CAT-02` | `http://www.饭太硬.net/tv`（IDN/BMP 解包）正常加载；按 `type/api/searchable/quickSearch`/网盘分组统计；输出配置/JAR 初始化、单节点 P50/P95/Max 及 Top 10 慢/超时/空/错节点 | `p0-media` | **既有实测基线，按当轮报告验收** | `detail_nodes.jsonl`、`node_search_coverage.jsonl`、`playback.jsonl` |
| **(3) 详情页季数/线路/集数同步** | `CAT-03` | 对比全局搜索与详情页搜索关键字/节点集/过滤差异；切换节点/季 Tab/线路后集数卡片与主播放按钮坐标同步一致 | `p0-media` | **既有实测基线，按当轮报告验收** | `detail_nodes.jsonl`、`node_search_coverage.jsonl`、`uiautomator` |
| **(4) 首次播放失败、解码失败与重复缓冲** | `CAT-04` | 多节点抽测起播；断言 `FIRST_FRAME` + `SUSTAINED_PLAYBACK`；不可播节点按 JAR/Spider、空 `playerContent`、Header 403/404/429、`parse=1`、本地代理、解码器/状态机分类归因 | `p0-media` | **既有 11 组基线，按当轮报告验收** | `playback.jsonl`、`exceptions.jsonl`、`logcat` |
| **(5) 实际播放分辨率、码率与硬解** | `CAT-05` | 断言 `DECODED_VIDEO_SIZE`、`VIDEO_DECODER_INPUT`、`DECODER_INITIALIZED`（确认硬解 `OMX.MS.*`/`c2.mtk.*` vs FFmpeg 软解）且无异常 200p/260p 降质 | `p0-media` | **已自动化**（百度 SVIP 真实画质需人工验收项配合真实账号） | `playback.jsonl`、`dumpsys media.codec` |
| **(6) 网盘二维码授权、过期与重复授权** | `CAT-06` | 复用现网有效授权不清除；触发网盘二维码时暂停人机协同扫码；扫码后断言弹窗关闭、`authorization.jsonl` 记录及同盘不重复弹窗 | `p0-media` | **半自动（人机协同） / 人工验收项**（`FLAG_SECURE` 禁止 ADB 截屏二维码） | `authorization.jsonl`、`dumpsys window` |
| **(7) 遥控器焦点、返回键与长按快进** | `CAT-07` | 方向键连续导航焦点可见不丢失、播放中单击左右 ±10s/长按加速预览、首次返回提示「再按一次退出播放」且 2s 内二次返回退出 | `full` | **已接入**（焦点往返、±10s、长按轨迹与双返回，手感人工验收） | `focus.jsonl`、`remote_performance.json` |
| **(8) WebDAV/SMB/网盘个人媒体库** | `CAT-08` | 复用已配 WebDAV 个人库只读播放多集 4K 视频（如《苍穹浩瀚》4 集各 60s），四维度量化视频解码、音轨同步/缓冲抖动、吞吐/HTTP206/302、字幕/写盘/GC/`gfxinfo` | `p0-media` | **已自动化**（WebDAV 多集本轮已跑通；SMB/网盘库待自动实现） | `playback.jsonl`、`personal.jsonl`、`gfxinfo`、`logcat` |
| **(9) 影视刮削与增量同步** | `CAT-09` | 多季剧集与多清晰度版本归并正确（如 8 集 16 版本不拆成 16 集）、增量同步不丢已有索引、不阻塞前台交互 | `full` | **已接入隔离 WebDAV 样片增量扫描与分组断言** | `scraping.jsonl`、`grouping.jsonl`、`classification.jsonl` |
| **(10) 字幕渲染、在线字幕切换、音轨与音画同步** | `CAT-10` | 播放中打开字幕抽屉→在线搜索→下载挂载→多集高频连续切换轨道无崩溃/无卡死；断言 `subtitles.jsonl`、`exceptions.jsonl` 完整性与跨集续配 | `p0-media` | **已自动化**（本轮已在 Vidda C1 跑通 S01E01～S02E01；字幕样式/重影主观观感归属人工验收项） | `subtitles.jsonl`、`exceptions.jsonl`、`logcat` |
| **(11) 手机扫码配置与网络异常恢复** | `CAT-11` | 纯 HTTP 局域网扫码配对、TV 确认、诊断 ZIP 导出、会话结束即撤销；断网/超时后恢复提示明确不死锁 | `full` | **已自动化（配对+诊断导出已内置）**（请求中断、重连与会话撤销已接入，真实断网待测；手机 Safari 实操归属人工验收项） | `settings.jsonl`、`LanConfigServer` |
| **(12) 长时间播放、内存泄漏与性能退化** | `CAT-12` | 连续播放 ≥30 分钟定时采样 `dumpsys meminfo` PSS 与 `dumpsys gfxinfo` 帧率/Jank，断言无持续内存上涨、OOM 或进程异常退出 | `soak` | **框架已就绪**（`--suite soak --duration 1800`） | `meminfo`、`gfxinfo`、`logcat` |
| **(13) 版本升级及用户数据保留** | `CAT-13` | 候选 R8 包通过 ABI 自动匹配 + v1/v2/v3 签名一致校验后 `adb install -r` 覆盖安装，断言 WebDAV、影视源、网盘授权、收藏与历史记录 100% 保留；签名不一致立即中止 | `full` | **已自动化**（`apk_guard.py` 离线单测 + `--apk` 预检通过） | `dumpsys package`、`apk_guard.py` |

---

## 三、发版前真机验收门禁规范（与云端 CI 协同）

保留全部现有 GitHub Actions 工作流（`HERRIN P0 Serial Verification`、`HERRIN Android Signed Release`、`HERRIN Diagnostic Zip`）作为**合并与构建前置门禁**；任何面向电视用户的 R8 正式版/性能版交付前，必须额外通过以下本地真机门禁：

1. **云端前置门禁全绿**：同一交付 Commit SHA 必须通过 JVM 全量单测、Lint 0 错误、TV 模拟器全套、`delivery-audit`（双包字节与原生库一致性校验）及 API 28/31/34 诊断验证。
2. **仅验真实 R8 正式包**：严禁仅用 Debug APK 通过代替 R8 正式包验收；真机门禁必须以待发布的 `app-perf-arm.apk` / `app-release.apk`（`debuggable=false`）执行 `scripts/device-test.sh`。
3. **多架构与签名零破坏门禁**：覆盖安装前必须通过 `scripts/device-test.sh --serial <serial> --apk <dir> --preflight-only` 确认目标 ABI 命中且签名证书 SHA-256 与在机包一致；签名不一致禁止 `pm clear` 或强行卸载，必须先沟通数据保留策略。
4. **双目标设备真实性门禁**：
   - 海信 Vidda C1（Android 9 / API 28 / MT9669）与 TCL T7L Ultra（TCL 98T7L / Android 14 / API 34）分别独立记录；
   - 未连接的设备在报告中**必须明确标注「未连接/未测试」**，不得合并或冒充通过。
5. **P0 阻断标准（任一项不满足不得发版）**：
   - 冒烟套件（`--suite smoke`）100% 通过且无 ANR/Crash；
   - 饭太硬主力站点有效检索检出率达标、无 `:spider` 并发自杀风暴；
   - 本地代理与多节点起播无批量 `CODE=1004 Malformed URL` 或 `ADDRESS_LISTENER_UNATTRIBUTED`；
   - WebDAV 4K 多声道（含 6ch FLAC / EAC3 / DTS-HD）连续 60 秒播放无缓冲震荡死锁（`STATE=2↔3` 震荡为 0、音频解码错误为 0）；
   - 在线字幕多集连切无崩溃且 `subtitles.jsonl` / `exceptions.jsonl` 记录完整；
   - 所有报告与归档日志已脱敏且 `.local-test-artifacts/` 与二维码截图未进入 Git 工作区。
