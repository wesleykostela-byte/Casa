package com.wesley.nuvem

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * O portão pela rede de casa, a partir do carro (carro v128, TV v17): carro -> Tailscale -> Fire Stick -> módulo do portão, sem a
 * nuvem da Tuya. É o mesmo caminho da câmera da garagem. O Fire Stick mantém a ligação com o módulo; o carro conversa com ele.
 *
 * Quem pode mandar: só quem chega pelo Tailscale E prova que tem a chave, sem nunca mandá-la (um desafio novo a cada ligação,
 * então gravar a conversa e repetir não serve). A chave sai do que os dois apps já têm guardado, o Access ID e o Secret da Tuya e
 * o id do portão: não há nada para digitar.
 *
 * Nunca dois pulsos por um pedido (o mesmo botão abre, para e fecha): cada comando tem um número único, a casa executa um número
 * uma vez só, e um pedido que chega atrasado (o túnel ficou sem sinal) é recusado. Sem resposta, o carro pergunta "e o pedido
 * tal?": a casa responde o que houve, ou o cancela para sempre. Só com essa resposta o carro pode tentar por outro caminho.
 *
 * Aqui não há nada do Android: os dois lados são testados juntos no computador (PortaoFioTest).
 */
object PortaoFio {
    const val PORTA = 8555
    private const val SAUDACAO = "PORTAO1"
    private const val MAX_LINHA = 4096

    /** O que houve com um comando. */
    enum class Houve {
        /** O módulo confirmou. */
        CONFIRMOU,
        /** O comando foi para o módulo e ele não confirmou: pode ter acionado. */
        SEM_CONFIRMAR,
        /** O comando com certeza não foi (e não vai mais): dá para tentar por outro caminho. */
        NAO_SAIU,
        /** O portão mudou entre a leitura e o comando: não foi, e é preciso olhar de novo. */
        MUDOU,
        /** Ninguém respondeu: pode ter acionado. */
        SUMIU,
    }

    data class Resposta(val houve: Houve, val porque: String = "") {
        /** O portão com certeza não foi acionado por este pedido. */
        val naoFoi: Boolean get() = houve == Houve.NAO_SAIU || houve == Houve.MUDOU
    }

    /**
     * O portão visto pelo Fire Stick. [vivo] = a ligação dele com o módulo está de pé; [valores] por código ("gate1_fca");
     * [idades] = há quantos ms cada um mudou (só os que mudaram desde que ele se ligou ao módulo); [motivo] = por que não está vivo.
     */
    data class Estado(val vivo: Boolean, val valores: Map<String, Any?>, val idades: Map<String, Long> = emptyMap(), val motivo: String = "")

    /** A chave dos dois lados; null = falta configurar a Tuya ou o portão. */
    fun chave(accessId: String, secret: String, portao: String): ByteArray? {
        val a = accessId.trim(); val s = secret.trim(); val p = portao.trim()
        if (a.isEmpty() || s.isEmpty() || p.isEmpty()) return null
        return hmac(s.toByteArray(), "casa-portao-1|$a|$p")
    }

    /** O endereço vem do Tailscale (100.64.0.0/10 ou fd7a:115c:a1e0::/48) ou é do próprio aparelho. A rede de casa fica de fora. */
    fun doTailscale(a: InetAddress): Boolean {
        if (a.isLoopbackAddress) return true
        val b = a.address
        if (b.size == 4) return (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xff) in 64..127
        val prefixo = byteArrayOf(0xfd.toByte(), 0x7a, 0x11, 0x5c, 0xa1.toByte(), 0xe0.toByte())
        return b.size == 16 && prefixo.indices.all { b[it] == prefixo[it] }
    }

    // ---------- as mensagens ----------

