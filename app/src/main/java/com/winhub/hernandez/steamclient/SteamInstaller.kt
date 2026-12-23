package com.winhub.hernandez.steamclient

import android.content.Context
import android.system.Os
import com.winhub.hernandez.contents.Downloader
import com.winhub.hernandez.linux.LinuxRuntimeInstaller
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.apache.commons.compress.archivers.zip.ZipFile

/**
 * Fetches Valve's Linux arm64 Steam client from Valve's own update servers, for [SteamRuntime].
 *
 * Only the parts the in-app Steam screen opens are fetched (measured on a device with a file-access
 * log through sign-in, home, library, store and settings): the client programs, its interface
 * files, codecs and resources. Steam's own browser, its Linux runtimes and the Windows, Android
 * and SDK parts are never opened in this mode and are left out, which is most of the download.
 * Steam is told not to update itself (Valve's steam.cfg switch), or it would fetch all of those
 * again; this class does the updating instead.
 *
 * The build is fixed: a list ("pin") names the exact packages of one build this screen was tested
 * with, and only those are fetched, whatever Valve's newest build is. The list comes from our
 * catalog (looked up at most once a day) so a newer tested build reaches installed apps without an
 * app update; a copy in the app covers a first install when the catalog cannot be reached. A list
 * entry applies to the apps whose screen code ([GLUE_LEVEL]) it was tested with. When a newly
 * installed build does not bring the screen up twice in a row, the build before it is put back and
 * the new one is skipped.
 *
 * Nothing from Valve is stored anywhere but the user's device, and no file of theirs is changed.
 */
object SteamInstaller {
    /** Valve's update hosts, in the order the client itself prefers them. */
    private val HOSTS = listOf("https://client-update.fastly.steamstatic.com/", "https://client-update.akamai.steamstatic.com/", "https://client-update.steamstatic.com/")
    private const val PIN_URL = "https://raw.githubusercontent.com/The412Banner/winlator-contents/main/steam-client.json"
    private const val PIN_ASSET = "steamclient/pin.json"
    /** Raised when the screen code changes in a way an older tested build of Steam would not work with. */
    private const val GLUE_LEVEL = 1
    private const val STAMP = "package/winhub-installed"
    private const val CHECK_EVERY_MS = 24L * 3600 * 1000
    private const val FAILED_STARTS_BEFORE_GOING_BACK = 2

    private class Part(val name: String, val file: String, val sha: String, val vz: String?, val shaVz: String?, val size: Long) {
        fun json(): JSONObject = JSONObject().put("name", name).put("file", file).put("sha2", sha).put("zipvz", vz ?: "").put("sha2vz", shaVz ?: "").put("size", size)
    }
    private class Pin(val version: String, val parts: List<Part>)

    fun steamRoot(guestRoot: File) = File(guestRoot, "root/.local/share/Steam")

    fun isInstalled(guestRoot: File): Boolean {
        val root = steamRoot(guestRoot)
        return File(root, "steamrtarm64/steam").isFile && File(root, STAMP).isFile
    }

    private fun readStamp(guestRoot: File): JSONObject =
        try { JSONObject(File(steamRoot(guestRoot), STAMP).readText()) } catch (e: Exception) { JSONObject() }

    /** The screen came up: the installed build works. */
    fun confirmStarted(guestRoot: File) {
        try {
            val stamp = readStamp(guestRoot)
            if (stamp.length() == 0 || (stamp.optBoolean("confirmed", false) && stamp.optInt("failed") == 0)) return
            File(steamRoot(guestRoot), STAMP).writeText(stamp.put("confirmed", true).put("failed", 0).toString())
        } catch (e: Exception) { }
    }

    /** Steam stopped or never showed its screen. Only counted for a build that has not worked yet. */
    fun noteFailedStart(guestRoot: File) {
        try {
            val stamp = readStamp(guestRoot)
            if (stamp.length() == 0 || stamp.optBoolean("confirmed", true)) return
            File(steamRoot(guestRoot), STAMP).writeText(stamp.put("failed", stamp.optInt("failed") + 1).toString())
        } catch (e: Exception) { }
    }

