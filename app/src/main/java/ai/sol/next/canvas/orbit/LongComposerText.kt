package ai.sol.next.canvas.orbit

import android.content.Context
import android.os.Parcelable
import android.graphics.text.LineBreaker
import android.util.SparseArray
import android.widget.EditText
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import ai.sol.next.i18n.solTr

/** Keeps the complete editable text outside Android saved-instance-state transactions. */
internal open class LongComposerEditText(context:Context):EditText(context) {
    private var pendingMirror:Runnable?=null
    private var flushMirror:(()->Unit)?=null
    init {
        // A free-form prompt is not a login or address field. Android's AutofillManager
        // otherwise parcels the *whole* draft over Binder on every large paste.
        importantForAutofill=IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        isSaveEnabled=false
        isSaveFromParentEnabled=false
        breakStrategy=LineBreaker.BREAK_STRATEGY_SIMPLE
        hyphenationFrequency=android.text.Layout.HYPHENATION_FREQUENCY_NONE
    }
    override fun getAutofillType()=AUTOFILL_TYPE_NONE
    override fun getAutofillValue():android.view.autofill.AutofillValue?=null
    override fun dispatchSaveInstanceState(container:SparseArray<Parcelable>)=Unit
    override fun dispatchRestoreInstanceState(container:SparseArray<Parcelable>)=Unit
    override fun setSelection(index:Int) {super.setSelection(index.coerceIn(0,text?.length ?: 0))}
    override fun setSelection(start:Int,stop:Int) {
        val length=text?.length ?: 0
        super.setSelection(start.coerceIn(0,length),stop.coerceIn(0,length))
    }
    fun mirrorDraft(onDraft:(String,Int)->Unit) {
        pendingMirror?.let(::removeCallbacks)
        val publish={onDraft(text?.toString().orEmpty(),selectionEnd.coerceIn(0,text?.length ?: 0))}
        flushMirror=publish
        if((text?.length ?: 0)<8192) {
            publish();flushMirror=null;pendingMirror=null
        } else {
            val runnable=Runnable {pendingMirror=null;flushMirror=null;publish()}
            pendingMirror=runnable
            postDelayed(runnable,48L)
        }
    }
    override fun onDetachedFromWindow() {
        pendingMirror?.let(::removeCallbacks);pendingMirror=null
        flushMirror?.invoke();flushMirror=null
        super.onDetachedFromWindow()
    }
}

@Composable
internal fun LongMessageReader(text:String,onCopy:(String)->Unit,onDismiss:()->Unit) {
    val pages=remember(text){LongTextPages(text)}
    Dialog(onDismissRequest=onDismiss) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(.88f),shape=MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    TextButton(onClick={onCopy(text)}){Text(solTr("复制全文","Copy all"))}
                    TextButton(onClick=onDismiss){Text(solTr("关闭","Close"))}
                }
                LazyColumn(Modifier.weight(1f).testTag("long-message-reader"),verticalArrangement=Arrangement.spacedBy(0.dp)) {
                    items(pages.count,key={it}) { index ->
                        SelectionContainer {Text(pages.page(index),style=MaterialTheme.typography.bodyLarge)}
                    }
                }
            }
        }
    }
}
