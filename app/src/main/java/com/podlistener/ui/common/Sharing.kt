package com.podlistener.ui.common

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.widget.Toast
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.FeedEntity

/** Sharing episodes and podcasts: the system share sheet, or the link copied to the clipboard. */
object Sharing {

    /** The page people should open: the episode's web page, else its audio file. */
    fun episodeLink(episode: EpisodeEntity): String = webLink(episode.link) ?: episode.mediaUrl

    /** The podcast's website, else its RSS feed. */
    fun podcastLink(feed: FeedEntity): String = webLink(feed.link) ?: feed.url

    /** Only absolute web links: feeds sometimes carry relative or junk <link> values. */
    private fun webLink(raw: String?): String? = raw?.trim()?.takeIf {
        it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
    }

    fun episodeText(episode: EpisodeEntity, feed: FeedEntity?): String = buildString {
        append(episode.title)
        feed?.title?.takeIf { it.isNotBlank() }?.let { append(" — ").append(it) }
        append('\n').append(episodeLink(episode))
    }

    fun podcastText(feed: FeedEntity): String = buildString {
        val link = podcastLink(feed)
        append(feed.title)
        append('\n').append(link)
        if (link != feed.url) append("\nRSS: ").append(feed.url)
    }

    fun share(context: Context, subject: String, text: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TITLE, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(send, "Share").apply {
            if (context.findActivity() == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(chooser)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "No app to share with", Toast.LENGTH_SHORT).show()
        }
    }

    fun copy(context: Context, label: String, text: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        // Android 13+ shows its own confirmation for clipboard writes.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, "Link copied", Toast.LENGTH_SHORT).show()
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
