# ZeePlay 极氪版（Zeekr Edition）

面向极氪车机（主测 **8295**，代码兼容 **8155**，支持**免 ADB 侧载**）深度适配的无线 / 有线 CarPlay 接收端。

本项目基于 [iheeleme/ZeePlay](https://github.com/iheeleme/ZeePlay) 与 `xcertplay`（GPL-3.0）演进，自 **`v1.0.0`** 起独立维护版本号，专注于极氪车机硬件特性、声学链路、CarPlay Ultra、原厂风 UI 与实用车载扩展。

> **免责声明**：本仓库仅包含开源源代码，**不包含**任何第三方 MFi 认证身份、私钥或专有二进制解码库（如 `libxcertplay_apac.so`）。如需完整构建运行包，请自行准备合规的本地运行时资源并遵守 GPL-3.0 协议。

---

## 核心特性

### 1. CarPlay Ultra 实车适配（8295 已验证）
- 接通极氪原车 `CarSensor` 车辆数据与空调控制链路，实车已验证状态读取与调节正常。
- **底部 Dock 智能避让**：启用 CarPlay Ultra 时，自动将底部 Dock 重定向至主驾侧，避免底部空调栏遮挡应用图标、电量与时间。

### 2. 声学引擎与杜比全景声
- **1–12 声道统一 10 段参数均衡（EQ）与软限幅**：修复 12 声道 7.1.4（APAC）杜比曲目静默跳过 EQ 的问题。
- **APAC 7.1.4 声道映射修正**：修复侧/后环绕声道错位（`SL/SR ↔ BL/BR`），补齐多声道建轨诊断信息。
- **7 套 EQ 预设 + SVC 随速音量补偿**：随车速（30–120 km/h）柔和动态补偿（默认开启）。
- **多声道环绕上混（实验性）**：支持 `关闭 / 5.1 / 7.1`（双精度 80 Hz LFE 分频；默认关闭以防止 2 声道功放缺人声，建轨失败自动回退立体声）。

### 3. 车机稳定性与开箱即用体验
- **修复切桌面返回后触控假死**：快捷面板退出及 `onResume` 恢复手势覆盖层，解决“画面动但点不动”。
- **修复分屏切换断连**：放宽视图比例容差（`MAX_ASPECT_MISMATCH = 1.85`）并修正未旋转尺寸计算。
- **蓝牙外设保护**：默认**不关闭整机蓝牙**，避免蓝牙灵动贴、蓝牙旋钮等外设断连（仍保留手动防抢播开关）。
- **「投屏」热点强引导**：在首页、连接设置、编辑弹窗明确引导与车机「投屏」热点保持一致的 SSID/密码。
- **直连极氪媒体中心**：`ZeekrMediaSource` 直连 `ecarx.xsf.mediacenter.ZeekrMediaCenterService`，绕过门面层白名单限制，支持媒体卡片、封面、歌词、1 Hz 实时进度与方向盘按键控制；已对齐 `IMediaCenterSvc` / `IStateRecoverApiSvc` 协议常量。
- **精简无效项 & 全量简体中文**：在极氪无 ADB 场景下隐藏无效的 ADB / BYD 专属开关，补齐全部中文文案。

### 4. 极氪原厂风单色 UI & 三指快捷面板
- **设置页方案 B**：克制的深/浅原厂单色视觉语言（`#17181B` 卡片、`1px` 细描边、实心/描边胶囊按钮、分段胶囊选择器、2 列功能卡片网格）。
- **三指下滑 `3×4` 快捷面板（12 项）**：首屏集成车机桌面、分屏侧栏、HUD 投屏、夜间模式、音效 EQ、环绕上混、性能测试、副屏投屏、转向补盲；下滑显示重连、诊断码与退出。

### 5. 5 大独立车载扩展（默认按需关闭，不影响主连接）
- **性能测试**：`0–100 / 0–60 / 400m / 100–0` 计时与战报长图生成。
- **副屏投屏**：将车机应用投射至后排 / 副驾副屏（已补齐 Android 12+ `<queries>` 可见性）。
- **转向补盲（实验性）**：融合 `ZeekrPilotSignalClient` 与原车 `CarSensor` 双转向灯信号源，应用内浮窗预览，无需悬浮窗权限。
- **局域网投屏影院**：独立 `18080` 端口；智能过滤虚拟/蜂窝网卡并按 `ap/swlan/softap > wlan/wifi > eth` 排序，支持多 IP 胶囊切换与手机扫码投屏。
- **车外喊话探测**：仅只读探测扬声器通道，未检测到独立车外通道前锁定禁用以防车内啸叫。

### 6. 诊断工具与 HUD 状态说明
- 内置**显示诊断二维码**、**屏幕状态摘要**与 **HUD 自检**（含 `libhabprobe.so` 底层通道探测与 `errno` 上报）。
- **当前状态说明**：受不同车机固件与系统权限策略限制，部分 8295 固件的 HAB `1702` HUD 通道仍在实车验证中。

---

## 与上游 ZeePlay 的主要差异

| 维度 | 上游 ZeePlay | ZeePlay 极氪版 (`1.0.0+`) |
| --- | --- | --- |
| 目标平台 | 通用 Android 车机 / BYD 等 | 极氪 8295 主测，兼容 8155（免 ADB 侧载） |
| 版本号体系 | 跟随上游 `0.2.xx` | 自 `1.0.0` (`versionCode = 100`) 起独立维护 |
| CarPlay Ultra | 基础/实验支持 | 实车打通原车车辆数据与空调；底部 Dock 自动防遮挡 |
| 声学与杜比 | 常规链路 | 1–12 声道 10 段 EQ、7.1.4 声道修正、7 套预设、SVC、5.1/7.1 上混 |
| 蓝牙外设 | 默认可能关闭车机蓝牙 | 默认关闭“断开整机蓝牙”，保护灵动贴/旋钮等外设 |
| 设置页与交互 | 通用表单 + 简易菜单 | 原厂风单色方案 B + 三指 `3×4` 可滚动快捷面板 |
| 车载扩展 | 无 | 5 个独立按需启用扩展 |

---

## 从源码构建

### 环境要求
- JDK 17+（推荐 JDK 21/25）
- Android SDK（`compileSdk 37`，`minSdk 24`）
- 可选本地环境变量（用于极氪版运行时资产注入，仓库不包含这些文件）：
  - `DIPLAY_AUTH_ASSETS_DIR`：本地认证资源目录
  - `DIPLAY_APAC_JNI_DIR`：包含 `arm64-v8a/libxcertplay_apac.so` 的本地目录

### 常用命令

```bash
# 运行极氪版关键单元测试
./gradlew -Pdiplay.edition=zeekr :common:testDebugUnitTest :shared:testDebugUnitTest

# 校验标准版编译
./gradlew -Pdiplay.edition=standard :common:compileDebugKotlin

# 构建极氪版 Debug APK（开启 R8 混淆加固）
./gradlew -Pdiplay.edition=zeekr -Pzeekr.obfuscate=true :mobile:assembleDebug
```

> 默认包名：`com.shihab.diplay.hudtest`（兼容历史版本覆盖升级）。如需临时指定包名用于兼容性测试，可附加 `-Pzeekr.appId=<package.name>`。

---

## 目录结构概览

- `mobile/`：应用壳、版本配置、R8 混淆规则与 `zeekr` 覆盖配置
- `common/`：UI、设置页（方案 B）、快捷面板、诊断二维码、以及 `src/zeekr/` 下的极氪专属适配（车辆/空调/媒体桥接/5 大独立扩展）
- `shared/`：CarPlay/AirPlay 协议核心、音视频解码、10 段 EQ、SVC、环绕上混、本地 NDK 工具

---

## 致谢与协议

- 上游项目：[iheeleme/ZeePlay](https://github.com/iheeleme/ZeePlay)
- 协议基础：`xcertplay`（GPL-3.0）
- 极氪媒体中心直连思路参考：社区开源生态相关研究
- 本项目遵循 **[GNU General Public License v3.0](LICENSE)** 开源。
