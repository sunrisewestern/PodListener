package com.podlistener.settings

import com.podlistener.data.db.AppDatabase

/**
 * Where adding an episode puts it in a queue; each queue has its own. "After current playing"
 * goes after the episode playing from that queue, or, when the queue isn't playing, after the
 * one last played from it (the top if there's none).
 */
enum class QueueLocation(val label: String) {
    AFTER_CURRENT("After current playing"),
    TOP("Top"),
    BOTTOM("Bottom"),
    ;

    companion object {
        fun parse(name: String?): QueueLocation = entries.firstOrNull { it.name == name } ?: AFTER_CURRENT
    }
}

/** What swiping an episode row does. Each screen offers its own subset ([SwipeScreen.allowed]). */
enum class SwipeAction(val label: String) {
    NONE("Nothing"),
    REMOVE("Remove"),
    ADD_TO_QUEUE("Add to queue"),
    PLAY_NEXT("Play next"),
    TOGGLE_PLAYED("Mark played / unplayed"),
    DOWNLOAD("Download / delete download"),
}

/** Lists whose episode rows can be swiped. */
enum class SwipeScreen(
    val key: String,
    val label: String,
    val allowed: List<SwipeAction>,
    val default: SwipeConfig,
) {
    INBOX(
        "inbox",
        "Inbox",
        listOf(
            SwipeAction.NONE, SwipeAction.REMOVE, SwipeAction.ADD_TO_QUEUE, SwipeAction.PLAY_NEXT,
            SwipeAction.TOGGLE_PLAYED, SwipeAction.DOWNLOAD,
        ),
        SwipeConfig(right = SwipeAction.ADD_TO_QUEUE, left = SwipeAction.REMOVE),
    ),
    QUEUE(
        "queue",
        "Queue",
        listOf(SwipeAction.NONE, SwipeAction.REMOVE, SwipeAction.PLAY_NEXT, SwipeAction.TOGGLE_PLAYED, SwipeAction.DOWNLOAD),
        SwipeConfig(right = SwipeAction.TOGGLE_PLAYED, left = SwipeAction.REMOVE),
    ),
    PODCAST(
        "podcast",
        "Podcast page",
        listOf(SwipeAction.NONE, SwipeAction.ADD_TO_QUEUE, SwipeAction.PLAY_NEXT, SwipeAction.TOGGLE_PLAYED, SwipeAction.DOWNLOAD),
        SwipeConfig(right = SwipeAction.ADD_TO_QUEUE, left = SwipeAction.TOGGLE_PLAYED),
    ),
}

/** [right] = swipe from start to end (left-to-right), [left] = swipe from end to start. */
data class SwipeConfig(
    val right: SwipeAction,
    val left: SwipeAction,
    val rightQueueId: Long = AppDatabase.DEFAULT_QUEUE_ID,
    val leftQueueId: Long = AppDatabase.DEFAULT_QUEUE_ID,
) {
    fun queueId(rightSwipe: Boolean): Long = if (rightSwipe) rightQueueId else leftQueueId
}

/** Every queue a swipe side targets. */
fun Map<SwipeScreen, SwipeConfig>.targetQueueIds(): Set<Long> =
    values.flatMap { listOf(it.rightQueueId, it.leftQueueId) }.toSet()

/** The same swipes with each target queue id passed through [newId] (queue ids change on restore). */
fun Map<SwipeScreen, SwipeConfig>.remapQueues(newId: (Long) -> Long): Map<SwipeScreen, SwipeConfig> =
    mapValues { (_, config) ->
        config.copy(rightQueueId = newId(config.rightQueueId), leftQueueId = newId(config.leftQueueId))
    }
