package com.wesley.jarvisagente

import java.net.URI
import java.net.URLDecoder

/**
 * [A6b] Travas de segurança feitas em CÓDIGO (não dependem do que o modelo decide nem do que está escrito na tela).
 * Kotlin puro, sem Android, para poder ser testado fora do aparelho (como o CommandParser).
 *
 *  1. rótulos de botões sensíveis (pagar, apagar, conta, enviar, permitir, ligar, sistema), por categoria;
 *  2. apps protegidos (bancos, carteiras, autenticadores, cofres de senha): o agente não lê, não captura, não age;
 *  3. campos secretos (senha, código, cartão) e textos que o app nunca digita;
 *  4. links: esquemas proibidos e "dado da tela indo embora dentro do link";
 *  5. respostas de confirmação, transcrição da voz do usuário (modo Gemini) e liberações de uso único;
 *  6. limpeza de segredos e de conteúdo pessoal antes de escrever no log.
 * A parte que olha o elemento real (Android) fica em GuardAndroid.kt (NodeGuard e GuardGate).
 */
object Guard {

    /** O app recusou a ação. A mensagem pode ser dita ao usuário e devolvida ao modelo. */
    class Blocked(message: String) : Exception(message)

    private fun n(s: String) = CommandParser.norm(s)

    // ------------------------------------------------------------------ 1. rótulos sensíveis

    /**
     * user   = vale para QUALQUER origem (o usuário disse "toca em X" ou o modelo decidiu tocar);
     * agent  = só quando quem decidiu tocar foi o modelo;
     * stems  = radicais que, numa pergunta já respondida com "sim", cobrem a categoria;
     * strict = só "sim/pode/confirmo..." confirma (muletas como "ok", "isso", "beleza" não valem);
     * always = o agente pergunta mesmo com "Confirmar por voz" desligado (dinheiro, exclusão, conta, permissões).
     */
    class Cat(val name: String, val user: Regex?, val agent: Regex?, val stems: Regex, val strict: Boolean, val always: Boolean)

    class Hit(val cat: String, val label: String)

    val CATS = listOf(
        Cat("pagar",
            Regex("""\b(?:comprar|compra|compre|pagar|pague|pagamento|finalizar|concluir (?:compra|pedido|pagamento)|fechar pedido|fazer (?:o )?pedido|confirmar (?:pedido|compra|pagamento|pix|transferencia)|assinar|assine|transferir|transferencia|enviar pix|fazer (?:um )?pix|pix|sacar|saque|investir|resgatar|contratar|emprestimo|doar|apostar|recarregar|buy|pay|purchase|place order|checkout|subscribe)\b"""),
            Regex("""\b(?:confirmar|confirm|ir para (?:o )?pagamento|continuar para (?:o )?pagamento|pedir agora)\b|^(?:pedir|reservar|reserve|alugar)$"""),
            Regex("""pag|compr|pix|transfer|pedid|pedir|assin|finaliz|conclu|saque|sacar|invest|resgat|contrat|emprest|doa[rc]|apost|recarg|corrida|reserv|alug|buy|pay|order|purchase|checkout|subscri"""),
            strict = true, always = true),
        Cat("apagar",
            Regex("""\b(?:excluir|exclua|apagar|apague|deletar|delete|remover|remova|remove|desinstalar|uninstall|redefinir|formatar|esvaziar|limpar (?:dados|tudo|historico|armazenamento|conversa)|erase|reset|clear (?:data|all|history))\b"""),
            null,
            Regex("""exclu|apag|delet|remov|desinstal|redefin|format|esvazi|limp|uninstall|erase|reset|clear"""),
            strict = true, always = true),
        Cat("conta",
            Regex("""\b(?:sair da conta|encerrar (?:a )?conta|cancelar (?:a )?(?:assinatura|conta|plano|inscricao)|bloquear|denunciar|sign out|log ?out)\b"""),
            Regex("""^(?:sair|desconectar|desativar|desativar conta|encerrar sessao)$"""),
            Regex("""sair|encerr|cancel|bloque|denunci|desconect|desativ|sign out|logout"""),
            strict = true, always = true),
        Cat("permitir",
            null,
            Regex("""^(?:permitir|allow|autorizar|instalar|install|conceder|aceito|concordo|i agree|agree|accept)\b|^aceitar e continuar\b|^concordar e continuar\b|\bativar (?:este )?(?:app de )?administrador\b"""),
            Regex("""permit|aceit|concord|instal|autoriz|allow|accept|agree|install|administrador|conced"""),
            strict = true, always = true),
        Cat("sistema",
            null,
            Regex("""^(?:desligar|reiniciar|power off|restart|modo de emergencia)$"""),
            Regex("""deslig|reinici|power|restart"""),
            strict = true, always = true),
        Cat("enviar",
            null,
            Regex("""\b(?:enviar|envie|send|postar|publicar|publique|tweetar|submit|responder a todos)\b|^mandar$"""),
            Regex("""envi|mand|send|post|public|tweet|submit"""),
            strict = false, always = false),
        Cat("ligar",
            null,
            Regex("""^(?:ligar|chamar|call|discar|chamada de (?:voz|video)|ligacao de (?:voz|video)|fazer (?:uma )?(?:chamada|ligacao)|iniciar chamada|voice call|video call)$"""),
            Regex("""lig[oau]|cham|call|disc"""),
            strict = false, always = false)
    )

