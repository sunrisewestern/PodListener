package com.podlistener.download

import java.io.File

/**
 * Where downloaded episodes live: `<dir>/<episodeId>.<ext>`, written as `.part` first.
 * The app uses its app-specific external files dir (no storage permission); tests pass a temp dir.
 */
class EpisodeFiles(val dir: File) {

    fun fileFor(episodeId: Long, mediaUrl: String, mediaType: String?): File {
        dir.mkdirs()
        return File(dir, "$episodeId.${extension(mediaUrl, mediaType)}")
    }

    fun partFor(file: File) = File(file.path + ".part")

    fun delete(path: String?) {
        if (path == null) return
        val file = File(path)
        // Only ever delete inside our own directory.
        if (file.canonicalPath.startsWith(dir.canonicalPath + File.separator)) {
            file.delete()
            partFor(file).delete()
        }
    }

    /** Deletes any partial download for [episodeId], whatever its extension. */
    fun deletePartial(episodeId: Long) {
        dir.listFiles { f -> f.name.startsWith("$episodeId.") && f.name.endsWith(".part") }?.forEach { it.delete() }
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
