package com.wesley.carhome

import android.app.Application
import android.os.Looper
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import org.robolectric.annotation.Config as RoboConfig

/**
 * v129: a projeção do painel de instrumentos. Os comandos rodam de verdade num shell, com um "service" de mentira que
 * anota cada código com a hora; o que se confere é sobretudo a volta ao painel original.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29], application = Application::class)
class V129Test {
    @get:Rule val tmp = TemporaryFolder()

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val padrao = PainelProjecao.central
    private lateinit var log: File
    private var marcha = "P"
    private var leitura = true
    private var resposta = "Result: Parcel(00000000    '....')"
    private var tela35 = false

    @Before
    fun central() {
        log = File(tmp.root, "codigos")
        PainelProjecao.pasta = tmp.root.path
        PainelProjecao.central = { _, _, f -> f { cmd -> shell(cmd) } }
        ShadowSettings.setCanDrawOverlays(true)
        servico()
        passo()
    }

    @After
    fun limpa() {
        leitura = true
        marcha = "P"
        Painel.close(app)
        ate("desligar no fim") { PainelProjecao.estado == PainelProjecao.Estado.DESLIGADO }
        PainelProjecao.central = padrao
        PainelProjecao.pasta = "/data/local/tmp"
        leituraDoCarro(null)
    }

    /** O "service" da central: anota "hora código" e responde. */
    private fun servico() {
        File(tmp.root, "service").apply {
            writeText("#!/bin/sh\necho \"\$(date +%s%3N) \$1 \$2 \$3 \$4 \$5 \$6 \$7 \$8 [\$9]\" >> '${log.path}'\necho \"$resposta\"\n")
            setExecutable(true)
        }
    }

    private fun shell(cmd: String): String {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true)
        p.environment()["PATH"] = tmp.root.path + ":" + System.getenv("PATH")
        return p.start().inputStream.bufferedReader().readText()
    }

    private fun linhas(): List<String> = if (log.exists()) log.readLines().filter { it.isNotBlank() } else emptyList()
    private fun codigos(): List<Int> = linhas().map { it.split(" ")[7].toInt() }

    /** Põe uma leitura do carro, como a do ajudante. */
    private fun leituraDoCarro(st: CarState?) {
        CarLink::class.java.getDeclaredField("live").apply { isAccessible = true }.set(CarLink, st)
    }

    /** 50 ms de vida: o relógio anda, o carro manda uma leitura e a linha da tela trabalha. */
    private fun passo() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(50))
        if (leitura) leituraDoCarro(CarState(JSONObject().put("ok", true).put("marcha", marcha).put("velocidade", 0.0).put("energia", 3)))
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(50)
        if (tela35 && 35 in codigos()) {
            tela35 = false
            ShadowDisplayManager.addDisplay("w1280dp-h480dp-land")
        }
    }

    private fun ate(oque: String, segundos: Int = 20, ok: () -> Boolean) {
        val fim = System.nanoTime() + segundos * 1_000_000_000L
        while (!ok()) {
            if (System.nanoTime() > fim) fail("não aconteceu: $oque; códigos ${linhas()}")
            passo()
        }
    }

    private fun mandar(): () -> String? {
        var r: String? = null
        assertEquals(Painel.LIGANDO, Painel.send(app) { r = it })
        return { r }
    }

    private fun desligado() = PainelProjecao.estado == PainelProjecao.Estado.DESLIGADO

    @Test
    fun oComandoEOsCodigosProibidos() {
        assertEquals("service call AutoContainer 2 i32 1000 i32 16 s16 \"\"", PainelProjecao.comando(16))
        // 30 e 31 (tamanho dos painéis maiores) estragam a tela de um painel de 1280x480; 1 desliga o vídeo dele
        for (c in listOf(1, 17, 29, 30, 31, 45, 46)) {
            try {
                PainelProjecao.comando(c)
                fail("deixou passar o código $c")
            } catch (e: IllegalArgumentException) {
            }
        }
        // o vigia vai entre aspas simples: não pode ter nenhuma
        assertFalse(PainelProjecao.vigia("/sdcard/a/painel.vivo").contains('\''))
    }

    @Test
    fun aRespostaDaCentral() {
        assertTrue(PainelProjecao.aceito("Result: Parcel(00000000    '....')"))
        assertTrue(PainelProjecao.aceito("Result: Parcel(\n  0x00000000: 00000000 00000001 '........')"))
        assertFalse(PainelProjecao.aceito("Result: Parcel(\n  0x00000000: ffffffff 0000001e 00650050 '........P.e.')"))
        assertFalse(PainelProjecao.aceito("Result: Parcel(Error: 0xffffffffffffffb6 \"Not a data message\")"))
        assertFalse(PainelProjecao.aceito("service: Service AutoContainer does not exist"))
        assertFalse(PainelProjecao.aceito(""))
    }

    @Test
    fun ligaMostraETira() {
        ShadowDisplayManager.addDisplay("w1280dp-h480dp-land")
        val r = mandar()
        assertTrue(Painel.open())
        ate("ligar") { r() != null }
        assertEquals("Mandei para o painel. Apareceu a tela do Jarvis?", r())
        assertEquals(PainelProjecao.Estado.NO_AR, PainelProjecao.estado)
        assertTrue("a leitura do carro continua", Painel.visible)
        assertEquals(listOf(16), codigos())
        assertTrue(linhas()[0], linhas()[0].endsWith("call AutoContainer 2 i32 1000 i32 16 s16 []"))
        // parado em P por mais 6 s: continua, e o vigia não mexe em nada
        repeat(60) { passo() }
        assertEquals(PainelProjecao.Estado.NO_AR, PainelProjecao.estado)
        assertEquals(listOf(16), codigos())
        val t0 = System.currentTimeMillis()
        Painel.close(app)
        assertFalse(Painel.open())
        ate("desligar") { desligado() }
        assertEquals(listOf(16, 18, 0), codigos())
        val demorou = linhas()[1].split(" ")[0].toLong() - t0
        assertTrue("o painel voltou em $demorou ms", demorou < 1_500)
        assertFalse(Painel.visible)
    }

    @Test
    fun saiuDoPOPainelVoltaNaHora() {
        ShadowDisplayManager.addDisplay("w1280dp-h480dp-land")
        val r = mandar()
        ate("ligar") { r() != null }
        val t0 = System.currentTimeMillis()
        marcha = "D"
        ate("desligar") { desligado() }
        assertEquals(listOf(16, 18, 0), codigos())
        val demorou = linhas()[1].split(" ")[0].toLong() - t0
        assertTrue("o painel voltou em $demorou ms", demorou < 2_500)
        assertFalse(Painel.open())
        // e fora do P não liga
        assertTrue(Painel.send(app).startsWith("Por segurança"))
    }

    @Test
    fun semLeituraDoCarroOPainelVolta() {
        ShadowDisplayManager.addDisplay("w1280dp-h480dp-land")
        val r = mandar()
        ate("ligar") { r() != null }
        leitura = false
        ate("desligar") { desligado() }
        assertEquals(listOf(16, 18, 0), codigos())
    }

    /** O app travou ou morreu: ninguém renova nem apaga o arquivo. O vigia devolve sozinho. */
    @Test
    fun comOAppMortoOVigiaDevolveSozinho() {
        val vivo = File(tmp.root, "painel.vivo").apply { writeText("v1-7") }
        val t0 = System.currentTimeMillis()
        shell("nohup sh -c '" + PainelProjecao.vigia(vivo.path) + "' </dev/null >/dev/null 2>&1 &")
        while (codigos().size < 2 && System.currentTimeMillis() - t0 < 12_000) Thread.sleep(50)
        assertEquals(listOf(18, 0), codigos())
        val demorou = linhas()[0].split(" ")[0].toLong() - t0
        assertTrue("o vigia agiu em $demorou ms", demorou in 3_000..6_000)
        assertTrue("o arquivo continuava lá", vivo.exists())
    }

    @Test
    fun semATelaPedeParaCriar() {
        tela35 = true
        val r = mandar()
        ate("ligar") { r() != null }
        assertEquals("Mandei para o painel. Apareceu a tela do Jarvis?", r())
        assertEquals(listOf(16, 35), codigos())
        Painel.close(app)
        ate("desligar") { desligado() }
        assertEquals(listOf(16, 35, 18, 0), codigos())
    }

    @Test
    fun aTelaNuncaAparece() {
        val r = mandar()
        ate("desistir", 30) { r() != null }
        assertTrue(r(), r()!!.contains("não abriu a tela do painel"))
        assertTrue(desligado())
        assertEquals(listOf(16, 35, 18, 0), codigos())
    }

    @Test
    fun aCentralRecusa() {
        resposta = "Result: Parcel(ffffffff 0000001e '........')"
        servico()
        ShadowDisplayManager.addDisplay("w1280dp-h480dp-land")
        val r = mandar()
        ate("recusar") { r() != null }
        assertTrue(r(), r()!!.startsWith("A central recusou"))
        assertTrue(desligado())
        assertFalse(Painel.open())
        assertEquals(listOf(16, 18, 0), codigos())
    }

    @Test
    fun desistirNoMeioNaoPrendeNada() {
        ShadowDisplayManager.addDisplay("w1280dp-h480dp-land")
        val r = mandar()
        repeat(6) { passo() }
        Painel.close(app)
        ate("desligar") { r() != null && desligado() }
        assertFalse(16 in codigos())
        assertFalse(Painel.open())
        assertFalse(Painel.visible)
        // e liga de novo depois
        val r2 = mandar()
        ate("ligar de novo") { r2() != null }
        assertEquals(PainelProjecao.Estado.NO_AR, PainelProjecao.estado)
    }

    /** Sem o ADB, ou com o arquivo do vigia ilegível, nada é pedido ao painel. */
    @Test
    fun semAVoltaGarantidaNaoLiga() {
        ShadowDisplayManager.addDisplay("w1280dp-h480dp-land")
        PainelProjecao.central = { _, _, _ -> throw IllegalStateException("O ADB da central está desligado (porta 5555 fechada).") }
        val r = mandar()
        ate("desistir") { r() != null }
        assertTrue(r(), r()!!.contains("ADB da central está desligado"))
        assertTrue(desligado())

        PainelProjecao.central = { _, _, f -> f { cmd -> if (cmd.contains("cat ")) "cat: Permission denied" else shell(cmd) } }
        val r2 = mandar()
        ate("desistir") { r2() != null }
        assertTrue(r2(), r2()!!.contains("não leu o arquivo do vigia"))
        assertTrue(desligado())
        assertEquals(emptyList<Int>(), codigos())
    }
}
