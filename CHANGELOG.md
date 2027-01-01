## v0.3.9 (Build 1130) — 2027-01-01

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1130)

- 【新增】悬浮窗可为每个虚拟屏分别保留草稿，按回车即可补充指令。
- 【优化】拖动和预览更流畅，虚拟屏操作响应更快，手动接管更及时。
- 【修复】修复悬浮窗键盘偶尔不弹出、切屏误触及部分操作重复执行的问题。

- [Added] Keep a separate draft for each virtual screen in the floating window. Press Enter to send a follow-up.
- [Improved] Smoother dragging and previews, faster virtual screen controls and more responsive manual takeover.
- [Fixed] Fixed keyboard focus issues, accidental taps when switching screens and some actions running twice.

## v0.3.9 (Build 1129) — 2027-01-01

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1129)

- 【新增】应用内可查看模型用量、管理密钥和邀请好友。悬浮窗支持实时语音、静音和接管。
- 【优化】模型按能力分类，单价清楚展示，常用功能更容易找到。
- 【修复】修复看板首次加载偶发失败、部分语言单价栏显示不准确的问题。

- [Added] Check usage, manage keys and invite friends in the app. Use live voice, mute or take over from the floating window.
- [Improved] Compare model capabilities and unit rates at a glance.
- [Fixed] Fixed an intermittent dashboard loading issue and incorrect price column labels in some languages.

## v0.3.9 (Build 1128) — 2026-12-31

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1128)

- 【新增】内置模型服务新增对话、生图和视频模型，可在模型设置中查看价格。
- 【优化】自动选择适合当前模型的连接方式，减少重复配置。
- 【修复】修复部分模型连接失败、回复中断和测试结果不准确的问题。

- [Added] Explore built-in chat, image and video models and see prices in Model Settings.
- [Improved] Codex Go picks a connection for each model so you spend less time on setup.
- [Fixed] Fixed connection failures, interrupted replies and inaccurate test results for some models.

## v0.3.9 (Build 1127) — 2026-12-31

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1127)

- 【新增】AI 模型配置助手支持直接填写自定义模型。
- 【优化】自动匹配可用的连接方式，减少重复尝试。
- 【修复】修复部分模型切换后无法跟随共享画面变化的问题。

- [Added] You can now enter a custom model directly in the AI model setup assistant.
- [Improved] The assistant remembers which connection worked to reduce repeated attempts.
- [Fixed] Fixed an issue where some models stopped following shared screen changes after a switch.

## v0.3.9 (Build 1126) — 2026-12-31

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1126)

- 【新增】模型服务异常时，可查看更具体的原因和处理建议。
- 【优化】自动适配不同模型，连续对话和工具调用更顺畅。
- 【修复】修复部分对话中断、错误提示不准确和任务重复执行的问题。

- [Added] Clearer guidance when a model service is unavailable.
- [Improved] Smoother conversations and tool use across different models.
- [Fixed] Resolved some interrupted replies, misleading error messages and repeated actions.

## v0.3.9 (Build 1125) — 2026-12-31

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1125)

- 【新增】更多模型可直接调用手机、浏览器和已连接的插件工具。
- 【优化】自动适配不同模型的工具调用方式，连续执行任务时更准确地接续上一步。
- 【修复】解决部分工具找不到、同名工具混淆、操作结果缺失时被误判为成功的问题。

- [Added] More models can use phone, browser, and connected plugin tools directly.
- [Improved] Codex Go adapts to how each model uses tools and keeps track of results across multi-step tasks.
- [Fixed] Resolved missing tools, ambiguity between tools with the same name, and missing results being reported as successful.

## v0.3.9 (Build 1124) — 2026-12-31

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1124)

- 【新增】填写服务地址和所需密钥后，可自动选择合适的模型，无需手动选择接口类型。
- 【优化】保留原有配置和模型选择，记住已验证可用的连接方式，让连续对话和工具调用更顺畅。
- 【修复】解决部分中转在主聊天中无法回复、个别工具未按指定方式调用的问题。

- [Added] Enter your service address and any required key to get a suggested model. Codex Go selects the connection type automatically.
- [Improved] Keep existing settings and model choices. Codex Go remembers working connections for smoother conversations and tool use.
- [Fixed] Resolved missing replies from some relays in main chat and cases where tools ignored the requested selection or order.

## v0.3.9 (Build 1123) — 2026-12-31

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1123)

- 【新增】不同对话自动分配独立的虚拟屏，减少相互干扰。聊天输入框刷新后可自动接续编辑。
- 【优化】加快虚拟屏输入后的核对和响应，减少重复点击。
- 【修复】解决任务进行中输入框偶尔点不动、键盘意外收起和相似输入框可能选错的问题。

- [Added] Conversations now get separate virtual screens automatically to reduce interference. Resume typing automatically when the chat input refreshes.
- [Improved] Faster input checks and fewer repeated taps on the virtual screen.
- [Fixed] Resolved missed taps in chat, unexpected keyboard dismissal during tasks, and possible mix-ups between similar input fields.

## v0.3.9 (Build 1122) — 2026-12-30

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1122)

- 【新增】在聊天里说出要选的文件数量和顺序，就能连续选择多页文件。
- 【优化】加快打开应用、切换页面和读取屏幕内容的速度，连续操作更流畅。
- 【修复】修复翻页后部分文件意外取消选中、应用已打开却仍提示未确认的问题。

- [Added]Tell chat how many files to select and in what order, even across multiple screens.
- [Improved]Apps open faster, pages switch more quickly and chat reads the screen sooner.
- [Fixed]Fixed selections being lost after scrolling and apps being reported as unconfirmed after opening.

## v0.3.9 (Build 1121) — 2026-12-30

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1121)

- 【新增】轻点聊天中的计划进度即可展开或收起全部步骤。
- 【优化】加快启动，提升聊天输入、滑动和多任务处理的流畅度，键盘收起后小窗回到原位。
- 【修复】修复智能伙伴拖不动、首次点按无法输入、回车不能发送、语音答完一句就退出，以及悬浮窗图标显示和接管异常。

- [Added] Tap plan progress in chat to show or hide all steps.
- [Improved] Faster startup, smoother typing, scrolling and multitasking. The preview returns to its original position when the keyboard closes.
- [Fixed] Fixed companion dragging, first-tap typing, sending with Enter, voice chats ending after one reply, and issues with the floating icon and phone controls.

## v0.3.9 (Build 1119) — 2026-12-29

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1119)

- 【新增】支持系统主题图标的手机也能显示圣诞帽造型。
- 【优化】统一桌面、启动画面、登录页和聊天首页的圣诞特别版图标。
- 【修复】修复深色模式可能显示旧图标，以及部分窄屏手机上更新信息挤成竖排的问题。

- [Added] The Christmas hat is now visible with themed app icons on supported phones.
- [Improved] The Christmas icon now matches across the launcher, startup screen, sign-in page and chat home.
- [Fixed] Fixed the old icon appearing in dark mode and update details wrapping one letter at a time on some narrow screens.

## v0.3.9 (Build 1118) — 2026-12-29

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1118)

- 【新增】可以拍照添加到聊天草稿，按指令浏览网页，保存虚拟屏全屏截图、选区截图或 3 秒无声短片。出错时可预览并分享诊断日志。新增圣诞特别版应用图标。
- 【优化】手机工具现已在侧边栏逐项展示，点开即可使用。可独立处理的任务会自动并行推进。虚拟屏操作时持续观察变化，说话时可继续补充任务，也能打断朗读。部分临时错误可自动重试，返回应用时自动检查更新。未指定用途时，自动匹配已配置的合适模型，手动选择优先。
- 【修复】修复部分手机标题显示不全和按钮重叠、页面切换后可能误点、消息重复发送、部分回复中断，以及小浣熊等模型未出现在列表中的问题。

- [Added] Take a photo for a chat draft, ask Codex to browse the web, and save a virtual screen, a selected area or a three-second silent clip. Preview and share local diagnostic logs. A special Christmas edition app icon.
- [Improved] Phone tools are now directly available in the sidebar. Independent tasks can run in parallel. The virtual screen keeps tracking changes during actions. Interrupt spoken replies and add instructions while Codex works. Automatic recovery from some temporary errors, and update checks when returning to the app. If no use case is specified, the app picks a suitable model from those configured. Your manual choice takes priority.
- [Fixed] Fixed clipped chat titles and overlapping buttons on some phones, incorrect taps after page changes, duplicate messages, interrupted replies, and missing models such as Raccoon.

## v0.3.9 (Build 1116) — 2026-12-29

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1116)

- 【新增】桌面布局支持从侧栏搜索对话、操作和项目文件，手机工具可使用手机麦克风和跨应用文件拖拽。
- 【优化】统一使用 Codex，保留手机布局和桌面布局，精简顶部操作区，改善竖屏输入、虚拟屏画面更新、操作反馈和接管后的恢复体验。
- 【修复】修复部分文件和技能引用导致的闪退、停止按钮失效、附件重复、草稿错位，以及部分模型回复中断的问题。

- [Added] In desktop layout, search chats, actions and project files from the sidebar. Phone tools support microphone access and dragging files to other apps.
- [Improved] Both phone and desktop layouts now open directly in Codex. A simpler title bar, smoother portrait typing, faster virtual screen updates and clearer feedback when returning control.
- [Fixed] Resolved crashes with some file and skill references, unresponsive Stop buttons, duplicate attachments, misplaced drafts and interrupted replies from some models.

## v0.3.9 (Build 1114) — 2026-12-29

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1114)

- 【新增】聊天首页新增动态更新的全球用户统计。
- 【优化】改善重启和断网后的自动重连，提升多人交错时的目标跟踪稳定性。内置聊天模型停止发放新用户体验额度，搜索、语音等功能继续免费。
- 【修复】解决部分手机配对后仍需手动重连的问题，减少目标重叠时的误操作，移除旧的服务恢复提示。

- [Added] The chat home page now shows a live global community counter.
- [Improved] Smoother reconnection after restarts and network changes, and steadier tracking when people cross paths. New trial credits for built-in chat have ended. Search and voice remain free.
- [Fixed] Some phones no longer need a manual reconnection after pairing. Overlapping targets are less likely to trigger unintended actions. Removed the old service recovery notice.

## v0.3.9 (Build 1112) — 2026-12-29

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1112)

- 【新增】训练场景支持持续跟踪移动目标，权限配置从系统设置返回后自动继续。
- 【优化】改善多人交错时的目标跟踪和连续触控体验。
- 【修复】修复部分对话中断、任务意外停止及操作取消后仍有触控的问题。

- [Added] Continuous tracking of moving targets in training scenes. Permission setup resumes after returning from Android settings.
- [Improved] Steadier tracking and touch controls when multiple targets cross paths.
- [Fixed] Addressed some interrupted chats, tasks stopping early, and touches continuing after cancellation.

## v0.3.9 (Build 1111) — 2026-12-28

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1111)

- 【新增】虚拟屏小窗支持原分辨率实时预览。
- 【优化】根据设备刷新率调整画面和触控节奏，连续滑动更流畅。
- 【修复】改善部分设备上小窗画面滞后、拖动不跟手的问题。

- [Added] A live preview that keeps the virtual screen’s original resolution.
- [Improved] Video and touch timing adapt to the display refresh rate for smoother swipes.
- [Fixed] Reduced preview lag and delayed dragging on some devices.

## v0.3.9 (Build 1110) — 2026-12-28

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.9-build.1110)

- 【新增】AI 模型配置助手，支持模型体检和一键恢复上一个模型。
- 【优化】接入 Google AI Studio 和第三方服务更方便，长任务更稳定。
- 【修复】解决部分模型配置失败、对话意外中断的问题。

- [Added] An AI setup assistant with model checks and one-tap restore.
- [Improved] Easier setup for Google AI Studio and other providers, and more reliable long tasks.
- [Fixed] Some model setup failures and unexpected chat interruptions.

## v0.3.8 (Build 1109) — 2026-12-27

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1109)

- 改善 ChatGPT 登录、API 模型切换和 Google AI Studio 兼容性。修复发送后文字残留，减少长任务中的附件中断、子任务调用失败和虚拟屏误报过期。
- 支持从 17 个 ARM64 版本直接增量升级。从 Build 1108 升级需下载 42.3 MiB，比完整安装包节省 92.6% 流量。
- Improved ChatGPT sign-in, API model switching and Google AI Studio compatibility. Fixed text remaining in the composer after sending and reduced interruptions involving attachments, subtasks and long virtual-screen sessions.
- Direct incremental updates are available from 17 ARM64 builds. The 42.3 MiB patch from Build 1108 saves 92.6% compared with the full APK.

## v0.3.8 (Build 1108) — 2026-12-27

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1108)

- 修复了部分已知问题。
- Fixed some known issues.

## v0.3.8 (Build 1107) — 2026-12-26

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1107)

- **更快核价** 用中文询问今晚某家酒店的指定房型时，应用会更早开始核对每晚含税费总价，并按价格从低到高列出套餐及可核实的早餐、预付和取消条件。
- **同名酒店** 发现多家同名酒店时，应用会请你补充城市或门店名，减少误报。请以预订平台的最新价格和余房为准。
- **增量升级** 支持从包括 Build 1106 在内的 15 个 ARM64 版本直接升级。

