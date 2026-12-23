// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.rules.TemporaryFolder

class SolWebSkillsTest {
    @get:Rule val temp = TemporaryFolder()
    private val phoneSkill = File("src/main/assets/codex-mobile/skills/sol-android-phone/SKILL.md")
    private val qqSkill = File("src/main/assets/" + SolWebSkills.QQ_ASSET)

    @Test fun qqWorkflowInstallsOncePerAccountAndRespectsLocalChanges() {
        val home = temp.newFolder("account-one")
        val second = temp.newFolder("account-two")
        val user = temp.newFolder("user")
        val path = "skills/qq-level-tasks/SKILL.md"
        assertTrue(SolWebSkills.installQqSkill(home) { qqSkill.readBytes() })
        val file = File(home, path)
        assertArrayEquals(qqSkill.readBytes(), file.readBytes())
        assertFalse(SolWebSkills.installQqSkill(home) { error("already installed") })
        file.parentFile!!.deleteRecursively()
        assertFalse(SolWebSkills.installQqSkill(home) { error("intentionally removed") })
        val own = File(user, path)
        own.parentFile!!.mkdirs()
        own.writeText("my custom workflow")
        assertFalse(SolWebSkills.installQqSkill(user) { error("user-owned") })
        assertEquals("my custom workflow", own.readText())
        assertTrue(runCatching { SolWebSkills.installQqSkill(second) { qqSkill.readBytes()+1.toByte() } }.isFailure)
        assertFalse(File(second,path).exists())
        assertTrue(SolWebSkills.installQqSkill(second) { qqSkill.readBytes() })
    }

    private val androidCliSkill = File("src/main/assets/codex-mobile/skills/android-cli/SKILL.md")

