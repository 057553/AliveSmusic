package btm.m.auraplayer.data

import android.webkit.CookieManager

/**
 * 只清理某一个音源在 WebView 里的登录态。
 *
 * 之前退出/切换账号直接 removeAllCookies，会把另一个音源的网页登录态一起抹掉，
 * 下次再登录就得重新扫码。这里按域名 + 关键 Cookie 名逐个置空，影响面只到目标音源。
 */
object WebViewCookies {
    private val neteaseHosts = listOf("music.163.com", "interface.music.163.com", "st.music.163.com")
    private val neteaseKeys = listOf("MUSIC_U", "MUSIC_A", "MUSIC_R_U", "__csrf", "NMTID")

    private val qqHosts = listOf("y.qq.com", "u.y.qq.com", "c.y.qq.com", "i.y.qq.com", "graph.qq.com")
    // QQ 的登录票据可能挂在 .qq.com 上，两条路径都试一次。
    private val qqParentDomains = listOf("qq.com")
    private val qqKeys = listOf(
        "uin", "qqmusic_key", "qm_keyst", "skey", "p_skey", "p_lskey", "lskey",
        "superuin", "superkey", "euin", "eunion", "psrf_qqunionid",
    )

    fun clear(provider: String) {
        runCatching {
            val manager = CookieManager.getInstance()
            when (provider) {
                "qq" -> expire(manager, qqHosts, qqParentDomains, qqKeys)
                else -> expire(manager, neteaseHosts, emptyList(), neteaseKeys)
            }
            manager.flush()
        }
    }

    private fun expire(
        manager: CookieManager,
        hosts: List<String>,
        parentDomains: List<String>,
        keys: List<String>,
    ) {
        hosts.forEach { host ->
            keys.forEach { key ->
                runCatching { manager.setCookie("https://$host", "$key=; Max-Age=0; Path=/") }
                runCatching { manager.setCookie("https://$host", "$key=; Max-Age=0; Path=/; Domain=$host") }
                parentDomains.forEach { parent ->
                    runCatching { manager.setCookie("https://$host", "$key=; Max-Age=0; Path=/; Domain=.$parent") }
                }
            }
        }
    }
}
