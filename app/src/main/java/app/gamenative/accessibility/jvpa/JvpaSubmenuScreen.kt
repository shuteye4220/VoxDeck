package app.gamenative.accessibility.jvpa

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * The JVPA submenu.
 *
 * The accessible home screen organizes everything as top-level tabs with
 * drill-in from there, so the JVPA tab now opens this landing page instead of
 * dropping the user straight into the full catalog: "Browse and Install
 * Games" leads to the catalog (the previous tab content, unchanged), and
 * "Import ROMs from a Folder" leads to the same catalog with the ROM folder
 * picker already open. Section state lives here so the home screen wiring is
 * unchanged apart from which composable the JVPA tab calls.
 *
 * Opening the submenu is also the catalog refresh trigger: the fetch runs
 * lazily in the background (see [JvpaCatalog.refresh]) and swaps the game
 * list in place when it succeeds; the submenu never waits on the network.
 */
@Composable
fun JvpaSubmenuScreen(
    onGameInstalled: (installedPath: String) -> Unit,
    onGameUninstalled: () -> Unit = {},
    onAddManualFolder: () -> Unit,
) {
    val context = LocalContext.current
    var section by rememberSaveable { mutableStateOf("home") }
    var pendingFolderImport by remember { mutableStateOf(false) }
    var recipes by remember { mutableStateOf(JvpaCatalog.load(context)) }
    var catalogUpdated by remember { mutableStateOf(false) }

    // Lazy catalog refresh: fires when (and only when) this submenu is
    // composed, i.e. when the user opens the JVPA tab. JvpaCatalog.refresh
    // does the network work on a background thread; a failure silently keeps
    // the list already on screen.
    LaunchedEffect(Unit) {
        if (JvpaCatalog.refresh(context)) {
            recipes = JvpaCatalog.load(context)
            catalogUpdated = true
        }
    }

    BackHandler(enabled = section == "games") { section = "home" }

    when (section) {
        "games" -> Column(modifier = Modifier.fillMaxSize()) {
            OutlinedButton(
                onClick = { section = "home" },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Back to JVPA Menu")
            }
            Spacer(modifier = Modifier.height(8.dp))
            JvpaGamesTab(
                recipes = recipes,
                catalogUpdated = catalogUpdated,
                autoLaunchFolderImport = pendingFolderImport,
                onAutoLaunchFolderImportConsumed = { pendingFolderImport = false },
                onGameInstalled = onGameInstalled,
                onGameUninstalled = onGameUninstalled,
                onAddManualFolder = onAddManualFolder,
            )
        }
        else -> JvpaSubmenuHome(
            gameCount = recipes.size,
            onBrowseGames = { section = "games" },
            onImportRomFolder = {
                pendingFolderImport = true
                section = "games"
            },
        )
    }
}

@Composable
private fun JvpaSubmenuHome(
    gameCount: Int,
    onBrowseGames: () -> Unit,
    onImportRomFolder: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(4.dp),
    ) {
        Text(
            text = "JVPA Games",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Accessible game packages from JVPA (jeuxvideopouraveugles.fr) that run " +
                "through RetroArch. $gameCount games are in the catalog; the list refreshes " +
                "from JVPA each time you open this page.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "JVPA packages do not include game ROMs. After installing a game, give it " +
                "your own ROM: either import it from inside the game's launcher, or use " +
                "Import ROM on the game's card — EchoDeck places the file in the game's rom " +
                "folder, the same place the file would go if you copied it there yourself.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(modifier = Modifier.height(16.dp))
        Button(
            onClick = onBrowseGames,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Browse and Install Games")
        }
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = onImportRomFolder,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Import ROMs from a Folder")
        }
    }
}
