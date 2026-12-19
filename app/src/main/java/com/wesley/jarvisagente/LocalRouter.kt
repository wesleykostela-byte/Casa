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
            t.matches("(mostra |mostre |abre |abra )?(as )?notificacoes".toRegex()) ||
                    t.matches("(abaixa|abaixe|baixa|puxa|puxe|desce|abre|abra)( a)? (barra|cortina)( de| das)? notificac(ao|oes).*".toRegex()) -> { actions.notifications(); return silent("Notificações.") }
            t.matches("(mostra |mostre |abre |abra )?(o )?(painel|configuracoes) rapid[oa]s?".toRegex()) -> { actions.quickSettings(); return silent("Painel rápido.") }
            t.matches("(liga|ligar|acende|acender|acenda|ligue) (a )?lanterna".toRegex()) ->
                return silent(if (actions.torch(true)) "Lanterna ligada." else "Não consegui ligar a lanterna.")
            t.matches("(desliga|desligar|apaga|apagar|apague|desligue) (a )?lanterna".toRegex()) ->
                return silent(if (actions.torch(false)) "Lanterna desligada." else "Não consegui desligar a lanterna.")
            t.matches("(aumenta|aumentar|aumente|sobe|subir|suba) (o )?(volume|som)".toRegex()) -> { actions.volume(true); return silent("Volume aumentado.") }
            t.matches("(diminui|diminuir|diminua|abaixa|abaixar|abaixe|baixa) (o )?(volume|som)".toRegex()) -> { actions.volume(false); return silent("Volume reduzido.") }
            t.matches("(tira|tirar|tire|faz|faca) (um |uma )?(print|captura( de tela)?)".toRegex()) -> { actions.takeScreenshotToGallery(); return silent("Print salvo.") }
            isScroll(t, "baixo") -> { actions.swipe("down"); return silent("") }
            isScroll(t, "cima") -> { actions.swipe("up"); return silent("") }
            t.matches("que horas? (sao|e)( agora)?".toRegex()) ->
                return spoken("Agora são " + SimpleDateFormat("HH:mm", Locale("pt", "BR")).format(Date()) + ".")
            t.matches("(que|qual) (e a )?versao do android( e esta| e essa| e essa aqui)?".toRegex()) ->
                return spoken("Android ${Build.VERSION.RELEASE}, no ${Build.MANUFACTURER} ${Build.MODEL}.")
        }

        recipe(t, raw)?.let { return it }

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

    /**
     * 2. RECEITAS: tarefas conhecidas resolvidas direto por intent, sem chamar o modelo.
     * Usa o texto original (com acentos) para buscas e destinos.
     */
    private fun recipe(t: String, raw: String): Pair<String, Boolean>? {
        val clean = raw.trim().trimEnd('.', '!', '?')
        fun tail(re: Regex): String? = re.find(clean)?.groupValues?.last()?.trim()?.trimEnd('.', '!', '?')?.takeIf { it.length >= 2 }
        val enc = { q: String -> android.net.Uri.encode(q) }

        // Navegação: "me leve até Cuiabá", "rota para o aeroporto", "navegar até casa"
        tail(Regex("(?i)^(?:jarvis,? )?(?:me leve|me leva|leve-me|leva eu|navegar|navega|navegue|rota|tra[cç]a(?:r)? (?:a )?rota|como chego|como chegar)\\s+(?:at[eé]|para|pra|pro|ao|à|a)\\s+(.+?)(?:\\s+(?:pelo|no|usando o)\\s+(?:google )?maps)?$"))?.let { dest ->
            return silent(if (actions.openUri("google.navigation:q=${enc(dest)}")) "Rota para $dest." else "Não consegui abrir o Maps.")
        }
        // Mapa: "pesquise no Maps restaurantes perto de mim", "procura posto no mapa"
        tail(Regex("(?i)^(?:pesquis[ae]r?|procur[ae]r?|busc[ae]r?|mostr[ae]r?)\\s+(?:no|pelo)\\s+(?:google )?(?:maps|mapa)\\s+(.+)$"))
            ?.let { q -> return silent(if (actions.openUri("geo:0,0?q=${enc(q)}")) "Buscando no Maps." else "Não consegui abrir o Maps.") }
        tail(Regex("(?i)^(?:pesquis[ae]r?|procur[ae]r?|busc[ae]r?)\\s+(.+?)\\s+(?:no|pelo)\\s+(?:google )?(?:maps|mapa)$"))
            ?.let { q -> return silent(if (actions.openUri("geo:0,0?q=${enc(q)}")) "Buscando no Maps." else "Não consegui abrir o Maps.") }
        // YouTube
        tail(Regex("(?i)^(?:pesquis[ae]r?|procur[ae]r?|busc[ae]r?|toc[ae]r?|coloc[ae]r?|bot[ae])\\s+(.+?)\\s+no\\s+youtube$"))
            ?.let { q -> return silent(if (actions.openUri("https://www.youtube.com/results?search_query=${enc(q)}")) "Buscando no YouTube." else "Não consegui abrir o YouTube.") }
        // Spotify
        tail(Regex("(?i)^(?:toc[ae]r?|coloc[ae]r?|bot[ae]|pesquis[ae]r?)\\s+(.+?)\\s+no\\s+spotify$"))
            ?.let { q -> return silent(if (actions.openUri("spotify:search:${enc(q)}")) "Buscando no Spotify." else "Não consegui abrir o Spotify.") }
        // Google: "pesquise no Google X", "pesquisa X no google"
        (tail(Regex("(?i)^(?:pesquis[ae]r?|procur[ae]r?|busc[ae]r?)\\s+no\\s+google\\s+(.+)$"))
            ?: tail(Regex("(?i)^(?:pesquis[ae]r?|procur[ae]r?|busc[ae]r?)\\s+(.+?)\\s+no\\s+google$")))
            ?.let { q -> return silent(if (actions.openUri("https://www.google.com/search?q=${enc(q)}")) "Pesquisando." else "Não consegui abrir o navegador.") }

        // Telas de configuração
        val settings = listOf(
            "wi ?fi|wireless|internet sem fio" to android.provider.Settings.ACTION_WIFI_SETTINGS,
            "bluetooth" to android.provider.Settings.ACTION_BLUETOOTH_SETTINGS,
            "nfc" to android.provider.Settings.ACTION_NFC_SETTINGS,
            "tela|display|brilho|tempo limite" to android.provider.Settings.ACTION_DISPLAY_SETTINGS,
            "som|sons|volume|toque" to android.provider.Settings.ACTION_SOUND_SETTINGS,
            "bateria|economia de energia" to android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS,
            "localizacao|gps" to android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            "dados moveis|rede movel|chip" to android.provider.Settings.ACTION_DATA_ROAMING_SETTINGS,
            "acessibilidade" to android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS,
            "aplicativos|apps" to android.provider.Settings.ACTION_APPLICATION_SETTINGS,
            "data e hora|hora|data" to android.provider.Settings.ACTION_DATE_SETTINGS,
            "idioma|teclado" to android.provider.Settings.ACTION_LOCALE_SETTINGS,
            "nao perturbe" to android.provider.Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS
        )
        Regex("^(?:abre|abra|abrir|vai|va|ir|entra|entre|entrar)(?: (?:em|na|nas|no|para|pra))? (?:as |a |o )?(?:configurac(?:ao|oes)|ajustes?) (?:de |do |da |dos |das )?(.+)$").find(t)?.let { m ->
            val what = m.groupValues[1]
            settings.firstOrNull { (k, _) -> what.matches("($k)".toRegex()) }?.let { (_, action) ->
                return silent(if (actions.openSettings(action)) "Configuração aberta." else "Não consegui abrir.")
            }
        }

        // Alarme: "alarme para as 6 e meia", "me acorda às 7"
        Regex("^(?:coloca|coloque|cria|crie|poe|bota|define|programa|liga)?\\s*(?:um )?(?:alarme|despertador)(?: para| pra)?(?: as| a)? (\\d{1,2})(?:\\s*(?:h|horas?)?\\s*(\\d{1,2}))?(?: horas?)?(?: e (meia|quinze|trinta))?(?: (da manha|da tarde|da noite))?$|^me (?:acorda|acorde)(?: as| a)? (\\d{1,2})(?:\\s*(?:h|horas?)?\\s*(\\d{1,2}))?(?: horas?)?(?: e (meia|quinze|trinta))?(?: (da manha|da tarde|da noite))?$").find(t)?.let { m ->
            val g = m.groupValues
            val off = if (g[1].isNotEmpty()) 1 else 5
            var h = g[off].toInt()
            var min = g[off + 1].toIntOrNull() ?: when (g[off + 2]) { "meia", "trinta" -> 30; "quinze" -> 15; else -> 0 }
            if ((g[off + 3] == "da tarde" || g[off + 3] == "da noite") && h < 12) h += 12
            if (h in 0..23 && min in 0..59) {
                return spoken(if (actions.setAlarm(h, min)) "Alarme para %02d:%02d.".format(h, min) else "Não consegui criar o alarme.")
            }
        }
        // Timer: "timer de 5 minutos", "cronômetro de 30 segundos"
        Regex("^(?:coloca|coloque|cria|crie|poe|bota|liga|inicia)?\\s*(?:um )?(?:timer|temporizador|cronometro)(?: de| para| pra)? (\\d{1,3}) (segundos?|minutos?|horas?)$").find(t)?.let { m ->
            val n = m.groupValues[1].toInt()
            val secs = when { m.groupValues[2].startsWith("seg") -> n; m.groupValues[2].startsWith("min") -> n * 60; else -> n * 3600 }
            return spoken(if (actions.setTimer(secs)) "Timer de $n ${m.groupValues[2]}." else "Não consegui criar o timer.")
        }
        return null
    }

    private fun isScroll(t: String, dir: String): Boolean {
        if (t.split(' ').size > 7) return false
        // Só é "rolar" se a frase não tiver mais nada além de palavras de rolagem (evita engolir "vai lá embaixo e copia o log").
        val filler = setOf("rola","rolar","role","desce","descer","desca","sobe","subir","suba","fala","vai","joga","passa","arrasta","puxa",
            "para","pra","baixo","embaixo","cima","mais","um","pouco","a","o","tela","pagina","la","ai","agora","so","bem","de","novo","isso","lista")
        if (t.split(' ').any { it !in filler }) return false
        val verb = "^(rola|rolar|role|desce|descer|desca|sobe|subir|suba|fala|vai|joga|passa|arrasta|puxa)\\b".toRegex()
        if (!verb.containsMatchIn(t)) return false
        if (dir == "baixo") return t.contains("baixo") || (t.matches("^(desce|descer|desca)( a tela| mais| mais um pouco| um pouco)?$".toRegex()))
        return t.contains("cima") || t.matches("^(sobe|subir|suba)( a tela| mais| mais um pouco| um pouco)?$".toRegex())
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
