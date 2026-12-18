package com.wesley.carhome

import kotlin.math.roundToInt

/**
 * v112 (auditoria COD-10): a trava do portão, fora do Brain: quando ele pode ser acionado (a casa salva, a distância, a
 * precisão da posição, o "liberado de longe") e o PIN do liberar de longe. O Brain continua mandando o comando e acompanhando
 * o sensor; a decisão fica aqui, testada caso a caso (veja PortaoTest).
 */
object Portao {
    /** Quanto tempo e quantos comandos vale a liberação de longe (abrir para alguém e fechar depois). */
    const val REMOTE_MS = 5 * 60_000L
    const val REMOTE_COMMANDS = 2

    /**
     * Precisão máxima de uma posição para acionar o portão (o GPS dá 5 a 20 m; a rede, centenas).
     * v117 (auditoria COD2-01): o mesmo limite da posição do portão ([CarLocation.GATE_ACCURACY_M]); eram dois (50 e 100 m).
     */
    const val MAX_GATE_ACCURACY_M = CarLocation.GATE_ACCURACY_M

    /** v106 (auditoria COD-03): o que a trava do portão decidiu. [say] é a frase do "não" (null = pode acionar). */
    internal data class GateVerdict(val say: String?, val remote: Boolean, val log: String, val warn: Boolean) {
        val allowed: Boolean get() = say == null
    }

    /**
     * v106 (auditoria COD-03): "posso acionar o portão?", sem GPS nem configurações aqui dentro (dá para testar todos os
     * casos). [home] é a casa salva (null = não salva), [fix] a posição para o portão (null = sem sinal), [radius] o raio
     * em metros e [left] quantos comandos de longe ainda restam (0 = não está liberado de longe).
     */
    internal fun gateDecision(
        close: Boolean,
        home: Pair<Double, Double>?,
        fix: CarLocation.Fix?,
        radius: Int,
        left: Int,
        until: String = "",
    ): GateVerdict {
        val verb = if (close) "fechei" else "abri"
        val what = if (close) "fechar" else "abrir"
        // v106 (auditoria): sem a casa salva o portão ficava liberado de qualquer distância; agora fica travado (falha
        // fechado), a não ser liberado de longe com o PIN
        if (home == null) {
            if (left > 0) return GateVerdict(null, true, "sem a casa salva, mas liberado de longe: $what", false)
            return GateVerdict(
                "Não $verb o portão: a casa não está salva em Configurações, então ele fica travado. " +
                    "Salve a casa, ou toque em Liberar de longe e digite o PIN.",
                false, "não acionei: a casa não está salva (sem ela não dá para saber a distância)", true,
            )
        }
        val d = fix?.let { CarLocation.distanceM(home.first, home.second, it.lat, it.lon) }
        // liberado de longe (de propósito, pela tela ou pela voz): vale sem olhar a distância
        if (left > 0 && (d == null || d > radius)) {
            return GateVerdict(null, true, "longe de casa, mas liberado de longe: $what ($left comando(s)$until)", false)
        }
        if (fix == null || d == null) {
            return GateVerdict(
                "Não $verb o portão: estou sem sinal de GPS e não dá para saber se você está perto de casa. " +
                    "Por segurança, ele fica travado. Se precisar mesmo, toque em Liberar de longe, embaixo dos botões do portão, e digite o PIN.",
                false, "não acionei: sem sinal de GPS e sem como saber se o carro está em casa", true,
            )
        }
        // v85: uma posição imprecisa (rede de celular ou Wi-Fi, centenas de metros) não libera o portão: o centro dela
        // pode cair perto de casa com o carro longe
        val vague = fix.accuracy > MAX_GATE_ACCURACY_M
        val log = "distância de casa: ${d.roundToInt()} m (limite $radius m; posição de ${fix.ageMs / 1000} s atrás, " +
            "precisão ${fix.accuracy.roundToInt()} m, ${fix.provider})" +
            (if (vague) ": posição imprecisa, não aciono" else if (d > radius) ": não aciono" else "")
        if (vague) {
            return GateVerdict(
                "Não $verb o portão: a posição do carro está imprecisa agora (uns ${fix.accuracy.roundToInt()} metros) e não dá " +
                    "para ter certeza de que você está perto de casa. Tente de novo em instantes.",
                false, log, false,
            )
        }
        if (d <= radius) return GateVerdict(null, false, log, false)
        return GateVerdict(
            "Não $verb o portão: você está a ${Fmt.spokenDistance(d)} de casa, e por segurança ele só " +
                "${if (close) "fecha" else "abre"} a até ${Fmt.spokenDistance(radius.toFloat())}. " +
                "Se precisar mesmo, toque em Liberar de longe, embaixo dos botões do portão, e digite o PIN: aí ele abre e fecha daqui por 5 minutos.",
            false, log, false,
        )
    }

