package io.github.trespssr.vagwine.x11

/**
 * Native X11 stacking guard & window switcher backed by `libvagwine_pty.so`.
 *
 * Watches X11 map/configure/WM_TRANSIENT_FOR events on a passive non-WM socket so owned
 * Wine dialogs stay above their owner windows under bare libXlorie without triggering
 * Managed-mode decoration removal.
 */
object NativeX11WindowGuard {
    init {
        System.loadLibrary("vagwine_pty")
    }

    fun start(socketPath: String) {
        nativeStartGuard(socketPath)
    }

    fun stop() {
        nativeStopGuard()
    }

    fun cycleTopWindow(socketPath: String): Boolean = nativeCycleTopWindow(socketPath)

    @JvmStatic
    private external fun nativeStartGuard(socketPath: String)

    @JvmStatic
    private external fun nativeStopGuard()

    @JvmStatic
    private external fun nativeCycleTopWindow(socketPath: String): Boolean
}

internal data class X11StackEntry(
    val win: Long,
    val transientFor: Long,
)

/**
 * Pure reference model of the native C transient stacking pass: raises any viewable window
 * whose `transientFor` owner currently sits above it, iterating shallowest-to-deepest so nested
 * dialog chains (Main -> Options -> Test Result) settle strictly above their owners without cycles.
 */
internal object X11TransientStacking {
    private const val MAX_CHAIN_DEPTH = 8

    fun computeRaises(
        initialBottomToTop: List<X11StackEntry>,
        newlyMappedWin: Long = 0L,
    ): Pair<List<Long>, List<Pair<Long, Long>>> {
        if (initialBottomToTop.size < 2) return initialBottomToTop.map { it.win } to emptyList()
        val order = initialBottomToTop.toMutableList()
        val raises = mutableListOf<Pair<Long, Long>>()
        if (newlyMappedWin != 0L) {
            val mappedIdx = order.indexOfFirst { it.win == newlyMappedWin }
            if (mappedIdx >= 0 && mappedIdx < order.lastIndex) {
                val moved = order.removeAt(mappedIdx)
                order.add(moved)
                raises += newlyMappedWin to 0L
            }
        }
        val depths = IntArray(order.size)
        var maxDepth = 0

        for (i in order.indices) {
            var d = 0
            val visited = mutableListOf(order[i].win)
            var curOwner = order[i].transientFor
            while (curOwner != 0L && d < MAX_CHAIN_DEPTH) {
                if (curOwner in visited) {
                    d = 0
                    break
                }
                val ownerIdx = order.indexOfFirst { it.win == curOwner }
                if (ownerIdx < 0) break
                visited += curOwner
                d++
                curOwner = order[ownerIdx].transientFor
            }
            depths[i] = d
            if (d > maxDepth) maxDepth = d
        }

        if (maxDepth == 0) return order.map { it.win } to raises

        val depthByWin = HashMap<Long, Int>(order.size)
        for (i in order.indices) {
            depthByWin[order[i].win] = depths[i]
        }

        for (d in 1..maxDepth) {
            val tier = order.filter { depthByWin[it.win] == d }.map { it.win }
            val topByOwner = HashMap<Long, Long>()
            for (win in tier) {
                val idx = order.indexOfFirst { it.win == win }
                if (idx < 0) continue
                val ownerWin = order[idx].transientFor
                val preferredSib = topByOwner[ownerWin] ?: ownerWin
                val sibIdx = order.indexOfFirst { it.win == preferredSib }
                    .takeIf { it >= 0 }
                    ?: order.indexOfFirst { it.win == ownerWin }
                if (sibIdx >= 0 && idx < sibIdx) {
                    val sibling = order[sibIdx].win
                    val moved = order.removeAt(idx)
                    order.add(sibIdx, moved)
                    raises += moved.win to sibling
                    topByOwner[ownerWin] = moved.win
                } else if (sibIdx >= 0 && idx > sibIdx) {
                    topByOwner[ownerWin] = order[idx].win
                }
            }
        }
        return order.map { it.win } to raises
    }
}
