/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.core.json

/** Validates an SSE JSON frame while extracting only requested scalar paths. */
object SseJsonDeltaFastPath {
    private val digits = Array(10) { it.toString() }
    data class Field(val present: Boolean, val string: String?, val scalar: String?, val isString: Boolean)
    internal class Node {
        val objectChildren = HashMap<String, Node>()
        val arrayChildren = HashMap<Int, Node>()
        var terminals = IntArray(0)
        var stableMetadata = false
        var compiledKeys: Array<String> = emptyArray()
        var compiledKeyNodes: Array<Node> = emptyArray()
        var compiledArrayIndices: IntArray = IntArray(0)
        var compiledArrayNodes: Array<Node> = emptyArray()
        private var buckets = IntArray(0)
        private var next = IntArray(0)

        private fun bucket(first: Char, length: Int) = (first.code * 31 + length) and (buckets.size - 1)

        fun freeze() {
            if (objectChildren.isNotEmpty()) {
                val entries = objectChildren.entries.toList()
                compiledKeys = Array(entries.size) { entries[it].key }
                compiledKeyNodes = Array(entries.size) { entries[it].value }
                if (entries.size >= 5) {
                    // Hash only the first UTF-16 unit and length. Verify every collision against
                    // the original string, keeping even large provider guard sets off linear scans.
                    buckets = IntArray(Integer.highestOneBit(entries.size) * 4) { -1 }
                    next = IntArray(entries.size)
                    for (i in compiledKeys.indices) {
                        val key = compiledKeys[i]
                        val slot = bucket(key.firstOrNull() ?: '\u0000', key.length)
                        next[i] = buckets[slot]
                        buckets[slot] = i
                    }
                }
                for (child in compiledKeyNodes) child.freeze()
            }
            if (arrayChildren.isNotEmpty()) {
                val entries = arrayChildren.entries.toList()
                compiledArrayIndices = IntArray(entries.size) { entries[it].key }
                compiledArrayNodes = Array(entries.size) { entries[it].value }
                for (child in compiledArrayNodes) child.freeze()
            }
        }

        fun lookupRegion(source: String, start: Int, length: Int): Node? {
            val keys = compiledKeys
            if (buckets.isNotEmpty()) {
                var i = buckets[bucket(if (length > 0) source[start] else '\u0000', length)]
                while (i >= 0) {
                    val k = keys[i]
                    if (k.length == length && source.regionMatches(start, k, 0, length)) return compiledKeyNodes[i]
                    i = next[i]
                }
                return null
            }
            for (i in keys.indices) {
                val k = keys[i]
                if (k.length == length && source.regionMatches(start, k, 0, length)) {
                    return compiledKeyNodes[i]
                }
            }
            return null
        }

        fun lookupArray(item: Int): Node? {
            val indices = compiledArrayIndices
            for (i in indices.indices) {
                if (indices[i] == item) return compiledArrayNodes[i]
            }
            return null
        }
    }

    class Plan internal constructor(internal val root: Node, internal val fieldCount: Int)

    fun compile(paths: List<String>): Plan {
        val root = Node()
        paths.forEachIndexed { pathIndex, path ->
            require(path.isNotEmpty())
            var node = root
            path.split('.').forEach { part ->
                val arrayIndex = part.toIntOrNull()
                val child = node.objectChildren.getOrPut(part) { Node() }
                if (arrayIndex != null) node.arrayChildren[arrayIndex] = child
                node = child
            }
            node.terminals = node.terminals + pathIndex
            node.stableMetadata = when (path.substringAfterLast('.')) {
                "type", "object", "model", "modelVersion", "role", "id", "responseId", "item_id" -> true
                else -> false
            }
        }
        root.freeze()
        return Plan(root, paths.size)
    }

    fun scan(raw: String, paths: List<String>): List<Field>? = scan(raw, compile(paths))

    /** Independent snapshots for callers that retain fields after the next frame. */
    fun scan(raw: String, plan: Plan): List<Field>? {
        val cursor = Cursor(plan, strictArrays = false)
        if (!cursor.scan(raw)) return null
        return List(cursor.size) { i ->
            val f = cursor[i]
            Field(f.present, f.string, f.scalar, f.isString)
        }
    }

