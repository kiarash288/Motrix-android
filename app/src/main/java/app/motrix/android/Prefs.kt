package app.motrix.android

import android.content.Context
import android.content.SharedPreferences
import android.preference.PreferenceManager
import java.security.SecureRandom

/** Settings that belong to the phone. Everything else lives in Motrix itself. */
@Suppress("DEPRECATION")
class Prefs(context: Context) {
    val store: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    val startOnBoot get() = store.getBoolean(START_ON_BOOT, false)
    val closeWhenIdle get() = store.getBoolean("close_when_idle", true)
    val wifiOnly get() = store.getBoolean(WIFI_ONLY, false)
    val lanAccess get() = store.getBoolean(LAN_ACCESS, false)

    var noticeAccepted: Boolean
        get() = store.getBoolean("notice_accepted", false)
        set(value) = store.edit().putBoolean("notice_accepted", value).apply()

    /** The password of the web interface. The app itself signs in with it. */
    val token: String
        @Synchronized get() = store.getString("token", null) ?: newToken().also {
            store.edit().putString("token", it).commit()
        }

    private fun newToken(): String {
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        val random = SecureRandom()
        return (1..20).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
    }

    companion object {
        const val START_ON_BOOT = "start_on_boot"
        const val WIFI_ONLY = "wifi_only"
        const val LAN_ACCESS = "lan_access"
    }
}
