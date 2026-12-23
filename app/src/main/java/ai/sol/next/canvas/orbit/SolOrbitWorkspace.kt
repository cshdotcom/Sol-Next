package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.solUi
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private data class Destination(val id:String,val icon:OrbitIconKind,val name:String,val subtitle:String="",val aliases:String="")
@Composable private fun label(zh:String,en:String,ru:String):String = when(LocalSolLanguage.current.code) {
    "en"->en;"ru"->ru;else->solUi(zh)
}

@Composable internal fun SolOrbitWorkspace(app:SolNextApp,isDark:Boolean,onClose:()->Unit,onOpen:(String)->Unit) {
    val p=rememberOrbitPalette(isDark)
    val desktop by app.desktopBridge.state.collectAsState()
    val snapshot by app.vscreenPool.snapshot.collectAsState()
    val files by app.fileAssistant.files.collectAsState()
    val turn by app.session.liveTurn.collectAsState()
    val active=turn?.takeIf {it.active && it.threadId==app.conversations.activeThread().id}
    val screenCount=snapshot.slots.count { app.vscreenPool.controlKey(it.id)!=null }
    var query by remember {mutableStateOf("")}
    var tab by rememberSaveable {mutableIntStateOf(0)}
    val groups=listOf(
        label("常用","Quick access","Главное"),label("开发","Develop","Разработка"),
        label("助理","Assistant","Помощник"),label("连接","Connections","Подключения"))
    val rows=listOf(
        listOf(
            Destination("codex",OrbitIconKind.BRAIN,"${ai.sol.next.agentDisplayName} CLI",label("规划、继续和审阅任务","Plan, resume and review","План и проверка"),"cli codex"),
                Destination("experience",OrbitIconKind.VIRTUAL_PHONE,label("手机预演","Rehearsal","Репетиция"),
                    label("检查操作路径与本机经验","Review learned paths","История действий"),"shadow 预演 学习"),
                Destination("team",OrbitIconKind.BRAIN,label("协作工作区","Team workspace","Совместная работа"),
                    label("预演分工、查看证据和交付结果","Preview, review and deliver","План и результаты"),"swarm 协作 预演 team"),
            *if (ai.sol.next.dsh.hasLocalHost) arrayOf(
                Destination("dsh",OrbitIconKind.BRAIN,"DSH Go",
                    label("本机工作台 · 处理资料与文件","On-device workspace","Локальная среда"),"harness 工作台")
            ) else emptyArray(),
            Destination("projects",OrbitIconKind.LAYERS,label("项目与会话","Projects and chats","Проекты и диалоги"),label("搜索、置顶与分组","Search, pin and group","Поиск и группы")),
            Destination("desk",OrbitIconKind.CLOCK,solUi("任务中心"),active?.let {solUi(it.statusHint)} ?: label("核对进度，补做未完成项","Review progress and unfinished work","Прогресс и незавершённые задачи"),"steps progress 进展"),
            Destination("screens",OrbitIconKind.VIRTUAL_PHONE,label("虚拟屏","Virtual screens","Виртуальные экраны"),
                "$screenCount / 4 · "+label("预览、接管与交还","Preview, take over or return","Просмотр и управление"),"phone parallel 手机 多屏"),
            Destination("steps",OrbitIconKind.PLAY,solUi("执行与教学"),label("编辑步骤，保存成可复用技能","Review and reuse a workflow","Изменить и сохранить сценарий"),"教我 workflow"),
            Destination("results",OrbitIconKind.FILE,solUi("成果与版本"),"${files.size} · "+label("文件、快照与 CSV 核对","Files, snapshots and CSV checks","Файлы, версии и проверка CSV"),"office 文件 csv 表格"),
            Destination("duty",OrbitIconKind.CHAT_BACK,label("消息值守","Inbox duty","Дежурство"),
                label("试跑规则、审核回复与人工接管","Test rules, review drafts and take over","Правила, ответы и ручная проверка"),"客服 值班 客户 脚本 service replies"),
            Destination("automation",OrbitIconKind.REFRESH,label("自动化","Automations","Автоматизация"),label("定时任务与长期目标","Schedules and goals","Расписание и цели"),"定时计划 reminders"),
            Destination("library",OrbitIconKind.HISTORY,label("报告归档","Reports","Архив отчётов"),"","报告 历史记录 history")
        ),
        listOf(
            Destination("desktop",OrbitIconKind.TOOLS,label("终端与变更","Terminal and changes","Терминал и изменения"),
                if(desktop.online)desktop.platform+" · "+desktop.cwd.takeLast(42) else label("连接电脑后查看工作区和 Git 差异","Connect to review your workspace and Git diff","Подключите компьютер для просмотра Git"),"git worktree diff 审核 项目"),
            Destination("github",OrbitIconKind.GRID_LIBRARY,"GitHub",label("仓库、议题和合并请求","Repositories, issues and PRs","Репозитории, задачи и PR"),"pull request 代码"),
            Destination("capabilities",OrbitIconKind.LAYERS,label("插件与技能","Plugins and skills","Плагины и навыки"),label("描述需求，自动准备工具","Describe your goal to prepare tools","Подобрать инструменты по задаче"),"codex mcp 市场 官方"),
            Destination("browser",OrbitIconKind.SEARCH,label("内置浏览器","Browser","Браузер"),label("网页预览与表格提取","Preview pages and extract tables","Просмотр страниц и таблицы"),"web 预览"),
            Destination("mini",OrbitIconKind.POP_OUT,label("小程序","Mini apps","Мини-приложения"))
        ),
        listOf(
            Destination("events",OrbitIconKind.CLOCK,label("事件待办","Event tasks","Задачи по событиям")),
            Destination("assist",OrbitIconKind.GRID_LIBRARY,label("个人助理","Personal assistant","Помощник"),
                label("通话、翻译、写作、阅读与创作","Talk, translate, write and create","Звонки, перевод и тексты")),
            Destination("assist/brief",OrbitIconKind.CLOCK,label("今日简报","Daily brief","Сводка дня")),
            Destination("memory",OrbitIconKind.BRAIN,solUi("个人记忆与提醒")),
            Destination("notice",OrbitIconKind.CLOCK,solUi("通知转待办")),
            Destination("trip",OrbitIconKind.EDIT,solUi("行程改期")),
            Destination("agents",OrbitIconKind.LAYERS,label("智能体","Agents","Агенты")),
            Destination("skills",OrbitIconKind.PLAY,solUi("技能检查")),
            Destination("pet",OrbitIconKind.GEM,label("我的伙伴","Companion","Компаньон")),
            Destination("super",OrbitIconKind.GRID_LIBRARY,solUi("Sol 效率工坊"))
        ),
        listOf(
            Destination("models",OrbitIconKind.SETTINGS,label("模型服务","Providers","Модели"),"","API key BYOK"),
            Destination("plugins",OrbitIconKind.TOOLS,label("连接器","Connectors","Подключения"),"MCP · A2A"),
            Destination("touch",OrbitIconKind.VIRTUAL_PHONE,solUi("触控体检")),
            Destination("language",OrbitIconKind.CHAT_BACK,label("语言","Language","Язык")),
            Destination("settings",OrbitIconKind.SETTINGS,solUi("设置"))
        )
    )
    val view=if(query.isBlank())rows[tab] else rows.flatten().filter {
        (it.name+" "+it.subtitle+" "+it.id+" "+it.aliases).contains(query.trim(),true)
    }
    val featured=query.isBlank() && tab==0
    val focus=rows.first().first { it.id=="desk" }
    val shortcuts=if(featured)view.filter {it.id=="screens" || it.id=="results"} else emptyList()
    val entries=if(featured)view.filterNot {it==focus || it in shortcuts} else view
    val closeLabel=label("关闭","Close","Закрыть")
    Dialog(onDismissRequest=onClose,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        OrbitWorkspaceTheme(p) {
            Surface(Modifier.widthIn(max=850.dp).fillMaxWidth(.97f).fillMaxHeight(.94f).testTag("sol-workspace"),
                color=p.bg,shape=RoundedCornerShape(27.dp),border=BorderStroke(.7.dp,p.border)) {
                BoxWithConstraints(Modifier.imePadding()) {
                    val wide=maxWidth.value / LocalDensity.current.fontScale>=600
                    val compact=maxHeight<420.dp
                    val pad=if(wide)26.dp else 16.dp
                    Column(Modifier.fillMaxSize().padding(horizontal=pad)) {
                        Spacer(Modifier.height(if(compact)4.dp else 14.dp))
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            WorkHeading(label("工作区","Workspace","Рабочая область"),OrbitIconKind.GRID_LIBRARY,Modifier.weight(1f))
                            IconButton(onClick=onClose,modifier=Modifier.semantics {contentDescription=closeLabel}) {
                                OrbitIcon(OrbitIconKind.CLOSE,p.ink,21.dp)
                            }
                        }
                        Spacer(Modifier.height(if(compact)0.dp else 7.dp))
                        WorkSearch(query,{query=it},label("搜索工具或任务","Search tools and tasks","Поиск инструментов и задач"),
                            Modifier.testTag("sol-workspace-search"))
                        if(query.isBlank()) {
                            Spacer(Modifier.height(if(compact)0.dp else 5.dp))
                            WorkTabs(groups,tab){tab=it}
                        }
                        key(tab,query.isNotBlank()) {
                            LazyColumn(Modifier.fillMaxWidth().weight(1f),verticalArrangement=Arrangement.spacedBy(9.dp),
                                contentPadding=PaddingValues(top=8.dp,bottom=24.dp)) {
                                if(featured) {
                                    item(key="focus") {
                                        WorkspaceFocus(
                                            eyebrow=if(active==null)label("当前会话","Current chat","Текущий диалог") else focus.name,
                                            title=active?.intentText?.takeIf {it.isNotBlank()} ?: focus.name,
                                            detail=focus.subtitle,
                                            onClick={onOpen(focus.id)}
                                        )
                                    }
                                    item(key="quick") {
                                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                                            horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                            shortcuts.forEach { entry->
                                                WorkspaceShortcut(entry,if(entry.id=="screens")"$screenCount / 4" else files.size.toString(),
                                                    p,Modifier.weight(1f).fillMaxHeight()){onOpen(entry.id)}
                                            }
                                        }
                                    }
                                }
                                if(view.isEmpty())item {
                                    WorkPanel {Text(label("没有匹配的入口","No matches","Нет совпадений"),color=p.ink2)}
                                }
                                val cols=if(wide)2 else 1
                                items(entries.chunked(cols),key={it.first().id}) { group->
                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                        group.forEach { d->
                                            WorkEntry(d.name,d.subtitle,d.icon,Modifier.weight(1f)){onOpen(d.id)}
                                        }
                                        if(group.size<cols)Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun WorkspaceShortcut(entry:Destination,value:String,p:OrbitPalette,modifier:Modifier,onClick:()->Unit) {
    Surface(onClick=onClick,modifier=modifier,shape=RoundedCornerShape(18.dp),
        border=BorderStroke(.7.dp,p.border),color=p.surface) {
        Column(Modifier.padding(horizontal=14.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                OrbitIcon(entry.icon,p.blue,20.dp)
                Spacer(Modifier.weight(1f))
                Text(value,color=p.blue,fontSize=16.sp,fontFamily=FontFamily.Serif,fontWeight=FontWeight.SemiBold)
            }
            Text(entry.name,color=p.ink,fontSize=15.sp,lineHeight=21.sp,fontWeight=FontWeight.SemiBold)
        }
    }
}

@Composable private fun WorkspaceFocus(eyebrow:String,title:String,detail:String,onClick:()->Unit) {
    val navy=Color(0xFF172B51)
    Surface(onClick=onClick,shape=RoundedCornerShape(21.dp),color=navy,modifier=Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().heightIn(min=131.dp)) {
            Box(Modifier.matchParentSize()) {
                Image(painterResource(ai.sol.next.R.drawable.sol_paris_sky),null,contentScale=ContentScale.Crop,
                    modifier=Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(.66f))
                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                    0f to navy,.34f to navy,.51f to navy.copy(alpha=.88f),.69f to navy.copy(alpha=.12f),1f to Color.Transparent)))
            }
            Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(.57f).padding(start=17.dp,top=15.dp,bottom=15.dp),
                verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    OrbitSparkleMark(13.dp,tint=Color(0xFFF1CE90))
                    Text(eyebrow,color=Color(0xFFFFDFA6),fontSize=12.sp,lineHeight=16.sp,
                        letterSpacing=.6.sp,fontWeight=FontWeight.Medium)
                }
                Text(title,fontFamily=FontFamily.Serif,fontWeight=FontWeight.SemiBold,fontSize=21.sp,lineHeight=26.sp,
                    color=Color.White,maxLines=2,overflow=TextOverflow.Ellipsis)
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(detail,color=Color(0xFFE1E9FB),fontSize=12.sp,lineHeight=17.sp,maxLines=2,overflow=TextOverflow.Ellipsis,
                        modifier=Modifier.weight(1f,fill=false))
                    OrbitIcon(OrbitIconKind.CHEVRON_RIGHT,Color.White,13.dp)
                }
            }
        }
    }
}

