package com.wesley.carhome

/**
 * v112 (auditoria COD-18): as cores que se repetiam em mais de uma tela, num lugar só (mudar aqui muda em todas). As de cada
 * tela continuam nela; as da [TelaArt] (ciano, âmbar, verde...) são as da identidade do app.
 */
object Cores {
    /** O laranja do motor a combustão (HEV) nos gráficos da Viagem e do histórico. */
    const val HEV = 0xFFE8813D.toInt()
    /** O fundo escuro das barras e dos cartões dos gráficos. */
    const val ESCURO = 0xFF0B1422.toInt()
    /** O cinza apagado (sem leitura, motor desligado). */
    const val APAGADO = 0xFF5D6F87.toInt()
}
