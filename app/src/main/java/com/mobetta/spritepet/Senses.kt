package com.mobetta.spritepet

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.graphics.Rect

/**
 * Runs the three optional senses while the overlay service is alive.
 *
 *   eye    = screen capture via MediaProjection (JPEG frames, latest only)
 *   ear    = short clips (AAC in m4a): device sound via AudioPlaybackCapture or mic
 *   camera = rear camera stills (JPEG, at most 1 per second)
 *
 * Nothing is captured while the matching toggle is off. Only the latest
 * screen/camera frame is held in memory; audio clips exist only while a
 * listen request is being encoded and are then handed to the relay client.
 */
class SenseManager(private val ctx: Context, val onChanged: () -> Unit) {

    class Frame(val mime: String, val ts: Long, val bytes: ByteArray)

    companion object {
        private const val TAG = "SpritePetSenses"
        const val MIME_JPEG = "image/jpeg"
        const val MIME_M4A = "audio/mp4"
        /** Byte caps; the relay applies the same caps and rejects anything larger. */
        const val MAX_SCREEN = 380000
        const val MAX_CAMERA = 560000
        const val MAX_AUDIO = 120000
        private const val SCREEN_MAX_WIDTH = 640
        private const val CAM_MIN_GAP_MS = 1000L
    }

    @Volatile var eyeOn = false
        private set
    @Volatile var earOn = false
        private set
    @Volatile var camOn = false
        private set

    /** Called for periodic frames (eye every N ms, camera every 1 s) while a sense is on. */
    @Volatile var onMedia: ((type: String, mime: String, ts: Long, bytes: ByteArray) -> Unit)? = null

    /** Called with a plain message when a running sense stops on its own (camera busy, permission gone). */
    @Volatile var onNotice: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val prefs get() = PackStore.prefs(ctx)
    @Volatile private var closed = false

    // ---- projection --------------------------------------------------------

    private val projLock = Any()
    private var projection: MediaProjection? = null

