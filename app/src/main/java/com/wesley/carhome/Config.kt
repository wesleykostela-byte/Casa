package com.wesley.carhome

import android.content.Context

data class Light(val name: String, val deviceId: String, val code: String)

/** Guarda as configurações no próprio aparelho (SharedPreferences). */
class Config(ctx: Context) {
    internal val p = ctx.getSharedPreferences("carhome", Context.MODE_PRIVATE)
    // v109: só para avisar o celular de uma mudança no portão (fraca: o Config fica guardado em objetos que vivem o app todo)
    private val appRef = java.lang.ref.WeakReference(ctx.applicationContext ?: ctx)

    init {
        // v112 (auditoria COD-12): as migrações rodam uma vez por versão do esquema (antes, as três conferências rodavam a cada
        // Config criado, em uns 90 lugares)
        if (p.getString("schema", "") != SCHEMA) migrate()
    }

    private fun migrate() {
        // v7: o navegador padrão passou a ser o Waze (troca uma vez; depois vale o que estiver nas Configurações)
        // v24: o microfone só abre quando o usuário chama (volante ou botão), nunca sozinho
        if (!p.contains("mic_only_on_demand")) {
            p.edit().putString("conversation_mode", "0").putString("listen_on_open", "0")
                .putString("mic_only_on_demand", "1").apply()
        }
        if (!p.contains("nav_default_waze")) {
            p.edit().putString("nav_app", "waze").putString("nav_default_waze", "1").apply()
        }
        // v130 (pedido do Wesley: "para eu não precisar usar o Waze"): a rota no próprio Jarvis, uma vez; depois vale o que
        // estiver em Configurações
        if (!p.contains("nav_default_jarvis")) {
            p.edit().putString("nav_app", "jarvis").putString("nav_default_jarvis", "1").apply()
        }
        // v44: até a v43 o app adivinhava como ler os fins de curso e errou (dizia "já está aberto" com o
        // portão fechado). Pelo registro de 11/12/2026, neste portão gate1_fca ligado = fechado, e o
        // sensor de aberto (gate1_fcf) nunca liga. Começa com essa leitura (e desfaz um "desligado"
        // colado como quebra-galho); dá para corrigir em Configurações ou pedindo de novo por voz.
        if (!p.contains("gate_sensor_v44")) {
            p.edit().putString("gate_sensor", "auto").putString("gate_sensor_learned", "invertido")
                .putString("gate_fca_seen", "1").putString("gate_sensor_v44", "1").apply()
        }
        p.edit().putString("schema", SCHEMA).apply()
    }

    internal fun s(k: String, d: String = ""): String = p.getString(k, d) ?: d
    internal fun put(k: String, v: String) = p.edit().putString(k, v.trim()).apply()
    /** Grava já no disco: usado antes de o app ser fechado à força para destravar o volante. */
    internal fun putNow(k: String, v: String) { p.edit().putString(k, v.trim()).commit() }
    internal fun flag(k: String, d: Boolean): Boolean = s(k, if (d) "1" else "0") == "1"
    internal fun putFlag(k: String, v: Boolean) = put(k, if (v) "1" else "0")

    var model: String
        get() = s("model", DEFAULT_MODEL)
        set(v) = put("model", v.ifBlank { DEFAULT_MODEL })

    var tuyaBaseUrl: String
        get() = s("tuya_base_url", REGIONS[0].second)
        set(v) = put("tuya_base_url", v)

    /** v95: a aba Estrada mostra o mapa (a avenida à frente com o trânsito) no lugar do carro. */
    var estradaMapa: Boolean
        get() = flag("estrada_mapa", false)
        set(v) = putFlag("estrada_mapa", v)

    var gateDeviceId: String
        get() = s("gate_device_id")
        set(v) = put("gate_device_id", v)

    var gateCode: String
        get() = s("gate_code", "switch_1")
        set(v) = put("gate_code", v.ifBlank { "switch_1" })

    /**
     * Como acionar o portão pela Tuya quando o comando é liga/desliga:
     *  auto = decide sozinho (portão de garagem: ligado abre, desligado fecha; relé comum: pulso);
     *  pulso = liga e desliga em 1 s (como o botão do controle);
     *  abre_fecha = ligado abre, desligado fecha;
     *  alternar = manda o contrário do estado atual.
     */
    var gateMode: String
        get() = s("gate_mode", "auto")
        set(v) = put("gate_mode", v.lowercase().replace(' ', '_').replace("/", "_").ifBlank { "auto" })

    /**
     * Como ler os fins de curso do portão: auto (aprende sozinho), normal (ligado = no fim de curso),
     * invertido (ligado = fora do fim de curso) ou desligado (não usa os sensores).
     */
    var gateSensor: String
        get() = s("gate_sensor", "auto")
        set(v) = put("gate_sensor", v.lowercase().ifBlank { "auto" })

    /** Valor exato que ABRE (e que FECHA) o portão no comando escolhido, se o módulo usar outros valores. Vazio = automático. */
    var gateOpenValue: String
        get() = s("gate_open_value")
        set(v) = put("gate_open_value", v)
    var gateCloseValue: String
        get() = s("gate_close_value")
        set(v) = put("gate_close_value", v)

