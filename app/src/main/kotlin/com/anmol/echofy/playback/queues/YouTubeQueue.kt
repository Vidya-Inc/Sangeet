/*
 * Echofy - by Vidya-Inc
 * Vidya-Inc
 * Licensed Under GPL-3.0
 */



package com.anmol.echofy.playback.queues

import androidx.media3.common.MediaItem
import com.anmol.echofy.innertube.YouTube
import com.anmol.echofy.innertube.models.WatchEndpoint
import com.anmol.echofy.extensions.toMediaItem
import com.anmol.echofy.models.MediaMetadata
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.withContext

class YouTubeQueue(
    private var endpoint: WatchEndpoint,
    override val preloadItem: MediaMetadata? = null,
    private val excludeIds: Set<String> = emptySet(),
) : Queue {
    private var continuation: String? = null
    private val seenIds = excludeIds.toMutableSet()

    override suspend fun getInitialStatus(): Queue.Status {
        val nextResult =
            withContext(IO) {
                YouTube.next(endpoint, continuation).getOrThrow()
            }
        endpoint = nextResult.endpoint
        continuation = nextResult.continuation
        val currentId = nextResult.currentIndex?.let { nextResult.items.getOrNull(it)?.id } ?: preloadItem?.id
        val filtered = nextResult.items.filter { item ->
            item.id == currentId || seenIds.add(item.id)
        }
        val mapped = filtered.map { it.toMediaItem() }
        val newIndex = if (currentId != null) filtered.indexOfFirst { it.id == currentId }.coerceAtLeast(0) else 0
        return Queue.Status(
            title = nextResult.title,
            items = mapped,
            mediaItemIndex = newIndex,
        )
    }

    override fun hasNextPage(): Boolean = continuation != null

    override suspend fun nextPage(): List<MediaItem> {
        val nextResult =
            withContext(IO) {
                YouTube.next(endpoint, continuation).getOrThrow()
            }
        endpoint = nextResult.endpoint
        continuation = nextResult.continuation
        return nextResult.items
            .filter { seenIds.add(it.id) }
            .map { it.toMediaItem() }
    }

    companion object {
        fun radio(song: MediaMetadata) = YouTubeQueue(WatchEndpoint(song.id), song)
    }
}
