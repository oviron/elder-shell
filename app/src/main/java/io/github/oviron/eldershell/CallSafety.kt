package io.github.oviron.eldershell

import android.Manifest
import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.util.Log
import android.provider.ContactsContract
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.PhoneAccount
import android.telecom.TelecomManager
import io.github.oviron.eldershell.dpc.PolicyManager
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

internal enum class ScreeningDecision { ALLOW, WARN, BLOCK, REJECT }

internal object CallScreeningPolicy {
    fun decide(presentedNumber: String?, trusted: Boolean, window: Boolean): ScreeningDecision = when {
        trusted && presentedNumber != null -> ScreeningDecision.ALLOW
        presentedNumber?.startsWith("+7") == true ->
            if (window) ScreeningDecision.WARN else ScreeningDecision.BLOCK
        else -> ScreeningDecision.REJECT
    }
}

internal fun normalizeNumber(raw: String): String? {
    val cleaned = raw.filter { it in '0'..'9' || it == '+' }
    val canonical = when {
        cleaned.length == 11 && cleaned.startsWith("8") -> "+7" + cleaned.drop(1)
        cleaned.length == 11 && cleaned.startsWith("7") -> "+$cleaned"
        else -> cleaned
    }
    return canonical.takeIf(numberPattern::matches)
}

internal class WaitCallWindow(private val context: Context) {
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("wait_call", Context.MODE_PRIVATE)

    fun active(settings: AntiFraudSettings, now: Long = System.currentTimeMillis()): Boolean =
        prefs.getLong("until", 0) > now ||
            settings.remoteWaitCallUntilEpochMs - now in 1..60 * 60_000L

    fun activate(settings: AntiFraudSettings): Boolean = synchronized(WaitCallWindow::class.java) {
        if (active(settings)) return false
        val day = LocalDate.now().toEpochDay()
        val count = if (prefs.getLong("day", -1) == day) prefs.getInt("count", 0) else 0
        if (count >= settings.waitCallMaxPerDay) return false
        val saved = prefs.edit().putLong("day", day).putInt("count", count + 1)
            .putLong("until", System.currentTimeMillis() + settings.waitCallWindowMinutes * 60_000L).commit()
        if (saved) TelemetryQueue(context).add("WAIT_CALL_WINDOW_ACTIVATED")
        saved
    }
}

class ElderCallScreeningService : CallScreeningService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    override fun onScreenCall(details: Call.Details) {
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        val completed = AtomicBoolean()
        fun respond(decision: ScreeningDecision) {
            if (!completed.compareAndSet(false, true)) return
            val blocked = decision in setOf(ScreeningDecision.BLOCK, ScreeningDecision.REJECT)
            respondToCall(details, CallResponse.Builder().setDisallowCall(blocked)
                .setRejectCall(decision == ScreeningDecision.REJECT).build())
            when (decision) {
                ScreeningDecision.BLOCK, ScreeningDecision.REJECT -> worker.execute { TelemetryQueue(this).add("UNKNOWN_CALL_BLOCKED") }
                ScreeningDecision.WARN -> {
                    CallCards.warningUntil = System.currentTimeMillis() + 90_000
                    worker.execute { TelemetryQueue(this).add("WAIT_CALL_PASSED") }
                }
                else -> Unit
            }
        }
        val fallback = Runnable { respond(ScreeningDecision.ALLOW) }
        handler.postDelayed(fallback, 4000)
        worker.execute {
            val decision = runCatching {
                val settings = ConfigStore(this).current().antiFraud
                if (!settings.callScreeningEnabled || !PolicyManager(this).isOwner) return@runCatching ScreeningDecision.ALLOW
                val handle = details.handle
                val number = handle?.schemeSpecificPart
                    ?.takeIf { handle.scheme == PhoneAccount.SCHEME_TEL && details.handlePresentation == TelecomManager.PRESENTATION_ALLOWED }
                    ?.let(::normalizeNumber)
                val trusted = number != null && (number in settings.trustedNumbers || knownContact(number))
                CallScreeningPolicy.decide(number, trusted, WaitCallWindow(this).active(settings))
            }.getOrDefault(ScreeningDecision.ALLOW)
            handler.post {
                handler.removeCallbacks(fallback)
                respond(decision)
            }
        }
    }

    private fun knownContact(number: String): Boolean {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false
        val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        return contentResolver.query(lookup, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)
            ?.use { it.moveToFirst() } == true
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        super.onDestroy()
    }
}