    /** Volume da voz do Jarvis em % (100 = como a voz sai; até 250, com limitador para não estourar). */
    var voiceGainPct: Int
        get() = s("voice_gain", "160").toIntOrNull()?.coerceIn(100, 250) ?: 160
        set(v) = put("voice_gain", v.coerceIn(100, 250).toString())

    /** Por onde a voz sai no som do carro: "navegacao" (como o Waze), "midia" (como a música) ou "assistente". */
    var voiceChannel: String
        get() = s("voice_channel", "navegacao").ifBlank { "navegacao" }
        set(v) = put("voice_channel", v)

    /** Com música tocando, enquanto o Jarvis fala: "baixar" (como na ré) ou "pausar". */
    var musicWhileSpeaking: String
        get() = s("music_speaking", "baixar").ifBlank { "baixar" }
        set(v) = put("music_speaking", v)

    /** Chegando em casa (de longe para menos de 300 m), perguntar se quer abrir o portão. */
    var gateAskOnArrival: Boolean
        get() = flag("gate_ask_arrival", true)
        set(v) = putFlag("gate_ask_arrival", v)

    /** Saindo de casa com o portão aberto, avisar e oferecer fechar. */
    var gateWarnOnLeave: Boolean
        get() = flag("gate_warn_leave", true)
        set(v) = putFlag("gate_warn_leave", v)

    /** Ré engatada em casa: pergunta se abre o portão (veja [GateAuto]; nunca aciona sozinho). */
    var gateAskReverse: Boolean
        get() = flag("gate_ask_reverse", true)
        set(v) = putFlag("gate_ask_reverse", v)

    /** D depois da ré: pergunta se fecha o portão. */
    var gateAskDrive: Boolean
        get() = flag("gate_ask_drive", true)
        set(v) = putFlag("gate_ask_drive", v)

    /** Um sinal de luz alta responde "sim" às perguntas do app (veja [FlashYes]). */
    var gateFlashYes: Boolean
        get() = flag("gate_flash_yes", true)
        set(v) = putFlag("gate_flash_yes", v)
    /**
     * v103: dois sinais de luz alta a até 200 m de casa acionam o portão como o controle, sem perguntar (pedido do Wesley
     * em 16/12: saindo, ele ficava uns 10 s no meio da rua esperando a pergunta do D). Mais longe, nada.
     */
    var gateFlash: Boolean
        get() = flag("gate_flash", true)
        set(v) = putFlag("gate_flash", v)

    /**
     * v103, uma vez só: com o portão no sinal de luz, as perguntas da ré e do D ficam desligadas (dá para religar em
     * Configurações > Portão). Chamado quando o app começa.
     */
    fun migrateGateFlash() {
        if (!flag("v103_portao_sinal", false)) {
            gateAskReverse = false
            gateAskDrive = false
            putFlag("v103_portao_sinal", true)
        }
        // v119 (pedido do Wesley em 18/12: "perguntou se era pra abrir com voz e eu já tinha tirado isso"): com o portão
        // nos dois sinais de luz, as perguntas de abrir por voz (chegando em casa e na ré) também saem, uma vez; dá para
        // religar em Configurações > Portão
        if (!flag("v119_sem_pergunta_abrir", false)) {
            if (gateFlash) {
                gateAskOnArrival = false
                gateAskReverse = false
            }
            putFlag("v119_sem_pergunta_abrir", true)
        }
    }

    /** Janelinha flutuante do carro (pneus e motor), por cima de qualquer tela com o carro ligado (veja [CarBubble]). */
    var carBubble: Boolean
        get() = flag("car_bubble", true)
        set(v) = putFlag("car_bubble", v)

    /** App que abre quando o carro começa a andar (ex.: o de radar); "" = nenhum. Veja [AutoApp]. */
    var autoApp: String
        get() = s("auto_app")
        set(v) = put("auto_app", v)

    var autoAppName: String
        get() = s("auto_app_name")
        set(v) = put("auto_app_name", v)

    /** Dois sinais de luz alta seguidos abrem o Jarvis em tela cheia, como um toque no ícone (veja [FlashWatch]). */
    var flashOpens: Boolean
        get() = flag("flash_opens", true)
        set(v) = putFlag("flash_opens", v)

    /** Desenho do portão na tela: "basculante" (sobe inclinando; o padrão, como o portão de casa) ou "correr". */
    var gateStyle: String
        get() = s("gate_style", "basculante").ifBlank { "basculante" }
        set(v) = put("gate_style", v)

    /** A quantos metros de casa a pergunta da chegada aparece (separado do limite do portão). */
    var gateArriveM: Int
        get() = s("gate_arrive_m", "70").toIntOrNull()?.coerceIn(30, 500) ?: 70
        set(v) = put("gate_arrive_m", v.coerceIn(30, 500).toString())

