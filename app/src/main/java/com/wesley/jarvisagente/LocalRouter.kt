package com.wesley.jarvisagente

import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Parte LOCAL do híbrido: comandos simples resolvidos no próprio aparelho,
 * sem internet e sem gastar API. Se não reconhecer, devolve null e o pedido vai para o Claude.
 */
class LocalRouter(private val actions: Actions) {

    /** Resultado: (texto curto, falar?). null = não é comando local. Ações ficam caladas; perguntas são faladas. */
    fun handle(raw: String): Pair<String, Boolean>? = handleText(raw)?.let { (t, speak) -> t to speak }

    private fun silent(t: String) = t to false
    private fun spoken(t: String) = t to true

    private fun handleText(raw: String): Pair<String, Boolean>? {
        val t = Actions.normalize(raw)
            .replace("^(jarvis|ei jarvis|ok jarvis|por favor)\\s+".toRegex(), "")
            .replace("\\s+(por favor|pra mim|para mim)$".toRegex(), "")
            .trim()
        if (t.isEmpty()) return null

        when {
            t.matches("(volta|voltar|volte)( (uma tela|pra tras|para tras))?".toRegex()) -> { actions.back(); return silent("Voltando.") }
            t.matches("(vai |ir |va )?(para |pra )?(a )?(tela inicial|inicio|home)".toRegex()) -> { actions.home(); return silent("Tela inicial.") }
            t.matches("(mostra |mostre |abre |abra )?(os )?(apps )?recentes".toRegex()) -> { actions.recents(); return silent("Apps recentes.") }
            t.matches("(mostra |mostre |abre |abra )?(as )?notificacoes".toRegex()) -> { actions.notifications(); return silent("Notificações.") }
            t.matches("(mostra |mostre |abre |abra )?(o )?(painel|configuracoes) rapid[oa]s?".toRegex()) -> { actions.quickSettings(); return silent("Painel rápido.") }
            t.matches("(liga|ligar|acende|acender|acenda|ligue) (a )?lanterna".toRegex()) ->
                return silent(if (actions.torch(true)) "Lanterna ligada." else "Não consegui ligar a lanterna.")
            t.matches("(desliga|desligar|apaga|apagar|apague|desligue) (a )?lanterna".toRegex()) ->
                return silent(if (actions.torch(false)) "Lanterna desligada." else "Não consegui desligar a lanterna.")
            t.matches("(aumenta|aumentar|aumente|sobe|subir|suba) (o )?(volume|som)".toRegex()) -> { actions.volume(true); return silent("Volume aumentado.") }
            t.matches("(diminui|diminuir|diminua|abaixa|abaixar|abaixe|baixa) (o )?(volume|som)".toRegex()) -> { actions.volume(false); return silent("Volume reduzido.") }
            t.matches("(tira|tirar|tire|faz|faca) (um |uma )?(print|captura( de tela)?)".toRegex()) -> { actions.takeScreenshotToGallery(); return silent("Print salvo.") }
            t.matches("(rola|rolar|role|desce|descer|desca)( (a tela|mais))?( para baixo| pra baixo)?".toRegex()) && !t.contains("cima") -> { actions.swipe("down"); return silent("") }
            t.matches("(rola|rolar|role|sobe|subir|suba)( (a tela|mais))? (para|pra) cima".toRegex()) -> { actions.swipe("up"); return silent("") }
            t.matches("que horas? (sao|e)( agora)?".toRegex()) ->
                return spoken("Agora são " + SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date()) + ".")
            t.matches("(que|qual) (e a )?versao do android( e esta| e essa| e essa aqui)?".toRegex()) ->
                return spoken("Android ${Build.VERSION.RELEASE}, no ${Build.MANUFACTURER} ${Build.MODEL}.")
        }

        // "abre o WhatsApp" → só resolve aqui se o nome bater com um app instalado.
        val m = "^(abre|abra|abrir|abri|abrae|inicia|inicie|abre ai|abra ai) (o |a |os |as )?(app |aplicativo )?(do |da |de )?(.+)$".toRegex().find(t)
        if (m != null) {
            val name = m.groupValues[5].trim()
            // Pedido composto ("abre o relógio e mostra o mundial") vai para o Claude.
            if (!name.contains(" e ") && name.split(' ').size <= 3) {
                val app = actions.findApp(name, strict = true)
                if (app != null) {
                    return silent(if (actions.launch(app)) "Abrindo ${app.label}." else "Não consegui abrir ${app.label}.")
                }
            }
        }
        return null
    }

    companion object {
        /** Palavras que param o agente. */
        fun isStop(raw: String): Boolean =
            Actions.normalize(raw).matches("(jarvis )?(para|pare|parar|cancela|cancelar|chega|stop)( tudo)?".toRegex())

        /** Frases que desligam a escuta contínua. */
        fun isEndSession(raw: String): Boolean =
            Actions.normalize(raw).matches("(tchau|ate mais|ate logo|desliga|desligar|encerra|encerrar|pode parar de ouvir|para de ouvir|parar de ouvir|obrigado jarvis|valeu jarvis)( jarvis)?".toRegex())
    }
}
