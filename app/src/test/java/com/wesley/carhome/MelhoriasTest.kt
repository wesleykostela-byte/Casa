package com.wesley.carhome

import android.app.Application
import android.speech.SpeechRecognizer
import org.json.JSONArray
import org.json.JSONObject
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
import org.robolectric.annotation.Config as RoboConfig

/**
 * As melhorias por dentro da versão 70: menos consultas à Tuya (token e perfil guardados), cache do Claude, previsão
 * do tempo guardada, registro sem dados pessoais, avisos falados de tanque e pneu, bipe e frases gravadas.
 */
@RunWith(RobolectricTestRunner::class)
@RoboConfig(sdk = [29, 34], application = Application::class)
class MelhoriasTest {
    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
    }

    /** Um lugar de guardar de mentira, como as configurações do app. */
    private class MapKeep : TuyaClient.Keep {
        val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    // endereço que recusa a conexão na hora: se o cliente tentar a internet, falha
    private val offline = "http://127.0.0.1:9"

    @Test
    fun perfilDaTuyaGuardadoEntreAberturas() {
        val keep = MapKeep()
        val p = TuyaClient.Profile(
            byDp = true,
            funcs = listOf(TuyaClient.Function("gate1", "bool", "")),
            props = listOf(TuyaClient.Prop("gate1", 1, "bool", "rw", ""), TuyaClient.Prop("gate1_fca", 2, "bool", "ro", "")),
            category = "kg",
            at = System.currentTimeMillis() - 60_000L,
        )
        val back = TuyaClient.Profile.fromJson(p.toJson())
        assertEquals(p, back)

        // outra "abertura do app": cliente novo, mesmo lugar de guardar, sem internet
        keep.map["perfil_dev1"] = p.toJson()
        val c = TuyaClient(offline, "id", "segredo", keep)
        assertEquals(p, c.profile("dev1"))

        // v127: guardado há mais de 24 h: vale na hora (o módulo é o mesmo) e é conferido em segundo plano; sem a Tuya
        // responder, continua o guardado
        val old = p.copy(at = System.currentTimeMillis() - 25 * 60 * 60_000L)
        keep.map["perfil_dev2"] = old.toJson()
        assertEquals(old, TuyaClient(offline, "id", "segredo", keep).profile("dev2"))
        assertEquals(old.toJson(), keep.map["perfil_dev2"])

        // nunca lido, e a Tuya não responde: vale só agora, e não é guardado
        val fresh = TuyaClient(offline, "id", "segredo", keep).profile("dev3")
        assertFalse(fresh.durable)
        assertNull(keep.map["perfil_dev3"])

        // "Ler o portão" em Configurações esquece o guardado
        c.forget("dev1")
        assertNull(keep.map["perfil_dev1"])
    }

    @Test
    fun tokenDaTuyaGuardadoSoParaAMesmaConta() {
        val keep = MapKeep()
        val c = TuyaClient(offline, "id", "segredo", keep)
        assertNull(c.savedToken())
        val inOneHour = System.currentTimeMillis() + 60 * 60_000L
        keep.map["token"] = JSONObject().put("de", c.tokenOwner()).put("t", "abc").put("ate", inOneHour).toString()
        assertEquals("abc", c.savedToken())
        // outra chave (Secret trocado em Configurações): não serve
        assertNull(TuyaClient(offline, "id", "outro", keep).savedToken())
        // vencendo em 1 minuto: pede outro
        keep.map["token"] = JSONObject().put("de", c.tokenOwner()).put("t", "abc").put("ate", System.currentTimeMillis() + 60_000L).toString()
        assertNull(c.savedToken())
        // o "dono" guardado não tem o Secret, só um resumo
        assertFalse(c.tokenOwner().contains("segredo"))
    }

    @Test
    fun cacheDoClaudeNaParteFixa() {
        val claude = ClaudeClient("chave", "claude-haiku-5-5")
        val tools = JSONArray()
            .put(JSONObject().put("name", "abrir_portao").put("description", "a").put("input_schema", JSONObject().put("type", "object")))
            .put(JSONObject().put("name", "fechar_portao").put("description", "b").put("input_schema", JSONObject().put("type", "object")))
        val body = claude.requestBody(ClaudeClient.Prompt("regras fixas", "Agora são 10:00."), tools, webSearch = true)

        val system = body.getJSONArray("system")
        assertEquals(2, system.length())
        assertEquals("regras fixas", system.getJSONObject(0).getString("text"))
        val mark = system.getJSONObject(0).getJSONObject("cache_control")
        assertEquals("ephemeral", mark.getString("type"))
        assertEquals("1h", mark.getString("ttl"))
        assertFalse(system.getJSONObject(1).has("cache_control"))

        val all = body.getJSONArray("tools")
        assertEquals(3, all.length())
        assertFalse(all.getJSONObject(0).has("cache_control"))
        assertTrue(all.getJSONObject(1).has("cache_control")) // a última ferramenta do app
        assertEquals("web_search", all.getJSONObject(2).getString("name"))
        assertFalse(all.getJSONObject(2).has("cache_control")) // a pesquisa muda com a cidade
        // a lista do app não foi mexida
        assertFalse(tools.getJSONObject(1).has("cache_control"))

        // se a API recusar, o mesmo pedido vai sem as marcas
        val plain = ClaudeClient.withoutCache(body)
        assertFalse(plain.getJSONArray("system").getJSONObject(0).has("cache_control"))
        assertFalse(plain.getJSONArray("tools").getJSONObject(1).has("cache_control"))
        assertTrue(body.getJSONArray("system").getJSONObject(0).has("cache_control"))
    }

    @Test
    fun textoDeSistemaSeparaHoraELugar() {
        Brain.reload(app)
        val p = Brain.systemPrompt(null)
        assertTrue(p.fixed.startsWith("Você é o Jarvis"))
        assertFalse(p.fixed.contains("Agora são"))
        assertFalse(p.fixed.contains("A localização do carro"))
        assertTrue(p.live.startsWith("Agora são"))
        assertTrue(p.live.contains("A localização do carro não está disponível"))
        // a parte fixa é a mesma de um pedido para o outro (senão o cache não pega)
        assertEquals(p.fixed, Brain.systemPrompt(null).fixed)
    }

    @Test
    fun previsaoDoTempoGuardadaNoAparelho() {
        Weather.init(app)
        val now = System.currentTimeMillis() / 1000
        val raw = JSONObject()
            .put("current", JSONObject().put("temperature_2m", 31.4).put("apparent_temperature", 33.0).put("weather_code", 1).put("is_day", 1))
            .put("hourly", JSONObject().put("time", JSONArray().put(now).put(now + 3600)).put("temperature_2m", JSONArray().put(31.0).put(30.0)))
            .put("daily", JSONObject().put("time", JSONArray().put(now)).put("temperature_2m_max", JSONArray().put(34.0)).put("temperature_2m_min", JSONArray().put(22.0)))
        val lat = -20.0
        val lon = -54.0
        val f = Weather.keep(raw, lat, lon, "Cidade Teste")
        Weather.dropMemory() // como o app fechado e reaberto pela central
        val c = Weather.cached()
        assertNotNull(c)
        assertEquals("Cidade Teste", c!!.place)
        assertEquals(f.at, c.at)
        assertEquals(31.4, c.now.temp, 0.01)
        // vale até 30 min e até o carro andar 20 km
        assertTrue(Weather.stillGood(c, lat + 0.1, lon)) // uns 11 km
        assertFalse(Weather.stillGood(c, lat + 0.3, lon)) // uns 33 km
        assertFalse(Weather.stillGood(c, lat, lon, now = c.at + 31 * 60_000L))
        assertTrue(Weather.stillGood(c, lat, lon, now = c.at + 29 * 60_000L))
    }

    @Test
    fun registroSemDadosPessoais() {
        val text = """
            12/12 19:04:03.123 I [localização] 19:04:03: -20.46123, -54.61234 (de 3 s atrás, gps) em Cidade
            I [whatsapp] enviando para 5567999998888 e +55 (67) 99999-8888
            O carro está agora em Rua das Flores, 123, Cidade
            Portão: id=eb12ab34cd56ef78gh90ij · comando=gate1
            painel: 84 km/h, rpm 1.511, tanque 15%, bateria 42%, gerar levou 1.12x
        """.trimIndent()
        val out = Registro.scrub(text)
        assertFalse(out, out.contains("46123"))
        assertFalse(out, out.contains("61234"))
        assertFalse(out, out.contains("99999"))
        assertFalse(out, out.contains("Flores"))
        assertFalse(out, out.contains("eb12ab34cd56ef78gh90ij"))
        assertTrue(out, out.contains("(posição), (posição)"))
        assertTrue(out, out.contains("(telefone)"))
        assertTrue(out, out.contains("(endereço)"))
        assertTrue(out, out.contains("id=(id)"))
        // o resto continua: horário, números do carro, nomes das funções
        assertTrue(out, out.contains("12/12 19:04:03.123"))
        assertTrue(out, out.contains("84 km/h, rpm 1.511, tanque 15%, bateria 42%"))
        assertTrue(out, out.contains("comando=gate1"))
    }

    @Test
    fun avisosDeTanqueEPneu() {
        assertEquals("Atenção: o tanque está com 12%, cerca de 6 litros. Pela BYD, dá uns 70 km com o combustível.", CarWatch.fuelWarning(12, 70))
        assertEquals("Atenção: o tanque está com 2%, cerca de 1 litro.", CarWatch.fuelWarning(2, null))
        assertEquals("Atenção: o tanque está com 1%, menos de 1 litro.", CarWatch.fuelWarning(1, 0))

        fun state(kpa: List<Int?>, st: List<Int?>, leak: List<Int?>) = CarState(
            JSONObject().put("pneus", JSONArray(kpa)).put("pneus_estado", JSONArray(st)).put("pneus_vazamento", JSONArray(leak)),
        )
        assertNull(CarWatch.tyreWarning(state(listOf(240, 240, 238, 239), listOf(0, 0, 0, 0), listOf(0, 0, 0, 0))))
        // pressão alta não é avisada por voz
        assertNull(CarWatch.tyreWarning(state(listOf(290, 240, 238, 239), listOf(1, 0, 0, 0), listOf(0, 0, 0, 0))))
        assertEquals(
            "Atenção: pressão baixa no pneu dianteiro direito, com 28 psi.",
            CarWatch.tyreWarning(state(listOf(240, 193, 238, 239), listOf(0, 2, 0, 0), listOf(0, 0, 0, 0))),
        )
        assertEquals(
            "Atenção: vazamento lento no pneu traseiro esquerdo, com 26 psi e pressão baixa no pneu traseiro direito, com 27 psi.",
            CarWatch.tyreWarning(state(listOf(240, 240, 179, 186), listOf(0, 0, 2, 2), listOf(0, 0, 2, 0))),
        )
    }

    @Test
    fun ritmoDoPortaoPelaDistanciaDeCasa() {
        assertEquals(5_000L, MainActivity.gateEveryMs(200f, closed = false))
        assertEquals(30_000L, MainActivity.gateEveryMs(200f, closed = true))
        assertEquals(30_000L, MainActivity.gateEveryMs(1_800f, closed = false))
        assertEquals(120_000L, MainActivity.gateEveryMs(30_000f, closed = true))
        assertEquals(1_800_000L, MainActivity.gateEveryMs(700_000f, closed = true))
    }

    @Test
    fun bipeCurtoESemEstalo() {
        val s = Bipe.samples(0.22f)
        val ms = s.size * 1000 / 22050
        assertTrue("$ms ms", ms in 120..140)
        val peak = s.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("$peak", peak in 6000..7300)
        // começa e termina no silêncio (sem estalo)
        assertTrue(kotlin.math.abs(s.first().toInt()) < 50)
        assertTrue(kotlin.math.abs(s.last().toInt()) < 400)
    }

    @Test
    fun frasesGravadasInteiras() {
        // cada frase fixa tem de virar um pedaço só, senão a gravada nunca é usada
        for (p in LocalTts.FIXED) assertEquals(p, listOf(p), LocalTts.split(p))
        assertTrue("Até mais." in LocalTts.FIXED)
    }

    @Test
    fun ninguemFalouEDiferenteDeNaoEntendeu() {
        assertTrue(OverlayService.errorName(SpeechRecognizer.ERROR_SPEECH_TIMEOUT).startsWith("ninguém falou"))
        assertTrue(OverlayService.errorName(SpeechRecognizer.ERROR_NO_MATCH).startsWith("não entendeu"))
    }
}