    /**
     * Installs the client, or moves an installed one to the build the list names. Blocking. Returns
     * null when Steam is ready to start, or what went wrong. With a client in place, an unreachable
     * list or a failed move is not an error: the installed build runs.
     */
    fun ensure(context: Context, guestRoot: File, status: (String) -> Unit): String? {
        val root = steamRoot(guestRoot)
        val stampFile = File(root, STAMP)
        val installed = isInstalled(guestRoot)
        var stamp = readStamp(guestRoot)
        val work = File(context.cacheDir, "steam-fetch")

        // A new build that did not bring the screen up: back to the one before, and skip the new one.
        val before = stamp.optJSONObject("previous")
        if (installed && before != null && !stamp.optBoolean("confirmed", true) && stamp.optInt("failed") >= FAILED_STARTS_BEFORE_GOING_BACK) {
            val old = pinOf(before)
            if (old != null) {
                val have = stamp.optJSONObject("packages") ?: JSONObject()
                val err = fetchAll(old.parts.filter { have.optString(it.name) != it.file }, root, work, "Going back to the last working Steam", status) { part ->
                    have.put(part.name, part.file); stampFile.writeText(stamp.put("packages", have).toString())
                }
                if (err == null) {
                    val bad = (stamp.optJSONArray("bad") ?: JSONArray()).put(stamp.optString("version"))
                    stamp = JSONObject().put("version", old.version).put("checked", System.currentTimeMillis()).put("packages", have)
                        .put("parts", before.optJSONArray("parts")).put("confirmed", true).put("failed", 0).put("bad", bad)
                    stampFile.writeText(stamp.toString())
                    writeSetup(guestRoot); return null
                }
            }
        }

        if (installed && System.currentTimeMillis() - stamp.optLong("checked") in 0 until CHECK_EVERY_MS) {
            writeSetup(guestRoot); return null
        }
        val listed = try { choose(fetchText(PIN_URL)) } catch (e: Exception) { null }
        if (listed == null && installed) { writeSetup(guestRoot); return null }
        val pin = listed ?: (try { choose(context.assets.open(PIN_ASSET).bufferedReader().use { it.readText() }) } catch (e: Exception) { null })
            ?: return "The list of Steam files could not be read."
        val bad = stamp.optJSONArray("bad")
        val skipped = installed && bad != null && (0 until bad.length()).any { bad.optString(it) == pin.version }
        val have = stamp.optJSONObject("packages") ?: JSONObject()
        val todo = if (skipped) emptyList() else pin.parts.filter { !installed || have.optString(it.name) != it.file }
        if (todo.isEmpty()) {
            if (installed) {
                if (!skipped && stamp.optJSONArray("parts") == null) stamp.put("version", pin.version).put("parts", JSONArray(pin.parts.map { it.json() }))
                stampFile.writeText(stamp.put("checked", System.currentTimeMillis()).toString())
            }
            writeSetup(guestRoot); return null
        }
        if (installed) {
            // What is in place now, kept so it can be put back.
            val now = stamp.optJSONArray("parts")
            if (now != null && stamp.optBoolean("confirmed", true)) stamp.put("previous", JSONObject().put("version", stamp.optString("version")).put("parts", now))
            stampFile.writeText(stamp.put("confirmed", false).put("failed", 0).toString())
        }
        root.mkdirs()
        var applied = 0
        val err = fetchAll(todo, root, work, if (installed) "Updating Steam" else "Getting Steam from Valve", status) { part ->
            // Stamped after each part, so a stopped install resumes where it was.
            applied++
            have.put(part.name, part.file)
            if (installed) stampFile.writeText(stamp.put("packages", have).toString())
        }
        // Nothing replaced yet: the build in place is whole and runs. Half replaced: it has to finish first.
        if (err != null) return if (installed && applied == 0) { writeSetup(guestRoot); null } else err
        File(root, "package").mkdirs()
        val done = JSONObject().put("version", pin.version).put("checked", System.currentTimeMillis()).put("packages", have)
            .put("parts", JSONArray(pin.parts.map { it.json() })).put("confirmed", !installed || stamp.optJSONObject("previous") == null).put("failed", 0)
        stamp.optJSONObject("previous")?.let { done.put("previous", it) }
        stamp.optJSONArray("bad")?.let { done.put("bad", it) }
        stampFile.writeText(done.toString())
        writeSetup(guestRoot)
        return null
    }

    private fun fetchAll(todo: List<Part>, root: File, work: File, label: String, status: (String) -> Unit, each: (Part) -> Unit): String? {
        val total = todo.sumOf { it.size }.coerceAtLeast(1)
        var done = 0L
        work.deleteRecursively(); work.mkdirs()
        try {
            for ((i, part) in todo.withIndex()) {
                val step = "$label (${i + 1}/${todo.size})"
                val zip = File(work, "part.zip")
                val got = fetchPart(part, work, zip) { f -> status("$step ${((done + f * part.size) * 100 / total).toInt()}%") }
                if (!got) return "A Steam download failed (${part.name}). Check the connection and try again."
                status("$step ${((done + part.size) * 100 / total).toInt()}%")
                unzip(zip, root)
                zip.delete()
                done += part.size
                each(part)
            }
        } catch (e: Exception) {
            return "Installing Steam failed: ${e.message}"
        } finally {
            work.deleteRecursively()
        }
        return null
    }