    /** Campos de texto numa linha só: "f=mandar&cod=gate1". */
    internal fun juntar(campos: Map<String, String>): String = campos.entries.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }

    internal fun separar(texto: String): Map<String, String> = texto.split('&').filter { it.isNotEmpty() }.associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
    }

    internal fun valoresEmTexto(v: Map<String, Any?>): String = v.entries.mapNotNull { (k, x) ->
        when (x) {
            is Boolean -> if (x) "b1" else "b0"
            is Number -> "n$x"
            null -> null
            else -> "s$x"
        }?.let { k to it }
    }.toMap().let(::juntar)

    internal fun valoresDoTexto(t: String): Map<String, Any?> = separar(t).mapValues { (_, x) ->
        when {
            x == "b1" -> true
            x == "b0" -> false
            x.startsWith("n") -> x.drop(1).let { it.toLongOrNull() ?: it.toDoubleOrNull() ?: it }
            else -> x.drop(1)
        }
    }

    // ---------- a linha conferida ----------

    private val sorteio = SecureRandom()

    private fun hmac(chave: ByteArray, texto: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(chave, "HmacSHA256")) }.doFinal(texto.toByteArray())

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Compara sem dizer, pelo tempo, onde está a diferença. */
    private fun igual(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    /** Lê linha por linha; se o tempo acabar no meio de uma, o que já chegou fica guardado para a próxima vez. */
    internal class Leitor(entrada: InputStream) {
        private val i = BufferedInputStream(entrada)
        private val buf = ByteArray(MAX_LINHA)
        private var n = 0

        fun linha(): String? {
            while (true) {
                val c = i.read()
                if (c < 0) return null
                if (c == '\n'.code) return String(buf, 0, n, Charsets.US_ASCII).also { n = 0 }
                if (n == buf.size) throw IOException("mensagem grande demais")
                buf[n++] = c.toByte()
            }
        }
    }

    /** Uma ligação já conferida: cada mensagem leva a sua prova, com o número dela (não dá para trocar, repetir nem tirar uma). */
    class Linha internal constructor(private val s: Socket, private val leitor: Leitor, private val sessao: ByteArray, private val souCasa: Boolean) : Closeable {
        private var enviadas = 0L
        private var recebidas = 0L
        val de: String get() = s.inetAddress?.hostAddress ?: "?"
        val fechada: Boolean get() = s.isClosed

        fun espera(ms: Int) { s.soTimeout = ms }

        @Synchronized
        fun mandar(campos: Map<String, String>) {
            val corpo = juntar(campos)
            val prova = hex(hmac(sessao, (if (souCasa) "casa|" else "carro|") + enviadas + "|" + corpo)).take(32)
            enviadas++
            s.getOutputStream().apply { write("$prova $corpo\n".toByteArray(Charsets.US_ASCII)); flush() }
        }

        /** A próxima mensagem; null = o outro lado fechou. [SocketTimeoutException] = nada no tempo de [espera]. */
        fun receber(): Map<String, String>? {
            val l = leitor.linha() ?: return null
            val corpo = l.substringAfter(' ', "")
            val prova = hex(hmac(sessao, (if (souCasa) "carro|" else "casa|") + recebidas + "|" + corpo)).take(32)
            if (!igual(prova, l.substringBefore(' '))) throw IOException("mensagem sem a prova certa")
            recebidas++
            return separar(corpo)
        }

        override fun close() { try { s.close() } catch (e: IOException) { } }
    }

    class NaoConfere(m: String) : IOException(m)

    /** O lado da casa: dá o desafio e só segue se quem ligou provar que tem a chave. */
    fun receberCarro(s: Socket, chave: ByteArray): Linha {
        s.tcpNoDelay = true
        s.soTimeout = 5_000
        val meu = hex(ByteArray(16).also(sorteio::nextBytes))
        val out = s.getOutputStream()
        out.write("$SAUDACAO $meu\n".toByteArray()); out.flush()
        val leitor = Leitor(s.getInputStream())
        val p = (leitor.linha() ?: throw IOException("fechou antes de se apresentar")).split(' ')
        if (p.size != 3 || p[0] != SAUDACAO || p[1].length != 32) throw NaoConfere("não fala a língua do portão")
        if (!igual(p[2], hex(hmac(chave, "carro|$meu|${p[1]}")))) {
            out.write("NAO\n".toByteArray()); out.flush()
            throw NaoConfere("a chave não confere")
        }
        out.write("OK ${hex(hmac(chave, "casa|$meu|${p[1]}"))}\n".toByteArray()); out.flush()
        return Linha(s, leitor, hmac(chave, "sessao|$meu|${p[1]}"), souCasa = true)
    }

    /** O lado do carro: responde ao desafio e confere que do outro lado está mesmo a casa. */
    fun entrar(s: Socket, chave: ByteArray): Linha {
        s.tcpNoDelay = true
        s.soTimeout = 5_000
        val leitor = Leitor(s.getInputStream())
        val o = (leitor.linha() ?: throw IOException("a TV fechou a ligação")).split(' ')
        if (o.size != 2 || o[0] != SAUDACAO) throw IOException("quem atendeu não é o app Casa da TV")
        val meu = hex(ByteArray(16).also(sorteio::nextBytes))
        val out = s.getOutputStream()
        out.write("$SAUDACAO $meu ${hex(hmac(chave, "carro|${o[1]}|$meu"))}\n".toByteArray()); out.flush()
        val r = leitor.linha() ?: throw IOException("a TV fechou a ligação")
        if (r == "NAO") throw NaoConfere("a Tuya configurada no carro e na TV não é a mesma")
        if (!igual(r, "OK " + hex(hmac(chave, "casa|${o[1]}|$meu")))) throw NaoConfere("quem atendeu não provou que é a TV de casa")
        return Linha(s, leitor, hmac(chave, "sessao|${o[1]}|$meu"), souCasa = false)
    }
}

