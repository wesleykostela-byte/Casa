package com.wesley.carhome

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Abre outro app quando o carro começa a andar (ex.: o de radar, que só mostra o aviso flutuante depois de aberto),
 * sem precisar tocar em nada. Pedido do Wesley (12/12). O app fica na tela por 5 s e o Jarvis volta para a tela de
 * antes (o app que estava na frente, o próprio Jarvis ou a tela inicial); o aviso flutuante dele continua por cima.
 *
 * Abre uma vez por partida do carro, só andando para a frente (nunca na ré: a câmera de ré não pode sumir) e sem
 * janelinha nem pergunta aberta.
 */
object AutoApp {
    private const val TAG = "carro"
    private const val SHOW_MS = 5_000L
    @Volatile private var busy = false

    /** Pronto para abrir? (Separado para os testes.) */
    fun ready(app: String, on: Boolean?, gear: String?, speed: Double?, launchedAt: Long, talking: Boolean): Boolean =
        app.isNotBlank() && on == true && launchedAt == 0L && !talking &&
            gear in setOf("D", "S", "M") && (speed ?: 0.0) >= 8.0

    /** Cada leitura do carro (o vigia chama, fora da thread da tela). */
    fun onCar(ctx: Context, cfg: Config, s: CarState) {
        if (s.on == false) {
            if (cfg.autoAppLaunchedAt != 0L) cfg.autoAppLaunchedAt = 0L
            return
        }
        if (busy) return
        val talking = OverlayService.running || Brain.hasQuestion()
        if (!ready(cfg.autoApp, s.on, s.gear, s.speed, cfg.autoAppLaunchedAt, talking)) return
        cfg.autoAppLaunchedAt = System.currentTimeMillis()
        val app = ctx.applicationContext
        Handler(Looper.getMainLooper()).post { launch(app, cfg.autoApp, cfg.autoAppName.ifBlank { cfg.autoApp }, test = false) }
    }

    /** Abre [pkg] e, depois de 5 s, volta para a tela de antes. Chame na thread da tela. */
    fun launch(app: Context, pkg: String, name: String, test: Boolean) {
        if (busy) return
        val front = WhatsAppSender.front
        if (front == pkg) {
            Registro.i(TAG, "o $name já está na tela: não abro de novo")
            return
        }
        val intent = app.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent == null) {
            Registro.w(TAG, "não achei o app $name para abrir (foi desinstalado?)")
            return
        }
        try {
            app.startActivity(intent)
        } catch (e: Exception) {
            Registro.w(TAG, "não consegui abrir o $name: ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        busy = true
        // v86: uma tela que a BYD abre sozinha (câmera) não é "a tela de antes": com o carro andando, volta para a tela
        // inicial (em 13 e 14/12 o Jarvis voltaria para com.byd.avc depois do CamSam). v131: nem a de inicialização automática
        val prev = front?.takeUnless { transientScreen(it) }
        val back = when (prev) {
            null -> "a tela inicial"
            app.packageName -> "o Jarvis"
            else -> prev
        }
        Registro.i(TAG, "abri o $name " + (if (test) "(teste)" else "ao começar a andar") + "; volto para $back em 5 s")
        Handler(Looper.getMainLooper()).postDelayed({
            try { goBack(app, prev, pkg) } finally { busy = false }
        }, SHOW_MS)
    }

    /**
     * Telas para as quais não se volta: as de câmera e de visão do carro, que somem sozinhas com o carro andando, e (v131)
     * duas da BYD que ninguém deixou na tela de propósito: a de "Desativar inicialização automática" e o descanso de tela.
     * De 21 a 29/12 a central avisou 15 vezes, depois de ligar, que a tela de inicialização automática estava na frente (sem
     * ninguém abrir), e o Jarvis "voltava" para ela 5 s depois de abrir o app de radar: era ele que abria a tela toda vez.
     */
    internal fun transientScreen(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p == "com.byd.avc" || p.contains("camera") || p.contains(".avm") || p.contains("panorama") || p.contains("360") ||
            p == InicioAutomatico.BYD_PKG || p == "com.byd.screensaver"
    }

    private fun goBack(app: Context, prev: String?, opened: String) {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val intent = when {
            // v130: com a rota aberta no Jarvis, sem uma tela de antes, volta para o mapa dela
            (prev == null || prev == opened) && Navegador.ativo ->
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).putExtra(MainActivity.EXTRA_TAB, Abas.ESTRADA)
            prev == null || prev == opened -> home
            prev == app.packageName -> Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            else -> app.packageManager.getLaunchIntentForPackage(prev) ?: home
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            app.startActivity(intent)
        } catch (e: Exception) {
            Registro.w(TAG, "não consegui voltar para a tela de antes: ${e.javaClass.simpleName}")
        }
    }

    /** Os apps com ícone (nome e pacote), em ordem de nome, para escolher em Configurações. */
    fun launchable(ctx: Context): List<Pair<String, String>> {
        val pm = ctx.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(query, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .filter { it.second != ctx.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }
}
