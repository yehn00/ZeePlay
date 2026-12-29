<div align="center">

<h1>🚘 ZeePlay 极氪版（Zeekr Edition）</h1>

<p>
  <strong>仅约 11 MB 的轻量满血极氪 CarPlay 接收端</strong><br />
  主测 <strong>高通 8295</strong> · 代码兼容 <strong>8155</strong> · 免盒子 · 免 Root · 免 ADB 侧载即用
</p>

<p>
  <img src="https://img.shields.io/badge/Version-v1.0.48-111111?style=flat-square" alt="Version" />
  <img src="https://img.shields.io/badge/Platform-Zeekr%208295%20%2F%208155-2b6cb0?style=flat-square" alt="Platform" />
  <img src="https://img.shields.io/badge/Size-~11%20MB%20R8-16A34A?style=flat-square" alt="APK Size" />
  <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024--37)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android" />
  <img src="https://img.shields.io/badge/Extensions-5%20Built--in-2563EB?style=flat-square" alt="Extensions" />
  <img src="https://img.shields.io/badge/License-GPL--3.0-orange?style=flat-square" alt="License" />
</p>

<p>
  <a href="#-硬核功能亮点">硬核亮点</a> ·
  <a href="#-三指下滑快捷面板">快捷面板</a> ·
  <a href="#-5-大独立车载扩展">内置扩展</a> ·
  <a href="#-与上游-zeeplay-对比">版本对比</a> ·
  <a href="#-首次使用与热点指引">上手指引</a> ·
  <a href="#-从源码构建">源码构建</a> ·
  <a href="#-常见问题">常见问题</a>
</p>

<br />

<img src="docs/images/home-dark.jpg" alt="ZeePlay 极氪版 启动首页预览" width="92%" />

<p><sub>简洁克制的深 / 浅双色原厂风格界面 · 无线 / 有线一键直连 · 轻便高效，开箱即用</sub></p>

</div>

---

## ✨ 硬核功能亮点

<table>
  <tr>
    <td width="50%" valign="top">
      <h3>🚗 满血 CarPlay Ultra（8295 实车可用）</h3>
      <ul>
        <li><b>原车数据与空调打通</b>：原生 <code>CarSensor</code> 接入车辆状态与车内空调控制，实车读取与调节真实可用。</li>
        <li><b>Dock 智能防遮挡</b>：启用 Ultra 时自动采用主驾侧 Dock，杜绝底部空调栏遮挡应用图标、电量与时间。</li>
        <li><b>有线 / 无线双模直连</b>：HEVC、60fps、流畅视频、缓冲音乐、仪表地图开箱默认就绪。</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <h3>🎧 杜比全景声 & 10 段声学引擎</h3>
      <ul>
        <li><b>1–12 声道统一 10 段 EQ</b>：从普通立体声到 Apple Music 7.1.4（APAC）杜比曲目全程经过 10 段参数均衡与软限幅防破音。</li>
        <li><b>7 套音效预设 + SVC 随速补偿</b>：30–120 km/h 平滑动态增益（默认开启），高速风噪下依然通透饱满。</li>
        <li><b>5.1 / 7.1 环绕上混（实验性）</b>：双精度 80 Hz LFE 低频分频，建轨失败自动回退立体声（默认关闭保护 2 声道功放）。</li>
      </ul>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <h3>📡 极氪原生媒体中心 & 外设无忧</h3>
      <ul>
        <li><b>直连 <code>ZeekrMediaCenterService</code></b>：绕过门面层白名单限制，完整支持原车媒体卡片、封面、歌词、1 Hz 实时进度与方向盘切歌。</li>
        <li><b>蓝牙外设友好</b>：默认保持车机蓝牙开启，蓝牙灵动贴、蓝牙旋钮等外设不断连（同时保留手动防抢播开关）。</li>
        <li><b>逐屏日夜外观自适应</b>：切桌面再返回触控跟手，全屏 / 分屏平滑切换不中断。</li>
      </ul>
    </td>
    <td width="50%" valign="top">
      <h3>⚡ 轻量单包 · 可视化诊断</h3>
      <ul>
        <li><b>约 11 MB 极致体量</b>：R8 全量混淆加固，启动快、占用低、零多余后台负担。</li>
        <li><b>原版极简界面 & 全量汉化</b>：保留清晰耐看的原版设置布局，全量简体中文，无 ADB 环境下自动隐藏无效项。</li>
        <li><b>诊断二维码 + HUD 自检</b>：扫码直出连接、Ultra、ECARX 与 HAB 底层状态，实车排障一步到位。</li>
      </ul>
    </td>
  </tr>
