package app.motrix.android

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.preference.Preference
import android.preference.PreferenceFragment
import android.provider.Settings
import android.view.MenuItem
import android.widget.Toast

/** Settings that only exist on a phone. */
class PhoneSettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        if (savedInstanceState == null) {
            @Suppress("DEPRECATION")
            fragmentManager.beginTransaction().replace(android.R.id.content, PhoneSettings()).commit()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) finish()
        return true
    }
}

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class PhoneSettings : PreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var prefs: Prefs
    private val observer: (MotrixService.State) -> Unit = { activity?.runOnUiThread { if (isResumed) refresh() } }

    private fun preference(key: String): Preference = findPreference(key)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(activity)
        addPreferencesFromResource(R.xml.phone_settings)
        preference("notifications").setOnPreferenceClickListener { openNotificationSettings() }
        preference("battery").setOnPreferenceClickListener { askForBattery() }
        preference("password").setOnPreferenceClickListener { copyPassword() }
        preference("log").setOnPreferenceClickListener { shareLog() }
        preference("version").summary = "${BuildConfig.VERSION_NAME} (Motrix ${activity.assets.open("runtime.id").bufferedReader().readText().substringBefore('-')})"
    }

    override fun onResume() {
        super.onResume()
        prefs.store.registerOnSharedPreferenceChangeListener(this)
        MotrixService.observe(observer)
        refresh()
    }

    override fun onPause() {
        prefs.store.unregisterOnSharedPreferenceChangeListener(this)
        MotrixService.forget(observer)
        super.onPause()
    }

    private fun refresh() {
        val notifies = activity.system<NotificationManager>().areNotificationsEnabled()
        preference("notifications").setSummary(if (notifies) R.string.notifications_on else R.string.notifications_off)
        val exempt = activity.system<PowerManager>().isIgnoringBatteryOptimizations(activity.packageName)
        preference("battery").setSummary(if (exempt) R.string.battery_ok else R.string.battery_summary)
        val address = Lan.address(activity)
        val ready = MotrixService.state as? MotrixService.State.Ready
        preference(Prefs.LAN_ACCESS).summary = when {
            !prefs.lanAccess -> getString(R.string.lan_summary)
            address == null || ready == null -> getString(R.string.lan_no_network)
            else -> getString(R.string.lan_address, ready.api.origin.replace("127.0.0.1", address), "ws://$address:${Runtime.EXTENSION_PORT}")
        }
        preference("password").apply {
            isEnabled = prefs.lanAccess
            summary = if (prefs.lanAccess) prefs.token else getString(R.string.password_summary)
        }
    }

    override fun onSharedPreferenceChanged(store: SharedPreferences?, key: String?) {
        if (key == Prefs.LAN_ACCESS) MotrixService.send(activity, MotrixService.ACTION_RESTART)
        refresh()
    }

    private fun openNotificationSettings(): Boolean {
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
        return true
    }

    @SuppressLint("BatteryLife")
    private fun askForBattery(): Boolean {
        val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
        runCatching { startActivity(request) }
            .recoverCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        return true
    }

    private fun copyPassword(): Boolean {
        activity.system<ClipboardManager>().setPrimaryClip(ClipData.newPlainText("Motrix", prefs.token))
        toast(getString(R.string.copied))
        return true
    }

    private fun shareLog(): Boolean {
        val text = runCatching { Runtime(activity).log.readText().takeLast(100_000) }.getOrDefault("")
        // The log must not carry the password to another app.
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.replace(prefs.token, "***"))
        startActivity(Intent.createChooser(send, getString(R.string.log_title)))
        return true
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
