package com.wesley.carhome

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import kotlin.math.roundToInt

/**
 * Quanto o carro roda até abastecer e se dá para chegar em casa (v81). Uma conta só para a aba Estrada, a aba Viagem,
 * a voz e o registro. Na viagem de 13/12 (Cuiabá) a tela disse "280 km de sobra" na saída e "falta combustível"
 * duas horas depois. Três causas:
 *  1. antes de medir 5 litros, a conta usava a autonomia da BYD (868 km com 75% do tanque, 24 km/l);
 *  2. o consumo medido contava como gasolina os km que a bateria carregada na tomada pagou;
 *  3. a distância até em casa era a linha reta vezes 1,3.
 * Agora: o tanque pelo consumo só da gasolina ([Consumo], [Viagem.Trip.fuelKm]); sem medição, um consumo de estrada
 * conservador ([DEFAULT_KML]); a distância pela rota de verdade ([CasaRota]); e "dá para chegar" só com folga de 10%.
 */
object Autonomia {
    /** Sem consumo medido: o King no HEV na estrada, com folga (ele fez uns 19 km/l na viagem de 13/12). */
    const val DEFAULT_KML = 16.0
    private const val LOG_EVERY_MS = 30 * 60_000L

    /** O tanque: quantos km dá, com quantos km/l e se o consumo foi medido ou é o conservador. */
    class Tank(val km: Int, val kmL: Double, val measured: Boolean, val liters: Double)

    fun tank(fuelPct: Int?, real: Consumo.Real?): Tank? {
        val pct = fuelPct ?: return null
        val measured = real?.hevKmL
        val kmL = measured ?: DEFAULT_KML
        val liters = CarState.TANK_L * pct.coerceIn(0, 100) / 100.0
        return Tank((liters * kmL).roundToInt(), kmL, measured != null, liters)
    }

    enum class State { OK, TIGHT, SHORT }

    /** A folga para dizer que dá: 10% da distância, no mínimo 20 km. */
    fun margin(homeKm: Int): Int = maxOf(20, (homeKm * 0.10).roundToInt())

    /** Dá com folga, dá no limite (abasteça no caminho) ou não dá. */
    fun state(rangeKm: Int, homeKm: Int): State = when {
        rangeKm - homeKm >= margin(homeKm) -> State.OK
        rangeKm >= homeKm -> State.TIGHT
        else -> State.SHORT
    }

    /** Tudo junto: o tanque, a bateria, a autonomia total e a casa (null = sem a casa ou sem posição). */
    class Calc(val tank: Tank?, val evKm: Int?, val range: Int?, val home: CasaRota.Est?) {
        val state: State? get() = if (range != null && home != null && home.km > 3) state(range, home.km) else null
    }

    fun calc(ctx: Context, fuelPct: Int?, evRange: Int?, real: Consumo.Real?, withHome: Boolean = true): Calc {
        val t = tank(fuelPct, real)
        val range = if (t == null && evRange == null) null else (t?.km ?: 0) + (evRange ?: 0)
        val home = if (withHome) try { homeEst(ctx) } catch (e: Exception) { null } else null
        return Calc(t, evRange, range, home)
    }

    /**
     * v85: uma posição mais velha que isto não é "onde o carro está" para a conta de casa. Longe de casa o GPS entrega
     * uma posição a cada 10 minutos ou a cada hora (pedido do Wesley, 12/12), e a conta usava a de até uma hora atrás:
     * a 100 km/h, até 100 km de diferença.
     */
    const val FRESH_FIX_MS = 2 * 60_000L

