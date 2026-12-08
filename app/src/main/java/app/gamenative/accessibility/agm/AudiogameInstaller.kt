package app.gamenative.accessibility.agm

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import timber.log.Timber

/**
 * Downloads, extracts, and prepares Stormux Audiogame Manager recipes on Android,
 * automatically injecting VoxDeck's Windows PE speech bridge DLLs beside any
 * bundled nvdaControllerClient or Tolk DLLs and registering the game folder.
 */
object AudiogameInstaller {

    private val IPFS_FALLBACK_GATEWAYS = listOf(
        "https://ipfs.stormux.org",
        "https://ipfs.io",
        "https://dweb.link",
    )

    private const val SPEECH_ASSET_ROOT = "voxdeck/speech-bridge"

    fun gamesRootDir(context: Context, collectionDirName: String = "Audiogames"): File {
        // Store games on internal ext4/f2fs storage instead of FUSE /storage/emulated/0
        // to avoid Android 14+ FUSE ENOTCONN (error=107) failures when launching Wine.
        return File(context.filesDir, "VoxDeck/$collectionDirName").apply { mkdirs() }
    }

    fun isAudiogameFolder(context: Context, folderPath: String): Boolean {
        val internalRoot = gamesRootDir(context).absolutePath.trimEnd('/') + "/"
        if (folderPath.startsWith(internalRoot)) return true
        val legacyExt = context.getExternalFilesDir(null)?.let {
            File(it, "VoxDeck/Audiogames").absolutePath.trimEnd('/') + "/"
        }
        return legacyExt != null && folderPath.startsWith(legacyExt)
    }

