package io.github.oviron.eldershell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.widget.Toast
import io.github.oviron.eldershell.dpc.PolicyManager

/**
 * Package that a tile opens, or null for built-in screens. DIALER/CAMERA/CALCULATOR are resolved on the
 * device, so one config works on OxygenOS, Pixel and the emulator.
 */
internal fun tilePackage(context: Context, tile: Tile): String? = when (tile.type) {
    TileType.LAUNCH_APP -> tile.packageName
    TileType.DIALER -> dialerPackage(context)
    TileType.CAMERA -> cameraPackage(context)
    TileType.CALCULATOR -> context.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALCULATOR), 0
    ).firstOrNull()?.activityInfo?.packageName
    else -> null
}

internal fun dialerPackage(context: Context): String? =
    context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage

/** "android" means ResolverActivity (several cameras): that is never a usable or allowable package. */
internal fun cameraPackage(context: Context): String? =
    Intent(MediaStore.ACTION_IMAGE_CAPTURE).resolveActivity(context.packageManager)
        ?.packageName?.takeIf { it != "android" }

/** Text shown right after an action is accepted (UX spec §2.5); null when the action reports itself. */
internal fun actionFeedbackText(type: TileType): String? = when (type) {
    TileType.EMERGENCY_DIAL -> "Открываем экстренный вызов…"
    TileType.WAIT_FOR_CALL_TOGGLE -> null
    else -> "Открываем…"
}

internal class TileActionLauncher(private val activity: Activity) {
    fun open(tile: Tile, config: ElderConfig) {
        val handled = runCatching {
            when (tile.type) {
                TileType.EMERGENCY_DIAL ->
                    activity.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", "112", null)))
                TileType.BUILT_IN_PHOTOS -> activity.startActivity(Intent(activity, ReadOnlyPhotosActivity::class.java))
                TileType.BUILT_IN_MAGNIFIER -> activity.startActivity(Intent(activity, MagnifierActivity::class.java))
                TileType.WAIT_FOR_CALL_TOGGLE -> {
                    val ready = WaitCallWindow(activity).activate(config.antiFraud)
                    message(if (ready) "Ожидаем звонок" else "Окно уже открыто или лимит исчерпан")
                }
                TileType.LAUNCH_APP, TileType.DIALER, TileType.CAMERA, TileType.CALCULATOR -> {
                    val pkg = requireNotNull(tilePackage(activity, tile))
                    check(pkg in PolicyManager(activity).allowedPackages(config))
                    val launch = activity.packageManager.getLaunchIntentForPackage(pkg)
                    if (launch == null) {
                        message("Приложение ещё не установлено")
                        return@runCatching
                    }
                    activity.startActivity(launch)
                }
            }
        }
        if (handled.isFailure) message("Действие недоступно")
    }

    fun call(contact: Contact) {
        if (runCatching { placeCall(contact.phone) }.isFailure) message("Звонок недоступен")
    }

    /**
     * ACTION_CALL is handled by Telecom (com.android.server.telecom), not by the dialer package, so the
     * intent must not be pinned to defaultDialerPackage. Telecom then shows the default dialer's in-call UI.
     */
    @SuppressLint("MissingPermission") // CALL_PHONE is checked right before placeCall().
    private fun placeCall(phone: String) {
        val uri = Uri.fromParts("tel", phone, null)
        if (activity.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            val placed = runCatching {
                activity.getSystemService(TelecomManager::class.java).placeCall(uri, Bundle.EMPTY)
            }.isSuccess
            if (placed) return
        }
        activity.startActivity(Intent(Intent.ACTION_CALL, uri))
    }

    private fun message(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