    class Slot internal constructor() {
        // Cursor-local only. Never cache a delta, reasoning, prompt or complete SSE line.
        internal var previousMetadata: String? = null
        var present = false
            internal set
        var scalar: String? = null
            internal set
        var isString = false
            internal set
        val string: String? get() = if (isString) scalar else null
        val absentOrNull: Boolean get() = !present || (!isString && scalar == "null")
        val stringOrNull: Boolean get() = isString || absentOrNull
    }

    /**
     * One cursor per sequential stream. Compiled plans are immutable and shared. Slots are valid
     * only until the next scan. A failed scan clears the previous result and any partial fields.
     * No parser, collection, path or field allocation per frame. Decoded strings escape to the sink.
     */
    class Cursor(plan: Plan, private val strictArrays: Boolean = true) {
        private val root = plan.root
        private val fields = Array(plan.fieldCount) { Slot() }
        val size get() = fields.size
        operator fun get(index: Int) = fields[index]
        private var source = ""
        private var length = 0
        private var index = 0
        private var depth = 0
        private val touched = IntArray(plan.fieldCount)
        private var count = 0

        fun anyFrom(start: Int, ignoreNull: Boolean = false): Boolean {
            for (i in 0 until count) {
                val index = touched[i]
                if (index >= start && (!ignoreNull || !fields[index].absentOrNull)) return true
            }
            return false
        }

        private fun clear() {
            while (count > 0) {
                val field = fields[touched[--count]]
                field.present = false
                field.scalar = null
                field.isString = false
            }
        }

        fun scan(raw: String, from: Int = 0): Boolean {
            clear()
            source = raw
            length = raw.length
            index = from
            depth = 0
            return try {
                whitespace()
                value(root)
                whitespace()
                require(index == length)
                true
            } catch (_: RuntimeException) {
                clear()
                false
            } finally {
                source = ""
            }
        }

        private fun value(node: Node?) {
            whitespace()
            require(index < length)
            if (node != null) {
                val terms = node.terminals
                for (i in terms.indices) {
                    val pathIndex = terms[i]
                    require(!fields[pathIndex].present)
                    fields[pathIndex].present = true
                    touched[count++] = pathIndex
                }
            }
            when (source[index]) {
                '{', '[' -> {
                    require(++depth <= 96)
                    if (source[index] == '{') objectValue(node) else arrayValue(node)
                    depth--
                }
                '"' -> {
                    if (node != null && node.terminals.isNotEmpty()) {
                        val terms = node.terminals
                        val decoded = readString(if (node.stableMetadata) fields[terms[0]] else null)
                        for (i in terms.indices) {
                            val pathIndex = terms[i]
                            fields[pathIndex].scalar = decoded
                            fields[pathIndex].isString = true
                        }
                    } else skipString()
                }
                't' -> literal("true", node)
                'f' -> literal("false", node)
                'n' -> literal("null", node)
                '-', in '0'..'9' -> number(node)
                else -> error("json")
            }
        }

        private fun objectValue(node: Node?) {
            // Production wire schemas use real arrays. Never accept {"0":...} as choices[0].
            require(!strictArrays || node == null || node.compiledArrayIndices.isEmpty())
            index++
            whitespace()
            if (take('}')) return
            val hasChildren = node != null && node.compiledKeys.isNotEmpty()
            while (true) {
                whitespace()
                require(index < length && source[index] == '"')
                val child = if (hasChildren) readObjectKeyAndLookup(node!!) else {
                    skipString()
                    null
                }
                whitespace()
                require(take(':'))
                if (child == null) skipValue() else value(child)
                whitespace()
                if (take('}')) return
                require(take(','))
            }
        }

        private fun readObjectKeyAndLookup(node: Node): Node? {
            index++ // opening quote already verified
            val start = index
            while (index < length) {
                val ch = source[index++]
                if (ch == '"') {
                    return node.lookupRegion(source, start, index - 1 - start)
                }
                if (ch == '\\') {
                    // Rare escaped key: rewind to opening quote and decode via readString()
                    index = start - 1
                    val decoded = readString()
                    return node.objectChildren[decoded]
                }
                if (ch.code < 0x20) error("control")
            }
            error("string")
        }

        private fun arrayValue(node: Node?) {
            index++
            whitespace()
            if (take(']')) return
            val hasChildren = node != null && node.compiledArrayIndices.isNotEmpty()
            var item = 0
            while (true) {
                val child = if (hasChildren) node!!.lookupArray(item) else null
                if (child == null) skipValue() else value(child)
                item++
                whitespace()
                if (take(']')) return
                require(take(','))
            }
        }