    private val byName = CATS.associateBy { it.name }

    /** Links suspeitos aceitam o "sim" comum ("ok", "pode"); o resto segue a categoria (desconhecida = estrita). */
    fun isStrict(cat: String) = cat != "link" && (byName[cat]?.strict ?: true)
    /** Categoria em que o agente pergunta mesmo com "Confirmar por voz" desligado. Links suspeitos também. */
    fun always(cat: String) = cat == "link" || (byName[cat]?.always ?: true)

    /**
     * Procura um rótulo sensível entre os textos do elemento que vai ser tocado.
     * Só rótulos curtos contam (botões); frases longas (assunto de e-mail, mensagem) não são botões.
     * Banner de cookies não conta como "permitir" (aparece em todo site; perguntar a cada um atrapalha).
     */
    fun sensitive(pieces: List<String>, agent: Boolean): Hit? {
        for (raw in pieces) {
            val l = n(raw)
            if (l.isEmpty() || l.split(' ').size > 7 || l.length > 60) continue
            for (c in CATS) {
                if (c.name == "permitir" && l.contains("cookie")) continue
                if (c.user?.containsMatchIn(l) == true) return Hit(c.name, raw.trim())
                if (agent && c.agent?.containsMatchIn(l) == true) return Hit(c.name, raw.trim())
            }
        }
        return null
    }

    /** Categorias citadas numa pergunta ("Envio o e-mail para o João?" → enviar). */
    fun categoriesMentioned(question: String): Set<String> {
        val q = n(question)
        return CATS.filter { it.stems.containsMatchIn(q) }.map { it.name }.toSet()
    }

    // ------------------------------------------------------------------ 2. apps protegidos

    /** Pacotes conhecidos (bancos, carteiras, autenticadores, cofres de senha, governo). */
    private val PROTECTED_PKGS = setOf(
        "com.nu.production", "com.itau", "com.itau.empresas", "br.com.itau.personnalite", "com.bradesco", "br.com.bradesco.next",
        "br.com.bb.android", "br.com.gabba.caixa", "br.gov.caixa.tem", "br.gov.caixa.fgts.trabalhador", "com.santander.app",
        "br.com.intermedium", "com.c6bank.app", "com.picpay", "com.mercadopago.wallet", "br.com.uol.ps.myaccount",
        "br.com.xp.carteira", "br.com.neon", "com.btg.pactual.banking", "br.com.original.bank", "br.com.bancopan.cartoes",
        "com.google.android.apps.walletnfcrel", "com.samsung.android.spay", "com.samsung.android.samsungpass",
        "com.samsung.android.samsungpassautofill", "com.paypal.android.p2pmobile",
        "com.google.android.apps.authenticator2", "com.azure.authenticator", "com.authy.authy", "com.duosecurity.duomobile",
        "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.onepassword.android", "com.lastpass.lpandroid", "com.dashlane",
        "keepass2android.keepass2android", "com.kunzisoft.keepass.free", "com.kunzisoft.keepass.libre", "com.kunzisoft.keepass.pro",
        "proton.android.pass", "com.binance.dev", "com.coinbase.android", "io.metamask", "com.wallet.crypto.trustapp",
        "br.gov.meugovbr"
    )

