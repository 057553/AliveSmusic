// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.data.CrashLogStore
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃日志页（设置 → 崩溃日志）：列出本机自动捕获的最近崩溃，点开查看堆栈，可单条删除或全部清空。
 * 只读本地文本文件，无后台任务、无轮询，不参与播放流程。
 */
@Composable
fun CrashLogPage(padding: PaddingValues) {
    val context = LocalContext.current
    var files by remember { mutableStateOf(CrashLogStore.list(context)) }
    var expanded by remember { mutableStateOf<String?>(null) }

    WheelLazyColumn(
        pageContentModifier(),
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(16.dp)) {
                Text(
                    tr("crash_logs_intro", "崩溃日志只保存在本机，最多保留最近 10 份；记录时间、版本、机型和异常堆栈，不会上传。"),
                    style = MiuixTheme.textStyles.body2,
                )
                if (files.isNotEmpty()) {
                    Text(
                        tr("crash_logs_clear_all", "清空全部崩溃日志"),
                        color = MiuixTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .fillMaxWidth()
                            .clickable {
                                CrashLogStore.clear(context)
                                files = CrashLogStore.list(context)
                                expanded = null
                            },
                    )
                }
            }
        }
        if (files.isEmpty()) {
            item {
                SeamlessCard(Modifier.fillMaxWidth(), cornerRadius = 22.5.dp, insideMargin = PaddingValues(16.dp)) {
                    Text(
                        tr("crash_logs_empty", "暂无崩溃记录"),
                        style = MiuixTheme.textStyles.body2,
                    )
                }
            }
        }
        items(files.size) { index ->
            val file = files[index]
            val key = file.name
            CrashLogCard(
                file = file,
                expanded = expanded == key,
                onToggle = { expanded = if (expanded == key) null else key },
                onDelete = {
                    if (CrashLogStore.delete(file)) {
                        files = CrashLogStore.list(context)
                        if (expanded == key) expanded = null
                    }
                },
            )
        }
    }
}

@Composable
private fun CrashLogCard(
    file: File,
    expanded: Boolean,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
) {
    val content = remember(file.name, expanded) { if (expanded) CrashLogStore.read(file) else "" }
    val stamp = remember(file.name) {
        runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(file.lastModified())) }
            .getOrDefault(file.name)
    }
    SeamlessCard(
        Modifier.fillMaxWidth(),
        cornerRadius = 22.5.dp,
        insideMargin = PaddingValues(16.dp),
        onClick = onToggle,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                stamp,
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                if (expanded) tr("crash_logs_tap_collapse", "点击收起") else tr("crash_logs_tap_expand", "点击查看堆栈"),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (expanded) {
                Text(
                    content,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    style = MiuixTheme.textStyles.body2,
                    modifier = Modifier.padding(top = 10.dp),
                )
                Text(
                    tr("crash_logs_delete", "删除这条记录"),
                    color = MiuixTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .clickable(onClick = onDelete),
                )
            }
        }
    }
}