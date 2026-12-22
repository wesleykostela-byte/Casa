package com.wesley.casanatv

import org.json.JSONObject
import java.util.Base64

/** v10: um veículo da casa: a etiqueta que o Claude usa, o nome no site e como ele é (uma frase curta, sem a placa). */
class Veiculo(val etiqueta: String, val nome: String, val como: String, val aparece: Boolean)

/**
 * v10: os veículos da casa: uma foto da garagem em que eles aparecem e como é cada um (sem Android, para testar). Fica em
 * cameras/ajustes/veiculos, no Firebase do Wesley, e numa cópia no Fire Stick; nada disso vai para o GitHub.
 */
class Referencia(val t: Long, val foto: ByteArray?, val veiculos: List<Veiculo>, val pronta: Boolean) {
    /** O trecho do pedido que apresenta os veículos da casa ao Claude. */
    fun texto(): String {
        val lista = veiculos.joinToString("; ") { v ->
            "${v.nome} (etiqueta \"${v.etiqueta}\")" + (if (v.aparece && v.como.isNotBlank()) ": ${v.como}" else "")
        }
        val onde = if (foto != null) "Os veículos da casa são os da foto de referência: " else "Os veículos da casa: "
        return onde + lista + ".\n" +
            "Use essas etiquetas só para eles; \"carro\" e \"moto\" são para os veículos de outras pessoas. Um veículo parecido, parado " +
            "no lugar de costume, é o da casa, também de noite e com a imagem escura."
    }

    companion object {
        /** Os dois que o Wesley mandou salvar (21/12/2026). O jeito de cada um vem da foto, não daqui. */
        val PADRAO = listOf(
            Veiculo("byd", "BYD King", "sedã", false),
            Veiculo("moto_casa", "Moto da casa", "", false),
        )
        val SEM_FOTO = Referencia(0L, null, PADRAO, true)

        /** Lê o que está no banco; null = ainda não há foto escolhida. */
        fun ler(json: String?): Referencia? {
            if (json.isNullOrBlank() || json == "null") return null
            val o = try {
                JSONObject(json)
            } catch (e: Exception) {
                return null
            }
            val foto = try {
                o.optString("foto").takeIf { it.isNotBlank() }?.let { Base64.getDecoder().decode(it) }
            } catch (e: Exception) {
                null
            } ?: return null
            val l = o.optJSONObject("lista")
            val veiculos = PADRAO.map { p ->
                val v = l?.optJSONObject(p.etiqueta) ?: return@map p
                Veiculo(p.etiqueta, v.optString("nome").ifBlank { p.nome }, v.optString("como").trim().take(120), v.optBoolean("aparece", false))
            }
            return Referencia(o.optLong("t", 0L), foto, veiculos, o.optBoolean("pronta", false))
        }

        /** O formato em que o Claude descreve cada veículo da foto escolhida. */
        fun esquema(): JSONObject = Pedido.objeto(
            "byd" to Pedido.objeto(
                "aparece" to Pedido.simNao("true se o carro aparece na foto."),
                "como" to Pedido.texto("Como é o carro; vazio se não aparece."),
            ),
            "moto_casa" to Pedido.objeto(
                "aparece" to Pedido.simNao("true se a moto aparece na foto."),
                "como" to Pedido.texto("Como é a moto; vazio se não aparece."),
            ),
        )

        /** O que o Claude respondeu, no formato do banco. */
        fun lista(resposta: JSONObject): JSONObject {
            val l = JSONObject()
            for (p in PADRAO) {
                val v = resposta.optJSONObject(p.etiqueta)
                val aparece = v?.optBoolean("aparece", false) ?: false
                l.put(
                    p.etiqueta,
                    JSONObject().put("nome", p.nome).put("aparece", aparece)
                        .put("como", if (aparece) v?.optString("como").orEmpty().trim().trimEnd('.').take(120) else ""),
                )
            }
            return l
        }
    }
}
