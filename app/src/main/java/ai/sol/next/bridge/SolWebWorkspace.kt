// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.superapp.SolTomlFileLock
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.*

/**
 * Bind the mobile editor's default project, task and upload directories to the
 * same profile as its CLI. Apps and explicit shell commands still share an
 * Android UID. This does not create an OS-level sandbox for shell commands.
 */
internal object SolWebWorkspace {
    private val profile = Regex("[a-f0-9]{64}")

    private fun ensureDir(dir: File): File {
        check(dir.canonicalFile == dir && (dir.isDirectory || dir.mkdirs() || dir.isDirectory)) {
            "无法打开本机账号的工作区"
        }
        return dir
    }

    @Synchronized
    fun resolve(home: File, legacy: File): File {
        check(home.canonicalFile == home && profile.matches(home.name))
        check(legacy.canonicalFile == legacy && legacy.name == "sol_workbench" && legacy.isDirectory)
        val profiles = checkNotNull(home.parentFile)
        val marker = File(profiles, ".legacy-workspace-owner")
        check(marker.canonicalFile == marker)
        if (!marker.exists()) {
            // Establish ownership before seeding a new profile. Never give old
            // files to whichever user happens to sign in first after upgrade.
            val existing = checkNotNull(profiles.listFiles()).filter { candidate ->
                if (!profile.matches(candidate.name) || candidate.canonicalFile != candidate) return@filter false
                val cfg = File(candidate, ".codex/config.toml")
                val state = File(candidate, ".codex/.codex-global-state.json")
                (cfg.isFile && cfg.canonicalFile == cfg) || (state.isFile && state.canonicalFile == state)
            }
            replaceFile(marker, existing.singleOrNull()?.name ?: "separate")
        }
        val owner = marker.readText()
        check(owner == "separate" || owner.matches(profile))
        val root = if (owner == home.name) legacy else ensureDir(File(home, "sol_workbench"))
        if (root != legacy) {
            val codex = File(home, ".codex")
            check(codex.canonicalFile == codex)
            val done = File(home, ".personal-workspace-v1")
            if (!done.isFile) {
                replaceDefaults(codex, legacy.path, root.path)
                replaceFile(done, "1")
            }
        }
        ensureDir(File(root, ".uploads"))
        return root
    }

    private fun replaceFile(dest: File, text: String) {
        val temp = File.createTempFile(".workspace-", ".tmp", dest.parentFile)
        try {
            temp.writeText(text)
            try {
                Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { temp.delete() }
    }

    // Only change the old generated defaults. Never rewrite conversations,
    // preferences for custom projects, or the contents of users' files.
    private fun replaceDefaults(codex: File, old: String, root: String) {
        val config = File(codex, "config.toml")
        val state = File(codex, ".codex-global-state.json")
        for (file in listOf(config, state)) check(file.canonicalFile == file)
        if (codex.isDirectory) {
            SolTomlFileLock.withLock(config) {
                check(config.canonicalFile == config)
                if (config.isFile) {
                    val text = config.readText()
                    val seed = "projectlessWorkspaceRoot = \"$old/tasks\""
                    val changed = text.split('\n').joinToString("\n") {
                        if (it.trim() == seed) it.replace(old, root) else it
                    }
                    if (changed != text) replaceFile(config, changed)
                }
            }
        }
        if (!state.isFile) return
        val values = Json.parseToJsonElement(state.readText()).jsonObject.toMutableMap()
        val oldValue = JsonPrimitive(old)
        fun roots(list: JsonArray) = JsonArray(list.map { if (it == oldValue) JsonPrimitive(root) else it })
        var changed = false
        for (key in listOf("active-workspace-roots", "electron-saved-workspace-roots")) {
            val list = values[key] as? JsonArray ?: continue
            if (oldValue in list) { values[key] = roots(list); changed = true }
        }
        val labels = values["electron-workspace-root-labels"] as? JsonObject
        if (labels != null && old in labels) {
            values["electron-workspace-root-labels"] = JsonObject(labels - old + (root to labels.getValue(old)))
            changed = true
        }
        val projects = values["local-projects"] as? JsonObject
        if (projects != null) values["local-projects"] = JsonObject(projects.mapValues { (_, value) ->
            val project = value as? JsonObject ?: return@mapValues value
            val list = project["rootPaths"] as? JsonArray ?: return@mapValues value
            if (oldValue !in list) return@mapValues value
            changed = true
            JsonObject(project + ("rootPaths" to roots(list)))
        })
        if (changed) replaceFile(state, JsonObject(values).toString())
    }
}
