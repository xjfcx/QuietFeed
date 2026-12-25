package dev.quietfeed

import android.content.*
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

internal val endpoint: Uri get() = Uri.parse("content://dev.quietfeed.state/mode")
internal fun Context.modePrefs() = getSharedPreferences(FILE, Context.MODE_PRIVATE)

// Grant exactly one read URI. The provider is private, has no write API and returns one bit.
internal fun Context.syncGrant(): Boolean {
    val flag = Intent.FLAG_GRANT_READ_URI_PERMISSION
    return try {
        if (modePrefs().getString(KEY, OFF) == ROOT) {
            val uid = packageManager.getPackageUid(TARGET, 0)
            grantUriPermission(TARGET, endpoint, flag)
            checkUriPermission(endpoint, -1, uid, flag) == PackageManager.PERMISSION_GRANTED
        } else {
            revokeUriPermission(TARGET, endpoint, flag)
            true
        }
    } catch (_: Exception) { false }
}

class RestoreGrant : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)
            context.syncGrant()
    }
}

class StatusProvider : ContentProvider() {
    override fun onCreate() = true
    @Synchronized
    override fun query(uri: Uri, projection: Array<out String>?, queryArgs: Bundle?,
                       cancellationSignal: android.os.CancellationSignal?): Cursor? {
        val ctx = context ?: return null
        if (uri != endpoint || callingPackage != TARGET ||
            Binder.getCallingUid() != ctx.packageManager.getPackageUid(TARGET,0)) return null
        val prefs = ctx.modePrefs()
        val active = prefs.getString(KEY, OFF) == ROOT
        if (active) {
            val report = queryArgs?.getInt("stage",0) ?: 0
            val reset = queryArgs?.getBoolean("fresh",false) == true
            val last = prefs.getInt("stage",0)
            val next = progress(if (reset) 0 else last,report)
            val raw = queryArgs?.getInt("reason",0) ?: 0
            val reason = when {
                report == 3 && (raw in 1..4 || raw == 6) -> raw
                report == 4 && raw == 5 -> raw
                else -> 0
            }
            val now = System.currentTimeMillis()
            val stale = kotlin.math.abs(now - prefs.getLong("seen",0L)) > 8000L
            if (report in 1..4 && (stale || reset || next != last || prefs.getInt("recent",0) != report ||
                        prefs.getInt("reason",0) != reason)) {
                prefs.edit().putInt("stage",next).putInt("recent",report).putInt("reason",reason)
                    .putLong("seen",now).apply()
            }
        }
        return MatrixCursor(arrayOf("active"),1).apply { addRow(arrayOf<Any>(if(active) 1 else 0)) }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       args: Array<out String>?, order: String?) = query(uri,projection,null,null)
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
}