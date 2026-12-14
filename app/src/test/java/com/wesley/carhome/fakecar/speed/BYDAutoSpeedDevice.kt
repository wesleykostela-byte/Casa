package com.wesley.carhome.fakecar.speed

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoSpeedDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1006
    fun getCurrentSpeed(): Double = FakeCar.speed
    fun getBrakeDeepness(): Int = FakeCar.brake
    fun getAccelerateDeepness(): Int = 0

    companion object {
        private var instance: BYDAutoSpeedDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoSpeedDevice = instance ?: BYDAutoSpeedDevice().also { instance = it }
    }
}
