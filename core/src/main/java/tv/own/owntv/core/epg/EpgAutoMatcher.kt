package tv.own.owntv.core.epg

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.CorePerf
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.matchName

/** A guide channel proposed for a channel the matcher was not confident enough to link on its own. */
data class AutoMatchSuggestion(
    val channel: ChannelEntity,
    val epgChannelId: String,
    val displayName: String?,
    val score: Double,
    /** False when the winning guide channel has no programmes stored — never auto-applied. */
    val hasProgrammes: Boolean,
)

/** What one auto-match run decided. Presentation is the app's; the decisions are not. */
data class AutoMatchOutcome(
    /** Confident hits, already checked to have programmes: item key → guide channel id. */
    val applied: List<Pair<String, String>>,
    /** Everything the user is asked about, best first. */
    val review: List<AutoMatchSuggestion>,
    /** False when there is no guide data at all — a different message from "nothing matched". */
    val hadCandidates: Boolean,
    /** A confident hit was held back because its guide channel carries no programmes. */
    val withheldForNoProgrammes: Int,
)

/**
 * Matching channels to guide channels by name, in one place.
 *
 * This existed three times — the television's bulk run, the television's single-channel run, and the
 * phone's bulk run — and the three had already drifted apart on which candidates they considered.
 * Presentation stays in each app; the decisions do not.
 *
 * Two of those decisions changed here, and both were previously dishonest:
 *
 * **"Needs a match" means no programmes, not an unknown id.** A channel whose `tvg-id` appears as an
 * empty `<channel>` entry in some feed was treated as already having a working guide, so it was
 * skipped on every run, for ever, while its guide row stayed blank.
 *
 * **A winner with no programmes is never applied silently.** A 0.95 name hit onto a guide channel
 * with nothing scheduled was counted as a success and reported as one, leaving the user with the same
 * empty row and a message saying it had been fixed. It now goes to review with its score, so the
 * choice is the user's.
 */
