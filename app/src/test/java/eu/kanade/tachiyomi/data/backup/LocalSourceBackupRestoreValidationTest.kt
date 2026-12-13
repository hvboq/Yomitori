package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.source.local.LocalSource

class LocalSourceBackupRestoreValidationTest {

    @Test
    fun `validateLocalBackupManga rejects invalid local manga chapter and history paths`() {
        val invalidEntries = listOf(
            BackupManga(source = LocalSource.ID, url = "..", title = "Bad Manga"),
            BackupManga(source = LocalSource.ID, url = "dir/sub", title = "Nested Manga"),
            BackupManga(source = LocalSource.ID, url = ".hidden", title = "Hidden Manga"),
            BackupManga(
                source = LocalSource.ID,
                url = "Sample Book",
                chapters = listOf(BackupChapter(url = "../outside/ch1.cbz", name = "Ch 1")),
            ),
            BackupManga(
                source = LocalSource.ID,
                url = "Sample Book",
                chapters = listOf(BackupChapter(url = "Sample Book/sub/ch1.cbz", name = "Ch 1")),
            ),
            BackupManga(
                source = LocalSource.ID,
                url = "Sample Book",
                chapters = listOf(BackupChapter(url = "Sample Book/.yakuyomi", name = "Ch 1")),
            ),
            BackupManga(
                source = LocalSource.ID,
                url = "Sample Book",
                chapters = listOf(BackupChapter(url = "Other Book/ch1.cbz", name = "Ch 1")),
            ),
            BackupManga(
                source = LocalSource.ID,
                url = "Sample Book",
                history = listOf(BackupHistory(url = "Other Book/ch1.cbz", lastRead = 1000L)),
            ),
        )

        invalidEntries.forEach { bad ->
            shouldThrow<IllegalArgumentException> {
                MangaRestorer.validateLocalBackupManga(bad)
            }
        }
    }

    @Test
    fun `validateLocalBackupManga allows valid local titles and ignores non-local sources`() {
        MangaRestorer.validateLocalBackupManga(
            BackupManga(
                source = LocalSource.ID,
                url = "Dr. Stone",
                title = "Display Title From ComicInfo",
                chapters = listOf(
                    BackupChapter(url = "Dr. Stone/Vol. 1 Ch. 01.cbz", name = "Ch 1"),
                    BackupChapter(url = "Dr. Stone/Chapter 2", name = "Ch 2"),
                ),
                history = listOf(BackupHistory(url = "Dr. Stone/Vol. 1 Ch. 01.cbz", lastRead = 2000L)),
            ),
        )
        MangaRestorer.validateLocalBackupManga(
            BackupManga(
                source = 42L,
                url = "https://example.invalid/series/a/b?id=1",
                title = "HTTP Series",
                chapters = listOf(BackupChapter(url = "/series/a/b/../chapter/1", name = "Ch 1")),
                history = listOf(BackupHistory(url = "/series/a/b/../chapter/1", lastRead = 3000L)),
            ),
        )
    }

    @Test
    fun `normalizeRestoredThumbnailUrl clears local thumbnails and rejects non-http schemes for remote sources`() {
        listOf(
            null,
            "",
            "/storage/emulated/0/cover.jpg",
            "file:///storage/emulated/0/cover.jpg",
            "content://com.android.externalstorage.documents/document/primary%3Acover.jpg",
            "https://cdn.example.invalid/cover.jpg",
        ).forEach { raw ->
            MangaRestorer.normalizeRestoredThumbnailUrl(LocalSource.ID, raw).shouldBeNull()
        }

        MangaRestorer.normalizeRestoredThumbnailUrl(42L, "https://cdn.example.invalid/cover.jpg") shouldBe
            "https://cdn.example.invalid/cover.jpg"
        MangaRestorer.normalizeRestoredThumbnailUrl(42L, "  HTTP://example.invalid:8080/a.png?v=1  ") shouldBe
            "HTTP://example.invalid:8080/a.png?v=1"

        listOf(
            null,
            "",
            "   ",
            "/data/user/0/app/cover.png",
            "file:///data/user/0/app/cover.png",
            "file:/etc/hosts",
            "content://com.android.externalstorage.documents/document/primary%3Asecret.jpg",
            "Custom-source-cover",
            "javascript:alert(1)",
            "data:image/png;base64,AAAA",
            "http://",
            "https:///path-only",
            "https://\\local-path",
            "https://cdn.example.invalid/bad\nline",
        ).forEach { rejected ->
            MangaRestorer.normalizeRestoredThumbnailUrl(42L, rejected).shouldBeNull()
        }
    }
}
