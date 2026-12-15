package app.gamenative.accessibility.speech

import android.content.Context
import com.winlator.core.WineRegistryEditor
import com.winlator.core.envvars.EnvVars
import com.winlator.xenvironment.ImageFs
import java.io.File
import timber.log.Timber

/**
 * Stages VoxDeck's pure Windows PE accessibility binaries into the Wine prefix:
 *  1. nvdaControllerClient32/64.dll and Tolk.dll (instant NVDA/Tolk speech bridge)
 *  2. android-wine-access.exe + 32/64-bit hook DLLs (UIA notifications for Prism mods,
 *     Win32 menus, standard Edit/Scintilla typing, and Win32 control/dialog focus reading)
 *
 * Registers android-wine-access.exe under HKLM\Software\Microsoft\Windows\CurrentVersion\Run
 * so Wine's explorer.exe launches it automatically on every container session.
 */
object VoxDeckSpeechBridgeInjector {

    private const val SPEECH_ASSET_ROOT = "voxdeck/speech-bridge"
    private const val WINE_ACCESS_ASSET_ROOT = "voxdeck/wine-access"
    private const val WINE_ACCESS_REL_DIR = "drive_c/voxdeck/wine-access"
    private const val WINE_ACCESS_WIN_PATH = "C:\\voxdeck\\wine-access\\android-wine-access.exe"
    private const val RUN_REG_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"

    private val WINE_ACCESS_FILES = listOf(
        "android-wine-access.exe",
        "wine-access-menu.dll",
        "wine-access-menu32.dll",
        "wine-access-menu-host32.exe",
    )

    fun prepareForWineLaunch(
        context: Context,
        imageFs: ImageFs,
        envVars: EnvVars,
        isWin64: Boolean,
    ) {
        VoxDeckSpeechRouter.init(context)
        val port = VoxDeckSpeechBridgeServer.start()
        val token = VoxDeckSpeechBridgeServer.sessionToken

        envVars.put("VOXDECK_SPEECH_PORT", port.toString())
        if (token.isNotEmpty()) {
            envVars.put("VOXDECK_SPEECH_TOKEN", token)
        }

        val winePrefix = File(imageFs.wineprefix)
        val system32 = File(winePrefix, "drive_c/windows/system32")
        val syswow64 = File(winePrefix, "drive_c/windows/syswow64")

        if (isWin64) {
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x64/nvdaControllerClient64.dll", File(system32, "nvdaControllerClient64.dll"))
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x64/Tolk.dll", File(system32, "Tolk.dll"))
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x64/sapi.dll", File(system32, "sapi.dll"))
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x86/nvdaControllerClient32.dll", File(syswow64, "nvdaControllerClient32.dll"))
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x86/Tolk.dll", File(syswow64, "Tolk.dll"))
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x86/sapi.dll", File(syswow64, "sapi.dll"))
        } else {
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x86/nvdaControllerClient32.dll", File(system32, "nvdaControllerClient32.dll"))
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x86/Tolk.dll", File(system32, "Tolk.dll"))
            copyAssetToFile(context, "$SPEECH_ASSET_ROOT/x86/sapi.dll", File(system32, "sapi.dll"))
        }

        // Prefer VoxDeck's native SAPI 5 COM bridge DLL over Wine's speech-dispatcher stub.
        val existingOverrides = envVars.get("WINEDLLOVERRIDES")
        if (!existingOverrides.contains("sapi=")) {
            val next = if (existingOverrides.isBlank()) "sapi=n,b" else "$existingOverrides;sapi=n,b"
            envVars.put("WINEDLLOVERRIDES", next)
        }

        val wineAccessDir = File(winePrefix, WINE_ACCESS_REL_DIR)
        for (fileName in WINE_ACCESS_FILES) {
            copyAssetToFile(context, "$WINE_ACCESS_ASSET_ROOT/$fileName", File(wineAccessDir, fileName))
        }

        registerAutoStartAndSapi(winePrefix, isWin64)

        Timber.i(
            "[VoxDeckBridge] Staged speech DLLs + android-wine-access into %s (win64=%b, port=%d)",
            winePrefix.absolutePath,
            isWin64,
            port,
        )
    }

