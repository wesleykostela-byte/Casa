package com.wesley.jarvisagente.teste

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Um reconhecedor de voz de mentira para o emulador (só na versão debug). O roteiro manda a fala como uma lista de eventos
 * no tempo, do jeito que o reconhecedor do Google entrega: [[0,"p","abre"],[250,"p","abre o relógio"],[1100,"f","abre o relógio"]]
 * (p = parcial, f = final, x = código de erro; o final aceita outras hipóteses depois da primeira). Serve para testar a escuta contínua, o começo antecipado e os erros de ponta
 * a ponta, pelo mesmo SpeechRecognizer do Android que o app usa.
 */
class OuvidoFalso : RecognitionService() {

    private class Sessao(val cb: Callback, val segmentada: Boolean) { var viva = true; var tocando = false; var pronta = false }

    override fun onStartListening(intent: Intent, cb: Callback) {
        atual?.viva = false
        val seg = Build33 && !ignorarSegmentos && intent.hasExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION)
        val s = Sessao(cb, seg)
        atual = s
        total++
        if (mudas > 0) { mudas--; log("OUVIDO muda (nem pronto, nem erro)"); return }
        log("OUVIDO sessão $total segmentada=$seg")
        main.postDelayed({
            if (s.viva) {
                s.pronta = true
                falha { cb.readyForSpeech(Bundle()) }
                proxima()
                if (nivelMs > 0) nivel(s)
                // silêncio: o reconhecedor de verdade desiste depois de uns 5 s sem ninguém falar
                if (!seg) main.postDelayed({ if (s.viva && !s.tocando) { s.viva = false; falha { cb.error(SpeechRecognizer.ERROR_SPEECH_TIMEOUT) } } }, silencioMs)
            }
        }, prontoMs)
    }

    override fun onCancel(cb: Callback) { atual?.viva = false; log("OUVIDO cancelado") }
    override fun onStopListening(cb: Callback) { log("OUVIDO parar") }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        private val Build33 = android.os.Build.VERSION.SDK_INT >= 33
        @Volatile private var atual: Sessao? = null
        private val fila = ArrayDeque<JSONArray>()
        private var total = 0
        private var prontoMs = 120L
        private var silencioMs = 5_000L
        private var ignorarSegmentos = false
        /** De quanto em quanto tempo o reconhecedor avisa o nível da voz (o do Google avisa sem parar; 0 = nunca). */
        private var nivelMs = 400L
        private fun nivel(s: Sessao) { if (s.viva && nivelMs > 0) { falha { s.cb.rmsChanged(1f) }; main.postDelayed({ nivel(s) }, nivelMs) } }
        /** Quantas das próximas sessões não respondem nada (o reconhecedor travou). */
        private var mudas = 0

        private fun log(s: String) { Log.i("JarvisTeste", s) }
        private fun falha(f: () -> Unit) { try { f() } catch (e: Exception) { log("OUVIDO erro ao entregar: $e") } }

        fun ajustar(o: JSONObject) = main.post {
            prontoMs = o.optLong("pronto", prontoMs)
            silencioMs = o.optLong("silencio", silencioMs)
            mudas = o.optInt("mudas", mudas)
            ignorarSegmentos = o.optBoolean("ignorarSegmentos", ignorarSegmentos)
            nivelMs = o.optLong("nivel", nivelMs)
            log("OUVIDO ajustado")
        }

        /** Põe uma fala na fila; toca já se há alguém ouvindo, ou assim que a próxima sessão ficar pronta. */
        fun falar(json: String) = main.post { fila.addLast(JSONArray(json)); proxima() }

        /** Joga fora as falas que ainda não tocaram (o próximo teste não pode herdar as do anterior). */
        fun esvaziar() = main.post { log("OUVIDO fila esvaziada (${fila.size})"); fila.clear() }

        private fun proxima() {
            val s = atual ?: return
            if (!s.viva || !s.pronta || s.tocando) return
            val fala = fila.removeFirstOrNull() ?: return
            s.tocando = true
            falha { s.cb.beginningOfSpeech() }
            log("OUVIDO fala começou")
            for (i in 0 until fala.length()) {
                val e = fala.getJSONArray(i)
                val ultimo = i == fala.length() - 1
                main.postDelayed({
                    if (!s.viva) { if (ultimo) log("OUVIDO fala perdida (sessão cancelada)"); return@postDelayed }
                    val lista = ArrayList<String>(); for (k in 2 until e.length()) lista.add(e.optString(k))
                    val b = Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, lista) }
                    when (e.getString(1)) {
                        "p" -> falha { s.cb.partialResults(b) }
                        "f" -> {
                            log("OUVIDO final entregue")
                            if (s.segmentada) { falha { s.cb.segmentResults(b) }; s.tocando = false; main.postDelayed({ proxima() }, 150) }
                            else { s.viva = false; falha { s.cb.endOfSpeech() }; falha { s.cb.results(b) } }
                        }
                        "x" -> { s.viva = false; falha { s.cb.error(e.getInt(2)) } }
                    }
                }, e.getLong(0))
            }
        }
    }
}
