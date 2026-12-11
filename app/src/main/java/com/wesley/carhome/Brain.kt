package com.wesley.carhome

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * O "cérebro" do app, compartilhado pela tela principal e pela janelinha de voz:
 * configurações, portão, luzes, rota, Jarvis e a conversa com o Claude.
 * As funções "do..." e `answer` bloqueiam: chame fora da thread da tela.
 */
object Brain {
    private lateinit var ctx: Context
    lateinit var cfg: Config
        private set
    var tuya: TuyaClient? = null
        private set
    var claude: ClaudeClient? = null
        private set
    var lights: List<Light> = emptyList()
        private set

    /** true quando o pedido veio da janelinha por cima de outro app (não voltar para a tela do app). */
    @Volatile var overlayMode = false

    /** `text` é o que é falado; `screen` é o que aparece na tela (pode ter lista, uma opção por linha). */
    class Answer(val text: String, val leftApp: Boolean, val screen: String = text)

    /** Separa a resposta do modelo em FALA (curta, para ouvir) e TELA (detalhes, para ler). */
    fun splitAnswer(raw: String, leftApp: Boolean): Answer {
        val m = Regex("(?is)FALA:\\s*(.*?)\\s*TELA:\\s*(.*)").find(raw)
        if (m != null) {
            val fala = m.groupValues[1].trim()
            val tela = m.groupValues[2].trim()
            if (fala.isNotEmpty()) return Answer(fala, leftApp, tela.ifEmpty { fala })
        }
        val clean = raw.replace(Regex("(?i)^\\s*FALA:\\s*"), "").trim()
        return Answer(clean, leftApp, clean)
    }

    @Synchronized
    fun reload(context: Context) {
        ctx = context.applicationContext
        cfg = Config(ctx)
        lights = cfg.lights()
        tuya = if (cfg.tuyaClientId.isNotBlank() && cfg.tuyaSecret.isNotBlank())
            TuyaClient(cfg.tuyaBaseUrl, cfg.tuyaClientId, cfg.tuyaSecret) else null
        val key = cfg.anthropicKey
        claude = if (key.isBlank()) null
        else claude?.takeIf { it.sameConfig(key, cfg.model) } ?: ClaudeClient(key, cfg.model)
    }

    fun statusLine(): String = when {
        tuya == null && claude == null -> "Toque em Configurações para colocar as chaves."
        claude == null -> "Chave da API do Claude não configurada."
        tuya == null && cfg.gateApp.isBlank() -> "Pronto. (Portão e luzes ainda não configurados.)"
        else -> "Pronto."
    }

    /** Entende uma fala e devolve a resposta a ser dita. */
    fun answer(text: String, onText: ((String) -> Unit)? = null): Answer {
        // "Jarvis, ..." vai direto para o WhatsApp, sem passar pelo Claude
        val jarvis = JARVIS_PREFIX.find(text)
        if (jarvis != null) {
            val message = text.substring(jarvis.range.last + 1).trim()
            val result = try { doSendJarvis(message) } catch (e: Exception) { "Erro: ${e.message}" }
            return Answer(result, true)
        }
        val c = claude ?: return Answer("Configure a chave da API do Claude em Configurações.", false)
        val here = try { CarLocation.get(ctx) } catch (e: Throwable) { null }
        c.city = here?.city
        c.region = here?.region
        var leftApp = false
        val reply = try {
            c.chat(text, buildTools(), systemPrompt(here), cfg.webSearch, onText) { name, args ->
                if (name == "navegar" || name == "escolher_no_mapa" || name == "enviar_ao_jarvis") leftApp = true
                execTool(name, args)
            }
        } catch (e: Exception) {
            "Desculpe, deu um erro: ${e.message}"
        }
        return splitAnswer(reply, leftApp)
    }

    // ---------- ações ----------

    fun doOpenGate(): String = doGate(close = false)

