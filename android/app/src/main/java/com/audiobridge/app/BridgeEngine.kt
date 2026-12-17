package com.audiobridge.app

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Build
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * Orchestrates the Android side of AudioBridge.
 *  Host  = earphone is connected here; receives + plays the PC's audio and
 *          auto-pauses local media (audio focus) while the stream is active.
 *  Client = captures this phone's system audio and streams it to the PC.
 */
class BridgeEngine(private val appContext: Context) {

    enum class Role { HOST, CLIENT }

    var role: Role = Role.HOST
    var latencyMs: Int = 60

    var isConnected = false; private set
    var isRunning = false; private set
    var peerName: String? = null; private set
    var peerIp: String? = null; private set
    var latencyShown = 0.0; private set
    var remoteAudioActive = false; private set
    var startedAtMillis = 0L; private set

    var onLog: ((String) -> Unit)? = null
    var onStateChanged: (() -> Unit)? = null

    val logHistory = ArrayDeque<String>()

    private val bt = BtControl(appContext)
    private var peerEndpoint: InetSocketAddress? = null
    private var sender: AudioSender? = null
    private var receiver: AudioReceiver? = null
    private var projection: MediaProjection? = null
    @Volatile private var pingRunning = false

    private val audioManager = appContext.getSystemService(AudioManager::class.java)

    // Held while streaming so Wi-Fi doesn't sleep and the CPU stays awake
    // when the screen turns off (audit H2).
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    // Local-speaker mute (Client role): saved media volume, restored on stop.
    private var savedMusicVolume: Int? = null
    @Volatile private var probeActive = false
    private var volumeGuardLogged = false
    private var focusRequest: AudioFocusRequest? = null

    init {
        bt.listener = object : BtControl.Listener {
            override fun onBtConnected() {
                isConnected = true
                log("Bluetooth connected. Sending HELLO…")
                sendHello()
                onStateChanged?.invoke()
            }

            override fun onBtMessage(json: String) = handleControl(json)

            override fun onBtDisconnected(reason: String) {
                val wasRunning = isRunning
                isConnected = false
                peerName = null
                peerIp = null
                peerEndpoint = null
                if (wasRunning) stopInternal(sendBye = false)
                log(reason)
                onStateChanged?.invoke()
            }
        }
    }

    // ------------------------------------------------------------- connection

    fun startListening() {
        bt.startListening()
        log("Listening for incoming Bluetooth connections…")
    }

    fun connectTo(device: BluetoothDevice) {
        val name = try { device.name } catch (e: SecurityException) { null }
        log("Connecting to ${name ?: device.address}…")
        bt.connect(device)
    }

    private fun sendHello() {
        bt.send(
            Protocol.hello(
                Build.MODEL ?: android.os.Build.MANUFACTURER,
                if (role == Role.HOST) "host" else "client",
                BridgeConst.UDP_PORT,
                localIpAddress(),
            )
        )
    }

    private fun handleControl(json: String) {
        val msg = Protocol.parse(json) ?: return
        when (msg.optString("type")) {
            Protocol.TYPE_HELLO -> {
                peerName = msg.optString("deviceName").ifEmpty { null }
                peerIp = msg.optString("ip").ifEmpty { null }
                val ip = msg.optString("ip")
                val port = msg.optInt("udpPort", BridgeConst.UDP_PORT)
                if (ip.isNotEmpty()) peerEndpoint = InetSocketAddress(ip, port)
                log(
                    "Peer: ${peerName ?: "?"} (${msg.optString("deviceType")}, " +
                        "role=${msg.optString("role")}) at $ip:$port"
                )
                onStateChanged?.invoke()
            }

            Protocol.TYPE_AUDIO_START -> {
                if (role == Role.HOST && !remoteAudioActive) {
                    remoteAudioActive = true
                    log("Remote audio started — pausing local media…")
                    requestAudioFocus()
                    onStateChanged?.invoke()
                }
            }

            Protocol.TYPE_AUDIO_STOP -> {
                if (role == Role.HOST && remoteAudioActive) {
                    remoteAudioActive = false
                    log("Remote audio stopped — resuming local media…")
                    abandonAudioFocus()
                    onStateChanged?.invoke()
                }
            }

            Protocol.TYPE_PING -> bt.send(Protocol.pong(msg.optLong("timestamp")))

            Protocol.TYPE_PONG -> {
                val ts = msg.optLong("timestamp")
                if (ts > 0) latencyShown = (System.currentTimeMillis() - ts) / 2.0
            }

            Protocol.TYPE_BYE -> log("Peer disconnected.")
        }
    }

