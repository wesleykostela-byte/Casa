package com.wesley.carhome

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * v87: o ACC, a assistência ao motorista e os sensores, lidos pelo ajudante ([CarBus]) para a captura ([AccCaptura])
 * e para o diagnóstico do carro. SÓ LEITURA: chama apenas métodos get.../is... sem argumentos das partes do carro de
 * [ACC_DEVICES]. Nunca um set, nunca um método com argumentos, nada que mande comando ao carro.
 *
 * Os nomes vieram do diagnóstico de 14/12 (painel: get2in1AccDistance, getAccCruisingSpeed, getLaneLineState...;
 * assistência: getTJAState, getLKSMode, getBSDState...; sensores de estacionamento: getAllRadarObstacleDistances...).
 * O que cada número quer dizer ainda não se sabe: a captura grava os valores e as mudanças com o carro andando, para
 * descobrir antes de desenhar a tela "tipo Tesla".
 */
class AccLeitor(private val bus: CarBus, private val base: String) {
    private val readers = HashMap<String, List<Method>>()

    /** Métodos que demoraram demais uma vez: não são chamados de novo neste processo (não seguram a fila do carro). */
    private val slow = LinkedHashSet<String>()

    /** Os métodos de leitura de uma parte do carro, por nome (vazio se ela não abriu; tenta de novo depois). */
    internal fun readers(dev: String): List<Method> {
        readers[dev]?.let { return it }
        if (dev !in ACC_DEVICES) return emptyList()
        val d = bus.device(dev) ?: return emptyList()
        val list = try {
            d.javaClass.methods.filter { isReader(it) }.sortedBy { it.name }.distinctBy { it.name }
        } catch (e: Throwable) {
            emptyList()
        }
        readers[dev] = list
        return list
    }

    /** O que a captura lê a cada segundo: o ACC e as faixas do painel, a assistência e, devagar, os sensores de estacionamento. */
    internal fun periodicSet(speedKmh: Double?): List<Pair<String, List<Method>>> {
        val out = ArrayList<Pair<String, List<Method>>>()
        out += "instrument" to readers("instrument").filter { PANEL_ACC.containsMatchIn(it.name) }
        out += "adas" to readers("adas").filter { it.name != "getAllStatus" }
        // v88: seta, pisca-alerta, luz de freio e ré; pedais (o que só aparece por um instante não pega na leitura completa)
        out += "light" to readers("light").filter { it.name in LIGHT_LIVE }
        out += "speed" to readers("speed").filter { it.name in SPEED_LIVE }
        // os sensores de estacionamento só funcionam até uns 10 km/h (manual do King): acima disso não pergunta
        if (speedKmh == null || speedKmh < RADAR_MAX_KMH) {
            out += "radar" to readers("radar").filter { it.name.startsWith("getAll") && it.name != "getAllStatus" }
        }
        return out
    }

