package ai.sol.next.bridge

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/** Git blob verification and path containment, shared by the Android installer and offline tests. */
internal object SolPluginFiles {
    data class Spec(val path:String,val sha:String,val bytes:Long,val executable:Boolean=false)
    fun target(root:File,relative:String):File {
        require(relative.isNotEmpty() && !relative.startsWith('/') && '\\' !in relative && '\u0000' !in relative)
        require(relative.split('/').all { it.isNotEmpty() && it!="." && it!=".." })
        val base=root.canonicalFile
        val file=File(base,relative)
        require(file.canonicalFile.toPath().startsWith(base.toPath()) && file.canonicalFile!=base) { "Plugin path escapes its cache" }
        return file
    }
    private fun digest(size:Long)=MessageDigest.getInstance("SHA-1").apply { update("blob $size\u0000".toByteArray(Charsets.US_ASCII)) }
    private fun hex(bytes:ByteArray)=bytes.joinToString("") { "%02x".format(it) }
    fun verify(root:File,spec:Spec):Boolean {
        val file=target(root,spec.path)
        if(!file.isFile || file.length()!=spec.bytes)return false
        val hash=digest(spec.bytes)
        file.inputStream().use { input -> val buffer=ByteArray(32768);while(true){val n=input.read(buffer);if(n<0)break;hash.update(buffer,0,n)} }
        return hex(hash.digest())==spec.sha
    }
    fun write(root:File,spec:Spec,input:InputStream,checkCancelled:()->Unit={}) {
        require(spec.bytes>=0 && Regex("[0-9a-f]{40}").matches(spec.sha))
        val file=target(root,spec.path)
        check(file.parentFile?.mkdirs()==true || file.parentFile?.isDirectory==true)
        val temporary=File(file.parentFile,file.name+".part-"+UUID.randomUUID())
        try {
            val hash=digest(spec.bytes);var total=0L
            temporary.outputStream().use { output ->
                val buffer=ByteArray(32768)
                while(true) {
                    checkCancelled()
                    val n=input.read(buffer);if(n<0)break
                    total+=n;check(total<=spec.bytes) { "Plugin file exceeds its pinned size" }
                    hash.update(buffer,0,n);output.write(buffer,0,n)
                }
                output.fd.sync()
            }
            check(total==spec.bytes && hex(hash.digest())==spec.sha) { "Plugin Git blob verification failed: ${spec.path}" }
            Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE)
            if(spec.executable)check(file.setExecutable(true,true))
        } finally { temporary.delete() }
    }
    /** Walk without following symlinks, including during cleanup of interrupted downloads. */
    fun removeTree(root:File) {
        if(!Files.exists(root.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))return
        Files.walk(root.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
