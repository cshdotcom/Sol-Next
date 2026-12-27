// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.bridge.SolEmbeddedAgentRuntime
import ai.sol.next.bridge.SolNativeBridgeProbe
import ai.sol.next.bridge.SolWebInstructions
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.superapp.CcSwitchSqlImport
import ai.sol.next.superapp.SolCcSwitchPresets
import ai.sol.next.superapp.SolCcSwitchStore
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import java.io.File
import java.util.zip.ZipFile

/** Run "seed" on the baseline, then "verify" on the new build after install -r.
 * Only synthetic data in an isolated directory. The app's configured models are never opened. */
internal fun verifyCcSwitchUpgrade(app: SolNextApp, phase: String, result: Bundle) {
    val dir = File(app.filesDir, "ccswitch-upgrade-test").apply { mkdirs() }
    if (phase == "instructions") {
        val root = java.nio.file.Files.createTempDirectory(dir.toPath(), "instructions-").toFile().canonicalFile
        try {
            val home = SolEmbeddedAgentRuntime.webHome(root, "test-only")
            val guidance = SolWebInstructions.PARALLEL_AGENTS_INSTRUCTION
            val env = mapOf("HOME" to home.path)
            check(SolWebInstructions.install(env, home)) { "default install failed" }
            check(File(home, ".codex/AGENTS.md").readText() == guidance + "\n")
            val custom = File(home, "custom").apply { mkdirs() }
            val target = File(custom, "AGENTS.override.md").apply { writeText("existing\r\n") }
            val fallback = File(custom, "AGENTS.md").apply { writeText("untouched") }
            val customEnv = env + ("CODEX_HOME" to custom.path)
            check(SolWebInstructions.install(customEnv, home)) { "override install failed" }
            check(!SolWebInstructions.install(customEnv, home))
            check(target.readText() == "existing\r\n\r\n" + guidance + "\r\n")
            check(fallback.readText() == "untouched")
            target.writeText("edited")
            check(!SolWebInstructions.install(customEnv, home) && target.readText() == "edited")
            result.putString("mobileInstructions", "OK")
        } finally {
            root.deleteRecursively()
        }
        return
    }
    if (phase == "instructionWire") {
        check(!app.hasConfiguredModelApi())
        result.putAll(kotlinx.coroutines.runBlocking {
            SolNativeBridgeProbe.run(app, screen = false, checkInstructions = true)
        })
        return
    }
    val settings = SolSettingsStore(app.getSharedPreferences("ccswitch-upgrade-test", Context.MODE_PRIVATE))
    fun open() = SolCcSwitchStore(dir, settings)
    val store = open()
    if (phase == "seed") {
        val saved = store.importProfilesJsonDetailed(
            """{"activeChatProfileId":"baseline","profiles":[{"id":"baseline","name":"Original","kind":"custom","baseUrl":"https://old.test/v1","apiKey":"fixture-inert","chatModel":"saved-model","protocol":"openai"}]}""",
        )
        check(saved.ok && open().state.value.activeChatProfileId == "baseline")
        result.putString("seed", "OK")
        return
    }
    check(phase == "verify")
    val current = store.state.value
    val original = current.profiles.single { it.id == "baseline" }
    check(current.activeChatProfileId == original.id && original.chatModel == "saved-model")
    check(original.apiKey == "fixture-inert" && !original.inFailoverQueue)
    check(!store.exportRedactedJson().contains("fixture-inert"))
    result.putString("upgrade", "OK")
    val presets = SolCcSwitchPresets.load(app)
    check(presets.size >= 1438)
    result.putInt("presets", presets.size)

    val db = File.createTempFile("cc-switch", ".db", dir)
    try {
        SQLiteDatabase.openOrCreateDatabase(db.absolutePath, null).use {
            it.execSQL("CREATE TABLE providers(id TEXT, app_type TEXT, name TEXT, settings_config TEXT, meta TEXT, is_current INTEGER, in_failover_queue INTEGER)")
            it.execSQL("""INSERT INTO providers VALUES ('new','codex','New','{"baseUrl":"https://new.test/v1","model":"alternate","apiKey":"fixture-new"}','{"custom_endpoints":{"https://legacy.test":{"url":"https://legacy.test","addedAt":8}}}',1,1)""")
        }
        fun endpoint(url: String) = CcSwitchSqlImport.parse(db).single().getJSONObject("meta")
            .getJSONObject("custom_endpoints").getJSONObject(url).getLong("addedAt")
        check(endpoint("https://legacy.test") == 8L)
        result.putString("sqliteLegacy", "OK")
        SQLiteDatabase.openOrCreateDatabase(db.absolutePath, null).use {
            it.execSQL("CREATE TABLE provider_endpoints(provider_id TEXT, app_type TEXT, url TEXT, added_at INTEGER)")
            it.execSQL("INSERT INTO provider_endpoints VALUES ('new','codex','https://backup.test/v1',42)")
        }
        val bytes = db.readBytes()
        check(endpoint("https://backup.test/v1") == 42L)
        check(store.importCcSwitchDatabaseDetailed(db).ok)
        check(db.readBytes().contentEquals(bytes))
        val restored = open().state.value
        check(restored.activeChatProfileId == "baseline")
        val imported = restored.profiles.single { it.sourceProviderId == "new" }
        check(imported.isSourceCurrent && imported.inFailoverQueue && imported.apiKey == "fixture-new")
        check(imported.endpoints == listOf("https://backup.test/v1"))
        result.putString("sqliteReadOnly", "OK")
        SQLiteDatabase.openOrCreateDatabase(db.absolutePath, null).use {
            it.execSQL("DROP TABLE provider_endpoints")
            it.execSQL("CREATE TABLE provider_endpoints(provider_id TEXT, app_type TEXT)")
        }
        check(!store.importCcSwitchDatabaseDetailed(db).ok)
        check(open().state.value == restored)
        result.putString("rollback", "OK")
    } finally {
        SQLiteDatabase.deleteDatabase(db)
    }
    val source = app.selfSourceSync.syncIfNeeded()
    check(source.ready && app.selfSourceSync.isSyncedForCurrentApk())
    ZipFile(app.applicationInfo.sourceDir).use { apk ->
        for (name in listOf("cl100k_base.ranks", "o200k_base.ranks", "LICENSE-tiktoken.txt")) {
            val copy = File(source.sourceDir, "sol-core/src/main/resources/solusage/$name")
            val content = apk.getInputStream(apk.getEntry("solusage/$name")).use { it.readBytes() }
            check(copy.readBytes().contentEquals(content))
        }
    }
    result.putString("offlineSource", "OK")
}
