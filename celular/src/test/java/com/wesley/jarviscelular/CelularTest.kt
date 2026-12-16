package com.wesley.jarviscelular

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.ScrollView
import com.wesley.nuvem.EstadoCarro
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Calendar
import org.robolectric.annotation.Config as RoboConfig

/** v101: o app do celular: as frases e a tela do carro (as imagens vão para build/telas, como as do carro). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RoboConfig(sdk = [34], application = Application::class, qualifiers = "w393dp-h852dp-port-xxhdpi")
class CelularTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun at(h: Int, m: Int): Long = Calendar.getInstance().apply {
        clear(); set(2026, 11, 15, h, m, 0)
    }.timeInMillis

    private fun exemplo(now: Long, ligado: Boolean, janela: Int = 0, trava: Int = 0) = EstadoCarro(
        em = now - 40_000L, ligado = ligado, desligadoEm = if (ligado) null else at(18, 32),
        marcha = if (ligado) "D" else "P", velocidade = if (ligado) 52 else 0, bateria = 42, tanque = 75,
        autonomiaTotal = 644, autonomiaEletrica = 25, autonomiaTanque = 619, hodometro = 41_956, fora = 31,
        janelas = listOf(janela, 0, 0, 0), portas = listOf(0, 0, 0, 0, 0, 0), travas = listOf(trava, 0, 0, 0),
        pneusPsi = listOf(35, 35, 34, 26), pneusAlerta = listOf(false, false, false, true),
        arLigado = ligado, arTemp = 22, lat = 1.5, lon = 2.5, localEm = now - 60_000L,
        viagemKm = 112, viagemLitros = 1.9, viagemEvPct = 63, placarHoje = 10.85, placarSemana = 69.86, placarMes = 310.0,
        versao = 101,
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
        val now = at(19, 10)
        desenhar(Tela(app).carro(exemplo(now, true), now, null, nada), "64-celular-ligado")
    }

    @Test
    fun telaDoCarroDesligadoComJanelaAberta() {
        val now = at(21, 40)
        desenhar(Tela(app).carro(exemplo(now, false, janela = 30, trava = 1), now, null, nada), "65-celular-desligado-janela")
    }

    @Test
    fun telaDeEntrar() {
        desenhar(Tela(app).setup("Não entrou: e-mail ou senha errados.", { _, _, _, _ -> }, Triple("", "", "")), "66-celular-entrar")
    }

    @Test
    fun asFrases() {
        val now = at(19, 10)
        val ligado = exemplo(now, true)
        assertEquals("Ligado agora, atualizado há 40 s", Formato.status(ligado, now).texto)
        assertEquals(Formato.Tom.OK, Formato.status(ligado, now).tom)
        // ligado na última leitura, mas sem notícias há 2 horas
        val velho = EstadoCarro(em = now - 2 * 3_600_000L, ligado = true)
        assertEquals("Sem notícias do carro há 2 h (estava ligado)", Formato.status(velho, now).texto)
        val desligado = exemplo(at(21, 40), false, janela = 30, trava = 1)
        assertEquals("Desligado às 18:32", Formato.status(desligado, at(21, 40)).texto)
        assertEquals("Aberta: a do motorista (30%)", Formato.janelas(desligado)!!.texto)
        assertEquals("Destravada: a do motorista", Formato.travas(desligado)!!.texto)
        assertEquals("Portas travadas", Formato.travas(ligado)!!.texto)
        assertEquals("Janelas fechadas", Formato.janelas(ligado)!!.texto)
        assertEquals("Autonomia de 644 km: 619 no tanque e 25 na bateria", Formato.autonomia(ligado))
        assertEquals("112 km, 63% no elétrico, 1,9 L de gasolina", Formato.viagem(ligado))
        assertEquals("R$ 69,86 em 7 dias e R$ 310 no mês", Formato.placar(ligado)!!.texto)
        assertEquals("Hodômetro 41.956 km, lá fora 31 °C, ar ligado em 22 °C", Formato.extras(ligado))
        assertEquals("ontem às 18:32", Formato.hora(at(18, 32) - 24 * 3_600_000L, now))
        assertNull(Formato.travas(EstadoCarro(em = now)))
    }

    @Test
    fun oFormatoIdaEVolta() {
        val now = at(19, 10)
        val e = exemplo(now, false, janela = 30, trava = 1)
        val back = EstadoCarro.fromJson(JSONObject(e.toJson().toString()))
        assertEquals(e.bateria, back.bateria)
        assertEquals(e.janelas, back.janelas)
        assertEquals(e.pneusAlerta, back.pneusAlerta)
        assertEquals(e.desligadoEm, back.desligadoEm)
        assertEquals(1.5, back.lat!!, 1e-9)
        assertEquals(310.0, back.placarMes!!, 1e-9)
        assertTrue(EstadoCarro.REGRAS.contains("auth.uid === \$uid"))
    }
}
