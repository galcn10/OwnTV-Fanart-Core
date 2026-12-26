package tv.own.owntv.player

import android.content.Context

/**
 * glcn: standard-definition live channels (576 lines or fewer) get mpv's own picture chain instead of the direct
 * decoder-to-surface path: the copy path (hardware decode, frames drawn by the GPU), so mpv can deinterlace them to
 * 50 pictures a second, smooth the banding of a starved bitrate, and scale them with RAVU-Lite (a trained upscaler
 * that runs as a GPU shader) rather than the plain scaler.
 *
 * How much of it a box gets is a [level], set by what the box can afford and lowered for good the first time it
 * drops frames under it:
 *  - 3: as 2, and drawn at the TV's own 4K instead of 1080 — the upscaler's work reaches the screen whole.
 *  - 2: clean-up of MPEG noise (an edge-preserving GPU filter at the channel's size), RAVU-Lite, sharpening, debanding.
 *
 * Tried and dropped: FSRCNNX (a small neural upscaler) dropped frames on the SHIELD 2017 even at 25 pictures a second
 * and blew the noise of these streams up into a painted texture; and the CPU clean-up filters (hqdn3d, pp, deblock,
 * atadenoise) are not in this libmpv's FFmpeg.
 *  - 1: sharpening and debanding only (GPU, light).
 *  - 0: nothing — the direct path, as any other channel.
 *
 * A channel is known as SD by its name ("… SD") or because it was seen at that size before; what it was seen at is
 * remembered by channel name — a live URL carries tokens that change, a name does not. Nothing to switch on: it only
 * ever applies to pictures this small, where the GPU has room to spare.
 *
 * Films take the same chain, minus the deinterlacing, up to [MAX_FILM_HEIGHT] rather than [MAX_HEIGHT]: a 1080 film
 * on a 4K panel is still being stretched, and a film arrives at a steady rate where a channel's bitrate wanders. They
 * are known by the height on their technical sheet rather than by a name, which is surer; a film whose HDR is passing
 * through to the screen untouched never takes it, because that has to stay on the direct surface.
 */
object SdPicture {
    /** Height at or under which a picture is standard definition (PAL 576, NTSC 480). */
    const val MAX_HEIGHT = 576

    /**
     * Height at or under which a film takes the chain. Higher than [MAX_HEIGHT], which governs live: a
     * 1080 film on a 4K panel is still being stretched, and the upscaler earns its keep there. Live stays
     * where it was — a channel's bitrate wanders, and the chain costs more than it gives at that size.
     * Above this nothing is gained: a 4K picture is not being scaled up at all.
     */
    const val MAX_FILM_HEIGHT = 1080

    private const val PREFS = "glcn_sd_picture"
    private const val KEY = "channels"
    private const val KEEP = 400
    private const val SHADER_ASSET = "shaders/ravu-lite-r3.hook"
    private const val SHARPEN_ASSET = "shaders/owntv-sharpen.hook"
    private const val CLEAN_ASSET = "shaders/owntv-clean.hook"
    // glcn: v4 — until now a level was spent on any dropped frame, the decoder's included, so a box that
    // runs the chain well could be talked down to nothing by a few bad channels, for good. The counting is
    // fairer now (output drops only, and twice before a level goes), so every box starts afresh.
    private const val KEY_CAP = "level_cap_v4"


    private val names = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    @Volatile private var app: Context? = null
    @Volatile private var shaderFile: String? = null
    @Volatile private var sharpenFile: String? = null
    @Volatile private var cleanFile: String? = null
    @Volatile private var deviceMax = 0
    @Volatile private var cap = 3

