# codex go

## Build 1086 Global Launch Demos · Codex CLI + On-Device Skydive Engine

> **EN:** Bring Codex to your phone — with a built-in, on-device Skydive-class virtual-screen engine (a drop-in phone alternative to Skydive, running locally on Android with zero PC and zero cloud VM).
>
> **ZH:** 把 Codex 搬进手机，更内置能平替 Skydive 的「手机里的 Skydive」——无需电脑、无需云手机，在安卓本机后台虚拟屏自主搜索、识别话术漏洞并实时砍价谈判。

<table align="center">
  <tr>
    <td align="center">
      <strong>Global Launch Reel (EN/ZH)</strong><br><sub>v0.3.8 · Build 1086 · ▶ 0:52</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4"><img src="media/v038/demo-v038-codex-skydive-global-reel-preview.gif" width="220" alt="codex go Global Launch Reel · Codex CLI + on-device Skydive engine · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4">▶ HD MP4</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4">Fast</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-codex-skydive-global-reel.mp4">GitHub</a>
    </td>
    <td align="center">
      <strong>Catches Pulled-Card Contradiction</strong><br><sub>Store #1 · Unedited · ▶ 0:20</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4"><img src="media/v038/demo-v038-taobao-5090-audit-bargain-preview.gif" width="220" alt="Store #1: Catches Brand-New vs pulled-card contradiction on Taobao · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4">▶ HD MP4</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4">Fast</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-audit-bargain.mp4">GitHub</a>
    </td>
    <td align="center">
      <strong>Hidden 9% Tax Counter-Offer</strong><br><sub>Store #2 · Unedited · ▶ 0:32</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4"><img src="media/v038/demo-v038-taobao-5090-bargain-preview.gif" width="220" alt="Store #2: Calculates hidden 9% tax on RTX 5090 and sends live counter-offer · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4">▶ HD MP4</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4">Fast</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-bargain.mp4">GitHub</a>
    </td>
  </tr>
</table>


### Dot — Full ChatGPT Dot / Muse Experience on a Cloud Computer (BYOK)

<table>
  <tr>
    <td width="220" align="center">
      <a href="media/v038/codex-go-dot-muse-handheld.jpg"><img src="media/v038/codex-go-dot-muse-handheld.jpg" width="210" alt="Dot — ChatGPT Dot / Muse cloud-computer companion running live on Android in codex go"></a><br>
      <sub>Real Android phone · Dot on DeepSeek Flash (BYOK)</sub>
    </td>
    <td>
      <strong>Dot (same proactive companion model as ChatGPT Dot / Muse)</strong> ships built right into <code>codex go</code> — zero waitlist, zero vendor lock-in:<br><br>
      • <strong>Complete Dot / Muse companion workflow</strong>: start from anything you want followed up, organize daily todos, break down goals, prep meetings, and receive scheduled proactive check-ins &amp; alerts.<br>
      • <strong>Runs on a real cloud computer</strong>: delegate asynchronous tasks to execute remotely on a cloud computer while your phone stays locked in your pocket.<br>
      • <strong>Bring Your Own Model (BYOK)</strong>: shown running on <code>deepseek-flash</code>, or switch in one tap to OpenAI, Claude, Gemini, OpenRouter, or custom endpoints via CC Switch.<br>
      • <strong>Cloud + On-Device Dual Engine</strong>: cloud computer for persistent remote jobs, paired with native on-device Codex CLI + Skydive-class background Android virtual screens for local phone apps.<br><br>
      <sub>Independently built open-source project by Chongyang; unaffiliated with OpenAI.</sub>
    </td>
  </tr>
</table>

### Self-Compiling Source Built Right Into the APK (`codex-go-source`)

<table>
  <tr>
    <td width="220" align="center">
      <a href="media/v038/codex-go-self-compile-120hz.jpg"><img src="media/v038/codex-go-self-compile-120hz.jpg" width="210" alt="codex go diagnosing its own UI jank, patching Kotlin source, recompiling a preview APK on-device, and benchmarking locked 120Hz scrolling (0 Missed Vsync, p50 8ms / p99 12ms)"></a><br>
      <sub>Real Android phone · Self-patched, self-compiled &amp; 120Hz-verified on-device</sub>
    </td>
    <td>
      <strong>An AI coding agent that ships its own full compilable source code inside the APK</strong> — so <code>codex go</code> can inspect, patch, optimize, test, and recompile itself right on your phone:<br><br>
      • <strong>Full <code>codex-go-source</code> bundle inside every APK</strong>: automatically synced to your local workspace and mirrored to <code>/sdcard/CodexGo/</code> on install or upgrade.<br>
      • <strong>Bundled on-device self-build script (<code>scripts/self-build-on-device.sh</code>)</strong>: supports <code>--status</code>, <code>--test-web</code>, <code>--rehydrate-assets</code>, <code>--bootstrap-sdk</code>, and <code>--build-apk</code> to rebuild an installable preview APK directly on Android.<br>
      • <strong>Proven live on a real phone (screenshot left)</strong>: the agent diagnosed its own 60Hz/120Hz touch stutter, patched Kotlin source &amp; window attributes, compiled and installed a preview APK on-device, and verified <strong>578 scroll frames · 0 Missed Vsync · p50 8ms / p99 12ms · locked 120Hz</strong>.<br><br>
      <sub>Self-evolution loop: ask your phone agent to optimize itself — it edits its own code, compiles a new build, and benchmarks the result on the exact same device.</sub>
    </td>
  </tr>
</table>




<a name="live-demos"></a>

**Earlier Sol Next demos · Sol Next 早期演示**

Tap the first six previews to watch the phone recordings. The last two open as full-size GIFs. Each preview shows the version used.

前六张动图可点开看手机录屏，最后两张可放大查看。每张图都标有演示时的版本。

