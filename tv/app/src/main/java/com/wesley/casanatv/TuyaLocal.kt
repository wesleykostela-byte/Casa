package com.wesley.casanatv

import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * v15: os aparelhos da Tuya também atendem pela rede de casa (TCP 6668), sem passar pela nuvem: quem tem a chave local
 * conversa direto com eles. Aqui ficam as mensagens (o cabeçalho, a cifra e a conferência); a conversa é a [TuyaLocal].
 * O formato foi conferido contra a biblioteca tinytuya (os vetores estão no TuyaLocalTest).
 *
 * Dois formatos: "55AA" (versões 3.2, 3.3 e 3.4: AES-ECB, conferido por CRC ou HMAC) e "6699" (3.5: AES-GCM).
 */
object TuyaQuadro {
    const val NEGOCIAR = 0x03
    const val NEGOCIAR_RESPOSTA = 0x04
    const val NEGOCIAR_FIM = 0x05
    const val CONTROLE = 0x07
    const val ESTADO = 0x08
    const val SINAL = 0x09
    const val CONSULTA = 0x0a
    const val CONTROLE_NOVO = 0x0d
    const val CONSULTA_NOVA = 0x10
    const val QUEM_ESTA_AI = 0x25

    /** Uma mensagem aberta e conferida: [corpo] ainda pode estar cifrado (3.3 e 3.4). */
    class Msg(val seq: Int, val cmd: Int, val retorno: Int, val corpo: ByteArray)

    /** A conferência não bateu: a chave não é esta, ou a mensagem chegou estragada. */
    class Estragada(m: String) : IOException(m)

    private const val PREFIXO_55 = 0x000055AA
    private const val SUFIXO_55 = 0x0000AA55
    private const val PREFIXO_99 = 0x00006699
    private const val SUFIXO_99 = 0x00009966
    private const val MAX_CORPO = 16 * 1024

