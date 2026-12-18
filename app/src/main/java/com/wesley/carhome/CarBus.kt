package com.wesley.carhome

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Contexto entregue às classes do carro. Elas mesmas conferem permissões BYDAUTO_* antes de
 * falar com o serviço do carro (e um app comum não consegue essas permissões); este contexto
 * responde "permitido" só a essas checagens. Quem decide de verdade é o serviço do carro, que
 * aceita o usuário "shell" do ADB, que é como o ajudante roda.
 * `pkg` troca o nome do pacote: no ajudante é "com.android.shell", o dono do usuário shell.
 */
class CarContext(base: Context, private val pkg: String? = null) : ContextWrapper(base) {
    private fun byd(p: String?) = p != null && p.contains("BYDAUTO")

    override fun enforceCallingOrSelfPermission(permission: String, message: String?) {
        if (!byd(permission)) super.enforceCallingOrSelfPermission(permission, message)
    }

    override fun enforceCallingPermission(permission: String, message: String?) {
        if (!byd(permission)) super.enforceCallingPermission(permission, message)
    }

    override fun enforcePermission(permission: String, pid: Int, uid: Int, message: String?) {
        if (!byd(permission)) super.enforcePermission(permission, pid, uid, message)
    }

    override fun checkCallingOrSelfPermission(permission: String): Int =
        if (byd(permission)) PackageManager.PERMISSION_GRANTED else super.checkCallingOrSelfPermission(permission)

    override fun checkCallingPermission(permission: String): Int =
        if (byd(permission)) PackageManager.PERMISSION_GRANTED else super.checkCallingPermission(permission)

    override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
        if (byd(permission)) PackageManager.PERMISSION_GRANTED else super.checkPermission(permission, pid, uid)

    override fun checkSelfPermission(permission: String): Int =
        if (byd(permission)) PackageManager.PERMISSION_GRANTED else super.checkSelfPermission(permission)

    override fun getApplicationContext(): Context = this

    override fun getPackageName(): String = pkg ?: super.getPackageName()

    override fun getOpPackageName(): String = pkg ?: super.getOpPackageName()
}

/**
 * As funções do carro (classes android.hardware.bydauto da central), chamadas por reflexão:
 * ler os dados (bateria, tanque, autonomia, temperatura lá fora, ar, janelas, portas, pneus) e
 * mandar comandos (janelas, ar, porta-malas), sempre lendo de volta para saber se o carro fez.
 *
 * Roda no ajudante ([CarHelper], processo do usuário "shell" aberto pelo ADB da central) e, se ele
 * não abrir, dentro do próprio app (aí o carro costuma recusar). Não usa nada do app (registro,
 * configurações): no ajudante só existe o que vem aqui. Nada é chamado sozinho: só o que o app pede.
 *
 * Posições, em todas as listas: 0 motorista (frente esquerda), 1 passageiro (frente direita),
 * 2 traseira esquerda, 3 traseira direita; nas portas, 4 é o capô e 5 o porta-malas.
 */
class CarBus(private val ctx: Context, private val base: String = BASE) {

    private val instances = HashMap<String, Any>()
    private val failedAt = HashMap<String, Long>()
    private val methods = HashMap<String, Method?>()
    private val consts = HashMap<String, Int?>()
    private val features = HashMap<String, Int?>()

    /** Por que cada parte do carro não abriu, ou o último erro de um método ("ac.start" -> motivo). */
    val problems = LinkedHashMap<String, String>()

    /**
     * v109 (auditoria EST-02): a linha do carro. Com ela, um comando (ar, janelas, porta-malas) roda numa linha própria e só
     * cada chamada ao carro passa pela linha do carro: enquanto o comando espera o carro confirmar, as leituras do painel
     * continuam (antes ficavam paradas na fila até uns 9 s). Todo o estado daqui (instâncias, métodos, problemas) só é mexido
     * na linha do carro. Null (os testes que chamam direto): roda aqui mesmo.
     */
    @Volatile var carThread: Handler? = null

    private fun <T> onCar(work: () -> T): T {
        // v117 (segunda auditoria, EST2-01): o comando passou do prazo do app: o resto dele não é feito
        val deadline = commandDeadline.get()
        if (deadline > 0L && CarHelper.now() > deadline) throw IllegalStateException("o app já tinha desistido do comando")
        val h = carThread ?: return work()
        if (Looper.myLooper() == h.looper) return work()
        val result = java.util.concurrent.atomic.AtomicReference<Any?>()
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val done = java.util.concurrent.CountDownLatch(1)
        // v117 (auditoria EST2-01): a espera estourou: a chamada desiste e não roda mais tarde na fila do carro
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val posted = h.post {
            try {
                if (!cancelled.get()) result.set(work())
            } catch (e: Throwable) {
                error.set(e)
            } finally {
                done.countDown()
            }
        }
        if (!posted) throw IllegalStateException("a linha do carro parou")
        if (!done.await(CALL_WAIT_S, java.util.concurrent.TimeUnit.SECONDS)) {
            cancelled.set(true)
            throw IllegalStateException("o carro não respondeu em $CALL_WAIT_S s")
        }
        error.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }

    // ---------- acesso às classes do carro ----------

    /** A instância de uma parte do carro ("ac", "bodywork"...), ou null (o motivo fica em [problems]). */
    fun device(name: String): Any? = onCar { deviceHere(name) }

