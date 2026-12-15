package com.wesley.carhome

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager

/**
 * v94: a tela própria do painel de instrumentos, aberta pelo Jarvis na tela do painel ([Painel.send]). Fica numa tarefa
 * só dela: a tela da central continua com o Jarvis de sempre.
 */
class PainelActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_CLOSE, false) == true) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(PainelView(this))
        Painel.attach(this)
        Registro.i("painel", "tela do painel aberta na ${Painel.where(this)}")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_CLOSE, false)) finish()
    }

    override fun onDestroy() {
        Painel.detach(this)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CLOSE = "fechar"
    }
}
