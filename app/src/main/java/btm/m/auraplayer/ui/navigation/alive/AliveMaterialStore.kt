// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation.alive

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import btm.m.auraplayer.AuraApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Alive 材质参数的本地持久化；与导航栏材质 store 分开，避免互相污染。 */
internal class AliveMaterialStore(context: Context) {
    private val prefs = context.getSharedPreferences("aura.alive-material.v1", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(AliveMaterialCodec.decode(prefs.getString("settings", "{}").orEmpty()))
    val state = mutable.asStateFlow()

    fun update(change: (AliveMaterialSettings) -> AliveMaterialSettings) {
        mutable.value = change(mutable.value).normalized()
    }

    fun save() {
        prefs.edit().putString("settings", AliveMaterialCodec.encode(mutable.value)).apply()
    }

    fun reset() {
        mutable.value = AliveMaterialSettings()
        save()
    }
}

internal object AliveMaterialCodec {
    fun decode(raw: String): AliveMaterialSettings {
        val defaults = AliveMaterialSettings()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return defaults
        return defaults.copy(
            blur = json.optInt("blur", defaults.blur),
            tint = json.optInt("tint", defaults.tint),
            glow = json.optInt("glow", defaults.glow),
            light = json.optInt("light", defaults.light),
            rim = json.optInt("rim", defaults.rim),
            fusion = json.optInt("fusion", defaults.fusion),
            warp = json.optInt("warp", defaults.warp),
            chip = json.optInt("chip", defaults.chip),
            shadow = json.optInt("shadow", defaults.shadow),
            breathing = json.optBoolean("breathing", defaults.breathing),
            globalEnabled = json.optBoolean("globalEnabled", defaults.globalEnabled),
        ).normalized()
    }

    fun encode(settings: AliveMaterialSettings): String = JSONObject().apply {
        val value = settings.normalized()
        put("blur", value.blur)
        put("tint", value.tint)
        put("glow", value.glow)
        put("light", value.light)
        put("rim", value.rim)
        put("fusion", value.fusion)
        put("warp", value.warp)
        put("chip", value.chip)
        put("shadow", value.shadow)
        put("breathing", value.breathing)
        put("globalEnabled", value.globalEnabled)
    }.toString()
}

@Composable
internal fun rememberAliveMaterialSettings(): AliveMaterialSettings {
    val store = (LocalContext.current.applicationContext as AuraApplication).aliveMaterial
    val settings by store.state.collectAsState()
    return settings
}

@Composable
internal fun rememberAliveMaterial(): AliveMaterial {
    val settings = rememberAliveMaterialSettings()
    return remember(settings) { settings.material() }
}

@Composable
internal fun rememberAliveFusionPolicy(): AliveFusionPolicy {
    val settings = rememberAliveMaterialSettings()
    return remember(settings) { settings.policy() }
}