    private fun deviceHere(name: String): Any? {
        instances[name]?.let { return it }
        val cls = DEVICES[name] ?: AccLeitor.ACC_DEVICES[name] ?: return null
        failedAt[name]?.let { if (SystemClock.elapsedRealtime() - it < RETRY_MS) return null }
        return try {
            val c = Class.forName(base + cls)
            val inst = c.getMethod("getInstance", Context::class.java).invoke(null, ctx)
            if (inst == null) {
                fail(name, "getInstance não devolveu nada")
                null
            } else {
                instances[name] = inst
                problems.remove(name)
                failedAt.remove(name)
                inst
            }
        } catch (e: ClassNotFoundException) {
            fail(name, "não existe nesta central")
            null
        } catch (e: Throwable) {
            fail(name, describe(e))
            null
        }
    }

    private fun fail(name: String, why: String) {
        problems[name] = why
        failedAt[name] = SystemClock.elapsedRealtime()
    }

    /** Constante (static) de uma classe do carro, pelo nome; `fallback` se ela não existir. */
    fun const(dev: String, field: String, fallback: Int): Int = onCar { constHere(dev, field, fallback) }

    private fun constHere(dev: String, field: String, fallback: Int): Int {
        val key = "$dev.$field"
        if (!consts.containsKey(key)) {
            consts[key] = try {
                (Class.forName(base + DEVICES.getValue(dev)).getField(field).get(null) as? Number)?.toInt()
            } catch (e: Throwable) {
                null
            }
        }
        return consts[key] ?: fallback
    }

    /** Número de uma função do carro pelo nome (em BYDAutoFeatureIds ou nos grupos dentro dela). */
    fun featureId(name: String): Int? = onCar { featureIdHere(name) }

    private fun featureIdHere(name: String): Int? {
        if (!features.containsKey(name)) {
            features[name] = try {
                val root = Class.forName(base + "BYDAutoFeatureIds")
                (listOf(root) + root.declaredClasses).firstNotNullOfOrNull { c ->
                    try {
                        val f = c.getDeclaredField(name)
                        f.isAccessible = true
                        if (Modifier.isStatic(f.modifiers)) (f.get(null) as? Number)?.toInt() else null
                    } catch (e: Throwable) {
                        null
                    }
                }
            } catch (e: Throwable) {
                null
            }
        }
        return features[name]
    }

    private fun method(cls: Class<*>, name: String, n: Int): Method? {
        val key = "${cls.name}#$name/$n"
        if (!methods.containsKey(key)) {
            methods[key] = cls.methods.firstOrNull { m ->
                m.name == name && m.parameterTypes.size == n && m.parameterTypes.all { it == Int::class.javaPrimitiveType } &&
                    !Modifier.isStatic(m.modifiers)
            }
        }
        return methods[key]
    }

    /** Chama `name(args...)` numa parte do carro. Devolve o resultado, ou null (o motivo fica em [problems]). */
    fun call(dev: String, name: String, vararg args: Int): Any? = onCar { callHere(dev, name, *args) }

    private fun callHere(dev: String, name: String, vararg args: Int): Any? {
        val d = device(dev) ?: return null
        val m = method(d.javaClass, name, args.size)
        if (m == null) {
            problems["$dev.$name"] = "não existe neste carro"
            return null
        }
        return try {
            m.invoke(d, *args.toTypedArray()).also { problems.remove("$dev.$name") }
        } catch (e: Throwable) {
            problems["$dev.$name"] = describe(e)
            null
        }
    }

    /** Número lido, sem os valores que o carro usa para "sem leitura". */
    fun int(dev: String, name: String, vararg args: Int): Int? {
        val v = (call(dev, name, *args) as? Number)?.toInt() ?: return null
        return if (v in INVALID) null else v
    }

    fun dbl(dev: String, name: String, vararg args: Int): Double? {
        val v = call(dev, name, *args) as? Number ?: return null
        if (v is Int && v in INVALID) return null
        val d = v.toDouble()
        return if (d.isNaN() || d.isInfinite()) null else d
    }

    /** Código devolvido por um comando (0 ou mais = o carro aceitou; negativo = recusou), ou null. */
    fun code(dev: String, name: String, vararg args: Int): Int? = (call(dev, name, *args) as? Number)?.toInt()

