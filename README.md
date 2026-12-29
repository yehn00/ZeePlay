<div align="center">

# 🚘 ZeePlay 极氪版（Zeekr Edition）

**专为极氪车机打造的无线 / 有线 CarPlay 接收端**

主测 **8295** · 代码兼容 **8155** · **免 ADB 侧载即用** · 自 **`v1.0.48`** 起独立维护

![Version](https://img.shields.io/badge/Version-v1.0.48-111111?style=flat-square)
![Platform](https://img.shields.io/badge/Platform-Zeekr%208295%20%2F%208155-2b6cb0?style=flat-square)
![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024--37)-34a853?style=flat-square)
![License](https://img.shields.io/badge/License-GPL--3.0-orange?style=flat-square)

<br />

<img src="docs/images/home-dark.jpg" alt="ZeePlay 极氪版 启动首页预览" width="90%" />

<sub>简洁克制的深 / 浅双色原厂风格界面 · 无线 & 有线一键连接 · 打开即用</sub>

</div>

---

## ✨ 为什么选择 ZeePlay 极氪版？

基于上游 [iheeleme/ZeePlay](https://github.com/iheeleme/ZeePlay) 与 `xcertplay`（GPL-3.0）深度演化，不只是“能投屏”，而是把 **CarPlay Ultra、杜比全景声调音、三指快捷交互、车载实用扩展** 全部做进了极氪车机体验里：

- 🚗 **CarPlay Ultra 实车可用**：接通极氪原车 `CarSensor` 车辆数据与空调控制，状态读取与调节真实可用，底部 Dock 智能避让空调栏不遮挡。
- 🎧 **杜比全景声 & 声学引擎**：完整打通 **1–12 声道 10 段参数均衡（EQ）** 与软限幅，支持 Apple Music 7.1.4（APAC）杜比曲目、**7 套音效预设**、**SVC 随速音量补偿**（30–120 km/h）以及 **5.1 / 7.1 环绕上混**（默认关闭防 2 声道功放缺人声）。
- ⚡ **开箱即用，外设无忧**：10 段 EQ、SVC、Ultra、仪表地图、HEVC、60fps、流畅视频、缓冲音乐全部默认就绪；**默认保持车机蓝牙开启**，蓝牙灵动贴、旋钮等外设不断连。
- ✋ **三指下滑 `3×4` 快捷面板**：随时唤醒 12 项高频操作，不用退出导航就能调音效、切分屏、开扩展。
- 🧰 **5 大独立车载扩展**：默认按需关闭，不影响主连接，想玩的时候点开即用。
- 🔍 **可视化诊断**：内置诊断二维码与 HUD 自检工具，一扫即可定位连接与显示状态。

---

## 🖐 三指下滑快捷面板（3×4 共 12 项）

| 首屏（9 项高频操作） | | |
| :---: | :---: | :---: |
| 🏠 **车机桌面** | ◧ **分屏侧栏** | 🧭 **HUD 投屏** |
| 🌙 **夜间模式** | 🎚 **音效 EQ** | 🔊 **环绕上混** |
| ⏱ **性能测试** | 📺 **副屏投屏** | 📷 **转向补盲** |

> 向下滑动第 4 行：**🔄 重连** · **📱 诊断码** · **⏻ 退出**

---

## 🧰 5 大独立车载扩展

- ⏱ **性能测试**：`0–100` / `0–60` / `400m` / `100–0` 制动计时，一键生成战报长图。
- 📺 **副屏投屏**：将车机应用投射至后排 / 副驾等副屏，支持读取车机已安装应用列表。
- 📷 **转向补盲（实验性）**：联动原车转向灯信号，在 CarPlay 内弹出浮窗预览（免悬浮窗权限）。
- 🎬 **局域网投屏影院**：独立 `18080` 端口不撞 CarPlay，自动识别车机可用 IP 并支持多网卡切换，手机扫码即可投片。
- 📢 **车外喊话探测**：仅只读探测扬声器通道，确认独立车外通道前保持安全锁定，防止车内啸叫。

---

## ⚔️ 与上游 ZeePlay 的区别

| 维度 | 上游 ZeePlay | ZeePlay 极氪版 (`1.0.48+`) |
| --- | --- | --- |
| 🎯 目标平台 | 通用 Android / BYD 等 | 极氪 8295 主测，兼容 8155（免 ADB 侧载） |
| 🏷 版本体系 | 跟随上游 `0.2.xx` | 自 `1.0.48` 起独立维护 |
| 🚗 CarPlay Ultra | 基础支持 | 实车打通原车车辆数据与空调控制 + Dock 防重叠 |
| 🎵 声学与杜比 | 基础音频输出 | 1–12 声道 10 段 EQ、7 套预设、SVC、5.1/7.1 上混 |
| 📡 媒体中心 | 常规对接 | 直连 `ZeekrMediaCenterService`，支持封面/歌词/进度/方控 |
| 🔵 蓝牙外设 | 默认可能暂停车机蓝牙 | 默认保持开启，保护灵动贴 / 蓝牙旋钮等外设 |
| ✋ 快捷交互 | 简易菜单 | 三指下滑 `3×4` 可滚动快捷面板（12 项） |
| 🧰 车载扩展 | 无 | 5 个独立按需启用扩展 |

---

## 📌 上手小贴士

- **无线连接热点设置**：请开启车机应用里的 **「投屏」热点**，并将名称（SSID）与密码设置成与 App 内**完全一致**（区分大小写、不要有多余空格）。
- **杜比 & 声道建议**：10 段 EQ 与 SVC 默认开启；多声道环绕上混默认关闭，确认车机功放支持多声道后再切换 `5.1 / 7.1`。
- **原版极简界面**：保留原版简洁清晰的设置布局，全量简体中文，无 ADB 环境下自动隐藏无效系统项。

---

## 🛠 从源码构建

### 环境要求
- JDK 17+（推荐 JDK 21 / 25）
- Android SDK（`compileSdk 37`，`minSdk 24`）
- 本仓库**不包含**任何第三方 MFi 认证身份、私钥或专有解码库；构建完整运行包时请通过本地环境变量注入：
  - `DIPLAY_AUTH_ASSETS_DIR`：本地认证资源目录
  - `DIPLAY_APAC_JNI_DIR`：包含 `arm64-v8a/libxcertplay_apac.so` 的本地目录

### 常用命令

```bash
# 运行极氪版单元测试
./gradlew -Pdiplay.edition=zeekr :common:testDebugUnitTest :shared:testDebugUnitTest

# 构建极氪版 APK（启用 R8 混淆加固）
./gradlew -Pdiplay.edition=zeekr -Pzeekr.obfuscate=true :mobile:assembleDebug
```

---

## 🙏 致谢与开源协议

- 上游项目：[iheeleme/ZeePlay](https://github.com/iheeleme/ZeePlay)
- 协议基础：`xcertplay`（GPL-3.0）
- 开源协议：**[GNU General Public License v3.0](LICENSE)**
