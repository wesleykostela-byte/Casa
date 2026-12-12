package com.wesley.carhome.fakecar.light

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoLightDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1004
    fun getLightStatus(light: Int): Int = when (light) {
        LIGHT_HIGH_BEAM -> FakeCar.highBeam
        LIGHT_LOW_BEAM -> FakeCar.lowBeam
        else -> 0
    }

    companion object {
        const val LIGHT_LOW_BEAM = 3
        const val LIGHT_HIGH_BEAM = 4
        private var instance: BYDAutoLightDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoLightDevice = instance ?: BYDAutoLightDevice().also { instance = it }
    }
}
