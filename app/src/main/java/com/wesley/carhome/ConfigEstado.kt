package com.wesley.carhome

/*
 * v112 (auditoria COD-12): o estado do dia a dia que o app guarda (prazos, últimas leituras, posições, avisos já dados). As propriedades continuam sendo lidas como sempre (cfg.x), mas ficam
 * separadas do Config.kt por assunto: o que o usuário escolhe fica no Config.kt; o que o app anota para funcionar fica aqui.
 */

/**
 * Como ler os fins de curso, aprendido com você: "normal" = gate1_fca ligado quer dizer aberto;
 * "invertido" = gate1_fca ligado quer dizer fechado. Vazio = ainda não sabe.
 */
var Config.gateSensorLearned: String
    get() = s("gate_sensor_learned")
    set(v) = put("gate_sensor_learned", v)

/** Se cada fim de curso já foi visto ligado alguma vez (um módulo pode ter só o de fechado funcionando). */
var Config.gateFcaSeen: Boolean
    get() = flag("gate_fca_seen", false)
    set(v) = putFlag("gate_fca_seen", v)

var Config.gateFcfSeen: Boolean
    get() = flag("gate_fcf_seen", false)
    set(v) = putFlag("gate_fcf_seen", v)

/** Quando abriu nesta partida do carro (0 = ainda não; zera ao desligar o carro). */
var Config.autoAppLaunchedAt: Long
    get() = s("auto_app_at").toLongOrNull() ?: 0L
    set(v) = put("auto_app_at", v.toString())

/** Onde a janelinha do carro ficou (arrastada); -1 = o lugar de sempre. */
var Config.carBubbleX: Int
    get() = s("car_bubble_x").toIntOrNull() ?: -1
    set(v) = put("car_bubble_x", v.toString())

var Config.carBubbleY: Int
    get() = s("car_bubble_y").toIntOrNull() ?: -1
    set(v) = put("car_bubble_y", v.toString())

/**
 * Portão marcado à mão na tela ("fechado", "aberto" ou "" = vale o sensor): o módulo nem sempre avisa o fim de
 * curso. Vale até o próximo comando do Jarvis ou até o sensor de fechado mudar ([gateManualFca] = o valor dele
 * na hora da marcação, "true", "false" ou "" se não deu para ler).
 */
var Config.gateManualState: String
    get() = s("gate_manual_state")
    set(v) = put("gate_manual_state", v)

var Config.gateManualAt: Long
    get() = s("gate_manual_at").toLongOrNull() ?: 0L
    set(v) = put("gate_manual_at", v.toString())

var Config.gateManualFca: String
    get() = s("gate_manual_fca")
    set(v) = put("gate_manual_fca", v)

/** Portão liberado de longe (pedido de propósito): até quando vale e quantos comandos ainda restam. */
var Config.gateRemoteUntil: Long
    get() = s("gate_remote_until").toLongOrNull() ?: 0L
    set(v) = put("gate_remote_until", v.toString())

var Config.gateRemoteLeft: Int
    get() = s("gate_remote_left").toIntOrNull() ?: 0
    set(v) = put("gate_remote_left", v.toString())

/** Tentativas erradas seguidas e até quando o liberar de longe fica bloqueado depois de 3 erros. */
var Config.gatePinFails: Int
    get() = s("gate_pin_fails").toIntOrNull() ?: 0
    set(v) = put("gate_pin_fails", v.toString())

/**
 * v117 (segunda auditoria, SEG2-03): quanto falta do bloqueio por PIN errado e quando isso foi anotado, pelo relógio desde
 * que a central ligou (mudar a data e a hora do carro não encurta). Era uma hora de parede ("bloqueado até").
 */
var Config.gatePinLockLeftMs: Long
    get() = s("gate_pin_lock_left").toLongOrNull() ?: 0L
    set(v) = put("gate_pin_lock_left", v.toString())

var Config.gatePinLockMonoAt: Long
    get() = s("gate_pin_lock_mono").toLongOrNull() ?: 0L
    set(v) = put("gate_pin_lock_mono", v.toString())

/** Diagnóstico: o que aconteceu com a última notificação do WhatsApp (só o nome do contato, nunca o texto). */
var Config.lastJarvisEvent: String
    get() = s("last_jarvis_event", "nenhuma notificação do WhatsApp vista ainda")
    set(v) = put("last_jarvis_event", v)

