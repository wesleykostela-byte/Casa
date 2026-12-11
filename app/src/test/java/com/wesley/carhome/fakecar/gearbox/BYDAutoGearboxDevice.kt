package com.wesley.carhome.fakecar.gearbox

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoGearboxDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1012
    fun getGearboxAutoModeType(): Int = FakeCar.gear

    companion object {
        const val GEARBOX_AUTO_MODE_P = 1
        const val GEARBOX_AUTO_MODE_R = 2
        const val GEARBOX_AUTO_MODE_N = 3
        const val GEARBOX_AUTO_MODE_D = 4
        private var instance: BYDAutoGearboxDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoGearboxDevice = instance ?: BYDAutoGearboxDevice().also { instance = it }
    }
}