    /** The newest entry of the list that was tested with this app's screen code. */
    private fun choose(text: String): Pin? {
        val pins = JSONObject(text).optJSONArray("pins") ?: return null
        var best: JSONObject? = null
        for (i in 0 until pins.length()) {
            val p = pins.optJSONObject(i) ?: continue
            val level = p.optInt("glue", Int.MAX_VALUE)
            if (level <= GLUE_LEVEL && (best == null || level >= best.optInt("glue"))) best = p
        }
        return best?.let { pinOf(it) }
    }

    private fun pinOf(o: JSONObject): Pin? {
        val list = o.optJSONArray("parts") ?: return null
        val parts = ArrayList<Part>()
        for (i in 0 until list.length()) {
            val p = list.optJSONObject(i) ?: continue
            val name = p.optString("name"); val file = p.optString("file"); val sha = p.optString("sha2")
            if (name.isEmpty() || file.isEmpty() || sha.length != 64 || file.contains('/') || file.contains("..")) return null
            val vz = p.optString("zipvz").takeIf { it.isNotEmpty() && !it.contains('/') && p.optString("sha2vz").length == 64 }
            parts.add(Part(name, file, sha, vz, p.optString("sha2vz").takeIf { vz != null }, p.optLong("size")))
        }
        val version = o.optString("version")
        return if (version.isEmpty() || parts.none { it.name == "bins_linuxarm64_linuxarm64" }) null else Pin(version, parts)
    }

    /** What Valve's start script sets up around the client, and the switch that leaves updating to this class. */
    private fun writeSetup(guestRoot: File) {
        val root = steamRoot(guestRoot)
        File(root, "package").mkdirs()
        File(root, "package/beta").writeText("publicbeta\n")
        File(root, "steam.cfg").writeText("BootStrapperInhibitAll=enable\nBootStrapperForceSelfUpdate=disable\n")
        File(root, "steamrtarm64").walkTopDown().maxDepth(1).forEach { if (it.isFile) it.setExecutable(true, false) }
        val guest = "/root/.local/share/Steam"
        link("$guest/steamrtarm64", File(root, "steamrtarm32"))
        val dot = File(guestRoot, "root/.steam").apply { mkdirs() }
        link(guest, File(dot, "root")); link(guest, File(dot, "steam"))
        link("$guest/steamrtarm64", File(dot, "bin64")); link("$guest/steamrtarm64", File(dot, "binarm64"))
        link("$guest/linuxarm64", File(dot, "sdk64")); link("$guest/linuxarm64", File(dot, "sdkarm64"))
    }

    private fun link(target: String, at: File) {
        try {
            if (try { Os.readlink(at.path) == target } catch (e: Exception) { false }) return
            at.delete()
            Os.symlink(target, at.path)
        } catch (e: Exception) { }
    }

    /** Downloads one package as a plain zip at [zip]. */
    private fun fetchPart(part: Part, work: File, zip: File, progress: (Float) -> Unit): Boolean {
        for (host in HOSTS) {
            zip.delete()
            if (Downloader.downloadFile(host + part.file, zip, false) { f -> progress(if (f < 0) 0f else f) } &&
                part.sha.equals(LinuxRuntimeInstaller.sha256(zip), true)) return true
        }
        return false
    }

    private fun unzip(zip: File, root: File) {
        val base = root.canonicalPath + File.separator
        // Valve's zips do not begin with an entry header, which Android's own zip reader refuses.
        ZipFile(zip).use { z ->
            val buf = ByteArray(1 shl 16)
            val entries = z.entries
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                // Some of Valve's zips are written with Windows separators.
                val name = entry.name.replace('\\', '/')
                val out = File(root, name)
                if (!out.canonicalPath.startsWith(base)) continue
                if (entry.isDirectory || name.endsWith("/")) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                val tmp = File(out.path + ".bl-new")
                z.getInputStream(entry).use { input -> tmp.outputStream().use { o -> while (true) { val n = input.read(buf); if (n < 0) break; o.write(buf, 0, n) } } }
                if ((entry.unixMode and 73) != 0) tmp.setExecutable(true, false)
                if (!tmp.renameTo(out)) { out.delete(); tmp.renameTo(out) }
            }
        }
    }

    private fun fetchText(url: String): String {
        var last: Exception? = null
        for (round in 0 until 2) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000; c.readTimeout = 30000
                try {
                    if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
                    return c.inputStream.bufferedReader().use { it.readText() }
                } finally { c.disconnect() }
            } catch (e: Exception) { last = e }
        }
        throw last ?: java.io.IOException("no answer")
    }
}
