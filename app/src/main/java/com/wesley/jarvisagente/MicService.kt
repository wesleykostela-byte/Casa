package com.wesley.jarvisagente

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.IBinder

/**
 * Serviço em primeiro plano do tipo "microfone": é o que deixa o Android liberar o microfone
 * de forma contínua enquanto você usa outros apps (modo conversa, igual ao vídeo).
 */
class MicService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AgentService.instance?.stopSession("Escuta desligada.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis ouvindo", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Jarvis ouvindo")
            .setContentText("Fale os comandos. Toque na bolha ou diga \"parar\" para desligar.")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Parar", stop).build())
            .setOngoing(true)
            .build()
        try {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            running = true
            AgentService.instance?.onMicReady()
        } catch (e: Exception) {
            JLog.e("VOZ", "startForeground(microfone) falhou", e)
            running = false
            AgentService.instance?.onMicFailed(e.javaClass.simpleName)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "jarvis_mic"
        private const val ID = 7
        const val ACTION_STOP = "com.wesley.jarvisagente.STOP"
        @Volatile var running = false
            private set

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, MicService::class.java)) } catch (_: Exception) {}
            running = false
        }
    }
}

/**
 * Tela invisível que abre por um instante só para iniciar o MicService com o app "em primeiro plano"
 * (exigência do Android para liberar o microfone em segundo plano). Fecha sozinha.
 */
class SessionStarterActivity : Activity() {
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        if (started) return
        started = true
        try {
            startForegroundService(Intent(this, MicService::class.java))
        } catch (e: Exception) {
            AgentService.instance?.onMicFailed(e.javaClass.simpleName)
        }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
