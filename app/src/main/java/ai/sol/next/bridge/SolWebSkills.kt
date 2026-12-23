// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/** Install the approved 4096 personal skills once per account. No script runs during setup. */
internal object SolWebSkills {
    private const val INVENTORY = "4796d98f0828f000f6f13266584b7f24543baaa28fdc14efe5c61544cac7c1fd"
    private const val CATALOG = "0897dbf7a0c1ea1818466e7b23b4093ed2afcbb18dd3ac5f1268eec60814834e"
    private const val PHONE_SKILL = "sol-android-phone"
    private const val PHONE_SKILL_SHA256 = "9d3a436f01602570e12f337160305025faae360ee1974a5bc6bfb255c1b320b6"
    private const val ANDROID_CLI_SKILL = "android-cli"
    private const val ANDROID_CLI_SKILL_SHA256 = "4d09ba3f9a8e265202c117ac689a2f9cfb32f9bc45671d8ba17a8d11c4b20791"
    const val QQ_ASSET = "codex-mobile/skills/qq-level-tasks/SKILL.md"
    private const val QQ_NAME = "qq-level-tasks"
    private const val QQ_DIGEST = "d60942280504b5d2507214f18fb97fa5cc853d17c09acccdc6380854b44384d7"
    private val component = Regex("[a-zA-Z0-9_-][a-zA-Z0-9._-]*")
    private fun sha256(bytes: ByteArray): String =
        BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes)).toString(16).padStart(64, '0')

    /** A read-only source in the signed runtime. Plugin installations remain account-owned. */
    fun marketplace(runtime: File): File {
        val root = File(runtime.canonicalFile, "marketplace")
        val catalog = File(root, ".agents/plugins/marketplace.json")
        check(catalog.canonicalFile == catalog && catalog.isFile && catalog.length() in 1..64_000L &&
            sha256(catalog.readBytes()) == CATALOG) { "本机插件清单校验失败，请安装完整版本" }
        return root
    }

    @Synchronized
    fun install(source: File, codex: File, inventory: String = INVENTORY): Int {
        require(inventory.matches(Regex("[0-9a-f]{64}")))
        val marker = File(codex, ".personal-skills-$inventory")
        if (Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS)) return 0
        val input = source.canonicalFile
        val index = File(input.parentFile, "skills.sha256")
        check(Files.isDirectory(source.toPath(), NOFOLLOW_LINKS) &&
            Files.isRegularFile(index.toPath(), NOFOLLOW_LINKS) && index.length() in 1..256_000L) {
            "缺少个人技能清单，请安装完整版本"
        }
        val manifest = index.readBytes()
        check(sha256(manifest) == inventory) { "个人技能清单校验失败，请重新安装" }
        val entries = manifest.toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
            .map { line ->
                val name = line.substringAfter("  ")
                require('/' in name && name.split('/').all { component.matches(it) })
                name to line.substringBefore("  ")
            }.groupBy { it.first.substringBefore('/') }
        val destination = File(codex.canonicalFile, "skills")
        check(destination.canonicalFile == destination && (destination.isDirectory || destination.mkdir())) {
            "无法准备个人技能目录"
        }
        // Stage outside the discovery path. An interruption never exposes a partial skill.
        val stage = Files.createTempDirectory(codex.toPath(), ".seed-").toFile()
        var installed = 0
        try {
            for ((name, files) in entries) {
                if (Files.exists(File(destination, name).toPath(), NOFOLLOW_LINKS)) continue
                for ((relative, checksum) in files) {
                    val file = File(input, relative)
                    check(file.canonicalFile == file && file.isFile && file.length() <= 512 * 1024L)
                    val data = file.readBytes()
                    check(sha256(data) == checksum) { "个人技能文件校验失败，请重新安装" }
                    val copy = File(stage, relative)
                    copy.parentFile!!.mkdirs()
                    copy.writeBytes(data)
                }
            }
            for (skill in stage.listFiles() ?: error("无法读取个人技能目录")) {
                val target = File(destination, skill.name)
                if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) continue
                Files.move(skill.toPath(), target.toPath())
                installed++
            }
            // A later user deletion is intentional. Do not reinstall it on every launch.
            marker.createNewFile()
        } finally {
            stage.deleteRecursively()
        }
        return installed
    }

    fun installPhoneSkill(codex: File, open: () -> ByteArray): Boolean =
        installMobileSkill(codex, PHONE_SKILL, PHONE_SKILL_SHA256, open)

    fun installAndroidCliSkill(codex: File, open: () -> ByteArray): Boolean =
        installMobileSkill(codex, ANDROID_CLI_SKILL, ANDROID_CLI_SKILL_SHA256, open)

    fun installQqSkill(codex: File, open: () -> ByteArray): Boolean =
        installMobileSkill(codex, QQ_NAME, QQ_DIGEST, open)

    // The one-screen CLI has a private empty home and no file tools. Supply the
    // signed procedure only for its own QQ goal, never account files or raw user text.
    fun pinnedQqWorkflow(goal: String, open: () -> ByteArray): String? {
        if (MobileQqLevel.intent(goal) == null) return null
        val bytes = open()
        check(bytes.size in 1..32 * 1024 && sha256(bytes) == QQ_DIGEST) { "QQ 等级技能校验失败" }
        return bytes.decodeToString().substringAfter("\n## 找到今天的清单\n").trim()
    }

    /** Add one signed workflow per account. Existing and intentionally removed skills stay user-owned. */
    @Synchronized
    private fun installMobileSkill(codex: File, name: String, expected: String, open: () -> ByteArray): Boolean {
        // File.canonicalFile may normalize macOS /var to /private/var even for a
        // normal directory. Reject symlinked account roots explicitly instead of
        // comparing spelling-dependent absolute paths.
        check(codex.isDirectory && !Files.isSymbolicLink(codex.toPath())) {
            "账号技能目录不可用"
        }
        val marker = File(codex, ".$name-installed-v1")
        if (Files.exists(marker.toPath(), NOFOLLOW_LINKS)) return false

        val destination = File(codex, "skills")
        check(!Files.isSymbolicLink(destination.toPath()) &&
            (destination.isDirectory || destination.mkdir())) { "无法准备账号技能目录" }
        val target = File(destination, name)
        if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) {
            marker.createNewFile()
            return false
        }

        val bytes = open()
        check(bytes.size in 1..32 * 1024 && sha256(bytes) == expected) {
            "$name 技能校验失败，请安装完整版本"
        }
        val text = bytes.toString(Charsets.UTF_8)
        check(text.startsWith("---\n") &&
            Regex("(?m)^name:\\s*${Regex.escape(name)}\\s*$").containsMatchIn(text) &&
            Regex("(?m)^description:\\s*.+$").containsMatchIn(text)) { "$name 技能格式异常" }

        // Stage outside Codex discovery. Publish one complete skill directory atomically.
        val stage = Files.createTempDirectory(codex.toPath(), ".phone-skill-").toFile()
        try {
            val stagedSkill = File(stage, name).apply { check(mkdir()) }
            File(stagedSkill, "SKILL.md").writeBytes(bytes)
            check(Files.isDirectory(destination.toPath(), NOFOLLOW_LINKS)) { "账号技能目录已变化" }
            try {
                Files.move(stagedSkill.toPath(), target.toPath())
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // A user-created skill always wins a race with automatic installation.
                marker.createNewFile()
                return false
            }
            marker.createNewFile()
            return true
        } finally {
            stage.deleteRecursively()
        }
    }
}
