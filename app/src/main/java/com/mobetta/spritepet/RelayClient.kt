package com.mobetta.spritepet

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Polls the Cloudflare relay Worker while the overlay service runs. Each poll
 * takes queued commands, runs them through the same SpriteServer.Api as the
 * local server, posts the result back and reports the sprite state.
 */
class RelayClient(
    private val ctx: Context,
    private val api: SpriteServer.Api,
    private val senses: SenseManager?,
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    private val baseUrl: String get() = PackStore.relayUrl(ctx)
    private val deviceId: String get() = PackStore.deviceId(ctx)
    private val deviceKey: String get() = PackStore.deviceKey(ctx)

    fun start() {
        if (running.get()) return
        running.set(true)
        thread = Thread({ loop() }, "sprite-relay").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        thread?.interrupt()
        thread = null
        onStatus("Relay: off")
    }

    private fun loop() {
        var backoff = 2000L
        var lastStateAt = 0L
        onStatus("Relay: connecting…")
        while (running.get()) {
            var sleepMs = 2000L
            try {
                if (baseUrl.isEmpty() || deviceKey.isEmpty()) {
                    throw ApiException(400, "relay URL or device key is empty")
                }
                val poll = request("GET", "/phone/poll?deviceId=${enc(deviceId)}", null)
                    ?: throw ApiException(502, "empty reply from relay")
                if (!poll.optBoolean("ok", false)) {
                    throw ApiException(400, poll.optString("error", "relay rejected the poll"))
                }
                val cmds = poll.optJSONArray("commands") ?: JSONArray()
                for (i in 0 until cmds.length()) {
                    if (!running.get()) break
                    runCommand(cmds.getJSONObject(i))
                }
                if (cmds.length() > 0 || System.currentTimeMillis() - lastStateAt >= 60000L) {
                    reportState()
                    lastStateAt = System.currentTimeMillis()
                }
                backoff = 2000L
                sleepMs = poll.optLong("pollAfterMs", 2000L).coerceIn(1000L, 10000L)
                onStatus("Relay: connected, last poll ${time()}")
            } catch (e: Exception) {
                if (!running.get()) break
                val msg = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "relay poll failed: $msg")
                onStatus("Relay: error ($msg) ${time()}")
                sleepMs = backoff
                backoff = (backoff * 2).coerceAtMost(10000L)
            }
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun runCommand(cmd: JSONObject) {
        val id = cmd.optString("id", "")
        val action = cmd.optString("action", "").lowercase(Locale.ROOT)
        val args = cmd.optJSONObject("args") ?: JSONObject()
        try {
            val result: JSONObject = when (action) {
                "ping" -> api.ping()
                "state" -> api.state()
                "anim" -> api.anim(args.optString("name", ""))
                "say" -> api.say(
                    args.optString("text", ""),
                    if (args.has("seconds") && !args.isNull("seconds")) args.optDouble("seconds", Double.NaN) else null
                )
                "move" -> api.move(args)
                "size" -> api.size(args.optDouble("dp", Double.NaN))
                "show" -> api.setVisible(true)
                "hide" -> api.setVisible(false)
                "pack" -> {
                    val p = PackDownloader.fetch(args)
                    api.installPack(p.jsonText, p.sheetBytes, p.source)
                }
                "chat" -> api.chat(args.optString("text", ""), args.optString("from", "agent"))
                "bubble" -> api.bubble(args)
                "look" -> withMedia("screen", senses?.screenFrame() ?: throw ApiException(503, "senses are not ready"))
                "camera" -> withMedia("camera", senses?.cameraFrame() ?: throw ApiException(503, "senses are not ready"))
                "listen" -> {
                    val secs = if (args.has("seconds") && !args.isNull("seconds")) {
                        args.optDouble("seconds", Double.NaN).let { if (it.isNaN()) PackStore.earSeconds(ctx).toDouble() else it }
                    } else PackStore.earSeconds(ctx).toDouble()
                    withMedia("audio", senses?.listen(secs.toInt().coerceIn(2, 15)) ?: throw ApiException(503, "senses are not ready"))
                }
                else -> throw ApiException(400, "unknown action '$action'")
            }
            sendResult(id, true, result, null)
        } catch (e: Exception) {
            sendResult(id, false, null, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Upload one frame or clip to /phone/media and return the command result that points at it. */
    private fun withMedia(type: String, f: SenseManager.Frame): JSONObject {
        val up = uploadMedia(type, f.mime, f.ts, f.bytes)
        return JSONObject()
            .put("ok", true)
            .put("mediaType", type)
            .put("type", type)
            .put("ts", f.ts)
            .put("mime", f.mime)
            .put("size", up.optInt("size", f.bytes.size))
            .put("mediaId", "$type:${f.ts}")
    }

    /** POST /phone/media. Also used by the periodic screen/camera ticker. */
    fun uploadMedia(type: String, mime: String, ts: Long, bytes: ByteArray): JSONObject {
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val body = JSONObject()
            .put("deviceId", deviceId)
            .put("type", type)
            .put("ts", ts)
            .put("data", b64)
        val reply = request("POST", "/phone/media", body) ?: throw ApiException(502, "empty reply from relay")
        if (!reply.optBoolean("ok", false)) {
            throw ApiException(400, reply.optString("error", "relay rejected the media"))
        }
        return reply
    }

    /** POST /phone/chat: store an owner reply on the relay so the agent can read it. */
    fun postChat(text: String) {
        val body = JSONObject().put("deviceId", deviceId).put("text", text)
        val reply = request("POST", "/phone/chat", body) ?: throw ApiException(502, "empty reply from relay")
        if (!reply.optBoolean("ok", false)) {
            throw ApiException(400, reply.optString("error", "relay rejected the chat reply"))
        }
    }

    private fun sendResult(id: String, ok: Boolean, result: JSONObject?, error: String?) {
        try {
            val body = JSONObject().put("deviceId", deviceId).put("id", id).put("ok", ok)
            if (ok) body.put("result", result ?: JSONObject()) else body.put("error", error ?: "command failed")
            request("POST", "/phone/result", body)
        } catch (e: Exception) {
            Log.w(TAG, "could not post result: ${e.message}")
        }
    }

    private fun reportState() {
        try {
            val state = api.state()
            request("POST", "/phone/state", JSONObject().put("deviceId", deviceId).put("state", state))
        } catch (e: Exception) {
            Log.w(TAG, "could not report state: ${e.message}")
        }
    }

    private fun request(method: String, path: String, body: JSONObject?): JSONObject? {
        val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.setRequestProperty("Authorization", "Bearer $deviceKey")
            conn.setRequestProperty("User-Agent", "sprite-pet/$SpriteService.VERSION")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = if (text.isBlank()) null else try {
                JSONObject(text)
            } catch (e: Exception) {
                null
            }
            if (code !in 200..299) {
                val detail = json?.optString("error", "")?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""
                throw ApiException(502, "relay HTTP $code$detail")
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun time(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    companion object {
        private const val TAG = "SpritePetRelay"
    }
}
