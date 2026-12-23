package com.wesley.carhome

import kotlin.math.abs
import kotlin.math.hypot

/**
 * v130: acompanha o carro numa [Rota]: onde ele está nela, quanto falta para a próxima manobra, qual aviso falar agora e se
 * ele saiu do caminho. Sem Android e sem relógio próprio (recebe as posições e a hora): os testes rodam viagens inteiras.
 *
 * Entre uma posição e outra (e num túnel, sem GPS), segue pela velocidade do carro ([andar]).
 */
internal class Guia(
    val rota: Rota,
    /** Andando tantos metros por fora sem entrar na rota (ela começou na rua de trás), é preciso calcular de onde o carro está. */
    private val paciencia: Double = 60.0,
) {
    /** Uma posição do GPS. [rumo] = para onde o carro anda (null = parado ou sem saber); [em] = relógio que só anda (ms). */
    class Fix(val lat: Double, val lon: Double, val rumo: Double?, val kmh: Double, val precisao: Double, val em: Long)

    enum class Onde {
        /** Ainda não chegou à rota (saindo de um estacionamento, de uma garagem). */
        INDO,
        NA_ROTA,
        /** Saiu do caminho: é preciso calcular outro. */
        FORA,
    }

    enum class Nivel { LONGE, MEDIO, PERTO, SIGA }

    /** Um aviso para a voz: os pedaços da frase, na ordem; [manobra] e [nivel] dizem qual é (ele não repete). */
    class Aviso(val partes: List<String>, val manobra: Int, val nivel: Nivel) {
        override fun toString() = partes.joinToString(" ")
    }

    /** Metros pela rota, na última posição boa. */
    var m = 0.0
        private set
    /** Metros pela rota agora, contando o que o carro andou desde a última posição. */
    var mAgora = 0.0
        private set
    var onde = Onde.INDO
        private set
    /** A que distância da rota estava a última posição (m). */
    var desvio = 0.0
        private set
    /** Por que [Onde.FORA], para o registro. */
    var porque = ""
        private set

    /** Para o registro: quantas posições vieram, a que distância da rota em média e a maior falta delas (ms). */
    var posicoes = 0
        private set
    var maiorFalha = 0L
        private set
    private var somaDesvio = 0.0
    val desvioMedio: Double get() = if (posicoes == 0) 0.0 else somaDesvio / posicoes

    private var fixEm = 0L
    private var andouEm = 0L
    private var kmhFix = 0.0

    // saindo do caminho
    private var longe = 0
    private var longeDesde = 0L
    private var cresce = 0
    private var contra = 0
    private var contraDe = 0.0
    // chegando à rota pela primeira vez
    private var menor = Double.MAX_VALUE
    private var andou = 0.0
    private var antes: Fix? = null
    /** O carro já esteve nela (antes disso, "fora da rota" é só ela ter começado na rua errada). */
    var entrou = false
        private set
    // voltando a ela mais à frente (sem internet para refazer)
    private var volta = -1.0

    /** A próxima manobra (índice em [Rota.manobras]). */
    var prox = 1
        private set
    private val ditos = HashSet<Int>()

    private fun chave(i: Int, n: Nivel) = i * 4 + n.ordinal

    // ---------- a posição na rota ----------

    /** Um ponto da rota perto do carro. [ponta] = numa esquina dela, com o carro além ou aquém dos dois lados. */
    private class Perto(val m: Double, val d: Double, val dif: Double, val ponta: Boolean)

    /**
     * O melhor ponto da rota entre [de] e [ate] metros para a posição [f]: o mais perto, com um custo para o rumo que não
     * bate (a mão contrária, a rua que cruza) e para pular muito além de [esperado] (uma rota que passa duas vezes no mesmo
     * lugar).
     */
    private fun procura(f: Fix, de: Double, ate: Double, esperado: Double?): Perto? {
        val r = rota
        val a = r.segmento(de.coerceIn(0.0, r.totalM))
        val b = r.segmento(ate.coerceIn(0.0, r.totalM))
        val kx = 111_320.0 * Math.cos(Math.toRadians(f.lat))
        val ky = 110_574.0
        var melhor: Perto? = null
        var custo = Double.MAX_VALUE
        for (i in a..b) {
            val ax = (r.lon[i] - f.lon) * kx
            val ay = (r.lat[i] - f.lat) * ky
            val sx = (r.lon[i + 1] - r.lon[i]) * kx
            val sy = (r.lat[i + 1] - r.lat[i]) * ky
            val l2 = sx * sx + sy * sy
            if (l2 < 1e-6) continue
            val t = -(ax * sx + ay * sy) / l2
            val c = t.coerceIn(0.0, 1.0)
            val d = hypot(ax + c * sx, ay + c * sy)
            val s = r.acum[i] + c * (r.acum[i + 1] - r.acum[i])
            if (s < de - 1.0 || s > ate + 1.0) continue
            val dif = f.rumo?.let { rumo ->
                val seg = Math.toDegrees(Math.atan2(sx, sy))
                abs(Transito.dif(rumo, seg))
            } ?: 0.0
            val multa = if (dif < 45.0) 0.0 else if (dif < 90.0) 12.0 else if (dif < 120.0) 25.0 else 60.0
            val pulo = if (esperado == null) 0.0 else abs(s - esperado) * 0.05
            val x = d + multa + pulo
            if (x < custo) {
                custo = x
                melhor = Perto(s, d, dif, t < -0.001 || t > 1.001)
            }
        }
        return melhor
    }

    /** Até que distância da rota o carro ainda conta como nela: 30 m (a avenida larga, o mapa um pouco torto), 45 com GPS ruim. */
    private fun folga(f: Fix): Double = (18.0 + 1.2 * f.precisao).coerceIn(30.0, 45.0)

    /** Uma posição nova. Devolve onde o carro está; [Onde.FORA] pede outra rota. */
    fun posicao(f: Fix): Onde {
        val dt = if (fixEm == 0L) 1.0 else ((f.em - fixEm) / 1000.0).coerceIn(0.0, 600.0)
        if (fixEm != 0L && f.em < fixEm) return onde
        if (fixEm != 0L) maiorFalha = maxOf(maiorFalha, f.em - fixEm)
        fixEm = f.em
        andouEm = f.em
        kmhFix = f.kmh
        val lim = folga(f)
        when (onde) {
            Onde.INDO -> indo(f, lim)
            Onde.NA_ROTA -> naRota(f, lim, dt)
            Onde.FORA -> voltou(f, lim)
        }
        if (onde == Onde.NA_ROTA) {
            posicoes++
            somaDesvio += desvio
        }
        return onde
    }

    /** A caminho da rota: entra nela quando passar perto, no sentido certo. */
    private fun indo(f: Fix, lim: Double) {
        // a rota começa perto daqui: não procura o caminho inteiro (uma viagem que volta pela mesma rua)
        val p = procura(f, 0.0, 1_500.0, null) ?: return
        desvio = p.d
        menor = minOf(menor, p.d)
        // parado, o GPS passeia: só conta andando
        antes?.let { a -> if (f.kmh >= 5.0) andou += Rota.dist(a.lat, a.lon, f.lat, f.lon) }
        antes = f
        if (p.d <= lim && (f.rumo == null || f.kmh < 8.0 || p.dif <= 75.0)) {
            // parado ou manobrando em cima dela já serve; o sentido é conferido andando
            entra(p.m)
            return
        }
        // indo embora: a mais de 120 m além do mais perto que chegou, ou em cima da rota no sentido contrário
        if (p.d > maxOf(menor, 20.0) + 120.0) fora("afastou-se do começo da rota (${p.d.toInt()} m)")
        else if (p.d <= lim && p.dif > 120.0 && f.kmh >= 12.0 && ++contra >= 3) fora("o carro saiu no sentido contrário")
        else if (andou >= paciencia && p.d > lim && f.rumo != null && f.kmh >= 10.0) fora("andou ${andou.toInt()} m por outra rua, sem entrar nela")
    }

    private fun entra(em: Double) {
        onde = Onde.NA_ROTA
        entrou = true
        m = em
        mAgora = em
        longe = 0
        cresce = 0
        contra = 0
        volta = -1.0
        acerta()
    }

    private fun naRota(f: Fix, lim: Double, dt: Double) {
        val v = maxOf(f.kmh, kmhAnda) / 3.6
        val esperado = m + v * dt
        val p = procura(f, m - 80.0, m + maxOf(200.0, v * dt * 2.0 + 150.0), esperado)
        if (p == null) {
            fora("a rota acabou")
            return
        }
        // no sentido contrário, em cima dela: fez um retorno
        if (f.rumo != null && f.kmh >= 12.0 && p.dif > 120.0) {
            if (contra == 0) contraDe = p.m
            contra++
            if (contra >= 3 && abs(p.m - contraDe) >= 20.0) {
                fora("sentido contrário")
                return
            }
        } else {
            contra = 0
        }
        // passou reto numa virada: o ponto mais perto é a esquina, e a distância só cresce
        if (p.d > desvio + 3.0 && p.d > 12.0) cresce++ else if (p.d < desvio) cresce = 0
        desvio = p.d
        if (p.d > lim) {
            if (longe == 0) longeDesde = f.em
            longe++
        } else {
            longe = 0
        }
        // a esquina ficando para trás, ou o carro virado para outro lado: numa reta, é só o GPS balançando
        val passou = cresce >= 3 && p.d > 26.0 && f.kmh >= 10.0 && (p.ponta || p.dif >= 25.0)
        val fugiu = (longe >= 2 && p.d > 60.0) || (longe >= 3 && f.em - longeDesde >= 2_000L) || passou
        if (fugiu) {
            fora("a ${p.d.toInt()} m da rota")
            return
        }
        // longe dela, a posição ainda não vale para andar na rota (pode ser a rua ao lado)
        if (p.d <= lim && p.dif <= 120.0) {
            // o GPS balançando não faz a rota andar para trás
            m = if (p.m >= m || m - p.m > 30.0 || f.kmh < 1.0) p.m else m
            mAgora = m
            acerta()
        }
    }

    private fun fora(por: String) {
        onde = Onde.FORA
        porque = por
        volta = -1.0
    }

    /** Não se sabe onde o carro está nela (uma rota guardada, ou um pedido de refazer): procura na rota inteira. */
    fun perdido() {
        fora("posição desconhecida")
    }

    /** Fora da rota (sem internet ainda não veio outra): se o carro voltar a ela, no sentido certo, segue dali. */
    private fun voltou(f: Fix, lim: Double) {
        val p = procura(f, (m - 500.0).coerceAtLeast(0.0), rota.totalM, null) ?: return
        desvio = p.d
        if (p.d > lim || (f.rumo != null && p.dif > 45.0) || f.kmh < 5.0) {
            volta = -1.0
            return
        }
        // duas posições seguidas, andando para a frente nela
        if (volta >= 0.0 && p.m - volta in -5.0..400.0) entra(p.m) else volta = p.m
    }

    // ---------- entre uma posição e outra ----------

    private var kmhAnda = 0.0

    /** O carro andou desde a última chamada, a [kmh] (a velocidade do painel). Sem GPS há mais de 90 s, para de contar. */
    fun andar(kmh: Double, em: Long) {
        val dt = if (andouEm == 0L) 0.0 else ((em - andouEm) / 1000.0).coerceIn(0.0, 3.0)
        andouEm = maxOf(andouEm, em)
        kmhAnda = kmh
        if (onde != Onde.NA_ROTA || em - fixEm > SEM_GPS_MAX_MS) return
        mAgora = (mAgora + kmh / 3.6 * dt).coerceAtMost(rota.totalM)
        acerta()
    }

    /** Há quanto tempo não vem uma posição (ms). */
    fun semGps(em: Long): Long = if (fixEm == 0L) 0L else em - fixEm

    // ---------- a próxima manobra ----------

    /** Avança (ou volta, se o carro voltou na rota) a próxima manobra para o lugar de agora. */
    private fun acerta() {
        val ms = rota.manobras
        while (prox < ms.size - 1 && mAgora > ms[prox].ateM + FEITA_M) prox++
        while (prox > 1 && mAgora < ms[prox - 1].ateM - 60.0) {
            prox--
            // voltou para antes dela: avisa de novo
            for (n in Nivel.values()) ditos.remove(chave(prox, n))
        }
    }

    val manobra: Manobra get() = rota.manobras[prox]
    /** A manobra depois da próxima; null = a próxima é a última. */
    val depois: Manobra? get() = rota.manobras.getOrNull(prox + 1)
    /** Metros até a próxima manobra (0 = nela, ou dentro da rotatória). */
    val ateManobra: Double get() = (manobra.m - mAgora).coerceAtLeast(0.0)
    val falta: Double get() = (rota.totalM - mAgora).coerceAtLeast(0.0)

    // ---------- os avisos ----------

    /**
     * O aviso para falar agora, a [kmh]; null = nada a dizer. Não marca como dito: quem fala chama [disse] (com uma conversa
     * no ar, o aviso espera e sai com a distância certa quando ela acabar).
     */
    fun aviso(kmh: Double): Aviso? {
        if (onde != Onde.NA_ROTA) return null
        val i = prox
        val x = rota.manobras[i]
        // a voz leva um instante para começar: a distância é a de quando ela falar
        val v = maxOf(kmh, 0.0) / 3.6
        val d = x.m - mAgora - v * 0.6
        val chegada = x.vira == Vira.CHEGADA
        // já em cima dela (ou dentro da rotatória): tarde para avisar
        if (d < -5.0) return null
        val perto = perto(kmh)
        if (d <= perto) {
            if (chave(i, Nivel.PERTO) in ditos) return null
            // a chegada é dita ao chegar
            if (chegada) return null
            val avisou = chave(i, Nivel.MEDIO) in ditos || chave(i, Nivel.LONGE) in ditos
            val y = rota.manobras.getOrNull(i + 1)
            val junto = y != null && y.m - x.ateM <= maxOf(70.0, v * 6.0) && (y.vira != Vira.CHEGADA || y.m - x.ateM <= 60.0)
            return Aviso(listOf(agora(x, if (junto) y else null, !avisou)), i, Nivel.PERTO)
        }
        val medio = medio(kmh)
        if (d <= medio) {
            if (chave(i, Nivel.MEDIO) in ditos) return null
            // o "agora" vem daqui a pouco: um aviso só
            if (d - perto < v * 5.0 + 20.0) return null
            return Aviso(listOf(FalaRota.em(d), FalaRota.acao(x) + "."), i, Nivel.MEDIO)
        }
        if (kmh >= 65.0 && d <= LONGE_M + 100.0 && d >= medio * 1.6 && chave(i, Nivel.LONGE) !in ditos) {
            return Aviso(listOf(FalaRota.em(d), FalaRota.acao(x) + "."), i, Nivel.LONGE)
        }
        // depois de uma virada, com um pedaço comprido pela frente
        val feita = rota.manobras[i - 1]
        if (d >= SIGA_M && mAgora - feita.ateM in 40.0..1_500.0 && chave(i, Nivel.SIGA) !in ditos) {
            return Aviso(listOf("Siga por ${FalaRota.distancia(d)}."), i, Nivel.SIGA)
        }
        return null
    }

    /**
     * A frase do "agora": sem o nome da rua, se ele já foi dito antes ([nome] = false) ou se ficaria comprida demais para o
     * tempo que falta; com a virada seguinte junto, se ela vem logo depois ([y]).
     */
    private fun agora(x: Manobra, y: Manobra?, nome: Boolean): String {
        val a = FalaRota.acao(x, nome && y == null && FalaRota.acao(x).length <= 46)
        return FalaRota.frase(if (y == null) a else a + E_DEPOIS + FalaRota.acaoCurta(y, x))
    }

    /** O [a] foi falado: não repete (nem os que vinham antes dele para a mesma manobra). */
    fun disse(a: Aviso) {
        ditos += chave(a.manobra, a.nivel)
        when (a.nivel) {
            Nivel.PERTO -> {
                ditos += chave(a.manobra, Nivel.MEDIO)
                ditos += chave(a.manobra, Nivel.LONGE)
                // a próxima foi dita junto: só falta o "agora" dela
                if (a.partes.any { E_DEPOIS in it }) {
                    ditos += chave(a.manobra + 1, Nivel.MEDIO)
                    ditos += chave(a.manobra + 1, Nivel.LONGE)
                }
            }
            Nivel.MEDIO -> ditos += chave(a.manobra, Nivel.LONGE)
            else -> {}
        }
        // "siga por" não vem depois de outro aviso da mesma manobra
        ditos += chave(a.manobra, Nivel.SIGA)
    }

    /** As frases que podem vir a seguir, para a voz deixar prontas: as da próxima manobra e as da outra. */
    fun aSeguir(): List<String> {
        val out = LinkedHashSet<String>()
        for (i in prox..minOf(prox + 1, rota.manobras.size - 1)) {
            val x = rota.manobras[i]
            out += FalaRota.acao(x) + "."
            if (x.vira == Vira.CHEGADA) continue
            val y = rota.manobras.getOrNull(i + 1)?.takeIf { it.m - x.ateM <= (if (it.vira == Vira.CHEGADA) 60.0 else 120.0) }
            if (y != null) out += agora(x, y, false)
            if (y == null || y.m - x.ateM > 70.0) out += agora(x, null, false)
        }
        return out.toList()
    }

    // ---------- a chegada ----------

    /** Chegou: a 30 m do fim da rota; ou a até 60 m, quase parado; ou parou em P ([emP]) a até 200 m. */
    fun chegou(kmh: Double, emP: Boolean): Boolean {
        if (onde == Onde.INDO) return emP && rota.totalM < 60.0
        val f = falta
        if (onde == Onde.NA_ROTA) return f <= 30.0 || (f <= 60.0 && kmh < 6.0) || (f <= 200.0 && emP)
        return false
    }

    companion object {
        private const val E_DEPOIS = " e, logo depois, "
        const val SEM_GPS_MAX_MS = 90_000L
        /** A manobra está feita tantos metros depois dela. */
        const val FEITA_M = 8.0
        const val LONGE_M = 2_000.0
        /** "Siga por 12 quilômetros", só com pelo menos isto até a próxima. */
        const val SIGA_M = 2_600.0

        /** O "agora": uns 6 a 7 segundos antes (40 km/h: 72 m; 80 km/h: 144 m). */
        fun perto(kmh: Double): Double = (maxOf(kmh, 20.0) / 3.6 * 6.5).coerceIn(45.0, 220.0)

        /** O de preparar: uns 24 segundos antes (40 km/h: 270 m; 80 km/h: 530 m). */
        fun medio(kmh: Double): Double = (maxOf(kmh, 20.0) / 3.6 * 24.0).coerceIn(220.0, 900.0)
    }
}