</table>

---

## 🖐 三指下滑快捷面板

在 CarPlay 任意界面 **三指下滑** 即可呼出 `3×4` 可滚动快捷面板，无需退出导航即可高频操控：

<div align="center">
  <img src="docs/images/quick-panel.png" alt="ZeePlay 极氪版 三指下滑 3×4 快捷面板实机视图" width="84%" />
  <br />
  <sub>Android 原生视图实际渲染效果 · 顶部手柄上滑收起 · 滚动不误触</sub>
</div>

<br />

<div align="center">

| 第一列 | 第二列 | 第三列 |
| :---: | :---: | :---: |
| 🏠 **车机桌面** | ◧ **分屏侧栏** | 🧭 **HUD 投屏** |
| 🌙 **夜间模式** | 🎚 **音效 EQ** | 🔊 **环绕上混** |
| ⏱ **性能测试** | 📺 **副屏投屏** | 📷 **转向补盲** |
| 🔄 **重新连接** | 📱 **诊断二维码** | ⏻ **退出应用** |

</div>

> *第 4 行向下滑动即可显示；顶部手柄上滑关闭，滚动防误触。*

---

## 🧰 5 大独立车载扩展

全部扩展均已直接内置在约 11 MB 的单包中，**默认按需关闭，零后台性能损耗**，点开即用：

| 扩展 | 能力说明 | 特色亮点 |
| --- | --- | --- |
| ⏱ **性能测试** | `0–100` / `0–60` / `400m` / `100–0` 制动计时 | 支持一键生成战报长图分享 |
| 📺 **副屏投屏** | 将车机应用投射至后排 / 副驾等副屏 | 完整适配 Android 12+ 应用列表可见性 |
| 📷 **转向补盲**（实验性） | 联动转向灯信号弹出侧方视野浮窗 | 双信号源（智驾 + `CarSensor`）· 免悬浮窗权限 |
| 🎬 **局域网投屏影院** | 手机扫码上传视频链接投屏至主 / 副屏 | 独立 `18080` 端口 · 智能过滤虚拟网卡 · 多 IP 胶囊切换 |
| 📢 **车外喊话探测** | 只读探测车机扬声器通道状态 | 未确认独立车外通道前安全锁定，杜绝车内啸叫 |

---

## ⚔️ 与上游 ZeePlay 对比

| 维度 | 上游 ZeePlay | ZeePlay 极氪版 (`v1.0.48+`) |
| --- | --- | --- |
| 🎯 **适配重心** | 通用 Android / BYD 车机 | **极氪 8295 主测，代码兼容 8155**（免 ADB 侧载） |
| 🏷 **版本体系** | 跟随上游 `0.2.xx` | 自 **`v1.0.48`** 起独立维护 |
| 📦 **安装包体量** | 标准构建 | **~11 MB 单包（R8 加固）**，轻量高速 |
| 🚗 **CarPlay Ultra** | 基础协议 | **实车打通原车车辆数据与空调** + Dock 自动避让 |
| 🎧 **杜比 & 声学** | 常规音频链路 | **1–12 声道 10 段 EQ** · 7 预设 · SVC · 5.1/7.1 上混 |
| 📡 **原车媒体中心** | 基础对接 | **直连 `ZeekrMediaCenterService`**（封面/歌词/进度/方控） |
| 🔵 **蓝牙外设** | 部分场景断开整机蓝牙 | **默认保持开启**，灵动贴 / 旋钮正常使用 |
| ✋ **快捷交互** | 简易菜单 | **三指下滑 `3×4` 可滚动快捷面板（12 项）** |
| 🧰 **车载扩展** | 无 | **内置 5 大独立扩展**（按需启用） |