/** O WhatsApp que mostrou notificação por último (é o que está com a conta conectada). */
var Config.whatsappSeen: String
    get() = s("whatsapp_seen")
    set(v) = put("whatsapp_seen", v)

/** Diagnóstico: última tecla física que o app viu. */
var Config.lastKeySeen: String
    get() = s("last_key_seen", "nenhuma tecla vista ainda")
    set(v) = put("last_key_seen", v)

/** Diagnóstico: o que aconteceu na última vez que a voz foi chamada pelo volante. */
var Config.lastWake: String
    get() = s("last_wake", "a voz ainda não foi chamada pelo volante")
    set(v) { put("last_wake", v); Registro.i("janelinha", v) }

/** Diagnóstico: última medição do filtro de voz. */
var Config.lastGate: String
    get() = s("last_gate", "ainda não usado")
    set(v) = put("last_gate", v)

/** Diagnóstico: última conferência do serviço do volante. */
var Config.lastGuard: String
    get() = s("last_guard", "ainda não conferido")
    set(v) = putNow("last_guard", v)

/** Diagnóstico: as últimas conferências do serviço do volante (mais recente em cima). */
var Config.guardLog: String
    get() = s("guard_log", "")
    set(v) = putNow("guard_log", v)

/** Controle para não ficar fechando o app em looping ao destravar o volante. */
var Config.hardResetBoot: Long
    get() = s("hard_reset_boot", "-1").toLongOrNull() ?: -1L
    set(v) = putNow("hard_reset_boot", v.toString())

var Config.hardResetCount: Int
    get() = s("hard_reset_count", "0").toIntOrNull() ?: 0
    set(v) = putNow("hard_reset_count", v.toString())

var Config.hardResetAt: Long
    get() = s("hard_reset_at", "0").toLongOrNull() ?: 0L
    set(v) = putNow("hard_reset_at", v.toString())

/** Versão do app em que as permissões que faltavam já foram pedidas ao ADB. */
var Config.lastAutoGrant: String
    get() = s("last_auto_grant")
    set(v) = put("last_auto_grant", v)

/**
 * Diagnóstico: última leitura da localização do carro (com as coordenadas; aparece só no cabeçalho do registro).
 * Para o registro de cada leitura vai [lastLocationLog], sem as coordenadas.
 */
var Config.lastLocation: String
    get() = s("last_location", "ainda não lida")
    set(v) { put("last_location", v); Registro.i("localização", v) }

/** Guarda a leitura com as coordenadas e anota no registro só [logLine] (sem elas). */
fun Config.saveLocation(full: String, logLine: String) {
    put("last_location", full)
    Registro.i("localização", logLine)
}

/** Guardar no aparelho o mapa de velocidades de Rondônia e Mato Grosso inteiro ([MapaLimites]). */
var Config.limitRegionWanted: Boolean
    get() = flag("limit_region_wanted", true)
    set(v) = putFlag("limit_region_wanted", v)

/** A data do mapa (gerado em, ms) da região já guardada; 0 = nenhuma. */
var Config.limitRegionBuilt: Long
    get() = s("limit_region_built", "0").toLongOrNull() ?: 0L
    set(v) = putNow("limit_region_built", v.toString())

/** A última linha da autonomia no registro (a cada 30 minutos com o carro ligado). */
var Config.autonomyLoggedAt: Long
    get() = s("autonomy_logged_at", "0").toLongOrNull() ?: 0L
    set(v) = putNow("autonomy_logged_at", v.toString())

/** O domingo (18h) do último resumo mandado, para mandar um por semana. */
var Config.weeklySentFor: Long
    get() = s("weekly_sent_for", "0").toLongOrNull() ?: 0L
    set(v) = putNow("weekly_sent_for", v.toString())

/** O dia ("aaaammdd") do último aviso de manutenção: um por dia. */
var Config.maintWarnedDay: String
    get() = s("maint_warned_day")
    set(v) = putNow("maint_warned_day", v)

/** O dia ("aaaammdd") da última saída de casa: uma por dia. */
var Config.departDoneDay: String
    get() = s("depart_done_day")
    set(v) = putNow("depart_done_day", v)

/**
 * A última posição boa do carro com o hodômetro daquela hora, para a trava do portão sem GPS (veja
 * [CarLocation.stillHere]). Fica só no aparelho; nunca vai para o registro.
 */
