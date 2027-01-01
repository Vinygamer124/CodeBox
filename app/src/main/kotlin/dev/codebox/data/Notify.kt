package dev.codebox.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notify {
    fun run(ctx: Context, repo: String, r: GhRun) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("runs", "Workflow runs", NotificationManager.IMPORTANCE_HIGH))
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: Intent()
        val mark = if (r.conclusion == "success") "✅" else "❌"
        val n = android.app.Notification.Builder(ctx, "runs")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("$mark ${r.workflow}: ${r.conclusion}")
            .setContentText("$repo · ${r.title}")
            .setContentIntent(PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(r.id.toInt(), n) }
    }
}
