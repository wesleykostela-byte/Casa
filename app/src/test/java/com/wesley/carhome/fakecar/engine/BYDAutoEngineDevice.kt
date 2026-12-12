package com.wesley.carhome.fakecar.engine

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoEngineDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1010
    fun getEngineSpeed(): Int = FakeCar.engineRpm

    companion object {
        private var instance: BYDAutoEngineDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoEngineDevice = instance ?: BYDAutoEngineDevice().also { instance = it }
    }
}
