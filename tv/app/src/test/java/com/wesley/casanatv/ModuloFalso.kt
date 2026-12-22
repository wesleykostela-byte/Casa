package com.wesley.casanatv

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Um módulo de portão de mentira, da versão 3.3 da Tuya: guarda os valores, confirma os comandos e avisa as mudanças. */
class ModuloFalso(portaFixa: Int = 0) : AutoCloseable {
    private val chave = CHAVE.toByteArray()
    private val cabecalho = "3.3".toByteArray() + ByteArray(12)
    val porta = ServerSocket(portaFixa, 5, InetAddress.getByName("127.0.0.1"))
    val valores = ConcurrentHashMap<Int, Boolean>(mapOf(1 to false, 101 to true, 102 to false))
    val comandos = AtomicInteger()
    @Volatile var responde = true
    /** Mudo: recebe tudo e não responde nada, nem as consultas. */
    @Volatile var mudo = false
    @Volatile private var cliente: Socket? = null

    init {
        Thread {
            try {
                while (true) porta.accept().let { s -> cliente = s; Thread { atender(s) }.apply { isDaemon = true }.start() }
            } catch (e: IOException) { }
        }.apply { isDaemon = true }.start()
    }

    private fun json(d: Map<Int, Boolean>) = """{"devId":"$ID","dps":{${d.entries.joinToString(",") { "\"${it.key}\":${it.value}" }}}}"""
    private fun mandar(s: Socket, seq: Int, cmd: Int, corpo: ByteArray) = synchronized(this) {
        s.getOutputStream().write(TuyaQuadro.montar55(seq, cmd, ByteArray(4) + corpo))
    }

    fun mudar(dp: Int, v: Boolean) {
        valores[dp] = v
        cliente?.let { mandar(it, 0, TuyaQuadro.ESTADO, cabecalho + TuyaQuadro.ecb(true, chave, json(mapOf(dp to v)).toByteArray())) }
    }

    private fun atender(s: Socket) {
        try {
            val e = DataInputStream(s.getInputStream())
            while (true) {
                val cabeca = ByteArray(16).also { e.readFully(it) }
                val corpo = ByteArray(java.nio.ByteBuffer.wrap(cabeca).getInt(12)).also { e.readFully(it) }
                val m = TuyaQuadro.abrir(cabeca + corpo, null)
                if (mudo) continue
                when (m.cmd) {
                    TuyaQuadro.CONSULTA -> mandar(s, m.seq, m.cmd, TuyaQuadro.ecb(true, chave, json(valores).toByteArray()))
                    TuyaQuadro.SINAL -> mandar(s, m.seq, m.cmd, ByteArray(0))
                    TuyaQuadro.CONTROLE -> {
                        comandos.incrementAndGet()
                        if (!responde) continue
                        mandar(s, m.seq, m.cmd, ByteArray(0))
                        TuyaQuadro.dps(String(TuyaQuadro.ecb(false, chave, m.corpo.copyOfRange(15, m.corpo.size)))).forEach { (k, v) -> mudar(k, v as Boolean) }
                    }
                }
            }
        } catch (e: Exception) { }
    }

    fun derrubar() = cliente?.close()
    override fun close() {
        porta.close()
        cliente?.close()
    }

    companion object {
        const val CHAVE = "0123456789abcdef"
        const val ID = "bf0123456789abcdefghij"
    }
}

/** A casa de mentira do [PortaoDireto]: a chave vem "da nuvem" e o módulo está neste computador. */
class CasaFalsa(var m: PortaoDireto.Modulo?) : PortaoDireto.Casa {
    val perguntas = AtomicInteger()
    override fun guardado() = m
    override fun guardar(m: PortaoDireto.Modulo) {
        this.m = m
    }
    override fun perguntar(): PortaoDireto.Modulo {
        perguntas.incrementAndGet()
        return PortaoDireto.Modulo(ModuloFalso.ID, ModuloFalso.CHAVE, mapOf("gate1" to 1, "gate1_fca" to 101, "gate1_fcf" to 102))
    }
    override fun escutar(id: String) = TuyaAchar.Anuncio(id, "127.0.0.1", "3.3")
    override fun varrer() = emptyList<String>()
}
