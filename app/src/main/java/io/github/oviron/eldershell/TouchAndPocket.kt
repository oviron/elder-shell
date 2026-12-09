package io.github.oviron.eldershell

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.core.content.ContextCompat
import io.github.oviron.eldershell.dpc.PolicyManager
import kotlin.math.hypot

internal class TremorTouchLogic(private val settings: UiSettings) {
    private var started = 0L
    private var x = 0f
    private var y = 0f
    private var valid = false
    private var lastAccepted: Long? = null

    fun down(now: Long, x: Float, y: Float, finger: Boolean) {
        started = now
        this.x = x
        this.y = y
        valid = finger
    }

    fun move(x: Float, y: Float, finger: Boolean) {
        valid = valid && finger && hypot(x - this.x, y - this.y) <= settings.tremorMoveSlopDp
    }

    fun cancel() { valid = false }

    fun up(now: Long, x: Float, y: Float, finger: Boolean, inside: Boolean): Boolean {
        move(x, y, finger)
        val accepted = valid && inside && now - started >= settings.tremorMinDurationMs &&
            lastAccepted?.let { now - it >= settings.clickCooldownMs } != false
        cancel()
        if (accepted) lastAccepted = now
        return accepted
    }

    fun acceptAlternative(now: Long): Boolean {
        if (lastAccepted?.let { now - it < settings.clickCooldownMs } == true) return false
        lastAccepted = now
        return true
    }
}

internal class PocketGuard(private val activity: Activity) : SensorEventListener {
    private val policy = PolicyManager(activity)
    private val sensors = activity.getSystemService(SensorManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var wakeTime = SystemClock.elapsedRealtime()
    private var near = false
    private var blocked = false
    private var running = false
    private val lock = Runnable {
        blocked = true
        policy.lockScreen()
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) wakeTime = SystemClock.elapsedRealtime()
            reset()
        }
    }

    fun start() {
        if (running) return
        running = true
        ContextCompat.registerReceiver(activity, receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    fun stop() {
        if (!running) return
        running = false
        activity.unregisterReceiver(receiver)
        sensors.unregisterListener(this)
        reset()
    }

    fun suppressTouches(): Boolean =
        policy.isOwner && !policy.maintenance && (blocked || SystemClock.elapsedRealtime() - wakeTime < 300)

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        val covered = event.values[0] < minOf(5f, event.sensor.maximumRange)
        if (!covered) reset()
        else if (!near && policy.isOwner && !policy.maintenance) {
            near = true
            handler.postDelayed(lock, 1500)
        }
    }

    private fun reset() {
        near = false
        blocked = false
        handler.removeCallbacks(lock)
    }
}

abstract class GuardedActivity : androidx.activity.ComponentActivity() {
    private val pocket by lazy { PocketGuard(this) }
    override fun onStart() { super.onStart(); pocket.start() }
    override fun onStop() { pocket.stop(); super.onStop() }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        pocket.suppressTouches() || super.dispatchTouchEvent(event)
}
