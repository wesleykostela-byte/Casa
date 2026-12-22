package com.wesley.casanatv

import com.wesley.nuvem.PortaoFio
import com.wesley.nuvem.PortaoServidor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v17: o carro lê e aciona o portão pelo Fire Stick, pela rede de casa e sem a nuvem da Tuya. O carro chega pelo Tailscale (o
 * mesmo caminho da câmera), prova que tem a chave e recebe cada mudança do portão na hora; a conversa é a do [PortaoFio], que
 * não deixa um pedido virar dois pulsos. A trava de distância e o PIN continuam no carro, como antes.
 *
 * Só vale com a ligação direta de pé ([Direto]): pela nuvem não haveria ganho, e o carro já sabe ir por ela sozinho.
 */
class PortaoDoCarro(private val aj: Ajustes, private val relogio: () -> Long, porta: Int = PortaoFio.PORTA) : PortaoServidor.Casa {
    private val portao = Portao(aj)
    private val servidor = PortaoServidor(
        porta, { PortaoFio.chave(aj.tuyaId, aj.tuyaSecret, aj.portaoId) }, this, relogio, diz = { Estado.evento(it) },
        quantos = { n ->
            if (n > Estado.carrosNoPortao) Estado.ultimoCarroNoPortao = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
            Estado.carrosNoPortao = n
        },
    )
    private val idades = Idades()
    private val mudou: () -> Unit = {
        idades.anotar(Direto.portao?.estado(), relogio())
        servidor.avisar()
    }

    val ligado: Boolean get() = servidor.ligado

    /** Liga (o serviço chama também de minuto em minuto: se a porta estava ocupada, tenta de novo). */
    fun ligar() {
        Direto.ouvir(mudou)
        servidor.ligar()
    }

    fun desligar() {
        Direto.naoOuvir(mudou)
        servidor.desligar()
    }

    override fun estado(fresco: Boolean): PortaoFio.Estado {
        val d = Direto.portao ?: return PortaoFio.Estado(false, emptyMap(), motivo = "a TV fala com o portão pela nuvem")
        if (fresco && !d.atualizar(CONFERE_MS)) return PortaoFio.Estado(false, emptyMap(), motivo = d.motivo.ifBlank { "o módulo do portão não respondeu" })
        val st = portao.paraOCarro() ?: return PortaoFio.Estado(false, emptyMap(), motivo = d.motivo.ifBlank { "o módulo não diz o estado do portão" })
        return PortaoFio.Estado(true, st, idades.agora(relogio()))
    }

    override fun mandar(codigo: String, valor: Boolean): PortaoFio.Resposta {
        val antes = portao.ondeEsta()
        val r = portao.pulsarPeloCarro(codigo, valor)
        // nas "últimas ações" da tela do portão, junto com as da TV e do celular
        if (!r.naoFoi) aj.anotar(
            when (antes) {
                Portao.Pos.FECHADO -> "Aberto pelo carro"
                Portao.Pos.ABERTO -> "Fechado pelo carro"
                else -> "Acionado pelo carro"
            },
        )
        return r
    }

    /** Há quanto tempo cada valor mudou, só do que foi visto mudar com a ligação de pé (senão, a hora seria inventada). */
    class Idades {
        private var antes: Map<String, Any?>? = null
        private var antesDaQueda: Map<String, Any?>? = null
        private val quando = HashMap<String, Long>()

        /** [st] = os valores de agora; null = a ligação com o módulo caiu. */
        @Synchronized
        fun anotar(st: Map<String, Any?>?, agora: Long) {
            val a = antes
            when {
                st == null -> antesDaQueda = a ?: antesDaQueda
                a == null -> {
                    // ligou agora: o que está diferente de antes da queda mudou não se sabe quando
                    val q = antesDaQueda
                    if (q != null) for ((k, v) in st) if (q[k] != v) quando.remove(k)
                    antesDaQueda = null
                }
                else -> for ((k, v) in st) if (k in a && a[k] != v) quando[k] = agora
            }
            antes = st
        }

        @Synchronized
        fun agora(agora: Long): Map<String, Long> = quando.mapValues { (agora - it.value).coerceAtLeast(0L) }
    }

    companion object {
        /** Quanto o módulo tem para dizer como está, antes de o carro ir por outro caminho. */
        const val CONFERE_MS = 1_500L
    }
}
