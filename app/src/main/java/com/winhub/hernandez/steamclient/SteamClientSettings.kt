package com.winhub.hernandez.steamclient

import android.content.Context
import android.content.SharedPreferences

/** Player-facing options for the in-app Steam client screen (set from Deck Home). */
object SteamClientSettings {
    private const val PREFS = "steam_client_prefs"
    private const val KEY_RESOLUTION = "resolution"
    private const val KEY_OFFLINE = "offline_mode"

    const val DEFAULT_RESOLUTION = "1280x800"

    /** Boot sizes offered in Steam settings. Values are validated as WxH before use. */
    val RESOLUTIONS = listOf(
        "1280x800" to "1280 × 800",
        "1920x1200" to "1920 × 1200",
        "2560x1600" to "2560 × 1600",
        "1920x1080" to "1920 × 1080 (16:9)",
        "1024x640" to "1024 × 640",
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun resolution(context: Context): String {
        val v = prefs(context).getString(KEY_RESOLUTION, DEFAULT_RESOLUTION) ?: DEFAULT_RESOLUTION
        return if (VALID.matches(v)) v else DEFAULT_RESOLUTION
    }

    fun setResolution(context: Context, value: String) {
        val v = if (VALID.matches(value)) value else DEFAULT_RESOLUTION
        prefs(context).edit().putString(KEY_RESOLUTION, v).apply()
    }

    fun offline(context: Context): Boolean = prefs(context).getBoolean(KEY_OFFLINE, false)

    fun setOffline(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_OFFLINE, value).apply()
    }

    /** Width and height of [resolution], falling back to the default when malformed. */
    fun dimensions(context: Context): Pair<Int, Int> {
        val parts = resolution(context).split('x')
        val w = parts.getOrNull(0)?.toIntOrNull()?.takeIf { it in 320..7680 } ?: 1280
        val h = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in 240..4320 } ?: 800
        return w to h
    }

    private val VALID = Regex("^\\d{3,4}x\\d{3,4}$")
}
