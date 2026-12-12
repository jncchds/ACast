package ua.pp.chds.acast

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Patterns
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.mediarouter.app.MediaRouteButton
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import org.json.JSONObject

/**
 * A small browser whose pages get ACast's cast buttons (the shared web core, injected into every frame),
 * plus a panel for streams handed over directly (Share → ACast, the bookmarklet's acast:// intent).
 */
class MainActivity : AppCompatActivity(), Dlna.Listener, WebScreens.Listener {

    private lateinit var web: WebView
    private lateinit var urlField: EditText
    private lateinit var progress: LinearProgressIndicator
    private lateinit var caster: Caster
    private lateinit var siteMode: SiteMode
    private lateinit var playerBar: PlayerBar

    /** Refreshes the open "Where to play?" dialog when another TV turns up. */
    private var refreshPicker: (() -> Unit)? = null
    private val screenDialog by lazy { ScreenDialog(this) }
    private val prefs by lazy { getSharedPreferences("browser", MODE_PRIVATE) }

    private lateinit var panel: View
    private lateinit var panelTitle: TextView
    private lateinit var panelSource: TextView
    private lateinit var panelUrl: TextView
    private lateinit var panelStatus: TextView
    private lateinit var panelCast: Button
    private lateinit var panelOpen: Button
    private var panelRequest: CastRequest? = null

    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    /** Reply channel to the top frame's script, for manifests seen by [WebViewClient.shouldInterceptRequest]. */
    private var mainFrameProxy: JavaScriptReplyProxy? = null

    /** Pages may only cast right after the user touched the page, so ads/iframes can't hijack the TV. */
    private var lastTouch = 0L

    private var injectAfterLoad = false
    private val pageScript by lazy { assets.open("acast-page.js").bufferedReader().use { it.readText() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)
        urlField = findViewById(R.id.url)
        progress = findViewById(R.id.progress)
        panel = findViewById(R.id.cast_panel)
        panelTitle = findViewById(R.id.panel_title)
        panelSource = findViewById(R.id.panel_source)
        panelUrl = findViewById(R.id.panel_url)
        panelStatus = findViewById(R.id.panel_status)
        panelCast = findViewById(R.id.panel_cast)
        panelOpen = findViewById(R.id.panel_open)

        PhoneRelay.init(this)
        val routeButton = findViewById<MediaRouteButton>(R.id.cast_button)
        caster = Caster(this, routeButton)
        if (caster.isAvailable) CastButtonFactory.setUpMediaRouteButton(applicationContext, routeButton)
        else routeButton.visibility = View.GONE

        playerBar = PlayerBar(findViewById(R.id.dlna_bar))
        setUpWebView()
        setUpUrlField()
        setUpMenu()
        setUpPanel()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        // A restored page wins over the intent, which is the one that first opened the app (an old share, say).
        val restored = savedInstanceState != null && web.restoreState(savedInstanceState) != null
        if (!restored && !handleIntent(intent)) {
            // Coming back from the media notification after Android closed the app: reopen the last page.
            val last = if (intent.getBooleanExtra(EXTRA_RETURN, false)) prefs.getString(KEY_LAST_URL, null) else null
            loadUrl(last ?: BuildConfig.START_URL)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        caster.start()
        PhoneRelay.onAppVisible(true)
        WebScreens.listener = this
        Dlna.listener = this
        Dlna.scan()
    }

    override fun onStop() {
        caster.stop()
        Dlna.listener = null
        WebScreens.listener = null
        PhoneRelay.onAppVisible(false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    // region Intents

    /** @return true when the intent opened something (a page or the cast panel). */
    private fun handleIntent(intent: Intent?): Boolean {
        intent ?: return false
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return false
                val url = firstUrl(text) ?: run {
                    toast(getString(R.string.status_no_app))
                    return false
                }
                val direct = CastRequest.fromDirectUrl(url, intent.getStringExtra(Intent.EXTRA_SUBJECT))
                if (direct != null) showPanel(direct) else loadUrl(url)
                return true
            }
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return false
                if (data.scheme != "acast") return false
                // The ACast TV page's QR code, scanned with another app.
                if (data.host == "pair") {
                    if (web.url == null) loadUrl(BuildConfig.START_URL)
                    screenDialog.pair(intent.getStringExtra("link") ?: data.toString())
                    return true
                }
                // From the bookmarklet (S.req extra) or a plain acast://cast#<json> link.
                val json = intent.getStringExtra("req") ?: data.fragment
                val req = CastRequest.fromJson(json) ?: return false
                showPanel(req)
                return true
            }
        }
        return false
    }

