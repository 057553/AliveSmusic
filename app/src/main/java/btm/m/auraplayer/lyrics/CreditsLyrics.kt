// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.net.Uri
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.isKugou
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.kugouHash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Fetch raw lyric text from the song's own provider for the credits page.
 * QQ and Kugou catalogue APIs don't expose a credits endpoint, so the
 * 作词/作曲/编曲/制作人 header lines in the lyric are the best native source.
 */
internal suspend fun loadOnlineLyricForCredits(song: Song): String? = withContext(Dispatchers.IO) {
    if (!song.isQq && !song.isKugou) return@withContext null
    val qqId = if (song.isQq) song.id.takeIf { it > 0L }?.toString() else null
    val kugouHash = if (song.isKugou) song.kugouHash.takeIf { it.isNotBlank() } else null
    val kugouRef = if (song.isKugou) {
        runCatching { Uri.parse(song.uri).getQueryParameter("lyricRef") }.getOrNull()?.takeIf { it.isNotBlank() }
    } else null
    if (qqId == null && kugouHash == null && kugouRef == null) return@withContext null
    val query = NcmLyrics.build(song.title, song.artist, song.album, song.duration, qqId, kugouHash, kugouRef)
        ?: return@withContext null
    val source = if (song.isKugou) OnlineLyrics.Src.KUGOU else OnlineLyrics.Src.QQ
    OnlineLyrics.ask(source, query)?.body
}