    /**
     * "acc [parte.metodo ...]": a leitura de cada segundo, mais os métodos pedidos ([extra], os que a captura viu mudar
     * nas leituras completas). Junto vão energia, velocidade e marcha, como no painel.
     */
    fun periodic(extra: List<String>): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val o = JSONObject().put("lido_em", System.currentTimeMillis())
        bus.basics(o)
        val speed = if (o.has("velocidade")) o.optDouble("velocidade") else null
        val values = JSONObject()
        for ((dev, methods) in periodicSet(speed)) readInto(values, dev, methods)
        val wanted = extra.mapNotNull { k -> k.substringBefore('.', "").takeIf { it.isNotEmpty() }?.let { it to k.substringAfter('.') } }
            .filter { (dev, _) -> dev in ACC_DEVICES }.take(MAX_EXTRA)
        for ((dev, list) in wanted.groupBy({ it.first }, { it.second })) {
            val names = list.toSet()
            readInto(values, dev, readers(dev).filter { it.name in names })
        }
        turnLights(values)
        readFeatures(values)
        o.put("valores", values)
        if (slow.isNotEmpty()) o.put("lentos", JSONArray(slow.toList()))
        return o.put("ms_carro", SystemClock.elapsedRealtime() - t0).put("ok", true)
    }

    /** "acc_tudo <parte>": todos os métodos de leitura de uma parte do carro, com os valores de agora. */
    fun all(dev: String): JSONObject {
        if (dev !in ACC_DEVICES) return JSONObject().put("ok", false).put("erro", "pedido").put("problema", "parte $dev?")
        val t0 = SystemClock.elapsedRealtime()
        val list = readers(dev)
        if (list.isEmpty()) {
            return JSONObject().put("ok", false).put("erro", "sem_parte").put("problema", bus.problems[dev] ?: "não abriu")
        }
        val values = JSONObject()
        readInto(values, dev, list)
        val o = JSONObject().put("ok", true).put("parte", dev).put("valores", values)
        if (slow.isNotEmpty()) o.put("lentos", JSONArray(slow.toList()))
        return o.put("ms_carro", SystemClock.elapsedRealtime() - t0)
    }

    private fun readInto(out: JSONObject, dev: String, methods: List<Method>) {
        val d = bus.device(dev) ?: return
        for (m in methods) {
            val key = "$dev.${m.name}"
            if (key in slow) continue
            val t0 = SystemClock.elapsedRealtime()
            val text = try {
                show(m.invoke(d))
            } catch (e: Throwable) {
                "!" + CarBus.describe(e).substringBefore(':').trim()
            }
            if (SystemClock.elapsedRealtime() - t0 >= SLOW_MS) slow += key
            out.put(key, text)
        }
    }

    /** v88: as setas pela luz (getLightStatus com o número da seta, como a luz alta do "sinal de luz"). */
    private fun turnLights(out: JSONObject) {
        for ((label, name) in TURN_LIGHTS) {
            val key = "light.getLightStatus($label)"
            if (key in slow) continue
            val id = bus.const("light", name, Int.MIN_VALUE)
            if (id == Int.MIN_VALUE) continue
            val t0 = SystemClock.elapsedRealtime()
            out.put(key, show(bus.call("light", "getLightStatus", id)))
            if (SystemClock.elapsedRealtime() - t0 >= SLOW_MS) slow += key
        }
    }

    /**
     * v88: funções por número que nenhum método get... entrega neste carro (as linhas da faixa, o ponto cego, o volante,
     * o giro do carro...), pelo "get" genérico das partes do carro: get(números, tipo). Só leitura. Chave "id.NOME".
     */
    private fun readFeatures(out: JSONObject) {
        for ((dev, names) in FEATURE_PROBES) {
            for (name in names) {
                val key = "id.$name"
                if (key in slow) continue
                val id = bus.featureId(name) ?: continue
                val t0 = SystemClock.elapsedRealtime()
                val text = try {
                    compact(genericGet(dev, id, Int::class.javaObjectType) ?: continue)
                } catch (e: Throwable) {
                    "!" + CarBus.describe(e).substringBefore(':').trim()
                }
                if (SystemClock.elapsedRealtime() - t0 >= SLOW_MS) slow += key
                out.put(key, text)
            }
        }
    }

    /** get(int[], Class) de uma parte do carro (null se ela não abriu ou não tem o método). */
    private fun genericGet(dev: String, id: Int, type: Class<*>): Any? {
        val d = bus.device(dev) ?: return null
        val m = generic.getOrPut(d.javaClass) {
            try { d.javaClass.getMethod("get", IntArray::class.java, Class::class.java) } catch (e: Throwable) { null }
        } ?: return null
        return m.invoke(d, intArrayOf(id), type)
    }

    private val generic = HashMap<Class<*>, Method?>()

    /**
     * Para o catálogo (uma vez por versão): cada função por número lida com cada tipo, e as de valor conhecido ao lado do
     * método get... que já sabemos ler, para descobrir que tipo pedir e que campo da resposta traz o valor.
     */
    private fun featureProbe(sb: StringBuilder) {
        sb.append("# leitura por número (v88)\n")
        for ((dev, name, getter) in CONTROLS) {
            val n = bus.featureId(name) ?: continue
            sb.append("controle ").append(name).append('=').append(n).append(" (").append(dev).append('.').append(getter).append("=")
                .append(show(bus.call(dev, getter))).append("): ")
            sb.append(TYPES.joinToString(" | ") { t -> t.simpleName + "→" + try { show(genericGet(dev, n, t)) } catch (e: Throwable) { "!" + CarBus.describe(e).take(60) } })
            sb.append('\n')
        }
        for ((dev, names) in FEATURE_PROBES) {
            for (name in names) {
                val n = bus.featureId(name)
                if (n == null) {
                    sb.append(name).append(": não existe\n")
                    continue
                }
                sb.append(name).append('=').append(n).append(" (").append(dev).append("): ")
                sb.append(TYPES.joinToString(" | ") { t -> t.simpleName + "→" + try { show(genericGet(dev, n, t)) } catch (e: Throwable) { "!" + CarBus.describe(e).take(60) } })
                sb.append('\n')
            }
        }
        // as classes do valor e do ouvinte genérico (para ouvir os eventos do carro em vez de perguntar a cada segundo)
        for (cls in listOf("BYDAutoEventValue", "IBYDAutoListener", "IBYDAutoEvent", "AbsBYDAutoDevice")) {
            val c = try { Class.forName(base + cls) } catch (e: Throwable) { null }
            if (c == null) {
                sb.append("classe ").append(cls).append(": não existe\n")
                continue
            }
            val fields = try { c.fields.map { f -> (if (Modifier.isStatic(f.modifiers)) "static " else "") + f.type.simpleName + " " + f.name } } catch (e: Throwable) { emptyList() }
            val ms = try { c.methods.filter { it.declaringClass != Any::class.java }.map { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + "):" + m.returnType.simpleName }.distinct().sorted() } catch (e: Throwable) { emptyList() }
            sb.append("classe ").append(cls).append(if (c.isInterface) " (interface)" else "").append(": campos ").append(fields.joinToString(" "))
                .append("; métodos ").append(ms.joinToString(" ")).append('\n')
        }
    }

    /**
     * "acc_catalogo": o que a central tem para o ACC e os sensores, sem chamar nenhum método: cada parte (abriu ou não),
     * todos os métodos com os tipos, as constantes com os valores (o que cada número quer dizer, quando a BYD deixou o
     * nome) e as funções por número com nome de assistência ao motorista.
     */
    fun catalog(): String {
        val sb = StringBuilder()
        for ((name, cls) in ACC_DEVICES) {
            val c = try { Class.forName(base + cls) } catch (e: Throwable) { null }
            if (c == null) {
                sb.append("# ").append(name).append(": não existe\n")
                continue
            }
            val inst = bus.device(name)
            sb.append("# ").append(name).append(" (").append(cls).append("): ")
                .append(if (inst != null) "abriu" else "NÃO abriu (${bus.problems[name]})").append('\n')
            val ms = try {
                c.methods.filter { !Modifier.isStatic(it.modifiers) && it.declaringClass != Any::class.java }
                    .map { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + "):" + m.returnType.simpleName }
                    .distinct().sorted()
            } catch (e: Throwable) {
                emptyList()
            }
            sb.append("métodos (").append(ms.size).append("): ").append(ms.joinToString(" ")).append('\n')
            sb.append("constantes: ").append(constants(c).joinToString(" ")).append('\n')
            // as classes de dentro (às vezes os códigos ficam numa classe interna) e o "ouvinte" da parte, só os nomes
            val inner = try { c.declaredClasses.map { it.simpleName } } catch (e: Throwable) { emptyList() }
            if (inner.isNotEmpty()) sb.append("classes internas: ").append(inner.joinToString(" ")).append('\n')
            val pkg = cls.substringBefore('.')
            val part = cls.substringAfter(".BYDAuto").removeSuffix("Device")
            for (l in listOf("$pkg.AbsBYDAuto${part}Listener", "$pkg.IBYDAuto${part}Listener")) {
                val lc = try { Class.forName(base + l) } catch (e: Throwable) { null } ?: continue
                val lm = lc.declaredMethods.map { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")" }.distinct().sorted()
                sb.append("ouvinte ").append(l).append(": ").append(lm.joinToString(" ")).append('\n')
            }
        }
        try {
            val root = Class.forName(base + "BYDAutoFeatureIds")
            val found = (listOf(root) + root.declaredClasses).flatMap { k ->
                k.declaredFields.filter { Modifier.isStatic(it.modifiers) && ADAS_FEATURES.containsMatchIn(it.name) }.mapNotNull { f ->
                    try {
                        f.isAccessible = true
                        (if (k == root) "" else k.simpleName + ".") + f.name + "=" + f.get(null)
                    } catch (e: Throwable) {
                        null
                    }
                }
            }
            sb.append("funções por número de assistência (").append(found.size).append("): ")
                .append(found.take(MAX_FEATURES).joinToString(" ")).append('\n')
        } catch (e: Throwable) {
            sb.append("BYDAutoFeatureIds: ").append(CarBus.describe(e)).append('\n')
        }
        try {
            featureProbe(sb)
        } catch (e: Throwable) {
            sb.append("leitura por número: ").append(CarBus.describe(e)).append('\n')
        }
        return sb.toString().take(MAX_CATALOG)
    }

    private fun constants(c: Class<*>): List<String> = try {
        c.fields.filter { Modifier.isStatic(it.modifiers) && (it.type == Int::class.javaPrimitiveType || it.type == Double::class.javaPrimitiveType || it.type == Float::class.javaPrimitiveType) }
            .mapNotNull { f -> try { f.name + "=" + show(f.get(null)) } catch (e: Throwable) { null } }
            .sorted()
    } catch (e: Throwable) {
        emptyList()
    }

    companion object {
        /** As partes do carro da captura (nome curto -> classe dentro de android.hardware.bydauto). Nada de posição. */
        val ACC_DEVICES = linkedMapOf(
            "instrument" to "instrument.BYDAutoInstrumentDevice",
            "adas" to "adas.BYDAutoADASDevice",
            "radar" to "radar.BYDAutoRadarDevice",
            "collision" to "collision.BYDAutoCollisionDevice",
            "sensor" to "sensor.BYDAutoSensorDevice",
            "vehicledata" to "vehicledata.BYDAutoVehicleDataDevice",
            "signal" to "signal.BYDAutoSignalDevice",
            "special" to "special.BYDAutoSpecialDevice",
            "light" to "light.BYDAutoLightDevice",
            "speed" to "speed.BYDAutoSpeedDevice",
        )

        /** v88: da luz, a cada segundo: seta, pisca-alerta, luz de freio e ré. */
        internal val LIGHT_LIVE = setOf("getTurnLightState", "getTurnLightFlashState", "getStopLightState", "getDoubleFlashLightState", "getReversingLightState")

        /** v88: os pedais (0 a 100). */
        internal val SPEED_LIVE = setOf("getAccelerateDeepness", "getBrakeDeepness")

        /** v88: as setas pelo número da luz (constantes da parte da luz). */
        internal val TURN_LIGHTS = listOf("seta esquerda" to "LIGHT_LEFT_TURN_SIGNAL", "seta direita" to "LIGHT_RIGHT_TURN_SIGNAL")

        /**
         * v88: funções por número lidas a cada segundo (nomes de BYDAutoFeatureIds no diagnóstico de 14/12): as linhas da
         * faixa, o ponto cego e os alertas, o reconhecimento de placas, o volante e o giro do carro. As de valor conhecido
         * (LKS, distância do ACC) servem de conferência.
         */
        internal val FEATURE_PROBES = linkedMapOf(
            "adas" to listOf(
                "ADAS_LEFT_LINE_TRACKING_STATUS", "ADAS_RIGHT_LINE_TRACKING_STATUS", "ADAS_LANE_OFFSET_KEY",
                "ADAS_BSD_STATE", "ADAS_BSD_STATE_HAL", "ADAS_DOW_WARN_LEFT", "ADAS_DOW_WARN_RIGHT", "ADAS_SDW_STATE",
                "ADAS_ACUTE_WARNING_STATE", "ADAS_VOICE_WARN_STATE", "ADAS_PCW_PRE_WARNING", "ADAS_PCW_LATENT_WARNING",
                "ADAS_AEB_ACTIVE", "ADAS_TJA_ICA_STATE", "ADAS_SLA_STATE_1", "ADAS_SLA_STATE_2",
                "ADAS_SLR_STATUS_5R13V", "ADAS_SLR_STATUS_5R1V_HAL", "ADAS_FCW_LEVEL_STATUS_HAL", "ADAS_LKS_MODE",
            ),
            "instrument" to listOf(
                "INSTRUMENT_DD_LANE_LINE_STATE", "INSTRUMENT_DD_LANE_LINE_COLOR", "INSTRUMENT_DD_DEVIATION_STATE",
                "INSTRUMENT_DD_GAP_DETECTION", "INSTRUMENT_DD_PCW_SAFE_DIST_ALARM_INSTRUCTION", "INSTRUMENT_2IN1_ACC_DISTANCE",
            ),
            "bodywork" to listOf("BODYWORK_STEERING_WHEEL_ANGEL", "BODYWORK_STEERING_WHEEL_SPEED"),
            "sensor" to listOf("SENSOR_YAW_RATE_SIGNAL"),
        )

        /** v88: funções por número com o método get... de valor conhecido (parte, nome, método), para conferir a leitura. */
        internal val CONTROLS = listOf(
            Triple("adas", "ADAS_LKS_MODE", "getLKSMode"),
            Triple("adas", "ADAS_BSD_STATE", "getBSDState"),
            Triple("adas", "ADAS_PCW_STATE", "getPCWState"),
            Triple("instrument", "INSTRUMENT_2IN1_ACC_DISTANCE", "get2in1AccDistance"),
            Triple("instrument", "INSTRUMENT_2IN1_ACC_TIME_DISTANCE", "get2in1AccTimeDistance"),
            Triple("instrument", "INSTRUMENT_DD_ACC_CRUISING_SPEED", "getAccCruisingSpeedValue"),
        )

        /** Os tipos tentados no get genérico (no catálogo). */
        private val TYPES: List<Class<*>> = listOf(
            Int::class.javaObjectType, Int::class.javaPrimitiveType!!, Double::class.javaObjectType, Float::class.javaObjectType,
            IntArray::class.java, ByteArray::class.java,
        )

        /** Campos de hora ou contagem na resposta: mudam a cada leitura sem dizer nada. */
        private val TIME_FIELD = Regex("(?i)time|stamp|seq|elapsed|count")

        /**
         * v88: a resposta de uma função por número, curta: um número fica como está; um objeto, só com os campos que têm
         * alguma coisa (não nulos, não zero, não vazios) e sem os de hora. "{}" = tudo vazio.
         */
        internal fun compact(v: Any?): String {
            if (v == null || v is Number || v is Boolean || v is CharSequence || v.javaClass.isArray) return show(v)
            val fields = try {
                v.javaClass.fields.filter { !Modifier.isStatic(it.modifiers) && !TIME_FIELD.containsMatchIn(it.name) }.sortedBy { it.name }
            } catch (e: Throwable) {
                emptyList()
            }
            if (fields.isEmpty()) return show(v)
            val parts = fields.mapNotNull { f ->
                val x = try { f.get(v) } catch (e: Throwable) { return@mapNotNull null }
                if (empty(x)) null else f.name + "=" + show(x, 1)
            }
            return parts.joinToString(" ", "{", "}")
        }

        private fun empty(x: Any?): Boolean = when (x) {
            null -> true
            is Number -> x.toDouble() == 0.0
            is Boolean -> !x
            is CharSequence -> x.isEmpty()
            is IntArray -> x.isEmpty()
            is ByteArray -> x.isEmpty()
            is DoubleArray -> x.isEmpty()
            is FloatArray -> x.isEmpty()
            is LongArray -> x.isEmpty()
            is Array<*> -> x.isEmpty()
            else -> false
        }

        /** As que a captura lê inteiras de vez em quando (todas as de [ACC_DEVICES]). */
        val FULL_DEVICES: List<String> get() = ACC_DEVICES.keys.toList()

        /** Do painel, a cada segundo: o que tem cara de ACC, piloto, faixa, alvo, distância ou assistência. */
        internal val PANEL_ACC = Regex(
            "Acc|ACC|Cruis|Lane|Line|Gap|Deviation|Target|Front(?!Fog)|Obstacle|Distance|TJA|LKA|LDW|LKS|ICC|AEB|FCW|PCW|BSD|BodyPosition|Spacing|" +
                "Blind|ADAS|Adas|Radar|Assist|Follow|Vehicle|Object|SpeedLimit|TSR|Collision|Steer|Pilot|Hands",
        )

        /** Funções por número com nome de assistência ao motorista (para o catálogo). */
        internal val ADAS_FEATURES = Regex(
            "ACC|ADAS|CRUIS|LANE|LDW|LKA|LKS|TJA|ICC|AEB|FCW|PCW|BSD|RCTA|RCW|DOW|TSR|SLA|ISLC|ELKA|HMA|RADAR|OBSTACLE|TARGET|" +
                "FRONT_CAR|FRONT_VEHICLE|AHEAD|FOLLOW|GAP|DEVIATION|STEER|YAW|PILOT|NOA|COLLISION|LINE_",
        )

        /** Nada que possa ser dado pessoal: posição, chassi, telefone, contas, redes. */
        private val PRIVATE_NAMES = Regex(
            "VIN|Vin[A-Z]|Location|Longitude|Latitude|Gps|GPS|Phone|Call|Contact|Account|User|Imei|IMEI|Imsi|IMSI|Iccid|ICCID|" +
                "Sim[A-Z]|SIM|Mac[A-Z]|MAC|Serial|Bluetooth|Wifi|WiFi|WIFI|Password|CarInfo",
        )

        private val SKIP = setOf("getClass", "getInstance", "getType", "getDevicetype", "getFeatureList", "getGetPermission", "getSetPermission")

        /** Um método que só lê: get.../is... de instância, sem argumentos, que devolve alguma coisa e não é de [PRIVATE_NAMES]. */
        internal fun isReader(m: Method): Boolean {
            if (Modifier.isStatic(m.modifiers) || m.parameterTypes.isNotEmpty()) return false
            if (m.returnType == Void.TYPE || m.declaringClass == Any::class.java) return false
            val n = m.name
            val shape = (n.length > 3 && n.startsWith("get") && n[3].isUpperCaseOrDigit()) ||
                (n.length > 2 && n.startsWith("is") && n[2].isUpperCaseOrDigit())
            return shape && n !in SKIP && !PRIVATE_NAMES.containsMatchIn(n)
        }

        private fun Char.isUpperCaseOrDigit() = isUpperCase() || isDigit()

        /** Acima disso os sensores de estacionamento não são lidos (eles param uns 10 km/h). */
        const val RADAR_MAX_KMH = 20.0

        /** Um método que levou isso uma vez não é chamado de novo (neste processo do ajudante). */
        const val SLOW_MS = 400L

        const val MAX_EXTRA = 40
        private const val MAX_VALUE = 300
        private const val MAX_FEATURES = 1_500
        private const val MAX_CATALOG = 120_000

        private val HASH = Regex("@[0-9a-f]{4,}")
        private val VIN_LIKE = Regex("\\b[A-HJ-NPR-Z0-9]{17}\\b")

        /**
         * Um valor lido, em texto curto e sempre igual para o mesmo valor (para comparar uma leitura com a outra):
         * número, lista, sim/não, texto entre aspas, ou os campos públicos de um objeto da central (sem o endereço na
         * memória, que mudaria a cada leitura).
         */
        internal fun show(v: Any?, depth: Int = 0): String {
            val s = when (v) {
                null -> "null"
                is Boolean, is Int, is Long, is Short, is Byte -> v.toString()
                is Double -> num(v)
                is Float -> num(v.toDouble())
                is Char -> "'$v'"
                is CharSequence -> "\"" + v.toString().replace('\n', ' ').take(80).replace(VIN_LIKE, "<oculto>") + "\""
                is IntArray -> list(v.size) { v[it].toString() }
                is LongArray -> list(v.size) { v[it].toString() }
                is ShortArray -> list(v.size) { v[it].toString() }
                is ByteArray -> "x" + v.take(48).joinToString("") { String.format(Locale.US, "%02x", it) } + if (v.size > 48) "…(${v.size})" else ""
                is FloatArray -> list(v.size) { num(v[it].toDouble()) }
                is DoubleArray -> list(v.size) { num(v[it]) }
                is BooleanArray -> list(v.size) { v[it].toString() }
                is Array<*> -> if (depth >= 2) "[${v.size}]" else list(v.size) { show(v[it], depth + 1) }
                is Collection<*> -> if (depth >= 2) "[${v.size}]" else v.toList().let { l -> list(l.size) { show(l[it], depth + 1) } }
                is Map<*, *> -> if (depth >= 2) "{${v.size}}" else v.entries.take(16).joinToString(" ", "{", "}") { "${it.key}=${show(it.value, depth + 1)}" }
                is Enum<*> -> v.name
                else -> obj(v, depth)
            }
            return if (s.length > MAX_VALUE) s.take(MAX_VALUE) + "…" else s
        }

        /**
         * Lista separada por espaço (não por vírgula): no registro "sem dados pessoais", "3,1200" seria tomado por uma
         * coordenada e apagado.
         */
        private inline fun list(n: Int, item: (Int) -> String): String {
            val shown = minOf(n, 32)
            val sb = StringBuilder("[")
            for (i in 0 until shown) {
                if (i > 0) sb.append(' ')
                sb.append(item(i))
            }
            if (n > shown) sb.append(" …(").append(n).append(')')
            return sb.append(']').toString()
        }

        /** Até 3 casas (com 4 ou mais, o registro "sem dados pessoais" apagaria o número como se fosse coordenada). */
        private fun num(d: Double): String = when {
            d.isNaN() || d.isInfinite() -> d.toString()
            d == Math.rint(d) && Math.abs(d) < 1e15 -> d.toLong().toString()
            else -> String.format(Locale.US, "%.3f", d).trimEnd('0').trimEnd('.')
        }

        /** Um objeto da central (ex.: o valor de um evento): os campos públicos, em ordem de nome. */
        private fun obj(v: Any, depth: Int): String {
            val name = v.javaClass.simpleName.ifBlank { "obj" }
            if (depth >= 2) return name
            val fields = try {
                v.javaClass.fields.filter { !Modifier.isStatic(it.modifiers) }.sortedBy { it.name }
            } catch (e: Throwable) {
                emptyList()
            }
            if (fields.isEmpty()) {
                return try { v.toString().replace(HASH, "").replace('\n', ' ').take(120) } catch (e: Throwable) { name }
            }
            return fields.take(12).joinToString(" ", "$name{", "}") { f ->
                f.name + "=" + try { show(f.get(v), depth + 1) } catch (e: Throwable) { "?" }
            }
        }
    }
}