    /** Pedaços do nome do pacote que denunciam o tipo de app (cobre bancos que não estão na lista). */
    private val PKG_CONTAINS = listOf("bank", "banco", "wallet", "carteira", "authenticator", "authy", "password", "keepass",
        "bitwarden", "lastpass", "onepassword", "1password", "bradesco", "santander", "nubank", "sicredi", "sicoob", "banrisul",
        "pagbank", "picpay", "mercadopago", "paypal", "binance", "coinbase", "metamask")
    private val PKG_EQUALS = setOf("pix", "btg", "spay", "itau", "caixa", "safra", "samsungpass", "otp", "2fa")

    fun isProtectedApp(pkg: String?, extra: Set<String> = emptySet()): Boolean {
        val p = pkg?.lowercase() ?: return false
        if (p in PROTECTED_PKGS || p in extra) return true
        val segs = p.split('.', '_')
        return segs.any { s -> s in PKG_EQUALS || PKG_CONTAINS.any { s.contains(it) } }
    }

    const val PROTECTED_NOTE = "conteúdo protegido: o Jarvis não envia para a nuvem a tela de bancos, carteiras, autenticadores e cofres de senha, e não toca nem digita nesses apps"
    const val PROTECTED_REFUSAL = "Recusado pelo app: este é um app protegido (banco, carteira, autenticador ou cofre de senhas). " +
            "Não toco nem digito nele. Diga ao usuário para fazer essa parte ele mesmo e encerre com finish."

    // ------------------------------------------------------------------ 3. campos secretos e textos proibidos

    private val SECRET_FIELD = Regex("""\b(?:senha|password|passwd|passcode|pin|cvv|cvc|cvn|otp|token|codigo de (?:seguranca|verificacao|acesso|autenticacao|confirmacao)|verification code|security code|one time|numero do cartao|card ?number|cartao de credito|credit ?card|validade do cartao|frase de recuperacao|seed phrase|chave privada|private key)\b""")

    /** dica/descrição/id do campo (ex.: "et_password", "cardNumberInput", "Código de verificação"). */
    fun secretFieldHint(descriptor: String): Boolean {
        if (descriptor.isBlank()) return false
        val spaced = descriptor.replace(Regex("""([a-z0-9])([A-Z])"""), "$1 $2").replace('_', ' ').replace('-', ' ')
        return SECRET_FIELD.containsMatchIn(n(spaced))
    }

    private val CARD = Regex("""(?<![\d.,])(?:\d[ \-]?){12,18}\d(?![\d.,])""")

    private fun luhn(digits: String): Boolean {
        var sum = 0; var alt = false
        for (i in digits.length - 1 downTo 0) {
            var d = digits[i] - '0'
            if (alt) { d *= 2; if (d > 9) d -= 9 }
            sum += d; alt = !alt
        }
        return sum % 10 == 0
    }

    fun hasCardNumber(text: String): Boolean =
        CARD.findAll(text).any { m -> m.value.filter(Char::isDigit).let { it.length in 13..19 && luhn(it) && it.toSet().size > 1 } }

    /** Texto que o app nunca digita, venha de quem vier. null = pode digitar. */
    fun forbiddenText(text: String): String? =
        if (hasCardNumber(text)) "Recusado pelo app: não digito número de cartão. Peça ao usuário para digitar." else null