    /** Funções do carro (dados, janelas, ar, porta-malas) pelo ajudante aberto no ADB da central. */
    var carEnabled: Boolean
        get() = flag("car_enabled", true)
        set(v) = putFlag("car_enabled", v)

    /** Ao desligar o carro, avisar janela ou porta-malas aberto (e oferecer fechar as janelas). */
    var carWarnOff: Boolean
        get() = flag("car_warn_off", true)
        set(v) = putFlag("car_warn_off", v)

    /**
     * v87: com o carro andando, gravar os dados do ACC, da assistência e dos sensores num arquivo à parte, que vai no
     * registro enviado ([AccCaptura]). Para descobrir o que cada número quer dizer antes da tela "tipo Tesla".
     */
    var accCapture: Boolean
        // v106 (auditoria EST-08): desligada por padrão (a captura era para descobrir os números do ACC; ligue para investigar)
        get() = flag("acc_capture", false)
        set(v) = putFlag("acc_capture", v)

    /** Coordenadas de casa. O portão só é acionado com o carro a até [homeRadius] metros daqui. */
    fun home(): Pair<Double, Double>? {
        val lat = s("home_lat").toDoubleOrNull() ?: return null
        val lon = s("home_lon").toDoubleOrNull() ?: return null
        return lat to lon
    }

    fun setHome(lat: Double, lon: Double) {
        val before = home()
        p.edit().putString("home_lat", "%.6f".format(java.util.Locale.US, lat))
            .putString("home_lon", "%.6f".format(java.util.Locale.US, lon)).apply()
        if (before == null || CarLocation.distanceM(before.first, before.second, lat, lon) > 5f) noteGateAreaChange("a casa")
    }

    fun clearHome() {
        val had = home() != null
        p.edit().remove("home_lat").remove("home_lon").apply()
        if (had) noteGateAreaChange("a casa (apagada)")
    }

    /** "1.500000, 2.500000" (como o Google Maps mostra), ou vazio. */
    val homeText: String
        get() = home()?.let { "%.6f, %.6f".format(java.util.Locale.US, it.first, it.second) } ?: ""

    /** Distância máxima de casa, em metros, para abrir ou fechar o portão. */
    var homeRadius: Int
        get() = s("home_radius", "500").toIntOrNull()?.coerceIn(MIN_RADIUS, MAX_RADIUS) ?: 500
        set(v) {
            val nv = v.coerceIn(MIN_RADIUS, MAX_RADIUS)
            val old = homeRadius
            put("home_radius", nv.toString())
            if (nv != old) noteGateAreaChange("o raio")
        }

    /**
     * v109 (auditoria SEG-03): quando a área do portão (a casa, o raio) ou o PIN mudou pela última vez (relógio da central,
     * ms) e o que mudou. Vai para o celular, que avisa o dono ("se não foi você, confira").
     */
    val gateAreaChangedAt: Long get() = s("gate_area_changed_at").toLongOrNull() ?: 0L

    /** O que mudou por último: "a casa", "o raio", "o PIN", ou juntos ("a casa e o raio"). Vazio = nada. */
    val gateAreaChangedText: String get() = joinWhat(s("gate_area_changed").split('|').filter { it.isNotBlank() })

    /** Anota a mudança [what]; junta com a anterior se foram juntas (menos de 1 minuto), e avisa o celular. */
    internal fun noteGateAreaChange(what: String, now: Long = System.currentTimeMillis()) {
        val prev = s("gate_area_changed").split('|').filter { it.isNotBlank() }
        val together = now - gateAreaChangedAt in 0..60_000L
        val items = if (together) (prev + what).distinct() else listOf(what)
        putNow("gate_area_changed", items.joinToString("|"))
        putNow("gate_area_changed_at", now.toString())
        try { Registro.i("portão", "mudou no carro: ${joinWhat(items)}") } catch (e: Throwable) { }
        try { appRef.get()?.let { Celular.gateAreaChanged(it) } } catch (e: Throwable) { }
    }

    /**
     * v117 (segunda auditoria, SEG2-03/04): um aviso de segurança para o celular (o PIN do portão errado várias vezes, uma
     * posição falsa perto de casa). Vai no próximo estado, mandado já.
     */
    val securityNoteAt: Long get() = s("seg_aviso_em").toLongOrNull() ?: 0L
    val securityNote: String get() = s("seg_aviso")

    internal fun noteSecurity(text: String, now: Long = System.currentTimeMillis(), send: Boolean = true) {
        putNow("seg_aviso", text)
        putNow("seg_aviso_em", now.toString())
        try { Registro.w("segurança", text) } catch (e: Throwable) { }
        if (send) try { appRef.get()?.let { Celular.gateAreaChanged(it) } } catch (e: Throwable) { }
    }

    /** v122: o IP da câmera da garagem no Wi-Fi de casa (ou IP:porta); o padrão é o da iCSee de casa. */
    var cameraIp: String
        get() = s("camera_ip").ifBlank { CameraJanela.DEFAULT_IP }
        set(v) = put("camera_ip", v.trim())

