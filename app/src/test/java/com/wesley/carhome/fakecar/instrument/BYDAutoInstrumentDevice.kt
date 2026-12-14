package com.wesley.carhome.fakecar.instrument

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

/** O painel de mentira (v87): uns métodos do ACC, um que não é do ACC, um com argumento, um set e um de telefone. */
class BYDAutoInstrumentDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1010

    fun getAccCruisingSpeed(): Int = FakeCar.accSpeed
    fun get2in1AccDistance(): Int = FakeCar.accDistance
    fun getLaneLineState(): Int = FakeCar.lane
    fun getACCIndicateLightColor(): Int = FakeCar.accColor
    fun getAccCruisingSpeedValue(): Int = FakeCar.accSetSpeed
    fun get2in1AccTimeDistance(): Int = FakeCar.accGap
    fun get2in1BodyPosition(): Int = FakeCar.lanePos
    fun getBatteryPercent(): Int = 44
    fun getLineValue(line: Int): Int = line * 10
    fun getCallInfoResult(): String = "Fulano 11 99999-0000"

    fun setAccTarget(v: Int): Int {
        FakeCar.calls += "setAccTarget($v)"
        return 0
    }

    companion object {
        const val ACC_STATE_ON = 1
        const val ACC_STATE_OFF = 0
        private var instance: BYDAutoInstrumentDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoInstrumentDevice = instance ?: BYDAutoInstrumentDevice().also { instance = it }
    }
}
