package io.github.oviron.eldershell

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.oviron.eldershell.dpc.PolicyManager
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val green = Color(0xFF176137)
private val red = Color(0xFF991B1B)
private val panel = Color(0xFF202633)

/**
 * Text size that ignores the system font_scale (UX spec §1: HOME sizes are fixed and protected from
 * double scaling, the provisioning already raises font_scale to 1.2–1.25 for third-party apps).
 */
@Composable
private fun fixedSp(value: Float): TextUnit = (value / LocalDensity.current.fontScale).sp

/** Text shown right after an action is accepted (UX spec §2.5); null when the action reports itself. */
internal fun actionFeedbackText(type: TileType): String? = when (type) {
    TileType.CALL_PHONE -> "Звоним…"
    TileType.EMERGENCY_DIAL -> "Открываем экстренный вызов…"
    TileType.WAIT_FOR_CALL_TOGGLE -> null
    else -> "Открываем…"
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun GuardedButton(
    label: String,
    modifier: Modifier = Modifier,
    color: Color = panel,
    settings: UiSettings = UiSettings(),
    image: Bitmap? = null,
    onClick: () -> Unit
) {
    val cooldown = LocalClickCooldown.current
    val logic = remember(settings, cooldown) { TremorTouchLogic(settings, cooldown) }
    val action by rememberUpdatedState(onClick)
    val density = LocalDensity.current
    val view = LocalView.current
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    var flash by remember { mutableLongStateOf(-1L) }
    val feedback = {
        flash = SystemClock.uptimeMillis()
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        action()
    }
    LaunchedEffect(flash) { if (flash >= 0) { delay(180); flash = -1 } }
    val alternate = {
        if (logic.acceptAlternative(SystemClock.uptimeMillis())) feedback()
        true
    }
    val background = if (flash >= 0) Color(0xFF5C734B) else color
    Box(
        modifier.onSizeChanged { bounds = it }.clip(RoundedCornerShape(16.dp)).background(background)
            .semantics { role = Role.Button; onClick(action = alternate) }
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyUp && event.key in setOf(Key.Enter, Key.Spacebar, Key.DirectionCenter)) {
                    alternate()
                } else false
            }.focusable()
            .pointerInteropFilter { event ->
                val x = event.x / density.density
                val y = event.y / density.density
                val finger = event.pointerCount == 1 && event.touchMajor / density.density <= 48f
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> logic.down(event.eventTime, x, y, finger)
                    MotionEvent.ACTION_MOVE -> logic.move(x, y, finger)
                    MotionEvent.ACTION_UP -> {
                        val inside = event.x >= 0 && event.y >= 0 && event.x < bounds.width && event.y < bounds.height
                        if (logic.up(event.eventTime, x, y, finger, inside)) feedback()
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> logic.cancel()
                }
                true
            }.padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            if (image != null) {
                Image(image.asImageBitmap(), null, Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Crop)
            }
            Text(label, color = if (background.luminance() > 0.179f) Color.Black else Color.White,
                fontSize = fixedSp(21f), fontWeight = FontWeight.Bold,
                lineHeight = fixedSp(23f), textAlign = TextAlign.Center)
        }
    }
}

/** One debounce per screen; must be provided, there is intentionally no process-wide default. */
private val LocalClickCooldown = staticCompositionLocalOf<ClickCooldown> {
    error("ClickCooldown is provided by ElderSurface")
}

@Composable
private fun ElderSurface(content: @Composable () -> Unit) {
    val cooldown = remember { ClickCooldown() }
    CompositionLocalProvider(LocalClickCooldown provides cooldown) {
        MaterialTheme(colorScheme = darkColorScheme(background = Color(0xFF121722))) {
            Surface(modifier = Modifier.fillMaxSize()) { content() }
        }
    }
}

private data class PendingCall(val tile: Tile, val confirmAtTop: Boolean)

private val leadingCallVerb = Regex("""^\s*позвонить[\s:,.-]*""", RegexOption.IGNORE_CASE)

