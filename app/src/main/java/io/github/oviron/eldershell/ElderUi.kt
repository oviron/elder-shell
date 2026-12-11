package io.github.oviron.eldershell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

internal val elderGreen = Color(0xFF176137)
internal val elderRed = Color(0xFF991B1B)
internal val elderPanel = Color(0xFF202633)

/**
 * Warm "sunset" wallpaper in the spirit of the user's current phone, darkened so that white labels keep
 * WCAG contrast above 4.5:1 everywhere on it.
 */
internal val elderWallpaper = Brush.verticalGradient(
    listOf(Color(0xFF7A1C1C), Color(0xFF8E2A12), Color(0xFF7B1E5F), Color(0xFF4A1D7A), Color(0xFF1E3A7A))
)

/**
 * Text size that ignores the system font_scale (UX spec §1: HOME sizes are fixed and protected from
 * double scaling, the provisioning already raises font_scale to 1.2–1.25 for third-party apps).
 */
@Composable
internal fun fixedSp(value: Float): TextUnit = (value / LocalDensity.current.fontScale).sp

/** One debounce per screen; must be provided, there is intentionally no process-wide default. */
internal val LocalClickCooldown = staticCompositionLocalOf<ClickCooldown> {
    error("ClickCooldown is provided by ElderSurface")
}

@Composable
internal fun ElderSurface(content: @Composable () -> Unit) {
    val cooldown = remember { ClickCooldown() }
    CompositionLocalProvider(LocalClickCooldown provides cooldown) {
        MaterialTheme(colorScheme = darkColorScheme(background = Color(0xFF121722))) {
            Surface(modifier = Modifier.fillMaxSize()) { content() }
        }
    }
}

/**
 * Any tappable area of the shell: fires only on ACTION_UP inside the area after the tremor filter and the
 * screen-wide cooldown (UX spec §2), with haptic + visual confirmation. [content] gets `true` while the
 * accepted-press flash is shown.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun GuardedBox(
    modifier: Modifier = Modifier,
    settings: UiSettings = UiSettings(),
    description: String? = null,
    shape: Shape = RoundedCornerShape(16.dp),
    onClick: () -> Unit,
    content: @Composable BoxScope.(flash: Boolean) -> Unit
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
    Box(
        modifier.onSizeChanged { bounds = it }.clip(shape)
            .semantics {
                role = Role.Button
                onClick(action = alternate)
                if (description != null) contentDescription = description
            }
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
            },
        contentAlignment = Alignment.Center
    ) { content(flash >= 0) }
}

/** Large text button (confirmation screens, call card, photo viewer). */
@Composable
internal fun GuardedButton(
    label: String,
    modifier: Modifier = Modifier,
    color: Color = elderPanel,
    settings: UiSettings = UiSettings(),
    leading: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    GuardedBox(modifier, settings, onClick = onClick) { flash ->
        val background = if (flash) Color(0xFF5C734B) else color
        Box(Modifier.fillMaxSize().background(background).padding(8.dp), contentAlignment = Alignment.Center) {
            androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
                if (leading != null) {
                    leading()
                    androidx.compose.foundation.layout.Spacer(Modifier.size(12.dp))
                }
                Text(label, color = if (background.luminance() > 0.179f) Color.Black else Color.White,
                    fontSize = fixedSp(22f), fontWeight = FontWeight.Bold,
                    lineHeight = fixedSp(25f), textAlign = TextAlign.Center)
            }
        }
    }
}

internal fun parseColor(hex: String, fallback: Color = Color(0xFF334155)): Color =
    runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(fallback)

/** Up to two initials: "Анна Петрова" -> "АП", "Сын" -> "С". */
internal fun initials(name: String): String =
    name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2)
        .joinToString("") { it.first().uppercase() }

/**
 * Renders an app icon full-bleed into a square bitmap, so it can be clipped to the same rounded square
 * as the built-in icons. Adaptive icon layers are 108 dp with a 72 dp visible area: they are drawn with
 * 1/6 of the size cropped on every side, the same viewport the system mask uses.
 */
internal fun iconBitmap(drawable: Drawable, sizePx: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    if (drawable is AdaptiveIconDrawable) {
        val inset = sizePx / 4
        listOfNotNull(drawable.background, drawable.foreground).forEach { layer ->
            layer.setBounds(-inset, -inset, sizePx + inset, sizePx + inset)
            layer.draw(canvas)
        }
    } else {
        canvas.drawColor(android.graphics.Color.WHITE)
        val pad = sizePx / 10
        drawable.setBounds(pad, pad, sizePx - pad, sizePx - pad)
        drawable.draw(canvas)
    }
    return bitmap
}

internal fun iconShape(size: Dp) = RoundedCornerShape(size * 0.23f)

