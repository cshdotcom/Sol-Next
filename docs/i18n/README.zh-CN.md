> **喜欢 `codex go` 吗？** 独立开源打造，支持自带任意模型、免 Root。欢迎点击右上角 **[☆ 给作者点个 Star](https://github.com/chongyangzhang92-hub/codex-go)**，并 **[💬 加入 X 官方用户交流群](https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l)**（[@sqr5u4](https://x.com/sqr5u4)）！

<h1 align="center">codex go</h1>
<p align="center"><sub>Android · ARM64 · 0.3.8 · Build 1086</sub></p>

<p align="center"><strong>在 Android 手机本机运行 Codex CLI</strong></p>


<p align="center">💬 <a href="https://x.com/i/chat/group_join/g2134654169860718706/D3pmacEv3l"><strong>Join Official X User Group · 加入官方 X 用户交流群</strong></a> · <a href="https://x.com/sqr5u4">@sqr5u4</a></p>

> **多端支持 & 极速免费体验（Build 1086）**
> - **内置免费体验额度**：开箱即用，实测首字延迟低至 **~709ms**，流式输出高达 **268.6 tok/s**，**不设并发限制**（[实测截图](../media/v038/codex-go-latency-tps-benchmark.jpg) · 同时支持 CC Switch 自配模型）。
> - **平台说明（重要）**：完整后台虚拟屏任务仅支持 **Android 10–17**；现已同步推出原生 **iOS（SwiftUI · iOS 17+）** 与 **鸿蒙版（HarmonyOS 2/3/4 & NEXT 5.0+）**，**注意：iOS 和鸿蒙版本暂不支持虚拟屏任务**。
> - **下载哪个 & 怎么安装**：
>   - **Android / 鸿蒙 2/3/4**：下载 [`Sol-Next-v0.3.8-build.1086-arm64.apk`](https://dl.solnext.app/fast/) 直接点击安装；
>   - **iOS 17+**：下载预编译 [`CodexGo-v0.3.8-build.1085-iOS.ipa`](https://dl.solnext.app/v0.3.8/CodexGo-v0.3.8-build.1085-iOS.ipa) 用 AltStore / SideStore / Sideloadly / TrollStore 侧载安装，或用 Xcode 16+ 打开 [`ios/`](../../ios/README.md)；
>   - **纯血鸿蒙 NEXT 5.0+**：用 DevEco Studio 5.0+ 打开 [`harmonyos/`](../../harmonyos/README.md) 自动签名编译安装 `.hap`，或通过华为「卓易通」打开 ARM64 `.apk` 安装。

### Build 1086 重磅升级：免 ChatGPT 官方登录，全模型直享与 Skydive 一致的手机端实时体验

> **不用 ChatGPT 官方账号、不绑死单一厂商** —— 无论是**内置免费体验额度**，还是你自带的 **DeepSeek、Claude、Gemini、Qwen、OpenAI API 或本地模型**，打开就能在后台虚拟屏享受到与 **Skydive 一致的实时看屏、实时语音指挥与跨 App 自主操控**（已登录 ChatGPT 官方账号同样原生支持）：
> - **开口即动，随时打断，完全不扰主屏**：自然语言实时语音指挥后台连续多步任务，边执行边播报、随时打断改口；后台虚拟屏自带专属虚拟手机桌面与流畅预览，主屏照常聊天、刷视频、打字。
> - **指哪打哪，稳健安全**：微小图标点击更精准、长列表滑动更顺滑克制，弹窗与突发跳转自动避险，内置支付与密码敏感操作护栏，点停瞬间中止绝不拖尾。
> - **全模型大幅提速 + UI 零卡顿 + 实时语音零负担**：全平台模型首字与流式输出速度显著跃升；彻底解决界面滑动、打字与执行期间的卡顿掉帧，长时间开实时语音不拖慢手机。

### 最新 5.7 秒真机无剪辑实录：为了普惠大众，不用 ChatGPT 官方登录也能体验和 Skydive 一样的实时操控与实时语音（DeepSeek V4.1 Flash 1214）

<table>
  <tr>
    <td width="230" align="center">
      <a href="https://dl.solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4"><img src="../media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash-preview.gif" width="215" alt="codex go Build 1086 5.7 秒真机无剪辑实录：免 ChatGPT 官方登录，使用 DeepSeek V4.1 Flash 1214 语音一句话秒开后台虚拟屏抖音"></a><br>
      <a href="https://dl.solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4"><strong>▶ 国内直连高清 MP4 (0:06)</strong></a> · <a href="https://solnext.app/media/v038/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4">官网</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1086/demo-v038-zero-chatgpt-skydive-deepseek-v41-flash.mp4">GitHub</a>
    </td>
    <td>
      <strong>为了普惠大众，我们实现了不用 ChatGPT 官方登录，也能在手机上拥有和 Skydive 一样的实时操控与实时语音体验！</strong><br><br>
      • <strong>视频实拍模型</strong>：<strong>DeepSeek V4.1 Flash（1214）</strong>，全程真实安卓手机本地运行，无电脑、无云手机、免 Root、无需 ChatGPT 官方账号。<br>
      • <strong>5.7 秒一镜到底</strong>：实时语音监听中开口说一句「打开抖音」，右侧后台悬浮虚拟屏瞬间拉起抖音并直接播放画面，主屏键盘与对话界面全程零打扰。<br>
      • <strong>全模型自由可用</strong>：开箱自带<strong>内置免费体验额度</strong>（不设并发限制），也可自由接入 DeepSeek、Claude、Gemini、Qwen、OpenAI API 或本地模型（已登录 ChatGPT 官方账号同样原生支持）。<br><br>
      <a href="https://dl.solnext.app/fast/?lang=zh"><strong>高速下载 Build 1086（Android ARM64）</strong></a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1086">版本说明</a> · <a href="https://solnext.app/demo.html">更多真机实录</a>
    </td>
  </tr>
</table>

#### 为什么 `codex go` 远超“仅靠 ChatGPT 官方登录”的手机端 Skydive 竞品？

目前市面上不少宣称“手机端最强 Skydive”的竞品，本质上主要依赖 **ChatGPT 官方登录与官方实时协议**——只要绑定官方账号，谁都能接上，并没有真正打破门槛，反而把绝大多数没有或不想绑死 ChatGPT 官方账号的普通用户挡在门外。**为了真正普惠大众**，`codex go` 彻底拿掉了 ChatGPT 官方登录限制——**哪怕用轻量级模型 DeepSeek V4.1 Flash（1214），在真机上也能跑出和 Skydive 一致的实时语音与后台虚拟屏体验**（上方 5.7 秒无剪辑原片就是实证）：

| 对比维度 | 仅靠 ChatGPT 官方登录的竞品 | **codex go（Build 1086）** |
| --- | --- | --- |
| **是否强绑 ChatGPT 官方登录** | ❌ **强依赖官方账号与官方实时协议**，门槛高、锁死单一生态 | ✅ **无需 ChatGPT 官方登录（普惠大众）**，同时如果你有官方账号也照样原生支持 |
| **轻量模型 / 多模型能力** | ❌ 锁死 ChatGPT 官方模型，普通用户用不起或用不了 | ✅ **连轻量模型 DeepSeek V4.1 Flash (1214) 都能跑出同级实时体验**，同时自由支持 Claude / Gemini / Qwen / OpenAI API / 本地模型 + **内置免费体验额度**（不设并发限制） |
| **后台隔离与主屏体验** | ⚠️ 容易抢占或打断手机正常使用 | ✅ **1–4 块独立后台悬浮虚拟屏 + 专属虚拟手机桌面**，主屏聊天、打字、刷手机全程零打扰 |
| **整机完整生态** | ❌ 单一功能套壳 | ✅ 原生本机 **Codex CLI** + **Dot 云电脑助理** + **内置可自编译源码** + 支付密码安全护栏 + 彻底根治 UI 卡顿 |

<a name="live-demos"></a>

<table align="center">
  <tr>
    <td align="center">
      <strong>全球宣发双语合集（中英字幕）</strong><br><sub>v0.3.8 · Build 1086 · ▶ 0:52</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4"><img src="../media/v038/demo-v038-codex-skydive-global-reel-preview.gif" width="220" alt="codex go 全球宣发双语合集 · Codex CLI + 手机里的 Skydive 虚拟屏内核 · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4">▶ 官网播放</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-codex-skydive-global-reel.mp4">国内直连</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-codex-skydive-global-reel.mp4">GitHub</a>
    </td>
    <td align="center">
      <strong>实录一：戳穿拆机卡并当场砍价</strong><br><sub>万家优选 · 原片无剪辑 · ▶ 0:20</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4"><img src="../media/v038/demo-v038-taobao-5090-audit-bargain-preview.gif" width="220" alt="实录一：后台虚拟屏戳穿标题全新未拆却发拆机卡并砍到54500 · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4">▶ 官网播放</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-taobao-5090-audit-bargain.mp4">国内直连</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-audit-bargain.mp4">GitHub</a>
    </td>
    <td align="center">
      <strong>实录二：秒算含税加9点并还价</strong><br><sub>图威企业店 · 原片无剪辑 · ▶ 0:32</sub><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4"><img src="../media/v038/demo-v038-taobao-5090-bargain-preview.gif" width="220" alt="实录二：后台虚拟屏秒算56999加9个点含税超6.2万并发出49000还价 · Build 1086"></a><br>
      <a href="https://solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4">▶ 官网播放</a> · <a href="https://dl.solnext.app/media/v038/demo-v038-taobao-5090-bargain.mp4">国内直连</a> · <a href="https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1081/demo-v038-taobao-5090-bargain.mp4">GitHub</a>
    </td>
  </tr>
</table>


### Dot —— 完整复刻 ChatGPT 官方 Dot / Muse 体验，运行在云端电脑（支持自带任意模型）

<table>
  <tr>
    <td width="220" align="center">
      <a href="../media/v038/codex-go-dot-muse-handheld.jpg"><img src="../media/v038/codex-go-dot-muse-handheld.jpg" width="210" alt="Dot — codex go 内置云电脑 Dot / Muse 主动助理真机实拍"></a><br>
      <sub>真机实拍 · Dot 运行在 DeepSeek Flash（BYOK）</sub>
    </td>
    <td>
      <strong>Dot（完整复刻 ChatGPT 官方 Dot / Muse 主动型私人助理体验）</strong> 已直接内置在 <code>codex go</code> 中，无需内测资格、不锁定单一模型：<br><br>
      • <strong>完整还原 Dot / Muse 交互体验</strong>：从一件想跟进的事开始，自动整理今日待办、拆解长期目标、准备下一次会议，并支持定时主动提醒与持续跟进。<br>
      • <strong>运行在一台真正的云端电脑上</strong>：把任务交给 Dot 即可在云电脑中异步执行，手机锁屏放兜里也照常干活。<br>
      • <strong>模型完全自由（BYOK）</strong>：图中实拍运行在 <code>deepseek-flash</code>，也可一键切换 OpenAI、Claude、Gemini、OpenRouter 或任意自定义模型。<br>
      • <strong>云端 + 端侧双引擎协同</strong>：云电脑负责持久远程任务，手机本机内置 Codex CLI + 后台 Skydive 虚拟屏负责跨 App 实操。<br><br>
      <sub>独立开源发行，与 OpenAI 无隶属关系。</sub>
    </td>
  </tr>
</table>

### 内置完整可自编译源码：手机上的智能体直接修改、优化并重新编译自身

<table>
  <tr>
    <td width="220" align="center">
      <a href="../media/v038/codex-go-self-compile-120hz.jpg"><img src="../media/v038/codex-go-self-compile-120hz.jpg" width="210" alt="codex go 在真机上自行定位 60/120Hz 掉帧、修改自身源码、端侧重新编译安装预览包并实测全程稳 120Hz（Missed Vsync 0，p50 8ms / p99 12ms）"></a><br>
      <sub>真机实测 · 自己改源码、自己编译安装、自己跑 120Hz 帧率验收</sub>
    </td>
    <td>
      <strong>最新版 APK 直接内置完整可自编译源码包（<code>codex-go-source</code>）</strong>，让 <code>codex go</code> 在手机上就能自己读代码、自己改 bug、自己重新编译自己：<br><br>
      • <strong>安装/升级自动同步完整源码</strong>：APK 内嵌 <code>codex-go-source</code> 完整源码树，安装或升级后自动同步到本地工作区与 <code>/sdcard/CodexGo/</code>。<br>
      • <strong>随附端侧自编译脚本 <code>scripts/self-build-on-device.sh</code></strong>：内置 <code>--status</code>、<code>--test-web</code>、<code>--rehydrate-assets</code>、<code>--bootstrap-sdk</code> 与 <code>--build-apk</code>，支持智能体在手机端直接修改、测试并打包新 APK。<br>
      • <strong>左图真机实录</strong>：智能体在手机上自行排查界面滑动 60/120Hz 切换卡顿，定位 <code>frameRateBoostOnTouch</code> 与源码细节并完成修复，原地编译重装预览包后实测 <strong>连续滚动 578 帧 · Missed Vsync 0 · 帧耗时 p50 8ms / p99 12ms · 全程稳 120Hz</strong>。<br><br>
      <sub>真正可自我进化的端侧 Coding Agent：在手机里直接让它“优化你自己”，改完原地编译并给出真机性能实测报告。</sub>
    </td>
  </tr>
</table>




<table align="center">
  <tr>
    <td align="center">
      <strong>淘宝显卡比价</strong><br><sub>v0.3.0 · ▶ 0:28</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-taobao.mp4"><img src="../media/v030/demo-v030-taobao-preview.gif" width="204" alt="淘宝显卡比价 · v0.3.0 · ▶ 0:28"></a>
    </td>
    <td align="center">
      <strong>双虚拟屏并行操作</strong><br><sub>v0.3.0 · ▶ 0:10</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-multiscreen.mp4"><img src="../media/v030/demo-v030-multiscreen-preview.gif" width="204" alt="双虚拟屏并行操作 · v0.3.0 · ▶ 0:10"></a>
    </td>
    <td align="center">
      <strong>抖音搜索并播放</strong><br><sub>v0.3.0 · ▶ 0:13</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-douyin.mp4"><img src="../media/v030/demo-v030-douyin-preview.gif" width="204" alt="抖音搜索并播放 · v0.3.0 · ▶ 0:13"></a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <strong>语音指挥《问道》做任务</strong><br><sub>v0.3.1 · ▶ 2:21</sub><br>
      <a href="https://solnext.app/media/v031/demo-v031-asktao-quests.mp4"><img src="../media/v031/demo-v031-asktao-quests-preview.gif" width="204" alt="语音指挥《问道》做任务 · v0.3.1 · ▶ 2:21"></a>
    </td>
    <td align="center">
      <strong>《问道》画中画跑任务</strong><br><sub>v0.3.0 · ▶ 0:54</sub><br>
      <a href="https://solnext.app/media/v030/demo-v030-asktao.mp4"><img src="../media/v030/demo-v030-asktao-preview.gif" width="204" alt="《问道》画中画跑任务 · v0.3.0 · ▶ 0:54"></a>
    </td>
    <td align="center">
      <strong>淘宝找商家、拟讲价消息</strong><br><sub>v0.1.0-beta · ▶ 0:27</sub><br>
      <a href="https://solnext.app/media/demo/sol-next-demo.mp4"><img src="../media/demo/sol-next-demo-preview.gif" width="204" alt="淘宝找商家、拟讲价消息 · v0.1.0-beta · ▶ 0:27"></a>
    </td>
  </tr>
  <tr>
    <td align="center">
      <strong>Android 17 界面轮播</strong><br><sub>v0.3.0 · GIF</sub><br>
      <a href="../media/v030/demo-v030-walkthrough.gif"><img src="../media/v030/demo-v030-walkthrough.gif" width="204" alt="Android 17 界面轮播 · v0.3.0 · GIF"></a>
    </td>
    <td align="center" colspan="2">
      <strong>早期宣传动图</strong><br><sub>Sol Next 8.0.1 · Build 801 · GIF</sub><br>
      <a href="../media/sol-next-hero-demo.gif"><img src="../media/sol-next-hero-demo.gif" width="436" alt="早期宣传动图 · Sol Next 8.0.1 · Build 801 · GIF"></a>
    </td>
  </tr>
</table>

<p>直接说出需求。兼容设备上，多个任务可以在不同虚拟屏里同时进行。你能看到每块屏的进度，也能随时接管其中一块。</p>

<p>新老账号登录后均可开通托管模型服务。充值由人工核账，不自动续费。你也可以在 CC Switch 中自行配置模型。</p>

<p><sub>codex go 由重阳（Chongyang）独立发行。包名和签名不变，直接更新即可，无需卸载。 这是独立项目，与 OpenAI 无隶属关系。所选模型可能需要联网和 API 密钥。</sub></p>

<p align="center"><a href="https://dl.solnext.app/fast/">下载 · Android 0.3.8 · ARM64</a>　·　<a href="https://solnext.app/demo.html">旧版演示档案</a></p>

<p align="center"><a href="https://solnext.app/try.html?src=repo&amp;lang=zh">复制任务试试</a> · <a href="https://api.solnext.app/go/community">小红书用户群</a> · <a href="../media/codex-go-qq-1121142613.jpg?raw=true">QQ 群 1121142613</a><br><a href="https://github.com/chongyangzhang92-hub/codex-go">有帮助的话，欢迎在仓库右上角点 Star。</a></p>

<p>输入 /assist 使用 17 项个人助理工具，输入 /circle 选中要查的区域。执行中可以补充要求，查看用量与缓存命中。多个独立任务是否分屏由你决定，兼容设备最多支持四屏。</p>

## 下载 · v0.3.8 · ARM64 Build 1086

[ARM64 · 584.0 MiB](https://dl.solnext.app/fast/) · [GitHub · ARM64](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.8-build.1086/Sol-Next-v0.3.8-build.1086-arm64.apk) · [Universal · ARM64 + x86_64 · 旧版 1059 · 779.7 MiB · 仅手动更新](https://dl.solnext.app/v0.3.8-build.1059/Sol-Next-v0.3.8-build.1059-universal.apk) · [SHA-256](../../SHA256SUMS.txt)

<p>已有正式版请直接覆盖安装。部分功能取决于系统权限、服务账号、语言包和模型配置。</p>

Android 10+ · ARM64 APK 1082 · [Apache-2.0 · Build 1043](../../LICENSE) · [codex go](https://solnext.app/)

[版本说明](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1086) · [实测与限制](../guides/v036-verification.md) · [社区](https://github.com/chongyangzhang92-hub/codex-go/discussions/19) · [English](../../README.md) · [中文](../../README.zh-CN.md)

<details>
<summary>旧版演示档案</summary>

[![codex go 0.3.6](../media/v036/overview.png)](../media/v036/overview.png)

[旧版演示档案 · 0.3.5](https://github.com/chongyangzhang92-hub/codex-go/blob/v0.3.5/docs/i18n/README.zh-CN.md)

</details>
