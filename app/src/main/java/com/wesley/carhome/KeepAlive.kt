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
import android.os.SystemClock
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
            KeepAlive.ensureWheelService(this@KeepAliveService, KeepAlive.PERIODIC)
            KeepAlive.grantMissing(this@KeepAliveService)
            // a posição não pode ficar parada: o vigia de casa (portão na chegada e na saída) depende dela
            CarLocation.keepFresh(this@KeepAliveService)
            handler.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val n = notification()
        // em primeiro plano "com localização": sem isso, com o Jarvis atrás do Waze o Android para de
        // mandar a posição ao app, e o "chegando em casa" só acontecia ao abrir o Jarvis (11/12)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val located = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                startForeground(
                    ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or (if (located) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0),
                )
            } else {
                // sem tipo: vale o que está no manifesto (localização e uso especial)
                startForeground(ID, n)
            }
            foreground = true
        } catch (e: Exception) {
            foreground = false
            KeepAlive.log(this, "o serviço fixo não ficou em primeiro plano: ${e.javaClass.simpleName}: ${e.message}")
        }
        KeepAlive.scheduleJob(this)
        handler.postDelayed(tick, 3000)
        // posição do carro sempre pronta para "o que tem perto daqui"
        CarLocation.startTracking(this)
        // dados do carro para a tela e o aviso de "desligou com janela aberta"
        CarWatch.start(this)
        FlashWatch.start(this)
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
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Jarvis ativo", NotificationManager.IMPORTANCE_MIN))
        }
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("Jarvis")
            .setContentText("Pronto: dois toques no mudo do volante")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "ativo"
        private const val ID = 77

        /** O serviço fixo conseguiu ficar em primeiro plano (para o registro). */
        @Volatile var foreground: Boolean? = null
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
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

object KeepAlive {
    private const val JOB_ID = 4242
    const val PERIODIC = "conferência periódica"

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
                log(ctx, "não consegui iniciar o serviço fixo: ${e.message}")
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

    /** Permissões que o app precisa e que só o ADB da central consegue dar (a tela da BYD bloqueia). */
    private val NEEDED = listOf(
        "android.permission.RECORD_AUDIO",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.WRITE_SECURE_SETTINGS",
    )

    @Volatile private var granting = false

    /**
     * Se faltar alguma permissão (por exemplo, uma nova desta versão), pede ao ADB da central, sem você
     * precisar tocar em nada. Tenta no máximo uma vez por versão do app, para não ficar insistindo.
     */
    fun grantMissing(ctx: Context) {
        val app = ctx.applicationContext
        val missing = NEEDED.filter {
            (it != "android.permission.ACCESS_BACKGROUND_LOCATION" || Build.VERSION.SDK_INT >= 29) &&
                app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty() || granting) return
        val version = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (e: Exception) { "?" }
        val cfg = Config(app)
        if (cfg.lastAutoGrant == version) return
        granting = true
        Thread {
            try {
                if (!LocalAdb.isOpen()) return@Thread
                cfg.lastAutoGrant = version.orEmpty()
                val out = LocalAdb.grant(app, missing)
                log(app, "permissões dadas pelo ADB: ${missing.joinToString { it.substringAfterLast('.') }}" +
                    if (out.isNotBlank()) " ($out)" else "")
                // com a localização liberada, já começa a acompanhar o GPS
                CarLocation.startTracking(app)
            } catch (e: Throwable) {
                log(app, "não consegui dar as permissões pelo ADB: ${e.message}")
            } finally {
                granting = false
            }
        }.start()
    }

    /** true enquanto uma tela do Jarvis está aberta (se precisar destravar, ela é reaberta). */
    @Volatile var screenVisible = false

    /** Anota no registro do volante (aparece em Configurações e vai no relatório). */
    @Synchronized
    fun log(ctx: Context, msg: String) {
        Registro.init(ctx)
        Registro.i("volante", msg)
        try {
            val cfg = Config(ctx)
            val time = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
            val line = "$time $msg"
            cfg.lastGuard = line
            cfg.guardLog = (listOf(line) + cfg.guardLog.lines().filter { it.isNotBlank() }).take(15).joinToString("\n")
        } catch (e: Throwable) { }
    }

    @Volatile private var busy = false
    /** Depois de esgotar as tentativas, a conferência de cada minuto espera mais (não fica religando à toa). */
    @Volatile private var nextPeriodicTry = 0L

