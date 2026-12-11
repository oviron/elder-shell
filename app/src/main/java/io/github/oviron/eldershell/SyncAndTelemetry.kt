package io.github.oviron.eldershell

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteOpenHelper
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.telecom.TelecomManager
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.oviron.eldershell.dpc.PolicyManager
import java.util.concurrent.TimeUnit
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
internal data class TelemetryEvent(
    val eventType: String,
    val timestampEpochMs: Long,
    val meta: Map<String, String> = emptyMap()
)

/**
 * Event metadata is restricted to short technical values: never SMS/notification text, codes, phone
 * numbers or names (CONFIG-AND-TELEMETRY-SPEC §3). Invalid entries are dropped, not truncated.
 */
internal fun sanitizeMeta(meta: Map<String, String>): Map<String, String> = meta.entries
    .filter { (key, value) -> metaKeyPattern.matches(key) && value.length <= 64 && value.none(Char::isISOControl) }
    .take(8)
    .associate { it.key to it.value }

private val metaKeyPattern = Regex("[A-Za-z][A-Za-z0-9_]{0,31}")

/** Runs [block], retrying up to [attempts] times with a short back-off while another process holds the DB lock. */
internal fun <T> retryOnDatabaseLock(attempts: Int = 3, backoffMs: Long = 50, block: () -> T): T {
    var attempt = 1
    while (true) {
        try {
            return block()
        } catch (error: SQLiteDatabaseLockedException) {
            if (attempt >= attempts) throw error
            Thread.sleep(backoffMs * attempt)
            attempt++
        }
    }
}

/** Shared by the main process (UI, NLS, call screening) and :svc (heartbeat); hence the lock retries. */
internal class TelemetryQueue(context: Context) : SQLiteOpenHelper(
    context.createDeviceProtectedStorageContext(), "elder-events.db", null, 2
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL, " +
            "created INTEGER NOT NULL, meta TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE events ADD COLUMN meta TEXT")
    }

    fun add(type: String, meta: Map<String, String> = emptyMap()) {
        try {
            require(type in eventTypes)
            val encoded = sanitizeMeta(meta).takeIf { it.isNotEmpty() }?.let { configJson.encodeToString(it) }
            retryOnDatabaseLock { insert(writableDatabase, type, System.currentTimeMillis(), encoded) }
        } catch (_: RuntimeException) {
            Log.w("ElderSync", "Telemetry event could not be queued")
        } finally {
            close()
        }
    }

    fun batch(): List<Pair<Long, TelemetryEvent>> = retryOnDatabaseLock {
        readableDatabase.rawQuery("SELECT id, type, created, meta FROM events ORDER BY id LIMIT 100", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val meta = if (cursor.isNull(3)) emptyMap() else decodeMeta(cursor.getString(3))
                    add(cursor.getLong(0) to TelemetryEvent(cursor.getString(1), cursor.getLong(2), meta))
                }
            }
        }
    }

    fun acknowledge(lastId: Long) {
        retryOnDatabaseLock { writableDatabase.delete("events", "id <= ?", arrayOf(lastId.toString())) }
    }

    private fun decodeMeta(encoded: String): Map<String, String> =
        runCatching { sanitizeMeta(configJson.decodeFromString<Map<String, String>>(encoded)) }.getOrDefault(emptyMap())

    private fun insert(db: SQLiteDatabase, type: String, now: Long, meta: String?) {
        db.beginTransaction()
        try {
            db.insertOrThrow("events", null, ContentValues().apply {
                put("type", type)
                put("created", now)
                put("meta", meta)
            })
            db.execSQL("DELETE FROM events WHERE id <= (SELECT max(id) - 1000 FROM events)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private companion object {
        val eventTypes = setOf("BOOT_SELF_CHECK", "BATTERY_LOW", "RINGER_NOT_NORMAL",
            "UNKNOWN_CALL_BLOCKED", "WAIT_CALL_WINDOW_ACTIVATED", "WAIT_CALL_PASSED",
            "SMS_CODE_ALERT_SHOWN", "CRASH_RECOVERY", "CONFIG_APPLIED", "CONFIG_REJECTED",
            "COMMAND_DONE", "COMMAND_FAILED", "COMMANDS_REJECTED", "SUPPORT_STARTED", "SUPPORT_STOPPED", "MESSAGE_READ")
    }
}

private data class HttpPayload(val body: ByteArray, val signature: String)

private fun connection(url: String): HttpsURLConnection = (httpsUrl(url).toURL().openConnection() as HttpsURLConnection)
    .apply {
        instanceFollowRedirects = false
        connectTimeout = 12_000
        readTimeout = 15_000
        useCaches = false
    }

private fun readPayload(url: String, limit: Long, signatureRequired: Boolean): HttpPayload {
    val request = connection(url)
    try {
        check(request.responseCode == 200) { "Unexpected HTTP response" }
        val signature = request.getHeaderField("X-Signature").orEmpty()
        if (signatureRequired) require(signature.isNotBlank())
        val bytes = ByteArrayOutputStream()
        request.inputStream.use { stream -> stream.copyLimited(bytes, limit) }
        return HttpPayload(bytes.toByteArray(), signature)
    } finally {
        request.disconnect()
    }
}

private fun InputStream.copyLimited(output: java.io.OutputStream, limit: Long): Long {
    val buffer = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        val count = read(buffer)
        if (count < 0) return total
        total += count
        require(total <= limit) { "Response exceeds allowed size" }
        output.write(buffer, 0, count)
    }
}

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

