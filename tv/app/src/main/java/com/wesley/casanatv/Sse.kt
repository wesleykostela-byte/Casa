package com.wesley.casanatv

/**
 * v6: lê o "text/event-stream" do Firebase linha a linha (o site pede algo e a TV fica sabendo na hora, sem perguntar ao
 * banco a cada segundo). Cada evento chega como "event: put" + "data: {...}" + uma linha vazia.
 */
class LeitorSse(private val aoEvento: (tipo: String, dados: String) -> Unit) {
    private var tipo = ""
    private val dados = StringBuilder()

    fun linha(l: String) {
        when {
            l.isEmpty() -> {
                if (tipo.isNotEmpty() || dados.isNotEmpty()) aoEvento(tipo.ifEmpty { "message" }, dados.toString())
                tipo = ""
                dados.setLength(0)
            }
            l.startsWith(":") -> {}
            l.startsWith("event:") -> tipo = l.substring(6).trim()
            l.startsWith("data:") -> {
                if (dados.isNotEmpty()) dados.append('\n')
                dados.append(l.substring(5).removePrefix(" "))
            }
        }
    }
}
