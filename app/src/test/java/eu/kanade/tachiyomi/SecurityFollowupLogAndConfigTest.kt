package eu.kanade.tachiyomi

import eu.kanade.tachiyomi.crash.TraceLog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class SecurityFollowupLogAndConfigTest {

    @Test
    fun `TraceLog redactSecrets redacts provider tokens auth headers and sensitive query params`() {
        val tokens = listOf(
            "sk-synthetic0123456789abcdef",
            "sk-ant-synthetic0123456789",
            "AIzaSySynthetic0123456789abcdefghijk",
            "gsk_synthetic0123456789abcdef",
            "xai-synthetic0123456789abcdef",
            "hf_synthetic0123456789abcdef",
            "ghp_synthetic0123456789abcdef",
            "github_pat_synthetic_0123456789abcdef",
        )
        for (token in tokens) {
            val redacted = TraceLog.redactSecrets("key=$token done")
            assertEquals("key=<key-redacted> done", redacted, "Token should be redacted: $token")
            assertFalse(redacted.contains(token))
        }

        assertEquals(
            "Authorization: Bearer <key-redacted> ok",
            TraceLog.redactSecrets("Authorization: Bearer syntheticBearerToken123 ok"),
        )
        assertEquals(
            "Proxy-Authorization: Basic <key-redacted> ok",
            TraceLog.redactSecrets("Proxy-Authorization: Basic c3ludGhldGljOnBhc3M= ok"),
        )
        assertEquals(
            "https://api.example.invalid/v1?apiKey=<key-redacted>&token=<key-redacted>&" +
                "access_token=<key-redacted>&page=4",
            TraceLog.redactSecrets(
                "https://api.example.invalid/v1?apiKey=synthKey1&token=synthTok2&" +
                    "access_token=synthAcc3&page=4",
            ),
        )

        // Idempotent when applied repeatedly.
        val sample = "Authorization: Bearer syntheticToken123 https://api.example.invalid/v1?apiKey=abc123"
        val once = TraceLog.redactSecrets(sample)
        assertEquals(once, TraceLog.redactSecrets(once))

        // Ordinary diagnostic lines are preserved verbatim.
        val ordinary = "+   1234ms [worker-1] jH=42/256M nH=18M sysAvail=1024M low=false | engine: ocr done"
        assertEquals(ordinary, TraceLog.redactSecrets(ordinary))
    }

    @Test
    fun `TraceLog redactSecrets handles 100 KB input in linear time`() {
        val chunk = "Authorization:   Proxy-Authorization:   ?apiKey=  sk-short  " +
            "normal-log-segment-0123456789 "
        val input = buildString(110_000) {
            while (length < 100_000) {
                append(chunk)
            }
            append(" Authorization: Bearer syntheticTailSecret999 ")
            append("https://api.example.invalid/v1?token=tailToken888 ")
            append("gsk_synthetic0123456789abcdef")
        }
        assertTrue(input.length >= 100_000)

        val startNs = System.nanoTime()
        val redacted = TraceLog.redactSecrets(input)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue(elapsedMs < 2_000L, "Expected linear redaction under 2000ms, took ${elapsedMs}ms")
        assertFalse(redacted.contains("syntheticTailSecret999"))
        assertFalse(redacted.contains("tailToken888"))
        assertFalse(redacted.contains("gsk_synthetic0123456789abcdef"))
        assertTrue(redacted.contains("Authorization: Bearer <key-redacted>"))
        assertTrue(redacted.contains("?token=<key-redacted>"))
    }

    @Test
    fun `network security config enforces HTTPS for required cloud and Hitomi domains`() {
        val configFile = findYakuyomiFile("app/src/main/res/xml/network_security_config.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(configFile)
        val domainConfigs = doc.getElementsByTagName("domain-config")
        val httpsOnlyDomains = mutableSetOf<String>()

        for (i in 0 until domainConfigs.length) {
            val config = domainConfigs.item(i) as Element
            if (config.getAttribute("cleartextTrafficPermitted") == "false") {
                val domains = config.getElementsByTagName("domain")
                for (j in 0 until domains.length) {
                    val domain = domains.item(j) as Element
                    if (domain.getAttribute("includeSubdomains") == "true") {
                        httpsOnlyDomains.add(domain.textContent.trim())
                    }
                }
            }
        }

        for (expected in listOf(
            "groq.com",
            "aliyuncs.com",
            "hitomi.la",
            "gold-usergeneratedcontent.net",
        )) {
            assertTrue(
                expected in httpsOnlyDomains,
                "Expected $expected inside cleartextTrafficPermitted=\"false\" domain-config",
            )
        }
    }

    @Test
    fun `CI workflow declares least privilege contents read permissions`() {
        val ciFile = findYakuyomiFile(".github/workflows/ci.yml")
        val content = ciFile.readText()
        val topLevelPermissions = Regex("""(?m)^permissions:\r?\n[ \t]+contents:[ \t]*read\b""")
        assertTrue(
            topLevelPermissions.containsMatchIn(content),
            "Expected top-level permissions: contents: read in ${ciFile.path}",
        )
    }

    private fun findYakuyomiFile(relativePath: String): File {
        val cwd = File(System.getProperty("user.dir")).canonicalFile
        return generateSequence(cwd) { it.parentFile }
            .flatMap { dir -> sequenceOf(File(dir, relativePath), File(dir, "Yakuyomi/$relativePath")) }
            .first { it.isFile }
    }
}