    /**
     * v124: a ponte da câmera no Fire Stick de casa (o endereço dele no Tailscale, ex.: 100.x.y.z ou 100.x.y.z:8554). Vazio =
     * sem ponte. Fora de casa, numa rede com a mesma faixa da de casa (a Starlink), a câmera só é alcançada por ela.
     */
    var cameraBridge: String
        get() = s("camera_ponte")
        set(v) = put("camera_ponte", v.trim())

    /** v128: o portão pela TV de casa (o Fire Stick, no endereço da ponte da câmera), com a nuvem da Tuya de reserva. */
    var gateByHouse: Boolean
        get() = flag("portao_casa", true)
        set(v) = putFlag("portao_casa", v)

    /** v125: a câmera da garagem abre sozinha quando o portão é acionado pelo carro (pedido do Wesley em 20/12). */
    var cameraOnGate: Boolean
        get() = flag("camera_no_portao", true)
        set(v) = putFlag("camera_no_portao", v)

    /** v125: o app liga o Tailscale sozinho (na partida, ao abrir e antes da câmera), se ele estiver instalado. */
    var tailscaleAuto: Boolean
        get() = flag("tailscale_auto", true)
        set(v) = putFlag("tailscale_auto", v)

    /** Uma luz por linha:  Nome=deviceId   ou   Nome=deviceId:codigo */
    var lightsText: String
        get() = s("lights")
        set(v) = put("lights", v)

    /** Onde a rota abre: "jarvis" (v130, o mapa daqui: [Navegador]), "waze" ou "maps". */
    var navApp: String
        get() = s("nav_app", "jarvis")
        set(v) = put("nav_app", v.lowercase().let { if (it.contains("waze")) "waze" else if (it.contains("jarvis")) "jarvis" else "maps" })

    /** Número do WhatsApp do Jarvis, com país e DDD (ex.: 5500999998888). */
    var jarvisNumber: String
        get() = s("jarvis_number")
        set(v) = put("jarvis_number", v.filter { it.isDigit() })

    /** Nome do contato do Jarvis como aparece no WhatsApp da multimídia. */
    var jarvisName: String
        get() = s("jarvis_name", "Jarvis")
        set(v) = put("jarvis_name", v.ifBlank { "Jarvis" })

    /**
     * Para onde o "Enviar registro" e o diagnóstico vão direto pelo WhatsApp da central (número com
     * país e DDD). Vazio = escolher na hora, pelo compartilhar. Fica só no aparelho.
     */
    var logNumber: String
        get() = s("log_number")
        set(v) = put("log_number", v.filter { it.isDigit() })

    /** Nome de quem recebe o registro (só para as mensagens do app). */
    var logName: String
        get() = s("log_name")
        set(v) = put("log_name", v)

    /** Ler em voz alta as mensagens que chegam do Jarvis. */
    var readJarvis: Boolean
        get() = flag("read_jarvis", true)
        set(v) = putFlag("read_jarvis", v)

    /** Depois de cada resposta, voltar a ouvir sem precisar tocar na tela. */
    var conversationMode: Boolean
        get() = flag("conversation_mode", false)
        set(v) = putFlag("conversation_mode", v)

    /** Começar a ouvir assim que o app abre. */
    var listenOnOpen: Boolean
        get() = flag("listen_on_open", false)
        set(v) = putFlag("listen_on_open", v)

    /** Deixar o Claude pesquisar na internet (cobrado por pesquisa na API). */
    var webSearch: Boolean
        get() = flag("web_search", true)
        set(v) = putFlag("web_search", v)

    /** Qual WhatsApp usar para falar com o Jarvis do trabalho: auto, business ou normal. */
    var whatsappApp: String
        get() = s("whatsapp_app", "auto")
        set(v) = put("whatsapp_app", v.lowercase().let {
            when {
                it.contains("bus") || it.contains("w4b") -> "business"
                it.startsWith("norm") || it == "whatsapp" || it == "com.whatsapp" -> "normal"
                else -> "auto"
            }
        })

    /** Dois toques no botão de mudo do volante chamam a voz. */
    var wheelWake: Boolean
        get() = flag("wheel_wake", true)
        set(v) = putFlag("wheel_wake", v)

    /** Códigos de tecla que contam como "mudo" (293 = mudo do volante da BYD, 164 = mudo do volume, 91 = mudo do microfone). */
    var wakeKeyCodes: String
        get() = s("wake_key_codes", "293,164,91")
        set(v) = put("wake_key_codes", v.ifBlank { "293,164,91" })

    /** 293 é o mudo do volante da BYD (KEYCODE_AUTO_VOLUME_MUTE): vale sempre. */
    fun wakeKeys(): Set<Int> = wakeKeyCodes.split(',', ' ', ';').mapNotNull { it.trim().toIntOrNull() }.toSet() + 293

    /** Usar sempre a voz que vem dentro do app (não depender do motor de voz da central). */
    var embeddedVoice: Boolean
        get() = flag("embedded_voice", true)
        set(v) = putFlag("embedded_voice", v)

    /** Modo live: depois dos dois toques, a conversa fica aberta até um tempo de silêncio. */
    var liveMode: Boolean
        get() = flag("live_mode", true)
        set(v) = putFlag("live_mode", v)

