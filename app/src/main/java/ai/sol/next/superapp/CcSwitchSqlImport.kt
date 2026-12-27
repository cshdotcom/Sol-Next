package ai.sol.next.superapp

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.LinkedHashMap

/**
 * Read-only reader for CC Switch 4.0.63 SQLite text exports.
 *
 * The exporter writes schema statements followed by literal INSERT statements. SQL input is parsed
 * as literals, while database input is queried with fixed read-only statements. Neither path runs
 * SQL supplied by the file.
 * Invalid or unsupported provider data throws [IllegalArgumentException] with a bounded diagnostic.
 */
internal object CcSwitchSqlImport {
    private const val MAX_SQL_CHARS = 64 * 1024 * 1024
    private const val MAX_DATABASE_BYTES = 512L * 1024 * 1024
    private const val MAX_STATEMENT_CHARS = 4 * 1024 * 1024
    private const val MAX_PROVIDER_ROWS = 20_000
    private const val MAX_ENDPOINT_ROWS = 100_000
    private const val MAX_INSERT_COLUMNS = 128
    private const val MAX_JSON_FIELD_CHARS = 2 * 1024 * 1024
    private const val MAX_JSON_FIELD_BYTES = 8L * 1024 * 1024
    private const val MAX_SMALL_FIELD_CHARS = 16 * 1024
    private const val MAX_SMALL_FIELD_BYTES = 64L * 1024
    private const val MAX_TOTAL_EXTRACTED_CHARS = 64L * 1024 * 1024

    private val providerStringColumns = listOf(
        "id", "app_type", "name", "settings_config", "website_url", "category", "notes", "icon", "icon_color", "meta",
    )
    private val providerScalarColumns = listOf("created_at", "sort_index", "is_current", "in_failover_queue")
    private val endpointStringColumns = listOf("provider_id", "app_type", "url")
    private val endpointScalarColumns = listOf("added_at")
    private val customEndpointKeys = listOf("custom_endpoints", "customEndpoints")

    private data class Endpoint(val app: String, val providerId: String, val url: String, val addedAt: Long?)

    fun parse(sql: String): List<JSONObject> {
        require(sql.length <= MAX_SQL_CHARS) { "CC Switch SQL 过大，最多支持 $MAX_SQL_CHARS 个字符" }
        require('\u0000' !in sql) { "CC Switch SQL 包含无效的 NUL 字符" }

        val providers = LinkedHashMap<Pair<String, String>, JSONObject>()
        val endpoints = ArrayList<Endpoint>()
        var hasEndpointTable = false
        var transactionOpen = false
        var statementStart = if (sql.startsWith('\uFEFF')) 1 else 0
        var index = statementStart
        fun consumeStatement(end: Int) {
            val cursor = SqlCursor(sql.substring(statementStart, end))
            cursor.skipTrivia()
            when {
                cursor.readKeyword("BEGIN") -> {
                    if (transactionOpen) cursor.fail("备份包含嵌套事务")
                    transactionOpen = true
                }
                cursor.readKeyword("COMMIT") || cursor.readKeyword("END") -> transactionOpen = false
                cursor.readKeyword("ROLLBACK") -> cursor.fail("备份包含回滚事务，请重新导出")
                parseStatement(cursor, providers, endpoints) -> hasEndpointTable = true
            }
        }
        var state = ScanState.NORMAL
        while (index < sql.length) {
            if (index - statementStart > MAX_STATEMENT_CHARS) {
                throw IllegalArgumentException("CC Switch SQL 单条语句超过 $MAX_STATEMENT_CHARS 个字符")
            }
            val ch = sql[index]
            when (state) {
                ScanState.NORMAL -> when {
                    ch == '\'' -> state = ScanState.SINGLE_QUOTE
                    ch == '"' -> state = ScanState.DOUBLE_QUOTE
                    ch == '`' -> state = ScanState.BACKTICK
                    ch == '[' -> state = ScanState.BRACKET
                    ch == '-' && sql.getOrNull(index + 1) == '-' -> {
                        state = ScanState.LINE_COMMENT
                        index++
                    }
                    ch == '/' && sql.getOrNull(index + 1) == '*' -> {
                        state = ScanState.BLOCK_COMMENT
                        index++
                    }
                    ch == ';' -> {
                        consumeStatement(index)
                        statementStart = index + 1
                    }
                }
                ScanState.SINGLE_QUOTE -> if (ch == '\'') {
                    if (sql.getOrNull(index + 1) == '\'') index++ else state = ScanState.NORMAL
                }
                ScanState.DOUBLE_QUOTE -> if (ch == '"') {
                    if (sql.getOrNull(index + 1) == '"') index++ else state = ScanState.NORMAL
                }
                ScanState.BACKTICK -> if (ch == '`') {
                    if (sql.getOrNull(index + 1) == '`') index++ else state = ScanState.NORMAL
                }
                ScanState.BRACKET -> if (ch == ']') state = ScanState.NORMAL
                ScanState.LINE_COMMENT -> if (ch == '\n' || ch == '\r') state = ScanState.NORMAL
                ScanState.BLOCK_COMMENT -> if (ch == '*' && sql.getOrNull(index + 1) == '/') {
                    state = ScanState.NORMAL
                    index++
                }
            }
            index++
        }
        require(state == ScanState.NORMAL || state == ScanState.LINE_COMMENT) {
            "CC Switch SQL 结尾包含未闭合的字符串或注释"
        }
        require(sql.length - statementStart <= MAX_STATEMENT_CHARS) {
            "CC Switch SQL 单条语句超过 $MAX_STATEMENT_CHARS 个字符"
        }
        consumeStatement(sql.length)
        require(!transactionOpen) { "CC Switch SQL 备份事务未完成，文件可能已截断，请重新导出" }

        return normalize(providers, endpoints, hasEndpointTable)
    }

