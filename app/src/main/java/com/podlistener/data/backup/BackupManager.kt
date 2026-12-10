package com.podlistener.data.backup

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.podlistener.AppContainer
import com.podlistener.PodListenerApp
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.refresh.RefreshWorker
import com.podlistener.settings.remapQueues
import com.podlistener.settings.targetQueueIds
import com.podlistener.widget.PodListenerWidget
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@Serializable
enum class BackupKind(val fileTag: String, val label: String) {
    SETTINGS("settings", "App settings"),
    DATABASE("db", "Podcast database"),
}

/** What a backup holds, read from its manifest.json (or inspected from a legacy .db file). */
@Serializable
data class BackupManifest(
    val kind: BackupKind,
    val createdAt: String,
    val device: String,
    val appVersion: String,
    val counts: Map<String, Int>,
) {
    fun summary(): String = counts.entries.joinToString(", ") { (k, v) -> "$v $k" }
}

@Serializable
data class PrefEntry(
    val t: String,
    val s: String? = null,
    val i: Int? = null,
    val l: Long? = null,
    val f: Float? = null,
    val b: Boolean? = null,
    val set: List<String>? = null,
)

/** A queue by id and name: settings point at queues by id, which differs on another device. */
@Serializable
data class SettingsQueue(val id: Long, val name: String)

@Serializable
data class SettingsPayload(
    val prefs: Map<String, Map<String, PrefEntry>> = emptyMap(),
    /** The queues when the backup was made, to find swipe targets again by name. */
    val queues: List<SettingsQueue> = emptyList(),
)

/** WebDAV folder settings; the password is stored encrypted with [KeyCipher]. */
data class WebDavSettings(val url: String = "", val user: String = "", val password: String = "") {
    val isSet: Boolean get() = url.startsWith("http")

    companion object {
        const val PREFS = "webdav"

        fun load(context: Context): WebDavSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return WebDavSettings(
                url = p.getString("url", "").orEmpty(),
                user = p.getString("user", "").orEmpty(),
                password = p.getString("password", null)?.let { runCatching { KeyCipher.decrypt(it) }.getOrNull() }.orEmpty(),
            )
        }

        fun save(context: Context, s: WebDavSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("url", s.url.trim())
                .putString("user", s.user.trim())
                .putString("password", KeyCipher.encrypt(s.password))
                .apply()
        }
    }
}

/**
 * Builds and restores PodListener backup files.
 *
 * A backup is a zip containing `manifest.json` plus either:
 *  - `settings.json`: AppSettings, PlaybackPrefs (without device-local notification/last-episode state),
 *    WebDAV login (password is included only when the backup is password-encrypted), and the queue
 *    names, so swipe-to-queue targets are found again by name.
 *  - `podlistener.db`: consistent WAL-folded SQLite database snapshot (podcasts, episodes, queues, tags).
 *
 * The zip can be encrypted with [BackupCrypto] (`.plbackup`) or left unencrypted (`.zip`).
 * Legacy unencrypted `.db` database files are also recognized when opening a backup for restore.
 */
