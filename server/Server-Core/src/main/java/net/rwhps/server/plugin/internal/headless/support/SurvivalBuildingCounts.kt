package net.rwhps.server.plugin.internal.headless.support

import java.util.IdentityHashMap

/**
 * One game-thread scan, never retained across updates. The human total uses the
 * configured slots. A binding must instead match the exact live native team object.
 */
internal class SurvivalBuildingCounts<T : Any>(private val humanSlots: Set<Int>) {
    private val byOwner = IdentityHashMap<T, Int>()
    var humanTotal = 0
        private set

    fun record(owner: T, slot: Int) {
        byOwner[owner] = count(owner) + 1
        if (slot in humanSlots) humanTotal++
    }

    fun count(owner: T?): Int = if (owner == null) 0 else byOwner[owner] ?: 0
}
