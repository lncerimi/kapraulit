package com.kapraulit.tvremote

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.kapraulit.tvremote.ui.App

class MainActivity : ComponentActivity() {
    private val controller get() = (application as RemoteApp).controller

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { App(controller) }
    }

    // Connect as the activity becomes visible, so the controls are live by the time you look.
    override fun onStart() {
        super.onStart()
        controller.onForeground()
    }

    override fun onStop() {
        super.onStop()
        controller.onBackground()
    }
}
