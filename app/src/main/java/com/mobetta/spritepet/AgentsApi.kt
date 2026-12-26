package com.mobetta.spritepet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Phone-side view of the relay agent registry (v1.3.0).
 * Uses the device key on /phone/agents: list agents and switch one on or off.
 * The phone cannot create or delete agents; only the owner key can.
 */
object AgentsApi {

    /** List agents: [{id, name, enabled, createdAt, lastUsedAt}]. Never returns keys or hashes. */
    fun list(ctx: Context): JSONArray {
        val reply = request(ctx, "GET", "/phone/agents", null)
        if (!reply.optBoolean("ok", false)) {
            throw ApiException(400, reply.optString("error", "relay rejected the agent list"))
        }
        return reply.optJSONArray("agents") ?: JSONArray()
    }

    /** Switch one agent on or off with the device key. */
    fun setEnabled(ctx: Context, id: String, enabled: Boolean): JSONObject {
        val body = JSONObject().put("enabled", enabled)
        val path = "/phone/agents/" + URLEncoder.encode(id, "UTF-8") + "/enabled"
        val reply = request(ctx, "POST", path, body)
        if (!reply.optBoolean("ok", false)) {
            throw ApiException(400, reply.optString("error", "relay rejected the change"))
        }
        return reply
    }

    private fun request(ctx: Context, method: String, path: String, body: JSONObject?): JSONObject {
        val base = PackStore.relayUrl(ctx).trimEnd('/')
        val key = PackStore.deviceKey(ctx)
        if (base.isEmpty() || key.isEmpty()) throw ApiException(400, "relay URL or device key is empty")
        val conn = URL(base + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("User-Agent", "sprite-pet/${SpriteService.VERSION}")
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
            return json ?: throw ApiException(502, "empty reply from relay")
        } finally {
            conn.disconnect()
        }
    }
}
