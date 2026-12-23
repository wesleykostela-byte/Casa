package com.wesley.carhome

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * A saída de casa (v78, pedido do Wesley em 13/12): nos dias úteis, entre 5h e 9h30, ao ligar o carro em casa, o Jarvis
 *  1. pede o resumo do dia ao Jarvis do trabalho pelo WhatsApp (a resposta é lida quando chegar);
 *  2. dá bom dia com o tempo de agora e do dia;
 *  3. pergunta se abre a rota para o trabalho no Waze e, no sim, lê na tela do Waze o tempo de viagem e fala.
 * Uma vez por dia; tudo ligável em Configurações. O trabalho fica só no aparelho (endereço ou "salva o trabalho aqui"),
 * nunca no registro.
 *
 * v93 (15/12): o carro ligado em casa só "arma" a saída; ela começa com o carro a [AFTER_HOME_M] de casa, com o portão
 * para trás. Em 15/12 o bom dia começou junto com o "quer que eu feche o portão?" e o Wesley só conseguiu responder com
 * o sinal de luz.
 */
object SaidaDeCasa {
    const val DEFAULT_JARVIS_TEXT =
        "Bom dia, Jarvis! Estou saindo de casa para o trabalho. Me manda o resumo do meu dia: agenda, reuniões e pendências."
    const val QUESTION = "Abro a rota para o trabalho no Waze?"
    /** v130: a pergunta com a rota no próprio Jarvis. */
    const val QUESTION_JARVIS = "Abro a rota para o trabalho?"

    internal fun question(cfg: Config): String = if (cfg.navApp == "jarvis") QUESTION_JARVIS else QUESTION
    /** v93: a saída de casa espera o carro estar a esta distância de casa (pedido do Wesley em 15/12). */
    const val AFTER_HOME_M = 200f
    private const val START_DELAY_MS = 20_000L
    /** v93: até quando, depois de ligar o carro em casa, a saída ainda acontece (eram 10 minutos a partir da partida). */
    private const val MAX_AFTER_ON_MS = 20 * 60_000L
    private const val WAZE = "com.waze"
    private const val TAG = "saída de casa"

    @Volatile private var running = false

    /**
     * v106: o dia em que o pedido do resumo ao Jarvis do trabalho ficou para a primeira parada em P (vazio = nenhum).
     * v120 (registro de 18/12): gravado nas configurações, não só na memória. O app atualizado no caminho (07:13) recomeçou
     * e esqueceu o pedido: na parada em P (07:18) nada foi pedido.
     */
    private fun pendingDay(app: Context): String = Config(app).s(PENDING_KEY)

    private fun setPendingDay(app: Context, day: String) = Config(app).putNow(PENDING_KEY, day)

    private const val PENDING_KEY = "saida_jarvis_pendente"

    /** v106: o carro acabou de parar em P: manda o pedido do resumo que ficou esperando (só no mesmo dia). */
    fun onParked(app: Context) {
        val day = pendingDay(app)
        if (day.isEmpty()) return
        setPendingDay(app, "")
        if (day != today(System.currentTimeMillis())) return
        Thread({
            try {
                Brain.reload(app)
                val cfg = Config(app)
                val r = Brain.doSendJarvis(cfg.departJarvisText)
                Registro.i(TAG, "parado em P: pedi o resumo ao Jarvis do trabalho ($r)")
            } catch (e: Exception) {
                Registro.w(TAG, "parado em P, não consegui pedir o resumo: ${e.message}")
            }
        }, "saida-de-casa-p").start()
    }
    /** Quando o carro ligou (relógio desde que a central ligou; 0 = desligado). */
    @Volatile private var onAt = 0L
    /** A partida ([onAt]) em que o carro não estava em casa: não confere de novo até a próxima partida. */
    @Volatile private var notHomeFor = -1L
    /** A partida em que já ficou anotado "sem posição" (anota uma vez só; continua tentando). */
    @Volatile private var noFixLoggedFor = -1L
    /** v93: a partida em que o carro ligou em casa: a saída espera os [AFTER_HOME_M]. */
    @Volatile private var armedFor = -1L
    /** v93: a partida em que a saída já começou (não espera mais nada nela). */
    @Volatile private var ranFor = -1L

    /** Quando a última saída de casa começou (relógio desde que a central ligou; 0 = nenhuma neste processo). */
    @Volatile private var lastRunAt = 0L