    private fun waitRunning(ms: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (WhatsAppSender.isRunning()) return true
            Thread.sleep(500)
        }
        return WhatsAppSender.isRunning()
    }

    /**
     * Se o serviço do volante não está rodando, religa. Em degraus:
     *  1. espera o sistema subir sozinho;
     *  2. desliga e liga o serviço (pelo próprio app, ou pelo ADB se a permissão faltar);
     *  3. se continuar parado, o Android "travou" o serviço (acontece ao reiniciar o carro) e só
     *     destrava fechando o app à força, como a atualização faz: o app se fecha e se reabre sozinho.
     */
    fun ensureWheelService(ctx: Context, reason: String, allowHardReset: Boolean = true) {
        if (WhatsAppSender.isRunning() || busy) return
        if (reason == PERIODIC && System.currentTimeMillis() < nextPeriodicTry) return
        busy = true
        val app = ctx.applicationContext
        Thread {
            try {
                val justBooted = SystemClock.elapsedRealtime() < 3 * 60_000L
                // a central acordando (porta aberta, carro ligado): o serviço volta sempre "ligado mas parado" e religar
                // não adianta (registro de 11/12: 15:02, 15:18, 20:02 e 20:24, ~30 s até o volante funcionar). Espera só
                // 1,5 s e já destrava fechando e reabrindo o app (~10 s no total).
                // O mesmo vale para o app recém-aberto pela central ao ligar o carro (sem o aviso de "carro ligado"):
                // em 11/12, 21:33, ele foi pelo caminho lento e o volante só voltou 1min40 depois.
                val fresh = freshStart(app, reason)
                val wake = ((reason == "carro ligado" || fresh) && !justBooted) || reason == AFTER_HOLD
                if (waitRunning(if (fresh) 4_000L else if (wake) 1_500L else if (justBooted) 12_000L else 5_000L)) {
                    holdLogged = null
                    return@Thread
                }
                if (reason != AFTER_HOLD) log(app, "$reason: serviço do volante parado, " + if (wake) "destravando direto" else "religando")
                if (!wake) {
                    val viaAdb = !canWriteSecure(app)
                    if (!viaAdb) {
                        toggleDirect(app)
                    } else {
                        val out = try { LocalAdb.grantJarvisAccess(app) } catch (e: Throwable) { "falhou: ${e.message}" }
                        log(app, "ADB: " + (out.lines().firstOrNull { it.startsWith("Acessibilidade") } ?: out.take(120)))
                    }
                    if (waitRunning(8_000L)) {
                        log(app, "religado " + if (viaAdb) "pelo ADB" else "pelo próprio app")
                        return@Thread
                    }
                }
                if (!allowHardReset) {
                    log(app, "continua parado; tento destravar na próxima conferência (1 minuto)")
                    return@Thread
                }
                // destravar fecha e reabre o app: nunca no meio de uma conversa, de uma pergunta (a ré em casa logo
                // depois de ligar o carro) ou com o portão para fechar daqui a pouco. Confere de novo em 10 s.
                val hold = when {
                    OverlayService.running -> "a janelinha está aberta"
                    Brain.hasQuestion() -> "esperando a resposta de uma pergunta"
                    else -> GateAuto.holdWheelReset()
                }
                if (hold != null) {
                    if (hold != holdLogged) log(app, "continua parado; destravo quando terminar ($hold)")
                    holdLogged = hold
                    retryAfterHold(app)
                    return@Thread
                }
                holdLogged = null
                if (!LocalAdb.isOpen()) {
                    log(app, "continua parado; o ADB da central ainda está fechado, tento de novo em 1 minuto")
                    return@Thread
                }
                val blocked = hardResetBlocked(app)
                if (blocked != null) {
                    log(app, "continua parado ($blocked)")
                    if (blocked.startsWith("já tentei")) nextPeriodicTry = System.currentTimeMillis() + 10 * 60_000L
                    return@Thread
                }
                log(app, "travado: fechando e reabrindo o Jarvis para destravar")
                val reopen = screenVisible
                if (reopen) Handler(Looper.getMainLooper()).post {
                    try {
                        android.widget.Toast.makeText(app, "Destravando o botão do volante: o Jarvis vai fechar e abrir de novo.", android.widget.Toast.LENGTH_LONG).show()
                    } catch (e: Exception) { }
                }
                val out = try { LocalAdb.hardReset(app, reopenScreen = reopen) } catch (e: Throwable) { "falhou: ${e.message}" }
                log(app, "destravar: $out")
            } catch (e: Throwable) {
                log(app, "$reason: erro ${e.message}")
            } finally {
                busy = false
            }
        }.start()
    }

    /** Motivo da conferência que volta depois de esperar a conversa ou a manobra terminar. */
    private const val AFTER_HOLD = "depois da espera"
    @Volatile private var holdLogged: String? = null
    @Volatile private var holdRetry = false

    private fun retryAfterHold(app: Context) {
        if (holdRetry) return
        holdRetry = true
        Handler(Looper.getMainLooper()).postDelayed({
            holdRetry = false
            ensureWheelService(app, AFTER_HOLD)
        }, 10_000L)
    }

    /**
     * Vem aí um "fechar e reabrir" para destravar o volante? (o app recém-aberto pela central, com o serviço parado: veja
     * [freshStart]). A voz espera, para não carregar duas vezes na partida (v70).
     */
    fun resetLikely(ctx: Context): Boolean = try {
        !WhatsAppSender.isRunning() && freshStart(ctx.applicationContext, "início")
    } catch (e: Throwable) {
        false
    }

    /**
     * O app acabou de abrir (há menos de 30 s), não por atualização nem logo depois de um destravar: é a central
     * abrindo o Jarvis ao ligar o carro, e o serviço do volante volta travado como no "carro ligado".
     */
    private fun freshStart(app: Context, reason: String): Boolean {
        if (reason != "app aberto" && reason != "início") return false
        if (SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime() > 30_000L) return false
        val now = System.currentTimeMillis()
        // logo depois de destravar, o serviço leva uns 10 s para voltar sozinho (registro de 11/12, 21:34)
        if (now - Config(app).hardResetAt < 3 * 60_000L) return false
        // depois de atualizar, o sistema religa o serviço sozinho em uns 3 s
        val updated = try { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }
        return now - updated > 2 * 60_000L
    }

    /**
     * No máximo 3 vezes por partida do carro e 1 a cada 3 minutos, para nunca virar um looping.
     * A central da BYD não reinicia entre uma viagem e outra, só dorme: até a versão 47 a conta era
     * por reinício da central e, depois de 3 viagens no mesmo dia, o volante ficava parado (registro
     * de 11/12, 15:02). Agora a conta recomeça a cada "carro ligado" ([newTrip]) e, por garantia,
     * depois de 1 hora sem precisar destravar.
     */
    private fun hardResetBlocked(ctx: Context): String? {
        val cfg = Config(ctx)
        val now = System.currentTimeMillis()
        if (now - cfg.hardResetAt > 60 * 60_000L) cfg.hardResetCount = 0
        if (cfg.hardResetCount >= 3) return "já tentei destravar 3 vezes desde que o carro ligou"
        if (now - cfg.hardResetAt < 3 * 60_000L) return "destravei há pouco, esperando o sistema"
        cfg.hardResetCount = cfg.hardResetCount + 1
        cfg.hardResetAt = now
        return null
    }

    /** O carro ligou de novo (a central só estava dormindo): zera as tentativas de destravar o volante. */
    fun newTrip(ctx: Context) {
        try {
            val cfg = Config(ctx)
            cfg.hardResetCount = 0
            nextPeriodicTry = 0L
            // o app do radar pode abrir de novo nesta partida (v73): em 13/12 o desligar não chegou ao vigia do carro
            // (a central fechou o app antes), e a marca de "já abri nesta partida" ficaria presa
            if (cfg.autoAppLaunchedAt != 0L) cfg.autoAppLaunchedAt = 0L
        } catch (e: Throwable) { }
    }

    /** Desliga e liga o serviço de acessibilidade do app direto nas configurações seguras. */
    private fun toggleDirect(ctx: Context) {
        val me = ctx.packageName + "/" + WhatsAppSender::class.java.name
        val cr = ctx.contentResolver
        val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val others = current.split(':').map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" && !it.startsWith(ctx.packageName + "/") }
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.joinToString(":"))
        // espera o sistema perceber que desligou; se ligar rápido demais ele nem nota a troca
        Thread.sleep(2000)
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (others + me).joinToString(":"))
        Settings.Secure.putString(cr, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
    }
}
