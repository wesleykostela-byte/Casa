package com.wesley.carhome

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.TextView
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Calendar
import org.robolectric.annotation.Config as RoboConfig

/**
 * v100, o Mark 100 (pedidos do Wesley em 15/12): a bolinha na janelinha (ouvindo, pensando, falando), a abertura ao ligar
 * o carro, os protocolos por voz, o placar da economia, o posto no caminho e o pneu perdendo pressão aos poucos.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V100Test {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun limpa() {
        PostoNoCaminho.resetForTest()
    }

    @After
    fun depois() {
        PostoNoCaminho.resetForTest()
    }

    private fun salvar(bmp: Bitmap, name: String) {
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("tela $name: ${bmp.width}x${bmp.height}")
    }

    // ---------- a janelinha com a bolinha ----------

    private fun janelinha(head: String, text: String, mode: OrbArt.Mode, t: Float, energy: Float, name: String) {
        val title = TextView(app).apply {
            setTextColor(OverlayService.titleColor(mode))
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            this.text = head
        }
        val body = TextView(app).apply {
            setTextColor(0xFFE6E9EC.toInt())
            textSize = 20f
            maxLines = 8
            setLineSpacing(0f, 1.15f)
            this.text = text
            visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }
        val (box, orb) = OverlayService.buildCard(app, title, body)
        orb.mode = mode
        orb.frozen = t to energy
        val w = 768
        box.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        box.layout(0, 0, w, box.measuredHeight)
        // a janelinha por cima de um fundo escuro qualquer (o Waze)
        val bmp = Bitmap.createBitmap(w + 40, box.measuredHeight + 40, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF2B3A4A.toInt())
        c.translate(20f, 20f)
        box.draw(c)
        assertTrue("a bolinha tem tamanho", orb.width > 50)
        salvar(bmp, name)
    }

    @Test
    fun janelinhaOuvindoPensandoFalando() {
        janelinha("Ouvindo", "“liga lá no hortifrúti e vê se tem lichia”", OrbArt.Mode.LISTENING, 1.3f, 0.8f, "56-janelinha-ouvindo")
        janelinha("Pensando...", "Você: protocolo viagem para Cuiabá", OrbArt.Mode.THINKING, 2.1f, 0f, "57-janelinha-pensando")
        janelinha(
            "Falando", "Protocolo viagem ativado: Waze com a rota pronta, pop-up da Estrada por cima, vista do mapa e música tocando.",
            OrbArt.Mode.SPEAKING, 3.4f, 0.7f, "58-janelinha-falando",
        )
    }

    @Test
    fun aCorDoTituloSegueABolinha() {
        assertEquals(0xFF3ED6EA.toInt(), OverlayService.titleColor(OrbArt.Mode.LISTENING))
        assertEquals(0xFFFFFFFF.toInt(), OverlayService.titleColor(OrbArt.Mode.SPEAKING))
        // a voz inventada fica entre 0,15 e 0,95 (só para o movimento)
        for (k in 0 until 200) {
            val v = JarvisOrbView.speech(k * 0.037f)
            assertTrue(v in 0.15f..0.95f)
        }
    }

    // ---------- a abertura ----------

    private fun abertura(w: Int, h: Int, ms: Long, name: String) {
        val v = AberturaView(app, 100)
        v.frozenMs = ms
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        // a tela da BYD por baixo (um cinza azulado), para ver o fundo escurecendo
        c.drawColor(0xFF4A5A6A.toInt())
        v.draw(c)
        salvar(bmp, name)
    }

    @Test
    fun aberturaQuadroAQuadro() {
        abertura(1280, 604, 450, "59-abertura-1-mostrador")
        abertura(1280, 604, 1_150, "60-abertura-2-bolinha")
        abertura(1280, 604, 2_100, "61-abertura-3-online")
        abertura(604, 1280, 2_100, "62-abertura-em-pe")
    }

    @Test
    fun aberturaSoNaPartidaDeVerdade() {
        val now = 10 * 60_000L
        // o vigia viu o carro desligado e agora ligado: partida
        assertTrue(Abertura.realStart(false, true, 0L, now))
        // app recém-aberto, o carro visto ligado há 30 s: a central reabriu o app (não é partida)
        assertFalse(Abertura.realStart(null, true, now - 30_000L, now))
        // app recém-aberto, sem o carro visto ligado (o desligar foi visto): partida
        assertTrue(Abertura.realStart(null, true, 0L, now))
        // o carro já estava ligado: nada
        assertFalse(Abertura.realStart(true, true, now - 1_000L, now))
        assertFalse(Abertura.realStart(false, false, 0L, now))
        // fora do P (a ré logo depois de ligar) ou andando: sem abertura; a de 10 minutos atrás segura a próxima
        val wall = 1_800_000_000_000L
        assertTrue(Abertura.allowed(true, 0L, wall, "P", 0.0))
        assertFalse(Abertura.allowed(true, 0L, wall, "R", 0.0))
        assertFalse(Abertura.allowed(true, 0L, wall, "P", 4.0))
        assertFalse(Abertura.allowed(true, wall - 10 * 60_000L, wall, "P", 0.0))
        assertTrue(Abertura.allowed(true, wall - 25 * 60_000L, wall, "P", 0.0))
        assertFalse(Abertura.allowed(false, 0L, wall, "P", 0.0))
    }

    // ---------- os protocolos ----------

    @Test
    fun protocolosPelaFrase() {
        assertEquals(Protocolo.Tipo.VIAGEM, Protocolo.parse("Jarvis, protocolo viagem")?.tipo)
        assertEquals(Protocolo.Tipo.CIDADE, Protocolo.parse("Protocolo cidade.")?.tipo)
        assertEquals(Protocolo.Tipo.CASA, Protocolo.parse("ativa o protocolo casa")?.tipo)
        assertEquals(Protocolo.Tipo.VIAGEM, Protocolo.parse("Jarvis inicia o protocolo de viagem")?.tipo)
        val p = Protocolo.parse("protocolo viagem para Cuiabá")
        assertEquals(Protocolo.Tipo.VIAGEM, p?.tipo)
        assertEquals("Cuiabá", p?.destino)
        assertEquals("Porto Velho, RO", Protocolo.parse("Jarvis, protocolo viagem até Porto Velho, RO")?.destino)
        // o destino só vale na viagem
        assertNull(Protocolo.parse("protocolo casa")?.destino)
        // outras frases seguem o caminho de sempre
        assertNull(Protocolo.parse("abre o portão"))
        assertNull(Protocolo.parse("o protocolo da viagem foi bom"))
        assertNull(Protocolo.parse("protocolo"))
    }

    // ---------- o placar da economia ----------

    private fun rec(end: Long, km: Double, liters: Double, bat: Double?, ev: Double = 0.0) =
        Semana.Rec(end - 3_600_000L, end, km, ev, km - ev, liters, 3_600_000L, 1_800_000L, 0, bat)

    @Test
    fun aContaDoPlacar() {
        val r = listOf(rec(1_000L, 100.0, 5.0, 20.0, ev = 40.0))
        // sedã: 100 km ÷ 13 × 6 = 46,15; King: 5 L × 6 = 30 + 20% de 18,3 kWh × 1,1 × R$ 1 = 4,03
        val c = Placar.conta(r, 6.0, 13.0, 1.0)
        assertEquals(46.15, c.sedanCost, 0.01)
        assertEquals(34.03, c.realCost, 0.01)
        assertEquals(12.12, c.saved, 0.01)
        // sem o preço do kWh, a tomada fica fora
        val sem = Placar.conta(r, 6.0, 13.0, null)
        assertNull(sem.kwh)
        assertEquals(16.15, sem.saved, 0.01)
        // o motor que carregou a bateria numa viagem desconta a outra; nunca abaixo de zero
        val duas = Placar.conta(listOf(rec(1L, 10.0, 0.5, 10.0), rec(2L, 10.0, 0.5, -15.0)), 6.0, 13.0, 1.0)
        assertEquals(0.0, duas.kwh!!, 0.0001)
        // viagens de antes da v100 (sem a bateria) contam só a gasolina
        val velha = Placar.conta(listOf(rec(1L, 10.0, 0.0, null, ev = 10.0)), 6.0, 13.0, 1.0)
        assertEquals(0.0, velha.kwh!!, 0.0001)
        assertEquals(10.0, velha.evKm, 0.0001)
    }

    private fun at(y: Int, m: Int, d: Int, h: Int): Long = Calendar.getInstance().apply {
        clear(); set(y, m - 1, d, h, 0, 0)
    }.timeInMillis

    @Test
    fun placarHojeSemanaEMes() {
        val now = at(2026, 12, 15, 21)
        val all = listOf(
            rec(at(2026, 12, 15, 8), 30.0, 0.5, 10.0, ev = 25.0),   // hoje
            rec(at(2026, 12, 12, 18), 120.0, 6.0, 30.0, ev = 40.0), // 3 dias atrás
            rec(at(2026, 12, 5, 10), 300.0, 17.0, 0.0, ev = 20.0),  // no mês, fora dos 7 dias
            rec(at(2026, 11, 28, 10), 500.0, 30.0, 0.0),            // fora do mês e dos 7 dias
        )
        val p = Placar.resumoOf(all, now, 6.0, 13.0, null)
        assertEquals(30.0, p.today.km, 0.001)
        assertEquals(150.0, p.week.km, 0.001)
        assertEquals(450.0, p.month.km, 0.001)
        val falado = Placar.spoken(p)
        assertTrue(falado, falado.startsWith("Comparando com um sedã a gasolina de 13,0 km por litro, você economizou hoje, R$ "))
        assertTrue(falado, falado.contains("nos últimos 7 dias, R$ "))
        assertTrue(falado, falado.contains("No mês foram 450 km, 19% no elétrico."))
        assertTrue(falado, falado.contains("A energia da tomada não entrou na conta"))
        assertTrue(Placar.spoken(null).contains("preço do litro"))
        assertTrue(Placar.weekLine(p)!!.startsWith("Placar da economia: R$ "))
        assertEquals(0.95, Placar.kwhOf("0,95")!!, 0.0001)
        assertNull(Placar.kwhOf("abc"))
    }

    @Test
    fun aViagemGuardaABateria() {
        val r = rec(5L, 12.0, 0.4, 7.5)
        val back = Semana.Rec.fromJson(JSONObject(r.toJson().toString()))
        assertEquals(7.5, back.batPct!!, 0.0001)
        // as viagens de antes da v100 não têm a bateria
        val velha = JSONObject(r.toJson().toString()).apply { remove("bateria_pct") }
        assertNull(Semana.Rec.fromJson(velha).batPct)
    }

    @Test
    fun abaViagemComOPlacar() {
        val now = System.currentTimeMillis()
        val minute = 60_000L
        val trip = Viagem.Trip(
            startedAt = now - 3 * 60 * minute, lastOnAt = now, startOdo = 41_200, odo = 41_312,
            startFuel = 80, fuel = 76, segStartFuel = 80, fuelUsedPct = 0.0,
            startBattery = 95.0, battery = 40.0, onMs = 3 * 60 * minute,
            engineMs = 20 * minute, engineKnownMs = 100 * minute, evKm = 70.0, otherKm = 42.0,
        )
        val all = listOf(rec(now - minute, 112.0, 1.9, 55.0, ev = 70.0), rec(now - 3 * 24 * 60 * minute, 240.0, 12.0, 20.0, ev = 60.0))
        val p = Placar.resumoOf(all, now, 6.39, 13.0, 0.95)
        val d = ViagemData(trip, "Terça, 15 de dezembro · saída às 18:10", "Viagem de hoje", 6.39, 12, 610, 25, emptyList(), placar = p)
        val v = ViagemView(app)
        v.show(d)
        val w = 1280
        val h = 492
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(app.getColor(R.color.bg))
        v.draw(c)
        salvar(bmp, "63-aba-viagem-placar")
    }

    // ---------- o posto no caminho ----------

    private fun posto(name: String, km: Int) = PostoNoCaminho.Posto(name, 1.5, 2.5, km * 1000, 60)

    @Test
    fun oPostoNoCaminho() {
        val postos = listOf(posto("Posto Atrás", 0), posto("Posto Trevo", 12), posto("Posto Rio", 140), posto("Posto Sol", 230), posto("Posto Longe", 400))
        val (next, last) = PostoNoCaminho.pick(postos, 280)
        assertEquals("Posto Trevo", next?.name)
        // 280 km de autonomia, 25 de reserva: até 255 km
        assertEquals("Posto Sol", last?.name)
        // sem nenhum com folga
        val (n2, l2) = PostoNoCaminho.pick(listOf(posto("Posto Longe", 300)), 280)
        assertEquals("Posto Longe", n2?.name)
        assertNull(l2)

        assertEquals(0, PostoNoCaminho.level(400, 200))
        assertEquals(1, PostoNoCaminho.level(330, 320))
        assertEquals(2, PostoNoCaminho.level(280, 350))

        val msg = PostoNoCaminho.message(2, true, 280, 350, next, last, true)
        assertEquals(
            "Atenção: com a autonomia de agora, uns 280 km, não dá para chegar em casa: são uns 350 km pela estrada. " +
                "O próximo posto na rota é o Posto Trevo, daqui a uns 12 km. O último que dá com folga é o Posto Sol, a uns 230 km. " +
                "Quer que eu coloque o próximo no Waze?",
            msg,
        )
        val limite = PostoNoCaminho.message(1, false, 330, 320, null, null, false)
        assertTrue(limite, limite.startsWith("Atenção: até o destino são uns 320 km pela estrada e a autonomia é de uns 330: está no limite."))
        assertTrue(limite.endsWith("Quer que eu mostre os postos perto no Waze?"))
        // "pode colocar" e "coloca" são sim; "não precisa" é não
        assertEquals(Brain.Reply.YES, Brain.classifyReply("pode colocar", false, Brain.objectsFor(msg)))
        assertEquals(Brain.Reply.YES, Brain.classifyReply("coloca sim", false, Brain.objectsFor(msg)))
        assertEquals(Brain.Reply.NO, Brain.classifyReply("não precisa", false, Brain.objectsFor(msg)))
    }

    @Test
    fun aRotaEOsPostosDasRespostas() {
        val osrm = """{"code":"Ok","routes":[{"distance":352000.0,"geometry":{"type":"LineString","coordinates":[[2.5,1.5],[2.6,1.6],[2.7,1.8]]}}]}"""
        val r = PostoNoCaminho.parseRoute(osrm)!!
        assertEquals(352000.0, r.first, 0.1)
        assertEquals(3, r.second.size)
        assertEquals(1.6 to 2.6, r.second[1])
        assertNull(PostoNoCaminho.parseRoute("""{"code":"NoRoute"}"""))

        val pts = List(1000) { i -> (1.5 + i * 0.001) to 2.5 }
        val fino = PostoNoCaminho.thin(pts, 300)
        assertEquals(300, fino.size)
        assertSame(pts.first(), fino.first())
        assertSame(pts.last(), fino.last())
        val body = JSONObject(PostoNoCaminho.body(pts))
        assertEquals(300, body.getJSONObject("route").getJSONArray("points").length())

        val tomtom = """{"results":[
            {"poi":{"name":"Auto Posto Trevo","brands":[{"name":"Ipiranga"}]},"position":{"lat":1.51,"lon":2.51},"detourTime":40,"detourOffset":12000},
            {"poi":{"name":"","brands":[{"name":"Shell"}]},"position":{"lat":1.6,"lon":2.6},"detourTime":90,"detourOffset":140000},
            {"poi":{"name":"Sem offset"},"position":{"lat":1.7,"lon":2.7},"detourTime":10}
        ]}"""
        val postos = PostoNoCaminho.parsePostos(tomtom)
        assertEquals(2, postos.size)
        assertEquals("Auto Posto Trevo", postos[0].name)
        assertEquals(12000, postos[0].offsetM)
        assertEquals("Shell", postos[1].name)
    }

    @Test
    fun oDestinoDaRota() {
        val now = 1_800_000_000_000L
        val d = Destino.parse("Cuiabá, MT|-1.50000|2.50000|${now - 60_000L}", now)
        assertNotNull(d)
        assertEquals("Cuiabá, MT", d!!.name)
        // vencido (mais de 12 horas) ou estragado
        assertNull(Destino.parse("Cuiabá|1.5|2.5|${now - 13 * 60 * 60_000L}", now))
        assertNull(Destino.parse("", now))
        assertNull(Destino.parse("x|y|z|w", now))
    }

    // ---------- o pneu perdendo pressão aos poucos ----------

    private val day = 24 * 60 * 60_000L

    @Test
    fun pneuPerdendoPressaoAosPoucos() {
        val now = 1_800_000_000_000L
        // 5 dias, 3 leituras por dia: o traseiro direito cai 0,6 psi por dia (uns 4 kPa); os outros ficam
        val list = (0 until 15).map { k ->
            val at = now - 5 * day + k * (day / 3)
            val dropKpa = (k * 4.2 / 3).toInt()
            PneusLog.Sample(at, listOf(241, 241, 238, 241 - dropKpa))
        }
        val leaks = PneusLog.slowLeaks(list, now)
        assertEquals(listOf(3), leaks.map { it.first })
        val text = PneusLog.leakWarning(list, now)!!
        assertTrue(text, text.startsWith("Atenção: o pneu traseiro direito está perdendo pressão aos poucos: caiu uns "))
        assertTrue(text, text.endsWith("Vale calibrar e ver se tem um prego."))

        // o tempo esfriou: os quatro caíram juntos (não é vazamento)
        val frio = (0 until 15).map { k ->
            val at = now - 5 * day + k * (day / 3)
            val dropKpa = (k * 4.2 / 3).toInt()
            PneusLog.Sample(at, listOf(241 - dropKpa, 241 - dropKpa, 238 - dropKpa, 241 - dropKpa))
        }
        assertTrue(PneusLog.slowLeaks(frio, now).isEmpty())
        assertNull(PneusLog.leakWarning(frio, now))
        // poucas leituras: nada
        assertNull(PneusLog.leakWarning(list.take(4), now))
    }
}
