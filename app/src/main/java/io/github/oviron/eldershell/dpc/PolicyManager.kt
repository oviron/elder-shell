package io.github.oviron.eldershell.dpc

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.FactoryResetProtectionPolicy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.util.Log
import io.github.oviron.eldershell.ConfigStore
import io.github.oviron.eldershell.ElderConfig
import io.github.oviron.eldershell.HomeActivity
import io.github.oviron.eldershell.PolicyRefreshReceiver
import io.github.oviron.eldershell.TileType

internal val managedRestrictions = listOf(
    UserManager.DISALLOW_FACTORY_RESET, UserManager.DISALLOW_SAFE_BOOT,
    UserManager.DISALLOW_INSTALL_APPS, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
    UserManager.DISALLOW_UNINSTALL_APPS, UserManager.DISALLOW_MODIFY_ACCOUNTS,
    UserManager.DISALLOW_ADD_USER, UserManager.DISALLOW_CONFIG_WIFI,
    UserManager.DISALLOW_CONFIG_CREDENTIALS, UserManager.DISALLOW_CONFIG_DATE_TIME,
    UserManager.DISALLOW_SYSTEM_ERROR_DIALOGS, UserManager.DISALLOW_USB_FILE_TRANSFER
)

internal val lockTaskFeatures =
    DevicePolicyManager.LOCK_TASK_FEATURE_HOME or DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO

class PolicyManager(private val context: Context) {
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(context, ElderDeviceAdminReceiver::class.java)
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("admin", Context.MODE_PRIVATE)

    val isOwner: Boolean get() = dpm.isDeviceOwnerApp(context.packageName)
    val maintenance: Boolean get() = prefs.getLong("maintenanceUntil", 0) > System.currentTimeMillis()

    fun allowedPackages(config: ElderConfig): Set<String> {
        val pm = context.packageManager
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val browsers = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.invalid"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val disallowed = (pm.queryIntentActivities(home, 0) + pm.queryIntentActivities(browsers, 0))
            .map { it.activityInfo.packageName }.toSet() + setOf(
            "com.android.settings", "com.google.android.gms", "com.android.vending",
            "com.android.chrome", "com.android.browser", "org.mozilla.firefox"
        )
        val camera = Intent(MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(pm)?.packageName
        val dialer = context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        val requested = config.lockTask.allowedPackages + config.tiles
            .filter { it.type == TileType.LAUNCH_APP }.map { it.packageName }
        val candidates = basePackages + requested + listOfNotNull(dialer, camera)
        return candidates.filterTo(mutableSetOf(context.packageName)) { it !in disallowed }
    }

    fun apply(config: ElderConfig = ConfigStore(context).current(), boot: Boolean = false) {
        if (!isOwner) return
        if (boot) prefs.edit().remove("maintenanceUntil").putLong("captureBootVersion", config.version).commit()
        val now = System.currentTimeMillis()
        val until = config.lockTask.screenCaptureUnlockUntilEpochMs
        val captureUnlocked = until > now && config.version > prefs.getLong("captureBootVersion", -1)
        val deadlines = listOfNotNull(
            until.takeIf { captureUnlocked },
            prefs.getLong("maintenanceUntil", 0).takeIf { it > now }
        )
        scheduleRefresh(deadlines.minOrNull())
        val homeFilter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        attempt("Home") {
            dpm.addPersistentPreferredActivity(admin, homeFilter, ComponentName(context, HomeActivity::class.java))
        }
        attempt("Lock Task") {
            dpm.setLockTaskFeatures(admin, lockTaskFeatures)
            dpm.setLockTaskPackages(admin, allowedPackages(config).toTypedArray())
        }
        attempt("Status bar") { dpm.setStatusBarDisabled(admin, !maintenance) }
        attempt("Keyguard") { dpm.setKeyguardDisabled(admin, true) }
        attempt("Screen capture") { dpm.setScreenCaptureDisabled(admin, !captureUnlocked) }
        attempt("Keyboard") { dpm.setPermittedInputMethods(admin, listOf("com.google.android.inputmethod.latin")) }
        attempt("Reset protection") {
            val frp = config.frpAccounts.takeIf { it.isNotEmpty() }?.let {
                FactoryResetProtectionPolicy.Builder()
                    .setFactoryResetProtectionEnabled(true)
                    .setFactoryResetProtectionAccounts(it)
                    .build()
            }
            dpm.setFactoryResetProtectionPolicy(admin, frp)
        }
        managedRestrictions.forEach {
            attempt("User restriction") {
                if (maintenance && it == UserManager.DISALLOW_CONFIG_WIFI) dpm.clearUserRestriction(admin, it)
                else dpm.addUserRestriction(admin, it)
            }
        }
    }

    fun allowMaintenance() {
        check(isOwner)
        prefs.edit().putLong("maintenanceUntil", System.currentTimeMillis() + 10 * 60_000).commit()
        apply()
    }

    fun lockScreen() {
        if (isOwner && !maintenance) attempt("Screen lock") { dpm.lockNow() }
    }

    @Suppress("DEPRECATION")
    fun release(): Boolean {
        if (!isOwner) return false
        scheduleRefresh(null)
        attempt("Lock Task reset") {
            dpm.setLockTaskPackages(admin, emptyArray())
            dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
        }
        attempt("Home reset") { dpm.clearPackagePersistentPreferredActivities(admin, context.packageName) }
        attempt("Status bar reset") { dpm.setStatusBarDisabled(admin, false) }
        attempt("Keyguard reset") { dpm.setKeyguardDisabled(admin, false) }
        attempt("Screen capture reset") { dpm.setScreenCaptureDisabled(admin, false) }
        attempt("Keyboard reset") { dpm.setPermittedInputMethods(admin, null) }
        attempt("Reset protection reset") {
            dpm.setFactoryResetProtectionPolicy(admin, null)
        }
        managedRestrictions.forEach { attempt("User restriction reset") { dpm.clearUserRestriction(admin, it) } }
        attempt("Remove device owner") { dpm.clearDeviceOwnerApp(context.packageName) }
        return !isOwner
    }

    private fun scheduleRefresh(deadline: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, PolicyRefreshReceiver::class.java).setAction(PolicyRefreshReceiver.EXPIRE)
        val refresh = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        if (deadline == null) alarms.cancel(refresh)
        else {
            attempt("Policy deadline") {
                if (alarms.canScheduleExactAlarms()) {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, deadline, refresh)
                } else {
                    alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, deadline, refresh)
                }
            }
        }
    }

    private fun attempt(policy: String, action: () -> Unit) {
        try {
            action()
        } catch (_: RuntimeException) {
            Log.w("ElderPolicy", "Unable to apply policy: $policy")
        }
    }

    private companion object {
        val basePackages = setOf(
            "com.google.android.dialer", "com.android.phone",
            "com.google.android.permissioncontroller", "com.android.permissioncontroller",
            "com.google.android.providers.media.module", "com.android.providers.media.module",
            "com.android.intentresolver", "com.google.android.documentsui", "com.android.documentsui"
        )
    }
}

class ElderDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        val policy = PolicyManager(context)
        if (policy.isOwner) policy.apply()
    }
}
