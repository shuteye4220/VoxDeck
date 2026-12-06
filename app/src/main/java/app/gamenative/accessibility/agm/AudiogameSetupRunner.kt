package app.gamenative.accessibility.agm

import android.content.Context
import app.gamenative.utils.ContainerUtils
import com.winlator.container.Container
import java.io.File
import timber.log.Timber

/**
 * Makes Audiogame Manager games that ship as a Windows installer playable without seeing the
 * installer. Called just before such a game launches:
 *
 *  - If the game is already installed (the recipe's launcherExe exists in the Wine prefix, or
 *    the same file name exists in the game folder), the container is pointed at the game and
 *    the installer's arguments are cleared.
 *  - Otherwise the container runs the staged installer with silent switches, so it installs
 *    without a wizard nobody can see. The next launch then finds the game and starts it.
 *
 * Containers whose executable the user has pointed somewhere other than the installer are left
 * alone.
 */
object AudiogameSetupRunner {

    /** Arguments for Inno Setup: no wizard, no message boxes, no restart prompt, no "this will install" question. */
    private const val INNO_SILENT_ARGS = "/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /SP-"
    private const val NSIS_SILENT_ARGS = "/S"

    /** How much of an installer to scan for its toolkit's name. Both names sit near the start. */
    private const val SIGNATURE_SCAN_BYTES = 4 * 1024 * 1024

    /**
     * Updates [container] for this launch and returns a sentence to announce, or null when the
     * game isn't an installer-based Audiogame Manager game or nothing needed changing.
     */
    fun prepareLaunch(context: Context, container: Container): String? = try {
        prepare(context, container)
    } catch (e: Exception) {
        Timber.w(e, "[VoxDeckAGM] Could not prepare installer launch for %s", container.id)
        null
    }

    private fun prepare(context: Context, container: Container): String? {
        val gameDir = ContainerUtils.getADrivePath(container.drives)?.let(::File) ?: return null
        if (!gameDir.isDirectory || !AudiogameInstaller.isAudiogameFolder(context, gameDir.absolutePath)) return null
        val recipe = AudiogameCatalog.load(context).firstOrNull { it.id == gameDir.name } ?: return null
        if (recipe.installType != "installer_exe") return null

        val installer = recipe.downloads
            .mapIndexed { idx, url -> AudiogameInstaller.filenameForUrl(url, "${recipe.id}_$idx.bin") }
            .filter { it.endsWith(".exe", ignoreCase = true) }
            .map { File(gameDir, it) }
            .firstOrNull { it.isFile }
            ?: return null

        val current = container.executablePath.replace('/', '\\').trim().removePrefix("A:\\").removePrefix("a:\\")
        val pointsAtInstaller = current.isEmpty() || current.equals(installer.name, ignoreCase = true)
        val pointsAtGame = current.endsWith("\\" + recipe.launcherExe.replace('/', '\\').substringAfterLast('\\'), ignoreCase = true) ||
            current.equals(recipe.launcherExe.replace('/', '\\').substringAfterLast('\\'), ignoreCase = true)
        if (!pointsAtInstaller && !pointsAtGame) return null

        val installed = findInstalledGame(container, gameDir, recipe, installer)
        if (installed != null) {
            // The installer put the game outside the game folder, where its bundled
            // nvdaControllerClient/Tolk DLLs were never swapped for VoxDeck's speech bridge, and
            // a DLL beside the game wins over the bridge in system32. Swap them in its own folder.
            installed.hostFile.parentFile?.let { AudiogameInstaller.patchBundledSpeechDlls(context, it) }
            if (container.executablePath != installed.exePath || container.execArgs.isNotEmpty()) {
                container.executablePath = installed.exePath
                container.execArgs = ""
                container.saveData()
                Timber.i("[VoxDeckAGM] %s is installed; launching %s", recipe.id, installed.exePath)
                return "${recipe.name} is installed. Starting the game."
            }
            return null
        }

        val args = silentArgsFor(recipe, installer) ?: run {
            Timber.i("[VoxDeckAGM] No known silent switches for %s; running its installer normally", recipe.id)
            return null
        }
        container.executablePath = installer.name
        container.execArgs = args
        container.saveData()
        Timber.i("[VoxDeckAGM] Running %s silently with %s", installer.name, args)
        return "Installing ${recipe.name} without its setup window. This can take a few minutes, " +
            "and the screen stays on launching while it works. When it has finished, exit, " +
            "then play ${recipe.name} again to start the game."
    }

