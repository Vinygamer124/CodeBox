package dev.codebox.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** What the shell needs from the Termux integration (kept as an interface so Shell stays Android-free). */
interface TermuxLink {
    /** null when commands can be sent to Termux for [cwd], otherwise a human-readable reason why not. */
    fun ready(cwd: File): String?
    fun run(script: String, cwd: File, stdin: String?): CmdResult
}

/**
 * Bridge to the real Termux app (com.termux) through its RUN_COMMAND intent API
 * (see RunCommandService / TermuxConstants in the Termux sources).
 *
 * Why a bridge instead of embedding Termux: Termux's userland is built for the fixed prefix
 * /data/data/com.termux/files/usr and Termux itself targets SDK 28 so it may exec files from its data
 * directory. An app targeting SDK 35 (CodeBox) is not allowed to exec from its data directory and
 * cannot read another app's private files, so the only way to get the full Termux package set
 * (python, node, clang, openssh, ...) is to ask the installed Termux app to run the command.
 *
 * Requirements (all shown in the in-app "Termux setup" dialog):
 *  1. Termux installed (F-Droid or GitHub build, same signing family as the termux-app sources).
 *  2. ~/.termux/termux.properties contains `allow-external-apps=true`.
 *  3. CodeBox has been granted the "Run commands in Termux environment" permission.
 *  4. The working folder is in shared storage, because Termux cannot see CodeBox's private files.
 */
object TermuxBridge {
    const val PKG = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    const val PREFIX = "/data/data/com.termux/files/usr"
    const val ACTION_RESULT = "dev.codebox.TERMUX_RESULT"

    private const val ACTION_RUN = "com.termux.RUN_COMMAND"
    private const val SERVICE = "com.termux.app.RunCommandService"
    private const val X_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val X_ARGS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val X_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val X_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val X_STDIN = "com.termux.RUN_COMMAND_STDIN"
    private const val X_PENDING = "com.termux.RUN_COMMAND_PENDING_INTENT"

    const val SETUP_COMMAND =
        "mkdir -p ~/.termux && grep -qs '^allow-external-apps' ~/.termux/termux.properties || " +
            "echo 'allow-external-apps=true' >> ~/.termux/termux.properties; " +
            "termux-setup-storage; pkg update -y && pkg install -y git"

    private val pending = ConcurrentHashMap<Int, CompletableFuture<CmdResult>>()
    private val ids = AtomicInteger(1)
    @Volatile private var gitReady = false

    fun installed(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PKG, 0); true
    } catch (e: Exception) { false }

    fun permitted(ctx: Context): Boolean =
        ctx.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Termux can only chdir into shared storage. */
    fun canSee(dir: File): Boolean = try {
        dir.canonicalPath.startsWith(Environment.getExternalStorageDirectory().canonicalPath)
    } catch (e: Exception) { false }

    /** null = ready. */
    fun problem(ctx: Context, cwd: File?): String? = when {
        !installed(ctx) -> "Termux is not installed. Install it from F-Droid or GitHub, then open Terminal > Termux setup."
        !permitted(ctx) -> "CodeBox may not run commands in Termux yet. Open Terminal > Termux setup > Grant permission."
        cwd != null && !canSee(cwd) ->
            "Termux cannot read CodeBox's private storage. Move repositories to shared storage (Home > menu > Storage)."
        else -> null
    }

    internal fun deliver(id: Int, r: CmdResult) { pending.remove(id)?.complete(r) }

    /**
     * Runs [script] with `bash -lc` inside Termux and waits for the result.
     * [cwd] may be null (Termux then starts in its own home).
     */
    fun run(ctx: Context, script: String, cwd: File?, stdin: String? = null, timeoutSec: Long = 120): CmdResult {
        val id = ids.getAndIncrement()
        val fut = CompletableFuture<CmdResult>()
        pending[id] = fut

        val cb = Intent(ctx, TermuxResultReceiver::class.java).setAction(ACTION_RESULT).putExtra("id", id)
        // Termux fills the result bundle into this intent, so the PendingIntent has to be mutable.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(ctx, id, cb, flags)

        // First command of the session: let Termux's git work in folders owned by another uid (shared storage).
        val prefix = if (!gitReady)
            "git config --global --get-all safe.directory 2>/dev/null | grep -qx '\\*' || git config --global --add safe.directory '*' 2>/dev/null\n"
        else ""

        val i = Intent(ACTION_RUN).setClassName(PKG, SERVICE)
            .putExtra(X_PATH, "$PREFIX/bin/bash")
            .putExtra(X_ARGS, arrayOf("-lc", prefix + script))
            .putExtra(X_BACKGROUND, true)
            .putExtra(X_PENDING, pi)
        if (cwd != null) i.putExtra(X_WORKDIR, cwd.path)
        if (stdin != null) i.putExtra(X_STDIN, stdin)

        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        } catch (e: SecurityException) {
            pending.remove(id)
            return CmdResult(err = "Termux refused the command (permission missing): ${e.message}\n", code = 126)
        } catch (e: Exception) {
            pending.remove(id)
            return CmdResult(err = "Could not reach Termux: ${e.message ?: e}\n", code = 126)
        }

        return try {
            val r = fut.get(timeoutSec, TimeUnit.SECONDS)
            gitReady = true
            r
        } catch (e: TimeoutException) {
            CmdResult(
                err = "No answer from Termux after ${timeoutSec}s.\n" +
                    "Check: allow-external-apps=true in ~/.termux/termux.properties (then restart Termux), " +
                    "the RUN_COMMAND permission, and that Termux is not battery-restricted.\n" +
                    "Open Terminal > Termux setup for the exact steps.\n",
                code = 124
            )
        } finally {
            pending.remove(id)
        }
    }
}

/** Receives the PendingIntent result Termux sends back (extras: result bundle with stdout/stderr/exitCode/err/errmsg). */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra("id", -1)
        val b = intent.getBundleExtra("result")
        val r = if (b == null) {
            CmdResult(err = "Termux returned no result.\n", code = 1)
        } else {
            val out = b.getString("stdout").orEmpty()
            var err = b.getString("stderr").orEmpty()
            val code = b.getInt("exitCode", 0)
            val errCode = b.getInt("err", -1)
            val errMsg = b.getString("errmsg").orEmpty()
            // `err` is Activity.RESULT_OK (-1) when Termux itself ran the command without internal errors.
            if (errMsg.isNotBlank() && errCode != -1 && errCode != 0) err = (err + "\n[Termux] " + errMsg).trim() + "\n"
            CmdResult(out, err, code)
        }
        TermuxBridge.deliver(id, r)
    }
}
