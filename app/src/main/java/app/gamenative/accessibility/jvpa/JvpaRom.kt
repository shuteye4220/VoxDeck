package app.gamenative.accessibility.jvpa

import app.gamenative.accessibility.agm.AudiogameRecipe
import java.io.File
import java.io.InputStream
import java.util.zip.CRC32

/** How a JVPA package decides whether a ROM file is a game it can run. */
enum class JvpaRomMode {
    /** One game, identified by CRC32; its script loads the ROM from a fixed file name. */
    SINGLE,

    /** A collection: several known games, each identified by CRC32, coexisting in one folder. */
    COLLECTION,

    /** Any ROM for the right system is accepted; the package identifies it at runtime. */
    ANY,
}

/** A ROM dump a JVPA package recognizes, as listed in its `dat/games/<id>/manifest.lua`. */
data class JvpaKnownRom(
    /** CRC32 of the raw ROM image, upper-case hex, exactly as the manifest lists it. */
    val crc32: String,
    /** File name the ROM must have inside the game's ROM folder. */
    val canonicalName: String,
)

/**
 * Where an installed JVPA game keeps its ROMs and which dumps it recognizes.
 * The ROM folder layout, the CRC32 values and the canonical file names come
 * from the packages themselves: each one ships an (empty) ROM folder that the
 * launcher preserves across updates, and `dat/games/<id>/manifest.lua` lists
 * the accepted CRC32 for every game in the package.
 */
data class JvpaRomSpec(
    val gameId: String,
    /** ROM folder(s) relative to the game's folder inside the install dir. */
    val romSubdirs: List<String>,
    val mode: JvpaRomMode,
    val knownRoms: List<JvpaKnownRom> = emptyList(),
    /** Lower-case file extensions (no dot) this game can use. */
    val extensions: Set<String>,
    /** For multi-folder specs: extension -> subdir. Empty means "the one subdir". */
    val subdirByExtension: Map<String, String> = emptyMap(),
) {
    fun subdirFor(fileName: String): String {
        if (romSubdirs.size == 1) return romSubdirs.single()
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return subdirByExtension[extension] ?: romSubdirs.first()
    }

    fun acceptsExtension(fileName: String): Boolean =
        fileName.substringAfterLast('.', "").lowercase() in extensions

    fun knownRomForCrc(crc32Hex: String): JvpaKnownRom? =
        knownRoms.firstOrNull { it.crc32.equals(crc32Hex, ignoreCase = true) }
}

object JvpaRomSpecs {
    private val megaDriveExtensions = setOf("gen", "md", "bin", "smd")
    private val snesExtensions = setOf("sfc", "smc")

