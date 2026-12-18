package com.wesley.nuvem

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v106 (auditoria COD-03 e CEL-13): os testes próprios da biblioteca comum: o Firebase com um servidor falso no lugar do
 * Google (o token, o 401, o login que venceu, o PUT silencioso) e o formato do estado (ida e volta de todos os campos, as
 * listas com buracos e o relógio da central corrigido pela hora do servidor). Nenhum dado real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NuvemTest {
    private lateinit var server: MockWebServer

    private class Mem : Firebase.Tokens {
        override var refreshToken = "refresh-falso"
        override var uid = "usuario-falso"
    }

    @Before
    fun up() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun down() {
        server.shutdown()
    }

    private fun fb(t: Mem = Mem()): Firebase {
        val f = Firebase(OkHttpClient(), "meu-carro-1a2b3", "chave-falsa", t)
        val base = server.url("/").toString().trimEnd('/')
        f.loginBase = base
        f.tokenBase = base
        f.bancoDeTeste("$base/db")
        return f
    }

    private fun token(t: String = "token-1") = MockResponse().setBody("""{"id_token":"$t","expires_in":"3600"}""")

    @Test
    fun oPutNaoPedeOJsonDeVolta() {
        server.enqueue(token())
        server.enqueue(MockResponse().setResponseCode(204))
        fb().put("estado", JSONObject().put("em", 1))
        assertTrue(server.takeRequest().path!!.startsWith("/v1/token"))
        val r = server.takeRequest()
        assertEquals("PUT", r.method)
        assertTrue(r.path!!.contains("print=silent"))
        assertTrue(r.path!!.startsWith("/db/carros/usuario-falso/estado.json?auth=token-1"))
    }

    /** v118 (auditoria CEL-09 e CEL2-04): o estado curto do desligar vai com PATCH (mantém o resto do último completo). */
    @Test
    fun oPatchMandaSoOsCampos() {
        server.enqueue(token())
        server.enqueue(MockResponse().setResponseCode(204))
        fb().patch("estado", JSONObject().put("ligado", false))
        server.takeRequest()
        val r = server.takeRequest()
        assertEquals("PATCH", r.method)
        assertTrue(r.path!!.contains("print=silent"))
        assertEquals("""{"ligado":false}""", r.body.readUtf8())
    }

    /** v118 (auditoria CEL-09): o banco que não responde a tempo vira um erro com motivo (não trava o app). */
    @Test
    fun oBancoQueDemoraViraErro() {
        server.enqueue(token())
        server.enqueue(MockResponse().setBody("{}").setHeadersDelay(3, java.util.concurrent.TimeUnit.SECONDS))
        val lento = OkHttpClient.Builder().readTimeout(500, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        val f = Firebase(lento, "meu-carro-1a2b3", "chave-falsa", Mem())
        val base = server.url("/").toString().trimEnd('/')
        f.loginBase = base
        f.tokenBase = base
        f.bancoDeTeste("$base/db")
        val erro = try {
            f.put("estado", JSONObject().put("em", 1))
            null
        } catch (e: java.io.IOException) {
            e
        }
        assertTrue("esperava um erro de tempo", erro != null)
    }

    @Test
    fun oTokenVencidoNoMeioRenovaETentaDeNovo() {
        server.enqueue(token("token-1"))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Auth token is expired"}"""))
        server.enqueue(token("token-2"))
        server.enqueue(MockResponse().setBody("""{"em":5}"""))
        val o = fb().get("estado")
        assertEquals(5, o!!.optInt("em"))
        assertEquals(4, server.requestCount)
        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
        assertTrue(server.takeRequest().path!!.contains("auth=token-2"))
    }

    @Test
    fun recusadoDuasVezesECulpaDasRegras() {
        server.enqueue(token("token-1"))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Permission denied"}"""))
        server.enqueue(token("token-2"))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Permission denied"}"""))
        try {
            fb().get("estado")
            fail("deveria recusar")
        } catch (e: Firebase.Erro) {
            assertEquals("o banco recusou: confira as regras do banco", e.motivo)
        }
    }

    @Test
    fun oLoginQueVenceuApagaORefreshToken() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"INVALID_REFRESH_TOKEN"}}"""))
        val t = Mem()
        val f = fb(t)
        try {
            f.get("estado")
            fail("deveria pedir para entrar de novo")
        } catch (e: Firebase.Erro) {
            assertEquals(Firebase.LOGIN_VENCEU, e.motivo)
        }
        assertEquals("", t.refreshToken)
        assertFalse(f.conectado)
    }

    @Test
    fun conferirSeAsRegrasEstaoFechadas() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"Permission denied"}"""))
        assertEquals(true, fb().regrasFechadas())
        assertFalse(server.takeRequest().path!!.contains("auth="))
        server.enqueue(MockResponse().setBody("true"))
        assertEquals(false, fb().regrasFechadas())
    }

    @Test
    fun soEnderecosDoFirebase() {
        assertEquals("https://meu-carro-1a2b3-default-rtdb.firebaseio.com", Firebase.resolveUrl("meu-carro-1a2b3"))
        assertNull(Firebase.resolveUrl("https://exemplo.com/banco"))
        assertFalse(Firebase.urlOk("site-de-outra-pessoa.com.br"))
    }

    private fun completo() = EstadoCarro(
        em = 1_000_000L, ligado = false, desligadoEm = 900_000L, marcha = "P", velocidade = 0, bateria = 42, tanque = 75,
        autonomiaTotal = 644, autonomiaEletrica = 25, autonomiaTanque = 619, hodometro = 41_956, fora = 31,
        janelas = listOf(30, 0, null, 0), portas = listOf(0, 0, 0, 0, 0, 1), travas = listOf(2, null, 2, 2),
        pneusPsi = listOf(35, 35, 34, 26), pneusAlerta = listOf(false, false, false, true), arLigado = false, arTemp = 22,
        lat = 1.5, lon = 2.5, localEm = 950_000L, viagemKm = 112, viagemLitros = 1.9, viagemEvPct = 63, placarHoje = 10.85,
        placarSemana = 69.86, placarMes = 310.0, versao = 106, lugar = "Rua das Flores, Cidade Exemplo", casaM = 3_240,
        carregando = true, kmL = 15.8, kmSemana = 268, kmMes = 1_230, evPctMes = 45, manutencao = "Revisão em 1.200 km",
        desligadoAprox = true, servidorEm = 1_000_500L, portaoMudouEm = 990_000L, portaoMudou = "a casa e o raio",
    )

    @Test
    fun idaEVoltaDeTodosOsCampos() {
        val e = completo()
        assertEquals(e, EstadoCarro.fromJson(JSONObject(e.toJson().toString())))
    }

    @Test
    fun listasComBuracosQueOBancoDevolveComoObjeto() {
        // o Realtime Database não guarda null: [null, 2, null, 2] volta como {"1": 2, "3": 2}
        val o = JSONObject(
            """{"em":1,"travas":{"1":2,"3":2},"janelas":{"0":30},"pneus":{"psi":{"0":35,"2":34},"alerta":{"3":true}}}""",
        )
        val e = EstadoCarro.fromJson(o)
        assertEquals(listOf(null, 2, null, 2), e.travas)
        assertEquals(listOf(30, null, null, null), e.janelas)
        assertEquals(listOf(35, null, 34, null), e.pneusPsi)
        assertEquals(listOf(false, false, false, true), e.pneusAlerta)
    }

    @Test
    fun oRelogioDaCentralECorrigidoPelaHoraDoServidor() {
        // a central uma hora atrasada: todos os horários do carro andam uma hora
        val e = EstadoCarro(
            em = 1_000_000L, ligado = false, desligadoEm = 900_000L, localEm = 950_000L, servidorEm = 4_600_000L,
            portaoMudouEm = 800_000L, portaoMudou = "o PIN",
        )
        val c = e.corrigido()
        assertEquals(4_600_000L, c.em)
        assertEquals(4_500_000L, c.desligadoEm)
        assertEquals(4_550_000L, c.localEm)
        // v109: a hora da mudança no portão também
        assertEquals(4_400_000L, c.portaoMudouEm)
        assertEquals(3_600_000L, e.desvioMs)
        // diferença pequena (o tempo do envio) ou sem a hora do servidor: igual
        assertEquals(e.copy(servidorEm = 1_030_000L), e.copy(servidorEm = 1_030_000L).corrigido())
        assertEquals(0L, EstadoCarro(em = 5L).desvioMs)
        val v = EstadoCarro.Viagem(100L, 200L, 1.0, null, null).corrigida(3_600_000L)
        assertEquals(3_600_100L, v.inicio)
        assertEquals(3_600_200L, v.fim)
    }
}