    /** Modo live: cortar a voz do carro quando o usuário começa a falar. */
    var bargeIn: Boolean
        get() = flag("barge_voice", true)
        set(v) = putFlag("barge_voice", v)

    /** Sensibilidade do filtro de voz: baixa, media, alta, maxima. */
    var sensitivity: String
        get() = s("sensitivity", "alta")
        set(v) = put("sensitivity", v)

    /** Ruído de fundo medido no carro (nível RMS de 0 a 1). */
    var noiseFloor: Float
        get() = s("noise_floor", "0.01").toFloatOrNull() ?: 0.01f
        set(v) = put("noise_floor", v.toString())

    /** Segundos de silêncio para encerrar a conversa no modo live. */
    var liveSilenceSeconds: Int
        get() = s("live_silence", "15").toIntOrNull()?.coerceIn(5, 60) ?: 15
        set(v) = put("live_silence", v.coerceIn(5, 60).toString())

    // ---------- v82 ----------

    // ---------- v81 ----------

    /** A última rota até em casa ([CasaRota]): "relação,lat,lon,quando" (posição a uns 1 km). */
    var homeRoute: String
        get() = s("home_route")
        set(v) = putNow("home_route", v)

    // ---------- v78 ----------

    /** Mandar o resumo da semana no WhatsApp do registro (domingo depois das 18h; veja [Semana]). */
    var weeklyOn: Boolean
        get() = flag("weekly_on", true)
        set(v) = putFlag("weekly_on", v)

    /** A última [Manutencao] feita: quilometragem (null = não sei) e data (null = não sei). */
    fun maintKm(item: String): Int? = s("maint_km_$item").toIntOrNull()?.takeIf { it >= 0 }
    fun maintAt(item: String): Long? = s("maint_at_$item").toLongOrNull()?.takeIf { it > 0 }

    fun setMaint(item: String, km: Int?, at: Long?) {
        p.edit().putString("maint_km_$item", km?.toString() ?: "").putString("maint_at_$item", at?.toString() ?: "").apply()
    }

    /** Troca de óleo a cada quantos km (começa no ritmo da revisão da BYD, 12.000). */
    var oilEveryKm: Int
        get() = s("oil_every_km", "12000").toIntOrNull()?.coerceIn(MIN_EVERY_KM, MAX_EVERY_KM) ?: 12_000
        set(v) = put("oil_every_km", v.coerceIn(MIN_EVERY_KM, MAX_EVERY_KM).toString())

    /** Rodízio dos pneus a cada quantos km. */
    var rotationEveryKm: Int
        get() = s("rotation_every_km", "10000").toIntOrNull()?.coerceIn(MIN_EVERY_KM, MAX_EVERY_KM) ?: 10_000
        set(v) = put("rotation_every_km", v.coerceIn(MIN_EVERY_KM, MAX_EVERY_KM).toString())

    /** Avisar por voz quando a revisão, o óleo ou o rodízio estiverem chegando. */
    var maintWarn: Boolean
        get() = flag("maint_warn", true)
        set(v) = putFlag("maint_warn", v)

    /** A saída de casa (veja [SaidaDeCasa]): ligada, horário ("05:00" a "09:30") e só nos dias úteis. */
    var departOn: Boolean
        get() = flag("depart_on", true)
        set(v) = putFlag("depart_on", v)
    var departFrom: String
        get() = s("depart_from", "05:00")
        set(v) { SaidaDeCasa.clock(v)?.let { put("depart_from", it) } }
    var departTo: String
        get() = s("depart_to", "09:30")
        set(v) { SaidaDeCasa.clock(v)?.let { put("depart_to", it) } }
    var departWeekdays: Boolean
        get() = flag("depart_weekdays", true)
        set(v) = putFlag("depart_weekdays", v)

    /** Na saída de casa, pedir o resumo do dia ao Jarvis do trabalho, com esta mensagem. */
    var departJarvis: Boolean
        get() = flag("depart_jarvis", true)
        set(v) = putFlag("depart_jarvis", v)
    var departJarvisText: String
        get() = s("depart_jarvis_text").ifBlank { SaidaDeCasa.DEFAULT_JARVIS_TEXT }
        set(v) = put("depart_jarvis_text", v)

    /** Na saída de casa, perguntar se abre a rota para o trabalho no Waze (e dizer o tempo de viagem). */
    var departRoute: Boolean
        get() = flag("depart_route", true)
        set(v) = putFlag("depart_route", v)

    /** O trabalho, para a rota da saída de casa. Fica só no aparelho; nunca vai para o registro. */
    fun work(): Pair<Double, Double>? {
        val lat = s("work_lat").toDoubleOrNull() ?: return null
        val lon = s("work_lon").toDoubleOrNull() ?: return null
        return lat to lon
    }

    /** O nome do trabalho como foi achado no mapa (ou "posição salva"), só para mostrar. */
    val workName: String get() = s("work_name")

