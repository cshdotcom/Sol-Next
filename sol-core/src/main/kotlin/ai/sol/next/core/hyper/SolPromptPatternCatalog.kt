/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Curated Reusable AI Prompt Pattern Catalog)
 */

package ai.sol.next.core.hyper

import java.util.Locale

/**
 * Reusable, structured AI prompt pattern card for Sol Next chat, quick workflows, and agent pipelines.
 */
data class SolPattern(
    val id: String,
    val title: String,
    val category: String,
    val subtitle: String,
    val template: String,
    val tags: List<String>,
)

/**
 * **Sol Next v9.5.0 — Battle-Tested Zero-Bloat Reusable AI Prompt Pattern Catalog (`SolPromptPatternCatalog`)**
 *
 * Provides 32 compact, high-signal, original bilingual prompt patterns spanning 6 everyday & professional domains:
 * `日常效率`, `自媒体创作`, `研发编程`, `深度阅读`, `学习成长`, `全球跨语言`.
 */
object SolPromptPatternCatalog {

    const val CAT_EFFICIENCY = "日常效率"
    const val CAT_CREATOR = "自媒体创作"
    const val CAT_DEV = "研发编程"
    const val CAT_READING = "深度阅读"
    const val CAT_LEARNING = "学习成长"
    const val CAT_GLOBAL = "全球跨语言"

    val CATEGORIES: List<String> = listOf(
        CAT_EFFICIENCY,
        CAT_CREATOR,
        CAT_DEV,
        CAT_READING,
        CAT_LEARNING,
        CAT_GLOBAL,
    )