/**
 * O lado do Fire Stick. [casa] lê e aciona o portão; [avisar] manda o estado novo para os carros ligados. [relogio] = ms desde que
 * o aparelho ligou, contando o tempo dormindo (um pedido velho não pode valer porque o relógio parou).
 */
class PortaoServidor(
    private val porta: Int,
    private val chave: () -> ByteArray?,
    private val casa: Casa,
    private val relogio: () -> Long = { System.nanoTime() / 1_000_000L },
    private val pode: (InetAddress) -> Boolean = PortaoFio::doTailscale,
    private val diz: (String) -> Unit = {},
    /** Quantos carros estão ligados, a cada um que entra ou sai. */
    private val quantos: (Int) -> Unit = {},
) {
    interface Casa {
        /** [fresco] = pergunta ao módulo agora; senão, o último valor que ele avisou. */
        fun estado(fresco: Boolean): PortaoFio.Estado

        /** Um pulso no [codigo], que tem de sair do valor contrário para [valor]. Não volta antes de saber o que houve. */
        fun mandar(codigo: String, valor: Boolean): PortaoFio.Resposta
    }

    private class Pedido { @Volatile var resposta: PortaoFio.Resposta? = null; val pronto = CountDownLatch(1) }

    @Volatile private var servidor: ServerSocket? = null
    private val linhas = CopyOnWriteArrayList<PortaoFio.Linha>()
    private val pedidos = LinkedHashMap<String, Pedido>()
    private val avisos = Executors.newSingleThreadExecutor { r -> Thread(r, "portao-carro-avisa").apply { isDaemon = true } }

    val ligado: Boolean get() = servidor?.isClosed == false
    val portaLocal: Int get() = servidor?.localPort ?: porta
    /** Quantos carros estão ligados agora. */
    val ligados: Int get() = linhas.size

    @Synchronized
    fun ligar() {
        if (ligado) return
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(porta), 8)
        servidor = s
        Thread({ atender(s) }, "portao-carro").apply { isDaemon = true }.start()
    }

    @Synchronized
    fun desligar() {
        try { servidor?.close() } catch (e: IOException) { }
        servidor = null
        linhas.forEach { it.close() }
    }

    /** O portão (ou a ligação com ele) mudou: conta para quem está ligado. */
    fun avisar() {
        if (linhas.isEmpty()) return
        avisos.execute {
            val m = estadoEmCampos("mudou", casa.estado(false))
            for (l in linhas) try { l.mandar(m) } catch (e: IOException) { l.close() }
        }
    }

    private fun atender(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (e: IOException) { if (s.isClosed) break else continue }
            if (!pode(c.inetAddress)) {
                diz("portão: recusei ${c.inetAddress.hostAddress}, que não vem do Tailscale")
                try { c.close() } catch (e: IOException) { }
                continue
            }
            Thread({ conversar(c) }, "portao-carro-linha").apply { isDaemon = true }.start()
        }
    }

    private fun conversar(c: Socket) {
        val de = c.inetAddress.hostAddress ?: "?"
        val k = chave()
        val l = try {
            if (k == null) throw IOException("o portão não está configurado na TV")
            PortaoFio.receberCarro(c, k)
        } catch (e: IOException) {
            if (e is PortaoFio.NaoConfere) diz("portão: $de tentou entrar e ${e.message}")
            try { c.close() } catch (x: IOException) { }
            return
        }
        // o carro que perdeu o sinal deixa a ligação antiga aberta: a mais velha dá lugar à nova
        while (linhas.size >= MAX) linhas.firstOrNull()?.let { linhas.remove(it); it.close() }
        linhas += l
        diz("portão: o carro se ligou ($de)")
        quantos(linhas.size)
        l.espera(OCIOSO_MS)
        try {
            while (true) {
                val m = l.receber() ?: break
                responder(l, m)
            }
        } catch (e: SocketTimeoutException) {
            // o carro sumiu sem fechar
        } catch (e: IOException) {
        } finally {
            linhas -= l
            l.close()
            diz("portão: o carro saiu ($de)")
            quantos(linhas.size)
        }
    }

    private fun responder(l: PortaoFio.Linha, m: Map<String, String>) {
        val n = m["n"].orEmpty()
        when (m["f"]) {
            "oi" -> l.mandar(mapOf("f" to "oi", "h" to relogio().toString()))
            "estado" -> l.mandar(estadoEmCampos("estado", casa.estado(m["fresco"] == "1")) + ("n" to n))
            "mandar" -> {
                val id = m["id"].orEmpty()
                val r = executar(id, m["cod"].orEmpty(), m["valor"] == "1", m["ate"]?.toLongOrNull() ?: 0L)
                l.mandar(mapOf("f" to "feito", "n" to n, "id" to id, "r" to r.houve.name, "porque" to r.porque, "h" to relogio().toString()))
            }
            "foi" -> {
                val id = m["id"].orEmpty()
                val r = consultar(id)
                l.mandar(mapOf("f" to "feito", "n" to n, "id" to id, "r" to r.houve.name, "porque" to r.porque, "h" to relogio().toString()))
            }
        }
    }

    private fun estadoEmCampos(f: String, e: PortaoFio.Estado): Map<String, String> = mapOf(
        "f" to f, "h" to relogio().toString(), "vivo" to (if (e.vivo) "1" else "0"), "porque" to e.motivo,
        "st" to PortaoFio.valoresEmTexto(e.valores), "ha" to PortaoFio.valoresEmTexto(e.idades),
    )

    private fun guardar(id: String, p: Pedido) {
        pedidos[id] = p
        while (pedidos.size > 64) pedidos.remove(pedidos.keys.first())
    }

    private fun executar(id: String, codigo: String, valor: Boolean, ate: Long): PortaoFio.Resposta {
        if (id.length < 16) return PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, "pedido sem número")
        val p: Pedido
        val velho: Pedido?
        synchronized(pedidos) {
            velho = pedidos[id]
            p = velho ?: Pedido().also { guardar(id, it) }
        }
        if (velho != null) return esperar(velho)                     // já foi (ou já foi cancelado): nunca duas vezes
        val falta = ate - relogio()
        val r = try {
            when {
                !CODIGO.matches(codigo) -> PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, "a TV não conhece o comando $codigo")
                falta <= 0 || falta > VALE_MAX_MS -> PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, "o pedido chegou tarde na TV")
                else -> casa.mandar(codigo, valor)
            }
        } catch (e: Exception) {
            PortaoFio.Resposta(PortaoFio.Houve.SEM_CONFIRMAR, e.message ?: e.javaClass.simpleName)
        }
        p.resposta = r
        p.pronto.countDown()
        diz("portão: o carro mandou o comando e ${NOME[r.houve]}" + (if (r.porque.isBlank()) "" else " (${r.porque})"))
        return r
    }

    /** "E o pedido tal?": o que houve com ele; se nunca chegou, fica cancelado (chegando depois, não vale mais). */
    private fun consultar(id: String): PortaoFio.Resposta {
        val p = synchronized(pedidos) {
            pedidos[id] ?: Pedido().also {
                it.resposta = PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, "o pedido não chegou na TV")
                it.pronto.countDown()
                guardar(id, it)
            }
        }
        return esperar(p)
    }

    private fun esperar(p: Pedido): PortaoFio.Resposta {
        p.pronto.await(8, TimeUnit.SECONDS)
        return p.resposta ?: PortaoFio.Resposta(PortaoFio.Houve.SEM_CONFIRMAR, "a TV ainda espera o módulo")
    }

    companion object {
        const val MAX = 4
        /** O carro dá sinal a cada 15 s: um minuto calado, ele sumiu. */
        private const val OCIOSO_MS = 60_000
        /** Um pedido vale poucos segundos; mais que isto é relógio errado. */
        private const val VALE_MAX_MS = 15_000L
        private val CODIGO = Regex("^gate\\d+$")
        private val NOME = mapOf(
            PortaoFio.Houve.CONFIRMOU to "o módulo confirmou", PortaoFio.Houve.SEM_CONFIRMAR to "o módulo não confirmou",
            PortaoFio.Houve.NAO_SAIU to "ele não saiu", PortaoFio.Houve.MUDOU to "o portão tinha mudado", PortaoFio.Houve.SUMIU to "sumiu",
        )
    }
}

