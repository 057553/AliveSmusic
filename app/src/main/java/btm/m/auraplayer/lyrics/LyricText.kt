// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Reading lyric text off disk and checking the one piece of self-identification an LRC carries.
 *
 * Sidecars and user-imported files are often GBK/GB18030 rather than UTF-8; decoding them as
 * UTF-8 threw or produced mojibake. A [ti:...] header, when present, also names the song the
 * file was written for - a mismatch there is direct evidence of a mislabelled deck and must not
 * be shown as this song's lyric.
 */
internal object LyricText {
    fun decode(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            String(bytes, Charset.forName("GB18030"))
        }
        return text.removePrefix("\uFEFF")
    }

    fun read(file: File): String = decode(file.readBytes())

    fun titleTag(raw: String): String? =
        TITLE_TAG.find(raw)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** True when the LRC has no title tag, or its title tag names the same song. */
    fun titleTagMatches(raw: String, title: String): Boolean {
        val tagged = titleTag(raw) ?: return true
        if (titlesAgree(tagged, title)) return true
        // 歌词站常见 [ti:歌名 - 歌手] / [ti:歌名 (Live)] / 译名括注，去掉括注与分隔后再比对。
        val taggedVariants = variants(tagged)
        val titleVariants = variants(title)
        return taggedVariants.any { a -> titleVariants.any { b -> titlesAgree(a, b) } }
    }

    private fun variants(value: String): List<String> {
        val out = ArrayList<String>()
        out += value.trim()
        val stripped = value.replace(Regex("[(（\\[【].*?[)）\\]】]"), " ").trim()
        if (stripped.isNotEmpty()) out += stripped
        for (part in value.split(" - ", " – ", " — ", "/", "、", "|")) {
            val piece = part.trim()
            if (piece.isNotEmpty()) out += piece
        }
        for (part in stripped.split(" - ", " – ", " — ", "/", "、", "|")) {
            val piece = part.trim()
            if (piece.isNotEmpty()) out += piece
        }
        return out.distinct()
    }

    fun titlesAgree(first: String, second: String): Boolean {
        val a = normalize(first)
        val b = normalize(second)
        if (a.isEmpty() || b.isEmpty()) return true
        if (a == b) return true
        // Catalogue titles carry version suffixes ("一番星 (第一颗星)") around the bare name.
        return a.length >= 2 && b.length >= 2 && (a.contains(b) || b.contains(a))
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT).replace(Regex("[\\s\\p{Punct}\\p{IsPunctuation}]"), "")

    private val TITLE_TAG = Regex("(?m)^\\s*\\[ti\\s*:\\s*([^\\]]+)]")
}
