// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.AuraViewModel
import btm.m.auraplayer.auramix.AuraMixDiag
import btm.m.auraplayer.data.SettingsBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断与导出中心：把原先散落在设置页和音效页的诊断、日志导出、崩溃与性能入口
 * 收拢到一个菜单页，按子菜单分组展示。
 */
@Composable
fun DiagnosticsPage(
    model: AuraViewModel,
    padding: PaddingValues,
    open: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mixDiagExporting by remember { mutableStateOf(false) }

    fun exportAuraMixLog() {
        if (mixDiagExporting) return
        scope.launch {
            mixDiagExporting = true
            val result = runCatching {
                val report = withContext(Dispatchers.IO) { AuraMixDiag.buildReport(context) }
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                val file = withContext(Dispatchers.IO) {
                    val dir = context.cacheDir.resolve("auramix-share").apply { mkdirs() }
                    dir.listFiles()
                        ?.filter { System.currentTimeMillis() - it.lastModified() > 2L * 86400000L }
                        ?.forEach { it.delete() }
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
                    dir.resolve("AuraMixDiag_${stamp}.txt").apply { writeText(report) }
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.preset-files", file)
                intent.putExtra(Intent.EXTRA_SUBJECT, "AliveSmusic 混音衔接诊断日志")
                intent.putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.clipData = ClipData.newRawUri("AuraMixDiag", uri)
                context.startActivity(Intent.createChooser(intent, "导出混音测试日志"))
            }
            if (result.isFailure) {
                val copied = runCatching {
                    val report = withContext(Dispatchers.IO) { AuraMixDiag.buildReport(context) }
                    val clip = context.getSystemService(ClipboardManager::class.java)
                    clip?.setPrimaryClip(ClipData.newPlainText("AuraMixDiag", report))
                }.isSuccess
                Toast.makeText(
                    context,
                    if (copied) "无法打开分享面板，日志已复制到剪贴板，可直接粘贴发送"
                    else "日志导出失败：${result.exceptionOrNull()?.javaClass?.simpleName ?: "unknown"}",
                    Toast.LENGTH_LONG,
                ).show()
            }
            mixDiagExporting = false
        }
    }

    // ---- 设置备份（从原设置首页迁入）----
    var pendingImportText by remember { mutableStateOf<String?>(null) }
    var importDoneSummary by remember { mutableStateOf<SettingsBackup.ImportSummary?>(null) }
    val exportSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching {
                        val json = SettingsBackup.exportJson(context)
                        val stream = context.contentResolver.openOutputStream(uri)
                            ?: error("无法写入所选文件")
                        stream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    }.exceptionOrNull()
                }
                Toast.makeText(
                    context.applicationContext,
                    if (error == null) tr("settings_exported", "设置已导出")
                    else tr("settings_export_failed", "导出失败：%s").format(error.message.orEmpty()),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val importSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = context.contentResolver.openInputStream(uri)?.use {
                            it.readNBytes(SettingsBackup.MAX_BACKUP_BYTES + 1)
                        } ?: error("无法读取所选文件")
                        if (bytes.size > SettingsBackup.MAX_BACKUP_BYTES) error("备份文件超过 4MB 限制")
                        val raw = bytes.toString(Charsets.UTF_8)
                        SettingsBackup.validate(raw)
                        raw
                    }
                }
                result.onSuccess { pendingImportText = it }
                    .onFailure {
                        Toast.makeText(
                            context.applicationContext,
                            tr("settings_import_invalid", "无法导入：%s").format(it.message.orEmpty()),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
            }
        }
    }

    WheelLazyColumn(
        pageContentModifier(),
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Group(tr("diag_group_mix", "混音诊断")) {
                Preference(
                    title = tr("aura_mix_export_log", "导出混音测试日志"),
                    summary = if (mixDiagExporting) tr("aura_mix_export_log_busy", "正在生成日志…")
                    else tr("aura_mix_export_log_summary", "导出重叠混音、回退、就绪闸门与换源的诊断日志，可发送到微信、QQ 或保存为文件"),
                    enabled = !mixDiagExporting,
                ) { exportAuraMixLog() }
                Preference(
                    title = tr("aura_mix_clear_log", "清空混音测试日志"),
                    summary = tr("aura_mix_clear_log_summary", "删除已记录的混音诊断日志，便于重新进行一次干净的真机测试"),
                ) {
                    AuraMixDiag.clear(context)
                    Toast.makeText(context, "混音测试日志已清空", Toast.LENGTH_SHORT).show()
                }
            }
        }
        item {
            Group(tr("diag_group_playback", "播放与性能")) {
                Preference(
                    title = tr("performance_monitor", "性能统计"),
                    summary = tr("performance_monitor_summary", "查看帧率、全局卡顿、音频、内存与温控数据，并导出诊断快照"),
                ) { open("performance_monitor") }
                Preference(
                    title = tr("crash_logs", "崩溃日志"),
                    summary = tr("crash_logs_summary", "最近异常退出的时间、机型与异常堆栈会自动保存在本机，可在这里查看或清空"),
                ) { open("crash_logs") }
            }
        }
        item {
            Group(tr("diag_group_backup", "设置备份")) {
                Preference(
                    title = tr("export_settings", "导出设置"),
                    summary = tr("export_settings_summary", "保存为 JSON 备份，可在主线与 mi 支线之间迁移外观、播放、歌词、音效、背屏等设置"),
                ) { exportSettingsLauncher.launch(SettingsBackup.suggestedFileName()) }
                Preference(
                    title = tr("import_settings", "导入设置"),
                    summary = tr("import_settings_summary", "从 JSON 备份恢复设置；不含账号登录、密钥、歌曲库和播放队列，导入后需要重启应用"),
                ) { importSettingsLauncher.launch(arrayOf("*/*")) }
            }
        }
        item {
            WindowDialog(
                show = pendingImportText != null,
                title = tr("import_settings_confirm_title", "导入设置？"),
                summary = tr("import_settings_confirm_summary", "将覆盖当前备份范围内的设置。不会导入账号登录、API 密钥、歌曲库和播放队列，导入后需要重启应用生效。"),
                onDismissRequest = { pendingImportText = null },
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlassDialogButton({ pendingImportText = null }, Modifier.weight(1f)) {
                        Text(tr("cancel", "取消"))
                    }
                    GlassDialogButton({
                        val raw = pendingImportText
                        pendingImportText = null
                        if (raw != null) {
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { SettingsBackup.importJson(context, raw) }
                                }
                                result.onSuccess { importDoneSummary = it }
                                    .onFailure {
                                        Toast.makeText(
                                            context.applicationContext,
                                            tr("settings_import_failed", "导入失败：%s").format(it.message.orEmpty()),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                            }
                        }
                    }, Modifier.weight(1f), colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.buttonColorsPrimary()) {
                        Text(tr("import_and_overwrite", "导入并覆盖"))
                    }
                }
            }
            val done = importDoneSummary
            WindowDialog(
                show = done != null,
                title = tr("settings_imported", "设置已导入"),
                summary = done?.let {
                    tr("settings_imported_summary", "已恢复 %d 组、%d 项设置。需要重启应用后生效。")
                        .format(it.prefCount, it.keyCount)
                } ?: "",
                onDismissRequest = {},
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    GlassDialogButton({ importDoneSummary = null }, Modifier.weight(1f)) {
                        Text(tr("later", "稍后"))
                    }
                    GlassDialogButton({
                        importDoneSummary = null
                        SettingsBackup.restartApp(context)
                    }, Modifier.weight(1f), colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.buttonColorsPrimary()) {
                        Text(tr("restart_app", "重启应用"))
                    }
                }
            }
        }
    }
}