package com.mobetta.spritepet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.graphics.Typeface
import kotlin.math.abs

/**
 * The overlay view. It draws one frame of the active pack (nearest-neighbour
 * scaling, so pixel art stays crisp) and a speech bubble above it.
 *
 * Layout of the view:
 *
 *   [ pad |      speech bubble (slot)      | pad ]
 *   [ pad |             sprite             | pad ]
 *
 * The view is wider than the sprite so the bubble can overflow to the sides;
 * the sprite is always centered horizontally and sits at the bottom.
 */
class PetView(context: Context) : View(context) {

    interface Listener {
        /** Finger drag delta in screen pixels. */
        fun onPetDragBy(dx: Float, dy: Float)
        fun onPetDragEnd()
        fun onPetTap()
        /** A one-shot animation (react, or any loop=false animation) reached its last frame. */
        fun onPetOneShotEnd()
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density

    /** Horizontal padding around the sprite, inside the window. */
    val padPx: Float = 48f * density

    /** Height reserved above the sprite for the speech bubble. */
    val bubbleSlotPx: Float = 56f * density

    private var pack: SpritePack? = null
    private var spec: AnimSpec = AnimSpec(0, listOf(0), 8f, true)
    private var oneShot = false
    private var framePos = 0
    private var lastFrameNs = 0L
    private var clockOn = false
    private var finished = false
    private var sizeDp = 64f
    private var bubble = ""

    /** Resolved name of the animation that is playing now. */
    var animName: String = "idle"
        private set

