package com.wesley.carhome.fakecar.tyre

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice

class BYDAutoTyreDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1016
    fun getTyrePressureValue(area: Int): Int = intArrayOf(250, 252, 245, 180).getOrElse(area - 1) { -2147482645 }
    fun getTyrePressureState(area: Int): Int = intArrayOf(0, 0, 0, 2).getOrElse(area - 1) { 65535 }
    fun getTyreAirLeakState(area: Int): Int = 0

    companion object {
        const val TYRE_COMMAND_AREA_LEFT_FRONT = 1
        const val TYRE_COMMAND_AREA_RIGHT_FRONT = 2
        const val TYRE_COMMAND_AREA_LEFT_REAR = 3
        const val TYRE_COMMAND_AREA_RIGHT_REAR = 4
        private var instance: BYDAutoTyreDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoTyreDevice = instance ?: BYDAutoTyreDevice().also { instance = it }
    }
}