- **Faster room rates** Ask in Chinese about a hotel and room type for tonight. The app checks rates sooner and lists verified offers from lowest to highest total, including taxes and fees. Breakfast, prepayment and cancellation terms appear when available.
- **Hotels with the same name** The app asks for the city or branch when several hotels match. Confirm the final price and availability with the booking site.
- **Incremental updates** Direct upgrades are available from 15 ARM64 builds, including Build 1106.

## v0.3.8 (Build 1106) — 2026-12-26

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1106)

- **今晚房价** 用中文指定一家酒店和一种房型，默认按 1 间、2 位成人住 1 晚核对。能从公开房型页核实报价时，分别显示各套餐的含税费总价，以及页面列出的标价、早餐、预付和取消条件。
- **等待与提示** 修复收到响应头后仍可能长时间等待读取网页正文的问题。页面超时、要求登录或验证时会说明原因。搜索和网页读取达到单次任务上限时，提示会说明该限制与账户余额无关。
- **增量升级** 支持从 14 个 ARM64 构建直接更新，包括 Build 1105。

- **Tonight’s rates** Ask in Chinese about one hotel and room type. The app checks the dates and total for one night, one room and two adults. For each verified offer it shows the total with taxes and fees, plus the displayed rate, breakfast, prepayment and cancellation terms when available.
- **Wait times and limits** Slow page downloads can be cancelled after the headers arrive. The app explains when a page times out or requires sign-in or verification. Search and page-read limits now refer explicitly to the current task and are separate from your account balance.
- **Incremental updates** are available from 14 ARM64 builds, including Build 1105.

## v0.3.8 (Build 1105) — 2026-12-26

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1105)

- **酒店搜索** 并行查询多个来源，限制等待时间，减少慢源和重复请求造成的长时间等待。
- **报价核对** 按酒店、入住与离店日期、人数和房间信息核对报价，区分起价、每晚房价和总价。修复相邻酒店卡片的价格可能串入目标酒店的问题。搜索摘要仅供参考，余房和最终价格以预订平台为准。
- **增量升级** 支持从 13 个 ARM64 构建直接更新。Build 1104 升级补丁为 38.1 MiB，比完整安装包节省 93.4% 流量。

- **Hotel search** checks multiple sources in parallel, limits how long it waits and avoids repeating the same query.
- **Rate checks** match the hotel, stay dates, guests and rooms. The app separates starting prices, nightly rates and totals, and fixes a case where a nearby hotel’s price could be attributed to the selected hotel. Search snippets are leads only. Confirm availability and final prices with the booking provider.
- **Incremental updates** are available from 13 ARM64 builds. The 38.1 MiB patch from Build 1104 saves 93.4% compared with the full APK.

## v0.3.8 (Build 1104) — 2026-12-26

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1104)

- **修复 Build 1103 升级循环与运行时版本识别加固**：根除 Build 1103 因构建缓存残留旧版本号常量导致的反复检测更新循环；OTA 更新器（检查、缓存恢复、补丁重建）与版本展示界面改为优先读取系统 `PackageManager` 真实安装版本号（仅在无法读取时回退至 `BuildConfig.VERSION_CODE`），彻底杜绝同版本重复触发升级。
- **Gradle 编译缓存防陈旧机制与发布 DEX 字节码闸门**：在 `app/build.gradle.kts` 中为 Kotlin / Java 编译任务绑定完整 `BuildConfig` 指纹并在版本号或配置变更时自动清空输出与增量编译缓存执行干净重编译；在 `scripts/solnext-release-check.mjs` 中新增自动化 DEX 字节码闸门，强制核验 `BuildConfig`、后台助手、Shizuku 桥接、OTA 更新器与更新界面的版本号字节码与 APK 清单完全一致。
- **完整保留 Build 1103 全部界面与多语言修复**：保留窄屏与常规手机输入框模型名称/推理强度排版、折叠屏展开/折叠权限控制布局与点击响应、67 语言按 Provider 隔离的实时无重载切换（消除日语等非中文主页残留中文），以及聊天主页居中无线调试离线保活提示。
- **12 个历史版本直达增量升级与源码版迁移**：支持 Build 1103 → 1104 补丁 34.2 MiB（节省 94.0% 流量，分块索引 `.sidx` 自动恢复仅约 36.6 MiB 节省 93.6%）、Build 1102 → 1104 补丁 39.1 MiB（节省 93.2% 流量），同时覆盖 1101 / 1100 / 1099 / 1098 / 1097 / 1096 / 1094 / 1093 / 1086 / 1085 共 12 个历史版本直升，并继续支持源码自编译版工作区安全归档与正式版平滑迁移。

- **Build 1103 OTA Update-Loop Hotfix & Runtime Version Resolution**: Resolves the Build 1103 update loop caused by stale inlined `BuildConfig.VERSION_CODE` constants from incremental compilation cache. The OTA updater and version UI now read the running package's true `PackageManager` `longVersionCode` first (falling back to `BuildConfig.VERSION_CODE` only if unavailable), preventing repeated self-update loops by design.
- **Gradle BuildConfig Cache Guard & Automated DEX Bytecode Release Gate**: Binds full `BuildConfig` fingerprints onto Kotlin/Java compile tasks in `app/build.gradle.kts` and clears compile outputs and incremental caches whenever version or `BuildConfig` fields change; adds an automated `dexdump` bytecode gate in `scripts/solnext-release-check.mjs` verifying `BuildConfig`, background helper, Shizuku bridge, OTA manager, and update UI bytecode against the APK manifest.
- **Preserves All Build 1103 UI & Localization Fixes**: Retains composer model-name and reasoning-effort layout fixes, foldable expanded/folded permission controls, per-Provider reloadless 67-language switching across all locales, and the centered Chat Home off-Wi-Fi wireless debugging tip.
- **12-Build Direct Incremental Deltas & Source Migration**: Ships a 34.2 MiB Build 1103 → 1104 delta (saving 94.0%; ~36.6 MiB via chunk-index auto-rescue saving 93.6%) and a 39.1 MiB Build 1102 → 1104 delta (saving 93.2%), covering all 12 historical builds from 1103 through 1085 plus universal source-build migration support.

## v0.3.8 (Build 1103) — 2026-12-25

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1103)

- **输入框模型名称与推理强度排版修复**：修复窄屏与常规手机上模型名称消失、推理强度标签被挤压截断的问题，恢复清晰完整的模型名省略截断与推理强度展示，并精确隔离上下文用量指示器样式避免窄屏冲突。
- **折叠屏展开/折叠权限控制修复**：修复折叠屏展开后「完全访问」权限按钮偏离至中间位置、折叠态权限盾牌图标点击无反应的问题，展开态紧贴左侧 `+` 按钮、折叠态单点即可弹出权限菜单。
- **67 语言实时无重载切换与日语等非中文主页修复**：为 `react-intl` 增加按 Provider 隔离的快照同步机制，彻底修复 React 19 隐藏态切换语言后首页标题（如日语仍残留中文）与权限文案卡死在旧语言的问题，同时零额外重渲染、零兄弟 Provider 串扰；完整覆盖全部 67 种语言与未设语言兜底，消除所有中文残留。
- **聊天主页居中无线调试提示加固**：在聊天主页大字下方精准居中展示多语言无线调试离线保活提示（弹出输入法或打开分屏浏览器时自动隐藏，覆盖 Codex Home 与 Work Home 全部形态）。
- **11 个历史版本直达增量升级与源码版迁移**：支持 Build 1102 → 1103 仅 15.2 MiB 超小增量补丁（节省 97.4% 流量），同时覆盖 1101 / 1100 / 1099 / 1098 / 1097 / 1096 / 1094 / 1093 / 1086 / 1085 共 11 个历史版本直升，并继续支持源码自编译版工作区安全归档与正式版平滑迁移。

- **Composer Model Name & Reasoning-Effort Layout Fix**: Restores clean model-name truncation and intact reasoning-effort labels on narrow and standard phones while isolating context-usage indicator styles from narrow-screen composer conflicts.
- **Foldable Expanded/Folded Permission Controls Fix**: Keeps the expanded Full access permission button flush beside the left `+` button and ensures the folded permission shield icon reliably opens the permission menu on tap.
- **67-Language Live Reloadless Switching & Non-Chinese Home Screen Fix**: Adds per-Provider snapshot synchronization to `react-intl` so React 19 hidden-tree language switches update home headlines (such as Japanese no longer keeping stale Chinese text) and permission copy live without page reloads, with zero extra re-renders or sibling-Provider bleed across all 67 locales and unset-locale fallback.
- **Centered Chat Home Wireless Debugging Tip Hardening**: Displays the centered multilingual off-Wi-Fi wireless debugging tip directly beneath the Chat Home headline across both Codex Home and Work Home views, automatically hiding when the soft keyboard or split browser opens.
- **11-Build Direct Incremental Deltas & Source Migration**: Ships a 15.2 MiB Build 1102 → 1103 delta patch (saving 97.4%) alongside direct deltas covering Builds 1102, 1101, 1100, 1099, 1098, 1097, 1096, 1094, 1093, 1086, and 1085, plus universal source-build migration support.

## v0.3.8 (Build 1102) — 2026-12-25

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1102)

- **67 语言原生本地化与系统语言自动跟随**：对齐 Codex 原生语言设置完整落地 67 种语言本地化，默认自动跟随手机系统语言并支持设置内实时切换；同步覆盖 67 语言语音控制词与 62 个国际电话区号。
- **16 家官方与主流服务商直连及官方登录直驱 Skydive**：内置 16 家官方与主流模型服务商快捷登录与接入；完成 ChatGPT 官方登录后自动赋能官方原生 Skydive，无需额外重复配置。
- **单模型 6 项能力自动共用与完整 CC-Switch 模型工作台**：仅配置 1 个有效模型时，对话、智能体、视觉、语音、生图与视频自动共用该模型（手动指定优先；新增第 2 个模型后保留空白专项槽位，删回 1 个后自动恢复共用）；全面打磨托管模型服务与外接密钥界面，并补全 CC-Switch 工作台（配置方案、按任务路由、快速切换、克隆、容灾排序、熔断重置、MCP 服务管理、系统提示词预设、本地 `SKILL.md` 技能管理以及自动脱敏备份与恢复）。
- **全模型推理强度与无 Wi-Fi 虚拟屏可靠性强化**：为所有非工具类模型统一开放上游推理强度档位；修复窄屏与小窗下输入框右侧按钮越界排版；聊天主页居中展示无线调试离线保活小字说明；强化一次配对后关闭 Wi-Fi 场景下的无线调试与虚拟屏自动恢复，并提升复杂商品详情与结构化报价核对稳定性。
- **增量更新通道与源码版迁移**：支持 Build 1101 → 1102 仅 50.3 MiB 超小增量补丁（节省 91.2% 流量），同时覆盖 1100 / 1099 / 1098 / 1097 / 1096 / 1094 / 1093 / 1086 / 1085 共 10 个历史版本直升，并支持源码自编译版安全归档与正式版迁移。

- **67-Language Native Localization & System-Language Follow**: Aligns with Codex native language settings across 67 locales with automatic OS system-language follow and live switching, plus 67-locale voice commands and 62 international dialing codes.
- **16 Official & Mainstream Providers + Official Native Skydive**: Supports 16 official and mainstream provider logins, with ChatGPT official sign-in automatically powering Official Native Skydive.
- **Single-Model 6-Task Fallback & Complete CC-Switch Studio**: Automatically shares a single configured model across Chat, Agent, Vision, Voice, Image, and Video (manual overrides win; adding a 2nd model keeps specialist slots blank; removing back to 1 restores sharing), refines Model Service & External Keys UI, and delivers full CC-Switch Studio (Profiles, By-Task routing, quick swap, clone, failover reorder, circuit-breaker reset, MCP Server Manager, System Prompt Presets, local `SKILL.md` Skills Manager, and redacted Backup/Restore).
- **Universal Reasoning Effort & Off-Wi-Fi Virtual-Screen Hardening**: Unlocks upstream reasoning-effort levels across all non-utility models, fixes composer right-edge layout, centers the Chat Home off-Wi-Fi wireless debugging note, hardens zero-Wi-Fi wireless debugging & virtual-screen auto-recovery after one-time pairing, and deepens structured item/quote lookup reliability.
- **Incremental Delta Updates & Source Migration**: Ships a 50.3 MiB Build 1101 → 1102 patch (saving 91.2%) alongside direct deltas covering Builds 1101, 1100, 1099, 1098, 1097, 1096, 1094, 1093, 1086, 1085, plus universal source-build migration support.

## v0.3.8 (Build 1101) — 2026-12-25

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1101)

