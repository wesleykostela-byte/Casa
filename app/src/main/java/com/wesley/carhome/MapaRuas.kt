package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.tan

/**
 * v96 (15/12): o mapa 3D da aba Estrada, pedido pelo Wesley depois do teste da v95 ("não tem como desenhar um mapa 3D
 * para ver as ruas que tem perto?"). As ruas por perto vêm em pedaços de mapa do TomTom (Map Display API, camada "roads")
 * e o trânsito em pedaços de trânsito (Traffic API, camada "Traffic flow", nível relativo de 0 a 1): todas as ruas com
 * dado ficam verdes, laranja ou vermelhas, não só a avenida. Sem rota: a via em que o carro está é seguida para a frente
 * pelo próprio mapa (para a curva e o "lento em 400 m"), sem consulta nenhuma.
 *
 * Substitui a consulta por trecho da v95 (Flow Segment Data), que em 15/12 disparou: perto do fim de uma avenida ela
 * consultava a cada segundo (de 6 para 166 consultas em pouco mais de um minuto). Aqui: no máximo um lote a cada 10 s, o
 * trânsito a cada 2 minutos (parado, 4), até 4.000 pedaços por dia e 150.000 por mês (o grátis do TomTom é por mês).
 *
 * Os pedaços ficam só na memória enquanto o app está aberto: as regras do TomTom não deixam montar uma base de mapa com
 * os dados dele. A chave fica só no aparelho e nunca vai para o registro (as URLs não são anotadas).
 */
object MapaRuas {
    private const val TAG = "mapa"

    /** O zoom dos pedaços: uns 1,2 km de lado perto da linha do equador. */
    const val ZOOM = 15
    private const val RAIO = 6378137.0
    private const val MUNDO = 2 * PI * RAIO

    /** O que entra na vista, no referencial do carro (metros): à frente, atrás e para cada lado. */
    const val FRENTE_M = 650.0
    const val ATRAS_M = 60.0
    const val LADO_M = 420.0
    /** A via do carro é seguida até aqui à frente (a curva e o trânsito). */
    const val NOSSA_M = 900.0

    private const val TRANSITO_MS = 120_000L
    private const val TRANSITO_PARADO_MS = 240_000L
    /** v110: a largura (para cada lado) do caminho em que o trânsito é baixado. */
    internal const val TRANSITO_LADO_M = 200.0
    /** Trânsito mais velho que isso (sem internet) não pinta mais as ruas. */
    private const val TRANSITO_VELHO_MS = 10 * 60_000L
    private const val ENTRE_LOTES_MS = 10_000L
    private const val MAX_LOTE = 10
    const val LIMITE_DIA = 4_000
    const val LIMITE_MES = 150_000
    private const val MAX_MAPAS = 30
    private const val MAX_TRANSITOS = 16

    const val SEM_CHAVE = "Cole a chave do TomTom em Configurações para ver as ruas e o trânsito."
    const val MAPA_RECUSADO = "O TomTom recusou o mapa: confira se o Map Display API está na chave."
    const val TRANSITO_RECUSADO = "sem trânsito: confira o Traffic API na chave"
    const val LIMITE = "Acabaram os pedaços de mapa de hoje: amanhã volta."
    const val BAIXANDO = "Baixando as ruas por perto..."
    const val PARADO = "Ande um pouco para eu saber o sentido."
    const val SEM_INTERNET = "Sem internet agora: as ruas voltam quando a conexão voltar."

    // ---------- os dados ----------

    /** Uma via do mapa, em metros de Mercator (x para leste, y para o norte), intercalados: x0, y0, x1, y1... */
    class Via(val pts: DoubleArray, val classe: Int, val nome: String?, val mao: Int) {
        val minX: Double
        val minY: Double
        val maxX: Double
        val maxY: Double

        init {
            var a = Double.MAX_VALUE
            var b = Double.MAX_VALUE
            var c = -Double.MAX_VALUE
            var d = -Double.MAX_VALUE
            for (i in 0 until pts.size / 2) {
                a = minOf(a, pts[2 * i])
                b = minOf(b, pts[2 * i + 1])
                c = maxOf(c, pts[2 * i])
                d = maxOf(d, pts[2 * i + 1])
            }
            minX = a
            minY = b
            maxX = c
            maxY = d
        }
    }

    /** Um trecho do trânsito, no mesmo formato, com o nível e a classe da via (para a largura da faixa colorida). */
    class Fluxo(val pts: DoubleArray, val nivel: Transito.Nivel?, val classe: Int)

    internal class Pedaco<T>(val itens: List<T>, val em: Long)

    /** Uma via vista do carro: x para a direita e z para a frente (metros); o carro está em (0, 0). */
    class ViaCarro(val xs: DoubleArray, val zs: DoubleArray, val classe: Int, val nome: String?, val mao: Int)

    /** Um trecho do trânsito visto do carro. */
    class FluxoCarro(val xs: DoubleArray, val zs: DoubleArray, val nivel: Transito.Nivel, val classe: Int)

    /** A via em que o carro está, seguida para a frente: a linha do meio (começa no carro), o trânsito e a curva. */
    class Nossa(
        val xs: DoubleArray,
        val zs: DoubleArray,
        val maoUnica: Boolean,
        val nome: String?,
        val marcas: List<Transito.Marca>,
        val curva: Transito.Curva?,
    )

    /**
     * O que a tela desenha. [status] = um aviso no lugar do mapa (sem a chave, chave recusada...); [aviso] = um recado
     * pequeno embaixo, com o mapa aparecendo (sem o trânsito).
     */
    class Vista(
        val status: String?,
        val vias: List<ViaCarro> = emptyList(),
        val fluxos: List<FluxoCarro> = emptyList(),
        val nossa: Nossa? = null,
        val aviso: String? = null,
        /** v130: a rota aberta no próprio Jarvis, vista do carro; null = sem rota (aí vale a [nossa] via). */
        val rota: RotaNaVista? = null,
        /** v130: as linhas com nome, quando vêm separadas das vias (o mapa aberto da rota). */
        val nomeadas: List<ViaCarro> = vias,
    ) {
        /**
         * v110 (auditoria EST-05): as vias na ordem do desenho (as menores primeiro, as maiores por cima; na mesma classe, a
         * ordem de sempre), separadas uma vez só: o desenho passa uma vez pela lista (antes passava cinco, uma por classe).
         */
        val paraDesenhar: List<ViaCarro> by lazy { vias.sortedByDescending { it.classe } }
    }

    // ---------- o estado ----------