/** "Позвонить Сыну" -> "ПОЗВОНИТЬ СЫНУ", "Мама" -> "ПОЗВОНИТЬ МАМА" (UX spec §3: "ПОЗВОНИТЬ [ИМЯ]"). */
internal fun callButtonLabel(tileLabel: String): String {
    val name = tileLabel.replace(leadingCallVerb, "").trim()
    return if (name.isEmpty()) "ПОЗВОНИТЬ" else "ПОЗВОНИТЬ ${name.uppercase(Locale.forLanguageTag("ru"))}"
}

class HomeActivity : GuardedActivity() {
    private val policy by lazy { PolicyManager(this) }
    private var initialSyncDone = false
    private var lastPolicyApply: Long? = null
    private val stabilityHandler = Handler(Looper.getMainLooper())
    private val markStable = Runnable { runCatching { CrashGuard(this).markStable() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setContent { ElderSurface { Home() } }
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

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun Home() {
        val store = remember { ConfigStore(this) }
        var config by remember { mutableStateOf(store.current()) }
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        var fallback by remember { mutableStateOf(CrashGuard(this).fallback) }
        var pendingCall by remember { mutableStateOf<PendingCall?>(null) }
        var showPin by remember { mutableStateOf(false) }
        var showAdmin by remember { mutableStateOf(false) }
        var feedback by remember { mutableStateOf<String?>(null) }
        val pinGate = remember { AdminPinGate.forDevice(this) }
        val scope = rememberCoroutineScope()
        val launcher = remember { TileActionLauncher(this) }
        LaunchedEffect(feedback) { if (feedback != null) { delay(FEEDBACK_VISIBLE_MS); feedback = null } }
        val runTile: (Tile) -> Unit = { tile ->
            val text = actionFeedbackText(tile.type)
            feedback = text
            scope.launch {
                // Let the "Открываем…/Звоним…" banner render before the other app takes the screen
                // (provisioning sets animation scales to 0, so the switch is otherwise instant).
                if (text != null) delay(FEEDBACK_RENDER_MS)
                launcher.open(tile, config)
            }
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
                    fallback = CrashGuard(this@HomeActivity).fallback
                }
            }
        }
        val battery = getSystemService(BatteryManager::class.java)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val audio = getSystemService(AudioManager::class.java)
        val notifications = getSystemService(NotificationManager::class.java)
        val muted = audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
            notifications.currentInterruptionFilter in setOf(
                NotificationManager.INTERRUPTION_FILTER_ALARMS,
                NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                NotificationManager.INTERRUPTION_FILTER_NONE
            )
        val online = getSystemService(ConnectivityManager::class.java).activeNetwork != null
        pendingCall?.let { call ->
            val tile = call.tile
            LaunchedEffect(call) { delay(config.ui.confirmTimeoutSeconds * 1000L); pendingCall = null }
            BackHandler { pendingCall = null }
            Box(Modifier.fillMaxSize().padding(16.dp)) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(tile.label, fontSize = fixedSp(30f), lineHeight = fixedSp(36f),
                        fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    tilePhoto(tile)?.let { Image(it.asImageBitmap(), null, Modifier.height(144.dp)) }
                }
                val confirm = if (call.confirmAtTop) Alignment.TopCenter else Alignment.BottomCenter
                val cancel = if (call.confirmAtTop) Alignment.BottomCenter else Alignment.TopCenter
                GuardedButton("ОТМЕНА", Modifier.align(cancel).fillMaxWidth().height(96.dp)) { pendingCall = null }
                GuardedButton(callButtonLabel(tile.label), Modifier.align(confirm).fillMaxWidth().height(96.dp), green, config.ui) {
                    pendingCall = null
                    runTile(tile)
                }
            }
            return
        }
        Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val clock = remember(now / 1000) { ZonedDateTime.now() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val clockGesture = Modifier.pointerInteropFilter { event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> handler.postDelayed(requestPin, 3000)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN ->
                            handler.removeCallbacks(requestPin)
                    }
                    true
                }
                // weight(1f): a long weekday/month name wraps instead of pushing the battery off screen.
                Column(clockGesture.weight(1f)) {
                    Text(clock.format(DateTimeFormatter.ofPattern("HH:mm")), fontSize = fixedSp(34f),
                        lineHeight = fixedSp(40f), fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(clock.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.forLanguageTag("ru"))),
                        fontSize = fixedSp(16f), lineHeight = fixedSp(20f))
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(if (battery in 0..100) "$battery%" else "—", fontSize = fixedSp(26f), lineHeight = fixedSp(32f),
                        maxLines = 1,
                        color = if (battery in 0..9) Color(0xFFFF8989) else if (battery in 10..19) Color.Yellow else Color.White)
                    Text(if (online) "Сеть есть" else "Нет сети", fontSize = fixedSp(16f), maxLines = 1)
                }
            }
            if (muted) Text("ЗВУК ВЫКЛЮЧЕН — сдвиньте переключатель", Modifier.fillMaxWidth()
                .background(red).padding(10.dp), fontSize = fixedSp(18f), lineHeight = fixedSp(22f),
                fontWeight = FontWeight.Bold)
            if (fallback) Text("Безопасный режим", fontSize = fixedSp(18f))
            val tiles = if (fallback) config.tiles.filter {
                it.type == TileType.EMERGENCY_DIAL || it.type == TileType.CALL_PHONE || it.id == "dial"
            } else config.tiles
            val window = remember { WaitCallWindow(this@HomeActivity) }.active(config.antiFraud, now)
            val rows = tiles.chunked(config.ui.columns)
            rows.forEachIndexed { index, row ->
                Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { tile ->
                        key(tile.id) {
                            val label = if (window && tile.type == TileType.WAIT_FOR_CALL_TOGGLE) "Ожидаем звонок" else tile.label
                            GuardedButton(label, Modifier.weight(1f).fillMaxHeight(),
                                Color(android.graphics.Color.parseColor(tile.colorHex)), config.ui,
                                if (fallback) null else tilePhoto(tile)) {
                                if (tile.type in callTiles || tile.preferDirectCall) {
                                    pendingCall = PendingCall(tile, confirmAtTop = index * 2 >= rows.lastIndex)
                                } else runTile(tile)
                            }
                        }
                    }
                    repeat(config.ui.columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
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
        val callTiles = setOf(TileType.CALL_PHONE, TileType.WHATSAPP_CALL, TileType.TELEGRAM_CALL)
        const val POLICY_RETRY_MS = 30_000L
        const val FEEDBACK_RENDER_MS = 150L
        const val FEEDBACK_VISIBLE_MS = 2_500L
    }
}

@Composable
private fun tilePhoto(tile: Tile): Bitmap? {
    val context = LocalContext.current
    val photo by produceState<Bitmap?>(null, tile.photoSha256) {
        value = null
        if (!digestPattern.matches(tile.photoSha256)) return@produceState
        while (value == null) {
            value = withContext(Dispatchers.IO) {
                val dir = context.createDeviceProtectedStorageContext().filesDir.resolve("photos")
                val file = dir.resolve(tile.photoSha256.lowercase())
                if (!file.isFile) return@withContext null
                runCatching {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) {
                        decoder, _, _ -> decoder.setTargetSize(160, 160)
                    }
                }.getOrNull()
            }
            if (value == null) delay(5000)
        }
    }
    return photo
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
                    if (otp != 0L) Text("НИКОМУ НЕ ГОВОРИТЕ КОД", Modifier.fillMaxWidth().background(red).padding(16.dp),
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
                        GuardedButton("ОТВЕТИТЬ", Modifier.fillMaxWidth().height(100.dp), green) { act(current, current.answer) }
                        GuardedButton("СБРОСИТЬ", Modifier.fillMaxWidth().height(100.dp), red) { act(current, current.decline) }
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
