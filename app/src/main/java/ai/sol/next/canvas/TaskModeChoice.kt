package ai.sol.next.canvas

import ai.sol.next.i18n.LocalSolLanguage
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

/** No screenshot, message or callback goes in saved-instance state. */
internal class TaskModeChoice(
    val text: String,
    val attachment: Boolean,
    val running: Boolean,
    val choose: (Boolean?) -> Unit,
)

@Composable
internal fun TaskModeChoiceDialog(prompt:TaskModeChoice) {
    val language = LocalSolLanguage.current
    val labels = ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(language)
    val copy = ai.sol.next.i18n.SubmissionCopy.forLanguage(language)
    Dialog(onDismissRequest = { prompt.choose(null) }) {
        Surface(shape=RoundedCornerShape(26.dp), tonalElevation=4.dp,
            modifier=Modifier.fillMaxWidth().testTag("task-mode-choice")) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text(copy.title, style=MaterialTheme.typography.titleLarge)
                if (prompt.running) Text(copy.running, style=MaterialTheme.typography.bodyMedium)
                if(prompt.text.isNotBlank() || prompt.attachment) {
                    Surface(shape=RoundedCornerShape(14.dp), color=MaterialTheme.colorScheme.surfaceVariant) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            if(prompt.text.isNotBlank()) Text(prompt.text.take(180) +
                                if(prompt.text.length>180)"…" else "", style=MaterialTheme.typography.bodySmall, maxLines=4,
                                overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            if(prompt.attachment) Text(copy.withAttachment,
                                style=MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Text("${labels.modeChat} · ${copy.chatHint}", style=MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick={prompt.choose(false)},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("task-mode-chat-only")) {
                    Text(copy.chat)
                }
                Text("${labels.modeTask} · ${copy.taskHint}", style=MaterialTheme.typography.bodyMedium)
                Button(onClick={prompt.choose(true)},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("task-mode-execute")) {
                    Text(copy.execute)
                }
                TextButton(onClick={prompt.choose(null)},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("task-mode-cancel")) {
                    Text(copy.cancel)
                }
            }
        }
    }
}
