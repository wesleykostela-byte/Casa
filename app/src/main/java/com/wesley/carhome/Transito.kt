package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * v95 (15/12): a avenida à frente e o trânsito dela para o mapa da aba Estrada (o "mapa A" que o Wesley escolheu, ideia
 * de um amigo dele). Sem rota: o trecho em que o carro está e os seguintes, no sentido em que ele anda, até uns 1,5 km,
 * pelo TomTom (Flow Segment Data). Cada trecho vem com o desenho da via e a velocidade de agora e a de via livre: verde,
 * laranja ou vermelho do lado do carro. A curva vem do desenho da via.
 *
 * A chave fica só no aparelho ([Config.tomtomKey]) e nunca vai para o registro: a consulta é anotada sem a URL (que tem a
 * chave e a posição). Só consulta com o mapa aparecendo e o carro andando: uma vez por minuto, ou antes se o carro sair
 * da via conhecida ou chegar perto do fim dela; até 4 consultas por vez; para em 2.000 por dia (o grátis dá 2.500).
 */
object Transito {
    private const val TAG = "mapa"

    /** Até onde a via à frente é montada (metros): na estrada 1,5 km; na cidade (abaixo de 60 km/h) 800 m bastam. */
    const val ALCANCE_M = 1_500.0
    const val ALCANCE_CIDADE_M = 800.0
    private const val MAX_CONSULTAS = 4
    /** De quanto em quanto tempo o trânsito é consultado de novo: andando, 1 minuto; parado, 3. */
    private const val CADA_MS = 60_000L
    private const val CADA_PARADO_MS = 180_000L
    /** Mais velho que isso (sem internet), o desenho da via fica, mas sem as cores do trânsito. */
    private const val VELHO_MS = 5 * 60_000L
    private const val LIMITE_DIA = 2_000
    /**
     * O zoom da consulta. Pelo TomTom, as vias de menos importância só aparecem nos zooms mais altos, e o zoom alto separa
     * os dois lados da via: com 16, as ruas da cidade entram.
     */
    private const val ZOOM = 16
    /** Mais longe que isso da via conhecida: o carro virou para outra rua. */
    private const val FORA_M = 40.0
    /** Com menos que isso de via à frente, já busca a próxima. */
    private const val POUCO_M = 300.0

    const val SEM_CHAVE = "Cole a chave do TomTom em Configurações para ver a avenida e o trânsito."
    const val CHAVE_RECUSADA = "O TomTom recusou a chave: confira se o Traffic API está nela."
    const val LIMITE = "Acabaram as consultas ao TomTom por hoje: amanhã volta."
    const val BUSCANDO = "Buscando a via à frente..."
    const val PARADO = "Ande um pouco para eu saber o sentido da via."
    const val SEM_INTERNET = "Sem internet agora: o trânsito volta quando a conexão voltar."

    enum class Nivel { LIVRE, LENTO, PARADO, FECHADO }

    /** Um ponto da via, em graus. */
    data class P(val lat: Double, val lon: Double)

    /** Um trecho do TomTom: o desenho no sentido em que o carro anda e o trânsito dele. */
    data class Trecho(val pontos: List<P>, val nivel: Nivel?, val atual: Int?, val livre: Int?)

    /** A via à frente montada numa consulta: os trechos em ordem, a partir de onde o carro estava. */
    data class Frente(val trechos: List<Trecho>, val em: Long)

    /** De que metro a que metro (contando do carro, ao longo da via) e qual nível; null = o TomTom não sabe. */
    data class Marca(val de: Double, val ate: Double, val nivel: Nivel?)

    /** A próxima curva: para que lado e a quantos metros. */
    data class Curva(val direita: Boolean, val emM: Double)

    /**
     * O que a tela desenha: a linha do meio da via no referencial do carro (x para a direita e z para a frente, em
     * metros; o primeiro ponto é o carro), o trânsito ao longo dela e a próxima curva. [status] = um aviso no lugar da via
     * (sem chave, chave recusada...); null = tudo certo.
     */
    class Vista(
        val status: String?,
        val xs: DoubleArray = DoubleArray(0),
        val zs: DoubleArray = DoubleArray(0),
        val marcas: List<Marca> = emptyList(),
        val curva: Curva? = null,
    )

