package com.wesley.carhome

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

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
    fun await(ms: Long, since: Long): Pair<Long, Boolean> {
        val end = System.currentTimeMillis() + ms
        lock.lock()
        try {
            // continua lendo até 2 minutos depois da última espera (o app volta a perguntar na hora)
            keepUntil = maxOf(keepUntil, end + 120_000L)
            if (thread?.isAlive != true) {
                unreadable = false
                thread = Thread({ loop() }, "farol").apply { isDaemon = true }.also { it.start() }
            }
            while (events <= since && !unreadable) {
                val left = end - System.currentTimeMillis()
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
            while (System.currentTimeMillis() < keepUntil) {
                val v = try { read() } catch (e: Throwable) { null }
                if (v == null) {
                    // uns 6 s sem conseguir ler: avisa quem espera e para
                    if (++misses >= 50) {
                        signal { unreadable = true }
                        return
                    }
                } else {
                    misses = 0
                    if (pattern.feed(v, System.currentTimeMillis())) signal { events++ }
                }
                Thread.sleep(120)
            }
        } catch (e: InterruptedException) {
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
                if (!cfg.flashOpens || !cfg.carEnabled || !carOn) {
                    seen = -1L
                    Thread.sleep(3_000L)
                    continue
                }
                val r = try { CarLink.request(app, "farol_espera 25000 $seen", 32_000) } catch (e: Exception) { null }
                if (r == null || !r.optBoolean("ok")) {
                    failures++
                    if (failures == 3) {
                        Registro.i(TAG, "não consigo ver a luz alta agora (${r?.optString("erro") ?: "sem resposta"}): dois sinais não abrem o Jarvis; tento de novo em 5 minutos")
                    }
                    seen = -1L
                    Thread.sleep(if (failures >= 3) 5 * 60_000L else 15_000L)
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
        // um sinal que respondeu "sim" a uma pergunta não abre o Jarvis
        if (Brain.hasQuestion() || FlashYes.answeredWithin(8_000L)) {
            Registro.i(TAG, "dois sinais de luz alta logo depois de responder uma pergunta: não abro o Jarvis")
            return
        }
        if (KeepAlive.screenVisible) {
            Registro.i(TAG, "dois sinais de luz alta: o Jarvis já está na tela")
            return
        }
        Registro.i(TAG, "dois sinais de luz alta: abrindo o Jarvis")
        Handler(Looper.getMainLooper()).post { openApp(app) }
    }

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