/** Icon square: a real app icon, a built-in glyph, or a letter while the app is not installed. */
@Composable
internal fun IconSquare(size: Dp, bitmap: Bitmap?, tile: Tile?, letterSource: String, color: Color) {
    val shape = iconShape(size)
    Box(Modifier.size(size).clip(shape).background(color), contentAlignment = Alignment.Center) {
        when {
            bitmap != null -> Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            tile != null && tile.type == TileType.EMERGENCY_DIAL -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("SOS", color = Color.White, fontWeight = FontWeight.Black, maxLines = 1,
                    fontSize = fixedSp(size.value * 0.22f), lineHeight = fixedSp(size.value * 0.24f))
                Text("112", color = Color.White, fontWeight = FontWeight.Black, maxLines = 1,
                    fontSize = fixedSp(size.value * 0.3f), lineHeight = fixedSp(size.value * 0.32f))
            }
            tile != null && tile.type in builtInGlyphs -> BuiltInGlyph(tile.type, Modifier.fillMaxSize().padding(size * 0.18f))
            else -> Text(letterSource.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold,
                fontSize = fixedSp(size.value * 0.48f))
        }
    }
}

internal val builtInGlyphs = setOf(
    TileType.BUILT_IN_PHOTOS, TileType.BUILT_IN_MAGNIFIER, TileType.EMERGENCY_DIAL, TileType.WAIT_FOR_CALL_TOGGLE
)

/** Simple own glyphs for the built-in screens; drawn, not copied from any vendor icon set. */
@Composable
internal fun BuiltInGlyph(type: TileType, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val stroke = Stroke(width = w * 0.09f, cap = StrokeCap.Round)
        when (type) {
            TileType.BUILT_IN_PHOTOS -> {
                drawRoundRect(Color.White, Offset(0f, w * 0.12f), Size(w, w * 0.76f), CornerRadius(w * 0.12f))
                drawCircle(Color(0xFFF59E0B), w * 0.1f, Offset(w * 0.72f, w * 0.34f))
                val hills = Path().apply {
                    moveTo(w * 0.06f, w * 0.8f); lineTo(w * 0.36f, w * 0.42f); lineTo(w * 0.58f, w * 0.68f)
                    lineTo(w * 0.7f, w * 0.55f); lineTo(w * 0.94f, w * 0.8f); close()
                }
                drawPath(hills, Color(0xFF16A34A))
            }
            TileType.BUILT_IN_MAGNIFIER -> {
                drawCircle(Color.White, w * 0.3f, Offset(w * 0.42f, w * 0.42f), style = stroke)
                drawLine(Color.White, Offset(w * 0.64f, w * 0.64f), Offset(w * 0.92f, w * 0.92f), w * 0.13f, StrokeCap.Round)
                drawLine(Color.White, Offset(w * 0.28f, w * 0.42f), Offset(w * 0.56f, w * 0.42f), w * 0.07f, StrokeCap.Round)
                drawLine(Color.White, Offset(w * 0.42f, w * 0.28f), Offset(w * 0.42f, w * 0.56f), w * 0.07f, StrokeCap.Round)
            }
            TileType.WAIT_FOR_CALL_TOGGLE -> {
                drawCircle(Color.White, w * 0.42f, Offset(w / 2, w / 2), style = stroke)
                drawLine(Color.White, Offset(w / 2, w / 2), Offset(w / 2, w * 0.24f), w * 0.08f, StrokeCap.Round)
                drawLine(Color.White, Offset(w / 2, w / 2), Offset(w * 0.7f, w * 0.6f), w * 0.08f, StrokeCap.Round)
            }
            else -> Unit
        }
    }
}

/**
 * One-line label that shrinks (down to [minSp]) instead of being cut: "Калькулятор" must stay readable
 * in a dock cell. Ellipsis only below the minimum.
 */
@Composable
internal fun FitLabel(text: String, maxSp: Float, color: Color, modifier: Modifier = Modifier,
                      style: androidx.compose.ui.text.TextStyle = androidx.compose.ui.text.TextStyle.Default,
                      minSp: Float = 13f) {
    var size by remember(text, maxSp) { mutableFloatStateOf(maxSp) }
    Text(text, modifier, color = color, fontSize = fixedSp(size), lineHeight = fixedSp(size * 1.2f),
        fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, textAlign = TextAlign.Center, style = style,
        overflow = if (size <= minSp) androidx.compose.ui.text.style.TextOverflow.Ellipsis
            else androidx.compose.ui.text.style.TextOverflow.Clip,
        onTextLayout = { if (it.hasVisualOverflow && size > minSp) size = maxOf(minSp, size - 1f) })
}

/** Round avatar: the synced photo, or white initials on the contact colour (as on the user's iPhone). */
@Composable
internal fun Avatar(contact: Contact, size: Dp) {
    val photo = contactPhoto(contact)
    Box(Modifier.size(size).clip(CircleShape).background(parseColor(contact.colorHex)), contentAlignment = Alignment.Center) {
        if (photo != null) {
            Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text(initials(contact.name), color = Color.White, fontWeight = FontWeight.Bold,
                fontSize = fixedSp(size.value * 0.4f), maxLines = 1)
        }
    }
}
