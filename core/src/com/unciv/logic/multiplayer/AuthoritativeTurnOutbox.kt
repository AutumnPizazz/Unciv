package com.unciv.logic.multiplayer

import com.badlogic.gdx.files.FileHandle
import com.unciv.json.json
import java.io.IOException
import java.util.UUID

/** Keeps submitted intents until the ordered server stream confirms them; requestId makes retries idempotent. */
class AuthoritativeTurnOutbox(private val directory: FileHandle) {
    @Synchronized
    fun enqueue(intent: TurnIntent): TurnIntent {
        require(intent.requestId.isEmpty())
        val request = intent.copy(requestId = UUID.randomUUID().toString())
        val next = (directory.list(".json").maxOfOrNull { it.nameWithoutExtension().substringBefore('_').toLong() } ?: 0L) + 1
        val file = directory.child("${next}_${request.requestId}.json")
        val staged = directory.child(file.name() + ".tmp")
        staged.writeString(json().toJson(request), false, "UTF-8")
        if (!staged.file().renameTo(file.file())) throw IOException("Could not persist a turn intent")
        return request
    }

    @Synchronized
    fun pending(): List<TurnIntent> = directory.list(".json").sortedBy {
        it.nameWithoutExtension().substringBefore('_').toLong()
    }.map { json().fromJson(TurnIntent::class.java, it.readString("UTF-8")) }

    @Synchronized
    fun confirm(requestId: String): Boolean {
        if (requestId.isEmpty()) return false
        val file = directory.list(".json").firstOrNull { it.name().endsWith("_$requestId.json") } ?: return false
        if (!file.delete()) throw IOException("Could not confirm a turn intent")
        return true
    }
}
