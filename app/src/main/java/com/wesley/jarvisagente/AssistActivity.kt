package com.wesley.jarvisagente

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Atalho "Jarvis Ouvir": ícone próprio, tecla lateral (pressionar duas vezes → abrir app)
 * ou assistente padrão do aparelho. Liga ou desliga a escuta, sem abrir nenhuma tela.
 */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        JLog.init(this)   // o atalho pode ser o primeiro a subir o processo: registra falhas desde já
        val svc = AgentService.instance
        if (svc == null) {
            val ligado = try { Diagnostico.accessibilityEnabled(this) } catch (_: Throwable) { false }
            JLog.i("ATALHO", "Jarvis Ouvir sem agente rodando (acessibilidade ligada nas Configurações: $ligado)")
            Toast.makeText(this,
                if (ligado) "O Jarvis está ligado na Acessibilidade, mas não está rodando. Desligue e ligue de novo lá."
                else "Ative o Jarvis Agente em Acessibilidade primeiro.",
                Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        } else {
            svc.toggleFromAssist()
        }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
