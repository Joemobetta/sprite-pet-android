package com.mobetta.spritepet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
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
 * scaling, so pixel art stays crisp) and a rounded speech / chat bubble.
 *
 * Layout of the view (bubble position "top"):
 *
 *   [ pad |      bubble slot (above)       | pad ]
 *   [ pad |             sprite             | pad ]
 *
 * With position "bottom" the bubble slot is below the sprite instead.
 * The window grows and shrinks with the bubble, the sprite always stays at
 * the same screen position because the service offsets the window.
 */
class PetView(context: Context) : View(context) {

    interface Listener {
        /** Finger drag delta in screen pixels. */
        fun onPetDragBy(dx: Float, dy: Float)
        fun onPetDragEnd()
        fun onPetTap()
        /** Quick second tap on the pet: open the chat text field. */
        fun onPetDoubleTap()
        /** A one-shot animation (react, or any loop=false animation) reached its last frame. */
        fun onPetOneShotEnd()
        /** One of the small sense buttons ("eye", "ear", "camera") was tapped. */
        fun onSenseTap(kind: String)
        /** The chat bubble was tapped: open the chat panel. */
        fun onBubbleTap()
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density

    /** Minimum horizontal padding around the sprite, inside the window. */
    val padPx: Float = 48f * density

    /** Slot above the sprite when only a short say bubble (or the sense buttons) needs room. */
    private val saySlotPx: Float = 56f * density
    private val buttonsPx: Float = 26f * density

    private var pack: SpritePack? = null
    private var spec: AnimSpec = AnimSpec(0, listOf(0), 8f, true)
    private var oneShot = false
    private var framePos = 0
    private var lastFrameNs = 0L
    private var clockOn = false
    private var finished = false
    private var sizeDp = 64f

    private var bubble = ""
    private var bubbleIsChat = false

    // Bubble style (set by the service from PackStore; changed by the "bubble" command).
    private var bubbleWpx = 220f * density
    private var bubbleHpx = 160f * density
    private var bubbleTextSizePx = 16f * density
    private var bubbleOpacity = 0.95f
    private var bubbleAtBottom = false
    private var bubbleDark = false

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
        textSize = 16f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }
    private val ellipsisPaint = TextPaint(textPaint)
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val bubbleRect = RectF()
    private val pointerPath = Path()

