// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.rear

import android.content.Context
import android.hardware.display.DisplayManager

data class RearCastResult(
    val success: Boolean,
    val summaryKey: String,
    val summaryFallback: String,
    val detail: String = "",
)

object RearScreenLauncher {
    const val SUBSCREEN_CENTER_PACKAGE = "com.xiaomi.subscreencenter"
    const val SUBSCREEN_LAUNCHER_COMPONENT = "$SUBSCREEN_CENTER_PACKAGE/com.xiaomi.subscreencenter.SubScreenLauncher"
    const val DEFAULT_REAR_DISPLAY_ID = 1

    fun buildRearCastCommand(
        packageName: String,
        activityClassName: String,
        targetDisplayId: Int = DEFAULT_REAR_DISPLAY_ID,
        restartSubscreenBeforeCast: Boolean = false,
    ): String {
        val component = "$packageName/$activityClassName"
        val shortComponent = if (activityClassName.startsWith(packageName)) {
            "$packageName/.${activityClassName.removePrefix("$packageName.")}"
        } else {
            component
        }
        val quotedComponent = shellQuote(component)
        val quotedShortComponent = shellQuote(shortComponent)
        val quotedSubscreen = shellQuote(SUBSCREEN_CENTER_PACKAGE)
        val restartFlag = if (restartSubscreenBeforeCast) "1" else "0"
        return """
            |component=$quotedComponent
            |short_component=$quotedShortComponent
            |target_display=$targetDisplayId
            |restart_subscreen=$restartFlag
            |subscreen=$quotedSubscreen
            |on_target_display() {
            |    am stack list 2>/dev/null | awk -v disp="displayId=${'$'}target_display" -v comp="${'$'}component" -v short_comp="${'$'}short_component" '
            |        /RootTask|Stack/ {
            |            in_target = ($0 ~ (disp "([^0-9]|$)"))
            |        }
            |        in_target && index($0, "taskId=") > 0 && (index($0, comp) > 0 || index($0, short_comp) > 0) {
            |            found = 1; exit
            |        }
            |        ($0 ~ (disp "([^0-9]|$)")) && index($0, "taskId=") > 0 && (index($0, comp) > 0 || index($0, short_comp) > 0) {
            |            found = 1; exit
            |        }
            |        END { exit(found ? 0 : 1) }
            |    '
            |}
            |find_task_id() {
            |    am stack list 2>/dev/null | awk -v comp="${'$'}component" -v short_comp="${'$'}short_component" '
            |        /RootTask|Stack/ {
            |            cur_root = $0
            |            if (sub(/.*RootTask id=/, "", cur_root) || sub(/.*Stack id=/, "", cur_root)) {
            |                sub(/[^0-9].*/, "", cur_root)
            |            } else {
            |                cur_root = ""
            |            }
            |        }
            |        index($0, comp) > 0 || index($0, short_comp) > 0 {
            |            tid = $0
            |            if (sub(/.*taskId=/, "", tid)) {
            |                sub(/[^0-9].*/, "", tid)
            |            } else {
            |                tid = ""
            |            }
            |            if (cur_root != "") res = cur_root
            |            else if (tid != "") res = tid
            |        }
            |        END {
            |            if (res != "") print res
            |        }
            |    '
            |}
            |wake_rear() {
            |    # 背屏休眠时仅把任务放上去并不会点亮屏幕，需要显式发送定向唤醒键。
            |    input -d "${'$'}target_display" keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
            |}
            |start_on_rear() {
            |    wake_rear
            |    am start --user 0 --display "${'$'}target_display" -f 0x10000000 -n "${'$'}component" >/dev/null 2>&1 || true
            |    for _k in 1 2 3 4 5 6 7 8 9 10; do
            |        if on_target_display; then
            |            wake_rear
            |            return 0
            |        fi
            |        sleep 0.08
            |    done
            |    return 1
            |}
            |move_task_to_target() {
            |    tid="$1"
            |    # 不再调用硬编码的 binder 事务号（不同系统版本会错位）；优先使用公开 shell 命令。
            |    am display move-stack "${'$'}tid" "${'$'}target_display" >/dev/null 2>&1 || true
            |    for _j in 1 2 3 4 5 6 7 8; do
            |        if on_target_display; then
            |            wake_rear
            |            return 0
            |        fi
            |        sleep 0.08
            |    done
            |    return 1
            |}
            |""".trimMargin() + "\n" + """
            |# 1) 首选：直接投放到背屏（应用级 miui.rear.policy + exported 已保证 HyperOS 准入）。
            |if start_on_rear; then
            |    echo "OK_DIRECT"
            |    exit 0
            |fi
            |# 2) 兼容旧固件：仅在直接投放失败且用户开启“重启背屏应用”时，才停止系统背屏应用后重试。
            |if [ "${'$'}restart_subscreen" = "1" ]; then
            |    am force-stop "${'$'}subscreen" >/dev/null 2>&1 || true
            |    sleep 0.25
            |    if start_on_rear; then
            |        echo "OK_DIRECT_AFTER_RESTART"
            |        exit 0
            |    fi
            |fi
            |# 3) 退回先在前屏创建任务，再尝试移动任务到背屏（兼容不支持直接 --display 的旧固件）。
            |existing_id="${'$'}(find_task_id)"
            |if [ -n "${'$'}existing_id" ] && ! on_target_display; then
            |    if move_task_to_target "${'$'}existing_id"; then
            |        echo "OK_MOVED_EXISTING:${'$'}existing_id"
            |        exit 0
            |    fi
            |fi
            |am start --user 0 -f 0x10000000 -n "${'$'}component" >/dev/null 2>&1 || true
            |task_id=""
            |for _i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30 31 32 33 34 35 36 37 38 39 40; do
            |    if on_target_display; then
            |        wake_rear
            |        echo "OK_DIRECT_LATE"
            |        exit 0
            |    fi
            |    task_id="${'$'}(find_task_id)"
            |    [ -n "${'$'}task_id" ] && break
            |    sleep 0.05
            |done
            |if [ -n "${'$'}task_id" ] && move_task_to_target "${'$'}task_id"; then
            |    echo "OK_MOVED:${'$'}task_id"
            |    exit 0
            |fi
            |echo "ERR_CAST_FAILED"
            |exit 1
        """.trimMargin()
    }

