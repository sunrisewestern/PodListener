package com.podlistener.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat
import com.podlistener.PodListenerApp

/**
 * Hears back from the system installer about an update session and tells [AppUpdater]. It doesn't
 * open the installer's confirmation screen itself (Android blocks that from the background): the
 * update dialog does, once it is on screen.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION && status != PackageInstaller.STATUS_SUCCESS) {
            Log.w(TAG, "Update install failed: status $status, $message")
        }
        val updater = (context.applicationContext as? PodListenerApp)?.container?.appUpdater ?: return
        updater.onInstallStatus(
            id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1),
            status = status,
            confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java),
            message = message,
        )
    }

    companion object {
        private const val TAG = "UpdateInstallReceiver"

        internal fun failureMessage(status: Int, detail: String?): String = when (status) {
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Update cancelled."
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                "Android refused the update: it's signed with a different key than this build " +
                    "(a debug build can't be updated to a release)."
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage to install the update."
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android blocked the update."
            else -> "The update wasn't installed" + (detail?.let { ": $it" } ?: ".")
        }
    }
}
