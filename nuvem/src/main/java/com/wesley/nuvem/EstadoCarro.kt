package com.wesley.nuvem

import org.json.JSONArray
import org.json.JSONObject

/**
 * O estado do carro que o Jarvis da central manda ao Firebase e o app do celular mostra (v101). O mesmo formato dos dois
 * lados (esta classe). Campos null = o carro não informou.
 *
 * As listas seguem a ordem do carro: janelas (motorista, passageiro, traseira esquerda, traseira direita: % aberta);
 * portas (as 4, o capô e o porta-malas: 1 = aberta); travas (as 4 portas: 1 = destravada); pneus (dianteiro esquerdo,
 * dianteiro direito, traseiro esquerdo, traseiro direito: psi e alerta do carro).
 */
data class EstadoCarro(
    /** Quando foi lido (relógio da central, ms). */
    val em: Long,
    val ligado: Boolean? = null,
    /** Quando o carro foi desligado (null = ligado ou não sei). */
    val desligadoEm: Long? = null,
    val marcha: String? = null,
    val velocidade: Int? = null,
    /** % da bateria. */
    val bateria: Int? = null,
    /** % do tanque. */
    val tanque: Int? = null,
    val autonomiaTotal: Int? = null,
    val autonomiaEletrica: Int? = null,
    val autonomiaTanque: Int? = null,
    val hodometro: Int? = null,
    /** Temperatura lá fora (°C), pelo sensor do carro. */
    val fora: Int? = null,
    val janelas: List<Int?> = List(4) { null },
    val portas: List<Int?> = List(6) { null },
    val travas: List<Int?> = List(4) { null },
    val pneusPsi: List<Int?> = List(4) { null },
    val pneusAlerta: List<Boolean> = List(4) { false },
    val arLigado: Boolean? = null,
    val arTemp: Int? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    /** Quando a posição foi lida. */
    val localEm: Long? = null,
    val viagemKm: Int? = null,
    val viagemLitros: Double? = null,
    /** % da viagem no elétrico. */
    val viagemEvPct: Int? = null,
    /** O placar da economia em reais (null = sem o preço do litro no carro). */
    val placarHoje: Double? = null,
    val placarSemana: Double? = null,
    val placarMes: Double? = null,
    /** A versão do Jarvis da central que mandou. */
    val versao: Int = 0,
    // ---------- v104 (o app do celular refeito) ----------
    /** Onde o carro está, por nome ("Rua X, Cidade"), quando a central sabe. */
    val lugar: String? = null,
    /**
     * A distância até a casa salva no carro, em metros. As coordenadas da casa não saem do carro; v106: com o carro em casa,
     * a posição também não vai; v117 (segunda auditoria, CEL2-06): a distância vai arredondada (de 100 em 100 m até 1 km,
     * depois de km em km), e em casa a rua também não vai.
     */
    val casaM: Int? = null,
    /** Carregando na tomada (desligado e a bateria subindo). */
    val carregando: Boolean? = null,
    /** O consumo real da gasolina (km/l), como na aba Viagem. */
    val kmL: Double? = null,
    val kmSemana: Int? = null,
    val kmMes: Int? = null,
    /** % dos km do mês no elétrico. */
    val evPctMes: Int? = null,
    /** A próxima revisão ("Revisão em 1.200 km ou em 20 dias"). */
    val manutencao: String? = null,
    // ---------- v106 (auditoria) ----------
    /**
     * A hora de desligar é aproximada: o app da central foi reaberto com o carro já desligado e não viu o momento; vale a
     * hora da primeira leitura desligada (o carro já estava desligado nela).
     */
    val desligadoAprox: Boolean? = null,
    /**
     * A hora do servidor do Firebase quando o estado foi gravado (o carro manda {".sv": "timestamp"}). O relógio da central
     * já pulou uma hora sozinho: com esta hora, o celular corrige os horários do carro ([corrigido]).
     */
    val servidorEm: Long? = null,
    // ---------- v109 (auditoria SEG-03) ----------
    /** Quando a área do portão (a casa, o raio) ou o PIN mudou no carro pela última vez (relógio da central, ms). */
    val portaoMudouEm: Long? = null,
    /** O que mudou: "a casa", "o raio", "o PIN" (ou juntos: "a casa e o raio"). */
    val portaoMudou: String? = null,
    /**
     * v116 (segunda auditoria, CEL2-01): quanto [corrigido] somou aos horários (0 = como vieram do carro). Não vai para
     * o JSON. As chaves dos avisos usam as horas sem o acerto, que não mudam de um estado para outro (o acerto muda alguns
     * milissegundos a cada envio).
     */
    val acertoMs: Long = 0L,
    // ---------- v117 (segunda auditoria, SEG2-03/04) ----------
    /** Um aviso de segurança do carro (PIN do portão errado várias vezes, posição falsa): quando (relógio da central) e o quê. */
    val segurancaEm: Long? = null,
    val seguranca: String? = null,
) {
    /** Quanto o relógio da central está atrasado (positivo) ou adiantado (negativo) em relação ao servidor; 0 = sem saber. */
    val desvioMs: Long get() = servidorEm?.let { it - em }?.takeIf { kotlin.math.abs(it) >= DESVIO_MIN_MS } ?: 0L

    /**
     * v106 (auditoria CEL-04): os horários do carro acertados pela hora do servidor (a leitura, o desligar e a posição),
     * quando o relógio da central está mais de 1 minuto fora. Sem a hora do servidor, igual.
     */
    fun corrigido(): EstadoCarro {
        val d = desvioMs
        if (d == 0L) return this
        return copy(
            em = em + d, desligadoEm = desligadoEm?.plus(d), localEm = localEm?.plus(d), portaoMudouEm = portaoMudouEm?.plus(d),
            segurancaEm = segurancaEm?.plus(d), acertoMs = acertoMs + d,
        )
    }

    /** Em casa (até 100 m da casa salva no carro). */
    val emCasa: Boolean get() = (casaM ?: Int.MAX_VALUE) <= 100
    /** Janelas abertas (pelo menos 5%), pela ordem. */
    val janelasAbertas: List<Int> get() = janelas.indices.filter { (janelas[it] ?: 0) >= 5 }
    val destravadas: List<Int> get() = travas.indices.filter { travas[it] == 1 }
    val portasAbertas: List<Int> get() = (0 until 4).filter { portas.getOrNull(it) == 1 }
    val capoAberto: Boolean get() = portas.getOrNull(4) == 1
    val portaMalasAberto: Boolean get() = portas.getOrNull(5) == 1

    fun toJson(): JSONObject {
        val o = JSONObject().put("em", em).put("versao", versao)
        ligado?.let { o.put("ligado", it) }
        desligadoEm?.let { o.put("desligado_em", it) }
        marcha?.let { o.put("marcha", it) }
        velocidade?.let { o.put("velocidade", it) }
        bateria?.let { o.put("bateria", it) }
        tanque?.let { o.put("tanque", it) }
        val aut = JSONObject()
        autonomiaTotal?.let { aut.put("total", it) }
        autonomiaEletrica?.let { aut.put("eletrica", it) }
        autonomiaTanque?.let { aut.put("tanque", it) }
        if (aut.length() > 0) o.put("autonomia", aut)
        hodometro?.let { o.put("hodometro", it) }
        fora?.let { o.put("fora", it) }
        o.put("janelas", ints(janelas))
        o.put("portas", ints(portas))
        o.put("travas", ints(travas))
        o.put("pneus", JSONObject().put("psi", ints(pneusPsi)).put("alerta", JSONArray().apply { pneusAlerta.forEach { put(it) } }))
        if (arLigado != null || arTemp != null) {
            val ar = JSONObject()
            arLigado?.let { ar.put("ligado", it) }
            arTemp?.let { ar.put("temp", it) }
            o.put("ar", ar)
        }
        if (lat != null && lon != null) {
            val l = JSONObject().put("lat", lat).put("lon", lon)
            localEm?.let { l.put("em", it) }
            o.put("local", l)
        }
        if (viagemKm != null) {
            val v = JSONObject().put("km", viagemKm)
            viagemLitros?.let { v.put("litros", it) }
            viagemEvPct?.let { v.put("ev_pct", it) }
            o.put("viagem", v)
        }
        if (placarSemana != null || placarMes != null || placarHoje != null) {
            val p = JSONObject()
            placarHoje?.let { p.put("hoje", it) }
            placarSemana?.let { p.put("semana", it) }
            placarMes?.let { p.put("mes", it) }
            o.put("placar", p)
        }
        lugar?.let { o.put("lugar", it) }
        casaM?.let { o.put("casa_m", it) }
        carregando?.let { o.put("carregando", it) }
        kmL?.let { o.put("km_l", it) }
        kmSemana?.let { o.put("km_semana", it) }
        kmMes?.let { o.put("km_mes", it) }
        evPctMes?.let { o.put("ev_pct_mes", it) }
        manutencao?.let { o.put("manutencao", it) }
        desligadoAprox?.let { o.put("desligado_aprox", it) }
        servidorEm?.let { o.put("srv", it) }
        portaoMudouEm?.let { o.put("portao_mudou", JSONObject().put("em", it).put("o_que", portaoMudou ?: "")) }
        segurancaEm?.let { o.put("seguranca", JSONObject().put("em", it).put("texto", seguranca ?: "")) }
        return o
    }

    /** v104: uma viagem da lista "últimas viagens" (carros/<uid>/viagens). */
    data class Viagem(val inicio: Long, val fim: Long, val km: Double, val evPct: Int?, val litros: Double?) {
        /** v106: os horários acertados pelo desvio do relógio da central ([EstadoCarro.desvioMs]). */
        fun corrigida(desvioMs: Long): Viagem = if (desvioMs == 0L) this else copy(inicio = inicio + desvioMs, fim = fim + desvioMs)

        fun toJson(): JSONObject = JSONObject().put("inicio", inicio).put("fim", fim).put("km", km).apply {
            evPct?.let { put("ev_pct", it) }
            litros?.let { put("litros", it) }
        }

        companion object {
            /** Onde a lista fica no banco: carros/<uid>/viagens. */
            const val PATH = "viagens"

            fun fromJson(o: JSONObject): Viagem = Viagem(
                o.optLong("inicio"), o.optLong("fim"), o.optDouble("km", 0.0),
                if (o.has("ev_pct") && !o.isNull("ev_pct")) o.optInt("ev_pct") else null,
                if (o.has("litros") && !o.isNull("litros")) o.optDouble("litros").takeIf { !it.isNaN() } else null,
            )

            /** A lista inteira num objeto ({"lista": [...]}: o banco guarda objetos). */
            fun listJson(list: List<Viagem>): JSONObject = JSONObject().put("lista", JSONArray().apply { list.forEach { put(it.toJson()) } })

            fun listFrom(o: JSONObject?): List<Viagem> {
                val a = o?.optJSONArray("lista") ?: return emptyList()
                return List(a.length()) { i -> fromJson(a.getJSONObject(i)) }
            }
        }
    }

    companion object {
        /** Onde o estado fica no banco: carros/<uid>/estado. */
        const val PATH = "estado"

        /**
         * v104: o que o carro passa ao celular uma vez (carros/<uid>/config): a chave do TomTom, para o mapa de satélite do
         * celular sem colar a chave de novo. Só o usuário lê (as regras do banco).
         */
        const val CONFIG_PATH = "config"

        /**
         * As regras do banco para colar no Firebase (Realtime Database > Regras): cada usuário só lê e escreve na parte dele.
         */
        val REGRAS: String = "{\n" +
            "  \"rules\": {\n" +
            "    \".read\": false,\n" +
            "    \".write\": false,\n" +
            "    \"carros\": {\n" +
            "      \"\$uid\": {\n" +
            "        \".read\": \"auth != null && auth.uid === \$uid\",\n" +
            "        \".write\": \"auth != null && auth.uid === \$uid\"\n" +
            "      }\n" +
            "    }\n" +
            "  }\n" +
            "}"

        /** O relógio da central só é corrigido com mais de 1 minuto de diferença (menos é o tempo do envio). */
        const val DESVIO_MIN_MS = 60_000L

        private fun ints(l: List<Int?>): JSONArray = JSONArray().apply { l.forEach { put(it ?: JSONObject.NULL) } }

        /**
         * Uma lista do carro. v106 (auditoria CEL-13): o Realtime Database não guarda null, e uma lista com buracos
         * ([null, 2, null, 2]) pode voltar como objeto ({"1": 2, "3": 2}); aí cada posição vem pela chave.
         */
        private fun intList(v: Any?, n: Int): List<Int?> = when (v) {
            is JSONArray -> List(n) { i -> if (i >= v.length() || v.isNull(i)) null else v.optInt(i) }
            is JSONObject -> List(n) { i -> val k = i.toString(); if (v.has(k) && !v.isNull(k)) v.optInt(k) else null }
            else -> List(n) { null }
        }

        private fun boolList(v: Any?, n: Int): List<Boolean> = when (v) {
            is JSONArray -> List(n) { i -> i < v.length() && v.optBoolean(i) }
            is JSONObject -> List(n) { i -> v.optBoolean(i.toString()) }
            else -> List(n) { false }
        }

        private fun JSONObject.intOrNull(k: String): Int? = if (has(k) && !isNull(k)) optInt(k) else null
        private fun JSONObject.longOrNull(k: String): Long? = if (has(k) && !isNull(k)) optLong(k) else null
        private fun JSONObject.dblOrNull(k: String): Double? = if (has(k) && !isNull(k)) optDouble(k).takeIf { !it.isNaN() } else null
        private fun JSONObject.boolOrNull(k: String): Boolean? = if (has(k) && !isNull(k)) optBoolean(k) else null

        fun fromJson(o: JSONObject): EstadoCarro {
            val aut = o.optJSONObject("autonomia")
            val pneus = o.optJSONObject("pneus")
            val alertas = pneus?.opt("alerta")
            val ar = o.optJSONObject("ar")
            val local = o.optJSONObject("local")
            val viagem = o.optJSONObject("viagem")
            val placar = o.optJSONObject("placar")
            return EstadoCarro(
                em = o.optLong("em"),
                ligado = o.boolOrNull("ligado"),
                desligadoEm = o.longOrNull("desligado_em"),
                marcha = o.optString("marcha").ifBlank { null },
                velocidade = o.intOrNull("velocidade"),
                bateria = o.intOrNull("bateria"),
                tanque = o.intOrNull("tanque"),
                autonomiaTotal = aut?.intOrNull("total"),
                autonomiaEletrica = aut?.intOrNull("eletrica"),
                autonomiaTanque = aut?.intOrNull("tanque"),
                hodometro = o.intOrNull("hodometro"),
                fora = o.intOrNull("fora"),
                janelas = intList(o.opt("janelas"), 4),
                portas = intList(o.opt("portas"), 6),
                travas = intList(o.opt("travas"), 4),
                pneusPsi = intList(pneus?.opt("psi"), 4),
                pneusAlerta = boolList(alertas, 4),
                arLigado = ar?.boolOrNull("ligado"),
                arTemp = ar?.intOrNull("temp"),
                lat = local?.dblOrNull("lat"),
                lon = local?.dblOrNull("lon"),
                localEm = local?.longOrNull("em"),
                viagemKm = viagem?.intOrNull("km"),
                viagemLitros = viagem?.dblOrNull("litros"),
                viagemEvPct = viagem?.intOrNull("ev_pct"),
                placarHoje = placar?.dblOrNull("hoje"),
                placarSemana = placar?.dblOrNull("semana"),
                placarMes = placar?.dblOrNull("mes"),
                versao = o.optInt("versao"),
                lugar = o.optString("lugar").ifBlank { null },
                casaM = o.intOrNull("casa_m"),
                carregando = o.boolOrNull("carregando"),
                kmL = o.dblOrNull("km_l"),
                kmSemana = o.intOrNull("km_semana"),
                kmMes = o.intOrNull("km_mes"),
                evPctMes = o.intOrNull("ev_pct_mes"),
                manutencao = o.optString("manutencao").ifBlank { null },
                desligadoAprox = o.boolOrNull("desligado_aprox"),
                servidorEm = o.longOrNull("srv"),
                portaoMudouEm = o.optJSONObject("portao_mudou")?.longOrNull("em"),
                portaoMudou = o.optJSONObject("portao_mudou")?.optString("o_que")?.ifBlank { null },
                segurancaEm = o.optJSONObject("seguranca")?.longOrNull("em"),
                seguranca = o.optJSONObject("seguranca")?.optString("texto")?.ifBlank { null },
            )
        }

        val JANELA = listOf("do motorista", "do passageiro", "traseira esquerda", "traseira direita")
        val PORTA = listOf("do motorista", "do passageiro", "traseira esquerda", "traseira direita")
        val PNEU = listOf("dianteiro esquerdo", "dianteiro direito", "traseiro esquerdo", "traseiro direito")
    }
}