    private val SD_WORD = Regex("""(^|[^A-Za-z0-9])SD([^A-Za-z0-9]|$)""")

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.getStringSet(KEY, emptySet())?.let { names.addAll(it) }
            cap = prefs.getInt(KEY_CAP, 3)
        }
        deviceMax = runCatching { deviceLevel(context.applicationContext) }.getOrDefault(0)
        LiveDiagnosticsLog.event("SD picture: box allows level $deviceMax, cap $cap")
    }

    /** What the box can afford: nothing on a low-memory box, the light GPU part on a modest one, all of it otherwise. */
    private fun deviceLevel(ctx: Context): Int {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return 0
        if (am.isLowRamDevice) return 0
        val mem = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem
        val cores = Runtime.getRuntime().availableProcessors()
        return when {
            mem < 1536L * 1024L * 1024L -> 0
            mem < 2560L * 1024L * 1024L || cores < 4 -> 1
            else -> 3
        }
    }

    /** How much of the chain this box gets now (0 = none). */
    fun level(): Int = minOf(deviceMax, cap)

    /** Frames were dropped under the chain: one level less, for good on this box. False when already at 0. */
    fun stepDown(drops: Long): Boolean {
        val now = level()
        if (now <= 0) return false
        cap = now - 1
        LiveDiagnosticsLog.event("SD picture: $drops frames dropped at level $now — level $cap from now on")
        runCatching { app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(KEY_CAP, cap)?.apply() }
        return true
    }

    /**
     * The size to draw at when the TV shows more than the app's 1080 window: its 4K mode while it is in it, on a
     * television at level 3; null otherwise (the surface follows its box).
     */
    fun outputSize(): android.util.Size? {
        if (level() < 3) return null
        val ctx = app ?: return null
        return runCatching {
            val ui = ctx.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
            if (ui?.currentModeType != android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) return null
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
            val mode = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.mode ?: return null
            val w = maxOf(mode.physicalWidth, mode.physicalHeight)
            val h = minOf(mode.physicalWidth, mode.physicalHeight)
            if (w >= 3840) android.util.Size(w, h) else null
        }.getOrNull()
    }

    /** The shaders for [level], in mpv's path-list form: clean-up, then the upscaler, then sharpening on what it made. */
    fun shaders(level: Int = level()): String = buildList {
        if (level >= 2) (cleanFile ?: asset(CLEAN_ASSET)?.also { cleanFile = it })?.let(::add)
        if (level >= 2) shaderPath()?.let(::add)
        if (level >= 1) sharpenPath()?.let(::add)
    }.joinToString(":")

    private fun key(name: String?) = name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** The channel's name says SD ("DAZN Baloncesto SD (ES)"); "HD"/"FHD"/"UHD" never match. */
    fun nameSaysSd(name: String?): Boolean = name != null && SD_WORD.containsMatchIn(name)

    fun isKnown(name: String?): Boolean = key(name)?.let { it in names } == true

    /** Whether this channel gets the SD picture chain. */
    fun applies(name: String?): Boolean = nameSaysSd(name) || isKnown(name)

    /** A live channel was seen at [height]: remember it when it is SD, forget it when it is not any more. */
    fun seen(name: String?, height: Int) {
        val k = key(name) ?: return
        val changed = if (height in 1..MAX_HEIGHT) names.add(k) else if (height > MAX_HEIGHT) names.remove(k) else false
        if (!changed) return
        val lines = height
        LiveDiagnosticsLog.event(if (height <= MAX_HEIGHT) "SD picture: learned '$name' ($lines lines)" else "SD picture: '$name' is HD now ($lines lines)")
        synchronized(names) { while (names.size > KEEP) names.remove(names.first()) }
        val copy = synchronized(names) { names.toSet() }
        runCatching { app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putStringSet(KEY, copy)?.apply() }
    }

    /** The upscaler shader as a file mpv can read (copied out of the APK once); null if that failed. */
    fun shaderPath(): String? = shaderFile ?: asset(SHADER_ASSET)?.also { shaderFile = it }

    private fun sharpenPath(): String? = sharpenFile ?: asset(SHARPEN_ASSET)?.also { sharpenFile = it }

    /** An asset copied to the app's files, rewritten when the APK's copy differs (a new version of the shader). */
    private fun asset(name: String): String? {
        val ctx = app ?: return null
        return runCatching {
            val out = java.io.File(ctx.filesDir, name)
            val bytes = ctx.assets.open(name).use { it.readBytes() }
            if (!out.exists() || out.length() != bytes.size.toLong()) {
                out.parentFile?.mkdirs()
                out.writeBytes(bytes)
            }
            out.absolutePath
        }.getOrNull()
    }
}
