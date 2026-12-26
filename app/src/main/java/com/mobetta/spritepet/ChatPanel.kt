package com.mobetta.spritepet

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One chat message. from is "agent" (shown on the left) or "owner" (Joseph, shown on the right). */
data class ChatMsg(val id: String, val from: String, val text: String, val ts: Long)

/** Local chat history on the phone: files/chat_history.json, capped at 200 messages. */
object ChatStore {
    private const val FILE = "chat_history.json"
    const val CAP = 200

    fun load(ctx: Context): List<ChatMsg> {
        val f = File(ctx.filesDir, FILE)
        if (!f.isFile) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            val out = ArrayList<ChatMsg>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                val text = o.optString("text", "")
                if (id.isEmpty() || text.isEmpty()) continue
                out.add(ChatMsg(id, o.optString("from", "agent"), text, o.optLong("ts", 0L)))
            }
            out.takeLast(CAP)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(ctx: Context, msgs: List<ChatMsg>) {
        try {
            val arr = JSONArray()
            for (m in msgs.takeLast(CAP)) {
                arr.put(JSONObject().put("id", m.id).put("from", m.from).put("text", m.text).put("ts", m.ts))
            }
            File(ctx.filesDir, FILE).writeText(arr.toString())
        } catch (_: Exception) {
        }
    }
}

/**
 * Small chat window shown over the overlay when the bubble is tapped.
 * 16 sp text, dark ink on light bubbles; agent messages on the left, owner
 * messages on the right; text field + Send at the bottom, X to close.
 */
class ChatPanel(
    private val ctx: Context,
    private val onSend: (String) -> Unit,
    private val onClose: () -> Unit
) {
    private val density = ctx.resources.displayMetrics.density
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: LinearLayout? = null
    private var relayLine: TextView? = null
    private var msgBox: LinearLayout? = null
    private var scroll: ScrollView? = null
    private var input: EditText? = null
    private var added = false
    private var panelWidthDp = 340f
    private var panelHeightDp = 480f

    private fun dp(v: Float): Int = (v * density).toInt()

    private fun rounded(color: Int, stroke: Int = 0, strokeW: Int = 0, radius: Int = 14): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius * density
            if (stroke != 0) setStroke(dp(strokeW.toFloat()).coerceAtLeast(1), stroke)
        }

    private fun metrics() {
        val dm = ctx.resources.displayMetrics
        val sw = dm.widthPixels / density
        val sh = dm.heightPixels / density
        panelWidthDp = (sw - 24f).coerceAtMost(380f).coerceAtLeast(240f)
        panelHeightDp = (sh * 0.62f).coerceAtMost(560f).coerceAtLeast(260f)
    }

    private fun build() {
        if (root != null) return
        metrics()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background = rounded(0xFFF4F7FB.toInt(), stroke = 0xFF2A3A5C.toInt(), strokeW = 1, radius = 16)
            isFocusableInTouchMode = true
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    onClose()
                    true
                } else false
            }
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(ctx).apply {
            text = "Chat"
            textSize = 18f
            setTextColor(0xFF172038.toInt())
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val close = TextView(ctx).apply {
            text = "\u2715"
            textSize = 22f
            setTextColor(0xFF172038.toInt())
            contentDescription = "Close chat"
            setPadding(dp(12f), dp(2f), dp(12f), dp(8f))
            setOnClickListener { onClose() }
        }
        header.addView(close)
        card.addView(header)

        relayLine = TextView(ctx).apply {
            textSize = 14f
            setTextColor(0xFFB00020.toInt())
            setPadding(0, 0, 0, dp(4f))
        }
        card.addView(relayLine)

        val sc = ScrollView(ctx).apply { isFillViewport = true }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4f), 0, dp(4f))
        }
        sc.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        card.addView(sc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        scroll = sc
        msgBox = box

        val bottom = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, 0)
        }
        val et = EditText(ctx).apply {
            hint = "Type a message"
            textSize = 16f
            setTextColor(0xFF172038.toInt())
            setHintTextColor(0xFF5A6270.toInt())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 4
            minHeight = dp(46f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = rounded(0xFFFFFFFF.toInt(), stroke = 0xFF8A99B3.toInt(), strokeW = 1, radius = 10)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    submit()
                    true
                } else false
            }
        }
        bottom.addView(et, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8f) })
        val send = TextView(ctx).apply {
            text = "Send"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            background = rounded(0xFF2F6FED.toInt(), radius = 10)
            setOnClickListener { submit() }
        }
        bottom.addView(send)
        card.addView(bottom)
        input = et
        root = card
    }

    private fun submit() {
        val et = input ?: return
        val t = et.text.toString().trim()
        if (t.isEmpty()) return
        et.setText("")
        onSend(t)
    }

    /** Fill the panel with the last messages and the relay line; builds the UI on first use. */
    fun render(messages: List<ChatMsg>, relayOff: Boolean) {
        build()
        val rl = relayLine ?: return
        rl.text = if (relayOff) "relay off" else "relay on"
        rl.setTextColor(if (relayOff) 0xFFB00020.toInt() else 0xFF2E7D32.toInt())
        val box = msgBox ?: return
        box.removeAllViews()
        if (messages.isEmpty()) {
            val empty = TextView(ctx).apply {
                text = if (relayOff) "No messages yet. Messages stay on this phone while the relay is off." else "No messages yet."
                textSize = 16f
                setTextColor(0xFF3A465C.toInt())
                setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
            }
            box.addView(empty)
        }
        val maxW = (panelWidthDp * density * 0.78f).toInt()
        for (m in messages) {
            val mine = m.from == "owner"
            val tv = TextView(ctx).apply {
                text = m.text
                textSize = 16f
                setTextColor(0xFF172038.toInt())
                setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                background = rounded(
                    if (mine) 0xFFCDEBD3.toInt() else 0xFFFFFFFF.toInt(),
                    stroke = if (mine) 0xFF6FBF8B.toInt() else 0xFFB8C7DD.toInt(),
                    strokeW = 1,
                    radius = 14
                )
                maxWidth = maxW
            }
            box.addView(tv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = if (mine) Gravity.END else Gravity.START
                topMargin = dp(3f)
                bottomMargin = dp(3f)
            })
        }
        scroll?.post { scroll?.fullScroll(View.FOCUS_DOWN) }
    }

    fun show() {
        build()
        val r = root ?: return
        if (!added) {
            val lp = WindowManager.LayoutParams(
                dp(panelWidthDp),
                dp(panelHeightDp),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.CENTER
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            wm.addView(r, lp)
            added = true
        }
        val et = input
        if (et != null) {
            et.requestFocus()
            et.post {
                try {
                    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun destroy() {
        val r = root ?: return
        if (added) {
            try {
                wm.removeView(r)
            } catch (_: Exception) {
            }
            added = false
        }
        root = null
        msgBox = null
        scroll = null
        input = null
        relayLine = null
    }
}
