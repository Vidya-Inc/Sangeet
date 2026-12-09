package com.anmol.sangeet.desktop

import com.anmol.echofy.innertube.YouTube
import com.anmol.echofy.innertube.models.YouTubeClient
import javafx.application.Platform
import javafx.scene.media.Media
import javafx.scene.media.MediaPlayer
import javafx.util.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class DesktopAudioPlayer(
    private val scope: CoroutineScope,
    private val onTrackEnded: () -> Unit,
) {
    private val fxStarted = AtomicBoolean(false)
    private var mediaPlayer: MediaPlayer? = null
    private var pollJob: Job? = null

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs = _durationMs.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    var volume: Double = 0.85
        set(value) {
            field = value.coerceIn(0.0, 1.0)
            runOnFx { mediaPlayer?.volume = field }
        }

    private fun ensureFxInitialized() {
        if (fxStarted.compareAndSet(false, true)) {
            val latch = CountDownLatch(1)
            try {
                Platform.startup { latch.countDown() }
            } catch (_: IllegalStateException) {
                latch.countDown()
            }
            latch.await()
        }
    }

    private fun runOnFx(block: () -> Unit) {
        ensureFxInitialized()
        if (Platform.isFxApplicationThread()) block() else Platform.runLater(block)
    }

    suspend fun resolveAudioUrl(videoId: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val clients = listOf(
                YouTubeClient.ANDROID_MUSIC,
                YouTubeClient.IOS,
                YouTubeClient.ANDROID_VR_NO_AUTH,
                YouTubeClient.WEB_REMIX,
            )
            var lastErr: Throwable? = null
            for (client in clients) {
                val res = YouTube.player(videoId = videoId, client = client).getOrNull()
                val formats = res?.streamingData?.adaptiveFormats.orEmpty() +
                    res?.streamingData?.formats.orEmpty()
                val bestAudio = formats
                    .filter { it.mimeType.startsWith("audio/mp4", ignoreCase = true) && !it.url.isNullOrBlank() }
                    .maxByOrNull { it.bitrate ?: 0 }
                    ?: formats.firstOrNull { it.mimeType.startsWith("audio/", ignoreCase = true) && !it.url.isNullOrBlank() }
                if (bestAudio?.url != null) {
                    return@runCatching bestAudio.url!!
                }
            }
            throw lastErr ?: IllegalStateException("No playable audio stream found for $videoId")
        }
    }

    fun playTrack(videoId: String, startPositionMs: Long = 0L, autoPlay: Boolean = true) {
        _error.value = null
        _isLoading.value = true
        scope.launch {
            val urlResult = resolveAudioUrl(videoId)
            urlResult.onSuccess { url ->
                runOnFx {
                    runCatching {
                        mediaPlayer?.stop()
                        mediaPlayer?.dispose()
                        val media = Media(url)
                        val player = MediaPlayer(media).apply {
                            volume = this@DesktopAudioPlayer.volume
                            setOnReady {
                                _isLoading.value = false
                                _durationMs.value = totalDuration?.toMillis()?.toLong()?.coerceAtLeast(0L) ?: 0L
                                if (startPositionMs > 0L) {
                                    seek(Duration.millis(startPositionMs.toDouble()))
                                }
                                if (autoPlay) {
                                    play()
                                    _isPlaying.value = true
                                } else {
                                    _isPlaying.value = false
                                }
                            }
                            setOnError {
                                _isLoading.value = false
                                _isPlaying.value = false
                                _error.value = error?.message ?: "Playback error"
                            }
                            setOnEndOfMedia {
                                _isPlaying.value = false
                                onTrackEnded()
                            }
                        }
                        mediaPlayer = player
                        startPolling()
                    }.onFailure { t ->
                        _isLoading.value = false
                        _error.value = t.message ?: "Failed to initialize player"
                    }
                }
            }.onFailure { t ->
                _isLoading.value = false
                _isPlaying.value = false
                _error.value = t.message ?: "Failed to resolve stream"
            }
        }
    }

    fun play() {
        runOnFx {
            mediaPlayer?.play()
            _isPlaying.value = true
        }
    }

    fun pause() {
        runOnFx {
            mediaPlayer?.pause()
            _isPlaying.value = false
        }
    }

    fun seekTo(positionMs: Long) {
        runOnFx {
            mediaPlayer?.seek(Duration.millis(positionMs.coerceAtLeast(0L).toDouble()))
            _positionMs.value = positionMs.coerceAtLeast(0L)
        }
    }

    fun stop() {
        pollJob?.cancel()
        runOnFx {
            mediaPlayer?.stop()
            mediaPlayer?.dispose()
            mediaPlayer = null
            _isPlaying.value = false
            _positionMs.value = 0L
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (true) {
                delay(400L)
                runOnFx {
                    val p = mediaPlayer ?: return@runOnFx
                    _positionMs.value = p.currentTime?.toMillis()?.toLong()?.coerceAtLeast(0L) ?: 0L
                    val d = p.totalDuration?.toMillis()?.toLong()?.coerceAtLeast(0L) ?: 0L
                    if (d > 0L) _durationMs.value = d
                }
            }
        }
    }
}
