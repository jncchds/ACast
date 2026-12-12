package ua.pp.chds.acast

import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Switches the browser between sites' mobile and desktop versions by changing the user agent.
 * The device's own kind (mobile on phones, desktop on most tablets) keeps the WebView's original user agent.
 */
class SiteMode(private val web: WebView) {
    private val defaultAgent: String = WebSettings.getDefaultUserAgent(web.context)
    private val defaultMetadata: UserAgentMetadata? =
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            WebSettingsCompat.getUserAgentMetadata(web.settings)
        } else {
            null
        }
    private val nativeDesktop = !defaultAgent.contains("Mobile")
    private val prefs = web.context.getSharedPreferences("browser", 0)
    private var viewportScript: ScriptHandler? = null

    val isDesktop get() = prefs.getBoolean(KEY, nativeDesktop)

    /** Apply the saved choice. Call before loading the first page. */
    fun apply() {
        val desktop = isDesktop
        val native = desktop == nativeDesktop
        // Reduced user agents, the form Chrome itself sends.
        val chrome = Regex("""Chrome/(\d+)""").find(defaultAgent)?.groupValues?.get(1) ?: "130"
        val (platform, mobile) = if (desktop) "X11; Linux x86_64" to "" else "Linux; Android 10; K" to "Mobile "
        web.settings.apply {
            userAgentString = if (native) {
                null // the default
            } else {
                "Mozilla/5.0 ($platform) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chrome.0.0.0 ${mobile}Safari/537.36"
            }
            useWideViewPort = desktop
            loadWithOverviewMode = desktop
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        // The same answer in the Sec-CH-UA-* headers, which many sites trust over the user agent.
        defaultMetadata?.let {
            val metadata = if (native) {
                it
            } else {
                UserAgentMetadata.Builder(it).setMobile(!desktop).setPlatform(if (desktop) "Linux" else "Android").build()
            }
            WebSettingsCompat.setUserAgentMetadata(web.settings, metadata)
        }

        viewportScript?.remove()
        viewportScript = null
        if (desktop && !nativeDesktop && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            viewportScript = WebViewCompat.addDocumentStartJavaScript(web, WIDE_VIEWPORT, setOf("*"))
        }
    }

    fun setDesktop(desktop: Boolean) {
        if (desktop == isDesktop) return
        prefs.edit().putBoolean(KEY, desktop).apply()
        apply()
        val url = web.url ?: return
        // A site that sent us to its other version (m.example.com) needs the address we first asked for.
        val original = web.originalUrl
        if (original != null && hostOf(original) != hostOf(url)) web.loadUrl(original) else web.reload()
    }

    private fun hostOf(url: String) = android.net.Uri.parse(url).host

    private companion object {
        const val KEY = "desktop_site"

        /** Responsive sites choose their layout by width, so give the page a desktop-sized one. */
        const val WIDE_VIEWPORT = """
            if (window === window.top) document.addEventListener('DOMContentLoaded', () => {
              let m = document.querySelector('meta[name="viewport"]');
              if (!m) { m = document.createElement('meta'); m.name = 'viewport'; document.head.append(m); }
              m.content = 'width=1100';
            });
        """
    }
}
