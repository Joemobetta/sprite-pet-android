package com.mobetta.spritepet

import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Error that maps to an HTTP status code and a JSON error body. */
class ApiException(val status: Int, message: String, val extra: JSONObject? = null) : Exception(message)

/**
 * Small HTTP/1.1 server built on ServerSocket (no extra dependency).
 * Listens on 0.0.0.0:port. Every request needs
 * "Authorization: Bearer <key>" except GET /ping.
 */
class SpriteServer(private val port: Int, private val apiKey: String, private val api: Api) {

    interface Api {
        fun ping(): JSONObject
        fun state(): JSONObject
        fun anim(name: String): JSONObject
        fun say(text: String, seconds: Double?): JSONObject
        fun move(body: JSONObject): JSONObject
        fun size(dp: Double): JSONObject
        fun setVisible(show: Boolean): JSONObject
        fun installPack(jsonText: String, sheetBytes: ByteArray, source: String): JSONObject
        fun chat(text: String, from: String): JSONObject
        fun bubble(body: JSONObject): JSONObject
    }

    private val running = AtomicBoolean(false)
    @Volatile
    var lastError: String? = null
        private set
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool: ExecutorService = Executors.newCachedThreadPool()

    val isRunning: Boolean get() = running.get()

    fun start() {
        if (running.get()) return
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 16)
            serverSocket = ss
            running.set(true)
            lastError = null
            acceptThread = Thread({ acceptLoop(ss) }, "sprite-api-accept").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            running.set(false)
            Log.w(TAG, "API server did not start: $lastError")
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            try {
                val client = ss.accept()
                try {
                    pool.execute { handleSocket(client) }
                } catch (_: Exception) {
                    try {
                        client.close()
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                if (!running.get()) break
                lastError = e.message ?: e.javaClass.simpleName
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun handleSocket(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 10_000
                val input = BufferedInputStream(s.getInputStream())
                val out = BufferedOutputStream(s.getOutputStream())
                try {
                    val requestLine = readLine(input) ?: return
                    val parts = requestLine.split(" ")
                    if (parts.size < 2) {
                        send(out, 400, errorJson("bad request"))
                        return
                    }
                    val method = parts[0].uppercase(Locale.ROOT)
                    val path = parts[1].substringBefore('?')

                    val headers = HashMap<String, String>()
                    var headerBytes = 0
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        headerBytes += line.length
                        if (headerBytes > MAX_HEADER_BYTES) {
                            send(out, 431, errorJson("request headers are too large"))
                            return
                        }
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                                line.substring(idx + 1).trim()
                        }
                    }

                    val te = headers["transfer-encoding"]
                    if (te != null && te.lowercase(Locale.ROOT).contains("chunked")) {
                        send(out, 400, errorJson("chunked request bodies are not supported; send Content-Length"))
                        return
                    }
                    val len = headers["content-length"]?.toLongOrNull() ?: 0L
                    if (len < 0 || len > MAX_REQUEST_BODY) {
                        send(out, 413, errorJson("request body is too large (max $MAX_REQUEST_BODY bytes)"))
                        return
                    }
                    val body = if (len > 0) readN(input, len.toInt()) else ByteArray(0)
                    if (body.size.toLong() < len) {
                        send(out, 400, errorJson("incomplete request body"))
                        return
                    }

                    val publicPath = method == "GET" && path == "/ping"
                    if (!publicPath && !checkAuth(headers["authorization"] ?: "")) {
                        send(
                            out, 401,
                            errorJson("unauthorized")
                                .put("hint", "Send header: Authorization: Bearer <api key>")
                        )
                        return
                    }

                    try {
                        val result = route(method, path, body)
                        send(out, 200, result)
                    } catch (e: ApiException) {
                        send(out, e.status, errorJson(e.message ?: "error", e.extra))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "API request failed", e)
                    try {
                        send(out, 500, errorJson("internal error: ${e.message ?: e.javaClass.simpleName}"))
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun route(method: String, path: String, body: ByteArray): JSONObject {
        return when (path) {
            "/ping" -> {
                requireMethod(method, "GET", path)
                api.ping()
            }
            "/state" -> {
                requireMethod(method, "GET", path)
                api.state()
            }
            "/anim" -> {
                requireMethod(method, "POST", path)
                val json = parseJson(body)
                val name = json.opt("name")
                if (name !is String) throw ApiException(400, "field 'name' is required and must be a string")
                api.anim(name)
            }
            "/say" -> {
                requireMethod(method, "POST", path)
                val json = parseJson(body)
                val text = json.opt("text")
                if (text !is String) throw ApiException(400, "field 'text' is required and must be a string")
                var seconds: Double? = null
                if (json.has("seconds") && !json.isNull("seconds")) {
                    seconds = number(json, "seconds")
                }
                api.say(text, seconds)
            }
            "/move" -> {
                requireMethod(method, "POST", path)
                api.move(parseJson(body))
            }
            "/size" -> {
                requireMethod(method, "POST", path)
                val json = parseJson(body)
                if (!json.has("dp") || json.isNull("dp")) throw ApiException(400, "field 'dp' is required")
                api.size(number(json, "dp"))
            }
            "/show" -> {
                requireMethod(method, "POST", path)
                api.setVisible(true)
            }
            "/hide" -> {
                requireMethod(method, "POST", path)
                api.setVisible(false)
            }
            "/pack" -> {
                requireMethod(method, "POST", path)
                handlePack(parseJson(body))
            }
            "/chat" -> {
                requireMethod(method, "POST", path)
                val json = parseJson(body)
                val text = json.opt("text")
                if (text !is String) throw ApiException(400, "field 'text' is required and must be a string")
                val from = json.opt("from")
                if (from != null && from != "agent" && from != "owner") {
                    throw ApiException(400, "field 'from' must be agent or owner")
                }
                api.chat(text, (from as? String) ?: "agent")
            }
            "/bubble" -> {
                requireMethod(method, "POST", path)
                api.bubble(parseJson(body))
            }
            else -> throw ApiException(404, "not found", JSONObject().put("path", path))
        }
    }

    private fun requireMethod(method: String, want: String, path: String) {
        if (method != want) {
            throw ApiException(
                405, "method not allowed",
                JSONObject().put("path", path).put("use", "$want $path")
            )
        }
    }

    private fun number(json: JSONObject, key: String): Double {
        if (!json.has(key) || json.isNull(key)) throw ApiException(400, "field '$key' must be a number")
        val d = json.optDouble(key, Double.NaN)
        if (d.isNaN() || d.isInfinite()) throw ApiException(400, "field '$key' must be a number")
        return d
    }

    private fun parseJson(body: ByteArray): JSONObject {
        val text = String(body, Charsets.UTF_8).trim().removePrefix("\uFEFF")
        if (text.isEmpty()) return JSONObject()
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            throw ApiException(400, "request body is not valid JSON: ${e.message}")
        }
    }

    // ---- POST /pack --------------------------------------------------------

    private fun handlePack(json: JSONObject): JSONObject {
        val p = PackDownloader.fetch(json)
        return api.installPack(p.jsonText, p.sheetBytes, p.source)
    }

    // ---- HTTP plumbing -----------------------------------------------------

    private fun checkAuth(header: String): Boolean {
        val prefix = "Bearer "
        if (!header.startsWith(prefix, ignoreCase = true)) return false
        val given = header.substring(prefix.length).trim().toByteArray(Charsets.UTF_8)
        val want = apiKey.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(given, want)
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b == '\r'.code) continue
            if (sb.length > MAX_HEADER_LINE) throw ApiException(431, "header line is too long")
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) break
            off += r
        }
        return if (off == n) out else out.copyOf(off)
    }

    private fun send(out: BufferedOutputStream, status: Int, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${reason(status)}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-store\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun errorJson(message: String, extra: JSONObject? = null): JSONObject {
        val o = JSONObject().put("ok", false).put("error", message)
        if (extra != null) {
            val it = extra.keys()
            while (it.hasNext()) {
                val k = it.next()
                o.put(k, extra.get(k))
            }
        }
        return o
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    companion object {
        private const val TAG = "SpritePetServer"
        private const val MAX_HEADER_LINE = 8192
        private const val MAX_HEADER_BYTES = 65536
        private const val MAX_REQUEST_BODY = 64 * 1024
    }
}
