package com.adam.photoframe

import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide "is any AirPlay cast active" flag.
 *
 * Casting is per-activity — the Frame, the Library and each album build their own CastController /
 * AirPlay2Caster — so a secondary screen cannot tell from its own caster whether the Frame (or any
 * other screen) is currently casting. Each caster bumps this flag while its session is live, and
 * [IdleReturn] consults it so no screen drifts back to the Frame mid-cast.
 */
object CastState {
    private val active = AtomicInteger(0)

    /** True while at least one caster is streaming. */
    val isCasting: Boolean get() = active.get() > 0

    /** Called by a caster as its session starts (true) or ends (false). Balanced per caster. */
    fun update(on: Boolean) {
        active.updateAndGet { (it + if (on) 1 else -1).coerceAtLeast(0) }
    }
}
