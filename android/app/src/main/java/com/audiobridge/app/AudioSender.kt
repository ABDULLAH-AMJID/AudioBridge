package com.audiobridge.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioPlaybackCaptureConfiguration
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Timer
import java.util.TimerTask

/**
 * Client-side capture: taps the device's system audio via AudioPlaybackCapture
 * (MediaProjection), slices it into 5 ms PCM16 frames, detects real audio
 * activity, and sends frames over UDP to the Host.
 */
class AudioSender(
    private val projection: MediaProjection,
    private val peerAddress: () -> InetAddress?,
    private val onActivity: (Boolean) -> Unit,
    private val onLog: (String) -> Unit,
    private val onProjectionRevoked: () -> Unit = {},
) {
    @Volatile private var running = false
    private var record: AudioRecord? = null
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null
    private var watchdog: Timer? = null

    @Volatile private var active = false
    @Volatile private var lastActiveAt = 0L
    private var seq = 0

    // Mute-validation probe: while set, peak levels of captured frames are
    // recorded so the caller can verify capture still works after muting.
    @Volatile private var probeUntil = 0L
    @Volatile private var probePeak = 0

    fun beginProbe() {
        probePeak = 0
        probeUntil = System.currentTimeMillis() + 1500
    }

    fun endProbe(): Int {
        probeUntil = 0
        return probePeak
    }

    var packetsSent = 0L
        private set

    /** Starts capture. Returns false if initialization failed (engine must roll back). */
    fun start(): Boolean {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(BridgeConst.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            BridgeConst.SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)

        val rec = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf * 2, BridgeConst.FRAME_BYTES * 8))
            .build()

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onLog("⚠ AudioRecord failed to initialize — is another app holding the mic?")
            return false
        }

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (running) {
                    onLog("Screen-capture consent revoked — capture stopped.")
                    stop()
                    onProjectionRevoked()
                }
            }
        }, null)

        record = rec
        // Bind the advertised port: punch packets arrive here and audio leaves
        // from the same port the peer punches to. No silent fallback — HELLO
        // advertises this port, so an ephemeral port would break the path.
        socket = try {
            DatagramSocket(BridgeConst.UDP_PORT)
        } catch (e: Exception) {
            rec.release()
            record = null
            onLog("⚠ UDP port ${BridgeConst.UDP_PORT} is busy — close the app using it and retry.")
            return false
        }
        running = true
        packetsSent = 0

        rec.startRecording()

        // Watchdog: if reads stall (no frames at all) still fire the silence event.
        watchdog = Timer("ab-activity", true).apply {
            scheduleAtFixedRate(object : TimerTask() {
                override fun run() {
                    if (running && active && System.currentTimeMillis() - lastActiveAt > 1500) {
                        active = false
                        onActivity(false)
                    }
                }
            }, 500, 500)
        }

        // Punch listener: hearing one proves the PC→phone path is open
        // (and that the host's firewall-hole is being maintained).
        Thread {
            val rbuf = ByteArray(64)
            var logged = false
            while (running) {
                try {
                    val pkt = DatagramPacket(rbuf, rbuf.size)
                    socket?.receive(pkt)
                    if (!logged && pkt.length in 1..13) {
                        logged = true
                        onLog("UDP path OK — punch received from the other device.")
                    }
                } catch (e: Exception) {
                    if (!running) break
                }
            }
        }.apply { isDaemon = true; name = "ab-punch"; start() }

        thread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val frame = ByteArray(BridgeConst.FRAME_BYTES)
            var have = 0
            while (running) {
                val n = rec.read(frame, have, frame.size - have)
                if (n < 0) {
                    onLog("Capture read error ($n) — audio capture stopped.")
                    break
                }
                if (n == 0) {
                    try { Thread.sleep(5) } catch (e: InterruptedException) { break }
                    continue
                }
                have += n
                if (have < frame.size) continue   // accumulate to one exact 5 ms frame
                have = 0

                // Activity detection on PCM16 peak (threshold ≈ 0.008 full scale).
                var peak = 0
                var i = 0
                while (i + 1 < frame.size) {
                    val v = (frame[i].toInt() and 0xff) or (frame[i + 1].toInt() shl 8)
                    val s = if (v >= 32768) v - 65536 else v
                    val a = if (s < 0) -s else s
                    if (a > peak) peak = a
                    i += 2
                }
                val now = System.currentTimeMillis()
                if (now < probeUntil && peak > probePeak) probePeak = peak
                if (peak > 262) {
                    lastActiveAt = now
                    if (!active) {
                        active = true
                        onActivity(true)
                    }
                }

                val peer = peerAddress() ?: continue
                try {
                    // Canonical wire packet: [seq:u32 LE][timestamp:u64 LE][len:u16 LE][PCM16]
                    val pkt = ByteArray(14 + frame.size)
                    pkt[0] = (seq and 0xff).toByte()
                    pkt[1] = ((seq shr 8) and 0xff).toByte()
                    pkt[2] = ((seq shr 16) and 0xff).toByte()
                    pkt[3] = ((seq shr 24) and 0xff).toByte()
                    for (b in 0 until 8) pkt[4 + b] = ((now shr (8 * b)) and 0xff).toByte()
                    pkt[12] = (frame.size and 0xff).toByte()
                    pkt[13] = ((frame.size shr 8) and 0xff).toByte()
                    System.arraycopy(frame, 0, pkt, 14, frame.size)
                    socket?.send(DatagramPacket(pkt, pkt.size, peer, BridgeConst.UDP_PORT))
                    packetsSent++
                    if (packetsSent == 1L)
                        onLog("First audio packet sent to ${peer.hostAddress}:${BridgeConst.UDP_PORT}")
                    seq++
                } catch (e: Exception) { /* network hiccup — frame dropped */ }
            }
        }.apply { isDaemon = true; name = "ab-capture"; start() }

        onLog("System audio capture started (48 kHz stereo, 5 ms frames).")
        return true
    }

    fun stop() {
        if (!running && record == null) return
        running = false
        try { watchdog?.cancel() } catch (e: Exception) {}
        watchdog = null
        try { record?.stop() } catch (e: Exception) {}
        try { record?.release() } catch (e: Exception) {}
        record = null
        try { socket?.close() } catch (e: Exception) {}
        socket = null
        try { thread?.join(500) } catch (e: Exception) {}
        thread = null
        if (active) {
            active = false
            onActivity(false)
        }
    }
}
