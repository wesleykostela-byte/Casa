package com.wesley.carhome

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * v106 (auditoria EST-06): os erros que antes sumiam em silêncio (centenas de "catch" vazios) passam a ficar no registro,
 * no máximo uma vez a cada 10 minutos por parte, com o tipo do erro e onde ele aconteceu: assim uma função que parou
 * de funcionar numa versão nova aparece no registro que vai para o Claude, sem lotar o arquivo.
 */
object Falhas {
    private const val EVERY_MS = 10 * 60_000L
    private val last = ConcurrentHashMap<String, Long>()

    /** A última linha anotada (para os testes e para conferir sem ler o arquivo do registro). */
    @Volatile internal var lastLine: String? = null
        private set

    /** Anota a falha da parte [nome] (no máximo uma vez a cada 10 minutos por parte). */
    fun anota(nome: String, e: Throwable) {
        val now = SystemClock.elapsedRealtime()
        val prev = last[nome]
        if (prev != null && now - prev in 0 until EVERY_MS) return
        last[nome] = now
        val onde = e.stackTrace.firstOrNull { it.className.startsWith("com.wesley") }?.let { "${it.fileName}:${it.lineNumber}" } ?: "?"
        val line = "$nome: ${e.javaClass.simpleName}: ${(e.message ?: "").take(120)} ($onde)"
        lastLine = line
        try {
            Registro.w("falha", line)
        } catch (x: Throwable) {
        }
    }

    /** Para os testes. */
    internal fun reset() {
        last.clear()
        lastLine = null
    }
}

/** Roda uma parte; um erro fica anotado em [Falhas] em vez de derrubar quem chamou ou sumir. */
internal inline fun parte(nome: String, block: () -> Unit) {
    try {
        block()
    } catch (e: Exception) {
        Falhas.anota(nome, e)
    }
}
