package app.gamenative.accessibility.lgm

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import timber.log.Timber

/**
 * Downloads, extracts, and manages native Stormux Linux Game Manager packages
 * on internal ext4/f2fs storage (filesDir/VoxDeck/LinuxGames/<id>).
 */
object LinuxGameInstaller {

    private val IPFS_GATEWAYS = listOf(
        "https://ipfs.stormux.org",
        "https://ipfs.io",
        "https://dweb.link",
    )

    fun gamesRootDir(context: Context): File =
        File(context.filesDir, "EchoDeck/LinuxGames").apply { mkdirs() }

    fun gameInstallDir(context: Context, recipe: LinuxGameRecipe): File =
        File(gamesRootDir(context), recipe.id)

    fun isInstalled(context: Context, recipe: LinuxGameRecipe): Boolean {
        val dir = gameInstallDir(context, recipe)
        if (!dir.isDirectory) return false
        return dir.listFiles()?.any { it.isFile || it.isDirectory } == true
    }

    internal fun expandIpfsUrls(originalUrl: String): List<String> {
        val idx = originalUrl.indexOf("/ipfs/")
        if (idx < 0) return listOf(originalUrl)
        val suffix = originalUrl.substring(idx)
        val urls = mutableListOf(originalUrl)
        for (gw in IPFS_GATEWAYS) {
            val cand = gw + suffix
            if (cand !in urls) urls.add(cand)
        }
        return urls
    }

    internal fun filenameFromUrl(url: String, fallback: String): String {
        val fnIdx = url.indexOf("filename=")
        if (fnIdx >= 0) {
            val raw = url.substring(fnIdx + "filename=".length).substringBefore('&').trim()
            if (raw.isNotEmpty()) return raw.replace("%20", " ").replace(Regex("[\\\\/:*?\"<>|]"), "_")
        }
        val base = url.substringBefore('?').substringAfterLast('/').trim()
        return if (base.isNotEmpty()) base.replace("%20", " ").replace(Regex("[\\\\/:*?\"<>|]"), "_") else fallback
    }

    suspend fun install(
        context: Context,
        recipe: LinuxGameRecipe,
        onProgress: (String) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!recipe.isDirectDownloadable) {
            return@withContext Result.failure(
                IllegalStateException("${recipe.name} does not have a direct Linux download URL."),
            )
        }

        val targetDir = gameInstallDir(context, recipe).apply { mkdirs() }
        val cacheDir = File(context.cacheDir, "voxdeck-lgm/${recipe.id}").apply { mkdirs() }

        try {
            val downloadUrl = if (recipe.githubRepo.isNotBlank()) {
                onProgress("Checking GitHub release for ${recipe.name}")
                resolveGitHubReleaseAsset(
                    repo = recipe.githubRepo,
                    tag = recipe.githubTag,
                    assetRegex = recipe.githubAssetRegex,
                ) ?: return@withContext Result.failure(
                    IllegalStateException("Could not find a matching Linux release asset on GitHub."),
                )
            } else {
                // Prefer aarch64 download on ARM64 Android devices.
                recipe.downloadUrls.firstOrNull {
                    it.contains("aarch64", ignoreCase = true) || it.contains("arm64", ignoreCase = true)
                } ?: recipe.downloadUrls.first()
            }

            val fileName = filenameFromUrl(downloadUrl, "${recipe.id}.bin")
            val destFile = File(cacheDir, fileName)
            onProgress("Downloading ${recipe.name}")
            downloadWithFallback(downloadUrl, destFile) { pct ->
                if (pct % 25 == 0) {
                    onProgress("Downloading ${recipe.name}, $pct percent")
                }
            }

            val lower = fileName.lowercase()
            when {
                lower.endsWith(".zip") -> {
                    onProgress("Extracting ${fileName}")
                    extractZip(destFile, targetDir)
                }
                lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> {
                    onProgress("Extracting ${fileName}")
                    extractTarGz(destFile, targetDir)
                }
                else -> {
                    onProgress("Staging ${fileName}")
                    val out = File(targetDir, fileName)
                    destFile.copyTo(out, overwrite = true)
                    out.setExecutable(true, false)
                }
            }

            // Ensure speech shims are ready and mark executables.
            VoxDeckLinuxSpeechShim.stage(context)
            markLikelyExecutables(targetDir, recipe)

            onProgress("Finished installing ${recipe.name}")
            Result.success(targetDir)
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckLGM] Failed to install %s", recipe.name)
            Result.failure(e)
        }
    }

    suspend fun uninstall(context: Context, recipe: LinuxGameRecipe): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val dir = gameInstallDir(context, recipe)
                if (dir.exists()) dir.deleteRecursively()
                File(context.cacheDir, "voxdeck-lgm/${recipe.id}").deleteRecursively()
                Result.success("Uninstalled ${recipe.name}")
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    internal fun resolveGitHubReleaseAsset(
        repo: String,
        tag: String,
        assetRegex: String,
    ): String? {
        val apiUrl = if (tag.isBlank() || tag.equals("latest", ignoreCase = true)) {
            "https://api.github.com/repos/$repo/releases/latest"
        } else {
            "https://api.github.com/repos/$repo/releases/tags/$tag"
        }
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "EchoDeck (Android)")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val assets = json.optJSONArray("assets") ?: return null
            val regex = if (assetRegex.isNotBlank()) Regex(assetRegex, RegexOption.IGNORE_CASE) else null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                val url = a.optString("browser_download_url")
                if (url.isBlank()) continue
                if (regex == null || regex.containsMatchIn(name)) {
                    return url
                }
            }
            return null
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadWithFallback(
        originalUrl: String,
        destination: File,
        onPercent: (Int) -> Unit,
    ) {
        var lastError: Exception? = null
        for (url in expandIpfsUrls(originalUrl)) {
            try {
                downloadSingle(url, destination, onPercent)
                return
            } catch (e: Exception) {
                Timber.w(e, "[VoxDeckLGM] Download failed from %s", url)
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
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "EchoDeck (Android)")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val total = conn.contentLengthLong
            var readTotal = 0L
            var lastPct = -1
            destination.parentFile?.mkdirs()
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(destination).use { output ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) {
                            val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun extractZip(zipFile: File, targetDir: File) {
        val canonicalTarget = targetDir.canonicalPath
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalTarget)) {
                    zis.closeEntry()
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                }
                zis.closeEntry()
            }
        }
    }

    private fun extractTarGz(tarGzFile: File, targetDir: File) {
        val canonicalTarget = targetDir.canonicalPath
        TarArchiveInputStream(GZIPInputStream(BufferedInputStream(FileInputStream(tarGzFile)))).use { tis ->
            while (true) {
                val entry = tis.nextEntry ?: break
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalTarget)) continue
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else if (entry.isFile) {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> tis.copyTo(fos) }
                    if ((entry.mode and 0b001_000_000) != 0) {
                        outFile.setExecutable(true, false)
                    }
                }
            }
        }
    }

    private fun markLikelyExecutables(dir: File, recipe: LinuxGameRecipe) {
        val hintName = recipe.launchHint.substringAfterLast('/').trim()
        dir.walkTopDown().maxDepth(3).filter { it.isFile }.forEach { file ->
            val lower = file.name.lowercase()
            if (lower.endsWith(".appimage") ||
                lower.endsWith(".sh") ||
                lower.endsWith(".x86_64") ||
                lower.endsWith(".aarch64") ||
                (hintName.isNotEmpty() && file.name.equals(hintName, ignoreCase = true))
            ) {
                file.setExecutable(true, false)
            }
        }
    }
}
