package mihon.manga

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.imageLoader
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.ui.manga.MangaCoverViewModel
import eu.kanade.tachiyomi.util.storage.getUriCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CoverExportFeedbackTest {
    @Test
    fun savingAnUndecodableCoverReportsFailure() = withCover { model, context ->
        assertEquals(
            context.stringResource(MR.strings.error_saving_cover),
            feedback(model) { model.saveCover(context) },
        )
    }

    @Test
    fun sharingBeforeTheMangaLoadsReportsFailure() = withCover(ready = false) { model, context ->
        assertEquals(
            context.stringResource(MR.strings.error_sharing_cover),
            feedback(model) { model.shareCover(context) },
        )
        assertNull(context.launched)
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun anErrorPlaceholderCannotBeSharedAsTheCover() = withCover { model, context ->
        val original = context.imageLoader
        val placeholder = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImage()
        val loader = ImageLoader.Builder(context).memoryCache(null).diskCache(null).error(placeholder).build()
        try {
            SingletonImageLoader.setUnsafe(loader)
            val result = loader.execute(ImageRequest.Builder(context).data(model.state.value).build())
            assertTrue(result is ErrorResult && result.image === placeholder)
            val message = feedback(model) { model.shareCover(context) }
            assertNull("An error drawable must not reach the share chooser", context.launched)
            assertEquals(context.stringResource(MR.strings.error_sharing_cover), message)
        } finally {
            SingletonImageLoader.setUnsafe(original)
            loader.shutdown()
        }
    }

    @Test
    fun cancelledShareDoesNotShowAnError() = withCover { model, context ->
        val cover = File(context.cacheDir, "broken.png")
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            cover.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        context.cancelLaunch = true
        assertNull(feedback(model) { model.shareCover(context) })
        assertEquals(Intent.ACTION_CHOOSER, context.launched?.action)
    }

    private suspend fun feedback(model: MangaCoverViewModel, action: () -> Unit): String? {
        withContext(Dispatchers.Main) { action() }
        return withTimeout(10_000) {
            val host = model.snackbarHostState
            while (host.currentSnackbarData == null &&
                model.viewModelScope.coroutineContext.job.children.any { it.isActive }
            ) {
                delay(20)
            }
            host.currentSnackbarData?.visuals?.message
        }
    }

    private class ExportContext(base: Context, private val root: File) : ContextWrapper(base) {
        var launched: Intent? = null
        var cancelLaunch = false
        override fun getCacheDir() = root
        override fun startActivity(intent: Intent) {
            launched = intent
            if (cancelLaunch) throw CancellationException("Fixture share cancelled")
        }
    }

    private fun withCover(
        ready: Boolean = true,
        block: suspend (MangaCoverViewModel, ExportContext) -> Unit,
    ) = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit")
        val root = Files.createTempDirectory(target.cacheDir.toPath(), "cover-export-").toFile()
        try {
            root.getUriCompat(target)
            val file = File(root, "broken.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val manga = Manga.create().copy(
                id = UUID.randomUUID().mostSignificantBits or Long.MIN_VALUE,
                source = LocalSource.ID,
                title = root.name,
                thumbnailUrl = Uri.fromFile(file).toString(),
            )
            val repository = object : MangaRepository by Injekt.get<MangaRepository>() {
                override suspend fun getMangaByIdAsFlow(id: Long) = if (ready) flowOf(manga) else emptyFlow()
            }
            val context = ExportContext(target, root)
            val model = MangaCoverViewModel(manga.id, GetManga(repository), ImageSaver(context))
            try {
                model.viewModelScope.coroutineContext.job.children.toList().joinAll()
                assertEquals(if (ready) manga else null, model.state.value)
                block(model, context)
            } finally {
                model.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        } finally {
            check(root.deleteRecursively())
        }
    }
}
