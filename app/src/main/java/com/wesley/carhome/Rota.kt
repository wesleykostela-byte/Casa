package com.wesley.carhome

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/** O que fazer numa manobra (a seta da tela e o começo da frase). */
enum class Vira {
    PARTIDA, FRENTE,
    LEVE_DIREITA, DIREITA, FECHADA_DIREITA,
    LEVE_ESQUERDA, ESQUERDA, FECHADA_ESQUERDA,
    RETORNO,
    /** Bifurcação: a via se divide. */
    MANTER_DIREITA, MANTER_ESQUERDA,
    /** Sair de uma rodovia ou via expressa, ou entrar nela. */
    SAIDA_DIREITA, SAIDA_ESQUERDA, ACESSO_DIREITA, ACESSO_ESQUERDA,
    ROTATORIA, BALSA, CHEGADA,
}

/** Uma manobra da rota: onde é (metros pela rota, da partida), o que fazer e a rua em que se entra. */
class Manobra(
    val vira: Vira,
    val m: Double,
    /** Onde ela acaba: numa rotatória, a saída dela; nas outras, o mesmo lugar em que começa. */
    val ateM: Double,
    val rua: String? = null,
    /** O número da rodovia ("BR-364"). */
    val ref: String? = null,
    /** O que a placa diz ("Centro"), quando o mapa sabe. */
    val sentido: String? = null,
    /** Rotatória: qual saída pegar (1 = a primeira). */
    val saida: Int? = null,
    /** Para onde se vai, em graus (0 = em frente, positivo = direita): a seta da rotatória. */
    val angulo: Int = 0,
    /** A rua acaba ali (não dá para seguir em frente). */
    val fimDaRua: Boolean = false,
    /** Continua na mesma rua (a voz não repete o nome). */
    val mesmaRua: Boolean = false,
    /** Chegada: de que lado fica (-1 esquerda, 1 direita, 0 = o mapa não diz). */
    val lado: Int = 0,
)

/**
 * v130 (22/12, pedido do Wesley: "conseguimos criar rotas com o nosso mapa? para eu não precisar usar o Waze"): uma rota
 * calculada, com o desenho (os pontos), as manobras e o tempo de cada trecho.
 *
 * Vem do OSRM, um serviço de rotas aberto, com o mapa do OpenStreetMap. Não do TomTom: os termos dele (2.1, de
 * 01/12/2026) não deixam usar a chave para guiar curva a curva nem em central de carro sem um contrato à parte. O
 * OpenStreetMap é livre (ODbL, com o crédito na tela).
 */
