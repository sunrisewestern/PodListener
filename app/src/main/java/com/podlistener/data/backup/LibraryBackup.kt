package com.podlistener.data.backup

import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import kotlin.math.roundToInt

enum class BackupSource { ANTENNAPOD, PODLISTENER }

/**
 * A library read from a backup file, whatever app wrote it. Keys are the ids in the backup file,
 * only used to link queues to episodes.
 */
data class LibraryBackup(
    val source: BackupSource,
    val feeds: List<BackupFeed>,
    /** Feeds in the file that aren't restored (AntennaPod: archived, previews, local folders). */
    val skippedFeeds: Int,
    val queues: List<BackupQueue>,
    val tagOrder: List<String> = emptyList(),
) {
    /**
     * PodListener backups carry each episode's full details, so podcasts are restored without
     * downloading their feeds (works offline; the next refresh updates them).
     */
    val selfContained: Boolean get() = source == BackupSource.PODLISTENER
}

data class BackupFeed(
    val key: Long,
    val url: String,
    /** The feed's own title. */
    val title: String,
    /** The user's name for the podcast, null when not renamed. */
    val customTitle: String?,
    val author: String? = null,
    val description: String? = null,
    val imageUrl: String? = null,
    val link: String? = null,
    /** Null = the global speed. */
    val playbackSpeed: Float?,
    val skipIntroSeconds: Int,
    val skipEndingSeconds: Int,
    /** Null when the backup doesn't say (AntennaPod): the podcast keeps its setting here. */
    val autoDownload: Boolean?,
    val keepUpdated: Boolean,
    val notifyNewEpisodes: Boolean,
    val autoAddToInbox: Boolean = true,
    val tags: List<String>,
    val episodes: List<BackupEpisode>,
    val episodeSort: String = "DATE_DESC",
    val episodeFilter: String = "",
) {
    val displayTitle: String get() = customTitle ?: title
}

data class BackupEpisode(
    val key: Long,
    val guid: String?,
    val title: String?,
    val mediaUrl: String?,
    val state: EpisodeState,
    /** Milliseconds. */
    val position: Long,
    /** Epoch millis, 0 if never. */
    val lastPlayed: Long,
    /** Everything needed to recreate the episode without its feed; null for AntennaPod. */
    val details: EpisodeDetails? = null,
) {
    /**
     * Copies the backup's listening state onto [episode], without undoing what was done here:
     * played stays played, the more recently played position wins, and an episode already taken
     * out of the inbox here doesn't go back in. [justAdded] = the episode came from a subscription
     * the restore itself just made, so the backup's state simply applies.
     */
    fun applyTo(episode: EpisodeEntity, justAdded: Boolean = false): EpisodeEntity {
        val played = state == EpisodeState.PLAYED || episode.state == EpisodeState.PLAYED
        val listenedHere = episode.position > 0 || episode.lastPlayed > 0
        val oursIsNewer = episode.lastPlayed > lastPlayed && episode.position > 0
        return episode.copy(
            state = when {
                played -> EpisodeState.PLAYED
                state == EpisodeState.NEW && (listenedHere || (!justAdded && episode.state != EpisodeState.NEW)) ->
                    EpisodeState.UNPLAYED
                else -> state
            },
            position = when {
                played -> 0
                oursIsNewer -> episode.position
                position > 0 -> position
                else -> episode.position
            },
            lastPlayed = maxOf(episode.lastPlayed, lastPlayed),
        )
    }

    /** A new episode row for [feedId] from a self-contained backup, or null if it lacks a media URL. */
    fun toEntity(feedId: Long): EpisodeEntity? {
        val d = details ?: return null
        val media = mediaUrl ?: return null
        return EpisodeEntity(
            feedId = feedId,
            guid = guid?.takeIf { it.isNotBlank() } ?: media,
            title = title.orEmpty(),
            description = d.description,
            pubDate = d.pubDate,
            duration = d.duration,
            mediaUrl = media,
            mediaType = d.mediaType,
            mediaSize = d.mediaSize,
            imageUrl = d.imageUrl,
            link = d.link,
            state = state,
            position = if (state == EpisodeState.PLAYED) 0 else position.coerceAtLeast(0),
            lastPlayed = lastPlayed,
        )
    }
}

data class EpisodeDetails(
    val description: String?,
    val pubDate: Long?,
    val duration: Long,
    val mediaType: String?,
    val mediaSize: Long,
    val imageUrl: String?,
    val link: String?,
)

/** [isDefault] = "Up next" (AntennaPod's single queue goes there). */
data class BackupQueue(val name: String, val isDefault: Boolean, val episodeKeys: List<Long>)

class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

object BackupMapping {
    /** AntennaPod joins a feed's tags with the ASCII record separator; "#root" marks the top level. */
    private const val TAG_SEPARATOR = '\u001e'
    private const val ROOT_TAG = "#root"
    private const val MIN_SPEED = 0.25f
    private const val MAX_SPEED = 4f

    fun parseAntennaPodTags(raw: String?): List<String> =
        raw.orEmpty().split(TAG_SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() && it != ROOT_TAG }.distinct()

    /** Rounds float noise (1.2000000476…) to 2 decimals; <= 0 or not finite means "global speed". */
    fun speed(raw: Double?): Float? =
        raw?.takeIf { it.isFinite() && it > 0 }?.let { (it * 100).roundToInt() / 100f }?.coerceIn(MIN_SPEED, MAX_SPEED)

    /**
     * Pairs backup episodes with this app's episodes of the same podcast: by guid first, then by
     * enclosure URL, then by title when only one episode has it. Each of ours is used once.
     */
    fun match(ours: List<EpisodeEntity>, theirs: List<BackupEpisode>): Map<BackupEpisode, EpisodeEntity> {
        val byGuid = ours.associateBy { it.guid }
        val byMedia = ours.groupBy { it.mediaUrl }.filterValues { it.size == 1 }.mapValues { it.value.single() }
        val byTitle = ours.groupBy { normalizeTitle(it.title) }.filterValues { it.size == 1 }.mapValues { it.value.single() }
        val used = mutableSetOf<Long>()
        val result = mutableMapOf<BackupEpisode, EpisodeEntity>()
        // One pass per key, so a later exact match isn't taken by an earlier fuzzy one.
        fun pass(candidates: List<BackupEpisode>, find: (BackupEpisode) -> EpisodeEntity?) = candidates.filter { b ->
            val hit = find(b)?.takeIf { it.id !in used }
            if (hit != null) {
                used += hit.id
                result[b] = hit
            }
            hit == null
        }
        val left = pass(theirs) { b -> b.guid?.takeIf { it.isNotBlank() }?.let(byGuid::get) }
        val stillLeft = pass(left) { b -> b.mediaUrl?.let(byMedia::get) }
        pass(stillLeft) { b -> b.title?.let { byTitle[normalizeTitle(it)] } }
        return result
    }

    private fun normalizeTitle(title: String) = title.trim().replace(Regex("\\s+"), " ").lowercase()
}
