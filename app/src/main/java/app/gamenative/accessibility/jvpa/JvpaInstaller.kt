package app.gamenative.accessibility.jvpa

import android.content.Context
import app.gamenative.PrefManager
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.accessibility.agm.AudiogameRecipe
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomGameScanner
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Installs JVPA Games packages into VoxDeck.
 *
 * Downloading, extracting, speech-DLL patching, and launcher resolution are
 * the Audiogame Manager installer's generic machinery ([AudiogameInstaller]);
 * this object only gives JVPA its own install root
 * (filesDir/VoxDeck/JVPAGames) and download cache, plus the matching
 * uninstall, so JVPA titles live apart from Audiogame Manager titles.
 */
object JvpaInstaller {

    const val COLLECTION_DIR_NAME = "JVPAGames"
    private const val CACHE_DIR_NAME = "voxdeck-jvpa"

    fun gamesRootDir(context: Context): File =
        AudiogameInstaller.gamesRootDir(context, COLLECTION_DIR_NAME)

    fun gameInstallDir(context: Context, recipe: AudiogameRecipe): File =
        AudiogameInstaller.gameInstallDir(context, recipe, COLLECTION_DIR_NAME)

    fun isInstalled(context: Context, recipe: AudiogameRecipe): Boolean =
        AudiogameInstaller.isInstalled(context, recipe, COLLECTION_DIR_NAME)

    fun isJvpaGameFolder(context: Context, folderPath: String): Boolean {
        val internalRoot = gamesRootDir(context).absolutePath.trimEnd('/') + "/"
        if (folderPath.startsWith(internalRoot)) return true
        val legacyExt = context.getExternalFilesDir(null)?.let {
            File(it, "EchoDeck/$COLLECTION_DIR_NAME").absolutePath.trimEnd('/') + "/"
        }
        return legacyExt != null && folderPath.startsWith(legacyExt)
    }

    suspend fun install(
        context: Context,
        recipe: AudiogameRecipe,
        onProgress: (status: String) -> Unit,
    ): Result<File> = AudiogameInstaller.install(
        context = context,
        recipe = recipe,
        onProgress = onProgress,
        collectionDirName = COLLECTION_DIR_NAME,
        cacheDirName = CACHE_DIR_NAME,
    )

    /**
     * Uninstalls a JVPA title: deletes its Wine container, removes its files
     * and download cache, and unregisters its folder from My Library.
     * Mirrors VoxDeckGameUninstaller's uninstallAudiogame for the JVPA root.
     */
    suspend fun uninstall(
        context: Context,
        recipe: AudiogameRecipe,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val candidateDirs = buildList {
                add(gameInstallDir(context, recipe))
                context.getExternalFilesDir(null)?.let { ext ->
                    add(File(ext, "EchoDeck/$COLLECTION_DIR_NAME/${recipe.id}"))
                }
            }

            val manualFolders = PrefManager.customGameManualFolders.toMutableSet()
            var manualChanged = false

            for (dir in candidateDirs) {
                val path = dir.absolutePath
                val appId = runCatching {
                    CustomGameScanner.createLibraryItemFromFolder(path)?.appId
                }.getOrNull()
                if (appId != null) {
                    withContext(Dispatchers.Main) {
                        ContainerUtils.deleteContainer(context, appId)
                    }
                }
                if (dir.exists()) {
                    dir.deleteRecursively()
                }
                if (manualFolders.remove(path)) {
                    manualChanged = true
                }
            }

            File(context.cacheDir, "$CACHE_DIR_NAME/${recipe.id}").deleteRecursively()

            if (manualChanged) {
                PrefManager.customGameManualFolders = manualFolders
            }
            CustomGameScanner.invalidateCache()
            Result.success("Uninstalled ${recipe.name}")
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckJVPA] Failed to uninstall %s", recipe.name)
            Result.failure(e)
        }
    }
}
