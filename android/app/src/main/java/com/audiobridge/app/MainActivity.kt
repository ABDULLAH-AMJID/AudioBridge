package com.audiobridge.app

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var engine: BridgeEngine

    private lateinit var statusPill: TextView
    private lateinit var roleGroup: RadioGroup
    private lateinit var radioHost: RadioButton
    private lateinit var radioClient: RadioButton
    private lateinit var btSpinner: Spinner
    private lateinit var btnRefresh: Button
    private lateinit var btnConnect: Button
    private lateinit var peerText: TextView
    private lateinit var latencySpinner: Spinner
    private lateinit var captureNote: TextView
    private lateinit var statLatency: TextView
    private lateinit var statSent: TextView
    private lateinit var statReceived: TextView
    private lateinit var statLost: TextView
    private lateinit var statUptime: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var hintText: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView

    private var btDevices: List<BluetoothDevice> = emptyList()
    private var pendingClientStart = false

    private val statsHandler = Handler(Looper.getMainLooper())
    private val statsTick = object : Runnable {
        override fun run() {
            updateStats()
            statsHandler.postDelayed(this, 700)
        }
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            refreshBtDevices()
            if (pendingClientStart) {
                pendingClientStart = false
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) launchCapture()
                else toast("Microphone permission is required to stream audio.")
            }
        }

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                startServiceWith(BridgeEngine.Role.CLIENT, result.resultCode, result.data!!)
            } else {
                toast("Screen capture permission denied.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        engine = BridgeEngineHolder.getOrCreate(this)
        bindViews()
        wireEvents()

        val missing = missingPermissions()
        if (missing.isNotEmpty()) permissionLauncher.launch(missing)
    }

    override fun onStart() {
        super.onStart()
        engine.onLog = { line -> runOnUiThread { appendLog(line) } }
        engine.onStateChanged = { runOnUiThread { refreshUi() } }
        // Replay the log we may have missed while backgrounded.
        logText.text = ""
        engine.logHistory.forEach { appendLog(it) }
        refreshUi()
        updateStats()
        statsHandler.post(statsTick)
    }

    override fun onStop() {
        statsHandler.removeCallbacks(statsTick)
        engine.onLog = null
        engine.onStateChanged = null
        super.onStop()
    }

    // ------------------------------------------------------------- wiring

    private fun bindViews() {
        statusPill = findViewById(R.id.statusPill)
        roleGroup = findViewById(R.id.roleGroup)
        radioHost = findViewById(R.id.radioHost)
        radioClient = findViewById(R.id.radioClient)
        btSpinner = findViewById(R.id.btSpinner)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnConnect = findViewById(R.id.btnConnect)
        peerText = findViewById(R.id.peerText)
        latencySpinner = findViewById(R.id.latencySpinner)
        captureNote = findViewById(R.id.captureNote)
        statLatency = findViewById(R.id.statLatency)
        statSent = findViewById(R.id.statSent)
        statReceived = findViewById(R.id.statReceived)
        statLost = findViewById(R.id.statLost)
        statUptime = findViewById(R.id.statUptime)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        hintText = findViewById(R.id.hintText)
        logScroll = findViewById(R.id.logScroll)
        logText = findViewById(R.id.logText)

        ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("Ultra low (~30 ms buffer)", "Balanced (~60 ms buffer)", "Stable (~120 ms buffer)")
        ).also { latencySpinner.adapter = it }
        latencySpinner.setSelection(1)
    }

    private fun wireEvents() {
        roleGroup.setOnCheckedChangeListener { _, checkedId ->
            engine.role =
                if (checkedId == R.id.radioClient) BridgeEngine.Role.CLIENT else BridgeEngine.Role.HOST
            captureNote.visibility =
                if (engine.role == BridgeEngine.Role.CLIENT) View.VISIBLE else View.GONE
            refreshUi()
        }

        btnRefresh.setOnClickListener { refreshBtDevices() }

        btnConnect.setOnClickListener {
            val idx = btSpinner.selectedItemPosition
            if (idx in btDevices.indices) engine.connectTo(btDevices[idx])
            else toast("Select a paired Bluetooth device first.")
        }

        latencySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p0: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                engine.latencyMs = intArrayOf(30, 60, 120)[pos.coerceIn(0, 2)]
            }
            override fun onNothingSelected(p0: AdapterView<*>?) {}
        }

        btnStart.setOnClickListener {
            when {
                engine.role == BridgeEngine.Role.CLIENT &&
                    !hasPermission(Manifest.permission.RECORD_AUDIO) -> {
                    pendingClientStart = true
                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                }
                engine.role == BridgeEngine.Role.CLIENT -> launchCapture()
                else -> startServiceWith(BridgeEngine.Role.HOST, 0, null)
            }
        }

        btnStop.setOnClickListener {
            val i = Intent(this, BridgeService::class.java).apply {
                action = BridgeService.ACTION_STOP
            }
            startService(i)
        }

        refreshBtDevices()
    }

    // ------------------------------------------------------------- actions

    private fun launchCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startServiceWith(role: BridgeEngine.Role, resultCode: Int, data: Intent?) {
        val i = Intent(this, BridgeService::class.java).apply {
            action = BridgeService.ACTION_START
            putExtra(BridgeService.EXTRA_ROLE, if (role == BridgeEngine.Role.CLIENT) "client" else "host")
            putExtra(BridgeService.EXTRA_LATENCY, engine.latencyMs)
            if (data != null) {
                putExtra(BridgeService.EXTRA_RESULT_CODE, resultCode)
                putExtra(BridgeService.EXTRA_RESULT_DATA, data)
            }
        }
        ContextCompat.startForegroundService(this, i)
    }

    private fun refreshBtDevices() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            toast("Bluetooth not available on this device.")
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            // Re-prompt only while the system still allows it; otherwise point to Settings
            // (avoids an endless denial loop — the first request happens in onCreate).
            if (shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                permissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
            } else {
                toast("Allow Bluetooth in Settings → Apps → AudioBridge → Permissions.")
            }
            return
        }
        btDevices = try {
            adapter.bondedDevices?.toList() ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
        val labels = btDevices.map {
            "${it.name ?: "Unknown device"} (${it.address})"
        }.ifEmpty { listOf("No paired devices — pair the PC first") }
        btSpinner.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        if (btDevices.isEmpty()) {
            appendLog("No paired Bluetooth devices. Pair this phone with the PC in Windows Bluetooth settings.")
        }
    }

    // ------------------------------------------------------------- UI state

    private fun refreshUi() {
        val running = engine.isRunning
        val connected = engine.isConnected

        when {
            running -> {
                statusPill.setBackgroundResource(R.drawable.pill_green)
                statusPill.text =
                    if (engine.remoteAudioActive) "Streaming — PC audio active" else "Streaming"
            }
            connected -> {
                statusPill.setBackgroundResource(R.drawable.pill_amber)
                statusPill.text = "Connected — press Start"
            }
            else -> {
                statusPill.setBackgroundResource(R.drawable.pill_gray)
                statusPill.text = "Disconnected"
            }
        }

        btnStart.isEnabled = connected && !running
        btnStop.isEnabled = running
        radioHost.isEnabled = !running
        radioClient.isEnabled = !running
        btSpinner.isEnabled = !running
        btnRefresh.isEnabled = !running
        btnConnect.isEnabled = !running && !connected

        peerText.text = if (connected) {
            "Connected to: ${engine.peerName ?: "peer"} (${engine.peerIp ?: "?"})"
        } else {
            "Not connected. Pair this phone with the PC in Windows Bluetooth settings first, then select it above."
        }

        hintText.text = when {
            running && engine.remoteAudioActive -> "PC audio is playing — local media is paused."
            running -> "Streaming — keep both apps open."
            connected -> "Press Start on both devices after connecting."
            else -> "Pair via Bluetooth, connect, then press Start."
        }
    }

    private fun updateStats() {
        statLatency.text =
            if (engine.latencyShown > 0) "${engine.latencyShown.roundToInt()} ms" else "—"
        statSent.text = engine.packetsSent.toString()
        statReceived.text = engine.packetsReceived.toString()
        statLost.text = engine.packetsLost.toString()
        statUptime.text = if (engine.isRunning) {
            val s = (System.currentTimeMillis() - engine.startedAtMillis) / 1000
            "Uptime: %02d:%02d".format(s / 60, s % 60)
        } else {
            "Uptime: —"
        }
    }

    private fun appendLog(line: String) {
        logText.append("[${timeFormat.format(Date())}] $line\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ------------------------------------------------------------- helpers

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun missingPermissions(): Array<String> {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31 && !hasPermission(Manifest.permission.BLUETOOTH_CONNECT))
            need += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS))
            need += Manifest.permission.POST_NOTIFICATIONS
        return need.toTypedArray()
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
