package com.wesley.jarviscelular

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.LayoutInflater
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import com.wesley.nuvem.EstadoCarro
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

/** O app do celular (v101, refeito na v104): as frases, os avisos e as telas (imagens em build/telas). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [34], application = Application::class, qualifiers = "w393dp-h852dp-port-xxhdpi")
class CelularTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun semInternet() {
        Tiles.enabled = false
    }

    private fun at(d: Int, h: Int, m: Int): Long = Calendar.getInstance().apply {
        clear(); set(2026, 11, d, h, m, 0)
    }.timeInMillis

    private fun exemplo(
        now: Long, ligado: Boolean, janela: Int = 0, trava: Int = 0, depoisMin: Int = 0, portaMalas: Int = 0, pneuAlerta: Boolean = true,
    ) = EstadoCarro(
        em = if (ligado) now - 40_000L else at(16, 18, 32) + depoisMin * 60_000L, ligado = ligado,
        desligadoEm = if (ligado) null else at(16, 18, 32),
        marcha = if (ligado) "D" else "P", velocidade = if (ligado) 52 else 0, bateria = 42, tanque = 75,
        autonomiaTotal = 644, autonomiaEletrica = 25, autonomiaTanque = 619, hodometro = 41_956, fora = 31,
        janelas = listOf(janela, 0, 0, 0), portas = listOf(0, 0, 0, 0, 0, portaMalas), travas = listOf(trava, 0, 0, 0),
        pneusPsi = listOf(35, 35, 34, if (pneuAlerta) 26 else 35), pneusAlerta = listOf(false, false, false, pneuAlerta),
        arLigado = ligado, arTemp = 22, lat = 1.5, lon = 2.5, localEm = now - 60_000L,
        viagemKm = 112, viagemLitros = 1.9, viagemEvPct = 63, placarHoje = 10.85, placarSemana = 69.86, placarMes = 310.0,
        versao = 104, lugar = "Rua das Flores, Cidade Exemplo", casaM = 3_240, kmL = 15.8, kmSemana = 268, kmMes = 1_230,
        evPctMes = 45, manutencao = "Revisão dos 50 mil em 1.200 km ou em 20 dias",
    )

    private fun viagens(now: Long) = listOf(
        EstadoCarro.Viagem(now - 2 * 3_600_000L, now - 90 * 60_000L, 23.4, 70, 0.5),
        EstadoCarro.Viagem(at(16, 7, 40), at(16, 8, 5), 18.1, 100, 0.0),
        EstadoCarro.Viagem(at(15, 18, 10), at(15, 19, 2), 41.0, 38, 1.6),
    )

    private fun desenhar(content: View, name: String) {
        val tela = Tela(app)
        val scroll = ScrollView(app).apply { setBackgroundColor(tela.bg) }
        scroll.addView(content)
        val dm = app.resources.displayMetrics
        val w = dm.widthPixels
        content.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val h = maxOf(content.measuredHeight, dm.heightPixels)
        content.layout(0, 0, w, content.measuredHeight)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(tela.bg)
        content.draw(c)
        // a imagem em tamanho de tela de celular comum (1/3 dos pixels do xxhdpi = 1 dp por pixel)
        val small = Bitmap.createScaledBitmap(bmp, w / 3, h / 3, true)
        val dir = File("build/telas").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { small.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("tela $name: ${small.width}x${small.height}")
    }

    private val nada = Tela.Acoes({}, {}, {}, {})

    @Test
    fun telaDoCarroLigado() {
        val now = at(16, 19, 10)
        desenhar(Tela(app).carro(exemplo(now, true), viagens(now), now, null, nada), "64-celular-ligado")
    }

    @Test
    fun telaDoCarroDesligadoComJanelaAberta() {
        val now = at(16, 21, 40)
        desenhar(Tela(app).carro(exemplo(now, false, janela = 30, trava = 1, pneuAlerta = false), viagens(now), now, null, nada), "65-celular-desligado-janela")
    }

    @Test
    fun telaDeEntrar() {
        desenhar(Tela(app).setup("Não entrou: e-mail ou senha errados.", { _, _, _, _ -> }, Triple("", "", "")), "66-celular-entrar")
    }

    @Test
    fun oWidget() {
        val now = at(16, 21, 40)
        val v = LayoutInflater.from(app).inflate(R.layout.widget_carro, null)
        val (l1, l2) = Formato.widget(exemplo(now, false, janela = 30, pneuAlerta = false), now)
        v.findViewById<TextView>(R.id.wResumo).apply { text = l1; setTextColor(app.getColor(R.color.ambar)) }
        v.findViewById<TextView>(R.id.wEnergia).text = l2
        val dm = app.resources.displayMetrics
        val w = (300 * dm.density).toInt()
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        v.layout(0, 0, w, v.measuredHeight)
        val bmp = Bitmap.createBitmap(w + 60, v.measuredHeight + 60, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF3A4A5E.toInt())
        c.translate(30f, 30f)
        v.draw(c)
        val small = Bitmap.createScaledBitmap(bmp, bmp.width / 3, bmp.height / 3, true)
        File(File("build/telas").apply { mkdirs() }, "67-celular-widget.png").outputStream().use { small.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertEquals("Atenção: janela do motorista aberta", l1)
        assertTrue(l2, l2.startsWith("bateria 42%, tanque 75%, 644 km, há "))
    }

    @Test
    fun asFrases() {
        val now = at(16, 19, 10)
        val ligado = exemplo(now, true)
        assertEquals("Ligado agora, atualizado há 40 s", Formato.status(ligado, now).texto)
        val velho = EstadoCarro(em = now - 2 * 3_600_000L, ligado = true)
        assertEquals("Sem notícias do carro há 2 h (estava ligado)", Formato.status(velho, now).texto)
        // desligado: as travas da hora de desligar não valem (você ainda estava dentro)
        val desligado = exemplo(at(16, 21, 40), false, janela = 30, trava = 1)
        assertEquals("Aberta: a do motorista (30%)", Formato.janelas(desligado)!!.texto)
        assertEquals("Travas: sem leitura depois de desligar", Formato.travas(desligado)!!.texto)
        assertEquals("Atenção: janela do motorista aberta e pneu traseiro direito baixo", Formato.resumo(desligado).texto)
        // uma leitura 5 minutos depois de desligar (carregando): as travas valem
        val depois = exemplo(at(16, 21, 40), false, trava = 1, depoisMin = 5, pneuAlerta = false)
        assertEquals("Destravada: a do motorista", Formato.travas(depois)!!.texto)
        assertEquals("Atenção: destravado", Formato.resumo(depois).texto)
        val fechado = exemplo(at(16, 21, 40), false, depoisMin = 5, pneuAlerta = false)
        assertEquals("Tudo certo: travado e fechado", Formato.resumo(fechado).texto)
        assertEquals("Rodando a 52 km/h", Formato.resumo(exemplo(now, true, pneuAlerta = false)).texto)
        assertEquals("A 3,2 km de casa", Formato.casa(ligado))
        assertEquals("Em casa", Formato.casa(EstadoCarro(em = now, casaM = 40)))
        assertEquals("268 km em 7 dias; 1.230 km no mês, 45% no elétrico", Formato.kms(ligado))
        assertEquals("15,8 km/l na gasolina", Formato.consumo(ligado))
        assertEquals("23,4 km, 30 min, 70% elétrico, 0,5 L", Formato.viagemLinha(viagens(now)[0]))
        assertEquals("R$ 69,86 em 7 dias e R$ 310 no mês", Formato.placar(ligado)!!.texto)
        assertEquals("ontem às 18:32", Formato.hora(at(15, 18, 32), now))
        assertNull(Formato.travas(EstadoCarro(em = now)))
    }

    @Test
    fun osAvisos() {
        val now = at(16, 18, 40)
        // desligou com a janela aberta: avisa uma vez
        val aberto = exemplo(now, false, janela = 30, pneuAlerta = false)
        val a = Avisos.check(aberto, now, emptySet())
        assertEquals(1, a.size)
        assertEquals("O King ficou aberto", a[0].titulo)
        assertEquals("Desligado às 18:32 com a janela do motorista aberta.", a[0].texto)
        assertTrue(Avisos.check(aberto, now, setOf(a[0].key)).isEmpty())
        // destravado na leitura da hora de desligar: não avisa (você trava depois de sair)
        assertTrue(Avisos.check(exemplo(now, false, trava = 1, pneuAlerta = false), now, emptySet()).isEmpty())
        // o pneu: uma vez por dia
        val pneu = Avisos.check(exemplo(now, true), now, emptySet())
        assertEquals("Pneu com pressão baixa", pneu.single().titulo)
        assertEquals("O carro avisou: pneu traseiro direito (26 psi).", pneu.single().texto)
        // notícia velha (mais de 6 horas): nada
        assertTrue(Avisos.check(aberto, now + 7 * 3_600_000L, emptySet()).isEmpty())
    }

    @Test
    fun oMapaDeSatelite() {
        val u = Tiles.urls(Tiles.SAT, 17, 1, 2, "chave-teste")
        assertEquals("https://api.tomtom.com/map/1/tile/sat/main/17/1/2.jpg?key=chave-teste", u[0])
        assertTrue(u[1].startsWith("https://api.tomtom.com/maps/orbis/map-display/tile/satellite/17/1/2.jpg"))
        assertEquals("https://api.tomtom.com/map/1/tile/hybrid/main/17/1/2.png?key=chave-teste", Tiles.urls(Tiles.LABELS, 17, 1, 2, "chave-teste")[0])
        assertEquals("https://tile.openstreetmap.org/16/1/2.png", Tiles.urls(Tiles.OSM, 16, 1, 2, "")[0])
        // a posição em quadrados (Web Mercator): o meio do mundo é o meio da grade
        val (x, y) = MapaView.tileXY(0.0, 0.0, 1)
        assertEquals(1.0, x, 1e-9)
        assertEquals(1.0, y, 1e-9)
    }

    @Test
    fun oFormatoIdaEVolta() {
        val now = at(16, 19, 10)
        val e = exemplo(now, false, janela = 30, trava = 1)
        val back = EstadoCarro.fromJson(JSONObject(e.toJson().toString()))
        assertEquals(e.bateria, back.bateria)
        assertEquals(e.janelas, back.janelas)
        assertEquals(e.pneusAlerta, back.pneusAlerta)
        assertEquals(e.desligadoEm, back.desligadoEm)
        assertEquals(e.lugar, back.lugar)
        assertEquals(e.casaM, back.casaM)
        assertEquals(e.kmMes, back.kmMes)
        assertEquals(e.manutencao, back.manutencao)
        assertEquals(15.8, back.kmL!!, 1e-9)
        val t = EstadoCarro.Viagem.listFrom(JSONObject(EstadoCarro.Viagem.listJson(viagens(now)).toString()))
        assertEquals(3, t.size)
        assertEquals(23.4, t[0].km, 1e-9)
        assertEquals(100, t[1].evPct)
        assertTrue(EstadoCarro.REGRAS.contains("auth.uid === \$uid"))
    }
}
