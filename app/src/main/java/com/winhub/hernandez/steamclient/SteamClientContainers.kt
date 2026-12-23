package com.winhub.hernandez.steamclient

import android.content.Context
import androidx.preference.PreferenceManager
import com.winhub.hernandez.container.Container
import com.winhub.hernandez.container.ContainerManager

/**
 * Which container a game installed from the Steam screen goes into. With more than one container the
 * screen asks at Install and remembers the answer per game; without an answer it is the container
 * with the lowest id (the disk's listing order is not stable).
 */
object SteamClientContainers {
    private const val PREF = "steam_client_container_"

    fun all(manager: ContainerManager): List<Container> = manager.containers.sortedBy { it.id }

    fun default(manager: ContainerManager): Container? = manager.containers.minByOrNull { it.id }

    fun remember(ctx: Context, appId: String, containerId: Int) {
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().putInt(PREF + appId, containerId).apply()
    }

    fun pickedId(ctx: Context, appId: String): Int =
        PreferenceManager.getDefaultSharedPreferences(ctx).getInt(PREF + appId, -1)

    /** The container picked for [appId] at Install while it still exists, else [default]. */
    fun forGame(ctx: Context, manager: ContainerManager, appId: String): Container? {
        val id = pickedId(ctx, appId)
        return manager.containers.firstOrNull { it.id == id } ?: default(manager)
    }

    fun nameOf(c: Container): String = c.name?.takeIf { it.isNotBlank() } ?: "Container-${c.id}"
}
