package com.anmol.sangeet.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val PROTOCOL_VERSION = 1
private const val ONLINE_BASE_URL = "https://echofy-server.onrender.com/v1"
private const val HOST_TOKEN = "EchofyAdminToken"
private const val GUEST_TOKEN = "echofy_server_token"

@Serializable
data class JamTrack(
    val id: String,
    val title: String,
    val artists: List<String> = emptyList(),
    val durationSec: Int = -1,
    val thumbnailUrl: String? = null,
)

@Serializable
data class JamParticipant(
    val id: String,
    val name: String,
    val isHost: Boolean = false,
    val isPending: Boolean = false,
    val isConnected: Boolean = true,
)

@Serializable
data class JamRoomSettings(
    val allowGuestsToAddTracks: Boolean = true,
    val allowGuestsToControlPlayback: Boolean = false,
    val requireHostApprovalToJoin: Boolean = false,
)

@Serializable
data class JamRoomState(
    val sessionId: String,
    val hostId: String,
    val participants: List<JamParticipant> = emptyList(),
    val settings: JamRoomSettings = JamRoomSettings(),
    val queue: List<JamTrack> = emptyList(),
    val queueHash: String = "",
    val currentIndex: Int = 0,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val repeatMode: Int = 0,
    val shuffleEnabled: Boolean = false,
    val sentAtElapsedRealtimeMs: Long = 0L,
)

@Serializable
sealed interface JamMessage

@Serializable
@SerialName("client_hello")
data class JamClientHello(
    val protocolVersion: Int,
    val sessionId: String,
    val sessionKey: String,
    val clientId: String,
    val displayName: String,
) : JamMessage

@Serializable
@SerialName("server_welcome")
data class JamServerWelcome(
    val protocolVersion: Int,
    val sessionId: String,
    val participantId: String,
    val role: String = "GUEST",
    val isPending: Boolean = false,
    val settings: JamRoomSettings = JamRoomSettings(),
) : JamMessage

@Serializable
@SerialName("room_state")
data class JamRoomStateMessage(
    val state: JamRoomState,
) : JamMessage

@Serializable
@SerialName("server_error")
data class JamServerError(
    val sessionId: String? = null,
    val message: String,
    val code: String? = null,
) : JamMessage

@Serializable
@SerialName("heartbeat_ping")
data class JamHeartbeatPing(
    val sessionId: String,
    val pingId: Long,
    val clientElapsedRealtimeMs: Long,
) : JamMessage

@Serializable
@SerialName("heartbeat_pong")
data class JamHeartbeatPong(
    val sessionId: String,
    val pingId: Long,
    val clientElapsedRealtimeMs: Long,
    val serverElapsedRealtimeMs: Long,
) : JamMessage

@Serializable
private data class ResolveReq(val code: String)

@Serializable
private data class ResolveResp(
    val sessionId: String,
    val guestKey: String,
    val wsUrl: String,
    val settings: JamRoomSettings = JamRoomSettings(),
)

@Serializable
private data class CreateReq(val hostDisplayName: String, val settings: JamRoomSettings)

@Serializable
private data class CreateResp(
    val sessionId: String,
    val code: String,
    val hostKey: String,
    val guestKey: String,
    val wsUrl: String,
    val settings: JamRoomSettings = JamRoomSettings(),
)

sealed class DesktopJamStatus {
    data object Idle : DesktopJamStatus()
    data class Connecting(val label: String) : DesktopJamStatus()
    data class Hosting(val code: String, val participants: List<JamParticipant>) : DesktopJamStatus()
    data class Joined(val code: String, val participants: List<JamParticipant>, val roomState: JamRoomState?) : DesktopJamStatus()
    data class Error(val message: String) : DesktopJamStatus()
}

