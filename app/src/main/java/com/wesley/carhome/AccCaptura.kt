package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * v87: a captura do ACC, para a tela "tipo Tesla" (o carro, as faixas, o carro da frente, os sensores).
 *
 * Com o carro andando, lê a cada segundo, pelo ajudante, o ACC e as faixas do painel, a assistência ao motorista e (até
 * 20 km/h) os sensores de estacionamento ([AccLeitor]), e grava num arquivo à parte só o que mudou, com a hora (a mesma
 * das linhas do registro) e a velocidade. A cada 10 minutos lê inteiras as partes de [AccLeitor.FULL_DEVICES], uma por
 * segundo; o que mudou ali passa a ser lido a cada segundo também. Só leitura: nenhum comando vai ao carro.
 *
 * O arquivo (e o catálogo, uma vez por versão) vai no fim do registro enviado: é como vamos descobrir o que cada número
 * quer dizer antes de desenhar a tela. "Marca ..." falado com a captura rodando vira uma linha no arquivo ([mark]).
 *
 * Para quando o carro desliga, fica 30 s parado em P ou a opção é desligada em Configurações. Se o carro não responder
 * três vezes seguidas, para e só tenta de novo 10 minutos depois.
 */
object AccCaptura {
    const val FILE = "acc-captura.txt"
    const val CATALOG_FILE = "acc-catalogo.txt"

    const val PERIOD_MS = 1_000L

    /** Com as leituras levando mais que isso no carro (média das últimas), o ritmo cai para uma a cada 2 s. */
    const val HEAVY_CAR_MS = 300L
    const val HEAVY_PERIOD_MS = 2_000L

    const val START_KMH = 5.0
    const val PARKED_STOP_MS = 30_000L
    const val FIRST_FULL_AFTER_MS = 90_000L
    const val FULL_EVERY_MS = 10 * 60_000L
    const val MAX_FAILS = 3
    const val PAUSE_AFTER_FAIL_MS = 10 * 60_000L
    private const val TIMEOUT_MS = 2_500
    private const val FULL_TIMEOUT_MS = 8_000

    const val MAX_BYTES = 1_500_000L
    const val KEEP_BYTES = 1_000_000

    /** Quanto do fim do arquivo vai no registro enviado. */
    const val SHARE_BYTES = 600_000

    private const val KEY_CATALOG = "v87_acc_catalogo_versao"
    private const val KEY_BAD = "v87_acc_partes_ruins"

    @Volatile private var thread: Thread? = null
    @Volatile private var session: AccSessao? = null
    @Volatile private var pauseUntil = 0L
    private val fileLock = Any()

    /** A captura está rodando agora. */
    val running: Boolean get() = thread != null

