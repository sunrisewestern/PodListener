package com.podlistener.playback

/**
 * Works out which queue a spoken request means: "my queue" (or nothing) is the active queue,
 * "commute" or "the commute queue" the queue named that. Case and generic words don't matter.
 */
object QueueVoiceMatch {
    data class NamedQueue(val id: Long, val name: String)

    /** Words around a queue's name in a request: "play my commute queue on PodListener". */
    private val GENERIC = setOf(
        "my", "the", "a", "our", "queue", "queues", "list", "called", "named", "podcast", "podcasts",
        "podlistener", "play", "start", "from", "on", "in", "please", "top", "beginning", "again", "for",
        "me", "it", "now",
    )

    /** The id of the queue [spoken] names, [activeId] when it names none, or null when no queue fits. */
    fun pick(spoken: String?, queues: List<NamedQueue>, activeId: Long): Long? {
        val wanted = significant(spoken)
        if (wanted.isEmpty()) return activeId
        // The exact name ("Up next"), then the name without its generic words ("Morning queue" for "morning").
        queues.firstOrNull { words(it.name) == wanted }?.let { return it.id }
        queues.firstOrNull { significant(it.name) == wanted }?.let { return it.id }
        // Part of a name, when only one queue has it ("home" for "Drive home"). Not the other way round:
        // "highway talk from my commute queue" is about a show, not the Commute queue.
        val wantedText = wanted.joinToString(" ")
        return queues.filter { queue -> " ${significant(queue.name).joinToString(" ")} ".contains(" $wantedText ") }
            .singleOrNull()?.id
    }

    private fun words(text: String?): List<String> =
        text.orEmpty().lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotEmpty() }

    private fun significant(text: String?): List<String> = words(text).filterNot { it in GENERIC }
}