    /** Reads provider rows from a CC Switch 4.0.63 SQLite database opened in read-only mode. */
    fun parse(databaseFile: File): List<JSONObject> {
        require(databaseFile.isFile) { "CC Switch SQLite 数据库文件不存在或不是普通文件" }
        require(databaseFile.canRead()) { "无法读取 CC Switch SQLite 数据库文件" }
        require(databaseFile.length() <= MAX_DATABASE_BYTES) {
            "CC Switch SQLite 数据库过大，最多支持 ${MAX_DATABASE_BYTES / (1024 * 1024)} MiB"
        }

        val database = try {
            // No Android locale tables or automatic deletion of a damaged source backup.
            SQLiteDatabase.openDatabase(
                databaseFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            ) { /* Leave the input untouched on corruption. */ }
        } catch (error: SQLiteException) {
            throw IllegalArgumentException("无法打开 CC Switch SQLite 数据库，只读打开失败或文件已损坏", error)
        }
        try {
            require(hasOrdinaryTable(database, "providers")) { "CC Switch SQLite 数据库缺少 providers 表" }
            val providerColumns = tableColumns(database, "providers")
            require(providerColumns.containsAll(listOf("id", "app_type", "name", "settings_config"))) {
                "CC Switch providers 表结构不兼容，缺少必需列"
            }

            val budget = FieldBudget()
            val providers = LinkedHashMap<Pair<String, String>, JSONObject>()
            val endpoints = ArrayList<Endpoint>()
            val providerProjection = databaseProjection(
                providerColumns,
                providerStringColumns,
                providerScalarColumns,
            )
            database.query(
                "providers",
                providerProjection,
                null,
                null,
                null,
                null,
                null,
                (MAX_PROVIDER_ROWS + 1).toString(),
            ).use { cursor ->
                var row = 0
                while (cursor.moveToNext()) {
                    row++
                    require(row <= MAX_PROVIDER_ROWS) { "CC Switch providers 行数超过 $MAX_PROVIDER_ROWS" }
                    val fields = readDatabaseFields(
                        cursor,
                        providerColumns,
                        providerStringColumns,
                        providerScalarColumns,
                        budget,
                        "providers 第 $row 行",
                    )
                    val provider = providerFrom(fields, row)
                    val key = provider.getString("app") to provider.getString("id")
                    require(providers.putIfAbsent(key, provider) == null) {
                        "CC Switch providers 存在重复的 app/id 记录"
                    }
                }
            }

            if (!hasOrdinaryTable(database, "provider_endpoints")) {
                return normalize(providers, endpoints, hasEndpointTable = false)
            }
            val endpointColumns = tableColumns(database, "provider_endpoints")
            require(endpointColumns.containsAll(listOf("provider_id", "app_type", "url"))) {
                "CC Switch provider_endpoints 表结构不兼容，缺少必需列"
            }
            val endpointProjection = databaseProjection(
                endpointColumns,
                endpointStringColumns,
                endpointScalarColumns,
            )
            database.query(
                "provider_endpoints",
                endpointProjection,
                null,
                null,
                null,
                null,
                null,
                (MAX_ENDPOINT_ROWS + 1).toString(),
            ).use { cursor ->
                var row = 0
                while (cursor.moveToNext()) {
                    row++
                    require(row <= MAX_ENDPOINT_ROWS) { "CC Switch provider_endpoints 行数超过 $MAX_ENDPOINT_ROWS" }
                    val fields = readDatabaseFields(
                        cursor,
                        endpointColumns,
                        endpointStringColumns,
                        endpointScalarColumns,
                        budget,
                        "provider_endpoints 第 $row 行",
                    )
                    val app = fields.string("app_type")
                        ?: throw IllegalArgumentException("provider_endpoints 第 $row 行缺少有效的 app_type")
                    val id = fields.string("provider_id")
                        ?: throw IllegalArgumentException("provider_endpoints 第 $row 行缺少有效的 provider_id")
                    val url = fields.string("url")
                        ?: throw IllegalArgumentException("provider_endpoints 第 $row 行缺少有效的 url")
                    endpoints += Endpoint(app, id, url, endpointTimestamp(fields["added_at"], row))
                }
            }
            return normalize(providers, endpoints, hasEndpointTable = true)
        } catch (error: SQLiteException) {
            throw IllegalArgumentException("读取 CC Switch SQLite 数据库失败，表结构或数据格式异常", error)
        } finally {
            database.close()
        }
    }