    fun setWork(lat: Double, lon: Double, name: String) {
        p.edit().putString("work_lat", "%.6f".format(java.util.Locale.US, lat))
            .putString("work_lon", "%.6f".format(java.util.Locale.US, lon))
            .putString("work_name", name.trim()).apply()
    }

    fun clearWork() {
        p.edit().remove("work_lat").remove("work_lon").remove("work_name").apply()
    }

    /** "1.500000, 2.500000", ou vazio. */
    val workText: String
        get() = work()?.let { "%.6f, %.6f".format(java.util.Locale.US, it.first, it.second) } ?: ""

    // ---------- v77 ----------

    // ---------- v75 ----------

    /** O pop-up da Estrada está no lugar da janelinha pequena (o botão "pop-up" da aba Estrada; veja [CarBubble]). */
    var carPopup: Boolean
        get() = flag("car_popup", false)
        set(v) = putFlag("car_popup", v)

    // ---------- v74 ----------

    // ---------- v101 (o app do celular) ----------

    // ---------- v100 (o Mark 100) ----------

    /** A abertura do Mark 100 quando o carro liga (a bolinha, o nome e "sistemas online"). */
    var introOn: Boolean
        get() = flag("intro_on", true)
        set(v) = putFlag("intro_on", v)

    /** O preço do kWh em casa ("0,95"), para o placar da economia. Vazio = a energia da tomada não entra na conta. */
    var kwhPrice: String
        get() = s("kwh_price")
        set(v) = put("kwh_price", v)
    /**
     * O consumo do sedã só a gasolina do placar, em km/l. O padrão (13) é o Corolla 2.0 com gasolina no Inmetro (uns 11,9
     * na cidade e 14,5 na estrada, a média dos dois do jeito do Inmetro dá perto de 13).
     */
    var sedanKmL: String
        get() = s("sedan_kml", "13")
        set(v) = put("sedan_kml", v.ifBlank { "13" })

    /** Avisar quando a autonomia não chega ao destino (casa ou a rota aberta pelo Jarvis) e sugerir o posto no caminho. */
    var warnRoute: Boolean
        get() = flag("warn_route", true)
        set(v) = putFlag("warn_route", v)
    /** O destino da rota aberta pelo Jarvis ("nome|lat|lon|quando"); vazio = só a casa. Fica só no aparelho. */
    var routeDest: String
        get() = s("route_dest")
        set(v) = put("route_dest", v)

    // ---------- v71 ----------

    /** Preço do litro do combustível ("6,39"), para o custo da viagem. Vazio = o custo não aparece. */
    var fuelPrice: String
        get() = s("fuel_price")
        set(v) = put("fuel_price", v)

    /** Pressão mínima dos pneus, em psi (a linha tracejada da aba Pneus). Vazio = sem linha. */
    var tyreMinPsi: String
        get() = s("tyre_min_psi")
        set(v) = put("tyre_min_psi", v)

    // ---------- v70 ----------

    /** Avisar por voz quando o tanque passar de 15% para baixo (no máximo a cada 3 horas). */
    var warnFuel: Boolean
        get() = flag("warn_fuel", true)
        set(v) = putFlag("warn_fuel", v)
    /** Avisar por voz, ao ligar o carro, pneu com pressão baixa ou vazando (pelo alerta do próprio carro). */
    var warnTyres: Boolean
        get() = flag("warn_tyres", true)
        set(v) = putFlag("warn_tyres", v)
    /** Um bipe curto quando a voz foi entendida e o pedido seguiu (antes da resposta). */
    var beepOnHeard: Boolean
        get() = flag("beep_on_heard", true)
        set(v) = putFlag("beep_on_heard", v)
    /** v127: um bipe bem curto quando o microfone abre (dá para saber sem olhar a tela que já pode falar). */
    var beepOnMic: Boolean
        get() = flag("beep_on_mic", false)
        set(v) = putFlag("beep_on_mic", v)
    /** O registro enviado tira posição, endereço, números de telefone e ids dos aparelhos. */
    var logPrivate: Boolean
        get() = flag("log_private", false)
        set(v) = putFlag("log_private", v)

    /**
     * Guarda o token e o jeito de falar com cada aparelho da Tuya entre uma abertura e outra do app (menos consultas
     * à Tuya ao ligar o carro). Fica nas configurações do app, junto com a chave da Tuya; nunca vai para o registro.
     */
    fun tuyaKeep(): TuyaClient.Keep = object : TuyaClient.Keep {
        override fun get(key: String): String? = s("tuyakeep_$key").ifBlank { null }
        override fun put(key: String, value: String?) {
            if (value == null) p.edit().remove("tuyakeep_$key").apply() else p.edit().putString("tuyakeep_$key", value).apply()
        }
    }

    fun lights(): List<Light> = parseLights(lightsText)

    /**
     * Importa um arquivo de texto (ex.: de um pendrive) no formato chave=valor.
     * Retorna quantos campos foram lidos.
     */
    fun importText(text: String): Int = importFields(text).size