    fun hmac(chave: ByteArray, dados: ByteArray, tam: Int = dados.size): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(chave, "HmacSHA256"))
            update(dados, 0, tam)
            doFinal()
        }

    fun ecb(cifrar: Boolean, chave: ByteArray, dados: ByteArray, completar: Boolean = true): ByteArray =
        Cipher.getInstance(if (completar) "AES/ECB/PKCS5Padding" else "AES/ECB/NoPadding").run {
            init(if (cifrar) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(chave, "AES"))
            doFinal(dados)
        }

    fun gcm(cifrar: Boolean, chave: ByteArray, iv: ByteArray, dados: ByteArray, cabecalho: ByteArray? = null): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(if (cifrar) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(chave, "AES"), GCMParameterSpec(128, iv))
            if (cabecalho != null) updateAAD(cabecalho)
            doFinal(dados)
        }

    private fun crc(d: ByteArray, tam: Int): Int = CRC32().run {
        update(d, 0, tam)
        value.toInt()
    }

    /** O formato 55AA: com [chaveHmac] (3.4) a conferência é por HMAC; sem ela, por CRC. */
    fun montar55(seq: Int, cmd: Int, corpo: ByteArray, chaveHmac: ByteArray? = null): ByteArray {
        val fim = if (chaveHmac != null) 36 else 8
        val b = ByteBuffer.allocate(16 + corpo.size + fim)
        b.putInt(PREFIXO_55).putInt(seq).putInt(cmd).putInt(corpo.size + fim).put(corpo)
        val tam = 16 + corpo.size
        if (chaveHmac != null) b.put(hmac(chaveHmac, b.array(), tam)) else b.putInt(crc(b.array(), tam))
        b.putInt(SUFIXO_55)
        return b.array()
    }

    /** O formato 6699 (3.5 e a procura na rede): AES-GCM, com o cabeçalho conferido junto. */
    fun montar99(seq: Int, cmd: Int, corpo: ByteArray, chave: ByteArray, iv: ByteArray): ByteArray {
        val tam = iv.size + corpo.size + 16
        val b = ByteBuffer.allocate(18 + tam + 4)
        b.putInt(PREFIXO_99).putShort(0).putInt(seq).putInt(cmd).putInt(tam)
        val cabecalho = b.array().copyOfRange(4, 18)
        b.put(iv).put(gcm(true, chave, iv, corpo, cabecalho)).putInt(SUFIXO_99)
        return b.array()
    }

    /** Onde está a primeira mensagem nos [n] bytes de [d]: de [de] até [ate] (-1 = ainda falta chegar). Antes de [de] é lixo. */
    class Corte(val de: Int, val ate: Int)

    fun cortar(d: ByteArray, n: Int): Corte {
        val b = ByteBuffer.wrap(d)
        var i = 0
        while (i + 4 <= n) {
            val p = b.getInt(i)
            if (p == PREFIXO_55 || p == PREFIXO_99) {
                val cab = if (p == PREFIXO_55) 16 else 18
                if (i + cab > n) return Corte(i, -1)
                val tam = b.getInt(i + cab - 4)
                if (tam in 8..MAX_CORPO) {
                    val fim = i + cab + tam + (if (p == PREFIXO_99) 4 else 0)
                    return Corte(i, if (fim <= n) fim else -1)
                }
            }
            i++
        }
        return Corte(i.coerceAtMost(n), -1)
    }

    /** Confere e separa uma mensagem inteira. [chave] = a do HMAC (3.4) ou a do GCM (6699); null = CRC (3.3). */
    fun abrir(m: ByteArray, chave: ByteArray?): Msg {
        val b = ByteBuffer.wrap(m)
        if (b.getInt(0) == PREFIXO_99) {
            if (chave == null) throw Estragada("mensagem 3.5 sem chave")
            val seq = b.getInt(6)
            val cmd = b.getInt(10)
            val tam = b.getInt(14)
            if (tam < 28 || 18 + tam > m.size) throw Estragada("mensagem curta")
            val aberto = try {
                gcm(false, chave, m.copyOfRange(18, 30), m.copyOfRange(30, 18 + tam), m.copyOfRange(4, 18))
            } catch (e: GeneralSecurityException) {
                throw Estragada("a chave não abre a mensagem")
            }
            val (retorno, corpo) = separarRetorno(cmd, aberto)
            return Msg(seq, cmd, retorno, corpo)
        }
        val seq = b.getInt(4)
        val cmd = b.getInt(8)
        val tam = b.getInt(12)
        val fim = if (chave != null) 36 else 8
        if (tam < fim || 16 + tam > m.size) throw Estragada("mensagem curta")
        val ate = 16 + tam - fim
        val certa = if (chave != null) {
            MessageDigest.isEqual(hmac(chave, m, ate), m.copyOfRange(ate, ate + 32))
        } else {
            crc(m, ate) == b.getInt(ate)
        }
        if (!certa) throw Estragada("a conferência da mensagem não bateu")
        val (retorno, corpo) = separarRetorno(cmd, m.copyOfRange(16, ate))
        return Msg(seq, cmd, retorno, corpo)
    }

    /** O aparelho põe na frente do corpo 4 bytes com o resultado (0 = certo); nem todo firmware manda. */
    private fun separarRetorno(cmd: Int, c: ByteArray): Pair<Int, ByteArray> {
        val tem = when {
            c.size < 4 -> false
            // o acordo da chave (3.5) é binário: 48 bytes sem o resultado, 52 com ele
            cmd == NEGOCIAR_RESPOSTA && (c.size == 48 || c.size == 52) -> c.size == 52
            else -> c[0].toInt() == 0 && c[1].toInt() == 0 && c[2].toInt() == 0
        }
        return if (tem) (c[3].toInt() and 0xff) to c.copyOfRange(4, c.size) else 0 to c
    }

    /** Os valores ("dps") de uma resposta, pelo número do DP; vazio = a mensagem não traz valores. */
    fun dps(texto: String): Map<Int, Any?> {
        if (!texto.trimStart().startsWith("{")) return emptyMap()
        val o = try {
            JSONObject(texto)
        } catch (e: Exception) {
            return emptyMap()
        }
        val d = o.optJSONObject("dps") ?: o.optJSONObject("data")?.optJSONObject("dps") ?: return emptyMap()
        val out = LinkedHashMap<Int, Any?>()
        for (k in d.keys()) k.toIntOrNull()?.let { out[it] = d.opt(k) }
        return out
    }
}

/**
 * v15: a conversa com um aparelho da Tuya pela rede de casa. Uma ligação só, que fica aberta: o aparelho avisa cada mudança
 * na hora. Quem usa chama [ligar], depois [receber] num laço e, de tempos em tempos, [sinal] (senão o aparelho desliga).
 * Escrever pode ser de outra thread; ler, de uma só.
 */
