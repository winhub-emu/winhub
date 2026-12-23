package com.winhub.hernandez.store

import android.content.Context
import java.io.File

/** What the Steam client screen needs from the store to start a game the client itself installed. */
object SteamClientPlay {
    /**
     * The game's Windows executable under [dir], or null when the folder holds none. Ranked by name
     * score, then the exe nearest the game folder, then the bigger one. Worker thread only.
     */
    fun bestExe(ctx: Context, dir: File, gameName: String, appId: Int): File? {
        val found = ArrayList<File>()
        AmazonLaunchHelper.collectExe(dir, found)
        if (found.isEmpty()) return null
        val lower = gameName.lowercase()
        val root = dir.absolutePath.trimEnd('/')
        fun depth(f: File) = f.absolutePath.removePrefix(root).count { it == '/' }
        return found.sortedWith(
            compareByDescending<File> { AmazonLaunchHelper.scoreExe(it, lower) }
                .thenBy { depth(it) }
                .thenByDescending { it.length() },
        ).firstOrNull()
    }
}
