package ai.sol.next.superapp

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.junit.Assume.assumeNoException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class CcSwitchSqlImportTest {
    @Test
    fun parsesUpstreamMultiRowProvidersAndMergesEndpointRows() {
        val sql = """
            -- CC Switch SQLite 导出
            PRAGMA foreign_keys=OFF;
            CREATE TABLE "providers" ("id" TEXT, "app_type" TEXT, "name" TEXT, "settings_config" TEXT, "website_url" TEXT, "category" TEXT, "created_at" INTEGER, "sort_index" INTEGER, "notes" TEXT, "icon" TEXT, "icon_color" TEXT, "meta" TEXT, "is_current" BOOLEAN, "in_failover_queue" BOOLEAN);
            CREATE TABLE "provider_endpoints" ("id" INTEGER, "provider_id" TEXT, "app_type" TEXT, "url" TEXT, "added_at" INTEGER);
            INSERT INTO "provider_endpoints" ("id", "provider_id", "app_type", "url", "added_at") VALUES (1, 'relay-1', 'codex', 'https://backup.example/v1', 42), (2, 'relay-1', 'codex', 'https://backup-2.example/v1', 43), (3, 'relay-1', 'codex', 'https://backup.example/v1', 51);
            INSERT INTO "providers" ("id", "app_type", "name", "settings_config", "website_url", "category", "created_at", "sort_index", "notes", "icon", "icon_color", "meta", "is_current", "in_failover_queue") VALUES
                ('relay-1', 'codex', 'O''Brien relay', '{"model":"gpt-6","nested":{"keep":true}}', 'https://home.example', 'coding', 11, 2, 'line one; line two', 'openai', '#fff', '{"apiFormat":"openai_responses","custom_endpoints":{"https://primary.example/v1":{"url":"https://primary.example/v1","addedAt":5}}}', 1, 1),
                ('gem-2', 'gemini', 'Gemini', '{"env":{"GEMINI_MODEL":"gemini-pro"}}', NULL, NULL, 12, NULL, NULL, NULL, NULL, '{}', 0, 0);
            COMMIT;
        """.trimIndent()

        val providers = CcSwitchSqlImport.parse(sql)
        assertEquals(2, providers.size)
        val first = providers[0]
        assertEquals("codex", first.getString("app"))
        assertEquals("O'Brien relay", first.getString("name"))
        assertEquals("openai_responses", first.getJSONObject("meta").getString("apiFormat"))
        assertEquals("gpt-6", first.getJSONObject("settingsConfig").getString("model"))
        assertTrue(first.getBoolean("isCurrent"))
        val endpoints = first.getJSONObject("meta").getJSONObject("custom_endpoints")
        assertEquals(2, endpoints.length())
        assertFalse(endpoints.has("https://primary.example/v1"))
        assertEquals(43L, endpoints.getJSONObject("https://backup-2.example/v1").getLong("addedAt"))
        assertEquals(51L, endpoints.getJSONObject("https://backup.example/v1").getLong("addedAt"))
        assertEquals("line one; line two", first.getString("notes"))
        assertTrue(first.getBoolean("inFailoverQueue"))
        assertFalse(providers[1].getBoolean("inFailoverQueue"))
        assertFalse(providers[1].has("websiteUrl"))
    }

    @Test
    fun ignoresNonTargetStatementsAndDoesNotExecuteThem() {
        val sql = """
            CREATE TABLE settings (key TEXT, value TEXT);
            INSERT INTO settings VALUES ('x', 'DROP TABLE providers;');
            INSERT INTO providers (id, app_type, name, settings_config, meta) VALUES ('p', 'claude', 'P', '{"env":{}}', '{}');
        """.trimIndent()

        val result = CcSwitchSqlImport.parse(sql)
        assertEquals(1, result.size)
        assertEquals("p", result.single().getString("id"))
    }

    @Test
    fun supportsHexEncodedUtf8TextFromSqliteDump() {
        val result = CcSwitchSqlImport.parse(
            "INSERT INTO \"providers\" (\"id\", \"app_type\", \"name\", \"settings_config\", \"meta\") " +
                "VALUES (CAST(X'70' AS TEXT), CAST(X'636F646578' AS TEXT), CAST(X'4E616D65' AS TEXT), " +
                "CAST(X'7B7D' AS TEXT), CAST(X'7B7D' AS TEXT));",
        )
        assertEquals("codex", result.single().getString("app"))
    }

    @Test
    fun rejectsMalformedProviderRowsWithUsefulMessage() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            CcSwitchSqlImport.parse(
                "INSERT INTO providers (id, app_type, name, settings_config, meta) VALUES ('p', 'codex', 'P', '[]', '{}');",
            )
        }
        assertTrue(error.message.orEmpty().contains("settings_config"))
    }

    @Test
    fun endpointTableRemovesStaleMetadataWhenProviderHasNoEndpointRows() {
        val provider = CcSwitchSqlImport.parse(
            "CREATE TABLE IF NOT EXISTS \"provider_endpoints\" (provider_id TEXT, app_type TEXT, url TEXT);" +
                "INSERT INTO providers (id, app_type, name, settings_config, meta) " +
                "VALUES ('p', 'codex', 'P', '{}', '{\"customEndpoints\":{\"https://stale.example/v1\":{\"url\":\"https://stale.example/v1\",\"addedAt\":1}},\"apiFormat\":\"openai_responses\"}');",
        ).single()

        assertFalse(provider.getJSONObject("meta").has("custom_endpoints"))
        assertFalse(provider.getJSONObject("meta").has("customEndpoints"))
        assertEquals("openai_responses", provider.getJSONObject("meta").getString("apiFormat"))
    }

    @Test
    fun partialDumpWithoutAnEndpointTableRetainsEmbeddedEndpointsAndOptionalFields() {
        val provider = CcSwitchSqlImport.parse(
            "\uFEFF" + """
                -- CREATE TABLE provider_endpoints (provider_id TEXT, app_type TEXT, url TEXT);
                INSERT INTO providers (id, app_type, name, settings_config, meta)
                VALUES ('p', 'codex', 'P', '{}', '{"custom_endpoints":{"https://extra.example":{"url":"https://extra.example","addedAt":7}}}');
            """.trimIndent(),
        ).single()

        assertEquals(7L, provider.getJSONObject("meta").getJSONObject("custom_endpoints")
            .getJSONObject("https://extra.example").getLong("addedAt"))
        assertFalse(provider.getBoolean("isCurrent"))
        assertFalse(provider.getBoolean("inFailoverQueue"))
    }

    @Test
    fun matchesUpstreamEndpointOrderingAndIsolationAcrossBatchesAndApps() {
        val sql = """
            -- CC Switch SQLite 导出
            -- 生成时间: 2026-12-25 08:00:00
            PRAGMA foreign_keys=OFF;
            PRAGMA user_version=31;
            BEGIN TRANSACTION;
            CREATE TABLE provider_endpoints (id INTEGER PRIMARY KEY AUTOINCREMENT, provider_id TEXT NOT NULL, app_type TEXT NOT NULL, url TEXT NOT NULL, added_at INTEGER, FOREIGN KEY (provider_id, app_type) REFERENCES providers(id, app_type) ON DELETE CASCADE);
            CREATE TABLE providers (id TEXT NOT NULL, app_type TEXT NOT NULL, name TEXT NOT NULL, settings_config TEXT NOT NULL, meta TEXT NOT NULL DEFAULT '{}', PRIMARY KEY (id, app_type));
            INSERT INTO "provider_endpoints" ("id", "provider_id", "app_type", "url", "added_at") VALUES (1, 'z', 'claude', 'https://shared', 20),(2, 'z', 'claude', 'https://shared', 10);
            INSERT INTO "provider_endpoints" ("id", "provider_id", "app_type", "url", "added_at") VALUES (3, 'z', 'claude', 'https://null', NULL),(4, 'z', 'codex', 'https://other-app', 30);
            INSERT INTO "providers" ("id", "app_type", "name", "settings_config", "meta") VALUES ('z', 'claude', 'A', '{"env":{"CLAUDE_MODEL":"claude"}}', '{}'),('z', 'codex', 'B', '{"config":"model = \"gpt-test\""}', '{}');
            DELETE FROM sqlite_sequence;
            INSERT INTO sqlite_sequence (name, seq) VALUES ('provider_endpoints', 4);
            COMMIT;
            PRAGMA foreign_keys=ON;
        """.trimIndent()
        val rows = CcSwitchSqlImport.parse(sql).associateBy { it.getString("app") }
        val claude = rows.getValue("claude").getJSONObject("meta").getJSONObject("custom_endpoints")
        val codex = rows.getValue("codex").getJSONObject("meta").getJSONObject("custom_endpoints")
        assertEquals(2, claude.length())
        assertEquals(20L, claude.getJSONObject("https://shared").getLong("addedAt"))
        assertEquals(0L, claude.getJSONObject("https://null").getLong("addedAt"))
        assertEquals(1, codex.length())
        assertEquals(30L, codex.getJSONObject("https://other-app").getLong("addedAt"))
    }

    @Test
    fun malformedJsonInLaterBatchReportsGlobalRowWithoutEchoingContents() {
        for (badJson in listOf("{\"key\":\"private-placeholder\"", "{} private-placeholder")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                CcSwitchSqlImport.parse(
                    "INSERT INTO providers (id, app_type, name, settings_config) VALUES ('1', 'codex', 'A', '{}');" +
                        "INSERT INTO providers (id, app_type, name, settings_config) VALUES ('2', 'codex', 'B', '$badJson');",
                )
            }
            assertTrue(error.message.orEmpty().contains("第 2 行 settings_config"))
            assertFalse(error.stackTraceToString().contains("private-placeholder"))
        }
    }

    @Test
    fun incompleteExportDoesNotImportTheFirstCompleteBatch() {
        val partial = """
            -- CC Switch SQLite 导出
            BEGIN TRANSACTION;
            INSERT INTO "providers" ("id", "app_type", "name", "settings_config") VALUES ('1', 'codex', 'COMMIT;', '{}');
            -- COMMIT;
        """.trimIndent()
        val error = assertThrows(IllegalArgumentException::class.java) { CcSwitchSqlImport.parse(partial) }
        assertTrue(error.message.orEmpty().contains("事务未完成"))
        assertThrows(IllegalArgumentException::class.java) { CcSwitchSqlImport.parse(partial + "\nROLLBACK;") }
        assertEquals(1, CcSwitchSqlImport.parse(partial + "\nCOMMIT;").size)
    }

    @Test
    fun rejectsNonLiteralTargetTableValues() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            CcSwitchSqlImport.parse(
                "INSERT INTO providers (id, app_type, name, settings_config, meta) VALUES ('p', lower('codex'), 'P', '{}', '{}');",
            )
        }
        assertTrue(error.message.orEmpty().contains("字面量"))
    }

    @Test
    fun rejectsUnclosedQuotedDump() {
        assertThrows(IllegalArgumentException::class.java) {
            CcSwitchSqlImport.parse("INSERT INTO providers VALUES ('unfinished")
        }
    }

    @Test
    fun databaseFileEntryPointReportsMissingFileBeforeOpeningSqlite() {
        val missing = File(System.getProperty("java.io.tmpdir"), "cc-switch-${UUID.randomUUID()}.db")
        val error = assertThrows(IllegalArgumentException::class.java) {
            CcSwitchSqlImport.parse(missing)
        }
        assertTrue(error.message.orEmpty().contains("文件不存在"))
    }

    @Test
    fun readsProviderAndEndpointsFromReadOnlyDatabaseFile() {
        val file = File.createTempFile("cc-switch-import-", ".db")
        try {
            val writable = openWritableDatabaseOrSkip(file)
            writable.use { database ->
                database.execSQL(
                    "CREATE TABLE providers (id TEXT NOT NULL, app_type TEXT NOT NULL, name TEXT NOT NULL, " +
                        "settings_config TEXT NOT NULL, website_url TEXT, category TEXT, created_at INTEGER, " +
                        "sort_index INTEGER, notes TEXT, icon TEXT, icon_color TEXT, meta TEXT NOT NULL, " +
                        "is_current INTEGER NOT NULL, in_failover_queue INTEGER NOT NULL)",
                )
                database.execSQL(
                    "CREATE TABLE provider_endpoints (id INTEGER PRIMARY KEY, provider_id TEXT NOT NULL, " +
                        "app_type TEXT NOT NULL, url TEXT NOT NULL, added_at INTEGER)",
                )
                database.insertOrThrow(
                    "providers",
                    null,
                    ContentValues().apply {
                        put("id", "phone-import")
                        put("app_type", "codex")
                        put("name", "Phone relay")
                        put("settings_config", "{\"model\":\"gpt-6\"}")
                        put("meta", "{\"apiFormat\":\"openai_responses\"}")
                        put("in_failover_queue", 1)
                        put("is_current", 1)
                    },
                )
                database.insertOrThrow(
                    "provider_endpoints",
                    null,
                    ContentValues().apply {
                        put("provider_id", "phone-import")
                        put("app_type", "codex")
                        put("url", "https://backup.example/v1")
                        put("added_at", 42L)
                    },
                )
            }

            val provider = CcSwitchSqlImport.parse(file).single()
            assertEquals("codex", provider.getString("app"))
            assertEquals("gpt-6", provider.getJSONObject("settingsConfig").getString("model"))
            assertEquals(
                42L,
                provider.getJSONObject("meta").getJSONObject("custom_endpoints")
                    .getJSONObject("https://backup.example/v1").getLong("addedAt"),
            )
            assertTrue(provider.getBoolean("inFailoverQueue"))
            assertTrue(provider.getBoolean("isCurrent"))

            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { readOnly ->
                readOnly.rawQuery("SELECT COUNT(*) FROM providers", null).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(1, cursor.getInt(0))
                }
            }
        } finally {
            file.delete()
            File(file.absolutePath + "-journal").delete()
            File(file.absolutePath + "-wal").delete()
            File(file.absolutePath + "-shm").delete()
        }
    }

    @Test
    fun databaseFileWithOnlyProvidersStillImportsEmbeddedEndpoints() {
        val file = File.createTempFile("cc-switch-import-incomplete-", ".db")
        try {
            openWritableDatabaseOrSkip(file).use { database ->
                database.execSQL(
                    "CREATE TABLE providers (id TEXT NOT NULL, app_type TEXT NOT NULL, name TEXT NOT NULL, " +
                        "settings_config TEXT NOT NULL, meta TEXT NOT NULL)",
                )
                database.execSQL(
                    """INSERT INTO providers VALUES ('legacy', 'codex', 'Legacy', '{}', '{"custom_endpoints":{"https://extra.example":{"url":"https://extra.example","addedAt":8}}}')""",
                )
            }
            val provider = CcSwitchSqlImport.parse(file).single()
            assertEquals("legacy", provider.getString("id"))
            assertFalse(provider.getBoolean("isCurrent"))
            assertEquals(8L, provider.getJSONObject("meta").getJSONObject("custom_endpoints")
                .getJSONObject("https://extra.example").getLong("addedAt"))

            openWritableDatabaseOrSkip(file).use {
                it.execSQL("CREATE TABLE provider_endpoints (provider_id TEXT, app_type TEXT)")
            }
            val error = assertThrows(IllegalArgumentException::class.java) {
                CcSwitchSqlImport.parse(file)
            }
            assertTrue(error.message.orEmpty().contains("provider_endpoints 表结构不兼容"))
        } finally {
            file.delete()
            File(file.absolutePath + "-journal").delete()
            File(file.absolutePath + "-wal").delete()
            File(file.absolutePath + "-shm").delete()
        }
    }

    private fun openWritableDatabaseOrSkip(file: File): SQLiteDatabase = try {
        SQLiteDatabase.openOrCreateDatabase(file.absolutePath, null)
    } catch (error: RuntimeException) {
        if (error.message.orEmpty().contains("not mocked", ignoreCase = true)) {
            assumeNoException("Android SQLite framework is unavailable in local JVM tests", error)
        }
        throw error
    }
}
