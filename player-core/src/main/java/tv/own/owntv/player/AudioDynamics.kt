package tv.own.owntv.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Night mode, volume levelling and the dialogue lift on 16-bit PCM, for ExoPlayer. mpv gets the same through
 * FFmpeg filters — [mpvFilter] — which OwnTV's own libmpv build (tv.own.owntv:libmpv) compiles in; the
 * earlier jdtech build had none, and an `af=lavfi=[…]` there played silence.
 *
 * - **Levelling** is a slow automatic gain: the loudness of the last few seconds is brought towards one
 *   target, at most ±[LEVEL_MAX_DB], so a quiet channel and a loud one end up alike. Silence holds the
 *   gain where it is instead of turning the noise floor up.
 * - **Night mode** is a compressor with make-up gain: passages above [NIGHT_THRESHOLD_DB] are squeezed
 *   3:1, and everything is lifted so dialogue stays audible at a low volume.
 * - **The dialogue lift** is three peaking curves — the voice band up, the boom down — run before the other
 *   two, so what they measure is the sound as it will be heard.
 *
 * Gains move once per [BLOCK_FRAMES] frames and are ramped across the block, so there are no clicks,
 * and the cost is a few multiplications per sample (one `pow` per block) — cheap on an A53. The output is
 * clamped, never wrapped. Both switches are read live, so turning one on or off needs no player rebuild.
 */
class AudioDynamics(private val sampleRate: Int, private val channels: Int) {

    private var levelGain = 1f
    private var levelMeanSquare = -1.0 // < 0: nothing measured yet
    private var envelope = 0f
    private var compGain = 1f
    private var lastGain = 1f

    /**
     * glcn: the voice band forward and the boom back — the same three curves [mpvFilter] hands mpv, so the two
     * engines sound alike. Run in float over the block and written back under [CEILING], which is what mpv's
     * `alimiter` does for it: a +5 dB lift on a loud passage would otherwise clip on the way back to 16 bits.
     */
    private val speech = listOf(
        Peaking(sampleRate, 2600.0, 1.1, 5.0, channels),
        Peaking(sampleRate, 1200.0, 1.4, 2.0, channels),
        Peaking(sampleRate, 110.0, 1.0, -3.0, channels),
    )
    private var voiced = FloatArray(0)
    private var voicing = false

    private val blockSecs = BLOCK_FRAMES.toDouble() / sampleRate
    private val levelMeasure = coefficient(LEVEL_MEASURE_SECS)
    private val levelDown = coefficient(LEVEL_DOWN_SECS)
    private val levelUp = coefficient(LEVEL_UP_SECS)
    private val nightAttack = coefficient(NIGHT_ATTACK_SECS)
    private val nightRelease = coefficient(NIGHT_RELEASE_SECS)

    private fun coefficient(secs: Double): Float = exp(-blockSecs / secs).toFloat()

    /** Process interleaved [samples] in place, first [count] values. */
    fun process(samples: ShortArray, count: Int, night: Boolean, levelling: Boolean, dialogue: Boolean = false) {
        var i = 0
        val blockLen = BLOCK_FRAMES * channels
        // Only on the switch itself: clearing every buffer would be work for nothing a hundred times a second.
        if (dialogue != voicing) {
            speech.forEach { it.reset() }
            voicing = dialogue
        }
        while (i < count) {
            val end = minOf(i + blockLen, count)
            // The curves come first, as they do in mpv's chain: what levelling and the compressor then measure
            // is the sound as it will be heard, not the sound before the voice was lifted out of it.
            if (dialogue) voice(samples, i, end)
            var peak = 0f
            var sumSquares = 0.0
            for (j in i until end) {
                val v = samples[j] / FULL_SCALE
                val a = if (v < 0) -v else v
                if (a > peak) peak = a
                sumSquares += v * v
            }
            val target = gainFor(peak, sumSquares / (end - i), night, levelling)
            // Ramp from the previous block's gain to this one's, frame by frame — but never above what
            // keeps this block's peak under full scale, or a sudden loud onset would clip while ramping.
            val ceiling = if (peak > 0f) CEILING / peak else Float.MAX_VALUE
            val frames = (end - i) / channels
            val step = if (frames > 0) (target - lastGain) / frames else 0f
            var g = lastGain
            var j = i
            while (j < end) {
                g += step
                val gain = if (g > ceiling) ceiling else g
                for (c in 0 until channels) {
                    if (j + c >= end) break
                    val out = samples[j + c] * gain
                    samples[j + c] = when {
                        out > Short.MAX_VALUE -> Short.MAX_VALUE
                        out < Short.MIN_VALUE -> Short.MIN_VALUE
                        else -> out.toInt().toShort()
                    }
                }
                j += channels
            }
            lastGain = target
            i = end
        }
    }

