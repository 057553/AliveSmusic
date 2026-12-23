package btm.m.auraplayer.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.data.QqSession
import btm.m.auraplayer.data.WebViewCookies
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController

/** Hosts NetEase's official HTTPS login WebView outside Compose Backdrop offscreen layers. */
class OfficialLoginActivity : ComponentActivity() {
    companion object {
        const val EXTRA_CLEAR_COOKIES = "clear_cookies"
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_PROVIDER = "provider"
        private const val LOGIN_URL = "https://music.163.com/login"
        private const val QQ_LOGIN_URL = "https://y.qq.com/n/ryqq/profile"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val DESKTOP_HEADERS = mapOf(
            "Sec-CH-UA" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"",
            "Sec-CH-UA-Mobile" to "?0",
            "Sec-CH-UA-Platform" to "\"Windows\"",
        )
        private const val FORCE_DESKTOP_JS = """
            (function() {
              try {
                var def = function(obj, prop, val) {
                  try { Object.defineProperty(obj, prop, { get: function(){ return val; }, configurable: true }); } catch(e) {}
                };
                var ua = '$DESKTOP_UA';
                def(Navigator.prototype, 'userAgent', ua);
                def(Navigator.prototype, 'appVersion', ua.replace('Mozilla/', ''));
                def(Navigator.prototype, 'platform', 'Win32');
                def(Navigator.prototype, 'maxTouchPoints', 0);
                def(Navigator.prototype, 'userAgentData', {
                  brands: [{brand:'Chromium',version:'131'},{brand:'Not_A Brand',version:'24'}],
                  mobile: false,
                  platform: 'Windows',
                  getHighEntropyValues: function(){ return Promise.resolve({platform:'Windows',mobile:false,architecture:'x86',bitness:'64'}); }
                });
                def(Screen.prototype, 'width', 1920);
                def(Screen.prototype, 'height', 1080);
                def(Screen.prototype, 'availWidth', 1920);
                def(Screen.prototype, 'availHeight', 1040);
                if ('ontouchstart' in window) { try { delete window.ontouchstart; } catch(e) {} }
                var origMM = window.matchMedia;
                if (origMM) {
                  window.matchMedia = function(q) {
                    if (/pointer\s*:\s*coarse|hover\s*:\s*none/i.test(q)) {
                      return { matches: false, media: q, onchange: null, addListener: function(){}, removeListener: function(){}, addEventListener: function(){}, removeEventListener: function(){}, dispatchEvent: function(){ return false; } };
                    }
                    return origMM.call(window, q);
                  };
                }
                if (location.hostname === 'y.qq.com' || location.hostname === 'music.163.com') {
                  var applyViewport = function() {
                    var head = document.head || document.documentElement;
                    if (!head) return;
                    var vp = document.querySelector('meta[name="viewport"]');
                    if (!vp) { vp = document.createElement('meta'); vp.name = 'viewport'; head.appendChild(vp); }
                    vp.content = 'width=1280, initial-scale=0.32, minimum-scale=0.2, maximum-scale=3.0, user-scalable=yes';
                    if (!document.getElementById('aura-force-desktop-style')) {
                      var s = document.createElement('style');
                      s.id = 'aura-force-desktop-style';
                      s.textContent = 'html,body{min-width:1280px !important;overflow-x:auto !important;}';
                      head.appendChild(s);
                    }
                  };
                  applyViewport();
                  document.addEventListener('DOMContentLoaded', applyViewport, { once: true });
                }
              } catch(e) {}
            })();
        """
        private val SESSION_COOKIE_KEYS = setOf("MUSIC_U", "__csrf", "MUSIC_A", "NMTID")

        fun createIntent(context: Context, clearCookies: Boolean, provider: String = "netease"): Intent =
            Intent(context, OfficialLoginActivity::class.java)
                .putExtra(EXTRA_CLEAR_COOKIES, clearCookies)
                .putExtra(EXTRA_PROVIDER, provider)
    }

    private var webView: WebView? = null
    private var submitted = false
    private var isQq = false
    private val failedState = mutableStateOf(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        isQq = intent.getStringExtra(EXTRA_PROVIDER) == "qq"
        val loginUrl = if (isQq) QQ_LOGIN_URL else LOGIN_URL
        val app = application as AuraApplication
        val auraSettings = app.settings.value

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }

