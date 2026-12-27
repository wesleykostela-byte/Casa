package com.wesley.casanatv

/** v6: o estado do vigia da câmera para as telas e para o site (só dados; o serviço escreve, a tela lê). */
object Visao {
    /** A tela da câmera está aberta na TV: o vigia solta a câmera enquanto isso (e volta sozinho depois). */
    @Volatile var telaDaCamera = false

    /** O que o vigia está fazendo agora, em português ("vigiando", "sem imagem: ..."). */
    @Volatile var estado = "desligado"
    @Volatile var vendo = false
    @Volatile var quadrosPorSegundo = 0f
    @Volatile var motor = ""
    /** v18: quanto o vídeo do vigia está atrás do que a câmera já mandou, em ms (-1 = o motor não diz). */
    @Volatile var atrasoMs = -1L
    @Volatile var ultimoMovimento = 0L

    /** O último evento guardado ("14:12 Entregador com pacote"). */
    @Volatile var ultimoEvento = ""
    /** O último problema com o Claude (vazio = tudo certo). */
    @Volatile var claude = ""
    /** O último problema com o Firebase (vazio = tudo certo). */
    @Volatile var nuvem = ""
}
