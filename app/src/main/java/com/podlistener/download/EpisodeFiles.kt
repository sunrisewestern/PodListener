package com.podlistener.download

import java.io.File

/**
 * Where downloaded episodes live: `<dir>/<episodeId>.<ext>`, written as `.part` first.
 * [roots] are the candidate locations (phone storage, SD cards: app-specific dirs, so no storage
 * permission); [currentIndex] picks the one new downloads go to. Files in any root stay valid,
 * so changing the location doesn't strand older downloads. Tests pass a single temp dir.
 */
class EpisodeFiles(private val roots: () -> List<File>, private val currentIndex: () -> Int) {

    constructor(dir: File) : this({ listOf(dir) }, { 0 })

    data class Location(val index: Int, val label: String, val dir: File, val freeBytes: Long)

    val dir: File get() = roots().let { it.getOrNull(currentIndex()) ?: it.first() }

    fun locations(): List<Location> = roots().mapIndexed { i, root ->
        val label = when {
            i == 0 -> "Phone storage"
            roots().size > 2 -> "SD card $i"
            else -> "SD card"
        }
        Location(i, label, root, root.parentFile?.usableSpace ?: root.usableSpace)
    }

    fun fileFor(episodeId: Long, mediaUrl: String, mediaType: String?): File {
        dir.mkdirs()
        return File(dir, "$episodeId.${extension(mediaUrl, mediaType)}")
    }

    fun partFor(file: File) = File(file.path + ".part")

    /** Which version of the server's file the `.part` came from, so a resume never mixes two versions. */
    fun versionFor(file: File) = File(file.path + ".version.part")

    /** How many runs in a row got nothing; next to the `.part`, so it survives restarts and goes with it. */
    fun triesFor(file: File) = File(file.path + ".tries.part")

    fun delete(path: String?) {
        if (path == null) return
        val file = File(path)
        // Only ever delete inside one of our own directories.
        if (roots().any { file.canonicalPath.startsWith(it.canonicalPath + File.separator) }) {
            file.delete()
            partFor(file).delete()
            versionFor(file).delete()
        }
    }

    /** Deletes any partial download for [episodeId], whatever its extension. */
    fun deletePartial(episodeId: Long) {
        roots().forEach { root ->
            root.listFiles { f -> f.name.startsWith("$episodeId.") && f.name.endsWith(".part") }?.forEach { it.delete() }
        }
    }

    companion object {
        private val knownTypes = mapOf(
            "audio/mpeg" to "mp3",
            "audio/mp3" to "mp3",
            "audio/mp4" to "m4a",
            "audio/x-m4a" to "m4a",
            "audio/aac" to "aac",
            "audio/ogg" to "ogg",
            "audio/opus" to "opus",
            "audio/wav" to "wav",
            "audio/x-wav" to "wav",
            "video/mp4" to "mp4",
        )

        fun extension(mediaUrl: String, mediaType: String?): String {
            val fromUrl = mediaUrl.substringBefore('?').substringBefore('#').substringAfterLast('/')
                .substringAfterLast('.', missingDelimiterValue = "").lowercase()
            if (fromUrl.matches(Regex("[a-z0-9]{2,4}"))) return fromUrl
            return mediaType?.lowercase()?.let(knownTypes::get) ?: "media"
        }
    }
}