@Serializable
private data class UpdateManifest(val manifestVersion: Long, val packages: List<PackageUpdate>)

@Serializable
private data class PackageUpdate(
    val packageName: String, val versionCode: Long, val minAndroidSdk: Int, val files: List<UpdateFile>
)

@Serializable
private data class UpdateFile(val url: String, val sha256: String, val sizeBytes: Long)

private class SilentPackageUpdater(private val context: Context) {
    private val manager = context.packageManager
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    fun sync(config: ElderConfig) {
        val endpoint = config.telemetry.updateManifestUrl
        if (endpoint.isBlank() || BuildConfig.CONFIG_PUBLIC_KEY.isBlank() || !mayInstall()) return
        val response = readPayload(endpoint, 256 * 1024, signatureRequired = true)
        SignedConfigManager.verify(response.body, response.signature, BuildConfig.CONFIG_PUBLIC_KEY)
        val manifest = configJson.decodeFromString<UpdateManifest>(response.body.decodeToString())
        require(manifest.manifestVersion >= prefs.getLong("manifestVersion", 0))
        require(manifest.packages.size <= 15 && manifest.packages.distinctBy { it.packageName }.size == manifest.packages.size)
        val allowed = PolicyManager(context).allowedPackages(config)
        // Adding a LAUNCH_APP tile plus a manifest entry is how an app is installed remotely.
        val requested = config.lockTask.allowedPackages.toSet() + context.packageName +
            config.allTiles.filter { it.type == TileType.LAUNCH_APP }.map { it.packageName } +
            listOf(config.network.alwaysOnVpnPackage).filter(String::isNotEmpty)
        prefs.edit().putLong("manifestVersion", manifest.manifestVersion).commit()
        // The VPN app is not a Lock Task package but may still be installed and updated.
        manifest.packages.filter {
            it.packageName in requested && (it.packageName in allowed || it.packageName == config.network.alwaysOnVpnPackage)
        }.forEach { update ->
            if (update.minAndroidSdk > Build.VERSION.SDK_INT || update.versionCode <= installed(update.packageName) ||
                !mayInstall() || pending(update)) return@forEach
            runCatching { install(update) }.onFailure { Log.w("ElderSync", "Package update failed verification or staging") }
        }
    }

    private fun pending(update: PackageUpdate): Boolean {
        val whenStaged = prefs.getLong("staged:${update.packageName}:${update.versionCode}", 0)
        return System.currentTimeMillis() - whenStaged in 0..15 * 60_000L ||
            manager.packageInstaller.mySessions.any { it.appPackageName == update.packageName && it.isCommitted }
    }

