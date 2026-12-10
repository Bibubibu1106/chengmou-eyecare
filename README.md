# 澄眸 (ChengMou) · 跨端用眼节律与强制远眺提醒

> 支持 **Android 手机 / 平板 (`澄眸.apk`) + macOS + Windows + iPhone / iPad** 多端时间片去重合并计时，累计观看屏幕达标（如手机 15 分钟 + 平板 15 分钟 = 30 分钟）即刻触发全屏纯黑远眺护眼提醒。

- **在线网页版 (PWA)**：<https://bibubibu1106.github.io/chengmou-eyecare/>
- **GitHub 仓库**：<https://github.com/Bibubibu1106/chengmou-eyecare>

## 核心特性

1. **多端时间片去重合并 (`chengmou_eyecare_sync_v1.json`)**：
   - 采用 30 秒粒度时间片取多端并集：接力看不同设备自动累加，同一分钟同时看两块屏幕自动去重不双倍计算。
   - 所有设备息屏/离开达设定时长（默认 5 分钟）视为自然休息，自动清零本轮累计。
2. **自定义护眼节律与应急控制**：
   - 支持自由调节连续用眼阈值（20 / 30 / 45 / 50 分钟及 1~240 分钟滑块）与强制黑屏秒数（20s / 60s / 2m / 3m 及 5~600 秒滑块）。
   - 黑屏远眺界面内置 **「延后 5 分钟」** 与 **「长按跳过本次」**。
3. **全平台覆盖**：
   - **Android 手机 & 平板**：安装根目录下的 [`澄眸.apk`](./澄眸.apk)，开启「显示在其他应用上层」与「忽略电池优化」，后台自动监测亮屏并跨应用拉起原生纯黑遮罩层。
   - **macOS & Windows 电脑**：运行 [`desktop/chengmou_desktop.py`](./desktop/chengmou_desktop.py)（或双击 `启动澄眸_Mac.command` / `启动澄眸_Windows.vbs`），自动检测键鼠闲置，达标弹出置顶无边框黑屏。
   - **iPhone & iPad**：将网页版添加到主屏幕，或配合 [`ios/chengmou_ios_scriptable.js`](./ios/chengmou_ios_scriptable.js) 与快捷指令自动化执行系统级「锁定屏幕」。
