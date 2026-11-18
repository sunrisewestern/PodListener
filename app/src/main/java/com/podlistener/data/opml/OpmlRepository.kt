package com.podlistener.data.opml

import com.podlistener.data.FeedRepository
import com.podlistener.data.SubscribeResult
import com.podlistener.data.TagRepository
import com.podlistener.data.db.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream

sealed interface ImportState {
    data class Running(val done: Int, val total: Int) : ImportState
    data class Finished(val added: Int, val alreadySubscribed: Int, val failed: List<String>) : ImportState
    data class Error(val message: String) : ImportState
}

/**
 * OPML import/export. Imports run on the app scope so leaving the Settings screen doesn't stop them;
 * [importState] reports progress to whoever is watching.
 */
class OpmlRepository(
    private val db: AppDatabase,
    private val feeds: FeedRepository,
    private val tags: TagRepository,
    private val opml: Opml,
    private val scope: CoroutineScope,
) {
    private val _importState = MutableStateFlow<ImportState?>(null)
    val importState: StateFlow<ImportState?> = _importState.asStateFlow()
    private var job: Job? = null

    /** Parses right away (so a bad file fails fast), then subscribes one feed at a time. */
    fun startImport(input: InputStream): Job? {
        if (job?.isActive == true) return null
        val entries = try {
            input.use { opml.parse(it) }
        } catch (e: OpmlException) {
            _importState.value = ImportState.Error(e.message ?: "Couldn't read the file")
            return null
        }
        return scope.launch { import(entries) }.also { job = it }
    }

    suspend fun import(entries: List<OpmlFeed>): ImportState.Finished {
        var added = 0
        var existing = 0
        val failed = mutableListOf<String>()
        entries.forEachIndexed { i, entry ->
            _importState.value = ImportState.Running(i, entries.size)
            when (val result = feeds.subscribe(entry.url)) {
                is SubscribeResult.Subscribed -> {
                    added++
                    tags.addTags(result.feedId, entry.tags)
                }
                is SubscribeResult.AlreadySubscribed -> {
                    existing++
                    tags.addTags(result.feedId, entry.tags)
                }
                is SubscribeResult.Failed -> failed += entry.title ?: entry.url
            }
        }
        return ImportState.Finished(added, existing, failed).also { _importState.value = it }
    }

    fun clearImportState() {
        if (_importState.value !is ImportState.Running) _importState.value = null
    }

    suspend fun export(out: OutputStream): Int {
        val all = db.feedDao().getAll().sortedBy { it.title.lowercase() }
        val export = all.map { Opml.Companion.ExportFeed(it.url, it.title, it.link, tags.tagNames(it.id)) }
        out.bufferedWriter(Charsets.UTF_8).use { Opml.write(export, it) }
        return export.size
    }
}