    val all: List<JvpaRomSpec> = listOf(
        // dat/games/sor1/manifest.lua; sor1.lua loads rom\Streets of Rage (World) (Rev A).gen.
        JvpaRomSpec(
            gameId = "sor1",
            romSubdirs = listOf("rom"),
            mode = JvpaRomMode.SINGLE,
            knownRoms = listOf(JvpaKnownRom("4052E845", "Streets of Rage (World) (Rev A).gen")),
            extensions = megaDriveExtensions,
        ),
        // dat/games/sor2/manifest.lua.
        JvpaRomSpec(
            gameId = "sor2",
            romSubdirs = listOf("rom"),
            mode = JvpaRomMode.SINGLE,
            knownRoms = listOf(JvpaKnownRom("E01FA526", "Streets of Rage 2 (USA).md")),
            extensions = megaDriveExtensions,
        ),
        // dat/games/brucelee/manifest.lua. The second CRC is the dump after the
        // soft-patch (Dragon - The Bruce Lee Story (USA).ips, shipped in rom/) is
        // applied; naming the file after the .ips makes the patch apply at load.
        JvpaRomSpec(
            gameId = "brucelee",
            romSubdirs = listOf("rom"),
            mode = JvpaRomMode.SINGLE,
            knownRoms = listOf(
                JvpaKnownRom("407C5C24", "Dragon - The Bruce Lee Story (USA).sfc"),
                JvpaKnownRom("3158EB76", "Dragon - The Bruce Lee Story (USA).sfc"),
            ),
            extensions = snesExtensions,
        ),
        // dat/games/sf2turbo/manifest.lua.
        JvpaRomSpec(
            gameId = "sf2turbo",
            romSubdirs = listOf("rom"),
            mode = JvpaRomMode.SINGLE,
            knownRoms = listOf(JvpaKnownRom("D43BC5A3", "Street Fighter II Turbo (USA) (Rev 1).sfc")),
            extensions = snesExtensions,
        ),
        // dat/games/fireemblem/manifest.lua: the USA and European dumps are both
        // accepted; the canonical name follows whichever CRC the user's dump has.
        JvpaRomSpec(
            gameId = "fireemblem",
            romSubdirs = listOf("rom"),
            mode = JvpaRomMode.SINGLE,
            knownRoms = listOf(
                JvpaKnownRom("A47246AE", "Fire Emblem - The Sacred Stones.gba"),
                JvpaKnownRom("B3005195", "Fire Emblem - The Sacred Stones (Europe) (En,Fr,De,Es,It).gba"),
            ),
            extensions = setOf("gba"),
        ),
        // The Pokémon scripts identify the game themselves (dat/games/pokemon
        // manifest lists no CRC): any dump for the right system is accepted,
        // routed into roms/gb, roms/gba or roms/nds by extension.
        JvpaRomSpec(
            gameId = "pokemon",
            romSubdirs = listOf("roms/gb", "roms/gba", "roms/nds"),
            mode = JvpaRomMode.ANY,
            extensions = setOf("gb", "gbc", "gba", "nds"),
            subdirByExtension = mapOf(
                "gb" to "roms/gb",
                "gbc" to "roms/gb",
                "gba" to "roms/gba",
                "nds" to "roms/nds",
            ),
        ),
        // Disc images are identified by serial at runtime (Final Fantasy I is
        // ULES-00986); the collection accepts several games/discs side by side.
        JvpaRomSpec(
            gameId = "ffcollection",
            romSubdirs = listOf("rom"),
            mode = JvpaRomMode.ANY,
            extensions = setOf("iso", "cso", "bin", "cue", "img", "pbp", "chd"),
        ),
        // dat/games/{sb1,sb2,hd}/manifest.lua in the Dragon Ball Collection package.
        JvpaRomSpec(
            gameId = "dragonball",
            romSubdirs = listOf("roms"),
            mode = JvpaRomMode.COLLECTION,
            knownRoms = listOf(
                JvpaKnownRom("8C7780BD", "Dragon Ball Z - Super Butouden (Japan).sfc"),
                JvpaKnownRom("A5E37609", "Dragon Ball Z - Super Butouden 2 (Japan).sfc"),
                JvpaKnownRom("F4AB1557", "Dragon Ball Z - Hyper Dimension (Japan).sfc"),
            ),
            extensions = snesExtensions,
        ),
    )

    fun forGame(gameId: String): JvpaRomSpec? = all.firstOrNull { it.gameId == gameId }
}

/** Outcome of copying one ROM into a game's ROM folder. */
sealed interface JvpaRomPlacement {
    data class Placed(
        val targetName: String,
        val crc32: String,
        /** True when the CRC matches a dump the package is known to recognize. */
        val recognized: Boolean,
    ) : JvpaRomPlacement

    data class Rejected(val reason: String) : JvpaRomPlacement
}

object JvpaRom {
    /** Extensions that are too ambiguous to attribute to a game by type alone in a folder scan. */
    private val ambiguousExtensions = setOf("bin", "cue", "img")

    fun crc32Hex(bytes: ByteArray): String {
        val crc = CRC32()
        crc.update(bytes)
        return formatCrc(crc.value)
    }