    /**
     * Aciona o portão. `close = true` usa o botão de fechar do app do portão, se configurado;
     * sem ele (ou pela Tuya), o mesmo comando abre e fecha.
     */
    fun doGate(close: Boolean): String {
        // 1ª opção: apertar o botão no app do portão que já está instalado na central
        val app = cfg.gateApp
        if (app.isNotBlank()) {
            val button = if (close && cfg.gateCloseButton.isNotBlank()) cfg.gateCloseButton else cfg.gateButton
            if (button.isBlank()) return "Falta configurar o texto do botão do app do portão."
            WhatsAppSender.returnToApp = !overlayMode
            val r = WhatsAppSender.clickInApp(ctx, app, button, cfg.gateConfirm)
            return if (r == "ok") (if (close) "Fechando o portão." else "Abrindo o portão.") else r
        }
        // 2ª opção: pela nuvem da Tuya (módulo do portão no Smart Life, ou um relé Wi-Fi)
        val t = tuya ?: return "O portão não está configurado: escolha o app do portão ou a Tuya em Configurações."
        val id = cfg.gateDeviceId
        if (id.isBlank()) return "O ID do portão não está configurado."
        try {
            // Comandos e estado: primeiro no modo padrão da Tuya; se vier vazio (módulo de fabricante,
            // como o da Garen), lê os DPs direto pela API nova e manda por ela.
            val std = try { t.functions(id) } catch (e: Exception) { emptyList() }
            val byDp = std.isEmpty()
            val props = if (byDp) (try { t.model(id) } catch (e: Exception) { emptyList() }) else emptyList()
            val funcs = if (!byDp) std
                else props.filter { it.access.contains("w") }.map { TuyaClient.Function(it.code, it.type, it.values) }
            val status: Map<String, Any?> = try { if (byDp) t.shadow(id) else t.status(id) } catch (e: Exception) { emptyMap() }
            val send: (String, Any) -> Unit = { c, v -> if (byDp) t.issue(id, c, v) else t.sendCommand(id, c, v) }

            // Se o módulo tem sensor de portão aberto/fechado, não aciona à toa
            // (o mesmo pulso abre e fecha: acionar "abrir" com o portão aberto fecharia).
            val sensor = status.entries.firstOrNull { (k, v) -> v is Boolean && k.lowercase() in SENSOR_CODES }
            if (sensor != null) {
                val isOpen = sensor.value as Boolean
                if (close && !isOpen) return "O portão já está fechado."
                if (!close && isOpen) return "O portão já está aberto."
            }
            // Módulo com comando próprio de abrir/fechar (ex.: "control" = open/close): usa ele.
            val control = funcs.firstOrNull {
                it.type.equals("Enum", true) && it.values.contains("\"open\"") && it.values.contains("\"close\"")
            }
            if (control != null) {
                send(control.code, if (close) "close" else "open")
                return if (close) "Fechando o portão." else "Abrindo o portão."
            }
            val isBool = { f: TuyaClient.Function -> f.type.equals("Boolean", true) || f.type.equals("bool", true) }
            val bools = funcs.filter(isBool)
            val code = when {
                bools.any { it.code == cfg.gateCode } || funcs.isEmpty() -> cfg.gateCode
                else -> bools.firstOrNull { it.code.startsWith("switch") }?.code ?: bools.firstOrNull()?.code ?: cfg.gateCode
            }
            // Módulo de portão de garagem (tem sensor, ou é da categoria de portão): ligado abre, desligado fecha.
            // Relé comum: um pulso (liga e desliga), como apertar o botão do controle.
            val category = try { t.details(id).category } catch (e: Exception) { "" }
            val garage = sensor != null || category == "ckmkzq" || props.any { it.code.lowercase() in SENSOR_CODES }
            if (garage) {
                send(code, !close)
            } else {
                send(code, true)
                Thread.sleep(1000)
                send(code, false)
            }
            return if (close) "Fechando o portão." else "Abrindo o portão."
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("permission", true) || msg.contains("1106")) {
                return "A Tuya não deu permissão para comandar o portão. Na plataforma da Tuya, mude a permissão do portão para controle."
            }
            throw e
        }
    }

    private val SENSOR_CODES = listOf("doorcontact_state", "door_state", "contact_state", "door_contact_state")

    fun doSetLight(light: Light, on: Boolean): String {
        val t = tuya ?: return "Tuya não configurada."
        t.sendCommand(light.deviceId, light.code, on)
        return "${light.name} ${if (on) "ligada" else "desligada"}."
    }

    fun doToggleLight(light: Light): String {
        val t = tuya ?: return "Tuya não configurada."
        val current = t.getSwitch(light.deviceId, light.code)
        return doSetLight(light, !current)
    }

    fun doAllLights(on: Boolean): String {
        if (lights.isEmpty()) return "Nenhuma luz cadastrada."
        return lights.joinToString(" ") {
            try { doSetLight(it, on) } catch (e: Exception) { "${it.name}: erro (${e.message})." }
        }
    }

    /**
     * Abre o Waze ou o Maps já com o destino.
     * No Waze, um lugar com nome ou endereço é convertido em coordenadas, para a navegação
     * começar sem toque na tela. Pedidos genéricos ("posto mais próximo") vão pela busca do Waze.
     */
    fun doNavigate(destination: String, app: String?, nearby: Boolean): String {
        if (destination.isBlank()) return "Faltou o destino."
        val first = if ((app ?: cfg.navApp).lowercase().contains("maps")) "maps" else "waze"
        val order = if (first == "waze") listOf("waze", "maps") else listOf("maps", "waze")
        for (which in order) {
            val message: String
            val intent: Intent
            if (which == "waze") {
                val place = if (nearby) null else Geo.lookup(destination)
                val uri = if (place != null) {
                    message = "Navegação iniciada no Waze para ${place.name}."
                    "waze://?ll=${place.lat},${place.lon}&navigate=yes"
                } else {
                    message = "Abri o Waze com a busca por $destination. Falta tocar no resultado para confirmar."
                    "waze://?q=" + Uri.encode(destination) + "&navigate=yes"
                }
                intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage("com.waze")
            } else {
                message = "Rota para $destination aberta no Google Maps."
                intent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(destination)))
                    .setPackage("com.google.android.apps.maps")
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(intent)
                return message
            } catch (e: ActivityNotFoundException) {
                // tenta o outro app
            }
        }
        return "Nem o Waze nem o Google Maps estão instalados na multimídia."
    }

    /** Manda a mensagem para o Jarvis pelo WhatsApp da multimídia. */
    fun doSendJarvis(message: String): String {
        WhatsAppSender.returnToApp = !overlayMode
        if (message.isBlank()) return "Faltou a mensagem para o Jarvis."
        val number = cfg.jarvisNumber
        if (number.isBlank()) return "O número do WhatsApp do Jarvis não está configurado."

        val auto = WhatsAppSender.isEnabled(ctx)
        val uri = Uri.parse("https://wa.me/$number?text=" + Uri.encode(message))
        var opened = false
        for (pkg in WhatsAppSender.WHATSAPP_PACKAGES) {
            try {
                if (auto) WhatsAppSender.arm()
                ctx.startActivity(
                    Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                opened = true
                break
            } catch (e: ActivityNotFoundException) {
                // tenta o WhatsApp Business
            }
        }
        if (!opened) return "O WhatsApp não está instalado na multimídia."
        if (!auto) return "Deixei a mensagem escrita no WhatsApp, mas o envio automático não está ativado. Toque em enviar."
        return if (WhatsAppSender.awaitSent(12_000))
            "Mensagem enviada ao Jarvis. A resposta dele será lida em voz alta quando chegar."
        else
            "Abri o WhatsApp com a mensagem, mas não consegui apertar o enviar."
    }


    // ---------- buscar no mapa (estilo Grok) ----------

    private const val WAZE = "com.waze"

    /** Abre a busca no Waze e devolve os nomes que apareceram na lista de resultados. */
    fun doShowOnMap(query: String): String {
        if (query.isBlank()) return "Faltou o que procurar."
        if (!WhatsAppSender.isEnabled(ctx)) return "O serviço de acessibilidade não está liberado; não consigo ler o mapa."
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("waze://?q=" + Uri.encode(query)))
            .setPackage(WAZE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(intent) } catch (e: ActivityNotFoundException) { return "O Waze não está instalado." }
        // espera os resultados carregarem
        var names = emptyList<String>()
        for (i in 0 until 8) {
            Thread.sleep(1000)
            names = mapResults(WhatsAppSender.frontTexts(WAZE), query)
            if (names.size >= 2) break
        }
        if (names.isEmpty()) return "O Waze abriu a busca por $query, mas não consegui ler os resultados na tela."
        lastMapResults = names
        return "Resultados que apareceram no Waze, na ordem da tela: " +
            names.mapIndexed { i, n -> "${i + 1}. $n" }.joinToString("; ")
    }

    /** Toca no resultado escolhido no Waze e inicia a rota. */
    fun doPickOnMap(choice: String): String {
        if (choice.isBlank()) return "Faltou dizer qual opção."
        val n = choice.trim().toIntOrNull()
        val target = if (n != null && n in 1..lastMapResults.size) lastMapResults[n - 1] else choice
        val picked = WhatsAppSender.clickFront(WAZE, listOf(target), 6000)
            ?: return "Não achei \"$target\" na tela do Waze. A lista ainda está aberta?"
        Thread.sleep(2000)
        val go = WhatsAppSender.clickFront(WAZE, listOf("Ir agora", "Vamos", "Ir", "Iniciar", "Go now", "Go", "Let's go"), 7000)
        return if (go != null) "Rota iniciada para $picked."
        else "Abri $picked no Waze, mas não achei o botão de iniciar a rota; toque em Ir."
    }

    @Volatile private var lastMapResults: List<String> = emptyList()

    /** Filtra os textos da tela do Waze para ficar só com nomes de lugares. */
    private fun mapResults(texts: List<String>, query: String): List<String> {
        val noise = Regex("(?i)^(\\d+([.,]\\d+)?\\s*(km|m|min|h)\\b.*|aberto.*|fechado.*|abre.*|fecha.*|.*\\bkm\\b.*|cancelar|voltar|pesquisar.*|buscar.*|resultados.*|ver mais.*|patrocinado|anúncio|\\$+|\\d+[.,]\\d|\\d+)$")
        val q = query.trim().lowercase()
        return texts.map { it.trim() }
            .filter { it.length in 3..60 && !noise.matches(it) && it.lowercase() != q && !it.contains("\n") }
            .filter { t -> !t.matches(Regex("(?i).*(rua|av\\.?|avenida|rodovia|br-|ro-)\\s.*")) || t.length < 25 }
            .distinct()
            .take(6)
    }

    // ---------- ferramentas do Claude ----------

    fun execTool(name: String, args: JSONObject): String {
        return try {
            when (name) {
                "abrir_portao" -> doGate(close = false)
                "fechar_portao" -> doGate(close = true)
                "controlar_luz" -> {
                    val nome = args.optString("nome")
                    val ligar = args.optBoolean("ligar")
                    if (nome.equals("todas", ignoreCase = true)) {
                        doAllLights(ligar)
                    } else {
                        val light = lights.firstOrNull { it.name.equals(nome, ignoreCase = true) }
                        if (light == null) "Luz '$nome' não encontrada. Luzes cadastradas: ${lights.joinToString { it.name }}."
                        else doSetLight(light, ligar)
                    }
                }
                "mostrar_no_mapa" -> doShowOnMap(args.optString("busca"))
                "escolher_no_mapa" -> doPickOnMap(args.optString("opcao"))
                "navegar" -> doNavigate(args.optString("destino"), args.optString("app").ifBlank { null }, args.optBoolean("perto_de_mim", false))
                "enviar_ao_jarvis" -> doSendJarvis(args.optString("mensagem"))
                else -> "Ferramenta desconhecida: $name"
            }
        } catch (e: Exception) {
            "Erro: ${e.message}"
        }
    }

    private fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", description)
            .put(
                "input_schema", JSONObject()
                    .put("type", "object")
                    .put("properties", properties)
                    .put("required", JSONArray(required))
            )

    fun buildTools(): JSONArray {
        val names = JSONArray()
        lights.forEach { names.put(it.name) }
        names.put("todas")

        return JSONArray()
            .put(tool(
                "abrir_portao",
                "Aciona o portão da garagem de casa (abre; se já estiver aberto, pode fechar).",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "fechar_portao",
                "Fecha o portão da garagem de casa.",
                JSONObject(), emptyList()
            ))
            .put(tool(
                "controlar_luz",
                "Liga ou desliga uma luz da casa, ou todas de uma vez.",
                JSONObject()
                    .put("nome", JSONObject().put("type", "string").put("enum", names)
                        .put("description", "Nome da luz, ou 'todas'"))
                    .put("ligar", JSONObject().put("type", "boolean")
                        .put("description", "true para ligar, false para desligar")),
                listOf("nome", "ligar")
            ))
            .put(tool(
                "mostrar_no_mapa",
                "Abre o Waze com a busca (ex.: pizzaria, restaurante, posto) e devolve os lugares que apareceram no mapa, perto do carro.",
                JSONObject().put("busca", JSONObject().put("type", "string").put("description", "O que procurar, em poucas palavras")),
                listOf("busca")
            ))
            .put(tool(
                "escolher_no_mapa",
                "Escolhe um dos lugares mostrados por mostrar_no_mapa e inicia a rota no Waze.",
                JSONObject().put("opcao", JSONObject().put("type", "string").put("description", "O número da opção (1, 2, 3...) ou o nome do lugar, como apareceu na lista")),
                listOf("opcao")
            ))
            .put(tool(
                "navegar",
                "Abre o aplicativo de navegação da multimídia com a rota até um destino.",
                JSONObject()
                    .put("destino", JSONObject().put("type", "string")
                        .put("description", "Endereço ou nome do lugar, o mais completo possível: inclua a cidade e o estado sempre que o usuário disser ou der para saber pela conversa"))
                    .put("perto_de_mim", JSONObject().put("type", "boolean")
                        .put("description", "true quando o pedido é genérico e depende de onde o carro está (ex.: posto de gasolina mais próximo, uma farmácia); false para um lugar com nome ou um endereço"))
                    .put("app", JSONObject().put("type", "string").put("enum", JSONArray().put("maps").put("waze"))
                        .put("description", "Só preencha se o usuário pedir um app específico")),
                listOf("destino")
            ))
            .put(tool(
                "enviar_ao_jarvis",
                "Envia uma mensagem de WhatsApp para o Jarvis, o assistente de trabalho do usuário. " +
                    "A resposta do Jarvis chega depois e o carro a lê sozinho; você não a recebe.",
                JSONObject()
                    .put("mensagem", JSONObject().put("type", "string")
                        .put("description", "O pedido para o Jarvis, com as palavras do usuário")),
                listOf("mensagem")
            ))
    }

    fun systemPrompt(here: CarLocation.Here? = null): String {
        val names = if (lights.isEmpty()) "nenhuma" else lights.joinToString { it.name }
        val now = java.text.SimpleDateFormat("EEEE, d 'de' MMMM 'de' yyyy, HH:mm", Locale("pt", "BR")).format(java.util.Date())
        val zone = java.util.TimeZone.getDefault().id
        val search = if (cfg.webSearch && claude?.webSearchRefused != true)
            "Você pode pesquisar na internet quando a pergunta depender de informação atual (notícias, clima, preços, horários, resultados); pesquise sem pedir permissão. " +
                "Depois de pesquisar, responda com frases suas, completas e claras, em até quatro frases, citando o lugar e a data a que a informação se refere; não cole trechos soltos das páginas nem leia endereços de sites. " +
                "No histórico, respostas suas que começam com ${ClaudeClient.SEARCH_MARK} vieram de uma pesquisa real que você fez: trate-as como pesquisadas e nunca diga que não foram. Nunca escreva essa marca nas suas respostas."
        else
            "Você não tem pesquisa na internet nesta sessão."
        val place = if (here != null) {
            val where = listOfNotNull(here.street, here.city, here.region).joinToString(", ")
            "O carro está agora em " + (if (where.isNotBlank()) where else "local sem endereço conhecido") +
                " (latitude %.5f, longitude %.5f).".format(Locale.US, here.lat, here.lon)
        } else "A localização do carro não está disponível; se o pedido depender dela, pergunte a cidade ou o bairro."
        return """
            Você é o Jarvis, o assistente de voz na central multimídia do carro do usuário (um BYD King), e fala português do Brasil.
            O usuário está dirigindo e não toca na tela: responda em no máximo três frases curtas, sem markdown, listas ou emojis, porque a resposta será lida em voz alta.
            Com as ferramentas você pode: abrir o portão de casa, ligar ou desligar luzes, abrir a rota no navegador e mandar mensagem ao Jarvis.
            Só acione o portão quando o usuário pedir isso claramente: use abrir_portao para abrir e fechar_portao para fechar.
            Quando o usuário pedir algo de trabalho ou disser para perguntar ou avisar o Jarvis, use enviar_ao_jarvis com as palavras dele. Não invente a resposta do Jarvis: diga apenas que a mensagem foi enviada.
            Depois de usar uma ferramenta, confirme em poucas palavras o que aconteceu; se der erro, diga isso de forma simples.
            No histórico, trechos que começam com ${ClaudeClient.ACTIONS_MARK} são um registro interno das ferramentas que você já usou e do resultado; nunca escreva esse registro nas suas respostas.
            Você ainda não controla vidros nem ar-condicionado do carro; se pedirem, diga que isso ainda não está disponível.
            Agora são $now (relógio da central, fuso $zone). Use isso para responder data e hora.
            $search
            $place
            Pedidos de lugar perto (restaurante, pizzaria, lanchonete, posto, farmácia, "estou com fome"): use mostrar_no_mapa, que abre o Waze com os lugares no mapa. Fale até três nomes da lista que voltou e pergunte qual ele quer. Quando ele escolher ("o primeiro", "a segunda", o nome), use escolher_no_mapa com o número ou o nome. Se mostrar_no_mapa não funcionar, pesquise na internet perto de onde o carro está e, quando ele escolher, use navegar com o nome e a cidade. Se ele pedir para ir direto a um tipo de lugar sem escolher ("me leva num posto"), use navegar com perto_de_mim igual a true.
            Se a sua resposta terminar com uma pergunta, o carro volta a ouvir para a resposta do usuário.
            Quando houver opções ou detalhes (lugares, resultados, passos), responda em duas partes, exatamente assim:
            FALA: uma frase curta, só com o essencial e os nomes, terminando com a pergunta (ex.: "Achei três: Pizzaria Bella, Forno a Lenha e Don Mario. Qual você quer?").
            TELA: uma opção por linha, numeradas (1., 2., 3.), cada uma com o nome e no máximo oito palavras de detalhe (bairro, avaliação, se está aberta).
            A FALA é lida em voz alta; a TELA só aparece escrita. Quando o usuário escolher pelo número ou pelo nome, entenda qual é. Para respostas simples, sem opções, não use FALA nem TELA.
            Luzes cadastradas: $names.
        """.trimIndent()
    }


    /** "Jarvis, ..." no começo da frase (com as variações que o reconhecimento costuma escrever). */
    private val JARVIS_PREFIX = Regex("^\\s*(ei |ok |olá |oi )?(j[aá]rvis|j[aá]rvi|jarves|djarvis)\\b[\\s,.:;!?-]*", RegexOption.IGNORE_CASE)
}
