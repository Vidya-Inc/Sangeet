package com.anmol.sangeet.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.anmol.echofy.innertube.YouTube
import com.anmol.echofy.innertube.models.SongItem
import com.anmol.echofy.innertube.models.WatchEndpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class DesktopTab(val label: String) {
    HOME("Home"),
    SEARCH("Search"),
    JAM("Jam"),
    UPDATES("Updates"),
    ABOUT("About"),
}

fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Sangeet",
        state = rememberWindowState(width = 1120.dp, height = 760.dp),
    ) {
        SangeetDesktopApp()
    }
}

@Composable
private fun SangeetDesktopApp() {
    val scope = rememberCoroutineScope()
    var userState by remember { mutableStateOf(DesktopStore.load()) }
    var selectedTab by remember { mutableStateOf(DesktopTab.HOME) }

    var queue by remember { mutableStateOf<List<DesktopTrack>>(emptyList()) }
    var currentIndex by remember { mutableStateOf(-1) }
    var currentQueueHash by remember { mutableStateOf("") }

    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<DesktopTrack>>(emptyList()) }
    var isSearching by remember { mutableStateOf(false) }

    var quickPicks by remember { mutableStateOf<List<DesktopTrack>>(emptyList()) }
    var similarTracks by remember { mutableStateOf<List<DesktopTrack>>(emptyList()) }
    var jamCodeInput by remember { mutableStateOf(userState.lastJamCode) }
    var displayNameInput by remember { mutableStateOf(userState.displayName) }

    var updateInfo by remember { mutableStateOf<DesktopUpdateInfo?>(null) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var isDownloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf(0f) }

    lateinit var player: DesktopAudioPlayer

    fun recordPlay(track: DesktopTrack) {
        val newHistory = (listOf(track) + userState.history.filterNot { it.id == track.id }).take(100)
        val newCounts = userState.playCounts.toMutableMap().apply {
            this[track.id] = (this[track.id] ?: 0) + 1
        }
        userState = userState.copy(history = newHistory, playCounts = newCounts)
        DesktopStore.save(userState)
    }

    fun playAtIndex(idx: Int, fromJam: Boolean = false) {
        if (idx !in queue.indices) return
        currentIndex = idx
        val track = queue[idx]
        if (!fromJam) recordPlay(track)
        player.playTrack(track.id, startPositionMs = 0L, autoPlay = true)

        // Auto-generate Up Next recommendations when near end of queue
        if (!fromJam && idx >= queue.lastIndex - 1) {
            scope.launch(Dispatchers.IO) {
                val recentIds = userState.history.take(20).map { it.id }.toSet()
                val skippedIds = userState.skipCounts.filterValues { it >= 3 }.keys
                val nextRes = YouTube.next(WatchEndpoint(videoId = track.id)).getOrNull()
                val additions = nextRes?.items.orEmpty()
                    .filter { it.id != track.id && it.id !in recentIds && it.id !in skippedIds && queue.none { q -> q.id == it.id } }
                    .take(10)
                    .map { it.toDesktopTrack() }
                if (additions.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        queue = queue + additions
                    }
                }
            }
        }
    }

    player = remember {
        DesktopAudioPlayer(
            scope = scope,
            onTrackEnded = {
                if (currentIndex + 1 in queue.indices) {
                    playAtIndex(currentIndex + 1)
                }
            },
        )
    }

    val jamManager = remember {
        DesktopJamManager(
            scope = scope,
            onRemoteState = { remote ->
                scope.launch(Dispatchers.Main) {
                    val newTracks = remote.queue.map {
                        DesktopTrack(it.id, it.title, it.artists, it.durationSec, it.thumbnailUrl)
                    }
                    if (newTracks.isNotEmpty() && remote.queueHash != currentQueueHash) {
                        currentQueueHash = remote.queueHash
                        queue = newTracks
                        val targetIdx = remote.currentIndex.coerceIn(0, newTracks.lastIndex)
                        currentIndex = targetIdx
                        player.playTrack(newTracks[targetIdx].id, remote.positionMs, remote.isPlaying)
                    } else if (newTracks.isNotEmpty()) {
                        val targetIdx = remote.currentIndex.coerceIn(0, queue.lastIndex)
                        if (targetIdx != currentIndex) {
                            currentIndex = targetIdx
                            player.playTrack(queue[targetIdx].id, remote.positionMs, remote.isPlaying)
                        } else {
                            if (remote.isPlaying && !player.isPlaying.value) player.play()
                            if (!remote.isPlaying && player.isPlaying.value) player.pause()
                            val drift = kotlin.math.abs(player.positionMs.value - remote.positionMs)
                            if (drift > 3500L) player.seekTo(remote.positionMs)
                        }
                    }
                }
            },
            provideHostState = {
                val tracks = queue.map { JamTrack(it.id, it.title, it.artists, it.durationSec, it.thumbnailUrl) }
                JamRoomState(
                    sessionId = "",
                    hostId = "host",
                    queue = tracks,
                    queueHash = tracks.joinToString("|") { it.id }.hashCode().toString(),
                    currentIndex = currentIndex.coerceAtLeast(0),
                    isPlaying = player.isPlaying.value,
                    positionMs = player.positionMs.value,
                )
            },
        )
    }

    // Startup: load recommendations & check GitHub Releases
    LaunchedEffect(Unit) {
        scope.launch(Dispatchers.IO) {
            DesktopUpdater.checkLatestRelease().onSuccess { info ->
                updateInfo = info
            }
            val seed = userState.history.firstOrNull()?.id
            if (seed != null) {
                val next = YouTube.next(WatchEndpoint(videoId = seed)).getOrNull()
                val related = next?.relatedEndpoint?.let { YouTube.related(it).getOrNull()?.songs }.orEmpty()
                val excluded = userState.history.take(10).map { it.id }.toSet()
                similarTracks = (related + next?.items.orEmpty())
                    .filter { it.id !in excluded }
                    .distinctBy { it.id }
                    .take(15)
                    .map { it.toDesktopTrack() }
            }
            YouTube.home().onSuccess { page ->
                val songs = page.sections.flatMap { it.items }.filterIsInstance<SongItem>().take(20)
                quickPicks = songs.map { it.toDesktopTrack() }
            }
        }
    }

    val isPlaying by player.isPlaying.collectAsState()
    val positionMs by player.positionMs.collectAsState()
    val durationMs by player.durationMs.collectAsState()
    val playerError by player.error.collectAsState()
    val jamStatus by jamManager.status.collectAsState()

    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFE5A93C))) {
        Scaffold(
            bottomBar = {
                // Mini Player Bar
                val currentTrack = queue.getOrNull(currentIndex)
                Surface(tonalElevation = 4.dp, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        if (playerError != null) {
                            Text(
                                text = "Playback error: $playerError",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = currentTrack?.title ?: "Nothing playing",
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = currentTrack?.artists?.joinToString(", ") ?: "Search or pick a song",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { if (currentIndex > 0) playAtIndex(currentIndex - 1) }) {
                                    Icon(Icons.Default.SkipPrevious, "Previous")
                                }
                                IconButton(onClick = { if (isPlaying) player.pause() else player.play() }) {
                                    Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/Pause")
                                }
                                IconButton(onClick = {
                                    currentTrack?.let { t ->
                                        val nextSkips = userState.skipCounts.toMutableMap().apply {
                                            this[t.id] = (this[t.id] ?: 0) + 1
                                        }
                                        userState = userState.copy(skipCounts = nextSkips)
                                        DesktopStore.save(userState)
                                    }
                                    if (currentIndex + 1 in queue.indices) playAtIndex(currentIndex + 1)
                                }) {
                                    Icon(Icons.Default.SkipNext, "Next")
                                }
                            }
                        }
                        if (durationMs > 0L) {
                            Slider(
                                value = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
                                onValueChange = { frac -> player.seekTo((frac * durationMs).toLong()) },
                                modifier = Modifier.fillMaxWidth().height(20.dp),
                            )
                        }
                    }
                }
            },
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
                NavigationRail(modifier = Modifier.fillMaxHeight()) {
                    Spacer(Modifier.height(12.dp))
                    Text("SANGEET", fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp))
                    Spacer(Modifier.height(12.dp))
                    DesktopTab.entries.forEach { tab ->
                        val icon = when (tab) {
                            DesktopTab.HOME -> Icons.Default.Home
                            DesktopTab.SEARCH -> Icons.Default.Search
                            DesktopTab.JAM -> Icons.Default.Group
                            DesktopTab.UPDATES -> Icons.Default.SystemUpdate
                            DesktopTab.ABOUT -> Icons.Default.Info
                        }
                        NavigationRailItem(
                            selected = selectedTab == tab,
                            onClick = { selectedTab = tab },
                            icon = { Icon(icon, tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }

                Box(Modifier.weight(1f).fillMaxHeight().padding(20.dp)) {
                    when (selectedTab) {
                        DesktopTab.HOME -> {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (userState.history.isNotEmpty()) {
                                    item { Text("Listen Again", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
                                    items(userState.history.take(8)) { track ->
                                        TrackRow(track) {
                                            queue = userState.history.take(20)
                                            playAtIndex(queue.indexOfFirst { it.id == track.id }.coerceAtLeast(0))
                                        }
                                    }
                                }
                                if (similarTracks.isNotEmpty()) {
                                    item { Text("Similar To Your Recent Plays", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
                                    items(similarTracks) { track ->
                                        TrackRow(track) {
                                            queue = listOf(track) + similarTracks.filterNot { it.id == track.id }
                                            playAtIndex(0)
                                        }
                                    }
                                }
                                item { Text("Quick Picks", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
                                items(quickPicks) { track ->
                                    TrackRow(track) {
                                        queue = listOf(track) + quickPicks.filterNot { it.id == track.id }
                                        playAtIndex(0)
                                    }
                                }
                            }
                        }

                        DesktopTab.SEARCH -> {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(
                                        value = searchQuery,
                                        onValueChange = { searchQuery = it },
                                        label = { Text("Search YouTube Music") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Button(
                                        enabled = !isSearching && searchQuery.isNotBlank(),
                                        onClick = {
                                            isSearching = true
                                            scope.launch(Dispatchers.IO) {
                                                val res = YouTube.search(searchQuery, YouTube.SearchFilter.FILTER_SONG).getOrNull()
                                                searchResults = res?.items.orEmpty().filterIsInstance<SongItem>().map { it.toDesktopTrack() }
                                                isSearching = false
                                            }
                                        },
                                    ) {
                                        Text(if (isSearching) "Searching..." else "Search")
                                    }
                                }
                                Spacer(Modifier.height(12.dp))
                                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(searchResults) { track ->
                                        TrackRow(track) {
                                            queue = listOf(track) + searchResults.filterNot { it.id == track.id }
                                            playAtIndex(0)
                                        }
                                    }
                                }
                            }
                        }

                        DesktopTab.JAM -> {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("Sangeet Jam", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                OutlinedTextField(
                                    value = displayNameInput,
                                    onValueChange = { displayNameInput = it },
                                    label = { Text("Your Display Name") },
                                    singleLine = true,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { jamManager.hostOnline(displayNameInput.ifBlank { "Desktop Host" }) }) {
                                        Text("Host Online Jam")
                                    }
                                    OutlinedTextField(
                                        value = jamCodeInput,
                                        onValueChange = { jamCodeInput = it },
                                        label = { Text("Jam Code") },
                                        singleLine = true,
                                        modifier = Modifier.width(180.dp),
                                    )
                                    Button(onClick = {
                                        userState = userState.copy(lastJamCode = jamCodeInput, displayName = displayNameInput)
                                        DesktopStore.save(userState)
                                        jamManager.joinOnline(jamCodeInput, displayNameInput.ifBlank { "Desktop Guest" })
                                    }) {
                                        Text("Join Jam")
                                    }
                                    if (jamStatus !is DesktopJamStatus.Idle) {
                                        OutlinedButton(onClick = { jamManager.leave() }) { Text("Leave") }
                                    }
                                }
                                when (val st = jamStatus) {
                                    DesktopJamStatus.Idle -> Text("Not connected to a Jam session.")
                                    is DesktopJamStatus.Connecting -> Text(st.label, color = MaterialTheme.colorScheme.primary)
                                    is DesktopJamStatus.Hosting -> Text("Hosting Jam! Share code: ${st.code}")
                                    is DesktopJamStatus.Joined -> {
                                        Text("Connected to Jam (${st.code}) • ${st.participants.size} participants")
                                        st.roomState?.queue?.getOrNull(st.roomState.currentIndex)?.let { t ->
                                            Text("Host playing: ${t.title} — ${t.artists.joinToString(", ")}")
                                        }
                                    }
                                    is DesktopJamStatus.Error -> Text("Error: ${st.message}", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }

                        DesktopTab.UPDATES -> {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("Sangeet Updates", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Text("Current Version: v${DesktopUpdater.CURRENT_VERSION}")
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        enabled = !isCheckingUpdate && !isDownloadingUpdate,
                                        onClick = {
                                            isCheckingUpdate = true
                                            updateStatus = null
                                            scope.launch {
                                                DesktopUpdater.checkLatestRelease().onSuccess { info ->
                                                    updateInfo = info
                                                    updateStatus = if (info != null && DesktopUpdater.isNewerVersion(info.version)) {
                                                        "Update available: ${info.version}"
                                                    } else {
                                                        "You are on the latest version (v${DesktopUpdater.CURRENT_VERSION})."
                                                    }
                                                }.onFailure { err ->
                                                    updateStatus = "Check failed: ${err.message}"
                                                }
                                                isCheckingUpdate = false
                                            }
                                        },
                                    ) {
                                        Text(if (isCheckingUpdate) "Checking..." else "Check for updates")
                                    }
                                    val info = updateInfo
                                    if (info != null && DesktopUpdater.isNewerVersion(info.version) && info.exeUrl != null) {
                                        Button(
                                            enabled = !isDownloadingUpdate,
                                            onClick = {
                                                isDownloadingUpdate = true
                                                downloadProgress = 0f
                                                updateStatus = "Downloading ${info.version}..."
                                                scope.launch {
                                                    DesktopUpdater.downloadAndVerifyExe(
                                                        url = info.exeUrl,
                                                        expectedSizeBytes = info.exeSizeBytes,
                                                        expectedSha256 = info.sha256,
                                                        onProgress = { downloadProgress = it },
                                                    ).onSuccess { file ->
                                                        updateStatus = "Verified! Installing and restarting..."
                                                        DesktopUpdater.launchInstallerAndExit(file)
                                                    }.onFailure { err ->
                                                        updateStatus = "Update failed: ${err.message}"
                                                    }
                                                    isDownloadingUpdate = false
                                                }
                                            },
                                        ) {
                                            Text(if (isDownloadingUpdate) "Downloading..." else "Download & Install (${info.version})")
                                        }
                                    }
                                }
                                if (isDownloadingUpdate) {
                                    LinearProgressIndicator(progress = { downloadProgress }, modifier = Modifier.fillMaxWidth())
                                }
                                updateStatus?.let { Text(it) }
                                updateInfo?.takeIf { DesktopUpdater.isNewerVersion(it.version) && it.changelog.isNotBlank() }?.let { info ->
                                    Card(Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text("Changelog (${info.version})", fontWeight = FontWeight.Bold)
                                            Spacer(Modifier.height(4.dp))
                                            Text(info.changelog, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }

                        DesktopTab.ABOUT -> {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("SANGEET (Windows Desktop)", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Text("Version: v${DesktopUpdater.CURRENT_VERSION}")
                                HorizontalDivider()
                                Text("Developer: Anmol Srivastav", fontWeight = FontWeight.SemiBold)
                                Text("Email: anmolsrivastav93@gmail.com")
                                Text("GitHub: https://github.com/Vidya-Inc/Sangeet")
                                HorizontalDivider()
                                Text("Original Authors & Inspiration", fontWeight = FontWeight.SemiBold)
                                Text("• Echofy by Vidya-Inc")
                                Text("• ArchiveTune by koiverse")
                                Text("• Metrolist by MO AGAMY")
                                Text("License: GNU General Public License v3.0 (GPL-3.0)")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackRow(track: DesktopTrack, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.MusicNote, null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(track.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                track.artists.joinToString(", ").ifBlank { "Unknown Artist" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

private fun SongItem.toDesktopTrack(): DesktopTrack =
    DesktopTrack(
        id = id,
        title = title,
        artists = artists.map { it.name },
        durationSec = duration ?: -1,
        thumbnailUrl = thumbnail,
    )
