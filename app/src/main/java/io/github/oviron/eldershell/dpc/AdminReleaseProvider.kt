package io.github.oviron.eldershell.dpc

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import androidx.core.os.bundleOf

class AdminReleaseProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (Binder.getCallingUid() != SHELL_UID) throw SecurityException("ADB shell required")
        require(method == "release") { "Unsupported method" }
        val identity = Binder.clearCallingIdentity()
        return try {
            bundleOf("released" to PolicyManager(requireNotNull(context)).release())
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val SHELL_UID = 2000 // android.os.Process.SHELL_UID is not in the public SDK.
    }
}
