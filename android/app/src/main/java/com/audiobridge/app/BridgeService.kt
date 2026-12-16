package com.audiobridge.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/** Process-wide engine holder so the Activity and Service share one instance. */
object BridgeEngineHolder {
    @Volatile var engine: BridgeEngine? = null
        private set

    fun getOrCreate(context: Context): BridgeEngine =
        engine ?: synchronized(this) {
            engine ?: BridgeEngine(context.applicationContext).also {
                engine = it
                it.startListening()
            }
        }
}

/**
 * Foreground service that keeps the bridge alive while streaming.
 *  Host  → foreground type mediaPlayback (plays remote audio).
 *  Client → foreground type mediaProjection (required for AudioPlaybackCapture).
 */
class BridgeService : Service() {

    companion object {
        const val ACTION_START = "com.audiobridge.app.ACTION_START"
        const val ACTION_STOP = "com.audiobridge.app.ACTION_STOP"
        const val EXTRA_ROLE = "role"           // "host" | "client"
        const val EXTRA_LATENCY = "latencyMs"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val CHANNEL_ID = "audiobridge"
        const val NOTIF_ID = 42
    }

    private val engine get() = BridgeEngineHolder.getOrCreate(this)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                engine.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val isClient = intent.getStringExtra(EXTRA_ROLE) == "client"
                val latency = intent.getIntExtra(EXTRA_LATENCY, 60)
                engine.latencyMs = latency
                engine.role =
                    if (isClient) BridgeEngine.Role.CLIENT else BridgeEngine.Role.HOST

                val type = if (isClient) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                }
                startForeground(
                    NOTIF_ID,
                    buildNotification(
                        if (isClient) "Client — streaming this phone's audio"
                        else "Host — playing the PC's audio"
                    ),
                    type,
                )

                if (isRunningAlready()) return START_STICKY

                val proj = if (isClient) {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                    val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_RESULT_DATA)
                    }
                    if (data == null || resultCode == 0) {
                        logAndStop("⚠ Missing screen-capture consent.")
                        return START_NOT_STICKY
                    }
                    val mpm = getSystemService(MediaProjectionManager::class.java)
                    try {
                        mpm.getMediaProjection(resultCode, data)
                    } catch (e: Exception) {
                        logAndStop("⚠ Could not start screen capture: ${e.message}")
                        return START_NOT_STICKY
                    }
                } else null

                engine.start(proj)
                if (!engine.isRunning) {
                    // engine.start refused (not connected etc.)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun isRunningAlready(): Boolean = engine.isRunning

    private fun logAndStop(msg: String) {
        engine.let {
            // surface the message through the engine's log pipeline
            it.onLog?.invoke(msg)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID, "AudioBridge", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Streaming status" }
            nm.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("AudioBridge")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        engine.stop()
        super.onDestroy()
    }
}
