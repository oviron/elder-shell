package io.github.oviron.eldershell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal enum class NetworkKind { WIFI, CELLULAR, NONE }

/** Everything HOME shows besides the config; sampled once a second by HomeActivity. */
internal data class HomeStatus(
    val now: Long,
    val battery: Int,
    val charging: Boolean,
    val network: NetworkKind,
    val muted: Boolean,
    val fallback: Boolean,
    val waitEndsAt: Long?
)

private val russian = Locale.forLanguageTag("ru")
private val darkText = Color(0xFF111827)
private val tileBackground = Color(0xF7FFFFFF)
private val tileAccepted = Color(0xFFBBF7D0)
/** Dead zone between tiles and from the screen edges (UX spec §1: ≥ 12 dp). */
private val gap = 12.dp
/** Icon 48 dp + label + padding: below this a tile stops being readable. */
private val MIN_TILE_HEIGHT = 100.dp

/** Grid entry: an app/built-in tile or the "Ещё" tile that opens the second level. */
internal sealed interface GridEntry {
    data class App(val tile: Tile) : GridEntry
    data class Folder(val tiles: List<Tile>) : GridEntry
}

/**
 * HOME: big light tiles on a warm wallpaper. From the user's iPhone only the order is kept (favourite
 * people on top, then the apps she knows by their icons); sizes follow UX spec §1: 2 columns, at most
 * 4 rows, icons ≥ 56 dp, labels ≥ 20 sp, everything else behind "Ещё" instead of a second swipe page.
 */
@Composable
internal fun HomeScreen(
    config: ElderConfig,
    status: HomeStatus,
    clockModifier: Modifier,
    onTile: (Tile) -> Unit,
    onContact: (Contact) -> Unit,
    onFolder: () -> Unit
) {
    Box(Modifier.fillMaxSize().background(elderWallpaper)) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = gap, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(gap)) {
            Header(status, clockModifier)
            Banners(status)
            if (config.contacts.isNotEmpty()) ContactsRow(config.contacts, config.ui, onContact)
            val entries = if (status.fallback) {
                // Safe fallback after repeated crashes: only ways to call, no network-dependent apps.
                config.allTiles.filter { it.type == TileType.DIALER || it.type == TileType.EMERGENCY_DIAL }
                    .distinctBy { it.type }.map(GridEntry::App)
            } else {
                config.apps.map(GridEntry::App) +
                    listOfNotNull(config.moreApps.takeIf { it.isNotEmpty() }?.let(GridEntry::Folder))
            }
            TileGrid(entries, config.ui, Modifier.weight(1f).fillMaxWidth(), onTile, onFolder)
        }
    }
}