        val header = ComposeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setContent {
                ProvideAuraAppTheme(
                    settings = auraSettings,
                    previewColor = app.settings.previewColor,
                ) {
                    var failed by failedState
                    val surface = MiuixTheme.colorScheme.surface
                    val lightSurface = surface.luminance() >= 0.5f
                    SideEffect {
                        root.setBackgroundColor(surface.toArgb())
                        WindowCompat.getInsetsController(window, window.decorView).apply {
                            isAppearanceLightStatusBars = lightSurface
                            isAppearanceLightNavigationBars = lightSurface
                        }
                    }
                    Column(Modifier.fillMaxWidth().background(surface).statusBarsPadding()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { finish() }) {
                                Icon(
                                    imageVector = MiuixIcons.Symbol.ChevronBackward.toImageVector(),
                                    contentDescription = tr("back", "返回"),
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                            Spacer(Modifier.size(8.dp))
                            Text(
                                text = if (isQq) tr("qq_official_login", "QQ音乐官方登录") else tr("official_login", "网易云音乐官方登录"),
                                style = MiuixTheme.textStyles.title4,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = if (isQq) {
                                tr("qq_login_page_hint", "使用手机 QQ 扫码授权，或切换账号密码登录；二维码偏小可点底部「放大」")
                            } else {
                                tr("netease_login_page_hint", "使用网易云音乐 App 扫码登录；完成后会自动返回")
                            },
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        if (failed) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = tr("official_page_failed", "登录页加载失败，请检查网络后重试"),
                                    style = MiuixTheme.textStyles.body2,
                                    modifier = Modifier.weight(1f),
                                )
                                GlassDialogButton({
                                    failed = false
                                    webView?.reload()
                                }) {
                                    Text(tr("retry", "重试"))
                                }
                            }
                        }
                    }
                }
            }
        }

        val view = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            this.settings.javaScriptEnabled = true
            this.settings.domStorageEnabled = true
            this.settings.allowFileAccess = false
            this.settings.allowContentAccess = false
            this.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            this.settings.userAgentString = DESKTOP_UA
            this.settings.useWideViewPort = true
            this.settings.loadWithOverviewMode = true
            this.settings.setSupportZoom(true)
            this.settings.builtInZoomControls = true
            this.settings.displayZoomControls = false
            setInitialScale(0)
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, isQq)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url
                    if (url.scheme != "https") return true
                    val host = url.host.orEmpty()
                    val path = url.path.orEmpty()
                    if (isQq && request.isForMainFrame &&
                        (host == "i.y.qq.com" || (host == "y.qq.com" && (path.startsWith("/m/") || path.startsWith("/n2/m/"))))
                    ) {
                        view.loadUrl(QQ_LOGIN_URL, DESKTOP_HEADERS)
                        return true
                    }
                    if (!isQq && request.isForMainFrame &&
                        ((host == "music.163.com" && (path == "/m" || path.startsWith("/m/"))) || host == "y.music.163.com")
                    ) {
                        view.loadUrl(LOGIN_URL, DESKTOP_HEADERS)
                        return true
                    }
                    val allowed = if (isQq) {
                        host == "qq.com" || host.endsWith(".qq.com") || host == "open.weixin.qq.com"
                    } else {
                        host == "music.163.com" || host.endsWith(".163.com")
                    }
                    return !allowed
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    view.evaluateJavascript(FORCE_DESKTOP_JS, null)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) failedState.value = true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript(FORCE_DESKTOP_JS, null)
                    checkLoginCookie()
                }
            }
        }
        webView = view

        // 登录页是桌面版布局，手机上二维码和按钮都偏小；给一组不改变页面布局的缩放/刷新按钮，
        // 再给 QQ 一个「我已登录」的兜底，避免页面跳走后检测不到登录态。
        val footer = ComposeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            setContent {
                ProvideAuraAppTheme(
                    settings = auraSettings,
                    previewColor = app.settings.previewColor,
                ) {
                    val surface = MiuixTheme.colorScheme.surface
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(surface)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LoginToolButton(tr("zoom_out", "缩小")) { view.zoomOut() }
                        LoginToolButton(tr("zoom_in", "放大")) { view.zoomIn() }
                        LoginToolButton(tr("refresh", "刷新")) { view.reload() }
                        Spacer(Modifier.weight(1f))
                        LoginToolButton(tr("login_done", "我已登录，返回"), primary = true) {
                            completeManually()
                        }
                    }
                }
            }
        }

        root.addView(header)
        root.addView(view)
        root.addView(footer)
        setContentView(root)

        fun loadLogin() {
            view.loadUrl(loginUrl, DESKTOP_HEADERS)
        }
        val clearCookies = intent.getBooleanExtra(EXTRA_CLEAR_COOKIES, false)
        if (clearCookies) {
            // 只清当前音源，另一个音源的网页登录态保留下来（以前这里会 removeAllCookies）。
            WebViewCookies.clear(if (isQq) "qq" else "netease")
            mainHandler.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                val stillLoggedIn = if (isQq) {
                    QqSession(collectQqCookie()).hasCredentials
                } else {
                    collectNeteaseCookie().split(';').any { it.trim().startsWith("MUSIC_U=") }
                }
                if (stillLoggedIn) {
                    // 少数机型上按域名清不掉（HttpOnly 等），退回全清保证能换来新账号。
                    CookieManager.getInstance().removeAllCookies {
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) loadLogin()
                        }
                    }
                } else {
                    loadLogin()
                }
            }, 200L)
        } else {
            loadLogin()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (!submitted) {
                    checkLoginCookie()
                    delay(1200)
                }
            }
        }
    }

    private fun checkLoginCookie() {
        if (submitted) return
        if (isQq) {
            val page = webView?.url?.let(android.net.Uri::parse)
            val host = page?.host.orEmpty()
            if (!host.endsWith("qq.com")) return
            // 还停在登录/授权页时不要急着回传，避免把上一次的旧票据当成这次登录的结果。
            val url = webView?.url.orEmpty()
            if (url.contains("ptlogin", ignoreCase = true) || url.contains("/login", ignoreCase = true)) return
            val cookie = collectQqCookie()
            if (QqSession(cookie).hasCredentials) finishWithCookie(cookie)
            return
        }
        val cookie = collectNeteaseCookie()
        if (cookie.isNotBlank() && cookie.split(';').any { it.trim().startsWith("MUSIC_U=") }) {
            finishWithCookie(cookie)
        }
    }

    private fun collectQqCookie(): String = QqSession.loginCookie(
        listOf("https://y.qq.com", "https://u.y.qq.com", "https://c.y.qq.com").map { origin ->
            CookieManager.getInstance().getCookie(origin).orEmpty()
        },
    )

    private fun collectNeteaseCookie(): String {
        val rawCookies = CookieManager.getInstance().getCookie("https://music.163.com").orEmpty()
            .split(';')
            .map { it.trim() }
            .filter { it.substringBefore('=') in SESSION_COOKIE_KEYS && it.substringAfter('=', "").isNotBlank() }
        val hasMusicU = rawCookies.any { it.substringBefore('=') == "MUSIC_U" }
        return (if (hasMusicU) rawCookies.filterNot { it.substringBefore('=') == "MUSIC_A" } else rawCookies)
            .joinToString("; ")
    }

    private fun finishWithCookie(cookie: String) {
        submitted = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cookie))
        finish()
    }

    /** 手动完成：页面跳走/自动检测失灵时，用户点「我已登录，返回」也能把当前 Cookie 带回 App。 */
    private fun completeManually() {
        val cookie = if (isQq) collectQqCookie() else collectNeteaseCookie()
        val ok = if (isQq) QqSession(cookie).hasCredentials else cookie.split(';').any { it.trim().startsWith("MUSIC_U=") }
        if (ok) {
            finishWithCookie(cookie)
        } else {
            Toast.makeText(this, tr("login_not_detected", "还没检测到登录态，请先完成登录"), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        webView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.destroy()
        }
        webView = null
        // 这里原本会 removeAllCookies：用户一退出登录页，WebView 里两个音源的登录态就全没了，
        // 下次登录必须重新扫码。登录态的清理由「退出登录」按音源单独处理。
        super.onDestroy()
    }
}

@Composable
private fun LoginToolButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(
                if (primary) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2,
            color = if (primary) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}
