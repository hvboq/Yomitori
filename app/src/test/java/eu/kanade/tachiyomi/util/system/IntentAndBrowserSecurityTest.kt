package eu.kanade.tachiyomi.util.system

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionStoreRestorer
import eu.kanade.tachiyomi.data.export.LibraryExporter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import mihon.data.extension.model.NetworkExtensionStore
import mihon.data.extension.model.NetworkLegacyExtensionRepo
import mihon.data.extension.model.sanitizeExtensionContactUrl
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.data.Extension_storeQueries
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class IntentAndBrowserSecurityTest {

    @Test
    fun `web link share validation accepts http and https with host and rejects unsafe schemes`() {
        val context = mockk<Context>(relaxed = true)

        for (valid in listOf(
            "https://example.invalid/manga/1",
            "http://192.168.1.5:8080/chapter",
            "HTTPS://EXAMPLE.INVALID/path?a=1#top",
        )) {
            isSafeWebShareUrl(valid) shouldBe true
        }

        for (invalid in listOf(
            "content://app.yomitori.yakuyomi.provider/int_files/secret.txt",
            "file:///data/user/0/app.yomitori.yakuyomi/shared_prefs/prefs.xml",
            "javascript:alert(1)",
            "intent://scan/#Intent;scheme=zxing;end",
            "tel:+1234567890",
            "http://",
            "https://",
            "   ",
            "https://example.invalid/\nheader-inject",
        )) {
            isSafeWebShareUrl(invalid) shouldBe false
            invalid.toWebLinkShareIntent(context) shouldBe null
        }
    }

    @Test
    fun `openInBrowser blocks non-http schemes and blank hosts without calling startActivity`() {
        val context = mockk<Context>(relaxed = true)

        isSafeBrowserSchemeAndHost("https", "example.invalid") shouldBe true
        isSafeBrowserSchemeAndHost("HTTP", "192.168.1.5") shouldBe true
        isSafeBrowserSchemeAndHost("https", "") shouldBe false
        isSafeBrowserSchemeAndHost("https", null) shouldBe false
        isSafeBrowserSchemeAndHost("javascript", "example.invalid") shouldBe false

        val unsafeUris = listOf(
            mockUri("javascript", null),
            mockUri("tel", null),
            mockUri("file", ""),
            mockUri("content", "app.yomitori.yakuyomi.provider"),
            mockUri("mihon", "extension-store"),
            mockUri("tachiyomi", "add-repo"),
            mockUri("http", ""),
            mockUri(null, "example.invalid"),
        )
        for (uri in unsafeUris) {
            context.openInBrowser(uri, forceDefaultBrowser = false)
        }
        context.openInBrowser("   ", forceDefaultBrowser = false)
        context.openInBrowser("https://example.invalid/\r\n", forceDefaultBrowser = false)

        verify(exactly = 0) { context.startActivity(any()) }
    }

    @Test
    fun `createFileInCacheDir writes inside internal cache shared_logs and rejects traversal names`() {
        temporary { root ->
            val internalCache = File(root, "internal-cache").apply { mkdirs() }
            val externalCache = File(root, "external-cache").apply { mkdirs() }
            val context = mockk<Context>(relaxed = true) {
                every { cacheDir } returns internalCache
                every { externalCacheDir } returns externalCache
            }

            val created = context.createFileInCacheDir("mihon_crash_logs.txt")
            created.parentFile shouldBe File(internalCache, "shared_logs")
            created.exists() shouldBe true
            externalCache.listFiles().orEmpty().size shouldBe 0

            created.writeText("old-content")
            val recreated = context.createFileInCacheDir("mihon_crash_logs.txt")
            recreated.readText() shouldBe ""

            for (badName in listOf("", "   ", ".", "..", "../escape.txt", "sub/log.txt", "sub\\log.txt", "a\u0000b")) {
                shouldThrow<IllegalArgumentException> {
                    context.createFileInCacheDir(badName)
                }
            }
        }
    }

    @Test
    fun `extension store models and restorer sanitize non-http contact URLs and preserve valid URLs`() = runTest {
        sanitizeExtensionContactUrl("https://backup-fixture.invalid") shouldBe "https://backup-fixture.invalid"
        sanitizeExtensionContactUrl("https://backup-fixture.invalid/community") shouldBe
            "https://backup-fixture.invalid/community"
        sanitizeExtensionContactUrl("http://example.invalid/page") shouldBe "http://example.invalid/page"

        for (bad in listOf(
            "javascript:alert(1)",
            "intent://evil/#Intent;end",
            "file:///etc/passwd",
            "content://app.yomitori.yakuyomi.provider/int_files/x",
            "tel:12345",
            "https://user:pass@evil.invalid",
            "https://example.invalid/\n",
            "   ",
            null,
        )) {
            sanitizeExtensionContactUrl(bad) shouldBe null
        }

        val networkStore = NetworkExtensionStore(
            name = "Sample",
            badgeLabel = "Sample",
            signingKey = "a".repeat(64),
            contact = NetworkExtensionStore.Contact(
                website = "javascript:alert(1)",
                discord = "intent://evil/#Intent;end",
            ),
            extensionList = null,
            extensionListUrl = null,
        ).toExtensionStore("https://store.invalid/index.json")
        networkStore.contact.website shouldBe ""
        networkStore.contact.discord shouldBe null

        val legacyStore = NetworkLegacyExtensionRepo(
            indexV2 = null,
            meta = NetworkLegacyExtensionRepo.Meta(
                name = "Legacy",
                shortName = "Leg",
                website = "file:///data/user/0/pkg/files/secret",
                signingKeyFingerprint = "b".repeat(64),
            ),
        ).toExtensionStore("https://legacy.invalid/repo.json")
        legacyStore.contact.website shouldBe ""
        legacyStore.contact.discord shouldBe null

        val queries = mockk<Extension_storeQueries>(relaxed = true)
        val database = mockk<Database> {
            every { extension_storeQueries } returns queries
        }
        val restorer = ExtensionStoreRestorer(database)

        restorer(
            BackupExtensionStore(
                indexUrl = "https://backup-fixture.invalid/index.json",
                name = "Fixture",
                badgeLabel = "Fix",
                signingKey = "c".repeat(64),
                contactWebsite = "javascript:alert(1)",
                contactDiscord = "content://app.yomitori.yakuyomi.provider/int_files/a",
                isLegacy = false,
                extensionListUrl = "https://backup-fixture.invalid/extensions.json",
            ),
        )
        coVerify(exactly = 1) {
            queries.upsertUntrustedFromBackup(
                indexUrl = "https://backup-fixture.invalid/index.json",
                name = "Fixture",
                badgeLabel = "Fix",
                signingKey = "c".repeat(64),
                contactWebsite = "",
                contactDiscord = null,
                isLegacy = false,
                extensionListUrl = "https://backup-fixture.invalid/extensions.json",
            )
        }

        shouldThrow<IllegalArgumentException> {
            restorer(
                BackupExtensionStore(
                    indexUrl = "http://insecure.invalid/index.json",
                    name = "Insecure",
                    badgeLabel = null,
                    signingKey = "d".repeat(64),
                    contactWebsite = "https://backup-fixture.invalid",
                    contactDiscord = null,
                    isLegacy = false,
                    extensionListUrl = null,
                ),
            )
        }
    }

    @Test
    fun `LibraryExporter neutralizes CSV formula payloads and writes in truncating wt mode`() = runTest {
        LibraryExporter.escapeCsvCell("=1+1") shouldBe "'=1+1"
        LibraryExporter.escapeCsvCell("+cmd|' /C calc'!A0") shouldBe "'+cmd|' /C calc'!A0"
        LibraryExporter.escapeCsvCell("-2+3") shouldBe "'-2+3"
        LibraryExporter.escapeCsvCell("@SUM(A1:A2)") shouldBe "'@SUM(A1:A2)"
        LibraryExporter.escapeCsvCell("   =1+1") shouldBe "'   =1+1"
        LibraryExporter.escapeCsvCell("\t=HYPERLINK(\"http://evil\",\"click\")") shouldBe
            "\"'\t=HYPERLINK(\"\"http://evil\"\",\"\"click\"\")\""
        LibraryExporter.escapeCsvCell("\r=1+1") shouldBe "\"'\r=1+1\""
        LibraryExporter.escapeCsvCell("\tplain") shouldBe "'\tplain"
        LibraryExporter.escapeCsvCell("One Piece") shouldBe "One Piece"
        LibraryExporter.escapeCsvCell("Title, \"Quoted\"") shouldBe "\"Title, \"\"Quoted\"\"\""
        LibraryExporter.escapeCsvCell("   ") shouldBe ""
        LibraryExporter.escapeCsvCell(null) shouldBe ""

        val favorites = listOf(
            Manga.create().copy(title = "=IMPORTXML(\"https://evil\")", author = "Normal Author", artist = "+Artist"),
            Manga.create().copy(title = "Regular Manga", author = "-Author", artist = "@Artist"),
        )
        val options = LibraryExporter.ExportOptions(
            includeTitle = true,
            includeAuthor = true,
            includeArtist = true,
        )

        val uri = mockk<Uri>()
        val output = ByteArrayOutputStream()
        val resolver = mockk<ContentResolver> {
            every { openOutputStream(uri, "wt") } returns output
        }
        val context = mockk<Context> {
            every { contentResolver } returns resolver
        }

        var completed = 0
        LibraryExporter.exportToCsv(context, uri, favorites, options) { completed++ }
        completed shouldBe 1
        verify(exactly = 1) { resolver.openOutputStream(uri, "wt") }
        output.toString(Charsets.UTF_8.name()) shouldBe
            "\"'=IMPORTXML(\"\"https://evil\"\")\",Normal Author,'+Artist\r\nRegular Manga,'-Author,'@Artist"

        val nullResolver = mockk<ContentResolver> {
            every { openOutputStream(uri, "wt") } returns null
        }
        val nullContext = mockk<Context> {
            every { contentResolver } returns nullResolver
        }
        var completedOnNull = 0
        LibraryExporter.exportToCsv(nullContext, uri, favorites, options) { completedOnNull++ }
        completedOnNull shouldBe 0
    }

    private fun mockUri(scheme: String?, host: String?): Uri = mockk {
        every { this@mockk.scheme } returns scheme
        every { this@mockk.host } returns host
    }

    private fun temporary(block: (File) -> Unit) {
        val root = Files.createTempDirectory("intent-browser-security-").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
