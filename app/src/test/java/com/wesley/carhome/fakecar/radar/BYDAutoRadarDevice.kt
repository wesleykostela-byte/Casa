package com.wesley.carhome.fakecar.radar

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

/** Os sensores de estacionamento de mentira (v87). */
class BYDAutoRadarDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1030

    fun getAllRadarObstacleDistances(): IntArray = FakeCar.radar.copyOf()
    fun getAllRadarDistance(): IntArray = FakeCar.radar.copyOf()
    fun getAllRadarProbeStates(): IntArray = IntArray(FakeCar.radar.size) { if (FakeCar.radar[it] < 100) 3 else 1 }
    fun getAllStatus(): IntArray = intArrayOf(0)
    fun getRadarManufacture(): Int = 7
    fun getRadarObstacleDistance(area: Int): Int = FakeCar.radar.getOrElse(area) { 0 }

    companion object {
        private var instance: BYDAutoRadarDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoRadarDevice = instance ?: BYDAutoRadarDevice().also { instance = it }
    }
}
