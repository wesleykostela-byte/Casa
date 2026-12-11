package com.wesley.carhome.fakecar.setting

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.BYDAutoFeatureIds
import com.wesley.carhome.fakecar.FakeCar

class BYDAutoSettingDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1023

    override fun onSet(featureId: Int, value: Int): Int {
        if (featureId != BYDAutoFeatureIds.Setting.SET_VOICE_CTRL_BACK_DOOR_SET) return -10011
        when (value) {
            1 -> FakeCar.doors[5] = 1
            3 -> FakeCar.doors[5] = 0
        }
        return 0
    }

    companion object {
        private var instance: BYDAutoSettingDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoSettingDevice {
            FakeCar.check(ctx)
            return instance ?: BYDAutoSettingDevice().also { instance = it }
        }
    }
}
