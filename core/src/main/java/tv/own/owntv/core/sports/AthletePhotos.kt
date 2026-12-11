package tv.own.owntv.core.sports

import org.json.JSONObject

/**
 * glcn: a photo for the riders, drivers, snooker players and tennis players the ranking does not list, by name,
 * from galcn10/owntv-sports-data (athletes.json: Wikimedia Commons, found through Wikidata). The feeds of those
 * sports carry no pictures. Read at most every twelve hours; a name with no photo keeps its initials.
 */
object AthletePhotos {
    @Volatile private var photos: Map<String, String> = emptyMap()
    @Volatile private var readAt = 0L

    /** Goes up each time the file is read, so a card already drawn can take what came. */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun of(name: String?): String? = if (name.isNullOrBlank()) null else photos[fold(name)]

    suspend fun refresh(fetch: suspend (String) -> String) {
        val now = System.currentTimeMillis()
        if (now - readAt < REFRESH_MS) return
        readAt = now
        runCatching {
            val list = JSONObject(fetch(URL)).optJSONObject("photos") ?: return
            photos = list.keys().asSequence().mapNotNull { k -> list.optString(k).takeIf { it.startsWith("https://") }?.let { k to it } }.toMap()
            version.value++
        }.onFailure { readAt = now - REFRESH_MS + RETRY_MS }
    }

    private fun fold(text: String): String =
        java.text.Normalizer.normalize(text.trim(), java.text.Normalizer.Form.NFD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ").replace(Regex(" +"), " ").trim()

    private const val URL = "https://raw.githubusercontent.com/galcn10/owntv-sports-data/main/athletes.json"
    private const val REFRESH_MS = 12 * 3_600_000L
    private const val RETRY_MS = 10 * 60_000L
}
