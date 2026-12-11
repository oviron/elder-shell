package io.github.oviron.eldershell.dpc

import android.Manifest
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
import android.util.Log
import io.github.oviron.eldershell.ConfigStore
import io.github.oviron.eldershell.ElderConfig
import io.github.oviron.eldershell.HomeActivity
import io.github.oviron.eldershell.PolicyRefreshReceiver
import io.github.oviron.eldershell.RemoteSupport
import io.github.oviron.eldershell.cameraPackage
import io.github.oviron.eldershell.dialerPackage
import io.github.oviron.eldershell.tilePackage

/**
 * DISALLOW_INSTALL_APPS is intentionally absent: it also blocks Device Owner PackageInstaller sessions
 * (silent updates from :svc) and Play Store updates of WebView/messengers. Sideloading is blocked by
 * DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY, and Play is unreachable because it is not lock-task allowed.
 */
internal val managedRestrictions = listOf(
    UserManager.DISALLOW_FACTORY_RESET, UserManager.DISALLOW_SAFE_BOOT,
    UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
    UserManager.DISALLOW_UNINSTALL_APPS, UserManager.DISALLOW_MODIFY_ACCOUNTS,
    UserManager.DISALLOW_ADD_USER, UserManager.DISALLOW_CONFIG_WIFI,
    UserManager.DISALLOW_CONFIG_CREDENTIALS, UserManager.DISALLOW_CONFIG_DATE_TIME,
    UserManager.DISALLOW_SYSTEM_ERROR_DIALOGS, UserManager.DISALLOW_USB_FILE_TRANSFER
)

/**
 * Lifted only during maintenance: Wi-Fi setup on site, and adding the Google account after Device Owner
 * enrollment (dpm set-device-owner requires a device without accounts; Play needs one for WebView updates).
 */
internal val maintenanceLiftedRestrictions = setOf(UserManager.DISALLOW_CONFIG_WIFI, UserManager.DISALLOW_MODIFY_ACCOUNTS)

/** Restrictions applied by earlier builds that must be actively lifted on upgrade. */
internal val retiredRestrictions = listOf(UserManager.DISALLOW_INSTALL_APPS)

internal val grantedPermissions = listOf(
    Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS, Manifest.permission.READ_PHONE_STATE,
    Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.POST_NOTIFICATIONS,
    Manifest.permission.CAMERA
)

/** Packages that must never be lock-task allowed, regardless of configuration. */
internal val forbiddenLockTaskPackages = setOf(
    "android", "com.android.settings", "com.google.android.gms", "com.android.vending",
    "com.android.chrome", "com.android.browser", "org.mozilla.firefox"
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
            .map { it.activityInfo.packageName }.toSet() + forbiddenLockTaskPackages
        // The dialer and camera stay allowed even without a tile: in-call UI and photo pickers need them.
        val system = listOfNotNull(dialerPackage(context), cameraPackage(context))
        val requested = config.lockTask.allowedPackages + config.allTiles.mapNotNull { tilePackage(context, it) }
        val candidates = basePackages + requested + system
        return candidates.filterTo(mutableSetOf(context.packageName)) { it !in disallowed }
    }

    fun apply(config: ElderConfig = ConfigStore(context).current(), boot: Boolean = false) {
        if (!isOwner) return
        if (boot) prefs.edit().remove("maintenanceUntil").putLong("captureBootVersion", config.version).commit()
        val now = System.currentTimeMillis()
        val until = config.lockTask.screenCaptureUnlockUntilEpochMs
        val timedCaptureUnlock = until > now && config.version > prefs.getLong("captureBootVersion", -1)
        // A remote support session needs the screen for scrcpy; capture is blocked again when it ends.
        val support = RemoteSupport(context)
        val captureUnlocked = !config.lockTask.screenCaptureDisabled || timedCaptureUnlock || support.active(now)
        val deadlines = listOfNotNull(
            until.takeIf { timedCaptureUnlock },
            prefs.getLong("maintenanceUntil", 0).takeIf { it > now },
            support.until.takeIf { it > now }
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
        if (config.network.alwaysOnVpnPackage.isNotEmpty()) attempt("Always-on VPN") {
            val vpn = config.network.alwaysOnVpnPackage
            if (dpm.getAlwaysOnVpnPackage(admin) != vpn) {
                try {
                    dpm.setAlwaysOnVpnPackage(admin, vpn, false)
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    Log.w("ElderPolicy", "Always-on VPN app is not installed yet")
                }
            }
        }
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
                if (maintenance && it in maintenanceLiftedRestrictions) dpm.clearUserRestriction(admin, it)
                else dpm.addUserRestriction(admin, it)
            }
        }
        retiredRestrictions.forEach { attempt("Retired restriction") { dpm.clearUserRestriction(admin, it) } }
        grantedPermissions.forEach { permission ->
            attempt("Permission grant") {
                dpm.setPermissionGrantState(admin, context.packageName, permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            }
        }
    }

    fun allowMaintenance(minutes: Int = 10) {
        check(isOwner)
        prefs.edit().putLong("maintenanceUntil", System.currentTimeMillis() + minutes.coerceIn(1, 60) * 60_000L).commit()
        apply()
    }

    /** Remote REBOOT command; the platform throws IllegalStateException during a call. */
    fun reboot() {
        check(isOwner)
        dpm.reboot(admin)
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
        attempt("Always-on VPN reset") {
            try {
                dpm.setAlwaysOnVpnPackage(admin, null, false)
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                // Unreachable for null, declared by the API.
            }
        }
        attempt("Keyboard reset") { dpm.setPermittedInputMethods(admin, null) }
        attempt("Reset protection reset") {
            dpm.setFactoryResetProtectionPolicy(admin, null)
        }
        (managedRestrictions + retiredRestrictions).forEach {
            attempt("User restriction reset") { dpm.clearUserRestriction(admin, it) }
        }
        grantedPermissions.forEach { permission ->
            attempt("Permission grant reset") {
                dpm.setPermissionGrantState(admin, context.packageName, permission,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT)
            }
        }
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