class Rota(
    val lat: DoubleArray,
    val lon: DoubleArray,
    /** Em ordem; a primeira é a [Vira.PARTIDA] e a última, a [Vira.CHEGADA]. */
    val manobras: List<Manobra>,
    val trechos: List<Trecho>,
    /** A que distância o destino pedido fica da rua em que a rota acaba (m). */
    val sobraM: Double,
) {
    /** Um pedaço da rota na mesma rua, com o tempo que o OSRM calcula para ele. */
    class Trecho(val de: Double, val ate: Double, val s: Double, val nome: String?) {
        val len: Double get() = ate - de
        val kmh: Double get() = if (s > 0) len / s * 3.6 else 0.0
        /** Estrada: um pedaço comprido na mesma via, rápido (na cidade uma avenida não passa disso sem mudar de nome). */
        val estrada: Boolean get() = len >= 8_000.0 && kmh >= 50.0
    }

    /** Metros da partida até cada ponto. */
    val acum: DoubleArray = DoubleArray(lat.size).also { a ->
        for (i in 1 until lat.size) a[i] = a[i - 1] + dist(lat[i - 1], lon[i - 1], lat[i], lon[i])
    }

    val totalM: Double get() = acum[acum.size - 1]

    /** O segmento em que [m] cai (de 0 ao penúltimo ponto). */
    fun segmento(m: Double): Int {
        var a = 0
        var b = acum.size - 1
        while (b - a > 1) {
            val c = (a + b) ushr 1
            if (acum[c] <= m) a = c else b = c
        }
        return a
    }

    /** A posição a [m] metros da partida, em [out] (lat, lon). */
    fun ponto(m: Double, out: DoubleArray = DoubleArray(2)): DoubleArray {
        val i = segmento(m)
        val len = acum[i + 1] - acum[i]
        val t = if (len < 1e-6) 0.0 else ((m - acum[i]) / len).coerceIn(0.0, 1.0)
        out[0] = lat[i] + t * (lat[i + 1] - lat[i])
        out[1] = lon[i] + t * (lon[i + 1] - lon[i])
        return out
    }

    /** O rumo da rota em [m] (graus, 0 = norte), olhando [olha] metros à frente. */
    fun rumo(m: Double, olha: Double = 15.0): Double {
        val de = m.coerceIn(0.0, (totalM - 1.0).coerceAtLeast(0.0))
        val a = ponto(de)
        val b = ponto((de + olha).coerceAtMost(totalM))
        return rumo(a[0], a[1], b[0], b[1])
    }

    /** Quanto falta de [m] até o fim, em segundos, no [ritmo] do motorista. */
    fun faltaS(m: Double, ritmo: Ritmo): Double {
        var s = 0.0
        for (t in trechos) {
            if (t.ate <= m || t.len <= 0.0) continue
            s += t.s * ((t.ate - maxOf(m, t.de)) / t.len) * ritmo.fator(t)
        }
        return s
    }

    /** A rua em [m] (o nome no mapa); null = sem nome. */
    fun ruaEm(m: Double): String? = trechos.firstOrNull { m < it.ate }?.nome

    companion object {
        /** Metros entre dois pontos próximos (conta plana, com o cosseno da latitude: erro bem menor que o do GPS). */
        internal fun dist(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
            val k = cos(Math.toRadians((la1 + la2) / 2))
            return hypot((lo2 - lo1) * 111_320.0 * k, (la2 - la1) * 110_574.0)
        }

        internal fun rumo(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
            val k = cos(Math.toRadians((la1 + la2) / 2))
            val r = Math.toDegrees(atan2((lo2 - lo1) * 111_320.0 * k, (la2 - la1) * 110_574.0))
            return if (r < 0) r + 360.0 else r
        }

        /** Os pontos de um desenho codificado (polyline, 6 casas): lat, lon, lat, lon... */
        internal fun decodifica(s: String): DoubleArray {
            var out = DoubleArray(64)
            var n = 0
            var i = 0
            var la = 0L
            var lo = 0L
            fun num(): Long {
                var r = 0L
                var d = 0
                while (i < s.length) {
                    val c = s[i++].code - 63
                    r = r or ((c and 0x1F).toLong() shl d)
                    d += 5
                    if (c < 0x20) break
                }
                return if (r and 1L != 0L) (r shr 1).inv() else r shr 1
            }
            while (i < s.length) {
                la += num()
                lo += num()
                if (n + 2 > out.size) out = out.copyOf(out.size * 2)
                out[n++] = la / 1e6
                out[n++] = lo / 1e6
            }
            return out.copyOf(n)
        }

        /** Um passo da resposta do OSRM. */
        private class Passo(
            val tipo: String, val mod: String, val saida: Int?, val antes: Int, val depois: Int,
            val nome: String?, val ref: String?, val sentido: String?, val balsa: Boolean, val m: Double, val dist: Double, val s: Double,
        ) {
            val temNome: Boolean get() = nome != null || ref != null
        }

        /**
         * Lê a resposta do OSRM (steps=true, geometries=polyline6); null = não há rota nela. O desenho é o dos passos
         * emendados, então cada manobra cai exatamente num ponto dele.
         */
        fun deOsrm(json: String): Rota? {
            val o = JSONObject(json)
            if (o.optString("code") != "Ok") return null
            val steps = o.optJSONArray("routes")?.optJSONObject(0)?.optJSONArray("legs")?.optJSONObject(0)?.optJSONArray("steps") ?: return null
            var la = DoubleArray(256)
            var lo = DoubleArray(256)
            var n = 0
            var m = 0.0
            val passos = ArrayList<Passo>(steps.length())
            for (i in 0 until steps.length()) {
                val st = steps.getJSONObject(i)
                val man = st.optJSONObject("maneuver") ?: JSONObject()
                val deM = m
                val g = decodifica(st.optString("geometry"))
                for (k in 0 until g.size / 2) {
                    val y = g[2 * k]
                    val x = g[2 * k + 1]
                    val d = if (n == 0) 1.0 else dist(la[n - 1], lo[n - 1], y, x)
                    // o primeiro ponto de um passo é o último do anterior
                    if (d < 0.05) continue
                    if (n > 0) m += d
                    if (n == la.size) {
                        la = la.copyOf(n * 2)
                        lo = lo.copyOf(n * 2)
                    }
                    la[n] = y
                    lo[n] = x
                    n++
                }
                passos += Passo(
                    tipo = man.optString("type"), mod = man.optString("modifier"),
                    saida = if (man.has("exit")) man.optInt("exit").takeIf { it in 1..20 } else null,
                    antes = man.optInt("bearing_before"), depois = man.optInt("bearing_after"),
                    nome = texto(st, "name"), ref = texto(st, "ref")?.substringBefore(';')?.trim(),
                    sentido = texto(st, "destinations")?.let(::placa), balsa = st.optString("mode") == "ferry",
                    m = deM, dist = st.optDouble("distance", 0.0), s = st.optDouble("duration", 0.0),
                )
            }
            if (n < 2 || passos.size < 2) return null
            val lat = la.copyOf(n)
            val lon = lo.copyOf(n)
            val trechos = passos.indices.map { i ->
                val p = passos[i]
                Trecho(p.m, passos.getOrNull(i + 1)?.m ?: m, p.s, p.nome ?: p.ref)
            }.filter { it.len > 0.0 }
            val sobra = o.optJSONArray("waypoints")?.let { w -> w.optJSONObject(w.length() - 1)?.optDouble("distance", 0.0) } ?: 0.0
            return Rota(lat, lon, juntaRetornos(manobrasDe(passos, m)), trechos, if (sobra.isNaN()) 0.0 else sobra)
        }

        /** O texto de [k], ou null se faltar ou vier vazio (o JSON do Android devolve "null" num nulo). */
        private fun texto(o: JSONObject, k: String): String? =
            if (!o.has(k) || o.isNull(k)) null else o.optString(k).trim().takeIf { it.isNotEmpty() }

        /** "BR-116: São Paulo, Curitiba" → "São Paulo"; "Centro" → "Centro". */
        internal fun placa(s: String): String? =
            s.substringAfter(": ").substringBefore(',').substringBefore(';').trim().takeIf { it.isNotEmpty() }

        private fun manobrasDe(passos: List<Passo>, total: Double): List<Manobra> {
            val out = ArrayList<Manobra>()
            for ((i, p) in passos.withIndex()) {
                val antes = passos.getOrNull(i - 1)
                val embarca = p.balsa && antes?.balsa != true
                val esq = p.mod.contains("left")
                val dir = p.mod.contains("right")
                val vira: Vira = when (p.tipo) {
                    "depart" -> Vira.PARTIDA
                    "arrive" -> Vira.CHEGADA
                    "roundabout", "rotary", "roundabout turn" -> Vira.ROTATORIA
                    // a saída da rotatória já está na manobra dela
                    "exit roundabout", "exit rotary" -> continue
                    // não é virada: o nome muda, ou o acesso desemboca na via
                    "new name", "notification", "merge", "use lane" -> if (embarca) Vira.BALSA else continue
                    "fork" -> if (esq) Vira.MANTER_ESQUERDA else if (dir) Vira.MANTER_DIREITA else Vira.FRENTE
                    "on ramp" -> if (esq) Vira.ACESSO_ESQUERDA else if (dir) Vira.ACESSO_DIREITA else Vira.FRENTE
                    "off ramp" -> if (esq) Vira.SAIDA_ESQUERDA else if (dir) Vira.SAIDA_DIREITA else Vira.FRENTE
                    // "turn", "continue", "end of road" e os tipos que o OSRM ainda inventar
                    else -> if (embarca) Vira.BALSA else when (p.mod) {
                        "uturn" -> Vira.RETORNO
                        "sharp right" -> Vira.FECHADA_DIREITA
                        "right" -> Vira.DIREITA
                        "slight right" -> Vira.LEVE_DIREITA
                        "slight left" -> Vira.LEVE_ESQUERDA
                        "left" -> Vira.ESQUERDA
                        "sharp left" -> Vira.FECHADA_ESQUERDA
                        // seguir em frente não precisa de aviso
                        else -> continue
                    }
                }
                // rotatória: o nome, a placa e o rumo são os da saída dela
                val sai = if (p.tipo == "roundabout" || p.tipo == "rotary") {
                    passos.getOrNull(i + 1)?.takeIf { it.tipo == "exit roundabout" || it.tipo == "exit rotary" }
                } else null
                val j = if (sai != null) i + 1 else i
                val fonte = comNome(passos, j)
                val angulo = when {
                    sai != null -> Transito.dif(sai.depois.toDouble(), p.antes.toDouble()).toInt()
                    else -> anguloDe(p.mod)
                }
                out += Manobra(
                    vira = vira,
                    m = if (vira == Vira.CHEGADA) total else p.m,
                    ateM = sai?.m ?: if (vira == Vira.CHEGADA) total else p.m,
                    rua = fonte?.nome, ref = fonte?.ref, sentido = fonte?.sentido,
                    saida = if (p.tipo == "roundabout turn") null else p.saida,
                    angulo = angulo,
                    fimDaRua = p.tipo == "end of road",
                    mesmaRua = antes != null && fonte != null && fonte.temNome &&
                        (if (fonte.nome != null) fonte.nome == antes.nome else fonte.ref == antes.ref),
                    lado = if (vira != Vira.CHEGADA) 0 else if (esq) -1 else if (dir) 1 else 0,
                )
            }
            return out
        }

        /**
         * O passo que dá nome à rua depois da manobra [i]: ela mesma ou, se vier sem nome (uma alça, um pedaço de
         * cruzamento), o primeiro passo com nome até 200 m adiante, sem outra virada no meio.
         */
        private fun comNome(passos: List<Passo>, i: Int): Passo? {
            val p = passos[i]
            if (p.temNome || p.sentido != null) return p
            var andou = p.dist
            var j = i + 1
            while (j < passos.size && andou <= 200.0) {
                val q = passos[j]
                val reta = q.tipo == "new name" || q.tipo == "merge" || q.tipo == "notification" || q.mod == "straight"
                if (!reta || q.tipo == "arrive") return p
                if (q.temNome) return q
                andou += q.dist
                j++
            }
            return p
        }

        private fun anguloDe(mod: String): Int = when (mod) {
            "sharp right" -> 135
            "right" -> 90
            "slight right" -> 40
            "slight left" -> -40
            "left" -> -90
            "sharp left" -> -135
            "uturn" -> 180
            else -> 0
        }

        /**
         * Duas viradas seguidas para o mesmo lado, a menos de 45 m uma da outra, numa avenida de canteiro, são um retorno:
         * "vire à esquerda e vire à esquerda" confunde. Só duas viradas de verdade (não as leves).
         */
        internal fun juntaRetornos(ms: List<Manobra>): List<Manobra> {
            val out = ArrayList<Manobra>()
            var i = 0
            while (i < ms.size) {
                val a = ms[i]
                val b = ms.getOrNull(i + 1)
                val esq = a.vira == Vira.ESQUERDA && b?.vira == Vira.ESQUERDA
                val dir = a.vira == Vira.DIREITA && b?.vira == Vira.DIREITA
                // o nome da segunda igual ao da rua de antes: voltou para a mesma avenida, na outra mão
                if (b != null && (esq || dir) && b.m - a.ateM <= 45.0 && a.rua == null && b.rua != null && b.rua == ruaAntes(ms, i)) {
                    out += Manobra(Vira.RETORNO, a.m, b.ateM, b.rua, b.ref, b.sentido, angulo = if (esq) -180 else 180, mesmaRua = true)
                    i += 2
                } else {
                    out += a
                    i++
                }
            }
            return out
        }

        /** A rua em que se está antes da manobra [i]. */
        private fun ruaAntes(ms: List<Manobra>, i: Int): String? {
            for (k in i - 1 downTo 0) ms[k].rua?.let { return it }
            return null
        }

        /** Os dois rumos diferem quanto, de 0 a 180 graus. */
        internal fun difAbs(a: Double, b: Double): Double = abs(Transito.dif(a, b))
    }
}

