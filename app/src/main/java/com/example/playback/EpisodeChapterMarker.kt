package com.example.playback

/**
 * Tipe segmen chapter episode yang dapat diisi dari metadata backend maupun fallback heuristik lokal.
 */
enum class ChapterSegmentType {
    INTRO,
    RECAP,
    OUTRO,
    MAIN
}

/**
 * Penanda rentang waktu chapter pada sebuah episode.
 */
data class EpisodeChapterMarker(
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val type: ChapterSegmentType
) {
    val isSkippable: Boolean
        get() = type == ChapterSegmentType.INTRO ||
            type == ChapterSegmentType.RECAP ||
            type == ChapterSegmentType.OUTRO

    fun contains(positionMs: Long): Boolean =
        endMs > startMs && positionMs in startMs until endMs

    fun skipActionLabel(): String = when (type) {
        ChapterSegmentType.INTRO -> "Lewati Intro"
        ChapterSegmentType.RECAP -> "Lewati Rekap"
        ChapterSegmentType.OUTRO -> "Lewati Outro"
        ChapterSegmentType.MAIN -> "Lompat"
    }
}

/**
 * Kumpulan chapter untuk satu episode, mendukung metadata backend maupun fallback intro 85 detik standar.
 */
data class EpisodePlaybackChapters(
    val markers: List<EpisodeChapterMarker> = emptyList()
) {
    fun activeSkippableSegment(positionMs: Long, durationMs: Long): EpisodeChapterMarker? {
        val explicit = markers.firstOrNull { it.isSkippable && it.contains(positionMs) }
        if (explicit != null) return explicit

        // Fallback heuristik intro anime/donghua bila metadata chapter backend belum tersedia
        if (markers.isEmpty() && durationMs > 120_000L && positionMs in 0L until 360_000L) {
            return EpisodeChapterMarker(
                title = "Intro",
                startMs = 0L,
                endMs = (positionMs + 85_000L).coerceAtMost(durationMs),
                type = ChapterSegmentType.INTRO
            )
        }
        return null
    }
}
