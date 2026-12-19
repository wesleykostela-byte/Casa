package com.wesley.jarvisagente

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Serviço em primeiro plano do tipo "microfone": é o que deixa o Android liberar o microfone de forma contínua enquanto
 * você usa outros apps.
 *
 * Regras do Android 14+ (developer.android.com/develop/background-work/services/fgs/restrictions-bg-start): um serviço
 * com permissão "while-in-use" (microfone) só pode ser criado com uma Activity VISÍVEL do app — por isso a
 * [SessionStarterActivity] invisível abre por um instante (também por cima da tela bloqueada) — ou a partir de uma
 * notificação (o botão "Parar" usa essa exceção). Sem RECORD_AUDIO concedida, startForeground lança SecurityException.
 */
class MicService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRequested = true
            AgentService.instance?.stopSession("Escuta desligada.")
            if (running) try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
            running = false
            stopSelf()
            return START_NOT_STICKY
        }
        stopRequested = false
        val n = buildNotification()
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                throw SecurityException("permissão de microfone negada")
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(ID, n)
            running = true
            pendingToken = 0L
            AgentService.instance?.onMicReady()
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException (app não visível), SecurityException (sem permissão ou fora do
            // primeiro plano no Android 14+). O startForeground() falho já tira a exigência de "primeiro plano" do serviço,
            // então parar aqui não derruba o app.
            JLog.e("VOZ", "startForeground(microfone) falhou", e)
            running = false
            pendingToken = 0L
            AgentService.instance?.onMicFailed(reasonFor(e))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis ouvindo", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MicService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Jarvis ouvindo")
            .setContentText("Fale os comandos. Toque em Parar, na bolha, ou diga “tchau, Jarvis” para desligar.")
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(null, "Parar", stop).build())
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    private fun reasonFor(e: Exception): String = when {
        e.javaClass.simpleName == "ForegroundServiceStartNotAllowedException" -> "o Android não deixou ligar em segundo plano"
        e is SecurityException && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
            "sem permissão de microfone"
        e is SecurityException -> "o Android só libera o microfone com o app visível"
        else -> e.javaClass.simpleName
    }

    override fun onDestroy() {
        val wasRunning = running
        running = false
        // Derrubado pelo sistema (ex.: "Apps ativos" → Parar) sem pedido nosso: desliga a escuta para não ficar "ouvindo" sem microfone.
        if (wasRunning && !stopRequested) AgentService.instance?.stopSession("O Android desligou o microfone do Jarvis.")
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "jarvis_mic"
        private const val ID = 7
        const val ACTION_STOP = "com.wesley.jarvisagente.STOP"
        private const val START_TIMEOUT_MS = 4_000L
        @Volatile var running = false
            private set
        @Volatile private var stopRequested = false
        @Volatile private var pendingToken = 0L
        @Volatile private var expiredToken = -1L
        internal const val EXTRA_TOKEN = "token"
        private val main = Handler(Looper.getMainLooper())

        /**
         * Liga o microfone: abre a [SessionStarterActivity] invisível (precisa estar visível para o Android 14+ liberar o
         * microfone). Se em 4 s nada acontecer (tela bloqueada sem a activity aparecer, sobreposição negada…), avisa a falha
         * em vez de deixar "Ligando o microfone…" para sempre.
         */
        fun launch(ctx: Context) {
            if (running) { AgentService.instance?.onMicReady(); return }
            val t = System.nanoTime()
            pendingToken = t
            try {
                ctx.startActivity(Intent(ctx, SessionStarterActivity::class.java).putExtra(EXTRA_TOKEN, t)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS))
            } catch (e: Exception) {
                pendingToken = 0L
                AgentService.instance?.onMicFailed(e.javaClass.simpleName); return
            }
            main.postDelayed({
                if (pendingToken == t && !running) {
                    pendingToken = 0L
                    expiredToken = t          // se a tela abrir depois (ao desbloquear), não liga o microfone de surpresa
                    AgentService.instance?.onMicFailed("tempo esgotado; desbloqueie a tela e toque de novo")
                }
            }, START_TIMEOUT_MS)
        }

        fun stop(ctx: Context) {
            stopRequested = true
            pendingToken = 0L
            try { ctx.stopService(Intent(ctx, MicService::class.java)) } catch (_: Exception) {}
            running = false
        }

        internal fun startFailed() { pendingToken = 0L }
        /** Pedido que já expirou (a tela só apareceu depois do prazo): não liga. */
        internal fun isExpired(token: Long) = token != 0L && token == expiredToken
    }
}

/**
 * Tela invisível que abre por um instante só para iniciar o MicService com o app "visível" (exigência do Android para
 * liberar o microfone em segundo plano). Aparece também por cima da tela bloqueada (senão ficaria parada atrás do
 * bloqueio e o microfone só ligaria ao desbloquear, de surpresa). Fecha sozinha.
 */
class SessionStarterActivity : Activity() {
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { setShowWhenLocked(true) } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        if (started) return
        started = true
        if (MicService.isExpired(intent.getLongExtra(MicService.EXTRA_TOKEN, 0L))) {
            JLog.i("VOZ", "Pedido de microfone expirado: não liguei")
            finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0); return
        }
        try {
            startForegroundService(Intent(this, MicService::class.java))
        } catch (e: Exception) {
            MicService.startFailed()
            AgentService.instance?.onMicFailed(
                if (e.javaClass.simpleName == "ForegroundServiceStartNotAllowedException") "o Android não deixou ligar o microfone agora"
                else e.javaClass.simpleName)
        }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
