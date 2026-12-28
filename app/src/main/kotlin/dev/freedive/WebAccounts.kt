package dev.freedive

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.os.Message
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Providers the user can sign in to on the web, each in its own isolated
 * WebView profile. This is account login only: it never powers Pip, which
 * still needs ChatGPT/OpenRouter sign-in or an API key. Cookies stay inside
 * each profile; nothing is imported, exported or rotated between accounts.
 */
internal enum class WebAccountProvider(
    val title: Int,
    val button: Int,
    val url: String,
    val profile: String,
    val inAppLogin: Boolean = true
) {
    MUSE(R.string.web_account_muse, R.id.web_account_muse, "https://muse.ai", "web_account_muse"),
    CHATGPT(R.string.web_account_chatgpt, R.id.web_account_chatgpt, "https://chatgpt.com", "web_account_chatgpt"),
    CLAUDE(R.string.web_account_claude, R.id.web_account_claude, "https://claude.ai", "web_account_claude"),
    // Google blocks sign-in inside embedded WebViews, so Gemini never opens
    // in-app; its URL is only for the open-in-browser path.
    GEMINI(R.string.web_account_gemini, R.id.web_account_gemini, "https://gemini.google.com",
        "web_account_gemini", inAppLogin = false),
    DEEPSEEK(R.string.web_account_deepseek, R.id.web_account_deepseek, "https://chat.deepseek.com",
        "web_account_deepseek"),
    GROK(R.string.web_account_grok, R.id.web_account_grok, "https://grok.com", "web_account_grok"),
    PERPLEXITY(R.string.web_account_perplexity, R.id.web_account_perplexity, "https://www.perplexity.ai",
        "web_account_perplexity"),
    KIMI(R.string.web_account_kimi, R.id.web_account_kimi, "https://kimi.ai", "web_account_kimi");

    companion object {
        fun named(name: String?) = entries.firstOrNull { it.name == name }
    }
}

internal enum class WebAccountAction { OPEN_LOGIN, BLOCKED_IN_APP, PROFILES_UNSUPPORTED }

/**
 * Without multi-profile support there is no safe fallback: a shared profile
 * would mix accounts, so sign-in stays disabled and the reason is shown.
 */
internal fun webAccountAction(provider: WebAccountProvider, multiProfileSupported: Boolean) = when {
    !provider.inAppLogin -> WebAccountAction.BLOCKED_IN_APP
    !multiProfileSupported -> WebAccountAction.PROFILES_UNSUPPORTED
    else -> WebAccountAction.OPEN_LOGIN
}

internal fun multiProfileSupported() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

/**
 * Isolated web sign-in page. FLAG_SECURE keeps it out of screenshots,
 * recordings and the recents thumbnail, the Pip overlay is hidden, and the
 * WebView is removed from the accessibility tree so the agent cannot read
 * the login page. Passwords are never saved by the app.
 */
class WebAccountLogin : PipSettingsPage() {
    private var web: WebView? = null
    private val popups = mutableListOf<WebView>()
    private var profile: androidx.webkit.Profile? = null

    override fun onCreate(state: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(state)
        ControlService.connected?.hide()
        val provider = WebAccountProvider.named(intent.getStringExtra(EXTRA_PROVIDER))
        if (provider == null) return finish()
        when (webAccountAction(provider, multiProfileSupported())) {
            WebAccountAction.OPEN_LOGIN -> showLogin(provider)
            WebAccountAction.BLOCKED_IN_APP -> showMessage(provider, R.string.web_account_gemini_blocked)
            WebAccountAction.PROFILES_UNSUPPORTED -> showMessage(provider, R.string.web_account_unsupported)
        }
    }

    override fun onResume() {
        super.onResume()
        ControlService.connected?.hide()
    }

