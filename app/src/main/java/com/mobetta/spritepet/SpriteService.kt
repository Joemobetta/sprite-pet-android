package com.mobetta.spritepet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Foreground service that owns the floating sprite window and the local API.
 * All overlay state is read and changed on the main thread; API calls from
 * server threads hop to the main thread through onMain().
 */
class SpriteService : Service(), PetView.Listener {

    companion object {
        const val PORT = 8790
        const val VERSION = "1.4.1"
        const val ACTION_START = "com.mobetta.spritepet.action.START"
        const val ACTION_STOP = "com.mobetta.spritepet.action.STOP"
        private const val TAG = "SpritePetService"
        private const val CHANNEL_ID = "sprite_pet_overlay"
        private const val NOTIF_ID = 4101
        private const val TICK_MS = 50L
        private const val WANDER_SPEED_DP_S = 38f

        @Volatile
        var instance: SpriteService? = null
            private set

        fun isRunning(): Boolean = instance != null

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, SpriteService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SpriteService::class.java))
        }
    }

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val prefs: SharedPreferences by lazy { PackStore.prefs(this) }
    private val random = Random()

    private var view: PetView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var pack: SpritePack? = null
    private var server: SpriteServer? = null
    private var relay: RelayClient? = null
    lateinit var senses: SenseManager
        private set
    @Volatile
    private var relayStatus = "Relay: off"
    private var stateReady = false
    private var windowAdded = false
    private var foregroundStarted = false
    private var destroyed = false

    // Sprite state (main thread only)
    private var x = 0f
    private var y = 0f
    private var sizeDp = 64f
    private var visible = true
    private var dragging = false
    private var currentAnim = "idle"
    private var manualAnim: String? = null
    private var reacting = false
    private var wandering = "idle"
    private var wanderDir = 1
    private var nextWanderAt = 0L
    private var lastTickAt = 0L
    private var bubbleText = ""
    private var bubbleUntil = 0L

    // Chat (main thread only) and the plain sense notice shown on screen.
    private val chat = ArrayList<ChatMsg>()
    private var chatPanel: ChatPanel? = null
    @Volatile
    private var senseNotice = ""

    // ---- lifecycle ---------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        PackStore.ensureBuiltin(this)
        PackStore.apiKey(this)
        // Senses always start off when the overlay service starts.
        prefs.edit()
            .putBoolean(PackStore.KEY_EYE_ON, false)
            .putBoolean(PackStore.KEY_EAR_ON, false)
            .putBoolean(PackStore.KEY_CAM_ON, false)
            .apply()
        senses = SenseManager(this) {
            handler.post {
                applyForegroundTypes()
                updatePetSenses()
                updateNotification()
            }
        }
        senses.onNotice = { msg ->
            handler.post { showNotice(msg) }
        }
        senses.onMedia = { type, mime, ts, bytes ->
            val r = relay
            if (r != null) {
                try {
                    r.uploadMedia(type, mime, ts, bytes)
                } catch (e: Exception) {
                    Log.w(TAG, "media upload failed: ${e.message}")
                }
            }
        }
        pack = try {
            PackStore.loadActive(this)
        } catch (e: Exception) {
            Log.w(TAG, "could not load active pack", e)
            null
        }
        chat.addAll(ChatStore.load(this))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Sprite Pet needs the \"Appear on top\" permission.", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            foregroundStarted = true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
            Toast.makeText(this, "Sprite Pet could not start the overlay service.", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!stateReady) {
            if (pack == null) {
                pack = try {
                    PackStore.loadActive(this)
                } catch (e: Exception) {
                    null
                }
            }
            if (pack == null) {
                Toast.makeText(this, "Sprite Pet could not load a sprite pack.", Toast.LENGTH_LONG).show()
                stopSelf()
                return START_NOT_STICKY
            }
            initOverlay()
        }
        syncServer()
        syncRelay()
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        closeChatPanel()
        handler.removeCallbacksAndMessages(null)
        try {
            senses.shutdown()
        } catch (_: Exception) {
        }
        relay?.stop()
        relay = null
        server?.stop()
        server = null
        val v = view
        if (v != null && windowAdded) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
        }
        windowAdded = false
        stateReady = false
        view = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (stateReady) {
            clampPos()
            pushLayout()
        }
    }

    // ---- overlay window ----------------------------------------------------

    private fun initOverlay() {
        val p = pack ?: return
        val v = PetView(this)
        v.listener = this
        v.setPack(p)
        v.setSenseState(senses.eyeOn, senses.earOn, senses.camOn)
        applyBubbleStyleToView(v)
        sizeDp = PackStore.activeSizeDp(this)
        v.setSizeDp(sizeDp)
        view = v

        val b = screenBounds()
        val savedX = prefs.getFloat(PackStore.KEY_POS_X, Float.NaN)
        val savedY = prefs.getFloat(PackStore.KEY_POS_Y, Float.NaN)
        if (savedX.isNaN() || savedY.isNaN()) {
            x = b.width() / 2f - v.spriteWidthPx / 2f
            y = b.height() * 0.60f
        } else {
            x = savedX
            y = savedY
        }

        val params = WindowManager.LayoutParams(
            v.windowWidthPx(),
            v.windowHeightPx(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 30) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        lp = params

        clampPos()
        pushLayout()
        visible = true
        applyVisibility()
        stateReady = true

        val now = SystemClock.uptimeMillis()
        wandering = "idle"
        manualAnim = null
        reacting = false
        dragging = false
        lastTickAt = now
        nextWanderAt = now + 1800
        bubbleText = ""
        bubbleUntil = 0L
        v.setBubble(null)
        currentAnim = p.resolve("idle").first
        v.setAnimation("idle")

        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    private fun screenBounds(): Rect {
        return if (Build.VERSION.SDK_INT >= 30) {
            // maximumWindowMetrics gives the full display bounds from a Service context.
            wm.maximumWindowMetrics.bounds
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    /** Keep the sprite (and its bubble) fully on screen. */
    private fun clampPos() {
        val v = view ?: return
        val b = screenBounds()
        val sw = v.spriteWidthPx
        val sh = v.spriteHeightPx
        val ox = v.offsetPx
        val minX = ox
        val maxX = b.width() - ox - sw
        val minY = v.topSlotPx
        val maxY = b.height() - v.bottomSlotPx - sh
        x = if (maxX < minX) (b.width() - sw) / 2f else x.coerceIn(minX, maxX)
        y = if (maxY < minY) maxY.coerceAtLeast(0f) else y.coerceIn(minY, maxY)
    }

    private fun pushLayout() {
        val v = view ?: return
        val l = lp ?: return
        l.width = v.windowWidthPx()
        l.height = v.windowHeightPx()
        l.x = (x - v.offsetPx).roundToInt()
        l.y = (y - v.topSlotPx).roundToInt()
        if (windowAdded) {
            try {
                wm.updateViewLayout(v, l)
            } catch (e: Exception) {
                Log.w(TAG, "updateViewLayout failed", e)
            }
        }
    }

    private fun applyVisibility() {
        val v = view ?: return
        val l = lp ?: return
        if (visible) {
            if (!windowAdded) {
                pushLayout()
                v.visibility = View.VISIBLE
                try {
                    wm.addView(v, l)
                    windowAdded = true
                } catch (e: Exception) {
                    Log.w(TAG, "addView failed", e)
                    Toast.makeText(this, "Could not show the sprite overlay.", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            if (windowAdded) {
                try {
                    wm.removeView(v)
                } catch (_: Exception) {
                }
                windowAdded = false
            }
        }
    }

    private fun savePos() {
        prefs.edit().putFloat(PackStore.KEY_POS_X, x).putFloat(PackStore.KEY_POS_Y, y).apply()
    }

    // ---- wander / animation behaviour --------------------------------------

    private val tickRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val dt = (now - lastTickAt).coerceIn(0L, 250L) / 1000f
            lastTickAt = now

            if (bubbleText.isNotEmpty() && now >= bubbleUntil) {
                bubbleText = ""
                bubbleUntil = 0L
                view?.setBubble(null)
                refreshBubbleLayout()
            }
            if (stateReady && visible && windowAdded && !dragging && !reacting && manualAnim == null) {
                tickWander(now, dt)
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun tickWander(now: Long, dt: Float) {
        val v = view ?: return
        if (now >= nextWanderAt) {
            if (wandering == "idle") {
                wandering = "walk"
                wanderDir = if (random.nextBoolean()) 1 else -1
                nextWanderAt = now + 1200 + random.nextInt(1800)
            } else {
                wandering = "idle"
                nextWanderAt = now + 1600 + random.nextInt(2600)
            }
            setAnimFromWander()
        }
        if (wandering == "walk" && dt > 0f) {
            val b = screenBounds()
            val minX = v.offsetPx
            val maxX = b.width() - v.offsetPx - v.spriteWidthPx
            val step = WANDER_SPEED_DP_S * resources.displayMetrics.density * dt * wanderDir
            var nx = x + step
            if (nx <= minX) {
                nx = if (maxX < minX) (b.width() - v.spriteWidthPx) / 2f else minX
                wanderDir = 1
            } else if (nx >= maxX) {
                nx = if (maxX < minX) (b.width() - v.spriteWidthPx) / 2f else maxX
                wanderDir = -1
            }
            if (nx != x) {
                x = nx
                pushLayout()
            }
        }
    }

    private fun setAnimFromWander() {
        val p = pack ?: return
        val want = if (wandering == "walk") "walk" else "idle"
        val (resolved, spec) = p.resolve(want)
        currentAnim = resolved
        reacting = false
        view?.setAnimation(want)
    }

    private fun playReact() {
        val p = pack ?: return
        val (resolved, _) = p.resolve("react")
        currentAnim = resolved
        manualAnim = null
        reacting = resolved != "idle"
        view?.setAnimation("react")
    }

    // PetView.Listener
    override fun onPetDragBy(dx: Float, dy: Float) {
        if (!stateReady) return
        dragging = true
        x += dx
        y += dy
        clampPos()
        pushLayout()
    }

    override fun onPetDragEnd() {
        dragging = false
        savePos()
    }

    private val tapReplies = arrayOf(
        "Hey Joe! I'm right here.",
        "Yes? Tap twice to type to me.",
        "Hi! That tickles.",
        "I'm awake! Double-tap to chat.",
        "Hehe! Again?",
        "Right here, Joe!",
        "Hello hello!",
        "Boo! You found me."
    )
    private var lastTapReply = -1

    override fun onPetTap() {
        if (destroyed || !stateReady) return
        playReact()
        // Local reply bubble: works with or without the relay.
        var i = random.nextInt(tapReplies.size)
        if (i == lastTapReply) i = (i + 1) % tapReplies.size
        lastTapReply = i
        val line = tapReplies[i]
        bubbleText = line
        bubbleUntil = SystemClock.uptimeMillis() + 4500L
        view?.setBubble(line)
        refreshBubbleLayout()
    }

    override fun onPetDoubleTap() {
        if (destroyed || !stateReady) return
        openChatPanel()
    }

    override fun onSenseTap(kind: String) {
        if (destroyed || !stateReady) return
        if (senseOn(kind)) disableSense(kind) else askSenseFromOverlay(kind)
    }

    override fun onBubbleTap() {
        if (destroyed || !stateReady) return
        openChatPanel()
    }

    override fun onPetOneShotEnd() {
        reacting = false
        manualAnim = null
        wandering = "idle"
        val p = pack ?: return
        currentAnim = p.resolve("idle").first
        nextWanderAt = SystemClock.uptimeMillis() + 1600 + random.nextInt(2000)
        view?.setAnimation("idle")
    }

    // ---- senses (eye, ear, camera) -----------------------------------------

    fun senseOn(kind: String): Boolean = when (kind) {
        "eye" -> senses.eyeOn
        "ear" -> senses.earOn
        else -> senses.camOn
    }

    /** Open the app so it can ask for the permission/consent the sense needs. */
    private fun askSenseFromOverlay(kind: String) {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .setAction(MainActivity.ACTION_ASK_SENSE)
                    .putExtra(MainActivity.EXTRA_SENSE, kind)
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not open the app for sense permission: ${e.message}")
        }
    }

    /** Turn a sense on after the app got the needed permission/consent. Main thread only. */
    fun enableSense(kind: String, resultCode: Int = 0, data: Intent? = null) {
        if (destroyed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { enableSense(kind, resultCode, data) }
            return
        }
        // Plain on-screen checks first: no foreground type is raised when the
        // permission or the unlock state already rules the sense out.
        val fallback = when (kind) {
            "eye" -> "Eye needs screen permission"
            "ear" -> "Ear needs mic permission"
            "camera" -> "Camera can only start from the app screen"
            else -> return
        }
        if (kind == "camera" && !senses.hasCamPermission()) {
            failSense("Camera needs camera permission")
            return
        }
        if (kind == "ear" && !senses.hasMicPermission()) {
            failSense("Ear needs mic permission")
            return
        }
        if (kind == "camera") {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            if (km.isDeviceLocked) {
                failSense("Camera can only start while the phone is unlocked")
                return
            }
        }
        // Android 14+: raise the foreground service types BEFORE MediaProjection /
        // microphone / camera are touched, otherwise the system throws
        // "Media projections require a foreground service of type ...".
        val force = when (kind) {
            "eye" -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            "ear" -> {
                var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (PackStore.audioMode(this) == "device") t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                t
            }
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (Build.VERSION.SDK_INT >= 29 && !applyForegroundTypes(force)) {
            failSense(fallback)
            return
        }
        try {
            when (kind) {
                "eye" -> senses.setEye(true, resultCode, data)
                "ear" -> senses.setEar(true, resultCode, data)
                "camera" -> senses.setCam(true)
                else -> return
            }
        } catch (e: Exception) {
            // Roll the foreground types back to what is really on.
            applyForegroundTypes()
            failSense(e.message ?: fallback)
            return
        }
        senseNotice = ""
        afterSenseChange()
    }

    fun disableSense(kind: String) {
        if (destroyed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { disableSense(kind) }
            return
        }
        when (kind) {
            "eye" -> senses.setEye(false)
            "ear" -> senses.setEar(false)
            "camera" -> senses.setCam(false)
        }
        // Stop the projection while the mediaProjection type is still up, then
        // drop the foreground type. Starting again needs a fresh consent.
        if (kind == "eye" || kind == "ear") senses.stopProjectionIfUnused()
        afterSenseChange()
    }

    private fun failSense(msg: String) {
        updatePetSenses()
        updateNotification()
        showNotice(msg)
    }

    /** Last plain error for the senses, shown in the app under the Senses heading until cleared. */
    fun lastSenseNotice(): String = senseNotice

    /** Show a plain message on screen: overlay bubble for 8 s and the app text line. */
    fun showNotice(text: String) {
        if (destroyed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { showNotice(text) }
            return
        }
        senseNotice = text
        bubbleText = text
        bubbleUntil = SystemClock.uptimeMillis() + 8000L
        view?.setBubble(text, true)
        refreshBubbleLayout()
    }

    private fun afterSenseChange() {
        applyForegroundTypes()
        updatePetSenses()
        updateNotification()
    }

    private fun updatePetSenses() {
        view?.setSenseState(senses.eyeOn, senses.earOn, senses.camOn)
    }

    fun sensesSummary(): String {
        val on = ArrayList<String>()
        if (senses.eyeOn) on.add("eye")
        if (senses.earOn) on.add("ear")
        if (senses.camOn) on.add("camera")
        return if (on.isEmpty()) "off" else on.joinToString(", ")
    }

    /**
     * Keep the foreground service types in step with the senses that are on
     * (Android 10+). [force] adds the type a sense is about to need, so it is
     * already active when MediaProjection / microphone / camera are used.
     * Returns false when startForeground rejected the types.
     */
    private fun applyForegroundTypes(force: Int = 0): Boolean {
        if (!foregroundStarted) return true
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (senses.needsProjection() || (force and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (senses.earOn || (force and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (senses.camOn || (force and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                startForeground(NOTIF_ID, buildNotification(), t)
            } else if (Build.VERSION.SDK_INT >= 29) {
                var t = 0
                if (senses.needsProjection() || (force and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (Build.VERSION.SDK_INT >= 30) {
                    if (senses.earOn || (force and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    if (senses.camOn || (force and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (t != 0) startForeground(NOTIF_ID, buildNotification(), t)
            }
            return true
        } catch (e: Exception) {
            Log.w(TAG, "could not update foreground types: ${e.message}")
            return false
        }
    }

    private fun applyBubbleStyleToView(v: PetView) {
        v.setBubbleStyle(
            PackStore.bubbleWidthDp(this), PackStore.bubbleHeightDp(this),
            PackStore.bubbleTextSp(this), PackStore.bubbleOpacity(this),
            PackStore.bubblePosition(this), PackStore.bubbleDark(this)
        )
    }

    /** Re-fit the overlay window after the bubble text or bubble style changed. */
    private fun refreshBubbleLayout() {
        if (!stateReady) return
        clampPos()
        pushLayout()
    }

    // ---- calls from the app UI (main thread) -------------------------------

    fun uiSay(text: String) {
        try {
            doSay(text, null)
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Could not show the bubble", Toast.LENGTH_SHORT).show()
        }
    }

    fun uiReact() {
        playReact()
    }

    fun uiMoveBy(dxPx: Float) {
        if (!stateReady) return
        x += dxPx
        clampPos()
        pushLayout()
        savePos()
    }

    fun uiSetSizeDp(dp: Float) {
        applySize(dp, persist = true)
    }

    fun reloadPack() {
        handler.post {
            try {
                applyPack(PackStore.loadActive(this), resetSize = true)
            } catch (e: Exception) {
                Toast.makeText(this, "Could not load pack: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---- pack / size -------------------------------------------------------

    private fun applySize(dp: Float, persist: Boolean) {
        sizeDp = dp.coerceIn(PackStore.MIN_SIZE_DP, PackStore.MAX_SIZE_DP)
        if (persist) prefs.edit().putFloat(PackStore.KEY_SIZE_DP, sizeDp).apply()
        view?.setSizeDp(sizeDp)
        clampPos()
        pushLayout()
    }

    private fun applyPack(p: SpritePack, resetSize: Boolean) {
        pack = p
        if (resetSize) {
            sizeDp = p.defaultSizeDp.coerceIn(PackStore.MIN_SIZE_DP, PackStore.MAX_SIZE_DP)
            prefs.edit().putFloat(PackStore.KEY_SIZE_DP, sizeDp).apply()
        }
        if (!stateReady) {
            initOverlay()
            updateNotification()
            return
        }
        val v = view ?: return
        v.setPack(p)
        v.setSizeDp(sizeDp)
        reacting = false
        manualAnim = null
        wandering = "idle"
        currentAnim = p.resolve("idle").first
        nextWanderAt = SystemClock.uptimeMillis() + 1800
        v.setAnimation("idle")
        clampPos()
        pushLayout()
        updateNotification()
    }

    // ---- local API server --------------------------------------------------

    fun syncServer() {
        if (destroyed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { syncServer() }
            return
        }
        val enabled = prefs.getBoolean(PackStore.KEY_API_ENABLED, true)
        if (enabled) {
            val cur = server
            if (cur == null || !cur.isRunning) {
                cur?.stop()
                val s = SpriteServer(PORT, PackStore.apiKey(this), api)
                server = s
                s.start()
            }
        } else {
            server?.stop()
            server = null
        }
        updateNotification()
    }

    fun apiStatusText(): String {
        if (!prefs.getBoolean(PackStore.KEY_API_ENABLED, true)) return "Local API: off"
        val s = server
        return when {
            s == null -> "Local API: not started"
            s.isRunning -> "Local API: listening on port $PORT"
            else -> "Local API: could not start (${s.lastError ?: "unknown error"})"
        }
    }

    // ---- cloud relay -------------------------------------------------------

    /** Start, restart or stop the relay poller from the saved relay settings. */
    fun syncRelay() {
        if (destroyed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { syncRelay() }
            return
        }
        relay?.stop()
        relay = null
        if (PackStore.relayEnabled(this)) {
            val c = RelayClient(this, api, senses) { s ->
                relayStatus = s
                handler.post { updateNotification() }
            }
            relay = c
            relayStatus = "Relay: connecting…"
            c.start()
        } else {
            relayStatus = "Relay: off"
        }
        updateNotification()
    }

    fun relayStatusText(): String =
        if (!PackStore.relayEnabled(this)) "Relay: off" else relayStatus

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (destroyed || !stateReady) throw ApiException(503, "overlay service is stopping")
            return block()
        }
        val latch = CountDownLatch(1)
        val box = arrayOfNulls<Any?>(1)
        val err = arrayOfNulls<Throwable>(1)
        val posted = handler.post {
            try {
                if (destroyed || !stateReady) throw ApiException(503, "overlay service is stopping")
                box[0] = block()
            } catch (t: Throwable) {
                err[0] = t
            } finally {
                latch.countDown()
            }
        }
        if (!posted) throw ApiException(503, "overlay service is stopping")
        if (!latch.await(5, TimeUnit.SECONDS)) throw ApiException(503, "overlay service did not respond")
        err[0]?.let { if (it is ApiException) throw it; throw ApiException(500, it.message ?: "internal error") }
        @Suppress("UNCHECKED_CAST")
        return box[0] as T
    }

    private val api = object : SpriteServer.Api {
        override fun ping(): JSONObject =
            JSONObject().put("ok", true).put("app", "sprite-pet").put("version", VERSION)

        override fun state(): JSONObject = onMain { buildState() }

        override fun anim(name: String): JSONObject = onMain { doAnim(name) }

        override fun say(text: String, seconds: Double?): JSONObject = onMain { doSay(text, seconds) }

        override fun move(body: JSONObject): JSONObject = onMain { doMove(body) }

        override fun size(dp: Double): JSONObject = onMain { doSize(dp) }

        override fun setVisible(show: Boolean): JSONObject = onMain { doSetVisible(show) }

        override fun installPack(jsonText: String, sheetBytes: ByteArray, source: String): JSONObject =
            onMain { doInstallPack(jsonText, sheetBytes, source) }

        override fun chat(text: String, from: String): JSONObject = onMain { doChat(text, from) }

        override fun bubble(body: JSONObject): JSONObject = onMain { doBubble(body) }
    }

    private fun buildState(): JSONObject {
        val v = view
        val b = screenBounds()
        val now = SystemClock.uptimeMillis()
        val bubble = if (bubbleText.isNotEmpty() && now < bubbleUntil) bubbleText else ""
        val s = server
        return JSONObject()
            .put("ok", true)
            .put("app", "sprite-pet")
            .put("version", VERSION)
            .put("pack", pack?.name ?: "")
            .put("packSource", PackStore.activeSource(this))
            .put("animation", currentAnim)
            .put("x", x.roundToInt())
            .put("y", y.roundToInt())
            .put("sizeDp", round1(sizeDp))
            .put("widthPx", (v?.spriteWidthPx ?: 0f).roundToInt())
            .put("heightPx", (v?.spriteHeightPx ?: 0f).roundToInt())
            .put("visible", visible)
            .put("bubble", bubble)
            .put("bubbleRemainingMs", if (bubble.isEmpty()) 0 else (bubbleUntil - now).coerceAtLeast(0))
            .put("bubbleSettings", PackStore.bubbleSettings(this))
            .put("chatMessages", chat.size)
            .put("senseNotice", senseNotice)
            .put("screen", JSONObject().put("width", b.width()).put("height", b.height()))
            .put("api", JSONObject().put("running", s?.isRunning == true).put("port", PORT))
            .put("senses", JSONObject()
                .put("eye", senses.eyeOn)
                .put("ear", senses.earOn)
                .put("camera", senses.camOn)
                .put("anyOn", senses.eyeOn || senses.earOn || senses.camOn)
                .put("audioMode", PackStore.audioMode(this))
                .put("earSeconds", PackStore.earSeconds(this))
                .put("eyeIntervalMs", PackStore.eyeIntervalMs(this))
                .put("jpegQuality", PackStore.jpegQuality(this)))
    }

    private fun doAnim(rawName: String): JSONObject {
        val p = pack ?: throw ApiException(503, "no pack is loaded")
        val name = rawName.trim().lowercase(Locale.ROOT)
        if (name.isEmpty()) throw ApiException(400, "field 'name' is required")
        val builtin = name == "idle" || name == "walk" || name == "react"
        if (!builtin && p.find(name) == null) {
            throw ApiException(
                400, "unknown animation '$name'",
                JSONObject().put("available", JSONArray(p.animations.keys.toList()))
            )
        }
        val (resolved, spec) = p.resolve(name)
        currentAnim = resolved
        val oneShot = resolved != "idle" && (name == "react" || !spec.loop)
        reacting = oneShot
        manualAnim = if (resolved == "idle" || oneShot) null else resolved
        if (manualAnim == null) {
            wandering = "idle"
            nextWanderAt = SystemClock.uptimeMillis() + 1600 + random.nextInt(2200)
        }
        view?.setAnimation(name)
        return JSONObject().put("ok", true).put("animation", currentAnim)
    }

    private fun doSay(text: String, seconds: Double?): JSONObject {
        val t = text.trim()
        if (t.isEmpty()) throw ApiException(400, "field 'text' is required and must not be empty")
        if (t.length > 200) throw ApiException(400, "'text' is too long (max 200 characters)")
        val sec = seconds ?: prefs.getFloat(PackStore.KEY_BUBBLE_SECONDS, 3.5f).toDouble()
        if (sec.isNaN() || sec.isInfinite() || sec <= 0.0) {
            throw ApiException(400, "'seconds' must be a positive number")
        }
        val clamped = sec.coerceIn(0.5, 60.0)
        bubbleText = t
        bubbleUntil = SystemClock.uptimeMillis() + (clamped * 1000.0).toLong()
        view?.setBubble(t)
        refreshBubbleLayout()
        return JSONObject().put("ok", true).put("text", t).put("seconds", round1(clamped.toFloat()))
    }

    private fun doMove(body: JSONObject): JSONObject {
        if (!stateReady) throw ApiException(503, "overlay is not running")
        val hasX = body.has("x") && !body.isNull("x")
        val hasY = body.has("y") && !body.isNull("y")
        val hasDx = body.has("dx") && !body.isNull("dx")
        val hasDy = body.has("dy") && !body.isNull("dy")
        if (!hasX && !hasY && !hasDx && !hasDy) {
            throw ApiException(400, "send x/y (absolute pixels) or dx/dy (relative pixels)")
        }
        if ((hasX || hasY) && (hasDx || hasDy)) {
            throw ApiException(400, "use x/y or dx/dy, not both")
        }
        fun num(key: String): Float {
            val d = body.optDouble(key, Double.NaN)
            if (d.isNaN() || d.isInfinite()) throw ApiException(400, "field '$key' must be a number")
            return d.toFloat()
        }
        if (hasX || hasY) {
            if (hasX) x = num("x")
            if (hasY) y = num("y")
        } else {
            if (hasDx) x += num("dx")
            if (hasDy) y += num("dy")
        }
        clampPos()
        pushLayout()
        savePos()
        return JSONObject().put("ok", true).put("x", x.roundToInt()).put("y", y.roundToInt())
    }

    private fun doSize(dp: Double): JSONObject {
        if (dp.isNaN() || dp.isInfinite() || dp <= 0.0) throw ApiException(400, "'dp' must be a positive number")
        applySize(dp.toFloat(), persist = true)
        return JSONObject().put("ok", true).put("sizeDp", round1(sizeDp))
    }

    private fun doSetVisible(show: Boolean): JSONObject {
        visible = show
        applyVisibility()
        if (show) {
            lastTickAt = SystemClock.uptimeMillis()
        }
        savePos()
        return JSONObject().put("ok", true).put("visible", visible)
    }

    private fun doInstallPack(jsonText: String, sheetBytes: ByteArray, source: String): JSONObject {
        val p = try {
            PackStore.install(this, jsonText, sheetBytes, source)
        } catch (e: PackException) {
            throw ApiException(400, e.message ?: "invalid pack")
        }
        applyPack(p, resetSize = true)
        return JSONObject().put("ok", true).put("pack", p.summary()).put("source", source)
    }

    // ---- chat (v1.4.0) -----------------------------------------------------

    private fun relayActive(): Boolean = PackStore.relayEnabled(this) && relay != null

    /** Add one chat message to the local history (cap 200) and show agent messages in the bubble. */
    private fun addChatMessage(from: String, text: String): ChatMsg {
        val m = ChatMsg(java.util.UUID.randomUUID().toString(), from, text, System.currentTimeMillis())
        chat.add(m)
        while (chat.size > ChatStore.CAP) chat.removeAt(0)
        ChatStore.save(this, chat)
        if (from == "agent") {
            val recent = chat.takeLast(3).joinToString("\n") { it.text }
            val sec = PackStore.bubbleSeconds(this)
            bubbleText = recent
            bubbleUntil = SystemClock.uptimeMillis() + (sec * 1000f).toLong()
            view?.setBubble(recent, true)
            refreshBubbleLayout()
        }
        refreshChatPanel()
        return m
    }

    private fun refreshChatPanel() {
        val p = chatPanel ?: return
        p.render(chat.takeLast(50), !relayActive())
    }

    private fun openChatPanel() {
        if (destroyed) return
        if (chatPanel != null) {
            refreshChatPanel()
            return
        }
        try {
            val p = ChatPanel(
                this,
                onSend = { t -> sendChatFromPhone(t) },
                onClose = { handler.post { closeChatPanel() } }
            )
            p.render(chat.takeLast(50), !relayActive())
            p.show()
            chatPanel = p
        } catch (e: Exception) {
            Log.w(TAG, "chat panel could not open: ${e.message}")
            showNotice("Chat panel could not open")
        }
    }

    private fun closeChatPanel() {
        val p = chatPanel ?: return
        chatPanel = null
        try {
            p.destroy()
        } catch (_: Exception) {
        }
    }

    private fun sendChatFromPhone(raw: String) {
        val t = raw.trim().take(1000)
        if (t.isEmpty()) return
        addChatMessage("owner", t)
        val r = relay
        if (r != null && PackStore.relayEnabled(this)) {
            Thread {
                try {
                    r.postChat(t)
                } catch (e: Exception) {
                    Log.w(TAG, "chat reply did not reach the relay: ${e.message}")
                }
            }.start()
        }
    }

    private fun doChat(text: String, from: String): JSONObject {
        val t = text.trim()
        if (t.isEmpty()) throw ApiException(400, "field 'text' is required and must not be empty")
        if (t.length > 1000) throw ApiException(400, "'text' is too long (max 1000 characters)")
        val f = if (from == "owner") "owner" else "agent"
        val m = addChatMessage(f, t)
        return JSONObject().put("ok", true).put(
            "message",
            JSONObject().put("id", m.id).put("from", m.from).put("text", m.text).put("ts", m.ts)
        )
    }

    private fun doBubble(args: JSONObject): JSONObject {
        val s = PackStore.applyBubble(this, args)
        view?.let { applyBubbleStyleToView(it) }
        refreshBubbleLayout()
        return JSONObject().put("ok", true).put("bubble", s)
    }

    // ---- notification ------------------------------------------------------

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "Sprite Pet overlay", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Shows while the floating sprite is on screen"
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, SpriteService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val api = if (server?.isRunning == true) "API on :$PORT" else "API off"
        val sn = sensesSummary()
        val sensesText = if (sn == "off") "senses off" else "senses on: $sn"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pet)
            .setContentTitle("Sprite Pet")
            .setContentText("${pack?.name ?: "sprite"} • $api • $sensesText")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_stat_pet, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {
        }
    }
}
