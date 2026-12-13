package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.*
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.personal.AssistantFollowUps.Candidate
import ai.sol.next.personal.AssistantFollowUps.Item
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import kotlinx.coroutines.*

private class Words(val language: String) {
    operator fun invoke(zh: String, en: String, ru: String) = when (language.substringBefore('-')) {
        "en" -> en
        "ru" -> ru
        else -> zh
    }
    val title get() = invoke("等待跟进","Follow-ups","Ожидаю ответа")
    val signIn get() = invoke("请先登录，跟进记录按账号隔离。","Sign in to access your follow-ups.","Войдите для доступа к своим записям.")
    val unavailable get() = invoke("暂时无法读取，请刷新重试。","Could not read records. Refresh to retry.","Записи недоступны. Обновите список.")
    val save get() = invoke("保存","Save","Сохранить")
    val cancel get() = invoke("取消","Cancel","Отмена")
    val add get() = invoke("新增跟进","New follow-up","Добавить")
    val waiting get() = invoke("等待回复","Waiting","Ожидаю")
    val review get() = invoke("待核对","To review","Проверить")
    val done get() = invoke("已结案","Closed","Закрыто")
    val late get() = invoke("已逾期","Overdue","Просрочено")
    val stale get() = invoke("48 小时未登记回复","No reply logged for 48 h","Без ответа 48 ч")
    val close get() = invoke("确认结案","Confirm closure","Закрыть дело")
    val edit get() = invoke("编辑","Edit","Изменить")
    val delete get() = invoke("删除","Delete","Удалить")
    val reject get() = invoke("不相关，继续等","Discard reply","Не подходит")
    val reopen get() = invoke("重新跟进","Reopen","Открыть снова")
    val reply get() = invoke("登记答复","Log reply","Записать ответ")
    val who get() = invoke("在等谁","Waiting for","От кого ждёте ответ")
    val subject get() = invoke("等待事项","What is pending?","Что ожидается")
    val due get() = invoke("截止时间","Deadline","Срок")
    val candidate get() = invoke("候选答复","Proposed reply","Возможный ответ")
    val incoming get() = invoke("从值守消息选择","Choose from inbox duty","Из дежурных сообщений")
    fun counts(n: AssistantFollowUps.Totals) =
        invoke("待跟进 ${n.open} · 逾期 ${n.overdue} · 待核对 ${n.review}",
            "${n.open} open · ${n.overdue} overdue · ${n.review} to review",
            "В работе ${n.open} · Просрочено ${n.overdue} · Проверить ${n.review}")
}

