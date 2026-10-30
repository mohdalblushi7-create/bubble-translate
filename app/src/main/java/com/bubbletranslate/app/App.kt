package com.bubbletranslate.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Screen translator", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while the screen translator is running"
                setShowBadge(false)
            }
        )
    }

    companion object {
        const val CHANNEL_ID = "translator"
    }
}
