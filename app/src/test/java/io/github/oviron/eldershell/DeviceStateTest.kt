package io.github.oviron.eldershell

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.os.UserManager
import io.github.oviron.eldershell.dpc.PolicyManager
import io.github.oviron.eldershell.dpc.forbiddenLockTaskPackages
import io.github.oviron.eldershell.dpc.grantedPermissions
import io.github.oviron.eldershell.dpc.lockTaskFeatures
import io.github.oviron.eldershell.dpc.maintenanceLiftedRestrictions
import io.github.oviron.eldershell.dpc.managedRestrictions
import io.github.oviron.eldershell.dpc.retiredRestrictions
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.LocalDate
import java.util.Base64
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DeviceStateTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun managedPoliciesPreserveSoundAndMediaDialogs() {
        assertFalse(UserManager.DISALLOW_ADJUST_VOLUME in managedRestrictions)
        assertFalse(UserManager.DISALLOW_DEBUGGING_FEATURES in managedRestrictions)
        assertEquals(0, lockTaskFeatures and DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK)
        assertEquals(DevicePolicyManager.LOCK_TASK_FEATURE_HOME or DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO,
            lockTaskFeatures)
    }

    @Test
    fun installRestrictionsKeepDeviceOwnerAndPlayUpdatesWorking() {
        // DISALLOW_INSTALL_APPS also blocks Device Owner PackageInstaller sessions and Play updates.
        assertFalse(UserManager.DISALLOW_INSTALL_APPS in managedRestrictions)
        assertTrue(UserManager.DISALLOW_INSTALL_APPS in retiredRestrictions)
        assertTrue(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY in managedRestrictions)
        assertTrue(retiredRestrictions.none { it in managedRestrictions })
        assertTrue(Manifest.permission.READ_MEDIA_IMAGES in grantedPermissions)
        assertTrue(Manifest.permission.CALL_PHONE in grantedPermissions)
        // Maintenance may only open what on-site setup needs; everything lifted must otherwise be enforced.
        assertTrue(managedRestrictions.containsAll(maintenanceLiftedRestrictions))
        assertEquals(setOf(UserManager.DISALLOW_CONFIG_WIFI, UserManager.DISALLOW_MODIFY_ACCOUNTS),
            maintenanceLiftedRestrictions)
    }

    @Test
    fun allowedPackagesNeverContainFrameworkResolverOrForbiddenApps() {
        val base = ConfigStore(context).current()
        val requested = listOf("android", "com.android.settings", "com.android.vending", "com.google.android.gms",
            "com.whatsapp")
        val config = base.copy(
            lockTask = base.lockTask.copy(allowedPackages = requested),
            moreApps = base.moreApps + Tile("framework", TileType.LAUNCH_APP, "Framework", packageName = "android")
        )
        val allowed = PolicyManager(context).allowedPackages(config)
        forbiddenLockTaskPackages.forEach { assertFalse("$it must not be lock-task allowed", it in allowed) }
        assertTrue("com.whatsapp" in allowed)
        assertTrue(context.packageName in allowed)
        assertTrue("com.google.android.dialer" in allowed)
    }

    @Test
    fun supportSessionRestoresDebuggingStateWhenItEnds() {
        val resolver = context.contentResolver
        android.provider.Settings.Global.putInt(resolver, android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0)
        android.provider.Settings.Global.putInt(resolver, android.provider.Settings.Global.ADB_ENABLED, 1)
        val support = RemoteSupport(context)
        val now = System.currentTimeMillis()
        assertTrue(support.start(30, now))
        assertTrue(support.active(now))
        assertEquals(1, android.provider.Settings.Global.getInt(resolver, RemoteSupport.ADB_WIFI_ENABLED, 0))
        assertEquals(1, android.provider.Settings.Global.getInt(resolver, android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0))
        // Extending a running session keeps the state saved before the first start.
        assertTrue(support.start(60, now))
        // Expiry (e.g. found after a reboot) ends the session and restores the previous values.
        assertFalse(support.reconcile(now + 61 * 60_000L))
        assertEquals(0, android.provider.Settings.Global.getInt(resolver, RemoteSupport.ADB_WIFI_ENABLED, 1))
        assertEquals(0, android.provider.Settings.Global.getInt(resolver, android.provider.Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1))
        assertEquals(1, android.provider.Settings.Global.getInt(resolver, android.provider.Settings.Global.ADB_ENABLED, 0))
    }

    @Test
    fun crashGuardLeavesFallbackAfterStableRun() {
        val guard = CrashGuard(context)
        repeat(4) { guard.record() }
        assertTrue(guard.fallback)
        guard.markStable()
        assertFalse(guard.fallback)
        guard.record()
        assertFalse(guard.fallback)
    }

    // The app verifies with BouncyCastle; the JDK provider (Conscrypt off) is only used here to *sign*.
    // Verification on ART is covered by androidTest/Ed25519DeviceTest.
    @Test
    @ConscryptMode(ConscryptMode.Mode.OFF)
    fun configStoreSkipsRewriteForIdenticalPayloadAndRejectsDowngrade() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val store = ConfigStore(context, Base64.getEncoder().encodeToString(pair.public.encoded))
        fun signed(version: Long, label: String = "Emergency"): Pair<ByteArray, String> {
            val config = ElderConfig(version = version,
                apps = listOf(Tile("emergency", TileType.EMERGENCY_DIAL, label)) +
                    (1..5).map { Tile("photo$it", TileType.BUILT_IN_PHOTOS, "Photo $it") })
            val payload = configJson.encodeToString(config).toByteArray()
            val signature = Signature.getInstance("Ed25519").run {
                initSign(pair.private)
                update(payload)
                Base64.getEncoder().encodeToString(sign())
            }
            return payload to signature
        }

        val (first, firstSignature) = signed(2)
        assertTrue(store.update(first, firstSignature).changed)
        val stored = context.createDeviceProtectedStorageContext().filesDir.resolve("config.json")
        val writtenAt = stored.lastModified()
        val repeated = store.update(first, firstSignature)
        assertFalse(repeated.changed)
        assertEquals(2L, repeated.config.version)
        assertEquals(writtenAt, stored.lastModified())
        assertEquals(2L, store.current().version)

        val (sameVersion, sameVersionSignature) = signed(2, "Emergency call")
        assertTrue(store.update(sameVersion, sameVersionSignature).changed)
        val (newer, newerSignature) = signed(3)
        assertTrue(store.update(newer, newerSignature).changed)
        assertEquals(3L, store.current().version)
        assertThrows(IllegalArgumentException::class.java) { store.update(first, firstSignature) }
        assertEquals(3L, store.current().version)
    }

    @Test
    fun telemetrySurvivesReopeningAndAcknowledgesOnlyDeliveredEvents() {
        TelemetryQueue(context).add("CONFIG_APPLIED")
        TelemetryQueue(context).add("SMS_CODE_ALERT_SHOWN")
        val initial = TelemetryQueue(context).use { it.batch() }
        assertEquals(listOf("CONFIG_APPLIED", "SMS_CODE_ALERT_SHOWN"), initial.map { it.second.eventType })

        TelemetryQueue(context).add("WAIT_CALL_PASSED")
        TelemetryQueue(context).use { it.acknowledge(initial.last().first) }
        val remaining = TelemetryQueue(context).use { it.batch() }
        assertEquals(listOf("WAIT_CALL_PASSED"), remaining.map { it.second.eventType })
    }

    @Test
    fun waitingWindowEnforcesDailyLimitAndExpires() {
        val window = WaitCallWindow(context)
        val settings = AntiFraudSettings()
        val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences("wait_call", Context.MODE_PRIVATE)
        val today = LocalDate.now().toEpochDay()
        repeat(3) {
            assertTrue(window.activate(settings))
            assertTrue(window.active(settings))
            assertFalse(window.activate(settings))
            prefs.edit().putLong("until", 0).commit()
            assertFalse(window.active(settings))
        }
        assertFalse(window.activate(settings))
        prefs.edit().putLong("day", today - 1).commit()
        assertTrue(window.activate(settings))
    }

    @Test
    fun installedDefaultConfigHasCallingPathAndMagnifier() {
        val config = ConfigStore(context).current()
        assertEquals(0L, config.version)
        assertTrue(config.allTiles.any { it.type == TileType.EMERGENCY_DIAL })
        assertTrue(config.apps.any { it.type == TileType.DIALER })
        assertTrue(config.allTiles.any { it.type == TileType.BUILT_IN_MAGNIFIER })
        // The shipped default never carries an admin PIN; only the pilotDebug BuildConfig may.
        assertEquals("", config.adminPinHash)
    }

    @Test
    fun adminPinLockoutPersistsAcrossGateInstances() {
        val reject: (CharArray, String) -> Boolean = { _, _ -> false }
        fun gate() = AdminPinGate(SharedPrefsPinGateStore(context.createDeviceProtectedStorageContext()
            .getSharedPreferences("admin_pin", Context.MODE_PRIVATE)), verifier = reject)
        repeat(3) { gate().attempt("0000".toCharArray(), "hash") }
        // A new gate over the same preferences file (dialog reopened / process restarted) is still locked.
        val reopened = AdminPinGate.forDevice(context)
        assertTrue(reopened.remainingLockMs() in 1..30_000L)
        assertTrue(reopened.attempt("2468".toCharArray(), "hash") is PinAttempt.Locked)
    }

    @Test
    fun telemetryEventsCarrySanitizedMeta() {
        TelemetryQueue(context).add("UNKNOWN_CALL_BLOCKED", mapOf("reason" to "kz", "number" to "+7701\n1234567"))
        TelemetryQueue(context).add("BOOT_SELF_CHECK")
        val events = TelemetryQueue(context).use { it.batch() }.map { it.second }
        assertEquals(mapOf("reason" to "kz"), events[0].meta)
        assertEquals(emptyMap<String, String>(), events[1].meta)
        TelemetryQueue(context).add("NOT_A_SPEC_EVENT", mapOf("reason" to "x"))
        assertEquals(2, TelemetryQueue(context).use { it.batch() }.size)
    }

    @Test
    fun telemetryDatabaseUpgradesFromVersionOneWithoutLosingEvents() {
        val path = context.createDeviceProtectedStorageContext().getDatabasePath("elder-events.db")
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, created INTEGER NOT NULL)")
            db.execSQL("INSERT INTO events (type, created) VALUES ('CRASH_RECOVERY', 42)")
            db.version = 1
        }
        TelemetryQueue(context).add("CONFIG_APPLIED", mapOf("configVersion" to "5"))
        val events = TelemetryQueue(context).use { it.batch() }.map { it.second }
        assertEquals(listOf("CRASH_RECOVERY", "CONFIG_APPLIED"), events.map { it.eventType })
        assertEquals(emptyMap<String, String>(), events[0].meta)
        assertEquals(mapOf("configVersion" to "5"), events[1].meta)
    }

    @Test
    fun databaseLockIsRetriedAFewTimesThenSurfaced() {
        var calls = 0
        assertEquals("ok", retryOnDatabaseLock(backoffMs = 1) {
            calls++
            if (calls < 3) throw SQLiteDatabaseLockedException("busy")
            "ok"
        })
        assertEquals(3, calls)
        calls = 0
        assertThrows(SQLiteDatabaseLockedException::class.java) {
            retryOnDatabaseLock(backoffMs = 1) { calls++; throw SQLiteDatabaseLockedException("busy") }
        }
        assertEquals(3, calls)
    }

    @Test
    fun listenerStateRequiresALiveListenerProcess() {
        assertFalse(NlsState.isConnected(context, alivePids = setOf(1234)))
        NlsState.markConnected(context, connected = true, pid = 1234)
        assertTrue(NlsState.isConnected(context, alivePids = setOf(1234, 99)))
        // The listener's process died without onListenerDisconnected: not reported as connected.
        assertFalse(NlsState.isConnected(context, alivePids = setOf(99)))
        NlsState.markConnected(context, connected = false, pid = 1234)
        assertFalse(NlsState.isConnected(context, alivePids = setOf(1234)))
    }
}
