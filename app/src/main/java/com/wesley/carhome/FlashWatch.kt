package com.wesley.carhome

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import kotlin.math.roundToInt

/**
 * Dois sinais de luz alta seguidos: um sinal é a luz alta acesa por pouco tempo (até [maxOnMs]); o segundo
 * tem que começar até [maxGapMs] depois de o primeiro apagar. Conta quando o segundo apaga, para ligar a luz alta
 * de verdade logo depois de um sinal não valer como dois.
 */
class DoubleFlash(private val maxOnMs: Long = 1_200L, private val maxGapMs: Long = 1_500L) {
    private var last: Int? = null
    private var riseAt = 0L
    private var firstEnd = 0L

    /** Uma leitura da luz alta (0 apagada, maior que 0 acesa) na hora [now]. true = acabou de ver os dois sinais. */
    fun feed(value: Int, now: Long): Boolean {
        val prev = last
        last = value
        if (prev == null) return false
        if (prev == 0 && value > 0) {
            riseAt = now
            return false
        }
        if (prev > 0 && value == 0) {
            val short = riseAt != 0L && now - riseAt <= maxOnMs
            val rise = riseAt
            riseAt = 0L
            if (!short) {
                firstEnd = 0L
                return false
            }
            if (firstEnd != 0L && rise - firstEnd <= maxGapMs) {
                firstEnd = 0L
                return true
            }
            firstEnd = now
        }
        return false
    }
}

/**
 * Quem vê os sinais é o ajudante do carro: ele lê a luz alta a cada 120 ms enquanto o app espera
 * ("farol_espera", em [CarHelper]). Aqui fica a parte do ajudante: o contador de sinais duplos.
 */
internal class FlashDetector(private val read: () -> Int?) {
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val changed = lock.newCondition()
    private val pattern = DoubleFlash()
    @Volatile private var events = 0L
    @Volatile private var keepUntil = 0L
    @Volatile private var unreadable = false
    private var thread: Thread? = null