<table align="center">
  <tr>
    <td align="center">
      <strong>Compare GPUs on Taobao<br>淘宝显卡比价</strong><br><sub>v0.3.0</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-taobao.mp4"><img src="media/v030/demo-v030-taobao-preview.gif" width="204" alt="Compare GPUs on Taobao · 淘宝显卡比价 · v0.3.0"></a>
    </td>
    <td align="center">
      <strong>Run two virtual screens<br>双虚拟屏并行操作</strong><br><sub>v0.3.0</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-multiscreen.mp4"><img src="media/v030/demo-v030-multiscreen-preview.gif" width="204" alt="Run two virtual screens · 双虚拟屏并行操作 · v0.3.0"></a>
    </td>
    <td align="center">
      <strong>Search and play on Douyin<br>抖音搜索并播放</strong><br><sub>v0.3.0</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-douyin.mp4"><img src="media/v030/demo-v030-douyin-preview.gif" width="204" alt="Search and play on Douyin · 抖音搜索并播放 · v0.3.0"></a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <strong>AskTao by voice<br>语音指挥《问道》做任务</strong><br><sub>v0.3.1</sub><br>
      <a href="https://solnext.app/media/v031/demo-v031-asktao-quests.mp4"><img src="media/v031/demo-v031-asktao-quests-preview.gif" width="204" alt="AskTao by voice · 语音指挥《问道》做任务 · v0.3.1"></a>
    </td>
    <td align="center">
      <strong>AskTao in picture-in-picture<br>《问道》画中画跑任务</strong><br><sub>v0.3.0</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-asktao.mp4"><img src="media/v030/demo-v030-asktao-preview.gif" width="204" alt="AskTao in picture-in-picture · 《问道》画中画跑任务 · v0.3.0"></a>
    </td>
    <td align="center">
      <strong>Draft a Taobao offer<br>淘宝议价消息草稿</strong><br><sub>v0.1.0-beta</sub><br>
      <a href="https://solnext.app/media/demo/sol-next-demo.mp4"><img src="media/demo/sol-next-demo-preview.gif" width="204" alt="Draft a Taobao offer · 淘宝议价消息草稿 · v0.1.0-beta"></a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <strong>Android 17 screenshots<br>Android 17 界面轮播</strong><br><sub>v0.3.0</sub><br>
      <a href="media/v030/demo-v030-walkthrough.gif"><img src="media/v030/demo-v030-walkthrough.gif" width="204" alt="Android 17 screenshots · Android 17 界面轮播 · v0.3.0"></a>
    </td>
    <td align="center" colspan="2">
      <strong>Early product overview<br>早期产品演示</strong><br><sub>Sol Next 8.0.1 · Build 801</sub><br>
      <a href="media/sol-next-hero-demo.gif"><img src="media/sol-next-hero-demo.gif" width="436" alt="Early product overview · 早期产品演示 · Sol Next 8.0.1 · Build 801"></a>
    </td>
  </tr>
</table>

