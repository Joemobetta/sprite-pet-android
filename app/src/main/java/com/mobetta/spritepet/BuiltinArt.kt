package com.mobetta.spritepet

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint

/**
 * Draws the built-in placeholder pack in code: a 16x16 blob character on a
 * 6-column x 3-row sheet.
 *
 * Row 0 = idle (4 frames), row 1 = walk (6 frames), row 2 = react (4 frames).
 */
object BuiltinArt {
    const val COLS = 6
    const val ROWS = 3
    const val FRAME = 16
    const val PACK_NAME = "builtin-blob"
    const val PACK_SCALE = 4f

    private val OUTLINE = 0xFF172038.toInt()
    private val BODY = 0xFF3FA7FF.toInt()
    private val DARK = 0xFF2A7FE0.toInt()
    private val LIGHT = 0xFF9CDBFF.toInt()
    private val WHITE = 0xFFFFFFFF.toInt()
    private val PINK = 0xFFFF8FB1.toInt()
    private val SPARK = 0xFFFFE066.toInt()

    fun renderSheet(): Bitmap {
        val bmp = Bitmap.createBitmap(COLS * FRAME, ROWS * FRAME, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint().apply {
            isAntiAlias = false
            isFilterBitmap = false
            isDither = false
            style = Paint.Style.FILL
        }

        // Row 0: idle (bob slightly, blink on frame 2)
        val idleBob = intArrayOf(0, 0, 1, 0)
        for (f in 0 until 4) {
            drawBlob(
                c, p, f * FRAME, 0, bob = idleBob[f], blink = f == 2,
                wide = false, openMouth = false, lookRight = false, walk = false, phase = 0, sparkle = false
            )
        }
        // Row 1: walk (hop + alternating feet, looking right)
        for (f in 0 until 6) {
            drawBlob(
                c, p, f * FRAME, FRAME, bob = if (f % 2 == 0) 0 else -1, blink = false,
                wide = false, openMouth = false, lookRight = true, walk = true, phase = f, sparkle = false
            )
        }
        // Row 2: react (jump, wide eyes, open mouth, sparkles)
        val reactBob = intArrayOf(0, -2, -3, -1)
        for (f in 0 until 4) {
            drawBlob(
                c, p, f * FRAME, 2 * FRAME, bob = reactBob[f], blink = false,
                wide = true, openMouth = true, lookRight = false, walk = false, phase = 0,
                sparkle = f == 1 || f == 2
            )
        }
        return bmp
    }

    private fun insideBody(px: Int, py: Int, cy: Float): Boolean {
        val dx = (px + 0.5f - 8f) / 5.6f
        val dy = (py + 0.5f - cy) / 5.0f
        return dx * dx + dy * dy <= 1f
    }

    private fun rect(c: Canvas, p: Paint, ox: Int, oy: Int, x: Int, y: Int, w: Int, h: Int, color: Int) {
        p.color = color
        c.drawRect((ox + x).toFloat(), (oy + y).toFloat(), (ox + x + w).toFloat(), (oy + y + h).toFloat(), p)
    }

    private fun drawBlob(
        c: Canvas, p: Paint, ox: Int, oy: Int,
        bob: Int, blink: Boolean, wide: Boolean, openMouth: Boolean,
        lookRight: Boolean, walk: Boolean, phase: Int, sparkle: Boolean
    ) {
        // Feet first, so the body overlaps them when the blob hops.
        val baseRow = 13 + bob
        val leftTop = baseRow - (if (walk && phase % 2 == 1) 1 else 0)
        val rightTop = baseRow - (if (walk && phase % 2 == 0) 1 else 0)
        rect(c, p, ox, oy, 4, leftTop, 3, 2, OUTLINE)
        rect(c, p, ox, oy, 9, rightTop, 3, 2, OUTLINE)

        // Body
        val cy = 8.2f + bob
        for (y in 0 until FRAME) {
            for (x in 0 until FRAME) {
                if (!insideBody(x, y, cy)) continue
                val edge = !insideBody(x - 1, y, cy) || !insideBody(x + 1, y, cy) ||
                    !insideBody(x, y - 1, cy) || !insideBody(x, y + 1, cy)
                val hx = x + 0.5f - 6.2f
                val hy = y + 0.5f - (cy - 2f)
                val color = when {
                    edge -> OUTLINE
                    hx * hx + hy * hy <= 1.8f -> LIGHT
                    y >= cy + 3.2f -> DARK
                    else -> BODY
                }
                rect(c, p, ox, oy, x, y, 1, 1, color)
            }
        }

        // Face
        val eyeY = 7 + bob
        if (blink) {
            rect(c, p, ox, oy, 5, eyeY + 1, 2, 1, OUTLINE)
            rect(c, p, ox, oy, 9, eyeY + 1, 2, 1, OUTLINE)
        } else if (wide) {
            for (ex in intArrayOf(5, 9)) {
                rect(c, p, ox, oy, ex, eyeY - 1, 2, 3, WHITE)
                rect(c, p, ox, oy, ex, eyeY, 1, 2, OUTLINE)
            }
        } else {
            val lookX = if (lookRight) 1 else 0
            rect(c, p, ox, oy, 5, eyeY, 2, 2, WHITE)
            rect(c, p, ox, oy, 5 + lookX, eyeY + 1, 1, 1, OUTLINE)
            rect(c, p, ox, oy, 9, eyeY, 2, 2, WHITE)
            rect(c, p, ox, oy, 9 + lookX, eyeY + 1, 1, 1, OUTLINE)
        }
        // Cheeks
        rect(c, p, ox, oy, 4, eyeY + 3, 1, 1, PINK)
        rect(c, p, ox, oy, 11, eyeY + 3, 1, 1, PINK)
        // Mouth
        if (openMouth) {
            rect(c, p, ox, oy, 7, eyeY + 3, 2, 2, OUTLINE)
            rect(c, p, ox, oy, 7, eyeY + 4, 1, 1, PINK)
        } else {
            rect(c, p, ox, oy, 7, eyeY + 3, 2, 1, OUTLINE)
        }
        // Sparkles
        if (sparkle) {
            rect(c, p, ox, oy, 1, 4 + bob, 1, 1, SPARK)
            rect(c, p, ox, oy, 14, 2 + bob, 1, 1, SPARK)
            rect(c, p, ox, oy, 14, 9 + bob, 1, 1, SPARK)
        }
    }
}
