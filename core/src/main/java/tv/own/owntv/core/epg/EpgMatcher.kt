package tv.own.owntv.core.epg

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Smart EPG matching: pairs a channel with a guide channel by *name* when the provider's
 * tvg-id is missing or doesn't line up with the EPG feed's ids.
 *
 * Two pure pieces, both easy to unit-test:
 *  - [normalizeForEpg] strips the cosmetic noise IPTV names carry (quality tags, country brackets,
 *    separators) so "DE| FUSS-TV 3 ᴴᴰ" and "fusstv3.de" reduce to comparable tokens.
 *  - [jaroWinkler] scores two normalized strings 0..1; [bestEpgMatch] picks the top candidate.
 *
 * Nothing here touches the DB or DataStore — callers feed in candidates and persist the winner into
 * the existing `CustomizationStore.epgMatches`, so no new table/migration is needed.
 */
object EpgMatcher {

    /** Score at/above which a match is trustworthy enough to apply automatically. */
    const val AUTO_THRESHOLD = 0.92

    /** Score at/above which a match is worth showing for human review (below = ignored). */
    const val REVIEW_THRESHOLD = 0.74

    /** Loose score at/above which a picker entry counts as "related" and floats to the top —
     *  it only affects ordering (never applies a match), so it can be far below [REVIEW_THRESHOLD]. */
    const val PICKER_SUGGEST_THRESHOLD = 0.55

    // Cosmetic tokens that say nothing about *which* channel this is.
    private val NOISE = setOf(
        "hd", "fhd", "uhd", "sd", "4k", "8k", "hq", "lq",
        "hevc", "h265", "h264", "fps", "raw", "vip", "backup", "feed", "alt",
        "1080p", "1080", "720p", "720", "480p", "540p", "2160p", "fullhd",
        "multi", "multisub", "latino",
    )

    // Country/region codes IPTV names tag on as a leading/trailing group prefix ("DE| …", "… UK"),
    // plus the spelled-out country names EPG feeds use ("MTV France" ↔ "FR| MTV").
    // Only stripped at the ends (never mid-name), so a real word in the middle is never lost.
    private val COUNTRY = setOf(
        "us", "uk", "ca", "au", "nz", "ie", "za", "in", "pk",
        "de", "at", "ch", "fr", "es", "pt", "it", "nl", "be", "lu",
        "pl", "cz", "sk", "hu", "ro", "bg", "gr", "tr", "ru", "ua",
        "se", "no", "dk", "fi", "is", "ee", "lv", "lt", "hr", "rs", "si",
        "br", "mx", "ar", "cl", "co", "pe", "ve", "ae", "sa", "qa", "eg",
        "usa", "america", "canada", "australia", "ireland", "england", "scotland", "wales",
        "france", "germany", "deutschland", "austria", "switzerland", "spain", "espana", "españa",
        "italy", "italia", "portugal", "netherlands", "holland", "belgium",
        "poland", "polska", "czech", "czechia", "slovakia", "hungary", "romania", "bulgaria",
        "greece", "turkey", "turkiye", "russia", "ukraine",
        "sweden", "norway", "denmark", "finland", "iceland", "croatia", "serbia", "slovenia",
        "brazil", "brasil", "mexico", "argentina", "chile", "colombia", "peru", "venezuela",
        "egypt", "arabia", "arabic",
    )

    // Spelled-out channel numbers normalize to digits so "BBC One" and "BBC 1" compare equal.
    private val NUMBER_WORDS = mapOf(
        "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5",
        "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10",
    )

