package com.wesley.carhome.fakecar

import android.content.Context

/**
 * Um carro de mentira para os testes: as mesmas classes e os mesmos nomes de métodos das classes
 * android.hardware.bydauto da central (só o pacote muda), com o estado guardado aqui.
 */
object FakeCar {
    /** Permissão que as classes conferem, como as de verdade (um app comum não tem). */
    const val PERMISSION = "android.permission.BYDAUTO_FAKE_COMMON"

    var windows = IntArray(4)
    var doors = IntArray(6)
    var power = 3
    var speed = 0.0
    var gear = 1
    /** Luz alta e farol baixo: 1 = aceso, 0 = apagado (como a central do King). */
    var highBeam = 0
    var lowBeam = 0
    /** Rotação do motor a combustão (0 = desligado). */
    var engineRpm = 0
    /** Modo de energia: 1 = EV, 2 = HEV (as constantes da classe de energia dizem qual é qual). */
    var energyMode = 2
    var acOn = 0
    var acTemp = 22
    var acTempPassenger = 22
    var fan = 3
    var mode = 1
    var cycle = 0
    var outside = 31
    var separate = 0
    /** O carro só aceita a temperatura vinda do "comando de voz" (origem 1), como alguns modelos. */
    var tempOnlyFromVoice = false
    /** O carro aceita os comandos das janelas, mas elas não se mexem. */
    var windowsStuck = false
    /** v87: o ACC e a assistência (velocidade programada, distância, faixas, TJA) e os sensores de estacionamento. */
    var accSpeed = 110
    var accDistance = 3
    var lane = 0
    var tja = 0
    var radar = intArrayOf(255, 1200, 800, 255)
    val calls = mutableListOf<String>()

    fun reset() {
        windows = IntArray(4); doors = IntArray(6); power = 3; speed = 0.0; gear = 1; highBeam = 0; lowBeam = 0; engineRpm = 0; energyMode = 2
        acOn = 0; acTemp = 22; acTempPassenger = 22; fan = 3; mode = 1; cycle = 0; outside = 31; separate = 0
        tempOnlyFromVoice = false; windowsStuck = false
        accSpeed = 110; accDistance = 3; lane = 0; tja = 0; radar = intArrayOf(255, 1200, 800, 255)
        calls.clear()
    }

    fun check(ctx: Context) = ctx.enforceCallingOrSelfPermission(PERMISSION, "teste")
}

/** A base das classes do carro, com a escrita genérica por número (protegida, como a de verdade). */
abstract class AbsBYDAutoDevice {
    abstract fun getType(): Int

    protected open fun set(deviceType: Int, featureId: Int, value: Int): Int {
        FakeCar.calls += "set($deviceType,$featureId,$value)"
        return onSet(featureId, value)
    }

    protected open fun onSet(featureId: Int, value: Int): Int = -10011
}

/** Os números das funções, em grupos (como na central nova). */
class BYDAutoFeatureIds {
    class Bodywork {
        companion object {
            const val BODYWORK_LF_WINDOW_TARGET_POSITION_SET = 1276219408
            const val BODYWORK_RF_WINDOW_TARGET_POSITION_SET = 1276219424
            const val BODYWORK_LR_WINDOW_TARGET_POSITION_SET = 1276219416
            const val BODYWORK_RR_WINDOW_TARGET_POSITION_SET = 1276219432
        }
    }

    class Setting {
        companion object {
            const val SET_VOICE_CTRL_BACK_DOOR_SET = 1125122080
        }
    }

    class Adas {
        companion object {
            const val ADAS_ACC_TARGET_DISTANCE = 1342177300
            const val ADAS_LANE_LINE_LEFT = 1342177301
        }
    }
}
