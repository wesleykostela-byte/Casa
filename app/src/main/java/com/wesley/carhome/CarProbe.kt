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
        println(if (args.firstOrNull() == "resumo") summary(ctx) else report(ctx))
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

    /** Permissões da BYD que o app pede (o sistema decide se concede). */
    val PERMISSION_AREAS = listOf(
        "BODYWORK", "AC", "SETTING", "CHARGING", "ENERGY", "STATISTIC", "INSTRUMENT", "SPEED",
        "DOOR_LOCK", "LIGHT", "GEARBOX", "POWER", "SENSOR", "TYRE", "ENGINE", "PANORAMA",
        "MULTIMEDIA", "ADAS", "SAFETY_BELT",
    )

    fun allPermissions(): List<String> = PERMISSION_AREAS.flatMap { a ->
        listOf("COMMON", "GET", "SET").map { "android.permission.BYDAUTO_${a}_$it" }
    }

    /**
     * Resumo curto (cabe numa mensagem): para cada parte do carro, se dá para acessar e
     * alguns valores lidos. Só leitura.
     */
    fun summary(ctx: Context?): String {
        val sb = StringBuilder()
        if (ctx == null) return "sem contexto: não deu para testar o acesso\n"
        for (name in DEVICES) {
            val short = name.substringBefore('.')
            val cls = try { Class.forName(BASE + name) } catch (e: Throwable) { sb.append("$short: ausente\n"); continue }
            val inst = try {
                cls.getMethod("getInstance", Context::class.java).invoke(null, ctx)
            } catch (e: Throwable) {
                sb.append("$short: SEM ACESSO (${describe(e).take(90)})\n"); continue
            }
            if (inst == null) { sb.append("$short: sem instância\n"); continue }
            val values = mutableListOf<String>()
            when (short) {
                "bodywork" -> {
                    for (w in 1..4) values.add("janela$w=" + callInt(inst, "getWindowState", w) + "/" + callInt(inst, "getWindowOpenPercent", w) + "%")
                    values.add("permiteJanela=" + callInt(inst, "getWindowPermitState"))
                    values.add("tipoCarro=" + callInt(inst, "getAutoType"))
                }
                "ac" -> {
                    values.add("ligado=" + callInt(inst, "getAcStartState"))
                    values.add("tempMotorista=" + callInt(inst, "getTemprature", 1))
                    values.add("tempPassageiro=" + callInt(inst, "getTemprature", 2))
                    values.add("tempExterna=" + callInt(inst, "getTemprature", 4))
                    values.add("vento=" + callInt(inst, "getAcWindLevel"))
                    values.add("unidade=" + callInt(inst, "getTemperatureUnit"))
                    values.add("tipoAr=" + callInt(inst, "getAcType"))
                }
                else -> {
                    val wanted = Regex("(?i)elec|percent|mileage|fuel|speed|soc|battery|range|power|temp")
                    val getters = try {
                        cls.declaredMethods.filter {
                            Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) &&
                                it.name.startsWith("get") && it.parameterTypes.isEmpty() && wanted.containsMatchIn(it.name)
                        }.sortedBy { it.name }.take(14)
                    } catch (e: Throwable) { emptyList() }
                    for (m in getters) {
                        val v = try { m.invoke(inst)?.let { if (it is IntArray) it.joinToString("/") else it.toString() } ?: "null" }
                        catch (e: Throwable) { if (describe(e).contains("permission")) "semPermissão" else "erro" }
                        values.add(m.name.removePrefix("get") + "=" + v.take(24))
                    }
                }
            }
            sb.append("$short: OK ").append(values.joinToString(", ")).append('\n')
        }
        return sb.toString()
    }

    private fun callInt(inst: Any, method: String, vararg args: Int): String = try {
        val types = Array<Class<*>>(args.size) { Int::class.javaPrimitiveType!! }
        val boxed = Array<Any>(args.size) { args[it] }
        inst.javaClass.getMethod(method, *types).invoke(inst, *boxed)?.toString() ?: "null"
    } catch (e: Throwable) {
        val d = describe(e)
        if (d.contains("permission")) "semPermissão" else "erro(" + d.take(40) + ")"
    }

    private fun describe(e: Throwable): String {
        val cause = e.cause ?: e
        return "${cause.javaClass.simpleName}: ${cause.message ?: ""}".trim()
    }
}