@Composable
private fun Header(status: HomeStatus, clockModifier: Modifier) {
    val time = Instant.ofEpochMilli(status.now).atZone(ZoneId.systemDefault())
    Row(clockModifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(time.format(DateTimeFormatter.ofPattern("HH:mm")), color = Color.White, fontSize = fixedSp(44f),
            lineHeight = fixedSp(48f), fontWeight = FontWeight.Bold, maxLines = 1)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text(time.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", russian)).replaceFirstChar { it.titlecase(russian) },
                color = Color.White, fontSize = fixedSp(18f), lineHeight = fixedSp(22f), fontWeight = FontWeight.Bold,
                maxLines = 1, textAlign = TextAlign.End)
            val low = status.battery in 0..19 && !status.charging
            val network = when (status.network) {
                NetworkKind.WIFI -> "Wi-Fi"
                NetworkKind.CELLULAR -> "Сеть"
                NetworkKind.NONE -> "Нет сети"
            }
            val battery = if (status.battery in 0..100) "${status.battery} %" else "—"
            Text("$battery · ${if (status.charging) "заряжается" else network}",
                color = if (low || status.network == NetworkKind.NONE) Color(0xFFFDE047) else Color.White,
                fontSize = fixedSp(18f), lineHeight = fixedSp(22f), fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

@Composable
private fun Banners(status: HomeStatus) {
    @Composable
    fun banner(text: String, color: Color) = Text(text,
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(color).padding(horizontal = 14.dp, vertical = 10.dp),
        color = Color.White, fontSize = fixedSp(20f), lineHeight = fixedSp(24f), fontWeight = FontWeight.Bold)
    if (status.muted) banner("ЗВУК ВЫКЛЮЧЕН — сдвиньте переключатель", elderRed)
    if (status.battery in 0..14 && !status.charging) banner("Мало заряда — поставьте на зарядку", Color(0xFF92400E))
    status.waitEndsAt?.let {
        val minutes = ((it - status.now + 59_999) / 60_000).coerceAtLeast(1)
        banner("Жду звонка: ещё $minutes мин", Color(0xFF9A3412))
    }
    if (status.fallback) banner("Безопасный режим: только звонки", Color(0xFF374151))
}

/**
 * Note from the family (remote MESSAGE command): a screen of its own, like the call confirmation, so it is
 * never squeezed by the tiles; stays until she taps ПОНЯТНО (reported as MESSAGE_READ).
 */
@Composable
internal fun MessageScreen(message: FamilyMessage, settings: UiSettings, onRead: () -> Unit) {
    // Light background: dark status bar icons while the note is shown (HOME itself uses light icons).
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(view) {
        val window = (view.context as? android.app.Activity)?.window
        val bars = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, view) }
        bars?.isAppearanceLightStatusBars = true
        onDispose { bars?.isAppearanceLightStatusBars = false }
    }
    Box(Modifier.fillMaxSize().background(Color(0xFFFEF3C7))) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(if (message.from.isBlank()) "Сообщение" else "Сообщение от: ${message.from}", color = Color(0xFF78350F),
                fontSize = fixedSp(24f), lineHeight = fixedSp(29f), fontWeight = FontWeight.Bold)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
                Text(message.text, color = darkText, fontSize = fixedSp(34f), lineHeight = fixedSp(42f), fontWeight = FontWeight.Bold)
            }
            GuardedButton("ПОНЯТНО", Modifier.fillMaxWidth().height(110.dp), elderGreen, settings) { onRead() }
        }
    }
}

/** Favourite people as one row of big photo tiles (up to 4; 3 is the comfortable size). */
@Composable
private fun ContactsRow(contacts: List<Contact>, settings: UiSettings, onContact: (Contact) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
        contacts.forEach { contact ->
            GuardedBox(Modifier.weight(1f), settings, "Позвонить: ${contact.name}", RoundedCornerShape(24.dp),
                onClick = { onContact(contact) }) { flash ->
                BoxWithConstraints(Modifier.fillMaxWidth().background(if (flash) tileAccepted else tileBackground)
                    .padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                    val avatar = min(maxWidth * 0.8f, 96.dp)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Avatar(contact, avatar)
                        Spacer(Modifier.height(6.dp))
                        FitLabel(contact.name, 22f, darkText, Modifier.padding(horizontal = 4.dp), minSp = 16f)
                    }
                }
            }
        }
    }
}