    /**
     * The installed game's executable as VoxDeck stores it: an absolute C: path inside the Wine
     * prefix, or a path relative to the game folder (A:). Null when it isn't installed yet.
     */
    private class InstalledGame(val exePath: String, val hostFile: File)

    private fun findInstalledGame(container: Container, gameDir: File, recipe: AudiogameRecipe, installer: File): InstalledGame? {
        val launcher = recipe.launcherExe.trim().replace('/', '\\')
        if (!launcher.endsWith(".exe", ignoreCase = true)) return null

        // The recipe's own location, normally under C:\Program Files.
        if (launcher.length > 3 && launcher[1] == ':' && launcher[0].equals('c', ignoreCase = true)) {
            val driveC = File(container.rootDir, ".wine/drive_c")
            val segments = launcher.substring(3).split('\\').filter { it.isNotEmpty() }
            val found = resolveIgnoringCase(driveC, segments)
            if (found?.isFile == true) {
                // Use the names as they are on disk, so the launcher can also find the game's folder.
                val onDisk = driveC.canonicalFile.toPath().relativize(found.canonicalFile.toPath())
                return InstalledGame("C:\\" + onDisk.joinToString("\\"), found)
            }
        }

        // Anywhere in the game folder, for installs pointed at A: with /DIR or similar.
        val exeName = launcher.substringAfterLast('\\')
        val rootPath = gameDir.canonicalFile.toPath()
        return gameDir.walkTopDown().maxDepth(5)
            .firstOrNull { it.isFile && it.name.equals(exeName, ignoreCase = true) && it.canonicalFile != installer.canonicalFile }
            ?.let { InstalledGame(rootPath.relativize(it.canonicalFile.toPath()).toString().replace('/', '\\'), it) }
    }

    /** Follows [segments] below [base], matching each name without regard to case, as Windows does. */
    private fun resolveIgnoringCase(base: File, segments: List<String>): File? {
        var dir = base
        for (segment in segments) {
            val exact = File(dir, segment)
            dir = if (exact.exists()) {
                exact
            } else {
                dir.listFiles()?.firstOrNull { it.name.equals(segment, ignoreCase = true) } ?: return null
            }
        }
        return dir
    }

    /**
     * Silent switches for the installer. Inno Setup's "/silent" still shows a progress window and
     * can stop on a message box, so Inno installers get the fully silent set instead.
     */
    internal fun silentArgsFor(recipe: AudiogameRecipe, installer: File): String? {
        val recipeArgs = recipe.silentArgs.trim()
        val kind = detectInstallerKind(installer)
        val lower = recipeArgs.lowercase()
        return when {
            kind == InstallerKind.INNO -> INNO_SILENT_ARGS
            recipeArgs.isNotEmpty() && (lower == "/silent" || lower == "/verysilent") -> INNO_SILENT_ARGS
            recipeArgs.isNotEmpty() -> recipeArgs
            kind == InstallerKind.NSIS -> NSIS_SILENT_ARGS
            else -> null
        }
    }

    internal enum class InstallerKind { INNO, NSIS, UNKNOWN }

    internal fun detectInstallerKind(installer: File): InstallerKind {
        val bytes = try {
            installer.inputStream().use { input ->
                val buf = ByteArray(minOf(SIGNATURE_SCAN_BYTES.toLong(), installer.length()).toInt())
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n <= 0) break
                    read += n
                }
                buf.copyOf(read)
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckAGM] Could not read %s", installer.absolutePath)
            return InstallerKind.UNKNOWN
        }
        // Latin-1 maps every byte to one char, so ASCII markers can be found with a plain search.
        val text = String(bytes, Charsets.ISO_8859_1)
        return when {
            text.contains("Inno Setup") -> InstallerKind.INNO
            text.contains("Nullsoft") -> InstallerKind.NSIS
            else -> InstallerKind.UNKNOWN
        }
    }
}