    @Volatile private var mapas: Map<Long, Pedaco<Via>> = emptyMap()
    @Volatile private var transitos: Map<Long, Pedaco<Fluxo>> = emptyMap()
    @Volatile private var posicao: DoubleArray? = null
    @Volatile private var rumo: Double? = null
    @Volatile private var baixando = false
    @Volatile private var ultimoLote = -ENTRE_LOTES_MS
    @Volatile private var tentarDepois = 0L
    @Volatile private var aviso: String? = null
    /** A chave que o TomTom recusou para o mapa (nas duas versões) ou para o trânsito: outra chave colada tenta de novo. */
    @Volatile private var mapaRecusado: String? = null
    @Volatile private var transitoRecusado: String? = null
    /** O mapa veio pela versão Orbis (a de antes recusou). */
    @Volatile private var orbis = false
    @Volatile private var orbisTentado = false
    @Volatile private var versao = 0
    @Volatile private var ultimaVista: Vista? = null
    @Volatile private var ultimaChave = ""
    @Volatile private var primeiroMapaAnotado = false
    @Volatile private var primeiroTransitoAnotado = false
    @Volatile private var anotadoEm = -10 * 60_000L
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "mapa-ruas").apply { isDaemon = true } }

    /** v110: a linha que monta a vista (separada da que baixa os pedaços: um download lento não atrasa o mapa na tela). */
    private val execVista = Executors.newSingleThreadExecutor { r -> Thread(r, "mapa-vista").apply { isDaemon = true } }

    /** O mapa está aparecendo: a aba Estrada aberta, no modo mapa. */
    fun aparecendo(ctx: Context): Boolean =
        KeepAlive.screenVisible && Abas.current == Abas.ESTRADA && Config(ctx).estradaMapa

    /**
     * Uma posição nova (da plaquinha de velocidade, [Limite.onLocation], a cada 1 ou 2 s com a aba Estrada aberta), com o
     * rumo do carro (null parado). Baixa os pedaços que faltam e o trânsito velho, em lotes.
     */
    fun onLocation(ctx: Context, lat: Double, lon: Double, heading: Double?, kmh: Double) {
        if (!aparecendo(ctx)) return
        posicao = doubleArrayOf(lat, lon)
        if (heading != null && kmh >= 4.0) rumo = heading
        // v130: com uma rota aberta no Jarvis, as ruas vêm do mapa aberto ([MapaAberto]): nenhum pedido ao TomTom, que não
        // deixa usar o mapa dele para guiar
        if (Navegador.ativo) return
        val key = Config(ctx).tomtomKey
        if (key.isBlank() || key == mapaRecusado) return
        val h = rumo ?: return
        val now = SystemClock.elapsedRealtime()
        if (baixando || now < tentarDepois) return
        val precisa = pedacosDaVista(lat, lon, h)
        val m = mapas
        val t = transitos
        val faltaMapa = precisa.filter { it !in m }
        val idade = if (kmh >= 4.0) TRANSITO_MS else TRANSITO_PARADO_MS
        // v110 (auditoria EST-11): o trânsito só dos pedaços no caminho (a faixa de 200 m para cada lado, à frente), e não de
        // todos os da vista: é o que vira as marcas da nossa via e os fluxos por perto
        val caminho = pedacosDaVista(lat, lon, h, lado = TRANSITO_LADO_M).toSet()
        val faltaTransito = if (key == transitoRecusado) emptyList()
        else precisa.filter { k -> k in caminho && (t[k]?.let { now - it.em >= idade } ?: true) }
        if (faltaMapa.isEmpty() && faltaTransito.isEmpty()) return
        // no máximo um lote a cada 10 s; o pedaço em que o carro está, se faltar, sai na hora
        val aqui = chave(ZOOM, pedacoX(mercX(lon), ZOOM), pedacoY(mercY(lat), ZOOM))
        if (now - ultimoLote < ENTRE_LOTES_MS && aqui !in faltaMapa) return
        val n = minOf(MAX_LOTE, faltaMapa.size + faltaTransito.size)
        if (!podeBaixar(ctx, n)) {
            if (aviso != LIMITE) Registro.w(TAG, "parei de baixar pedaços: chegou no limite (${contagem(ctx)})")
            aviso = LIMITE
            return
        }
        baixando = true
        ultimoLote = now
        val app = ctx.applicationContext
        exec.execute {
            try {
                lote(app, key, faltaMapa, faltaTransito)
            } catch (e: IOException) {
                // sem internet (o 4G do carro caiu, um túnel): tenta de novo em meio minuto
                if (aviso != SEM_INTERNET) Registro.w(TAG, "sem internet para o TomTom: ${e.javaClass.simpleName}")
                aviso = SEM_INTERNET
                tentarDepois = SystemClock.elapsedRealtime() + 30_000L
            } catch (e: Exception) {
                Registro.w(TAG, "os pedaços do TomTom falharam: ${e.javaClass.simpleName}")
                tentarDepois = SystemClock.elapsedRealtime() + 30_000L
            } finally {
                baixando = false
            }
        }
    }

    /** Baixa um lote: os pedaços de mapa que faltam (os mais perto primeiro) e depois o trânsito. */
    private fun lote(app: Context, key: String, faltaMapa: List<Long>, faltaTransito: List<Long>) {
        var feitos = 0
        var novosMapas = 0
        var novosTransitos = 0
        for (t in faltaMapa) {
            if (feitos >= MAX_LOTE) break
            val (z, x, y) = partes(t)
            var r = baixar(urlMapa(key, z, x, y, orbis))
            contar(app)
            feitos++
            if (r.first in setOf(400, 403, 404) && !orbis && !orbisTentado) {
                // a versão de antes recusou: tenta a Orbis uma vez
                orbisTentado = true
                Registro.w(TAG, "o mapa do TomTom respondeu ${r.first}; tento a versão Orbis")
                r = baixar(urlMapa(key, z, x, y, true))
                contar(app)
                feitos++
                if (r.first == 200) {
                    orbis = true
                    Registro.i(TAG, "o mapa veio pela versão Orbis do TomTom")
                }
            }
            when (r.first) {
                200 -> {
                    val camadas = lerMvt(r.second!!)
                    val vias = viasDe(camadas, z, x, y)
                    if (!primeiroMapaAnotado) {
                        primeiroMapaAnotado = true
                        Registro.i(TAG, "primeiro pedaço do mapa: " + resumoCamadas(camadas) + "; " + resumoVias(vias))
                    }
                    guardarMapa(t, vias)
                    novosMapas++
                    if (aviso == SEM_INTERNET || aviso == LIMITE) aviso = null
                }
                403 -> {
                    mapaRecusado = key
                    Registro.w(TAG, "o TomTom recusou o mapa (403)")
                    return
                }
                429 -> {
                    tentarDepois = SystemClock.elapsedRealtime() + 5 * 60_000L
                    Registro.w(TAG, "o TomTom pediu para esperar (429)")
                    return
                }
                else -> Registro.w(TAG, "o mapa do TomTom respondeu ${r.first}")
            }
        }
        for (t in faltaTransito) {
            if (feitos >= MAX_LOTE) break
            val (z, x, y) = partes(t)
            val r = baixar(urlTransito(key, z, x, y))
            contar(app)
            feitos++
            when (r.first) {
                200 -> {
                    val fluxos = fluxosDe(lerMvt(r.second!!), z, x, y)
                    if (!primeiroTransitoAnotado) {
                        primeiroTransitoAnotado = true
                        Registro.i(TAG, "primeiro pedaço do trânsito: " + resumoFluxos(fluxos))
                    }
                    guardarTransito(t, fluxos)
                    novosTransitos++
                }
                403 -> {
                    transitoRecusado = key
                    Registro.w(TAG, "o TomTom recusou o trânsito (403)")
                    break
                }
                429 -> {
                    tentarDepois = SystemClock.elapsedRealtime() + 5 * 60_000L
                    Registro.w(TAG, "o TomTom pediu para esperar (429)")
                    break
                }
                else -> Registro.w(TAG, "o trânsito do TomTom respondeu ${r.first}")
            }
        }
        if (novosMapas + novosTransitos > 0) versao++
        val now = SystemClock.elapsedRealtime()
        if (now - anotadoEm >= 5 * 60_000L) {
            anotadoEm = now
            Registro.i(TAG, "pedaços: $novosMapas de mapa e $novosTransitos de trânsito neste lote; ${contagem(app)}; ${memoria()}")
        }
    }

    /**
     * v97: a memória do app com o mapa (em 15/12 subiu de 145 para 320 MB em 5 minutos com o mapa na tela): a parte do
     * Java, a nativa e a dos gráficos, para ver de onde vem se subir de novo.
     */
    private fun memoria(): String = try {
        val mi = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(mi)
        fun mb(k: String) = (mi.getMemoryStat(k)?.toIntOrNull() ?: 0) / 1024
        "memória: Java ${mb("summary.java-heap")} MB, nativa ${mb("summary.native-heap")} MB, gráficos ${mb("summary.graphics")} MB, " +
            "total ${mi.totalPss / 1024} MB; mapas ${mapas.size}, trânsitos ${transitos.size}"
    } catch (e: Throwable) {
        "memória: ?"
    }

    /** A vista para a tela agora (as ruas guardadas, vistas de onde o carro está); com uma rota aberta, a dela. */
    fun vista(ctx: Context): Vista {
        if (Navegador.ativo) return Navegador.vista()
        val key = Config(ctx).tomtomKey
        if (key.isBlank()) return Vista(SEM_CHAVE)
        if (key == mapaRecusado) return Vista(MAPA_RECUSADO)
        val p = posicao
        val h = rumo
        if (p == null || h == null) return Vista(aviso ?: PARADO)
        val m = mapas
        if (m.isEmpty()) return Vista(aviso ?: BAIXANDO)
        val now = SystemClock.elapsedRealtime()
        val nota = if (key == transitoRecusado) TRANSITO_RECUSADO else if (aviso == SEM_INTERNET) "sem internet: o trânsito volta quando a conexão voltar" else null
        val ck = "${p[0]},${p[1]},$h,$versao,${now / 60_000L},$nota"
        val prev = ultimaVista
        if (prev != null && ck == ultimaChave) return prev
        // a primeira vista é montada na hora (a tela não fica sem mapa); as seguintes, na linha do mapa
        if (prev == null) {
            val vias = m.values.flatMap { it.itens }
            val tr = transitos.values.filter { now - it.em < TRANSITO_VELHO_MS }.flatMap { it.itens }
            val v = montarVista(p[0], p[1], h, vias, tr, nota)
            ultimaVista = v
            ultimaChave = ck
            return v
        }
        // v110 (auditoria EST-05): com a posição nova (1 a 2 s andando), a vista nova é montada na linha do mapa e a tela
        // segue com a anterior até ela ficar pronta (antes era montada na linha da tela, a cada leitura do painel)
        // v118 (auditoria EST-05, que ficou pela metade): as listas de vias e de trânsito também são juntadas lá, e só quando
        // uma vista nova vai mesmo ser montada (antes eram juntadas na linha da tela a cada chamada)
        if (!montando) {
            montando = true
            try {
                execVista.execute {
                    try {
                        val vias = m.values.flatMap { it.itens }
                        val tr = transitos.values.filter { now - it.em < TRANSITO_VELHO_MS }.flatMap { it.itens }
                        val v = montarVista(p[0], p[1], h, vias, tr, nota)
                        ultimaVista = v
                        ultimaChave = ck
                    } catch (e: Throwable) {
                        Falhas.anota("mapa: montar a vista", e)
                    } finally {
                        montando = false
                    }
                }
            } catch (e: Throwable) {
                montando = false
            }
        }
        return prev
    }

    /** Uma vista nova está sendo montada na linha do mapa. */
    @Volatile private var montando = false

    // ---------- a vista (sem Android: os testes usam direto) ----------

    /**
     * Monta a vista de [lat], [lon] olhando para [heading]: as vias e o trânsito no referencial do carro e a via em que
     * ele está. Com a via achada, a vista gira para a direção dela (até 30 graus de diferença: troca de faixa, o GPS
     * balançando) e anda para o lado até o meio dela: o carro fica na faixa dele.
     */
    internal fun montarVista(lat: Double, lon: Double, heading: Double, vias: List<Via>, fluxos: List<Fluxo>, nota: String? = null): Vista {
        val k = cos(Math.toRadians(lat))
        val cx = mercX(lon)
        val cy = mercY(lat)
        // as vias perto do carro, para achar a via dele com o rumo do GPS
        val perto = transformar(vias, cx, cy, k, heading, 0.0, 80.0, 80.0, 80.0)
        val achou = acharNossa(perto)
        var h = heading
        var dx = 0.0
        if (achou != null && achou.xs.size >= 2) {
            val ang = angulo(achou.xs, achou.zs)
            if (abs(ang) <= 30.0) {
                h = (heading + ang + 360.0) % 360.0
                // depois de girar, o ponto da via no carro: anda para o lado até ele
                val r = Math.toRadians(ang)
                dx = achou.xs[0] * cos(r) - achou.zs[0] * sin(r)
            } else {
                dx = achou.xs[0]
            }
        }
        val todas = transformar(vias, cx, cy, k, h, dx, FRENTE_M + 350.0, ATRAS_M + 60.0, LADO_M + 120.0)
        val cadeia = acharNossa(todas)
        val viasCarro = todas.filter { v -> v.zs.maxOrNull()!! >= -ATRAS_M - 60.0 && v.zs.minOrNull()!! <= FRENTE_M + 100.0 }
        val fluxosCarro = transformarFluxos(fluxos, cx, cy, k, h, dx)
        val nossa = cadeia?.let { c ->
            val marcas = marcasDe(c.xs, c.zs, fluxosCarro)
            Nossa(c.xs, c.zs, c.mao != 0, c.nome, marcas, Transito.curva(c.xs, c.zs))
        }
        return Vista(null, viasCarro, fluxosCarro.filter { f -> f.zs.maxOrNull()!! >= -ATRAS_M && f.zs.minOrNull()!! <= FRENTE_M + 100.0 }, nossa, nota)
    }

    /** O ângulo (graus, positivo para a direita) dos primeiros 30 m da linha. */
    private fun angulo(xs: DoubleArray, zs: DoubleArray): Double {
        var i = 1
        var acc = 0.0
        while (i < xs.size - 1) {
            acc += hypot(xs[i] - xs[i - 1], zs[i] - zs[i - 1])
            if (acc >= 30.0) break
            i++
        }
        return Math.toDegrees(atan2(xs[i] - xs[0], zs[i] - zs[0]))
    }

    /**
     * As vias no referencial do carro (girado para [heading], andado [dx] metros para o lado), só as que passam perto da
     * vista: até [frente] à frente, [atras] atrás e [lado] para cada lado.
     */
    internal fun transformar(
        vias: List<Via>, cx: Double, cy: Double, k: Double, heading: Double, dx: Double,
        frente: Double, atras: Double, lado: Double,
    ): List<ViaCarro> {
        val hr = Math.toRadians(heading)
        val sh = sin(hr)
        val ch = cos(hr)
        val alcance = maxOf(frente, lado, atras) / k
        val out = ArrayList<ViaCarro>()
        for (v in vias) {
            if (v.maxX < cx - alcance || v.minX > cx + alcance || v.maxY < cy - alcance || v.minY > cy + alcance) continue
            val n = v.pts.size / 2
            val xs = DoubleArray(n)
            val zs = DoubleArray(n)
            var minX = Double.MAX_VALUE
            var maxX = -Double.MAX_VALUE
            var minZ = Double.MAX_VALUE
            var maxZ = -Double.MAX_VALUE
            for (i in 0 until n) {
                val e = (v.pts[2 * i] - cx) * k
                val no = (v.pts[2 * i + 1] - cy) * k
                val z = e * sh + no * ch
                val x = e * ch - no * sh - dx
                xs[i] = x
                zs[i] = z
                minX = minOf(minX, x); maxX = maxOf(maxX, x); minZ = minOf(minZ, z); maxZ = maxOf(maxZ, z)
            }
            // pela caixa da via: uma rua comprida, com as duas pontas fora da vista, passa no meio dela
            if (maxZ >= -atras && minZ <= frente && maxX >= -lado && minX <= lado) out += ViaCarro(xs, zs, v.classe, v.nome, v.mao)
        }
        return out
    }

    private fun transformarFluxos(fluxos: List<Fluxo>, cx: Double, cy: Double, k: Double, heading: Double, dx: Double): List<FluxoCarro> {
        val hr = Math.toRadians(heading)
        val sh = sin(hr)
        val ch = cos(hr)
        val out = ArrayList<FluxoCarro>()
        for (f in fluxos) {
            val nivel = f.nivel ?: continue
            val n = f.pts.size / 2
            val xs = DoubleArray(n)
            val zs = DoubleArray(n)
            var minX = Double.MAX_VALUE
            var maxX = -Double.MAX_VALUE
            var minZ = Double.MAX_VALUE
            var maxZ = -Double.MAX_VALUE
            for (i in 0 until n) {
                val e = (f.pts[2 * i] - cx) * k
                val no = (f.pts[2 * i + 1] - cy) * k
                val z = e * sh + no * ch
                val x = e * ch - no * sh - dx
                xs[i] = x
                zs[i] = z
                minX = minOf(minX, x); maxX = maxOf(maxX, x); minZ = minOf(minZ, z); maxZ = maxOf(maxZ, z)
            }
            if (maxZ >= -ATRAS_M - 60.0 && minZ <= NOSSA_M + 50.0 && maxX >= -LADO_M - 120.0 && minX <= LADO_M + 120.0) {
                out += FluxoCarro(xs, zs, nivel, f.classe)
            }
        }
        return out
    }

    /** A via do carro seguida para a frente: a linha (começa no ponto da via no carro), a mão, o nome e a classe. */
    internal class Cadeia(val xs: DoubleArray, val zs: DoubleArray, val mao: Int, val nome: String?, val classe: Int)

    /**
     * A via em que o carro está: o pedaço de via a até 20 m do carro na direção em que ele anda (até 50 graus de
     * diferença; numa mão única, a contramão só se não houver outra). Depois segue pela continuação (a mesma via no
     * pedaço vizinho, ou a próxima no cruzamento, até 40 graus de curva, com preferência pelo mesmo nome) até 900 m.
     */
    internal fun acharNossa(vias: List<ViaCarro>): Cadeia? {
        var best = Double.MAX_VALUE
        var bv = -1
        var bi = -1
        var bt = 0.0
        var brev = false
        for ((vi, v) in vias.withIndex()) {
            for (i in 0 until v.xs.size - 1) {
                val ax = v.xs[i]
                val az = v.zs[i]
                val sx = v.xs[i + 1] - ax
                val sz = v.zs[i + 1] - az
                val l2 = sx * sx + sz * sz
                if (l2 < 1e-6) continue
                val t = (-(ax * sx + az * sz) / l2).coerceIn(0.0, 1.0)
                val d = hypot(ax + t * sx, az + t * sz)
                if (d > 20.0) continue
                val ang = abs(Math.toDegrees(atan2(sx, sz)))
                val rev = ang > 90.0
                val dev = if (rev) 180.0 - ang else ang
                if (dev > 50.0) continue
                val contramao = (v.mao == 1 && rev) || (v.mao == -1 && !rev)
                val score = d + dev * 0.2 + (if (contramao) 15.0 else 0.0)
                if (score < best) {
                    best = score
                    bv = vi
                    bi = i
                    bt = t
                    brev = rev
                }
            }
        }
        if (bv < 0) return null
        val v = vias[bv]
        val xs = ArrayList<Double>()
        val zs = ArrayList<Double>()
        xs += v.xs[bi] + bt * (v.xs[bi + 1] - v.xs[bi])
        zs += v.zs[bi] + bt * (v.zs[bi + 1] - v.zs[bi])
        // sem repetir o ponto (o carro em cima de um ponto da via dava dois pontos iguais no começo)
        fun junta(x: Double, z: Double) {
            if (hypot(x - xs[xs.size - 1], z - zs[zs.size - 1]) > 0.5) {
                xs += x
                zs += z
            }
        }
        if (!brev) for (j in bi + 1 until v.xs.size) junta(v.xs[j], v.zs[j]) else for (j in bi downTo 0) junta(v.xs[j], v.zs[j])
        var total = comprimento(xs, zs)
        var guarda = 0
        while (total < NOSSA_M && guarda++ < 20) {
            val n = xs.size
            if (n < 2) break
            val ex = xs[n - 1]
            val ez = zs[n - 1]
            // a direção do fim (pelo pedaço de uns 10 m antes do fim)
            var j = n - 2
            while (j > 0 && hypot(ex - xs[j], ez - zs[j]) < 10.0) j--
            val dir = atan2(ex - xs[j], ez - zs[j])
            var cbest = Double.MAX_VALUE
            var cv = -1
            var ci = -1
            var ct = 0.0
            var crev = false
            for ((wi, w) in vias.withIndex()) {
                for (i in 0 until w.xs.size - 1) {
                    val ax = w.xs[i]
                    val az = w.zs[i]
                    val sx = w.xs[i + 1] - ax
                    val sz = w.zs[i + 1] - az
                    val l2 = sx * sx + sz * sz
                    if (l2 < 1e-6) continue
                    val t = (((ex - ax) * sx + (ez - az) * sz) / l2).coerceIn(0.0, 1.0)
                    val d = hypot(ax + t * sx - ex, az + t * sz - ez)
                    if (d > 8.0) continue
                    val a = atan2(sx, sz)
                    val devF = abs(Transito.dif(Math.toDegrees(a), Math.toDegrees(dir)))
                    val rev = devF > 90.0
                    val dev = if (rev) 180.0 - devF else devF
                    if (dev > 40.0) continue
                    // tem que seguir para a frente: pelo menos 5 m de via depois do ponto
                    val resto = if (!rev) (1 - t) * Math.sqrt(l2) + comprimentoDe(w, i + 1, w.xs.size - 1)
                    else t * Math.sqrt(l2) + comprimentoDe(w, 0, i)
                    if (resto < 5.0) continue
                    val mesmoNome = v.nome != null && w.nome == v.nome
                    val score = d + dev * 0.3 + (if (mesmoNome) 0.0 else 8.0)
                    if (score < cbest) {
                        cbest = score
                        cv = wi
                        ci = i
                        ct = t
                        crev = rev
                    }
                }
            }
            if (cv < 0) break
            val w = vias[cv]
            val antes = xs.size
            fun add(x: Double, z: Double) {
                // só pontos que andam para a frente (a parte repetida da via no pedaço vizinho fica de fora)
                val lx = xs[xs.size - 1]
                val lz = zs[xs.size - 1]
                if ((x - lx) * sin(dir) + (z - lz) * cos(dir) > 0.5) {
                    xs += x
                    zs += z
                }
            }
            add(w.xs[ci] + ct * (w.xs[ci + 1] - w.xs[ci]), w.zs[ci] + ct * (w.zs[ci + 1] - w.zs[ci]))
            if (!crev) for (q in ci + 1 until w.xs.size) add(w.xs[q], w.zs[q]) else for (q in ci downTo 0) add(w.xs[q], w.zs[q])
            if (xs.size == antes) break
            val novo = comprimento(xs, zs)
            if (novo - total < 5.0) break
            total = novo
        }
        return Cadeia(xs.toDoubleArray(), zs.toDoubleArray(), v.mao, v.nome, v.classe)
    }

    private fun comprimento(xs: List<Double>, zs: List<Double>): Double {
        var s = 0.0
        for (i in 1 until xs.size) s += hypot(xs[i] - xs[i - 1], zs[i] - zs[i - 1])
        return s
    }

    private fun comprimentoDe(w: ViaCarro, de: Int, ate: Int): Double {
        var s = 0.0
        for (i in de + 1..ate) s += hypot(w.xs[i] - w.xs[i - 1], w.zs[i] - w.zs[i - 1])
        return s
    }

    /**
     * O trânsito ao longo da nossa via: a cada 10 m, o trecho de trânsito mais perto (até 12 m) na mesma direção (ou ao
     * contrário, que o TomTom não garante o sentido do desenho), com preferência pelo lado direito (a nossa mão). Os
     * pontos seguidos com o mesmo nível viram uma marca (de onde a onde, a partir do carro).
     */
    internal fun marcasDe(xs: DoubleArray, zs: DoubleArray, fluxos: List<FluxoCarro>): List<Transito.Marca> {
        if (xs.size < 2 || fluxos.isEmpty()) return emptyList()
        // os trechos perto da via (a caixa dela com 30 m de folga)
        var minX = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var minZ = Double.MAX_VALUE
        var maxZ = -Double.MAX_VALUE
        for (i in xs.indices) {
            minX = minOf(minX, xs[i]); maxX = maxOf(maxX, xs[i]); minZ = minOf(minZ, zs[i]); maxZ = maxOf(maxZ, zs[i])
        }
        val perto = fluxos.filter { f ->
            f.xs.indices.any { i -> f.xs[i] in minX - 30.0..maxX + 30.0 && f.zs[i] in minZ - 30.0..maxZ + 30.0 }
        }
        if (perto.isEmpty()) return emptyList()
        val niveis = ArrayList<Transito.Nivel?>()
        val passo = 10.0
        var s = 0.0
        var i = 0
        var feito = 0.0
        // anda pela linha de 10 em 10 m
        while (i < xs.size - 1) {
            val sx = xs[i + 1] - xs[i]
            val sz = zs[i + 1] - zs[i]
            val len = hypot(sx, sz)
            if (len < 1e-6) {
                i++
                continue
            }
            while (s <= feito + len) {
                val f = (s - feito) / len
                val px = xs[i] + f * sx
                val pz = zs[i] + f * sz
                niveis += nivelPerto(px, pz, sx / len, sz / len, perto)
                s += passo
            }
            feito += len
            i++
        }
        val out = ArrayList<Transito.Marca>()
        var ini = 0
        for (q in 1..niveis.size) {
            if (q == niveis.size || niveis[q] != niveis[ini]) {
                out += Transito.Marca(ini * passo, q * passo, niveis[ini])
                ini = q
            }
        }
        return out
    }

    private fun nivelPerto(px: Double, pz: Double, ux: Double, uz: Double, fluxos: List<FluxoCarro>): Transito.Nivel? {
        var best = Double.MAX_VALUE
        var nivel: Transito.Nivel? = null
        for (f in fluxos) {
            for (i in 0 until f.xs.size - 1) {
                val ax = f.xs[i]
                val az = f.zs[i]
                val sx = f.xs[i + 1] - ax
                val sz = f.zs[i + 1] - az
                val l2 = sx * sx + sz * sz
                if (l2 < 1e-6) continue
                val t = (((px - ax) * sx + (pz - az) * sz) / l2).coerceIn(0.0, 1.0)
                val qx = ax + t * sx
                val qz = az + t * sz
                val d = hypot(qx - px, qz - pz)
                if (d > 12.0) continue
                val l = Math.sqrt(l2)
                val cosA = (sx * ux + sz * uz) / l
                if (abs(cosA) < 0.64) continue // mais de 50 graus de diferença
                // do lado direito da nossa via (a nossa mão): a normal para a direita é (uz, -ux)
                val lado = (qx - px) * uz - (qz - pz) * ux
                val score = d + (if (cosA > 0) 0.0 else 5.0) + (if (lado >= -0.5) 0.0 else 3.0)
                if (score < best) {
                    best = score
                    nivel = f.nivel
                }
            }
        }
        return nivel
    }

    // ---------- os pedaços ----------

    internal fun mercX(lon: Double) = RAIO * Math.toRadians(lon)
    internal fun mercY(lat: Double) = RAIO * ln(tan(PI / 4 + Math.toRadians(lat) / 2))
    internal fun lonDe(mx: Double) = Math.toDegrees(mx / RAIO)
    internal fun latDe(my: Double) = Math.toDegrees(2 * atan(exp(my / RAIO)) - PI / 2)
    internal fun tamanho(z: Int) = MUNDO / (1 shl z)
    internal fun pedacoX(mx: Double, z: Int) = floor((mx + MUNDO / 2) / tamanho(z)).toInt().coerceIn(0, (1 shl z) - 1)
    internal fun pedacoY(my: Double, z: Int) = floor((MUNDO / 2 - my) / tamanho(z)).toInt().coerceIn(0, (1 shl z) - 1)
    internal fun chave(z: Int, x: Int, y: Int): Long = (z.toLong() shl 50) or (x.toLong() shl 25) or y.toLong()
    internal fun partes(k: Long) = Triple((k ushr 50).toInt(), ((k ushr 25) and 0x1FFFFFF).toInt(), (k and 0x1FFFFFF).toInt())

    /** Os pedaços que a vista de [lat], [lon] olhando para [heading] precisa, do mais perto do carro para o mais longe. */
    internal fun pedacosDaVista(
        lat: Double, lon: Double, heading: Double, lado: Double = LADO_M, zoom: Int = ZOOM, frente: Double = FRENTE_M, atras: Double = ATRAS_M,
    ): List<Long> {
        val k = cos(Math.toRadians(lat))
        val cx = mercX(lon)
        val cy = mercY(lat)
        val hr = Math.toRadians(heading)
        val sh = sin(hr)
        val ch = cos(hr)
        var minX = Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE
        val atrasLado = minOf(160.0 * atras / ATRAS_M, lado)
        for ((x, z) in listOf(-lado to frente, lado to frente, -atrasLado to -atras, atrasLado to -atras)) {
            val e = x * ch + z * sh
            val n = -x * sh + z * ch
            val mx = cx + e / k
            val my = cy + n / k
            minX = minOf(minX, mx); minY = minOf(minY, my); maxX = maxOf(maxX, mx); maxY = maxOf(maxY, my)
        }
        val s = tamanho(zoom)
        val out = ArrayList<Pair<Long, Double>>()
        for (tx in pedacoX(minX, zoom)..pedacoX(maxX, zoom)) for (ty in pedacoY(maxY, zoom)..pedacoY(minY, zoom)) {
            val mx = -MUNDO / 2 + (tx + 0.5) * s
            val my = MUNDO / 2 - (ty + 0.5) * s
            out += chave(zoom, tx, ty) to hypot(mx - cx, my - cy)
        }
        return out.sortedBy { it.second }.map { it.first }
    }

    private fun urlMapa(key: String, z: Int, x: Int, y: Int, orbis: Boolean): String {
        val k = URLEncoder.encode(key, "UTF-8")
        return if (orbis) "https://api.tomtom.com/maps/orbis/display/vector/tile/$z/$x/$y.pbf?apiVersion=2&key=$k"
        else "https://api.tomtom.com/map/2/tile/basic/$z/$x/$y.pbf?key=$k&view=Unified"
    }

    private fun urlTransito(key: String, z: Int, x: Int, y: Int): String =
        "https://api.tomtom.com/traffic/map/4/tile/flow/relative/$z/$x/$y.pbf?key=${URLEncoder.encode(key, "UTF-8")}"

    /** Um pedido ao TomTom: o código da resposta e o corpo (só com 200). Sem anotar a URL (tem a chave e o lugar). */
    /** v112 (auditoria COD-18): pelo cliente compartilhado do app ([Net]), como os outros pedidos à internet. */
    private fun baixar(url: String): Pair<Int, ByteArray?> {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", "JarvisCarro/1.0").build()
        Net.client(callTimeoutSeconds = 20L, readTimeoutSeconds = 10L).newCall(req).execute().use { resp ->
            if (resp.code != 200) return resp.code to null
            val bytes = resp.body?.bytes() ?: return resp.code to null
            baixadosKb.addAndGet((bytes.size + 512L) / 1024L)
            return 200 to bytes
        }
    }

    private fun guardarMapa(t: Long, vias: List<Via>) {
        val m = LinkedHashMap(mapas)
        m.remove(t)
        m[t] = Pedaco(vias, SystemClock.elapsedRealtime())
        while (m.size > MAX_MAPAS) m.remove(m.keys.first())
        mapas = m
    }

    private fun guardarTransito(t: Long, fluxos: List<Fluxo>) {
        val m = LinkedHashMap(transitos)
        m.remove(t)
        m[t] = Pedaco(fluxos, SystemClock.elapsedRealtime())
        while (m.size > MAX_TRANSITOS) m.remove(m.keys.first())
        transitos = m
    }

    // ---------- quantos pedaços (o grátis do TomTom) ----------

    private fun hoje(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun contados(ctx: Context): Pair<Int, Int> {
        val p = Config.prefsOf(ctx)
        val dia = hoje()
        val d = if (p.getString("v96_pedacos_dia", "") == dia) p.getInt("v96_pedacos_dia_n", 0) else 0
        val m = if (p.getString("v96_pedacos_mes", "") == dia.take(7)) p.getInt("v96_pedacos_mes_n", 0) else 0
        return d to m
    }

    internal fun podeBaixar(ctx: Context, n: Int): Boolean {
        val (d, m) = contados(ctx)
        return d + n <= LIMITE_DIA && m + n <= LIMITE_MES
    }

    internal fun contar(ctx: Context) {
        val p = Config.prefsOf(ctx)
        val (d, m) = contados(ctx)
        val dia = hoje()
        p.edit().putString("v96_pedacos_dia", dia).putInt("v96_pedacos_dia_n", d + 1)
            .putString("v96_pedacos_mes", dia.take(7)).putInt("v96_pedacos_mes_n", m + 1).apply()
    }

    /** v106 (auditoria EST-11): quantos KB do TomTom desde que o app abriu (o registro passa a mostrar o tamanho, não só a quantidade). */
    private val baixadosKb = java.util.concurrent.atomic.AtomicLong(0L)

    internal fun contagem(ctx: Context): String {
        val (d, m) = contados(ctx)
        return "$d pedaços hoje e $m no mês (${baixadosKb.get()} KB baixados desde que o app abriu)"
    }

    // ---------- o formato dos pedaços (Mapbox Vector Tile, em protobuf) ----------

    /** Uma camada do pedaço. */
    internal class Camada(val nome: String, val extent: Int, val feicoes: List<Feicao>)

    /** Uma feição: o tipo (1 ponto, 2 linha, 3 área), as etiquetas e as linhas em coordenadas do pedaço (x0, y0, ...). */
    internal class Feicao(val tipo: Int, val tags: Map<String, Any?>, val linhas: List<IntArray>)

    /**
     * Lê um pedaço (aceita também o pedaço ainda em gzip). [so] (v130) = só as camadas com estes nomes: o mapa aberto traz
     * também prédios, rios e lojas, que aqui não servem e são a maior parte do pedaço.
     */
    internal fun lerMvt(bytes: ByteArray, so: Set<String>? = null): List<Camada> {
        val data = if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
        } else bytes
        val out = ArrayList<Camada>()
        val r = Pb(data, 0, data.size)
        while (r.mais()) {
            val tag = r.varint().toInt()
            if (tag ushr 3 == 3 && tag and 7 == 2) {
                val c = r.sub()
                if (so == null || nomeDa(c.copia()) in so) out += camada(c)
            } else {
                r.pular(tag and 7)
            }
        }
        return out
    }

    /** O nome de uma camada, sem ler o resto dela. */
    private fun nomeDa(r: Pb): String {
        while (r.mais()) {
            val tag = r.varint().toInt()
            if (tag ushr 3 == 1 && tag and 7 == 2) return r.string()
            r.pular(tag and 7)
        }
        return ""
    }

    private fun camada(r: Pb): Camada {
        var nome = ""
        var extent = 4096
        val feicoes = ArrayList<Pb>()
        val keys = ArrayList<String>()
        val values = ArrayList<Any?>()
        while (r.mais()) {
            val tag = r.varint().toInt()
            val campo = tag ushr 3
            val tipo = tag and 7
            when {
                campo == 1 && tipo == 2 -> nome = r.string()
                campo == 2 && tipo == 2 -> feicoes += r.sub()
                campo == 3 && tipo == 2 -> keys += r.string()
                campo == 4 && tipo == 2 -> values += valor(r.sub())
                campo == 5 && tipo == 0 -> extent = r.varint().toInt().takeIf { it > 0 } ?: 4096
                else -> r.pular(tipo)
            }
        }
        return Camada(nome, extent, feicoes.map { feicao(it, keys, values) })
    }

    private fun valor(r: Pb): Any? {
        var v: Any? = null
        while (r.mais()) {
            val tag = r.varint().toInt()
            when (tag ushr 3) {
                1 -> v = r.string()
                2 -> v = java.lang.Float.intBitsToFloat(r.fixed32()).toDouble()
                3 -> v = java.lang.Double.longBitsToDouble(r.fixed64())
                4, 5 -> v = r.varint()
                6 -> v = r.varint().let { (it ushr 1) xor -(it and 1L) }
                7 -> v = r.varint() != 0L
                else -> r.pular(tag and 7)
            }
        }
        return v
    }

    private fun feicao(r: Pb, keys: List<String>, values: List<Any?>): Feicao {
        var tipo = 0
        var tags = IntArray(0)
        var geom = IntArray(0)
        while (r.mais()) {
            val tag = r.varint().toInt()
            val campo = tag ushr 3
            val wire = tag and 7
            when {
                campo == 2 && wire == 2 -> tags = r.empacotados()
                campo == 3 && wire == 0 -> tipo = r.varint().toInt()
                campo == 4 && wire == 2 -> geom = r.empacotados()
                else -> r.pular(wire)
            }
        }
        val m = HashMap<String, Any?>()
        var i = 0
        while (i + 1 < tags.size) {
            val k = keys.getOrNull(tags[i])
            if (k != null) m[k] = values.getOrNull(tags[i + 1])
            i += 2
        }
        return Feicao(tipo, m, if (tipo == 2) linhas(geom) else emptyList())
    }

    /** As linhas da geometria: MoveTo (1) começa uma linha, LineTo (2) continua; os números são diferenças em zigue-zague. */
    internal fun linhas(g: IntArray): List<IntArray> {
        val out = ArrayList<IntArray>()
        var cur = Inteiros()
        var x = 0
        var y = 0
        var i = 0
        while (i < g.size) {
            val cmd = g[i] and 7
            val n = g[i] ushr 3
            i++
            when (cmd) {
                1, 2 -> repeat(n) {
                    if (i + 1 >= g.size) return out.also { if (cur.n >= 4) it += cur.array() }
                    x += zig(g[i])
                    y += zig(g[i + 1])
                    i += 2
                    if (cmd == 1) {
                        if (cur.n >= 4) out += cur.array()
                        cur = Inteiros()
                    }
                    cur.add(x)
                    cur.add(y)
                }
                7 -> {}
                else -> return out
            }
        }
        if (cur.n >= 4) out += cur.array()
        return out
    }

    private fun zig(n: Int) = (n ushr 1) xor -(n and 1)

    internal fun mercDe(linha: IntArray, z: Int, tx: Int, ty: Int, extent: Int): DoubleArray {
        val s = tamanho(z)
        val x0 = -MUNDO / 2 + tx * s
        val y0 = MUNDO / 2 - ty * s
        val out = DoubleArray(linha.size)
        for (i in 0 until linha.size / 2) {
            out[2 * i] = x0 + linha[2 * i].toDouble() / extent * s
            out[2 * i + 1] = y0 - linha[2 * i + 1].toDouble() / extent * s
        }
        return out
    }

    /** A classe da via para o desenho (0 a maior): rodovias, arteriais, coletoras, ligações e ruas; o resto fica de fora. */
    internal fun classeDe(categoria: String?): Int? = when (categoria) {
        "motorway", "motorway_link", "trunk", "trunk_link" -> 0
        "primary", "primary_link" -> 1
        "secondary", "secondary_link" -> 2
        "tertiary", "tertiary_link" -> 3
        "street" -> 4
        else -> null
    }

    /** A classe da via pelo tipo do trânsito do TomTom. */
    internal fun classeDoTipo(tipo: String?): Int = when (tipo) {
        "Motorway", "International road" -> 0
        "Major road" -> 1
        "Secondary road" -> 2
        "Connecting road", "Major local road" -> 3
        else -> 4
    }

    /** O nível pelo trânsito relativo (a velocidade de agora dividida pela de via livre), como na v95. */
    internal fun nivelDe(relativo: Double?, fechada: Boolean): Transito.Nivel? = when {
        fechada -> Transito.Nivel.FECHADO
        relativo == null -> null
        relativo >= 0.75 -> Transito.Nivel.LIVRE
        relativo >= 0.45 -> Transito.Nivel.LENTO
        else -> Transito.Nivel.PARADO
    }

    /** As vias de um pedaço de mapa (camada "roads": a mesma na versão de antes e na Orbis). */
    internal fun viasDe(camadas: List<Camada>, z: Int, tx: Int, ty: Int): List<Via> {
        val c = camadas.firstOrNull { it.nome == "roads" } ?: return emptyList()
        val out = ArrayList<Via>()
        for (f in c.feicoes) {
            if (f.tipo != 2) continue
            val classe = classeDe(f.tags["category"] as? String) ?: continue
            val nome = (f.tags["name"] as? String)?.takeIf { it.isNotBlank() }
            val mao = (f.tags["direction"] as? Number)?.toInt() ?: 0
            for (l in f.linhas) out += Via(mercDe(l, z, tx, ty, c.extent), classe, nome, mao)
        }
        return out
    }

    /** Os trechos de um pedaço de trânsito (camada "Traffic flow"). */
    internal fun fluxosDe(camadas: List<Camada>, z: Int, tx: Int, ty: Int): List<Fluxo> {
        val c = camadas.firstOrNull { it.nome == "Traffic flow" } ?: return emptyList()
        val out = ArrayList<Fluxo>()
        for (f in c.feicoes) {
            if (f.tipo != 2) continue
            val nivel = nivelDe((f.tags["traffic_level"] as? Number)?.toDouble(), f.tags["road_closure"] == true)
            val classe = classeDoTipo(f.tags["road_type"] as? String)
            for (l in f.linhas) out += Fluxo(mercDe(l, z, tx, ty, c.extent), nivel, classe)
        }
        return out
    }

    private fun resumoCamadas(camadas: List<Camada>): String =
        "camadas " + camadas.joinToString(", ") { "${it.nome} (${it.feicoes.size})" }

    private fun resumoVias(vias: List<Via>): String {
        val nomes = listOf("rodovias", "arteriais", "coletoras", "ligações", "ruas")
        val n = IntArray(5)
        for (v in vias) n[v.classe]++
        return "vias: " + nomes.indices.joinToString(", ") { "${nomes[it]} ${n[it]}" } + ", com nome ${vias.count { it.nome != null }}"
    }

    private fun resumoFluxos(fluxos: List<Fluxo>): String {
        val n = fluxos.groupingBy { it.nivel }.eachCount()
        return "${fluxos.size} trechos (livre ${n[Transito.Nivel.LIVRE] ?: 0}, lento ${n[Transito.Nivel.LENTO] ?: 0}, " +
            "parado ${n[Transito.Nivel.PARADO] ?: 0}, fechado ${n[Transito.Nivel.FECHADO] ?: 0}, sem dado ${n[null] ?: 0})"
    }

    /** Um leitor de protobuf, só com o que o formato dos pedaços usa. */
    internal class Pb(private val b: ByteArray, private var pos: Int, private val end: Int) {
        fun mais() = pos < end

        /** Outro leitor, do mesmo ponto. */
        fun copia() = Pb(b, pos, end)

        fun varint(): Long {
            var r = 0L
            var s = 0
            while (true) {
                if (pos >= end) throw IllegalStateException("fim no meio de um número")
                val x = b[pos++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl s)
                if (x < 0x80) return r
                s += 7
                if (s > 63) throw IllegalStateException("número longo demais")
            }
        }

        private fun tamanho(): Int {
            val n = varint()
            if (n < 0 || pos + n > end) throw IllegalStateException("tamanho errado")
            return n.toInt()
        }

        fun sub(): Pb {
            val n = tamanho()
            val p = Pb(b, pos, pos + n)
            pos += n
            return p
        }

        fun string(): String {
            val n = tamanho()
            val s = String(b, pos, n, Charsets.UTF_8)
            pos += n
            return s
        }

        fun fixed32(): Int {
            if (pos + 4 > end) throw IllegalStateException("fim no meio de um número")
            var v = 0
            for (i in 0 until 4) v = v or ((b[pos + i].toInt() and 0xFF) shl (8 * i))
            pos += 4
            return v
        }

        fun fixed64(): Long {
            if (pos + 8 > end) throw IllegalStateException("fim no meio de um número")
            var v = 0L
            for (i in 0 until 8) v = v or ((b[pos + i].toLong() and 0xFF) shl (8 * i))
            pos += 8
            return v
        }

        fun empacotados(): IntArray {
            val n = tamanho()
            val fim = pos + n
            val out = Inteiros()
            while (pos < fim) out.add(varint().toInt())
            return out.array()
        }

        fun pular(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> pos += 8
                2 -> pos += tamanho()
                5 -> pos += 4
                else -> throw IllegalStateException("tipo $wire")
            }
            if (pos > end) throw IllegalStateException("passou do fim")
        }
    }

    /** Uma lista de inteiros que cresce, sem caixinhas. */
    internal class Inteiros {
        private var a = IntArray(16)
        var n = 0
            private set

        fun add(v: Int) {
            if (n == a.size) a = a.copyOf(n * 2)
            a[n++] = v
        }

        fun array(): IntArray = a.copyOf(n)
    }

    // ---------- para os testes ----------

    /** Começa do zero (e, nos testes, com pedaços prontos). */
    internal fun resetForTest(vias: Map<Long, List<Via>> = emptyMap(), fluxos: Map<Long, List<Fluxo>> = emptyMap()) {
        val now = SystemClock.elapsedRealtime()
        mapas = vias.mapValues { Pedaco(it.value, now) }
        transitos = fluxos.mapValues { Pedaco(it.value, now) }
        posicao = null
        rumo = null
        baixando = false
        ultimoLote = -ENTRE_LOTES_MS
        tentarDepois = 0L
        aviso = null
        mapaRecusado = null
        transitoRecusado = null
        orbis = false
        orbisTentado = false
        versao++
        ultimaVista = null
        ultimaChave = ""
        montando = false
    }

    /** Para os testes: o carro em [lat], [lon] olhando para [heading] (sem passar pela localização). */
    internal fun posicaoParaTeste(lat: Double, lon: Double, heading: Double) {
        posicao = doubleArrayOf(lat, lon)
        rumo = heading
        versao++
    }
}
