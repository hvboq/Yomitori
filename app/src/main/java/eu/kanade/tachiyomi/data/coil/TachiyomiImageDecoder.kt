package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.DecodeUtils
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.bitmapConfig
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.decoder.ImageDecoder
import java.io.InputStream

/**
 * A [Decoder] that uses built-in [ImageDecoder] to decode images that is not supported by the system.
 */
class TachiyomiImageDecoder internal constructor(
    private val resources: ImageSource,
    private val options: Options,
    private val decoderFactory: (InputStream, Boolean, ByteArray?) -> DecoderHandle?,
) : Decoder {

    internal interface DecoderHandle {
        val width: Int
        val height: Int
        fun decode(sampleSize: Int): Bitmap?
        fun recycle()
    }

    constructor(resources: ImageSource, options: Options) : this(
        resources = resources,
        options = options,
        decoderFactory = { stream, cropBorders, profile ->
            ImageDecoder.newInstance(stream, cropBorders, profile)?.let { native ->
                object : DecoderHandle {
                    override val width: Int get() = native.width
                    override val height: Int get() = native.height
                    override fun decode(sampleSize: Int): Bitmap? = native.decode(sampleSize = sampleSize)
                    override fun recycle() = native.recycle()
                }
            }
        },
    )

    override suspend fun decode(): DecodeResult {
        val decoder = resources.sourceOrNull()?.use {
            decoderFactory(it.inputStream(), options.cropBorders, displayProfile)
        }
        checkNotNull(decoder) { "Failed to initialize decoder" }

        val (decodedBitmap, sampleSize) = try {
            check(decoder.width > 0 && decoder.height > 0) { "Failed to initialize decoder" }

            val srcWidth = decoder.width
            val srcHeight = decoder.height

            val dstWidth = options.size.widthPx(options.scale) { srcWidth }
            val dstHeight = options.size.heightPx(options.scale) { srcHeight }

            val calculatedSampleSize = DecodeUtils.calculateInSampleSize(
                srcWidth = srcWidth,
                srcHeight = srcHeight,
                dstWidth = dstWidth,
                dstHeight = dstHeight,
                scale = options.scale,
            )

            decoder.decode(sampleSize = calculatedSampleSize) to calculatedSampleSize
        } finally {
            decoder.recycle()
        }

        var bitmap = checkNotNull(decodedBitmap) { "Failed to decode image" }

        if (options.bitmapConfig == Bitmap.Config.HARDWARE && ImageUtil.canUseHardwareBitmap(bitmap)) {
            val hwBitmap = bitmap.copy(Bitmap.Config.HARDWARE, false)
            if (hwBitmap != null) {
                bitmap.recycle()
                bitmap = hwBitmap
            }
        }

        return DecodeResult(
            image = bitmap.asImage(),
            isSampled = sampleSize > 1,
        )
    }

    class Factory : Decoder.Factory {

        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder? {
            return if (options.customDecoder || isApplicable(result.source.source())) {
                TachiyomiImageDecoder(result.source, options)
            } else {
                null
            }
        }

        private fun isApplicable(source: BufferedSource): Boolean {
            val type = source.peek().inputStream().use {
                ImageUtil.findImageType(it)
            }
            return when (type) {
                ImageUtil.ImageType.AVIF, ImageUtil.ImageType.JXL, ImageUtil.ImageType.HEIF -> true
                else -> false
            }
        }

        override fun equals(other: Any?) = other is Factory

        override fun hashCode() = javaClass.hashCode()
    }

    companion object {
        var displayProfile: ByteArray? = null
    }
}
