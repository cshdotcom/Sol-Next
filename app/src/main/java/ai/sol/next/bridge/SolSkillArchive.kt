// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

internal object SolSkillArchive {
    private const val MAX_MARKDOWN = 1024 * 1024
    fun name(markdown: String): String {
        val header = markdown.replace("\r\n","\n")
        require(header.startsWith("---\n") && header.indexOf("\n---",4) > 4) { "需要 SKILL.md 元数据" }
        val metadata = header.substring(4,header.indexOf("\n---",4))
        require(Regex("""(?m)^description:[ \t]*\S""").containsMatchIn(metadata))
        return requireNotNull(Regex("""(?m)^name:[ \t]*["']?([a-z0-9]+(?:-[a-z0-9]+)*)["']?[ \t]*$""")
            .find(metadata)?.groupValues?.get(1)?.takeIf { it.length <= 64 }) { "技能名称无效" }
    }

    fun unpack(input: InputStream, stage: File): File {
        val source = input.buffered()
        source.mark(4)
        val zip = source.read() == 80 && source.read() == 75
        source.reset()
        var total = 0L
        val buffer = ByteArray(32768)
        fun save(stream: InputStream, file: File) {
            file.parentFile!!.mkdirs()
            require(file.createNewFile()) { "文件重复" }
            file.outputStream().use { out ->
                var bytes = 0L
                while (true) {
                    val n = stream.read(buffer)
                    if (n == -1) break
                    total += n
                    bytes += n
                    require(total <= 32L * 1024 * 1024 && (file.name != "SKILL.md" || bytes <= MAX_MARKDOWN))
                    out.write(buffer,0,n)
                }
            }
        }
        if (!zip) save(source,File(stage,"SKILL.md"))
        else ZipInputStream(source).use { archive ->
            var count = 0
            while (true) {
                val entry = archive.nextEntry ?: break
                require(++count <= 512 && entry.name.length <= 512)
                val path = entry.name.removeSuffix("/")
                require('\\' !in path && path.split('/').all { it.isNotBlank() && it !in setOf(".","..") })
                val file = File(stage,path)
                require(file.canonicalPath.startsWith(stage.canonicalPath+File.separator))
                if (!entry.isDirectory) save(archive,file) else require(archive.read() == -1)
            }
        }
        return requireNotNull(stage.walkTopDown().filter { it.isFile && it.name == "SKILL.md" }
            .singleOrNull()?.parentFile) { "请选择仅包含一个 SKILL.md 的技能包" }
    }
}
