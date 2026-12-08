package tv.own.owntv.core.epg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * glcn: a logo the user chose for one channel (Settings › Customize › a channel › Logo), over the playlist's and the
 * guide's. Kept by the channel's stable key ([CustomizeKeys.channel]: its playlist and its id there), so it lasts
 * through every sync; read wherever the app shows a channel's logo ([displayLogoUrl]).
 */
object ChannelLogoOverrides {
    private const val PREFS = "glcn_channel_logos"

    private val _version = MutableStateFlow(0)
    /** Bumps on every change, for screens that show a channel's logo to draw it again. */
    val version: StateFlow<Int> = _version

    @Volatile private var logos: Map<String, String>? = null

    private fun prefs() = runCatching {
        org.koin.core.context.GlobalContext.get().get<android.content.Context>()
            .getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
    }.getOrNull()

    private fun all(): Map<String, String> = logos ?: (prefs()?.all.orEmpty()
        .mapNotNull { (k, v) -> (v as? String)?.takeIf { it.isNotBlank() }?.let { k to it } }.toMap()).also { logos = it }

    /** The logo chosen for [channel], or null to show its own. */
    fun of(channel: ChannelEntity): String? = all().takeIf { it.isNotEmpty() }?.get(CustomizeKeys.channel(channel))

    /** Chooses [url] as [channel]'s logo; null or blank gives it back its own. */
    fun set(channel: ChannelEntity, url: String?) {
        val key = CustomizeKeys.channel(channel)
        val next = all().toMutableMap()
        if (url.isNullOrBlank()) next.remove(key) else next[key] = url.trim()
        logos = next
        prefs()?.edit()?.apply { if (url.isNullOrBlank()) remove(key) else putString(key, url.trim()) }?.apply()
        _version.value = _version.value + 1
    }
}
