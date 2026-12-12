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

前五项为 45 次 PLAYER_CONTENT_REJECTED。前两项为 29 次 PROXY_ROUTE_REJECTED，均在发起媒体请求前被拦截。两次 1003 分别出现在首帧后约 96.1 秒和 54.3 秒，HTTP_STATUS 均为 -1。没有观察到与这些失败对应的 HTTP 400/502。四次旧授权弹窗记录对应路径或参数拒绝，不能证明已授权或授权失败。未上传私人 ZIP。

## 代理兼容与进一步取证

[FongMi/TV 305dff2](https://github.com/FongMi/TV/blob/305dff233cde512e2c83f71529b7c3ecfd61fefc/app/src/main/java/com/fongmi/android/tv/server/process/Proxy.java) 用 /proxy 前缀及参数分发。原 HERRIN 仅接受完全相等的 /proxy。现在允许命名空间内的安全资源后缀、一次外层编码以及重复同值的少量媒体提示。只把参数转交当前受信回调，校验站点、会话与静态回调所有权，拒绝未知本机服务、路径穿越和重复授权参数。此差异不能证明 25 个被拒地址都属于可修复范围。

0.4.74 在 device.json 记录 buildType 与 debuggable。关注同一会话的 ADDRESS_* 结构分类、ROUTE_*、SELECTION_UNAVAILABLE、PLAYBACK_TERMINAL 及 FIRST_VIDEO_FRAME。summary.txt 只统计事件次数。首帧、回调、路由诊断须按会话关联，不能简单相加。下一次验收需在原来源、原版本、同一合法授权状态下重测。

本地 35 项代理相关测试通过。独立测试驱动新增有效会话下 /proxy/video.mp4 到标准回调及导出字段检查，待实际安装验证。
