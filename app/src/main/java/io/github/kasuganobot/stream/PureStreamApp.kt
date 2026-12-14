package io.github.kasuganobot.stream

import android.app.Application

class PureStreamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: PureStreamApp
            private set
    }
}
