package com.podlistener

import android.app.Application
import androidx.annotation.VisibleForTesting
import com.podlistener.notifications.Notifications

class PodListenerApp : Application() {
    @Volatile private var _container: AppContainer? = null

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
    }

    /** Created on first use. Instrumented tests replace it before any screen or service starts. */
    var container: AppContainer
        // Watch requests arrive on a binder thread while the activity starts on the main one.
        get() = _container ?: synchronized(this) { _container ?: AppContainer.create(this).also { _container = it } }
        @VisibleForTesting set(value) {
            _container = value
        }
}
