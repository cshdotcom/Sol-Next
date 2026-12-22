<h1 align="center">codex go</h1>
<p align="center"><sub>Android · ARM64 · 0.3.8 · Build 1086</sub></p>

<p align="center"><strong>Run Codex CLI directly on your Android phone</strong></p>


<p align="center">💬 <a href="https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l"><strong>Join Official X User Group · 加入官方 X 用户交流群</strong></a> · <a href="https://x.com/sqr5u4">@sqr5u4</a></p>

> **Multi-Platform & Built-In Free Trial Speed (Build 1086)**
> - **Built-in free trial credit**: ready out of the box — live optimized telemetry reaches **~709ms TTFT**, **up to 268.6 tok/s** streaming speed, and **no concurrency limits** ([live benchmark](../media/v038/codex-go-latency-tps-benchmark.jpg) · BYOK via CC Switch also supported).
> - **Platform Scope (Important)**: Full background virtual-screen automation is **Android 10–17 only**. Native **iOS (SwiftUI, iOS 17+)** and **HarmonyOS (2/3/4 & NEXT 5.0+)** editions are now available — **note: iOS and HarmonyOS versions do not support virtual-screen tasks yet (`iOS 和鸿蒙版本暂不支持虚拟屏任务`)**.
> - **Which File to Download & How to Install**:
>   - **Android 10–17 & HarmonyOS 2/3/4**: Download [`Sol-Next-v0.3.8-build.1086-arm64.apk`](https://dl.solnext.app/fast/) and tap to install directly.
>   - **iOS 17+**: Download prebuilt [`CodexGo-v0.3.8-build.1085-iOS.ipa`](https://dl.solnext.app/v0.3.8/CodexGo-v0.3.8-build.1085-iOS.ipa) and sideload via AltStore / SideStore / Sideloadly / TrollStore, or build [`ios/`](../../ios/README.md) in Xcode 16+.
>   - **HarmonyOS NEXT 5.0+**: Open [`harmonyos/`](../../harmonyos/README.md) in Huawei DevEco Studio 5.0+ with Automatic Signing to build/install `.hap`, or open the ARM64 `.apk` via Huawei EasyAbroad (卓易通).

### NEW in Build 1086: Full Mobile Skydive Experience — No ChatGPT Official Sign-In Required

> **Same real-time Skydive mobile control & live voice on ANY model** — built-in free trial credit, **DeepSeek, Claude, Gemini, Qwen, OpenAI API, or local models** (official ChatGPT sign-in is also natively supported):
> - **No Account Lock-In, True Real-Time Piloting**: Speak naturally, interrupt or redirect anytime, and run continuous multi-step cross-app tasks in an isolated background virtual screen with its own virtual phone home — while your main screen stays 100% free.
> - **Pinpoint Accuracy & Smart Safety**: Hits tiny controls accurately, scrolls smoothly without overshooting, automatically handles unexpected popups or ads, protects sensitive actions like payments and passwords, and stops instantaneously on demand.
> - **Major Speedup Across All Models & Silky Zero-Jank UI**: Dramatically faster response and streaming throughput across every model provider, buttery-smooth scrolling and typing even during active tasks, and lightweight live voice that never slows down your phone.

### Watch Live (5.7s Uncut Real Phone): Skydive-Grade Real-Time Voice & Virtual Screen — NO ChatGPT Login Needed (DeepSeek V4.1 Flash 1214)

<table>
  <tr>
    <td width="230" align="center">
      <a href="https://solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4"><img src="../media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash-preview.gif" width="215" alt="codex go Build 1086 uncut 5.7s real-phone demo: Skydive-grade real-time voice &amp; virtual-screen control without ChatGPT official sign-in, running on DeepSeek V4.1 Flash (1214)"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4"><strong>▶ Watch HD MP4 (0:06)</strong></a> · <a href="https://dl.solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4">Fast</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1086/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4">GitHub</a>
    </td>
    <td>
      <strong>Built for everyone — full Skydive-grade real-time voice &amp; virtual-screen control on Android WITHOUT requiring an official ChatGPT sign-in.</strong><br><br>
      • <strong>Model shown in this uncut clip</strong>: <strong>DeepSeek V4.1 Flash (1214)</strong> running live on a physical Android phone — no PC, no cloud phone, no root, no ChatGPT account required.<br>
      • <strong>What happens in 5.7 seconds</strong>: Live voice is listening on <code>deepseek-flash</code>; say <em>"Open Douyin"</em> and the isolated floating virtual screen instantly launches Douyin and starts playing while the keyboard and chat composer stay 100% undisturbed on the main screen.<br>
      • <strong>Works with ANY model</strong>: Start immediately with <strong>built-in free trial credit</strong> (no concurrency limits), or bring DeepSeek, Claude, Gemini, Qwen, OpenAI API, or local models — official ChatGPT login is also natively supported.<br><br>
      <a href="https://dl.solnext.app/fast/?lang=en"><strong>Download Build 1086 (Android ARM64)</strong></a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1086">Release Notes</a> · <a href="https://solnext.app/demo.html">All Real-Phone Demos</a>
    </td>
  </tr>
</table>

#### Why `codex go` Beats ChatGPT-Login-Only Mobile Skydive Wrappers

Many mobile projects claiming "strongest mobile Skydive" simply hook into **ChatGPT's official login and official realtime protocol** — anyone with an official ChatGPT login can wrap that, while locking out everyday users without a paid ChatGPT account. **To democratize this experience for everyone**, `codex go` removes the ChatGPT login barrier completely — even a lightweight, ultra-affordable model like **DeepSeek V4.1 Flash (1214)** achieves the exact same real-time Skydive voice & background virtual-screen experience on a real Android phone (as shown in the 5.7s uncut clip above):

| Capability | ChatGPT-Login-Only Wrappers | **codex go (Build 1086)** |
| --- | --- | --- |
| **ChatGPT Official Sign-In** | Required (wraps official login/protocol; locks out non-subscribers) | **Not required** — built for everyone, while also natively supporting official ChatGPT login |
| **Works on Lightweight / Any Model** | Locked to official ChatGPT models | **Even DeepSeek V4.1 Flash (1214) runs live real-time Skydive**, plus Claude, Gemini, Qwen, OpenAI API, local models & **built-in free trial credit** (no concurrency limits) |
| **Main Screen Freedom** | Often interrupts or shares main display | **1–4 isolated background virtual screens** with dedicated virtual phone home — keyboard & chat stay 100% undisturbed |
| **All-in-One Mobile Agent** | Single-purpose wrapper | Full **on-device Codex CLI**, **Dot cloud-computer companion**, **bundled self-compiling source**, payment/password guards & zero-jank UI |

<a name="live-demos"></a>

<table align="center">
  <tr>
    <td align="center">
      <strong>Global Launch Reel (EN/ZH)</strong><br><sub>v0.3.8 · Build 1086 · ▶ 0:52</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4"><img src="../media/v038/demo-v038-codex-skydive-global-reel-preview.gif" width="220" alt="codex go Global Launch Reel · Codex CLI + on-device Skydive engine · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4">▶ HD MP4</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4">Fast</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-codex-skydive-global-reel.mp4">GitHub</a>
    </td>
    <td align="center">
      <strong>Catches Pulled-Card Contradiction</strong><br><sub>Store #1 · Unedited · ▶ 0:20</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4"><img src="../media/v038/demo-v038-taobao-5090-audit-bargain-preview.gif" width="220" alt="Store #1: Catches Brand-New vs pulled-card contradiction on Taobao · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4">▶ HD MP4</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4">Fast</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-audit-bargain.mp4">GitHub</a>
    </td>
    <td align="center">
      <strong>Hidden 9% Tax Counter-Offer</strong><br><sub>Store #2 · Unedited · ▶ 0:32</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4"><img src="../media/v038/demo-v038-taobao-5090-bargain-preview.gif" width="220" alt="Store #2: Calculates hidden 9% tax on RTX 5090 and sends live counter-offer · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4">▶ HD MP4</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4">Fast</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-bargain.mp4">GitHub</a>
    </td>
  </tr>
</table>


### Dot — Full ChatGPT Dot / Muse Experience on a Cloud Computer (BYOK)

<table>
  <tr>
    <td width="220" align="center">
      <a href="../media/v038/codex-go-dot-muse-handheld.jpg"><img src="../media/v038/codex-go-dot-muse-handheld.jpg" width="210" alt="Dot — ChatGPT Dot / Muse cloud-computer companion running live on Android in codex go"></a><br>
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
      <a href="../media/v038/codex-go-self-compile-120hz.jpg"><img src="../media/v038/codex-go-self-compile-120hz.jpg" width="210" alt="codex go diagnosing its own UI jank, patching Kotlin source, recompiling a preview APK on-device, and benchmarking locked 120Hz scrolling (0 Missed Vsync, p50 8ms / p99 12ms)"></a><br>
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




<table align="center">
  <tr>
    <td align="center">
      <strong>Compare GPUs on Taobao</strong><br><sub>v0.3.0 · ▶ 0:28</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-taobao.mp4"><img src="../media/v030/demo-v030-taobao-preview.gif" width="204" alt="Compare GPUs on Taobao · v0.3.0 · ▶ 0:28"></a>
    </td>
    <td align="center">
      <strong>Run two virtual screens</strong><br><sub>v0.3.0 · ▶ 0:10</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-multiscreen.mp4"><img src="../media/v030/demo-v030-multiscreen-preview.gif" width="204" alt="Run two virtual screens · v0.3.0 · ▶ 0:10"></a>
    </td>
    <td align="center">
      <strong>Search and play on Douyin</strong><br><sub>v0.3.0 · ▶ 0:13</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-douyin.mp4"><img src="../media/v030/demo-v030-douyin-preview.gif" width="204" alt="Search and play on Douyin · v0.3.0 · ▶ 0:13"></a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <strong>AskTao by voice</strong><br><sub>v0.3.1 · ▶ 2:21</sub><br>
      <a href="https://solnext.app/media/v031/demo-v031-asktao-quests.mp4"><img src="../media/v031/demo-v031-asktao-quests-preview.gif" width="204" alt="AskTao by voice · v0.3.1 · ▶ 2:21"></a>
    </td>
    <td align="center">
      <strong>AskTao in picture-in-picture</strong><br><sub>v0.3.0 · ▶ 0:54</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-asktao.mp4"><img src="../media/v030/demo-v030-asktao-preview.gif" width="204" alt="AskTao in picture-in-picture · v0.3.0 · ▶ 0:54"></a>
    </td>
    <td align="center">
      <strong>Draft a Taobao offer</strong><br><sub>v0.1.0-beta · ▶ 0:27</sub><br>
      <a href="https://solnext.app/media/demo/sol-next-demo.mp4"><img src="../media/demo/sol-next-demo-preview.gif" width="204" alt="Draft a Taobao offer · v0.1.0-beta · ▶ 0:27"></a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <strong>Android 17 screenshots</strong><br><sub>v0.3.0 · GIF</sub><br>
      <a href="../media/v030/demo-v030-walkthrough.gif"><img src="../media/v030/demo-v030-walkthrough.gif" width="204" alt="Android 17 screenshots · v0.3.0 · GIF"></a>
    </td>
    <td align="center" colspan="2">
      <strong>Early product overview</strong><br><sub>Sol Next 8.0.1 · Build 801 · GIF</sub><br>
      <a href="../media/sol-next-hero-demo.gif"><img src="../media/sol-next-hero-demo.gif" width="436" alt="Early product overview · Sol Next 8.0.1 · Build 801 · GIF"></a>
    </td>
  </tr>
</table>

<p>Describe a task in your own words. On compatible phones, watch independent tasks run in parallel on separate virtual screens and take over any one of them.</p>

<p>New and existing accounts can opt into hosted models. Top-ups are verified manually, with no automatic renewal. You can also use your own models through CC Switch.</p>

<p><sub>The app is now called codex go and uses the Codex icon. Its package name and signing identity are unchanged. Chongyang publishes it independently of OpenAI. Your model may require internet access and an API key.</sub></p>

<p align="center"><a href="https://dl.solnext.app/fast/">Download · Android 0.3.8 · ARM64</a>　·　<a href="https://solnext.app/demo.html">Earlier demos</a></p>

<p align="center"><a href="https://solnext.app/try.html?src=repo&amp;lang=en">Copy a task and try it</a> · <a href="../media/codex-go-qq-1121142613.jpg?raw=true">QQ group 1121142613</a><br><a href="https://github.com/chongyangzhang92-hub/codex-go">If it helps, give the project a Star on GitHub.</a></p>

<p>Open /assist for 17 personal tools or /circle to select what to look up. Check usage while codex go works and decide whether to split independent tasks across up to four virtual displays on supported devices.</p>

## Download · v0.3.8 · ARM64 Build 1086

[ARM64 · 584.0 MiB](https://dl.solnext.app/fast/) · [GitHub · ARM64](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1086/Sol-Next-v0.3.8-build.1086-arm64.apk) · [Universal · ARM64 + x86_64 · Legacy 1059 · 779.7 MiB · manual updates only](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk) · [SHA-256](../../SHA256SUMS.txt)

<p>Install over your official version. Some tools require permissions, compatible hardware, language packs or a configured provider.</p>

Android 10+ · ARM64 APK 1082 · [Apache-2.0 · Build 1043](../../LICENSE) · [codex go](https://solnext.app/)

[Release notes](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1086) · [Tests and limitations](../guides/v036-verification.md) · [Community](https://github.com/chongyangzhang92-hub/codex-go/discussions/19) · [English](../../README.md) · [中文](../../README.zh-CN.md)

<details>
<summary>Earlier demos</summary>

[![codex go 0.3.6](../media/v036/overview.png)](../media/v036/overview.png)

[Earlier demos · 0.3.5](https://github.com/chongyangzhang92-hub/codex-go/blob/v0.3.5/docs/i18n/README.en.md)

</details>
