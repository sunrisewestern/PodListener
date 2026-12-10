package com.podlistener

import android.util.Xml
import com.podlistener.data.feed.FeedFetchException
import com.podlistener.data.feed.FeedFetcher
import com.podlistener.data.feed.FeedParser
import com.podlistener.data.feed.FetchedFeed
import com.podlistener.data.feed.ParsedFeed

/** Serves canned XML by URL through the real parser, so UI tests never touch the network. */
class FakeFeedFetcher : FeedFetcher {
    private val parser = FeedParser { Xml.newPullParser() }
    val feeds = mutableMapOf<String, String>()

    /** URLs that answer "304 Not Modified" to a conditional request. */
    val notModified = mutableSetOf<String>()
    /** ETag the fake server sends per URL, and the last validators a caller sent. */
    val etags = mutableMapOf<String, String>()
    var lastValidators: Pair<String?, String?>? = null

    override suspend fun fetch(url: String): ParsedFeed {
        val xml = feeds[url] ?: throw FeedFetchException("The server answered HTTP 404")
        return parser.parse(xml.byteInputStream(), "UTF-8", url)
    }

    override suspend fun fetchIfChanged(url: String, etag: String?, lastModified: String?): FetchedFeed? {
        lastValidators = etag to lastModified
        if (url in notModified && etag != null) return null
        return FetchedFeed(fetch(url), etags[url], null)
    }

    companion object {
        const val URL = "https://test.example/feed.xml"

        /** No image URLs: Coil would try the network. */
        fun rss(title: String, vararg episodes: Pair<String, String>) = rssWithMedia(
            title,
            *episodes.map { (guid, epTitle) -> Triple(guid, epTitle, "https://test.example/$guid.mp3") }.toTypedArray(),
        )

        /** Episodes as (guid, title, enclosure URL); [notes] maps guid → HTML show notes. */
        fun rssWithMedia(
            title: String,
            vararg episodes: Triple<String, String, String>,
            notes: Map<String, String> = emptyMap(),
        ) = buildString {
            append("""<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel>""")
            append("<title>$title</title><itunes:author>Test Author</itunes:author>")
            append("<description>About $title</description>")
            episodes.forEachIndexed { i, (guid, epTitle, mediaUrl) ->
                // Earlier entries are newer.
                val day = 28 - i
                append("<item><title>$epTitle</title><guid>$guid</guid>")
                notes[guid]?.let { append("<description><![CDATA[$it]]></description>") }
                append("<pubDate>Mon, $day Oct 2024 10:00:00 +0000</pubDate>")
                append("""<enclosure url="$mediaUrl" type="audio/mpeg"/>""")
                append("<itunes:duration>30:00</itunes:duration></item>")
            }
            append("</channel></rss>")
        }
    }
}

/**
 * Builds a container on an in-memory DB and test-only prefs and installs it as the app's container,
 * so the playback service (which reads the app container) never sees the real data either.
 */
/** A metronome with its own settings file, reset to the defaults (and stopped) for each test. */
fun testMetronome(context: android.content.Context): com.podlistener.metronome.Metronome {
    (context.applicationContext as PodListenerApp).containerFlow.value?.metronome?.stop()
    context.getSharedPreferences("metronome-test", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    return com.podlistener.metronome.Metronome(context, "metronome-test").also {
        it.onStarted = { com.podlistener.metronome.MetronomeService.start(context) }
    }
}

fun installTestContainer(
    fetcher: FakeFeedFetcher,
    database: com.podlistener.data.db.AppDatabase? = null,
    wearLink: com.podlistener.wear.WearLink? = null,
    /** Update checks go here; the default goes nowhere, so no test reaches GitHub. */
    latestReleaseUrl: String = "http://127.0.0.1:9/releases/latest",
): AppContainer {
    val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
    val prefsName = "playback-test"
    context.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE).edit().clear().commit()
    val container = AppContainer(
        context = context,
        database = database ?: com.podlistener.data.db.AppDatabase.inMemory(context),
        feedFetcher = fetcher,
        playbackPrefs = com.podlistener.playback.PlaybackPrefs(context, prefsName),
        episodeFiles = com.podlistener.download.EpisodeFiles(
            java.io.File(context.cacheDir, "test-episodes").apply { deleteRecursively() },
        ),
        askForNotificationPermission = false,
        wearLink = wearLink,
        settings = com.podlistener.settings.AppSettings(context, "settings-test").apply {
            update { com.podlistener.settings.SettingsValues() } // defaults for every test
        },
        metronome = testMetronome(context),
        latestReleaseUrl = latestReleaseUrl,
    )
    (context.applicationContext as PodListenerApp).container = container
    return container
}