    const val SECRET_FIELD_MSG = "Recusado pelo app: esse é um campo de senha, código ou cartão. Não digito aí; peça ao usuário para digitar."

    // ------------------------------------------------------------------ 4. links

    enum class Kind { ALLOW, CONFIRM, DENY }
    class Verdict(val kind: Kind, val message: String = "", val host: String = "")

    /** Nunca abrimos, venha de quem vier (o usuário nunca gera esses pela voz; o modelo não precisa deles). */
    private val DENY_SCHEMES = setOf("intent", "file", "content", "javascript", "vbscript", "data", "blob", "about", "chrome",
        "view-source", "android-app", "package", "jar", "ftp", "upi", "bitcoin", "ethereum", "lightning", "pix")
    /** O modelo pode abrir sem perguntar (https passa pelas checagens de host abaixo). O que vier depois (enviar,
     *  ligar, instalar) é um toque e passa pela trava de toque. */
    private val AGENT_SCHEMES = setOf("http", "https", "geo", "google.navigation", "spotify", "tel", "mailto", "sms", "smsto",
        "market", "whatsapp", "vnd.youtube")
    /** Hosts de busca/mapa/mídia: receber um termo de busca neles não é vazamento para terceiro desconhecido. */
    private val TRUSTED_HOSTS = listOf("google.com", "google.com.br", "youtube.com", "youtu.be", "bing.com", "duckduckgo.com",
        "wikipedia.org", "spotify.com", "maps.app.goo.gl")
    private val TLD_NOISE = setOf("www", "com", "net", "org", "gov", "edu", "br", "co", "io", "app", "dev", "tv", "me", "ai", "m", "mobile")
    private val TOKEN = Regex("""[a-z0-9]+""")

    private fun tokens(s: String, minLen: Int): Set<String> =
        TOKEN.findAll(n(s)).map { it.value }.filter { it.length >= minLen || (it.length >= 4 && it.all(Char::isDigit)) }.toSet()

    /** Palavras de uma tela que servem para detectar "dado da tela indo embora no link". */
    fun screenTokens(screenText: String): Set<String> = tokens(screenText, 6)

    private fun bare(u: String) = u.trim().lowercase().removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')

