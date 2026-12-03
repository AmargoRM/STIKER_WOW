package com.soundsticker.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Brief foreground keep-alive service running ONLY while completing the 8-digit pairing
 * code handshake in the background (while the user switches to WhatsApp to paste the code).
 */
class WaPairKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "wa_native_pair"
        private const val NOTIF_ID = 4043
        private const val AUTO_STOP_MS = 160_000L

        fun start(context: Context, pairingCode: String) {
            try {
                val intent = Intent(context, WaPairKeepAliveService::class.java).putExtra("code", pairingCode)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) { /* non-fatal */ }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, WaPairKeepAliveService::class.java))
            } catch (_: Exception) { /* ignore */ }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val autoStopRunnable = Runnable { stopSelf() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val code = intent?.getStringExtra("code").orEmpty()
        val tapIntent = Intent(this, MainActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(if (code.isNotBlank()) "Código de WhatsApp: $code" else "Vinculando WhatsApp…")
            .setContentText("Escribí el código en WhatsApp → Dispositivos vinculados → Vincular con número")
            .setSmallIcon(R.drawable.ic_create)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        handler.removeCallbacks(autoStopRunnable)
        handler.postDelayed(autoStopRunnable, AUTO_STOP_MS)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(autoStopRunnable)
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Vincular WhatsApp", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }
}
