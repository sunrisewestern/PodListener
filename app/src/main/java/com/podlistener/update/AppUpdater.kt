package com.podlistener.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** A published release of the phone app. */
data class AppRelease(
    /** "1.2.0", without the tag's "v". */
    val version: String,
    /** Release notes (Markdown), possibly empty. */
    val notes: String,
    val apkName: String,
    val apkUrl: String,
    /** Bytes, 0 when GitHub didn't say. */
    val apkSize: Long,
    /** SHA256SUMS.txt of the release, null when it has none. */
    val checksumsUrl: String?,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val version: String) : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    /** [progress] 0–1, null when the size is unknown. */
    data class Downloading(val release: AppRelease, val progress: Float?) : UpdateState
    /**
     * Handed to the system installer, waiting for it. [confirm] is its confirmation screen once it
     * asked for one (to open it again if the user left it).
     */
    data class Installing(val release: AppRelease, val confirm: Intent? = null) : UpdateState
    /** The installer asks the user to confirm: the screen in front opens [confirm] once, see [AppUpdater.confirmOpened]. */
    data class Confirm(val release: AppRelease, val confirm: Intent) : UpdateState
    data class Failed(val message: String, val release: AppRelease?) : UpdateState
}

/** Reading GitHub's "latest release" answer, comparing versions, and checking SHA256SUMS.txt. */
object ReleaseInfo {
    private val json = Json { ignoreUnknownKeys = true }
    private val sha256 = Regex("[0-9a-fA-F]{64}")

    /**
     * The phone APK of the release in [body] (GitHub's releases/latest JSON): `PodListener-<version>.apk`,
     * else any .apk that isn't the watch app. Null for drafts, prereleases and releases without one.
     */
    fun parse(body: String): AppRelease? {
        val release = json.parseToJsonElement(body).jsonObject
        if (release.bool("draft") || release.bool("prerelease")) return null
        val version = release.string("tag_name")?.let(::withoutV) ?: return null
        val assets = release["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        val apk = assets.firstOrNull { it.string("name") == "PodListener-$version.apk" }
            ?: assets.firstOrNull { asset ->
                val name = asset.string("name").orEmpty()
                name.endsWith(".apk", ignoreCase = true) && !name.contains("wear", ignoreCase = true)
            }
            ?: return null
        return AppRelease(
            version = version,
            notes = release.string("body").orEmpty().trim(),
            apkName = apk.string("name") ?: return null,
            apkUrl = apk.string("browser_download_url") ?: return null,
            apkSize = apk["size"]?.jsonPrimitive?.longOrNull ?: 0,
            checksumsUrl = assets.firstOrNull { it.string("name") == "SHA256SUMS.txt" }?.string("browser_download_url"),
        )
    }

    /** True if [candidate] ("1.10.0") is a later version than [current] ("1.9.2"); suffixes like "-beta" are ignored. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = numbers(candidate)
        val b = numbers(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val difference = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (difference != 0) return difference > 0
        }
        return false
    }

    /**
     * The SHA-256 (lowercase hex) that a `sha256sum` listing gives for [fileName] (listed bare, with
     * a folder, or in binary mode "*name"), or null.
     */
    fun checksumFor(listing: String, fileName: String): String? = listing.lineSequence()
        .map { it.trim().split(Regex("\\s+"), limit = 2) }
        .firstOrNull { parts ->
            parts.size == 2 && parts[0].matches(sha256) && parts[1].removePrefix("*").substringAfterLast('/') == fileName
        }
        ?.get(0)
        ?.lowercase()

    /** Release notes (GitHub Markdown) as plain text: no heading marks, emphasis or link targets; "•" bullets. */
    fun plainNotes(markdown: String): String = markdown.lineSequence()
        .map { line ->
            line.trimEnd()
                .replace(Regex("^#{1,6}\\s*"), "")
                .replace(Regex("^\\s*[-*]\\s+"), "• ")
                .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
                .replace("**", "")
                .replace("__", "")
                .replace("`", "")
        }
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    private fun withoutV(version: String) = version.trim().removePrefix("v").removePrefix("V")

    private fun numbers(version: String): List<Int> =
        withoutV(version).substringBefore('-').substringBefore('+')
            .split('.').map { part -> part.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }

    private fun JsonObject.string(key: String): String? =
        this[key]?.jsonPrimitive?.takeIf { it.isString }?.content

    private fun JsonObject.bool(key: String): Boolean =
        this[key]?.jsonPrimitive?.content == "true"
}

/**
 * Updates the app from its GitHub releases: checks the latest release, downloads the phone APK
 * (checked against the release's SHA256SUMS.txt) and hands it to the system installer, which asks
 * the user to confirm. Android only accepts it when it is signed with the same key as this build.
 */
class AppUpdater(
    context: Context,
    httpClient: OkHttpClient,
    private val scope: CoroutineScope,
    private val latestReleaseUrl: String = LATEST_RELEASE_URL,
    prefsName: String = "app_updates",
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    // Never follows a redirect from https to http; release files must come over https (tests use a local http server).
    private val client = httpClient.newBuilder().followSslRedirects(false).build()
    private val requireHttps = latestReleaseUrl.startsWith("https://")

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    /** What the update dialog shows; [UpdateState.Idle] = no dialog. */
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    // [check], [install] and [dismiss] (main thread) start and end runs; their work runs on other
    // threads. A run only writes [state] while it is the current one, so a cancelled download can't
    // reopen a closed dialog. [lock] guards run, sessionId and every state change.
    private val lock = Any()
    private var job: Job? = null
    private var run = 0
    private var sessionId = NO_SESSION
    private val dailyCheckRunning = AtomicBoolean(false)

    private val _autoCheck = MutableStateFlow(prefs.getBoolean(KEY_AUTO_CHECK, true))
    /** Whether [checkIfDue] looks for a new version (once a day, when the app opens). */
    val autoCheck: StateFlow<Boolean> = _autoCheck.asStateFlow()

    fun setAutoCheck(on: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CHECK, on).apply()
        _autoCheck.value = on
    }