    private fun showMessage(provider: WebAccountProvider, message: Int): Unit = with(ControlViews(this)) {
        setContentView(page {
            header(provider.title) { finish() }
            line(label(message), 24)
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun showLogin(provider: WebAccountProvider): Unit = with(ControlViews(this)) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            return showMessage(provider, R.string.web_account_unsupported)
        }
        val profile = ProfileStore.getInstance().getOrCreateProfile(provider.profile)
        this@WebAccountLogin.profile = profile
        val view = WebView(this@WebAccountLogin)
        // Assign this provider's isolated profile before the WebView loads
        // anything, so its cookies and storage never mix with another account.
        WebViewCompat.setProfile(view, provider.profile)
        if (WebViewCompat.getProfile(view).name != provider.profile) {
            // Fail closed: never load a login page in the wrong profile.
            view.destroy()
            return showMessage(provider, R.string.web_account_unsupported)
        }
        view.id = R.id.web_account_page
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            savePassword = false
            saveFormData = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
        }
        view.webChromeClient = object : WebChromeClient() {
            // Login pages never get mic/camera or location from the app.
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onGeolocationPermissionsShowPrompt(
                origin: String, callback: GeolocationPermissions.Callback
            ) = callback.invoke(origin, false, false)

            override fun onCreateWindow(
                parent: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message
            ): Boolean {
                // Sign-in popups must stay in this provider's profile too,
                // otherwise the popup would land in the default profile.
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return false
                val child = WebView(this@WebAccountLogin)
                WebViewCompat.setProfile(child, provider.profile)
                if (WebViewCompat.getProfile(child).name != provider.profile) {
                    child.destroy()
                    return false
                }
                child.importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                child.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    savePassword = false
                    saveFormData = false
                    allowFileAccess = false
                    allowContentAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                }
                profile.cookieManager.setAcceptThirdPartyCookies(child, true)
                child.webViewClient = loginClient(provider, profile)
                val parentLayout = parent.parent as? ViewGroup
                val transport = resultMsg.obj as? WebView.WebViewTransport
                if (parentLayout == null || transport == null) {
                    child.destroy()
                    return false
                }
                popups.add(child)
                parentLayout.addView(child, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                transport.webView = child
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                if (popups.remove(window)) {
                    (window.parent as? ViewGroup)?.removeView(window)
                    window.stopLoading()
                    window.webViewClient = WebViewClient()
                    window.destroy()
                }
            }
        }
        // Cookies live only in this provider's profile. Third-party cookies
        // stay enabled inside that profile because provider sign-in flows
        // (for example Google SSO) break without them.
        profile.cookieManager.setAcceptCookie(true)
        profile.cookieManager.setAcceptThirdPartyCookies(view, true)
        view.webViewClient = loginClient(provider, profile)
        web = view
        val root = column().apply {
            setBackgroundColor(ink)
            setOnApplyWindowInsetsListener { window, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                window.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            val margin = pageMargin()
            val head = column().apply { setPadding(margin, dp(14), margin, dp(10)) }
            head.header(provider.title) { finish() }
            head.line(label(R.string.web_account_login_note, 14), 10)
            addView(head, MATCH_PARENT, WRAP_CONTENT)
            addView(view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        view.loadUrl(provider.url)
    }

    private fun loginClient(
        provider: WebAccountProvider, profile: androidx.webkit.Profile
    ) = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Only https stays inside the isolated login page; every other
            // scheme (http, intent, file, data, javascript, market) is blocked
            // so the session cannot leak into another app or profile.
            return request.url.scheme != "https"
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                profile.cookieManager.flush()
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            popups.remove(view)
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            if (web === view) {
                web = null
                if (!isFinishing && !isDestroyed) {
                    showMessage(provider, R.string.web_account_unsupported)
                }
            }
            return true
        }
    }

    override fun onPause() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            profile?.cookieManager?.flush()
        }
        super.onPause()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        val view = web
        if (view != null && view.canGoBack()) view.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        // Destroy the view only; the profile keeps the sign-in for next time.
        popups.forEach { child ->
            (child.parent as? ViewGroup)?.removeView(child)
            child.stopLoading()
            child.webViewClient = WebViewClient()
            child.destroy()
        }
        popups.clear()
        web?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.webViewClient = WebViewClient()
            view.destroy()
        }
        web = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PROVIDER = "web_account_provider"

        internal fun intent(context: Context, provider: WebAccountProvider) =
            Intent(context, WebAccountLogin::class.java).putExtra(EXTRA_PROVIDER, provider.name)
    }
}
