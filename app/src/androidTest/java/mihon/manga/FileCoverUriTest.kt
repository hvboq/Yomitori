package mihon.manga

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.getBitmapOrNull
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.source.local.LocalSource
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class FileCoverUriTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = Files.createTempDirectory(context.cacheDir.toPath(), "cover-uri-").toFile()
    private val manga = Manga.create().copy(
        id = UUID.randomUUID().mostSignificantBits or Long.MIN_VALUE,
        source = LocalSource.ID,
    )

    @After
    fun cleanup() = check(root.deleteRecursively())

    @Test
    fun encodedUriSelectsOriginalWhenSerializedNameAlsoExists() {
        val original = png("책/표지 %20+?#.png", Color.GREEN)
        val uri = Uri.fromFile(original)
        val other = File(checkNotNull(uri.encodedPath))
        assertNotEquals(original, other)
        png(other.relativeTo(root).path, Color.BLUE)
        assertGreen(uri.toString())
    }

    @Test
    fun uriWithLiteralPlusFindsExistingCover() {
        val original = png("새 표지+1.png", Color.GREEN)
        png("새 표지 1.png", Color.BLUE)
        assertGreen(Uri.fromFile(original).toString().replace("%2B", "+"))
    }

    @Test
    fun absolutePathPreservesLiteralEscapesAndDelimiters() {
        val original = png("표지%20+?#.png", Color.GREEN)
        png("표지 +?#.png", Color.BLUE)
        assertGreen(original.absolutePath)
    }

    @Test
    fun providerUriOpensEscapedCover() {
        assertGreen(png("표지 %20+?#.png", Color.GREEN).getUriCompat(context).toString())
    }

    @Test
    fun fileUriWithRemoteAuthorityCannotSelectLocalFile() {
        val local = png("local.png", Color.GREEN)
        val uri = Uri.fromFile(local).buildUpon().authority("example.invalid").build()
        assertTrue(load(manga.copy(thumbnailUrl = uri.toString())) is ErrorResult)
    }

    @Test
    fun nonLocalSourceCannotOpenLocalCoverUris() {
        val local = png("remote-blocked.png", Color.GREEN)
        val remoteManga = manga.copy(source = 12345L)
        val forbiddenUrls = listOf(
            local.absolutePath,
            Uri.fromFile(local).toString(),
            local.getUriCompat(context).toString(),
        )
        for (url in forbiddenUrls) {
            val item = remoteManga.copy(thumbnailUrl = url)
            assertTrue("Non-local Manga must reject $url", load(item) is ErrorResult)
            assertTrue("Non-local MangaCover must reject $url", load(item.asMangaCover()) is ErrorResult)
        }
    }

    private fun assertGreen(url: String) {
        val item = manga.copy(thumbnailUrl = url)
        for (data in listOf(item, item.asMangaCover())) {
            val result = load(data)
            if (result is ErrorResult) {
                throw AssertionError(
                    "Could not open cover for ${data.javaClass.simpleName}",
                    result.throwable,
                )
            }
            val bitmap = checkNotNull((result as SuccessResult).image.asDrawable(context.resources).getBitmapOrNull())
            assertEquals("Wrong cover for ${data.javaClass.simpleName}", Color.GREEN, bitmap.getPixel(0, 0))
        }
    }

    private fun load(data: Any) = runBlocking {
        context.imageLoader.execute(
            ImageRequest.Builder(context).data(data).size(Size.ORIGINAL)
                .allowHardware(false).memoryCachePolicy(CachePolicy.DISABLED).build(),
        )
    }

    private fun png(name: String, color: Int): File {
        val file = File(root, name)
        file.parentFile?.mkdirs()
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        return file
    }
}
