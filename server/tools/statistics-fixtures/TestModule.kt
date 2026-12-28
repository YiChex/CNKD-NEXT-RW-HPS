package net.rwhps.server.game.headless.core

/** No game classes on this classpath. Only the surface consumed by StatisticsBridge. */
class AbstractGameModule {
    val room = Room()
    val gameHessData = Sampler()
    val gameFunction = Dispatcher()

    class Room {
        val maps = MapInfo()
        val playerManage = Players()
    }

    class MapInfo {
        val mapName = "fixture"
    }

    class Players {
        val playerAll = this
        fun eachAll(action: (Player) -> Unit) {
            action(Player(0))
            action(Player(1))
        }
    }

    class Player(val index: Int) {
        val team = index
        val name = "AI-$index"
        val isAi = true
        val connectHexID = ""
    }

    class Sampler {
        var snapshot: (IntArray) -> Map<String, Any> = { slots ->
            mapOf("tick" to 1L, "simulationMs" to 16L,
                "players" to slots.map { mapOf("id" to "p$it", "ended" to (it == 1)) })
        }

        fun statisticsSnapshot(slots: IntArray) = snapshot(slots)
    }

    class Dispatcher {
        var submit: (Runnable) -> Boolean = { it.run(); true }
        fun suspendMainThreadOperations(task: Runnable) = submit(task)
    }
}
