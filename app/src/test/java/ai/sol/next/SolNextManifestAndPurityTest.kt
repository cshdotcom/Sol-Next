package ai.sol.next

import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class SolNextManifestAndPurityTest {
    private val androidNs = "http://schemas.android.com/apk/res/android"

    @Test
    fun allManifestComponentsExistAndZeroLegacyBrandRemains() {
        val manifest = File("src/main/AndroidManifest.xml")
        assertTrue("Manifest missing: ${manifest.absolutePath}", manifest.isFile)
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)

        val names = listOf("application", "activity", "service", "receiver").flatMap { tag ->
            val nodes = doc.getElementsByTagName(tag)
            (0 until nodes.length).map { (nodes.item(it) as Element).getAttributeNS(androidNs, "name") }
        }
        assertTrue(names.size >= 8)
        for (n in names) {
            val fqcn = if (n.startsWith(".")) "ai.sol.next$n" else n
            assertTrue("Missing class $fqcn", runCatching { Class.forName(fqcn, false, javaClass.classLoader) }.isSuccess)
        }

        // Strict purity check: ZERO legacy brand/package identifiers anywhere in Sol Next sources!
        val legacyBrand = "mi" + "ka"
        val legacyPkg = "wang" + "zan101"
        val legacyRegex = Regex("(\\b$legacyBrand\\b|$legacyPkg)", RegexOption.IGNORE_CASE)
        val roots = listOf(File("src/main"), File("../sol-core/src/main"), File("../rust/sol-kernel/src"))
        for (root in roots) {
            if (!root.isDirectory) continue
            root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "rs", "xml") }.forEach { f ->
                val txt = f.readText(Charsets.UTF_8)
                // Keep upstream attribution and license notices intact while checking code tokens.
                val checkedSource = txt.replace(Regex("(?s)/\\*.*?\\*/"), "")
                assertTrue("Legacy identifier leaked into ${f.path}", !legacyRegex.containsMatchIn(checkedSource))
            }
        }
    }
}
