package com.podlistener.data

import androidx.room.withTransaction
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.FeedTagEntity
import com.podlistener.data.db.FeedWithCounts
import com.podlistener.data.db.TagEntity
import kotlinx.coroutines.flow.Flow

/** Which subscriptions the grid shows. */
sealed interface SubscriptionFilter {
    data object All : SubscriptionFilter
    data object Untagged : SubscriptionFilter
    data class Tag(val tagId: Long) : SubscriptionFilter
}

class TagRepository(private val db: AppDatabase) {
    private val tags = db.tagDao()
    private val feeds = db.feedDao()

    fun observeTags(): Flow<List<TagEntity>> = tags.observeTags()
    fun observeTagNames(feedId: Long): Flow<List<String>> = tags.observeTagNamesForFeed(feedId)

    fun observeSubscriptions(filter: SubscriptionFilter): Flow<List<FeedWithCounts>> = when (filter) {
        SubscriptionFilter.All -> feeds.observeWithCounts()
        SubscriptionFilter.Untagged -> feeds.observeUntaggedWithCounts()
        is SubscriptionFilter.Tag -> feeds.observeWithCountsForTag(filter.tagId)
    }

    /** Replaces the feed's tags. Names are trimmed and matched case-insensitively to existing tags. */
    suspend fun setTags(feedId: Long, names: Collection<String>) = db.withTransaction {
        tags.clearFeedTags(feedId)
        addTagsInTransaction(feedId, names)
        tags.deleteUnusedTags()
    }

    /** Adds tags, keeping the ones the feed already has (OPML import). */
    suspend fun addTags(feedId: Long, names: Collection<String>) = db.withTransaction {
        addTagsInTransaction(feedId, names)
    }

    suspend fun tagNames(feedId: Long): List<String> = tags.tagNamesForFeed(feedId)

    /** Multi-select edit: adds [add] to every feed and takes [remove] off every feed, keeping their other tags. */
    suspend fun updateTags(feedIds: Collection<Long>, add: Collection<String>, remove: Collection<String>) =
        db.withTransaction {
            val drop = remove.map { it.lowercase() }.toSet()
            feedIds.forEach { feedId ->
                val keep = tags.tagNamesForFeed(feedId).filter { it.lowercase() !in drop }
                tags.clearFeedTags(feedId)
                addTagsInTransaction(feedId, keep + add)
            }
            tags.deleteUnusedTags()
        }

    private suspend fun addTagsInTransaction(feedId: Long, names: Collection<String>) {
        val ids = normalize(names).map { name -> tags.findByName(name)?.id ?: tags.insertTag(TagEntity(name = name)) }
        tags.insertFeedTags(ids.map { FeedTagEntity(feedId, it) })
    }

    companion object {
        fun normalize(names: Collection<String>): List<String> =
            names.map { it.trim().replace(Regex("\\s+"), " ") }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
    }
}
