package btm.m.auraplayer.ui.player

import btm.m.auraplayer.data.PROVIDER_KUGOU
import btm.m.auraplayer.data.PROVIDER_QQ
import btm.m.auraplayer.playback.StreamQuality

/**
 * 音质选项的唯一来源。
 *
 * 播放页的「选择音质」和设置页的「默认播放音质」以前各自写一份列表，结果是设置页漏了 Hi-Res、
 * QQ 少了「较高」、酷狗把 320k 绑到了 exhigh（接口根本不回这一档），保存后 indexOf 回落成 0，
 * 界面上却显示选中「标准」。现在三个音源都从这里取：顺序固定为码率从低到高，文案统一走 [qualityName]。
 */
internal fun qualityCatalog(provider: String): List<StreamQuality> = when (provider) {
    PROVIDER_QQ -> listOf(
        // QQ 的音质解析只产出这几档（parseTrackQualities：128 / 192 / 320 / FLAC / Hi-Res / 臻品系列）。
        StreamQuality.STANDARD,
        StreamQuality.HIGHER,
        StreamQuality.HIGH,
        StreamQuality.LOSSLESS,
        StreamQuality.HIRES,
        StreamQuality.SPATIAL,
        StreamQuality.VIVID,
        StreamQuality.MASTER,
    )
    PROVIDER_KUGOU -> listOf(
        // 酷狗只有三档真实可用：128 MP3 / 320 MP3 / FLAC（qualityDetails 逐档探测得出）。
        StreamQuality.STANDARD,
        StreamQuality.HIGHER,
        StreamQuality.LOSSLESS,
    )
    else -> listOf(
        // 网易云的 song/music/detail 会额外给出杜比全景声与超清母带。
        StreamQuality.STANDARD,
        StreamQuality.HIGHER,
        StreamQuality.HIGH,
        StreamQuality.LOSSLESS,
        StreamQuality.HIRES,
        StreamQuality.SPATIAL,
        StreamQuality.SURROUND,
        StreamQuality.DOLBY,
        StreamQuality.VIVID,
        StreamQuality.MASTER,
    )
}

/**
 * 按目录顺序排列接口返回的音质。单曲可用音质由接口决定（有的歌没有母带），
 * 但相对顺序必须和设置页一致，否则同一个下拉框在不同入口读起来像两套东西。
 */
internal fun canonicalQualityOrder(levels: List<btm.m.auraplayer.playback.CloudQuality>) =
    levels.distinctBy { it.quality }.sortedBy { it.quality.ordinal }

/** 三个音源各自的完整目录（网易云的 provider 是空串，用命名函数挡掉这个细节）。 */
internal fun neteaseQualityCatalog(): List<StreamQuality> = qualityCatalog("")
internal fun qqQualityCatalog(): List<StreamQuality> = qualityCatalog(PROVIDER_QQ)
internal fun kugouQualityCatalog(): List<StreamQuality> = qualityCatalog(PROVIDER_KUGOU)