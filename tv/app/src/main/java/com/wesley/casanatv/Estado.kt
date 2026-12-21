package com.wesley.casanatv

// Vindo do app "Casa na TV" (com.wesley.casatv, v124/v125 do main), que o Wesley vai apagar: a ponte agora mora no Casa.

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v124: o estado da ponte para a tela (só dados: nada do Android aqui, para não prender a tela na memória). O serviço
 * escreve, a tela lê a cada segundo.
 */
object Estado {
    @Volatile var ligada = false
    @Volatile var conexoes = 0
    @Volatile var ultima = ""

    private val eventos = ArrayDeque<String>()
    private val hora = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun evento(texto: String) {
        synchronized(eventos) {
            eventos.addFirst("${hora.format(Date())}  $texto")
            while (eventos.size > MAX) eventos.removeLast()
        }
        if (texto.contains(" ligado à câmera")) {
            ultima = "${SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())}, de ${texto.substringBefore(' ')}"
        }
    }

    fun eventos(): List<String> = synchronized(eventos) { eventos.toList() }

    private const val MAX = 30
}
