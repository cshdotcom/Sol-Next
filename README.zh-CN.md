<div align="center">

[English](README.md) · **简体中文** · [全部 26 种语言](docs/README.zh-CN.md#多语言文档)

<h1><img src="https://solnext.app/media/codex-go.png" width="46" align="middle" alt="codex go"> codex go</h1>

**让 Codex 在后台操作安卓应用，主屏留给你。**<br>原生 Codex CLI 和虚拟屏都在手机上运行。

<a href="https://dl.solnext.app/fast/?lang=zh"><img src="https://solnext.app/media/readme/download-zh.svg" alt="下载 Android ARM64 版"></a> <a href="https://github.com/chongyangzhang92-hub/codex-go"><img src="https://solnext.app/media/readme/star-zh.svg" alt="在 GitHub 上给 codex go 点 Star"></a><br>
<sub>[Build 1124](#release) · Android 10–17 · 免 Root · [其他平台](#platforms)</sub>

[下载 Build 1124 源码 ZIP](https://github.com/chongyangzhang92-hub/codex-go/archive/refs/tags/v0.3.9-build.1124.zip) · [一键编译 ARM64 正式版和签名说明](docs/BUILD-ANDROID.md#中文说明)

<a href="https://github.com/chongyangzhang92-hub/codex-go"><img src="https://img.shields.io/github/stars/chongyangzhang92-hub/codex-go?style=flat-square&color=f59e0b" alt="GitHub Stars"></a> <a href="https://github.com/chongyangzhang92-hub/codex-go/releases"><img src="https://img.shields.io/github/downloads/chongyangzhang92-hub/codex-go/total?style=flat-square&color=2563eb" alt="GitHub 发布包下载量"></a> <a href="https://github.com/chongyangzhang92-hub/codex-go/forks"><img src="https://img.shields.io/github/forks/chongyangzhang92-hub/codex-go?style=flat-square&color=7c3aed" alt="GitHub Fork 数"></a> <a href="https://trendshift.io/repositories/384785"><img src="https://img.shields.io/badge/Trendshift-%E8%B6%8B%E5%8A%BF-3f51b5?style=flat-square" alt="查看 Trendshift 趋势"></a>

[演示](#live-demos) · [实机图](#screenshots) · [三步上手](#start) · [文档](docs/README.zh-CN.md) · [趋势与榜单](#star-history)

</div>

<a name="media-showcase"></a>
<a name="live-demos"></a>

<!-- codex-go-101 -->
<p align="center"><a href="https://solnext.app/101.html?lang=zh"><strong>看 35 秒实录 · 一句话下完 101 手象棋（模拟器，含加速）</strong></a></p>

<p align="center">
  <a href="https://solnext.app/watch/zh/"><picture><source media="(prefers-reduced-motion: reduce)" srcset="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain-poster.png"><img src="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain-preview.gif" width="24%" alt="淘宝商家说是拆机卡，codex go 追问标题为何写全新"></picture></a>
  <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4"><picture><source media="(prefers-reduced-motion: reduce)" srcset="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain-poster.png"><img src="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain-preview.gif" width="24%" alt="核算 RTX 5090 含税价格并向卖家还价"></picture></a>
  <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4"><picture><source media="(prefers-reduced-motion: reduce)" srcset="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel-poster.png"><img src="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel-preview.gif" width="24%" alt="Codex CLI 与 Skydive 虚拟屏中英文实录"></picture></a>
  <a href="https://solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4"><picture><source media="(prefers-reduced-motion: reduce)" srcset="https://solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash-poster.png"><img src="https://solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash-preview.gif" width="18%" alt="使用 DeepSeek Flash 语音打开抖音，实录 5.7 秒"></picture></a>
</p>

<p align="center">
  <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4">▶&nbsp;淘宝核对成色&nbsp;0:20</a> &nbsp; <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4">▶&nbsp;算含税价并还价&nbsp;0:32</a> &nbsp; <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4">▶&nbsp;中英演示合集&nbsp;0:52</a> &nbsp; <a href="https://solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4">▶&nbsp;语音打开抖音&nbsp;0:06</a>
</p>

**标题写着“全新”，卖家却说是拆机卡。** 看 codex go 怎样在淘宝追问 RTX 5090 的成色和保修，再算含税价、跟商家还价。

**[看 20 秒实录 · 九语字幕](https://solnext.app/watch/zh/)** · [分享素材](docs/GLOBAL_LAUNCH.md) · **[看全部 10 段录像](https://solnext.app/demo.html)** · 录像来自早期版本，下方是 Build 1104 实机界面。

<details>
<summary>视频下载与发布版本</summary>

| 实录 | 发布版本 | MP4 |
| --- | --- | --- |
| 淘宝核对成色 | 1081 | [高速](https://dl.solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4) · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-audit-bargain.mp4) |
| 算含税价并还价 | 1081 | [高速](https://dl.solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4) · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-bargain.mp4) |
| 中英演示合集 | 1081 | [高速](https://dl.solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4) · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-codex-skydive-global-reel.mp4) |
| 语音打开抖音 | 1086 | [高速](https://dl.solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4) · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1086/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4) |

</details>

<a name="screenshots"></a>
<a name="media-evidence"></a>

## Build 1104 实机界面

<p align="center">
  <a href="docs/media/v038/codex-go-1104-overview-zh.png"><img src="https://solnext.app/media/v038/codex-go-1104-overview-zh.png" width="100%" alt="Build 1104 安卓四屏总览，依次为 Codex 聊天主页、手机工具侧栏、模型与登录、权限与无线调试"></a>
  <br><sub>Build 1104 · Codex 聊天 · 手机工具 · 模型与登录 · 权限与无线调试</sub>
</p>

<p align="center">
  <a href="docs/media/v038/codex-go-self-compile-120hz.jpg"><img src="https://solnext.app/media/v038/codex-go-self-compile-120hz.jpg" width="26%" alt="手机自编译"></a>
  <a href="docs/media/v038/codex-go-dot-muse-handheld.jpg"><img src="https://solnext.app/media/v038/codex-go-dot-muse-handheld.jpg" width="43%" alt="Dot 云端助理"></a>
  <a href="docs/media/v038/codex-go-latency-tps-benchmark.jpg"><img src="https://solnext.app/media/v038/codex-go-latency-tps-benchmark.jpg" width="25%" alt="历史测速记录"></a><br>
  <sub>手机自编译 &nbsp; · &nbsp; Dot 云端助理 &nbsp; · &nbsp; 历史测速记录</sub>
</p>

<details>
<summary>展开 5 张原图，查看聊天、工具、模型、权限和终端</summary>

<p align="center">
  <a href="docs/media/v038/codex-go-1104-home-zh.png"><img src="https://solnext.app/media/v038/codex-go-1104-home-zh.png" width="31%" alt="Build 1104 Codex 聊天主页"></a>
  <a href="docs/media/v038/codex-go-1104-sidebar-zh.png"><img src="https://solnext.app/media/v038/codex-go-1104-sidebar-zh.png" width="31%" alt="Build 1104 侧栏与手机工具"></a>
  <a href="docs/media/v038/codex-go-1104-models-zh.png"><img src="https://solnext.app/media/v038/codex-go-1104-models-zh.png" width="31%" alt="Build 1104 模型设置和 ChatGPT 官方登录"></a>
  <a href="docs/media/v038/codex-go-1104-permissions-zh.png"><img src="https://solnext.app/media/v038/codex-go-1104-permissions-zh.png" width="31%" alt="Build 1104 权限与无线调试设置"></a>
  <a href="docs/media/v038/codex-go-1104-terminal.png"><img src="https://solnext.app/media/v038/codex-go-1104-terminal.png" width="31%" alt="Build 1104 Codex CLI 终端"></a>
</p>

</details>

<details>
<summary>更多往期录像与界面实录</summary>

<a name="真机上眼见为实"></a>

前六张动图可点开看手机录屏，最后两张可放大查看。

<p align="center">
  <a href="https://solnext.app/media/v030/demo-v030-taobao.mp4"><img src="https://solnext.app/media/v030/demo-v030-taobao-preview.gif" width="28%" alt="淘宝显卡比价 · v0.3.0"></a>
  <a href="https://solnext.app/media/v030/demo-v030-multiscreen.mp4"><img src="https://solnext.app/media/v030/demo-v030-multiscreen-preview.gif" width="28%" alt="双虚拟屏并行操作 · v0.3.0"></a>
  <a href="https://solnext.app/media/v030/demo-v030-douyin.mp4"><img src="https://solnext.app/media/v030/demo-v030-douyin-preview.gif" width="28%" alt="抖音搜索并播放 · v0.3.0"></a><br>
  <sub>淘宝比价 · 双屏并行 · 抖音搜索（v0.3.0）</sub>
</p>

<p align="center">
  <a href="https://solnext.app/media/v031/demo-v031-asktao-quests.mp4"><img src="https://solnext.app/media/v031/demo-v031-asktao-quests-preview.gif" width="28%" alt="语音指挥《问道》做任务 · v0.3.1"></a>
  <a href="https://solnext.app/media/v030/demo-v030-asktao.mp4"><img src="https://solnext.app/media/v030/demo-v030-asktao-preview.gif" width="28%" alt="《问道》画中画跑任务 · v0.3.0"></a>
  <a href="https://solnext.app/media/demo/sol-next-demo.mp4"><img src="https://solnext.app/media/demo/sol-next-demo-preview.gif" width="28%" alt="淘宝找商家、拟讲价消息 · v0.1.0-beta"></a><br>
  <sub>语音做任务（v0.3.1） · 画中画（v0.3.0） · 淘宝议价（v0.1.0-beta）</sub>
</p>

<p align="center">
  <a href="docs/media/v030/demo-v030-walkthrough.gif"><img src="https://solnext.app/media/v030/demo-v030-walkthrough.gif" width="28%" alt="Android 17 界面轮播 · v0.3.0"></a>
  <a href="docs/media/sol-next-hero-demo.gif"><img src="https://solnext.app/media/sol-next-hero-demo.gif" width="53%" alt="早期宣传动图 · Sol Next 8.0.1 · Build 801"></a><br>
  <sub>Android 17 界面（v0.3.0） · Sol Next 8.0.1（Build 801）</sub>
</p>

[观看全部十段原片](https://solnext.app/demo.html) · [下载《问道》语音任务原片（2 分 21 秒）](https://dl.solnext.app/media/demo-v031-asktao-quests.mp4)

### 界面实录（录制于 v0.3.0）

全部是 Android 17 真机实拍，所见即所得。

[![Android 17 实机：60 FPS 横屏游戏画中画、竖屏游戏虚拟摇杆、未收录游戏的自动识别。](https://solnext.app/media/v030/showcase-game-multiscreen.png)](docs/media/v030/showcase-game-multiscreen.png)

**三种打法。** 60 FPS 横屏游戏放大成画中画，上方还挂着 5.6 秒的四步任务回放；竖屏游戏，摇杆和技能就在你拇指底下；还有一款系统从没见过的新游戏，仅凭画面就被认出来、自动摆正。

[![Android 17 实机：四块虚拟屏矩阵墙、在虚拟屏内直控系统设置、v0.3.0 导航抽屉。](https://solnext.app/media/v030/showcase-vscreen-connectors.png)](docs/media/v030/showcase-vscreen-connectors.png)

**四部手机，一个口袋。** 四块隔离屏幕同时工作的矩阵墙；在画中画里直接打开系统设置、却不抢你自己屏幕焦点的瞬间；以及 v0.3.0 的导航抽屉。

[![闪应用工坊、离线运行的生成小应用、可搜索的 36 语言选择器。](https://solnext.app/media/v030/showcase-workbench-miniapps.png)](docs/media/v030/showcase-workbench-miniapps.png)

**一句话做出来的。** 闪应用工坊；一个完全断网也能运行的小应用；以及支持完整从右向左排版的 36 语言搜索选择器。

</details>

<details>
<summary>选择 26 种文档语言</summary>

<a href="docs/i18n/README.en.md">English</a> · <a href="docs/i18n/README.zh-CN.md">简体中文</a> · <a href="docs/i18n/README.zh-TW.md">繁體中文</a> · <a href="docs/i18n/README.ja.md">日本語</a> · <a href="docs/i18n/README.ko.md">한국어</a> · <a href="docs/i18n/README.es.md">Español</a> · <a href="docs/i18n/README.fr.md">Français</a> · <a href="docs/i18n/README.de.md">Deutsch</a> · <a href="docs/i18n/README.pt.md">Português</a> · <a href="docs/i18n/README.it.md">Italiano</a> · <a href="docs/i18n/README.ru.md">Русский</a> · <a href="docs/i18n/README.ar.md">العربية</a> · <a href="docs/i18n/README.hi.md">हिन्दी</a> · <a href="docs/i18n/README.id.md">Bahasa Indonesia</a> · <a href="docs/i18n/README.vi.md">Tiếng Việt</a> · <a href="docs/i18n/README.th.md">ไทย</a> · <a href="docs/i18n/README.tr.md">Türkçe</a> · <a href="docs/i18n/README.nl.md">Nederlands</a> · <a href="docs/i18n/README.pl.md">Polski</a> · <a href="docs/i18n/README.ms.md">Bahasa Melayu</a> · <a href="docs/i18n/README.uk.md">Українська</a> · <a href="docs/i18n/README.sv.md">Svenska</a> · <a href="docs/i18n/README.bn.md">বাংলা</a> · <a href="docs/i18n/README.ur.md">اردو</a> · <a href="docs/i18n/README.fa.md">فارسی</a> · <a href="docs/i18n/README.fil.md">Filipino</a>

</details>

<a name="start"></a>
<a name="quick-start"></a>

## 三步上手

1. **安装**　[下载 Android ARM64 版](https://dl.solnext.app/fast/?lang=zh)，已有正式版可直接覆盖安装。其他设备看[安装指南](#platforms)。
2. **选模型**　登录后选择账号提供的模型，也可以在 CC Switch 里[接入自己的服务](docs/guides/BYOK_SETUP.md)。
3. **开虚拟屏**　按手机提示授权并启动本地助手。Android 12 及以上支持无线自动配对。Android 10–11 可复用已有配对，首次设置可能需要 USB。

试试把这段话发给 codex go。

> 帮我在淘宝和京东各找一张全新的 RTX 5090 单卡。列出到手价、保修和链接。把拆机卡、整机和显卡坞单独标出来。不要联系卖家或下单。

支持多屏的手机可以让两家平台各用一块虚拟屏。你可以中途补一句“只看自营”，也可以接手一块屏幕登录，另一块继续查。

[复制更多任务](https://solnext.app/try.html?lang=zh&src=repo) · [了解多屏与接管](#capabilities) · [查看权限截图](docs/media/v038/codex-go-1104-permissions-zh.png)

## 在手机上能做什么

| 想做的事 | 从这里开始 |
| --- | --- |
| 同时查几家店 | 在兼容设备上可以开 1–4 块虚拟屏。用 `/screens` 查看进度、暂停或接手。 |
| 对着画面提问 | 用「Skydive 实时看屏」共享屏幕，用「Codex 实时语音」追问。 |
| 核对报销单 | 在 `/results` 导入票据，标出重复项，导出 CSV 和来源报告。 |
| 跟进会议和待办 | 把异步任务交给云端电脑上的 Dot，按计划检查进度。 |
| 改代码、跑命令 | 在手机的桌面布局中打开文件树和原生 Codex CLI，查看 Git 改动，编译预览 APK。 |

本地助手运行期间，可以从 Wi-Fi 切换到 4G 或 5G。在线模型仍需联网。

<details>
<summary>Dot 云端助理与手机端自编译</summary>

### 手机上的 Dot 主动助理与云端电脑

Dot 已集成在 codex go 中，可用于跟进事项、整理每日待办、拆解目标、准备会议和接收定时提醒。你可以把异步任务交给云端电脑，同时随身使用手机。模型可选 DeepSeek、OpenAI、Claude、Gemini、OpenRouter 或通过 CC Switch 接入的兼容端点。手机本机还可用原生 Codex CLI 和安卓虚拟屏处理设备内的任务。本项目独立开发，与 OpenAI 无隶属关系。

### APK 内置手机端可编译源码

Build 1124 的 ARM64 APK 内置 `codex-go-source`，安装或升级后会同步至本机工作区和 `/sdcard/CodexGo/`。随包提供的 [`scripts/self-build-on-device.sh`](scripts/self-build-on-device.sh) 可检查源码、运行网页检查、还原资源、准备 SDK，并在安卓手机上编译预览 APK。已有真机记录展示了完整流程：智能体修复 60/120 Hz 触控问题，在手机编译并安装预览版，再以 120 Hz 测量 578 帧滚动，0 次 missed vsync，p50 8 ms、p99 12 ms。[查看上方手机实拍](#media-evidence)。

</details>

<a name="compare"></a>
<a name="why-sol-next"></a>
<a name="why-codex-go"></a>

[DSH Go 和 codex go 怎么选？](https://solnext.app/compare/dsh-go/zh/) 对照安卓后台屏的设置条件、电脑连接和手动接管方式，附双方原文与 [20 秒淘宝实录](https://solnext.app/watch/zh/)。

<details>
<summary>对比不同方案与跨应用工作方式</summary>

### 一件事要跨好几个应用，codex go 怎么做？

| 使用场景 | 常见做法 | 交给 codex go |
| --- | --- | --- |
| 从聊天里找地址，再查路线 | 让对话助手整理地址，自己复制到地图 | 授权后，codex go 可以读取当前页面，把地址带到地图里查。遇到同名地点，先核对再往下走。 |
| 反复执行相同流程 | 用脚本重放一组点击 | codex go 会重新读页面。按钮被遮挡或已经失效时先核对，提交后还没收到回执时避免重复点击。 |
| 同时查几个平台 | 来回切换应用，或另外租用云手机 | 兼容设备上可开最多四块本机虚拟屏。你可以选择单屏依次查，也可以让互不依赖的任务并行。 |
| 想换模型，又要保留工作流 | 跟着单一服务商的工具和计费方式走 | 自选兼容服务或私有端点。文字模型也能使用本机提取的画面线索，执行时可以核对模型用量。 |

<details>
<summary>展开六大优势总览</summary>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://solnext.app/media/v030/sol-next-v030-advantages-dark.png">
  <img src="https://solnext.app/media/v030/sol-next-v030-advantages-light.png" width="100%" alt="codex go v0.3.0 六项核心日常生产力优势">
</picture>

</details>

<a href="docs/media/v038/codex-go-compare-zh.png"><img src="https://solnext.app/media/v038/codex-go-compare-zh.png" width="100%" alt="Build 1104 与单一服务商套壳、云手机 Agent、抢主屏机器人及桌面 DIY 的对比"></a>

</details>

<a name="capabilities"></a>

<details>
<summary>多屏接管、圈搜、票据、游戏和日常助理的使用方法</summary>

以下工作流与命令示例取自 codex go 已公开版本，便于对照源码和早期录像。当前界面的入口和可用工具依设备、权限和版本而异。

### 把任务交给多屏，随时接手其中一块

以开头的比价为例，codex go 会先说明哪些工作可以分开、每一屏负责什么。你可以选单屏、多屏或取消。30 秒内没有选择就按单屏处理，执行中的普通队列也可以切回单屏。

- `/screens` 打开多屏工作台。放大一屏看细节，单独暂停、接管、交还，或重新连接这块屏的预览。
- `/status` 查看已经核实的结果、待答问题和卡住的步骤。某项没查到时，保留其他结果，可以只补做符合条件的未完成查询。
- 在悬浮窗里按屏补充要求，双击悬浮球用语音插话，拖入文字或图片先放进草稿。需要亲自登录时，你可以接手，完成后再交还。

<!-- sol037-workflows -->
通过 `/hub` 查看工作入口，`/handoff` 管理任务交接，`/recall` 核对可复用的记忆和来源。触控准备完成后，可以分别检查点击、保持、变向拖动与多指轨迹。校正需要独立样本和真实重放验证，保持原定的按住、移动时长；没有改善时沿用原坐标。
<!-- /sol037-workflows -->

### 圈出照片里那棵树，接着问

在照片预览里点「圈搜」，或在悬浮窗长按「截屏」。在「搜索指令」中输入“右边那棵黄叶树”，点「重新定位」。如果两棵树很相似，点选目标或手动调框，确认后点「搜索选区」。

`/circle` 先在本机提取线索。确认后，可用文字关键词检索，给纯文本模型提供选区证据，或把选定的裁片交给支持图片的模型。想把画面留在自己手机上，可以在指令中写“仅本机”。证据不足时，叶色只能作为线索。

一条消息还能附 **1–6 张图片**。把几张订单截图按顺序放好，逐张裁切、遮盖姓名或标出差异，再让 codex go 核对型号、金额和日期。

### 把行程、票据和文件连起来

交代一次多城行程后，可以在任务中心只改一站的日期，沿用仍有效的查询结果。浏览器可逐页摘录正文和首张可见表格，确认公开页面后可一次对比最多 6 个标签页，逐页收集最多 12 页。用 `/ask` 带着来源追问。

报销时，打开 `/results`，从你授予只读权限的文件夹里搜索子目录，只导入选中的文件。codex go 可以对图片和 PDF 前三页做本机票据识别、查重、匹配日历候选。核对后导出 CSV 和来源报告。要回看改过什么，可比较文件快照并恢复副本。

### 一天里的 17 项助理工具

点输入框旁的 **＋ → 个人助理**，或输入 `/assist`。问答、整理资料和本机工具都能从这里开始。

| 什么时候用 | 可以怎么做 |
| --- | --- |
| 早晨出门前 | `/brief` 汇总今天的安排、待办和待核对事项。授权后纳入今明两天的系统日程。 |
| 在外地接电话 | 用通话助手查看对方转写与译文。语音和旅行翻译可以听写、朗读，也能拍下菜单或路牌翻译。通话音轨取决于手机和系统支持。 |
| 开会后 | 把录音交给转录助手，校对人名，提取要点，送到笔记。还可以导入演示截图翻译，再用写作助手起草跟进邮件。 |
| 阅读和回复 | 用浏览助手听网页摘要，点选屏幕文字朗读，把剪贴板里的文字去重、脱敏或翻译。按亲身体验起草社交贴文或商品评价。 |
| 整理照片和录音 | 在照片上框选要移动或擦除的内容，试试卡通和油画效果。把草图做成插画，创作壁纸，或给音视频降噪并导出。 |

[17 项工具的用法与设备要求](docs/guides/assistant-036.md) · [今日简报和工作区指南](docs/guides/v037.md)

### 需要等回复的事，也有人记着

`/memory` 管理带期限的偏好和提醒。用 `/followups` 记下在等谁、等什么、什么时候到期。超过 48 小时没有登记回复，或已过截止时间，简报会标出。收到消息后可选取候选答复，核对后结案。

`/duty` 可以在本机给最多 200 条消息样本试跑两套规则，查看哪些回复变了、哪些发生冲突、哪些应该转人工。试跑不发消息。值守默认关闭，指定会话的模板自动回复须明确限时开启，模型建议保留为草稿。

### 教一次流程，下次只换参数

想每周整理一次报价，可以说“教你一个流程”，也可以从 [12 个技能模板](https://solnext.app/recipes/) 开始。用 `/plan` 拆解目标，`/steps` 核对步骤和依赖，`/automate` 设置定时或事件触发。修改尚未执行的步骤时，已核验的结果会保留。

在同一任务里，题目和选项一致的普通问题可以沿用你已选过的答案，改口后旧选择失效。涉及授权、登录、外发、删除或付款时仍需你核对。

### 玩游戏时，让操作权在你和 codex go 之间切换

把横屏游戏放在画中画里，放大窗口接手摇杆，或交还给 codex go 继续。支持分时五指轨迹、拖动、长按和旋转校准。指针显示动作落点，触控体检可以查看是否偏移。实际表现随游戏、设备和界面变化而不同，往期《问道》录像展示了具体操作过程。

### 口袋里的闪应用工坊

想练单词、记开销或做一个专注计时器？描述你要的界面和规则，在手机上试用生成的小应用。可以固定到桌面，保留工程继续改，或分享给别人。只用本地数据的工具离线也能运行。

</details>

<a name="mac-mirror"></a>

<details>
<summary>Mac 镜像、模型用量与常用指令</summary>

### 在 Mac 上操作手机，分窗看任务

用 **[Android 屏幕镜像](mirror-macos/README.md)** 把已授权的 Android 主屏放到 Mac 上，用键盘和鼠标操作。多台手机可以分别开窗。虚拟屏可以并排观察和单独录制，需要接管时，从手机主屏的「多屏工作台」进入。

1. 准备 Apple 芯片 Mac、macOS 14 或更高版本和 Swift 6。下载并解压仓库源码，在终端进入 `mirror-macos` 目录，执行 `./script/build_and_run.sh --verify`。
2. 用 USB 数据线连接手机，开启 USB 调试，核对后在手机上允许这台 Mac。也可在同一可信网络里通过「无线连接」配对，再用连接端口连接。
3. 左栏选中设备，点「打开镜像」。要检查操作结果，先「查看当前画面」并「标记这帧以便核对」，操作后点「与现在核对」。

Mac 工作台提供源码和构建脚本，尚无经 Apple 公证的安装包。想从手机审阅电脑上的文件改动，可以另行配对桌面桥接工具，再打开 `/review`。

### 选自己的模型，看懂每次消耗

日间和夜间界面都能使用同一工作区。搜索工具、置顶会话、按项目整理历史。内置 Codex CLI，支持查看规划分支、撤回未开始的请求、通过 `/skills` 和 `/plugins` 管理技能与扩展。部分插件需要独立账号、Git 或电脑环境。

对话里可以看**吞吐、缓存命中率、Token 用量和历史文本少发量**。传输中显示每秒收到的文字字节数，回执完整后才计算平均输出 Token/s。缓存复用与历史精简分开统计，缺失数据用破折号表示。[查看计算方法](docs/guides/meter-036.md) · [查看实测范围](docs/guides/v036-verification.md)

<details>
<summary>更多协作方式和常用指令</summary>

| 场景 | 从这里开始 |
| --- | --- |
| 接电话、翻译对话 | `/call`、`/speech`、`/travel`。先检查通话音轨，需要时下载语言包。 |
| 会议、录音与笔记 | `/meeting`、`/transcript`、`/notes`。本机转录需要离线识别包。 |
| 写作与阅读 | `/write`、`/browse`、`/read`、`/clipboard`、`/social`。发送或发布前先看草稿。 |
| 图片与声音 | `/photo`、`/creative`、`/wallpaper`、`/clean`。可试听处理后的音轨再保存。 |
| 地图与车机 | 查地点，浏览离线矢量地图，向兼容车机投送导航。 |
| 音乐与随身伙伴 | 本地无损播放、均衡器和 USB-C 解码器。也可以在屏幕上放一只 3D 星宠。 |
| 电脑和消息渠道 | 配对电脑传文件，或配置消息连接器接收指令和报告。 |

</details>

</details>

<a name="platforms"></a>
<a name="release"></a>

## 下载与更新

**只有 Android 10–17 支持后台虚拟屏任务。** iOS 和鸿蒙版本暂不支持虚拟屏任务。

| 设备 | 下载与安装 |
| --- | --- |
| Android ARM64 · Build 1124 | [高速下载](https://dl.solnext.app/fast/?lang=zh) · [直连 APK](https://dl.solnext.app/v0.3.9/Sol-Next-v0.3.9-build.1124-arm64.apk) · [GitHub APK](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.9-build.1124/Sol-Next-v0.3.9-build.1124-arm64.apk) |
| iPhone / iPad · iOS 17+ | [下载 IPA](https://dl.solnext.app/v0.3.8/CodexGo-v0.3.8-build.1085-iOS.ipa) · [签名安装与源码](ios/README.md) |
| 鸿蒙 2/3/4 | 安装上方 ARM64 APK |
| 鸿蒙 NEXT 5.0+ | [ArkTS 源码与安装指南](harmonyos/README.md) |
| 通用包 · 旧版 1059 | [手动下载](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk)，支持 ARM64 和基础 x86_64 |

- 【新增】填写服务地址和所需密钥后，可自动选择合适的模型，无需手动选择接口类型。
- 【优化】保留原有配置和模型选择，记住已验证可用的连接方式，让连续对话和工具调用更顺畅。
- 【修复】解决部分中转在主聊天中无法回复、个别工具未按指定方式调用的问题。

从正式版 ARM64 Build 1123 升级只需下载 38.1 MiB 补丁，比完整安装包节省 93.3% 流量。

[v0.3.9 · Build 1124](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1124) · [SHA-256](SHA256SUMS.txt) · [Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/chongyangzhang92-hub/codex-go) · [Obtainium JSON](https://solnext.app/obtainium/codex-go.json) · [更新日志](CHANGELOG.md)

<details>
<summary>怎样保留数据、使用增量更新</summary>

ARM64 高速下载支持多线程、断点续传和 SHA-256 校验，也可以从官网或 GitHub 直接下载。

**已有正式版？** 保留原应用，直接覆盖安装。ARM64 版从 1064 起支持应用内补丁更新。更早的 ARM64 正式版可以从[高速下载页](https://dl.solnext.app/fast/?lang=zh#updater)选择独立更新助手，复用手机上的安装包。若旧版已在下载，请先暂停，避免重复消耗流量。升级完成后可以卸载助手。

**后续更新**　ARM64 版优先下载补丁，改动较大时下载量可能接近完整包，必要时回退到完整包。手机仍需留出合成和安装的空间。自动下载默认支持 Wi-Fi 和移动数据，可能产生流量费。可在设置中关闭自动下载。Android 12 及以上可选择空闲时尝试安装，系统仍可能要求确认。Android 10 和 11 需手动确认。通用包仅支持手动更新。

Build 1124 标签收录了 Android 应用源码，以及原生 [iOS](ios/) 和 [鸿蒙](harmonyos/) 客户端源码。部分运行时资源单独分发。第三方组件许可见 [NOTICE](NOTICE)。

</details>

<details>
<summary>iOS 签名与鸿蒙安装步骤</summary>

### iOS
- **下载哪个**：直接下载官方预编译好的 ARM64 `.ipa` 安装包：**[官网直连 `CodexGo-v0.3.8-build.1085-iOS.ipa`](https://dl.solnext.app/v0.3.8/CodexGo-v0.3.8-build.1085-iOS.ipa)** 或 **[GitHub Release `.ipa`](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1109/CodexGo-v0.3.8-build.1085-iOS.ipa)**（`338,699` 字节，SHA-256 `15e8ee81ef056d008135285f2622a1f8742f277cb75866ab43d300c02f190d38`）。
- **怎么安装（二选一）**：
  1. **侧载直装（免 Mac，推荐）**：使用 **AltStore / SideStore / Sideloadly / 爱思助手**（支持永久签名的设备推荐 **TrollStore**）导入 `CodexGo-v0.3.8-build.1085-iOS.ipa` 签名安装；首次打开前前往手机「**设置 → 通用 → VPN 与设备管理**」信任证书（免费 Apple ID 证书 7 天续签，SideStore 支持手机本地自动续签；个人/企业开发者证书 1 年有效）。
  2. **Xcode 源码编译安装（开发者）**：克隆本仓库 → 用 **Xcode 16+** 打开 [`ios/`](ios/) 目录 → 在 Signing & Capabilities 中选择自己的 Apple ID Team → 连接 iPhone 点击 **Run** 即可。
- **内置安装包 / APK 局域网安装器**：iOS 版内置 `.apk`/`.hap`/`.ipa` 文件完整性校验与**免数据线局域网 Wi-Fi 一键安装器**（说明：Apple iOS 系统底层无法本地运行 Android `.apk`，iPhone 本机通过 `.ipa` 安装，同时可在 App 内选择 APK/HAP 生成局域网安装地址，给同一 Wi-Fi 下的安卓/鸿蒙手机一键推送安装）。
- **功能边界**：**`iOS 和鸿蒙版本暂不支持虚拟屏任务`**，完整说明见 [`ios/README.md`](ios/README.md)。

### HarmonyOS
- **情况 A：你的手机是 鸿蒙 2.x / 3.x / 4.x（HarmonyOS 2/3/4）**
  - **下载哪个**：直接下载 **`Sol-Next-v0.3.9-build.1124-arm64.apk`**（[高速下载](https://dl.solnext.app/fast/) · [官网直连](https://dl.solnext.app/v0.3.9/Sol-Next-v0.3.9-build.1124-arm64.apk) · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.9-build.1124/Sol-Next-v0.3.9-build.1124-arm64.apk)）。
  - **怎么安装**：下载完成后直接点击 APK 按系统提示安装；如提示纯净模式拦截，前往「**设置 → 系统和更新 → 纯净模式**」关闭增强防护或选择“继续安装”。
- **情况 B：你的手机是 纯血鸿蒙 / 鸿蒙 NEXT（HarmonyOS NEXT 5.0+）**
  - **方式 1（原生 `.hap` 源码一键编译安装，推荐开发者）**：下载本仓库 [`harmonyos/`](harmonyos/) 目录（纯原生 ArkTS Stage Model API 12+ 工程）→ 用华为官方 **DevEco Studio 5.0+** 打开 `harmonyos/` → 用数据线连接鸿蒙手机，点击顶部 **Automatic Signing（自动签名）** → 点击 **Run** 或 **Build → Build Hap(s)** 即可直接安装到真机（纯血鸿蒙要求华为开发者签名证书才能安装 `.hap`，仓库开放完整源码方便本地一键构建）。
  - **方式 2（普通用户免电脑安装）**：先在华为应用市场下载官方 **「卓易通」** → 下载 **`Sol-Next-v0.3.9-build.1124-arm64.apk`** → 在系统文件管理中选择用「卓易通」打开安装即可。原生鸿蒙版 App 内也内置了 APK/HAP 安装器，支持校验本地安装包并一键唤起系统安装器或「卓易通」。
- **功能边界**：**`iOS 和鸿蒙版本暂不支持虚拟屏任务`**，完整说明见 [`harmonyos/README.md`](harmonyos/README.md)。

</details>

## 账号与隐私

虚拟屏运行在你的手机上。选择在线模型时，相关任务文字和图片可能交给你配置的服务，具体计费由服务商决定。导入成果中心的文件副本可由同机其他 codex go 账号查看。开启通话、读屏、值守或 Mac 剪贴板同步前，请先核对权限和内容。[隐私说明](PRIVACY_POLICY.md)

2026 年 12 月 25–27 日，符合条件的登录账号可免费不限量使用内置托管模型。新账号登录后可获得体验额度。具体资格、额度与速率限制以登录后显示为准。

[模型费用计算器](https://solnext.app/model-pricing.html?lang=zh) · [其他客户端共用额度](docs/API.md#在其他工具中使用) · [自备 API Key](docs/guides/BYOK_SETUP.md)

<details>
<summary>模型用途、计费和社区账号</summary>

### 一个模型，六项用途

打开模型配置中的“按用途”。只配置一个有效模型时，对话、智能体、视觉、语音、生图和视频会自动共用它。可以单独指定任意用途。添加第二个模型后，未手动指定的专项保持空白，删回一个时恢复自动共用。模型和服务商决定实际可用能力。语音对话仍可沿用当前文字模型。

### 全球社区与手机网关

[浏览仓库](https://dl.solnext.app/community/?lang=zh) · [进入全球聊天室](https://dl.solnext.app/community/?lang=zh#chat)

可以直接查看文件和 README。使用独立社区账号登录后，可以上传目录、标星、Fork、开议题、审阅差异和合并新版本。仓库按发布版本保存快照。聊天室新消息提醒默认关闭，可在聊天室单独开启。提醒需要浏览器授权并保持社区页面运行。

可使用账号服务或通过 CC Switch 配置自己的模型。额度和速率限制以服务商及账号为准。手机网关会限制同时处理的请求数，为交互保留资源。 工作区支持分块传输，单批最多 20 个文件、合计 2 GiB。[历史测速截图](docs/media/v038/codex-go-latency-tps-benchmark.jpg)记录了特定网络和模型下的结果。

国内人民币充值每 ¥1 兑换 US$0.14 站内额度，人工核账后到账，不自动续费。

</details>

<a name="grants"></a>

### 公益算力资助，给最需要的人

**专属算力资助，只面向全球处境困难的未满 16 岁儿童、教师和学生。** 用你习惯的语言写信给 codex go，说说你想学什么、想教什么：[chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com)。

## 开发者入口

[项目架构](ARCHITECTURE.md) · [插件 SDK](plugins/sdk/README.zh-CN.md) · [Android 控制技能](skills/sol-next-android-agent/) · [Agensi.io](https://www.agensi.io/skills/sol-next-background-android-agent) · [Mac 镜像](#mac-mirror)

<details>
<summary>克隆源码和查看 Build 1124 的改动</summary>

```bash
git clone https://github.com/chongyangzhang92-hub/codex-go.git
cd codex-go
```

原生 ARM64 Codex CLI `v0.181.0-alpha.15`，支持 16 家服务商模板、67 种语言与地区，以及折叠屏双形态布局。

- 在普通对话中，点输入框旁的「Codex 实时语音」即可开口说话。首次使用时，按安卓系统提示允许使用麦克风即可继续。再点一次即可结束语音对话。需要共享屏幕时，点「Skydive 实时看屏」。
- 「系统工具」升级为真机实操级「Root 助手」：支持硬件/Bootloader/GKI KMI 探测、应用内直装 Magisk/KernelSU/APatch、免电脑解析 `payload.bin`/Pixel/三星 `.tar.md5` (`.lz4`) 提取启动镜像、USB-OTG 手机直刷 Fastboot、导出含校验的电脑一键刷机与救砖脚本及 Root 授权验证。
- 「命令面板」升级为内置 Codex CLI 终端命令行：打开即进入交互式终端，支持直接多轮对话、`!命令` 以及 `/sh` 完整 Bash PTY。
- 从侧栏切换到**桌面布局**，浏览文件树、打开终端、运行 Git 命令和审查改动。[查看 Android 功能与限制](docs/guides/desktop-on-android.zh-CN.md)。
- **扩展工具包**取消人工入口，登录进入应用后自动在后台按校验值静默下载与增量更新，支持断点续传。
- [全球社区](https://dl.solnext.app/community/?lang=zh)支持浏览项目、Star、Fork、议题、合并请求和聊天室。使用独立社区账号发布。聊天室新消息提醒默认关闭，可在聊天室内开启。接收提醒时请保持社区页面打开。
- 手机工作区支持分块传输，每批最多 20 个文件，合计不超过 2 GiB。模型输入和社区附件有各自的大小限制。

</details>

<a name="x-user-group"></a>
<a name="qq-group"></a>

## 交流与贡献

[官方 X 用户群](https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l) · [小红书用户群](https://api.solnext.app/go/community) · [QQ 群 1121142613](docs/media/codex-go-qq-1121142613.jpg?raw=true) · [讨论区](https://github.com/chongyangzhang92-hub/codex-go/discussions) · [反馈问题](https://github.com/chongyangzhang92-hub/codex-go/issues)

从[文档导航](docs/README.zh-CN.md)找到对应模块，或挑一个[适合新手的问题](https://github.com/chongyangzhang92-hub/codex-go/labels/good%20first%20issue)。欢迎分享实机结果、改进翻译或[提交代码](CONTRIBUTING.md)。

<a href="https://github.com/chongyangzhang92-hub/codex-go/graphs/contributors"><img src="https://contrib.rocks/image?repo=chongyangzhang92-hub/codex-go&max=100&columns=12" alt="codex go 代码贡献者"></a>

感谢 [@chongyangzhang92-hub](https://github.com/chongyangzhang92-hub) 维护项目，[@Zockim](https://github.com/chongyangzhang92-hub/codex-go/issues/7) 反馈英文界面问题，[@tanbopp](https://github.com/chongyangzhang92-hub/codex-go/issues/11) 参与印尼语与从右到左的布局改进，也感谢在不同机型上测试《问道》的玩家。

[官网](https://solnext.app/?lang=zh) · [创作者](https://solnext.app/creator.html) · [@sqr5u4](https://x.com/sqr5u4) · [媒体资料](https://solnext.app/press.html) · [八语 PDF](https://solnext.app/media/codex-go-press.pdf)

<a name="star-history"></a>

## Star 趋势与排行榜

如果 codex go 帮你省了时间，可以在[仓库右上角点 Star](https://github.com/chongyangzhang92-hub/codex-go)，让更多人发现它。

<p align="center">
  <a href="https://star-history.com/#chongyangzhang92-hub/codex-go&Date">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=chongyangzhang92-hub/codex-go&type=Date&theme=dark">
      <img src="https://api.star-history.com/svg?repos=chongyangzhang92-hub/codex-go&type=Date" width="660" alt="codex go 在 GitHub 上的 Star 增长曲线">
    </picture>
  </a>
</p>

<p align="center">
  <a href="https://trendshift.io/repositories/384785"><img src="https://solnext.app/media/readme/star-days-zh.svg" width="570" alt="单日新增 Star 前三名 · 2026 年 11 月 27 日至 12 月 25 日 · 11 月 29 日 +20 / 11 月 30 日 +14 / 12 月 1 日 +11"></a>
</p>

[Trendshift 项目数据](https://trendshift.io/repositories/384785) · [GitHub Kotlin 日榜](https://github.com/trending/kotlin?since=daily) · [周榜](https://github.com/trending/kotlin?since=weekly) · [贡献者](https://github.com/chongyangzhang92-hub/codex-go/graphs/contributors)

## 许可与研究

© 2026 codex go。已公开的 codex go 源码采用 Apache License 2.0，可依据协议使用、修改、分发和商用。请保留适用的版权与 NOTICE 声明。第三方组件和配套论文适用各自许可。 [许可协议](LICENSE) · [版权声明](NOTICE)

技术原理与学术问题，请联系作者申请阅读 AES-256-GCM 加密论文。[加密阅读页](https://solnext.app/paper.html) · [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com)

codex go 独立开发，与 OpenAI 无隶属关系。