    /**
     * Migrates or cleans up any legacy Audiogame Manager installations stored under
     * `/storage/emulated/.../Android/data/<pkg>/files/VoxDeck/Audiogames/` so Wine
     * never touches Android's MediaProvider FUSE daemon (which can abort on Android 14+).
     */
    suspend fun cleanupLegacyExternalInstallations(context: Context) = withContext(Dispatchers.IO) {
        try {
            val legacyRoot = context.getExternalFilesDir(null)?.let { File(it, "VoxDeck/Audiogames") }
            val internalRoot = gamesRootDir(context)
            val currentManual = app.gamenative.PrefManager.customGameManualFolders.toMutableSet()
            var changed = false

            val legacyEntries = currentManual.filter { path ->
                path.contains("/storage/emulated/") && path.contains("/VoxDeck/Audiogames/")
            }

            for (legacyPath in legacyEntries) {
                val legacyDir = File(legacyPath)
                val folderName = legacyDir.name
                val internalDir = File(internalRoot, folderName)

                // Copy over if internal copy doesn't exist yet and legacy files are still readable.
                if (legacyDir.isDirectory && !internalDir.exists()) {
                    runCatching {
                        legacyDir.copyRecursively(internalDir, overwrite = true)
                    }.onFailure { e ->
                        Timber.w(e, "[VoxDeckAGM] Could not copy legacy folder %s", legacyPath)
                    }
                }

                // Delete any container bound to the legacy FUSE folder's appId.
                runCatching {
                    val legacyItem = app.gamenative.utils.CustomGameScanner.createLibraryItemFromFolder(legacyPath)
                    if (legacyItem != null) {
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            app.gamenative.utils.ContainerUtils.deleteContainer(context, legacyItem.appId)
                        }
                    }
                }

                currentManual.remove(legacyPath)
                if (internalDir.isDirectory) {
                    currentManual.add(internalDir.absolutePath)
                }
                changed = true

                runCatching { legacyDir.deleteRecursively() }
                Timber.i("[VoxDeckAGM] Removed legacy FUSE entry %s -> %s", legacyPath, internalDir.absolutePath)
            }

            if (legacyRoot != null && legacyRoot.isDirectory) {
                runCatching { legacyRoot.deleteRecursively() }
            }

            if (changed) {
                app.gamenative.PrefManager.customGameManualFolders = currentManual
                app.gamenative.utils.CustomGameScanner.invalidateCache()
            }

            // Repair any previously installed Tolk.dll where x86 was copied over an x64 original.
            if (internalRoot.isDirectory) {
                internalRoot.listFiles { f -> f.isDirectory }?.forEach { gameDir ->
                    patchBundledSpeechDlls(context, gameDir)
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Legacy external cleanup failed")
        }
    }

    fun gameInstallDir(
        context: Context,
        recipe: AudiogameRecipe,
        collectionDirName: String = "Audiogames",
    ): File =
        File(gamesRootDir(context, collectionDirName), recipe.id)

    fun isInstalled(
        context: Context,
        recipe: AudiogameRecipe,
        collectionDirName: String = "Audiogames",
    ): Boolean {
        val dir = gameInstallDir(context, recipe, collectionDirName)
        if (!dir.isDirectory) return false
        return dir.walkTopDown().maxDepth(4).any { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
    }

    /**
     * Expands an IPFS URL into prioritized candidate gateway URLs so downloads
     * succeed even if one gateway is slow or temporarily offline.
     */
    internal fun candidateUrls(originalUrl: String): List<String> {
        val ipfsIdx = originalUrl.indexOf("/ipfs/")
        if (ipfsIdx < 0) return listOf(originalUrl)
        val suffix = originalUrl.substring(ipfsIdx)
        val list = mutableListOf(originalUrl)
        for (gw in IPFS_FALLBACK_GATEWAYS) {
            val candidate = gw + suffix
            if (candidate !in list) list.add(candidate)
        }
        return list
    }

    internal fun filenameForUrl(url: String, fallback: String): String {
        // IPFS gateways name the payload with either ?filename= or ?file=
        // (the Stormux ipfs.sh map uses ?file= for a few games, e.g. Bloodshed).
        for (param in listOf("filename=", "file=")) {
            val fnIdx = url.indexOf(param)
            if (fnIdx >= 0) {
                val raw = url.substring(fnIdx + param.length).substringBefore('&').trim()
                if (raw.isNotEmpty()) return sanitizeFilename(raw)
            }
        }
        val pathPart = url.substringBefore('?').substringAfterLast('/').trim()
        return if (pathPart.isNotEmpty()) sanitizeFilename(pathPart) else fallback
    }

    private fun sanitizeFilename(raw: String): String =
        raw.replace("%20", " ").replace(Regex("[\\\\/:*?\"<>|]"), "_")

    suspend fun install(
        context: Context,
        recipe: AudiogameRecipe,
        collectionDirName: String = "Audiogames",
        cacheDirName: String = "voxdeck-agm",
        onProgress: (status: String) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (recipe.downloads.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("This recipe requires manual game files."))
        }

        val targetDir = gameInstallDir(context, recipe, collectionDirName).apply { mkdirs() }
        val cacheDir = File(context.cacheDir, "$cacheDirName/${recipe.id}").apply { mkdirs() }

        try {
            val downloadedFiles = mutableListOf<File>()
            recipe.downloads.forEachIndexed { idx, url ->
                val name = filenameForUrl(url, "${recipe.id}_$idx.bin")
                // Skip audiogame-manager's Linux nvdaControllerClient downloads — VoxDeck bundles its own native bridge DLLs.
                if (name.equals("nvdaControllerClient32.dll", ignoreCase = true) ||
                    name.equals("nvdaControllerClient64.dll", ignoreCase = true) ||
                    name.equals("Tolk.dll", ignoreCase = true)
                ) {
                    return@forEachIndexed
                }
                val destFile = File(cacheDir, name)
                onProgress("Downloading ${recipe.name} (${idx + 1} of ${recipe.downloads.size})")
                downloadWithFallback(url, destFile) { pct ->
                    if (pct % 25 == 0) {
                        onProgress("Downloading ${recipe.name}, $pct percent")
                    }
                }
                downloadedFiles.add(destFile)
            }

            if (downloadedFiles.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("No downloadable game archive found."))
            }

            for (file in downloadedFiles) {
                val lower = file.name.lowercase()
                when {
                    lower.endsWith(".zip") -> {
                        onProgress("Extracting ${file.name}")
                        extractZipSafely(file, targetDir)
                    }
                    lower.endsWith(".7z") -> {
                        onProgress("Extracting ${file.name}")
                        extractSevenZSafely(context, file, targetDir)
                    }
                    lower.endsWith(".exe") || lower.endsWith(".msi") -> {
                        onProgress("Staging installer ${file.name}")
                        file.copyTo(File(targetDir, file.name), overwrite = true)
                    }
                    else -> {
                        file.copyTo(File(targetDir, file.name), overwrite = true)
                    }
                }
            }

            // Replace any bundled nvdaControllerClient / Tolk DLLs inside the game directory with VoxDeck's bridge DLLs.
            patchBundledSpeechDlls(context, targetDir)

            // Record the preferred launcher executable relative path for multi-EXE games.
            resolveAndWriteLauncherHint(targetDir, recipe)

            onProgress("Finished installing ${recipe.name}")
            Result.success(targetDir)
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckAGM] Install failed for %s", recipe.name)
            Result.failure(e)
        }
    }

    private fun downloadWithFallback(
        originalUrl: String,
        destination: File,
        onPercent: (Int) -> Unit,
    ) {
        var lastError: Exception? = null
        for (candidate in candidateUrls(originalUrl)) {
            try {
                downloadSingle(candidate, destination, onPercent)
                return
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckAGM] Download failed from %s", candidate)
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Download failed for $originalUrl")
    }

    private fun downloadSingle(
        urlStr: String,
        destination: File,
        onPercent: (Int) -> Unit,
    ) {
        // HttpURLConnection follows same-protocol redirects on its own but
        // refuses http <-> https hops (it hands back the 301 instead), and
        // several catalog hosts now redirect http to https. Follow those
        // redirects manually, up to a small hop limit.
        var currentUrl = urlStr
        var redirects = 0
        while (true) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "VoxDeck/0.1 (Android)")
            }
            try {
                val code = conn.responseCode
                if (code in REDIRECT_CODES) {
                    val location = conn.getHeaderField("Location")
                    if (location.isNullOrBlank() || redirects >= MAX_DOWNLOAD_REDIRECTS) {
                        throw IllegalStateException("HTTP " + code + " for " + urlStr)
                    }
                    redirects++
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP " + code + " for " + urlStr)
                }
                val total = conn.contentLengthLong
                var readTotal = 0L
                var lastMilestone = -1
                val tmp = File(destination.parentFile, destination.name + ".part")
                BufferedInputStream(conn.inputStream).use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(16_384)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            readTotal += n
                            if (total > 0) {
                                val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                val milestone = (pct / 25) * 25
                                if (milestone > lastMilestone && milestone in 25..100) {
                                    lastMilestone = milestone
                                    onPercent(milestone)
                                }
                            }
                        }
                    }
                }
                if (destination.exists()) destination.delete()
                tmp.renameTo(destination)
                return
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun extractZipSafely(zipFile: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalFile.path + File.separator
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalFile.path.startsWith(canonicalRoot)) {
                    Timber.w("[VoxDeckAGM] Skipping unsafe zip entry: %s", entry.name)
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        zis.copyTo(out)
                    }
                }
                zis.closeEntry()
            }
        }
    }

    /**
     * Some AGM 7z archives are password-protected, with the password encoded
     * in the archive's own filename - the audiogame-manager convention, e.g.
     * "th_freeware_password_is_tombhunter.7z" or
     * "BopItEmulator3.1PasswordIsBopIt.7z". Returns null when the filename
     * carries no password.
     */
    internal fun sevenZPasswordFor(fileName: String): String? {
        val m = Regex("(?i)password(?:_|\\s)?is(?:_|\\s)?([A-Za-z0-9]+)").find(fileName) ?: return null
        return m.groupValues[1]
    }

    /**
     * Extracts a .7z archive into [targetDir], refusing entries that would
     * escape the target directory (zip-slip guard).
     *
     * Many audiogame .7z files are packed with the BCJ2 filter in deep
     * coder cascades that only genuine 7-Zip code can decode: Apache
     * Commons Compress rejects their multi-stream folders, libarchive
     * reports them as damaged, and py7zr caps the filter cascade below
     * what these archives use (all three verified against Bop It Emulator
     * and Tomb Hunter, 2026-11-29). Extraction therefore prefers the
     * bundled 7zz binary (official 7-Zip, cross-compiled for Android; see
     * app/src/main/cpp/voxdeck7zz/README.md), then falls back to
     * libarchive, then to Commons Compress.
     */
    private fun extractSevenZSafely(context: Context, archiveFile: File, targetDir: File) {
        val tool = File(context.applicationInfo.nativeLibraryDir, SEVENZZ_LIB_NAME)
        if (tool.isFile) {
            try {
                extractSevenZWithBundled7zz(tool, archiveFile, targetDir)
                return
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckAGM] bundled 7zz failed for %s; trying libarchive", archiveFile.name)
            }
        }
        try {
            extractSevenZWithLibarchive(archiveFile, targetDir)
        } catch (e: Exception) {
            Timber.w(
                e,
                "[VoxDeckAGM] libarchive 7z extraction failed for %s; retrying with Commons Compress",
                archiveFile.name,
            )
            extractSevenZWithCommonsCompress(archiveFile, targetDir)
        }
    }

    private fun extractSevenZWithBundled7zz(tool: File, archiveFile: File, targetDir: File) {
        val password = sevenZPasswordFor(archiveFile.name)
        val listArgs = mutableListOf(tool.path, "l", "-slt")
        if (password != null) listArgs += "-p" + password
        listArgs += archiveFile.path
        val paths = parseSevenZzListPaths(runSevenZz(listArgs))
        if (paths.isEmpty()) throw IOException("7zz listed no entries in " + archiveFile.name)
        for (entryPath in paths) {
            if (isUnsafeSevenZPath(entryPath)) {
                throw IOException("Unsafe 7z entry path: " + entryPath)
            }
        }
        val extractArgs = mutableListOf(tool.path, "x", "-y", "-aoa", "-o" + targetDir.path)
        if (password != null) extractArgs += "-p" + password
        extractArgs += "--"
        extractArgs += archiveFile.path
        runSevenZz(extractArgs, okExitCodes = setOf(0, 1))
    }

    private fun runSevenZz(args: List<String>, okExitCodes: Set<Int> = setOf(0)): String {
        val process = ProcessBuilder(args)
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().forEachLine { line ->
                synchronized(output) {
                    if (output.length < 8 * 1024 * 1024) output.appendLine(line)
                }
            }
        }
        reader.start()
        if (!process.waitFor(SEVENZZ_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw IOException("7zz timed out")
        }
        reader.join(5000)
        val code = process.exitValue()
        val text = output.toString()
        if (code !in okExitCodes) {
            throw IOException("7zz failed (" + code + "): " + text.trim().takeLast(500))
        }
        return text
    }

    /**
     * Parses the entry paths out of 7zz l -slt output. Item blocks start
     * after the ---------- separator line; each carries a Path = line.
     */
    internal fun parseSevenZzListPaths(listing: String): List<String> {
        val itemsSection = listing.substringAfter("\n----------", "")
        if (itemsSection.isEmpty()) return emptyList()
        return itemsSection.lineSequence()
            .filter { it.startsWith("Path = ") }
            .map { it.removePrefix("Path = ").trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    /** True when a 7z entry path would land outside the extraction root. */
    internal fun isUnsafeSevenZPath(path: String): Boolean {
        val normalized = path.replace(0x5C.toChar(), 0x2F.toChar())
        if (normalized.startsWith("/")) return true
        if (normalized.length >= 2 && normalized[1] == 0x3A.toChar()) return true
        return normalized.split(0x2F.toChar()).any { it == ".." }
    }

    private fun extractSevenZWithLibarchive(archiveFile: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalFile.path + File.separator
        val password = sevenZPasswordFor(archiveFile.name)
        val archive = try {
            Archive.readNew()
        } catch (e: LinkageError) {
            throw IOException("libarchive is not available on this device", e)
        }
        try {
            Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray(Charsets.UTF_8))
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormat7zip(archive)
            if (password != null) {
                Archive.readAddPassphrase(archive, password.toByteArray(Charsets.UTF_8))
            }
            Archive.readOpenFileName(
                archive,
                archiveFile.absolutePath.toByteArray(Charsets.UTF_8),
                1024L * 1024L,
            )
            val buffer = ByteBuffer.allocateDirect(1024 * 1024)
            while (true) {
                val entry = try {
                    Archive.readNextHeader(archive)
                } catch (e: ArchiveException) {
                    if (e.code == Archive.ERRNO_EOF) break else throw e
                }
                if (entry == 0L) break
                val entryName = ArchiveEntry.pathnameUtf8(entry)
                    ?: ArchiveEntry.pathname(entry)?.toString(Charsets.UTF_8)
                    ?: throw IOException("7z archive contains an entry without a path")
                val outFile = File(targetDir, entryName)
                if (!outFile.canonicalFile.path.startsWith(canonicalRoot)) {
                    Timber.w("[VoxDeckAGM] Skipping unsafe 7z entry: %s", entryName)
                    continue
                }
                when (ArchiveEntry.filetype(entry)) {
                    ArchiveEntry.AE_IFDIR -> outFile.mkdirs()
                    ArchiveEntry.AE_IFREG, 0 -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                buffer.clear()
                                try {
                                    Archive.readData(archive, buffer)
                                } catch (e: ArchiveException) {
                                    if (e.code == Archive.ERRNO_EOF) break else throw e
                                }
                                val read = buffer.position()
                                if (read <= 0) break
                                buffer.flip()
                                while (buffer.hasRemaining()) {
                                    out.channel.write(buffer)
                                }
                            }
                        }
                    }
                    else -> Timber.w("[VoxDeckAGM] Skipping unsupported 7z entry type: %s", entryName)
                }
            }
        } finally {
            runCatching { Archive.readClose(archive) }
            runCatching { Archive.readFree(archive) }
        }
    }

    private fun extractSevenZWithCommonsCompress(archiveFile: File, targetDir: File) {
        val canonicalRoot = targetDir.canonicalFile.path + File.separator
        val password = sevenZPasswordFor(archiveFile.name)
        val sevenZ = if (password != null) {
            SevenZFile(archiveFile, password.toCharArray())
        } else {
            SevenZFile(archiveFile)
        }
        sevenZ.use { sevenZ ->
            while (true) {
                val entry = sevenZ.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalFile.path.startsWith(canonicalRoot)) {
                    Timber.w("[VoxDeckAGM] Skipping unsafe 7z entry: %s", entry.name)
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(16_384)
                        var remaining = entry.size
                        while (remaining > 0) {
                            val n = sevenZ.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                }
            }
        }
    }

    private const val MAX_DOWNLOAD_REDIRECTS = 5
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    private const val SEVENZZ_LIB_NAME = "libvoxdeck7zz.so"
    private const val SEVENZZ_TIMEOUT_MINUTES = 15L

    const val LAUNCHER_HINT_FILE = ".voxdeck_launcher"

    internal fun resolveLauncherRelativePath(gameDir: File, recipe: AudiogameRecipe): String? {
        val allExes = gameDir.walkTopDown().maxDepth(4)
            .filter { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
            .filterNot { it.name.startsWith("unins", ignoreCase = true) }
            .toList()
        if (allExes.isEmpty()) return null

        val rootPath = gameDir.canonicalFile.toPath()
        fun relOf(file: File): String =
            rootPath.relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')

        // 1. Exact filename match against recipe.launcherExe (e.g. "Crazy Party.exe").
        val recipeExeName = recipe.launcherExe
            .replace('\\', '/')
            .substringAfterLast('/')
            .trim()
        if (recipeExeName.endsWith(".exe", ignoreCase = true)) {
            val exact = allExes.firstOrNull { it.name.equals(recipeExeName, ignoreCase = true) }
            if (exact != null) return relOf(exact)
        }

        // 2. Match normalized recipe name/id against executable base name.
        fun norm(s: String): String = s.lowercase().replace(Regex("[^a-z0-9]"), "")
        val targetNames = setOf(norm(recipe.name), norm(recipe.id)).filter { it.isNotEmpty() }
        val nameMatch = allExes.firstOrNull { norm(it.nameWithoutExtension) in targetNames }
        if (nameMatch != null) return relOf(nameMatch)

        // 3. Single non-helper executable.
        val nonHelpers = allExes.filterNot { isHelperExecutableName(it.name) }
        if (nonHelpers.size == 1) return relOf(nonHelpers.first())
        if (allExes.size == 1) return relOf(allExes.first())
        return null
    }

    internal fun isHelperExecutableName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("unins") ||
            lower == "server.exe" ||
            lower.contains("convert") ||
            lower.startsWith("upnpc") ||
            lower.contains("crash") ||
            lower.contains("updater") ||
            lower.contains("vcredist") ||
            lower.contains("dxsetup") ||
            lower.startsWith("redist")
    }

    private fun resolveAndWriteLauncherHint(gameDir: File, recipe: AudiogameRecipe) {
        val rel = resolveLauncherRelativePath(gameDir, recipe) ?: return
        try {
            File(gameDir, LAUNCHER_HINT_FILE).writeText(rel)
            Timber.i("[VoxDeckAGM] Recorded launcher hint for %s -> %s", recipe.id, rel)
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Could not write launcher hint in %s", gameDir.absolutePath)
        }
    }

    /**
     * Inspects a Windows PE file header to determine whether it is 64-bit (AMD64 / ARM64)
     * or 32-bit (x86). Returns null if the file is not a readable PE image.
     */
    internal fun isPe64Bit(file: File): Boolean? {
        if (!file.isFile || file.length() < 64) return null
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                if (raf.read() != 'M'.code || raf.read() != 'Z'.code) return null
                raf.seek(0x3C)
                val b0 = raf.read()
                val b1 = raf.read()
                val b2 = raf.read()
                val b3 = raf.read()
                if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) return null
                val peOffset = (b0 and 0xFF) or
                    ((b1 and 0xFF) shl 8) or
                    ((b2 and 0xFF) shl 16) or
                    ((b3 and 0xFF) shl 24)
                if (peOffset <= 0 || peOffset + 6L > raf.length()) return null
                raf.seek(peOffset.toLong())
                if (raf.read() != 'P'.code || raf.read() != 'E'.code || raf.read() != 0 || raf.read() != 0) {
                    return null
                }
                val m0 = raf.read()
                val m1 = raf.read()
                if (m0 < 0 || m1 < 0) return null
                val machine = (m0 and 0xFF) or ((m1 and 0xFF) shl 8)
                when (machine) {
                    0x8664, 0xAA64 -> true
                    0x014C -> false
                    else -> null
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Could not inspect PE arch for %s", file.absolutePath)
            null
        }
    }

    fun patchBundledSpeechDlls(context: Context, gameDir: File) {
        gameDir.walkTopDown().maxDepth(6).filter { it.isFile }.forEach { file ->
            val lower = file.name.lowercase()
            val backup = File(file.parentFile, "${file.name}.voxdeck.orig")
            val assetPath = when (lower) {
                "nvdacontrollerclient32.dll" -> "$SPEECH_ASSET_ROOT/x86/nvdaControllerClient32.dll"
                "nvdacontrollerclient64.dll" -> "$SPEECH_ASSET_ROOT/x64/nvdaControllerClient64.dll"
                "tolk.dll" -> {
                    val archProbeFile = if (backup.isFile) backup else file
                    val is64 = isPe64Bit(archProbeFile) ?: false
                    if (is64) "$SPEECH_ASSET_ROOT/x64/Tolk.dll" else "$SPEECH_ASSET_ROOT/x86/Tolk.dll"
                }
                else -> null
            } ?: return@forEach

            try {
                if (!backup.exists()) {
                    file.copyTo(backup, overwrite = false)
                }
                context.assets.open(assetPath).use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                Timber.i("[VoxDeckAGM] Patched %s with %s", file.absolutePath, assetPath)
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckAGM] Could not patch speech DLL %s", file.absolutePath)
            }
        }
    }
}