internal object SmsOtpDetector {
    // Android ICU rejects (?U), while JVM \b is ASCII-only without (?U); use explicit Unicode word boundaries.
    private val hint = Regex(
        """(?<![\p{L}\p{N}_])(?:код\p{L}*|code|otp|passcode|verification)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )
    private val digits = Regex("(?<![0-9])[0-9]{4,8}(?![0-9])")
    fun matches(text: String): Boolean = hint.containsMatchIn(text) && digits.containsMatchIn(text)
}

internal data class CallCard(
    val key: String, val name: String, val answer: PendingIntent, val decline: PendingIntent, val warning: Boolean,
    val icon: android.graphics.drawable.Icon?
)

internal object CallCards {
    val calls = MutableStateFlow<List<CallCard>>(emptyList())
    val otp = MutableStateFlow(0L)
    @Volatile var warningUntil = 0L
}

class ElderNotificationListenerService : NotificationListenerService() {
    private val alerts = mutableMapOf<String, Long>()

    override fun onListenerConnected() {
        runCatching { createDeviceProtectedStorageContext().filesDir.resolve("nls.connected").writeText("connected") }
        val active: Array<out StatusBarNotification> =
            runCatching { activeNotifications.orEmpty() }.getOrNull() ?: emptyArray<StatusBarNotification>()
        active.forEach(::onNotificationPosted)
    }

    override fun onListenerDisconnected() {
        runCatching { createDeviceProtectedStorageContext().filesDir.resolve("nls.connected").delete() }
        CallCards.calls.value = emptyList()
        CallCards.otp.value = 0
        alerts.clear()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        CallCards.calls.value = CallCards.calls.value.filterNot { it.key == sbn.key }
        alerts.remove(sbn.key)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // A malformed notification must never crash the main process (it hosts HOME).
        runCatching { handle(sbn) }.onFailure { Log.w("ElderNls", "Notification skipped: ${it.javaClass.simpleName}") }
    }

    private fun handle(sbn: StatusBarNotification) {
        if (!PolicyManager(this).isOwner) return
        val extras = sbn.notification.extras
        val config = ConfigStore(this).current()
        val dialer = getSystemService(TelecomManager::class.java).defaultDialerPackage
        val approved = sbn.packageName == dialer || sbn.packageName in messagingPackages &&
            sbn.packageName in config.lockTask.allowedPackages
        val callType = extras.getInt(Notification.EXTRA_CALL_TYPE, Notification.CallStyle.CALL_TYPE_UNKNOWN)
        val isIncoming = callType == Notification.CallStyle.CALL_TYPE_INCOMING ||
            callType == Notification.CallStyle.CALL_TYPE_UNKNOWN && sbn.notification.category == Notification.CATEGORY_CALL
        val answer = extras.getParcelable(Notification.EXTRA_ANSWER_INTENT, PendingIntent::class.java)
            ?: findCallAction(sbn.notification, setOf("answer", "accept", "ответить", "принять"))
        val decline = extras.getParcelable(Notification.EXTRA_DECLINE_INTENT, PendingIntent::class.java)
            ?: findCallAction(sbn.notification, setOf("decline", "reject", "отклонить", "сбросить"))
        if (approved && isIncoming && answer != null && decline != null && answer != decline &&
            answer.creatorPackage == sbn.packageName && decline.creatorPackage == sbn.packageName) {
            val person = extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
            val fresh = CallCards.calls.value.none { it.key == sbn.key }
            val name = person?.name ?: extras.getCharSequence(Notification.EXTRA_TITLE) ?: "Входящий звонок"
            val card = CallCard(sbn.key, name.take(120).toString(), answer, decline,
                sbn.packageName == dialer && CallCards.warningUntil > System.currentTimeMillis(), person?.icon)
            val updated = CallCards.calls.value.map { if (it.key == sbn.key) card else it }
            CallCards.calls.value = if (fresh) updated + card else updated
            if (fresh) openOverlay()
        } else {
            CallCards.calls.value = CallCards.calls.value.filterNot { it.key == sbn.key }
        }

        if (config.antiFraud.smsCodeAlertEnabled && sbn.packageName == Telephony.Sms.getDefaultSmsPackage(this)) {
            val message = lastMessage(extras)
            val text = message?.text ?: extras.getCharSequence(Notification.EXTRA_TEXT) ?: ""
            val messageAt = message?.timestamp ?: sbn.postTime
            if (SmsOtpDetector.matches(text.toString()) && alerts[sbn.key] != messageAt) {
                alerts[sbn.key] = messageAt
                CallCards.otp.value = System.currentTimeMillis()
                TelemetryQueue(this).add("SMS_CODE_ALERT_SHOWN")
                openOverlay()
            }
        }
    }

    // The typed getParcelableArray(key, Bundle::class.java) can fail with ClassCastException because the
    // framework stores Parcelable[]; read untyped and keep only Bundle elements.
    @Suppress("DEPRECATION")
    private fun lastMessage(extras: Bundle): Notification.MessagingStyle.Message? = runCatching {
        val bundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            ?.filterIsInstance<Bundle>()?.toTypedArray<Parcelable>()
        Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles).lastOrNull()
    }.getOrNull()

    private fun findCallAction(notification: Notification, labels: Set<String>): PendingIntent? =
        notification.actions.orEmpty().singleOrNull {
            it.title?.toString()?.trim()?.lowercase() in labels
        }?.actionIntent

    private fun openOverlay() {
        startActivity(Intent(this, IncomingCallOverlayActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        ))
    }

    private companion object {
        val messagingPackages = setOf("com.whatsapp", "org.telegram.messenger", "ru.oneme.app")
    }
}

internal fun sendCallAction(context: Context, action: PendingIntent): Boolean = runCatching {
    val options = ActivityOptions.makeBasic()
        .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
    action.send(context, 0, null, null, null, null, options.toBundle())
}.isSuccess
