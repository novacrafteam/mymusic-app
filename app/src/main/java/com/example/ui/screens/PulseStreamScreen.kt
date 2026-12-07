package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Cookie
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.CookieStatus
import com.example.model.SearchSource
import com.example.model.Track
import com.example.ui.MusicViewModel
import com.example.ui.components.CookiesDialog
import com.example.ui.components.FullPlayerSheet
import com.example.ui.components.MiniPlayerBar
import com.example.ui.components.TrackRowItem
import com.example.ui.components.YouTubeSignInDialog

enum class MainTab(val label: String) {
    DISCOVER("Discover"),
    QUEUE("Queue"),
    IMPORT("Import"),
}

private val STARTER_QUERIES =
    listOf("Lofi Beats", "Synthwave", "Daft Punk", "Jazz Piano", "Ambient Focus")

@Composable
fun PulseStreamScreen(
    viewModel: MusicViewModel,
    onPickCookiesFile: () -> Unit,
    onPickLocalFolder: () -> Unit,
) {
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val searchSource by viewModel.searchSource.collectAsStateWithLifecycle()
    val searchResults by viewModel.searchResults.collectAsStateWithLifecycle()
    val isSearching by viewModel.isSearching.collectAsStateWithLifecycle()
    val playlistUrlInput by viewModel.playlistUrlInput.collectAsStateWithLifecycle()
    val isImportingPlaylist by viewModel.isImportingPlaylist.collectAsStateWithLifecycle()
    val isScanningLocal by viewModel.isScanningLocal.collectAsStateWithLifecycle()
    val replaceQueueOnImport by viewModel.replaceQueueOnImport.collectAsStateWithLifecycle()
    val cookieStatus by viewModel.cookieStatus.collectAsStateWithLifecycle()
    val queue by viewModel.queue.collectAsStateWithLifecycle()
    val currentTrack by viewModel.currentTrack.collectAsStateWithLifecycle()
    val currentIndex by viewModel.currentIndex.collectAsStateWithLifecycle()
    val playerStatus by viewModel.playerStatus.collectAsStateWithLifecycle()
    val positionMs by viewModel.positionMs.collectAsStateWithLifecycle()
    val durationMs by viewModel.durationMs.collectAsStateWithLifecycle()
    val volume by viewModel.volume.collectAsStateWithLifecycle()
    val isMuted by viewModel.isMuted.collectAsStateWithLifecycle()
    val shuffleEnabled by viewModel.shuffleEnabled.collectAsStateWithLifecycle()
    val repeatMode by viewModel.repeatMode.collectAsStateWithLifecycle()
    val lyricsState by viewModel.lyricsState.collectAsStateWithLifecycle()
    val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableStateOf(MainTab.DISCOVER) }
    var showFullPlayer by remember { mutableStateOf(false) }
    var showCookiesDialog by remember { mutableStateOf(false) }
    var showWebSignInDialog by remember { mutableStateOf(false) }

    BoxWithConstraints(
        modifier =
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            MaterialTheme.colorScheme.background,
                            MaterialTheme.colorScheme.surface,
                        )
                    )
                )
    ) {
        val isExpanded = maxWidth >= 720.dp

        Scaffold(
            containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0f),
            contentWindowInsets = WindowInsets.safeDrawing,
            bottomBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    AnimatedVisibility(visible = currentTrack != null) {
                        MiniPlayerBar(
                            track = currentTrack,
                            status = playerStatus,
                            positionMs = positionMs,
                            durationMs = durationMs,
                            onExpand = { showFullPlayer = true },
                            onTogglePlayPause = viewModel::togglePlayPause,
                            onNext = viewModel::nextTrack,
                            modifier =
                                Modifier
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .then(
                                        if (isExpanded) Modifier.navigationBarsPadding()
                                        else Modifier
                                    ),
                        )
                    }
                    if (!isExpanded) {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                        ) {
                            NavigationBarItem(
                                selected = selectedTab == MainTab.DISCOVER,
                                onClick = { selectedTab = MainTab.DISCOVER },
                                icon = {
                                    Icon(Icons.Rounded.Search, contentDescription = "Discover")
                                },
                                label = { Text("Discover") },
                                modifier = Modifier.testTag("tab_discover"),
                            )
                            NavigationBarItem(
                                selected = selectedTab == MainTab.QUEUE,
                                onClick = { selectedTab = MainTab.QUEUE },
                                icon = {
                                    Icon(
                                        Icons.AutoMirrored.Rounded.QueueMusic,
                                        contentDescription = "Queue",
                                    )
                                },
                                label = { Text("Queue (${queue.size})") },
                                modifier = Modifier.testTag("tab_queue"),
                            )
                            NavigationBarItem(
                                selected = selectedTab == MainTab.IMPORT,
                                onClick = { selectedTab = MainTab.IMPORT },
                                icon = {
                                    Icon(
                                        Icons.AutoMirrored.Rounded.PlaylistPlay,
                                        contentDescription = "Import",
                                    )
                                },
                                label = { Text("Import") },
                                modifier = Modifier.testTag("tab_import"),
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
            ) {
                if (isExpanded) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        Spacer(Modifier.height(12.dp))
                        NavigationRailItem(
                            selected = selectedTab == MainTab.DISCOVER,
                            onClick = { selectedTab = MainTab.DISCOVER },
                            icon = { Icon(Icons.Rounded.Search, contentDescription = "Discover") },
                            label = { Text("Discover") },
                        )
                        NavigationRailItem(
                            selected = selectedTab == MainTab.QUEUE,
                            onClick = { selectedTab = MainTab.QUEUE },
                            icon = {
                                Icon(
                                    Icons.AutoMirrored.Rounded.QueueMusic,
                                    contentDescription = "Queue",
                                )
                            },
                            label = { Text("Queue") },
                        )
                        NavigationRailItem(
                            selected = selectedTab == MainTab.IMPORT,
                            onClick = { selectedTab = MainTab.IMPORT },
                            icon = {
                                Icon(
                                    Icons.AutoMirrored.Rounded.PlaylistPlay,
                                    contentDescription = "Import",
                                )
                            },
                            label = { Text("Import") },
                        )
                    }
                }

                Column(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .widthIn(max = 920.dp)
                            .padding(horizontal = 16.dp),
                ) {
                    TopStudioBar(
                        cookieStatus = cookieStatus,
                        onOpenCookies = { showCookiesDialog = true },
                    )

                    AnimatedVisibility(visible = !statusBanner.isNullOrBlank()) {
                        statusBanner?.let { msg ->
                            val isAuthHint =
                                msg.contains("bot", ignoreCase = true) ||
                                    msg.contains("Sign in", ignoreCase = true)
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = msg,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isAuthHint) {
                                        TextButton(
                                            onClick = { showWebSignInDialog = true },
                                            modifier = Modifier.testTag("banner_signin_button"),
                                        ) {
                                            Text("Sign in")
                                        }
                                    }
                                    TextButton(onClick = viewModel::dismissBanner) {
                                        Text("OK")
                                    }
                                }
                            }
                        }
                    }

                    if (isExpanded && selectedTab == MainTab.DISCOVER) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            DiscoverPane(
                                searchQuery = searchQuery,
                                searchSource = searchSource,
                                searchResults = searchResults,
                                isSearching = isSearching,
                                currentTrackId = currentTrack?.videoId,
                                onQueryChange = viewModel::updateSearchQuery,
                                onSourceChange = viewModel::setSearchSource,
                                onSearch = { viewModel.search() },
                                onQuickQuery = { viewModel.search(it) },
                                onPlayTrack = viewModel::playTrackNow,
                                onAddToQueue = viewModel::addToQueue,
                                modifier = Modifier.weight(1.1f).fillMaxHeight(),
                            )
                            QueuePane(
                                queue = queue,
                                currentIndex = currentIndex,
                                isScanningLocal = isScanningLocal,
                                onAddLocalFolder = onPickLocalFolder,
                                onPlayIndex = viewModel::playQueueIndex,
                                onRemoveIndex = viewModel::removeFromQueue,
                                onClearQueue = viewModel::clearQueue,
                                modifier = Modifier.weight(0.9f).fillMaxHeight(),
                            )
                        }
                    } else {
                        when (selectedTab) {
                            MainTab.DISCOVER ->
                                DiscoverPane(
                                    searchQuery = searchQuery,
                                    searchSource = searchSource,
                                    searchResults = searchResults,
                                    isSearching = isSearching,
                                    currentTrackId = currentTrack?.videoId,
                                    onQueryChange = viewModel::updateSearchQuery,
                                    onSourceChange = viewModel::setSearchSource,
                                    onSearch = { viewModel.search() },
                                    onQuickQuery = { viewModel.search(it) },
                                    onPlayTrack = viewModel::playTrackNow,
                                    onAddToQueue = viewModel::addToQueue,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            MainTab.QUEUE ->
                                QueuePane(
                                    queue = queue,
                                    currentIndex = currentIndex,
                                    isScanningLocal = isScanningLocal,
                                    onAddLocalFolder = onPickLocalFolder,
                                    onPlayIndex = viewModel::playQueueIndex,
                                    onRemoveIndex = viewModel::removeFromQueue,
                                    onClearQueue = viewModel::clearQueue,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            MainTab.IMPORT ->
                                ImportPane(
                                    playlistUrl = playlistUrlInput,
                                    isImporting = isImportingPlaylist,
                                    isScanningLocal = isScanningLocal,
                                    replaceQueue = replaceQueueOnImport,
                                    cookieStatus = cookieStatus,
                                    onUrlChange = viewModel::updatePlaylistUrlInput,
                                    onReplaceToggle = viewModel::setReplaceQueueOnImport,
                                    onImport = { viewModel.importPlaylist() },
                                    onPickLocalFolder = onPickLocalFolder,
                                    onOpenCookiesDialog = { showCookiesDialog = true },
                                    modifier = Modifier.fillMaxSize(),
                                )
                        }
                    }
                }
            }
        }
    }

    if (showFullPlayer && currentTrack != null) {
        FullPlayerSheet(
            track = currentTrack!!,
            status = playerStatus,
            positionMs = positionMs,
            durationMs = durationMs,
            volume = volume,
            isMuted = isMuted,
            shuffleEnabled = shuffleEnabled,
            repeatMode = repeatMode,
            lyricsState = lyricsState,
            onLoadLyrics = viewModel::loadLyrics,
            onDismiss = { showFullPlayer = false },
            onTogglePlayPause = viewModel::togglePlayPause,
            onStop = viewModel::stopPlayback,
            onPrevious = viewModel::previousTrack,
            onNext = viewModel::nextTrack,
            onSeek = viewModel::seekTo,
            onVolumeChange = viewModel::setVolume,
            onToggleMute = viewModel::toggleMute,
            onToggleShuffle = viewModel::toggleShuffle,
            onCycleRepeat = viewModel::cycleRepeatMode,
        )
    }

    if (showCookiesDialog) {
        CookiesDialog(
            cookieStatus = cookieStatus,
            onOpenWebSignIn = { showWebSignInDialog = true },
            onPickCookiesFile = onPickCookiesFile,
            onPasteCookies = viewModel::importCookiesFromText,
            onClearCookies = viewModel::clearCookies,
            onDismiss = { showCookiesDialog = false },
        )
    }

    if (showWebSignInDialog) {
        YouTubeSignInDialog(
            onSaveSession = viewModel::importCookiesFromWebView,
            onDismiss = { showWebSignInDialog = false },
        )
    }
}