class TuyaLocal(
    val ip: String,
    private val id: String,
    chave: String,
    val versao: String,
    /** Os DPs que interessam (alguns aparelhos só respondem quando se diz quais). */
    private val interessam: Collection<Int>,
    private val porta: Int = PORTA,
) : Closeable {
    /** A chave local (ou a versão) não serve para este aparelho. */
    class ChaveErrada(m: String) : IOException(m)

    /** O aparelho desligou na nossa cara. */
    private class Fechou : IOException("o módulo fechou a ligação")

    class Recebida(val cmd: Int, val retorno: Int, val texto: String, val dps: Map<Int, Any?>)

    private val real = chave.toByteArray(Charsets.ISO_8859_1)
    @Volatile private var sessao = real
    private val cabecalho = versao.toByteArray(Charsets.US_ASCII) + ByteArray(12)
    private val nova = versao >= "3.4"
    private val so = Socket()
    private var seq = 1
    private var lidos = ByteArray(2048)
    private var n = 0
    private val sorte = SecureRandom()

    /** Os aparelhos que só respondem à consulta com a lista de DPs (os de "22 letras"; a 3.2 é sempre assim). */
    private var comLista = versao == "3.2"

    /** Liga, acerta a chave da conversa (3.4 e 3.5) e devolve o estado de agora. */
    fun ligar(esperaMs: Int = 5_000): Map<Int, Any?> {
        if (real.size != 16) throw ChaveErrada("a chave local não tem 16 letras")
        so.tcpNoDelay = true
        // fechando, o que ainda não saiu é jogado fora: um comando do portão nunca chega atrasado
        so.setSoLinger(true, 0)
        so.connect(InetSocketAddress(ip, porta), esperaMs)
        return try {
            apresentar(esperaMs)
        } catch (e: Fechou) {
            // é assim que ele reage a uma chave ou versão que não é a dele
            throw ChaveErrada("o módulo fechou a ligação sem responder (a chave local pode ter mudado)")
        }
    }

    private fun apresentar(esperaMs: Int): Map<Int, Any?> {
        if (nova) negociar(esperaMs)
        for (vez in 1..2) {
            consultar()
            val ate = System.nanoTime() + esperaMs * 1_000_000L
            while (true) {
                val r = receber(faltam(ate)) ?: break
                if (r.dps.isNotEmpty()) return r.dps
                if (!comLista && r.texto.contains("data unvalid")) {
                    comLista = true
                    break
                }
            }
            if (!comLista) break
        }
        throw IOException("o módulo atendeu, mas não disse o estado")
    }

    private fun faltam(ate: Long): Int = ((ate - System.nanoTime()) / 1_000_000L).coerceIn(0L, 60_000L).toInt()

    /** 3.4 e 3.5: cada conversa tem uma chave nova, combinada com a chave local (é também a prova de que a chave é a certa). */
    private fun negociar(esperaMs: Int) {
        val meu = ByteArray(16).also { sorte.nextBytes(it) }
        escrever(TuyaQuadro.NEGOCIAR, meu)
        val ate = System.nanoTime() + esperaMs * 1_000_000L
        var r: ByteArray? = null
        while (r == null) {
            val m = try {
                proxima(faltam(ate))
            } catch (e: TuyaQuadro.Estragada) {
                throw ChaveErrada("a chave local não é a deste módulo")
            } ?: throw ChaveErrada("o módulo não aceitou a chave local")
            if (m.cmd == TuyaQuadro.NEGOCIAR_RESPOSTA) {
                r = try {
                    decifrar(m.corpo)
                } catch (e: GeneralSecurityException) {
                    throw ChaveErrada("a chave local não é a deste módulo")
                }
            }
        }
        if (r.size < 48) throw ChaveErrada("o módulo respondeu ao acordo da chave de um jeito desconhecido")
        val dele = r.copyOfRange(0, 16)
        if (!MessageDigest.isEqual(TuyaQuadro.hmac(real, meu), r.copyOfRange(16, 48))) throw ChaveErrada("a chave local não é a deste módulo")
        escrever(TuyaQuadro.NEGOCIAR_FIM, TuyaQuadro.hmac(real, dele))
        val x = ByteArray(16) { (meu[it].toInt() xor dele[it].toInt()).toByte() }
        sessao = if (versao == "3.4") TuyaQuadro.ecb(true, real, x, completar = false)
        else TuyaQuadro.gcm(true, real, meu.copyOfRange(0, 12), x).copyOfRange(0, 16)
    }

    // ---------- escrever ----------

    private fun agora() = System.currentTimeMillis() / 1000L

    /** Pede o estado de tudo (a resposta chega no [receber]). */
    fun consultar() {
        when {
            comLista -> escrever(
                TuyaQuadro.CONTROLE_NOVO,
                """{"devId":"$id","uid":"$id","t":"${agora()}","dps":{${(interessam.toSortedSet() + 1).distinct().joinToString(",") { "\"$it\":null" }}}}""",
            )
            nova -> escrever(TuyaQuadro.CONSULTA_NOVA, "{}")
            else -> escrever(TuyaQuadro.CONSULTA, """{"gwId":"$id","devId":"$id","uid":"$id","t":"${agora()}"}""")
        }
    }

    /** Manda um valor (sim ou não) para o DP [dp]. */
    fun controlar(dp: Int, valor: Boolean) {
        if (nova) escrever(TuyaQuadro.CONTROLE_NOVO, """{"protocol":5,"t":${agora()},"data":{"dps":{"$dp":$valor}}}""")
        else escrever(TuyaQuadro.CONTROLE, """{"devId":"$id","uid":"$id","t":"${agora()}","dps":{"$dp":$valor}}""")
    }

    /** "Continuo aqui": sem isto o aparelho fecha a ligação em uns 30 s. */
    fun sinal() = escrever(TuyaQuadro.SINAL, """{"gwId":"$id","devId":"$id"}""")

    private fun escrever(cmd: Int, corpo: String) = escrever(cmd, corpo.toByteArray(Charsets.UTF_8))

    @Synchronized
    private fun escrever(cmd: Int, corpo: ByteArray) {
        val comCabecalho = cmd == TuyaQuadro.CONTROLE || cmd == TuyaQuadro.CONTROLE_NOVO || cmd == TuyaQuadro.ESTADO
        val m = when {
            versao >= "3.5" -> TuyaQuadro.montar99(seq, cmd, if (comCabecalho) cabecalho + corpo else corpo, sessao, ByteArray(12).also { sorte.nextBytes(it) })
            nova -> TuyaQuadro.montar55(seq, cmd, TuyaQuadro.ecb(true, sessao, if (comCabecalho) cabecalho + corpo else corpo), sessao)
            else -> TuyaQuadro.ecb(true, real, corpo).let { c -> TuyaQuadro.montar55(seq, cmd, if (comCabecalho) cabecalho + c else c) }
        }
        seq++
        so.getOutputStream().run {
            write(m)
            flush()
        }
    }

    // ---------- ler ----------

    /** A próxima mensagem do aparelho; null = nada chegou em [ms]. Lança erro se a ligação caiu. */
    fun receber(ms: Int): Recebida? {
        val m = proxima(ms) ?: return null
        val texto = try {
            String(decifrar(m.corpo), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            throw ChaveErrada("a chave local não abre as respostas do módulo")
        }
        return Recebida(m.cmd, m.retorno, texto, TuyaQuadro.dps(texto))
    }

    private fun decifrar(corpo: ByteArray): ByteArray {
        var c = corpo
        if (c.isEmpty()) return c
        if (versao == "3.4") c = TuyaQuadro.ecb(false, sessao, c)
        if (c.size >= 15 && String(c, 0, 3, Charsets.ISO_8859_1) == versao) c = c.copyOfRange(15, c.size)
        // as recusas às vezes vêm sem cifra ("json obj data unvalid")
        if (!nova && c.isNotEmpty() && c.size % 16 == 0) c = TuyaQuadro.ecb(false, real, c)
        return c
    }

    private fun proxima(ms: Int): TuyaQuadro.Msg? {
        val ate = System.nanoTime() + ms * 1_000_000L
        while (true) {
            val corte = TuyaQuadro.cortar(lidos, n)
            if (corte.ate > 0) {
                val m = lidos.copyOfRange(corte.de, corte.ate)
                consumir(corte.ate)
                return TuyaQuadro.abrir(m, if (nova) sessao else null)
            }
            if (corte.de > 0) consumir(corte.de)
            if (n == lidos.size) lidos = lidos.copyOf(lidos.size * 2)
            so.soTimeout = faltam(ate).coerceAtLeast(1)
            val k = try {
                so.getInputStream().read(lidos, n, lidos.size - n)
            } catch (e: SocketTimeoutException) {
                return null
            }
            if (k < 0) throw Fechou()
            n += k
        }
    }

    private fun consumir(ate: Int) {
        lidos.copyInto(lidos, 0, ate, n)
        n -= ate
    }

    override fun close() {
        try {
            so.close()
        } catch (e: Exception) { }
    }

    companion object {
        const val PORTA = 6668
        val VERSOES = listOf("3.3", "3.4", "3.5")
    }
}

/** v15: acha os aparelhos da Tuya na rede de casa: eles se anunciam sozinhos (UDP) e deixam a porta 6668 aberta. */
object TuyaAchar {
    class Anuncio(val id: String, val ip: String, val versao: String)

    /** A chave dos anúncios é a mesma em todos os aparelhos (é pública: só o anúncio usa, nunca os comandos). */
    val CHAVE_ANUNCIO: ByteArray = MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".toByteArray(Charsets.US_ASCII))

    private val PORTAS = intArrayOf(6666, 6667, 7000)

    /** Lê um anúncio (os três formatos que existem); null = não é de um aparelho da Tuya. */
    fun ler(d: ByteArray): Anuncio? {
        val texto = try {
            val corte = TuyaQuadro.cortar(d, d.size)
            if (corte.ate > 0) {
                val m = d.copyOfRange(corte.de, corte.ate)
                val nova = ByteBuffer.wrap(m).getInt(0) == 0x00006699
                val c = TuyaQuadro.abrir(m, if (nova) CHAVE_ANUNCIO else null).corpo
                String(if (nova || c.firstOrNull() == '{'.code.toByte()) c else TuyaQuadro.ecb(false, CHAVE_ANUNCIO, c), Charsets.UTF_8)
            } else {
                String(TuyaQuadro.ecb(false, CHAVE_ANUNCIO, d), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            return null
        }
        return try {
            val o = JSONObject(texto.trimEnd('\u0000'))
            val id = o.optString("gwId")
            val ip = o.optString("ip")
            if (o.optString("from") == "app" || id.isBlank() || ip.isBlank()) null else Anuncio(id, ip, o.optString("version").ifBlank { "3.3" })
        } catch (e: Exception) {
            null
        }
    }

    /** O pedido "quem está aí?" (os aparelhos 3.5 só se anunciam quando alguém pergunta). */
    fun pergunta(meuIp: String): ByteArray = TuyaQuadro.montar99(
        0, TuyaQuadro.QUEM_ESTA_AI, """{"from":"app","ip":"$meuIp"}""".toByteArray(Charsets.UTF_8), CHAVE_ANUNCIO,
        ByteArray(12).also { SecureRandom().nextBytes(it) },
    )

    /** Escuta os anúncios por até [ms] e devolve o do aparelho [id]; null = não apareceu. */
    fun escutar(id: String, ms: Long, meuIp: String?): Anuncio? {
        val ouvintes = PORTAS.toList().mapNotNull { p ->
            try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 150
                    bind(InetSocketAddress(p))
                }
            } catch (e: Exception) {
                null
            }
        }
        try {
            val ate = System.nanoTime() + ms * 1_000_000L
            val buf = ByteArray(4096)
            var perguntarEm = 0L
            while (System.nanoTime() < ate) {
                if (ouvintes.isEmpty()) return null
                if (meuIp != null && System.nanoTime() >= perguntarEm) {
                    perguntarEm = System.nanoTime() + 3_000_000_000L
                    try {
                        val p = pergunta(meuIp)
                        ouvintes.last().send(DatagramPacket(p, p.size, InetAddress.getByName("255.255.255.255"), 7000))
                    } catch (e: Exception) { }
                }
                for (s in ouvintes) {
                    val pac = DatagramPacket(buf, buf.size)
                    try {
                        s.receive(pac)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    ler(buf.copyOf(pac.length))?.takeIf { it.id == id }?.let { return it }
                }
            }
            return null
        } finally {
            ouvintes.forEach { it.close() }
        }
    }

    /** Os endereços da rede de [meuIp] (os 254 vizinhos) com a porta da Tuya aberta. */
    fun varrer(meuIp: String, porta: Int = TuyaLocal.PORTA): List<String> {
        val rede = meuIp.substringBeforeLast('.', "")
        if (rede.isBlank()) return emptyList()
        val turma = Executors.newFixedThreadPool(32)
        try {
            val tarefas = (1..254).map { "$rede.$it" }.filter { it != meuIp }.map { ip ->
                turma.submit(Callable {
                    try {
                        Socket().use { it.connect(InetSocketAddress(ip, porta), 600) }
                        ip
                    } catch (e: Exception) {
                        null
                    }
                })
            }
            return tarefas.mapNotNull {
                try {
                    it.get()
                } catch (e: Exception) {
                    null
                }
            }
        } finally {
            turma.shutdownNow()
        }
    }
}