@Composable
internal fun TileGrid(
    entries: List<GridEntry>,
    settings: UiSettings,
    modifier: Modifier,
    onTile: (Tile) -> Unit,
    onFolder: () -> Unit
) {
    if (entries.isEmpty()) { Spacer(modifier); return }
    val columns = settings.columns
    val rows = entries.chunked(columns)
    BoxWithConstraints(modifier) {
        // Rows share the free height (never taller than 150 dp), so a short list still gets big tiles. They are
        // never squeezed below a usable tile either: with several banners at once the grid scrolls instead.
        val slots = maxOf(rows.size, MAX_GRID_ROWS)
        val rowHeight = min((maxHeight - gap * (slots - 1)) / slots, 150.dp).coerceAtLeast(MIN_TILE_HEIGHT)
        val icon = (rowHeight - 50.dp).coerceIn(48.dp, 76.dp)
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(gap)) {
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth().height(rowHeight), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    row.forEach { entry ->
                        val label = when (entry) {
                            is GridEntry.App -> entry.tile.label
                            is GridEntry.Folder -> "Ещё"
                        }
                        GuardedBox(Modifier.weight(1f).fillMaxHeight(), settings, label, RoundedCornerShape(24.dp),
                            onClick = {
                                when (entry) {
                                    is GridEntry.App -> onTile(entry.tile)
                                    is GridEntry.Folder -> onFolder()
                                }
                            }) { flash ->
                            Column(Modifier.fillMaxSize().background(if (flash) tileAccepted else tileBackground)
                                .padding(6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                when (entry) {
                                    is GridEntry.App -> TileIcon(entry.tile, icon)
                                    is GridEntry.Folder -> FolderIcon(entry.tiles, icon)
                                }
                                Spacer(Modifier.height(6.dp))
                                FitLabel(label, 22f, darkText, minSp = 16f)
                            }
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** Second level behind "Ещё": the same big tiles, with a big НАЗАД instead of a swipe back. */
@Composable
internal fun FolderScreen(tiles: List<Tile>, settings: UiSettings, onBack: () -> Unit, onTile: (Tile) -> Unit) {
    Box(Modifier.fillMaxSize().background(elderWallpaper)) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = gap, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(gap)) {
            GuardedButton("НАЗАД", Modifier.fillMaxWidth().height(80.dp), Color(0xE6111827), settings,
                leading = { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(36.dp), tint = Color.White) }) { onBack() }
            TileGrid(tiles.map(GridEntry::App), settings, Modifier.weight(1f).fillMaxWidth(), onTile) {}
        }
    }
}

/**
 * Call confirmation. The person's tile is near the top of HOME, so ПОЗВОНИТЬ sits at the bottom and
 * ОТМЕНА at the top: an accidental second tap on the same spot lands on the photo, not on a call
 * (UX spec §3). Closes itself after config.ui.confirmTimeoutSeconds.
 */
@Composable
internal fun ContactScreen(contact: Contact, settings: UiSettings, onCancel: () -> Unit, onCall: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0xFF121722))) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            GuardedButton("ОТМЕНА", Modifier.fillMaxWidth().height(84.dp), Color(0xFF374151), settings) { onCancel() }
            Spacer(Modifier.weight(1f))
            Avatar(contact, 170.dp)
            Text(contact.name, color = Color.White, fontSize = fixedSp(40f), lineHeight = fixedSp(46f),
                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
            Spacer(Modifier.weight(1f))
            GuardedButton("ПОЗВОНИТЬ", Modifier.fillMaxWidth().height(120.dp), elderGreen, settings,
                leading = { Icon(Icons.Filled.Call, null, Modifier.size(44.dp), tint = Color.White) }) { onCall() }
        }
    }
}

/** Real app icon when the target is installed; built-in glyph; otherwise a letter on the tile colour. */
@Composable
internal fun TileIcon(tile: Tile, size: Dp) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    val bitmap by produceState<Bitmap?>(null, tile, px) {
        value = if (tile.type in builtInGlyphs) null else withContext(Dispatchers.IO) { appIcon(context, tile, px) }
    }
    IconSquare(size, bitmap, tile, tile.label, parseColor(tile.colorHex))
}

private fun appIcon(context: Context, tile: Tile, px: Int): Bitmap? = runCatching {
    val pkg = tilePackage(context, tile) ?: return null
    val pm = context.packageManager
    if (pm.getLaunchIntentForPackage(pkg) == null) return null
    iconBitmap(pm.getApplicationIcon(pkg), px)
}.getOrNull()

/** "Ещё": the first four inner icons, like a folder on the user's iPhone. */
@Composable
private fun FolderIcon(tiles: List<Tile>, size: Dp) {
    Box(Modifier.size(size).clip(iconShape(size)).background(Color(0xFFD9D4E6)).padding(size * 0.08f)) {
        val mini = size * 0.38f
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceEvenly) {
            tiles.take(4).chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    pair.forEach { TileIcon(it, mini) }
                    if (pair.size == 1) Spacer(Modifier.width(mini))
                }
            }
        }
    }
}

/** Contact photo synced by :svc into device-protected storage by its SHA-256; retried while missing. */
@Composable
internal fun contactPhoto(contact: Contact): Bitmap? {
    val context = LocalContext.current
    val photo by produceState<Bitmap?>(null, contact.photoSha256) {
        value = null
        if (!digestPattern.matches(contact.photoSha256)) return@produceState
        while (value == null) {
            value = withContext(Dispatchers.IO) {
                val dir = context.createDeviceProtectedStorageContext().filesDir.resolve("photos")
                val file = dir.resolve(contact.photoSha256.lowercase())
                if (!file.isFile) return@withContext null
                runCatching {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                        // Keep the aspect ratio: the round avatar crops the centre.
                        decoder.setTargetSampleSize(maxOf(1, minOf(info.size.width, info.size.height) / 320))
                    }
                }.getOrNull()
            }
            if (value == null) delay(5000)
        }
    }
    return photo
}
