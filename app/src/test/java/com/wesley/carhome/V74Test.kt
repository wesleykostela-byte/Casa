package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 74: a chave do Jarvis na tela da BYD de inicialização automática (achar a linha certa e só ela), a leitura do
 * painel a cada segundo em P, os retratos do sistema com o volante parado e o reconhecimento de voz no registro.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V74Test {

    /** Um item de tela de mentira (texto, chave, linha, lista), como o serviço de acessibilidade vê. */
    private class Fake(
        override val text: String? = null,
        override val checkable: Boolean = false,
        var on: Boolean = false,
        override val clickable: Boolean = false,
        override val scrollable: Boolean = false,
        override val className: String? = null,
    ) : InicioAutomatico.Item {
        override var parent: InicioAutomatico.Item? = null
        val kids = mutableListOf<Fake>()
        var clicks = 0
        override val checked: Boolean get() = on
        fun add(vararg c: Fake): Fake {
            for (k in c) {
                k.parent = this
                kids += k
            }
            return this
        }
        override fun children(): List<InicioAutomatico.Item> = kids
        override fun click(): Boolean {
            clicks++
            if (checkable) on = !on
            return true
        }
        override fun scrollForward(): Boolean = false
    }

    private fun switch(on: Boolean, clickable: Boolean = true) =
        Fake(checkable = true, on = on, clickable = clickable, className = "android.widget.Switch")

    /** Uma linha da lista da BYD: o nome do app e a chave. */
    private fun row(name: String, on: Boolean, switchClickable: Boolean = true, rowClickable: Boolean = false): Pair<Fake, Fake> {
        val sw = switch(on, switchClickable)
        val r = Fake(clickable = rowClickable, className = "android.widget.LinearLayout")
            .add(Fake(className = "android.widget.ImageView"), Fake(text = name, className = "android.widget.TextView"), sw)
        return r to sw
    }

    /** A tela da BYD: título e a lista (que rola) com as linhas. */
    private fun screen(vararg rows: Fake): Fake {
        val list = Fake(scrollable = true, className = "androidx.recyclerview.widget.RecyclerView").add(*rows)
        return Fake(className = "android.widget.FrameLayout").add(Fake(text = "Desativar inicialização automática"), list)
    }

    @Test
    fun achaAChaveLigadaDoJarvisEToca() {
        val (waze, wazeSw) = row("Waze", on = true)
        val (jarvis, jarvisSw) = row("Jarvis", on = true)
        val (electro, electroSw) = row("Electro", on = false)
        val r = InicioAutomatico.findRow(screen(waze, jarvis, electro), "Jarvis")
        assertTrue(r is InicioAutomatico.Row.Found)
        val found = r as InicioAutomatico.Row.Found
        assertSame(jarvisSw, found.switch)
        assertTrue(found.checked)
        // toca só na chave do Jarvis
        assertSame(jarvisSw, found.target)
        found.target!!.click()
        assertFalse(jarvisSw.on)
        assertEquals(0, wazeSw.clicks)
        assertEquals(0, electroSw.clicks)
        assertTrue(wazeSw.on)
    }

    @Test
    fun jaDesligadaNaoPrecisaTocar() {
        val (jarvis, _) = row("Jarvis", on = false)
        val r = InicioAutomatico.findRow(screen(row("Waze", true).first, jarvis), "Jarvis")
        assertTrue(r is InicioAutomatico.Row.Found)
        assertFalse((r as InicioAutomatico.Row.Found).checked)
    }

    @Test
    fun chaveSemToqueTocaNaLinha() {
        val (jarvis, sw) = row("Jarvis", on = true, switchClickable = false, rowClickable = true)
        val r = InicioAutomatico.findRow(screen(jarvis), "Jarvis") as InicioAutomatico.Row.Found
        assertSame(sw, r.switch)
        assertSame(jarvis, r.target)
    }

    @Test
    fun semLinhaDoJarvisDizOQueViu() {
        val r = InicioAutomatico.findRow(screen(row("Waze", true).first, row("Spotify", true).first), "Jarvis")
        assertTrue(r is InicioAutomatico.Row.Missing)
        val seen = (r as InicioAutomatico.Row.Missing).seen
        assertTrue(seen.contains("Waze"))
        assertTrue(seen.contains("Spotify"))
    }

    @Test
    fun duasLinhasJarvisNaoTocaEmNada() {
        val r = InicioAutomatico.findRow(screen(row("Jarvis", true).first, row("jarvis", true).first), "Jarvis")
        assertTrue(r is InicioAutomatico.Row.Problem)
    }

    @Test
    fun nomesEChavesSoltosNaMesmaCaixaNaoTocaEmNada() {
        // sem uma caixa por linha: o primeiro pedaço com chave tem as chaves de todos
        val flat = Fake(scrollable = true).add(
            Fake(text = "Waze"), switch(true),
            Fake(text = "Jarvis"), switch(true),
        )
        val r = InicioAutomatico.findRow(Fake().add(flat), "Jarvis")
        assertTrue(r is InicioAutomatico.Row.Problem)
    }

    @Test
    fun linhaSemChaveNaoTocaEmNada() {
        val noSwitch = Fake().add(Fake(text = "Jarvis"))
        val r = InicioAutomatico.findRow(Fake().add(Fake().add(noSwitch)), "Jarvis")
        assertTrue(r is InicioAutomatico.Row.Problem)
    }

    @Test
    fun achaAListaQueRola() {
        val s = screen(row("Waze", true).first)
        val list = InicioAutomatico.firstScrollable(s)
        assertNotNull(list)
        assertTrue(list!!.scrollable)
        assertNull(InicioAutomatico.firstScrollable(Fake().add(Fake(text = "nada"))))
    }

    @Test
    fun tentativasPorVersao() {
        assertEquals(0, InicioAutomatico.triesFor("", "0.74"))
        assertEquals(2, InicioAutomatico.triesFor("0.74:2", "0.74"))
        // de outra versão não conta
        assertEquals(0, InicioAutomatico.triesFor("0.73:3", "0.74"))
        assertEquals(0, InicioAutomatico.triesFor("lixo", "0.74"))
    }

    @Test
    fun painelACadaSegundoEmP() {
        assertTrue(CarLive.isParked("P", 0.0))
        assertTrue(CarLive.isParked("P", null))
        assertFalse(CarLive.isParked("D", 0.0))
        assertFalse(CarLive.isParked("P", 4.0))
        assertFalse(CarLive.isParked(null, 0.0))
        // andando: meio segundo, como antes
        assertEquals(480L, CarLive.delayAfter(true, 20L))
        assertEquals(480L, CarLive.delayAfter(true, 20L, parked = false))
        // em P: um segundo
        assertEquals(980L, CarLive.delayAfter(true, 20L, parked = true))
        assertEquals(1_200L, CarLive.delayAfter(true, 1_200L, parked = true))
        assertEquals(1_000L, CarLive.delayAfter(false, 20L, parked = true))

        // o registro de 10 minutos conta as leituras em P
        val t = 5_000_000L
        CarLive.Stats.add(t, 10L, 6L, true, parked = true)
        CarLive.Stats.add(t + 1_000L, 30L, 20L, true, parked = false)
        assertEquals(
            "leitura do painel nos últimos 10 min: 2 leituras (1 em P, uma por segundo), média de 20 ms (13 ms no carro), máxima de 30 ms, nenhuma falhou",
            CarLive.Stats.lineIfDue(t + 10 * 60_000L),
        )
    }

    @Test
    fun retratosDoSistemaFicamOsTresMaisNovos() {
        val app = RuntimeEnvironment.getApplication()
        for (i in 1..5) Registro.saveWheelSnapshot(app, "teste $i", "== Serviços do app no Android ==\nretrato número $i\n")
        val text = Registro.wheelSnapshots(app)
        assertTrue(text.contains("retrato número 5"))
        assertTrue(text.contains("retrato número 4"))
        assertTrue(text.contains("retrato número 3"))
        assertFalse(text.contains("retrato número 2"))
        assertFalse(text.contains("retrato número 1"))
        // o mais novo em cima
        assertTrue(text.indexOf("retrato número 5") < text.indexOf("retrato número 3"))
        // as seções de dentro não confundem a separação
        assertEquals(3, Regex("== Serviços do app no Android ==").findAll(text).count())
    }

    @Test
    fun reconhecimentoDeVozNoRegistro() {
        val info = Registro.recognizerInfo(RuntimeEnvironment.getApplication())
        assertTrue(info, info.startsWith("padrão "))
        assertTrue(info, info.contains("instalados:"))
    }

    @Test
    fun segundosComoSeFala() {
        assertEquals("2,4", KeepAlive.seconds(2_400L))
        assertEquals("0,0", KeepAlive.seconds(0L))
    }
}