    fun parseTaskIdForRearMove(
        stackListOutput: String,
        packageName: String,
        activityClassName: String? = null,
    ): Int? {
        val lines = stackListOutput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val shortComponent = activityClassName?.let {
            if (it.startsWith(packageName)) "$packageName/.${it.removePrefix("$packageName.")}" else "$packageName/$it"
        }
        val preferred = if (activityClassName != null) {
            lines.lastOrNull { line ->
                line.contains("$packageName/$activityClassName") ||
                    (shortComponent != null && line.contains(shortComponent))
            }
        } else null
        val matched = preferred ?: lines.lastOrNull { it.contains(packageName) } ?: return null
        val match = Regex("""taskId=(\d+)""").find(matched) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    fun hasRearDisplay(context: Context, targetDisplayId: Int = DEFAULT_REAR_DISPLAY_ID): Boolean {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return false
        return manager.getDisplay(targetDisplayId) != null
    }

    suspend fun castToRearDisplay(
        context: Context,
        privilegeManager: RearScreenPrivilegeManager,
        activityClassName: String,
        targetDisplayId: Int = DEFAULT_REAR_DISPLAY_ID,
        restartSubscreenBeforeCast: Boolean = false,
    ): RearCastResult {
        val state = privilegeManager.refresh(forceRootProbe = false)
        if (!state.isAuthorized) {
            return RearCastResult(
                success = false,
                summaryKey = "rear_screen_perm_unauthorized",
                summaryFallback = "未授权",
            )
        }
        val command = buildRearCastCommand(
            packageName = context.packageName,
            activityClassName = activityClassName,
            targetDisplayId = targetDisplayId,
            restartSubscreenBeforeCast = restartSubscreenBeforeCast,
        )
        val result = privilegeManager.executeCommand(command)
        return if (result.isSuccess && result.output.contains("OK_")) {
            RearCastResult(
                success = true,
                summaryKey = "rear_screen_cast_success",
                summaryFallback = "已尝试投放到背屏",
                detail = result.output,
            )
        } else {
            RearCastResult(
                success = false,
                summaryKey = "rear_screen_cast_failed",
                summaryFallback = "投放到背屏失败，请确认背屏已点亮且权限正常",
                detail = result.output,
            )
        }
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"
}
