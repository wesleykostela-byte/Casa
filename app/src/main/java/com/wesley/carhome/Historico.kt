package com.wesley.carhome

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Grava e lê os históricos (v72) no aparelho, sem travar quem chama: arquivo temporário e troca de nome. */
internal object Guardar {
    @Volatile var dir: File? = null

    fun init(ctx: Context) {
        dir = try { ctx.applicationContext.filesDir } catch (e: Throwable) { dir }
    }

    fun write(name: String, text: String) {
        val d = dir ?: return
        try {
            val tmp = File(d, "$name.tmp")
            tmp.writeText(text)
            tmp.renameTo(File(d, name))
        } catch (e: Exception) { }
    }

    fun read(name: String): String? {
        val d = dir ?: return null
        return try { File(d, name).takeIf { it.exists() }?.readText() } catch (e: Exception) { null }
    }
}

/**
 * A última hora do carro (aba Última hora, v72): uma amostra a cada 10 s com o carro ligado (velocidade, motor a
 * combustão, modo EV, bateria e tanque), pelo vigia do carro. Um buraco entre amostras com o carro ligado é leitura
 * parada (em 12/12 a velocidade ficou presa em 84 km/h): o gráfico mostra onde foi. Fica guardada no aparelho.
 */
object UltimaHora {
    const val STEP_MS = 10_000L
    const val SPAN_MS = 60 * 60_000L
    /** Sem amostra por mais que isto, com o carro ligado: leitura parada. */
    const val GAP_MS = 25_000L
    private const val FILE = "ultima-hora.json"

    /**
     * [off] = o carro desligou aqui (o que vem depois é outra partida, não leitura parada).
     * [fresh] = a primeira amostra depois de o app abrir (v73): o buraco antes dela é o app fechado (ao destravar o
     * volante na partida, ele fecha e reabre em uns 10 s), não a leitura do carro parada.
     */
    class Sample(
        val at: Long,
        val speed: Double?,
        val engine: Boolean?,
        val ev: Boolean?,
        val battery: Double?,
        val fuel: Int?,
        val off: Boolean = false,
        val fresh: Boolean = false,
    )

    private val lock = Any()
    private val samples = ArrayList<Sample>()
    private var loaded = false
    private var savedAt = 0L
    /** Já gravou uma amostra desde que o app abriu? */
    private var sampledThisRun = false

    fun onReading(ctx: Context, s: CarState, now: Long = System.currentTimeMillis(), battery: Double? = null, fuel: Int? = null) {
        Guardar.init(ctx)
        val on = s.on ?: return
        synchronized(lock) {
            ensureLoaded()
            // relógio que voltou (o da central já voltou uma hora sozinho): começa de novo
            if (samples.isNotEmpty() && samples.last().at > now + 60_000L) samples.clear()
            val last = samples.lastOrNull()
            if (!on) {
                if (last != null && !last.off) {
                    samples += Sample(now, null, null, null, null, null, off = true)
                    save(now, force = true)
                }
                return
            }
            if (last != null && !last.off && now - last.at < STEP_MS - 500) return
            samples += Sample(now, s.speed, s.engineOn, s.evMode, battery ?: s.battery, fuel ?: s.fuel, fresh = !sampledThisRun)
            sampledThisRun = true
            while (samples.isNotEmpty() && samples.first().at < now - SPAN_MS - 5 * 60_000L) samples.removeAt(0)
            save(now, force = false)
        }
    }

    /** As amostras da última hora (cópia). */
    fun snapshot(ctx: Context? = null, now: Long = System.currentTimeMillis()): List<Sample> = synchronized(lock) {
        if (ctx != null) Guardar.init(ctx)
        ensureLoaded()
        samples.filter { it.at >= now - SPAN_MS - STEP_MS && it.at <= now + 60_000L }
    }

    /** O resumo do lado do gráfico. */
    class Summary(
        val engineMs: Long,
        val engineKnown: Boolean,
        val evKm: Double,
        val totalKm: Double,
        val stops: Int,
        val stopMs: Long,
        /** Trechos de leitura parada (início, fim), com o app aberto. */
        val gaps: List<Pair<Long, Long>>,
        /** Trechos sem leitura porque o app estava fechado (início, fim): não são leitura parada. */
        val restarts: List<Pair<Long, Long>> = emptyList(),
    )