    // ------------------------------------------------------------- streaming

    /** [projection] is required for the Client role, ignored for Host. */
    fun start(proj: MediaProjection?) {
        if (isRunning) return
        if (!isConnected) {
            log("⚠ Connect to the other device first.")
            return
        }
        if (peerEndpoint == null) {
            log("⚠ Waiting for peer HELLO (check the other device is connected)…")
            return
        }

        isRunning = true
        startedAtMillis = System.currentTimeMillis()
        acquireStreamingLocks()

        if (role == Role.HOST) {
            val depth = maxOf(1, latencyMs / BridgeConst.FRAME_MS)
            val r = AudioReceiver(
                peerIp = peerEndpoint?.address?.hostAddress,
                minDepthFrames = depth,
                onStats = { _, _ -> },
                onLog = ::log,
            )
            if (!r.start()) {
                isRunning = false
                releaseStreamingLocks()
                onStateChanged?.invoke()
                return
            }
            receiver = r
            log("Host started — listening for audio stream…")
        } else {
            val p = proj ?: run {
                isRunning = false
                log("⚠ Screen-capture permission is required for Client mode.")
                return
            }
            projection = p
            val s = AudioSender(
                projection = p,
                peerAddress = { peerEndpoint?.address },
                onActivity = { active ->
                    if (!probeActive) {
                        bt.send(if (active) Protocol.audioStart() else Protocol.audioStop())
                        log(
                            if (active) "Local audio detected → AUDIO_START sent"
                            else "Local audio silent → AUDIO_STOP sent"
                        )
                    }
                },
                onLog = ::log,
                onProjectionRevoked = {
                    log("Screen-capture permission revoked — stopping.")
                    stop()
                },
            )
            if (!s.start()) {
                // Transactional start: roll everything back on failure (audit AB-05/AB-06).
                projection = null
                try { p.stop() } catch (e: Exception) {}
                isRunning = false
                releaseStreamingLocks()
                log("⚠ Client start failed — capture could not initialize.")
                onStateChanged?.invoke()
                return
            }
            sender = s
            startPingLoop()
            log("Client started — capturing system audio…")
            validateLocalMute()
        }
        onStateChanged?.invoke()
    }