    /**
     * Lê "chave=valor" do texto colado. Aceita uma chave por linha ou tudo grudado numa
     * linha só (acontece quando o celular cola o texto sem as quebras de linha).
     * Retorna os nomes das chaves lidas.
     */
    /**
     * v106 (auditoria): com o PIN do portão cadastrado, o texto colado não muda a casa nem o raio (a tela pede o PIN);
     * [gateAreaSkipped] diz o que ficou de fora.
     * v116 (segunda auditoria, SEG2-01): a proteção vale sozinha sempre que há PIN. Antes nascia desligada e só a tela de
     * colar a ligava: a importação por arquivo trocava a casa e o raio sem PIN. Só a tela, com o PIN certo digitado há
     * pouco, libera, por [gatePinOk].
     */
    var gatePinOk = false
    private val protectGateArea: Boolean get() = hasGatePin() && !gatePinOk
    val gateAreaSkipped = mutableListOf<String>()

    fun importFields(text: String): List<String> {
        gateAreaSkipped.clear()
        val lines = text.replace("\r", "\n").lines()
        // várias linhas: linhas de comentário (#) saem inteiras; tudo numa linha só: o comentário
        // depois de um valor é cortado mais abaixo
        val multi = lines.count { it.isNotBlank() } > 1
        val clean = (if (multi) lines.filterNot { it.trim().startsWith("#") } else lines).joinToString("\n")
        val matches = KEY_RX.findAll(clean).toList()
        val done = mutableListOf<String>()
        val lightLines = mutableListOf<String>()
        for ((i, m) in matches.withIndex()) {
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else clean.length
            val value = clean.substring(m.range.last + 1, end).substringBefore('\n').substringBefore(" #").trim()
            val key = m.groupValues[1].lowercase()
            // exemplo do modelo que não foi preenchido: não apaga o valor que já estava salvo
            if (isPlaceholder(value)) continue
            when (key) {
                "anthropic_key" -> anthropicKey = value
                "modelo" -> model = value
                "tuya_regiao" -> tuyaBaseUrl = regionUrl(value)
                "tuya_client_id" -> tuyaClientId = value
                "tuya_secret" -> tuyaSecret = value
                "tomtom_chave" -> tomtomKey = value
                // v101: o app do celular (a senha não entra no texto: é digitada em Configurações)
                "firebase_url" -> fbUrl = value
                "firebase_chave" -> fbKey = value
                "firebase_email" -> fbEmail = value
                "portao_id" -> gateDeviceId = value
                "portao_codigo" -> gateCode = value
                "portao_modo" -> gateMode = value
                "portao_sensor" -> gateSensor = value
                "portao_valor_abrir" -> gateOpenValue = value
                "portao_valor_fechar" -> gateCloseValue = value
                "portao_raio" -> {
                    val r = value.filter { it.isDigit() }.toIntOrNull() ?: continue
                    if (protectGateArea && r.coerceIn(MIN_RADIUS, MAX_RADIUS) != homeRadius) { gateAreaSkipped += key; continue }
                    homeRadius = r
                }
                "casa_coordenadas" -> {
                    if (value.isBlank()) {
                        if (protectGateArea && home() != null) { gateAreaSkipped += key; continue }
                        clearHome()
                    } else {
                        val c = parseCoordinates(value) ?: continue
                        val h = home()
                        if (protectGateArea && (h == null || CarLocation.distanceM(h.first, h.second, c.first, c.second) > 5f)) {
                            gateAreaSkipped += key
                            continue
                        }
                        setHome(c.first, c.second)
                    }
                }
                "navegador" -> navApp = value
                "jarvis_numero" -> {
                    // v117 (auditoria SEG2-05): com PIN, o número que recebe os recados só muda com o PIN, como a casa
                    if (protectGateArea && value.filter { it.isDigit() } != jarvisNumber.filter { it.isDigit() }) { gateAreaSkipped += key; continue }
                    if (value.filter { it.isDigit() } != jarvisNumber.filter { it.isDigit() }) noteGateAreaChange("o número do Jarvis do trabalho")
                    jarvisNumber = value
                }
                "jarvis_nome" -> jarvisName = value
                "registro_whatsapp" -> {
                    if (protectGateArea && value.filter { it.isDigit() } != logNumber.filter { it.isDigit() }) { gateAreaSkipped += key; continue }
                    if (value.filter { it.isDigit() } != logNumber.filter { it.isDigit() }) noteGateAreaChange("o número que recebe o registro")
                    logNumber = value
                }
                "registro_nome" -> logName = value
                "whatsapp" -> whatsappApp = value
                "luz" -> lightLines.add(value)
                else -> continue
            }
            done.add(key)
        }
        if (lightLines.isNotEmpty()) lightsText = lightLines.joinToString("\n")
        return done
    }

