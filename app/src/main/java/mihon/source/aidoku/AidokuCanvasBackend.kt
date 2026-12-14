package mihon.source.aidoku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

internal interface AidokuCanvasImage {
    val width: Float
    val height: Float
    val estimatedMemoryBytes: Long
        get() = maxOf(0L, width.toLong()) * maxOf(0L, height.toLong()) * 4L
    fun encodePng(): ByteArray?
    fun release()
}

internal interface AidokuCanvasContext {
    val estimatedMemoryBytes: Long
        get() = 0L
    fun setTransform(
        translateX: Float,
        translateY: Float,
        scaleX: Float,
        scaleY: Float,
        rotateAngleRad: Float,
    )

    fun copyImage(
        image: AidokuCanvasImage,
        srcX: Float,
        srcY: Float,
        srcWidth: Float,
        srcHeight: Float,
        dstX: Float,
        dstY: Float,
        dstWidth: Float,
        dstHeight: Float,
    ): Boolean

    fun drawImage(
        image: AidokuCanvasImage,
        dstX: Float,
        dstY: Float,
        dstWidth: Float,
        dstHeight: Float,
    ): Boolean

    fun fill(ops: List<AidokuPathOp>, r: Float, g: Float, b: Float, a: Float)

    fun stroke(ops: List<AidokuPathOp>, style: AidokuStrokeStyle)

    fun drawText(
        text: String,
        size: Float,
        x: Float,
        y: Float,
        font: Any?,
        r: Float,
        g: Float,
        b: Float,
        a: Float,
    )

    fun snapshotImage(): AidokuCanvasImage?

    fun release()
}

internal interface AidokuCanvasBackend {
    fun decodeImage(bytes: ByteArray): AidokuCanvasImage?
    fun newContext(width: Float, height: Float): AidokuCanvasContext?
    fun newFont(name: String): Any? = null
    fun systemFont(weight: Int): Any? = null
    fun loadFont(bytes: ByteArray): Any? = null
}

/**
 * Android Bitmap-backed Canvas backend.
 * Uses `Bitmap.DENSITY_NONE` and explicit pixel coordinates so density scaling never distorts
 * image descrambling geometry.
 */
internal class AndroidAidokuCanvasBackend : AidokuCanvasBackend {
    private class BitmapImage(val bitmap: Bitmap) : AidokuCanvasImage {
        override val width: Float get() = if (bitmap.isRecycled) 0f else bitmap.width.toFloat()
        override val height: Float get() = if (bitmap.isRecycled) 0f else bitmap.height.toFloat()

        override fun encodePng(): ByteArray? {
            if (bitmap.isRecycled) return null
            val initCapacity = minOf(
                1024L * 1024L,
                maxOf(1024L, (bitmap.width.toLong() * bitmap.height.toLong()) / 4L),
            ).toInt()
            val out = ByteArrayOutputStream(initCapacity)
            return if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                out.toByteArray()
            } else {
                null
            }
        }

