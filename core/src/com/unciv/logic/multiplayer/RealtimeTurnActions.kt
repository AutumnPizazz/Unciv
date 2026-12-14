package com.unciv.logic.multiplayer

import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.badlogic.gdx.utils.JsonWriter
import com.unciv.json.json

data class RealtimeTurnActionRequest(
    val turn: Int = 0,
    val clientSequence: Long = 0,
    val conflictKeys: ArrayList<String> = ArrayList(),
    val operations: ArrayList<SimultaneousTurnOperation> = ArrayList()
)

data class RealtimeTurnReadyRequest(
    val turn: Int = 0,
    val clientSequence: Long = 0
)

data class RealtimeTurnActionEntry(
    val turn: Int = 0,
    val sequence: Long = 0,
    val playerId: String = "",
    val clientSequence: Long = 0,
    val kind: String = "",
    val conflictKeys: ArrayList<String> = ArrayList(),
    val operations: ArrayList<SimultaneousTurnOperation> = ArrayList(),
    val createdAt: Long = 0
)

data class RealtimeTurnActionFeed(
    val turn: Int = 0,
    val after: Long = 0,
    val latestSequence: Long = 0,
    val actions: ArrayList<RealtimeTurnActionEntry> = ArrayList(),
    val readyPlayerIds: ArrayList<String> = ArrayList(),
    val timedOutPlayerIds: ArrayList<String> = ArrayList(),
    val allPlayersReady: Boolean = false
)

object RealtimeTurnActions {
    fun requestFor(operation: SimultaneousTurnOperation) = RealtimeTurnActionRequest(
        turn = operation.turn,
        clientSequence = operation.sequence,
        conflictKeys = ArrayList(conflictKeys(listOf(operation))),
        operations = arrayListOf(operation)
    )

    fun conflictKeys(operations: List<SimultaneousTurnOperation>): List<String> {
        val keys = sortedSetOf<String>()
        for (operation in operations) keys += conflictKeysFor(operation)
        return keys.ifEmpty { sortedSetOf("global") }.toList()
    }

    private fun conflictKeysFor(operation: SimultaneousTurnOperation): Set<String> {
        return try {
            val payload = JsonReader().parse(operation.payload)
            when {
                SimultaneousTurnOperations.isStateOperationType(operation.type) ->
                    stateConflictKeys(payload).ifEmpty {
                        // Popup and proximity-only changes merge and claim no shared target.
                        // Still send a non-empty, player-scoped key so two such actions never conflict.
                        if (operation.playerId.isEmpty()) setOf("global")
                        else setOf("local:${operation.playerId}")
                    }
                operation.type == "unit.move" -> unitKeys(payload) + tileKeys(payload, "fromX", "fromY", "toX", "toY")
                operation.type == "unit.swap" -> unitKeys(payload) + tileKeys(payload, "fromX", "fromY", "toX", "toY")
                operation.type == "unit.attack" -> attackKeys(payload)
                operation.type == "unit.action" -> unitKeys(payload)
                else -> setOf("global")
            }
        } catch (_: Exception) {
            setOf("global")
        }
    }