    private fun registerAutoStartAndSapi(winePrefix: File, isWin64: Boolean) {
        val systemReg = File(winePrefix, "system.reg")
        if (!systemReg.isFile) {
            Timber.d("[VoxDeckBridge] system.reg not yet created at %s; skipping registry registration", systemReg.absolutePath)
            return
        }
        try {
            WineRegistryEditor(systemReg).use { editor ->
                editor.setCreateKeyIfNotExist(true)
                editor.setStringValue(RUN_REG_KEY, "EchoDeckWineAccess", WINE_ACCESS_WIN_PATH)

                // Register CLSID_SpVoice and ProgID SAPI.SpVoice for SAPI 5 COM and VB6 CreateObject games.
                val spVoiceClsid = "{96749377-3391-11D2-9EE3-00C04F797396}"
                editor.setStringValue("Software\\Classes\\SAPI.SpVoice", "", "VoxDeck SpVoice")
                editor.setStringValue("Software\\Classes\\SAPI.SpVoice\\CLSID", "", spVoiceClsid)
                editor.setStringValue("Software\\Classes\\CLSID\\$spVoiceClsid", "", "VoxDeck SpVoice")
                editor.setStringValue("Software\\Classes\\CLSID\\$spVoiceClsid\\InprocServer32", "", "C:\\windows\\system32\\sapi.dll")
                editor.setStringValue("Software\\Classes\\CLSID\\$spVoiceClsid\\InprocServer32", "ThreadingModel", "Both")
                if (isWin64) {
                    editor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$spVoiceClsid", "", "VoxDeck SpVoice")
                    editor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$spVoiceClsid\\InprocServer32", "", "C:\\windows\\syswow64\\sapi.dll")
                    editor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$spVoiceClsid\\InprocServer32", "ThreadingModel", "Both")
                }

                // Register CLSID_SpMemoryStream and ProgID SAPI.SpMemoryStream. Games that render
                // speech into memory to play it themselves (Manamon 2, for one) create this before
                // every Speak; without it they give up and say nothing. The bridge's stream stays
                // empty because the text has already gone to the screen reader.
                val spMemoryStreamClsid = "{5FB7EF7D-DFF4-468A-B6B7-2FCBD188F994}"
                editor.setStringValue("Software\\Classes\\SAPI.SpMemoryStream", "", "VoxDeck SpMemoryStream")
                editor.setStringValue("Software\\Classes\\SAPI.SpMemoryStream\\CLSID", "", spMemoryStreamClsid)
                editor.setStringValue("Software\\Classes\\CLSID\\$spMemoryStreamClsid", "", "VoxDeck SpMemoryStream")
                editor.setStringValue("Software\\Classes\\CLSID\\$spMemoryStreamClsid\\InprocServer32", "", "C:\\windows\\system32\\sapi.dll")
                editor.setStringValue("Software\\Classes\\CLSID\\$spMemoryStreamClsid\\InprocServer32", "ThreadingModel", "Both")
                if (isWin64) {
                    editor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$spMemoryStreamClsid", "", "VoxDeck SpMemoryStream")
                    editor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$spMemoryStreamClsid\\InprocServer32", "", "C:\\windows\\syswow64\\sapi.dll")
                    editor.setStringValue("Software\\Classes\\Wow6432Node\\CLSID\\$spMemoryStreamClsid\\InprocServer32", "ThreadingModel", "Both")
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckBridge] Failed to register VoxDeckWineAccess/SAPI in system.reg")
        }
    }

    private fun copyAssetToFile(context: Context, assetPath: String, destination: File) {
        try {
            destination.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                destination.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckBridge] Failed to stage %s -> %s", assetPath, destination.absolutePath)
        }
    }
}
