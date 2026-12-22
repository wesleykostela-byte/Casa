package com.wesley.casanatv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** v11: o pedido ao Claude (Haiku ou Sonnet), a leitura da resposta, os veículos da casa e o "não é útil". */
class PedidoTest {
    private val conteudo = JSONArray().put(JSONObject().put("type", "text").put("text", "oi"))

    @Test
    fun oPedidoSegueAsRegrasDaApi() {
        for (m in Modelo.values()) {
            val c = Pedido.corpo(m, "sistema", conteudo, 3000, Analise.esquema())
            assertEquals(m.id, c.getString("model"))
            assertEquals(3000, c.getInt("max_tokens"))
            // o Sonnet 5.6 recusa ferramenta obrigatória, "thinking" desligado e temperatura
            for (k in listOf("tools", "tool_choice", "thinking", "temperature", "top_p", "top_k")) assertFalse(k, c.has(k))
            val saida = c.getJSONObject("output_config")
            assertEquals(if (m == Modelo.HAIKU) "medium" else "low", saida.getString("effort"))
            assertEquals("json_schema", saida.getJSONObject("format").getString("type"))
            conferirEsquema(saida.getJSONObject("format").getJSONObject("schema"))
        }
        conferirEsquema(Referencia.esquema())
        // sem pensar: só o Haiku aceita desligar
        assertEquals("disabled", Pedido.corpo(Modelo.HAIKU, "s", conteudo, 600, pensar = false).getJSONObject("thinking").getString("type"))
        assertFalse(Pedido.corpo(Modelo.SONNET, "s", conteudo, 600, pensar = false).has("thinking"))
    }

    /** As regras do "structured outputs": objeto fechado, todos os campos obrigatórios, só palavras aceitas. */
    private fun conferirEsquema(e: JSONObject) {
        val aceitas = setOf("type", "properties", "required", "additionalProperties", "items", "enum", "description")
        for (k in e.keys()) assertTrue("palavra $k", k in aceitas)
        when (e.getString("type")) {
            "object" -> {
                assertEquals(false, e.getBoolean("additionalProperties"))
                val p = e.getJSONObject("properties")
                val r = e.getJSONArray("required")
                assertEquals(p.keys().asSequence().toSet(), (0 until r.length()).map { r.getString(it) }.toSet())
                for (k in p.keys()) conferirEsquema(p.getJSONObject(k))
            }
            "array" -> conferirEsquema(e.getJSONObject("items"))
        }
    }

    private fun resposta(texto: String, parou: String = "end_turn") = JSONObject()
        .put("stop_reason", parou)
        .put("content", JSONArray().put(JSONObject().put("type", "thinking").put("thinking", "").put("signature", "x")).put(JSONObject().put("type", "text").put("text", texto)))
        .put("usage", JSONObject().put("input_tokens", 3700).put("output_tokens", 550))
        .toString()

    @Test
    fun leARespostaQueComecaPensando() {
        val l = Pedido.ler(resposta("""{"titulo":"Pessoa no portão"}"""), comEsquema = true)
        assertEquals("Pessoa no portão", l.json?.getString("titulo"))
        assertEquals(null, Pedido.problema(l.parou))
        assertEquals("0.000645", "%.6f".format(java.util.Locale.US, Modelo.HAIKU.custo(l.entrada, l.saida)))
        assertEquals("0.012900", "%.6f".format(java.util.Locale.US, Modelo.SONNET.custo(l.entrada, l.saida)))
        // cortada, recusada ou fora do formato: não vale o JSON e tem um motivo em português
        for (p in listOf("max_tokens", "refusal", "schema_enforcement_failed")) {
            val x = Pedido.ler(resposta("""{"titulo":"x"}""", p), comEsquema = true)
            assertEquals(null, x.json)
            assertTrue(Pedido.problema(x.parou)!!.startsWith("a resposta") || Pedido.problema(x.parou)!!.startsWith("o Claude"))
        }
        assertEquals("texto solto", Pedido.ler(resposta("texto solto"), comEsquema = false).texto)
    }

