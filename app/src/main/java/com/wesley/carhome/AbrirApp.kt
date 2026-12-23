package com.wesley.carhome

import android.content.Context
import android.content.Intent
import java.text.Normalizer

/**
 * Abrir apps pela voz (v76, pergunta do Wesley em 13/12): "abre o Spotify", "abre o radar", "abre o Jarvis na Estrada".
 * Procura entre os apps com ícone da multimídia pelo nome falado (igual, começa com, contém). "Radar" é o app escolhido
 * em Configurações para abrir quando o carro começa a andar (o CamSam PLUS não tem "radar" no nome). O próprio Jarvis
 * abre na aba pedida.
 */
object AbrirApp {
    /** Sem acento e em minúsculas, para comparar o nome falado com o dos apps. */
    internal fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase().trim()

    private fun clean(spoken: String): String {
        var w = norm(spoken)
        for (p in listOf("o aplicativo ", "aplicativo ", "o app ", "app ", "a aba ", "aba ", "o ", "a ")) w = w.removePrefix(p)
        return w.trim()
    }

    /** A aba do Jarvis pelo nome falado ("estrada", "ultima hora"...); null = não é uma aba. */
    internal fun tabFor(name: String?): Int? {
        val n = clean(name ?: return null)
        if (n.isEmpty()) return null
        val labels = Abas.LABELS.map { norm(it) }
        return labels.indexOf(n).takeIf { it >= 0 } ?: labels.indexOfFirst { n.contains(it) }.takeIf { it >= 0 }
    }

    /** O app mais parecido com [spoken] entre [apps] (nome, pacote); null = nenhum. */
    internal fun best(spoken: String, apps: List<Pair<String, String>>): Pair<String, String>? {
        val w = clean(spoken)
        if (w.isEmpty()) return null
        return apps.firstOrNull { norm(it.first) == w }
            ?: apps.firstOrNull { norm(it.first).startsWith(w) }
            ?: apps.firstOrNull { norm(it.first).contains(w) }
            ?: apps.firstOrNull { norm(it.first).length >= 3 && w.contains(norm(it.first)) }
            ?: apps.firstOrNull { w.length >= 4 && it.second.lowercase().contains(w.replace(" ", "")) }
    }

    /** A tela principal do Jarvis, na aba [tab] (null = a que estiver), por cima do que estiver aberto. */
    fun jarvis(ctx: Context, tab: Int?) {
        val intent = Intent(ctx.applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        if (tab != null) intent.putExtra(MainActivity.EXTRA_TAB, tab)
        ctx.applicationContext.startActivity(intent)
    }

    /** Abre o app [name] (ou o Jarvis na aba [tab]). Devolve a frase para a resposta. */
    fun open(ctx: Context, name: String, tab: String?): String {
        val app = ctx.applicationContext
        val spoken = name.trim()
        if (spoken.isEmpty()) return "Faltou o nome do app."
        val n = clean(spoken)
        val apps = try { AutoApp.launchable(app) } catch (e: Exception) { emptyList() }
        // o próprio Jarvis, ou uma aba dele dita sozinha ("abre a Estrada") quando nenhum app tem esse nome
        val spokenTab = tabFor(spoken)
        if (n.contains("jarvis") || (spokenTab != null && apps.none { norm(it.first) == n })) {
            val t = tabFor(tab) ?: spokenTab?.takeIf { !n.contains("jarvis") || it != Abas.JARVIS }
            return try {
                jarvis(app, t)
                "Abri o Jarvis" + (t?.let { " na aba ${Abas.LABELS[it]}" } ?: "") + "."
            } catch (e: Exception) {
                "Não consegui abrir o Jarvis: ${e.javaClass.simpleName}."
            }
        }
        // "radar": o app que abre com o carro (escolhido em Configurações)
        val cfg = Config(app)
        val target: Pair<String, String>? = if (n.contains("radar") && cfg.autoApp.isNotBlank() && apps.none { norm(it.first).contains("radar") }) {
            (cfg.autoAppName.ifBlank { cfg.autoApp }) to cfg.autoApp
        } else {
            best(spoken, apps)
        }
        if (target == null) {
            val some = apps.map { it.first }.take(15).joinToString(", ")
            return "Não achei o app $spoken na multimídia." + if (some.isNotBlank()) " Os que tem: $some." else ""
        }
        val launch = app.packageManager.getLaunchIntentForPackage(target.second)
            ?: return "O ${target.first} está instalado, mas não abre por fora."
        return try {
            app.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "Abri o ${target.first}."
        } catch (e: Exception) {
            "Não consegui abrir o ${target.first}: ${e.javaClass.simpleName}."
        }
    }
}
