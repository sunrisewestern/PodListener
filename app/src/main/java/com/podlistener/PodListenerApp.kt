package com.podlistener

import android.app.Application
import androidx.annotation.VisibleForTesting
import com.podlistener.notifications.Notifications

class PodListenerApp : Application() {
    private var _container: AppContainer? = null

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
    }

    /** Created on first use. Instrumented tests replace it before any screen or service starts. */
    var container: AppContainer
        get() = _container ?: AppContainer.create(this).also { _container = it }
        @VisibleForTesting set(value) {
            _container = value
        }
}
