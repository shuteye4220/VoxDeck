package app.gamenative.accessibility.lgm

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxGameManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `parses bundled lgm catalog json with web, arm64 appimages, and mod titles`() {
        val asset = File("src/main/assets/voxdeck/lgm-catalog.json")
        assertTrue("Expected lgm-catalog.json at ${asset.absolutePath}", asset.isFile)
        val games = LinuxGameCatalog.parseJson(asset.readText())
        assertTrue("Expected at least 50 LGM entries, got ${games.size}", games.size >= 50)

        val aliens = games.first { it.id == "aliens" }
        assertTrue(aliens.isWebGame)
        assertEquals("https://files.jantrid.net/aliens/", aliens.webUrl)

        val papaSangre = games.first { it.id == "papa-sangre" }
        assertEquals(LinuxRuntimeKind.LINUX_APPIMAGE_ARM64, papaSangre.runtimeKind)
        assertTrue(papaSangre.supportsArm64)
        assertTrue(papaSangre.downloadUrls.any { it.contains("aarch64") })

        val freightFate = games.first { it.id == "freight-fate" }
        assertEquals(LinuxRuntimeKind.LINUX_APPIMAGE_ARM64, freightFate.runtimeKind)

        val slayTheSpire = games.first { it.id == "slay-the-spire" }
        assertTrue(slayTheSpire.isModRouted)
        assertEquals("646570", slayTheSpire.steamAppId)

        val wickets = games.first { it.id == "wickets" }
        assertEquals("orinks-games/wickets", wickets.githubRepo)

        val rsGames = games.first { it.id == "rs-games" }
        assertEquals("rs-games", rsGames.agmEquivalentId)
    }

    @Test
    fun `ssip server speaks multiline text, unstuffs leading dots, and handles cancel`() {
        val input = listOf(
            "SET SELF PRIORITY IMPORTANT",
            "SPEAK",
            "Welcome to EchoDeck",
            "..dot line",
            ".",
            "CANCEL ALL",
            "QUIT",
        ).joinToString("\r\n") + "\r\n"

        val out = StringWriter()
        val spoken = mutableListOf<Pair<String, Boolean>>()
        var cancelCount = 0

        VoxDeckSsipServer.processSession(
            reader = BufferedReader(StringReader(input)),
            writer = BufferedWriter(out),
            onSpeak = { text, interrupt -> spoken.add(text to interrupt) },
            onCancel = { cancelCount++ },
        )

        assertEquals(1, spoken.size)
        assertEquals("Welcome to EchoDeck\n.dot line", spoken[0].first)
        assertTrue(spoken[0].second)
        assertEquals(1, cancelCount)
        val replies = out.toString()
        assertTrue(replies.contains("230 OK RECEIVING DATA"))
        assertTrue(replies.contains("225 OK MESSAGE QUEUED"))
        assertTrue(replies.contains("200 OK CANCELED"))
        assertTrue(replies.contains("231 HAPPY HACKING"))
    }

    @Test
    fun `binary inspector distinguishes script, bionic arm64 elf, glibc arm64 elf, and x86_64 elf`() {
        val script = tempFolder.newFile("demo.sh").apply {
            writeText("#!/system/bin/sh\necho hi\n")
        }
        val scriptInfo = LinuxNativeRuntime.inspectBinary(script)
        assertEquals(LinuxNativeRuntime.BinaryFormat.SCRIPT, scriptInfo.format)
        assertTrue(scriptInfo.canRunDirectlyOnAndroidBionic)

        // Check our compiled native ARM64 Android Bionic spd-say binary!
        val spdSay = File("src/main/assets/voxdeck/linux-speech/bin/spd-say")
        assertTrue("Expected compiled ARM64 spd-say at ${spdSay.absolutePath}", spdSay.isFile)
        val spdInfo = LinuxNativeRuntime.inspectBinary(spdSay)
        assertEquals(LinuxNativeRuntime.BinaryFormat.ELF_AARCH64_BIONIC, spdInfo.format)
        assertTrue(spdInfo.canRunDirectlyOnAndroidBionic)

        // Synthetic x86_64 ELF header (machine = 62)
        val x64 = tempFolder.newFile("game.x86_64").apply {
            val bytes = ByteArray(64)
            bytes[0] = 0x7F; bytes[1] = 'E'.code.toByte(); bytes[2] = 'L'.code.toByte(); bytes[3] = 'F'.code.toByte()
            bytes[18] = 62; bytes[19] = 0
            writeBytes(bytes)
        }
        val x64Info = LinuxNativeRuntime.inspectBinary(x64)
        assertEquals(LinuxNativeRuntime.BinaryFormat.ELF_X86_64, x64Info.format)
        assertFalse(x64Info.canRunDirectlyOnAndroidBionic)
    }

    @Test
    fun `linux speech shim builds expected PATH, PYTHONPATH, and SPEECHD_ADDRESS`() {
        val root = tempFolder.newFolder("shim")
        val bin = File(root, "bin").apply { mkdirs() }
        val py = File(root, "python").apply { mkdirs() }
        val env = VoxDeckLinuxSpeechShim.buildEnvironment(
            staged = VoxDeckLinuxSpeechShim.StagedShim(root, bin, py),
            baseEnv = mapOf("PATH" to "/system/bin"),
            bridgePort = 3458,
            bridgeToken = "tok123",
            ssipAddress = "inet_socket:127.0.0.1:6560",
        )
        assertTrue(env["PATH"]!!.startsWith(bin.absolutePath))
        assertEquals(py.absolutePath, env["PYTHONPATH"])
        assertEquals("3458", env["VOXDECK_SPEECH_PORT"])
        assertEquals("tok123", env["VOXDECK_SPEECH_TOKEN"])
        assertEquals("inet_socket:127.0.0.1:6560", env["SPEECHD_ADDRESS"])
    }

    @Test
    fun `ipfs url expansion adds fallback gateways and parses filename parameter`() {
        val url = "https://ipfs.stormux.org/ipfs/QmVGVXjZWXN3ETyBYGo244KMxzc37hAkFPNF3YnMeXD8Vv?filename=PapaSangre-1.0.7-aarch64.AppImage"
        val expanded = LinuxGameInstaller.expandIpfsUrls(url)
        assertEquals(3, expanded.size)
        assertTrue(expanded.any { it.startsWith("https://ipfs.io/ipfs/") })
        assertEquals("PapaSangre-1.0.7-aarch64.AppImage", LinuxGameInstaller.filenameFromUrl(url, "fallback.bin"))
    }
}