class BackupManager(
    private val context: Context,
    private val containerProvider: () -> AppContainer = { (context.applicationContext as PodListenerApp).container },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun fileName(kind: BackupKind, encrypted: Boolean): String =
        "PodListener-${kind.fileTag}-${LocalDateTime.now().format(STAMP)}" +
            if (encrypted) ".plbackup" else ".zip"

    // ---- Create -------------------------------------------------------------------------------

    /** Writes a backup to [out]. Returns its manifest. [password] null = unencrypted zip. */
    suspend fun create(
        kind: BackupKind,
        out: File,
        password: CharArray?,
        progress: (String) -> Unit = {},
    ): BackupManifest {
        val zip = File.createTempFile("podlistener_backup", ".zip", context.cacheDir)
        try {
            lateinit var manifest: BackupManifest
            ZipOutputStream(zip.outputStream().buffered()).use { z ->
                val counts = when (kind) {
                    BackupKind.SETTINGS -> {
                        progress("Collecting app settings…")
                        writeSettings(z, includeSecrets = password != null)
                    }
                    BackupKind.DATABASE -> {
                        progress("Exporting podcast database…")
                        writeDatabase(z)
                    }
                }
                manifest = BackupManifest(
                    kind = kind,
                    createdAt = LocalDateTime.now().withNano(0).toString(),
                    device = "${Build.MANUFACTURER} ${Build.MODEL}",
                    appVersion = runCatching {
                        context.packageManager.getPackageInfo(context.packageName, 0).versionName
                    }.getOrNull().orEmpty(),
                    counts = counts,
                )
                z.putNextEntry(ZipEntry(MANIFEST))
                z.write(json.encodeToString(BackupManifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
            if (password != null) {
                progress("Encrypting…")
                BackupCrypto.encrypt(zip, out, password)
            } else {
                zip.copyTo(out, overwrite = true)
            }
            return manifest
        } finally {
            zip.delete()
        }
    }

    private suspend fun writeSettings(z: ZipOutputStream, includeSecrets: Boolean): Map<String, Int> {
        val container = containerProvider()
        val settingsMap = dumpPrefs(container.settings.prefsName)
        val playbackMap = dumpPrefs(container.playbackPrefs.prefsName, skipKeys = PLAYBACK_EPHEMERAL_KEYS)
        val webdavMap = dumpPrefs(
            WebDavSettings.PREFS,
            secretKeys = if (includeSecrets) WEBDAV_SECRET_KEYS else emptySet(),
            omitKeys = if (includeSecrets) emptySet() else WEBDAV_SECRET_KEYS,
        )
        val payload = SettingsPayload(
            prefs = linkedMapOf(
                CANONICAL_SETTINGS to settingsMap,
                CANONICAL_PLAYBACK to playbackMap,
                WebDavSettings.PREFS to webdavMap,
            ),
            queues = container.queueRepository.allQueues().map { SettingsQueue(it.id, it.name) },
        )
        z.putNextEntry(ZipEntry(SETTINGS_JSON))
        z.write(json.encodeToString(SettingsPayload.serializer(), payload).toByteArray(Charsets.UTF_8))
        z.closeEntry()
        val webdav = WebDavSettings.load(context)
        return buildMap {
            put("settings", settingsMap.size)
            put("playback prefs", playbackMap.size)
            if (webdav.isSet) put("WebDAV config", 1)
        }
    }

    private suspend fun writeDatabase(z: ZipOutputStream): Map<String, Int> {
        val container = containerProvider()
        val tempDb = File.createTempFile("db_snap", ".db", context.cacheDir)
        try {
            val stats = tempDb.outputStream().use { out ->
                PodListenerBackup.exportWithStats(container.database, context.cacheDir, out)
            }
            z.putNextEntry(ZipEntry(DATABASE_ENTRY))
            tempDb.inputStream().buffered().use { it.copyTo(z) }
            z.closeEntry()
            return linkedMapOf(
                "podcasts" to stats.podcasts,
                "episodes" to stats.episodes,
                "queues" to stats.queues,
                "tags" to stats.tags,
            )
        } finally {
            tempDb.delete()
        }
    }

    // ---- Open & Restore -----------------------------------------------------------------------

    data class Opened(
        val zip: File,
        val manifest: BackupManifest,
        val temporary: Boolean,
        val legacyDbFile: File? = null,
    ) {
        fun cleanup() {
            if (temporary) zip.delete()
        }
    }

    /** Decrypts (if needed) or inspects a plain zip / legacy SQLite `.db`. Caller calls [Opened.cleanup]. */
    fun open(file: File, password: CharArray?): Opened {
        if (isSqliteFile(file)) {
            val library = try {
                PodListenerBackup.read(file)
            } catch (e: BackupException) {
                throw IOException(e.message ?: "Not a PodListener database backup", e)
            }
            val episodesCount = library.feeds.sumOf { it.episodes.size }
            val manifest = BackupManifest(
                kind = BackupKind.DATABASE,
                createdAt = "Legacy database file",
                device = "SQLite backup",
                appVersion = "",
                counts = linkedMapOf(
                    "podcasts" to library.feeds.size,
                    "episodes" to episodesCount,
                    "queues" to library.queues.size,
                ),
            )
            return Opened(zip = file, manifest = manifest, temporary = false, legacyDbFile = file)
        }
        val zip = if (BackupCrypto.isEncrypted(file)) {
            password ?: throw WrongPasswordException()
            File.createTempFile("restore", ".zip", context.cacheDir).also {
                try {
                    BackupCrypto.decrypt(file, it, password)
                } catch (e: Exception) {
                    it.delete()
                    throw e
                }
            }
        } else {
            file
        }
        val manifest = try {
            ZipFile(zip).use { z ->
                val e = z.getEntry(MANIFEST) ?: throw IOException("This isn't a PodListener backup (no manifest)")
                val raw = z.getInputStream(e).reader(Charsets.UTF_8).readText()
                json.decodeFromString(BackupManifest.serializer(), raw)
            }
        } catch (e: ZipException) {
            if (zip != file) zip.delete()
            throw IOException("This isn't a PodListener backup file", e)
        } catch (e: Exception) {
            if (zip != file) zip.delete()
            if (e is IOException) throw e
            throw IOException("Couldn't read backup manifest: ${e.message}", e)
        }
        return Opened(zip = zip, manifest = manifest, temporary = zip != file)
    }

    /** Replaces current settings or restores the database from [opened]. */
    suspend fun restore(
        opened: Opened,
        wipeDatabase: Boolean = false,
        progress: (String) -> Unit = {},
    ) {
        if (opened.legacyDbFile != null) {
            restoreDatabaseFile(opened.legacyDbFile, wipeDatabase, progress)
            return
        }
        ZipFile(opened.zip).use { z ->
            when (opened.manifest.kind) {
                BackupKind.SETTINGS -> restoreSettings(z, progress)
                BackupKind.DATABASE -> {
                    val entry = z.getEntry(DATABASE_ENTRY) ?: throw IOException("Backup is missing $DATABASE_ENTRY")
                    val tempDb = File.createTempFile("restore_db", ".db", context.cacheDir)
                    try {
                        progress("Extracting database…")
                        z.getInputStream(entry).use { inp -> tempDb.outputStream().use { inp.copyTo(it) } }
                        restoreDatabaseFile(tempDb, wipeDatabase, progress)
                    } finally {
                        tempDb.delete()
                        File(tempDb.path + "-journal").delete()
                    }
                }
            }
        }
    }

    private suspend fun restoreSettings(z: ZipFile, progress: (String) -> Unit) {
        val entry = z.getEntry(SETTINGS_JSON) ?: throw IOException("Backup is missing $SETTINGS_JSON")
        progress("Applying app settings…")
        val raw = z.getInputStream(entry).reader(Charsets.UTF_8).readText()
        val payload = json.decodeFromString(SettingsPayload.serializer(), raw)
        val container = containerProvider()

        payload.prefs[CANONICAL_SETTINGS]?.let { values ->
            loadPrefs(container.settings.prefsName, values, clearExisting = true)
        }
        payload.prefs[CANONICAL_PLAYBACK]?.let { values ->
            loadPrefs(
                container.playbackPrefs.prefsName,
                values.filterKeys { it !in PLAYBACK_EPHEMERAL_KEYS },
                clearExisting = false,
            )
        }
        payload.prefs[WebDavSettings.PREFS]?.let { values ->
            val currentDav = WebDavSettings.load(context)
            val incomingUrl = values["url"]?.s.orEmpty().trim()
            val incomingUser = values["user"]?.s.orEmpty().trim()
            val hasPasswordInBackup = values.containsKey("password")
            loadPrefs(
                WebDavSettings.PREFS,
                values,
                clearExisting = true,
                secretKeys = WEBDAV_SECRET_KEYS,
            )
            if (!hasPasswordInBackup && currentDav.isSet &&
                incomingUrl == currentDav.url && incomingUser == currentDav.user && currentDav.password.isNotEmpty()
            ) {
                prefs(WebDavSettings.PREFS).edit()
                    .putString("password", KeyCipher.encrypt(currentDav.password))
                    .commit()
            }
        }

        container.settings.reload()
        restoreSwipeQueues(payload.queues)
        container.playbackPrefs.reload()
        RefreshWorker.schedule(context, container.settings.current, replace = true)
        PodListenerWidget.updateAll(context)
        runCatching { AutoBackupScheduler.sync(context, replace = true) }
    }

    /**
     * Points the restored swipe targets at this device's queues: by the name the backup gave the
     * queue (creating it if missing), else the same id if that queue exists here, else the default.
     */
    private suspend fun restoreSwipeQueues(backupQueues: List<SettingsQueue>) {
        val container = containerProvider()
        val namesById = backupQueues.associate { it.id to it.name }
        val resolved = container.settings.current.swipes.targetQueueIds().associateWith { id ->
            val name = namesById[id]
            when {
                id == DEFAULT_QUEUE_ID -> DEFAULT_QUEUE_ID
                !name.isNullOrBlank() -> container.queueRepository.findOrCreate(name)
                container.queueRepository.exists(id) -> id
                else -> DEFAULT_QUEUE_ID
            }
        }
        if (resolved.any { (old, new) -> old != new }) {
            container.settings.update { values ->
                values.copy(swipes = values.swipes.remapQueues { id -> resolved[id] ?: id })
            }
        }
    }

    private suspend fun restoreDatabaseFile(
        dbFile: File,
        wipeDatabase: Boolean,
        progress: (String) -> Unit,
    ) {
        progress("Reading database…")
        val library = try {
            PodListenerBackup.read(dbFile)
        } catch (e: BackupException) {
            throw IOException(e.message ?: "Couldn't read database backup", e)
        }
        containerProvider().backupImporter.restore(
            backup = library,
            wipe = wipeDatabase,
            publishState = false,
            onProgress = progress,
        )
    }

    // ---- SharedPreferences <-> JSON -----------------------------------------------------------

    private fun prefs(name: String): SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private fun dumpPrefs(
        name: String,
        secretKeys: Set<String> = emptySet(),
        omitKeys: Set<String> = emptySet(),
        skipKeys: Set<String> = emptySet(),
    ): Map<String, PrefEntry> = buildMap {
        prefs(name).all.forEach { (key, value) ->
            if (key in omitKeys || key in skipKeys) return@forEach
            val secret = key in secretKeys
            val entry = when (value) {
                is String -> PrefEntry(
                    t = "s",
                    s = if (secret) runCatching { KeyCipher.decrypt(value) }.getOrDefault("") else value,
                )
                is Int -> PrefEntry(t = "i", i = value)
                is Long -> PrefEntry(t = "l", l = value)
                is Float -> PrefEntry(t = "f", f = value)
                is Boolean -> PrefEntry(t = "b", b = value)
                is Set<*> -> PrefEntry(t = "set", set = value.map { it.toString() })
                else -> null
            }
            if (entry != null) put(key, entry)
        }
    }

    private fun loadPrefs(
        name: String,
        values: Map<String, PrefEntry>,
        clearExisting: Boolean,
        secretKeys: Set<String> = emptySet(),
    ) {
        val edit = prefs(name).edit()
        if (clearExisting) edit.clear()
        values.forEach { (key, entry) ->
            when (entry.t) {
                "s" -> {
                    val v = entry.s.orEmpty()
                    edit.putString(key, if (key in secretKeys) KeyCipher.encrypt(v) else v)
                }
                "i" -> entry.i?.let { edit.putInt(key, it) }
                "l" -> entry.l?.let { edit.putLong(key, it) }
                "f" -> entry.f?.let { edit.putFloat(key, it) }
                "b" -> entry.b?.let { edit.putBoolean(key, it) }
                "set" -> entry.set?.let { edit.putStringSet(key, it.toSet()) }
            }
        }
        edit.commit()
    }

    private fun isSqliteFile(file: File): Boolean = runCatching {
        file.inputStream().use { inp ->
            val head = ByteArray(SQLITE_HEADER.size)
            inp.read(head) == SQLITE_HEADER.size && head.contentEquals(SQLITE_HEADER)
        }
    }.getOrDefault(false)

    companion object {
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")
        private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        private const val MANIFEST = "manifest.json"
        private const val SETTINGS_JSON = "settings.json"
        private const val DATABASE_ENTRY = "podlistener.db"

        private const val CANONICAL_SETTINGS = "settings"
        private const val CANONICAL_PLAYBACK = "playback"

        private val PLAYBACK_EPHEMERAL_KEYS = setOf("asked_notifications", "last_episode", "last_episode_per_queue")
        private val WEBDAV_SECRET_KEYS = setOf("password")
    }
}