    fun crc32Hex(input: InputStream): String {
        val crc = CRC32()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            crc.update(buffer, 0, read)
        }
        return formatCrc(crc.value)
    }

    private fun formatCrc(value: Long): String = "%08X".format(value)

    /** The folder inside an install dir that holds the game's own files. */
    fun gameFolder(installDir: File, recipe: AudiogameRecipe): File {
        val parent = recipe.launcherExe.replace('\\', '/').substringBeforeLast('/', "")
        return if (parent.isEmpty()) installDir else File(installDir, parent)
    }

    fun romDir(gameFolder: File, spec: JvpaRomSpec, fileName: String): File =
        File(gameFolder, spec.subdirFor(fileName))

    /** ROM files currently in place for [spec] under [gameFolder]. */
    fun presentRoms(gameFolder: File, spec: JvpaRomSpec): List<File> =
        spec.romSubdirs.flatMap { subdir ->
            File(gameFolder, subdir).listFiles()
                ?.filter { it.isFile && spec.acceptsExtension(it.name) }
                ?: emptyList()
        }.sortedBy { it.name.lowercase() }

    fun isReady(gameFolder: File, spec: JvpaRomSpec): Boolean =
        presentRoms(gameFolder, spec).isNotEmpty()

    /**
     * Copies the stream from [openStream] into the game's ROM folder — the
     * same place the upstream flow ends up: either the launcher's own import
     * copies the file there, or the user copies it there by hand.
     *
     * The CRC32 is computed while copying. When it matches a known dump, the
     * file lands under the manifest's canonical name (single-game scripts load
     * their ROM from a fixed path, so the name matters as much as the folder).
     * An unrecognized dump for a single-game package is still placed under the
     * canonical name and flagged, exactly as if the user had copied it there
     * manually; the caller should warn that JVPA may not recognize it.
     */
    fun placeRom(
        spec: JvpaRomSpec,
        gameFolder: File,
        sourceName: String,
        openStream: () -> InputStream,
    ): JvpaRomPlacement {
        if (!spec.acceptsExtension(sourceName)) {
            return JvpaRomPlacement.Rejected("that file type is not a ROM this game uses")
        }
        val targetDir = romDir(gameFolder, spec, sourceName)
        targetDir.mkdirs()
        val temp = File(targetDir, ".voxdeck-rom-import.tmp")
        val crc = CRC32()
        try {
            openStream().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        crc.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: Exception) {
            temp.delete()
            return JvpaRomPlacement.Rejected("the selected file could not be read")
        }
        val crcHex = formatCrc(crc.value)
        val known = spec.knownRomForCrc(crcHex)
        val targetName: String
        val recognized: Boolean
        when (spec.mode) {
            JvpaRomMode.SINGLE -> {
                targetName = known?.canonicalName
                    ?: spec.knownRoms.firstOrNull()?.canonicalName
                    ?: sourceName
                recognized = known != null
            }
            JvpaRomMode.COLLECTION -> {
                targetName = known?.canonicalName ?: sourceName
                recognized = known != null
            }
            JvpaRomMode.ANY -> {
                targetName = sourceName
                recognized = true
            }
        }
        val target = File(targetDir, targetName)
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        return JvpaRomPlacement.Placed(targetName, crcHex, recognized)
    }

    /**
     * Decides which of [specs] a loose file from a folder scan belongs to.
     * A known CRC always wins. Otherwise only the accept-anything packages are
     * attributed, by extension — a loose SNES or Mega Drive image with an
     * unknown CRC could belong to several games, so it is left for the
     * per-game Import ROM button instead of being guessed into a folder.
     */
    fun matchSpec(specs: List<JvpaRomSpec>, fileName: String, crc32Hex: String): JvpaRomSpec? {
        specs.firstOrNull { it.knownRomForCrc(crc32Hex) != null }?.let { return it }
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (extension in ambiguousExtensions) return null
        return specs.firstOrNull { it.mode == JvpaRomMode.ANY && it.acceptsExtension(fileName) }
    }
}
