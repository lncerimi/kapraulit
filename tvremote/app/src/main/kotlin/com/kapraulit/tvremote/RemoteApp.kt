package com.kapraulit.tvremote

import android.app.Application

class RemoteApp : Application() {
    lateinit var controller: RemoteController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = RemoteController(this)
    }
}