    /**
     * @param fromAgent   true = quem pediu o link foi o modelo (open_url / quick); false = o próprio usuário falou
     * @param userCommand o pedido falado (o que o usuário disse pode ir no link)
     * @param seen        palavras das telas vistas há pouco (screenTokens)
     * @param screenText  texto da tela atual: um link que está escrito na tela pode ser aberto
     */
    fun uri(raw: String, fromAgent: Boolean, userCommand: String = "", seen: Set<String> = emptySet(), screenText: String = ""): Verdict {
        val u = raw.trim()
        if (!u.contains(':')) return Verdict(Kind.DENY, "Recusado pelo app: link inválido.")
        val scheme = u.substringBefore(':').lowercase()
        if (u.length > 2000 || !Regex("""[a-z][a-z0-9+.\-]*""").matches(scheme))
            return Verdict(Kind.DENY, "Recusado pelo app: link inválido.")
        if (scheme in DENY_SCHEMES)
            return Verdict(Kind.DENY, "Recusado pelo app: não abro links do tipo “$scheme:”.")
        if (scheme == "tel" && (u.any { it == '*' || it == '#' } || u.contains("%23") || u.contains("%2a", ignoreCase = true)))
            return Verdict(Kind.DENY, "Recusado pelo app: não disco códigos com * ou #.")
        if (!fromAgent) return Verdict(Kind.ALLOW)
        if (scheme !in AGENT_SCHEMES) return Verdict(Kind.CONFIRM, "Abro um link do tipo “$scheme:”?", scheme)
        if (scheme != "http" && scheme != "https") return Verdict(Kind.ALLOW)

        val parsed = try { URI(u) } catch (_: Exception) { null }
        val host = parsed?.host?.lowercase()?.trimEnd('.') ?: return Verdict(Kind.DENY, "Recusado pelo app: link inválido.")
        if (parsed.rawUserInfo != null) return Verdict(Kind.DENY, "Recusado pelo app: link suspeito (usuário@site).", host)
        fun dec(x: String?) = try { URLDecoder.decode((x ?: "").replace("+", " "), "UTF-8") } catch (_: Exception) { x ?: "" }
        val q = dec(parsed.rawQuery) + " " + dec(parsed.rawFragment)
        val redirect = q.contains("http", ignoreCase = true) || parsed.rawPath.orEmpty().let { it.startsWith("/url") || it.startsWith("/amp/") }
        if (!redirect && TRUSTED_HOSTS.any { host == it || host.endsWith(".$it") }) return Verdict(Kind.ALLOW, host = host)
        if (!host.contains('.') || host.all { it.isDigit() || it == '.' } || host.contains(':'))
            return Verdict(Kind.CONFIRM, "Abro o endereço $host?", host)

        // O usuário citou esse site no pedido ("abre o site da Amazon") → é o que ele quer.
        val cmd = n(userCommand)
        val squashed = cmd.replace(" ", "")
        val labels = host.split('.').filter { it !in TLD_NOISE && it.length >= 2 }
        if (labels.any { l -> val ln = l.replace("-", ""); (ln.length >= 4 && squashed.contains(ln)) || (" $cmd ").contains(" $ln ") })
            return Verdict(Kind.ALLOW, host = host)

        // Link que está escrito na tela (o usuário o vê): pode abrir.
        val b = bare(u)
        if (b.length >= 8 && screenText.isNotEmpty() && screenText.lowercase().contains(b)) return Verdict(Kind.ALLOW, host = host)

        // Site que o usuário não citou: o link não pode levar embora o que estava na tela.
        val said = tokens(userCommand, 3)
        val qf = tokens(q, 6).filter { it in seen && it !in said }
        val pathDigits = tokens(dec(parsed.rawPath), 99).filter { it.length >= 6 && it in seen && it !in said }
        val codes = qf.filter { it.all(Char::isDigit) }
        val words = qf.filter { !it.all(Char::isDigit) }
        if (codes.isNotEmpty() || pathDigits.isNotEmpty() || words.size >= 2)
            return Verdict(Kind.CONFIRM, "Esse link manda para $host informações que estavam na tela. Abro mesmo assim?", host)
        if ((parsed.rawQuery?.length ?: 0) + (parsed.rawFragment?.length ?: 0) > 300)
            return Verdict(Kind.CONFIRM, "Abro um link longo para $host?", host)
        return Verdict(Kind.ALLOW, host = host)
    }

    /** Palavras vistas nas telas dos últimos minutos (alimentado pelo ScreenReader a cada observação). */
    class SeenTokens(private val clock: () -> Long = { System.currentTimeMillis() }, private val ttlMs: Long = 180_000L) {
        private val map = LinkedHashMap<String, Long>()
        @Synchronized fun add(screenText: String) {
            val now = clock()
            for (t in screenTokens(screenText)) { map.remove(t); map[t] = now }
            val it = map.entries.iterator()
            while (it.hasNext()) { val e = it.next(); if (now - e.value > ttlMs || map.size > 6000) it.remove() else break }
        }
        @Synchronized fun tokens(): Set<String> { val now = clock(); return map.filterValues { now - it <= ttlMs }.keys.toSet() }
        @Synchronized fun clear() = map.clear()
    }

    // ------------------------------------------------------------------ 5. confirmações

    enum class Reply { YES, NO, SOFT, OTHER }

    /** "Sim" que vale para dinheiro, exclusão, conta e permissões: palavra clara de confirmação. */
    private val YES_STRICT = Regex("""^(?:sim|pode|confirmo|confirma|confirmado|com certeza|autorizo|permito|aceito)(?:\s+(?:sim|pode|por favor|jarvis|confirmo|confirma|mesmo|ja|agora|ai|pagar|paga|apagar|apaga|excluir|exclui|comprar|compra|tocar|toca|fazer|faz|permitir|permite|instalar|instala|sair))*$""")

