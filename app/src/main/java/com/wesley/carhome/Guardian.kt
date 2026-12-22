package com.wesley.carhome

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * v106 (auditoria SEG-09): o aviso de "destravado" (o app fechado e reaberto à força pelo próprio Jarvis, no ADB). Fica
 * num receptor só dele, que exige a permissão DUMP: o shell do ADB tem, os apps comuns não. Antes chegava pelo
 * [BootReceiver], aberto a qualquer app (outro app podia fazer o Jarvis fechar e voltar em sequência).
 */
class ReligarReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        BootReceiver.handle(context, intent, fromShell = true)
    }
}

/** Recebe o aviso de que a central terminou de ligar (e o de app atualizado). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // v113 (lint UnsafeProtectedBroadcastReceiver): sem ação, ou com uma ação que este receptor não espera, não faz nada
        // (o [handle] confere de novo, com as regras de cada aviso)
        val action = intent?.action ?: return
        if (reasonFor(action, context.packageName, fromShell = false) == null) return
        handle(context, intent, fromShell = false)
    }

    companion object {
        fun handle(context: Context, intent: Intent?, fromShell: Boolean) {
        try {
            // Antes de a central "desbloquear" o armazenamento, o app não consegue nem ler as
            // configurações; o aviso de carro ligado chega de novo logo depois.
            val um = context.getSystemService(Context.USER_SERVICE) as android.os.UserManager
            if (!um.isUserUnlocked) return
            val action = intent?.action.orEmpty()
            // v85: só os avisos esperados; qualquer outro (o receptor é aberto a outros apps) não vale como carro ligado
            val reason = reasonFor(action, context.packageName, fromShell) ?: return
            if (reason == CLOCK) {
                // v85: anotado (antes era ignorado), uma linha curta: o relógio da central pula (12 e 13/12). Continua
                // conferindo o volante, como antes (em 12/12, 17:12, foi assim que ele foi religado)
                // v86: só a mudança de verdade (o Registro confere o relógio e o fuso e escreve uma linha, se mudou)
                Registro.checkClock()
                KeepAlive.start(context, reason)
                return
            }
            if (reason == CAR_ON) {
                // v85: o mesmo ligar chega por mais de um aviso (BOOT_COMPLETED e QUICKBOOT): conta uma vez só por minuto
                val now = SystemClock.elapsedRealtime()
                val prefs = Config.prefsOf(context)
                val last = prefs.getLong(KEY_CAR_ON, 0L)
                if (duplicateCarOn(last, now)) return
                prefs.edit().putLong(KEY_CAR_ON, now).commit()
            }
            // v74: na partida, se o volante já estava pronto (destravado com o carro desligado), fica anotado
            val ready = reason == CAR_ON && WhatsAppSender.isRunning()
            KeepAlive.log(context, "aviso do sistema: $reason" + if (ready) " (volante já pronto)" else "")
            // viagem nova: o volante pode ser destravado de novo (a central não reinicia entre viagens)
            if (reason == CAR_ON) KeepAlive.newTrip(context)
            // v121: o sistema avisou que o carro ligou: os dois sinais de luz já começam a ser vistos (sem esperar a primeira
            // leitura do vigia); se o carro ainda não responder, o vigia dos sinais tenta de novo em poucos segundos
            if (reason == CAR_ON) FlashWatch.carOn = true
            KeepAlive.start(context, reason)
            // uma posição já na partida (v74): o app pode não fechar mais na partida, e em viagem a posição só entra
            // nas contas a cada hora
            if (reason == CAR_ON) CarLocation.onCarStart(context)
            // v125: o Tailscale (a VPN de casa, para a câmera fora de casa) liga junto com o carro
            if (reason == CAR_ON) try { TailscaleVpn.ensure(context, "o carro ligou") } catch (e: Exception) { }
            // v128: e o portão pela TV de casa: tenta já, sem esperar a próxima tentativa
            if (reason == CAR_ON) try { PortaoCasa.ensure(context, Config(context)); PortaoCasa.wake() } catch (e: Exception) { }
            // v106 (auditoria EST-07): o vigia lê devagar com o carro desligado; na partida, confere já
            if (reason == CAR_ON) try { CarWatch.checkNow(context) } catch (e: Exception) { }
            // a voz carrega uns 20 s depois de o carro ligar ou de o volante destravar (v73): na partida de 13/12 ela só
            // carregou quando a janelinha foi chamada e levou 9 s. Se o Jarvis fechar para destravar antes disso, nada
            // se perde: o aviso de "destravado" da nova abertura agenda de novo.
            if (reason == CAR_ON || reason == "destravado") LocalTts.warmUpLater(context, 20_000L)
            // a BYD liga de novo a inicialização automática do Jarvis a cada atualização (v74): o Jarvis desliga sozinho
            if (reason == "app atualizado") InicioAutomatico.afterUpdate(context)
            // e, se ficou pendente (carro andando na hora), tenta de novo uns 40 s depois da partida, parado
            if (reason == CAR_ON) InicioAutomatico.afterCarStart(context)
        } catch (e: Throwable) {
            // v118 (auditoria EST-06, que ficou pela metade): o aviso de carro ligado falhou: fica anotado
            try { Falhas.anota("aviso do sistema", e) } catch (x: Throwable) { }
        }
        }

        const val CAR_ON = "carro ligado"
        private const val CLOCK = "relógio ajustado"
        private const val KEY_CAR_ON = "v85_serv_carro_ligado_em"
        /** Dois avisos de carro ligado dentro deste tempo são o mesmo ligar (v85). */
        const val SAME_CAR_ON_MS = 60_000L

        /**
         * O que cada aviso quer dizer; null = aviso que não é nosso (ignorado). v85: o LOCKED_BOOT_COMPLETED não conta: com
         * a central já desbloqueada ele vem junto do BOOT_COMPLETED (era um segundo "carro ligado", que gastava a
         * segunda tentativa da chave da BYD na hora).
         */
        internal fun reasonFor(action: String, pkg: String, fromShell: Boolean = false): String? = when (action) {
            Intent.ACTION_BOOT_COMPLETED, "android.intent.action.QUICKBOOT_POWERON" -> CAR_ON
            Intent.ACTION_MY_PACKAGE_REPLACED -> "app atualizado"
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> CLOCK
            // v106: só pelo [ReligarReceiver] (protegido); pelo receptor aberto, outro app não faz o Jarvis "destravar"
            "$pkg.RELIGAR" -> if (fromShell) "destravado" else null
            else -> null
        }

        /** Um "carro ligado" [now] é repetição do de [last] (os dois pelo relógio desde que a central ligou)? */
        internal fun duplicateCarOn(last: Long, now: Long): Boolean = KeepAlive.recentWithin(last, now, SAME_CAR_ON_MS)
    }
}