    /** The three curves over one block, written back scaled so nothing clips on the way into 16 bits. */
    private fun voice(samples: ShortArray, from: Int, to: Int) {
        val len = to - from
        if (voiced.size < len) voiced = FloatArray(len)
        var peak = 0f
        var j = from
        while (j < to) {
            for (c in 0 until channels) {
                if (j + c >= to) break
                var v = samples[j + c].toFloat()
                for (f in speech) v = f.apply(v, c)
                voiced[j + c - from] = v
                val a = if (v < 0) -v else v
                if (a > peak) peak = a
            }
            j += channels
        }
        val limit = CEILING * FULL_SCALE
        val scale = if (peak > limit) limit / peak else 1f
        for (k in 0 until len) {
            val v = voiced[k] * scale
            samples[from + k] = when {
                v > Short.MAX_VALUE -> Short.MAX_VALUE
                v < Short.MIN_VALUE -> Short.MIN_VALUE
                else -> v.toInt().toShort()
            }
        }
    }

    private fun gainFor(peak: Float, meanSquare: Double, night: Boolean, levelling: Boolean): Float {
        if (levelling) {
            if (meanSquare > GATE_MEAN_SQUARE) {
                levelMeanSquare = if (levelMeanSquare < 0) meanSquare
                else levelMeasure * levelMeanSquare + (1 - levelMeasure) * meanSquare
                val want = (TARGET_RMS / sqrt(levelMeanSquare)).toFloat().coerceIn(LEVEL_MIN, LEVEL_MAX)
                val k = if (want < levelGain) levelDown else levelUp
                levelGain = k * levelGain + (1 - k) * want
            }
        } else {
            levelGain = 1f; levelMeanSquare = -1.0
        }
        val levelled = peak * levelGain
        if (night) {
            val k = if (levelled > envelope) nightAttack else nightRelease
            envelope = k * envelope + (1 - k) * levelled
            val over = envelope / NIGHT_THRESHOLD
            compGain = if (over > 1f) over.toDouble().pow(-(1.0 - 1.0 / NIGHT_RATIO)).toFloat() else 1f
        } else {
            envelope = 0f; compGain = 1f
        }
        var gain = levelGain * (if (night) compGain * NIGHT_MAKEUP else 1f)
        // Never push this block's peak past full scale: the clamp below would flatten it audibly.
        if (peak * gain > CEILING) gain = max(CEILING / peak, 0f)
        return gain
    }

    companion object {
        const val BLOCK_FRAMES = 32
        private const val FULL_SCALE = 32768f
        private const val CEILING = 0.98f

        const val LEVEL_MAX_DB = 12.0
        private val LEVEL_MAX = db(LEVEL_MAX_DB)
        private val LEVEL_MIN = db(-LEVEL_MAX_DB)
        /** −20 dBFS RMS: roughly where broadcast programme loudness sits. */
        private val TARGET_RMS = db(-20.0).toDouble()
        /** Below −55 dBFS RMS is silence or noise floor: the gain holds. */
        private val GATE_MEAN_SQUARE = db(-55.0).toDouble().pow(2)
        private const val LEVEL_MEASURE_SECS = 3.0
        private const val LEVEL_DOWN_SECS = 1.0
        private const val LEVEL_UP_SECS = 4.0

        const val NIGHT_THRESHOLD_DB = -30.0
        private val NIGHT_THRESHOLD = db(NIGHT_THRESHOLD_DB)
        private const val NIGHT_RATIO = 3f
        private val NIGHT_MAKEUP = db(8.0)
        private const val NIGHT_ATTACK_SECS = 0.005
        private const val NIGHT_RELEASE_SECS = 0.2

        private fun db(v: Double): Float = 10.0.pow(v / 20).toFloat()

        /** Settings → night mode / volume levelling, pushed in by [PlaybackStartup]; read on every buffer. */
        @Volatile var nightMode = false
        @Volatile var levelling = false
        /** glcn: the dialogue lift. It reached mpv from the first day and ExoPlayer not at all, so on a live
         *  channel — which plays on ExoPlayer — turning it on did nothing and said nothing. */
        @Volatile var dialogue = false

        /**
         * The same two effects for mpv, as its `af` value ("" = none). Levelling is `dynaudnorm` (towards
         * −20 dBFS RMS, at most +12 dB, a few seconds of smoothing); night mode is `acompressor` with this
         * class's threshold, ratio, attack, release and make-up; `alimiter` then keeps the result under
         * full scale, as [CEILING] does here. Order as in [process]: levelling first, then the compressor.
         */
        fun mpvFilter(night: Boolean, levelling: Boolean, dialogue: Boolean = false): String {
            if (!night && !levelling && !dialogue) return ""
            val chain = buildList {
                // glcn: clearer speech — the voice band a little forward, the boom a little back. Works on
                // any channel layout (an EQ per channel), so stereo and 5.1 alike.
                if (dialogue) {
                    add("equalizer=f=2600:t=q:w=1.1:g=5")
                    add("equalizer=f=1200:t=q:w=1.4:g=2")
                    add("equalizer=f=110:t=q:w=1.0:g=-3")
                }
                if (levelling) add("dynaudnorm=f=250:g=15:p=0.95:m=${fmt(LEVEL_MAX.toDouble())}:r=${fmt(TARGET_RMS)}")
                if (night) add(
                    "acompressor=threshold=${fmt(NIGHT_THRESHOLD.toDouble())}:ratio=${NIGHT_RATIO.toInt()}" +
                        ":attack=${(NIGHT_ATTACK_SECS * 1000).toInt()}:release=${(NIGHT_RELEASE_SECS * 1000).toInt()}" +
                        ":makeup=${fmt(NIGHT_MAKEUP.toDouble())}",
                )
                // level=0: alimiter's default scales its output back up by 1/limit, to full scale.
                add("alimiter=limit=$CEILING:level=0")
            }
            return "lavfi=[${chain.joinToString(",")}]"
        }

        private fun fmt(v: Double): String = String.format(java.util.Locale.ROOT, "%.4f", v)

        /** Whether ExoPlayer may bitstream: the passthrough setting, and neither switch on (a processor cannot
         *  touch an encoded stream, so either would silently do nothing). */
        fun passthroughAllowed(setting: Boolean, night: Boolean, levelling: Boolean, dialogue: Boolean = false): Boolean =
            setting && !night && !levelling && !dialogue
    }
}

