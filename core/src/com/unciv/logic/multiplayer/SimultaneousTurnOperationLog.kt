package com.unciv.logic.multiplayer

/**
 * Records the operations applied to one client's live game state in application order.
 * Local operations are applied before they are uploaded; peer operations are applied when the
 * server feed delivers them. Diffing the turn-start save against a replay of this complete list
 * therefore detects only state changes that were never recorded, not changes made by other players.
 */
class SimultaneousTurnOperationLog(private val playerId: String) {
    private val operations = ArrayList<SimultaneousTurnOperation>()
    private val localSequences = HashSet<Long>()

    fun restore(operations: List<SimultaneousTurnOperation>) {
        synchronized(this) {
            this.operations.clear()
            this.operations.addAll(operations)
            localSequences.clear()
            for (operation in operations) {
                if (operation.playerId == playerId) localSequences.add(operation.sequence)
            }
        }
    }

    fun recordLocal(operations: List<SimultaneousTurnOperation>) {
        if (operations.isEmpty()) return
        synchronized(this) {
            this.operations.addAll(operations)
            for (operation in operations) {
                if (operation.playerId == playerId) localSequences.add(operation.sequence)
            }
        }
    }

    fun isAppliedLocally(operation: SimultaneousTurnOperation): Boolean =
        operation.playerId == playerId && synchronized(this) { operation.sequence in localSequences }

    fun recordApplied(operation: SimultaneousTurnOperation) {
        synchronized(this) {
            operations.add(operation)
            if (operation.playerId == playerId) localSequences.add(operation.sequence)
        }
    }

    fun snapshot(): List<SimultaneousTurnOperation> = synchronized(this) { operations.toList() }

    fun maxLocalSequence(): Long? = synchronized(this) {
        operations.filter { it.playerId == playerId }.maxOfOrNull { it.sequence }
    }
}