    /**
     * v117 (segunda auditoria, COD2-01): a linha da trava para a tela principal, pela mesma regra do [gateDecision]: o
     * texto e se os botões ficam travados (com o "Liberar de longe" à mostra). Antes a tela tinha a regra antiga: sem a
     * casa salva deixava os botões acesos e escondia o "Liberar de longe", e o toque respondia que ia travado.
     */
    internal fun screenLine(home: Pair<Double, Double>?, fix: CarLocation.Fix?, radius: Int): Pair<String, Boolean> {
        if (home == null) return "Sem a casa salva em Configurações, o portão fica travado." to true
        if (fix == null) return "Sem sinal de GPS: o portão fica travado até a posição voltar." to true
        val d = CarLocation.distanceM(home.first, home.second, fix.lat, fix.lon)
        if (fix.accuracy > MAX_GATE_ACCURACY_M) return "Posição imprecisa agora: o portão fica travado até ela melhorar." to true
        if (d <= radius) return "A ${Fmt.shortDistance(d)} de casa." to false
        return "A ${Fmt.shortDistance(d)} de casa. Abre e fecha só a até ${Fmt.shortDistance(radius.toFloat())}." to true
    }

    /** Comandos de longe que ainda restam (0 = não está liberado). */
    fun remoteLeft(cfg: Config): Int {
        // v85: vale só até 5 minutos à frente (com o relógio da central voltando, a liberação duraria uma hora a mais)
        val left = cfg.gateRemoteUntil - System.currentTimeMillis()
        return if (left in 1..REMOTE_MS) cfg.gateRemoteLeft.coerceAtLeast(0) else 0
    }

    /**
     * Libera o portão de longe com o PIN cadastrado em Configurações: 2 comandos em 5 minutos. Não aciona nada.
     * v117: os PINs errados seguem [checkPin] (o bloqueio cresce a cada 3 erros).
     */
    fun unlockRemoteGate(cfg: Config, pin: String): String {
        if (!cfg.hasGatePin()) return "Cadastre um PIN em Configurações, na parte do portão, para poder liberar de longe."
        val r = checkPin(cfg, pin, "liberar de longe")
        if (!r.ok) return r.say ?: "PIN errado."
        val until = System.currentTimeMillis() + REMOTE_MS
        cfg.gateRemoteUntil = until
        cfg.gateRemoteLeft = REMOTE_COMMANDS
        Registro.i("portão", "liberado de longe: $REMOTE_COMMANDS comandos até ${Fmt.clock(until)}")
        return "Portão liberado de longe até ${Fmt.clock(until)}: dá para abrir e fechar daqui, dois comandos. Depois ele volta a funcionar só perto de casa."
    }

    // ---------- v117 (segunda auditoria, SEG2-03): o PIN errado ----------

    /** Erros seguidos antes de cada bloqueio. */
    const val PIN_TRIES = 3