[Watch all six recordings · 观看全部六段原片](https://solnext.app/demo.html) · [Download the AskTao voice demo · 下载《问道》语音任务原片（2:21）](https://dl.solnext.app/media/demo-v031-asktao-quests.mp4)

**Bring Codex to your phone. Run Codex CLI locally and watch it use Android apps on virtual screens.**

**把 Codex 搬进手机。codex go 在安卓手机本机运行 Codex CLI，用虚拟屏操作应用。**

Ask a question in your own words. When the answer depends on what is in an app, codex go can open it with your permission. On compatible phones, independent tasks can run in parallel on different virtual screens. Follow each one or take control of a screen to sign in.

直接说出需求，codex go 会判断何时使用命令行工具，何时需要打开手机应用。兼容设备可以在不同虚拟屏上并行执行独立任务。你能核对每一屏的进度，也可以单独接管某一屏。

**For existing users** — Install the update over your current version. Look for codex go and the Codex icon. The signing identity, package `ai.sol.next` and domain `solnext.app` stay the same. The CLI and virtual screens run on the phone without a computer. Your model may need an internet connection and API key. Chongyang (重阳) publishes codex go independently. The project is unaffiliated with OpenAI.

**已安装旧版的用户**　更新后请认准新名称 codex go 和 Codex 图标。签名、包名和官网域名不变，直接更新即可，无需卸载。CLI 和虚拟屏均在手机上运行，无需连接电脑。所选模型可能需要联网和 API 密钥。本项目由重阳（Chongyang）独立发行，与 OpenAI 无隶属关系。

## Try a task · 现在试试

[English](https://solnext.app/try.html?lang=en&src=press) · [简体中文](https://solnext.app/try.html?lang=zh&src=press) · [日本語](https://solnext.app/try.html?lang=ja&src=press) · [한국어](https://solnext.app/try.html?lang=ko&src=press) · [Español](https://solnext.app/try.html?lang=es&src=press) · [Português](https://solnext.app/try.html?lang=pt&src=press)

Choose two virtual screens, a shopping comparison, or an on-device calculation. Save a favorite on this device or send a friend a link to that exact task. [Connect a compatible desktop tool](API.md#english) after a verified top-up.

选择双屏协作、商品比价或本机计算，可在本机收藏和分享任务。[加入小红书用户群](https://api.solnext.app/go/community)交流用法。核账后支持[电脑客户端共用余额](API.md)。用着顺手的话，欢迎在 [GitHub 仓库](https://github.com/chongyangzhang92-hub/codex-go) 点亮 Star。

## DeepSeek V4.1 Flash · Token pricing · Token 单价

For 1 million uncached input tokens, 1 million cached input tokens and 100,000 output tokens, the estimated token cost on codex go is **¥1.065** at any hour. At [DeepSeek’s published CNY rates](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/) on 16 December 2026, the same usage costs **¥1.42 off-peak** or **¥2.84 at peak**. [Calculate your own example](https://solnext.app/model-pricing.html?lang=en).

假设有 100 万普通输入 Token、100 万缓存命中输入 Token 和 10 万输出 Token，codex go 全天预估 Token 费用均为 **¥1.065**。按 2026 年 12 月 16 日的 [DeepSeek 官方人民币价格](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)，相同用量在空闲时段为 **¥1.42**，高峰时段为 **¥2.84**。[按你的用量算一算](https://solnext.app/model-pricing.html?lang=zh)。

| CNY per million tokens · 每百万 Token 人民币价格 | codex go · 全天 | DeepSeek off-peak · 空闲 | DeepSeek peak · 高峰 |
| --- | ---: | ---: | ---: |
| Uncached input · 普通输入（缓存未命中） | ¥0.75 | ¥1 | ¥2 |
| Cached input · 缓存命中输入 | ¥0.015 | ¥0.02 | ¥0.04 |
| Output · 输出 | ¥3 | ¥4 | ¥8 |

For all three token types, codex go charges **0.75× the official off-peak rate (25% less)** or **0.375× the official peak rate (62.5% less)** for the same model. The comparison excludes separate tool fees. Actual bills depend on usage. Sign in to use the optional model service. For domestic CNY top-ups, each ¥1 adds US$0.14 in service credit after manual verification. There is no auto-renewal.

按同款模型的人民币价格比较，三项 Token 单价均为 **0.75× 官方空闲价（省 25%）** 或 **0.375× 官方高峰价（省 62.5%）**。对比不含单独计费的工具费用，实际账单取决于用量。登录应用后可按需使用模型服务。国内人民币充值每 ¥1 兑换 US$0.14 站内额度，人工核账后到账，自愿充值，不自动续费。

## Watch an earlier version · 旧版实录

[Watch the Taobao price comparison · 28 seconds](https://solnext.app/media/v030/demo-v030-taobao.mp4) · [All six recordings with English and Chinese notes](https://solnext.app/press.html#demos)

What does an RTX 5090 cost? In the first video, a single search turns up a complete PC, a graphics card and an external graphics dock. Follow the store in the lower right corner and check the three prices against the products they cover.

先看淘宝比价。按销量查看 5090 显卡相关商品时，前三个报价里既有整机也有单卡，还有外接显卡坞。留意右下角小窗，对照汇总结果，看看每个价格到底包含什么。

## Six phone recordings

| Video | Recorded version | Length | What to look for |
| --- | --- | --- | --- |
| [Taobao price comparison · 淘宝比价](https://solnext.app/media/v030/demo-v030-taobao.mp4) | 0.3.0 | 0:28 | codex go opens Taobao, sorts RTX 5090 listings by sales and reports three prices. The summary flags a complete PC, a standalone card and an external graphics dock. Those prices cover different products. codex go 打开淘宝，按销量查看 5090 显卡相关商品，列出三个价格，并提示整机、单卡和外接显卡坞的区别。比较前先看清每个价格包含什么。 |
| [Taobao negotiation · 淘宝议价](https://solnext.app/media/demo/sol-next-demo.mp4) | 0.1.0-beta | 0:27 | codex go finds a seller and attempts to send a message. Unable to verify delivery, it stops and asks the user to check the chat. The recording ends there. codex go 找到商家并尝试发送议价消息。未能核实消息是否发出时，它停下来请用户检查聊天界面。录像到此结束。 |
| [Taobao and JD side by side · 淘宝与京东双屏](https://solnext.app/media/v030/demo-v030-multiscreen.mp4) | 0.3.0 | 0:10 | After a battery and storage check, two shopping apps appear side by side. Both screens have their own controls. 查询电量和存储空间后，淘宝和京东并排显示，每块屏都有独立的操作入口。 |
| [Douyin video search · 抖音搜视频](https://solnext.app/media/v030/demo-v030-douyin.mp4) | 0.3.0 | 0:13 | A search for 5090 opens the first video. The picture-in-picture window stays visible beside codex go’s summary. 搜索 5090 并打开第一条视频。查看 codex go 的摘要时，画中画里仍然能看到视频。 |
| [AskTao quest recording · 《问道》任务实录](https://solnext.app/media/v031/demo-v031-asktao-quests.mp4) | 0.3.1 | 2:21 | A community recording follows a request to run available quests. The player can see the game in a floating window while codex go lists each step. 用户录制的《问道》任务过程。下达清任务的指令后，可一边看悬浮小窗中的游戏，一边核对操作记录。 |
| [AskTao in picture in picture · 《问道》画中画](https://solnext.app/media/v030/demo-v030-asktao.mp4) | 0.3.0 | 0:54 | An earlier session shows the landscape game inside a portrait conversation. Watch the floating preview move between the top and bottom of the screen. 早期录像中，横屏游戏出现在竖屏对话里。可以看到悬浮预览从屏幕上方移到下方。 |

These are earlier Android recordings. Durations refer to video length. The shopping examples illustrate how to review a result. They give no current price or guarantee of a discount.

## Why use a phone agent?

### Check the source as you go · 对着原页面核对

A price list can hide what each seller includes. In the first clip, Taobao stays visible beside the task record. You can compare the summary with the listings before deciding what to do next.

光看报价容易忽略商家卖的具体配置。第一段录像里，淘宝页面一直在任务记录旁边，可以对照原页面和摘要，再决定下一步。

### Keep separate tasks in view · 分别看清任务进度

Moving between apps by hand makes it easy to lose your place. On supported devices, codex go can show up to four virtual screens. You can pause or take over one while independent work continues.

手动来回切应用，容易忘了刚才查到哪一步。兼容设备上可查看最多四块虚拟屏，暂停或接管其中一块时，其他独立任务可以继续。

### Choose how much to share · 自己决定分享多少

With /circle, check a selection and choose an offline lookup or an online search. Remote search can receive keywords and a vision model may receive the approved crop. Plain notes work without a model.

在 /circle 里核对选区后，可以选择离线查询或联网搜索。搜索服务可能收到关键词，视觉模型可能收到你确认的裁片。普通笔记无需模型。

## codex go 0.3.8 · Global press kit

[Eight-language media kit](https://solnext.app/media/codex-go-media.zip) · [Read the press brief](https://solnext.app/media/codex-go-press.pdf) · [Build 1066 on Android](https://solnext.app/media/codex-go-1066-en.png)

**Android 10+ · ARM64 Build 1086 · `ai.sol.next`**

The public repository includes the Android source through Build 1043 under Apache-2.0. The current APK includes separately licensed components. Its release tag does not contain all the source needed to reproduce that APK.

[Website](https://solnext.app/) · [Launch announcement](https://github.com/chongyangzhang92-hub/codex-go/discussions/19) · [Press room](https://solnext.app/press.html) · [Release · 0.3.8](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1086) · [Source](https://github.com/chongyangzhang92-hub/codex-go) · [English guide](guides/v037-en.md) · [中文指南](guides/v037.md)

For interviews and original assets, contact [Chongyang](mailto:chongyangzhang92@gmail.com) with your outlet, subject and deadline.

## Distribution · Android 0.3.8 (Build 1086)

[Fast ARM64 download](https://dl.solnext.app/fast/)

| APK | Bytes | SHA-256 |
| --- | ---: | --- |
| [ARM64 · 584.0 MiB](https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1086-arm64.apk) · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1086/Sol-Next-v0.3.8-build.1086-arm64.apk) | 612355234 | `dcc4efdf777103b2e90f9a1ab7c48890efbfd51687d4085b91e5bdd74ee5e3d0` |
| [Universal · Legacy Build 1059 · 779.7 MiB](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk) | 817590278 | `7509a4567662a25f058bf5f80a72295fbb98cb792aa29a550bf79e202ffbd773` |

Choose ARM64 for most recent Android phones. Universal includes ARM64 and x86_64 and requires manual updates. Verify the file against the [release checksums](../SHA256SUMS.txt). For an update, install over the existing public version.

ARM64 Build 1064 supports in-app patch updates. Earlier public ARM64 versions can use the [optional updater](https://dl.solnext.app/fast/?lang=en#updater) for a direct upgrade. Pause any current download first. Future in-app updates prefer patches. Large changes may require most or all of the APK. Leave space for reconstruction and installation.

ARM64 版 1064 已支持应用内补丁更新。更早的 ARM64 正式版可选择[更新助手](https://dl.solnext.app/fast/?lang=zh#updater)直升最新版。请先暂停已有下载，避免重复消耗流量。后续应用内更新优先下载补丁，大版本更新仍可能需要下载完整包。请预留合成和安装空间。

[Mac mirroring for codex go](../mirror-macos/) is an optional companion for Apple Silicon and macOS 14 or later. This release provides the source and [build script](../mirror-macos/script/build_and_run.sh) only. There is no Mac installer in this release.

## Launch posts in 12 languages

Choose a channel, disclose your connection to the project and label earlier recordings with the version shown. Pair the post with the [project site](https://solnext.app/) or the [Android download page](https://dl.solnext.app/fast/).

### English

[Watch an early demo of Sol Next comparing GPU prices on Taobao (v0.3.0).](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.en.md#live-demos)

“Check both stores. Which price is for the graphics card alone?” codex go runs Codex CLI on Android. On compatible phones you can watch both searches on separate virtual screens, add a condition or take over one to sign in. Look for the new Codex icon. Chongyang publishes the app independently of OpenAI. Model access may require internet and an API key.

### 简体中文

[看看早期版本（v0.3.0）如何在淘宝上比较显卡价格。](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.zh-CN.md#live-demos)

“帮我查两家店，分清单卡价和整机价。” codex go 在安卓手机本机运行 Codex CLI。兼容手机上可以在两块虚拟屏里同时查，随时补充条件或接手登录。更新后请认准 Codex 图标，原用户无需卸载。重阳独立发行，与 OpenAI 无隶属关系。模型可能需要联网和 API 密钥。

### 日本語

[初期版（v0.3.0）で淘宝のグラフィックボードの価格を比較するデモをご覧ください。](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.ja.md#live-demos)

**codex go** · Android スマートフォン本体で Codex CLI を実行

やりたいことを普段の言葉で伝えてください。対応機種では、複数の仮想画面で並行して進む作業を確認し、必要な画面だけ自分で操作できます。 重阳（Chongyang）が独自に配布しており、OpenAI との提携関係はありません。モデルによってはインターネット接続や API キーが必要です。 [↗ 日本語](i18n/README.ja.md)

### 한국어

[초기 버전(v0.3.0)에서 타오바오 그래픽카드 가격을 비교하는 영상을 확인해 보세요.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.ko.md#live-demos)

**codex go** · 안드로이드 휴대폰에서 직접 실행하는 Codex CLI

원하는 작업을 평소 쓰는 말로 알려 주세요. 지원 기기에서는 여러 가상 화면에서 동시에 진행되는 작업을 확인하고 원하는 화면만 직접 조작할 수 있습니다. Chongyang이 독립적으로 배포하며 OpenAI와 제휴 관계가 없습니다. 모델에 따라 인터넷 연결이나 API 키가 필요할 수 있습니다. [↗ 한국어](i18n/README.ko.md)

### Español

[Mira cómo una versión anterior (v0.3.0) compara precios de tarjetas gráficas en Taobao.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.es.md#live-demos)

**codex go** · Codex CLI se ejecuta directamente en tu teléfono Android

Describe la tarea con tus propias palabras. En teléfonos compatibles, puedes seguir varias tareas a la vez en pantallas virtuales separadas y tomar el control de cualquiera de ellas. Chongyang publica la aplicación de forma independiente, sin afiliación a OpenAI. El modelo puede requerir conexión a internet y una clave de API. [↗ Español](i18n/README.es.md)

### Deutsch

[Sieh dir an, wie eine frühe Version (v0.3.0) Grafikkartenpreise auf Taobao vergleicht.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.de.md#live-demos)

**codex go** · Codex CLI läuft direkt auf deinem Android-Smartphone

Beschreibe die Aufgabe in deinen eigenen Worten. Auf kompatiblen Geräten kannst du mehrere Aufgaben parallel auf virtuellen Bildschirmen verfolgen und jederzeit selbst eingreifen. Chongyang veröffentlicht die App unabhängig von OpenAI. Je nach Modell brauchst du Internetzugang und einen API-Schlüssel. [↗ Deutsch](i18n/README.de.md)

### Français

[Voyez comment une ancienne version (v0.3.0) compare les prix des cartes graphiques sur Taobao.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.fr.md#live-demos)

**codex go** · Codex CLI s’exécute directement sur votre téléphone Android

Décrivez votre demande avec vos propres mots. Sur les appareils compatibles, suivez plusieurs tâches en parallèle sur des écrans virtuels distincts et reprenez la main sur celui de votre choix. Chongyang publie l’application de façon indépendante, sans affiliation à OpenAI. Selon le modèle, une connexion Internet et une clé API peuvent être nécessaires. [↗ Français](i18n/README.fr.md)

### العربية

[شاهد كيف تقارن نسخة مبكرة (v0.3.0) أسعار بطاقات الرسوميات على تاوباو.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.ar.md#live-demos)

**codex go** · شغّل Codex CLI على هاتف أندرويد مباشرةً

صف ما تحتاج إليه بكلماتك. على الأجهزة المتوافقة يمكنك متابعة مهام متزامنة على شاشات افتراضية منفصلة وتولّي التحكم في أي منها. ينشره Chongyang بشكل مستقل عن OpenAI. قد يتطلب النموذج اتصالاً بالإنترنت ومفتاح API. [↗ العربية](i18n/README.ar.md)

### Русский

[Посмотрите, как ранняя версия (v0.3.0) сравнивает цены на видеокарты на Taobao.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.ru.md#live-demos)

**codex go** · Codex CLI работает прямо на вашем Android-смартфоне

Опишите задачу своими словами. На совместимых устройствах можно следить за несколькими задачами на отдельных виртуальных экранах одновременно и в любой момент взять управление нужным экраном на себя. Независимый издатель Chongyang не связан с OpenAI. Для работы модели могут понадобиться интернет и ключ API. [↗ Русский](i18n/README.ru.md)

### Português

[Veja como uma das primeiras versões (v0.3.0) compara preços de placas de vídeo no Taobao.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.pt.md#live-demos)

**codex go** · O Codex CLI roda diretamente no seu celular Android

Descreva a tarefa com suas palavras. Em aparelhos compatíveis, acompanhe várias tarefas ao mesmo tempo em telas virtuais separadas e assuma o controle de qualquer uma delas. Chongyang publica o aplicativo de forma independente, sem vínculo com a OpenAI. O modelo pode exigir acesso à internet e uma chave de API. [↗ Português](i18n/README.pt.md)

### Bahasa Indonesia

[Lihat cara versi awal (v0.3.0) membandingkan harga kartu grafis di Taobao.](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.id.md#live-demos)

**codex go** · Codex CLI berjalan langsung di ponsel Android Anda

Jelaskan tugas dengan kata-kata Anda sendiri. Di ponsel yang mendukung, pantau beberapa tugas sekaligus di layar virtual terpisah dan ambil alih layar mana pun saat dibutuhkan. Chongyang menerbitkannya secara independen tanpa afiliasi dengan OpenAI. Model mungkin memerlukan internet dan kunci API. [↗ Bahasa Indonesia](i18n/README.id.md)

### हिन्दी

[देखिए, शुरुआती संस्करण (v0.3.0) में Taobao पर ग्राफ़िक्स कार्ड की कीमतों की तुलना कैसे होती है।](https://github.com/chongyangzhang92-hub/codex-go/blob/main/docs/i18n/README.hi.md#live-demos)

**codex go** · Codex CLI सीधे आपके Android फ़ोन पर चलता है

अपने शब्दों में बताइए कि आप क्या करना चाहते हैं। संगत फ़ोन पर अलग-अलग वर्चुअल स्क्रीन में कई काम एक साथ होते देखिए और ज़रूरत पड़ने पर किसी भी स्क्रीन का नियंत्रण अपने हाथ में लीजिए। Chongyang इसे OpenAI से स्वतंत्र रूप से प्रकाशित करते हैं। मॉडल के लिए इंटरनेट और API कुंजी की ज़रूरत पड़ सकती है। [↗ हिन्दी](i18n/README.hi.md)

## Historical materials

<details>
<summary>Android 0.3.7 · Build 1043 and earlier — archived captions, test figures and campaign drafts</summary>

Use the release and test scope shown here when citing historical results. These figures and launch drafts refer to previous versions. The public repository and the current Android APK have different source coverage.

### Earlier short descriptions

In the earlier Taobao demo, Sol Next compares three RTX 5090 listings. In Sol Next 0.3.7, use /recall to find a past comparison across chats, check when it ran and trace the prices back to their sources.

在早期淘宝录像里，Sol Next 对比了三件 5090 相关商品。用 0.3.7 版时，输入 /recall 就能跨会话找回过去的比价报告，核对当时的价格、时间和来源。

Sol Next 0.3.7 for Android (Build 1043) is an open-source mobile productivity agent with Set-of-Mark inner-corner touch grounding, fast <=720p hybrid-app OCR (0ms on clean native views), 1-tap Chat | Task switching, single-screen default execution with up to four optional virtual screens, and guaranteed task report synthesis archived in /recall. Build 1043 cuts input tokens by roughly 55% via epoch-safe history folding, eliminates false occlusion and stale-handle blocks, and passes 1,307 Kotlin and 9 Rust 2024 unit tests. Use /assist for 17 personal tools, /hub to preview plugins and /handoff to share approved text. Sol Next Mirror for Mac remains available as source code with a build script.

Sol Next 安卓版 0.3.7（构建号 1043）是开源口袋生产力手机智能体。本次升级全面精校 Set-of-Mark 框内四角定位与 0..999 外框刻度尺，在原生无障碍清晰页保持 0ms OCR、在超级 App 混合页提供 <=720p 快速锁点；根除遮挡、句柄失效与回车提交误拦；恢复「对话 | 任务」一键切换与单屏默认执行（兼容设备按需开启最多四块虚拟屏），历史旧屏表自动折叠省约 55% 输入 Token，并确保任务报告必出且归档至 /recall。通过 1,307 项 Kotlin 与 9 项 Rust 单元测试，保留 17 项个人助手工具（/assist）、/hub 插件预览与 /handoff 跨应用交接，Mac 端继续提供 Sol Next Mirror 源码与构建脚本。

## What reviewers can check

| Feature | Try this | Check before publishing |
| --- | --- | --- |
| Personal assistant | Open /assist or tap ＋, then Personal assistant. The 17 tools include notes, transcription, travel and photo editing. | Try /notes with a reminder to yourself. Save it, then look for it in My notes. Saving a plain note needs no model. |
| Images | Attach 1–6 images in order. With /circle, check the proposed region or draw your own before searching. | A vision model can receive images. Text-only models use numbered text extracted locally. Search can send keywords, and a vision lookup may send the approved crop. |
| Audio | Import a recording with /meeting. The offline dictation pack is about 239 MB. Translation uses separate language packs. | Confirm names and dates before saving. Live calls require a compatible Android 12+ phone, permissions and an accessible call audio path. |
| Virtual screens | On compatible devices, open /screens to follow up to four virtual screens. Pause one task or take control. | Available screens depend on permissions, device resources and app restrictions. An unfinished step stays visible for follow-up. |
| Usage | The task meter shows streaming bytes per second. It can also show input, output and cache reads reported by the provider. | A dash indicates missing data. Text removed from previous messages is recorded separately. Check provider invoices for actual charges. |
| Test scope | Build 1043 passed 1,307 Kotlin unit tests (680 `sol-core` + 627 `app`) and 9 Rust 2024 tests, alongside Android 13 and 16 ARM64 emulator workflow checks. | Installs directly over prior official builds via OTA with an automatic post-upgrade permission check. Repeat checks on your own phone for call audio, third-party sign-in and display support. |

The emulator results are project tests. The 1,031 total counts each unit test once across build variants. In one controlled Android 16 emulator test, a button took about 700 ms to change the screen. Across 20 trials Build 1035 produced one activation per trial. A different app can acknowledge a tap on a different schedule. [Test notes in Chinese](guides/v036-verification.md)

Some workflows require a model. Remote providers can receive relevant text and images and may charge for use. For a local demonstration, save a plain note and open it again. [Privacy policy](../PRIVACY_POLICY.md)

## Media with suggested captions

[![Build 1035 on an Android emulator](media/v036/overview.png)](https://solnext.app/media/v036/overview.png)

The five images show Build 1035 on an Android emulator. The circle example uses a synthetic picture. The fourth task in the four-screen demonstration was intentionally left incomplete. Credit the product as **Sol Next**. Keep the capture type and test context in captions.

| Asset | Caption |
| --- | --- |
| [Build 1035 at a glance](https://solnext.app/media/v036/overview.png) | Four emulator captures showing the conversation, tools, selected area and task wall. |
| [Starting a conversation](https://solnext.app/media/v036/home.png) | Android emulator capture of the home screen. |
| [Personal assistant](https://solnext.app/media/v036/assist.png) | The tool picker opened from the conversation. |
| [Checking a selection](https://solnext.app/media/v036/circle.png) | A synthetic example used to show how a search region is chosen. |
| [Four task results](https://solnext.app/media/v036/wall.png) | The fourth task was deliberately left unfinished to show partial completion. |
| [Original Sol Next icon](https://solnext.app/media/v030/sol-next-pink-logo-512.png) | Historical artwork for coverage of earlier builds. |

The archive contains earlier recordings. Use their original context if you include them in a retrospective. For current performance claims, record a fresh run and give the device, Android version, provider and task.

## Earlier Sol Next posts in 12 languages

The copy below is available in English, Simplified Chinese, Japanese, Korean, Spanish, German, French, Arabic, Russian, Brazilian Portuguese, Indonesian and Hindi. Choose a matching channel, identify any project affiliation and respect the community’s posting rules. The [interactive press page](https://solnext.app/press.html#copy) has a copy button for each block.

### X / Twitter

**Release post**

Sol Next 0.3.7 (Build 1043) for Android is live — an open-source mobile productivity agent right in your pocket.

• Inner-corner Set-of-Mark grounding + 0..999 vernier scale
• Fast <=720p hybrid-app OCR (0ms on clean native views)
• ~55% fewer input tokens + 1-tap Chat|Task switch + guaranteed task reports
• 1,307 Kotlin + 9 Rust tests · BYOK · Apache-2.0

Demos & APK: https://solnext.app/

**Screen tour**

Watch Taobao and JD side by side in the earlier Android demo. Sol Next 0.3.7 lets you follow up to four virtual screens on supported devices, then pause or take over one that needs help. https://solnext.app/

**Image selection**

The Taobao clip shows why details matter. In Sol Next 0.3.7, try /circle to mark the detail you want to look up. Review the crop first and choose an offline lookup or an online search. https://solnext.app/

### Hacker News

**Show HN title**

Show HN: Sol Next 0.3.7 – Open-source Android agent with virtual screens, SoM grounding & BYOK

**Project introduction**

Hi HN — I built Sol Next, an open-source (Apache-2.0, Kotlin + Rust 2024) Android productivity agent you can watch live in a floating window and take over at any step.

In Build 1043 (just released), we focused heavily on real-device execution reliability and latency:
- Set-of-Mark IDs anchored strictly inside element corners with outer 0..999 vernier ticks (eliminating off-by-one list misclicks) and removing OCR/parent pseudo-occlusion
- Permanently disabling slow HD OCR: 0ms OCR on clean native Accessibility screens, fast single-pass <=720p ML Kit OCR only on WebView/Flutter/super-app pages
- Epoch-safe stale screen table folding (~55% fewer input tokens and zero stale #id hallucinations)
- Restoring explicit 1-tap Chat | Task mode with single-screen default (up to 4 optional virtual displays on supported devices), plus guaranteed final report synthesis
- 1,307 Kotlin + 9 Rust unit tests passing; BYOK with any compatible model endpoint

Six earlier unedited phone recordings (including Taobao comparison and a paused negotiation where Sol refuses to double-send) plus source & SHA-256 APKs: https://solnext.app/
Discussion: https://github.com/chongyangzhang92-hub/codex-go/discussions/17

### Product Hunt

**Tagline**

A mobile productivity agent you can watch and take over

**Description**

Watch Sol Next open Taobao and compare three listings while the shop stays in view. On compatible Android devices, you can follow up to four virtual screens, pause a task and take over. The 17 personal tools remain available in /assist. https://solnext.app/

**A place to start**

Start with the Taobao video at https://solnext.app/. Watch what happens when a search for one graphics card turns up a whole computer. Being able to see the app as well as the answer makes it easier to spot a mismatch.

Then try your own example in Sol Next 0.3.7. Add two screenshots, check their order and ask a vision model which details differ. What would you want to verify before acting on the answer?

**Gallery captions**

1. Taobao price comparison in an earlier Android recording
2. A negotiation paused for a delivery check
3. Two shopping apps visible side by side
4. A selected area in a synthetic example on Build 1035
5. Four emulator screens with one task left unfinished

https://solnext.app/

### Reddit

**r/Android**

The first Sol Next video shows Taobao in a floating window beside a price comparison. Another shows Taobao and JD on separate virtual screens. Both are earlier Android recordings.

In 0.3.7 you can pause or take over a task on supported devices. If you try it, how did your phone handle rotation and switching between screens? Please include the Android version and phone model.

https://solnext.app/

**r/androidapps**

The Taobao demo is a good example of an Android agent doing something useful with a messy search. The top three prices include a PC, a separate card and a dock. Sol Next keeps the shopping app visible while you review the differences.

For a smaller first task in 0.3.7, use /assist to open Notes. You can save and reopen a note without setting up a model.

https://solnext.app/

**r/LocalLLaMA**

Built an open-source (Apache-2.0) Android GUI agent (Sol Next 0.3.7 Build 1043) that works with BYOK and local/custom OpenAI-compatible endpoints.

Two optimizations that helped most with smaller/local VLMs and text-only models:
1. Folding stale historical screen tables across epochs cut input tokens by ~55% and stopped models from clicking expired #ids.
2. Keeping 0ms OCR on clean native Accessibility screens while using fast single-pass <=720p OCR + inner-corner Set-of-Mark IDs on WebView/hybrid apps.

The live meter displays streaming bytes/sec separately from provider-reported tokens and cache reads. Curious which local endpoints you've found fastest for multi-step tool calling on mobile UIs?

Source, demos & APK: https://solnext.app/ · https://github.com/chongyangzhang92-hub/codex-go

### 小红书

**标题**

淘宝搜一张显卡，为什么三个价差这么多？

**正文**

想买一张显卡，在淘宝搜 5090，按销量看前三件。结果一个价格包含整台电脑，一个是单卡，还有一个是外接显卡坞。直接比数字，很容易看岔。

点开 Sol Next 的第一段录像，留意右下角的小窗。它一边在淘宝里查，你一边能看步骤，最后还可以对着商品页面核实差别。

这是 0.3.0 的录像。在 0.3.7 里，输入 /recall 就能跨会话找回已保存的比价报告，核对价格、时间和来源。

六段演示见 https://solnext.app/

**话题**

#淘宝比价 #安卓应用 #手机智能体 #SolNext

**配图顺序**

先放淘宝比价录像，接着放淘宝和京东双屏演示，再放 1035 版的个人助手、圈选和四屏任务截图。分别标注旧版录像、模拟器截图和合成示例图。素材见 https://solnext.app/

### B站 / 抖音

**口播稿**

全世界人民口袋里的生产力手机智能体，能帮你做什么？先看 Sol Next 这段淘宝比价。搜的是 5090 显卡，为什么前三个商品的价格差这么多？看右下角，淘宝就在小窗里。再看最后的汇总，有卖整机的，有卖单卡的，还有一款外接显卡坞。

另一段录像里，Sol 找到商家尝试议价。它没能确认消息有没有发出，就停下来让人核对。这种时候，自己看一眼比再发一次稳妥。

两段都是早期录像。0.3.7 保留了原有的 17 项个人助手工具，兼容设备上最多能查看四块虚拟屏。完整录像见 https://solnext.app/

**视频简介**

Sol Next｜搜一张显卡，为什么要先分清三种商品？
先看淘宝比价，再看议价时助手何时停下来。录像分别来自 0.3.0 和 0.1.0。新版为安卓版 0.3.7，构建号 1043。https://solnext.app/

### 知乎

**怎样判断手机助手有没有把任务做完？**

怎样判断手机智能体给的比价结果有没有用？先看它比较的是不是同一种商品。

Sol Next 的淘宝录像里，搜索 5090 显卡后，销量靠前的三项里有整机、单卡和外接显卡坞。把三个数字排个序，对只想买单卡的人帮助有限。保留淘宝的小窗和每一步的记录，你可以直接核对页面，判断哪些报价值得继续看。

另一段议价录像中，发送动作已经触发，界面却没有出现与之对应的新消息。Sol 停下来请用户核对。这个细节也值得看，因为重复操作可能把同一条消息发两遍。

以上是早期录像。新版 0.3.7 可以在兼容设备上查看最多四块虚拟屏，接管一块屏去核对，其他相互独立的任务可以继续。录像见 https://solnext.app/

### International editions

**日本語**

淘宝でグラフィックボードを探すと、PC本体の価格も混ざっていました。Sol Next の動画では、商品ページを小窓で見ながら、3件の違いを確認できます。Android 版 0.3.7 では作業の途中で自分に操作を切り替えることもできます。https://solnext.app/

**日本語 · Zenn / Qiita**

スマホのAIに価格を調べてもらったとき、元の画面をすぐ確認できると便利です。Sol Next の淘宝のデモでは、検索結果に含まれるPC本体と単体のグラフィックボードを見分ける様子が分かります。別の動画では、メッセージの送信を確認できず、処理を止めてユーザーに確認を求めます。https://solnext.app/

**한국어**

그래픽 카드를 검색했는데 완제품 PC 가격까지 섞여 있다면? Sol Next의 타오바오 시연 영상에서는 작은 창에 뜬 상품 목록과 세 가지 가격의 차이를 함께 확인할 수 있어요. 안드로이드에서는 필요할 때 직접 조작할 수도 있습니다. https://solnext.app/

**Español**

¿Ese precio es por la tarjeta gráfica o por el PC entero? En el vídeo de Taobao, Sol Next compara tres ofertas. Puedes ver la tienda en una ventana flotante y comprobar qué incluye cada precio. https://solnext.app/

**Deutsch**

Gilt der Preis für die Grafikkarte oder für den ganzen PC? Im Taobao-Video vergleicht Sol Next drei Angebote. Der Shop bleibt in einem kleinen Fenster sichtbar, sodass du die Angaben direkt prüfen kannst. https://solnext.app/

**Français**

Ce prix couvre la carte graphique ou le PC entier ? Dans la démo sur Taobao, Sol Next compare trois offres. La boutique reste visible dans une petite fenêtre pour vérifier ce que comprend chaque prix. https://solnext.app/

**العربية**

هل السعر لبطاقة الرسوميات وحدها أم للحاسوب بأكمله؟ في فيديو تاوباو، يقارن Sol Next بين ثلاثة عروض. يبقى المتجر ظاهرًا في نافذة صغيرة لتتمكن من مراجعة تفاصيل كل عرض بنفسك. https://solnext.app/

**Русский**

Это цена видеокарты или всего компьютера? В ролике с Taobao Sol Next сравнивает три предложения. Магазин остаётся на экране в небольшом окне, и можно сразу проверить, что входит в цену. https://solnext.app/

**Português**

O preço é da placa de vídeo ou do computador inteiro? No vídeo do Taobao, o Sol Next compara três ofertas. A loja continua visível em uma janela flutuante para você conferir o que cada preço inclui. https://solnext.app/

**Bahasa Indonesia**

Harga itu untuk kartu grafis saja atau satu PC lengkap? Dalam video Taobao, Sol Next membandingkan tiga penawaran. Tokonya tetap terlihat di jendela kecil agar Anda bisa langsung memeriksa isi tiap penawaran. https://solnext.app/

**हिन्दी**

यह कीमत सिर्फ़ ग्राफ़िक्स कार्ड की है या पूरे कंप्यूटर की? Taobao के वीडियो में Sol Next तीन ऑफ़र की तुलना करता है। दुकान एक छोटी विंडो में खुली रहती है, ताकि आप खुद देख सकें कि हर कीमत में क्या शामिल है। https://solnext.app/

### YouTube Shorts, TikTok and Reels

**Opening shot** · Use the Taobao comparison and label it as version 0.3.0.

> Three results for one graphics card. Is the first price for a card or a whole PC? Watch the store in the corner as Sol Next checks the listings. The summary explains what each price includes.

**Second shot** · Cut to the four-screen emulator example and label it on screen.

> Look at the fourth screen. We deliberately interrupted one task so you can see what still needs attention. On supported devices, you can pick a screen, take over and hand it back.

**Closing shot** · Show the assistant menu and the release link.

> If you want to start without a model, try /notes. Save a sentence and check it in My notes. Watch all six examples at https://solnext.app/.

### V2EX · 少数派 · 即刻 · 公众号

**手机助手做了一半，怎么接着做？**

先看 [Sol Next 的淘宝比价录像](https://solnext.app/)。整机、单卡和显卡坞出现在同一页，留着商品小窗，就能对照摘要看清差别。再让手机查两家店的同一款商品，列出价格、保修期和出处，在结算前停下。如果一家店进不去，先看另一家的结果能否保留，再判断还缺什么。Sol Next 0.3.6 的四屏示例特意保留了第四项未完成的状态。兼容设备上，可以打开 /screens 选中一块屏，暂停、接管，再交还。

想从更简单的操作开始，可以在输入框打 /assist，试试 17 项个人助手工具。普通笔记无需配置模型。录音转写要先下载离线听写包，在线搜索和远程模型会用到网络。

[安卓安装包与校验值](https://solnext.app/press.html?lang=zh#download) · [中文指南](guides/v037.md)

</details>

## Credits

codex go © 2026 重阳 (Chongyang). See the [Apache-2.0 license](../LICENSE) and [NOTICE](../NOTICE). Third-party components and the research manuscript retain their own terms.

- **Official X User Group (Global / 加入官方 X 用户交流群)**: https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l (Creator: https://x.com/sqr5u4)
