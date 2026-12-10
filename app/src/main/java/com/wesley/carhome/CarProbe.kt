package com.wesley.carhome

import android.content.Context
import android.os.Looper
import java.lang.reflect.Modifier

/**
 * Diagnóstico SOMENTE LEITURA das funções internas da BYD (android.hardware.bydauto.*).
 * Lista as classes, os métodos e as constantes que existem neste carro e lê os
 * valores que não precisam de parâmetro (get...()). Não envia nenhum comando ao carro.
 *
 * Roda de dois jeitos:
 *  - dentro do app (permissões de app comum);
 *  - pelo ADB da central, com `app_process`, que dá as permissões do usuário "shell".
 */
object CarProbe {

    private const val BASE = "android.hardware.bydauto."

    private val DEVICES = listOf(
        "bodywork.BYDAutoBodyworkDevice",
        "ac.BYDAutoAcDevice",
        "setting.BYDAutoSettingDevice",
        "light.BYDAutoLightDevice",
        "doorlock.BYDAutoDoorLockDevice",
        "charging.BYDAutoChargingDevice",
        "energy.BYDAutoEnergyDevice",
        "statistic.BYDAutoStatisticDevice",
        "instrument.BYDAutoInstrumentDevice",
        "speed.BYDAutoSpeedDevice",
        "gearbox.BYDAutoGearboxDevice",
        "power.BYDAutoPowerDevice",
        "sensor.BYDAutoSensorDevice",
        "safetybelt.BYDAutoSafetyBeltDevice",
        "adas.BYDAutoADASDevice",
        "multimedia.BYDAutoMultimediaDevice",
        "tyre.BYDAutoTyreDevice",
        "engine.BYDAutoEngineDevice",
        "panorama.BYDAutoPanoramaDevice",
    )

    /** Entrada usada pelo app_process (via ADB). */
    @JvmStatic
    fun main(args: Array<String>) {
        var ctx: Context? = null
        try {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("systemMain").invoke(null)
            ctx = at.getMethod("getSystemContext").invoke(thread) as Context
        } catch (e: Throwable) {
            println("Não consegui o contexto do sistema: ${describe(e)}")
        }
        println(report(ctx))
        System.out.flush()
        System.exit(0)
    }

    fun report(ctx: Context?): String {
        val sb = StringBuilder()
        var found = 0
        for (name in DEVICES) {
            val full = BASE + name
            val cls = try {
                Class.forName(full)
            } catch (e: Throwable) {
                sb.append("\n[ausente] $name (${e.javaClass.simpleName})\n")
                continue
            }
            found++
            sb.append("\n[EXISTE] $name\n")

            // constantes (códigos de comando, estados etc.)
            try {
                val consts = cls.declaredFields
                    .filter { Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers) }
                    .mapNotNull { f ->
                        try {
                            f.isAccessible = true
                            val v = f.get(null)
                            if (v is Number || v is String || v is Boolean) "${f.name}=$v" else null
                        } catch (e: Throwable) { null }
                    }
                    .sorted()
                if (consts.isNotEmpty()) sb.append("  constantes: ").append(consts.joinToString(", ")).append('\n')
            } catch (e: Throwable) {
                sb.append("  constantes: erro ${describe(e)}\n")
            }

            // métodos públicos
            val methods = try {
                cls.declaredMethods.filter { Modifier.isPublic(it.modifiers) }.sortedBy { it.name }
            } catch (e: Throwable) {
                sb.append("  métodos: erro ${describe(e)}\n")
                emptyList()
            }
            for (m in methods) {
                val params = m.parameterTypes.joinToString(", ") { it.simpleName }
                sb.append("  ${m.name}($params): ${m.returnType.simpleName}\n")
            }

            if (ctx == null) continue

            // instância + leitura dos get...() sem parâmetro
            val instance = try {
                cls.getMethod("getInstance", Context::class.java).invoke(null, ctx)
            } catch (e: Throwable) {
                sb.append("  getInstance: FALHOU ${describe(e)}\n")
                null
            }
            if (instance == null) {
                sb.append("  getInstance: sem instância\n")
                continue
            }
            sb.append("  getInstance: OK\n")
            for (m in methods) {
                if (!m.name.startsWith("get") || m.parameterTypes.isNotEmpty()) continue
                if (Modifier.isStatic(m.modifiers)) continue
                val value = try {
                    val v = m.invoke(instance)
                    when (v) {
                        null -> "null"
                        is IntArray -> v.joinToString(prefix = "[", postfix = "]")
                        is DoubleArray -> v.joinToString(prefix = "[", postfix = "]")
                        is Array<*> -> v.joinToString(prefix = "[", postfix = "]")
                        else -> v.toString()
                    }
                } catch (e: Throwable) {
                    "ERRO ${describe(e)}"
                }
                sb.append("    ${m.name}() = ${value.take(200)}\n")
            }
        }
        return "Classes BYD encontradas: $found de ${DEVICES.size}\n$sb"
    }

    private fun describe(e: Throwable): String {
        val cause = e.cause ?: e
        return "${cause.javaClass.simpleName}: ${cause.message ?: ""}".trim()
    }
}