---

## 🚀 首次使用与热点指引

1. **无线连接热点设置**：开启车机应用里的 **「投屏」热点**，并将名称（SSID）与密码设置为与 ZeePlay 内**完全一致**（区分大小写、不要有多余空格）。
2. **开箱即用默认项**：10 段 EQ、SVC、Ultra、仪表地图、HEVC、60fps、流畅视频、缓冲音乐均已默认开启，连上即享完整体验。
3. **环绕上混按需开启**：多声道环绕上混默认关闭，确认车机功放支持多声道后再切换 `5.1 / 7.1`。
4. **蓝牙防抢播**：默认关闭以保护蓝牙灵动贴 / 旋钮等外设；仅当原车蓝牙音乐反复抢停播放时再手动开启。

---

## 🛠 从源码构建

### 环境要求
- JDK 17+（推荐 JDK 21 / 25）
- Android SDK（`compileSdk 37`，`minSdk 24`）
- 本仓库仅包含开源源码，**不包含**任何第三方 MFi 认证身份、私钥或专有解码库；构建完整运行包时请通过本地环境变量注入：
  - `DIPLAY_AUTH_ASSETS_DIR`：本地认证资源目录
  - `DIPLAY_APAC_JNI_DIR`：包含 `arm64-v8a/libxcertplay_apac.so` 的本地目录

### 构建命令

```bash
# 运行极氪版单元测试
./gradlew -Pdiplay.edition=zeekr :common:testDebugUnitTest :shared:testDebugUnitTest

# 构建极氪版 APK（开启 R8 混淆加固）
./gradlew -Pdiplay.edition=zeekr -Pzeekr.obfuscate=true :mobile:assembleDebug
```

> 默认包名：`com.shihab.diplay.hudtest`（兼容历史版本直接覆盖升级）。如需临时指定包名用于兼容性对比测试，可附加 `-Pzeekr.appId=<package.name>`。

---

## 📁 目录结构

```text
ZeePlay/
├── docs/images/home-dark.jpg         # 启动首页深色预览图
├── mobile/                           # 应用壳、版本配置与 R8 混淆规则
├── common/
│   ├── src/main/                     # 通用 UI、快捷面板、诊断二维码与设置页
│   └── src/zeekr/                    # 极氪专属适配（车辆/空调/媒体桥接/5 大独立扩展）
└── shared/                           # CarPlay/AirPlay 核心、10 段 EQ、SVC、环绕上混与 NDK 工具
```

---

## ❓ 常见问题

<details>
<summary><b>Q1：从旧版本 0.2.xx 升级到 1.0.48 需要卸载吗？</b></summary>

不需要。`v1.0.48`（`versionCode = 148`）沿用同一包名与签名，直接覆盖安装即可无缝升级。
</details>

<details>
<summary><b>Q2：为什么仓库里没有直接放成品 APK、密钥或杜比库？</b></summary>

公开仓库严格遵守合规与 GPL-3.0 协议，仅开源全部源代码；MFi 认证身份与专有解码库需在本地构建时通过环境变量自行注入。
</details>

<details>
<summary><b>Q3：开启 ZeePlay 后蓝牙灵动贴或旋钮还能用吗？</b></summary>

可以。默认不关闭车机蓝牙，蓝牙外设与无线 CarPlay 互不冲突；只有手动开启“CarPlay 期间关闭车机蓝牙”时才会暂停车机蓝牙。
</details>

<details>
<summary><b>Q4：8295 车机 HUD 投屏支持情况如何？</b></summary>

内置仪表地图、`DimInteraction` 与 `libhabprobe.so` 底层探针自检。受不同极氪车型与固件版本的系统权限策略影响，部分 8295 固件的 HAB `1702` 通道仍在实车验证中。
</details>

---

## 🙏 致谢与协议

- 上游项目：[iheeleme/ZeePlay](https://github.com/iheeleme/ZeePlay)
- 协议基础：`xcertplay`（GPL-3.0）
- 本项目遵循 **[GNU General Public License v3.0](LICENSE)** 开源，仅供学习与技术研究。
