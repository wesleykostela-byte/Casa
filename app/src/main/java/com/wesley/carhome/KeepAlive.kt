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
            // a chave do Jarvis na tela da BYD, se ficou para depois (carro andando na hora da atualização)
            InicioAutomatico.maybeRun(this@KeepAliveService, "conferência")
            // v78: a saída de casa (se a partida estava ocupada), o resumo da semana e o aviso de manutenção
            try { SaidaDeCasa.maybeRun(this@KeepAliveService, "conferência") } catch (e: Exception) { }
            try { Semana.maybeSend(this@KeepAliveService) } catch (e: Exception) { }
            try { Manutencao.maybeWarn(this@KeepAliveService) } catch (e: Exception) { }
            // v81: a conta da autonomia no registro a cada 30 minutos com o carro ligado
            try { Autonomia.maybeLog(this@KeepAliveService) } catch (e: Exception) { }
            // v82: o mapa de velocidades de Rondônia e Mato Grosso guardado inteiro (uma vez por mapa novo)
            try { MapaLimites.maybeDownloadRegion(this@KeepAliveService) } catch (e: Exception) { }
            handler.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        alive = true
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
        alive = false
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

        /** O serviço fixo está rodando neste processo. */
        @Volatile var alive = false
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
                // v74: e com o carro desligado ([CAR_OFF]): a central fecha o app ao desligar e o reabre parado; destrava já,
                // com a tela apagada, para o volante estar pronto na partida.
                val fresh = freshStart(app, reason)
                // depois de esperar uma conversa terminar, vale o motivo de antes (com o carro desligado, não abre a tela)
                val offCar = reason == CAR_OFF || (reason == AFTER_HOLD && holdOrigin == CAR_OFF)
                val wake = ((reason == "carro ligado" || fresh) && !justBooted) || reason == AFTER_HOLD || offCar
                val firstWait = if (fresh) 4_000L else if (offCar) 3_000L else if (wake) 1_500L else if (justBooted) 12_000L else 5_000L
                // v74: o retrato do sistema na hora em que o volante está parado (o que o Android diz do serviço), para achar
                // a causa. Leva uns 2 s e ocupa a espera de cima (no máximo um a cada 30 minutos).
                val snap = if (wake && reason != AFTER_HOLD) snapshotIfDue(app, reason) else null
                if (waitRunning((firstWait - (snap ?: 0L)).coerceAtLeast(0L))) {
                    if (snap != null) log(app, "$reason: o serviço do volante voltou sozinho (retrato do sistema guardado)")
                    holdLogged = null
                    return@Thread
                }
                if (reason != AFTER_HOLD) {
                    log(
                        app,
                        "$reason: serviço do volante parado, " + (if (wake) "destravando direto" else "religando") +
                            (snap?.let { " (retrato do sistema guardado em ${seconds(it)} s; vai no próximo registro)" } ?: ""),
                    )
                }
                // v74: antes de fechar e reabrir o app, tenta religar só o serviço do volante (uma vez: depois de esperar uma
                // conversa terminar, vai direto). Na partida espera 3 s; nos outros casos, 5 s.
                if (reason != AFTER_HOLD && softRestart(app, if (wake && !offCar) 3_000L else 5_000L)) {
                    holdLogged = null
                    return@Thread
                }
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
                    if (reason != AFTER_HOLD) holdOrigin = reason
                    retryAfterHold(app)
                    return@Thread
                }
                holdLogged = null
                if (!LocalAdb.isOpen()) {
                    log(app, "continua parado; o ADB da central ainda está fechado, tento de novo em 1 minuto")
                    return@Thread
                }
                val blocked = hardResetBlocked(app, wake)
                if (blocked != null) {
                    log(app, "continua parado ($blocked)")
                    if (blocked.startsWith("já tentei")) nextPeriodicTry = System.currentTimeMillis() + 10 * 60_000L
                    return@Thread
                }
                // o carro pode ter ligado enquanto isso: aí a tela do Jarvis volta, como na partida
                val stillOff = offCar && SystemClock.elapsedRealtime() - lastCarOnAt > 90_000L
                log(app, "travado: fechando e reabrindo o Jarvis para destravar" + if (stillOff) " (carro desligado: sem abrir a tela)" else "")
                val reopen = screenVisible && !stillOff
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

    /** Motivo da conferência com o carro desligado (v74; veja [carOff]). */
    const val CAR_OFF = "carro desligado"

    /**
     * O vigia do carro viu o carro desligado (a primeira leitura depois de o app abrir, ou o carro acabou de desligar) e o
     * serviço do volante está parado (v74). A central fecha o Jarvis ao desligar o carro e o reabre logo depois com o
     * volante "ligado mas parado" (13/12: 08:35 e 21:37 do dia 12); até a v73 ele só era destravado na partida seguinte,
     * fechando e reabrindo o app na sua frente (uns 11 s). Agora destrava já, com a tela apagada, e na partida o volante
     * já está pronto. Primeiro tenta sem fechar o app; os limites de sempre continuam (3 por partida, 1 a cada 3 minutos).
     */
    fun carOff(ctx: Context) {
        if (WhatsAppSender.isRunning() || busy) return
        // o carro acabou de ligar (a central acordando ainda lê "desligado" por uns segundos): quem cuida é a partida
        if (SystemClock.elapsedRealtime() - lastCarOnAt < 90_000L) return
        // uma tentativa a cada 10 minutos, mesmo se a central reabrir o app de novo
        val cfg = Config(ctx)
        val now = System.currentTimeMillis()
        if (now - cfg.wheelCarOffAt in 0 until 10 * 60_000L) return
        cfg.wheelCarOffAt = now
        ensureWheelService(ctx, CAR_OFF)
    }

    /** Quando chegou o último aviso de carro ligado (relógio desde que a central ligou; 0 = nenhum neste processo). */
    @Volatile var lastCarOnAt = 0L
        private set

    /**
     * O retrato do sistema com o volante parado (v74), no máximo um a cada 30 minutos: vai no próximo registro. Só lê
     * (o que o Android diz dos serviços do app, a acessibilidade e o registro do sistema sobre o app). Devolve quanto
     * levou, ou null se não tirou.
     */
    private fun snapshotIfDue(app: Context, reason: String): Long? {
        if (WhatsAppSender.isRunning()) return null
        return try {
            val cfg = Config(app)
            val now = System.currentTimeMillis()
            if (now - cfg.wheelSnapshotAt in 0 until 30 * 60_000L) return null
            if (!LocalAdb.isOpen()) return null
            cfg.wheelSnapshotAt = now
            val t0 = SystemClock.elapsedRealtime()
            val text = try { LocalAdb.wheelSnapshot(app) } catch (e: Throwable) { "não consegui ler o sistema: ${e.message}" }
            Registro.saveWheelSnapshot(app, reason, text)
            SystemClock.elapsedRealtime() - t0
        } catch (e: Throwable) {
            null
        }
    }

    /** "2,4" (segundos com uma casa, como se fala). */
    internal fun seconds(ms: Long): String = String.format(java.util.Locale("pt", "BR"), "%.1f", ms / 1000.0)

    /**
     * Religa só o serviço do volante, sem fechar o app (v74). Com ele marcado nas configurações, pede ao Android para
     * subir o serviço agora: depois de a central fechar o app, o Android deixa o serviço esperando a vez de voltar, e
     * esse pedido do próprio app passa na frente. Sem ele marcado, marca de novo. Espera até [waitMs]; se não voltar,
     * quem chamou segue para o fechar e reabrir de sempre.
     */
    private fun softRestart(app: Context, waitMs: Long): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        val intent = Intent(app, WhatsAppSender::class.java)
        val how = try {
            when {
                WhatsAppSender.isEnabled(app) -> {
                    app.startService(intent)
                    "pedindo ao Android para subir o serviço"
                }
                canWriteSecure(app) -> {
                    enableInSettings(app)
                    "marcando o serviço de novo nas configurações"
                }
                else -> return false
            }
        } catch (e: Throwable) {
            log(app, "religar sem fechar o app não deu: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        val ok = waitRunning(waitMs)
        // o serviço fica pelo vínculo da acessibilidade; o pedido de "subir" não precisa ficar valendo
        try { app.stopService(intent) } catch (e: Throwable) { }
        log(
            app,
            if (ok) "religado sem fechar o app em ${seconds(SystemClock.elapsedRealtime() - t0)} s ($how)"
            else "religar sem fechar o app não adiantou em ${waitMs / 1000} s ($how)",
        )
        return ok
    }

    /** Marca o serviço do volante nas configurações de acessibilidade, mantendo os dos outros apps. */
    private fun enableInSettings(ctx: Context) {
        val me = ctx.packageName + "/" + WhatsAppSender::class.java.name
        val cr = ctx.contentResolver
        val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val others = current.split(':').map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" && !it.startsWith(ctx.packageName + "/") }
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (others + me).joinToString(":"))
        Settings.Secure.putString(cr, Settings.Secure.ACCESSIBILITY_ENABLED, "1")
    }
    @Volatile private var holdLogged: String? = null
    @Volatile private var holdOrigin: String? = null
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
     * O app acabou de abrir (há menos de 30 s acordado), não por atualização nem logo depois de um destravar: é a central
     * abrindo o Jarvis ao ligar o carro (ou logo depois de desligar), e o serviço do volante volta travado como no
     * "carro ligado".
     */
    private fun freshStart(app: Context, reason: String): Boolean {
        if (reason != "app aberto" && reason != "início") return false
        // pelo tempo acordado (v74): se a central dormiu logo depois de o app abrir (13/12, 08:35, depois de desligar o
        // carro), a conta continua de onde parou quando ela acorda na partida
        if (SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis() > 30_000L) return false
        val now = System.currentTimeMillis()
        // logo depois de destravar, o serviço leva uns 10 s para voltar sozinho (registro de 11/12, 21:34)
        if (now - Config(app).hardResetAt < 3 * 60_000L) return false
        // depois de atualizar, o sistema religa o serviço sozinho em uns 3 s
        val updated = try { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }
        return now - updated > 2 * 60_000L
    }

    /**
     * No máximo 3 vezes por partida do carro e 1 a cada 3 minutos (30 s na partida e com o carro desligado), para nunca
     * virar um looping.
     * A central da BYD não reinicia entre uma viagem e outra, só dorme: até a versão 47 a conta era
     * por reinício da central e, depois de 3 viagens no mesmo dia, o volante ficava parado (registro
     * de 11/12, 15:02). Agora a conta recomeça a cada "carro ligado" ([newTrip]) e, por garantia,
     * depois de 1 hora sem precisar destravar.
     */
    private fun hardResetBlocked(ctx: Context, wake: Boolean): String? {
        val cfg = Config(ctx)
        val now = System.currentTimeMillis()
        if (now - cfg.hardResetAt > 60 * 60_000L) cfg.hardResetCount = 0
        if (cfg.hardResetCount >= 3) return "já tentei destravar 3 vezes desde que o carro ligou"
        // na partida (ou com o carro desligado), 30 s bastam: o destravar leva uns 11 s. v74: com o destravar já no
        // desligar, uma parada curta (abastecer) não pode deixar a partida esperando 3 minutos
        val gap = if (wake) 30_000L else 3 * 60_000L
        if (now - cfg.hardResetAt < gap) return "destravei há pouco, esperando o sistema"
        cfg.hardResetCount = cfg.hardResetCount + 1
        cfg.hardResetAt = now
        return null
    }

    /** O carro ligou de novo (a central só estava dormindo): zera as tentativas de destravar o volante. */
    fun newTrip(ctx: Context) {
        lastCarOnAt = SystemClock.elapsedRealtime()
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