class EpgAutoMatcher(
    private val channelDao: ChannelDao,
    private val guideCandidates: GuideCandidates,
) {

    /** Where the last run stopped, so the next one carries on from there rather than over the same channels. */
    private var resumeAt = 0

    /**
     * Match every channel of [playlistIds] that has no working guide.
     *
     * Nothing is persisted here — the caller writes [AutoMatchOutcome.applied], because writing is
     * per-profile and the store is the app's to talk to.
     */
    suspend fun run(
        cust: SectionCustomizations,
        playlistIds: List<Long>,
        maxChannels: Int = MAX_CHANNELS,
        /**
         * glcn: for a match nobody asked for (the app's silent run). A channel whose playlist gives it a
         * `tvg-id` keeps it — the playlist's word is final, even while that guide channel is empty — and a
         * name match is applied only when it is near certain and carries the same numbers ("La 7" never
         * becomes "La 1"). Anything less waits for the user's own Auto-match, with its review.
         */
        strict: Boolean = false,
        /** glcn: channels of these categories (DB ids) are left out — the ones the user hid. A worldwide list cut
         *  down to one country otherwise had tens of thousands of hidden channels scored against the whole guide. */
        skipCategoryIds: Set<Long> = emptySet(),
    ): AutoMatchOutcome {
        val startedAt = SystemClock.elapsedRealtime()
        val candidates = guideCandidates.all()
        if (candidates.isEmpty()) {
            return AutoMatchOutcome(emptyList(), emptyList(), hadCandidates = false, withheldForNoProgrammes = 0)
        }
        // Only ids that actually have programmes count as "this channel already has a guide". An id
        // that exists but carries nothing is exactly the case that needs matching.
        val idsWithProgrammes = candidates.filter { it.hasProgrammes }
            .mapTo(HashSet()) { it.epgChannelId.trim().lowercase() }
        val hasProgrammesById = candidates.associate { it.epgChannelId to it.hasProgrammes }
        val channels = channelDao.allForSources(playlistIds, maxChannels)

        return withContext(Dispatchers.Default) {
            val prepared = prepareWithProgrammesFirst(candidates)
            // Narrow before scoring: the scan is channels × candidates, which is millions of
            // comparisons on a full lineup and minutes of spinner on TV silicon if it runs unfiltered.
            val waiting = channels.filter {
                it.categoryId !in skipCategoryIds && needsMatch(it, cust, idsWithProgrammes) && (!strict || it.epgChannelId.isNullOrBlank())
            }
            // glcn: as much as one run should take, and no more.
            //
            // The scan is channels x candidates even after the index narrows it, so what it costs is set by the
            // size of the lineup -- and a lineup can be enormous. On a 14,000-channel one, 10,672 channels still
            // wanted a guide and the run took 170 seconds, four cores busy the whole time, with every menu and
            // every list stuttering around it. Nothing was broken; there was simply too much of it.
            //
            // So a run takes the next slice and stops. What it leaves, the run after it picks up, from where this
            // one stopped: a lineup too big to finish in one go is matched over the next few starts instead of
            // holding the box down for three minutes on each of them. The channels anyone actually watches sit at
            // the top of their lists, so they are served first.
            val from = if (resumeAt >= waiting.size) 0 else resumeAt
            val unmatched = waiting.subList(from, minOf(from + MAX_PER_RUN, waiting.size))
            resumeAt = if (from + unmatched.size >= waiting.size) 0 else from + unmatched.size
            val best = EpgMatcher.bestEpgMatchBulk(unmatched.map { it.matchName }, prepared)

            val applied = mutableListOf<Pair<String, String>>()
            val review = mutableListOf<AutoMatchSuggestion>()
            var withheld = 0
            for ((channel, match) in unmatched.zip(best)) {
                if (match == null) continue
                val hasProgrammes = hasProgrammesById[match.epgChannelId] == true
                val confident = if (strict) {
                    match.score >= STRICT_THRESHOLD &&
                        digitsOf(channel.matchName) == digitsOf(match.displayName.orEmpty())
                } else {
                    match.score >= EpgMatcher.AUTO_THRESHOLD
                }
                if (strict && !confident) continue
                when {
                    confident && hasProgrammes -> applied.add(CustomizeKeys.channel(channel) to match.epgChannelId)
                    // Confident, but the guide channel is empty. Applying it would report a success
                    // the user cannot see, so it is offered instead.
                    confident -> {
                        withheld++
                        review.add(match.toSuggestion(channel, hasProgrammes = false))
                    }
                    else -> review.add(match.toSuggestion(channel, hasProgrammes))
                }
            }
            CorePerf.log {
                "epg_automatch candidates=${candidates.size} withProgrammes=${idsWithProgrammes.size} " +
                    "channels=${channels.size} unmatched=${unmatched.size} " +
                    "applied=${applied.size} review=${review.size} withheld=$withheld " +
                    "totalMs=${SystemClock.elapsedRealtime() - startedAt}"
            }
            // glcn: and in the exported report too, not only a maintainer's logcat. A guide that takes its time to
            // settle is the commonest complaint on a big lineup, and without the three numbers behind it -- how
            // many channels were scored, against how many guide channels, for how long -- there is nothing to tell
            // a slow scan from a slow download.
            tv.own.owntv.core.util.Perf.stamp(
                "guide-match ${unmatched.size}/${waiting.size}of${channels.size}ch x${candidates.size} " +
                    "took=${SystemClock.elapsedRealtime() - startedAt}ms",
            )
            AutoMatchOutcome(
                applied = applied,
                review = review.sortedByDescending { it.score },
                hadCandidates = true,
                withheldForNoProgrammes = withheld,
            )
        }
    }

    /**
     * The best guide channel for one channel, for the long-press "Auto-match".
     *
     * Always a suggestion, never applied — a single deliberate action deserves to be confirmed, and
     * [AutoMatchSuggestion.hasProgrammes] tells the caller whether to warn that the guide is empty.
     */
    suspend fun one(channel: ChannelEntity): AutoMatchSuggestion? {
        val candidates = guideCandidates.all()
        if (candidates.isEmpty()) return null
        val hasProgrammesById = candidates.associate { it.epgChannelId to it.hasProgrammes }
        return withContext(Dispatchers.Default) {
            val best = EpgMatcher.bestEpgMatchPrepared(channel.matchName, prepareWithProgrammesFirst(candidates))
            best?.toSuggestion(channel, hasProgrammesById[best.epgChannelId] == true)
        }
    }

    /** Whether there is a guide behind this channel today — matched, or via its own tvg-id. */
    private fun needsMatch(
        channel: ChannelEntity,
        cust: SectionCustomizations,
        idsWithProgrammes: Set<String>,
    ): Boolean {
        val key = CustomizeKeys.channel(channel)
        if (key in cust.hiddenItems) return false
        // Through the resolver, so a match that survived a re-added playlist is not matched again.
        if (cust.epgMatchResolver.epgIdFor(channel) != null) return false
        val tvg = channel.epgChannelId?.trim()?.lowercase()
        return tvg.isNullOrEmpty() || tvg !in idsWithProgrammes
    }

    /**
     * Candidates that carry programmes go first. The scorer keeps the first of equal scores, and feeds
     * often list one channel twice under the same name — once empty — so an empty entry seen first
     * won the tie, was then withheld for having no programmes, and the channel stayed unmatched.
     */
    private fun prepareWithProgrammesFirst(candidates: List<GuideCandidate>) = EpgMatcher.prepare(
        candidates.sortedByDescending { it.hasProgrammes }.map { EpgMatcher.Candidate(it.epgChannelId, it.displayName) },
    )

    private fun EpgMatcher.Result.toSuggestion(channel: ChannelEntity, hasProgrammes: Boolean) =
        AutoMatchSuggestion(
            channel = channel,
            epgChannelId = epgChannelId,
            displayName = displayName,
            score = score,
            hasProgrammes = hasProgrammes,
        )

    private companion object {
        /** Upper bound on channels scanned in one run. Matches what both apps already used. */
        const val MAX_CHANNELS = 20_000

        /**
         * How many channels one run scores. Around three thousand candidates -- a full guide -- this is a few
         * seconds on TV silicon, which a start-up can carry; the lineups that need more get it over the runs
         * that follow.
         */
        const val MAX_PER_RUN = 1_500

        /** glcn: how sure a match nobody asked for has to be. */
        const val STRICT_THRESHOLD = 0.97

        /** glcn: the numbers in a name, normalized ("La Séptima" → 7), in order. */
        fun digitsOf(name: String): List<String> =
            DIGITS.findAll(EpgMatcher.normalizeForEpg(name)).map { it.value.trimStart('0') }.toList()

        val DIGITS = Regex("\\d+")
    }
}
