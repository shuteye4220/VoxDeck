package app.gamenative.ui.screen

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import app.gamenative.accessibility.ui.VoxDeckAccessibleHomeScreen
import app.gamenative.ui.component.LocalBarBlur
import app.gamenative.ui.component.barBlurSource
import app.gamenative.ui.component.rememberBarBlurState
import app.gamenative.ui.enums.HomeDestination
import app.gamenative.ui.model.HomeViewModel
import app.gamenative.ui.screen.downloads.HomeDownloadsScreen
import app.gamenative.ui.screen.library.HomeLibraryScreen
import app.gamenative.ui.theme.PluviaTheme
import app.gamenative.ui.theme.ThemeBackdrop

@Composable
fun HomeScreen(
    viewModel: HomeViewModel = hiltViewModel(),
    onChat: (Long) -> Unit,
    onClickExit: () -> Unit,
    onClickPlay: (String, Boolean) -> Unit,
    onTestGraphics: (String) -> Unit,
    onPlayWithDiagnostics: (String) -> Unit,
    onAiDebugRun: (String) -> Unit,
    onLogout: () -> Unit,
    onNavigateRoute: (String) -> Unit,
    onGoOnline: () -> Unit,
    isOffline: Boolean = false,
    isSteamConnected: Boolean = false,
) {
    val homeState by viewModel.homeState.collectAsStateWithLifecycle()
    // VoxDeck defaults to the screen-reader-first Accessible Home Shell;
    // users can switch to the Classic Visual View at any time from the top bar.
    var useAccessibleShell by rememberSaveable { mutableStateOf(true) }

    // Pressing back while logged in, return from Downloads/Classic View first before confirming exit.
    BackHandler {
        if (homeState.currentDestination != HomeDestination.Library) {
            viewModel.onDestination(HomeDestination.Library)
        } else if (!useAccessibleShell) {
            useAccessibleShell = true
            VoxDeckSpeechRouter.announce("Returned to EchoDeck Accessible Home")
        } else {
            onClickExit()
        }
    }

    val content: @Composable () -> Unit = {
        when (homeState.currentDestination) {
            HomeDestination.Library -> if (useAccessibleShell) {
                VoxDeckAccessibleHomeScreen(
                    onClickPlay = onClickPlay,
                    onNavigateRoute = onNavigateRoute,
                    onDownloadsClick = { viewModel.onDestination(HomeDestination.Downloads) },
                    onGoOnline = onGoOnline,
                    onLogout = onLogout,
                    onSwitchToClassicView = {
                        useAccessibleShell = false
                        VoxDeckSpeechRouter.announce("Switched to Classic Visual View. Tap Accessible Home at the top to return.")
                    },
                    isOffline = isOffline,
                    isSteamConnected = isSteamConnected,
                )
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 2.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Classic View",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Button(
                                onClick = {
                                    useAccessibleShell = true
                                    VoxDeckSpeechRouter.announce("Returned to EchoDeck Accessible Home")
                                },
                                modifier = Modifier.semantics {
                                    contentDescription = "Return to EchoDeck Accessible Home"
                                },
                            ) {
                                Text(
                                    text = "Accessible Home",
                                    modifier = Modifier.clearAndSetSemantics {},
                                )
                            }
                        }
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        HomeLibraryScreen(
                            onClickPlay = onClickPlay,
                            onTestGraphics = onTestGraphics,
                            onPlayWithDiagnostics = onPlayWithDiagnostics,
                            onAiDebugRun = onAiDebugRun,
                            onNavigateRoute = onNavigateRoute,
                            onLogout = onLogout,
                            onGoOnline = onGoOnline,
                            onDownloadsClick = { viewModel.onDestination(HomeDestination.Downloads) },
                            isOffline = isOffline,
                            isSteamConnected = isSteamConnected,
                        )
                    }
                }
            }
            HomeDestination.Downloads -> HomeDownloadsScreen(
                onBack = { viewModel.onDestination(HomeDestination.Library) },
                onClickPlay = onClickPlay,
                onTestGraphics = onTestGraphics,
                onPlayWithDiagnostics = onPlayWithDiagnostics,
                onAiDebugRun = onAiDebugRun,
            )
        }
    }
    val barBlur = rememberBarBlurState()
    if (PluviaTheme.hasBackdrop) {
        Box(modifier = Modifier.fillMaxSize()) {
            ThemeBackdrop(modifier = Modifier.barBlurSource(barBlur))
            if (barBlur == null) content() else CompositionLocalProvider(LocalBarBlur provides barBlur, content)
        }
    } else {
        if (barBlur == null) content() else CompositionLocalProvider(LocalBarBlur provides barBlur, content)
    }
}

@Preview(uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL)
@Preview(
    uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL,
    device = "spec:width=1080px,height=1920px,dpi=440,orientation=landscape",
)
@Composable
private fun Preview_HomeScreenContent() {
    PluviaTheme {
        var destination: HomeDestination by remember {
            mutableStateOf(HomeDestination.Library)
        }
        HomeScreen(
            onChat = {},
            onClickPlay = { _, _ -> },
            onTestGraphics = { },
            onPlayWithDiagnostics = { },
            onAiDebugRun = { },
            onLogout = {},
            onNavigateRoute = {},
            onClickExit = {},
            onGoOnline = {},
        )
    }
}
