package com.wesley.carhome.fakecar.ac

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoAcDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1000

    fun getAcStartState(): Int = FakeCar.acOn
    fun start(source: Int): Int { FakeCar.calls += "start($source)"; if (!FakeCar.acStuck) FakeCar.acOn = 1; return 0 }
    fun stop(source: Int): Int { FakeCar.calls += "stop($source)"; if (!FakeCar.acStuck) FakeCar.acOn = 0; return 0 }

    // o nome tem o erro de digitação, como o de verdade
    fun getTemprature(area: Int): Int = when (area) {
        1 -> FakeCar.acTemp
        2 -> FakeCar.acTempPassenger
        4 -> FakeCar.outside
        else -> 0
    }

    fun setAcTemperature(area: Int, value: Int, source: Int, unit: Int): Int {
        FakeCar.calls += "setAcTemperature($area,$value,$source,$unit)"
        if (unit != 1) return -2147482645
        if (FakeCar.tempOnlyFromVoice && source != 1) return 0
        when (area) {
            1 -> FakeCar.acTemp = value
            2 -> FakeCar.acTempPassenger = value
            0 -> { FakeCar.acTemp = value; FakeCar.acTempPassenger = value }
        }
        return 0
    }

    fun getAcWindLevel(): Int = FakeCar.fan
    fun setAcWindLevel(source: Int, level: Int): Int { FakeCar.calls += "setAcWindLevel($source,$level)"; FakeCar.fan = level; return 0 }
    fun getAcControlMode(): Int = FakeCar.mode
    fun setAcControlMode(value: Int, source: Int): Int { FakeCar.mode = value; return 0 }
    fun getAcCycleMode(): Int = FakeCar.cycle
    fun setAcCycleMode(value: Int, source: Int): Int { FakeCar.cycle = value; return 0 }
    fun getTemperatureUnit(): Int = 1
    fun getAcTemperatureControlMode(): Int = FakeCar.separate

    companion object {
        const val AC_TEMPERATURE_MAIN = 1
        const val AC_TEMPERATURE_DEPUTY = 2
        const val AC_TEMPERATURE_OUT = 4
        const val AC_POWER_ON = 1
        const val AC_POWER_OFF = 0
        const val AC_TEMPERATURE_UNIT_OC = 1
        const val AC_TEMPERATURE_UNIT_OF = 0
        const val AC_TEMP_IN_CELSIUS_MIN = 17
        const val AC_TEMP_IN_CELSIUS_MAX = 33
        private var instance: BYDAutoAcDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoAcDevice {
            FakeCar.check(ctx)
            return instance ?: BYDAutoAcDevice().also { instance = it }
        }
    }
}
