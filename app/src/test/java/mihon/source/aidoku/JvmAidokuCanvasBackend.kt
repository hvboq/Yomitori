package mihon.source.aidoku

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Arc2D
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Pure-JVM `java.awt.image.BufferedImage` backend for testing Aidoku Canvas operations without Android SDK.
 * Never place `java.awt.*` references inside `src/main/`.
 */
internal class JvmAidokuCanvasBackend : AidokuCanvasBackend {
    private class BufferedImg(val image: BufferedImage) : AidokuCanvasImage {
        override val width: Float get() = image.width.toFloat()
        override val height: Float get() = image.height.toFloat()

        override fun encodePng(): ByteArray? {
            val out = ByteArrayOutputStream()
            return if (ImageIO.write(image, "png", out)) out.toByteArray() else null
        }

        override fun release() = Unit
    }

    private class BufferedCtx(private val target: BufferedImage) : AidokuCanvasContext {
        private val g2d: Graphics2D = target.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        }
        private val baseTransform = g2d.transform

        override fun setTransform(
            translateX: Float,
            translateY: Float,
            scaleX: Float,
            scaleY: Float,
            rotateAngleRad: Float,
        ) {
            val tx = AffineTransform(baseTransform).apply {
                translate(translateX.toDouble(), translateY.toDouble())
                scale(scaleX.toDouble(), scaleY.toDouble())
                rotate(rotateAngleRad.toDouble())
            }
            g2d.transform = tx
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
            val srcImg = (image as? BufferedImg)?.image ?: return false
            if (srcWidth <= 0f || srcHeight <= 0f || dstWidth <= 0f || dstHeight <= 0f) return false
            val sx1 = srcX.roundToInt().coerceIn(0, srcImg.width)
            val sy1 = srcY.roundToInt().coerceIn(0, srcImg.height)
            val sx2 = (srcX + srcWidth).roundToInt().coerceIn(sx1, srcImg.width)
            val sy2 = (srcY + srcHeight).roundToInt().coerceIn(sy1, srcImg.height)
            if (sx2 <= sx1 || sy2 <= sy1) return false

            val sub = srcImg.getSubimage(sx1, sy1, sx2 - sx1, sy2 - sy1)
            val xform = AffineTransform.getTranslateInstance(dstX.toDouble(), dstY.toDouble()).apply {
                scale(dstWidth.toDouble() / sub.width.toDouble(), dstHeight.toDouble() / sub.height.toDouble())
            }
            g2d.drawImage(sub, xform, null)
            return true
        }

        override fun drawImage(
            image: AidokuCanvasImage,
            dstX: Float,
            dstY: Float,
            dstWidth: Float,
            dstHeight: Float,
        ): Boolean {
            val srcImg = (image as? BufferedImg)?.image ?: return false
            if (dstWidth <= 0f || dstHeight <= 0f) return false
            val xform = AffineTransform.getTranslateInstance(dstX.toDouble(), dstY.toDouble()).apply {
                scale(dstWidth.toDouble() / srcImg.width.toDouble(), dstHeight.toDouble() / srcImg.height.toDouble())
            }
            g2d.drawImage(srcImg, xform, null)
            return true
        }

        override fun fill(ops: List<AidokuPathOp>, r: Float, g: Float, b: Float, a: Float) {
            g2d.color = toColor(r, g, b, a)
            g2d.fill(toPath(ops))
        }