    /** O bloqueio cresce a cada 3 erros seguidos (5 min, 15 min, 1 h e depois 24 h); a conta só zera quando o PIN acerta. */
    internal val PIN_LOCK_STEPS_MS = longArrayOf(5 * 60_000L, 15 * 60_000L, 60 * 60_000L, 24 * 60 * 60_000L)

    /** O PIN novo precisa de pelo menos 6 números (o que já está cadastrado continua valendo). */
    const val PIN_MIN_DIGITS = 6

    /** O bloqueio depois de [fails] erros seguidos (0 = não bloqueia agora). */
    internal fun pinLockFor(fails: Int): Long =
        if (fails <= 0 || fails % PIN_TRIES != 0) 0L else PIN_LOCK_STEPS_MS[minOf(fails / PIN_TRIES - 1, PIN_LOCK_STEPS_MS.size - 1)]

    /**
     * Quanto falta do bloqueio [left], anotado em [at] (relógio desde que a central ligou). Se esse relógio voltou (a
     * central reiniciou), o tempo desligada não conta: falta o mesmo.
     */
    internal fun lockLeft(left: Long, at: Long, nowMono: Long): Long = when {
        left <= 0L -> 0L
        nowMono < at -> left
        else -> (left - (nowMono - at)).coerceAtLeast(0L)
    }

    /** Quanto falta do bloqueio agora (0 = livre). Depois de a central reiniciar, recomeça a contar daqui. */
    fun pinLockLeftMs(cfg: Config, nowMono: Long = android.os.SystemClock.elapsedRealtime()): Long {
        val left = cfg.gatePinLockLeftMs
        if (left <= 0L) return 0L
        val at = cfg.gatePinLockMonoAt
        val r = lockLeft(left, at, nowMono)
        when {
            r == 0L -> cfg.gatePinLockLeftMs = 0L
            nowMono < at -> cfg.gatePinLockMonoAt = nowMono
        }
        return r
    }

    /** "5 minutos", "1 hora", "24 horas" (arredondado para cima). */
    internal fun waitText(ms: Long): String {
        val min = ((ms + 59_999L) / 60_000L).coerceAtLeast(1L)
        if (min < 60L) return if (min == 1L) "1 minuto" else "$min minutos"
        val h = (min + 59L) / 60L
        return if (h == 1L) "1 hora" else "$h horas"
    }

    /** O resultado de um PIN digitado. [say] é a frase para a tela (null quando o PIN está certo). */
    internal data class PinCheck(val ok: Boolean, val say: String?)

    /**
     * Confere o PIN do portão, para o liberar de longe e para as Configurações (antes cada tela contava os erros do seu
     * jeito, e o bloqueio era sempre de 5 minutos, pelo relógio da central, que dá para adiantar). [what] vai para o
     * registro. A cada bloqueio, o celular é avisado.
     */
    internal fun checkPin(cfg: Config, pin: String, what: String, nowMono: Long = android.os.SystemClock.elapsedRealtime()): PinCheck {
        val lock = pinLockLeftMs(cfg, nowMono)
        if (lock > 0L) return PinCheck(false, "O PIN está bloqueado por causa de erros. Tente de novo daqui a ${waitText(lock)}.")
        if (cfg.checkGatePin(pin)) {
            cfg.gatePinFails = 0
            return PinCheck(true, null)
        }
        val fails = cfg.gatePinFails + 1
        cfg.gatePinFails = fails
        Registro.w("portão", "PIN errado ($what; $fails seguido(s))")
        val wait = pinLockFor(fails)
        if (wait == 0L) return PinCheck(false, "PIN errado.")
        cfg.gatePinLockLeftMs = wait
        cfg.gatePinLockMonoAt = nowMono
        try { cfg.noteSecurity("o PIN do portão foi digitado errado $fails vezes seguidas") } catch (e: Exception) { }
        return PinCheck(false, "PIN errado. Por segurança, o PIN fica bloqueado por ${waitText(wait)}.")
    }
}
