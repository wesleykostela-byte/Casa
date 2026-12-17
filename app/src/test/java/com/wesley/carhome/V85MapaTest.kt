package com.wesley.carhome

import android.app.Application
import org.junit.Assert.assertArrayEquals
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
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream
import kotlin.math.cos
import org.robolectric.annotation.Config as RoboConfig

/**
 * Versão 85 (auditoria de 13/12), a plaquinha de velocidade: o mapa guardado confere cada pedaço baixado (o arquivo do
 * GitHub é trocado todo mês), o quadradinho que falha dá a vez ao servidor de antes, a área grande é montada fora da
 * tela, a posição ruim não escolhe via, o rumo só vale andando e a leitura do Waze pega o número certo.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class V85MapaTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** O mesmo arquivo de mentira do V81Test (perto de 1,4 S / 2,4 L, que não é de ninguém), feito pelo tools/limites.py. */
    private val fixture = "SlZMMQAAAAEAAAGicXe0AAAAAAIACAf5AAAAAAAAADQAAABdAAgH+gAAAAAAAACRAAAALR+LCAAAAAAAAv9jYGBgYWBgSGVkzGNgYGZgUnrA" +
        "wLyy4QI/wwV+EaB4GjOQYGCCiO/lYFgwhxHIT+dhkAOLqp1gYF6bAVQLFMxi+c8QYAMXXCDPAAAR8zXxXAAAAB+LCAAAAAAAAv9jYGBgZGBgSGMGEgxM" +
        "DExKDxiY93IwLJjDCAAwv6C1GgAAAA=="

    private fun bytes(): ByteArray = Base64.getDecoder().decode(fixture)

    private fun slice(b: ByteArray, e: MapaLimites.Entry) = b.copyOfRange(e.offset.toInt(), e.offset.toInt() + e.length)

    private fun gzip(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    @Test
    fun pedacoBaixadoEConferido() {
        assertArrayEquals(longArrayOf(0, 19, 50_823_456), MapaLimites.parseContentRange("bytes 0-19/50823456"))
        assertArrayEquals(longArrayOf(100, 199, -1), MapaLimites.parseContentRange("bytes 100-199/*"))
        assertNull(MapaLimites.parseContentRange(null))
        assertNull(MapaLimites.parseContentRange("lixo"))
        assertNull(MapaLimites.parseContentRange("bytes 20-10/100"))

        val ok = MapaLimites.parseContentRange("bytes 52-144/190")
        assertEquals(MapaLimites.RangeCheck.OK, MapaLimites.rangeCheck(ok, 52, 144, 190))
        // o pedaço pedido, mas o arquivo tem outro tamanho: foi trocado no GitHub (o índice ficou velho)
        assertEquals(MapaLimites.RangeCheck.OTHER_FILE, MapaLimites.rangeCheck(MapaLimites.parseContentRange("bytes 52-144/50823456"), 52, 144, 190))
        // outro pedaço: erro, nada guardado
        assertEquals(MapaLimites.RangeCheck.WRONG_RANGE, MapaLimites.rangeCheck(MapaLimites.parseContentRange("bytes 0-92/190"), 52, 144, 190))
        // ainda sem o tamanho do arquivo (pedindo o cabeçalho), ou servidor sem o cabeçalho: vale (o gzip confere depois)
        assertEquals(MapaLimites.RangeCheck.OK, MapaLimites.rangeCheck(MapaLimites.parseContentRange("bytes 0-19/190"), 0, 19, 0))
        assertEquals(MapaLimites.RangeCheck.OK, MapaLimites.rangeCheck(null, 52, 144, 190))
        assertEquals(MapaLimites.RangeCheck.OK, MapaLimites.rangeCheck(MapaLimites.parseContentRange("bytes 52-144/*"), 52, 144, 190))
    }

    @Test
    fun indiceSabeOTamanhoDoArquivo() {
        val b = bytes()
        val idx = MapaLimites.parseIndex(b)!!
        // o tools/limites.py não grava nada depois do último quadradinho
        assertEquals(b.size.toLong(), idx.fileSize)
        // índice sem quadradinho: só o cabeçalho
        val empty = b.copyOfRange(0, 20)
        empty[19] = 0
        empty[18] = 0
        empty[17] = 0
        empty[16] = 0
        assertEquals(20L, MapaLimites.parseIndex(empty)!!.fileSize)
    }

    @Test
    fun soGuardaQuadradinhoConferido() {
        val b = bytes()
        val idx = MapaLimites.parseIndex(b)!!
        for (e in idx.entries.values) {
            val s = slice(b, e)
            assertTrue(MapaLimites.looksGzip(s))
            assertTrue(MapaLimites.verifyTile(s))
            // o mesmo tamanho, 3 bytes para o lado (índice velho num arquivo novo): não é quadradinho
            val shifted = b.copyOfRange(e.offset.toInt() - 3, e.offset.toInt() - 3 + e.length)
            assertFalse(MapaLimites.verifyTile(shifted))
            // cortado no meio
            assertFalse(MapaLimites.verifyTile(s.copyOfRange(0, s.size - 5)))
        }
        assertFalse(MapaLimites.verifyTile(ByteArray(64) { (it * 7).toByte() }))
        assertFalse(MapaLimites.verifyTile(ByteArray(0)))
        // um gzip de verdade, mas dizendo ter mil vias em 8 bytes
        assertFalse(MapaLimites.verifyTile(gzip(byteArrayOf(0, 0, 3, -24, 1, 2, 3, 4))))
        // sem nenhuma via: vale
        assertTrue(MapaLimites.verifyTile(gzip(byteArrayOf(0, 0, 0, 0))))
    }

    @Test
    fun esperaCrescenteParaPedirOIndice() {
        assertEquals(2 * 60_000L, MapaLimites.indexBackoffMs(0))
        assertEquals(2 * 60_000L, MapaLimites.indexBackoffMs(1))
        assertEquals(4 * 60_000L, MapaLimites.indexBackoffMs(2))
        assertEquals(8 * 60_000L, MapaLimites.indexBackoffMs(3))
        assertEquals(16 * 60_000L, MapaLimites.indexBackoffMs(4))
        assertEquals(30 * 60_000L, MapaLimites.indexBackoffMs(5))
        assertEquals(30 * 60_000L, MapaLimites.indexBackoffMs(12))
    }

    @Test
    fun indiceVazioUsaOServidorDeAntes() {
        MapaLimites.setForTest(MapaLimites.Index(1L, emptyMap(), 20L), emptyMap())
        assertEquals(MapaLimites.Status.UNAVAILABLE, MapaLimites.area(app, 1.41, 2.41).status)
        MapaLimites.setForTest(null, emptyMap())
    }

    @Test
    fun vizinhoFaltandoNaoSeguraAPlaquinha() {
        val b = bytes()
        val idx = MapaLimites.parseIndex(b)!!
        val own = MapaLimites.parseTile(slice(b, idx.entries[526329]!!))
        // perto da borda: o carro precisa do dele e do vizinho; só o dele está na memória (sem internet para o outro)
        MapaLimites.setForTest(idx, mapOf(526329 to own))
        val r = MapaLimites.area(app, 1.41, 2.4995)
        assertEquals(MapaLimites.Status.READY, r.status)
        assertNotNull(r.area)
        assertTrue(r.area!!.ways.any { it.id == 101L })
        // o vizinho não veio (sem internet): a mesma área continua valendo, sem montar de novo
        MapaLimites.awaitForTest()
        val again = MapaLimites.area(app, 1.41, 2.4995)
        assertEquals(MapaLimites.Status.READY, again.status)
        assertSame(r.area, again.area)
        MapaLimites.setForTest(null, emptyMap())
    }

    @Test
    fun quadradinhoDoCarroFalhouUsaOServidorDeAntes() {
        val idx = MapaLimites.parseIndex(bytes())!!
        // sem o quadradinho do carro: baixando...
        MapaLimites.setForTest(idx, emptyMap())
        assertEquals(MapaLimites.Status.LOADING, MapaLimites.area(app, 1.41, 2.41).status)
        // ...sem internet e sem ele no aparelho: fica de lado por um tempo, e a plaquinha usa o servidor de antes
        MapaLimites.awaitForTest()
        assertEquals(MapaLimites.Status.UNAVAILABLE, MapaLimites.area(app, 1.41, 2.41).status)
        // um quadradinho que falhou (pedaço estragado) também
        MapaLimites.setForTest(idx, emptyMap())
        MapaLimites.markBadForTest(526329)
        assertEquals(MapaLimites.Status.UNAVAILABLE, MapaLimites.area(app, 1.41, 2.41).status)
        MapaLimites.setForTest(null, emptyMap())
    }

    @Test
    fun areaGrandeMontadaForaDaTela() {
        // uma cidade grande de mentira: 5 vias de 10 mil pontos no quadradinho do carro
        val ways = (1..5).map { k ->
            Limite.Way(
                k.toLong(), "residential", 40, null, null, 0,
                DoubleArray(10_000) { 1.30 + it * 0.00001 }, DoubleArray(10_000) { 2.30 + k * 0.001 },
            )
        }
        val idx = MapaLimites.Index(1L, mapOf(526329 to MapaLimites.Entry(100, 10)), 110L)
        MapaLimites.setForTest(idx, mapOf(526329 to ways))
        // a primeira vez: montando em outra thread
        assertEquals(MapaLimites.Status.LOADING, MapaLimites.area(app, 1.41, 2.41).status)
        MapaLimites.awaitForTest()
        val r = MapaLimites.area(app, 1.41, 2.41)
        assertEquals(MapaLimites.Status.READY, r.status)
        assertEquals(5, r.area!!.ways.size)
        MapaLimites.setForTest(null, emptyMap())
    }

    @Test
    fun arquivoTrocadoEsqueceOIndice() {
        val b = bytes()
        val idx = MapaLimites.parseIndex(b)!!
        MapaLimites.setForTest(idx, mapOf(526329 to MapaLimites.parseTile(slice(b, idx.entries[526329]!!))))
        MapaLimites.invalidate("teste")
        assertNull(MapaLimites.indexForTest())
        // sem índice: pede de novo; sem internet (teste), fica esperando e a plaquinha usa o servidor de antes
        MapaLimites.area(app, 1.41, 2.41)
        MapaLimites.awaitForTest()
        assertEquals(MapaLimites.Status.UNAVAILABLE, MapaLimites.area(app, 1.41, 2.41).status)
        MapaLimites.setForTest(null, emptyMap())
    }

    @Test
    fun posicaoRuimNaoEscolheVia() {
        assertFalse(Limite.usableFix(false, 0f, 10L, 0L))
        // a da rede (centenas de metros)
        assertFalse(Limite.usableFix(true, 300f, 10L, 0L))
        assertTrue(Limite.usableFix(true, 12f, 10L, 0L))
        assertTrue(Limite.usableFix(true, 50f, 10L, 0L))
        // repetida (o passivo entrega de novo a mesma) ou mais velha
        assertFalse(Limite.usableFix(true, 12f, 10L, 10L))
        assertFalse(Limite.usableFix(true, 12f, 9L, 10L))
        // sem a hora da posição: não dá para saber se é repetida, vale
        assertTrue(Limite.usableFix(true, 12f, 0L, 10L))
    }

    @Test
    fun rumoSoComOCarroAndando() {
        val lat0 = 1.5
        val lon0 = 2.5
        val kx = 111_320.0 * cos(Math.toRadians(lat0))
        val ky = 110_540.0
        fun lat(y: Double) = lat0 + y / ky
        fun lon(x: Double) = lon0 + x / kx
        val h = Limite.HeadingTracker()

        // andando para o norte (30 km/h no painel): o rumo sai do caminho a cada 8 m
        assertNull(h.update(lat(0.0), lon(0.0), 1_000, null, null, 30.0))
        assertEquals(0.0, h.update(lat(10.0), lon(0.0), 2_000, null, null, 30.0)!!, 1.0)
        // só 2 m depois: o rumo de antes continua
        assertEquals(0.0, h.update(lat(12.0), lon(0.0), 3_000, null, null, 30.0)!!, 1.0)
        // parado no semáforo, o GPS pulando 10 m para o leste: não vira rumo; o último bom vale por 20 s
        assertEquals(0.0, h.update(lat(12.0), lon(10.0), 10_000, null, null, 0.0)!!, 1.0)
        assertNull(h.update(lat(12.0), lon(-10.0), 25_000, null, null, 0.0))

        // o rumo do GPS, andando
        h.reset()
        assertEquals(90.0, h.update(lat(0.0), lon(0.0), 1_000, 90.0, 10.0, 36.0)!!, 0.001)
        // o GPS diz que anda, mas o painel diz parado: o rumo dele não vale
        h.reset()
        assertNull(h.update(lat(0.0), lon(0.0), 1_000, 90.0, 3.0, 0.0))

        // a posição anterior velha demais (mais de 10 s) não dá rumo
        h.reset()
        assertNull(h.update(lat(0.0), lon(0.0), 1_000, null, null, 30.0))
        assertNull(h.update(lat(20.0), lon(0.0), 15_000, null, null, 30.0))
        // sem painel e sem velocidade do GPS: o caminho vale (como antes)
        h.reset()
        assertNull(h.update(lat(0.0), lon(0.0), 1_000, null, null, null))
        assertEquals(90.0, h.update(lat(0.0), lon(10.0), 2_000, null, null, null)!!, 1.0)
    }

    @Test
    fun limiteCertoNaTelaDoWaze() {
        // o número logo depois da palavra, não o primeiro do texto
        assertEquals(80, Limite.wazeLimit(listOf(Limite.Node("", "", "Velocidade 72 km/h, limite 80"))))
        assertEquals(60, Limite.wazeLimit(listOf(Limite.Node("", "", "Radar a 100 m, limite 60"))))
        assertEquals(110, Limite.wazeLimit(listOf(Limite.Node("", "Speed limit: 110 km/h", ""))))
        // a velocidade do carro não é limite
        assertNull(Limite.wazeLimit(listOf(Limite.Node("speedText", "56", ""), Limite.Node("speedUnits", "km/h", ""))))
        // o id da própria view com "limit" e o texto só de número (com ou sem km/h)
        assertEquals(80, Limite.wazeLimit(listOf(Limite.Node("speedText", "56", ""), Limite.Node("speedLimitText", "80 km/h", ""))))
        // debaixo de um pai com "limit", só vale texto que é só o número
        assertNull(Limite.wazeLimit(listOf(Limite.Node("speed_limit_area/eta", "18 min", ""))))
        assertNull(Limite.wazeLimit(listOf(Limite.Node("limit_alert/text", "Radar 100", ""))))
        assertEquals(60, Limite.wazeLimit(listOf(Limite.Node("speed_limit/value", "60", ""))))
        // fora de 10 a 150: não é limite
        assertNull(Limite.wazeLimit(listOf(Limite.Node("speedLimitText", "300", ""))))
    }

    @Test
    fun overpassComTempoEsgotado() {
        assertEquals(
            "Overpass: tempo esgotado no servidor",
            Limite.overpassError("""{"remark":"runtime error: Query timed out in \"query\" at line 1 after 25 seconds.","elements":[]}"""),
        )
        assertEquals("Overpass: erro no servidor", Limite.overpassError("""{"remark":"runtime error: Query run out of memory using about 2048 MB of RAM."}"""))
        assertNull(Limite.overpassError("""{"elements":[]}"""))
        assertNull(Limite.overpassError("lixo"))
    }

    @Test
    fun ritmoDoGpsComFolga() {
        val g = Limite.Hysteresis(onAfterMs = 2_000L, offAfterMs = 20_000L)
        assertFalse(g.feed(true, 1_000))
        assertFalse(g.feed(true, 2_999))
        assertTrue(g.feed(true, 3_000))
        // desligar só depois de 20 s seguidos sem precisar; uma volta no meio zera a conta
        assertTrue(g.feed(false, 4_000))
        assertTrue(g.feed(true, 5_000))
        assertTrue(g.feed(false, 6_000))
        assertTrue(g.feed(false, 25_999))
        assertFalse(g.feed(false, 26_000))
        g.reset()
        assertFalse(g.on)
    }

    @Test
    fun textoMaiorQueOGraficoNaoDerrubaODesenho() {
        assertEquals(75f, labelLeft(100f, 50f, 0f, 300f), 0.001f)
        assertEquals(0f, labelLeft(10f, 50f, 0f, 300f), 0.001f)
        assertEquals(250f, labelLeft(290f, 50f, 0f, 300f), 0.001f)
        // mais largo que o gráfico inteiro: começa no começo (antes, exceção no desenho)
        assertEquals(0f, labelLeft(100f, 400f, 0f, 300f), 0.001f)
    }
}