    private fun installed(name: String): Long = try {
        manager.getPackageInfo(name, PackageManager.PackageInfoFlags.of(0)).longVersionCode
    } catch (_: PackageManager.NameNotFoundException) {
        0
    }

    private fun mayInstall(): Boolean {
        if (!PolicyManager(context).isOwner) return false
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return false
        val battery = batteryState(context)
        val telecom = context.getSystemService(TelecomManager::class.java)
        return (battery.charging || battery.percent > 20) && !telecom.isInCall
    }

    private fun install(update: PackageUpdate) {
        require(packagePattern.matches(update.packageName) && update.versionCode > 0)
        require(update.files.size in 1..16 && update.files.all {
            it.sizeBytes in 1..128 * 1024 * 1024L && digestPattern.matches(it.sha256)
        } && update.files.sumOf(UpdateFile::sizeBytes) <= 256 * 1024 * 1024L)
        val work = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "update-").toFile()
        try {
            val files = update.files.mapIndexed { index, file -> download(file, work.resolve("$index.apk")) }
            val baseIndex = files.indexOfFirst { file ->
                manager.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(0))?.let {
                    it.packageName == update.packageName && it.longVersionCode == update.versionCode
                } == true
            }
            require(baseIndex >= 0) { "Base APK does not match signed package and version" }
            check(mayInstall() && update.versionCode > installed(update.packageName))
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(update.packageName)
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                setSize(update.files.sumOf(UpdateFile::sizeBytes))
            }
            val installer = manager.packageInstaller
            val sessionId = installer.createSession(params)
            var committed = false
            try {
                installer.openSession(sessionId).use { session ->
                    files.forEachIndexed { index, file ->
                        val name = if (index == baseIndex) "base.apk" else "split-$index.apk"
                        session.openWrite(name, 0, file.length()).use { output ->
                            file.inputStream().use { it.copyTo(output) }
                            session.fsync(output)
                        }
                    }
                    check(mayInstall() && update.versionCode > installed(update.packageName))
                    val resultIntent = Intent(context, InstallResultReceiver::class.java)
                        .setAction("io.github.oviron.eldershell.INSTALL_RESULT")
                    val result = PendingIntent.getBroadcast(context, sessionId, resultIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                    session.commit(result.intentSender)
                    committed = true
                    prefs.edit().putLong("staged:${update.packageName}:${update.versionCode}",
                        System.currentTimeMillis()).apply()
                }
            } finally {
                if (!committed) runCatching { installer.abandonSession(sessionId) }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun download(file: UpdateFile, output: File): File {
        val request = connection(file.url)
        try {
            check(request.responseCode == 200)
            val digest = MessageDigest.getInstance("SHA-256")
            val size = DigestInputStream(request.inputStream, digest).use { input ->
                output.outputStream().use { input.copyLimited(it, file.sizeBytes) }
            }
            require(size == file.sizeBytes && digest.digest().hex().equals(file.sha256, ignoreCase = true))
            return output
        } finally {
            request.disconnect()
        }
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            if (id >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(id) }
        }
        Log.i("ElderSync", "PackageInstaller result: $status")
    }
}

@Serializable
private data class Heartbeat(
    val deviceId: String,
    val timestampEpochMs: Long,
    val type: String = "HEARTBEAT",
    val batteryPercent: Int,
    val isCharging: Boolean,
    val ringerMode: String,
    val dndFilter: String,
    val lockTaskState: String,
    val isDefaultHome: Boolean,
    val isDeviceOwner: Boolean,
    val nlsConnected: Boolean,
    val callScreeningHeld: Boolean,
    val networkType: String,
    val configVersion: Long,
    val appVersions: Map<String, Long>,
    val events: List<TelemetryEvent>,
    /** Remote support: wireless debugging address, only while a session is open. */
    val supportUntilEpochMs: Long = 0,
    val wirelessDebugging: Boolean = false,
    val wifiIp: String = "",
    val adbPort: Int = 0
)

/** Defaults included: `type` and zero/false support fields are part of the wire format (spec §3). */
private val heartbeatJson = kotlinx.serialization.json.Json { encodeDefaults = true }