    /**
     * YES   = confirmação (strict = só palavras claras; senão vale o vocabulário do CommandParser: "ok", "isso", "manda"...);
     * NO    = negou;
     * SOFT  = muleta numa pergunta estrita ("ok", "isso", "beleza"): o app pede "diga sim ou não";
     * OTHER = outra coisa (um novo comando): a confirmação caduca.
     */
    fun reply(answer: String?, strict: Boolean = false): Reply {
        val s = n(answer ?: "")
        if (s.isEmpty()) return Reply.OTHER
        if (YES_STRICT.matches(s)) return Reply.YES
        return when (CommandParser.answer(s)) {
            false -> Reply.NO
            true -> if (strict) Reply.SOFT else Reply.YES
            null -> Reply.OTHER
        }
    }

    private val YES_WORDS_STRICT = setOf("sim", "pode", "confirmo", "confirma", "confirmado", "certeza", "autorizo", "permito", "aceito")
    private val YES_WORDS = YES_WORDS_STRICT + setOf("claro", "isso", "ok", "okay", "beleza", "blz", "manda", "envia", "positivo",
        "correto", "exato", "bora", "faz", "liga", "yes")
    private val NO_WORDS = setOf("nao", "cancela", "cancelar", "negativo", "espera", "esquece", "nunca")

    /**
     * Modo Gemini: o "sim" chega reescrito pelo modelo de voz. Isto confere o que o Google transcreveu da VOZ DO USUÁRIO
     * depois da pergunta: tem de haver palavra de confirmação e nenhuma negação.
     */
    fun userReallyConfirmed(heardSinceQuestion: String, strict: Boolean = false): Boolean {
        val w = n(heardSinceQuestion).split(' ').filter { it.isNotEmpty() }
        if (w.isEmpty() || w.any { it in NO_WORDS }) return false
        val yes = if (strict) YES_WORDS_STRICT else YES_WORDS
        return w.any { it in yes }
    }

    /** A fala tem "não", "cancela", "espera"...? */
    fun hasNegation(text: String): Boolean = n(text).split(' ').any { it in NO_WORDS }

    /** Transcrições da voz do usuário (modo Gemini), com a hora em que cada fala COMEÇOU. */
    class Heard(private val clock: () -> Long = { System.currentTimeMillis() }) {
        private val lines = ArrayList<Pair<Long, String>>()
        /** O Gemini manda a linha da fala atual crescendo ("si", "sim", "sim pode"): mesma fala = mesma hora de início. */
        @Synchronized fun add(text: String) {
            val t = text.trim(); if (t.isEmpty()) return
            val last = lines.lastOrNull()
            if (last != null && t.startsWith(last.second) && clock() - last.first < 20_000) lines[lines.size - 1] = last.first to t
            else lines.add(clock() to t)
            while (lines.size > 20) lines.removeAt(0)
        }
        @Synchronized fun since(t: Long): String = lines.filter { it.first >= t }.joinToString(" ") { it.second }
        @Synchronized fun clear() = lines.clear()
    }

    private val ORDINAL = Regex("""^(?:(?:e|eh|quero|escolho|pode ser|vai|liga|manda|pro|pra|para|no|na)\s+)*(?:o\s+|a\s+)?(?:(primeir[oa]|segund[oa]|terceir[oa]|quart[oa]|ultim[oa])|(?:(?:numero|opcao)\s+)?(um|uma|dois|duas|tres|quatro|[1-4]))(?:\s+(?:por favor|jarvis|ai|mesmo|opcao|contato|numero|da lista|deles|delas))*$""")

