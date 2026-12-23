package com.winhub.hernandez.steamclient

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONObject

/**
 * The device's network, battery, volume and brightness for Steam's page. Steam reads these from
 * Linux system services its small base does not have, so the page shows no network and empty
 * sliders; the Android side supplies them instead (glue.js: the "sys" state).
 */
class SteamDeviceState(private val activity: Activity, private val push: (JSONObject) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val conn = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var started = false
    private var brightness = -1f

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { changed() }
    }
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { changed() }
        override fun onLost(network: Network) { changed() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { changed() }
    }
    private val send = Runnable { try { push(state()) } catch (_: Exception) {} }
    private fun changed() { main.removeCallbacks(send); main.postDelayed(send, 300) }

    fun start() {
        if (started) return
        started = true
        try {
            val f = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            f.addAction("android.media.VOLUME_CHANGED_ACTION")
            activity.registerReceiver(receiver, f)
        } catch (_: Exception) {}
        try { conn.registerDefaultNetworkCallback(netCallback) } catch (_: Exception) {}
    }

    fun stop() {
        if (!started) return
        started = false
        main.removeCallbacks(send)
        try { activity.unregisterReceiver(receiver) } catch (_: Exception) {}
        try { conn.unregisterNetworkCallback(netCallback) } catch (_: Exception) {}
    }

    fun state(): JSONObject {
        val o = JSONObject()
        try {
            val caps = conn.activeNetwork?.let { conn.getNetworkCapabilities(it) }
            val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            o.put("net", when { caps == null -> 0; wifi -> 2; else -> 1 })
            if (wifi) {
                val dbm = if (android.os.Build.VERSION.SDK_INT >= 29) caps!!.signalStrength else Int.MIN_VALUE
                o.put("strength", when { dbm == Int.MIN_VALUE -> 3; dbm >= -55 -> 4; dbm >= -67 -> 3; dbm >= -78 -> 2; else -> 1 })
            }
        } catch (_: Exception) { o.put("net", 1) }
        try {
            val b = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (b != null) {
                val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                if (level >= 0 && scale > 0) o.put("battery", level.toDouble() / scale)
                o.put("plugged", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
                o.put("full", status == BatteryManager.BATTERY_STATUS_FULL)
            }
        } catch (_: Exception) {}
        try {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max > 0) o.put("volume", audio.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble() / max)
        } catch (_: Exception) {}
        try {
            val b = if (brightness >= 0f) brightness
                else (Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f).coerceIn(0f, 1f)
            o.put("brightness", b.toDouble())
        } catch (_: Exception) {}
        return o
    }

    fun setVolume(v: Double) {
        try {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(v.coerceIn(0.0, 1.0) * max).toInt(), 0)
        } catch (_: Exception) {}
    }

    /** Brightness of this screen only; the system setting is left alone. */
    fun setBrightness(v: Double) {
        brightness = v.toFloat().coerceIn(0.02f, 1f)
        try { val lp = activity.window.attributes; lp.screenBrightness = brightness; activity.window.attributes = lp } catch (_: Exception) {}
    }
}