    private fun firstUrl(text: String): String? {
        val m = Patterns.WEB_URL.matcher(text)
        while (m.find()) {
            val candidate = m.group()
            if (candidate.startsWith("http://", true) || candidate.startsWith("https://", true)) return candidate
        }
        return null
    }

    // endregion

    // region Where to play

    /** Send a video to the TV in use; ask when there is a choice. */
    private fun cast(req: CastRequest, done: (Result<String>) -> Unit) {
        askForNotifications()
        when {
            WebScreens.target != null || Dlna.target != null -> playOn(WebScreens.target ?: Dlna.target, req, done)
            caster.isConnected || (caster.isAvailable && Dlna.devices.isEmpty() && WebScreens.screens.isEmpty()) -> caster.cast(req, done)
            else -> pickTv(onCancel = { done(Result.failure(Exception("Cancelled."))) }) { tv -> playOn(tv, req, done) }
        }
    }

    /** [tv] null = Chromecast. */
    private fun playOn(tv: Tv?, req: CastRequest, done: (Result<String>) -> Unit) {
        when (tv) {
            is DlnaDevice -> {
                WebScreens.target = null
                playOnDlna(tv, req, done)
            }
            is WebScreen -> {
                Dlna.target = null
                val result = runCatching { WebScreens.play(tv, req) }
                if (result.getOrDefault(false)) done(Result.success(getString(R.string.dlna_sent, tv.name)))
                else done(Result.failure(Exception(result.exceptionOrNull()?.message ?: getString(R.string.dlna_unreachable, tv.name))))
            }
            else -> caster.cast(req, done)
        }
    }

