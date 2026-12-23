/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Super Capabilities Comprehensive JVM Tests)
 */

package ai.sol.next.core.hyper

import ai.sol.next.core.bridge.DesktopCliKind
import ai.sol.next.core.bridge.SolDesktopE2eeCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

class SolV950SuperCapabilitiesTest {

    // =========================================================================
    // 1. SolSuperToolkitEngine — Data & Format
    // =========================================================================

    @Test
    fun toolkitJsonQueryFormatMinifyCsvAndMarkdownTableWorkAccurately() {
        val sampleJson = """
            {"a":{"b":[{"name":"SolNext","ver":9.5}]},"items":[{"id":1,"price":199},{"id":2,"price":399},{"id":3,"price":599}]}
        """.trimIndent()

        assertEquals("SolNext", SolSuperToolkitEngine.execute("json_query", sampleJson, "a.b[0].name"))
        assertEquals("599", SolSuperToolkitEngine.execute("json_query", sampleJson, "items[-1].price"))
        assertEquals("3", SolSuperToolkitEngine.execute("json_query", sampleJson, "items.length"))

        val prices = SolSuperToolkitEngine.execute("json_query", sampleJson, "items[*].price")
        assertTrue(prices.contains("199") && prices.contains("399") && prices.contains("599"))

        val pretty = SolSuperToolkitEngine.execute("json_format", sampleJson)
        assertTrue(pretty.contains("\n"))
        val minified = SolSuperToolkitEngine.execute("json_minify", pretty)
        assertFalse(minified.contains("\n"))
        assertTrue(minified.contains("\"SolNext\""))

        val tableJson = """[{"name":"Alpha","score":98},{"name":"Beta","score":87}]"""
        val mdTable = SolSuperToolkitEngine.execute("json_to_markdown_table", tableJson)
        assertTrue(mdTable.contains("| name | score |"))
        assertTrue(mdTable.contains("| --- | --- |"))
        assertTrue(mdTable.contains("| Alpha | 98 |"))
        assertTrue(mdTable.contains("| Beta | 87 |"))

        val csv = SolSuperToolkitEngine.execute("json_to_csv", tableJson)
        assertTrue(csv.startsWith("name,score"))
        val csvMd = SolSuperToolkitEngine.execute("csv_to_markdown", csv)
        assertTrue(csvMd.contains("| Alpha | 98 |"))
    }

    @Test
    fun toolkitHtmlToMarkdownTextDiffStatsExtractDedupCaseAndWikilinksWorkCleanly() {
        val html = """
            <html>
            <head><title>Hidden</title><style>.ad{display:none;}</style><script>alert("xss")</script></head>
            <body>
              <nav><a href="/nav">Menu</a></nav>
              <h1>Sol Next v9.5.0</h1>
              <p>Read <a href="https://sol.ai/docs">Official Docs</a> for <strong>zero-bloat</strong> tools.</p>
              <ul><li>Fast</li><li>Offline</li></ul>
              <footer>Legal Footer</footer>
            </body>
            </html>
        """.trimIndent()

        val md = SolSuperToolkitEngine.execute("html_to_markdown", html)
        assertTrue(md.contains("# Sol Next v9.5.0"))
        assertTrue(md.contains("[Official Docs](https://sol.ai/docs)"))
        assertTrue(md.contains("**zero-bloat**"))
        assertTrue(md.contains("- Fast") && md.contains("- Offline"))
        assertFalse(md.contains("alert"))
        assertFalse(md.contains("display:none"))
        assertFalse(md.contains("Menu"))
        assertFalse(md.contains("Legal Footer"))

        val diff = SolSuperToolkitEngine.execute("text_diff", "alpha\nbeta\ngamma", "alpha\nBETA\ngamma\ndelta")
        assertTrue(diff.contains("--- original") && diff.contains("+++ modified"))
        assertTrue(diff.contains("@@"))
        assertTrue(diff.contains("-beta") && diff.contains("+BETA") && diff.contains("+delta"))
        assertTrue(SolSuperToolkitEngine.execute("text_diff", "same\nline", "same\nline").contains("No differences"))

        val stats = SolSuperToolkitEngine.execute("text_stats", "Sol Next 超级引擎\n第二行测试")
        assertTrue(stats.contains("CJK Characters: 9"))
        assertTrue(stats.contains("Estimated Tokens:"))

        val extracted = SolSuperToolkitEngine.execute(
            "text_extract",
            "Contact dev@sol.ai or visit https://sol.ai on 2026-11-29 #SolNext",
        )
        assertTrue(extracted.contains("dev@sol.ai"))
        assertTrue(extracted.contains("https://sol.ai"))
        assertTrue(extracted.contains("2026-11-29"))
        assertTrue(extracted.contains("#SolNext"))

        assertEquals("apple\nbanana\ncherry", SolSuperToolkitEngine.execute("text_dedup_sort", "cherry\napple\nbanana\napple"))
        assertEquals("http_server_port", SolSuperToolkitEngine.execute("case_convert", "HTTPServerPort", "snake"))
        assertEquals("httpServerPort", SolSuperToolkitEngine.execute("case_convert", "http_server_port", "camel"))

        val vaultNote = """
            # Title Heading
            参考 [[Sol Architecture]]、[[Knowledge Vault|知识库]] 以及 [[Roadmap#Q4]]。
            标签：#效率 #AI-Agent #2026目标
            忽略颜色 #fff #ff00aa、编号 #123、链接 https://example.com/#section 与代码 `[[Ignored]] #ignored`
        """.trimIndent()
        val (links, tags) = SolSuperToolkitEngine.extractMarkdownLinksAndTags(vaultNote)
        assertEquals(listOf("Sol Architecture", "Knowledge Vault", "Roadmap"), links)
        assertEquals(listOf("效率", "AI-Agent", "2026目标"), tags)
    }

