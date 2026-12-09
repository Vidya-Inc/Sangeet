/*
 * Echofy - by Vidya-Inc
 * Licensed Under GPL-3.0
 */

package com.anmol.echofy.utils

import com.anmol.echofy.db.MusicDatabase
import com.anmol.echofy.db.entities.Song
import com.anmol.echofy.db.entities.SongSkipEntity
import com.anmol.echofy.innertube.YouTube
import com.anmol.echofy.innertube.models.WatchEndpoint
import com.anmol.echofy.innertube.models.filterExplicit
import com.anmol.echofy.innertube.models.filterVideo
import com.anmol.echofy.innertube.models.SongItem
import kotlinx.coroutines.flow.first
import java.time.LocalTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Echofy For You — Suggestion engine
 *
 * Scores songs based on:
 * - Play count (higher = better)
 * - Skip count (higher = worse)
 * - Liked status (liked = bonus)
 * - Time of day (matches listening habits)
 * - Recency (recently played gets a boost)
 */
@Singleton
class ForYouSuggestionEngine @Inject constructor(
    private val database: MusicDatabase
) {

    companion object {
        const val MAX_SUGGESTIONS = 50
        private const val PLAY_WEIGHT = 2.0f
        private const val SKIP_PENALTY = 3.0f
        private const val LIKED_BONUS = 5.0f
        private const val RECENCY_BONUS = 1.5f
        private const val TIME_OF_DAY_BONUS = 1.3f
        private val MORNING = 6..11
        private val AFTERNOON = 12..17
        private val EVENING = 18..21
        private val NIGHT = 22..23
    }

    /**
     * Get current time of day category
     */
    private fun getTimeOfDay(): String {
        val hour = LocalTime.now().hour
        return when (hour) {
            in MORNING -> "morning"
            in AFTERNOON -> "afternoon"
            in EVENING -> "evening"
            else -> "night"
        }
    }

    /**
     * Score a song based on play count, skips, liked status and recency
     */
    private fun scoreSong(
        song: Song,
        skipMap: Map<String, SongSkipEntity>,
        likedIds: Set<String>,
        recentIds: Set<String>,
        timeOfDay: String
    ): Float {
        val playTime = song.song.totalPlayTime.toFloat()
        val skipCount = skipMap[song.id]?.skipCount?.toFloat() ?: 0f
        val isLiked = song.id in likedIds
        val isRecent = song.id in recentIds

        var score = playTime * PLAY_WEIGHT
        score -= skipCount * SKIP_PENALTY
        if (isLiked) score += LIKED_BONUS
        if (isRecent) score += RECENCY_BONUS

        // Time of day boost — morning = upbeat, night = chill
        // We can't detect tempo from local data so we just boost
        // recently discovered songs at certain times
        val hourBonus = when (timeOfDay) {
            "morning" -> if (isRecent) TIME_OF_DAY_BONUS else 1.0f
            "night" -> if (isLiked) TIME_OF_DAY_BONUS else 1.0f
            else -> 1.0f
        }
        score *= hourBonus

        return score.coerceAtLeast(0f)
    }

    /**
     * Build the For You suggestion list from local + YouTube related songs
     */
    suspend fun getSuggestions(
        hideExplicit: Boolean = false,
        hideVideo: Boolean = false
    ): List<SongItem> {
        val fromTimeStamp = System.currentTimeMillis() - 86400000L * 30 // last 30 days
        val timeOfDay = getTimeOfDay()

        // Fetch local data
        val allSongs = database.mostPlayedSongs(fromTimeStamp, limit = 100).first()
        val likedSongs = database.likedSongsByPlayTimeAsc().first()
        val skips = database.getAllSkips().first()
        val recentEvents = database.events().first().take(20)

        val likedIds = likedSongs.map { it.id }.toSet()
        val recentIds = recentEvents.mapNotNull { it.song?.id }.toSet()
        val skipMap = skips.associateBy { it.songId }

        // Score and sort all songs
        val scoredSongs = allSongs
            .map { song -> song to scoreSong(song, skipMap, likedIds, recentIds, timeOfDay) }
            .sortedByDescending { it.second }
            .map { it.first }

        // Use top scored songs as seeds for YouTube related songs
        val seedSongs = scoredSongs.take(5)

        val topArtistNames = allSongs
            .flatMap { it.artists }
            .groupingBy { it.name.lowercase() }
            .eachCount()

        val heavilySkippedIds = skips
            .filter { it.skipCount >= 3 && it.songId !in likedIds }
            .map { it.songId }
            .toSet()

        val candidates = mutableListOf<SongItem>()
        // Exclude recently played and heavily skipped songs from recommendations
        val seenIds = (recentIds + heavilySkippedIds).toMutableSet()

        for (seed in seedSongs) {
            if (candidates.size >= MAX_SUGGESTIONS * 2) break
            try {
                val nextResult = YouTube.next(WatchEndpoint(videoId = seed.id)).getOrNull()
                val relatedSongs = nextResult?.relatedEndpoint?.let { ep ->
                    YouTube.related(ep).getOrNull()?.songs
                }.orEmpty()
                val pool = (relatedSongs + nextResult?.items.orEmpty())
                    .filterExplicit(hideExplicit)
                    .filterVideo(hideVideo)
                    .filter { it.id !in seenIds }
                    .distinctBy { it.id }

                pool.forEach { item ->
                    seenIds.add(item.id)
                    candidates.add(item)
                }
            } catch (_: Exception) {}
        }

        // Fill remaining from liked songs radio if needed
        if (candidates.size < MAX_SUGGESTIONS && likedSongs.isNotEmpty()) {
            val likedSeed = likedSongs.shuffled().firstOrNull()
            if (likedSeed != null) {
                try {
                    val endpoint = YouTube.next(
                        WatchEndpoint(videoId = likedSeed.id)
                    ).getOrNull()?.relatedEndpoint

                    if (endpoint != null) {
                        val related = YouTube.related(endpoint).getOrNull()
                        val filtered = related?.songs
                            ?.filterExplicit(hideExplicit)
                            ?.filterVideo(hideVideo)
                            ?.filter { it.id !in seenIds }
                            ?: emptyList()

                        filtered.forEach { item ->
                            seenIds.add(item.id)
                            candidates.add(item)
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        // Rank candidates by artist affinity + liked artist match + diversity cap (max 3 per artist)
        val ranked = candidates.sortedByDescending { item ->
            val artistAffinity = item.artists.sumOf { artist ->
                topArtistNames[artist.name.lowercase()] ?: 0
            }
            val likedBonus = if (item.id in likedIds) 5 else 0
            artistAffinity * 2 + likedBonus
        }

        val artistCounts = mutableMapOf<String, Int>()
        val diverse = mutableListOf<SongItem>()
        for (item in ranked) {
            val primaryArtist = item.artists.firstOrNull()?.name?.lowercase() ?: ""
            val count = artistCounts[primaryArtist] ?: 0
            if (primaryArtist.isBlank() || count < 3) {
                diverse.add(item)
                if (primaryArtist.isNotBlank()) artistCounts[primaryArtist] = count + 1
            }
            if (diverse.size >= MAX_SUGGESTIONS) break
        }

        return diverse
    }

    /**
     * Generate deduplicated Up Next candidates for a given seed song,
     * avoiding recently played and heavily skipped songs.
     */
    suspend fun getUpNextForSong(
        seedSongId: String,
        recentlyPlayedIds: Set<String> = emptySet(),
        hideExplicit: Boolean = false,
        hideVideo: Boolean = false,
    ): List<SongItem> {
        val skips = database.getAllSkips().first()
        val likedIds = database.likedSongsByPlayTimeAsc().first().map { it.id }.toSet()
        val heavilySkipped = skips.filter { it.skipCount >= 3 && it.songId !in likedIds }.map { it.songId }.toSet()
        val excluded = recentlyPlayedIds + heavilySkipped + seedSongId

        val nextResult = YouTube.next(WatchEndpoint(videoId = seedSongId)).getOrNull() ?: return emptyList()
        val relatedSongs = nextResult.relatedEndpoint?.let { ep ->
            YouTube.related(ep).getOrNull()?.songs
        }.orEmpty()

        return (nextResult.items + relatedSongs)
            .filterExplicit(hideExplicit)
            .filterVideo(hideVideo)
            .filter { it.id !in excluded }
            .distinctBy { it.id }
            .take(25)
    }

    /**
     * Record a skip for a song
     */
    suspend fun recordSkip(songId: String) {
        val existing = database.getSkip(songId)
        if (existing != null) {
            database.upsertSkip(
                existing.copy(
                    skipCount = existing.skipCount + 1,
                    lastSkippedAt = System.currentTimeMillis()
                )
            )
        } else {
            database.upsertSkip(SongSkipEntity(songId = songId, skipCount = 1))
        }
    }
}