    fun summary(list: List<Sample>): Summary {
        var engineMs = 0L
        var engineKnown = false
        var evKm = 0.0
        var totalKm = 0.0
        var stops = 0
        var stopMs = 0L
        val gaps = ArrayList<Pair<Long, Long>>()
        val restarts = ArrayList<Pair<Long, Long>>()
        var stoppedSince: Long? = null
        fun endStop(at: Long) {
            val since = stoppedSince ?: return
            if (at - since >= 60_000L) {
                stops++
                stopMs += at - since
            }
            stoppedSince = null
        }
        for (i in list.indices) {
            val s = list[i]
            val p = list.getOrNull(i - 1)
            if (p != null && !p.off) {
                val dt = s.at - p.at
                if (dt > GAP_MS && !s.off) { if (s.fresh) restarts += p.at to s.at else gaps += p.at to s.at }
                if (dt in 1..GAP_MS) {
                    p.engine?.let { e ->
                        engineKnown = true
                        if (e) engineMs += dt
                    }
                    val v1 = p.speed
                    val v2 = s.speed ?: v1
                    if (v1 != null && v2 != null) {
                        val km = (v1 + v2) / 2.0 * dt / 3_600_000.0
                        totalKm += km
                        if (p.ev == true) evKm += km
                    }
                }
            }
            // parada: carro desligado ou parado (até 2 km/h) por pelo menos 1 minuto
            val stopped = s.off || (s.speed ?: 99.0) <= 2.0
            if (stopped) { if (stoppedSince == null) stoppedSince = s.at } else endStop(s.at)
        }
        list.lastOrNull()?.let { if (!it.off) endStop(it.at) }
        return Summary(engineMs, engineKnown, evKm, totalKm, stops, stopMs, gaps, restarts)
    }

    private fun ensureLoaded() {
        if (loaded) return
        val text = Guardar.read(FILE) ?: run { loaded = Guardar.dir != null; return }
        loaded = true
        try {
            val a = JSONArray(text)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                fun dbl(k: String): Double? = if (o.has(k) && !o.isNull(k)) o.optDouble(k).takeIf { !it.isNaN() } else null
                fun bool(k: String): Boolean? = if (o.has(k) && !o.isNull(k)) o.optBoolean(k) else null
                samples += Sample(
                    o.getLong("t"), dbl("v"), bool("m"), bool("ev"), dbl("b"),
                    if (o.has("f") && !o.isNull("f")) o.optInt("f") else null, o.optBoolean("off"), o.optBoolean("novo"),
                )
            }
        } catch (e: Exception) { samples.clear() }
    }

    private fun save(now: Long, force: Boolean) {
        if (!force && now - savedAt in 0 until 60_000L) return
        savedAt = now
        val a = JSONArray()
        for (s in samples) {
            a.put(
                JSONObject().put("t", s.at).putOpt("v", s.speed).putOpt("m", s.engine).putOpt("ev", s.ev)
                    .putOpt("b", s.battery).putOpt("f", s.fuel).apply {
                        if (s.off) put("off", true)
                        if (s.fresh) put("novo", true)
                    },
            )
        }
        Guardar.write(FILE, a.toString())
    }

    /** Para os testes: esquece a memória (como o app reaberto). */
    internal fun forgetMemory() = synchronized(lock) {
        samples.clear()
        loaded = false
        savedAt = 0L
        sampledThisRun = false
    }

    /** Para os testes: como o app fechado e aberto de novo (a próxima amostra é a primeira desta abertura). */
    internal fun newRun() = synchronized(lock) { sampledThisRun = false }

    /** Para os testes: grava já. */
    internal fun flush(now: Long = System.currentTimeMillis()) = synchronized(lock) { save(now, force = true) }
}

/**
 * Os pneus nos últimos 14 dias (aba Pneus, v72): uma leitura a cada 2 horas com o carro ligado. Pela tendência dos
 * últimos 7 dias, avisa um pneu que perde pressão devagar (vazamento lento), antes do alerta do carro.
 */
