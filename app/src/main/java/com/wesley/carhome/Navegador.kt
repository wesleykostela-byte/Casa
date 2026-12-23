package com.wesley.carhome

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.Location
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * v130 (22/12, pedido do Wesley: "o nosso mapa, conseguimos criar rotas com ele? para eu não precisar usar o Waze"): a rota
 * no próprio Jarvis. Calcula o caminho ([Rota]), acompanha o carro nele ([Guia]), fala as viradas ([FalaRota]), desenha no
 * mapa da aba Estrada ([VistaRota], [RotaArt]) e, se o carro sair do caminho, calcula outro de onde ele está. O Waze continua
 * num botão.
 *
 * O caminho vem do OSRM, um serviço de rotas aberto, com o mapa do OpenStreetMap: não sabe do trânsito de agora (a hora da
 * chegada usa o [Ritmo] aprendido nas viagens) nem de radar e acidente. Vai para ele só a posição do carro e a do destino, e
 * só com a rota sendo calculada. Sem internet no meio da viagem, a rota já calculada continua: só refazer precisa de sinal.
 *
 * A central fecha o app ao desligar o carro: a rota fica guardada e continua na partida seguinte (até 3 horas depois).
 *
 * Tudo o que muda fica na linha "rota", que anda a cada meio segundo; a tela só lê [tela] e [vista], prontos.
 * O registro leva distâncias, tempos e tipos de virada: nunca nome de rua, destino ou posição.
 */
object Navegador {
    private const val TAG = "rota"
    private const val PASSO_MS = 500L
    private const val UA = "JarvisCarro/1.0 (app pessoal de carro)"

    /** Para onde ir. [casa] = a casa salva (acaba em silêncio antes do portão); [trabalho] = o nome não vai para lugar nenhum. */
    class Alvo(val nome: String, val lat: Double, val lon: Double, val casa: Boolean = false, val trabalho: Boolean = false)

    /** O que houve com um pedido de rota: a frase para falar e, se não deu, se vale tentar pelo Waze. */
    class Resultado(val ok: Boolean, val frase: String, val tentaWaze: Boolean = false)

    // ---------- o pedido ao serviço de rotas ----------

    internal enum class Falha { SEM_NET, SEM_CAMINHO, SERVICO }
    internal class Calculo(val rota: Rota?, val json: String, val falha: Falha?, val ms: Long = 0L)
    internal class Resposta(val codigo: Int, val corpo: String)

    /** Os dois servidores públicos do OSRM (o do projeto e o do OpenStreetMap alemão), os mesmos da rota de casa. */
    private val SERVIDORES = listOf(
        "https://router.project-osrm.org/route/v1/driving/",
        "https://routing.openstreetmap.de/routed-car/route/v1/driving/",
    )

    /** Os testes trocam por respostas prontas. */
    @Volatile internal var pede: (String) -> Resposta = ::pedeNaRede

    private fun pedeNaRede(url: String): Resposta {
        val req = okhttp3.Request.Builder().url(url).header("User-Agent", UA).build()
        Net.client(callTimeoutSeconds = 15L, readTimeoutSeconds = 12L).newCall(req).execute().use { r ->
            return Resposta(r.code, r.body?.string().orEmpty())
        }
    }

    /** O pedido. [rumo] = para onde o carro anda: a rota sai nesse sentido, e não com um retorno impossível no meio da avenida. */
    internal fun endereco(base: String, lat: Double, lon: Double, rumo: Double?, para: Alvo): String =
        base + String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f", lon, lat, para.lon, para.lat) +
            "?steps=true&overview=false&geometries=polyline6&alternatives=false" +
            (if (rumo == null) "" else "&bearings=${rumo.roundToInt().mod(360)},45;&radiuses=60;unlimited")

    internal fun calcula(lat: Double, lon: Double, rumo: Double?, para: Alvo): Calculo {
        val t0 = SystemClock.elapsedRealtime()
        var falha = Falha.SEM_NET
        for (base in SERVIDORES) {
            // sem rua no sentido do carro a 60 m (um estacionamento, o rumo ainda errado): de novo, sem o sentido
            for (r in if (rumo == null) listOf(null) else listOf(rumo, null)) {
                val resp = try { pede(endereco(base, lat, lon, r, para)) } catch (e: IOException) { null } ?: break
                val rota = try { if (resp.codigo == 200) Rota.deOsrm(resp.corpo) else null } catch (e: Exception) { null }
                if (rota != null) return Calculo(rota, resp.corpo, null, SystemClock.elapsedRealtime() - t0)
                val code = try { JSONObject(resp.corpo).optString("code") } catch (e: Exception) { "" }
                falha = if (code == "NoRoute" || code == "NoSegment") Falha.SEM_CAMINHO else Falha.SERVICO
                if (code != "NoSegment") break
            }
            // o mapa dos dois é o mesmo: sem caminho num, sem caminho no outro
            if (falha == Falha.SEM_CAMINHO) break
        }
        return Calculo(null, "", falha, SystemClock.elapsedRealtime() - t0)
    }

    // ---------- a viagem de agora ----------

    private class Curso(val app: Context, val alvo: Alvo, var rota: Rota, var json: String) {
        var guia = Guia(rota)
        var olhos = VistaRota(rota)
        @Volatile var mudo = false
        val desde = SystemClock.elapsedRealtime()
        /** Quando a rota foi pedida, no relógio de parede (vale depois de o app reabrir). */
        var pedidaEm = System.currentTimeMillis()
        /** A aba Estrada já estava no modo Mapa antes da rota? (se não, ela volta para o modo Carro no fim) */
        var eraMapa = true
        var previstoS = 0.0

        // refazendo o caminho
        var pedindo = false
        var tentarEm = 0L
        var falhas = 0
        var semNet = false
        var avisouFora = false
        var certoDesde = 0L
        var refeitas = 0
        /** Quantas vezes refez sem o carro nem ter entrado na rota (dando voltas num estacionamento): espera mais a cada uma. */
        var semEntrar = 0