    private fun stateConflictKeys(payload: JsonValue): Set<String> {
        val result = json().fromJson(SimultaneousTurnGameStateResult::class.java, payload.toJson(JsonWriter.OutputType.json))
        val keys = sortedSetOf<String>()
        for (civ in result.civilizations) {
            // Older operations have no changedFields list; derive it so a legacy full snapshot
            // that only changed local popups does not claim the whole civilization either.
            val changedFields = if (civ.changedFields.isNotEmpty()) civ.changedFields
                else changedFieldNames(civ.before, civ.after)
            // The explored bounds are independent of diplomacy and other civilization state.
            if ("exploredRegion" in changedFields) keys += "exploration:${civ.key}"
            // Proximity is recalculated from city locations after replay. Popups are merged
            // locally. Founding a city or informing another player must not claim their government.
            if (changedFields.isEmpty() || changedFields.any {
                it != "exploredRegion" && it != SimultaneousTurnOperations.proximityField && it != "popupAlerts"
            })
                keys += "civ:${civ.key}"
        }
        for (tile in result.tiles) {
            // Learning about a tile does not reserve the tile or the units already on it.
            if (SimultaneousTurnOperations.isExplorationOnly(tile)) continue
            keys += "tile:${tile.key}"
            addUnitKeys(tile.before, keys)
            addUnitKeys(tile.after, keys)
        }
        for (religion in result.religions) keys += "religion:${religion.key}"
        for (change in result.luaStoreChanges) keys += "lua:${change.modName}:${change.key}"
        if (result.globalBefore != result.globalAfter) {
            val before = json().fromJson(SimultaneousTurnGlobalState::class.java, result.globalBefore)
            val after = json().fromJson(SimultaneousTurnGlobalState::class.java, result.globalAfter)
            // Settlement remaps newly allocated IDs per owner. The counter itself is not an exclusive target.
            val names = SimultaneousTurnNameChange(before.unitNamesTaken, after.unitNamesTaken)
            if (names.changed) {
                for (name in names.added + names.removed) keys += "global:unitNamesTaken:$name"
                if (names.reorderOnly) keys += "global:unitNamesTaken"
            }
            val votes = SimultaneousTurnMapChange(before.diplomaticVictoryVotesCast, after.diplomaticVictoryVotesCast)
            for (voter in votes.keys) keys += "global:diplomaticVictoryVotesCast:$voter"
            for (key in SimultaneousTurnMapChange(before.variables, after.variables).keys) keys += "global:variables:$key"
        }
        return keys
    }

    private fun changedFieldNames(beforeJson: String?, afterJson: String?): List<String> {
        if (beforeJson == null || afterJson == null) return emptyList()
        return try {
            val before = JsonReader().parse(beforeJson)
            val after = JsonReader().parse(afterJson)
            val names = LinkedHashSet<String>()
            for (field in before) names.add(field.name)
            for (field in after) names.add(field.name)
            names.filter { name ->
                before.get(name)?.toJson(JsonWriter.OutputType.json) !=
                    after.get(name)?.toJson(JsonWriter.OutputType.json)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun addUnitKeys(tileJSON: String?, keys: MutableSet<String>) {
        if (tileJSON.isNullOrEmpty()) return
        val tile = JsonReader().parse(tileJSON)
        for (field in listOf("militaryUnit", "civilianUnit"))
            addUnitKey(tile.get(field), keys)
        val airUnits = tile.get("airUnits") ?: return
        for (unit in airUnits) addUnitKey(unit, keys)
    }

    private fun addUnitKey(unit: JsonValue?, keys: MutableSet<String>) {
        if (unit == null || unit.isNull) return
        val owner = unit.getString("owner", "")
        val id = unit.getInt("id", Int.MIN_VALUE)
        if (owner.isNotEmpty() && id != Int.MIN_VALUE) keys += SimultaneousTurnClaims.forUnit(id, owner)
    }

    private fun unitKeys(payload: JsonValue): Set<String> = buildSet {
        addUnitKey(payload, "owner", "unitId", this)
    }

    private fun attackKeys(payload: JsonValue): Set<String> = buildSet {
        addUnitKey(payload, "attackerOwner", "attackerId", this)
        addUnitKey(payload, "targetOwner", "targetId", this)
        payload.getString("targetOwner", "").takeIf { it.isNotEmpty() }?.let { add("civ:$it") }
        addTile(payload, "targetX", "targetY", this)
    }

    private fun addUnitKey(payload: JsonValue, ownerField: String, unitField: String, keys: MutableSet<String>) {
        val owner = payload.getString(ownerField, "")
        val unitId = payload.getInt(unitField, Int.MIN_VALUE)
        if (owner.isEmpty() || unitId == Int.MIN_VALUE) return
        keys.add(SimultaneousTurnClaims.forUnit(unitId, owner))
    }

    private fun tileKeys(payload: JsonValue, fromX: String, fromY: String, toX: String, toY: String): Set<String> = buildSet {
        addTile(payload, fromX, fromY, this)
        addTile(payload, toX, toY, this)
    }

    private fun addTile(payload: JsonValue, xField: String, yField: String, keys: MutableSet<String>) {
        // LibGDX omits default values, including either or both zero coordinates.
        keys += SimultaneousTurnClaims.forTile(payload.getInt(xField, 0), payload.getInt(yField, 0))
    }
}