    /** This build's version name, "1.1.0". */
    val currentVersion: String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull() ?: "0"

    /** Whether Android lets this app install packages ("Install unknown apps" for PodListener). */
    fun canInstall(): Boolean = appContext.packageManager.canRequestPackageInstalls()

    /** The system page where the user allows PodListener to install apps. */
    fun installPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${appContext.packageName}"))

    /** Looks for a newer release; the answer lands in [state]. */
    fun check() {
        if (_state.value.isBusy() || _state.value is UpdateState.Checking) return
        val thisRun = startRun(UpdateState.Checking)
        job = scope.launch {
            val result = try {
                val release = fetchLatest()
                when {
                    release == null -> UpdateState.Failed("The latest release has no app to install.", null)
                    ReleaseInfo.isNewer(release.version, currentVersion) -> UpdateState.Available(release)
                    else -> UpdateState.UpToDate(currentVersion)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Update check failed", e)
                UpdateState.Failed("Couldn't check for updates: ${e.message ?: e.javaClass.simpleName}", null)
            }
            setState(thisRun, result)
        }
    }

    /**
     * The check on app start: at most once a day, and only with [autoCheck] on. Returns a newer
     * release, or null (none, not due, or the check failed). Doesn't open the dialog: see [offer].
     */
    suspend fun checkIfDue(): AppRelease? {
        if (!_autoCheck.value || _state.value != UpdateState.Idle) return null
        if (now() - prefs.getLong(KEY_LAST_CHECK, 0) in 0 until CHECK_INTERVAL_MS) return null
        if (!dailyCheckRunning.compareAndSet(false, true)) return null
        try {
            val release = fetchLatest()
            // Only a check that got an answer counts: offline, it tries again next time.
            prefs.edit().putLong(KEY_LAST_CHECK, now()).apply()
            return release?.takeIf { ReleaseInfo.isNewer(it.version, currentVersion) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Daily update check failed: ${e.message}")
            return null
        } finally {
            dailyCheckRunning.set(false)
        }
    }

    /** Opens the dialog for [release] (found by [checkIfDue]). */
    fun offer(release: AppRelease) {
        val current = _state.value
        if (current == UpdateState.Idle || current is UpdateState.UpToDate) startRun(UpdateState.Available(release))
    }

    /** Downloads [release] and hands it to the system installer. */
    fun install(release: AppRelease) {
        if (_state.value.isBusy()) return
        val thisRun = startRun(UpdateState.Downloading(release, if (release.apkSize > 0) 0f else null))
        job = scope.launch {
            try {
                val apk = download(release, thisRun)
                currentCoroutineContext().ensureActive()
                setState(thisRun, UpdateState.Installing(release))
                withContext(Dispatchers.IO) { commitInstall(apk, thisRun) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Update ${release.version} failed", e)
                setState(thisRun, UpdateState.Failed("Couldn't install the update: ${e.message ?: e.javaClass.simpleName}", release))
            }
        }
    }

    /** Closes the dialog. A check, download or install in progress stops (an install is given up). */
    fun dismiss() {
        job?.cancel()
        synchronized(lock) {
            abandonSessionLocked()
            run++
            _state.value = UpdateState.Idle
        }
    }

    /** The dialog opened the installer's confirmation screen for [confirmState]: don't open it again. */
    fun confirmOpened(confirmState: UpdateState.Confirm) = synchronized(lock) {
        if (_state.value === confirmState) _state.value = UpdateState.Installing(confirmState.release, confirmState.confirm)
    }

    /** What the system installer reported for session [id] (see [UpdateInstallReceiver]). */
    internal fun onInstallStatus(id: Int, status: Int, confirm: Intent?, message: String?) = synchronized(lock) {
        if (id < 0) return@synchronized
        if (id != sessionId) {
            // Ours from before (given up, or from before the app was restarted): nobody waits for it.
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) abandon(id)
            return@synchronized
        }
        val release = (_state.value as? UpdateState.Installing)?.release
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> when {
                release == null -> abandonSessionLocked()
                confirm == null -> {
                    abandonSessionLocked()
                    failLocked(release, "Android didn't ask to confirm the update.")
                }
                else -> _state.value = UpdateState.Confirm(release, confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                sessionId = NO_SESSION
                run++
                _state.value = UpdateState.Idle
            }
            else -> {
                sessionId = NO_SESSION
                failLocked(release, UpdateInstallReceiver.failureMessage(status, message))
            }
        }
    }

    private fun failLocked(release: AppRelease?, message: String) {
        run++
        _state.value = UpdateState.Failed(message, release)
    }

    private fun startRun(state: UpdateState): Int = synchronized(lock) {
        _state.value = state
        ++run
    }

    private fun setState(thisRun: Int, state: UpdateState) = synchronized(lock) {
        if (run == thisRun) _state.value = state
    }

    private fun abandonSessionLocked() {
        val id = sessionId
        sessionId = NO_SESSION
        if (id != NO_SESSION) abandon(id)
    }

    private fun abandon(id: Int) {
        runCatching { appContext.packageManager.packageInstaller.abandonSession(id) }
    }

    private suspend fun fetchLatest(): AppRelease? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(latestReleaseUrl)
            .header("Accept", "application/vnd.github+json")
            .build()
        execute(request) { response ->
            if (!response.isSuccessful) throw IOException("GitHub answered ${response.code}")
            ReleaseInfo.parse(response.body?.string().orEmpty())
        }
    }

    /** Runs [request], cancelling the call when the coroutine is cancelled. */
    private suspend fun <T> execute(request: Request, read: (Response) -> T): T {
        val call = client.newCall(request)
        val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            return call.execute().use(read)
        } finally {
            handle.dispose()
        }
    }

