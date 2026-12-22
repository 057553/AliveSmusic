// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import btm.m.auraplayer.ui.tr
import com.kyant.backdrop.Backdrop
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import kotlin.math.roundToInt

/**
 * 音频输出设备面板（借鉴 PEACE-MUSIC 的 AudioOutputSheet）。
 *
 * 只做「看得见、调得了音量」的展示型面板：
 *  - 列出当前接入的输出设备（USB / 有线 / 蓝牙 / 本机扬声器），按接入优先级标出当前输出；
 *  - Android 没有公开的媒体输出切换 API，点其它设备只提示到系统设置/控制中心切换（不反射隐藏 API）；
 *  - 当前设备的音量条就是系统媒体音量（STREAM_MUSIC）。
 * 设备变化靠 AudioDeviceCallback + 系统广播刷新，不做轮询，也不参与播放链路。
 */
internal enum class AudioOutputKind(val label: String) {
    Phone("本机扬声器"),
    Wired("有线耳机"),
    Bluetooth("蓝牙音频"),
    Usb("USB 音频"),
}

internal data class AudioOutputDevice(
    val id: String,
    val name: String,
    val kind: AudioOutputKind,
    val isCurrent: Boolean,
)

private val BT_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    AudioDeviceInfo.TYPE_HEARING_AID,
)
private val WIRED_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
)
private val USB_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_HEADSET,
)

/** 读取当前可用的输出设备；不需要任何运行时权限。 */
internal fun readAudioOutputDevices(context: Context): List<AudioOutputDevice> {
    val audio = context.getSystemService(AudioManager::class.java) ?: return emptyList()
    val outputs = runCatching { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList() }.getOrDefault(emptyList())
    fun kindOf(type: Int): AudioOutputKind? = when (type) {
        in USB_OUTPUT_TYPES -> AudioOutputKind.Usb
        in WIRED_OUTPUT_TYPES -> AudioOutputKind.Wired
        in BT_OUTPUT_TYPES -> AudioOutputKind.Bluetooth
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioOutputKind.Phone
        else -> null
    }
    val candidates = outputs.mapNotNull { dev ->
        val kind = kindOf(dev.type) ?: return@mapNotNull null
        val rawName = runCatching { dev.productName?.toString()?.trim().orEmpty() }.getOrDefault("")
        val name = when {
            rawName.isNotEmpty() && !rawName.equals("unknown", ignoreCase = true) -> rawName
            kind == AudioOutputKind.Phone -> "本机扬声器"
            else -> kind.label
        }
        Triple(kind, name, dev.id)
    }.distinctBy { "${it.first}|${it.second}" }
    if (candidates.isEmpty()) return listOf(AudioOutputDevice("phone", "本机扬声器", AudioOutputKind.Phone, true))
    // 系统没有公开「当前媒体输出」查询 API：按接入优先级 USB > 有线 > 蓝牙 > 扬声器 推断当前输出。
    val activeKind = when {
        candidates.any { it.first == AudioOutputKind.Usb } -> AudioOutputKind.Usb
        candidates.any { it.first == AudioOutputKind.Wired } -> AudioOutputKind.Wired
        candidates.any { it.first == AudioOutputKind.Bluetooth } -> AudioOutputKind.Bluetooth
        else -> AudioOutputKind.Phone
    }
    val firstActive = candidates.firstOrNull { it.first == activeKind } ?: candidates.first()
    val ordered = candidates.sortedBy { if (it === firstActive || it == firstActive) 0 else 1 }
    return ordered.map { (kind, name, id) ->
        AudioOutputDevice(id = id.toString(), name = name, kind = kind, isCurrent = Triple(kind, name, id) == firstActive)
    }
}

