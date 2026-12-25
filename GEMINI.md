# GEMINI.md — HERRIN Gemini 开发入口

本文件为 Gemini 开发者在本仓库工作时的统一入口，所有工程规范、架构边界、构建门禁及最新交接状态请同时遵循：

- 共享规范与安全边界：[AGENTS.md](AGENTS.md)
- 唯一最新交接入口与续跑位置：[HANDOFF.md](HANDOFF.md)

## 基本开发准则

1. **分支与 PR 约束**：当前开发分支为 `codex/herrin-p0-live-playback-20261110`，对应 Draft PR `#85`。保持 Draft 状态，不合并默认主分支、不强推、不创建无关 PR。
2. **禁止破坏 GitHub Pages 原型**：根目录 `index.html`、`icon.svg`、`manifest.webmanifest`、`apple-touch-icon.png` 为交互设计参考，不得修改、移动或删除。
3. **串行开发与资源控制**：严格串行开发，不启用子代理或 Superpowers。不重复全量扫描仓库，精准阅读目标文件与行段；新增逻辑与 UI 拆分为独立 `.kt` 文件，防止 `MainActivityKt.Herrin` 超出 JVM 64KiB 方法字节码上限。
4. **单播放器与静态门禁**：每次提交前必须执行本地离线门禁检查：
   ```sh
   python3 android-tv/scripts/check_static.py
   python3 -m unittest discover -s android-tv/scripts -p 'test_check_playback_boundary.py' -v
   python3 -m unittest discover -s scripts/m467 -p 'test_verify_native_kit.py' -v
   PYTHONPATH=android-tv/fongmi-kernel python3 -m unittest discover -s android-tv/fongmi-kernel/tests -v
   node --check android-tv/app/src/main/assets/config/center.js
   node --check android-tv/scripts/phone_center_browser_test.cjs
   git diff --check
   ```
5. **CI 控制与交接更新**：
   - 中间开发批次 commit message 包含 `[skip ci]`，避免浪费全量 CI。
   - 集中开发完成后，使用包含 `[device-audit] [dec05-audit]`（不含 `[skip ci]`）的交付 commit 触发 `HERRIN P0 Serial Verification` 完整回归与 APK 产出。
   - 每完成一个重要开发批次，必须同步更新 [HANDOFF.md](HANDOFF.md)，保证任何 AI（Gemini / Codex）可直接无缝接手。

## 长期开发与云端同步规范（多 AI 轮换）

1. 持续在 `codex/herrin-p0-live-playback-20261110` 与 Draft PR `#85` 推进；保持 Draft 状态，不合并默认主分支、不强推、不新建无关 PR。
2. 每完成一个重要开发批次即更新 [HANDOFF.md](HANDOFF.md) 及相关问题台账，分批提交并推送至 GitHub，防止额度耗尽、会话中断或本地故障丢失进度。
3. 中间开发提交遵循 `[skip ci]`；完成主要开发任务后统一推送不含 `[skip ci]` 的交付 commit（含 `[device-audit] [dec05-audit]`）触发完整 CI，持续检查结果并精准根因修复，最终交付可用 APK 下载链接、饭太硬配置地址（`http://www.饭太硬.net/tv`）、Commit SHA 与 CI 链接。
4. 保证最终本地代码与 GitHub 远端同步且工作区干净，严禁上传密码、Token、Cookie、私人媒体地址及本地缓存（如 `__pycache__`、构建缓存）。
5. 如遇额度不足或中断，停止前提交并推送已完成的安全修改及准确续跑位置；如发现远端存在其他 AI 的新提交，先检查差异并安全集成，不得覆盖已有开发成果。
