package io.github.oviron.eldershell

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.oviron.eldershell.dpc.PolicyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeActivity : GuardedActivity() {
    private val policy by lazy { PolicyManager(this) }
    private var initialSyncDone = false
    private var lastPolicyApply: Long? = null
    private val stabilityHandler = Handler(Looper.getMainLooper())
    private val markStable = Runnable { runCatching { CrashGuard(this).markStable() } }
    /** Bumped when HOME is brought to front again (Home key): closes the folder and contact screens. */
    private var homeRequests by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Wallpaper under transparent bars with light icons, like a phone home screen.
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setContent { ElderSurface { Home() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        homeRequests++
        leaveLockTaskForMaintenance()
    }

    /** Remote MAINTENANCE (MaintenanceReceiver) or the admin menu: Lock Task can only be left by its activity. */
    private fun leaveLockTaskForMaintenance() {
        if (!policy.isOwner || !policy.maintenance) return
        if (getSystemService(ActivityManager::class.java).lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) return
        runCatching { stopLockTask() }
    }

    override fun onPause() {
        stabilityHandler.removeCallbacks(markStable)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        getSystemService(android.app.KeyguardManager::class.java)
            ?.takeIf { it.isKeyguardLocked }
            ?.requestDismissKeyguard(this, null)
        stabilityHandler.removeCallbacks(markStable)
        stabilityHandler.postDelayed(markStable, CrashGuard.STABLE_UPTIME_MS)
        leaveLockTaskForMaintenance()
        refreshPolicy()
        if (!initialSyncDone) {
            val users = getSystemService(android.os.UserManager::class.java)
            if (users.isUserUnlocked) {
                initialSyncDone = true
                SyncAndTelemetryService.start(this)
                SyncWakeWorker.schedule(this)
            }
        }
    }

    private fun refreshPolicy() {
        if (!policy.isOwner || policy.maintenance) return
        val tasks = getSystemService(ActivityManager::class.java)
        if (tasks.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) return
        // Re-applying every policy is dozens of binder calls; while Lock Task cannot be entered this
        // runs from the 1 s loop, so apply() is throttled and only startLockTask() is retried.
        val now = SystemClock.elapsedRealtime()
        if (lastPolicyApply?.let { now - it < POLICY_RETRY_MS } != true) {
            lastPolicyApply = now
            policy.apply()
        }
        val dpm = getSystemService(android.app.admin.DevicePolicyManager::class.java)
        if (dpm.isLockTaskPermitted(packageName)) {
            try {
                startLockTask()
            } catch (error: RuntimeException) {
                // e.g. IllegalArgumentException "Invalid task, not in foreground" during transitions.
                android.util.Log.w("ElderHome", "startLockTask rejected: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun status(config: ElderConfig, now: Long, fallback: Boolean, window: WaitCallWindow): HomeStatus {
        val batteryManager = getSystemService(BatteryManager::class.java)
        val audio = getSystemService(AudioManager::class.java)
        val notifications = getSystemService(NotificationManager::class.java)
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
        return HomeStatus(
            now = now,
            battery = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            charging = batteryManager.isCharging,
            network = when {
                capabilities == null -> NetworkKind.NONE
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
                else -> NetworkKind.CELLULAR
            },
            muted = audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
                notifications.currentInterruptionFilter in setOf(
                    NotificationManager.INTERRUPTION_FILTER_ALARMS,
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                    NotificationManager.INTERRUPTION_FILTER_NONE
                ),
            fallback = fallback,
            waitEndsAt = window.endsAt(config.antiFraud, now)
        )
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun Home() {
        val store = remember { ConfigStore(this) }
        var config by remember { mutableStateOf(store.current()) }
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        var fallback by remember { mutableStateOf(CrashGuard(this).fallback) }
        var pendingContact by remember { mutableStateOf<Contact?>(null) }
        var folderOpen by remember { mutableStateOf(false) }
        var showPin by remember { mutableStateOf(false) }
        var showAdmin by remember { mutableStateOf(false) }
        var feedback by remember { mutableStateOf<String?>(null) }
        var message by remember { mutableStateOf(FamilyMessages.current(this)) }
        val pinGate = remember { AdminPinGate.forDevice(this) }
        val window = remember { WaitCallWindow(this) }
        val scope = rememberCoroutineScope()
        val launcher = remember { TileActionLauncher(this) }
        LaunchedEffect(feedback) { if (feedback != null) { delay(FEEDBACK_VISIBLE_MS); feedback = null } }
        LaunchedEffect(homeRequests) {
            folderOpen = false
            pendingContact = null
            message = withContext(Dispatchers.IO) { FamilyMessages.current(this@HomeActivity) }
        }
        /** Shows "Открываем…/Звоним…" first: provisioning sets animation scales to 0, the switch is instant. */
        fun withFeedback(text: String?, action: suspend () -> Unit) {
            feedback = text
            scope.launch {
                if (text != null) delay(FEEDBACK_RENDER_MS)
                action()
            }
        }
        val runTile: (Tile) -> Unit = { tile ->
            folderOpen = false
            withFeedback(actionFeedbackText(tile.type)) { launcher.open(tile, config) }
        }
        val handler = remember { Handler(Looper.getMainLooper()) }
        val requestPin = remember { Runnable { showPin = true } }
        DisposableEffect(Unit) { onDispose { handler.removeCallbacks(requestPin) } }
        LaunchedEffect(Unit) {
            while (true) {
                delay(1000)
                now = System.currentTimeMillis()
                if (policy.isOwner && !policy.maintenance && hasWindowFocus()) refreshPolicy()
                if (now / 1000 % 5 == 0L) {
                    config = withContext(Dispatchers.IO) { store.current() }
                    message = withContext(Dispatchers.IO) { FamilyMessages.current(this@HomeActivity) }
                    fallback = CrashGuard(this@HomeActivity).fallback
                }
            }
        }
        val clockGesture = Modifier.pointerInteropFilter { event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> handler.postDelayed(requestPin, 3000)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN ->
                    handler.removeCallbacks(requestPin)
            }
            true
        }
        Box(Modifier.fillMaxSize()) {
            val contact = pendingContact
            val note = message
            when {
                note != null -> MessageScreen(note, config.ui) {
                    FamilyMessages.dismiss(this@HomeActivity)
                    message = null
                    scope.launch(Dispatchers.IO) { TelemetryQueue(this@HomeActivity).add("MESSAGE_READ") }
                }
                contact != null -> {
                    LaunchedEffect(contact) { delay(config.ui.confirmTimeoutSeconds * 1000L); pendingContact = null }
                    BackHandler { pendingContact = null }
                    ContactScreen(contact, config.ui, onCancel = { pendingContact = null }) {
                        pendingContact = null
                        withFeedback("Звоним…") { launcher.call(contact) }
                    }
                }
                folderOpen -> {
                    BackHandler { folderOpen = false }
                    FolderScreen(config.moreApps, config.ui, onBack = { folderOpen = false }, onTile = runTile)
                }
                else -> HomeScreen(config, status(config, now, fallback, window), clockGesture, runTile,
                    onContact = { pendingContact = it }, onFolder = { folderOpen = true })
            }
            feedback?.let { text ->
                Text(text, Modifier.align(Alignment.Center).fillMaxWidth().padding(24.dp)
                    .clip(RoundedCornerShape(16.dp)).background(Color(0xF0101010)).padding(24.dp),
                    color = Color.White, fontSize = fixedSp(30f), lineHeight = fixedSp(36f),
                    fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            }
        }

        if (showPin && policy.isOwner) {
            var pin by remember { mutableStateOf("") }
            var invalid by remember { mutableStateOf(false) }
            var checking by remember { mutableStateOf(false) }
            val pinScope = rememberCoroutineScope()
            // Re-read every recomposition (Home recomposes each second via `now`): the countdown is live and
            // the lockout persists across dialog dismissal and process restarts.
            val lockedMs = pinGate.remainingLockMs(now)
            val adminHash = effectiveAdminPinHash(config)
            AlertDialog(onDismissRequest = { showPin = false }, title = { Text("Администратор") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        OutlinedTextField(pin, { pin = it.filter(Char::isDigit).take(16) },
                            label = { Text("PIN") }, isError = invalid, enabled = lockedMs == 0L,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                        when {
                            lockedMs > 0 -> Text("Слишком много попыток. Подождите ${(lockedMs + 999) / 1000} с",
                                color = Color(0xFFFF8989))
                            adminHash.isBlank() -> Text("PIN администратора не задан в конфигурации")
                            invalid -> Text("Неверный PIN", color = Color(0xFFFF8989))
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = !checking && lockedMs == 0L && pin.length >= 4, onClick = {
                        checking = true
                        val candidate = pin.toCharArray()
                        pin = ""
                        pinScope.launch {
                            val result = withContext(Dispatchers.Default) { pinGate.attempt(candidate, adminHash) }
                            delay(1000)
                            checking = false
                            when (result) {
                                PinAttempt.Accepted -> if (showPin) {
                                    invalid = false
                                    showPin = false
                                    showAdmin = true
                                }
                                is PinAttempt.Rejected, is PinAttempt.Locked -> invalid = true
                            }
                        }
                    }) { Text("Войти") }
                },
                dismissButton = { TextButton(onClick = { showPin = false }) { Text("Отмена") } })
        }
        if (showAdmin) {
            var confirmRelease by remember { mutableStateOf(false) }
            AlertDialog(onDismissRequest = { showAdmin = false }, title = { Text("Администрирование") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        TextButton(onClick = {
                            if (policy.isOwner) {
                                policy.allowMaintenance()
                                stopLockTask()
                                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                            }
                            showAdmin = false
                        }) { Text("Настройки Wi-Fi на 10 минут") }
                        TextButton(onClick = {
                            SyncAndTelemetryService.start(this@HomeActivity, manual = true)
                            showAdmin = false
                        }) { Text("Синхронизировать конфигурацию") }
                        TextButton(onClick = { confirmRelease = true }) { Text("Снять Device Owner") }
                    }
                }, confirmButton = { TextButton(onClick = { showAdmin = false }) { Text("Закрыть") } })
            if (confirmRelease) AlertDialog(onDismissRequest = { confirmRelease = false },
                title = { Text("Снять управление устройством?") },
                confirmButton = { TextButton(onClick = {
                    stopLockTask()
                    val released = policy.release()
                    Toast.makeText(this@HomeActivity, if (released) "Управление снято" else "Откат не выполнен",
                        Toast.LENGTH_LONG).show()
                    showAdmin = false
                }) { Text("Снять управление") } },
                dismissButton = { TextButton(onClick = { confirmRelease = false }) { Text("Отмена") } })
        }
    }

    private companion object {
        const val POLICY_RETRY_MS = 30_000L
        const val FEEDBACK_RENDER_MS = 150L
        const val FEEDBACK_VISIBLE_MS = 2_500L
    }
}

class IncomingCallOverlayActivity : GuardedActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setContent {
            ElderSurface {
                val calls by CallCards.calls.collectAsState()
                val otp by CallCards.otp.collectAsState()
                val current = calls.lastOrNull()
                LaunchedEffect(current, otp) {
                    if (current == null && otp == 0L) finish()
                    if (otp != 0L) { delay(15_000); CallCards.otp.value = 0L }
                }
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (otp != 0L) Text("НИКОМУ НЕ ГОВОРИТЕ КОД", Modifier.fillMaxWidth().background(elderRed).padding(16.dp),
                        fontSize = fixedSp(30f), lineHeight = fixedSp(36f), fontWeight = FontWeight.Bold)
                    if (current != null) {
                        val context = LocalContext.current
                        val avatar = remember(current.icon) {
                            runCatching {
                                current.icon?.loadDrawable(context)?.let { drawable ->
                                    val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                                    drawable.setBounds(0, 0, 96, 96)
                                    drawable.draw(android.graphics.Canvas(bitmap))
                                    BitmapPainter(bitmap.asImageBitmap())
                                }
                            }.getOrNull()
                        }
                        if (avatar != null) Image(avatar, null, Modifier.size(96.dp).clip(RoundedCornerShape(16.dp)))
                        Text(current.name, fontSize = fixedSp(34f), lineHeight = fixedSp(40f), textAlign = TextAlign.Center,
                            maxLines = 3)
                        if (current.warning) Text("НЕЗНАКОМЫЙ НОМЕР. Не называйте коды", color = Color(0xFFFF8888),
                            fontSize = fixedSp(25f), lineHeight = fixedSp(30f))
                        Spacer(Modifier.weight(1f))
                        GuardedButton("ОТВЕТИТЬ", Modifier.fillMaxWidth().height(100.dp), elderGreen) { act(current, current.answer) }
                        GuardedButton("СБРОСИТЬ", Modifier.fillMaxWidth().height(100.dp), elderRed) { act(current, current.decline) }
                    } else {
                        GuardedButton("ПОНЯТНО", Modifier.fillMaxWidth().height(88.dp)) {
                            CallCards.otp.value = 0L
                        }
                    }
                }
            }
        }
    }

    private fun act(card: CallCard, action: android.app.PendingIntent) {
        if (CallCards.calls.value.none { it.key == card.key }) return
        if (sendCallAction(this, action)) {
            CallCards.calls.value = CallCards.calls.value.filterNot { it.key == card.key }
        } else Toast.makeText(this, "Звонок уже недоступен", Toast.LENGTH_SHORT).show()
    }
}

class ReadOnlyPhotosActivity : GuardedActivity() {
    private var permissionVersion by mutableIntStateOf(0)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionVersion++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setContent {
            ElderSurface {
                val photos by produceState(emptyList<Uri>(), permissionVersion) {
                    value = withContext(Dispatchers.IO) { photos() }
                }
                var index by rememberSaveable { mutableIntStateOf(0) }
                val current = photos.getOrNull(index.coerceAtMost(photos.lastIndex))
                val bitmap by produceState<Bitmap?>(null, current) {
                    value = withContext(Dispatchers.IO) {
                        current?.let {
                            runCatching {
                                ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, it)) { decoder, info, _ ->
                                    decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 1600))
                                }
                            }.getOrNull()
                        }
                    }
                }
                Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    GuardedButton("ДОМОЙ", Modifier.fillMaxWidth().height(72.dp)) { finish() }
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        val photo = bitmap
                        if (photo != null) Image(photo.asImageBitmap(), "Фотография", Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit)
                        else if (canRead()) Text(if (photos.isEmpty()) "Фотографий нет" else "Фото недоступно",
                            fontSize = fixedSp(24f))
                        else GuardedButton("ОТКРЫТЬ ФОТО", Modifier.fillMaxWidth().height(80.dp)) {
                            permission.launch(arrayOf(Manifest.permission.READ_MEDIA_IMAGES,
                                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
                        }
                    }
                    if (photos.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        GuardedButton("НАЗАД", Modifier.weight(1f).height(90.dp)) { index = (index - 1).coerceAtLeast(0) }
                        GuardedButton("ВПЕРЁД", Modifier.weight(1f).height(90.dp)) { index = (index + 1).coerceAtMost(photos.lastIndex) }
                    }
                }
            }
        }
    }

    private fun canRead(): Boolean =
        checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED

    private fun photos(): List<Uri> {
        if (!canRead()) return emptyList()
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return runCatching {
            contentResolver.query(collection, arrayOf(MediaStore.Images.Media._ID), null, null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"
            )?.use { cursor ->
                buildList { while (cursor.moveToNext()) add(ContentUris.withAppendedId(collection, cursor.getLong(0))) }
            }.orEmpty()
        }.getOrDefault(emptyList())
    }
}
