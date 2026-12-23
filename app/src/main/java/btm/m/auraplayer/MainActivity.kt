package btm.m.auraplayer

import android.os.Bundle
import android.content.Intent
import android.view.KeyEvent
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import btm.m.auraplayer.ui.AuraRoot
import btm.m.auraplayer.ui.player.PlayerRefreshRateController

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_MEDIA_PLAYER = "btm.m.auraplayer.OPEN_PLAYER"
        const val ACTION_FLOATING_LYRICS_SETTINGS = "btm.m.auraplayer.OPEN_FLOATING_LYRICS_SETTINGS"
    }
    var mediaPlayerRequest by mutableIntStateOf(0); private set
    var floatingLyricsSettingsRequest by mutableIntStateOf(0); private set
    /** 首页卡片等入口请求展开全屏播放器。 */
    fun requestOpenPlayer() { mediaPlayerRequest++ }
    private val model by viewModels<AuraViewModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        mediaPlayerRequest = savedInstanceState?.getInt("mediaPlayerRequest", 0) ?: 0
        floatingLyricsSettingsRequest = savedInstanceState?.getInt("floatingLyricsSettingsRequest", 0) ?: 0
        if (savedInstanceState == null) acceptMediaIntent(intent)
        PlayerRefreshRateController.reapply(this)
        setContent { AuraRoot(model) }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptMediaIntent(intent)
    }
    override fun onResume() {
        super.onResume()
        // 回前台时重新应用当前场景的刷新率偏好，避免被 ROM 降回 60Hz 后未恢复。
        PlayerRefreshRateController.reapply(this)
        // 回前台时校验登录态：Cookie 过期后能主动提示，而不是等接口 401 才显示空列表。
        model.validateSessions()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) PlayerRefreshRateController.reapply(this)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("mediaPlayerRequest", mediaPlayerRequest)
        outState.putInt("floatingLyricsSettingsRequest", floatingLyricsSettingsRequest)
        super.onSaveInstanceState(outState)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val effects = (application as? AuraApplication)?.effects
        if (effects != null && effects.isUsbExclusiveActive) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    effects.stepUsbVolume(increase = true, showHud = true)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    effects.stepUsbVolume(increase = false, showHud = true)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val effects = (application as? AuraApplication)?.effects
        if (effects != null && effects.isUsbExclusiveActive &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }
    private fun acceptMediaIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_MEDIA_PLAYER -> mediaPlayerRequest++
            ACTION_FLOATING_LYRICS_SETTINGS -> floatingLyricsSettingsRequest++
        }
    }
}