    /**
     * A saída de casa está acontecendo, começou há menos de 5 minutos ou (v93) ainda vai começar, esperando o carro sair
     * de casa: o resumo da semana e o aviso de manutenção esperam (o resumo abriria o WhatsApp por cima do Waze).
     */
    fun busy(): Boolean = running || (lastRunAt != 0L && SystemClock.elapsedRealtime() - lastRunAt < 5 * 60_000L) || waiting()

    /** v93: armada nesta partida, esperando o carro chegar aos [AFTER_HOME_M] de casa. */
    private fun waiting(): Boolean {
        val start = onAt
        return start != 0L && armedFor == start && ranFor != start && SystemClock.elapsedRealtime() - start <= MAX_AFTER_ON_MS
    }

    /** v93: o que fazer numa leitura, pela distância de casa (sem Android: dá para testar). */
    enum class Passo { ESPERA, ARMA, LONGE, COMECA }

    /**
     * v93: [armed] = o carro já foi visto ligado em casa nesta partida; [distanceM] = a distância de casa agora (null =
     * sem posição). Ligado a mais de [homeRadius] (no mínimo 300 m) não é saída de casa; em casa, arma; armada, começa a
     * [AFTER_HOME_M] ou mais.
     */
    internal fun passo(armed: Boolean, distanceM: Float?, homeRadius: Int): Passo = when {
        distanceM == null -> Passo.ESPERA
        !armed && distanceM > maxOf(homeRadius, 300) -> Passo.LONGE
        !armed -> Passo.ARMA
        distanceM >= AFTER_HOME_M -> Passo.COMECA
        else -> Passo.ESPERA
    }

    /** Há quanto tempo o carro está ligado, pela leitura do carro (0 = desligado ou ainda sem leitura). */
    fun onForMs(): Long = onAt.let { if (it == 0L) 0L else SystemClock.elapsedRealtime() - it }

    private val br = Locale("pt", "BR")