    /**
     * Espera até [ms] por um sinal duplo novo (o app já viu [since]); devolve o total visto e se a luz alta pôde
     * ser lida. Com [since] menor que o total, volta na hora (o app ainda não sabia).
     */
    // v117 (segunda auditoria, EST2-04): o fim da espera, o "continuar lendo" e a hora dos sinais pelo relógio desde que a
    // central ligou (o relógio de parede desta central pula, e um pulo encurtava ou esticava a espera)
    fun await(ms: Long, since: Long): Pair<Long, Boolean> {
        val end = android.os.SystemClock.elapsedRealtime() + ms
        lock.lock()
        try {
            // continua lendo até 2 minutos depois da última espera (o app volta a perguntar na hora)
            keepUntil = maxOf(keepUntil, end + 120_000L)
            if (thread?.isAlive != true) {
                unreadable = false
                thread = Thread({ loop() }, "farol").apply { isDaemon = true }.also { it.start() }
            }
            // v127: o app pede a partir de um número que este ajudante ainda não chegou: o ajudante foi reaberto e a conta dele
            // recomeçou. Responde já com a conta de agora (antes esperava os 25 s, e os sinais dados nesse tempo se perdiam)
            while (events == since && !unreadable) {
                val left = end - android.os.SystemClock.elapsedRealtime()
                if (left <= 0) break
                changed.await(left, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            return events to !unreadable
        } finally {
            lock.unlock()
        }
    }

    private fun signal(update: () -> Unit) {
        lock.lock()
        try {
            update()
            changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    private fun loop() {
        var misses = 0
        try {
            while (android.os.SystemClock.elapsedRealtime() < keepUntil) {
                val v = try { read() } catch (e: Throwable) { null }
                if (v == null) {
                    // uns 6 s sem conseguir ler: avisa quem espera e para
                    if (++misses >= 50) {
                        signal { unreadable = true }
                        return
                    }
                } else {
                    misses = 0
                    if (pattern.feed(v, android.os.SystemClock.elapsedRealtime())) signal { events++ }
                }
                Thread.sleep(120)
            }
        } catch (e: InterruptedException) {
        }
    }
}

/**
 * O portão no sinal de luz (v103, pedido do Wesley em 16/12): com o carro a até 200 m de casa, os dois sinais de luz alta
 * acionam o portão como o controle, sem perguntar; a janelinha fala "Portão acionado". Mais longe, os sinais seguem
 * abrindo o Jarvis (se ligado), e o portão fica travado como o botão.
 *
 * v106 (auditoria de 17/12):
 * - a posição é a mesma dos botões do portão ([CarLocation.gateNow]: GPS bom de até 2 minutos ou a guardada com o carro
 *   parado desde ela); perto de casa sem posição boa, avisa que o portão está travado em vez de abrir o Jarvis;
 * - só devagar (até 30 km/h) e chegando, saindo (de ré, ainda em casa, ligado há até 5 minutos) ou bem na frente (até
 *   60 m): passar na rua piscando para alguém não aciona;
 * - um bipe na hora em que os sinais são aceitos; outro par com o comando em andamento ou até 30 s depois não aperta de
 *   novo (o portão ainda anda).
 *
 * v127: sem GPS (logo ao ligar, na garagem coberta), vale a posição guardada que o hodômetro confirma, de qualquer idade, com o
 * carro parado ou até 15 km/h ([CarLocation.SLOW_KMH]); e uma falha não segura mais os sinais seguintes.
 *
 * v119 (pedido do Wesley em 18/12): as condições de USO2-01 abaixo saíram. Fica: dois sinais a até 200 m de casa, com
 * posição boa do GPS, acionam o portão como o controle; e não aperta de novo em 10 s (USO2-02; v120: eram 30 s).
 *
 * v116 (segunda auditoria, USO2-01 e USO2-02):
 * - chegando é a distância caindo agora ([HomeWatch.approachingIn]), e bem na frente do portão (até 60 m) só até 15 km/h:
 *   passar em frente de casa, devagar, piscando para outro motorista, não aciona;
 * - saindo é de ré ou parado em casa há até 2 minutos ([HomeWatch.stillAtHomeWithin]); o "ligado há até 5 minutos"
 *   saiu (valia passando em frente de casa e recomeçava com o app reaberto);
 * - sem a velocidade do carro, só de ré;
 * - qualquer comando do portão nos últimos 30 s (voz, tela, pergunta) conta como portão andando: não aperta de novo.
 */
object GateFlash {
    const val RADIUS_M = 200f
    /** A posição usada pode ter até 2 minutos (parado em casa o GPS às vezes demora). */
    private const val FIX_MS = 2 * 60_000L
    /** Mais rápido que isso, um sinal de luz não vale como "sim" a uma pergunta ([FlashYes]). */
    const val MAX_KMH = 30.0

    /**
     * Depois de acionar, outro par de sinais não aperta de novo por este tempo (dois pares seguidos do mesmo sinal, ou o
     * "sim" de uma pergunta e os dois sinais juntos).
     * v120 (registro de 18/12, 13:23): eram 30 s, e o "fecha" do Wesley 24 s depois de abrir (já dentro de casa) foi
     * recusado; 10 s seguram os repetidos e deixam o abre, entra e fecha funcionar, como no controle.
     */
    const val QUIET_MS = 10_000L
    /** O aviso de que os sinais foram vistos, mas o portão ainda está andando. */
    const val SAY_JUST_DONE = "O portão acabou de ser acionado, então não apertei de novo."

    /** v127: outro par de sinais logo em seguida (até aqui) é o mesmo gesto: não precisa de aviso. */
    private const val SAME_GESTURE_MS = 3_000L
    private const val TAG = "sinal de luz"
    @Volatile private var busy = false
    @Volatile private var doneAt = 0L

    /** Os sinais valem para o portão? (ligado, casa salva, a posição recente e a até 200 m) */
    internal fun near(enabled: Boolean, distanceM: Float?, fixAgeMs: Long?, parked: Boolean = false): Boolean =
        enabled && distanceM != null && fixAgeMs != null && (parked || fixAgeMs <= FIX_MS) && distanceM <= RADIUS_M

    /**
     * Pode acionar agora, pelo tempo? (nenhum comando em andamento e nenhum nos últimos 30 s)
     * v116 (auditoria USO2-02): [commandAgoMs] = há quanto tempo foi o último comando do portão por qualquer caminho (voz,
     * tela, pergunta); null = nenhum.
     */
    internal fun quiet(busy: Boolean, doneAt: Long, now: Long, commandAgoMs: Long? = null): Boolean =
        !busy && !KeepAlive.recentWithin(doneAt, now, QUIET_MS) && (commandAgoMs == null || commandAgoMs !in 0 until QUIET_MS)

    /**
     * Os dois sinais acabaram de acontecer: perto de casa trata do portão (aciona, ou explica por que não) e devolve true;
     * longe, devolve false (aí os sinais podem abrir o Jarvis).
     */
    fun handle(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!cfg.gateFlash) return false
        val home = cfg.home() ?: return false
        // v121: logo depois de ligar, sem GPS ainda e sem a leitura completa do carro, a posição guardada de casa (o carro
        // parado desde ela) é conferida na hora, com uma leitura do hodômetro (antes esperava a leitura completa do vigia)
        val fix = CarLocation.gateNow(app) ?: CarLocation.stillHereNow(app)
        val dist = fix?.let { CarLocation.distanceM(it.lat, it.lon, home.first, home.second) }
        // v127: a guardada é da noite anterior (o carro dormiu na garagem): vale pelo hodômetro, não pela idade. Até a v126 os
        // 2 minutos valiam também para ela, e os dois sinais logo ao ligar, antes de o GPS pegar, não faziam nada
        if (dist == null || !near(true, dist, fix?.ageMs, fix?.parked == true)) {
            // pelo último palpite (até da rede) está perto de casa, mas sem posição boa: o portão fica travado, e os sinais
            // não abrem o Jarvis por cima da câmera de ré (era o que acontecia logo depois de ligar, com o GPS demorando)
            val rough = CarLocation.lastFix(app)?.let { CarLocation.distanceM(it.lat, it.lon, home.first, home.second) }
            if (dist == null && rough != null && rough <= RADIUS_M * 2) {
                Registro.i(TAG, "dois sinais perto de casa, mas sem posição boa do GPS: o portão fica travado")
                Handler(Looper.getMainLooper()).post {
                    OverlayService.notice(app, "Estou sem posição boa do GPS agora, então o portão fica travado. Tente de novo em instantes.")
                }
                return true
            }
            return false
        }
        // v127: sem uma posição de agora (garagem coberta), a velocidade diz se o carro ainda está ali. Pela guardada, só parado ou
        // manobrando: já andando na rua, um sinal para outro motorista não mexe no portão (ela ainda diria "em casa" por uns 45 s)
        var known: CarLocation.Fix? = fix
        if (fix.parked || fix.ageMs > CarLocation.NOW_MS) {
            val speed = CarLocation.speedNow(app)
            if (!CarLocation.slow(speed)) {
                if (fix.parked && speed != null) {
                    Registro.i(TAG, "dois sinais sem GPS e já a ${speed.toInt()} km/h: a posição guardada de casa não vale mais para o portão")
                    return false
                }
                if (fix.parked) {
                    Registro.i(TAG, "dois sinais sem GPS e sem a velocidade do carro: o portão fica travado")
                    Handler(Looper.getMainLooper()).post {
                        OverlayService.notice(app, "Estou sem GPS e sem a velocidade do carro agora, então o portão fica travado. Tente de novo em instantes.")
                    }
                    return true
                }
                // andando com uma posição de mais de 10 s: o comando procura uma nova antes, como até a v126
                known = null
            }
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (!quiet(busy, doneAt, now)) {
            Registro.i(TAG, "dois sinais de novo com o portão ainda andando: não aciono de novo")
            // v127: diz por quê (antes ficava calado, e parecia que os sinais não tinham sido vistos)
            if (!busy && now - doneAt > SAME_GESTURE_MS) {
                Handler(Looper.getMainLooper()).post { OverlayService.notice(app, SAY_JUST_DONE) }
            }
            return true
        }
        // v116 (auditoria USO2-02): o portão foi acionado há pouco por outro caminho (o "sim" da pergunta, a tela, a voz)
        val ago = Brain.lastCommandAt.takeIf { it > 0L }?.let { System.currentTimeMillis() - it }
        if (!quiet(false, 0L, now, ago)) {
            Registro.i(TAG, "dois sinais ${(ago ?: 0L) / 1000} s depois de um comando do portão: não aperto de novo (ele ainda anda)")
            Handler(Looper.getMainLooper()).post { OverlayService.notice(app, SAY_JUST_DONE) }
            return true
        }
        if (Brain.hasQuestion()) Brain.cancelPending("dois sinais de luz alta: o portão foi pelo sinal")
        // v119 (pedido do Wesley em 18/12): a regra é só esta: dois sinais a até 200 m de casa acionam o portão, como o
        // controle (abre se está fechado, fecha se está aberto). As condições da v116 (chegando com a distância caindo,
        // saindo só de ré ou parado em casa há 2 minutos, até 15 km/h na frente, sem a velocidade nada) recusavam os sinais
        // dele em silêncio
        busy = true
        val before = Brain.lastCommandAt
        try {
            beep()
            Registro.i(TAG, "dois sinais de luz alta a ${dist.roundToInt()} m de casa: acionando o portão")
            val text = try { Brain.reload(app); Brain.doGateRemote("sinal de luz", known) } catch (e: Exception) { "Não consegui acionar o portão agora." }
            Handler(Looper.getMainLooper()).post { OverlayService.notice(app, text) }
        } finally {
            busy = false
            // v127: só conta como "o portão está andando" se o comando saiu mesmo; numa falha (sem internet), outro par de
            // sinais tenta de novo na hora (antes ficava 10 s ignorado, em silêncio)
            if (Brain.lastCommandAt != before) doneAt = android.os.SystemClock.elapsedRealtime()
        }
        return true
    }

    /** O bipe de "sinais aceitos" (a confirmação falada só vem depois que a Tuya responde). */
    private fun beep() {
        try {
            val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 80)
            tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 250)
            Handler(Looper.getMainLooper()).postDelayed({ try { tg.release() } catch (e: Exception) { } }, 800L)
        } catch (e: Exception) {
        }
    }
}

/**
 * Dois sinais de luz alta seguidos abrem o Jarvis em tela cheia, como um toque no ícone dele (pedido do Wesley,
 * 11/12; até a v68 abria a janelinha de voz, e ele quer o app mesmo: 12/12). O app espera a notícia do ajudante numa
 * conexão que fica aberta até 25 s, só com o carro ligado; o ajudante é quem lê a luz alta.
 */
object FlashWatch {
    private const val TAG = "sinal de luz"
    @Volatile private var thread: Thread? = null

    /** O carro está ligado (o vigia do carro avisa). Desligado, não pergunta nada ao ajudante. */
    @Volatile var carOn = false

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            if (thread?.isAlive == true) return
            thread = Thread({ loop(app) }, "dois-sinais").apply { isDaemon = true }.also { it.start() }
        }
    }

