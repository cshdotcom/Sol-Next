package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Scoped SAF streams only. Never derive local filesystem paths from provider document IDs. */
internal class FolderAccess(private val app:SolNextApp,uid:String?,private val current:()->Boolean) {
    private val resolver=app.contentResolver
    private val permissions=object:FolderCatalog.Access {
        override fun readable(tree:String)=resolver.persistedUriPermissions.any {
            it.isReadPermission && it.uri.toString()==tree
        }
        override fun takeRead(tree:String) {
            resolver.takePersistableUriPermission(Uri.parse(tree),Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        override fun releaseRead(tree:String) {
            resolver.releasePersistableUriPermission(Uri.parse(tree),Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    private val catalog=FolderCatalog(app.noBackupFilesDir,uid,permissions)
    private val projection=arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED)
    private fun requireCurrent() {
        if(!current())throw CancellationException("Folder session changed")
    }
    private fun tree(raw:String):Uri {
        val uri=Uri.parse(raw)
        require(uri.scheme=="content" && !uri.authority.isNullOrBlank() && DocumentsContract.isTreeUri(uri))
        require(uri.pathSegments.size==2 && DocumentsContract.getTreeDocumentId(uri).isNotBlank())
        return uri
    }
    private fun row(c:Cursor):FolderSearch.Node {
        fun string(column:String)=c.getColumnIndex(column).takeIf {it>=0 && !c.isNull(it)}?.let {c.getString(it)}.orEmpty()
        fun number(column:String)=c.getColumnIndex(column).takeIf {it>=0 && !c.isNull(it)}?.let {c.getLong(it)}?.takeIf {it>=0}
        val mime=string(Document.COLUMN_MIME_TYPE).take(160)
        return FolderSearch.Node(
            id=string(Document.COLUMN_DOCUMENT_ID),name=FolderSearch.displayName(string(Document.COLUMN_DISPLAY_NAME).take(512)),
            directory=mime==Document.MIME_TYPE_DIR,mime=mime,bytes=number(Document.COLUMN_SIZE),
            modified=number(Document.COLUMN_LAST_MODIFIED)?.takeIf {it>0},
        )
    }
    private suspend fun <T> read(block:(CancellationSignal,()->Boolean)->T):T=withContext(Dispatchers.IO) {
        requireCurrent()
        suspendCancellableCoroutine { cont->
            val signal=CancellationSignal()
            cont.invokeOnCancellation {signal.cancel()}
            try {
                val result=block(signal){cont.isActive && current()}
                requireCurrent()
                if(cont.isActive)cont.resume(result)
            } catch(e:Exception) {
                if(cont.isActive)cont.resumeWithException(e)
            }
        }
    }
    private fun metadata(root:Uri,id:String,signal:CancellationSignal):FolderSearch.Node {
        val document=DocumentsContract.buildDocumentUriUsingTree(root,id)
        val value=resolver.query(document,projection,null,null,null,signal)?.use {c->
            if(c.moveToFirst())row(c) else null
        } ?: throw IOException("Unavailable document")
        check(value.id==id && value.name.isNotBlank())
        return value
    }

    suspend fun list()=withContext(Dispatchers.IO){requireCurrent();catalog.list()}
    suspend fun remove(link:FolderCatalog.Link)=withContext(Dispatchers.IO) {
        val context=currentCoroutineContext()
        catalog.remove(link){context.ensureActive();current()}
    }
    suspend fun select(uri:Uri,old:FolderCatalog.Link?):FolderCatalog.Link=read {signal,active->
        val root=tree(uri.toString())
        val chosen=metadata(root,DocumentsContract.getTreeDocumentId(root),signal)
        require(chosen.directory)
        catalog.add(root.toString(),chosen.name,old,active)
    }

    suspend fun scan(link:FolderCatalog.Link,progress:(Int,Int)->Unit):FolderSearch.Scan=withContext(Dispatchers.IO) {
        requireCurrent()
        catalog.checkAccess(link)
        val root=tree(link.tree)
        val rootId=DocumentsContract.getTreeDocumentId(root)
        val result=FolderSearch.scan(rootId,children={parent,remaining->
            read {signal,active->
                val uri=DocumentsContract.buildChildDocumentsUriUsingTree(root,parent)
                resolver.query(uri,projection,null,null,null,signal)?.use {cursor->
                    val nodes=ArrayList<FolderSearch.Node>()
                    while(nodes.size<remaining && cursor.moveToNext()) {
                        if(nodes.size%32==0 && !active())throw CancellationException("Folder search stopped")
                        nodes+=row(cursor)
                    }
                    val more=(nodes.size>=remaining && cursor.moveToNext()) ||
                        cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING)==true
                    FolderSearch.Page(nodes,more)
                } ?: throw IOException("Folder unavailable")
            }
        },progress=progress)
        requireCurrent()
        catalog.checkAccess(link)
        result
    }

    /** Re-read identity and metadata before and after the copy. No name or URI from a search
     * field is ever used to construct a file path. Only the selected, verified bytes are published. */
    suspend fun importItem(link:FolderCatalog.Link,item:FolderSearch.Item,remaining:Int):SolFileAssistantManager.SolFileEntry =
        read {signal,active->
            val root=tree(link.tree)
            catalog.checkAccess(link)
            val n=item.node
            check(FolderSearch.matches(n,metadata(root,n.id,signal)) && active())
            val uri=DocumentsContract.buildDocumentUriUsingTree(root,n.id)
            val body=resolver.openAssetFileDescriptor(uri,"r",signal)?.use {fd->
                fd.createInputStream().use {stream->
                    FolderSearch.copyBounded(stream,minOf(FolderSearch.MAX_FILE,remaining),n.bytes,active)
                }
            } ?: throw IOException("No content stream")
            check(FolderSearch.matches(n,metadata(root,n.id,signal)))
            catalog.checkAccess(link)
            val ext=n.name.substringAfterLast('.',"bin").lowercase(Locale.ROOT)
                .takeIf {it.matches(Regex("[a-z0-9]{1,10}"))} ?: "bin"
            check(active())
            app.fileAssistant.saveBytes("docs",n.name.substringBeforeLast('.'),ext,body,
                n.mime.takeIf {it.matches(Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+"))} ?: "application/octet-stream",
                caption=n.name,autoSaveToGallery=false)
        }
}
