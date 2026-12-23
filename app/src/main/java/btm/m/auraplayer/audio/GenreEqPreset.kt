// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.audio

import java.util.Locale

/**
 * 曲风自动匹配 EQ 预设（借鉴 PEACE-MUSIC 的 EqEngine.autoMatch）。
 *
 * 只用歌名 + 歌手文本做关键词匹配，命中后映射到 [BuiltInPresets.all] 里已有的预设，
 * 不新增 DSP 预设、不改任何音频通路；没有命中时返回 null，保持用户当前预设不变。
 * 规则按「越具体越靠前」排序：vocaloid → 日语/动漫 → 具体乐器 → 大类曲风。
 */
internal object GenreEqPreset {
    private data class Rule(val presetId: String, val keywords: List<String>)

    private val RULES = listOf(
        Rule("vocaloid", listOf("vocaloid", "ボカロ", "初音", "hatsune", "miku", "洛天依", "镜音", "巡音", "gumi", "可不")),
        Rule("j_pop", listOf("j-pop", "jpop", "j rock", "j-rock", "japanese", "日语", "日文", "アニソン", "yoasobi", "aimer", "米津玄師", "米津玄师", "yorushika", "ヨルシカ", "宇多田", "藤井風", "藤井风")),
        Rule("anime", listOf("anime", "动漫", "动画", "二次元", "原声带", "soundtrack")),
        Rule("electronic", listOf("electronic", "edm", "电音", "电子音乐", "remix", "dubstep", "techno", "trance", "synthwave", "future bass", "hardstyle", "house music", "dj ") ),
        Rule("rock", listOf("rock", "摇滚", "金属", "metal", "punk", "朋克", "乐队", "linkin", "one ok rock", "nirvana", "green day", "radiohead", "五月天", "beyond")),
        Rule("classical", listOf("classical", "古典", "交响", "symphony", "sonata", "concerto", "协奏", "奏鸣曲", "歌剧", "opera", "bach", "beethoven", "mozart", "chopin", "肖邦", "贝多芬", "莫扎特", "巴赫", "久石让", "德彪西", "柴可夫斯基")),
        Rule("jazz", listOf("jazz", "爵士", "blues", "蓝调", "swing", "bossa", "bebop")),
        Rule("piano", listOf("piano", "钢琴", "钢琴曲", "琴键")),
        Rule("acoustic_guitar", listOf("acoustic guitar", "木吉他", "fingerstyle", "指弹")),
        Rule("electric_guitar", listOf("electric guitar", "电吉他", "guitar solo")),
        Rule("drums", listOf("drum", "drums", "架子鼓", "鼓点", "percussion", "打击乐")),
        Rule("acoustic", listOf("acoustic", "民谣", "folk", "unplugged", "不插电", "吉他弹唱")),
        Rule("bass", listOf("bass guitar", "贝斯", "低音吉他", "slap bass")),
        Rule("live", listOf("live", "现场", "演唱会", "concert")),
        Rule("deep_bass", listOf("hip-hop", "hiphop", "rap", "说唱", "嘻哈", "trap", "r&b", "rnb", "phonk")),
        Rule("warmth", listOf("lofi", "lo-fi", "chill", "睡前", "助眠", "白噪音", "ambient", "轻音乐", "治愈")),
    ).filter { rule -> BuiltInPresets.all.any { it.id == rule.presetId } }

    /** @return 命中的内置预设 id；没有命中返回 null。 */
    fun match(title: String, artist: String): String? {
        val hay = "${title.orEmpty()} ${artist.orEmpty()}".lowercase(Locale.ROOT)
        if (hay.isBlank()) return null
        return RULES.firstOrNull { rule -> rule.keywords.any { hay.contains(it) } }?.presetId
    }
}