    private fun analise(json: String) = Analise.ler(JSONObject(json), Modelo.HAIKU, 0.0)

    @Test
    fun veiculoParadoEQuemPassaNaRuaNaoInteressam() {
        // o caso de 21/12 às 22:14: a moto e o carro parados, nada se mexendo
        val parada = analise("""{"mudou":"Nada.","titulo":"Moto parada na garagem","descricao":"x","etiquetas":["carro","moto"],"onde":"garagem","relevante":true,"certeza":"alta"}""")
        assertFalse(parada.relevante)
        val rua = analise("""{"mudou":"um homem passa na calçada","titulo":"Pessoa na rua","descricao":"x","etiquetas":["pessoa"],"onde":"rua","relevante":true,"certeza":"alta"}""")
        assertFalse(rua.relevante)
        val byd = analise("""{"mudou":"o carro entrou","titulo":"BYD King chegou","descricao":"x","etiquetas":["byd","BYD","nada"],"onde":"portao","relevante":true,"certeza":"media"}""")
        assertTrue(byd.relevante)
        assertEquals(listOf("byd"), byd.etiquetas)
        assertFalse(analise("""{"mudou":"a lente girou","titulo":"","descricao":"","etiquetas":["nada"],"onde":"garagem","relevante":false,"certeza":"alta"}""").relevante)
        // gente parada (nada mudou) continua valendo
        assertTrue(analise("""{"mudou":"nada","titulo":"Pessoa no portão","descricao":"x","etiquetas":["pessoa"],"onde":"portao","relevante":true,"certeza":"alta"}""").relevante)
    }

    @Test
    fun oVeiculoDaCasaQueSaiu() {
        val moto = analise("""{"mudou":"a moto foi embora","titulo":"Moto saiu","descricao":"x","etiquetas":["pessoa"],"onde":"rua","saiu":["moto_casa","moto_casa","caminhao"],"relevante":false,"certeza":"alta"}""")
        assertEquals(listOf("moto_casa"), moto.saiu)
        // sair sempre interessa, e a etiqueta do veículo entra junto
        assertTrue(moto.relevante)
        assertEquals(listOf("pessoa", "moto_casa"), moto.etiquetas)
        assertEquals("A moto saiu da garagem", Regras.saida(moto.saiu, moto.certeza))
        // parado o tempo todo não saiu, mesmo que venha marcado; e a resposta sem o campo continua valendo
        val parado = analise("""{"mudou":"nada","titulo":"x","descricao":"x","etiquetas":["byd"],"onde":"garagem","saiu":["byd"],"relevante":true,"certeza":"alta"}""")
        assertEquals(emptyList<String>(), parado.saiu)
        assertFalse(parado.relevante)
        assertEquals(emptyList<String>(), analise("""{"mudou":"x","titulo":"x","descricao":"x","etiquetas":["pessoa"],"onde":"portao","relevante":true,"certeza":"alta"}""").saiu)
        assertEquals("O BYD King pode ter saído", Regras.saida(listOf("byd"), "baixa"))
        assertEquals("O BYD e a moto saíram da garagem", Regras.saida(listOf("moto_casa", "byd"), "media"))
        assertEquals(null, Regras.saida(emptyList(), "alta"))
    }

    @Test
    fun osVeiculosDaCasa() {
        assertEquals(null, Referencia.ler(null))
        assertEquals(null, Referencia.ler("null"))
        assertTrue(Referencia.SEM_FOTO.texto().contains("BYD King (etiqueta \"byd\")"))
        val foto = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        val lista = Referencia.lista(JSONObject("""{"byd":{"aparece":true,"como":"sedã claro de vidros escuros."},"moto_casa":{"aparece":false,"como":"não aparece"}}"""))
        val r = Referencia.ler(JSONObject().put("t", 5L).put("foto", foto).put("pronta", true).put("lista", lista).toString())!!
        assertEquals(5L, r.t)
        assertTrue(r.pronta)
        assertEquals("sedã claro de vidros escuros", r.veiculos[0].como)
        assertEquals("", r.veiculos[1].como)
        val t = r.texto()
        assertTrue(t, t.contains("foto de referência") && t.contains("Moto da casa (etiqueta \"moto_casa\")") && t.contains("vidros escuros"))
        // escolhida no site e ainda não preparada
        assertFalse(Referencia.ler(JSONObject().put("t", 6L).put("foto", foto).toString())!!.pronta)
    }

