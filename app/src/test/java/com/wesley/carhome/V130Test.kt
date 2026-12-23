package com.wesley.carhome

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.location.Location
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.IOException
import java.time.Duration
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.robolectric.annotation.Config as RoboConfig

/**
 * v130: a rota no próprio Jarvis. As rotas de teste são respostas de verdade do OSRM entre lugares públicos (aeroportos,
 * parques, praças), as ruas são um pedaço de verdade do OpenFreeMap, e as viagens inteiras são dirigidas por um motorista de
 * mentira ([Motorista]), com o GPS balançando. Dados do OpenStreetMap (ODbL).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V130Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val arquivo: File get() = File(app.filesDir, "rota.json")

    @Before
    fun limpa() {
        Navegador.zera()
        Navegador.pede = { throw IOException("sem internet no teste") }
        arquivo.delete()
        MapaAberto.paraTeste(0L, null)
        MapaRuas.resetForTest()
        Cidade.pedidos = 0
        Config(app).run { navApp = "jarvis"; estradaMapa = false; clearHome(); clearWork() }
    }

    @After
    fun depois() {
        Navegador.zera()
        arquivo.delete()
        MapaAberto.paraTeste(0L, null)
        Config(app).run { estradaMapa = false; clearHome(); clearWork() }
    }

    private fun json(n: String) = javaClass.classLoader!!.getResourceAsStream("rotas/$n.json")!!.use { it.reader(Charsets.UTF_8).readText() }
    private fun rota(n: String) = Rota.deOsrm(json(n))!!
    private val nomes = listOf("sampa", "goiania", "palmas", "cuiaba")

    // ---------- a rota ----------

    @Test
    fun asRotasDeVerdadeSaoLidas() {
        for (n in nomes) {
            val r = rota(n)
            val osrm = org.json.JSONObject(json(n)).getJSONArray("routes").getJSONObject(0).getDouble("distance")
            assertTrue("$n: ${r.totalM} x $osrm", abs(r.totalM - osrm) < osrm * 0.01)
            assertEquals(Vira.PARTIDA, r.manobras.first().vira)
            assertEquals(Vira.CHEGADA, r.manobras.last().vira)
            assertEquals(r.totalM, r.manobras.last().m, 0.01)
            for (i in 1 until r.manobras.size) assertTrue("$n: manobra $i fora de ordem", r.manobras[i].m >= r.manobras[i - 1].ateM - 0.01)
            // o "null" do JSON não vira nome de rua
            assertTrue(r.manobras.none { it.rua == "null" || it.ref == "null" || it.rua == "" })
            assertTrue(r.faltaS(0.0, Ritmo()) > 60.0)
            assertEquals(0.0, r.faltaS(r.totalM, Ritmo()), 0.01)
        }
        // as sete rotatórias da avenida em Palmas, cada uma com a saída contada e com o fim depois do começo
        val rotatorias = rota("palmas").manobras.filter { it.vira == Vira.ROTATORIA }
        assertEquals(7, rotatorias.size)
        assertTrue(rotatorias.all { it.saida in 1..4 && it.ateM > it.m })
        assertNull(Rota.deOsrm("{\"code\":\"NoRoute\"}"))
    }

    @Test
    fun oTempoSegueORitmoDeQuemDirige() {
        val t = Rota.Trecho(0.0, 1_000.0, 90.0, "Rua")
        val r0 = Ritmo()
        // levou o dobro do que o OSRM dizia: a cidade fica mais lenta, a estrada não muda
        val r1 = r0.aprende(false, 600.0, 1_200.0)
        assertTrue(r1.cidade > r0.cidade)
        assertEquals(r0.estrada, r1.estrada, 1e-9)
        assertTrue(r1.fator(t) > r0.fator(t))
        // guardado e lido de volta; um texto estragado vira o começo de sempre
        assertEquals(r1.cidade, Ritmo.de(r1.toString()).cidade, 0.001)
        assertEquals(Ritmo.CIDADE, Ritmo.de("x|9").cidade, 1e-9)
        // um pedaço curto demais não ensina nada
        assertEquals(r0.cidade, r0.aprende(false, 20.0, 80.0).cidade, 1e-9)
    }

    // ---------- viagens inteiras ----------

    private class Fala(val dist: Double, val kmh: Double, val manobra: Int, val nivel: Guia.Nivel, val texto: String, val dura: Double)
    private class Fim(val como: String, val falas: List<Fala>, val s: Double, val guia: Guia)

    private fun cruzeiro(r: Rota): (Double) -> Double = { m ->
        val t = r.trechos.firstOrNull { m < it.ate }
        if (t?.estrada == true) 95.0 else ((t?.kmh ?: 40.0) * 1.05).coerceIn(28.0, 62.0)
    }

    /** Dirige [mot] com a [rota] aberta, falando como a voz fala; [semGps] = trechos (m) sem posição. */
    private fun viaja(rota: Rota, mot: Motorista, semGps: ClosedFloatingPointRange<Double>? = null): Fim {
        val g = Guia(rota)
        val falas = ArrayList<Fala>()
        var t = 0L
        var livre = 0.0
        while (mot.s < mot.total - 0.5 && t < 6 * 3_600_000L) {
            t += 500
            mot.anda(0.5)
            if (t % 1000 == 0L && (semGps == null || mot.s !in semGps)) {
                if (g.posicao(mot.fix(t)) == Guia.Onde.FORA) return Fim("FORA: ${g.porque}", falas, mot.s, g)
            }
            g.andar(mot.v * 3.6, t)
            if (g.chegou(mot.v * 3.6, false)) return Fim("CHEGOU", falas, mot.s, g)
            if (t / 1000.0 >= livre) g.aviso(mot.v * 3.6)?.let { a ->
                val dura = a.toString().length / 15.5 + 0.35
                falas += Fala(rota.manobras[a.manobra].m - g.mAgora, mot.v * 3.6, a.manobra, a.nivel, a.toString(), dura)
                g.disse(a)
                livre = t / 1000.0 + dura
            }
        }
        return Fim("FIM", falas, mot.s, g)
    }

    /** Chegou, e cada virada foi avisada antes dela? */
    private fun confere(quem: String, rota: Rota, f: Fim) {
        assertEquals(quem, "CHEGOU", f.como)
        for ((i, x) in rota.manobras.withIndex()) {
            if (i == 0 || x.vira == Vira.CHEGADA) continue
            val junto = f.falas.any { it.manobra == i - 1 && it.nivel == Guia.Nivel.PERTO && "logo depois" in it.texto }
            val perto = f.falas.firstOrNull { it.manobra == i && it.nivel == Guia.Nivel.PERTO }
            assertTrue("$quem: a manobra $i (${x.vira}) ficou sem aviso", junto || perto != null)
            val espaco = x.m - rota.manobras[i - 1].ateM
            if (perto != null && !junto && espaco > 60) {
                val sobra = perto.dist - perto.kmh / 3.6 * perto.dura
                assertTrue("$quem: \"${perto.texto}\" acabou ${-sobra.roundToInt()} m depois da virada", sobra > -8)
            }
        }
        // cada aviso uma vez só
        assertEquals(quem, f.falas.size, f.falas.distinctBy { it.manobra to it.nivel }.size)
    }

    @Test
    fun asViagensChegamComTodasAsViradasAvisadas() {
        for (n in nomes) {
            val r = rota(n)
            for (semente in 1L..4L) for (erro in listOf(3.5, 7.0)) {
                confere("$n, semente $semente, GPS com $erro m", r, viaja(r, Motorista(r.lat, r.lon, cruzeiro(r), semente, erro)))
            }
        }
    }

    @Test
    fun semGpsPorUmQuilometroAsViradasContinuam() {
        val r = rota("sampa")
        for (semente in 1L..3L) confere("túnel $semente", r, viaja(r, Motorista(r.lat, r.lon, cruzeiro(r), semente), semGps = 1_200.0..2_200.0))
    }

    @Test
    fun quemPassaDaRuaEPercebidoLogo() {
        for ((n, k) in listOf("goiania" to 1, "goiania" to 5, "cuiaba" to 7)) {
            val r = rota(n)
            val x = r.manobras[k]
            // até a esquina, e reto dali em diante
            val la = ArrayList<Double>()
            val lo = ArrayList<Double>()
            for (i in r.lat.indices) if (r.acum[i] < x.m) { la += r.lat[i]; lo += r.lon[i] }
            var p = r.ponto(x.m)
            la += p[0]
            lo += p[1]
            val h = Math.toRadians(r.rumo(x.m - 25, 20.0))
            repeat(40) {
                p = doubleArrayOf(p[0] + 15 * cos(h) / 110_574.0, p[1] + 15 * sin(h) / (111_320.0 * cos(Math.toRadians(p[0]))))
                la += p[0]
                lo += p[1]
            }
            for (semente in 1L..4L) {
                val f = viaja(r, Motorista(la.toDoubleArray(), lo.toDoubleArray(), cruzeiro(r), semente))
                assertTrue("$n #$k: ${f.como}", f.como.startsWith("FORA"))
                assertTrue("$n #$k: percebeu ${(f.s - x.m).roundToInt()} m depois", f.s - x.m in 10.0..75.0)
            }
        }
    }

    // ---------- as frases ----------

    @Test
    fun asFrases() {
        assertEquals("Em 300 metros,", FalaRota.em(312.0))
        assertEquals("Em 1 quilômetro,", FalaRota.em(1_020.0))
        assertEquals("Em 1 quilômetro e meio,", FalaRota.em(1_430.0))
        assertTrue(FalaRota.em(640.0) in LocalTts.FIXED)
        assertEquals("BR 364", FalaRota.lido("BR-364"))
        assertEquals("RO 205", FalaRota.lido("RO-205"))
        assertEquals("Avenida Presidente Vargas", FalaRota.lido("Av. Pres. Vargas"))
        fun m(v: Vira, rua: String? = null, saida: Int? = null, ang: Int = 0, mesma: Boolean = false, fim: Boolean = false) =
            Manobra(v, 100.0, 100.0, rua, saida = saida, angulo = ang, mesmaRua = mesma, fimDaRua = fim)
        assertEquals("vire à direita na Rua Tal", FalaRota.acao(m(Vira.DIREITA, "Rua Tal")))
        assertEquals("vire à esquerda no Viaduto Tal", FalaRota.acao(m(Vira.ESQUERDA, "Viaduto Tal")))
        assertEquals("no fim da rua, vire à esquerda", FalaRota.acao(m(Vira.ESQUERDA, fim = true)))
        assertEquals("mantenha-se à direita para a Avenida Tal", FalaRota.acao(m(Vira.MANTER_DIREITA, "Avenida Tal")))
        assertEquals("na rotatória, pegue a segunda saída, em frente", FalaRota.acao(m(Vira.ROTATORIA, "Avenida Tal", 2, -57, mesma = true)))
        assertEquals("na rotatória, pegue a terceira saída, à esquerda, para a Rua Tal", FalaRota.acao(m(Vira.ROTATORIA, "Rua Tal", 3, -90)))
        // a primeira saída nunca é à esquerda: sem o lado, em vez de confundir
        assertEquals("na rotatória, pegue a primeira saída", FalaRota.acao(m(Vira.ROTATORIA, saida = 1, ang = -60)))
        assertEquals("de novo à direita", FalaRota.acaoCurta(m(Vira.DIREITA), m(Vira.DIREITA)))
        assertEquals("vire à esquerda", FalaRota.acaoCurta(m(Vira.ESQUERDA), m(Vira.DIREITA)))
        assertEquals("às 19 e 42", FalaRota.asHoras("19:42"))
        assertEquals("às 7 horas", FalaRota.asHoras("07:00"))
        assertEquals("à 1 e 5", FalaRota.asHoras("01:05"))
        assertEquals("ao meio-dia e 10", FalaRota.asHoras("12:10"))
        assertEquals("à meia-noite", FalaRota.asHoras("00:00"))
        val meioDia = java.util.Calendar.getInstance().apply { set(2026, 11, 22, 12, 0, 0) }.timeInMillis
        assertEquals("Rota para Shopping Tal: 12 quilômetros, cerca de 20 minutos, chegada ao meio-dia e 20.", FalaRota.resumo("Shopping Tal, Avenida X", 12_100.0, 1_200.0, meioDia))
        assertEquals("Falta 1 quilômetro, cerca de 2 minutos. Você chega ao meio-dia e 2.", FalaRota.falta(1_000.0, 130.0, meioDia))
        assertEquals("350 m", FalaRota.distanciaCurta(340.0))
        assertEquals("1,2 km", FalaRota.distanciaCurta(1_240.0))
        assertEquals("1 h 05", FalaRota.tempoCurto(3_900.0))
    }

    // ---------- o serviço de rotas ----------

    private val destino = Navegador.Alvo("Lugar", 1.51, 2.51)

    @Test
    fun oPedidoLevaORumoSoAndando() {
        val base = "https://x/driving/"
        assertEquals(
            "https://x/driving/2.500000,1.500000;2.510000,1.510000?steps=true&overview=false&geometries=polyline6&alternatives=false",
            Navegador.endereco(base, 1.5, 2.5, null, destino),
        )
        assertTrue(Navegador.endereco(base, 1.5, 2.5, 359.8, destino).endsWith("&bearings=0,45;&radiuses=60;unlimited"))
    }

    @Test
    fun cadaFalhaDoServico() {
        val boa = Cidade.rota(0.0, 0.0, null, 300.0, 250.0)
        // sem rua no sentido do carro: pede de novo sem o sentido
        val urls = ArrayList<String>()
        Navegador.pede = { u -> urls += u; if ("bearings" in u) Navegador.Resposta(400, "{\"code\":\"NoSegment\"}") else Navegador.Resposta(200, boa) }
        assertNotNull(Navegador.calcula(1.5, 2.5, 90.0, destino).rota)
        assertEquals(2, urls.size)
        // o primeiro servidor fora do ar: o segundo
        urls.clear()
        Navegador.pede = { u -> urls += u; if ("project-osrm" in u) Navegador.Resposta(502, "<html>") else Navegador.Resposta(200, boa) }
        assertNotNull(Navegador.calcula(1.5, 2.5, null, destino).rota)
        assertEquals(2, urls.size)
        // sem internet
        Navegador.pede = { throw IOException("x") }
        assertEquals(Navegador.Falha.SEM_NET, Navegador.calcula(1.5, 2.5, null, destino).falha)
        // sem caminho (uma ilha): não pergunta ao segundo, que tem o mesmo mapa
        urls.clear()
        Navegador.pede = { u -> urls += u; Navegador.Resposta(400, "{\"code\":\"NoRoute\"}") }
        assertEquals(Navegador.Falha.SEM_CAMINHO, Navegador.calcula(1.5, 2.5, null, destino).falha)
        assertEquals(1, urls.size)
        Navegador.pede = { Navegador.Resposta(429, "") }
        assertEquals(Navegador.Falha.SERVICO, Navegador.calcula(1.5, 2.5, null, destino).falha)
    }

    // ---------- o navegador, numa cidade de mentira ----------

    private inner class Volta(val alvo: Navegador.Alvo, semente: Long) {
        val json: String = Cidade.rota(0.0, 20.0, null, Cidade.leste(alvo.lon), Cidade.norte(alvo.lat))
        val rota: Rota = Rota.deOsrm(json)!!
        val mot = Motorista(rota.lat, rota.lon, { 45.0 }, semente)
        val telas = LinkedHashSet<String>()

        init {
            Navegador.pede = { Cidade.responde(it) }
            assertTrue(Navegador.paraTeste(app, alvo, json))
        }

        fun passo() {
            ShadowSystemClock.advanceBy(Duration.ofMillis(500))
            val t = SystemClock.elapsedRealtime()
            mot.anda(0.5)
            passos++
            Navegador.passoDeTeste(if (passos % 2 == 0) mot.fix(t) else null, t)
            Navegador.esperaLinhas()
            Navegador.tela?.let { telas += listOfNotNull(it.dist, it.rua, it.aviso).joinToString(" | ") }
        }

        var passos = 0

        fun ate(max: Int = 2_000, quando: () -> Boolean): Boolean {
            var n = 0
            while (n++ < max) {
                passo()
                if (quando()) return true
            }
            return false
        }

        /** O motorista segue reto para o norte por [m] metros, sem ligar para a rota. */
        fun reto(m: Int) = mot.novo(DoubleArray(m / 50 + 1) { Cidade.lat(20.0 + it * 50) }, DoubleArray(m / 50 + 1) { Cidade.lon(0.0) })
    }

    @Test
    fun aViagemInteiraNoNavegador() {
        val v = Volta(Cidade.alvo(700.0, 850.0), 1)
        assertTrue("não chegou: ${v.telas.lastOrNull()}", v.ate { !Navegador.ativo })
        assertEquals("nenhum pedido novo numa viagem certa", 0, Cidade.pedidos)
        assertTrue(v.telas.any { it.startsWith("300 m | Rua 107") })
        assertTrue(v.telas.last().startsWith("Você chegou | Praça de Mentira"))
        assertNull(Navegador.tela)
        assertFalse(arquivo.exists())
    }

    @Test
    fun quemErraARuaGanhaOutroCaminho() {
        val v = Volta(Cidade.alvo(700.0, 850.0), 2)
        v.reto(700)
        assertTrue(v.ate { Cidade.pedidos > 0 })
        assertTrue("percebeu a ${v.mot.s.roundToInt()} m (a virada era a 80)", v.mot.s in 95.0..170.0)
        assertTrue("o pedido leva para onde o carro anda", Cidade.ultimoComRumo)
        assertEquals(Guia.Onde.NA_ROTA, Navegador.ondeDeTeste())
        assertTrue(v.telas.any { "Refazendo o caminho" in it })
        // agora obedece à rota nova
        val r = Rota.deOsrm(Cidade.rota(0.0, 20.0 + v.mot.s, 0.0, 700.0, 850.0))!!
        v.mot.novo(r.lat, r.lon)
        assertTrue(v.ate { !Navegador.ativo })
        assertEquals(1, Cidade.pedidos)
    }

    @Test
    fun semInternetInsisteSemPressaERefazQuandoOSinalVolta() {
        val v = Volta(Cidade.alvo(700.0, 850.0), 3)
        v.reto(3_000)
        var tentativas = 0
        Navegador.pede = { if ("project-osrm" in it) tentativas++; throw IOException("sem sinal") }
        repeat(120) { v.passo() }
        assertTrue("tentou $tentativas vezes em 1 minuto", tentativas in 6..12)
        assertTrue(v.telas.last(), "Sem internet" in v.telas.last())
        Navegador.pede = { Cidade.responde(it) }
        assertTrue("refaz em até 7 s", v.ate(14) { Navegador.ondeDeTeste() == Guia.Onde.NA_ROTA })
    }

    @Test
    fun aCasaAcabaEmSilencioAntesDoPortao() {
        val v = Volta(Cidade.alvo(700.0, 850.0, casa = true), 4)
        assertTrue(v.ate { !Navegador.ativo })
        assertTrue("acabou a ${(v.mot.total - v.mot.s).roundToInt()} m", v.mot.total - v.mot.s in 90.0..135.0)
        assertTrue(v.telas.none { "Você chegou" in it })
    }

    @Test
    fun desligarNoMeioGuardaEPertoDoFimEncerra() {
        val longe = Volta(Cidade.alvo(700.0, 850.0), 5)
        repeat(60) { longe.passo() }
        Navegador.onCarOff(app)
        assertFalse(Navegador.ativo)
        assertTrue("a rota fica guardada", arquivo.exists())
        // o carro liga de novo: continua, procurando onde está, sem precisar pedir de novo se já está nela
        Navegador.pede = { throw IOException("garagem sem sinal") }
        Navegador.onCarOn(app)
        Navegador.esperaLinhas()
        assertTrue(Navegador.ativo)
        assertEquals("Siga", Navegador.tela?.dist ?: "Siga")
        assertTrue(longe.ate(40) { Navegador.ondeDeTeste() == Guia.Onde.NA_ROTA })
        assertTrue(longe.ate { longe.mot.total - longe.mot.s < 200 })
        Navegador.onCarOff(app)
        assertFalse(Navegador.ativo)
        assertFalse("perto do destino, acabou", arquivo.exists())
    }

    @Test
    fun rotaVelhaNaoVolta() {
        val v = Volta(Cidade.alvo(700.0, 850.0), 6)
        repeat(20) { v.passo() }
        Navegador.onCarOff(app)
        val p = Config.prefsOf(app)
        p.edit().putLong("v130_rota_viva", System.currentTimeMillis() - 4 * 3_600_000L).commit()
        Navegador.onCarOn(app)
        Navegador.esperaLinhas()
        assertFalse(Navegador.ativo)
        assertFalse(arquivo.exists())
    }

    @Test
    fun encerrarPedeDoisToques() {
        Volta(Cidade.alvo(700.0, 850.0), 7).passo()
        assertFalse(Navegador.toqueEncerrar())
        assertTrue(Navegador.ativo)
        Navegador.esperaLinhas()
        assertTrue(Navegador.tela!!.confirmaFim)
        // depois de 4 s, o primeiro toque já não vale
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        assertFalse(Navegador.toqueEncerrar())
        assertTrue(Navegador.toqueEncerrar())
        assertFalse(Navegador.ativo)
    }

    // ---------- a voz ----------

    @Test
    fun osPedidosSobreARota() {
        fun o(s: String) = Navegador.ordem(s)
        for (s in listOf("Encerra a rota", "Jarvis, cancela a rota por favor", "para a rota", "fecha a navegação", "desliga a rota")) assertEquals(s, Navegador.Ordem.ENCERRAR, o(s))
        for (s in listOf("Quanto falta?", "quanto tempo falta pra chegar", "que horas eu chego?", "falta muito?", "quantos quilômetros faltam")) assertEquals(s, Navegador.Ordem.FALTA, o(s))
        for (s in listOf("repete", "qual a próxima curva?", "o que eu faço agora?", "onde eu viro?", "pra onde eu vou")) assertEquals(s, Navegador.Ordem.REPETE, o(s))
        for (s in listOf("abre no Waze", "joga a rota no Waze", "continua no waze")) assertEquals(s, Navegador.Ordem.WAZE, o(s))
        for (s in listOf("tira a voz da rota", "silencia a rota", "desliga a voz da navegação")) assertEquals(s, Navegador.Ordem.CALA, o(s))
        for (s in listOf("volta a voz da rota", "liga a voz da rota")) assertEquals(s, Navegador.Ordem.VOZ, o(s))
        for (s in listOf("refaz a rota", "recalcula o caminho")) assertEquals(s, Navegador.Ordem.REFAZ, o(s))
        // o resto segue para o Claude (ou para o portão)
        for (s in listOf(
            "abre o portão", "fecha o portão", "quanto falta para a revisão?", "abre o Waze", "me leva para o shopping", "para a música",
            "desliga o ar", "quanto falta de combustível", "que horas são", "encerra a conversa", "tira do painel", "cancela",
        )) assertNull(s, o(s))
        // sem rota aberta, nada é dela
        assertNull(Navegador.comando(app, "encerra a rota"))
        Volta(Cidade.alvo(700.0, 850.0), 8).passo()
        assertTrue(Navegador.comando(app, "quanto falta?")!!.startsWith("Falta"))
        assertTrue(Navegador.comando(app, "repete")!!.contains("vire à direita na Avenida 201"))
        assertEquals("Rota encerrada.", Navegador.comando(app, "encerra a rota"))
        assertFalse(Navegador.ativo)
    }

    @Test
    fun paraCasaEParaOTrabalhoDiretoSoComAFraseInteira() {
        for (s in listOf("me leva pra casa", "Jarvis, me leva para casa", "vamos pra casa", "rota para casa", "navega até casa")) assertEquals(s, true, Brain.rotaDireta(s))
        for (s in listOf("me leva pro trabalho", "rota para o trabalho", "bora pro serviço")) assertEquals(s, false, Brain.rotaDireta(s))
        for (s in listOf("me leva pra casa da minha mãe", "rota para Casas Bahia", "quanto tempo até o trabalho", "abre o portão de casa", "vou pra casa", "não me leva pra casa")) {
            assertNull(s, Brain.rotaDireta(s))
        }
    }

    @Test
    fun oNavegadorEscolhido() {
        val c = Config(app)
        // quem tinha o Waze passa para a rota daqui uma vez; depois vale a escolha
        c.p.edit().putString("nav_app", "waze").putString("schema", "1").remove("nav_default_jarvis").commit()
        assertEquals("jarvis", Config(app).navApp)
        Config(app).navApp = "waze"
        assertEquals("waze", Config(app).navApp)
        Config(app).importText("navegador=jarvis")
        assertEquals("jarvis", Config(app).navApp)
        Brain.reload(app)
        assertEquals("jarvis", Brain.navFor(null))
        assertEquals("waze", Brain.navFor("waze"))
        assertEquals("maps", Brain.navFor("maps"))
        assertEquals("jarvis", Config.NAV_APPS.first().second)
        assertEquals(SaidaDeCasa.QUESTION_JARVIS, SaidaDeCasa.question(Config(app)))
        // "sim", "pode", "abre a rota" continuam sendo a resposta da pergunta nova
        assertTrue("rota" in Brain.objectsFor(SaidaDeCasa.QUESTION_JARVIS))
    }

    private fun posicao(e: Double, n: Double) = Location("gps").apply {
        latitude = Cidade.lat(n)
        longitude = Cidade.lon(e)
        accuracy = 4f
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    @Test
    fun paraCasaPelaVoz() {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        Config(app).setHome(Cidade.lat(850.0), Cidade.lon(700.0))
        Brain.reload(app)
        Navegador.onLocation(posicao(0.0, 20.0))
        Navegador.pede = { Cidade.responde(it) }
        val r = Brain.doNavigate("casa", null, false)
        assertTrue(r, r.startsWith("Rota para casa: 1 quilômetro e meio, cerca de "))
        assertTrue(Navegador.ativo)
        assertTrue("o mapa com a rota", Config(app).estradaMapa)
        assertTrue("guardada", org.json.JSONObject(arquivo.readText()).has("osrm"))
        shadowOf(Looper.getMainLooper()).idle()
        val i = generateSequence { shadowOf(app).nextStartedActivity }.last()
        assertEquals(MainActivity::class.java.name, i.component?.className)
        assertEquals(Abas.ESTRADA, i.getIntExtra(MainActivity.EXTRA_TAB, -1))
        // pedida no Waze, a daqui sai (duas vozes guiando atrapalham)
        shadowOf(app).checkActivities(false)
        assertEquals("Navegação para casa iniciada no Waze.", Brain.doNavigate("casa", "waze", false))
        assertFalse(Navegador.ativo)
        assertFalse("a aba Estrada volta para o modo Carro, como estava", Config(app).estradaMapa)
    }

    @Test
    fun semInternetDizPorQueESemServicoVaiPeloWaze() {
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        Config(app).setHome(Cidade.lat(850.0), Cidade.lon(700.0))
        Brain.reload(app)
        shadowOf(app).checkActivities(false)
        Navegador.onLocation(posicao(0.0, 20.0))
        assertTrue(Brain.doNavigate("casa", null, false).startsWith("Estou sem internet para calcular a rota"))
        assertFalse(Navegador.ativo)
        Navegador.pede = { Navegador.Resposta(503, "") }
        assertEquals("O serviço de rotas não respondeu agora. Navegação para casa iniciada no Waze.", Brain.doNavigate("casa", null, false))
        val i = generateSequence { shadowOf(app).nextStartedActivity }.last()
        assertEquals("com.waze", i.`package`)
        assertEquals(Intent.ACTION_VIEW, i.action)
    }

    // ---------- o mapa aberto ----------

    private fun pedaco() = javaClass.classLoader!!.getResourceAsStream("rotas/ruas-14-5638-8909.pbf")!!.use { MapaAberto.ler(it.readBytes(), 14, 5638, 8909) }

    @Test
    fun oMapaAberto() {
        val p = pedaco()
        assertTrue("${p.vias.size} vias", p.vias.size > 100)
        assertTrue(p.vias.all { it.classe in 0..4 })
        assertTrue(p.nomes.any { it.nome == "Avenida Miguel Sutil" })
        assertEquals(0, MapaAberto.classeDe("trunk", false))
        assertEquals(3, MapaAberto.classeDe("motorway", true))
        assertNull("prédio, trilho e trilha ficam de fora", MapaAberto.classeDe("rail", false))
        assertNull(MapaAberto.classeDe("path", false))
        // os pedaços do caminho: poucos, sem repetir, e todos os que a tela pede em cada ponto da rota (com a câmera de perto)
        val r = rota("cuiaba")
        val todos = MapaAberto.doCaminho(r)
        assertEquals(todos.size, todos.toSet().size)
        assertTrue("${todos.size} pedaços para ${(r.totalM / 1000).roundToInt()} km", todos.size in 6..40)
        val olhos = VistaRota(r)
        var m = 0.0
        while (m < r.totalM) {
            val o = olhos.naRota(m)
            val faltam = MapaAberto.daVista(o.lat, o.lon, o.rumo, 1.2).filter { it !in todos }
            assertTrue("em $m faltam $faltam", faltam.isEmpty())
            m += 200
        }
    }

    @Test
    fun aRotaPassaPorCimaDasRuas() {
        // a rota e as ruas vêm de serviços diferentes, com contas diferentes: a linha tem de cair em cima da avenida
        val r = rota("cuiaba")
        val olhos = VistaRota(r)
        val p = pedaco()
        val o = olhos.naRota(11_200.0)
        val v = olhos.monta(o, 11_200.0, r.manobras[10], false, p.vias, p.nomes)
        val t = v.rota!!
        assertEquals(0.0, t.xs[0], 0.5)
        assertEquals(0.0, t.zs[0], 0.5)
        for (i in t.xs.indices step 5) {
            if (t.zs[i] !in 0.0..400.0) continue
            val perto = v.vias.filter { it.xs.size > 1 }.minOf { w -> (1 until w.xs.size).minOf { k -> dist(t.xs[i], t.zs[i], w.xs[k - 1], w.zs[k - 1], w.xs[k], w.zs[k]) } }
            assertTrue("a ${t.zs[i].roundToInt()} m a linha está a $perto m da rua", perto < 4.0)
        }
    }

    private fun dist(x: Double, y: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val l2 = (bx - ax) * (bx - ax) + (by - ay) * (by - ay)
        val q = if (l2 < 1e-9) 0.0 else (((x - ax) * (bx - ax) + (y - ay) * (by - ay)) / l2).coerceIn(0.0, 1.0)
        return Math.hypot(x - ax - q * (bx - ax), y - ay - q * (by - ay))
    }

    @Test
    fun comRotaAbertaOMapaNaoPedeNadaAoTomTom() {
        val c = Config(app)
        c.tomtomKey = "chave-de-teste"
        try {
            Volta(Cidade.alvo(700.0, 850.0), 9).passo()
            c.estradaMapa = true
            val antes = MapaRuas.contagem(app)
            KeepAlive.screenVisible = true
            Abas.current = Abas.ESTRADA
            MapaRuas.onLocation(app, 1.5, 2.5, 0.0, 40.0)
            assertEquals(antes, MapaRuas.contagem(app))
            assertTrue("a vista é a da rota", MapaRuas.vista(app) === Navegador.vista() || MapaRuas.vista(app).status != null)
        } finally {
            KeepAlive.screenVisible = false
            Abas.current = Abas.JARVIS
            c.tomtomKey = ""
        }
    }

    // ---------- o mapa andando liso ----------

    @Test
    fun aImagemLevadaBateComOMapaDesenhadoDeNovo() {
        // o chão é plano: andar, girar e afastar a câmera têm de dar o mesmo que desenhar tudo de novo do lugar novo
        val cena = CenaArt(TelaArt(app))
        val r = RectF(36f, 105f, 1254f, 831f)
        val base = Pose(1_000.0, 2_000.0, 0.96, 40.0)
        val h = Math.toRadians(40.0)
        var pior = 0.0
        for (andou in listOf(0.0, 7.0, 25.0)) for (giro in listOf(-25.0, 0.0, 9.0, 30.0)) for (longe in listOf(1.25, 1.7)) {
            val x = 1_000.0 + andou * sin(h) / 0.96
            val y = 2_000.0 + andou * cos(h) / 0.96
            for (gx in listOf(-150.0, 0.0, 60.0, 170.0)) for (gz in listOf(-30.0, 20.0, 90.0, 260.0, 480.0)) {
                val levado = cena.levado(r, base, 1.3, x, y, 40.0 + giro, longe, gx, gz)
                val dz = gz - andou
                val g = Math.toRadians(giro)
                val direto = cena.direto(r, longe, gx * cos(g) - dz * sin(g), gx * sin(g) + dz * cos(g))
                if (r.contains(direto[0], direto[1])) pior = maxOf(pior, Math.hypot((levado[0] - direto[0]).toDouble(), (levado[1] - direto[1]).toDouble()))
            }
        }
        assertTrue("$pior px", pior < 0.5)
    }

    @Test
    fun oMapaAndaSemPulosComOGpsBalancando() {
        Config(app).estradaMapa = true
        KeepAlive.screenVisible = true
        Abas.current = Abas.ESTRADA
        try {
            val r = rota("goiania")
            assertTrue(Navegador.paraTeste(app, Navegador.Alvo("Lugar", r.lat.last(), r.lon.last()), json("goiania")))
            val mot = Motorista(r.lat, r.lon, cruzeiro(r), 7, 4.0)
            val cena = CenaArt(TelaArt(app))
            val vista = RectF(0f, 0f, 812f, 484f)
            val c = Canvas(Bitmap.createBitmap(812, 484, Bitmap.Config.ARGB_8888))
            var antes: Pose? = null
            var pior = 0.0
            var giro = 0.0
            var paraTras = 0
            var quadros = 0
            while (mot.s < 900.0) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(50))
                mot.anda(0.05)
                if (++quadros % 10 == 1) {
                    val t = SystemClock.elapsedRealtime()
                    Navegador.passoDeTeste(if (quadros % 20 == 1) mot.fix(t) else null, t)
                }
                cena.drawMapa3D(c, vista, Navegador.vista(), Cena(speed = mot.v * 3.6), SystemClock.uptimeMillis())
                if (quadros > 60 && mot.v > 3.0) assertEquals("andando, pede outro quadro", CenaArt.FRAME_MS, cena.nextFrameMs)
                val p = cena.naTela ?: continue
                antes?.let { a ->
                    val d = Math.hypot(p.cx - a.cx, p.cy - a.cy) * p.k
                    // o quanto o quadro andou a mais ou a menos que o carro
                    if (quadros > 20) pior = maxOf(pior, abs(d - mot.v * 0.05))
                    val g = abs(((p.rumo - a.rumo) % 360 + 540) % 360 - 180)
                    giro = maxOf(giro, g)
                    val para = Math.toDegrees(Math.atan2(p.cx - a.cx, p.cy - a.cy))
                    if (d > 0.3 && abs(((para - p.rumo) % 360 + 540) % 360 - 180) > 100) paraTras++
                }
                antes = p
            }
            // sem isto, a tela pulava de 5 a 8 metros, duas vezes por segundo
            assertTrue("um quadro errou $pior m", pior < 1.6)
            assertTrue("girou $giro graus num quadro", giro < 5.0)
            assertTrue("$paraTras quadros para trás em $quadros", paraTras < quadros / 100)
            // a imagem do mapa é desenhada só duas vezes por segundo
            assertTrue("${cena.mapasDesenhados} imagens em $quadros quadros", cena.mapasDesenhados <= quadros / 10 + 1)
        } finally {
            KeepAlive.screenVisible = false
            Abas.current = Abas.JARVIS
        }
    }

    // ---------- as telas ----------

    private fun desenhar(v: View, w: Int, h: Int, name: String) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, v.measuredWidth, v.measuredHeight)
        val bmp = Bitmap.createBitmap(v.measuredWidth, v.measuredHeight, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(app.getColor(R.color.bg))
        v.draw(c)
        val dir = File("build/telas").apply { mkdirs() }
        Telas.out(dir, "$name.png").use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("tela $name: ${v.measuredWidth}x${v.measuredHeight}")
    }

    /** O carro a [m] metros na rota de Cuiabá, com as ruas de verdade em volta. */
    private fun momento(m: Double, escala: Double = 1.7): Pair<MapaRuas.Vista, RotaTela> {
        val r = rota("cuiaba")
        val g = Guia(r)
        g.perdido()
        var t = 1_000L
        for (k in 6 downTo 0) {
            val s = m - k * 12
            val p = r.ponto(s)
            g.posicao(Guia.Fix(p[0], p[1], r.rumo(s), 45.0, 4.0, t))
            t += 1_000
        }
        assertEquals(Guia.Onde.NA_ROTA, g.onde)
        val olhos = VistaRota(r)
        val p = pedaco()
        val v = olhos.monta(olhos.naRota(g.mAgora), g.mAgora, g.manobra, false, p.vias, p.nomes, escala)
        val relogio = java.util.Calendar.getInstance().apply { set(2026, 11, 22, 19, 24, 0) }.timeInMillis
        return v to Navegador.telaDe(r, g, Ritmo(), t - 1_000, "Parque Mãe Bonifácia, Cuiabá", false, false, false, false, true, relogio)
    }

    private fun dados(rota: RotaTela?, mapa: MapaRuas.Vista?, modoMapa: Boolean = true) = EstradaData(
        clock = "19:24", outside = 29, speed = 47, stale = false, gear = "D", engineOn = false, rpm = null, ev = true, fuel = 62, fuelRange = 512,
        battery = 48, evRange = 31, tyres = listOf(241, 241, 238, 238), tyreAlerts = List(4) { false }, homeKm = 14, range = 543, limit = 60, limitSource = "mapa",
        scene = Cena(speed = 47.0), modoMapa = modoMapa, mapa = mapa, rota = rota,
    )

    @Test
    fun telaDaRotaNoMapa() {
        val v = EstradaView(app)
        val (vista, tela) = momento(11_195.0)
        v.show(dados(tela, vista))
        desenhar(v, 1280, 566, "130-rota-no-mapa")
        assertTrue(v.contentDescription.toString(), "rota, 100 m: Avenida Miguel Sutil" in v.contentDescription)
        // os botões: cada um avisa o seu
        val toques = ArrayList<Int>()
        v.onRota = { toques += it }
        val a = v.rotaParaTeste
        for (b in listOf(a.btFim, a.btWaze, a.btVoz, a.cartao)) {
            v.onTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, b.centerX(), b.centerY(), 0))
        }
        assertEquals(listOf(EstradaView.ROTA_FIM, EstradaView.ROTA_WAZE, EstradaView.ROTA_VOZ, EstradaView.ROTA_REPETE), toques)
        // nada em cima de nada
        assertTrue(a.cartao.bottom < a.barra.top)
        assertTrue(a.btFim.left > a.barra.left && a.btFim.right < a.btWaze.left && a.btWaze.right < a.btVoz.left && a.btVoz.right <= a.barra.right)
    }

    @Test
    fun telaDaRotaNoMeioDaCurva() {
        // a imagem desenhada antes da curva, levada para 0,45 s depois: as ruas chegam até as beiras
        val r = rota("cuiaba")
        val olhos = VistaRota(r)
        val p = pedaco()
        val x = r.manobras.first { it.m > 12_000 && it.vira == Vira.DIREITA }
        val em = SystemClock.uptimeMillis()
        val m = x.m - 6
        val v = olhos.monta(olhos.naRota(m), m, x, false, p.vias, p.nomes, 1.3, olhos.passeioNaRota(m, 28.0, em))
        val view = EstradaView(app)
        view.show(dados(momento(12_200.0).second, v))
        desenhar(view, 1280, 566, "135-rota-antes-da-curva")
        ShadowSystemClock.advanceBy(Duration.ofMillis(450))
        desenhar(view, 1280, 566, "136-rota-no-meio-da-curva")
        assertEquals("a mesma imagem, levada", 1, view.cenaParaTeste.mapasDesenhados)
    }

    @Test
    fun telaDaRotaEmPeENoModoCarro() {
        val (vista, tela) = momento(11_195.0)
        val v = EstradaView(app)
        v.show(dados(tela, vista))
        desenhar(v, 720, 1052, "131-rota-em-pe")
        val c = EstradaView(app)
        c.show(dados(tela, null, modoMapa = false))
        desenhar(c, 1280, 566, "132-rota-no-modo-carro")
        assertTrue(c.rotaParaTeste.barra.isEmpty)
    }

    @Test
    fun telaDoPopupComARota() {
        val (_, tela) = momento(11_195.0)
        val v = EstradaPopupView(app)
        v.show(dados(null, null))
        v.measure(0, 0)
        val antes = v.measuredHeight
        v.show(dados(tela, null))
        desenhar(v, 0, 0, "133-popup-com-a-rota")
        assertTrue("cresce para caber a rota", v.measuredHeight > antes)
        // os botões continuam embaixo: o toque desce junto
        val d = app.resources.displayMetrics.density
        assertEquals(EstradaPopupView.SHRINK, v.actionAt(40 * d, v.measuredHeight - 30 * d))
        assertEquals(EstradaPopupView.NONE, v.actionAt(40 * d, 20 * d))
    }

    @Test
    fun telaSemRotaTemOBotaoDeComecar() {
        val v = EstradaView(app)
        v.show(dados(null, MapaRuas.Vista(MapaRuas.PARADO)))
        desenhar(v, 1280, 566, "134-mapa-sem-rota")
        val toques = ArrayList<Int>()
        v.onRota = { toques += it }
        // em cima do botão Carro/Mapa, na direita
        val x = 1280 * 0.62f
        for (y in 380..500 step 10) v.onTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, x, y.toFloat(), 0))
        assertTrue("toques: $toques", EstradaView.ROTA_NOVA in toques)
    }

    @Test
    fun leituraVelhaNaoRedesenhaSemParar() {
        assertEquals(4_200L, MainActivity.staleCheckIn(1_000L, 5_000L))
        assertEquals(200L, MainActivity.staleCheckIn(5_000L, 5_000L))
        // com o carro desligado a leitura fica velha: nada a conferir (antes, um pedido atrás do outro)
        assertNull(MainActivity.staleCheckIn(60_000L, 15_000L))
        assertNull(MainActivity.staleCheckIn(null, 5_000L))
    }

    @Test
    fun digitarSoParado() {
        assertTrue(RotaDialogo.podeDigitar(null))
        assertTrue(RotaDialogo.podeDigitar(0.0))
        assertFalse(RotaDialogo.podeDigitar(30.0))
    }
}