    private fun declared(cls: Class<*>, name: String, vararg types: Class<*>): Method? {
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            try {
                return c.getDeclaredMethod(name, *types).also { it.isAccessible = true }
            } catch (e: NoSuchMethodException) {
            } catch (e: Throwable) {
                return null
            }
            c = c.superclass
        }
        return null
    }

    private fun deviceType(dev: String): Int? = int(dev, "getType") ?: int(dev, "getDevicetype")

    /** Escreve uma função do carro pelo número (o "set" genérico das classes do carro). Devolve o código ou null. */
    fun setFeature(dev: String, id: Int, value: Int): Int? = onCar { setFeatureHere(dev, id, value) }

    private fun setFeatureHere(dev: String, id: Int, value: Int): Int? {
        val d = device(dev) ?: return null
        val type = deviceType(dev) ?: run {
            problems["$dev.set"] = "sem o tipo do aparelho"
            return null
        }
        val i = Int::class.javaPrimitiveType!!
        return try {
            declared(d.javaClass, "set", i, i, i)?.let { return (it.invoke(d, type, id, value) as? Number)?.toInt() }
            declared(d.javaClass, "set", i, IntArray::class.java, IntArray::class.java)?.let {
                return (it.invoke(d, type, intArrayOf(id), intArrayOf(value)) as? Number)?.toInt()
            }
            problems["$dev.set"] = "sem escrita por número neste carro"
            null
        } catch (e: Throwable) {
            problems["$dev.set"] = describe(e)
            null
        }
    }

    // ---------- posições ----------

    private fun windowAreas() = listOf(
        const("bodywork", "BODYWORK_CMD_WINDOW_LEFT_FRONT", 1),
        const("bodywork", "BODYWORK_CMD_WINDOW_RIGHT_FRONT", 2),
        const("bodywork", "BODYWORK_CMD_WINDOW_LEFT_REAR", 3),
        const("bodywork", "BODYWORK_CMD_WINDOW_RIGHT_REAR", 4),
    )

    private fun doorAreas() = listOf(
        const("bodywork", "BODYWORK_CMD_DOOR_LEFT_FRONT", 1),
        const("bodywork", "BODYWORK_CMD_DOOR_RIGHT_FRONT", 2),
        const("bodywork", "BODYWORK_CMD_DOOR_LEFT_REAR", 3),
        const("bodywork", "BODYWORK_CMD_DOOR_RIGHT_REAR", 4),
        const("bodywork", "BODYWORK_CMD_DOOR_HOOD", 5),
        const("bodywork", "BODYWORK_CMD_DOOR_LUGGAGE_DOOR", 6),
    )

    private fun tyreAreas() = listOf(
        const("tyre", "TYRE_COMMAND_AREA_LEFT_FRONT", 1),
        const("tyre", "TYRE_COMMAND_AREA_RIGHT_FRONT", 2),
        const("tyre", "TYRE_COMMAND_AREA_LEFT_REAR", 3),
        const("tyre", "TYRE_COMMAND_AREA_RIGHT_REAR", 4),
    )

    private fun lockAreas() = listOf(
        const("doorlock", "DOOR_LOCK_AREA_LEFT_FRONT", 1),
        const("doorlock", "DOOR_LOCK_AREA_RIGHT_FRONT", 3),
        const("doorlock", "DOOR_LOCK_AREA_LEFT_REAR", 2),
        const("doorlock", "DOOR_LOCK_AREA_RIGHT_REAR", 4),
    )

    private fun gearName(code: Int): String? =
        listOf("P", "R", "N", "D", "S", "M").firstOrNull { const("gearbox", "GEARBOX_AUTO_MODE_$it", Int.MIN_VALUE) == code }

    private fun windowPercents(): List<Int?> = windowAreas().map { int("bodywork", "getWindowOpenPercent", it)?.takeIf { p -> p in 0..100 } }

    // ---------- leitura ----------

    /**
     * Lê o carro. `full = false` lê só o básico (ligado, marcha, velocidade, janelas, portas), que é o
     * que o vigia de "desligou com janela aberta" precisa a cada poucos segundos.
     */
    fun read(full: Boolean): JSONObject {
        val o = JSONObject().put("lido_em", System.currentTimeMillis())
        o.putOpt("energia", int("bodywork", "getPowerLevel")?.takeIf { it in 0..10 })
        o.putOpt("velocidade", dbl("speed", "getCurrentSpeed")?.takeIf { it in 0.0..300.0 })
        int("gearbox", "getGearboxAutoModeType")?.let { g ->
            o.put("marcha_cod", g)
            o.putOpt("marcha", gearName(g))
        }
        o.put("janelas", nullable(windowPercents()))
        o.put("janelas_estado", nullable(windowAreas().map { int("bodywork", "getWindowState", it)?.takeIf { s -> s in 0..10 } }))
        o.put("portas", nullable(doorAreas().map { int("bodywork", "getDoorState", it)?.takeIf { s -> s == 0 || s == 1 } }))
        // motor a combustão: a rotação (0 = desligado). Lida também na leitura rápida, para a janelinha do carro
        // mostrar o motor laranja quando ele liga (no modo HEV ele liga e desliga sozinho).
        engineRpm(o)
        energyMode(o)
        if (full) {
            o.putOpt("bateria", dbl("statistic", "getElecPercentageValue")?.takeIf { it in 0.0..100.0 })
            o.putOpt("tanque", int("statistic", "getFuelPercentageValue")?.takeIf { it in 0..100 })
            o.putOpt("autonomia_eletrica", int("statistic", "getElecDrivingRangeValue")?.takeIf { it in 0..2000 })
            o.putOpt("autonomia_combustivel", int("statistic", "getFuelDrivingRangeValue")?.takeIf { it in 0..3000 })
            o.putOpt("hodometro", (call("statistic", "getTotalMileageValue") as? Number)?.toInt()?.takeIf { it in 0..3_000_000 })
            o.putOpt("consumo_eletrico", dbl("statistic", "getTotalElecConPHMValue")?.takeIf { it > 0.0 && it < 100.0 })
            o.putOpt("consumo_combustivel", dbl("statistic", "getTotalFuelConPHMValue")?.takeIf { it > 0.0 && it < 50.0 })

            val outside = int("ac", "getTemprature", const("ac", "AC_TEMPERATURE_OUT", 4))?.takeIf { it in -40..60 }
                ?: int("instrument", "getOutCarTemperature")?.takeIf { it in -40..60 }
            o.putOpt("fora", outside)
            int("ac", "getAcStartState")?.let { if (it == 0 || it == 1) o.put("ar_ligado", it == const("ac", "AC_POWER_ON", 1)) }
            o.putOpt("ar_temp", int("ac", "getTemprature", const("ac", "AC_TEMPERATURE_MAIN", 1))?.takeIf { it in 10..40 })
            o.putOpt("ar_temp_passageiro", int("ac", "getTemprature", const("ac", "AC_TEMPERATURE_DEPUTY", 2))?.takeIf { it in 10..40 })
            o.putOpt("ar_vento", int("ac", "getAcWindLevel")?.takeIf { it in 0..7 })
            int("ac", "getAcControlMode")?.let { if (it == 0 || it == 1) o.put("ar_auto", it == const("ac", "AC_CTRLMODE_AUTO", 0)) }
            int("ac", "getAcCycleMode")?.let { if (it == 0 || it == 1) o.put("ar_recircula", it == const("ac", "AC_CYCLEMODE_INLOOP", 1)) }
            o.putOpt("ar_unidade", int("ac", "getTemperatureUnit"))

            o.put("pneus", nullable(tyreAreas().map { int("tyre", "getTyrePressureValue", it)?.takeIf { p -> p in 1..1000 } }))
            o.put("pneus_estado", nullable(tyreAreas().map { int("tyre", "getTyrePressureState", it)?.takeIf { s -> s in 0..2 } }))
            o.put("pneus_vazamento", nullable(tyreAreas().map { int("tyre", "getTyreAirLeakState", it)?.takeIf { s -> s in 0..2 } }))
            o.put("travas", nullable(lockAreas().map { int("doorlock", "getDoorLockStatus", it)?.takeIf { s -> s == 1 || s == 2 } }))
            // faróis: 1 = aceso, 0 = apagado (conferido no carro em 11/12, com e sem a luz alta)
            val high = const("light", "LIGHT_HIGH_BEAM", Int.MIN_VALUE)
            if (high != Int.MIN_VALUE) o.putOpt("farol_alto", int("light", "getLightStatus", high))
            val low = const("light", "LIGHT_LOW_BEAM", Int.MIN_VALUE)
            if (low != Int.MIN_VALUE) o.putOpt("farol_baixo", int("light", "getLightStatus", low))
            // o resto do motor e da energia, cru, para o diagnóstico mostrar o que a central informa (12/12)
            o.putOpt("motor_estado", int("engine", "getEngineState"))
            o.putOpt("motor_potencia", int("engine", "getEnginePower"))
            o.putOpt("gerando", int("energy", "getPowerGenerationState"))
            o.putOpt("estado_energia", int("energy", "getEnergyState"))
            o.putOpt("modo_operacao", int("energy", "getOperationMode"))
        }
        if (problems.isNotEmpty()) o.put("problemas", JSONObject(HashMap<String, String>(problems) as Map<*, *>))
        return o
    }

    /**
     * Só o que o painel mostra quase na hora, a cada meio segundo ([CarLive]): ligado, velocidade, marcha, rotação,
     * bateria e tanque, umas seis perguntas ao carro. "ms_carro" é quanto elas levaram, para o registro.
     */
    fun panel(scene: Boolean = false): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val o = JSONObject().put("lido_em", System.currentTimeMillis())
        basics(o)
        engineRpm(o)
        energyMode(o)
        o.putOpt("bateria", dbl("statistic", "getElecPercentageValue")?.takeIf { it in 0.0..100.0 })
        o.putOpt("tanque", int("statistic", "getFuelPercentageValue")?.takeIf { it in 0..100 })
        if (scene) readScene(o)
        o.put("ms_carro", SystemClock.elapsedRealtime() - t0)
        return o
    }

    /**
     * v90: a visão do carro na aba Estrada ("painel cena", só com a aba aberta): o ACC, a posição na faixa e as luzes de
     * trás, nove perguntas a mais (uns 13 ms no carro, pelas capturas de 14/12). O que cada número quer dizer está em [Cena].
     */
    private fun readScene(o: JSONObject) {
        val c = JSONObject()
        for ((key, where) in SCENE) {
            val (dev, name) = where.split('.', limit = 2)
            int(dev, name)?.let { c.put(key, it) }
        }
        // v91: as linhas da faixa que o painel pinta de verde (1 vista, 0 não, 3 cruzando), pelo número da função
        for ((key, name) in SCENE_IDS) acc.feature(name)?.takeIf { it !in INVALID }?.let { c.put(key, it) }
        o.put("cena", c)
    }

    /** Ligado, velocidade e marcha (o começo do painel; v87: também na leitura do ACC). */
    internal fun basics(o: JSONObject) {
        o.putOpt("energia", int("bodywork", "getPowerLevel")?.takeIf { it in 0..10 })
        o.putOpt("velocidade", dbl("speed", "getCurrentSpeed")?.takeIf { it in 0.0..300.0 })
        int("gearbox", "getGearboxAutoModeType")?.let { g ->
            o.put("marcha_cod", g)
            o.putOpt("marcha", gearName(g))
        }
    }

    /** v87: o ACC, a assistência e os sensores (só leitura; veja [AccLeitor]). */
    private val acc by lazy { AccLeitor(this, base) }

    /**
     * A rotação do motor a combustão (0 = desligado). 8191, o maior número que o sinal comporta, quer dizer "o motor
     * não está mandando a rotação": é o que a central dá com o motor parado no modo EV (diagnóstico de 12/12, 19:04,
     * no EV: 8191, e a janelinha mostrava "8.191 rpm", ligado). Vale como desligado. Acima de 7.000, fora isso, não
     * é rotação de verdade: fica sem leitura.
     */
    private fun engineRpm(o: JSONObject) {
        val raw = int("engine", "getEngineSpeed") ?: return
        when {
            raw in 0..ENGINE_RPM_MAX -> o.put("motor_rpm", raw)
            raw == ENGINE_NO_SIGNAL -> {
                o.put("motor_rpm", 0)
                o.put("motor_sem_sinal", true)
            }
        }
    }

    /**
     * O modo de energia (EV ou HEV) e se ele é o EV: no EV o motor a combustão fica parado, então aparece desligado
     * mesmo se a rotação vier estranha. Qual número é o EV vem dos nomes das constantes da própria central
     * (ENERGY_MODE_EV...); sem elas, vai só o número, para o registro.
     */
    private fun energyMode(o: JSONObject) {
        val mode = int("energy", "getEnergyMode") ?: return
        o.put("modo_energia", mode)
        val ev = evModeCodes()
        if (ev.isNotEmpty()) o.put("modo_ev", mode in ev)
    }

    private var evCodes: Set<Int>? = null

    /** Os números do modo EV em getEnergyMode, pelas constantes da classe de energia da central (lidas uma vez). */
    internal fun evModeCodes(): Set<Int> {
        evCodes?.let { return it }
        val found = try {
            Class.forName(base + DEVICES.getValue("energy")).fields
                .filter { f -> Modifier.isStatic(f.modifiers) && f.type == Int::class.javaPrimitiveType && isEvModeName(f.name) }
                .mapNotNull { f -> try { f.getInt(null) } catch (e: Throwable) { null } }
                .filter { it !in INVALID }
                .toSet()
        } catch (e: Throwable) {
            emptySet()
        }
        evCodes = found
        return found
    }

    private fun nullable(values: List<Any?>): JSONArray = JSONArray().apply { values.forEach { put(it ?: JSONObject.NULL) } }

    // ---------- comandos ----------

    /**
     * Janelas. `which` = posições (0..3); `state` = 1 abrir tudo, 2 fechar, 3 parar, 4 até a metade, 5 só
     * uma fresta. Lê antes só para não mandar à toa (fechar a que já está fechada); depois de o carro
     * aceitar, não fica acompanhando: a janela anda sozinha até o ponto.
     */
    fun windows(which: List<Int>, state: Int): JSONObject {
        val areas = windowAreas()
        val before = windowPercents()
        val wanted = which.filter { i ->
            val p = before[i]
            // já está onde foi pedido: não manda (fechar fechada, abrir toda aberta)
            !(p != null && ((state == WIN_CLOSE && p == 0) || (state == WIN_OPEN && p == 100)))
        }
        val r = JSONObject().put("antes", nullable(before))
        if (wanted.isEmpty()) return r.put("ok", true).put("ja_estava", true).put("depois", nullable(before))
        val codes = JSONArray()
        var accepted = false
        if (wanted.size == 4) {
            val c = code("bodywork", "setAllWindowState", state, state, state, state)
            codes.put("todas=" + (c ?: "erro"))
            accepted = c != null && c >= 0
        }
        if (!accepted) {
            for (i in wanted) {
                val c = code("bodywork", "setBodyWindowCtrlState", areas[i], state)
                codes.put("$i=" + (c ?: "erro"))
                if (c != null && c >= 0) accepted = true
                pause(150)
            }
        }
        r.put("codigos", codes).put("pedidas", JSONArray(wanted))
        if (!accepted) return r.put("ok", false).put("erro", "recusado").put("problema", lastProblem("bodywork"))
        return r.put("ok", true)
    }

    /** Janela num ponto exato (0 = fechada, 100 = toda aberta), quando o carro tem essa função; senão o mais perto. */
    fun windowsPercent(which: List<Int>, percent: Int): JSONObject {
        val p = percent.coerceIn(0, 100)
        val ids = which.map { featureId(TARGET_FEATURES[it]) }
        val before = windowPercents()
        if (ids.any { it == null } || which.any { before[it] == null }) {
            val st = nearestState(p)
            return windows(which, st).put("aproximado", st).put("pedido_pct", p)
        }
        // já está no ponto (com folga de 3%): não manda
        if (which.all { kotlin.math.abs((before[it] ?: -100) - p) <= 3 }) {
            return JSONObject().put("ok", true).put("ja_estava", true).put("antes", nullable(before)).put("pedido_pct", p)
        }
        val codes = JSONArray()
        var accepted = false
        for ((k, i) in which.withIndex()) {
            val c = setFeature("bodywork", ids[k]!!, p)
            codes.put("$i=" + (c ?: "erro"))
            if (c != null && c >= 0) accepted = true
        }
        // o ponto pedido fica guardado no carro: apaga logo depois (255 = nenhum pedido), como o app da BYD faz
        pause(300)
        for (k in which.indices) setFeature("bodywork", ids[k]!!, 255)
        val r = JSONObject().put("antes", nullable(before)).put("codigos", codes).put("pedido_pct", p).put("pedidas", JSONArray(which))
        if (!accepted) {
            val st = nearestState(p)
            return windows(which, st).put("aproximado", st).put("pedido_pct", p)
        }
        return r.put("ok", true)
    }

    private fun nearestState(p: Int) = when {
        p <= 5 -> WIN_CLOSE
        p <= 25 -> WIN_VENT
        p <= 70 -> WIN_HALF
        else -> WIN_OPEN
    }

    /** Liga ou desliga o ar. */
    fun acPower(on: Boolean): JSONObject {
        val target = if (on) const("ac", "AC_POWER_ON", 1) else const("ac", "AC_POWER_OFF", 0)
        val before = int("ac", "getAcStartState")
        val r = JSONObject().putOpt("antes", before)
        if (before == target) return r.put("ok", true).put("ja_estava", true)
        val name = if (on) "start" else "stop"
        // origem 0 = botão do painel; se não pegar, origem 1 = comando de voz
        for (source in listOf(0, 1)) {
            val c = code("ac", name, source)
            r.put("codigo_$source", c ?: JSONObject.NULL)
            if (settle(2000) { int("ac", "getAcStartState") == target }) return r.put("ok", true).put("depois", target)
        }
        return r.put("ok", false).putOpt("depois", int("ac", "getAcStartState")).put("problema", lastProblem("ac"))
    }

    /** Temperatura do ar, em graus. `zones` = 1 motorista, 2 passageiro (vazio = motorista, e o passageiro se o ar estiver separado). */
    fun acTemp(celsius: Int, zones: List<Int>): JSONObject {
        val r = JSONObject()
        val unit = int("ac", "getTemperatureUnit")
        if (unit != null && unit == const("ac", "AC_TEMPERATURE_UNIT_OF", 0)) {
            return r.put("ok", false).put("erro", "fahrenheit")
        }
        val min = const("ac", "AC_TEMP_IN_CELSIUS_MIN", 17)
        val max = const("ac", "AC_TEMP_IN_CELSIUS_MAX", 33)
        val t = celsius.coerceIn(min, max)
        r.put("pedido", celsius).put("temperatura", t).put("min", min).put("max", max)
        val main = const("ac", "AC_TEMPERATURE_MAIN", 1)
        val deputy = const("ac", "AC_TEMPERATURE_DEPUTY", 2)
        val list = zones.ifEmpty {
            val separate = int("ac", "getAcTemperatureControlMode") == const("ac", "AC_TEMPCTRL_SEPARATE_ON", 1)
            if (separate) listOf(main, deputy) else listOf(main)
        }
        // com o ar desligado, ligar primeiro (como o botão de temperatura do carro faz)
        if (int("ac", "getAcStartState") == const("ac", "AC_POWER_OFF", 0)) {
            r.put("ligou", acPower(true).optBoolean("ok"))
        }
        var all = true
        for (zone in list) {
            if (int("ac", "getTemprature", zone) == t) continue
            var done = false
            for (source in listOf(0, 1)) {
                val c = code("ac", "setAcTemperature", zone, t, source, const("ac", "AC_TEMPERATURE_UNIT_OC", 1))
                r.put("codigo_${zone}_$source", c ?: JSONObject.NULL)
                if (settle(1800) { int("ac", "getTemprature", zone) == t }) { done = true; break }
                pause(400)
            }
            if (!done) all = false
        }
        r.putOpt("depois", int("ac", "getTemprature", main))
        return if (all) r.put("ok", true) else r.put("ok", false).put("problema", lastProblem("ac"))
    }

    /** Velocidade do ventilador, 1 a 7. */
    fun acFan(level: Int): JSONObject {
        val l = level.coerceIn(1, 7)
        val r = JSONObject().put("nivel", l).putOpt("antes", int("ac", "getAcWindLevel"))
        if (int("ac", "getAcWindLevel") == l) return r.put("ok", true).put("ja_estava", true)
        // a ordem dos números é (origem, nível)
        for (source in listOf(0, 1)) {
            val c = code("ac", "setAcWindLevel", source, l)
            r.put("codigo_$source", c ?: JSONObject.NULL)
            if (settle(1800) { int("ac", "getAcWindLevel") == l }) return r.put("ok", true).put("depois", l)
            pause(300)
        }
        return r.put("ok", false).putOpt("depois", int("ac", "getAcWindLevel")).put("problema", lastProblem("ac"))
    }

    /** Ar no automático. */
    fun acAuto(): JSONObject {
        val auto = const("ac", "AC_CTRLMODE_AUTO", 0)
        val r = JSONObject()
        if (int("ac", "getAcControlMode") == auto) return r.put("ok", true).put("ja_estava", true)
        val c = code("ac", "setAcControlMode", auto, 0)
        r.put("codigo", c ?: JSONObject.NULL)
        if (settle(1800) { int("ac", "getAcControlMode") == auto }) return r.put("ok", true)
        return r.put("ok", false).put("problema", lastProblem("ac"))
    }

    /** Recirculação do ar (true = ar de dentro, false = ar de fora). */
    fun acRecirculate(on: Boolean): JSONObject {
        val target = if (on) const("ac", "AC_CYCLEMODE_INLOOP", 1) else const("ac", "AC_CYCLEMODE_OUTLOOP", 0)
        val r = JSONObject()
        if (int("ac", "getAcCycleMode") == target) return r.put("ok", true).put("ja_estava", true)
        // nem todo carro usa a mesma ordem (valor, origem): tenta as duas e confere
        for ((a, b) in listOf(target to 0, 0 to target)) {
            val c = code("ac", "setAcCycleMode", a, b)
            r.put("codigo_${a}_$b", c ?: JSONObject.NULL)
            if (settle(1800) { int("ac", "getAcCycleMode") == target }) return r.put("ok", true)
            pause(300)
        }
        return r.put("ok", false).put("problema", lastProblem("ac"))
    }

    /** Porta-malas: só com o carro parado (e no P, quando dá para ler a marcha). */
    fun trunk(open: Boolean): JSONObject {
        val r = JSONObject()
        val speed = dbl("speed", "getCurrentSpeed")
        val gear = int("gearbox", "getGearboxAutoModeType")?.let { gearName(it) }
        if (speed == null) return r.put("ok", false).put("erro", "sem_velocidade")
        if (speed > 1.0) return r.put("ok", false).put("erro", "andando").put("velocidade", speed)
        if (gear != null && gear != "P") return r.put("ok", false).put("erro", "fora_do_p").put("marcha", gear)
        val id = TRUNK_FEATURES.firstNotNullOfOrNull { featureId(it) }
            ?: return r.put("ok", false).put("erro", "sem_funcao")
        val luggage = doorAreas()[5]
        val before = int("bodywork", "getDoorState", luggage)
        if (before != null && before == (if (open) 1 else 0)) return r.put("ok", true).put("ja_estava", true)
        val c = setFeature("setting", id, if (open) 1 else 3)
        r.put("codigo", c ?: JSONObject.NULL).putOpt("antes", before)
        if (c == null || c < 0) return r.put("ok", false).put("erro", "recusado").put("problema", lastProblem("setting"))
        return r.put("ok", true)
    }

    private fun lastProblem(dev: String): String? = onCar {
        problems.entries.lastOrNull { it.key == dev || it.key.startsWith("$dev.") }?.let { "${it.key}: ${it.value}" }
    }

    /** Espera até `ms` a condição ficar verdadeira, lendo a cada 250 ms. */
    private fun settle(ms: Long, ok: () -> Boolean): Boolean {
        var left = ms
        while (true) {
            if (ok()) return true
            if (left <= 0) return false
            pause(250)
            left -= 250
        }
    }

    private fun pause(ms: Long) {
        try { Thread.sleep(ms) } catch (e: InterruptedException) { }
    }

    // ---------- diagnóstico ----------

    /** O que esta central tem: cada parte do carro (abriu ou não), os métodos dela e as funções por número. */
    fun catalog(): String {
        val sb = StringBuilder()
        for ((name, cls) in DEVICES) {
            val c = try { Class.forName(base + cls) } catch (e: Throwable) { null }
            if (c == null) {
                sb.append(name).append(": não existe\n")
                continue
            }
            val inst = device(name)
            sb.append(name).append(": ").append(if (inst != null) "abriu" else "NÃO abriu (${problems[name]})").append('\n')
            val ms = c.methods.filter { m ->
                !Modifier.isStatic(m.modifiers) && m.declaringClass != Any::class.java &&
                    (m.name.startsWith("get") || m.name.startsWith("set") || m.name == "start" || m.name == "stop")
            }.map { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")" }.distinct().sorted()
            sb.append("  ").append(ms.joinToString(" ").take(3000)).append('\n')
        }
        try {
            val root = Class.forName(base + "BYDAutoFeatureIds")
            val wanted = Regex("WINDOW|DOOR|TRUNK|LUGGAGE|AC_POWER|AC_TEMP|AC_WIND|OUT_?CAR|TYRE|SEAT_VENT")
            val names = (listOf(root) + root.declaredClasses).flatMap { k ->
                k.declaredFields.filter { Modifier.isStatic(it.modifiers) && wanted.containsMatchIn(it.name) }
                    .map { f -> (if (k == root) "" else k.simpleName + ".") + f.name }
            }
            sb.append("funções por número (").append(names.size).append("): ").append(names.take(160).joinToString(" ")).append('\n')
        } catch (e: Throwable) {
            sb.append("BYDAutoFeatureIds: ").append(describe(e)).append('\n')
        }
        return sb.toString()
    }

    // ---------- pedidos (o mesmo texto vem do app para o ajudante) ----------

    /**
     * Executa um pedido: "ler", "resumo", "painel" (o que a tela mostra a cada meio segundo; "painel cena" traz também
     * o ACC, a faixa e as luzes para a visão do carro, v90), "janelas 0,1 fechar",
     * "janelas 0 pct 30", "ar liga", "ar temp 22", "ar temp 22 1", "ar vento 3", "ar auto", "ar recircula sim",
     * "portamalas abre", "catalogo", "farol" (só a luz alta). Devolve sempre um JSON com "ok".
     * v87, só leitura: "acc [parte.metodo ...]" (ACC e sensores, a cada segundo na captura), "acc_tudo <parte>" e
     * "acc_catalogo" (veja [AccLeitor]).
     */
    fun handle(parts: List<String>): JSONObject {
        val cmd = parts.firstOrNull().orEmpty()
        val a = parts.drop(1)
        return try {
            when (cmd) {
                "ler" -> read(full = true).put("ok", true)
                "resumo" -> read(full = false).put("ok", true)
                "painel" -> panel(scene = "cena" in a).put("ok", true)
                "catalogo" -> JSONObject().put("ok", true).put("texto", catalog())
                "farol" -> highBeam()
                "acc" -> acc.periodic(a)
                "acc_tudo" -> acc.all(a.firstOrNull().orEmpty())
                "acc_catalogo" -> JSONObject().put("ok", true).put("texto", acc.catalog())
                "janelas" -> {
                    val which = a.getOrNull(0).orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 0..3 }.distinct()
                    if (which.isEmpty()) return bad("quais janelas?")
                    val act = a.getOrNull(1).orEmpty()
                    if (act == "pct") windowsPercent(which, a.getOrNull(2)?.toIntOrNull() ?: return bad("porcentagem?"))
                    else windows(which, WINDOW_ACTIONS[act] ?: return bad("ação $act?"))
                }
                "ar" -> when (a.getOrNull(0)) {
                    "liga" -> acPower(true)
                    "desliga" -> acPower(false)
                    "temp" -> acTemp(
                        a.getOrNull(1)?.toIntOrNull() ?: return bad("temperatura?"),
                        a.getOrNull(2).orEmpty().mapNotNull { it.toString().toIntOrNull() }.filter { it == 1 || it == 2 },
                    )
                    "vento" -> acFan(a.getOrNull(1)?.toIntOrNull() ?: return bad("nível?"))
                    "auto" -> acAuto()
                    "recircula" -> acRecirculate(a.getOrNull(1) != "nao")
                    else -> bad("ar o quê?")
                }
                "portamalas" -> trunk(a.getOrNull(0) != "fecha")
                else -> bad("pedido desconhecido: $cmd")
            }
        } catch (e: Throwable) {
            JSONObject().put("ok", false).put("erro", "falha").put("problema", describe(e))
        }
    }

    private fun bad(why: String) = JSONObject().put("ok", false).put("erro", "pedido").put("problema", why)

    /**
     * Só a luz alta (1 = acesa, 0 = apagada; conferido no carro em 11/12), lida várias vezes por segundo
     * enquanto o app espera uma resposta: um sinal de luz alta responde "sim".
     */
    private fun highBeam(): JSONObject {
        val v = highBeamNow() ?: return JSONObject().put("ok", false).put("erro", "sem_farol")
        return JSONObject().put("ok", true).put("farol_alto", v)
    }

    /** A luz alta agora (1 acesa, 0 apagada), ou null se a central não informa. Chame na linha do carro. */
    internal fun highBeamNow(): Int? {
        val high = const("light", "LIGHT_HIGH_BEAM", Int.MIN_VALUE)
        if (high == Int.MIN_VALUE) return null
        return int("light", "getLightStatus", high)
    }

    companion object {
        /**
         * v117 (segunda auditoria, EST2-01): o prazo do comando em andamento nesta linha (relógio desde que a central ligou;
         * 0 = sem prazo). Só a linha dos comandos usa: as leituras do painel não têm prazo aqui.
         */
        val commandDeadline: ThreadLocal<Long> = ThreadLocal.withInitial { 0L }

        const val BASE = "android.hardware.bydauto."

        /** v109: quanto um comando espera por cada chamada ao carro (a linha do carro pode estar numa leitura longa). */
        private const val CALL_WAIT_S = 10L
        private const val RETRY_MS = 60_000L

        const val WIN_OPEN = 1
        const val WIN_CLOSE = 2
        const val WIN_STOP = 3
        const val WIN_HALF = 4
        const val WIN_VENT = 5

        val WINDOW_ACTIONS = mapOf(
            "abrir" to WIN_OPEN, "fechar" to WIN_CLOSE, "parar" to WIN_STOP, "meio" to WIN_HALF, "fresta" to WIN_VENT,
        )

        /** Partes do carro que o Jarvis usa (nome curto -> classe dentro de android.hardware.bydauto). */
        val DEVICES = linkedMapOf(
            "bodywork" to "bodywork.BYDAutoBodyworkDevice",
            "ac" to "ac.BYDAutoAcDevice",
            "statistic" to "statistic.BYDAutoStatisticDevice",
            "speed" to "speed.BYDAutoSpeedDevice",
            "gearbox" to "gearbox.BYDAutoGearboxDevice",
            "tyre" to "tyre.BYDAutoTyreDevice",
            "instrument" to "instrument.BYDAutoInstrumentDevice",
            "doorlock" to "doorlock.BYDAutoDoorLockDevice",
            "setting" to "setting.BYDAutoSettingDevice",
            "light" to "light.BYDAutoLightDevice",
            "engine" to "engine.BYDAutoEngineDevice",
            "energy" to "energy.BYDAutoEnergyDevice",
        )

        /**
         * Nome de constante do modo EV de energia: ENERGY_MODE_EV, ENERGY_MODE_FORCE_EV... (tem ENERGY, MODE e EV
         * sozinho, e não é HEV, combustível, híbrido ou de guardar bateria).
         */
        internal fun isEvModeName(name: String): Boolean {
            val n = name.uppercase()
            return n.contains("ENERGY") && n.contains("MODE") && Regex("(^|_)EV(_|$)").containsMatchIn(n) &&
                !Regex("HEV|FUEL|HYBRID|SAVE|HOLD").containsMatchIn(n)
        }

        /** Rotação mais alta que vale (o motor do King não passa de uns 6.500 rpm). */
        const val ENGINE_RPM_MAX = 7_000

        /** "O motor não está mandando a rotação" (13 bits cheios): parado, como no modo EV. */
        const val ENGINE_NO_SIGNAL = 8191

        /** Valores que o carro devolve para "sem leitura", "não tem" ou "falhou". */
        val INVALID = setOf(-10011, 65535, -2147482645, -2147482646, -2147482647, -2147482648, Int.MIN_VALUE)

        /** v90: o que "painel cena" lê para a visão do carro: a chave no JSON e a parte.função na central. */
        val SCENE = listOf(
            "acc_cor" to "instrument.getACCIndicateLightColor",
            "acc_vel" to "instrument.getAccCruisingSpeedValue",
            "acc_dist" to "instrument.get2in1AccTimeDistance",
            "frente" to "instrument.get2in1AccDistance",
            "faixa" to "instrument.get2in1BodyPosition",
            "seta" to "light.getTurnLightState",
            "pisca" to "light.getTurnLightFlashState",
            "freio" to "light.getStopLightState",
            "re" to "light.getReversingLightState",
        )

        /** v91: o que "painel cena" lê pelo número da função (a central não tem um get... para isso). */
        val SCENE_IDS = listOf(
            "linha_esq" to "ADAS_LEFT_LINE_TRACKING_STATUS",
            "linha_dir" to "ADAS_RIGHT_LINE_TRACKING_STATUS",
        )

        private val TARGET_FEATURES = listOf(
            "BODYWORK_LF_WINDOW_TARGET_POSITION_SET",
            "BODYWORK_RF_WINDOW_TARGET_POSITION_SET",
            "BODYWORK_LR_WINDOW_TARGET_POSITION_SET",
            "BODYWORK_RR_WINDOW_TARGET_POSITION_SET",
        )

        private val TRUNK_FEATURES = listOf("SET_VOICE_CTRL_BACK_DOOR_SET")

        fun describe(e: Throwable): String {
            var c: Throwable = e
            var guard = 0
            while ((c is InvocationTargetException || c is java.lang.reflect.UndeclaredThrowableException) && guard++ < 5) {
                c = c.cause ?: break
            }
            return (c.javaClass.simpleName + ": " + (c.message ?: "")).trim().take(220)
        }
    }
}
