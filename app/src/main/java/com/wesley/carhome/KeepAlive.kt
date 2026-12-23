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
            // v85: cada conferência separada; um erro numa não derruba o app nem para as conferências seguintes
            val me = this@KeepAliveService
            try {
                safe { KeepAlive.ensureWheelService(me, KeepAlive.PERIODIC) }
                safe { KeepAlive.grantMissing(me) }
                // a posição não pode ficar parada: o vigia de casa (portão na chegada e na saída) depende dela
                safe { CarLocation.keepFresh(me) }
                // a chave do Jarvis na tela da BYD, se ficou para depois (carro andando na hora da atualização)
                safe { InicioAutomatico.maybeRun(me, "conferência") }
                // v78: a saída de casa (se a partida estava ocupada), o resumo da semana e o aviso de manutenção
                safe { SaidaDeCasa.maybeRun(me, "conferência") }
                safe { Semana.maybeSend(me) }
                safe { Manutencao.maybeWarn(me) }
                // v81: a conta da autonomia no registro a cada 30 minutos com o carro ligado
                safe { Autonomia.maybeLog(me) }
                // v82: o mapa de velocidades de Rondônia e Mato Grosso guardado inteiro (uma vez por mapa novo)
                safe { MapaLimites.maybeDownloadRegion(me) }
            } finally {
                handler.removeCallbacks(this)
                handler.postDelayed(this, 60_000)
            }
        }
    }

    /** Roda uma conferência; se ela falhar, anota e segue (v85). */
    private fun safe(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            try { Registro.w("serviço fixo", "uma conferência falhou: ${e.javaClass.simpleName}: ${e.message}") } catch (x: Throwable) { }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Em primeiro plano "com localização": sem isso, com o Jarvis atrás do Waze o Android para de mandar a posição ao app,
     * e o "chegando em casa" só acontecia ao abrir o Jarvis (11/12).
     */
    private fun goForeground() {
        try {
            val n = notification()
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
    }

    override fun onCreate() {
        super.onCreate()
        alive = true
        goForeground()
        KeepAlive.scheduleJob(this)
        handler.postDelayed(tick, 3000)
        // posição do carro sempre pronta para "o que tem perto daqui"
        CarLocation.startTracking(this)
        // v130: o app caiu ou atualizou com uma rota aberta: continua dela
        parte("rota ao abrir") { Navegador.aoAbrir(this) }
        // dados do carro para a tela e o aviso de "desligou com janela aberta"
        CarWatch.start(this)
        // v103: o portão no sinal de luz substitui as perguntas da ré e do D (uma vez só)
        parte("migração do portão") { Config(this).migrateGateFlash() }
        FlashWatch.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v85: se o primeiro plano falhou no começo, tenta de novo a cada pedido (cada startForegroundService sem ele vira erro)
        if (foreground != true) goForeground()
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
        // v106 (auditoria EST-01): com o app vivo e a última leitura dizendo "carro desligado", o agendamento não faz nada (o
        // vigia segue sozinho). Antes ele podia mexer no volante e até fechar e reabrir o app à força com o carro parado
        val s = CarNow.latest()
        // v118 (auditoria EST-01, que ficou pela metade): a idade da leitura conta o tempo com a central dormindo; depois de
        // 30 minutos dormindo, o agendamento voltava a religar o serviço com o carro desligado. Agora, com o serviço fixo
        // vivo e a última leitura "desligado" (de qualquer idade), não faz nada: o vigia segue sozinho e vê a partida
        if (s != null && s.on == false && KeepAliveService.alive) return false
        if (s != null && s.on == false && CarNow.ageMs(s) < 30 * 60_000L) return false
        KeepAlive.start(this, "agendamento")
        return false
    }
    override fun onStopJob(params: JobParameters?): Boolean = true
}

/** Tela invisível, só para iniciar o serviço quando a central não deixa iniciar em segundo plano. */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        KeepAlive.start(this, intent?.getStringExtra("motivo") ?: "tela de início", fromLauncher = true)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

object KeepAlive {
    private const val JOB_ID = 4242
    const val PERIODIC = "conferência periódica"

    /**
     * Sobe o serviço fixo. Se o Android não deixar (segundo plano bloqueado), abre a tela invisível, que pode. v85: chamado
     * pela própria tela invisível ([fromLauncher]), não abre ela de novo (se o serviço nunca subisse, as duas ficavam se
     * chamando sem parar).
     */
    fun start(ctx: Context, reason: String, fromLauncher: Boolean = false) {
        val i = Intent(ctx, KeepAliveService::class.java).putExtra("motivo", reason)
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (e: Exception) {
            if (fromLauncher) {
                log(ctx, "não consegui iniciar o serviço fixo nem pela tela invisível: ${e.javaClass.simpleName}: ${e.message}")
                return
            }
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

    /**
     * Anota no registro do volante (aparece em Configurações e vai no relatório). v85: as duas anotações numa gravação só;
     * na thread da tela sem esperar o disco (antes eram duas esperas seguidas, por exemplo ao conectar o serviço). Fora
     * dela continua esperando: a linha de antes de fechar e reabrir o app precisa estar no disco.
     */
    @Synchronized
    fun log(ctx: Context, msg: String) {
        Registro.init(ctx)
        Registro.i("volante", msg)
        try {
            val prefs = Config.prefsOf(ctx)
            val time = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale("pt", "BR")).format(java.util.Date())
            val line = "$time $msg".trim()
            val old = prefs.getString("guard_log", "").orEmpty()
            val guard = (listOf(line) + old.lines().filter { it.isNotBlank() }).take(15).joinToString("\n").trim()
            val edit = prefs.edit().putString("last_guard", line).putString("guard_log", guard)
            if (Looper.myLooper() == Looper.getMainLooper()) edit.apply() else edit.commit()
        } catch (e: Throwable) { }
    }

    /** Uma conferência do volante por vez (v85: trocado de uma só vez, sem duas threads passarem juntas). */
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)
    /**
     * Depois de esgotar as tentativas, a conferência de cada minuto espera mais (não fica religando à toa). v85: pelo
     * relógio desde que a central ligou.
     */
    @Volatile private var nextPeriodicTry = 0L

    /**
     * [since] foi há menos de [windowMs] de [now] (os dois no mesmo relógio)? 0 = nunca. Uma diferença negativa (o
     * horário do carro voltou, ou a central reiniciou) conta como antigo (v85: em 12/12 o relógio voltou uma hora e o
     * "destravei há pouco" ficaria valendo por uma hora).
     */
    internal fun recentWithin(since: Long, now: Long, windowMs: Long): Boolean = since > 0L && now - since in 0 until windowMs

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
     * v85: o "religar sem fechar o app" (pedir ao Android para subir o serviço) saiu: não funcionou nenhuma vez (13/12:
     * 14:43, 18:30, 20:26 e 20:27) e custava 3 a 5 s antes do que funciona. O desligar e ligar nas configurações funcionou
     * todas as vezes em que foi tentado (12/12: 13:25, 14:36 e 18:59; 13/12: 20:27, uns 2 s) e agora vem antes do fechar e
     * reabrir também no app recém-aberto (em 13/12, 20:26, o fechar e reabrir não adiantou e o desligar e ligar resolveu).
     * Com a central acordando no "carro ligado" continua direto o fechar e reabrir (13/12: 8 de 8 em 4 a 7 s).
     */
    fun ensureWheelService(ctx: Context, reason: String, allowHardReset: Boolean = true) {
        if (WhatsAppSender.isRunning()) return
        if (reason == PERIODIC && SystemClock.elapsedRealtime() < nextPeriodicTry) return
        if (!busy.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        val worker = Thread {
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
                // desmarcado nas configurações (sem ele marcado, nem o fechar e reabrir traz o serviço de volta): marca de novo
                if (reason != AFTER_HOLD && !WhatsAppSender.isEnabled(app) && canWriteSecure(app)) {
                    try { enableInSettings(app) } catch (e: Throwable) { }
                    if (waitRunning(3_000L)) {
                        log(app, "religado marcando o serviço de novo nas configurações")
                        holdLogged = null
                        return@Thread
                    }
                }
                // v85: o app recém-aberto (não a central acordando) também tenta primeiro o desligar e ligar, pelo próprio app
                val toggleFirst = fresh && reason != "carro ligado" && canWriteSecure(app)
                if (reason != AFTER_HOLD && (!wake || toggleFirst)) {
                    val viaAdb = !canWriteSecure(app)
                    if (!viaAdb) {
                        try { toggleDirect(app) } catch (e: Throwable) { log(app, "desligar e ligar o serviço falhou: ${e.javaClass.simpleName}") }
                    } else {
                        val out = try { LocalAdb.grantJarvisAccess(app) } catch (e: Throwable) { "falhou: ${e.message}" }
                        log(app, "ADB: " + (out.lines().firstOrNull { it.startsWith("Acessibilidade") } ?: out.take(120)))
                    }
                    if (waitRunning(if (wake) 3_000L else 8_000L)) {
                        log(app, "religado " + if (viaAdb) "pelo ADB" else "pelo próprio app")
                        holdLogged = null
                        return@Thread
                    }
                    if (wake) log(app, "desligar e ligar o serviço não adiantou em 3 s")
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
                    if (blocked.startsWith("já tentei")) nextPeriodicTry = SystemClock.elapsedRealtime() + 10 * 60_000L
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
                busy.set(false)
            }
        }
        try {
            worker.start()
        } catch (e: Throwable) {
            busy.set(false)
        }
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
        if (WhatsAppSender.isRunning() || busy.get()) return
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
        // logo depois de destravar, o serviço leva uns 10 s para voltar sozinho (registro de 11/12, 21:34). v85: pelo
        // relógio desde que a central ligou (veja [hardResetBlocked])
        if (recentWithin(Config(app).hardResetAt, SystemClock.elapsedRealtime(), 3 * 60_000L)) return false
        // depois de atualizar, o sistema religa o serviço sozinho em uns 3 s (com o relógio voltando para antes da
        // atualização não dá para saber: vale como atualização recente)
        val updated = try { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }
        return System.currentTimeMillis() - updated > 2 * 60_000L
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
        // v85: pelo relógio desde que a central ligou (a hora guardada sobrevive ao fechar e reabrir do app; uma central
        // reiniciada conta do zero). Com a hora do carro, uma volta de 1 hora deixava o destravar bloqueado por 1 hora.
        // A hora guardada pela v84 (do relógio do carro) é bem maior que este relógio: conta como antiga.
        val now = SystemClock.elapsedRealtime()
        if (!recentWithin(cfg.hardResetAt, now, 60 * 60_000L)) cfg.hardResetCount = 0
        if (cfg.hardResetCount >= 3) return "já tentei destravar 3 vezes desde que o carro ligou"
        // na partida (ou com o carro desligado), 30 s bastam: o destravar leva uns 11 s. v74: com o destravar já no
        // desligar, uma parada curta (abastecer) não pode deixar a partida esperando 3 minutos
        val gap = if (wake) 30_000L else 3 * 60_000L
        if (recentWithin(cfg.hardResetAt, now, gap)) return "destravei há pouco, esperando o sistema"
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