class DesktopJamManager(
    private val scope: CoroutineScope,
    private val onRemoteState: (JamRoomState) -> Unit,
    private val provideHostState: () -> JamRoomState?,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        classDiscriminator = "type"
    }

    private val client = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(30, TimeUnit.SECONDS)
                readTimeout(45, TimeUnit.SECONDS)
                writeTimeout(20, TimeUnit.SECONDS)
                pingInterval(25, TimeUnit.SECONDS)
                retryOnConnectionFailure(true)
            }
        }
        install(WebSockets) { pingIntervalMillis = 25_000 }
    }

    private val _status = MutableStateFlow<DesktopJamStatus>(DesktopJamStatus.Idle)
    val status = _status.asStateFlow()

    private var job: Job? = null
    private var heartbeatJob: Job? = null
    private var activeSession: WebSocketSession? = null
    private val clientId = UUID.randomUUID().toString()
    private var activeHostSessionId: String? = null

    fun hostOnline(displayName: String) {
        leave()
        _status.value = DesktopJamStatus.Connecting("Creating Jam room...")
        job = scope.launch(Dispatchers.IO) {
            runCatching {
                val resp = client.post("$ONLINE_BASE_URL/together/sessions") {
                    header("Authorization", "Bearer $HOST_TOKEN")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(CreateReq.serializer(), CreateReq(displayName, JamRoomSettings())))
                }
                if (resp.status.value !in 200..299) {
                    throw IllegalStateException("Server error HTTP ${resp.status.value}")
                }
                val created = json.decodeFromString(CreateResp.serializer(), resp.bodyAsText())
                activeHostSessionId = created.sessionId
                _status.value = DesktopJamStatus.Hosting(created.code, emptyList())

                client.webSocket(
                    urlString = created.wsUrl,
                    request = { header("Authorization", "Bearer $HOST_TOKEN") },
                ) {
                    activeSession = this
                    send(
                        json.encodeToString(
                            JamMessage.serializer(),
                            JamClientHello(PROTOCOL_VERSION, created.sessionId, created.hostKey, clientId, displayName),
                        ),
                    )
                    val broadcastJob = launch {
                        while (true) {
                            provideHostState()?.copy(
                                sessionId = created.sessionId,
                                sentAtElapsedRealtimeMs = System.currentTimeMillis(),
                            )?.let { state ->
                                runCatching {
                                    send(json.encodeToString(JamMessage.serializer(), JamRoomStateMessage(state)))
                                }
                            }
                            delay(750L)
                        }
                    }
                    try {
                        for (frame in incoming) {
                            // Keep reading to keep WS alive
                        }
                    } finally {
                        broadcastJob.cancel()
                    }
                }
            }.onFailure { t ->
                _status.value = DesktopJamStatus.Error("Host failed: ${t.message ?: "Network error"}")
            }
        }
    }

    fun joinOnline(code: String, displayName: String) {
        leave()
        val trimmed = code.trim()
        if (trimmed.isBlank()) {
            _status.value = DesktopJamStatus.Error("Enter a valid Jam code")
            return
        }
        _status.value = DesktopJamStatus.Connecting("Joining Jam $trimmed...")
        job = scope.launch(Dispatchers.IO) {
            var attempt = 0
            while (attempt < 5) {
                try {
                    val resp = client.post("$ONLINE_BASE_URL/together/sessions/resolve") {
                        header("Authorization", "Bearer $GUEST_TOKEN")
                        contentType(ContentType.Application.Json)
                        setBody(json.encodeToString(ResolveReq.serializer(), ResolveReq(trimmed)))
                    }
                    if (resp.status.value !in 200..299) {
                        _status.value = DesktopJamStatus.Error("Session not found (HTTP ${resp.status.value})")
                        return@launch
                    }
                    val resolved = json.decodeFromString(ResolveResp.serializer(), resp.bodyAsText())

                    client.webSocket(
                        urlString = resolved.wsUrl,
                        request = { header("Authorization", "Bearer $GUEST_TOKEN") },
                    ) {
                        activeSession = this
                        attempt = 0
                        send(
                            json.encodeToString(
                                JamMessage.serializer(),
                                JamClientHello(PROTOCOL_VERSION, resolved.sessionId, resolved.guestKey, clientId, displayName),
                            ),
                        )
                        heartbeatJob?.cancel()
                        heartbeatJob = launch {
                            var pingId = 0L
                            while (true) {
                                delay(2500L)
                                runCatching {
                                    send(
                                        json.encodeToString(
                                            JamMessage.serializer(),
                                            JamHeartbeatPing(resolved.sessionId, pingId++, System.currentTimeMillis()),
                                        ),
                                    )
                                }
                            }
                        }

                        for (frame in incoming) {
                            val text = (frame as? Frame.Text)?.readText() ?: continue
                            val msg = runCatching { json.decodeFromString(JamMessage.serializer(), text) }.getOrNull() ?: continue
                            when (msg) {
                                is JamServerWelcome -> {
                                    _status.value = DesktopJamStatus.Joined(trimmed, emptyList(), null)
                                }
                                is JamRoomStateMessage -> {
                                    _status.value = DesktopJamStatus.Joined(trimmed, msg.state.participants, msg.state)
                                    onRemoteState(msg.state)
                                }
                                is JamServerError -> {
                                    _status.value = DesktopJamStatus.Error(msg.message)
                                    return@webSocket
                                }
                                else -> Unit
                            }
                        }
                    }
                } catch (t: Throwable) {
                    attempt += 1
                    if (attempt >= 5) {
                        _status.value = DesktopJamStatus.Error("Disconnected: ${t.message ?: "Network error"}")
                        return@launch
                    }
                    val backoff = (1000L * (1 shl (attempt - 1))).coerceAtMost(15000L)
                    _status.value = DesktopJamStatus.Connecting("Reconnecting ($attempt/5)...")
                    delay(backoff)
                }
            }
        }
    }

    fun leave() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        job?.cancel()
        job = null
        activeHostSessionId = null
        scope.launch(Dispatchers.IO) {
            runCatching { activeSession?.close(CloseReason(CloseReason.Codes.NORMAL, "Left")) }
            activeSession = null
        }
        _status.value = DesktopJamStatus.Idle
    }
}