@Composable
private fun rememberAudioOutputDevices(): List<AudioOutputDevice> {
    val context = LocalContext.current
    var devices by remember { mutableStateOf(readAudioOutputDevices(context)) }
    DisposableEffect(context) {
        val appCtx = context.applicationContext
        val audio = appCtx.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                devices = readAudioOutputDevices(appCtx)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                devices = readAudioOutputDevices(appCtx)
            }
        }
        runCatching { audio?.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper())) }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                devices = readAudioOutputDevices(appCtx)
            }
        }
        val filter = IntentFilter().apply {
            addAction(AudioManager.ACTION_HEADSET_PLUG)
            addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
            addAction("android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED")
            addAction("android.bluetooth.le_audio.profile.action.CONNECTION_STATE_CHANGED")
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
        devices = readAudioOutputDevices(appCtx)
        onDispose {
            runCatching { audio?.unregisterAudioDeviceCallback(callback) }
            if (registered) runCatching { appCtx.unregisterReceiver(receiver) }
        }
    }
    return devices
}

/** 给「更多」菜单显示当前输出设备名；只在菜单每次打开时刷新一次，不常驻监听。 */
@Composable
internal fun rememberActiveAudioOutputName(refreshKey: Any?): String {
    val context = LocalContext.current
    var name by remember { mutableStateOf("本机扬声器") }
    LaunchedEffect(refreshKey) {
        if (refreshKey == true || refreshKey == null) {
            name = readAudioOutputDevices(context).firstOrNull { it.isCurrent }?.name ?: "本机扬声器"
        }
    }
    return name
}

@Composable
internal fun AudioOutputSheet(show: Boolean, backdrop: Backdrop?, dismiss: () -> Unit) {
    val context = LocalContext.current
    val foreground = sheetForeground()
    val devices = rememberAudioOutputDevices()
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val maxVolume = remember(audio) { ((audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15)).coerceAtLeast(1) }
    var volume by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(show) {
        if (show) {
            volume = ((audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0).toFloat() / maxVolume).coerceIn(0f, 1f)
        }
    }
    OverlayBottomSheet(
        show = show,
        title = tr("audio_output", "音频输出"),
        onDismissRequest = dismiss,
        modifier = Modifier.neutralSheetMaterial(backdrop),
        backgroundColor = Color.Transparent,
        insideMargin = DpSize(0.dp, 0.dp),
        dragHandleColor = foreground.copy(alpha = .45f),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            devices.forEach { device ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (!device.isCurrent) {
                                Toast.makeText(
                                    context,
                                    tr("audio_output_switch_hint", "请在系统设置中切换音频输出"),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            device.name,
                            color = foreground,
                            fontWeight = if (device.isCurrent) FontWeight.Bold else FontWeight.Normal,
                        )
                        Text(
                            if (device.isCurrent) tr("audio_output_current_kind", "%s · 当前输出").format(device.kind.label)
                            else device.kind.label,
                            color = foreground.copy(alpha = .65f),
                            fontSize = 12.sp,
                        )
                    }
                    if (device.isCurrent) {
                        Text(
                            tr("audio_output_current_badge", "当前"),
                            color = foreground.copy(alpha = .8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 20.dp), color = foreground.copy(alpha = .12f))
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(tr("media_volume", "媒体音量"), color = foreground, modifier = Modifier.width(76.dp))
                PillSlider(
                    value = volume,
                    label = tr("media_volume", "媒体音量"),
                    modifier = Modifier.weight(1f).height(44.dp),
                    onChange = { next ->
                        volume = next.coerceIn(0f, 1f)
                        runCatching {
                            audio?.setStreamVolume(AudioManager.STREAM_MUSIC, (volume * maxVolume).roundToInt(), 0)
                        }
                    },
                    onFinished = {},
                    onCancelled = {},
                    enabled = audio != null && audio.isVolumeFixed.not(),
                    inkColor = foreground,
                    staticOnly = true,
                )
            }
            Text(
                tr(
                    "audio_output_switch_note",
                    "Android 不允许应用直接切换媒体输出设备：点其它设备会提示到系统设置或控制中心切换；当前设备的媒体音量可直接在上方调整。",
                ),
                color = foreground.copy(alpha = .55f),
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
    }
}