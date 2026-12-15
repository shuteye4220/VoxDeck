package app.gamenative.accessibility.jvpa

import android.content.Context
import app.gamenative.accessibility.agm.AudiogameCatalog
import app.gamenative.accessibility.agm.AudiogameRecipe
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * The JVPA game catalog.
 *
 * [load] is synchronous and offline: it serves the last successfully fetched
 * catalog from the on-disk cache, or the bundled asset on first run.
 * [refresh] is the lazy network path — the JVPA submenu kicks it off in the
 * background when it opens; on success it swaps the in-memory list and
 * rewrites the cache, on any failure it silently keeps what [load] serves.
 */
object JvpaCatalog {
    private const val ASSET_PATH = "voxdeck/jvpa-catalog.json"
    private const val CACHE_RELATIVE_PATH = "EchoDeck/jvpa-catalog.json"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    @Volatile
    private var cached: List<AudiogameRecipe>? = null

    fun load(context: Context): List<AudiogameRecipe> {
        cached?.let { return it }
        val recipes = readCacheFile(cacheFile(context)) ?: loadBundled(context)
        if (recipes != null) cached = recipes
        return recipes ?: emptyList()
    }

    private fun loadBundled(context: Context): List<AudiogameRecipe>? = try {
        val json = context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        AudiogameCatalog.parseJson(json).takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        Timber.w(e, "[VoxDeckJVPA] Could not load bundled JVPA catalog")
        null
    }

    internal fun cacheFile(context: Context): File = File(context.filesDir, CACHE_RELATIVE_PATH)

    internal fun readCacheFile(file: File): List<AudiogameRecipe>? = try {
        if (!file.isFile) {
            null
        } else {
            AudiogameCatalog.parseJson(file.readText(Charsets.UTF_8)).takeIf { it.isNotEmpty() }
        }
    } catch (e: Exception) {
        Timber.w(e, "[VoxDeckJVPA] Ignoring unreadable cached JVPA catalog")
        null
    }

    /** Parses an upstream (live-format) catalogue document. Throws on malformed input. */
    internal fun parseLiveCatalogue(upstreamJson: String): List<AudiogameRecipe> =
        AudiogameCatalog.parseJson(JvpaCatalogConverter.convert(upstreamJson))

    /**
     * Fetches the live catalogue on [Dispatchers.IO] and, on success, replaces
     * the in-memory list and persists the converted catalog as the cache used
     * by later opens. Returns true when the list changed. Any failure —
     * offline, HTTP error, unparseable data — returns false and leaves the
     * current catalog untouched; callers must not surface it as an error.
     */
    suspend fun refresh(context: Context): Boolean = withContext(Dispatchers.IO) {
        try {
            val upstream = fetch(JvpaCatalogConverter.CATALOGUE_URL)
            val converted = JvpaCatalogConverter.convert(upstream)
            val recipes = AudiogameCatalog.parseJson(converted)
            if (recipes.isEmpty()) {
                false
            } else {
                writeCacheFile(cacheFile(context), converted)
                cached = recipes
                true
            }
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckJVPA] Catalog refresh failed; keeping current catalog")
            false
        }
    }

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.setRequestProperty("User-Agent", "EchoDeck")
        return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun writeCacheFile(file: File, json: String) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json, Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.writeText(json, Charsets.UTF_8)
            temp.delete()
        }
    }

    /** Test hook: forget the in-memory copy so the next [load] re-reads disk. */
    internal fun resetInMemoryCache() {
        cached = null
    }
}
