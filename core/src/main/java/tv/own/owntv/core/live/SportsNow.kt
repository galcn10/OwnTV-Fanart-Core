package tv.own.owntv.core.live

import android.os.SystemClock
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import java.text.Normalizer

/**
 * glcn: "Sports now" — every channel of the given playlists whose programme on air right now is sport,
 * judged from the guide's categories first and its title second ("Fútbol", "Deportes", "LaLiga",
 * "Champions", "NBA", "Fórmula 1"…). Live events ("DIRECTO …") come first, then by start time.
 */
class SportsNow(
    private val channelDao: ChannelDao,
    private val guide: GuideReader,
) {

    data class Entry(val channel: ChannelEntity, val programme: EpgProgrammeEntity)

    suspend fun find(
        sourceIds: List<Long>,
        cust: SectionCustomizations,
        globalShiftMinutes: Int,
        now: Long = System.currentTimeMillis(),
        /**
         * glcn: the sides the person follows, lower case — their names and short names. This row is found by
         * reading every channel in the lists, so it knows nothing of countries or leagues: with lists from more
         * than one country it came out a jumble of whatever sport happened to be on. What they follow is ranked
         * first. It only orders, never drops, so a name that fails to match costs nothing and an empty set leaves
         * the row exactly as it was.
         */
        followed: Set<String> = emptySet(),
    ): List<Entry> {
        if (sourceIds.isEmpty()) return emptyList()
        // glcn: what was found a moment ago, rather than finding it again.
        //
        // Inicio is built again whenever anything on it changes, and each build asked this afresh: on a
        // 14,000-channel lineup the scan took between one and five seconds and it ran six times in the first
        // twelve minutes, for a row of twenty entries that cannot have changed in between. A programme runs for
        // the best part of an hour; half a minute of memory costs nothing in freshness and takes the scan off
        // every build but the first.
        val key = Key(sourceIds, cust, globalShiftMinutes, followed)
        kept?.takeIf { it.key == key && now - it.at < KEEP_MS }?.let { return it.entries }
        val startedAt = SystemClock.elapsedRealtime()
        val channels = channelDao.allForSources(sourceIds, MAX_CHANNELS)
            .filter { CustomizeKeys.channel(it) !in cust.hiddenItems }
            .map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
        if (channels.isEmpty()) return emptyList()
        val byId = channels.associateBy { it.id }
        val slice = guide.slice(channels, cust, globalShiftMinutes, now, now + 1)
        // glcn: this row is read out of every channel in the lists, so what it costs grows with the lineup and it
        // is paid on every build of Inicio, the row hidden or not -- Destacados draws from the same find. The
        // report carries the size of that scan so the next slow start says whether this is where the time went.
        tv.own.owntv.core.util.Perf.stamp(
            "sports-scan ${channels.size}ch took=${SystemClock.elapsedRealtime() - startedAt}ms",
        )
        return found(key, now, slice.mapNotNull { (id, rows) ->
            val ch = byId[id] ?: return@mapNotNull null
            val p = rows.filter { now in it.startMs until it.stopMs }.maxByOrNull { it.startMs } ?: return@mapNotNull null
            if (isSport(p)) Entry(ch, p) else null
        }
            // One row per programme: the same match on an HD and an SD copy shows once.
            // glcn: one card per event — the same match on an HD and an SD channel, or on two channels of the
            // same family ("M+DEPORTESHD", "M+ DEPORTES"), shows once, on its HD channel.
            .sortedByDescending { HD_NAME.containsMatchIn(it.channel.name) }
            .distinctBy { it.programme.title.lowercase().trim() + "|" + it.programme.startMs }
            .sortedWith(
                compareByDescending<Entry> { isLive(it.programme) }
                    .thenByDescending { e -> followed.any { it in e.programme.title.lowercase() || it in e.channel.name.lowercase() } }
                    .thenBy { it.programme.startMs },
            ),
        )
    }

    /** Keeps what the scan found, so the next build of Inicio reads it instead of scanning again. */
    private fun found(key: Key, now: Long, entries: List<Entry>): List<Entry> {
        kept = Kept(key, now, entries)
        return entries
    }

    private data class Key(
        val sourceIds: List<Long>,
        val cust: SectionCustomizations,
        val shiftMinutes: Int,
        val followed: Set<String>,
    )

    private class Kept(val key: Key, val at: Long, val entries: List<Entry>)

    companion object {
        // Shared, not per instance: Inicio builds a new SportsNow for every build, so anything kept on the
        // instance would be thrown away with it and the scan would run again regardless.
        @Volatile
        private var kept: Kept? = null

        private const val MAX_CHANNELS = 5_000

        /** Long enough to cover a burst of builds, far shorter than any programme. */
        private const val KEEP_MS = 30_000L

        private val SPORT_WORDS = listOf(
            "deport", "futbol", "baloncesto", "basket", "tenis", "golf", "motor", "motociclismo",
            "automovilismo", "formula 1", "f1", "motogp", "ciclismo", "rugby", "balonmano", "boxeo",
            "atletismo", "natacion", "voleibol", "padel", "laliga", "liga de campeones", "champions",
            "europa league", "conference league", "copa del rey", "nba", "euroliga", "euroleague", "eurocup", "acb", "primera feb",
            "nfl", "ufc", "sport", "wwe", "hipica", "esqui", "dardos", "snooker",
        )
        // glcn: compiled once — the sort compiled one per comparison, and fold runs twice per programme.
        private val HD_NAME = Regex("(?i)(uhd|fhd|hd|4k)")
        private val MARKS = Regex("\\p{M}+")
        private val WORD_RE = Regex("\\b(" + SPORT_WORDS.joinToString("|") { Regex.escape(it) } + ")")

        private fun fold(s: String): String =
            Normalizer.normalize(s, Normalizer.Form.NFD).replace(MARKS, "").lowercase()

        fun isSport(p: EpgProgrammeEntity): Boolean {
            val cats = p.categories?.let(::fold).orEmpty()
            if (cats.isNotEmpty() && WORD_RE.containsMatchIn(cats)) return true
            return WORD_RE.containsMatchIn(fold(p.title))
        }

        private val LIVE_PREFIX = Regex("""^\s*[\(\[]?\s*(EN\s+)?DIRECTO\s*[\)\]]?\s*[:\-·|]?\s*""", RegexOption.IGNORE_CASE)

        /** glcn: the title without its leading "DIRECTO" — the card already says so with its badge. */
        fun displayTitle(title: String): String = title.replace(LIVE_PREFIX, "").ifBlank { title }

        fun isLive(p: EpgProgrammeEntity): Boolean {
            val t = fold(p.title)
            return t.startsWith("directo") || t.startsWith("(en directo)") || t.contains(" en directo") || t.startsWith("live")
        }
    }
}
