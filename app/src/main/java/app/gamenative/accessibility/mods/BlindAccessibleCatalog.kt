package app.gamenative.accessibility.mods

import android.content.Context
import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

data class BlindAccessibleGame(
    val name: String,
    val steamAppId: Int?,
    val section: String,
    val accessibilityLevel: String,
    val storeUrl: String,
    val modName: String,
    val modUrl: String,
    val githubRepo: String,
    val notes: String,
) {
    val requiresMod: Boolean get() = modUrl.isNotBlank() || githubRepo.isNotBlank()
}

data class BlindGamingFeedItem(
    val title: String,
    val link: String,
    val pubDate: String,
    val category: String,
)

data class CommunitySyncResult(
    val games: List<BlindAccessibleGame>,
    val feedItems: List<BlindGamingFeedItem>,
    val updatedLabel: String,
)

/**
 * Loads, parses, caches, and syncs the community blind-accessible PC games catalog from
 * https://github.com/ChristendomStrategist/blind-accessible-games-list and the live
 * recent-changes RSS feed from https://blindgaming.net/changes.rss.
 */
object BlindAccessibleCatalog {

    private const val SEED_ASSET_PATH = "voxdeck/blind-accessible-seed.json"
    private const val CACHE_DIR_NAME = "EchoDeck/cache"
    private const val CATALOG_CACHE_FILE = "blind-accessible-catalog.json"
    private const val FEED_CACHE_FILE = "blindgaming-feed.json"

    private const val LIVE_README_URL =
        "https://raw.githubusercontent.com/ChristendomStrategist/blind-accessible-games-list/main/README.md"
    private const val LIVE_RSS_URL = "https://blindgaming.net/changes.rss"