    private val spritePaint = Paint().apply {
        isAntiAlias = false
        isFilterBitmap = false
        isDither = false
    }
    private val bubbleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xF7FFFFFF.toInt()
    }
    private val bubbleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFF172038.toInt()
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF172038.toInt()
        textSize = 13f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }
    private val ellipsisPaint = TextPaint(textPaint)
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val bubbleRect = RectF()
    private val pointerPath = Path()

    private val MAX_BUBBLE_LINES = 2
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var downTime = 0L
    private var dragging = false

    /** Width of the sprite in screen pixels. */
    val spriteWidthPx: Float get() = sizeDp * density

    /** Height of the sprite in screen pixels. */
    val spriteHeightPx: Float
        get() {
            val p = pack ?: return spriteWidthPx
            return spriteWidthPx * p.frameHeight.toFloat() / p.frameWidth.toFloat()
        }

    /** Window width in pixels (sprite + bubble overflow padding). */
    fun windowWidthPx(): Int = (spriteWidthPx + 2f * padPx).toInt()

    /** Window height in pixels (bubble slot + sprite). */
    fun windowHeightPx(): Int = (spriteHeightPx + bubbleSlotPx).toInt()

    fun setPack(pack: SpritePack) {
        this.pack = pack
        setAnimation("idle")
    }

    fun setSizeDp(dp: Float) {
        sizeDp = dp
        requestLayout()
        invalidate()
    }

    fun setBubble(text: String?) {
        val next = text ?: ""
        if (next != bubble) {
            bubble = next
            invalidate()
        }
    }

    /**
     * Switch animation. Unknown names fall back to idle. "react" always plays
     * once; any animation with loop=false plays once. "idle" always loops.
     */
    fun setAnimation(name: String) {
        val p = pack ?: return
        val (resolved, s) = p.resolve(name)
        val isReact = name.equals("react", ignoreCase = true)
        animName = resolved
        spec = s
        oneShot = resolved != "idle" && (isReact || !s.loop)
        framePos = 0
        lastFrameNs = 0L
        finished = false
        startClock()
        invalidate()
    }

    // ---- frame clock -------------------------------------------------------

    private val frameCallback = Choreographer.FrameCallback { frameTimeNs -> onFrame(frameTimeNs) }

    private fun startClock() {
        if (clockOn) return
        clockOn = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopClock() {
        if (!clockOn) return
        clockOn = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun onFrame(t: Long) {
        if (!clockOn) return
        if (lastFrameNs == 0L) lastFrameNs = t
        val frameDur = (1_000_000_000.0 / spec.fps).toLong().coerceAtLeast(1_000_000L)
        var changed = false
        while (t - lastFrameNs >= frameDur) {
            lastFrameNs += frameDur
            if (framePos + 1 < spec.frames.size) {
                framePos++
                changed = true
            } else if (!oneShot) {
                framePos = 0
                changed = true
            } else {
                if (!finished) {
                    finished = true
                    changed = true
                    // May call setAnimation() again (back to idle).
                    listener?.onPetOneShotEnd()
                }
                break
            }
        }
        if (changed) invalidate()
        if (clockOn) Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pack != null) startClock()
    }

    override fun onDetachedFromWindow() {
        stopClock()
        super.onDetachedFromWindow()
    }

    // ---- drawing -----------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        val p = pack ?: return
        val sw = spriteWidthPx
        val sh = spriteHeightPx
        val left = (width - sw) / 2f
        val top = height - sh

        val frameIdx = spec.frames.getOrElse(framePos) { spec.frames.first() }
        val col = (frameIdx % p.cols).coerceIn(0, p.cols - 1)
        val row = (frameIdx / p.cols).coerceIn(0, p.rows - 1)
        srcRect.set(col * p.frameWidth, row * p.frameHeight, (col + 1) * p.frameWidth, (row + 1) * p.frameHeight)
        dstRect.set(left.toInt(), top.toInt(), (left + sw).toInt(), (top + sh).toInt())
        canvas.drawBitmap(p.sheet, srcRect, dstRect, spritePaint)

        if (bubble.isNotEmpty()) drawBubble(canvas, left + sw / 2f, top - 3f * density)
    }

    private fun drawBubble(canvas: Canvas, cx: Float, bottom: Float) {
        val maxW = width - 10f * density
        if (maxW < 24f * density) return
        val lines = wrapText(bubble, maxW - 18f * density)
        val fm = textPaint.fontMetrics
        val lineH = (fm.descent - fm.ascent) + 1f * density
        val boxH = lines.size * lineH + 10f * density
        val widest = lines.maxOf { textPaint.measureText(it) }
        val boxW = (widest + 18f * density).coerceIn(24f * density, maxW)
        val l = (cx - boxW / 2f).coerceIn(4f * density, (width - 4f * density - boxW).coerceAtLeast(4f * density))
        val t = (bottom - boxH).coerceAtLeast(2f * density)
        bubbleRect.set(l, t, l + boxW, t + boxH)
        val r = 9f * density

        // Little pointer triangle under the bubble, aimed at the sprite.
        val tipX = cx.coerceIn(l + 12f * density, l + boxW - 12f * density)
        pointerPath.reset()
        pointerPath.moveTo(tipX - 5f * density, bubbleRect.bottom - 1f)
        pointerPath.lineTo(tipX, bubbleRect.bottom + 5f * density)
        pointerPath.lineTo(tipX + 5f * density, bubbleRect.bottom - 1f)
        pointerPath.close()
        canvas.drawPath(pointerPath, bubbleFill)

        canvas.drawRoundRect(bubbleRect, r, r, bubbleFill)
        canvas.drawRoundRect(bubbleRect, r, r, bubbleStroke)

        val maxTextW = boxW - 16f * density
        for ((i, line) in lines.withIndex()) {
            val shown = TextUtils.ellipsize(line, ellipsisPaint, maxTextW, TextUtils.TruncateAt.END).toString()
            val baseline = t + 5f * density - fm.ascent + i * lineH
            canvas.drawText(shown, l + boxW / 2f, baseline, textPaint)
        }
    }

    private fun wrapText(text: String, maxWidth: Float): List<String> {
        val out = ArrayList<String>()
        for (para in text.split('\n')) {
            val words = para.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            var line = ""
            for (word in words) {
                val cand = if (line.isEmpty()) word else "$line $word"
                if (line.isEmpty() || textPaint.measureText(cand) <= maxWidth) {
                    line = cand
                } else {
                    out.add(line)
                    line = word
                }
                if (out.size >= MAX_BUBBLE_LINES) break
            }
            if (out.size >= MAX_BUBBLE_LINES) break
            if (line.isNotEmpty()) out.add(line)
            if (out.size >= MAX_BUBBLE_LINES) break
        }
        return if (out.isEmpty()) listOf(text) else out.take(MAX_BUBBLE_LINES)
    }

    // ---- touch: drag to move, tap to react ---------------------------------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                downTime = event.eventTime
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    if (abs(event.rawX - downRawX) > touchSlop || abs(event.rawY - downRawY) > touchSlop) {
                        dragging = true
                    }
                }
                if (dragging) {
                    val dx = event.rawX - lastRawX
                    val dy = event.rawY - lastRawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    listener?.onPetDragBy(dx, dy)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    listener?.onPetDragEnd()
                } else if (event.eventTime - downTime < 400) {
                    listener?.onPetTap()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    listener?.onPetDragEnd()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
