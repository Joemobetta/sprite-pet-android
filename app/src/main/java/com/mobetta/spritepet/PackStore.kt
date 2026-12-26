package com.mobetta.spritepet

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Stores sprite packs in the app's private files dir:
 *
 *   files/packs/<pack-id>/sheet.png
 *   files/packs/<pack-id>/sprite.json
 *   files/packs/builtin/...            (generated at first run)
 *
 * The active pack id lives in SharedPreferences ("sprite_pet").
 */
object PackStore {
    const val PREFS = "sprite_pet"
    const val KEY_API = "api_key"
    const val KEY_API_ENABLED = "api_enabled"
    const val KEY_ACTIVE_PACK = "active_pack"
    const val KEY_ACTIVE_SOURCE = "active_source"
    const val KEY_ACTIVE_NAME = "active_name"
    const val KEY_SIZE_DP = "size_dp"
    const val KEY_POS_X = "pos_x"
    const val KEY_POS_Y = "pos_y"
    const val KEY_BUBBLE_SECONDS = "bubble_seconds"
    const val KEY_RELAY_ENABLED = "relay_enabled"
    const val KEY_RELAY_URL = "relay_url"
    const val KEY_DEVICE_ID = "device_id"
    const val KEY_DEVICE_KEY = "device_key"
    const val KEY_EYE_ON = "eye_on"
    const val KEY_EAR_ON = "ear_on"
    const val KEY_CAM_ON = "cam_on"
    const val KEY_AUDIO_MODE = "audio_mode"
    const val KEY_EAR_SECONDS = "ear_seconds"
    const val KEY_EYE_INTERVAL_MS = "eye_interval_ms"
    const val KEY_JPEG_QUALITY = "jpeg_quality"
    const val KEY_BUBBLE_WIDTH = "bubble_width_dp"
    const val KEY_BUBBLE_HEIGHT = "bubble_height_dp"
    const val KEY_BUBBLE_TEXT = "bubble_text_sp"
    const val KEY_BUBBLE_OPACITY = "bubble_opacity"
    const val KEY_BUBBLE_SECONDS_CHAT = "chat_bubble_seconds"
    const val KEY_BUBBLE_POSITION = "bubble_position"
    const val KEY_BUBBLE_DARK = "bubble_dark"

    const val AUDIO_MODE_DEVICE = "device"
    const val AUDIO_MODE_MIC = "mic"

    const val DEFAULT_RELAY_URL = "https://sprite-pet-relay.joemobetta.com"
    const val DEFAULT_DEVICE_ID = "android-1"
    /** Built-in device key for device android-1 so first connect needs no typing. */
    const val DEFAULT_DEVICE_KEY = "spk_device_nbNecxxOC07K1LilwysFB2sAKNKLRfw5"

    const val BUILTIN_ID = "builtin"
    const val MAX_SHEET_BYTES = 5 * 1024 * 1024
    const val MAX_JSON_BYTES = 256 * 1024
    const val MIN_SIZE_DP = 16f
    const val MAX_SIZE_DP = 320f

    private const val BUILTIN_JSON = """{
  "name": "builtin-blob",
  "image": "sheet.png",
  "frameWidth": 16,
  "frameHeight": 16,
  "scale": 4,
  "animations": {
    "idle":  {"row": 0, "frames": 4, "fps": 6,  "loop": true},
    "walk":  {"row": 1, "frames": 6, "fps": 10, "loop": true},
    "react": {"row": 2, "frames": 4, "fps": 10, "loop": false}
  }
}
"""

    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun packsDir(ctx: Context): File = File(ctx.applicationContext.filesDir, "packs")

    // ---- relay settings ----------------------------------------------------

