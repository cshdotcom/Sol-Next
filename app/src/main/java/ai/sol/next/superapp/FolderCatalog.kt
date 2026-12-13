package ai.sol.next.superapp

import ai.sol.next.personal.SolLocalCipher
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Only explicitly selected roots survive a restart. No document index or search terms are saved. */
internal class FolderCatalog(private val root:File, uid:String?, private val access:Access) {
    interface Access {
        fun readable(tree:String):Boolean
        fun takeRead(tree:String)
        fun releaseRead(tree:String)
    }

    @Serializable data class Link(val id:String,val owner:String,val tree:String,val title:String,val managed:Boolean)
    data class Listed(val link:Link,val readable:Boolean)

    companion object {
        private val lock=Any()
        private const val MAX_LINKS=128
    }

    private val owner=MessageDigest.getInstance("SHA-256")
        .digest((if(uid.isNullOrBlank())"guest" else "account/$uid").toByteArray())
        .joinToString(""){"%02x".format(it)}
    private val file=File(root,"saf-folders-v1.enc")
    private val cipher=SolLocalCipher("sol_saf_folders_v1")

    private fun load():List<Link> {
        if(!file.exists())return emptyList()
        check(file.isFile && file.length() in 1..2_000_000L)
        val json=cipher.decrypt(file.readBytes()).decodeToString(throwOnInvalidSequence=true)
        return Json.decodeFromString<List<Link>>(json).also { links->
            check(links.size<=MAX_LINKS && links.distinctBy {it.id}.size==links.size)
            check(links.all {it.tree.isNotBlank() && it.owner.length==64 && it.id.isNotBlank()})
        }
    }
    private fun save(links:List<Link>) {
        check(links.size<=MAX_LINKS)
        val box=cipher.encrypt(Json.encodeToString(links).toByteArray())
        check(box.size<=2_000_000)
        SolLocalCipher.writeBytesAtomically(file,box)
    }

    fun list():List<Listed> = synchronized(lock) {
        load().filter {it.owner==owner}.map {Listed(it,access.readable(it.tree))}
    }
    fun checkAccess(link:Link)=synchronized(lock) {
        check(link.owner==owner && link in load() && access.readable(link.tree))
    }

    /** URI grants belong to the Android app. A different account must pick the same URI itself. */
    fun add(tree:String,title:String,replace:Link?,current:()->Boolean):Link=synchronized(lock) {
        require(tree.isNotBlank() && tree.length<=4096 && title.isNotBlank())
        val old=load()
        check(current() && (replace==null || replace.owner==owner && replace in old))
        val duplicate=old.firstOrNull {it.tree==tree && it.owner==owner}
        val already=access.readable(tree)
        val next=Link(duplicate?.id ?: UUID.randomUUID().toString(),owner,tree,title.take(200),
            !already || old.any {it.tree==tree && it.managed})
        val others=old.filterNot {it==replace || it==duplicate}
        check(others.size<MAX_LINKS)
        var committed=false
        try {
            if(!already)access.takeRead(tree)
            check(access.readable(tree) && current())
            save(listOf(next)+others)
            committed=true
            if(replace!=null && replace.tree!=tree) {
                // If release fails keep the previous entry visible, allowing another removal attempt.
                try {releaseIfLast(replace,others)}
                catch(e:Exception) {
                    if(others.size+2<=MAX_LINKS)save(listOf(next,replace)+others)
                    throw e
                }
            }
            next
        } finally {
            if(!committed && !already)runCatching {access.releaseRead(tree)}
        }
    }

    private fun releaseIfLast(link:Link,remaining:List<Link>) {
        if(link.managed && remaining.none {it.tree==link.tree} && access.readable(link.tree)) {
            access.releaseRead(link.tree)
            check(!access.readable(link.tree))
        }
    }
    fun remove(link:Link,current:()->Boolean)=synchronized(lock) {
        val old=load()
        check(link.owner==owner && link in old && current())
        val remaining=old-link
        releaseIfLast(link,remaining)
        save(remaining)
    }
}