    private fun requireSecure(url: String) {
        if (requireHttps && !url.startsWith("https://")) throw IOException("Refusing a download that isn't https")
    }

    private suspend fun download(release: AppRelease, thisRun: Int): File = withContext(Dispatchers.IO) {
        val checksumsUrl = release.checksumsUrl ?: throw IOException("The release has no SHA256SUMS.txt to check the download")
        requireSecure(checksumsUrl)
        requireSecure(release.apkUrl)
        val expected = execute(Request.Builder().url(checksumsUrl).build()) { response ->
            if (!response.isSuccessful) throw IOException("Couldn't get the checksums (${response.code})")
            ReleaseInfo.checksumFor(response.body?.string().orEmpty(), release.apkName)
        } ?: throw IOException("SHA256SUMS.txt doesn't list ${release.apkName}")

        val folder = File(appContext.cacheDir, "updates").apply { mkdirs() }
        folder.listFiles()?.forEach { it.delete() }
        val file = File(folder, "update-$thisRun.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            execute(Request.Builder().url(release.apkUrl).build()) { response ->
                if (!response.isSuccessful) throw IOException("Download failed (${response.code})")
                val body = response.body ?: throw IOException("Empty download")
                val total = body.contentLength().takeIf { it > 0 } ?: release.apkSize
                body.byteStream().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        var lastPercent = -1
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            done += count
                            val percent = if (total > 0) (done * 100 / total).toInt() else -1
                            if (percent >= 0 && percent != lastPercent) {
                                lastPercent = percent
                                setState(thisRun, UpdateState.Downloading(release, (done.toFloat() / total).coerceIn(0f, 1f)))
                            }
                        }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != expected) throw IOException("The download is damaged (checksum mismatch)")
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        file
    }

    private fun commitInstall(apk: File, thisRun: Int) {
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(appContext.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Skips the prompt when Android allows it (PodListener installed the current version itself).
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                apk.delete()
                // The installer fills in the result, so the intent must be mutable (explicit, to our receiver).
                val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val callback = PendingIntent.getBroadcast(
                    appContext,
                    id,
                    Intent(appContext, UpdateInstallReceiver::class.java).setPackage(appContext.packageName),
                    PendingIntent.FLAG_UPDATE_CURRENT or mutable,
                )
                synchronized(lock) {
                    // Closed (or started over) while the APK was being copied: give it up.
                    if (run != thisRun) throw CancellationException("Update dismissed")
                    sessionId = id
                }
                session.commit(callback.intentSender)
            }
        } catch (e: Exception) {
            synchronized(lock) { if (sessionId == id) sessionId = NO_SESSION }
            apk.delete()
            abandon(id)
            throw e
        }
    }

    private fun UpdateState.isBusy() =
        this is UpdateState.Downloading || this is UpdateState.Installing || this is UpdateState.Confirm

    companion object {
        private const val TAG = "AppUpdater"
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val KEY_LAST_CHECK = "last_check"
        private const val CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000L
        private const val NO_SESSION = -1
        const val LATEST_RELEASE_URL = "https://api.github.com/repos/sunrisewestern/PodListener/releases/latest"
        const val RELEASES_PAGE_URL = "https://github.com/sunrisewestern/PodListener/releases/latest"
    }
}