    // =========================================================================
    // 2. SolSuperToolkitEngine — Crypto, Encoding & Dev Utilities
    // =========================================================================

    @Test
    fun toolkitCryptoBase64Sha256HmacJwtUlidPasswordAndRegexWorkAccurately() {
        val payload = "Sol Next v9.5.0 超级工具箱 +/="
        val b64 = SolSuperToolkitEngine.execute("base64_encode", payload)
        assertEquals(payload, SolSuperToolkitEngine.execute("base64_decode", b64))
        val b64Url = SolSuperToolkitEngine.execute("base64_encode", payload, "url")
        assertFalse(b64Url.contains("+") || b64Url.contains("/") || b64Url.contains("="))
        assertEquals(payload, SolSuperToolkitEngine.execute("base64_decode", b64Url))

        assertEquals("536f6c", SolSuperToolkitEngine.execute("hex_encode", "Sol"))
        assertEquals("Sol", SolSuperToolkitEngine.execute("hex_decode", "53 6f 6c"))
        assertEquals("hello world & 你好", SolSuperToolkitEngine.execute("url_decode", SolSuperToolkitEngine.execute("url_encode", "hello world & 你好")))

        // NIST SHA-256 test vectors
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            SolSuperToolkitEngine.execute("hash_sha256", "abc"),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            SolSuperToolkitEngine.execute("hash_sha256", ""),
        )
        assertEquals(128, SolSuperToolkitEngine.execute("hash_sha512", "abc").length)