        /** Voltou da memória (o app reabriu, o carro ligou de novo): procura onde está nela, em silêncio. */
        var retomando = false

        /** O quanto a câmera do mapa está afastada (muda aos poucos). */
        var escala = 1.7

        @Volatile var falandoAte = 0L
        var prontaPara = -1
        var chegouEm = 0L
        @Volatile var confirmaAte = 0L
        var vivaEm = 0L
        var baixadoAte = 0.0

        // o ritmo desta viagem (a cidade e a estrada separadas)
        var medidoEm = 0L
        var medidoM = 0.0
        var parado = 0.0
        val osrmS = DoubleArray(2)
        val realS = DoubleArray(2)
    }

    @SuppressLint("StaticFieldLeak") // guarda só o contexto do app, que vive tanto quanto este objeto
    @Volatile private var curso: Curso? = null

    /** Há uma rota aberta aqui. */
    val ativo: Boolean get() = curso != null

    /** O que a tela mostra agora; null = sem rota (um passo que ainda estava no meio quando ela acabou não conta). */
    val tela: RotaTela? get() = if (curso == null) null else telaPronta
    @Volatile private var telaPronta: RotaTela? = null

    @Volatile private var vistaPronta: MapaRuas.Vista? = null

    /** O mapa com a rota (montado na linha da rota quando a aba Estrada está no modo Mapa). */
    fun vista(): MapaRuas.Vista = vistaPronta ?: MapaRuas.Vista("Abrindo o mapa da rota...")

    /** A tela principal se inscreve aqui para redesenhar a aba Estrada a cada passo. */
    @Volatile var aoMudar: (() -> Unit)? = null

    /** A tela principal está ouvindo, pensando ou falando: a voz da rota espera. */
    @Volatile var telaFalando = false

