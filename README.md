**[English](README.md) · [简体中文](README.zh-CN.md)**

<details>
<summary>Read in 26 languages</summary>

<a href="docs/i18n/README.en.md">English</a> · <a href="docs/i18n/README.zh-CN.md">简体中文</a> · <a href="docs/i18n/README.zh-TW.md">繁體中文</a> · <a href="docs/i18n/README.ja.md">日本語</a> · <a href="docs/i18n/README.ko.md">한국어</a> · <a href="docs/i18n/README.es.md">Español</a> · <a href="docs/i18n/README.fr.md">Français</a> · <a href="docs/i18n/README.de.md">Deutsch</a> · <a href="docs/i18n/README.pt.md">Português</a> · <a href="docs/i18n/README.it.md">Italiano</a> · <a href="docs/i18n/README.ru.md">Русский</a> · <a href="docs/i18n/README.ar.md">العربية</a> · <a href="docs/i18n/README.hi.md">हिन्दी</a> · <a href="docs/i18n/README.id.md">Bahasa Indonesia</a> · <a href="docs/i18n/README.vi.md">Tiếng Việt</a> · <a href="docs/i18n/README.th.md">ไทย</a> · <a href="docs/i18n/README.tr.md">Türkçe</a> · <a href="docs/i18n/README.nl.md">Nederlands</a> · <a href="docs/i18n/README.pl.md">Polski</a> · <a href="docs/i18n/README.ms.md">Bahasa Melayu</a> · <a href="docs/i18n/README.uk.md">Українська</a> · <a href="docs/i18n/README.sv.md">Svenska</a> · <a href="docs/i18n/README.bn.md">বাংলা</a> · <a href="docs/i18n/README.ur.md">اردو</a> · <a href="docs/i18n/README.fa.md">فارسی</a> · <a href="docs/i18n/README.fil.md">Filipino</a>

</details>

<img align="right" src="docs/media/codex-go.png" width="68" height="68" alt="codex go">

# codex go

