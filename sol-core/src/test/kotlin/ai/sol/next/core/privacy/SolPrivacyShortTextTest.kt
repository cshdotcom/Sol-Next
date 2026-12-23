// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.privacy

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SolPrivacyShortTextTest {
    private fun compare(text: String) {
        for (phones in listOf(false, true)) {
            val expected = SolPrivacyRedactor.applyRules(text, phones)
            assertEquals(expected, SolPrivacyRedactor.redact(text, phones))
        }
    }

    @Test fun shortCredentialsGroupedNumbersAndTokensStillMatch() {
        for (text in listOf(
            "验证码1234", "OTP 3456", "1234是校验码", "密码：abc", "pin=abc", "secret:'abc'",
            "136 1111 2222", "4111 1111 1111 1111", "Basic " + "A".repeat(12),
            "sk-" + "z".repeat(16), "token:\u200babc",
        )) {
            compare(text)
            assertNotEquals(text, SolPrivacyRedactor.redactStrict(text))
        }
    }

    @Test fun plainLabelsAndUnicodeBoundariesMatchTheCompleteRuleSet() {
        for (text in listOf("", "确定", "领取任务", "条目123A", "确认码1 2 3 4", "ΟΤΡ １２３４",
            "我的任务\u200f", "🌐 Go", "A".repeat(14), "A".repeat(15), "验证码٣٤٥٦")) compare(text)
        val random = Random(77031)
        val alphabet = "验证码动态密码密钥校验码确认卡号是您的手机口令安全级领取任务Go OTPcvpin1234567890"
        repeat(4_096) { i ->
            val source = if (i % 4 == 0) alphabet + ":：=/-_\n@!１２" else alphabet
            compare(buildString { repeat(random.nextInt(19)) { append(source.random(random)) } })
        }
    }
}