    // Senses: three small buttons at the top of the view and a dot on the pet when any is on.
    private var senseEye = false
    private var senseEar = false
    private var senseCam = false
    private var pressedSense = -1
    private var pressedBubble = false
    private val senseRects = Array(3) { RectF() }
    private val senseFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val senseText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFFFF3B30.toInt() }
    private val dotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFFFFFFFF.toInt()
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var downTime = 0L
    private var dragging = false
    private val pendingTap = Runnable {
        pendingTapSet = false
        listener?.onPetTap()
    }
    private var pendingTapSet = false

    private fun cancelPendingTap() {
        if (pendingTapSet) {
            removeCallbacks(pendingTap)
            pendingTapSet = false
        }
    }

    /** Width of the sprite in screen pixels. */
    val spriteWidthPx: Float get() = sizeDp * density

    /** Height of the sprite in screen pixels. */
    val spriteHeightPx: Float
        get() {
            val p = pack ?: return spriteWidthPx
            return spriteWidthPx * p.frameHeight.toFloat() / p.frameWidth.toFloat()
        }

    private fun bubbleVisible(): Boolean = bubble.isNotEmpty()

    private fun chatSlotPx(): Float = maxOf(bubbleHpx + 14f * density, saySlotPx)

    /** Space reserved in the window above the sprite (sense buttons and/or top bubble). */
    val topSlotPx: Float
        get() = when {
            bubbleAtBottom -> buttonsPx
            bubbleVisible() && bubbleIsChat -> chatSlotPx()
            else -> saySlotPx
        }

    /** Space reserved in the window below the sprite (bottom bubble). */
    val bottomSlotPx: Float
        get() = if (bubbleAtBottom && bubbleVisible()) maxOf(bubbleHpx + 14f * density, 8f * density) else 0f

    /** Window width in pixels (sprite plus room for the bubble / padding). */
    fun windowWidthPx(): Int {
        val spriteWin = (spriteWidthPx + 2f * padPx).toInt()
        val bubbleWin = if (bubbleVisible()) (bubbleWpx + 8f * density).toInt() else 0
        return maxOf(spriteWin, bubbleWin)
    }

    /** Window height in pixels (top slot + sprite + bottom slot). */
    fun windowHeightPx(): Int = (topSlotPx + spriteHeightPx + bottomSlotPx).toInt()

    /** Horizontal offset from the sprite's left edge to the window's left edge. */
    val offsetPx: Float get() = (windowWidthPx() - spriteWidthPx) / 2f

    fun setPack(pack: SpritePack) {
        this.pack = pack
        setAnimation("idle")
    }

    fun setSizeDp(dp: Float) {
        sizeDp = dp
        requestLayout()
        invalidate()
    }

    /** Show text in the bubble. chat=true allows multiple lines up to the bubble height. */
    fun setBubble(text: String?, chat: Boolean = false) {
        val next = text ?: ""
        val nextChat = if (next.isEmpty()) false else chat
        if (next != bubble || nextChat != bubbleIsChat) {
            bubble = next
            bubbleIsChat = nextChat
            if (next.isEmpty()) bubbleRect.setEmpty()
            requestLayout()
            invalidate()
        }
    }

    /** Apply bubble size/text/opacity/position/colour settings. */
    fun setBubbleStyle(widthDp: Float, heightDp: Float, textSp: Float, opacity: Float, position: String, dark: Boolean) {
        val w = widthDp * density
        val h = heightDp * density
        val ts = textSp * density
        val op = opacity.coerceIn(0.3f, 1f)
        val bot = position == "bottom"
        if (w != bubbleWpx || h != bubbleHpx || ts != bubbleTextSizePx || op != bubbleOpacity ||
            bot != bubbleAtBottom || dark != bubbleDark
        ) {
            bubbleWpx = w
            bubbleHpx = h
            bubbleTextSizePx = ts
            bubbleOpacity = op
            bubbleAtBottom = bot
            bubbleDark = dark
            requestLayout()
            invalidate()
        }
    }

    /** Current state of the three senses; draws the buttons and the on-pet dot. */
    fun setSenseState(eye: Boolean, ear: Boolean, cam: Boolean) {
        if (eye != senseEye || ear != senseEar || cam != senseCam) {
            senseEye = eye
            senseEar = ear
            senseCam = cam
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
        cancelPendingTap()
        stopClock()
        super.onDetachedFromWindow()
    }

    // ---- drawing -----------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        val p = pack ?: return
        val sw = spriteWidthPx
        val sh = spriteHeightPx
        val left = (width - sw) / 2f
        val top = height - bottomSlotPx - sh

        val frameIdx = spec.frames.getOrElse(framePos) { spec.frames.first() }
        val col = (frameIdx % p.cols).coerceIn(0, p.cols - 1)
        val row = (frameIdx / p.cols).coerceIn(0, p.rows - 1)
        srcRect.set(col * p.frameWidth, row * p.frameHeight, (col + 1) * p.frameWidth, (row + 1) * p.frameHeight)
        dstRect.set(left.toInt(), top.toInt(), (left + sw).toInt(), (top + sh).toInt())
        canvas.drawBitmap(p.sheet, srcRect, dstRect, spritePaint)

        if (bubble.isNotEmpty()) drawBubble(canvas, left + sw / 2f, top, top + sh) else bubbleRect.setEmpty()

        // A small red dot on the pet whenever any sense is on.
        if (senseEye || senseEar || senseCam) {
            val cx = left + sw - 5f * density
            val cy = top + 5f * density
            canvas.drawCircle(cx, cy, 5f * density, dotFill)
            canvas.drawCircle(cx, cy, 5f * density, dotStroke)
        }

        drawSenseButtons(canvas)
    }

    private val senseLabels = arrayOf("eye", "ear", "cam")
    private val senseKinds = arrayOf("eye", "ear", "camera")
    private val senseActiveColors = intArrayOf(0xFF3FA7FF.toInt(), 0xFFFFB84D.toInt(), 0xFFB58CFF.toInt())

    private fun drawSenseButtons(canvas: Canvas) {
        val bw = 36f * density
        val bh = 20f * density
        val gap = 4f * density
        val total = bw * 3f + gap * 2f
        val startX = ((width - total) / 2f).coerceAtLeast(2f * density)
        val topY = 2f * density
        val active = booleanArrayOf(senseEye, senseEar, senseCam)
        for (i in 0..2) {
            val l = startX + i * (bw + gap)
            senseRects[i].set(l, topY, l + bw, topY + bh)
            val on = active[i]
            val pressed = pressedSense == i
            senseFill.color = if (on) senseActiveColors[i] else if (pressed) 0xE624304D.toInt() else 0xCC172038.toInt()
            canvas.drawRoundRect(senseRects[i], bh / 2f, bh / 2f, senseFill)
            if (!on) {
                senseFill.style = Paint.Style.STROKE
                senseFill.strokeWidth = 1.2f * density
                senseFill.color = 0x993FA7FF.toInt()
                canvas.drawRoundRect(senseRects[i], bh / 2f, bh / 2f, senseFill)
                senseFill.style = Paint.Style.FILL
            }
            senseText.color = if (on) 0xFF172038.toInt() else 0xFFD7E3F4.toInt()
            val fm = senseText.fontMetrics
            val baseline = senseRects[i].centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(senseLabels[i], senseRects[i].centerX(), baseline, senseText)
        }
    }

    private fun drawBubble(canvas: Canvas, cx: Float, spriteTop: Float, spriteBottom: Float) {
        val maxBoxW = minOf(bubbleWpx, width - 8f * density)
        if (maxBoxW < 24f * density) return
        textPaint.textSize = bubbleTextSizePx
        textPaint.textAlign = if (bubbleIsChat) Paint.Align.LEFT else Paint.Align.CENTER
        ellipsisPaint.textSize = bubbleTextSizePx
        val fm = textPaint.fontMetrics
        val lineH = (fm.descent - fm.ascent) + 2f * density
        val maxLines = if (bubbleIsChat) {
            ((bubbleHpx - 10f * density) / lineH).toInt().coerceIn(1, 16)
        } else 2
        val lines = wrapText(bubble, maxBoxW - 20f * density, maxLines)
        if (lines.isEmpty()) return
        val boxH = minOf(lines.size * lineH + 10f * density, maxOf(bubbleHpx, 10f * density + lineH))
        val widest = lines.maxOf { textPaint.measureText(it) }
        val boxW = (widest + 20f * density).coerceIn(minOf(40f * density, maxBoxW), maxBoxW)
        val l = (cx - boxW / 2f).coerceIn(4f * density, (width - 4f * density - boxW).coerceAtLeast(4f * density))
        val t = if (bubbleAtBottom) {
            (spriteBottom + 9f * density).coerceAtMost((height - boxH - 2f * density).coerceAtLeast(2f * density))
        } else {
            (spriteTop - 9f * density - boxH).coerceAtLeast(buttonsPx + 1f * density)
        }
        bubbleRect.set(l, t, l + boxW, t + boxH)
        val r = 10f * density

        val alpha = (bubbleOpacity.coerceIn(0.3f, 1f) * 255f).toInt()
        bubbleFill.color = if (bubbleDark) Color.argb(alpha, 0x17, 0x20, 0x38) else Color.argb(alpha, 0xFF, 0xFF, 0xFF)
        bubbleStroke.color = if (bubbleDark) 0xFF9FB0C9.toInt() else 0xFF172038.toInt()
        textPaint.color = if (bubbleDark) 0xFFF2F6FF.toInt() else 0xFF172038.toInt()

        // Little pointer aimed at the sprite: below the box for position top, above it for bottom.
        val tipX = cx.coerceIn(l + 14f * density, l + boxW - 14f * density)
        pointerPath.reset()
        if (bubbleAtBottom) {
            pointerPath.moveTo(tipX - 5f * density, bubbleRect.top + 1f)
            pointerPath.lineTo(tipX, bubbleRect.top - 5f * density)
            pointerPath.lineTo(tipX + 5f * density, bubbleRect.top + 1f)
        } else {
            pointerPath.moveTo(tipX - 5f * density, bubbleRect.bottom - 1f)
            pointerPath.lineTo(tipX, bubbleRect.bottom + 5f * density)
            pointerPath.lineTo(tipX + 5f * density, bubbleRect.bottom - 1f)
        }
        pointerPath.close()
        canvas.drawPath(pointerPath, bubbleFill)

        canvas.drawRoundRect(bubbleRect, r, r, bubbleFill)
        canvas.drawRoundRect(bubbleRect, r, r, bubbleStroke)

        val maxTextW = boxW - 16f * density
        for ((i, line) in lines.withIndex()) {
            val baseline = t + 5f * density - fm.ascent + i * lineH
            if (bubbleIsChat) {
                val shown = TextUtils.ellipsize(line, ellipsisPaint, maxTextW, TextUtils.TruncateAt.END).toString()
                canvas.drawText(shown, l + 10f * density, baseline, textPaint)
            } else {
                val shown = TextUtils.ellipsize(line, ellipsisPaint, maxTextW, TextUtils.TruncateAt.END).toString()
                canvas.drawText(shown, l + boxW / 2f, baseline, textPaint)
            }
        }
    }

    /**
     * Wrap text into lines no wider than maxWidth. For chat bubbles more lines
     * than maxLines are cut from the top, so the newest line is always shown.
     */
    private fun wrapText(text: String, maxWidth: Float, maxLines: Int): List<String> {
        val all = ArrayList<String>()
        for (para in text.split('\n')) {
            val words = para.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            var line = ""
            for (word in words) {
                val cand = if (line.isEmpty()) word else "$line $word"
                if (line.isEmpty() || textPaint.measureText(cand) <= maxWidth) {
                    line = cand
                } else {
                    all.add(line)
                    line = word
                }
            }
            if (line.isNotEmpty()) all.add(line)
        }
        if (all.isEmpty()) return listOf(text)
        return if (all.size > maxLines) all.subList(all.size - maxLines, all.size) else all
    }

    // ---- touch: drag to move, single tap to react, double tap for chat -----
    // A single tap waits one double-tap timeout, so a double tap does not
    // also count as a tap. Drag cancels the pending tap.

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                for (i in 0..2) {
                    if (senseRects[i].contains(event.x, event.y)) {
                        pressedSense = i
                        return true
                    }
                }
                if (bubble.isNotEmpty() && bubbleRect.contains(event.x, event.y)) {
                    pressedBubble = true
                    return true
                }
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                downTime = event.eventTime
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressedSense >= 0 || pressedBubble) return true
                if (!dragging) {
                    if (abs(event.rawX - downRawX) > touchSlop || abs(event.rawY - downRawY) > touchSlop) {
                        dragging = true
                        cancelPendingTap()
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
                if (pressedSense >= 0) {
                    val i = pressedSense
                    pressedSense = -1
                    if (senseRects[i].contains(event.x, event.y)) listener?.onSenseTap(senseKinds[i])
                    invalidate()
                    return true
                }
                if (pressedBubble) {
                    pressedBubble = false
                    if (bubbleRect.contains(event.x, event.y)) listener?.onBubbleTap()
                    return true
                }
                if (dragging) {
                    dragging = false
                    listener?.onPetDragEnd()
                } else if (event.eventTime - downTime < 400) {
                    if (pendingTapSet) {
                        cancelPendingTap()
                        listener?.onPetDoubleTap()
                    } else {
                        pendingTapSet = true
                        postDelayed(pendingTap, ViewConfiguration.getDoubleTapTimeout().toLong())
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (pressedSense >= 0) {
                    pressedSense = -1
                    invalidate()
                    return true
                }
                if (pressedBubble) {
                    pressedBubble = false
                    return true
                }
                cancelPendingTap()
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
