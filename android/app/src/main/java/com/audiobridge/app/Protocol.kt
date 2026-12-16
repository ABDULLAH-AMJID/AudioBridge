package com.audiobridge.app

import org.json.JSONObject
import java.util.UUID

/** Wire constants shared with the Windows app. */
object BridgeConst {
    const val UDP_PORT = 47821
    const val SAMPLE_RATE = 48000
    const val CHANNELS = 2
    const val FRAME_MS = 5
    const val FRAME_SAMPLES = SAMPLE_RATE / 1000 * FRAME_MS   // 240 per channel
    const val FRAME_FLOATS = FRAME_SAMPLES * CHANNELS         // 480 interleaved
    const val FRAME_BYTES = FRAME_FLOATS * 2                  // 960 PCM16 bytes (fits one MTU)

    /** Standard Serial Port Profile UUID — must match Windows BluetoothService.SerialPort. */
    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
}

/**
 * Newline-delimited JSON control messages exchanged over Bluetooth SPP.
 * Field names mirror the Windows ControlMessage exactly.
 */
object Protocol {
    const val TYPE_HELLO = "HELLO"
    const val TYPE_AUDIO_START = "AUDIO_START"
    const val TYPE_AUDIO_STOP = "AUDIO_STOP"
    const val TYPE_PING = "PING"
    const val TYPE_PONG = "PONG"
    const val TYPE_BYE = "BYE"

    fun hello(name: String, role: String, udpPort: Int, ip: String): String =
        JSONObject().apply {
            put("type", TYPE_HELLO)
            put("deviceName", name)
            put("deviceType", "android")
            put("role", role)
            put("udpPort", udpPort)
            put("ip", ip)
            put("timestamp", System.currentTimeMillis())
        }.toString()

    fun audioStart(): String =
        JSONObject().put("type", TYPE_AUDIO_START)
            .put("timestamp", System.currentTimeMillis()).toString()

    fun audioStop(): String =
        JSONObject().put("type", TYPE_AUDIO_STOP)
            .put("timestamp", System.currentTimeMillis()).toString()

    fun ping(ts: Long): String =
        JSONObject().put("type", TYPE_PING).put("timestamp", ts).toString()

    fun pong(ts: Long): String =
        JSONObject().put("type", TYPE_PONG).put("timestamp", ts).toString()

    fun bye(): String = JSONObject().put("type", TYPE_BYE).toString()

    fun parse(json: String): JSONObject? = try {
        JSONObject(json)
    } catch (e: Exception) {
        null
    }
}

/** Little-endian u32 read (wire header parsing). */
fun readU32Le(b: ByteArray, o: Int): Int =
    (b[o].toInt() and 0xff) or
        ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or
        ((b[o + 3].toInt() and 0xff) shl 24)