object PneusLog {
    const val EVERY_MS = 2 * 60 * 60_000L
    const val KEEP_MS = 14 * 24 * 60 * 60_000L
    const val TREND_MS = 7 * 24 * 60 * 60_000L
    private const val DAY = 24 * 60 * 60_000.0
    private const val FILE = "pneus-historico.json"

    /** Pressões em kPa (como o carro manda), na ordem dianteiro esq., dianteiro dir., traseiro esq., traseiro dir. */
    class Sample(val at: Long, val kpa: List<Int?>)

    private val lock = Any()
    private val samples = ArrayList<Sample>()
    private var loaded = false

    fun onReading(ctx: Context, s: CarState, now: Long = System.currentTimeMillis()) {
        Guardar.init(ctx)
        if (s.tyres.all { it == null }) return
        synchronized(lock) {
            ensureLoaded()
            val last = samples.lastOrNull()
            if (last != null && now - last.at in 0 until EVERY_MS) return
            if (last != null && last.at > now + 60_000L) samples.clear()
            val cur = List(4) { s.tyres.getOrNull(it) }
            // v106 (auditoria): calibrou ou esvaziou um pneu: a conta do vazamento lento recomeça (senão a queda feita à mão
            // num pneu virava "perdendo pressão aos poucos" por até uma semana)
            if (last != null && calibrated(last.kpa, cur)) {
                samples.clear()
                Registro.i("pneus", "um pneu mudou 1,5 psi ou mais em relação aos outros de uma leitura para a outra (calibragem): a conta do vazamento lento recomeça")
            }
            samples += Sample(now, cur)
            while (samples.isNotEmpty() && samples.first().at < now - KEEP_MS) samples.removeAt(0)
            save()
        }
    }

    /**
     * v106: calibrou (ou esvaziou) um pneu entre duas leituras? A diferença dele para a média dos outros mudou 1,5 psi
     * (10,3 kPa) ou mais. O pneu esquentando sobe nos quatro juntos e não conta; um vazamento lento leva dias.
     */
    internal fun calibrated(a: List<Int?>, b: List<Int?>): Boolean = (0 until 4).any { i ->
        val ra = relTo(a, i)
        val rb = relTo(b, i)
        ra != null && rb != null && kotlin.math.abs(rb - ra) >= 10.3
    }

    private fun relTo(k: List<Int?>, i: Int): Double? {
        val own = k.getOrNull(i) ?: return null
        val others = (0 until 4).filter { it != i }.mapNotNull { k.getOrNull(it) }
        return if (others.size < 2) null else own - others.average()
    }

    fun snapshot(ctx: Context? = null): List<Sample> = synchronized(lock) {
        if (ctx != null) Guardar.init(ctx)
        ensureLoaded()
        ArrayList(samples)
    }

    /** A tendência de um pneu: psi por dia, em quantos dias e quanto mudou (do primeiro ao último ponto da reta). */
    class Trend(val perDay: Double, val days: Double, val change: Double) {
        /** Perdendo pressão devagar: pelo menos 0,4 psi por dia e 1,5 psi no total. */
        val leaking: Boolean get() = perDay <= -0.4 && change <= -1.5
        val stable: Boolean get() = abs(perDay) < 0.2
    }

    /**
     * Uma linha para o resumo da semana (v78): "Pneus: tudo certo" ou "Pneus: dianteiro direito perdendo 0,6 psi por
     * dia". Null = sem leituras dos pneus.
     */
    fun weekLine(ctx: Context, now: Long = System.currentTimeMillis()): String? {
        val list = snapshot(ctx)
        if (list.isEmpty()) return null
        val leaks = (0 until 4).mapNotNull { i ->
            trend(list, i, now)?.takeIf { it.leaking }?.let { "${CarState.TYRE[i]} perdendo ${CarState.dec(-it.perDay)} psi por dia" }
        }
        return if (leaks.isEmpty()) "Pneus: tudo certo na semana" else "Pneus: " + CarState.joinPt(leaks)
    }

