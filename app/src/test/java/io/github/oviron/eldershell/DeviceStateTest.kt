package io.github.oviron.eldershell

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.UserManager
import io.github.oviron.eldershell.dpc.lockTaskFeatures
import io.github.oviron.eldershell.dpc.managedRestrictions
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DeviceStateTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun managedPoliciesPreserveSoundAndMediaDialogs() {
        assertFalse(UserManager.DISALLOW_ADJUST_VOLUME in managedRestrictions)
        assertEquals(0, lockTaskFeatures and DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK)
        assertEquals(DevicePolicyManager.LOCK_TASK_FEATURE_HOME or DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO,
            lockTaskFeatures)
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
    fun installedDefaultConfigContainsEmergencyTile() {
        val config = ConfigStore(context).current()
        assertEquals(0L, config.version)
        assertTrue(config.tiles.any { it.type == TileType.EMERGENCY_DIAL })
    }
}
