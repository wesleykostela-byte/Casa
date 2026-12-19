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
        val svc = AgentService.instance
        if (svc == null) {
            Toast.makeText(this, "Ative o Jarvis Agente em Acessibilidade primeiro.", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            svc.toggleFromAssist()
        }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}