    /** O vigia do carro (a cada 5 s): com o carro ligado e andando, começa a captura, se ainda não estiver rodando. */
    fun onCar(app: Context, cfg: Config, s: CarState) {
        if (!cfg.carEnabled || !cfg.accCapture) return
        if (s.on != true || (s.speed ?: 0.0) < START_KMH) return
        val now = SystemClock.elapsedRealtime()
        if (now < pauseUntil) return
        synchronized(this) {
            if (thread != null) return
            thread = Thread({ loop(app.applicationContext) }, "captura-acc").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun loop(app: Context) {
        val ses = AccSessao()
        session = ses
        val started = SystemClock.elapsedRealtime()
        var fullDue = started + FIRST_FULL_AFTER_MS
        var fullIndex = 0
        var fails = 0
        var parkedSince = 0L
        var why = "?"
        var failed = false
        val version = versionName(app)
        write(app, listOf(ses.begin(Registro.clockText("dd/MM HH:mm:ss"), version)))
        Registro.i("acc", "captura do ACC começou (carro andando)")
        try {
            while (true) {
                val cfg = Config(app)
                if (!cfg.carEnabled || !cfg.accCapture) {
                    why = "desligada em Configurações"
                    break
                }
                // esperando um sinal de luz alta como "sim": a luz é lida várias vezes por segundo na mesma fila do carro
                if (FlashYes.active) {
                    Thread.sleep(500L)
                    continue
                }
                val t0 = SystemClock.elapsedRealtime()
                val cmd = (listOf("acc") + ses.watch).joinToString(" ")
                var problem = ""
                val r = try {
                    CarLink.request(app, cmd, TIMEOUT_MS)
                } catch (e: Exception) {
                    problem = e.message ?: e.javaClass.simpleName
                    null
                }
                if (r == null || !r.optBoolean("ok")) {
                    if (r != null) problem = r.optString("problema").ifBlank { r.optString("erro") }
                    if (++fails >= MAX_FAILS) {
                        why = "o carro não respondeu $fails vezes seguidas ($problem)"
                        failed = true
                        break
                    }
                    Thread.sleep(3_000L)
                    continue
                }
                fails = 0
                val st = CarState(r)
                if (st.on == false) {
                    why = "carro desligado"
                    break
                }
                if (st.gear == "P" && (st.speed ?: 0.0) < 1.0) {
                    if (parkedSince == 0L) parkedSince = t0
                    else if (t0 - parkedSince >= PARKED_STOP_MS) {
                        why = "parado em P"
                        break
                    }
                } else {
                    parkedSince = 0L
                }
                write(app, ses.onReading(Registro.clockText(), st.speed, st.gear, values(r), r.optLong("ms_carro", -1L)))
                val now = SystemClock.elapsedRealtime()
                if (now >= fullDue) {
                    // uma parte por volta, para não segurar a fila do carro (o painel da tela também passa por ela)
                    if (fullIndex == 0 && catalogDue(app, version)) saveCatalog(app, version)
                    val devs = AccLeitor.FULL_DEVICES.filter { it !in badParts(app) }
                    if (fullIndex < devs.size) {
                        val dev = devs[fullIndex++]
                        val rf = try { CarLink.request(app, "acc_tudo $dev", FULL_TIMEOUT_MS) } catch (e: Exception) { null }
                        when {
                            rf?.optBoolean("ok") == true -> write(app, ses.onFull(Registro.clockText(), dev, values(rf)))
                            rf == null || rf.optString("erro") == "demorou" -> {
                                markBad(app, dev)
                                write(app, listOf("${Registro.clockText()} | $dev: o carro não respondeu à leitura completa; ela fica de fora nesta versão"))
                                Registro.w("acc", "a leitura completa de $dev não voltou; fica de fora nesta versão")
                            }
                            else -> { }
                        }
                    }
                    if (fullIndex >= devs.size) {
                        fullIndex = 0
                        fullDue = now + FULL_EVERY_MS
                    }
                }
                val took = SystemClock.elapsedRealtime() - t0
                val period = if (ses.heavy(HEAVY_CAR_MS)) HEAVY_PERIOD_MS else PERIOD_MS
                Thread.sleep((period - took).coerceIn(200L, period))
            }
        } catch (e: InterruptedException) {
            why = "interrompida"
        } catch (e: Throwable) {
            why = "erro: ${e.javaClass.simpleName}"
            Registro.e("acc", "a captura do ACC parou", e)
        } finally {
            if (failed) pauseUntil = SystemClock.elapsedRealtime() + PAUSE_AFTER_FAIL_MS
            try { write(app, listOf(ses.end(Registro.clockText("dd/MM HH:mm:ss"), why))) } catch (e: Throwable) { }
            Registro.i("acc", ses.summary(why))
            session = null
            synchronized(this) { thread = null }
        }
    }

    /**
     * "Marca carro na frente", "Jarvis, marca: troquei de faixa": com a captura rodando, uma linha no arquivo com a hora
     * e a velocidade, sem passar pelo Claude. Devolve a resposta, ou null (não é marca, ou a captura não está rodando:
     * aí a fala segue o caminho de sempre).
     */
    fun mark(app: Context, text: String): String? {
        val ses = session ?: return null
        val what = markText(text) ?: return null
        write(app, listOf(ses.mark(Registro.clockText(), what)))
        Registro.i("acc", "marca na captura do ACC")
        return "Marcado."
    }

    /** O texto da marca ("marca carro na frente" -> "carro na frente"), ou null se a fala não começa com "marca". */
    internal fun markText(text: String): String? {
        val m = MARK.find(text.trim()) ?: return null
        return m.groupValues[1].trim().trimStart(':', ',', '-', '.').trim().ifBlank { "(sem texto)" }
    }

    /** "marca", "marcar" ou "marque" no começo (depois de um "Jarvis" opcional), como palavra inteira: "marcação" não vale. */
    private val MARK = Regex("(?i)^(?:j[aá]rvis[,.!]?\\s+)?(?:marca|marcar|marque)(?=$|[\\s,:.!])[,:.!]?\\s*(.*)$")

    private fun values(r: JSONObject): Map<String, String> {
        val o = r.optJSONObject("valores") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (k in o.keys()) out[k] = o.optString(k)
        return out
    }

    private fun write(app: Context, lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(fileLock) {
            try {
                val f = File(app.filesDir, FILE)
                if (f.length() > MAX_BYTES) {
                    val keep = Registro.tailOf(f, KEEP_BYTES)
                    f.writeText("(começo cortado: o arquivo passou de ${MAX_BYTES / 1000} KB)\n$keep")
                }
                f.appendText(lines.joinToString("\n", postfix = "\n"))
            } catch (e: Throwable) { }
        }
    }

    /** O fim do arquivo da captura (para o registro enviado), ou null se não há captura. */
    fun shareText(app: Context): String? = synchronized(fileLock) {
        val f = File(app.filesDir, FILE)
        if (!f.exists() || f.length() == 0L) null else try { Registro.tailOf(f, SHARE_BYTES) } catch (e: Throwable) { null }
    }

    /** O catálogo da central (uma vez por versão), ou null. */
    fun catalogText(app: Context): String? {
        val f = File(app.filesDir, CATALOG_FILE)
        return if (f.exists()) try { f.readText() } catch (e: Throwable) { null } else null
    }

    private fun catalogDue(app: Context, version: String): Boolean = try {
        Config.prefsOf(app).getString(KEY_CATALOG, "") != version
    } catch (e: Exception) {
        false
    }

    private fun saveCatalog(app: Context, version: String) {
        val r = try { CarLink.request(app, "acc_catalogo", FULL_TIMEOUT_MS) } catch (e: Exception) { null }
        // não volta a tentar nesta versão, mesmo se falhar: o diagnóstico do carro também traz o catálogo
        try { Config.prefsOf(app).edit().putString(KEY_CATALOG, version).apply() } catch (e: Exception) { }
        if (r == null || !r.optBoolean("ok")) {
            Registro.w("acc", "o catálogo do ACC não veio (${r?.optString("problema") ?: "sem resposta"})")
            return
        }
        val text = r.optString("texto")
        try {
            File(app.filesDir, CATALOG_FILE).writeText("Feito em ${Registro.clockText("dd/MM HH:mm:ss")} (versão $version)\n$text")
        } catch (e: Throwable) { }
        Registro.i("acc", "catálogo do ACC guardado (${text.lines().size} linhas); vai no fim do registro enviado")
    }

    private fun badParts(app: Context): Set<String> = try {
        val saved = Config.prefsOf(app).getString(KEY_BAD, "").orEmpty()
        val (ver, list) = saved.substringBefore('|', "") to saved.substringAfter('|', "")
        if (ver != versionName(app)) emptySet() else list.split(',').filter { it.isNotBlank() }.toSet()
    } catch (e: Exception) {
        emptySet()
    }

    private fun markBad(app: Context, dev: String) {
        try {
            val now = badParts(app) + dev
            Config.prefsOf(app).edit().putString(KEY_BAD, versionName(app) + "|" + now.joinToString(",")).apply()
        } catch (e: Exception) { }
    }

    private fun versionName(app: Context): String = try {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}

/**
 * Uma volta da captura do ACC (do carro começar a andar até parar em P ou desligar): os últimos valores e as linhas do
 * arquivo. Sem Android: os testes usam direto.
 *
 * Formato: "12:31:06.2 87 km/h D | instrument.get2in1AccDistance: 0 -> 3; adas.getLKSMode: 1 -> 2". Na primeira leitura,
 * todos os valores, por parte do carro. Um valor que aparece depois (os sensores de estacionamento abaixo de 20 km/h,
 * um método que passou a ser lido) vem como "= valor (novo)".
 */
internal class AccSessao {
    private val last = HashMap<String, String>()
    private val full = HashMap<String, Map<String, String>>()

    /** Lidos a cada segundo porque mudaram numa leitura completa (vão no pedido "acc"). */
    val watch = LinkedHashSet<String>()

    var readings = 0
        private set
    var changeLines = 0
        private set
    var marks = 0
        private set
    private var msSum = 0L
    private var msCount = 0
    private val recentMs = ArrayDeque<Long>()
    private var lastSpeed: Double? = null
    private var lastGear: String? = null

    fun begin(time: String, version: String): String = "== $time começo da captura do ACC (versão $version) =="

    fun onReading(time: String, speed: Double?, gear: String?, values: Map<String, String>, carMs: Long): List<String> {
        readings++
        lastSpeed = speed
        lastGear = gear
        if (carMs >= 0) {
            msSum += carMs
            msCount++
            recentMs.addLast(carMs)
            while (recentMs.size > 10) recentMs.removeFirst()
        }
        if (values.isEmpty()) return emptyList()
        if (last.isEmpty()) {
            last.putAll(values)
            return listOf(head(time, speed, gear) + "valores no começo (${values.size}):") + group(values)
        }
        // v88: a cada [WINDOW] leituras recomeça a conta de mudanças de cada valor
        if (++windowReadings > WINDOW) {
            windowReadings = 1
            changeCount.clear()
        }
        val changed = ArrayList<String>()
        val quieted = ArrayList<String>()
        for ((k, v) in values) {
            val before = last[k]
            last[k] = v
            if (before == null) {
                changed += "$k = $v (novo)"
                continue
            }
            if (before == v || k in muted) continue
            // muda quase a cada segundo (acelerômetro, pedal no manual): para de ir aqui, vai só nas leituras completas
            val n = (changeCount[k] ?: 0) + 1
            changeCount[k] = n
            if (n >= MUTE_CHANGES) {
                muted += k
                quieted += k
            }
            changed += "$k: $before -> $v"
        }
        if (changed.isEmpty()) return emptyList()
        changeLines++
        val out = wrap(head(time, speed, gear), changed)
        return if (quieted.isEmpty()) out
        else out + "$time | mudam o tempo todo, deixam de ir a cada segundo: ${quieted.joinToString(", ")}"
    }

    /** Valores que mudam o tempo todo e deixaram de ir a cada segundo (v88). */
    val muted = LinkedHashSet<String>()
    private val changeCount = HashMap<String, Int>()
    private var windowReadings = 0

    /**
     * Uma leitura completa de uma parte do carro: na primeira, todos os valores; depois, o que mudou desde a anterior. O
     * que mudou e ainda não é lido a cada segundo passa a ser (até [MAX_WATCH]), menos contadores e relógios ([NO_WATCH]).
     */
    fun onFull(time: String, dev: String, values: Map<String, String>): List<String> {
        val before = full[dev]
        full[dev] = values
        if (before == null) return listOf("$time | leitura completa de $dev (${values.size}):") + group(values)
        val changed = values.filter { (k, v) -> before[k] != null && before[k] != v }
        if (changed.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        out += wrap("$time completa | ", changed.map { (k, v) -> "$k: ${before[k]} -> $v" })
        val room = (MAX_WATCH - watch.size).coerceAtLeast(0)
        val added = changed.keys.filter { it !in last && it !in watch && !NO_WATCH.containsMatchIn(it.substringAfter('.')) }.take(room)
        if (added.isNotEmpty()) {
            watch.addAll(added)
            out += "$time | passam a ser lidos a cada segundo: ${added.joinToString(", ")}"
        }
        return out
    }

    fun mark(time: String, what: String): String {
        marks++
        return head(time, lastSpeed, lastGear) + "MARCA: \"${what.take(200)}\""
    }

    /** As leituras estão pesando no carro (média das últimas 10 acima de [limitMs])? */
    fun heavy(limitMs: Long): Boolean = recentMs.size >= 5 && recentMs.average() > limitMs

    fun end(time: String, why: String): String =
        "== $time fim da captura ($why): $readings leituras, $changeLines com mudança, $marks marcas, média de ${avgMs()} ms no carro =="

    fun summary(why: String): String =
        "captura do ACC parou ($why): $readings leituras, $changeLines com mudança, $marks marcas, ${last.size} valores, " +
            "média de ${avgMs()} ms no carro" + (if (watch.isNotEmpty()) ", ${watch.size} lidos a mais" else "") +
            if (muted.isNotEmpty()) ", ${muted.size} calados" else ""

    private fun avgMs(): Long = if (msCount == 0) -1L else msSum / msCount

    private fun head(time: String, speed: Double?, gear: String?): String =
        "$time ${speed?.roundToInt()?.toString() ?: "?"} km/h ${gear ?: "?"} | "

    /** Os valores por parte do carro, uma linha (ou mais, se for comprida) para cada. */
    private fun group(values: Map<String, String>): List<String> =
        values.entries.groupBy({ it.key.substringBefore('.') }, { it.key.substringAfter('.') + "=" + it.value })
            .flatMap { (dev, items) -> wrap("  $dev: ", items, " ") }

    /** [items] depois de [prefix], separados por "; " (ou [sep]), quebrando a linha antes de [MAX_LINE] letras. */
    private fun wrap(prefix: String, items: List<String>, sep: String = "; "): List<String> {
        val lines = ArrayList<String>()
        val sb = StringBuilder(prefix)
        var empty = true
        for (item in items) {
            if (!empty && sb.length + sep.length + item.length > MAX_LINE) {
                lines += sb.toString()
                sb.setLength(0)
                sb.append(prefix)
                empty = true
            }
            if (!empty) sb.append(sep)
            sb.append(item)
            empty = false
        }
        if (!empty) lines += sb.toString()
        return lines
    }

    companion object {
        const val MAX_WATCH = 30
        private const val MAX_LINE = 900

        /** v88: um valor que mudou tantas vezes em [WINDOW] leituras deixa de ir a cada segundo. */
        const val MUTE_CHANGES = 40
        const val WINDOW = 60

        /** Contadores, relógios, médias e cargas: mudam sozinhos e não dizem nada do ACC. */
        internal val NO_WATCH = Regex(
            "Journey|Mileage|Time|Hour|Minute|Second|Average|Consum|Percent|Charg|Energ|Ener[yg]|Fuel|Battery|Power|Temp|" +
                "Brightness|Backlight|Countdown|Appointment|Odometer|Total|AxValue|Slope|CurrentSpeed|Gateway|Humidity|LightIntensity",
        )
    }
}