    @Test
    fun oQueNaoEUtilEntraNoPedido() {
        assertEquals("", Ignorar.texto(Ignorar.ler(null)))
        assertEquals("", Ignorar.texto(Ignorar.ler("{}")))
        val e = Ignorar.ler("""{"1000000001":{"titulo":"Moto parada na garagem","descricao":"A moto\n  parada."},"1000000002":{"titulo":"Pessoa na garagem","descricao":"Um homem.","motivo":"sou eu chegando"}}""")
        assertEquals(2, e.size)
        assertEquals("- Pessoa na garagem (Um homem.) Porque: sou eu chegando", e[0])
        assertEquals("- Moto parada na garagem (A moto parada.)", e[1])
        assertTrue(Ignorar.texto(e).contains("nunca descarte gente de madrugada"))
        val muitos = JSONObject()
        for (i in 1..40) muitos.put((1_000_000_000L + i).toString(), JSONObject().put("titulo", "t$i").put("descricao", "d"))
        assertEquals(Ignorar.MAXIMO, Ignorar.ler(muitos.toString()).size)
        assertTrue(Ignorar.ler(muitos.toString())[0].startsWith("- t40"))
    }

    @Test
    fun osErrosEmPortugues() {
        val teto = """{"type":"error","error":{"type":"rate_limit_error","message":"You have reached your API usage limits: your organization has crossed its monthly API usage threshold","details":{"error_code":"enforced_spend_limit_reached"}}}"""
        assertTrue(Pedido.limiteDeGasto(teto))
        assertEquals("a API do Claude chegou no limite de gasto do mês", Pedido.motivo(429, teto, Modelo.HAIKU))
        assertEquals("o Claude pediu para esperar (limite de uso)", Pedido.motivo(429, """{"error":{"message":"rate"}}""", Modelo.HAIKU))
        assertEquals("o Sonnet 5.6 não está disponível nesta chave", Pedido.motivo(404, """{"error":{"message":"model: claude-sonnet-5-6"}}""", Modelo.SONNET))
        assertEquals("a conta da API do Claude está sem crédito", Pedido.motivo(400, """{"error":{"message":"Your credit balance is too low"}}""", Modelo.HAIKU))
        assertEquals("a chave do Claude está errada", Pedido.motivo(401, "", Modelo.HAIKU))
    }

    @Test
    fun aSegundaOlhadaEORitmo() {
        assertTrue(Regras.duvida("baixa", false, emptyList(), 14))
        assertFalse(Regras.duvida("alta", true, listOf("pessoa"), 14))
        assertTrue(Regras.duvida("alta", true, listOf("pessoa"), 23))
        assertTrue(Regras.duvida("media", true, listOf("carro"), 3))
        assertFalse(Regras.duvida("alta", true, listOf("byd", "moto_casa"), 3))
        assertFalse(Regras.duvida("alta", false, listOf("pessoa"), 3))
        assertFalse(Regras.deveAvisar(listOf("moto_casa"), emptyMap(), 14))
        assertEquals(null, Regras.ritmo(""))
        var h = ""
        for (n in listOf(10, 20, 30, 40, 50, 60, 70, 80)) h = Regras.guardarDia(h, n)
        assertEquals("20,30,40,50,60,70,80", h)
        assertEquals(50.0, Regras.ritmo(h)!!, 0.001)
    }
}