        override fun release() {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private class BitmapContext(
        private val bitmap: Bitmap,
    ) : AidokuCanvasContext {
        override val estimatedMemoryBytes: Long
            get() = if (bitmap.isRecycled) 0L else bitmap.width.toLong() * bitmap.height.toLong() * 4L
        private val canvas = Canvas(bitmap)
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val shapePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var currentMatrix: Matrix = Matrix()

        override fun setTransform(
            translateX: Float,
            translateY: Float,
            scaleX: Float,
            scaleY: Float,
            rotateAngleRad: Float,
        ) {
            if (!translateX.isFinite() ||
                !translateY.isFinite() ||
                !scaleX.isFinite() ||
                !scaleY.isFinite() ||
                !rotateAngleRad.isFinite()
            ) {
                return
            }
            val matrix = Matrix().apply {
                setTranslate(translateX, translateY)
                postScale(scaleX, scaleY)
                postRotate(Math.toDegrees(rotateAngleRad.toDouble()).toFloat())
            }
            currentMatrix = matrix
            canvas.setMatrix(matrix)
        }

        override fun copyImage(
            image: AidokuCanvasImage,
            srcX: Float,
            srcY: Float,
            srcWidth: Float,
            srcHeight: Float,
            dstX: Float,
            dstY: Float,
            dstWidth: Float,
            dstHeight: Float,
        ): Boolean {
            val srcBitmap = (image as? BitmapImage)?.bitmap ?: return false
            if (srcBitmap.isRecycled || bitmap.isRecycled) return false
            if (!srcX.isFinite() ||
                !srcY.isFinite() ||
                !srcWidth.isFinite() ||
                !srcHeight.isFinite() ||
                !dstX.isFinite() ||
                !dstY.isFinite() ||
                !dstWidth.isFinite() ||
                !dstHeight.isFinite()
            ) {
                return false
            }
            if (srcWidth <= 0f || srcHeight <= 0f || dstWidth <= 0f || dstHeight <= 0f) return false

            val srcLeft = srcX.roundToInt().coerceIn(0, srcBitmap.width)
            val srcTop = srcY.roundToInt().coerceIn(0, srcBitmap.height)
            val srcRight = (srcX + srcWidth).roundToInt().coerceIn(srcLeft, srcBitmap.width)
            val srcBottom = (srcY + srcHeight).roundToInt().coerceIn(srcTop, srcBitmap.height)
            if (srcRight <= srcLeft || srcBottom <= srcTop) return false

            val srcRect = Rect(srcLeft, srcTop, srcRight, srcBottom)
            val dstRect = RectF(dstX, dstY, dstX + dstWidth, dstY + dstHeight)
            canvas.drawBitmap(srcBitmap, srcRect, dstRect, bitmapPaint)
            return true
        }

        override fun drawImage(
            image: AidokuCanvasImage,
            dstX: Float,
            dstY: Float,
            dstWidth: Float,
            dstHeight: Float,
        ): Boolean {
            val srcBitmap = (image as? BitmapImage)?.bitmap ?: return false
            if (srcBitmap.isRecycled || bitmap.isRecycled) return false
            if (!dstX.isFinite() || !dstY.isFinite() || !dstWidth.isFinite() || !dstHeight.isFinite()) return false
            if (dstWidth <= 0f || dstHeight <= 0f) return false
            val srcRect = Rect(0, 0, srcBitmap.width, srcBitmap.height)
            val dstRect = RectF(dstX, dstY, dstX + dstWidth, dstY + dstHeight)
            canvas.drawBitmap(srcBitmap, srcRect, dstRect, bitmapPaint)
            return true
        }

        override fun fill(ops: List<AidokuPathOp>, r: Float, g: Float, b: Float, a: Float) {
            if (bitmap.isRecycled) return
            if (!r.isFinite() || !g.isFinite() || !b.isFinite() || !a.isFinite()) return
            shapePaint.reset()
            shapePaint.isAntiAlias = true
            shapePaint.style = Paint.Style.FILL
            shapePaint.color = toArgbColor(r, g, b, a)
            canvas.drawPath(toAndroidPath(ops), shapePaint)
        }

        override fun stroke(ops: List<AidokuPathOp>, style: AidokuStrokeStyle) {
            if (bitmap.isRecycled) return
            if (!style.width.isFinite() || style.width < 0f || !style.miterLimit.isFinite() ||
                !style.dashOffset.isFinite()
            ) {
                return
            }
            if (!style.color.red.isFinite() ||
                !style.color.green.isFinite() ||
                !style.color.blue.isFinite() ||
                !style.color.alpha.isFinite()
            ) {
                return
            }
            shapePaint.reset()
            shapePaint.isAntiAlias = true
            shapePaint.style = Paint.Style.STROKE
            shapePaint.color = toArgbColor(style.color.red, style.color.green, style.color.blue, style.color.alpha)
            shapePaint.strokeWidth = style.width
            shapePaint.strokeCap = when (style.cap) {
                AidokuLineCap.ROUND -> Paint.Cap.ROUND
                AidokuLineCap.SQUARE -> Paint.Cap.SQUARE
                AidokuLineCap.BUTT -> Paint.Cap.BUTT
            }
            shapePaint.strokeJoin = when (style.join) {
                AidokuLineJoin.ROUND -> Paint.Join.ROUND
                AidokuLineJoin.BEVEL -> Paint.Join.BEVEL
                AidokuLineJoin.MITER -> Paint.Join.MITER
            }
            shapePaint.strokeMiter = style.miterLimit.coerceAtLeast(0f)
            val positiveDash = style.dashArray.filter { it.isFinite() && it > 0f }
            if (positiveDash.isNotEmpty()) {
                val intervals = if (positiveDash.size % 2 == 1) {
                    positiveDash + positiveDash
                } else {
                    positiveDash
                }.toFloatArray()
                shapePaint.pathEffect = DashPathEffect(intervals, style.dashOffset)
            }
            canvas.drawPath(toAndroidPath(ops), shapePaint)
        }

        override fun drawText(
            text: String,
            size: Float,
            x: Float,
            y: Float,
            font: Any?,
            r: Float,
            g: Float,
            b: Float,
            a: Float,
        ) {
            if (bitmap.isRecycled) return
            if (!size.isFinite() ||
                size <= 0f ||
                !x.isFinite() ||
                !y.isFinite() ||
                !r.isFinite() ||
                !g.isFinite() ||
                !b.isFinite() ||
                !a.isFinite()
            ) {
                return
            }
            shapePaint.reset()
            shapePaint.isAntiAlias = true
            shapePaint.style = Paint.Style.FILL
            shapePaint.textSize = size
            shapePaint.color = toArgbColor(r, g, b, a)
            (font as? Typeface)?.let { shapePaint.typeface = it }
            canvas.drawText(text, x, y, shapePaint)
        }

        override fun snapshotImage(): AidokuCanvasImage? {
            if (bitmap.isRecycled) return null
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            copy.density = Bitmap.DENSITY_NONE
            return BitmapImage(copy)
        }

        override fun release() {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    override fun decodeImage(bytes: ByteArray): AidokuCanvasImage? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w !in 1..MAX_DIMENSION || h !in 1..MAX_DIMENSION || w.toLong() * h.toLong() > MAX_PIXELS) {
            return null
        }
        val opts = BitmapFactory.Options().apply {
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        decoded.density = Bitmap.DENSITY_NONE
        return BitmapImage(decoded)
    }

    override fun newContext(width: Float, height: Float): AidokuCanvasContext? {
        if (!width.isFinite() || !height.isFinite()) return null
        val w = width.roundToInt()
        val h = height.roundToInt()
        if (w !in 1..MAX_DIMENSION || h !in 1..MAX_DIMENSION) return null
        if (w.toLong() * h.toLong() > MAX_PIXELS) return null
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        bmp.density = Bitmap.DENSITY_NONE
        return BitmapContext(bmp)
    }

    override fun newFont(name: String): Any? = Typeface.create(name, Typeface.NORMAL)

    override fun systemFont(weight: Int): Any? {
        val style = if (weight >= 5) Typeface.BOLD else Typeface.NORMAL
        return Typeface.create(Typeface.DEFAULT, style)
    }

    companion object {
        private const val MAX_DIMENSION = 65_536
        private const val MAX_PIXELS = 72_000_000L

        private fun toArgbColor(r: Float, g: Float, b: Float, a: Float): Int {
            val ai = if (a.isFinite()) (a * 255f).roundToInt().coerceIn(0, 255) else 255
            val ri = if (r.isFinite()) r.roundToInt().coerceIn(0, 255) else 0
            val gi = if (g.isFinite()) g.roundToInt().coerceIn(0, 255) else 0
            val bi = if (b.isFinite()) b.roundToInt().coerceIn(0, 255) else 0
            return android.graphics.Color.argb(ai, ri, gi, bi)
        }

        private fun toAndroidPath(ops: List<AidokuPathOp>): Path {
            val path = Path()
            for (op in ops) {
                when (op) {
                    is AidokuPathOp.MoveTo -> if (op.x.isFinite() && op.y.isFinite()) path.moveTo(op.x, op.y)
                    is AidokuPathOp.LineTo -> if (op.x.isFinite() && op.y.isFinite()) path.lineTo(op.x, op.y)
                    is AidokuPathOp.QuadTo -> if (op.cpX.isFinite() && op.cpY.isFinite() && op.x.isFinite() &&
                        op.y.isFinite()
                    ) {
                        path.quadTo(op.cpX, op.cpY, op.x, op.y)
                    }
                    is AidokuPathOp.CubicTo -> if (
                        op.cx1.isFinite() && op.cy1.isFinite() && op.cx2.isFinite() && op.cy2.isFinite() &&
                        op.x.isFinite() &&
                        op.y.isFinite()
                    ) {
                        path.cubicTo(op.cx1, op.cy1, op.cx2, op.cy2, op.x, op.y)
                    }
                    is AidokuPathOp.Arc -> {
                        if (op.x.isFinite() && op.y.isFinite() && op.radius.isFinite() && op.radius > 0f &&
                            op.startAngle.isFinite() &&
                            op.sweepAngle.isFinite()
                        ) {
                            val oval = RectF(op.x - op.radius, op.y - op.radius, op.x + op.radius, op.y + op.radius)
                            val startDeg = Math.toDegrees(op.startAngle.toDouble()).toFloat()
                            val sweepDeg = Math.toDegrees(op.sweepAngle.toDouble()).toFloat()
                            path.arcTo(oval, startDeg, sweepDeg, false)
                        }
                    }
                    is AidokuPathOp.Close -> path.close()
                }
            }
            return path
        }
    }
}
