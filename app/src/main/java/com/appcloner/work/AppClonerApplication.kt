package com.appcloner.work

import android.app.Application
import com.appcloner.work.di.AppContainer

class AppClonerApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
