package io.github.oviron.eldershell

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.oviron.eldershell.dpc.PolicyManager

class ElderApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (getProcessName() != packageName) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { CrashGuard(this).record(error) }
            previous?.uncaughtException(thread, error)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val policy = PolicyManager(context)
        if (!policy.isOwner) return
        policy.apply(boot = intent.action != Intent.ACTION_MY_PACKAGE_REPLACED)
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            TelemetryQueue(context).add("BOOT_SELF_CHECK", bootSelfCheck(context, intent.action))
            SyncAndTelemetryService.start(context)
            SyncWakeWorker.schedule(context)
        }
        launchHome(context)
    }

    private fun bootSelfCheck(context: Context, action: String?): Map<String, String> = runCatching {
        val roles = context.getSystemService(RoleManager::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        mapOf(
            "trigger" to if (action == Intent.ACTION_MY_PACKAGE_REPLACED) "update" else "boot",
            "isDeviceOwner" to PolicyManager(context).isOwner.toString(),
            "callScreeningHeld" to roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING).toString(),
            "nlsGranted" to notifications.isNotificationListenerAccessGranted(
                ComponentName(context, ElderNotificationListenerService::class.java)).toString()
        )
    }.getOrDefault(emptyMap())
}

internal fun launchHome(context: Context) {
    context.startActivity(Intent(context, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

class CrashRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (PolicyManager(context).isOwner) launchHome(context)
    }
}

internal class CrashGuard(private val context: Context) {
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("crashes", Context.MODE_PRIVATE)

    val fallback: Boolean get() = prefs.getInt("count", 0) > 3

    /**
     * Called after HOME stayed resumed for [STABLE_UPTIME_MS]. Without this the Safe Fallback Screen would
     * persist forever after a crash burst, because the counter only resets on a later, isolated crash.
     */
    fun markStable() {
        if (prefs.getInt("count", 0) != 0) prefs.edit().putInt("count", 0).apply()
    }

    fun record(error: Throwable? = null) {
        val now = System.currentTimeMillis()
        val previous = prefs.getLong("last", 0)
        val count = if (now - previous in 0..120_000L) prefs.getInt("count", 0) + 1 else 1
        prefs.edit().putLong("last", now).putInt("count", count).commit()
        // Only the exception class and the top app frame: messages may contain user data.
        val meta = buildMap<String, String> {
            put("crashCount", count.toString())
            error?.let { put("exception", it.javaClass.name.takeLast(64)) }
            error?.stackTrace?.firstOrNull { it.className.startsWith("io.github.oviron.eldershell") }
                ?.let { put("frame", "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}".take(64)) }
        }
        TelemetryQueue(context).add("CRASH_RECOVERY", meta)
        val restart = PendingIntent.getBroadcast(
            context, 0, Intent(context, CrashRecoveryReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        context.getSystemService(AlarmManager::class.java)
            .set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1000, restart)
    }

    companion object {
        const val STABLE_UPTIME_MS = 60_000L
    }
}
