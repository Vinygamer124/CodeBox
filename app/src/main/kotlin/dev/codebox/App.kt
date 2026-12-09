package dev.codebox

import android.app.Application
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // JGit looks up ~/.gitconfig etc. via user.home; Android leaves it unset.
        System.setProperty("user.home", filesDir.absolutePath)
        // Save the stack trace so MainActivity can show it on the next launch (CrashScreen), then crash as usual.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { File(filesDir, "crash.txt").writeText("Thread: ${t.name}\n" + android.util.Log.getStackTraceString(e)) } catch (_: Throwable) { }
            previous?.uncaughtException(t, e)
        }
    }
}
