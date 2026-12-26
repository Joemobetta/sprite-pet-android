package com.mobetta.spritepet

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

/** Files of a downloaded sprite pack. */
class DownloadedPack(val jsonText: String, val sheetBytes: ByteArray, val source: String)

/**
 * Downloads a sprite pack described by {baseUrl} or {jsonUrl, sheetUrl}.
 * Shared by the local API (POST /pack) and the relay client (pack command).
 */
object PackDownloader {

    /** @throws ApiException on bad input, network errors or oversized files */
    fun fetch(json: JSONObject): DownloadedPack {
        val baseUrl = json.optString("baseUrl", "").trim()
        val jsonUrlIn = json.optString("jsonUrl", "").trim()
        val sheetUrlIn = json.optString("sheetUrl", "").trim()

        val jsonUrl: String
        val sheetUrlGiven: String?
        if (baseUrl.isNotEmpty()) {
            if (jsonUrlIn.isNotEmpty() || sheetUrlIn.isNotEmpty()) {
                throw ApiException(400, "send either baseUrl or jsonUrl/sheetUrl, not both")
            }
            val base = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            jsonUrl = base + "sprite.json"
            sheetUrlGiven = null
        } else if (jsonUrlIn.isNotEmpty()) {
            jsonUrl = jsonUrlIn
            sheetUrlGiven = sheetUrlIn.ifEmpty { null }
        } else {
            throw ApiException(400, "field 'baseUrl' (or 'jsonUrl') is required")
        }

        val jsonBytes = download(jsonUrl, PackStore.MAX_JSON_BYTES)
        val jsonText = String(jsonBytes, Charsets.UTF_8).trim().removePrefix("\uFEFF")
        val parsed = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            throw ApiException(400, "downloaded sprite.json is not valid JSON: ${e.message}")
        }
        val imageName = parsed.optString("image", "").trim().ifEmpty { "sheet.png" }

        val finalSheetUrl = sheetUrlGiven ?: try {
            URI(jsonUrl).resolve(imageName).toString()
        } catch (e: Exception) {
            throw ApiException(400, "could not resolve image URL '$imageName' against '$jsonUrl'")
        }
        val sheetBytes = download(finalSheetUrl, PackStore.MAX_SHEET_BYTES)
        return DownloadedPack(jsonText, sheetBytes, finalSheetUrl)
    }

    fun download(url: String, maxBytes: Int): ByteArray {
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw ApiException(400, "bad URL: $url")
        }
        val proto = u.protocol.lowercase(Locale.ROOT)
        if (proto != "http" && proto != "https") throw ApiException(400, "only http and https URLs are supported")
        val conn = try {
            u.openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ApiException(502, "download failed: ${e.message ?: e.javaClass.simpleName}")
        }
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "sprite-pet/$SpriteService.VERSION")
            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                throw ApiException(502, "download failed: ${e.message ?: e.javaClass.simpleName}")
            }
            if (code !in 200..299) throw ApiException(502, "download failed: HTTP $code for $url")
            val declared = conn.contentLengthLong
            if (declared > maxBytes) throw ApiException(413, "file is too large: $declared bytes (max $maxBytes)")
            val buf = ByteArrayOutputStream()
            try {
                conn.inputStream.use { ins ->
                    val chunk = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = ins.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw ApiException(413, "file is too large (max $maxBytes bytes)")
                        buf.write(chunk, 0, n)
                    }
                }
            } catch (e: ApiException) {
                throw e
            } catch (e: Exception) {
                throw ApiException(502, "download failed while reading: ${e.message ?: e.javaClass.simpleName}")
            }
            if (buf.size() == 0) throw ApiException(502, "download failed: empty file at $url")
            return buf.toByteArray()
        } finally {
            conn.disconnect()
        }
    }
}
