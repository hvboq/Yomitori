package tachiyomi.core.common.util.system

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import androidx.annotation.ColorInt
import androidx.core.graphics.alpha
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.blue
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.get
import androidx.core.graphics.green
import androidx.core.graphics.red
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.system.GLUtil
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import okio.ByteString
import okio.HashingSink
import okio.Sink
import okio.blackholeSink
import okio.buffer
import okio.sink
import tachiyomi.core.common.storage.sha256
import tachiyomi.decoder.Format
import tachiyomi.decoder.ImageDecoder
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object ImageUtil {

    fun isImage(name: String?, openStream: (() -> InputStream)? = null): Boolean {
        if (name == null) return false

        val extension = name.substringAfterLast('.', "").lowercase()
        return extension == "jpeg" || extension == "heic" || ImageType.entries.any { it.extension == extension } ||
            openStream?.let { findImageType(it) } != null
    }

    fun findImageType(openStream: () -> InputStream): ImageType? {
        return openStream().use { findImageType(it) }
    }

    fun findImageType(stream: InputStream): ImageType? = try {
        readImageType(stream)
    } catch (e: Exception) {
        null
    }

    /** Retains I/O failures for callers deciding whether a chapter is complete. */
    fun readImageType(stream: InputStream): ImageType? = when (getImageType(stream)?.format) {
        Format.Avif -> ImageType.AVIF
        Format.Gif -> ImageType.GIF
        Format.Heif -> ImageType.HEIF
        Format.Jpeg -> ImageType.JPEG
        Format.Jxl -> ImageType.JXL
        Format.Png -> ImageType.PNG
        Format.Webp -> ImageType.WEBP
        else -> null
    }

    fun getExtensionFromMimeType(mime: String?, openStream: () -> InputStream): String {
        val type = mime?.let { ImageType.entries.find { it.mime == mime } } ?: findImageType(openStream)
        return type?.extension ?: "jpg"
    }

    fun isAnimatedAndSupported(source: BufferedSource): Boolean {
        return try {
            val type = getImageType(source.peek().inputStream()) ?: return false
            // https://coil-kt.github.io/coil/getting_started/#supported-image-formats
            when (type.format) {
                Format.Gif -> true
                // Animated WebP on Android 9+
                Format.Webp -> type.isAnimated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                // Animated Heif on Android 11+
                Format.Heif -> type.isAnimated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                else -> false
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun getImageType(stream: InputStream): tachiyomi.decoder.ImageType? {
        val bytes = ByteArray(32)

        val rewind = stream.markSupported()
        if (rewind) stream.mark(bytes.size)
        var length = 0
        try {
            while (length < bytes.size) {
                val count = stream.read(bytes, length, bytes.size - length)
                if (count <= 0) break
                length += count
            }
        } finally {
            if (rewind) stream.reset()
        }

        return if (length == 0) null else ImageDecoder.findType(bytes)
    }

    enum class ImageType(val mime: String, val extension: String) {
        AVIF("image/avif", "avif"),
        GIF("image/gif", "gif"),
        HEIF("image/heif", "heif"),
        JPEG("image/jpeg", "jpg"),
        JXL("image/jxl", "jxl"),
        PNG("image/png", "png"),
        WEBP("image/webp", "webp"),
    }

    /**
     * Check whether the image is wide (which we consider a double-page spread).
     *
     * @return true if the width is greater than the height
     */
    fun isWideImage(imageSource: BufferedSource): Boolean {
        val options = extractImageOptions(imageSource)
        return options.outWidth > options.outHeight
    }

    /**
     * Check whether the image is a tall strip (long vertical image, typical of webtoon/manhwa).
     * Used by Yakuyomi auto-detect-webtoon to switch reading mode to continuous-vertical.
     *
     * @return true if the height is more than 3× the width (same threshold as tall-image splitting)
     */
    fun isStripImage(imageSource: BufferedSource): Boolean {
        val options = extractImageOptions(imageSource)
        val width = options.outWidth
        val height = options.outHeight
        return width > 0 && height > width * 3
    }

    /**
     * Extract the requested side. A one-column image remains whole.
     */
    fun splitInHalf(imageSource: BufferedSource, side: Side): BufferedSource {
        val imageBitmap = BitmapFactory.decodeStream(imageSource.inputStream())
        try {
            val height = imageBitmap.height
            val width = imageBitmap.width
            if (width == 1) return readerJpeg(imageBitmap)

            val part = halfBounds(width, height, side)
            val singlePage = Rect(0, 0, part.width(), height)
            val half = createBitmap(part.width(), height)
            try {
                half.applyCanvas {
                    drawColor(Color.WHITE)
                    drawBitmap(imageBitmap, part, singlePage, null)
                }
                half.setHasAlpha(false)
                return readerJpeg(half)
            } finally {
                half.recycle()
            }
        } finally {
            imageBitmap.recycle()
        }
    }

    fun rotateImage(imageSource: BufferedSource, degrees: Float): BufferedSource {
        val imageBitmap = BitmapFactory.decodeStream(imageSource.inputStream())
        try {
            val rotated = rotateBitMap(imageBitmap, degrees)
            try {
                return readerJpeg(rotated)
            } finally {
                if (rotated !== imageBitmap) rotated.recycle()
            }
        } finally {
            imageBitmap.recycle()
        }
    }

    private fun rotateBitMap(bitmap: Bitmap, degrees: Float): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /**
     * Stack the two halves without scaling. A one-column image remains whole.
     */
    fun splitAndMerge(imageSource: BufferedSource, upperSide: Side): BufferedSource {
        val imageBitmap = BitmapFactory.decodeStream(imageSource.inputStream())
        try {
            val height = imageBitmap.height
            val width = imageBitmap.width
            if (width == 1) return readerJpeg(imageBitmap)

            val lowerSide = if (upperSide == Side.LEFT) Side.RIGHT else Side.LEFT
            val upperPart = halfBounds(width, height, upperSide)
            val lowerPart = halfBounds(width, height, lowerSide)
            val mergedWidth = max(upperPart.width(), lowerPart.width())
            val result = createBitmap(mergedWidth, height * 2)
            try {
                result.applyCanvas {
                    drawColor(Color.WHITE)
                    // The narrower left half gets white padding at its outer edge.
                    val upperTarget = Rect(mergedWidth - upperPart.width(), 0, mergedWidth, height)
                    val lowerTarget = Rect(mergedWidth - lowerPart.width(), height, mergedWidth, height * 2)
                    drawBitmap(imageBitmap, upperPart, upperTarget, null)
                    drawBitmap(imageBitmap, lowerPart, lowerTarget, null)
                }
                result.setHasAlpha(false)
                return readerJpeg(result)
            } finally {
                result.recycle()
            }
        } finally {
            imageBitmap.recycle()
        }
    }

    private fun halfBounds(width: Int, height: Int, side: Side): Rect = when (side) {
        Side.LEFT -> Rect(0, 0, width / 2, height)
        Side.RIGHT -> Rect(width / 2, 0, width, height)
    }

    /** Display transforms use JPEG; its missing alpha must mean white paper rather than black. */
    private fun readerJpeg(bitmap: Bitmap): BufferedSource {
        val paper = if (bitmap.hasAlpha()) {
            createBitmap(bitmap.width, bitmap.height).also { composite ->
                try {
                    composite.applyCanvas {
                        drawColor(Color.WHITE)
                        drawBitmap(bitmap, null, Rect(0, 0, bitmap.width, bitmap.height), null)
                    }
                    composite.setHasAlpha(false)
                } catch (error: Throwable) {
                    composite.recycle()
                    throw error
                }
            }
        } else {
            bitmap
        }
        try {
            return Buffer().also { output ->
                if (!paper.compress(Bitmap.CompressFormat.JPEG, 100, output.outputStream())) {
                    throw IOException("Cannot encode reader image transform")
                }
            }
        } finally {
            if (paper !== bitmap) paper.recycle()
        }
    }

    /**
     * Yakuyomi：把兩張圖水平併成一張 [Bitmap]（對開／double-page 用）。[leftSource] 放左、[rightSource] 放右，
     * 兩者縮放到同一高度（取兩者較高者）後緊鄰併接。回傳 Bitmap（不重新壓 JPEG）→ 直接餵 SSIV＝無畫質損失、
     * 整個跨頁共用同一個縮放/平移。
     */
    fun mergeHorizontally(leftSource: BufferedSource, rightSource: BufferedSource): Bitmap {
        val left = BitmapFactory.decodeStream(leftSource.inputStream())
        val right = BitmapFactory.decodeStream(rightSource.inputStream())

        val height = maxOf(left.height, right.height)
        val leftWidth = (left.width.toFloat() * height / left.height).toInt()
        val rightWidth = (right.width.toFloat() * height / right.height).toInt()

        val result = createBitmap(leftWidth + rightWidth, height)
        result.applyCanvas {
            drawBitmap(left, null, Rect(0, 0, leftWidth, height), null)
            drawBitmap(right, null, Rect(leftWidth, 0, leftWidth + rightWidth, height), null)
        }
        left.recycle()
        right.recycle()
        return result
    }

    enum class Side {
        RIGHT,
        LEFT,
    }

    /**
     * Splits tall images to improve performance of reader
     */
    suspend fun splitTallImage(tmpDir: UniFile, imageFile: UniFile, filenamePrefix: String): Boolean =
        splitTallImage(tmpDir, imageFile, filenamePrefix, TallImageSplit.receipt(tmpDir, filenamePrefix))

    suspend fun splitTallImage(
        tmpDir: UniFile,
        imageFile: UniFile,
        filenamePrefix: String,
        receipt: TallImageSplit.Receipt?,
    ): Boolean {
        val imageSource = imageFile.openInputStream().use { Buffer().readFrom(it) }
        val options = if (isAnimatedAndSupported(imageSource)) null else extractImageOptions(imageSource)
        if (options == null || options.outWidth <= 0 || options.outHeight <= 0) {
            if (receipt != null) throw IOException("The tall image no longer matches its split plan")
            return true
        }
        // Existing work keeps its original cuts even if a different display supplies the current threshold.
        val partCount = receipt?.count ?: TallImageSplitCalculator.tallPartCount(
            options.outWidth,
            options.outHeight,
            optimalImageHeight,
        )
        if (receipt == null && partCount == 1) return true

        val sourceHash = imageSource.sha256()
        val sourceHashHex = sourceHash.hex()
        if (partCount !in 2..options.outHeight || (receipt != null && receipt.sourceSha256 != sourceHashHex)) {
            throw IOException("The tall image no longer matches its split plan")
        }
        val plan = SplitPlan(options.outWidth, options.outHeight, partCount)
        val sourceName = imageFile.name ?: throw IOException("Cannot identify the tall image")
        val children = TallImageSplit.children(tmpDir)
        val existingReceipt = TallImageSplit.receipt(children, filenamePrefix)
        if (existingReceipt?.file?.uri != receipt?.file?.uri ||
            (
                existingReceipt != null &&
                    (existingReceipt.sourceSha256 != sourceHashHex || existingReceipt.count != partCount)
                ) ||
            splitChild(children, sourceName)?.uri != imageFile.uri
        ) {
            throw IOException("The tall image no longer matches its split plan")
        }
        val existingParts = splitPartFiles(children, filenamePrefix)
        val existingIndices = existingParts.keys.associateWith { splitImageIndex(filenamePrefix, it) }
        if (existingIndices.values.any { it !in 0..<partCount } ||
            (existingReceipt == null && existingParts.isNotEmpty()) ||
            children.any {
                val name = it.name.orEmpty()
                TallImageSplit.isPageWork(name, filenamePrefix) && name != existingReceipt?.workName
            }
        ) {
            throw IOException("Tall image staging names are already in use")
        }

        val bitmapRegionDecoder = try {
            getBitmapRegionDecoder(imageSource.peek().inputStream())
        } catch (error: IOException) {
            logcat(LogPriority.ERROR, error)
            null
        }
        if (bitmapRegionDecoder == null) {
            if (existingReceipt != null) throw IOException("Cannot verify the interrupted tall image split")
            return false
        }

        val parts = mutableMapOf<String, VerifiedSplitPart>()
        var activeReceipt = existingReceipt
        var workFile: UniFile? = null
        var complete = false
        var failure: Throwable? = null
        try {
            options.inJustDecodeBounds = false
            currentCoroutineContext().ensureActive()
            val splitReceipt = existingReceipt ?: TallImageSplit.create(
                tmpDir,
                filenamePrefix,
                partCount,
                sourceHashHex,
            ).also { activeReceipt = it }

            // A surviving canonical file is ours only when its bytes match this source region.
            for ((name, part) in existingParts) {
                currentCoroutineContext().ensureActive()
                val split = plan.part(existingIndices.getValue(name))
                val bitmap = decodeSplitPart(bitmapRegionDecoder, split, options)
                    ?: throw IOException("Cannot verify the interrupted tall image split")
                val hash = try {
                    encodeSplitPart(bitmap, blackholeSink())
                } finally {
                    bitmap.recycle()
                }
                if (part.sha256() != hash) throw IOException("Existing split does not match its source")
                parts[name] = VerifiedSplitPart(part, hash)
            }

            val oldWork = splitChild(TallImageSplit.children(tmpDir), splitReceipt.workName)
            if (oldWork != null) {
                workFile = oldWork
                removeSplitFile(tmpDir, splitReceipt.workName, oldWork)
                workFile = null
            }
            for (index in 0..<partCount) {
                currentCoroutineContext().ensureActive()
                val name = splitImageName(filenamePrefix, index)
                if (name in parts) continue
                if (tmpDir.findFile(name) != null || tmpDir.findFile(splitReceipt.workName) != null) {
                    throw IOException("Tall image staging names are already in use")
                }
                val bitmap = decodeSplitPart(bitmapRegionDecoder, plan.part(index), options) ?: return false
                val hash = try {
                    val work = tmpDir.createFile(splitReceipt.workName) ?: return false
                    if (work.name != splitReceipt.workName || work.uri == imageFile.uri ||
                        splitChild(TallImageSplit.children(tmpDir), splitReceipt.workName)?.uri != work.uri
                    ) {
                        throw IOException("Cannot identify the new split work file")
                    }
                    workFile = work
                    try {
                        encodeSplitPart(bitmap, work.openOutputStream().sink()).also {
                            if (work.sha256() != it) throw IOException("Incomplete split image")
                        }
                    } catch (error: IOException) {
                        logcat(LogPriority.ERROR, error)
                        return false
                    }
                } finally {
                    bitmap.recycle()
                }
                currentCoroutineContext().ensureActive()
                val work = checkNotNull(workFile)
                val published = publishSplitPart(tmpDir, work, splitReceipt.workName, name, hash) ?: return false
                workFile = null
                parts[name] = VerifiedSplitPart(published, hash)
            }

            val beforeDelete = TallImageSplit.children(tmpDir)
            val verifiedSource = splitChild(beforeDelete, sourceName)
            val verifiedParts = splitPartFiles(beforeDelete, filenamePrefix)
            if (verifiedSource == null || verifiedSource.uri != imageFile.uri ||
                verifiedSource.sha256() != sourceHash ||
                TallImageSplit.receipt(beforeDelete, filenamePrefix)?.file?.uri != splitReceipt.file.uri ||
                splitChild(beforeDelete, splitReceipt.workName) != null ||
                verifiedParts.keys != parts.keys || verifiedParts.any { (name, file) ->
                    val (part, hash) = parts.getValue(name)
                    file.uri != part.uri || file.sha256() != hash
                }
            ) {
                throw IOException("Tall image files changed during splitting")
            }
            // Some providers remove the document and then report failure. Keep its verified replacements.
            currentCoroutineContext().ensureActive()
            try {
                imageFile.delete()
            } catch (error: IOException) {
                logcat(LogPriority.ERROR, error)
            }
            val afterDelete = TallImageSplit.children(tmpDir)
            if (afterDelete.none { it.name == sourceName || it.uri == imageFile.uri } && !imageFile.exists()) {
                val published = splitPartFiles(afterDelete, filenamePrefix)
                if (TallImageSplit.receipt(afterDelete, filenamePrefix)?.file?.uri != splitReceipt.file.uri ||
                    splitChild(afterDelete, splitReceipt.workName) != null || published.keys != parts.keys ||
                    parts.any { (name, part) -> published[name]?.uri != part.file.uri }
                ) {
                    throw IOException("Cannot verify the replacement split images")
                }
                complete = true
                return true
            }
            return false
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            bitmapRegionDecoder.recycle()
            val splitReceipt = activeReceipt
            if (!complete && splitReceipt != null) {
                try {
                    rollbackTallImageSplit(
                        tmpDir,
                        imageFile,
                        sourceName,
                        sourceHash,
                        filenamePrefix,
                        splitReceipt,
                        parts,
                        workFile,
                    )
                } catch (cleanup: Exception) {
                    if (failure == null) throw cleanup
                    failure.addSuppressed(cleanup)
                }
            }
        }
    }

    private fun decodeSplitPart(
        decoder: BitmapRegionDecoder,
        split: SplitData,
        options: BitmapFactory.Options,
    ): Bitmap? = try {
        decoder.decodeRegion(Rect(0, split.topOffset, split.splitWidth, split.bottomOffset), options)
    } catch (error: IllegalArgumentException) {
        logcat(LogPriority.ERROR, error)
        null
    }

    private fun encodeSplitPart(bitmap: Bitmap, output: Sink): ByteString {
        val encoded = HashingSink.sha256(output)
        encoded.buffer().use {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it.outputStream())) {
                throw IOException("Cannot encode split image")
            }
        }
        return encoded.hash
    }

    private fun splitChild(children: List<UniFile>, name: String): UniFile? {
        val matching = children.filter { it.name == name }
        val child = matching.singleOrNull()
        if (matching.size > 1 || (child != null && (!child.isFile || children.count { it.uri == child.uri } != 1))) {
            throw IOException("Tall image staging identities are ambiguous")
        }
        return child
    }

    private fun splitPartFiles(children: List<UniFile>, prefix: String): Map<String, UniFile> {
        val pattern = Regex(Regex.escape(prefix) + "__[0-9]{3,}[.]jpg")
        return children.mapNotNull { it.name?.takeIf(pattern::matches) }.distinct().associateWith { name ->
            checkNotNull(splitChild(children, name))
        }
    }

    private data class VerifiedSplitPart(val file: UniFile, val hash: ByteString)

    private fun publishSplitPart(
        tmpDir: UniFile,
        work: UniFile,
        workName: String,
        name: String,
        hash: ByteString,
    ): UniFile? {
        val workUri = work.uri
        val before = TallImageSplit.children(tmpDir)
        if (splitChild(before, workName)?.uri != workUri || splitChild(before, name) != null) {
            throw IOException("Tall image split work changed before publication")
        }
        try {
            work.renameTo(name)
        } catch (error: IOException) {
            logcat(LogPriority.ERROR, error)
        }
        val after = TallImageSplit.children(tmpDir)
        val remaining = splitChild(after, workName)
        val published = splitChild(after, name)
        if (published == null && remaining?.uri == workUri) return null
        if (remaining != null || published == null || published.sha256() != hash) {
            throw IOException("Cannot verify the newly published split image")
        }
        return published
    }

    private fun removeSplitFile(tmpDir: UniFile, name: String, file: UniFile) {
        if (splitChild(TallImageSplit.children(tmpDir), name)?.uri != file.uri) {
            throw IOException("Tall image file changed during rollback")
        }
        file.delete()
        if (splitChild(TallImageSplit.children(tmpDir), name) != null) {
            throw IOException("Cannot remove the tall image staging file")
        }
    }

    private fun rollbackTallImageSplit(
        tmpDir: UniFile,
        imageFile: UniFile,
        sourceName: String,
        sourceHash: ByteString,
        prefix: String,
        receipt: TallImageSplit.Receipt,
        parts: Map<String, VerifiedSplitPart>,
        workFile: UniFile?,
    ) {
        val children = TallImageSplit.children(tmpDir)
        val source = splitChild(children, sourceName)
        if (source == null || source.uri != imageFile.uri || source.sha256() != sourceHash ||
            TallImageSplit.receipt(children, prefix)?.file?.uri != receipt.file.uri
        ) {
            throw IOException("Cannot verify the original tall image for rollback")
        }
        val remainingParts = splitPartFiles(children, prefix)
        if (remainingParts.any { (name, part) ->
                val owned = parts[name]
                owned == null || part.uri != owned.file.uri || part.sha256() != owned.hash
            }
        ) {
            throw IOException("Cannot verify ownership of the split images for rollback")
        }
        splitChild(children, receipt.workName)?.let { work ->
            if (work.uri != workFile?.uri) throw IOException("Cannot verify the tall image work file for rollback")
            removeSplitFile(tmpDir, receipt.workName, work)
        }
        remainingParts.forEach { (name, part) -> removeSplitFile(tmpDir, name, part) }
        val receiptName = receipt.file.name ?: throw IOException("Cannot identify the tall image receipt")
        removeSplitFile(tmpDir, receiptName, receipt.file)
    }

    private fun splitImageName(filenamePrefix: String, index: Int) = "${filenamePrefix}__${"%03d".format(
        Locale.ENGLISH,
        index + 1,
    )}.jpg"

    private fun splitImageIndex(filenamePrefix: String, name: String): Int {
        val number = name.substringAfterLast("__").substringBeforeLast('.').toIntOrNull() ?: return -1
        val index = number - 1
        return index.takeIf { it >= 0 && splitImageName(filenamePrefix, it) == name } ?: -1
    }

    private class SplitPlan(private val width: Int, private val height: Int, private val partCount: Int) {
        private val splitHeight = height / partCount

        fun part(index: Int): SplitData {
            val topOffset = index * splitHeight
            val partHeight = if (index == partCount - 1) height - topOffset else splitHeight
            return SplitData(index, topOffset, partHeight, width)
        }
    }

    data class SplitData(
        val index: Int,
        val topOffset: Int,
        val splitHeight: Int,
        val splitWidth: Int,
    ) {
        val bottomOffset = topOffset + splitHeight
    }

    fun canUseHardwareBitmap(bitmap: Bitmap): Boolean {
        return canUseHardwareBitmap(bitmap.width, bitmap.height)
    }

    fun canUseHardwareBitmap(imageSource: BufferedSource): Boolean {
        return with(extractImageOptions(imageSource)) {
            canUseHardwareBitmap(outWidth, outHeight)
        }
    }

    var hardwareBitmapThreshold: Int = GLUtil.SAFE_TEXTURE_LIMIT

    private fun canUseHardwareBitmap(width: Int, height: Int): Boolean {
        if (HARDWARE_BITMAP_UNSUPPORTED) return false
        return maxOf(width, height) <= hardwareBitmapThreshold
    }

    /**
     * Algorithm for determining what background to accompany a comic/manga page
     */
    fun chooseBackground(context: Context, imageStream: InputStream): Drawable {
        val decoder = ImageDecoder.newInstance(imageStream)
        val image = decoder?.decode()
        decoder?.recycle()

        val whiteColor = Color.WHITE
        if (image == null) return whiteColor.toDrawable()
        if (image.width < 50 || image.height < 50) {
            return whiteColor.toDrawable()
        }

        val top = 5
        val bot = image.height - 5
        val left = (image.width * 0.0275).toInt()
        val right = image.width - left
        val midX = image.width / 2
        val midY = image.height / 2
        val offsetX = (image.width * 0.01).toInt()
        val leftOffsetX = left - offsetX
        val rightOffsetX = right + offsetX

        val topLeftPixel = image[left, top]
        val topRightPixel = image[right, top]
        val midLeftPixel = image[left, midY]
        val midRightPixel = image[right, midY]
        val topCenterPixel = image[midX, top]
        val botLeftPixel = image[left, bot]
        val bottomCenterPixel = image[midX, bot]
        val botRightPixel = image[right, bot]

        val topLeftIsDark = topLeftPixel.isDark()
        val topRightIsDark = topRightPixel.isDark()
        val midLeftIsDark = midLeftPixel.isDark()
        val midRightIsDark = midRightPixel.isDark()
        val topMidIsDark = topCenterPixel.isDark()
        val botLeftIsDark = botLeftPixel.isDark()
        val botRightIsDark = botRightPixel.isDark()

        var darkBG =
            (topLeftIsDark && (botLeftIsDark || botRightIsDark || topRightIsDark || midLeftIsDark || topMidIsDark)) ||
                (topRightIsDark && (botRightIsDark || botLeftIsDark || midRightIsDark || topMidIsDark))

        val topAndBotPixels =
            listOf(topLeftPixel, topCenterPixel, topRightPixel, botRightPixel, bottomCenterPixel, botLeftPixel)
        val isNotWhiteAndCloseTo = topAndBotPixels.mapIndexed { index, color ->
            val other = topAndBotPixels[(index + 1) % topAndBotPixels.size]
            !color.isWhite() && color.isCloseTo(other)
        }
        if (isNotWhiteAndCloseTo.all { it }) {
            return topLeftPixel.toDrawable()
        }

        val cornerPixels = listOf(topLeftPixel, topRightPixel, botLeftPixel, botRightPixel)
        val numberOfWhiteCorners = cornerPixels.map { cornerPixel -> cornerPixel.isWhite() }
            .filter { it }
            .size
        if (numberOfWhiteCorners > 2) {
            darkBG = false
        }

        var blackColor = when {
            topLeftIsDark -> topLeftPixel
            topRightIsDark -> topRightPixel
            botLeftIsDark -> botLeftPixel
            botRightIsDark -> botRightPixel
            else -> whiteColor
        }

        var overallWhitePixels = 0
        var overallBlackPixels = 0
        var topBlackStreak = 0
        var topWhiteStreak = 0
        var botBlackStreak = 0
        var botWhiteStreak = 0
        outer@ for (x in intArrayOf(left, right, leftOffsetX, rightOffsetX)) {
            var whitePixelsStreak = 0
            var whitePixels = 0
            var blackPixelsStreak = 0
            var blackPixels = 0
            var blackStreak = false
            var whiteStreak = false
            val notOffset = x == left || x == right
            inner@ for ((index, y) in (0..<image.height step image.height / 25).withIndex()) {
                val pixel = image[x, y]
                val pixelOff = image[x + (if (x < image.width / 2) -offsetX else offsetX), y]
                if (pixel.isWhite()) {
                    whitePixelsStreak++
                    whitePixels++
                    if (notOffset) {
                        overallWhitePixels++
                    }
                    if (whitePixelsStreak > 14) {
                        whiteStreak = true
                    }
                    if (whitePixelsStreak > 6 && whitePixelsStreak >= index - 1) {
                        topWhiteStreak = whitePixelsStreak
                    }
                } else {
                    whitePixelsStreak = 0
                    if (pixel.isDark() && pixelOff.isDark()) {
                        blackPixels++
                        if (notOffset) {
                            overallBlackPixels++
                        }
                        blackPixelsStreak++
                        if (blackPixelsStreak >= 14) {
                            blackStreak = true
                        }
                        continue@inner
                    }
                }
                if (blackPixelsStreak > 6 && blackPixelsStreak >= index - 1) {
                    topBlackStreak = blackPixelsStreak
                }
                blackPixelsStreak = 0
            }
            if (blackPixelsStreak > 6) {
                botBlackStreak = blackPixelsStreak
            } else if (whitePixelsStreak > 6) {
                botWhiteStreak = whitePixelsStreak
            }
            when {
                blackPixels > 22 -> {
                    if (x == right || x == rightOffsetX) {
                        blackColor = when {
                            topRightIsDark -> topRightPixel
                            botRightIsDark -> botRightPixel
                            else -> blackColor
                        }
                    }
                    darkBG = true
                    overallWhitePixels = 0
                    break@outer
                }
                blackStreak -> {
                    darkBG = true
                    if (x == right || x == rightOffsetX) {
                        blackColor = when {
                            topRightIsDark -> topRightPixel
                            botRightIsDark -> botRightPixel
                            else -> blackColor
                        }
                    }
                    if (blackPixels > 18) {
                        overallWhitePixels = 0
                        break@outer
                    }
                }
                whiteStreak || whitePixels > 22 -> darkBG = false
            }
        }

        val topIsBlackStreak = topBlackStreak > topWhiteStreak
        val bottomIsBlackStreak = botBlackStreak > botWhiteStreak
        if (overallWhitePixels > 9 && overallWhitePixels > overallBlackPixels) {
            darkBG = false
        }
        if (topIsBlackStreak && bottomIsBlackStreak) {
            darkBG = true
        }

        val isLandscape = context.resources.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape) {
            return when {
                darkBG -> blackColor.toDrawable()
                else -> whiteColor.toDrawable()
            }
        }

        val botCornersIsWhite = botLeftPixel.isWhite() && botRightPixel.isWhite()
        val topCornersIsWhite = topLeftPixel.isWhite() && topRightPixel.isWhite()

        val topCornersIsDark = topLeftIsDark && topRightIsDark
        val botCornersIsDark = botLeftIsDark && botRightIsDark

        val topOffsetCornersIsDark = image[leftOffsetX, top].isDark() && image[rightOffsetX, top].isDark()
        val botOffsetCornersIsDark = image[leftOffsetX, bot].isDark() && image[rightOffsetX, bot].isDark()

        val gradient = when {
            darkBG && botCornersIsWhite -> {
                intArrayOf(blackColor, blackColor, whiteColor, whiteColor)
            }
            darkBG && topCornersIsWhite -> {
                intArrayOf(whiteColor, whiteColor, blackColor, blackColor)
            }
            darkBG -> {
                return blackColor.toDrawable()
            }
            topIsBlackStreak ||
                (
                    topCornersIsDark &&
                        topOffsetCornersIsDark &&
                        (topMidIsDark || overallBlackPixels > 9)
                    ) -> {
                intArrayOf(blackColor, blackColor, whiteColor, whiteColor)
            }
            bottomIsBlackStreak ||
                (
                    botCornersIsDark &&
                        botOffsetCornersIsDark &&
                        (bottomCenterPixel.isDark() || overallBlackPixels > 9)
                    ) -> {
                intArrayOf(whiteColor, whiteColor, blackColor, blackColor)
            }
            else -> {
                return whiteColor.toDrawable()
            }
        }

        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            gradient,
        )
    }

    private fun @receiver:ColorInt Int.isDark(): Boolean =
        red < 40 && blue < 40 && green < 40 && alpha > 200

    private fun @receiver:ColorInt Int.isCloseTo(other: Int): Boolean =
        abs(red - other.red) < 30 && abs(green - other.green) < 30 && abs(blue - other.blue) < 30

    private fun @receiver:ColorInt Int.isWhite(): Boolean =
        red + blue + green > 740

    /**
     * Used to check an image's dimensions without loading it in the memory.
     */
    private fun extractImageOptions(imageSource: BufferedSource): BitmapFactory.Options {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(imageSource.peek().inputStream(), null, options)
        return options
    }

    private fun getBitmapRegionDecoder(imageStream: InputStream): BitmapRegionDecoder? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(imageStream)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(imageStream, false)
        }
    }

    private val optimalImageHeight: Int
        get() = getDisplayMaxHeightInPx * 2

    /**
     * Taken from Coil
     * (https://github.com/coil-kt/coil/blob/1674d3516f061aeacbe749a435b1924f9648fd41/coil-core/src/androidMain/kotlin/coil3/util/hardwareBitmaps.kt)
     * ---
     * Maintains a list of devices with broken/incomplete/unstable hardware bitmap implementations.
     *
     * Model names are retrieved from
     * [Google's official device list](https://support.google.com/googleplay/answer/1727131?hl=en).
     *
     */
    val HARDWARE_BITMAP_UNSUPPORTED = when (Build.VERSION.SDK_INT) {
        26 -> run {
            val model = Build.MODEL ?: return@run false

            // Samsung Galaxy (ALL)
            if (model.removePrefix("SAMSUNG-").startsWith("SM-")) return@run true

            val device = Build.DEVICE ?: return@run false

            return@run device in arrayOf(
                "nora", "nora_8917", "nora_8917_n", // Moto E5
                "james", "rjames_f", "rjames_go", "pettyl", // Moto E5 Play
                "hannah", "ahannah", "rhannah", // Moto E5 Plus

                "ali", "ali_n", // Moto G6
                "aljeter", "aljeter_n", "jeter", // Moto G6 Play
                "evert", "evert_n", "evert_nt", // Moto G6 Plus

                "G3112", "G3116", "G3121", "G3123", "G3125", // Xperia XA1
                "G3412", "G3416", "G3421", "G3423", "G3426", // Xperia XA1 Plus
                "G3212", "G3221", "G3223", "G3226", // Xperia XA1 Ultra

                "BV6800Pro", // BlackView BV6800Pro
                "CatS41", // Cat S41
                "Hi9Pro", // CHUWI Hi9 Pro
                "manning", // Lenovo K8 Note
                "N5702L", // NUU Mobile G3
            )
        }

        27 -> run {
            val device = Build.DEVICE ?: return@run false

            return@run device in arrayOf(
                "mcv1s", // LG Tribute Empire
                "mcv3", // LG K11
                "mcv5a", // LG Q7
                "mcv7a", // LG Stylo 4

                "A30ATMO", // T-Mobile REVVL 2
                "A70AXLTMO", // T-Mobile REVVL 2 PLUS

                "A3A_8_4G_TMO", // Alcatel 9027W
                "Edison_CKT", // Alcatel ONYX
                "EDISON_TF", // Alcatel TCL XL2
                "FERMI_TF", // Alcatel A501DL
                "U50A_ATT", // Alcatel TETRA
                "U50A_PLUS_ATT", // Alcatel 5059R
                "U50A_PLUS_TF", // Alcatel TCL LX
                "U50APLUSTMO", // Alcatel 5059Z
                "U5A_PLUS_4G", // Alcatel 1X

                "RCT6513W87DK5e", // RCA Galileo Pro
                "RCT6873W42BMF9A", // RCA Voyager
                "RCT6A03W13", // RCA 10 Viking
                "RCT6B03W12", // RCA Atlas 10 Pro
                "RCT6B03W13", // RCA Atlas 10 Pro+
                "RCT6T06E13", // RCA Artemis 10

                "A3_Pro", // Umidigi A3 Pro
                "One", // Umidigi One
                "One_Max", // Umidigi One Max
                "One_Pro", // Umidigi One Pro
                "Z2", // Umidigi Z2
                "Z2_PRO", // Umidigi Z2 Pro

                "Armor_3", // Ulefone Armor 3
                "Armor_6", // Ulefone Armor 6

                "Blackview", // Blackview BV6000
                "BV9500", // Blackview BV9500
                "BV9500Pro", // Blackview BV9500Pro

                "A6L-C", // Nuu A6L-C
                "N5002LA", // Nuu A7L
                "N5501LA", // Nuu A5L

                "Power_2_Pro", // Leagoo Power 2 Pro
                "Power_5", // Leagoo Power 5
                "Z9", // Leagoo Z9

                "V0310WW", // Blu VIVO VI+
                "V0330WW", // Blu VIVO XI

                "A3", // BenQ A3
                "ASUS_X018_4", // Asus ZenFone Max Plus M1 (ZB570TL)
                "C210AE", // Wiko Life
                "fireball", // DROID Incredible 4G LTE
                "ILA_X1", // iLA X1
                "Infinix-X605_sprout", // Infinix NOTE 5 Stylus
                "j7maxlte", // Samsung Galaxy J7 Max
                "KING_KONG_3", // Cubot King Kong 3
                "M10500", // Packard Bell M10500
                "S70", // Altice ALTICE S70
                "S80Lite", // Doogee S80Lite
                "SGINO6", // SGiNO 6
                "st18c10bnn", // Barnes and Noble BNTV650
                "TECNO-CA8", // Tecno CAMON X Pro,
                "SHIFT6m", // SHIFT 6m
            )
        }

        else -> false
    }
}

val getDisplayMaxHeightInPx: Int
    get() = Resources.getSystem().displayMetrics.let { max(it.heightPixels, it.widthPixels) }
