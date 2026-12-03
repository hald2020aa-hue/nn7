package com.nn7.grabit

import android.app.Application

class App : Application() {
    lateinit var server: LocalServer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        Notifier.ensureChannels(this)
        Notifier.clearStale(this)
        Jobs.load(this)
        Engine.start(this)
        Jobs.start(this)        // مراقبة الشبكة + استئناف المهام المستعادة
        server = LocalServer.create(this).also { it.start(5000, false) }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