    private fun normalize(
        providers: LinkedHashMap<Pair<String, String>, JSONObject>,
        endpoints: List<Endpoint>,
        hasEndpointTable: Boolean,
    ): List<JSONObject> {
        // Desktop 4.0.63 clears old metadata even when its endpoint table is empty.
        // Provider-only exports lack that table, so retain their embedded URLs.
        for ((index, provider) in providers.values.withIndex()) {
            val meta = provider.getJSONObject("meta")
            if (hasEndpointTable) {
                customEndpointKeys.forEach { meta.remove(it) }
            } else {
                for (key in customEndpointKeys) {
                    require(!meta.has(key) || meta.optJSONObject(key) != null) {
                        "providers 第 ${index + 1} 行 meta.$key 不是对象"
                    }
                }
            }
        }
        val orderedEndpoints = endpoints.sortedWith(
            compareBy<Endpoint> { it.addedAt != null }
                .thenBy { it.addedAt ?: 0L }
                .thenBy { it.url },
        )
        for (endpoint in orderedEndpoints) {
            val provider = providers[endpoint.app to endpoint.providerId] ?: continue
            val meta = provider.getJSONObject("meta")
            val custom = meta.optJSONObject("custom_endpoints")
                ?: JSONObject().also { meta.put("custom_endpoints", it) }
            val item = JSONObject().put("url", endpoint.url)
            item.put("addedAt", endpoint.addedAt ?: 0L)
            custom.put(endpoint.url, item)
        }
        return providers.values.toList()
    }

    private class FieldBudget {
        private var consumedChars = 0L

        fun consume(value: String, label: String) {
            consumedChars += value.length
            require(consumedChars <= MAX_TOTAL_EXTRACTED_CHARS) {
                "$label 超过总字段大小上限 ${MAX_TOTAL_EXTRACTED_CHARS / (1024 * 1024)} Mi 字符"
            }
        }
    }