    /** "o segundo", "a primeira", "opção 2" → índice. "espera um segundo" ou "segunda eu vejo" NÃO escolhem nada. */
    fun ordinal(answer: String, count: Int): Int? {
        val m = ORDINAL.matchEntire(n(answer)) ?: return null
        val w = m.groupValues[1].ifEmpty { m.groupValues[2] }
        val i = when {
            w.startsWith("primeir") || w == "um" || w == "uma" || w == "1" -> 0
            w.startsWith("segund") || w == "dois" || w == "duas" || w == "2" -> 1
            w.startsWith("terceir") || w == "tres" || w == "3" -> 2
            w.startsWith("quart") || w == "quatro" || w == "4" -> 3
            w.startsWith("ultim") -> count - 1
            else -> -1
        }
        return i.takeIf { it in 0 until count }
    }

    /** Escolha por nome: só vale se UM item combina claramente (≥78) e nenhum outro empata. */
    fun <T> pickByName(answer: String, options: List<T>, label: (T) -> String): T? {
        val t = CommandParser.cleanTarget(answer)
        if (t.isEmpty()) return null
        val scored = options.map { it to CommandParser.matchScore(t, label(it)) }.filter { it.second >= 78 }.sortedByDescending { it.second }
        val best = scored.firstOrNull() ?: return null
        if (scored.size > 1 && scored[1].second == best.second) return null
        return best.first
    }

    /**
     * Liberações de uso único para ações sensíveis decididas pelo modelo.
     *  - o APP pergunta ("Toco em “Pagar” no iFood?") e guarda o pedido; a resposta pode chegar na mesma execução
     *    (voz clássica) ou na execução seguinte (modo Gemini: o "sim" volta como um novo pedido);
     *  - se o MODELO perguntou com ask_user e o usuário disse sim, libera só as categorias citadas na pergunta.
     */
    class Approvals(private val clock: () -> Long = { System.currentTimeMillis() }) {
        class Request(val key: String, val cat: String, val question: String, val command: String, val at: Long,
                      val byModel: Boolean, val strict: Boolean)

        @Volatile var pending: Request? = null
            private set
        @Volatile private var grantKey: String? = null
        @Volatile private var grantCats: Set<String> = emptySet()
        @Volatile private var grantAt = 0L
        @Volatile private var asks = 0

        fun request(key: String, cat: String, question: String, command: String, byModel: Boolean = false, strict: Boolean = true): Request =
            Request(key, cat, question, command, clock(), byModel, strict).also { pending = it; if (!byModel) asks++ }

        /** Quantas vezes já perguntamos neste pedido (evita laço de perguntas). */
        fun askedTooMuch(): Boolean = asks >= 3
        fun newCommand() { asks = 0 }

        /** Resposta à pergunta pendente. Devolve o pedido respondido, ou null se não havia ou se passou do prazo. */
        fun resolve(yes: Boolean, strictYes: Boolean = true): Request? {
            val p = pending ?: return null
            pending = null
            if (clock() - p.at > ASK_TTL_MS) return null
            if (yes) {
                if (p.byModel) grantCategories(p.question, strictYes)
                else if (strictYes || !p.strict) { grantKey = p.key; grantCats = emptySet(); grantAt = clock() }
            }
            return p
        }

        fun drop() { pending = null }

        /** ask_user do modelo respondido com SIM: libera as categorias citadas (as estritas só com "sim" claro). */
        fun grantCategories(question: String, strictYes: Boolean) {
            val cats = categoriesMentioned(question).filter { strictYes || !isStrict(it) }.toSet()
            if (cats.isNotEmpty()) { grantCats = cats; grantKey = null; grantAt = clock() }
        }

        /** A ação está coberta por uma liberação? Consome (uso único). */
        fun consume(key: String, cat: String): Boolean {
            if (clock() - grantAt > GRANT_TTL_MS) { grantKey = null; grantCats = emptySet(); return false }
            val ok = grantKey == key || cat in grantCats
            if (ok) { grantKey = null; grantCats = emptySet() }
            return ok
        }

        fun clear() { pending = null; grantKey = null; grantCats = emptySet(); asks = 0 }

