package com.podlistener.settings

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
data class SwipeConfig(val right: SwipeAction, val left: SwipeAction)
