package jp.rin.auratabpanel

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

// Asks, per site, before a page may use location, camera or microphone, and
// then obtains the matching OS permission. "Allow" is remembered across starts;
// "block" only until the app process ends, so a mistake is easy to undo.
class SitePermissions(private val activity: Activity) {
    private val prefs = activity.getSharedPreferences("site_permissions", Context.MODE_PRIVATE)
    private var osCallback: (() -> Unit)? = null

    fun askSite(origin: Uri, kinds: List<String>, onAnswer: (Boolean) -> Unit) {
        val site = key(origin)
        val keys = kinds.map { "$it|$site" }
        if (keys.all { prefs.getBoolean(it, false) }) return onAnswer(true)
        if (keys.any { it in blocked }) return onAnswer(false)
        AlertDialog.Builder(activity)
            .setTitle("${kinds.joinToString("と")}の使用")
            .setMessage("$site に${kinds.joinToString("と")}の使用を許可しますか？")
            .setPositiveButton("許可") { _, _ ->
                val edit = prefs.edit()
                keys.forEach { edit.putBoolean(it, true) }
                edit.apply()
                onAnswer(true)
            }
            .setNegativeButton("許可しない") { _, _ ->
                blocked.addAll(keys)
                onAnswer(false)
            }
            .setOnCancelListener { onAnswer(false) }
            .show()
    }

    fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

    // Runs then() once the OS dialog (if needed) is answered; check granted() there.
    fun withOs(permissions: List<String>, then: () -> Unit) {
        val missing = permissions.filterNot { granted(it) }
        if (missing.isEmpty()) return then()
        // Only one OS dialog at a time: finish an older request with what it has.
        osCallback?.invoke()
        osCallback = then
        ActivityCompat.requestPermissions(activity, missing.toTypedArray(), REQUEST)
    }

    fun onOsResult() {
        val then = osCallback
        osCallback = null
        then?.invoke()
    }

    fun forget(origin: Uri) {
        val suffix = "|${key(origin)}"
        val edit = prefs.edit()
        prefs.all.keys.filter { it.endsWith(suffix) }.forEach { edit.remove(it) }
        edit.apply()
        blocked.removeAll { it.endsWith(suffix) }
    }

    fun forgetAll() {
        prefs.edit().clear().apply()
        blocked.clear()
    }

    private fun key(origin: Uri) = "${origin.scheme}://${origin.encodedAuthority}"

    companion object {
        const val REQUEST = 4102
        // Shared by all windows.
        private val blocked = mutableSetOf<String>()
    }
}
