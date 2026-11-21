package com.podlistener.ui.podcast

import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState

enum class EpisodeSort(val label: String) {
    DATE_DESC("Newest first"),
    DATE_ASC("Oldest first"),
    DURATION_ASC("Shortest first"),
    DURATION_DESC("Longest first"),
    TITLE_ASC("Title (A–Z)"),
    TITLE_DESC("Title (Z–A)");

    companion object {
        fun fromName(raw: String?): EpisodeSort =
            entries.firstOrNull { it.name == raw } ?: DATE_DESC
    }
}

enum class PlayedFilter(val label: String) {
    ALL("All"),
    UNPLAYED("Unplayed"),
    IN_PROGRESS("In progress"),
    PLAYED("Played"),
}

data class EpisodeFilter(
    val played: PlayedFilter = PlayedFilter.ALL,
    val downloadedOnly: Boolean = false,
    val queuedOnly: Boolean = false,
) {
    val isActive: Boolean
        get() = played != PlayedFilter.ALL || downloadedOnly || queuedOnly

    fun encode(): String = buildList {
        if (played != PlayedFilter.ALL) add("played:${played.name}")
        if (downloadedOnly) add("downloaded")
        if (queuedOnly) add("queued")
    }.joinToString(",")

    companion object {
        fun decode(raw: String?): EpisodeFilter {
            if (raw.isNullOrBlank()) return EpisodeFilter()
            var played = PlayedFilter.ALL
            var downloadedOnly = false
            var queuedOnly = false
            raw.split(',').forEach { token ->
                val t = token.trim()
                when {
                    t.startsWith("played:") -> {
                        val name = t.removePrefix("played:")
                        PlayedFilter.entries.firstOrNull { it.name == name }?.let { played = it }
                    }
                    t == "downloaded" -> downloadedOnly = true
                    t == "queued" -> queuedOnly = true
                }
            }
            return EpisodeFilter(
                played = played,
                downloadedOnly = downloadedOnly,
                queuedOnly = queuedOnly,
            )
        }
    }
}

fun filterAndSortEpisodes(
    episodes: List<EpisodeEntity>,
    queuedIds: Set<Long>,
    filter: EpisodeFilter,
    sort: EpisodeSort,
): List<EpisodeEntity> {
    val filtered = if (!filter.isActive) {
        episodes
    } else {
        episodes.filter { ep ->
            val playedMatch = when (filter.played) {
                PlayedFilter.ALL -> true
                PlayedFilter.UNPLAYED -> ep.state != EpisodeState.PLAYED
                PlayedFilter.IN_PROGRESS -> ep.state != EpisodeState.PLAYED && ep.position > 0L
                PlayedFilter.PLAYED -> ep.state == EpisodeState.PLAYED
            }
            val downloadedMatch = !filter.downloadedOnly || ep.downloadState == DownloadState.DOWNLOADED
            val queuedMatch = !filter.queuedOnly || ep.id in queuedIds
            playedMatch && downloadedMatch && queuedMatch
        }
    }
    return filtered.sortedWith(comparatorFor(sort))
}

private fun comparatorFor(sort: EpisodeSort): Comparator<EpisodeEntity> = when (sort) {
    EpisodeSort.DATE_DESC -> compareBy<EpisodeEntity> { it.pubDate == null }
        .thenByDescending { it.pubDate ?: Long.MIN_VALUE }
        .thenByDescending { it.id }

    EpisodeSort.DATE_ASC -> compareBy<EpisodeEntity> { it.pubDate == null }
        .thenBy { it.pubDate ?: Long.MAX_VALUE }
        .thenBy { it.id }

    EpisodeSort.DURATION_ASC -> compareBy<EpisodeEntity> { it.duration <= 0L }
        .thenBy { it.duration }
        .thenByDescending { it.pubDate ?: Long.MIN_VALUE }
        .thenByDescending { it.id }

    EpisodeSort.DURATION_DESC -> compareBy<EpisodeEntity> { it.duration <= 0L }
        .thenByDescending { it.duration }
        .thenByDescending { it.pubDate ?: Long.MIN_VALUE }
        .thenByDescending { it.id }

    EpisodeSort.TITLE_ASC -> compareBy<EpisodeEntity, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
        .thenByDescending { it.pubDate ?: Long.MIN_VALUE }
        .thenByDescending { it.id }

    EpisodeSort.TITLE_DESC -> compareByDescending<EpisodeEntity, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
        .thenByDescending { it.pubDate ?: Long.MIN_VALUE }
        .thenByDescending { it.id }
}
