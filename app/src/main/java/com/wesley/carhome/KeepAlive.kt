package com.wesley.carhome

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings

/**
 * Mantém o Casa no Carro funcionando sem você abrir o app:
 *  - um serviço fixo (com um aviso discreto) que a cada minuto confere se o serviço do volante
 *    está rodando e, se não estiver, religa;
 *  - religar é feito pelo próprio app, com a permissão WRITE_SECURE_SETTINGS (dada uma vez pelo
 *    ADB e que continua valendo depois de reiniciar e de atualizar); se ela faltar, usa o ADB;
 *  - um agendamento do sistema que reabre esse serviço fixo se a central o matar.
 */
class KeepAliveService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            KeepAlive.ensureWheelService(this@KeepAliveService, "conferência periódica")
            handler.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val n = notification()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(ID, n)
        } catch (e: Exception) { }
        KeepAlive.scheduleJob(this)
        handler.postDelayed(tick, 3000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        KeepAlive.ensureWheelService(this, intent?.getStringExtra("motivo") ?: "início")
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Casa no Carro ativo", NotificationManager.IMPORTANCE_MIN))
        }
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("Casa no Carro")
            .setContentText("Pronto: dois toques no mudo do volante")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "ativo"
        private const val ID = 77
    }
}

/** Agendamento do sistema: a cada ~15 min (e depois de reiniciar) reabre o serviço fixo. */
class RestartJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        KeepAlive.start(this, "agendamento")
        return false
    }
    override fun onStopJob(params: JobParameters?): Boolean = true
}

/** Tela invisível, só para iniciar o serviço quando a central não deixa iniciar em segundo plano. */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KeepAlive.start(this, intent?.getStringExtra("motivo") ?: "tela de início")
        finish()
        overridePendingTransition(0, 0)
    }
}

object KeepAlive {
    private const val JOB_ID = 4242

    fun start(ctx: Context, reason: String) {
        val i = Intent(ctx, KeepAliveService::class.java).putExtra("motivo", reason)
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (e: Exception) {
            // segundo plano bloqueado: abre a tela invisível, que pode iniciar o serviço
            try {
                ctx.startActivity(
                    Intent(ctx, LauncherActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                        .putExtra("motivo", reason)
                )
            } catch (e2: Exception) {
                Config(ctx).lastGuard = "não consegui iniciar o serviço fixo: ${e.message}"
            }
        }
    }

    fun scheduleJob(ctx: Context) {
        try {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            if (js.getPendingJob(JOB_ID) != null) return
            js.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(ctx, RestartJob::class.java))
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build()
            )
        } catch (e: Exception) { }
    }

    fun canWriteSecure(ctx: Context): Boolean =
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    @Volatile private var busy = false

    /** Se o serviço do volante não está rodando, religa (pelo próprio app; senão pelo ADB). */
    fun ensureWheelService(ctx: Context, reason: String) {
        if (WhatsAppSender.isRunning() || busy) return
        busy = true
        val app = ctx.applicationContext
        Thread {
            val cfg = Config(app)
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
            try {
                // dá um tempo para o sistema subir o serviço sozinho
                for (i in 0 until 5) { if (WhatsAppSender.isRunning()) return@Thread; Thread.sleep(1000) }
                if (canWriteSecure(app)) {
                    toggleDirect(app)
                    Thread.sleep(2500)
                    if (WhatsAppSender.isRunning()) {
                        cfg.lastGuard = "$time ($reason): religado pelo próprio app"
                        return@Thread
                    }
                }
                cfg.lastGuard = "$time ($reason): religando pelo ADB..."
                val out = try { LocalAdb.grantJarvisAccess(app) } catch (e: Throwable) { "falhou: ${e.message}" }
                Thread.sleep(2500)
                cfg.lastGuard = "$time ($reason): ADB -> " + (if (WhatsAppSender.isRunning()) "rodando" else "ainda parado (${out.take(120)})")
            } catch (e: Throwable) {
                cfg.lastGuard = "$time ($reason): erro ${e.message}"
            } finally {
                busy = false
            }
        }.start()
    }

    /** Desliga e liga o serviço de acessibilidade do app direto nas configurações seguras. */
    private fun toggleDirect(ctx: Context) {
        val me = ctx.packageName + "/" + WhatsAppSender::class.java.name
        val cr = ctx.contentResolver
        val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val others = current.split(':').map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" && !it.startsWith(ctx.packageName + "/") }
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.joinToString(":"))
        Thread.sleep(800)
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (others + me).joinToString(":"))
        Settings.Secure.putString(cr, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
    }
}
