package app.gamenative.accessibility.jvpa

import app.gamenative.accessibility.agm.AudiogameCatalog
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bundled JVPA asset is a snapshot of the live catalogue, not a mirror of
 * it: the refresh path (see [JvpaCatalog.refresh]) replaces it at runtime, so
 * these tests assert schema validity of the snapshot and that the converter
 * parses a fixture captured from the real live catalogue — not that the two
 * agree game-for-game forever.
 */
class JvpaCatalogTest {

    private fun loadBundledAsset(): String {
        val relative = "assets/voxdeck/jvpa-catalog.json"
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/$relative"),
                File(dir, "src/main/$relative"),
            )) {
                if (candidate.isFile) return candidate.readText(Charsets.UTF_8)
            }
            dir = dir.parentFile
        }
        error("Could not locate bundled jvpa-catalog.json from ${System.getProperty("user.dir")}")
    }

    private fun loadLiveFixture(): String {
        val stream = javaClass.getResourceAsStream("/jvpa/catalogue-live.json")
        assertNotNull("Missing test fixture /jvpa/catalogue-live.json", stream)
        return stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    @Test
    fun bundledAssetParsesAndIsSchemaValid() {
        val games = AudiogameCatalog.parseJson(loadBundledAsset())
        assertTrue("Bundled JVPA snapshot should not be empty", games.isNotEmpty())
        assertEquals("Game ids must be unique", games.size, games.map { it.id }.toSet().size)
        for (game in games) {
            assertTrue("id must not be blank", game.id.isNotBlank())
            assertTrue("name must not be blank for ${game.id}", game.name.isNotBlank())
            assertTrue("${game.id} must have at least one download", game.downloads.isNotEmpty())
            assertTrue(
                "${game.id} downloads must be absolute JVPA URLs",
                game.downloads.all { it.startsWith("https://jeuxvideopouraveugles.fr/partage/JVPAGames/") },
            )
            assertTrue(
                "${game.id} launcherExe must be <folder>/<exe>, was ${game.launcherExe}",
                game.launcherExe.contains('/'),
            )
            assertEquals("zip", game.installType)
        }
    }

    @Test
    fun bundledAssetCoversTheKnownGames() {
        val ids = AudiogameCatalog.parseJson(loadBundledAsset()).map { it.id }.toSet()
        assertEquals(
            setOf(
                "sor1", "sor2", "brucelee", "fireemblem",
                "pokemon", "sf2turbo", "ffcollection", "dragonball",
            ),
            ids,
        )
    }

    @Test
    fun liveFixtureConvertsToTheBundledGameSet() {
        val converted = JvpaCatalog.parseLiveCatalogue(loadLiveFixture())
        val bundledIds = AudiogameCatalog.parseJson(loadBundledAsset()).map { it.id }.toSet()
        assertEquals(bundledIds, converted.map { it.id }.toSet())

        val sor1 = converted.first { it.id == "sor1" }
        assertEquals(
            "https://jeuxvideopouraveugles.fr/partage/JVPAGames/jeux/street%20of%20rage.zip",
            sor1.downloads[0],
        )
        assertEquals(
            "https://jeuxvideopouraveugles.fr/partage/JVPAGames/emulateurs/RetroArch.zip",
            sor1.downloads[1],
        )
        assertEquals("street of rage/Street_of_rage.exe", sor1.launcherExe)
        assertTrue(sor1.notes.contains("JVPA packages ship without game ROMs"))
        assertTrue(sor1.notes.contains("Latest from JVPA:"))

        // Every converted game depends only on its own zip plus RetroArch.
        for (game in converted) {
            assertEquals("${game.id} should have game zip + RetroArch", 2, game.downloads.size)
            assertTrue(game.downloads[1].endsWith("emulateurs/RetroArch.zip"))
        }
    }

    @Test
    fun converterStripsUtf8Bom() {
        val withBom = "\uFEFF" + loadLiveFixture()
        val converted = JvpaCatalog.parseLiveCatalogue(withBom)
        assertEquals(8, converted.size)
    }

    @Test
    fun converterRejectsMalformedCatalogue() {
        assertThrows(Exception::class.java) { JvpaCatalogConverter.convert("{not json") }
        assertThrows(Exception::class.java) { JvpaCatalogConverter.convert("""{"paquets": []}""") }
        assertThrows(Exception::class.java) {
            JvpaCatalogConverter.convert("""{"paquets": [{"id": "x", "type": "logiciel"}]}""")
        }
    }

    @Test
    fun cacheFileRoundTripAndCorruptionFallback() {
        val dir = createTempDir("jvpa-catalog-test")
        try {
            val cacheFile = File(dir, "jvpa-catalog.json")
            assertNull(JvpaCatalog.readCacheFile(cacheFile))

            cacheFile.writeText(JvpaCatalogConverter.convert(loadLiveFixture()), Charsets.UTF_8)
            val fromCache = JvpaCatalog.readCacheFile(cacheFile)
            assertNotNull(fromCache)
            assertEquals(8, fromCache!!.size)

            cacheFile.writeText("{corrupt", Charsets.UTF_8)
            assertNull("A corrupt cache must fall back, not crash", JvpaCatalog.readCacheFile(cacheFile))

            cacheFile.writeText("""{"games": []}""", Charsets.UTF_8)
            assertNull("An empty cache must fall back to the bundled asset", JvpaCatalog.readCacheFile(cacheFile))
        } finally {
            dir.deleteRecursively()
        }
    }
}