    private fun loop(app: Context) {
        var seen = -1L
        var failures = 0
        while (true) {
            try {
                val cfg = Config(app)
                // v103: os dois sinais também são o controle do portão perto de casa
                // v121: o carro ligando é visto em até 1 s (eram 3 s)
                if (!(cfg.flashOpens || cfg.gateFlash) || !cfg.carEnabled || !carOn) {
                    seen = -1L
                    failures = 0
                    Thread.sleep(1_000L)
                    continue
                }
                val r = try { CarLink.request(app, "farol_espera 25000 $seen", 32_000) } catch (e: Exception) { null }
                if (r == null || !r.optBoolean("ok")) {
                    failures++
                    if (failures == 3) {
                        Registro.i(TAG, "não consigo ver a luz alta agora (${r?.optString("erro") ?: "sem resposta"}): tento de novo a cada pouco")
                    }
                    seen = -1L
                    // v121: logo depois de ligar o ajudante ainda está abrindo; antes, 3 falhas seguidas faziam os sinais
                    // ficarem 5 minutos sem ser vistos. Agora espera 5, 10, 15 s... até no máximo 1 minuto
                    Thread.sleep(minOf(60_000L, 5_000L * failures))
                    continue
                }
                failures = 0
                val ev = r.optLong("eventos", 0L)
                if (seen >= 0 && ev > seen) fire(app)
                seen = ev
            } catch (e: InterruptedException) {
                return
            } catch (e: Throwable) {
                Registro.w(TAG, "dois sinais: ${e.javaClass.simpleName}: ${e.message}")
                try { Thread.sleep(15_000L) } catch (x: InterruptedException) { return }
            }
        }
    }

