package tv.own.owntv.core.sports

import org.json.JSONObject
import tv.own.owntv.core.sports.model.Match
import tv.own.owntv.core.sports.model.Sport

/**
 * glcn: where a match is played, for the feeds that do not say: the home club's arena (basketball and handball
 * leagues, by league and team) and a big tennis tournament's ground (by the tournament's name). From
 * galcn10/owntv-sports-data (venues.json). Read at most every twelve hours.
 */
object Venues {
    @Volatile private var teams: Map<String, Map<String, String>> = emptyMap()
    @Volatile private var tennis: List<Pair<List<String>, String>> = emptyList()
    @Volatile private var readAt = 0L

    /** Goes up each time the file is read, so a card already drawn can take what came. */
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** [match]'s own venue when its feed gave one; else the tournament's ground or the home side's arena. */
    fun of(match: Match): String? = match.venue?.takeIf { it.isNotBlank() } ?: when {
        match.sport == Sport.TENNIS -> {
            val plain = java.text.Normalizer.normalize(match.leagueName, java.text.Normalizer.Form.NFD)
                .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.lowercase()
            tennis.firstOrNull { (names, _) -> names.any { it in plain } }?.second
        }
        else -> match.home?.team?.id?.let { teams[match.leagueSlug]?.get(it) }
    }

    suspend fun refresh(fetch: suspend (String) -> String) {
        val now = System.currentTimeMillis()
        if (now - readAt < REFRESH_MS) return
        readAt = now
        runCatching {
            val root = JSONObject(fetch(URL))
            root.optJSONObject("teams")?.let { leagues ->
                teams = leagues.keys().asSequence().associateWith { slug ->
                    val ids = leagues.optJSONObject(slug)
                    ids?.keys()?.asSequence()?.mapNotNull { id -> ids.optString(id).takeIf { it.isNotEmpty() }?.let { id to it } }?.toMap().orEmpty()
                }
            }
            root.optJSONArray("tennis")?.let { list ->
                tennis = (0 until list.length()).mapNotNull { i ->
                    val t = list.optJSONObject(i) ?: return@mapNotNull null
                    val names = t.optJSONArray("names")?.let { n -> (0 until n.length()).map { n.optString(it) }.filter { it.isNotEmpty() } }.orEmpty()
                    val venue = t.optString("venue")
                    if (names.isEmpty() || venue.isEmpty()) null else names to venue
                }
            }
            version.value++
        }.onFailure { readAt = now - REFRESH_MS + RETRY_MS }
        runCatching {
            val list = JSONObject(fetch(PHOTOS_URL)).optJSONObject("photos") ?: return@runCatching
            photos = list.keys().asSequence().mapNotNull { key ->
                val o = list.optJSONObject(key) ?: return@mapNotNull null
                val url = o.optString("u").takeIf { it.startsWith("https://") } ?: return@mapNotNull null
                key to VenuePhoto(url, o.optString("a"), o.optString("l"))
            }.toMap()
            version.value++
        }
        runCatching {
            val doc = JSONObject(fetch(BROADCASTERS_URL))
            doc.optJSONObject("groups")?.let { g ->
                groups = g.keys().asSequence().flatMap { name ->
                    val list = g.optJSONArray(name)
                    (0 until (list?.length() ?: 0)).map { list!!.optString(it).uppercase() to name.uppercase() }
                }.toMap()
            }
            val leagues = doc.optJSONObject("leagues") ?: return@runCatching
            broadcasters = leagues.keys().asSequence().associateWith { slug ->
                val countries = leagues.optJSONObject(slug)
                countries?.keys()?.asSequence()?.mapNotNull { c ->
                    val o = countries.optJSONObject(c) ?: return@mapNotNull null
                    fun names(k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
                    c.uppercase() to Rights(names("pay"), names("free"))
                }?.toMap().orEmpty()
            }
            version.value++
        }
    }

    /** glcn: a photo of a venue on Wikimedia Commons — its 1280-px picture, its author and its licence. */
    data class VenuePhoto(val url: String, val author: String, val licence: String) {
        /** "Foto: author · CC BY-SA 4.0" — what the picture must carry. */
        val credit: String get() = listOf(author, licence).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** glcn: who shows a competition in one country: where every match or most are ([pay]), and free-to-air ([free]). */
    data class Rights(val pay: List<String>, val free: List<String>)

    @Volatile private var photos: Map<String, VenuePhoto> = emptyMap()
    @Volatile private var broadcasters: Map<String, Map<String, Rights>> = emptyMap()

    /** The photo of the venue called [venue] ("Riyadh Air Metropolitano, Madrid, Spain"): matched on its name before the comma. */
    fun photoOf(venue: String?): VenuePhoto? {
        if (venue.isNullOrBlank() || photos.isEmpty()) return null
        return photos[fold(venue.substringBefore(','))]
    }

    /** The photo of where [match] is played. */
    fun photoOf(match: Match): VenuePhoto? = photoOf(of(match))

    /** Country (ISO code) -> the group the file lists it in ("SA": Spanish-speaking South America, "CA": Central America). */
    @Volatile private var groups: Map<String, String> = emptyMap()

    /**
     * Who shows [leagueSlug] in [country] (an ISO code, or a group's own name): the country's own entry, else its
     * group's; null when the file says nothing for either.
     */
    fun rights(leagueSlug: String, country: String): Rights? {
        val league = broadcasters[leagueSlug] ?: return null
        val c = country.uppercase()
        return league[c] ?: groups[c]?.let { league[it] }
    }

    private fun fold(text: String): String =
        java.text.Normalizer.normalize(text.trim(), java.text.Normalizer.Form.NFD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.lowercase()

    private const val PHOTOS_URL = "https://raw.githubusercontent.com/galcn10/owntv-sports-data/main/venue_photos.json"
    private const val BROADCASTERS_URL = "https://raw.githubusercontent.com/galcn10/owntv-sports-data/main/broadcasters.json"
    private const val URL = "https://raw.githubusercontent.com/galcn10/owntv-sports-data/main/venues.json"
    private const val REFRESH_MS = 12 * 3_600_000L
    private const val RETRY_MS = 10 * 60_000L
}
