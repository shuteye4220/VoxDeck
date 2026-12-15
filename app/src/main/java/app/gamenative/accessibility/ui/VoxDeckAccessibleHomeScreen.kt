package app.gamenative.accessibility.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.gamenative.BuildConfig
import app.gamenative.accessibility.speech.VoxDeckSpeechBridgeServer
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import app.gamenative.service.SteamService
import app.gamenative.service.amazon.AmazonService
import app.gamenative.service.epic.EpicService
import app.gamenative.service.gog.GOGService
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.ui.component.dialog.ContainerConfigDialog
import app.gamenative.ui.component.dialog.Html5DialogOptions
import app.gamenative.ui.components.rememberCustomGameFolderPicker
import app.gamenative.ui.model.LibraryViewModel
import app.gamenative.ui.screen.PluviaScreen
import app.gamenative.ui.screen.auth.AmazonOAuthActivity
import app.gamenative.ui.screen.auth.EpicOAuthActivity
import app.gamenative.ui.screen.auth.GOGOAuthActivity
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomGameScanner
import com.winlator.container.ContainerData
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

private enum class VoxDeckTab(val title: String) {
    LIBRARY("My Library"),
    AUDIOGAME_MANAGER("Audiogame Manager"),
    JVPA_GAMES("JVPA Games"),
    ACCESSIBILITY_MODS("Accessibility Mods"),
    LINUX_GAMES("Linux Games"),
    STORES_SETTINGS("Stores & Settings"),
}

private enum class LibrarySourceFilter(val label: String) {
    ALL("All"),
    BLIND_ACCESSIBLE("Blind-Accessible"),
    INSTALLED("Installed"),
    LOCAL("Local / Custom"),
    STEAM("Steam"),
    GOG("GOG"),
    EPIC("Epic"),
    AMAZON("Amazon"),
}

/**
 * Screen-reader-first accessible home shell for VoxDeck.
 *
 * Designed for TalkBack, BackTalk, SandFly, and physical keyboard navigation:
 * clean headings, explicit action labels, zero animated visual carousels, and
 * instant switching to GameNative's classic visual view whenever desired.
 */