    private val BRACKETS = Regex("[\\[(\\{][^\\])}]*[\\])}]")
    private val SEPARATORS = Regex("[._\\-:|/+]")
    // Letters and digits of ANY script, not just ASCII: an a-z0-9 class erases Cyrillic, Greek and
    // CJK names entirely, and bestEpgMatch bails out on the resulting empty target — so channels in
    // those scripts could never match a guide entry.
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N} ]")
    private val SPACES = Regex("\\s+")
    private val BITRATE = Regex("\\d+(mb|mbps|kbps|k)")
    private val TIER_PREFIX = Regex("^\\s*\\p{L}{2,3}\\s*[-:]\\s*\\d(?!\\d)\\s*[-:]?\\s*\\p{L}")

    /**
     * Reduce a raw channel/EPG name to a comparable token string: lowercase, bracketed tags removed,
     * separators flattened to spaces, cosmetic/quality words dropped, non-alphanumerics stripped.
     * e.g. "DE| FUSS-TV 3 [HD]" -> "fuss 3", "FussTV3.de" -> "fusstv3 de" ... then noise filtered.
     */
    /**
     * Memo for [normalizeForEpg]. Normalising is four regex passes plus a token walk, and the picker
     * re-normalises the *same* channel names on every keystroke — measured at 1.9 s to rank 3,958 rows,
     * of which the normalisation is the bulk. The candidate set repeats heavily across
     * keystrokes, so a bounded cache removes almost all of the repeat cost.
     *
     * Bounded and LRU because the auto-matcher runs this over whole catalogues during sync; an unbounded
     * map would quietly hold every channel name in the app.
     */
    private const val NORMALIZE_CACHE_MAX = 4_096
    private val normalizeCache = object : LinkedHashMap<String, String>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > NORMALIZE_CACHE_MAX
    }

    fun normalizeForEpg(raw: String): String {
        synchronized(normalizeCache) { normalizeCache[raw] }?.let { return it }
        val computed = normalizeUncached(raw)
        synchronized(normalizeCache) { normalizeCache[raw] = computed }
        return computed
    }

    private fun normalizeUncached(raw: String): String {
        // NFKC first, so decorative compatibility spellings fold to plain letters: "ᴴᴰ" becomes "HD"
        // and is dropped as NOISE below, and halfwidth katakana returns to its normal form.
        // Compose (NFKC), not decompose (NFKD): decomposing would leave combining marks that
        // NON_ALNUM turns into spaces, splitting "Чайка" into two tokens and degrading "ﾊﾟ" to "ハ".
        var s = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFKC).lowercase()
        val s0 = s
        s = s.replace(BRACKETS, " ")
        s = s.replace(SEPARATORS, " ")
        s = s.replace(NON_ALNUM, " ")
        // glcn: "HD 2MB", "1.5MB" — a provider's bitrate tag is no part of the name; "de" links words ("Liga de Campeones").
        val tokens = s.split(SPACES).filter { it.isNotBlank() && it !in NOISE && it != "de" && !BITRATE.matches(it) }
            .map { NUMBER_WORDS[it] ?: it }.toMutableList()
        // Drop a country/region tag at either end — but only if a wordy token remains, so channels
        // that ARE a country plus a number ("France 24", "France 2") keep their name.
        fun canDropCountryAt(index: Int) = tokens.size > 1 && tokens[index] in COUNTRY &&
            tokens.filterIndexed { i, _ -> i != index }.any { t -> t.any { it.isLetter() } }
        if (canDropCountryAt(0)) {
            tokens.removeAt(0)
            // glcn: "ES 4 La 1 UHD", "ES-3 La 1 SD" — a lone digit right after the country is the provider's
            // quality tier, not part of the name. Dropped only when the name still carries its own number
            // ("la 1"), so "FR 3 Bretagne" or "ES 4" are left alone.
            if (tokens.size >= 3 && tokens[0].length == 1 && tokens[0][0].isDigit() &&
                tokens.drop(1).any { t -> t.any { it.isDigit() } }
            ) tokens.removeAt(0)
            // "ES-5: FDF HD", "ES-5: Antena 3 Internacional SD" — the same tier written with a dash or colon.
            else if (tokens.size >= 2 && tokens[0].length == 1 && tokens[0][0].isDigit() && TIER_PREFIX.containsMatchIn(s0) &&
                tokens.drop(1).any { t -> t.any { it.isLetter() } }
            ) tokens.removeAt(0)
        }
        if (tokens.isNotEmpty() && canDropCountryAt(tokens.size - 1)) tokens.removeAt(tokens.size - 1)
        return tokens.joinToString(" ").trim()
    }

    // ---- Combined similarity: Jaro-Winkler OR token overlap, guarded by channel numbers ----

    // \p{N}, not \d: NON_ALNUM keeps digits of every script, so the guard below has to see them too.
    // Java's \d is ASCII-only, which would let "قناة ٢" and "قناة ٣" look like the same channel.
    private val DIGIT_RUN = Regex("\\p{N}+")

    /** Different channel numbers ("MTV 2" vs "MTV 3") can never even reach review. */
    private const val DIGIT_MISMATCH_CAP = 0.60

    /** A number on only one side ("MTV" vs "MTV 2") stays below auto-apply — review at best. */
    private const val DIGIT_MISSING_CAP = 0.90

    /**
     * Similarity of two already-normalized names (0..1): the better of Jaro-Winkler (typos,
     * concatenated ids like "fusstv3") and token overlap (reordered words, "MTV France HD" vs
     * "France MTV"), then capped when the embedded channel numbers disagree — string similarity
     * alone happily matches "Sky Sports 2" to "Sky Sports 3", which is always wrong.
     */
    fun scoreNormalized(a: String, b: String): Double =
        scoreNormalized(a, b, digitRuns(a), digitRuns(b))

    /**
     * [scoreNormalized] with both digit-run lists supplied by the caller.
     *
     * A bulk scan compares one name against every candidate, so recomputing each side's digit runs
     * inside the loop re-runs the same regex millions of times over a catalogue — it dominated the
     * scan's allocation. Callers that already know the runs (see [Prepared]) pass them in.
     */
    internal fun scoreNormalized(a: String, b: String, da: List<String>, db: List<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        // glcn: "la1" and "la 1" are the same name written with and without the space.
        if (a.length > 2 && a.replace(" ", "") == b.replace(" ", "")) return 1.0
        var score = maxOf(jaroWinkler(a, b), tokenDice(a, b), containedTokens(a, b))
        if (da != db) {
            val cap = if (da.isNotEmpty() && db.isNotEmpty()) DIGIT_MISMATCH_CAP else DIGIT_MISSING_CAP
            score = minOf(score, cap)
        }
        return score
    }

    /**
     * glcn: one name holding all the words of the other ("M+ LaLiga 2" inside "M+ LaLiga 2 Extra") is the
     * same channel for the guide's purpose — at least two words, so a lone "sport" never swallows a name.
     * The digit guard in [scoreNormalized] still stops "LaLiga 2" matching "LaLiga 3".
     */
    private fun containedTokens(a: String, b: String): Double {
        val ta = a.split(' ').toSet()
        val tb = b.split(' ').toSet()
        val (small, big) = if (ta.size <= tb.size) ta to tb else tb to ta
        return if (small.size >= 2 && big.containsAll(small)) 0.93 else 0.0
    }

    /** Sørensen–Dice over the two token sets — order-insensitive word overlap. */
    private fun tokenDice(a: String, b: String): Double {
        val ta = a.split(' ').toSet()
        val tb = b.split(' ').toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val inter = ta.count { it in tb }
        return 2.0 * inter / (ta.size + tb.size)
    }

    /**
     * Sorted digit runs with leading zeros dropped, so "MTV 02" and "mtv2" both yield ["2"].
     * Digits are read by numeric value rather than by character, so a run written in another script
     * compares equal to its ASCII spelling — "MTV ٢" and "MTV 2" are the same channel.
     */
    private fun digitRuns(s: String): List<String> =
        DIGIT_RUN.findAll(s).map { run ->
            val digits = run.value
            // Fast path: almost every run is already ASCII, and this sits in the scoring loop —
            // two calls per candidate per channel, millions of times over a full catalogue.
            val canonical = if (digits.all { it in '0'..'9' }) digits else buildString(digits.length) {
                for (ch in digits) {
                    val value = Character.digit(ch, 10)
                    append(if (value >= 0) Character.forDigit(value, 10) else ch)
                }
            }
            canonical.trimStart('0').ifEmpty { "0" }
        }.toList().sorted()

    /**
     * Jaro–Winkler similarity (0..1) — tolerant of typos/transpositions and biased toward common
     * prefixes, which suits channel names well. Operates on already-normalized strings.
     */
    fun jaroWinkler(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0

        val jaro = jaro(a, b)
        // Winkler boost: up to 4 leading chars shared, factor 0.1.
        var prefix = 0
        val max = minOf(4, minOf(a.length, b.length))
        while (prefix < max && a[prefix] == b[prefix]) prefix++
        return jaro + prefix * 0.1 * (1 - jaro)
    }

    private fun jaro(a: String, b: String): Double {
        val matchDistance = maxOf(a.length, b.length) / 2 - 1
        val aMatches = BooleanArray(a.length)
        val bMatches = BooleanArray(b.length)
        var matches = 0
        for (i in a.indices) {
            val start = maxOf(0, i - matchDistance)
            val end = minOf(i + matchDistance + 1, b.length)
            for (j in start until end) {
                if (bMatches[j] || a[i] != b[j]) continue
                aMatches[i] = true
                bMatches[j] = true
                matches++
                break
            }
        }
        if (matches == 0) return 0.0

        var transpositions = 0
        var k = 0
        for (i in a.indices) {
            if (!aMatches[i]) continue
            while (!bMatches[k]) k++
            if (a[i] != b[k]) transpositions++
            k++
        }
        val m = matches.toDouble()
        return (m / a.length + m / b.length + (m - transpositions / 2.0) / m) / 3.0
    }

    /** A guide channel to match against — its stable id plus optional human display name. */
    data class Candidate(val epgChannelId: String, val displayName: String?)

    /**
     * A [Candidate] with its names pre-normalized, so a bulk scan normalizes each candidate once.
     * The digit runs are precomputed for the same reason — they are compared on every scoring call.
     */
    data class Prepared(
        val epgChannelId: String,
        val displayName: String?,
        val normName: String,
        val normId: String,
        internal val normNameDigits: List<String> = digitRuns(normName),
        internal val normIdDigits: List<String> = digitRuns(normId),
    )

    /** The chosen guide channel for a source channel, with the confidence that picked it. */
    data class Result(val epgChannelId: String, val displayName: String?, val score: Double)

    /** Pre-normalize a candidate list once before scanning many channels against it. */
    fun prepare(candidates: List<Candidate>): List<Prepared> = candidates.map {
        val normName = it.displayName?.let(::normalizeForEpg) ?: ""
        val normId = normalizeForEpg(it.epgChannelId)
        Prepared(it.epgChannelId, it.displayName, normName, normId, digitRuns(normName), digitRuns(normId))
    }

    /**
     * Best guide candidate for [channelName], or null if nothing clears [minScore]. Each candidate is
     * scored on its display name *and* its id (some feeds only have meaningful ids), best of the two.
     */
    fun bestEpgMatch(
        channelName: String,
        candidates: List<Candidate>,
        minScore: Double = REVIEW_THRESHOLD,
    ): Result? = bestEpgMatchPrepared(channelName, prepare(candidates), minScore)

    /**
     * glcn: an index over prepared candidates, so a channel is scored against the few that could plausibly win
     * rather than against every one of them.
     *
     * The scan was channels × candidates, every pair. On a 15,000-channel lineup against a full guide that is
     * hundreds of millions of scorings, and it showed: the guide took twenty seconds to settle at start-up and the
     * matcher was still among the busiest threads while the app was being squeezed for memory.
     *
     * Without a word in common the word overlap and the containment both score zero, so all a candidate has left
     * is how nearly it spells the channel. Candidates are therefore filed under each of their words, under the
     * first three letters of their name and id, and under each pair of adjacent letters: two names that score
     * [REVIEW_THRESHOLD] on spelling alone share most of their letters in nearly the same places, so they cannot
     * avoid sharing a pair ("telecinco"/"telecinko", "canal sur"/"kanal sud").
     *
     * Keys carried by a large share of the guide ("tv", "hd", "es") narrow nothing and are passed over while
     * gathering. If what is left is empty, or more than half the guide -- where the bookkeeping would cost more
     * than it saves -- the full list is scored, exactly as before.
     *
     * This is a bound, not a proof, and it was measured rather than assumed. Over several hundred thousand name
     * pairs scoring [AUTO_THRESHOLD] or more -- the only ones the app ever applies -- not one failed to share a
     * key, so the index cannot change a match that gets applied. Below that, among pairs clearing only
     * [REVIEW_THRESHOLD], a handful do slip through: all of them a name of four letters or fewer with most of
     * those letters mangled. The cost there is one weak suggestion missing from a review list the person reads
     * themselves, never a wrong match made behind their back.
     */
    class Index(internal val candidates: List<Prepared>) {
        private val byKey = HashMap<String, MutableList<Int>>(candidates.size * 8)
        private val crowded = HashSet<String>()
        private val enough = maxOf(1, candidates.size / 2)

        init {
            candidates.forEachIndexed { i, c ->
                keysOf(c.normName).forEach { k -> byKey.getOrPut(k) { ArrayList(4) }.add(i) }
                keysOf(c.normId).forEach { k -> byKey.getOrPut(k) { ArrayList(4) }.add(i) }
            }
            val crowd = maxOf(MIN_BUCKET, candidates.size / 8)
            byKey.forEach { (k, v) -> if (v.size > crowd) crowded += k }
        }

        /** The candidates worth scoring against [target], or the whole list when the index narrows nothing. */
        fun near(target: String): List<Prepared> {
            val keys = keysOf(target).filterNot { it in crowded }
            if (keys.isEmpty()) return candidates
            val seen = HashSet<Int>()
            for (k in keys) {
                byKey[k]?.let(seen::addAll)
                if (seen.size > enough) return candidates
            }
            if (seen.isEmpty()) return candidates
            // In the order they were prepared in: a tie is settled by whichever candidate comes first, so handing
            // them over in a hash's order would quietly pick a different winner than the full scan.
            return seen.sorted().map { candidates[it] }
        }

        private companion object {
            /** Below this a bucket narrows enough to be worth following, however large the guide. */
            const val MIN_BUCKET = 64
            const val PREFIX_LEN = 3

            /** Its words, the three letters it opens with, and every pair of adjacent letters. */
            fun keysOf(text: String): List<String> {
                if (text.isEmpty()) return emptyList()
                val out = ArrayList<String>(text.length + 4)
                text.split(' ').forEach { if (it.isNotEmpty()) out += it }
                if (text.length >= PREFIX_LEN) out += text.substring(0, PREFIX_LEN)
                // A pair is two letters and the space between words, which is why it is read off the whole name:
                // it is what two differently spelled names still have in common when no word matches. Each pair is
                // filed twice, once as written and once with its two letters in alphabetical order, so that two
                // letters swapped round ("dazn"/"dzan") -- which Jaro-Winkler barely notices and which leaves no
                // pair in common at all -- still meet on the sorted one.
                for (i in 0 until text.length - 1) {
                    val pair = text.substring(i, i + 2)
                    out += pair
                    out += if (pair[0] <= pair[1]) pair else String(charArrayOf(pair[1], pair[0]))
                }
                return out
            }
        }
    }

    /** [bestEpgMatchPrepared] against only the candidates [index] holds near [channelName]. */
    fun bestEpgMatchIndexed(channelName: String, index: Index, minScore: Double = REVIEW_THRESHOLD): Result? {
        val target = normalizeForEpg(channelName)
        if (target.isEmpty()) return null
        return bestEpgMatchPrepared(channelName, index.near(target), minScore)
    }

    /** [bestEpgMatch] over a pre-[prepare]d candidate list — the hot path for bulk auto-matching. */
    fun bestEpgMatchPrepared(
        channelName: String,
        candidates: List<Prepared>,
        minScore: Double = REVIEW_THRESHOLD,
    ): Result? {
        val target = normalizeForEpg(channelName)
        if (target.isEmpty()) return null
        val targetDigits = digitRuns(target)
        var best: Result? = null
        for (c in candidates) {
            val byName = scoreNormalized(target, c.normName, targetDigits, c.normNameDigits)
            val byId = scoreNormalized(target, c.normId, targetDigits, c.normIdDigits)
            val score = maxOf(byName, byId)
            if (score >= minScore && (best == null || score > best.score)) {
                best = Result(c.epgChannelId, c.displayName, score)
                if (score == 1.0) break // perfect match — can't beat it
            }
        }
        return best
    }

    /**
     * [bestEpgMatchPrepared] for a whole catalogue at once, scored across all cores.
     *
     * Auto-matching scans every unmatched channel against every guide candidate, so the work grows
     * as channels × candidates: a 1,786-channel lineup against a 1,907-channel guide is ~3.4M
     * scorings. On desktop-class hardware that is seconds; on a 2020 Android TV (armeabi-v7a) the
     * single-threaded loop ran for half an hour of CPU time without finishing, leaving the guide
     * empty behind its "channel ids don't match" banner the whole time.
     *
     * The rows are independent, so splitting them changes nothing but wall clock — the same
     * candidate wins for each name, and results come back in the caller's order. This mirrors
     * [rankForPickerParallel], which already exists for the same reason on the picker path.
     *
     * Returns one entry per name, `null` where nothing cleared [minScore]. Below
     * [PARALLEL_MIN_ITEMS] names the coroutine overhead outweighs the win, so it stays sequential.
     */
    suspend fun bestEpgMatchBulk(
        channelNames: List<String>,
        candidates: List<Prepared>,
        minScore: Double = REVIEW_THRESHOLD,
    ): List<Result?> {
        if (channelNames.isEmpty() || candidates.isEmpty()) return List(channelNames.size) { null }
        if (channelNames.size < PARALLEL_MIN_ITEMS) {
            return channelNames.map { bestEpgMatchPrepared(it, candidates, minScore) }
        }
        // Built once for the whole run: the cost of filing every candidate is paid back by the first few channels.
        val index = Index(candidates)
        val workers = kotlin.math.max(2, Runtime.getRuntime().availableProcessors())
        val chunkSize = (channelNames.size + workers - 1) / workers
        return coroutineScope {
            channelNames.chunked(chunkSize)
                .map { chunk ->
                    async(Dispatchers.Default) {
                        chunk.map { bestEpgMatchIndexed(it, index, minScore) }
                    }
                }
                .flatMap { it.await() }
        }
    }

    /**
     * Whether a picker search for [query] should list a candidate named [displayName] with id [id].
     *
     * This replaces a SQL `LIKE` on the raw text, which had two independent faults. SQLite's `LOWER()`
     * folds **ASCII only**, so a query typed in lowercase Cyrillic or Greek could never match an
     * uppercase display name — those channels were unreachable through the search box no matter what
     * was typed. And a raw substring cannot see through punctuation or spelled-out numbers, so `bbc1`
     * did not find "BBC One" even though the matcher scores that pair 1.0 and would auto-apply it.
     *
     * Both sides therefore go through [normalizeForEpg] — the same normalizer that decides matches, so
     * what the search finds and what the matcher believes can no longer disagree. The comparison is
     * tried twice: as normalized, which handles punctuation and word order ("sky sport" → "Sky-Sports
     * HD"), and with spaces removed, which is what lets `bbc1` reach "BBC One" (normalizing to
     * `bbc 1`, tightening to `bbc1`).
     *
     * A query that normalizes away to nothing — "HD", a lone bracket — falls back to a plain
     * lowercase substring, so it still filters instead of matching the entire guide.
     */
    fun matchesSearch(query: String, displayName: String?, id: String): Boolean {
        val raw = query.trim()
        if (raw.isEmpty()) return true
        if (normalizeForEpg(raw).isEmpty()) {
            val needle = raw.lowercase()
            return displayName?.lowercase()?.contains(needle) == true || id.lowercase().contains(needle)
        }
        return matchesNormalizedSearch(
            query = raw,
            normName = displayName?.let(::normalizeForEpg).orEmpty(),
            normId = normalizeForEpg(id),
        )
    }

    /**
     * [matchesSearch] against names that are **already normalized** — what the stored `normName` /
     * `normId` columns hold since database v41.
     *
     * Identical in behaviour; the only difference is that the candidate's normalization has already
     * happened. That matters because the picker filters a few thousand candidates on every keystroke,
     * and normalizing each one is an NFKC pass plus four regexes that always produce the same answer
     * for a feed that only changes when it is synced.
     *
     * A row that predates the columns arrives here with an empty string, which simply cannot match —
     * so callers must fall back to normalizing on the fly rather than passing a blank through.
     */
    fun matchesNormalizedSearch(query: String, normName: String, normId: String): Boolean {
        val target = normalizeForEpg(query.trim())
        if (target.isEmpty()) return true
        val tight = target.replace(" ", "")
        for (candidate in arrayOf(normName, normId)) {
            if (candidate.isEmpty()) continue
            if (candidate.contains(target)) return true
            if (candidate.replace(" ", "").contains(tight)) return true
        }
        return false
    }

    /**
     * Order picker entries for the manual "Match EPG" dialog: everything scoring at least
     * [PICKER_SUGGEST_THRESHOLD] against [channelName] floats to the top (best first), the rest keep
     * their incoming (alphabetical) order. Ranking only — nothing here applies a match.
     */
    fun <T> rankForPicker(
        channelName: String,
        items: List<T>,
        displayName: (T) -> String?,
        epgChannelId: (T) -> String,
    ): List<T> {
        val target = normalizeForEpg(channelName)
        if (target.isEmpty() || items.isEmpty()) return items
        return order(items, items.map { scoreOne(target, it, displayName, epgChannelId) })
    }

    /**
     * [rankForPicker], scored across all cores.
     *
     * Measured on a real TV: 3,958 candidates took 1.9 s to rank on one thread, which is
     * two seconds of nothing happening after a keystroke. The work is pure CPU over independent rows, so
     * splitting it is free of behaviour change — the scores, the threshold partition and the final order
     * are identical, only the wall clock differs.
     *
     * Below [PARALLEL_MIN_ITEMS] the coroutine overhead outweighs the win, so it stays sequential.
     */
    suspend fun <T> rankForPickerParallel(
        channelName: String,
        items: List<T>,
        displayName: (T) -> String?,
        epgChannelId: (T) -> String,
    ): List<T> {
        val target = normalizeForEpg(channelName)
        if (target.isEmpty() || items.isEmpty()) return items
        if (items.size < PARALLEL_MIN_ITEMS) return rankForPicker(channelName, items, displayName, epgChannelId)
        val workers = kotlin.math.max(2, Runtime.getRuntime().availableProcessors())
        val chunkSize = (items.size + workers - 1) / workers
        val scores = coroutineScope {
            val parts = ArrayList<Deferred<List<Double>>>()
            for (chunk in items.chunked(chunkSize)) {
                parts += async(Dispatchers.Default) {
                    chunk.map { item -> scoreOne(target, item, displayName, epgChannelId) }
                }
            }
            parts.flatMap { it.await() }
        }
        return order(items, scores)
    }

    private fun <T> scoreOne(
        target: String,
        item: T,
        displayName: (T) -> String?,
        epgChannelId: (T) -> String,
    ): Double {
        val byName = displayName(item)?.let { scoreNormalized(target, normalizeForEpg(it)) } ?: 0.0
        val byId = scoreNormalized(target, normalizeForEpg(epgChannelId(item)))
        return maxOf(byName, byId)
    }

    /** Suggested entries (best first), then everything else in its incoming order. */
    private fun <T> order(items: List<T>, scores: List<Double>): List<T> {
        val scored = items.zip(scores)
        val (suggested, rest) = scored.partition { it.second >= PICKER_SUGGEST_THRESHOLD }
        return suggested.sortedByDescending { it.second }.map { it.first } + rest.map { it.first }
    }

    private const val PARALLEL_MIN_ITEMS = 400
}