    /**
     * Mute the phone's media speaker while streaming, then verify the capture
     * path still hears audio (capture is taken before the stream volume on
     * most devices — undocumented). If muting also silences the capture,
     * restore the volume so streaming keeps working.
     */
    private fun validateLocalMute() {
        volumeGuardLogged = false
        Thread {
            var muted = false
            var saved = -1
            try {
                val am = audioManager ?: return@Thread
                if (am.isVolumeFixed) {
                    log("⚠ Fixed-volume device — local speaker not muted.")
                    return@Thread
                }
                saved = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (saved == 0) {
                    log("Media volume already 0.")
                    return@Thread
                }
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                muted = true
                probeActive = true
                sender?.beginProbe()
                playProbeTone()
                val peak = sender?.endProbe() ?: 0
                probeActive = false
                if (peak > 262 && isRunning && role == Role.CLIENT) {
                    savedMusicVolume = saved
                    log("Local speaker muted — sound plays on the other device.")
                } else {
                    // Capture can't hear through the mute, or the session ended
                    // during the probe — restore immediately either way.
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
                    muted = false
                    if (isRunning && role == Role.CLIENT)
                        log("⚠ This phone can't mute while streaming — sound will also play on the phone. Lower phone volume manually if needed.")
                }
            } catch (e: Exception) {
                probeActive = false
                log("Mute check failed: ${e.message}")
            } finally {
                // Guaranteed restoration for every failure/interleaving path:
                // if we muted but never handed ownership to savedMusicVolume,
                // put the user's volume back here (audit AB-05).
                if (muted && saved > 0 && savedMusicVolume == null) {
                    try { audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0) } catch (e: Exception) {}
                }
            }
        }.start()
    }

    private fun acquireStreamingLocks() {
        try {
            val wm = appContext.getSystemService(android.net.wifi.WifiManager::class.java)
            wifiLock = wm?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "AudioBridge:wifi")
                ?.apply { acquire() }
            val pm = appContext.getSystemService(android.os.PowerManager::class.java)
            wakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "AudioBridge:cpu")
                ?.apply { acquire(10 * 60 * 60 * 1000L) } // 10 h safety cap
        } catch (e: Exception) { /* locks are best-effort */ }
    }

    private fun releaseStreamingLocks() {
        try { wifiLock?.release() } catch (e: Exception) {}
        wifiLock = null
        try { wakeLock?.release() } catch (e: Exception) {}
        wakeLock = null
    }

    private fun restoreLocalVolume() {
        val v = savedMusicVolume ?: return
        savedMusicVolume = null
        try { audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0) } catch (_: Exception) {}
    }

    /** 880 Hz test tone, 400 ms, moderate level — used to validate capture after muting. */
    private fun playProbeTone() {
        try {
            val sr = 48000
            val n = sr * 400 / 1000
            val buf = ShortArray(n)
            for (i in 0 until n) {
                val env = minOf(1.0, minOf(i, n - 1 - i) / 4800.0)
                val s = Math.sin(2.0 * Math.PI * 880.0 * i / sr) * 0.35 * env
                buf[i] = (s * 32767).toInt().toShort()
            }
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(
                    android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(n * 2)
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .build()
            track.write(buf, 0, n)
            track.play()
            Thread.sleep(450)
            try { track.stop() } catch (_: Exception) {}
            track.release()
        } catch (_: Exception) { /* probe best-effort */ }
    }

    fun stop() {
        if (!isRunning) return
        stopInternal(sendBye = true)
        log("Streaming stopped.")
        onStateChanged?.invoke()
    }

    private fun stopInternal(sendBye: Boolean) {
        isRunning = false
        pingRunning = false
        releaseStreamingLocks()
        if (role == Role.CLIENT) {
            if (sendBye) bt.send(Protocol.audioStop())
            sender?.let { log("Packets sent this session: ${it.packetsSent}") }
            sender?.stop()
            sender = null
            projection?.stop()
            projection = null
            restoreLocalVolume()
        } else {
            receiver?.stop()
            receiver = null
            if (remoteAudioActive) {
                remoteAudioActive = false
                abandonAudioFocus()
            }
        }
    }

    private fun startPingLoop() {
        pingRunning = true
        Thread {
            while (pingRunning) {
                bt.send(Protocol.ping(System.currentTimeMillis()))
                // Volume keys must not undo the streaming mute.
                if (savedMusicVolume != null && (audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0) != 0) {
                    try { audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) } catch (_: Exception) {}
                    if (!volumeGuardLogged) {
                        volumeGuardLogged = true
                        log("Volume key ignored — speaker stays muted while streaming.")
                    }
                }
                try {
                    Thread.sleep(2000)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }.apply { isDaemon = true; name = "ab-ping"; start() }
    }

    // ------------------------------------------------------------- stats

    val packetsSent: Long get() = sender?.packetsSent ?: 0L
    val packetsReceived: Long get() = receiver?.packetsReceived ?: 0L
    val packetsLost: Long get() = receiver?.packetsLost ?: 0L

    // --------------------------------------------------- auto-pause (host)

    private fun requestAudioFocus() {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .build()
        if (audioManager?.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = req
        }
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    // ------------------------------------------------------------- helpers

    fun log(line: String) {
        logHistory.addLast(line)
        while (logHistory.size > 200) logHistory.removeFirst()
        onLog?.invoke(line)
    }

    private fun localIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        return addr.hostAddress ?: "0.0.0.0"
                    }
                }
            }
        } catch (e: Exception) { /* fall through */ }
        return "0.0.0.0"
    }

    fun dispose() {
        stop()
        bt.close()
        abandonAudioFocus()
    }
}