    fun relayEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_RELAY_ENABLED, false)

    fun relayUrl(ctx: Context): String =
        prefs(ctx).getString(KEY_RELAY_URL, null)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_RELAY_URL

    fun deviceId(ctx: Context): String =
        prefs(ctx).getString(KEY_DEVICE_ID, null)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_DEVICE_ID

    fun deviceKey(ctx: Context): String =
        prefs(ctx).getString(KEY_DEVICE_KEY, null)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_DEVICE_KEY

    // ---- senses (eye, ear, camera) -----------------------------------------

    /** Screen frame interval in ms while the eye is on (default 1 frame per second). */
    fun eyeIntervalMs(ctx: Context): Int =
        prefs(ctx).getInt(KEY_EYE_INTERVAL_MS, 1000).coerceIn(500, 5000)

    /** JPEG quality for screen and camera frames (default 60). */
    fun jpegQuality(ctx: Context): Int = prefs(ctx).getInt(KEY_JPEG_QUALITY, 60).coerceIn(30, 90)

    /** Default clip length for listen in seconds (2-15, default 5). */
    fun earSeconds(ctx: Context): Int = prefs(ctx).getInt(KEY_EAR_SECONDS, 5).coerceIn(2, 15)

    /** "device" = device sound capture (Android 10+), "mic" = phone microphone. */
    fun audioMode(ctx: Context): String {
        val m = prefs(ctx).getString(KEY_AUDIO_MODE, AUDIO_MODE_DEVICE)
        return if (m == AUDIO_MODE_MIC) AUDIO_MODE_MIC else AUDIO_MODE_DEVICE
    }

    // ---- chat bubble settings (v1.4.0) ------------------------------------

    fun bubbleWidthDp(ctx: Context): Float = prefs(ctx).getFloat(KEY_BUBBLE_WIDTH, 220f).coerceIn(120f, 600f)
    fun bubbleHeightDp(ctx: Context): Float = prefs(ctx).getFloat(KEY_BUBBLE_HEIGHT, 160f).coerceIn(60f, 700f)
    fun bubbleTextSp(ctx: Context): Float = prefs(ctx).getFloat(KEY_BUBBLE_TEXT, 16f).coerceIn(11f, 32f)
    fun bubbleOpacity(ctx: Context): Float = prefs(ctx).getFloat(KEY_BUBBLE_OPACITY, 0.95f).coerceIn(0.3f, 1f)
    fun bubbleSeconds(ctx: Context): Float = prefs(ctx).getFloat(KEY_BUBBLE_SECONDS_CHAT, 12f).coerceIn(2f, 120f)
    fun bubblePosition(ctx: Context): String =
        if (prefs(ctx).getString(KEY_BUBBLE_POSITION, "top") == "bottom") "bottom" else "top"
    fun bubbleDark(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BUBBLE_DARK, false)

    fun bubbleSettings(ctx: Context): JSONObject = JSONObject()
        .put("width", bubbleWidthDp(ctx).toDouble())
        .put("height", bubbleHeightDp(ctx).toDouble())
        .put("textSize", bubbleTextSp(ctx).toDouble())
        .put("opacity", bubbleOpacity(ctx).toDouble())
        .put("seconds", bubbleSeconds(ctx).toDouble())
        .put("position", bubblePosition(ctx))
        .put("dark", bubbleDark(ctx))

    /** Apply optional fields from the "bubble" command; wrong types are ignored, numbers are clamped. */
    fun applyBubble(ctx: Context, args: JSONObject): JSONObject {
        val e = prefs(ctx).edit()
        if (args.has("width") && !args.isNull("width")) e.putFloat(KEY_BUBBLE_WIDTH, args.optDouble("width", bubbleWidthDp(ctx).toDouble()).toFloat().coerceIn(120f, 600f))
        if (args.has("height") && !args.isNull("height")) e.putFloat(KEY_BUBBLE_HEIGHT, args.optDouble("height", bubbleHeightDp(ctx).toDouble()).toFloat().coerceIn(60f, 700f))
        if (args.has("textSize") && !args.isNull("textSize")) e.putFloat(KEY_BUBBLE_TEXT, args.optDouble("textSize", bubbleTextSp(ctx).toDouble()).toFloat().coerceIn(11f, 32f))
        if (args.has("opacity") && !args.isNull("opacity")) e.putFloat(KEY_BUBBLE_OPACITY, args.optDouble("opacity", bubbleOpacity(ctx).toDouble()).toFloat().coerceIn(0.3f, 1f))
        if (args.has("seconds") && !args.isNull("seconds")) e.putFloat(KEY_BUBBLE_SECONDS_CHAT, args.optDouble("seconds", bubbleSeconds(ctx).toDouble()).toFloat().coerceIn(2f, 120f))
        val pos = args.optString("position", "")
        if (pos == "top" || pos == "bottom") e.putString(KEY_BUBBLE_POSITION, pos)
        if (args.has("dark") && !args.isNull("dark")) {
            val d = args.opt("dark")
            if (d is Boolean) e.putBoolean(KEY_BUBBLE_DARK, d)
        }
        e.apply()
        return bubbleSettings(ctx)
    }

    fun packDir(ctx: Context, id: String): File = File(packsDir(ctx), id)

    /** Random API key, made once and kept. */
    fun apiKey(ctx: Context): String {
        val p = prefs(ctx)
        p.getString(KEY_API, null)?.let { if (it.isNotBlank()) return it }
        val bytes = ByteArray(20)
        java.security.SecureRandom().nextBytes(bytes)
        val key = bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
        p.edit().putString(KEY_API, key).apply()
        return key
    }

    /** Generate the built-in placeholder pack on first run. */
    @Synchronized
    fun ensureBuiltin(ctx: Context) {
        val dir = packDir(ctx, BUILTIN_ID)
        val png = File(dir, "sheet.png")
        val json = File(dir, "sprite.json")
        if (!png.isFile || png.length() == 0L || !json.isFile || json.length() == 0L) {
            dir.mkdirs()
            val bmp = BuiltinArt.renderSheet()
            png.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            json.writeText(BUILTIN_JSON)
        }
        val p = prefs(ctx)
        if (p.getString(KEY_ACTIVE_PACK, null) == null) {
            p.edit()
                .putString(KEY_ACTIVE_PACK, BUILTIN_ID)
                .putString(KEY_ACTIVE_SOURCE, "builtin")
                .putString(KEY_ACTIVE_NAME, BuiltinArt.PACK_NAME)
                .apply()
        }
        if (!p.contains(KEY_SIZE_DP)) {
            p.edit().putFloat(KEY_SIZE_DP, BuiltinArt.FRAME * BuiltinArt.PACK_SCALE).apply()
        }
    }

    fun activeId(ctx: Context): String {
        val id = prefs(ctx).getString(KEY_ACTIVE_PACK, null) ?: BUILTIN_ID
        val ok = File(packDir(ctx, id), "sprite.json").isFile && File(packDir(ctx, id), "sheet.png").isFile
        return if (ok) id else BUILTIN_ID
    }

    fun activeSource(ctx: Context): String {
        if (activeId(ctx) == BUILTIN_ID) return "builtin"
        return prefs(ctx).getString(KEY_ACTIVE_SOURCE, null) ?: "unknown"
    }

    fun activeName(ctx: Context): String {
        if (activeId(ctx) == BUILTIN_ID) return prefs(ctx).getString(KEY_ACTIVE_NAME, null) ?: BuiltinArt.PACK_NAME
        return prefs(ctx).getString(KEY_ACTIVE_NAME, null) ?: activeId(ctx)
    }

    fun activeSizeDp(ctx: Context): Float =
        prefs(ctx).getFloat(KEY_SIZE_DP, BuiltinArt.FRAME * BuiltinArt.PACK_SCALE)
            .coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)

    fun load(ctx: Context, id: String): SpritePack {
        val dir = packDir(ctx, id)
        val jsonText = File(dir, "sprite.json").readText()
        val sheet = BitmapFactory.decodeFile(File(dir, "sheet.png").absolutePath)
            ?: throw PackException("sheet.png could not be decoded")
        return SpritePack.parse(id, jsonText, sheet)
    }

    fun loadActive(ctx: Context): SpritePack {
        ensureBuiltin(ctx)
        val id = activeId(ctx)
        return try {
            load(ctx, id)
        } catch (e: Exception) {
            if (id != BUILTIN_ID) load(ctx, BUILTIN_ID) else throw e
        }
    }

    /**
     * Validate a pack (JSON + sheet bytes), save it in the files dir and make it
     * the active pack. Old packs are deleted, the built-in one is kept.
     *
     * @throws PackException when the pack is invalid or too large
     */
    @Synchronized
    fun install(ctx: Context, jsonText: String, sheetBytes: ByteArray, source: String): SpritePack {
        if (sheetBytes.isEmpty()) throw PackException("sheet.png is empty")
        if (sheetBytes.size > MAX_SHEET_BYTES) throw PackException("sheet.png is larger than 5 MB")
        if (jsonText.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) throw PackException("sprite.json is larger than 256 KB")
        val bmp = BitmapFactory.decodeByteArray(sheetBytes, 0, sheetBytes.size)
            ?: throw PackException("sheet.png is not a valid image")
        val parsed = SpritePack.parse("candidate", jsonText, bmp)

        val id = sanitize(parsed.name) + "-" + java.lang.Long.toString(System.currentTimeMillis(), 36)
        val dir = packDir(ctx, id)
        if (!dir.mkdirs()) throw PackException("could not create the pack folder")
        File(dir, "sheet.png").writeBytes(sheetBytes)
        File(dir, "sprite.json").writeText(jsonText)

        val sizeDp = parsed.defaultSizeDp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)
        prefs(ctx).edit()
            .putString(KEY_ACTIVE_PACK, id)
            .putString(KEY_ACTIVE_SOURCE, source)
            .putString(KEY_ACTIVE_NAME, parsed.name)
            .putFloat(KEY_SIZE_DP, sizeDp)
            .apply()

        packsDir(ctx).listFiles()?.forEach {
            if (it.isDirectory && it.name != BUILTIN_ID && it.name != id) it.deleteRecursively()
        }
        return load(ctx, id)
    }

    private fun sanitize(name: String): String {
        val s = name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-')
        return s.ifEmpty { "pack" }.take(24)
    }

    internal fun sizeToProgress(dp: Float): Int =
        ((dp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP) - MIN_SIZE_DP).roundToInt())

    internal fun progressToSize(progress: Int): Float = (MIN_SIZE_DP + progress).coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)
}