private data class BatteryState(val percent: Int, val charging: Boolean)

private fun batteryState(context: Context): BatteryState {
    val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
    val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
    return BatteryState(if (level >= 0 && scale > 0) level * 100 / scale else -1,
        status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
}

class SyncAndTelemetryService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Wakes the loop: polls commands; a full sync additionally when [fullSyncRequested] is set. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val fullSyncRequested = java.util.concurrent.atomic.AtomicBoolean(true)
    private val prefs by lazy { getSharedPreferences("sync", MODE_PRIVATE) }
    private val screenOn = object : BroadcastReceiver() {
        // She picked up the phone: fetch commands now, the administrator may be waiting for a session.
        override fun onReceive(context: Context, intent: Intent) { wake.trySend(Unit) }
    }

    private fun requestFullSync() {
        fullSyncRequested.set(true)
        wake.trySend(Unit)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Синхронизация настроек",
            NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL_ID).setContentTitle("Настройки устройства")
            .setSmallIcon(android.R.drawable.stat_notify_sync).setOngoing(true).build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON), RECEIVER_NOT_EXPORTED)
        val executor = CommandExecutor(this, ::requestFullSync)
        scope.launch {
            var lastFullSync = 0L
            while (isActive) {
                if (!PolicyManager(this@SyncAndTelemetryService).isOwner) {
                    stopSelf()
                    break
                }
                val support = RemoteSupport(this@SyncAndTelemetryService)
                val supporting = support.reconcile()
                var config = ConfigStore(this@SyncAndTelemetryService).current()
                val interval = config.telemetry.heartbeatIntervalMinutes.coerceAtMost(15) * 60_000L
                val now = android.os.SystemClock.elapsedRealtime()
                if (fullSyncRequested.getAndSet(false) || now - lastFullSync >= interval) {
                    config = synchronize()
                    lastFullSync = now
                }
                pollCommands(config, executor)
                runCatching { sendHeartbeat(config, support) }.onFailure { Log.w("ElderSync", "Heartbeat unavailable") }
                val pause = when {
                    supporting || support.active() -> SUPPORT_POLL_MS
                    getSystemService(android.os.PowerManager::class.java).isInteractive -> INTERACTIVE_POLL_MS
                    else -> interval
                }
                withTimeoutOrNull(pause) { wake.receive() }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("manual", false) == true) requestFullSync()
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenOn) }
        scope.cancel()
        super.onDestroy()
    }

    private fun pollCommands(config: ElderConfig, executor: CommandExecutor) {
        val url = config.telemetry.commandsUrl
        if (url.isBlank() || BuildConfig.CONFIG_PUBLIC_KEY.isBlank()) return
        val response = try {
            readPayload(url, 64 * 1024, signatureRequired = true)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            return // Offline or server unavailable: retried on the next tick.
        }
        val commands = try {
            commandsToRun(response.body, response.signature, BuildConfig.CONFIG_PUBLIC_KEY, executor.lastSeq,
                System.currentTimeMillis())
        } catch (error: Exception) {
            // A forged or broken file is reported once per distinct payload, not on every poll.
            val digest = MessageDigest.getInstance("SHA-256").digest(response.body).hex()
            if (prefs.getString("rejectedCommands", null) != digest) {
                prefs.edit().putString("rejectedCommands", digest).apply()
                TelemetryQueue(this).add("COMMANDS_REJECTED", mapOf("reason" to error.javaClass.simpleName))
            }
            return
        }
        executor.run(commands)
    }

    private fun synchronize(): ElderConfig {
        val store = ConfigStore(this)
        var config = store.current()
        val url = config.telemetry.configUrl.ifBlank { BuildConfig.CONFIG_URL }
        if (url.isNotBlank() && BuildConfig.CONFIG_PUBLIC_KEY.isNotBlank()) {
            try {
                val response = readPayload(url, 512 * 1024, signatureRequired = true)
                val update = store.update(response.body, response.signature)
                config = update.config
                if (update.changed) {
                    TelemetryQueue(this).add("CONFIG_APPLIED", mapOf("configVersion" to update.config.version.toString()))
                    sendBroadcast(Intent(this, PolicyRefreshReceiver::class.java))
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                TelemetryQueue(this).add("CONFIG_REJECTED", mapOf("reason" to error.javaClass.simpleName))
            }
        }
        config.contacts.filter { it.photoUrl.isNotEmpty() }.forEach { tile ->
            runCatching {
                val dir = createDeviceProtectedStorageContext().filesDir.resolve("photos").apply { mkdirs() }
                val target = dir.resolve(tile.photoSha256.lowercase())
                if (target.isFile) return@runCatching
                val response = readPayload(tile.photoUrl, 4 * 1024 * 1024, signatureRequired = false)
                val digest = MessageDigest.getInstance("SHA-256").digest(response.body).hex()
                require(digest.equals(tile.photoSha256, ignoreCase = true))
                val temp = File.createTempFile("photo-", ".part", dir)
                try {
                    temp.writeBytes(response.body)
                    check(temp.renameTo(target))
                } finally {
                    temp.delete()
                }
            }
        }
        runCatching { SilentPackageUpdater(this).sync(config) }.onFailure { Log.w("ElderSync", "Update synchronization unavailable") }
        return config
    }

    private fun sendHeartbeat(config: ElderConfig, support: RemoteSupport) {
        val battery = batteryState(this)
        val audio = getSystemService(AudioManager::class.java)
        val notifications = getSystemService(NotificationManager::class.java)
        val ringer = when (audio.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> "NORMAL"
            AudioManager.RINGER_MODE_VIBRATE -> "VIBRATE"
            else -> "SILENT"
        }
        val dnd = when (notifications.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "ALL"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "PRIORITY"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "ALARMS"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "NONE"
            else -> "UNKNOWN"
        }
        val level = when (battery.percent) { in 0..5 -> 5; in 6..10 -> 10; in 11..20 -> 20; else -> 100 }
        val quiet = ringer != "NORMAL" || dnd in setOf("PRIORITY", "ALARMS", "NONE")
        if (level < prefs.getInt("batteryLevel", 100)) TelemetryQueue(this).add("BATTERY_LOW")
        if (quiet && !prefs.getBoolean("quiet", false)) TelemetryQueue(this).add("RINGER_NOT_NORMAL")
        prefs.edit().putInt("batteryLevel", level).putBoolean("quiet", quiet).apply()
        val endpoint = config.telemetry.endpointUrl
        if (endpoint.isBlank()) return
        val now = System.currentTimeMillis()
        val supporting = support.active(now)
        val wireless = supporting && support.wirelessDebuggingOn()
        val wifiIp = if (supporting) support.wifiAddress() else ""
        val adbPort = if (wireless) support.adbPort(wifiIp) else 0
        // A change of the support state or address is sent at once: the administrator is waiting for it.
        val supportState = "$supporting:$wireless:$wifiIp:$adbPort"
        val due = now - prefs.getLong("lastHeartbeat", 0) !in 0 until config.telemetry.heartbeatIntervalMinutes * 60_000L
        if (!due && prefs.getString("supportState", "") == supportState) return
        val queue = TelemetryQueue(this)
        try {
            val pending = queue.batch()
            val connection = getSystemService(ConnectivityManager::class.java)
            val caps = connection.getNetworkCapabilities(connection.activeNetwork)
            val network = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI"
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "CELLULAR"
                caps == null -> "NONE"
                else -> "OTHER"
            }
            val pm = packageManager
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).resolveActivity(pm)
            val roles = getSystemService(RoleManager::class.java)
            val task = when (getSystemService(ActivityManager::class.java).lockTaskModeState) {
                ActivityManager.LOCK_TASK_MODE_LOCKED -> "LOCKED"
                ActivityManager.LOCK_TASK_MODE_PINNED -> "PINNED"
                else -> "NONE"
            }
            val versionNames = listOfNotNull(packageName, getSystemService(TelecomManager::class.java).defaultDialerPackage) +
                config.lockTask.allowedPackages
            val versions = versionNames.distinct().mapNotNull { name ->
                runCatching { name to pm.getPackageInfo(name, PackageManager.PackageInfoFlags.of(0)).longVersionCode }.getOrNull()
            }.toMap()
            val packet = Heartbeat(deviceId(), now, batteryPercent = battery.percent, isCharging = battery.charging,
                ringerMode = ringer, dndFilter = dnd, lockTaskState = task, isDefaultHome = home?.packageName == packageName,
                isDeviceOwner = PolicyManager(this).isOwner,
                nlsConnected = notifications.isNotificationListenerAccessGranted(
                    ComponentName(this, ElderNotificationListenerService::class.java)) && NlsState.isConnected(this),
                callScreeningHeld = roles.isRoleHeld(RoleManager.ROLE_CALL_SCREENING), networkType = network,
                configVersion = config.version, appVersions = versions, events = pending.map { it.second },
                supportUntilEpochMs = if (supporting) support.until else 0, wirelessDebugging = wireless,
                wifiIp = wifiIp, adbPort = adbPort)
            post(endpoint, config.telemetry.authToken, heartbeatJson.encodeToString(packet))
            pending.lastOrNull()?.let { queue.acknowledge(it.first) }
            prefs.edit().putLong("lastHeartbeat", now).putString("supportState", supportState).apply()
        } finally {
            queue.close()
        }
    }

    private fun deviceId(): String {
        val salt = prefs.getString("salt", null) ?: Base64.getEncoder().encodeToString(
            ByteArray(32).also { SecureRandom().nextBytes(it) }
        ).also { prefs.edit().putString("salt", it).commit() }
        val id = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        return MessageDigest.getInstance("SHA-256").digest((id + salt).toByteArray()).hex()
    }

    private fun post(url: String, token: String, body: String) {
        val request = connection(url)
        try {
            request.requestMethod = "POST"
            request.doOutput = true
            request.setRequestProperty("Content-Type", "application/json")
            if (token.isNotEmpty()) request.setRequestProperty("Authorization", "Bearer $token")
            request.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            check(request.responseCode in 200..299)
        } finally {
            request.disconnect()
        }
    }

    companion object {
        private const val CHANNEL_ID = "elder_sync"
        private const val SUPPORT_POLL_MS = 10_000L
        private const val INTERACTIVE_POLL_MS = 60_000L

        /**
         * Single entry point to the sync path, which always runs in :svc. Starting a foreground service
         * from the background is allowed because Device Owner apps are exempt from FGS start restrictions.
         */
        fun start(context: Context, manual: Boolean = false) {
            if (!PolicyManager(context).isOwner) return
            val intent = Intent(context, SyncAndTelemetryService::class.java).putExtra("manual", manual)
            runCatching { context.startForegroundService(intent) }
                .onFailure { Log.w("ElderSync", "Foreground start unavailable") }
        }
    }
}

/**
 * Wakes :svc through Doze. The service loop itself is only a coroutine timer, which stops while the
 * device sleeps; JobScheduler (via WorkManager) runs this in Doze maintenance windows with network.
 * The worker does no sync work itself (it runs in the main process): it only sends a manual request to
 * [SyncAndTelemetryService], keeping one sync path in :svc.
 */
class SyncWakeWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        if (!PolicyManager(applicationContext).isOwner) return Result.success()
        SyncAndTelemetryService.start(applicationContext, manual = true)
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "elder-sync-wake"

        fun request(): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<SyncWakeWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()

        /** Idempotent (KEEP); requires an unlocked user because WorkManager stores jobs in CE storage. */
        fun schedule(context: Context) {
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request())
            }.onFailure { Log.w("ElderSync", "Periodic wake-up could not be scheduled") }
        }
    }
}

class PolicyRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val policy = PolicyManager(context)
        if (!policy.isOwner) return
        policy.apply()
        if (intent.action == EXPIRE && !policy.maintenance) launchHome(context)
    }

    companion object {
        const val EXPIRE = "io.github.oviron.eldershell.POLICY_DEADLINE"
    }
}