    /** A tendência do pneu [i] nos últimos 7 dias; null = poucos dados (menos de 6 leituras ou de 2 dias). */
    fun trend(list: List<Sample>, i: Int, now: Long = System.currentTimeMillis()): Trend? =
        fit(list.filter { it.at >= now - TREND_MS }.mapNotNull { s -> s.kpa.getOrNull(i)?.let { s.at to it * 0.145038 } })

    /**
     * v100: a diferença do pneu [i] para a média dos outros (em psi), ao longo dos 7 dias. O frio da manhã e o sol mexem
     * nos quatro juntos; um vazamento, só num. null = poucos dados.
     */
    fun relTrend(list: List<Sample>, i: Int, now: Long = System.currentTimeMillis()): Trend? =
        fit(list.filter { it.at >= now - TREND_MS }.mapNotNull { s ->
            val me = s.kpa.getOrNull(i) ?: return@mapNotNull null
            val others = (0 until 4).filter { it != i }.mapNotNull { s.kpa.getOrNull(it) }
            if (others.size < 2) null else s.at to (me - others.average()) * 0.145038
        })

    /**
     * v100: os pneus perdendo pressão aos poucos de verdade: caindo sozinhos ([Trend.leaking]) e também em relação aos
     * outros (pelo menos 0,3 psi por dia e 1,2 psi no total), para o tempo frio não virar alarme. Índices 0 a 3.
     */
    fun slowLeaks(list: List<Sample>, now: Long = System.currentTimeMillis()): List<Pair<Int, Trend>> =
        (0 until 4).mapNotNull { i ->
            val own = trend(list, i, now)?.takeIf { it.leaking } ?: return@mapNotNull null
            val rel = relTrend(list, i, now) ?: return@mapNotNull null
            if (rel.perDay <= -0.3 && rel.change <= -1.2) i to own else null
        }

    /**
     * v100: o aviso falado do pneu perdendo pressão aos poucos ("Atenção: o pneu traseiro direito está perdendo pressão aos
     * poucos: caiu uns 2 psi em 4 dias, e os outros não. Vale calibrar e ver se tem um prego."); null = nenhum.
     */
    fun leakWarning(list: List<Sample>, now: Long = System.currentTimeMillis()): String? {
        val leaks = slowLeaks(list, now)
        if (leaks.isEmpty()) return null
        val names = leaks.map { (i, _) -> CarState.TYRE[i] }
        val worst = leaks.minByOrNull { it.second.change }!!.second
        val drop = kotlin.math.round(-worst.change).toInt().coerceAtLeast(1)
        val days = kotlin.math.round(worst.days).toInt().coerceAtLeast(2)
        return if (leaks.size == 1) {
            "Atenção: o pneu ${names[0]} está perdendo pressão aos poucos: caiu uns $drop psi em $days dias, e os outros não. " +
                "Vale calibrar e ver se tem um prego."
        } else {
            "Atenção: os pneus ${CarState.joinPt(names)} estão perdendo pressão aos poucos, até uns $drop psi em $days dias. " +
                "Vale calibrar e ver se tem um prego."
        }
    }

    /** A reta pelos pontos (instante, psi): psi por dia e quanto mudou; null = menos de 6 pontos ou de 2 dias. */
    private fun fit(pts: List<Pair<Long, Double>>): Trend? {
        if (pts.size < 6) return null
        val days = (pts.last().first - pts.first().first) / DAY
        if (days < 2.0) return null
        val xs = pts.map { (it.first - pts.first().first) / DAY }
        val ys = pts.map { it.second }
        val mx = xs.average()
        val my = ys.average()
        var num = 0.0
        var den = 0.0
        for (k in xs.indices) {
            num += (xs[k] - mx) * (ys[k] - my)
            den += (xs[k] - mx) * (xs[k] - mx)
        }
        if (den <= 0.0) return null
        val slope = num / den
        return Trend(slope, days, slope * days)
    }