        override fun stroke(ops: List<AidokuPathOp>, style: AidokuStrokeStyle) {
            g2d.color = toColor(style.color.red, style.color.green, style.color.blue, style.color.alpha)
            val cap = when (style.cap) {
                AidokuLineCap.ROUND -> BasicStroke.CAP_ROUND
                AidokuLineCap.SQUARE -> BasicStroke.CAP_SQUARE
                AidokuLineCap.BUTT -> BasicStroke.CAP_BUTT
            }
            val join = when (style.join) {
                AidokuLineJoin.ROUND -> BasicStroke.JOIN_ROUND
                AidokuLineJoin.BEVEL -> BasicStroke.JOIN_BEVEL
                AidokuLineJoin.MITER -> BasicStroke.JOIN_MITER
            }
            val dash = style.dashArray.filter { it > 0f }.takeIf { it.isNotEmpty() }?.let { arr ->
                if (arr.size % 2 == 1) (arr + arr).toFloatArray() else arr.toFloatArray()
            }
            g2d.stroke = BasicStroke(
                style.width.coerceAtLeast(0.1f),
                cap,
                join,
                style.miterLimit.coerceAtLeast(1f),
                dash,
                style.dashOffset,
            )
            g2d.draw(toPath(ops))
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
            g2d.color = toColor(r, g, b, a)
            val baseFont = (font as? Font) ?: Font(Font.SANS_SERIF, Font.PLAIN, 12)
            g2d.font = baseFont.deriveFont(size)
            g2d.drawString(text, x, y)
        }

        override fun snapshotImage(): AidokuCanvasImage {
            val copy = BufferedImage(target.width, target.height, BufferedImage.TYPE_INT_ARGB)
            val cg = copy.createGraphics()
            cg.drawImage(target, 0, 0, null)
            cg.dispose()
            return BufferedImg(copy)
        }

        override fun release() {
            g2d.dispose()
        }
    }

    override fun decodeImage(bytes: ByteArray): AidokuCanvasImage? {
        if (bytes.isEmpty()) return null
        val read = ImageIO.read(bytes.inputStream()) ?: return null
        if (read.type == BufferedImage.TYPE_INT_ARGB) {
            return BufferedImg(read)
        }
        val argb = BufferedImage(read.width, read.height, BufferedImage.TYPE_INT_ARGB)
        val g = argb.createGraphics()
        g.drawImage(read, 0, 0, null)
        g.dispose()
        return BufferedImg(argb)
    }

    override fun newContext(width: Float, height: Float): AidokuCanvasContext? {
        val w = width.roundToInt()
        val h = height.roundToInt()
        if (w <= 0 || h <= 0 || w > 16_384 || h > 16_384) return null
        return BufferedCtx(BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB))
    }

    override fun newFont(name: String): Any = Font(name, Font.PLAIN, 12)

    override fun systemFont(weight: Int): Any {
        val style = if (weight >= 5) Font.BOLD else Font.PLAIN
        return Font(Font.SANS_SERIF, style, 12)
    }

    companion object {
        private fun toColor(r: Float, g: Float, b: Float, a: Float): Color {
            val ri = r.roundToInt().coerceIn(0, 255)
            val gi = g.roundToInt().coerceIn(0, 255)
            val bi = b.roundToInt().coerceIn(0, 255)
            val ai = (a * 255f).roundToInt().coerceIn(0, 255)
            return Color(ri, gi, bi, ai)
        }

        private fun toPath(ops: List<AidokuPathOp>): Path2D.Float {
            val p = Path2D.Float()
            for (op in ops) {
                when (op) {
                    is AidokuPathOp.MoveTo -> p.moveTo(op.x, op.y)
                    is AidokuPathOp.LineTo -> p.lineTo(op.x, op.y)
                    is AidokuPathOp.QuadTo -> p.quadTo(op.cpX, op.cpY, op.x, op.y)
                    is AidokuPathOp.CubicTo -> p.curveTo(op.cx1, op.cy1, op.cx2, op.cy2, op.x, op.y)
                    is AidokuPathOp.Arc -> {
                        val d = op.radius * 2f
                        val arc = Arc2D.Float(
                            op.x - op.radius,
                            op.y - op.radius,
                            d,
                            d,
                            Math.toDegrees(-op.startAngle.toDouble()).toFloat(),
                            Math.toDegrees(-op.sweepAngle.toDouble()).toFloat(),
                            Arc2D.OPEN,
                        )
                        p.append(arc, true)
                    }
                    is AidokuPathOp.Close -> p.closePath()
                }
            }
            return p
        }
    }
}