@Composable
private fun TopStudioBar(
    cookieStatus: CookieStatus,
    onOpenCookies: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.MusicNote,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "PulseStream",
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = "SoundCloud · Local MP3/FLAC · YT Reserve",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Surface(
            shape = CircleShape,
            color =
                if (cookieStatus.isLoaded) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier =
                Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onOpenCookies)
                    .minimumInteractiveComponentSize()
                    .testTag("cookies_status_pill"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector =
                        if (cookieStatus.isLoaded) Icons.Rounded.VerifiedUser
                        else Icons.Rounded.Cookie,
                    contentDescription = "Cookies settings",
                    tint =
                        if (cookieStatus.isLoaded) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = if (cookieStatus.isLoaded) "Cookies On" else "Guest",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DiscoverPane(
    searchQuery: String,
    searchSource: SearchSource,
    searchResults: List<Track>,
    isSearching: Boolean,
    currentTrackId: String?,
    onQueryChange: (String) -> Unit,
    onSourceChange: (SearchSource) -> Unit,
    onSearch: () -> Unit,
    onQuickQuery: (String) -> Unit,
    onPlayTrack: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current

    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchSource.entries.forEach { source ->
                FilterChip(
                    selected = searchSource == source,
                    onClick = { onSourceChange(source) },
                    label = { Text(source.label) },
                    modifier = Modifier.testTag("source_chip_${source.name.lowercase()}"),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onQueryChange,
                placeholder = {
                    Text(
                        if (searchSource == SearchSource.SOUNDCLOUD) "Search SoundCloud track + artist…"
                        else "Search YouTube Reserve…"
                    )
                },
                singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Rounded.Clear, contentDescription = "Clear search")
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions =
                    KeyboardActions(
                        onSearch = {
                            focusManager.clearFocus()
                            onSearch()
                        }
                    ),
                shape = RoundedCornerShape(14.dp),
                modifier =
                    Modifier
                        .weight(1f)
                        .onPreviewKeyEvent { keyEvent ->
                            if (keyEvent.type == KeyEventType.KeyUp &&
                                (keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter)
                            ) {
                                focusManager.clearFocus()
                                onSearch()
                                true
                            } else {
                                false
                            }
                        }
                        .testTag("search_input"),
            )
            Button(
                onClick = {
                    focusManager.clearFocus()
                    onSearch()
                },
                enabled = searchQuery.isNotBlank() && !isSearching,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(54.dp).testTag("search_button"),
            ) {
                if (isSearching) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Text("Go")
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            STARTER_QUERIES.forEach { preset ->
                AssistChip(
                    onClick = { onQuickQuery(preset) },
                    label = { Text(preset) },
                    modifier = Modifier.testTag("quick_chip_${preset.lowercase().replace(' ', '_')}"),
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        if (searchResults.isEmpty() && !isSearching) {
            Box(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(
                        painter = painterResource(R.drawable.img_default_cover),
                        contentDescription = "PulseStream audio artwork",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(136.dp).clip(RoundedCornerShape(24.dp)),
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text =
                            if (searchSource == SearchSource.SOUNDCLOUD) "Search SoundCloud"
                            else "Search YouTube (Reserve)",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text =
                            "Stream tracks ad-free in the background from SoundCloud, or switch to YouTube Reserve anytime.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(searchResults, key = { it.videoId }) { track ->
                    TrackRowItem(
                        track = track,
                        isPlayingRow = track.videoId == currentTrackId,
                        isQueueMode = false,
                        onPrimaryClick = { onPlayTrack(track) },
                        onSecondaryAction = { onAddToQueue(track) },
                    )
                }
            }
        }
    }
}

@Composable
private fun QueuePane(
    queue: List<Track>,
    currentIndex: Int,
    isScanningLocal: Boolean,
    onAddLocalFolder: () -> Unit,
    onPlayIndex: (Int) -> Unit,
    onRemoveIndex: (Int) -> Unit,
    onClearQueue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Up Next (${queue.size})",
                style = MaterialTheme.typography.titleMedium,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = onAddLocalFolder,
                    enabled = !isScanningLocal,
                    modifier = Modifier.testTag("queue_add_folder_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CreateNewFolder,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Folder")
                }
                if (queue.isNotEmpty()) {
                    TextButton(
                        onClick = onClearQueue,
                        modifier = Modifier.testTag("clear_queue_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteSweep,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Clear")
                    }
                }
            }
        }

        if (queue.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Queue is empty.\nSearch tracks, import a playlist, or scan a local MP3/FLAC folder.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(queue, key = { idx, t -> "${t.videoId}_$idx" }) { index, track ->
                    TrackRowItem(
                        track = track,
                        isPlayingRow = index == currentIndex,
                        isQueueMode = true,
                        onPrimaryClick = { onPlayIndex(index) },
                        onSecondaryAction = { onRemoveIndex(index) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ImportPane(
    playlistUrl: String,
    isImporting: Boolean,
    isScanningLocal: Boolean,
    replaceQueue: Boolean,
    cookieStatus: CookieStatus,
    onUrlChange: (String) -> Unit,
    onReplaceToggle: (Boolean) -> Unit,
    onImport: () -> Unit,
    onPickLocalFolder: () -> Unit,
    onOpenCookiesDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(top = 4.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Replace current queue on import",
                style = MaterialTheme.typography.bodyLarge,
            )
            Switch(
                checked = replaceQueue,
                onCheckedChange = onReplaceToggle,
                modifier = Modifier.testTag("replace_queue_switch"),
            )
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Link,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Import Playlist by URL",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                Text(
                    text =
                        "Paste any SoundCloud set/track URL (or YouTube playlist/video link as reserve) " +
                            "to queue all tracks immediately.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = playlistUrl,
                    onValueChange = onUrlChange,
                    placeholder = { Text("https://soundcloud.com/artist/sets/…") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("playlist_url_input"),
                )

                Button(
                    onClick = onImport,
                    enabled = playlistUrl.isNotBlank() && !isImporting,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("import_playlist_button"),
                ) {
                    if (isImporting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Importing…")
                    } else {
                        Text("Import & Load Tracks")
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                    )
                    Text(
                        text = "Local Music Folder (MP3 / FLAC)",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                Text(
                    text =
                        "Select a folder on your device to recursively scan MP3 and FLAC files " +
                            "(with ID3/Vorbis metadata & artwork) into the unified player queue.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onPickLocalFolder,
                    enabled = !isScanningLocal,
                    shape = RoundedCornerShape(12.dp),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("scan_local_folder_button"),
                ) {
                    if (isScanningLocal) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Scanning MP3 / FLAC…")
                    } else {
                        Text("Choose Local Folder")
                    }
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Cookie,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                    Text(
                        text = "Account Authorization (cookies.txt)",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                Text(
                    text = cookieStatus.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color =
                        if (cookieStatus.isLoaded) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = onOpenCookiesDialog,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("manage_cookies_button"),
                ) {
                    Text(if (cookieStatus.isLoaded) "Manage cookies.txt" else "Import cookies.txt")
                }
            }
        }
    }
}