/** Metadata-only breadth-first search. The provider owns document IDs, which are opaque and may form cycles. */
internal object FolderSearch {
    const val MAX_FILE=20*1024*1024
    const val MAX_BATCH=100*1024*1024
    const val MAX_PICK=20
    const val MAX_NODES=10000
    const val MAX_DIRS=600
    const val MAX_DEPTH=32
    enum class Kind { ALL, PDF, OFFICE, SHEET, IMAGE, MEDIA, OTHER }
    data class Node(val id:String,val name:String,val directory:Boolean=false,val mime:String="",
        val bytes:Long?=null,val modified:Long?=null) {
        val kind:Kind get() {
            val ext=name.substringAfterLast('.',"").lowercase(Locale.ROOT)
            return when {
                mime=="application/pdf" || ext=="pdf"->Kind.PDF
                ext in setOf("csv","tsv","xlsx","xls","ods") || mime.contains("spreadsheet")->Kind.SHEET
                ext in setOf("txt","md","rtf","docx","doc","odt","ppt","pptx") || mime.startsWith("text/") ||
                    mime.contains("wordprocessingml")->Kind.OFFICE
                mime.startsWith("image/") || ext in setOf("jpg","jpeg","webp","png","heic","gif")->Kind.IMAGE
                mime.startsWith("video/") || mime.startsWith("audio/") || ext in setOf("mp3","mp4","wav","m4a","mov")->Kind.MEDIA
                else->Kind.OTHER
            }
        }
    }
    data class Item(val node:Node,val folder:String) {
        val terms=normalize(folder+" "+node.name)
        val kind=node.kind
        val oversized=(node.bytes ?: 0L)>MAX_FILE
    }
    data class Scan(val files:List<Item>,val directories:Int,val inaccessible:Int,val truncated:Boolean)
    data class Page(val nodes:List<Node>,val more:Boolean=false)
    private data class Dir(val id:String,val path:String,val depth:Int)
    fun displayName(raw:String)=raw.replace(Regex("[\\p{Cc}\\p{Cf}/\\\\]")," ").trim().take(255)
    private fun normalize(text:String)=Normalizer.normalize(text,Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    fun filter(files:List<Item>,query:String,kind:Kind,recent:Boolean):List<Item> {
        val words=normalize(query.take(120)).split(Regex("\\s+")).filter(String::isNotEmpty)
        val matches=files.filter {f->(kind==Kind.ALL || f.kind==kind) && words.all {it in f.terms}}
        return if(recent) matches.sortedWith(compareByDescending<Item>{it.node.modified ?: 0L}.thenBy {it.terms})
            else matches.sortedBy {it.terms}
    }
    suspend fun scan(root:String,children:suspend (String,Int)->Page,
                     progress:(Int,Int)->Unit={_,_->}):Scan {
        require(root.isNotEmpty())
        val queue=ArrayDeque<Dir>()
        queue.addLast(Dir(root,"",0))
        val seen=hashSetOf(root)
        val found=mutableListOf<Item>()
        var visited=0;var dirs=0;var failed=0;var truncated=false
        while(queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            if(visited>=MAX_NODES || dirs>=MAX_DIRS){truncated=true;break}
            val dir=queue.removeFirst()
            dirs++
            val page=try {children(dir.id,MAX_NODES-visited)}
            catch(e:CancellationException){throw e}
            catch(e:Exception){if(dir.depth==0)throw e else {failed++;continue}}
            if(page.more)truncated=true
            for(node in page.nodes) {
                if(++visited>MAX_NODES){truncated=true;break}
                if(visited%64==0)currentCoroutineContext().ensureActive()
                if(node.id.isBlank() || node.name.isBlank() || node.id.length>4096){failed++;continue}
                if(!seen.add(node.id))continue
                if(node.directory) {
                    val path=if(dir.path.isBlank())node.name else dir.path+"/"+node.name
                    if(dir.depth>=MAX_DEPTH || queue.size+dirs>=MAX_DIRS || path.length>1024)truncated=true
                    else queue.addLast(Dir(node.id,path,dir.depth+1))
                } else found+=Item(node,dir.path)
            }
            if(dirs==1 || dirs%8==0 || queue.isEmpty())progress(dirs,found.size)
        }
        currentCoroutineContext().ensureActive()
        return Scan(found,dirs,failed,truncated)
    }

    fun matches(before:Node,after:Node)=before.id==after.id && !before.directory && !after.directory &&
        before.name==after.name && before.mime==after.mime && before.bytes==after.bytes && before.modified==after.modified

    fun copyBounded(input:InputStream,max:Int,expected:Long?,allowed:()->Boolean):ByteArray {
        require(max in 0..MAX_FILE && (expected==null || expected in 0..max.toLong()))
        val output=ByteArrayOutputStream()
        val buffer=ByteArray(65536)
        while(true) {
            if(!allowed())throw CancellationException("Background read stopped")
            val bytes=input.read(buffer,0,minOf(buffer.size,max-output.size()+1))
            if(bytes<0)break
            if(bytes==0 || bytes>max-output.size())throw IOException("Read limit")
            output.write(buffer,0,bytes)
        }
        check(expected==null || output.size().toLong()==expected)
        if(!allowed())throw CancellationException("Background read stopped")
        return output.toByteArray()
    }
}
