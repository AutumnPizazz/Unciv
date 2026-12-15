package com.unciv.logic.multiplayer


/**
 * This class is used to store the features of the server.
 *
 * We use version numbers instead of simple boolean
 * to allow for future expansion and backwards compatibility.
 *
 * Everything is optional, so if a feature is not present, it is assumed to be 0.
 */
data class ServerFeatureSet(
    val authVersion: Int = 0,
    val chatVersion: Int = 0,
    val authoritativeTurnsVersion: Int = 0,
)
