package io.github.oviron.eldershell

import android.Manifest
import android.app.ActivityManager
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
import android.os.Process
import android.util.AtomicFile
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
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

internal enum class ScreeningDecision { ALLOW, WARN, BLOCK, REJECT }

internal enum class NumberKind {
    /** Russian +7 number (+7 followed by 10 digits, not a Kazakhstan range). */
    RU,
    /** Short/service number without a country code, 3–6 digits (e.g. 900, 0611). Treated as local. */
    SHORT,
    /** Kazakhstan shares country code +7: ranges +7 0xx, +7 6xx, +7 7xx. Foreign for screening. */
    KZ,
    /** Any other valid E.164 number. */
    FOREIGN,
    /** Digits that fit none of the above (malformed +7, 7–9 or 12+ digits without "+"). */
    OTHER
}

/** [number] is E.164 ("+7…") for RU/KZ/FOREIGN and plain digits for SHORT/OTHER. */
internal data class ParsedNumber(val number: String, val kind: NumberKind)

private val kazakhstanRanges = setOf('0', '6', '7')

/**
 * Parses a presented caller number in the Russian local context. Returns null when nothing usable is
 * presented (no digits), which the policy treats as a hidden number.
 */
internal fun parseNumber(raw: String?): ParsedNumber? {
    if (raw == null) return null
    val trimmed = raw.trim()
    val plus = trimmed.startsWith("+")
    val digits = trimmed.filter { it in '0'..'9' }
    if (digits.isEmpty()) return null
    if (!plus) {
        return when {
            digits.length in 3..6 -> ParsedNumber(digits, NumberKind.SHORT)
            digits.length == 11 && (digits[0] == '8' || digits[0] == '7') -> classifyE164("+7" + digits.drop(1))
            digits.length == 10 -> classifyE164("+7$digits")
            else -> ParsedNumber(digits, NumberKind.OTHER)
        }
    }
    return classifyE164("+$digits")
}

private fun classifyE164(number: String): ParsedNumber = when {
    !numberPattern.matches(number) -> ParsedNumber(number.drop(1), NumberKind.OTHER)
    number.startsWith("+7") && number.length != 12 -> ParsedNumber(number.drop(1), NumberKind.OTHER)
    number.startsWith("+7") && number[2] in kazakhstanRanges -> ParsedNumber(number, NumberKind.KZ)
    number.startsWith("+7") -> ParsedNumber(number, NumberKind.RU)
    else -> ParsedNumber(number, NumberKind.FOREIGN)
}

/** Canonical form for trusted-number and contact lookups, or null for a hidden number. */
internal fun normalizeNumber(raw: String): String? = parseNumber(raw)?.number

internal object CallScreeningPolicy {
    /**
     * - hidden (null) → REJECT;
     * - trusted (allow list / contact) → ALLOW, whatever the country;
     * - RU and SHORT (local) → BLOCK silently, or WARN (pass with a red banner) inside the wait window;
     * - KZ, FOREIGN and malformed → REJECT, the wait window does not apply to them.
     */
    fun decide(number: ParsedNumber?, trusted: Boolean, window: Boolean): ScreeningDecision = when {
        number == null -> ScreeningDecision.REJECT
        trusted -> ScreeningDecision.ALLOW
        number.kind == NumberKind.RU || number.kind == NumberKind.SHORT ->
            if (window) ScreeningDecision.WARN else ScreeningDecision.BLOCK
        else -> ScreeningDecision.REJECT
    }

    /** Telemetry reason for a screened call; never contains the number itself. */
    fun reason(number: ParsedNumber?): String = number?.kind?.name?.lowercase() ?: "hidden"
}

internal class WaitCallWindow(private val context: Context) {
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("wait_call", Context.MODE_PRIVATE)

    fun active(settings: AntiFraudSettings, now: Long = System.currentTimeMillis()): Boolean = endsAt(settings, now) != null

    /** End of the open window (local button or remote command), for the countdown on HOME. */
    fun endsAt(settings: AntiFraudSettings, now: Long = System.currentTimeMillis()): Long? {
        val local = prefs.getLong("until", 0)
        val remote = settings.remoteWaitCallUntilEpochMs.takeIf { it - now in 1..60 * 60_000L } ?: 0
        return maxOf(local, remote).takeIf { it > now }
    }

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
    @Volatile private var destroyed = false

    /** Queued work (telemetry) finishes after onDestroy; submissions after shutdown are dropped, not thrown. */
    private fun background(task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (_: RejectedExecutionException) {
            Log.w("ElderScreening", "Background task dropped after shutdown")
        }
    }

