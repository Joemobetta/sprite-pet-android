package com.mobetta.spritepet

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity() {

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
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var switchApi: SwitchCompat
    private lateinit var seekSize: SeekBar

    private var pendingJsonUri: Uri? = null
    private var pendingSheetUri: Uri? = null
    private var resumed = false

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

        updateUi()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateUi()
        seekSize.postDelayed(refreshRunnable, 1000)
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
