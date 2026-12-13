package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.SolDrawerOrganization
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLabels
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.*

/** Optional project view. The standard drawer and original conversations stay untouched. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SolProjectLibrary(app:SolNextApp,onDismiss:()->Unit,onSelect:(String)->Unit) {
    val user by app.auth.account.collectAsState()
    val owner=user?.uid.orEmpty()
    val model=remember(owner){SolDrawerOrganization(app,owner){app.auth.account.value?.uid.orEmpty()}}
    val org by model.state.collectAsState()
    val ready by model.ready.collectAsState()
    val error by model.failed.collectAsState()
    val scope=rememberCoroutineScope()
    val lang=LocalSolLanguage.current.code
    fun t(zh:String,en:String,ru:String)=when(lang) {"en"->en;"ru"->ru;else->SolLabels.show(zh)}
    val threads by app.conversations.threads.collectAsState()
    var project by remember(owner){mutableStateOf("")}
    var draft by remember(owner){mutableStateOf("")}
    var query by remember(owner){mutableStateOf("")}
    var deleting by remember(owner){mutableStateOf(false)}
    var create by remember(owner){mutableStateOf(false)}
    LaunchedEffect(model){model.load()}
    val filtered by produceState(initialValue=emptyList<ai.sol.next.core.chat.SolConversationStore.ConversationThread>(),
        key1=threads,key2=org,key3=project to query) {
        val selected=project
        val keyword=query.trim()
        val data=threads
        val groups=org
        if(keyword.isNotEmpty())delay(100)
        value=withContext(Dispatchers.Default) {
            data.filter { row->
                (selected.isEmpty() || groups.membership[row.id]==selected) &&
                    (keyword.isBlank() || row.title.contains(keyword,true) || row.turns.any {
                        it.intentText.contains(keyword,true) || it.replyText.contains(keyword,true)
                    })
            }.sortedWith(compareByDescending<ai.sol.next.core.chat.SolConversationStore.ConversationThread> {
                it.id in groups.pinned
            }.thenByDescending {it.updatedAtMs})
        }
    }
    ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(16.dp),
            verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(t("项目与会话","Projects and chats","Проекты и диалоги"),style=MaterialTheme.typography.titleLarge)
            if(error)Text(t("分组暂不可用，原对话未更改","Groups unavailable. Chats are unchanged.","Группы недоступны. Диалоги сохранены."))
            OutlinedTextField(query,{query=it},label={Text(t("搜索标题和对话正文","Search messages","Поиск сообщений"))},singleLine=true,modifier=Modifier.fillMaxWidth())
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilterChip(project.isBlank(),{project=""},{Text(t("全部","All","Все"))})
                org.projects.forEach { (id,name)->FilterChip(project==id,{project=id},{Text(name)}) }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TextButton({create=true;draft=""},enabled=ready){Text(t("新建分组","New group","Новая группа"))}
                if(project.isNotEmpty()) {
                    TextButton({draft=org.projects[project].orEmpty();create=false},enabled=ready){Text(t("改名","Rename","Переименовать"))}
                    TextButton({deleting=true},enabled=ready){Text(t("移除分组","Remove group","Удалить группу"))}
                }
            }
            if(create || draft.isNotEmpty()) {
                OutlinedTextField(draft,{draft=it.take(48)},singleLine=true,modifier=Modifier.fillMaxWidth(),
                    label={Text(t("分组名称","Group name","Название"))})
                Row {
                    TextButton({create=false;draft=""}) {Text(t("取消","Cancel","Отмена"))}
                    Button({
                        val key=if(create)UUID.randomUUID().toString() else project
                        val title=draft.trim()
                        scope.launch {
                            model.update { it.copy(projects=it.projects+(key to title)) }
                            project=key;create=false;draft=""
                        }
                    },enabled=draft.isNotBlank() && ready){Text(t("保存","Save","Сохранить"))}
                }
            }
            LazyColumn(Modifier.weight(1f,false)) {
                items(filtered,key={it.id}) { thread->
                    HorizontalDivider()
                    TextButton({if(owner==app.auth.account.value?.uid.orEmpty())onSelect(thread.id)}) {Text(thread.title)}
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton({scope.launch {model.update { state->
                            val pins=if(thread.id in state.pinned) state.pinned-thread.id else state.pinned+thread.id
                            state.copy(pinned=pins)
                        }}},enabled=ready) {
                            Text(if(thread.id in org.pinned)t("取消置顶","Unpin","Открепить") else t("置顶","Pin","Закрепить"))
                        }
                        org.projects.forEach { (id,name)->
                            val member=org.membership[thread.id]==id
                            TextButton({scope.launch { model.update { it.copy(membership=if(member)it.membership-thread.id else it.membership+(thread.id to id)) }}},enabled=ready){
                                Text((if(member)"✓ " else "+ ")+name)
                            }
                        }
                    }
                }
            }
        }
    }
    if(deleting)AlertDialog(onDismissRequest={deleting=false},title={Text(t("仅移除分组，保留对话？","Keep chats and remove group?","Удалить группу, сохранив диалоги?"))},
        confirmButton={TextButton({
            val id=project
            scope.launch {model.update {it.copy(projects=it.projects-id,membership=it.membership.filterValues { value->value!=id })}
                project="";deleting=false;draft=""}
        }){Text(t("确认","Confirm","Подтвердить"))}},
        dismissButton={TextButton({deleting=false}){Text(t("取消","Cancel","Отмена"))}})
}