@Composable
fun VoxDeckAccessibleHomeScreen(
    libraryViewModel: LibraryViewModel = hiltViewModel(),
    onClickPlay: (String, Boolean) -> Unit,
    onNavigateRoute: (String) -> Unit,
    onDownloadsClick: () -> Unit,
    onGoOnline: () -> Unit,
    onLogout: () -> Unit,
    onSwitchToClassicView: () -> Unit,
    isOffline: Boolean,
    isSteamConnected: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val libraryState by libraryViewModel.state.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableStateOf(VoxDeckTab.LIBRARY) }
    var sourceFilter by rememberSaveable { mutableStateOf(LibrarySourceFilter.ALL) }
    var searchText by rememberSaveable { mutableStateOf(libraryState.searchQuery) }
    var pendingUninstallItem by remember { mutableStateOf<LibraryItem?>(null) }
    var uninstallingAppId by remember { mutableStateOf<String?>(null) }
    var libraryStatusMessage by remember { mutableStateOf("") }
    var pendingExePickItem by remember { mutableStateOf<LibraryItem?>(null) }
    var pendingExeCandidates by remember { mutableStateOf<List<String>>(emptyList()) }
    var showHelpDialog by rememberSaveable { mutableStateOf(false) }
    var speechTestStatus by remember { mutableStateOf("") }
    var editContainerItem by remember { mutableStateOf<LibraryItem?>(null) }
    var editContainerData by remember { mutableStateOf<ContainerData?>(null) }

    val folderPicker = rememberCustomGameFolderPicker(
        onPathSelected = { selectedPath ->
            libraryViewModel.addCustomGameFolder(selectedPath)
            VoxDeckSpeechRouter.announce("Added local game folder")
        },
        onFailure = { reason ->
            VoxDeckSpeechRouter.announce("Could not add folder: $reason")
        },
    )

    Scaffold(
        topBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (BuildConfig.SENSE) "EchoDeck Sense" else "EchoDeck",
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { showHelpDialog = true },
                            modifier = Modifier.semantics {
                                contentDescription = if (BuildConfig.SENSE) "Help" else "Help: controls and gestures"
                            },
                        ) {
                            Text(
                                text = "Help",
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                        if (!BuildConfig.SENSE) {
                            TextButton(
                                onClick = onSwitchToClassicView,
                                modifier = Modifier.semantics {
                                    contentDescription = "Classic visual view"
                                },
                            ) {
                                Text(
                                    text = "Classic View",
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            }
                        }
                    }
                }

                ScrollableTabRow(
                    selectedTabIndex = selectedTab.ordinal,
                    edgePadding = 8.dp,
                ) {
                    VoxDeckTab.entries.forEach { tab ->
                        val isSelected = tab == selectedTab
                        Tab(
                            selected = isSelected,
                            onClick = { selectedTab = tab },
                            modifier = Modifier.semantics {
                                role = Role.Tab
                                selected = isSelected
                            },
                            text = { Text(tab.title) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            when (selectedTab) {
                VoxDeckTab.LIBRARY -> AccessibleLibraryTab(
                    items = libraryState.appInfoList,
                    searchText = searchText,
                    sourceFilter = sourceFilter,
                    isLoading = libraryState.isLoading,
                    uninstallingAppId = uninstallingAppId,
                    statusMessage = libraryStatusMessage,
                    onSearchChange = { query ->
                        searchText = query
                        libraryViewModel.onSearchQuery(query)
                    },
                    onFilterChange = { sourceFilter = it },
                    onAddLocalFolder = { folderPicker.launchPicker() },
                    onRefresh = {
                        libraryViewModel.onRefresh()
                        VoxDeckSpeechRouter.announce("Refreshing library")
                    },
                    onPlay = { item ->
                        if (item.gameSource == GameSource.CUSTOM_GAME) {
                            scope.launch {
                                val resolved = withContext(Dispatchers.IO) {
                                    val folder = CustomGameScanner.getFolderPathFromAppId(item.appId)
                                    val existing = runCatching {
                                        if (ContainerUtils.hasContainer(context, item.appId)) {
                                            CustomGameScanner.getLaunchExecutable(ContainerUtils.getContainer(context, item.appId))
                                        } else {
                                            folder?.let { CustomGameScanner.findUniqueExeRelativeToFolder(it) }.orEmpty()
                                        }
                                    }.getOrDefault("")
                                    val candidates = if (existing.isEmpty() && folder != null) {
                                        CustomGameScanner.findAllValidExeFiles(folder)
                                    } else {
                                        emptyList()
                                    }
                                    Triple(folder, existing, candidates)
                                }
                                val (_, existingExe, candidates) = resolved
                                if (existingExe.isNotEmpty() || candidates.isEmpty()) {
                                    onClickPlay(item.appId, false)
                                } else if (candidates.size == 1) {
                                    val folder = resolved.first
                                    if (folder != null) {
                                        withContext(Dispatchers.IO) {
                                            runCatching {
                                                File(folder, AudiogameInstaller.LAUNCHER_HINT_FILE).writeText(candidates.first())
                                            }
                                        }
                                    }
                                    onClickPlay(item.appId, false)
                                } else {
                                    pendingExePickItem = item
                                    pendingExeCandidates = candidates
                                    VoxDeckSpeechRouter.announce(
                                        "Choose an executable to run for ${item.name}. ${candidates.size} options found.",
                                    )
                                }
                            }
                        } else {
                            onClickPlay(item.appId, false)
                        }
                    },
                    onOpenContainer = { item -> onClickPlay(item.appId, true) },
                    onEditContainer = { item ->
                        scope.launch {
                            val data = withContext(Dispatchers.IO) {
                                runCatching {
                                    ContainerUtils.toContainerData(ContainerUtils.getOrCreateContainer(context, item.appId))
                                }.onFailure { Timber.w(it, "[VoxDeck] Couldn't load container for %s", item.appId) }
                                    .getOrNull()
                            }
                            if (data != null) {
                                editContainerData = data
                                editContainerItem = item
                            } else {
                                libraryStatusMessage = "Couldn't open the container settings for ${item.name}."
                            }
                        }
                    },
                    onRequestUninstall = { item -> pendingUninstallItem = item },
                )

                VoxDeckTab.AUDIOGAME_MANAGER -> app.gamenative.accessibility.agm.AudiogameManagerTab(
                    onGameInstalled = { installedPath ->
                        libraryViewModel.addCustomGameFolder(installedPath)
                    },
                    onGameUninstalled = {
                        libraryViewModel.onRefresh()
                    },
                    onAddManualFolder = { folderPicker.launchPicker() },
                )

                VoxDeckTab.JVPA_GAMES -> app.gamenative.accessibility.jvpa.JvpaSubmenuScreen(
                    onGameInstalled = { installedPath ->
                        libraryViewModel.addCustomGameFolder(installedPath)
                    },
                    onGameUninstalled = {
                        libraryViewModel.onRefresh()
                    },
                    onAddManualFolder = { folderPicker.launchPicker() },
                )

                VoxDeckTab.ACCESSIBILITY_MODS -> app.gamenative.accessibility.mods.AccessibilityModsTab(
                    libraryItems = libraryState.appInfoList,
                    onPlayLibraryItem = { item -> onClickPlay(item.appId, false) },
                    onOpenStores = { selectedTab = VoxDeckTab.STORES_SETTINGS },
                )

                VoxDeckTab.LINUX_GAMES -> app.gamenative.accessibility.lgm.LinuxGamesTab(
                    onOpenAccessibilityMods = { selectedTab = VoxDeckTab.ACCESSIBILITY_MODS },
                    onOpenAudiogameManager = { selectedTab = VoxDeckTab.AUDIOGAME_MANAGER },
                )

                VoxDeckTab.STORES_SETTINGS -> AccessibleStoresAndSettingsTab(
                    isSteamLoggedIn = SteamService.isLoggedIn,
                    isGogSignedIn = GOGService.hasStoredCredentials(context),
                    isEpicSignedIn = EpicService.hasStoredCredentials(context),
                    isAmazonSignedIn = AmazonService.hasStoredCredentials(context),
                    onSignInSteam = { onNavigateRoute(PluviaScreen.LoginUser.route) },
                    onLogoutSteam = onLogout,
                    onSignInGog = { context.startActivity(Intent(context, GOGOAuthActivity::class.java)) },
                    onSignInEpic = { context.startActivity(Intent(context, EpicOAuthActivity::class.java)) },
                    onSignInAmazon = { context.startActivity(Intent(context, AmazonOAuthActivity::class.java)) },
                    onOpenDownloads = onDownloadsClick,
                    onOpenSettings = { onNavigateRoute(PluviaScreen.Settings.route) },
                    onOpenHelp = { showHelpDialog = true },
                    speechTestStatus = speechTestStatus,
                    onTestSpeech = {
                        speechTestStatus = "Testing speech…"
                        scope.launch {
                            VoxDeckSpeechRouter.reconnectIfNeeded(context)
                            // Binding is asynchronous; give the screen reader a moment to connect.
                            delay(1500)
                            val backend = VoxDeckSpeechRouter.activeBackend().name
                            val port = VoxDeckSpeechBridgeServer.activePort
                            VoxDeckSpeechRouter.announce(
                                "EchoDeck speech test. Active backend is $backend. Bridge port is $port.",
                            )
                            // Shown in a live region, so the screen reader reads it itself even
                            // when the bridge above can't speak.
                            speechTestStatus = VoxDeckSpeechRouter.describeStatus()
                        }
                    },
                    onSwitchToClassicView = onSwitchToClassicView,
                )
            }
        }
    }

    val itemForContainer = editContainerItem
    val dataForContainer = editContainerData
    if (itemForContainer != null && dataForContainer != null) {
        val closeContainerSettings = {
            editContainerItem = null
            editContainerData = null
        }
        ContainerConfigDialog(
            title = "${itemForContainer.name.ifBlank { itemForContainer.appId }} container settings",
            initialConfig = dataForContainer,
            onDismissRequest = closeContainerSettings,
            onSave = { newConfig ->
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching { ContainerUtils.applyToContainer(context, itemForContainer.appId, newConfig) }
                            .onFailure { Timber.w(it, "[VoxDeck] Couldn't save container for %s", itemForContainer.appId) }
                            .isSuccess
                    }
                    closeContainerSettings()
                    libraryStatusMessage = if (saved) {
                        "Saved container settings for ${itemForContainer.name}."
                    } else {
                        "Couldn't save container settings for ${itemForContainer.name}."
                    }
                    VoxDeckSpeechRouter.announce(libraryStatusMessage)
                }
            },
            // Same as the classic view's generic editor: the web version entry only shows for
            // a container that already uses it.
            html5 = Html5DialogOptions(
                appId = itemForContainer.appId,
                available = false,
                onSave = { newConfig, onComplete ->
                    scope.launch {
                        try {
                            if (ContainerUtils.applyToContainerGated(context, itemForContainer.appId, newConfig)) {
                                closeContainerSettings()
                            }
                        } finally {
                            onComplete()
                        }
                    }
                },
            ),
        )
    }

    pendingUninstallItem?.let { item ->
        val displayName = item.name.ifBlank { item.appId }
        val deletesFiles = remember(item.appId) {
            VoxDeckGameUninstaller.deletesGameFilesOnDisk(context, item)
        }
        val confirmBody = when {
            item.gameSource == GameSource.CUSTOM_GAME && deletesFiles ->
                "This will remove $displayName, its game files, and its Wine container from EchoDeck."
            item.gameSource == GameSource.CUSTOM_GAME ->
                "This will remove $displayName from EchoDeck and delete its Wine container. Your original folder on storage will not be deleted."
            else ->
                "This will uninstall $displayName and delete its downloaded files and Wine container from this device. You can reinstall it later from your library."
        }
        AlertDialog(
            onDismissRequest = { pendingUninstallItem = null },
            title = { Text("Uninstall $displayName?") },
            text = { Text(confirmBody) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUninstallItem = null
                        uninstallingAppId = item.appId
                        libraryStatusMessage = "Uninstalling $displayName..."
                        VoxDeckSpeechRouter.announce("Uninstalling $displayName")
                        scope.launch {
                            val result = VoxDeckGameUninstaller.uninstall(context, item)
                            uninstallingAppId = null
                            result.onSuccess { msg ->
                                libraryStatusMessage = msg
                                VoxDeckSpeechRouter.announce(msg)
                                libraryViewModel.onRefresh()
                            }.onFailure { err ->
                                libraryStatusMessage = "Could not uninstall $displayName: ${err.message}"
                                VoxDeckSpeechRouter.announce(libraryStatusMessage)
                            }
                        }
                    },
                ) {
                    Text("Uninstall", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUninstallItem = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showHelpDialog) {
        VoxDeckHelpDialog(
            onDismiss = { showHelpDialog = false },
        )
    }

    pendingExePickItem?.let { item ->
        val displayName = item.name.ifBlank { item.appId }
        AlertDialog(
            onDismissRequest = {
                pendingExePickItem = null
                pendingExeCandidates = emptyList()
            },
            title = { Text("Choose executable for $displayName") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(pendingExeCandidates) { relExe ->
                        OutlinedButton(
                            onClick = {
                                val chosenItem = item
                                pendingExePickItem = null
                                pendingExeCandidates = emptyList()
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        val folder = CustomGameScanner.getFolderPathFromAppId(chosenItem.appId)
                                        if (folder != null) {
                                            runCatching {
                                                File(folder, AudiogameInstaller.LAUNCHER_HINT_FILE).writeText(relExe)
                                            }
                                        }
                                        runCatching {
                                            if (ContainerUtils.hasContainer(context, chosenItem.appId)) {
                                                val c = ContainerUtils.getContainer(context, chosenItem.appId)
                                                c.executablePath = relExe
                                                c.saveData()
                                            }
                                        }
                                    }
                                    VoxDeckSpeechRouter.announce("Launching ${File(relExe).name}")
                                    onClickPlay(chosenItem.appId, false)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(relExe)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingExePickItem = null
                        pendingExeCandidates = emptyList()
                    },
                ) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun AccessibleLibraryTab(
    items: List<LibraryItem>,
    searchText: String,
    sourceFilter: LibrarySourceFilter,
    isLoading: Boolean,
    uninstallingAppId: String?,
    statusMessage: String,
    onSearchChange: (String) -> Unit,
    onFilterChange: (LibrarySourceFilter) -> Unit,
    onAddLocalFolder: () -> Unit,
    onRefresh: () -> Unit,
    onPlay: (LibraryItem) -> Unit,
    onOpenContainer: (LibraryItem) -> Unit,
    onEditContainer: (LibraryItem) -> Unit,
    onRequestUninstall: (LibraryItem) -> Unit,
) {
    val context = LocalContext.current
    val blindCatalog = remember(context) {
        app.gamenative.accessibility.mods.BlindAccessibleCatalog.loadGames(context)
    }
    val filtered = remember(items, searchText, sourceFilter, blindCatalog) {
        items.filter { item ->
            if (item.isRecommended || item.isRecTeaser || item.isRecLoading) return@filter false
            val matchesSource = when (sourceFilter) {
                LibrarySourceFilter.ALL -> true
                LibrarySourceFilter.BLIND_ACCESSIBLE ->
                    item.gameSource == GameSource.CUSTOM_GAME ||
                        app.gamenative.accessibility.mods.BlindAccessibleCatalog.matchLibraryItem(item, blindCatalog) != null
                LibrarySourceFilter.INSTALLED -> item.isInstalled
                LibrarySourceFilter.LOCAL -> item.gameSource == GameSource.CUSTOM_GAME
                LibrarySourceFilter.STEAM -> item.gameSource == GameSource.STEAM
                LibrarySourceFilter.GOG -> item.gameSource == GameSource.GOG
                LibrarySourceFilter.EPIC -> item.gameSource == GameSource.EPIC
                LibrarySourceFilter.AMAZON -> item.gameSource == GameSource.AMAZON
            }
            val matchesSearch = searchText.isBlank() ||
                item.name.contains(searchText, ignoreCase = true)
            matchesSource && matchesSearch
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = searchText,
            onValueChange = onSearchChange,
            label = { Text("Search games") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items(LibrarySourceFilter.entries) { filter ->
                FilterChip(
                    selected = filter == sourceFilter,
                    onClick = { onFilterChange(filter) },
                    label = { Text(filter.label) },
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Button(
                onClick = onAddLocalFolder,
                modifier = Modifier.weight(1f),
            ) {
                Text("Add Local Game")
            }
            OutlinedButton(
                onClick = onRefresh,
                modifier = Modifier.weight(1f),
            ) {
                Text("Refresh")
            }
        }

        if (statusMessage.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Text(
            text = if (isLoading) "Loading library..." else "${filtered.size} game(s) shown",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.semantics { heading() },
        )

        Spacer(modifier = Modifier.height(8.dp))

        if (filtered.isEmpty() && !isLoading) {
            Text(
                text = "No games match this filter yet. Tap Add Local Game to pick a Windows game folder, or open Stores & Settings to sign in to Steam, GOG, Epic, or Amazon.",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(filtered, key = { it.appId }) { item ->
                    AccessibleLibraryGameCard(
                        item = item,
                        isUninstalling = uninstallingAppId == item.appId,
                        anyUninstallBusy = uninstallingAppId != null,
                        onPlay = { onPlay(item) },
                        onOpenContainer = { onOpenContainer(item) },
                        onEditContainer = { onEditContainer(item) },
                        onUninstall = { onRequestUninstall(item) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AccessibleLibraryGameCard(
    item: LibraryItem,
    isUninstalling: Boolean,
    anyUninstallBusy: Boolean,
    onPlay: () -> Unit,
    onOpenContainer: () -> Unit,
    onEditContainer: () -> Unit,
    onUninstall: () -> Unit,
) {
    val sourceLabel = when (item.gameSource) {
        GameSource.CUSTOM_GAME -> "Local game"
        GameSource.STEAM -> "Steam"
        GameSource.GOG -> "GOG"
        GameSource.EPIC -> "Epic Games"
        GameSource.AMAZON -> "Amazon Games"
        GameSource.EA -> "EA"
        GameSource.UBISOFT -> "Ubisoft"
    }
    val canLaunchInstalled = item.isInstalled || item.gameSource == GameSource.CUSTOM_GAME
    val statusLabel = if (canLaunchInstalled) {
        "Installed"
    } else {
        "Not installed"
    }

    val name = item.name.ifBlank { item.appId }
    val playLabel = if (canLaunchInstalled) "Play" else "Install and play"

    // For screen readers the whole card is one item: double-tap plays, and the other buttons are
    // custom actions, so each game is a single swipe. The buttons below stay for touch and sight.
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clearAndSetSemantics {
                contentDescription = buildString {
                    append(name).append(", ").append(sourceLabel).append(", ").append(statusLabel)
                    if (isUninstalling) append(", uninstalling")
                }
                heading()
                if (!anyUninstallBusy) {
                    onClick(label = playLabel) { onPlay(); true }
                    customActions = buildList {
                        add(CustomAccessibilityAction("Open container") { onOpenContainer(); true })
                        add(CustomAccessibilityAction("Edit container") { onEditContainer(); true })
                        if (canLaunchInstalled) {
                            add(CustomAccessibilityAction("Uninstall") { onUninstall(); true })
                        }
                    }
                }
            },
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = name,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = "$sourceLabel, $statusLabel",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = onPlay,
                    enabled = !anyUninstallBusy,
                    modifier = Modifier
                        .weight(1f)
                        .semantics {
                            contentDescription = if (canLaunchInstalled) {
                                "Play ${item.name}"
                            } else {
                                "Install and play ${item.name}"
                            }
                        },
                ) {
                    Text(
                        text = if (canLaunchInstalled) "Play" else "Install / Play",
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
                OutlinedButton(
                    onClick = onOpenContainer,
                    enabled = !anyUninstallBusy,
                    modifier = Modifier
                        .weight(1f)
                        .semantics {
                            contentDescription = "Open container for ${item.name}"
                        },
                ) {
                    Text(
                        text = "Container",
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(
                onClick = onEditContainer,
                enabled = !anyUninstallBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = "Edit container settings for ${item.name}"
                    },
            ) {
                Text(
                    text = "Edit Container",
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
            if (canLaunchInstalled) {
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onUninstall,
                    enabled = !anyUninstallBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = if (isUninstalling) {
                                "Uninstalling ${item.name}"
                            } else {
                                "Uninstall ${item.name}"
                            }
                        },
                ) {
                    Text(
                        text = if (isUninstalling) "Uninstalling..." else "Uninstall",
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        }
    }
}

@Composable
private fun AccessiblePhasePlaceholderTab(
    heading: String,
    description: String,
    primaryActionLabel: String,
    onPrimaryAction: () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        Text(
            text = heading,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyLarge,
        )
        Button(
            onClick = onPrimaryAction,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(primaryActionLabel)
        }
    }
}

@Composable
private fun AccessibleStoresAndSettingsTab(
    isSteamLoggedIn: Boolean,
    isGogSignedIn: Boolean,
    isEpicSignedIn: Boolean,
    isAmazonSignedIn: Boolean,
    onSignInSteam: () -> Unit,
    onLogoutSteam: () -> Unit,
    onSignInGog: () -> Unit,
    onSignInEpic: () -> Unit,
    onSignInAmazon: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenHelp: () -> Unit,
    speechTestStatus: String,
    onTestSpeech: () -> Unit,
    onSwitchToClassicView: () -> Unit,
) {
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item {
            Text(
                text = "Game Stores",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
        }
        item {
            if (isSteamLoggedIn) {
                OutlinedButton(onClick = onLogoutSteam, modifier = Modifier.fillMaxWidth()) {
                    Text("Steam: Signed In (Tap to Sign Out)")
                }
            } else {
                Button(onClick = onSignInSteam, modifier = Modifier.fillMaxWidth()) {
                    Text("Sign In to Steam")
                }
            }
        }
        item {
            OutlinedButton(onClick = onSignInGog, modifier = Modifier.fillMaxWidth()) {
                Text(if (isGogSignedIn) "GOG: Signed In" else "Sign In to GOG")
            }
        }
        item {
            OutlinedButton(onClick = onSignInEpic, modifier = Modifier.fillMaxWidth()) {
                Text(if (isEpicSignedIn) "Epic Games: Signed In" else "Sign In to Epic Games")
            }
        }
        item {
            OutlinedButton(onClick = onSignInAmazon, modifier = Modifier.fillMaxWidth()) {
                Text(if (isAmazonSignedIn) "Amazon Games: Signed In" else "Sign In to Amazon Games")
            }
        }
        item { HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp)) }
        item {
            Text(
                text = "EchoDeck Accessibility & Tools",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
        }
        if (!BuildConfig.SENSE) item {
            var preferredBackend by remember { mutableStateOf(VoxDeckSpeechRouter.preferredBackend) }
            val context = LocalContext.current
            OutlinedButton(
                onClick = {
                    val next = if (preferredBackend == VoxDeckSpeechRouter.PreferredBackend.SCREEN_READER) {
                        VoxDeckSpeechRouter.PreferredBackend.ANDROID_TTS
                    } else {
                        VoxDeckSpeechRouter.PreferredBackend.SCREEN_READER
                    }
                    preferredBackend = next
                    VoxDeckSpeechRouter.setPreferredBackend(context, next)
                    VoxDeckSpeechRouter.announce("Speech output set to ${next.label}")
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Game Speech Output: ${preferredBackend.label}")
            }
        }
        item {
            var lowLatencyAudio by remember { mutableStateOf(app.gamenative.PrefManager.pulseaudioLowLatency) }
            OutlinedButton(
                onClick = {
                    val next = !lowLatencyAudio
                    lowLatencyAudio = next
                    app.gamenative.PrefManager.pulseaudioLowLatency = next
                    VoxDeckSpeechRouter.announce(
                        if (next) "Low-latency audio enabled" else "Low-latency audio disabled",
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Low-Latency Audio (PulseAudio): ${if (lowLatencyAudio) "On" else "Off"}")
            }
        }
        item {
            OutlinedButton(onClick = onOpenHelp, modifier = Modifier.fillMaxWidth()) {
                Text(if (BuildConfig.SENSE) "Keys Help" else "Controls & Gestures Help")
            }
        }
        item {
            Button(onClick = onTestSpeech, modifier = Modifier.fillMaxWidth()) {
                Text("Test Speech Bridge")
            }
        }
        if (speechTestStatus.isNotBlank()) {
            item {
                Text(
                    text = speechTestStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        item {
            OutlinedButton(onClick = onOpenDownloads, modifier = Modifier.fillMaxWidth()) {
                Text("Downloads")
            }
        }
        item {
            OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
                Text("App Settings")
            }
        }
        if (!BuildConfig.SENSE) item {
            OutlinedButton(onClick = onSwitchToClassicView, modifier = Modifier.fillMaxWidth()) {
                Text("Switch to Classic Visual View")
            }
        }
    }
}
