package com.wesley.carhome.fakecar.statistic

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice

class BYDAutoStatisticDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1014
    fun getElecPercentageValue(): Double = 80.4
    fun getFuelPercentageValue(): Int = 62
    fun getElecDrivingRangeValue(): Int = 85
    fun getFuelDrivingRangeValue(): Int = 540
    fun getTotalMileageValue(): Int = 12345
    fun getTotalElecConPHMValue(): Double = 15.2
    // "sem leitura", como o carro responde quando não tem o dado
    fun getTotalFuelConPHMValue(): Int = 65535

    companion object {
        private var instance: BYDAutoStatisticDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoStatisticDevice = instance ?: BYDAutoStatisticDevice().also { instance = it }
    }
}
