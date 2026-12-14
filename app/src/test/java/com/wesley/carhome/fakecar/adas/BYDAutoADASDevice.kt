package com.wesley.carhome.fakecar.adas

import android.content.Context
import com.wesley.carhome.fakecar.AbsBYDAutoDevice
import com.wesley.carhome.fakecar.FakeCar

/** A assistência de mentira (v87): estados, um que falha, uma lista, um objeto e um set. */
class BYDAutoADASDevice private constructor() : AbsBYDAutoDevice() {
    override fun getType(): Int = 1020

    fun getTJAState(): Int = FakeCar.tja
    fun getLKSMode(): Int = 2
    fun getBroken(): Int = throw IllegalStateException("sem sinal")
    fun getAllStatus(): IntArray = intArrayOf(1, 2, 3)
    fun getCSTData(): DoubleArray = doubleArrayOf(1.5, 12.34567)
    fun getActive(): Boolean = FakeCar.tja > 0
    fun getInterActiveHint(): Hint = Hint(FakeCar.tja, "faixa")

    fun setTJAState(v: Int): Int {
        FakeCar.calls += "setTJAState($v)"
        return 0
    }

    /** Um valor da central como objeto (campos públicos): tem que sair igual a cada leitura, sem o endereço na memória. */
    class Hint(@JvmField val code: Int, @JvmField val text: String)

    companion object {
        private var instance: BYDAutoADASDevice? = null

        @JvmStatic
        fun getInstance(ctx: Context): BYDAutoADASDevice = instance ?: BYDAutoADASDevice().also { instance = it }
    }
}