        private fun literal(text: String, node: Node?) {
            require(source.regionMatches(index, text, 0, text.length))
            index += text.length
            captureScalar(node, text)
        }

        private fun number(node: Node?) {
            val start = index
            if (take('-')) require(index < length)
            if (take('0')) {
                require(index >= length || source[index] !in '0'..'9')
            } else {
                require(index < length && source[index] in '1'..'9')
                while (index < length && source[index] in '0'..'9') index++
            }
            if (take('.')) {
                require(index < length && source[index] in '0'..'9')
                while (index < length && source[index] in '0'..'9') index++
            }
            if (index < length && (source[index] == 'e' || source[index] == 'E')) {
                index++
                if (index < length && (source[index] == '+' || source[index] == '-')) index++
                require(index < length && source[index] in '0'..'9')
                while (index < length && source[index] in '0'..'9') index++
            }
            if (node != null && node.terminals.isNotEmpty()) {
                val value = if (index - start == 1) digits[source[start] - '0'] else source.substring(start, index)
                captureScalar(node, value)
            }
        }

        private fun captureScalar(node: Node?, scalar: String) {
            if (node == null) return
            val terms = node.terminals
            for (i in terms.indices) {
                fields[terms[i]].scalar = scalar
            }
        }

        private fun readString(metadata: Slot? = null): String {
            require(take('"'))
            val start = index
            // Only short unescaped strings ever enter this slot. Verify both the exact region and
            // the closing quote before skipping a repeated event kind, model name or response ID.
            val previous = metadata?.previousMetadata
            if (previous != null) {
                val end = start + previous.length
                if (end < length && source[end] == '"' && source.regionMatches(start, previous, 0, previous.length)) {
                    index = end + 1
                    return previous
                }
            }
            while (index < length) {
                val ch = source[index++]
                if (ch == '"') {
                    val value = source.substring(start, index - 1)
                    if (metadata != null && value.length <= 128) metadata.previousMetadata = value
                    return value
                }
                if (ch == '\\') {
                    val out = StringBuilder((index - start) + 16)
                    if (index - 1 > start) out.append(source, start, index - 1)
                    appendEscape(out)
                    return readEscapedStringTail(out)
                }
                if (ch.code < 0x20) error("control")
            }
            error("string")
        }

        private fun appendEscape(out: StringBuilder) {
            require(index < length)
            when (val escaped = source[index++]) {
                '"', '\\', '/' -> out.append(escaped)
                'b' -> out.append('\b')
                'f' -> out.append('\u000c')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    require(index + 4 <= length)
                    out.append(parseHex4(index).toChar())
                    index += 4
                }
                else -> error("escape")
            }
        }

        private fun readEscapedStringTail(out: StringBuilder): String {
            var segStart = index
            while (index < length) {
                val ch = source[index++]
                when {
                    ch == '"' -> {
                        if (index - 1 > segStart) out.append(source, segStart, index - 1)
                        return out.toString()
                    }
                    ch == '\\' -> {
                        if (index - 1 > segStart) out.append(source, segStart, index - 1)
                        appendEscape(out)
                        segStart = index
                    }
                    ch.code < 0x20 -> error("control")
                }
            }
            error("string")
        }

        private fun parseHex4(pos: Int): Int {
            var v = 0
            for (i in pos until pos + 4) {
                val c = source[i]
                val d = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> error("hex")
                }
                v = (v shl 4) or d
            }
            return v
        }

        private fun skipString() {
            require(take('"'))
            while (index < length) {
                when (val ch = source[index++]) {
                    '"' -> return
                    '\\' -> {
                        require(index < length)
                        when (source[index++]) {
                            'u' -> {
                                require(index + 4 <= length)
                                parseHex4(index)
                                index += 4
                            }
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                            else -> error("escape")
                        }
                    }
                    else -> if (ch.code < 0x20) error("control")
                }
            }
            error("string")
        }

        private fun skipValue() = value(null)

        private fun whitespace() {
            while (index < length) {
                val c = source[index]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') index++ else break
            }
        }

        private fun take(ch: Char): Boolean = if (index < length && source[index] == ch) { index++; true } else false
    }
}