/**
 * glcn: one peaking EQ, the RBJ cookbook biquad — the same curve FFmpeg's `equalizer=f=…:t=q:w=…:g=…` makes,
 * so what mpv is told and what ExoPlayer runs are the same filter. Its memory is per channel, because a
 * biquad carries two samples of history and sharing them across channels would smear them together.
 */
private class Peaking(sampleRate: Int, freq: Double, q: Double, gainDb: Double, channels: Int) {
    private val b0: Float
    private val b1: Float
    private val b2: Float
    private val a1: Float
    private val a2: Float
    private val x1 = FloatArray(channels)
    private val x2 = FloatArray(channels)
    private val y1 = FloatArray(channels)
    private val y2 = FloatArray(channels)

    init {
        val a = 10.0.pow(gainDb / 40)
        val w0 = 2 * Math.PI * freq / sampleRate
        val alpha = kotlin.math.sin(w0) / (2 * q)
        val cosW = kotlin.math.cos(w0)
        val a0 = 1 + alpha / a
        b0 = ((1 + alpha * a) / a0).toFloat()
        b1 = (-2 * cosW / a0).toFloat()
        b2 = ((1 - alpha * a) / a0).toFloat()
        a1 = (-2 * cosW / a0).toFloat()
        a2 = ((1 - alpha / a) / a0).toFloat()
    }

    fun apply(v: Float, c: Int): Float {
        val y = b0 * v + b1 * x1[c] + b2 * x2[c] - a1 * y1[c] - a2 * y2[c]
        x2[c] = x1[c]; x1[c] = v
        y2[c] = y1[c]; y1[c] = y
        return y
    }

    /** Switched off, the history goes: stale samples would ring on the first block after it comes back. */
    fun reset() {
        x1.fill(0f); x2.fill(0f); y1.fill(0f); y2.fill(0f)
    }
}

/** [AudioDynamics] as a Media3 processor. Active on 16-bit PCM only (what the sink converts to); an
 *  encoded (passthrough) stream never reaches a processor, which is why [OwnTVRenderersFactory] stops
 *  passthrough while any of the three switches is on. */
@UnstableApi
class AudioDynamicsProcessor : BaseAudioProcessor() {
    private var dynamics: AudioDynamics? = null
    private var scratch = ShortArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        dynamics = AudioDynamics(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
    }

    override fun onReset() {
        dynamics = null
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes == 0) return
        val out = replaceOutputBuffer(bytes)
        val night = AudioDynamics.nightMode
        val level = AudioDynamics.levelling
        val voice = AudioDynamics.dialogue
        val d = dynamics
        if (d == null || (!night && !level && !voice)) {
            out.put(inputBuffer)
        } else {
            val count = bytes / 2
            if (scratch.size < count) scratch = ShortArray(count)
            inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(scratch, 0, count)
            inputBuffer.position(inputBuffer.position() + count * 2)
            d.process(scratch, count, night, level, voice)
            out.asShortBuffer().put(scratch, 0, count)
            out.position(count * 2)
        }
        out.flip()
    }
}
