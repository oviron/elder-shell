package io.github.oviron.eldershell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.AtomicFile
import android.util.Log
import io.github.oviron.eldershell.dpc.PolicyManager
import java.net.Inet4Address
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Remote administration (CONFIG-AND-TELEMETRY-SPEC §4). Commands are signed with the same Ed25519 key as
 * the config; the private key never leaves the administrator's Mac, so the server only relays files and a
 * compromised server cannot forge a command. [RemoteCommand.seq] is strictly increasing and persisted
 * before execution: a replayed or re-downloaded command never runs twice, REBOOT cannot loop.
 */
@Serializable
enum class CommandType {
    /** Device Owner reboot (refused by the platform during a call). */
    REBOOT,
    /** Lifts Lock Task, status bar and Wi-Fi restrictions for [RemoteCommand.minutes]. */
    MAINTENANCE,
    /** Turns on wireless debugging for scrcpy/adb through the home router for [RemoteCommand.minutes]. */
    SUPPORT_START,
    SUPPORT_STOP,
    /** Large note on HOME from the family, until she taps ПОНЯТНО. */
    MESSAGE,
    /** Full synchronization now (config, photos, updates, heartbeat). */
    SYNC
}

@Serializable
data class RemoteCommand(
    val seq: Long,
    val type: CommandType,
    val expiresAtEpochMs: Long,
    val minutes: Int = 0,
    val text: String = "",
    val from: String = ""
)

@Serializable
data class CommandBatch(val commands: List<RemoteCommand>)

internal const val MAX_SUPPORT_MINUTES = 240
internal const val MAX_MAINTENANCE_MINUTES = 60
internal const val MAX_MESSAGE_LENGTH = 300
private const val MAX_COMMAND_LIFETIME_MS = 24 * 60 * 60_000L

internal fun validateCommand(command: RemoteCommand, now: Long): RemoteCommand {
    require(command.seq > 0)
    require(command.expiresAtEpochMs - now <= MAX_COMMAND_LIFETIME_MS) { "Command lifetime too long" }
    when (command.type) {
        CommandType.SUPPORT_START -> require(command.minutes in 1..MAX_SUPPORT_MINUTES)
        CommandType.MAINTENANCE -> require(command.minutes in 1..MAX_MAINTENANCE_MINUTES)
        CommandType.MESSAGE -> {
            require(command.text.isNotBlank() && command.text.length <= MAX_MESSAGE_LENGTH)
            require(command.text.none { it.isISOControl() && it != '\n' })
            require(command.from.length <= LABEL_MAX && command.from.none(Char::isISOControl))
        }
        else -> Unit
    }
    return command
}

/**
 * Verifies the signed batch and returns the commands to run now, oldest first: newer than [lastSeq] and
 * not expired. The whole batch is rejected if anything in it is malformed or out of order.
 */
internal fun commandsToRun(payload: ByteArray, signature: String, publicKey: String, lastSeq: Long, now: Long): List<RemoteCommand> {
    SignedConfigManager.verify(payload, signature, publicKey)
    val batch = configJson.decodeFromString<CommandBatch>(payload.decodeToString())
    require(batch.commands.size <= 32)
    batch.commands.forEach { validateCommand(it, now) }
    require(batch.commands.zipWithNext().all { (a, b) -> a.seq < b.seq }) { "Commands out of order" }
    return batch.commands.filter { it.seq > lastSeq && it.expiresAtEpochMs > now }
}

/** Note from the family shown on HOME; a file, because :svc writes it and the HOME process reads it. */
@Serializable
internal data class FamilyMessage(val text: String, val from: String, val receivedAtEpochMs: Long)

internal object FamilyMessages {
    private fun file(context: Context) =
        AtomicFile(context.createDeviceProtectedStorageContext().filesDir.resolve("message.json"))

    fun current(context: Context): FamilyMessage? = runCatching {
        configJson.decodeFromString<FamilyMessage>(file(context).readFully().decodeToString())
    }.getOrNull()

    fun show(context: Context, message: FamilyMessage) {
        val target = file(context)
        val output = target.startWrite()
        try {
            output.write(configJson.encodeToString(message).toByteArray())
            target.finishWrite(output)
        } catch (error: Exception) {
            target.failWrite(output)
            throw error
        }
    }

    fun dismiss(context: Context) = file(context).delete()
}

