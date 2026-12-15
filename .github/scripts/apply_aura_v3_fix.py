#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aura+ v3 修复补丁:
1. SettingsPages.kt: 删除重复插入的 `if (source == "all") {` 块(857-864 行孤儿代码)。
2. AuraViewModel.kt: `player.currentMediaItems` -> Player 端正确 API (currentTimeline+getWindow / mediaItemCount)。
   用 currentMediaItems 是 Media3 ExoPlayer 的 Java getter 属性, Kotlin 里是 currentMediaItems 仅在
   ExoPlayer 实现(不是 Player 接口)。改用 (controller as? ExoPlayer)?.currentMediaItems 或循环 mediaItemCount。
   简单方案: 用 androidx.media3.common.C 未提供; 用 player.mediaItemCount + player.getMediaItemAt(i)。
3. fail-soft 幂等。
"""
import os
import sys
from pathlib import Path

REPO = Path(os.environ.get("GITHUB_WORKSPACE", ".")).resolve()
report = []

def read(rel):
    return (REPO / rel).read_text(encoding="utf-8")

def write(rel, text):
    (REPO / rel).write_text(text, encoding="utf-8")

def sub(text, old, new, label):
    if new.strip() in text and label != "nocheck":
        report.append("SKIP " + label + ": already applied")
        return text, False
    if old in text:
        report.append("OK   " + label)
        return text.replace(old, new, 1), True
    report.append("MISS " + label + ": anchor not found")
    return text, False

# ============ 1. SettingsPages.kt 删除重复 if 块 ============
p = "app/src/main/java/btm/m/auraplayer/ui/SettingsPages.kt"
t = read(p)
broken = '''                if (source == "all") {
                    model.updateSettings {
                        it.copy(
                            cloudSource = "all",
                            kugouOnly = false,
                            cloudDisabled = false,
                        )
                    }
                if (source == "all") {'''
fixed = '''                if (source == "all") {'''
t, ok1 = sub(t, broken, fixed, "settingspages_dedup")

# openUrl / qqAccountAvatar / resolveQqAvatar 等错误不是本补丁引入 —— 先确认是否上游同样报错:
# 上游 release.yml 构建成功, 所以这些符号必然存在。报错原因: 深层语法错误破坏解析。
# (SettingsPages.kt 的孤儿 if 导致后续符号解析错位。) 上面修复后应恢复。

# ============ 2. AuraViewModel: currentMediaItems -> mediaItemCount 循环 ============
p = "app/src/main/java/btm/m/auraplayer/AuraViewModel.kt"
t = read(p)
old1 = '''        val index = player.currentMediaItems.indexOfFirst { it.mediaId == song.key }
        if (index < 0) return
        val originalUri = song.uri'''
new1 = '''        var index = -1
        for (i in 0 until player.mediaItemCount) {
            if (player.getMediaItemAt(i).mediaId == song.key) { index = i; break }
        }
        if (index < 0) return
        val originalUri = song.uri'''
t, ok2 = sub(t, old1, new1, "vm_index_lookup")

old2 = '''            val currentIndex = currentPlayer.currentMediaItems.indexOfFirst { it.mediaId == song.key }
            if (currentIndex < 0) return@launch'''
new2 = '''            var currentIndex = -1
            for (i in 0 until currentPlayer.mediaItemCount) {
                if (currentPlayer.getMediaItemAt(i).mediaId == song.key) { currentIndex = i; break }
            }
            if (currentIndex < 0) return@launch'''
t, ok3 = sub(t, old2, new2, "vm_index_lookup2")
write(p, t)

summary = "Aura+ v3 fix summary:\\n" + "\\n".join(report)
print(summary)
missing = [r for r in report if r.startswith("MISS")]
if missing:
    print("WARNING: %d anchor(s) missed" % len(missing))
print("AURA_V3_DONE")
