// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

internal enum class TipsSection(val zh: String, val en: String) {
    FIRST("入门", "Basics"), SCREEN("虚拟屏", "Screens"), VOICE("语音", "Voice"),
    SETUP("设置", "Setup"), MORE("探索", "Explore"),
}

internal enum class TipsAction(val route: String, val zh: String, val en: String) {
    CHAT("chat", "回到对话", "Go to chat"),
    CONNECT("permissions", "查看连接向导", "Open connection guide"),
    SYSTEM("system", "打开 Root 助手", "Open Root assistant"),
    TALK("voice", "配置对话语音", "Voice settings"),
    LIVE("skydive", "查看看屏连接", "Check screen connection"),
    MODELS("models", "打开模型设置", "Open model settings"),
    COMMUNITY("globe", "打开全球社区", "Open global community"),
}

internal data class TipsArticle(
    val id: String,
    val section: TipsSection,
    val action: TipsAction,
    val title: String,
    val summary: String,
    val steps: List<String>,
    val example: String,
    val keywords: String = "",
    val highlight: Boolean = false,
) {
    private val index = (listOf(title, summary, example, keywords, section.zh, section.en) + steps).joinToString(" ")
    fun matches(words: List<String>) = words.all { index.contains(it, ignoreCase = true) }
}

internal fun filterMobileTips(
    articles: List<TipsArticle>, query: String, category: String, saved: Set<String>, read: Set<String>,
): List<TipsArticle> {
    val words = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    return articles.filter { article ->
        val selected = when (category) {
            "all" -> true
            "new" -> article.highlight
            "saved" -> article.id in saved
            "unread" -> article.id !in read
            else -> category == article.section.name
        }
        selected && article.matches(words)
    }
}

internal fun mobileTipsShouldOpen(
    owner: String, eligible: Boolean, openedThisBuild: Boolean, manual: Boolean,
) = owner.isNotBlank() && (manual || (eligible && !openedThisBuild))

internal fun mobileTipsShownKey(owner: String, build: Int) = "$owner.shown.$build"