    private val linha = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "rota").apply { isDaemon = true } }
    private val rede = Executors.newSingleThreadExecutor { r -> Thread(r, "rota-rede").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var passos: ScheduledFuture<*>? = null

    // ---------- a posição ----------

    @Volatile private var ultima: Guia.Fix? = null
    @Volatile private var ultimoRumo: Double? = null
    private var ultimoNanos = 0L
    private val rumos = Limite.HeadingTracker()

    /** Cada posição do GPS (o [CarLocation] chama, na linha da tela); sem rota, só guarda a última para a próxima. */
    fun onLocation(l: Location) {
        val nanos = l.elapsedRealtimeNanos
        if (!Limite.usableFix(l.hasAccuracy(), l.accuracy, nanos, ultimoNanos)) return
        if (nanos > 0L) ultimoNanos = nanos
        val now = SystemClock.elapsedRealtime()
        val gps = if (l.hasSpeed()) l.speed.toDouble() else null
        val painel = CarLink.live?.takeIf { now - it.gotAt < 5_000L }?.speed
        val rumo = rumos.update(l.latitude, l.longitude, now, if (l.hasBearing()) l.bearing.toDouble() else null, gps, painel)
        val kmh = gps?.times(3.6) ?: painel ?: 0.0
        val f = Guia.Fix(l.latitude, l.longitude, rumo.takeIf { kmh >= 3.0 }, kmh, l.accuracy.toDouble(), if (nanos > 0L) nanos / 1_000_000L else now)
        ultima = f
        if (rumo != null) ultimoRumo = rumo
        if (curso == null) return
        linha.execute { parte("posição na rota") { curso?.guia?.posicao(f) } }
    }

    /** A velocidade de agora (km/h), pelo painel ou, sem ele, pelo GPS; null = não dá para saber. */
    fun kmhDeAgora(): Double? =
        CarNow.fresh(10_000L)?.speed ?: ultima?.takeIf { SystemClock.elapsedRealtime() - it.em < 10_000L }?.kmh

    /** A velocidade de agora: a do painel, a do GPS ou, num túnel sem o painel, a última que se soube. */
    private fun velocidade(now: Long): Double {
        CarLink.live?.takeIf { now - it.gotAt < 3_000L }?.speed?.let { return it }
        val f = ultima
        if (f != null && now - f.em < 5_000L) return f.kmh
        CarNow.fresh(8_000L)?.speed?.let { return it }
        return if (f != null && now - f.em < Guia.SEM_GPS_MAX_MS) f.kmh else 0.0
    }

    // ---------- começar e acabar ----------

    /**
     * Calcula a rota até [alvo] de onde o carro está e começa a guiar. Espera a resposta (uns 0,5 a 2 s): fora da linha da
     * tela. [porque] vai para o registro.
     */
    fun iniciar(ctx: Context, alvo: Alvo, porque: String): Resultado {
        val app = ctx.applicationContext
        val agora = SystemClock.elapsedRealtime()
        val u = ultima?.takeIf { agora - it.em < 10_000L }
        val lat: Double
        val lon: Double
        if (u != null) {
            lat = u.lat
            lon = u.lon
        } else {
            val f = try { CarLocation.fix(app, 6_000L, freshMs = 10_000L) } catch (e: Exception) { null }
            // garagem sem sinal: a última posição conhecida (o carro costuma estar no mesmo lugar)
            val h = if (f == null) try { CarLocation.lastKnown(app)?.first } catch (e: Exception) { null } else null
            if (f == null && h == null) {
                Registro.w(TAG, "sem posição para calcular a rota ($porque)")
                return Resultado(false, "Ainda não sei onde o carro está: espere o GPS firmar e peça de novo.", tentaWaze = true)
            }
            lat = f?.lat ?: h!!.lat
            lon = f?.lon ?: h!!.lon
        }
        if (Rota.dist(lat, lon, alvo.lat, alvo.lon) < 80.0) return Resultado(false, "Você já está no destino.")
        val r = calcula(lat, lon, u?.takeIf { it.kmh >= 8.0 }?.rumo, alvo)
        val rota = r.rota
        if (rota == null) {
            Registro.w(TAG, "não calculei a rota ($porque): ${r.falha} em ${r.ms} ms")
            return when (r.falha) {
                Falha.SEM_NET -> Resultado(false, "Estou sem internet para calcular a rota agora. Peça de novo quando o sinal voltar.")
                Falha.SEM_CAMINHO -> Resultado(false, "Não achei um caminho de carro até lá no meu mapa.", tentaWaze = true)
                else -> Resultado(false, "O serviço de rotas não respondeu agora.", tentaWaze = true)
            }
        }
        val c = Curso(app, alvo, rota, r.json)
        c.previstoS = rota.faltaS(0.0, ritmo(app))
        c.eraMapa = curso?.eraMapa ?: Config(app).estradaMapa
        Registro.i(
            TAG,
            "rota calculada em ${r.ms} ms ($porque): ${FalaRota.distanciaCurta(rota.totalM)}, ${rota.manobras.size - 2} viradas, " +
                "${(c.previstoS / 60).roundToInt()} min no meu ritmo (${(rota.trechos.sumOf { it.s } / 60).roundToInt()} pelo OSRM)",
        )
        try { linha.submit { comeca(c, u) }.get(3, TimeUnit.SECONDS) } catch (e: Exception) { Falhas.anota("começar a rota", e) }
        try {
            if (alvo.casa) Destino.clear(app) else Destino.set(app, alvo.nome, alvo.lat, alvo.lon)
        } catch (e: Exception) { }
        guardaTudo(c)
        if (!alvo.casa && !alvo.trabalho) lembra(app, alvo)
        // o mapa da aba Estrada na tela, com a rota
        Config(app).estradaMapa = true
        if (!LogShare.busy()) parte("abrir a aba Estrada") { AbrirApp.jarvis(app, Abas.ESTRADA) }
        val longe = if (rota.sobraM >= 300.0) " O lugar fica a uns ${FalaRota.distancia(rota.sobraM)} da rua mais perto." else ""
        return Resultado(true, FalaRota.resumo(alvo.nome, rota.totalM, c.previstoS) + longe)
    }

    private fun comeca(c: Curso, f: Guia.Fix?) {
        if (f != null) c.guia.posicao(f)
        vistaPronta = null
        // o resumo da rota ("12 quilômetros, chegada às...") fala primeiro: o primeiro aviso espera ele começar
        if (!c.retomando) c.falandoAte = SystemClock.elapsedRealtime() + 4_000L
        curso = c
        MapaAberto.prepara(c.app, c.rota, 0.0)
        c.baixadoAte = MapaAberto.TRECHO_M
        LocalTts.deixarPronto(c.app, c.guia.aSeguir() + FalaRota.REFAZENDO)
        c.prontaPara = c.guia.prox
        CarLocation.setNav(c.app, true)
        passos?.cancel(false)
        passos = linha.scheduleWithFixedDelay({ passo() }, 0L, PASSO_MS, TimeUnit.MILLISECONDS)
    }

    /** Encerra a rota de agora (se houver uma). */
    fun encerrar(porque: String): Boolean {
        val c = curso ?: return false
        try { Destino.clear(c.app) } catch (e: Exception) { }
        termina(c, porque)
        return true
    }

    @Synchronized
    private fun termina(c: Curso, porque: String) {
        if (curso === c) {
            curso = null
            telaPronta = null
            vistaPronta = null
        }
        if (c.vivaEm == ACABOU) return
        c.vivaEm = ACABOU
        passos?.cancel(false)
        passos = null
        val min = ((System.currentTimeMillis() - c.pedidaEm) / 60_000.0).roundToInt()
        Registro.i(
            TAG,
            "rota encerrada ($porque) depois de $min min (previsto ${(c.previstoS / 60).roundToInt()}), " +
                "faltando ${FalaRota.distanciaCurta(c.guia.falta)}; refeita ${c.refeitas} vez(es); ritmo $ritmoAtual",
        )
        medidas(c)
        try { arquivo(c.app).delete() } catch (e: Exception) { }
        CarLocation.setNav(c.app, false)
        if (!c.eraMapa) Config(c.app).estradaMapa = false
        aoMudar?.invoke()
        CarBubble.onReading()
    }

    /** Como a viagem foi nesta central, para achar um problema pelo registro: o GPS e o desenho do mapa. */
    private fun medidas(c: Curso) {
        val g = c.guia
        Registro.i(
            TAG,
            "GPS: ${g.posicoes} posições, a ${String.format(Locale("pt", "BR"), "%.1f", g.desvioMedio)} m da rota em média, " +
                "maior falta ${g.maiorFalha / 1000} s; ${TempoDoMapa.tira().ifEmpty { "sem o mapa na tela" }}",
        )
    }

    private const val ACABOU = -1L

    // ---------- o passo de meio segundo ----------

    private fun passo() {
        val c = curso ?: return
        try {
            anda(c, SystemClock.elapsedRealtime())
        } catch (e: Exception) {
            Falhas.anota("rota", e)
        }
    }

    private fun anda(c: Curso, now: Long) {
        val v = velocidade(now)
        c.guia.andar(v, now)
        if (c.chegouEm != 0L) {
            if (now - c.chegouEm > CHEGOU_MS) {
                Destino.clear(c.app)
                termina(c, "chegou")
                return
            }
        } else {
            mede(c, now, v)
            if (chegou(c, now, v)) return
            if (c.chegouEm == 0L) {
                if (c.guia.onde == Guia.Onde.FORA) refaz(c, now) else noCaminho(c, now)
                fala(c, now, v)
            }
            // o mapa dos próximos quilômetros de uma viagem comprida
            if (c.guia.mAgora > c.baixadoAte - MapaAberto.TRECHO_M / 2 && c.baixadoAte < c.rota.totalM) {
                MapaAberto.prepara(c.app, c.rota, c.guia.mAgora)
                c.baixadoAte = c.guia.mAgora + MapaAberto.TRECHO_M
            }
        }
        if (curso !== c) return
        monta(c, now)
        if (now - c.vivaEm >= VIVA_MS) {
            c.vivaEm = now
            Config.prefsOf(c.app).edit().putLong(CHAVE_VIVA, System.currentTimeMillis()).apply()
        }
    }

    /** Chegou: fala, deixa o cartão uns segundos e encerra. A casa acaba antes, em silêncio: ali o assunto é o portão. */
    private fun chegou(c: Curso, now: Long, v: Double): Boolean {
        val f = ultima?.takeIf { now - it.em < 10_000L }
        val reta = f?.let { Rota.dist(it.lat, it.lon, c.alvo.lat, c.alvo.lon) } ?: Double.MAX_VALUE
        val naRota = c.guia.onde == Guia.Onde.NA_ROTA
        if (c.alvo.casa) {
            if ((naRota && c.guia.falta <= CASA_M) || reta <= CASA_M) {
                termina(c, "chegando em casa")
                return true
            }
            return false
        }
        val emP = CarNow.fresh(5_000L)?.gear == "P"
        if (!c.guia.chegou(v, emP) && !(reta <= 40.0 && v < 10.0)) return false
        c.chegouEm = now
        guardaRitmo(c)
        val lado = c.rota.manobras.last().lado
        val onde = if (lado == 0 || c.rota.sobraM < 6.0) null else if (lado > 0) "O destino fica à direita." else "O destino fica à esquerda."
        Registro.i(TAG, "chegou")
        if (!c.mudo && !ocupado()) diz(c, listOfNotNull("Você chegou.", onde))
        return false
    }

    /** No caminho (ou ainda indo até ele): o que era de quando saiu dele deixa de valer. */
    private fun noCaminho(c: Curso, now: Long) {
        if (c.guia.onde != Guia.Onde.NA_ROTA) return
        if (c.retomando) {
            c.retomando = false
            Registro.i(TAG, "de volta à rota guardada, faltando ${FalaRota.distanciaCurta(c.guia.falta)}")
        }
        if (c.avisouFora || c.semNet) {
            c.avisouFora = false
            c.semNet = false
        }
        if (c.certoDesde == 0L) c.certoDesde = now
        if (now - c.certoDesde > 30_000L) c.falhas = 0
    }

    /** Fora do caminho: pede outro de onde o carro está. Cada falha espera mais (e as rotas não ficam sendo pedidas à toa). */
    private fun refaz(c: Curso, now: Long) {
        c.certoDesde = 0L
        val f = ultima ?: return
        if (c.pedindo || now < c.tentarEm) return
        // uma rota guardada: duas ou três posições dizem se o carro ainda está nela, sem pedir outra
        if (c.retomando && now - c.desde < 5_000L) return
        if (!c.avisouFora) {
            c.avisouFora = true
            Registro.i(TAG, if (c.retomando) "rota guardada: refaço de onde o carro está" else "saiu da rota (${c.guia.porque}): refazendo")
            if (!c.retomando && c.guia.entrou && !c.mudo && !ocupado()) diz(c, listOf(FalaRota.REFAZENDO))
        }
        c.pedindo = true
        rede.execute {
            val r = try {
                calcula(f.lat, f.lon, f.rumo?.takeIf { f.kmh >= 5.0 }, c.alvo)
            } catch (e: Exception) {
                Falhas.anota("refazer a rota", e)
                Calculo(null, "", Falha.SERVICO)
            }
            linha.execute { parte("rota refeita") { recebe(c, r) } }
        }
    }

    private fun recebe(c: Curso, r: Calculo) {
        c.pedindo = false
        if (curso !== c || c.chegouEm != 0L) return
        val now = SystemClock.elapsedRealtime()
        val rota = r.rota
        if (rota == null) {
            // sem internet o pedido nem sai do carro: tenta de novo mais cedo do que quando é o serviço que não responde
            val espera = ESPERAS[minOf(c.falhas, ESPERAS.size - 1)]
            c.tentarEm = now + if (r.falha == Falha.SEM_NET) minOf(espera, SEM_NET_MS) else espera
            c.falhas++
            if (c.falhas == 1) Registro.w(TAG, "não refiz a rota: ${r.falha} em ${r.ms} ms; continuo tentando")
            if (r.falha == Falha.SEM_NET && !c.semNet && c.guia.onde == Guia.Onde.FORA) {
                c.semNet = true
                if (!c.retomando && c.guia.entrou && !c.mudo && !ocupado()) diz(c, listOf(FalaRota.SEM_NET))
            }
            return
        }
        c.semNet = false
        // voltou sozinho para o caminho enquanto o pedido ia: fica com o de antes
        if (c.guia.onde != Guia.Onde.FORA) return
        c.refeitas++
        c.tentarEm = now + ESPERAS[0]
        Registro.i(TAG, "rota refeita em ${r.ms} ms: ${FalaRota.distanciaCurta(rota.totalM)}, ${rota.manobras.size - 2} viradas")
        if (c.guia.entrou) c.semEntrar = 0 else c.semEntrar++
        c.rota = rota
        c.json = r.json
        c.guia = Guia(rota, paciencia = 60.0 * (1 + c.semEntrar))
        c.olhos = VistaRota(rota)
        c.medidoEm = 0L
        c.avisouFora = false
        c.retomando = false
        ultima?.takeIf { now - it.em < 5_000L }?.let { c.guia.posicao(it) }
        c.prontaPara = -1
        MapaAberto.prepara(c.app, rota, 0.0)
        c.baixadoAte = MapaAberto.TRECHO_M
        guardaTudo(c)
    }

    // ---------- a voz ----------

    /** Uma conversa no ar (a janelinha, a tela principal) ou outra fala: a voz da rota espera. */
    private fun ocupado(): Boolean = OverlayService.running || telaFalando || LocalTts.speaking()

    private fun fala(c: Curso, now: Long, v: Double) {
        // as próximas frases ficam prontas antes da hora
        if (c.guia.prox != c.prontaPara && c.guia.onde != Guia.Onde.FORA) {
            c.prontaPara = c.guia.prox
            if (!c.mudo) LocalTts.deixarPronto(c.app, c.guia.aSeguir())
        }
        if (now < c.falandoAte) return
        val a = c.guia.aviso(v) ?: return
        if (c.mudo) {
            c.guia.disse(a)
            return
        }
        if (ocupado()) return
        c.guia.disse(a)
        val x = c.rota.manobras[a.manobra]
        Registro.i(TAG, "voz ${a.nivel}: ${x.vira} a ${(x.m - c.guia.mAgora).roundToInt()} m, ${v.roundToInt()} km/h")
        diz(c, a.partes)
    }

    @SuppressLint("StaticFieldLeak") // idem
    @Volatile private var vozDoSistema: Voice? = null

    /** Fala os pedaços em seguida, sem cortar o que já está no ar. */
    private fun diz(c: Curso, partes: List<String>) {
        c.falandoAte = SystemClock.elapsedRealtime() + 12_000L
        if (Config(c.app).embeddedVoice) {
            if (LocalTts.installed(c.app)) LocalTts.speakParts(c.app, partes) { c.falandoAte = 0L } else c.falandoAte = 0L
            return
        }
        // a voz do sistema, escolhida em Configurações
        main.post {
            val vz = vozDoSistema ?: Voice(c.app, onDone = { curso?.falandoAte = 0L }).also { vozDoSistema = it }
            vz.speak(partes.joinToString(" "), "rota", flush = false)
        }
    }

    // ---------- o que a tela mostra ----------

    private fun monta(c: Curso, now: Long) {
        val g = c.guia
        val antes = telaPronta
        val t = telaDe(c.rota, g, ritmoAtual ?: ritmo(c.app), now, c.alvo.nome, c.mudo, c.semNet, c.chegouEm != 0L, now < c.confirmaAte, ultima != null)
        telaPronta = t
        if (MapaRuas.aparecendo(c.app)) {
            val naRota = g.onde == Guia.Onde.NA_ROTA
            val f = ultima
            val v = velocidade(now)
            // o relógio do desenho, no instante desta conta
            val em = SystemClock.uptimeMillis() - (SystemClock.elapsedRealtime() - now)
            val olho: VistaRota.Olho
            val passeio: Passeio
            if (naRota || f == null) {
                olho = c.olhos.naRota(g.mAgora)
                passeio = c.olhos.passeioNaRota(g.mAgora, v, em)
            } else {
                // a posição é de até um segundo atrás: o que o carro andou desde então, reto
                val andou = v / 3.6 * ((now - f.em).coerceIn(0L, 1_500L) / 1000.0)
                olho = VistaRota.Olho(f.lat, f.lon, f.rumo ?: ultimoRumo ?: c.rota.rumo(0.0)).andado(andou)
                passeio = c.olhos.passeioSolto(olho, v, em)
            }
            c.escala += (VistaRota.escalaPara(v, g.ateManobra) - c.escala) * 0.18
            val ps = MapaAberto.perto(c.app, olho.lat, olho.lon, olho.rumo, c.escala)
            if (ps != pedacos || ps.isEmpty()) {
                pedacos = ps
                vias = if (ps.isEmpty()) MapaAberto.reserva(c.app, olho.lat, olho.lon) else ps.flatMap { it.vias }
                nomes = ps.flatMap { it.nomes }
            }
            vistaPronta = c.olhos.monta(olho, g.mAgora, g.manobra, !naRota, vias, nomes, c.escala, passeio)
            aoMudar?.invoke()
        } else if (!t.igual(antes)) {
            aoMudar?.invoke()
        }
        if (CarBubble.popupShowing && !t.igual(antes)) CarBubble.onReading()
    }

    private var pedacos: List<MapaAberto.Pedaco> = emptyList()
    private var vias: List<MapaRuas.Via> = emptyList()
    private var nomes: List<MapaRuas.Via> = emptyList()

    /** O cartão e a barra de agora (sem Android, para os testes). */
    internal fun telaDe(
        rota: Rota, g: Guia, ritmo: Ritmo, now: Long, destino: String, mudo: Boolean, semNet: Boolean, chegou: Boolean,
        confirma: Boolean, temPosicao: Boolean, relogio: Long = System.currentTimeMillis(),
    ): RotaTela {
        val s = rota.faltaS(g.mAgora, ritmo)
        val chegada = FalaRota.chegada(s, relogio)
        val tempo = FalaRota.tempoCurto(s)
        val km = FalaRota.distanciaCurta(g.falta)
        val nome = FalaRota.destino(destino).replaceFirstChar { it.uppercase() }
        fun de(vira: Vira, angulo: Int, saida: Int?, dist: String, rua: String, aviso: String?, y: Manobra? = null) = RotaTela(
            vira, angulo, saida, dist, rua, y?.vira, y?.angulo ?: 0, y?.saida, aviso, chegada, tempo, km, mudo, confirma,
        )
        if (chegou) return de(Vira.CHEGADA, 0, null, "Você chegou", nome, null)
        val semGps = g.semGps(now)
        return when (g.onde) {
            Guia.Onde.INDO, Guia.Onde.FORA -> {
                val semSinal = if (semNet) "Sem internet: refaço o caminho quando o sinal voltar" else null
                // ainda não entrou nela: não está "fora", está a caminho
                if (!g.entrou) {
                    val rua = rota.ruaEm(0.0)
                    de(
                        Vira.FRENTE, 0, null, "Siga", if (rua != null) "até ${FalaRota.artigo(rua)} $rua" else "até a rua",
                        if (!temPosicao) "Esperando o GPS" else semSinal,
                    )
                } else {
                    de(Vira.FRENTE, 0, null, "Fora da rota", nome, semSinal ?: "Refazendo o caminho...")
                }
            }
            Guia.Onde.NA_ROTA -> {
                val x = g.manobra
                val d = g.ateManobra
                val y = g.depois?.takeIf { it.m - x.ateM <= 200.0 }
                val rua = if (x.vira == Vira.CHEGADA) nome else x.rua ?: x.ref ?: x.sentido ?: FalaRota.acao(x, nome = false).replaceFirstChar { it.uppercase() }
                de(
                    x.vira, x.angulo, x.saida, if (d < 12.0) "Agora" else FalaRota.distanciaCurta(d), rua,
                    if (semGps > SEM_GPS_AVISO_MS) "Sem sinal de GPS: sigo pela velocidade do carro" else null, y,
                )
            }
        }
    }

    // ---------- o ritmo do motorista ----------

    @Volatile private var ritmoAtual: Ritmo? = null

    private fun ritmo(ctx: Context): Ritmo =
        ritmoAtual ?: Ritmo.de(Config.prefsOf(ctx).getString(CHAVE_RITMO, "").orEmpty()).also { ritmoAtual = it }

    /**
     * Compara o tempo de verdade com o do OSRM em cada pedaço da rota: a hora da chegada vai ficando com o jeito de dirigir e
     * o trânsito daqui. Parado mais de 3 minutos (abastecendo, almoçando) não conta.
     */
    private fun mede(c: Curso, now: Long, v: Double) {
        val g = c.guia
        val dt = if (c.medidoEm == 0L) 0.0 else (now - c.medidoEm) / 1000.0
        val andou = g.mAgora - c.medidoM
        c.medidoEm = now
        c.medidoM = g.mAgora
        if (g.onde != Guia.Onde.NA_ROTA || dt !in 0.05..3.0 || andou < 0.0 || andou > dt * 60.0 + 60.0) return
        if (v < 2.0) {
            c.parado += dt
        } else {
            if (c.parado > 180.0) {
                c.osrmS.fill(0.0)
                c.realS.fill(0.0)
            }
            c.parado = 0.0
        }
        val t = c.rota.trechos.firstOrNull { g.mAgora < it.ate } ?: return
        if (t.len <= 0.0) return
        val i = if (t.estrada) 1 else 0
        c.osrmS[i] += andou / t.len * t.s
        c.realS[i] += dt
        if (c.osrmS[i] >= 240.0) {
            ritmoAtual = ritmo(c.app).aprende(i == 1, c.osrmS[i], c.realS[i])
            c.osrmS[i] = 0.0
            c.realS[i] = 0.0
            guardaRitmo(c)
        }
    }

    private fun guardaRitmo(c: Curso) {
        val r = ritmoAtual ?: return
        Config.prefsOf(c.app).edit().putString(CHAVE_RITMO, r.toString()).apply()
    }

    // ---------- a rota guardada (a central fecha o app ao desligar o carro) ----------

    private fun arquivo(ctx: Context) = File(ctx.filesDir, "rota.json")

    @Synchronized
    private fun guardaTudo(c: Curso) {
        try {
            val a = c.alvo
            val o = JSONObject().put("nome", a.nome).put("lat", a.lat).put("lon", a.lon).put("casa", a.casa).put("trabalho", a.trabalho)
                .put("mudo", c.mudo).put("previsto", c.previstoS).put("pedida", c.pedidaEm).put("refeitas", c.refeitas).put("mapa_antes", c.eraMapa).put("osrm", c.json)
            val f = arquivo(c.app)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(o.toString())
            if (c.vivaEm == ACABOU || !tmp.renameTo(f)) tmp.delete()
            Config.prefsOf(c.app).edit().putLong(CHAVE_VIVA, System.currentTimeMillis()).apply()
        } catch (e: Exception) {
            Falhas.anota("guardar a rota", e)
        }
    }

    /** Os últimos destinos (menos a casa e o trabalho), para escolher na tela. Ficam só no aparelho. */
    fun recentes(ctx: Context): List<Alvo> = try {
        val a = JSONArray(Config.prefsOf(ctx).getString(CHAVE_RECENTES, "").orEmpty().ifBlank { "[]" })
        List(a.length()) { i -> a.getJSONObject(i).let { Alvo(it.getString("n"), it.getDouble("la"), it.getDouble("lo")) } }
    } catch (e: Exception) {
        emptyList()
    }

    fun apagaRecentes(ctx: Context) = Config.prefsOf(ctx).edit().remove(CHAVE_RECENTES).apply()

    private fun lembra(ctx: Context, alvo: Alvo) {
        val novos = (listOf(alvo) + recentes(ctx).filter { Rota.dist(it.lat, it.lon, alvo.lat, alvo.lon) > 60.0 }).take(MAX_RECENTES)
        val a = JSONArray()
        for (r in novos) a.put(JSONObject().put("n", r.nome).put("la", r.lat).put("lo", r.lon))
        Config.prefsOf(ctx).edit().putString(CHAVE_RECENTES, a.toString()).apply()
    }

    /** O app abriu: com a rota viva há até 10 minutos (ele caiu, atualizou ou foi reaberto no caminho), continua já. */
    fun aoAbrir(ctx: Context) = retoma(ctx, 10 * 60_000L, "o app reabriu")

    /** O carro ligou: continua a rota de antes de desligar (o posto, o almoço), se tiver até 3 horas. */
    fun onCarOn(ctx: Context) = retoma(ctx, VALE_MS, "o carro ligou")

    private fun retoma(ctx: Context, ate: Long, porque: String) {
        val app = ctx.applicationContext
        if (curso != null || !arquivo(app).exists()) return
        rede.execute {
            parte("retomar a rota") {
                val f = arquivo(app)
                if (curso != null || !f.exists()) return@parte
                val idade = System.currentTimeMillis() - Config.prefsOf(app).getLong(CHAVE_VIVA, 0L)
                if (idade !in 0..ate) {
                    if (idade !in 0..VALE_MS) f.delete()
                    return@parte
                }
                val o = JSONObject(f.readText())
                val json = o.optString("osrm")
                val rota = Rota.deOsrm(json)
                if (rota == null) {
                    f.delete()
                    return@parte
                }
                val alvo = Alvo(o.optString("nome"), o.optDouble("lat"), o.optDouble("lon"), o.optBoolean("casa"), o.optBoolean("trabalho"))
                val c = Curso(app, alvo, rota, json)
                c.mudo = o.optBoolean("mudo")
                c.previstoS = o.optDouble("previsto", 0.0)
                c.pedidaEm = o.optLong("pedida", c.pedidaEm)
                c.refeitas = o.optInt("refeitas", 0)
                c.eraMapa = o.optBoolean("mapa_antes", true)
                c.retomando = true
                // procura o carro na rota inteira (não só no começo) e, se não achar, refaz de onde ele está
                c.guia.perdido()
                Registro.i(TAG, "rota guardada há ${idade / 60_000} min: continuo ($porque)")
                linha.execute { if (curso == null) comeca(c, ultima?.takeIf { SystemClock.elapsedRealtime() - it.em < 10_000L }) }
            }
        }
    }

    /** O carro desligou: perto do destino, a rota acaba; longe, fica guardada para a volta. */
    fun onCarOff(ctx: Context) {
        val c = curso ?: return
        val f = ultima
        val reta = if (f == null) Double.MAX_VALUE else Rota.dist(f.lat, f.lon, c.alvo.lat, c.alvo.lon)
        if (reta <= 400.0 || c.chegouEm != 0L || c.guia.falta <= 300.0) {
            encerrar("o carro desligou perto do destino")
            return
        }
        Registro.i(TAG, "o carro desligou no meio da rota: guardada")
        medidas(c)
        guardaTudo(c)
        curso = null
        telaPronta = null
        vistaPronta = null
        passos?.cancel(false)
        passos = null
        CarLocation.setNav(c.app, false)
        aoMudar?.invoke()
    }

    // ---------- os pedidos por voz e os botões ----------

    internal enum class Ordem { ENCERRAR, FALTA, REPETE, WAZE, CALA, VOZ, REFAZ }

    /** Um pedido sobre a rota aberta, a frase inteira; null = outra coisa (segue para o Claude). */
    internal fun ordem(texto: String): Ordem? {
        val t = Brain.plainWords(texto).filter { it !in ENFEITE }.joinToString(" ")
        return ORDENS.firstOrNull { (_, r) -> r.matches(t) }?.first
    }

    private val ENFEITE = setOf("por", "favor", "ai", "agora", "ta", "bom", "entao", "ei", "ok", "o", "a", "essa", "esta", "minha", "mim", "me", "eu", "ja", "e")

    private val ORDENS: List<Pair<Ordem, Regex>> = listOf(
        Ordem.CALA to Regex("(silencia|silenciar|cala|calar|muta|mutar|tira|tirar|desliga|desligar|para)( voz| som| fala)( da)? (rota|navegacao)|(silencia|silenciar|cala|calar|muta|mutar) (rota|navegacao)|rota sem voz"),
        Ordem.VOZ to Regex("(volta|voltar|liga|ligar|ativa|ativar|coloca|bota)( com)? (voz|som|fala)( da)? (rota|navegacao)|rota com voz"),
        Ordem.ENCERRAR to Regex("(encerra|encerrar|encerre|cancela|cancelar|cancele|termina|terminar|termine|finaliza|finalizar|fecha|fechar|para|parar|pare|desliga|desligar|tira|tirar|apaga|apagar|sai da|sair da)( com)? (rota|navegacao|caminho)"),
        Ordem.FALTA to Regex("(quanto|quanto tempo|quantos (quilometros|minutos|km))( ainda)? (falta|faltam)( (para|pra) (chegar|chegarmos|la)| ate (la|destino|chegar))?|(falta|faltam) (quanto|quanto tempo|muito|quantos (quilometros|minutos|km))( (para|pra) chegar| ate la)?|que horas( (gente|nos|vou|vamos))? (chego|chega|chegamos|chegar)( la)?|quando( (gente|nos))? (chego|chega|chegamos)( la)?|(qual|que) hora( da)? chegada"),
        Ordem.REPETE to Regex("(repete|repetir|repita)( (rota|instrucao|caminho|ultima))?|que faco|qual proxima( (curva|virada|manobra|entrada|rua|saida))?|(onde|aonde) (viro|entro)|(para|pra) (onde|que lado) (vou|viro)|viro (onde|aonde)"),
        Ordem.WAZE to Regex("(abre|abrir|abra|joga|jogar|manda|mandar|coloca|colocar|poe|bota|botar|passa|passar|continua|continuar|segue)( rota| isso| destino)? (no|pelo|pro|para) waze|quero( rota)? (no|pelo) waze|vai pelo waze|rota no waze"),
        Ordem.REFAZ to Regex("(refaz|refazer|refaca|recalcula|recalcular|recalcule) (rota|caminho)|(refaz|recalcula)"),
    )

    /** O pedido direto da fala, sem o Claude; null = não é sobre a rota aberta (ou não há rota). */
    fun comando(ctx: Context, texto: String): String? {
        if (curso == null) return null
        return ordem(texto)?.let { faz(ctx, it, "voz") }
    }

    /** Pela ferramenta do Claude (qualquer jeito de pedir). */
    fun byVoice(ctx: Context, acao: String): String {
        val o = when (AbrirApp.norm(acao)) {
            "encerrar" -> Ordem.ENCERRAR
            "quanto_falta", "falta" -> Ordem.FALTA
            "repetir" -> Ordem.REPETE
            "abrir_no_waze", "waze" -> Ordem.WAZE
            "silenciar" -> Ordem.CALA
            "voz" -> Ordem.VOZ
            "refazer" -> Ordem.REFAZ
            else -> return "Não conheço essa ação da rota."
        }
        return faz(ctx, o, "voz, pelo Claude")
    }

    internal fun faz(ctx: Context, o: Ordem, porque: String): String {
        val c = curso ?: return "Não há rota aberta aqui no Jarvis agora."
        return when (o) {
            Ordem.ENCERRAR -> {
                encerrar(porque)
                "Rota encerrada."
            }
            Ordem.FALTA -> FalaRota.falta(c.guia.falta, c.rota.faltaS(c.guia.mAgora, ritmo(c.app)))
            Ordem.REPETE -> repete(c)
            Ordem.WAZE -> noWaze(ctx, porque)
            Ordem.CALA -> {
                c.mudo = true
                guardaTudo(c)
                "Pronto: a rota segue só na tela."
            }
            Ordem.VOZ -> {
                c.mudo = false
                c.prontaPara = -1
                guardaTudo(c)
                "Pronto: volto a falar as viradas."
            }
            Ordem.REFAZ -> {
                linha.execute {
                    c.guia.perdido()
                    c.tentarEm = 0L
                }
                FalaRota.REFAZENDO
            }
        }
    }

    /** "Em 300 metros, vire à direita na Rua Tal." */
    private fun repete(c: Curso): String {
        val g = c.guia
        if (g.onde == Guia.Onde.FORA) return "O carro está fora da rota: estou refazendo o caminho."
        val x = g.manobra
        return "${FalaRota.em(g.ateManobra)} ${FalaRota.acao(x)}."
    }

    /** Um toque no cartão: a próxima virada de novo, na voz (mesmo com a voz da rota desligada). */
    fun repeteNaVoz() {
        val c = curso ?: return
        linha.execute { parte("repetir na voz") { if (curso === c && !ocupado()) diz(c, listOf(repete(c))) } }
    }

    /** Leva o destino para o Waze e encerra a daqui (duas vozes guiando atrapalham). */
    fun noWaze(ctx: Context, porque: String): String {
        val c = curso ?: return "Não há rota aberta aqui no Jarvis agora."
        val uri = String.format(Locale.US, "waze://?ll=%.6f,%.6f&navigate=yes", c.alvo.lat, c.alvo.lon)
        return try {
            c.app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage("com.waze").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            encerrar("foi para o Waze: $porque")
            if (!c.alvo.casa) Destino.set(ctx, c.alvo.nome, c.alvo.lat, c.alvo.lon)
            "Abri a rota no Waze."
        } catch (e: Exception) {
            "Não consegui abrir o Waze: a rota continua aqui."
        }
    }

    /** O botão Voz da tela. */
    fun trocaVoz() {
        val c = curso ?: return
        c.mudo = !c.mudo
        c.prontaPara = -1
        Registro.i(TAG, if (c.mudo) "voz da rota desligada na tela" else "voz da rota ligada na tela")
        linha.execute { guardaTudo(c); parte("rota") { monta(c, SystemClock.elapsedRealtime()) } }
    }

    /** O botão Encerrar: o primeiro toque pede outro em até 4 s (um esbarrão não encerra a rota). */
    fun toqueEncerrar(): Boolean {
        val c = curso ?: return false
        val now = SystemClock.elapsedRealtime()
        if (now < c.confirmaAte) {
            encerrar("botão")
            return true
        }
        c.confirmaAte = now + 4_000L
        linha.execute { parte("rota") { if (curso === c) monta(c, now) } }
        return false
    }

    private const val CHAVE_VIVA = "v130_rota_viva"
    private const val CHAVE_RITMO = "v130_rota_ritmo"
    private const val CHAVE_RECENTES = "v130_rota_recentes"
    private const val MAX_RECENTES = 5
    private const val VIVA_MS = 20_000L
    private const val VALE_MS = 3 * 60 * 60_000L
    /** Quanto tempo o "Você chegou" fica na tela. */
    private const val CHEGOU_MS = 20_000L
    /** A rota para casa acaba a esta distância: dali em diante é o portão. */
    private const val CASA_M = 120.0
    private const val SEM_GPS_AVISO_MS = 12_000L
    /** A espera depois de cada falha ao refazer (a regra do serviço é de no máximo um pedido por segundo). */
    private val ESPERAS = longArrayOf(3_000L, 6_000L, 12_000L, 20_000L, 30_000L)
    private const val SEM_NET_MS = 6_000L

    // ---------- para os testes ----------

    /** Uma rota já calculada, sem pedir nada nem abrir tela. */
    internal fun paraTeste(ctx: Context, alvo: Alvo, json: String): Boolean {
        val rota = Rota.deOsrm(json) ?: return false
        val c = Curso(ctx.applicationContext, alvo, rota, json)
        c.previstoS = rota.faltaS(0.0, ritmo(ctx))
        curso = c
        return true
    }

    /** Um passo com a posição [f], como se fosse [now]. */
    internal fun passoDeTeste(f: Guia.Fix?, now: Long) {
        val c = curso ?: return
        if (f != null) {
            ultima = f
            if (f.rumo != null) ultimoRumo = f.rumo
            c.guia.posicao(f)
        }
        anda(c, now)
    }

    internal fun esperaLinhas() {
        repeat(3) {
            rede.submit { }.get(5, TimeUnit.SECONDS)
            linha.submit { }.get(5, TimeUnit.SECONDS)
        }
    }

    internal fun ondeDeTeste(): Guia.Onde? = curso?.guia?.onde

    internal fun zera() {
        curso = null
        telaPronta = null
        vistaPronta = null
        ultima = null
        ultimoRumo = null
        ultimoNanos = 0L
        rumos.reset()
        passos?.cancel(false)
        passos = null
        telaFalando = false
        ritmoAtual = null
        pedacos = emptyList()
        pede = ::pedeNaRede
    }
}
