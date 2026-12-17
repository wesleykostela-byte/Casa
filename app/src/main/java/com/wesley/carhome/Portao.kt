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

    /** Precisão máxima de uma posição para acionar o portão (o GPS dá 5 a 20 m; a rede, centenas). */
    const val MAX_GATE_ACCURACY_M = 100f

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

    /** Comandos de longe que ainda restam (0 = não está liberado). */
    fun remoteLeft(cfg: Config): Int {
        // v85: vale só até 5 minutos à frente (com o relógio da central voltando, a liberação duraria uma hora a mais)
        val left = cfg.gateRemoteUntil - System.currentTimeMillis()
        return if (left in 1..REMOTE_MS) cfg.gateRemoteLeft.coerceAtLeast(0) else 0
    }

    /**
     * Libera o portão de longe com o PIN cadastrado em Configurações: 2 comandos em 5 minutos. Não aciona
     * nada. Três PINs errados seguidos bloqueiam o liberar de longe por 5 minutos.
     */
    fun unlockRemoteGate(cfg: Config, pin: String): String {
        if (!cfg.hasGatePin()) return "Cadastre um PIN em Configurações, na parte do portão, para poder liberar de longe."
        val now = System.currentTimeMillis()
        if (now < cfg.gatePinLockUntil) {
            return "O liberar de longe está bloqueado por causa de PIN errado. Tente de novo depois das ${Fmt.clock(cfg.gatePinLockUntil)}."
        }
        if (!cfg.checkGatePin(pin)) {
            val fails = cfg.gatePinFails + 1
            Registro.w("portão", "PIN errado ao liberar de longe ($fails seguido(s))")
            if (fails >= 3) {
                cfg.gatePinFails = 0
                cfg.gatePinLockUntil = now + REMOTE_MS
                return "PIN errado. Por segurança, o liberar de longe fica bloqueado por 5 minutos."
            }
            cfg.gatePinFails = fails
            return "PIN errado."
        }
        cfg.gatePinFails = 0
        val until = System.currentTimeMillis() + REMOTE_MS
        cfg.gateRemoteUntil = until
        cfg.gateRemoteLeft = REMOTE_COMMANDS
        Registro.i("portão", "liberado de longe: $REMOTE_COMMANDS comandos até ${Fmt.clock(until)}")
        return "Portão liberado de longe até ${Fmt.clock(until)}: dá para abrir e fechar daqui, dois comandos. Depois ele volta a funcionar só perto de casa."
    }
}
