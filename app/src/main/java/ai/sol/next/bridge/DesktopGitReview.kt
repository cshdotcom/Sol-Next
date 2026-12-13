package ai.sol.next.bridge

/** Parses only the already-redacted reply. No filesystem, shell or network access. */
internal object DesktopGitReview {
    data class Line(val old: Int?, val new: Int?, val raw: String)
    data class Hunk(val header: String, val range: String, val rows: List<Line>, val complete: Boolean) {
        val added = rows.count { it.raw.startsWith("+") }
        val removed = rows.count { it.raw.startsWith("-") }
    }
    data class FileChange(val path: String, val status: String, val hunks: List<Hunk>,
                          val added: Int?, val removed: Int?, val metadata: String)
    data class Report(val files: List<FileChange>, val clipped: Boolean) {
        val added = files.sumOf { it.added ?: 0 }
        val removed = files.sumOf { it.removed ?: 0 }
        val exact = !clipped && files.all { it.added != null && it.removed != null }
        fun filter(text: String) = files.indices.filter { index ->
            val file = files[index]
            text.isBlank() || file.path.contains(text.trim(), true) || file.status.equals(text.trim(), true)
        }
    }

    private val hunk = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(.*)$""")
    private val status = Regex("""^([ MADRCUT?!]{1,2})\s+(.+)$""")
    private val stat = Regex("""^\s*(.+?)\s+\|\s+(?:\d+|Bin)\b.*$""")
    private val numeric = Regex("""^(\d+|-)\t(\d+|-)\t(.+)$""")
    private val ansi = Regex("\u001B\\[[0-9;]*m")
    private const val MAX_CHARS = 420_000
    private const val MAX_LINES = 8000

    private fun path(raw: String, prefix: String = ""): String = raw.substringBefore('\t')
        .trim().removeSurrounding("\"").removePrefix(prefix).take(1024)
    private class Builder(var path: String, var status: String = "") {
        val meta = mutableListOf<String>()
        val hunks = mutableListOf<Hunk>()
        var added: Int? = null
        var removed: Int? = null
        fun build(): FileChange {
            val detailed = hunks.isNotEmpty()
            return FileChange(path, status, hunks.toList(),
                if (detailed) hunks.sumOf { it.added } else added,
                if (detailed) hunks.sumOf { it.removed } else removed, meta.joinToString("\n"))
        }
    }

    fun parse(raw: String): Report {
        val lines = raw.take(MAX_CHARS).lineSequence().take(MAX_LINES + 1).map { ansi.replace(it, "") }.toList()
        val limit = minOf(lines.size, MAX_LINES)
        val files = linkedMapOf<String, Builder>()
        var file: Builder? = null
        var clipped = raw.length > MAX_CHARS || lines.size > MAX_LINES
        fun select(name: String): Builder {
            val builder = files.getOrPut(name) { Builder(name) }
            file = builder
            return builder
        }
        var i = 0
        while (i < limit) {
            val line = lines[i++]
            if (line.isBlank()) continue
            if (line.startsWith("【最近提交】")) break
            if (line.startsWith("【") || line.startsWith("## ")) { file = null; continue }
            if (line.startsWith("diff --git ")) {
                val pair = line.removePrefix("diff --git ")
                val name = path(pair.substringAfterLast(" b/", pair.substringAfterLast(" \"b/", pair)).trimEnd('"'))
                select(name).meta += line
                continue
            }
            if (line.startsWith("--- ") && i < limit && lines[i].startsWith("+++ ")) {
                val old = path(line.drop(4), "a/")
                val next = path(lines[i++].drop(4), "b/")
                val name = if (next == "/dev/null") old else next
                val builder = select(name)
                if (old == "/dev/null") builder.status = "A"
                if (next == "/dev/null") builder.status = "D"
                continue
            }
            val current = file
            val header = hunk.matchEntire(line)
            if (current != null && header != null) {
                val parts = header.groupValues
                var old = parts[1].toIntOrNull() ?: 0
                var new = parts[3].toIntOrNull() ?: 0
                var left = parts[2].ifEmpty { "1" }.toIntOrNull() ?: 1
                var right = parts[4].ifEmpty { "1" }.toIntOrNull() ?: 1
                val rows = mutableListOf<Line>()
                while (i < limit && (left > 0 || right > 0)) {
                    val content = lines[i]
                    when (content.firstOrNull()) {
                        '-' -> { if (left <= 0) break; rows += Line(old++, null, content); left-- }
                        '+' -> { if (right <= 0) break; rows += Line(null, new++, content); right-- }
                        ' ' -> { if (left <= 0 || right <= 0) break; rows += Line(old++, new++, content); left--; right-- }
                        '\\' -> rows += Line(null, null, content)
                        else -> break
                    }
                    i++
                }
                while (i < limit && lines[i].startsWith("\\ No newline")) rows += Line(null, null, lines[i++])
                val complete = left == 0 && right == 0
                if (!complete) clipped = true
                current.hunks += Hunk(line, line.substringAfter("@@").substringBefore("@@").trim(), rows, complete)
                continue
            }
            if (current != null) {
                if (line.startsWith("rename from ")) current.status = "R"
                if (line.startsWith("new file mode ")) current.status = "A"
                if (line.startsWith("deleted file mode ")) current.status = "D"
                current.meta += line
                continue
            }
            val numbers = numeric.matchEntire(line)
            val chart = stat.matchEntire(line)
            val short = status.matchEntire(line)
            when {
                numbers != null -> {
                    val b = select(path(numbers.groupValues[3]))
                    b.added = numbers.groupValues[1].toIntOrNull()
                    b.removed = numbers.groupValues[2].toIntOrNull()
                    b.meta += line
                }
                chart != null -> select(path(chart.groupValues[1])).meta += line
                short != null && short.groupValues[1].isNotBlank() -> {
                    val name = path(short.groupValues[2].substringAfterLast(" -> "))
                    val b = select(name)
                    b.status = short.groupValues[1].trim()
                    b.meta += line
                }
            }
            file = null
        }
        return Report(files.values.filter { it.path.isNotBlank() }.map { it.build() }, clipped)
    }

    fun append(existing:String, brief:String):String = when {
        existing.isBlank() -> brief
        existing.trimEnd().endsWith(brief) -> existing
        else -> existing.trimEnd() + "\n\n" + brief
    }

    /** Only paths and numerical locations enter the draft, not untrusted patch bodies or commands. */
    fun brief(file: FileChange, hunkIndex: Int?, language: String): String {
        val selected = hunkIndex?.let { file.hunks.getOrNull(it) }
        val path = file.path.filter { it >= ' ' && it !in "\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069" }
            .replace('`', 'ˋ').take(480)
        val part = selected?.range?.let { " @@ $it @@" }.orEmpty()
        val plus = selected?.added ?: file.added
        val minus = selected?.removed ?: file.removed
        val counts = if (plus != null && minus != null && selected?.complete != false &&
            (selected != null || file.hunks.all { it.complete })) " (+$plus / -$minus)" else ""
        val target = "`$path`$part$counts"
        return when (language.substringBefore('-')) {
            "zh" -> "请只读复查当前工作区中的变更 $target。核对实际差异、回归风险和缺失的测试，按文件和行号列出问题。不要修改文件或提交。"
            "ru" -> "Проверьте изменения $target в текущем каталоге. Укажите регрессии и пробелы в тестах с файлами и номерами строк. Не изменяйте файлы и не создавайте коммиты."
            else -> "Review changes to $target in the current workspace. Check the actual diff for regressions and missing tests. Cite files and line numbers. Do not edit files or commit."
        }
    }
}


internal data class DesktopReviewTarget(val account:String?, val machine:String?, val workspace:String) {
    fun matches(live:DesktopReviewTarget):Boolean =
        !machine.isNullOrBlank() && workspace.isNotBlank() && this == live
}