    private fun ensureProjection(label: String, resultCode: Int, data: Intent?): MediaProjection {
        synchronized(projLock) {
            projection?.let { return it }
            if (resultCode != Activity.RESULT_OK || data == null) {
                throw ApiException(403, "$label needs screen permission")
            }
            val mgr = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // A consent token works once: if it was already used (or the foreground
            // service type was missing) getMediaProjection throws SecurityException.
            val p = try {
                mgr.getMediaProjection(resultCode, data)
            } catch (e: SecurityException) {
                throw ApiException(403, "$label needs screen permission (tap again and allow screen sharing)")
            } catch (e: Exception) {
                throw ApiException(403, "$label needs screen permission")
            } ?: throw ApiException(503, "$label could not start screen capture")
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(projLock) { if (projection === p) projection = null }
                    main.post { onProjectionLost() }
                }
            }, main)
            projection = p
            return p
        }
    }

    fun needsProjection(): Boolean = eyeOn || (earOn && PackStore.audioMode(ctx) == "device")

    /** Stop the MediaProjection once neither the eye nor the device-sound ear needs it. */
    fun stopProjectionIfUnused() {
        synchronized(projLock) {
            if (projection == null || needsProjection()) return
            stopScreenCapture()
            val p = projection
            projection = null
            try {
                p?.stop()
            } catch (_: Exception) {
            }
        }
    }

    private fun onProjectionLost() {
        if (closed) return
        stopScreenCapture()
        var changed = false
        if (eyeOn) {
            eyeOn = false
            prefs.edit().putBoolean(PackStore.KEY_EYE_ON, false).apply()
            changed = true
        }
        if (earOn && PackStore.audioMode(ctx) == "device") {
            earOn = false
            prefs.edit().putBoolean(PackStore.KEY_EAR_ON, false).apply()
            changed = true
        }
        if (changed) onChanged()
    }

    // ---- toggles -----------------------------------------------------------

    /** Turn the eye on (needs a valid projection consent) or off. */
    fun setEye(on: Boolean, resultCode: Int = 0, data: Intent? = null) {
        if (closed) return
        if (on) {
            ensureProjection("Eye", resultCode, data)
            startScreenCapture()
            eyeOn = true
            prefs.edit().putBoolean(PackStore.KEY_EYE_ON, true).apply()
            startEyeTicker()
        } else {
            eyeOn = false
            prefs.edit().putBoolean(PackStore.KEY_EYE_ON, false).apply()
            stopScreenCapture()
        }
    }

    /** Turn the ear on or off. Device mode needs projection consent; both modes need RECORD_AUDIO. */
    fun setEar(on: Boolean, resultCode: Int = 0, data: Intent? = null) {
        if (closed) return
        if (on) {
            if (!hasMicPermission()) throw ApiException(403, "Ear needs mic permission")
            if (PackStore.audioMode(ctx) == "device") ensureProjection("Ear", resultCode, data)
            earOn = true
            prefs.edit().putBoolean(PackStore.KEY_EAR_ON, true).apply()
        } else {
            earOn = false
            prefs.edit().putBoolean(PackStore.KEY_EAR_ON, false).apply()
        }
    }

    fun setCam(on: Boolean) {
        if (closed) return
        if (on) {
            if (!hasCamPermission()) throw ApiException(403, "Camera needs camera permission")
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            if (km.isDeviceLocked) throw ApiException(409, "Camera can only start while the phone is unlocked")
        }
        camOn = on
        prefs.edit().putBoolean(PackStore.KEY_CAM_ON, on).apply()
        if (on) startCamTicker()
    }

    fun shutdown() {
        closed = true
        eyeOn = false
        earOn = false
        camOn = false
        stopScreenCapture()
        synchronized(projLock) {
            try {
                projection?.stop()
            } catch (_: Exception) {
            }
            projection = null
        }
        screenThread?.quitSafely()
        camThread?.quitSafely()
        prefs.edit()
            .putBoolean(PackStore.KEY_EYE_ON, false)
            .putBoolean(PackStore.KEY_EAR_ON, false)
            .putBoolean(PackStore.KEY_CAM_ON, false)
            .apply()
    }

    // ---- eye: screen capture ------------------------------------------------

    private var screenThread: HandlerThread? = null
    private var screenHandler: Handler? = null
    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val screenLock = Object()
    @Volatile private var latestScreen: Bitmap? = null
    @Volatile private var lastScreenConvert = 0L
    @Volatile private var eyeTicker: Thread? = null

    private fun startScreenCapture() {
        if (reader != null) return
        val p = projection ?: throw ApiException(409, "screen capture consent was missing")
        val th = screenThread ?: HandlerThread("sprite-eye").also { it.start(); screenThread = it }
        val h = screenHandler ?: Handler(th.looper).also { screenHandler = it }
        val bounds = screenBounds()
        val w = bounds.width().coerceAtLeast(1)
        val hgt = bounds.height().coerceAtLeast(1)
        val dpi = ctx.resources.displayMetrics.densityDpi
        val r = ImageReader.newInstance(w, hgt, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ rd -> onScreenImage(rd) }, h)
        try {
            virtualDisplay = p.createVirtualDisplay(
                "sprite-eye", w, hgt, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h
            )
            reader = r
        } catch (e: Exception) {
            try {
                r.close()
            } catch (_: Exception) {
            }
            throw ApiException(503, "Screen capture could not start")
        }
    }

    private fun stopScreenCapture() {
        eyeTicker?.interrupt()
        eyeTicker = null
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        reader = null
        synchronized(screenLock) {
            latestScreen?.recycle()
            latestScreen = null
            screenLock.notifyAll()
        }
    }

    private fun screenBounds(): Rect {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            wm.maximumWindowMetrics.bounds
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    private fun onScreenImage(rd: ImageReader) {
        val img: Image = try {
            rd.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            if (!eyeOn) return
            val now = SystemClock.elapsedRealtime()
            if (latestScreen != null && now - lastScreenConvert < 200L) return
            lastScreenConvert = now
            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pix = plane.pixelStride
            val w = img.width
            val h = img.height
            val rowPad = rowStride - pix * w
            val raw = Bitmap.createBitmap(w + rowPad / pix, h, Bitmap.Config.ARGB_8888)
            buf.rewind()
            raw.copyPixelsFromBuffer(buf)
            val cropped = if (rowPad == 0) raw else Bitmap.createBitmap(raw, 0, 0, w, h)
            if (cropped !== raw) raw.recycle()
            val scaled = scaleToWidth(cropped, SCREEN_MAX_WIDTH)
            if (scaled !== cropped) cropped.recycle()
            synchronized(screenLock) {
                latestScreen?.recycle()
                latestScreen = scaled
                screenLock.notifyAll()
            }
        } catch (e: Exception) {
            Log.w(TAG, "screen frame failed: ${e.message}")
        } finally {
            try {
                img.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun scaleToWidth(src: Bitmap, maxW: Int): Bitmap {
        if (src.width <= maxW) return src
        val h = (src.height.toLong() * maxW / src.width).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, maxW, h, true)
        return if (scaled !== src) scaled else src
    }

    private fun encodeJpeg(bmp: Bitmap, quality: Int, maxBytes: Int): ByteArray {
        var q = quality.coerceIn(30, 90)
        while (true) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, out)
            val bytes = out.toByteArray()
            if (bytes.size <= maxBytes || q <= 25) return bytes
            q -= 15
        }
    }

    /** One screen frame right now, or an error when the eye is off / has no frame yet. */
    fun screenFrame(): Frame {
        if (!eyeOn) throw ApiException(409, "eye is off")
        var bmp = latestScreen
        if (bmp == null) {
            synchronized(screenLock) {
                val end = SystemClock.elapsedRealtime() + 2000L
                while (latestScreen == null && eyeOn && !closed && SystemClock.elapsedRealtime() < end) {
                    try {
                        screenLock.wait(150L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                bmp = latestScreen
            }
        }
        val b = bmp ?: throw ApiException(503, "no screen frame yet")
        return Frame(MIME_JPEG, System.currentTimeMillis(), encodeJpeg(b, PackStore.jpegQuality(ctx), MAX_SCREEN))
    }

    private fun startEyeTicker() {
        if (eyeTicker?.isAlive == true) return
        eyeTicker = Thread({
            while (eyeOn && !closed) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val f = screenFrame()
                    onMedia?.invoke("screen", f.mime, f.ts, f.bytes)
                } catch (e: Exception) {
                    Log.w(TAG, "eye tick: ${e.message}")
                }
                val wait = PackStore.eyeIntervalMs(ctx) - (SystemClock.elapsedRealtime() - t0)
                try {
                    Thread.sleep(wait.coerceAtLeast(100L))
                } catch (_: InterruptedException) {
                    break
                }
            }
            eyeTicker = null
        }, "sprite-eye-tick").apply {
            isDaemon = true
            start()
        }
    }

    // ---- ear: audio clips ----------------------------------------------------

    private val camLock = Any()

    fun hasMicPermission(): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * Record [seconds] of sound and return it as a small AAC (m4a) clip.
     * Mode "device" captures device output (Android 10+); mode "mic" records the room.
     */
    fun listen(seconds: Int): Frame {
        if (!earOn) throw ApiException(409, "Ear is off")
        if (!hasMicPermission()) throw ApiException(403, "Ear needs mic permission")
        val secs = seconds.coerceIn(2, 15)
        val mode = PackStore.audioMode(ctx)
        val playback = mode == "device"
        if (playback && Build.VERSION.SDK_INT < 29) throw ApiException(409, "device sound needs Android 10 or newer")
        val p = if (playback) projection ?: throw ApiException(409, "Ear needs screen permission. Turn Ear off and on again.") else null
        val rate = if (playback) 44100 else 16000
        val pcm = try {
            recordPcm(secs, playback, p, rate)
        } catch (e: SecurityException) {
            throw ApiException(403, "Ear could not record audio: this app may block audio capture. Try Phone mic as the ear source.")
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(503, "Ear could not start recording; the microphone may be busy")
        }
        if (pcm.isEmpty()) throw ApiException(503, "No audio was captured; this app may block audio capture. Try Phone mic as the ear source.")
        val m4a = try {
            encodeAac(pcm, rate, 24000)
        } catch (e: Exception) {
            throw ApiException(500, "could not encode audio: ${e.message}")
        }
        if (m4a.size > MAX_AUDIO) throw ApiException(500, "audio clip is too large (${m4a.size} bytes)")
        return Frame(MIME_M4A, System.currentTimeMillis(), m4a)
    }

    private fun recordPcm(seconds: Int, playback: Boolean, projection: MediaProjection?, rate: Int): ByteArray {
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(4096)
        val rec: AudioRecord = if (playback) {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
        } else {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
            )
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            try {
                rec.release()
            } catch (_: Exception) {
            }
            throw ApiException(503, "audio record could not start")
        }
        val out = ByteArrayOutputStream()
        try {
            rec.startRecording()
            val buf = ByteArray(4096)
            val end = SystemClock.elapsedRealtime() + seconds * 1000L
            while (SystemClock.elapsedRealtime() < end && earOn && !closed) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) out.write(buf, 0, n) else if (n < 0) break
            }
        } finally {
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            try {
                rec.release()
            } catch (_: Exception) {
            }
        }
        return out.toByteArray()
    }

    /** Encode 16-bit mono PCM as AAC inside an m4a file and return the bytes. */
    private fun encodeAac(pcm: ByteArray, sampleRate: Int, bitrate: Int): ByteArray {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1)
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val tmp = File(ctx.cacheDir, "sense_clip_${System.nanoTime()}.m4a")
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val mux = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            var muxStarted = false
            var inOff = 0
            var inPts = 0L
            var inEos = false
            var outEos = false
            val bytesPerSec = sampleRate.toLong() * 2L
            val info = MediaCodec.BufferInfo()
            var guard = 0
            while (!outEos && guard++ < 20000) {
                if (!inEos) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val ib = codec.getInputBuffer(ii)!!
                        val chunk = minOf(ib.capacity(), pcm.size - inOff)
                        if (chunk <= 0) {
                            codec.queueInputBuffer(ii, 0, 0, inPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            ib.put(pcm, inOff, chunk)
                            codec.queueInputBuffer(ii, 0, chunk, inPts, 0)
                            inOff += chunk
                            inPts = inOff * 1_000_000L / bytesPerSec
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                when {
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = mux.addTrack(codec.outputFormat)
                        mux.start()
                        muxStarted = true
                    }
                    oi >= 0 -> {
                        val ob = codec.getOutputBuffer(oi)!!
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0 && muxStarted) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            mux.writeSampleData(track, ob, info)
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                    }
                }
            }
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            codec.release()
            try {
                if (muxStarted) mux.stop()
            } catch (_: Exception) {
            }
            mux.release()
            if (!muxStarted) throw IllegalStateException("encoder produced no output")
            return tmp.readBytes()
        } finally {
            try {
                tmp.delete()
            } catch (_: Exception) {
            }
        }
    }

    // ---- camera: rear stills --------------------------------------------------

    private var camThread: HandlerThread? = null
    @Volatile private var camTicker: Thread? = null
    private val camHandlerLock = Any()

    private fun cameraHandler(): Handler {
        synchronized(camHandlerLock) {
            val th = camThread ?: HandlerThread("sprite-cam").also { it.start(); camThread = it }
            return Handler(th.looper)
        }
    }

    fun hasCamPermission(): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** One rear camera JPEG. Never faster than one frame per second. */
    fun cameraFrame(): Frame {
        if (!camOn) throw ApiException(409, "Camera is off")
        if (!hasCamPermission()) throw ApiException(403, "Camera needs camera permission")
        synchronized(camLock) {
            val now = SystemClock.elapsedRealtime()
            val wait = CAM_MIN_GAP_MS - (now - lastCamAt)
            if (wait > 0) {
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                }
            }
            val bytes = captureCameraJpeg()
            lastCamAt = SystemClock.elapsedRealtime()
            return Frame(MIME_JPEG, System.currentTimeMillis(), bytes)
        }
    }
    @Volatile private var lastCamAt = 0L

    private fun captureCameraJpeg(): ByteArray {
        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = mgr.cameraIdList.firstOrNull {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: throw ApiException(503, "no rear camera on this phone")
        val chars = mgr.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: throw ApiException(503, "camera configuration is not available")
        val sizes = map.getOutputSizes(android.graphics.ImageFormat.JPEG)
        if (sizes == null || sizes.isEmpty()) throw ApiException(503, "camera has no JPEG sizes")
        val size = sizes.filter { it.width <= 640 }.maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }!!
        val h = cameraHandler()
        val reader = ImageReader.newInstance(size.width, size.height, android.graphics.ImageFormat.JPEG, 1)
        val latch = CountDownLatch(1)
        val result = arrayOfNulls<ByteArray>(1)
        val err = arrayOfNulls<String>(1)
        reader.setOnImageAvailableListener({ r ->
            try {
                val img = r.acquireLatestImage()
                if (img != null) {
                    try {
                        val b = img.planes[0].buffer
                        val arr = ByteArray(b.remaining())
                        b.get(arr)
                        result[0] = arr
                    } finally {
                        img.close()
                    }
                }
            } catch (e: Exception) {
                err[0] = e.message ?: "image error"
            } finally {
                latch.countDown()
            }
        }, h)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        val lock = Any()
        try {
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    synchronized(lock) { device = cam }
                    try {
                        val surface = reader.surface
                        cam.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                synchronized(lock) { session = s }
                                try {
                                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                                    req.addTarget(surface)
                                    req.set(CaptureRequest.CONTROL_MODE, android.hardware.camera2.CameraMetadata.CONTROL_MODE_AUTO)
                                    req.set(CaptureRequest.JPEG_QUALITY, PackStore.jpegQuality(ctx).toByte())
                                    req.set(CaptureRequest.JPEG_ORIENTATION, 90)
                                    s.capture(req.build(), null, h)
                                } catch (e: Exception) {
                                    err[0] = e.message ?: "capture failed"
                                    latch.countDown()
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                err[0] = "camera session failed"
                                latch.countDown()
                            }
                        }, h)
                    } catch (e: Exception) {
                        err[0] = e.message ?: "camera session failed"
                        latch.countDown()
                    }
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    err[0] = cameraErrorMessage(error)
                    try {
                        cam.close()
                    } catch (_: Exception) {
                    }
                    latch.countDown()
                }

                override fun onDisconnected(cam: CameraDevice) {
                    try {
                        cam.close()
                    } catch (_: Exception) {
                    }
                }
            }, h)
            latch.await(7, TimeUnit.SECONDS)
        } catch (e: SecurityException) {
            throw ApiException(403, "Camera needs camera permission")
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            val m = e.message ?: ""
            throw ApiException(503, when {
                m.contains("IN_USE") || m.contains("MAX_CAMERAS") -> "Camera is busy in another app"
                m.contains("DISABLED") -> "Camera is turned off or blocked on this phone"
                else -> "Camera could not start"
            })
        } finally {
            try {
                session?.close()
            } catch (_: Exception) {
            }
            try {
                device?.close()
            } catch (_: Exception) {
            }
            try {
                reader.close()
            } catch (_: Exception) {
            }
        }
        var bytes = result[0] ?: throw ApiException(503, err[0] ?: "Camera did not answer in time; it may be busy in another app")
        if (bytes.size > MAX_CAMERA) {
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp != null) {
                val scaled = scaleToWidth(bmp, 480)
                bytes = encodeJpeg(scaled, 45, MAX_CAMERA)
                if (scaled !== bmp) scaled.recycle()
                bmp.recycle()
            }
        }
        if (bytes.size > MAX_CAMERA) throw ApiException(500, "camera frame is too large (${bytes.size} bytes)")
        return bytes
    }

    private fun cameraErrorMessage(error: Int): String = when (error) {
        1, 2 -> "Camera is busy in another app"
        3 -> "Camera is turned off or blocked on this phone"
        4 -> "Camera device failed; try again"
        5 -> "Camera service is not available"
        else -> "Camera could not start"
    }

    @Volatile private var lastCamNoticeAt = 0L

    private fun startCamTicker() {
        if (camTicker?.isAlive == true) return
        camTicker = Thread({
            while (camOn && !closed) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val f = cameraFrame()
                    onMedia?.invoke("camera", f.mime, f.ts, f.bytes)
                } catch (e: Exception) {
                    Log.w(TAG, "camera tick: ${e.message}")
                    if (e is ApiException) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastCamNoticeAt > 10000L) {
                            lastCamNoticeAt = now
                            onNotice?.invoke(e.message ?: "Camera could not start")
                        }
                        if (e.status == 403) {
                            camOn = false
                            prefs.edit().putBoolean(PackStore.KEY_CAM_ON, false).apply()
                            main.post { onChanged() }
                            break
                        }
                    }
                }
                val wait = 1000L - (SystemClock.elapsedRealtime() - t0)
                try {
                    Thread.sleep(wait.coerceAtLeast(100L))
                } catch (_: InterruptedException) {
                    break
                }
            }
            camTicker = null
        }, "sprite-cam-tick").apply {
            isDaemon = true
            start()
        }
    }
}
