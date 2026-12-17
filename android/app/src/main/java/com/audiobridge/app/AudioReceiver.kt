package com.audiobridge.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.net.DatagramPacket
import java.net.DatagramSocket

/**
 * Host-side playback: receives PCM frames over UDP, orders them through the
 * jitter buffer, and plays them through a low-latency AudioTrack
 * (routes to the wired earphone / Bluetooth earbuds connected to this phone).
 */
class AudioReceiver(
    private val peerIp: String? = null,
    private val minDepthFrames: Int,
    private val onStats: (received: Long, lost: Long) -> Unit,
    private val onLog: (String) -> Unit,
) {
    @Volatile private var running = false
    private var socket: DatagramSocket? = null
    private var track: AudioTrack? = null
    private var udpThread: Thread? = null
    private var playThread: Thread? = null
    private var jitter = JitterBuffer(minDepthFrames)

    var packetsReceived = 0L
        private set

    val packetsLost get() = jitter.lost

    /** Starts playback. Returns false if initialization failed (engine must roll back). */
    fun start(): Boolean {
        jitter = JitterBuffer(minDepthFrames)

        val s = try {
            DatagramSocket(BridgeConst.UDP_PORT)
        } catch (e: Exception) {
            onLog("⚠ UDP port ${BridgeConst.UDP_PORT} is busy — close the app using it and retry.")
            return false
        }
        running = true
        s.receiveBufferSize = 512 * 1024
        socket = s

        udpThread = Thread {
            val buf = ByteArray(2048)
            while (running) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    s.receive(pkt)
                } catch (e: Exception) {
                    if (running) continue else break
                }
                // Only accept audio from the Bluetooth-negotiated peer (audit AB-09).
                if (peerIp != null && pkt.address.hostAddress != peerIp) continue
                val len = pkt.length
                // Strict framing: exact datagram size and exact 5 ms payload only.
                if (len != 14 + BridgeConst.FRAME_BYTES) continue
                val seq = readU32Le(pkt.data, 0)
                val payloadLen = (pkt.data[12].toInt() and 0xff) or
                    ((pkt.data[13].toInt() and 0xff) shl 8)
                if (payloadLen != BridgeConst.FRAME_BYTES) continue
                val payload = pkt.data.copyOfRange(14, 14 + payloadLen)
                jitter.push(seq, payload)
                packetsReceived++
                if (packetsReceived % 400 == 0L) onStats(packetsReceived, jitter.lost)
            }
        }.apply { isDaemon = true; name = "ab-udp-recv"; start() }

        val minBuf = AudioTrack.getMinBufferSize(
            BridgeConst.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(BridgeConst.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
            .setBufferSizeInBytes(maxOf(minBuf * 2, BridgeConst.FRAME_BYTES * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            running = false
            try { t.release() } catch (e: Exception) {}
            try { s.close() } catch (e: Exception) {}
            socket = null
            onLog("⚠ AudioTrack failed to initialize.")
            return false
        }
        track = t
        t.play()

        playThread = Thread {
            val silence = ByteArray(BridgeConst.FRAME_BYTES)
            while (running) {
                if (!jitter.isArmed) {
                    // Still pre-buffering — don't queue silence ahead of real audio.
                    try { Thread.sleep(5) } catch (e: InterruptedException) { break }
                    continue
                }
                val frame = jitter.pop() ?: silence
                try {
                    var off = 0
                    while (running && off < frame.size) {
                        val w = t.write(frame, off, frame.size - off)
                        if (w <= 0) break
                        off += w
                    }
                } catch (e: Exception) { break }
            }
        }.apply { isDaemon = true; name = "ab-playout"; start() }

        onLog("Audio playback started (pre-buffer ${minDepthFrames * BridgeConst.FRAME_MS} ms).")
        return true
    }

    fun stop() {
        if (!running && track == null) return
        running = false
        try { socket?.close() } catch (e: Exception) {}
        socket = null
        try { udpThread?.join(400) } catch (e: Exception) {}
        try { playThread?.join(400) } catch (e: Exception) {}
        udpThread = null
        playThread = null
        try { track?.stop() } catch (e: Exception) {}
        try { track?.release() } catch (e: Exception) {}
        track = null
    }
}
