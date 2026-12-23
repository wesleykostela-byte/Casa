package com.wesley.carhome

import android.content.Context
import android.os.SystemClock
import java.text.Normalizer
import java.util.Locale

/**
 * Os protocolos por voz (v100, o Mark 100): uma frase liga um jeito de dirigir inteiro.
 * - "Jarvis, protocolo viagem" (ou "protocolo viagem para Cuiabá"): o Waze (com a rota, se disser o destino), o pop-up
 *   da Estrada por cima dele, a vista do mapa na aba Estrada, a música tocando e a conferência de saída: autonomia e
 *   pneus.
 * - "protocolo cidade": a janelinha pequena no lugar do pop-up, a vista do carro na aba Estrada, a música tocando e a
 *   bateria (quanto dá no elétrico).
 * - "protocolo casa": a rota para casa (v130: no navegador escolhido) e se dá para chegar sem abastecer; o portão pergunta na chegada, como sempre.
 * A frase com "protocolo" é resolvida aqui, sem esperar o Claude; outras formas ("ativa o modo viagem") vão pela
 * ferramenta protocolo do Claude. Nada do carro é acionado (janelas, ar, portão): só telas, rota e música.
 */
object Protocolo {
    enum class Tipo(val nome: String) { VIAGEM("viagem"), CIDADE("cidade"), CASA("casa") }

    class Pedido(val tipo: Tipo, val destino: String?)

