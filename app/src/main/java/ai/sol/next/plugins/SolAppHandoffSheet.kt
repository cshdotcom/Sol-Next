package ai.sol.next.plugins

import ai.sol.next.SolNextApp
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.LocalSolStrings
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolAppHandoffSheet(initialText:String="",onDraftAccepted:(String)->Unit,onDismiss:()->Unit) {
    val context=LocalContext.current
    val app=context.applicationContext as? SolNextApp
    val originalOwner=rememberSaveable { app?.auth?.account?.value?.uid?.toString().orEmpty() }
    val originalThread=rememberSaveable { app?.conversations?.activeThread()?.id.orEmpty() }
    fun sameConversation()=originalOwner==app?.auth?.account?.value?.uid?.toString().orEmpty() &&
        originalThread==app?.conversations?.activeThread()?.id.orEmpty()
    val language=LocalSolLanguage.current
    val strings=LocalSolStrings.current
    fun tr(c:String,e:String)=SolZeroBlindspotLocalizer.tr(language,c,e,strings)
    fun clipboard():String?=runCatching {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.primaryClip?.takeIf {it.itemCount>0}?.getItemAt(0)?.text?.toString()
    }.getOrNull()
    var input by rememberSaveable {mutableStateOf(initialText)}
    var output by rememberSaveable {mutableStateOf("")}
    var pendingId by rememberSaveable {mutableStateOf("")}
    var pendingMode by rememberSaveable {mutableStateOf("")}
    var selectedKey by rememberSaveable {mutableStateOf("")}
    var notice by rememberSaveable {mutableStateOf("")}
    var targets by remember {mutableStateOf(emptyList<SolAppHandoff.Target>())}
    var loading by remember {mutableStateOf(true)}
    var refresh by remember {mutableIntStateOf(0)}
    var confirm by remember {mutableStateOf<SolAppHandoff.Target?>(null)}
    val draftCallback by rememberUpdatedState(onDraftAccepted)
    val dismissCallback by rememberUpdatedState(onDismiss)
    LaunchedEffect(refresh) {
        loading=true
        try {targets=withContext(Dispatchers.IO){SolAppHandoff.discover(context)}}
        catch(c:CancellationException){throw c}
        catch(_:Exception){targets=emptyList();notice=tr("未能读取应用列表，请刷新。","Could not load apps. Try refreshing.")}
        finally {loading=false}
    }
    val launcher=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {result->
        val mode=SolAppHandoffContract.Mode.entries.firstOrNull {it.name==pendingMode}
        if(pendingId.isNotEmpty() && mode!=null) {
            val reply=runCatching {
                val data=result.data
                val text=if(mode==SolAppHandoffContract.Mode.PROCESS_TEXT)data?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                    else data?.getStringExtra(SolAppHandoffContract.EXTRA_RESULT)
                SolAppHandoffContract.reply(mode,pendingId,result.resultCode==Activity.RESULT_OK,text,
                    data?.getStringExtra(SolAppHandoffContract.EXTRA_ID),data?.getStringExtra(SolAppHandoffContract.EXTRA_STATUS),
                    data?.getIntExtra(SolAppHandoffContract.EXTRA_VERSION,-1))
            }.getOrElse {SolAppHandoffContract.Reply(SolAppHandoffContract.Kind.INVALID)}
            output=if(sameConversation() && reply.kind==SolAppHandoffContract.Kind.REVIEW)reply.text else ""
            notice=if(!sameConversation())tr("账号或对话已改变，请回到原对话重新发起。","The account or conversation changed. Return to the original conversation and start again.")
                else when(reply.kind) {
                    SolAppHandoffContract.Kind.REVIEW->tr("收到返回文本，请核对或编辑后带回草稿。","Text received. Review or edit it before adding it to your draft.")
                    SolAppHandoffContract.Kind.CANCELLED->tr("已取消，尚未收到处理结果。输入内容已保留。","Cancelled without a result. Your input is retained.")
                    SolAppHandoffContract.Kind.NO_RETURN->tr("已从分享应用返回，普通分享不提供结果回传。可复制结果后点击下方按钮读取。","Returned from the share app. Regular sharing has no result channel. Copy the result there, then read it below.")
                    SolAppHandoffContract.Kind.INVALID->tr("返回内容缺失、过长或与本次请求不匹配，未带入对话。","The reply is missing, too long or does not match this request. Nothing was added to the conversation.")
                }
            pendingId="";pendingMode=""
        }
    }
    fun modeLabel(mode:SolAppHandoffContract.Mode)=when(mode) {
        SolAppHandoffContract.Mode.PROTOCOL->tr("可回传处理结果","Returns a result")
        SolAppHandoffContract.Mode.PROCESS_TEXT->tr("系统文本处理，可回传","Android text processing with return")
        SolAppHandoffContract.Mode.SHARE->tr("普通分享，手动带回结果","Share text, bring the result back manually")
    }
    ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding().padding(horizontal=20.dp)
            .verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(tr("与手机应用协作","Work with phone apps"),style=MaterialTheme.typography.titleLarge)
            Text(tr("选择已安装的应用，并确认交给它的文字。收到结果后先核对，再带回当前对话草稿。","Choose an installed app and confirm the text it receives. Review any returned result before adding it to the current conversation draft."))
            OutlinedTextField(value=input,onValueChange={input=it},enabled=pendingId.isBlank(),modifier=Modifier.fillMaxWidth(),
                label={Text(tr("交给应用的内容","Text to hand off"))},minLines=3,maxLines=7,
                isError=input.length>SolAppHandoffContract.MAX_TEXT_CHARS,
                supportingText={Text("${input.length} / ${SolAppHandoffContract.MAX_TEXT_CHARS}")})
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled=pendingId.isBlank(),onClick={
                    val text=clipboard()
                    if(SolAppHandoffContract.validText(text)){input=text!!;notice=""}
                    else notice=tr("剪贴板没有可用的文字，或超过传输长度。","The clipboard has no usable text, or exceeds the transfer limit.")
                }){Text(tr("粘贴输入","Paste input"))}
                TextButton(enabled=!loading && pendingId.isBlank(),onClick={refresh++}){Text(tr("刷新应用","Refresh apps"))}
            }
            if(loading)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(!loading && targets.isEmpty())Text(tr("未发现能接收文本的应用。安装支持系统分享或文本处理的应用后，再刷新列表。","No compatible text handlers were found. Install an app supporting Android sharing or text processing, then refresh."))
            for(target in targets) {
                OutlinedButton(onClick={selectedKey=target.key},enabled=pendingId.isBlank(),modifier=Modifier.fillMaxWidth()) {
                    RadioButton(selected=selectedKey==target.key,onClick=null)
                    Column(Modifier.weight(1f).padding(start=8.dp)) {
                        Text(target.label,style=MaterialTheme.typography.titleSmall)
                        Text(target.packageName,style=MaterialTheme.typography.bodySmall)
                        Text(modeLabel(target.mode),style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            val selected=targets.firstOrNull {it.key==selectedKey}
            Button(enabled=selected!=null && pendingId.isBlank() && SolAppHandoffContract.validText(input),onClick={confirm=selected}) {
                Text(tr("确认交给所选应用","Review handoff"))
            }
            if(notice.isNotEmpty())Text(notice,style=MaterialTheme.typography.bodyMedium)
            HorizontalDivider()
            Text(tr("结果预览","Result preview"),style=MaterialTheme.typography.titleMedium)
            OutlinedButton(enabled=pendingId.isBlank(),onClick={
                val text=clipboard()
                if(SolAppHandoffContract.validText(text) && sameConversation()) {
                    output=text!!;notice=tr("已读取剪贴板，请确认这是本次处理结果。","Clipboard read. Confirm this is the intended result.")
                } else notice=tr("没有可带回的文本，或原对话已改变。","No usable result, or the original conversation changed.")
            }){Text(tr("从剪贴板读取结果","Read result from clipboard"))}
            if(output.isNotEmpty()) {
                OutlinedTextField(value=output,onValueChange={output=it},modifier=Modifier.fillMaxWidth(),minLines=3,maxLines=8,
                    label={Text(tr("核对返回内容","Review returned text"))},isError=output.length>SolAppHandoffContract.MAX_TEXT_CHARS)
                Button(enabled=SolAppHandoffContract.validText(output),onClick={
                    if(sameConversation()){draftCallback(output);dismissCallback()}
                    else notice=tr("原对话已改变，请重新发起。","The original conversation changed. Start again.")
                }){Text(tr("带回对话草稿","Add to conversation draft"))}
            }
            TextButton(onClick=onDismiss){Text(tr("关闭","Close"))}
            Spacer(Modifier.height(16.dp))
        }
    }
    confirm?.let {target->
        AlertDialog(onDismissRequest={confirm=null},title={Text(tr("交给 ${target.label}？","Send to ${target.label}?"))},
            text={Column(Modifier.heightIn(max=330.dp).verticalScroll(rememberScrollState())) {
                Text(target.packageName)
                Text(modeLabel(target.mode))
                Text(tr("以下文字将交给这款应用，其账号与服务设置由该应用管理。","This app will receive the following text. Its own account and service settings apply."))
                Text(input,Modifier.padding(top=12.dp))
            }},confirmButton={TextButton(onClick={
                confirm=null
                if(!sameConversation())notice=tr("原对话已改变，请重新发起。","The original conversation changed. Start again.")
                else try {
                    val id=UUID.randomUUID().toString()
                    val intent=SolAppHandoff.intent(context,target,input,id)
                    output="";pendingId=id;pendingMode=target.mode.name
                    notice=tr("已打开 ${target.label}，等待返回。","Opened ${target.label}. Waiting for it to return.")
                    launcher.launch(intent)
                } catch(_:Exception) {
                    pendingId="";pendingMode=""
                    notice=tr("未能打开所选应用，内容已保留。请刷新应用列表。","Could not open the selected app. Your input is retained. Refresh the app list.")
                }
            }){Text(tr("确认打开并传入文字","Open and hand off text"))}},
            dismissButton={TextButton(onClick={confirm=null}){Text(tr("取消","Cancel"))}})
    }
}