@Composable
internal fun OrbitWorkspaceTheme(p:OrbitPalette, content:@Composable ()->Unit) {
    val base=if(p.isDark) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme=base.copy(
        background=p.bg,onBackground=p.ink,surface=p.surface,onSurface=p.ink,
        surfaceVariant=p.surfaceHigh,onSurfaceVariant=p.ink2,primary=p.blue,onPrimary=p.onBlue,
        primaryContainer=p.blueContainer,onPrimaryContainer=p.onBlueContainer,
        secondary=p.blue,onSecondary=p.onBlue,secondaryContainer=p.blueContainer,onSecondaryContainer=p.onBlueContainer,
        tertiary=p.amber,tertiaryContainer=p.amberSoft,onTertiaryContainer=p.ink,surfaceTint=p.blue,
        surfaceContainerLowest=p.surface,surfaceContainerHighest=p.surfaceHigh,
        surfaceContainerLow=p.surface,surfaceContainer=p.surface,surfaceContainerHigh=p.surfaceHigh,
        outline=p.ink3,outlineVariant=p.border,error=p.red
    ),shapes=MaterialTheme.shapes.copy(
        extraSmall=RoundedCornerShape(12.dp),small=RoundedCornerShape(14.dp),
        medium=RoundedCornerShape(17.dp),large=RoundedCornerShape(21.dp),extraLarge=RoundedCornerShape(26.dp)
    ),content=content)
}