    /** "5", "5h", "5h30", "05:30", "0530" -> "05:30"; null = hora inválida. */
    fun clock(text: String): String? {
        val t = text.trim().lowercase().replace('h', ':').replace('.', ':').trimEnd(':')
        val m = Regex("^(\\d{1,2})(?::(\\d{1,2}))?$").find(t) ?: Regex("^(\\d{2})(\\d{2})$").find(t) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].ifBlank { "0" }.toInt()
        if (h !in 0..23 || min !in 0..59) return null
        return String.format(Locale.US, "%02d:%02d", h, min)
    }

    private fun minutes(hhmm: String): Int {
        val c = clock(hhmm) ?: return 0
        return c.substring(0, 2).toInt() * 60 + c.substring(3, 5).toInt()
    }

    /** [now] está no horário (e, com [weekdays], de segunda a sexta)? A faixa pode passar da meia-noite. */
    internal fun inWindow(now: Long, from: String, to: String, weekdays: Boolean): Boolean {
        val c = Calendar.getInstance().apply { timeInMillis = now }
        val dow = c.get(Calendar.DAY_OF_WEEK)
        if (weekdays && (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY)) return false
        val m = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        val a = minutes(from)
        val b = minutes(to)
        return if (a <= b) m in a until b else m >= a || m < b
    }

    internal fun today(now: Long): String = SimpleDateFormat("yyyyMMdd", br).format(Date(now))

    /** O carro ligou (primeira leitura de ligado): confere uns 20 s depois, com a central já de pé (v93: e a cada leitura). */
    fun carOn(ctx: Context) {
        val app = ctx.applicationContext
        onAt = SystemClock.elapsedRealtime()
        Handler(Looper.getMainLooper()).postDelayed({ maybeRun(app, "partida") }, START_DELAY_MS)
    }

    fun carOff() {
        onAt = 0L
    }

    /**
     * Começa a saída de casa, se for a hora: ligada, no horário, ainda não feita hoje e carro ligado há 20 s a 20 min. v93:
     * primeiro confere que o carro ligou em casa (arma); depois espera o carro estar a [AFTER_HOME_M] de casa e nenhuma
     * conversa, pergunta ou portão para fechar no ar. Chamada a cada leitura do carro, na partida e a cada minuto.
     */
    @Synchronized
    fun maybeRun(ctx: Context, why: String) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!cfg.departOn || running) return
        val now = System.currentTimeMillis()
        if (cfg.departDoneDay == today(now)) return
        if (!inWindow(now, cfg.departFrom, cfg.departTo, cfg.departWeekdays)) return
        if (!CarBubble.carIsOn) return
        val since = onAt
        val el = SystemClock.elapsedRealtime() - since
        if (since == 0L || el < START_DELAY_MS - 2_000L || el > MAX_AFTER_ON_MS) return
        if (since == notHomeFor || since == ranFor) return
        val home = cfg.home()
        if (home == null) {
            Registro.i(TAG, "não fiz: a casa não está salva em Configurações")
            cfg.departDoneDay = today(now)
            return
        }
        val fix = CarLocation.gateNow(app)
        val d = fix?.let { CarLocation.distanceM(it.lat, it.lon, home.first, home.second) }
        when (passo(armedFor == since, d, cfg.homeRadius)) {
            Passo.ESPERA -> {
                if (d == null && noFixLoggedFor != since) {
                    Registro.i(TAG, "não fiz ainda: sem posição para saber se o carro está em casa (tento de novo a cada leitura)")
                    noFixLoggedFor = since
                }
                return
            }
            Passo.LONGE -> {
                // v86: em km a partir de 1 km (antes "a 457748 m de casa")
                val dd = d ?: 0f
                Registro.i(TAG, "não fiz: o carro ligou a " + (if (dd >= 1_000) "${(dd / 1000).roundToInt()} km" else "${dd.roundToInt()} m") + " de casa")
                notHomeFor = since
                return
            }
            Passo.ARMA -> {
                armedFor = since
                Registro.i(TAG, "o carro ligou em casa: o bom dia vem a ${AFTER_HOME_M.roundToInt()} m de casa, com o portão para trás")
                return
            }
            Passo.COMECA -> Unit
        }
        // a 200 m: ainda com uma conversa, uma pergunta (o portão) ou o portão para fechar daqui a pouco, espera a próxima
        if (OverlayService.running || Brain.hasQuestion() || GateAuto.holdWheelReset() != null) return
        ranFor = since
        start(app, why, test = false)
    }

    /** Pelo botão de Configurações ou pela voz: faz agora, sem olhar horário nem se está em casa. */
    fun test(ctx: Context): String {
        if (running) return "A saída de casa já está acontecendo."
        start(ctx.applicationContext, "teste", test = true)
        return "Fazendo a saída de casa agora, como teste."
    }

    private fun start(app: Context, why: String, test: Boolean) {
        running = true
        lastRunAt = SystemClock.elapsedRealtime()
        Thread({
            try {
                run(app, why, test)
            } catch (e: Exception) {
                Registro.w(TAG, "falhou: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                running = false
            }
        }, "saida-de-casa").start()
    }

    private fun run(app: Context, why: String, test: Boolean) {
        val cfg = Config(app)
        val now = System.currentTimeMillis()
        val fix = CarLocation.gateFix(app, 8_000L)
        val home = cfg.home()
        // v93: em casa e a 200 m já foram conferidos em [maybeRun]
        if (!test) cfg.departDoneDay = today(now)
        Registro.i(TAG, "começou ($why)")
        Brain.reload(app)

        // 1. o resumo do dia, pedido ao Jarvis do trabalho (a resposta é lida quando chegar)
        var asked = false
        if (cfg.departJarvis && cfg.jarvisNumber.isNotBlank()) {
            // v106 (auditoria): com o carro andando, só pelo "Responder" da notificação (sem trocar a tela para o WhatsApp no
            // trajeto); sem ele, o pedido fica para a primeira parada em P
            // v116 (auditoria USO2-04): sem leitura do carro, conta como andando (antes contava como parado e podia abrir o
            // WhatsApp no trajeto); o teste das Configurações, pedido na tela, continua como antes
            val speed = CarNow.fresh(6_000L)?.speed ?: CarNow.readNow(app)?.speed
            val moving = if (speed == null) !test else speed > 5.0
            val r = try { Brain.doSendJarvis(cfg.departJarvisText, notifyOnly = moving) } catch (e: Exception) { "não consegui: ${e.message}" }
            if (r == Brain.NO_REPLY_YET) {
                setPendingDay(app, today(now))
                Registro.i(TAG, "Jarvis do trabalho: o carro está andando e não há notificação para responder; peço quando parar em P")
            } else {
                asked = r.startsWith("Mensagem enviada") || r.contains("aperto o enviar")
                Registro.i(TAG, "Jarvis do trabalho: $r")
            }
        }

        // 2. bom dia com o tempo (onde o carro está; sem posição, em casa)
        val at = fix?.let { it.lat to it.lon } ?: home
        val weather = at?.let { (lat, lon) ->
            try { weatherLine(Weather.forCar(lat, lon, null), now) } catch (e: Exception) {
                Registro.w(TAG, "sem a previsão do tempo: ${e.javaClass.simpleName}")
                null
            }
        }
        val parts = mutableListOf(greeting(now))
        weather?.let { parts += it }
        if (asked) parts += "Pedi o resumo do dia ao Jarvis do trabalho; leio quando chegar."

        // 3. a rota para o trabalho
        if (cfg.departRoute && cfg.work() != null) {
            // v85: uma pergunta do portão no ar (abrir na ré, fechar no D) vem antes: espera ela ser respondida. Antes esta
            // pergunta tomava o lugar dela, o "sim" abria o Waze e o portão ficava aberto.
            val waited = waitForOtherQuestions()
            if (waited != null) {
                Registro.i(TAG, "sem a pergunta da rota: $waited")
                parts += "Se quiser a rota para o trabalho, é só pedir."
                val text = parts.joinToString(" ")
                Handler(Looper.getMainLooper()).post { OverlayService.notice(app, text) }
                return
            }
            val q = question(cfg)
            parts += q
            val text = parts.joinToString(" ")
            Brain.askConfirm(q, close = false) { openRoute(app, "saída de casa") }
            Registro.i(TAG, "perguntei: $q")
            Handler(Looper.getMainLooper()).post { OverlayService.ask(app, text) }
        } else {
            if (cfg.departRoute) Registro.i(TAG, "sem a pergunta da rota: o trabalho não está salvo")
            val text = parts.joinToString(" ")
            Handler(Looper.getMainLooper()).post { OverlayService.notice(app, text) }
        }
    }

    /**
     * Espera (até 1 minuto) não haver outra pergunta do app no ar nem o portão esperando o D depois da ré. Devolve null
     * quando pode perguntar, ou o motivo de não ter perguntado.
     */
    private fun waitForOtherQuestions(): String? {
        val end = SystemClock.elapsedRealtime() + 60_000L
        while (true) {
            val why = when {
                Brain.hasQuestion() -> "outra pergunta do app ainda estava no ar"
                GateAuto.holdWheelReset() != null -> "o portão ainda esperava a saída de casa"
                else -> return null
            }
            if (SystemClock.elapsedRealtime() >= end) return why
            try { Thread.sleep(2_000L) } catch (e: InterruptedException) { return why }
        }
    }

    internal fun greeting(now: Long): String {
        val h = Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)
        return when (h) {
            in 4..11 -> "Bom dia!"
            in 12..17 -> "Boa tarde!"
            else -> "Boa noite!"
        }
    }

    private fun graus(v: Double): String = "${v.roundToInt()} graus"

    /** "Agora faz 24 graus, céu limpo. Hoje a máxima é 33 e a mínima 22, com 60% de chance de chuva." */
    internal fun weatherLine(f: Weather.Forecast, now: Long): String {
        val sb = StringBuilder("Agora faz ").append(graus(f.now.temp)).append(", ").append(Weather.describe(f.now.code))
        val today = f.days.firstOrNull { Weather.dayName(it.time, now) == "Hoje" }
        if (today != null) {
            sb.append(". Hoje a máxima é ").append(today.max.roundToInt()).append(" e a mínima ").append(today.min.roundToInt())
            if (today.rainChance >= 30) sb.append(", com ").append(today.rainChance).append("% de chance de chuva")
            else sb.append(", sem chuva prevista")
            // a primeira hora com chuva provável nas próximas 12
            f.hours.take(12).firstOrNull { it.rainChance >= 50 }?.let { h ->
                if (today.rainChance >= 30) sb.append(", mais provável por volta das ").append(Weather.hourName(h.time))
            }
        }
        return sb.append('.').toString()
    }

    // ---------- a rota e o tempo de viagem ----------

    /**
     * Abre a rota para o trabalho: no próprio Jarvis (v130, [nav] = "jarvis"), que já diz o tempo; ou no Waze (sem ele, no
     * Google Maps), onde o tempo de viagem é lido na tela pelo serviço de acessibilidade. As coordenadas não vão para o registro.
     */
    fun openRoute(ctx: Context, why: String, nav: String? = null): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        val w = cfg.work()
            ?: return "O trabalho ainda não está salvo. Quando estiver lá, diga \"salva o trabalho aqui\", ou coloque o endereço em Configurações."
        if ((nav ?: cfg.navApp) == "jarvis") {
            val r = Navegador.iniciar(app, Navegador.Alvo("o trabalho", w.first, w.second, trabalho = true), why)
            if (r.ok || !r.tentaWaze) return r.frase
        } else {
            Navegador.encerrar("rota pedida em outro app")
        }
        val waze = Intent(Intent.ACTION_VIEW, Uri.parse(String.format(Locale.US, "waze://?ll=%.6f,%.6f&navigate=yes", w.first, w.second)))
            .setPackage(WAZE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            app.startActivity(waze)
        } catch (e: ActivityNotFoundException) {
            val maps = Intent(Intent.ACTION_VIEW, Uri.parse(String.format(Locale.US, "google.navigation:q=%.6f,%.6f", w.first, w.second)))
                .setPackage("com.google.android.apps.maps").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                app.startActivity(maps)
                Registro.i(TAG, "rota para o trabalho aberta no Google Maps ($why)")
                "Rota para o trabalho aberta no Google Maps."
            } catch (e2: Exception) {
                "Nem o Waze nem o Google Maps estão instalados na multimídia."
            }
        } catch (e: Exception) {
            return "Não consegui abrir o Waze: ${e.message}"
        }
        Registro.i(TAG, "rota para o trabalho aberta no Waze ($why)")
        if (!WhatsAppSender.isRunning()) return "Abrindo a rota para o trabalho no Waze."
        readEtaLater(app)
        return "Abrindo a rota para o trabalho no Waze. Já te falo o tempo de viagem."
    }

    /** O tempo de viagem lido na tela do Waze. */
    class Eta(val minutes: Int, val arrival: String?, val km: String?)

    private val RX_H_MIN = Regex("(?i)(?<![\\d/])(\\d{1,2})\\s*h\\s*(\\d{1,2})\\s*min")
    private val RX_H_COLON = Regex("(?i)(?<![\\d:])(\\d{1,2}):(\\d{2})\\s*h\\b")
    private val RX_MIN = Regex("(?i)(?<![\\d,.])(\\d{1,3})\\s*min\\b")
    private val RX_H = Regex("(?i)(?<![\\d/:])(\\d{1,2})\\s*h\\b(?!\\s*\\d)")
    private val RX_CLOCK = Regex("(?<![\\d:])([01]?\\d|2[0-3]):([0-5]\\d)(?![\\d:])(?!\\s*h\\b)")
    private val RX_KM = Regex("(?i)(?<![\\d,.])(\\d{1,4}(?:[.,]\\d)?)\\s*km\\b(?!\\s*/\\s*h)")

    /** Lê os textos da tela do Waze: "18 min", "1 h 05 min" ou "1:05 h"; a chegada "07:42"; "12 km". Null = não achou. */
    internal fun eta(texts: List<String>): Eta? {
        val all = texts.joinToString("   ") { it.replace('\n', ' ') }
        val minutes = RX_H_MIN.find(all)?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }
            ?: RX_H_COLON.find(all)?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }
            ?: RX_MIN.find(all)?.groupValues?.get(1)?.toInt()
            ?: RX_H.find(all)?.let { it.groupValues[1].toInt() * 60 }
            ?: return null
        if (minutes <= 0 || minutes > 24 * 60) return null
        val arrival = RX_CLOCK.find(all)?.let { "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}" }
        val km = RX_KM.find(all)?.groupValues?.get(1)
        return Eta(minutes, arrival, km)
    }

    /** "18 minutos", "1 hora e 5 minutos", "2 horas". */
    internal fun duration(min: Int): String {
        val h = min / 60
        val m = min % 60
        val hs = if (h == 1) "1 hora" else "$h horas"
        val ms = if (m == 1) "1 minuto" else "$m minutos"
        return when {
            h == 0 -> ms
            m == 0 -> hs
            else -> "$hs e $ms"
        }
    }

    internal fun etaPhrase(e: Eta): String {
        val sb = StringBuilder("O Waze calcula ").append(duration(e.minutes)).append(" até o trabalho")
        e.km?.let { sb.append(", ").append(it.replace('.', ',')).append(" quilômetros") }
        e.arrival?.let { sb.append(", chegando às ").append(it) }
        return sb.append('.').toString()
    }

    private fun readEtaLater(app: Context) {
        // v85: um erro na leitura da tela do Waze não derruba o app (era uma linha solta, sem proteção)
        Thread({
            try { readEta(app) } catch (e: Throwable) { Registro.w(TAG, "leitura do tempo no Waze falhou: ${e.javaClass.simpleName}") }
        }, "tempo-waze").start()
    }

    /** Espera o Waze calcular a rota e lê o tempo de viagem (até uns 30 s). */
    private fun readEta(app: Context) {
        var seen = 0
        for (wait in listOf(6_000L, 4_000L, 5_000L, 7_000L, 8_000L)) {
            try { Thread.sleep(wait) } catch (e: InterruptedException) { return }
            val texts = WhatsAppSender.frontTexts(WAZE)
            seen = maxOf(seen, texts.size)
            val e = eta(texts) ?: continue
            val phrase = etaPhrase(e)
            Registro.i(TAG, "tempo de viagem no Waze: ${e.minutes} min" + (e.km?.let { ", $it km" } ?: "") + (e.arrival?.let { ", chegada $it" } ?: ""))
            Handler(Looper.getMainLooper()).post { OverlayService.notice(app, phrase) }
            return
        }
        // só os textos curtos com número (sem nomes de rua), para entender a tela do Waze depois
        val sample = WhatsAppSender.frontTexts(WAZE).filter { t -> t.length <= 12 && t.any { it.isDigit() } }.take(12)
        Registro.w(TAG, "não achei o tempo de viagem na tela do Waze ($seen textos; com números: $sample)")
        Handler(Looper.getMainLooper()).post { OverlayService.notice(app, "Não consegui ler o tempo de viagem no Waze.") }
    }

    // ---------- o trabalho (pela voz) ----------

    private val WORK_WORDS = setOf("trabalho", "servico", "meu trabalho", "meu servico", "o trabalho", "o servico")

    /** O destino falado é "o trabalho"? */
    internal fun isWork(destination: String): Boolean =
        AbrirApp.norm(destination).replace(Regex("[.,!?]"), "").replace(Regex("^(pro|pra|para o|para|ate o|ao)\\s+"), "").trim() in WORK_WORDS

    /**
     * Pela voz: [action] "rota", "salvar_aqui", "endereco" (com [address]), "apagar", "consultar" ou "testar_saida".
     * O endereço e as coordenadas não vão para o registro.
     */
    fun byVoice(ctx: Context, action: String, address: String?): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        return when (AbrirApp.norm(action).replace(' ', '_')) {
            "rota" -> openRoute(app, "pedido por voz")
            "salvar_aqui", "salvar" -> {
                val fix = CarLocation.fix(app, 10_000L, freshMs = 30_000L)
                    ?: return "Não consegui a posição do carro agora. Tente de novo daqui a pouco."
                if (fix.accuracy > 150f) return "O GPS está fraco agora (uns ${fix.accuracy.roundToInt()} m). Espere firmar e peça de novo."
                cfg.setWork(fix.lat, fix.lon, "posição salva em " + SimpleDateFormat("dd/MM/yyyy", br).format(Date()))
                Registro.i(TAG, "trabalho salvo pela posição do carro (precisão ${fix.accuracy.roundToInt()} m)")
                "Pronto, salvei aqui como o trabalho."
            }
            "endereco" -> {
                val a = address?.trim().orEmpty()
                if (a.isEmpty()) return "Faltou o endereço do trabalho."
                val c = Config.parseCoordinates(a)
                if (c != null) {
                    cfg.setWork(c.first, c.second, "coordenadas")
                    Registro.i(TAG, "trabalho salvo por coordenadas ditas")
                    return "Pronto, salvei essas coordenadas como o trabalho."
                }
                val place = Geo.lookup(a, CarLocation.recent())
                    ?: return "Não achei esse endereço no mapa. Tente com a cidade, ou diga \"salva o trabalho aqui\" quando estiver lá."
                cfg.setWork(place.lat, place.lon, place.name)
                Registro.i(TAG, "trabalho salvo por endereço (achado no mapa)")
                "Salvei o trabalho em ${place.name}."
            }
            "apagar" -> {
                cfg.clearWork()
                Registro.i(TAG, "trabalho apagado")
                "Apaguei o trabalho."
            }
            "testar_saida", "testar" -> test(app)
            else -> {
                val w = if (cfg.work() == null) "o trabalho não está salvo" else "o trabalho está salvo (${cfg.workName.ifBlank { "coordenadas" }})"
                val on = if (cfg.departOn) "ligada, de ${cfg.departFrom} às ${cfg.departTo}" + (if (cfg.departWeekdays) " nos dias úteis" else " todos os dias") else "desligada"
                "A saída de casa está $on; $w."
            }
        }
    }
}