        // RFC 4231 Test Case 2 for HMAC-SHA256
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            SolSuperToolkitEngine.execute("hmac_sha256", "what do ya want for nothing?", "Jefe"),
        )

        // JWT Decode (valid + expired)
        val hdrB64 = SolSuperToolkitEngine.base64Encode("""{"alg":"HS256","typ":"JWT"}""", urlSafe = true)
        val futureExp = Instant.now().epochSecond + 3600L
        val validBodyB64 = SolSuperToolkitEngine.base64Encode("""{"sub":"user_42","iss":"sol-next","exp":$futureExp}""", urlSafe = true)
        val validJwtRes = SolSuperToolkitEngine.execute("jwt_decode", "Bearer $hdrB64.$validBodyB64.fake_sig")
        assertTrue(validJwtRes.contains("HS256"))
        assertTrue(validJwtRes.contains("user_42"))
        assertTrue(validJwtRes.contains("VALID"))

        val expiredBodyB64 = SolSuperToolkitEngine.base64Encode("""{"sub":"old_user","exp":1600000000}""", urlSafe = true)
        val expiredJwtRes = SolSuperToolkitEngine.execute("jwt_decode", "$hdrB64.$expiredBodyB64.sig")
        assertTrue(expiredJwtRes.contains("EXPIRED"))

        // UUID, ULID, Password & Regex
        assertEquals(3, SolSuperToolkitEngine.execute("uuid_gen", "", "3").lines().size)
        val ulid = SolSuperToolkitEngine.execute("ulid_gen", "")
        assertEquals(26, ulid.length)
        assertTrue(SolSuperToolkitEngine.execute("password_gen", "", "20").contains("Entropy:"))
        assertTrue(SolSuperToolkitEngine.execute("password_strength", "123456").contains("Weak"))
        assertTrue(SolSuperToolkitEngine.execute("password_strength", "X9!kP2@mV7#qR4\$zW8").contains("Strong"))

        val rx = SolSuperToolkitEngine.execute("regex_test", "Order #1024 and #2048", """#(\d+)""")
        assertTrue(rx.contains("Matches: 2") && rx.contains("\$1=\"1024\"") && rx.contains("\$1=\"2048\""))
    }

    // =========================================================================
    // 3. SolSuperToolkitEngine — Time, Cron, Network, Units, Finance, Color & Creator
    // =========================================================================

    @Test
    fun toolkitCronTimestampCidrUnitsFinanceColorWcagAndCreatorScoreWorkAccurately() {
        // Cron explain: 30 9 * * 1-5 starting Sunday 2026-11-29 00:00 +08:00 -> Mon Nov 30 .. Fri Dec 04
        val cronOut = SolSuperToolkitEngine.execute("cron_explain", "30 9 * * 1-5", "2026-11-29T00:00:00+08:00", "Asia/Shanghai")
        assertTrue(cronOut.contains("周一至周五"))
        assertTrue(cronOut.contains("Monday through Friday"))
        assertTrue(cronOut.contains("2026-11-30 09:30"))
        assertTrue(cronOut.contains("2026-12-04 09:30"))
        assertTrue(cronOut.contains("5. "))

        val tsOut = SolSuperToolkitEngine.execute("timestamp_convert", "1700000000")
        assertTrue(tsOut.contains("Asia/Shanghai") && tsOut.contains("America/New_York") && tsOut.contains("UTC"))
        assertTrue(SolSuperToolkitEngine.execute("http_status", "429").contains("Too Many Requests"))

        // IPv4 CIDR
        val cidr = SolSuperToolkitEngine.execute("cidr_calc", "192.168.1.42/24", "192.168.1.200")
        assertTrue(cidr.contains("Network:   192.168.1.0"))
        assertTrue(cidr.contains("Broadcast: 192.168.1.255"))
        assertTrue(cidr.contains("Netmask:   255.255.255.0"))
        assertTrue(cidr.contains("First Host: 192.168.1.1"))
        assertTrue(cidr.contains("Last Host:  192.168.1.254"))
        assertTrue(cidr.contains("Usable Hosts: 254"))
        assertTrue(cidr.contains("YES (in subnet)"))
        assertTrue(SolSuperToolkitEngine.execute("cidr_calc", "10.0.0.1/32").contains("Usable Hosts: 1"))

        // Unit conversion (temp, length, data, mass, speed, area)
        assertTrue(SolSuperToolkitEngine.execute("unit_convert", "100", "c", "f").contains("212 °F"))
        assertTrue(SolSuperToolkitEngine.execute("unit_convert", "0 c to k").contains("273.15 K"))
        assertTrue(SolSuperToolkitEngine.execute("unit_convert", "1", "mi", "km").contains("1.609344 km"))
        assertTrue(SolSuperToolkitEngine.execute("unit_convert", "1", "gib", "mib").contains("1024 MiB"))
        assertTrue(SolSuperToolkitEngine.execute("unit_convert", "1", "gb", "mb").contains("1000 MB"))
        assertTrue(SolSuperToolkitEngine.execute("unit_convert", "10", "ms", "kmh").contains("36 km/h"))

        // Finance calculations
        assertTrue(SolSuperToolkitEngine.execute("finance_calc", "10000, 5%, 10", "compound").contains("16288.95"))
        assertTrue(SolSuperToolkitEngine.execute("finance_calc", "1000000, 3.6%, 30", "mortgage").contains("4546.45"))
        assertTrue(SolSuperToolkitEngine.execute("finance_calc", "10000, 15000", "roi").contains("50%"))
        assertTrue(SolSuperToolkitEngine.execute("finance_calc", "2999, 85折", "discount").contains("2549.15"))
        assertTrue(SolSuperToolkitEngine.execute("finance_calc", "60, 100", "margin").contains("Margin: 40%"))

        // Color & WCAG 2.1 contrast
        assertEquals(21.0, SolSuperToolkitEngine.wcagContrastRatio("#000000", "#FFFFFF"), 0.01)
        val hiContrast = SolSuperToolkitEngine.execute("color_convert", "#000000", "#FFFFFF")
        assertTrue(hiContrast.contains("21:1"))
        assertTrue(hiContrast.contains("AA Normal (>=4.5): PASS"))
        assertTrue(hiContrast.contains("AAA Normal (>=7.0): PASS"))

        val loContrast = SolSuperToolkitEngine.execute("color_convert", "#AAAAAA", "#FFFFFF")
        assertTrue(loContrast.contains("AA Normal (>=4.5): FAIL"))
        assertTrue(SolSuperToolkitEngine.execute("color_convert", "hsl(120, 100%, 50%)").contains("#00FF00"))

        // Creator Score
        val strongPost = """
            亲测 3 招避坑！手机端 AI 效率神器为什么能省下 2 小时？🔥
            1. 零依赖本地工具箱，离线秒算 JSON / Cron / 单位换算 ✅
            2. 双链知识库自动蒸馏成技能胶囊，零上下文膨胀 🚀
            3. 32 套高频工作流模板，一键复用 ✨
            你平时最常用的效率工具是什么？欢迎在评论区留言，记得先收藏防走丢！
            #效率工具 #AI助手 #生产力 #手机办公
        """.trimIndent()
        val weakPost = "今天试了一个软件还行"
        val strongScoreOut = SolSuperToolkitEngine.execute("creator_score", strongPost, "xiaohongshu")
        val weakScoreOut = SolSuperToolkitEngine.execute("creator_score", weakPost, "xiaohongshu")
        val scoreRe = Regex("""(\d+)/100""")
        val strongScore = scoreRe.find(strongScoreOut)!!.groupValues[1].toInt()
        val weakScore = scoreRe.find(weakScoreOut)!!.groupValues[1].toInt()
        assertTrue("Expected strong post ($strongScore) >> weak post ($weakScore)", strongScore >= 80 && strongScore > weakScore + 25)
        assertTrue(weakScoreOut.contains("Improvements:"))
        val opsList = SolSuperToolkitEngine.execute("list_ops", "")
        assertTrue(opsList.contains("json_query"))
        assertTrue(opsList.contains("sql_format"))
        assertTrue(opsList.contains("markdown_table"))
        assertTrue(opsList.contains("chinese_num"))
        assertTrue(opsList.contains("id_card_check"))
        assertTrue(opsList.contains("password_gen"))
        assertTrue(opsList.contains("timestamp_convert"))
        assertTrue(opsList.contains("slugify"))
        assertTrue(opsList.contains("text_dedup_sort"))
    }

    @Test
    fun toolkitEightUpgradedAndNewPureJvmOpsWorkAccurately() {
        // 1. sql_format
        val rawSql = "select u.id, u.name, count(*) as cnt from users u left join orders o on u.id = o.user_id where o.status = 'select from' and o.amount between 10 and 100 group by u.id, u.name order by cnt desc limit 20;"
        val formattedSql = SolSuperToolkitEngine.execute("sql_format", rawSql)
        assertTrue(formattedSql.startsWith("SELECT\n"))
        assertTrue(formattedSql.contains("  u.id,\n  u.name,\n  COUNT(*) AS cnt"))
        assertTrue(formattedSql.contains("\nFROM users u\nLEFT JOIN orders o\n  ON u.id = o.user_id"))
        assertTrue(formattedSql.contains("\nWHERE o.status = 'select from'\n  AND o.amount BETWEEN 10 AND 100"))
        assertTrue(formattedSql.contains("\nGROUP BY u.id, u.name\nORDER BY cnt DESC\nLIMIT 20;"))

        // 2. markdown_table (pipe-delimited & CSV with column alignment)
        val pipeInput = "Name | Role | Score\nAlice | Engineer | 98\nBob | Designer | 92"
        val pipeMd = SolSuperToolkitEngine.execute("markdown_table", pipeInput, "l,l,r")
        val pipeLines = pipeMd.lines()
        assertEquals(4, pipeLines.size)
        assertTrue(pipeLines[0].contains("| Name  | Role     | Score |"))
        assertTrue(pipeLines[1].contains("| ----- | -------- | ----: |"))
        assertTrue(pipeLines[2].contains("| Alice | Engineer |    98 |"))
        assertTrue(pipeLines[3].contains("| Bob   | Designer |    92 |"))

        val csvMdTable = SolSuperToolkitEngine.execute("markdown_table", "Item,Qty,Price\nApple,3,12.5\nBanana,10,8")
        assertTrue(csvMdTable.contains("| Item   | Qty | Price |"))
        assertTrue(csvMdTable.contains("| ------ | --- | ----- |"))
        assertTrue(csvMdTable.contains("| Banana | 10  | 8     |"))

        // 3. chinese_num (exact BigDecimal RMB financial uppercase)
        assertEquals("壹万贰仟叁佰肆拾伍元陆角柒分", SolSuperToolkitEngine.execute("chinese_num", "12345.67"))
        assertEquals("零元整", SolSuperToolkitEngine.execute("chinese_num", "0"))
        assertEquals("壹万元整", SolSuperToolkitEngine.execute("chinese_num", "10000"))
        assertEquals("壹佰元零伍分", SolSuperToolkitEngine.execute("chinese_num", "100.05"))
        assertEquals("壹亿零壹元整", SolSuperToolkitEngine.execute("chinese_num", "100000001"))
        assertEquals("负捌拾捌元伍角整", SolSuperToolkitEngine.execute("chinese_num", "-88.5"))
        assertEquals("伍分", SolSuperToolkitEngine.execute("chinese_num", "0.05"))
        assertEquals("壹万贰仟叁佰肆拾伍", SolSuperToolkitEngine.execute("chinese_num", "12345", "plain"))

        // 4. id_card_check (GB 11643-1999 ISO 7064 MOD 11-2 + birth date + province)
        val validGb = SolSuperToolkitEngine.execute("id_card_check", "11010519491231002X")
        assertTrue(validGb.contains("Status: VALID (GB 11643-1999)"))
        assertTrue(validGb.contains("北京市"))
        assertTrue(validGb.contains("1949-12-31"))
        assertTrue(validGb.contains("女 (Female)"))
        assertTrue(validGb.contains("PASS"))

        val validSh = SolSuperToolkitEngine.execute("id_card_check", "310101199001011234")
        assertTrue(validSh.contains("Status: VALID (GB 11643-1999)"))
        assertTrue(validSh.contains("上海市"))
        assertTrue(validSh.contains("男 (Male)"))

        val badCheck = SolSuperToolkitEngine.execute("id_card_check", "110105194912310029")
        assertTrue(badCheck.contains("Status: INVALID"))
        assertTrue(badCheck.contains("Expected 'X'"))

        val badDate = SolSuperToolkitEngine.execute("id_card_check", "11010519990229002X")
        assertTrue(badDate.contains("Status: INVALID"))
        assertTrue(badDate.contains("Invalid calendar birth date"))

        val badProvince = SolSuperToolkitEngine.execute("id_card_check", "99010119900101123X")
        assertTrue(badProvince.contains("Status: INVALID"))
        assertTrue(badProvince.contains("Unknown province code"))

        // 5. password_gen (SecureRandom password & passphrase + Shannon entropy)
        val pwd1 = SolSuperToolkitEngine.execute("password_gen", "20")
        val pwd2 = SolSuperToolkitEngine.execute("password_gen", "20")
        assertNotEquals(pwd1, pwd2)
        assertTrue(pwd1.contains("Password:") && pwd1.contains("Entropy:") && pwd1.contains("Shannon:"))

        val phraseOut = SolSuperToolkitEngine.execute("password_gen", "passphrase", "5")
        assertTrue(phraseOut.contains("Passphrase:"))
        assertTrue(phraseOut.contains("Words: 5"))
        assertTrue(phraseOut.contains("Entropy: 40 bits"))
        assertTrue(phraseOut.contains("Shannon:"))
        val phraseVal = phraseOut.lines().first().removePrefix("Passphrase: ").trim()
        assertEquals(5, phraseVal.split('-').size)

        // 6. timestamp_convert (epoch s/ms <-> ISO-8601 + Asia/Shanghai)
        val tsMs = SolSuperToolkitEngine.execute("timestamp_convert", "1700000000000")
        assertTrue(tsMs.contains("Epoch (sec): 1700000000"))
        assertTrue(tsMs.contains("Epoch (ms):  1700000000000"))
        assertTrue(tsMs.contains("ISO-8601:    2023-11-14T22:13:20Z"))
        assertTrue(tsMs.contains("Asia/Shanghai:    2023-11-15 06:13:20"))

        val tsSh = SolSuperToolkitEngine.execute("timestamp_convert", "2023-11-15 06:13:20", "Asia/Shanghai")
        assertTrue(tsSh.contains("Epoch (sec): 1700000000"))
        assertTrue(tsSh.contains("ISO-8601:    2023-11-14T22:13:20Z"))

        // 7. slugify (Unicode/pinyin-friendly URL slug & safe filename)
        assertEquals(
            "sol-next-2026-cafe-resume-超级工具箱",
            SolSuperToolkitEngine.execute("slugify", "Sol Next 2026 — Café Résumé 超级工具箱!"),
        )
        assertEquals(
            "q4-财报-最终-版.pdf",
            SolSuperToolkitEngine.execute("slugify", "Q4 财报: 最终/版?.PDF", "filename"),
        )
        assertEquals("con_file.txt", SolSuperToolkitEngine.execute("slugify", "CON.txt", "filename"))

        // 8. text_dedup_sort (dedup, trim, frequency-count & sort)
        assertEquals(
            "apple (3)\nbanana (2)\ncherry (1)",
            SolSuperToolkitEngine.execute("text_dedup_sort", " apple \nbanana\napple\ncherry\n\napple\nbanana ", "freq"),
        )
        val freqStats = SolSuperToolkitEngine.execute("text_dedup_sort", "Go\ngo\nRust\nGO", "freq ignore_case stats")
        assertTrue(freqStats.contains("Go (3)"))
        assertTrue(freqStats.contains("Rust (1)"))
        assertTrue(freqStats.contains("Unique: 2"))

        // Bonus pure-JVM ops: json_diff, url_parse, semver_compare, luhn_check
        val jDiff = SolSuperToolkitEngine.execute("json_diff", """{"a":1,"b":2}""", """{"a":1,"b":3,"c":4}""")
        assertTrue(jDiff.contains("~ b: 2 -> 3") && jDiff.contains("+ c: 4"))
        val parsedUrl = SolSuperToolkitEngine.execute("url_parse", "https://api.sol.ai:8443/v1/search?q=hello%20world&lang=zh#top")
        assertTrue(parsedUrl.contains("Host:     api.sol.ai") && parsedUrl.contains("q = hello world") && parsedUrl.contains("Fragment: #top"))
        assertTrue(SolSuperToolkitEngine.execute("semver_compare", "v1.10.0-alpha.1", "v1.10.0").contains("<"))
        assertTrue(SolSuperToolkitEngine.execute("luhn_check", "79927398713").contains("VALID"))
        assertTrue(SolSuperToolkitEngine.execute("luhn_check", "79927398714").contains("INVALID"))
    }

    // =========================================================================
    // 4. SolPromptPatternCatalog — 32 Curated Reusable AI Prompt Patterns
    // =========================================================================

    @Test
    fun promptPatternCatalogCoversAll32PatternsCategoriesSearchAndApply() {
        val all = SolPromptPatternCatalog.allPatterns()
        assertEquals("Expected exactly 32 curated prompt patterns, got ${all.size}", 32, all.size)
        assertEquals(all.size, all.map { it.id }.distinct().size)

        val expectedCategories = listOf("日常效率", "自媒体创作", "研发编程", "深度阅读", "学习成长", "全球跨语言")
        for (cat in expectedCategories) {
            val inCat = SolPromptPatternCatalog.byCategory(cat)
            assertTrue("Category '$cat' should have >= 4 patterns, got ${inCat.size}", inCat.size >= 4)
            assertTrue(inCat.all { it.category == cat })
        }

        // Verify all 6 newly added high-impact patterns exist by exact title
        val expectedNewTitles = listOf(
            "合同与协议风险排查",
            "代码性能瓶颈与内存审计",
            "短视频分镜与爆款脚本",
            "学术论文精读与方法拆解",
            "面试模拟与简历亮点提炼",
            "商业竞品深度对标分析",
        )
        for (title in expectedNewTitles) {
            val found = SolPromptPatternCatalog.findById(title)
            assertNotNull("Expected pattern with title '$title'", found)
            assertTrue(found!!.template.contains("{{INPUT}}"))
        }

        assertTrue(SolPromptPatternCatalog.search("爆款").any { it.id == "viral_title_hooks" })
        assertTrue(SolPromptPatternCatalog.search("PR").any { it.id == "pr_code_review" })
        assertTrue(SolPromptPatternCatalog.search("论文").any { it.id == "paper_deep_read" })
        assertTrue(SolPromptPatternCatalog.search("雅思").any { it.id == "native_english_rewrite" })
        assertTrue(SolPromptPatternCatalog.search("内存审计").any { it.id == "code_perf_memory_audit" })
        assertTrue(SolPromptPatternCatalog.search("简历").any { it.id == "interview_mock_resume_polish" })

        val applied = SolPromptPatternCatalog.applyPattern("pr_code_review", "fun sum(a: Int, b: Int) = a + b")
        assertTrue(applied.contains("fun sum(a: Int, b: Int) = a + b"))
        assertFalse(applied.contains("{{INPUT}}"))
        assertTrue(applied.contains("P0/P1"))
    }

    // =========================================================================
    // 5. SolDesktopE2eeCrypto — AES-256-GCM & solbridge://v1 URI
    // =========================================================================

    @Test
    fun desktopE2eeCryptoRoundtripTamperRejectionAndPairingUriWorkSecurely() {
        val key = SolDesktopE2eeCrypto.generateKeyBase64Url()
        val plaintext = """{"cli":"${DesktopCliKind.CLAUDE_CODE.id}","prompt":"运行全部单元测试并修复边界问题 🚀"}"""

        val env1 = SolDesktopE2eeCrypto.encrypt(plaintext, key)
        val env2 = SolDesktopE2eeCrypto.encrypt(plaintext, key)
        assertNotEquals("Fresh random 12-byte IV must produce distinct ciphertexts", env1, env2)
        assertEquals(plaintext, SolDesktopE2eeCrypto.decrypt(env1, key))
        assertEquals(plaintext, SolDesktopE2eeCrypto.decrypt(env2, key))

        // Tamper rejection (ciphertext bit flip + wrong key)
        val parts = env1.split('.')
        assertEquals(2, parts.size)
        val ctChars = parts[1].toCharArray()
        val flipIdx = ctChars.size / 2
        ctChars[flipIdx] = if (ctChars[flipIdx] == 'A') 'B' else 'A'
        val tamperedEnv = "${parts[0]}.${String(ctChars)}"
        assertTrue(runCatching { SolDesktopE2eeCrypto.decrypt(tamperedEnv, key) }.isFailure)

        val wrongKey = SolDesktopE2eeCrypto.generateKeyBase64Url()
        assertTrue(runCatching { SolDesktopE2eeCrypto.decrypt(env1, wrongKey) }.isFailure)

        // solbridge://v1 URI build & parse roundtrip
        val profile = SolDesktopE2eeCrypto.PairingProfile(
            machineId = "pc_room9500",
            machineName = "MacBook Pro 研发机",
            relayUrl = "https://relay.solnext.ai",
            lanUrl = "http://192.168.1.88:9527",
            roomId = "room95001234",
            keyBase64Url = key,
            defaultWorkspace = "/Users/dev/sol-next",
        )
        val uri = SolDesktopE2eeCrypto.buildPairingUri(profile)
        assertTrue(uri.startsWith("solbridge://v1?"))
        val parsed = SolDesktopE2eeCrypto.parsePairingUri(uri)
        assertNotNull(parsed)
        assertEquals(profile.roomId, parsed!!.roomId)
        assertEquals(profile.keyBase64Url, parsed.keyBase64Url)
        assertEquals(profile.machineName, parsed.machineName)
        assertEquals(profile.relayUrl, parsed.relayUrl)
        assertEquals(profile.lanUrl, parsed.lanUrl)
        assertEquals(profile.defaultWorkspace, parsed.defaultWorkspace)

        assertNull(SolDesktopE2eeCrypto.parsePairingUri("solbridge://v1?room=bad&key=short"))
        assertNull(SolDesktopE2eeCrypto.parsePairingUri("ftp://example.com/?room=room95001234&key=$key&relay=https://r.ai"))
    }

    // =========================================================================
    // 6. SolKnowledgeSkillCompiler — Write-Time Distillation, O(1) Recall & Wikilinks
    // =========================================================================

    @Test
    fun knowledgeSkillCompilerDistillsRecallsInO1ReturnsZeroTokensOnMissAndSupportsWikilinks() {
        val dir = File.createTempFile("sol_kb_v950_test_", "").apply {
            delete()
            mkdirs()
        }
        try {
            val compiler = SolKnowledgeSkillCompiler(dataDir = dir)
            val rawNote = """
                # 生产发布规范 #devops #灰度发布
                关联笔记：[[Kubernetes集群]] 与 [[金丝雀策略]]
                1. 所有生产容器镜像必须固定 SHA256 digest，严禁使用 latest 标签。
                2. 数据库变更必须保持向后兼容，禁止在流量高峰期执行锁表 DDL 操作。
                3. 发布前必须通过 100% 单元测试并保留至少 15 分钟灰度观察窗口。
                4. 一旦 P99 延迟上涨超 30% 或 5xx 超过 0.5%，必须立即自动回滚。
                补充背景：以上条款为团队长期沉淀的线上稳定性底线规范，适用于所有核心微服务与网关组件，每次变更前均须核对。
            """.trimIndent().repeat(3)

            val (links, tags) = SolSuperToolkitEngine.extractMarkdownLinksAndTags(rawNote)
            assertTrue(links.contains("Kubernetes集群") && links.contains("金丝雀策略"))
            assertTrue(tags.contains("devops") && tags.contains("灰度发布"))

            val compiled = compiler.addAndCompileKnowledge(
                title = "生产发布规范",
                rawContent = rawNote,
                explicitTriggersCsv = links.joinToString(","),
            )
            assertTrue("Distilled rule must stay compact (<= 240 chars)", compiled.distilledRule.length <= 240)
            assertTrue("Write-time compression should exceed 40%, got ${compiled.compressionRatioPct}%", compiled.compressionRatioPct >= 40)

            // O(1) recall hit by #tag and [[wikilink]]
            val hitByTag = compiler.matchZeroOverhead("上线前帮我核对一下 devops 和 灰度发布 规则")
            assertEquals(1, hitByTag.size)
            assertEquals(compiled.id, hitByTag.first().id)

            val hitByLink = compiler.matchZeroOverhead("本次发版如何配置 金丝雀策略？")
            assertEquals(1, hitByLink.size)
            assertTrue(compiler.formatEphemeralSkillBlock("检查 生产发布规范").contains("生产发布规范"))

            // 0-token clean miss on unrelated query
            assertTrue(compiler.matchZeroOverhead("西红柿炒鸡蛋放多少糖好吃").isEmpty())
            assertEquals("", compiler.formatEphemeralSkillBlock("西红柿炒鸡蛋放多少糖好吃"))

            // Toggle disable & delete lifecycle
            compiler.toggleEnabled(compiled.id, false)
            assertTrue(compiler.matchZeroOverhead("核对 devops 灰度发布 规则").isEmpty())
            assertTrue(compiler.deleteKnowledge(compiled.id))
            assertTrue(compiler.skills.value.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // 7. SolHumanStepNarrator & SolAppPlaybookAtlas
    // =========================================================================

    @Test
    fun humanStepNarratorLeaksZeroJsonOrCoordsAndAppAtlasCovers200PlusWithZeroAsciiFalsePositives() {
        // Narrator strips JSON, coordinates, element IDs, raw tool names, and package names
        val noisyStep = """ui_click id=42 x=540 y=1280 @(540,1280) #42 elapsedMs=95 {"action":"tap","node":42} com.xingin.xhs 搜索攻略"""
        val humanized = SolHumanStepNarrator.humanize(noisyStep)
        assertFalse(humanized.headline.contains("{"))
        assertFalse(humanized.headline.contains("}"))
        assertFalse(humanized.headline.contains("x="))
        assertFalse(humanized.headline.contains("y="))
        assertFalse(humanized.headline.contains("540"))
        assertFalse(humanized.headline.contains("#42"))
        assertFalse(humanized.headline.contains("ui_click"))
        assertFalse(humanized.headline.contains("com.xingin.xhs"))
        assertTrue(humanized.headline.contains("小红书"))

        val truncatedStep = """browser_agent {"url":"https://example.com","steps":[{"op":"open"""
        val humanizedTrunc = SolHumanStepNarrator.humanize(truncatedStep)
        assertFalse(humanizedTrunc.headline.contains("{"))
        assertFalse(humanizedTrunc.headline.contains("["))
        assertFalse(humanizedTrunc.headline.contains("browser_agent"))

        // Global App Atlas >= 200 apps & exact display names
        assertTrue(
            "Expected >= 200 global apps in SolAppPlaybookAtlas, got ${SolAppPlaybookAtlas.totalCoveredAppsCount}",
            SolAppPlaybookAtlas.totalCoveredAppsCount >= 200,
        )
        assertEquals("小红书", SolAppPlaybookAtlas.resolveAppName("com.xingin.xhs"))
        assertEquals("王者荣耀", SolAppPlaybookAtlas.resolveAppName("com.tencent.tmgp.sgame"))
        assertEquals("和平精英", SolAppPlaybookAtlas.resolveAppName("com.tencent.tmgp.pubgmhd"))
        assertEquals("原神", SolAppPlaybookAtlas.resolveAppName("com.miHoYo.Yuanshen"))
        assertEquals("Spotify", SolAppPlaybookAtlas.resolveAppName("com.spotify.music"))
        assertEquals("LINE", SolAppPlaybookAtlas.resolveAppName("jp.naver.line.android"))
        assertEquals("Grab", SolAppPlaybookAtlas.resolveAppName("com.grabtaxi.passenger"))
        assertEquals("Gmail", SolAppPlaybookAtlas.resolveAppName("com.google.android.gm"))

        // Zero ASCII substring false positives ("ins" in "install", "dc" in "podcast", "tg" in "outgrow")
        val installHits = SolAppPlaybookAtlas.match("please install the latest firmware update")
        assertTrue("ASCII 'ins' inside 'install' must NOT match Instagram: $installHits", installHits.none { it.id == "instagram" })
        assertTrue("Generic install prompt should match no app: $installHits", installHits.isEmpty())

        val podcastHits = SolAppPlaybookAtlas.match("listen to a podcast about physics")
        assertTrue("ASCII 'dc' inside 'podcast' must NOT match Discord: $podcastHits", podcastHits.none { it.id == "discord" })

        val outgrowHits = SolAppPlaybookAtlas.match("children outgrow shoes quickly")
        assertTrue("ASCII 'tg' inside 'outgrow' must NOT match Telegram: $outgrowHits", outgrowHits.none { it.id == "telegram" })

        // Positive word-boundary match for standalone "ins"
        val realInsHits = SolAppPlaybookAtlas.match("open ins and check saved posts")
        assertTrue("Standalone 'ins' should match Instagram", realInsHits.any { it.id == "instagram" })
    }
}
