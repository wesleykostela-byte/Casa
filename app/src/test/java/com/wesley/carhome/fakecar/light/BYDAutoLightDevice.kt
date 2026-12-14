package com.wesley.carhome.fakecar.light

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoLightDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1004
    fun getLightStatus(light: Int): Int = when (light) {
        LIGHT_HIGH_BEAM -> FakeCar.highBeam
        LIGHT_LOW_BEAM -> FakeCar.lowBeam
        LIGHT_LEFT_TURN_SIGNAL -> FakeCar.turnLeft
        LIGHT_RIGHT_TURN_SIGNAL -> FakeCar.turnRight
        else -> 0
    }
    fun getTurnLightState(): Int = FakeCar.turnState ?: if (FakeCar.turnLeft == 1) 1 else if (FakeCar.turnRight == 1) 2 else 0
    fun getStopLightState(): Int = if (FakeCar.brake > 0) 1 else 3
    fun getTurnLightFlashState(): Int = FakeCar.flash
    fun getReversingLightState(): Int = FakeCar.reverseLight

    companion object {
        const val LIGHT_LOW_BEAM = 3
        const val LIGHT_HIGH_BEAM = 4
        const val LIGHT_LEFT_TURN_SIGNAL = 6
        const val LIGHT_RIGHT_TURN_SIGNAL = 7
        private var instance: BYDAutoLightDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoLightDevice = instance ?: BYDAutoLightDevice().also { instance = it }
    }
}
