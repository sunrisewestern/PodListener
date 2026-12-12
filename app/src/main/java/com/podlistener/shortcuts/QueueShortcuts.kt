package com.podlistener.shortcuts

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.podlistener.MainActivity
import com.podlistener.R
import com.podlistener.data.db.QueueEntity

/**
 * Launcher shortcuts that act without opening the app: "Resume / Stop", then "Play <queue>", one per
 * queue, in queue order.
 *
 * They are dynamic on purpose. Android starts every shortcut declared in shortcuts.xml with
 * FLAG_ACTIVITY_TASK_ON_HOME, which puts the home screen behind it: used from another app (a side key
 * or routine, an edge panel), that app would be gone once the shortcut closed.
 */
object QueueShortcuts {
    private const val TAG = "QueueShortcuts"
    private const val ID_PREFIX = "play_queue_"

    /**
     * The id it had in shortcuts.xml up to 1.2.1. Samsung Routines saves "static" or "dynamic" along
     * with the id, so a routine set up back then fails until Resume / Stop is picked in it again.
     */
    const val TOGGLE_ID = "toggle_playback"
    private const val TOGGLE_ID_FALLBACK = "toggle_playback_dynamic"

    /** No "user is leaving" for the app in front (it might go picture-in-picture), and no animation. */
    private const val QUIET_FLAGS = Intent.FLAG_ACTIVITY_NO_USER_ACTION or Intent.FLAG_ACTIVITY_NO_ANIMATION

    fun shortcutId(queueId: Long) = "$ID_PREFIX$queueId"

    fun queueIdOf(shortcutId: String): Long? = shortcutId.removePrefix(ID_PREFIX).takeIf { shortcutId.startsWith(ID_PREFIX) }?.toLongOrNull()

    fun intent(context: Context, queueId: Long): Intent =
        Intent(context, ShortcutActionActivity::class.java)
            .setAction(MainActivity.ACTION_PLAY_QUEUE)
            .putExtra(MainActivity.EXTRA_QUEUE_ID, queueId)
            .addFlags(QUIET_FLAGS)

    fun toggleIntent(context: Context): Intent =
        Intent(context, ShortcutActionActivity::class.java)
            .setAction(MainActivity.ACTION_TOGGLE_PLAYBACK)
            .addFlags(QUIET_FLAGS)

    /** What was last published, so activity restarts don't repeat the IPC (ShortcutManager is rate-limited). */
    @Volatile private var lastSynced: List<Pair<Long, String>>? = null

    /**
     * Publishes Resume / Stop and a shortcut per queue (as many as the launcher allows) and retires
     * those of deleted queues. Call off the main thread.
     */
    fun sync(context: Context, queues: List<QueueEntity>) {
        val key = queues.map { it.id to it.name }
        if (key == lastSynced) return
        runCatching {
            val static = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_MANIFEST).size
            val allPinned = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
            // Pinned while it was still in shortcuts.xml: Android keeps that one, disabled, and refuses its id.
            val toggleIdTaken = allPinned.any { it.id == TOGGLE_ID && it.isImmutable }
            val toggle = buildToggle(context, if (toggleIdTaken) TOGGLE_ID_FALLBACK else TOGGLE_ID)
            // One place goes to Resume / Stop.
            val room = (ShortcutManagerCompat.getMaxShortcutCountPerActivity(context) - static - 1).coerceAtLeast(0)
            val shortcuts = queues.take(room).mapIndexed { rank, queue -> build(context, queue, rank) }
            ShortcutManagerCompat.setDynamicShortcuts(context, listOf(toggle) + shortcuts)
            // Pinned ones can't be removed: disable them if the queue is gone, else keep their label current.
            val pinned = allPinned.filter { it.id.startsWith(ID_PREFIX) }
            val rankOf = queues.withIndex().associate { (i, q) -> shortcutId(q.id) to (i to q) }
            val gone = pinned.filter { it.id !in rankOf }.map { it.id }
            if (gone.isNotEmpty()) ShortcutManagerCompat.disableShortcuts(context, gone, "This queue was deleted")
            val disabledBack = pinned.filter { !it.isEnabled && it.id in rankOf }
            if (disabledBack.isNotEmpty()) {
                ShortcutManagerCompat.enableShortcuts(context, disabledBack.map { rankOf.getValue(it.id).let { (i, q) -> build(context, q, i) } })
            }
            // Pinned but not among the dynamic ones just set: update their label separately.
            val dynamicIds = shortcuts.map { it.id }.toSet()
            val pinnedOnly = pinned.filter { it.id in rankOf && it.id !in dynamicIds }
                .map { rankOf.getValue(it.id).let { (i, q) -> build(context, q, i) } }
            if (pinnedOnly.isNotEmpty()) ShortcutManagerCompat.updateShortcuts(context, pinnedOnly)
            lastSynced = key
        }.onFailure { Log.w(TAG, "Couldn't update queue shortcuts", it) }
    }

    private fun build(context: Context, queue: QueueEntity, rank: Int): ShortcutInfoCompat =
        ShortcutInfoCompat.Builder(context, shortcutId(queue.id))
            .setShortLabel("Play ${queue.name}")
            .setLongLabel("Play queue “${queue.name}”")
            .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_play_queue))
            .setIntent(intent(context, queue.id))
            // After Resume / Stop, which has rank 0.
            .setRank(rank + 1)
            .build()

    private fun buildToggle(context: Context, id: String): ShortcutInfoCompat =
        ShortcutInfoCompat.Builder(context, id)
            .setShortLabel(context.getString(R.string.shortcut_toggle_playback_short))
            .setLongLabel(context.getString(R.string.shortcut_toggle_playback_long))
            .setIcon(IconCompat.createWithResource(context, R.drawable.ic_shortcut_play_pause))
            .setIntent(toggleIntent(context))
            .setRank(0)
            .build()

    private fun label(queue: QueueEntity, max: Int): String {
        val name = queue.name.trim().ifBlank { "queue" }
        return if (name.length <= max) name else name.take(max - 1) + "\u2026"
    }
}
