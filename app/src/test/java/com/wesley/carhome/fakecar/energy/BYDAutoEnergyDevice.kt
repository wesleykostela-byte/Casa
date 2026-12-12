package com.wesley.carhome.fakecar.energy

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

/** Energia: o modo EV ou HEV, com os números nas constantes da classe (como na central). */
class BYDAutoEnergyDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1011
    fun getEnergyMode(): Int = FakeCar.energyMode

    companion object {
        const val ENERGY_MODE_EV = 1
        const val ENERGY_MODE_HEV = 2
        /** Outro grupo com "EV" no nome, que não é o modo de energia: não pode contar como EV. */
        const val OPERATION_MODE_EV_PRIORITY = 2

        private var instance: BYDAutoEnergyDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoEnergyDevice = instance ?: BYDAutoEnergyDevice().also { instance = it }
    }
}