- **非 Root 全自动无线调试配对与权限极简化**：非 Root 场景自动导航定位「无线调试」并点击「使用配对码配对设备」、自动识别 6 位配对码完成配对；弹出系统安全允许窗时自动避让悬浮窗，用户轻点一次「允许」即自动收尾；无线配对全流程不引导 Root。
- **无线调试离线使用提示**：在权限设置页与聊天主页新增一行小字提示（「注意：无线调试配对后关闭 Wi-Fi 也可使用，无线调试一直保持连接状态。」）。
- **扩展多种注册与登录方式**：新增自定义用户名 + 密码注册登录、一键免输入通行码极速账号（含一次性恢复通行码备份卡片与通行码登录）、邮箱验证码重置密码，并优化 GitHub Token 快捷创建入口。
- **实时查价虚拟屏快切**：新增虚拟屏已装应用列表查询与缺省类目建议；面对机票/酒店/电商等动态查价网页限制时自动 1 次即切换虚拟屏原生 App，避免长时间反复抓取网页。
- **增量更新通道**：支持 Build 1100 → 1101 仅 32.9 MiB 超小增量补丁（节省 94.2% 流量），同时覆盖 1099 / 1098 / 1097 / 1096 / 1094 / 1093 / 1086 / 1085 历史版本直升。

- **Non-Root Auto Wireless Debugging Pairing**: Bounded Settings auto-navigation, automatic 6-digit pairing code recognition, overlay yield for system consent dialogs, and zero root guidance during wireless setup.
- **Off-Wi-Fi Wireless Debugging Note**: Concise one-line note on Permissions Settings and Chat Home clarifying that Wireless Debugging remains active after turning Wi-Fi off once paired.
- **Expanded Registration & Sign-In**: Custom username + password, one-tap passcode quick-start & recovery login, email OTP password reset, and quick GitHub token creation.
- **Fast Virtual-Screen Native App Pivot**: Adds fast installed-app discovery and 1-strike pivot to native apps on virtual screens for dynamic travel/shopping pricing.
- **Incremental Delta Updates**: Ships a 32.9 MiB Build 1100 → 1101 patch (saving 94.2%) alongside direct deltas from Builds 1099 through 1085.

## v0.3.8 (Build 1100) — 2026-12-24

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1100)

- **Root 助手 Pro 全面升级**：重构为「设备体检 / 永久 Root / 临时 Root / USB 直刷 & 救砖」四页专业全屏工作台；新增 **KernelSU Next** 支持、**GKI 2.0 KMI 策略引擎**、零刷写 `fastboot boot` **临时 Root** 与独立 PC 一键脚本包、USB-OTG `getvar all` 与实时二次校验 **A/B 槽位切换**、刷前防变砖核对清单以及 Root 后模块/完整性诊断。
- **官方原生「显示智能伙伴」与「内置浏览器」**：完整启用官方 Codex `/avatar-overlay` 智能伙伴窗口、拖拽与点击透传交互；修复侧边栏「内置浏览器」直接保留并打开 Codex 原生内置浏览器面板。
- **无线调试配对悬浮窗与自动保活**：配对期间在系统设置上方悬浮展示可拖动配对卡片，支持直接手动输入 6 位配对码与一键「自动识别配对码」；连接后自动完成应用权限配置与后台保活。
- **虚拟屏编辑器焦点与超长文本粘贴修复**：重构多输入框目标焦点解析、中文段落首行缩进校验与跨进程租约分块粘贴，彻底解决长文写作应用正文焦点错位、长文无法粘贴与 WebView 超长富文本粘贴丢失问题。
- **界面显示与语音交互打磨**：修复首页中文引导标题跨词换行异常、修复 Android 15 / OneUI 下「Codex CLI 终端」与「Root 助手」状态栏暗遮罩与底部裁切；优化悬浮窗麦克风采集与点击停止即识别，并完善热升级 WebView 缓存失效机制。
- **过往版本与源码自编译版全链路升级**：提供 Build 1099 → 1100 超小增量补丁（仅 37.0 MiB，节省 93.4% 流量），并为源码自编译版提供自动检测、工作区安全归档与官方正式版迁移指引。

- **Root Assistant Pro**: 4-tab full-screen workbench (Diagnostics / Permanent Root / Temporary Root / USB Fastboot & Unbrick) with KernelSU Next, GKI 2.0 KMI strategy advisor, zero-flash `fastboot boot` temporary-root PC script bundles, USB-OTG `getvar all` & live-verified A/B slot switching, and anti-brick pre-flight checklist.
- **Official Codex AI Companion & Native Built-in Browser**: Enables Codex's genuine `/avatar-overlay` companion window with drag/pointer passthrough and restores the native built-in browser panel from the sidebar.
- **Wireless Debugging Pairing Overlay & Auto Keep-Alive**: Draggable floating pairing card over System Settings supporting both direct 6-digit input and one-tap auto-recognition, plus automatic permission and app keep-alive setup.
- **Virtual Screen Editor Focus & Large-Text Paste**: Rebuilt multi-editor targeting, CJK paragraph indentation readback, and cross-process leased chunked paste across WebView, floating dock, and virtual displays.
- **UI & Voice Polish**: Fixed Chinese home headline wrapping, Android 15/OneUI full-screen inset clipping on CLI Terminal and Root Assistant, floating voice capture/stop recognition, and warm WebView cache revalidation across upgrades.
- **Universal & Source-Build Upgrade Path**: Adds a 37.0 MiB Build 1099 → 1100 incremental delta (saving 93.4%) and safe workspace archival + official migration flow for source-compiled builds.

## v0.3.8 (Build 1099) — 2026-12-24

[Android ARM64 发布页与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1099)

- **内置官方 Codex CLI 升级至 `0.181.0-alpha.15`**（`6227901`，同步最新 `models.json` 与 `prompt.md`）。
- 在普通对话中，点输入框旁的「Codex 实时语音」即可直接开口说话；首次使用按系统提示允许麦克风即可继续，再点一次结束对话。
- 无线调试配对连接后，关闭 Wi-Fi 或切换至 4G/5G 期间本机助手持续保持在线，应用切回前台或重启后免 Wi-Fi 自动恢复连接。
- 「系统工具」升级为真机实操级「Root 助手」：实时探测机型代号、Bootloader 状态、A/B 槽位、GKI 2.0 内核 KMI 与目标分区；支持应用内直装官方 Magisk / KernelSU / APatch、免电脑流式解析官方刷机包（`payload.bin` / Pixel 嵌套包 / 三星 `AP_*.tar.md5` LZ4）提取并校验 `init_boot.img` / `boot.img`、自动扫描修补镜像、USB-OTG 手机直刷 Fastboot（解锁 / 试启动 / 刷入 / 原厂救砖 / 重启）、导出含 SHA-256 校验的电脑一键刷机与救砖脚本，以及已 Root 权限验证与分区备份。
- 「命令面板」升级为内置 Codex CLI 交互式终端命令行：打开即进入命令行，支持直接与 Codex CLI 多轮对话、执行 `!命令` 以及 `/sh` 切换原生 Bash PTY 终端。
- 扩展工具包取消人工商店入口，登录进入应用后自动在后台按校验值静默下载与增量更新，开箱即用。
- 全球社区全面升级为 1:1 GitHub Primer 风格（浅色/深色双主题）：全局导航与 `/` 搜索、仓库头与绿色 `Code` 菜单、文件树与语言构成条、GitHub Markdown、Issues / PR 列表与代码差异对比。

- **Bundled official Codex CLI upgraded to `0.181.0-alpha.15`** (`6227901`, with synced `models.json` and `prompt.md`).
- In a regular chat, tap **Talk with Codex** beside the composer to start speaking directly. Allow microphone access on first use and tap again to stop.
- After wireless debugging connects, the local helper stays online across Wi-Fi disconnects and mobile data switches, and re-attaches automatically without Wi-Fi when returning to the app.
- **Root assistant** provides an end-to-end rooting workbench: live hardware/Bootloader/A-B/GKI KMI detection, in-app official Magisk/KernelSU/APatch installation, on-device `init_boot.img`/`boot.img` extraction from `payload.bin`, Pixel factory zips, and Samsung `AP_*.tar.md5` (`.lz4`), patched image verification, phone-to-phone USB-OTG Fastboot flashing (unlock, temp-boot, flash, stock restore, reboot), verified PC flash & unbrick script bundles, and post-root verification/backup.
- **Command panel** opens directly into an interactive **Codex CLI Terminal** supporting multi-turn Codex CLI conversation, inline `!shell` execution, and `/sh` full Bash PTY mode.
- Extension packs no longer require a manual store menu; compatible packs download and stay updated automatically inside the app after sign-in.
- **Global Community** now delivers a 1:1 GitHub Primer experience (Light/Dark themes) with global navigation, `/` search, repository header & green `Code` menu, file browser, language bar, GitHub Markdown, and Issue/PR timelines & unified diffs.

## v0.3.8 (Build 1098) — 2026-12-24

[Android ARM64 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1098)

- 语音对话支持语音识别和回复朗读，沿用当前对话的文字模型。
- 语音按钮会说明草稿、附件、任务模式或正在生成的回复对开启语音的影响。拒绝麦克风权限后可直接进入应用设置。
- 关闭 Wi-Fi 或切到移动数据时保留正在运行的本机助手和虚拟屏。权限页分别显示网络、系统无线调试与助手状态。助手退出后，已配对的设备在 Wi-Fi 和无线调试恢复时自动重连。服务启动慢时会逐步延长检查间隔，断网时暂停。
- 虚拟屏预览缺少首帧时自动重试。连续语音对话按当前会话逐轮朗读，回到输入框时不再沿用旧版界面脚本。
- 悬浮窗支持拖动吸边、键盘避让和小屏布局。收起后保留浮标，点「隐藏」则关闭。看屏提问失败可编辑重试，说「停止共享」可直接结束共享。
- 虚拟屏的返回和接管按钮固定在底栏。助手短暂失联时保留屏幕绑定并暂停输入，避免把操作发到别的屏幕。
- 切换模型或网络后忽略过期的状态查询。社区改进发布校验、同标签草稿恢复、版本比较、协作回复与聊天室重连。

The app transcribes speech into your current chat and reads replies aloud. A running local helper survives temporary network changes where Android permits. If the helper exits, reconnect Wi-Fi and enable Wireless debugging to resume with the saved pairing.

## v0.3.8 (Build 1097) — 2026-12-24

[Android ARM64 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1097) · [桌面布局与使用条件](docs/guides/desktop-on-android.zh-CN.md)

- 仅有一个有效模型时，对话、智能体、视觉、语音、生图和视频自动共用它。手动指定的分工优先。增加第二个模型时，未指定的专项保持空白，删回一个后恢复共用。服务商仍需支持对应能力。
- 修复长对话中只发“继续”也会超过大小限制的问题。发送前按实际字节数精简旧回执和截图，保留原会话、当前指令及成对的工具记录。
- 长回复支持持续报告进度，区分网络、授权、限流和额度错误。连接中断后不会自动重发执行状态不明的操作。
- 手机工作区每批最多 20 个文件，共 2 GiB。按分块确认写入进度，传输中短暂断线可继续。文件保存时核对字节数。
- 全球社区新增文件预览、代码行链接、文件历史、版本比较、Star、Fork、议题、合并请求和全球聊天室。聊天室新消息提醒默认关闭，其他通知设置保持不变。
- 实时语音与 Skydive 看屏分开。语音对话沿用当前会话，语音模型可单独选择。
- 侧栏新增桌面布局和命令面板，可浏览项目、使用终端和 Git、审查改动。玩机助手提供图解与设置入口。
- 扩展包空闲时按需更新。安装本版后，计费网络上达到 50 MiB 的更新默认先询问。
- 修复语音回复错位、连续转交消息丢失、重复长按及输入栏反复重排。

Long conversations now fit the outgoing request to the byte limit while preserving the original transcript. Active streams report progress. The client distinguishes authorization, billing and network failures without replaying ambiguous operations.

Voice conversations now use the current chat and a separate voice model setting. Skydive handles screen sharing. The sidebar opens a desktop layout with a command palette, file tree, terminal, Git and change review. Illustrated tips explain the controls.

Extension packs update when idle. Starting with this build, updates of 50 MiB or more on metered networks ask for confirmation by default. Fixes cover delayed voice replies, missed handoffs, repeated long presses and unnecessary changes to the input layout.

## v0.3.8 (Build 1094) — 2026-12-23

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1094)

- **同步官方 Codex CLI `0.180.0`（原 `0.177.4`）**：原生带来 `codex agents` 多会话指挥中心、`codex queue` 运行中排队追加指令、`codex doctor` 环境诊断以及分页会话历史管理，全面对齐最新前后端协议。
- **同步官方 Codex Desktop `26.1218`（原 `26.1103`）**：升级新版流式聊天渲染器与侧边栏工作台，完整落地 17 个设置分页（含钩子 Hooks、导入、设备存储、插件、电脑操控、浏览器、Worktrees / 环境 / Git、迷你界面与智能伙伴）与全局设置搜索。
- **手机端设置界面深度适配**：全新顶部单行导航（返回应用 + 搜索 + 全部设置展开）与横向分类条，彻底修复窄屏下的抽屉遮挡、标题栏图标重叠、竖线与通知页异常，退出设置一步干净回到对话页。
- **包体减重近 30 MiB，完整保留 1093 全部实时能力**：安装包由 589.8 MiB 缩减至 `560.2 MiB`，继续免 ChatGPT 官方登录畅享全模型实时语音、后台虚拟屏与语音一键转交 Codex 对话。
- Release tag: `v0.3.8-build.1094` · `Sol-Next-v0.3.8-build.1094-arm64.apk` (`587,398,718` bytes, SHA-256 `8b8d8cc119dcec5f0bc904d4bcc177a0091e8bd79317753437ac03c1a85225cf`) · 增量补丁 `351.7 MiB`（Build 1093 → 1094）

