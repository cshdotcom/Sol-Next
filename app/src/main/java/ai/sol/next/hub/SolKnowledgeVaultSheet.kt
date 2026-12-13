/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Knowledge Vault & Prompt Pattern Studio)
 */

package ai.sol.next.hub

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitIcon
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.core.hyper.SolKnowledgeSkillCompiler
import ai.sol.next.core.hyper.SolPattern
import ai.sol.next.core.hyper.SolPromptPatternCatalog
import ai.sol.next.core.hyper.SolSuperToolkitEngine
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolSwitch
import ai.sol.next.ui.theme.SolType
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

private val HTML_DETECT_REGEX =
    Regex("""<(html|body|div|p|article|section|h[1-6]|ul|ol|li|span|table)\b""", RegexOption.IGNORE_CASE)

private fun looksLikeHtml(raw: String): Boolean {
    val trimmed = raw.trim()
    return trimmed.length >= 8 && HTML_DETECT_REGEX.containsMatchIn(trimmed)
}

private val TEMPLATE_FILTER_CATEGORIES = listOf("全部", "写作", "代码", "商业", "研究", "效率")

private val WRITING_PATTERN_IDS = setOf(
    "viral_title_hooks",
    "short_video_3s_hook",
    "short_video_storyboard_viral",
    "social_compliance_check",
    "multi_platform_repurpose",
    "speech_script_polish",
    "crosscultural_email_polish",
    "native_english_rewrite",
    "multilingual_localize",
    "global_launch_copy",
)

private val BUSINESS_PATTERN_IDS = setOf(
    "prd_quick_draft",
    "contract_agreement_risk_audit",
    "business_competitor_benchmark",
    "competitor_account_teardown",
    "contract_risk_scan",
    "metric_attribution_analysis",
)

private val RESEARCH_PATTERN_IDS = setOf(
    "one_page_digest",
    "paper_deep_read",
    "academic_paper_method_deconstruct",
    "media_timestamp_outline",
    "feynman_learning_path",
    "atomic_knowledge_card",
)

private val EFFICIENCY_PATTERN_IDS = setOf(
    "meeting_minutes_actions",
    "weekly_report_highlights",
    "travel_life_itinerary",
    "interview_mock_resume_polish",
    "daily_review_top3",
)

private fun resolvePatternFilterBucket(pattern: SolPattern): String = when {
    pattern.category == SolPromptPatternCatalog.CAT_DEV -> "代码"
    pattern.id in WRITING_PATTERN_IDS -> "写作"
    pattern.id in BUSINESS_PATTERN_IDS -> "商业"
    pattern.id in RESEARCH_PATTERN_IDS -> "研究"
    pattern.id in EFFICIENCY_PATTERN_IDS -> "效率"
    pattern.category == SolPromptPatternCatalog.CAT_CREATOR ||
        pattern.category == SolPromptPatternCatalog.CAT_GLOBAL -> "写作"
    pattern.category == SolPromptPatternCatalog.CAT_READING -> "研究"
    else -> "效率"
}

private fun readClipboardPlainText(app: SolNextApp): String {
    val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    return runCatching {
        cm?.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty().trim()
    }.getOrDefault("")
}