    private val LINK_REGEX = Regex("""\[([^\]]+)]\((https?://[^)\s]+)\)""")
    private val STEAM_APP_REGEX = Regex("""store\.steampowered\.com/app/(\d+)""")
    private val GITHUB_REPO_REGEX = Regex("""github\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)""")
    private val RSS_ITEM_REGEX = Regex("""<item>(.*?)</item>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val NORMALIZE_REGEX = Regex("[^a-z0-9]")

    @Volatile
    private var cachedGames: List<BlindAccessibleGame>? = null

    @Volatile
    private var cachedFeed: List<BlindGamingFeedItem>? = null

    fun loadGames(context: Context): List<BlindAccessibleGame> {
        cachedGames?.let { return it }
        val localCache = File(File(context.filesDir, CACHE_DIR_NAME), CATALOG_CACHE_FILE)
        val loaded = if (localCache.isFile) {
            runCatching { parseCatalogJson(localCache.readText()) }.getOrNull()
        } else {
            null
        } ?: runCatching {
            val raw = context.assets.open(SEED_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseCatalogJson(raw)
        }.getOrElse { e ->
            Timber.e(e, "[VoxDeckMods] Failed to load blind-accessible seed catalog")
            emptyList()
        }
        cachedGames = loaded
        return loaded
    }

    fun loadFeed(context: Context): List<BlindGamingFeedItem> {
        cachedFeed?.let { return it }
        val localCache = File(File(context.filesDir, CACHE_DIR_NAME), FEED_CACHE_FILE)
        val loaded = if (localCache.isFile) {
            runCatching { parseFeedJson(localCache.readText()) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        cachedFeed = loaded
        return loaded
    }

    suspend fun syncFromNetwork(context: Context): Result<CommunitySyncResult> = withContext(Dispatchers.IO) {
        try {
            val readmeRaw = fetchText(LIVE_README_URL)
            val parsedGames = parseReadmeMarkdown(readmeRaw)
            val gamesToSave = if (parsedGames.isNotEmpty()) parsedGames else loadGames(context)

            val feedItems = runCatching {
                val rssRaw = fetchText(LIVE_RSS_URL)
                parseChangesRss(rssRaw)
            }.getOrElse { e ->
                Timber.w(e, "[VoxDeckMods] Could not fetch blindgaming.net RSS feed")
                loadFeed(context)
            }

            val cacheDir = File(context.filesDir, CACHE_DIR_NAME).apply { mkdirs() }
            if (gamesToSave.isNotEmpty()) {
                File(cacheDir, CATALOG_CACHE_FILE).writeText(serializeCatalogJson(gamesToSave))
                cachedGames = gamesToSave
            }
            if (feedItems.isNotEmpty()) {
                File(cacheDir, FEED_CACHE_FILE).writeText(serializeFeedJson(feedItems))
                cachedFeed = feedItems
            }

            Result.success(
                CommunitySyncResult(
                    games = gamesToSave,
                    feedItems = feedItems,
                    updatedLabel = "${gamesToSave.size} blind-accessible games and ${feedItems.size} recent feed updates",
                ),
            )
        } catch (e: Exception) {
            Timber.w(e, "[VoxDeckMods] Community catalog sync failed")
            Result.failure(e)
        }
    }

    fun matchLibraryItem(
        item: LibraryItem,
        catalog: List<BlindAccessibleGame>,
    ): BlindAccessibleGame? {
        if (catalog.isEmpty()) return null
        if (item.gameSource == GameSource.STEAM) {
            val byId = catalog.firstOrNull { it.steamAppId != null && it.steamAppId == item.gameId }
            if (byId != null) return byId
        }
        val normItem = normalizeTitle(item.name)
        if (normItem.length < 3) return null
        return catalog.firstOrNull { normalizeTitle(it.name) == normItem }
    }

    internal fun normalizeTitle(raw: String): String =
        raw.lowercase().replace(NORMALIZE_REGEX, "")

    internal fun parseCatalogJson(jsonText: String): List<BlindAccessibleGame> {
        val root = JSONObject(jsonText)
        val arr = root.optJSONArray("games") ?: return emptyList()
        val list = ArrayList<BlindAccessibleGame>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val steamId = if (obj.isNull("steamAppId")) null else obj.optInt("steamAppId", -1).takeIf { it > 0 }
            list.add(
                BlindAccessibleGame(
                    name = obj.optString("name", "").trim(),
                    steamAppId = steamId,
                    section = obj.optString("section", "games"),
                    accessibilityLevel = obj.optString("accessibilityLevel", "Accessible"),
                    storeUrl = obj.optString("storeUrl", ""),
                    modName = obj.optString("modName", ""),
                    modUrl = obj.optString("modUrl", ""),
                    githubRepo = obj.optString("githubRepo", ""),
                    notes = obj.optString("notes", ""),
                ),
            )
        }
        return list.filter { it.name.isNotBlank() }
    }

    internal fun serializeCatalogJson(games: List<BlindAccessibleGame>): String {
        val arr = JSONArray()
        for (g in games) {
            arr.put(
                JSONObject().apply {
                    put("name", g.name)
                    if (g.steamAppId != null) put("steamAppId", g.steamAppId) else put("steamAppId", JSONObject.NULL)
                    put("section", g.section)
                    put("accessibilityLevel", g.accessibilityLevel)
                    put("storeUrl", g.storeUrl)
                    put("modName", g.modName)
                    put("modUrl", g.modUrl)
                    put("githubRepo", g.githubRepo)
                    put("notes", g.notes)
                },
            )
        }
        return JSONObject().apply {
            put("count", games.size)
            put("games", arr)
        }.toString()
    }

    internal fun parseReadmeMarkdown(markdown: String): List<BlindAccessibleGame> {
        val out = mutableListOf<BlindAccessibleGame>()
        var section = "games"
        for (rawLine in markdown.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("#")) {
                val low = line.lowercase()
                section = when {
                    low.contains("accidentally accessible") -> "accidental"
                    low.contains("ios games") -> "ios"
                    low == "## games" -> "games"
                    low.contains("donate") -> "other"
                    else -> section
                }
                continue
            }
            if (section != "games" && section != "accidental") continue
            if (!line.startsWith("- ")) continue

            val links = LINK_REGEX.findAll(line).toList()
            if (links.isEmpty()) continue

            val firstLabel = links[0].groupValues[1].trim().trimEnd(',')
            val firstUrl = links[0].groupValues[2].trim()
            if (firstLabel.isEmpty()) continue

            var steamAppId: Int? = null
            var storeUrl = firstUrl
            var modName = ""
            var modUrl = ""
            var githubRepo = ""

            for (m in links) {
                val label = m.groupValues[1].trim().trimEnd(',')
                val url = m.groupValues[2].trim()
                val steamMatch = STEAM_APP_REGEX.find(url)
                if (steamMatch != null && steamAppId == null) {
                    steamAppId = steamMatch.groupValues[1].toIntOrNull()
                    storeUrl = url
                    continue
                }
                if (url != firstUrl && modUrl.isEmpty()) {
                    modName = label
                    modUrl = url
                }
                val ghMatch = GITHUB_REPO_REGEX.find(url)
                if (ghMatch != null && githubRepo.isEmpty()) {
                    githubRepo = ghMatch.groupValues[1].trimEnd('/')
                }
            }

            val plain = LINK_REGEX.replace(line.substring(2), "$1")
            val notes = if (" - " in plain) plain.substringAfter(" - ").trim() else plain.trim()
            val lowNotes = notes.lowercase()
            val level = when {
                "fully accessible" in lowNotes -> "Fully accessible"
                "mostly accessible" in lowNotes -> "Mostly accessible"
                "work in progress" in lowNotes -> "Work in progress"
                section == "accidental" -> "Accidentally accessible"
                else -> "Accessible"
            }

            out.add(
                BlindAccessibleGame(
                    name = firstLabel,
                    steamAppId = steamAppId,
                    section = section,
                    accessibilityLevel = level,
                    storeUrl = storeUrl,
                    modName = modName,
                    modUrl = modUrl,
                    githubRepo = githubRepo,
                    notes = notes,
                ),
            )
        }
        return out
    }

    internal fun parseChangesRss(xml: String): List<BlindGamingFeedItem> {
        val items = mutableListOf<BlindGamingFeedItem>()
        for (match in RSS_ITEM_REGEX.findAll(xml)) {
            val block = match.groupValues[1]
            val title = decodeXmlEntities(extractTag(block, "title")).trim()
            val link = decodeXmlEntities(extractTag(block, "link")).trim()
            val pubDate = decodeXmlEntities(extractTag(block, "pubDate")).trim()
            val guid = extractTag(block, "guid").lowercase()
            if (title.isEmpty()) continue
            val category = when {
                guid.startsWith("mod-") || title.contains("released", ignoreCase = true) -> "Mod release"
                guid.startsWith("price-") || title.contains("dropped to", ignoreCase = true) -> "Price drop"
                else -> "Catalog update"
            }
            items.add(BlindGamingFeedItem(title = title, link = link, pubDate = pubDate, category = category))
        }
        return items
    }

    private fun parseFeedJson(jsonText: String): List<BlindGamingFeedItem> {
        val arr = JSONArray(jsonText)
        val list = ArrayList<BlindGamingFeedItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(
                BlindGamingFeedItem(
                    title = o.optString("title", ""),
                    link = o.optString("link", ""),
                    pubDate = o.optString("pubDate", ""),
                    category = o.optString("category", "Catalog update"),
                ),
            )
        }
        return list.filter { it.title.isNotBlank() }
    }

    private fun serializeFeedJson(items: List<BlindGamingFeedItem>): String {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("title", item.title)
                    put("link", item.link)
                    put("pubDate", item.pubDate)
                    put("category", item.category)
                },
            )
        }
        return arr.toString()
    }

    private fun extractTag(block: String, tag: String): String {
        val regex = Regex("""<$tag[^>]*>(.*?)</$tag>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val raw = regex.find(block)?.groupValues?.getOrNull(1).orEmpty()
        return raw.removePrefix("<![CDATA[").removeSuffix("]]>")
    }

    private fun decodeXmlEntities(s: String): String =
        s.replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#34;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")

    private fun fetchText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "EchoDeck (Android)")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code for $urlStr")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
