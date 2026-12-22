package com.wesley.jarvisagente.teste

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.wesley.jarvisagente.AgentService
import com.wesley.jarvisagente.AnthropicClient
import com.wesley.jarvisagente.History
import com.wesley.jarvisagente.Prefs
import com.wesley.jarvisagente.ScreenReader
import org.json.JSONObject

/**
 * Porta de entrada do teste no emulador (só existe na versão debug): o roteiro (tests/emulador/roteiro.py) manda comandos,
 * falas e ajustes por "am broadcast", e lê o resultado no logcat (etiqueta JarvisTeste). O texto vem em base64.
 */
class TesteReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        val t = i.getStringExtra("t")?.let { String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8) }.orEmpty()
        val svc = AgentService.instance
        when (val acao = i.getStringExtra("acao")) {
            "cmd" -> if (svc == null) log("ERRO serviço desligado") else svc.runCommand(t, typed = true)
            "bolha" -> svc?.toggleFromAssist() ?: log("ERRO serviço desligado")
            "fala" -> OuvidoFalso.falar(t)
            "ouvido" -> OuvidoFalso.ajustar(JSONObject(t))
            "api" -> { AnthropicClient.base = t; log("API $t") }
            "pref" -> {
                val o = JSONObject(t); val p = Prefs(ctx)
                for (k in o.keys()) when (k) {
                    "apiKey" -> p.apiKey = o.getString(k)
                    "model" -> p.model = o.getString(k)
                    "fastModel" -> p.fastModel = o.getString(k)
                    "speak" -> p.speak = o.getBoolean(k)
                    "sounds" -> p.sounds = o.getBoolean(k)
                    "wakeMode" -> p.wakeMode = o.getString(k)
                    "earlyStart" -> p.earlyStart = o.getBoolean(k)
                    "confirmSensitive" -> p.confirmSensitive = o.getBoolean(k)
                    "effort" -> p.effort = o.getString(k)
                    else -> log("ERRO ajuste desconhecido: $k")
                }
                log("PREF ok")
            }
            "historico" -> {
                val l = History.entries(ctx).take(t.toIntOrNull() ?: 1)
                for (e in l) log("HIST " + JSONObject().put("ouvido", e.heard).put("via", e.route).put("resposta", e.result).put("ms", e.ms).put("em", e.at))
                log("HIST fim")
            }
            "tela" -> Thread {
                val s = AgentService.instance
                if (s == null) log("ERRO serviço desligado")
                else {
                    val t0 = System.currentTimeMillis()
                    val o = try { ScreenReader(s).observe(withImage = false) } catch (e: Exception) { log("ERRO tela: $e"); null }
                    if (o != null) {
                        log("TELA app=${o.foregroundPackage} itens=${o.nodes.size} letras=${o.text.length} ms=${System.currentTimeMillis() - t0}")
                        o.text.lines().forEach { l -> log("TELA| $l") }
                    }
                }
                log("TELA fim")
            }.start()
            else -> log("ERRO ação desconhecida: $acao")
        }
    }

    private fun log(s: String) { Log.i("JarvisTeste", s) }
}
