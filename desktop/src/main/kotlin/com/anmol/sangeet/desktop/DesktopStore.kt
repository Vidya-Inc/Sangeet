package com.anmol.sangeet.desktop

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class DesktopTrack(
    val id: String,
    val title: String,
    val artists: List<String> = emptyList(),
    val durationSec: Int = -1,
    val thumbnailUrl: String? = null,
)

@Serializable
data class DesktopUserState(
    val history: List<DesktopTrack> = emptyList(),
    val likedIds: Set<String> = emptySet(),
    val skipCounts: Map<String, Int> = emptyMap(),
    val playCounts: Map<String, Int> = emptyMap(),
    val displayName: String = System.getProperty("user.name") ?: "Desktop User",
    val lastJamCode: String = "",
)

object DesktopStore {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val dataDir = File(System.getProperty("user.home"), ".sangeet").apply { mkdirs() }
    private val stateFile = File(dataDir, "user_state.json")

    fun load(): DesktopUserState {
        if (!stateFile.exists()) return DesktopUserState()
        return runCatching {
            json.decodeFromString(DesktopUserState.serializer(), stateFile.readText())
        }.getOrDefault(DesktopUserState())
    }

    fun save(state: DesktopUserState) {
        runCatching {
            dataDir.mkdirs()
            stateFile.writeText(json.encodeToString(DesktopUserState.serializer(), state))
        }
    }
}