## v0.3.8 (Build 1093) — 2026-12-23

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1093)

- **实时看屏与实时语音全面跃升（免 ChatGPT 官方登录，全模型一致流畅）**：看屏操控和语音对话支持自配模型。彻底解决偶发语音中断、声画/操作节奏错位及打开应用后右下角悬浮虚拟屏未能即时显示结果的问题。
- **复杂场景更聪明、稳健安全**：全面提升真实应用里的开屏广告、遮罩弹窗、搜索交互、密集电商页与动态刷新列表的识别与决策成功率，减少无效重复操作，同时严守支付、密码与敏感系统授权确认护栏。
- **实时语音 ↔ Codex 对话无缝联动**：支持语音直接说「交给 Codex …」或轻点语音悬浮条新增的「转对话」按钮，将实时屏幕信息与任务要求一键带入 Codex 主对话继续深度分析或编程。
- **全模型继续提速、长时使用更凉爽（零妥协）**：进一步提升全系模型交互吞吐，显著降低长时间开启实时语音与后台虚拟屏的机身发热，同时 100% 保持满血精度、流畅预览与最高实时响应速度。
- Release tag: `v0.3.8-build.1093` · `Sol-Next-v0.3.8-build.1093-arm64.apk` (`618,458,487` bytes, SHA-256 `8e386b0fcf402d748f135cef7c577fb38fdfd46b1f318c4ac248d336c46f7e19`) · 增量补丁 `37.3 MiB`（Build 1086 → 1093 节省 93.7% 流量）

## v0.3.8 (Build 1086) — 2026-12-22

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1086)

- **免 ChatGPT 官方登录：全模型直享手机端 Skydive 级实时操控与实时语音**：可使用自配模型在后台虚拟屏看屏、语音指挥、打断任务和跨应用操作。新增独立后台虚拟手机桌面与流畅预览、精准点击与克制顺滑滑动、弹窗与敏感操作安全护栏及点击停止瞬间中止。
- **全模型响应与流式吞吐大幅提速**：深度优化全平台模型的首字响应与流式输出速度，多轮任务与实时交互更干脆跟手。
- **彻底解决 UI 卡顿，实时语音不拖慢手机**：全面消除滚动、输入与后台执行期间的卡顿掉帧，实时语音与虚拟屏运行轻盈省资源，不影响整机流畅度。
- Release tag: `v0.3.8-build.1086` · `Sol-Next-v0.3.8-build.1086-arm64.apk` (`612,355,234` bytes, SHA-256 `dcc4efdf777103b2e90f9a1ab7c48890efbfd51687d4085b91e5bdd74ee5e3d0`) · 增量补丁 `40.8 MiB`（节省 93.0% 流量）

## v0.3.8 (Build 1085) — 2026-12-21

- **全协议满血低延迟引擎**：全面升级 OpenAI Responses / Chat Completions（`stream_options`、`prompt_cache_key`、DeepSeek 64K 输出与 `reasoning_content` 续传）、Anthropic Messages（Claude 4/3.7 扩展思考与签名续传、3 断点 Prompt Caching、64K 流式输出、并行工具合并与多模态工具识图）、Google Gemini 原生协议（65K 输出、`thinkingConfig`、`thoughtSignature` 续传与并行 `functionResponse` 合并），新增零冗余探测 Auto-Detect 与全模型并行工具调用 / 1M 上下文解锁。
- **手机端极限网络通信栈**：新增按需硬件 Wi-Fi 低延迟锁（`WIFI_MODE_FULL_LOW_LATENCY`）、全局低延迟 `SocketFactory`（`TCP_NODELAY` / `SO_KEEPALIVE` / `IPTOS_LOWDELAY` QoS / 256 KiB 缓冲）与实测 RTT 边缘 IP 优选、60s 软刷新 IPv4 优先 DNS 缓存、HTTP/2 `25s` 主动 PING 保活及冷启动/切网后台无凭据 TLS 1.3 预热。
- **多端生态扩展**：新增原生 iOS（SwiftUI，提供预编译 ARM64 `.ipa`）与原生鸿蒙 NEXT（ArkTS Stage Model）客户端及内置安装包校验/安装器（iOS 和鸿蒙版本暂不支持虚拟屏任务）。
- Release tag: `v0.3.8-build.1085` · `Sol-Next-v0.3.8-build.1085-arm64.apk` (`605,231,649` bytes, SHA-256 `39e315c5c355317868d0a76e24238a6bc317ca2a98146f47df3f02ee5290d660`) · `CodexGo-v0.3.8-build.1085-iOS.ipa` (`338,699` bytes, SHA-256 `15e8ee81ef056d008135285f2622a1f8742f277cb75866ab43d300c02f190d38`)

## [0.3.8-build.1084] - 2026-12-20

### Fixed & Added
- **Universal `502 Bad Gateway` Stream-Drop Resilience Across Android OEMs & Mobile Networks**:
  - Hardened local inference transport (`MobileInferenceTransport`): IPv4-preferred dual-stack failover, automatic HTTP/2 → HTTP/1.1 downgrade + 10-minute host cache on early H2 preface resets / `GOAWAY` / `REFUSED_STREAM`, immediate 1-attempt `Proxy.NO_PROXY` bypass on dead system proxies, and synchronized connection-pool eviction across Wi-Fi ↔ 5G / VPN / DNS handoffs with stale-network `onLost` guard.
  - Hardened BYOK stream parsers (`ManagedResponsesStream`, `MobileProviderStream`): cleanly classifies upstream non-JSON/captive-portal HTML errors separately from transport drops, broadens third-party OpenAI-compatible `tool_calls` compatibility (OpenRouter, SiliconFlow, Ollama, Azure), and fixes Anthropic zero-arg `tool_use` blocks omitting `input`.
- **Official X User Group & Quiet Chat Home Community / Star Entry**:
  - Upgraded the in-app community modal to 3 channels (**X Group · QQ · RedNote**; auto-defaults to **X Group** on non-Chinese locales) with 1-tap join & link copy, and added Official X User Group + `@sqr5u4` + GitHub Star shortcuts to Contact Author.
  - Added a subtle, empty-home-only **Join community / Star on GitHub** pill bar beneath the Chat Home composer that auto-hides whenever you type, open a thread, open a drawer, or run a virtual-screen task.
- **OTA Delta & Bundled Source**:
  - `Sol-Next-v0.3.8-build.1084-arm64.apk` (`605,096,481` bytes, SHA-256 `1f8d946dd1899d583f5988f76c61663443923b64a6c05cd54c9f58e1f914c9b1`).
  - Binary delta `arm64-1083-1084.snd.gz` (`23.1 MiB`, 96.0% smaller) & `arm64-1082-1084.snd.gz` (`28.2 MiB`, 95.1% smaller) + chunk index `arm64-1084.sidx` (`1.6 MiB`).
  - Updated bundled `codex-go-source` archive and synced `PHONE_SKILL_SHA256` digest.

# Changelog

## v0.3.8 (Build 1083) — 2026-12-20

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1083)

codex go · Android ARM64 · Build 1083

- 极速增量更新：Build 1082 升级仅需下载 **28.1 MiB** 二进制补丁（`arm64-1082-1083.snd.gz`，省 **95.1%** 流量）；Build 1081 升级仅需 **39.0 MiB**（`arm64-1081-1083.snd.gz`，省 93.2%）；Build 1059–1069 通过 `arm64-1083.sidx` 分块增量升级，必要时自动回退完整包。
- 上来只引导自动化配置无线调试：首次启动权限页与设置页重构为单卡片 4 步进度条（`1.开发者 → 2.无线调试 → 3.配对连接 → 4.自动配权`），自动检测 Wi-Fi、开发者选项、无线调试开关与 Shizuku 状态，从系统设置返回自动推进下一步；按小米/澎湃、OPPO/一加、vivo/iQOO、华为/荣耀、三星等品牌提供精准指引，默认折叠手动权限明细，同步统一聊天页顶部引导横幅。
- 连上瞬间后台全自动配齐全部权限：无线调试配对成功、重连或 Shizuku 启动后，即使仍停留在系统设置页，后台也会立刻串行配齐无障碍（无损保留原有服务）、通知、麦克风、`WRITE_SECURE_SETTINGS`、忽略电池优化、受限设置放行、悬浮窗与安装更新授权。
- 多机型深度避坑修复：修复 Android 14–16 系统设置残余任务栈顶回「关于手机」的问题；第 3 步加入醒目「不要按返回」防踩坑提示并将完成通知停留延长至 30 秒；精准识别小米/红米「USB 调试（安全设置）」拦截并一键直达开发者选项；支持配对通知渠道关闭即时提示与分屏手动输码一键展开。
- 同步更新内置可自编译源码：随包更新 Build 1083 完整 `codex-go-source` 源码包。

In-app OTA updates Build 1082 with a **28.1 MiB** binary delta (`arm64-1082-1083.snd.gz`, 95.1% smaller), Build 1081 with **39.0 MiB** (`arm64-1081-1083.snd.gz`, 93.2% smaller), and Build 1059–1069 via `arm64-1083.sidx` chunk delta.

- Guided 4-step Wireless Debugging onboarding wizard (`1.Dev → 2.Wireless → 3.Pair → 4.Auto-All`) with brand-accurate paths, live status polling, and automatic step advancement.
- Instant background auto-configuration of Accessibility (non-destructive merge), notifications, microphone, `WRITE_SECURE_SETTINGS`, battery whitelist, restricted settings, overlay, and update-install permissions the moment Wireless Debugging or Shizuku connects.
- Hardened across Android 10–17 OEMs: clears stale Settings task stack between steps, anti-Back pairing callout & 30s completion notice, Xiaomi HyperOS Security Settings detection, and instant notification-channel / split-screen fallbacks.

## v0.3.8 (Build 1082) — 2026-12-20

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1082)

codex go · Android ARM64 · Build 1082

- 极速增量更新：Build 1081 升级仅需下载 **39.0 MiB** 二进制补丁（`arm64-1081-1082.snd.gz`，省 93% 流量）；Build 1059–1069 通过 `arm64-1082.sidx` 分块增量升级，必要时自动回退完整包。
- 任务执行中输入法随时可用：虚拟屏后台操作期间点击输入框可立即唤出软键盘并持续输入（3 秒宽限 + Android 10–17 主屏焦点自动恢复 + 避免打断 WebView 输入连接）。
- 单模型自动复用全部用途：仅配置 1 个模型且未单独指定分工时，自动覆盖对话、智能体、视觉、语音、生图、视频全部 6 项用途；新增第 2 个模型时不污染未手动指定的专项槽位。
- 接口协议全面自动识别：自定义模型、中转预设与旧版迁移统一默认「自动识别」，自动探测 OpenAI Responses / Chat Completions、Anthropic `/messages` 与 Gemini `/v1beta` 并在中转接口报错时无缝回退。
- 内置完整可自编译源码：APK 内置 `codex-go-source` 完整源码包并在安装/升级后自动同步至本地工作区与 `/sdcard/CodexGo/`，随附 `scripts/self-build-on-device.sh` 端侧自编译脚本。

In-app OTA updates Build 1081 with a **39.0 MiB** binary delta (`arm64-1081-1082.snd.gz`, 93% smaller) and updates Build 1059–1069 via `arm64-1082.sidx` chunk delta.

- IME input during active virtual-screen tasks across Android 10–17 without breaking WebView `ThreadedInputConnection`.
- Single configured model automatically covers all 6 roles without polluting specialist slots when additional models are added.
- Unified Auto protocol detection across OpenAI Responses / Chat Completions, Anthropic `/messages`, and Gemini `/v1beta`.
- Bundled self-editable & self-compilable Build 1082 source (`codex-go-source`) auto-synced on install/upgrade alongside `scripts/self-build-on-device.sh`.

## v0.3.8 (Build 1081) — 2026-12-19

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1081)

codex go · Android ARM64 · Build 1081

- 优先使用分块增量更新：已安装 1059–1069 正式版可通过 arm64-1081.sidx 仅下载变化片段，必要时自动回退完整包。
- Skydive 虚拟屏极速执行内核：单应用虚拟屏任务直达 Skydive 极速通道，消除首轮工具搜索延迟与状态锁死，自动附带 Set-of-Mark 视觉标注。
- 双引擎一键自动配齐权限：接入官方 Shizuku 桥接（免配对码秒启，支持移动网络），同时保留内置无线调试并新增 WRITE_SECURE_SETTINGS 自动自愈；按小米/OPPO/vivo/华为/三星分品牌 3 步引导，仅引导核心权限。
- 聊天页模型下拉热切换：自动列出所有已配置的自定义模型、CC-Switch 渠道与托管模型，切换无需重启会话。

In-app chunk-delta OTA updates existing 1059–1069 installs via arm64-1081.sidx, falling back to the full APK if needed.