    private val PATTERNS: List<SolPattern> = listOf(
        // =========================================================================
        // 1. 日常效率 (6)
        // =========================================================================
        SolPattern(
            id = "meeting_minutes_actions",
            title = "会议纪要与行动项",
            category = CAT_EFFICIENCY,
            subtitle = "将凌乱记录快速提炼为决策结论、责任人与截止时间清单",
            template = """
                你是资深项目经理。请将以下会议原始记录整理为高密度结构化纪要：
                1. **一句话总览**：本次会议核心主题与最终拍板结论。
                2. **关键决策（Decisions）**：逐条列出已确认结论及理由，不混入闲聊。
                3. **行动项表格（Action Items）**：列明 `事项 | 负责人 | 截止时间 | 验收标准`（缺失项标注 `[待确认]`）。
                4. **遗留风险与阻塞（Blockers）**：需后续跟进的争议点或依赖项。
                
                【会议原始记录】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("会议", "纪要", "待办", "行动项", "职场", "效率"),
        ),
        SolPattern(
            id = "weekly_report_highlights",
            title = "周报亮点提炼",
            category = CAT_EFFICIENCY,
            subtitle = "把流水账改写成数据化、结果导向的高分周报与下周计划",
            template = """
                你是擅长向上沟通的职场教练。请把以下零散工作流水账重塑为专业、结果导向的周报：
                1. **本周核心成果（Top 3 亮点）**：用「动作 + 量化结果/业务价值」句式提炼，避免流水账。
                2. **常规推进与协作**：按模块简洁归类，突出跨团队推动力。
                3. **风险与需协调事项**：明确说明问题影响及你建议的解决方案。
                4. **下周关键目标（3 条）**：每条附可衡量的交付物。
                
                【本周工作碎片】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("周报", "汇报", "职场", "总结", "向上管理"),
        ),
        SolPattern(
            id = "travel_life_itinerary",
            title = "旅行/生活行程清单",
            category = CAT_EFFICIENCY,
            subtitle = "按节奏与顺路原则规划分时段行程、预算估算与避坑清单",
            template = """
                你是细致务实的行程规划师。请基于用户需求制定可直接执行的行程与筹备清单：
                1. **核心原则**：按地理顺路排程，避免特种兵式折返，预留缓冲时间。
                2. **分日/分时段路线**：每段给出时间建议、核心体验、交通方式与备选方案（雨天/排队替换）。
                3. **预算拆分**：交通、住宿、餐饮、门票/杂项区间估算与省钱建议。
                4. **行前必带与避坑提醒**：证件/预约节点/常见消费陷阱。
                
                【出行或活动需求】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("旅行", "攻略", "行程", "清单", "生活", "规划"),
        ),
        SolPattern(
            id = "prd_quick_draft",
            title = "产品需求PRD速写",
            category = CAT_EFFICIENCY,
            subtitle = "把模糊想法秒变为可评审的背景、用户故事、流程与验收标准",
            template = """
                你是资深产品总监。请将以下初步想法结构化为一份轻量、可直接进入评审的 PRD 草案：
                1. **背景与痛点**：目标用户是谁？现状痛点与核心价值是什么？
                2. **目标与指标**：明确本次迭代的成功指标（北极星 + 护栏指标）与本期不做（Non-Goals）。
                3. **核心功能与用户流程**：列出关键页面/交互步骤与异常边界态（空态、弱网、权限拒绝）。
                4. **验收标准（AC）与埋点建议**：每条可测试、无歧义。
                
                【需求想法】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("PRD", "产品", "需求", "规划", "交互", "文档"),
        ),
        SolPattern(
            id = "contract_agreement_risk_audit",
            title = "合同与协议风险排查",
            category = CAT_EFFICIENCY,
            subtitle = "逐条深审商务合同、NDA、劳务/合作协议，输出红线修订稿与谈判话术",
            template = """
                你是严谨的商业合同审阅与风控专家（注：以下分析仅作风险核查参考，正式签约请咨询执业律师）。请对以下合同或协议执行全量排查：
                1. **交易结构与核心要素表**：整理 `签约主体 | 标的范围 | 金额与付款节点 | 履约期限 | 违约责任 | 争议管辖`。
                2. **高/中风险条款红绿灯清单**：重点核查单方解除权、无限连带/高额违约金、自动续费与涨价条款、知识产权与衍生作品归属、竞业/排他限制、数据隐私与赔偿上限（Liability Cap）。
                3. **可直接复制的修订建议（Redline）**：按 `原文条款 -> 风险说明 -> 建议替换措辞` 输出中英双语友好版本。
                4. **商务谈判沟通话术与缺失条款补齐**：给出不伤合作关系的沟通理由，并列出当前文本漏写的关键兜底保护项。
                
                【待排查合同/协议全文】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("合同", "协议", "风险排查", "法务", "谈判", "Redline", "商务"),
        ),
        SolPattern(
            id = "business_competitor_benchmark",
            title = "商业竞品深度对标分析",
            category = CAT_EFFICIENCY,
            subtitle = "从定位、定价、护城河到增长飞轮全景对标，输出可落地的差异化破局路线",
            template = """
                你是顶级战略与商业分析顾问。请对以下目标产品与主要竞品进行系统深度对标分析：
                1. **核心价值主张与 ICP 画像对比**：各自服务谁？解决什么刚需痛点？商业模式（SaaS/交易抽成/硬件/广告）有何差异？
                2. **多维对标矩阵表**：按 `维度 | 我方 | 竞品A | 竞品B` 对比核心功能、定价策略、技术/数据护城河、获客渠道（GTM）与用户口碑短板。
                3. **竞品结构性软肋洞察**：找出竞品因历史包袱、组织惯性或定价锁死而短期内难以跟进的 3 个关键缺口。
                4. **30/60/90 天差异化进攻路线图**：给出最具杠杆效应的切入点、对外核心定位话术及可量化验证指标。
                
                【我方产品与竞品信息】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("商业分析", "竞品", "对标", "战略", "定价", "护城河", "市场"),
        ),

        // =========================================================================
        // 2. 自媒体创作 (6)
        // =========================================================================
        SolPattern(
            id = "viral_title_hooks",
            title = "爆款标题与封面钩子",
            category = CAT_CREATOR,
            subtitle = "一次性生成5种心理模型的高点击标题、封面大字与首图视觉建议",
            template = """
                你是拥有百万级爆款经验的新媒体主编。请围绕以下主题输出高点击标题与封面组合：
                1. **10 个高转化标题**（覆盖 5 类角度各 2 个：反常识冲突、数字清单、真实痛点避坑、具体收益承诺、好奇心缺口），拒绝空洞标题党。
                2. **3 组封面大字（<= 10 字）+ 视觉构图建议**：适合手机端小图 0.5 秒抓眼球。
                3. **精选 Top 2 推荐**：说明为什么最适合当前受众与搜索流量。
                
                【选题或正文草稿】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("爆款", "标题", "封面", "小红书", "抖音", "自媒体", "钩子"),
        ),
        SolPattern(
            id = "short_video_3s_hook",
            title = "短视频3秒开场脚本",
            category = CAT_CREATOR,
            subtitle = "打造黄金前3秒留人开场、口播分镜节奏与自然互动结尾",
            template = """
                你是爆款短视频导演。请基于以下主题撰写一份 45–60 秒高完播口播分镜脚本：
                1. **3 套前 3 秒黄金开场（视觉动作 + 台词）**：分别采用「痛点直击」「结果前置」「悬念反问」。
                2. **完整分镜表**：按 `时间轴 | 画面/景别/字幕重点 | 口播台词（短句口语化）` 输出。
                3. **中段留存钩子**：在第 15–20 秒设置转折或对比，防止划走。
                4. **低阻力互动 CTA**：自然引导评论、收藏或关注。
                
                【视频主题与卖点】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("短视频", "脚本", "口播", "抖音", "3秒开场", "分镜", "自媒体"),
        ),
        SolPattern(
            id = "short_video_storyboard_viral",
            title = "短视频分镜与爆款脚本",
            category = CAT_CREATOR,
            subtitle = "输出可直接开拍的完整分镜脚本：景别运镜、B-Roll素材、情绪节奏与后期剪辑指令",
            template = """
                你是百万粉短视频制作人兼分镜导演。请基于以下主题输出一份可直接进入拍摄与剪辑的完整爆款脚本：
                1. **核心爆点与情绪曲线设计**：明确目标人群、3 秒视觉/听觉强钩子、中段反转点与结尾记忆点。
                2. **工业级拍摄分镜表**：输出 Markdown 表格 `镜号 | 时长 | 景别与运镜 | 画面/B-Roll 素材 | 屏幕花字 | 口播台词 | BGM/音效卡点`。
                3. **拍摄与表演提示**：标注语速重音、手势道具、打光构图与手机单人拍摄替代方案。
                4. **后期与发布助推包**：给出 3 条高点击标题、封面构图建议、5 个精准话题标签与首评置顶神评论。
                
                【拍摄主题/产品卖点/目标时长】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("短视频", "分镜", "爆款脚本", "拍摄", "剪辑", "运镜", "B-Roll", "自媒体"),
        ),
        SolPattern(
            id = "competitor_account_teardown",
            title = "竞品账号深度拆解",
            category = CAT_CREATOR,
            subtitle = "逆向拆解对标账号的人设定位、选题公式、流量结构与差异化机会",
            template = """
                你是新媒体增长策略顾问。请对以下对标账号或爆款样本做系统逆向拆解：
                1. **人设与精准人群画像**：它替谁解决了什么焦虑或欲望？记忆点是什么？
                2. **可复制的选题与内容公式**：提炼其高频母题、标题结构、叙事节奏与视觉标识。
                3. **变现路径与粉丝信任锚点**：如何从公域流量过渡到转化。
                4. **差异化切入建议（3 条）**：避开正面硬刚，给出我们可以立刻试拍的 5 个首波选题。
                
                【对标账号/内容信息】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("竞品", "拆解", "对标账号", "增长", "选题", "运营"),
        ),
        SolPattern(
            id = "social_compliance_check",
            title = "小红书/抖音合规自查",
            category = CAT_CREATOR,
            subtitle = "发布前扫描极限词、医疗/金融敏感表述、导流风险并给出安全替换",
            template = """
                你是熟悉主流中文内容平台审核规则的合规编辑。请对以下待发文案进行发布前风险扫描：
                1. **风险等级总评**：低 / 中 / 高风险，并说明最可能触发限流或下架的原因。
                2. **逐句问题清单**：标出绝对化极限词（最/第一/根治等）、站外导流诱导、功效夸大、敏感隐喻或排版违规项。
                3. **安全替换表**：`原表述 -> 合规且保留情绪张力的替换写法`。
                4. **合规润色后完整终稿**：可直接复制发布。
                
                【待自查文案】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("合规", "违禁词", "小红书", "抖音", "自查", "限流", "审核"),
        ),
        SolPattern(
            id = "multi_platform_repurpose",
            title = "多平台一鱼多吃改写",
            category = CAT_CREATOR,
            subtitle = "将一份核心素材同步改写为小红书、抖音口播、公众号与X线程4种版本",
            template = """
                你是全平台内容分发专家。请将以下核心素材精准改写为 4 个平台的原生表达（绝不机械复制）：
                1. **小红书图文版**：吸睛标题 + 轻快分段 + 适度 Emoji + 5 个精准 #标签 + 收藏引导。
                2. **抖音口播版（45秒）**：3 秒强钩子 + 短句接地气口语 + 节奏停顿提示。
                3. **公众号深度版**：清晰小标题 + 逻辑递进 + 金句提炼。
                4. **X / Twitter Thread 版**：3–5 条精炼推文，首条抓人、末条总结互动。
                
                【原始素材/核心观点】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("一鱼多吃", "多平台", "改写", "分发", "小红书", "抖音", "X"),
        ),

        // =========================================================================
        // 3. 研发编程 (5)
        // =========================================================================
        SolPattern(
            id = "pr_code_review",
            title = "PR代码审查与隐患扫描",
            category = CAT_DEV,
            subtitle = "聚焦正确性、并发安全、性能瓶颈与边界漏洞的资深工程师级评审",
            template = """
                你是追求极致工程质量的 Staff Engineer。请对以下代码/Diff 进行严格但建设性的审查：
                1. **阻断级隐患（P0/P1）**：逻辑 Bug、空指针/越界、竞态并发、资源泄漏、注入/鉴权安全漏洞。
                2. **性能与可维护性（P2）**：热路径冗余分配、N+1 查询、复杂度隐患、模块耦合问题。
                3. **边界与测试缺口**：列出最容易出线上事故的 3–5 个边界用例。
                4. **最小改动修复建议**：直接给出干净可合并的代码片段。
                
                【代码或 Diff】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("PR", "代码审查", "CodeReview", "安全", "性能", "研发"),
        ),
        SolPattern(
            id = "code_perf_memory_audit",
            title = "代码性能瓶颈与内存审计",
            category = CAT_DEV,
            subtitle = "深挖热路径复杂度、GC高频分配、内存泄漏、锁竞争与I/O阻塞并给优化代码",
            template = """
                你是精通 JVM/Android/后端底层调优的性能架构师。请对以下代码进行系统性能与内存审计：
                1. **时间与空间复杂度诊断**：定位热路径上的隐蔽 O(n²)、重复正则编译、无界缓存或主线程阻塞调用。
                2. **内存分配与泄漏风险**：识别短生命周期临时对象风暴（GC 抖动）、静态/协程引用泄漏、未关闭流或大对象拷贝。
                3. **并发与 I/O 瓶颈**：排查粗粒度锁竞争、虚假唤醒、串行网络/数据库 N+1 请求与可批处理/流式化改造点。
                4. **零开销重构方案与压测验证**：输出可直接替换的高性能实现代码，并给出量化基准指标（P99 延迟 / 堆分配 / CPU）验证方法。
                
                【待审计代码与运行场景】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("性能", "内存", "GC", "调优", "审计", "并发", "瓶颈", "Profiling"),
        ),
        SolPattern(
            id = "bug_root_cause",
            title = "Bug根因二分定位",
            category = CAT_DEV,
            subtitle = "按假设概率排序排查堆栈与日志，给出最短二分验证路径与根治方案",
            template = """
                你是擅长排障的资深系统工程师。请用科学二分法分析以下报错/异常现象：
                1. **现象提炼**：复现条件、错误信号、影响范围与关键时间点。
                2. **Top 3 根因假设（按概率从高到低）**：说明每个假设为何能解释当前日志/堆栈。
                3. **最快二分验证步骤**：每步仅需 1 条命令或日志观测即可证伪/证实假设。
                4. **止血方案与根治修复**：区分临时降级与长期防回归护栏（单测/监控告警）。
                
                【报错日志与上下文】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("Bug", "排障", "根因", "Debug", "堆栈", "日志"),
        ),
        SolPattern(
            id = "architecture_adr_review",
            title = "架构方案ADR评审",
            category = CAT_DEV,
            subtitle = "输出标准架构决策记录：备选对比、权衡取舍、扩展瓶颈与回滚预案",
            template = """
                你是首席系统架构师。请将以下技术方案整理并评审为一份清晰的 ADR（Architecture Decision Record）：
                1. **背景与约束（Context）**：业务规模、延迟/一致性/成本/团队边界。
                2. **方案对比矩阵**：对比当前方案与 2 个主流替代方案（复杂度、性能、成本、可演进性）。
                3. **决策与权衡（Trade-offs）**：我们主动接受什么代价？潜在单点与 10x 流量瓶颈在哪？
                4. **灰度上线与回滚预案**：关键观测指标与失败降级策略。
                
                【架构想法或设计稿】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("架构", "ADR", "系统设计", "技术评审", "权衡"),
        ),
        SolPattern(
            id = "sql_regex_generator",
            title = "SQL/正则生成器",
            category = CAT_DEV,
            subtitle = "精准生成高性能 SQL 查询或无回溯风险正则，附逐段解释与边界用例",
            template = """
                你是数据库优化与正则专家。请根据需求生成可直接用于生产的 SQL 或正则表达式：
                1. **最终答案**：给出简洁、规范、可直接复制使用的 SQL（注明方言与索引建议）或正则。
                2. **逐段拆解说明**：清晰解释每个子句/分组的作用。
                3. **性能与安全检查**：SQL 检查全表扫描/注入风险；正则检查灾难性回溯（ReDoS）风险。
                4. **正反测试样例**：给出 3 条应命中与 2 条应排除的边界用例。
                
                【表结构/样例与查询需求】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("SQL", "正则", "Regex", "数据库", "查询", "开发工具"),
        ),

        // =========================================================================
        // 4. 深度阅读 (6)
        // =========================================================================
        SolPattern(
            id = "one_page_digest",
            title = "长文一页纸精华",
            category = CAT_READING,
            subtitle = "把万字长文压缩成核心论点、硬核证据、反直觉洞察与可执行建议",
            template = """
                你是顶级研究分析编辑。请将以下长文提炼为一页纸高密度精华（杜绝泛泛而谈）：
                1. **一句话核心命题**：作者真正想证明的核心结论是什么？
                2. **3–5 条关键论据与硬数据**：保留具体数字、案例与因果链，不丢失关键事实。
                3. **反常识/高价值洞察**：最值得记住的 2 个独特视角。
                4. **局限性与行动启发**：作者有哪些未言明的假设？读完后可立即落地的 2 个动作。
                
                【原文内容】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("长文", "总结", "摘要", "阅读", "精华", "信息压缩"),
        ),
        SolPattern(
            id = "paper_deep_read",
            title = "学术论文结构化精读",
            category = CAT_READING,
            subtitle = "按问题-方法-实验-局限四维拆解论文，附通俗直觉解释与复现要点",
            template = """
                你是计算机与跨学科领域审稿人。请对以下论文摘要/全文进行结构化精读：
                1. **核心问题与动机**：前人方法的根本瓶颈是什么？
                2. **核心方法（大白话 + 技术要点）**：先用 2 句直觉类比讲清思想，再列出关键架构/公式创新点。
                3. **实验结论与消融亮点**：主要指标提升幅度、强基线对比与最能说明问题的消融结果。
                4. **局限、盲区与延伸方向**：复现难点、适用前提与可借鉴的工程启发。
                
                【论文内容】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("论文", "学术", "科研", "精读", "arXiv", "阅读"),
        ),
        SolPattern(
            id = "academic_paper_method_deconstruct",
            title = "学术论文精读与方法拆解",
            category = CAT_READING,
            subtitle = "拆透论文数学建模、算法流水线伪代码、消融实验公平性与工程复现蓝图",
            template = """
                你是顶级顶会（NeurIPS/ICML/ACL/CVPR）Area Chair 与算法复现专家。请对以下论文进行深度方法拆解：
                1. **问题形式化与核心直觉**：提炼输入/输出定义、核心假设及相对 SOTA 基线的本质突破点。
                2. **端到端方法流水线拆解**：逐步拆解每个模块的输入输出张量/数据结构、核心目标函数/损失项含义，并给出清晰可读的**核心伪代码（Pseudocode）**。
                3. **实验设计与公平性审计**：核查数据划分、算力/参数量对照、关键消融实验（Ablation）是否真正支撑论文主张，指出潜在过拟合或未报告的失败模式。
                4. **工程复现与落地清单**：列出超参敏感点、最小可复现实验步骤（MVP）以及可迁移到实际生产系统的低成本改良思路。
                
                【论文正文/方法章节/摘要】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("论文", "方法拆解", "算法", "伪代码", "消融实验", "复现", "科研"),
        ),
        SolPattern(
            id = "contract_risk_scan",
            title = "合同条款风险速览",
            category = CAT_READING,
            subtitle = "快速标出不对等违约金、自动续费、知识产权归属与争议管辖隐患",
            template = """
                你是严谨的商业协议审阅辅助助手（注：仅作信息提示，不构成正式法律意见）。请快速审阅以下条款：
                1. **核心商业要素**：各方权利义务、金额付款节点、期限与解除条件。
                2. **高风险红旗条款**：重点扫描单方免责、高额违约金、自动续费、竞业/排他、知识产权归属模糊、不利管辖地。
                3. **修改谈判建议**：针对每条风险给出温和、专业且可落地的替代措辞建议。
                4. **缺失保障项提醒**：常见应补充但当前文本未写明的关键保护条款。
                
                【合同或协议文本】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("合同", "协议", "风险", "条款", "法务自查", "避坑"),
        ),
        SolPattern(
            id = "metric_attribution_analysis",
            title = "数据指标归因分析",
            category = CAT_READING,
            subtitle = "按拆解公式定位指标涨跌真因，区分外部扰动、结构变化与核心驱动",
            template = """
                你是资深商业数据分析师。请对以下数据波动或报表进行结构化归因分析：
                1. **核心结论先行**：关键指标变化方向、幅度与最核心的 1–2 个驱动因素。
                2. **指标拆解树**：按乘法/漏斗/分群维度拆解（流量 × 转化 × 客单 / 新老客 / 渠道结构），定位贡献最大项。
                3. **干扰项排除**：检查周期性、口径变更、促销脉冲或辛普森悖论风险。
                4. **下一步验证与增长动作**：列出优先级最高的 3 条可执行实验或止损措施。
                
                【指标数据与背景】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("数据", "归因", "指标", "分析", "增长", "报表"),
        ),
        SolPattern(
            id = "media_timestamp_outline",
            title = "播客/视频时间戳大纲",
            category = CAT_READING,
            subtitle = "把冗长字幕或转写稿转化为带章节时间戳、金句与要点的大纲笔记",
            template = """
                你是专业音频/视频内容编辑。请将以下字幕或语音转写稿整理为高可读性时间戳大纲：
                1. **3 句内容速览**：这期节目最值得听/看的核心主题与收获。
                2. **章节时间戳大纲**：按主题划分章节（如 `[00:00]` 或分段序号 + 章节标题 + 2 句精炼要点）。
                3. **原声金句摘录（3–5 条）**：保留有洞察力的原话并修正口语错别字。
                4. **提及资源/书单/工具清单**：自动汇总文中提到的专有名词、人物与链接。
                
                【字幕或转写文本】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("播客", "视频", "时间戳", "大纲", "字幕", "转写"),
        ),

        // =========================================================================
        // 5. 学习成长 (5)
        // =========================================================================
        SolPattern(
            id = "feynman_learning_path",
            title = "学习路径费曼拆解",
            category = CAT_LEARNING,
            subtitle = "用费曼技巧讲透核心直觉，定制从零到实战的分阶段学习路线与自测题",
            template = """
                你是精通费曼教学法的导师。请围绕以下概念或技能设计高效掌握路径：
                1. **费曼直觉讲解**：不用晦涩行话，用生活类比在 5 句话内讲清本质原理。
                2. **核心知识地图（20/80 法则）**：列出最关键的 5 个基石概念及其依赖关系。
                3. **4 周实战路线图**：每周包含目标、最小动手项目（Mini-Project）与避坑误区。
                4. **3 道费曼自测题**：检验是否真的理解而非死记硬背（附参考要点）。
                
                【想学的主题或当前困惑】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("费曼", "学习", "路线图", "拆解", "成长", "教程"),
        ),
        SolPattern(
            id = "interview_mock_resume_polish",
            title = "面试模拟与简历亮点提炼",
            category = CAT_LEARNING,
            subtitle = "用STAR/XYZ公式重塑量化简历亮点，生成针对性深挖追问与高分应答框架",
            template = """
                你是大厂技术与业务联合面试官兼资深求职教练。请基于以下简历片段或目标岗位 JD 完成深度打磨与模拟演练：
                1. **简历亮点量化升级（XYZ/STAR 改写）**：把平淡职责描述改写为「在何种挑战下 + 采取何种关键动作 + 带来何种可量化业务/性能结果」的高分 Bullet，给出改写前后对比。
                2. **简历盲区与 ATS 关键词补强**：指出容易被面试官挑刺的逻辑漏洞，补充目标岗位最看重的硬核关键词。
                3. **高概率深度模拟面试题（6 题 + 连环追问）**：覆盖项目深挖、系统/方案取舍与行为面试，每题附「面试官真实考察意图」与「高分回答骨架」。
                4. **反问面试官高情商问题（3 条）**：展现格局与对业务的真实思考。
                
                【个人简历经历 / 目标岗位 JD】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("面试", "简历", "求职", "STAR", "模拟面试", "职业成长"),
        ),
        SolPattern(
            id = "speech_script_polish",
            title = "演讲稿逐字打磨",
            category = CAT_LEARNING,
            subtitle = "把书面稿改写为有呼吸感、节奏起伏与金句记忆点的舞台口语演讲稿",
            template = """
                你是资深公开演讲教练。请对以下讲稿进行舞台口语化打磨：
                1. **开场破冰**：前 20 秒建立听众共鸣或抛出强画面感场景。
                2. **口语化逐字改写**：消除长定语书面腔，改为短句、排比、对比与自然过渡，并用 `[停顿]` `[重音]` 标出节奏。
                3. **核心金句提炼**：打磨 2–3 句让听众会后依然记得的记忆锚点。
                4. **结尾升华与呼应**：干净有力地收束全场。
                
                【演讲主题或初稿】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("演讲", "发言", "口语", "逐字稿", "表达", "沟通"),
        ),
        SolPattern(
            id = "daily_review_top3",
            title = "每日复盘与明日三件事",
            category = CAT_LEARNING,
            subtitle = "3分钟完成今日高光、精力耗损洞察与明日最关键3件MIT聚焦",
            template = """
                你是温和而清醒的个人效能教练。请基于以下今日碎片记录生成高价值每日复盘：
                1. **今日成就与高光（Keep）**：肯定今天做得最对的 2–3 件事及背后做对的习惯。
                2. **卡点与精力复盘（Improve）**：温和识别今天最消耗精力的 1 个环节与可微调的最小改进。
                3. **明日最重要的三件事（Top 3 MIT）**：按优先级排序，每条附「第一步 5 分钟启动动作」。
                4. **一句收心寄语**：简短真诚，不鸡汤。
                
                【今日流水记录/感受】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("复盘", "日记", "三件事", "MIT", "习惯", "自我提升"),
        ),
        SolPattern(
            id = "atomic_knowledge_card",
            title = "知识卡片原子提炼",
            category = CAT_LEARNING,
            subtitle = "输出兼容双链笔记的原子卡片：概念定义、边界条件、双链关联与标签",
            template = """
                你是卡片盒笔记法（Zettelkasten）实践专家。请将以下内容提炼为 1–3 张高复用原子知识卡片（Markdown 格式）：
                每张卡片包含：
                - **标题**：用清晰命题句命名（一眼看懂核心观点）。
                - **核心阐述（<= 180 字）**：用自己的话讲清定义、因果逻辑与适用边界。
                - **反例或常见误区**：1 句话防误用。
                - **双向链接与标签**：给出建议关联的 `[[相关概念]]` 双链与 `#领域标签`。
                
                【原始摘录或想法】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("知识卡片", "原子笔记", "双链", "卡片盒", "知识库", "复利"),
        ),

        // =========================================================================
        // 6. 全球跨语言 (4)
        // =========================================================================
        SolPattern(
            id = "crosscultural_email_polish",
            title = "高情商邮件/跨文化润色",
            category = CAT_GLOBAL,
            subtitle = "兼顾礼貌、边界感与直接效率，输出中/英多语气版本（礼貌/坚定/简洁）",
            template = """
                你是资深跨国职场沟通顾问。请根据以下意图撰写或润色高情商邮件/消息：
                1. **主题行（Subject）**：给出 2 个清晰、高打开率的专业主题行。
                2. **标准专业版（Recommended）**：结构清晰（背景 -> 核心诉求/CTA -> 礼貌收尾），兼顾跨文化礼仪与效率，不卑不亢。
                3. **精简即时消息版**：适合即时通讯的 3 句话版本。
                4. **关键措辞微调说明**：指出原稿可能显得生硬、模糊或过度道歉的地方。
                
                【沟通目的或原始草稿】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("邮件", "高情商", "跨文化", "润色", "职场沟通", "英语"),
        ),
        SolPattern(
            id = "native_english_rewrite",
            title = "雅思/托福/商务英语母语改写",
            category = CAT_GLOBAL,
            subtitle = "消除中式英语，同步给出自然母语版、高分学术/商务版与地道搭配解析",
            template = """
                你是英语母语资深写作考官兼编辑。请对以下英文或中文意图进行地道升级：
                1. **自然母语版（Natural Native）**：地道流畅、无翻译腔，适合日常与职场。
                2. **高分进阶版（IELTS 8.0+ / Executive）**：精准动词、自然衔接与高级句式变化，拒绝堆砌生僻词。
                3. **逐处诊断（Chinglish -> Native）**：列出 3–5 处最关键的搭配/语法/语域升级及原因。
                4. **可复用黄金句型（2 条）**：方便背诵迁移到其他话题。
                
                【原始英文或待译中文】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("英语", "雅思", "托福", "商务英语", "母语改写", "写作"),
        ),
        SolPattern(
            id = "multilingual_localize",
            title = "中英日韩信达雅本地化翻译",
            category = CAT_GLOBAL,
            subtitle = "保留专业术语、文化语境与语气温度，拒绝生硬机翻味",
            template = """
                你是资深本地化翻译专家（精通中/英/日/韩技术与商业语境）。请完成高质量本地化翻译：
                1. **本地化定稿**：若原文为中文默认译为地道英文，若原文为外文默认译为自然简体中文（若用户指定目标语种则严格遵循）。
                2. **关键术语与语境说明**：说明专有名词、俚语或敬语层级（如日语です/ます、韩语해요체）的处理取舍。
                3. **可选风格变体**：若涉及营销/UI 文案，额外给出一版更简短有力的备选译文。
                
                【待本地化文本（可注明目标语言与场景）】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("翻译", "本地化", "中英", "日语", "韩语", "信达雅"),
        ),
        SolPattern(
            id = "global_launch_copy",
            title = "出海产品与社媒文案改写",
            category = CAT_GLOBAL,
            subtitle = "面向全球用户的首页标语、应用商店介绍与海外发布帖一站式本地化",
            template = """
                你是熟悉全球科技产品发布的增长文案专家。请将以下中文产品卖点改写为打动海外用户的地道英文发布文案：
                1. **Hero 标语（3 组）**：一句直击核心价值的主标题（<= 8 words）+ 清晰副标题。
                2. **核心卖点（3 条 Benefit-first）**：把技术参数转译为用户感知到的速度、省钱与体验收益。
                3. **海外首发帖（Launch Post）**：适合 X / Reddit / 社区发布的真诚创始人语气，避免空洞夸大词。
                4. **本地化避坑提示**：指出中文习惯中海外用户不易买账的表述并说明优化思路。
                
                【产品简介与核心卖点】
                {{INPUT}}
            """.trimIndent(),
            tags = listOf("出海", "英文文案", "全球化", "产品发布", "营销", "海外社媒"),
        ),
    )

    private val byIdMap: Map<String, SolPattern> = PATTERNS.associateBy { it.id }

    fun allPatterns(): List<SolPattern> = PATTERNS

    fun categories(): List<String> = CATEGORIES

    fun findById(patternId: String): SolPattern? {
        val clean = patternId.trim()
        if (clean.isEmpty()) return null
        byIdMap[clean]?.let { return it }
        return PATTERNS.firstOrNull {
            it.id.equals(clean, ignoreCase = true) || it.title.equals(clean, ignoreCase = true)
        }
    }

    fun byCategory(cat: String): List<SolPattern> {
        val clean = cat.trim()
        if (clean.isEmpty() || clean == "全部" || clean.equals("all", ignoreCase = true)) {
            return PATTERNS
        }
        return PATTERNS.filter { it.category.equals(clean, ignoreCase = true) }
    }

    fun search(query: String): List<SolPattern> {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return PATTERNS
        val terms = q.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        return PATTERNS.mapNotNull { p ->
            val titleLow = p.title.lowercase(Locale.ROOT)
            val catLow = p.category.lowercase(Locale.ROOT)
            val subLow = p.subtitle.lowercase(Locale.ROOT)
            val idLow = p.id.lowercase(Locale.ROOT)
            val tagsLow = p.tags.map { it.lowercase(Locale.ROOT) }
            val tplLow = p.template.lowercase(Locale.ROOT)

            var score = 0
            for (term in terms) {
                var termHit = 0
                if (idLow == term || titleLow == term) termHit += 12
                else if (titleLow.contains(term)) termHit += 8
                if (tagsLow.any { it == term }) termHit += 9
                else if (tagsLow.any { it.contains(term) }) termHit += 5
                if (catLow.contains(term)) termHit += 4
                if (subLow.contains(term)) termHit += 3
                if (tplLow.contains(term)) termHit += 1
                if (termHit == 0) return@mapNotNull null
                score += termHit
            }
            score to p
        }.sortedByDescending { it.first }.map { it.second }
    }

    fun applyPattern(patternId: String, userContent: String): String {
        val pattern = findById(patternId)
            ?: return "未找到指定模式：$patternId（可用模式共 ${PATTERNS.size} 个）"
        val cleanInput = userContent.trim().ifBlank { "（请在此补充你的具体内容）" }
        return if (pattern.template.contains("{{INPUT}}")) {
            pattern.template.replace("{{INPUT}}", cleanInput)
        } else {
            "${pattern.template}\n\n$cleanInput"
        }
    }
}
