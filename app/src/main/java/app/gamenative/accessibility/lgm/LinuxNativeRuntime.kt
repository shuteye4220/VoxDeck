package app.gamenative.accessibility.lgm

import android.content.Context
import app.gamenative.accessibility.speech.VoxDeckSpeechBridgeServer
import app.gamenative.accessibility.speech.VoxDeckSpeechRouter
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Native Linux binary inspector and process runner for VoxDeck.
 *
 * Inspects ELF headers (ARM64 vs x86_64, Android Bionic vs desktop glibc,
 * AppImage magic, or #! script shebang), stages VoxDeck's Linux speech shims
 * (spd-say, espeak-ng, Python speechd, and SSIP localhost server), and executes
 * compatible binaries/scripts with live console I/O.
 */
object LinuxNativeRuntime {

    enum class BinaryFormat {
        ELF_AARCH64_BIONIC,
        ELF_AARCH64_GLIBC,
        ELF_AARCH64_STATIC,
        ELF_X86_64,
        APPIMAGE_AARCH64,
        APPIMAGE_X86_64,
        SCRIPT,
        UNKNOWN,
    }

    data class BinaryInspection(
        val file: File,
        val format: BinaryFormat,
        val interpreter: String,
        val canRunDirectlyOnAndroidBionic: Boolean,
        val explanation: String,
    )

    class RunningSession(
        val recipe: LinuxGameRecipe,
        private val process: Process,
        private val stdinWriter: BufferedWriter,
    ) {
        fun isAlive(): Boolean = process.isAlive

        fun sendLine(text: String) {
            runCatching {
                stdinWriter.write(text)
                stdinWriter.newLine()
                stdinWriter.flush()
            }
        }

        fun stop() {
            runCatching { stdinWriter.close() }
            runCatching { process.destroy() }
        }
    }

    /**
     * Finds the primary runnable binary/script inside an installed Linux game folder.
     */
    fun findPrimaryBinary(gameDir: File, recipe: LinuxGameRecipe): File? {
        if (!gameDir.isDirectory) return null
        val files = gameDir.walkTopDown().maxDepth(3).filter { it.isFile }.toList()
        if (files.isEmpty()) return null

        val hintBase = recipe.launchHint.substringAfterLast('/').trim()
        if (hintBase.isNotEmpty()) {
            files.firstOrNull { it.name.equals(hintBase, ignoreCase = true) }?.let { return it }
        }
        files.firstOrNull { it.name.endsWith(".AppImage", ignoreCase = true) }?.let { return it }
        files.firstOrNull {
            val lower = it.name.lowercase()
            lower.endsWith(".aarch64") || lower.endsWith(".x86_64") || lower.endsWith(".py") || lower.endsWith(".sh")
        }?.let { return it }
        files.firstOrNull { it.canExecute() && !it.name.contains('.') }?.let { return it }
        return files.firstOrNull { isElfFile(it) }
    }

    private fun isElfFile(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                raf.read() == 0x7F && raf.read() == 'E'.code && raf.read() == 'L'.code && raf.read() == 'F'.code
            }
        }.getOrDefault(false)
    }

    /**
     * Inspects ELF header, AppImage signature, and PT_INTERP string so VoxDeck
     * can run compatible binaries directly and give an honest diagnostic when a
     * desktop glibc/x86_64/FUSE binary cannot run natively on Bionic Android.
     */
    fun inspectBinary(file: File): BinaryInspection {
        if (!file.isFile || file.length() < 4) {
            return BinaryInspection(file, BinaryFormat.UNKNOWN, "", false, "File not found or empty.")
        }
        val header = ByteArray(minOf(file.length(), 65_536L).toInt())
        RandomAccessFile(file, "r").use { it.readFully(header) }

        // Check #! script
        if (header[0] == '#'.code.toByte() && header[1] == '!'.code.toByte()) {
            val firstLine = header.decodeToString(0, minOf(header.size, 256)).substringBefore('\n').trim()
            return BinaryInspection(
                file = file,
                format = BinaryFormat.SCRIPT,
                interpreter = firstLine,
                canRunDirectlyOnAndroidBionic = true,
                explanation = "Executable script ($firstLine).",
            )
        }

        // Check ELF magic: 0x7F 'E' 'L' 'F'
        if (header.size >= 20 &&
            header[0] == 0x7F.toByte() &&
            header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() &&
            header[3] == 'F'.code.toByte()
        ) {
            val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
            val isAarch64 = machine == 183 // EM_AARCH64
            val isX8664 = machine == 62 // EM_X86_64
            val isAppImage = file.name.endsWith(".AppImage", ignoreCase = true) ||
                (header.size >= 11 && header[8] == 'A'.code.toByte() && header[9] == 'I'.code.toByte() &&
                    (header[10] == 1.toByte() || header[10] == 2.toByte()))

            val headerAscii = String(header, Charsets.ISO_8859_1)
            val interp = when {
                headerAscii.contains("/system/bin/linker64") -> "/system/bin/linker64"
                headerAscii.contains("/system/bin/linker") -> "/system/bin/linker"
                headerAscii.contains("ld-linux-aarch64.so") -> "/lib/ld-linux-aarch64.so.1"
                headerAscii.contains("ld-linux-x86-64.so") -> "/lib64/ld-linux-x86-64.so.2"
                else -> ""
            }

            return when {
                isAppImage && isAarch64 -> BinaryInspection(
                    file = file,
                    format = BinaryFormat.APPIMAGE_AARCH64,
                    interpreter = interp.ifEmpty { "AppImage SquashFS" },
                    canRunDirectlyOnAndroidBionic = false,
                    explanation = "ARM64 desktop Linux AppImage (requires FUSE/glibc desktop rootfs; Android's Bionic sandbox blocks AppImage FUSE mounts without root/proot).",
                )
                isAppImage && isX8664 -> BinaryInspection(
                    file = file,
                    format = BinaryFormat.APPIMAGE_X86_64,
                    interpreter = interp.ifEmpty { "AppImage x86_64" },
                    canRunDirectlyOnAndroidBionic = false,
                    explanation = "x86_64 Linux AppImage (requires x86_64 glibc + FUSE).",
                )
                isX8664 -> BinaryInspection(
                    file = file,
                    format = BinaryFormat.ELF_X86_64,
                    interpreter = interp,
                    canRunDirectlyOnAndroidBionic = false,
                    explanation = "x86_64 desktop Linux binary ($interp). Requires an x86_64 glibc Linux rootfs.",
                )
                isAarch64 && interp.startsWith("/system/bin/linker") -> BinaryInspection(
                    file = file,
                    format = BinaryFormat.ELF_AARCH64_BIONIC,
                    interpreter = interp,
                    canRunDirectlyOnAndroidBionic = true,
                    explanation = "Native ARM64 Android Bionic executable.",
                )
                isAarch64 && interp.isEmpty() -> BinaryInspection(
                    file = file,
                    format = BinaryFormat.ELF_AARCH64_STATIC,
                    interpreter = "static",
                    canRunDirectlyOnAndroidBionic = true,
                    explanation = "Static ARM64 Linux executable (can run directly on Android).",
                )
                isAarch64 -> BinaryInspection(
                    file = file,
                    format = BinaryFormat.ELF_AARCH64_GLIBC,
                    interpreter = interp,
                    canRunDirectlyOnAndroidBionic = false,
                    explanation = "ARM64 desktop Linux glibc binary ($interp). Android uses Bionic libc instead of glibc.",
                )
                else -> BinaryInspection(
                    file = file,
                    format = BinaryFormat.UNKNOWN,
                    interpreter = interp,
                    canRunDirectlyOnAndroidBionic = false,
                    explanation = "Unsupported ELF architecture (machine=$machine).",
                )
            }
        }

        return BinaryInspection(file, BinaryFormat.UNKNOWN, "", false, "Unrecognized executable format.")
    }

    /**
     * Launches a compatible Linux binary/script with VoxDeck's speech bridges active
     * and streams stdout/stderr lines back to the caller.
     */
    suspend fun launch(
        context: Context,
        recipe: LinuxGameRecipe,
        onOutputLine: (String) -> Unit,
        onExit: (Int) -> Unit,
    ): Result<RunningSession> = withContext(Dispatchers.IO) {
        val gameDir = LinuxGameInstaller.gameInstallDir(context, recipe)
        val binary = findPrimaryBinary(gameDir, recipe)
            ?: return@withContext Result.failure(
                IllegalStateException("No runnable Linux binary found inside ${gameDir.name}."),
            )

        val inspection = inspectBinary(binary)
        if (!inspection.canRunDirectlyOnAndroidBionic) {
            return@withContext Result.failure(
                IllegalStateException(inspection.explanation),
            )
        }

        VoxDeckSpeechRouter.init(context)
        val bridgePort = VoxDeckSpeechBridgeServer.start()
        VoxDeckSsipServer.start()
        val staged = VoxDeckLinuxSpeechShim.stage(context)
        val imageFsLib = File(context.filesDir, "imagefs/usr/lib")

        val env = VoxDeckLinuxSpeechShim.buildEnvironment(
            staged = staged,
            bridgePort = bridgePort,
            bridgeToken = VoxDeckSpeechBridgeServer.sessionToken,
            ssipAddress = VoxDeckSsipServer.speechdAddress(),
            extraLibDir = imageFsLib,
        )

        try {
            binary.setExecutable(true, false)
            val pb = ProcessBuilder(binary.absolutePath)
                .directory(binary.parentFile ?: gameDir)
                .redirectErrorStream(true)
            pb.environment().putAll(env)

            val process = pb.start()
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val session = RunningSession(recipe, process, writer)

            Thread({
                try {
                    BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            onOutputLine(line)
                        }
                    }
                } catch (_: Exception) {
                }
                val code = runCatching { process.waitFor() }.getOrDefault(-1)
                onExit(code)
            }, "voxdeck-linux-${recipe.id}").apply {
                isDaemon = true
                start()
            }

            Timber.i("[VoxDeckLinux] Launched %s (%s)", recipe.name, binary.absolutePath)
            Result.success(session)
        } catch (e: Exception) {
            Timber.e(e, "[VoxDeckLinux] Failed to launch %s", recipe.name)
            Result.failure(e)
        }
    }

    /**
     * Runs a quick live self-test of the staged native spd-say binary + SSIP server
     * against VoxDeckSpeechBridgeServer so users can verify Linux speech end-to-end.
     */
    suspend fun runSpeechSelfTest(context: Context): Result<String> = withContext(Dispatchers.IO) {
        try {
            VoxDeckSpeechRouter.init(context)
            val bridgePort = VoxDeckSpeechBridgeServer.start()
            val ssipPort = VoxDeckSsipServer.start()
            val staged = VoxDeckLinuxSpeechShim.stage(context)
            val spdSay = staged.nativeBinary ?: File(staged.binDir, "spd-say")
            val env = VoxDeckLinuxSpeechShim.buildEnvironment(
                staged = staged,
                bridgePort = bridgePort,
                bridgeToken = VoxDeckSpeechBridgeServer.sessionToken,
                ssipAddress = VoxDeckSsipServer.speechdAddress(),
            )
            val pb = ProcessBuilder(
                spdSay.absolutePath,
                "EchoDeck Linux speech bridge ready on port $bridgePort and SSIP port $ssipPort.",
            ).redirectErrorStream(true)
            pb.environment().putAll(env)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().use { it.readText().trim() }
            val code = proc.waitFor()
            if (code == 0) {
                Result.success("Linux speech bridge active (JSON port $bridgePort, SSIP port $ssipPort)")
            } else {
                Result.failure(IllegalStateException("spd-say exited with code $code: $out"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