internal fun mobileTipsCatalog(english: Boolean): List<TipsArticle> {
    fun t(zh: String, en: String) = if (english) en else zh
    return listOf(
        TipsArticle("chat", TipsSection.FIRST, TipsAction.CHAT,
            t("从一句话开始", "Start with one request"),
            t("写清目标、材料和交付形式，先试一个小任务。", "Describe the goal, the material and the result you need."),
            listOf(
                t("在对话框粘贴一段笔记。涉及隐私的姓名或联系方式可以先删掉。", "Paste a short note into chat. Remove any private names or contact details first."),
                t("说清楚想得到什么。需要限制篇幅、语气或格式时，一起告诉 Codex。", "Tell Codex what to produce. Include any length, tone or formatting constraints."),
                t("检查回答。在同一对话补充修改要求，无需重发材料。", "Review the answer and ask for changes in the same chat without resending the note."),
            ),
            t("明天下午三点讨论设计稿，周五前交初稿。请整理成两条待办，保留时间，不要添加人名。", "We review the design at 3 PM tomorrow. The draft is due Friday. Make two to-dos, keeping the times and leaving out names."),
            "chat prompt 新手 对话"),
        TipsArticle("task", TipsSection.FIRST, TipsAction.CHAT,
            t("让手机在虚拟屏上办事", "Run a task on a virtual screen"),
            t("需要操作手机应用时，切换到虚拟屏任务。", "Use a separate screen when a task needs a phone app."),
            listOf(
                t("先在「权限与连接」检查虚拟屏连接。回到输入框，选择「虚拟屏任务」。", "Check the connection in Permissions & connections. Return to the composer and choose Virtual screen task."),
                t("确认屏幕编号和目标应用。输入文字指令，说明在哪一步停下，再发送。附件请在普通对话中使用。", "Check the screen number and app. Send a text instruction with a clear stopping point. Use regular chat for attachments."),
                t("展开预览观察进度。如果需要登录，先接管屏幕。支付和提交前请亲自核对。", "Expand the preview to check progress. Take over for sign-in and review payments or submissions yourself."),
            ),
            t("打开浏览器，搜索杭州西湖的开放时间，列出来源。不要登录或提交任何表单。", "Open the browser and look up visiting hours for West Lake in Hangzhou. List sources. Do not sign in or submit forms."),
            "任务模式 task mode virtual screen"),
        TipsArticle("skydive", TipsSection.VOICE, TipsAction.LIVE,
            t("让 Skydive 和你一起看屏", "Share a screen with Skydive"),
            t("一边看虚拟屏，一边实时讨论画面。", "Talk about what is on the virtual screen as it changes."),
            listOf(
                t("确认虚拟屏已连接，先移走含密码、验证码或私人消息的画面。", "Check the virtual screen connection and hide passwords, verification codes and private messages."),
                t("选择「Skydive 实时看屏」。开启前确认麦克风和共享范围。画面与声音可能发送给所选模型。", "Choose Skydive live screen. Review microphone access and the shared screen before starting. Your model may receive audio and screen content."),
                t("点顶部状态条查看共享的画面。需要继续写作时点「转对话」，共享结束后确认实时语音已关闭。", "Tap the status bar to see the shared screen. Choose To chat to continue in writing. End the live session when you finish sharing."),
            ),
            t("看看这页的三个套餐，帮我找出按月付费的选项，只讲解，不点购买。", "Look at the three plans on this page. Tell me which ones offer monthly billing without choosing a plan."),
            "共享屏幕 实时语音 看屏 screen sharing live voice", true),
        TipsArticle("talk", TipsSection.VOICE, TipsAction.TALK,
            t("用声音和 Codex 对话", "Talk to Codex"),
            t("口述想法、来回讨论，直接使用对话语音。", "Use chat voice to brainstorm and talk through a question."),
            listOf(
                t("在输入框旁点击「Codex 实时语音」即可直接开始说话。需要讨论虚拟屏画面时，再选择「Skydive 实时看屏」。", "Tap Talk with Codex beside the composer to start speaking directly. For a virtual screen, choose Skydive live screen."),
                t("首次使用时按系统提示允许麦克风访问，即可直接收音并自动发送到当前对话，再朗读回答。", "Allow microphone access on first use to start speaking. Your message is sent to the current chat and replies are read aloud."),
                t("如需单独指定语音模型或切换仅本地语音，可前往语音设置调整。", "You can select a separate voice model or switch to on-device speech in voice settings."),
                t("说完后再点一次语音按钮即可结束。若没有收音，检查 Android 麦克风权限以及是否有其他语音会话占用麦克风。", "Tap the voice button again when finished. If you cannot be heard, check Android microphone access and close any other active voice session."),
            ),
            t("请当我的面试官，一次问一个问题，等我回答后再给建议。", "Act as my interviewer. Ask one question at a time, then give feedback after I answer."),
            "语音聊天 麦克风 microphone chat voice", true),
        TipsArticle("connect", TipsSection.SETUP, TipsAction.CONNECT,
            t("连接你的第一块虚拟屏", "Connect your first screen"),
            t("跟随设备上的向导完成配对，了解自动授权的范围。", "Follow the pairing guide and review the permissions it configures."),
            listOf(
                t("进入「权限与连接」，先查看此手机支持的连接方式。选用无线调试时，请连接可信的 Wi-Fi。", "Open Permissions & connections and check the available methods. Use trusted Wi-Fi for wireless debugging."),
                t("按引导打开开发者选项和无线调试，选择使用配对码配对。保留系统弹窗，按向导在本机完成配对。", "Follow the prompts to enable Developer options and Wireless debugging. Choose pairing with a code and keep the system dialog open while you pair on this phone."),
                t("核对连接状态和自动配置的权限。若设备不支持此方式，查看向导中提供的其他选项。", "Check the connection status and any automatically configured access. If this method is unavailable, check the other options in the guide."),
            ),
            t("换了 Wi-Fi 后连不上时，先检查无线调试开关，再回到连接页尝试重连。配对码只在本机使用。", "If switching Wi-Fi interrupts the connection, check Wireless debugging and reconnect. Keep the pairing code on this phone."),
            "adb shizuku setup wireless debugging 断开 重连"),
        TipsArticle("control", TipsSection.SCREEN, TipsAction.CHAT,
            t("接管、交回，或停止任务", "Take over or stop a task"),
            t("需要自己操作时，先确认屏幕编号。", "Check the screen number before taking control."),
            listOf(
                t("展开正在运行的虚拟屏，从菜单或预览区选择「接管」。", "Expand the running screen and choose Take over in the menu or preview."),
                t("亲自完成需要确认的步骤。准备好继续时选择「交回」，再观察任务状态。", "Handle the step yourself. Choose Hand back when ready and check the task status."),
                t("返回对话会保留任务。要结束运行，请用「停止任务」。关闭整块虚拟屏也会停止该屏的任务。", "Returning to chat keeps the task alive. Use Stop task to end it. Closing the screen also stops its task."),
            ),
            t("遇到登录页时先接管，在手机上完成登录，再交回。不要把验证码粘贴到对话。", "If a sign-in page appears, take over, sign in on the phone and hand control back. Keep verification codes out of chat."),
            "手动 takeover stop cancel 取消"),
        TipsArticle("result", TipsSection.SCREEN, TipsAction.CHAT,
            t("把任务结果带回对话", "Bring a result back to chat"),
            t("引用虚拟屏收集到的信息，接着整理或比较。", "Use a screen result as material for the next question."),
            listOf(
                t("在多屏列表里选中目标屏幕，打开「任务详情」，核对目标和执行状态。", "Select the screen and open Task details. Check the goal and status."),
                t("有结果时选择「引用结果」。如果任务中途停止，先确认哪些内容已经完成。", "Choose Quote result when available. If the task stopped early, check which parts actually finished."),
                t("回到对话，检查引用内容，再补充整理要求并发送。", "Review the quoted text in chat, add your instructions and send."),
            ),
            t("根据这份结果，按距离、营业时间和费用列成表格，没查到的项留空。", "Turn this result into a table of distance, hours and cost. Leave missing details blank."),
            "多屏 引用 quote results"),
        TipsArticle("system", TipsSection.SETUP, TipsAction.SYSTEM,
            t("看懂 Android 系统授权", "Review Android permissions"),
            t("了解麦克风、通知、悬浮窗和无障碍各自的用途。", "Learn what the microphone, notifications, overlays and accessibility do."),
            listOf(
                t("麦克风用于语音，通知可显示任务状态或配对提示。可在系统应用信息页核对授权。", "The microphone supports voice. Notifications can show task or pairing updates. Check access under Android App info."),
                t("悬浮窗可在其他应用上方显示控件。无障碍服务可能读取界面并代你操作，开启前请查看系统说明。", "Overlay access lets controls appear over other apps. Accessibility can read and operate the interface. Review the Android disclosure before enabling it."),
                t("按实际需要管理授权，更改后回到应用检查状态。不同手机的特殊权限菜单名称可能不同。", "Adjust permissions as needed and return to check status. Special access menus vary by phone."),
            ),
            t("能打字却不能说话时，先检查麦克风权限和系统麦克风总开关。", "If typing works but voice does not, check both the app permission and the system microphone switch."),
            "permissions overlay accessibility 麦克风 无障碍 悬浮窗 通知", true),
        TipsArticle("models", TipsSection.SETUP, TipsAction.MODELS,
            t("为任务选择模型", "Choose a model"),
            t("先用短问题检查连接，再开始长任务。", "Check the connection with a short request before a long task."),
            listOf(
                t("打开模型设置，确认正在使用的服务和模型。", "Open model settings and check the active provider and model."),
                t("使用自己的服务时，在设置页填写提供方要求的配置。只在专用输入框中填写密钥。", "For your own provider, enter its configuration in settings. Put credentials only in their designated fields."),
                t("回到对话测试一句话。连接失败时核对服务地址、模型名称和账户可用额度。", "Send a short test in chat. If it fails, check the endpoint, model name and available account balance."),
            ),
            t("用两句话说明为什么会有潮汐。", "Explain the tides in two sentences."),
            "BYOK CC Switch API 模型"),
        TipsArticle("desktop", TipsSection.MORE, TipsAction.CHAT,
            t("把项目和对话并排打开", "See your project alongside chat"),
            t("切换布局时保留当前会话和输入框里的草稿。", "Switch layouts while keeping the current chat and its draft."),
            listOf(
                t("打开左侧栏，选择「桌面布局」。横过手机或用双指缩放，可以看清更多内容。", "Open the sidebar and choose Desktop layout. Rotate your phone or pinch to zoom for a closer look."),
                t("横滑顶部工具栏，点「侧栏」展开项目。用「搜索对话」找历史记录，用「页内查找」找当前对话中的内容。", "Swipe along the top toolbar. Tap Sidebar for projects, Chats to search history, or Find to search the current page."),
                t("点左上角「手机布局」切回。只想运行一条命令时，手机侧栏也能打开「命令面板」。", "Tap Phone layout at the top left to switch back. You can also open the command palette from the phone sidebar."),
            ),
            t("在输入框写下问题，切到桌面布局核对项目里的内容，再回到手机布局继续写。", "Draft a question, check the project in desktop layout, then return to phone layout to finish writing."),
            "desktop layout wide 布局 草稿 宽屏", true),
        TipsArticle("terminal", TipsSection.MORE, TipsAction.CHAT,
            t("找命令、查文件、用终端", "Find commands and use the terminal"),
            t("在项目中查看代码和 Git 状态，确认将要操作的目录。", "Check your project directory and Git status before making changes."),
            listOf(
                t("在桌面布局的顶部点「打开文件夹」，选一个可读的项目目录。「文件」可按名称搜索项目中的文件。", "Tap Open folder in the desktop toolbar and choose a readable project. Use Files to search the project by name."),
                t("点「命令」搜索当前可用的操作。部分功能需要先选择项目、登录或连接远程环境。", "Tap Commands to search available actions. Some require a project, sign-in or a remote connection."),
                t("点「终端」，输入 pwd 核对当前目录。若项目使用 Git，可运行 git status --short 查看改动。", "Tap Terminal and run pwd to check the directory. In a Git project, run git status --short to see changes."),
            ),
            t("请按文件总结这个项目中尚未提交的改动，标出需要验证的部分。", "Summarize uncommitted changes by file and flag what needs testing."),
            "terminal git shell 工作区 终端 命令面板", true),
        TipsArticle("tools", TipsSection.MORE, TipsAction.CHAT,
            t("为项目选择合适的工具", "Choose tools for a project"),
            t("用桌面工具栏的「更多」查看插件、技能、MCP 服务器和计划任务。", "Open More on the desktop toolbar for plugins, skills, MCP servers and scheduled tasks."),
            listOf(
                t("进入「插件与技能」，按名称查找工具。打开详情，查看它需要的服务及访问范围。部分插件需要另行登录。", "Search Plugins and skills by name. Open a tool to check its services and permissions. Some plugins need a separate sign-in."),
                t("在「MCP 服务器」查看外部工具连接。连接前先确认服务来源和授权范围。", "Review external tool connections in MCP servers. Check the provider and permissions before connecting."),
                t("打开「计划任务」查看任务安排。先确认执行环境可以按时运行，再安排需要重复的操作。", "Review schedules in Scheduled tasks. Check that the execution environment will be available before setting up repeat runs."),
                t("打开项目后点「文件树」浏览目录，点「审查」选择对比分支，查看具体改动。", "In a project, browse folders with File tree and use Review to choose a base branch and inspect changes."),
            ),
            t("请检查当前项目的改动，按影响列出最值得先验证的三项。", "Review the project changes and rank the three most important checks by impact."),
            "plugins skills MCP scheduled git review 自动化 连接器 审查", true),
        TipsArticle("export", TipsSection.MORE, TipsAction.CHAT,
            t("把项目文件保存到手机", "Save a project file to your phone"),
            t("先核对文件位置，再导出一份副本。", "Confirm the file location before exporting a copy."),
            listOf(
                t("找到回复里生成的文件，打开菜单，选择「在文件夹中显示」。", "Open the menu for a generated file and choose Show in folder."),
                t("检查目录和文件名，选中目标后点「导出文件」。如果没有访问权限，请先选择可读取的目录。", "Check the folder and filename, select the file and tap Export file. Choose a readable folder if access is denied."),
                t("在系统文件管理器里找到保存的副本，打开核对内容。分享前检查其中有没有个人资料。", "Open the saved copy in the system file manager. Check it for personal details before sharing."),
            ),
            t("请把本次讨论整理为项目目录下的会议纪要.md，并给出文件链接。", "Save our discussion as minutes.md in this project and link to the file."),
            "export save folder 文件夹 导出 保存", true),
        TipsArticle("packs", TipsSection.MORE, TipsAction.CHAT,
            t("扩展工具包应用内自动下载", "Automatic in-app extension packs"),
            t("进入应用后自动在后台下载并更新所需扩展工具，无需人工管理入口。", "Extension packs download and stay updated automatically inside the app with no manual store step."),
            listOf(
                t("登录进入应用后，内置引擎会自动拉取官方扩展清单并按校验值静默下载，支持断点续传。", "After signing in, the app fetches the verified pack catalog and downloads missing tools in the background with resumable transfers."),
                t("下载完成后自动接入插件市场、安全审计命令行与会话回放，无需手动点按安装。", "Downloaded tools wire into plugins, CLI utilities and replay automatically without manual installation."),
                t("保持网络畅通并留出存储空间即可；后续有新版本也会自动增量同步。", "Keep a network connection and free storage; future pack updates sync automatically."),
            ),
            t("请检查当前已就绪的扩展命令并告诉我可以直接用哪些工具。", "Check which extension tools are ready and show how to use them."),
            "插件市场 扩展包 自动下载 extension packs automatic updates", true),
        TipsArticle("community", TipsSection.MORE, TipsAction.COMMUNITY,
            t("从侧边栏发现全球作品", "Discover community projects"),
            t("浏览其他人做的工具和工作流，也可以分享自己的作品。", "Explore tools and workflows from other creators or share your own."),
            listOf(
                t("打开侧边栏，选择「全球社区」。搜索感兴趣的技能、工具或工作流，查看说明、版本和许可。", "Open Global community in the sidebar. Find a skill, tool or workflow and check its description, version and license."),
                t("用 Star 标记仓库，Fork 后可以独立修改。通过议题讨论问题，通过合并请求提交改动，合并前先核对差异。", "Star repositories or fork one to make your own changes. Discuss issues, open pull requests and review the diff before merging."),
                t("全球聊天室里的消息对其他用户可见。「聊天室新消息通知」默认关闭，可在聊天室内单独开启。", "Messages in Global chat are visible to others. New chat message notifications are off by default. Enable them in the room."),
                t("收藏、评论或发布需要独立的社区账号。请使用单独的密码，保管好应用登录信息和密钥。", "Use a separate community account to save, comment or publish. Choose a unique password and keep app credentials and API keys private."),
                t("选择「新建作品」，写明用途和操作步骤。发布前检查附件和示例，移除私人数据并确认分享权限。", "Choose New project and describe its purpose and steps. Check files and examples, remove private data and verify your right to share before publishing."),
            ),
            t("作品简介示例：把会议记录变成待办清单。粘贴去掉姓名的会议笔记，即可整理出任务和截止时间。", "Example description: Turn meeting notes into a checklist. Paste anonymized notes to extract tasks and deadlines."),
            "全球社区 仓库 议题 聊天室 通知 发布 收藏 工作流 community repository fork issues chat notifications project sidebar", true),
    )
}