    /** Android 13+: without it, the "playing through this phone" notification with its Stop button stays hidden. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33 || prefs.getBoolean(KEY_ASKED, false)) return
        prefs.edit().putBoolean(KEY_ASKED, true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    private fun playOnDlna(device: DlnaDevice, req: CastRequest, done: (Result<String>) -> Unit) {
        Dlna.play(device, req) { result ->
            done(
                result.fold(
                    { Result.success(getString(R.string.dlna_sent, device.name)) },
                    { e ->
                        val text = if (e is DlnaError) getString(R.string.status_load_failed, e.message) else getString(R.string.dlna_unreachable, device.name)
                        Result.failure(Exception(text))
                    },
                ),
            )
        }
    }

    /** List the DLNA TVs and other screens, adding new ones as they turn up. [onPick] gets null for Chromecast. */
    private fun pickTv(onCancel: () -> Unit = {}, onPick: (Tv?) -> Unit) {
        val rows = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        var shown = emptyList<Tv>()
        val first = if (caster.isAvailable) 1 else 0
        val refresh = {
            shown = WebScreens.screens + Dlna.devices
            rows.clear()
            if (caster.isAvailable) rows.add(getString(R.string.dlna_chromecast))
            rows.addAll(shown.map { if (it is WebScreen) "${it.name} · ${it.address}" else it.name })
            rows.add(getString(R.string.screen_add))
            if (Dlna.devices.isEmpty()) rows.add(getString(R.string.dlna_searching))
        }
        refresh()
        val dialog: AlertDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dlna_pick_title)
            .setAdapter(rows, null)
            .setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
            .setOnCancelListener { onCancel() }
            .setOnDismissListener { refreshPicker = null }
            .show()
        // Set here rather than in the builder, so tapping "Looking for…" doesn't close the dialog.
        dialog.listView.setOnItemClickListener { _, _, position, _ ->
            val device = shown.getOrNull(position - first)
            if (device == null && position >= first) {
                if (position - first == shown.size) {
                    dialog.dismiss()
                    screenDialog.show(onCancel, onPick)
                }
                return@setOnItemClickListener
            }
            dialog.dismiss()
            onPick(device)
        }
        refreshPicker = refresh
        Dlna.scan()
    }

    override fun onDevices() {
        refreshPicker?.invoke()
    }

    override fun onScreens() {
        refreshPicker?.invoke()
        screenDialog.onScreens()
    }

    override fun onState(state: TvState?) = showPlayer()

    override fun onScreenState(state: TvState?) = showPlayer()

    /** The bar follows the TV in use when both a DLNA TV and another screen play. */
    private fun showPlayer() {
        val screenFirst = Dlna.state == null || (WebScreens.state != null && WebScreens.target != null)
        if (screenFirst) playerBar.show(WebScreens.state, WebScreens) else playerBar.show(Dlna.state, Dlna)
    }

    override fun onScreenProblem(text: String?, screen: WebScreen) =
        toast(if (text == null) getString(R.string.dlna_lost, screen.name) else getString(R.string.screen_failed, screen.name, text))

    override fun onProblem(problem: Dlna.Problem, device: DlnaDevice) {
        val text = if (problem == Dlna.Problem.LOST) R.string.dlna_lost else R.string.dlna_not_playable
        toast(getString(text, device.name))
    }

    // endregion

    // region Cast panel

    private fun setUpPanel() {
        findViewById<Button>(R.id.panel_dismiss).setOnClickListener { panel.visibility = View.GONE }
        panelOpen.setOnClickListener {
            panelRequest?.pageUrl?.let { loadUrl(it) }
            panel.visibility = View.GONE
        }
        panelCast.setOnClickListener {
            val req = panelRequest ?: return@setOnClickListener
            panelCast.isEnabled = false
            setPanelStatus(getString(R.string.status_connecting))
            cast(req) { result ->
                panelCast.isEnabled = true
                setPanelStatus(result.fold({ it }, { it.message?.takeIf { m -> m != "Cancelled." } }))
            }
        }
    }

    private fun showPanel(req: CastRequest) {
        panelRequest = req
        panelTitle.text = req.title
        val host = req.pageUrl?.let { Uri.parse(it).host }
        panelSource.text = listOfNotNull(req.kind.uppercase(), host?.let { getString(R.string.cast_panel_from, it) }).joinToString(" · ")
        panelUrl.text = req.url
        panelOpen.visibility = if (req.pageUrl != null) View.VISIBLE else View.GONE
        setPanelStatus(null)
        panel.visibility = View.VISIBLE
    }

    private fun setPanelStatus(text: String?) {
        panelStatus.text = text
        panelStatus.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // endregion

    // region Browser

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun setUpWebView() {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP) lastTouch = SystemClock.elapsedRealtime()
            false
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, BRIDGE_NAME, setOf("*"), ::onPageMessage)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, pageScript, setOf("*"))
        } else {
            injectAfterLoad = true // older WebView: top frame only, after load
        }

        siteMode = SiteMode(web).apply { apply() }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                return when (uri.scheme?.lowercase()) {
                    "http", "https" -> false
                    "intent" -> {
                        openIntentUri(uri.toString())
                        true
                    }
                    else -> {
                        openExternal(Intent(Intent.ACTION_VIEW, uri))
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                mainFrameProxy = null
                if (!urlField.hasFocus()) urlField.setText(url)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // Also called when a page changes its address without loading.
                if (!urlField.hasFocus()) urlField.setText(url)
                if (url.startsWith("http")) prefs.edit().putString(KEY_LAST_URL, url).apply()
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (injectAfterLoad) view.evaluateJavascript(pageScript, null)
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // Sees every request, including ones from workers that the page hooks can't see. Observe only.
                val url = request.url.toString()
                if (request.method == "GET") PhoneRelay.note(request.url, request.requestHeaders)
                val kind = CastRequest.classify(url)
                if (kind == "hls" || kind == "dash") {
                    val msg = JSONObject().put("type", "manifest").put("url", url).put("kind", kind).toString()
                    runOnUiThread { mainFrameProxy?.postMessage(msg) }
                }
                return null
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
                progress.setProgressCompat(newProgress, true)
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) = enterFullscreen(view, callback)
            override fun onHideCustomView() = exitFullscreen()
        }
    }

    private fun onPageMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy,
    ) {
        val msg = try {
            JSONObject(message.data ?: return)
        } catch (_: Exception) {
            return
        }
        when (msg.optString("type")) {
            "hello" -> if (isMainFrame) mainFrameProxy = replyProxy
            "cast" -> {
                val id = msg.optInt("id")
                fun reply(ok: Boolean, text: String) = replyProxy.postMessage(
                    JSONObject().put("type", "result").put("id", id).put("ok", ok).put("message", text).toString(),
                )
                if (SystemClock.elapsedRealtime() - lastTouch > USER_ACTION_WINDOW_MS) {
                    reply(false, "Cancelled.")
                    return
                }
                val req = msg.optJSONObject("req")?.let { CastRequest.fromJson(it) }
                    ?: return reply(false, "Invalid cast request.")
                cast(req) { result -> result.fold({ reply(true, it) }, { reply(false, it.message ?: "Cast failed.") }) }
            }
        }
    }

    private fun setUpMenu() {
        findViewById<ImageButton>(R.id.menu_button).setOnClickListener { button ->
            PopupMenu(this, button).apply {
                menu.add(R.string.menu_desktop_site).apply {
                    isCheckable = true
                    isChecked = siteMode.isDesktop
                    setOnMenuItemClickListener {
                        siteMode.setDesktop(!siteMode.isDesktop)
                        true
                    }
                }
                menu.add(R.string.menu_dlna).setOnMenuItemClickListener {
                    pickTv { tv ->
                        Dlna.target = tv as? DlnaDevice
                        WebScreens.target = tv as? WebScreen
                        if (tv != null) toast(getString(R.string.dlna_chosen, tv.name))
                        else findViewById<MediaRouteButton>(R.id.cast_button).showDialog()
                    }
                    true
                }
                menu.add(R.string.menu_screen).setOnMenuItemClickListener {
                    screenDialog.show { tv ->
                        Dlna.target = null
                        WebScreens.target = tv as? WebScreen
                        if (tv != null) toast(getString(R.string.dlna_chosen, tv.name))
                    }
                    true
                }
                menu.add(R.string.menu_relay).apply {
                    isCheckable = true
                    isChecked = PhoneRelay.always
                    setOnMenuItemClickListener {
                        PhoneRelay.always = !PhoneRelay.always
                        true
                    }
                }
            }.show()
        }
    }

    private fun setUpUrlField() {
        urlField.setOnEditorActionListener { v, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                loadUrl(toUrl(v.text.toString()))
                v.clearFocus()
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)
                true
            } else {
                false
            }
        }
    }

    private fun toUrl(input: String): String {
        val text = input.trim()
        if (Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE).containsMatchIn(text)) return text
        if (!text.contains(' ') && text.contains('.')) return "https://$text"
        return "https://www.google.com/search?q=" + Uri.encode(text)
    }

    private fun loadUrl(url: String) {
        panel.visibility = View.GONE
        urlField.setText(url)
        web.loadUrl(url)
    }

    private fun goBack() {
        when {
            fullscreenView != null -> exitFullscreen()
            panel.visibility == View.VISIBLE -> panel.visibility = View.GONE
            web.canGoBack() -> web.goBack()
            else -> moveTaskToBack(true) // keep the page, so the media notification can return to it
        }
    }

    private fun openIntentUri(uri: String) {
        val intent = try {
            Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
        } catch (_: Exception) {
            return
        }
        // Our own hand-off (e.g. the bookmarklet on a page opened here): handle it in place.
        if (intent.`package` == packageName || intent.data?.scheme == "acast") {
            intent.data = intent.data ?: Uri.parse("acast://cast")
            intent.action = Intent.ACTION_VIEW
            handleIntent(intent)
            return
        }
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            intent.getStringExtra("browser_fallback_url")?.let { loadUrl(it) }
        }
    }

    private fun openExternal(intent: Intent) {
        try {
            startActivity(intent.addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.status_no_app))
        }
    }

    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreenView != null) {
            callback.onCustomViewHidden()
            return
        }
        fullscreenView = view
        fullscreenCallback = callback
        (window.decorView as FrameLayout).addView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun exitFullscreen() {
        val view = fullscreenView ?: return
        (window.decorView as FrameLayout).removeView(view)
        fullscreenView = null
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    // endregion

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        /** Set by [ReturnActivity]: show the page the user left, not the start page. */
        const val EXTRA_RETURN = "ua.pp.chds.acast.RETURN"

        /** Must match the WebMessageListener name the page script expects (core/hosts/android.ts). */
        private const val BRIDGE_NAME = "ACastNative"
        private const val KEY_ASKED = "asked_notifications"
        private const val KEY_LAST_URL = "last_url"
        private const val USER_ACTION_WINDOW_MS = 5_000L
    }
}