    private fun sha(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun sample(source: File): String {
        val files = mapOf("a/SKILL.md" to "example", "a/LICENSE.txt" to "notice", "b/SKILL.md" to "original")
        val manifest = files.entries.joinToString("") { (name, value) ->
            val file = File(source, name)
            file.parentFile!!.mkdirs()
            file.writeText(value)
            sha(value) + "  " + name + "\n"
        }
        File(source.parentFile, "skills.sha256").writeText(manifest)
        return sha(manifest)
    }

    @Test fun installsOncePerAccountWithoutReplacingExistingOrRemovedSkills() {
        val source = temp.newFolder("skills")
        val inventory = sample(source)
        val first = temp.newFolder("alice")
        val second = temp.newFolder("bob")
        val existing = File(first, "skills/b/SKILL.md")
        existing.parentFile!!.mkdirs()
        existing.writeText("my skill")
        assertEquals(1, SolWebSkills.install(source, first, inventory))
        assertEquals("my skill", existing.readText())
        assertEquals("notice", File(first, "skills/a/LICENSE.txt").readText())
        File(first, "skills/a").deleteRecursively()
        assertEquals(0, SolWebSkills.install(source, first, inventory))
        assertFalse(File(first, "skills/a").exists())
        assertEquals(2, SolWebSkills.install(source, second, inventory))
        assertEquals("original", File(second, "skills/b/SKILL.md").readText())
    }

    @Test fun rejectsTamperingAndLinksBeforePublishingAnySkill() {
        val source = temp.newFolder("skills")
        val inventory = sample(source)
        val home = temp.newFolder("home")
        assertTrue(runCatching { SolWebSkills.install(source, home) }.isFailure)
        val file = File(source, "b/SKILL.md")
        file.writeText("modified")
        assertTrue(runCatching { SolWebSkills.install(source, home, inventory) }.isFailure)
        assertFalse(File(home, "skills/a").exists())
        val outside = temp.newFile("outside").apply { writeText("original") }
        file.delete()
        Files.createSymbolicLink(file.toPath(), outside.toPath())
        try {
            assertTrue(runCatching { SolWebSkills.install(source, home, inventory) }.isFailure)
            assertFalse(File(home, "skills/b").exists())
        } finally { Files.delete(file.toPath()) }
        file.writeText("original")
        assertEquals(2, SolWebSkills.install(source, home, inventory))
    }

    @Test fun installsMobilePhoneSkillWithoutReplacingAccountOwnedSkill() {
        assumeTrue("mobile phone skill asset is available", phoneSkill.isFile)
        val home = temp.newFolder("phone-home")
        assertTrue(SolWebSkills.installPhoneSkill(home) { phoneSkill.readBytes() })
        val installed = File(home, "skills/sol-android-phone/SKILL.md")
        assertEquals(phoneSkill.readText(), installed.readText())
        assertFalse(SolWebSkills.installPhoneSkill(home) { error("must not reread after marker") })

        val userOwned = temp.newFolder("user-owned")
        val existing = File(userOwned, "skills/sol-android-phone/SKILL.md")
        existing.parentFile!!.mkdirs()
        existing.writeText("user-owned")
        assertFalse(SolWebSkills.installPhoneSkill(userOwned) { phoneSkill.readBytes() })
        assertEquals("user-owned", existing.readText())
    }

    @Test fun rejectsTamperedMobilePhoneSkillBeforePublishingIt() {
        val home = temp.newFolder("bad-phone-home")
        assertTrue(runCatching {
            SolWebSkills.installPhoneSkill(home) {
                "---\nname: sol-android-phone\ndescription: bad\n---\nchanged".toByteArray()
            }
        }.isFailure)
        assertFalse(File(home, "skills/sol-android-phone").exists())
    }

    @Test fun androidCliIsIndependentOfThePhoneWorkflowAndLoadsOnlyOncePerAccount() {
        val home = temp.newFolder("cli-owner")
        val other = temp.newFolder("cli-other")
        assertTrue(File(home, ".sol-android-phone-installed-v1").createNewFile())
        assertFalse(SolWebSkills.installPhoneSkill(home) { error("phone workflow was deleted") })
        assertTrue(SolWebSkills.installAndroidCliSkill(home) { androidCliSkill.readBytes() })
        val installed = File(home, "skills/android-cli/SKILL.md")
        assertArrayEquals(androidCliSkill.readBytes(), installed.readBytes())
        assertFalse(SolWebSkills.installAndroidCliSkill(home) { error("unnecessary asset read") })
        assertTrue(installed.parentFile!!.deleteRecursively())
        assertFalse(SolWebSkills.installAndroidCliSkill(home) { error("respect deletion") })
        assertFalse(installed.exists())
        assertTrue(SolWebSkills.installAndroidCliSkill(other) { androidCliSkill.readBytes() })
        assertTrue(SolWebSkills.installPhoneSkill(other) { phoneSkill.readBytes() })
        assertArrayEquals(androidCliSkill.readBytes(), File(other, "skills/android-cli/SKILL.md").readBytes())
        assertArrayEquals(phoneSkill.readBytes(), File(other, "skills/sol-android-phone/SKILL.md").readBytes())
    }

    @Test fun existingAndroidCliWinsWithoutOpeningTheAsset() {
        val home = temp.newFolder("custom-cli")
        val existing = File(home, "skills/android-cli/SKILL.md")
        assertTrue(existing.parentFile!!.mkdirs())
        existing.writeText("custom workflow")
        assertFalse(SolWebSkills.installAndroidCliSkill(home) { error("user owns this skill") })
        assertEquals("custom workflow", existing.readText())
        assertTrue(existing.parentFile!!.deleteRecursively())
        assertFalse(SolWebSkills.installAndroidCliSkill(home) { error("respect user removal") })
    }

    @Test fun invalidOrInterruptedAndroidCliReadDoesNotPublishOrBlockRecovery() {
        val home = temp.newFolder("invalid-cli")
        val installed = File(home, "skills/android-cli")
        assertThrows(IllegalStateException::class.java) {
            SolWebSkills.installAndroidCliSkill(home) { phoneSkill.readBytes() }
        }
        assertThrows(java.io.IOException::class.java) {
            SolWebSkills.installAndroidCliSkill(home) { throw java.io.IOException() }
        }
        assertFalse(installed.exists())
        assertTrue(SolWebSkills.installAndroidCliSkill(home) { androidCliSkill.readBytes() })
    }

    @Test fun androidCliRejectsRedirectedSkillDirectoriesWithoutWritingOutsideAccount() {
        val home = temp.newFolder("redirected-cli")
        val outside = temp.newFolder("other-owner")
        val link = File(home, "skills").toPath()
        Files.createSymbolicLink(link, outside.toPath())
        try {
            var reads = 0
            assertThrows(IllegalStateException::class.java) {
                SolWebSkills.installAndroidCliSkill(home) { reads++; androidCliSkill.readBytes() }
            }
            assertEquals(0, reads)
            assertFalse(File(outside, "android-cli").exists())
        } finally { Files.delete(link) }
        assertTrue(SolWebSkills.installAndroidCliSkill(home) { androidCliSkill.readBytes() })
    }
}