/**
 * Support session: wireless debugging on for a limited time, so the administrator can run
 * `adb connect` + scrcpy through the home router's reverse SSH channels. Needs WRITE_SECURE_SETTINGS
 * (granted once by `pm grant` at provisioning) and the home Wi-Fi marked as trusted for wireless debugging
 * on site: an untrusted network opens a SystemUI dialog that Lock Task blocks, and the platform resets the
 * setting. Outside a session debugging returns to the state it had before, so banking apps see it off.
 */
internal class RemoteSupport(private val context: Context) {
    /**
     * A file, not SharedPreferences: :svc starts and stops sessions, while PolicyManager in the HOME process
     * must see the current state to allow screen capture for scrcpy (SharedPreferences cache per process).
     */
    @Serializable
    private data class State(
        val until: Long = 0,
        val previousDevelopment: Int = 0,
        val previousAdb: Int = 1,
        /** adbd TLS port found over mDNS for this session (it changes each time debugging is enabled). */
        val adbPort: Int = 0
    )

    private val file = AtomicFile(context.createDeviceProtectedStorageContext().filesDir.resolve("support.json"))
    private val resolver get() = context.contentResolver

    private fun state(): State? = runCatching { configJson.decodeFromString<State>(file.readFully().decodeToString()) }.getOrNull()

    private fun save(state: State?) {
        if (state == null) { file.delete(); return }
        val output = file.startWrite()
        try {
            output.write(configJson.encodeToString(state).toByteArray())
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    val until: Long get() = state()?.until ?: 0
    fun active(now: Long = System.currentTimeMillis()): Boolean = until > now

    fun start(minutes: Int, now: Long = System.currentTimeMillis()): Boolean {
        val previous = state()?.takeIf { it.until > now } ?: State(
            previousDevelopment = Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0),
            previousAdb = Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, 0))
        save(previous.copy(until = now + minutes.coerceIn(1, MAX_SUPPORT_MINUTES) * 60_000L, adbPort = 0))
        return runCatching {
            Settings.Global.putInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
            Settings.Global.putInt(resolver, Settings.Global.ADB_ENABLED, 1)
            Settings.Global.putInt(resolver, ADB_WIFI_ENABLED, 1)
        }.onFailure { Log.w("ElderSupport", "Secure settings are not writable: ${it.javaClass.simpleName}") }.isSuccess
    }

    fun stop() {
        val previous = state() ?: return
        save(null)
        runCatching {
            Settings.Global.putInt(resolver, ADB_WIFI_ENABLED, 0)
            Settings.Global.putInt(resolver, Settings.Global.ADB_ENABLED, previous.previousAdb)
            Settings.Global.putInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, previous.previousDevelopment)
        }.onFailure { Log.w("ElderSupport", "Secure settings are not writable: ${it.javaClass.simpleName}") }
    }

    /** Stops an expired session (also after a reboot or a missed alarm). True while a session runs. */
    fun reconcile(now: Long = System.currentTimeMillis()): Boolean {
        if (state() != null && !active(now)) {
            stop()
            TelemetryQueue(context).add("SUPPORT_STOPPED", mapOf("reason" to "expired"))
            context.sendBroadcast(Intent(context, PolicyRefreshReceiver::class.java))
        }
        return active(now)
    }

    /** Wireless debugging actually listening (the platform turns it off on an untrusted network). */
    fun wirelessDebuggingOn(): Boolean = Settings.Global.getInt(resolver, ADB_WIFI_ENABLED, 0) == 1

    /**
     * TLS port of adbd for wireless debugging; random each time it is enabled. Apps may not read
     * `service.adb.tls.port` (SELinux adbd_prop), so the phone finds its own `_adb-tls-connect` mDNS
     * advertisement and matches it by its Wi-Fi address. Cached for the session.
     */
    fun adbPort(wifiIp: String): Int {
        val current = state() ?: return 0
        if (current.adbPort > 0) return current.adbPort
        if (wifiIp.isEmpty()) return 0
        val port = discoverOwnAdbPort(wifiIp)
        if (port > 0) save(current.copy(adbPort = port))
        return port
    }

    private fun discoverOwnAdbPort(wifiIp: String, timeoutMs: Long = 6_000): Int {
        val nsd = context.getSystemService(android.net.nsd.NsdManager::class.java) ?: return 0
        val found = java.util.concurrent.CompletableFuture<Int>()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val callbacks = mutableListOf<android.net.nsd.NsdManager.ServiceInfoCallback>()
        val discovery = object : android.net.nsd.NsdManager.DiscoveryListener {
            override fun onServiceFound(service: android.net.nsd.NsdServiceInfo) {
                val callback = object : android.net.nsd.NsdManager.ServiceInfoCallback {
                    override fun onServiceUpdated(info: android.net.nsd.NsdServiceInfo) {
                        if (info.hostAddresses.any { it.hostAddress == wifiIp } && info.port > 0) found.complete(info.port)
                    }
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                    override fun onServiceLost() = Unit
                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                synchronized(callbacks) { callbacks += callback }
                runCatching { nsd.registerServiceInfoCallback(service, executor, callback) }
            }
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(service: android.net.nsd.NsdServiceInfo) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { found.complete(0) }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        return try {
            nsd.discoverServices(ADB_TLS_SERVICE, android.net.nsd.NsdManager.PROTOCOL_DNS_SD, discovery)
            runCatching { found.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(0)
        } catch (error: RuntimeException) {
            Log.w("ElderSupport", "mDNS discovery unavailable: ${error.javaClass.simpleName}")
            0
        } finally {
            runCatching { nsd.stopServiceDiscovery(discovery) }
            synchronized(callbacks) { callbacks.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } } }
            executor.shutdown()
        }
    }

    /**
     * IPv4 address of the phone in the Wi-Fi LAN (what the router can reach). Read from the interface, not
     * from the active network: with the always-on VPN the active network is the tunnel.
     */
    fun wifiAddress(): String = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && it.name.startsWith("wlan") }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }.getOrNull().orEmpty()

    companion object {
        /** Settings.Global.ADB_WIFI_ENABLED is @hide; the key is stable since Android 11. */
        const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        private const val ADB_TLS_SERVICE = "_adb-tls-connect._tcp"
    }
}

