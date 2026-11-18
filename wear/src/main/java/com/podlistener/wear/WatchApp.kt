package com.podlistener.wear

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.podlistener.wear.data.WatchDatabase
import com.podlistener.wear.data.WatchRepository
import com.podlistener.wear.sync.DataLayerSnapshots
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** The watch app's long-lived objects. [snapshots] is null in tests (no Data Layer). */
class WatchContainer(
    val database: WatchDatabase,
    val snapshots: DataLayerSnapshots?,
) {
    val repository = WatchRepository(database)
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Catches up with the snapshot the Data Layer already holds (e.g. after installing the watch app). */
    fun refreshFromPhone() {
        val source = snapshots ?: return
        appScope.launch {
            try {
                source.latest()?.let { repository.apply(it) }
            } catch (e: Exception) {
                Log.w("WatchSync", "Couldn't apply the phone's snapshot", e)
            }
        }
    }

    companion object {
        fun create(context: Context) = WatchContainer(WatchDatabase.create(context), DataLayerSnapshots(context))
    }
}

class WatchApp : Application() {
    private var _container: WatchContainer? = null

    /** Created on first use. Instrumented tests replace it before any screen starts. */
    var container: WatchContainer
        get() = _container ?: WatchContainer.create(this).also { _container = it }
        @VisibleForTesting set(value) {
            _container = value
        }
}