[Download for Android](https://dl.solnext.app/fast/?lang=en) · [Watch demos](https://solnext.app/demo.html) · [Press kit in 8 languages](https://solnext.app/media/codex-go-press.pdf) · [Launch announcement](https://github.com/chongyangzhang92-hub/codex-go/discussions/19)

**Bring Codex to your phone. Run tasks in Android apps on virtual screens.**

Codex CLI runs directly on your Android phone. Describe a task and codex go decides when to use the command line and when to open an app on a virtual screen. Try asking it to check what two stores actually include in the price.

> Compare new RTX 5090 cards on Taobao and JD. Put the final price, warranty and link in a table. List complete PCs and external GPU docks separately.

On a compatible phone, Taobao and JD can run side by side on separate virtual screens. Watch each search, add “Only include official stores,” or take over one screen to sign in while the other search continues.

**What runs on the phone?** The CLI and virtual screens run locally without a computer. You choose a model provider, which may require internet access and an API key and may receive relevant text or images. You decide which app permissions to grant.

[**Try a task on your phone**](https://solnext.app/try.html?src=repo) · [中文任务示例](https://solnext.app/try.html?lang=zh&src=repo) · [小红书用户群](https://api.solnext.app/go/community)

Copy a task, save it for next time, or share the exact example. If it helped, give **codex go** a **Star** at the top of this repository.

**Build 1067**  Sign in with a new or existing account to use codex go. Hosted models are optional. For mainland China top-ups, each ¥1 adds US$0.14 in service credit after manual verification. No automatic renewal. You can also use your own models through CC Switch. [Update in place](#release) to keep your data.

**DeepSeek V4.1 Flash** costs **¥0.75** per million uncached input tokens, **¥0.015** per million cached input tokens and **¥3** per million output tokens, all day. Each rate is **0.75× the official off-peak rate (25% less)** or **0.375× the official peak rate (62.5% less)** for this model, based on [DeepSeek’s CNY price list](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/) as of 16 December 2026. Separate tool fees are excluded. [Compare costs for your usage](https://solnext.app/model-pricing.html?lang=en).

After a verified top-up, use **Credit & offers → API access** to connect a compatible Chat Completions client to the same balance. [Set up a separate API key](docs/API.md#english) · [电脑和手机共用额度](docs/API.md).

Chongyang (重阳) publishes codex go independently. The project is unaffiliated with OpenAI.

**[Fast ARM64 download](https://dl.solnext.app/fast/)** · **[Direct ARM64](https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1067-arm64.apk)** · **[GitHub ARM64](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1067/Sol-Next-v0.3.8-build.1067-arm64.apk)** · **[Universal APK (legacy Build 1059, manual)](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk)** · **[v0.3.8 · Build 1067](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1067)** · **[Obtainium · ARM64](https://solnext.app/obtainium/codex-go.json)** · **[Interactive website](https://solnext.app/)** · **[Creator page](https://solnext.app/creator.html)** · **[Global press kit](https://solnext.app/press.html)**

<p align="center">
  <a href="docs/media/codex-go-1066-en.png"><img src="docs/media/codex-go-1066-en.png" width="28%" alt="Build 1066 · Sign in"></a>
  <a href="https://solnext.app/media/v030/demo-v030-taobao.mp4"><img src="docs/media/v030/demo-v030-taobao-preview.gif" width="25%" alt="Taobao prices · 0.3.0"></a>
  <a href="https://solnext.app/media/v030/demo-v030-multiscreen.mp4"><img src="docs/media/v030/demo-v030-multiscreen-preview.gif" width="25%" alt="Two virtual screens · 0.3.0"></a>
</p>
<p align="center"><sub>From left to right, Build 1066 sign-in, a Taobao comparison and two virtual screens. Both recordings are from 0.3.0. Select a preview to view the original.</sub></p>

<details>
<summary>Archived interface previews from 0.3.5 and 0.3.0</summary>

<p align="center"><img src="docs/media/v035/home.png" width="29%" alt="codex go · home"> <img src="docs/media/v035/night.png" width="29%" alt="codex go · night"> <img src="docs/media/v035/workspace.png" width="29%" alt="codex go · workspace"></p>

<p align="center"><sub>Earlier codex go 0.3.5 views on an Android emulator. Search tools, pin chats and group conversations by project.</sub></p>

<a href="https://solnext.app/">
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/media/v030/hero-v030-dark.png">
  <img src="docs/media/v030/hero-v030-light.png" width="100%" alt="codex go v0.3.0 — four private 1080p virtual phones running on Android 10–17">
</picture>
</a>

</details>

<sub>Android 10–17 · Official domain `solnext.app` · [Watch the demo](#live-demos) · [Compare workflows](#why-codex-go) · [Games and tasks](#capabilities) · [Screenshots](#screenshots) · [Compute grants](#grants) · [Checksums](SHA256SUMS.txt) · [Mac mirroring](#mac-mirror) · [User guide](docs/guides/v037-en.md)</sub>

---

<a name="why-sol-next"></a>
<a name="why-codex-go"></a>

## What makes codex go useful across apps?

| When you need to… | A common approach | With codex go |
| --- | --- | --- |
| Find an address in a chat and check the route | Ask a chatbot for directions and copy the address into Maps. | With permission, codex go can read the address, look it up and flag ambiguous matches. |
| Repeat a familiar workflow | Replay a sequence of taps with a macro. | codex go can check the page when a button moves or disappears and look for a receipt before repeating a tap. |
| Check several stores | Switch apps or rent a cloud phone. | Use up to four virtual displays on a compatible phone. You choose whether to work in sequence or in parallel. |
| Change model providers | Stick with the models built into one service. | Connect a compatible endpoint or your own server. Text models can use local visual clues, and you can inspect usage as the task runs. |

<details>
<summary>See the six-pillar advantage board</summary>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/media/v030/sol-next-v030-advantages-en-dark.png">
  <img src="docs/media/v030/sol-next-v030-advantages-en-light.png" width="100%" alt="Six core daily-driver advantages of codex go v0.3.0">
</picture>

</details>

<a name="live-demos"></a>

## Watch it happen on a real phone

Select a preview to watch the original phone recording. These videos show earlier builds. [Watch all six recordings](https://solnext.app/demo.html)

> ### Real User Gameplay Highlight: Autonomous **AskTao (`《问道》`)** Mobile MMORPG
>
> | Live Background MMORPG Questing & Combat (`AskTao / 《问道》`) | What You Are Seeing (Unaccelerated User Recording) |
> | :---: | :--- |
> | [<img src="docs/media/v031/demo-v031-asktao-quests-preview.gif" width="240" alt="New 2m21s real-phone uncut demo: voice command driving 32+ autonomous AskTao quests and ranked Arena battles in background PiP">](https://solnext.app/media/v031/demo-v031-asktao-quests.mp4) | **2m21s Uncut Voice Demo (`去把能做的任务都做了` / "Go do all available quests") → 32+ Autonomous Steps in `AskTao (《问道》)`.**<br><br>• Voice-commanded live on a real phone while `AskTao (《问道》)` stays open in the draggable bottom-right landscape PiP<br>• Runs 32+ consecutive steps autonomously: navigates activity hubs, clears NPC quests, enters the **Arena (`竞技场`)**, and challenges ranked opponents<br>• Main phone screen remains 100% free and responsive throughout the entire 2m21s run<br><br>**[▶ Watch Full 2m21s AskTao (`《问道》`) MP4 (6.2 MB)](https://solnext.app/media/v031/demo-v031-asktao-quests.mp4)** · **[China Fast Mirror](https://dl.solnext.app/media/demo-v031-asktao-quests.mp4)** |
> | [<img src="docs/media/v030/demo-v030-asktao-preview.gif" width="240" alt="Real user recording: codex go autonomously playing AskTao (《问道》) mobile MMORPG inside a draggable landscape PiP virtual screen">](https://solnext.app/media/v030/demo-v030-asktao.mp4) | **Type a short request (`去做任务` / "Go do quests") → codex go plays `AskTao (《问道》)` autonomously.**<br><br>• Opens the real **AskTao (`《问道》`)** mobile app inside an isolated background virtual screen (`独立虚拟屏 · 问道`)<br>• Automatically taps game UI coordinates, skips NPC dialogue, runs quests, and fights live turn-based MMORPG squad battles<br>• Draggable floating landscape **`● game` PiP** — play alongside codex go with both hands or let codex go grind while your main screen stays 100% free<br>• Built-in in-game recharge lock prevents any accidental top-up<br><br>**[▶ Watch full AskTao (`《问道》`) gameplay MP4 (849 KB)](https://solnext.app/media/v030/demo-v030-asktao.mp4)** |

| 5.9s · 120Hz Background Video PiP | 15 Steps · Live E-Commerce Price Compare | 0.1s Instant Stats + Dual Virtual Screens |
| --- | --- | --- |
| [<img src="docs/media/v030/demo-v030-douyin-preview.gif" width="240" alt="Real Android 16 capture: 5.9s Douyin search and live 120Hz picture-in-picture playback">](https://solnext.app/media/v030/demo-v030-douyin.mp4) | [<img src="docs/media/v030/demo-v030-taobao-preview.gif" width="240" alt="Real Android 16 capture: Taobao RTX 5090 search sorted by sales with top-3 price summary">](https://solnext.app/media/v030/demo-v030-taobao.mp4) | [<img src="docs/media/v030/demo-v030-multiscreen-preview.gif" width="240" alt="Real Android 16 capture: 0.1s local battery/storage readout and dual Taobao + JD virtual screens side by side">](https://solnext.app/media/v030/demo-v030-multiscreen.mp4) |
| **One sentence from Chat Mode → done in 5.9s.** codex go opens Douyin on a 120Hz zero-copy background virtual screen, searches `5090`, opens the top video live inside the floating PiP window, and summarizes key figures & subtitles automatically. **[Watch 60fps MP4](https://solnext.app/media/v030/demo-v030-douyin.mp4)** | **Cross-app shopping comparison in one take.** codex go opens Taobao in the background, searches `5090 GPU`, sorts by sales, extracts the exact top-3 prices (`¥31,999` / `¥37,488` / `¥19,399`), and flags full-PC bundles vs standalone cards vs eGPU docks. **[Watch 60fps MP4](https://solnext.app/media/v030/demo-v030-taobao.mp4)** | **0.1s zero-token device check + multi-screen wall.** Instant local battery & storage report in `0.1s`, then opens the Multi-Virtual-Screen Matrix running **Taobao + JD simultaneously** on two live independent Android screens. **[Watch 60fps MP4](https://solnext.app/media/v030/demo-v030-multiscreen.mp4)** |

<details>
<summary>More recordings: Android 17 full walkthrough & earlier v0.1.0 benchmark</summary>

| 20 steps in 26.2 seconds (v0.1.0 baseline) | v0.3.0 on Android 17 — the full walkthrough |
| --- | --- |
| [<img src="docs/media/demo/sol-next-demo-preview.gif" width="240" alt="Real-device recording: codex go searches Taobao and drafts a price negotiation">](https://solnext.app/media/demo/sol-next-demo.mp4) | [<img src="docs/media/v030/demo-v030-walkthrough.gif" width="240" alt="v0.3.0 Android 17 walkthrough: multi-screen wall, game picture-in-picture, mini-app studio">](docs/media/v030/demo-v030-walkthrough.gif) |
| Unaccelerated v0.1.0 footage: codex go opens Taobao, finds a 5090 seller and drafts a price negotiation — 26.2 seconds, including two human confirmations. **[Play original video](https://solnext.app/media/demo/sol-next-demo.mp4)** | One take on Android 17: four virtual screens standing by together, 60 FPS games in landscape and portrait picture-in-picture, live Settings control, mini-app studio, and 36 languages. **[Open walkthrough](docs/media/v030/demo-v030-walkthrough.gif)** |

</details>

<a name="capabilities"></a>

## From one request to a result you can check

The workflows and commands below document earlier codex go releases and the published source. Menus and available tools vary by build, permissions and device.

### Take over one screen while the others work

For the shopping request above, codex go shows which searches can run independently and proposes a job for each screen. Choose one screen, approve parallel work or cancel. If you leave the prompt unanswered for 30 seconds, codex go uses one screen. You can switch the remaining queue back to a single screen.

- Open `/screens` to enlarge a preview, reconnect it, pause one task or take control of a display.
- Check `/status` for verified results, unanswered questions and blocked steps. Keep successful work and retry eligible unfinished searches.
- Use the floating panel to answer a question for one screen. Double-tap the companion to speak, or drop text or a picture into a draft for review.

<!-- sol037-workflows -->
Use `/hub` to find work tools, `/handoff` to review task handoffs and `/recall` to inspect reusable memory and its sources. Touch checks cover taps, holds, changing drag direction and multiple pointers. Calibration is enabled only after independent samples and real replays improve the result. Requested hold and movement durations are preserved, and an unhelpful fit leaves the original coordinates in use.
<!-- /sol037-workflows -->

### Ask about the yellow tree on the right

Choose **圈搜** (Circle search) in a photo preview or hold **截屏** (Screenshot) on the floating panel. If two trees match, tap the one you mean. You can draw a circle or adjust a rectangle before searching.

With `/circle`, the phone extracts clues locally. Once you confirm the crop, codex go can search with text keywords, give a text-only model the extracted evidence or send the crop to a vision model. Ask for “local only” to keep the lookup on the phone. A colour match alone cannot establish a species.

<p align="center"><a href="docs/media/v036/circle.png"><img src="docs/media/v036/circle.png" width="29%" alt="Pick the tree on the right"></a> <a href="docs/media/v036/assist.png"><img src="docs/media/v036/assist.png" width="29%" alt="Personal assistant tools"></a> <a href="docs/media/v036/wall.png"><img src="docs/media/v036/wall.png" width="29%" alt="Individual results for four displays"></a></p>

<p align="center"><sub>Emulator views of a synthetic selection, the assistant and four tasks. The fourth task is marked unfinished.</sub></p>

Attach **one to six images** in a single message. Put order screenshots in sequence, crop them, cover personal details and draw arrows before asking codex go to compare model numbers, prices and dates.

### Change one trip leg, then reconcile the receipts

Adjust one stop in Task Center and keep earlier results that still apply. In the browser, extract page text and the first visible table. After confirming that the pages are public, compare up to six tabs together or collect up to twelve pages in sequence. Ask follow-up questions about numbered sources in `/ask`.

When expenses are due, open `/results`. Search subfolders in a directory you grant read access to and import only the files you choose. Extract receipt details from images and the first three pages of a PDF, review duplicates and compare dates with calendar entries. Export a CSV and a source report. You can also compare file snapshots and restore a copy.

### A personal assistant with 17 tools

Open **＋ → Personal assistant** or type `/assist` to choose a tool.

| When | What to try |
| --- | --- |
| Before heading out | Open `/brief` to review reminders, tasks and replies that need attention. Include today’s remaining calendar events and tomorrow’s plans with permission. |
| On the road | Translate a conversation or photograph a menu. On phones with a compatible call audio path, follow the other party’s transcript and translation. |
| After a meeting | Import the recording, correct names, extract the main points and send them to Notes. Translate a slide from a screenshot and draft a follow-up email. |
| Reading and replying | Listen to a web summary, read a selected passage aloud or ask codex go to check clipboard text. Write a social post or draft a review from your own experience. |
| Editing media | Move or erase a subject, apply a cartoon or oil-paint effect, turn a sketch into artwork, make a wallpaper or reduce background noise in a recording. |

[Explore the 17 tools and their requirements](docs/guides/assistant-036.md) · [Workspace guide](docs/guides/v037-en.md)

### Keep track of replies

Use `/memory` to set time limits on preferences and reminders. In `/followups`, record who owes you a reply, what you need and when it is due. Your brief flags overdue items and requests with no recorded reply for 48 hours. Review the candidate reply before closing the item.

In `/duty`, test two sets of inbox rules against up to 200 samples locally. Review changed drafts, conflicts and cases that need a person. The test sends nothing. Inbox duty starts off. Automatic templates require time-limited permission for the selected conversation. Model suggestions stay in drafts for review.

### Teach a workflow once, change the inputs next time

Start a weekly price report from one of [12 skill templates](https://solnext.app/recipes/) or teach codex go your own sequence. Use `/plan` to break down the goal, `/steps` to check dependencies and `/automate` to set a schedule or event trigger. Editing a future step preserves earlier verified results.

If you already picked an ordinary preference, codex go can reuse it when the same question and options recur in that task. Change your instructions and the old choice expires. Signing in, granting access, sending a message, deleting data or paying can still require you.

### Play in a floating window and take the controls

Enlarge a landscape game to take over the joystick or hand the controls back to codex go. Timed gestures support up to five fingers, dragging, long presses and rotation calibration. The pointer shows where codex go acted. Use the touch diagnostic to check placement. The AskTao videos show specific examples. Results vary by game, screen layout and device.

### A mini-app studio in your pocket

Describe a focus timer, an expense tracker or a flashcard deck. Try the mini-app on your phone, pin it to Home and keep the project so you can change it later. Tools that only use local data can run offline.

<a name="mac-mirror"></a>

### Use your Android phone from a Mac

**[Android screen mirroring](mirror-macos/README.en.md)** opens the authorized phone’s main screen in a window you can control with a keyboard and mouse. Connect several phones or watch and record individual virtual screens side by side. To take over a virtual screen, open **多屏工作台** on the mirrored main screen.

1. On an Apple silicon Mac with macOS 14 or later and Swift 6, download and extract the repository. In Terminal, enter `mirror-macos` and run `./script/build_and_run.sh --verify`.
2. Enable USB debugging on your Android phone, connect a data cable and authorize the Mac on the phone. For wireless debugging, pair on a trusted network, then connect using the port on the main wireless debugging screen.
3. Choose the device and click **打开镜像** (Open mirror). To check the outcome of an action, capture a preview, mark the frame and compare it with the current screen.

Mirror ships here as source and a local build script. There is no notarized Mac installer. For the opposite direction, pair the separate desktop bridge to review computer file changes from your phone with `/review`.

### Choose your model and see what each task uses

Search tools, pin chats and organize conversations by project in the light or dark workspace. The integrated Codex CLI supports planning and conversation history. Review branches and withdraw queued requests. Use `/skills` and `/plugins` to check dependencies. Some tools require their own account, Git or a computer.

The conversation shows **throughput, cache reuse, tokens used and measured reductions in history text**. During streaming, codex go counts incoming text bytes per second. Complete usage receipts enable average output tokens per second. Cache hits and text reductions count separately. A dash means the figure is unavailable. [How to read the counters](docs/guides/meter-036.md) · [Test scope](docs/guides/v036-verification.md)

<details>
<summary>More ways to work and useful shortcuts</summary>

| Use it for | Start here |
| --- | --- |
| Calls and interpretation | `/call`, `/speech`, `/travel`. Check call audio support and download language packs if needed. |
| Meetings, recordings and notes | `/meeting`, `/transcript`, `/notes`. Local transcription requires an offline speech pack. |
| Writing and reading | `/write`, `/browse`, `/read`, `/clipboard`, `/social`. Review drafts before sharing them. |
| Photos and sound | `/photo`, `/creative`, `/wallpaper`, `/clean`. Preview a processed audio track before saving it. |
| Maps and car projection | Look up a place, browse offline vector maps or project directions onto a compatible dashboard. |
| Music and a companion | Play local lossless audio with an equalizer and a compatible USB-C DAC. Put a 3D Star Pet on screen if you like. |
| Desktop and messaging | Pair a computer for file transfers or set up a connector to exchange instructions and reports. |

</details>

<a name="screenshots"></a>

## Interface walkthrough recorded on v0.3.0

Real Android 17 captures, exactly as they appear on the device.

[![Android 17: 60 FPS landscape game in picture-in-picture, portrait game with virtual joystick, and automatic detection of an uncatalogued game.](docs/media/v030/showcase-game-multiscreen.png)](docs/media/v030/showcase-game-multiscreen.png)

**Playing, three ways.** A 60 FPS landscape game enlarged in picture-in-picture with a 5.6-second, four-step replay above it; a portrait game with joystick and skills under your thumbs; and a game the system had never seen before, recognised from its canvas alone and rotated to fit.

[![Android 17: the wall of four virtual screens, live Settings control inside one screen, and the v0.3.0 navigation drawer.](docs/media/v030/showcase-vscreen-connectors.png)](docs/media/v030/showcase-vscreen-connectors.png)

**Four phones, one pocket.** The multi-screen wall with four isolated displays working at once; a virtual-screen Settings panel opened in picture-in-picture without stealing focus from your own screen; and the v0.3.0 navigation drawer.

[![Flash Mini-App Studio, a generated mini-app running offline, and the searchable 36-language picker.](docs/media/v030/showcase-workbench-miniapps.png)](docs/media/v030/showcase-workbench-miniapps.png)

**Made in a sentence.** The Flash Mini-App Studio; a generated app running offline with no network at all; and the searchable 36-language picker with full right-to-left support.

## Payments, privacy and account access

Virtual screens run on your phone. If you connect a remote model, the provider may receive relevant text and images and charge for requests. Copies imported into Results can be visible to other codex go accounts on the device. Check what you share before enabling screen access, call tools, inbox duty or clipboard sync. [Privacy policy](PRIVACY_POLICY.md)

<a name="grants"></a>

## Compute grants, for the people who need them most

**Dedicated compute grants are reserved for underprivileged children under 16, teachers, and students anywhere in the world.** Write in any language and tell Chongyang what you want to learn or teach: [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com).

<a name="release"></a>

## Get codex go for Android

| Build | Size | Device | Download |
| --- | --- | --- | --- |
| **ARM64 · 1067** | 555.3 MiB | Most Android phones | [Fast download](https://dl.solnext.app/fast/) · [Direct](https://dl.solnext.app/v0.3.8/Sol-Next-v0.3.8-build.1067-arm64.apk) · [GitHub](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1067/Sol-Next-v0.3.8-build.1067-arm64.apk) |
| **Universal · legacy Build 1059** | 779.7 MiB | ARM64 and basic x86_64 support | [Manual download](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk) |

**v0.3.8 · ARM64 Build 1067** Use everyday language to direct tasks across screens, ask questions from a floating window while sharing your screen, or use AI to make and answer calls.

Fast ARM64 downloads use parallel connections, resume after interruptions and verify the SHA-256 checksum. You can also download the APK directly from the website or GitHub.

**Already using a public build?** Install over it to keep your data. ARM64 Build 1064 and later support in-app patch updates. For earlier public builds, you can use the optional [patch updater](https://dl.solnext.app/fast/?lang=en#updater). Pause any existing download first. The updater reuses your installed APK and can be removed after the upgrade.

**Future updates.** ARM64 builds prefer patches. Large changes can still require most of the APK, and a full download is available if needed. Leave room to rebuild and install the APK. Automatic downloads use Wi-Fi or mobile data by default. Data charges may apply. You can turn off auto-download in Settings. Android 12 and later can try to install when idle, though the system may still ask for confirmation. Android 10 and 11 require confirmation. Universal builds use manual updates.

GitHub hosts the published Android source through Build 1043. The v0.3.8-build.1067 tag does not include all source code for Build 1067. The new interface and components have their own licenses.

**Android 10–17 only.** HarmonyOS and iOS are not supported. Verify your download against [SHA256SUMS.txt](SHA256SUMS.txt), read the [changelog](CHANGELOG.md), or visit the [release page](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1067).

---

## Use codex go as an AI Agent Skill (Open `SKILL.md` & Agensi.io)

Connect a compatible Android phone to Claude Code, Cursor or another agent that reads `SKILL.md`.

- **Open Agent Skill in this repo:** [`skills/sol-next-android-agent/`](skills/sol-next-android-agent/) — POSIX shell controller with local ADB commands (offline APK checksum verification, virtual display checks, and on-device payment confirmation guardrails).
- **Agensi.io Skill Marketplace:** [Android background agent skill](https://www.agensi.io/skills/sol-next-background-android-agent) ([Creator profile](https://www.agensi.io/skills/sol-next-background-android-agent)).

---

## Contributors & Pull Requests Welcome

Thank you to everyone helping build, test, and improve **codex go**! Every merged PR contributor automatically appears on the live avatar wall below and is credited in release notes.

<a href="https://github.com/chongyangzhang92-hub/codex-go/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=chongyangzhang92-hub/codex-go" alt="codex go Contributors" />
</a>

| Contributor | Role & Contributions |
| --- | --- |
| [**@chongyangzhang92-hub**](https://github.com/chongyangzhang92-hub) (重阳) | Creator & Core Maintainer |
| [**@Zockim**](https://github.com/Zockim) | Early Community Bug Reporter ([#7](https://github.com/chongyangzhang92-hub/codex-go/issues/7) English localization feedback) |
| [**@tanbopp**](https://github.com/tanbopp) | Indonesian (`id`) Localization, `docs/i18n/` & RTL Layout Contributor ([#11](https://github.com/chongyangzhang92-hub/codex-go/issues/11)) |
| **Community Gamers & Testers** | Real-device **AskTao (`《问道》`)** live gameplay verification & cross-device testing |

**Want your avatar on this wall?**
- Pick up a [`good first issue`](https://github.com/chongyangzhang92-hub/codex-go/labels/good%20first%20issue) or [`help wanted`](https://github.com/chongyangzhang92-hub/codex-go/labels/help%20wanted) issue — OEM Android 10–17 virtual-display fixes, mobile game profiles, 36-language localization polishing (including RTL), Flash Mini-App templates, bug fixes, and docs PRs are warmly welcomed.
- Read [CONTRIBUTING.md](CONTRIBUTING.md) and say hello in [Discussions #13](https://github.com/chongyangzhang92-hub/codex-go/discussions/13)!

<details>
<summary>Archived release banner</summary>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/media/v030/sol-next-v030-banner-en-dark.png">
  <img src="docs/media/v030/sol-next-v030-banner-en-light.png" width="100%" alt="codex go Archived release banner">
</picture>

</details>

## License and research

© 2026 重阳 (Chongyang). The published codex go source code is licensed under the Apache License 2.0. Use, modification, distribution and commercial use are permitted under that license. Retain applicable copyright and NOTICE statements. Third-party components and the research paper retain their own licenses. [License](LICENSE) · [Notice](NOTICE)

For technical and academic questions, request access to the AES-256-GCM encrypted companion paper. [Encrypted reader](https://solnext.app/paper.html) · [chongyangzhang92@gmail.com](mailto:chongyangzhang92@gmail.com)