/** Runs verified commands in :svc. Results go to telemetry only as short technical values. */
internal class CommandExecutor(private val context: Context, private val requestSync: () -> Unit) {
    private val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences("commands", Context.MODE_PRIVATE)

    val lastSeq: Long get() = prefs.getLong("lastSeq", 0)

    fun run(commands: List<RemoteCommand>) {
        commands.forEach { command ->
            // Persist first: a REBOOT (or a crash) must not make the same command run again.
            prefs.edit().putLong("lastSeq", command.seq).commit()
            val result = runCatching { execute(command) }
            val meta = mapOf("seq" to command.seq.toString(), "command" to command.type.name)
            if (result.isSuccess) TelemetryQueue(context).add("COMMAND_DONE", meta)
            else TelemetryQueue(context).add("COMMAND_FAILED", meta + ("reason" to (result.exceptionOrNull()?.javaClass?.simpleName ?: "")))
        }
    }

    private fun execute(command: RemoteCommand) {
        when (command.type) {
            CommandType.REBOOT -> PolicyManager(context).reboot()
            // Maintenance state lives in the HOME process (its SharedPreferences), so it is set there.
            CommandType.MAINTENANCE -> context.sendBroadcast(Intent(context, MaintenanceReceiver::class.java)
                .putExtra(MaintenanceReceiver.EXTRA_MINUTES, command.minutes))
            CommandType.SUPPORT_START -> {
                val support = RemoteSupport(context)
                check(support.start(command.minutes)) { "WRITE_SECURE_SETTINGS missing" }
                // Screen capture is allowed for the session, otherwise scrcpy shows only black frames.
                context.sendBroadcast(Intent(context, PolicyRefreshReceiver::class.java))
                TelemetryQueue(context).add("SUPPORT_STARTED", mapOf("minutes" to command.minutes.toString()))
                requestSync()
            }
            CommandType.SUPPORT_STOP -> {
                RemoteSupport(context).stop()
                context.sendBroadcast(Intent(context, PolicyRefreshReceiver::class.java))
                TelemetryQueue(context).add("SUPPORT_STOPPED", mapOf("reason" to "command"))
                requestSync()
            }
            CommandType.MESSAGE -> {
                FamilyMessages.show(context, FamilyMessage(command.text.trim(), command.from.trim(), System.currentTimeMillis()))
                context.startActivity(homeIntent(context))
            }
            CommandType.SYNC -> requestSync()
        }
    }
}

/**
 * Not exported: only :svc (after verifying a signed command) can open maintenance. HOME itself is an
 * exported activity, so it never takes such a request from intent extras.
 */
class MaintenanceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val minutes = intent.getIntExtra(EXTRA_MINUTES, 0)
        val policy = PolicyManager(context)
        if (!policy.isOwner || minutes !in 1..MAX_MAINTENANCE_MINUTES) return
        policy.allowMaintenance(minutes)
        context.startActivity(homeIntent(context))
    }

    companion object {
        const val EXTRA_MINUTES = "minutes"
    }
}

internal fun homeIntent(context: Context): Intent =
    Intent(context, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
