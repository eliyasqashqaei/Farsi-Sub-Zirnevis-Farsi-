package com.example

import android.app.Application
import com.example.data.ModelManager
import com.example.data.SettingsRepository

class FarsiSubApp : Application() {

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var modelManager: ModelManager
        private set

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(applicationContext)
        modelManager = ModelManager(applicationContext)
    }
}
