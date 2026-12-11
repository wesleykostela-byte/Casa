package com.wesley.carhome.fakecar.bodywork

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.BYDAutoFeatureIds
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoBodyworkDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1001

    fun getPowerLevel(): Int = FakeCar.power
    fun getWindowOpenPercent(area: Int): Int = FakeCar.windows.getOrElse(area - 1) { -2147482645 }
    fun getWindowState(area: Int): Int = if (FakeCar.windows.getOrElse(area - 1) { 0 } > 0) 1 else 0
    fun getDoorState(area: Int): Int = FakeCar.doors.getOrElse(area - 1) { 65535 }

    fun setAllWindowState(lf: Int, rf: Int, lr: Int, rr: Int): Int {
        FakeCar.calls += "setAllWindowState($lf,$rf,$lr,$rr)"
        listOf(lf, rf, lr, rr).forEachIndexed { i, s -> move(i, s) }
        return 0
    }

    fun setBodyWindowCtrlState(area: Int, state: Int): Int {
        FakeCar.calls += "setBodyWindowCtrlState($area,$state)"
        move(area - 1, state)
        return 0
    }

    private fun move(i: Int, state: Int) {
        if (FakeCar.windowsStuck) return
        when (state) {
            1 -> FakeCar.windows[i] = 100
            2 -> FakeCar.windows[i] = 0
            4 -> FakeCar.windows[i] = 50
            5 -> FakeCar.windows[i] = 10
        }
    }

    override fun onSet(featureId: Int, value: Int): Int {
        val i = listOf(
            BYDAutoFeatureIds.Bodywork.BODYWORK_LF_WINDOW_TARGET_POSITION_SET,
            BYDAutoFeatureIds.Bodywork.BODYWORK_RF_WINDOW_TARGET_POSITION_SET,
            BYDAutoFeatureIds.Bodywork.BODYWORK_LR_WINDOW_TARGET_POSITION_SET,
            BYDAutoFeatureIds.Bodywork.BODYWORK_RR_WINDOW_TARGET_POSITION_SET,
        ).indexOf(featureId)
        if (i < 0) return -10011
        if (value in 0..100 && !FakeCar.windowsStuck) FakeCar.windows[i] = value
        return 0
    }

    companion object {
        const val BODYWORK_CMD_WINDOW_LEFT_FRONT = 1
        const val BODYWORK_CMD_WINDOW_RIGHT_FRONT = 2
        const val BODYWORK_CMD_WINDOW_LEFT_REAR = 3
        const val BODYWORK_CMD_WINDOW_RIGHT_REAR = 4
        const val BODYWORK_CMD_DOOR_LUGGAGE_DOOR = 6
        private var instance: BYDAutoBodyworkDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoBodyworkDevice {
            FakeCar.check(ctx)
            return instance ?: BYDAutoBodyworkDevice().also { instance = it }
        }
    }
}