@Composable
fun FollowUpEntry(app: SolNextApp, onOpen: () -> Unit) {
    val words = Words(LocalSolLanguage.current.code)
    val account by app.auth.account.collectAsState()
    val uid = account?.uid.orEmpty()
    var counts by remember(uid) { mutableStateOf<AssistantFollowUps.Totals?>(null) }
    var failed by remember(uid) { mutableStateOf(false) }
    LaunchedEffect(uid) {
        if (uid.isBlank()) return@LaunchedEffect
        try {
            counts = withContext(Dispatchers.IO) {
                AssistantFollowUps.totals(AssistantFollowUps.store(app,uid).list(),System.currentTimeMillis())
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    val summary = when {
        uid.isBlank() -> words.signIn
        failed -> words.unavailable
        counts?.open == 0 || counts == null -> words("记录等待对象、期限和答复","Track people, deadlines and replies","Участники, сроки и ответы")
        else -> words.counts(checkNotNull(counts))
    }
    WorkEntry(words.title,summary,OrbitIconKind.CLOCK,Modifier.testTag("sol-followups-entry"),onClick=onOpen)
}

private enum class Action { EDIT, ANSWER, CLOSE, REJECT, REOPEN, DELETE }
private data class Form(val action: Action, val row: Item?)
private typealias Save = (Int, (AssistantFollowUps.Store) -> Unit) -> Unit

@Composable
fun SolFollowUpSheet(app: SolNextApp, onDismiss: () -> Unit) {
    val t = Words(LocalSolLanguage.current.code)
    val account by app.auth.account.collectAsState()
    val uid = remember { account?.uid.orEmpty() }
    if (uid != account?.uid.orEmpty()) { LaunchedEffect(Unit) { onDismiss() }; return }
    val scope = rememberCoroutineScope()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    var rows by remember { mutableStateOf(emptyList<Item>()) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var form by remember { mutableStateOf<Form?>(null) }
    var message by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    fun open(action: Action, item: Item? = null) {
        if (!busy) { problem="";message="";form=Form(action,item) }
    }
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(15_000)
            now=System.currentTimeMillis()
            zone=ZoneId.systemDefault()
        }
    }
    LaunchedEffect(refresh) {
        if (uid.isBlank()) return@LaunchedEffect
        busy=true
        try {
            rows=withContext(Dispatchers.IO) { AssistantFollowUps.store(app,uid).list() }
            loaded=true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { loaded=false;message=t.unavailable }
        finally {busy=false}
    }
    val save: Save = { nextTab, operation ->
        if (!busy) {
            busy=true
            scope.launch {
                try {
                    rows=withContext(Dispatchers.IO) {
                        val db=AssistantFollowUps.store(app,uid)
                        operation(db)
                        db.list()
                    }
                    now=System.currentTimeMillis()
                    tab=nextTab
                    message=when (form?.action) {
                        Action.ANSWER -> t("答复已登记，核对后再结案。","Reply logged. Review before closing.","Ответ записан. Проверьте перед закрытием.")
                        Action.CLOSE -> t.done
                        Action.DELETE -> t("跟进记录已删除","Follow-up deleted","Запись удалена")
                        else -> t("已更新本机记录","Local record updated","Запись сохранена на устройстве")
                    }
                    form=null
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: AssistantFollowUps.Stale) {
                    form=null;message=t("记录已变化，请重新核对。","Record changed. Review again.","Запись изменилась. Проверьте ещё раз.")
                    refresh++
                } catch (_: AssistantFollowUps.Duplicate) {
                    problem=t("这条消息已关联其他跟进。","This message is already linked to another follow-up.","Это сообщение уже связано с другим делом.")
                } catch (_: Exception) {
                    problem=t("未确认保存，请检查内容或重新打开。","Save not confirmed. Check the entry or reopen.","Сохранение не подтверждено. Проверьте данные.")
                } finally {busy=false}
            }
        }
    }
    val count=AssistantFollowUps.totals(rows,now)
    val visible=rows.filter { when(tab) {
        1 -> it.candidate!=null && !it.closed
        2 -> it.overdue(now) || it.stale(now)
        3 -> it.closed
        else -> !it.closed
    } }.sortedWith(if(tab==3)compareByDescending<Item> {it.closedAt}
        else compareByDescending<Item>{it.overdue(now)}.thenByDescending {it.stale(now)}.thenBy {it.dueAt.takeIf { d -> d>0 } ?: Long.MAX_VALUE})
    OrbitWorkSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.92f).navigationBarsPadding().padding(horizontal=18.dp)
            .testTag("sol-followups"),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                WorkHeading(t.title,OrbitIconKind.CLOCK,Modifier.weight(1f))
                if (uid.isNotBlank() && loaded) Button({open(Action.EDIT)},enabled=!busy,modifier=Modifier.testTag("followup-add")) { Text(t.add) }
            }
            if (uid.isBlank()) Text(t.signIn)
            else if (!loaded && !busy) {
                Text(message,color=MaterialTheme.colorScheme.error)
                OutlinedButton({message="";refresh++}) {Text(t("刷新","Refresh","Обновить"))}
            } else {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (loaded) {
                    WorkTabs(listOf(t("在办","Open","В работе")+" ${count.open}",t.review+" ${count.review}",
                        t("需跟进","Due or stale","Нужен контроль")+" "+rows.count {it.overdue(now)||it.stale(now)},t.done+" ${count.closed}"),tab) {
                        tab=it;message=""
                    }
                    key(tab) {
                        LazyColumn(Modifier.fillMaxWidth().weight(1f),verticalArrangement=Arrangement.spacedBy(12.dp),
                            contentPadding=PaddingValues(bottom=24.dp)) {
                            if(message.isNotBlank()) item {Text(message,color=MaterialTheme.colorScheme.primary)}
                            if(visible.isEmpty()) item {
                                WorkPanel(toned=true) {
                                    Text(if(tab==0)t("等报价、等材料、等确认","Quotes, files or confirmations","Счета, документы и согласования")
                                        else t("这里暂时没有记录","No matching follow-ups","Пока нет записей"),
                                        style=MaterialTheme.typography.titleMedium)
                                    Text(t("本机加密保存。登记答复不会自动结案，也不会向对方发消息。",
                                        "Encrypted on this device. Logging a reply never closes the item or messages anyone.",
                                        "Записи зашифрованы на устройстве. Ответ не закрывает дело и никому не отправляется."))
                                }
                            }
                            items(visible,key={it.id}) { item -> FollowUpCard(t,item,now,zone) {open(it,item)} }
                            item { Text(t("状态按本机时间更新，未登记答复满 48 小时会标出。",
                                "Waits without a logged reply are flagged after 48 hours.",
                                "Если ответ не записан за 48 часов, появится отметка."),
                                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    }
                }
            }
        }
    }
    form?.let { f -> key(f) { FollowUpDialog(app,uid,t,f,zone,busy,problem,save) { form=null } } }
}

@Composable
private fun FollowUpCard(t: Words, row: Item, now: Long, zone: ZoneId, select: (Action) -> Unit) {
    val colors=MaterialTheme.colorScheme
    WorkPanel(Modifier.testTag("followup-item-${row.id}")) {
        Text(row.who,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
        Text(row.subject,style=MaterialTheme.typography.bodyLarge)
        val status=buildList {
            if(row.closed) add(t.done+" · "+AssistantFollowUps.date(row.closedAt,zone))
            else {
                add(if(row.candidate==null)t.waiting else t.review)
                if(row.overdue(now)) add(t.late)
                if(row.stale(now)) add(t.stale)
            }
        }
        Text(status.joinToString(" · "),color=if(row.overdue(now)||row.stale(now))colors.error else colors.primary,
            style=MaterialTheme.typography.labelLarge)
        Text(t("开始","Since","С")+" "+AssistantFollowUps.date(row.waitingSince,zone)+
            if(row.dueAt>0)"\n"+t.due+" "+AssistantFollowUps.date(row.dueAt,zone) else "",
            style=MaterialTheme.typography.bodyMedium,color=colors.onSurfaceVariant)
        row.candidate?.let { reply ->
            HorizontalDivider(color=colors.outlineVariant)
            Text((if(row.closed)t("已核对答复","Reviewed reply","Проверенный ответ") else t.candidate)+" · "+AssistantFollowUps.date(reply.at,zone),
                style=MaterialTheme.typography.labelLarge,color=colors.primary)
            Text(reply.text)
            if(reply.source.isNotBlank()) Text(reply.source,color=colors.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement=Arrangement.spacedBy(7.dp),verticalAlignment=Alignment.CenterVertically) {
            if(row.closed) OutlinedButton({select(Action.REOPEN)}) {Text(t.reopen)}
            else {
                if(row.candidate!=null) Button({select(Action.CLOSE)},modifier=Modifier.testTag("followup-close")) {Text(t.close)}
                OutlinedButton({select(Action.ANSWER)},modifier=Modifier.testTag("followup-reply")) {
                    Text(if(row.candidate==null)t.reply else t("更换答复","Replace reply","Заменить ответ"))
                }
                if(row.candidate!=null) TextButton({select(Action.REJECT)}) {Text(t.reject)}
                TextButton({select(Action.EDIT)},modifier=Modifier.testTag("followup-edit")) {Text(t.edit)}
            }
            TextButton({select(Action.DELETE)},modifier=Modifier.testTag("followup-delete")) {Text(t.delete,color=colors.error)}
        }
    }
}

@Composable
private fun FollowUpDialog(
    app: SolNextApp, uid: String, t: Words, form: Form, zone: ZoneId,
    busy: Boolean, problem: String, save: Save, dismiss: () -> Unit,
) {
    val row=form.row
    var person by remember { mutableStateOf(row?.who.orEmpty()) }
    var subject by remember { mutableStateOf(row?.subject.orEmpty()) }
    var deadline by remember { mutableStateOf(AssistantFollowUps.date(row?.dueAt ?: 0,zone)) }
    var earlier by remember { mutableStateOf(false) }
    var startText by remember { mutableStateOf("") }
    var reply by remember { mutableStateOf("") }
    var selection by remember { mutableStateOf<Candidate?>(null) }
    var choices by remember { mutableStateOf<List<Candidate>?>(null) }
    var lookupFailed by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val due=remember(deadline,zone) { AssistantFollowUps.due(deadline,zone) }
    val started=remember(startText,zone) { AssistantFollowUps.due(startText,zone) }
    val validStart = started!=null && started<=System.currentTimeMillis()
    val safePerson=remember(person) { AssistantFollowUps.acceptable(person,80) }
    val safeSubject=remember(subject) { AssistantFollowUps.acceptable(subject,500) }
    val safeReply=remember(reply) { AssistantFollowUps.acceptable(reply,600) }
    val edit=form.action==Action.EDIT
    val answering=form.action==Action.ANSWER
    val canApply=when(form.action) {
        Action.EDIT -> safePerson && safeSubject && due!=null && validStart
        Action.ANSWER -> safeReply && !reading
        else -> true
    }
    val title=when(form.action) {
        Action.EDIT -> if(row==null)t.add else t.edit
        Action.ANSWER -> t.reply
        Action.CLOSE -> t.close
        Action.REJECT -> t.reject
        Action.REOPEN -> t.reopen
        Action.DELETE -> t.delete
    }
    val colors=MaterialTheme.colorScheme
    val sensitive=t("请去除敏感信息，并检查字数。","Remove sensitive details and check the length.",
        "Удалите конфиденциальные данные и проверьте длину.")
    AlertDialog(
        onDismissRequest={ if(!busy)dismiss() },
        title={Text(title)},
        text={
            Column(Modifier.fillMaxWidth().heightIn(max=520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                if(edit) {
                    OutlinedTextField(person,{person=it},label={Text(t.who)},singleLine=true,
                        isError=person.isNotBlank()&&!safePerson,modifier=Modifier.fillMaxWidth().testTag("followup-person"))
                    OutlinedTextField(subject,{subject=it},label={Text(t.subject)},minLines=2,maxLines=5,
                        isError=subject.isNotBlank()&&!safeSubject,modifier=Modifier.fillMaxWidth().testTag("followup-subject"))
                    if(person.isNotBlank()&&!safePerson || subject.isNotBlank()&&!safeSubject) Text(sensitive,color=colors.error)
                    OutlinedTextField(deadline,{deadline=it},label={Text(t.due)},singleLine=true,isError=due==null,
                        placeholder={Text("2027-01-08 16:30")},modifier=Modifier.fillMaxWidth().testTag("followup-due"))
                    Text(if(due==null)t("请输入有效的本地日期和时间","Enter a valid local date and time","Проверьте дату и время")
                        else t("可留空","Optional","Необязательно")+" · "+zone.id,
                        style=MaterialTheme.typography.bodySmall,color=if(due==null)colors.error else colors.onSurfaceVariant)
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                        for (hours in listOf(24,48,168)) TextButton({
                            deadline=AssistantFollowUps.date(System.currentTimeMillis()+hours*3_600_000L,zone)
                        }) { Text(if(hours==168)t("7 天后","+7 days","+7 дней") else t("$hours 小时后","+$hours h","+$hours ч")) }
                        TextButton({deadline=""}) {Text(t("清空","Clear","Убрать"))}
                    }
                    if(row==null) {
                        if(!earlier) TextButton({earlier=true},modifier=Modifier.testTag("followup-earlier")) {
                            Text(t("已在等待？补记开始时间","Already waiting? Set the start time","Уже ждёте? Укажите начало"))
                        } else {
                            OutlinedTextField(startText,{startText=it},singleLine=true,isError=!validStart,
                                label={Text(t("开始等待时间","Waiting since","Начало ожидания"))},
                                placeholder={Text("yyyy-MM-dd HH:mm")},
                                modifier=Modifier.fillMaxWidth().testTag("followup-start"))
                            if(!validStart) Text(t("请填写有效的过去时间。","Choose a valid time in the past.",
                                "Укажите прошедшее время."),color=colors.error)
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                TextButton({startText=AssistantFollowUps.date(System.currentTimeMillis()-AssistantFollowUps.STALE_MS,zone)}) {
                                    Text(t("48 小时前","48 hours ago","48 часов назад"))
                                }
                                TextButton({earlier=false;startText=""}) {Text(t("从现在起","Start now","Сейчас"))}
                            }
                        }
                    }
                    if(row!=null && (person.trim()!=row.who || subject.trim()!=row.subject))
                        Text(t("更改对象或事项会重新计时并移除原候选答复。",
                            "Changing the person or subject restarts the wait and removes the previous reply.",
                            "Изменение адресата или темы начнёт отсчёт заново и уберёт прежний ответ."),color=colors.error)
                } else if(row!=null) {
                    Text(row.who,fontWeight=FontWeight.SemiBold)
                    Text(row.subject)
                    if(answering) {
                        OutlinedTextField(reply,{reply=it;selection=null},minLines=3,maxLines=6,
                            label={Text(t.candidate)},isError=reply.isNotBlank()&&!safeReply,
                            modifier=Modifier.fillMaxWidth().testTag("followup-answer"))
                        if(reply.isNotBlank()&&!safeReply) Text(sensitive,color=colors.error)
                        Text(selection?.let { it.source+" · "+AssistantFollowUps.date(it.at,zone) }
                            ?: t("手动输入或粘贴。只登记，不发送。","Type or paste. Saved locally, never sent.",
                                "Введите или вставьте текст. Без отправки."),style=MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick={
                            reading=true;lookupFailed=false
                            scope.launch {
                                try {
                                    choices=withContext(Dispatchers.IO) {
                                        SolDutyDesk.get(app).followUpReplies(uid,row,System.currentTimeMillis())
                                    }
                                } catch(cancel:CancellationException) {throw cancel}
                                catch(_:Exception){lookupFailed=true;choices=null}
                                finally {reading=false}
                            }
                        },enabled=!busy&&!reading,modifier=Modifier.testTag("followup-choose-duty")) {Text(t.incoming)}
                        if(reading) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if(lookupFailed) Text(t.unavailable,color=colors.error)
                        choices?.let { incoming ->
                            Text(if(incoming.isEmpty())t("值守记录中没有等待开始后的同名来信，可手动登记。",
                                "No same-name message since the wait started. You can enter one manually.",
                                "Новых сообщений с этим именем нет. Добавьте ответ вручную.")
                            else t("仅按同名筛选。请核对来源和事项，点选后再保存。",
                                "Names may coincide. Check the source and subject before saving.",
                                "Имена могут совпадать. Сверьте источник и тему перед сохранением."),
                                style=MaterialTheme.typography.bodyMedium)
                            incoming.forEach { candidate ->
                                WorkEntry(candidate.text,candidate.source+" · "+AssistantFollowUps.date(candidate.at,zone),
                                    OrbitIconKind.CHAT_BACK,selected=selection==candidate,enabled=!busy) {
                                    reply=candidate.text;selection=candidate;choices=null
                                }
                            }
                        }
                    } else {
                        row.candidate?.let { candidate ->
                            HorizontalDivider()
                            Text(candidate.text)
                            if(candidate.source.isNotBlank())Text(candidate.source,style=MaterialTheme.typography.bodySmall)
                        }
                        Text(when(form.action) {
                            Action.CLOSE -> t("已核对此答复，确认事项已办妥？","Does this reply resolve the item?","Этот ответ решает вопрос?")
                            Action.DELETE -> t("删除这条跟进和答复？原始消息不受影响。","Delete this follow-up and reply? The original message stays intact.",
                                "Удалить запись и ответ? Исходное сообщение сохранится.")
                            Action.REJECT -> t("移除答复，保留原等待时间？","Remove this reply and keep the original waiting time?",
                                "Убрать ответ и сохранить исходное время ожидания?")
                            else -> t("清除旧答复并从现在重新等待？原期限保留。","Clear the reply and restart the wait? The deadline stays unchanged.",
                                "Очистить ответ и начать ожидание заново? Срок не изменится.")
                        },color=if(form.action==Action.DELETE) colors.error else colors.onSurface)
                    }
                }
                if(problem.isNotEmpty())Text(problem,color=colors.error)
            }
        },
        confirmButton={
            Button(onClick={
                val stamp=System.currentTimeMillis()
                val selected=selection
                val name=person.trim();val task=subject.trim();val body=reply.trim()
                when(form.action) {
                    Action.EDIT -> save(0) { it.save(row,name,task,checkNotNull(due),stamp,checkNotNull(started)) }
                    Action.ANSWER -> save(1) { db ->
                        val target=checkNotNull(row)
                        if(selected!=null && selected !in SolDutyDesk.get(app).followUpReplies(uid,target,stamp))
                            throw AssistantFollowUps.Stale()
                        db.record(target,selected ?: Candidate(body,stamp),stamp)
                    }
                    Action.CLOSE -> save(3) { it.close(checkNotNull(row),stamp,confirmed=true) }
                    Action.DELETE -> save(if(row?.closed==true)3 else 0) { it.delete(checkNotNull(row)) }
                    Action.REJECT -> save(0) { it.reject(checkNotNull(row)) }
                    Action.REOPEN -> save(0) { it.reopen(checkNotNull(row),stamp) }
                }
            },enabled=canApply&&!busy,modifier=Modifier.testTag(if(edit||answering)"followup-save" else "followup-confirm-"+form.action.name.lowercase())) {
                Text(if(edit||answering)t.save else title)
            }
        },
        dismissButton={TextButton({if(!busy)dismiss()},enabled=!busy) {Text(t.cancel)}},
    )
}