- Skydive fast virtual-screen core eliminates first-turn tool-search overhead and state lockouts, with automatic Set-of-Mark visual overlays.
- Dual-engine 1-tap auto-setup adds official Shizuku support (zero pairing code, works on mobile data) alongside built-in wireless ADB with WRITE_SECURE_SETTINGS self-healing and brand-aware 3-step onboarding.
- Chat model picker now exposes every configured custom, CC-Switch and hosted model with instant zero-restart routing.

## v0.3.8 (Build 1069) — 2026-12-16

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1069)

- 优先使用补丁更新。从 1067 正式版升级，补丁约 8.3 MiB。补丁不可用时可下载完整安装包。
- 调整网页标签和虚拟屏总览的刷新方式，降低快速切换时的闪退风险。键盘弹出和收起时，减少网页组件的重复创建。
- 根据处理器核心数和设备发热情况调整并发。优先处理当前的文字识别请求，减少闲置虚拟屏对手机的唤醒。
- 虚拟屏断线后按需恢复。无法确认目标屏幕或用户身份时，暂停启动应用，避免误开到主屏。
- 在「我的 Dot」中查看活动、设置跟进提醒，或将选中的问答导出为文本。

The patch from public Build 1067 is about 8.3 MiB. A full download is available if needed.

- Updated tab and preview handling reduces crash risk during rapid switching and limits layout work as the keyboard moves.
- Background work adjusts to CPU core count and device temperature. Text recognition requests take priority over warmup. Idle virtual screens wake the device less often.
- Virtual screens reconnect on demand. App launches pause if the target screen or user profile cannot be confirmed.
- In My Dot, review activity, set reminders and export selected exchanges as text.

### 升级与使用 / Updating and using this build

直接覆盖安装即可，无需卸载或清空数据。可使用移动网络或 Wi-Fi 更新。若再次闪退，请记录手机型号、系统版本、发生时间和最后一步操作，反馈时请移除私人信息。

在侧边栏打开「我的 Dot」，点顶部的名字或头像查看「活动」「定时」和「自定义」。设置跟进提醒后，请确认时间并允许通知。提醒只发通知。导出的 TXT 是明文，请妥善保管。

Install over your existing app without uninstalling it or clearing data. Updates work over mobile data and Wi-Fi. If a crash recurs, include your phone model, Android version, time and last action in your report. Remove personal information first.

Open My Dot in the sidebar and tap the name or avatar for Activity, Scheduled and Customize. Confirm reminder times and allow notifications. Reminders send notifications only. Exported TXT files are plain text, so keep them private.

## v0.3.8 (Build 1067) — 2026-12-16

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1067)

- 虚拟屏任务中点麦克风，可以说“暂停”“继续”、询问进度或补充要求。交回控制后会先重新看屏。开启实时看屏时，所选虚拟屏画面和语音会发给你配置的实时模型。
- 减少虚拟屏异常退出后的资源残留。停止自动改动系统调试开关、后台进程上限和全局动画设置。
- 区分微信和微信分身。无法确认分身身份时暂停操作，避免误用主微信。
- 无线调试增加手动配对和单独重试连接。配对端口与连接端口分开填写。
- 优先使用补丁更新，从 1066 正式版升级约需 9.6 MiB。补丁不可用时可下载完整安装包。

Tap the microphone on a virtual screen to pause, resume or add instructions. Live screen sharing sends frames from the selected display and your voice to your configured realtime model. Voice features depend on your device and model.
The app releases resources after interrupted screen tasks and no longer changes system debugging switches, background process limits or global animations automatically. If the WeChat clone cannot be verified, the task pauses. Wireless debugging now has separate pairing and connection steps.
The patch from public Build 1066 is about 9.6 MiB. A full download is available as a fallback.

### 使用指南 / Getting started

1. 打开任务预览，点麦克风并选中目标屏，核对共享范围后点「开始语音」。说「汇报进度」「暂停」或「继续执行」。说「结束语音」可关麦并保留任务。手动接管后请在屏幕上点交回。
2. 未配置语音模型时，可以用手机自带的语音识别。要让模型实时看屏，在 CC Switch 的「语音」中选择支持语音转写和图片输入的 gpt-realtime 兼容服务。实时模型可能产生额外费用，请避免共享敏感内容。
3. 使用微信分身时请明确说「微信分身」。部分厂商未向系统提供可核实的分身标识。遇到暂停，请手动核对身份后再操作。
4. 无线调试主页的「IP 地址和端口」用于连接。首次配对要用「使用配对码配对设备」弹窗内的端口和 6 位码。已配对时可用主页端口点「使用现有配对重试连接」。配对码仅在本机输入。

Select a screen, tap the microphone and review the sharing prompt. Use the phone recognizer for voice commands or choose a compatible gpt-realtime service with transcription and image input under Voice in CC Switch. Live sessions may incur charges. Stop voice to leave the task running. Return control manually after taking over.
For wireless debugging, use the port shown in the pairing dialog with its six-digit code. Use the port on the main wireless debugging page to reconnect. Keep the code on your phone.

## v0.3.8 (Build 1066) — 2026-12-16

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1066)

- 把 Codex 搬进手机。Codex CLI 在手机本机运行，还能用虚拟屏执行跨应用任务。直接说出需求，codex go 会判断何时使用虚拟屏。
- 更换桌面图标，统一启动、登录和模型设置界面。所有新老账号登录后均可选择模型服务，也能继续使用自己的模型。体验额度仅显示状态。充值需要人工核账，不自动续费。
- 1064 正式版优先使用补丁更新，约 8.8 MiB。若补丁不可用，会回退到完整安装包。直接覆盖升级，无需卸载。
- 较早版本可从 dl.solnext.app/fast/ 获取更新助手。支持 Wi-Fi 和移动数据，使用移动数据可能产生流量费用。系统要求确认安装时请按提示操作。

Run Codex CLI on your Android phone. Tell codex go what you need and it can use virtual screens to work across apps. The new icon, sign-in and model settings bring the desktop experience to mobile.

All accounts can opt in to the model service or keep their own provider. Trial credit is shown as a status. Top-ups are manually verified and never renew automatically. Build 1064 prefers an 8.8 MiB patch. If needed, the app downloads the full APK. Install over the current app. Older versions can use the optional updater. Mobile data charges may apply.

## v0.3.8 (Build 1064) — 2026-12-16

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1064)

- 新名字、新图标，仍由 codex go 独立发行。保留原包名和签名，无需卸载。Codex CLI 直接运行在手机上，配合虚拟屏在应用里执行任务。模型服务可能需要联网。

- 从本版起优先使用补丁更新，只下载变化的部分。小改动可只需几 MB，跨版较大或补丁不可用时可能需要完整包。
- 旧版首次在应用内升级仍会下载完整包。想省流量，可先暂停旧版自动下载，在 dl.solnext.app/fast/ 选择「下载更新助手」。正式版 1062 的 ARM64 补丁约 35.8 MiB。
- 在「权限与连接」允许此来源安装应用。Android 12 及以上默认开启「空闲时自动安装」，熄屏且任务、通话、共享结束后尝试安装。系统要求确认时请点按安装。
- 支持推理强度的模型默认使用「高」，保留已保存的选择。
- 直接用自然语言说出需求，codex go 会自行判断调用cli或者虚拟屏。修复双屏任务只开出一块屏的问题，改进预览刷新与按键处理。
- 自动下载支持 Wi-Fi 和移动数据，可能产生流量费，可在「权限与连接」关闭。

codex go (formerly solnext) runs Codex CLI directly on your phone and works across apps using virtual screens. Published independently by Chongyang. Future updates prefer patches. Small changes may take only a few MB. Large changes or a fallback may need the full APK. Older versions download the full APK once in-app. To save data, pause that download and use the optional updater at dl.solnext.app/fast/. Android 12+ can install updates while idle with permission. Android may still ask for confirmation. Mobile data charges may apply. Reasoning defaults to High on supported models. Saved choices are kept. This release also improves dual-screen tasks, previews and key input.

## v0.3.8 (Build 1062) — 2026-12-16

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1062)

- 直接用自然语言说出需求，solnext 会自行判断是否需要调用虚拟屏。
- 优化应用启动和操作后的读屏时机。遇到断连、需要授权或手动接管时，更快显示原因。
- 改进密集文字和同名按钮识别，减少选错行。聊天右下角的虚拟屏预览会避开输入框和键盘。
- 支持经你确认的定期只读检查。任务中断或结果不明确时保留待核对状态，减少重复操作。
- 开启自动下载后，Wi-Fi 和移动数据均可下载，可能产生流量费。可在「权限与连接」关闭。安装时请在 Android 系统界面确认。

Just say what you need. solnext decides when to use a virtual screen. This update improves launch detection, screen reading after actions, matching on crowded pages, and previews around the keyboard. It reports interruptions sooner and supports scheduled read-only checks with your approval. Automatic downloads use Wi-Fi and mobile data. Data charges may apply. You can disable automatic downloads in Permissions & connections. Confirm installation in Android.

## v0.3.8 (Build 1059) — 2026-12-15

[Android 下载与校验 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.8-build.1059)

- 直接用自然语言说出需求，solnext 会自行判断是否需要调用虚拟屏。侧边栏可直接打开悬浮窗与共享、内置浏览器、AI 接打电话和模型设置。
- 修复部分手机浏览器地址栏无法操作和推理强度重启后恢复默认的问题。
- 正式版自动检查更新。开启自动下载后，Wi-Fi 和移动数据均可下载，可能产生流量费。可在「权限与连接」关闭自动下载。请在 Android 系统安装界面确认。
- 登录后按引导检查权限并配置模型。执行工具可在已授权范围内直接读写文件并运行命令，请只使用可信项目和插件。屏幕共享、接管和通话须另行授权。

Just say what you need. solnext decides when to use a virtual screen. The sidebar gives you access to screen sharing, the floating window, the browser, AI calls and model settings. Updates download over Wi-Fi and mobile data by default. Data charges may apply. Disable automatic downloads in Permissions & connections. Confirm installation when prompted. The new chat view may not show older conversations. Command tools can change files within granted permissions. Use trusted projects only.

## v0.3.7 (Build 1043) — 2026-12-14

