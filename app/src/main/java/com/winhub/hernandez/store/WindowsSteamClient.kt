package com.winhub.hernandez.store

/** Identifiers for the Windows Steam client started from a shortcut (`steam.exe`). */
object WindowsSteamClient {
    /** storeSource of the shortcut that starts the Windows Steam client. */
    const val STORE_SOURCE = "windows_steam"

    /** True when [winPath] names `steam.exe` (any case, slashes or backslashes). */
    @JvmStatic
    fun isSteamExe(winPath: String?): Boolean {
        if (winPath.isNullOrBlank()) return false
        val name = winPath.trim().trim('"').replace('/', '\\').substringAfterLast('\\')
        return name.equals("steam.exe", ignoreCase = true)
    }
}