    private fun tableColumns(database: SQLiteDatabase, table: String): Set<String> {
        val columns = LinkedHashSet<String>()
        database.rawQuery("PRAGMA table_info(\"$table\")", null).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(1)?.lowercase()?.let(columns::add)
                require(columns.size <= MAX_INSERT_COLUMNS) {
                    "CC Switch SQLite 数据库中的 $table 列数超过 $MAX_INSERT_COLUMNS"
                }
            }
        }
        return columns
    }

    private fun hasOrdinaryTable(database: SQLiteDatabase, table: String): Boolean {
        database.rawQuery(
            "SELECT type, length(CAST(sql AS BLOB)), sql " +
                "FROM sqlite_master WHERE name = ? COLLATE NOCASE LIMIT 1",
            arrayOf(table),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return false
            require(cursor.getString(0).equals("table", ignoreCase = true)) {
                "CC Switch SQLite 数据库中的 $table 不是普通数据表"
            }
            require(cursor.getLong(1) in 0..MAX_SMALL_FIELD_BYTES) {
                "CC Switch SQLite 数据库中的 $table 表结构超过大小限制"
            }
            val definition = cursor.getString(2).orEmpty().trimStart()
            require(!definition.startsWith("CREATE VIRTUAL TABLE", ignoreCase = true)) {
                "CC Switch SQLite 数据库中的 $table 不支持虚拟表"
            }
            return true
        }
    }

    private fun databaseProjection(
        availableColumns: Set<String>,
        stringColumns: List<String>,
        scalarColumns: List<String>,
    ): Array<String> {
        val projection = ArrayList<String>()
        for (column in stringColumns) {
            if (column !in availableColumns) continue
            val quoted = quoteIdentifier(column)
            projection += quoted
            projection += "length(CAST($quoted AS BLOB)) AS ${quoteIdentifier(byteLengthColumn(column))}"
        }
        for (column in scalarColumns) {
            if (column in availableColumns) {
                val quoted = quoteIdentifier(column)
                projection += quoted
                projection += "length(CAST($quoted AS BLOB)) AS ${quoteIdentifier(byteLengthColumn(column))}"
            }
        }
        return projection.toTypedArray()
    }

    private fun readDatabaseFields(
        cursor: Cursor,
        availableColumns: Set<String>,
        stringColumns: List<String>,
        scalarColumns: List<String>,
        budget: FieldBudget,
        label: String,
    ): Map<String, Any?> {
        val fields = LinkedHashMap<String, Any?>()
        for (column in stringColumns) {
            if (column !in availableColumns) continue
            val jsonField = column == "settings_config" || column == "meta"
            val value = boundedDatabaseString(
                cursor,
                column,
                if (jsonField) MAX_JSON_FIELD_BYTES else MAX_SMALL_FIELD_BYTES,
                if (jsonField) MAX_JSON_FIELD_CHARS else MAX_SMALL_FIELD_CHARS,
                "$label $column",
                budget,
            )
            fields[column] = value
        }
        for (column in scalarColumns) {
            if (column in availableColumns) fields[column] = databaseScalar(cursor, column, label, budget)
        }
        return fields
    }

    private fun boundedDatabaseString(
        cursor: Cursor,
        column: String,
        maxBytes: Long,
        maxChars: Int,
        label: String,
        budget: FieldBudget,
    ): String? {
        val valueIndex = cursor.getColumnIndexOrThrow(column)
        if (cursor.isNull(valueIndex)) return null
        require(cursor.getType(valueIndex) == Cursor.FIELD_TYPE_STRING) { "$label 不是文本字段" }
        val lengthIndex = cursor.getColumnIndexOrThrow(byteLengthColumn(column))
        val byteLength = cursor.getLong(lengthIndex)
        require(byteLength in 0..maxBytes) { "$label 超过 ${maxBytes / 1024} KiB 限制" }
        val value = cursor.getString(valueIndex)
            ?: throw IllegalArgumentException("$label 不是有效文本")
        require(value.length <= maxChars) { "$label 超过 $maxChars 字符限制" }
        budget.consume(value, label)
        return value
    }

    private fun databaseScalar(cursor: Cursor, column: String, label: String, budget: FieldBudget): Any? {
        val index = cursor.getColumnIndexOrThrow(column)
        if (cursor.isNull(index)) return null
        return when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
            Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index).also {
                require(it.isFinite()) { "$label $column 不是有限数值" }
            }
            Cursor.FIELD_TYPE_STRING -> boundedDatabaseString(
                cursor,
                column,
                MAX_SMALL_FIELD_BYTES,
                MAX_SMALL_FIELD_CHARS,
                "$label $column",
                budget,
            )
            else -> throw IllegalArgumentException("$label $column 包含不支持的数据类型")
        }
    }

    private fun byteLengthColumn(column: String): String = "__bytes_$column"

    private fun quoteIdentifier(value: String): String = "\"${value.replace("\"", "\"\"")}\""

    private enum class ScanState { NORMAL, SINGLE_QUOTE, DOUBLE_QUOTE, BACKTICK, BRACKET, LINE_COMMENT, BLOCK_COMMENT }

    /** Returns whether the dump declares or populates the provider_endpoints table. */
    private fun parseStatement(
        cursor: SqlCursor,
        providers: LinkedHashMap<Pair<String, String>, JSONObject>,
        endpoints: MutableList<Endpoint>,
    ): Boolean {
        if (cursor.readKeyword("CREATE")) {
            cursor.skipTrivia()
            if (!cursor.readKeyword("TABLE")) return false
            cursor.skipTrivia()
            if (cursor.readKeyword("IF")) {
                cursor.skipTrivia()
                if (!cursor.readKeyword("NOT")) return false
                cursor.skipTrivia()
                if (!cursor.readKeyword("EXISTS")) return false
            }
            return cursor.readIdentifier().equals("provider_endpoints", ignoreCase = true)
        }
        if (!cursor.readKeyword("INSERT")) return false
        cursor.skipTrivia()
        if (cursor.readKeyword("OR")) {
            cursor.skipTrivia()
            cursor.readWord() ?: return false
            cursor.skipTrivia()
        }
        if (!cursor.readKeyword("INTO")) return false
        cursor.skipTrivia()
        val table = cursor.readIdentifier()?.lowercase() ?: return false
        if (table != "providers" && table != "provider_endpoints") return false

        val columns = cursor.readIdentifierList("$table 列名")
        cursor.skipTrivia()
        if (!cursor.readKeyword("VALUES")) cursor.fail("缺少 VALUES")
        // The upstream exporter writes many INSERT batches per table.
        var rowIndex = if (table == "providers") providers.size else endpoints.size
        val limit = if (table == "providers") MAX_PROVIDER_ROWS else MAX_ENDPOINT_ROWS
        do {
            rowIndex++
            cursor.skipTrivia()
            if (rowIndex > limit) cursor.fail("$table 行数超过 $limit")
            val values = cursor.readRow(columns.size)
            val fields = columns.indices.associate { columns[it].lowercase() to values[it] }
            if (table == "providers") {
                val record = providerFrom(fields, rowIndex)
                val key = record.getString("app") to record.getString("id")
                if (providers.putIfAbsent(key, record) != null) {
                    cursor.fail("providers 存在重复的 app/id 记录")
                }
            } else {
                val app = fields.string("app_type") ?: cursor.fail("provider_endpoints 第 $rowIndex 行缺少 app_type")
                val id = fields.string("provider_id") ?: cursor.fail("provider_endpoints 第 $rowIndex 行缺少 provider_id")
                val url = fields.string("url") ?: cursor.fail("provider_endpoints 第 $rowIndex 行缺少 url")
                endpoints += Endpoint(app, id, url, endpointTimestamp(fields["added_at"], rowIndex))
            }
            cursor.skipTrivia()
            if (cursor.consume(',')) continue
            if (!cursor.atEnd()) cursor.fail("目标表 INSERT 在 VALUES 后包含不支持的语法")
            break
        } while (true)
        return table == "provider_endpoints"
    }

    private fun providerFrom(fields: Map<String, Any?>, row: Int): JSONObject {
        fun field(name: String): String? = fields.string(name)
        fun required(name: String): String = field(name)
            ?: throw IllegalArgumentException("providers 第 $row 行缺少有效的 $name")

        val app = required("app_type")
        val id = required("id")
        val name = required("name")
        val settingsText = required("settings_config")
        require(settingsText.length <= MAX_JSON_FIELD_CHARS) { "providers 第 $row 行 settings_config 超过限制" }
        val settings = jsonObject(settingsText, "providers 第 $row 行 settings_config")
        val metaText = field("meta")
        val meta = if (metaText.isNullOrBlank()) JSONObject() else {
            require(metaText.length <= MAX_JSON_FIELD_CHARS) { "providers 第 $row 行 meta 超过限制" }
            jsonObject(metaText, "providers 第 $row 行 meta")
        }

        val result = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("app", app)
            .put("settingsConfig", settings)
            .put("meta", meta)
        putOptional(result, "websiteUrl", field("website_url"))
        putOptional(result, "category", field("category"))
        putOptional(result, "createdAt", fields["created_at"])
        putOptional(result, "sortIndex", fields["sort_index"])
        putOptional(result, "notes", field("notes"))
        putOptional(result, "icon", field("icon"))
        putOptional(result, "iconColor", field("icon_color"))
        result.put("isCurrent", fields["is_current"].asBoolean(false))
        result.put("inFailoverQueue", fields["in_failover_queue"].asBoolean(false))
        return result
    }

    private fun endpointTimestamp(value: Any?, row: Int): Long? = when (value) {
        null -> null
        is Long -> value
        is Int -> value.toLong()
        else -> throw IllegalArgumentException(
            "provider_endpoints 第 $row 行 added_at 不是 SQLite 整数字段",
        )
    }

    private fun jsonObject(raw: String, label: String): JSONObject {
        // Android's JSONException extends Exception, the JVM org.json version extends RuntimeException.
        val message = "$label 不是有效 JSON 对象"
        try {
            val tokens = JSONTokener(raw)
            val result = tokens.nextValue()
            require(result is JSONObject && tokens.nextClean() == '\u0000') { message }
            return result
        } catch (_: JSONException) {
            // Parser exception messages may contain the entire provider configuration.
            throw IllegalArgumentException(message)
        }
    }

    private fun putOptional(target: JSONObject, name: String, value: Any?) {
        if (value != null) target.put(name, value)
    }

    private fun Map<String, Any?>.string(name: String): String? = this[name] as? String

    private fun Any?.asBoolean(default: Boolean): Boolean = when (this) {
        is Boolean -> this
        is Number -> toInt() != 0
        is String -> when (lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> default
        }
        else -> default
    }

    private class SqlCursor(private val source: String) {
        private var index = 0
        fun atEnd(): Boolean {
            skipTrivia()
            return index >= source.length
        }

        fun fail(message: String): Nothing = throw IllegalArgumentException("CC Switch SQL 解析失败：$message")

        fun skipTrivia() {
            while (index < source.length) {
                when {
                    source[index].isWhitespace() -> index++
                    source.startsWith("--", index) -> {
                        index += 2
                        while (index < source.length && source[index] != '\n' && source[index] != '\r') index++
                    }
                    source.startsWith("/*", index) -> {
                        val end = source.indexOf("*/", index + 2)
                        if (end < 0) fail("注释未闭合")
                        index = end + 2
                    }
                    else -> return
                }
            }
        }

        fun readKeyword(keyword: String): Boolean {
            val word = readWord() ?: return false
            if (word.equals(keyword, ignoreCase = true)) return true
            index -= word.length
            return false
        }

        fun readWord(): String? {
            val start = index
            if (index >= source.length || !(source[index].isLetter() || source[index] == '_')) return null
            index++
            while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_')) index++
            return source.substring(start, index)
        }

        fun readIdentifier(): String? {
            skipTrivia()
            if (index >= source.length) return null
            val opener = source[index]
            if (opener == '"' || opener == '`' || opener == '[') {
                index++
                val closing = if (opener == '[') ']' else opener
                val out = StringBuilder()
                while (index < source.length) {
                    val ch = source[index++]
                    if (ch == closing) {
                        if (opener != '[' && source.getOrNull(index) == closing) {
                            out.append(closing)
                            index++
                        } else return out.toString()
                    } else out.append(ch)
                }
                fail("标识符引号未闭合")
            }
            return readWord()
        }

        fun readIdentifierList(label: String): List<String> {
            if (!consume('(')) fail("缺少 $label 左括号")
            val result = ArrayList<String>()
            do {
                val name = readIdentifier() ?: fail("$label 格式无效")
                if (result.size >= MAX_INSERT_COLUMNS) fail("$label 超过 $MAX_INSERT_COLUMNS 列")
                if (name.lowercase() in result.map { it.lowercase() }) fail("$label 存在重复字段")
                result += name
                skipTrivia()
                if (consume(',')) continue
                if (!consume(')')) fail("$label 缺少右括号")
                return result
            } while (true)
        }

        fun readRow(columnCount: Int): List<Any?> {
            if (!consume('(')) fail("VALUES 行缺少左括号")
            val values = ArrayList<Any?>(columnCount)
            repeat(columnCount) { position ->
                values += readValue()
                skipTrivia()
                if (position < columnCount - 1 && !consume(',')) fail("VALUES 字段数量与列数不一致")
            }
            if (!consume(')')) fail("VALUES 行缺少右括号")
            return values
        }

        private fun readValue(): Any? {
            skipTrivia()
            if (index >= source.length) fail("VALUES 缺少字段")
            if (source[index] == '\'') return readString()
            if (readKeyword("NULL")) return null
            if (readKeyword("TRUE")) return true
            if (readKeyword("FALSE")) return false

            val castMatch = CAST_TEXT_HEX.matchAt(source, index)
            if (castMatch != null) {
                index = castMatch.range.last + 1
                return decodeHex(castMatch.groupValues[1])
            }
            val hexMatch = HEX_LITERAL.matchAt(source, index)
            if (hexMatch != null) {
                index = hexMatch.range.last + 1
                return decodeHex(hexMatch.groupValues[1])
            }
            val start = index
            while (index < source.length && source[index] != ',' && source[index] != ')' && !source[index].isWhitespace()) index++
            val token = source.substring(start, index)
            if (!NUMBER.matches(token)) fail("只接受 SQL 字面量，不接受表达式")
            return token.toLongOrNull() ?: token.toDoubleOrNull()?.takeIf(Double::isFinite)
                ?: fail("数值字面量超出支持范围")
        }

        private fun readString(): String {
            index++
            val out = StringBuilder()
            while (index < source.length) {
                val ch = source[index++]
                if (ch == '\'') {
                    if (source.getOrNull(index) == '\'') {
                        out.append('\'')
                        index++
                    } else return out.toString()
                } else out.append(ch)
            }
            fail("字符串字面量未闭合")
        }

        fun consume(char: Char): Boolean {
            skipTrivia()
            if (source.getOrNull(index) != char) return false
            index++
            return true
        }

        private fun decodeHex(hex: String): String {
            if (hex.length % 2 != 0) fail("HEX 字面量长度无效")
            val bytes = ByteArray(hex.length / 2)
            for (position in bytes.indices) {
                bytes[position] = hex.substring(position * 2, position * 2 + 2).toIntOrNull(16)?.toByte()
                    ?: fail("HEX 字面量无效")
            }
            return bytes.toString(Charsets.UTF_8).also {
                if (it.toByteArray(Charsets.UTF_8).contentEquals(bytes).not()) fail("TEXT HEX 不是有效 UTF-8")
            }
        }
    }

    private val NUMBER = Regex("[+-]?(?:(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?)")
    private val HEX_LITERAL = Regex("(?i)X'([0-9a-f]*)'")
    private val CAST_TEXT_HEX = Regex("(?i)CAST\\s*\\(\\s*X'([0-9a-f]*)'\\s+AS\\s+TEXT\\s*\\)")
}
