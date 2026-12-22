package btm.m.auraplayer.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.data.HomeBannerTarget
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 酷狗概念版账号区块，结构与 QQ 音乐设置保持一致：
 * 账号卡（头像/昵称/ID）→ 音质与标识 → 首页横幅 → 首页排序 → 本地服务。
 *
 * 酷狗没有可复用的网页登录，只能走官方 App 扫码；二维码图片由本地服务器
 * （/login/qr/create?qrimg=true）直接返回 base64，这里只负责渲染和轮询状态。
 */
internal fun LazyListScope.kugouCloudItems(model: AuraViewModel, open: (String) -> Unit) {
    val account = model.kugouAccount
    if (account == null) item(key = "kugou_login_prewarm") {
        LaunchedEffect(Unit) { model.prewarmKugouQr() }
    }
    if (account == null) item(key = "kugou_login_entry") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(
                tr("kugou_login_phone", "手机号验证码登录"),
                tr("kugou_login_phone_summary", "使用手机号 + 短信验证码登录酷狗概念版"),
            ) { model.startKugouLogin("phone") }
            Preference(
                tr("kugou_login_kugou", "酷狗概念版 App 扫码"),
                tr("kugou_login_kugou_summary", "使用已安装的酷狗概念版 App 扫码"),
            ) { model.startKugouLogin("kugou") }
            Preference(
                tr("kugou_login_qq", "QQ 扫码登录"),
                tr("kugou_login_qq_summary", "使用手机 QQ 扫码授权登录"),
            ) { model.startKugouLogin("qq") }
            Preference(
                tr("kugou_login_wx", "微信扫码登录"),
                tr("kugou_login_wx_summary", "使用微信扫码授权登录"),
            ) { model.startKugouLogin("wx") }
        }
    }
    if (account != null) item(key = "kugou_account") {
        Group(tr("account", "账号")) {
            Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(account.avatar, Modifier.size(60.dp), circular = true)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(account.nickname.ifBlank { tr("kugou_logged_in", "已登录") })
                    if (account.userId > 0L) {
                        Text(
                            "ID ${account.userId}",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    if (model.kugouVipInfo.active) {
                        Text(
                            model.kugouVipInfo.label.ifBlank { tr("vip", "会员") },
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Preference(tr("kugou_relogin", "重新扫码登录")) { model.startKugouLogin() }
            Preference(tr("logout", "退出登录")) { model.logoutKugou() }
        }
    }
    if (account == null && model.kugouLoginMode == "phone") {
        item(key = "kugou_phone_login_panel") {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(20.dp)) {
                KugouPhoneLoginPanel(model)
            }
        }
    }
    if (model.kugouLoginMode != "phone" && account == null &&
        (model.kugouQrImage.isNotBlank() || model.kugouQrUrl.isNotBlank() || model.kugouLoginMessage.isNotBlank())) {
        item(key = "kugou_login_panel") {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(20.dp)) {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    LoginQrImage(model.kugouQrImage, model.kugouQrUrl)
                    Text(model.kugouLoginMessage, modifier = Modifier.padding(top = 12.dp))
                    if (model.kugouQrImage.isNotBlank() || model.kugouQrUrl.isNotBlank()) {
                        GlassDialogButton(
                            { model.cancelKugouLogin() },
                            Modifier.padding(top = 12.dp).fillMaxWidth(),
                        ) { Text(tr("cancel", "取消")) }
                    } else {
                        GlassDialogButton(
                            { model.startKugouLogin(model.kugouLoginMode) },
                            Modifier.padding(top = 12.dp).fillMaxWidth(),
                        ) { Text(tr("retry", "重新获取")) }
                    }
                }
            }
        }
    }
    item(key = "kugou_features") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            val options = btm.m.auraplayer.ui.player.kugouQualityCatalog()
            val labels = options.map { btm.m.auraplayer.ui.player.qualityName(it, isKugou = true) }
            GlassDropdownPreference(
                title = tr("default_playback_quality", "默认播放音质"),
                items = labels,
                selectedIndex = options.indexOf(model.kugouQuality).coerceAtLeast(0),
                backdrop = LocalToolbarBackdrop.current,
            ) { index -> model.changeKugouQuality(options[index]) }
            SwitchPreference(
                title = tr("show_vip_badge", "显示 VIP 歌曲标识"),
                checked = model.settings.value.kugouShowVipBadge,
                onCheckedChange = { enabled ->
                    model.updateSettings { it.copy(kugouShowVipBadge = enabled) }
                },
            )
        }
    }
    item(key = "kugou_banner") {
        Group(tr("home_banner_settings", "首页横幅")) {
            HomeBannerSettings(model, HomeBannerTarget.KUGOU)
        }
    }
    item(key = "kugou_home_order") {
        SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(0.dp)) {
            Preference(tr("home_section_order", "首页排序")) { open("home_order:kugou") }
        }
    }
    item(key = "kugou_service") {
        Group(tr("local_service", "本地服务")) {
            Preference(
                tr("kugou_local_service", "酷狗接口服务"),
                tr("kugou_local_service_summary", "内置 127.0.0.1 本地服务；签名、设备注册与二维码登录都在本机完成"),
            ) { }
        }
    }
    item(key = "kugou_tips") {
        Group(tr("kugou_tips_group", "说明")) {
            Text(
                tr(
                    "kugou_tips_body",
                    "酷狗概念版音源由内置的本地服务提供（签名与设备注册在本地完成）。\n" +
                        "搜索来源切到「酷狗概念版」后，搜索结果、播放与歌词会走酷狗通道；\n" +
                        "会员歌曲需要先扫码登录概念版账号；收藏（红心）与酷狗「我喜欢」实时同步。",
                ),
                modifier = Modifier.padding(20.dp),
            )
        }
    }
}