    private fun fire(app: Context) {
        // um sinal que acabou de responder "sim" a uma pergunta (e já mandou o portão) não aperta de novo
        if (FlashYes.answeredWithin(8_000L)) {
            Registro.i(TAG, "dois sinais de luz alta logo depois de responder uma pergunta: não faço mais nada")
            return
        }
        // v103: perto de casa (até 200 m), os dois sinais são o controle do portão.
        // v119: mesmo com uma pergunta no ar (antes ela engolia os sinais: o portão não mexia e a pergunta ficava falando)
        // v127: antes de ler o carro (o portão não usa mais a marcha nem a velocidade desde a v119, e a leitura custava até 2,5 s)
        if (GateFlash.handle(app)) return
        // v106: a marcha e a velocidade de agora, lidas na hora (a leitura guardada pode ter segundos)
        val st = CarNow.readNow(app)
        if (Brain.hasQuestion()) {
            Registro.i(TAG, "dois sinais de luz alta com uma pergunta no ar: não abro o Jarvis")
            return
        }
        if (!Config(app).flashOpens) return
        if (KeepAlive.screenVisible) {
            Registro.i(TAG, "dois sinais de luz alta: o Jarvis já está na tela")
            return
        }
        // v106: nunca por cima da câmera de ré; sem saber a marcha, também não
        val gear = st?.gear
        if (gear == null || gear == "R") {
            Registro.i(TAG, "dois sinais de luz alta ${if (gear == "R") "de ré" else "sem saber a marcha"}: não abro o Jarvis (a câmera de ré fica livre)")
            return
        }
        // v118 (auditoria USO-01, que ficou pela metade): andando (ou sem saber a velocidade), a janelinha de voz, como os dois
        // toques no mudo, em vez da tela cheia por cima do Waze; parado, a tela cheia como antes
        val speed = st?.speed
        if (speed == null || speed > MOVING_KMH) {
            Registro.i(TAG, "dois sinais de luz alta ${speed?.let { "a ${it.toInt()} km/h" } ?: "sem a velocidade"}: chamando a janelinha de voz")
            Handler(Looper.getMainLooper()).post { OverlayService.start(app) }
            return
        }
        Registro.i(TAG, "dois sinais de luz alta, parado: abrindo o Jarvis")
        Handler(Looper.getMainLooper()).post { openApp(app) }
    }

    /** v118: acima disso, o carro está andando (os dois sinais chamam a janelinha, não a tela cheia). */
    const val MOVING_KMH = 5.0

    /**
     * Abre o Jarvis em tela cheia, como um toque no ícone dele: se já estava aberto por trás de outro app, volta como
     * estava. Pode abrir com outro app na frente porque o Jarvis tem a permissão de aparecer sobre os outros.
     */
    internal fun openApp(app: Context) {
        val intent = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: Intent(app, MainActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try {
            app.startActivity(intent)
        } catch (e: Exception) {
            Registro.w(TAG, "não consegui abrir o Jarvis: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