    override fun onScreenCall(details: Call.Details) {
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        val completed = AtomicBoolean()
        fun respond(decision: ScreeningDecision, reason: String) {
            if (destroyed || !completed.compareAndSet(false, true)) return
            val blocked = decision in setOf(ScreeningDecision.BLOCK, ScreeningDecision.REJECT)
            respondToCall(details, CallResponse.Builder().setDisallowCall(blocked)
                .setRejectCall(decision == ScreeningDecision.REJECT).build())
            val meta = mapOf("reason" to reason, "decision" to decision.name.lowercase())
            when (decision) {
                ScreeningDecision.BLOCK, ScreeningDecision.REJECT ->
                    background { TelemetryQueue(this).add("UNKNOWN_CALL_BLOCKED", meta) }
                ScreeningDecision.WARN -> {
                    CallCards.warningUntil = System.currentTimeMillis() + 90_000
                    background { TelemetryQueue(this).add("WAIT_CALL_PASSED", meta) }
                }
                else -> Unit
            }
        }
        val fallback = Runnable { respond(ScreeningDecision.ALLOW, "timeout") }
        handler.postDelayed(fallback, 4000)
        background {
            val (decision, reason) = runCatching {
                val config = ConfigStore(this).current()
                val settings = config.antiFraud
                if (!settings.callScreeningEnabled || !PolicyManager(this).isOwner) {
                    return@runCatching ScreeningDecision.ALLOW to "disabled"
                }
                val handle = details.handle
                val number = handle?.schemeSpecificPart
                    ?.takeIf { handle.scheme == PhoneAccount.SCHEME_TEL && details.handlePresentation == TelecomManager.PRESENTATION_ALLOWED }
                    ?.let(::parseNumber)
                val trusted = number != null &&
                    (number.number in settings.trustedNumbers || config.contacts.any { it.phone == number.number } ||
                        knownContact(number.number))
                CallScreeningPolicy.decide(number, trusted, WaitCallWindow(this).active(settings)) to
                    CallScreeningPolicy.reason(number)
            }.getOrDefault(ScreeningDecision.ALLOW to "error")
            handler.post {
                handler.removeCallbacks(fallback)
                respond(decision, reason)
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
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        // shutdown(), not shutdownNow(): let already queued telemetry writes complete.
        worker.shutdown()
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

/**
 * Coarse sender category for telemetry. The sender itself is not sent: a notification title may be a
 * contact name or a private phone number, which cannot be told apart from a bank's alphanumeric ID.
 */
internal fun smsSenderKind(title: String?): String = when {
    title.isNullOrBlank() -> "unknown"
    title.all { it.isDigit() || it in "+-() " } -> "numeric"
    else -> "named"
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

/**
 * Real connection state of [ElderNotificationListenerService], shared with :svc for the heartbeat.
 *
 * The listener runs in the main process, the heartbeat in :svc, so the state lives in a small file that
 * is re-read on every check (SharedPreferences would be cached per process). The file records the pid of
 * the listener's process: if that process died without onListenerDisconnected (crash, kill), the pid is
 * no longer alive and the listener is reported as disconnected instead of a stale "connected".
 */
internal object NlsState {
    private const val FILE = "nls.state"
    private const val TMP_FILE = "nls.state.tmp"
    private const val LEGACY_FILE = "nls.connected"

    private fun stateFile(context: Context) = context.createDeviceProtectedStorageContext().filesDir.resolve(FILE)

    fun markConnected(context: Context, connected: Boolean, pid: Int = Process.myPid()) {
        runCatching {
            val dir = context.createDeviceProtectedStorageContext().filesDir
            dir.resolve(LEGACY_FILE).delete()
            val tmp = dir.resolve(TMP_FILE)
            val target = dir.resolve(FILE)
            tmp.writeText(if (connected) "1:$pid" else "0")
            if (!tmp.renameTo(target)) {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            }
        }.onFailure { Log.w("ElderNls", "Listener state not persisted") }
    }

    fun isConnected(context: Context, alivePids: Set<Int> = ownAlivePids(context)): Boolean = runCatching {
        val state = stateFile(context).readText().trim()
        state.startsWith("1:") && state.removePrefix("1:").toInt() in alivePids
    }.getOrDefault(false)

    private fun ownAlivePids(context: Context): Set<Int> =
        context.getSystemService(ActivityManager::class.java)?.runningAppProcesses.orEmpty()
            .filter { it.processName == context.packageName }
            .map { it.pid }
            .toSet()
}

class ElderNotificationListenerService : NotificationListenerService() {
    private val alerts = mutableMapOf<String, Long>()

    override fun onListenerConnected() {
        NlsState.markConnected(this, connected = true)
        val active: Array<out StatusBarNotification> =
            runCatching { activeNotifications.orEmpty() }.getOrNull() ?: emptyArray<StatusBarNotification>()
        active.forEach(::onNotificationPosted)
    }

    override fun onListenerDisconnected() {
        NlsState.markConnected(this, connected = false)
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
                // Fact of the alert only: no SMS text, code, sender name or number (CONFIG-AND-TELEMETRY §3).
                val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                TelemetryQueue(this).add("SMS_CODE_ALERT_SHOWN",
                    mapOf("channel" to "sms", "senderKind" to smsSenderKind(title)))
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
