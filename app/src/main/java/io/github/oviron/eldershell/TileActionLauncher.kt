package io.github.oviron.eldershell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.widget.Toast
import io.github.oviron.eldershell.dpc.PolicyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class TileActionLauncher(private val activity: Activity) {
    suspend fun open(tile: Tile, config: ElderConfig) {
        val handled = runCatching {
            when (tile.type) {
                TileType.CALL_PHONE -> placeCall(tile.phone)
                TileType.EMERGENCY_DIAL -> {
                    activity.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", "112", null)))
                }
                TileType.LAUNCH_APP -> {
                    check(tile.packageName in PolicyManager(activity).allowedPackages(config))
                    val pm = activity.packageManager
                    val selected = if (tile.id == "dial" && tile.packageName == "com.google.android.dialer") {
                        activity.getSystemService(TelecomManager::class.java).defaultDialerPackage ?: tile.packageName
                    } else tile.packageName
                    activity.startActivity(requireNotNull(pm.getLaunchIntentForPackage(selected)))
                }
                TileType.BUILT_IN_PHOTOS -> activity.startActivity(Intent(activity, ReadOnlyPhotosActivity::class.java))
                TileType.WAIT_FOR_CALL_TOGGLE -> {
                    val ready = WaitCallWindow(activity).activate(config.antiFraud)
                    message(if (ready) "Ожидаем звонок" else "Окно уже открыто или лимит исчерпан")
                }
                else -> openMessenger(tile, config)
            }
        }
        if (handled.isFailure) message("Действие недоступно")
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

    private suspend fun openMessenger(tile: Tile, config: ElderConfig) {
        val telegram = tile.type == TileType.TELEGRAM_CALL || tile.type == TileType.TELEGRAM_CHAT
        val pkg = if (telegram) "org.telegram.messenger" else "com.whatsapp"
        check(pkg in PolicyManager(activity).allowedPackages(config))
        val isCall = tile.type == TileType.TELEGRAM_CALL || tile.type == TileType.WHATSAPP_CALL
        if ((isCall || tile.preferDirectCall) && numberPattern.matches(tile.phone)) {
            val direct = withContext(Dispatchers.IO) { findDirectCall(tile.phone, telegram) }
            if (direct != null && runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, direct).setPackage(pkg))
                }.isSuccess) return
        }
        val destination = when {
            !telegram -> Uri.parse("https://wa.me/${tile.phone.removePrefix("+")}")
            tile.telegramUsername.isNotEmpty() -> Uri.Builder().scheme("tg").authority("resolve")
                .appendQueryParameter("domain", tile.telegramUsername).build()
            else -> Uri.Builder().scheme("tg").authority("openmessage")
                .appendQueryParameter("user_id", tile.telegramUserId).build()
        }
        activity.startActivity(Intent(Intent.ACTION_VIEW, destination).setPackage(pkg))
        if (isCall || tile.preferDirectCall) message("Чат открыт. Нажмите кнопку звонка в чате")
    }

    private fun findDirectCall(phone: String, telegram: Boolean): Uri? {
        if (activity.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phone))
        val contact = activity.contentResolver.query(
            lookup, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null
        )?.use { if (it.moveToFirst()) it.getLong(0) else null } ?: return null
        val type = if (telegram) "vnd.org.telegram.messenger.android.call" else "vnd.com.whatsapp.voip.call"
        return activity.contentResolver.query(
            ContactsContract.Data.CONTENT_URI, arrayOf(ContactsContract.Data._ID), "${ContactsContract.Data.CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
            arrayOf(contact.toString(), type), null
        )?.use { if (it.moveToFirst()) ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, it.getLong(0)) else null }
    }

    private fun message(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
