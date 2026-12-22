package com.wesley.casanatv

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v15: a ligação direta com o portão, uma só para o app inteiro (a tela e o vigia). O serviço liga ao começar; quem lê ou
 * aciona o portão ([Portao]) usa esta quando está de pé, e a nuvem da Tuya quando não está.
 */
object Direto {
    @Volatile var portao: PortaoDireto? = null
        private set
    private var aj: Ajustes? = null
    private val ouvintes = CopyOnWriteArrayList<() -> Unit>()

    val vivo: Boolean get() = portao?.vivo == true

    /** Chamado a cada mudança do portão ou da ligação, fora da thread da tela. */
    fun ouvir(f: () -> Unit) {
        ouvintes.addIfAbsent(f)
    }

    fun naoOuvir(f: () -> Unit) {
        ouvintes -= f
    }

    /** Liga, se o portão já estiver configurado (o serviço chama também de minuto em minuto). */
    @Synchronized
    fun ligar(ctx: Context) {
        if (portao != null) return
        val a = Ajustes(ctx).also { aj = it }
        if (!a.portaoPronto) return
        val d = PortaoDireto(CasaDeVerdade(ctx.applicationContext, a))
        portao = d
        d.ouvir { for (f in ouvintes) try { f() } catch (e: Exception) { } }
        d.ligar()
    }

    @Synchronized
    fun desligar() {
        portao?.desligar()
        portao = null
    }

    /** A configuração da Tuya mudou: esquece a chave e o endereço do módulo e começa de novo. */
    @Synchronized
    fun recomecar() {
        aj?.portaoLocal = ""
        portao?.recomecar()
    }

    /** Uma linha para a tela Configurar e para o site. [serve] = [Portao.temDireto]. */
    fun texto(serve: Boolean): String {
        val p = portao ?: return "pela nuvem da Tuya"
        return when {
            serve -> "direto pela rede de casa (${p.ip})"
            p.vivo -> "pela nuvem da Tuya (o módulo em ${p.ip} atende, mas não diz o estado do portão)"
            else -> "pela nuvem da Tuya (direto: ${p.motivo})"
        }
    }

    private class CasaDeVerdade(private val app: Context, private val aj: Ajustes) : PortaoDireto.Casa {
        override fun guardado(): PortaoDireto.Modulo? = try {
            val o = JSONObject(aj.portaoLocal)
            val d = o.getJSONObject("dps")
            PortaoDireto.Modulo(
                o.getString("id"), o.getString("chave"), d.keys().asSequence().associateWith { d.getInt(it) }, o.optString("ip"), o.optString("versao"),
            ).takeIf { it.id == aj.portaoId }
        } catch (e: Exception) {
            null
        }

        override fun guardar(m: PortaoDireto.Modulo) {
            aj.portaoLocal = JSONObject().put("id", m.id).put("chave", m.chave).put("dps", JSONObject(m.dps as Map<*, *>))
                .put("ip", m.ip).put("versao", m.versao).toString()
        }

        override fun perguntar(): PortaoDireto.Modulo {
            val id = aj.portaoId
            try {
                val t = Tuya(aj.tuyaUrl, aj.tuyaId, aj.tuyaSecret, aj.guardaTuya)
                val dps = t.profile(id).props.ifEmpty { t.model(id) }.filter { it.code.isNotBlank() && it.dpId > 0 }.associate { it.code to it.dpId }
                // só o tipo que sei ler e comandar direto: o da Garen (gate1 e os dois fins de curso)
                if (dps.keys.none { Regex("^gate\\d+$").matches(it) }) throw IOException("este módulo só vai pela nuvem")
                return PortaoDireto.Modulo(id, t.chaveLocal(id), dps)
            } catch (e: IOException) {
                throw IOException(Portao.motivo(e))
            }
        }

        override fun escutar(id: String): TuyaAchar.Anuncio? {
            // sem esta trava, o Wi-Fi do Android joga fora os anúncios (que vão para a rede inteira)
            @Suppress("DEPRECATION")
            val trava = try {
                (app.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("casa:portao").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                null
            }
            try {
                return TuyaAchar.escutar(id, 12_000L, Servidor.ipLocal())
            } finally {
                try { trava?.release() } catch (e: Exception) { }
            }
        }

        override fun varrer(): List<String> = Servidor.ipLocal()?.let { TuyaAchar.varrer(it) } ?: emptyList()
    }
}
