package tv.own.owntv.player

import android.os.SystemClock

/**
 * glcn: whether the box's video decoder has just refused to work.
 *
 * MediaCodec can be left in a state it does not come out of. From then on every channel opens its sound and
 * shows no picture, whatever the source and whichever engine asks for it, because both ask the same decoder --
 * and the app said only "no picture within 30s of tuning", which reads as a problem with the channel. It is not:
 * nothing but restarting the box will clear it, and nothing the app does differently will help.
 *
 * Shared across the engines on purpose. ExoPlayer and mpv each find out in their own way, and whichever hears it
 * first saves the other from having to.
 */
object DecoderHealth {

    @Volatile
    private var refusedAt = 0L

    fun refused() {
        refusedAt = SystemClock.elapsedRealtime()
    }

    /** Recently enough that it explains the tune that has just failed. */
    val refusing: Boolean
        get() = refusedAt != 0L && SystemClock.elapsedRealtime() - refusedAt < REMEMBER_MS

    /** Cleared when a picture does arrive: whatever was stuck is not stuck any more. */
    fun playing() {
        refusedAt = 0L
    }

    private const val REMEMBER_MS = 60_000L
}