    /**
     * Até em casa pela estrada, de onde o carro está. v85: com a posição velha, pede uma nova (fora da thread da tela, a
     * voz espera até 4 s; na tela, em segundo plano, e ela redesenha quando chegar) e, enquanto não vem, a conta sai
     * como estimativa, com a idade da posição.
     */
    fun homeEst(ctx: Context): CasaRota.Est? {
        val app = ctx.applicationContext
        val home = Config(app).home() ?: return null
        var fix = CarLocation.lastFix(app) ?: return null
        if (fix.ageMs > FRESH_FIX_MS) {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                val fresh = try { CarLocation.fix(app, 4_000L, freshMs = FRESH_FIX_MS) } catch (e: Exception) { null }
                if (fresh != null && fresh.ageMs < fix.ageMs) fix = fresh
            } else {
                CarLocation.refreshSoon(app)
            }
        }
        return homeEstFor(app, home, fix)
    }

    /** A conta de casa para esta posição (separada para os testes): velha, sem perguntar a rota e marcada como estimativa. */
    internal fun homeEstFor(app: Context, home: Pair<Double, Double>, fix: CarLocation.Fix): CasaRota.Est {
        if (fix.ageMs <= FRESH_FIX_MS) return CasaRota.km(app, home, fix.lat, fix.lon)
        val e = CasaRota.km(app, home, fix.lat, fix.lon, canAsk = false)
        return CasaRota.Est(e.km, measured = false, staleMin = (fix.ageMs / 60_000L).toInt())
    }

    /** Para o registro e a voz: a conta inteira, sem posição. */
    fun line(c: Calc, fuelPct: Int?): String {
        val parts = mutableListOf<String>()
        c.tank?.let { t ->
            parts += "tanque ${fuelPct ?: "?"}% (${CarState.dec(t.liters)} L) × ${CarState.dec(t.kmL)} km/l " +
                (if (t.measured) "(medido)" else "(sem medição: estimativa de estrada)") + " = ${CarState.num(t.km)} km"
        } ?: run { parts += "tanque sem leitura" }
        c.evKm?.let { parts += "bateria ${CarState.num(it)} km" }
        val total = c.range?.let { "autonomia ${CarState.num(it)} km" } ?: "autonomia desconhecida"
        val home = c.home?.let { h ->
            "casa a ${CarState.num(h.km)} km " + when {
                h.staleMin != null -> "(estimativa: posição de ${h.staleMin} min atrás)"
                h.measured -> "pela rota"
                else -> "(linha reta × 1,3)"
            }
        }
        val verdict = when (c.state) {
            State.OK -> "sobram ${CarState.num(c.range!! - c.home!!.km)} km"
            State.TIGHT -> "no limite: sobram só ${CarState.num(c.range!! - c.home!!.km)} km"
            State.SHORT -> "faltam ${CarState.num(c.home!!.km - c.range!!)} km"
            null -> null
        }
        return listOfNotNull(parts.joinToString(" + "), total, home, verdict).joinToString("; ")
    }

    /** Para a voz: a frase de "chega em casa?". */
    fun spoken(c: Calc): String? {
        val home = c.home ?: return null
        val range = c.range ?: return null
        if (home.km <= 3) return null
        val how = when {
            home.staleMin != null -> "pela estrada, numa estimativa com a posição de ${home.staleMin} minutos atrás"
            home.measured -> "pela estrada"
            else -> "pela estrada, numa estimativa"
        }
        return when (c.state) {
            State.OK -> "Até em casa são uns ${CarState.num(home.km)} km $how. Dá para chegar sem abastecer, com uns ${CarState.num(range - home.km)} km de sobra."
            State.TIGHT -> "Até em casa são uns ${CarState.num(home.km)} km $how. Está no limite: sobram só uns ${CarState.num(range - home.km)} km, melhor abastecer no caminho."
            else -> "Até em casa são uns ${CarState.num(home.km)} km $how. Não dá sem abastecer: faltam uns ${CarState.num(home.km - range)} km."
        }
    }

    /** A cada 30 minutos com o carro ligado: a conta no registro, para conferir depois da viagem. */
    fun maybeLog(ctx: Context) {
        val app = ctx.applicationContext
        val cfg = Config(app)
        if (!CarBubble.carIsOn) return
        val now = System.currentTimeMillis()
        // (v85: o relógio da central que voltou uma hora não segura a linha por uma hora)
        if (now - cfg.autonomyLoggedAt in 0 until LOG_EVERY_MS) return
        val full = CarLink.full?.takeIf { SystemClock.elapsedRealtime() - it.gotAt < 10 * 60_000L } ?: return
        cfg.autonomyLoggedAt = now
        val real = try { Consumo.real(Viagem.current(app)) } catch (e: Exception) { null }
        val c = calc(app, full.fuel, full.evRange, real)
        Registro.i("autonomia", line(c, full.fuel) + (full.fuelRange?.let { "; a BYD diz ${CarState.num(it)} km no tanque" } ?: ""))
    }
}