    private fun norm(text: String): String = Normalizer.normalize(text.lowercase(Locale("pt", "BR")), Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .replace(Regex("[.,!?;:]"), " ")
        .replace(Regex("\\bj?arvis\\b"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private val FRASE = Regex(
        "^(?:(?:ok|ei|oi)\\s+)?(?:(?:ativa|ativar|ative|inicia|iniciar|inicie|liga|ligar|aciona|acionar|executa|executar|comeca|comecar)\\s+)?" +
            "(?:o\\s+)?protocolo\\s+(?:de\\s+|da\\s+|do\\s+)?(viagem|cidade|casa)(?:\\s+(?:para|pra|pro|ate|rumo\\s+a)\\s+(.+))?$",
    )

    /** O protocolo pedido na frase inteira; null = não é um pedido de protocolo. */
    fun parse(text: String): Pedido? {
        val m = FRASE.matchEntire(norm(text)) ?: return null
        val tipo = when (m.groupValues[1]) {
            "viagem" -> Tipo.VIAGEM
            "cidade" -> Tipo.CIDADE
            else -> Tipo.CASA
        }
        // o destino como foi falado (com acentos), pela mesma posição depois de "para/pra/até"
        val dest = m.groupValues[2].trim().takeIf { it.isNotEmpty() }?.let { original(text, it) }
        return Pedido(tipo, if (tipo == Tipo.VIAGEM) dest else null)
    }

    /** O destino como ele falou (com acentos e maiúsculas), achado no fim da frase original. */
    private fun original(text: String, normalized: String): String {
        val words = normalized.split(' ').size
        val orig = text.trim().trimEnd('.', '!', '?').split(Regex("\\s+"))
        return orig.takeLast(words).joinToString(" ").ifBlank { normalized }
    }

    /** Liga o protocolo e devolve a frase para falar. Roda fora da thread da tela (abre o Waze, lê o carro). */
    fun run(ctx: Context, tipo: Tipo, destino: String?): String {
        val app = ctx.applicationContext
        val cfg = Config(app)
        Registro.i("protocolo", "protocolo ${tipo.nome}" + (if (destino != null) " com destino" else ""))
        return when (tipo) {
            Tipo.VIAGEM -> {
                // v130: com destino, a rota no navegador escolhido; no do Jarvis ela já abre em tela cheia (sem o pop-up por cima)
                val route = if (!destino.isNullOrBlank()) Brain.doNavigate(destino, null, false) else AbrirApp.open(app, "Waze", null)
                cfg.estradaMapa = true
                if (Navegador.ativo) {
                    Musica.run(app, "tocar")
                    return "Protocolo viagem ativado. $route" + checkLine(app, tipo)
                }
                CarBubble.popup(app)
                Musica.run(app, "tocar")
                val opened = when {
                    route.startsWith("Navegação iniciada") -> "Waze com a rota pronta"
                    route.startsWith("Abri o Waze com a busca") -> "Waze com a busca do destino (falta tocar no resultado)"
                    route.startsWith("Abri o") -> "Waze aberto"
                    else -> null
                }
                val parts = listOfNotNull(opened, "pop-up da Estrada por cima", "vista do mapa", "música tocando")
                "Protocolo viagem ativado: ${CarState.joinPt(parts)}." + (if (opened == null) " $route" else "") + checkLine(app, tipo)
            }
            Tipo.CIDADE -> {
                cfg.estradaMapa = false
                CarBubble.shrink(app)
                Musica.run(app, "tocar")
                "Protocolo cidade ativado: janelinha pequena, vista do carro e música tocando." + checkLine(app, tipo)
            }
            Tipo.CASA -> {
                if (cfg.home() == null) return "Para o protocolo casa eu preciso da casa salva em Configurações."
                val route = Brain.doNavigate("casa", null, false)
                val ok = route.startsWith("Navegação para casa") || (route.startsWith("Rota para casa") && !Navegador.ativo)
                "Protocolo casa ativado: " + (if (ok) "rota para casa no Waze." else route.replaceFirstChar { it.lowercase() }) + checkLine(app, tipo) +
                    " Quando chegar, eu pergunto do portão."
            }
        }
    }

    /** A conferência de saída, numa ou duas frases (" Tanque com 80%..."); vazio sem a leitura do carro. */
    internal fun checkLine(app: Context, tipo: Tipo): String {
        val cfg = Config(app)
        if (!cfg.carEnabled) return ""
        val s = CarLink.full?.takeIf { it.hasData && SystemClock.elapsedRealtime() - it.gotAt < 10 * 60_000L } ?: return ""
        val real = try { Consumo.real(Viagem.current(app)) } catch (e: Exception) { null }
        return when (tipo) {
            Tipo.VIAGEM -> {
                val c = Autonomia.calc(app, s.fuel, s.evRange, real, withHome = false)
                val tank = s.fuel?.let { "tanque com $it%" }
                val bat = s.battery?.let { "bateria com ${it.toInt()}%" }
                val range = c.range?.let { ": uns ${CarState.num(it)} km de autonomia" } ?: ""
                val head = listOfNotNull(tank, bat).joinToString(" e ").replaceFirstChar { it.uppercase() }
                val tyres = tyresLine(s)
                (if (head.isNotBlank()) " $head$range." else "") + (tyres?.let { " $it" } ?: "")
            }
            Tipo.CIDADE -> {
                val bat = s.battery?.toInt() ?: return ""
                " Bateria com $bat%" + (s.evRange?.let { ", uns ${CarState.num(it)} km no elétrico." } ?: ".")
            }
            Tipo.CASA -> {
                val c = Autonomia.calc(app, s.fuel, s.evRange, real, withHome = true)
                Autonomia.spoken(c)?.let { " $it" } ?: ""
            }
        }
    }

    /** "Pneus em ordem." ou o aviso do carro (pressão baixa, vazamento); null = sem a leitura dos pneus. */
    internal fun tyresLine(s: CarState): String? {
        if (s.tyres.all { it == null } && s.tyreStates.all { it == null }) return null
        return CarWatch.tyreWarning(s) ?: "Pneus em ordem."
    }

    /** Pela ferramenta do Claude ("ativa o modo viagem"). */
    fun byVoice(ctx: Context, tipo: String, destino: String?): String {
        val t = Tipo.values().firstOrNull { it.nome == tipo.trim().lowercase() } ?: return "Não conheço o protocolo $tipo. Tenho viagem, cidade e casa."
        return run(ctx, t, destino?.takeIf { it.isNotBlank() })
    }
}