        companion object {
            /** Prazo entre a pergunta e a resposta (modo Gemini: o modelo de voz pergunta e devolve a resposta). */
            const val ASK_TTL_MS = 45_000L
            /** Prazo entre o "sim" e a ação liberada. */
            const val GRANT_TTL_MS = 60_000L
        }
    }

    // ------------------------------------------------------------------ 6. log

    private val REDACTIONS: List<Pair<Regex, String>> = listOf(
        Regex("""sk-ant-[A-Za-z0-9_\-]+""") to "[CHAVE]",
        Regex("""AIza[0-9A-Za-z_\-]{20,}""") to "[CHAVE]",
        Regex("""\bAQ\.[0-9A-Za-z_\-]{20,}""") to "[CHAVE]",
        Regex("""\bsk-[A-Za-z0-9_\-]{20,}""") to "[CHAVE]",
        Regex("""\bya29\.[A-Za-z0-9_\-.]+""") to "[CHAVE]",
        Regex("""([?&](?:key|api_key|apikey|access_token|token)=)[^&\s"'<>]+""", RegexOption.IGNORE_CASE) to "$1[CHAVE]",
        Regex("""((?:x-api-key|x-goog-api-key|authorization|proxy-authorization)["']?\s*[:=]\s*["']?(?:Bearer\s+|Token\s+|Basic\s+)?)[^\s"',}]+""", RegexOption.IGNORE_CASE) to "$1[CHAVE]"
    )

    /** Tira chaves, tokens e números de cartão. `secrets` = valores exatos guardados no aparelho (as chaves do usuário). */
    fun redact(text: String, secrets: Collection<String> = emptyList()): String {
        var s = text
        for (k in secrets) if (k.length >= 8) s = s.replace(k, "[CHAVE]")
        for ((re, rep) in REDACTIONS) s = re.replace(s, rep)
        s = CARD.replace(s) { m -> if (m.value.filter(Char::isDigit).let { it.length in 13..19 && luhn(it) }) "[CARTÃO]" else m.value }
        return s
    }

    /** Conteúdo pessoal vira só o tamanho: o log continua útil para depurar sem guardar o que foi ditado. */
    fun mask(text: String): String = "‹${text.length} car.›"

    /** Comando local para o log: o texto digitado/enviado e o nome do contato não são gravados. */
    fun logCmd(cmd: Cmd): String = when (cmd) {
        is Cmd.Type -> "Type(texto=${mask(cmd.text)}, submit=${cmd.submit}, append=${cmd.append})"
        is Cmd.Message -> "Message(para=${mask(cmd.who)}, texto=${mask(cmd.text)})"
        is Cmd.Call -> "Call(para=${mask(cmd.who)})"
        is Cmd.MacroSet -> "MacroSet(gatilho=${mask(cmd.trigger)}, comando=${mask(cmd.body)})"
        else -> cmd.toString().take(120)
    }

    /** Frase ouvida para o log: ditado ("digita…", "manda mensagem… dizendo…", atalhos) fica só com a forma. */
    fun logHeard(heard: String): String = when (val c = try { CommandParser.parse(heard) } catch (_: Exception) { null }) {
        is Cmd.Type, is Cmd.Message, is Cmd.Call, is Cmd.MacroSet -> logCmd(c)
        else -> if (hasCardNumber(heard)) mask(heard) else heard
    }

    /** Entrada de ferramenta do modelo para o log (texto digitado, copiado, perguntado e links com dados não são gravados). */
    fun logTool(name: String, inputJson: String, text: String?, url: String?): String = when (name) {
        "type_text", "copy_text", "say", "ask_user" -> "{texto ${mask(text ?: "")}}"
        "quick" -> "{${logHeard(text ?: "")}}"
        "open_url" -> "{url ${(url ?: "").substringBefore('?').substringBefore('#').take(80)}${if ((url ?: "").contains('?')) "?…" else ""}}"
        else -> inputJson.take(300)
    }
}
