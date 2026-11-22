package com.podlistener.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.podlistener.PodListenerApp
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Serves podcast and episode artwork to Android Auto, which loads browse-tree icons only from
 * content URIs. URIs name a feed or an episode (`content://<authority>/feed/12`), never a web
 * address, so the provider can only hand out artwork the library already has.
 *
 * Not exported: [PlaybackService] grants read access to the car browsers it serves.
 * Images are fetched once, scaled down to car-screen size and kept in the cache directory.
 */
class ArtworkProvider : ContentProvider() {

    enum class Kind(val path: String) { FEED("feed"), EPISODE("episode") }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        val app = context?.applicationContext as? PodListenerApp ?: throw FileNotFoundException()
        val url = runBlocking { imageUrlFor(app, uri) } ?: throw FileNotFoundException("No artwork for $uri")
        val file = cachedFile(app, url)
        // One fetch per image: a podcast's episodes often all fall back to the same cover.
        synchronized(locks.computeIfAbsent(url) { Any() }) {
            if (!file.exists()) {
                val failedAt = failures[url]
                if (failedAt != null && SystemClock.elapsedRealtime() - failedAt < RETRY_AFTER_MS) {
                    throw FileNotFoundException("Artwork failed recently")
                }
                if (!fetch(app, url, file)) {
                    failures[url] = SystemClock.elapsedRealtime()
                    throw FileNotFoundException("Could not load artwork")
                }
                failures.remove(url)
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private suspend fun imageUrlFor(app: PodListenerApp, uri: Uri): String? {
        val segments = uri.pathSegments
        if (segments.size != 2) return null
        val id = segments[1].toLongOrNull() ?: return null
        val repo = app.container.feedRepository
        return when (segments[0]) {
            Kind.FEED.path -> repo.getFeed(id)?.imageUrl
            Kind.EPISODE.path -> repo.getEpisode(id)?.let { it.imageUrl ?: repo.getFeed(it.feedId)?.imageUrl }
            else -> null
        }?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    /** Downloads [url] to a temp file, scales it to car size and moves the JPEG into [target]. */
    private fun fetch(app: PodListenerApp, url: String, target: File): Boolean {
        val dir = target.parentFile ?: return false
        dir.mkdirs()
        // createTempFile needs a prefix of at least 3 characters.
        val download = runCatching { File.createTempFile("download-", ".tmp", dir) }.getOrElse { return false }
        val scaled = runCatching { File.createTempFile("scaled-", ".tmp", dir) }.getOrElse { download.delete(); return false }
        try {
            val client = app.container.httpClient.newBuilder().callTimeout(FETCH_TIMEOUT_S, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                if (body.contentLength() > MAX_DOWNLOAD_BYTES) return false
                body.byteStream().use { input ->
                    download.outputStream().use { out ->
                        val buffer = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > MAX_DOWNLOAD_BYTES) return false
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(download.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= TARGET_SIZE_PX) sample *= 2
            val bitmap = BitmapFactory.decodeFile(download.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return false
            val ok = try {
                scaled.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            } finally {
                bitmap.recycle()
            }
            return ok && scaled.length() > 0 && scaled.renameTo(target)
        } catch (e: Exception) {
            Log.w(TAG, "Artwork fetch failed", e)
            return false
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Artwork too large", e)
            return false
        } finally {
            download.delete()
            scaled.delete()
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val TAG = "ArtworkProvider"
        private const val TARGET_SIZE_PX = 512
        private const val MAX_DOWNLOAD_BYTES = 10L * 1024 * 1024
        private const val FETCH_TIMEOUT_S = 20L
        private const val RETRY_AFTER_MS = 10 * 60_000L

        private val locks = ConcurrentHashMap<String, Any>()
        /** Failed URLs and when, so a broken cover isn't fetched again on every list refresh. */
        private val failures = ConcurrentHashMap<String, Long>()

        fun authority(context: Context) = "${context.packageName}.artwork"

        /**
         * The artwork URI for a feed or episode, or null when it has no web image. [imageUrl] only
         * versions the URI: car screens remember images (and failures) per URI, so a changed
         * cover needs a new one. The provider looks the address up by id, never from the URI.
         */
        fun uri(context: Context, kind: Kind, id: Long, imageUrl: String?): Uri? {
            if (imageUrl == null || !(imageUrl.startsWith("http://") || imageUrl.startsWith("https://"))) return null
            return Uri.Builder().scheme("content").authority(authority(context))
                .appendPath(kind.path).appendPath(id.toString())
                .appendQueryParameter("v", Integer.toHexString(imageUrl.hashCode()))
                .build()
        }

        /**
         * Lets [packageName] (a car media browser) read all artwork, with one prefix grant.
         * False if the package isn't installed.
         */
        fun grantAll(context: Context, packageName: String): Boolean = runCatching {
            val all = Uri.Builder().scheme("content").authority(authority(context)).build()
            context.grantUriPermission(
                packageName,
                all,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }.isSuccess

        /** The cache file for [url]: keyed by the address, so a changed cover is fetched again. */
        fun cachedFile(context: Context, url: String): File {
            val hash = MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
            return File(File(context.cacheDir, "car-artwork"), "$hash.jpg")
        }
    }
}
