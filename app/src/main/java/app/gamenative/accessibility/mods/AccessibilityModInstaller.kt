package app.gamenative.accessibility.mods

import android.content.Context
import app.gamenative.accessibility.agm.AudiogameInstaller
import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import app.gamenative.service.SteamService
import app.gamenative.service.amazon.AmazonService
import app.gamenative.service.epic.EpicService
import app.gamenative.service.gog.GOGService
import app.gamenative.utils.ContainerUtils
import app.gamenative.utils.CustomGameScanner
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

data class GitHubReleaseAsset(
    val tagName: String,
    val assetName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

data class InstalledModRecord(
    val recipeId: String,
    val modName: String,
    val versionTag: String,
    val installedAtMs: Long,
    val relativePaths: List<String>,
)

/**
 * Reusable GitHub Releases mod loader & accessibility mod installer supporting:
 * MelonLoader, BepInEx, Reloaded-II, SMAPI, ModTheSpire, and Lovely Injector.
 *
 * Automatically patches any bundled Tolk/NVDA DLLs with VoxDeck's architecture-matching
 * bridge DLLs, updates container WINEDLLOVERRIDES, and tracks installed files for clean uninstall.
 */
object AccessibilityModInstaller {

    private const val MANIFEST_FILE = ".voxdeck_mods.json"

    /**
     * Resolves the game's installed directory on disk across Steam, GOG, Epic, Amazon, and Local games.
     */
    fun resolveGameInstallDir(item: LibraryItem): File? {
        val path = when (item.gameSource) {
            GameSource.STEAM -> runCatching { SteamService.getAppDirPath(item.gameId) }.getOrNull()
            GameSource.GOG -> runCatching { GOGService.getInstallPath(item.appId) }.getOrNull()
            GameSource.EPIC -> runCatching { EpicService.getInstallPath(item.gameId) }.getOrNull()
            GameSource.AMAZON -> runCatching { AmazonService.getInstallPathByAppId(item.gameId) }.getOrNull()
            GameSource.CUSTOM_GAME -> CustomGameScanner.getFolderPathFromAppId(item.appId)
            GameSource.EA, GameSource.UBISOFT -> null
        } ?: return null
        val dir = File(path)
        return if (dir.isDirectory) dir else null
    }

    /**
     * Finds the owned/installed LibraryItem matching a recipe (by Steam AppID first, then normalized title).
     */
    fun findMatchingLibraryItem(
        recipe: AccessibilityModRecipe,
        libraryItems: List<LibraryItem>,
    ): LibraryItem? {
        if (recipe.steamAppId > 0) {
            val steamMatch = libraryItems.firstOrNull {
                it.gameSource == GameSource.STEAM && it.gameId == recipe.steamAppId
            }
            if (steamMatch != null) return steamMatch
        }
        val normRecipe = BlindAccessibleCatalog.normalizeTitle(recipe.gameName)
        return libraryItems.firstOrNull {
            BlindAccessibleCatalog.normalizeTitle(it.name) == normRecipe
        }
    }

    fun getInstalledRecord(gameDir: File, recipeId: String): InstalledModRecord? =
        readManifest(gameDir)[recipeId]

    /**
     * Checks GitHub Releases for the latest available tag of [recipe.modRepo].
     */
    suspend fun checkLatestRelease(recipe: AccessibilityModRecipe): Result<GitHubReleaseAsset> =
        withContext(Dispatchers.IO) {
            runCatching {
                fetchLatestAsset(recipe.modRepo, recipe.modAssetPattern)
            }
        }

    /**
     * Installs both the required mod loader (MelonLoader / BepInEx / Reloaded-II / SMAPI /
     * ModTheSpire / Lovely) and the accessibility mod itself into [gameDir], patches any
     * bundled Tolk/NVDA DLLs, and writes Wine DLL overrides to the game's container.
     */
    suspend fun installRecipe(
        context: Context,
        recipe: AccessibilityModRecipe,
        libraryItem: LibraryItem,
        gameDir: File,
        onProgress: (String) -> Unit,
    ): Result<InstalledModRecord> = withContext(Dispatchers.IO) {
        if (!gameDir.isDirectory) {
            return@withContext Result.failure(
                IllegalStateException("${recipe.gameName} must be installed before installing ${recipe.modName}."),
            )
        }

        val cacheDir = File(context.cacheDir, "voxdeck-mods/${recipe.id}").apply { mkdirs() }
        val trackedPaths = LinkedHashSet<String>()

        try {
            // 1. Download & stage the mod loader (if specified)
            if (recipe.loaderRepo.isNotBlank()) {
                onProgress("Checking latest ${recipe.loader.label} release")
                val loaderAsset = fetchLatestAsset(recipe.loaderRepo, recipe.loaderAssetPattern)
                val loaderArchive = File(cacheDir, loaderAsset.assetName)
                onProgress("Downloading ${recipe.loader.label} ${loaderAsset.tagName}")
                downloadFile(loaderAsset.downloadUrl, loaderArchive)

                when (recipe.loader) {
                    ModLoaderType.MELONLOADER -> {
                        onProgress("Installing MelonLoader into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                        File(gameDir, "Mods").mkdirs()
                    }
                    ModLoaderType.BEPINEX -> {
                        onProgress("Installing BepInEx into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                        File(gameDir, "BepInEx/plugins").mkdirs()
                    }
                    ModLoaderType.RELOADED_II -> {
                        val reloadedDir = File(gameDir, "Reloaded-II").apply { mkdirs() }
                        onProgress("Installing Reloaded-II into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, reloadedDir, gameDir)
                        File(reloadedDir, "Mods").mkdirs()
                    }
                    ModLoaderType.SMAPI -> {
                        val smapiDir = File(gameDir, "SMAPI-Installer").apply { mkdirs() }
                        onProgress("Staging SMAPI ${loaderAsset.tagName}")
                        trackedPaths += extractZipTracking(loaderArchive, smapiDir, gameDir)
                        File(gameDir, "Mods").mkdirs()
                    }
                    ModLoaderType.MODTHESPIRE -> {
                        onProgress("Installing ModTheSpire into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                        File(gameDir, "mods").mkdirs()
                    }
                    ModLoaderType.LOVELY -> {
                        onProgress("Installing Lovely Injector into ${recipe.gameName}")
                        trackedPaths += extractZipTracking(loaderArchive, gameDir, gameDir)
                    }
                }
            }

            // 2. Download & stage any prerequisite extra repos (e.g., BaseMod for Slay the Spire)
            for (extra in recipe.extraRepos) {
                val extraAsset = fetchLatestAsset(extra.repo, extra.assetPattern)
                val extraFile = File(cacheDir, extraAsset.assetName)
                onProgress("Downloading prerequisite ${extraAsset.assetName}")
                downloadFile(extraAsset.downloadUrl, extraFile)
                val destDir = modDestinationDir(recipe, gameDir)
                trackedPaths += stageDownloadedPayload(extraFile, destDir, gameDir)
            }

            // 3. Download & extract the accessibility mod itself
            onProgress("Checking latest ${recipe.modName} release")
            val modAsset = fetchLatestAsset(recipe.modRepo, recipe.modAssetPattern)
            val modArchive = File(cacheDir, modAsset.assetName)
            onProgress("Downloading ${recipe.modName} ${modAsset.tagName}")
            downloadFile(modAsset.downloadUrl, modArchive)

            val modDestDir = modDestinationDir(recipe, gameDir)
            onProgress("Extracting ${recipe.modName}")
            trackedPaths += stageDownloadedPayload(modArchive, modDestDir, gameDir)

            // 4. Patch any bundled nvdaControllerClient32/64.dll or Tolk.dll with VoxDeck's bridge DLLs
            onProgress("Patching speech bridge DLLs")
            AudiogameInstaller.patchBundledSpeechDlls(context, gameDir)

            // 5. Apply Wine DLL overrides (e.g., version=n,b or winhttp=n,b) to the game's container if present
            if (recipe.wineDllOverrides.isNotBlank()) {
                applyContainerDllOverrides(context, libraryItem.appId, recipe.wineDllOverrides)
            }

            val record = InstalledModRecord(
                recipeId = recipe.id,
                modName = recipe.modName,
                versionTag = modAsset.tagName,
                installedAtMs = System.currentTimeMillis(),
                relativePaths = trackedPaths.toList(),
            )
            saveManifestEntry(gameDir, record)
            onProgress("Installed ${recipe.modName} ${modAsset.tagName} for ${recipe.gameName}")
            Result.success(record)
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckMods] Failed to install %s for %s", recipe.modName, recipe.gameName)
            Result.failure(e)
        }
    }

    /**
     * Uninstalls a previously installed accessibility mod by removing tracked files
     * recorded in `.voxdeck_mods.json`.
     */
    suspend fun uninstallRecipe(
        gameDir: File,
        recipeId: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val manifest = readManifest(gameDir).toMutableMap()
            val record = manifest.remove(recipeId)
                ?: return@withContext Result.failure(IllegalStateException("Mod is not recorded as installed."))
            val canonicalRoot = gameDir.canonicalFile.path + File.separator
            var removedCount = 0
            for (rel in record.relativePaths) {
                val target = File(gameDir, rel)
                if (target.canonicalFile.path.startsWith(canonicalRoot) && target.isFile) {
                    if (target.delete()) removedCount++
                }
            }
            writeManifest(gameDir, manifest)
            Result.success("Uninstalled ${record.modName} ($removedCount files removed)")
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckMods] Failed to uninstall recipe %s", recipeId)
            Result.failure(e)
        }
    }

    private fun modDestinationDir(recipe: AccessibilityModRecipe, gameDir: File): File {
        val dir = when (recipe.loader) {
            ModLoaderType.MELONLOADER -> File(gameDir, "Mods")
            ModLoaderType.BEPINEX -> File(gameDir, "BepInEx/plugins")
            ModLoaderType.RELOADED_II -> File(gameDir, "Reloaded-II/Mods/${recipe.id}")
            ModLoaderType.SMAPI -> File(gameDir, "Mods")
            ModLoaderType.MODTHESPIRE -> File(gameDir, "mods")
            ModLoaderType.LOVELY -> File(gameDir, "Mods/${recipe.id}")
        }
        dir.mkdirs()
        return dir
    }

    private fun stageDownloadedPayload(payload: File, destDir: File, gameDir: File): List<String> {
        val lower = payload.name.lowercase()
        return if (lower.endsWith(".zip")) {
            extractZipTracking(payload, destDir, gameDir)
        } else {
            destDir.mkdirs()
            val out = File(destDir, payload.name)
            payload.copyTo(out, overwrite = true)
            val rel = gameDir.canonicalFile.toPath().relativize(out.canonicalFile.toPath())
                .toString().replace('\\', '/')
            listOf(rel)
        }
    }

    private fun extractZipTracking(zipFile: File, targetDir: File, manifestRoot: File): List<String> {
        targetDir.mkdirs()
        val canonicalTarget = targetDir.canonicalFile.path + File.separator
        val rootPath = manifestRoot.canonicalFile.toPath()
        val extracted = mutableListOf<String>()

        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalFile.path.startsWith(canonicalTarget)) {
                    Timber.w("[VoxDeckMods] Skipping unsafe zip entry: %s", entry.name)
                    zis.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out -> zis.copyTo(out) }
                    runCatching {
                        val rel = rootPath.relativize(outFile.canonicalFile.toPath())
                            .toString().replace('\\', '/')
                        extracted.add(rel)
                    }
                }
                zis.closeEntry()
            }
        }
        return extracted
    }

    private fun applyContainerDllOverrides(context: Context, appId: String, overridesToAdd: String) {
        try {
            if (!ContainerUtils.hasContainer(context, appId)) return
            val container = ContainerUtils.getContainer(context, appId)
            val envVars = com.winlator.core.envvars.EnvVars(container.envVars)
            val existing = envVars.get("WINEDLLOVERRIDES")
            val merged = mergeDllOverrides(existing, overridesToAdd)
            if (merged != existing) {
                envVars.put("WINEDLLOVERRIDES", merged)
                container.envVars = envVars.toString()
                container.saveData()
                Timber.i("[VoxDeckMods] Updated WINEDLLOVERRIDES for %s -> %s", appId, merged)
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckMods] Could not update container WINEDLLOVERRIDES for %s", appId)
        }
    }

    internal fun mergeDllOverrides(existing: String, toAdd: String): String {
        val parts = LinkedHashMap<String, String>()
        for (raw in listOf(existing, toAdd)) {
            raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
                val key = entry.substringBefore('=').lowercase()
                parts[key] = entry
            }
        }
        return parts.values.joinToString(";")
    }

    internal fun fetchLatestAsset(repo: String, assetPattern: String): GitHubReleaseAsset {
        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "EchoDeck (Android)")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        val body = try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("GitHub API returned HTTP $code for $repo")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }

        val json = JSONObject(body)
        val tag = json.optString("tag_name", "latest")
        val assets = json.optJSONArray("assets")
            ?: throw IllegalStateException("No release assets found for $repo ($tag)")

        var fallbackZip: GitHubReleaseAsset? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name", "")
            val url = a.optString("browser_download_url", "")
            val size = a.optLong("size", 0L)
            if (name.isBlank() || url.isBlank()) continue
            val candidate = GitHubReleaseAsset(tag, name, url, size)
            if (AccessibilityModRecipes.matchesAssetPattern(name, assetPattern)) {
                return candidate
            }
            if (fallbackZip == null && name.endsWith(".zip", ignoreCase = true)) {
                fallbackZip = candidate
            }
        }
        return fallbackZip
            ?: throw IllegalStateException("No asset matching '$assetPattern' found in $repo ($tag)")
    }

    private fun downloadFile(urlStr: String, dest: File) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 45_000
            setRequestProperty("User-Agent", "EchoDeck (Android)")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code downloading $urlStr")
            val tmp = File(dest.parentFile, "${dest.name}.part")
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (dest.exists()) dest.delete()
            tmp.renameTo(dest)
        } finally {
            conn.disconnect()
        }
    }

    private fun readManifest(gameDir: File): Map<String, InstalledModRecord> {
        val f = File(gameDir, MANIFEST_FILE)
        if (!f.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(f.readText())
            val out = LinkedHashMap<String, InstalledModRecord>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val obj = root.optJSONObject(id) ?: continue
                val filesArr = obj.optJSONArray("files")
                val files = mutableListOf<String>()
                if (filesArr != null) {
                    for (i in 0 until filesArr.length()) {
                        files.add(filesArr.optString(i, ""))
                    }
                }
                out[id] = InstalledModRecord(
                    recipeId = id,
                    modName = obj.optString("modName", id),
                    versionTag = obj.optString("versionTag", ""),
                    installedAtMs = obj.optLong("installedAtMs", 0L),
                    relativePaths = files.filter { it.isNotBlank() },
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun saveManifestEntry(gameDir: File, record: InstalledModRecord) {
        val current = readManifest(gameDir).toMutableMap()
        current[record.recipeId] = record
        writeManifest(gameDir, current)
    }

    private fun writeManifest(gameDir: File, entries: Map<String, InstalledModRecord>) {
        val root = JSONObject()
        for ((id, rec) in entries) {
            val filesArr = JSONArray()
            rec.relativePaths.forEach { filesArr.put(it) }
            root.put(
                id,
                JSONObject().apply {
                    put("modName", rec.modName)
                    put("versionTag", rec.versionTag)
                    put("installedAtMs", rec.installedAtMs)
                    put("files", filesArr)
                },
            )
        }
        File(gameDir, MANIFEST_FILE).writeText(root.toString(2))
    }
}