    private fun ensureLoaded() {
        if (loaded) return
        val text = Guardar.read(FILE) ?: run { loaded = Guardar.dir != null; return }
        loaded = true
        try {
            val a = JSONArray(text)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val p = o.getJSONArray("p")
                samples += Sample(o.getLong("t"), List(4) { k -> if (p.isNull(k)) null else p.optInt(k) })
            }
        } catch (e: Exception) { samples.clear() }
    }

    private fun save() {
        val a = JSONArray()
        for (s in samples) a.put(JSONObject().put("t", s.at).put("p", JSONArray().apply { s.kpa.forEach { put(it ?: JSONObject.NULL) } }))
        Guardar.write(FILE, a.toString())
    }

    internal fun forgetMemory() = synchronized(lock) {
        samples.clear()
        loaded = false
    }
}

/**
 * O histórico do portão (aba Portão, v72): as últimas 60 vezes em que o Jarvis abriu, fechou, recusou ou marcou à mão,
 * de onde veio o pedido (voz, tela, pergunta ao chegar...) e o que o sensor de fechado disse depois.
 */
object PortaoLog {
    const val MAX = 60
    private const val FILE = "portao-historico.json"

    /** [tone]: 0 = neutro, 1 = confirmado, 2 = atenção (sem confirmação, recusado). */
    class Entry(val at: Long, val what: String, val origin: String, val result: String, val tone: Int)

    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private var loaded = false

    @Volatile var listener: (() -> Unit)? = null

    fun init(ctx: Context) = Guardar.init(ctx)

    /** Um comando mandado ao portão. Devolve a hora (para [result] depois). */
    fun command(close: Boolean, origin: String, now: Long = System.currentTimeMillis()): Long {
        add(Entry(now, if (close) "Fechar" else "Abrir", origin, "mandado ao portão", 0))
        return now
    }

    /** O que o sensor disse depois do comando de [at]. [ok] true = confirmou, false = não confirmou, null = neutro. */
    fun result(at: Long, text: String, ok: Boolean?) {
        synchronized(lock) {
            ensureLoaded()
            val i = entries.indexOfLast { it.at == at }
            if (i < 0) return
            val e = entries[i]
            entries[i] = Entry(e.at, e.what, e.origin, text, when (ok) { true -> 1; false -> 2; null -> 0 })
            save()
        }
        listener?.invoke()
    }

    /** Pedido que o Jarvis não mandou (já estava fechado, longe de casa...). */
    fun refused(close: Boolean, origin: String, why: String, now: Long = System.currentTimeMillis()) =
        add(Entry(now, if (close) "Fechar" else "Abrir", origin, "não acionei: $why", 2))

    /** Toque na tela marcando à mão (sem acionar o portão). */
    fun manual(closed: Boolean, now: Long = System.currentTimeMillis()) =
        add(Entry(now, if (closed) "Marcado fechado" else "Marcado aberto", "toque na tela", "só a tela mudou; o portão não foi acionado", 0))

    fun snapshot(ctx: Context? = null): List<Entry> = synchronized(lock) {
        if (ctx != null) Guardar.init(ctx)
        ensureLoaded()
        ArrayList(entries)
    }

    private fun add(e: Entry) {
        synchronized(lock) {
            ensureLoaded()
            entries += e
            while (entries.size > MAX) entries.removeAt(0)
            save()
        }
        listener?.invoke()
    }

    private fun ensureLoaded() {
        if (loaded) return
        val text = Guardar.read(FILE) ?: run { loaded = Guardar.dir != null; return }
        loaded = true
        try {
            val a = JSONArray(text)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                entries += Entry(o.getLong("t"), o.optString("o"), o.optString("de"), o.optString("r"), o.optInt("tom"))
            }
        } catch (e: Exception) { entries.clear() }
    }

    private fun save() {
        val a = JSONArray()
        for (e in entries) a.put(JSONObject().put("t", e.at).put("o", e.what).put("de", e.origin).put("r", e.result).put("tom", e.tone))
        Guardar.write(FILE, a.toString())
    }

    internal fun forgetMemory() = synchronized(lock) {
        entries.clear()
        loaded = false
    }

    internal fun clearAll() = synchronized(lock) {
        entries.clear()
        loaded = true
        save()
    }
}
