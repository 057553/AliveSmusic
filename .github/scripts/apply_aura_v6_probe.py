import os, sys
from pathlib import Path
REPO = Path(os.environ.get("GITHUB_WORKSPACE", ".")).resolve()
p = "app/src/main/java/btm/m/auraplayer/AuraViewModel.kt"
t = (REPO / p).read_text(encoding="utf-8")

# 在异步映射成功后、replaceMediaItem 之前, 用 songUrlBlocking 探测目标平台真实可播性
old = """            if (currentIndex < 0) return@launch
            val finalSong = mapped ?: song.copy(uri = originalUri)
            if (mapped == null) {
                btm.m.auraplayer.data.CrossSourceResolver.markUnavailable(song.key, target)
            }
            val finalItem = mediaItem(finalSong, sourceId)
            runCatching { currentPlayer.replaceMediaItem(currentIndex, finalItem) }"""
new = """            if (currentIndex < 0) return@launch
            var finalSong = mapped ?: song.copy(uri = originalUri)
            if (mapped == null) {
                btm.m.auraplayer.data.CrossSourceResolver.markUnavailable(song.key, target)
            } else {
                // Aura+ v6: 映射成功≠可播。先在 IO 线程探测目标平台真实取链, 失败则保留原音源。
                val probeOk = runCatching {
                    val base = android.net.Uri.parse(finalSong.uri)
                    val hash = base.lastPathSegment.orEmpty()
                    val aid = base.getQueryParameter("albumAudioId").orEmpty()
                    val mid = base.lastPathSegment.orEmpty()
                    when (target) {
                        PROVIDER_KUGOU -> app.kugou.songUrlBlocking(hash, aid, btm.m.auraplayer.playback.StreamQuality.STANDARD.level) != null
                        PROVIDER_QQ -> app.qq.resolveBlocking(mid, btm.m.auraplayer.playback.StreamQuality.STANDARD.level) != null
                        else -> app.api.resolveBlocking(finalSong.id, btm.m.auraplayer.playback.StreamQuality.STANDARD.level) != null
                    }
                }.getOrDefault(false)
                if (!probeOk) {
                    btm.m.auraplayer.data.CrossSourceResolver.markUnavailable(song.key, target)
                    finalSong = song.copy(uri = originalUri)
                }
            }
            val finalItem = mediaItem(finalSong, sourceId)
            runCatching { currentPlayer.replaceMediaItem(currentIndex, finalItem) }"""
if old in t:
    t = t.replace(old, new, 1)
    (REPO / p).write_text(t, encoding="utf-8")
    print("OK v6_probe_vm")
elif new.strip() in t:
    print("SKIP v6_probe_vm")
else:
    print("MISS v6_probe_vm")
print("AURA_V6_DONE")
