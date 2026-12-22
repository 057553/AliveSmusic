package btm.m.auraplayer.lyrics

/** 歌词匹配来源：默认自动；手动选定后优先该来源，失败时回退自动匹配。 */
enum class LyricsMatchSource(val preferenceValue: String) {
    AUTO("auto"),
    QQ("qq"),
    NETEASE("netease"),
    KUGOU("kugou"),
    KUWO("kuwo"),
    LRCLIB("lrclib");

    companion object {
        fun fromPreference(value: String?): LyricsMatchSource =
            entries.firstOrNull { it.preferenceValue == value } ?: AUTO
    }
}
