package com.podlistener.wear.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.podlistener.wear.WatchApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as WatchApp).container
        setContent { WatchNav(container.repository) }
    }

    override fun onStart() {
        super.onStart()
        (application as WatchApp).container.refreshFromPhone()
    }
}