    companion object {
        /** v112: a versão do esquema das preferências (as migrações de [migrate] rodam uma vez para cada uma). */
        const val SCHEMA = "2"
        /** "a casa", "a casa e o raio", "a casa, o raio e o PIN". */
        internal fun joinWhat(items: List<String>): String =
            if (items.size <= 1) items.joinToString("") else items.dropLast(1).joinToString(", ") + " e " + items.last()

        /**
         * v85: as mesmas preferências do app, para valores novos guardados fora desta classe (cada parte do app usa
         * chaves com o próprio prefixo, ex.: "v85_mapa_..."). Assim várias partes mudam sem mexer neste arquivo.
         */
        fun prefsOf(ctx: Context): android.content.SharedPreferences =
            ctx.applicationContext.getSharedPreferences("carhome", Context.MODE_PRIVATE)

        const val DEFAULT_MODEL = "claude-haiku-5-5"
        const val MIN_RADIUS = 50
        /** v106 (auditoria): até 1 km (era 50 km): longe disso o portão não abre nem fecha sem o liberar de longe com PIN. */
        const val MAX_RADIUS = 1_000
        const val MIN_EVERY_KM = 1_000
        const val MAX_EVERY_KM = 60_000

        /** portao_app, portao_botao, portao_botao_fechar e portao_confirmar são da opção antiga (app do portão na central): são reconhecidas e ignoradas. */
        private val IMPORT_KEYS = listOf(
            "anthropic_key", "modelo", "tuya_regiao", "tuya_client_id", "tuya_secret", "tomtom_chave",
            "portao_id", "portao_codigo", "portao_modo", "portao_sensor", "portao_valor_abrir", "portao_valor_fechar",
            "portao_app", "portao_botao_fechar", "portao_botao", "portao_raio",
            "portao_confirmar", "casa_coordenadas", "navegador", "jarvis_numero", "jarvis_nome", "registro_whatsapp", "registro_nome", "whatsapp", "luz",
        )

        /**
         * Lê "latitude, longitude" como o Google Maps mostra ("1.500000, 2.500000"). Aceita vírgula
         * decimal ("2,8235 -60,6758"). Null se não forem duas coordenadas válidas.
         */
        fun parseCoordinates(text: String): Pair<Double, Double>? {
            val nums = Regex("-?\\d+(?:[.,]\\d+)?").findAll(text).map { it.value.replace(',', '.').toDoubleOrNull() }.toList()
            if (nums.size != 2) return null
            val lat = nums[0] ?: return null
            val lon = nums[1] ?: return null
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)) return null
            return lat to lon
        }
        /** Uma chave conhecida seguida de "=", no começo do texto ou depois de espaço/quebra de linha. */
        private val KEY_RX = Regex("(?i)(?<![^\\s])(" + IMPORT_KEYS.joinToString("|") + ")\\s*=")

        val REGIONS = listOf(
            "Américas Oeste (padrão p/ Brasil)" to "https://openapi.tuyaus.com",
            "Américas Leste" to "https://openapi-ueaz.tuyaus.com",
            "Europa Central" to "https://openapi.tuyaeu.com",
            "Europa Oeste" to "https://openapi-weaz.tuyaeu.com",
            "China" to "https://openapi.tuyacn.com",
            "Índia" to "https://openapi.tuyain.com",
        )

        val NAV_APPS = listOf("Jarvis (a rota no mapa daqui)" to "jarvis", "Waze" to "waze", "Google Maps" to "maps")

        /** Valores de exemplo do config-exemplo.txt ("COLE-...", "DEVICE-ID-...", o número de exemplo). */
        private fun isPlaceholder(v: String): Boolean =
            v.contains("COLE") || v.startsWith("DEVICE-ID") || v.contains("=DEVICE-ID") ||
                v == "Nome=DeviceID" || v == "5500900000000"

        /** Aceita o endereço do data center ou o nome dele (ex.: "Western America", "us", "Américas Oeste"). */
        fun regionUrl(v: String): String {
            val t = v.trim()
            // v106 (auditoria SEG-11): um endereço colado só vale se for um dos data centers da Tuya (a assinatura dos
            // pedidos iria para ele)
            if (t.startsWith("http", ignoreCase = true)) {
                val u = t.trimEnd('/').lowercase()
                return REGIONS.firstOrNull { it.second.equals(u, ignoreCase = true) }?.second ?: REGIONS[0].second
            }
            val k = t.lowercase()
            return when {
                k.contains("east") || k.contains("leste") || k.contains("ueaz") -> REGIONS[1].second
                k.contains("west") && k.contains("europ") || k.contains("weaz") -> REGIONS[3].second
                k.contains("europ") || k == "eu" -> REGIONS[2].second
                k.contains("china") || k == "cn" -> REGIONS[4].second
                k.contains("india") || k.contains("índia") || k == "in" -> REGIONS[5].second
                else -> REGIONS[0].second
            }
        }

        fun parseLights(text: String): List<Light> = text.lines().mapNotNull { raw ->
            val line = raw.trim()
            if (line.isEmpty() || !line.contains('=')) return@mapNotNull null
            val name = line.substringBefore('=').trim()
            val rest = line.substringAfter('=').trim()
            val id = rest.substringBefore(':').trim()
            val code = if (rest.contains(':')) rest.substringAfter(':').trim() else "switch_led"
            if (name.isEmpty() || id.isEmpty()) null else Light(name, id, code.ifBlank { "switch_led" })
        }
    }
}
