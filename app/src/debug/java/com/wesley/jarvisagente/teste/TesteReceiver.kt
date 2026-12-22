package com.wesley.jarvisagente.teste

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.wesley.jarvisagente.AgentService
import com.wesley.jarvisagente.AnthropicClient
import com.wesley.jarvisagente.GeminiLive
import com.wesley.jarvisagente.History
import com.wesley.jarvisagente.Prefs
import com.wesley.jarvisagente.ScreenReader
import com.wesley.jarvisagente.VoiceSession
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
            "esvazia" -> OuvidoFalso.esvaziar()
            "eco" -> log("ECO $t")
            "troca_sessao" -> { VoiceSession.renewMs = t.toLong(); log("TROCA $t") }
            "api" -> { AnthropicClient.base = t; log("API $t") }
            "gemini" -> { GeminiLive.base = t; log("GEMINI $t") }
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
                    "voiceMode" -> p.voiceMode = o.getString(k)
                    "geminiKey" -> p.geminiKey = o.getString(k)
                    "geminiModel" -> p.geminiModel = o.getString(k)
                    else -> log("ERRO ajuste desconhecido: $k")
                }
                log("PREF ok")
            }
            // volume da mídia: "7" põe no nível 7 (e tira do mudo); vazio só mostra
            "vol" -> {
                val am = ctx.getSystemService(android.media.AudioManager::class.java)
                val m = android.media.AudioManager.STREAM_MUSIC
                t.toIntOrNull()?.let { am.adjustStreamVolume(m, android.media.AudioManager.ADJUST_UNMUTE, 0); am.setStreamVolume(m, it, 0) }
                log("VOL " + som(am))
            }
            // grava toda mudança de som nos próximos N ms (o silêncio do bip dura frações de segundo: por fora não dá para ver)
            "espia_som" -> Thread {
                val am = ctx.getSystemService(android.media.AudioManager::class.java)
                val fim = System.currentTimeMillis() + (t.toLongOrNull() ?: 6000)
                var antes = ""
                while (System.currentTimeMillis() < fim) {
                    val a = som(am)
                    if (a != antes) { log("SOM $a"); antes = a }
                    Thread.sleep(25)
                }
                log("SOM fim $antes")
            }.start()
            // quando a tela para de mudar depois de uma ação (amostra a árvore a cada 60 ms)
            "espia_tela" -> Thread {
                val s = AgentService.instance ?: return@Thread
                val t0 = System.currentTimeMillis()
                val dur = t.toLongOrNull() ?: 3000
                var antes = 0
                while (System.currentTimeMillis() - t0 < dur) {
                    val h = try { ScreenReader(s).observe(withImage = false).let { (it.foregroundPackage ?: "-") to it.text } } catch (_: Exception) { "erro" to "" }
                    if (h.second.hashCode() != antes) { antes = h.second.hashCode(); log("MUDOU em ${System.currentTimeMillis() - t0} ms: ${h.first}, ${h.second.length} letras") }
                    Thread.sleep(60)
                }
                log("MUDOU fim")
            }.start()
            // botões sem texto nem descrição na tela de agora, com o nome interno (id) de cada um
            "sem_rotulo" -> Thread {
                val s = AgentService.instance ?: return@Thread
                val o = ScreenReader(s).observe(withImage = false)
                val tocaveis = o.nodes.filter { it.isClickable || it.isCheckable || it.isLongClickable }
                val mudos = tocaveis.filter { com.wesley.jarvisagente.NodeGuard.texts(it).isEmpty() && it.hintText.isNullOrBlank() }
                log("MUDOS app=${o.foregroundPackage} tocaveis=${tocaveis.size} sem_rotulo=${mudos.size} com_id=${mudos.count { !it.viewIdResourceName.isNullOrBlank() }}")
                mudos.take(12).forEach { log("MUDOS| ${it.className?.toString()?.substringAfterLast('.')} ${it.viewIdResourceName ?: "(sem id)"}") }
                log("MUDOS fim")
            }.start()
            // o que está escrito no campo com o cursor
            "campo" -> {
                val f = svc?.rootInActiveWindow?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
                log("CAMPO " + (if (f == null) "(nenhum)" else if (f.isShowingHintText) "" else f.text?.toString().orEmpty()))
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

    private fun som(am: android.media.AudioManager): String {
        val m = android.media.AudioManager.STREAM_MUSIC
        val n = android.media.AudioManager.STREAM_NOTIFICATION
        return "midia=${am.getStreamVolume(m)}/${am.getStreamMaxVolume(m)} mudo=${am.isStreamMute(m)} notif=${am.getStreamVolume(n)} notif_mudo=${am.isStreamMute(n)} toque=${am.ringerMode}"
    }

    private fun log(s: String) { Log.i("JarvisTeste", s) }
}
