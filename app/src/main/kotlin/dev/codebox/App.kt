package dev.codebox

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // JGit looks up ~/.gitconfig etc. via user.home; Android leaves it unset.
        System.setProperty("user.home", filesDir.absolutePath)
    }
}
