package com.example.scion_app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground watcher for rescue triggers.
 *
 * The ESP32 path is pure Wi-Fi discovery: while this service runs it scans for
 * the [ScionRadioExecutor.WATCH_SSID] hotspot and, as soon as it appears, turns
 * on the hotspot and Bluetooth through [ScionRadioExecutor]. There is no UDP
 * packet or handshake with the ESP32.
 *
 * A D2M alert can also arrive as the custom broadcast or an SMS keyword, which is
 * picked up by [ScionTriggerReceiver] and forwarded here as ACTION_TRIGGER.
 */
class ScionTriggerService : Service() {
    private var watchThread: Thread? = null
    private val triggerInProgress = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        ScionTriggerState.running = true
        createNotificationChannel()
        startForegroundNotification()
        startWifiWatch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TRIGGER -> handleTrigger(intent.getStringExtra(EXTRA_SOURCE) ?: "broadcast")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        ScionTriggerState.running = false
        ScionTriggerState.listening = false
        watchThread?.interrupt()
        watchThread = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startWifiWatch() {
        if (watchThread != null) return
        ScionTriggerState.listening = true
        updateNotification("Watching Wi-Fi for ${ScionRadioExecutor.WATCH_SSID}")
        watchThread = Thread {
            var wasVisible = false
            while (ScionTriggerState.listening) {
                val visible = ScionRadioExecutor.isWatchNetworkVisible(applicationContext)
                if (visible && !wasVisible) {
                    handleTrigger("wifi")
                }
                wasVisible = visible
                try {
                    Thread.sleep(WATCH_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            name = "scion-wifi-watch"
            start()
        }
    }

    private fun handleTrigger(source: String) {
        if (!triggerInProgress.compareAndSet(false, true)) return
        updateNotification("Trigger received from $source; enabling hotspot + Bluetooth")
        Thread {
            try {
                ScionRadioExecutor.enableRescueRadios(applicationContext, source)
            } finally {
                triggerInProgress.set(false)
                updateNotification("Watching Wi-Fi for ${ScionRadioExecutor.WATCH_SSID}")
            }
        }.apply {
            isDaemon = true
            name = "scion-radio-trigger"
            start()
        }
    }

    private fun startForegroundNotification() {
        val notification = buildNotification("Watching Wi-Fi for ${ScionRadioExecutor.WATCH_SSID}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_wifi)
            .setContentTitle("SCION rescue trigger")
            .setContentText(text)
            .setOngoing(true)
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "SCION rescue trigger",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    companion object {
        const val ACTION_START = "com.example.scion_app.trigger.START"
        const val ACTION_STOP = "com.example.scion_app.trigger.STOP"
        const val ACTION_TRIGGER = "com.example.scion_app.trigger.TRIGGER"
        const val EXTRA_SOURCE = "source"
        private const val CHANNEL_ID = "scion_trigger"
        private const val NOTIFICATION_ID = 4202
        private const val WATCH_INTERVAL_MS = 1500L

        fun start(context: Context) {
            ScionTriggerState.running = true
            val intent = Intent(context, ScionTriggerService::class.java)
                .setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (error: Exception) {
                ScionTriggerState.running = false
                throw error
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScionTriggerService::class.java))
        }

        fun trigger(context: Context, source: String) {
            val intent = Intent(context, ScionTriggerService::class.java)
                .setAction(ACTION_TRIGGER)
                .putExtra(EXTRA_SOURCE, source)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                Thread {
                    ScionRadioExecutor.enableRescueRadios(context.applicationContext, source)
                }.apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }
}