/** 手机号 + 验证码登录面板（对齐 md3Music 的验证码登录流程）。 */
@Composable
private fun KugouPhoneLoginPanel(model: AuraViewModel) {
    var mobile by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        AuraTextField(
            value = mobile,
            onValueChange = { value ->
                if (value.length <= 11 && value.all(Char::isDigit)) mobile = value
            },
            singleLine = true,
            label = tr("kugou_phone_number", "手机号"),
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AuraTextField(
                value = code,
                onValueChange = { value ->
                    if (value.length <= 6 && value.all(Char::isDigit)) {
                        code = value
                        // 验证码输满 6 位自动提交登录（与 md3Music 一致）。
                        if (value.length == 6 && !model.kugouPhoneLogging) model.loginKugouByPhone(mobile, value)
                    }
                },
                singleLine = true,
                label = tr("kugou_verify_code", "验证码"),
                modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            GlassDialogButton(
                onClick = { model.sendKugouLoginCaptcha(mobile) },
                enabled = mobile.length == 11 && !model.kugouCaptchaSending && model.kugouPhoneCountdown <= 0,
                modifier = Modifier.padding(start = 10.dp),
            ) {
                Text(
                    when {
                        model.kugouCaptchaSending -> tr("sending", "发送中…")
                        model.kugouPhoneCountdown > 0 -> "${model.kugouPhoneCountdown}s"
                        else -> tr("send_verify_code", "获取验证码")
                    }
                )
            }
        }
        if (model.kugouLoginMessage.isNotBlank()) {
            Text(model.kugouLoginMessage, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
        }
        if (model.kugouPendingAccounts.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text(tr("kugou_phone_pick_account", "该手机号绑定了多个账号，请选择要登录的账号"))
                model.kugouPendingAccounts.forEach { account ->
                    Preference(
                        title = account.nickname.ifBlank { "账号 ${account.userid}" },
                        summary = "ID ${account.userid}",
                        enabled = !model.kugouPhoneLogging,
                    ) { model.chooseKugouPhoneAccount(account) }
                }
            }
        } else {
            GlassDialogButton(
                onClick = { model.loginKugouByPhone(mobile, code) },
                enabled = mobile.length == 11 && code.isNotBlank() && !model.kugouPhoneLogging && !model.kugouCaptchaSending,
                modifier = Modifier.padding(top = 12.dp).fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(if (model.kugouPhoneLogging) tr("logging_in", "登录中…") else tr("login", "登录"))
            }
        }
        GlassDialogButton(
            onClick = { model.cancelKugouLogin() },
            modifier = Modifier.padding(top = 8.dp).fillMaxWidth(),
        ) { Text(tr("cancel", "取消")) }
    }
}

/** 二维码：优先 base64 位图；没有位图时把二维码内容 URL 用 ZXing 编码成位图。 */
@Composable
internal fun LoginQrImage(base64: String, url: String) {
    if (base64.isBlank() && url.isBlank()) return
    val bitmap = remember(base64, url) {
        runCatching {
            if (base64.isNotBlank()) {
                val payload = base64.substringAfter("base64,")
                val bytes = android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } else {
                val matrix = QRCodeWriter().encode(
                    url, BarcodeFormat.QR_CODE, 768, 768,
                    mapOf(
                        EncodeHintType.CHARACTER_SET to "UTF-8",
                        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                        EncodeHintType.MARGIN to 4,
                    ),
                )
                val pixels = IntArray(matrix.width * matrix.height) { i ->
                    if (matrix[i % matrix.width, i / matrix.width]) android.graphics.Color.BLACK
                    else android.graphics.Color.WHITE
                }
                Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
            }
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap.asImageBitmap(),
            contentDescription = tr("kugou_qr", "登录二维码"),
            modifier = Modifier.size(200.dp),
        )
    }
}