[Android 发布页 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.7-build.1043) · [全球发布讨论 / Discussion #17](https://github.com/chongyangzhang92-hub/codex-go/discussions/17) · [使用指南](docs/guides/v037.md) · [English guide](docs/guides/v037-en.md)

### 中文
- **触控与视觉定位全面精校**：修复 Set-of-Mark 编号在紧密列表行向上错位问题，胶囊严格锚定框内四角并附外框 `0..999` 游标刻度尺；剔除 OCR 文本层与父容器伪遮挡，不再把安全点击挤出按钮边缘；高密页面优先保活搜索、关闭、客服与底栏按钮。
- **恢复超级 App 快速单通道 OCR 锁点**：永久关闭慢速高清 OCR，原生无障碍清晰页面保持 0ms OCR，在淘宝 / 去哪儿 / 高德 / WebView / Flutter 等混合页提供 `<=720p` 快速像素锁点，并修复相邻「搜索」按钮去重误吞。
- **根除执行期高频报错与误拦截**：排除自身悬浮窗与系统状态/导航/侧边栏误报 `target_occluded`；消除时钟/倒计时/轮播图跳动引发的 `stale_handle_blocked`；修复 `ACTION_CLICK` 双击抢跑、重型 App 假 `NO_CHANGE` 拉黑、`submitAfterType` 短路跳过回车、伪搜索框 250ms 超时以及国产 ROM 权限弹窗 `scope_blocked`。
- **全链路提速与报告必出**：恢复「对话 | 任务」一键切换与单屏默认执行（多屏并行按需显式开启）；取消每轮并发后台审阅争抢额度；历史旧屏表按轮次自动折叠降约 55% 输入 Token；常规步极速思考、规划/纠偏/终稿全深度思考；取消每点击同步视口轮询；补齐任务总结报告兜底与 `/recall` 归档。
- **升级后自动权限巡检与全渠道 OTA**：升级后自动引导完整权限巡检（含无障碍真实在线检测），保持原生 1:1 触控直出。通过 **1,307 项 Kotlin 单元测试（`sol-core` 680 + `app` 627）+ 9 项 Rust 2024 测试**，支持所有历史官方正式版直接覆盖升级，无需卸载。

### English
- **Precision Touch & Set-of-Mark Grounding**: Anchors SoM ID pills strictly inside each element's four corners with contrast halos and outer-margin `0..999` optical vernier ticks, eliminating dense-list off-by-one misattribution; excludes OCR text layers and enclosing parent wrappers from pseudo-occlusion so safe taps stay centered.
- **Fast Single-Pass `<=720p` OCR on Hybrid Super-Apps**: Permanently disables slow HD OCR. Clean native Accessibility views stay at 0ms OCR, while WebView/Flutter/hybrid super-apps receive fast `<=720p` pixel-locked `#id` labels with fixed adjacent-button deduplication.
- **Zero-False-Block Runtime Execution**: Filters Sol overlays and passive OS chrome out of `target_occluded`, stops clocks/countdowns/carousels from triggering `stale_handle_blocked`, and fixes `ACTION_CLICK` double-tap races, false `NO_CHANGE` blacklisting, Enter-key short-circuiting, fake search-bar 250ms timeouts, and OEM permission dialog `scope_blocked`.
- **Full-Pipeline Speed & Guaranteed Reports**: Restores explicit 1-tap Chat | Task switching and single-screen default execution (parallel virtual screens only on explicit request); disables concurrent mid-task LLM review contention; folds stale screen tables across epochs (~55% input token reduction); scales routine steps to fast reasoning while keeping planning/recovery/final reports at full reasoning; guarantees complete task report synthesis and `/recall` archival.
- **Post-Upgrade Permission Check & In-Place OTA**: Verified by **1,307 Kotlin unit tests (`sol-core` 680 + `app` 627) + 9 Rust 2024 tests**. Runs an automatic post-upgrade permission check (including live Accessibility liveness) and upgrades in place over every prior official build.

## v0.3.7 (Build 1036) — 2026-12-13

[Android 发布页 / Release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.7) · [使用指南](docs/guides/v037.md) · [English guide](docs/guides/v037-en.md)

### 中文

- **一句话交代手机任务。** 对话、语音和任务入口区分知识提问、执行指令、途中纠偏和另起任务。说“玩一把问道”会保留对局目标。
- **刷视频按内容翻页。** 修复“打开抖音，然后随机刷三条”等说法绕过正确执行路径的问题。手势从内容区竖向发出，核对新视频后计数，减少误拉侧栏。
- **搜索少绕路。** 可以利用目标应用已有的搜索入口，等待真正的结果页。输入与提交分别核对，加载较慢时不会反复输入、重复提交。
- **微信小游戏从当前页面接着做。** 优先使用已显示的最近使用入口或小程序搜索。保留游戏名称和次数，不把“打开微信”当成“玩完一局”。
- **几秒钟的操作窗口优先处理。** 识别明确倒计时，减少额外等待。决定回传后复核回合和目标，过期动作不补点，下一步重新看画面。
- **复杂触控保留完整轨迹。** 改进长按、拖动、摇杆和多指操作。支持的路径最多保留每指 1024 个锚点、12 秒时间线，按设备能力验证，保持指定的按住与停留时间。
- **重复读屏不再冒充进展。** 相同 OCR 内容不会反复刷新进度。纯文本模型取得的新快照及时进入执行状态，同页无新证据时检查现成控件和剩余目标。
- **长指令可以完整保留。** 改进粘贴、编辑和发送。长消息先显示预览，点“阅读全文”按块查看和复制，切换会话时草稿各自保留。
- **用成功经验熟悉应用。** 已核验的入口在本机加密保存。只有应用版本、布局和目标匹配且达到置信条件才复用，失败或换版后重新核对。
- **做过的任务可跨会话找回。** 输入 `/recall` 查看报告，也可问“昨天查的显卡多少钱”。保留时间、来源和核验状态，旧版未归属报告需在原会话确认认领，账号之间隔离。
- **插件工作台 `/hub`。** 预览 GitHub、清单、技能、MCP 和 OpenAPI 来源，核对权限后安装。可导入的 HTTP 工具支持 GET、POST、JSON-RPC，未适配项目列出所需条件。
- **与其他手机应用协作。** `/handoff` 把确认过的文字交给选定应用。可回传的结果先预览，再带回原对话草稿，普通分享会明确说明需要手动带回。
- **其他 AI 也能调用 Sol。** 外部接口增加 MCP 与 OpenAPI 能力描述，复用令牌认证和现有执行确认。开发者有离线插件 SDK、示例与 CI 模板。
- **升级后按权限做输入自适应。** 手指、系统触点和虚拟屏独立校准。虚拟屏在空白测试屏检查点按、路径和多指，只应用对照中确有改善的校正，其余保留原配置。
- **校准过程看得见。** 显示预期与实收触点、真实步骤、本步耗时和像素偏差。没有回执时保持空白，不推算精度。
- **用量和 Mac 协作。** 改进用量回执与未报告状态的显示，保留实际 Token、缓存和节省量口径。继续支持现有 Mac 镜像源码工作台，附连接方法。

Android 10 及以上。已有正式版请保存草稿、结束当前任务，再原地覆盖安装，无需卸载。多数手机选 ARM64，实际包体积与校验值以附件为准。独立 Beta 应用保留自己的数据。

验证包含单元测试、离线协议与模拟器检查。尚未完成所有真机、ROM、第三方 App、游戏、长期温升和多年持续任务的全量验证，不承诺所有操作 100% 成功。校准只应用实测对照中有改善的配置。

### 在 Mac 上用手机

现有 Sol Next Mirror 源码工作台继续可用。本次发布是 Android 0.3.7，没有承诺新的 Mac 安装包。

1. 准备 Apple 芯片 Mac、macOS 14 或以上与 Swift 6。[下载现有 Mac 工作台源码](https://github.com/chongyangzhang92-hub/codex-go/archive/refs/tags/v0.3.6.zip)，在项目根目录运行以下命令。

   ```sh
   cd mirror-macos
   ./script/build_and_run.sh --verify
   ```

2. 手机启用 USB 调试，接线后核对并允许这台 Mac。无线调试先配对，再使用无线调试主页的连接端口连接。
3. 选择手机，点「打开镜像」，用键鼠操作主屏。选择「并排观察」查看已运行的虚拟屏，也可以录制或核对前后两帧。独立观察窗口只读，接管任务需从手机或主屏镜像进入「多屏工作台」。

Mac 按源码和本地构建脚本提供，暂无新发布的 Apple 公证安装包。附件若包含 `sol-bridge`，它用于手机连接电脑命令行，与镜像工作台分别配置。

[Mac 完整使用方法](mirror-macos/README.md)

### English

- **Give phone instructions naturally.** Conversation, voice and task routing distinguish questions, device commands, corrections and additional work. A request to play a round keeps the game objective throughout execution.
- **Browse the next video deliberately.** Natural requests such as opening a short-video app and browsing three recommendations use a vertical gesture inside the content area. A newly observed video is checked before counting it, reducing accidental sidebar gestures.
- **Search with fewer detours.** Use the selected app's available search entry, wait for a real result page, and verify typing and submission separately. A slow page does not justify repeatedly submitting the same query.
- **Continue a mini-game from the current screen.** Reuse a visible recent mini-program or search within the mini-program category. Preserve the requested game and number of rounds. Opening the host app does not complete the game objective.
- **Prioritize short decision windows.** Explicit countdowns reduce extra review and waiting. Before a returned decision is executed, check the current phase and target. Expired decisions are discarded and the current screen is observed again.
- **Preserve complex gestures.** Holds, drags, joystick contact and multi-touch retain their intended timing and complete paths within the supported limits. The supported timeline allows up to 1024 anchors per finger and 12 seconds, subject to the device's actual input capabilities.
- **Count new evidence as progress.** Repeating the same OCR does not continually reset the progress counter. Fresh snapshots also update the execution state for text-only models. When a page yields no new evidence, inspect the available controls and unfinished goals.
- **Keep long instructions intact.** Improve pasting, editing and sending long text. Long messages use a compact preview and a lazily loaded full-text reader. Drafts remain associated with their own conversations.
- **Learn from verified entrances.** Successful app entrances are stored locally in the account's encrypted profile. Reuse requires a matching app version, layout, target and confidence level. Failures and version changes invalidate associations.
- **Recall work across conversations.** Open `/recall` or ask about a previous result. Stored reports preserve dates, sources and verification state across restarts. Older reports without an owner can be claimed from their original conversation after local confirmation. Accounts remain isolated.
- **Use the plugin workspace.** `/hub` previews GitHub sources, manifests, skills, MCP and OpenAPI documents. Review permissions before installing. Adapted HTTP tools support GET, POST and JSON-RPC. Unsupported dependencies remain visible in the preview.
- **Work with other phone apps.** `/handoff` passes reviewed text to the selected application. Supported returned results are previewed before entering the original conversation draft. Ordinary sharing explains when the result needs to be brought back manually.
- **Let another AI call Sol.** The external API adds MCP tools and an OpenAPI description using the existing token and execution checks. Developers also receive an offline, dependency-free Node plugin SDK with examples and a CI template.
- **Check input adaptation after an upgrade.** Available permissions determine which checks can run. Personal finger input, system-injected input and virtual displays use separate calibration. Virtual-display checks use a disposable empty display. Only corrections that improve measured comparison results are applied.
- **See calibration as it happens.** The panel displays expected and received samples, actual step progress, measured time for the current step, and pixel error. Missing receipts remain blank. It does not estimate an accuracy percentage.
- **Inspect usage and keep Mac collaboration.** Usage receipts and unknown values are handled more accurately, preserving the distinctions between tokens, cache reuse and measured reductions. The existing Mac mirror source workbench remains available with setup instructions below.

### Use the existing Mac mirror

The existing Sol Next Mirror source workbench remains available. Android 0.3.7 does not imply a new Mac installer.

1. Prepare an Apple silicon Mac with macOS 14+ and Swift 6. Download the existing mirror source, open the project root in Terminal and run `cd mirror-macos`, followed by `./script/build_and_run.sh --verify`.
2. Enable USB debugging, connect a data cable and authorize the Mac. For wireless debugging, pair first and then connect with the port on the main wireless debugging page.
3. Choose the phone and click **打开镜像** (Open mirror). Control the main display, watch or record virtual screens, and compare two frames. Independent virtual-screen viewers are read-only. Use **多屏工作台** on the phone or its mirrored main display to take over a task.

The mirror is supplied as source and a local build script. This release does not promise a newly Apple-notarized package. The separate `sol-bridge` tools connect a phone to a computer's command-line workspace.

[Full Mac guide](mirror-macos/README.en.md)


## v0.3.6 (Build 1035) — 2026-12-13

[Android 发布页 / Android release](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.6) · [SHA-256](SHA256SUMS.txt) · [User guide](docs/guides/v036-en.md) · [使用手册](docs/guides/v036.md) · [实测记录](docs/guides/v036-verification.md)

### 中文

- **提问和执行任务共用一个对话框。** 例如先说“去淘宝和京东查 5090”，再补一句“只看全新单卡，整机单列”。执行时也能查进度、用语音改条件或追加独立工作。输入 `/` 可以直接找常用工具。
- **个人助理集中到一个入口。** 点「＋ → 个人助理」或输入 `/assist`，可以使用 17 项工具。`/brief` 今日简报优先列出待核对、需跟进和正在执行的事项。授权后还能看到今天剩余和明天的日程，点卡片就能去处理。
- **手机画面可以放到 Mac 上。** Sol Next Mirror 支持键鼠操作 Android 主屏、多台手机分别开窗、虚拟屏并排观察和录制。先标记一帧，操作后再点「与现在核对」，可以看清前后变化并导出对照图。虚拟屏观察窗口只供查看和录制，要接手某一屏，请从手机或主屏镜像进入「多屏工作台」。
- **即圈即搜。** 点加号选「即圈即搜」，在图片预览点「圈搜」，或长按悬浮窗的「截屏」。在「搜索指令」里输入“右边那棵黄叶树”，点「重新定位」。可以点候选、画圈或拖框，检查矩形边角也在范围内，再点「搜索选区」。检索用文字线索，纯文本模型能读取选区证据，视觉模型可接收确认后的裁片。输入“仅本机”可跳过联网和模型请求。
- **一条消息可以带 1–6 张图片。** 逐张预览、裁切、实色遮盖和画箭头，确认后重新识别文字。可把不同店铺的截图放在一起核对型号、优惠和保修。你选的图片随提问显示，与模型生成的图片分开。
- **通话、语音和旅行翻译。** 在兼容的 Android 12 及以上手机上，配置电话权限和无线调试助手后，可接听来电、转写对方的话并查看译文。外出时可以输入文字、说话、拍菜单或选取路牌照片，再朗读译文。通话转写取决于系统能否提供对方音轨，本机听写和离线翻译需分别准备相应模型包。
- **会议、转录和笔记可以接着做。** 现场听写、导入已有音视频，或选择演示截图翻译。核对原文后点「提取摘要」，在本机摘出原句。点「送到笔记」带入原文、摘要和已有译文，整理后点「保存笔记」。复制要点到写作助手即可起草会后邮件或建议回复。
- **浏览、追问与触控阅读。** 浏览助手可以摘录、翻译和朗读网页。`/ask` 列出搜索来源，后续问题可以沿用同一组资料。触控助手支持屏幕取词与分段点读。在前台点「读取剪贴板」后，可在本机去重、脱敏，或让模型帮你摘要、拟回复和翻译。
- **相片、创作和声音处理。** 框选主体后可以移动或擦除，给人物、宠物照片试用卡通或油画效果。创意工作室支持草图转绘和文字生图，也能创作壁纸。音频消除器可先试听降噪结果，再保存 WAV，或给兼容视频保留画面并导出 MP4。社交编辑器能把图文、视频线索或实际使用体验整理成待审阅的草稿。
- **等回复的事可以持续跟进。** 在 `/followups` 记下联系人、事项和期限。超过 48 小时没登记答复或过期时会标出。收到回复后可以手动登记，或从值守记录选择候选，核对后再结案。`/duty` 能用最多 200 条本机样本对照新旧规则，提前发现回复变化、冲突和需转人工的情况。试跑不会发送消息。
- **多屏分工与悬浮窗控制。** 优化四屏预览、单屏放大、切换和收起后的恢复。建议并行时先展示分工，30 秒未选择默认单屏。`/screens` 查看多屏，`/status` 查询进度。悬浮窗可以看进度和待答数量，按屏补充要求、暂停、接管和交还。有一项需要登录或暂时没有结果时，其他独立项可继续，最后逐项核对，不必把整批重做。
- **复杂任务按依赖推进。** 用 `/plan` 拆解目标，`/steps` 审阅和调整步骤，已核验的前置结果才交给后续步骤。可从历史计划分支继续，也能撤回还未开始的请求。相同的普通问题可沿用本轮已选答案，修改要求后旧选择失效。登录、授权、外发、删除和付款保留确认。
- **点击、拖动与网页操作。** 操作前核对应用、屏幕、控件文字和周边线索。网页滚动后重新检查遮挡与实际落点。点击已受理但页面还没更新时先等回执，减少重复点击和无依据返回。支持分时五指曲线、缩放、旋转和指针落点提示。
- **文件导入与成果核对。** 在 `/results` 授权只读目录，按名称、路径或类型检索子文件夹，勾选后才复制。可以预览文档和表格、对比版本、恢复副本，核对票据与日历候选，导出 CSV 和来源报告。同一设备上的其他 Sol 账号也能看到导入的副本，移除目录授权不会删除副本。
- **用量直接显示在对话里。** 运行中看每秒收到的字节数，回执完整后可看平均输出 Token/s。点开可核对输入、输出、总量、缓存命中量和比例，以及按同一分词表核算的历史文本节省量和比例。缓存命中仍可能计费，与节省量分开计算。服务未上报的数据不当作零。
- **引擎和稳定性。** 内置 Codex CLI 更新到 0.177.4，ONNX Runtime 更新到 1.32.0。优化本机视觉识别的任务调度与取消，减少重复处理。手动接管宠物目标后，旧的后台结果不能覆盖刚勾选的步骤。配对电脑后可用 `/review` 分段审阅文件变更。

### 在 Mac 上用手机

1. 准备 Apple 芯片 Mac、macOS 14 或更新版本与 Swift 6。把仓库源码下载并解压，在终端进入 `mirror-macos`，运行 `./script/build_and_run.sh --verify`。第一次构建会下载并校验镜像引擎。
2. 用 USB 数据线连接，打开手机上的 USB 调试，核对并授权这台 Mac。无线连接需要在同一可信网络下先输配对地址、端口和配对码，再用无线调试主页显示的连接端口连接。
3. 左栏选手机，点「打开镜像」，用键鼠操作手机主屏。选「并排观察」查看已运行的虚拟屏，也可以单独录制。观察窗口只读。要接管某一屏，请在手机或主屏镜像里进入「多屏工作台」。

[Mac 镜像详细步骤与排错](mirror-macos/README.md) · [构建脚本](mirror-macos/script/build_and_run.sh)

Mac 镜像只提供源码和本机构建脚本，暂无 Apple 公证安装包。`sol-bridge` 是另一款可选命令行工具，用于从手机连接电脑。

已有正式版请先保存草稿、结束正在进行的工作，再原地覆盖安装，无需卸载。多数手机选 ARM64，通用包也包含 x86_64。Beta 测试版单独保留自己的数据。部分工具需要权限、语言包、服务账号或兼容的模型。

### English

- **Ask, act and change direction in one conversation.** Start a price check across two apps, ask how far it has got, then narrow the search to new cards with a warranty. Add instructions by voice or text. Type `/` for shortcuts.
- **Find 17 tools under ＋ → Personal assistant or `/assist`.** Open `/brief` to review reminders, pending replies and work in progress. With calendar access, include the rest of today and tomorrow. Tap a card to act on it.
- **Use your Android phone from a Mac.** Sol Next Mirror lets you control the main screen with a mouse and keyboard, view multiple phones in separate windows, watch or record virtual displays and compare before-and-after frames.
- **Select what to look up.** Use `/circle`, open a photo preview or long-press 截屏 on the floating panel. Type a description, tap 重新定位, check the suggested rectangle or draw your own, then tap 搜索选区. Search uses text clues. Text models can use local observations and vision models can receive the approved crop. Ask for local-only processing to skip external lookup and model requests.
- **Compare one to six images in a single turn.** Preview, crop, cover private details and add arrows. Sol extracts text again after you apply an edit. Your attachments stay with the question, separate from generated images.
- **Follow calls and translate on the go.** On compatible Android 12+ phones, set up phone permissions and the wireless debugging assistant to answer calls and follow a transcript and translation. Type, speak, photograph a menu or choose an image, then listen to the translation. Call audio access varies by device. Local transcription and offline translation use separate downloads.
- **Turn a meeting into notes.** Dictate live, import audio or video, or translate a slide from a screenshot. Review the text, extract the main points and send them to Notes for editing, formatting and saving. Save the note and copy the relevant passage into the writing assistant to draft a follow-up message.
- **Read, listen and follow sources.** Summarise or translate a web page, hear it read aloud and use `/ask` for follow-up questions against the same sources. Read selected screen passages or request editing suggestions for clipboard text while the app is in front.
- **Edit media on the phone.** Move or erase a subject, try cartoon and oil-paint effects, draw a sketch or create a wallpaper. Use a configured provider for image generation. Preview noise reduction before exporting WAV or a compatible MP4 with its video track. Draft a social post or review from media and your own experience.
- **Track replies and test inbox rules.** `/followups` highlights overdue items and items without a recorded reply after 48 hours. Review a reply before closing the item. In `/duty`, compare two sets of rules on up to 200 local samples to find changed replies, conflicts and handoffs. Testing sends nothing.
- **Manage work across screens.** Review the proposed split before starting. Sol defaults to one screen after 30 seconds. Use `/screens` to switch between up to four previews on compatible devices and `/status` to check progress. Use the floating panel to answer questions, pause a task or take over one screen. Independent steps can continue while another needs attention. Review partial results and retry eligible unfinished checks.
- **Review dependencies before acting.** Use `/plan` and `/steps` to revise the sequence and pass verified results to the steps that depend on them. Branch from an earlier plan or withdraw queued work. Sol can reuse an ordinary choice in the same task until you change the instructions. Sensitive actions still require review.
- **Check the target and the outcome.** Sol checks the app, display and surrounding labels, tests for overlays after scrolling a web page and waits for a receipt when an action is pending. Timed paths support up to five fingers, zoom, rotation and pointer feedback.
- **Review files and receipts.** Grant read access to a folder in `/results`, search subfolders and import only selected files. Compare versions, restore copies, reconcile receipt dates with calendar entries and export a CSV with sources. Imported copies are shared locally across Sol accounts and survive removal of the folder grant.
- **See usage during a task.** Inspect streaming bytes per second, average output tokens per second after complete receipts, reported input and output, cache reuse, and measured reductions in history text. Cache hits may be billed. Missing values remain unknown.
- **Under the hood.** Codex CLI 0.177.4 and ONNX Runtime 1.32.0 are bundled. Local vision work is scheduled and cancelled more carefully. A late background reply cannot undo a checklist step you completed manually. Review file changes from a paired computer with `/review`.

### Connect from a Mac

1. Use an Apple silicon Mac with macOS 14 or later and Swift 6. Download the source, open `mirror-macos` in Terminal and run `./script/build_and_run.sh --verify`. The first build downloads and verifies the mirror engine.
2. Enable USB debugging on Android, connect a data cable and authorize this Mac. For wireless debugging on a trusted network, use the pairing address and six-digit code first, then the connection port on the main wireless debugging page.
3. Choose your phone and click **打开镜像** (Open mirror). Control the main display with the keyboard and mouse. Choose **并排观察** to watch virtual displays side by side. To take over a task, use the multi-screen workspace on the phone or its mirrored main display.

[Mac setup and troubleshooting](mirror-macos/README.en.md) · [Build script](mirror-macos/script/build_and_run.sh)

The Mac mirror is distributed as source with a local build script. There is no Apple-notarized installer. The separate `sol-bridge` command-line tools connect in the other direction, from your phone to a computer.

Save drafts and finish active tasks, then install over your previous public build. Choose ARM64 for most phones or Universal for ARM64 and x86_64. The Beta app stores data separately. Some tools need permissions, downloaded language packs, an account or a compatible provider.

## v0.3.5 (Build 1026) — 2026-12-13

- 巴黎蓝调新界面，重做首页、登录引导、侧栏、设置、输入区和悬浮窗。从首页进入工作区，集中打开任务规划、执行与教学、虚拟屏、自动化、成果中心和电脑工作台。可以搜索工具、置顶会话和按项目整理对话。
- Sol Next 支持规划、对话、逐行审核和复用流程。底层集成 Codex CLI 0.173.0。官方目录收录 65 项，按需准备选中插件。部分扩展需要单独登录、外部程序、Git 或电脑环境。
- 沿用常用模型设置。补充本机空间关系、连续画面和图像语义线索。视觉推断不单独作为操作完成的凭据。
- 消息值守默认关闭。可在本机试跑规则，选定会话后准备草稿。需要明确确认才能开启 30 分钟模板自动回复。模型建议稿需要人工确认。
- Sol Next 的自有源代码从本版起按 Apache-2.0 开源。第三方组件遵循各自许可。
- Sol 建议多屏时会先说明原因、屏数和分工。可以单屏依次做、多屏并行或取消。30 秒未选择时使用单屏。普通队列可在执行中切回单屏。
- 一项遇到问题时，其他独立项继续。任务中心区分已核验和待处理的结果，支持补做符合条件的独立查询。悬浮窗可以按屏补充指令、接管、交还或结束，并分别回复多个问题。
- 在首页打开任务中心，管理限期记忆、提醒与待办，粘贴通知并确认改期。可逐站修改行程，沿用同一会话近期仍有效的查询结果。
- 成果中心支持文件快照、来源备注、校验和恢复副本。支持图片和 PDF 前三页的本地票据 OCR、纠错、去重、日历候选匹配、CSV 与来源报告。内置浏览器可保存正文摘录和首张可见表格，用户确认公开页面后可批量对比最多 6 个标签页，也可逐个收集最多 12 页。
- 内置 12 个技能模板。可用“教你一个流程”编写有参数的步骤，修改未执行步骤时保留已核验结果。拖入悬浮窗的文字或可读取图片先进入草稿。双击悬浮球改为语音，支持避让键盘与前台焦点。
- 增加事件待办、技能运行条件检查、电脑交接记录和手动触控体检。修复后台服务连续启停时可能崩溃的问题。页面加载较慢或控件失效时会重新核对，减少重复操作。

实际结果取决于设备、权限、应用状态和模型配置。部分新增界面及指令目前以中文为主。系统可能要求确认安装。

### English

- The redesigned home, sign-in, navigation and composer share a new light and dark palette. Open the workspace from home for planning, step-by-step workflows, virtual screens, automations, files and the paired desktop. Search tools and organize conversations into projects.
- Includes Codex CLI 0.173.0, a catalog of 65 entries, the existing model settings and local visual cues. Some plugins require accounts, Git, a desktop or additional software.
- Test reply rules locally. Inbox duty is off by default. Template replies require an explicit, time-limited opt-in. Model suggestions stay in drafts until reviewed.
- Sol Next project code is now available under Apache-2.0. Third-party software retains its licenses.
- Sol explains the proposed screen assignments before starting. Choose one screen, opt into parallel work or cancel. No reply in 30 seconds defaults to one screen.
- Independent steps continue when one step is blocked. Review individual results, retry eligible unfinished queries, and control individual screens from the floating panel.
- Task Center adds scoped memories, reminders, notification review and itinerary date comparisons. Some new screens and commands are currently in Chinese.
- Use 12 built-in skill templates, editable steps and local OCR for images or the first three pages of each PDF. Check amounts, correct duplicates and export reviewed expenses with a source report.
- Compare public tabs, match receipts to calendar dates, export tables and excerpts, review file versions, track a desktop handoff or measure manual tap accuracy. Drag text or a readable image to the floating panel for review. Double-tap the companion for voice input.

## v0.3.4 (Build 1024) — 2026-12-13

本次更新围绕复杂任务完整性与执行期间的交互。

- 多应用计划保留步骤顺序、往返、过夜和指定 App 等要求。
- 某一步需要你回复时，无依赖的步骤可以继续。回答回到对应任务。
- 改进长任务中断恢复，区分已经完成与仍待处理的工作。
- 支持日程简报与偏好记录，减少重复说明。
- 改进游戏画面变化下的输入处理、多虚拟屏协作和人工接管。

实际结果取决于设备、应用、权限及模型配置。本版不承诺任意任务全部成功或连续多年游戏运行。

### English

This update focuses on completing longer tasks and keeping your instructions together.

- Multi-app plans retain ordered steps, return journeys, overnight stays and the apps you specify.
- When a step needs your reply, independent steps can continue. Your answer returns to the relevant task.
- Long-running tasks improve recovery after interruption and keep completed work separate from unfinished work.
- Daily briefings and saved preferences help with recurring requests.
- Game input and multiple virtual screens improve handling of changing frames and manual takeover.

Available results depend on the device, app, permissions and configured model. This release does not claim universal task completion or years of uninterrupted gameplay.


## v0.3.3 (Build 1014) — 2026-12-04

- **正式全球域名上线 (`solnext.app`)**：启用全球 8 语言官网（`https://solnext.app`）、云端接口（`https://api.solnext.app`）与高速下载镜像（`https://dl.solnext.app`），老地址继续永久兼容。
- **国际邮箱验证码登录**：新增全球 6 位邮箱验证码免密登录（支持中 / 英 / 日 / 阿拉伯语 RTL 邮件模板）与无密码账号自助注销。
- **一键 QR 分享海报**：闪念应用、开源插件广场与全球广场一键生成 `1080×1350` 高清二维码分享海报。
- **全球多国支付钱包确认保护**：新增日 / 欧美 / 东南亚 / 印度 / 中东主流支付钱包确认保护，日常浏览零误报。
- **多虚拟屏并发多任务稳定性全面升级**：大幅降低多虚拟屏同时运行时的内存占用与并发渲染冲突，彻底解决多虚拟屏并发多任务偶发闪退问题。
- **多渠道全球分发包**：支持 Obtainium 一键订阅更新、F-Droid/IzzyOnDroid 配置、8 语言商店元数据与双语隐私政策页。

## v0.3.2 (Build 1013) — 2026-12-04

- **144Hz 极速操控与独立虚拟屏直通渲染**：支持最高 144Hz 极速触控响应与高帧率独立虚拟屏实时同屏预览，多屏并行操作、滑屏切换与跨应用执行丝滑跟手，同时支持超低功耗静默待机。
- **200 步超长程预判任务规划**：支持提前规划并预判后续多达 200 步的复杂任务链路，自动拆解步骤依赖、批量连续推进，遇到页面变化可即时局部重规划。
- **持续自我进化引擎（RSI 引擎）**：支持从真实执行轨迹中离线复盘、自动提炼高频操作策略与避错经验并持续固化可靠技能，让常用 App 越用越快、越用越稳。
- **“仅付款询问用户”36 国语言全局智能门控**：支持 36 国语言全场景精准识别付款、转账与结账节点——日常任务全程自动无打扰完成，仅在涉及真实资金付款前弹窗确认；遇到验证码时自动暂停交由人工完成。
- **全新 Rust 原生云端服务与跨平台桌面加密桥接（`sol-bridge`）**：新增 macOS 与 Linux 单文件零依赖桌面桥接程序，通过 `solbridge://v2` 端到端加密配对，随时在手机上安全远程操控电脑代码仓库、终端命令与开发工作流。
- **全界面 36 国语言与端侧算力自检**：完整覆盖抽屉导航、多虚拟屏控制墙、设置中心、深浅色主题与阿拉伯语 RTL 镜像排版；新增端侧算力自检面板，实时查看本机 ARM64 向量指令集与 Vulkan GPU 加速管线。

## v0.3.1 (Build 1012) — 2026-12-04

- **Interactive 3D Roaming Pet & Live Task Phone-Operating Animation**: Full-stage 3D living pet roaming freely across the main screen (playing soccer, dancing, coding on a holographic mini laptop, napping, drag-and-throw physics, long-press action dock) plus automatic phone-operating animation during live tasks.
- **Model Hub Upgrade**: Authentic vector brand logos for all major providers, 1-tap connectivity + multi-vendor live balance probe, and Hybrid Subscription + API Co-Routing (*Subscription First + API Fallback*, *Smart Split*, *API First + Subscription Fallback*).
- **Zero-Blindspot 36-Language UI & Full-Power Multilingual Capability**: Instant full-app localization across 36 languages while keeping 100% full reasoning, multi-screen parallelism, voice, and multi-script OCR power in every language.
- **Open-Source Plugin Ecosystem, Global Square & Bump-to-Friend**: Open-source Plugin Plaza (`sol-plugin.json` v1 SDK, 1-tap install & developer submit) + mature X-style Global Square + phone-to-phone NFC / BLE Nearby / QR Bump-to-Friend.
- **Efficiency & Privacy Toolbox**: 1-tap AI chat history migration from mainstream AI apps, local `127.0.0.1` transparent token consumption auditor, and all-app privacy & 30+ tracker SDK monitor.
- **Built-in Official OAuth Services & Cross-Page Settings Search**: Guided official OAuth 2.1 integration (Notion, Sentry, GitHub, Cloudflare Workers AI, Linear, Figma, Supabase, Vercel, Stripe, Groq, Slack) and instant Settings Search with scroll & highlight.
- **Core Stability**: True 4-screen simultaneous execution, Display-0 IME isolation, OEM real-time voice fixes, and multi-mirror Wi-Fi / 4G / 5G OTA updates.


## v0.3.1 (Latest Build)

- **修复 GKD 规则导入后不生效的问题**：导入各类 GKD 订阅规则或自定义规则后即可正常生效，帮你稳定自动跳过应用开屏广告与弹窗，打开手机更清爽省心。
- **新增 GKD 规则自动更新**：已导入的 GKD 订阅规则会自动在后台保持最新，无需反复手动删除重导，广告跳过效果持续跟上应用更新，也可随时一键检查更新或自由开关。

### English
- **Fixed Imported GKD Rules Not Taking Effect**: Imported GKD subscriptions and custom rules now work reliably right after import, automatically skipping splash ads and intrusive pop-ups across your apps.
- **Automatic GKD Rule Updates**: Subscribed GKD rules now stay up to date automatically in the background—no need to manually re-import lists again—with a simple toggle and one-tap manual check whenever you want.

---

## v0.3.1 (2026-12-03)

## 新增功能与实用价值（中文）

- **会玩游戏，更能玩得好**：不仅能帮你打开游戏，更能看懂当前局势、主动推进任务、躲避危险、配合走位与操作，主流手游和小游戏都能更稳地托管；充值入口依然全程锁定防误触。
- **随时人机无缝轮流接管**：后台做任务或玩游戏时，你随时可以亲自点两下（如过验证、挑商品或打关键操作），松手交回后 Sol 会接着你的进度继续完成，无需重头来过。
- **内置顺滑浏览器 + 电脑版/手机版一键切换**：在软件内即可流畅浏览网页、查资料、填表格，需要完整电脑页面时一键切换电脑版视图，并支持随时与助手轮流操作同一网页。
- **普通对话直接做软件、生图生视频，还能顺手指挥后台任务**：聊天时即可制作实用小软件、调用你配置的生图与生视频模型直接出图出片，还能一边聊一边查看、调整、暂停或新开后台任务，互不打扰、更快更顺手；做软件支持单独指定模型，未指定时会先征求你同意后再自动选用列表中能力最强的模型。
- **影音中心全面升级（视频播放 + 画质自适应 + 影院音质 + 磁力种子）**：
  - 彻底修复视频播放，手机本地视频、在线视频与生成的视频都能顺滑播放，支持全屏与倍速；
  - 新增视频画质自适应增强（自适应、影院、锐亮、护眼），让不同清晰度的视频观感都更清晰舒适；
  - 所有音乐（包含你上传导入的本地音乐）与视频均支持杜比空间音效、高解析音质与精强母带优化，并会根据你的手机扬声器、耳机或车载音响自动调整声音，让每一首歌和每一段视频都更好听；
  - 新增磁力种子中心，支持搜索公开磁力资源、解析磁力链接与本地种子文件、查看种子内文件列表、一键复制或唤起手机下载工具，支持直接播放的资源还能一键在线看/听。
- **百度 CarLife+ 等国内主流车机全自动连接与车载语音呼唤**：上车连接车载蓝牙或数据线后自动识别并连接百度 CarLife+、HiCar、CarWith、Car+、Jovi InCar、亿连等主流车机投屏，并支持直接通过车机语音助手呼唤 Sol 帮你导航、查信息、发消息或放音乐。
- **外部软件一键联动**：支持手机或电脑上的其他软件、快捷指令或语音工具直接把任务交给 Sol 执行，开关简单、配置方便。
- **一键接入火山引擎 Coding Plan 与 Agent Plan**：新增火山方舟两大套餐快捷配置入口，填入对应套餐密钥即可直接使用。
- **首页新版本自动弹窗提醒与全面细节打磨**：有新版本时首页温和弹窗提醒一键升级；多屏并行更流畅、规则订阅导入更省心、多语言体验更完整，全面适配 Android 10–17。

---

## What's New & How It Helps You (English)

- **Smarter Gameplay That Plays Well**: Understands objectives, avoids hazards, and plays smoothly across mini-games and full mobile titles while keeping top-up and payment doors locked.
- **Seamless Human-and-Assistant Takeover**: Step in anytime to handle a check or tricky move, then hand control right back—Sol continues from your progress without restarting.
- **Smooth Built-In Browser with Desktop/Mobile Toggle**: Browse, research, and fill out web pages smoothly in-app, switch between mobile and desktop layouts in one tap, and share page control seamlessly.
- **Create Apps, Images & Videos in Chat + Live Task Coordination**: Build handy mini-apps, generate images and videos with your configured models, and check, steer, pause, or launch background tasks right from chat without interrupting running work. Includes a dedicated app-building model selector with clear user confirmation before auto-selecting your strongest model.
- **Upgraded Media Center (Video + Adaptive Picture + Spatial Sound + Magnet Hub)**:
  - Smooth local and online video playback with fullscreen and playback speed controls;
  - Adaptive picture enhancement (Adaptive, Cinema, Vivid, Eye-Comfort) for clearer, more enjoyable viewing;
  - Spatial surround sound, high-fidelity clarity, and adaptive mastering automatically tuned to your phone speaker, headphones, or car stereo across all music (including every uploaded song) and videos;
  - Built-in Magnet & Torrent Hub to search open magnet resources, inspect magnet links and local torrent files, browse file lists, copy or open in your downloader app, or stream directly playable items.
- **Automatic Car-Link Projection & Car Voice Control**: Automatically recognizes and connects to Baidu CarLife+ and major car-link systems when you get in the car, and responds directly to your car voice assistant.
- **Easy External App Triggering**: Let other mobile or desktop apps and voice shortcuts send tasks straight to Sol with a simple one-tap switch.
- **One-Tap Volcengine Coding Plan & Agent Plan Presets**: Quick presets ready for both plans.
- **Home-Screen Update Popup & Everyday Polish**: Gentle update reminder on the home screen, smoother multi-screen multitasking, improved rule imports, fuller multilingual support, and broad Android 10–17 compatibility.

---

## v0.3.0

这次更新让 Sol Next 不只能帮你办日常杂事，更能陪你玩任何手游、同时在后台帮你多线干活，而且主屏完全不耽误你正常用手机。

- **任何手游都能帮你玩，还能一起玩**：不再挑游戏，横屏、竖屏或刚出的新游戏都能直接上手。放大画中画就能左手按着摇杆、右手同时放技能，想自己操作随时接手，累了再交回给 Sol 继续玩；玩游戏期间自动拦住充值入口，不用担心误充。
- **后台最多同时跑 4 件事，主屏照常使用**：新增多虚拟屏并行，最多可以同时在后台打开 4 个独立画面各自干活——一边帮你比价、查资料、整理待办，一边还能挂着游戏，你在主屏照常刷视频、聊天、打字，互不抢屏、不打断打字。
- **跨应用办事更快、更稳、更少打扰**：说一句话就能自动跨多个软件查信息、填内容、保存结果，遇到广告或弹窗会自动处理，做完还会帮你检查有没有真正办妥。平时干活不再频繁弹窗要你点头，只有真正涉及付款、转账、结账时才会停下来让你滑动确认。
- **新增闪应用工坊，一句话做自己的小工具**：想要专注计时器、记账本、背单词卡片或小游戏，用大白话说一遍就能立刻生成，离线就能用，还能固定到手机桌面。
- **语音指挥、AI 电话、消息遥控和办公更顺手**：可以边看后台画面边开口改指令；支持 AI 帮接陌生来电或代打电话；新增微信、飞书、Telegram、WhatsApp 远程发消息指挥手机并回传结果；支持车机投屏导航、本机直接改 Word / Excel / PPT 和连接电脑传文件继续干活。
- **支持 36 种语言与免费体验额度**：界面支持 36 种语言随时搜索切换；新增独立计费的 `¥5.00` 公益体验额度，装好就能直接体验，也可以随时换成你自己的模型账号。全球 16 岁以下困境儿童、教师与学生可联系 [项目维护者](https://solnext.app/creator.html) 申请公益算力资助。
- **新机适配与一键升级**：支持最新安卓手机，已安装 v0.2.0 的用户在 App 内「设置 → 检查更新」即可直接升级，聊天记录与设置完整保留。

[ARM64 安装包（82.3 MB）](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.0/Sol-Next-v0.3.0-arm64.apk) · [通用安装包（142.9 MB）](https://github.com/chongyangzhang92-hub/codex-go/releases/download/v0.3.0/Sol-Next-v0.3.0-universal.apk) · [v0.3.0 发布页](https://github.com/chongyangzhang92-hub/codex-go/releases/tag/v0.3.0)

## v0.2.0

- 新增本地无损音乐播放、离线语音识别与朗读、离线地图、离线二维码、本地办公文档编辑、车机互联以及 54 项日常离线小工具。

## v0.1.0-beta

- 首个公开测试版本，支持跨应用自动办事与后台虚拟屏。
