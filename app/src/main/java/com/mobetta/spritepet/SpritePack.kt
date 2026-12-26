package com.mobetta.spritepet

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/** Error raised for a bad sprite pack (shown to the user / returned by the API). */
class PackException(message: String) : Exception(message)

/**
 * One animation of a sprite pack.
 *
 * @param row row in the sheet (0-based, top to bottom)
 * @param frames global frame indices (row * cols + col), in play order
 * @param fps frames per second
 * @param loop true = repeat forever, false = play once
 */
data class AnimSpec(
    val row: Int,
    val frames: List<Int>,
    val fps: Float,
    val loop: Boolean
)

/**
 * A parsed sprite pack: one sheet bitmap plus its animations.
 * See README.md for the sprite.json schema.
 */
class SpritePack(
    val id: String,
    val name: String,
    val sheet: Bitmap,
    val frameWidth: Int,
    val frameHeight: Int,
    val scale: Float,
    val animations: LinkedHashMap<String, AnimSpec>
) {
    val cols: Int = maxOf(1, sheet.width / frameWidth)
    val rows: Int = maxOf(1, sheet.height / frameHeight)

    /** Default on-screen width of the sprite in dp. */
    val defaultSizeDp: Float get() = (frameWidth * scale * 100f).roundToInt() / 100f

    /** Exact (case-insensitive) lookup. Returns null when the pack does not define it. */
    fun find(name: String): AnimSpec? = animations[name.lowercase(Locale.ROOT)]

    /**
     * Resolve a requested animation. Unknown names fall back to "idle",
     * then to the first animation, then to a single static frame.
     */
    fun resolve(name: String): Pair<String, AnimSpec> {
        val key = name.lowercase(Locale.ROOT)
        animations[key]?.let { return key to it }
        animations["idle"]?.let { return "idle" to it }
        animations.entries.firstOrNull()?.let { return it.key to it.value }
        return "idle" to AnimSpec(0, listOf(0), 8f, true)
    }

    /** JSON summary used by GET /state and POST /pack. */
    fun summary(): JSONObject {
        val o = JSONObject()
        o.put("name", name)
        o.put("frameWidth", frameWidth)
        o.put("frameHeight", frameHeight)
        o.put("scale", round2(scale))
        o.put("sheetWidth", sheet.width)
        o.put("sheetHeight", sheet.height)
        o.put("columns", cols)
        o.put("rows", rows)
        o.put("defaultSizeDp", defaultSizeDp)
        val a = JSONObject()
        for ((key, spec) in animations) {
            val ao = JSONObject()
            ao.put("row", spec.row)
            val colsList = spec.frames.map { it % cols }
            if (colsList == (0 until colsList.size).toList()) {
                ao.put("frames", colsList.size)
            } else {
                val arr = JSONArray()
                for (c in colsList) arr.put(c)
                ao.put("frames", arr)
            }
            ao.put("fps", round2(spec.fps))
            ao.put("loop", spec.loop)
            a.put(key, ao)
        }
        o.put("animations", a)
        return o
    }

    companion object {
        /**
         * Parse sprite.json. Tolerant: missing fields get sensible defaults,
         * out-of-range values are clamped.
         *
         * @throws PackException when the JSON or the frame size is unusable
         */
        fun parse(id: String, jsonText: String, sheet: Bitmap): SpritePack {
            val text = jsonText.trim().removePrefix("\uFEFF")
            if (text.isEmpty()) throw PackException("sprite.json is empty")
            val root = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw PackException("sprite.json is not a valid JSON object: ${e.message}")
            }

            val fw = root.optInt("frameWidth", 0)
            val fh = root.optInt("frameHeight", 0)
            if (fw <= 0 || fh <= 0) {
                throw PackException("sprite.json must have positive frameWidth and frameHeight")
            }
            if (fw > sheet.width || fh > sheet.height) {
                throw PackException(
                    "frameWidth/frameHeight ($fw x $fh) is larger than the sheet (${sheet.width} x ${sheet.height})"
                )
            }
            val cols = sheet.width / fw
            val rows = sheet.height / fh
            val name = root.optString("name", "").trim().ifEmpty { "unnamed" }
            val rawScale = root.optDouble("scale", 3.0)
            val scale = (if (rawScale.isNaN() || rawScale <= 0.0) 3.0 else rawScale)
                .toFloat().coerceIn(0.5f, 16f)

            val anims = LinkedHashMap<String, AnimSpec>()
            val animsObj = root.optJSONObject("animations")
            if (animsObj != null) {
                val keys = animsObj.keys()
                while (keys.hasNext()) {
                    val rawName = keys.next()
                    val key = rawName.trim().lowercase(Locale.ROOT)
                    if (key.isEmpty()) continue
                    val o = animsObj.optJSONObject(rawName) ?: continue
                    val row = o.optInt("row", 0).coerceIn(0, rows - 1)
                    val frames = ArrayList<Int>()
                    when (val framesJson = o.opt("frames")) {
                        is JSONArray -> {
                            for (i in 0 until framesJson.length()) {
                                val c = framesJson.optInt(i, -1)
                                if (c in 0 until cols) frames.add(row * cols + c)
                            }
                        }
                        is Number -> {
                            val count = framesJson.toInt().coerceIn(1, cols)
                            for (c in 0 until count) frames.add(row * cols + c)
                        }
                    }
                    if (frames.isEmpty()) {
                        for (c in 0 until cols) frames.add(row * cols + c)
                    }
                    val rawFps = o.optDouble("fps", 8.0)
                    val fps = (if (rawFps.isNaN() || rawFps <= 0.0) 8.0 else rawFps)
                        .toFloat().coerceIn(1f, 60f)
                    val loop = o.optBoolean("loop", true)
                    anims[key] = AnimSpec(row, frames, fps, loop)
                }
            }
            return SpritePack(id, name, sheet, fw, fh, scale, anims)
        }

        private fun round2(v: Float): Double = (v * 100.0).roundToInt() / 100.0
    }
}

internal fun round1(v: Float): Double = (v * 10.0).roundToInt() / 10.0