    @Volatile private var frente: Frente? = null
    @Volatile private var buscando = false
    @Volatile private var tentarDepois = 0L
    /** A chave que o TomTom recusou (outra chave colada tenta de novo). */
    @Volatile private var recusada: String? = null
    @Volatile private var aviso: String? = null
    @Volatile private var ultimo: P? = null
    @Volatile private var rumo: Double? = null
    @Volatile private var logado = ""
    /** Consultas seguidas sem via (uma rua que o TomTom não tem): a próxima tentativa demora mais, até 1 minuto. */
    @Volatile private var falhas = 0
    @Volatile private var logadoEm = 0L
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "transito").apply { isDaemon = true } }

    /** O mapa está aparecendo: a aba Estrada aberta, no modo mapa. */
    fun aparecendo(ctx: Context): Boolean =
        KeepAlive.screenVisible && Abas.current == Abas.ESTRADA && Config(ctx).estradaMapa

    /**
     * Uma posição nova (da plaquinha de velocidade, [Limite.onLocation], a cada 1 ou 2 s com a aba Estrada aberta), com o
     * rumo do carro (null parado). Busca a via à frente quando precisa.
     */
    fun onLocation(ctx: Context, lat: Double, lon: Double, heading: Double?, kmh: Double) {
        if (!aparecendo(ctx)) return
        ultimo = P(lat, lon)
        if (heading != null && kmh >= 4.0) rumo = heading
        val key = Config(ctx).tomtomKey
        if (key.isBlank()) return
        if (key == recusada) return
        val h = rumo ?: return
        val now = SystemClock.elapsedRealtime()
        if (buscando || now < tentarDepois) return
        val f = frente
        val car = P(lat, lon)
        val cada = if (kmh >= 4.0) CADA_MS else CADA_PARADO_MS
        val precisa = f == null || now - f.em >= cada || foraDaVia(f, car) || restante(f, car) < POUCO_M
        if (!precisa) return
        if (!podeConsultar(ctx)) {
            aviso = LIMITE
            return
        }
        buscando = true
        val app = ctx.applicationContext
        val alcance = if (kmh >= 60.0) ALCANCE_M else ALCANCE_CIDADE_M
        exec.execute {
            try {
                val nova = montar(car, h, alcance) { p -> consultar(app, key, p) }
                if (nova != null) {
                    frente = nova
                    aviso = null
                    falhas = 0
                    anotar(app, nova)
                } else {
                    // nenhuma via aqui (uma rua que o TomTom não tem, o carro num cruzamento): a via velha sai se o carro
                    // já saiu dela, e a próxima tentativa demora 20 s, 40 s, até 1 minuto
                    frente?.let { if (foraDaVia(it, car)) frente = null }
                    falhas = minOf(falhas + 1, 3)
                    tentarDepois = SystemClock.elapsedRealtime() + 20_000L * falhas
                }
            } catch (e: java.io.IOException) {
                // sem internet (o 4G do carro caiu, um túnel): tenta de novo em meio minuto
                if (aviso != SEM_INTERNET) Registro.w(TAG, "sem internet para o TomTom: ${e.javaClass.simpleName}")
                aviso = SEM_INTERNET
                tentarDepois = SystemClock.elapsedRealtime() + 30_000L
            } catch (e: Exception) {
                Registro.w(TAG, "a consulta ao TomTom falhou: ${e.javaClass.simpleName}")
                tentarDepois = SystemClock.elapsedRealtime() + 30_000L
            } finally {
                buscando = false
            }
        }
    }

    /** O resumo vai para o registro quando muda (ou a cada 5 minutos), com quantas consultas o dia já teve. */
    private fun anotar(ctx: Context, f: Frente) {
        val r = resumo(f)
        val now = SystemClock.elapsedRealtime()
        if (r == logado && now - logadoEm < 5 * 60_000L) return
        logado = r
        logadoEm = now
        Registro.i(TAG, "$r; ${consultasHoje(ctx)} consultas hoje")
    }

    /** A vista para a tela agora (a via conhecida, vista de onde o carro está). */
    fun vista(ctx: Context): Vista {
        val key = Config(ctx).tomtomKey
        if (key.isBlank()) return Vista(SEM_CHAVE)
        if (key == recusada) return Vista(CHAVE_RECUSADA)
        val f = frente
        val p = ultimo
        val h = rumo
        if (f == null || p == null) return Vista(aviso ?: if (h == null) PARADO else BUSCANDO)
        val v = vistaDe(f, p, h ?: rumoInicial(f)) ?: return Vista(aviso ?: BUSCANDO)
        // velho demais (sem internet há minutos): a via fica, sem as cores
        if (SystemClock.elapsedRealtime() - f.em > VELHO_MS) return Vista(null, v.xs, v.zs, v.marcas.map { it.copy(nivel = null) }, v.curva)
        return v
    }

    // ---------- a consulta ----------

    private fun consultar(ctx: Context, key: String, p: P): Trecho? {
        val url = URL(
            String.format(
                Locale.US,
                "https://api.tomtom.com/traffic/services/4/flowSegmentData/absolute/%d/json?key=%s&point=%.6f,%.6f&unit=kmph",
                ZOOM, URLEncoder.encode(key, "UTF-8"), p.lat, p.lon,
            ),
        )
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 8_000
        c.readTimeout = 8_000
        try {
            val code = c.responseCode
            contar(ctx)
            return when (code) {
                200 -> ler(c.inputStream.bufferedReader().use { it.readText() })
                403 -> {
                    recusada = key
                    Registro.w(TAG, "o TomTom recusou a chave (403)")
                    null
                }
                429 -> {
                    aviso = LIMITE
                    tentarDepois = SystemClock.elapsedRealtime() + 10 * 60_000L
                    Registro.w(TAG, "o TomTom pediu para esperar (429)")
                    null
                }
                // 400: nenhuma via perto do ponto (o fim da cidade, uma rua de terra)
                else -> {
                    if (code != 400) Registro.w(TAG, "o TomTom respondeu $code")
                    null
                }
            }
        } finally {
            c.disconnect()
        }
    }

    /** Lê a resposta do TomTom: o desenho do trecho, a velocidade de agora e a de via livre. */
    internal fun ler(json: String): Trecho? {
        val o = JSONObject(json).optJSONObject("flowSegmentData") ?: return null
        val arr = o.optJSONObject("coordinates")?.optJSONArray("coordinate") ?: return null
        val pts = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { P(it.optDouble("latitude"), it.optDouble("longitude")) }
        }.filter { !it.lat.isNaN() && !it.lon.isNaN() }
        if (pts.size < 2) return null
        val atual = o.optInt("currentSpeed", -1).takeIf { it >= 0 }
        val livre = o.optInt("freeFlowSpeed", -1).takeIf { it > 0 }
        return Trecho(pts, nivel(atual, livre, o.optBoolean("roadClosure", false)), atual, livre)
    }

    /** Verde com 75% ou mais da velocidade de via livre, laranja de 45% a 75%, vermelho abaixo disso. */
    internal fun nivel(atual: Int?, livre: Int?, fechada: Boolean): Nivel? = when {
        fechada -> Nivel.FECHADO
        atual == null || livre == null || livre <= 0 -> null
        atual.toDouble() / livre >= 0.75 -> Nivel.LIVRE
        atual.toDouble() / livre >= 0.45 -> Nivel.LENTO
        else -> Nivel.PARADO
    }

    private fun hoje(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun podeConsultar(ctx: Context): Boolean {
        val p = Config.prefsOf(ctx)
        return p.getString("v95_tomtom_dia", "") != hoje() || p.getInt("v95_tomtom_n", 0) < LIMITE_DIA
    }

    private fun consultasHoje(ctx: Context): Int {
        val p = Config.prefsOf(ctx)
        return if (p.getString("v95_tomtom_dia", "") == hoje()) p.getInt("v95_tomtom_n", 0) else 0
    }

    private fun contar(ctx: Context) {
        val p = Config.prefsOf(ctx)
        val dia = hoje()
        val n = if (p.getString("v95_tomtom_dia", "") == dia) p.getInt("v95_tomtom_n", 0) + 1 else 1
        p.edit().putString("v95_tomtom_dia", dia).putInt("v95_tomtom_n", n).apply()
    }

    // ---------- a via à frente ----------

    /**
     * Monta a via à frente: o trecho em que o carro está, virado para o lado em que ele anda e cortado a partir dele, e os
     * seguintes (cada consulta um pouco depois do fim do anterior), até [ALCANCE_M] ou [MAX_CONSULTAS] consultas.
     * [consulta] é o TomTom (nos testes, um falso).
     */
    internal fun montar(car: P, heading: Double, alcance: Double = ALCANCE_M, consulta: (P) -> Trecho?): Frente? {
        val trechos = mutableListOf<Trecho>()
        var ref = car
        var ponto = car
        var dir = heading
        var total = 0.0
        for (n in 0 until MAX_CONSULTAS) {
            val bruto = consulta(ponto) ?: break
            val t = orientar(bruto, ref, dir)
            // a via vira demais em relação ao rumo: no começo, é uma rua que cruza (o carro está no cruzamento); depois, a
            // via segue para um lado que não dá para saber sem rota
            if (abs(dif(rumoPerto(t.pontos, ref), dir)) > (if (n == 0) 45.0 else 60.0)) break
            val resto = aPartirDe(t.pontos, ref)
            if (resto.size < 2) break
            val comp = comprimento(resto)
            // o mesmo trecho de novo, ou quase nada de novo: acabou a via conhecida
            if (comp < 10.0) break
            trechos += t.copy(pontos = resto)
            total += comp
            if (total >= alcance) break
            val a = resto[resto.size - 2]
            val b = resto.last()
            dir = rumoDe(a, b)
            ref = b
            ponto = avancar(b, dir, 25.0)
        }
        return if (trechos.isEmpty()) null else Frente(trechos, SystemClock.elapsedRealtime())
    }

    /**
     * O trecho no sentido em que o carro anda ([heading]), olhando o pedaço da via mais perto de [ref] (numa via curva, o
     * primeiro e o último ponto não dizem o sentido): o TomTom não diz a ordem dos pontos.
     */
    internal fun orientar(t: Trecho, ref: P, heading: Double): Trecho =
        if (abs(dif(rumoPerto(t.pontos, ref), heading)) > 90.0) t.copy(pontos = t.pontos.reversed()) else t

    /** O rumo do pedaço de [pts] mais perto de [ref]. */
    private fun rumoPerto(pts: List<P>, ref: P): Double {
        var best = Double.MAX_VALUE
        var bi = 0
        for (i in 0 until pts.size - 1) {
            val d = projetar(pts[i], pts[i + 1], ref).second
            if (d < best) {
                best = d
                bi = i
            }
        }
        return rumoDe(pts[bi], pts[bi + 1])
    }

    /** Os pontos de [pts] a partir do ponto da via mais perto de [ref] (que entra no começo). */
    internal fun aPartirDe(pts: List<P>, ref: P): List<P> {
        var best = Double.MAX_VALUE
        var bi = 0
        var bp = pts.first()
        for (i in 0 until pts.size - 1) {
            val (q, d) = projetar(pts[i], pts[i + 1], ref)
            if (d < best) {
                best = d
                bi = i
                bp = q
            }
        }
        return listOf(bp) + pts.subList(bi + 1, pts.size)
    }

    private fun foraDaVia(f: Frente, p: P): Boolean {
        var best = Double.MAX_VALUE
        for (t in f.trechos) for (i in 0 until t.pontos.size - 1) best = minOf(best, projetar(t.pontos[i], t.pontos[i + 1], p).second)
        return best > FORA_M
    }

    /** Quantos metros de via conhecida sobram à frente de [p]. */
    private fun restante(f: Frente, p: P): Double {
        val all = f.trechos.flatMap { it.pontos }
        if (all.size < 2) return 0.0
        return comprimento(aPartirDe(all, p))
    }

    private fun rumoInicial(f: Frente): Double {
        val pts = f.trechos.first().pontos
        return rumoDe(pts.first(), pts[1])
    }

    /**
     * A vista de [p] olhando para [heading]: a linha do meio no referencial do carro, as marcas do trânsito em metros a
     * partir do carro e a próxima curva.
     */
    internal fun vistaDe(f: Frente, p: P, heading: Double): Vista? {
        // a via inteira numa linha só, com de que metro a que metro vai cada trecho
        val all = mutableListOf<P>()
        val limites = mutableListOf<Triple<Double, Double, Nivel?>>()
        var acc = 0.0
        for (t in f.trechos) {
            val start = acc
            for ((i, q) in t.pontos.withIndex()) {
                if (all.isNotEmpty() && i == 0) {
                    // o começo do trecho seguinte: emenda do último ponto (a distância entre os dois entra)
                    acc += dist(all.last(), q)
                } else if (i > 0) {
                    acc += dist(t.pontos[i - 1], q)
                }
                all += q
            }
            limites += Triple(start, acc, t.nivel)
        }
        if (all.size < 2) return null
        // onde o carro está na via
        var best = Double.MAX_VALUE
        var bi = 0
        var bq = all.first()
        for (i in 0 until all.size - 1) {
            val (q, d) = projetar(all[i], all[i + 1], p)
            if (d < best) {
                best = d
                bi = i
                bq = q
            }
        }
        // o carro saiu da via conhecida (virou numa rua): até a próxima consulta, nada
        if (best > FORA_M * 1.5) return null
        var s0 = 0.0
        for (i in 0 until bi) s0 += dist(all[i], all[i + 1])
        s0 += dist(all[bi], bq)
        val ahead = listOf(bq) + all.subList(bi + 1, all.size)
        // olhando pela via: com o rumo perto do da via (troca de faixa, o GPS balançando), a via fica reta na frente do carro
        val rumoVia = rumoDe(all[bi], all[bi + 1])
        val h = Math.toRadians(if (abs(dif(rumoVia, heading)) < 30.0) rumoVia else heading)
        val xs = DoubleArray(ahead.size + 1)
        val zs = DoubleArray(ahead.size + 1)
        // o primeiro ponto é o carro (a via começa nele, mesmo com o GPS um pouco ao lado)
        val lat0 = p.lat
        val mLon = 111_320.0 * cos(Math.toRadians(lat0))
        for ((i, q) in ahead.withIndex()) {
            val e = (q.lon - p.lon) * mLon
            val n = (q.lat - p.lat) * M_LAT
            zs[i + 1] = e * sin(h) + n * cos(h)
            xs[i + 1] = e * cos(h) - n * sin(h)
        }
        // o carro no meio da via (o desenho põe o carro na faixa dele)
        xs[0] = xs[1]
        zs[0] = 0.0
        val marcas = limites.mapNotNull { (a, b, nv) ->
            val de = (a - s0).coerceAtLeast(0.0)
            val ate = b - s0
            if (ate <= 0.0) null else Marca(de, ate, nv)
        }
        return Vista(null, xs, zs, marcas, curva(xs, zs))
    }

    /**
     * A próxima curva: o primeiro ponto em que a via vira mais de 30 graus em relação ao começo dela (dos primeiros 40
     * m), entre 30 m e 900 m à frente. Arredondada para 50 m.
     */
    internal fun curva(xs: DoubleArray, zs: DoubleArray): Curva? {
        // a via em pontos a cada 10 m (os pontos do TomTom vêm com espaços diferentes e com degraus entre os trechos)
        val px = mutableListOf(xs[0])
        val pz = mutableListOf(zs[0])
        var carry = 0.0
        for (i in 1 until xs.size) {
            val dx = xs[i] - xs[i - 1]
            val dz = zs[i] - zs[i - 1]
            val len = hypot(dx, dz)
            if (len < 1e-6) continue
            var at = PASSO_M - carry
            while (at <= len) {
                px += xs[i - 1] + dx * at / len
                pz += zs[i - 1] + dz * at / len
                at += PASSO_M
            }
            carry = len - (at - PASSO_M)
        }
        val n = px.size
        // o rumo de cada ponto olhando 30 m à frente; o do começo, pelos primeiros 40 m
        val janela = 3
        if (n < 4 + janela + 2) return null
        fun rumo(i: Int): Double = Math.toDegrees(atan2(px[i + janela] - px[i], pz[i + janela] - pz[i]))
        val dir0 = Math.toDegrees(atan2(px[4] - px[0], pz[4] - pz[0]))
        for (i in 3 until n - janela - 1) {
            val t1 = dif(rumo(i), dir0)
            val t2 = dif(rumo(i + 1), dir0)
            // a curva de verdade continua no ponto seguinte (um degrau entre dois trechos, não)
            if (abs(t1) > 30.0 && abs(t2) > 30.0 && (t1 > 0) == (t2 > 0)) {
                // a curva começa antes de passar dos 30 graus: volta até onde ela começa a virar (8 graus)
                var j = i
                while (j > 3) {
                    val t0 = dif(rumo(j - 1), dir0)
                    if (abs(t0) <= 8.0 || (t0 > 0) != (t1 > 0)) break
                    j--
                }
                val d = j * PASSO_M
                if (d < 30.0 || d > 900.0) return null
                return Curva(t1 > 0, (d / 50.0).roundToInt() * 50.0)
            }
        }
        return null
    }

    private const val PASSO_M = 10.0

    private fun resumo(f: Frente): String {
        val sb = StringBuilder("a via à frente: ${f.trechos.size} trecho${if (f.trechos.size == 1) "" else "s"}")
        var acc = 0.0
        val partes = mutableListOf<String>()
        for (t in f.trechos) {
            acc += comprimento(t.pontos)
            val nome = when (t.nivel) {
                Nivel.LIVRE -> "livre"
                Nivel.LENTO -> "lento"
                Nivel.PARADO -> "parado"
                Nivel.FECHADO -> "fechado"
                null -> "sem dado"
            }
            partes += "$nome até ${metros(acc)}" + (t.atual?.let { a -> t.livre?.let { l -> " ($a de $l km/h)" } } ?: "")
        }
        sb.append(": ").append(partes.joinToString(", "))
        return sb.toString()
    }

    /** "400 m" ou "1,1 km". */
    internal fun metros(m: Double): String =
        if (m < 1_000) "${((m / 50.0).roundToInt() * 50)} m" else String.format(Locale("pt", "BR"), "%.1f km", m / 1_000.0)

    // ---------- geometria (graus para metros, perto o bastante para a Terra ser plana) ----------

    private const val M_LAT = 110_540.0

    internal fun dist(a: P, b: P): Double {
        val mLon = 111_320.0 * cos(Math.toRadians((a.lat + b.lat) / 2))
        return hypot((b.lon - a.lon) * mLon, (b.lat - a.lat) * M_LAT)
    }

    internal fun comprimento(pts: List<P>): Double {
        var s = 0.0
        for (i in 1 until pts.size) s += dist(pts[i - 1], pts[i])
        return s
    }

    /** O rumo de [a] para [b], em graus a partir do norte, no sentido do relógio. */
    internal fun rumoDe(a: P, b: P): Double {
        val mLon = 111_320.0 * cos(Math.toRadians((a.lat + b.lat) / 2))
        val r = Math.toDegrees(atan2((b.lon - a.lon) * mLon, (b.lat - a.lat) * M_LAT))
        return (r + 360.0) % 360.0
    }

    /** De [b] para [a], de -180 a 180 graus (positivo = [a] mais para a direita). */
    internal fun dif(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d > 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return d
    }

    private fun avancar(p: P, rumo: Double, m: Double): P {
        val r = Math.toRadians(rumo)
        val mLon = 111_320.0 * cos(Math.toRadians(p.lat))
        return P(p.lat + m * cos(r) / M_LAT, p.lon + m * sin(r) / mLon)
    }

    /** O ponto de [a]-[b] mais perto de [p] e a distância até ele (metros). */
    private fun projetar(a: P, b: P, p: P): Pair<P, Double> {
        val mLon = 111_320.0 * cos(Math.toRadians(p.lat))
        val ax = (a.lon - p.lon) * mLon
        val ay = (a.lat - p.lat) * M_LAT
        val bx = (b.lon - p.lon) * mLon
        val by = (b.lat - p.lat) * M_LAT
        val dx = bx - ax
        val dy = by - ay
        val l2 = dx * dx + dy * dy
        val t = if (l2 <= 0.0) 0.0 else (-(ax * dx + ay * dy) / l2).coerceIn(0.0, 1.0)
        val qx = ax + t * dx
        val qy = ay + t * dy
        return P(p.lat + qy / M_LAT, p.lon + qx / mLon) to hypot(qx, qy)
    }

    /** Para os testes: começa do zero. */
    internal fun resetForTest() {
        frente = null
        buscando = false
        tentarDepois = 0L
        recusada = null
        aviso = null
        ultimo = null
        rumo = null
        falhas = 0
    }
}
