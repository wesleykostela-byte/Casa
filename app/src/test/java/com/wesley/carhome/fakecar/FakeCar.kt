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
    /** v109: o carro aceita ligar e desligar o ar, mas o ar não muda (o comando espera a confirmação até desistir). */
    var acStuck = false
    /** v87: o ACC e a assistência (velocidade programada, distância, faixas, TJA) e os sensores de estacionamento. */
    var accSpeed = 110
    var accDistance = 3
    var lane = 0
    var tja = 0
    var radar = intArrayOf(255, 1200, 800, 255)
    /** v88: setas (1 acesa), pedal do freio e as funções por número (número -> valor) do get genérico. */
    var turnLeft = 0
    var turnRight = 0
    var brake = 0
    var features = HashMap<Int, Int>()
    /**
     * v90, a visão do carro, com os números de verdade do carro: o ícone do ACC (1 branco, 4 verde), a velocidade
     * programada, a distância escolhida (0 a 4), a posição na faixa (1 no meio, 2/3 saindo), a seta (1 apagada, 2/3
     * esquerda, 4/5 direita; null = a seta de antes, por [turnLeft]/[turnRight]), o pisca (6 = alerta) e a ré (1 acesa).
     */
    var accColor = 0
    var accSetSpeed = 110
    var accGap = 0
    var lanePos = 1
    var turnState: Int? = null
    var flash = 1
    var reverseLight = 2
    val calls = mutableListOf<String>()

    fun reset() {
        windows = IntArray(4); doors = IntArray(6); power = 3; speed = 0.0; gear = 1; highBeam = 0; lowBeam = 0; engineRpm = 0; energyMode = 2
        acOn = 0; acTemp = 22; acTempPassenger = 22; fan = 3; mode = 1; cycle = 0; outside = 31; separate = 0
        tempOnlyFromVoice = false; windowsStuck = false; acStuck = false
        accSpeed = 110; accDistance = 3; lane = 0; tja = 0; radar = intArrayOf(255, 1200, 800, 255)
        turnLeft = 0; turnRight = 0; brake = 0; features = HashMap()
        accColor = 0; accSetSpeed = 110; accGap = 0; lanePos = 1; turnState = null; flash = 1; reverseLight = 2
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

    /**
     * O "get" genérico por número (v88), como o da central: devolve um valor com campos públicos (e a hora). Como no
     * carro (catálogo de 14/12), pedido com Integer.class vem "falhou" (-2147482648); com int.class, o valor.
     */
    fun get(ids: IntArray, type: Class<*>): FakeEventValue {
        val v = if (type == Int::class.javaObjectType) -2147482648 else FakeCar.features[ids.firstOrNull() ?: 0] ?: -10011
        return FakeEventValue(v, if (type == Double::class.javaObjectType) 1.5 else 0.0, System.nanoTime())
    }
}

/** O valor de um evento da central, de mentira (v88). */
class FakeEventValue(@JvmField val intValue: Int, @JvmField val doubleValue: Double, @JvmField val timestamp: Long)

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
            const val ADAS_LEFT_LINE_TRACKING_STATUS = 828375052
            const val ADAS_LKS_MODE = 828375054
            const val ADAS_ESP_STATE = 828375100
        }
    }

    class Instrument {
        companion object {
            const val INSTRUMENT_2IN1_ACC_DISTANCE = 592445453
        }
    }

    class Body {
        companion object {
            const val BODYWORK_STEERING_WHEEL_ANGEL = 300941320
        }
    }
}
