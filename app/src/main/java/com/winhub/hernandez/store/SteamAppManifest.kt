package com.winhub.hernandez.store

import android.util.Log
import com.winhub.hernandez.core.VdfParser
import java.io.File

/** The summary of one `appmanifest_<appid>.acf` file. */
object SteamAppManifest {
    private const val TAG = "SteamAppManifest"
    private const val MAX_ACF_BYTES = 4L * 1024 * 1024

    /** What an `appmanifest_<appid>.acf` says about one install. */
    data class AcfInfo(
        val appId: Int,
        val name: String,
        /** The folder under `steamapps/common` (a plain name, never a path). */
        val installDir: String,
        val stateFlags: Long,
        val buildId: Long,
        val sizeOnDisk: Long,
        /** `betakey` of the install, "public" when it carries none. */
        val branch: String,
    ) {
        /** StateFlags bit 4 (fully installed) set and bit 2048 (being uninstalled) clear. */
        val isInstalled: Boolean get() = (stateFlags and 4L) != 0L && (stateFlags and 2048L) == 0L
    }

    /** The manifest's summary, or null when it is missing, unreadable or names no usable `installdir`. */
    fun readInfo(file: File): AcfInfo? {
        return try {
            if (!file.isFile || file.length() > MAX_ACF_BYTES) return null
            val app = VdfParser.parse(file.readText()).node("AppState") ?: return null
            val installDir = app.string("installdir")?.trim().orEmpty()
            if (!isSafeFolderName(installDir)) return null
            val branch = (app.node("UserConfig")?.string("betakey") ?: app.node("MountedConfig")?.string("betakey"))
                ?.trim().orEmpty().ifEmpty { "public" }
            AcfInfo(
                appId = app.string("appid")?.trim()?.toIntOrNull() ?: 0,
                name = app.string("name").orEmpty(),
                installDir = installDir,
                stateFlags = app.string("StateFlags")?.trim()?.toLongOrNull() ?: 0L,
                buildId = app.string("buildid")?.trim()?.toLongOrNull() ?: 0L,
                sizeOnDisk = app.string("SizeOnDisk")?.trim()?.toLongOrNull() ?: 0L,
                branch = branch,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "readInfo(${file.absolutePath}) failed: ${t.message}")
            null
        }
    }

    private fun isSafeFolderName(s: String): Boolean =
        s.isNotEmpty() && s != "." && s != ".." && '/' !in s && '\\' !in s && '\u0000' !in s
}