/**
 * O quanto o motorista foge do tempo do OSRM, que não conhece semáforo cheio nem trânsito: na cidade ele é otimista (uma
 * avenida a 48 km/h de média) e na estrada, lento (64 km/h onde a placa diz 80). Começa com um ajuste para isso e aprende com
 * as viagens ([aprende]).
 */
class Ritmo(val cidade: Double = CIDADE, val estrada: Double = ESTRADA) {
    fun fator(t: Rota.Trecho): Double = when {
        t.estrada -> estrada
        // ruas pequenas: o OSRM já as conta devagar (uns 20 km/h); só parte do ajuste
        t.kmh < 30.0 -> 1.0 + (cidade - 1.0) * 0.4
        else -> cidade
    }

    /**
     * O ritmo novo depois de um pedaço que o OSRM contava em [osrm] segundos e levou [real]: anda um pouco na direção do
     * que aconteceu, mais quanto maior o pedaço, sem sair de limites razoáveis.
     */
    fun aprende(naEstrada: Boolean, osrm: Double, real: Double): Ritmo {
        if (osrm < 60.0 || real < 30.0) return this
        val visto = (real / osrm).coerceIn(MIN, MAX)
        val peso = (osrm / 3_600.0).coerceIn(0.03, 0.35)
        fun novo(v: Double) = (v + (visto - v) * peso).coerceIn(MIN, MAX)
        return if (naEstrada) Ritmo(cidade, novo(estrada)) else Ritmo(novo(cidade), estrada)
    }

    override fun toString(): String = String.format(java.util.Locale.US, "%.3f|%.3f", cidade, estrada)

    companion object {
        const val CIDADE = 1.35
        const val ESTRADA = 0.87
        private const val MIN = 0.65
        private const val MAX = 2.2

        fun de(s: String): Ritmo {
            val p = s.split('|').mapNotNull { it.toDoubleOrNull() }
            return if (p.size == 2 && p.all { it in MIN..MAX }) Ritmo(p[0], p[1]) else Ritmo()
        }
    }
}