/**
 * O lado do carro: mantém a ligação com o Fire Stick, guarda o último estado do portão (que chega sozinho a cada mudança) e manda
 * o comando. [destino] = endereço e porta (null = não configurado); [pode] = a VPN está de pé; [aoMudar] = o portão ou a ligação
 * mudou (fora da linha da tela); [diz] = para o registro.
 */
class PortaoCliente(
    private val destino: () -> Pair<String, Int>?,
    private val chave: () -> ByteArray?,
    private val pode: () -> Boolean = { true },
    private val aoMudar: () -> Unit = {},
    private val diz: (String) -> Unit = {},
    private val relogio: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Espera { @Volatile var m: Map<String, String>? = null; val pronto = CountDownLatch(1) }

    /** O portão como a TV contou por último. [em] = quando chegou (no [relogio]); [mudou] = quando cada valor mudou (idem). */
    class Visto(val valores: Map<String, Any?>, val em: Long, val mudou: Map<String, Long>)

    @Volatile private var linha: PortaoFio.Linha? = null
    @Volatile private var vivoEm = 0L
    @Volatile private var visto: Visto? = null
    /** Por que o portão não está vindo pela TV agora (vazio = está). */
    @Volatile var motivo = "ligando"
        private set
    /** Quanto a TV levou para responder da última vez (ms). */
    @Volatile var demora = -1L
        private set
    @Volatile private var ligado = false
    @Volatile private var geracao = 0
    /** Relógio da TV menos o do carro, pela mensagem que chegou mais depressa. */
    @Volatile private var diferenca = Long.MIN_VALUE
    private var linhaDeFundo: Thread? = null
    private val numero = AtomicInteger()
    private val esperas = ConcurrentHashMap<String, Espera>()
    private val umPorVez = Any()
    private val sono = Object()
    @Volatile private var acorda = false

    /** A TV está respondendo e a ligação dela com o módulo do portão está de pé. */
    val pronto: Boolean get() = linha != null && visto != null && relogio() - vivoEm < SILENCIO_MS

    /** O último estado, sem gastar nada; null = a TV não está respondendo. */
    fun agora(): Visto? = visto?.takeIf { pronto }

    @Synchronized
    fun ligar() {
        if (ligado) { acordar(); return }
        ligado = true
        val minha = ++geracao
        linhaDeFundo = Thread({ rodar(minha) }, "portao-casa").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun desligar() {
        ligado = false
        geracao++
        linha?.close()
        linhaDeFundo?.interrupt()
        linhaDeFundo = null
    }

    /** Tenta já (o carro chegou perto, a rede voltou, alguém vai usar o portão). */
    fun acordar() { synchronized(sono) { acorda = true; sono.notifyAll() } }

    /** Espera a ligação ficar de pé por até [ms], tentando várias vezes (alguém está esperando o portão). */
    fun esperarPronto(ms: Long): Boolean {
        val ate = relogio() + ms
        var tentei = Long.MIN_VALUE
        while (!pronto) {
            val agora = relogio()
            if (agora >= ate || !ligado) return false
            if (tentei == Long.MIN_VALUE || agora - tentei >= 700L) { tentei = agora; acordar() }
            Thread.sleep(40)
        }
        return true
    }

    /** Pergunta ao módulo (pela TV) como ele está agora. null = ninguém respondeu a tempo: a ligação é refeita. */
    fun perguntar(ms: Long = PERGUNTA_MS): Visto? {
        val l = linha?.takeIf { pronto } ?: return null
        val t0 = relogio()
        val r = pedir(l, mapOf("f" to "estado", "fresco" to "1"), ms)
        if (r == null) { l.close(); return null }
        demora = relogio() - t0
        return agora()
    }

    /** Manda um pulso. Só volta com uma resposta certa, ou com [PortaoFio.Houve.SUMIU] se a TV não respondeu nem depois. */
    fun mandar(codigo: String, valor: Boolean): PortaoFio.Resposta = synchronized(umPorVez) {
        val l = linha?.takeIf { pronto && diferenca != Long.MIN_VALUE } ?: return PortaoFio.Resposta(PortaoFio.Houve.NAO_SAIU, "sem ligação com a TV de casa")
        val id = UUID.randomUUID().toString()
        val ate = relogio() + diferenca + VALE_MS
        val r = pedir(l, mapOf("f" to "mandar", "id" to id, "cod" to codigo, "valor" to (if (valor) "1" else "0"), "ate" to ate.toString()), RESPOSTA_MS)
        resposta(r) ?: run {
            diz("a TV não respondeu ao comando; pergunto o que houve com ele")
            l.close()
            conferir(id)
        }
    }

    /** O que houve com o pedido [id], por uma ligação nova (a velha pode estar presa num túnel sem sinal). */
    private fun conferir(id: String): PortaoFio.Resposta {
        val ate = relogio() + CONFERE_MS
        while (relogio() < ate) {
            try {
                val (h, p) = destino() ?: break
                val k = chave() ?: break
                Socket().use { s ->
                    s.connect(InetSocketAddress(h, p), 2_500)
                    val l = PortaoFio.entrar(s, k)
                    l.espera(4_000)
                    l.mandar(mapOf("f" to "foi", "n" to "0", "id" to id))
                    while (true) {
                        val m = l.receber() ?: break
                        if (m["f"] == "feito" && m["id"] == id) resposta(m)?.let { return it }
                    }
                }
            } catch (e: IOException) { }
            try { Thread.sleep(300) } catch (e: InterruptedException) { break }
        }
        return PortaoFio.Resposta(PortaoFio.Houve.SUMIU, "a TV de casa parou de responder")
    }

    private fun resposta(m: Map<String, String>?): PortaoFio.Resposta? {
        if (m == null) return null
        val h = PortaoFio.Houve.entries.firstOrNull { it.name == m["r"] } ?: return null
        return PortaoFio.Resposta(h, m["porque"].orEmpty())
    }

    /** Manda e espera a resposta com o mesmo número; null = não veio (ou a ligação caiu). */
    private fun pedir(l: PortaoFio.Linha, campos: Map<String, String>, ms: Long): Map<String, String>? {
        val n = numero.incrementAndGet().toString()
        val e = Espera()
        esperas[n] = e
        try {
            l.mandar(campos + ("n" to n))
            e.pronto.await(ms, TimeUnit.MILLISECONDS)
            return e.m
        } catch (x: IOException) {
            return null
        } finally {
            esperas.remove(n)
        }
    }

    // ---------- a linha de fundo ----------

    private fun trabalhando(minha: Int) = ligado && geracao == minha

    private fun rodar(minha: Int) {
        var falhas = 0
        while (trabalhando(minha)) {
            val d = destino()
            val k = chave()
            val porque = when {
                d == null -> "sem o endereço do Fire Stick"
                k == null -> "falta a Tuya ou o id do portão"
                !pode() -> "o Tailscale do carro está desligado"
                else -> null
            }
            if (porque != null) {
                mudarMotivo(porque)
                dormir(if (d == null || k == null) 60_000L else 5_000L)
                continue
            }
            val inicio = relogio()
            var entrou = false
            try {
                conversar(d!!, k!!, minha) { entrou = true }
            } catch (e: Exception) {
                mudarMotivo(emFrase(e))
            }
            val tinha = visto != null
            linha?.close()
            linha = null
            visto = null
            for (e in esperas.values) e.pronto.countDown()
            if (tinha) avisar()
            if (!trabalhando(minha)) break
            // caiu depois de um bom tempo de pé: tenta logo; senão, cada vez mais espaçado
            falhas = if (entrou && relogio() - inicio > 60_000L) 0 else falhas + 1
            dormir(ESPERAS[falhas.coerceAtMost(ESPERAS.size - 1)])
        }
    }

    private fun conversar(d: Pair<String, Int>, k: ByteArray, minha: Int, entrou: () -> Unit) {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(d.first, d.second), CONECTA_MS)
            s.keepAlive = true
            val l = PortaoFio.entrar(s, k)
            l.espera(1_000)
            diferenca = Long.MIN_VALUE
            vivoEm = relogio()
            linha = l
            entrou()
            l.mandar(mapOf("f" to "estado", "n" to "0"))
            var falei = relogio()
            while (trabalhando(minha)) {
                val m = try { l.receber() ?: throw IOException("a TV fechou a ligação") } catch (e: SocketTimeoutException) { null }
                if (m != null) { vivoEm = relogio(); tratar(m) }
                if (relogio() - falei >= SINAL_MS) { falei = relogio(); l.mandar(mapOf("f" to "oi")) }
                if (relogio() - vivoEm >= SILENCIO_MS) throw IOException("a TV parou de responder")
            }
        } finally {
            try { s.close() } catch (e: IOException) { }
        }
    }

    private fun tratar(m: Map<String, String>) {
        val agora = relogio()
        m["h"]?.toLongOrNull()?.let { h -> if (diferenca == Long.MIN_VALUE || h - agora > diferenca) diferenca = h - agora }
        if (m["f"] == "estado" || m["f"] == "mudou") {
            if (m["vivo"] == "1") {
                val v = PortaoFio.valoresDoTexto(m["st"].orEmpty())
                val ha = PortaoFio.valoresDoTexto(m["ha"].orEmpty()).mapNotNull { (c, x) -> (x as? Long)?.let { c to agora - it } }.toMap()
                val antes = visto
                visto = Visto(v, agora, ha)
                mudarMotivo("")
                if (antes == null || antes.valores != v) avisar()
            } else {
                val tinha = visto != null
                visto = null
                mudarMotivo("a TV está de pé, mas sem ligação com o portão (${m["porque"].orEmpty()})")
                if (tinha) avisar()
            }
        }
        m["n"]?.let { n -> esperas[n]?.let { it.m = m; it.pronto.countDown() } }
    }

    private fun avisar() { try { aoMudar() } catch (e: Exception) { } }

    private fun mudarMotivo(m: String) {
        if (m == motivo) return
        motivo = m
        diz(if (m.isEmpty()) "ligado à TV de casa: o portão vem por ela" else "o portão não está vindo pela TV de casa: $m")
    }

    private fun emFrase(e: Exception): String = when {
        e is PortaoFio.NaoConfere -> e.message ?: "a TV não aceitou o carro"
        e is SocketTimeoutException -> "a TV de casa não respondeu"
        e is java.net.ConnectException -> "o app Casa da TV não está atendendo (${e.message})"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun dormir(ms: Long) {
        synchronized(sono) {
            if (!acorda) try { sono.wait(ms) } catch (e: InterruptedException) { }
            acorda = false
        }
    }

    companion object {
        /** Quanto vale um pedido, no relógio da TV: chegando depois disso, ele não é executado. */
        const val VALE_MS = 4_000L
        private const val CONECTA_MS = 5_000
        private const val PERGUNTA_MS = 2_500L
        /** O normal é menos de 1 s. Passando disto, pergunta por outra ligação o que houve (a TV espera o módulo antes de dizer). */
        private const val RESPOSTA_MS = 3_000L
        private const val CONFERE_MS = 6_000L
        private const val SINAL_MS = 15_000L
        const val SILENCIO_MS = 40_000L
        private val ESPERAS = longArrayOf(1_000L, 3_000L, 8_000L, 20_000L, 40_000L, 60_000L)
    }
}
