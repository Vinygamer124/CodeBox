package dev.codebox.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import java.io.File
import java.security.SecureRandom

/** Foreground service that keeps the embedded MCP server alive while the app is in the background. */
class McpService : Service() {
    private var server: McpServer? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServer()
            Store(this).mcpEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        val store = Store(this)
        startForegroundCompat(store.mcpPort)
        stopServer()
        try {
            val git = GitOps(store)
            val bb = File(applicationInfo.nativeLibraryDir, "libbusybox.so").takeIf { it.exists() && it.canExecute() }
            val s = McpServer(git, { reposRoot(store) }, bb, filesDir, store.mcpToken, store.mcpPort)
            s.start()
            server = s
            lastError = null
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    /** Same folder the app UI uses: app-private repos, or /sdcard/CodeBox/repos when shared storage is enabled. */
    private fun reposRoot(store: Store): File {
        val priv = File(filesDir, "repos").apply { mkdirs() }.canonicalFile
        if (!store.shared) return priv
        val access = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (!access) return priv
        return try { File(Environment.getExternalStorageDirectory(), "CodeBox/repos").apply { mkdirs() }.canonicalFile } catch (e: Exception) { priv }
    }

    private fun stopServer() { server?.stop(); server = null }

    private fun startForegroundCompat(port: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Claude connector", NotificationManager.IMPORTANCE_LOW))
        val stop = android.app.PendingIntent.getService(
            this, 1, Intent(this, McpService::class.java).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("CodeBox is ready for Claude")
            .setContentText("MCP server on 127.0.0.1:$port")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    companion object {
        const val ACTION_STOP = "dev.codebox.MCP_STOP"
        private const val CHANNEL = "mcp"
        @Volatile var lastError: String? = null

        fun start(ctx: Context) {
            val store = Store(ctx)
            if (store.mcpToken.isEmpty()) store.mcpToken = newToken()
            store.mcpEnabled = true
            ctx.startForegroundService(Intent(ctx, McpService::class.java))
        }

        fun stop(ctx: Context) {
            Store(ctx).mcpEnabled = false
            ctx.startService(Intent(ctx, McpService::class.java).setAction(ACTION_STOP))
        }

        fun newToken(): String {
            val b = ByteArray(24)
            SecureRandom().nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }

        fun hasNotificationPermission(ctx: Context) =
            Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
}
