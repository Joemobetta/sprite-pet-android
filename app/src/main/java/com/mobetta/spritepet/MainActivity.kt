package com.mobetta.spritepet

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import android.net.Uri
import android.os.Build
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity() {

    companion object {
        const val ACTION_ASK_SENSE = "com.mobetta.spritepet.action.ASK_SENSE"
        const val EXTRA_SENSE = "sense"
    }

    private lateinit var prefs: SharedPreferences
    private lateinit var tvOverlay: TextView
    private lateinit var tvService: TextView
    private lateinit var tvApi: TextView
    private lateinit var tvPack: TextView
    private lateinit var tvKey: TextView
    private lateinit var tvSize: TextView
    private lateinit var tvHint: TextView
    private lateinit var tvRelay: TextView
    private lateinit var etRelayUrl: EditText
    private lateinit var etDeviceId: EditText
    private lateinit var etDeviceKey: EditText
    private lateinit var switchRelay: SwitchCompat
    private lateinit var switchEye: SwitchCompat
    private lateinit var switchEar: SwitchCompat
    private lateinit var switchCam: SwitchCompat
    private lateinit var tvSenses: TextView
    private lateinit var tvSenseMsg: TextView
    private lateinit var tvAgentsStatus: TextView
    private lateinit var btnAgentsRefresh: Button
    private lateinit var agentsList: LinearLayout
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var switchApi: SwitchCompat
    private lateinit var seekSize: SeekBar

    private var pendingJsonUri: Uri? = null
    private var pendingSheetUri: Uri? = null
    private var resumed = false
    private var pendingSense: String? = null
    private var updatingSenses = false
    private var agentsLoading = false

    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!resumed) return
            updateUi()
            seekSize.postDelayed(this, 1000)
        }
    }

    private val pickPack = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        onPackUris(uris)
    }

    private val pickSheet = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val json = pendingJsonUri
        pendingJsonUri = null
        if (uri != null && json != null) loadPackFromUris(json, uri) else if (uri == null) toast("Pick cancelled")
    }

    private val pickJson = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val sheet = pendingSheetUri
        pendingSheetUri = null
        if (uri != null && sheet != null) loadPackFromUris(uri, sheet) else if (uri == null) toast("Pick cancelled")
    }

    private val requestNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ---- sense permission launchers ----------------------------------------

    private val screenCap = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val kind = pendingSense
        pendingSense = null
        val svc = SpriteService.instance
        if (res.resultCode == Activity.RESULT_OK && res.data != null && kind != null && svc != null) {
            svc.enableSense(kind, res.resultCode, res.data)
        } else {
            val m = when (kind) {
                "eye" -> "Eye needs screen permission"
                "ear" -> "Ear needs screen permission"
                else -> "Screen permission was not given"
            }
            senseFail(m)
        }
        refreshSenseUi()
    }

    private val micPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val kind = pendingSense
        if (!granted) {
            pendingSense = null
            senseFail("Ear needs mic permission")
            refreshSenseUi()
            return@registerForActivityResult
        }
        if (kind == "ear") continueEar() else pendingSense = null
    }

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val kind = pendingSense
        pendingSense = null
        if (granted && kind == "camera") {
            SpriteService.instance?.enableSense("camera")
        } else if (!granted) {
            senseFail("Camera needs camera permission")
        }
        refreshSenseUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PackStore.prefs(this)
        PackStore.ensureBuiltin(this)
        PackStore.apiKey(this)

        tvOverlay = findViewById(R.id.tvOverlay)
        tvService = findViewById(R.id.tvService)
        tvApi = findViewById(R.id.tvApi)
        tvPack = findViewById(R.id.tvPack)
        tvKey = findViewById(R.id.tvKey)
        tvSize = findViewById(R.id.tvSize)
        tvHint = findViewById(R.id.tvHint)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        switchApi = findViewById(R.id.switchApi)
        seekSize = findViewById(R.id.seekSize)
        tvRelay = findViewById(R.id.tvRelay)
        etRelayUrl = findViewById(R.id.etRelayUrl)
        etDeviceId = findViewById(R.id.etDeviceId)
        etDeviceKey = findViewById(R.id.etDeviceKey)
        switchRelay = findViewById(R.id.switchRelay)
        switchEye = findViewById(R.id.switchEye)
        switchEar = findViewById(R.id.switchEar)
        switchCam = findViewById(R.id.switchCam)
        tvSenses = findViewById(R.id.tvSenses)
        tvSenseMsg = findViewById(R.id.tvSenseMsg)
        tvAgentsStatus = findViewById(R.id.tvAgentsStatus)
        btnAgentsRefresh = findViewById(R.id.btnAgentsRefresh)
        agentsList = findViewById(R.id.agentsList)
        btnAgentsRefresh.setOnClickListener { loadAgents() }
        val btnSaveRelay = findViewById<Button>(R.id.btnSaveRelay)

        val btnPermission = findViewById<Button>(R.id.btnPermission)
        val btnCopyKey = findViewById<Button>(R.id.btnCopyKey)
        val btnPickPack = findViewById<Button>(R.id.btnPickPack)
        val btnSay = findViewById<Button>(R.id.btnSay)
        val btnReact = findViewById<Button>(R.id.btnReact)
        val btnLeft = findViewById<Button>(R.id.btnLeft)
        val btnRight = findViewById<Button>(R.id.btnRight)

        switchApi.isChecked = prefs.getBoolean(PackStore.KEY_API_ENABLED, true)
        seekSize.max = (PackStore.MAX_SIZE_DP - PackStore.MIN_SIZE_DP).toInt()

        btnPermission.setOnClickListener { openOverlaySettings() }
        btnStart.setOnClickListener { startOverlay() }
        btnStop.setOnClickListener {
            SpriteService.stop(this)
            seekSize.postDelayed({ updateUi() }, 300)
        }
        btnCopyKey.setOnClickListener { copyKey() }
        switchApi.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(PackStore.KEY_API_ENABLED, checked).apply()
            if (SpriteService.isRunning()) {
                SpriteService.instance?.syncServer()
                seekSize.postDelayed({ updateUi() }, 400)
            } else {
                updateUi()
            }
        }
        btnPickPack.setOnClickListener {
            try {
                pickPack.launch(arrayOf("*/*"))
            } catch (e: Exception) {
                toast("No file picker found on this phone")
            }
        }
        seekSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dp = PackStore.progressToSize(progress)
                tvSize.text = "Sprite size: ${dp.toInt()} dp"
                if (SpriteService.isRunning()) {
                    SpriteService.instance?.uiSetSizeDp(dp)
                } else {
                    prefs.edit().putFloat(PackStore.KEY_SIZE_DP, dp).apply()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        btnSay.setOnClickListener { withService { it.uiSay("hi") } }

        etRelayUrl.setText(PackStore.relayUrl(this))
        etDeviceId.setText(PackStore.deviceId(this))
        etDeviceKey.setText(PackStore.deviceKey(this))
        switchRelay.isChecked = PackStore.relayEnabled(this)
        btnSaveRelay.setOnClickListener { saveRelay() }
        switchRelay.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(PackStore.KEY_RELAY_ENABLED, checked).apply()
            if (SpriteService.isRunning()) {
                SpriteService.instance?.syncRelay()
                seekSize.postDelayed({ updateUi() }, 400)
            } else {
                updateUi()
            }
        }
        btnReact.setOnClickListener { withService { it.uiReact() } }
        val step = 40f * resources.displayMetrics.density
        btnLeft.setOnClickListener { withService { it.uiMoveBy(-step) } }
        btnRight.setOnClickListener { withService { it.uiMoveBy(step) } }

        // Senses: three toggles + settings. Each toggle asks for its own permission.
        switchEye.setOnCheckedChangeListener { _, checked ->
            if (updatingSenses) return@setOnCheckedChangeListener
            if (checked) askSense("eye") else {
                SpriteService.instance?.disableSense("eye")
                refreshSenseUi()
            }
        }
        switchEar.setOnCheckedChangeListener { _, checked ->
            if (updatingSenses) return@setOnCheckedChangeListener
            if (checked) askSense("ear") else {
                SpriteService.instance?.disableSense("ear")
                refreshSenseUi()
            }
        }
        switchCam.setOnCheckedChangeListener { _, checked ->
            if (updatingSenses) return@setOnCheckedChangeListener
            if (checked) askSense("camera") else {
                SpriteService.instance?.disableSense("camera")
                refreshSenseUi()
            }
        }
        val earSecs = intArrayOf(2, 3, 4, 5, 6, 8, 10, 15)
        val eyeRates = intArrayOf(500, 1000, 2000, 5000)
        val quals = intArrayOf(40, 60, 80)
        setupSpinner(
            R.id.spEarMode,
            listOf("Device sound (Android 10+)", "Phone mic"),
            if (PackStore.audioMode(this) == PackStore.AUDIO_MODE_MIC) 1 else 0
        ) { pos ->
            val m = if (pos == 1) PackStore.AUDIO_MODE_MIC else PackStore.AUDIO_MODE_DEVICE
            if (m != PackStore.audioMode(this)) {
                prefs.edit().putString(PackStore.KEY_AUDIO_MODE, m).apply()
                val svc = SpriteService.instance
                if (svc != null && svc.senseOn("ear")) {
                    svc.disableSense("ear")
                    toast("Ear turned off; turn it on again to use the new source")
                    refreshSenseUi()
                }
            }
        }
        setupSpinner(
            R.id.spEarSeconds,
            earSecs.map { "$it s" },
            earSecs.indexOf(PackStore.earSeconds(this)).coerceAtLeast(0)
        ) { pos -> prefs.edit().putInt(PackStore.KEY_EAR_SECONDS, earSecs[pos]).apply() }
        setupSpinner(
            R.id.spEyeRate,
            listOf("0.5 s (2 frames/s)", "1 s (1 frame/s)", "2 s", "5 s"),
            eyeRates.indexOf(PackStore.eyeIntervalMs(this)).coerceAtLeast(0)
        ) { pos -> prefs.edit().putInt(PackStore.KEY_EYE_INTERVAL_MS, eyeRates[pos]).apply() }
        setupSpinner(
            R.id.spQuality,
            listOf("Low", "Medium", "High"),
            quals.indexOf(PackStore.jpegQuality(this)).coerceAtLeast(0)
        ) { pos -> prefs.edit().putInt(PackStore.KEY_JPEG_QUALITY, quals[pos]).apply() }

        updateUi()
        handleAskIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAskIntent(intent)
    }

    private fun handleAskIntent(intent: Intent?) {
        if (intent?.action != ACTION_ASK_SENSE) return
        val kind = intent.getStringExtra(EXTRA_SENSE) ?: return
        intent.action = null
        seekSize.post { askSense(kind) }
    }

    private fun setupSpinner(id: Int, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val sp = findViewById<Spinner>(id)
        val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        sp.adapter = ad
        sp.setSelection(selected.coerceIn(0, labels.size - 1), false)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                onPick(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    /** Ask for the permission or consent that [kind] needs, then let the service turn it on. */
    private fun askSense(kind: String) {
        if (SpriteService.instance == null) {
            toast("Start the overlay first")
            refreshSenseUi()
            return
        }
        pendingSense = kind
        when (kind) {
            "eye" -> launchProjection()
            "camera" -> {
                if (hasPerm(Manifest.permission.CAMERA)) {
                    pendingSense = null
                    SpriteService.instance?.enableSense("camera")
                    refreshSenseUi()
                } else {
                    try {
                        camPerm.launch(Manifest.permission.CAMERA)
                    } catch (e: Exception) {
                        pendingSense = null
                        toast("Camera permission could not be requested")
                        refreshSenseUi()
                    }
                }
            }
            "ear" -> {
                if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
                    try {
                        micPerm.launch(Manifest.permission.RECORD_AUDIO)
                    } catch (e: Exception) {
                        pendingSense = null
                        toast("Microphone permission could not be requested")
                        refreshSenseUi()
                    }
                } else {
                    continueEar()
                }
            }
        }
    }

    private fun continueEar() {
        val svc = SpriteService.instance
        if (svc == null) {
            pendingSense = null
            toast("Start the overlay first")
            refreshSenseUi()
            return
        }
        if (PackStore.audioMode(this) == PackStore.AUDIO_MODE_MIC) {
            pendingSense = null
            svc.enableSense("ear")
            refreshSenseUi()
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            pendingSense = null
            senseFail("Device sound needs Android 10 or newer; use Phone mic instead")
            refreshSenseUi()
            return
        }
        pendingSense = "ear"
        launchProjection()
    }

    private fun launchProjection() {
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCap.launch(mgr.createScreenCaptureIntent())
        } catch (e: Exception) {
            pendingSense = null
            senseFail("Eye needs screen permission")
            refreshSenseUi()
        }
    }

    private fun refreshSenseUi() {
        updateUi()
        seekSize.postDelayed({ updateUi() }, 500)
    }

    /** Plain, persistent sense message under the Senses heading (no scrolling toast). */
    private fun senseFail(msg: String) {
        tvSenseMsg.text = msg
        tvSenseMsg.visibility = TextView.VISIBLE
        SpriteService.instance?.showNotice(msg)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateUi()
        seekSize.postDelayed(refreshRunnable, 1000)
        if (PackStore.relayUrl(this).isNotEmpty() && PackStore.deviceKey(this).isNotEmpty()) loadAgents()
    }

    // ---- Agents (phone view of the relay registry; on/off only, no keys) ----

    private fun loadAgents() {
        if (agentsLoading) return
        if (PackStore.relayUrl(this).isEmpty() || PackStore.deviceKey(this).isEmpty()) {
            tvAgentsStatus.text = "Agents: set the relay URL and device key first"
            return
        }
        agentsLoading = true
        tvAgentsStatus.text = "Agents: loading…"
        btnAgentsRefresh.isEnabled = false
        Thread {
            try {
                val arr = AgentsApi.list(this)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnAgentsRefresh.isEnabled = true
                    showAgents(arr)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    agentsLoading = false
                    btnAgentsRefresh.isEnabled = true
                    tvAgentsStatus.text = "Agents: error (${e.message ?: "could not reach the relay"})"
                }
            }
        }.start()
    }

    private fun showAgents(arr: JSONArray) {
        agentsList.removeAllViews()
        var on = 0
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            if (a.optBoolean("enabled", false)) on++
            agentsList.addView(agentRow(a))
        }
        agentsLoading = false
        tvAgentsStatus.text = when {
            arr.length() == 0 -> "Agents: none yet (the owner makes keys with the admin curl)"
            else -> "Agents: ${arr.length()} (${on} on, ${arr.length() - on} off)"
        }
    }

    private fun agentRow(a: JSONObject): android.view.View {
        val d = resources.displayMetrics.density
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
        val tv = TextView(this)
        tv.text = "${a.optString("name", "?")}\n${lastSeenText(a.optLong("lastUsedAt", 0L))}"
        tv.textSize = 14f
        tv.setTextColor(ContextCompat.getColor(this, R.color.ink))
        row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sw = SwitchCompat(this)
        sw.isChecked = a.optBoolean("enabled", false)
        val id = a.optString("id", "")
        val name = a.optString("name", "agent")
        sw.setOnCheckedChangeListener { btn, checked ->
            btn.isEnabled = false
            setAgentEnabled(id, name, checked)
        }
        row.addView(sw)
        return row
    }

    private fun setAgentEnabled(id: String, name: String, enabled: Boolean) {
        tvAgentsStatus.text = "Agents: saving…"
        Thread {
            try {
                AgentsApi.setEnabled(this, id, enabled)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast("$name is now ${if (enabled) "on" else "off"}")
                    agentsLoading = false
                    loadAgents()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    toast("Could not change $name: ${e.message ?: "relay error"}")
                    agentsLoading = false
                    loadAgents()
                }
            }
        }.start()
    }

    private fun lastSeenText(ts: Long): String {
        if (ts <= 0L) return "never used"
        val d = System.currentTimeMillis() - ts
        return when {
            d < 60000L -> "last seen just now"
            d < 3600000L -> "last seen ${d / 60000L} min ago"
            d < 86400000L -> "last seen ${d / 3600000L} h ago"
            else -> "last seen ${d / 86400000L} d ago"
        }
    }

    override fun onPause() {
        resumed = false
        seekSize.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    // ---- UI state ----------------------------------------------------------

    private fun updateUi() {
        val overlay = Settings.canDrawOverlays(this)
        tvOverlay.text = if (overlay) "Appear on top: granted" else "Appear on top: NOT granted (use the button below)"

        val running = SpriteService.isRunning()
        tvService.text = if (running) "Overlay service: running" else "Overlay service: stopped"

        val enabled = prefs.getBoolean(PackStore.KEY_API_ENABLED, true)
        tvApi.text = if (running) {
            SpriteService.instance?.apiStatusText() ?: "Local API: starting…"
        } else if (enabled) {
            "Local API: starts with the overlay (port ${SpriteService.PORT})"
        } else {
            "Local API: off"
        }

        tvPack.text = "Pack: ${PackStore.activeName(this)} [${PackStore.activeSource(this)}]"

        tvRelay.text = when {
            !PackStore.relayEnabled(this) -> "Relay: off"
            running -> SpriteService.instance?.relayStatusText() ?: "Relay: connecting…"
            else -> "Relay: on (connects when the overlay is running)"
        }
        val svc = SpriteService.instance
        val eyeOn = running && svc != null && svc.senseOn("eye")
        val earOn = running && svc != null && svc.senseOn("ear")
        val camOn = running && svc != null && svc.senseOn("camera")
        updatingSenses = true
        switchEye.isChecked = eyeOn
        switchEar.isChecked = earOn
        switchCam.isChecked = camOn
        updatingSenses = false
        switchEye.isEnabled = running
        switchEar.isEnabled = running
        switchCam.isEnabled = running
        tvSenses.text = when {
            !running -> "Senses: off (senses work while the overlay runs)"
            eyeOn || earOn || camOn -> "Senses: ${svc?.sensesSummary() ?: "off"}"
            else -> "Senses: off"
        }
        val notice = if (running) (svc?.lastSenseNotice() ?: "") else ""
        if (notice.isNotEmpty()) {
            if (tvSenseMsg.text.toString() != notice) tvSenseMsg.text = notice
            tvSenseMsg.visibility = TextView.VISIBLE
        } else if (tvSenseMsg.visibility == TextView.VISIBLE) {
            tvSenseMsg.text = ""
            tvSenseMsg.visibility = TextView.GONE
        }

        val key = PackStore.apiKey(this)
        if (tvKey.text.toString() != key) tvKey.text = key

        btnStart.isEnabled = !running
        btnStop.isEnabled = running

        val dp = PackStore.activeSizeDp(this)
        val progress = PackStore.sizeToProgress(dp)
        if (seekSize.progress != progress) seekSize.progress = progress
        tvSize.text = "Sprite size: ${dp.toInt()} dp"

        tvHint.text = "From a laptop over USB:\n" +
            "  adb forward tcp:${SpriteService.PORT} tcp:${SpriteService.PORT}\n" +
            "  curl -H \"Authorization: Bearer \$KEY\" http://127.0.0.1:${SpriteService.PORT}/state\n" +
            "The API listens on port ${SpriteService.PORT} on all interfaces while the overlay runs. " +
            "See README.md for every endpoint."
    }

    // ---- overlay control ---------------------------------------------------

    private fun startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Allow \"Appear on top\" first")
            openOverlaySettings()
            return
        }
        prefs.edit().putBoolean(PackStore.KEY_API_ENABLED, switchApi.isChecked).apply()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            try {
                requestNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: Exception) {
            }
        }
        SpriteService.start(this)
        seekSize.postDelayed({ updateUi() }, 600)
    }

    private fun openOverlaySettings() {
        val direct = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        try {
            startActivity(direct)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (e2: Exception) {
                toast("Open Settings > Apps > Special access > Appear on top")
            }
        }
    }

    private fun copyKey() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Sprite Pet API key", PackStore.apiKey(this)))
        toast("API key copied")
    }

    private fun saveRelay() {
        val url = etRelayUrl.text.toString().trim().ifEmpty { PackStore.DEFAULT_RELAY_URL }
        val dev = etDeviceId.text.toString().trim().ifEmpty { PackStore.DEFAULT_DEVICE_ID }
        val key = etDeviceKey.text.toString().trim().ifEmpty { PackStore.DEFAULT_DEVICE_KEY }
        prefs.edit()
            .putString(PackStore.KEY_RELAY_URL, url)
            .putString(PackStore.KEY_DEVICE_ID, dev)
            .putString(PackStore.KEY_DEVICE_KEY, key)
            .putBoolean(PackStore.KEY_RELAY_ENABLED, switchRelay.isChecked)
            .apply()
        etRelayUrl.setText(url)
        etDeviceId.setText(dev)
        etDeviceKey.setText(key)
        if (SpriteService.isRunning()) {
            SpriteService.instance?.syncRelay()
            toast("Relay settings saved")
        } else {
            toast("Relay settings saved. Start the overlay to connect.")
        }
        updateUi()
        seekSize.postDelayed({ updateUi() }, 500)
    }

    private inline fun withService(block: (SpriteService) -> Unit) {
        val s = SpriteService.instance
        if (s == null) toast("Start the overlay first") else block(s)
    }

    // ---- pack picking (SAF) ------------------------------------------------

    private fun onPackUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        var json: Uri? = null
        var sheet: Uri? = null
        for (u in uris) {
            when (kindOf(u)) {
                1 -> if (json == null) json = u
                2 -> if (sheet == null) sheet = u
            }
        }
        when {
            json != null && sheet != null -> loadPackFromUris(json, sheet)
            json != null -> {
                pendingJsonUri = json
                toast("Now pick the sheet PNG")
                try {
                    pickSheet.launch(arrayOf("image/*"))
                } catch (e: Exception) {
                    pendingJsonUri = null
                    toast("No image picker found")
                }
            }
            sheet != null -> {
                pendingSheetUri = sheet
                toast("Now pick sprite.json")
                try {
                    pickJson.launch(arrayOf("*/*"))
                } catch (e: Exception) {
                    pendingSheetUri = null
                    toast("No file picker found")
                }
            }
            else -> toast("Select sprite.json and sheet.png")
        }
    }

    /** 1 = json, 2 = image, 0 = unknown */
    private fun kindOf(uri: Uri): Int {
        val name = displayName(uri)?.lowercase() ?: ""
        val mime = contentResolver.getType(uri)?.lowercase() ?: ""
        if (name.endsWith(".json") || mime.contains("json")) return 1
        if (name.endsWith(".png") || mime.startsWith("image/")) return 2
        return 0
    }

    private fun displayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun loadPackFromUris(jsonUri: Uri, sheetUri: Uri) {
        toast("Loading pack…")
        Thread {
            try {
                val jsonText = String(readBytes(jsonUri, PackStore.MAX_JSON_BYTES), Charsets.UTF_8)
                val sheetBytes = readBytes(sheetUri, PackStore.MAX_SHEET_BYTES)
                val p = PackStore.install(applicationContext, jsonText, sheetBytes, "device")
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    SpriteService.instance?.reloadPack()
                    updateUi()
                    toast("Pack \"${p.name}\" loaded")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        toast("Could not load pack: ${e.message ?: "unknown error"}")
                    }
                }
            }
        }.start()
    }

    private fun readBytes(uri: Uri, max: Int): ByteArray {
        val input = contentResolver.openInputStream(uri) ?: throw PackException("cannot open the selected file")
        input.use { ins ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                total += n
                if (total > max) throw PackException("file is larger than ${max / 1024} KB")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