/**
 * Sol Next Knowledge Vault & 32 Curated Prompt Patterns Sheet:
 * - Unified search across personal compiled knowledge skills and all 32 curated prompt patterns
 * - Clean segmented switch between "专业模板" (32 Sol Next prompt patterns) and "我的技能" (zero-bloat compiled memory skills)
 * - Automatic HTML-to-Markdown clean ingestion, #tag / [[wikilink]] extraction, and 1-tap apply to chat
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolKnowledgeVaultSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onRunPattern: (String) -> Unit = {},
) {
    val palette = rememberOrbitPalette(isDark)
    val hairline = palette.ink.copy(alpha = 0.08f)
    val skills by app.knowledgeCompiler.skills.collectAsState()
    val allPatterns = remember { SolPromptPatternCatalog.allPatterns() }

    // 0 = 我的技能, 1 = 专业模板 (defaults to templates when no personal skills exist yet)
    var activeTab by remember { mutableIntStateOf(if (app.knowledgeCompiler.skills.value.isEmpty()) 1 else 0) }
    var searchQuery by remember { mutableStateOf("") }

    // Personal skill capture state
    var captureOpen by remember { mutableStateOf(false) }
    var titleDraft by remember { mutableStateOf("") }
    var contentDraft by remember { mutableStateOf("") }
    var triggersDraft by remember { mutableStateOf("") }
    var selectedTagFilter by remember { mutableStateOf<String?>(null) }
    var expandedSkillId by remember { mutableStateOf<String?>(null) }
    var tipMsg by remember { mutableStateOf<String?>(null) }

    // Curated template state
    var selectedCategory by remember { mutableStateOf("全部") }
    var patternInputDraft by remember { mutableStateOf("") }
    var attachInputOpen by remember { mutableStateOf(false) }

    val draftLooksLikeHtml = remember(contentDraft) { looksLikeHtml(contentDraft) }
    val draftLinksAndTags = remember(titleDraft, contentDraft) {
        if (titleDraft.isBlank() && contentDraft.isBlank()) {
            emptyList<String>() to emptyList()
        } else {
            SolSuperToolkitEngine.extractMarkdownLinksAndTags("$titleDraft\n$contentDraft")
        }
    }

    // Build #tag / [[wikilink]] index across compiled skills
    val skillTagsMap = remember(skills) {
        skills.associate { sk ->
            val (links, tags) = SolSuperToolkitEngine.extractMarkdownLinksAndTags("${sk.title} ${sk.distilledRule}")
            val merged = LinkedHashSet<String>()
            tags.forEach { merged += it.lowercase(Locale.ROOT) }
            links.forEach { merged += it.lowercase(Locale.ROOT) }
            sk.triggers.take(4).forEach { t ->
                val clean = t.trim().trimStart('#').lowercase(Locale.ROOT)
                if (clean.length >= 2) merged += clean
            }
            sk.id to merged.toList()
        }
    }

    val filterTags = remember(skills, skillTagsMap) {
        val counts = LinkedHashMap<String, Int>()
        skills.forEach { sk ->
            skillTagsMap[sk.id].orEmpty().forEach { tag ->
                counts[tag] = (counts[tag] ?: 0) + 1
            }
        }
        counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(10)
            .map { it.key }
    }

    val visibleSkills = remember(skills, selectedTagFilter, searchQuery, skillTagsMap) {
        val targetTag = selectedTagFilter?.lowercase(Locale.ROOT)
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        skills.filter { sk ->
            val tags = skillTagsMap[sk.id].orEmpty()
            val matchesTag = targetTag.isNullOrBlank() ||
                targetTag in tags ||
                sk.title.contains(targetTag, ignoreCase = true) ||
                sk.distilledRule.contains(targetTag, ignoreCase = true)
            val matchesQuery = q.isBlank() ||
                sk.title.contains(q, ignoreCase = true) ||
                sk.distilledRule.contains(q, ignoreCase = true) ||
                tags.any { it.contains(q, ignoreCase = true) } ||
                sk.triggers.any { it.contains(q, ignoreCase = true) }
            matchesTag && matchesQuery
        }
    }

    val filteredPatterns = remember(selectedCategory, searchQuery, allPatterns) {
        val q = searchQuery.trim()
        val base = when {
            q.isNotBlank() -> SolPromptPatternCatalog.search(q)
            selectedCategory == "代码" -> SolPromptPatternCatalog.byCategory(SolPromptPatternCatalog.CAT_DEV)
            else -> allPatterns
        }
        if (selectedCategory == "全部") {
            base
        } else {
            base.filter { resolvePatternFilterBucket(it) == selectedCategory }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(palette.ink.copy(alpha = 0.16f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 6.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Header: Clean bold title + 1-tap capture trigger
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("知识库与专业模板"),
                        style = SolType.Title.copy(
                            fontSize = 22.sp,
                            lineHeight = 28.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.3).sp,
                        ),
                        color = palette.ink,
                    )
                    Text(
                        text = "瞬时调用个人技能与 ${allPatterns.size} 套自研专业模板",
                        style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.size(12.dp))

                Surface(
                    onClick = {
                        if (activeTab != 0) {
                            activeTab = 0
                            captureOpen = true
                        } else {
                            captureOpen = !captureOpen
                        }
                    },
                    shape = SolShapes.Pill,
                    color = if (activeTab == 0 && captureOpen) palette.surfaceHigh else palette.blueContainer,
                    border = BorderStroke(0.5.dp, hairline),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        OrbitIcon(
                            kind = if (activeTab == 0 && captureOpen) OrbitIconKind.CLOSE else OrbitIconKind.PLUS,
                            tint = if (activeTab == 0 && captureOpen) palette.ink2 else palette.onBlueContainer,
                            size = 14.dp,
                        )
                        Text(
                            text = if (activeTab == 0 && captureOpen) "收起" else "收录",
                            style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                            color = if (activeTab == 0 && captureOpen) palette.ink2 else palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            // Sleek Rounded Search Input Bar
            VaultSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = "搜索记忆、技能或 32 套专业模板",
                palette = palette,
                hairline = hairline,
            )

            // Clean 2-Segment Tabs
            VaultSegmentedTabs(
                options = listOf(
                    "我的技能 · ${visibleSkills.size}",
                    "专业模板 · ${filteredPatterns.size}",
                ),
                selectedIndex = activeTab,
                onSelect = { activeTab = it },
                palette = palette,
                hairline = hairline,
            )

            if (activeTab == 0) {
                // Inline Knowledge Capture Composer (smoothly revealed on demand)
                AnimatedVisibility(
                    visible = captureOpen,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    KnowledgeCaptureCard(
                        palette = palette,
                        hairline = hairline,
                        titleDraft = titleDraft,
                        onTitleChange = { titleDraft = it.take(48) },
                        contentDraft = contentDraft,
                        onContentChange = { contentDraft = it.take(6_000) },
                        triggersDraft = triggersDraft,
                        onTriggersChange = { triggersDraft = it.take(120) },
                        draftLooksLikeHtml = draftLooksLikeHtml,
                        draftLinksAndTags = draftLinksAndTags,
                        onPasteClipboard = {
                            val clip = readClipboardPlainText(app)
                            if (clip.isNotBlank()) {
                                contentDraft = clip.take(6_000)
                                tipMsg = if (looksLikeHtml(clip)) {
                                    "已粘贴网页片段，收录时将自动净化为干净正文"
                                } else {
                                    "已从剪贴板填入内容，点击下方按钮即可提炼收录"
                                }
                            } else {
                                tipMsg = "剪贴板中暂时没有文本内容"
                            }
                        },
                        onCompileAndSave = {
                            val wasHtml = looksLikeHtml(contentDraft)
                            val cleanedContent = if (wasHtml) {
                                val md = SolSuperToolkitEngine.execute("html_to_markdown", contentDraft).trim()
                                if (md.isNotBlank() && !md.startsWith("✗")) md else contentDraft.trim()
                            } else {
                                contentDraft.trim()
                            }
                            val (links, tags) = SolSuperToolkitEngine.extractMarkdownLinksAndTags("$titleDraft\n$cleanedContent")
                            val mergedTriggers = buildList {
                                if (triggersDraft.isNotBlank()) add(triggersDraft.trim())
                                tags.forEach { add(it) }
                                links.forEach { add(it) }
                            }.joinToString(",")

                            val compiled = app.knowledgeCompiler.addAndCompileKnowledge(
                                title = titleDraft,
                                rawContent = cleanedContent.ifBlank { contentDraft.trim() },
                                explicitTriggersCsv = mergedTriggers,
                            )
                            titleDraft = ""
                            contentDraft = ""
                            triggersDraft = ""
                            selectedTagFilter = null
                            captureOpen = false
                            tipMsg = if (wasHtml) {
                                "已净化网页并收录「${compiled.title}」（精简 ${compiled.compressionRatioPct}%）"
                            } else {
                                "已收录技能「${compiled.title}」（精简 ${compiled.compressionRatioPct}%）"
                            }
                        },
                    )
                }

                // Calm Feedback Banner
                if (!tipMsg.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = palette.greenSoft,
                        border = BorderStroke(0.5.dp, palette.green.copy(alpha = 0.20f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OrbitIcon(kind = OrbitIconKind.CHECK, tint = palette.green, size = 15.dp)
                            Text(
                                text = tipMsg!!,
                                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
                                color = palette.green,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .clickable { tipMsg = null },
                                contentAlignment = Alignment.Center,
                            ) {
                                OrbitIcon(kind = OrbitIconKind.CLOSE, tint = palette.green, size = 13.dp)
                            }
                        }
                    }
                }

                // Calm Single-Row Tag Filter (only when tags exist)
                if (filterTags.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        VaultFilterPill(
                            label = "全部",
                            selected = selectedTagFilter == null,
                            palette = palette,
                            hairline = hairline,
                            onClick = { selectedTagFilter = null },
                        )
                        filterTags.forEach { tag ->
                            val isSelected = selectedTagFilter.equals(tag, ignoreCase = true)
                            VaultFilterPill(
                                label = "#$tag",
                                selected = isSelected,
                                palette = palette,
                                hairline = hairline,
                                onClick = { selectedTagFilter = if (isSelected) null else tag },
                            )
                        }
                    }
                }

                if (visibleSkills.isEmpty()) {
                    VaultEmptyStateCard(
                        palette = palette,
                        hairline = hairline,
                        title = if (skills.isEmpty()) "还没有收录个人技能" else "未找到匹配的技能",
                        subtitle = if (skills.isEmpty()) {
                            "粘贴常用写作风格、项目规范或网页笔记，Sol Next 会提炼为轻量技能并在对话中按需调用。"
                        } else {
                            "试试调整关键词或清除筛选条件，查看全部已收录的个人技能。"
                        },
                        actionLabel = if (skills.isEmpty()) "+ 收录新技能" else "清除筛选",
                        onAction = {
                            if (skills.isEmpty()) {
                                captureOpen = true
                            } else {
                                selectedTagFilter = null
                                searchQuery = ""
                            }
                        },
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        visibleSkills.forEach { sk ->
                            val expanded = expandedSkillId == sk.id
                            val tags = skillTagsMap[sk.id].orEmpty()
                            CompiledSkillCard(
                                skill = sk,
                                tags = tags,
                                expanded = expanded,
                                palette = palette,
                                hairline = hairline,
                                onToggleExpand = { expandedSkillId = if (expanded) null else sk.id },
                                onToggleEnabled = { app.knowledgeCompiler.toggleEnabled(sk.id, it) },
                                onDelete = { app.knowledgeCompiler.deleteKnowledge(sk.id) },
                            )
                        }
                    }
                }
            } else {
                // Tab 1: 32 Curated Sol Next Prompt Patterns
                // Clean Single-Row Category Filter: 全部 / 写作 / 代码 / 商业 / 研究 / 效率
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TEMPLATE_FILTER_CATEGORIES.forEach { cat ->
                        VaultFilterPill(
                            label = cat,
                            selected = selectedCategory == cat,
                            palette = palette,
                            hairline = hairline,
                            onClick = { selectedCategory = cat },
                        )
                    }
                }

                // Optional Reference Context Attachment (collapsed by default to keep sheet calm & spacious)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.surface,
                    border = BorderStroke(0.5.dp, hairline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { attachInputOpen = !attachInputOpen }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OrbitIcon(
                                kind = OrbitIconKind.FILE,
                                tint = if (patternInputDraft.isNotBlank()) palette.blue else palette.ink3,
                                size = 16.dp,
                            )
                            Text(
                                text = if (patternInputDraft.isNotBlank()) {
                                    "已附带参考素材 · ${patternInputDraft.length} 字"
                                } else {
                                    "附带待处理素材（可选）"
                                },
                                style = SolType.Caption.copy(
                                    fontSize = 13.sp,
                                    fontWeight = if (patternInputDraft.isNotBlank()) FontWeight.Medium else FontWeight.Normal,
                                ),
                                color = if (patternInputDraft.isNotBlank()) palette.ink else palette.ink2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("粘贴"),
                                style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.blue,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .clickable {
                                        val clip = readClipboardPlainText(app)
                                        if (clip.isNotBlank()) {
                                            patternInputDraft = clip.take(4_000)
                                            attachInputOpen = true
                                        } else {
                                            attachInputOpen = true
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                            OrbitIcon(
                                kind = if (attachInputOpen) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                                tint = palette.ink3,
                                size = 15.dp,
                            )
                        }

                        AnimatedVisibility(
                            visible = attachInputOpen,
                            enter = fadeIn() + expandVertically(),
                            exit = fadeOut() + shrinkVertically(),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(0.5.dp)
                                        .background(hairline),
                                )
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    VaultTextInputBox(
                                        value = patternInputDraft,
                                        onValueChange = { patternInputDraft = it.take(4_000) },
                                        placeholder = "粘贴文章、草稿、代码或想法，点击下方任意模板立即套用",
                                        palette = palette,
                                        hairline = hairline,
                                        singleLine = false,
                                        minHeight = 76.dp,
                                    )
                                    if (patternInputDraft.isNotBlank()) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            Text(
                                                text = ai.sol.next.i18n.SolLabels.show("清空素材"),
                                                style = SolType.Caption.copy(fontSize = 13.sp),
                                                color = palette.ink3,
                                                modifier = Modifier
                                                    .clip(SolShapes.Pill)
                                                    .clickable { patternInputDraft = "" }
                                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Spacious Template Cards (Title + 2-Line Description + Clean Right Use/Chevron Action)
                if (filteredPatterns.isEmpty()) {
                    VaultEmptyStateCard(
                        palette = palette,
                        hairline = hairline,
                        title = "未找到匹配的专业模板",
                        subtitle = "换个关键词试试，或切回「全部」浏览全部 ${allPatterns.size} 套专业模板。",
                        actionLabel = "重置筛选",
                        onAction = {
                            searchQuery = ""
                            selectedCategory = "全部"
                        },
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        filteredPatterns.forEach { pattern ->
                            PromptPatternCard(
                                pattern = pattern,
                                hasAttachedMaterial = patternInputDraft.isNotBlank(),
                                palette = palette,
                                hairline = hairline,
                                onUse = {
                                    val finalPrompt = SolPromptPatternCatalog.applyPattern(
                                        patternId = pattern.id,
                                        userContent = patternInputDraft.trim(),
                                    )
                                    onRunPattern(finalPrompt)
                                    onDismiss()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VaultSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    palette: OrbitPalette,
    hairline: Color,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceHigh,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 46.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OrbitIcon(
                kind = OrbitIconKind.SEARCH,
                tint = palette.ink3,
                size = 18.dp,
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = SolType.Body.copy(
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = palette.ink,
                    ),
                    cursorBrush = SolidColor(palette.blue),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(palette.ink.copy(alpha = 0.08f))
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    OrbitIcon(
                        kind = OrbitIconKind.CLOSE,
                        tint = palette.ink2,
                        size = 12.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun VaultSegmentedTabs(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    palette: OrbitPalette,
    hairline: Color,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.surfaceHigh)
            .border(0.5.dp, hairline, RoundedCornerShape(12.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .then(
                        if (selected) {
                            Modifier
                                .background(palette.surface)
                                .border(0.5.dp, hairline, RoundedCornerShape(9.dp))
                        } else {
                            Modifier
                        },
                    )
                    .clickable(role = Role.Tab) { onSelect(idx) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = SolType.Label.copy(
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) palette.ink else palette.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun VaultFilterPill(
    label: String,
    selected: Boolean,
    palette: OrbitPalette,
    hairline: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = if (selected) palette.ink else palette.surface,
        border = if (selected) null else BorderStroke(0.5.dp, hairline),
    ) {
        Text(
            text = label,
            style = SolType.Label.copy(
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (selected) palette.bg else palette.ink2,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun PromptPatternCard(
    pattern: SolPattern,
    hasAttachedMaterial: Boolean,
    palette: OrbitPalette,
    hairline: Color,
    onUse: () -> Unit,
) {
    Surface(
        onClick = onUse,
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = pattern.title,
                    style = SolType.BodyStrong.copy(
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = pattern.subtitle,
                    style = SolType.Caption.copy(
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                    ),
                    color = palette.ink2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(palette.blueContainer)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = if (hasAttachedMaterial) "套用" else "使用",
                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.onBlueContainer,
                    maxLines = 1,
                    softWrap = false,
                )
                OrbitIcon(
                    kind = OrbitIconKind.CHEVRON_RIGHT,
                    tint = palette.onBlueContainer,
                    size = 13.dp,
                )
            }
        }
    }
}

@Composable
private fun CompiledSkillCard(
    skill: SolKnowledgeSkillCompiler.CompiledKnowledgeSkill,
    tags: List<String>,
    expanded: Boolean,
    palette: OrbitPalette,
    hairline: Color,
    onToggleExpand: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        onClick = onToggleExpand,
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = skill.title,
                    style = SolType.BodyStrong.copy(
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = if (skill.enabled) palette.ink else palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SolSwitch(
                    checked = skill.enabled,
                    onCheckedChange = onToggleEnabled,
                )
            }

            Text(
                text = skill.distilledRule,
                style = SolType.Caption.copy(
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                ),
                color = if (skill.enabled) palette.ink2 else palette.ink3,
                maxLines = if (expanded) 12 else 2,
                overflow = TextOverflow.Ellipsis,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(hairline),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val metaText = buildList {
                    tags.take(2).forEach { add("#$it") }
                    add("命中 ${skill.hitCount} 次")
                }.joinToString(" · ")

                Text(
                    text = metaText,
                    style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                Text(
                    text = ai.sol.next.i18n.SolLabels.show("删除"),
                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = palette.red,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .clickable(onClick = onDelete)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun KnowledgeCaptureCard(
    palette: OrbitPalette,
    hairline: Color,
    titleDraft: String,
    onTitleChange: (String) -> Unit,
    contentDraft: String,
    onContentChange: (String) -> Unit,
    triggersDraft: String,
    onTriggersChange: (String) -> Unit,
    draftLooksLikeHtml: Boolean,
    draftLinksAndTags: Pair<List<String>, List<String>>,
    onPasteClipboard: () -> Unit,
    onCompileAndSave: () -> Unit,
) {
    val canSave = contentDraft.trim().length >= 6
    val (draftLinks, draftTags) = draftLinksAndTags

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("收录新知识"),
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("粘贴剪贴板"),
                    style = SolType.Label.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.blue,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .clickable(onClick = onPasteClipboard)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }

            VaultTextInputBox(
                value = titleDraft,
                onValueChange = onTitleChange,
                placeholder = "标题（如：写作规范 / 周报格式）",
                palette = palette,
                hairline = hairline,
                singleLine = true,
            )

            VaultTextInputBox(
                value = contentDraft,
                onValueChange = onContentChange,
                placeholder = "粘贴笔记、规则或网页内容，自动提炼为轻技能（支持 #标签 与 [[双向关联]]）",
                palette = palette,
                hairline = hairline,
                singleLine = false,
                minHeight = 92.dp,
            )

            if (draftLooksLikeHtml || draftTags.isNotEmpty() || draftLinks.isNotEmpty()) {
                val summary = buildList {
                    if (draftLooksLikeHtml) add("将自动净化网页结构")
                    draftTags.take(3).forEach { add("#$it") }
                    draftLinks.take(2).forEach { add("[[$it]]") }
                }.joinToString(" · ")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (draftLooksLikeHtml) palette.green else palette.blue),
                    )
                    Text(
                        text = summary,
                        style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 17.sp),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            VaultTextInputBox(
                value = triggersDraft,
                onValueChange = onTriggersChange,
                placeholder = "触发关键词（选填，逗号分隔，留空自动提取）",
                palette = palette,
                hairline = hairline,
                singleLine = true,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .clip(SolShapes.Pill)
                    .background(palette.blue)
                    .alpha(if (canSave) 1f else 0.42f)
                    .clickable(enabled = canSave, role = Role.Button, onClick = onCompileAndSave),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("提炼并收录"),
                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.onBlue,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun VaultTextInputBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    palette: OrbitPalette,
    hairline: Color,
    singleLine: Boolean,
    minHeight: androidx.compose.ui.unit.Dp = 44.dp,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.surfaceHigh)
            .border(0.5.dp, hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 11.dp),
        contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                style = SolType.Caption.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                color = palette.ink3,
                maxLines = if (singleLine) 1 else 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            maxLines = if (singleLine) 1 else 6,
            textStyle = SolType.Body.copy(
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = palette.ink,
            ),
            cursorBrush = SolidColor(palette.blue),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun VaultEmptyStateCard(
    palette: OrbitPalette,
    hairline: Color,
    title: String,
    subtitle: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(palette.surfaceHigh)
                    .border(0.5.dp, hairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                OrbitIcon(
                    kind = OrbitIconKind.BRAIN,
                    tint = palette.ink2,
                    size = 22.dp,
                )
            }
            Text(
                text = title,
                style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
                textAlign = TextAlign.Center,
            )
            Text(
                text = subtitle,
                style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = palette.ink2,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(2.dp))
            Box(
                modifier = Modifier
                    .height(42.dp)
                    .clip(SolShapes.Pill)
                    .background(palette.blue)
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = actionLabel,
                    style = SolType.Label.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.onBlue,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
