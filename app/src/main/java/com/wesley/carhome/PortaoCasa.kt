package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import com.wesley.nuvem.PortaoCliente
import com.wesley.nuvem.PortaoFio

/**
 * v128 (pedido do Wesley em 22/12: "como o portão na rede de casa vai funcionar no carro"): o portão pela TV de casa, sem a
 * nuvem da Tuya. O Fire Stick (app Casa, v17) mantém uma ligação direta com o módulo do portão; o carro chega nele pelo
 * Tailscale, no mesmo endereço da ponte da câmera, e a conversa é a do [PortaoFio] (só entra quem tem a chave, e um pedido nunca
 * vira dois pulsos).
 *
 * O que muda para quem usa: o comando não depende do plano grátis da Tuya, e a tela mostra o portão andando na hora (a TV avisa
 * cada mudança). A trava de distância e o PIN continuam aqui no carro, antes de qualquer comando. Sem a TV, vale a nuvem.
 */
object PortaoCasa {
    private const val TAG = "portão"

    @Volatile private var client: PortaoCliente? = null
    /** A configuração da ligação de agora (mudou, começa de novo). */
    private var settings = ""

    /** Os testes trocam a porta, a VPN e o relógio (o do Robolectric fica parado). */
    @Volatile internal var port = PortaoFio.PORTA
    @Volatile internal var vpnOn: (Context) -> Boolean = { TailscaleVpn.vpnOn(it) }
    @Volatile internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    /** Liga, religa ou desliga conforme as configurações. Barato: é chamado a cada recarga do [Brain]. */
    @Synchronized
    fun ensure(ctx: Context, cfg: Config) {
        val app = ctx.applicationContext
        val host = host(cfg)
        val key = PortaoFio.chave(cfg.tuyaClientId, cfg.tuyaSecret, cfg.gateDeviceId)
        val on = cfg.gateByHouse && host != null && key != null
        val now = if (on) "$host:$port|" + key!!.joinToString("") { "%02x".format(it) } else ""
        if (now == settings) return
        settings = now
        client?.desligar()
        client = null
        if (!on) return
        client = PortaoCliente(
            destino = { host!! to port },
            chave = { key },
            pode = { vpnOn(app) },
            aoMudar = { try { Brain.houseMoved() } catch (e: Throwable) { } },
            diz = { Registro.i(TAG, "TV de casa: $it") },
            relogio = { clock() },
        ).also { it.ligar() }
    }

    /** O endereço do Fire Stick no Tailscale: o mesmo da ponte da câmera (sem a porta dela). */
    internal fun host(cfg: Config): String? =
        cfg.cameraBridge.takeIf { it.isNotBlank() }?.let { CameraJanela.target(it, CameraJanela.BRIDGE_PORT)?.host }

    /** Está configurado para ir pela TV de casa (mesmo que ela não esteja respondendo agora)? */
    val configured: Boolean get() = client != null

    /** A TV está respondendo e a ligação dela com o portão está de pé. */
    val ready: Boolean get() = client?.pronto == true

    /** O portão agora, com a hora de cada mudança (0 = não se sabe), sem gastar nada; null = a TV não está respondendo. */
    fun timed(): Map<String, TuyaClient.Reading>? {
        val v = client?.agora() ?: return null
        val shift = System.currentTimeMillis() - clock()
        return v.valores.mapValues { (k, x) -> TuyaClient.Reading(x, v.mudou[k]?.let { it + shift } ?: 0L) }
    }

    /** Pergunta ao módulo, pela TV, como ele está (antes de um comando); null = não respondeu a tempo. */
    fun ask(): Map<String, Any?>? {
        val c = client ?: return null
        val v = c.perguntar(ASK_MS) ?: return null
        Registro.i(TAG, "pela TV de casa (${c.demora} ms): " + v.valores.entries.joinToString(" ") { "${it.key}=${it.value}" })
        return v.valores
    }

    /** Um pulso pela TV de casa: volta com o que houve. */
    fun press(code: String, value: Boolean): PortaoFio.Resposta {
        val c = client ?: return PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, "a TV de casa não está configurada")
        val start = clock()
        val r = c.mandar(code, value)
        Registro.i(TAG, "TV de casa: $code=$value -> ${r.houve}${if (r.porque.isBlank()) "" else " (${r.porque})"} em ${clock() - start} ms")
        return r
    }

    /** Espera a TV ficar de pé por até [ms] (a nuvem falhou). */
    fun waitReady(ms: Long): Boolean = client?.esperarPronto(ms) == true

    /** O carro ligou, a rede voltou: tenta a TV agora, sem esperar a próxima tentativa. */
    fun wake() { client?.acordar() }

    @Volatile private var nearAt = 0L

    /** Chegando em casa: se a TV não está respondendo, tenta de novo a cada 10 s (longe, as tentativas são mais espaçadas). */
    fun near() {
        if (client == null || ready) return
        val now = clock()
        if (now - nearAt < 10_000L) return
        nearAt = now
        wake()
    }

    /** Para Configurações: como está o caminho pela TV de casa. */
    fun text(cfg: Config): String = when {
        !cfg.gateByHouse -> "Portão pela TV de casa: desligado. O portão vai pela nuvem da Tuya."
        host(cfg) == null -> "Portão pela TV de casa: falta a ponte no Fire Stick (o endereço 100.x acima)."
        client == null -> "Portão pela TV de casa: falta configurar a Tuya e o ID do portão."
        ready -> "Portão pela TV de casa: ligado" + (client?.demora?.takeIf { it >= 0 }?.let { " (respondeu em $it ms)" } ?: "") + ". A nuvem da Tuya fica de reserva."
        else -> "Portão pela TV de casa: não está respondendo (${client?.motivo}). Enquanto isso, vai pela nuvem da Tuya."
    }

    private const val ASK_MS = 2_000L
    /** Daqui para perto, a conversa com a TV tem de estar pronta para o portão. */
    const val NEAR_M = 2_000f
}