var Config.savedFix: String
    get() = s("saved_fix")
    set(v) = put("saved_fix", v)

/** O último hodômetro lido, em km (-1 = nenhum ainda). */
var Config.lastOdo: Int
    get() = s("last_odo", "-1").toIntOrNull() ?: -1
    set(v) = put("last_odo", v.toString())

/** Quando o pop-up foi ligado: ele vale até a próxima viagem. */
var Config.carPopupSince: Long
    get() = s("car_popup_since", "0").toLongOrNull() ?: 0L
    set(v) = put("car_popup_since", v.toString())

/** Onde o pop-up ficou (arrastado); -1 = junto da janelinha pequena. */
var Config.carPopupX: Int
    get() = s("car_popup_x").toIntOrNull() ?: -1
    set(v) = put("car_popup_x", v.toString())

var Config.carPopupY: Int
    get() = s("car_popup_y").toIntOrNull() ?: -1
    set(v) = put("car_popup_y", v.toString())

/** Quando foi guardado o último retrato do sistema com o volante parado (no máximo um a cada 30 minutos). */
var Config.wheelSnapshotAt: Long
    get() = s("wheel_snapshot_at", "0").toLongOrNull() ?: 0L
    set(v) = putNow("wheel_snapshot_at", v.toString())

/** Quando o volante foi destravado com o carro desligado pela última vez (no máximo uma vez a cada 10 minutos). */
var Config.wheelCarOffAt: Long
    get() = s("wheel_car_off_at", "0").toLongOrNull() ?: 0L
    set(v) = putNow("wheel_car_off_at", v.toString())

/** A chave do Jarvis em "Desativar inicialização automática" da BYD: versão do app já conferida (veja [InicioAutomatico]). */
var Config.autoStartVersion: String
    get() = s("auto_start_version")
    set(v) = putNow("auto_start_version", v)

/** Tentativas que falharam nesta versão ("versão:quantas"), para não insistir além de 3. */
var Config.autoStartTries: String
    get() = s("auto_start_tries")
    set(v) = putNow("auto_start_tries", v)

/** O resultado da última conferência, com data e hora (vai no cabeçalho do registro). */
var Config.autoStartLast: String
    get() = s("auto_start_last")
    set(v) = putNow("auto_start_last", v)

/** Quando o carro foi desligado (relógio do carro, ms; 0 = ligado), para o "desligado às" do celular. */
var Config.fbOffAt: Long
    get() = s("fb_off_at", "0").toLongOrNull() ?: 0L
    set(v) = putNow("fb_off_at", v.toString())

/** v104: a bateria (%) na hora de desligar; -1 = não sei. Subindo depois disso = carregando na tomada. */
var Config.fbOffBattery: Int
    get() = s("fb_off_battery", "-1").toIntOrNull() ?: -1
    set(v) = putNow("fb_off_battery", v.toString())

/** O último envio para o celular ("enviado às 18:32" ou o erro), para Configurações e o registro. */
var Config.fbStatus: String
    get() = s("fb_status", "ainda não conectado")
    set(v) = put("fb_status", v)

/** v106 (auditoria CEL-02): a hora de desligar guardada é aproximada (a primeira leitura desligada, não o momento). */
var Config.fbOffApprox: Boolean
    get() = flag("fb_off_approx", false)
    set(v) = putFlag("fb_off_approx", v)

/** Quando foi a última abertura (relógio do carro; no máximo uma a cada 20 minutos). */
var Config.introAt: Long
    get() = s("intro_at", "0").toLongOrNull() ?: 0L
    set(v) = put("intro_at", v.toString())

/** Quando foi o último aviso de pneu perdendo pressão aos poucos (no máximo um por dia). */
var Config.leakWarnAt: Long
    get() = s("leak_warn_at", "0").toLongOrNull() ?: 0L
    set(v) = put("leak_warn_at", v.toString())

var Config.fuelWarnAt: Long
    get() = s("fuel_warn_at", "0").toLongOrNull() ?: 0L
    set(v) = put("fuel_warn_at", v.toString())

var Config.tyreWarnAt: Long
    get() = s("tyre_warn_at", "0").toLongOrNull() ?: 0L
    set(v) = put("tyre_warn_at", v.toString())
