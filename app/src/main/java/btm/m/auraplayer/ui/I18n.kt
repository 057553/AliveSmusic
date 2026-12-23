package btm.m.auraplayer.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/** All UI text goes through tr; packs retain HyperChanger's extensible JSON shape. */
object I18n {
    var language by mutableStateOf("zh")
    private var english by mutableStateOf(JSONObject())
    private var japanese by mutableStateOf(JSONObject())
    private var assetLoadStarted = false

    fun initialize(context: Context, selected: String) {
        language = selected
        if (assetLoadStarted) return
        assetLoadStarted = true
        // 英文/日文资源只在中英文切换时用到，放到后台线程读盘解析，避免占用冷启动主线程。
        val appContext = context.applicationContext
        Thread({
            val en = runCatching {
                JSONObject(
                    appContext.assets.open("languages/en.json").bufferedReader().use { it.readText() },
                ).getJSONObject("strings")
            }.getOrDefault(JSONObject())
            val ja = runCatching {
                JSONObject(
                    appContext.assets.open("languages/ja.json").bufferedReader().use { it.readText() },
                ).getJSONObject("strings")
            }.getOrDefault(JSONObject())
            Handler(Looper.getMainLooper()).post {
                english = en
                japanese = ja
            }
        }, "I18n-asset-loader").apply { isDaemon = true }.start()
    }

    fun text(key: String, fallback: String): String = when (language) {
        "en" -> english.optString(key, fallback)
        "ja" -> japanese.optString(key, fallback)
        else -> fallback
    }
}
fun tr(key: String, fallback: String): String = I18n.text(key, fallback)