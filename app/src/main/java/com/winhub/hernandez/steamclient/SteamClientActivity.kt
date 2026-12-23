package com.winhub.hernandez.steamclient

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.winhub.hernandez.steamclient.Pb.s
import com.winhub.hernandez.steamclient.Pb.u
import com.winhub.hernandez.store.GoldbergComponent
import com.winhub.hernandez.store.GoldbergMode
import com.winhub.hernandez.store.GoldbergPatcher
import com.winhub.hernandez.store.SteamDatabase
import com.winhub.hernandez.store.SteamLiteComponent
import com.winhub.hernandez.store.SteamLoginActivity
import com.winhub.hernandez.store.SteamPrefs
import com.winhub.hernandez.store.SteamSessionManager
import com.winhub.hernandez.ui.screens.OutlinedAlertDialog
import com.winhub.hernandez.ui.screens.SteamPreflightDialog
import com.winhub.hernandez.ui.screens.launchShortcutNow
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileWriter

/**
 * Steam's own interface shown in Android WebViews.
 *
 * Valve's Linux Steam client runs unmodified in the Linux runtime with a small bridge library
 * loaded into it (native/steamclient/hook). Where Steam would talk to its browser process, the
 * bridge gives the messages to this screen instead. The first WebView is Steam's hidden shared
 * page; every window Steam's page opens becomes another WebView on top. Most of the protocol is
 * handled by assets/steamclient/glue.js inside the shared page; this class is the pipe, the file
 * server for Steam's local pages and the window manager.
 */
class SteamClientActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private lateinit var status: TextView
    private lateinit var link: SteamLink
    private lateinit var files: SteamFiles
    private var port = DEFAULT_PORT
    private var external = false
    private var linkUp = false
    @Volatile private var steam: Process? = null

    private var mainHandle = 0
    private var mainWeb: WebView? = null
    private var modeHeld = false
    private var gameStarted = false
    private val device by lazy { SteamDeviceState(this) { o -> if (glueReady) mainWeb?.evaluateJavascript("window.__bl&&__bl.sys($o)", null) } }
    @Volatile private var resolving = false
    private var leftForGame = false
    private var nextHandle = 1
    private var glueReady = false
    private var startJudged = false
    private var startedAt = 0L
    /** The setup steps on WinHub's loading screen, until Steam's page shows. */
    private var setupShowing = false
    private var setupStep = 0
    private var bubble: SteamBubble? = null
    private var methodsInBoot = 0
    private var scriptHandler: ScriptHandler? = null
    private var userAgentSuffix = "Valve Steam Client"
    private var scalePercent = 100
    private var logicalW = 1280
    private var logicalH = 800

    private val methods = ArrayList<Triple<Int, String, Int>>()
    private val held = ArrayList<Triple<Int, Int, ByteArray>>()
    private val popups = HashMap<Int, WebView>()
    private val popupState = HashMap<Int, JSONObject>()
    private val waitingViews = ArrayDeque<WebView>()
    private val waitingOpens = ArrayDeque<Int>()

    // Read on the WebView's own request thread (intercept) while Steam's messages change them on the main thread: the
    // route list is swapped whole, never changed in place, and the domain map is a concurrent one.
    @Volatile private var mapHost = ""
    @Volatile private var mapDefault = ""
    private class Route(val prefix: String, val path: String, val ext: String, val rewrite: Boolean)
    @Volatile private var routes: List<Route> = emptyList()
    private val domainMaps = java.util.concurrent.ConcurrentHashMap<String, String>()

    private var logFile: FileWriter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            text = "Starting Steam…"
        }
        // Below the middle: Steam's own start screen draws its logo in the middle.
        root.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            topMargin = (180 * resources.displayMetrics.density).toInt()
        })
        setContentView(root)
        touchControls.value = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
            .getBoolean("steam_client_touch_controls", true)
        attachMenu()
        attachLoadingScreen()
        try { (getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager).registerInputDeviceListener(padListener, null) } catch (_: Exception) {}
        device.start()

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            hideSetup()
            status.text = "Android System WebView on this device is too old for the Steam client."
            return
        }
        try {
            val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "WinHub")
            dir.mkdirs()
            logFile = FileWriter(File(dir, "steamclient.log"), false)
        } catch (_: Exception) {}
        WebView.setWebContentsDebuggingEnabled(true)
        CookieManager.getInstance().setAcceptCookie(true)

        port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
        // Development aid: with this marker file the screen only connects to a Steam that is already
        // running with the bridge somewhere else on the device, and asks the bridge for Steam's files.
        external = intent.getBooleanExtra(EXTRA_EXTERNAL, false) ||
            File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "WinHub/steamclient-external").exists()

        root.post {
            val w = root.width.coerceAtLeast(1); val h = root.height.coerceAtLeast(1)
            val (targetW, targetH) = SteamClientSettings.dimensions(this)
            val scale = minOf(w / targetW.toFloat(), h / targetH.toFloat())
            scalePercent = (scale * 100).toInt().coerceAtLeast(25)
            logicalW = (w * 100f / scalePercent).toInt(); logicalH = (h * 100f / scalePercent).toInt()
            log("screen ${w}x$h scale $scalePercent% logical ${logicalW}x$logicalH external=$external target=${targetW}x$targetH")
            link = SteamLink(port, { st -> onLinkState(st) }, { c, hd, p -> onFrame(c, hd, p) })
            if (external) {
                files = SteamFiles(null, port + 1)
                link.start()
            } else {
                files = SteamFiles(SteamRuntime.guestRoot(this), port + 1)
                Thread({
                    val err = SteamRuntime.prepare(this) { t -> runOnUiThread { status.text = t; setupStatus(t) } }
                    if (err != null) { runOnUiThread { hideSetup(); status.text = err; log(err) }; return@Thread }
                    try {
                        steam = SteamRuntime.start(
                            this,
                            port,
                            resolution = SteamClientSettings.resolution(this),
                            offline = SteamClientSettings.offline(this),
                        ) { t -> log(t) }
                    } catch (e: Exception) {
                        runOnUiThread { hideSetup(); hideBootAnimation(); status.text = "Steam could not be started: ${e.message}"; log("start failed: $e") }
                        return@Thread
                    }
                    runOnUiThread {
                        status.text = "Starting Steam…"; setupStatus("Starting Steam…")
                        startedAt = System.currentTimeMillis(); showBootAnimation(); link.start(); pollStatus()
                    }
                }, "blsteam-prepare").start()
            }
        }
    }

    /** Counted once per opening, and only before the screen has come up. */
    private fun failedStart() {
        if (external || startJudged) return
        startJudged = true
        val g = SteamRuntime.guestRoot(this)
        Thread { SteamInstaller.noteFailedStart(g) }.start()
    }

    private fun pollStatus() {
        if (isFinishing || isDestroyed || glueReady) return
        val p = steam
        if (p != null && !p.isAlive) { hideSetup(); hideBootAnimation(); status.text = "Steam stopped (" + (SteamRuntime.lastStep(this) ?: "no details") + ")."; failedStart(); return }
        if (p != null && startedAt > 0 && System.currentTimeMillis() - startedAt > START_WAIT_MS) failedStart()
        if (!linkUp) SteamRuntime.lastStep(this)?.let { status.text = it.replaceFirstChar { c -> c.uppercase() } + "…"; if (setupStep >= 3) setupStatus(status.text.toString()) }
        root.postDelayed({ pollStatus() }, 1000)
    }

    private fun log(m: String) {
        Log.i(TAG, m)
        try { logFile?.apply { write(m); write("\n"); flush() } } catch (_: Exception) {}
    }

    private fun onLinkState(st: String) {
        log("link $st")
        linkUp = st == "connected"
        if (st == "connected") { status.text = "Steam is starting…"; if (setupShowing) com.winhub.hernandez.core.PreloaderState.enterGuest("Steam is starting…") }
        // A game start closes Steam itself (and this screen carries the launch): only Steam's own exit leaves.
        if (st == "lost" && !gameStarted) {
            bubble?.close(); bubble?.visibility = View.GONE
            status.visibility = View.VISIBLE; status.text = "Closing Steam…"; status.bringToFront()
            watchForExit(android.os.SystemClock.uptimeMillis())
        }
    }

    // ---- frames from Steam ----------------------------------------------------------------

    private fun onFrame(cmd: Int, handle: Int, payload: ByteArray) {
        when (cmd) {
            CMD_BROWSER_CREATE -> {
                val f = Pb.parse(payload)
                val h = nextHandle++
                f.s(2).takeIf { it.isNotEmpty() }?.let { userAgentSuffix = it }
                log("BrowserCreate request ${f.u(1)} -> handle $h")
                if (mainWeb == null) { mainHandle = h; mainWeb = newWebView(true).also { root.addView(it, 0, full()) } }
                link.send(CMD_BROWSER_CREATE_RESPONSE, h, PbWriter().u(1, h.toLong()).u(2, f.u(1)).done())
                link.send(CMD_BROWSER_READY, h, PbWriter().u(1, h.toLong()).done())
                return
            }
            CMD_JS_REGISTER_METHOD -> {
                val f = Pb.parse(payload)
                methods.add(Triple(if (handle > 0) handle else f.u(1).toInt(), f.s(2), f.u(3).toInt()))
            }
            CMD_SET_LOCAL_FILE_MAPPING -> {
                val f = Pb.parse(payload)
                mapHost = Uri.parse(f.s(2)).host ?: ""
                mapDefault = f.s(3)
                routes = f.filter { it.n == 4 && it.b != null }.map { r ->
                    val rf = Pb.parse(r.b!!)
                    Route(rf.s(1), rf.s(2), rf.s(3), rf.u(4) != 0L)
                }
                log("local pages: $mapHost -> $mapDefault (${routes.size} routes)")
                return
            }
            CMD_SET_DOMAIN_MAPPING -> { val f = Pb.parse(payload); domainMaps[f.s(1)] = f.s(2); return }
            CMD_SET_COOKIE -> {
                val f = Pb.parse(payload)
                var c = "${f.s(1)}=${f.s(2)}; Path=${f.s(3).ifEmpty { "/" }}"
                if (f.u(6) != 0L) c += "; Secure"
                if (f.u(7) != 0L) c += "; HttpOnly"
                if (f.u(8) == 1L) c += "; SameSite=None"
                CookieManager.getInstance().setCookie(f.s(4), c)
                return
            }
            CMD_POST_URL -> {
                val f = Pb.parse(payload)
                if (handle == mainHandle || handle <= 0) { loadMain(f.s(2)); return }
            }
            CMD_PID_SHUTTING_DOWN -> { link.send(CMD_ACK_PID_SHUTTING_DOWN, handle, ByteArray(0)); log("Steam is shutting down"); return }
            CMD_GET_COOKIES -> {
                val f = Pb.parse(payload)
                val url = f.s(2)
                val w = PbWriter().u(1, f.u(1)).s(2, url)
                (CookieManager.getInstance().getCookie(url) ?: "").split(";").map { it.trim() }.filter { it.contains("=") }.forEach {
                    val k = it.substringBefore("="); val v = it.substringAfter("=")
                    w.m(3, PbWriter().s(1, k).s(2, v).s(3, Uri.parse(url).host ?: "").s(4, "/"))
                }
                link.send(CMD_GET_COOKIES_RESPONSE, handle, w.done())
                return
            }
        }
        if (glueReady) { if (cmd == CMD_JS_REGISTER_METHOD) methodsInBoot = methods.size; toGlue(cmd, handle, payload) } else if (cmd != CMD_JS_REGISTER_METHOD) held.add(Triple(cmd, handle, payload))
    }

    private fun toGlue(cmd: Int, handle: Int, payload: ByteArray) {
        mainWeb?.evaluateJavascript("window.__bl&&__bl.rx($cmd,$handle,'${Base64.encodeToString(payload, Base64.NO_WRAP)}')", null)
    }

    // ---- WebViews ---------------------------------------------------------------------------

    private fun full() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(isMain: Boolean): WebView {
        val w = WebView(this)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            useWideViewPort = false
            loadWithOverviewMode = false
            setSupportZoom(false)
            textZoom = 100
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "$userAgentString $userAgentSuffix"
        }
        w.setInitialScale(scalePercent)
        w.setBackgroundColor(Color.TRANSPARENT)
        w.isVerticalScrollBarEnabled = false; w.isHorizontalScrollBarEnabled = false
        w.overScrollMode = View.OVER_SCROLL_NEVER
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = intercept(request)
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.messageLevel() != ConsoleMessage.MessageLevel.DEBUG && m.messageLevel() != ConsoleMessage.MessageLevel.TIP)
                    log("js[${m.messageLevel().name[0]}] ${if (m.message().startsWith("Login:")) "Login: (not logged)" else m.message().take(600)} (${m.sourceId().substringAfterLast('/')}:${m.lineNumber()})")
                return true
            }
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val child = newWebView(false)
                child.visibility = View.INVISIBLE
                root.addView(child, full())
                (resultMsg.obj as WebView.WebViewTransport).webView = child
                resultMsg.sendToTarget()
                val h = waitingOpens.removeFirstOrNull()
                if (h != null) adopt(h, child) else waitingViews.addLast(child)
                return true
            }
            override fun onCloseWindow(window: WebView) { removeView(window) }
        }
        if (isMain) {
            WebViewCompat.addWebMessageListener(w, "__blsteamNative", setOf("https://*.steamloopback.host", "https://steamloopback.host"),
                object : WebViewCompat.WebMessageListener {
                    override fun onPostMessage(view: WebView, message: WebMessageCompat, sourceOrigin: Uri, isMainFrame: Boolean, replyProxy: JavaScriptReplyProxy) {
                        message.data?.let { fromGlue(it) }
                    }
                })
        }
        return w
    }

    private fun glueSource(): String {
        val dev = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "WinHub/steamclient-glue.js")
        if (dev.isFile) try { log("using ${dev.path}"); return dev.readText() } catch (_: Exception) {}
        return assets.open("steamclient/glue.js").bufferedReader().use { it.readText() }
    }

    private fun loadMain(url: String) {
        val web = mainWeb ?: return
        val boot = JSONObject()
        boot.put("main", mainHandle); boot.put("W", logicalW); boot.put("H", logicalH); boot.put("scale", scalePercent)
        val arr = JSONArray()
        methods.forEach { arr.put(JSONArray().put(it.first).put(it.second).put(it.third)) }
        boot.put("methods", arr)
        try {
            com.winhub.hernandez.store.SteamPrefs.init(applicationContext)
            if (com.winhub.hernandez.store.SteamPrefs.isLoggedIn) {
                boot.put("login", JSONObject().put("name", com.winhub.hernandez.store.SteamPrefs.username).put("token", com.winhub.hernandez.store.SteamPrefs.refreshToken))
                log("Steam store account found, will sign the client in with it")
            }
        } catch (e: Exception) { log("store account: $e") }
        try { boot.put("containers", com.winhub.hernandez.container.ContainerManager(this).containers.size) } catch (_: Exception) {}
        SteamRuntime.library?.let { lib ->
            val g = JSONObject()
            lib.games.keys.forEach { g.put(it, 1) }
            lib.noShortcut.forEach { g.put(it, 1) }
            boot.put("games", g)
        }
        try { boot.put("sys", device.state()) } catch (_: Exception) {}
        methodsInBoot = methods.size
        scriptHandler?.remove()
        scriptHandler = WebViewCompat.addDocumentStartJavaScript(web, glueSource().replace("/*BOOT*/null", boot.toString()), setOf("https://*.steamloopback.host", "https://steamloopback.host"))
        glueReady = false
        log("load $url (${methods.size} methods)")
        web.loadUrl(url)
    }

    private fun adopt(handle: Int, view: WebView) {
        popups[handle] = view
        popupState[handle]?.let { applyWindow(handle, it) }
    }

    private fun removeView(view: WebView) {
        popups.entries.firstOrNull { it.value === view }?.let { popups.remove(it.key); popupState.remove(it.key) }
        waitingViews.remove(view)
        root.removeView(view)
        view.destroy()
    }

    private fun applyWindow(handle: Int, st: JSONObject) {
        val v = popups[handle] ?: return
        if (st.has("x") || st.has("fullscreen")) {
            val lp = if (st.optBoolean("fullscreen")) full() else {
                val k = scalePercent / 100f
                FrameLayout.LayoutParams((st.optDouble("w", 1.0) * k).toInt().coerceAtLeast(1), (st.optDouble("h", 1.0) * k).toInt().coerceAtLeast(1)).apply {
                    leftMargin = (st.optDouble("x", 0.0) * k).toInt(); topMargin = (st.optDouble("y", 0.0) * k).toInt()
                }
            }
            v.layoutParams = lp
        }
        if (st.has("visible")) {
            val vis = st.optBoolean("visible")
            v.visibility = if (vis) View.VISIBLE else View.INVISIBLE
            if (vis && bootOverlay != null) root.postDelayed({ hideBootAnimation() }, 2200L)
        }
        if (st.optBoolean("front")) { st.remove("front"); v.bringToFront() }
        if (v.visibility == View.VISIBLE) focusFront()
    }

    /**
     * Steam draws the focused look of many buttons (Play, Install, the gear) with CSS :focus, which only
     * applies while the page's view has Android focus; a controller alone never gives it one.
     */
    private fun focusFront() {
        val w = frontWeb() ?: return
        if (!w.isFocusable) { w.isFocusable = true; w.isFocusableInTouchMode = true }
        if (!w.hasFocus()) w.requestFocus()
    }

    // ---- embedded web views (Steam's store and community pages) ------------------------------
    private val views = HashMap<Int, WebView>()

    private fun viewEvent(id: Int, event: String, vararg args: Any?) {
        val arr = JSONArray(); args.forEach { arr.put(it) }
        mainWeb?.evaluateJavascript("window.__bl&&__bl.bv($id,${JSONObject.quote(event)},$arr)", null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun browserView(m: JSONObject) {
        val id = m.optInt("id")
        if (m.optString("op") == "create") {
            val w = WebView(this)
            w.settings.apply {
                javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = false; loadWithOverviewMode = false
                setSupportZoom(false); textZoom = 100
                val ident = m.optString("ua").ifEmpty { "Valve Steam Client" }
                // Steam's web pages pick their layout from this marker, as in the desktop client.
                userAgentString = userAgentString.replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64; $ident/default/0; )").replace(" Mobile Safari", " Safari")
            }
            // Same fixed scale as Steam's own screen, so the store draws at the same size.
            w.setInitialScale(scalePercent)
            // A first load can come up zoomed in (the view is sized after the page starts). The page checks
            // itself and re-applies its viewport tag when what is shown is narrower than its layout.
            WebViewCompat.addDocumentStartJavaScript(w, "(function(){if(window.top!==window)return;function chk(){try{var v=window.visualViewport;" +
                "if(v&&document.head&&v.width<innerWidth*0.95){var m=document.querySelector('meta[name=viewport]');" +
                "if(!m){m=document.createElement('meta');m.name='viewport';document.head.appendChild(m);}" +
                "m.content=m.content?'':'width=device-width,initial-scale=1';}}catch(e){}setTimeout(chk,700);}setTimeout(chk,300);})();", setOf("*"))
            w.setBackgroundColor(Color.BLACK)
            w.visibility = View.INVISIBLE
            CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
            w.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val u = request.url.toString()
                    if (u.startsWith("steam://")) { viewEvent(id, "steam-url", u); return true }
                    return !(u.startsWith("http://") || u.startsWith("https://"))
                }
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    viewEvent(id, "start-request", url); viewEvent(id, "start-loading", url, true)
                }
                override fun onPageFinished(view: WebView, url: String) {
                    viewEvent(id, "set-title", view.title ?: "")
                    viewEvent(id, "finished-request", url, view.title ?: "")
                    viewEvent(id, "can-go-back-forward-changed", view.canGoBack(), view.canGoForward())
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                    if (request.isForMainFrame) viewEvent(id, "load-error", error.errorCode, request.url.toString(), error.description?.toString() ?: "")
                }
            }
            w.webChromeClient = WebChromeClient()
            views[id] = w
            root.addView(w, FrameLayout.LayoutParams(1, 1))
            m.optString("url").takeIf { it.isNotEmpty() && it != "about:blank" }?.let { w.loadUrl(it) }
            return
        }
        val w = views[id] ?: return
        when (m.optString("op")) {
            "bounds" -> {
                val k = scalePercent / 100f
                w.layoutParams = FrameLayout.LayoutParams((m.optDouble("w", 1.0) * k).toInt().coerceAtLeast(1), (m.optDouble("hh", 1.0) * k).toInt().coerceAtLeast(1)).apply {
                    leftMargin = (m.optDouble("x", 0.0) * k).toInt(); topMargin = (m.optDouble("y", 0.0) * k).toInt()
                }
            }
            "visible" -> { w.visibility = if (m.optBoolean("v")) View.VISIBLE else View.INVISIBLE; if (m.optBoolean("v")) w.bringToFront() }
            "load" -> w.loadUrl(m.optString("url"))
            "reload" -> w.reload()
            "back" -> if (w.canGoBack()) w.goBack()
            "forward" -> if (w.canGoForward()) w.goForward()
            "stop" -> w.stopLoading()
            "focus" -> if (m.optBoolean("v")) w.requestFocus()
            "destroy" -> { views.remove(id); root.removeView(w); w.destroy() }
        }
    }

    // ---- messages from the page glue ---------------------------------------------------------

    private fun fromGlue(text: String) {
        if (isDestroyed) return
        val m = try { JSONObject(text) } catch (e: Exception) { return }
        when (m.optString("t")) {
            "f" -> link.send(m.getInt("c"), m.getInt("h"), Base64.decode(m.optString("d"), Base64.DEFAULT))
            "log" -> log("glue: " + m.optString("m"))
            "ready" -> {
                glueReady = true
                if (!external && !startJudged) { startJudged = true; val g = SteamRuntime.guestRoot(this); Thread { SteamInstaller.confirmStarted(g) }.start() }
                status.visibility = View.GONE
                hideSetup()
                // Fallback: if Steam never shows its Big Picture window, don't sit on the boot animation.
                if (bootOverlay != null) root.postDelayed({ hideBootAnimation() }, 30_000L)
                updatePad()
                updateBubble()
                for (i in methodsInBoot until methods.size) methods[i].let { toGlue(CMD_JS_REGISTER_METHOD, it.first, PbWriter().u(1, it.first.toLong()).s(2, it.second).u(3, it.third.toLong()).done()) }
                methodsInBoot = methods.size
                held.forEach { toGlue(it.first, it.second, it.third) }
                held.clear()
            }
            "open" -> {
                val h = m.getInt("h")
                popupState[h] = JSONObject()
                val v = waitingViews.removeFirstOrNull()
                if (v != null) adopt(h, v) else waitingOpens.addLast(h)
            }
            "win" -> {
                val h = m.getInt("h")
                val st = popupState.getOrPut(h) { JSONObject() }
                m.keys().forEach { k -> if (k != "t" && k != "h") st.put(k, m.get(k)) }
                applyWindow(h, st)
            }
            "close" -> popups[m.getInt("h")]?.let { removeView(it) }
            "bv" -> browserView(m)
            "play" -> play(m.optString("id"))
            "installAsk" -> askContainer(m.optString("id"))
            "vol" -> device.setVolume(m.optDouble("v", 0.5))
            "bri" -> device.setBrightness(m.optDouble("v", 0.5))
        }
    }

    /**
     * Install was pressed in Steam and there is more than one container: which one is the game for?
     * Steam's install window waits; the answer is remembered for Play and names Steam's install places
     * with that container's drive letters. Backing out cancels the install.
     */
    private fun askContainer(id: String) {
        Thread {
            val list = try { SteamClientContainers.all(com.winhub.hernandez.container.ContainerManager(this)) } catch (t: Throwable) { emptyList() }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (list.size < 2) { installWith(list.firstOrNull(), id); return@runOnUiThread }
                if (pickerHost == null) {
                    val v = androidx.compose.ui.platform.ComposeView(this)
                    v.setContent { com.winhub.hernandez.store.StoreXmbTheme { ContainerAsk() } }
                    root.addView(v, FrameLayout.LayoutParams(1, 1))
                    pickerHost = v
                }
                containerAsk.value = id to list
            }
        }.start()
    }

    private val containerAsk = androidx.compose.runtime.mutableStateOf<Pair<String, List<com.winhub.hernandez.container.Container>>?>(null)
    private var pickerHost: View? = null

    /** The store's container picker (same dialog, outline and rows), with a line between the rows. */
    @androidx.compose.runtime.Composable
    private fun ContainerAsk() {
        val ask = containerAsk.value ?: return
        com.winhub.hernandez.store.compose.ContainerPickerDialog(
            gameName = "",
            containers = ask.second,
            title = "Install to which container?",
            dividers = true,
            onDismiss = {
                containerAsk.value = null
                log("install ${ask.first}: container not picked, cancelled")
                mainWeb?.evaluateJavascript("window.__bl&&__bl.installGo(null)", null)
            },
            onSelected = { c -> containerAsk.value = null; installWith(c, ask.first) },
        )
    }

    private fun installWith(c: com.winhub.hernandez.container.Container?, id: String) {
        Thread {
            if (c != null && id.toIntOrNull()?.let { it > 0 } == true) SteamClientContainers.remember(applicationContext, id, c.id)
            val o = JSONObject()
            try { SteamLibrarySync.libraryNames(applicationContext, c).forEach { (k, v) -> o.put(k, v) } } catch (t: Throwable) { log("install names: ${t.message}") }
            log("install $id: container ${c?.let { SteamClientContainers.nameOf(it) } ?: "-"}, places $o")
            runOnUiThread { mainWeb?.evaluateJavascript("window.__bl&&__bl.installGo($o)", null) }
        }.start()
    }

    /**
     * Play was pressed on one of the app's games: Steam is closed and the game starts the app's
     * normal way, in its own container with its own settings. Coming back reopens Steam.
     */
    private fun play(id: String) {
        if (gameStarted || resolving) return
        val path = SteamRuntime.library?.games?.get(id)
        val shortcut = path?.let { p ->
            try { com.winhub.hernandez.container.ContainerManager(this).loadShortcuts().firstOrNull { it.file.path == p } } catch (e: Exception) { null }
        }
        if (shortcut != null) { start(id, shortcut); return }
        val appId = id.toIntOrNull()
        if (appId == null) { log("play $id: no shortcut"); return }
        // A Steam game installed in this session (or never added to a container): take it into the
        // store's records and give it a shortcut, then start it like any other.
        resolving = true
        Thread {
            var message: String? = null
            var found: com.winhub.hernandez.container.Shortcut? = null
            var pending = false
            try {
                com.winhub.hernandez.linux.LinuxSteamLibrary.adoptClientInstalls(applicationContext, SteamRuntime.guestRoot(this))
                val manager = com.winhub.hernandez.container.ContainerManager(this)
                found = manager.loadShortcuts().firstOrNull { it.getExtra("storeSource") == "steam" && it.getExtra("steamAppId") == id }
                if (found == null) {
                    val row = com.winhub.hernandez.store.SteamDatabase.getInstance(applicationContext).getGame(appId)
                    val dir = row?.installDir?.takeIf { row.isInstalled && it.isNotEmpty() }?.let { java.io.File(it) }
                    val exe = dir?.let { com.winhub.hernandez.store.SteamClientPlay.bestExe(applicationContext, it, row!!.name, appId) }
                    val container = SteamClientContainers.forGame(applicationContext, manager, id)
                    when {
                        dir == null -> message = "Steam has not finished installing this game"
                        exe == null -> message = "This game has no Windows files yet. Let Steam update it, then press Play again"
                        container == null -> message = "Create a container in WinHub first"
                        else -> {
                            pending = true
                            val cover = "https://shared.steamstatic.com/store_item_assets/steam/apps/$appId/library_600x900.jpg"
                            com.winhub.hernandez.store.StarLaunchBridge.writeShortcutAsync(this, container, row!!.name, exe.absolutePath, cover, appId) { ok, msg ->
                                resolving = false
                                val made = if (ok) try {
                                    com.winhub.hernandez.container.ContainerManager(this).loadShortcuts()
                                        .firstOrNull { it.getExtra("storeSource") == "steam" && it.getExtra("steamAppId") == id }
                                } catch (e: Exception) { null } else null
                                if (made != null) start(id, made)
                                else { log("play $id: shortcut not made ($msg)"); android.widget.Toast.makeText(this, msg ?: "The game could not be added", android.widget.Toast.LENGTH_LONG).show() }
                            }
                        }
                    }
                }
            } catch (t: Throwable) { message = "The game could not be started"; log("play $id: ${t.message}") }
            if (!pending) runOnUiThread {
                resolving = false
                val s = found
                if (s != null) start(id, s)
                else { log("play $id: $message"); android.widget.Toast.makeText(this, message ?: "The game could not be started", android.widget.Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun start(id: String, shortcut: com.winhub.hernandez.container.Shortcut) {
        if (gameStarted) return
        log("play $id: ${shortcut.name}")
        gameStarted = true
        updateBubble()
        // The game's exit restarts the app; this brings the user back here once.
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).edit().putBoolean(PREF_RETURN, true).commit()
        status.text = shortcut.name
        status.visibility = View.VISIBLE
        pad?.let { it.release(); it.visibility = View.GONE }
        // Steam goes first: a Steam game brings its own Steam (SteamLite) on the same account.
        closeSteam()
        if (shortcut.getExtra("storeSource") == "steam" && shortcut.getExtra("steamAppId").isNotEmpty()) {
            // A Steam game needs a Steam client beside it or it does not start: unless the user picked
            // another way for this game, it goes the app's SteamLite way, through the app's own launch
            // flow (account check, SteamLite download, "Getting Steam ready").
            if (shortcut.getExtra("launchMode").isEmpty()) {
                shortcut.putExtra("launchMode", "RealSteam")
                shortcut.putExtra("launchModeRemembered", "1")
                shortcut.saveData()
            }
            if (launchHost == null) {
                val v = androidx.compose.ui.platform.ComposeView(this)
                v.setContent { com.winhub.hernandez.store.StoreXmbTheme { LaunchHost() } }
                root.addView(v, FrameLayout.LayoutParams(1, 1))
                launchHost = v
            }
            launchRequest.value = shortcut
        } else {
            com.winhub.hernandez.ui.screens.launchShortcutNow(this, shortcut)
        }
    }

    private val launchRequest = mutableStateOf<com.winhub.hernandez.container.Shortcut?>(null)
    private var launchHost: View? = null
    private val launchPreflight = mutableStateOf<com.winhub.hernandez.container.Shortcut?>(null)
    private val launchDownload = mutableStateOf<com.winhub.hernandez.container.Shortcut?>(null)
    private val launchDownloadLabel = mutableStateOf("")
    private val launchDownloadProgress = mutableStateOf(0f)

    private fun steamAppIdOf(s: com.winhub.hernandez.container.Shortcut): Int =
        s.getExtra("steamAppId").toIntOrNull() ?: 0

    /** The SteamLite package on demand, then the pre-flight dialog (session, cloud, update). */
    private fun launchWithSteamLite(s: com.winhub.hernandez.container.Shortcut) {
        if (!SteamLiteComponent.isInstalled(this)) {
            launchDownload.value = s
            launchDownloadLabel.value = "SteamLite (Real Steam / VAC)"
            launchDownloadProgress.value = 0f
            SteamLiteComponent.downloadAsync(
                this,
                { f -> launchDownloadProgress.value = f },
                { ok, msg ->
                    launchDownload.value = null
                    if (ok) launchPreflight.value = s
                    else android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                },
            )
        } else launchPreflight.value = s
    }

    /** Goldberg: persist the sub-mode, download the component on demand, patch and launch. */
    private fun launchWithGoldberg(s: com.winhub.hernandez.container.Shortcut, gm: GoldbergMode) {
        val appId = steamAppIdOf(s)
        SteamPrefs.init(this)
        SteamPrefs.setGoldbergMode(appId, gm)
        val applyThenLaunch = {
            Thread({
                val installDir = runCatching {
                    SteamDatabase.getInstance(applicationContext).getGame(appId)?.installDir
                }.getOrNull().orEmpty()
                runOnUiThread {
                    if (installDir.isEmpty()) {
                        launchShortcutNow(this@SteamClientActivity, s)
                    } else {
                        GoldbergPatcher.applyModeAsync(this@SteamClientActivity, appId, installDir, s.name, gm) { _, _ ->
                            launchShortcutNow(this@SteamClientActivity, s)
                        }
                    }
                }
            }, "goldberg-apply-launch").start()
        }
        if (!GoldbergComponent.isInstalled(this)) {
            launchDownload.value = s
            launchDownloadLabel.value = "Steam Emulator (Goldberg)"
            launchDownloadProgress.value = 0f
            GoldbergComponent.downloadAsync(
                this,
                { f -> launchDownloadProgress.value = f },
                { ok, msg ->
                    launchDownload.value = null
                    if (ok) applyThenLaunch()
                    else android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                },
            )
        } else applyThenLaunch()
    }

    /** The app's launch flow and its dialogs, for a Steam game started from this screen. */
    @Composable
    private fun LaunchHost() {
        val req = launchRequest.value
        LaunchedEffect(req) {
            if (req == null) return@LaunchedEffect
            val steamOrigin = req.getExtra("storeSource") == "steam"
            val remembered = req.getExtra("launchMode", "").isNotEmpty() &&
                req.getExtra("launchModeRemembered", "") == "1"
            when {
                remembered && req.getExtra("launchMode", "") == "RealSteam" && steamOrigin -> launchWithSteamLite(req)
                remembered -> launchShortcutNow(this@SteamClientActivity, req)
                steamOrigin -> launchWithSteamLite(req)
                else -> launchShortcutNow(this@SteamClientActivity, req)
            }
            // No dialog left and no game on screen: the user backed out. Steam comes back.
            var idle = 0
            while (true) {
                delay(500)
                if (leftForGame || isFinishing) break
                val busy = launchPreflight.value != null || launchDownload.value != null
                idle = if (busy) 0 else idle + 1
                if (idle >= 12) {
                    log("play: launch not carried through, back to Steam")
                    launchRequest.value = null
                    androidx.preference.PreferenceManager.getDefaultSharedPreferences(this@SteamClientActivity).edit().remove(PREF_RETURN).apply()
                    gameStarted = false
                    recreate()
                    break
                }
            }
        }
        launchPreflight.value?.let { s ->
            val appId = steamAppIdOf(s)
            val installDir = remember(s) {
                runCatching { SteamDatabase.getInstance(applicationContext).getGame(appId)?.installDir }.getOrNull().orEmpty()
            }
            val savePrefs = remember { getSharedPreferences("save_manager_prefs", MODE_PRIVATE) }
            SteamPreflightDialog(
                shortcut = s,
                request = SteamSessionManager.PreflightRequest(
                    appId = appId,
                    installDir = installDir,
                    gameName = s.name,
                    pullCloudSaves = savePrefs.getBoolean("auto_download_steam_on_launch", true),
                ),
                onLaunch = {
                    launchPreflight.value = null
                    launchShortcutNow(this@SteamClientActivity, s, preflightDone = true)
                },
                onDismiss = { launchPreflight.value = null },
                onSignIn = {
                    launchPreflight.value = null
                    startActivity(Intent(this@SteamClientActivity, SteamLoginActivity::class.java))
                },
                onGoldberg = {
                    launchPreflight.value = null
                    SteamPrefs.init(this@SteamClientActivity)
                    val gm = SteamPrefs.getGoldbergMode(appId).let { if (it == GoldbergMode.OFF) GoldbergMode.REGULAR else it }
                    launchWithGoldberg(s, gm)
                },
                onUpdate = { launchPreflight.value = null },
            )
        }
        launchDownload.value?.let { s ->
            OutlinedAlertDialog(
                onDismissRequest = { /* keep up until the download finishes */ },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                title = { Text("Downloading ${launchDownloadLabel.value}", color = MaterialTheme.colorScheme.onSurface) },
                text = {
                    Column {
                        LinearProgressIndicator(
                            progress = { launchDownloadProgress.value.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surface,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "${(launchDownloadProgress.value.coerceIn(0f, 1f) * 100).toInt()}% — the game launches when this finishes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {},
            )
        }
    }

    // ---- WinHub's loading screen for the setup ----

    private var bootOverlay: WebView? = null

    /**
     * CronosDeck's boot animation, laid over Steam's own Big Picture startup screen until the
     * client's window is up (or the fallback timeout in glue "ready" fires).
     */
    private fun showBootAnimation() {
        if (external || bootOverlay != null || isFinishing || isDestroyed) return
        val w = WebView(this)
        w.settings.apply {
            javaScriptEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = false
            loadWithOverviewMode = false
            setSupportZoom(false)
            builtInZoomControls = false
            domStorageEnabled = false
        }
        w.setBackgroundColor(Color.BLACK)
        w.isVerticalScrollBarEnabled = false
        w.isHorizontalScrollBarEnabled = false
        w.overScrollMode = View.OVER_SCROLL_NEVER
        w.isFocusable = false
        w.isFocusableInTouchMode = false
        w.webViewClient = WebViewClient()
        w.webChromeClient = WebChromeClient()
        w.loadUrl("file:///android_asset/steamclient/cronos_boot.html")
        (window.decorView as ViewGroup).addView(w, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bootOverlay = w
    }

    private fun hideBootAnimation() {
        val w = bootOverlay ?: return
        bootOverlay = null
        (w.parent as? ViewGroup)?.removeView(w)
        w.stopLoading()
        w.destroy()
    }

    private fun attachLoadingScreen() {
        if (external) return
        val v = androidx.compose.ui.platform.ComposeView(this).apply {
            setViewCompositionStrategy(androidx.compose.ui.platform.ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { com.winhub.hernandez.ui.theme.WinlatorTheme { com.winhub.hernandez.ui.PreloaderOverlay() } }
        }
        (window.decorView as ViewGroup).addView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        com.winhub.hernandez.core.PreloaderState.showSteamSetup()
        setupShowing = true
    }

    /** Puts a setup line on its step: the base, Steam's files from Valve, then Steam starting. */
    private fun setupStatus(text: String) {
        if (!setupShowing) return
        val step = when {
            text.startsWith("Getting the Steam base") -> 1
            text.startsWith("Getting Steam from Valve") || text.startsWith("Updating Steam") -> 2
            text.startsWith("Starting Steam") -> 3
            else -> setupStep.coerceAtLeast(1)
        }
        setupStep = maxOf(setupStep, step)
        com.winhub.hernandez.core.PreloaderState.step(setupStep, text)
    }

    private fun hideSetup() {
        if (!setupShowing) return
        setupShowing = false
        com.winhub.hernandez.core.PreloaderState.hide()
    }

    /** Steam's page closed: back to the app once Steam has ended, or stop it if it does not end by itself. */
    private fun watchForExit(since: Long) {
        if (isFinishing || isDestroyed || external || linkUp || gameStarted) return
        val p = steam
        if (p == null || !p.isAlive) { log("Steam ended: back to the app"); finish(); return }
        if (android.os.SystemClock.uptimeMillis() - since > EXIT_WAIT_MS) { log("Steam did not end after its page closed: stopping it"); finish(); return }
        root.postDelayed({ watchForExit(since) }, 500)
    }

    /** Steam's own client fetches an avatar it has not cached yet; this screen takes it from Steam's avatar server. */
    private fun avatarFromSteam(name: String): WebResourceResponse? {
        if (name.isEmpty() || name.contains('/') || name.contains("..")) return null
        return try {
            val c = java.net.URL("https://avatars.fastly.steamstatic.com/$name").openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 15000
            if (c.responseCode != 200) { log("avatar $name: HTTP ${c.responseCode}"); c.disconnect(); return null }
            val headers = hashMapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=86400")
            WebResourceResponse(c.contentType?.substringBefore(';') ?: "image/jpeg", null, 200, "OK", headers, c.inputStream)
        } catch (e: Exception) {
            log("avatar $name: ${e.message}")
            null
        }
    }

    // ---- the side bubble ----

    private val bubbleActions = object : SteamBubble.Actions {
        override fun steamPicture(): android.graphics.Bitmap? = try {
            val w = frontWeb()
            if (w == null || w.width == 0 || w.height == 0) null
            else android.graphics.Bitmap.createBitmap(w.width / 4, w.height / 4, android.graphics.Bitmap.Config.ARGB_8888).also { b ->
                val c = android.graphics.Canvas(b); c.scale(0.25f, 0.25f); w.draw(c)
            }
        } catch (e: Exception) { null }

        override fun gameTitle(): String? = com.winhub.hernandez.core.GameSessionForegroundService.activeLabel?.ifEmpty { "Game" }

        override fun openSettings() {
            mainWeb?.evaluateJavascript(
                "(function(){try{if(window.SteamUIStore&&SteamUIStore.Navigate){SteamUIStore.Navigate('/settings');return}}catch(e){}" +
                    "try{SteamClient.URL.ExecuteSteamURL('steam://open/settings')}catch(e){}})()", null)
        }

        override fun minimize() {
            startActivity(android.content.Intent(this@SteamClientActivity, com.winhub.hernandez.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }

        override fun exitSteam() {
            log("exit Steam from the bubble")
            mainWeb?.evaluateJavascript("try{SteamClient.User.StartShutdown(false)}catch(e){}", null)
            root.postDelayed({ if (!isFinishing && !isDestroyed && linkUp) { log("Steam did not start closing: stopping it"); finish() } }, 15_000)
        }

        override fun showGame() {
            startActivity(gameIntent())
        }

        override fun closeGame() {
            startActivity(gameIntent().putExtra(com.winhub.hernandez.XServerDisplayActivity.EXTRA_EXIT_GAME, true))
        }

        private fun gameIntent() = android.content.Intent(this@SteamClientActivity, com.winhub.hernandez.XServerDisplayActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }

    private fun updateBubble() {
        if (!::root.isInitialized) return
        val want = glueReady && !gameStarted && linkUp
        var b = bubble
        if (b == null) {
            if (!want) return
            b = SteamBubble(this, bubbleActions)
            b.translationZ = 1100f
            root.addView(b, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            bubble = b
        }
        if (!want) b.close()
        b.visibility = if (want) View.VISIBLE else View.GONE
    }

    /** Stops Steam and drops its pages; safe to call more than once. */
    private fun closeSteam() {
        if (::link.isInitialized) link.close()
        val p = steam; steam = null
        val app = applicationContext
        val own = !external
        Thread {
            try { p?.destroy(); if (own) SteamRuntime.stopAll(); if (p != null && p.isAlive) p.destroyForcibly() } catch (_: Exception) {}
            if (own) SteamLibrarySync.afterSession(app, SteamRuntime.guestRoot(app))
        }.start()
        (popups.values + views.values + listOfNotNull(mainWeb)).forEach { w ->
            try { (w.parent as? android.view.ViewGroup)?.removeView(w); w.stopLoading(); w.destroy() } catch (_: Exception) {}
        }
        popups.clear(); views.clear(); mainWeb = null; glueReady = false
    }

    override fun onPause() {
        super.onPause()
        if (gameStarted) leftForGame = true
    }

    override fun onResume() {
        super.onResume()
        if (leftForGame) {
            leftForGame = false; gameStarted = false
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).edit().remove(PREF_RETURN).apply()
            recreate()
        }
        updatePad()
        updateBubble()
    }

    // ---- in-game menu (Back) and touch controls ----
    private var menuView: androidx.compose.ui.platform.ComposeView? = null
    private var menuOpen = false
    private val menuVisible = androidx.compose.runtime.mutableStateOf(false)
    private val touchControls = androidx.compose.runtime.mutableStateOf(true)

    private fun sendSys(k: Int) {
        if (glueReady) mainWeb?.evaluateJavascript("window.__bl&&__bl.sysKey($k)", null)
    }

    private fun attachMenu() {
        // Keep every lambda and state in local vals: Kotlin 2.0.21 crashes if the setContent
        // composable lambda captures this Activity more than once.
        val visibleState = menuVisible
        val touchState = touchControls
        val onTouchControls: (Boolean) -> Unit = { on ->
            touchState.value = on
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
                .edit().putBoolean("steam_client_touch_controls", on).apply()
            updatePad()
        }
        val onSteamMenu: () -> Unit = { sendSys(0) }
        val onQuickAccess: () -> Unit = { sendSys(1) }
        val onMinimize: () -> Unit = {
            startActivity(Intent(this, com.winhub.hernandez.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        val onExit: () -> Unit = { bubbleActions.exitSteam() }
        val onDismiss: () -> Unit = { hideMenu() }
        val v = androidx.compose.ui.platform.ComposeView(this).apply {
            visibility = View.GONE
            isFocusable = true
            isFocusableInTouchMode = true
        }
        v.setContent {
            if (visibleState.value) SteamClientMenu(
                touchControls = touchState.value,
                onTouchControls = onTouchControls,
                onSteamMenu = onSteamMenu,
                onQuickAccess = onQuickAccess,
                onMinimize = onMinimize,
                onExit = onExit,
                onDismiss = onDismiss,
            )
        }
        v.translationZ = 2000f
        root.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        menuView = v
    }

    private fun showMenu() {
        if (menuOpen || gameStarted || !::root.isInitialized) return
        menuOpen = true
        pad?.release()
        updatePad()
        menuVisible.value = true
        val m = menuView ?: return
        m.visibility = View.VISIBLE
        m.post { if (menuOpen) m.requestFocus() }
    }

    private fun hideMenu() {
        if (!menuOpen) return
        menuOpen = false
        menuVisible.value = false
        menuView?.let { it.visibility = View.GONE; it.clearFocus() }
        updatePad()
    }

    // ---- touch buttons: shown while no controller is connected and touch controls are on ----
    private var pad: SteamPadOverlay? = null
    private val padListener = object : android.hardware.input.InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = updatePad()
        override fun onInputDeviceRemoved(deviceId: Int) = updatePad()
        override fun onInputDeviceChanged(deviceId: Int) = updatePad()
    }

    private fun controllerConnected(): Boolean = try {
        android.view.InputDevice.getDeviceIds().any { id ->
            val d = android.view.InputDevice.getDevice(id)
            d != null && !d.isVirtual && com.winhub.hernandez.inputcontrols.ExternalController.isGameController(d)
        }
    } catch (e: Exception) { false }

    private fun updatePad() {
        if (!::root.isInitialized || gameStarted) return
        val want = touchControls.value && !controllerConnected() && !menuOpen
        var v = pad
        if (v == null) {
            if (!want) return
            v = SteamPadOverlay(this, { id, down ->
                when (id) {
                    SteamPadOverlay.MENU -> if (down) sendSys(0)
                    SteamPadOverlay.QUICK -> if (down) showMenu()
                    else -> sendPad(id, down)
                }
            }, { action, dx, dy -> padMouse(action, dx, dy) })
            v.translationZ = 1000f
            root.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            pad = v
        }
        if (!want) { v.release(); v.setCursor(-1f, -1f) }
        v.visibility = if (want && glueReady) View.VISIBLE else View.GONE
    }

    // ---- trackpad mouse for touch: moves a pointer over the Steam page and taps to click ----
    private var mouseX = 0f
    private var mouseY = 0f
    private var mouseInit = false

    private fun padMouse(action: Int, dx: Float, dy: Float) {
        val web = frontWeb() ?: return
        val w = web.width.coerceAtLeast(1); val h = web.height.coerceAtLeast(1)
        if (!mouseInit) { mouseX = w * 0.5f; mouseY = h * 0.5f; mouseInit = true }
        if (action == SteamPadOverlay.MOUSE_SCROLL) {
            if (!web.hasFocus()) web.requestFocus()
            val k = resources.displayMetrics.density * 8f
            web.dispatchGenericMotionEvent(
                mouseEvent(android.view.MotionEvent.ACTION_SCROLL, 0, vscroll = dy / k, hscroll = dx / k),
            )
            return
        }
        mouseX = (mouseX + dx).coerceIn(0f, (w - 1).toFloat())
        mouseY = (mouseY + dy).coerceIn(0f, (h - 1).toFloat())
        if (action == SteamPadOverlay.MOUSE_MOVE) {
            web.dispatchGenericMotionEvent(mouseEvent(android.view.MotionEvent.ACTION_HOVER_MOVE, 0))
            pad?.setCursor(mouseX, mouseY)
        } else if (action == SteamPadOverlay.MOUSE_CLICK) {
            if (!web.hasFocus()) web.requestFocus()
            web.dispatchTouchEvent(mouseEvent(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.BUTTON_PRIMARY))
            web.dispatchTouchEvent(mouseEvent(android.view.MotionEvent.ACTION_UP, 0))
        }
    }

    private fun mouseEvent(action: Int, buttonState: Int, vscroll: Float = 0f, hscroll: Float = 0f): android.view.MotionEvent {
        val t = android.os.SystemClock.uptimeMillis()
        val props = arrayOf(android.view.MotionEvent.PointerProperties().apply {
            id = 0
            toolType = android.view.MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(android.view.MotionEvent.PointerCoords().apply {
            x = mouseX; y = mouseY
            pressure = if (action == android.view.MotionEvent.ACTION_DOWN) 1f else 0f
            size = 1f
            setAxisValue(android.view.MotionEvent.AXIS_VSCROLL, vscroll)
            setAxisValue(android.view.MotionEvent.AXIS_HSCROLL, hscroll)
        })
        return android.view.MotionEvent.obtain(t, t, action, 1, props, coords, 0, buttonState, 1f, 1f, 0, 0,
            android.view.InputDevice.SOURCE_MOUSE, 0)
    }

    // ---- Steam's local pages -------------------------------------------------------------------

    private fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        val host = url.host ?: return null
        var path = (url.path ?: "/").trimStart('/')
        val local: String? = when {
            mapHost.isNotEmpty() && host == mapHost -> {
                var hit: String? = null
                for (r in routes) {
                    if (r.prefix.isNotEmpty() && path.startsWith(r.prefix)) {
                        hit = if (r.rewrite) r.path else {
                            val rest = path.substring(r.prefix.length)
                            if (r.ext.isNotEmpty() && !r.ext.split(',', ';', ' ').contains(rest.substringAfterLast('.', ""))) "" else r.path.trimEnd('/') + "/" + rest
                        }
                        break
                    }
                }
                if (path.isEmpty()) path = "index.html"
                hit ?: (mapDefault.trimEnd('/') + "/" + path)
            }
            domainMaps[host] != null -> domainMaps[host].orEmpty().trimEnd('/') + "/" + path.ifEmpty { "index.html" }
            else -> return null
        }
        val opened = if (local.isNullOrEmpty()) null else files.open(local)
        val headers = HashMap<String, String>().apply { put("Access-Control-Allow-Origin", "*"); put("Cache-Control", "no-cache") }
        if (opened == null && host == mapHost && path.startsWith(AVATARS)) avatarFromSteam(path.removePrefix(AVATARS))?.let { return it }
        if (opened == null) {
            log("local page missing: $url -> $local")
            return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, "".byteInputStream())
        }
        val mime = when (local!!.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html"; "js", "mjs" -> "application/javascript"; "css" -> "text/css"
            "json", "map" -> "application/json"; "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"; "svg" -> "image/svg+xml"; "webp" -> "image/webp"; "ico" -> "image/x-icon"
            "woff" -> "font/woff"; "woff2" -> "font/woff2"; "ttf" -> "font/ttf"; "otf" -> "font/otf"
            "mp4" -> "video/mp4"; "webm" -> "video/webm"; "mp3" -> "audio/mpeg"; "wav" -> "audio/wav"; "ogg" -> "audio/ogg"
            "wasm" -> "application/wasm"; "txt", "vdf" -> "text/plain"
            else -> "application/octet-stream"
        }
        val textual = mime.startsWith("text/") || mime.endsWith("javascript") || mime.endsWith("json")
        return WebResourceResponse(mime, if (textual) "utf-8" else null, 200, "OK", headers, opened.stream)
    }

    private var lastBack = 0L

    private fun frontWeb(): WebView? =
        popups.entries.filter { it.value.visibility == View.VISIBLE }.maxByOrNull { it.key }?.value ?: mainWeb

    /** Android key code -> Steam's controller button number (the page's own gamepad enum). */
    private fun padButton(keyCode: Int): Int = when (keyCode) {
        android.view.KeyEvent.KEYCODE_BUTTON_A -> 0
        android.view.KeyEvent.KEYCODE_BUTTON_B -> 1
        android.view.KeyEvent.KEYCODE_BUTTON_X -> 2
        android.view.KeyEvent.KEYCODE_BUTTON_Y -> 3
        android.view.KeyEvent.KEYCODE_DPAD_UP -> 20
        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 21
        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> 22
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> 23
        android.view.KeyEvent.KEYCODE_BUTTON_THUMBL -> 25
        android.view.KeyEvent.KEYCODE_BUTTON_L2 -> 28
        android.view.KeyEvent.KEYCODE_BUTTON_R2 -> 29
        android.view.KeyEvent.KEYCODE_BUTTON_L1 -> 30
        android.view.KeyEvent.KEYCODE_BUTTON_R1 -> 31
        android.view.KeyEvent.KEYCODE_BUTTON_SELECT -> 35
        android.view.KeyEvent.KEYCODE_BUTTON_START -> 36
        android.view.KeyEvent.KEYCODE_BUTTON_THUMBR -> 41
        else -> -1
    }

    private fun sendPad(button: Int, down: Boolean) {
        if (!glueReady) return
        if (down) focusFront()
        mainWeb?.evaluateJavascript("window.__bl&&__bl.pad(0,$button,${if (down) "true" else "false"})", null)
    }

    private fun fromPad(source: Int) =
        source and android.view.InputDevice.SOURCE_GAMEPAD == android.view.InputDevice.SOURCE_GAMEPAD ||
            source and android.view.InputDevice.SOURCE_JOYSTICK == android.view.InputDevice.SOURCE_JOYSTICK ||
            source and android.view.InputDevice.SOURCE_DPAD == android.view.InputDevice.SOURCE_DPAD

    /** Controller buttons go to Steam's page as controller input; Back opens the in-game menu. */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (menuOpen) {
            if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK || event.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_B) {
                if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) hideMenu()
                return true
            }
            if (event.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_MODE) return true
            val menuEvent = if (event.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_A) {
                android.view.KeyEvent(event.downTime, event.eventTime, event.action,
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER, event.repeatCount, event.metaState,
                    event.deviceId, event.scanCode, event.flags, event.source)
            } else event
            return super.dispatchKeyEvent(menuEvent)
        }
        val button = padButton(event.keyCode)
        if (button >= 0 && fromPad(event.source)) {
            if (event.repeatCount == 0 && (event.action == android.view.KeyEvent.ACTION_DOWN || event.action == android.view.KeyEvent.ACTION_UP))
                sendPad(button, event.action == android.view.KeyEvent.ACTION_DOWN)
            return true
        }
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_MODE) {
            // Short press = Steam menu (on release), held half a second = quick access menu.
            if (!glueReady) return true
            if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) modeHeld = false
                else if (!modeHeld && event.eventTime - event.downTime >= 500) {
                    modeHeld = true
                    sendSys(1)
                }
            } else if (event.action == android.view.KeyEvent.ACTION_UP && !modeHeld) {
                // Some pads send no repeats while held, so the release time decides too.
                val key = if (event.eventTime - event.downTime >= 500) 1 else 0
                sendSys(key)
            }
            return true
        }
        if (event.keyCode != android.view.KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) showMenu()
        return true
    }

    private var backHint: android.widget.Toast? = null

    private val stickHeld = BooleanArray(4)

    /** Left stick and the d-pad hat steer like Steam's left stick directions. */
    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        if (event.source and android.view.InputDevice.SOURCE_JOYSTICK == android.view.InputDevice.SOURCE_JOYSTICK &&
            event.action == android.view.MotionEvent.ACTION_MOVE) {
            val x = event.getAxisValue(android.view.MotionEvent.AXIS_X) + event.getAxisValue(android.view.MotionEvent.AXIS_HAT_X)
            val y = event.getAxisValue(android.view.MotionEvent.AXIS_Y) + event.getAxisValue(android.view.MotionEvent.AXIS_HAT_Y)
            val want = booleanArrayOf(y < -0.5f, y > 0.5f, x < -0.5f, x > 0.5f)
            for (k in 0..3) if (want[k] != stickHeld[k]) { stickHeld[k] = want[k]; sendPad(20 + k, want[k]) }
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        backHint?.cancel(); backHint = null
        hideSetup()
        hideBootAnimation()
        try { (getSystemService(INPUT_SERVICE) as android.hardware.input.InputManager).unregisterInputDeviceListener(padListener) } catch (_: Exception) {}
        device.stop()
        closeSteam()
        try { logFile?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val TAG = "BLSteam"
        const val DEFAULT_PORT = 57343
        const val EXTRA_PORT = "port"
        const val EXTRA_EXTERNAL = "external"
        private const val START_WAIT_MS = 120_000L
        /** After Steam's page closed: how long Steam may take to end before it is stopped. */
        private const val EXIT_WAIT_MS = 30_000L
        private const val AVATARS = "clientassets/avatars/"
        const val PREF_RETURN = "steam_client_return_after_game"

        const val CMD_BROWSER_CREATE = 3
        const val CMD_GET_COOKIES = 23
        const val CMD_JS_REGISTER_METHOD = 36
        const val CMD_POST_URL = 45
        const val CMD_SET_DOMAIN_MAPPING = 54
        const val CMD_SET_COOKIE = 56
        const val CMD_SET_LOCAL_FILE_MAPPING = 60
        const val CMD_PID_SHUTTING_DOWN = 62
        const val CMD_ACK_PID_SHUTTING_DOWN = 84
        const val CMD_BROWSER_CREATE_RESPONSE = 88
        const val CMD_BROWSER_READY = 90
        const val CMD_GET_COOKIES_RESPONSE = 100
    }
}
